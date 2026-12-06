package com.slotify.app.match

import com.slotify.app.library.parseFilename
import com.slotify.app.model.LocalTrack
import com.slotify.app.model.RemotePlaylist
import com.slotify.app.model.RemoteTrack
import com.slotify.app.model.ResolvedPlaylistTrack
import com.slotify.app.model.TrackMatch
import com.slotify.app.platform.nfkd
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Fuzzy matcher: Spotify track metadata → local audio file.
 *
 * Confidence model (0.0–1.0):
 * - ISRC equal on both sides            → 0.99 (authoritative)
 * - title AND artist containment        → at least 0.95 (Parachord both-axes gate)
 * - otherwise graded blend of title / artist / duration similarity
 * - tiny bonus (+0.02, capped at 1.0) when durations are within 3s
 *
 * Old-vinyl transfers vary in length, so duration is a soft signal:
 * wide gaps lower the score but never hard-cap it, except absurd gaps
 * (> 120s) which cap at 0.80 — almost surely a different recording.
 *
 * Default acceptance threshold: [DEFAULT_THRESHOLD] (0.75).
 */
object Matcher {

    const val DEFAULT_THRESHOLD = 0.75

    /**
     * When both sides have artist metadata and containment fails, graded artist
     * similarity below this caps overall confidence at 0.70 (rejected by default).
     * Short unrelated strings can still levenshtein to ~0.45, hence 0.60.
     */
    const val MIN_ARTIST_SIMILARITY = 0.60

    /**
     * Slightly lower bar for same-folder sibling fills after Link file —
     * still requires title + artist evidence (see [siblingMatchConfidence]).
     */
    const val SIBLING_THRESHOLD = 0.70

    /** Words that never count as title evidence on their own. */
    private val TITLE_STOPWORDS = setOf(
        "the", "a", "an", "of", "and", "or", "to", "in", "on", "at", "by",
        "for", "with", "feat", "ft", "vs", "part", "interlude", "intro",
        "outro", "live", "remix", "remaster", "version", "edit",
    )

    // ── Public API ───────────────────────────────────────────────────

    fun matchConfidence(remote: RemoteTrack, local: LocalTrack): Double {
        validateIsrc(remote.isrc)?.let { rI ->
            validateIsrc(local.isrc)?.let { lI -> if (rI == lI) return 0.99 }
        }

        val tagScore = scoreTitleArtistDuration(remote, local)

        // Filename axis: Android/desktop tag readers can disagree while the
        // on-disk name is identical — take the better of tag vs filename score.
        // Content URIs (SAF Link file) use displayPath as the human-readable name.
        val parsed = parseFilename(local.nameForFilenameParse)
        val filenameLocal = local.copy(
            title = parsed.title,
            artist = parsed.artist,
        )
        val filenameScore = if (
            filenameLocal.title == local.title && filenameLocal.artist == local.artist
        ) {
            tagScore
        } else {
            scoreTitleArtistDuration(remote, filenameLocal)
        }

        // Raw on-disk name: YouTube “Title - Artist” / Thai channels often put the
        // real Spotify title only in the full filename (parseFilename assumes
        // “Artist - Title” and swaps the axes).
        val rawScore = scoreRawFilename(remote, local)
        return maxOf(tagScore, filenameScore, rawScore)
    }

    /**
     * Score using only the basename (no directory). Handles YT “Title - Artist”
     * where [parseFilename] puts the Spotify title in the artist slot.
     */
    private fun scoreRawFilename(remote: RemoteTrack, local: LocalTrack): Double {
        val rawBase = local.nameForFilenameParse
            .substringAfterLast('/')
            .substringAfterLast('\\')
            .substringBeforeLast('.')
        val nRaw = normalizeStr(rawBase)
        val nRTitle = normalizeStr(remote.name)
        if (nRaw.isEmpty() || nRTitle.isEmpty() || !nRaw.contains(nRTitle)) return 0.0

        val rArtists = remote.artists.mapNotNull { a ->
            normalizeStr(a.name).takeIf { it.isNotEmpty() }
        }
        val artistInRaw = rArtists.any { nRaw.contains(it) }
        if (artistInRaw) return 0.95

        // Parse may have swapped axes: its “artist” is actually the Spotify title.
        val parsed = parseFilename(local.nameForFilenameParse)
        val nParsedArtist = normalizeStr(parsed.artist)
        if (nParsedArtist.isNotEmpty() &&
            (nParsedArtist == nRTitle || nRTitle.contains(nParsedArtist) || nParsedArtist.contains(nRTitle))
        ) {
            return 0.85
        }
        // Tag artist agrees with Spotify (filename just omitted it).
        val nTagArtist = normalizeStr(local.artist)
        if (nTagArtist.isNotEmpty() && rArtists.any {
                nTagArtist.contains(it) || it.contains(nTagArtist)
            }
        ) {
            return 0.90
        }
        // Title is on disk but no artist axis agrees. Channel prefixes
        // (“Suae music 53 - …”) and cross-script credits (Thai file vs Latin
        // Spotify artist) are not song-artist contradictions — accept when the
        // remote title is long enough to be distinctive. Short titles stay
        // gated (e.g. “Hello” must still fail a wrong-artist pair).
        if (nRTitle.length >= 6) return 0.78
        return 0.0
    }

