package com.slotify.app.metadata

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * One metadata source’s contribution to a fetch (fields only — no file IO).
 * Providers never write the store; the manager / façade decides.
 */
data class ProviderFetch(
    val sourceId: String,
    val title: String? = null,
    val artist: String? = null,
    val artists: List<String> = emptyList(),
    val album: String? = null,
    val isrc: String? = null,
    val genres: List<String> = emptyList(),
    val releaseDate: String? = null,
    val year: Int? = null,
    val disambiguation: String? = null,
    val lyrics: String? = null,
    val artworkUrl: String? = null,
    /** Artist lead / bio (Wikipedia extract). Not stored on tracks. */
    val artistBio: String? = null,
    /** Suggested years from identity/search (origin-year preference uses max when no releaseDate). */
    val suggestionYears: List<Int> = emptyList(),
    /** Extra provenance for the façade (e.g. thai source URL). */
    val thaiSourceUrl: String? = null,
)

/** Query for a sequential multi-source fetch. */
data class MetadataFetchQuery(
    val title: String,
    val artist: String,
    val album: String? = null,
    val isrc: String = "",
    val isThai: Boolean = false,
    /** Which metadata kinds the caller wants (opaque to the manager; providers interpret). */
    val wantAlbumArt: Boolean = true,
    val wantLyrics: Boolean = true,
    val wantGenres: Boolean = true,
    val wantTrackMetadata: Boolean = true,
    val wantReleaseDate: Boolean = true,
    val wantArtistPhoto: Boolean = false,
    val wantArtistBio: Boolean = false,
    val forceRefresh: Boolean = true,
    /** User-initiated vs auto — forwarded to providers (Wikipedia rate lane). */
    val priority: MetadataPriority = MetadataPriority.Background,
)

/**
 * A pluggable metadata source. Implementations call **their** HTTP path
 * (never Spotify ktor) and return fields — they do not touch [MetadataStore].
 *
 * Sequential S8: the manager awaits one provider at a time (D5).
 * Future: concurrent searches of metadata APIs across sources.
 */
interface MetadataProvider {
    val id: String

    /** False when a required key is blank or the source is disabled. */
    fun isAvailable(): Boolean = true

    /**
     * Fetch fields for [query]. Return null when this source has no answer
     * (not an error). Throw on transport failure so the manager can record status.
     */
    suspend fun fetch(query: MetadataFetchQuery): ProviderFetch?
}

/**
 * M2+ metadata façade: **fetch** (enabled sources, priority order) →
 * **normalize** → return fields; **load** reads shards (then sidecar when the
 * caller supplies a path resolver).
 *
 * Curated writes stay on AppCoordinator `putMetaWithSidecar`. Auto fill-blank after
 * fetch may use [putNormalized] — never overwrite non-blank stored title/artist.
 *
 * Concurrency: one track at a time is OK for now (D5). Future: concurrent
 * searches of metadata APIs (do not build multi-provider fan-out until approved).
 */
