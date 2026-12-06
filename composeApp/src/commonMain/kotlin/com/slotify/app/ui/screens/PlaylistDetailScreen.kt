package com.slotify.app.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusEvent
import androidx.compose.ui.graphics.Color
import com.slotify.app.loudness.CorrectionMode
import kotlinx.coroutines.delay
import com.slotify.app.loudness.TrackLoudness
import com.slotify.app.loudness.recommendedBoostDb
import com.slotify.app.loudness.supportsLoudnessBalance
import com.slotify.app.match.Matcher
import com.slotify.app.model.RemoteTrack
import com.slotify.app.model.ResolvedPlaylistTrack
import com.slotify.app.model.RowMark
import com.slotify.app.state.AppState
import com.slotify.app.ui.CoverBackdrop
import com.slotify.app.ui.MarkChip
import com.slotify.app.ui.TrackInfoPanel
import com.slotify.app.ui.playingRowCrystal
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import com.slotify.app.ui.formatMs
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

@Composable
fun PlaylistDetailScreen(state: AppState, playlistId: String) {
    val playlists by state.playlists.collectAsState()
    val playlist = playlists.firstOrNull { it.id == playlistId }
    val settings by state.settings.collectAsState()
    val youtubeStatus by state.youtubeStatus.collectAsState()
    val batchRunning by state.youtubeBatchRunning.collectAsState()
    val linkFillStatus by state.linkFillStatus.collectAsState()
    val linkFillRunning by state.linkFillRunning.collectAsState()
    val loudnessStatus by state.loudnessStatus.collectAsState()
    var findTarget by remember { mutableStateOf<RemoteTrack?>(null) }
    var linkTarget by remember { mutableStateOf<RemoteTrack?>(null) }
    var filter by remember(playlistId) { mutableStateOf("") }
    var searchOpen by remember(playlistId) { mutableStateOf(false) }
    var infoRow by remember(playlistId) { mutableStateOf<ResolvedPlaylistTrack?>(null) }
    var ytAddOpen by remember(playlistId) { mutableStateOf(false) }
    // Row index marked by a select-only tap (metadata still opens via “i” only).
    var selectedIndex by remember(playlistId) { mutableStateOf<Int?>(null) }
    // Armed by a select-only tap while another track plays: a second tap on
    // the same row within 1s forces playback (single tap never interrupts).
    var pendingPlayIndex by remember(playlistId) { mutableStateOf<Int?>(null) }
    var pendingPlayMark by remember(playlistId) {
        mutableStateOf<TimeSource.Monotonic.ValueTimeMark?>(null)
    }
    val metadataBatchStatus by state.metadataBatchStatus.collectAsState()
    // Bumped by any field interaction (focus/typing) to reset the idle timer.
    var searchTouch by remember(playlistId) { mutableStateOf(0) }
    val searchFocus = remember(playlistId) { FocusRequester() }
    val nowPlaying by state.nowPlaying.collectAsState()
    val queueView by state.queueView.collectAsState()
    val activePlId by state.activePlaylistId.collectAsState()
    val currentQueueKey = if (activePlId == playlistId) {
        queueView.playing?.trackKey
    } else {
        null
    }
    val scope = rememberCoroutineScope()

    findTarget?.let { target ->
        FindOnYoutubeDialog(
            state = state,
            playlistId = playlistId,
            track = target,
            onDismiss = { findTarget = null },
        )
    }
    linkTarget?.let { target ->
        LinkFileDialog(
            state = state,
            playlistId = playlistId,
            track = target,
            onDismiss = { linkTarget = null },
        )
    }

    if (playlist == null) {
        Column(Modifier.fillMaxSize().padding(24.dp)) {
            Text("Playlist not found")
        }
        return
    }

    fun matchesFilter(row: ResolvedPlaylistTrack): Boolean {
        val q = filter.trim()
        if (q.isEmpty()) return true
        val t = row.remote
        return t.name.contains(q, ignoreCase = true) ||
            t.artistNames.contains(q, ignoreCase = true) ||
            (t.albumName?.contains(q, ignoreCase = true) == true) ||
            (row.match?.local?.displayTitle?.contains(q, ignoreCase = true) == true)
    }

    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = { state.closePlaylistDetail() }) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = playlist.name,
                    style = MaterialTheme.typography.titleLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val total = playlist.resolvedTracks.size
                val sourced = playlist.toBeSourcedCount
                Text(
                    text = buildString {
                        append("${playlist.matchedCount}/$total matched")
                        if (sourced > 0) append(" · $sourced to be sourced")
                        if (playlist.skipCount > 0) append(" · ${playlist.skipCount} skip")
                        if (playlist.deleteMarkedCount > 0) {
                            append(" · ${playlist.deleteMarkedCount} to delete")
                        }
                        append(" · ${playlist.source.name.lowercase()} import")
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            // Playlist delete lives on the list view (mark → Delete marked),
            // not as a one-click trash icon here. Play/rematch live in the
            // bottom bar + per-row controls — no header duplicates.
            IconButton(onClick = {
                ytAddOpen = !ytAddOpen
                if (!ytAddOpen) state.clearYoutubeAddResults()
            }) {
                Icon(Icons.Default.Add, contentDescription = "Add tracks from YouTube")
            }
            IconButton(onClick = {
                if (searchOpen) {
                    searchOpen = false
                    filter = ""
                } else {
                    searchOpen = true
                    searchTouch++
                }
            }) {
                Icon(Icons.Default.Search, contentDescription = "Search in playlist")
            }
        }

        // + field: YouTube search (tap a hit to add+download) or a playlist
        // URL (pulls every track in).
        AnimatedVisibility(
            visible = ytAddOpen,
            enter = expandVertically(),
            exit = shrinkVertically(),
        ) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
                var ytQuery by remember(playlistId) { mutableStateOf("") }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = ytQuery,
                        onValueChange = { ytQuery = it },
                        label = { Text("YouTube search or playlist URL") },
                        placeholder = { Text("Song name, or a youtube.com/playlist link") },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    IconButton(onClick = {
                        val q = ytQuery.trim()
                        if (q.isEmpty()) return@IconButton
                        if (q.contains("list=") || q.contains("/playlist")) {
                            state.importYoutubePlaylistInto(playlist.id, q)
                        } else {
                            state.searchYoutubeForPlaylistAdd(q)
                        }
                    }) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowForward,
                            contentDescription = "Run YouTube search or import",
                            tint = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
                val addResults by state.youtubeAddResults.collectAsState()
                addResults.forEach { r ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { state.addYoutubeResultToPlaylist(playlist.id, r) }
                            .padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = r.title,
                            style = MaterialTheme.typography.bodyMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = r.durationMs?.let { formatMs(it) } ?: "—",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.width(8.dp))
                        Icon(
                            Icons.Default.Add,
                            contentDescription = "Add to playlist",
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }
        }

        // Narrow the list by title / artist, album or file name. Opens from the
        // header magnifier; minimizes back to the icon when left alone or when
        // a new track starts playing.
        AnimatedVisibility(
            visible = searchOpen,
            enter = expandVertically(),
            exit = shrinkVertically(),
        ) {
            OutlinedTextField(
                value = filter,
                onValueChange = {
                    filter = it
                    searchTouch++
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp)
                    .focusRequester(searchFocus)
                    .onFocusEvent { if (it.hasFocus) searchTouch++ },
                label = { Text("Search in playlist") },
                placeholder = { Text("Title, artist, album…") },
                singleLine = true,
                leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                supportingText = {
                    if (filter.isNotBlank()) {
                        val n = playlist.resolvedTracks.count { matchesFilter(it) }
                        Text("Showing $n of ${playlist.resolvedTracks.size}")
                    }
                },
            )
        }

        LaunchedEffect(searchOpen) {
            if (searchOpen) {
                runCatching { searchFocus.requestFocus() }
            }
        }

        // Idle: collapse back to the icon when the field is not touched.
        LaunchedEffect(searchOpen, searchTouch) {
            if (!searchOpen) return@LaunchedEffect
            delay(8_000)
            searchOpen = false
            filter = ""
        }

        // Starting a new track closes the search immediately.
        LaunchedEffect(nowPlaying?.path) {
            if (nowPlaying?.path != null && searchOpen) {
                searchOpen = false
                filter = ""
            }
        }

        // Close the metadata panel if its row leaves the playlist (swipe
        // remove, Delete marked). Leaving it open held a ghost row and the
        // playback-follow below then swapped it to an unrelated track.
        LaunchedEffect(infoRow, playlist.resolvedTracks) {
            val current = infoRow ?: return@LaunchedEffect
            val key = Matcher.trackKey(current.remote)
            val stillThere = playlist.resolvedTracks.any {
                Matcher.trackKey(it.remote) == key
            }
            if (!stillThere) infoRow = null
        }

        // While the panel is open, follow playback: switch it to the track
        // that starts playing (row click, next, auto-advance). Keyed on the
        // path only so a row click's own infoRow change never races back.
        LaunchedEffect(nowPlaying?.path, currentQueueKey) {
            val current = infoRow ?: return@LaunchedEffect
            val np = nowPlaying ?: return@LaunchedEffect
            val match = playlist.resolvedTracks.find { row ->
                isPlaylistRowCurrent(
                    row = row,
                    playlistId = playlistId,
                    activePlaylistId = activePlId,
                    queueTrackKey = currentQueueKey,
                    nowPlayingPath = np.path,
                    nowPlayingTitle = np.title,
                    nowPlayingArtist = np.artist,
                )
            }
            if (match != null &&
                Matcher.trackKey(match.remote) != Matcher.trackKey(current.remote)
            ) {
                infoRow = match
            }
        }

        // Track info panel — ~4 track rows so the list stays scrollable underneath.
        // ✕ or swipe-down to collapse.
        AnimatedVisibility(
            visible = infoRow != null,
            enter = expandVertically(),
            exit = shrinkVertically(),
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 320.dp),
        ) {
            infoRow?.let { row ->
                TrackInfoPanel(
                    state = state,
                    row = row,
                    batchStatus = metadataBatchStatus,
                    onBatch = { state.togglePlaylistMetadataBackfill(playlist.id) },
                    onFindEmpty = {
                        val local = row.match?.local
                        if (local != null) {
                            state.findEmptyFieldsForTrack(local)
                        } else {
                            state.showMessage("No local file for this row")
                        }
                    },
                    onClose = { infoRow = null },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }

        // Marked-for-delete bulk action.
        if (playlist.deleteMarkedCount > 0) {
            OutlinedButton(
                onClick = { state.deleteMarkedTracks(playlist.id) },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp),
            ) {
                Icon(
                    Icons.Default.Delete,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = MaterialTheme.colorScheme.error,
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    "Delete marked (${playlist.deleteMarkedCount})",
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }

        // Loudness progress line only — the Analyse/Stop control lives in the
        // volume row (right of the slider) when the player is paused.
        // Must sit OUTSIDE the YouTube batch block or it vanishes when the
        // playlist has nothing to source (user still runs Analyse from volume).
        loudnessStatus?.let { s ->
            val active = !s.startsWith("Loudness done") &&
                !s.startsWith("Loudness cancelled") &&
                !s.startsWith("Loudness failed") &&
                !s.startsWith("All tracks")
            Text(
                text = s,
                style = MaterialTheme.typography.bodySmall,
                color = when {
                    s.startsWith("Loudness failed") -> MaterialTheme.colorScheme.error
                    active -> MaterialTheme.colorScheme.primary
                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                },
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            )
            if (active) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
        }

        // Batch: auto-fetch unmatched rows whose best YouTube hit scores ≥ settings min.
        // While running the same button stops the batch.
        if ((playlist.toBeSourced.isNotEmpty() || batchRunning) && state.youtube.isSupported) {
            val batchPct = (settings.youtubeBatchMinScore * 100).toInt()
            Spacer(Modifier.size(4.dp))
            OutlinedButton(
                onClick = {
                    if (batchRunning) {
                        state.stopBatchYoutube()
                    } else {
                        state.batchFetchYoutube(playlist.id)
                    }
                },
                enabled = batchRunning || playlist.toBeSourced.isNotEmpty(),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
            ) {
                Icon(
                    if (batchRunning) Icons.Default.Stop else Icons.Default.Download,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    when {
                        batchRunning -> "Stop batch"
                        else -> "YouTube batch — fetch matches ≥$batchPct%"
                    },
                )
            }
            youtubeStatus?.let { s ->
                if (s.startsWith("Batch") || s.startsWith("Search") ||
                    s.startsWith("Stopping") || s.startsWith("Import") ||
                    s.contains("download")
                ) {
                    Text(
                        text = s,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (s.startsWith("Batch stopped") || s.startsWith("Download failed")) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.primary
                        },
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                    )
                    if (batchRunning) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                }
            }
            // Link-file cascade (this playlist only) — same blue/error line as YT batch.
            linkFillStatus?.let { s ->
                Text(
                    text = s,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (s.startsWith("Link fill failed")) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.primary
                    },
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                )
                if (linkFillRunning) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
            }
        }

        Spacer(Modifier.size(8.dp))
        HorizontalDivider()
        Spacer(Modifier.size(4.dp))

        // One scrollable list: To be sourced + Matched stacked (phone can scroll all of it).
        val unmatchedAll = playlist.resolvedTracks.withIndex().filter { !it.value.isMatched }
        val unmatchedFiltered = unmatchedAll.filter { matchesFilter(it.value) }
        val matchedAll = playlist.resolvedTracks.withIndex().filter { it.value.isMatched }
        val matchedFiltered = matchedAll.filter { matchesFilter(it.value) }

        val listState = rememberLazyListState()
        val playlistFollowTick by state.playlistFollowTick.collectAsState()
        // One-shot: only the title-tap tick restarts this. Keying on
        // nowPlaying/list content made every track change or re-source yank
        // the list back to the playing row mid-maintenance.
        LaunchedEffect(playlistFollowTick) {
            if (playlistFollowTick <= 0) return@LaunchedEffect
            if (state.activePlaylistId.value != playlistId) return@LaunchedEffect
            val np = state.nowPlaying.value ?: return@LaunchedEffect
            var offset = 0
            if (unmatchedAll.isNotEmpty()) {
                offset += 1 // header
                val uIdx = unmatchedFiltered.indexOfFirst { (_, row) ->
                    isPlaylistRowCurrent(
                        row = row,
                        playlistId = playlistId,
                        activePlaylistId = state.activePlaylistId.value,
                        queueTrackKey = state.queueView.value.playing?.trackKey
                            ?.takeIf { state.activePlaylistId.value == playlistId },
                        nowPlayingPath = np.path,
                        nowPlayingTitle = np.title,
                        nowPlayingArtist = np.artist,
                    )
                }
                if (uIdx >= 0) {
                    listState.animateScrollToItem(offset + uIdx)
                    return@LaunchedEffect
                }
                offset += unmatchedFiltered.size + 1 // rows + divider
            }
            offset += 1 // matched header
            val mIdx = matchedFiltered.indexOfFirst { (_, row) ->
                isPlaylistRowCurrent(
                    row = row,
                    playlistId = playlistId,
                    activePlaylistId = state.activePlaylistId.value,
                    queueTrackKey = state.queueView.value.playing?.trackKey
                        ?.takeIf { state.activePlaylistId.value == playlistId },
                    nowPlayingPath = np.path,
                    nowPlayingTitle = np.title,
                    nowPlayingArtist = np.artist,
                )
            }
            if (mIdx >= 0) {
                listState.animateScrollToItem(offset + mIdx)
            }
        }

        Box(modifier = Modifier.fillMaxWidth().weight(1f)) {
            CoverBackdrop(state)
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                state = listState,
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
            ) {
                // ── To be sourced ────────────────────────────────────────
                if (unmatchedAll.isNotEmpty()) {
                    item(key = "hdr-unmatched") {
                        Column(modifier = Modifier.padding(vertical = 4.dp)) {
                            Text(
                                text = if (unmatchedFiltered.size == unmatchedAll.size) {
                                    "To be sourced (${unmatchedAll.size})"
                                } else {
                                    "To be sourced (${unmatchedFiltered.size} of ${unmatchedAll.size})"
                                },
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.primary,
                            )
                            Text(
                                text = "No local file yet — link a file, fetch from YouTube, " +
                                    "or swipe the row left to remove it",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (unmatchedFiltered.isEmpty()) {
                                Text(
                                    text = "No unmatched rows match your search",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                    items(
                        unmatchedFiltered,
                        key = { (idx, row) -> "u-${row.remote.id ?: row.remote.name}-$idx" },
                    ) { (_, row) ->
                        UnmatchedRow(
                            state = state,
                            playlistId = playlist.id,
                            row = row,
                            isManualHold = Matcher.trackKey(row.remote) in playlist.heldTrackKeys,
                            onFindOnYoutube = { findTarget = it },
                            onLinkFile = { linkTarget = it },
                        )
                    }
                    item(key = "div-unmatched") {
                        Spacer(Modifier.size(8.dp))
                        HorizontalDivider()
                        Spacer(Modifier.size(4.dp))
                    }
                }

                // ── Matched ──────────────────────────────────────────────
                item(key = "hdr-matched") {
                    Column(modifier = Modifier.padding(vertical = 4.dp)) {
                        Text(
                            text = if (filter.isBlank()) {
                                "Matched (${matchedAll.size})"
                            } else {
                                "Matched (${matchedFiltered.size} of ${matchedAll.size})"
                            },
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (matchedAll.isNotEmpty() && state.youtube.isSupported) {
                            Text(
                                text = "Hold 5s or swipe a row left to re-fetch from YouTube",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
                items(
                    matchedFiltered,
                    key = { (idx, row) -> "m-${row.remote.id ?: row.remote.name}-$idx" },
                ) { (index, row) ->
                    MatchedRow(
                        state = state,
                        playlistId = playlist.id,
                        row = row,
                        originalIndex = index,
                        isSelected = selectedIndex == index,
                        onShowInfo = { infoRow = it },
                        onTextClick = {
                            val mark = TimeSource.Monotonic.markNow()
                            val np = nowPlaying
                            val isCurrentRow = np != null && isPlaylistRowCurrent(
                                row = row,
                                playlistId = playlist.id,
                                activePlaylistId = activePlId,
                                queueTrackKey = currentQueueKey,
                                nowPlayingPath = np.path,
                                nowPlayingTitle = np.title,
                                nowPlayingArtist = np.artist,
                            )
                            val forceAction = pendingPlayIndex == index &&
                                pendingPlayMark != null &&
                                (mark - pendingPlayMark!!) < 1.seconds
                            when {
                                // Second tap within 1s → play (other) or pause/resume (current).
                                forceAction -> {
                                    selectedIndex = index
                                    pendingPlayIndex = null
                                    pendingPlayMark = null
                                    state.requestPlaylistPick(playlist.id, index)
                                }
                                // Playing row: select + rebind info if open — never pause
                                // on the first tap. Double-tap within 1s to pause/resume.
                                isCurrentRow -> {
                                    selectedIndex = index
                                    if (infoRow != null) infoRow = row
                                    pendingPlayIndex = index
                                    pendingPlayMark = mark
                                }
                                // Another track while playing → select only (no play);
                                // rebind info only if it is already open (never open it).
                                // Arm double-tap so a second tap can play.
                                np != null -> {
                                    selectedIndex = index
                                    if (infoRow != null) infoRow = row
                                    pendingPlayIndex = index
                                    pendingPlayMark = mark
                                }
                                // Idle → rebind info if open, then start immediately.
                                else -> {
                                    selectedIndex = index
                                    if (infoRow != null) infoRow = row
                                    pendingPlayIndex = null
                                    pendingPlayMark = null
                                    state.requestPlaylistPick(playlist.id, index)
                                }
                            }
                        },
                        onRedoYoutube = {
                            scope.launch {
                                state.prepareRedoYoutubeMatch(
                                    playlistId = playlist.id,
                                    trackKey = Matcher.trackKey(row.remote),
                                )
                                findTarget = row.remote
                            }
                        },
                    )
                }
                if (matchedFiltered.isEmpty() && unmatchedFiltered.isEmpty()) {
                    item(key = "empty") {
                        Text(
                            text = if (filter.isNotBlank()) {
                                "No tracks match “$filter”"
                            } else {
                                "Playlist has no tracks"
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(vertical = 16.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun UnmatchedRow(
    state: AppState,
    playlistId: String,
    row: ResolvedPlaylistTrack,
    /** Corrupt-file quarantine hold — user must Link file or download manually. */
    isManualHold: Boolean = false,
    onFindOnYoutube: (com.slotify.app.model.RemoteTrack) -> Unit,
    onLinkFile: (com.slotify.app.model.RemoteTrack) -> Unit,
) {
    var dragOffsetX by remember { mutableFloatStateOf(0f) }
    var pendingDelete by remember { mutableStateOf(false) }

    // Swipe left → confirm → remove this row from the playlist (audio kept).
    val swipeToDelete = Modifier
        .offset { IntOffset(dragOffsetX.roundToInt(), 0) }
        .pointerInput(playlistId, row.remote) {
            val threshold = 96.dp.toPx()
            var startX = 0f
            var swiped = false
            awaitPointerEventScope {
                while (true) {
                    val event = awaitPointerEvent()
                    val change = event.changes.firstOrNull() ?: continue
                    val pressed = change.pressed
                    if (pressed && !change.previousPressed) {
                        startX = change.position.x
                        swiped = false
                        dragOffsetX = 0f
                    }
                    if (pressed) {
                        val dx = change.position.x - startX
                        if (dx < 0f) {
                            dragOffsetX = dx.coerceAtLeast(-threshold * 1.5f)
                            if (dx <= -threshold) {
                                if (!swiped) {
                                    swiped = true
                                    change.consume()
                                    dragOffsetX = 0f
                                    pendingDelete = true
                                } else {
                                    change.consume()
                                }
                            }
                        }
                    } else if (change.previousPressed) {
                        dragOffsetX = 0f
                    }
                }
            }
        }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(swipeToDelete)
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        MarkChip(
            mark = row.mark,
            onClick = { state.cyclePlaylistRowMark(playlistId, Matcher.trackKey(row.remote)) },
        )
        Spacer(Modifier.width(6.dp))
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = row.remote.name,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (isManualHold) {
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = "Manual Hold",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.tertiary,
                        maxLines = 1,
                    )
                }
            }
            val subtitle = buildString {
                append(row.remote.artistNames.ifBlank { "Unknown artist" })
                row.remote.durationMs?.let { append(" · ").append(formatMs(it)) }
                append(if (isManualHold) " · manual hold — link or download to rematch" else " · to be sourced")
            }
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        TextButton(onClick = { onLinkFile(row.remote) }) {
            Icon(
                Icons.Default.FolderOpen,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
            )
            Spacer(Modifier.width(4.dp))
            Text("Link file", style = MaterialTheme.typography.labelMedium)
        }
        if (state.youtube.isSupported) {
            TextButton(onClick = { onFindOnYoutube(row.remote) }) {
                Icon(
                    Icons.Default.Search,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                )
                Spacer(Modifier.width(4.dp))
                Text("YouTube", style = MaterialTheme.typography.labelMedium)
            }
        }
    }

    if (pendingDelete) {
        AlertDialog(
            onDismissRequest = { pendingDelete = false },
            title = { Text("Remove from playlist?") },
            text = {
                Text(
                    text = "“${row.remote.name}” will be removed from this playlist. " +
                        "The audio file itself is not deleted.",
                    style = MaterialTheme.typography.bodyMedium,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    state.deletePlaylistRow(playlistId, Matcher.trackKey(row.remote))
                    pendingDelete = false
                }) {
                    Text("Remove", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDelete = false }) { Text("Cancel") }
            },
        )
    }
}

@Composable
private fun MatchedRow(
    state: AppState,
    playlistId: String,
    row: ResolvedPlaylistTrack,
    originalIndex: Int,
    isSelected: Boolean = false,
    onRedoYoutube: () -> Unit,
    onShowInfo: (ResolvedPlaylistTrack) -> Unit,
    onTextClick: () -> Unit,
) {
    val match = row.match ?: return
    val scope = rememberCoroutineScope()
    val settings by state.settings.collectAsState()
    val roots = settings.libraryRoots
    val activePlaylistId by state.activePlaylistId.collectAsState()
    val playerSnap by state.player.snapshot.collectAsState()
    val nowPlaying by state.nowPlaying.collectAsState()
    val queueView by state.queueView.collectAsState()
    val currentQueueKey = if (activePlaylistId == playlistId) {
        queueView.playing?.trackKey
    } else {
        null
    }
    val slotifyRoot = remember(settings.libraryRoots) {
        com.slotify.app.data.defaultSlotifyMusicDir().trimEnd('/')
    }
    // Prefer the symlink target so staged links still show the original source.
    val localPath = remember(match.local.filePath) {
        com.slotify.app.data.resolveSymlinkTarget(match.local.filePath).replace('\\', '/')
    }
    val matchedViaSlotifyLink = remember(match.local.filePath, localPath) {
        val raw = match.local.filePath.replace('\\', '/')
        val rawUnder = raw == slotifyRoot || raw.startsWith("$slotifyRoot/")
        val targetUnder = localPath == slotifyRoot || localPath.startsWith("$slotifyRoot/")
        rawUnder && !targetUnder
    }
    val underSlotify = !matchedViaSlotifyLink &&
        (localPath == slotifyRoot || localPath.startsWith("$slotifyRoot/"))
    val relPath = if (matchedViaSlotifyLink) {
        // Prefer path of the resolved original source relative to Music roots.
        com.slotify.app.model.LocalTrack(filePath = localPath).relativeToRoots(roots)
    } else {
        match.local.relativeToRoots(roots)
    }
    // Existing library (Muse etc.) — not a Slotify download/pin target.
    // Also true when a Slotify symlink resolves back to a library file.
    val isExistingLibrary = !underSlotify && relPath != null

    // Re-read chips whenever a backfill putTrack bumps the store revision so
    // scores appear live as each song finishes analysing.
    val loudnessRevision by state.loudnessStore.revision.collectAsState()
    val showChips = settings.showLoudnessChips && supportsLoudnessBalance()
    val loudness = remember(loudnessRevision, showChips, localPath) {
        if (showChips) state.loudnessStore.track(localPath) else null
    }
    // Album from stored metadata — key context, shown in the row description.
    val metadataRevision by state.metadataStore.revision.collectAsState()
    val storedAlbum = remember(metadataRevision, row) {
        state.metadataStore.get(Matcher.trackKey(row.remote))
            ?.album?.takeIf { it.isNotBlank() }
    }

    var showLoudnessSheet by remember { mutableStateOf(false) }
    if (showLoudnessSheet && loudness != null) {
        LoudnessDetailDialog(
            track = loudness,
            meanLufs = state.playlistMeanLufs(playlistId),
            maxBoostDb = settings.loudnessMaxBoostDb,
            balanceEnabled = settings.loudnessBalance,
            isPlaying = playerSnap.isPlaying,
            onDismiss = { showLoudnessSheet = false },
            onMode = { mode, gain, limitThreshold ->
                state.loudnessStore.setCorrection(
                    localPath,
                    mode,
                    gain,
                    customLimitThresholdDb = limitThreshold,
                )
                // Custom implies balance must be on or applyLoudnessToPlayer
                // always neutralises (loudnessBalance defaults false).
                if (mode == CorrectionMode.CUSTOM && !settings.loudnessBalance) {
                    state.updateSettings { it.copy(loudnessBalance = true) }
                }
                // Live-apply only when this row is the loaded track.
                val np = nowPlaying?.path
                if (np != null &&
                    com.slotify.app.loudness.loudnessKey(np) ==
                    com.slotify.app.loudness.loudnessKey(localPath)
                ) {
                    state.refreshLoudnessForCurrentTrack()
                }
            },
        )
    }

    var dragOffsetX by remember { mutableFloatStateOf(0f) }
    var redoFired by remember { mutableStateOf(false) }

    // Hold 5s → redo; swipe left past threshold → redo; short press → play.
    val gestureModifier = Modifier
        .offset { IntOffset(dragOffsetX.roundToInt(), 0) }
        .pointerInput(playlistId, originalIndex, row.remote) {
            val threshold = 96.dp.toPx()
            val tapSlop = viewConfiguration.touchSlop
            val holdMs = 5_000L
            var downTime = 0L
            var startX = 0f
            var startY = 0f
            var holdFired = false
            var swiped = false

            awaitPointerEventScope {
                while (true) {
                    val event = awaitPointerEvent()
                    val change = event.changes.firstOrNull() ?: continue
                    val pressed = change.pressed
                    val justDown = pressed && !change.previousPressed
                    val justUp = !pressed && change.previousPressed

                    if (justDown) {
                        downTime = change.uptimeMillis
                        startX = change.position.x
                        startY = change.position.y
                        holdFired = false
                        swiped = false
                        redoFired = false
                        dragOffsetX = 0f
                    }

                    if (pressed) {
                        val held = change.uptimeMillis - downTime
                        val dx = change.position.x - startX
                        val dy = change.position.y - startY
                        // Only a stationary finger may trigger hold-to-refetch —
                        // scrolling must never count as a hold.
                        val moved = abs(dx) > tapSlop || abs(dy) > tapSlop
                        if (!holdFired && !moved && held >= holdMs) {
                            holdFired = true
                            redoFired = true
                            change.consume()
                            dragOffsetX = 0f
                            onRedoYoutube()
                            continue
                        }
                        if (!holdFired && dx < 0f) {
                            dragOffsetX = dx.coerceAtLeast(-threshold * 1.5f)
                            if (dx <= -threshold) {
                                if (!swiped) {
                                    swiped = true
                                    redoFired = true
                                    change.consume()
                                    dragOffsetX = 0f
                                    onRedoYoutube()
                                } else {
                                    change.consume()
                                }
                            }
                        }
                    } else if (justUp) {
                        // Taps are handled by the content-area clickable below —
                        // chips and buttons must never trigger a pick from here.
                        dragOffsetX = 0f
                        redoFired = false
                    }
                }
            }
        }

    val dimmed = row.mark == RowMark.DELETE || row.mark == RowMark.SKIP
    // Playing row: crystal sheen + normal theme text (no full invert).
    val np = nowPlaying
    val isCurrent = isPlaylistRowCurrent(
        row = row,
        playlistId = playlistId,
        activePlaylistId = activePlaylistId,
        queueTrackKey = currentQueueKey,
        nowPlayingPath = np?.path,
        nowPlayingTitle = np?.title.orEmpty(),
        nowPlayingArtist = np?.artist.orEmpty(),
    )
    // Selection is a lighter mark than now-playing — info still opens via “i”.
    val selectedTint = MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)
    val titleColor = when {
        dimmed -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f)
        else -> MaterialTheme.colorScheme.onSurface
    }
    val subColor = when {
        row.mark == RowMark.DELETE -> MaterialTheme.colorScheme.error
        isExistingLibrary -> MaterialTheme.colorScheme.secondary
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(gestureModifier)
            .then(
                when {
                    isCurrent -> Modifier.playingRowCrystal()
                    isSelected -> Modifier.background(selectedTint)
                    else -> Modifier.background(Color.Transparent)
                },
            )
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        MarkChip(
            mark = row.mark,
            onClick = { state.cyclePlaylistRowMark(playlistId, Matcher.trackKey(row.remote)) },
        )
        Spacer(Modifier.width(6.dp))
        // Only the text block picks a song — chips/buttons handle themselves.
        Row(
            modifier = Modifier
                .weight(1f)
                .clickable(onClick = onTextClick),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "${originalIndex + 1}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.width(28.dp),
            )
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = row.remote.name,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                        color = titleColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (loudness != null) {
                        // Custom dynamics glow on the chip — it is the tap
                        // target for the per-track correction settings.
                        val chipCustom = loudness.correction == CorrectionMode.CUSTOM
                        val chipGlow = MaterialTheme.colorScheme.tertiary
                        Text(
                            text = loudness.chip0_99.toString(),
                            style = MaterialTheme.typography.labelSmall,
                            color = if (chipCustom || loudness.chip0_99 < 40) {
                                MaterialTheme.colorScheme.tertiary
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            modifier = Modifier
                                .padding(start = 6.dp)
                                .then(
                                    if (chipCustom) {
                                        Modifier.shadow(
                                            elevation = 8.dp,
                                            shape = MaterialTheme.shapes.small,
                                            ambientColor = chipGlow,
                                            spotColor = chipGlow,
                                        )
                                    } else {
                                        Modifier
                                    },
                                )
                                .background(
                                    if (chipCustom) {
                                        chipGlow.copy(alpha = 0.22f)
                                    } else {
                                        MaterialTheme.colorScheme.surfaceVariant
                                    },
                                    MaterialTheme.shapes.small,
                                )
                                .then(
                                    if (chipCustom) {
                                        Modifier.border(
                                            1.dp,
                                            chipGlow.copy(alpha = 0.9f),
                                            MaterialTheme.shapes.small,
                                        )
                                    } else {
                                        Modifier
                                    },
                                )
                                .padding(horizontal = 4.dp, vertical = 1.dp)
                                .clickable { showLoudnessSheet = true },
                        )
                    }
                }
                Text(
                    text = buildString {
                        append(row.remote.artistNames.ifBlank { "Unknown artist" })
                        storedAlbum?.let { append(" · Album: ").append(it) }
                        row.remote.durationMs?.let { append(" · ").append(formatMs(it)) }
                        append(" · ").append(match.local.displayTitle)
                        if (row.mark == RowMark.SKIP) append(" · skipped in play")
                        if (row.mark == RowMark.DELETE) append(" · marked for delete")
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = subColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                // Path under ~/Music only (e.g. Muse.Collection[…]/…), not absolute.
                if (isExistingLibrary) {
                    Text(
                        text = relPath.orEmpty(),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.secondary.copy(alpha = 0.85f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                } else if (matchedViaSlotifyLink) {
                    // Staged symlink — show where it actually lives on disk too.
                    Text(
                        text = "→ " + (match.local.relativeToRoots(roots) ?: match.local.filePath),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary.copy(alpha = 0.75f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                } else if (underSlotify) {
                    val under = localPath.removePrefix("$slotifyRoot/").substringBeforeLast('/', "")
                    Text(
                        text = if (under.isEmpty()) "Slotify" else "Slotify/$under",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary.copy(alpha = 0.75f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        if (state.youtube.isSupported) {
            IconButton(onClick = onRedoYoutube) {
                Icon(
                    Icons.Default.Search,
                    contentDescription = "Re-fetch from YouTube",
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(20.dp),
                )
            }
        }
        // Track metadata (info) — play/pause lives on the row text click.
        IconButton(onClick = { onShowInfo(row) }) {
            Icon(
                imageVector = Icons.Default.Info,
                contentDescription = "Track info",
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(20.dp),
            )
        }
    }
}

/** Shared by playlist rows and library/album rows (custom dynamics editor). */
@Composable
fun LoudnessDetailDialog(
    track: TrackLoudness,
    meanLufs: Double?,
    maxBoostDb: Float,
    balanceEnabled: Boolean,
    isPlaying: Boolean,
    onDismiss: () -> Unit,
    onMode: (CorrectionMode, Double, Double) -> Unit,
) {
    // Local drag state so the slider tracks the finger; store + audio update every tick.
    var gain by androidx.compose.runtime.remember(track.correction) {
        androidx.compose.runtime.mutableFloatStateOf(track.customGainDb.toFloat())
    }
    var thr by androidx.compose.runtime.remember(track.correction) {
        androidx.compose.runtime.mutableFloatStateOf(track.customLimitThresholdDb.toFloat())
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Loudness") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!balanceEnabled) {
                    Text(
                        text = "Loudness balance is off in Settings — corrections will not play.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                Text(
                    text = "Chip ${track.chip0_99}/99 · " +
                        "${"%.1f".format(track.integratedLufs)} LUFS",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    text = "LRA ${"%.1f".format(track.loudnessRange)} LU · " +
                        "peak ${"%.1f".format(track.truePeakDbtp)} dBTP",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                val rec = recommendedBoostDb(
                    track.integratedLufs,
                    meanLufs,
                    maxBoostDb.toDouble(),
                )
                Text(
                    text = "Recommended boost: ${"%+.1f".format(rec)} dB",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.primary,
                )
                CorrectionMode.entries.forEach { mode ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(
                            selected = track.correction == mode,
                            onClick = {
                                onMode(mode, gain.toDouble(), thr.toDouble())
                            },
                        )
                        Text(modeLabel(mode))
                    }
                }
                if (track.correction == CorrectionMode.CUSTOM) {
                    Text(
                        text = "Custom gain: ${"%+.1f".format(gain)} dB" +
                            if (!isPlaying) " — press play to hear changes" else "",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Slider(
                        value = gain,
                        onValueChange = { v ->
                            gain = v
                            onMode(CorrectionMode.CUSTOM, v.toDouble(), thr.toDouble())
                        },
                        valueRange = -12f..24f,
                    )
                    com.slotify.app.ui.LoudnessThresholdSlider(
                        thresholdDb = thr,
                        onThresholdChange = { v ->
                            thr = v
                            onMode(CorrectionMode.CUSTOM, gain.toDouble(), v.toDouble())
                        },
                    )
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } },
    )
}

private fun modeLabel(mode: CorrectionMode): String = when (mode) {
    CorrectionMode.RECOMMENDED -> "Recommended"
    CorrectionMode.BYPASS -> "Bypass"
    CorrectionMode.CUSTOM -> "Custom"
}