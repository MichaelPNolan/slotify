package com.slotify.app.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.FileOpen
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Save
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.slotify.app.loudness.DYNAMICS_ENGINE_PLATFORM
import com.slotify.app.loudness.DYNAMICS_ENGINE_RUST
import com.slotify.app.waveform.WAVEFORM_ENGINE_KOTLIN
import com.slotify.app.waveform.WAVEFORM_ENGINE_RUST
import com.slotify.app.waveform.usesRustWaveform
import com.slotify.app.loudness.supportsLoudnessBalance
import com.slotify.app.loudness.usesAndroidDynamicsEngine
import com.slotify.app.loudness.usesRustDynamics
import com.slotify.app.metadata.MetadataManager
import com.slotify.app.metadata.MetadataSource
import com.slotify.app.metadata.mergeMetadataSourceStates
import com.slotify.app.metadata.refreshMetadataSourceStatuses
import com.slotify.app.model.RowMark
import com.slotify.app.platform.YoutubeCookiesBrowserDialog
import com.slotify.app.platform.YoutubeCookiesSourceMode
import com.slotify.app.state.AppCoordinator
import com.slotify.app.ui.CoverBackdrop
import com.slotify.app.ui.FolderPickerDialog
import com.slotify.app.ui.FixSongNamesDialog
import com.slotify.app.ui.LegalDisclaimerDialog
import kotlinx.coroutines.delay

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(state: AppCoordinator) {
    val settings by state.settings.collectAsState()
    val library by state.library.collectAsState()
    val fixNames by state.fixNames.collectAsState()

    var showLegalNotice by remember { mutableStateOf(false) }
    var showDeleteMarked by remember { mutableStateOf(false) }
    var showDownloadFolderPicker by remember { mutableStateOf(false) }
    var showLibraryRootPicker by remember { mutableStateOf(false) }
    val markedForDelete = library.count { it.mark == RowMark.DELETE }

    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 4.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            com.slotify.app.ui.QuitCloseIcon(state)
            Text(
                text = "Settings",
                style = MaterialTheme.typography.headlineSmall,
                modifier = Modifier.padding(start = 4.dp),
            )
        }

        Box(modifier = Modifier.fillMaxSize()) {
            CoverBackdrop(state)
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                OsIntegrationSection(state)
                HorizontalDivider()
                ImportPlaylistUrlSection(state)
                HorizontalDivider()
                LibrarySection(
                    state = state,
                    librarySize = library.size,
                    markedForDelete = markedForDelete,
                    onRequestDeleteMarked = { showDeleteMarked = true },
                    onRequestBrowseRoot = { showLibraryRootPicker = true },
                )
                HorizontalDivider()
                DownloadFolderSection(state, onChooseFolder = { showDownloadFolderPicker = true })
                HorizontalDivider()
                YouTubeBatchSection(state)
                if (supportsLoudnessBalance()) {
                    HorizontalDivider()
                    LoudnessBalanceSection(state)
                }
                HorizontalDivider()
                YouTubeCookiesSection(state)
                HorizontalDivider()
                MetadataSourcesSection(state)
                HorizontalDivider()
                LastFmSection(state)
                HorizontalDivider()
                DiscogsSection(state)
                HorizontalDivider()
                ThaiMusicTimelineSection(state)
                HorizontalDivider()
                ExportPlaylistsSection(state)
                HorizontalDivider()
                ImportPlaylistFileSection(state)
                HorizontalDivider()
                SidecarBackupSection(state)
                HorizontalDivider()
                AboutSection()
                LegalSection(onOpenNotice = { showLegalNotice = true })
            }

            if (showLegalNotice) {
                LegalDisclaimerDialog(onDismiss = { showLegalNotice = false })
            }

            if (showDeleteMarked) {
                AlertDialog(
                    onDismissRequest = { showDeleteMarked = false },
                    title = { Text("Delete $markedForDelete marked file(s)?") },
                    text = {
                        Text(
                            text = "Removes the marked songs' files from disk and drops them " +
                                "from the library index. Playlists keep their rows, but those " +
                                "tracks become unmatched. This cannot be undone.",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    },
                    confirmButton = {
                        TextButton(onClick = {
                            state.deleteMarkedLibraryFiles()
                            showDeleteMarked = false
                        }) {
                            Text("Delete", color = MaterialTheme.colorScheme.error)
                        }
                    },
                    dismissButton = {
                        TextButton(onClick = { showDeleteMarked = false }) { Text("Cancel") }
                    },
                )
            }
        }
    }

    fixNames?.let { session ->
        FixSongNamesDialog(
            session = session,
            onRename = { state.fixNamesRename(it) },
            onSkip = { state.fixNamesSkip() },
            onClose = { state.closeFixSongNames() },
        )
    }

    if (showDownloadFolderPicker) {
        FolderPickerDialog(
            initialPath = settings.downloadFolder.trim().ifBlank {
                settings.libraryRoots.firstOrNull()
                    ?: com.slotify.app.data.defaultSlotifyMusicDir()
            },
            title = "Download folder",
            onPick = { path ->
                state.updateSettings { s -> s.copy(downloadFolder = path.trim()) }
            },
            onDismiss = { showDownloadFolderPicker = false },
        )
    }

    if (showLibraryRootPicker) {
        FolderPickerDialog(
            initialPath = settings.libraryRoots.lastOrNull()?.trim()
                ?.substringBeforeLast('/', "")
                ?.ifBlank { null }
                ?: com.slotify.app.data.defaultLibraryRoots().firstOrNull()
                ?: "/",
            title = "Add music folder",
            onPick = { path ->
                val cleaned = path.trim().trimEnd('/')
                if (cleaned.isNotEmpty()) {
                    state.updateSettings { s ->
                        if (cleaned in s.libraryRoots) s
                        else s.copy(libraryRoots = s.libraryRoots + cleaned)
                    }
                    state.showMessage("Added $cleaned — press Scan to index")
                }
            },
            onDismiss = { showLibraryRootPicker = false },
        )
    }
}

