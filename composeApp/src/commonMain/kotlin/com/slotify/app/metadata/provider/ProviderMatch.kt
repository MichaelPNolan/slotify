package com.slotify.app.metadata.provider

import com.slotify.app.metadata.searchTitle

/**
 * Light title/artist acceptance for sequential S8 providers.
 * Not the full landofoz matcher — good enough for fill-blank enrich;
 * refine when a provider shows false positives.
 */
object ProviderMatch {
    /** Case-insensitive title equality after [searchTitle] cleanup on both sides. */
    fun titleMatches(requested: String, candidate: String): Boolean {
        val a = searchTitle(requested).trim().lowercase()
        val b = searchTitle(candidate).trim().lowercase()
        if (a.isEmpty() || b.isEmpty()) return false
        if (a == b) return true
        // Containment when one side is clearly a subset (live/edition suffixes).
        return (a.length >= 4 && b.contains(a)) || (b.length >= 4 && a.contains(b))
    }

    /**
     * Artist acceptance: exact (ignore case), either contains the other (min 3 chars),
     * or all significant tokens of the shorter name appear in the longer.
     */
    fun artistMatches(requested: String, candidate: String): Boolean {
        val a = requested.trim().lowercase()
        val b = candidate.trim().lowercase()
        if (a.isEmpty() || b.isEmpty()) return false
        if (a == b) return true
        if (a.length >= 3 && b.contains(a)) return true
        if (b.length >= 3 && a.contains(b)) return true
        val ta = a.split(Regex("""[^a-z0-9]+""")).filter { it.length >= 3 }
        val tb = b.split(Regex("""[^a-z0-9]+""")).filter { it.length >= 3 }
        if (ta.isEmpty() || tb.isEmpty()) return false
        val shorter = if (ta.size <= tb.size) ta else tb
        val longer = if (ta.size <= tb.size) tb else ta
        return shorter.all { token -> longer.any { it.contains(token) || token.contains(it) } }
    }

    fun trackMatches(title: String, artist: String, candTitle: String, candArtist: String): Boolean =
        titleMatches(title, candTitle) && artistMatches(artist, candArtist)

    /** Album acceptance: title match + artist match (either may be empty). */
    fun albumMatches(
        album: String,
        artist: String,
        candAlbum: String,
        candArtist: String,
    ): Boolean {
        val titleOk = titleMatches(album, candAlbum)
        if (artist.isBlank()) return titleOk
        if (!titleOk) return false
        return artistMatches(artist, candArtist)
    }
}
