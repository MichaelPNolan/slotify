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
 * **Rule 26 (hard):** file tags / filename / remote seed may write JSON artist
 * **only when the durable row has no usable artist yet** (first import /
 * first download — no JSON metadata). Tags **never** overwrite a non-blank
 * stored artist — not on scan, not on reboot, not when tags change later.
 * A changed tag is not a “new track”; the user edits JSON or clears it.
 */
fun canSeedArtistFromTags(storedArtist: String?): Boolean =
    knownArtistName(storedArtist) == null

/**
 * Artist for metadata/art queries before a fetch:
 * stored/edited → **playlist row** (usually right) → file tags → empty.
 * Never hands `"Unknown artist"` to providers when a real name exists.
 * Query-only — does not write JSON.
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
