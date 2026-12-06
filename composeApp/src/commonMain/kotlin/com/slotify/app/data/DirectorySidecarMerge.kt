package com.slotify.app.data

/**
 * Import one folder-sidecar song into [store] under [trackKey], reconciling
 * by update timestamp (newer wins; flags OR; both sides equalized after write
 * via [reconcileTrackAndSidecar] + [put]).
 * Returns true when the store entry changed.
 */
fun MetadataStore.importSidecarSong(
    trackKey: String,
    song: SidecarSong,
): Boolean {
    val before = get(trackKey)
    if (before == null) {
        put(sidecarSongToTrackMetadata(trackKey, song))
        return true
    }
    val (merged, _) = reconcileTrackAndSidecar(before.copy(trackKey = trackKey), song)
    if (before == merged) return false
    put(merged)
    return true
}

/**
 * Import every song in [dir]’s `slotify-metadata.json` into [store].
 * Keys: `lib:<absolute path>` — same identity library UI uses.
 */
fun MetadataStore.importDirectorySidecar(dir: java.io.File): Int {
    val sidecar = runCatching { readDirectorySidecar(dir) }.getOrNull() ?: return 0
    var n = 0
    for ((name, song) in sidecar.songs) {
        // One bad name/path must not abort the whole scan (nicotine trees).
        runCatching {
            val path = java.io.File(dir, name).absolutePath
            if (importSidecarSong("lib:$path", song)) n++
        }
    }
    return n
}