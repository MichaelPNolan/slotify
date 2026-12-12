// Canonical durable key for track metadata once a local file is known.
// Written fresh for Slotify — supersedes remote/panel aliases by design.

package com.slotify.app.metadata

import com.slotify.app.data.resolveSymlinkTarget

/**
 * Durable shard/sidecar identity for one **matched** audio file.
 *
 * Format: `lib:<symlink-resolved absolute path>`.
 *
 * Why this and not the playlist “remote key”:
 * - Remote keys (`Matcher.trackKey`) identify a **playlist row** (YouTube
 *   videoId, or `title|artist` fallback). They exist so an unmatched remote
 *   row can hold metadata before a file exists. Once a file is matched, the
 *   file path is the stable local identity (sidecar lives beside the file).
 * - Panel keys (`title|artist` from file tags) **change when tags are
 *   edited** — they must never be long-term storage keys.
 *
 * Unmatched remote rows keep metadata under the remote key until match; the
 * upgrade path then folds that row into [canonicalTrackKey] and deletes the
 * superseded key.
 */
fun canonicalTrackKey(filePath: String): String {
    val resolved = runCatching { resolveSymlinkTarget(filePath) }
        .getOrDefault(filePath)
        .ifBlank { filePath }
    return "lib:$resolved"
}

/** True when [trackKey] is already a `lib:` path key. */
fun isCanonicalTrackKey(trackKey: String): Boolean = trackKey.startsWith("lib:")

/**
 * Durable storage key for one logical track:
 * - local file known → [canonicalTrackKey]
 * - unmatched playlist row → [bootstrapRemoteKey] only (until match, then upgrade)
 *
 * Panel `title|artist` keys are never passed in here as storage.
 */
fun durableStorageKey(localPath: String?, bootstrapRemoteKey: String): String =
    if (!localPath.isNullOrBlank()) canonicalTrackKey(localPath) else bootstrapRemoteKey

/** Result of one upgrade pass (diagnostics / tests). */
data class MetadataKeyUpgradeStats(
    val migrated: Int = 0,
    val deleted: Int = 0,
    val leftUnmatched: Int = 0,
)

/**
 * Index of every **legacy** identity that still maps to a local file.
 * Callers (AppCoordinator) supply raw pairs from library / playlist matches / pins —
 * this package only folds them into [upgradeSupersededMetadataKeys].
 */
fun buildSupersedePathIndex(
    legacyKeyToPath: Sequence<Pair<String, String>>,
): Map<String, String> {
    val map = HashMap<String, String>()
    for ((key, path) in legacyKeyToPath) {
        if (key.isNotBlank() && path.isNotBlank()) {
            map.putIfAbsent(key, path)
        }
    }
    return map
}

/**
 * Fold every **superseded** store key that maps to a local file into
 * [canonicalTrackKey], then **delete** the old key.
 *
 * [pathForLegacyKey] resolves a non-canonical key (remote trackKey / panel
 * key / manual-link key) to an audio path, or null when the row is still
 * unmatched (bootstrap remote identity — left in place until match).
 *
 * Field rules inside one upgrade (not a permanent read-time merge):
 * - newest [TrackMetadata.fetchedAtEpochMs] wins for lock/reject/structure
 * - non-blank strings win over blank so a blank panel row cannot erase
 *   an album that only existed under the remote key
 *
 * Idempotent: a second pass finds only canonical keys (or unmatched remotes).
 * Caller should run this off the UI thread inside [MetadataStore.beginBatch].
 */
fun upgradeSupersededMetadataKeys(
    store: MetadataStore,
    pathForLegacyKey: (String) -> String?,
): MetadataKeyUpgradeStats {
    var migrated = 0
    var deleted = 0
    var leftUnmatched = 0

    // Snapshot first — put/delete mutate shard maps while we iterate.
    val entries = store.allEntries()
    for (meta in entries) {
        val key = meta.trackKey

        // Normalize every `lib:` form onto the resolved path (symlink aliases).
        if (isCanonicalTrackKey(key)) {
            val path = key.removePrefix("lib:")
            val canon = canonicalTrackKey(path)
            if (canon != key) {
                val existing = store.get(canon)
                val merged = if (existing == null) {
                    meta.copy(trackKey = canon)
                } else {
                    mergeTrackMetadataHits(listOf(existing, meta.copy(trackKey = canon)))
                        ?: meta.copy(trackKey = canon)
                }
                store.put(merged)
                store.delete(key)
                migrated++
                deleted++
            }
            continue
        }

        val path = pathForLegacyKey(key)
        if (path.isNullOrBlank()) {
            // Unmatched playlist row — remote key remains the bootstrap identity.
            leftUnmatched++
            continue
        }

        val canon = canonicalTrackKey(path)
        if (canon == key) continue
        val existing = store.get(canon)
        val merged = if (existing == null) {
            meta.copy(trackKey = canon)
        } else {
            mergeTrackMetadataHits(listOf(existing, meta.copy(trackKey = canon)))
                ?: meta.copy(trackKey = canon)
        }
        store.put(merged)
        store.delete(key)
        migrated++
        deleted++
    }

    return MetadataKeyUpgradeStats(migrated = migrated, deleted = deleted, leftUnmatched = leftUnmatched)
}
