package com.slotify.app.metadata.provider

/**
 * Score how likely a Wikipedia title + text is about a **music** subject
 * (band / singer / musician) rather than a same-name object or other career.
 *
 * Used to break ties such as Cake the dessert vs Cake (band), or
 * Jill Scott (footballer) vs Jill Scott (singer).
 *
 * Pure — no I/O. Higher is more music-like.
 * Marker hits use **word-boundary** matching so short tokens (`pop`, `dj`,
 * `folk`) do not fire inside unrelated words (`popular`, `adjust`, `folklore`
 * still matches `folk` as a word — intended; `adjust` does not match `dj`).
 */
fun musicRelevanceScore(title: String, text: String?, query: String): Double {
    val t = title.trim().lowercase()
    val body = (text ?: "").trim().lowercase()
    val q = query.trim().lowercase()
    if (t.isEmpty() && body.isEmpty()) return 0.0

    var score = 0.0

    val musicTitleMarkers = listOf(
        "band", "singer", "musician", "rapper", "songwriter", "singer-songwriter",
        "composer", "vocalist", "dj", "disc jockey", "record producer",
        "music group", "rock band", "hip hop", "pop group", "indie band",
        "rapper and", "singer and", "music du", "electronic music",
    )
    val nonMusicTitleMarkers = listOf(
        "footballer", "football", "soccer", "cricket", "athlete", "sports",
        "politician", "scientist", "astronaut", "formula one", "racing driver",
        "disambiguation",
    )
    val nonMusicBodyMarkers = listOf(
        "baker's confectionery", "bakers confectionery", "confectionery",
        "dessert", "pastry", "leavening agent", "usually baked",
        "footballer", "professional footballer", "midfielder",
        "soccer player", "cricketer", "politician", "scientist",
    )
    val musicBodyMarkers = listOf(
        "rock band", "american rock", "singer-songwriter", "singer–songwriter",
        "is an american singer", "is a british singer", "is an american rapper",
        "is a rapper", "musician", "vocalist", "disc jockey", "record producer",
        "formed in", "released debut", "studio album", "hip hop artist",
        "r&b", "r and b", "soul singer", "jazz", "indie rock",
        "music duo", "electronic music", "music group", "music project",
        "is a french electronic", "is an american rock", "is a british rock",
        "english electronic", "american electronic", "french electronic",
        "german electronic", "british electronic", "electronic band",
        "music band", "band formed", "boy band", "girl group", "jazz band",
        "pop band", "indie band", "metal band", "folk band", "rock group",
        "music act", "debut album", "studio albums", "and songwriter",
        "are a band", "are an english", "are an american", "are a british",
        "are a swedish", "are a canadian", "the band", "the duo", "the group",
    )

    if (musicTitleMarkers.any { phraseMatches(t, it) }) score += 40.0
    if (nonMusicTitleMarkers.any { phraseMatches(t, it) }) score -= 50.0

    // First ~500 chars of extract matter most (lead sentence).
    val lead = body.take(500)
    if (musicBodyMarkers.any { phraseMatches(lead, it) }) score += 35.0
    if (nonMusicBodyMarkers.any { phraseMatches(lead, it) }) score -= 45.0

    // Exact primary name must beat a longer title that merely contains the query.
    val primary = wikiPrimaryTitle(t)
    if (q.isNotEmpty() && primary == q) score += 40.0
    if (q.isNotEmpty() && t == q) score += 15.0
    if (q.isNotEmpty() && t.startsWith(q) && t.length <= q.length + 20) score += 8.0

    if (q.isNotEmpty() && musicTitleMarkers.any { phraseMatches(q, it) }) score += 5.0

    return score
}

/**
 * Word-boundary match for marker phrases. Multi-word phrases allow whitespace
 * between words (`formed in` matches `formed in Basildon`).
 */
internal fun phraseMatches(haystack: String, phrase: String): Boolean {
    val parts = phrase.trim().split(Regex("""\s+""")).filter { it.isNotEmpty() }
    if (parts.isEmpty()) return false
    val joined = parts.joinToString("""\s+""") { Regex.escape(it) }
    return Regex("""(?<![\p{L}\p{N}])$joined(?![\p{L}\p{N}])""").containsMatchIn(haystack)
}

/**
 * Primary article name (before parenthetical / separator), lowercase,
 * diacritics folded so “Beyoncé” == “Beyonce” when comparing to a query.
 */
fun wikiPrimaryTitle(title: String): String {
    var t = foldDiacritics(title.trim().lowercase())
    // Parenthetical first (longest-standing convention), then common separators.
    t = t.substringBefore(" (")
    for (sep in listOf(":", " –", " —", " -")) {
        val i = t.indexOf(sep)
        if (i >= 0) t = t.substring(0, i)
    }
    return t.trim().trimEnd('-', '–', '—', ':').trim()
}

/** True when [title]’s primary name equals [query] after normalize + fold. */
fun wikiTitleMatchesQueryPrimary(title: String, query: String): Boolean {
    val q = foldDiacritics(query.trim().lowercase())
    if (q.isEmpty()) return false
    return wikiPrimaryTitle(title) == q
}

/** True when [score] is good enough to use without hunting further. */
fun isMusicPageScoreAcceptable(score: Double): Boolean = score >= 25.0

/** True when title/body contains any music marker (not just an exact-name score). */
fun hasMusicContentMarker(title: String, text: String?): Boolean {
    val t = title.trim().lowercase()
    val lead = (text ?: "").trim().lowercase().take(500)
    val musicTitle = listOf(
        "band", "singer", "musician", "rapper", "songwriter", "composer",
        "vocalist", "dj", "record producer", "music group", "rock band",
        "hip hop", "pop group", "electronic music",
    )
    val musicBody = listOf(
        "rock band", "singer-songwriter", "musician", "vocalist",
        "disc jockey", "record producer", "formed in", "studio album",
        "electronic band", "music band", "boy band", "girl group",
        "are a band", "musician", "hip hop",
    )
    return musicTitle.any { phraseMatches(t, it) } || musicBody.any { phraseMatches(lead, it) }
}
