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
