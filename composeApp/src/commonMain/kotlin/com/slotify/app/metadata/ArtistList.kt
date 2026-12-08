package com.slotify.app.metadata

/**
 * Parse a raw artist credit into individual names.
 *
 * Splits on `;` `,` `/` `\` and `feat`/`ft`/`featuring` (incl. bracketed
 * `(feat. X)` / `[Featuring X]` / `Feat: X`). **Does not split on `&` or
 * `and`** — those are often part of a duo/act name (`Brooks & Dunn`,
 * `Simon & Garfunkel`, surname-only credits). Use `;` `,` `/` or `\` for
 * separate artists. Drops standalone `friends` tokens and strips a trailing
 * `and friends` suffix (`"John and Friends"` → `"John"`).
 *
 * Generational / credential suffixes (`Jr.` `Sr.` `II` `PhD` …) never become
 * their own list entry: they are folded into the previous name with the
 * delimiter removed (`"Harry Connick, Jr."` → `["Harry Connick Jr."]`).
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
        // `/` and `\` are additional list separators (user 2026-12-08), except
        // short–short slash acts like AC/DC stay one credit.
        .split(Regex("""[;,\\]"""))
        .flatMap { splitSlashCredits(it) }
        .map { stripFriendsSuffix(it.trim()) }
        .map { it.trim() }
        .filter { it.isNotEmpty() && !isFriendsToken(it) }
        .let { foldSuffixTokens(it) }
        .distinct()
}

/**
 * Split one `/`-joined chunk into artists. Both sides ≤3 letters → keep
 * together (`AC/DC` is one act, not “AC” + “DC”). Otherwise `/` separates
 * (`Main / Guest` → two).
 */
private fun splitSlashCredits(chunk: String): List<String> {
    if ('/' !in chunk) return listOf(chunk)
    val bits = chunk.split('/')
    if (bits.size >= 2 && bits.all { b -> b.filter { it.isLetter() }.length <= 3 }) {
        return listOf(chunk)
    }
    return bits
}

/**
 * True for generational/credential tokens that must not become a standalone
 * artist: `Jr.` `Sr.` `II` `PhD` `MD` `Esq` … (letter run ≤ 4 when dotted,
 * or a known suffix / roman-numeral form).
 */
fun isArtistSuffixToken(name: String): Boolean {
    val t = name.trim()
    if (t.isEmpty()) return false
    val letters = t.filter { it.isLetter() }
    if (letters.isEmpty()) return false
    // “Jr.” / “Sr.” / “Ph.D.” — short and ends with a period.
    if (t.endsWith(".") && letters.length <= 4) return true
    return when (letters.lowercase()) {
        "jr", "sr", "ii", "iii", "iv", "v", "vi", "vii", "viii", "ix", "x",
        "phd", "md", "dds", "esq", "jr.", "sr.",
        -> true
        else -> false
    }
}

/**
 * Fold suffix tokens into the previous credit (delimiter already gone —
 * join with a space). Leading suffixes with nothing to attach to are dropped
 * so they never appear as a lone artist named “Jr.”.
 */
fun foldSuffixTokens(names: List<String>): List<String> {
    val out = ArrayList<String>(names.size)
    for (raw in names) {
        val t = raw.trim()
        if (t.isEmpty() || isFriendsToken(t)) continue
        if (isArtistSuffixToken(t)) {
            if (out.isNotEmpty()) {
                out[out.lastIndex] = out.last() + " " + t
            }
            // else: leading suffix — drop (never “Jr.” as its own artist)
        } else {
            out.add(t)
        }
    }
    return out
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
 * else parse the display [artist] string. Never returns friends tokens
 * or standalone `Jr.`-style suffixes (folded into the previous credit).
 */
fun artistListOf(artists: List<String>?, artist: String?): List<String> {
    val fromList = artists.orEmpty()
        .map { stripFriendsSuffix(it.trim()) }
        .filter { it.isNotEmpty() && !isFriendsToken(it) }
        .let { foldSuffixTokens(it) }
        .distinct()
    if (fromList.isNotEmpty()) return fromList
    return parseArtistList(artist)
}

/** Canonical display string for a parsed list (`"A; B"`). Empty list → `""`. */
fun joinArtistList(names: List<String>): String =
    artistListOf(names, null).joinToString(ARTIST_JOIN_SEPARATOR)
