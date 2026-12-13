package com.slotify.app.data

/**
 * App-private file storage (settings/playlists/library index live here).
 * Thin common wrapper — platform work is in [appFilesReadTextOrNull] etc.
 * (expect **fun**, not expect class — KT-61573 Beta without a suppress flag).
 */
object AppFiles {
    fun readTextOrNull(name: String): String? = appFilesReadTextOrNull(name)
    fun writeText(name: String, content: String): Unit = appFilesWriteText(name, content)
    fun dataDirPath(): String = appFilesDataDirPath()
}

expect fun appFilesReadTextOrNull(name: String): String?
expect fun appFilesWriteText(name: String, content: String)
expect fun appFilesDataDirPath(): String

/** Read an arbitrary filesystem path (e.g. a pasted playlist JSON file). */
expect fun readExternalTextOrNull(path: String): String?

/**
 * Open an arbitrary binary stream for reading (playlist zip).
 * Android: SAF `content://` via ContentResolver, or a real path.
 * Desktop: absolute filesystem path. Null when unreadable.
 */
expect fun openExternalInputStream(path: String): java.io.InputStream?

/** Suggested music library roots for this platform. */
expect fun defaultLibraryRoots(): List<String>

/**
 * Symlink staging (link playlist audio into Slotify for a desktop→phone copy)
 * is desktop-only — Android storage typically forbids symlinks.
 */
expect fun supportsSymlinkStaging(): Boolean

/**
 * Platform “managed” directory for files Slotify downloads/exports:
 * a subdirectory of the OS music folder (e.g. `~/Music/Slotify`).
 * Movable with the library; not a hashed store — plain named audio files.
 *
 * Layout under that root:
 * - final named audio files live at the root
 * - `downloads/` and `conversions/` are **staging only** (temp until promoted);
 *   purge manually to reclaim space
 */
expect fun defaultSlotifyMusicDir(): String

/** Staging subdirs under [defaultSlotifyMusicDir] — temp; user may purge. */
val SLOTIFY_STAGING_DIRS = listOf("downloads", "conversions")

/**
 * Write [content] to [file] via a sibling `.tmp` then rename, so a crash
 * mid-write cannot leave a truncated target. Falls back to a direct write
 * if rename fails (e.g. cross-device). Temp must sit beside the target —
 * never re-embed a `name` that already contains `metadata/…`.
 */
fun writeTextAtomic(file: java.io.File, content: String) {
    file.parentFile?.mkdirs()
    val tmp = java.io.File(file.parentFile, file.name + ".tmp")
    tmp.writeText(content)
    if (!tmp.renameTo(file)) {
        file.writeText(content)
        tmp.delete()
    }
}

/**
 * Like [writeTextAtomic] but with a **unique** temp name
 * (`name.<pid>.<nanos>.tmp`) so concurrent drains cannot clobber each other’s
 * staging file (spec §6.2 — fixes the fixed-`.tmp` race).
 */
fun writeTextAtomicUnique(file: java.io.File, content: String) {
    file.parentFile?.mkdirs()
    val pid = ProcessHandle.current().pid()
    val tmp = java.io.File(
        file.parentFile,
        "${file.name}.$pid.${System.nanoTime()}.tmp",
    )
    try {
        tmp.writeText(content)
        if (!tmp.renameTo(file)) {
            file.writeText(content)
            tmp.delete()
        }
    } catch (e: Exception) {
        tmp.delete()
        throw e
    }
}

/**
 * Directories searched for portable JSON (`playlists.json`, `manual_links.json`).
 * **Only the Music library roots** (e.g. `/sdcard/Music` on Android) — not the
 * Slotify subdirectory. App-private data is loaded separately via AppFiles.
 */
fun portableJsonSearchDirs(): List<String> =
    defaultLibraryRoots()
        .map { it.trimEnd('/') }
        .filter { it.isNotEmpty() }
        .distinct()

/** Export location for portable JSON: first Music library root. */
fun portableJsonExportDir(): String =
    portableJsonSearchDirs().firstOrNull()
        ?: defaultSlotifyMusicDir().trimEnd('/')

/** True when [path] is inside the managed Slotify root (not staging). */
fun isUnderSlotifyRoot(path: String, root: String = defaultSlotifyMusicDir()): Boolean {
    val p = path.replace('\\', '/').trimEnd('/')
    val r = root.replace('\\', '/').trimEnd('/')
    return p == r || p.startsWith("$r/")
}

/**
 * Sanitize a display name into an on-disk basename (no extension).
 * Collapses whitespace and strips path-illegal characters.
 */
fun sanitizeSlotifyBaseName(raw: String): String {
    val cleaned = raw
        .replace(Regex("""[/\\?%*:|"<>\x00-\x1f]"""), " ")
        .replace(Regex("""\s+"""), " ")
        .trim()
        .trimEnd('.')
    return cleaned.ifBlank { "track" }
}

/**
 * If [path] is a symlink, return its target (absolute, normalized);
 * otherwise return [path] unchanged. Used so the playlist UI can show the
 * original library source even when the match points at a Slotify link.
 */
fun resolveSymlinkTarget(path: String): String = try {
    val p = java.nio.file.Paths.get(path)
    if (java.nio.file.Files.isSymbolicLink(p)) {
        val link = java.nio.file.Files.readSymbolicLink(p)
        val abs = if (link.isAbsolute) link else p.parent?.resolve(link) ?: link
        abs.normalize().toString()
    } else {
        path
    }
} catch (_: Exception) {
    path
}
