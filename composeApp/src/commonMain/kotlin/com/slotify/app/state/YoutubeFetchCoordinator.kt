package com.slotify.app.state

import com.slotify.app.data.AppSettings
import com.slotify.app.data.TrackTags
import com.slotify.app.library.writeAudioMetadata
import com.slotify.app.model.AppPlaylist
import com.slotify.app.model.LocalTrack
import com.slotify.app.model.RemoteArtist
import com.slotify.app.model.RemoteTrack
import com.slotify.app.model.ResolvedPlaylistTrack
import com.slotify.app.match.Matcher
import com.slotify.app.platform.YoutubeCookiesImport
import com.slotify.app.platform.YoutubeCookiesSourceMode
import com.slotify.app.platform.clearYoutubeCookies
import com.slotify.app.platform.hasSharedMusicWriteAccess
import com.slotify.app.platform.importYoutubeCookies
import com.slotify.app.platform.importYoutubeCookiesText
import com.slotify.app.platform.isYoutubeAuthFailure
import com.slotify.app.platform.isYoutubePageReloadFailure
import com.slotify.app.platform.pickYoutubeCookiesFile
import com.slotify.app.platform.requestSharedMusicWriteAccess
import com.slotify.app.platform.saveYoutubeCookiesFromBrowser
import com.slotify.app.platform.supportsYoutubeCookiesBrowser
import com.slotify.app.platform.youtubeAuthFailureMessage
import com.slotify.app.platform.youtubeCookiesConfigured
import com.slotify.app.platform.youtubeCookiesMode
import com.slotify.app.platform.youtubeCookiesPathOrNull
import com.slotify.app.platform.youtubeCookiesStatusLabel
import com.slotify.app.platform.youtubeCookiesUserAgentOrNull
import com.slotify.app.platform.youtubePageReloadMessage
import com.slotify.app.youtube.YoutubeQuery
import com.slotify.app.youtube.YoutubeRanking
import com.slotify.app.youtube.YoutubeSearchResult
import com.slotify.app.youtube.YoutubeSource
import com.slotify.app.youtube.preferredDownloadBaseName
import com.slotify.app.youtube.searchUntilScore
import com.slotify.app.youtube.youtubeStatusClearableWhenIdle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * YouTube fetch/download slice: cookies, download dirs, staging, yt-dlp
 * fetch/batch/import, and the status lines the Find / playlist UI observes.
 *
 * Application-level effects (library index, playlist pin/rematch, loudness,
 * metadata enrich) stay on [AppCoordinator] and arrive through [Host] — this class
 * must not grow those responsibilities.
 *
 * S7a: cookies + dirs + staging. S7b: fetch/batch/download/import + status.
 */
