package com.slotify.app.data

import com.slotify.app.platform.nowEpochMs
import java.io.File
import java.io.RandomAccessFile
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable

const val FINGERPRINTS_FILE = "fingerprints.json"

/** Bytes hashed from each end of the file (content identity survives rename/move). */
private const val HASH_BYTES = 64 * 1024
private const val HASH_HEX_CHARS = 16

/**
 * Content identity of an audio file: size + hash of the first/last 64KB.
 * Survives rename, move, and path changes; changes when the file changes.
 */
@Serializable
data class TrackFingerprint(
    val sizeBytes: Long,
    val headHash: String,
    val tailHash: String,
) {
    fun sameContent(other: TrackFingerprint?): Boolean =
        other != null &&
            sizeBytes == other.sizeBytes &&
            headHash == other.headHash &&
            tailHash == other.tailHash
}

/**
 * What the file was supposed to contain — stored alongside the fingerprint so
 * a lost file can be searched/downloaded again even with a different fingerprint.
 */
@Serializable
data class TrackTags(
    val title: String = "",
    val artist: String = "",
    val album: String = "",
    val isrc: String = "",
    val durationMs: Long = 0L,
) {
    val isEmpty: Boolean
        get() = title.isBlank() && artist.isBlank() && album.isBlank() && isrc.isBlank()

    companion object {
        fun from(track: com.slotify.app.model.LocalTrack): TrackTags = TrackTags(
            title = track.title ?: "",
            artist = track.artist ?: "",
            album = track.album ?: "",
            isrc = track.isrc ?: "",
            durationMs = track.durationMs ?: 0L,
        )
    }
}

@Serializable
data class FingerprintEntry(
    val path: String,
    val fingerprint: TrackFingerprint,
    val tags: TrackTags = TrackTags(),
    val updatedAt: Long = 0L,
)

@Serializable
data class FingerprintsDocument(
    val tracks: Map<String, FingerprintEntry> = emptyMap(),
)

/** One key for write and read — symlink rows share identity with their target. */
fun fingerprintKey(path: String): String = resolveSymlinkTarget(path).replace('\\', '/')

/** Content fingerprint of [path], or null when the file cannot be read. */
fun computeFingerprint(path: String): TrackFingerprint? = runCatching {
    val file = File(path)
    if (!file.isFile) return null
    val size = file.length()
    val len = minOf(HASH_BYTES.toLong(), size).toInt()
    val head = ByteArray(len)
    val tail = ByteArray(len)
    RandomAccessFile(file, "r").use { r ->
        r.readFully(head)
        r.seek(size - len)
        r.readFully(tail)
    }
    TrackFingerprint(
        sizeBytes = size,
        headHash = sha256Hex(head).take(HASH_HEX_CHARS),
        tailHash = sha256Hex(tail).take(HASH_HEX_CHARS),
    )
}.getOrNull()

private fun sha256Hex(bytes: ByteArray): String =
    java.security.MessageDigest.getInstance("SHA-256")
        .digest(bytes)
        .joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }

/**
 * App-private `fingerprints.json` — path-keyed content identity + tags for
 * rebind (rename/move) and re-source (lost file → search again) flows.
 */
class FingerprintsStore(
    private val read: () -> String?,
    private val write: (String) -> Unit,
    private val now: () -> Long,
) {
    private val json = AppJson
    private var doc: FingerprintsDocument? = null

    private val _revision = MutableStateFlow(0)
    /** Bumped on every write so UI can re-read if it ever shows fingerprints. */
    val revision: StateFlow<Int> = _revision.asStateFlow()

    /** >0: ensure/put stay in memory; [endBatch] persists once (scan fingerprint pass). */
    private var batchDepth = 0
    private var batchDirty = false

    fun beginBatch() {
        batchDepth++
    }

    fun endBatch() {
        if (batchDepth > 0) batchDepth--
        if (batchDepth == 0 && batchDirty) {
            batchDirty = false
            persist()
            _revision.value = _revision.value + 1
        }
    }

    fun load(): FingerprintsDocument {
        doc?.let { return it }
        val parsed = read()?.let { text ->
            runCatching { json.decodeFromString<FingerprintsDocument>(text) }.getOrNull()
        } ?: FingerprintsDocument()
        doc = parsed
        return parsed
    }

    fun entry(path: String): FingerprintEntry? = load().tracks[fingerprintKey(path)]

    fun all(): Map<String, FingerprintEntry> = load().tracks

    fun put(path: String, fingerprint: TrackFingerprint, tags: TrackTags = TrackTags()): FingerprintEntry {
        val d = load()
        val key = fingerprintKey(path)
        val entry = FingerprintEntry(
            path = path,
            fingerprint = fingerprint,
            tags = tags,
            updatedAt = now(),
        )
        doc = d.copy(tracks = d.tracks + (key to entry))
        if (batchDepth > 0) {
            batchDirty = true
        } else {
            persist()
            _revision.value = _revision.value + 1
        }
        return entry
    }

    /**
     * Compute (or refresh tags for) the fingerprint of [path]. Existing
     * fingerprints are kept — content identity only changes when the file does.
     */
    fun ensure(path: String, tags: TrackTags? = null): FingerprintEntry? {
        val existing = entry(path)
        if (existing != null) {
            if (tags != null && existing.tags.isEmpty && !tags.isEmpty) {
                return put(path, existing.fingerprint, tags)
            }
            return existing
        }
        val fp = computeFingerprint(path) ?: return null
        return put(path, fp, tags ?: TrackTags())
    }

    /**
     * Re-key a stored entry after a rename/move so reverse lookup and path
     * reads point at the live file. Content fingerprint is preserved.
     */
    fun movePath(oldPath: String, newPath: String): FingerprintEntry? {
        val d = load()
        val oldKey = fingerprintKey(oldPath)
        val newKey = fingerprintKey(newPath)
        val existing = d.tracks[oldKey]
        if (existing == null) return ensure(newPath)
        if (oldKey == newKey) {
            val updated = existing.copy(path = newPath)
            doc = d.copy(tracks = d.tracks + (newKey to updated))
            persist()
            _revision.value = _revision.value + 1
            return updated
        }
        val updated = existing.copy(path = newPath)
        doc = d.copy(tracks = (d.tracks - oldKey) + (newKey to updated))
        persist()
        _revision.value = _revision.value + 1
        return updated
    }

    /**
     * Reverse lookup — find an entry whose content matches [fingerprint].
     * When several paths share the same bytes (file moved internal → SD),
     * prefer a **live** file so rematch rebinds off the dead path.
     */
    fun findByFingerprint(fingerprint: TrackFingerprint): FingerprintEntry? {
        val matches = load().tracks.values.filter { it.fingerprint.sameContent(fingerprint) }
        if (matches.isEmpty()) return null
        return matches.firstOrNull { runCatching { File(it.path).isFile }.getOrDefault(false) }
            ?: matches.first()
    }

    fun clear() {
        doc = FingerprintsDocument()
        persist()
    }

    private fun persist() {
        val d = load()
        runCatching { write(json.encodeToString(FingerprintsDocument.serializer(), d)) }
    }
}

/** Production store: flag-gated rusqlite `app_documents('fingerprints')` vs `fingerprints.json`. */
fun appFingerprintsStore(): FingerprintsStore = FingerprintsStore(
    read = { com.slotify.app.db.OperationalSql.readFingerprints() },
    write = { com.slotify.app.db.OperationalSql.writeFingerprints(it) },
    now = { nowEpochMs() },
)
