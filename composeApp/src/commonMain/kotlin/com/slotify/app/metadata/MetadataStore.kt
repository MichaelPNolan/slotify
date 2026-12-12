package com.slotify.app.metadata

import com.slotify.app.data.AppFiles
import com.slotify.app.data.AppJson


import com.slotify.app.platform.nowEpochMs
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable

/** Directory under AppFiles for sharded metadata (`metadata/00.json` …). */
const val METADATA_DIR = "metadata"

/** Power of two — enough that each shard stays small (~50–80 KB at 2k tracks). */
const val METADATA_SHARD_COUNT = 32

/**
 * Stable shard for a trackKey (simple string hash, always in 0 until count).
 * Same key always hits the same file — no full-document parse on get().
 */
fun metadataShardName(trackKey: String, shardCount: Int = METADATA_SHARD_COUNT): String {
    var h = 0
    for (ch in trackKey) {
        h = 31 * h + ch.code
    }
    val idx = (h % shardCount + shardCount) % shardCount
    return "$METADATA_DIR/%02x.json".format(idx)
}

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
    /**
     * Display artist — multi-credit joined with `"; "` (rule: 1:1 track→artist
     * JSON string). Prefer [artists] for queries / Artists-view fan-out.
     */
    val artist: String = "",
    /**
     * Parsed individual artists (no friends/feat tokens). Empty on legacy rows
     * until the next write re-parses [artist]. Display still uses [artist].
     */
    val artists: List<String> = emptyList(),
    /**
     * True once [artist] has been parsed into [artists] with 2+ credits.
     * Set on info-panel open (and on artist edits) — never inferred at read
     * time without a write so JSON stays the single source of truth.
     */
    val multiArtist: Boolean = false,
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

/**
 * Write display [TrackMetadata.artist] and keep [TrackMetadata.artists] in
 * sync (parsed list, friends stripped). [TrackMetadata.multiArtist] is true
 * when 2+ credits remain after parse. Use on every artist write.
 */
fun TrackMetadata.withArtistField(raw: String): TrackMetadata {
    val cleaned = raw.trim()
    val names = artistListOf(null, cleaned)
    return copy(
        artist = names.joinToString("; ").ifEmpty { cleaned },
        artists = names,
        multiArtist = names.size > 1,
    )
}

/**
 * One-shot parse for info-panel open: fill [TrackMetadata.artists] from
 * [TrackMetadata.artist] when empty, set [TrackMetadata.multiArtist], and
 * leave display [TrackMetadata.artist] as the `"; "` join.
 * Returns null when nothing needs writing (already parsed / blank artist).
 */
fun TrackMetadata.parsedForArtistList(): TrackMetadata? {
    val names = artistListOf(artists, artist)
    if (names.isEmpty()) return null
    val already = artists.isNotEmpty() && multiArtist == (names.size > 1)
    if (already && artists == names) return null
    return copy(
        artist = names.joinToString("; "),
        artists = names,
        multiArtist = names.size > 1,
    )
}

/**
 * Sharded track metadata: **one small JSON per hash bucket**, never the whole
 * library in one parse. [get]/[put] only touch a single shard.
 *
 * Playback loads audio first ([AppCoordinator.playAt] → player.load), then looks up
 * this store — browse UI can still [get] cheaply per key without a 1.8 MB parse.
 */
