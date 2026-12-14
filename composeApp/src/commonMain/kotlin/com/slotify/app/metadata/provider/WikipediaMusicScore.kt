package com.slotify.app.metadata.provider

/**
 * Score how likely a Wikipedia title + text is about a **music** subject
 * (band / singer / musician) rather than a same-name object or other career.
 *
 * Used to break ties such as Cake the dessert vs Cake (band), or
 * Jill Scott (footballer) vs Jill Scott (singer).
 *
 * Pure — no I/O. Higher is more music-like.
 */
fun musicRelevanceScore(title: String, text: String?, query: String): Double {
    val t = title.trim().lowercase()
    val body = (text ?: "").trim().lowercase()
    val q = query.trim().lowercase()
    if (t.isEmpty() && body.isEmpty()) return 0.0

    var score = 0.0

    // Parenthetical / title type markers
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
    // Food / generic object names that collide with artists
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
        "formed in ", "released debut", "studio album", "hip hop artist",
        "r&b", "r and b", "soul singer", "jazz", "indie rock",
        "music duo", "electronic music", "music group", "music project",
        "is a french electronic", "is an american rock", "is a british rock",
        // Common Wikipedia lead shapes (Depeche Mode: "English electronic band").
        "english electronic", "american electronic", "french electronic",
        "german electronic", "british electronic", "electronic band",
        "music band", "band formed", "boy band", "girl group", "jazz band",
        "pop band", "indie band", "metal band", "folk band", "rock group",
        "music act", "debut album", "studio albums", "and songwriter",
        "are a band", "are an english", "are an american", "are a british",
        "are a swedish", "are a canadian", "the band", "the duo", "the group",
    )

    for (m in musicTitleMarkers) {
        if (t.contains(m)) {
            score += 40.0
            break
        }
    }
    for (m in nonMusicTitleMarkers) {
        if (t.contains(m)) {
            score -= 50.0
            break
        }
    }

    // First ~500 chars of extract matter most (lead sentence).
    val lead = body.take(500)
    for (m in musicBodyMarkers) {
        if (lead.contains(m)) {
            score += 35.0
            break
        }
    }
    for (m in nonMusicBodyMarkers) {
        if (lead.contains(m)) {
            score -= 45.0
            break
        }
    }

    // Exact primary name (title before a parenthetical) must beat a longer
    // title that merely contains the query (e.g. query “X” vs “Someone X”).
    val primary = t.substringBefore(" (").trim()
    if (q.isNotEmpty() && primary == q) score += 40.0
    if (q.isNotEmpty() && t == q) score += 15.0
    if (q.isNotEmpty() && t.startsWith(q) && t.length <= q.length + 20) score += 8.0

    // Query itself looks like a music credit (rare — still helps).
    for (m in musicTitleMarkers) {
        if (q.contains(m)) {
            score += 5.0
            break
        }
    }

    return score
}

/** Primary article name (before parenthetical), lowercase. */
fun wikiPrimaryTitle(title: String): String =
    title.trim().lowercase().substringBefore(" (").trim()

/** True when [title]’s primary name is exactly [query] (case-insensitive). */
fun wikiTitleMatchesQueryPrimary(title: String, query: String): Boolean {
    val q = query.trim().lowercase()
    if (q.isEmpty()) return false
    return wikiPrimaryTitle(title) == q
}

/** True when [score] is good enough to use without hunting further. */
fun isMusicPageScoreAcceptable(score: Double): Boolean = score >= 25.0
