package com.slotify.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.slotify.app.state.AppCoordinator

/**
 * "Up next" queue sheet — tap a row to jump there, arrows reorder, ✕ drops an
 * upcoming entry. The playing row stays pinned (mode rebuilds own it).
 * Loudness chips (0–99) appear when a track is analysed; Radio lookahead
 * shows a live “Analysing…” line and “…” on tracks still in the window.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun QueueSheet(state: AppCoordinator, onDismiss: () -> Unit) {
    val queue by state.queueView.collectAsState()
    val loudnessRev by state.loudnessStore.revision.collectAsState()
    val settings by state.settings.collectAsState()
    val chipsEnabled = settings.showLoudnessChips
    val radioStatus by state.radioLoudnessStatus.collectAsState()
    val radioPaths by state.radioLookaheadPaths.collectAsState()
    val isRadio by state.isRadioMode.collectAsState()
    // Force recomposition when analysis lands mid-session.
    @Suppress("UNUSED_EXPRESSION") loudnessRev

    ModalBottomSheet(onDismissRequest = onDismiss) {
        // Fixed max height + heightIn on the list: weight() inside a wrap-content
        // Column can measure LazyColumn to 0 on Android (empty “Up next”).
        Column(Modifier.fillMaxWidth().heightIn(max = 520.dp)) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Up next",
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f),
                )
                val up = queue.logAhead.size + queue.upcoming.size
                Text(
                    text = if (up == 1) "1 track" else "$up tracks",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (isRadio) {
                Text(
                    text = radioStatus ?: "Radio · preparing loudness…",
                    style = MaterialTheme.typography.bodySmall,
                    color = if (radioStatus?.startsWith("Analysing") == true) {
                        MaterialTheme.colorScheme.tertiary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp),
                )
            }
            HorizontalDivider()
            if (queue.items.isEmpty() && queue.logAhead.isEmpty()) {
                Text(
                    text = "Queue is empty",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(16.dp),
                )
            } else if (queue.logAhead.isEmpty() && queue.upcoming.isEmpty() &&
                queue.currentIndex >= queue.items.lastIndex
            ) {
                Text(
                    text = "End of queue",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(16.dp),
                )
            } else {
                LazyColumn(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(max = 420.dp),
                ) {
                    val current = queue.playing
                    if (current != null) {
                        item(key = "now") {
                            val chip = if (chipsEnabled) {
                                state.loudnessChipForPath(current.path)
                            } else {
                                null
                            }
                            QueueRow(
                                title = current.title,
                                artist = current.artist,
                                isPlaying = true,
                                chip = chip,
                                pending = false,
                                onClick = {},
                            )
                        }
                    }
                    // Played-log rows while browsing history; the last one is
                    // the end-of-log marker (red) before the live queue resumes.
                    items(queue.logAhead, key = { "log${it.index}" }) { (logIndex, entry) ->
                        val isLogEnd = logIndex == queue.logAhead.last().index
                        QueueRow(
                            title = entry.title,
                            artist = entry.artist,
                            isPlaying = false,
                            isLogEnd = isLogEnd,
                            onClick = { state.playLogItem(logIndex) },
                        )
                    }
                    if (queue.upcoming.isNotEmpty()) {
                        item(key = "hdr") {
                            Text(
                                text = "Next",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(
                                    horizontal = 16.dp,
                                    vertical = 6.dp,
                                ),
                            )
                        }
                    }
                    items(queue.upcoming, key = { it.index }) { (index, entry) ->
                        val upcoming = queue.upcoming
                        val pos = upcoming.indexOfFirst { it.index == index }
                        val chip = if (chipsEnabled) {
                            state.loudnessChipForPath(entry.path)
                        } else {
                            null
                        }
                        val pending = chip == null &&
                            entry.path in radioPaths &&
                            isRadio
                        QueueRow(
                            title = entry.title,
                            artist = entry.artist,
                            isPlaying = false,
                            chip = chip,
                            pending = pending,
                            onClick = { state.playQueueItem(index) },
                            onMoveUp = if (pos > 0) {
                                { state.moveQueueItem(index, upcoming[pos - 1].index) }
                            } else {
                                null
                            },
                            onMoveDown = if (pos < upcoming.lastIndex) {
                                { state.moveQueueItem(index, upcoming[pos + 1].index) }
                            } else {
                                null
                            },
                            onRemove = { state.removeQueueItem(index) },
                        )
                    }
                }
            }
            Spacer(Modifier.width(0.dp))
        }
    }
}

@Composable
private fun QueueRow(
    title: String,
    artist: String,
    isPlaying: Boolean,
    chip: Int? = null,
    pending: Boolean = false,
    isLogEnd: Boolean = false,
    onClick: () -> Unit,
    onMoveUp: (() -> Unit)? = null,
    onMoveDown: (() -> Unit)? = null,
    onRemove: (() -> Unit)? = null,
) {
    Row(
        Modifier.fillMaxWidth().clickable(enabled = !isPlaying) { onClick() }.padding(
            horizontal = 16.dp,
            vertical = 4.dp,
        ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = Icons.Default.GraphicEq,
            contentDescription = if (isPlaying) "Playing" else null,
            tint = if (isPlaying) MaterialTheme.colorScheme.tertiary
            else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0f),
            modifier = Modifier.size(18.dp),
        )
        Spacer(Modifier.width(8.dp))
        Column(Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = if (isPlaying) FontWeight.SemiBold else FontWeight.Normal,
                color = if (isLogEnd) MaterialTheme.colorScheme.error
                else MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (artist.isNotBlank()) {
                Text(
                    text = artist,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        when {
            chip != null -> ChipBadge(text = chip.toString(), pending = false)
            pending -> ChipBadge(text = "…", pending = true)
        }
        if (onMoveUp != null) {
            IconButton(onClick = onMoveUp, modifier = Modifier.size(32.dp)) {
                Icon(
                    Icons.Default.ArrowUpward,
                    contentDescription = "Move up",
                    modifier = Modifier.size(18.dp),
                )
            }
        }
        if (onMoveDown != null) {
            IconButton(onClick = onMoveDown, modifier = Modifier.size(32.dp)) {
                Icon(
                    Icons.Default.ArrowDownward,
                    contentDescription = "Move down",
                    modifier = Modifier.size(18.dp),
                )
            }
        }
        if (onRemove != null) {
            IconButton(onClick = onRemove, modifier = Modifier.size(32.dp)) {
                Icon(
                    Icons.Default.Close,
                    contentDescription = "Remove from queue",
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}

@Composable
private fun ChipBadge(text: String, pending: Boolean) {
    val bg = if (pending) {
        MaterialTheme.colorScheme.tertiary.copy(alpha = 0.20f)
    } else {
        MaterialTheme.colorScheme.surfaceVariant
    }
    val fg = if (pending) {
        MaterialTheme.colorScheme.tertiary
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }
    Text(
        text = text,
        style = MaterialTheme.typography.labelSmall,
        color = fg,
        modifier = Modifier
            .padding(horizontal = 6.dp)
            .background(bg, MaterialTheme.shapes.small)
            .padding(horizontal = 4.dp, vertical = 1.dp),
    )
}
