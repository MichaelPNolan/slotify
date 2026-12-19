package com.slotify.app.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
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
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.slotify.app.data.MetaplayMemberKind
import com.slotify.app.data.MetaplayMemberTracks
import com.slotify.app.model.LocalTrack
import com.slotify.app.state.AppCoordinator
import com.slotify.app.ui.CoverBackdrop
import com.slotify.app.ui.MarkChip
import com.slotify.app.ui.TrackInfoPanel
import com.slotify.app.ui.playingRowCrystal
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.time.Duration.Companion.seconds
import androidx.compose.material.icons.filled.Info

/**
 * Hierarchical metaplaylist detail — red name header (no prefix),
 * rotating triangles per member, playing-track reveal, search, + YouTube,
 * and the TrackInfoPanel (“i”) for metadata.
 *
 * Row taps (same as playlist detail): **one tap** selects + opens metadata
 * for that track; **double tap within 1s** plays (or pause/resume if current).
 */
@Composable
fun MetaplayDetailScreen(state: AppCoordinator, metaplayId: String) {
    val metaplaylists by state.metaplaylists.collectAsState()
    val mp = metaplaylists.firstOrNull { it.id == metaplayId }
    val activeMetaplayId by state.activeMetaplayId.collectAsState()
    val nowPlaying by state.nowPlaying.collectAsState()
    val library by state.library.collectAsState()
    val playlists by state.playlists.collectAsState()
    val metadataBatchStatus by state.metadataBatchStatus.collectAsState()
    val loudnessRevision by state.loudnessRevision.collectAsState()
    val settings by state.settings.collectAsState()

    var filter by remember(metaplayId) { mutableStateOf("") }
    var searchOpen by remember(metaplayId) { mutableStateOf(false) }
    var ytAddOpen by remember(metaplayId) { mutableStateOf(false) }
    var expanded by remember(metaplayId) { mutableStateOf(setOf<String>()) }
    var searchTouch by remember(metaplayId) { mutableStateOf(0) }
    var infoTrack by remember(metaplayId) { mutableStateOf<LocalTrack?>(null) }
    var albumMetaMember by remember(metaplayId) { mutableStateOf<MetaplayMemberTracks?>(null) }
    /** One-tap select + open info; double-tap within 1s plays / pause-resumes. */
    var pendingPlayPath by remember(metaplayId) { mutableStateOf<String?>(null) }
    var pendingPlayMark by remember(metaplayId) {
        mutableStateOf<kotlin.time.TimeSource.Monotonic.ValueTimeMark?>(null)
    }
    val listState = rememberLazyListState()

    // Resolve off Main on member/library/playlist changes; filter is applied in-memory below.
    val libRev = library.size
    val plRev = playlists.size
    val members by produceState(
        initialValue = emptyList<MetaplayMemberTracks>(),
        metaplayId,
        metaplaylists,
        libRev,
        plRev,
    ) {
        value = withContext(Dispatchers.Default) {
            state.metaplayMembersForView(metaplayId)
        }
    }

    val isActiveSession = activeMetaplayId == metaplayId
    val playPath = nowPlaying?.path
    val followTick by state.metaplayFollowTick.collectAsState()

    // Reveal: open the member that holds the live track (first play or title-tap).
    LaunchedEffect(playPath, members, isActiveSession, followTick) {
        val path = playPath ?: return@LaunchedEffect
        if (!isActiveSession) return@LaunchedEffect
        val hit = members.firstOrNull { m -> m.tracks.any { it.filePath == path } }
            ?: return@LaunchedEffect
        val key = "${hit.kind}-${hit.ref}"
        if (key !in expanded) {
            expanded = expanded + key
        }
        val index = members.indexOfFirst { "${it.kind}-${it.ref}" == key }
        if (index >= 0) {
            listState.animateScrollToItem(index)
        }
    }

    LaunchedEffect(searchOpen, searchTouch) {
        if (!searchOpen) return@LaunchedEffect
        var touch = searchTouch
        while (searchOpen) {
            kotlinx.coroutines.delay(1_000)
            if (searchOpen && searchTouch == touch) {
                kotlinx.coroutines.delay(7_000)
                if (searchOpen && searchTouch == touch) {
                    searchOpen = false
                    filter = ""
                    break
                }
            } else {
                touch = searchTouch
            }
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        // ── Header ──
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = { state.closeMetaplayDetail() }) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
            }
            Column(modifier = Modifier.weight(1f)) {
                // Red title = metaplaylist (no “Metaplaylist:” prefix — space).
                Text(
                    text = mp?.name ?: "…",
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.error,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = buildString {
                        append(mp?.memberSummary() ?: "")
                        if (mp != null) {
                            append(" · ")
                            append(state.metaplayModeLabel(mp.mode))
                        }
                        if (isActiveSession) append(" · playing")
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            IconButton(onClick = {
                ytAddOpen = !ytAddOpen
                if (!ytAddOpen) state.clearYoutubeAddResults()
            }) {
                Icon(Icons.Default.Add, contentDescription = "Add from YouTube")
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
                Icon(Icons.Default.Search, contentDescription = "Search in metaplaylist")
            }
        }

        // ── + YouTube panel ──
        AnimatedVisibility(
            visible = ytAddOpen,
            enter = expandVertically(),
            exit = shrinkVertically(),
        ) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
                var ytQuery by remember(metaplayId) { mutableStateOf("") }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = ytQuery,
                        onValueChange = { ytQuery = it },
                        label = { Text("YouTube search or playlist URL") },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    IconButton(onClick = {
                        val q = ytQuery.trim()
                        if (q.isEmpty()) return@IconButton
                        if (q.contains("list=") || q.contains("/playlist")) {
                            state.importYoutubePlaylistAsMetaplayMember(metaplayId, q)
                        } else {
                            state.searchYoutubeForPlaylistAdd(q)
                        }
                    }) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowForward,
                            contentDescription = "Run YouTube search",
                            tint = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
                val addResults by state.youtubeAddResults.collectAsState()
                addResults.forEach { r ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { state.addYoutubeResultToMetaplay(metaplayId, r) }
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
                        Icon(
                            Icons.Default.Add,
                            contentDescription = "Add to metaplaylist",
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }
        }

        // ── In-list search ──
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
                label = { Text("Search members and tracks") },
                singleLine = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp),
            )
        }

        // ── Track info (“i”) — same panel as playlists ──
        AnimatedVisibility(
            visible = infoTrack != null,
            enter = expandVertically(),
            exit = shrinkVertically(),
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 320.dp),
        ) {
            infoTrack?.let { track ->
                // Batch = this member only (album/artist/playlist/tracks), fill-empty only.
                val member = members.find { m -> m.tracks.any { it.filePath == track.filePath } }
                TrackInfoPanel(
                    state = state,
                    row = state.panelRow(track),
                    batchStatus = metadataBatchStatus,
                    onBatch = {
                        if (member != null) {
                            state.toggleMemberMetadataFillEmpty(member.tracks, member.label)
                        } else {
                            state.showMessage("No member found for this track")
                        }
                    },
                    onFindEmpty = { state.findEmptyFieldsForTrack(track) },
                    onClose = { infoTrack = null },
                    batchMenuLabel = if (member != null) {
                        "Fill empty · ${member.label}"
                    } else {
                        "Fill empty fields…"
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }

        if (mp == null) {
            Text(
                "Metaplaylist not found",
                modifier = Modifier.padding(24.dp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            return@Column
        }

        albumMetaMember?.let { m ->
            if (m.kind == MetaplayMemberKind.ALBUM) {
                AlbumMetaDialog(
                    state = state,
                    artist = m.albumArtist ?: "",
                    album = m.ref,
                    onDismiss = { albumMetaMember = null },
                )
            } else {
                albumMetaMember = null
            }
        }

        val q = filter.trim().lowercase()
        fun trackMatches(t: LocalTrack): Boolean {
            if (q.isEmpty()) return true
            return t.displayTitle.lowercase().contains(q) ||
                t.displayArtist.lowercase().contains(q) ||
                (t.album?.lowercase()?.contains(q) == true)
        }

        Box(modifier = Modifier.fillMaxSize()) {
            CoverBackdrop(state)
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                if (members.isEmpty() && mp.members.isEmpty() && mp.trackPaths.isEmpty()) {
                    item(key = "empty") {
                        Text(
                            "No members yet — use + or add tracks/artists/albums from Library.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(24.dp),
                        )
                    }
                }
                items(members, key = { "${it.kind}-${it.ref}-${it.label}" }) { member ->
                    val memberKey = "${member.kind}-${member.ref}"
                    val open = memberKey in expanded || q.isNotEmpty()
                    val visibleTracks = member.tracks.filter { trackMatches(it) }
                    if (q.isNotEmpty() && visibleTracks.isEmpty() &&
                        !member.label.lowercase().contains(q)
                    ) {
                        return@items
                    }

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                expanded = if (memberKey in expanded) {
                                    expanded - memberKey
                                } else {
                                    expanded + memberKey
                                }
                            }
                            .padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        val rotation by animateFloatAsState(
                            targetValue = if (open) 0f else -90f,
                            label = "memberTriangle",
                        )
                        Icon(
                            Icons.Default.KeyboardArrowDown,
                            contentDescription = if (open) "Collapse" else "Expand",
                            modifier = Modifier
                                .size(24.dp)
                                .graphicsLayer { rotationZ = rotation },
                            tint = MaterialTheme.colorScheme.primary,
                        )
                        Spacer(Modifier.width(8.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = member.label,
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = buildString {
                                    append(
                                        when (member.kind) {
                                            MetaplayMemberKind.PLAYLIST -> "Playlist"
                                            MetaplayMemberKind.ARTIST -> "Artist"
                                            MetaplayMemberKind.ALBUM -> "Album"
                                            MetaplayMemberKind.TRACKS -> "Tracks"
                                        },
                                    )
                                    append(" · ${member.tracks.size} track(s)")
                                    member.albumArtist?.takeIf { it.isNotBlank() }?.let {
                                        append(" · $it")
                                    }
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (member.kind == MetaplayMemberKind.ALBUM) {
                            IconButton(
                                onClick = { albumMetaMember = member },
                                modifier = Modifier.size(36.dp),
                            ) {
                                Icon(
                                    Icons.Default.Info,
                                    contentDescription = "Album notes and credits",
                                    modifier = Modifier.size(18.dp),
                                    tint = MaterialTheme.colorScheme.primary,
                                )
                            }
                        }
                    }

                    if (open) {
                        Column {
                            visibleTracks.forEachIndexed { i, track ->
                                val isCurrent = isActiveSession &&
                                    playPath != null &&
                                    playPath == track.filePath
                                val isSelected = pendingPlayPath == track.filePath
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .then(
                                            when {
                                                isCurrent -> Modifier.playingRowCrystal()
                                                isSelected -> Modifier.background(
                                                    MaterialTheme.colorScheme.primary.copy(alpha = 0.14f),
                                                )
                                                else -> Modifier
                                            },
                                        )
                                        .padding(horizontal = 32.dp, vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    MarkChip(
                                        mark = track.mark,
                                        onClick = { state.cycleLibraryRowMark(track.filePath) },
                                    )
                                    Spacer(Modifier.width(6.dp))
                                    Text(
                                        text = "${i + 1}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.width(28.dp),
                                    )
                                    // Whole title+artist block is tappable (fillMaxWidth) so
                                    // taps work reliably on Android.
                                    Column(
                                        modifier = Modifier
                                            .weight(1f)
                                            .clickable {
                                                val mark = kotlin.time.TimeSource.Monotonic.markNow()
                                                val force = pendingPlayPath == track.filePath &&
                                                    pendingPlayMark != null &&
                                                    (mark - pendingPlayMark!!) < 1.seconds
                                                // Always select + open metadata on first contact.
                                                pendingPlayPath = track.filePath
                                                pendingPlayMark = mark
                                                infoTrack = track
                                                if (force) {
                                                    pendingPlayPath = null
                                                    pendingPlayMark = null
                                                    if (isCurrent) {
                                                        state.togglePlay()
                                                    } else {
                                                        state.playMetaplayTrack(metaplayId, track)
                                                    }
                                                }
                                                // Idle (nothing playing): also start on first tap
                                                // after opening info — matches “start immediately”.
                                                // Deferred: only play on double-tap so info is visible.
                                            }
                                            .padding(vertical = 2.dp),
                                    ) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            Text(
                                                text = track.displayTitle,
                                                style = MaterialTheme.typography.bodyMedium,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                fontWeight = if (isCurrent || isSelected) {
                                                    FontWeight.Bold
                                                } else {
                                                    FontWeight.Normal
                                                },
                                                modifier = Modifier.weight(1f, fill = false),
                                            )
                                            // Same 0–99 chip as playlists / Library rows.
                                            @Suppress("UNUSED_EXPRESSION") loudnessRevision
                                            val chip = if (settings.showLoudnessChips) {
                                                state.loudnessChipForPath(track.filePath)
                                            } else {
                                                null
                                            }
                                            if (chip != null) {
                                                val trackLoudness = state.loudnessFor(track.filePath)
                                                    ?: state.loudnessFor(
                                                        com.slotify.app.data.resolveSymlinkTarget(track.filePath),
                                                    )
                                                val chipCustom = trackLoudness?.correction ==
                                                    com.slotify.app.loudness.CorrectionMode.CUSTOM
                                                Text(
                                                    text = chip.toString(),
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = if (chipCustom || chip < 40) {
                                                        MaterialTheme.colorScheme.tertiary
                                                    } else {
                                                        MaterialTheme.colorScheme.onSurfaceVariant
                                                    },
                                                    modifier = Modifier
                                                        .padding(start = 6.dp)
                                                        .background(
                                                            if (chipCustom) {
                                                                MaterialTheme.colorScheme.tertiary.copy(alpha = 0.22f)
                                                            } else {
                                                                MaterialTheme.colorScheme.surfaceVariant
                                                            },
                                                            MaterialTheme.shapes.small,
                                                        )
                                                        .padding(horizontal = 4.dp, vertical = 1.dp),
                                                )
                                            }
                                        }
                                        Text(
                                            text = buildString {
                                                append(track.displayArtist)
                                                val album = track.album?.trim().orEmpty()
                                                if (album.isNotEmpty() &&
                                                    !album.equals("Unknown album", ignoreCase = true)
                                                ) {
                                                    append(" · ")
                                                    append(album)
                                                }
                                            },
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    IconButton(
                                        onClick = {
                                            infoTrack = if (infoTrack?.filePath == track.filePath) {
                                                null
                                            } else {
                                                track
                                            }
                                        },
                                        modifier = Modifier.size(36.dp),
                                    ) {
                                        Icon(
                                            Icons.Default.Info,
                                            contentDescription = "Track info",
                                            modifier = Modifier.size(18.dp),
                                            tint = if (infoTrack?.filePath == track.filePath) {
                                                MaterialTheme.colorScheme.primary
                                            } else {
                                                MaterialTheme.colorScheme.onSurfaceVariant
                                            },
                                        )
                                    }
                                }
                            }
                            if (visibleTracks.isEmpty()) {
                                Text(
                                    "No tracks",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(start = 56.dp, bottom = 8.dp),
                                )
                            }
                            HorizontalDivider(modifier = Modifier.padding(start = 40.dp, end = 8.dp))
                        }
                    }
                }
            }
        }
    }
}
