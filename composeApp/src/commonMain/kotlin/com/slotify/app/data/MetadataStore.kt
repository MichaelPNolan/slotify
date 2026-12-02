package com.slotify.app.data

import com.slotify.app.platform.nowEpochMs
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

const val METADATA_FILE = "metadata.json"

/**
 * Non-mandatory sidecar metadata for a track — fetched from MusicMeta
 * providers (keyless: MusicBrainz, Cover Art Archive, LRCLIB, iTunes).
 * Keyed by trackKey (not path) so it survives file swaps and re-downloads.
 */
@Serializable
data class TrackMetadata(
    val trackKey: String,
    val isrc: String = "",
    val title: String = "",
    val artist: String = "",
    val album: String = "",
    val artworkUrl: String? = null,
    /** Provider that supplied [artworkUrl] (e.g. "coverartarchive", "itunes"). */
    val artworkProvider: String? = null,
    /** User rejected the album name — never display or query with it again. */
    val albumRejected: Boolean = false,
    /**
     * The title the user rejected (kept after [albumRejected] clears the
     * display name) so a later search cannot accept the same name twice.
     */
    val albumRejectedName: String? = null,
    /**
     * User locked the album name — every automated write (enrich, backfill,
     * discography, tag sync, artwork-refetch album fill) leaves [album] alone.
     * Manual edit and reject still work; reject clears the lock.
     */
    val albumLocked: Boolean = false,
    /** User rejected the fetched artwork — never fetch or cache art again. */
    val artworkRejected: Boolean = false,
    val lyrics: String? = null,
    val genres: List<String> = emptyList(),
    /** Release year (YYYY) when a provider supplied a release date. */
    val year: Int? = null,
    /**
     * Thai music piece — set when filename/title/artist contains Thai script,
     * or marked manually. Routes metadata search toward Thai Music Timeline.
     */
    val isThai: Boolean = false,
    /** Credit/link for Thai Music Timeline when that source answered. */
    val thaiSourceUrl: String? = null,
    val fetchedAtEpochMs: Long = 0L,
)

@Serializable
data class MetadataDocument(
    val tracks: Map<String, TrackMetadata> = emptyMap(),
)

/** App-private `metadata.json` — trackKey → enriched sidecar metadata. */
class MetadataStore(
    private val read: () -> String?,
    private val write: (String) -> Unit,
    private val now: () -> Long,
) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private var doc: MetadataDocument? = null

    private val _revision = MutableStateFlow(0)
    val revision: StateFlow<Int> = _revision.asStateFlow()

    fun load(): MetadataDocument {
        doc?.let { return it }
        val parsed = read()?.let { text ->
            runCatching { json.decodeFromString<MetadataDocument>(text) }.getOrNull()
        } ?: MetadataDocument()
        doc = parsed
        return parsed
    }

    fun get(trackKey: String): TrackMetadata? = load().tracks[trackKey]

    fun put(meta: TrackMetadata): TrackMetadata {
        val stored = meta.copy(fetchedAtEpochMs = if (meta.fetchedAtEpochMs > 0) meta.fetchedAtEpochMs else now())
        val d = load()
        doc = d.copy(tracks = d.tracks + (stored.trackKey to stored))
        persist()
        _revision.value = _revision.value + 1
        return stored
    }

    fun clear() {
        doc = MetadataDocument()
        persist()
    }

    private fun persist() {
        val d = load()
        runCatching { write(json.encodeToString(MetadataDocument.serializer(), d)) }
    }
}

/** Production store bound to [AppFiles] (`metadata.json`). */
fun appMetadataStore(): MetadataStore = MetadataStore(
    read = { AppFiles.readTextOrNull(METADATA_FILE) },
    write = { AppFiles.writeText(METADATA_FILE, it) },
    now = { nowEpochMs() },
)
