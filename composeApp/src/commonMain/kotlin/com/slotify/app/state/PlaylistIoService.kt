package com.slotify.app.state

import com.slotify.app.data.AppRepository
import com.slotify.app.data.AppSettings
import com.slotify.app.data.ManualLinks
import com.slotify.app.data.PlaylistBackup
import com.slotify.app.data.PlaylistTrackExtra
import com.slotify.app.data.TrackTags
import com.slotify.app.data.applyPlaylistTrackExtraArtwork
import com.slotify.app.data.applyPlaylistTrackExtraIdentity
import com.slotify.app.data.extractBackupFiles
import com.slotify.app.data.openExternalInputStream
import com.slotify.app.data.readPlaylistBackup
import com.slotify.app.data.sanitizeBackupName
import com.slotify.app.data.writePlaylistBackupZip
import com.slotify.app.data.portableJsonSearchDirs
import com.slotify.app.data.readExternalTextOrNull
import com.slotify.app.metadata.MetadataStore
import com.slotify.app.metadata.TrackMetadataWriter
import com.slotify.app.metadata.canonicalTrackKey
import com.slotify.app.metadata.readDirectorySidecar
import com.slotify.app.metadata.readArtworkCache
import com.slotify.app.match.Matcher
import com.slotify.app.model.AppPlaylist
import com.slotify.app.model.LocalTrack
import com.slotify.app.data.FingerprintsStore
import com.slotify.app.loudness.LoudnessStore
import com.slotify.app.platform.nowEpochMs
import com.slotify.app.platform.pickPlaylistJsonFile
import com.slotify.app.platform.pickPlaylistZipFile
import com.slotify.app.platform.pickDirectory
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Playlist JSON/zip import-export (T14). Spotify public-search façades stay
 * on AppCoordinator; adopt/match/navigation effects arrive through [Host].
 */
