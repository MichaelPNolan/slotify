package com.slotify.app.metadata

/**
 * Parse a raw artist credit into individual names.
 *
 * Splits on `;` `,` and `feat`/`ft`/`featuring` (incl. bracketed
 * `(feat. X)` / `[Featuring X]` / `Feat: X`). **Does not split on `&` or
 * `and`** — those are often part of a duo/act name (`Brooks & Dunn`,
 * `Simon & Garfunkel`, surname-only credits). Use `;` or `,` for separate
 * artists. Drops standalone `friends` tokens and strips a trailing
 * `and friends` suffix (`"John and Friends"` → `"John"`).
 *
 * Result is the JSON **list** form; display reprints with [ARTIST_JOIN_SEPARATOR].
 */
fun parseArtistList(raw: String?): List<String> {
    val base = raw?.trim().orEmpty()
    if (base.isEmpty()) return emptyList()

    // Bracketed credit → promote names into the split stream: (feat. X) → ", X"
    val unbracketed = base.replace(
        Regex(
            """[\(\[]\s*(?:feat|ft|featuring)\.?\s+([^\)\]]+)[\)\]]""",
            RegexOption.IGNORE_CASE,
        ),
    ) { ", ${it.groupValues[1]}" }

    // Bare Feat:/ft: prefixes before a name (not a bare “with” — act names).
    val prepared = unbracketed
        .replace(Regex("""\s+(?:feat|ft|featuring)\.?\s*:\s*""", RegexOption.IGNORE_CASE), ", ")
        .replace(Regex("""\s+(?:feat|ft|featuring)\.?\s+""", RegexOption.IGNORE_CASE), ", ")

    return prepared
        // No " & " / " and " / " with " — Brooks & Dunn stays one credit.
        .split(";", ",")
        .map { stripFriendsSuffix(it.trim()) }
        .map { it.trim() }
        .filter { it.isNotEmpty() && !isFriendsToken(it) }
        .distinct()
}

/** True for tokens that are only “friends” / “and friends” (drop from lists). */
fun isFriendsToken(name: String): Boolean {
    val n = name.trim().lowercase()
    return n == "friends" || n == "and friends" || n == "& friends" || n == "the friends"
}

/** `"John and Friends"` / `"John, friends"` → `"John"`. No-op otherwise. */
fun stripFriendsSuffix(name: String): String {
    val t = name.trim()
    if (t.isEmpty()) return ""
    val stripped = t.replace(
        Regex("""\s*(?:,|;|&|\band\b)\s*friends\s*$""", RegexOption.IGNORE_CASE),
        "",
    ).trim()
    // Bare trailing “friends” after a real name (no conjunction left).
    val further = if (stripped != t) {
        stripped
    } else {
        t.replace(Regex("""\s+friends\s*$""", RegexOption.IGNORE_CASE), "").trim()
    }
    return further.ifEmpty { if (isFriendsToken(t)) "" else t }
}

/**
 * List for queries / fan-out: prefer an already-parsed [artists] list,
 * else parse the display [artist] string. Never returns friends tokens.
 */
fun artistListOf(artists: List<String>?, artist: String?): List<String> {
    val fromList = artists.orEmpty()
        .map { stripFriendsSuffix(it.trim()) }
        .filter { it.isNotEmpty() && !isFriendsToken(it) }
        .distinct()
    if (fromList.isNotEmpty()) return fromList
    return parseArtistList(artist)
}

/** Canonical display string for a parsed list (`"A; B"`). Empty list → `""`. */
fun joinArtistList(names: List<String>): String =
    artistListOf(names, null).joinToString(ARTIST_JOIN_SEPARATOR)
