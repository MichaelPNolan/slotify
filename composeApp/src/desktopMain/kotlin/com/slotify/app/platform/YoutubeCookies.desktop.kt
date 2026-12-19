package com.slotify.app.platform

import java.awt.FileDialog
import java.awt.Frame
import java.io.File
import javax.swing.SwingUtilities

/**
 * Desktop cookies.txt: AWT picker or paste → copy into `~/.local/share/slotify/secrets/`
 * (same private-store idea as Android). System `yt-dlp` gets `--cookies <path>`
 * when configured. Unrelated to Floorp Spotify `sp_dc`.
 */
actual fun pickYoutubeCookiesFile(): String? {
    var chosen: String? = null
    val runnable = Runnable {
        val dialog = FileDialog(null as Frame?, "Import YouTube cookies.txt", FileDialog.LOAD)
        dialog.isMultipleMode = false
        dialog.setFilenameFilter { _, name ->
            name.endsWith(".txt", ignoreCase = true) || name.equals("cookies", true)
        }
        dialog.isVisible = true
        val file = dialog.file ?: return@Runnable
        val dir = dialog.directory ?: return@Runnable
        chosen = File(dir, file).absolutePath
    }
    if (SwingUtilities.isEventDispatchThread()) runnable.run()
    else SwingUtilities.invokeAndWait(runnable)
    return chosen
}

actual fun supportsYoutubeCookiesBrowser(): Boolean = false

private fun desktopSecretsDir(): File {
    val home = System.getProperty("user.home") ?: "."
    return File(home, ".local/share/slotify/secrets").apply { mkdirs() }
}

private fun desktopCookiesFile(): File = File(desktopSecretsDir(), "youtube_cookies.txt")
private fun desktopCookiesModeFile(): File = File(desktopSecretsDir(), "youtube_cookies.mode")
private fun desktopCookiesUaFile(): File = File(desktopSecretsDir(), "youtube_cookies.ua")

private fun writeDesktopCookiesStore(body: String): YoutubeCookiesImport {
    return runCatching {
        val dest = desktopCookiesFile()
        dest.parentFile?.mkdirs()
        val tmp = File(dest.parentFile, "youtube_cookies.txt.tmp")
        tmp.writeText(body, Charsets.UTF_8)
        if (!tmp.renameTo(dest)) {
            dest.writeText(body, Charsets.UTF_8)
            tmp.delete()
        }
        desktopCookiesModeFile().writeText("file", Charsets.UTF_8)
        desktopCookiesUaFile().delete()
        if (!dest.isFile || dest.length() == 0L) {
            YoutubeCookiesImport.Failed("Could not save private copy")
        } else {
            YoutubeCookiesImport.Ok(dest.length())
        }
    }.getOrElse { e ->
        YoutubeCookiesImport.Failed("Save failed: ${e.message}")
    }
}

actual fun youtubeCookiesPathOrNull(): String? {
    val f = desktopCookiesFile()
    return if (f.isFile && f.canRead() && f.length() > 0L) f.absolutePath else null
}

actual fun youtubeCookiesMode(): YoutubeCookiesSourceMode =
    if (youtubeCookiesPathOrNull() != null) YoutubeCookiesSourceMode.ImportedFile
    else YoutubeCookiesSourceMode.None

actual fun youtubeCookiesUserAgentOrNull(): String? = null

actual fun clearYoutubeCookies() {
    runCatching { desktopCookiesFile().delete() }
    runCatching { desktopCookiesModeFile().delete() }
    runCatching { desktopCookiesUaFile().delete() }
}

actual fun importYoutubeCookies(source: String): YoutubeCookiesImport {
    if (source.isBlank()) return YoutubeCookiesImport.Cancelled
    val src = File(source.removePrefix("file://"))
    if (!src.isFile) return YoutubeCookiesImport.Failed("File not found")
    val bytes = runCatching { src.readBytes() }
        .getOrElse { e -> return YoutubeCookiesImport.Failed("Read failed: ${e.message}") }
    if (bytes.isEmpty()) return YoutubeCookiesImport.Failed("File is empty")
    val body = runCatching { bytes.toString(Charsets.UTF_8) }.getOrNull()
        ?: return YoutubeCookiesImport.Failed("Not text")
    if (!looksLikeNetscapeCookies(body)) {
        return YoutubeCookiesImport.Failed("Not a Netscape cookies.txt")
    }
    return writeDesktopCookiesStore(body)
}

actual fun importYoutubeCookiesText(body: String): YoutubeCookiesImport {
    if (body.isBlank()) return YoutubeCookiesImport.Failed("Pasted cookies text is empty")
    if (!looksLikeNetscapeCookies(body)) {
        return YoutubeCookiesImport.Failed("Not a Netscape cookies.txt")
    }
    return writeDesktopCookiesStore(body)
}

actual fun saveYoutubeCookiesFromBrowser(
    netscapeBody: String,
    userAgent: String,
): YoutubeCookiesImport = YoutubeCookiesImport.Failed("In-app browser popup is only available on Android")
