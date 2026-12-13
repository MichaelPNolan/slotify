package com.slotify.app.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.slotify.app.library.AlbumGroup
import com.slotify.app.library.ArtistGroup
import com.slotify.app.library.UNKNOWN_ALBUM
import com.slotify.app.library.albumTracksInOrder
import com.slotify.app.library.expandArtistCredits
import com.slotify.app.library.browseDirectory
import com.slotify.app.library.defaultBrowseRoot
import com.slotify.app.library.fileIdentity
import com.slotify.app.library.groupLibraryByArtist
import com.slotify.app.library.needsTagWrite
import com.slotify.app.library.parentDirectory
import com.slotify.app.library.pathCrumbs
import com.slotify.app.library.trackDirectory
import com.slotify.app.library.tracksUnderDirectory
import com.slotify.app.model.LocalTrack
import com.slotify.app.model.RowMark
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import com.slotify.app.state.AppCoordinator
import com.slotify.app.ui.AddToPlaylistDialog
import com.slotify.app.ui.AddTargetTab
import com.slotify.app.data.MetaplayMemberKind
import com.slotify.app.ui.BrowseArtImage
import com.slotify.app.ui.BrowseArtPlaceholder
import com.slotify.app.ui.CoverBackdrop
import com.slotify.app.ui.FolderPickerDialog
import com.slotify.app.ui.MarkChip
import com.slotify.app.ui.TrackInfoPanel
import com.slotify.app.ui.formatMs
import com.slotify.app.ui.playingRowCrystal
import kotlinx.coroutines.launch

/** Library top-level browse: flat tracks, artist→albums drill-down, or folders on disk. */
private enum class LibraryMode { TRACKS, ARTISTS, DIRECTORY }

/**
 * Persist [LibraryMode] across tab switches via `rememberSaveable`
 * (name string — enum itself is not in the default saveable set on all targets).
 */
private val LibraryModeSaver: Saver<LibraryMode, String> = Saver(
    save = { it.name },
    restore = { runCatching { LibraryMode.valueOf(it) }.getOrNull() },
)

/** Tag dialog target: one file, or every untagged file in one directory. */
private data class TagTarget(
    val paths: List<String>,
    val title: String,
    val initialArtist: String,
    val initialAlbum: String,
)

/** Artist/album row + → MetaPlaylists-only picker (create if none). */
private data class MetaMemberPending(
    val kind: com.slotify.app.data.MetaplayMemberKind,
    val ref: String,
    val label: String,
    val albumArtist: String? = null,
)

