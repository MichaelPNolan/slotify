package com.slotify.app.data

import com.slotify.app.platform.nowEpochMs
import kotlinx.serialization.Serializable

/** Artist photos/bios only (Library artist browse). */
const val ARTISTS_FILE = "artists.json"

/** Album covers only (Library album browse), keyed like song artist/album tags. */
const val ALBUMS_FILE = "albums.json"

/** Legacy combined file — migrated once into [ARTISTS_FILE] + [ALBUMS_FILE]. */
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
    /**
     * Bio sources already tried this cycle (e.g. `lastfm`, `wikipedia`).
     * Force “Find bio” skips these and tries the next untried provider;
     * when the list covers every source it resets and starts over.
     */
    val bioTriedSources: List<String> = emptyList(),
    /**
     * Song keys (Matcher.trackKey / `lib:` path) that belong to this artist
     * or album — filled from the library when art is stored so the browse
     * file can resolve tracks without re-scanning every row.
     */
    val trackKeys: List<String> = emptyList(),
)

@Serializable
data class ArtistsDocument(
    /** Normalized artist name → entry. */
    val artists: Map<String, BrowseArtEntry> = emptyMap(),
)

@Serializable
data class AlbumsDocument(
    /** `"artist␟album"` (normalized) → entry. */
    val albums: Map<String, BrowseArtEntry> = emptyMap(),
)

/** Legacy single-file shape (artists + albums together). */
@Serializable
data class LegacyBrowseArtDocument(
    val artists: Map<String, BrowseArtEntry> = emptyMap(),
    val albums: Map<String, BrowseArtEntry> = emptyMap(),
)

/**
 * App-private browse art — **split files**:
 * - `artists.json` — artist photo/bio
 * - `albums.json` — album cover
 *
 * Each side loads only when asked (artist photo no longer parses album art).
 * Migrates once from legacy `artist_art.json`. Song keys on each entry
 * reference the library/playlist track keys for that artist or album.
 */
