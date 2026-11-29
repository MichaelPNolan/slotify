package com.slotify.app.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.decodeToImageBitmap
import com.slotify.app.data.readArtworkCache
import com.slotify.app.data.resolveSymlinkTarget
import com.slotify.app.net.createHttpClient
import io.ktor.client.call.body
import io.ktor.client.request.get
import com.slotify.app.metadata.searchTitle
import com.slotify.app.match.Matcher
import com.slotify.app.model.ResolvedPlaylistTrack
import com.slotify.app.state.AppState

/**
 * Collapsible track-info panel above the track list: shows stored metadata,
 * fetches it via MusicMeta when missing, and offers a playlist backfill.
 * Dismiss with the ✕ or a downward swipe on the header.
 */
@Composable
fun TrackInfoPanel(
    state: AppState,
    row: ResolvedPlaylistTrack,
    batchStatus: String?,
    onBatch: () -> Unit,
    onClose: () -> Unit,
) {
    val key = remember(row) { Matcher.trackKey(row.remote) }
    val metaRevision by state.metadataStore.revision.collectAsState()
    val meta = remember(metaRevision, key) { state.metadataStore.get(key) }
    var fetching by remember(key) { mutableStateOf(false) }
    var failed by remember(key) { mutableStateOf(false) }
    var retryTick by remember(key) { mutableStateOf(0) }
    var artBitmap by remember(key) { mutableStateOf<ImageBitmap?>(null) }
    var showTitleEdit by remember(key) { mutableStateOf(false) }

    LaunchedEffect(key, retryTick) {
        if (state.metadataStore.get(key) != null) {
            // Metadata known — make sure artwork is persisted for the backdrop
            // (earlier sessions fetched metadata before the cache existed).
            state.ensureArtworkForRow(row)
            return@LaunchedEffect
        }
        fetching = true
        failed = false
        state.enrichRow(row)
        fetching = false
        failed = state.metadataStore.get(key) == null
    }

    // Artwork image: cached beside the file first, else fetch the URL (the
    // file may already carry its own image — this copy is display-only).
    LaunchedEffect(key, meta?.artworkUrl, metaRevision) {
        val resolved = row.match?.local?.filePath?.let {
            resolveSymlinkTarget(it)
        }
        val bytes = resolved?.let { readArtworkCache(it) }
            ?: meta?.artworkUrl?.let { url ->
                runCatching {
                    createHttpClient().get(url).body<ByteArray>()
                }.getOrNull()
            }
        artBitmap = bytes?.let { runCatching { it.decodeToImageBitmap() }.getOrNull() }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .fillMaxHeight()
            .background(
                MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                MaterialTheme.shapes.medium,
            )
            .pointerInput(Unit) {
                detectVerticalDragGestures { _, dragAmount ->
                    if (dragAmount > 24f) onClose()
                }
            }
            .padding(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = "Track info",
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.weight(1f),
            )
            OutlinedButton(onClick = onBatch) {
                Text(if (batchStatus != null) "Stop" else "Playlist metadata…")
            }
            IconButton(onClick = onClose) {
                Icon(Icons.Default.Close, contentDescription = "Close track info")
            }
        }
        if (batchStatus != null) {
            Text(
                text = batchStatus,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary,
            )
        }
        HorizontalDivider(Modifier.padding(vertical = 6.dp))
        when {
            meta != null -> Box(Modifier.fillMaxWidth().weight(1f)) {
                // Image fills the right half (left edge at the middle) and
                // the full height of the metadata area.
                if (artBitmap != null) {
                    Image(
                        bitmap = artBitmap!!,
                        contentDescription = "Artwork",
                        contentScale = androidx.compose.ui.layout.ContentScale.Crop,
                        modifier = Modifier
                            .align(Alignment.CenterEnd)
                            .fillMaxWidth(0.5f)
                            .fillMaxHeight(),
                    )
                }
                // Text is limited to the left half of the metadata area.
                MetadataFields(
                    meta.title.ifBlank { row.remote.name },
                    meta.artist.ifBlank { row.remote.artistNames },
                    meta,
                    showArtworkUrl = artBitmap == null,
                    modifier = Modifier
                        .fillMaxWidth(if (artBitmap != null) 0.5f else 1f)
                        .fillMaxHeight(),
                )
            }
            fetching -> Text(
                text = "Fetching metadata…",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            failed -> Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "Couldn't fetch metadata",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = { retryTick++ }) { Text("Retry") }
            }
        }
        if (meta != null) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { showTitleEdit = true }) {
                    Text("Edit title")
                }
                if (meta.album.isNotBlank() && !meta.albumRejected) {
                    TextButton(onClick = { state.rejectAlbumName(row) }) {
                        Text("Reject album")
                    }
                }
                if (meta.albumRejected) {
                    Text(
                        text = "Album rejected — won't be searched or shown",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(start = 4.dp),
                    )
                }
            }
        }
        if (meta != null && meta.artworkUrl == null && !meta.artworkRejected) {
            TextButton(
                onClick = { state.searchArtworkAnywhere(row) },
                modifier = Modifier.align(Alignment.End),
            ) {
                Text("Search other artwork sources")
            }
        }
        if (meta != null && !meta.artworkRejected &&
            (meta.artworkUrl != null || artBitmap != null)
        ) {
            TextButton(
                onClick = { state.rejectArtwork(row) },
                modifier = Modifier.align(Alignment.End),
            ) {
                Text("Reject artwork")
            }
        }
        if (meta?.artworkRejected == true) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "Artwork rejected",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = { state.refetchArtworkFromOtherSource(row) }) {
                    Text("Search a different metadata source")
                }
            }
        }
        if (showTitleEdit && meta != null) {
            TitleEditDialog(
                row = row,
                state = state,
                currentTitle = meta.title.ifBlank { row.remote.name },
                onDismiss = { showTitleEdit = false },
            )
        }
    }
}

@Composable
private fun TitleEditDialog(
    row: ResolvedPlaylistTrack,
    state: AppState,
    currentTitle: String,
    onDismiss: () -> Unit,
) {
    var draft by remember(currentTitle) { mutableStateOf(searchTitle(currentTitle)) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Edit song title") },
        text = {
            OutlinedTextField(
                value = draft,
                onValueChange = { draft = it },
                label = { Text("Title used for metadata search") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmButton = {
            TextButton(onClick = {
                state.setMetadataTitle(row, draft)
                onDismiss()
            }) { Text("Save") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

@Composable
private fun MetadataFields(
    title: String,
    artist: String,
    meta: com.slotify.app.data.TrackMetadata,
    showArtworkUrl: Boolean = true,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier
            .fillMaxWidth()
            .fillMaxHeight()
            .verticalScroll(rememberScrollState()),
    ) {
        InfoLine("Title", title)
        InfoLine("Artist", artist)
        if (meta.album.isNotBlank()) InfoLine("Album", meta.album)
        if (meta.isrc.isNotBlank()) InfoLine("ISRC", meta.isrc)
        if (meta.genres.isNotEmpty()) InfoLine("Genres", meta.genres.joinToString(", "))
        if (showArtworkUrl && !meta.artworkUrl.isNullOrBlank()) {
            InfoLine("Artwork", meta.artworkUrl)
        }
        if (!meta.lyrics.isNullOrBlank()) {
            Spacer(Modifier.width(0.dp))
            Text(
                text = "Lyrics",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 6.dp),
            )
            Text(
                text = meta.lyrics,
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

@Composable
private fun InfoLine(label: String, value: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(72.dp),
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.weight(1f),
        )
    }
}
