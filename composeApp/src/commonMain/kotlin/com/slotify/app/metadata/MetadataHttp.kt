package com.slotify.app.metadata

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.util.zip.GZIPInputStream

/**
 * Metadata HTTP transport — **not** Spotify ktor (`com.slotify.app.net`).
 * HttpURLConnection + typed results, in the spirit of the vendored client,
 * simplified for sequential S8 fetch (D5).
 */
sealed class MetadataHttpResult<out T> {
    data class Ok<T>(val body: T, val statusCode: Int = 200) : MetadataHttpResult<T>()
    data class ClientError(val statusCode: Int, val body: String? = null) : MetadataHttpResult<Nothing>()
    data class ServerError(val statusCode: Int, val body: String? = null) : MetadataHttpResult<Nothing>()
    data class RateLimited(val retryAfterMs: Long? = null) : MetadataHttpResult<Nothing>()
    data class NetworkError(val message: String, val cause: Throwable? = null) : MetadataHttpResult<Nothing>()
}

/**
 * Minimum interval between requests to one host. Mutex held across the call so
 * same-host providers stay sequential.
 */
class MetadataRateLimiter(
    private val intervalMs: Long,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    private val mutex = Mutex()
    private var lastRequestTime = 0L

    suspend fun <T> execute(block: suspend () -> T): T = mutex.withLock {
        val elapsed = clock() - lastRequestTime
        if (elapsed < intervalMs && intervalMs > 0) {
            delay(intervalMs - elapsed)
        }
        try {
            block()
        } finally {
            lastRequestTime = clock()
        }
    }
}

/**
 * GET-oriented metadata client (JSON as text). Fail-fast timeouts match the
 * façade’s existing 5s / 1-retry posture.
 */
