package com.slotify.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.slotify.app.loudness.supportsLoudnessBalance
import com.slotify.app.state.AppCoordinator
import com.slotify.app.loudness.loudnessTargetPlaylistId
import com.slotify.app.loudness.showLoudnessAnalyseButton
import kotlinx.coroutines.delay

/**
 * Volume control (every tab). The slider is hidden behind the volume icon
 * (tap to reveal, auto-hides after ~4s idle) so stray taps cannot drag the
 * volume down. Right of the slider:
 * - Playing → loudness remedy text with a live “reduction” bar behind it
 *   (Rust/ExoPlayer GR from `sdp_*`; always 0 on Android PLATFORM — no mic).
 * - Paused → Analyse loudness / Stop analysis.
 */
@Composable
fun VolumeControl(state: AppCoordinator) {
    val volume by state.volume.collectAsState()
    val loudness by state.loudnessBar.collectAsState()
    val playerSnap by state.playerSnapshot.collectAsState()
    val ui by state.ui.collectAsState()
    val activePlaylistId by state.activePlaylistId.collectAsState()
    val loudnessStatus by state.loudnessStatus.collectAsState()
    val reduction by state.reductionMeter.collectAsState()

    var sliderVisible by remember { mutableStateOf(false) }
    var sliderTouch by remember { mutableStateOf(0) }
    LaunchedEffect(sliderVisible, sliderTouch) {
        if (sliderVisible) {
            delay(4_000)
            sliderVisible = false
        }
    }

    // Prefer the open playlist detail over last-played (user opened AusCockRock
    // but playback was still Thai Orathai — old bug analysed the wrong list).
    val analyseTargetId = loudnessTargetPlaylistId(
        // Only an *visible* detail counts — the id is kept while the user is
        // on Settings/Library so back-navigation can restore it.
        openDetailPlaylistId = if (ui.tab == com.slotify.app.state.Tab.PLAYLISTS) {
            ui.detailPlaylistId
        } else {
            null
        },
        activePlaybackPlaylistId = activePlaylistId,
    )

    val analysisRunning = loudnessStatus != null &&
        !loudnessStatus!!.startsWith("Loudness done") &&
        !loudnessStatus!!.startsWith("Loudness cancelled") &&
        !loudnessStatus!!.startsWith("Loudness failed") &&
        !loudnessStatus!!.startsWith("All tracks")
    val stopping = loudnessStatus?.startsWith("Stopping analysis") == true
    // Playlist **or** live non-playlist session (album / artist / library source).
    val hasAnalysable = analyseTargetId != null ||
        activePlaylistId != null ||
        playerSnap.currentPath != null ||
        state.currentSourceHasLoudnessTracks()
    val showAnalyse = showLoudnessAnalyseButton(
        isPlaying = playerSnap.isPlaying,
        hasAnalysableSource = hasAnalysable,
        loudnessSupported = supportsLoudnessBalance(),
    )
    val isRadio by state.isRadioMode.collectAsState()
    val radioStatus by state.radioLoudnessStatus.collectAsState()
    // Live Radio line under the volume row — show whenever library Radio is on,
    // even before the worker has a detailed status (so the mode is recognizable).
    val radioLine = when {
        !isRadio || showAnalyse -> null
        radioStatus != null -> radioStatus
        activePlaylistId == null -> "Radio · preparing loudness…"
        else -> null
    }

    Column {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = { sliderVisible = !sliderVisible }) {
                Icon(
                    imageVector = if (volume <= 0.001f) {
                        Icons.AutoMirrored.Filled.VolumeOff
                    } else {
                        Icons.AutoMirrored.Filled.VolumeUp
                    },
                    contentDescription = if (sliderVisible) "Hide volume" else "Show volume",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (sliderVisible) {
                Spacer(Modifier.width(4.dp))
                Slider(
                    value = volume,
                    onValueChange = {
                        sliderTouch++
                        state.setVolume(it, persist = false)
                    },
                    onValueChangeFinished = {
                        sliderTouch++
                        state.setVolume(state.volume.value, persist = true)
                    },
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = "${(volume * 100).toInt()}%",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.width(40.dp),
                )
            }
            if (showAnalyse) {
                TextButton(
                    onClick = {
                        if (stopping) return@TextButton
                        if (analysisRunning) {
                            state.cancelLoudnessBackfill()
                        } else {
                            val id = analyseTargetId
                            if (id != null) state.startLoudnessBackfill(id)
                            else state.startCurrentSourceLoudnessAnalysis()
                        }
                    },
                    enabled = !stopping,
                    modifier = Modifier.weight(1f),
                ) {
                    Text(
                        text = when {
                            stopping -> "Stopping soon"
                            analysisRunning -> "Stop analysis"
                            else -> "Analyse loudness"
                        },
                        style = MaterialTheme.typography.labelMedium,
                        maxLines = 1,
                    )
                }
            } else {
                val labelColor = when {
                    loudness.balanceOff -> MaterialTheme.colorScheme.error
                    loudness.boostDb > 0.05f -> MaterialTheme.colorScheme.tertiary
                    loudness.boostDb < -0.05f -> MaterialTheme.colorScheme.secondary
                    loudness.limiting -> MaterialTheme.colorScheme.secondary
                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                }
                // Bar width tracks live gain reduction (0..1), filling left→right; text on top.
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .padding(start = 4.dp)
                        .height(32.dp)
                        .clip(MaterialTheme.shapes.small)
                        .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    // Live GR from Rust/ExoPlayer only (PLATFORM stays 0 — no RECORD_AUDIO).
                    // Show whenever there is reduction — not only when “Limiting”.
                    if (reduction > 0.01f) {
                        Box(
                            modifier = Modifier
                                .align(Alignment.CenterStart)
                                .fillMaxHeight()
                                .fillMaxWidth(fraction = reduction.coerceIn(0.08f, 1f))
                                .background(
                                    MaterialTheme.colorScheme.secondary.copy(
                                        alpha = 0.40f + 0.45f * reduction,
                                    ),
                                ),
                        )
                    }
                    Text(
                        text = loudness.label,
                        style = MaterialTheme.typography.labelMedium,
                        color = labelColor,
                        maxLines = 1,
                        modifier = Modifier.padding(horizontal = 4.dp),
                    )
                }
            }
        }
        if (radioLine != null) {
            Text(
                text = radioLine,
                style = MaterialTheme.typography.labelSmall,
                color = if (radioLine.startsWith("Analysing")) {
                    MaterialTheme.colorScheme.tertiary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 16.dp),
            )
        }
    }
}