// ── Settings sections (view-only extraction — no logic moves) ──

/** Top of Settings: desktop OS hooks (MPRIS → Noctalia / playerctl). */
@Composable
private fun OsIntegrationSection(state: AppCoordinator) {
    val settings by state.settings.collectAsState()
    SectionTitle("OS")
    Text(
        text = "Link Slotify to the desktop media widget (Noctalia, playerctl, " +
            "hardware media keys). Play/pause and skip in the widget control " +
            "this app’s queue.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(
            text = "MPRIS media controls",
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.weight(1f),
        )
        Switch(
            checked = settings.mprisEnabled,
            onCheckedChange = { on ->
                state.updateSettings { s -> s.copy(mprisEnabled = on) }
            },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ImportPlaylistUrlSection(state: AppCoordinator) {
    val importStatus by state.importStatus.collectAsState()
    var playlistUrl by remember { mutableStateOf("") }
    SectionTitle("Import playlist URL")
    OutlinedTextField(
        value = playlistUrl,
        onValueChange = { playlistUrl = it },
        modifier = Modifier.fillMaxWidth(),
        label = { Text("https://open.spotify.com/playlist/…") },
        singleLine = true,
        supportingText = {
            Text("Metadata only — never Spotify audio. Public playlists need no sign-in")
        },
    )
    OutlinedButton(
        onClick = { state.importFromSpotifyUrl(playlistUrl.trim()) },
        enabled = playlistUrl.isNotBlank(),
        modifier = Modifier.fillMaxWidth(),
    ) { Text("Import this playlist") }
    importStatus?.let { status ->
        Text(status, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LibrarySection(state: AppCoordinator,
    librarySize: Int,
    markedForDelete: Int,
    onRequestDeleteMarked: () -> Unit,
    onRequestBrowseRoot: () -> Unit = {}) {
    val settings by state.settings.collectAsState()
    val scanStatus by state.scanStatus.collectAsState()
    var newRoot by remember { mutableStateOf("") }
    SectionTitle("Music library (${librarySize} indexed)")
    Text(
        text = "Folders scanned for matching. Browse to add a path — on Android " +
            "use Volumes to reach an SD card (e.g. /storage/XXXX-XXXX/Music); " +
            "internal is usually /sdcard/Music. Slotify’s own folder under " +
            "Music is included automatically after you copy files there.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    settings.libraryRoots.forEach { root ->
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = root,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.weight(1f),
            )
            IconButton(onClick = {
                state.updateSettings { s -> s.copy(libraryRoots = s.libraryRoots - root) }
            }) {
                Icon(Icons.Default.Close, contentDescription = "Remove folder")
            }
        }
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        OutlinedTextField(
            value = newRoot,
            onValueChange = { newRoot = it },
            modifier = Modifier.weight(1f),
            label = { Text("Add folder path") },
            singleLine = true,
        )
        Spacer(Modifier.width(8.dp))
        OutlinedButton(onClick = onRequestBrowseRoot) {
            Icon(Icons.Default.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(6.dp))
            Text("Browse…")
        }
        Spacer(Modifier.width(8.dp))
        OutlinedButton(
            onClick = {
                val path = newRoot.trim().ifBlank { return@OutlinedButton }
                state.updateSettings { s ->
                    if (path in s.libraryRoots) s else s.copy(libraryRoots = s.libraryRoots + path)
                }
                newRoot = ""
            },
        ) { Text("Add") }
    }
    Button(
        onClick = { state.scanLibrary() },
        modifier = Modifier.fillMaxWidth(),
    ) { Text("Scan library & match playlists") }
    OutlinedButton(
        onClick = { state.scanPickedFolder() },
        modifier = Modifier.fillMaxWidth(),
    ) {
        Icon(Icons.Default.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(8.dp))
        Text("Scan folder… (sub-directories only)")
    }
    Text(
        text = "A folder scan only indexes that subtree and keeps every other track " +
            "already in the library (sidecars and fingerprints are not overwritten).",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    scanStatus?.let {
        Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
    }
    if (markedForDelete > 0) {
        OutlinedButton(
            onClick = { onRequestDeleteMarked() },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Icon(
                Icons.Default.Delete,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
                tint = MaterialTheme.colorScheme.error,
            )
            Spacer(Modifier.width(8.dp))
            Text(
                "Delete marked from library ($markedForDelete)",
                color = MaterialTheme.colorScheme.error,
            )
        }
    }
    OutlinedButton(
        onClick = { state.beginFixSongNames() },
        modifier = Modifier.fillMaxWidth(),
    ) {
        Icon(Icons.Default.Edit, contentDescription = null, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(8.dp))
        Text("Fix song names…")
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DownloadFolderSection(state: AppCoordinator,
    onChooseFolder: () -> Unit) {
    val settings by state.settings.collectAsState()
    // ── App download folder (YouTube / other Slotify fetches) ──
    SectionTitle("Download folder")
    Text(
        text = "Where Slotify stores files it downloads (YouTube, etc.). " +
            "Separate from the library roots above — those are only what gets scanned. " +
            "Blank uses the default Slotify folder under Music.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = settings.downloadFolder.trim().ifBlank {
                "Default — ${com.slotify.app.data.defaultSlotifyMusicDir()}"
            },
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.weight(1f),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        if (settings.downloadFolder.isNotBlank()) {
            IconButton(onClick = {
                state.updateSettings { s -> s.copy(downloadFolder = "") }
            }) {
                Icon(Icons.Default.Close, contentDescription = "Reset download folder")
            }
        }
    }
    OutlinedButton(
        onClick = { onChooseFolder() },
        modifier = Modifier.fillMaxWidth(),
    ) {
        Icon(Icons.Default.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(8.dp))
        Text("Choose download folder…")
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun YouTubeBatchSection(state: AppCoordinator) {
    val settings by state.settings.collectAsState()
    // ── YouTube batch minimum match ──
    SectionTitle("YouTube batch")
    Text(
        text = "Minimum ranked match score before the batch downloads a hit. " +
            "Lower accepts more (riskier); higher only takes strong matches.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    val batchPct = (settings.youtubeBatchMinScore * 100).toInt()
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = "Min match",
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = "$batchPct%",
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.primary,
        )
    }
    Slider(
        value = settings.youtubeBatchMinScore.toFloat(),
        onValueChange = { v ->
            state.updateSettings { s -> s.copy(youtubeBatchMinScore = v.toDouble()) }
        },
        valueRange = 0.50f..1.0f,
        steps = 49, // 1% increments from 50–100
        modifier = Modifier.fillMaxWidth(),
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LoudnessBalanceSection(state: AppCoordinator) {
    val settings by state.settings.collectAsState()
    SectionTitle("Loudness balance")
    Text(
        text = "Analyse songs and balance quiet tracks toward this playlist’s " +
            "average loudness (Radio mode uses a full-library mean). Loud " +
            "songs are limited, never cut. API 28+ only.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = "Enable balance",
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.weight(1f),
        )
        Switch(
            checked = settings.loudnessBalance,
            onCheckedChange = { on ->
                state.updateSettings { s -> s.copy(loudnessBalance = on) }
                // Re-push correction for the loaded track immediately.
                state.refreshLoudnessForCurrentTrack()
            },
        )
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = "Max boost",
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = "+${settings.loudnessMaxBoostDb.toInt()} dB",
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.primary,
        )
    }
    Slider(
        value = settings.loudnessMaxBoostDb,
        onValueChange = { v ->
            state.updateSettings { s -> s.copy(loudnessMaxBoostDb = v) }
        },
        valueRange = 0f..24f,
        modifier = Modifier.fillMaxWidth(),
    )
    Text(
        text = "Default limit threshold (per-track Custom overrides it)",
        style = MaterialTheme.typography.bodyMedium,
    )
    com.slotify.app.ui.LoudnessThresholdSlider(
        thresholdDb = settings.loudnessDefaultThresholdDb,
        onThresholdChange = { v ->
            state.updateSettings { s ->
                s.copy(loudnessDefaultThresholdDb = v.coerceIn(-24f, 0f))
            }
            state.refreshLoudnessForCurrentTrack()
        },
        modifier = Modifier.fillMaxWidth(),
    )
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = "Show loudness chips",
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.weight(1f),
        )
        Switch(
            checked = settings.showLoudnessChips,
            onCheckedChange = { on ->
                state.updateSettings { s -> s.copy(showLoudnessChips = on) }
            },
        )
    }

    // Seek-bar waveform analysis engine (shared Kotlin FFT vs Rust port).
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = "Use Rust to draw seek audio graph",
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.weight(1f),
        )
        Switch(
            checked = usesRustWaveform(settings.waveformEngine),
            onCheckedChange = { on ->
                state.updateSettings { s ->
                    s.copy(
                        waveformEngine = if (on) {
                            WAVEFORM_ENGINE_RUST
                        } else {
                            WAVEFORM_ENGINE_KOTLIN
                        },
                    )
                }
            },
        )
    }

    // Optional Rust dynamics — desktop VLC filter / Android ExoPlayer+Rust host.
    // Default PLATFORM stays available as fallback on both platforms.
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = "Rust dynamics (experimental)",
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.weight(1f),
        )
        Switch(
            checked = usesRustDynamics(settings.dynamicsEngine),
            onCheckedChange = { on ->
                state.updateSettings { s ->
                    s.copy(
                        dynamicsEngine = if (on) {
                            DYNAMICS_ENGINE_RUST
                        } else {
                            DYNAMICS_ENGINE_PLATFORM
                        },
                    )
                }
                state.refreshLoudnessForCurrentTrack()
            },
        )
    }
    Text(
        text = when {
            usesRustDynamics(settings.dynamicsEngine) && usesAndroidDynamicsEngine() ->
                "Rust: ExoPlayer + Rust DSP; gain-reduction from real processing (no mic)."
            usesRustDynamics(settings.dynamicsEngine) ->
                "Rust: makeup → compress → limit with live gain-reduction meter."
            usesAndroidDynamicsEngine() ->
                "Platform: Android DynamicsProcessing (boost + limiter)."
            else ->
                "Platform: VLC gain + compressor."
        },
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )

    // Android backend diagnostics (Platform DynamicsProcessing or ExoPlayer+Rust).
    if (usesAndroidDynamicsEngine()) {
        HorizontalDivider()
        val dynamicsMode = when {
            !settings.loudnessBalance -> "Off"
            usesRustDynamics(settings.dynamicsEngine) -> "Custom Rust plugin"
            else -> "Built in android player"
        }
        SectionTitle("Dynamics Status ($dynamicsMode)")
        val dynStatus by state.dynamicsStatus.collectAsState()
        Text(
            text = dynStatus,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun YouTubeCookiesSection(state: AppCoordinator) {
    // ── YouTube cookies.txt (yt-dlp auth — not Spotify) ──
    // Strictly mutually exclusive: either the in-app browser popup OR an
    // imported/pasted cookies.txt is active — never both at once.
    SectionTitle("YouTube cookies")
    val ytCookies by state.youtubeCookiesStatus.collectAsState()
    val browserSupported = remember(state) { state.youtubeCookiesBrowserSupported() }
    var selectedMode by remember {
        val current = state.youtubeCookiesMode()
        mutableStateOf(
            when {
                current == YoutubeCookiesSourceMode.ImportedFile -> YoutubeCookiesSourceMode.ImportedFile
                current == YoutubeCookiesSourceMode.BrowserSession && browserSupported ->
                    YoutubeCookiesSourceMode.BrowserSession
                browserSupported -> YoutubeCookiesSourceMode.BrowserSession
                else -> YoutubeCookiesSourceMode.ImportedFile
            },
        )
    }
    var showBrowserDialog by remember { mutableStateOf(false) }
    var showPasteDialog by remember { mutableStateOf(false) }

    fun selectMode(target: YoutubeCookiesSourceMode) {
        if (selectedMode == target) return
        // Enforce strict mutual exclusion: turning one on turns the other off.
        if (ytCookies.startsWith("Configured")) {
            state.clearYoutubeCookiesFromSettings()
        }
        selectedMode = target
    }

    Text(
        text = "Optional private YouTube cookies for yt-dlp when YouTube says " +
            "“Sign in to confirm you’re not a bot” or “The page needs to be reloaded”. " +
            "Only one source can be active at a time (unrelated to Spotify).",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )

    // Mutually exclusive source selector — only one can be selected at a time.
    Surface(
        shape = MaterialTheme.shapes.small,
        tonalElevation = 1.dp,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(vertical = 4.dp)) {
            if (browserSupported) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { selectMode(YoutubeCookiesSourceMode.BrowserSession) }
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(
                        selected = selectedMode == YoutubeCookiesSourceMode.BrowserSession,
                        onClick = { selectMode(YoutubeCookiesSourceMode.BrowserSession) },
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "In-app browser popup (anonymous or sign-in)",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Text(
                            text = "Opens a private WebView to mint fresh cookies + matching browser User-Agent.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { selectMode(YoutubeCookiesSourceMode.ImportedFile) }
                    .padding(horizontal = 8.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(
                    selected = selectedMode == YoutubeCookiesSourceMode.ImportedFile,
                    onClick = { selectMode(YoutubeCookiesSourceMode.ImportedFile) },
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Manual cookies.txt (import or paste)",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Text(
                        text = "Use an exported Netscape cookies.txt file from your desktop browser.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }

    Text(
        text = ytCookies,
        style = MaterialTheme.typography.bodyMedium,
        color = if (ytCookies.startsWith("Configured")) {
            MaterialTheme.colorScheme.tertiary
        } else {
            MaterialTheme.colorScheme.onSurfaceVariant
        },
    )

    when (selectedMode) {
        YoutubeCookiesSourceMode.BrowserSession -> {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = { showBrowserDialog = true },
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(Icons.Default.Language, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(
                        if (ytCookies.startsWith("Configured")) "Refresh in browser…"
                        else "Open browser popup…",
                    )
                }
                OutlinedButton(
                    onClick = { state.clearYoutubeCookiesFromSettings() },
                    enabled = ytCookies.startsWith("Configured"),
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(
                        Icons.Default.Delete,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                        tint = MaterialTheme.colorScheme.error,
                    )
                    Spacer(Modifier.width(8.dp))
                    Text("Clear", color = MaterialTheme.colorScheme.error)
                }
            }
        }
        YoutubeCookiesSourceMode.ImportedFile,
        YoutubeCookiesSourceMode.None,
        -> {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = { state.importYoutubeCookiesFromPicker() },
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(Icons.Default.FileOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Import…")
                }
                OutlinedButton(
                    onClick = { showPasteDialog = true },
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(Icons.Default.Edit, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Paste…")
                }
                OutlinedButton(
                    onClick = { state.clearYoutubeCookiesFromSettings() },
                    enabled = ytCookies.startsWith("Configured"),
                ) {
                    Icon(
                        Icons.Default.Delete,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                        tint = MaterialTheme.colorScheme.error,
                    )
                }
            }
        }
    }

    if (showBrowserDialog) {
        YoutubeCookiesBrowserDialog(
            onDismiss = { showBrowserDialog = false },
            onSave = { netscapeBody, userAgent ->
                state.saveYoutubeCookiesFromBrowser(netscapeBody, userAgent)
                showBrowserDialog = false
            },
        )
    }

    if (showPasteDialog) {
        var pasted by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showPasteDialog = false },
            title = { Text("Paste Netscape cookies.txt") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "Paste the full contents of a Netscape cookies.txt export " +
                            "(copied into app-private storage only; never shown again).",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    OutlinedTextField(
                        value = pasted,
                        onValueChange = { pasted = it },
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 140.dp, max = 260.dp),
                        label = { Text("cookies.txt contents") },
                        placeholder = { Text("# Netscape HTTP Cookie File\n.youtube.com\tTRUE\t/\tTRUE\t0\t…") },
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = pasted.isNotBlank(),
                    onClick = {
                        state.importYoutubeCookiesFromText(pasted)
                        showPasteDialog = false
                    },
                ) {
                    Text("Save")
                }
            },
            dismissButton = {
                TextButton(onClick = { showPasteDialog = false }) { Text("Cancel") }
            },
        )
    }
}

/**
 * S8 D2 — one list of all metadata sources: enable, priority order, status.
 * Keys stay in Last.fm / Discogs / TMT sections below.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MetadataSourcesSection(state: AppCoordinator) {
    val settings by state.settings.collectAsState()
    val keys = MetadataManager.SourceKeys(
        lastfmApiKey = settings.lastfmApiKey,
        discogsToken = settings.discogsToken,
        thaimusApiKey = settings.thaimusApiKey,
    )
    val states = remember(settings.metadataSources, settings.lastfmApiKey, settings.discogsToken, settings.thaimusApiKey) {
        val merged = mergeMetadataSourceStates(settings.metadataSources)
        refreshMetadataSourceStatuses(
            merged,
            lastfmKey = keys.lastfmApiKey,
            discogsToken = keys.discogsToken,
            thaimusKey = keys.thaimusApiKey,
            nowEpochMs = 0L,
        )
    }

    SectionTitle("Metadata sources")
    Text(
        text = "Enable or disable sources and set fallback order (lower priority " +
            "number runs first). Status updates from keys and the last fetch. " +
            "Disabled sources are skipped. Fanart.tv and ListenBrainz appear here " +
            "even when no key is configured yet.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )

    val byPriority = states.sortedWith(compareBy({ it.priority }, { it.id }))
    byPriority.forEachIndexed { visualIndex, row ->
        val source = MetadataSource.fromId(row.id) ?: return@forEachIndexed
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Switch(
                checked = row.enabled,
                onCheckedChange = { enabled ->
                    state.updateSettings { s ->
                        val current = mergeMetadataSourceStates(s.metadataSources)
                        val next = current.map {
                            if (it.id == row.id) it.copy(enabled = enabled) else it
                        }
                        s.copy(metadataSources = next)
                    }
                },
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = source.displayName,
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    text = row.status.ifBlank { "OK" },
                    style = MaterialTheme.typography.labelSmall,
                    color = when {
                        row.status.contains("Needs API key", ignoreCase = true) ->
                            MaterialTheme.colorScheme.primary
                        row.status.contains("HTTP", ignoreCase = true) ||
                            row.status.contains("error", ignoreCase = true) ->
                            MaterialTheme.colorScheme.error
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            }
            IconButton(
                onClick = {
                    state.updateSettings { s ->
                        val current = mergeMetadataSourceStates(s.metadataSources)
                            .sortedWith(compareBy({ it.priority }, { it.id }))
                        val idx = current.indexOfFirst { it.id == row.id }
                        if (idx > 0) {
                            val swapped = current.toMutableList()
                            val a = swapped[idx - 1]
                            val b = swapped[idx]
                            swapped[idx - 1] = b.copy(priority = a.priority)
                            swapped[idx] = a.copy(priority = b.priority)
                            // Normalize priorities to index order after swap.
                            val renormalized = swapped.mapIndexed { i, st -> st.copy(priority = i) }
                            s.copy(metadataSources = renormalized)
                        } else {
                            s.copy(metadataSources = current)
                        }
                    }
                },
                enabled = visualIndex > 0 && row.enabled,
                modifier = Modifier.size(36.dp),
            ) {
                Icon(
                    Icons.Default.KeyboardArrowUp,
                    contentDescription = "Move ${source.displayName} up",
                    modifier = Modifier.size(20.dp),
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LastFmSection(state: AppCoordinator) {
    val settings by state.settings.collectAsState()
    SectionTitle("Last.fm")
    Text(
        text = "API key from last.fm/api (free). Primary source for artist " +
            "bio/photo, album names and descriptions, and track album info. " +
            "Read-only methods — no account password. Stored in app-private " +
            "settings only.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    OutlinedTextField(
        value = settings.lastfmApiKey,
        onValueChange = { v ->
            state.updateSettings { it.copy(lastfmApiKey = v.trim()) }
        },
        label = { Text("API key") },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
    Text(
        text = "If artist bio stays empty: Last.fm may return “Pro Required” for " +
            "this key (artist methods need a paid plan). Wikipedia is used as a " +
            "fallback (English articles; title search on miss). Deezer supplies " +
            "photos only.",
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DiscogsSection(state: AppCoordinator) {
    val settings by state.settings.collectAsState()
    SectionTitle("Discogs")
    Text(
        text = "Optional personal access token (discogs.com/settings/developers → " +
            "Generate new token). Unlocks the Discogs discography when an album " +
            "name can't be found any other way. Stored in app-private settings only.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    OutlinedTextField(
        value = settings.discogsToken,
        onValueChange = { v ->
            state.updateSettings { it.copy(discogsToken = v.trim()) }
        },
        label = { Text("Personal access token") },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ThaiMusicTimelineSection(state: AppCoordinator) {
    val settings by state.settings.collectAsState()
    SectionTitle("Thai Music Timeline")
    Text(
        text = "API key from thaimusictimeline.com/developers (email to request; " +
            "sandbox keys start tmt_test_). Used only when a track looks Thai " +
            "(Thai script in title/artist/filename) or is marked Thai in the " +
            "info panel. Stored in local app settings only — do not commit a " +
            "real key. Vendor terms: call from a trusted client and credit " +
            "“ข้อมูลจาก thaimusictimeline.com”.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    OutlinedTextField(
        value = settings.thaimusApiKey,
        onValueChange = { v ->
            state.updateSettings { it.copy(thaimusApiKey = v.trim()) }
        },
        label = { Text("API key (tmt_…)") },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ExportPlaylistsSection(state: AppCoordinator) {
    val settings by state.settings.collectAsState()
    // ── Export playlists → chosen folder (symlink stage = desktop only)
    SectionTitle("Export Playlists")
    Text(
        text = "to location",
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Text(
        text = settings.playlistExportDir.trim().ifBlank {
            com.slotify.app.data.portableJsonExportDir()
        },
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    OutlinedButton(
        onClick = { state.choosePlaylistExportDir() },
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text("Choose folder…")
    }
    if (com.slotify.app.data.supportsSymlinkStaging()) {
        Text(
            text = "Symlink every matched playlist file into the Slotify directory " +
                "so a folder copy carries only playlist tracks (not the whole Music tree). " +
                "Copy with “follow symbolic links” (cp -L / rsync -L) so the phone gets real files.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        OutlinedButton(
            onClick = { state.stagePlaylistFilesAsSymlinks() },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Icon(Icons.Default.Link, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text("Stage playlist files as links into Slotify")
        }
    }
    Text(
        text = if (com.slotify.app.data.supportsSymlinkStaging()) {
            "Playlists live in app data, not the music folder, unless you export them. " +
                "Export writes playlists.json + manual_links.json to the location above."
        } else {
            "Export copies playlists.json + manual_links.json to the location above. " +
                "Use Pick file… below to import on this device."
        },
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    OutlinedButton(
        onClick = { state.exportPlaylistsToMusicDir() },
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text("Export playlists")
    }

    // Single-playlist backup zip — playlist.json (metadata, art,
    // fingerprints, loudness) + optional audio (T18.5).
    Text(
        text = "Single playlist backup (zip)",
        style = MaterialTheme.typography.bodyMedium,
    )
    val zipPlaylists by state.playlists.collectAsState()
    val zipExportStatus by state.zipExportStatus.collectAsState()
    var zipPlaylistId by remember { mutableStateOf<String?>(null) }
    var zipWithFiles by remember { mutableStateOf(false) }
    var showZipMenu by remember { mutableStateOf(false) }
    val zipExporting = zipExportStatus?.startsWith("Compiling") == true
    if (zipPlaylists.isNotEmpty()) {
        val selectedZip = zipPlaylists.find { it.id == zipPlaylistId }
            ?: zipPlaylists.first()
        Box {
            OutlinedButton(onClick = { showZipMenu = true }, enabled = !zipExporting) {
                Text(
                    text = selectedZip.name,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                Icon(Icons.Default.ArrowDropDown, contentDescription = null)
            }
            DropdownMenu(
                expanded = showZipMenu,
                onDismissRequest = { showZipMenu = false },
            ) {
                zipPlaylists.forEach { pl ->
                    DropdownMenuItem(
                        text = { Text(pl.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        onClick = {
                            zipPlaylistId = pl.id
                            showZipMenu = false
                        },
                    )
                }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = "Include audio files",
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.weight(1f),
            )
            Switch(
                checked = zipWithFiles,
                enabled = !zipExporting,
                onCheckedChange = { zipWithFiles = it },
            )
        }
        OutlinedButton(
            onClick = { state.exportPlaylistZip(selectedZip.id, zipWithFiles) },
            enabled = !zipExporting,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(if (zipExporting) "Exporting…" else "Export playlist zip")
        }
        // In-place compiling line → confirmation (same export block).
        zipExportStatus?.let { status ->
            val compiling = status.startsWith("Compiling")
            val failed = status.startsWith("Zip export failed") ||
                status == "Playlist not found"
            Text(
                text = status,
                style = MaterialTheme.typography.bodySmall,
                color = when {
                    compiling -> MaterialTheme.colorScheme.primary
                    failed -> MaterialTheme.colorScheme.error
                    else -> MaterialTheme.colorScheme.primary
                },
                modifier = Modifier.padding(top = 6.dp),
            )
            if (compiling) {
                Spacer(Modifier.height(4.dp))
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
        }
        Text(
            text = if (zipWithFiles) {
                "playlist.json (metadata, sidecar art, fingerprints, " +
                    "loudness) + matched audio files — import rematches by " +
                    "content and restores enrichment."
            } else {
                "playlist.json with metadata, sidecar art, fingerprints, " +
                    "and loudness — small transfer; import rematches " +
                    "against files already present."
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ImportPlaylistFileSection(state: AppCoordinator) {
    // ── JSON import — system file picker only ──
    SectionTitle("Import playlist from file")
    val zipImportStatusRaw by state.zipImportStatus.collectAsState()
    val zipImportStatus = zipImportStatusRaw
    val zipImporting = zipImportStatus != null &&
        !zipImportStatus.startsWith("Imported") &&
        !zipImportStatus.startsWith("Not a") &&
        !zipImportStatus.startsWith("No file")
    Text(
        text = "Choose playlists.json (and pins) with the system file picker. " +
            "This is the only import path — safer on Android scoped storage.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    OutlinedButton(
        onClick = { state.pickAndImportPlaylistJson() },
        modifier = Modifier.fillMaxWidth(),
    ) {
        Icon(Icons.Default.FileOpen, contentDescription = null, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(8.dp))
        Text("Pick file…")
    }
    OutlinedButton(
        onClick = { state.pickAndImportPlaylistZip() },
        enabled = !zipImporting,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Icon(Icons.Default.FileOpen, contentDescription = null, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(8.dp))
        Text(if (zipImporting) "Importing…" else "Import playlist zip…")
    }
    // In-place accepted / stage progress / confirmation (same block).
    zipImportStatus?.let { status ->
        val failed = status.startsWith("Not a") || status.startsWith("No file")
        val doneOk = status.startsWith("Imported")
        val running = !failed && !doneOk
        Text(
            text = status,
            style = MaterialTheme.typography.bodySmall,
            color = when {
                failed -> MaterialTheme.colorScheme.error
                doneOk || status.startsWith("Accepted") ->
                    MaterialTheme.colorScheme.primary
                else -> MaterialTheme.colorScheme.onSurfaceVariant
            },
            modifier = Modifier.padding(top = 6.dp),
        )
        if (running) {
            Spacer(Modifier.height(4.dp))
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }
    }
    Text(
        text = "A backup zip holds playlist.json (fingerprint rebind + " +
            "metadata + sidecar/cover art + loudness analysis) and, " +
            "optionally, the audio files — files are copied into the music " +
            "root, rows rebind by content, and extras re-apply to the " +
            "matched paths.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

/**
 * Full sidecar backup — **user-initiated only** (T15). Rewrites outdated
 * `slotify-metadata.json` beside audio from SQL; incremental writes still
 * happen on every metadata edit without this.
 *
 * Restore (T16) sits beside it: confirm → 10s countdown with Cancel → only
 * then walk sidecars into SQL. Never auto-run.
 */
@Composable
private fun SidecarBackupSection(state: AppCoordinator) {
    SectionTitle("Sidecar backup")
    val running by state.sidecarBackupRunning.collectAsState()
    val status by state.sidecarBackupStatus.collectAsState()
    val restoreRunning by state.sidecarRestoreRunning.collectAsState()
    val restoreStatus by state.sidecarRestoreStatus.collectAsState()

    var showRestoreConfirm by remember { mutableStateOf(false) }
    var showRestoreCountdown by remember { mutableStateOf(false) }
    var restoreSeconds by remember { mutableStateOf(RESTORE_COUNTDOWN_SECS) }

    Text(
        text = "Optional: rewrite every outdated slotify-metadata.json beside " +
            "your audio from the database (portable recovery copy). Normal " +
            "edits already update sidecars as they happen — use this after " +
            "bulk changes or a crash. Artwork bytes already in the sidecar " +
            "are kept.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    OutlinedButton(
        onClick = { state.runFullSidecarBackup() },
        enabled = !running && !restoreRunning && !showRestoreCountdown,
        modifier = Modifier.fillMaxWidth(),
    ) {
        if (running) {
            LinearProgressIndicator(modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text("Backing up sidecars…")
        } else {
            Icon(Icons.Default.Save, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text("Run full sidecar backup")
        }
    }
    status?.let { line ->
        val failed = line.contains("failed", ignoreCase = true)
        Text(
            text = line,
            style = MaterialTheme.typography.bodySmall,
            color = if (failed) {
                MaterialTheme.colorScheme.error
            } else {
                MaterialTheme.colorScheme.primary
            },
            modifier = Modifier.padding(top = 6.dp),
        )
    }

    Spacer(Modifier.height(12.dp))
    Text(
        text = "One-shot restore: read every slotify-metadata.json under your " +
            "library roots back into the database. Sidecar values win for " +
            "fields they carry — this can reset a lot of metadata. Playlists, " +
            "pins, and analysis are not in sidecars and stay as they are.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    OutlinedButton(
        onClick = { showRestoreConfirm = true },
        enabled = !running && !restoreRunning && !showRestoreCountdown,
        modifier = Modifier.fillMaxWidth(),
    ) {
        if (restoreRunning) {
            LinearProgressIndicator(modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text("Restoring from sidecars…")
        } else {
            Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text("Restore from sidecar.json")
        }
    }
    restoreStatus?.let { line ->
        val failed = line.contains("failed", ignoreCase = true)
        Text(
            text = line,
            style = MaterialTheme.typography.bodySmall,
            color = if (failed) {
                MaterialTheme.colorScheme.error
            } else {
                MaterialTheme.colorScheme.primary
            },
            modifier = Modifier.padding(top = 6.dp),
        )
    }

    if (showRestoreConfirm) {
        AlertDialog(
            onDismissRequest = { showRestoreConfirm = false },
            title = { Text("Restore from sidecar.json?") },
            text = {
                Text(
                    text = "Are you sure, this could reset a lot of your metadata!",
                    style = MaterialTheme.typography.bodyMedium,
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showRestoreConfirm = false
                        restoreSeconds = RESTORE_COUNTDOWN_SECS
                        showRestoreCountdown = true
                    },
                ) { Text("Yes") }
            },
            dismissButton = {
                TextButton(onClick = { showRestoreConfirm = false }) { Text("No") }
            },
        )
    }

    if (showRestoreCountdown) {
        LaunchedEffect(showRestoreCountdown) {
            while (restoreSeconds > 0) {
                delay(1_000)
                restoreSeconds--
            }
            // Countdown finished — Cancel is gone; start the one-shot restore.
            showRestoreCountdown = false
            state.runRestoreFromSidecars()
        }
        AlertDialog(
            onDismissRequest = { showRestoreCountdown = false },
            title = { Text("Restore starting…") },
            text = {
                Text(
                    text = "Restore begins in $restoreSeconds second(s). " +
                        "Cancel now to keep your current metadata untouched.",
                    style = MaterialTheme.typography.bodyMedium,
                )
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { showRestoreCountdown = false }) { Text("Cancel") }
            },
        )
    }
}

/** Bail-out window before a T16 restore starts (user: 10 seconds). */
private const val RESTORE_COUNTDOWN_SECS = 10

@Composable
private fun AboutSection() {
    SectionTitle("About")
    Text(
        text = "Slotify — playlists in, your own files out. " +
            "Desktop target for development; Android build shares this code. " +
            "Fuzzy matching ported from Parachord (MIT).",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LegalSection(onOpenNotice: () -> Unit) {
    var showYtDlpLegal by remember { mutableStateOf(false) }
    var showAltLegal by remember { mutableStateOf(false) }
    HorizontalDivider()
    SectionTitle("Legal")

    OutlinedButton(
        onClick = { onOpenNotice() },
        modifier = Modifier.fillMaxWidth(),
    ) { Text("Responsible use & legal notice") }

    Text(
        text = "Usage, copyright and legal guidance for the download integration.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    OutlinedButton(
        onClick = { showYtDlpLegal = true },
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text("yt-dlp usage and legal guidance")
    }
    if (showYtDlpLegal) {
        AlertDialog(
            onDismissRequest = { showYtDlpLegal = false },
            title = {
                Text("yt-dlp Usage, Copyright and Legal Guidance")
            },
            text = {
                Column(
                    Modifier
                        .heightIn(max = 520.dp)
                        .verticalScroll(rememberScrollState()),
                ) {
                    Text(
                        text = YT_DLP_LEGAL_TEXT,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { showYtDlpLegal = false }) {
                    Text("Close")
                }
            },
        )
    }

    Text(
        text = "An alternative view of platform terms, caching and consumer rights.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    OutlinedButton(
        onClick = { showAltLegal = true },
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text("A different legal perspective")
    }
    if (showAltLegal) {
        AlertDialog(
            onDismissRequest = { showAltLegal = false },
            title = {
                Text("A different legal perspective")
            },
            text = {
                Column(
                    Modifier
                        .heightIn(max = 520.dp)
                        .verticalScroll(rememberScrollState()),
                ) {
                    Text(
                        text = ALT_LEGAL_PERSPECTIVE_TEXT,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { showAltLegal = false }) {
                    Text("Close")
                }
            },
        )
    }
}

/**
 * Full yt-dlp usage/copyright guidance shown from Settings (user-supplied
 * copy, kept verbatim).
 */
private val YT_DLP_LEGAL_TEXT = """
# yt-dlp Usage, Copyright and Legal Guidance

## 1. About yt-dlp

This application may provide integration with yt-dlp, an open-source, general-purpose media downloading tool.

yt-dlp supports many websites and media sources. It can be used to retrieve audio and video where downloading is authorised or otherwise permitted by applicable law.

The inclusion of yt-dlp functionality does not mean that every source or recording is legally available for download.

## 2. User Responsibility

Users are responsible for ensuring that they have the necessary rights or permissions before downloading or copying copyrighted material.

Appropriate uses may include:

- Downloading recordings that you own or have created.
- Downloading public-domain recordings.
- Downloading music explicitly offered for download by its creator or rights holder.
- Downloading Creative Commons material in accordance with its licence conditions.
- Downloading recordings where the copyright owner has expressly granted permission.
- Other downloading activities permitted by applicable law.

Users should not assume that a recording is free to download merely because it is publicly accessible or can be played without payment.

## 3. YouTube and Other Streaming Services

YouTube's Terms of Service generally restrict downloading content except through authorised functionality or with the necessary permissions.

A YouTube Premium subscription does not grant a general right to extract audio files from videos. Its offline-download facility is intended for playback within YouTube's own applications.

Using third-party software such as yt-dlp to extract copyrighted recordings without authorisation may violate the streaming service's terms and potentially copyright law.

Whether a particular private copy qualifies for a copyright exception depends on the applicable jurisdiction and circumstances.

In Thailand, for example, Section 32 of the Copyright Act contains certain exceptions for personal use. However, these are subject to limitations, including not conflicting with normal exploitation of the work or unreasonably prejudicing the copyright owner's legitimate rights. This is not a blanket permission to download copyrighted music.

## 4. Copyright and Distribution

Downloading and retaining a recording for personal listening is legally distinct from distributing or commercially exploiting it.

Users should not assume that keeping a recording private, not charging money, or not using it commercially automatically makes an otherwise unauthorised download lawful.

Redistributing copyrighted recordings, uploading them to public libraries, sharing them with others or selling copies may create additional copyright liability.

## 5. What This Application Provides

This application is primarily a personal music management and playback tool.

Its functionality may include:

- Playing locally stored audio files.
- Managing personal music collections.
- Creating and maintaining playlists.
- Analysing audio characteristics and loudness.
- Applying playback equalisation and dynamics processing.
- Integrating with external media retrieval tools.

The application does not grant users copyright ownership, download permissions or licences to material available through external services.

The presence of a downloading feature should not be interpreted as an endorsement or guarantee that downloading from a particular source is permitted.

## 6. Open-Source Software and Liability

yt-dlp is an independent open-source project. It is not developed, endorsed or officially supported by YouTube.

This application does not represent that every use of yt-dlp is lawful or authorised.

Users are responsible for complying with the terms of the services they access, the licences attached to individual recordings and applicable copyright legislation.

## 7. Important Notice

Use downloading functionality only for recordings that you own, have permission to download, are expressly offered for download, or that you are otherwise legally entitled to obtain.

When uncertain, consult the relevant rights holder or choose an authorised download source.

**The user is responsible for determining whether their downloading activities are lawful.**
""".trimIndent()

/**
 * Alternative legal-perspective essay shown from Settings (user-supplied
 * copy, kept verbatim).
 */
private val ALT_LEGAL_PERSPECTIVE_TEXT = """
    1. Separation of Platform Hosting from Underlying Value Creation

        Lack of Proprietary Authorship: Dominant platforms like YouTube and Facebook function as intermediaries, not authors. Creators supply the intellectual property, and viewers supply the attention. Hosting and distribution infrastructure do not automatically confer an absolute, perpetual right to dictate every technical parameter of how end-users consume publicly accessible works.

        Redundancy of Compensation: Platforms already extract immense economic value from their intermediary role through advertising (e.g., YouTube’s ${'$'}36.1 billion in 2024 ad revenue) and subscription tiers. Attempting to leverage technical restrictions and terms of service to control downstream user consumption represents an overreach beyond fair compensation for hosting.

    2. Abuse of Market Dominance and Digital Lock-In

        Unconscionable Bargaining Asymmetry: Regulatory findings—such as the 2025 French competition authority (Autorité de la concurrence) report showing 80% of creators feel they have weak or very weak bargaining power—confirm that these platforms operate as de facto monopolies or oligopolies. Terms of service are non-negotiable contracts of adhesion imposed on both creators and consumers.

        Artificial Switching Costs: As recognized by the OECD, platforms weaponize accumulated catalogues, metadata, and network effects to create digital lock-in. Restricting users from utilizing independent media players or maintaining interoperable libraries artificially suppresses competition and forces consumers to remain captive to the platform’s proprietary ecosystem.

    3. Direct Financial Harm via Forced Bandwidth Consumption

        Shifting Transmission Costs onto Consumers: Prohibiting local caching forces users on metered or limited data plans to repeatedly download identical data streams. This imposes a direct, avoidable financial burden on the consumer purely to preserve the platform’s control over distribution and ad-delivery metrics.

        Technical Hypocrisy: Platforms already utilize temporary local caching within their own proprietary players to optimize delivery (a technical reality acknowledged in UK judicial findings). The legal and commercial friction is not about the act of caching itself, but about who controls the cache. Denying a consumer the right to manage a temporary local cache for private, non-commercial playback of publicly available material is economically unreasonable and serves no legitimate copyright-protection purpose.

    4. Consumer Sovereignty and Fair Use Principles

        Distinction Between Infringement and Personal Utility: A consumer’s right to privately organize, cache, and play back publicly accessible media without incurring punitive data costs is distinct from commercial piracy or copyright infringement.

        Right to Interoperability: Just as data portability and interoperability are recognized competition remedies for creators, consumers possess a legitimate interest in decoupling their personal media experience from the underlying host—allowing them to use third-party interfaces and local storage to manage content they are already permitted to view.
""".trimIndent()

@Composable
private fun SectionTitle(text: String) {
    Text(text = text, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
}