class BrowseArtStore(
    private val readArtists: () -> String?,
    private val writeArtists: (String) -> Unit,
    private val readAlbums: () -> String?,
    private val writeAlbums: (String) -> Unit,
    private val readLegacy: () -> String? = { null },
    private val writeLegacy: (String) -> Unit = {},
    private val now: () -> Long,
) {
    private val json = AppJson
    private var artistsDoc: ArtistsDocument? = null
    private var albumsDoc: AlbumsDocument? = null
    private var migrated = false

    private fun loadArtists(): ArtistsDocument {
        artistsDoc?.let { return it }
        migrateLegacyIfNeeded()
        val parsed = readArtists()?.let { text ->
            runCatching { json.decodeFromString<ArtistsDocument>(text) }.getOrNull()
        } ?: ArtistsDocument()
        artistsDoc = parsed
        return parsed
    }

    private fun loadAlbums(): AlbumsDocument {
        albumsDoc?.let { return it }
        migrateLegacyIfNeeded()
        val parsed = readAlbums()?.let { text ->
            runCatching { json.decodeFromString<AlbumsDocument>(text) }.getOrNull()
        } ?: AlbumsDocument()
        albumsDoc = parsed
        return parsed
    }

    /** One-time split of `artist_art.json` → `artists.json` + `albums.json`. */
    private fun migrateLegacyIfNeeded() {
        if (migrated) return
        migrated = true
        val legacyText = runCatching { readLegacy() }.getOrNull() ?: return
        if (legacyText.isBlank()) return
        val legacy = runCatching {
            json.decodeFromString<LegacyBrowseArtDocument>(legacyText)
        }.getOrNull() ?: return
        if (artistsDoc == null && legacy.artists.isNotEmpty()) {
            artistsDoc = ArtistsDocument(legacy.artists)
            runCatching {
                writeArtists(json.encodeToString(ArtistsDocument.serializer(), artistsDoc!!))
            }
        }
        if (albumsDoc == null && legacy.albums.isNotEmpty()) {
            albumsDoc = AlbumsDocument(legacy.albums)
            runCatching {
                writeAlbums(json.encodeToString(AlbumsDocument.serializer(), albumsDoc!!))
            }
        }
        // Leave the legacy file in place as a backup; next successful write
        // of both sides makes it redundant (safe to delete later).
    }

    fun artist(name: String): BrowseArtEntry? = loadArtists().artists[normalizeArtist(name)]

    fun album(artist: String, album: String): BrowseArtEntry? =
        loadAlbums().albums[albumKey(artist, album)]

    fun putArtist(name: String, entry: BrowseArtEntry, trackKeys: List<String> = emptyList()): BrowseArtEntry {
        val d = loadArtists()
        val prev = d.artists[normalizeArtist(name)]
        val keys = when {
            trackKeys.isNotEmpty() -> trackKeys.distinct()
            else -> prev?.trackKeys ?: emptyList()
        }
        val stamped = stamp(
            if (prev != null) entry.copy(
                // Keep negative-cache flags the new write didn’t override meaningfully.
                bio = entry.bio ?: prev.bio,
                bioSource = entry.bioSource ?: prev.bioSource,
                trackKeys = keys,
            ) else entry.copy(trackKeys = keys),
            keys,
        )
        artistsDoc = d.copy(artists = d.artists + (normalizeArtist(name) to stamped))
        persistArtists()
        return stamped
    }

    /** Move photo/bio from one artist name to another (rename). */
    fun moveArtist(from: String, to: String) {
        val fromKey = normalizeArtist(from)
        val toKey = normalizeArtist(to)
        if (fromKey == toKey || toKey.isEmpty()) return
        val d = loadArtists()
        val entry = d.artists[fromKey] ?: return
        artistsDoc = d.copy(artists = (d.artists - fromKey) + (toKey to entry))
        persistArtists()
    }

    fun putAlbum(
        artist: String,
        album: String,
        entry: BrowseArtEntry,
        trackKeys: List<String> = emptyList(),
    ): BrowseArtEntry {
        val d = loadAlbums()
        val key = albumKey(artist, album)
        val prev = d.albums[key]
        val keys = when {
            trackKeys.isNotEmpty() -> trackKeys.distinct()
            else -> prev?.trackKeys ?: emptyList()
        }
        val stamped = stamp(entry.copy(trackKeys = keys), keys)
        albumsDoc = d.copy(albums = d.albums + (key to stamped))
        persistAlbums()
        return stamped
    }

    private fun stamp(entry: BrowseArtEntry, trackKeys: List<String>): BrowseArtEntry {
        val stamped = if (entry.fetchedAtEpochMs > 0) entry
        else entry.copy(fetchedAtEpochMs = now())
        // Keep existing keys if the caller didn’t pass a new list.
        return if (trackKeys.isEmpty()) stamped
        else stamped.copy(trackKeys = trackKeys.distinct())
    }

    private fun persistArtists() {
        val d = loadArtists()
        runCatching { writeArtists(json.encodeToString(ArtistsDocument.serializer(), d)) }
    }

    private fun persistAlbums() {
        val d = loadAlbums()
        runCatching { writeAlbums(json.encodeToString(AlbumsDocument.serializer(), d)) }
    }

    companion object {
        fun normalizeArtist(name: String): String = name.trim().lowercase()

        fun albumKey(artist: String, album: String): String =
            normalizeArtist(artist) + "␟" + album.trim().lowercase()
    }
}

/**
 * Production store: `artists.json` + `albums.json` under AppFiles, with
 * one-time migration from legacy `artist_art.json`.
 */
fun appBrowseArtStore(): BrowseArtStore = BrowseArtStore(
    readArtists = { AppFiles.readTextOrNull(ARTISTS_FILE) },
    writeArtists = { AppFiles.writeText(ARTISTS_FILE, it) },
    readAlbums = { AppFiles.readTextOrNull(ALBUMS_FILE) },
    writeAlbums = { AppFiles.writeText(ALBUMS_FILE, it) },
    readLegacy = { AppFiles.readTextOrNull(ARTIST_ART_FILE) },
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
