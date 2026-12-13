package com.slotify.app.data

import com.slotify.app.model.AppPlaylist
import com.slotify.app.model.LocalTrack
import com.slotify.app.model.PlaylistSource
import com.slotify.app.model.RemoteArtist
import com.slotify.app.model.RemotePlaylist
import com.slotify.app.model.RemoteTrack
import com.slotify.app.model.ResolvedPlaylistTrack
import com.slotify.app.platform.nowEpochMs
import kotlinx.serialization.Serializable

@Serializable
data class AppSettings(
    val libraryRoots: List<String> = emptyList(),
    val spotifyClientId: String = "",
    val matchThreshold: Double = 0.75,
    /**
     * Minimum ranked YouTube score the batch fetch will download (0.0–1.0).
     * Settings UI shows this as a percent; default 85%.
     */
    val youtubeBatchMinScore: Double = 0.85,
    /** App output volume, 0.0–1.0. Persists across launches. */
    val volume: Float = 1.0f,
    /** Legal notice acknowledged — suppresses the first-run dialog. */
    val disclaimerAccepted: Boolean = false,
    /** Playlist that most recently received an added song (Add dialog shows it first). */
    val lastAddedPlaylistId: String? = null,
    /** Loudness balance toward playlist mean (Android API 28+ only). */
    val loudnessBalance: Boolean = false,
    /** Cap for Recommended boost, dB. */
    val loudnessMaxBoostDb: Float = 12f,
    /** Default limiter threshold, dBFS (−24..0). Per-track Custom overrides it. */
    val loudnessDefaultThresholdDb: Float = 0f,
    /** Show 0–99 loudness chips on playlist rows once a track is analysed. */
    val showLoudnessChips: Boolean = true,
    /** Absolute folder for Export playlists (playlists.json + manual_links.json).
     * Blank = default ([portableJsonExportDir] — first Music library root).
     */
    val playlistExportDir: String = "",
    /**
     * Optional Discogs personal token (discogs.com/settings/developers).
     * Unlocks Discogs discography as the album-name fallback when track
     * metadata has no acceptable title. Blank = Discogs skipped.
     */
    val discogsToken: String = "",
    /**
     * Last.fm API key (https://www.last.fm/api). Primary source for artist
     * bio/photo, album metadata/description, and track album names.
     * Blank = Last.fm skipped. Read-only methods only need the key.
     */
    val lastfmApiKey: String = "eab315dd742b6b6d5cc2154c154c90a7",
    /**
     * Thai Music Timeline API key (thaimusictimeline.com/developers — email
     * for key; sandbox `tmt_test_…` or live `tmt_…`). Blank = source skipped.
     * Stored only in local app settings — never commit a real key.
     */
    val thaimusApiKey: String = "",
    /**
     * Metadata source enable / priority / status (S8 D2). Merged with the
     * catalog on read via [com.slotify.app.metadata.mergeMetadataSourceStates].
     * API keys stay in their own fields above.
     */
    val metadataSources: List<com.slotify.app.metadata.MetadataSourceState> = emptyList(),
    /**
     * Absolute folder where Slotify stores finished YouTube/other app downloads.
     * Blank = default managed folder (`defaultSlotifyMusicDir()`, e.g. `~/Music/Slotify`).
     * Separate from [libraryRoots] (what gets scanned), so the user can point
     * downloads at any path without changing scan roots.
     */
    val downloadFolder: String = "",
    /**
     * Local YYYYMMDD of the last Radio-mode played-set clear (0 = never).
     * Radio clears the whole library’s played marks only on the first start
     * of each day; later restarts the same day keep the current set.
     */
    val radioPlayedResetDayKey: Long = 0L,
    /**
     * Desktop: expose Slotify on the session bus as MPRIS
     * (`org.mpris.MediaPlayer2.Slotify`) so Noctalia / playerctl / media keys
     * can show title and control play/pause/next. Android ignores this.
     */
    val mprisEnabled: Boolean = false,
    /**
     * One-shot JSON/shard → SQL conversion (redesign upgrade path).
     * [jsonToSqlConverted] = done. [jsonToSqlDeclined] is legacy (old “Not now”);
     * the startup gate no longer honors it — Convert or Quit until converted.
     */
    val jsonToSqlConverted: Boolean = false,
    val jsonToSqlDeclined: Boolean = false,
    /**
     * Desktop window geometry (physical px, AWT space) last seen on close.
     * `windowWidth`/`windowHeight` ≤ 0 means never saved → soft-open 1100×740.
     * Android ignores these (rule 43: still plain `settings.json`).
     */
    val windowX: Int = 0,
    val windowY: Int = 0,
    val windowWidth: Int = 0,
    val windowHeight: Int = 0,
)

