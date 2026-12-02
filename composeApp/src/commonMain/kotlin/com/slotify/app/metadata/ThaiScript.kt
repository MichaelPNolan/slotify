package com.slotify.app.metadata

/**
 * Thai script (Unicode U+0E00–U+0E7F) detection for filenames, titles, and
 * artist tags. Used to flag tracks that should prefer the Thai Music
 * Timeline metadata source.
 */
fun containsThaiScript(text: String?): Boolean {
    if (text.isNullOrEmpty()) return false
    for (ch in text) {
        val c = ch.code
        if (c in 0x0E00..0x0E7F) return true
    }
    return false
}

/** True when title, artist, album, or [pathHint] contains Thai script. */
fun looksThai(
    title: String?,
    artist: String? = null,
    album: String? = null,
    pathHint: String? = null,
): Boolean =
    containsThaiScript(title) ||
        containsThaiScript(artist) ||
        containsThaiScript(album) ||
        containsThaiScript(pathHint)

/**
 * Year embedded in Thai Music Timeline disambiguation, e.g.
 * `เพลงเก่า (1995) [Bird] https://…` → 1995. Null when absent.
 */
fun parseThaiDisambiguationYear(text: String?): Int? =
    Regex("""\((\d{4})\)""").find(text ?: "")
        ?.groupValues?.get(1)
        ?.toIntOrNull()
        ?.takeIf { it in 1000..2999 }

/**
 * Find-empty-fields / enrich routing: Thai tracks must not hit Western
 * catalogs (Last.fm, MB, Deezer, …). Use Thai Music Timeline only when a key
 * is configured; otherwise skip network entirely.
 */
fun shouldUseThaiOnlyEnrichment(isThai: Boolean, thaimusKey: String): Boolean =
    isThai && thaimusKey.isNotBlank()

/** True when the track is Thai but no TMT key — skip API calls entirely. */
fun shouldSkipThaiEnrichmentWithoutKey(isThai: Boolean, thaimusKey: String): Boolean =
    isThai && thaimusKey.isBlank()
