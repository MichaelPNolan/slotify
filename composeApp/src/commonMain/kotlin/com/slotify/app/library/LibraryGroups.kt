package com.slotify.app.library

import com.slotify.app.data.resolveSymlinkTarget
import com.slotify.app.model.LocalTrack

/** One album (or “Unknown album”) under an artist. */
data class AlbumGroup(
    val name: String,
    val tracks: List<LocalTrack>,
) {
    val trackCount: Int get() = tracks.size
}

/** One artist with their library tracks split into albums. */
data class ArtistGroup(
    val name: String,
    val tracks: List<LocalTrack>,
    val albums: List<AlbumGroup>,
) {
    val trackCount: Int get() = tracks.size
    val albumCount: Int get() = albums.size
}

const val UNKNOWN_ALBUM = "Unknown album"
const val UNKNOWN_ARTIST = "Unknown artist"

/**
 * Stable identity for one audio **file** (symlink target / content path).
 * A song may exist on many albums in the world (1:many); the app attributes
 * **one file to exactly one album** in the artist view.
 */
fun LocalTrack.fileIdentity(): String =
    resolveSymlinkTarget(filePath).ifBlank { filePath }

/**
 * Group [tracks] by display artist, then by album, for the Library Artist view.
 * Dedupes by [fileIdentity] so a symlink + real path (or a double-scanned
 * path) never produces two rows. Artists/albums sort A→Z with Unknown last;
 * tracks keep track-number order when present, else title. Pure — no I/O.
 */
fun groupLibraryByArtist(tracks: List<LocalTrack>): List<ArtistGroup> {
    val byArtist = tracks.distinctBy { it.fileIdentity() }.groupBy { it.displayArtist }
    return byArtist
        .map { (artist, artistTracks) ->
            val albums = artistTracks
                .groupBy { it.album?.takeIf { a -> a.isNotBlank() } ?: UNKNOWN_ALBUM }
                .map { (albumName, albumTracks) ->
                    AlbumGroup(name = albumName, tracks = albumTracks.sortedWith(trackOrder()))
                }
                .sortedWith(albumOrder())
            ArtistGroup(name = artist, tracks = artistTracks, albums = albums)
        }
        .sortedWith(artistOrder())
}

/** Single album’s tracks in play order (shared with album detail). */
fun albumTracksInOrder(tracks: List<LocalTrack>): List<LocalTrack> =
    tracks.sortedWith(trackOrder())

/** One filesystem directory (or SAF display folder) and the tracks inside it. */
data class DirectoryGroup(
    /** Absolute path (or content URI / display path when no directory). */
    val path: String,
    /** Short label for the section header (folder name / path under a root). */
    val label: String,
    val tracks: List<LocalTrack>,
) {
    val trackCount: Int get() = tracks.size

    /** True when any track is missing a usable artist or album tag. */
    val hasUntagged: Boolean get() = tracks.any { it.needsTagWrite() }
}

/** Parent directory of a library row (content URIs without a path → empty). */
fun trackDirectory(track: LocalTrack): String {
    val path = (track.displayPath?.takeIf { '/' in it || '\\' in it } ?: track.filePath)
        .replace('\\', '/')
    return path.substringBeforeLast('/', "")
}

/**
 * True when the file’s own tags still lack a usable artist or album —
 * the Directory view’s cue to offer the tag writer.
 */
fun LocalTrack.needsTagWrite(): Boolean {
    val a = artist?.trim().orEmpty()
    val al = album?.trim().orEmpty()
    val artistMissing = a.isEmpty() || a.equals(UNKNOWN_ARTIST, ignoreCase = true)
    val albumMissing = al.isEmpty() || al.equals(UNKNOWN_ALBUM, ignoreCase = true)
    return artistMissing || albumMissing
}

/**
 * Group [tracks] by parent directory, directories sorted by full path
 * (case-insensitive), tracks inside each directory in play order.
 * Dedupes by [fileIdentity]. Pure — no I/O.
 */
fun groupLibraryByDirectory(
    tracks: List<LocalTrack>,
    libraryRoots: List<String> = emptyList(),
): List<DirectoryGroup> =
    tracks.distinctBy { it.fileIdentity() }
        .groupBy { trackDirectory(it) }
        .map { (dir, dirTracks) ->
            DirectoryGroup(
                path = dir,
                label = directoryLabel(dir, libraryRoots),
                tracks = dirTracks.sortedWith(
                    compareBy<LocalTrack> { it.trackNumber ?: Int.MAX_VALUE }
                        .thenBy { it.displayTitle.lowercase() }
                        .thenBy { (it.displayPath ?: it.filePath).lowercase() },
                ),
            )
        }
        .sortedBy { it.path.lowercase() }

/** Prefer path under a library root; else folder name; else full path. */
fun directoryLabel(dirPath: String, libraryRoots: List<String>): String {
    if (dirPath.isEmpty()) return "(no folder)"
    val normalized = dirPath.replace('\\', '/').trimEnd('/')
    val underRoot = libraryRoots
        .map { it.replace('\\', '/').trimEnd('/') }
        .filter { it.isNotEmpty() && normalized.startsWith("$it/") }
        .maxByOrNull { it.length }
    if (underRoot != null) {
        return normalized.removePrefix(underRoot).trimStart('/').ifBlank { normalized }
    }
    return normalized.substringAfterLast('/').ifBlank { normalized }
}