class MetadataStore(
    private val readShard: (name: String) -> String?,
    private val writeShard: (name: String, content: String) -> Unit,
    private val now: () -> Long,
    private val shardCount: Int = METADATA_SHARD_COUNT,
) {
    private val json = AppJson

    /**
     * Serializes get/put/import so YouTube batch IO and Library UI reads
     * never ConcurrentModification the shard maps.
     */
    private val lock = Any()

    /** shard file name → parsed map (only shards touched this session). */
    private val shardCache = mutableMapOf<String, MutableMap<String, TrackMetadata>>()

    /**
     * >0 while a bulk scan/import runs: [put] updates the in-memory shard,
     * marks it dirty, and skips per-put disk + revision. [endBatch] writes
     * dirty shards **outside** the lock and bumps revision once — otherwise
     * every sidecar import recomputes Artists grouping on Main (ANR).
     */
    private var batchDepth = 0
    private val dirtyShards = LinkedHashSet<String>()

    private val _revision = MutableStateFlow(0)
    val revision: StateFlow<Int> = _revision.asStateFlow()

    /** Begin a multi-put batch (scan sidecar import, etc.). Pair with [endBatch]. */
    fun beginBatch() {
        synchronized(lock) { batchDepth++ }
    }

    /** End batch: flush dirty shards off-lock, then one revision bump. */
    fun endBatch() {
        val toWrite: List<Pair<String, String>>
        val shouldBump: Boolean
        synchronized(lock) {
            if (batchDepth > 0) batchDepth--
            toWrite = dirtyShards.mapNotNull { name ->
                val map = shardCache[name] ?: return@mapNotNull null
                name to json.encodeToString(
                    MetadataDocument.serializer(),
                    MetadataDocument(map),
                )
            }
            dirtyShards.clear()
            shouldBump = batchDepth == 0
        }
        // File IO **outside** lock — Main’s get() must never wait on writeShard.
        for ((name, text) in toWrite) {
            runCatching { writeShard(name, text) }
        }
        if (shouldBump) {
            _revision.value = _revision.value + 1
        }
    }

    /**
     * Ensure [name] is in [shardCache]. Disk read + JSON decode run **outside**
     * [lock] so Main’s get() never waits on a shard load (Library ANR).
     */
    private fun ensureShard(name: String): MutableMap<String, TrackMetadata> {
        synchronized(lock) {
            shardCache[name]?.let { return it }
        }
        val loaded = readShard(name)?.let { text ->
            runCatching { json.decodeFromString<MetadataDocument>(text) }.getOrNull()?.tracks
                ?.toMutableMap()
        } ?: mutableMapOf()
        synchronized(lock) {
            // Another thread may have won the load — keep the first cache entry.
            return shardCache.getOrPut(name) { loaded }
        }
    }

    private fun shardFor(trackKey: String): MutableMap<String, TrackMetadata> =
        ensureShard(metadataShardName(trackKey, shardCount))

    fun get(trackKey: String): TrackMetadata? =
        ensureShard(metadataShardName(trackKey, shardCount))[trackKey]

    /**
     * Remove one key (supersession after folding into a canonical key).
     * Disk write + revision follow the same rules as [put].
     */
    fun delete(trackKey: String): Boolean {
        val name = metadataShardName(trackKey, shardCount)
        val map = ensureShard(name)
        val removed: Boolean
        synchronized(lock) {
            removed = map.remove(trackKey) != null
            if (removed && batchDepth > 0) dirtyShards.add(name)
        }
        if (removed && batchDepth == 0) {
            val snapshot = synchronized(lock) { HashMap(map) }
            val payload = json.encodeToString(
                MetadataDocument.serializer(),
                MetadataDocument(snapshot),
            )
            runCatching { writeShard(name, payload) }
            _revision.value = _revision.value + 1
        }
        return removed
    }

    /**
     * Every track row across **all** shards (forces load of uncached shards).
     * Used only by the one-shot key-upgrade pass — not by UI hot paths.
     */
    fun allEntries(): List<TrackMetadata> {
        val out = ArrayList<TrackMetadata>()
        for (i in 0 until shardCount) {
            val name = "$METADATA_DIR/%02x.json".format(i)
            out.addAll(ensureShard(name).values)
        }
        return out
    }

    /**
     * Insert/update one row. Disk write and revision bump happen **outside**
     * [lock] so UI `get()` never blocks on file IO (Android ANR).
     * During [beginBatch]..[endBatch]: memory-only + dirty mark; one flush.
     */
    fun put(meta: TrackMetadata): TrackMetadata {
        val stored = meta.copy(
            fetchedAtEpochMs = if (meta.fetchedAtEpochMs > 0) meta.fetchedAtEpochMs else now(),
        )
        val name = metadataShardName(stored.trackKey, shardCount)
        val map = ensureShard(name)
        val inBatch: Boolean
        synchronized(lock) {
            map[stored.trackKey] = stored
            inBatch = batchDepth > 0
            if (inBatch) dirtyShards.add(name)
        }
        if (!inBatch) {
            // Encode from a snapshot outside the lock (shard maps can be large).
            val snapshot = synchronized(lock) { HashMap(map) }
            val payload = json.encodeToString(
                MetadataDocument.serializer(),
                MetadataDocument(snapshot),
            )
            runCatching { writeShard(name, payload) }
            _revision.value = _revision.value + 1
        }
        return stored
    }

    fun clear() {
        val empties: List<Pair<String, String>>
        synchronized(lock) {
            for (i in 0 until shardCount) {
                val hex = "%02x".format(i)
                shardCache["$METADATA_DIR/$hex.json"] = mutableMapOf()
            }
            empties = (0 until shardCount).map { i ->
                val fileName = "$METADATA_DIR/%02x.json".format(i)
                fileName to json.encodeToString(
                    MetadataDocument.serializer(),
                    MetadataDocument(),
                )
            }
        }
        for ((name, text) in empties) {
            runCatching { writeShard(name, text) }
        }
        _revision.value = _revision.value + 1
    }

    /**
     * Number of tracks across **cached** shards only (tests / diagnostics).
     * Does not force-load every shard.
     */
    fun cachedTrackCount(): Int = shardCache.values.sumOf { it.size }
}

/** Production store: sharded under `metadata/`. */
fun appMetadataStore(): MetadataStore = MetadataStore(
    readShard = { name -> AppFiles.readTextOrNull(name) },
    writeShard = { name, content -> AppFiles.writeText(name, content) },
    now = { nowEpochMs() },
)
