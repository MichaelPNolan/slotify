package com.slotify.app.data

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * App-private `album_meta.json` — album notes/credits store (not track shards).
 * Same load/save posture as playlists / playback (best-effort parse).
 */
@Serializable
data class AlbumMetaFile(
    val albums: Map<String, AlbumMeta> = emptyMap(),
)

class AlbumMetaStore(
    private val read: () -> String?,
    private val write: (String) -> Unit,
    private val now: () -> Long,
    private val json: Json = Json { ignoreUnknownKeys = true; encodeDefaults = true },
) {
    @Volatile
    private var cache: MutableMap<String, AlbumMeta>? = null

    fun load(): Map<String, AlbumMeta> {
        cache?.let { return it }
        val parsed = runCatching {
            read()?.let { json.decodeFromString<AlbumMetaFile>(it) }
        }.getOrNull()?.albums ?: emptyMap()
        val m = parsed.toMutableMap()
        cache = m
        return m
    }

    fun get(artist: String, album: String): AlbumMeta? = load()[albumMetaKey(artist, album)]

    fun put(meta: AlbumMeta): AlbumMeta {
        val next = meta.copy(fetchedAtEpochMs = if (meta.fetchedAtEpochMs > 0) meta.fetchedAtEpochMs else now())
        val m = load().toMutableMap()
        m[next.key] = next
        cache = m
        write(json.encodeToString(AlbumMetaFile(albums = m)))
        return next
    }

    fun snapshot(): Map<String, AlbumMeta> = load()
}
