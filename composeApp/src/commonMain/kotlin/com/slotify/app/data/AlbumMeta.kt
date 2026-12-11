package com.slotify.app.data

import kotlinx.serialization.Serializable

/**
 * Album-scoped notes / date / personnel — **not** per-track metadata.
 * Stored in app-private `album_meta.json` keyed by [albumMetaKey] (`artist|album`).
 * There is no shared Discogs↔MusicBrainz album id; source ids are recorded
 * once a release is found so later fetches can skip search.
 */
@Serializable
enum class AlbumCreditScope { ALBUM, TRACK }

@Serializable
data class AlbumCredit(
    val name: String,
    val role: String,
    val instrument: String? = null,
    val scope: AlbumCreditScope = AlbumCreditScope.ALBUM,
    /** 1-based track position when [scope] is TRACK; null for album-level. */
    val trackPosition: Int? = null,
    /** "musicbrainz" | "discogs" */
    val source: String,
    val sourceId: String = "",
    /** Original credited spelling if different from [name]. */
    val creditedAs: String? = null,
)

@Serializable
data class AlbumCompany(
    val name: String,
    val role: String,
    val source: String = "",
)

@Serializable
data class AlbumMeta(
    val key: String,
    val album: String,
    val artist: String,
    /** ISO date (YYYY-MM-DD or YYYY) — high value. */
    val released: String = "",
    /** Liner / release notes — separate from [credits]. */
    val notes: String = "",
    val credits: List<AlbumCredit> = emptyList(),
    val companies: List<AlbumCompany> = emptyList(),
    val musicbrainzReleaseId: String = "",
    val discogsReleaseId: String = "",
    val fetchedAtEpochMs: Long = 0L,
    /** True when a fetch ran and found nothing usable. */
    val emptyResult: Boolean = false,
) {
    fun hasContent(): Boolean =
        released.isNotBlank() || notes.isNotBlank() ||
            credits.isNotEmpty() || companies.isNotEmpty()
}

/** Stable album identity for this store: normalized `artist|album`. */
fun albumMetaKey(artist: String, album: String): String {
    fun norm(s: String) = s.trim().lowercase().replace(Regex("""\s+"""), " ")
    return "${norm(artist)}|${norm(album)}"
}