/** Resume point for one playlist (survives app restart). */
@Serializable
data class PlaylistProgress(
    /** Play order as track keys (Matcher.trackKey) — shuffle-safe. */
    val orderKeys: List<String> = emptyList(),
    val orderIndex: Int = -1,
    val positionMs: Long = 0L,
)

/** Global playback session state persisted to [AppRepository.PLAYBACK_FILE]. */
@Serializable
data class PlaybackStore(
    val activePlaylistId: String? = null,
    val shuffle: Boolean = false,
    /** [com.slotify.app.playback.PlaybackMode].name — "" on legacy files. */
    val mode: String = "",
    val byPlaylist: Map<String, PlaylistProgress> = emptyMap(),
)

/** JSON file accepted by "import from file": loose schema, common in exports. */
@Serializable
data class PlaylistJsonFile(
    val name: String = "Imported playlist",
    val description: String? = null,
    val tracks: List<TrackJson> = emptyList(),
)

@Serializable
data class TrackJson(
    val name: String = "",
    val title: String? = null,
    val artists: List<String> = emptyList(),
    val artist: String? = null,
    val album: String? = null,
    val durationMs: Long? = null,
    val isrc: String? = null,
)

/**
 * JSON persistence over [AppFiles]: settings, imported playlists, library index.
 * All methods are synchronous — call them off the main thread.
 */
class AppRepository {

    private val json = AppJson

    // ── Settings ──

    fun loadSettings(): AppSettings = runCatching {
        AppFiles.readTextOrNull(SETTINGS_FILE)?.let { json.decodeFromString<AppSettings>(it) }
    }.getOrNull() ?: AppSettings()

    fun saveSettings(settings: AppSettings) {
        AppFiles.writeText(SETTINGS_FILE, json.encodeToString(settings))
    }

    // ── Playlists ──

    fun loadPlaylists(): List<AppPlaylist> = runCatching {
        val payload = com.slotify.app.db.SlotifyDb.sharedDb()
            .getAppDocument(PLAYLISTS_DOC)
            ?: return emptyList()
        json.decodeFromString<List<AppPlaylist>>(payload)
    }.getOrDefault(emptyList())

    fun savePlaylists(playlists: List<AppPlaylist>) {
        val encoded = json.encodeToString(playlists)
        runCatching {
            com.slotify.app.db.SlotifyDb.sharedDb().saveAppDocument(PLAYLISTS_DOC, encoded)
        }
        // JSON-PATH SUPERSEDED by rusqlite app_documents('playlists') — remove after stable cutover (T18)
        // AppFiles.writeText(PLAYLISTS_FILE, encoded)
        // Portable Music-root mirror stays (phone-copy backup feature, not operational store).
        runCatching { writePlaylistsToMusicDir(playlists, encoded) }
    }

    /**
     * Read `playlists.json` from Music library roots only (e.g. `/sdcard/Music`).
     * Null when missing/unreadable — never falls back to Slotify/.
     * **Import/export only** — not the operational store.
     */
    fun loadPlaylistsFromMusicDir(): List<AppPlaylist>? =
        loadPortableJson<List<AppPlaylist>>(PLAYLISTS_FILE)

    /** Write playlists to [exportDir] (portable Music root by default). */
    fun savePlaylistsToMusicDir(
        playlists: List<AppPlaylist>,
        exportDir: String = portableJsonExportDir(),
    ) {
        writePortableJson(PLAYLISTS_FILE, json.encodeToString(playlists), exportDir)
    }

    private fun writePlaylistsToMusicDir(playlists: List<AppPlaylist>, encoded: String) {
        writePortableJson(PLAYLISTS_FILE, encoded)
    }

    // ── Library index cache ──

