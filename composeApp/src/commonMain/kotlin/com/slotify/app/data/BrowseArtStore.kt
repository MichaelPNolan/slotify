package com.slotify.app.data

import com.slotify.app.platform.nowEpochMs
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

const val ARTIST_ART_FILE = "artist_art.json"

/** Cached remote/local image URL + optional artist prose for browse views. */
@Serializable
data class BrowseArtEntry(
    val url: String? = null,
    /** Provider that supplied [url] (e.g. "wikipedia", "wikidata", "deezer", "local"). */
    val provider: String? = null,
    /** Negative cache — a prior fetch found nothing; don’t hammer providers. */
    val notFound: Boolean = false,
    val fetchedAtEpochMs: Long = 0L,
    /** Artist bio / summary (Library artist detail). */
    val bio: String? = null,
    val bioSource: String? = null,
    /** Prior bio lookup found nothing. */
    val bioNotFound: Boolean = false,
)

@Serializable
data class BrowseArtDocument(
    /** Normalized artist name → entry. */
    val artists: Map<String, BrowseArtEntry> = emptyMap(),
    /** `"artist␟album"` (normalized) → entry. */
    val albums: Map<String, BrowseArtEntry> = emptyMap(),
)

/**
 * App-private `artist_art.json` — artist photos/bios + album covers for the
 * Library Artist/Album browse views (not per-track TrackMetadata art).
 */
class BrowseArtStore(
    private val read: () -> String?,
    private val write: (String) -> Unit,
    private val now: () -> Long,
) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private var doc: BrowseArtDocument? = null

    fun load(): BrowseArtDocument {
        doc?.let { return it }
        val parsed = read()?.let { text ->
            runCatching { json.decodeFromString<BrowseArtDocument>(text) }.getOrNull()
        } ?: BrowseArtDocument()
        doc = parsed
        return parsed
    }

    fun artist(name: String): BrowseArtEntry? = load().artists[normalizeArtist(name)]

    fun album(artist: String, album: String): BrowseArtEntry? =
        load().albums[albumKey(artist, album)]

    fun putArtist(name: String, entry: BrowseArtEntry): BrowseArtEntry {
        val stored = stamp(entry)
        val d = load()
        doc = d.copy(artists = d.artists + (normalizeArtist(name) to stored))
        persist()
        return stored
    }

    /** Move photo/bio from one artist name to another (rename). */
    fun moveArtist(from: String, to: String) {
        val fromKey = normalizeArtist(from)
        val toKey = normalizeArtist(to)
        if (fromKey == toKey || toKey.isEmpty()) return
        val d = load()
        val entry = d.artists[fromKey] ?: return
        doc = d.copy(artists = (d.artists - fromKey) + (toKey to entry))
        persist()
    }

    fun putAlbum(artist: String, album: String, entry: BrowseArtEntry): BrowseArtEntry {
        val stored = stamp(entry)
        val d = load()
        doc = d.copy(albums = d.albums + (albumKey(artist, album) to stored))
        persist()
        return stored
    }

    private fun stamp(entry: BrowseArtEntry): BrowseArtEntry =
        if (entry.fetchedAtEpochMs > 0) entry
        else entry.copy(fetchedAtEpochMs = now())

    private fun persist() {
        val d = load()
        runCatching { write(json.encodeToString(BrowseArtDocument.serializer(), d)) }
    }

    companion object {
        fun normalizeArtist(name: String): String = name.trim().lowercase()

        fun albumKey(artist: String, album: String): String =
            normalizeArtist(artist) + "␟" + album.trim().lowercase()
    }
}

/** Production store bound to [AppFiles] (`artist_art.json`). */
fun appBrowseArtStore(): BrowseArtStore = BrowseArtStore(
    read = { AppFiles.readTextOrNull(ARTIST_ART_FILE) },
    write = { AppFiles.writeText(ARTIST_ART_FILE, it) },
    now = { nowEpochMs() },
)

/**
 * True when [url] is a real image URL worth showing.
 * Rejects blank, Last.fm’s default-avatar placeholders (no file extension,
 * or the well-known empty/default paths), and non-http(s) junk.
 */
fun isUsableArtistPhotoUrl(url: String?): Boolean {
    val u = url?.trim() ?: return false
    if (u.length < 16) return false
    if (!u.startsWith("http://") && !u.startsWith("https://")) return false
    val path = u.substringAfter("://", "").substringAfter('/').substringBefore('?')
    if (path.isEmpty()) return false
    // Last.fm default avatars: `/i/u/…` with no image extension (or 1×1 png).
    if ("last.fm" in u || "lastfm" in u || "freets" in u || "akamaized" in u) {
        val file = path.substringAfterLast('/')
        val hasExt = file.contains('.') &&
            file.substringAfterLast('.', "").lowercase() in setOf("jpg", "jpeg", "png", "webp", "gif")
        if (!hasExt) return false
        // Known Last.fm placeholder hash used on empty artist pages.
        if (file.startsWith("2a96cbd8b46e442fc41c2b86b821562f")) return false
    }
    return true
}

/**
 * Album cover URL for browse views: http(s) images (same rules as artist
 * photos) **or** local `file://` art imported from sidecars/embedded bytes.
 */
fun isUsableAlbumArtUrl(url: String?): Boolean {
    val u = url?.trim() ?: return false
    if (u.startsWith("file://") || u.startsWith("file:")) {
        val path = u.removePrefix("file://").removePrefix("file:")
        return path.isNotBlank()
    }
    return isUsableArtistPhotoUrl(u)
}
