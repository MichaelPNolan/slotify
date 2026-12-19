package com.slotify.app.state

import com.slotify.app.library.UNKNOWN_ALBUM
import com.slotify.app.library.UNKNOWN_ARTIST
import com.slotify.app.library.CoverArtReader
import com.slotify.app.metadata.BrowseArtEntry
import com.slotify.app.metadata.BrowseArtStore
import com.slotify.app.metadata.MusicMetaService
import com.slotify.app.metadata.MetadataStore
import com.slotify.app.metadata.artworkProviderOf
import com.slotify.app.metadata.canonicalTrackKey
import com.slotify.app.metadata.isUsableAlbumArtUrl
import com.slotify.app.metadata.isUsableArtistPhotoUrl
import com.slotify.app.metadata.resolveSongArtwork
import com.slotify.app.model.LocalTrack
import com.slotify.app.ui.importLocalBrowseArt
import com.slotify.app.ui.loadBrowseArtBytes
import com.slotify.app.ui.pruneAlbumArtDuplicatesInDir
import com.slotify.app.ui.storeAlbumArtBytes
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Pending confirmation before replacing an album’s existing artwork. */
data class PendingAlbumArtOverwrite(
    val artist: String,
    val album: String,
    val existingUrl: String?,
    val newUrl: String,
    val provider: String? = null,
    val track: LocalTrack? = null,
)

/**
 * Browse-art slice: artist photo/bio lookup, single-cover-per-album store,
 * manual pins with overwrite confirmation, backdrop fallback, and candidate
 * collection for Set Album / Set artist photo pickers.
 *
 * Store ([BrowseArtStore]) is owned by AppCoordinator (rename path still calls
 * `browseArtStore.moveArtist`). Application effects (snackbar, library keys,
 * backdrop refresh) arrive through [Host].
 */