    /** True when the SQL library has rows (or was explicitly saved empty). */
    fun hasLibraryIndex(): Boolean = runCatching {
        val db = com.slotify.app.db.SlotifyDb.sharedDb()
        db.countLocalTracks() > 0 || db.getAppDocument(LIBRARY_INIT_DOC) != null
    }.getOrDefault(false)

    fun loadLibrary(): List<LocalTrack> = runCatching {
        com.slotify.app.db.SlotifyDb.sharedDb().loadLibrary()
    }.getOrDefault(emptyList())

    fun saveLibrary(library: List<LocalTrack>) {
        runCatching {
            val db = com.slotify.app.db.SlotifyDb.sharedDb()
            db.saveLibrary(library)
            // Marks “index exists” even for an empty library (first-run scan gate).
            db.saveAppDocument(LIBRARY_INIT_DOC, "1")
        }
        // JSON-PATH SUPERSEDED by rusqlite local_tracks — remove after stable cutover (T18)
        // AppFiles.writeText(LIBRARY_FILE, json.encodeToString(library))
    }

    // ── Corrupt-file quarantine ──

    fun loadQuarantine(): List<QuarantinedFile> = runCatching {
        com.slotify.app.db.OperationalSql.readQuarantine()?.let {
            json.decodeFromString<List<QuarantinedFile>>(it)
        } ?: emptyList()
    }.getOrDefault(emptyList())

    fun saveQuarantine(entries: List<QuarantinedFile>) {
        com.slotify.app.db.OperationalSql.writeQuarantine(json.encodeToString(entries))
    }

    // ── Manual track → file links ──

    fun loadManualLinks(): ManualLinks = runCatching {
        val wire = com.slotify.app.db.SlotifyDb.sharedDb().listManualLinksJson()
        manualLinksFromWire(wire)
    }.getOrNull() ?: ManualLinks()

    fun saveManualLinks(links: ManualLinks) {
        runCatching {
            com.slotify.app.db.SlotifyDb.sharedDb()
                .replaceManualLinksJson(manualLinksToWire(links))
        }
        // JSON-PATH SUPERSEDED by rusqlite manual_links — remove after stable cutover (T18)
        // AppFiles.writeText(MANUAL_LINKS_FILE, json.encodeToString(links))
        // Portable Music-root mirror stays (phone-copy backup feature, not operational store).
        runCatching { writePortableJson(MANUAL_LINKS_FILE, json.encodeToString(links)) }
    }

    /** Pins from Music root / Slotify, paths remapped for this device. */
    fun loadManualLinksFromMusicDir(): ManualLinks? =
        loadPortableJson<ManualLinks>(MANUAL_LINKS_FILE)?.remapMusicPaths()

    fun saveManualLinksToMusicDir(
        links: ManualLinks,
        exportDir: String = portableJsonExportDir(),
    ) {
        writePortableJson(MANUAL_LINKS_FILE, json.encodeToString(links), exportDir)
    }

    /**
     * First existing file named [fileName] under Music library roots only
     * ([portableJsonSearchDirs]). Null when not found.
     */
    private inline fun <reified T> loadPortableJson(fileName: String): T? {
        for (dir in portableJsonSearchDirs()) {
            val f = java.io.File(dir, fileName)
            if (!f.isFile) continue
            val text = runCatching { f.readText() }.getOrNull() ?: continue
            val parsed = runCatching { json.decodeFromString<T>(text) }.getOrNull()
            if (parsed != null) return parsed
        }
        return null
    }

    /** Write JSON to [exportDir] (default portable Music root / Slotify fallback). */
    private fun writePortableJson(
        fileName: String,
        encoded: String,
        exportDir: String = portableJsonExportDir(),
    ) {
        val root = java.io.File(exportDir.ifBlank { portableJsonExportDir() })
        writeTextAtomic(java.io.File(root, fileName), encoded)
    }

    // ── Playback resume / shuffle ──

    fun loadPlayback(): PlaybackStore = runCatching {
        com.slotify.app.db.OperationalSql.readPlayback()?.let {
            json.decodeFromString<PlaybackStore>(it)
        }
    }.getOrNull() ?: PlaybackStore()

    fun savePlayback(store: PlaybackStore) {
        com.slotify.app.db.OperationalSql.writePlayback(json.encodeToString(store))
    }

    // ── Metaplaylists (MetaPlay) ──