@Composable
fun LibraryScreen(state: AppCoordinator) {
    val library by state.library.collectAsState()
    val scanStatus by state.scanStatus.collectAsState()
    val nowPlaying by state.nowPlaying.collectAsState()
    val playedKeys by state.playedKeys.collectAsState()
    val playlists by state.playlists.collectAsState()
    val metaplaylists by state.metaplaylists.collectAsState()
    val settings by state.settings.collectAsState()
    val followEnabled by state.libraryFollow.collectAsState()
    val followTick by state.libraryFollowTick.collectAsState()
    val isRadio by state.isRadioMode.collectAsState()
    val browseArtRev by state.browseArtRevision.collectAsState()
    val metaRev by state.metadataRevision.collectAsState()
    val metadataBatchStatus by state.metadataBatchStatus.collectAsState()
    val artistLookupStatus by state.artistLookupStatus.collectAsState()
    val artistLookupTarget by state.artistLookupTarget.collectAsState()
    val listState = rememberLazyListState()
    val artistListState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val isDragged by listState.interactionSource.collectIsDraggedAsState()
    // Navigation memory (user 2026-12-13): mode + drill-down + search survive
    // tab switches via SaveableStateProvider("library") + rememberSaveable.
    // Transient dialogs (tag / folder pick / multi-select) stay plain remember.
    var query by rememberSaveable { mutableStateOf("") }
    /** false = search collapsed to an icon (A–Z bar shows on Artists root). */
    var searchOpen by rememberSaveable { mutableStateOf(false) }
    var addTarget by remember { mutableStateOf<LocalTrack?>(null) }
    /** Pending artist/album → MetaPlaylists-only add (no playlist tab). */
    var metaMemberTarget by remember { mutableStateOf<MetaMemberPending?>(null) }
    /** Confirm before deleting audio files for rows marked “d”. */
    var showDeleteMarkedFiles by remember { mutableStateOf(false) }
    var mode by rememberSaveable(stateSaver = LibraryModeSaver) {
        mutableStateOf(LibraryMode.TRACKS)
    }
    var selectedArtist by rememberSaveable { mutableStateOf<String?>(null) }
    var selectedAlbum by rememberSaveable { mutableStateOf<String?>(null) }
    /** Open TrackInfoPanel for a library track (Tracks / Folders / album drill-down). */
    var infoTrack by remember { mutableStateOf<LocalTrack?>(null) }
    /** Radio browse: row highlighted for “viewing” without changing playback. */
    var viewedPath by remember { mutableStateOf<String?>(null) }
    /** Radio browse: first tap arms a 1s window for “play album as playlist”. */
    var pendingAlbumPath by remember { mutableStateOf<String?>(null) }
    var pendingAlbumMarkNs by remember { mutableStateOf(0L) }
    /** Artist/album tag writer for one file or a folder’s untagged files. */
    var tagTarget by remember { mutableStateOf<TagTarget?>(null) }
    /** Folders multi-select: mode + selected file paths (batch tag/move). */
    var dirSelectMode by remember { mutableStateOf(false) }
    var dirSelected by remember { mutableStateOf(setOf<String>()) }
    /** Hierarchical folder browser: absolute path of the open directory. */
    var dirPath by rememberSaveable { mutableStateOf("") }
    /** In-app folder picker (scan / move / etc.) — replaces Swing JFileChooser. */
    var folderPickTitle by remember { mutableStateOf<String?>(null) }
    var folderPickInitial by remember { mutableStateOf("") }
    var folderPickAction by remember { mutableStateOf<((String) -> Unit)?>(null) }
    /** Artist rename dialog on artist detail. */
    var renameArtistOpen by remember { mutableStateOf(false) }

    fun openFolderPicker(title: String, initial: String, onPick: (String) -> Unit) {
        folderPickTitle = title
        folderPickInitial = initial.ifBlank {
            settings.libraryRoots.firstOrNull()
                ?: com.slotify.app.data.defaultSlotifyMusicDir()
        }
        folderPickAction = onPick
    }

    fun exitDirSelect() {
        dirSelectMode = false
        dirSelected = emptySet()
    }

    fun tagTracks(tracks: List<LocalTrack>) {
        if (tracks.isEmpty()) {
            state.showMessage("No files selected")
            return
        }
        tagTarget = TagTarget(
            paths = tracks.map { it.filePath },
            title = if (tracks.size == 1) "Tag file" else "Tag ${tracks.size} file(s)",
            initialArtist = tracks.firstNotNullOfOrNull { t ->
                t.artist?.takeIf { it.isNotBlank() && !it.equals("Unknown artist", true) }
            } ?: "",
            initialAlbum = tracks.firstNotNullOfOrNull { t ->
                t.album?.takeIf { it.isNotBlank() && !it.equals("Unknown album", true) }
            } ?: "",
        )
    }

    // User drag on the list releases auto-follow until the title is tapped again.
    LaunchedEffect(isDragged) {
        if (isDragged && followEnabled) state.releaseLibraryFollow()
    }

    // Unique-by resolved path: symlink + real path must not be two rows.
    // Path-only — resolveSymlinkTarget per row on Main froze large libraries.
    val base = remember(library) {
        library.distinctBy { it.filePath }
    }

    // Seed only when the library set changes — seed writes bump metaRev, and
    // re-seeding on every bump cancelled the Artists group effect (empty list).
    LaunchedEffect(base) {
        state.seedCanonicalArtistsAsync(base)
    }

    // Effective artist/album from shards — off Main. Tracks rows and Artists
    // grouping both consume this so JSON edits show up without re-reading
    // the store per row on the UI thread.
    val scanActive = scanStatus?.let { s ->
        s.startsWith("Scanning") || s.startsWith("Reading") ||
            s.startsWith("Indexing") || s.startsWith("Matching")
    } == true
    var browseTracks by remember { mutableStateOf(base) }
    var allArtistGroups by remember { mutableStateOf<List<ArtistGroup>>(emptyList()) }
    var browseReady by remember { mutableStateOf(false) }

    suspend fun rebuildBrowse() {
        val snapshot = base.toList()
        val browsed = withContext(Dispatchers.Default) {
            state.libraryTracksForBrowse(snapshot)
        }
        browseTracks = browsed
        allArtistGroups = withContext(Dispatchers.Default) {
            groupLibraryByArtist(browsed)
        }
        browseReady = true
    }

    // First paint only when the library *set* changes (scan/load).
    LaunchedEffect(base) {
        rebuildBrowse()
    }
    // Metadata + browse-art edits: ONE debounced rebuild. Album find bumps
    // both putMeta and ensureAlbumArt — dual immediate rebuilds froze the
    // artist/album view (N+1 SQL per track × twice).
    LaunchedEffect(browseArtRev, metaRev) {
        if (!browseReady) return@LaunchedEffect
        if (scanActive) return@LaunchedEffect
        delay(500)
        if (scanActive) return@LaunchedEffect
        rebuildBrowse()
    }

    // Open album vanished (Unknown → real name after identify/lock): return to
    // the artist’s album list so the new name is visible instead of an empty pane.
    LaunchedEffect(allArtistGroups, selectedArtist, selectedAlbum, browseReady) {
        if (!browseReady || selectedArtist == null || selectedAlbum == null) return@LaunchedEffect
        if (allArtistGroups.isEmpty()) return@LaunchedEffect
        val g = allArtistGroups.find { it.name == selectedArtist } ?: return@LaunchedEffect
        if (g.albums.none { it.name == selectedAlbum }) {
            selectedAlbum = null
            query = ""
        }
    }

    val filtered = remember(browseTracks, query) {
        if (query.isBlank()) browseTracks
        else {
            val q = query.trim().lowercase()
            browseTracks.filter {
                it.displayTitle.lowercase().contains(q) || it.displayArtist.lowercase().contains(q)
            }
        }
    }

    fun playingIndex(list: List<LocalTrack>): Int {
        val np = nowPlaying ?: return -1
        // Path only — title+artist match would jump to a same-named copy on another album.
        list.indexOfFirst { it.filePath == np.path }.let { if (it >= 0) return it }
        list.indexOfFirst {
            com.slotify.app.data.resolveSymlinkTarget(it.filePath) == np.path
        }.let { if (it >= 0) return it }
        return -1
    }

    // Title-tap follow: jump to the playing track’s Artist/Album location
    // (navigation only — never changes playback). Falls back to Tracks scroll.
    LaunchedEffect(followEnabled, followTick, nowPlaying?.path, nowPlaying?.title) {
        if (!followEnabled) return@LaunchedEffect
        val np = nowPlaying ?: return@LaunchedEffect
        val track = browseTracks.find { t ->
            t.filePath == np.path ||
                com.slotify.app.data.resolveSymlinkTarget(t.filePath) == np.path
        } ?: return@LaunchedEffect
        val artist = track.displayArtist
        val album = track.album?.takeIf { it.isNotBlank() } ?: UNKNOWN_ALBUM
        mode = LibraryMode.ARTISTS
        selectedArtist = artist
        selectedAlbum = album
        query = ""
        searchOpen = false
    }

    // Follow + every title-tap tick: jump to the playing row.
    LaunchedEffect(followEnabled, followTick, nowPlaying?.path, nowPlaying?.title, filtered, mode, selectedAlbum, selectedArtist, metaRev) {
        if (!followEnabled) return@LaunchedEffect
        if (mode == LibraryMode.TRACKS) {
            val idx = playingIndex(filtered)
            if (idx >= 0) listState.animateScrollToItem(idx)
            return@LaunchedEffect
        }
        if (mode == LibraryMode.ARTISTS && selectedAlbum != null && selectedArtist != null) {
            val artist = selectedArtist!!
            val albumName = selectedAlbum!!
            val albumRows = browseTracks
                .filter { t ->
                    t.displayArtist == artist &&
                        ((t.album?.takeIf { it.isNotBlank() } ?: UNKNOWN_ALBUM) == albumName)
                }
                .let { albumTracksInOrder(it) }
            val idx = playingIndex(albumRows)
            if (idx >= 0) listState.animateScrollToItem(idx)
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        // Metadata artist + album win over file tags (browseTracks above).
        // Built WITHOUT the search filter so artist/album detail always finds
        // the full group; list view applies query separately.
        val artistCount = allArtistGroups.size
        val artistGroups = remember(allArtistGroups, query) {
            if (query.isBlank()) allArtistGroups
            else {
                val q = query.trim().lowercase()
                allArtistGroups.filter { it.name.lowercase().contains(q) }
            }
        }
        val lettersPresent = remember(artistGroups) {
            artistGroups.mapNotNull { g -> g.name.firstOrNull()?.uppercaseChar() }.toSet()
        }
        // A–Z on the artists root whenever we’re not inside an artist/album.
        // Shown even while the search field is open so the strip never “vanishes”.
        val showArtistIndex = mode == LibraryMode.ARTISTS &&
            selectedArtist == null &&
            selectedAlbum == null

        // Hierarchical folder browser state.
        LaunchedEffect(mode, settings.libraryRoots, base) {
            if (mode != LibraryMode.DIRECTORY) return@LaunchedEffect
            if (dirPath.isEmpty()) {
                dirPath = defaultBrowseRoot(base, settings.libraryRoots)
            }
        }

        LibraryHeader(
            mode = mode,
            base = base,
            query = query,
            filteredSize = filtered.size,
            dirSelectMode = dirSelectMode,
            dirSelected = dirSelected,
            selectedArtist = selectedArtist,
            selectedAlbum = selectedAlbum,
            artistCount = artistCount,
            onBack = {
                // Drop the search so a list query cannot hide the next level.
                query = ""
                if (selectedAlbum != null) selectedAlbum = null else selectedArtist = null
            },
            onRadio = { state.startRadioMode() },
        )

        LibraryModeBar(
            mode = mode,
            dirSelectMode = dirSelectMode,
            dirSelected = dirSelected,
            searchOpen = searchOpen,
            onSelectMode = { m ->
                mode = m
                selectedArtist = null
                selectedAlbum = null
                query = ""
                searchOpen = false
                if (m == LibraryMode.DIRECTORY) exitDirSelect()
            },
            onToggleSelect = {
                dirSelectMode = !dirSelectMode
                dirSelected = emptySet()
            },
            onToggleSearch = {
                searchOpen = !searchOpen
                if (!searchOpen) query = ""
            },
        )

        LibraryScanStatus(scanStatus)

        // File delete for “d” marks — same action as Settings, but reachable
        // while viewing Tracks / Artists / Album (was easy to miss).
        val markedDeleteCount = remember(library) { library.count { it.mark == RowMark.DELETE } }
        if (markedDeleteCount > 0) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "$markedDeleteCount marked for delete (d)",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = { showDeleteMarkedFiles = true }) {
                    Text("Delete marked files", color = MaterialTheme.colorScheme.error)
                }
            }
        }

        if (searchOpen) {
            LibrarySearchField(
                query = query,
                mode = mode,
                selectedArtist = selectedArtist,
                selectedAlbum = selectedAlbum,
                onQueryChange = { query = it },
                onClear = { query = "" },
            )
        }

        Box(modifier = Modifier.fillMaxWidth().weight(1f)) {
            Column(Modifier.fillMaxSize()) {
                // Track info panel — ~4 track rows so the list stays scrollable underneath.
                infoTrack?.let { info ->
                    // Key on path so a secondary-track rebind fully remounts the panel.
                    key(info.filePath) {
                        TrackInfoPanel(
                            state = state,
                            row = state.panelRow(info),
                            batchStatus = metadataBatchStatus,
                            onBatch = {},
                            onFindEmpty = { state.findEmptyFieldsForTrack(info) },
                            onClose = { infoTrack = null },
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 320.dp),
                        )
                    }
                }
                Box(modifier = Modifier.fillMaxWidth().weight(1f)) {
            when (mode) {
                LibraryMode.TRACKS -> TracksList(
                    state = state,
                    tracks = filtered,
                    listState = listState,
                    nowPlayingPath = nowPlaying?.path,
                    nowPlayingTitle = nowPlaying?.title,
                    nowPlayingArtist = nowPlaying?.artist,
                    playedKeys = playedKeys,
                    query = query,
                    libraryEmpty = library.isEmpty(),
                    onAdd = { addTarget = it },
                    libraryRoots = settings.libraryRoots,
                    onShowInfo = { infoTrack = it },
                    onSwitchInfoIfOpen = { selected -> if (infoTrack != null) infoTrack = selected },
                    viewedPath = viewedPath,
                    onViewSelect = { viewedPath = it.filePath },
                )
                LibraryMode.DIRECTORY -> {
                    // Search filters within the open folder’s tree (symlink-aware).
                    val browseBase = remember(base, dirPath) {
                        if (dirPath.isEmpty()) base else tracksUnderDirectory(base, dirPath)
                    }
                    val fsChildren = remember(dirPath) {
                        if (dirPath.isEmpty()) emptyList()
                        else runCatching {
                            com.slotify.app.library.listFsSubdirectories(dirPath)
                        }.getOrDefault(emptyList())
                    }
                    val browse = remember(browseBase, dirPath, query, fsChildren) {
                        val scopeTracks = if (query.isBlank()) browseBase else {
                            val q = query.trim().lowercase()
                            browseBase.filter {
                                it.displayTitle.lowercase().contains(q) ||
                                    it.displayArtist.lowercase().contains(q)
                            }
                        }
                        browseDirectory(
                            if (query.isBlank()) base else scopeTracks,
                            dirPath,
                            fsChildren,
                        )
                    }
                    DirectoryList(
                        state = state,
                        browse = browse,
                        libraryRoots = settings.libraryRoots,
                        listState = listState,
                        nowPlayingPath = nowPlaying?.path,
                        playedKeys = playedKeys,
                        query = query,
                        libraryEmpty = library.isEmpty(),
                        selectMode = dirSelectMode,
                        selectedPaths = dirSelected,
                        onNavigate = { path ->
                            dirPath = path
                            scope.launch { listState.scrollToItem(0) }
                        },
                        onEnterSelect = {
                            dirSelectMode = true
                            dirSelected = emptySet()
                        },
                        onToggleSelect = { path ->
                            dirSelected =
                                if (path in dirSelected) dirSelected - path else dirSelected + path
                        },
                        onExitSelect = { exitDirSelect() },
                        onTagSelected = {
                            tagTracks(base.filter { it.filePath in dirSelected })
                        },
                        onMoveSelected = {
                            val paths = dirSelected.toList()
                            if (paths.isEmpty()) {
                                state.showMessage("No files selected")
                            } else {
                                openFolderPicker(
                                    title = "Move ${paths.size} file(s) to…",
                                    initial = paths.first().substringBeforeLast('/', ""),
                                ) { dest ->
                                    state.moveTracksToDirectory(paths, dest)
                                    exitDirSelect()
                                }
                            }
                        },
                        onTagFiles = { tracks -> tagTracks(tracks) },
                        onMoveFiles = { tracks ->
                            val paths = tracks.map { it.filePath }
                            if (paths.isEmpty()) {
                                state.showMessage("No files to move")
                            } else {
                                openFolderPicker(
                                    title = "Move ${paths.size} file(s) to…",
                                    initial = paths.first().substringBeforeLast('/', ""),
                                ) { dest ->
                                    state.moveTracksToDirectory(paths, dest)
                                    exitDirSelect()
                                }
                            }
                        },
                        onShowInfo = { infoTrack = it },
                        onSwitchInfoIfOpen = { selected -> if (infoTrack != null) infoTrack = selected },
                        viewedPath = viewedPath,
                        onViewSelect = { viewedPath = it.filePath },
                    )
                }
                LibraryMode.ARTISTS -> when {
                    selectedAlbum != null -> {
                        val artist = selectedArtist
                        val albumName = selectedAlbum
                        if (artist != null && albumName != null) {
                            // Use the group’s own tracks (post expandArtistCredits).
                            // Re-filtering browseTracks by displayArtist missed
                            // multi-artist / cleaned credits → album looked empty.
                            val groupNow = allArtistGroups.find { it.name == artist }
                            val albumGroup = groupNow?.albums?.find { it.name == albumName }
                            val all = albumGroup?.tracks ?: expandArtistCredits(browseTracks).filter {
                                it.displayArtist == artist &&
                                    ((it.album?.takeIf { b -> b.isNotBlank() } ?: UNKNOWN_ALBUM) == albumName)
                            }
                            val tracks = remember(all, query, albumName, metaRev) {
                                val ordered = albumTracksInOrder(all)
                                if (query.isBlank()) ordered
                                else {
                                    val q = query.trim().lowercase()
                                    ordered.filter {
                                        it.displayTitle.lowercase().contains(q) ||
                                            it.displayArtist.lowercase().contains(q)
                                    }
                                }
                            }
                            val artUrl = state.albumArtUrl(artist, albumName)
                            val artistPhoto = state.artistPhotoUrl(artist)
                            val artistBio = state.artistBio(artist)
                            // Highlighted track for Set Album: playing row in this
                            // album, else the open info panel’s file.
                            val highlightedTrack = remember(nowPlaying, tracks, infoTrack) {
                                val npPath = nowPlaying?.path
                                tracks.find { t ->
                                    npPath != null && (
                                        t.filePath == npPath ||
                                            com.slotify.app.data.resolveSymlinkTarget(t.filePath) == npPath
                                        )
                                } ?: infoTrack?.let { info ->
                                    tracks.find { it.filePath == info.filePath } ?: info
                                }
                            }
                            var showSetAlbum by remember { mutableStateOf(false) }
                            var showAlbumMeta by remember { mutableStateOf(false) }
                            // Debounce: only after the album view is stable, and
                            // never re-key on browseArtRev (that restarted every
                            // auto-fetch on the Main thread when any lookup landed).
                            // Loudness is playback-only (dynamic balance / Up Next) —
                            // never analyse FFmpeg from the album/metadata view (ANR).
                            LaunchedEffect(artist, albumName, metaRev) {
                                delay(400)
                                withContext(Dispatchers.IO) {
                                    state.ensureAlbumArt(artist, albumName, all)
                                    state.ensureLibraryTracksMeta(all)
                                    state.ensureArtistLookup(artist)
                                }
                            }
                            Column(Modifier.fillMaxSize()) {
                                // Track info open → one-line header so panel + list share space.
                                AlbumHeader(
                                    artist = artist,
                                    album = albumName,
                                    artUrl = artUrl,
                                    artistPhotoUrl = artistPhoto,
                                    artistBio = artistBio,
                                    compact = infoTrack != null,
                                    onBackToArtist = {
                                        query = ""
                                        selectedAlbum = null
                                        infoTrack = null
                                        showSetAlbum = false
                                    },
                                    setAlbumEnabled = highlightedTrack != null,
                                    onSetAlbum = { showSetAlbum = true },
                                    onAlbumMeta = { showAlbumMeta = true },
                                )
                                if (showAlbumMeta) {
                                    AlbumMetaDialog(
                                        state = state,
                                        artist = artist,
                                        album = albumName,
                                        onDismiss = { showAlbumMeta = false },
                                    )
                                }
                                if (showSetAlbum) {
                                    val pickTrack = highlightedTrack
                                    if (pickTrack == null) {
                                        state.showMessage("Play or open info on a track first")
                                        showSetAlbum = false
                                    } else {
                                        SetAlbumArtDialog(
                                            state = state,
                                            track = pickTrack,
                                            artist = artist,
                                            album = albumName,
                                            onDismiss = { showSetAlbum = false },
                                        )
                                    }
                                }
                                Box(modifier = Modifier.fillMaxWidth().weight(1f)) {
                                    TracksList(
                                        state = state,
                                        tracks = tracks,
                                        listState = listState,
                                        nowPlayingPath = nowPlaying?.path,
                                        nowPlayingTitle = nowPlaying?.title,
                                        nowPlayingArtist = nowPlaying?.artist,
                                        playedKeys = playedKeys,
                                        query = query,
                                        libraryEmpty = false,
                                        onAdd = { addTarget = it },
                                        libraryRoots = settings.libraryRoots,
                                        onShowInfo = { infoTrack = it },
                                        onSwitchInfoIfOpen = { selected -> if (infoTrack != null) infoTrack = selected },
                                        viewedPath = viewedPath,
                                        onViewSelect = { viewedPath = it.filePath },
                                        radioAlbumTracks = all,
                                    )
                                }
                            }
                        }
                    }
                    selectedArtist != null -> {
                        val artistName = selectedArtist!!
                        // Same mapped groups as the list — file tags alone left
                        // locked tracks under Unknown / the old scanned album.
                        val group = allArtistGroups.find { it.name == artistName }
                        if (group == null) {
                            Text(
                                "Artist not in library",
                                modifier = Modifier.padding(24.dp),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        } else {
                            val artUrl = state.artistPhotoUrl(artistName)
                            val bio = state.artistBio(artistName)
                            var showArtistPhotoPicker by remember(artistName) { mutableStateOf(false) }
                            // Key only on artist — keying browseArtRev restarted this
                            // after every fetch and wiped the status line immediately.
                            LaunchedEffect(artistName) {
                                delay(300)
                                withContext(Dispatchers.IO) {
                                    state.ensureArtistLookup(artistName)
                                }
                            }
                            val albums = remember(group, query) {
                                if (query.isBlank()) group.albums
                                else {
                                    val q = query.trim().lowercase()
                                    group.albums.filter { it.name.lowercase().contains(q) }
                                }
                            }
                            Column(Modifier.fillMaxSize()) {
                                ArtistHeader(
                                    name = group.name,
                                    trackCount = group.trackCount,
                                    albumCount = group.albumCount,
                                    artUrl = artUrl,
                                    bio = bio,
                                    status = artistLookupStatus,
                                    lookingUp = artistLookupTarget.equals(artistName, ignoreCase = true),
                                    onLookup = {
                                        state.ensureArtistLookup(
                                            artistName,
                                            force = true,
                                            cycleBio = true,
                                        )
                                    },
                                    onFindPhoto = {
                                        state.ensureArtistLookup(
                                            artistName,
                                            force = true,
                                            cycleBio = false,
                                        )
                                    },
                                    onPickLibraryPhoto = { showArtistPhotoPicker = true },
                                    onRename = { renameArtistOpen = true },
                                    onRejectBio = { state.rejectArtistBio(artistName) },
                                )
                                // Weighted so the header (≈200dp) never eats the album list.
                                Box(modifier = Modifier.fillMaxWidth().weight(1f)) {
                                    AlbumList(
                                        albums = albums,
                                        artist = artistName,
                                        browseArtRev = browseArtRev,
                                        state = state,
                                        onOpen = { name ->
                                            query = ""
                                            selectedAlbum = name
                                        },
                                        onAddToMeta = { albumName ->
                                            metaMemberTarget = MetaMemberPending(
                                                kind = MetaplayMemberKind.ALBUM,
                                                ref = albumName,
                                                label = albumName,
                                                albumArtist = artistName,
                                            )
                                        },
                                    )
                                }
                            }
                            if (showArtistPhotoPicker) {
                                SetArtistPhotoDialog(
                                    state = state,
                                    artist = artistName,
                                    onDismiss = { showArtistPhotoPicker = false },
                                )
                            }
                        }
                    }
                    else -> {
                        if (artistGroups.isEmpty()) {
                            Text(
                                text = when {
                                    library.isEmpty() ->
                                        "Add folders in Settings, then press Scan to index your music."
                                    // Group pass still running — never claim “no match” for a full library.
                                    !browseReady && query.isBlank() -> "Loading artists…"
                                    query.isNotBlank() -> "Nothing matches \"$query\""
                                    else -> "Loading artists…"
                                },
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(24.dp),
                            )
                        } else {
                            Row(
                                modifier = Modifier.fillMaxSize(),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Box(modifier = Modifier.weight(1f).fillMaxHeight()) {
                                    ArtistList(
                                        artists = artistGroups,
                                        state = state,
                                        browseArtRev = browseArtRev,
                                        listState = artistListState,
                                        onOpen = { name ->
                                            // List search must not filter the album list underneath.
                                            query = ""
                                            selectedArtist = name
                                            selectedAlbum = null
                                        },
                                        onAddToMeta = { name ->
                                            metaMemberTarget = MetaMemberPending(
                                                kind = MetaplayMemberKind.ARTIST,
                                                ref = name,
                                                label = name,
                                            )
                                        },
                                    )
                                }
                                if (showArtistIndex) {
                                    AlphabetJumpBar(
                                        lettersPresent = lettersPresent,
                                        onLetter = { letter ->
                                            val idx = artistJumpIndex(artistGroups, letter)
                                            if (idx >= 0) {
                                                scope.launch {
                                                    artistListState.animateScrollToItem(idx)
                                                }
                                            }
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
                }
            }
        }
        }
    }

    addTarget?.let { track ->
        AddToPlaylistDialog(
            track = track,
            playlists = playlists.filterNot { it.trashed },
            metaplaylists = metaplaylists,
            lastAddedId = settings.lastAddedPlaylistId,
            allowPlaylists = true,
            onCreate = { name ->
                state.createPlaylistWithTrack(name, track)
                addTarget = null
            },
            onAdd = { playlistId ->
                state.addToPlaylist(playlistId, track)
                addTarget = null
            },
            onCreateMetaplay = { name ->
                state.createMetaplay(name)?.let { id ->
                    state.addTrackToMetaplay(id, track)
                }
                addTarget = null
            },
            onAddMetaplay = { metaplayId ->
                state.addTrackToMetaplay(metaplayId, track)
                addTarget = null
            },
            onDismiss = { addTarget = null },
        )
    }

    metaMemberTarget?.let { pending ->
        // Dummy track subtitle for member adds — dialog still needs a LocalTrack.
        val dummy = LocalTrack(filePath = "", title = pending.label, artist = pending.label)
        AddToPlaylistDialog(
            track = dummy,
            playlists = emptyList(),
            metaplaylists = metaplaylists,
            allowPlaylists = false,
            initialTab = AddTargetTab.METAPLAYS,
            onCreate = {},
            onAdd = {},
            onCreateMetaplay = { name ->
                state.createMetaplay(name)?.let { id ->
                    state.addMemberToMetaplay(
                        metaplayId = id,
                        kind = pending.kind,
                        ref = pending.ref,
                        label = pending.label,
                        albumArtist = pending.albumArtist,
                    )
                }
                metaMemberTarget = null
            },
            onAddMetaplay = { metaplayId ->
                state.addMemberToMetaplay(
                    metaplayId = metaplayId,
                    kind = pending.kind,
                    ref = pending.ref,
                    label = pending.label,
                    albumArtist = pending.albumArtist,
                )
                metaMemberTarget = null
            },
            onDismiss = { metaMemberTarget = null },
        )
    }

    tagTarget?.let { target ->
        TagFileDialog(
            target = target,
            onSave = { artist, album ->
                state.applyFileTags(target.paths, artist, album)
                tagTarget = null
            },
            onDismiss = { tagTarget = null },
        )
    }

    if (showDeleteMarkedFiles) {
        val n = library.count { it.mark == RowMark.DELETE }
        AlertDialog(
            onDismissRequest = { showDeleteMarkedFiles = false },
            title = { Text("Delete $n marked file(s)?") },
            text = {
                Text(
                    "Removes the marked songs’ files from disk and drops them " +
                        "from the library index. This cannot be undone.",
                    style = MaterialTheme.typography.bodyMedium,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    state.deleteMarkedLibraryFiles()
                    showDeleteMarkedFiles = false
                }) {
                    Text("Delete", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteMarkedFiles = false }) { Text("Cancel") }
            },
        )
    }

    folderPickTitle?.let { title ->
        val action = folderPickAction
        FolderPickerDialog(
            initialPath = folderPickInitial,
            title = title,
            onPick = { path -> action?.invoke(path) },
            onDismiss = {
                folderPickTitle = null
                folderPickAction = null
            },
        )
    }

    if (renameArtistOpen && selectedArtist != null) {
        RenameArtistDialog(
            currentName = selectedArtist!!,
            onRename = { newName ->
                if (state.renameArtist(selectedArtist!!, newName)) {
                    selectedArtist = newName.trim()
                    selectedAlbum = null
                }
                renameArtistOpen = false
            },
            onDismiss = { renameArtistOpen = false },
        )
    }
}


// ── Library chrome (view-only extraction — no logic moves) ──

@Composable
private fun LibraryHeader(
    mode: LibraryMode,
    base: List<LocalTrack>,
    query: String,
    filteredSize: Int,
    dirSelectMode: Boolean,
    dirSelected: Set<String>,
    selectedArtist: String?,
    selectedAlbum: String?,
    artistCount: Int,
    onBack: () -> Unit,
    onRadio: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f, fill = true)) {
            Text(
                text = "Library",
                style = MaterialTheme.typography.headlineSmall,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = when (mode) {
                    LibraryMode.TRACKS ->
                        "${base.size} file(s)" +
                            if (query.isNotBlank()) " · $filteredSize match(es)" else ""
                    LibraryMode.DIRECTORY -> {
                        val untagged = remember(base) { base.count { it.needsTagWrite() } }
                        if (dirSelectMode) {
                            "${dirSelected.size} selected"
                        } else {
                            "${base.size} file(s)" +
                                if (untagged > 0) " · $untagged untagged" else ""
                        }
                    }
                    LibraryMode.ARTISTS -> {
                        val album = selectedAlbum
                        val artistSel = selectedArtist
                        when {
                            album != null -> "Album"
                            artistSel != null -> artistSel
                            else -> "$artistCount artist(s)"
                        }
                    }
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (mode == LibraryMode.ARTISTS && (selectedArtist != null || selectedAlbum != null)) {
            IconButton(onClick = { onBack() }) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
            }
        }
        // Compact header: Radio only (Find current = tap playing row; Scan lives in Settings).
        if (mode == LibraryMode.TRACKS) {
            FilledTonalButton(
                onClick = { onRadio() },
                contentPadding = androidx.compose.foundation.layout.PaddingValues(
                    horizontal = 10.dp,
                    vertical = 6.dp,
                ),
            ) {
                Icon(Icons.Default.Shuffle, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(4.dp))
                Text("Radio", maxLines = 1, softWrap = false)
            }
        }
    }

}

@Composable
private fun LibraryModeBar(
    mode: LibraryMode,
    dirSelectMode: Boolean,
    dirSelected: Set<String>,
    searchOpen: Boolean,
    onSelectMode: (LibraryMode) -> Unit,
    onToggleSelect: () -> Unit,
    onToggleSearch: () -> Unit,
) {
    // Tracks | Artists | Folders | search toggle (field expands under this row).
    // fillMaxWidth is required so the trailing search icon stays pinned right
    // (weight(1f) on the spacer is a no-op in a wrap-content Row).
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        FilterChip(
            selected = mode == LibraryMode.TRACKS,
            onClick = { onSelectMode(LibraryMode.TRACKS) },
            label = { Text("Tracks") },
        )
        FilterChip(
            selected = mode == LibraryMode.ARTISTS,
            onClick = { onSelectMode(LibraryMode.ARTISTS) },
            label = { Text("Artists") },
        )
        FilterChip(
            selected = mode == LibraryMode.DIRECTORY,
            onClick = { onSelectMode(LibraryMode.DIRECTORY) },
            label = { Text("Folders") },
        )
        if (mode == LibraryMode.DIRECTORY) {
            FilterChip(
                selected = dirSelectMode,
                onClick = { onToggleSelect() },
                label = {
                    Text(
                        if (dirSelectMode) {
                            if (dirSelected.isEmpty()) "Selecting…"
                            else "Selected ${dirSelected.size}"
                        } else {
                            "Select"
                        },
                    )
                },
            )
        }
        Spacer(Modifier.weight(1f))
        IconButton(
            onClick = { onToggleSearch() },
            modifier = Modifier.size(40.dp),
        ) {
            Icon(
                imageVector = if (searchOpen) Icons.Default.Close else Icons.Default.Search,
                contentDescription = if (searchOpen) "Close search" else "Search",
                tint = MaterialTheme.colorScheme.primary,
            )
        }
    }

}

@Composable
private fun LibraryScanStatus(scanStatus: String?) {
    scanStatus?.let { status ->
        Text(
            text = status,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(horizontal = 16.dp),
        )
        if (status.startsWith("Scanning") || status.startsWith("Reading")) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth().padding(top = 4.dp))
        }
    }

}

