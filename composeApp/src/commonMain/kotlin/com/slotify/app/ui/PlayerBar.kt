package com.slotify.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.slotify.app.data.MetaplayMode
import com.slotify.app.metadata.currentLyricLine
import com.slotify.app.metadata.parseSyncedLyrics
import com.slotify.app.playback.PlaybackMode
import com.slotify.app.playback.isArtistMode
import com.slotify.app.state.AppCoordinator

/** Soft purple-pink for the inline lyric — quiet against the dark scheme. */
private val InlineLyricColor = Color(0xFFCE93D8)

@Composable
fun PlayerBar(state: AppCoordinator) {
    val nowPlaying by state.nowPlaying.collectAsState()
    val snapshot by state.playerSnapshot.collectAsState()
    val playbackMode by state.playbackMode.collectAsState()
    val activeMetaplayId by state.activeMetaplayId.collectAsState()
    val metaplaylists by state.metaplaylists.collectAsState()
    val playlists by state.playlists.collectAsState()
    val ui by state.ui.collectAsState()
    val queueView by state.queueView.collectAsState()
    val previousDisabled by state.previousDisabled.collectAsState()
    val metaRevision by state.metadataRevision.collectAsState()
    val waveformData by state.waveformData.collectAsState()
    val now = nowPlaying
    val isIdle = now == null
    val detailMetaId = ui.detailMetaplayId
    val detailPlaylistId = ui.detailPlaylistId
    if (isIdle && detailMetaId == null && detailPlaylistId == null) return

    // Fold/linear/shuffle when a MetaPlay session owns the queue **or** the
    // MetaPlay screen is open (so fold is selectable before the first Play).
    val focusedMetaplayId = activeMetaplayId
        ?: detailMetaId
        ?: if (ui.metaPlayOpen) metaplaylists.firstOrNull()?.id else null
    val showMetaplayMode = focusedMetaplayId != null &&
        (activeMetaplayId != null || detailMetaId != null || ui.metaPlayOpen)
    val activeMetaplay = remember(focusedMetaplayId, metaplaylists) {
        metaplaylists.find { it.id == focusedMetaplayId }
    }
    val detailPlaylist = remember(detailPlaylistId, playlists) {
        detailPlaylistId?.let { id -> playlists.find { it.id == id } }
    }
    val metaplayMode = if (showMetaplayMode) activeMetaplay?.mode else null
    val displayTitle = nowPlaying?.title
        ?: detailMetaId?.let { activeMetaplay?.name }
        ?: detailPlaylist?.name
        ?: "Ready"

    var seekValue by remember { mutableStateOf<Float?>(null) }
    var showQueue by remember { mutableStateOf(false) }
    val duration = snapshot.durationMs.coerceAtLeast(0L)
    val position = (seekValue?.let { (it * duration).toLong() } ?: snapshot.positionMs)
        .coerceIn(0L, duration.takeIf { it > 0 } ?: Long.MAX_VALUE)
    val progressFraction = if (duration > 0) position.toFloat() / duration else 0f

    // Display-only: reads whatever the info panel already stored. Playback
    // never triggers a fetch (user opens "i" for that).
    // Lyrics live under the durable `lib:<path>` key — playlist queue entries
    // still carry the remote/bootstrap trackKey, so resolve via path first.
    val playingEntry = queueView.playing
    val trackKey = playingEntry?.path
        ?.takeIf { it.isNotBlank() }
        ?.let { com.slotify.app.metadata.canonicalTrackKey(it) }
        ?: playingEntry?.trackKey
    val lyricLines = remember(trackKey, metaRevision) {
        trackKey?.let { key ->
            val lyrics = state.metadataFor(key)?.lyrics
                // Fallback: queue/bootstrap key (unmatched remote rows).
                ?: playingEntry?.trackKey?.let { state.metadataFor(it)?.lyrics }
            parseSyncedLyrics(lyrics)
        } ?: emptyList()
    }
    val lyricLine = currentLyricLine(lyricLines, position)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp),
    ) {
        WaveformSlider(
            valueFraction = progressFraction,
            waveformData = waveformData,
            enabled = duration > 0,
            onSeek = { seekValue = it },
            onSeekFinished = { fraction ->
                if (duration > 0) state.seekTo((fraction * duration).toLong())
                seekValue = null
            },
            modifier = Modifier.fillMaxWidth(),
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // Title and lyric share one line: a live lyric takes the whole row
            // (phone width is too tight for both); title returns in gaps.
            if (lyricLine != null) {
                Text(
                    text = lyricLine,
                    style = MaterialTheme.typography.bodyMedium,
                    fontStyle = FontStyle.Italic,
                    color = InlineLyricColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .weight(1f)
                        .clickable { state.engageCurrentFollow() }
                        .semantics { contentDescription = "Show current song in playlist or library" },
                )
            } else {
                Text(
                    text = displayTitle,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .weight(1f)
                        .then(
                            if (!isIdle) {
                                Modifier
                                    .clickable { state.engageCurrentFollow() }
                                    .semantics { contentDescription = "Show current song in playlist or library" }
                            } else {
                                Modifier
                            },
                        ),
                )
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = if (now != null) {
                    "${now.artist} · ${formatMs(position)} / ${formatMs(duration)}"
                } else {
                    "Ready · 0:00 / 0:00"
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(4.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(0.dp)) {
                IconButton(
                    onClick = {
                        // showMetaplayMode implies focusedMetaplayId != null
                        val metaId = if (showMetaplayMode) focusedMetaplayId else null
                        if (metaId != null) {
                            state.cycleMetaplayMode(metaId)
                        } else {
                            state.cyclePlaybackMode()
                        }
                    },
                    modifier = Modifier.size(40.dp),
                ) {
                    when {
                        metaplayMode == MetaplayMode.FOLD_LINEAR -> Box(
                            modifier = Modifier.semantics { contentDescription = "Mode: fold linear" },
                        ) {
                            FoldCraneIcon(tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        }

                        metaplayMode == MetaplayMode.FOLD_SHUFFLE -> Box(
                            modifier = Modifier.semantics { contentDescription = "Mode: fold shuffle" },
                        ) {
                            // Same crane, different colour — fold shuffle vs fold linear.
                            FoldCraneIcon(tint = MaterialTheme.colorScheme.tertiary)
                        }

                        metaplayMode == MetaplayMode.LINEAR -> Box(
                            modifier = Modifier.semantics { contentDescription = "Mode: linear" },
                        ) {
                            LinearModeIcon(tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        }

                        metaplayMode == MetaplayMode.SHUFFLE -> Icon(
                            Icons.Default.Shuffle,
                            contentDescription = "Mode: shuffle",
                            tint = MaterialTheme.colorScheme.primary,
                        )

                        playbackMode == PlaybackMode.LINEAR -> {
                            // Two non-crossing lines: clearly "straight / not shuffled".
                            Box(modifier = Modifier.semantics { contentDescription = "Mode: linear" }) {
                                LinearModeIcon(tint = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }

                        else -> Box {
                            Icon(
                                Icons.Default.Shuffle,
                                contentDescription = when (playbackMode) {
                                    PlaybackMode.SHUFFLE -> "Mode: shuffle"
                                    PlaybackMode.ARTIST_2 -> "Mode: artist shuffle, 2 per artist"
                                    PlaybackMode.ARTIST_ALL -> "Mode: artist shuffle, all per artist"
                                    PlaybackMode.LINEAR -> "Mode: linear"
                                },
                                tint = MaterialTheme.colorScheme.primary,
                            )
                            if (playbackMode.isArtistMode()) {
                                Text(
                                    text = if (playbackMode == PlaybackMode.ARTIST_2) "2" else "★",
                                    color = MaterialTheme.colorScheme.primary,
                                    fontSize = 9.sp,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier
                                        .align(Alignment.BottomEnd)
                                        .offset(x = 6.dp, y = 5.dp),
                                )
                            }
                        }
                    }
                }
                IconButton(
                    onClick = { state.previous() },
                    enabled = !isIdle && !previousDisabled,
                    modifier = Modifier.size(40.dp),
                ) {
                    Icon(Icons.Default.SkipPrevious, contentDescription = "Previous")
                }
                FilledIconButton(
                    onClick = {
                        if (isIdle) state.playIdleContext() else state.togglePlay()
                    },
                ) {
                    Icon(
                        imageVector = if (snapshot.isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                        contentDescription = if (snapshot.isPlaying) "Pause" else "Play",
                    )
                }
                IconButton(
                    onClick = { state.next() },
                    enabled = !isIdle,
                    modifier = Modifier.size(40.dp),
                ) {
                    Icon(Icons.Default.SkipNext, contentDescription = "Next")
                }
                IconButton(onClick = { showQueue = true }, modifier = Modifier.size(40.dp)) {
                    Icon(Icons.AutoMirrored.Filled.QueueMusic, contentDescription = "Up next")
                }
            }
        }
        snapshot.error?.let { err ->
            Text(
                text = err,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(bottom = 4.dp),
            )
        }
        Spacer(Modifier.height(2.dp))
        if (showQueue) {
            QueueSheet(state = state, onDismiss = { showQueue = false })
        }
    }
}

/** Two parallel non-crossing lines — the "linear / not shuffled" mode glyph. */
@Composable
private fun LinearModeIcon(tint: Color) {
    Canvas(modifier = Modifier.size(24.dp)) {
        val stroke = 2.dp.toPx()
        val left = 3.dp.toPx()
        val right = 21.dp.toPx()
        drawLine(
            color = tint,
            start = Offset(left, 9.dp.toPx()),
            end = Offset(right, 9.dp.toPx()),
            strokeWidth = stroke,
            cap = StrokeCap.Round,
        )
        drawLine(
            color = tint,
            start = Offset(left, 15.dp.toPx()),
            end = Offset(right, 15.dp.toPx()),
            strokeWidth = stroke,
            cap = StrokeCap.Round,
        )
    }
}

/**
 * Origami paper-crane glyph for MetaPlay fold modes.
 * Fold linear uses neutral tint; fold shuffle uses a different colour (caller).
 */
@Composable
private fun FoldCraneIcon(tint: Color) {
    Canvas(modifier = Modifier.size(24.dp)) {
        val w = size.width
        val h = size.height
        val stroke = 1.6.dp.toPx()

        val body = Path().apply {
            moveTo(w * 0.48f, h * 0.38f)
            lineTo(w * 0.72f, h * 0.55f)
            lineTo(w * 0.48f, h * 0.78f)
            lineTo(w * 0.28f, h * 0.55f)
            close()
        }
        drawPath(body, color = tint, style = Stroke(width = stroke))

        val wing = Path().apply {
            moveTo(w * 0.48f, h * 0.42f)
            lineTo(w * 0.12f, h * 0.28f)
            lineTo(w * 0.30f, h * 0.58f)
        }
        drawPath(wing, color = tint, style = Stroke(width = stroke))

        val wingR = Path().apply {
            moveTo(w * 0.52f, h * 0.42f)
            lineTo(w * 0.90f, h * 0.26f)
            lineTo(w * 0.68f, h * 0.58f)
        }
        drawPath(wingR, color = tint, style = Stroke(width = stroke))

        val head = Path().apply {
            moveTo(w * 0.48f, h * 0.38f)
            lineTo(w * 0.38f, h * 0.16f)
            lineTo(w * 0.54f, h * 0.32f)
        }
        drawPath(head, color = tint, style = Stroke(width = stroke))

        val tail = Path().apply {
            moveTo(w * 0.52f, h * 0.72f)
            lineTo(w * 0.78f, h * 0.90f)
            lineTo(w * 0.58f, h * 0.76f)
        }
        drawPath(tail, color = tint, style = Stroke(width = stroke))
    }
}

fun formatMs(ms: Long): String {
    if (ms <= 0) return "0:00"
    val totalSeconds = ms / 1000
    val m = totalSeconds / 60
    val s = totalSeconds % 60
    return "$m:${s.toString().padStart(2, '0')}"
}