    private fun scoreTitleArtistDuration(remote: RemoteTrack, local: LocalTrack): Double {
        val nRTitle = normalizeStr(remote.name)
        val nLTitle = normalizeStr(local.displayTitle)
        val titleKnown = nRTitle.isNotEmpty() && nLTitle.isNotEmpty()

        val rArtists = remote.artists
            .mapNotNull { a ->
                normalizeStr(a.name).takeIf { s -> s.isNotEmpty() }?.let { norm -> norm to a.name }
            }
        val nLArtist = normalizeStr(local.artist)
        val artistKnown = rArtists.isNotEmpty() && nLArtist.isNotEmpty()

        val titleContain = titleKnown && (nRTitle.contains(nLTitle) || nLTitle.contains(nRTitle))
        val artistContain = artistKnown &&
            rArtists.any { (norm, _) -> nLArtist.contains(norm) || norm.contains(nLArtist) }

        val titlePart: Double? = when {
            !titleKnown -> null
            titleContain -> 1.0
            else -> gradedSimilarity(nRTitle, nLTitle, remote.name, local.displayTitle)
        }

        val artistPart: Double = when {
            artistContain -> 1.0
            artistKnown -> rArtists.maxOf { (norm, raw) ->
                gradedSimilarity(norm, nLArtist, raw, local.artist ?: "")
            }
            else -> 0.5 // unknown side → neutral, never blocks a title-driven match
        }

        val durationPart = durationPart(remote.durationMs, local.durationMs)

        var num = 0.0
        var den = 0.0
        titlePart?.let { num += 0.55 * it; den += 0.55 }
        num += 0.30 * artistPart; den += 0.30
        durationPart?.let { num += 0.15 * it; den += 0.15 }
        var conf = if (den > 0) num / den else 0.0

        if (titleContain && artistContain && conf < 0.95) conf = 0.95

        // Wrong-artist gate: both artists known, no containment, and weak graded
        // similarity → almost certainly a different artist's song with the same
        // title. Cap below the acceptance threshold (Parachord's single-axis rule,
        // softened to still allow close artist-name variants like
        // "St. Louis" vs "Saint Louis", which clear the 0.60 bar).
        if (artistKnown && !artistContain && artistPart < MIN_ARTIST_SIMILARITY) {
            conf = min(conf, 0.70)
        }

        val dR = remote.durationMs
        val dL = local.durationMs
        if (dR != null && dL != null) {
            val diff = abs(dR - dL)
            when {
                diff <= 3_000 -> conf = min(1.0, conf + 0.02)
                diff > 120_000 -> conf = min(conf, 0.80)
            }
        }
        return conf
    }

    /** Best local file for [remote] at or above [threshold], or null. */
    fun bestMatch(
        remote: RemoteTrack,
        locals: List<LocalTrack>,
        threshold: Double = DEFAULT_THRESHOLD,
    ): TrackMatch? = LocalTrackIndex(locals).bestMatch(remote, threshold)

    /**
     * Same-folder sibling score after a successful Link file.
     *
     * Stricter than fuzzy on purpose: artist alone is never enough.
     * Requires **title evidence** (containment or ≥1 significant shared
     * title word on the tag or filename axis) **and**, when both sides know
     * the artist, artist containment / similarity. Returns null when either
     * gate fails or confidence is below [SIBLING_THRESHOLD].
     */
    fun siblingMatchConfidence(remote: RemoteTrack, local: LocalTrack): Double? {
        if (!siblingTitleEvidence(remote, local)) return null
        if (!siblingArtistEvidence(remote, local)) return null
        val conf = matchConfidence(remote, local)
        return if (conf >= SIBLING_THRESHOLD) conf else null
    }