@Composable
private fun LibrarySearchField(
    query: String,
    mode: LibraryMode,
    selectedArtist: String?,
    selectedAlbum: String?,
    onQueryChange: (String) -> Unit,
    onClear: () -> Unit,
) {
        OutlinedTextField(
            value = query,
            onValueChange = { onQueryChange(it) },
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            placeholder = {
                Text(
                    when {
                        mode == LibraryMode.ARTISTS && selectedAlbum != null -> "Search tracks"
                        mode == LibraryMode.ARTISTS && selectedArtist != null -> "Search albums"
                        mode == LibraryMode.ARTISTS -> "Search artists"
                        mode == LibraryMode.DIRECTORY -> "Search folder, title, or artist"
                        else -> "Search title or artist"
                    },
                )
            },
            leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
            trailingIcon = {
                if (query.isNotEmpty()) {
                    IconButton(onClick = { onClear() }) {
                        Icon(Icons.Default.Close, contentDescription = "Clear search")
                    }
                }
            },
            singleLine = true,
        )

}


// ── Hierarchical folder browser (file-management style) ──

@Composable
private fun DirectoryList(
    state: AppCoordinator,
    browse: com.slotify.app.library.DirectoryBrowse,
    libraryRoots: List<String>,
    listState: androidx.compose.foundation.lazy.LazyListState,
    nowPlayingPath: String?,
    playedKeys: Set<String>,
    query: String,
    libraryEmpty: Boolean,
    selectMode: Boolean,
    selectedPaths: Set<String>,
    onNavigate: (String) -> Unit,
    onEnterSelect: () -> Unit,
    onToggleSelect: (String) -> Unit,
    onExitSelect: () -> Unit,
    onTagSelected: () -> Unit,
    onMoveSelected: () -> Unit,
    onTagFiles: (List<LocalTrack>) -> Unit,
    onMoveFiles: (List<LocalTrack>) -> Unit,
    onShowInfo: ((LocalTrack) -> Unit)? = null,
    onSwitchInfoIfOpen: ((LocalTrack) -> Unit)? = null,
    viewedPath: String? = null,
    onViewSelect: ((LocalTrack) -> Unit)? = null,
) {
    val parent = parentDirectory(browse.path)
    val crumbs = remember(browse.path) { pathCrumbs(browse.path) }
    val hereFiles = browse.files
    val selectedHere = hereFiles.count { it.filePath in selectedPaths }

    // List rows: optional parent, then subfolders, then files.
    val rows = remember(browse) {
        buildList {
            if (parent != null) add(DirNavRow.Parent(parent))
            for (d in browse.subdirs) add(DirNavRow.Subdir(d))
            for (f in hereFiles) add(DirNavRow.FileRow(f))
        }
    }

    Column(modifier = Modifier.fillMaxWidth().fillMaxHeight()) {
        // ── Top function buttons (no per-track action icons) ──
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (selectMode) {
                Text(
                    text = if (selectedPaths.isEmpty()) {
                        "Tap to select"
                    } else {
                        "${selectedPaths.size} selected"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                TextButton(
                    onClick = {
                        hereFiles.forEach { onToggleSelect(it.filePath) }
                    },
                    enabled = hereFiles.isNotEmpty(),
                ) { Text("All here") }
                TextButton(
                    onClick = {
                        // Select everything under this folder (recursive).
                        tracksUnderDirectory(state.library.value, browse.path)
                            .forEach { onToggleSelect(it.filePath) }
                    },
                ) { Text("Tree") }
                TextButton(
                    onClick = onTagSelected,
                    enabled = selectedPaths.isNotEmpty(),
                ) { Text("Tag…") }
                TextButton(
                    onClick = onMoveSelected,
                    enabled = selectedPaths.isNotEmpty(),
                ) { Text("Move…") }
                TextButton(onClick = onExitSelect) { Text("Done") }
            } else {
                Text(
                    text = "${browse.subdirs.size} folder(s) · ${hereFiles.size} file(s)",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                TextButton(
                    onClick = {
                        if (hereFiles.isEmpty()) {
                            state.showMessage("No files in this folder")
                        } else {
                            onTagFiles(hereFiles)
                        }
                    },
                    enabled = hereFiles.isNotEmpty(),
                ) {
                    Icon(
                        Icons.Default.Edit,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(Modifier.width(4.dp))
                    Text("Tag")
                }
                TextButton(
                    onClick = {
                        if (hereFiles.isEmpty()) {
                            state.showMessage("No files in this folder")
                        } else {
                            onMoveFiles(hereFiles)
                        }
                    },
                    enabled = hereFiles.isNotEmpty(),
                ) {
                    Icon(
                        Icons.Default.FolderOpen,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(Modifier.width(4.dp))
                    Text("Move")
                }
                TextButton(onClick = onEnterSelect) { Text("Select") }
            }
        }

        // ── Breadcrumb ──
        if (crumbs.isNotEmpty()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                crumbs.forEachIndexed { i, crumb ->
                    if (i > 0) {
                        Text(
                            text = " / ",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    val label = crumb.substringAfterLast('/').ifBlank { crumb }
                    TextButton(
                        onClick = { onNavigate(crumb) },
                        modifier = Modifier.padding(horizontal = 2.dp),
                    ) {
                        Text(
                            text = label,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (i == crumbs.lastIndex) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            maxLines = 1,
                        )
                    }
                }
            }
        }

        // ── List ──
        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            if (libraryEmpty) {
                Text(
                    text = "Add folders in Settings, then press Scan to index your music.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(24.dp),
                )
            } else if (rows.isEmpty()) {
                Text(
                    text = if (query.isNotBlank()) {
                        "Nothing matches \"$query\""
                    } else if (browse.path.isEmpty()) {
                        "No folders yet — run a library scan"
                    } else {
                        "Empty folder"
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(24.dp),
                )
            } else {
                CoverBackdrop(state)
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    state = listState,
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
                ) {
                    items(rows, key = { row ->
                        when (row) {
                            is DirNavRow.Parent -> "up:${row.path}"
                            is DirNavRow.Subdir -> "d:${row.path}"
                            is DirNavRow.FileRow -> "f:${row.track.filePath}"
                        }
                    }) { row ->
                        when (row) {
                            is DirNavRow.Parent -> DirectoryNavRow(
                                icon = Icons.AutoMirrored.Filled.ArrowBack,
                                title = "…",
                                subtitle = row.path.substringAfterLast('/').ifBlank { row.path },
                                onClick = { onNavigate(row.path) },
                            )
                            is DirNavRow.Subdir -> {
                                val name = row.path.substringAfterLast('/')
                                val count = remember(browse.path, row.path) {
                                    tracksUnderDirectory(state.library.value, row.path).size
                                }
                                DirectoryNavRow(
                                    icon = Icons.Default.Folder,
                                    title = name,
                                    subtitle = "$count track(s)",
                                    selected = false,
                                    onClick = { onNavigate(row.path) },
                                )
                            }
                            is DirNavRow.FileRow -> {
                                val track = row.track
                                val selected = track.filePath in selectedPaths
                                val isCurrent = nowPlayingPath != null && (
                                    track.filePath == nowPlayingPath ||
                                        com.slotify.app.data.resolveSymlinkTarget(track.filePath) == nowPlayingPath
                                    )
                                LibraryTrackRow(
                                    state = state,
                                    track = track,
                                    index = hereFiles.indexOfFirst { it.filePath == track.filePath },
                                    tracks = hereFiles,
                                    isCurrent = !selectMode && isCurrent,
                                    isPlayed = track.filePath in playedKeys,
                                    onAdd = { state.showMessage("Use Select → Add from Tracks if needed") },
                                    showTag = false,
                                    showMove = false,
                                    selectMode = selectMode,
                                    selected = selected,
                                    onSelectToggle = { onToggleSelect(track.filePath) },
                                    onShowInfo = onShowInfo,
                                    onSwitchInfoIfOpen = onSwitchInfoIfOpen,
                                    onViewSelect = onViewSelect,
                                    isViewed = viewedPath != null && (
                                        track.filePath == viewedPath ||
                                            com.slotify.app.data.resolveSymlinkTarget(track.filePath) == viewedPath
                                        ),
                                    playbackActive = nowPlayingPath != null,
                                )
                            }
                        }
                    }
                }
            }
        }

        // ── Selection status ──
        if (selectMode && selectedPaths.isNotEmpty()) {
            Text(
                text = "Selected ${selectedPaths.size} · ${selectedHere} in this folder",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            )
        }
    }
}

private sealed interface DirNavRow {
    data class Parent(val path: String) : DirNavRow
    data class Subdir(val path: String) : DirNavRow
    data class FileRow(val track: LocalTrack) : DirNavRow
}

@Composable
private fun DirectoryNavRow(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    subtitle: String,
    onClick: () -> Unit,
    selected: Boolean = false,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            icon,
            contentDescription = null,
            tint = if (selected) {
                MaterialTheme.colorScheme.primary
            } else {
                MaterialTheme.colorScheme.primary.copy(alpha = 0.85f)
            },
            modifier = Modifier.size(22.dp),
        )
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/**
 * Pick one of the images attached to [track] (sidecar URL, metadata art,
 * cover cache, embedded) and pin it as this album’s browse cover.
 */
@Composable
private fun SetAlbumArtDialog(
    state: AppCoordinator,
    track: LocalTrack,
    artist: String,
    album: String,
    onDismiss: () -> Unit,
) {
    var candidates by remember(track.filePath) { mutableStateOf<List<String>?>(null) }
    LaunchedEffect(track.filePath) {
        candidates = state.collectAlbumArtCandidates(track)
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Set Album art") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "From “${track.displayTitle}” · $artist — $album",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                when (val list = candidates) {
                    null -> Text("Loading images…", style = MaterialTheme.typography.bodySmall)
                    else -> if (list.isEmpty()) {
                        Text(
                            "No images found on this track",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        LazyVerticalGrid(
                            columns = GridCells.Fixed(3),
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 280.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            items(list, key = { it }) { url ->
                                BrowseArtImage(
                                    url = url,
                                    contentDescription = "Album art candidate",
                                    placeholder = BrowseArtPlaceholder.Album,
                                    modifier = Modifier
                                        .size(88.dp)
                                        .clickable {
                                            state.setAlbumArt(artist, album, url)
                                            onDismiss()
                                        },
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

/**
 * Rename artist: rewrites tags on every matching library file and moves
 * browse photo/bio (AppCoordinator.renameArtist).
 */
@Composable
private fun RenameArtistDialog(
    currentName: String,
    onRename: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var draft by remember(currentName) { mutableStateOf(currentName) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Rename artist") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "Updates the artist tag on every file currently under “$currentName”.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = draft,
                    onValueChange = { draft = it },
                    label = { Text("Artist name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val next = draft.trim()
                    if (next.isNotEmpty() && next != currentName) onRename(next)
                },
                enabled = draft.trim().isNotEmpty() && draft.trim() != currentName,
            ) { Text("Rename") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

/** Write artist/album into file tags for one file or a folder’s untagged set. */
@Composable
private fun TagFileDialog(
    target: TagTarget,
    onSave: (artist: String, album: String) -> Unit,
    onDismiss: () -> Unit,
) {
    var artist by remember(target) { mutableStateOf(target.initialArtist) }
    var album by remember(target) { mutableStateOf(target.initialAlbum) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(target.title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    text = "Written into the audio file tags (blank fields are left alone).",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = artist,
                    onValueChange = { artist = it },
                    label = { Text("Artist") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = album,
                    onValueChange = { album = it },
                    label = { Text("Album") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onSave(artist, album) },
                enabled = artist.isNotBlank() || album.isNotBlank(),
            ) { Text("Write tags") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

// ── Shared track list (flat library + album drill-down) ──

@Composable
private fun TracksList(
    state: AppCoordinator,
    tracks: List<LocalTrack>,
    listState: androidx.compose.foundation.lazy.LazyListState,
    nowPlayingPath: String?,
    nowPlayingTitle: String?,
    nowPlayingArtist: String?,
    playedKeys: Set<String>,
    query: String,
    libraryEmpty: Boolean,
    onAdd: (LocalTrack) -> Unit,
    libraryRoots: List<String>,
    onShowInfo: ((LocalTrack) -> Unit)? = null,
    /** Rebind info only when already open — never open it from a row tap. */
    onSwitchInfoIfOpen: ((LocalTrack) -> Unit)? = null,
    viewedPath: String? = null,
    onViewSelect: ((LocalTrack) -> Unit)? = null,
    /**
     * Full album list for radio double-tap (album drill-down). When null,
     * rows fall back to [AppCoordinator.albumTracksFor] (Tracks list).
     */
    radioAlbumTracks: List<LocalTrack>? = null,
) {
    if (tracks.isEmpty()) {
        Text(
            text = if (libraryEmpty) {
                "Add folders in Settings, then press Scan to index your music."
            } else if (query.isNotBlank()) {
                "Nothing matches \"$query\""
            } else {
                "No tracks"
            },
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(24.dp),
        )
        return
    }
    Box(modifier = Modifier.fillMaxSize()) {
        CoverBackdrop(state)
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            state = listState,
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
        ) {
            itemsIndexed(tracks, key = { _, it -> it.filePath }) { index, track ->
                LibraryTrackRow(
                    state = state,
                    track = track,
                    index = index,
                    tracks = tracks,
                    isCurrent = nowPlayingPath != null && (
                        track.filePath == nowPlayingPath ||
                            com.slotify.app.data.resolveSymlinkTarget(track.filePath) == nowPlayingPath
                        ),
                    isPlayed = track.filePath in playedKeys,
                    onAdd = { onAdd(track) },
                    libraryRoots = libraryRoots,
                    onShowInfo = onShowInfo,
                    onSwitchInfoIfOpen = onSwitchInfoIfOpen,
                    onViewSelect = onViewSelect,
                    isViewed = viewedPath != null && (
                        track.filePath == viewedPath ||
                            com.slotify.app.data.resolveSymlinkTarget(track.filePath) == viewedPath
                        ),
                    playbackActive = nowPlayingPath != null,
                    radioAlbumTracks = radioAlbumTracks,
                )
            }
        }
    }
}

@Composable
private fun LibraryTrackRow(
    state: AppCoordinator,
    track: LocalTrack,
    index: Int,
    tracks: List<LocalTrack>,
    isCurrent: Boolean,
    isPlayed: Boolean,
    onAdd: () -> Unit,
    libraryRoots: List<String> = emptyList(),
    /** Open or rebind the info panel (info button / first tap on playing row). */
    onShowInfo: ((LocalTrack) -> Unit)? = null,
    /** Rebind info only if the panel is already open — never open it. */
    onSwitchInfoIfOpen: ((LocalTrack) -> Unit)? = null,
    /** Highlight this row as the user’s selected (non-playing) track. */
    onViewSelect: ((LocalTrack) -> Unit)? = null,
    isViewed: Boolean = false,
    /** True while any track is playing — other rows then select-only on first tap. */
    playbackActive: Boolean = false,
    showTag: Boolean = false,
    onTag: (() -> Unit)? = null,
    showMove: Boolean = false,
    onMove: (() -> Unit)? = null,
    selectMode: Boolean = false,
    selected: Boolean = false,
    onSelectToggle: (() -> Unit)? = null,
    /** Full album for radio double-tap when this list is an album drill-down. */
    radioAlbumTracks: List<LocalTrack>? = null,
) {
    val markDimmed = track.mark != null
    val titleColor = when {
        track.mark == RowMark.DELETE -> MaterialTheme.colorScheme.error
        isPlayed || markDimmed ->
            MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f)
        else -> MaterialTheme.colorScheme.onSurface
    }
    val subColor = when {
        track.mark == RowMark.DELETE ->
            MaterialTheme.colorScheme.error.copy(alpha = 0.85f)
        isPlayed || markDimmed ->
            MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    // Loudness chip — same 0–99 store as playlist rows (revision-reactive).
    val loudnessRev by state.loudnessRevision.collectAsState()
    @Suppress("UNUSED_EXPRESSION") loudnessRev
    val chip = state.loudnessChipForPath(track.filePath)
    val trackLoudness = if (chip != null) {
        state.loudnessFor(track.filePath)
            ?: state.loudnessFor(
                com.slotify.app.data.resolveSymlinkTarget(track.filePath),
            )
    } else {
        null
    }
    val isRadio by state.isRadioMode.collectAsState()
    var showLoudnessSheet by remember { mutableStateOf(false) }
    if (showLoudnessSheet && trackLoudness != null) {
        // Dialog-only state — keep player position out of every row’s composition
        // (snapshot polls ~400ms and recomposed the whole list → jank).
        val settings by state.settings.collectAsState()
        val playerSnap by state.playerSnapshot.collectAsState()
        val liveNowPlaying by state.nowPlaying.collectAsState()
        val resolvedPath = com.slotify.app.data.resolveSymlinkTarget(track.filePath)
        val meanLufs = if (isRadio) {
            state.playlistMeanLufs(com.slotify.app.state.SESSION_LOUDNESS_ID)
        } else {
            null
        }
        LoudnessDetailDialog(
            track = trackLoudness,
            meanLufs = meanLufs,
            maxBoostDb = settings.loudnessMaxBoostDb,
            balanceEnabled = settings.loudnessBalance,
            isPlaying = playerSnap.isPlaying,
            onDismiss = { showLoudnessSheet = false },
            onMode = { mode, gain, limitThreshold ->
                state.setLoudnessCorrectionForPath(
                    resolvedPath,
                    mode,
                    gain,
                    customLimitThresholdDb = limitThreshold,
                )
                if (mode == com.slotify.app.loudness.CorrectionMode.CUSTOM &&
                    !settings.loudnessBalance
                ) {
                    state.updateSettings { it.copy(loudnessBalance = true) }
                }
                val np = liveNowPlaying?.path
                if (np != null &&
                    com.slotify.app.loudness.loudnessKey(np) ==
                    com.slotify.app.loudness.loudnessKey(resolvedPath)
                ) {
                    state.refreshLoudnessForCurrentTrack()
                }
            },
        )
    }
    // Radio browse: first tap arms ~1s “view only”; second tap plays the album.
    var pendingAlbumPath by remember(track.filePath) { mutableStateOf<String?>(null) }
    var pendingAlbumMark by remember {
        mutableStateOf<kotlin.time.TimeSource.Monotonic.ValueTimeMark?>(null)
    }
    // Double-tap target within 1s: playing row → pause; other row (playback active) → play.
    var pendingPath by remember(track.filePath) { mutableStateOf<String?>(null) }
    var pendingMark by remember {
        mutableStateOf<kotlin.time.TimeSource.Monotonic.ValueTimeMark?>(null)
    }
    val viewedTint = MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)
    val rawPath = track.displayPath ?: track.filePath
    val slotifyOwned = com.slotify.app.data.isUnderSlotifyRoot(rawPath)
    val sourceLabel = when {
        slotifyOwned -> "Slotify · " + (track.relativeToRoots(libraryRoots)
            ?: rawPath.substringAfterLast('/'))
        else -> track.relativeToRoots(libraryRoots)
            ?.substringBeforeLast('/', missingDelimiterValue = "")
            ?.takeIf { it.isNotEmpty() }
            ?: rawPath.substringBeforeLast('/', missingDelimiterValue = rawPath)
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (isCurrent) Modifier.playingRowCrystal() else Modifier)
            .then(
                if (!isCurrent && (isViewed || pendingAlbumPath == track.filePath)) {
                    Modifier.background(viewedTint)
                } else {
                    Modifier
                },
            )
            .clickable {
                if (selectMode) {
                    onSelectToggle?.invoke()
                    return@clickable
                }
                if (isRadio) {
                    val now = kotlin.time.TimeSource.Monotonic.markNow()
                    val forceAlbum = pendingAlbumPath == track.filePath &&
                        pendingAlbumMark != null &&
                        (now - pendingAlbumMark!!).inWholeMilliseconds < 1_000L
                    if (forceAlbum) {
                        pendingAlbumPath = null
                        pendingAlbumMark = null
                        // Prefer the on-screen album list (post grouping/expand) —
                        // re-querying _library by displayArtist missed multi-credit rows.
                        val album = radioAlbumTracks ?: state.albumTracksFor(track)
                        val idx = album.indexOfFirst {
                            it.filePath == track.filePath ||
                                it.fileIdentity() == track.fileIdentity()
                        }
                        if (album.isEmpty()) {
                            state.showMessage("No album tracks found for this row")
                        } else {
                            state.playAlbumEndingRadio(album, idx.coerceAtLeast(0))
                        }
                    } else {
                        // First tap: change which track is viewed — not playback.
                        pendingAlbumPath = track.filePath
                        pendingPath = null
                        pendingMark = null
                        pendingAlbumMark = now
                        onViewSelect?.invoke(track)
                    }
                    return@clickable
                }

                val now = kotlin.time.TimeSource.Monotonic.markNow()
                val forceAction = pendingPath == track.filePath &&
                    pendingMark != null &&
                    (now - pendingMark!!).inWholeMilliseconds < 1_000L
                if (forceAction) {
                    pendingPath = null
                    pendingMark = null
                    if (isCurrent) {
                        state.togglePlay()
                    } else {
                        state.requestLibraryPick(tracks, index)
                    }
                    return@clickable
                }

                // First tap
                pendingPath = track.filePath
                pendingMark = now
                when {
                    // Playing row: select + show info; double-tap pauses. Never pause on first tap.
                    isCurrent -> {
                        onViewSelect?.invoke(track)
                        onShowInfo?.invoke(track)
                    }
                    // Nothing playing: start immediately (nothing to disturb).
                    !playbackActive -> {
                        pendingPath = null
                        pendingMark = null
                        onViewSelect?.invoke(track)
                        // If the info panel is already open, rebind it before play starts.
                        onSwitchInfoIfOpen?.invoke(track)
                        state.requestLibraryPick(tracks, index)
                    }
                    // Another track while playing: select only — partial highlight;
                    // rebind info only if already open (never open it). Double-tap plays.
                    else -> {
                        onViewSelect?.invoke(track)
                        onSwitchInfoIfOpen?.invoke(track)
                    }
                }
            }
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (selectMode) {
            Checkbox(
                checked = selected,
                onCheckedChange = { onSelectToggle?.invoke() },
            )
        } else {
            MarkChip(
                mark = track.mark,
                onClick = { state.cycleLibraryRowMark(track.filePath) },
            )
        }
        Spacer(Modifier.width(6.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = track.displayTitle,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                color = titleColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = buildString {
                    append(track.displayArtist)
                    track.album?.let { append(" · ").append(it) }
                },
                style = MaterialTheme.typography.bodySmall,
                color = subColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = sourceLabel,
                style = MaterialTheme.typography.labelSmall,
                color = subColor.copy(alpha = 0.75f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.width(6.dp))
        // Duration only when known — no “—” placeholder next to the actions.
        track.durationMs?.let { ms ->
            Text(
                text = formatMs(ms),
                style = MaterialTheme.typography.bodySmall,
                color = subColor,
            )
        }
        if (chip != null) {
            Text(
                text = chip.toString(),
                style = MaterialTheme.typography.labelSmall,
                color = if (trackLoudness?.correction ==
                    com.slotify.app.loudness.CorrectionMode.CUSTOM || chip < 40
                ) {
                    MaterialTheme.colorScheme.tertiary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
                modifier = Modifier
                    .padding(horizontal = 4.dp)
                    .background(
                        if (trackLoudness?.correction ==
                            com.slotify.app.loudness.CorrectionMode.CUSTOM
                        ) {
                            MaterialTheme.colorScheme.tertiary.copy(alpha = 0.22f)
                        } else {
                            MaterialTheme.colorScheme.surfaceVariant
                        },
                        MaterialTheme.shapes.small,
                    )
                    .padding(horizontal = 4.dp, vertical = 1.dp)
                    .clickable { showLoudnessSheet = true },
            )
        }
        if (onShowInfo != null && !selectMode) {
            IconButton(onClick = { onShowInfo(track) }, modifier = Modifier.size(36.dp)) {
                Icon(
                    Icons.Default.Info,
                    contentDescription = "Track info",
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(20.dp),
                )
            }
        }
        if (showTag && onTag != null) {
            IconButton(onClick = onTag, modifier = Modifier.size(36.dp)) {
                Icon(
                    Icons.Default.Edit,
                    contentDescription = "Write artist/album tags",
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(20.dp),
                )
            }
        }
        if (showMove && onMove != null) {
            IconButton(onClick = onMove, modifier = Modifier.size(36.dp)) {
                Icon(
                    Icons.Default.FolderOpen,
                    contentDescription = "Move file",
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(20.dp),
                )
            }
        }
        if (!selectMode) {
            IconButton(onClick = onAdd, modifier = Modifier.size(36.dp)) {
                Icon(
                    Icons.Default.Add,
                    contentDescription = "Add to playlist",
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(20.dp),
                )
            }
        }
    }
}

// ── Artist browse ──

/** First index of [artists] at or after [letter] (Unknown artists sort last). */
private fun artistJumpIndex(artists: List<ArtistGroup>, letter: Char): Int {
    val l = letter.uppercaseChar()
    val exact = artists.indexOfFirst {
        it.name.firstOrNull()?.uppercaseChar() == l
    }
    if (exact >= 0) return exact
    // No exact letter → first artist alphabetically after it.
    val after = artists.indexOfFirst { g ->
        val c = g.name.firstOrNull()?.uppercaseChar()
        c != null && c > l
    }
    return after.takeIf { it >= 0 } ?: artists.indexOfFirst {
        it.name.equals("Unknown artist", ignoreCase = true)
    }.takeIf { it >= 0 } ?: 0
}

/** Right-edge A–Z strip; dim letters with no artists. */
@Composable
private fun AlphabetJumpBar(
    lettersPresent: Set<Char>,
    onLetter: (Char) -> Unit,
) {
    Column(
        modifier = Modifier
            .width(32.dp)
            .fillMaxHeight()
            .verticalScroll(rememberScrollState())
            .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.35f))
            .padding(vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        for (c in 'A'..'Z') {
            val enabled = c in lettersPresent
            Text(
                text = c.toString(),
                style = MaterialTheme.typography.labelMedium,
                fontWeight = if (enabled) FontWeight.Bold else FontWeight.Normal,
                color = if (enabled) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f)
                },
                modifier = Modifier
                    .clickable(enabled = enabled) { onLetter(c) }
                    .padding(horizontal = 4.dp, vertical = 2.dp),
            )
        }
    }
}

@Composable
private fun ArtistList(
    artists: List<ArtistGroup>,
    state: AppCoordinator,
    browseArtRev: Int,
    listState: androidx.compose.foundation.lazy.LazyListState,
    onOpen: (String) -> Unit,
    onAddToMeta: ((String) -> Unit)? = null,
) {
    Box(modifier = Modifier.fillMaxSize()) {
        CoverBackdrop(state)
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            state = listState,
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
        ) {
            items(artists, key = { it.name }) { artist ->
                val artUrl = state.artistPhotoUrl(artist.name)
                // Scroll debounce: only artists that stay composed fire a lookup.
                // Do NOT key on browseArtRev — one finished fetch used to restart
                // every visible row’s network pull on Main.
                LaunchedEffect(artist.name) {
                    delay(500)
                    withContext(Dispatchers.IO) {
                        state.ensureArtistPhoto(artist.name)
                    }
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onOpen(artist.name) }
                        .padding(vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    BrowseArtImage(
                        url = artUrl,
                        contentDescription = null,
                        placeholder = BrowseArtPlaceholder.Artist,
                        modifier = Modifier.size(52.dp),
                    )
                    Spacer(Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = artist.name,
                            style = MaterialTheme.typography.bodyLarge,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = "${artist.trackCount} track(s) · ${artist.albumCount} album(s)",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (onAddToMeta != null) {
                        IconButton(
                            onClick = { onAddToMeta(artist.name) },
                            modifier = Modifier.padding(start = 4.dp),
                        ) {
                            Icon(
                                Icons.Default.Add,
                                contentDescription = "Add artist to MetaPlay",
                                modifier = Modifier.size(20.dp),
                                tint = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ArtistHeader(
    name: String,
    trackCount: Int,
    albumCount: Int,
    artUrl: String?,
    bio: String?,
    status: String?,
    /** True only while *this* artist’s lookup is in flight (not a global flag). */
    lookingUp: Boolean = false,
    onLookup: () -> Unit,
    /** Force photo refresh without cycling/replacing a stored bio. */
    onFindPhoto: () -> Unit = onLookup,
    onPickLibraryPhoto: () -> Unit = {},
    onRename: () -> Unit = {},
    /** Clear a wrong bio — always available from the ⋮ menu (and full-bio dialog). */
    onRejectBio: () -> Unit = {},
) {
    var showFullBio by remember(name, bio) { mutableStateOf(false) }
    var menuOpen by remember(name) { mutableStateOf(false) }
    val bioPresent = !bio.isNullOrBlank()
    val photoPresent = artUrl != null

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Row(
            verticalAlignment = Alignment.Top,
            modifier = Modifier.fillMaxWidth(),
        ) {
            // Photo + actions stacked on the left (under the picture).
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                BrowseArtImage(
                    url = artUrl,
                    contentDescription = "Photo of $name",
                    placeholder = BrowseArtPlaceholder.Artist,
                    modifier = Modifier.size(128.dp),
                )
                Box {
                    IconButton(
                        onClick = { menuOpen = true },
                        enabled = !lookingUp,
                        modifier = Modifier.size(40.dp),
                    ) {
                        Icon(
                            Icons.Default.MoreVert,
                            contentDescription = "Artist actions",
                        )
                    }
                    DropdownMenu(
                        expanded = menuOpen,
                        onDismissRequest = { menuOpen = false },
                    ) {
                        when {
                            lookingUp -> DropdownMenuItem(
                                text = { Text("Looking up…") },
                                onClick = { menuOpen = false },
                                enabled = false,
                            )
                            !photoPresent && !bioPresent -> DropdownMenuItem(
                                text = { Text("Look up artist info") },
                                onClick = {
                                    menuOpen = false
                                    onLookup()
                                },
                            )
                            !photoPresent -> {
                                DropdownMenuItem(
                                    text = { Text("Find photo") },
                                    onClick = {
                                        menuOpen = false
                                        onFindPhoto()
                                    },
                                )
                                DropdownMenuItem(
                                    text = { Text("Find other bio") },
                                    onClick = {
                                        menuOpen = false
                                        onLookup()
                                    },
                                )
                            }
                            !bioPresent -> DropdownMenuItem(
                                text = { Text("Find bio") },
                                onClick = {
                                    menuOpen = false
                                    onLookup()
                                },
                            )
                            else -> DropdownMenuItem(
                                text = { Text("Find other bio") },
                                onClick = {
                                    menuOpen = false
                                    onLookup()
                                },
                            )
                        }
                        if (photoPresent) {
                            DropdownMenuItem(
                                text = { Text("Find photo") },
                                onClick = {
                                    menuOpen = false
                                    onFindPhoto()
                                },
                            )
                        }
                        DropdownMenuItem(
                            text = {
                                Text(if (photoPresent) "Change photo…" else "From library…")
                            },
                            onClick = {
                                menuOpen = false
                                onPickLibraryPhoto()
                            },
                        )
                        if (bioPresent) {
                            DropdownMenuItem(
                                text = { Text("Reject bio") },
                                onClick = {
                                    menuOpen = false
                                    onRejectBio()
                                },
                            )
                        }
                        DropdownMenuItem(
                            text = { Text("Rename artist") },
                            onClick = {
                                menuOpen = false
                                onRename()
                            },
                        )
                    }
                }
            }
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    name,
                    style = MaterialTheme.typography.titleLarge,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = "$trackCount track(s) · $albumCount album(s)",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                // Progress + outcome line — keep visible after Find other bio so the
                // click has an obvious response (was only shown while lookingUp,
                // so a same-source result looked like a dead button).
                if (status != null) {
                    Text(
                        text = status,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (bioPresent) {
                    Text(
                        text = bio,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 10,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .padding(top = 4.dp)
                            .clickable { showFullBio = true },
                    )
                } else if (!lookingUp) {
                    Text(
                        text = "No bio yet — use ⋮ for lookup options",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                    )
                }
            }
        }
    }
    if (showFullBio && bioPresent) {
        AlertDialog(
            onDismissRequest = { showFullBio = false },
            title = { Text(name, maxLines = 2, overflow = TextOverflow.Ellipsis) },
            text = {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(max = 420.dp)
                        .verticalScroll(rememberScrollState()),
                ) {
                    Text(
                        text = bio,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { showFullBio = false }) { Text("Close") }
            },
            dismissButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(
                        onClick = {
                            showFullBio = false
                            onLookup()
                        },
                    ) { Text("Other bio") }
                    TextButton(
                        onClick = {
                            showFullBio = false
                            onRejectBio()
                        },
                    ) { Text("Reject bio") }
                }
            },
        )
    }
}

/**
 * Pick one of the images already under [artist] (album covers, track art,
 * embedded/sidecar) and pin it as the artist bio photo.
 */
@Composable
private fun SetArtistPhotoDialog(
    state: AppCoordinator,
    artist: String,
    onDismiss: () -> Unit,
) {
    var candidates by remember(artist) { mutableStateOf<List<String>?>(null) }
    LaunchedEffect(artist) {
        candidates = state.collectArtistArtCandidates(artist)
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Artist photo") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "Images from tracks and albums under “$artist”",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                when (val list = candidates) {
                    null -> Text("Loading images…", style = MaterialTheme.typography.bodySmall)
                    else -> if (list.isEmpty()) {
                        Text(
                            "No album or track art found for this artist yet",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        LazyVerticalGrid(
                            columns = GridCells.Fixed(3),
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 280.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            items(list, key = { it }) { url ->
                                BrowseArtImage(
                                    url = url,
                                    contentDescription = "Artist photo candidate",
                                    placeholder = BrowseArtPlaceholder.Album,
                                    modifier = Modifier
                                        .size(88.dp)
                                        .clickable {
                                            state.setArtistPhoto(artist, url)
                                            onDismiss()
                                        },
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

@Composable
private fun AlbumList(
    albums: List<AlbumGroup>,
    artist: String,
    browseArtRev: Int,
    state: AppCoordinator,
    onOpen: (String) -> Unit,
    onAddToMeta: ((String) -> Unit)? = null,
) {
    if (albums.isEmpty()) {
        Text(
            "No albums",
            modifier = Modifier.padding(24.dp),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        return
    }
    Box(modifier = Modifier.fillMaxSize()) {
        CoverBackdrop(state)
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
        ) {
            items(albums, key = { it.name }) { album ->
                val artUrl = state.albumArtUrl(artist, album.name)
                // Same scroll debounce as artists — no browseArtRev re-fire.
                LaunchedEffect(artist, album.name) {
                    delay(500)
                    withContext(Dispatchers.IO) {
                        state.ensureAlbumArt(artist, album.name, album.tracks)
                    }
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onOpen(album.name) }
                        .padding(vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    BrowseArtImage(
                        url = artUrl,
                        contentDescription = null,
                        placeholder = BrowseArtPlaceholder.Album,
                        modifier = Modifier.size(52.dp),
                    )
                    Spacer(Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = album.name,
                            style = MaterialTheme.typography.bodyLarge,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = "${album.trackCount} track(s)",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (onAddToMeta != null) {
                        IconButton(
                            onClick = { onAddToMeta(album.name) },
                            modifier = Modifier.padding(start = 4.dp),
                        ) {
                            Icon(
                                Icons.Default.Add,
                                contentDescription = "Add album to MetaPlay",
                                modifier = Modifier.size(20.dp),
                                tint = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AlbumHeader(
    artist: String,
    album: String,
    artUrl: String?,
    artistPhotoUrl: String?,
    artistBio: String?,
    onBackToArtist: () -> Unit,
    setAlbumEnabled: Boolean = false,
    onSetAlbum: () -> Unit = {},
    onAlbumMeta: () -> Unit = {},
    /** True while TrackInfoPanel is open — single-line bar only (no bio/cover band). */
    compact: Boolean = false,
) {
    if (compact) {
        // One line: back · small cover · album — artist. No bio/photo/Set Album.
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(
                onClick = onBackToArtist,
                modifier = Modifier.size(36.dp),
            ) {
                Icon(
                    Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = "Back to artist",
                )
            }
            BrowseArtImage(
                url = artUrl,
                contentDescription = null,
                placeholder = BrowseArtPlaceholder.Album,
                modifier = Modifier.size(32.dp),
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = album,
                style = MaterialTheme.typography.titleSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = artist,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .padding(start = 8.dp)
                    .clickable(onClick = onBackToArtist),
            )
            IconButton(
                onClick = onAlbumMeta,
                modifier = Modifier.size(32.dp),
            ) {
                Icon(
                    Icons.Default.Info,
                    contentDescription = "Album notes and credits",
                    modifier = Modifier.size(18.dp),
                    tint = MaterialTheme.colorScheme.primary,
                )
            }
        }
        return
    }

    // Full band (no info panel): left = album identity; right = artist photo + bio.
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(200.dp)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.Top,
    ) {
        IconButton(
            onClick = onBackToArtist,
            modifier = Modifier.size(40.dp),
        ) {
            Icon(
                Icons.AutoMirrored.Filled.ArrowBack,
                contentDescription = "Back to artist",
            )
        }
        // Left: album cover + title (primary).
        BrowseArtImage(
            url = artUrl,
            contentDescription = "Cover of $album",
            placeholder = BrowseArtPlaceholder.Album,
            modifier = Modifier.size(140.dp),
        )
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f).fillMaxHeight()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    album,
                    style = MaterialTheme.typography.titleLarge,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                IconButton(
                    onClick = onAlbumMeta,
                    modifier = Modifier.size(36.dp),
                ) {
                    Icon(
                        Icons.Default.Info,
                        contentDescription = "Album notes and credits",
                        modifier = Modifier.size(20.dp),
                        tint = MaterialTheme.colorScheme.primary,
                    )
                }
            }
            // Tapping the artist name returns to the artist overview.
            Text(
                text = artist,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .clickable(onClick = onBackToArtist)
                    .padding(top = 4.dp),
            )
            Text(
                text = "Album",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 4.dp),
            )
            TextButton(
                onClick = onSetAlbum,
                enabled = setAlbumEnabled,
                modifier = Modifier.padding(top = 0.dp),
            ) {
                Text("Set Album")
            }
            if (!setAlbumEnabled) {
                Text(
                    text = "Highlight a track to set art",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Spacer(Modifier.width(8.dp))
        // Right half: artist photo + short bio (tap → artist overview).
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight()
                .clickable(onClick = onBackToArtist),
            horizontalAlignment = Alignment.End,
        ) {
            BrowseArtImage(
                url = artistPhotoUrl,
                contentDescription = "Photo of $artist",
                placeholder = BrowseArtPlaceholder.Artist,
                modifier = Modifier.size(88.dp),
            )
            if (!artistBio.isNullOrBlank()) {
                Text(
                    text = artistBio,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 6,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 6.dp),
                )
            }
        }
    }
}
