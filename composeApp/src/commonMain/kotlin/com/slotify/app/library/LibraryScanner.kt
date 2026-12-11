package com.slotify.app.library

import com.slotify.app.model.LocalTrack
import java.io.File

/** Scans filesystem roots for audio files and reads their metadata tags. */
interface LibraryScanner {
    /**
     * Recursively scan [roots] for audio files. Suspends while doing IO.
     * [onProgress] receives human-readable status lines (called from the IO thread).
     */
    suspend fun scan(roots: List<String>, onProgress: (String) -> Unit = {}): List<LocalTrack>

    /**
     * Read tags for a single audio file (manual link / single-file index).
     * Returns null when the path is missing or not an accepted audio extension.
     */
    suspend fun readTrack(path: String): LocalTrack?
}

/** Platform scanner: jaudiotagger on desktop, MediaMetadataRetriever on Android. */
expect fun createLibraryScanner(): LibraryScanner

/**
 * Audio file extensions both platform scanners accept (user-approved list).
 * `opus` added 2026-10-27 for quality-preserving YouTube downloads
 * (stream copy, no re-encode) — user-sanctioned change.
 * `m4a` added 2026-12-01: required for a complete `/Music/backup` clone
 * (e.g. Howard Jones is all `.m4a`; Android MediaPlayer already plays m4a).
 */
val AUDIO_EXTENSIONS: Set<String> = setOf(
    "aac", "mp3", "mp4", "m4a", "flac", "wav", "aif", "aiff", "opus",
)

/**
 * AppleDouble / macOS resource-fork sidecars (`._Song.m4a`). They match the
 * audio extension but are ~4KB junk — never scan or keep them in the library.
 */
fun isAppleDoubleName(fileName: String): Boolean = fileName.startsWith("._")

/** True when [path]’s basename is an AppleDouble sidecar (`…/._track.mp3`). */
fun isAppleDoublePath(path: String): Boolean =
    isAppleDoubleName(path.substringAfterLast('/').substringAfterLast('\\'))

/**
 * Collapse library roots so the same tree is never walked twice.
 *
 * - Canonicalize each path (fixes `/sdcard/Music` vs `/storage/emulated/0/Music`).
 * - Drop duplicates and any root nested under another kept root
 *   (e.g. `Music` + `Music/Slotify` → only `Music`).
 *
 * Without this, overlapping roots index every file ~2× (“200% of actual files”).
 */
fun distinctLibraryRoots(roots: List<String>): List<String> {
    val canonical = roots
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .mapNotNull { raw -> runCatching { File(raw).canonicalFile }.getOrNull() }
        .filter { it.isDirectory }
        .distinctBy { it.absolutePath }
    val kept = mutableListOf<File>()
    // Shorter paths first so parents are kept and children dropped.
    for (dir in canonical.sortedBy { it.absolutePath.length }) {
        val nested = kept.any { parent ->
            dir.absolutePath == parent.absolutePath ||
                dir.absolutePath.startsWith(parent.absolutePath + File.separator)
        }
        if (!nested) kept.add(dir)
    }
    return kept.map { it.absolutePath }
}

/**
 * Collect unique audio files under [roots]: walk each normalized root once,
 * resolve symlinks to canonical paths, then dedupe across the whole set.
 */
fun collectAudioFiles(
    roots: List<String>,
    audioExtensions: Set<String> = AUDIO_EXTENSIONS,
    skipHidden: Boolean = true,
    /** Android: skip per-file canonicalFile (FUSE/sdcard is slow); still dedupes. */
    canonicalize: Boolean = true,
): List<File> {
    val byPath = LinkedHashMap<String, File>()
    for (root in distinctLibraryRoots(roots)) {
        val dir = File(root)
        if (!dir.isDirectory) continue
        // walkTopDown can throw SecurityException on scoped-storage subdirs
        // (e.g. after picking a SAF tree and using a raw File path) — skip.
        runCatching {
            dir.walkTopDown()
                .onEnter { entry ->
                    if (skipHidden && entry.name.startsWith(".")) return@onEnter false
                    runCatching { entry.canRead() }.getOrDefault(false)
                }
                .filter { f ->
                    f.isFile &&
                        !isAppleDoubleName(f.name) &&
                        (!skipHidden || !f.name.startsWith(".")) &&
                        f.extension.lowercase() in audioExtensions
                }
                .forEach { f ->
                    val key = if (canonicalize) {
                        runCatching { f.canonicalFile }.getOrDefault(f).absolutePath
                    } else {
                        normalizeAndroidishPath(f.absolutePath)
                    }
                    byPath.putIfAbsent(key, if (canonicalize) runCatching { f.canonicalFile }.getOrDefault(f) else f)
                }
        }
    }
    return byPath.values.toList()
}

/** Cheap path alias collapse for Android indexes (`/sdcard` ↔ `/storage/emulated/0`). */
fun normalizeAndroidishPath(path: String): String {
    val p = path.replace('\\', '/')
    return if (p.startsWith("/sdcard/")) {
        "/storage/emulated/0/" + p.removePrefix("/sdcard/")
    } else {
        p
    }
}
