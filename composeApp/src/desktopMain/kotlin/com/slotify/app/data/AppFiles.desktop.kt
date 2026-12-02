package com.slotify.app.data

import java.io.File

private fun dataDir(): File {
    val xdg = System.getenv("XDG_DATA_HOME")?.takeIf { it.isNotBlank() }
    val base = xdg?.let { File(it) } ?: File(System.getProperty("user.home"), ".local/share")
    return File(base, "slotify").apply { mkdirs() }
}

actual object AppFiles {
    actual fun readTextOrNull(name: String): String? {
        val f = File(dataDir(), name)
        return if (f.isFile) runCatching { f.readText() }.getOrNull() else null
    }

    actual fun writeText(name: String, content: String) {
        val f = File(dataDir(), name)
        f.parentFile?.mkdirs()
        // Temp file must sit beside the target — not re-embed `name` (which
        // already contains `metadata/…` and used to create nested junk paths).
        val tmp = File(f.parentFile, f.name + ".tmp")
        tmp.writeText(content)
        if (!tmp.renameTo(f)) {
            f.writeText(content)
            tmp.delete()
        }
    }

    actual fun dataDirPath(): String = dataDir().absolutePath
}

actual fun readExternalTextOrNull(path: String): String? {
    val f = File(path)
    return if (f.isFile) runCatching { f.readText() }.getOrNull() else null
}

actual fun openExternalInputStream(path: String): java.io.InputStream? {
    val f = File(path.removePrefix("file://"))
    return if (f.isFile) runCatching { f.inputStream() }.getOrNull() else null
}

actual fun defaultLibraryRoots(): List<String> =
    listOf(File(System.getProperty("user.home"), "Music").absolutePath)

actual fun defaultSlotifyMusicDir(): String =
    File(File(System.getProperty("user.home"), "Music"), "Slotify").absolutePath

actual fun supportsSymlinkStaging(): Boolean = true
