package com.slotify.app.ui

import com.slotify.app.metadata.TrackMetadata
import com.slotify.app.metadata.allAlbumBans
import com.slotify.app.metadata.isAlbumBanned

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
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
import androidx.compose.ui.unit.sp
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.decodeToImageBitmap
import com.slotify.app.data.resolveSymlinkTarget
import com.slotify.app.library.createCoverArtReader
import com.slotify.app.net.createHttpClient
import io.ktor.client.call.body
import io.ktor.client.request.get
import com.slotify.app.metadata.searchTitle
import com.slotify.app.match.Matcher
import com.slotify.app.model.ResolvedPlaylistTrack
import com.slotify.app.state.AppCoordinator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Collapsible track-info panel above the track list: shows stored metadata,
 * loads it from app JSON when present, fetches via MusicMeta only on a disk
 * miss, and offers a playlist backfill.
 * Dismiss with the ✕ or a downward swipe on the header.
 *
 * Status wording: **Loading metadata…** = reading app-managed JSON;
 * **Fetching metadata…** = internet providers (API).
 *
 * Phone layout: art ~⅓ on the right; left ⅔ is fields + status only.
 * All actions live in one hamburger menu at the bottom of the left column
 * so buttons never squeeze the text.
 */
private enum class DiskStatus { Idle, Loading }
@Composable
fun TrackInfoPanel(
    state: AppCoordinator,
    row: ResolvedPlaylistTrack,
    batchStatus: String?,
    onBatch: () -> Unit,
    onFindEmpty: () -> Unit = {},
    onClose: () -> Unit,
    /** Dropdown label for the batch command (playlist vs MetaPlay member). */
    batchMenuLabel: String = "Playlist metadata…",
    /** Height is owned by the caller (list layout) — do not fill the whole list area. */
    modifier: Modifier = Modifier,
) {
    val key = remember(row) { Matcher.trackKey(row.remote) }
    val metaRevision by state.metadataRevision.collectAsState()
    // Durable read: canonical path key when matched, else bootstrap remote key.
    val localPath = row.match?.local?.filePath
    val meta = remember(metaRevision, key, localPath) {
        state.getMetaForTrack(row)
    }
    val albumSearchStatus by state.albumSearchStatus.collectAsState()
    /**
     * Single artist string for this track: metadata JSON when present
     * (curated / search / seeded); otherwise the same seed order as
     * [AppCoordinator.effectiveArtistName]. Multi-artist is one field (`"A; B"`).
     */
    val displayArtist = row.match?.local?.let { local ->
        state.effectiveArtistName(local)
    } ?: meta?.artist?.trim()?.takeIf {
        it.isNotEmpty() && !it.equals("Unknown artist", ignoreCase = true)
    } ?: row.remote.artistNames.trim().takeIf {
        it.isNotEmpty() && !it.equals("Unknown artist", ignoreCase = true)
    } ?: ""
    /** Disk vs network — “Loading” = app JSON; “Fetching” = internet API. */
    var diskStatus by remember(key) { mutableStateOf(DiskStatus.Idle) }
    var fetching by remember(key) { mutableStateOf(false) }
    var failed by remember(key) { mutableStateOf(false) }
    var retryTick by remember(key) { mutableStateOf(0) }
    var artBitmap by remember(key) { mutableStateOf<ImageBitmap?>(null) }
    var showTitleEdit by remember(key) { mutableStateOf(false) }
    var showAlbumEdit by remember(key) { mutableStateOf(false) }
    var showArtistEdit by remember(key) { mutableStateOf(false) }
    var actionsMenuOpen by remember(key) { mutableStateOf(false) }

    LaunchedEffect(key, retryTick) {
        // Previous track’s finished search must not paint this row’s status line.
        state.clearIdleAlbumSearchStatus()
        // Persist one artist for this file if JSON is still empty (side-effect
        // free path above is display-only until this runs).
        row.match?.local?.let { local ->
            state.seedCanonicalArtistsAsync(listOf(local))
        }
        // Parse multi-artist display string → artists list + multiArtist flag
        // (one chance per open; SQL write when something changes).
        state.ensureArtistListParsed(row)
        // Disk/network work off Main — Android freezes if SQL/HTTP run here.
        diskStatus = DiskStatus.Loading
        fetching = false
        failed = false
        val existing = withContext(Dispatchers.IO) { state.getMetaForTrack(row) }
        if (existing != null) {
            diskStatus = DiskStatus.Idle
            // Metadata known — make sure artwork is persisted for the backdrop
            // (earlier sessions fetched metadata before the cache existed).
            withContext(Dispatchers.IO) { state.ensureArtworkForRow(row) }
            return@LaunchedEffect
        }
        // 2) Miss on disk → check if track already carries album + art (if so, skip
        // network lookup and seed a local-only metadata row for display); otherwise
        // enrich only what is missing without overwriting existing album art.
        diskStatus = DiskStatus.Idle
        fetching = true
        withContext(Dispatchers.IO) { state.enrichRow(row, automatic = true) }
        fetching = false
        val now = withContext(Dispatchers.IO) { state.getMetaForTrack(row) }
        failed = now == null
    }

    // Artwork: track .cover.jpg → embedded → known album art → SQL artworkUrl.
    // All byte work on IO — LaunchedEffect runs on Main (Android freeze if not).
    val browseArtRev by state.browseArtRevision.collectAsState()
    LaunchedEffect(key, meta?.artworkUrl, metaRevision, browseArtRev) {
        val local = row.match?.local
        val resolved = local?.filePath?.let {
            resolveSymlinkTarget(it)
        }
        val bytes = withContext(Dispatchers.IO) {
            resolved?.let { path ->
                com.slotify.app.metadata.resolveSongArtwork(path) { p ->
                    createCoverArtReader().readArt(p)
                }
            }
                ?: local?.let { state.albumArtBytesForTrack(it) }
                ?: meta?.artworkUrl?.let { url ->
                    runCatching {
                        createHttpClient().get(url).body<ByteArray>()
                    }.getOrNull()
                }
        }
        artBitmap = bytes?.let { runCatching { it.decodeToImageBitmap() }.getOrNull() }
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(
                MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                MaterialTheme.shapes.medium,
            )
            .pointerInput(Unit) {
                detectVerticalDragGestures { _, dragAmount ->
                    if (dragAmount > 24f) onClose()
                }
            }
            .padding(horizontal = 8.dp, vertical = 4.dp),
    ) {
        // Thin header: “Track info” + folder path of the matched file.
        val folderPath = localPath?.let { p ->
            p.removePrefix("content://").substringBeforeLast('/', "")
        }.orEmpty()
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(
                text = if (folderPath.isEmpty()) {
                    "Track info"
                } else {
                    "Track info  ·  $folderPath"
                },
                style = MaterialTheme.typography.labelMedium,
                fontSize = 11.sp,
                maxLines = 1,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            IconButton(
                onClick = onClose,
                modifier = Modifier.size(28.dp),
            ) {
                Icon(
                    Icons.Default.Close,
                    contentDescription = "Close track info",
                    modifier = Modifier.size(16.dp),
                )
            }
        }
        if (batchStatus != null) {
            Text(
                text = batchStatus,
                style = MaterialTheme.typography.bodySmall,
                fontSize = 11.sp,
                color = MaterialTheme.colorScheme.primary,
                maxLines = 2,
            )
        }
        HorizontalDivider(Modifier.padding(vertical = 4.dp))
        when {
            meta != null -> Box(Modifier.fillMaxWidth().weight(1f)) {
                // Art: right third. Text + menu: left two-thirds.
                if (artBitmap != null) {
                    Image(
                        bitmap = artBitmap!!,
                        contentDescription = "Artwork",
                        contentScale = androidx.compose.ui.layout.ContentScale.Crop,
                        modifier = Modifier
                            .align(Alignment.CenterEnd)
                            .fillMaxWidth(0.33f)
                            .fillMaxHeight(),
                    )
                }
                Column(
                    modifier = Modifier
                        .fillMaxWidth(if (artBitmap != null) 0.67f else 1f)
                        .fillMaxHeight(),
                ) {
                    MetadataFields(
                        meta.title.ifBlank { row.remote.name },
                        displayArtist,
                        meta,
                        showArtworkUrl = artBitmap == null,
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                    )
                    // Status line — compact, max 2 lines so it never eats the fields.
                    when {
                        meta.albumLocked && albumSearchStatus?.startsWith("Art ") != true &&
                            albumSearchStatus?.startsWith("Album search") != true ->
                            Text(
                                text = "Locked: “${meta.album}”",
                                style = MaterialTheme.typography.bodySmall,
                                fontSize = 10.sp,
                                color = MaterialTheme.colorScheme.tertiary,
                                maxLines = 2,
                                modifier = Modifier.padding(bottom = 1.dp),
                            )
                        albumSearchStatus != null ->
                            Text(
                                text = albumSearchStatus!!,
                                style = MaterialTheme.typography.bodySmall,
                                fontSize = 10.sp,
                                color = MaterialTheme.colorScheme.primary,
                                maxLines = 2,
                                modifier = Modifier.padding(bottom = 1.dp),
                            )
                        meta.album.isBlank() && meta.allAlbumBans().isNotEmpty() ->
                            Text(
                                text = "Album name rejected — search keeps looking",
                                style = MaterialTheme.typography.bodySmall,
                                fontSize = 10.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(bottom = 1.dp),
                            )
                        meta.album.isBlank() ->
                            Text(
                                text = "No album yet",
                                style = MaterialTheme.typography.bodySmall,
                                fontSize = 10.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(bottom = 1.dp),
                            )
                    }
                    // Single hamburger at the bottom of the left column —
                    // keeps every action available without stealing field space.
                    Box(modifier = Modifier.fillMaxWidth()) {
                        IconButton(
                            onClick = { actionsMenuOpen = true },
                            modifier = Modifier
                                .align(Alignment.CenterStart)
                                .size(32.dp),
                        ) {
                            Icon(
                                Icons.Default.MoreVert,
                                contentDescription = "Track info actions",
                                modifier = Modifier.size(20.dp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        TrackInfoActionsMenu(
                            expanded = actionsMenuOpen,
                            onDismiss = { actionsMenuOpen = false },
                            state = state,
                            row = row,
                            meta = meta,
                            artBitmap = artBitmap,
                            albumSearchStatus = albumSearchStatus,
                            onBatch = onBatch,
                            onFindEmpty = onFindEmpty,
                            batchMenuLabel = batchMenuLabel,
                            onEditTitle = {
                                actionsMenuOpen = false
                                showTitleEdit = true
                            },
                            onEditArtist = {
                                actionsMenuOpen = false
                                showArtistEdit = true
                            },
                            onEditAlbum = {
                                actionsMenuOpen = false
                                showAlbumEdit = true
                            },
                        )
                    }
                }
            }
            fetching -> Text(
                // S8c: live sequential source name on the blue line when present
                // (albumSearchStatus is set by enrichRow’s onSource callback).
                text = albumSearchStatus ?: "Fetching metadata…",
                style = MaterialTheme.typography.bodySmall,
                fontSize = 11.sp,
                color = if (albumSearchStatus != null) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
                maxLines = 2,
            )
            diskStatus == DiskStatus.Loading -> Text(
                text = "Loading metadata…",
                style = MaterialTheme.typography.bodySmall,
                fontSize = 11.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            failed -> Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "Couldn't fetch metadata",
                    style = MaterialTheme.typography.bodySmall,
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = { retryTick++ }) { Text("Retry") }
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
        if (showArtistEdit && meta != null) {
            ArtistEditDialog(
                row = row,
                state = state,
                currentArtist = displayArtist,
                onDismiss = { showArtistEdit = false },
            )
        }
        if (showAlbumEdit && meta != null) {
            AlbumEditDialog(
                row = row,
                state = state,
                currentAlbum = meta.album,
                onDismiss = { showAlbumEdit = false },
            )
        }
    }
}

/** Every panel action in one dropdown — opened by the hamburger under the fields. */
@Composable
private fun TrackInfoActionsMenu(
    expanded: Boolean,
    onDismiss: () -> Unit,
    state: AppCoordinator,
    row: ResolvedPlaylistTrack,
    meta: com.slotify.app.metadata.TrackMetadata,
    artBitmap: ImageBitmap?,
    albumSearchStatus: String?,
    onBatch: () -> Unit,
    onFindEmpty: () -> Unit,
    batchMenuLabel: String,
    onEditTitle: () -> Unit,
    onEditArtist: () -> Unit,
    onEditAlbum: () -> Unit,
) {
    DropdownMenu(expanded = expanded, onDismissRequest = onDismiss) {
        DropdownMenuItem(
            text = { Text("Edit title", fontSize = 13.sp) },
            onClick = onEditTitle,
        )
        DropdownMenuItem(
            text = { Text("Edit artist", fontSize = 13.sp) },
            onClick = onEditArtist,
        )
        DropdownMenuItem(
            text = { Text("Edit album", fontSize = 13.sp) },
            onClick = onEditAlbum,
        )
        DropdownMenuItem(
            text = {
                Text(
                    if (meta.isThai) "Clear Thai mark" else "Mark as Thai",
                    fontSize = 13.sp,
                )
            },
            onClick = {
                onDismiss()
                state.setTrackIsThai(row, !meta.isThai)
            },
        )
        val thaiUrl = meta.thaiSourceUrl
        if (meta.isThai && !thaiUrl.isNullOrBlank()) {
            DropdownMenuItem(
                text = { Text("Thai source link", fontSize = 13.sp) },
                onClick = {
                    onDismiss()
                    state.showMessage(thaiUrl)
                },
            )
        }
        // Reject = ban list (track_album_rejects / albumRejectedNames), not a
        // status flag. Lock needs a real non-banned name; search runs while
        // there is no acceptable display name yet.
        val albumName = meta.album.trim()
        val albumUsable = albumName.isNotEmpty() && !meta.isAlbumBanned(albumName)
        if (meta.albumLocked || albumUsable) {
            DropdownMenuItem(
                text = {
                    Text(
                        if (meta.albumLocked) "Unlock album" else "Lock album",
                        fontSize = 13.sp,
                    )
                },
                onClick = {
                    onDismiss()
                    state.toggleAlbumLock(row)
                },
            )
        }
        if (albumUsable) {
            DropdownMenuItem(
                text = { Text("Reject album", fontSize = 13.sp) },
                onClick = {
                    onDismiss()
                    state.rejectAlbumName(row)
                },
            )
        }
        if (!meta.albumLocked && !albumUsable) {
            val searching = albumSearchStatus?.startsWith("Album search") == true
            val hasBans = meta.allAlbumBans().isNotEmpty()
            DropdownMenuItem(
                text = {
                    Text(
                        when {
                            searching -> "Searching…"
                            hasBans -> "Search album"
                            else -> "Find album"
                        },
                        fontSize = 13.sp,
                    )
                },
                enabled = !searching,
                onClick = {
                    onDismiss()
                    state.refreshAlbumName(row)
                },
            )
        }
        if ((!meta.artworkRejected && meta.artworkUrl == null) ||
            (meta.albumLocked && !meta.artworkRejected)
        ) {
            val artSearching = albumSearchStatus?.startsWith("Art search") == true
            DropdownMenuItem(
                text = {
                    Text(
                        when {
                            artSearching -> "Searching art…"
                            meta.albumLocked && meta.artworkUrl != null -> "Re-find art"
                            else -> "Find art"
                        },
                        fontSize = 13.sp,
                    )
                },
                enabled = !artSearching,
                onClick = {
                    onDismiss()
                    state.searchArtworkAnywhere(row)
                },
            )
        }
        if (!meta.artworkRejected && (meta.artworkUrl != null || artBitmap != null)) {
            DropdownMenuItem(
                text = { Text("Reject art", fontSize = 13.sp) },
                onClick = {
                    onDismiss()
                    state.rejectArtwork(row)
                },
            )
            if (row.match?.local?.filePath != null) {
                DropdownMenuItem(
                    text = { Text("Embed art", fontSize = 13.sp) },
                    onClick = {
                        onDismiss()
                        state.forceEmbedArtwork(row)
                    },
                )
            }
        }
        if (meta.artworkRejected) {
            DropdownMenuItem(
                text = { Text("Other art source", fontSize = 13.sp) },
                onClick = {
                    onDismiss()
                    state.refetchArtworkFromOtherSource(row)
                },
            )
        }
        DropdownMenuItem(
            text = { Text("Find empty fields", fontSize = 13.sp) },
            onClick = {
                onDismiss()
                onFindEmpty()
            },
        )
        DropdownMenuItem(
            text = { Text(batchMenuLabel, fontSize = 13.sp) },
            onClick = {
                onDismiss()
                onBatch()
            },
        )
    }
}

@Composable
private fun TitleEditDialog(
    row: ResolvedPlaylistTrack,
    state: AppCoordinator,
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

/**
 * Manual artist override — stored artist wins over Spotify/import and file
 * tags for every later metadata and art query.
 */
@Composable
private fun ArtistEditDialog(
    row: ResolvedPlaylistTrack,
    state: AppCoordinator,
    currentArtist: String,
    onDismiss: () -> Unit,
) {
    var draft by remember(currentArtist) { mutableStateOf(currentArtist) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Edit artist") },
        text = {
            OutlinedTextField(
                value = draft,
                onValueChange = { draft = it },
                label = { Text("Artist used for metadata and art search") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmButton = {
            TextButton(onClick = {
                state.setMetadataArtist(row, draft)
                onDismiss()
            }) { Text("Save") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

/**
 * Manual album name override — for when a provider refresh lands on the
 * wrong title. Saved name wins over future searches and clears a reject.
 */
@Composable
private fun AlbumEditDialog(
    row: ResolvedPlaylistTrack,
    state: AppCoordinator,
    currentAlbum: String,
    onDismiss: () -> Unit,
) {
    var draft by remember(currentAlbum) { mutableStateOf(currentAlbum) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Edit album name") },
        text = {
            OutlinedTextField(
                value = draft,
                onValueChange = { draft = it },
                label = { Text("Album name") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmButton = {
            TextButton(onClick = {
                state.setMetadataAlbum(row, draft)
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
    meta: com.slotify.app.metadata.TrackMetadata,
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
        // Multi-credit JSON (artists list / multiArtist) → plural label.
        InfoLine(
            if (meta.multiArtist || meta.artists.size > 1) "Artist(s)" else "Artist",
            artist,
        )
        if (meta.isThai) InfoLine("Thai", "Yes — Thai Music Timeline when keyed")
        if (meta.album.isNotBlank()) InfoLine("Album", meta.album)
        if (meta.isrc.isNotBlank()) InfoLine("ISRC", meta.isrc)
        if (meta.year != null) InfoLine("Year", meta.year.toString())
        if (meta.genres.isNotEmpty()) InfoLine("Genres", meta.genres.joinToString(", "))
        if (showArtworkUrl && !meta.artworkUrl.isNullOrBlank()) {
            InfoLine("Art", meta.artworkUrl)
        }
        if (!meta.lyrics.isNullOrBlank()) {
            Text(
                text = "Lyrics",
                style = MaterialTheme.typography.labelSmall,
                fontSize = 10.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 4.dp),
            )
            Text(
                text = meta.lyrics,
                style = MaterialTheme.typography.bodySmall,
                fontSize = 10.sp,
                maxLines = 12,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun InfoLine(label: String, value: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 1.dp)) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            fontSize = 10.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(48.dp),
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall,
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 3,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
    }
}
