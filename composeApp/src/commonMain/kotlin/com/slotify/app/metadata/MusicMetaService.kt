package com.slotify.app.metadata


/**
 * Remaster/version suffixes that wreck provider search — "Smoke On The
 * Water - 2024 Remaster" must query as "Smoke On The Water". Applied to
 * queries; stored titles keep remaster wording but drop official/audio noise
 * via [stripOfficialNoise].
 */
private val versionJunk = Regex(
    """\s*[\[(]\s*(?:\d{4}\s*)?remaster(?:ed)?(?:\s*\d{4})?\s*[)\]]""" +
        """|\s*[-–—]\s*(?:\d{4}\s*)?(?:remaster(?:ed)?(?:\s*\d{4})?(?:\s*mix)?|quadrophonic(?:\s*version)?|album version|radio edit|mono mix|stereo mix)\s*$""" +
        """|\s*[-–—]\s*(?:19|20)\d{2}\s*$""",
    RegexOption.IGNORE_CASE,
)

/**
 * YouTube upload noise — **only when bracketed**: `(Audio)`, `(Official)`,
 * `(Official Audio)` (`()` or `[]`, case-insensitive). Bare words like
 * “Official Audio” in a real title are left alone.
 */
private val officialNoise = Regex(
    """\s*[\[(]\s*(?:official\s+audio|official|audio)\s*[)\]]""",
    RegexOption.IGNORE_CASE,
)

/** Drop `(Audio)` / `(Official)` / `(Official Audio)` only (loop until stable). */
internal fun stripOfficialNoise(raw: String): String {
    var t = raw.trim()
    while (true) {
        val next = officialNoise.replace(t, "")
            .trim().trimEnd('-', '–', '(', '[').trim()
        if (next == t) return t.ifBlank { raw.trim() }
        t = next
    }
}

/** [raw] with official/audio noise + remaster suffixes stripped for querying. */
internal fun searchTitle(raw: String): String {
    var t = stripOfficialNoise(raw)
    while (true) {
        val next = versionJunk.replace(t, "")
            .trim().trimEnd('-', '–', '(', '[').trim()
        if (next == t) return t.ifBlank { raw }
        t = next
    }
}

private val compilationAlbum = Regex(
    "(?i)\\b(best of|greatest|hits|collection|anthology|compilation|the hits)\\d*\\b",
)

/**
 * True when [name] looks like a compilation / greatest-hits title.
 * Those must not anchor a provider query — they resolve to various-artist
 * packs instead of the studio album. Applied to every album source
 * (file tags, Spotify import, stored) before a search.
 */
fun isCompilationAlbumName(name: String): Boolean =
    compilationAlbum.containsMatchIn(name)

/**
 * True when [name] means the artist’s eponymous / self-titled album
 * (`Self Titled`, `Self-Titled`, `Self titled`, optional brackets).
 * Those titles are useless as provider queries — use the artist name instead.
 */
fun isSelfTitledAlbumName(name: String?): Boolean {
    val t = name?.trim() ?: return false
    if (t.isEmpty()) return false
    val bare = t.trim('[', ']', '(', ')').trim()
    return bare.equals("Self Titled", ignoreCase = true) ||
        bare.equals("Self-Titled", ignoreCase = true) ||
        bare.equals("Self titled", ignoreCase = true)
}

/**
 * Album name to send to art/metadata providers: when [album] is self-titled,
 * query with [artist] (the eponymous release is filed under the artist name).
 * Otherwise the usual [searchTitle] cleanup of [album].
 */
fun albumArtQueryTitle(album: String?, artist: String): String {
    val a = artist.trim()
    if (isSelfTitledAlbumName(album) && a.isNotEmpty()) return a
    return searchTitle(album.orEmpty())
}

