package com.slotify.app.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Person
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.decodeToImageBitmap
import androidx.compose.ui.layout.ContentScale
import com.slotify.app.data.AppFiles
import com.slotify.app.net.createHttpClient
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.HttpResponse
import io.ktor.http.HttpHeaders
import io.ktor.http.isSuccess
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Wikimedia (upload.wikimedia.org / Special:FilePath) returns **403** without
 * a descriptive User-Agent — lookup APIs already send one; the image GET must
 * too or BrowseArtImage silently shows the placeholder.
 */
private const val BROWSE_ART_USER_AGENT =
    "Slotify/0.6.2 (local music player; browse art)"

/** Small LRU for browse-row bitmaps (artist/album thumbs). Guarded — load runs on IO. */
private val browseBitmapCacheLock = Any()
private val browseBitmapCache =
    object : LinkedHashMap<String, ImageBitmap>(16, 0.75f, true) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<String, ImageBitmap>,
        ): Boolean = size > 48
    }

/** True when the platform bitmap behind [ImageBitmap] is real (decode can yield a null native bitmap). */
private fun ImageBitmap.isUsable(): Boolean =
    runCatching { width > 0 && height > 0 }.getOrDefault(false)

/** Disk path for a browse image URL (content-hash under app data). */
private fun browseArtFile(url: String): File {
    val digest = runCatching {
        java.security.MessageDigest.getInstance("SHA-256")
            .digest(url.toByteArray())
            .joinToString("") { "%02x".format(it) }
            .take(40)
    }.getOrDefault(Integer.toHexString(url.hashCode()))
    return File(AppFiles.dataDirPath(), "browse_art/$digest.jpg")
}

/**
 * Human-readable cache name: `Alanis Morissette` → `Alanis_Morissette.jpg`.
 * Written **in addition to** the URL-hash file (hash stays authoritative for
 * load so a photo URL change cannot show a stale named file).
 */
private fun browseArtNamedFile(label: String): File? {
    val safe = label.trim()
        .replace(Regex("""[^\p{L}\p{N}._-]+"""), "_")
        .trim('_')
        .take(80)
    if (safe.isEmpty()) return null
    return File(AppFiles.dataDirPath(), "browse_art/$safe.jpg")
}

/**
 * Import local bytes (embedded/sidecar art) into the browse cache and return
 * a `file://` URL [BrowseArtImage] can load without a network hit.
 */
fun importLocalBrowseArt(key: String, bytes: ByteArray): String? {
    if (bytes.isEmpty()) return null
    val safe = runCatching {
        java.security.MessageDigest.getInstance("SHA-256")
            .digest(key.toByteArray())
            .joinToString("") { "%02x".format(it) }
            .take(40)
    }.getOrDefault(Integer.toHexString(key.hashCode()))
    val file = File(AppFiles.dataDirPath(), "browse_art/local-$safe.jpg")
    return runCatching {
        file.parentFile?.mkdirs()
        file.writeBytes(bytes)
        runCatching { com.slotify.app.metadata.compressBrowseArtImage(file) }
        "file://${file.absolutePath}"
    }.getOrNull()
}

private fun readLocalBrowseBytes(url: String): ByteArray? {
    val path = when {
        url.startsWith("file://") -> url.removePrefix("file://")
        url.startsWith("file:") -> url.removePrefix("file:")
        else -> return null
    }
    return runCatching {
        val f = File(path)
        if (f.isFile && f.length() > 0L) f.readBytes() else null
    }.getOrNull()
}

/** True when [bytes] decode to a non-empty bitmap (image payload, not HTML/403 body). */
private fun decodesAsImage(bytes: ByteArray): Boolean {
    if (bytes.isEmpty()) return false
    return runCatching {
        bytes.decodeToImageBitmap().isUsable()
    }.getOrDefault(false)
}

private suspend fun downloadBrowseBytes(url: String): ByteArray? = runCatching {
    val response: HttpResponse = createHttpClient().get(url) {
        header(HttpHeaders.UserAgent, BROWSE_ART_USER_AGENT)
        header(HttpHeaders.Accept, "image/*,*/*;q=0.8")
    }
    if (!response.status.isSuccess()) return null
    val raw = response.body<ByteArray>()
    // Reject HTML error pages / empty bodies so we never cache junk as .jpg.
    if (raw.isEmpty() || !decodesAsImage(raw)) return null
    raw
}.getOrNull()

