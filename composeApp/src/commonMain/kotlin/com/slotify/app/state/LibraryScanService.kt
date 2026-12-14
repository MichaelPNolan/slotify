package com.slotify.app.state

import com.slotify.app.data.TrackTags
import com.slotify.app.library.isAppleDoublePath
import com.slotify.app.library.fileIdentity
import com.slotify.app.metadata.MetadataStore
import com.slotify.app.metadata.canonicalTrackKey
import com.slotify.app.metadata.importSidecarSong
import com.slotify.app.data.resolveSymlinkTarget
import com.slotify.app.model.LocalTrack
import com.slotify.app.data.FingerprintsStore
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.slotify.app.platform.nowEpochMs
import com.slotify.app.platform.pickDirectory
import com.slotify.app.data.resolveSymlinkTarget

/**
 * Library scan slice (T2.2): walk roots → index → sidecar import →
 * fingerprints → hand off to rematch. Application-level effects (library
 * flow writes, rematch, status line) arrive through [AppCoordinator.Host].
 *
 * Extracted from AppCoordinator so scan orchestration lives with other library
 * operations instead of growing the coordinator.
 */
class LibraryScanService(
    private val scope: CoroutineScope,
    private val host: Host,
) {

    class Host(
        /** Configured music roots from Settings. */
        val libraryRoots: () -> List<String>,
        /** Current index — partial scans merge against this. */
        val currentLibrary: () -> List<LocalTrack>,
        val replaceLibrary: (List<LocalTrack>) -> Unit,
        /** Quarantine filter + optional size snapshot persist. */
        val shouldSkipPath: (String) -> Boolean,
        val quarantineChanged: () -> Unit,
        /** Platform scanner walk (suspend — LibraryScanner.scan is suspend). */
        val scanFiles: suspend (roots: List<String>, progress: (String) -> Unit) -> List<LocalTrack>,
        val saveLibrary: suspend (List<LocalTrack>) -> Unit,
        val importSidecars: suspend (tracks: List<LocalTrack>, progress: (String) -> Unit) -> Unit,
        val fingerprintAll: suspend (tracks: List<LocalTrack>, progress: (String) -> Unit) -> Unit,
        /** After a successful index refresh. */
        val rematchAll: suspend () -> Unit,
        val playlistsNotEmpty: () -> Boolean,
        /** Transient Library-header status (auto-clear). */
        val setTransientStatus: (message: String, ttlMs: Long) -> Unit,
        /** Instant status write (scan progress — must not auto-clear mid-run). */
        val setStatus: (String?) -> Unit,
    )

    private var scanRunning = false

    fun isRunning(): Boolean = scanRunning

    /**
     * Scan library roots and rematch playlists.
     * [rootsOverride] = scan only those folders (sub-directory pick); null =
     * every configured root. A partial scan **merges** — tracks outside the
     * picked folders are never dropped (sidecars/fingerprints are keyed by
     * path and are not rewritten by scan).
     */
    fun scanLibrary(rootsOverride: List<String>? = null) {
        // Guard on a real flag — progress text changes (“Reading tags…”) so
        // startsWith("Scanning") let a second scan start and leave the status stuck.
        if (scanRunning) return
        scope.launch {
            scanRunning = true
            try {
                runScanAndMatch(rootsOverride)
            } finally {
                scanRunning = false
            }
        }
    }

    /**
     * Open a folder picker and scan only that subtree (merge into library).
     * The SAF picker uses runBlocking on Android — must not run on the main
     * thread or the permission dialog result deadlocks/crashes the Activity.
     */
    fun scanPickedFolder() {
        if (scanRunning) return
        val initial = host.libraryRoots().firstOrNull()
        scope.launch {
            val path = withContext(Dispatchers.IO) {
                runCatching { pickDirectory(initial) }.getOrNull()
            }
            if (path.isNullOrBlank()) return@launch
            scanLibrary(listOf(path))
        }
    }

    /** Scan configured roots (or [rootsOverride]), persist the index, rematch. */
    private suspend fun runScanAndMatch(rootsOverride: List<String>? = null) {
        val allRoots = host.libraryRoots()
        val roots = if (rootsOverride.isNullOrEmpty()) allRoots else rootsOverride
        if (roots.isEmpty()) {
            host.setStatus("Add a music folder in Settings first")
            return
        }
        val partial = rootsOverride != null && rootsOverride.isNotEmpty()
        host.setStatus("Scanning ${roots.size} folder(s)…")
        // Throttle per-file progress: each StateFlow emit recomposes Settings +
        // Library on Main. Unthrottled (2×/file) → ANR while tapping tabs (2026-07).
        var lastProgressAt = 0L
        fun progress(line: String, force: Boolean = false) {
            val now = nowEpochMs()
            if (force || now - lastProgressAt >= 150L) {
                lastProgressAt = now
                host.setStatus(line)
            }
        }
        val result = runCatching {
            host.scanFiles(roots) { line ->
                progress(line, force = line.startsWith("Reading file tags (1/"))
            }
        }
        result.onFailure { e ->
            host.setTransientStatus("Scan failed: ${e.message}", 8_000L)
            return
        }
        val tracks = result.getOrNull().orEmpty()
        try {
            progress("Indexing 0/${tracks.size}…", force = true)
            val scannable = tracks.filterNot { host.shouldSkipPath(it.filePath) }
            host.quarantineChanged()
            val priorByIdentity = host.currentLibrary().associateBy { it.fileIdentity() }
            // New = not in the index before this scan (full scan: first-time
            // files; partial: only paths under the picked roots that are new).
            val newIdentities = scannable
                .map { it.fileIdentity() }
                .filter { it !in priorByIdentity }
                .toHashSet()
            val marked = scannable.map { t ->
                priorByIdentity[t.fileIdentity()]?.mark?.let { m -> t.copy(mark = m) } ?: t
            }
            val library = if (partial) {
                val scannedRoots = roots.mapNotNull { raw ->
                    runCatching { File(raw).canonicalPath }.getOrNull()
                }
                fun underScanned(path: String): Boolean {
                    val c = runCatching { File(path).canonicalPath }.getOrDefault(path)
                    return scannedRoots.any { r ->
                        c == r || c.startsWith(r + File.separator)
                    }
                }
                val outside = host.currentLibrary().filterNot { underScanned(it.filePath) }
                (outside + marked).distinctBy { it.fileIdentity() }
            } else {
                marked.distinctBy { it.fileIdentity() }
            }
            val cleaned = library.filterNot { isAppleDoublePath(it.filePath) }
            host.replaceLibrary(cleaned)
            progress("Saving library (${cleaned.size})…", force = true)
            withContext(Dispatchers.IO) { host.saveLibrary(cleaned) }

            // Only **new** files read their folder sidecar (rule 44 carve-out:
            // portable enrich on first index; existing rows stay SQL-only).
            val newTracks = cleaned.filter { it.fileIdentity() in newIdentities }
            if (newTracks.isNotEmpty()) {
                progress("Importing sidecar metadata for ${newTracks.size} new file(s)…", force = true)
                runCatching {
                    withContext(Dispatchers.IO) {
                        host.importSidecars(newTracks) { line -> progress(line) }
                    }
                }.onFailure { e ->
                    progress("Metadata import skipped: ${e.message ?: "error"}", force = true)
                }
            } else {
                progress("No new files — sidecar enrich skipped", force = true)
            }

            progress("Fingerprinting 0/${cleaned.size}…", force = true)
            runCatching {
                withContext(Dispatchers.IO) {
                    host.fingerprintAll(cleaned) { line -> progress(line) }
                }
            }.onFailure { e ->
                progress("Fingerprint pass skipped: ${e.message ?: "error"}", force = true)
            }

            if (host.playlistsNotEmpty()) {
                progress("Matching…", force = true)
                host.rematchAll()
                host.setTransientStatus(
                    if (partial) {
                        "Folder scan done · ${cleaned.size} file(s) · matches refreshed"
                    } else {
                        "Indexed ${cleaned.size} file(s) · matches refreshed"
                    },
                    8_000L,
                )
            } else {
                host.setTransientStatus(
                    if (partial) {
                        "Indexed ${cleaned.size} file(s) · folder scan kept the rest"
                    } else {
                        "Indexed ${cleaned.size} file(s)"
                    },
                    8_000L,
                )
            }
        } catch (e: CancellationException) {
            host.setStatus(null)
            throw e
        } catch (e: Exception) {
            // Never leave a frozen “Indexing N…” line after a post-scan failure.
            host.setTransientStatus(
                "Scan finished with errors: ${e.message ?: e::class.simpleName}",
                10_000L,
            )
        }
    }

    companion object {
        /**
         * Sidecar enrich for **newly indexed files only** (user 2026-12-14).
         * Scan passes tracks whose `fileIdentity` was not in the prior index;
         * each parent `slotify-metadata.json` is read once and matching song
         * entries are merged into `track_metadata` via [importSidecarSong].
         *
         * Existing library rows are **not** re-read (SQL stays authoritative —
         * rule 44). Full disaster recovery remains Settings → T16 restore.
         */
        fun importSidecarsImpl(
            metadataStore: MetadataStore,
            tracks: List<LocalTrack>,
            progress: (String) -> Unit,
        ) {
            if (tracks.isEmpty()) return
            val byDir = HashMap<String, MutableList<LocalTrack>>()
            for (t in tracks) {
                val parent = File(t.filePath).parent ?: continue
                byDir.getOrPut(parent) { mutableListOf() }.add(t)
            }
            if (byDir.isEmpty()) return
            var imported = 0
            var matched = 0
            var dirsDone = 0
            val totalDirs = byDir.size
            for ((dirPath, list) in byDir) {
                dirsDone++
                if (dirsDone == 1 || dirsDone == totalDirs || dirsDone % 10 == 0) {
                    progress("Sidecar enrich $dirsDone/$totalDirs folder(s)…")
                }
                val dir = File(dirPath)
                if (!dir.isDirectory) continue
                val sidecar = runCatching {
                    com.slotify.app.metadata.readDirectorySidecar(dir)
                }.getOrNull() ?: continue
                for (t in list) {
                    val song = sidecar.songs[File(t.filePath).name] ?: continue
                    matched++
                    runCatching {
                        val key = canonicalTrackKey(t.filePath)
                        if (metadataStore.importSidecarSong(key, song)) imported++
                    }
                }
            }
            progress(
                "Sidecar enrich: $imported updated · $matched matched · " +
                    "${tracks.size} new file(s)",
            )
        }

        fun fingerprintAllImpl(
            fingerprintsStore: FingerprintsStore,
            tracks: List<LocalTrack>,
            progress: (String) -> Unit,
        ) {
            val total = tracks.size
            progress("Fingerprinting 0/$total…")
            fingerprintsStore.beginBatch()
            try {
                tracks.forEachIndexed { i, t ->
                    if (i % 25 == 0 || i == tracks.lastIndex) {
                        progress("Fingerprinting ${i + 1}/$total…")
                    }
                    fingerprintsStore.ensure(t.filePath, TrackTags.from(t))
                }
            } finally {
                fingerprintsStore.endBatch()
            }
        }
    }
}
