package com.slotify.app.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.slotify.app.data.Metaplaylist
import com.slotify.app.model.AppPlaylist
import com.slotify.app.model.LocalTrack

enum class AddTargetTab { PLAYLISTS, METAPLAYS }

/**
 * Create-new / add-to-existing for one library song.
 * Tabs switch destination: normal playlists vs metaplaylists (MetaPlay).
 * [allowPlaylists]=false forces the MetaPlay tab (artist/album +).
 */
@Composable
fun AddToPlaylistDialog(
    track: LocalTrack,
    playlists: List<AppPlaylist>,
    metaplaylists: List<Metaplaylist> = emptyList(),
    lastAddedId: String? = null,
    allowPlaylists: Boolean = true,
    initialTab: AddTargetTab = AddTargetTab.PLAYLISTS,
    onCreate: (name: String) -> Unit,
    onAdd: (playlistId: String) -> Unit,
    onCreateMetaplay: (name: String) -> Unit,
    onAddMetaplay: (metaplayId: String) -> Unit,
    onDismiss: () -> Unit,
) {
    var newName by remember { mutableStateOf("") }
    var tab by remember(allowPlaylists, initialTab) {
        mutableStateOf(if (allowPlaylists) initialTab else AddTargetTab.METAPLAYS)
    }
    val sorted = remember(playlists, lastAddedId) {
        playlists.sortedWith(compareByDescending { it.id == lastAddedId })
    }
    val metaSorted = remember(metaplaylists) {
        metaplaylists.sortedByDescending { it.lastAddedAtEpochMs }
    }
    val onMetaTab = tab == AddTargetTab.METAPLAYS || !allowPlaylists

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(if (onMetaTab) "Add to MetaPlay" else "Add to playlist")
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = "“${track.displayTitle}” — create new or pick an existing list.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (allowPlaylists) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = !onMetaTab,
                            onClick = { tab = AddTargetTab.PLAYLISTS },
                            label = { Text("Playlists") },
                        )
                        FilterChip(
                            selected = onMetaTab,
                            onClick = { tab = AddTargetTab.METAPLAYS },
                            label = { Text("MetaPlaylists") },
                        )
                    }
                }
                OutlinedTextField(
                    value = newName,
                    onValueChange = { newName = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = {
                        Text(if (onMetaTab) "New MetaPlay name" else "New playlist name")
                    },
                    singleLine = true,
                )
                OutlinedButton(
                    onClick = {
                        val name = newName.trim()
                        if (onMetaTab) onCreateMetaplay(name) else onCreate(name)
                    },
                    enabled = newName.trim().isNotEmpty(),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(if (onMetaTab) "Create new MetaPlay" else "Create new playlist")
                }
                HorizontalDivider()
                if (onMetaTab) {
                    if (metaSorted.isEmpty()) {
                        Text(
                            text = "No MetaPlaylists yet — create one above.",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    } else {
                        LazyColumn(
                            modifier = Modifier
                                .heightIn(max = 360.dp)
                                .fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            items(metaSorted, key = { it.id }) { mp ->
                                Text(
                                    text = "${mp.name} · ${mp.memberSummary()}",
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable { onAddMetaplay(mp.id) }
                                        .padding(vertical = 10.dp, horizontal = 4.dp),
                                    style = MaterialTheme.typography.bodyMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                } else {
                    if (sorted.isEmpty()) {
                        Text(
                            text = "No existing playlists yet.",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    } else {
                        LazyColumn(
                            modifier = Modifier
                                .heightIn(max = 360.dp)
                                .fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            items(sorted, key = { it.id }) { pl ->
                                val isLast = pl.id == lastAddedId
                                Text(
                                    text = buildString {
                                        append(pl.name)
                                        append(" (${pl.resolvedTracks.size})")
                                        if (isLast) append(" · last added")
                                    },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable { onAdd(pl.id) }
                                        .padding(vertical = 10.dp, horizontal = 4.dp),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = if (isLast) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.onSurface
                                    },
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Close") }
        },
    )
}