class MetadataHttpClient(
    private val userAgent: String,
    private val timeoutMs: Int = 5_000,
    private val maxRetries: Int = 1,
) {
    suspend fun getText(url: String, headers: Map<String, String> = emptyMap()): MetadataHttpResult<String> {
        var last: MetadataHttpResult<String> = MetadataHttpResult.NetworkError("no attempt")
        repeat((maxRetries + 1).coerceAtLeast(1)) { attempt ->
            last = getTextOnce(url, headers)
            when (last) {
                is MetadataHttpResult.Ok -> return last
                is MetadataHttpResult.ClientError -> return last
                is MetadataHttpResult.RateLimited -> {
                    if (attempt == maxRetries) return last
                    delay(last.retryAfterMs ?: 250L)
                }
                is MetadataHttpResult.ServerError -> {
                    if (attempt == maxRetries) return last
                    delay(200L * (attempt + 1))
                }
                is MetadataHttpResult.NetworkError -> {
                    if (attempt == maxRetries) return last
                    delay(200L * (attempt + 1))
                }
            }
        }
        return last
    }

    /**
     * Resolve [url] through redirects and return the **final URL** (Cover Art Archive
     * `front-1200` → archive.org). Does not download the image body.
     */
    suspend fun getFinalUrl(url: String, headers: Map<String, String> = emptyMap()): MetadataHttpResult<String> =
        withContext(Dispatchers.IO) {
            var current = url
            var hops = 0
            var result: MetadataHttpResult<String>? = null
            while (result == null) {
                val conn = (URI(current).toURL().openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    setRequestProperty("User-Agent", userAgent)
                    headers.forEach { (k, v) -> setRequestProperty(k, v) }
                    instanceFollowRedirects = false
                    connectTimeout = timeoutMs
                    readTimeout = timeoutMs
                }
                try {
                    val code = conn.responseCode
                    when {
                        code == 429 -> result = MetadataHttpResult.RateLimited(
                            conn.getHeaderField("Retry-After")?.toLongOrNull()?.let { it * 1000 },
                        )
                        code in 301..303 || code == 307 || code == 308 -> {
                            val location = conn.getHeaderField("Location")
                            if (location == null) {
                                result = MetadataHttpResult.ClientError(code, "redirect without Location")
                            } else {
                                hops++
                                if (hops > 20) {
                                    result = MetadataHttpResult.NetworkError("too many redirects from $url")
                                } else {
                                    current = conn.url.toURI().resolve(location).toString()
                                }
                            }
                        }
                        code in 200..299 -> result = MetadataHttpResult.Ok(conn.url.toString(), code)
                        code in 400..499 -> result = MetadataHttpResult.ClientError(code, conn.errorText())
                        else -> result = MetadataHttpResult.ServerError(code, conn.errorText())
                    }
                } catch (e: IOException) {
                    result = MetadataHttpResult.NetworkError(e.message ?: "IO error", e)
                } catch (e: Exception) {
                    result = MetadataHttpResult.NetworkError(e.message ?: "error", e)
                } finally {
                    conn.disconnect()
                }
            }
            // while (result == null) only exits once a terminal result is set.
            result
        }

    /** Follow redirects (GET only), like the vendored client’s bounded hop loop. */
    private suspend fun getTextOnce(
        url: String,
        headers: Map<String, String>,
    ): MetadataHttpResult<String> = withContext(Dispatchers.IO) {
        var current = url
        var hops = 0
        var result: MetadataHttpResult<String>? = null
        while (result == null) {
            val conn = (URI(current).toURL().openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                setRequestProperty("User-Agent", userAgent)
                setRequestProperty("Accept", "application/json")
                setRequestProperty("Accept-Encoding", "gzip")
                headers.forEach { (k, v) -> setRequestProperty(k, v) }
                instanceFollowRedirects = false
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
            }
            try {
                val code = conn.responseCode
                when {
                    code == 429 -> result = MetadataHttpResult.RateLimited(
                        conn.getHeaderField("Retry-After")?.toLongOrNull()?.let { it * 1000 },
                    )
                    code in 301..303 || code == 307 || code == 308 -> {
                        val location: String? = conn.getHeaderField("Location")
                        if (location == null) {
                            result = MetadataHttpResult.ClientError(code, "redirect without Location")
                        } else {
                            hops++
                            if (hops > 20) {
                                result = MetadataHttpResult.NetworkError("too many redirects from $url")
                            } else {
                                current = conn.url.toURI().resolve(location).toString()
                            }
                        }
                    }
                    code in 200..299 -> result = MetadataHttpResult.Ok(conn.streamText(), code)
                    code in 400..499 -> result = MetadataHttpResult.ClientError(code, conn.errorText())
                    else -> result = MetadataHttpResult.ServerError(code, conn.errorText())
                }
            } catch (e: IOException) {
                result = MetadataHttpResult.NetworkError(e.message ?: "IO error", e)
            } catch (e: Exception) {
                result = MetadataHttpResult.NetworkError(e.message ?: "error", e)
            } finally {
                conn.disconnect()
            }
        }
        // while (result == null) only exits once a terminal result is set.
        result
    }

    private fun HttpURLConnection.streamText(): String {
        val stream = inputStream
        val decoded = if (contentEncoding.equals("gzip", ignoreCase = true)) {
            GZIPInputStream(stream)
        } else {
            stream
        }
        return decoded.bufferedReader().use { it.readText() }
    }

    private fun HttpURLConnection.errorText(): String? =
        try {
            errorStream?.bufferedReader()?.use { it.readText() }
        } catch (_: IOException) {
            null
        }
}

/** Percent-encode a query value (application/x-www-form-urlencoded safe). */
fun encodeQueryValue(raw: String): String {
    val bytes = raw.toByteArray(Charsets.UTF_8)
    val sb = StringBuilder(bytes.size * 2)
    for (b in bytes) {
        val c = b.toInt().toChar()
        val ok = c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' ||
            c == '-' || c == '_' || c == '.' || c == '~'
        if (ok) {
            sb.append(c)
        } else {
            sb.append('%')
            sb.append("%02X".format(b.toInt() and 0xFF))
        }
    }
    return sb.toString()
}
