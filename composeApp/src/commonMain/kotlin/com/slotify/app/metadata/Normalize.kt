package com.slotify.app.metadata

import com.slotify.app.metadata.parseReleaseYear

/**
 * Field normalization for provider results (S8 M2+).
 * Pure functions — no network. Apply before merge/store/display.
 *
 * Hard rule: never clear curated non-blank title/artist (fill-blank only
 * at the write site — same as sidecar merge).
 */

/** Multi-artist / credit list joined with this stable separator (1:1 track→artist JSON). */
const val ARTIST_JOIN_SEPARATOR = "; "

/**
 * Display/track title cleanup: strip bracketed official/audio noise only.
 * Remaster wording stays (query path uses [searchTitle]).
 */
fun normalizeTitle(raw: String?): String =
    stripOfficialNoise(raw ?: "")

/**
 * One string per track. Joins multi-artist inputs with [ARTIST_JOIN_SEPARATOR],
 * trims, drops empty/`Unknown`/`Unknown artist` parts. Blank result → `""`.
 */
fun normalizeArtist(vararg parts: String?): String {
    val seen = LinkedHashSet<String>()
    for (part in parts) {
        val t = part?.trim() ?: continue
        if (t.isEmpty()) continue
        if (t.equals("Unknown", ignoreCase = true)) continue
        if (t.equals("Unknown artist", ignoreCase = true)) continue
        seen += t
    }
    return seen.joinToString(ARTIST_JOIN_SEPARATOR)
}

/** Join already-split artist names into the canonical single string. */
fun normalizeArtistList(names: List<String?>): String =
    normalizeArtist(*names.toTypedArray())

/**
 * Origin year preference: provider release date wins; then explicit year hint;
 * then disambiguation `(1995)`; then suggestion years (max = latest credit —
 * callers should pass origin first when both reissue and origin exist).
 * Returns null when nothing parseable.
 */
fun normalizeYear(
    releaseDate: String? = null,
    yearHint: Int? = null,
    disambiguation: String? = null,
    suggestionYears: List<Int> = emptyList(),
): Int? {
    parseReleaseYear(releaseDate)?.let { return it }
    yearHint?.takeIf { it in 1000..2999 }?.let { return it }
    parseThaiDisambiguationYear(disambiguation)?.let { return it }
    return suggestionYears.filter { it in 1000..2999 }.maxOrNull()
}

private val genreAlias = mapOf(
    "hip-hop" to "hip hop",
    "hip hop" to "hip hop",
    "hiphop" to "hip hop",
    "r&b" to "r&b",
    "rnb" to "r&b",
    "r and b" to "r&b",
    "electronica" to "electronic",
    "dancemusic" to "dance",
    "pop rock" to "pop rock",
    "rock pop" to "pop rock",
    "alt-rock" to "alternative rock",
    "alternativerock" to "alternative rock",
    "k-pop" to "kpop",
    "k pop" to "kpop",
    "j-pop" to "jpop",
    "j pop" to "jpop",
)

/**
 * Lowercase, alias-fold, drop empties/`unknown`, de-dupe, stable sort.
 * Keeps JSON as `List<String>`.
 */
fun normalizeGenres(raw: List<String?>): List<String> {
    val out = LinkedHashSet<String>()
    for (g in raw) {
        val t = g?.trim()?.lowercase() ?: continue
        if (t.isEmpty() || t == "unknown" || t == "none" || t == "null") continue
        out += genreAlias[t] ?: t
    }
    return out.sorted()
}

/** Album: trim only — never clear a lock/reject (write site enforces that). */
fun normalizeAlbum(raw: String?): String = raw?.trim() ?: ""

/** ISRC: trim + uppercase; blank → `""`. Light shape check only (no strict checksum). */
fun normalizeIsrc(raw: String?): String {
    val t = raw?.trim()?.uppercase() ?: return ""
    if (t.isEmpty()) return ""
    // Typical CC-XXX-YY-NNNNN (dashes optional after normalize).
    return t
}

/** Apply all field rules to a flat provider-result bag before store. */
data class NormalizedFields(
    val title: String = "",
    val artist: String = "",
    val album: String = "",
    val isrc: String = "",
    val genres: List<String> = emptyList(),
    val year: Int? = null,
    val lyrics: String? = null,
    val artworkUrl: String? = null,
)

fun normalizeFields(
    title: String? = null,
    artist: String? = null,
    artists: List<String?> = emptyList(),
    album: String? = null,
    isrc: String? = null,
    genres: List<String?> = emptyList(),
    releaseDate: String? = null,
    yearHint: Int? = null,
    disambiguation: String? = null,
    suggestionYears: List<Int> = emptyList(),
    lyrics: String? = null,
    artworkUrl: String? = null,
): NormalizedFields = NormalizedFields(
    title = normalizeTitle(title),
    artist = if (artists.isNotEmpty()) normalizeArtistList(artists) else normalizeArtist(artist),
    album = normalizeAlbum(album),
    isrc = normalizeIsrc(isrc),
    genres = normalizeGenres(genres),
    year = normalizeYear(releaseDate, yearHint, disambiguation, suggestionYears),
    lyrics = lyrics?.trim()?.takeIf { it.isNotEmpty() },
    artworkUrl = artworkUrl?.trim()?.takeIf { it.isNotEmpty() },
)
