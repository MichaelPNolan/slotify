package com.slotify.app.metadata

import com.landofoz.musicmeta.EnrichmentConfig
import com.landofoz.musicmeta.EnrichmentEngine
import com.landofoz.musicmeta.EnrichmentIdentifiers
import com.landofoz.musicmeta.EnrichmentResult
import com.landofoz.musicmeta.EnrichmentType
import com.landofoz.musicmeta.albumProfile
import com.landofoz.musicmeta.artistProfile
import com.landofoz.musicmeta.http.DefaultHttpClient
import com.landofoz.musicmeta.http.RateLimiter
import com.landofoz.musicmeta.provider.coverartarchive.CoverArtArchiveProvider
import com.landofoz.musicmeta.provider.deezer.DeezerProvider
import com.landofoz.musicmeta.provider.discogs.DiscogsProvider
import com.landofoz.musicmeta.provider.itunes.ITunesProvider
import com.landofoz.musicmeta.provider.lastfm.LastFmProvider
import com.landofoz.musicmeta.provider.lrclib.LrcLibProvider
import com.landofoz.musicmeta.provider.musicbrainz.MusicBrainzProvider
import com.landofoz.musicmeta.provider.thaimus.ThaiMusicTimelineProvider
import com.landofoz.musicmeta.provider.wikipedia.WikipediaProvider
import com.landofoz.musicmeta.provider.wikidata.WikidataProvider
import com.landofoz.musicmeta.trackProfile
import com.slotify.app.data.MetadataStore
import com.slotify.app.data.TrackMetadata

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

/**
 * Keyless metadata enrichment through the vendored musicmeta engine —
 * MusicBrainz (identity), Cover Art Archive (artwork), LRCLIB (lyrics),
 * iTunes (artwork fallback), Deezer. Optional Discogs (discography
 * fallback for album names) when [discogsToken] is non-blank.
 * Every failure is silent: callers get null.
 */