// ── Hierarchical folder browser ──────────────────────────────────────

/** One level of a filesystem-style browse: child folders + files here. */
data class DirectoryBrowse(
    val path: String,
    /** Direct child folders that (transitively) contain tracks. */
    val subdirs: List<String>,
    /** Tracks whose parent directory is exactly [path]. */
    val files: List<LocalTrack>,
) {
    val isEmpty: Boolean get() = subdirs.isEmpty() && files.isEmpty()
}

private fun normalizeDir(path: String): String =
    path.replace('\\', '/').trimEnd('/')

/**
 * Immediate child folder paths under [current] that lead to at least one
 * track (intermediate folders included: `a/b/c` under root → child `a`).
 */
fun childDirectories(tracks: List<LocalTrack>, current: String): List<String> {
    val cur = normalizeDir(current)
    if (cur.isEmpty()) return emptyList()
    val prefix = "$cur/"
    return tracks
        .distinctBy { it.fileIdentity() }
        .map { normalizeDir(trackDirectory(it)) }
        .filter { it.startsWith(prefix) }
        .map { dir ->
            val rel = dir.removePrefix(prefix)
            val first = rel.substringBefore('/')
            if (first.isEmpty()) dir else "$cur/$first"
        }
        .distinct()
        .sortedBy { it.lowercase().substringAfterLast('/') }
}

/** Tracks filed directly in [current] (not deeper). */
fun filesInDirectory(tracks: List<LocalTrack>, current: String): List<LocalTrack> {
    val cur = normalizeDir(current)
    return tracks
        .distinctBy { it.fileIdentity() }
        .filter { normalizeDir(trackDirectory(it)) == cur }
        .sortedWith(
            compareBy<LocalTrack> { it.trackNumber ?: Int.MAX_VALUE }
                .thenBy { it.displayTitle.lowercase() }
                .thenBy { (it.displayPath ?: it.filePath).lowercase() },
        )
}

fun browseDirectory(tracks: List<LocalTrack>, current: String): DirectoryBrowse {
    val cur = normalizeDir(current)
    return DirectoryBrowse(
        path = cur,
        subdirs = childDirectories(tracks, cur),
        files = filesInDirectory(tracks, cur),
    )
}

/** Every track under [root] inclusive (recursive) — Select folder. */
fun tracksUnderDirectory(tracks: List<LocalTrack>, root: String): List<LocalTrack> {
    val cur = normalizeDir(root)
    if (cur.isEmpty()) return emptyList()
    val prefix = "$cur/"
    return tracks
        .distinctBy { it.fileIdentity() }
        .filter {
            val dir = normalizeDir(trackDirectory(it))
            dir == cur || dir.startsWith(prefix)
        }
}

/** Parent of [path], or null at filesystem / virtual root. */
fun parentDirectory(path: String): String? {
    val cur = normalizeDir(path)
    if (cur.isEmpty()) return null
    val parent = cur.substringBeforeLast('/', "")
    return parent.ifEmpty { null }
}

/**
 * Browse root: longest common ancestor of every track directory when no
 * library root matches; otherwise the first library root that covers files.
 */
fun defaultBrowseRoot(tracks: List<LocalTrack>, libraryRoots: List<String>): String {
    val dirs = tracks
        .map { normalizeDir(trackDirectory(it)) }
        .filter { it.isNotEmpty() }
        .distinct()
    if (dirs.isEmpty()) {
        return libraryRoots.firstOrNull()?.let { normalizeDir(it) } ?: ""
    }
    val covering = libraryRoots
        .map { normalizeDir(it) }
        .filter { root -> root.isNotEmpty() && dirs.any { it == root || it.startsWith("$root/") } }
        .maxByOrNull { it.length }
    if (covering != null) return covering

    // Common ancestor of all directories.
    val split = dirs.map { it.split('/') }
    val first = split.firstOrNull() ?: return ""
    var i = 0
    while (i < first.size && split.all { i < it.size && it[i] == first[i] }) i++
    return if (i == 0) "" else first.take(i).joinToString("/")
}

/** Breadcrumb crumbs from root through [path] (inclusive). */
fun pathCrumbs(path: String): List<String> {
    val cur = normalizeDir(path)
    if (cur.isEmpty()) return emptyList()
    val abs = cur.startsWith("/")
    val parts = cur.trim('/').split('/').filter { it.isNotEmpty() }
    var acc = if (abs) "" else ""
    return parts.mapIndexed { idx, part ->
        acc = if (idx == 0 && abs) "/$part" else if (acc.isEmpty() || acc == "/") "$acc$part" else "$acc/$part"
        acc
    }
}

private fun trackOrder(): Comparator<LocalTrack> =
    compareBy<LocalTrack> { it.trackNumber ?: Int.MAX_VALUE }
        .thenBy { it.displayTitle.lowercase() }

private fun artistOrder(): Comparator<ArtistGroup> =
    compareBy<ArtistGroup> { if (it.name.equals(UNKNOWN_ARTIST, ignoreCase = true)) 1 else 0 }
        .thenBy { it.name.lowercase() }

private fun albumOrder(): Comparator<AlbumGroup> =
    compareBy<AlbumGroup> { if (it.name.equals(UNKNOWN_ALBUM, ignoreCase = true)) 1 else 0 }
        .thenBy { it.name.lowercase() }
