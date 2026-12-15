package com.slotify.app.library

import com.slotify.app.data.resolveSymlinkTarget
import com.slotify.app.model.LocalTrack
import com.slotify.app.metadata.artistListOf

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
    PathMemo.resolveSymlinkTarget(filePath).ifBlank { filePath}

/** One-time identity dedupe for a library snapshot (call once per rebuild). */
fun dedupeByIdentity(tracks: List<LocalTrack>): List<LocalTrack> =
    tracks.distinctBy { it.fileIdentity() }

/**
 * Expand multi-artist rows so a collab appears under **each** credit
 * (`"A; B"` → one row under A and one under B). Same file identity —
 * call after [distinctBy] fileIdentity, not before. Also rewrites a single
 * credit to the cleaned name (`"John and Friends"` → `"John"`).
 */
fun expandArtistCredits(tracks: List<LocalTrack>): List<LocalTrack> =
    tracks.flatMap { t ->
        val names = artistListOf(null, t.displayArtist)
        when {
            names.isEmpty() -> listOf(t)
            names.size == 1 -> listOf(t.copy(artist = names[0]))
            else -> names.map { n -> t.copy(artist = n) }
        }
    }

/**
 * Group [tracks] by display artist, then by album, for the Library Artist view.
 * Dedupes by [fileIdentity] so a symlink + real path (or a double-scanned
 * path) never produces two rows. Multi-artist credits fan out (track shows
 * under each artist). **Artist and album keys are case-insensitive** so
 * “A Perfect Circle” / “a perfect circle” and “OK Computer” / “ok computer”
 * merge into one row; the display name prefers the most common spelling
 * (then the one with more capitals). Sort A→Z with Unknown last; tracks keep
 * track-number order when present, else title. Pure — no I/O.
 */
fun groupLibraryByArtist(
    tracks: List<LocalTrack>,
    /** Skip when caller already ran [dedupeByIdentity] on this list. */
    dedupe: Boolean = true,
): List<ArtistGroup> {
    val source = if (dedupe) dedupeByIdentity(tracks) else tracks
    val expanded = expandArtistCredits(source)
    // Group by lowercase — capitalization variants are one artist.
    val byArtist = expanded.groupBy { it.displayArtist.trim().lowercase() }
    return byArtist
        .map { (_, artistTracks) ->
            val displayName = pickArtistDisplayName(artistTracks.map { it.displayArtist })
            val albums = artistTracks
                .groupBy {
                    val raw = it.album?.takeIf { a -> a.isNotBlank() }?.trim()
                    if (raw == null) UNKNOWN_ALBUM.lowercase() else raw.lowercase()
                }
                .map { (_, albumTracks) ->
                    AlbumGroup(
                        name = pickAlbumDisplayName(albumTracks.mapNotNull { t ->
                            t.album?.takeIf { a -> a.isNotBlank() }?.trim()
                        }),
                        tracks = albumTracks.sortedWith(trackOrder()),
                    )
                }
                .sortedWith(albumOrder())
            ArtistGroup(name = displayName, tracks = artistTracks, albums = albums)
        }
        .sortedWith(artistOrder())
}

/**
 * Display spelling for case-variant album group: prefer title-like casing,
 * then most frequent spelling, then length. Case variants are one group
 * (caller groups by lowercase key).
 */
fun pickAlbumDisplayName(spellings: List<String>): String {
    val cleaned = spellings.map { it.trim() }.filter { it.isNotEmpty() }
    if (cleaned.isEmpty()) return UNKNOWN_ALBUM
    val counts = cleaned.groupingBy { it }.eachCount()
    return counts.entries
        .sortedWith(
            compareByDescending<Map.Entry<String, Int>> { titleCaseScore(it.key) }
                .thenByDescending { it.value }
                .thenByDescending { it.key.length },
        )
        .first()
        .key
}

/**
 * Display spelling for a case-variant artist group: prefer title-like
 * casing (“A Perfect Circle”), then most frequent spelling, then length.
 * Case variants are already one group (lowercase key).
 */
fun pickArtistDisplayName(spellings: List<String>): String {
    val cleaned = spellings.map { it.trim() }.filter { it.isNotEmpty() }
    if (cleaned.isEmpty()) return UNKNOWN_ARTIST
    val counts = cleaned.groupingBy { it }.eachCount()
    return counts.entries
        .sortedWith(
            compareByDescending<Map.Entry<String, Int>> { titleCaseScore(it.key) }
                .thenByDescending { it.value }
                .thenByDescending { it.key.length },
        )
        .first()
        .key
}

/** Higher = more title-like: mixed case with several capitals beats ALL CAPS and all-lower. */
private fun titleCaseScore(name: String): Int {
    val letters = name.filter { it.isLetter() }
    if (letters.isEmpty()) return 0
    val upper = letters.count { it.isUpperCase() }
    val lower = letters.count { it.isLowerCase() }
    return when {
        upper > 0 && lower > 0 -> 10 + upper
        upper > 0 && lower == 0 -> 1 // ALL CAPS
        else -> 0
    }
}

/** Single album’s tracks in play order (shared with album detail). */
fun albumTracksInOrder(tracks: List<LocalTrack>): List<LocalTrack> =
    tracks.sortedWith(trackOrder())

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