/**
 * Memory → local file → disk cache → network (with UA). Null on failure
 * (placeholder icon). Corrupt/undecodable cache files are deleted and
 * re-fetched once so a prior 403 body cannot stick forever.
 *
 * [fileLabel] (artist/album name) also writes a readable
 * `browse_art/<Label>.jpg` copy next to the URL-hash file.
 */
suspend fun loadBrowseBitmap(url: String, fileLabel: String? = null): ImageBitmap? {
    synchronized(browseBitmapCacheLock) {
        browseBitmapCache[url]?.let { return it }
    }
    return withContext(Dispatchers.IO) {
        val local = readLocalBrowseBytes(url)
        var bytes: ByteArray? = local
        if (bytes == null) {
            val candidates = buildList {
                add(browseArtFile(url))
                fileLabel?.let { browseArtNamedFile(it)?.let { f -> add(f) } }
            }
            for (file in candidates) {
                if (!file.isFile || file.length() <= 0L) continue
                val cached = runCatching { file.readBytes() }.getOrNull()
                if (cached != null && decodesAsImage(cached)) {
                    bytes = cached
                    break
                }
                // Stale/corrupt cache (e.g. old 403 HTML) — drop and retry network.
                runCatching { file.delete() }
            }
            if (bytes == null) {
                val downloaded = downloadBrowseBytes(url)
                if (downloaded != null) {
                    val hashFile = browseArtFile(url)
                    hashFile.parentFile?.mkdirs()
                    runCatching { hashFile.writeBytes(downloaded) }
                    runCatching { com.slotify.app.metadata.compressBrowseArtImage(hashFile) }
                    // Readable alias: Artist.jpg / Album.jpg beside the hash file.
                    fileLabel?.let { label ->
                        browseArtNamedFile(label)?.let { named ->
                            runCatching {
                                named.parentFile?.mkdirs()
                                named.writeBytes(
                                    runCatching { hashFile.readBytes() }.getOrNull() ?: downloaded,
                                )
                                com.slotify.app.metadata.compressBrowseArtImage(named)
                            }
                        }
                    }
                    bytes = runCatching { hashFile.readBytes() }.getOrNull() ?: downloaded
                }
            }
        }
        val decoded = bytes
            ?.takeIf { it.isNotEmpty() }
            ?.let { raw -> runCatching { raw.decodeToImageBitmap() }.getOrNull() }
            ?.takeIf { it.isUsable() }
        if (decoded != null) {
            synchronized(browseBitmapCacheLock) {
                browseBitmapCache[url] = decoded
            }
        }
        decoded
    }
}

/**
 * Thumbnail for Artist/Album browse rows. [url] null → placeholder icon.
 * Re-fetches when [url] changes; concurrent calls share the memory cache.
 * [fileLabel] names the on-disk copy (`Beck.jpg`) after a successful download.
 * [ContentScale.Crop] fits any source into the given bounds — once bytes
 * decode, scaling is not the failure mode.
 */
@Composable
fun BrowseArtImage(
    url: String?,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    placeholder: BrowseArtPlaceholder = BrowseArtPlaceholder.Auto,
    fileLabel: String? = null,
) {
    var bitmap by remember(url) { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(url, fileLabel) {
        bitmap = if (url.isNullOrBlank()) {
            null
        } else {
            loadBrowseBitmap(url, fileLabel)
        }
    }
    // Snapshot + re-validate: a cached ImageBitmap can wrap a null native bitmap.
    val bmp = bitmap?.takeIf { it.isUsable() }
    if (bmp != null) {
        Image(
            bitmap = bmp,
            contentDescription = contentDescription,
            contentScale = ContentScale.Crop,
            modifier = modifier,
        )
    } else {
        Box(modifier = modifier, contentAlignment = Alignment.Center) {
            Icon(
                imageVector = when (placeholder) {
                    BrowseArtPlaceholder.Artist -> Icons.Default.Person
                    BrowseArtPlaceholder.Album,
                    BrowseArtPlaceholder.Auto,
                    -> Icons.Default.MusicNote
                },
                contentDescription = contentDescription,
                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f),
                modifier = Modifier.fillMaxSize(0.45f),
            )
        }
    }
}

enum class BrowseArtPlaceholder { Auto, Artist, Album }
