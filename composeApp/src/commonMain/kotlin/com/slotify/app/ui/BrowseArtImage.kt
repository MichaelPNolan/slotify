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
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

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

/** Memory → local file → disk cache → network. Null on failure (placeholder). */
suspend fun loadBrowseBitmap(url: String): ImageBitmap? {
    synchronized(browseBitmapCacheLock) {
        browseBitmapCache[url]?.let { return it }
    }
    return withContext(Dispatchers.IO) {
        val local = readLocalBrowseBytes(url)
        val bytes = local ?: run {
            val file = browseArtFile(url)
            if (file.isFile && file.length() > 0L) {
                runCatching { file.readBytes() }.getOrNull()
            } else {
                runCatching {
                    createHttpClient().get(url).body<ByteArray>().also { raw ->
                        if (raw.isNotEmpty()) {
                            file.parentFile?.mkdirs()
                            file.writeBytes(raw)
                            // Keep new downloads ≤50KB (Android; desktop no-op).
                            runCatching {
                                com.slotify.app.metadata.compressBrowseArtImage(file)
                            }
                        }
                    }
                }.getOrNull()
            }
        }
        val decoded = bytes
            ?.takeIf { it.isNotEmpty() }
            ?.let { raw -> runCatching { raw.decodeToImageBitmap() }.getOrNull() }
            // BitmapFactory can return null under the hood — Image() then NPEs on getWidth().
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
 */
@Composable
fun BrowseArtImage(
    url: String?,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    placeholder: BrowseArtPlaceholder = BrowseArtPlaceholder.Auto,
) {
    var bitmap by remember(url) { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(url) {
        bitmap = if (url.isNullOrBlank()) null else loadBrowseBitmap(url)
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