// ── Hierarchical folder browser ──

/** Direct child folder with precomputed track count (no per-row FS walk). */
data class SubdirEntry(
    val path: String,
    val trackCount: Int,
)

/** One level of a filesystem-style browse: child folders + files here. */
data class DirectoryBrowse(
    val path: String,
    /** Direct child folders that (transitively) contain tracks + counts. */
    val subdirs: List<SubdirEntry>,
    /** Tracks whose parent directory is exactly [path]. */
    val files: List<LocalTrack>,
) {
    val isEmpty: Boolean get() = subdirs.isEmpty() && files.isEmpty()
}

private fun normalizeDir(path: String): String =
    path.replace('\\', '/').trimEnd('/')

/**
 * Fully resolved directory (every symlink in the path). `/home/u/Music/backup`
 * → `/mnt/backup/music` when backup is a link, so browse rows match library
 * tracks that were indexed by canonical path.
 */
fun canonicalDir(path: String): String {
    val n = normalizeDir(path)
    if (n.isEmpty()) return ""
    return PathMemo.canonicalDir(n)
}

/** True when [path] is [root] or lives under it (symlink-aware). */
fun isUnderDirectory(path: String, root: String): Boolean {
    val p = canonicalDir(path)
    val r = canonicalDir(root)
    if (r.isEmpty() || p.isEmpty()) return false
    return p == r || p.startsWith("$r/")
}

/** Immediate child directories on disk (follows symlink-to-dir). */
fun listFsSubdirectories(path: String): List<String> {
    val dir = java.io.File(normalizeDir(path))
    if (!dir.isDirectory) return emptyList()
    return dir.listFiles()
        ?.filter { it.isDirectory }
        ?.map { normalizeDir(it.absolutePath) }
        ?.distinct()
        ?: emptyList()
}

/**
 * Immediate child folder paths under [current] that lead to at least one
 * track (intermediate folders included: `a/b/c` under root → child `a`).
 *
 * [fsChildren] should be [listFsSubdirectories] of [current] so soft links
 * (e.g. `Music/backup → /mnt/backup/music`) appear even when every track was
 * indexed under the link’s canonical target.
 */
fun childDirectories(
    tracks: List<LocalTrack>,
    current: String,
    fsChildren: List<String> = emptyList(),
): List<String> {
    val cur = normalizeDir(current)
    if (cur.isEmpty()) return emptyList()
    val prefix = "$cur/"
    val fromTracks = tracks
        .distinctBy { it.fileIdentity() }
        .map { normalizeDir(trackDirectory(it)) }
        .filter { it.startsWith(prefix) }
        .map { dir ->
            val rel = dir.removePrefix(prefix)
            val first = rel.substringBefore('/')
            if (first.isEmpty()) dir else "$cur/$first"
        }
    val fromFs = fsChildren.filter { child ->
        val c = normalizeDir(child)
        c.startsWith(prefix) && tracks.any { t ->
            isUnderDirectory(trackDirectory(t), c)
        }
    }
    return (fromTracks + fromFs)
        .distinct()
        .sortedBy { it.lowercase().substringAfterLast('/') }
}

/** Tracks filed directly in [current] (not deeper) — symlink-aware. */
fun filesInDirectory(tracks: List<LocalTrack>, current: String): List<LocalTrack> {
    val cur = normalizeDir(current)
    if (cur.isEmpty()) return emptyList()
    return tracks
        .distinctBy { it.fileIdentity() }
        .filter { canonicalDir(trackDirectory(it)) == canonicalDir(cur) }
        .sortedWith(
            compareBy<LocalTrack> { it.trackNumber ?: Int.MAX_VALUE }
                .thenBy { it.displayTitle.lowercase() }
                .thenBy { (it.displayPath ?: it.filePath).lowercase() },
        )
}

fun browseDirectory(
    tracks: List<LocalTrack>,
    current: String,
    fsChildren: List<String> = emptyList(),
): DirectoryBrowse {
    val cur = normalizeDir(current)
    // One identity dedupe for the whole level — childDirectories /
    // filesInDirectory / counts all share this list (no per-row re-walk).
    val deduped = dedupeByIdentity(tracks)
    val paths = childDirectories(deduped, cur, fsChildren)
    // Precompute counts once: each track’s canonical dir vs each subdir prefix.
    val trackDirs = ArrayList<String>(deduped.size)
    for (t in deduped) {
        trackDirs.add(canonicalDir(trackDirectory(t)))
    }
    val subdirs = paths.map { sp ->
        val spc = canonicalDir(sp)
        val prefix = "$spc/"
        var n = 0
        for (d in trackDirs) {
            if (d == spc || d.startsWith(prefix)) n++
        }
        SubdirEntry(sp, n)
    }
    return DirectoryBrowse(
        path = cur,
        subdirs = subdirs,
        files = filesInDirectory(deduped, cur),
    )
}

/** Every track under [root] inclusive (recursive, symlink-aware). */
fun tracksUnderDirectory(tracks: List<LocalTrack>, root: String): List<LocalTrack> {
    val cur = normalizeDir(root)
    if (cur.isEmpty()) return emptyList()
    return tracks
        .distinctBy { it.fileIdentity() }
        .filter { isUnderDirectory(trackDirectory(it), cur) }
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
