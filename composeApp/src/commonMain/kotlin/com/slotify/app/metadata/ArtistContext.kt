package com.slotify.app.metadata

/**
 * Blank and the UI placeholder are not usable provider-query artists.
 * A real name (playlist row / file tag / manual edit) always wins over them.
 */
fun knownArtistName(raw: String?): String? {
    val t = raw?.trim().orEmpty()
    if (t.isEmpty()) return null
    if (t.equals("Unknown artist", ignoreCase = true)) return null
    return t
}

/**
 * Artist for metadata/art queries before a fetch:
 * stored/edited → **playlist row** (usually right) → file tags → empty.
 * Never hands `"Unknown artist"` to providers when a real name exists.
 */
fun resolveArtistContext(
    storedArtist: String?,
    remoteArtistNames: String?,
    fileArtist: String?,
): String =
    knownArtistName(storedArtist)
        ?: knownArtistName(remoteArtistNames)
        ?: knownArtistName(fileArtist)
        ?: ""
