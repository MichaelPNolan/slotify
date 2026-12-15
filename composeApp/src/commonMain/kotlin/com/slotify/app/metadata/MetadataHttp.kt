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
/**
 * Transient transport failure (429 / 5xx / timeout) — **not** “artist missing”.
 * Callers must not sticky-cache these as not-found.
 */
class TransientMetadataException(message: String) : Exception(message)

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
 *
 * [MetadataPriority.User] (UI button presses) yields no queue jump past an
 * in-flight HTTP call, but **blocks new Background work** until the user
 * request finishes so auto-fetch cannot starve the foreground.
 */
enum class MetadataPriority {
    /** Explicit UI action (Find other bio, Find photo, Look up…). */
    User,
    /** Auto-fetch, scroll settle, track enrich, album art, etc. */
    Background,
}

class MetadataRateLimiter(
    private val intervalMs: Long,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    private val mutex = Mutex()
    private var lastRequestTime = 0L
    private var userPending = 0

    suspend fun <T> execute(
        priority: MetadataPriority = MetadataPriority.Background,
        block: suspend () -> T,
    ): T {
        if (priority == MetadataPriority.User) {
            userPending++
            try {
                return runRequest(block)
            } finally {
                userPending--
            }
        }
        // Background: wait while any user request is queued or running.
        while (userPending > 0) {
            delay(50)
        }
        return runRequest(block)
    }

    private suspend fun <T> runRequest(block: suspend () -> T): T = mutex.withLock {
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
 * Process-wide Wikipedia host limiter — every [WikipediaMetadataProvider]
 * instance shares one 100ms spacing so artist browse + track enrich cannot
 * open two independent queues against en.wikipedia.org.
 */
val WikipediaHostLimiter: MetadataRateLimiter = MetadataRateLimiter(100)

/**
 * GET-oriented metadata client (JSON as text). Fail-fast timeouts match the
 * façade’s existing 5s / 1-retry posture.
 */
open class MetadataHttpClient(
    private val userAgent: String,
    private val timeoutMs: Int = 5_000,
    private val maxRetries: Int = 1,
) {
    open suspend fun getText(url: String, headers: Map<String, String> = emptyMap()): MetadataHttpResult<String> {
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
