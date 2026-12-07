package com.slotify.app.data

import com.slotify.app.metadata.artistListOf
import com.slotify.app.platform.nowEpochMs
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable

/** Legacy single-file store (migrated once into [METADATA_DIR] shards). */
const val METADATA_FILE = "metadata.json"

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
 * library in one parse. First access migrates legacy `metadata.json` once
 * (background-friendly if the caller hops threads); after that [get]/[put]
 * only touch a single shard.
 *
 * Playback loads audio first ([AppState.playAt] → player.load), then looks up
 * this store — browse UI can still [get] cheaply per key without a 1.8 MB parse.
 */
class MetadataStore(
    private val readShard: (name: String) -> String?,
    private val writeShard: (name: String, content: String) -> Unit,
    private val now: () -> Long,
    private val readLegacy: () -> String? = { null },
    private val clearLegacy: () -> Unit = {},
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
    private var migrated = false

    private val _revision = MutableStateFlow(0)
    val revision: StateFlow<Int> = _revision.asStateFlow()

    /**
     * First-run split of legacy `metadata.json` into shards.
     *
     * **Shards win.** Legacy is a backup only: every launch re-reads it while
     * [migrated] is in-memory, so a full rewrite from legacy would revert every
     * curated edit made after the split (and drop shard keys legacy never had).
     * Merge policy: fill **missing** keys only; never overwrite an existing
     * shard entry. Mark migrated once every legacy key has been considered.
     */
    private fun ensureMigrated() {
        if (migrated) return
        val legacy = runCatching { readLegacy() }.getOrNull()
        if (legacy.isNullOrBlank()) {
            migrated = true
            return
        }
        val doc = runCatching { json.decodeFromString<MetadataDocument>(legacy) }.getOrNull()
        if (doc == null || doc.tracks.isEmpty()) {
            // Unreadable legacy — do not mark migrated (retry next launch).
            return
        }
        // bucket → full map (existing shard content + any missing legacy fills)
        val dirty = HashMap<String, MutableMap<String, TrackMetadata>>()
        var filled = 0
        for ((k, v) in doc.tracks) {
            val name = metadataShardName(k, shardCount)
            val map = dirty.getOrPut(name) {
                // Prefer this session’s cache; else re-read disk so we merge
                // into real shard content, not a blank map.
                shardCache[name]?.let { return@getOrPut it } ?: run {
                    readShard(name)?.let { text ->
                        runCatching { json.decodeFromString<MetadataDocument>(text) }
                            .getOrNull()?.tracks?.toMutableMap()
                    } ?: mutableMapOf()
                }
            }
            if (map[k] == null) {
                map[k] = v
                filled++
            }
        }
        var wrote = 0
        for ((name, map) in dirty) {
            // Keep cache consistent with what we are about to write.
            shardCache[name] = map
            val ok = runCatching {
                writeShard(
                    name,
                    json.encodeToString(MetadataDocument.serializer(), MetadataDocument(map)),
                )
            }.isSuccess
            if (ok) wrote++
        }
        // Only lock when every touched shard landed — otherwise retry next launch.
        // filled == 0 means shards already had every legacy key (pure backup).
        if (wrote == dirty.size) {
            migrated = true
            // Shards are authoritative — drop the obsolete monolith so the next
            // launch cannot re-import it (and so it stops confusing backups).
            runCatching { clearLegacy() }
            println(
                "SlotifyMeta: legacy merge ok — filled=$filled shards=${dirty.size} " +
                    "(existing shard entries kept; metadata.json removed)",
            )
        }
    }

    /** Public: run legacy split on a background thread (call once at bootstrap). */
    fun migrateLegacyIfNeeded() {
        runCatching { ensureMigrated() }
        // One-shot bootstrap diagnostic (logcat / desktop stdout).
        runCatching {
            var present = 0
            for (i in 0 until shardCount) {
                val name = "$METADATA_DIR/%02x.json".format(i)
                if (readShard(name) != null) present++
            }
            val legacyHere = runCatching { readLegacy() }.getOrNull()?.isNotBlank() == true
            println("SlotifyMeta: shards=$present/$shardCount legacy=$legacyHere")
        }
    }

    private fun shardFor(trackKey: String): MutableMap<String, TrackMetadata> {
        ensureMigrated()
        val name = metadataShardName(trackKey, shardCount)
        shardCache[name]?.let { return it }
        val map = readShard(name)?.let { text ->
            runCatching { json.decodeFromString<MetadataDocument>(text) }.getOrNull()?.tracks
                ?.toMutableMap()
        } ?: mutableMapOf()
        shardCache[name] = map
        return map
    }

    fun get(trackKey: String): TrackMetadata? = synchronized(lock) {
        shardFor(trackKey)[trackKey]
    }

    fun put(meta: TrackMetadata): TrackMetadata = synchronized(lock) {
        val stored = meta.copy(
            fetchedAtEpochMs = if (meta.fetchedAtEpochMs > 0) meta.fetchedAtEpochMs else now(),
        )
        val map = shardFor(stored.trackKey)
        map[stored.trackKey] = stored
        persistShard(stored.trackKey)
        _revision.value = _revision.value + 1
        stored
    }

    fun clear() {
        ensureMigrated()
        for (i in 0 until shardCount) {
            val hex = "%02x".format(i)
            val fileName = "$METADATA_DIR/$hex.json"
            shardCache[fileName] = mutableMapOf()
            runCatching {
                writeShard(
                    fileName,
                    json.encodeToString(MetadataDocument.serializer(), MetadataDocument()),
                )
            }
        }
        _revision.value = _revision.value + 1
    }

    private fun persistShard(trackKey: String) {
        val name = metadataShardName(trackKey, shardCount)
        val map = shardCache[name] ?: return
        runCatching {
            writeShard(name, json.encodeToString(MetadataDocument.serializer(), MetadataDocument(map)))
        }
    }

    /**
     * Number of tracks across **cached** shards only (tests / diagnostics).
     * Does not force-load every shard.
     */
    fun cachedTrackCount(): Int = shardCache.values.sumOf { it.size }
}

/** Production store: sharded under `metadata/`, migrates from `metadata.json`. */
fun appMetadataStore(): MetadataStore = MetadataStore(
    readShard = { name -> AppFiles.readTextOrNull(name) },
    writeShard = { name, content -> AppFiles.writeText(name, content) },
    now = { nowEpochMs() },
    readLegacy = { AppFiles.readTextOrNull(METADATA_FILE) },
    clearLegacy = {
        runCatching {
            val f = java.io.File(AppFiles.dataDirPath(), METADATA_FILE)
            if (f.isFile) f.delete()
        }
    },
)