class MusicMetaService(
    private val store: MetadataStore,
    private val discogsToken: () -> String = { "" },
    private val lastfmApiKey: () -> String = { "" },
    private val thaimusApiKey: () -> String = { "" },
) {

    private fun buildEngine(config: EnrichmentConfig = EnrichmentConfig()): EnrichmentEngine {
        val http = DefaultHttpClient(
            userAgent = "Slotify/0.3.7 (local music player; metadata speed-tuned)",
            // Fail fast: a hung source (MB under load) used to eat 10s x 3 retries
            // before Deezer/LRCLIB fallback could finish the enrich.
            timeoutMs = 5_000,
            maxRetries = 1,
        )
        // One limiter per host; Wikipedia shares the Wikidata limiter for its
        // sitelink lookup (same rule as withDefaultProviders).
        val wikidataLimiter = RateLimiter(100)
        return EnrichmentEngine.Builder()
            // Primary metadata: artist bio/photo, album meta/desc/art, track album name.
            .addProvider(LastFmProvider(lastfmApiKey, http, RateLimiter(200)))
            // Thai catalog — only answers Thai-script / isThai-flagged requests.
            // Sandbox key ≈10 req/min → 6s spacing.
            .addProvider(ThaiMusicTimelineProvider(thaimusApiKey, http, RateLimiter(6_000)))
            .addProvider(MusicBrainzProvider(http, RateLimiter(1_100)))
            .addProvider(CoverArtArchiveProvider(http, RateLimiter(1_000)))
            .addProvider(LrcLibProvider(http, RateLimiter(1_000)))
            .addProvider(ITunesProvider(http, RateLimiter(3_000)))
            // Keyless third art source (album covers; personal-use terms).
            .addProvider(DeezerProvider(http))
            // Artist photos / bios fallback (Wikipedia first when Last.fm misses).
            .addProvider(WikidataProvider(http, wikidataLimiter))
            .addProvider(WikipediaProvider(http, RateLimiter(100), wikidataLimiter))
            // Always registered: blank token → isAvailable=false → NotFound →
            // MB/Deezer discography still answer. Token read live from settings.
            .addProvider(DiscogsProvider(discogsToken, http, RateLimiter(1_100)))
            .config(config)
            .build()
    }

    /**
     * Thai-only engine: Thai Music Timeline and nothing else. Western catalogs
     * (Last.fm, MB, Deezer, iTunes, Discogs, …) have no useful Thai catalog —
     * Find empty fields and enrich must not waste requests on them.
     */
    private fun buildThaiOnlyEngine(config: EnrichmentConfig = EnrichmentConfig()): EnrichmentEngine {
        val http = DefaultHttpClient(
            userAgent = "Slotify/0.3.7 (local music player; metadata speed-tuned)",
            timeoutMs = 5_000,
            maxRetries = 1,
        )
        return EnrichmentEngine.Builder()
            .addProvider(ThaiMusicTimelineProvider(thaimusApiKey, http, RateLimiter(6_000)))
            .config(config)
            .build()
    }

    /** Types worth requesting on a Thai track (TMT only supplies track metadata). */
    private val thaiWanted = setOf(EnrichmentType.TRACK_METADATA)

    private val engine: EnrichmentEngine by lazy { buildEngine() }
    private val thaiOnlyEngine: EnrichmentEngine by lazy { buildThaiOnlyEngine() }

    /**
     * Artist browse engine **without MusicBrainz**. Identity resolution is off;
     * Last.fm (bio/photo by name) + Wikipedia (title = artist name) + Deezer
     * (photo by name) answer without waiting on MB.
     */
    private val artistBrowseEngine: EnrichmentEngine by lazy {
        val http = DefaultHttpClient(
            userAgent = "Slotify/0.3.7 (local music player; artist browse)",
            timeoutMs = 5_000,
            maxRetries = 1,
        )
        val wikidataLimiter = RateLimiter(100)
        EnrichmentEngine.Builder()
            .addProvider(LastFmProvider(lastfmApiKey, http, RateLimiter(200)))
            .addProvider(DeezerProvider(http))
            .addProvider(WikipediaProvider(http, RateLimiter(100), wikidataLimiter))
            .config(EnrichmentConfig(enableIdentityResolution = false))
            .build()
    }

    private val wanted = setOf(
        EnrichmentType.ALBUM_ART,
        EnrichmentType.LYRICS_PLAIN,
        EnrichmentType.LYRICS_SYNCED,
        EnrichmentType.GENRE,
        EnrichmentType.TRACK_METADATA,
        EnrichmentType.RELEASE_DATE,
    )

    /**
     * Fetch metadata for a track and persist it to [store].
     * Returns the stored entry, or null when enrichment fails entirely.
     *
     * [album] is a *preferred* name from tags/import/sourcing — it wins over
     * any provider guess and is never replaced by one. The provider album is
     * used only when no known name exists, and compilation-looking titles
     * are dropped on both the query and the store path. An existing entry is
     * merged (rejection flags, art, lyrics, genres survive a re-fetch).
     */
    suspend fun enrichTrack(
        trackKey: String,
        title: String,
        artist: String,
        album: String? = null,
        isrc: String = "",
    ): TrackMetadata? = try {
        val existing = store.get(trackKey)
        val banned = existing?.albumRejectedName?.trim()?.takeIf { it.isNotEmpty() }
        fun allowed(name: String?): String? {
            val t = name?.trim() ?: return null
            if (t.isEmpty()) return null
            if (isCompilationAlbumName(t)) return null
            if (banned != null && t.equals(banned, ignoreCase = true)) return null
            return t
        }
        val preferred = allowed(album)
        val queryAlbum = when {
            existing?.albumLocked == true -> existing.album.takeIf { it.isNotBlank() }
            else -> preferred ?: allowed(existing?.album)
        }
        // Manual/edited artist wins; a stored "Unknown artist" never does —
        // prefer the known query artist so providers are not sent a placeholder.
        val storedArtist = knownArtistName(existing?.artist)
            ?: knownArtistName(artist)
            ?: artist.trim().takeIf { it.isNotEmpty() }
            ?: artist
        // Thai detection: Thai script in title/artist/album, or a manual mark.
        val isThai = existing?.isThai == true ||
            looksThai(title = title, artist = storedArtist, album = queryAlbum)
        val identifiers = EnrichmentIdentifiers(
            isrc = isrc.takeIf { it.isNotBlank() },
            extra = if (isThai) {
                mapOf(ThaiMusicTimelineProvider.FLAG_IS_THAI to "1")
            } else {
                emptyMap()
            },
        )

        // Thai tracks: never hit Last.fm / MB / Deezer / iTunes / Discogs.
        // With a TMT key → Thai-only engine; without → store what we know, no network.
        if (isThai && !shouldUseThaiOnlyEnrichment(isThai, thaimusApiKey())) {
            val base = existing ?: TrackMetadata(trackKey = trackKey)
            // Tags/filename seed only — never replace a stored title/artist
            // (same rule as the network path below).
            val visibleTitle = existing?.title?.trim()?.takeIf { it.isNotEmpty() }
            val visibleArtist = com.slotify.app.metadata.knownArtistName(existing?.artist)
            store.put(
                base.copy(
                    trackKey = trackKey,
                    title = visibleTitle ?: stripOfficialNoise(title),
                    artist = visibleArtist ?: storedArtist,
                    album = when {
                        existing?.albumLocked == true -> existing.album
                        existing?.albumRejected == true -> existing.album
                        preferred != null -> preferred
                        !existing?.album.isNullOrBlank() -> existing.album
                        else -> base.album
                    },
                    isThai = true,
                ),
            )
            return store.get(trackKey)
        }

        val activeEngine = if (isThai) thaiOnlyEngine else engine
        val activeWanted = if (isThai) thaiWanted else wanted
        val profile = activeEngine.trackProfile(
            title = searchTitle(title),
            artist = storedArtist,
            album = queryAlbum,
            // ISRC pins MusicBrainz to the exact recording — without it the
            // search lands on various-artists compilations and their covers.
            identifiers = identifiers,
            types = activeWanted,
            forceRefresh = true,
        )
        // Title-only search: identity suggestions often carry the credited artist.
        val resolvedArtist = when {
            knownArtistName(storedArtist) != null -> storedArtist
            else -> profile.suggestions
                .mapNotNull { s -> s.artist?.trim()?.takeIf { knownArtistName(it) != null } }
                .firstOrNull()
                ?: profile.credits?.credits
                    ?.mapNotNull { c -> c.name.trim().takeIf { knownArtistName(it) != null } }
                    ?.firstOrNull()
                ?: storedArtist
        }
        val lyrics = profile.lyrics
        val providerAlbum = allowed(profile.trackMetadata?.albumTitle)
        val storedAlbum = when {
            existing?.albumLocked == true -> existing.album
            existing?.albumRejected == true -> existing.album
            preferred != null -> preferred
            !existing?.album.isNullOrBlank() && allowed(existing.album) != null -> existing.album
            else -> providerAlbum ?: ""
        }
        val newLyrics = lyrics?.syncedLyrics ?: lyrics?.plainLyrics
        val newGenres = profile.genres.map { it.name }
        val thaiDisambiguation = profile.trackMetadata?.disambiguation
        val year = com.slotify.app.data.parseReleaseYear(profile.results.releaseDate())
            ?: parseThaiDisambiguationYear(thaiDisambiguation)
            ?: profile.suggestions.mapNotNull { it.year }.maxOrNull()
            ?: existing?.year
        val artUrl = if (existing?.artworkRejected == true) {
            null
        } else {
            profile.artwork?.url ?: existing?.artworkUrl
        }
        val thaiHit = (profile.results.result(EnrichmentType.TRACK_METADATA) as? EnrichmentResult.Success)
            ?.takeIf { it.provider == "thaimus" }
        val thaiUrl = if (thaiHit != null) {
            extractHttpUrl(thaiDisambiguation) ?: existing?.thaiSourceUrl
        } else {
            existing?.thaiSourceUrl
        }
        // Tags/filename are only a pre-store seed — once a field is stored,
        // fill blanks only (never replace a visible title/artist/album).
        val visibleTitle = existing?.title?.trim()?.takeIf { it.isNotEmpty() }
        val visibleArtist = com.slotify.app.metadata.knownArtistName(existing?.artist)
        store.put(
            TrackMetadata(
                trackKey = trackKey,
                isrc = isrc.ifBlank { existing?.isrc ?: "" },
                // Keep a visible title; otherwise drop (Audio)/(Official) noise
                // from the search title. Remaster wording stays for queries.
                title = visibleTitle ?: stripOfficialNoise(title),
                artist = visibleArtist ?: resolvedArtist,
                album = storedAlbum,
                artworkUrl = artUrl,
                artworkProvider = if (artUrl == null) {
                    if (existing?.artworkRejected == true) null else existing?.artworkProvider
                } else {
                    artworkProviderOf(artUrl)
                },
                albumRejected = existing?.albumRejected ?: false,
                albumRejectedName = existing?.albumRejectedName,
                albumLocked = existing?.albumLocked ?: false,
                artworkRejected = existing?.artworkRejected ?: false,
                lyrics = newLyrics ?: existing?.lyrics,
                genres = newGenres.ifEmpty { existing?.genres ?: emptyList() },
                year = year,
                isThai = isThai,
                thaiSourceUrl = thaiUrl,
            ),
        )
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    /**
     * Re-fetch artwork from the provider that did NOT supply the rejected
     * image (priority override + forceRefresh). Also returns a fresh album
     * title when the alternate pass finds one. Null when nothing new.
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
        val alternate = buildEngine(
            EnrichmentConfig(
                minConfidence = 0.35f,
                priorityOverrides = mapOf(
                    other to mapOf(EnrichmentType.ALBUM_ART to 0),
                    triedProvider to mapOf(EnrichmentType.ALBUM_ART to 100),
                ),
            ),
        )
        val profile = alternate.trackProfile(
            title = searchTitle(title),
            artist = artist,
            album = album,
            identifiers = EnrichmentIdentifiers(isrc = isrc.takeIf { it.isNotBlank() }),
            types = setOf(EnrichmentType.ALBUM_ART, EnrichmentType.TRACK_METADATA),
            forceRefresh = true,
        )
        val url = profile.artwork?.url ?: return null
        ArtworkRefetch(
            artworkUrl = url,
            provider = artworkProviderOf(url) ?: other,
            albumTitle = profile.trackMetadata?.albumTitle,
        )
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    /**
     * forceRefresh pass over every art provider (Cover Art Archive, iTunes,
     * Deezer) for a track that came back with no artwork at all.
     */
    suspend fun searchArtworkAnywhere(
        title: String,
        artist: String,
        album: String?,
        isrc: String,
    ): ArtworkRefetch? = try {
        // Self-titled albums: providers need the artist name, not “Self Titled”.
        val albumQuery = albumArtQueryTitle(album, artist)
        // Manual exhaustive pass: accept weaker matches (reject button exists).
        val profile = buildEngine(EnrichmentConfig(minConfidence = 0.35f)).trackProfile(
            title = searchTitle(title),
            artist = artist,
            album = albumQuery,
            identifiers = EnrichmentIdentifiers(isrc = isrc.takeIf { it.isNotBlank() }),
            types = setOf(EnrichmentType.ALBUM_ART, EnrichmentType.TRACK_METADATA),
            forceRefresh = true,
        )
        val url = profile.artwork?.url ?: return null
        ArtworkRefetch(
            artworkUrl = url,
            provider = artworkProviderOf(url) ?: "unknown",
            albumTitle = profile.trackMetadata?.albumTitle,
        )
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    /**
     * Fetch only the provider-confirmed album name (TRACK_METADATA — no
     * artwork) and merge it into the stored entry. Null when nothing found.
     *
     * The engine answers TRACK_METADATA from the highest-priority provider
     * that succeeds (MusicBrainz → Deezer → LRCLIB). If that name is a
     * compilation, the previously rejected title, or blank, it is discarded
     * and **that provider is demoted** so the next one is asked — otherwise
     * a single bad MusicBrainz hit would end the search with nothing.
     *
     * Compilation titles and [TrackMetadata.albumRejectedName] are never
     * accepted. Clears [TrackMetadata.albumRejected] when a name sticks.
     * No album hint is sent. A locked album is returned as-is and not rewritten.
     * Deliberately **no discography fallback** (an artist album list cannot
     * say which album this recording is on).
     *
     * [onProgress] names the sources in play for the info panel.
     */
    suspend fun backfillAlbum(
        trackKey: String,
        title: String,
        artist: String,
        isrc: String,
        onProgress: (String) -> Unit = {},
    ): String? = try {
        val existing = store.get(trackKey)
        if (existing?.albumLocked == true) {
            return existing.album.takeIf { it.isNotBlank() }
        }
        val banned = existing?.albumRejectedName?.trim()?.takeIf { it.isNotEmpty() }
        fun acceptable(name: String?): String? {
            val t = name?.trim() ?: return null
            if (t.isEmpty()) return null
            if (isCompilationAlbumName(t)) return null
            if (banned != null && t.equals(banned, ignoreCase = true)) return null
            return t
        }

        // Thai (manual mark or script in title/artist) → TMT only — same
        // routing as enrichTrack. Western catalogs have no useful Thai album.
        val isThai = existing?.isThai == true ||
            looksThai(title = title, artist = artist, album = existing?.album)
        if (isThai) {
            if (!shouldUseThaiOnlyEnrichment(true, thaimusApiKey())) {
                onProgress("Album search: Thai Music Timeline needs an API key")
                return null
            }
            onProgress("Album search: Thai Music Timeline…")
            val profile = thaiOnlyEngine.trackProfile(
                title = searchTitle(title),
                artist = artist,
                identifiers = EnrichmentIdentifiers(
                    isrc = isrc.takeIf { it.isNotBlank() },
                    extra = mapOf(ThaiMusicTimelineProvider.FLAG_IS_THAI to "1"),
                ),
                types = thaiWanted,
                forceRefresh = true,
            )
            val hit = acceptable(profile.trackMetadata?.albumTitle) ?: return null
            existing?.let {
                store.put(it.copy(album = hit, albumRejected = false, isThai = true))
            }
            return hit
        }

        // Provider id → demoted priority for TRACK_METADATA (0 = last).
        var demoted: Map<String, Map<EnrichmentType, Int>> = emptyMap()
        var found: String? = null
        for (attempt in 0 until 4) {
            val active = trackMetadataSources().split(" · ")
                .filter { it.isNotBlank() && it !in demoted.keys }
            onProgress(
                if (demoted.isEmpty()) {
                    "Album search: ${active.joinToString(" · ")}…"
                } else {
                    "Album search: next after ${demoted.keys.joinToString(" · ")} " +
                        "(${active.joinToString(" · ")})…"
                },
            )
            val eng = if (demoted.isEmpty()) {
                engine
            } else {
                buildEngine(EnrichmentConfig(priorityOverrides = demoted))
            }
            val profile = eng.trackProfile(
                title = searchTitle(title),
                artist = artist,
                identifiers = EnrichmentIdentifiers(isrc = isrc.takeIf { it.isNotBlank() }),
                types = setOf(EnrichmentType.TRACK_METADATA),
                forceRefresh = true,
            )
            val hit = acceptable(profile.trackMetadata?.albumTitle)
            if (hit != null) {
                found = hit
                break
            }
            // Usable name missing (blank / compilation / banned) — demote the
            // provider that answered and ask the next one.
            val provider = (profile.results.result(EnrichmentType.TRACK_METADATA)
                as? EnrichmentResult.Success)?.provider
                ?: break
            if (provider in demoted) break
            demoted = demoted + (provider to mapOf(EnrichmentType.TRACK_METADATA to 0))
        }
        if (found == null) return null
        val albumName = found
        existing?.let {
            store.put(it.copy(album = albumName, albumRejected = false))
        }
        albumName
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    /** TRACK_METADATA sources on this engine, best priority first. */
    private fun trackMetadataSources(): String = buildList {
        add("Last.fm")
        add("Deezer")
        add("MusicBrainz")
        add("LRCLIB")
    }.joinToString(" · ")

    /**
     * Artist photo + optional bio for Library Artist view.
     * Uses [artistBrowseEngine] only — **no MusicBrainz**. Last.fm (bio/photo
     * by name), Wikipedia (title = artist name), Deezer (photo by name).
     * [forceRefresh] bypasses the engine cache (explicit button retry).
     */
    suspend fun fetchArtistLookup(
        name: String,
        forceRefresh: Boolean = false,
    ): ArtistLookup = try {
        val trimmed = name.trim()
        if (trimmed.isEmpty() || trimmed.equals("Unknown artist", ignoreCase = true)) {
            return ArtistLookup.EMPTY
        }
        val profile = artistBrowseEngine.artistProfile(
            name = searchTitle(trimmed),
            // Pre-seed the wiki title so Wikipedia never waits on identity/MB.
            identifiers = EnrichmentIdentifiers(wikipediaTitle = trimmed),
            types = setOf(EnrichmentType.ARTIST_PHOTO, EnrichmentType.ARTIST_BIO),
            forceRefresh = forceRefresh,
        )
        ArtistLookup(
            photoUrl = profile.photo?.url,
            bio = profile.bio?.text?.takeIf { it.isNotBlank() },
            bioSource = profile.bio?.source,
        )
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        ArtistLookup.EMPTY
    }

    /** Convenience: photo URL only. */
    suspend fun fetchArtistPhoto(name: String): String? = fetchArtistLookup(name).photoUrl

    /**
     * Album cover for Library album rows. Existing CAA/iTunes/Deezer path
     * via album profile; null when no provider has art.
     */
    suspend fun fetchAlbumArt(title: String, artist: String): String? = try {
        val album = title.trim()
        if (album.isEmpty() || album.equals(UNKNOWN_ALBUM_BROWSE, ignoreCase = true)) {
            return null
        }
        // “Self Titled” → query as the artist name (eponymous release).
        val query = albumArtQueryTitle(album, artist)
        if (query.isEmpty()) return null
        val profile = engine.albumProfile(
            title = query,
            artist = artist.trim(),
            types = setOf(EnrichmentType.ALBUM_ART),
        )
        profile.artwork?.url
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    private companion object {
        const val UNKNOWN_ALBUM_BROWSE = "Unknown album"
    }
}

/** Result of an artist metadata lookup (photo + Wikipedia-style bio). */
data class ArtistLookup(
    val photoUrl: String? = null,
    val bio: String? = null,
    val bioSource: String? = null,
) {
    companion object {
        val EMPTY = ArtistLookup()
    }
}