    /**
     * Exclusive assignment of sibling files to **already-open** playlist rows.
     *
     * [openRemotes] must be filtered by the caller to unmatched, non-held
     * rows of **one** playlist — this function never inspects other rows or
     * other playlists. Each file pins at most one track; each track at most
     * one file. Returns trackKey → path (see [trackKey]).
     */
    fun assignSiblingLinks(
        openRemotes: List<RemoteTrack>,
        siblingLocals: List<LocalTrack>,
        threshold: Double = SIBLING_THRESHOLD,
    ): Map<String, String> {
        if (openRemotes.isEmpty() || siblingLocals.isEmpty()) return emptyMap()
        data class Cand(val score: Double, val key: String, val path: String)
        val candidates = buildList {
            for (remote in openRemotes) {
                val key = trackKey(remote)
                for (local in siblingLocals) {
                    val score = siblingMatchConfidence(remote, local) ?: continue
                    if (score < threshold) continue
                    add(Cand(score, key, local.filePath))
                }
            }
        }
        if (candidates.isEmpty()) return emptyMap()
        val usedKeys = HashSet<String>()
        val usedPaths = HashSet<String>()
        val pins = LinkedHashMap<String, String>()
        for (c in candidates.sortedByDescending { it.score }) {
            if (c.key in usedKeys || c.path in usedPaths) continue
            pins[c.key] = c.path
            usedKeys += c.key
            usedPaths += c.path
        }
        return pins
    }

    /**
     * Stable identity for a remote row across rematches / re-imports.
     * **Never** keys by Spotify URI/id — Slotify does not source from Spotify
     * (legacy JSON may still carry `spotify:track:…`; those fields are ignored).
     * Non-Spotify URIs (e.g. YouTube) still win when present; otherwise a bare
     * `id` (YouTube video id — `uri` left null) is kept. File identity is
     * content [com.slotify.app.data.TrackFingerprint], not this key.
     */
    fun trackKey(track: RemoteTrack): String {
        val uri = track.uri?.trim().orEmpty()
        if (uri.startsWith("spotify:")) return "${track.name}|${track.artistNames}"
        if (uri.isNotEmpty()) return uri
        val id = track.id?.trim().orEmpty()
        if (id.isNotEmpty()) return id
        return "${track.name}|${track.artistNames}"
    }

    /**
     * Match every track of a playlist. Each row is scored independently
     * (a file may serve repeated rows). [manualLinks] maps [trackKey] →
     * absolute file path and pins those rows with confidence 1.0.
     *
     * [prior] is keyed by [trackKey]: when that row already has a match whose
     * file still exists, it is **kept** (no fuzzy re-score). Only rows with
     * no usable prior match are fuzzy-matched — faster rematch and stable
     * after a user has corrected a false match.
     */
    fun matchPlaylist(
        remote: RemotePlaylist,
        locals: List<LocalTrack>,
        threshold: Double = DEFAULT_THRESHOLD,
        manualLinks: Map<String, String> = emptyMap(),
        prior: Map<String, ResolvedPlaylistTrack> = emptyMap(),
    ): List<ResolvedPlaylistTrack> {
        val index = LocalTrackIndex(locals)
        val byPath = locals.associateBy { it.filePath }
        return remote.tracks.map { track ->
            val key = trackKey(track)
            val manualPath = manualLinks[key]
            // Pin wins even when the index lacks the file (scan dropped it) —
            // synthesize a minimal row so the link never degrades to fuzzy.
            val manualLocal = manualPath?.let { byPath[it] ?: LocalTrack(filePath = it) }
            if (manualLocal != null) {
                ResolvedPlaylistTrack(track, TrackMatch(manualLocal, confidence = 1.0, isManual = true))
            } else {
                val prev = prior[key]
                val prevLocal = prev?.match?.local
                if (prev?.match != null && prevLocal != null && localFileUsable(prevLocal, byPath)) {
                    // Keep the existing match (user-fixed or first good hit).
                    ResolvedPlaylistTrack(
                        remote = track,
                        match = prev.match,
                        fingerprint = prev.fingerprint,
                        mark = prev.mark,
                    )
                } else {
                    ResolvedPlaylistTrack(track, index.bestMatch(track, threshold))
                }
            }
        }
    }

