package com.slotify.app.platform

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.webkit.CookieManager
import com.slotify.app.data.androidAppContext
import java.io.File

/**
 * YouTube cookies.txt — private copy under `filesDir/secrets/` (never public
 * storage, never logged). Unrelated to Spotify Floorp `sp_dc` (`BrowserSession`).
 */
internal var youtubeCookiesPicker: (() -> String?)? = null

actual fun pickYoutubeCookiesFile(): String? = youtubeCookiesPicker?.invoke()

actual fun supportsYoutubeCookiesBrowser(): Boolean = true

private fun secretsDir(ctx: Context): File =
    File(ctx.filesDir, "secrets").apply { mkdirs() }

private fun cookiesFile(ctx: Context): File =
    File(secretsDir(ctx), "youtube_cookies.txt")

private fun cookiesModeFile(ctx: Context): File =
    File(secretsDir(ctx), "youtube_cookies.mode")

private fun cookiesUaFile(ctx: Context): File =
    File(secretsDir(ctx), "youtube_cookies.ua")

private fun writePrivateTextAtomic(dest: File, body: String) {
    dest.parentFile?.mkdirs()
    val tmp = File(dest.parentFile, "${dest.name}.tmp")
    tmp.writeText(body, Charsets.UTF_8)
    if (!tmp.renameTo(dest)) {
        dest.writeText(body, Charsets.UTF_8)
        tmp.delete()
    }
    runCatching {
        dest.setReadable(false, false)
        dest.setReadable(true, true)
        dest.setWritable(false, false)
        dest.setWritable(true, true)
    }
}

private fun writeCookiesStore(
    ctx: Context,
    body: String,
    mode: YoutubeCookiesSourceMode,
    userAgent: String?,
): YoutubeCookiesImport {
    return runCatching {
        val dest = cookiesFile(ctx)
        writePrivateTextAtomic(dest, body)
        writePrivateTextAtomic(
            cookiesModeFile(ctx),
            if (mode == YoutubeCookiesSourceMode.BrowserSession) "browser" else "file",
        )
        val uaFile = cookiesUaFile(ctx)
        val cleanUa = userAgent?.trim().orEmpty()
        if (mode == YoutubeCookiesSourceMode.BrowserSession && cleanUa.isNotEmpty()) {
            writePrivateTextAtomic(uaFile, cleanUa)
        } else {
            uaFile.delete()
        }
        if (!dest.isFile || dest.length() == 0L) {
            YoutubeCookiesImport.Failed("Could not save private copy")
        } else {
            YoutubeCookiesImport.Ok(dest.length())
        }
    }.getOrElse { e ->
        YoutubeCookiesImport.Failed("Save failed: ${e.message ?: e::class.java.simpleName}")
    }
}

actual fun youtubeCookiesPathOrNull(): String? {
    val ctx = androidAppContext ?: return null
    val f = cookiesFile(ctx)
    return if (f.isFile && f.canRead() && f.length() > 0L) f.absolutePath else null
}

actual fun youtubeCookiesMode(): YoutubeCookiesSourceMode {
    if (youtubeCookiesPathOrNull() == null) return YoutubeCookiesSourceMode.None
    val ctx = androidAppContext ?: return YoutubeCookiesSourceMode.None
    val raw = runCatching { cookiesModeFile(ctx).readText().trim().lowercase() }.getOrDefault("")
    return when (raw) {
        "browser" -> YoutubeCookiesSourceMode.BrowserSession
        else -> YoutubeCookiesSourceMode.ImportedFile
    }
}

actual fun youtubeCookiesUserAgentOrNull(): String? {
    if (youtubeCookiesMode() != YoutubeCookiesSourceMode.BrowserSession) return null
    val ctx = androidAppContext ?: return null
    val ua = runCatching { cookiesUaFile(ctx).readText().trim() }.getOrDefault("")
    return ua.takeIf { it.isNotEmpty() }
}

actual fun clearYoutubeCookies() {
    val ctx = androidAppContext ?: return
    runCatching { cookiesFile(ctx).delete() }
    runCatching { cookiesModeFile(ctx).delete() }
    runCatching { cookiesUaFile(ctx).delete() }
    runCatching {
        CookieManager.getInstance().apply {
            removeAllCookies(null)
            flush()
        }
    }
}

actual fun importYoutubeCookies(source: String): YoutubeCookiesImport {
    val ctx = androidAppContext
        ?: return YoutubeCookiesImport.Failed("App context not ready")
    if (source.isBlank()) return YoutubeCookiesImport.Cancelled

    val bytes = runCatching {
        when {
            source.startsWith("content://") -> {
                val uri = Uri.parse(source)
                // Persist read so re-import/replace works after process death.
                runCatching {
                    ctx.contentResolver.takePersistableUriPermission(
                        uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION,
                    )
                }
                ctx.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    ?: return YoutubeCookiesImport.Failed("Cannot read selected file")
            }
            else -> {
                val f = File(source.removePrefix("file://"))
                if (!f.isFile) return YoutubeCookiesImport.Failed("File not found")
                f.readBytes()
            }
        }
    }.getOrElse { e ->
        return YoutubeCookiesImport.Failed("Read failed: ${e.message ?: e::class.java.simpleName}")
    }

    if (bytes.isEmpty()) return YoutubeCookiesImport.Failed("File is empty")
    val body = runCatching { bytes.toString(Charsets.UTF_8) }.getOrNull()
        ?: return YoutubeCookiesImport.Failed("Not text")
    if (!looksLikeNetscapeCookies(body)) {
        return YoutubeCookiesImport.Failed(
            "Not a Netscape cookies.txt (export cookies from your browser as “cookies.txt”)",
        )
    }

    return writeCookiesStore(
        ctx = ctx,
        body = body,
        mode = YoutubeCookiesSourceMode.ImportedFile,
        userAgent = null,
    )
}

actual fun importYoutubeCookiesText(body: String): YoutubeCookiesImport {
    val ctx = androidAppContext
        ?: return YoutubeCookiesImport.Failed("App context not ready")
    if (body.isBlank()) return YoutubeCookiesImport.Failed("Pasted cookies text is empty")
    if (!looksLikeNetscapeCookies(body)) {
        return YoutubeCookiesImport.Failed(
            "Not a Netscape cookies.txt (must include Netscape header or tab-separated domain rows)",
        )
    }
    return writeCookiesStore(
        ctx = ctx,
        body = body,
        mode = YoutubeCookiesSourceMode.ImportedFile,
        userAgent = null,
    )
}

actual fun saveYoutubeCookiesFromBrowser(
    netscapeBody: String,
    userAgent: String,
): YoutubeCookiesImport {
    val ctx = androidAppContext
        ?: return YoutubeCookiesImport.Failed("App context not ready")
    if (netscapeBody.isBlank() || !looksLikeNetscapeCookies(netscapeBody)) {
        return YoutubeCookiesImport.Failed(
            "No YouTube cookies captured yet — wait for the page to load or sign in, then tap Save.",
        )
    }
    return writeCookiesStore(
        ctx = ctx,
        body = netscapeBody,
        mode = YoutubeCookiesSourceMode.BrowserSession,
        userAgent = userAgent,
    )
}