class BrowseArtCoordinator(
    private val scope: CoroutineScope,
    private val store: BrowseArtStore,
    private val musicMeta: MusicMetaService,
    private val metadataStore: MetadataStore,
    private val coverArtReader: CoverArtReader,
    private val emit: (String) -> Unit,
    private val host: Host,
    private val browseArtDir: File = File(com.slotify.app.data.AppFiles.dataDirPath(), "browse_art"),
) {

    class Host(
        val showMessage: (String) -> Unit,
        val libraryTracks: () -> List<LocalTrack>,
        val effectiveAlbumName: (LocalTrack) -> String?,
        val onAlbumArtUpdated: (artist: String, album: String, tracks: List<LocalTrack>) -> Unit = { _, _, _ -> },
    )

    private val _revision = MutableStateFlow(0)
    /** Bumped when a browse-art fetch lands so list rows can recompose. */
    val revision: StateFlow<Int> = _revision.asStateFlow()

    private val _pendingOverwrite = MutableStateFlow<PendingAlbumArtOverwrite?>(null)
    val pendingAlbumArtOverwrite: StateFlow<PendingAlbumArtOverwrite?> =
        _pendingOverwrite.asStateFlow()
    private var pendingOverwriteCommit: (suspend () -> Unit)? = null
    private val inFlightAlbumArt = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** Cached URL for [artist], or null. Ignores notFound when a real URL is stored. */
    fun artistPhotoUrl(artist: String): String? {
        val entry = store.artist(artist) ?: return null
        return entry.url?.takeIf { it.isNotBlank() }
    }

    /** Cached artist bio / summary, or null. */
    fun artistBio(artist: String): String? =
        store.artist(artist)?.bio?.takeIf { it.isNotBlank() }

    /** Live status line for artist photo/bio lookup (null = idle). */
    private val _lookupStatus = MutableStateFlow<String?>(null)
    val artistLookupStatus: StateFlow<String?> = _lookupStatus.asStateFlow()
    /** Artist name with an in-flight lookup — UI greys only *this* artist’s button. */
    private val _lookupTarget = MutableStateFlow<String?>(null)
    val artistLookupTarget: StateFlow<String?> = _lookupTarget.asStateFlow()
    private var artistLookupInFlight = false
    private var artistLookupJob: kotlinx.coroutines.Job? = null
    /** Bumped when a new explicit lookup replaces an in-flight one. */
    private var artistLookupGen = 0

    /** True while an artist photo/bio lookup is running or still cancelling. */
    fun artistLookupActive(): Boolean = artistLookupJob?.let { !it.isCompleted } == true

    /** Cooperative stop for graceful shutdown. */
    fun stopArtistLookup() {
        artistLookupJob?.cancel()
        artistLookupInFlight = false
        _lookupTarget.value = null
        _lookupStatus.value = null
    }

    /** Cached album cover URL, or null. Accepts http(s) and local `file://`. */
    fun albumArtUrl(artist: String, album: String): String? =
        store.album(artist, album)?.takeIf { !it.notFound }?.url
            ?.takeIf { isUsableAlbumArtUrl(it) }

    /** Cached album cover URL for a library track's known artist + album, or null. */
    fun albumArtUrlForTrack(track: LocalTrack): String? {
        val (artist, album) = normalizeAlbumTarget(
            track.displayArtist,
            host.effectiveAlbumName(track) ?: track.album,
        ) ?: return null
        return albumArtUrl(artist, album)
    }

    private fun normalizeAlbumTarget(artist: String?, album: String?): Pair<String, String>? {
        val a = artist?.trim().orEmpty()
        val al = album?.trim().orEmpty()
        if (a.isEmpty() || a.equals(UNKNOWN_ARTIST, ignoreCase = true)) return null
        if (al.isEmpty() || al.equals(UNKNOWN_ALBUM, ignoreCase = true)) return null
        return a to al
    }

    /** Library tracks belonging to [artist] + [album] (including multi-artist fan-out). */
    private fun libraryTracksForAlbum(artist: String, album: String): List<LocalTrack> {
        val aLower = artist.trim().lowercase()
        val alLower = album.trim().lowercase()
        if (aLower.isEmpty() || alLower.isEmpty()) return emptyList()
        return host.libraryTracks().filter { t ->
            val tAlbum = (host.effectiveAlbumName(t) ?: t.album ?: "").trim().lowercase()
            tAlbum == alLower && (
                t.displayArtist.trim().lowercase() == aLower ||
                    t.artist.orEmpty().lowercase().split(";", ",", "&").any { it.trim() == aLower }
                )
        }
    }

    /**
     * Single canonical artwork bytes for `(artist, album)`:
     * 1. Stored album cover in [BrowseArtStore] (local file or cached remote URL);
     * 2. Fallback to embedded/local art on sibling tracks of the same album,
     *    promoted once into the canonical album file so later tracks reuse it.
     */
    suspend fun albumArtBytes(
        artist: String,
        album: String,
        sampleTracks: List<LocalTrack> = emptyList(),
    ): ByteArray? {
        val (name, title) = normalizeAlbumTarget(artist, album) ?: return null
        val existingUrl = albumArtUrl(name, title)
        if (existingUrl != null) {
            loadBrowseArtBytes(existingUrl)?.let { return it }
        }
        val candidates = sampleTracks.ifEmpty { libraryTracksForAlbum(name, title) }
        if (candidates.isEmpty()) return null
        val localBytes = withContext(Dispatchers.IO) {
            candidates.firstNotNullOfOrNull { t ->
                val path = runCatching {
                    com.slotify.app.data.resolveSymlinkTarget(t.filePath)
                }.getOrDefault(t.filePath).ifBlank { t.filePath }
                runCatching {
                    resolveSongArtwork(path) { p -> coverArtReader.readArt(p) }
                }.getOrNull()?.takeIf { it.isNotEmpty() }
            }
        } ?: return null
        val canonicalUrl = withContext(Dispatchers.IO) {
            storeAlbumArtBytes(name, title, localBytes, browseArtDir)
        }
        if (canonicalUrl != null && existingUrl == null) {
            store.putAlbum(
                artist = name,
                album = title,
                entry = BrowseArtEntry(url = canonicalUrl, provider = "local", notFound = false),
                trackKeys = candidates.map { "lib:${it.filePath}" }.distinct(),
            )
            _revision.value++
        }
        return localBytes
    }

    /** Album-art fallback bytes for a track whose own file carries no embedded art. */
    suspend fun albumArtBytesForTrack(track: LocalTrack): ByteArray? {
        val (artist, album) = normalizeAlbumTarget(
            track.displayArtist,
            host.effectiveAlbumName(track) ?: track.album,
        ) ?: return null
        val siblings = libraryTracksForAlbum(artist, album)
            .ifEmpty { listOf(track) }
        return albumArtBytes(artist, album, siblings)
    }

    /** True when this album already has a stored cover or embedded art on any track. */
    suspend fun hasExistingAlbumArt(
        artist: String,
        album: String,
        sampleTracks: List<LocalTrack> = emptyList(),
    ): Boolean {
        val (name, title) = normalizeAlbumTarget(artist, album) ?: return false
        if (albumArtUrl(name, title) != null) return true
        val candidates = sampleTracks.ifEmpty { libraryTracksForAlbum(name, title) }
        return withContext(Dispatchers.IO) {
            candidates.any { t ->
                val path = runCatching {
                    com.slotify.app.data.resolveSymlinkTarget(t.filePath)
                }.getOrDefault(t.filePath).ifBlank { t.filePath }
                runCatching {
                    resolveSongArtwork(path) { p -> coverArtReader.readArt(p) }
                }.getOrNull()?.isNotEmpty() == true
            }
        }
    }

    private fun allReferencedUrls(): Set<String> {
        val urls = HashSet<String>()
        store.allAlbums().values.forEach { e -> e.url?.takeIf { it.isNotBlank() }?.let(urls::add) }
        store.allArtists().values.forEach { e -> e.url?.takeIf { it.isNotBlank() }?.let(urls::add) }
        return urls
    }

    /**
     * Image sources attached to [track] for the album-view **Set Album**
     * picker: directory-sidecar remote URL, TrackMetadata artwork URL(s),
     * the on-disk `.cover.jpg`, and imported embedded/sidecar bytes
     * (`file://` via [importLocalBrowseArt]). Deduped, stable order.
     */
    suspend fun collectAlbumArtCandidates(track: LocalTrack): List<String> {
        val out = LinkedHashSet<String>()
        val path = runCatching {
            com.slotify.app.data.resolveSymlinkTarget(track.filePath)
        }.getOrDefault(track.filePath).ifBlank { track.filePath }

        // Provider URLs already stored for this file (canonical path key).
        // Sidecar remote URL is recovery-only — SQL artworkUrl is the source.
        metadataStore.get(canonicalTrackKey(track.filePath))?.artworkUrl
            ?.takeIf { it.isNotBlank() }
            ?.let { out.add(it) }

        // On-disk cover cache next to the audio file.
        runCatching {
            val cover = com.slotify.app.metadata.artworkCacheFileFor(path)
            if (cover.isFile && cover.length() > 0L) "file://${cover.absolutePath}" else null
        }.getOrNull()?.let { out.add(it) }

        // Sidecar / embedded / cover bytes → browse-cache file:// (may equal cover).
        val bytes = withContext(Dispatchers.IO) {
            runCatching {
                resolveSongArtwork(path) { p -> coverArtReader.readArt(p) }
            }.getOrNull()
        }
        if (bytes != null && bytes.isNotEmpty()) {
            importLocalBrowseArt("set-album:$path", bytes)?.let { out.add(it) }
        }

        return out.filter { isUsableAlbumArtUrl(it) }
    }

    /**
     * Pin a user-chosen image as the single artwork for `(artist, album)`.
     * If the album already has artwork (and the URL differs), stages a
     * Keep / Overwrite confirmation dialog instead of silently replacing it.
     */
    fun setAlbumArt(
        artist: String,
        album: String,
        url: String,
        overwriteExisting: Boolean = false,
        provider: String = "manual",
        track: LocalTrack? = null,
    ) {
        val (name, title) = normalizeAlbumTarget(artist, album) ?: return
        if (url.isBlank() || !isUsableAlbumArtUrl(url)) {
            host.showMessage("That image can’t be used as album art")
            return
        }
        val existingUrl = albumArtUrl(name, title)
        if (!overwriteExisting && existingUrl != null && existingUrl != url) {
            _pendingOverwrite.value = PendingAlbumArtOverwrite(
                artist = name,
                album = title,
                existingUrl = existingUrl,
                newUrl = url,
                provider = provider,
                track = track,
            )
            pendingOverwriteCommit = {
                applyAlbumArtInternal(name, title, newUrl = url, newBytes = null, provider = provider, track = track)
            }
            return
        }
        scope.launch {
            applyAlbumArtInternal(name, title, newUrl = url, newBytes = null, provider = provider, track = track)
        }
    }

    /**
     * Store new artwork (from a remote provider search) for `(artist, album)`.
     * Asks before overwriting when the album already has artwork; never writes
     * per-track `.cover.jpg` duplicates.
     */
    fun storeRemoteAlbumArt(
        artist: String,
        album: String,
        newUrl: String,
        provider: String?,
        newBytes: ByteArray? = null,
        track: LocalTrack? = null,
        overwriteExisting: Boolean = false,
    ) {
        val (name, title) = normalizeAlbumTarget(artist, album) ?: return
        if (newUrl.isBlank() || !isUsableAlbumArtUrl(newUrl)) return
        val existingUrl = albumArtUrl(name, title)
        if (!overwriteExisting && existingUrl != null && existingUrl != newUrl) {
            _pendingOverwrite.value = PendingAlbumArtOverwrite(
                artist = name,
                album = title,
                existingUrl = existingUrl,
                newUrl = newUrl,
                provider = provider,
                track = track,
            )
            pendingOverwriteCommit = {
                applyAlbumArtInternal(
                    artist = name,
                    album = title,
                    newUrl = newUrl,
                    newBytes = newBytes,
                    provider = provider,
                    track = track,
                )
            }
            return
        }
        scope.launch {
            applyAlbumArtInternal(
                artist = name,
                album = title,
                newUrl = newUrl,
                newBytes = newBytes,
                provider = provider,
                track = track,
            )
        }
    }

    /**
     * Automatic (background / non-user-initiated) album-art store:
     * only writes when the album currently has no stored cover, and NEVER
     * triggers the overwrite confirmation dialog.
     */
    fun storeRemoteAlbumArtIfMissing(
        artist: String,
        album: String,
        newUrl: String,
        provider: String?,
        newBytes: ByteArray? = null,
        track: LocalTrack? = null,
    ) {
        val (name, title) = normalizeAlbumTarget(artist, album) ?: return
        if (newUrl.isBlank() || !isUsableAlbumArtUrl(newUrl)) return
        if (albumArtUrl(name, title) != null) return
        scope.launch {
            applyAlbumArtInternal(
                artist = name,
                album = title,
                newUrl = newUrl,
                newBytes = newBytes,
                provider = provider,
                track = track,
                onlyIfMissing = true,
            )
        }
    }

    /** Resolve the pending Keep existing / Overwrite dialog. */
    fun resolveAlbumArtOverwrite(overwrite: Boolean) {
        val commit = pendingOverwriteCommit
        pendingOverwriteCommit = null
        _pendingOverwrite.value = null
        if (overwrite && commit != null) {
            scope.launch { commit() }
        } else if (!overwrite) {
            host.showMessage("Kept existing album art")
        }
    }

    private suspend fun applyAlbumArtInternal(
        artist: String,
        album: String,
        newUrl: String,
        newBytes: ByteArray?,
        provider: String?,
        track: LocalTrack?,
        onlyIfMissing: Boolean = false,
    ) {
        val result = withContext(Dispatchers.IO) {
            val existing = store.album(artist, album)
            if (onlyIfMissing && albumArtUrl(artist, album) != null) {
                return@withContext null
            }
            val bytes = newBytes?.takeIf { it.isNotEmpty() } ?: loadBrowseArtBytes(newUrl)
            if (onlyIfMissing && albumArtUrl(artist, album) != null) {
                return@withContext null
            }
            val canonicalUrl = bytes?.let { storeAlbumArtBytes(artist, album, it, browseArtDir) }
            val finalUrl = canonicalUrl ?: newUrl.takeIf { isUsableAlbumArtUrl(it) }
                ?: return@withContext null
            val albumTracks = libraryTracksForAlbum(artist, album)
            val trackKeys = buildList {
                addAll(albumTracks.map { "lib:${it.filePath}" })
                if (track != null) add("lib:${track.filePath}")
            }.distinct()
            store.putAlbum(
                artist = artist,
                album = album,
                entry = BrowseArtEntry(
                    url = finalUrl,
                    provider = provider ?: existing?.provider ?: "manual",
                    notFound = false,
                ),
                trackKeys = trackKeys,
            )
            // Prune duplicate files for this album (old browse_art copies + per-track .cover.jpg).
            val pathsToClean = buildList {
                addAll(albumTracks.map { it.filePath })
                if (track != null) add(track.filePath)
            }.map { p ->
                runCatching { com.slotify.app.data.resolveSymlinkTarget(p) }
                    .getOrDefault(p)
                    .ifBlank { p }
            }.distinct()
            pruneAlbumArtDuplicatesInDir(
                browseArtDir = browseArtDir,
                artist = artist,
                album = album,
                previousUrl = existing?.url,
                keepUrl = finalUrl,
                referencedUrls = allReferencedUrls(),
                trackPaths = pathsToClean,
            )
            albumTracks
        }
        if (result != null) {
            _revision.value++
            host.onAlbumArtUpdated(artist, album, result)
            if (!onlyIfMissing) {
                host.showMessage("Album art updated")
            }
        }
    }

    /** Song keys under this artist (library index) for artists.json. */
    private fun libraryTrackKeysForArtist(artist: String): List<String> {
        val name = artist.trim()
        if (name.isEmpty()) return emptyList()
        return host.libraryTracks()
            .filter { it.displayArtist.equals(name, ignoreCase = true) }
            .map { "lib:${it.filePath}" }
            .distinct()
    }

    /** Song keys for this artist+album (library index) for albums.json. */
    private fun libraryTrackKeysForAlbum(artist: String, album: String): List<String> {
        val a = artist.trim()
        val al = album.trim()
        if (a.isEmpty() || al.isEmpty()) return emptyList()
        return host.libraryTracks().filter { t ->
            t.displayArtist.equals(a, ignoreCase = true) &&
                (host.effectiveAlbumName(t) ?: t.album ?: "").equals(al, ignoreCase = true)
        }.map { "lib:${it.filePath}" }.distinct()
    }

    /**
     * Fetch artist photo + bio once (Last.fm → Wikipedia → Deezer — **no MusicBrainz**).
     * Negative results are cached; status line reports start / source / outcome.
     *
     * [cycleBio] — when a bio already exists, skip the source that produced it
     * (and any already tried this cycle) so **Find other bio** gets a different
     * provider. Full cycle spent → still avoid the current source on restart.
     * Photo-only passes pass [cycleBio]=false and leave the stored bio alone.
     *
     * **Never replaces a good photo with a blank/placeholder URL** (Last.fm
     * default avatars, empty `#text`). [force] retries network but still keeps
     * a previously stored usable image if the new fetch has none.
     */
    fun ensureArtistLookup(
        artist: String,
        force: Boolean = false,
        cycleBio: Boolean = false,
        /** Empty = normal; non-empty skips those bio sources (photo-only path). */
        skipBioSources: Set<String> = emptySet(),
    ) {
        val name = artist.trim()
        if (name.isEmpty() || name.equals("Unknown artist", ignoreCase = true)) return
        val cached = store.artist(name)
        val prevPhoto = cached?.url?.takeIf { it.isNotBlank() }
        val needPhoto = force || prevPhoto == null && cached?.notFound != true
        val needBio = cycleBio || cached == null ||
            (cached.bio.isNullOrBlank() && !cached.bioNotFound)
        if (!needPhoto && !needBio) {
            // Keep the last outcome line — do not wipe a success/failure report.
            return
        }
        val explicit = cycleBio || force
        // Soft auto-fetch: skip if already running. Explicit Find other bio /
        // Find photo: cancel the in-flight job and start fresh (was a silent no-op).
        if (artistLookupInFlight && !explicit) return
        if (explicit) {
            artistLookupJob?.cancel()
        }
        artistLookupInFlight = true
        val gen = ++artistLookupGen
        _lookupTarget.value = name

        val allBio = musicMeta.bioSourceOrder().toSet()
        val currentBioSource = cached?.bioSource?.takeIf { it in allBio }
        val triedBefore = cached?.bioTriedSources?.toSet().orEmpty().intersect(allBio)
        // First cycle pass: prefer a *different* provider than the one that
        // wrote the current bio (and any already tried this cycle).
        val skipBioFirstPass = when {
            // Photo-only: never touch the stored bio.
            !needBio || skipBioSources.isNotEmpty() -> (allBio + skipBioSources)
            cycleBio -> {
                val skip = triedBefore + setOfNotNull(currentBioSource)
                if (skip.size >= allBio.size) setOfNotNull(currentBioSource) else skip
            }
            else -> emptySet()
        }
        val cycleLabel = if (cycleBio && needBio) " · other bio source" else ""
        _lookupStatus.value =
            "Looking up “$name” · Wikidata · Last.fm · Wikipedia · Deezer$cycleLabel…"
        // UI buttons (force/cycle) jump the shared Wikipedia lane; auto stays Background.
        val priority = if (explicit) {
            com.slotify.app.metadata.MetadataPriority.User
        } else {
            com.slotify.app.metadata.MetadataPriority.Background
        }

        artistLookupJob = scope.launch {
            try {
                var lookup = musicMeta.fetchArtistLookup(
                    name,
                    forceRefresh = force,
                    skipBioSources = skipBioFirstPass,
                    priority = priority,
                    onProgress = { step ->
                        if (gen == artistLookupGen) {
                            _lookupStatus.value = "Looking up “$name” · $step…"
                        }
                    },
                )
                // Cycle with no alternate bio (e.g. only Wikipedia had text, we
                // skipped it, Last.fm empty) → re-run the **full** bio chain so
                // Wikipedia can return a music-scored page (Cake band, not dessert).
                if (cycleBio && needBio && lookup.bio.isNullOrBlank()) {
                    if (gen == artistLookupGen) {
                        _lookupStatus.value =
                            "Looking up “$name” · bio: retry all sources…"
                    }
                    val retry = musicMeta.fetchArtistLookup(
                        name,
                        forceRefresh = true,
                        skipBioSources = emptySet(),
                        skipPhotoSources = emptySet(), // photo already handled on pass 1 if any
                        priority = priority,
                        onProgress = { step ->
                            if (gen == artistLookupGen) {
                                _lookupStatus.value = "Looking up “$name” · $step…"
                            }
                        },
                    )
                    // Merge: prefer retry bio; keep pass-1 photo if retry has none.
                    lookup = retry.copy(
                        bio = retry.bio ?: lookup.bio,
                        bioSource = retry.bioSource ?: lookup.bioSource,
                        photoUrl = retry.photoUrl ?: lookup.photoUrl,
                        photoSource = retry.photoSource ?: lookup.photoSource,
                        bioSourcesTried = (lookup.bioSourcesTried + retry.bioSourcesTried).toSet(),
                        photoSourcesTried = (lookup.photoSourcesTried + retry.photoSourcesTried).toSet(),
                    )
                }
                if (gen != artistLookupGen) return@launch // superseded by a newer click
                val prev = cached ?: BrowseArtEntry()
                val newPhoto = lookup.photoUrl?.takeIf { it.isNotBlank() }
                // Keep prev photo unless the new one is a real usable image.
                val mergedUrl = newPhoto ?: prevPhoto
                val hasPhoto = mergedUrl != null
                val mergedTriedBio = (prev.bioTriedSources + lookup.bioSourcesTried)
                    .distinct()
                    .let { list ->
                        // Full pass done (hit or every source spent) → reset cycle.
                        if (list.toSet().containsAll(musicMeta.bioSourceOrder())) {
                            emptyList()
                        } else {
                            list
                        }
                    }
                // On a bio cycle, a non-null hit **replaces** the old text.
                // Miss keeps the previous bio only after the retry pass too.
                // After Reject (bioNotFound), never resurrect the old wrong bio
                // unless this pass actually fetched a new one.
                val rejected = prev.bioNotFound && prev.bio.isNullOrBlank()
                val nextBioText = when {
                    cycleBio && lookup.bio != null -> lookup.bio
                    rejected && lookup.bio != null -> lookup.bio
                    rejected -> null
                    else -> lookup.bio ?: prev.bio
                }
                val nextBioSource = when {
                    cycleBio && lookup.bio != null -> lookup.bioSource
                    rejected && lookup.bio != null -> lookup.bioSource
                    rejected -> null
                    else -> lookup.bioSource ?: prev.bioSource
                }
                val stored = store.putArtist(
                    name,
                    prev.copy(
                        url = mergedUrl,
                        provider = when {
                            newPhoto != null ->
                                lookup.photoSource
                                    ?: artworkProviderOf(newPhoto)
                                    ?: hostProvider(newPhoto)
                            else -> prev.provider.takeIf { hasPhoto } ?: prev.provider
                        },
                        notFound = !hasPhoto,
                        bio = nextBioText,
                        bioSource = nextBioSource,
                        bioNotFound = when {
                            lookup.bio != null || nextBioText != null -> false
                            rejected -> true // keep reject sticky until a real hit
                            // Transient HTTP must not become a permanent miss.
                            lookup.transientFailure -> prev.bioNotFound
                            else -> prev.bio.isNullOrBlank()
                        },
                        bioTriedSources = mergedTriedBio,
                    ).copy(fetchedAtEpochMs = 0L),
                    trackKeys = libraryTrackKeysForArtist(name),
                )
                _revision.value++
                val photoVia = stored.provider ?: "provider"
                val bioVia = stored.bioSource ?: "Wikipedia"
                val nextBio = musicMeta.bioSourceOrder()
                    .firstOrNull { it !in stored.bioTriedSources.toSet() }
                val outcome = when {
                    cycleBio && lookup.bio != null && prev.bio != lookup.bio ->
                        "Bio via $bioVia (replaced previous)"
                    cycleBio && lookup.bio != null ->
                        "Bio via $bioVia (same source — use ⋮ Reject bio, then Find other bio)"
                    hasPhoto && !stored.bio.isNullOrBlank() ->
                        "Photo via $photoVia · bio via $bioVia"
                    hasPhoto && stored.bioTriedSources.isNotEmpty() && nextBio != null ->
                        "Photo via $photoVia · no other bio — Find other bio tries $nextBio"
                    hasPhoto ->
                        "Photo via $photoVia · no bio (Last.fm key may need Pro · Wikipedia miss)"
                    !stored.bio.isNullOrBlank() ->
                        "Bio via $bioVia · no photo"
                    stored.bioTriedSources.isNotEmpty() && nextBio != null ->
                        "No bio yet — Find other bio tries $nextBio next · photo sources left: " +
                            musicMeta.photoSourceOrder()
                                .filterNot { it in lookup.photoSourcesTried }
                                .joinToString(" · ")
                                .ifEmpty { "none" }
                    else ->
                        "No artist info — Last.fm key may need Pro · Wikipedia/Wikidata/Deezer had nothing"
                }
                if (gen == artistLookupGen) {
                    _lookupStatus.value = outcome
                    emit(outcome)
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                if (gen == artistLookupGen) {
                    _lookupStatus.value = null
                }
                throw e
            } catch (e: Exception) {
                if (gen == artistLookupGen) {
                    _lookupStatus.value = "Artist lookup failed — try again"
                    emit("Artist lookup failed — try again")
                }
            } finally {
                if (gen == artistLookupGen) {
                    artistLookupInFlight = false
                    _lookupTarget.value = null
                }
            }
        }
    }

    /**
     * List-row auto-fetch: **photo only** (soft cache, no force).
     * Must NOT run the bio chain — Last.fm-first bio can burn 5s×retry per
     * row on mobile before Wikipedia; that made Android look “slow/unreliable”
     * vs desktop. Explicit Find bio still uses [ensureArtistLookup] full path.
     */
    fun ensureArtistPhoto(artist: String) = ensureArtistLookup(
        artist,
        force = false,
        skipBioSources = musicMeta.bioSourceOrder().toSet(),
    )

    /**
     * Dismiss a **wrong** bio (false match — wrong person/object) without
     * touching the photo. Sets [BrowseArtEntry.bioNotFound] so the next
     * auto-fetch does **not** immediately reload the same bad page; only an
     * explicit **Find other bio** (`cycleBio`) searches again.
     * Lives in the full-bio dialog (tap bio → Reject bio).
     */
    fun rejectArtistBio(artist: String) {
        val name = artist.trim()
        if (name.isEmpty()) return
        val cached = store.artist(name) ?: return
        if (cached.bio.isNullOrBlank()) return
        store.putArtist(
            name,
            cached.copy(
                bio = null,
                bioSource = null,
                // Block soft auto-repull of the same wrong page.
                bioNotFound = true,
                bioTriedSources = emptyList(),
                fetchedAtEpochMs = 0L,
            ),
            trackKeys = cached.trackKeys.ifEmpty { libraryTrackKeysForArtist(name) },
        )
        _revision.value++
        _lookupStatus.value =
            "Bio rejected — auto-fetch will skip it · Find other bio for another match"
        host.showMessage("Bio rejected — use Find other bio")
    }

    /**
     * Pin a user-chosen image as the Library artist photo (bio area).
     * Survives later lookups — provider force-refresh keeps a usable stored photo.
     */
    fun setArtistPhoto(artist: String, url: String) {
        if (artist.isBlank() || url.isBlank()) return
        if (!isUsableArtistPhotoUrl(url)) {
            host.showMessage("That image can’t be used as an artist photo")
            return
        }
        val name = artist.trim()
        val prev = store.artist(name) ?: BrowseArtEntry()
        store.putArtist(
            name,
            prev.copy(url = url, provider = "manual", notFound = false),
            trackKeys = libraryTrackKeysForArtist(name),
        )
        _revision.value++
        _lookupStatus.value = "Photo set from library art"
        host.showMessage("Artist photo updated")
    }

    /**
     * Images under this artist that can fill the bio photo: album browse
     * covers, track metadata art, and sidecar/embedded/cover bytes (via
     * [collectAlbumArtCandidates] on a sample of tracks).
     */
    suspend fun collectArtistArtCandidates(artist: String): List<String> {
        val name = artist.trim()
        if (name.isEmpty()) return emptyList()
        val out = LinkedHashSet<String>()
        val tracks = host.libraryTracks().filter {
            it.displayArtist.equals(name, ignoreCase = true)
        }
        for (t in tracks) {
            val album = host.effectiveAlbumName(t) ?: t.album
            if (!album.isNullOrBlank() && !album.equals("Unknown album", ignoreCase = true)) {
                albumArtUrl(name, album)?.let { out.add(it) }
            }
            metadataStore.get(canonicalTrackKey(t.filePath))?.artworkUrl
                ?.takeIf { it.isNotBlank() }
                ?.let { out.add(it) }
        }
        // Local bytes (embedded / sidecar / .cover.jpg) for a bounded sample.
        for (t in tracks.take(12)) {
            collectAlbumArtCandidates(t).forEach { out.add(it) }
        }
        return out.filter { isUsableAlbumArtUrl(it) || isUsableArtistPhotoUrl(it) }
    }

    /**
     * Single canonical album cover for a browse row:
     * - Never overwrites an existing usable album cover (including manual pins);
     * - Deduplicates concurrent lookups for the same `(artist, album)`;
     * - Prefers local embedded/`.cover.jpg` art from [sampleTracks] (promoted once);
     * - Next reuses any existing `TrackMetadata.artworkUrl` already stored on the album's tracks;
     * - Falls back to one provider fetch (re-checking before write so a manual pin wins).
     */
    fun ensureAlbumArt(artist: String, album: String, sampleTracks: List<LocalTrack>) {
        val (name, title) = normalizeAlbumTarget(artist, album) ?: return
        val cached = store.album(name, title)
        if (albumArtUrl(name, title) != null) return
        if (cached?.notFound == true) return
        val flightKey = BrowseArtStore.albumKey(name, title)
        if (!inFlightAlbumArt.add(flightKey)) return
        scope.launch {
            try {
                // Re-check inside coroutine so concurrent calls never clobber a newer/manual entry.
                val fresh = store.album(name, title)
                if (albumArtUrl(name, title) != null) return@launch
                if (fresh?.notFound == true) return@launch

                val candidates = sampleTracks.ifEmpty { libraryTracksForAlbum(name, title) }

                // 1) Local embedded / .cover.jpg art on any track of this album → single canonical file.
                val localBytes = withContext(Dispatchers.IO) {
                    candidates.firstNotNullOfOrNull { t ->
                        val path = runCatching {
                            com.slotify.app.data.resolveSymlinkTarget(t.filePath)
                        }.getOrDefault(t.filePath).ifBlank { t.filePath }
                        runCatching {
                            com.slotify.app.metadata.resolveSongArtwork(path) { p ->
                                coverArtReader.readArt(p)
                            }
                        }.getOrNull()?.takeIf { it.isNotEmpty() }
                    }
                }
                if (localBytes != null) {
                    if (albumArtUrl(name, title) != null) return@launch
                    val localUrl = withContext(Dispatchers.IO) {
                        storeAlbumArtBytes(name, title, localBytes, browseArtDir)
                    }
                    if (albumArtUrl(name, title) != null) return@launch
                    if (localUrl != null) {
                        store.putAlbum(
                            artist = name,
                            album = title,
                            entry = BrowseArtEntry(url = localUrl, provider = "local", notFound = false),
                            trackKeys = libraryTrackKeysForAlbum(name, title),
                        )
                        _revision.value++
                        return@launch
                    }
                }

                // 2) Already-known TrackMetadata.artworkUrl on a track of this album → cache without searching.
                val existingMetaArt = withContext(Dispatchers.IO) {
                    candidates.firstNotNullOfOrNull { t ->
                        val m = metadataStore.get(canonicalTrackKey(t.filePath)) ?: return@firstNotNullOfOrNull null
                        if (m.artworkRejected) return@firstNotNullOfOrNull null
                        val u = m.artworkUrl?.takeIf(::isUsableAlbumArtUrl) ?: return@firstNotNullOfOrNull null
                        u to m.artworkProvider
                    }
                }
                if (existingMetaArt != null) {
                    if (albumArtUrl(name, title) != null) return@launch
                    val (metaUrl, metaProvider) = existingMetaArt
                    val downloaded = loadBrowseArtBytes(metaUrl)
                    if (albumArtUrl(name, title) != null) return@launch
                    val canonicalUrl = downloaded?.let { bytes ->
                        withContext(Dispatchers.IO) { storeAlbumArtBytes(name, title, bytes, browseArtDir) }
                    } ?: metaUrl
                    if (albumArtUrl(name, title) != null) return@launch
                    store.putAlbum(
                        artist = name,
                        album = title,
                        entry = BrowseArtEntry(
                            url = canonicalUrl,
                            provider = metaProvider ?: artworkProviderOf(metaUrl) ?: hostProvider(metaUrl),
                            notFound = false,
                        ),
                        trackKeys = libraryTrackKeysForAlbum(name, title),
                    )
                    _revision.value++
                    return@launch
                }

                // 3) No local or stored art yet → one provider lookup.
                val url = musicMeta.fetchAlbumArt(title, name)
                if (albumArtUrl(name, title) != null) return@launch
                if (url == null) {
                    store.putAlbum(
                        artist = name,
                        album = title,
                        entry = BrowseArtEntry(url = null, provider = null, notFound = true),
                        trackKeys = libraryTrackKeysForAlbum(name, title),
                    )
                    _revision.value++
                    return@launch
                }
                val downloaded = loadBrowseArtBytes(url)
                if (albumArtUrl(name, title) != null) return@launch
                val canonicalUrl = downloaded?.let { bytes ->
                    withContext(Dispatchers.IO) { storeAlbumArtBytes(name, title, bytes, browseArtDir) }
                } ?: url
                if (albumArtUrl(name, title) != null) return@launch
                store.putAlbum(
                    artist = name,
                    album = title,
                    entry = BrowseArtEntry(
                        url = canonicalUrl,
                        provider = artworkProviderOf(url) ?: hostProvider(url),
                        notFound = false,
                    ),
                    trackKeys = libraryTrackKeysForAlbum(name, title),
                )
                _revision.value++
            } finally {
                inFlightAlbumArt.remove(flightKey)
            }
        }
    }


    private fun hostProvider(url: String): String? {
        val host = url.substringAfter("://", "").substringBefore('/').lowercase()
        return when {
            "last.fm" in host || "lastfm" in host -> "lastfm"
            "wikipedia.org" in host -> "wikipedia"
            "wikimedia.org" in host -> "wikimedia"
            "wikidata.org" in host -> "wikidata"
            "deezer" in host -> "deezer"
            else -> null
        }
    }
}