    /** True when the prior match’s file is still a usable local target. */
    private fun localFileUsable(local: LocalTrack, byPath: Map<String, LocalTrack>): Boolean {
        if (local.filePath in byPath) return true
        // Content URIs (SAF) cannot be stat’d with java.io — keep if we have no better signal.
        if (local.filePath.startsWith("content://")) return true
        return runCatching { java.io.File(local.filePath).isFile }.getOrDefault(false)
    }

    /**
     * Force [heldTrackKeys] rows to unsourced after a corrupt-file reset —
     * fuzzy rematch must not reclaim them. A pinned match wins (the pin IS
     * the manual sourcing that clears the hold).
     */
    fun applyHolds(
        rows: List<ResolvedPlaylistTrack>,
        heldTrackKeys: Set<String>,
    ): List<ResolvedPlaylistTrack> {
        if (heldTrackKeys.isEmpty()) return rows
        return rows.map { row ->
            if (trackKey(row.remote) in heldTrackKeys && row.match?.isManual != true && row.match != null) {
                row.copy(match = null)
            } else {
                row
            }
        }
    }

    // ── Similarity internals ─────────────────────────────────────────

    /**
     * Title must be present on the pair: bidirectional containment of the
     * normalized titles, or ≥1 shared significant word (stopwords ignored)
     * against either the tag title or the filename-parsed title.
     */
    private fun siblingTitleEvidence(remote: RemoteTrack, local: LocalTrack): Boolean {
        val nRemote = normalizeStr(remote.name)
        if (nRemote.isEmpty()) return false
        val remoteWords = tokenSet(remote.name)
            .filter { it.isNotEmpty() && it !in TITLE_STOPWORDS }
            .toSet()
        val localTitles = listOfNotNull(
            local.title?.takeIf { it.isNotBlank() },
            parseFilename(local.nameForFilenameParse).title,
        ).distinct()
        for (raw in localTitles) {
            val nLocal = normalizeStr(raw)
            if (nLocal.isEmpty()) continue
            if (nRemote.contains(nLocal) || nLocal.contains(nRemote)) return true
            val localWords = tokenSet(raw).filterNot { it in TITLE_STOPWORDS }.toSet()
            if (remoteWords.isNotEmpty() && localWords.isNotEmpty() &&
                remoteWords.intersect(localWords).isNotEmpty()
            ) {
                return true
            }
        }
        // Full basename: YT “Title - Artist” / Thai names — title often only here.
        val base = local.nameForFilenameParse
            .substringAfterLast('/')
            .substringAfterLast('\\')
            .substringBeforeLast('.')
        if (normalizeStr(base).contains(nRemote)) return true
        return false
    }

    /**
     * When the local side has artist metadata (tag or filename), require a
     * reasonable artist match. Unknown local artist does not block — title
     * evidence already carries the pair (album folders often lack tags).
     *
     * ParseFilename assumes `Artist - Title`; YouTube Thai files are often
     * `Title - Artist`, so the parse “artist” is the Spotify *title*. If that
     * slot equals the remote title (swapped axes), do not treat it as a
     * contradicting artist.
     */
    private fun siblingArtistEvidence(remote: RemoteTrack, local: LocalTrack): Boolean {
        val remoteArtists = remote.artists.mapNotNull { a ->
            normalizeStr(a.name).takeIf { it.isNotEmpty() }
        }
        if (remoteArtists.isEmpty()) return true

        val nRemoteTitle = normalizeStr(remote.name)
        val base = normalizeStr(
            local.nameForFilenameParse
                .substringAfterLast('/')
                .substringAfterLast('\\')
                .substringBeforeLast('.'),
        )
        // Remote artist appears in the on-disk name (Thai or Latin).
        if (remoteArtists.any { base.contains(it) }) return true

        val tagArtist = local.artist?.takeIf { it.isNotBlank() }?.let { normalizeStr(it) }
        if (!tagArtist.isNullOrEmpty()) {
            return remoteArtists.any {
                tagArtist.contains(it) || it.contains(tagArtist) ||
                    gradedSimilarity(it, tagArtist, it, tagArtist) >= MIN_ARTIST_SIMILARITY
            }
        }

        // No tag artist: parse slot may be the title (swapped), not a real artist.
        val parsedArtist = parseFilename(local.nameForFilenameParse).artist
            ?.takeIf { it.isNotBlank() }
            ?.let { normalizeStr(it) }
        if (parsedArtist.isNullOrEmpty()) return true
        if (nRemoteTitle.isNotEmpty() &&
            (parsedArtist == nRemoteTitle ||
                nRemoteTitle.contains(parsedArtist) ||
                parsedArtist.contains(nRemoteTitle))
        ) {
            return true // swapped Title - Artist axes
        }
        // No tag artist + full Spotify title in the basename: channel prefix or
        // other-script credit is not a contradiction (same-folder after link).
        if (nRemoteTitle.isNotEmpty() && base.contains(nRemoteTitle)) {
            return true
        }
        return remoteArtists.any {
            parsedArtist.contains(it) || it.contains(parsedArtist) ||
                gradedSimilarity(it, parsedArtist, it, parsedArtist) >= MIN_ARTIST_SIMILARITY
        }
    }