/** Which art provider a URL came from (host-based), or null when unknown. */
fun artworkProviderOf(url: String?): String? {
    if (url.isNullOrBlank()) return null
    val host = url.substringAfter("://", "").substringBefore('/').lowercase()
    return when {
        "archive.org" in host || "coverartarchive" in host -> "coverartarchive"
        "mzstatic" in host || "itunes" in host -> "itunes"
        "dzcdn" in host || "deezer" in host -> "deezer"
        else -> null
    }
}

/** First http(s) URL embedded in free text (Thai page credit in disambiguation). */
internal fun extractHttpUrl(text: String?): String? {
    if (text.isNullOrBlank()) return null
    val idx = text.indexOf("https://")
    if (idx < 0) {
        val httpIdx = text.indexOf("http://")
        if (httpIdx < 0) return null
        return text.substring(httpIdx).trim().substringBefore(' ').trim()
    }
    return text.substring(idx).trim().substringBefore(' ').trim().ifBlank { null }
}

/** Result of an alternate-source artwork fetch. */
data class ArtworkRefetch(
    val artworkUrl: String,
    val provider: String,
    val albumTitle: String?,
)

/** Album name plus the artist credit that produced it (art-search follow-up). */
data class AlbumBackfillHit(
    val album: String,
    val artist: String,
)

/**
 * App façade over [MetadataManager] (S8): sequential multi-source fetch,
 * normalize, store fill-blank. Public method signatures unchanged for AppCoordinator.
 *
 * Every failure is silent: callers get null. Curated locks/rejects stay in the
 * store rules below (same as sidecar merge).
 */