    fun loadMetaplaylists(): List<Metaplaylist> = runCatching {
        com.slotify.app.db.OperationalSql.readDocument("metaplaylists")?.let {
            json.decodeFromString<List<Metaplaylist>>(it)
        } ?: emptyList()
    }.getOrDefault(emptyList())

    fun saveMetaplaylists(items: List<Metaplaylist>) {
        com.slotify.app.db.OperationalSql.writeDocument("metaplaylists", json.encodeToString(items))
    }

    // ── Playlist JSON import ──

    /**
     * Parse playlist JSON from either export format:
     * 1. **Full export** — `List<AppPlaylist>` (playlists.json with remote + tracks)
     * 2. **Loose single** — `{ "name": …, "tracks": [ … ] }` (see Settings)
     *
     * Returns all playlists found (7 for a full export, 1 for loose).
     */
    fun parsePlaylistJsonFile(content: String): List<AppPlaylist> {
        val trimmed = content.trim()
        // Full export: JSON array of AppPlaylist objects.
        if (trimmed.startsWith("[")) {
            val list = json.decodeFromString<List<AppPlaylist>>(trimmed)
            if (list.isNotEmpty()) return list
            throw IllegalStateException("playlists.json array is empty")
        }
        // Single loose playlist object.
        val one = parsePlaylistJson(content)
        return listOf(one)
    }

    /** Parse a pasted-file playlist JSON into an [AppPlaylist] (unmatched). */
    fun parsePlaylistJson(content: String, source: PlaylistSource = PlaylistSource.JSON): AppPlaylist {
        val parsed = json.decodeFromString<PlaylistJsonFile>(content)
        val tracks = parsed.tracks.mapNotNull { t ->
            val name = t.name.ifBlank { t.title } ?: return@mapNotNull null
            if (name.isBlank()) return@mapNotNull null
            val artists = when {
                t.artists.isNotEmpty() -> t.artists.map { RemoteArtist(name = it) }
                !t.artist.isNullOrBlank() -> listOf(RemoteArtist(name = t.artist))
                else -> emptyList()
            }
            RemoteTrack(
                name = name,
                artists = artists,
                albumName = t.album,
                durationMs = t.durationMs,
                isrc = t.isrc,
            )
        }
        val remote = RemotePlaylist(
            id = "json-${slug(parsed.name)}-${tracks.size}",
            name = parsed.name,
            description = parsed.description,
            trackCount = tracks.size,
            tracks = tracks,
        )
        return AppPlaylist(
            remote = remote,
            resolvedTracks = tracks.map { ResolvedPlaylistTrack(it, null) },
            importedAtEpochMs = nowEpochMs(),
            source = source,
        )
    }

    private fun slug(s: String): String =
        s.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').take(40).ifBlank { "playlist" }

    // ── T10 wire helpers: ManualLinks ↔ flat pin rows for rusqlite ──

    @Serializable
    private data class PinWire(
        val playlistId: String,
        val trackKey: String,
        val filePath: String,
    )

    private fun manualLinksToWire(links: ManualLinks): String {
        val rows = links.byPlaylist.flatMap { (plId, pins) ->
            pins.map { (key, path) -> PinWire(plId, key, path) }
        }
        return json.encodeToString(rows)
    }

    private fun manualLinksFromWire(wire: String): ManualLinks {
        val rows = json.decodeFromString<List<PinWire>>(wire)
        var links = ManualLinks()
        for (r in rows) links = links.put(r.playlistId, r.trackKey, r.filePath)
        return links
    }

    companion object {
        const val SETTINGS_FILE = "settings.json"
        const val PLAYLISTS_FILE = "playlists.json"
        const val LIBRARY_FILE = "library.json"
        const val QUARANTINE_FILE = "quarantine.json"
        const val MANUAL_LINKS_FILE = "manual_links.json"
        const val PLAYBACK_FILE = "playback.json"
        const val META_PLAY_FILE = "metaplaylists.json"
        /** Album notes/credits — own store, not track metadata shards. */
        const val ALBUM_META_FILE = "album_meta.json"
        /** app_documents keys (rusqlite operational aggregates). */
        const val PLAYLISTS_DOC = "playlists"
        const val LIBRARY_INIT_DOC = "library_initialized"
    }
}