class YoutubeFetchCoordinator(
    private val scope: CoroutineScope,
    private val youtube: YoutubeSource,
    private val settings: () -> AppSettings,
    private val updateSettings: (transform: (AppSettings) -> AppSettings) -> Unit,
    private val emit: (String) -> Unit,
    private val host: Host,
) {

    /**
     * AppCoordinator-owned integration points for a finished (or in-progress)
     * download. Grouped so the coordinator does not reach into library,
     * playlists, matching, loudness, or metadata stores directly.
     */
    class Host(
        /** Read one audio file’s tags (scanner). */
        val readTrack: suspend (path: String) -> LocalTrack?,
        /** Fingerprint + append to library + save when the path is new. */
        val indexIfNew: suspend (track: LocalTrack) -> Unit,
        /** Manual pin (when remote+path known) then rematch the playlist. */
        val pinAndRematch: suspend (
            playlistId: String,
            remote: RemoteTrack?,
            filePath: String?,
        ) -> Unit,
        /** Loudness analyse-if-missing + metadata enrich after pin/rematch. */
        val afterDownload: (filePath: String, remote: RemoteTrack?) -> Unit,
        /** Whether the playlist row for [remote] is already matched (status line). */
        val isRowMatched: (playlistId: String, remote: RemoteTrack?) -> Boolean,
        /** Unmatched remote rows for batch; null if playlist missing. */
        val unmatchedRemotes: (playlistId: String) -> List<RemoteTrack>?,
        /** Playlist snapshot for add/import duplicate checks. */
        val getPlaylist: (id: String) -> AppPlaylist?,
        /** Append an unmatched YouTube row and persist playlists. */
        val appendUnmatchedRow: suspend (playlistId: String, remote: RemoteTrack) -> Unit,
    )

    // ── Status flows (Find dialog + playlist batch bar) ──

    private val _status = MutableStateFlow<String?>(null)
    /** YouTube fetch progress (download %, indexing…) for the Find dialog. */
    val status: StateFlow<String?> = _status.asStateFlow()

    private val _batchRunning = MutableStateFlow(false)
    /** True while [batchFetchYoutube] is walking a playlist. */
    val batchRunning: StateFlow<Boolean> = _batchRunning.asStateFlow()

    /** In-flight batch / playlist-import job — cancelled by [stopBatchYoutube]. */
    private var batchJob: Job? = null

    /** Brief yield after each index/metadata write so Library can recompose. */
    private val WRITE_UI_PAUSE_MS = 80L

    // ── YouTube cookies.txt (NOT Spotify browser sp_dc) ──

    private val _cookiesStatus = MutableStateFlow(youtubeCookiesStatusLabel())
    /** Settings status line — never cookie contents. */
    val cookiesStatus: StateFlow<String> = _cookiesStatus.asStateFlow()

    private fun refreshCookiesStatus() {
        _cookiesStatus.value = youtubeCookiesStatusLabel()
    }

    /** SAF/desktop pick → private copy. Replaces any previous cookies source. */
    fun importCookiesFromPicker() {
        scope.launch {
            val source = withContext(Dispatchers.IO) {
                runCatching { pickYoutubeCookiesFile() }.getOrNull()
            }
            if (source.isNullOrBlank()) {
                // User cancelled — keep existing status.
                return@launch
            }
            val result = withContext(Dispatchers.IO) {
                runCatching { importYoutubeCookies(source) }
                    .getOrElse { e -> YoutubeCookiesImport.Failed(e.message ?: "import failed") }
            }
            handleCookiesImportResult(result, "imported")
        }
    }

    /** Paste Netscape cookies.txt text → private copy. Replaces any previous cookies source. */
    fun importCookiesFromText(body: String) {
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { importYoutubeCookiesText(body) }
                    .getOrElse { e -> YoutubeCookiesImport.Failed(e.message ?: "paste failed") }
            }
            handleCookiesImportResult(result, "saved from pasted text")
        }
    }

    /** Save in-app browser popup cookies + matching UA. Replaces any previously imported file. */
    fun saveCookiesFromBrowser(netscapeBody: String, userAgent: String) {
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { saveYoutubeCookiesFromBrowser(netscapeBody, userAgent) }
                    .getOrElse { e -> YoutubeCookiesImport.Failed(e.message ?: "browser save failed") }
            }
            handleCookiesImportResult(result, "saved from browser session")
        }
    }

    private fun handleCookiesImportResult(result: YoutubeCookiesImport, verb: String) {
        when (result) {
            is YoutubeCookiesImport.Ok -> {
                refreshCookiesStatus()
                emit("YouTube cookies $verb (${result.byteCount} bytes) — contents hidden")
            }
            is YoutubeCookiesImport.Failed -> {
                // Do not echo file paths that might include private storage layout beyond reason.
                emit("YouTube cookies failed: ${result.reason}")
            }
            YoutubeCookiesImport.Cancelled -> Unit
        }
    }

    /** Delete the private cookies copy (yt-dlp then runs unauthenticated). */
    fun clearCookies() {
        scope.launch {
            withContext(Dispatchers.IO) { clearYoutubeCookies() }
            refreshCookiesStatus()
            emit("YouTube cookies cleared — downloads are unauthenticated again")
        }
    }

    /** Absolute private path for yt-dlp `cookiefile` (null = unauthenticated). */
    fun cookiesPathForYtDlp(): String? = youtubeCookiesPathOrNull()

    /** Matching browser User-Agent when BrowserSession mode is active; else null. */
    fun cookiesUserAgentForYtDlp(): String? = youtubeCookiesUserAgentOrNull()

    /** Active mutually exclusive mode (None / ImportedFile / BrowserSession). */
    fun cookiesMode(): YoutubeCookiesSourceMode = youtubeCookiesMode()

    /** True when this platform offers the in-app browser popup. */
    fun cookiesBrowserSupported(): Boolean = supportsYoutubeCookiesBrowser()

    // ── Download directories & staging ──

    /**
     * Music folder from Settings (`libraryRoots` first entry), e.g. `/sdcard/Music`
     * on the phone. Falls back to the platform default root.
     */
    fun musicRootFromSettings(): String {
        val fromSettings = settings().libraryRoots
            .map { it.trim().trimEnd('/') }
            .filter { it.isNotEmpty() }
            .firstOrNull()
        if (fromSettings != null) return fromSettings
        return com.slotify.app.data.defaultLibraryRoots()
            .firstOrNull()?.trim()?.trimEnd('/')
            ?: com.slotify.app.data.defaultSlotifyMusicDir().substringBeforeLast('/')
    }

    /**
     * Where finished Slotify downloads land: Settings → Download folder when
     * set, else the managed Slotify music dir. Blank settings path falls back.
     */
    fun downloadTargetDir(): String {
        val configured = settings().downloadFolder.trim().trimEnd('/')
        if (configured.isNotEmpty()) return configured
        return com.slotify.app.data.defaultSlotifyMusicDir()
    }

    /**
     * Staging dir for raw YouTube downloads.
     *
     * - Custom **Download folder** (Settings): that folder directly (yt-dlp
     *   writes in; promote only renames to the final base name).
     * - Default: `<music root>/downloads` so staging stays temporary until
     *   the file is promoted into the Slotify folder.
     *
     * Creates the folder when missing. Also ensures a library root covers
     * the path so the new file is indexed on the next scan / single-file index.
     */
    fun youtubeDownloadDir(): String {
        fun probe(dir: java.io.File): String? = runCatching {
            if (!dir.isDirectory) dir.mkdirs()
            if (!dir.isDirectory) return null
            val f = java.io.File(dir, ".slotify-write-test")
            f.writeText("ok")
            f.delete()
            dir.absolutePath
        }.getOrNull()

        fun ensureCovered(path: String) {
            val roots = settings().libraryRoots
            val covered = roots.any { root ->
                val r = root.trimEnd('/')
                path == r || path.startsWith("$r/")
            }
            if (!covered) {
                updateSettings { it.copy(libraryRoots = it.libraryRoots + path) }
            }
        }

        val configured = settings().downloadFolder.trim().trimEnd('/')
        if (configured.isNotEmpty()) {
            val hit = probe(java.io.File(configured))
                ?: error(
                    "Download folder not writable: $configured. " +
                        "Fix the path in Settings → Download folder, then retry.",
                )
            ensureCovered(hit)
            return hit
        }

        val musicRoot = musicRootFromSettings()
        ensureCovered(musicRoot)
        val downloads = java.io.File(musicRoot, "downloads")
        listOf(downloads, java.io.File(musicRoot))
            .firstNotNullOfOrNull { probe(it) }
            ?.let { return it }

        // EPERM / scoped storage: READ_MEDIA_AUDIO is not a write grant.
        if (!hasSharedMusicWriteAccess()) {
            requestSharedMusicWriteAccess()
            error(
                "Storage write access needed for $musicRoot — enable “All files access” " +
                    "for Slotify in the Settings page that just opened, then retry the download.",
            )
        }
        error(
            "Music folder not writable: $musicRoot. " +
                "Allow All files access for Slotify (Settings → Apps → Slotify → Permissions), then retry.",
        )
    }

    /**
     * Delete leftover staging temps under `Music/Slotify/downloads` (and the
     * custom download folder) for a finished download: video containers,
     * `.part`/`.ytdl`, cover sidecars — anything that is not the promoted
     * audio file itself. Never touches files outside staging dirs.
     */
    fun purgeStagingLeftovers(finalPath: String, baseName: String) {
        val keep = runCatching {
            java.io.File(finalPath).canonicalPath
        }.getOrDefault(finalPath)
        val musicRoot = musicRootFromSettings()
        val roots = buildList {
            add(java.io.File(musicRoot, "downloads"))
            add(java.io.File(musicRoot, "conversions"))
            val custom = settings().downloadFolder.trim().trimEnd('/')
            if (custom.isNotEmpty()) add(java.io.File(custom))
        }
        val base = baseName.trim()
        val videoish = setOf(
            "mp4", "webm", "mkv", "mov", "part", "ytdl", "temp", "tmp",
            "png", "webp", "jpg", "jpeg",
        )
        for (dir in roots) {
            if (!dir.isDirectory) continue
            dir.listFiles()?.forEach { f ->
                if (!f.isFile) return@forEach
                val path = runCatching { f.canonicalPath }.getOrDefault(f.absolutePath)
                if (path == keep) return@forEach
                val ext = f.extension.lowercase()
                val sameBase = base.isNotEmpty() && (
                    f.nameWithoutExtension == base ||
                        f.name.startsWith(base)
                    )
                // Only clear temps that clearly belong to this download (or
                // generic staging junk like .part) — never other users’ files.
                if (ext in videoish && (sameBase || ext in setOf("part", "ytdl"))) {
                    runCatching { f.delete() }
                }
            }
        }
    }

    /**
     * Move a finished download into the download target (custom Download
     * folder or the managed Slotify dir) under its final `Artist - Title.ext`
     * name. Already at the target → no-op.
     */
    fun promoteFromStaging(stagedPath: String): String {
        val staged = java.io.File(stagedPath)
        if (!staged.isFile) return stagedPath
        val parent = staged.parentFile?.absolutePath
        val targetRoot = java.io.File(downloadTargetDir())
        val musicRoot = musicRootFromSettings()
        // Staging under the music root, or yt-dlp wrote straight to the music
        // root (scoped-storage fallback) — both mean "just downloaded".
        val downloads = java.io.File(musicRoot, "downloads").absolutePath
        val conversions = java.io.File(musicRoot, "conversions").absolutePath
        val custom = settings().downloadFolder.trim().trimEnd('/')
        val customStaging = custom.isNotEmpty() && parent == java.io.File(custom).absolutePath
        val promotable = parent == downloads ||
            parent == conversions ||
            parent == java.io.File(musicRoot).absolutePath ||
            customStaging
        if (!promotable) return staged.absolutePath
        // Already sitting in the configured target under a final name.
        if (parent == targetRoot.absolutePath) return staged.absolutePath

        val resolvedTarget = runCatching {
            targetRoot.mkdirs()
            val probe = java.io.File(targetRoot, ".slotify-write-test")
            probe.writeText("ok")
            probe.delete()
            if (targetRoot.isDirectory) targetRoot else java.io.File(musicRoot)
        }.getOrElse { java.io.File(musicRoot) }

        val dest = java.io.File(resolvedTarget, staged.name)
        if (dest.absolutePath == staged.absolutePath) return staged.absolutePath
        if (dest.exists()) {
            // Same final name already present — keep staged copy as alternate take.
            return staged.absolutePath
        }
        return runCatching {
            if (staged.renameTo(dest)) {
                dest.absolutePath
            } else {
                staged.copyTo(dest, overwrite = false).absolutePath.also { staged.delete() }
            }
        }.getOrDefault(staged.absolutePath)
    }

    // ── Fetch / batch / import ──

    /**
     * Download [result]'s audio (stream copy), index **only that file**,
     * pin it to the requesting playlist row when known, and rematch that
     * playlist so the UI flips the row to matched immediately.
     *
     * Never runs a full library rescan — one new file must not re-read
     * every root (backup dirs included). Progress: [status].
     */
    fun fetchYoutube(
        result: YoutubeSearchResult,
        playlistId: String?,
        remoteTrack: RemoteTrack? = null,
    ) {
        if (!youtube.isSupported) {
            emit("YouTube fetch unavailable — yt-dlp runtime failed to start")
            return
        }
        scope.launch {
            _status.value = "Starting download…"
            val ok = downloadIndexAndPin(result, playlistId, remoteTrack)
            if (!ok) {
                // Keep the failure on status so the Find dialog shows it
                // in-place — a snackbar alone renders behind the AlertDialog.
                if (_status.value.isNullOrBlank() ||
                    _status.value?.startsWith("Starting download") == true
                ) {
                    _status.value = "Download failed — see message"
                }
                return@launch
            }
            val rowMatched = playlistId?.let { id ->
                host.isRowMatched(id, remoteTrack)
            } == true
            _status.value = when {
                rowMatched -> "Done — added to playlist"
                playlistId != null -> "Saved to library — playlist row still unmatched"
                else -> "Done — added to library"
            }
            // Brief hold so the dialog can show Done, then re-enable picking.
            // No snackbar here either — it would sit under the Find dialog.
            kotlinx.coroutines.delay(1_500)
            if (_status.value?.startsWith("Done") == true ||
                _status.value?.startsWith("Saved") == true
            ) {
                _status.value = null
            }
        }
    }

    /**
     * Walk every unmatched row of [playlistId]: search YouTube, and when the
     * best ranked result scores **≥ [minScore]** (defaults to
     * [AppSettings.youtubeBatchMinScore], 0.85), download + pin it. Rows below
     * the threshold stay in “To be sourced”.
     *
     * While running, [stopBatchYoutube] cancels the job (same button toggles).
     */
    fun batchFetchYoutube(
        playlistId: String,
        minScore: Double = settings().youtubeBatchMinScore,
    ) {
        if (!youtube.isSupported) {
            emit("YouTube fetch unavailable — yt-dlp runtime failed to start")
            return
        }
        if (_batchRunning.value) {
            emit("A YouTube batch is already running — press Stop")
            return
        }
        val job = scope.launch {
            _batchRunning.value = true
            try {
                val targets = host.unmatchedRemotes(playlistId)
                if (targets == null) {
                    _status.value = null
                    emit("Playlist not found")
                    return@launch
                }
                if (targets.isEmpty()) {
                    _status.value = null
                    emit("Nothing left to source in “${host.getPlaylist(playlistId)?.name ?: playlistId}”")
                    return@launch
                }
                val pct = (minScore * 100).toInt()
                var fetched = 0
                var skipped = 0
                var failed = 0
                targets.forEachIndexed { i, remote ->
                    // Cooperative stop between rows (suspend points also cancel).
                    ensureActive()
                    val n = i + 1
                    _status.value = "Batch $n/${targets.size}: searching “${remote.name}”…"
                    val ranked = runCatching {
                        // Keep trying fallback phrasings until best score ≥ minScore
                        // (or every variant is exhausted) — first non-empty query
                        // alone often ranks below the bar.
                        val attempt = searchUntilScore(
                            youtube = youtube,
                            baseQuery = YoutubeQuery.forTrack(remote),
                            track = remote,
                            minScore = minScore,
                        )
                        if (attempt.error != null && attempt.results.isEmpty()) throw attempt.error
                        YoutubeRanking.rank(attempt.results, remote)
                    }.getOrElse { e ->
                        ensureActive()
                        failed++
                        emit("Search failed for “${remote.name}”: ${e.message}")
                        return@forEachIndexed
                    }
                    ensureActive()
                    val best = ranked.firstOrNull()
                    if (best == null || best.score < minScore) {
                        skipped++
                        val shown = best?.let { "${(it.score * 100).toInt()}%" } ?: "no result"
                        _status.value =
                            "Batch $n/${targets.size}: skip “${remote.name}” ($shown < $pct%)"
                        return@forEachIndexed
                    }
                    _status.value =
                        "Batch $n/${targets.size}: download “${remote.name}” (${(best.score * 100).toInt()}%)…"
                    val ok = downloadIndexAndPin(best.result, playlistId, remote)
                    if (ok) {
                        fetched++
                    } else {
                        failed++
                    }
                }
                _status.value =
                    "Batch done — $fetched fetched · $skipped under $pct% · $failed failed"
                emit(
                    "YouTube batch: $fetched added, $skipped left to source (under $pct%), $failed failed",
                )
                kotlinx.coroutines.delay(2_500)
                if (_status.value?.startsWith("Batch") == true) {
                    _status.value = null
                }
            } catch (e: CancellationException) {
                _status.value = "Batch stopped"
                // Don't leave “Batch stuck” forever — Find must accept manual downloads.
                kotlinx.coroutines.delay(4_000)
                if (_status.value == "Batch stopped") {
                    _status.value = null
                }
                throw e
            } finally {
                _batchRunning.value = false
                batchJob = null
            }
        }
        batchJob = job
    }

    /** Cancel an in-flight [batchFetchYoutube] (same button as start). */
    fun stopBatchYoutube() {
        val job = batchJob ?: return
        if (!job.isActive) return
        _status.value = "Stopping batch…"
        job.cancel()
    }

    /** Clear a finished YouTube status so the Find dialog can start another fetch. */
    fun clearStatusIfIdle() {
        val s = _status.value ?: return
        if (youtubeStatusClearableWhenIdle(s)) {
            _status.value = null
        }
    }

    // ── Add tracks from YouTube (+ in the playlist header) ──

    private val _addResults = MutableStateFlow<List<YoutubeSearchResult>>(emptyList())
    /** Search hits waiting to be added to the open playlist. */
    val addResults: StateFlow<List<YoutubeSearchResult>> = _addResults.asStateFlow()

    private fun remoteTrackFromYoutube(r: YoutubeSearchResult) = RemoteTrack(
        id = r.videoId,
        name = r.title,
        artists = r.channel?.let { listOf(RemoteArtist(name = it)) } ?: emptyList(),
        durationMs = r.durationMs,
    )

    /** YouTube search for the + field; results wait in [addResults]. */
    fun searchForPlaylistAdd(query: String) {
        val q = query.trim()
        if (q.isEmpty()) return
        scope.launch {
            _status.value = "Search: $q"
            runCatching { youtube.search(q, 8) }.fold(
                onSuccess = { results ->
                    _addResults.value = results
                    _status.value = if (results.isEmpty()) {
                        "Search: no results for “$q”"
                    } else {
                        null
                    }
                },
                onFailure = { e ->
                    _status.value =
                        "Search failed: ${e.message?.take(140) ?: "unknown"}"
                },
            )
        }
    }

    fun clearAddResults() {
        _addResults.value = emptyList()
    }

    /**
     * Add one YouTube hit as a new playlist row, then download + pin it to
     * that row (same pipeline as Find-on-YouTube, inverted source).
     */
    fun addResultToPlaylist(playlistId: String, result: YoutubeSearchResult) {
        scope.launch {
            val rt = remoteTrackFromYoutube(result)
            val key = Matcher.trackKey(rt)
            val playlist = host.getPlaylist(playlistId) ?: return@launch
            if (playlist.resolvedTracks.any { Matcher.trackKey(it.remote) == key }) {
                emit("“${result.title.take(40)}” is already in this playlist")
                _addResults.value =
                    _addResults.value.filterNot { it.videoId == result.videoId }
                return@launch
            }
            host.appendUnmatchedRow(playlistId, rt)
            _addResults.value =
                _addResults.value.filterNot { it.videoId == result.videoId }
            val ok = downloadIndexAndPin(result, playlistId, rt)
            if (!ok) {
                emit("Added row — download failed, use Find to retry")
            }
        }
    }

    /**
     * Pull every track of a YouTube playlist URL into this playlist: rows
     * first (visible as To be sourced), then sequential download + pin.
     * Shares the batch job slot so the existing Stop button cancels it.
     */
    fun importPlaylistInto(playlistId: String, url: String) {
        if (batchJob?.isActive == true) {
            emit("A YouTube batch is already running — stop it first")
            return
        }
        val job = scope.launch {
            _status.value = "Import: reading playlist…"
            val entries = runCatching { youtube.fetchPlaylist(url, 100) }
                .getOrElse { e ->
                    _status.value =
                        "Import failed: ${e.message?.take(160) ?: "unknown"}"
                    return@launch
                }
            if (entries.isEmpty()) {
                _status.value = "Import failed: no tracks found"
                return@launch
            }
            _batchRunning.value = true
            var added = 0
            try {
                entries.forEachIndexed { i, r ->
                    ensureActive()
                    val rt = remoteTrackFromYoutube(r)
                    val key = Matcher.trackKey(rt)
                    val pl = host.getPlaylist(playlistId)
                        ?: return@forEachIndexed
                    if (pl.resolvedTracks.none { Matcher.trackKey(it.remote) == key }) {
                        host.appendUnmatchedRow(playlistId, rt)
                        added++
                    }
                    _status.value =
                        "Import ${i + 1}/${entries.size}: ${r.title.take(36)}…"
                    downloadIndexAndPin(r, playlistId, rt)
                }
                _status.value = null
                emit("Imported $added track(s) from playlist (${entries.size} entries)")
            } catch (e: CancellationException) {
                _status.value = "Import stopped"
                throw e
            } finally {
                _batchRunning.value = false
                batchJob = null
            }
        }
        batchJob = job
    }

    // ── Core download → index → pin pipeline ──

    /**
     * Stream-copy download → promote out of staging → index **one** file →
     * optional manual pin → rematch that playlist only.
     * Returns false on failure (status/snackbar already updated).
     */
    private suspend fun downloadIndexAndPin(
        result: YoutubeSearchResult,
        playlistId: String?,
        remoteTrack: RemoteTrack?,
    ): Boolean {
        // Prefer Spotify artist/title for the on-disk name when the row is known —
        // YouTube title/channel often fails fuzzy match against the playlist.
        val preferredBase = remoteTrack?.let { preferredDownloadBaseName(it) }
        // First ~20 chars of the *source* media title on Downloading lines (T94).
        val sourceLabel = result.title.trim().take(20).let { t ->
            if (result.title.trim().length > 20) "$t…" else t
        }
        val path = runCatching {
            youtube.download(
                result = result,
                targetDir = youtubeDownloadDir(),
                onProgress = { line ->
                    // “Starting download of <file>…” comes from the platform
                    // with the exact basename it passes to yt-dlp — pass through.
                    _status.value = when {
                        line.startsWith("Starting download") -> line
                        line.startsWith("Downloading") ->
                            "Downloading “$sourceLabel”${line.removePrefix("Downloading")}"
                        else -> line
                    }
                },
                baseName = preferredBase,
            ).let { promoteFromStaging(it) }
        }.getOrElse { e ->
            // Status only — a snackbar would render *behind* Find-on-YouTube.
            // Auth failures get dedicated copy; never log/include cookie path.
            val chain = generateSequence(e) { it.cause }
                .map { it.message ?: it::class.java.simpleName }
                .filter { it.isNotBlank() }
                .distinct()
                .joinToString(" · ")
            _status.value = when {
                isYoutubeAuthFailure(chain) ->
                    youtubeAuthFailureMessage(youtubeCookiesConfigured())
                isYoutubePageReloadFailure(chain) ->
                    youtubePageReloadMessage(youtubeCookiesConfigured())
                else -> "Download failed: " + (chain.take(400).ifBlank {
                    e.message ?: e::class.java.simpleName
                })
            }
            return false
        }

        _status.value = "Indexing new file…"
        val finalPath = withContext(Dispatchers.IO) {
            retitleDownloadedFile(path, remoteTrack, preferredBase)
        }
        // Staging often still holds the pre-demux video / failed sidecars —
        // drop anything that is not the promoted audio file.
        withContext(Dispatchers.IO) {
            purgeStagingLeftovers(finalPath, preferredBase ?: result.videoId)
        }
        val local = withContext(Dispatchers.IO) { host.readTrack(finalPath) }
        if (local != null) {
            withContext(Dispatchers.IO) { host.indexIfNew(local) }
        }

        if (playlistId != null) {
            _status.value = "Updating playlist…"
            host.pinAndRematch(
                playlistId,
                if (remoteTrack != null && local != null) remoteTrack else null,
                local?.filePath,
            )
        }
        // After pin + rematch so the playlist's resolved rows include this path
        // when the analysis recomputes the playlist mean.
        host.afterDownload(finalPath, remoteTrack)
        // Safety pause: let Compose / Library artist view recompose from an
        // immutable snapshot before the next download mutates the index.
        // Writes never block on the UI; the UI never waits on writes.
        kotlinx.coroutines.delay(WRITE_UI_PAUSE_MS)
        return true
    }

    /**
     * After download: overwrite tags with Spotify metadata (yt-dlp embed uses
     * YouTube title/channel) and rename to `Artist - Title` when we know the row.
     * Returns the path to index (may differ after rename).
     */
    private suspend fun retitleDownloadedFile(
        path: String,
        remoteTrack: RemoteTrack?,
        preferredBase: String?,
    ): String {
        if (remoteTrack == null) return path
        val src = java.io.File(path)
        if (!src.isFile) return path

        writeAudioMetadata(
            path = src.absolutePath,
            title = remoteTrack.name,
            artist = remoteTrack.artistNames.ifBlank { null },
            album = remoteTrack.albumName,
            isrc = remoteTrack.isrc,
        )

        val base = preferredBase ?: return src.absolutePath
        if (src.nameWithoutExtension == base) return src.absolutePath
        val dest = java.io.File(src.parentFile, "$base.${src.extension}")
        if (dest.absolutePath == src.absolutePath) return src.absolutePath
        if (dest.exists()) {
            // Same final name already present — keep this file as a numbered take.
            val alt = java.io.File(src.parentFile, "$base (2).${src.extension}")
            if (!alt.exists() && src.renameTo(alt)) return alt.absolutePath
            return src.absolutePath
        }
        return if (src.renameTo(dest)) dest.absolutePath else src.absolutePath
    }
}
