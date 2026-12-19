package com.slotify.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.PlaylistPlay
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.slotify.app.BuildInfo
import com.slotify.app.state.AppCoordinator
import com.slotify.app.state.Tab
import com.slotify.app.ui.screens.LibraryScreen
import com.slotify.app.ui.screens.MetaplayDetailScreen
import com.slotify.app.ui.screens.PlaylistDetailScreen
import com.slotify.app.ui.screens.PlaylistsScreen
import com.slotify.app.ui.screens.SettingsScreen
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private val SlotifyColors = darkColorScheme(
    primary = Color(0xFF4DD0E1),
    secondary = Color(0xFFFFB74D),
    tertiary = Color(0xFF81C784),
)

/**
 * Root composable.
 */
@Composable
fun App(state: AppCoordinator) {
    val ui by state.ui.collectAsState()
    val settings by state.settings.collectAsState()
    val storesReady by state.storesReady.collectAsState()
    val snackbarHostState = remember { SnackbarHostState() }
    val saveableStateHolder = rememberSaveableStateHolder()
    // First run shows the legal notice until acknowledged; Settings can re-open it.
    var showLegalNotice by remember { mutableStateOf(false) }

    // Graceful close (T4): status while batch jobs drain before exit.
    val shutdownMessage by state.shutdownMessage.collectAsState()
    // Header ✕ → confirm (state.quitConfirmOpen) → requestQuit / graceful drain.
    val quitConfirmOpen by state.quitConfirmOpen.collectAsState()

    // ── Desktop cold-start gate (user 2026-12-06) — DO NOT CHANGE without
    // express permission. Splash holds until BOTH storesReady AND a ≥2s floor.
    // Why: desktop bootstrap is often <100ms so BuildInfo branch/build stamp
    // was invisible; the hold also lets the X11 map adopt (Main.kt T13) settle
    // before the shell reflows — paired fix for the "soft-open box inside a
    // larger WM tile" regression. Order is intentional: wait for stores first,
    // never drop the 2s floor, never show the shell early to "feel snappier."
    // Revisit only if the sizing bug returns or the user asks to alter this.
    var splashMinElapsed by remember { mutableStateOf(false) }

    // Replace-on-new: showSnackbar suspends until dismissed — if we await it
    // in collect, rapid mode changes queue behind the previous toast’s timeout.
    // Cancel the previous show job + dismiss so the latest message appears
    // immediately (dismiss alone can still leave the next showSnackbar waiting
    // on the old one’s exit animation).
    LaunchedEffect(state) {
        var showJob: kotlinx.coroutines.Job? = null
        state.messages.collect { message ->
            showJob?.cancel()
            snackbarHostState.currentSnackbarData?.dismiss()
            showJob = launch {
                snackbarHostState.showSnackbar(message)
            }
        }
    }

    LaunchedEffect(Unit) {
        delay(2_000)
        splashMinElapsed = true
    }

    MaterialTheme(colorScheme = SlotifyColors) {
        Surface(modifier = Modifier.fillMaxSize()) {
            // Overlay ON TOP of the live UI — never unmount the shell during
            // shutdown (replacing the tree mid-layout caused measure errors
            // and a component-by-component teardown).
            Box(Modifier.fillMaxSize()) {
                // Keep both conditions — && not ||. Dropping either reopens T13/splash.
                if (!storesReady || !splashMinElapsed) {
                    ColdStartLoading()
                } else {
                    Scaffold(
                        modifier = Modifier.fillMaxSize(),
                        snackbarHost = { SnackbarHost(snackbarHostState) },
                bottomBar = {
                    Column {
                        PlayerBar(state)
                        // Visible on every tab, even when nothing is playing.
                        VolumeControl(state)
                        NavigationBar {
                            NavigationBarItem(
                                selected = ui.tab == Tab.PLAYLISTS,
                                onClick = { state.selectTab(Tab.PLAYLISTS) },
                                icon = { Icon(Icons.AutoMirrored.Filled.PlaylistPlay, contentDescription = null) },
                                label = { Text("Playlists") },
                            )
                            NavigationBarItem(
                                selected = ui.tab == Tab.LIBRARY,
                                onClick = { state.selectTab(Tab.LIBRARY) },
                                icon = { Icon(Icons.Default.MusicNote, contentDescription = null) },
                                label = { Text("Library") },
                            )
                            NavigationBarItem(
                                selected = ui.tab == Tab.SETTINGS,
                                onClick = { state.selectTab(Tab.SETTINGS) },
                                icon = { Icon(Icons.Default.Settings, contentDescription = null) },
                                label = { Text("Settings") },
                            )
                        }
                    }
                },
            ) { padding ->
                Box(modifier = Modifier.fillMaxSize().padding(padding)) {
                    when {
                        ui.tab == Tab.SETTINGS -> SettingsScreen(state = state)
                        // Same holder as playlist detail: mode + drill-down +
                        // scroll survive visits to Playlists / Metaplay / Settings.
                        ui.tab == Tab.LIBRARY -> {
                            saveableStateHolder.SaveableStateProvider(key = "library") {
                                LibraryScreen(state = state)
                            }
                        }
                        // SaveableStateProvider keeps each playlist's scroll
                        // position alive while the user visits Settings/Library.
                        ui.detailMetaplayId != null -> {
                            val metaId = ui.detailMetaplayId!!
                            saveableStateHolder.SaveableStateProvider(key = "mp-$metaId") {
                                MetaplayDetailScreen(state = state, metaplayId = metaId)
                            }
                        }

                        ui.detailPlaylistId != null -> {
                            val detailId = ui.detailPlaylistId!!
                            saveableStateHolder.SaveableStateProvider(key = detailId) {
                                PlaylistDetailScreen(
                                    state = state,
                                    playlistId = detailId,
                                )
                            }
                        }

                        else -> PlaylistsScreen(
                            state = state,
                            onOpenSettings = { state.selectTab(Tab.SETTINGS) },
                        )
                    }
                    if (!settings.disclaimerAccepted || showLegalNotice) {
                        LegalDisclaimerDialog(onDismiss = {
                            showLegalNotice = false
                            if (!settings.disclaimerAccepted) {
                                state.updateSettings { it.copy(disclaimerAccepted = true) }
                            }
                        })
                    }
                    if (quitConfirmOpen) {
                        AlertDialog(
                            onDismissRequest = { state.closeQuitConfirm() },
                            title = { Text("Quit Slotify?") },
                            text = {
                                Text(
                                    "Background work will finish and data will be saved " +
                                        "before the app closes.",
                                )
                            },
                            confirmButton = {
                                TextButton(onClick = { state.requestQuit() }) {
                                    Text("Quit")
                                }
                            },
                            dismissButton = {
                                TextButton(onClick = { state.closeQuitConfirm() }) {
                                    Text("Cancel")
                                }
                            },
                        )
                    }
                    val pendingPick by state.pendingResetPick.collectAsState()
                    pendingPick?.let {
                        ResetPlayedDialog(
                            onReset = { state.resolvePendingResetPick(reset = true) },
                            onJustPlay = { state.resolvePendingResetPick(reset = false) },
                            onDismiss = { state.cancelPendingResetPick() },
                        )
                    }
                    val pendingArtOverwrite by state.pendingAlbumArtOverwrite.collectAsState()
                    pendingArtOverwrite?.let { pending ->
                        AlertDialog(
                            onDismissRequest = { state.resolveAlbumArtOverwrite(overwrite = false) },
                            title = { Text("Overwrite album art?") },
                            text = {
                                Text(
                                    text = "“${pending.album}” — ${pending.artist} already has artwork. " +
                                        "Replace it with the new artwork?",
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                            },
                            confirmButton = {
                                TextButton(onClick = { state.resolveAlbumArtOverwrite(overwrite = true) }) {
                                    Text("Overwrite")
                                }
                            },
                            dismissButton = {
                                TextButton(onClick = { state.resolveAlbumArtOverwrite(overwrite = false) }) {
                                    Text("Keep existing")
                                }
                            },
                        )
                    }
                }
            }
                } // end else (shell)

                // Graceful-shutdown veil — sibling on top; shell stays mounted.
                if (shutdownMessage != null) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(Color.Black.copy(alpha = 0.72f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(40.dp),
                                color = MaterialTheme.colorScheme.primary,
                            )
                            Text(
                                text = "Closing Slotify…",
                                style = MaterialTheme.typography.titleMedium,
                                modifier = Modifier.padding(top = 16.dp),
                            )
                            Text(
                                text = shutdownMessage ?: "",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.8f),
                                textAlign = TextAlign.Center,
                                modifier = Modifier.padding(
                                    top = 8.dp,
                                    start = 24.dp,
                                    end = 24.dp,
                                ),
                            )
                        }
                    }
                }
            } // end Box(root)
        } // end Surface
    } // end MaterialTheme
}

/**
 * Full-screen splash while library/playlists load off the main thread.
 * Shows branch + build timestamp so a device APK can be identified.
 */
@Composable
private fun ColdStartLoading() {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp),
            modifier = Modifier.padding(32.dp),
        ) {
            Text(
                text = "Slotify",
                style = MaterialTheme.typography.headlineSmall,
                color = MaterialTheme.colorScheme.primary,
            )
            CircularProgressIndicator(modifier = Modifier.size(36.dp))
            Text(
                text = "Loading library & playlists…",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
            // Indeterminate bar — always moving while stores load.
            LinearProgressIndicator(
                modifier = Modifier
                    .size(width = 200.dp, height = 4.dp),
            )
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                // Identity strings come only from BuildInfo (generated) — one place.
                Text(
                    text = "v${BuildInfo.VERSION} · ${BuildInfo.BRANCH}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f),
                    textAlign = TextAlign.Center,
                )
                Text(
                    text = "built ${BuildInfo.BUILD_TIME}",
                    style = MaterialTheme.typography.labelSmall,
                    fontSize = 10.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f),
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}