    /**
     * Title-only similarity for ranking third-party search results (YouTube):
     * no artist axis — video titles embed the artist themselves, so we rely on
     * containment + graded string similarity of the two titles.
     */
    internal fun matchYouTubeTitleScore(targetTitle: String, candidateTitle: String): Double {
        val nA = normalizeStr(targetTitle)
        val nB = normalizeStr(candidateTitle)
        if (nA.isEmpty() || nB.isEmpty()) return 0.0
        return gradedSimilarity(nA, nB, targetTitle, candidateTitle)
    }

    /** Soft duration similarity; null when either side is unknown. */
    internal fun durationPart(aMs: Long?, bMs: Long?): Double? {
        if (aMs == null || bMs == null) return null
        val d = abs(aMs - bMs)
        return when {
            d <= 3_000 -> 1.0
            d <= 10_000 -> 0.8
            d <= 30_000 -> 0.5
            d <= 90_000 -> 0.2
            else -> 0.0
        }
    }

    /** Graded similarity of two normalized strings plus raw forms (for token overlap). */
    internal fun gradedSimilarity(nA: String, nB: String, rawA: String, rawB: String): Double {        if (nA.isEmpty() || nB.isEmpty()) return 0.0
        if (nA == nB) return 1.0
        val lev = levenshteinRatio(nA, nB)
        val contain = if (nA.contains(nB) || nB.contains(nA)) {
            0.75 + 0.25 * (min(nA.length, nB.length).toDouble() / max(nA.length, nB.length))
        } else {
            0.0
        }
        val jac = jaccard(tokenSet(rawA), tokenSet(rawB))
        return maxOf(lev, contain, 0.9 * jac)
    }

    /** 1.0 - levenshteinDistance / maxLen. */
    internal fun levenshteinRatio(a: String, b: String): Double {
        if (a == b) return 1.0
        val maxLen = max(a.length, b.length)
        if (maxLen == 0) return 1.0
        return 1.0 - levenshteinDistance(a, b).toDouble() / maxLen
    }

    internal fun levenshteinDistance(a: String, b: String): Int {
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length
        var prev = IntArray(b.length + 1) { it }
        var curr = IntArray(b.length + 1)
        for (i in a.indices) {
            curr[0] = i + 1
            for (j in b.indices) {
                val cost = if (a[i] == b[j]) 0 else 1
                curr[j + 1] = minOf(curr[j] + 1, prev[j + 1] + 1, prev[j] + cost)
            }
            val tmp = prev; prev = curr; curr = tmp
        }
        return prev[b.length]
    }

    /** Case/diacritic-folded word tokens from a raw string. */
    internal fun tokenSet(raw: String): Set<String> {
        val folded = nfkd(raw.lowercase()).replace(Regex("\\p{M}"), "")
        return folded.split(Regex("[^\\p{L}\\p{N}]+"))
            .filter { it.isNotEmpty() }
            .toSet()
    }

    internal fun jaccard(a: Set<String>, b: Set<String>): Double {
        if (a.isEmpty() || b.isEmpty()) return 0.0
        val inter = a.intersect(b).size
        return inter.toDouble() / (a.size + b.size - inter)
    }

    // ── Index for batch matching ─────────────────────────────────────

    /**
     * Pre-normalizes the local library once, then ranks candidates cheaply
     * (containment + token overlap) before running full [matchConfidence]
     * on the top candidates — keeps large libraries (10k files) responsive.
     */
    internal class LocalTrackIndex(locals: List<LocalTrack>) {