class MetadataManager(
    private val store: MetadataStore,
    private val sourceStates: () -> List<MetadataSourceState> = { emptyList() },
    private val keys: () -> SourceKeys = { SourceKeys() },
    /** Optional path → sidecar best-effort read (desktop/Android wiring supplies this). */
    private val sidecarLookup: (trackKey: String) -> TrackMetadata? = { null },
) {
    data class SourceKeys(
        val lastfmApiKey: String = "",
        val discogsToken: String = "",
        val thaimusApiKey: String = "",
    )

    private val providers = LinkedHashMap<String, MetadataProvider>()

    fun register(provider: MetadataProvider) {
        providers[provider.id] = provider
    }

    /** Shards first, then sidecar fallback (redundancy). */
    fun load(trackKey: String): TrackMetadata? =
        store.get(trackKey) ?: sidecarLookup(trackKey)

    /**
     * Sequential fetch over enabled sources in priority order.
     * First non-null provider fields win per field (fill-blank merge across sources).
     * Applies [normalizeFields] before returning.
     *
     * [onSourceStart] fires with the catalog display name **immediately before**
     * each eligible provider runs — blue progress shows one source at a time
     * (S8c; sequential order is the point for testing).
     *
     * [stopWhen] — after each hit, if the merged fields satisfy the predicate,
     * return immediately (Find album / art must not walk every provider after
     * a hit; that looked like a hung search).
     *
     * Future: concurrent searches of metadata APIs.
     */
    suspend fun fetch(
        query: MetadataFetchQuery,
        onSourceStart: (displayName: String) -> Unit = {},
        stopWhen: (NormalizedFields) -> Boolean = { false },
    ): Pair<List<ProviderFetch>, NormalizedFields> {
        val k = keys()
        val ordered = enabledSourcesInPriorityOrder(sourceStates())
            .filter { st ->
                val src = MetadataSource.fromId(st.id) ?: return@filter true
                sourceHasKey(src, k.lastfmApiKey, k.discogsToken, k.thaimusApiKey)
            }
            // Lyrics only come from LRCLIB — run it first when asked so the
            // enrich credit budget is not burned on art/genre sources first.
            .sortedBy { st -> if (query.wantLyrics && st.id == MetadataSource.LRCLIB.id) 0 else 1 }
        val hits = mutableListOf<ProviderFetch>()
        for (state in ordered) {
            val provider = providers[state.id] ?: continue
            if (!provider.isAvailable()) continue
            onSourceStart(MetadataSource.fromId(state.id)?.displayName ?: state.id)
            val hit = try {
                provider.fetch(query)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                // Status is reported by the caller via withSourceStatus; keep fetching.
                continue
            }
            if (hit != null) {
                hits += hit
                val merged = mergeAndNormalize(hits)
                if (stopWhen(merged)) return hits to merged
            }
        }
        return hits to mergeAndNormalize(hits)
    }

    companion object {
        /** Fill-blank merge across sources, then pure normalize. */
        fun mergeAndNormalize(hits: List<ProviderFetch>): NormalizedFields {
            if (hits.isEmpty()) return NormalizedFields()
            val title = hits.firstNotNullOfOrNull { it.title?.takeIf { t -> t.isNotBlank() } }
            // First hit that carries any artist field wins (single string or list).
            val artist = hits.firstNotNullOfOrNull { hit ->
                normalizeArtist(
                    hit.artist,
                    *hit.artists.toTypedArray(),
                ).takeIf { it.isNotBlank() }
            }
            val album = hits.firstNotNullOfOrNull { it.album?.takeIf { t -> t.isNotBlank() } }
            val isrc = hits.firstNotNullOfOrNull { it.isrc?.takeIf { t -> t.isNotBlank() } }
            val genres = hits.firstNotNullOfOrNull { it.genres.takeIf { g -> g.isNotEmpty() } }
            val releaseDate = hits.firstNotNullOfOrNull { it.releaseDate?.takeIf { t -> t.isNotBlank() } }
            val yearHint = hits.firstNotNullOfOrNull { it.year }
            val disambiguation = hits.firstNotNullOfOrNull { it.disambiguation?.takeIf { t -> t.isNotBlank() } }
            val lyrics = hits.firstNotNullOfOrNull { it.lyrics?.takeIf { t -> t.isNotBlank() } }
            val artworkUrl = hits.firstNotNullOfOrNull { it.artworkUrl?.takeIf { t -> t.isNotBlank() } }
            val suggestionYears = hits.flatMap { it.suggestionYears }
            return normalizeFields(
                title = title,
                artist = artist,
                album = album,
                isrc = isrc,
                genres = genres.orEmpty(),
                releaseDate = releaseDate,
                yearHint = yearHint,
                disambiguation = disambiguation,
                suggestionYears = suggestionYears,
                lyrics = lyrics,
                artworkUrl = artworkUrl,
            )
        }

        /**
         * Fill blanks only into [existing] from [fields] — never replace non-blank
         * title/artist (same rule as sidecar merge / curated locks).
         */
        fun applyFetchFillBlank(existing: TrackMetadata?, fields: NormalizedFields, trackKey: String): TrackMetadata {
            val base = existing ?: TrackMetadata(trackKey = trackKey)
            val title = base.title.trim().ifEmpty { fields.title }
            val artist = knownArtistName(base.artist) ?: fields.artist.ifEmpty { base.artist }
            val album = when {
                base.albumLocked -> base.album
                base.album.isNotBlank() -> base.album
                else -> fields.album
            }
            return base.copy(
                trackKey = trackKey,
                title = title,
                artist = artist,
                album = album,
                isrc = base.isrc.ifBlank { fields.isrc },
                artworkUrl = base.artworkUrl ?: fields.artworkUrl,
                lyrics = base.lyrics ?: fields.lyrics,
                genres = base.genres.ifEmpty { fields.genres },
                year = base.year ?: fields.year,
                isThai = base.isThai,
            )
        }
    }

    /** Thin write after fetch (fill-blank). Curated edits stay on AppCoordinator. */
    fun putNormalized(trackKey: String, fields: NormalizedFields) {
        val merged = applyFetchFillBlank(store.get(trackKey), fields, trackKey)
        store.put(merged)
    }

    /** Run [block] on IO — callers from UI should use this for load/fetch. */
    suspend fun <T> onIo(block: suspend () -> T): T = withContext(Dispatchers.IO) { block() }
}