class MusicMetaService(
    private val store: MetadataStore,
    private val discogsToken: () -> String = { "" },
    private val lastfmApiKey: () -> String = { "" },
    private val thaimusApiKey: () -> String = { "" },
    sourceStates: () -> List<MetadataSourceState> = {
        defaultMetadataSourceStates()
    },
) {
    private val keys = MetadataManager.SourceKeys(
        lastfmApiKey = "",
        discogsToken = "",
        thaimusApiKey = "",
    )

    private val manager: MetadataManager = createMetadataManager(
        store = store,
        sourceStates = sourceStates,
        keys = {
            MetadataManager.SourceKeys(
                lastfmApiKey = lastfmApiKey(),
                discogsToken = discogsToken(),
                thaimusApiKey = thaimusApiKey(),
            )
        },
    )

    private val browse = ArtistBrowseClients {
        MetadataManager.SourceKeys(
            lastfmApiKey = lastfmApiKey(),
            discogsToken = discogsToken(),
            thaimusApiKey = thaimusApiKey(),
        )
    }

    // Silence unused — keys snapshot kept for future status refresh.
    @Suppress("unused")
    private val keysSnapshot get() = keys

    private fun queryFor(
        title: String,
        artist: String,
        album: String?,
        isrc: String,
        isThai: Boolean,
        albumArt: Boolean = true,
        lyrics: Boolean = true,
        genres: Boolean = true,
        trackMetadata: Boolean = true,
        releaseDate: Boolean = true,
        artistPhoto: Boolean = false,
        artistBio: Boolean = false,
    ) = MetadataFetchQuery(
        title = searchTitle(title),
        artist = artist,
        album = album,
        isrc = isrc,
        isThai = isThai,
        wantAlbumArt = albumArt,
        wantLyrics = lyrics,
        wantGenres = genres,
        wantTrackMetadata = trackMetadata,
        wantReleaseDate = releaseDate,
        wantArtistPhoto = artistPhoto,
        wantArtistBio = artistBio,
        forceRefresh = true,
    )

    /**
     * Fetch metadata for a track and persist it to [store].
     * Returns the stored entry, or null when enrichment fails entirely.
     *
     * [album] is a *preferred* name from tags/import/sourcing — it wins over
     * any provider guess and is never replaced by one. The provider album is
     * used only when no known name exists, and compilation-looking titles are
     * dropped on both the query and the store path. An existing entry is
     * merged (rejection flags, art, lyrics, genres survive a re-fetch).
     */
    suspend fun enrichTrack(
        trackKey: String,
        title: String,
        artist: String,
        album: String? = null,
        isrc: String = "",
        /** Live sequential source name (S8c blue progress) — one at a time. */
        onSource: (String) -> Unit = {},
    ): TrackMetadata? = try {
        val existing = store.get(trackKey)
        val banned = existing?.allAlbumBans().orEmpty()
        fun allowed(name: String?): String? {
            val t = name?.trim() ?: return null
            if (t.isEmpty()) return null
            if (isCompilationAlbumName(t)) return null
            if (banned.any { t.equals(it, ignoreCase = true) }) return null
            return t
        }
        val preferred = allowed(album)
        val queryAlbum = when {
            existing?.albumLocked == true -> existing.album.takeIf { it.isNotBlank() }
            else -> preferred ?: allowed(existing?.album)
        }
        val storedArtist = knownArtistName(existing?.artist)
            ?: knownArtistName(artist)
            ?: artist.trim().takeIf { it.isNotEmpty() }
            ?: artist
        val isThai = existing?.isThai == true ||
            looksThai(title = title, artist = storedArtist, album = queryAlbum)

        // Thai without TMT key → store tags only, no network (same as before).
        if (isThai && !shouldUseThaiOnlyEnrichment(isThai, thaimusApiKey())) {
            val base = store.get(trackKey) ?: existing ?: TrackMetadata(trackKey = trackKey)
            val visibleTitle = base.title.trim().takeIf { it.isNotEmpty() }
            val visibleArtist = knownArtistName(base.artist)
            store.put(
                base.copy(
                    trackKey = trackKey,
                    title = visibleTitle ?: stripOfficialNoise(title),
                    artist = visibleArtist ?: storedArtist,
                    album = when {
                        base.albumLocked -> base.album
                        base.isAlbumBanned(base.album) -> preferred ?: ""
                        preferred != null && base.album.isBlank() -> preferred
                        base.album.isNotBlank() -> base.album
                        else -> base.album
                    },
                    isThai = true,
                ),
            )
            return store.get(trackKey)
        }

        val query = queryFor(
            title = title,
            artist = storedArtist,
            album = queryAlbum,
            isrc = isrc,
            isThai = isThai,
            // Thai-only: only track metadata (TMT).
            albumArt = !isThai,
            lyrics = !isThai,
            genres = !isThai,
            trackMetadata = true,
            releaseDate = !isThai,
        )
        // Multi-artist: title + one credit at a time; stop on first meaningful hit.
        val credits = artistListOf(existing?.artists, storedArtist)
            .ifEmpty { listOf(storedArtist) }
        var fields = NormalizedFields()
        for ((creditIndex, credit) in credits.withIndex()) {
            val creditQuery = if (credits.size == 1) query else query.copy(artist = credit)
            val creditFields = if (isThai) {
                // Restrict to TMT by exclusive source set.
                val thaiStates = listOf(
                    MetadataSourceState(id = MetadataSource.THAIMUS.id, enabled = true, priority = 0),
                )
                val thaiManager = createMetadataManager(
                    store = store,
                    sourceStates = { thaiStates },
                    keys = {
                        MetadataManager.SourceKeys(
                            lastfmApiKey = lastfmApiKey(),
                            discogsToken = discogsToken(),
                            thaimusApiKey = thaimusApiKey(),
                        )
                    },
                )
                thaiManager.fetch(creditQuery, onSource).second
            } else {
                // Bound one credit’s full provider walk — same hang class as Find album.
                kotlinx.coroutines.withTimeoutOrNull(ENRICH_CREDIT_BUDGET_MS) {
                    manager.fetch(creditQuery, onSource).second
                } ?: NormalizedFields()
            }
            fields = creditFields
            val meaningful = creditFields.album.isNotBlank() ||
                creditFields.artworkUrl != null ||
                creditFields.lyrics != null ||
                creditFields.title.isNotBlank() ||
                creditFields.genres.isNotEmpty() ||
                creditFields.year != null
            // Keep first artist’s store write path simple: stop once something real landed.
            if (meaningful || creditIndex == credits.lastIndex) break
            onSource("(try next artist)")
        }

        // Re-read immediately before put — a manual Edit album during the
        // network pass must win over the snapshot from the start of enrich.
        val fresh = store.get(trackKey) ?: existing
        val visibleTitle = fresh?.title?.trim()?.takeIf { it.isNotEmpty() }
        // Rule 26: never replace a stored artist with the query/tag artist.
        val visibleArtist = knownArtistName(fresh?.artist)
        val providerAlbum = allowed(fields.album)
        val storedAlbum = when {
            fresh?.albumLocked == true -> fresh.album
            // Banned / blank → take provider or preferred (keep searching).
            fresh != null && fresh.isAlbumBanned(fresh.album) ->
                preferred ?: providerAlbum ?: ""
            !fresh?.album.isNullOrBlank() && allowed(fresh.album) != null -> fresh.album
            preferred != null -> preferred
            else -> providerAlbum ?: ""
        }
        val newLyrics = fields.lyrics
        val newGenres = fields.genres
        val year = fields.year
            ?: fresh?.year
        val artUrl = if (fresh?.artworkRejected == true) {
            null
        } else {
            fields.artworkUrl ?: fresh?.artworkUrl
        }
        val thaiUrl = if (isThai) {
            fields.artworkUrl // no — thai url is thaiSourceUrl on ProviderFetch; not in NormalizedFields
            // Prefer extract from disambiguation stored via manager? NormalizedFields drops it.
            // Keep prior thaiSourceUrl; fill from extract if we pass it through later.
            fresh?.thaiSourceUrl
        } else {
            fresh?.thaiSourceUrl
        }

        store.put(
            TrackMetadata(
                trackKey = trackKey,
                isrc = isrc.ifBlank { fresh?.isrc ?: fields.isrc },
                title = visibleTitle ?: stripOfficialNoise(title),
                // Stored/manual artist wins; query (may be tags) only fills blank.
                artist = visibleArtist ?: storedArtist,
                artists = artistListOf(
                    fresh?.artists,
                    visibleArtist ?: storedArtist,
                ),
                multiArtist = fresh?.multiArtist == true ||
                    artistListOf(fresh?.artists, visibleArtist ?: storedArtist).size > 1,
                album = storedAlbum,
                artworkUrl = artUrl,
                artworkProvider = if (artUrl == null) {
                    if (fresh?.artworkRejected == true) null else fresh?.artworkProvider
                } else {
                    artworkProviderOf(artUrl)
                },
                albumRejected = fresh?.albumRejected ?: false,
                albumRejectedName = fresh?.albumRejectedName,
                albumRejectedNames = fresh?.albumRejectedNames.orEmpty(),
                artworkRejectedUrls = fresh?.artworkRejectedUrls.orEmpty(),
                albumLocked = fresh?.albumLocked ?: false,
                artworkRejected = fresh?.artworkRejected ?: false,
                lyrics = newLyrics ?: fresh?.lyrics,
                genres = newGenres.ifEmpty { fresh?.genres ?: emptyList() },
                year = year,
                isThai = isThai,
                thaiSourceUrl = thaiUrl,
                fetchedAtEpochMs = com.slotify.app.platform.nowEpochMs(),
            ),
        )
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    /**
     * Re-fetch artwork from a provider other than [triedProvider] (priority-style
     * exclusion). Also returns a fresh album title when the alternate pass finds one.
     */
    suspend fun refetchArtworkDifferentSource(
        title: String,
        artist: String,
        album: String?,
        isrc: String,
        triedProvider: String,
    ): ArtworkRefetch? = try {
        val artProviders = listOf("coverartarchive", "itunes", "deezer")
        val idx = artProviders.indexOf(triedProvider).let { if (it < 0) 0 else it }
        val other = artProviders[(idx + 1) % artProviders.size]
        val query = queryFor(
            title = title,
            artist = artist,
            album = album,
            isrc = isrc,
            isThai = false,
            albumArt = true,
            lyrics = false,
            genres = false,
            trackMetadata = true,
            releaseDate = false,
        )
        val (_, fields) = fetchExcluding(query, setOf(triedProvider, other).let {
            // Prefer `other` only: exclude tried + all art sources except other.
            artProviders.filter { p -> p != other }.toSet()
        })
        val url = fields.artworkUrl ?: return null
        ArtworkRefetch(
            artworkUrl = url,
            provider = artworkProviderOf(url) ?: other,
            albumTitle = fields.album,
        )
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    /** forceRefresh pass over art sources for a track with no artwork. */
    suspend fun searchArtworkAnywhere(
        title: String,
        artist: String,
        album: String?,
        isrc: String,
        onSource: (String) -> Unit = {},
    ): ArtworkRefetch? = try {
        val albumQuery = albumArtQueryTitle(album, artist)
        val query = queryFor(
            title = title,
            artist = artist,
            album = albumQuery,
            isrc = isrc,
            isThai = false,
            albumArt = true,
            lyrics = false,
            genres = false,
            trackMetadata = true,
            releaseDate = false,
        )
        val (_, fields) = manager.fetch(
            query,
            onSource,
            stopWhen = { f -> f.artworkUrl != null },
        )
        val url = fields.artworkUrl ?: return null
        ArtworkRefetch(
            artworkUrl = url,
            provider = artworkProviderOf(url) ?: "unknown",
            albumTitle = fields.album,
        )
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    /**
     * Fetch only the provider-confirmed album name and merge it into the store.
     * Compilation titles and [TrackMetadata.albumRejectedName] are never accepted.
     * Locked album is returned as-is. Progress names the sources in play.
     *
     * Multi-artist: tries [artist] one credit at a time ([artistListOf]) until
     * a hit — APIs often fail on a joined `"A; B"` string. Returns the credit
     * that worked so callers can chain art search with that artist.
     */
    suspend fun backfillAlbum(
        trackKey: String,
        title: String,
        artist: String,
        isrc: String,
        onProgress: (String) -> Unit = {},
    ): AlbumBackfillHit? = try {
        val existing = store.get(trackKey)
        if (existing?.albumLocked == true) {
            val locked = existing.album.takeIf { it.isNotBlank() }
            return locked?.let {
                AlbumBackfillHit(it, artistListOf(existing.artists, artist).firstOrNull() ?: artist)
            }
        }
        val banned = existing?.let { m ->
            (m.albumRejectedNames + listOfNotNull(m.albumRejectedName))
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinct()
        }.orEmpty()
        fun acceptable(name: String?): String? {
            val t = name?.trim() ?: return null
            if (t.isEmpty()) return null
            if (isCompilationAlbumName(t)) return null
            if (banned.any { t.equals(it, ignoreCase = true) }) return null
            return t
        }

        val artistCredits = artistListOf(existing?.artists, artist)
            .ifEmpty { listOf(artist.trim()).filter { it.isNotEmpty() } }
        if (artistCredits.isEmpty()) return null

        val isThai = existing?.isThai == true ||
            looksThai(title = title, artist = artist, album = existing?.album)
        if (isThai) {
            if (!shouldUseThaiOnlyEnrichment(true, thaimusApiKey())) {
                onProgress("Album search: Thai Music Timeline needs an API key")
                return null
            }
            for (credit in artistCredits) {
                onProgress("Album search: Thai Music Timeline · $credit…")
                val thaiStates = listOf(
                    MetadataSourceState(id = MetadataSource.THAIMUS.id, enabled = true, priority = 0),
                )
                val thaiManager = createMetadataManager(
                    store = store,
                    sourceStates = { thaiStates },
                    keys = {
                        MetadataManager.SourceKeys(
                            lastfmApiKey = lastfmApiKey(),
                            discogsToken = discogsToken(),
                            thaimusApiKey = thaimusApiKey(),
                        )
                    },
                )
                val (_, fields) = thaiManager.fetch(
                    queryFor(
                        title = title,
                        artist = credit,
                        album = null,
                        isrc = isrc,
                        isThai = true,
                        albumArt = false,
                        lyrics = false,
                        genres = false,
                        trackMetadata = true,
                        releaseDate = false,
                    ),
                    onSourceStart = { name -> onProgress("Album search: $name…") },
                    stopWhen = { f -> acceptable(f.album) != null },
                )
                // TMT does not supply album titles — same as landofoz path (disambiguation only).
                val hit = acceptable(fields.album) ?: continue
                putAlbumUnlessEdited(trackKey, hit, isThai = true)
                return AlbumBackfillHit(hit, credit)
            }
            return null
        }

        // Outer: one artist credit at a time. Inner: demote sources if that credit misses.
        for (credit in artistCredits) {
            var demoted = emptySet<String>()
            var found: String? = null
            for (attempt in 0 until 4) {
                // S8c: blue line shows ONE source at a time as sequential fetch runs.
                onProgress(
                    if (demoted.isEmpty()) {
                        "Album search: $credit…"
                    } else {
                        "Album search: $credit · next after ${demoted.joinToString(" · ")}…"
                    },
                )
                val query = queryFor(
                    title = title,
                    artist = credit,
                    album = null,
                    isrc = isrc,
                    isThai = false,
                    albumArt = false,
                    lyrics = false,
                    genres = false,
                    trackMetadata = true,
                    releaseDate = false,
                )
                val (_, fields) = fetchExcluding(
                    query,
                    demoted,
                    onSourceStart = { name -> onProgress("Album search: $name…") },
                    stopWhen = { f -> acceptable(f.album) != null },
                )
                val hit = acceptable(fields.album)
                if (hit != null) {
                    found = hit
                    break
                }
                val candidates = listOf("musicbrainz", "deezer", "lrclib", "lastfm", "itunes")
                    .filter { it !in demoted }
                val next = candidates.firstOrNull() ?: break
                demoted = demoted + next
            }
            if (found != null) {
                val albumName = found
                putAlbumUnlessEdited(trackKey, albumName, isThai = false)
                return AlbumBackfillHit(albumName, credit)
            }
        }
        null
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    /**
     * Write a provider album only when the store still has no real name.
     * Re-reads first so an Edit album during the network pass is not overwritten
     * by the [backfillAlbum] snapshot (lock/reject/stored win).
     */
    internal fun putAlbumUnlessEdited(trackKey: String, albumName: String, isThai: Boolean) {
        val fresh = store.get(trackKey) ?: return
        if (fresh.albumLocked) return
        // Reject list = wrong matches to skip — only block *this* name, not all search.
        if (fresh.isAlbumBanned(albumName)) return
        if (fresh.album.isNotBlank()) return
        store.put(
            fresh.copy(
                album = albumName,
                isThai = fresh.isThai || isThai,
            ),
        )
    }

    /** TRACK_METADATA sources for logs/fallback text only — progress is live (onSource). */
    private fun trackMetadataSources(): String =
        listOf("Last.fm", "Deezer", "MusicBrainz", "LRCLIB").joinToString(" · ")

    /** Bio sources in priority order (Last.fm only when a key is set). */
    fun bioSourceOrder(): List<String> = buildList {
        if (lastfmApiKey().isNotBlank()) add("lastfm")
        add("wikipedia")
    }

    /**
     * Photo sources in priority order (Last.fm only when a key is set).
     * **Wikidata first** for a missing photo — P18 often has a real portrait
     * when the Wikipedia summary is a group/scene shot (user 2026-12-15).
     */
    fun photoSourceOrder(): List<String> = buildList {
        add("wikidata")
        if (lastfmApiKey().isNotBlank()) add("lastfm")
        add("wikipedia")
        add("deezer")
    }

    /**
     * Artist photo + optional bio for Library Artist view.
     *
     * [skipBioSources] / [skipPhotoSources] let a force retry **cycle** through
     * providers not yet tried (user 2026-12-07): pass the tried set, get only
     * the remaining sources. Empty skip = full chain (first soft fetch).
     * [onProgress] reports each source as it runs (`"bio: wikipedia"` / `"photo: deezer"`).
     * Returns which bio sources this call actually attempted.
     */
    suspend fun fetchArtistLookup(
        name: String,
        forceRefresh: Boolean = false,
        skipBioSources: Set<String> = emptySet(),
        skipPhotoSources: Set<String> = emptySet(),
        /** User button vs auto-fetch — Wikipedia shared limiter priority lane. */
        priority: MetadataPriority = MetadataPriority.Background,
        onProgress: (String) -> Unit = {},
    ): ArtistLookup = try {
        val trimmed = name.trim()
        if (trimmed.isEmpty() || trimmed.equals("Unknown artist", ignoreCase = true)) {
            return ArtistLookup.EMPTY
        }
        @Suppress("UNUSED_VARIABLE")
        val ignoredForce = forceRefresh // sequential clients always hit network

        var photo: String? = null
        var bio: String? = null
        var bioSource: String? = null
        var photoSource: String? = null
        val bioTried = linkedSetOf<String>()
        val photoTried = linkedSetOf<String>()
        var transientFailure = false

        // ── Bio: lastfm → wikipedia (only untried this cycle) ──
        // Per-source try/catch: a Last.fm outage must not abort Wikipedia.
        for (src in bioSourceOrder()) {
            if (src in skipBioSources) continue
            if (!bio.isNullOrBlank()) break
            bioTried += src
            onProgress("bio: $src")
            try {
                when (src) {
                    "lastfm" -> {
                        val lf = browse.lastFmArtist(trimmed)
                        val b = lf?.second?.takeIf { it.isNotBlank() }
                        if (lf != null && b != null) {
                            bio = b
                            bioSource = "lastfm"
                            if (photo.isNullOrBlank()) {
                                // Only accept usable images — a non-blank Last.fm
                                // placeholder must not block Wikipedia later.
                                lf.first?.takeIf { it.isNotBlank() }?.let {
                                    photo = it
                                    photoSource = "lastfm"
                                    photoTried += "lastfm"
                                }
                            }
                        }
                    }
                    "wikipedia" -> {
                        val wiki = browse.wikipediaPage(trimmed, priority)
                        wiki?.bio?.takeIf { it.isNotBlank() }?.let {
                            bio = it
                            bioSource = "wikipedia"
                        }
                        if (photo.isNullOrBlank()) {
                            wiki?.photo?.takeIf { it.isNotBlank() }?.let {
                                photo = it
                                photoSource = "wikipedia"
                                photoTried += "wikipedia"
                            }
                        }
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: TransientMetadataException) {
                transientFailure = true
            } catch (_: Exception) {
                // Next source.
            }
        }

        // ── Photo: remaining sources not already filled/tried ──
        // Photo-only pass (Find photo / no bio work): Wikipedia first so a
        // Last.fm key cannot short-circuit before the wiki portrait runs.
        val photoOnly = bioSourceOrder().all { it in skipBioSources }
        // Missing-photo / Find Photo: Wikidata first (then the rest of order).
        val photoOrder = photoSourceOrder()
        for (src in photoOrder) {
            if (src in skipPhotoSources || src in photoTried) continue
            // Stop only when we already hold a **usable** image. A non-blank
            // but unusable URL must not block Wikipedia/Wikidata/Deezer.
            if (!photo.isNullOrBlank()) break
            photoTried += src
            onProgress("photo: $src")
            try {
                when (src) {
                    "lastfm" -> {
                        if (lastfmApiKey().isNotBlank()) {
                            browse.lastFmArtist(trimmed)?.first
                                ?.takeIf { it.isNotBlank() }?.let {
                                    photo = it
                                    photoSource = "lastfm"
                                }
                        }
                    }
                    "wikipedia" -> {
                        browse.wikipediaPage(trimmed, priority)?.photo
                            ?.takeIf { it.isNotBlank() }?.let {
                                photo = it
                                photoSource = "wikipedia"
                            }
                    }
                    "wikidata" -> {
                        browse.wikidataPhoto(trimmed)
                            ?.takeIf { it.isNotBlank() }?.let {
                                photo = it
                                photoSource = "wikidata"
                            }
                    }
                    "deezer" -> {
                        browse.deezerPhoto(trimmed)
                            ?.takeIf { it.isNotBlank() }?.let {
                                photo = it
                                photoSource = "deezer"
                            }
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: TransientMetadataException) {
                transientFailure = true
            } catch (_: Exception) {
                // Next photo source.
            }
        }

        ArtistLookup(
            photoUrl = photo?.takeIf { it.isNotBlank() },
            photoSource = photoSource,
            bio = bio?.takeIf { it.isNotBlank() },
            bioSource = bioSource,
            bioSourcesTried = bioTried,
            photoSourcesTried = photoTried,
            transientFailure = transientFailure,
        )
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        ArtistLookup.EMPTY
    }

    /** Convenience: photo URL only. */
    suspend fun fetchArtistPhoto(name: String): String? = fetchArtistLookup(name).photoUrl

    /**
     * Album cover for Library album rows via sequential art sources; null when none.
     */
    suspend fun fetchAlbumArt(title: String, artist: String): String? = try {
        val album = title.trim()
        if (album.isEmpty() || album.equals(UNKNOWN_ALBUM_BROWSE, ignoreCase = true)) {
            return null
        }
        val query = albumArtQueryTitle(album, artist)
        if (query.isEmpty()) return null
        val (_, fields) = manager.fetch(
            MetadataFetchQuery(
                title = query,
                artist = artist.trim(),
                wantAlbumArt = true,
                wantLyrics = false,
                wantGenres = false,
                wantTrackMetadata = true,
                wantReleaseDate = false,
            ),
        )
        fields.artworkUrl
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    /** Fetch with a subset of sources excluded (art alternate / album demotion). */
    private suspend fun fetchExcluding(
        query: MetadataFetchQuery,
        exclude: Set<String>,
        onSourceStart: (String) -> Unit = {},
        stopWhen: (NormalizedFields) -> Boolean = { false },
    ): Pair<List<ProviderFetch>, NormalizedFields> {
        if (exclude.isEmpty()) return manager.fetch(query, onSourceStart, stopWhen)
        val states = defaultMetadataSourceStates()
            .filter { it.id !in exclude }
        val temp = createMetadataManager(
            store = store,
            sourceStates = { states },
            keys = {
                MetadataManager.SourceKeys(
                    lastfmApiKey = lastfmApiKey(),
                    discogsToken = discogsToken(),
                    thaimusApiKey = thaimusApiKey(),
                )
            },
        )
        return temp.fetch(query, onSourceStart, stopWhen)
    }

    private companion object {
        const val UNKNOWN_ALBUM_BROWSE = "Unknown album"
        /** One artist credit’s provider walk during enrich before we move on. */
        const val ENRICH_CREDIT_BUDGET_MS = 30_000L
    }
}

/** Result of an artist metadata lookup (photo + Wikipedia-style bio). */
data class ArtistLookup(
    val photoUrl: String? = null,
    val photoSource: String? = null,
    val bio: String? = null,
    val bioSource: String? = null,
    /** Bio providers this call actually hit (for the cycle cache). */
    val bioSourcesTried: Set<String> = emptySet(),
    /** Photo providers this call actually hit (for the cycle cache). */
    val photoSourcesTried: Set<String> = emptySet(),
    /** True when a source failed transiently (429/5xx/timeout) — do not sticky-fail. */
    val transientFailure: Boolean = false,
) {
    companion object {
        val EMPTY = ArtistLookup()
    }
}