        private class Entry(
            val local: LocalTrack,
            val nTitle: String,
            val nArtist: String,
            val titleTokens: Set<String>,
            val artistTokens: Set<String>,
            /** Same fields derived from the filename — ranks when tags disagree. */
            val nFileTitle: String,
            val nFileArtist: String,
            val fileTitleTokens: Set<String>,
            val fileArtistTokens: Set<String>,
            /** Full basename normalized — YT Title - Artist / Thai names. */
            val nRawBase: String,
        )

        private val entries: List<Entry> = locals.map { l ->
            val parsed = parseFilename(l.nameForFilenameParse)
            val base = l.nameForFilenameParse
                .substringAfterLast('/')
                .substringAfterLast('\\')
                .substringBeforeLast('.')
            Entry(
                local = l,
                nTitle = normalizeStr(l.displayTitle),
                nArtist = normalizeStr(l.artist),
                titleTokens = tokenSet(l.displayTitle),
                artistTokens = tokenSet(l.artist ?: ""),
                nFileTitle = normalizeStr(parsed.title ?: ""),
                nFileArtist = normalizeStr(parsed.artist ?: ""),
                fileTitleTokens = tokenSet(parsed.title ?: ""),
                fileArtistTokens = tokenSet(parsed.artist ?: ""),
                nRawBase = normalizeStr(base),
            )
        }

        fun bestMatch(remote: RemoteTrack, threshold: Double): TrackMatch? {
            if (entries.isEmpty()) return null
            val rTitle = normalizeStr(remote.name)
            val rTokens = tokenSet(remote.name)
            val rArtistTokens = remote.artists.flatMap { tokenSet(it.name) }.toSet()
            val nRArtists = remote.artists.map { normalizeStr(it.name) }

            val candidates = entries
                .map { e -> e to cheapRank(rTitle, rTokens, rArtistTokens, nRArtists, e) }
                .sortedByDescending { it.second }
                .take(CANDIDATE_LIMIT)
                .map { it.first.local }

            var bestLocal: LocalTrack? = null
            var bestScore = -1.0
            for (local in candidates) {
                val score = matchConfidence(remote, local)
                if (score > bestScore) {
                    bestScore = score
                    bestLocal = local
                }
            }
            val local = bestLocal ?: return null
            return if (bestScore >= threshold) TrackMatch(local, bestScore) else null
        }

        private fun cheapRank(
            nTitle: String,
            titleTokens: Set<String>,
            artistTokens: Set<String>,
            nRArtists: List<String>,
            e: Entry,
        ): Double {
            var best = max(
                cheapRankAxis(nTitle, titleTokens, artistTokens, nRArtists, e.nTitle, e.nArtist, e.titleTokens, e.artistTokens),
                cheapRankAxis(
                    nTitle,
                    titleTokens,
                    artistTokens,
                    nRArtists,
                    e.nFileTitle,
                    e.nFileArtist,
                    e.fileTitleTokens,
                    e.fileArtistTokens,
                ),
            )
            if (nTitle.isNotEmpty() && e.nRawBase.isNotEmpty() && e.nRawBase.contains(nTitle)) {
                best = max(best, 0.92)
            }
            return best
        }

        private fun cheapRankAxis(
            nTitle: String,
            titleTokens: Set<String>,
            artistTokens: Set<String>,
            nRArtists: List<String>,
            eTitle: String,
            eArtist: String,
            eTitleTokens: Set<String>,
            eArtistTokens: Set<String>,
        ): Double {
            var best = 0.0
            if (nTitle.isNotEmpty() && eTitle.isNotEmpty()) {
                if (nTitle.contains(eTitle) || eTitle.contains(nTitle)) {
                    best = max(best, 0.95)
                }
                best = max(best, jaccard(titleTokens, eTitleTokens))
            }
            if (artistTokens.isNotEmpty() && eArtistTokens.isNotEmpty()) {
                val contain = nRArtists.any { a ->
                    eArtist.isNotEmpty() && (eArtist.contains(a) || a.contains(eArtist))
                }
                if (contain) best = max(best, 0.85)
                best = max(best, 0.7 * jaccard(artistTokens, eArtistTokens))
            }
            return best
        }

        companion object {
            /** How many cheap-rank candidates get the full (expensive) score. */
            const val CANDIDATE_LIMIT = 12
        }
    }
}