class PlaylistIoService(
    private val scope: CoroutineScope,
    private val host: Host,
) {

    class Host(
        val playlists: () -> List<AppPlaylist>,
        val updatePlaylists: (List<AppPlaylist>) -> Unit,
        val settings: () -> AppSettings,
        val updateSettings: (transform: (AppSettings) -> AppSettings) -> Unit,
        val manualLinks: () -> ManualLinks,
        val updateManualLinks: (ManualLinks) -> Unit,
        val repository: AppRepository,
        val emit: (String) -> Unit,
        val matchPlaylist: suspend (id: String) -> Unit,
        val openPlaylist: (id: String) -> Unit,
        val withRowFingerprints: (rows: List<com.slotify.app.model.ResolvedPlaylistTrack>) -> List<com.slotify.app.model.ResolvedPlaylistTrack>,
        val metaWriter: TrackMetadataWriter,
        val metadataStore: MetadataStore,
        val fingerprintsStore: FingerprintsStore,
        val loudnessStore: LoudnessStore,
        val readTrack: suspend (path: String) -> LocalTrack?,
        val readExternalText: (path: String) -> String?,
        val openExternalStream: (path: String) -> java.io.InputStream?,
        val portableSearchDirs: () -> List<String>,
        val pickPlaylistJsonFile: () -> String?,
        val pickPlaylistZipFile: () -> String?,
        val pickDirectory: (initial: String?) -> String?,
        val loadPortableManualLinks: () -> ManualLinks?,
        val savePortableManualLinks: (ManualLinks) -> Unit,
        val savePlaylistsPortable: (List<AppPlaylist>) -> Unit,
        val chooseExportDir: () -> String,
        val getScanStatus: () -> String?,
        val setScanStatus: (String?) -> Unit,
        val getImportStatus: () -> String?,
        val setImportStatus: (String?) -> Unit,
        val rematchAll: suspend () -> Unit,
    )

    private inner class Box<T>(private val get: () -> T, private val set: (T) -> Unit) {
        var value: T
            get() = get()
            set(v) { set(v) }
    }

    private val _playlists = Box({ host.playlists() }, { host.updatePlaylists(it) })
    private val _settings = Box({ host.settings() }, { _ -> /* updates via host.updateSettings */ })
    private val _manualLinks = Box({ host.manualLinks() }, { host.updateManualLinks(it) })
    private val _zipImportStatus = MutableStateFlow<String?>(null)
    val zipImportStatus: StateFlow<String?> = _zipImportStatus.asStateFlow()
    private val _zipExportStatus = MutableStateFlow<String?>(null)
    val zipExportStatus: StateFlow<String?> = _zipExportStatus.asStateFlow()

    private val repository get() = host.repository
    private val emit: (String) -> Unit get() = host.emit
    private val fingerprintsStore get() = host.fingerprintsStore
    private val loudnessStore get() = host.loudnessStore
    private val metadataStore get() = host.metadataStore
    private val _scanStatus = Box({ host.getScanStatus() }, { host.setScanStatus(it) })
    private val _importStatus = Box({ host.getImportStatus() }, { host.setImportStatus(it) })
    private suspend fun rematchAll() = host.rematchAll()

    /**
     * Merge pins for [playlistId] from `Music/Slotify/manual_links.json`
     * (paths remapped for this device) into app pin storage.
     */
    suspend fun mergePortablePinsForPlaylist(playlistId: String) {
        val portable = withContext(Dispatchers.IO) {
            runCatching { host.repository.loadManualLinksFromMusicDir() }.getOrNull()
        } ?: return
        val pins = portable.linksFor(playlistId)
        if (pins.isEmpty()) return
        var next = _manualLinks.value
        for ((key, path) in pins) {
            next = next.put(playlistId, key, path)
        }
        _manualLinks.value = next
        withContext(Dispatchers.IO) { host.repository.saveManualLinks(next) }
    }

    /**
     * Import playlist JSON from a file path or SAF `content://` URI.
     * Accepts full `List<AppPlaylist>` export and loose single-playlist JSON.
     */
    fun importFromJsonFile(path: String) {
        scope.launch {
            val content = withContext(Dispatchers.IO) {
                host.readExternalText(path)
            }
            if (content == null) {
                emit(
                    "Cannot read: $path — on Android, non-media files under " +
                        "/sdcard need the Pick file button (system picker), not a raw path.",
                )
                return@launch
            }
            runCatching { host.repository.parsePlaylistJsonFile(content) }
                .onSuccess { incoming ->
                    if (incoming.isEmpty()) {
                        emit("No playlists found in file")
                        return@onSuccess
                    }
                    _playlists.value = mergePlaylists(_playlists.value, incoming)
                    withContext(Dispatchers.IO) { host.repository.savePlaylists(_playlists.value) }
                    incoming.forEach { host.matchPlaylist(it.id) }
                    emit(
                        if (incoming.size == 1) {
                            "Imported \"${incoming[0].name}\" " +
                                "(${incoming[0].remote.tracks.size} tracks)"
                        } else {
                            "Imported ${incoming.size} playlists from file"
                        },
                    )
                    if (incoming.size == 1) host.openPlaylist(incoming[0].id)
                }
                .onFailure { e ->
                    emit("Not a valid playlist JSON: ${e.message}")
                }
        }
    }

    /**
     * System file picker → import. Works on Android (SAF content URI) and
     * desktop (absolute path). Preferred over typing a /sdcard path.
     */
    fun pickAndImportPlaylistJson() {
        scope.launch {
            val picked = withContext(Dispatchers.IO) {
                runCatching { host.pickPlaylistJsonFile() }.getOrNull()
            }
            if (picked.isNullOrBlank()) {
                emit("No file selected")
                return@launch
            }
            importFromJsonFile(picked)
        }
    }

    /**
     * Import a playlist JSON by filename (or absolute path / content URI).
     * Relative names resolve under the Music root first (e.g. `/sdcard/Music`).
     */
    fun importPlaylistJsonByName(fileName: String) {
        val name = fileName.trim()
        if (name.isEmpty()) {
            emit("Enter a JSON filename, full path, or use Pick file")
            return
        }
        if (name.startsWith("content://")) {
            importFromJsonFile(name)
            return
        }
        val candidates = buildList {
            if (name.startsWith("/") || name.contains(":\\")) {
                add(name)
                // Common Android alias if user typed /storage/emulated/0/…
                if (name.startsWith("/storage/emulated/0/")) {
                    add("/sdcard/" + name.removePrefix("/storage/emulated/0/"))
                }
                if (name.startsWith("/sdcard/")) {
                    add("/storage/emulated/0/" + name.removePrefix("/sdcard/"))
                }
            } else {
                host.portableSearchDirs().forEach { dir ->
                    add(dir.trimEnd('/') + "/" + name)
                }
                val home = System.getProperty("user.home") ?: ""
                if (home.isNotBlank()) add(home.trimEnd('/') + "/" + name)
            }
        }
        val diagnostics = candidates.joinToString("\n") { p ->
            val f = java.io.File(p)
            val exists = runCatching { f.exists() }.getOrDefault(false)
            val isFile = runCatching { f.isFile }.getOrDefault(false)
            val canRead = runCatching { f.canRead() }.getOrDefault(false)
            "$p (exists=$exists file=$isFile read=$canRead)"
        }
        val resolved = candidates.firstOrNull { p ->
            runCatching { java.io.File(p).isFile && java.io.File(p).canRead() }.getOrDefault(false)
        }
        if (resolved == null) {
            emit(
                "Cannot open file. Android scoped storage often blocks raw /sdcard paths " +
                    "for .json — use Pick file instead.\n$diagnostics",
            )
            return
        }
        importFromJsonFile(resolved)
    }

    /**
     * Re-read portable `playlists.json` (Music root first, then Slotify) and
     * merge into the app — used after copying files to a phone.
     */
    /**
     * Import a single-playlist backup zip (T18.6): parse playlist.json,
     * restore track extras (metadata / fingerprints / loudness / sidecar art),
     * copy the zip's audio entries into the music root, then rematch — rows
     * rebind to the copied files by content fingerprint and extras re-apply
     * to the rebound paths.
     */
    fun importPlaylistZip(path: String) {
        scope.launch {
            _zipImportStatus.value = "Reading playlist zip…"
            val backup = withContext(Dispatchers.IO) { readPlaylistBackup(path) }
            if (backup == null) {
                // Android SAF returns content:// — ZipFile used to reject it.
                val kind = if (path.startsWith("content://")) "SAF document" else "file"
                val fail = "Not a Slotify playlist zip ($kind; could not read playlist.json)"
                _zipImportStatus.value = fail
                emit(fail)
                return@launch
            }
            val playlist = backup.playlist
            val trackCount = playlist.resolvedTracks.size
            // Confirmation as soon as playlist.json parses — then stage lines.
            _zipImportStatus.value =
                "Accepted Slotify playlist zip — “${playlist.name}” ($trackCount tracks) · restoring metadata…"
            withContext(Dispatchers.IO) {
                backup.trackExtras.values.forEach { extra ->
                    extra.metadata?.let { m ->
                        // Preserve backup timestamps; dual-store when path is known.
                        host.metaWriter.write(
                            audioPath = extra.sourcePath.ifBlank { null },
                            meta = m,
                            keys = listOf(m.trackKey),
                            preserveStamp = true,
                        )
                    }
                }
                // Seed fingerprint identity for files still at their export path.
                backup.trackExtras.values.forEach { extra ->
                    val fp = extra.fingerprint ?: return@forEach
                    if (extra.sourcePath.isEmpty()) return@forEach
                    if (!java.io.File(extra.sourcePath).isFile) return@forEach
                    runCatching {
                        fingerprintsStore.put(extra.sourcePath, fp, extra.tags ?: TrackTags())
                    }
                }
            }
            backup.playlistLoudness?.let { profile ->
                loudnessStore.putPlaylist(
                    playlist.id,
                    profile.meanLufs,
                    profile.analysedCount,
                    profile.totalMembers,
                )
            }
            var copied = 0
            val root = _settings.value.libraryRoots.firstOrNull()
            val hasAudioEntries = runCatching {
                java.util.zip.ZipInputStream(
                    openExternalInputStream(path) ?: return@runCatching false,
                ).use { zip ->
                    var e = zip.nextEntry
                    while (e != null) {
                        if (!e.isDirectory && e.name.startsWith("files/")) return@use true
                        e = zip.nextEntry
                    }
                    false
                }
            }.getOrDefault(false)
            if (root != null && hasAudioEntries) {
                _zipImportStatus.value = "Copying audio files…"
                val extracted = withContext(Dispatchers.IO) {
                    runCatching { extractBackupFiles(path, java.io.File(root)) }
                        .getOrDefault(emptyList())
                }
                copied = extracted.size
                if (extracted.isNotEmpty()) {
                    _zipImportStatus.value = "Indexing $copied file(s)…"
                    withContext(Dispatchers.IO) {
                        extracted.forEach { p ->
                            val t = runCatching { host.readTrack(p) }.getOrNull()
                            fingerprintsStore.ensure(p, t?.let { TrackTags.from(it) })
                        }
                    }
                }
            }
            _zipImportStatus.value = "Matching tracks…"
            _playlists.value = mergePlaylists(_playlists.value, listOf(playlist))
            withContext(Dispatchers.IO) { host.repository.savePlaylists(_playlists.value) }
            host.matchPlaylist(playlist.id)
            _zipImportStatus.value = "Applying art and loudness…"
            // Rebind may have moved rows to new paths — re-apply identity + art.
            withContext(Dispatchers.IO) {
                val matched = _playlists.value.find { it.id == playlist.id } ?: return@withContext
                matched.resolvedTracks.forEach { row ->
                    val key = Matcher.trackKey(row.remote)
                    val extra = backup.trackExtras[key] ?: return@forEach
                    val audioPath = row.match?.local?.filePath ?: return@forEach
                    if (!java.io.File(audioPath).isFile) return@forEach
                    applyPlaylistTrackExtraIdentity(
                        audioPath,
                        extra,
                        fingerprintsStore,
                        loudnessStore,
                    )
                    applyPlaylistTrackExtraArtwork(audioPath, extra)
                }
            }
            val suffix = if (copied > 0) " · $copied file(s) copied" else ""
            val done = "Imported “${playlist.name}” ($trackCount tracks)$suffix"
            _zipImportStatus.value = done
            emit(done)
            host.openPlaylist(playlist.id)
        }
    }

    /** System picker → import a playlist backup zip. */
    fun pickAndImportPlaylistZip() {
        scope.launch {
            val picked = withContext(Dispatchers.IO) {
                runCatching { host.pickPlaylistZipFile() }.getOrNull()
            }
            if (picked.isNullOrBlank()) {
                emit("No file selected")
                return@launch
            }
            importPlaylistZip(picked)
        }
    }

    fun importPlaylistsFromMusicDir() {
        scope.launch {
            val incoming = withContext(Dispatchers.IO) {
                host.repository.loadPlaylistsFromMusicDir()
            }
            if (incoming.isNullOrEmpty()) {
                emit(
                    "No playlists.json in " +
                        host.portableSearchDirs().joinToString(),
                )
                return@launch
            }
            // Refresh all portable pins (remapped) before rematch.
            val portablePins = withContext(Dispatchers.IO) {
                runCatching { host.repository.loadManualLinksFromMusicDir() }.getOrNull()
            }
            if (portablePins != null && portablePins.byPlaylist.isNotEmpty()) {
                _manualLinks.value = _manualLinks.value.mergedWith(portablePins)
                withContext(Dispatchers.IO) { host.repository.saveManualLinks(_manualLinks.value) }
            }
            _playlists.value = mergePlaylists(_playlists.value, incoming)
            withContext(Dispatchers.IO) { host.repository.savePlaylists(_playlists.value) }
            _scanStatus.value = "Imported ${incoming.size} playlist(s); matching…"
            rematchAll()
            _scanStatus.value = "Imported ${incoming.size} playlist(s)"
            emit("Imported ${incoming.size} playlist(s)")
        }
    }

    /** Copy current playlists + pins to the chosen export folder (Music root by default). */
    fun exportPlaylistsToMusicDir() {
        scope.launch {
            val count = _playlists.value.size
            if (count == 0) {
                emit("No playlists to export")
                return@launch
            }
            val exportDir = playlistExportDir()
            withContext(Dispatchers.IO) {
                runCatching {
                    host.repository.savePlaylistsToMusicDir(_playlists.value, exportDir)
                    host.repository.saveManualLinksToMusicDir(_manualLinks.value, exportDir)
                }
            }.onSuccess {
                emit("Exported $count playlist(s) + match pins to $exportDir")
                _importStatus.value = "Exported $count playlist(s) + manual_links.json → $exportDir"
            }.onFailure { e ->
                emit("Export failed: ${e.message}")
            }
        }
    }

    /** Write a single-playlist backup zip into the export folder (T18.5). */
    fun exportPlaylistZip(playlistId: String, withFiles: Boolean) {
        scope.launch {
            val playlist = _playlists.value.find { it.id == playlistId }
            if (playlist == null) {
                _zipExportStatus.value = "Playlist not found"
                emit("Playlist not found")
                return@launch
            }
            val exportDir = playlistExportDir()
            val stamp = runCatching {
                java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.US)
                    .format(java.util.Date())
            }.getOrDefault("backup")
            val dest = java.io.File(
                exportDir,
                "Slotify-${sanitizeBackupName(playlist.name)}-$stamp.zip",
            )
            _zipExportStatus.value = "Compiling “${playlist.name}”…"
            val written = withContext(Dispatchers.IO) {
                runCatching {
                    writePlaylistBackupZip(
                        buildPlaylistBackup(playlist),
                        dest,
                        withFiles,
                    )
                }
            }
            written.onSuccess { file ->
                val kb = file.length() / 1024
                val done = "Exported “${playlist.name}” → ${file.name} (${kb} KB)"
                _zipExportStatus.value = done
                emit(done)
            }.onFailure { e ->
                val fail = "Zip export failed: ${e.message}"
                _zipExportStatus.value = fail
                emit(fail)
            }
        }
    }

    /**
     * Snapshot a playlist for zip export: row fingerprints attached for rebind,
     * plus per-track metadata, sidecar/cover art, fingerprint entries, and
     * loudness (dynamic) analysis under [PlaylistBackup.trackExtras].
     */
    private fun buildPlaylistBackup(playlist: AppPlaylist): PlaylistBackup {
        val rows = host.withRowFingerprints(playlist.resolvedTracks)
        val extras = LinkedHashMap<String, PlaylistTrackExtra>()
        rows.forEach { row ->
            val key = Matcher.trackKey(row.remote)
            val path = row.match?.local?.filePath
            // Prefer the durable path row; fall back to bootstrap remote key.
            val meta = path?.let { metadataStore.get(canonicalTrackKey(it)) }
                ?: metadataStore.get(key)
            val fpEntry = path?.let { runCatching { fingerprintsStore.entry(it) }.getOrNull() }
            val fingerprint = row.fingerprint ?: fpEntry?.fingerprint
            val loudness = path?.let { runCatching { loudnessStore.track(it) }.getOrNull() }
            val sidecarSong = path?.let { p ->
                val file = java.io.File(p)
                file.parentFile?.let { dir ->
                    runCatching { readDirectorySidecar(dir)?.songs?.get(file.name) }.getOrNull()
                }
            }
            val coverB64 = path?.let { p ->
                runCatching { readArtworkCache(p) }.getOrNull()?.takeIf { it.isNotEmpty() }
                    ?.let { bytes -> java.util.Base64.getEncoder().encodeToString(bytes) }
            }
            if (meta == null && fingerprint == null && loudness == null &&
                sidecarSong == null && coverB64 == null
            ) {
                return@forEach
            }
            extras[key] = PlaylistTrackExtra(
                trackKey = key,
                sourcePath = path ?: "",
                metadata = meta,
                fingerprint = fingerprint,
                tags = fpEntry?.tags,
                loudness = loudness,
                sidecarSong = sidecarSong,
                coverJpegBase64 = coverB64,
            )
        }
        return PlaylistBackup(
            exportedAtEpochMs = nowEpochMs(),
            playlist = playlist.copy(resolvedTracks = rows),
            trackExtras = extras,
            playlistLoudness = runCatching { loudnessStore.playlist(playlist.id) }.getOrNull(),
        )
    }

    /** Effective Export-playlists folder (settings override or portable default). */

    fun playlistExportDir(): String = host.chooseExportDir()

    fun choosePlaylistExportDir() {
        scope.launch {
            val picked = withContext(Dispatchers.IO) {
                host.pickDirectory(host.chooseExportDir())
            }
            if (picked.isNullOrBlank()) return@launch
            host.updateSettings { it.copy(playlistExportDir = picked) }
            host.emit("Export folder set to $picked")
        }
    }
}
