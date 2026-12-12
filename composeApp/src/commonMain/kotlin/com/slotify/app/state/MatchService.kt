package com.slotify.app.state

import com.slotify.app.data.AppRepository
import com.slotify.app.data.FingerprintsStore
import com.slotify.app.data.ManualLinks
import com.slotify.app.data.TrackFingerprint
import com.slotify.app.match.Matcher
import com.slotify.app.model.AppPlaylist
import com.slotify.app.model.LocalTrack
import com.slotify.app.model.ResolvedPlaylistTrack
import com.slotify.app.model.TrackMatch
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Playlist matching slice (T2.3): fuzzy match, fingerprint rebind, holds,
 * pin re-index, mark preservation. UI/API façades stay on [AppCoordinator];
 * cross-domain effects arrive through [Host].
 */
class MatchService(
    private val scope: CoroutineScope,
    private val host: Host,
) {

    class Host(
        val playlists: () -> List<AppPlaylist>,
        val updatePlaylists: (List<AppPlaylist>) -> Unit,
        val library: () -> List<LocalTrack>,
        val updateLibrary: (List<LocalTrack>) -> Unit,
        val matchThreshold: () -> Double,
        val manualLinks: () -> ManualLinks,
        val updateManualLinks: (ManualLinks) -> Unit,
        val readTrack: suspend (path: String) -> LocalTrack?,
        val fingerprints: FingerprintsStore,
        val repository: AppRepository,
        /** Fold bootstrap remote keys into path keys after a rematch. */
        val upgradeMetadataKeys: suspend () -> Unit,
    )

    fun rematchPlaylist(id: String) {
        scope.launch { matchPlaylist(id) }
    }

    suspend fun rematchAll() {
        host.playlists().forEach { matchPlaylist(it.id) }
    }

    /**
     * Attach the matched file's content fingerprint to each row (export
     * rebind). [prior] carries fingerprints imported with the playlist JSON —
     * they survive the Matcher rebuild and anchor rebind.
     */
    fun withRowFingerprints(
        rows: List<ResolvedPlaylistTrack>,
        prior: Map<String, TrackFingerprint> = emptyMap(),
    ): List<ResolvedPlaylistTrack> = rows.map { row ->
        val key = Matcher.trackKey(row.remote)
        val inherited = row.fingerprint ?: prior[key]
        if (inherited != null) return@map row.copy(fingerprint = inherited)
        val path = row.match?.local?.filePath ?: return@map row
        val fp = runCatching { host.fingerprints.ensure(path) }
            .getOrNull()?.fingerprint ?: return@map row
        row.copy(fingerprint = fp)
    }

    /**
     * Rebind rows whose recorded content lives at a different path — renames,
     * moves, or an import on another machine (T18.4). Exact content match wins
     * over fuzzy metadata matching.
     */
    private suspend fun rebindFingerprints(
        rows: List<ResolvedPlaylistTrack>,
    ): List<ResolvedPlaylistTrack> = rows.map { row ->
        val fp = row.fingerprint ?: return@map row
        val current = row.match?.local?.filePath
        val currentHasContent = current != null && runCatching {
            host.fingerprints.ensure(current)
        }.getOrNull()?.fingerprint?.sameContent(fp) == true
        if (currentHasContent) return@map row
        val found = runCatching { host.fingerprints.findByFingerprint(fp) }
            .getOrNull() ?: return@map row
        if (found.path == current) return@map row
        if (!File(found.path).isFile) return@map row
        val local = runCatching { host.readTrack(found.path) }.getOrNull()
            ?: return@map row
        row.copy(
            match = TrackMatch(local, confidence = 1.0, isManual = false),
            fingerprint = fp,
        )
    }

    suspend fun matchPlaylist(id: String) {
        val playlist = host.playlists().firstOrNull { it.id == id } ?: return
        var locals = host.library()
        val threshold = host.matchThreshold()
        val links = host.manualLinks().linksFor(id)

        // Pinned files can fall out of the index (scan outside roots, file
        // moved). Re-read existing ones so pins never silently degrade;
        // drop pins whose file is gone so the row can re-match honestly.
        if (links.isNotEmpty()) {
            val have = locals.mapTo(HashSet()) { it.filePath }
            var added = false
            var dropped = false
            for (path in links.values.distinct()) {
                if (!pinNeedsIndex(path, have)) continue
                if (!File(path).isFile) {
                    host.updateManualLinks(host.manualLinks().let { l ->
                        var next = l
                        for ((plId, pins) in l.byPlaylist) {
                            for ((key, p) in pins) {
                                if (p == path) next = next.remove(plId, key)
                            }
                        }
                        next
                    })
                    dropped = true
                    continue
                }
                val t = runCatching { host.readTrack(path) }.getOrNull() ?: continue
                have.add(t.filePath)
                locals = locals + t
                added = true
            }
            if (added) {
                host.updateLibrary(locals)
                withContext(Dispatchers.IO) { host.repository.saveLibrary(locals) }
            }
            if (dropped) {
                withContext(Dispatchers.IO) {
                    host.repository.saveManualLinks(host.manualLinks())
                }
            }
        }

        // Marks (skip / delete) are user intent — keep them across rematch.
        val priorMarks = playlist.resolvedTracks
            .mapNotNull { row -> row.mark?.let { Matcher.trackKey(row.remote) to it } }
            .toMap()
        fun applyMarks(rows: List<ResolvedPlaylistTrack>): List<ResolvedPlaylistTrack> =
            rows.map { row ->
                val key = Matcher.trackKey(row.remote)
                val m = priorMarks[key] ?: row.mark
                if (m == row.mark) row else row.copy(mark = m)
            }

        if (locals.isEmpty() && links.isEmpty()) {
            host.updatePlaylists(host.playlists().map {
                if (it.id == id) it.copy(
                    resolvedTracks = applyMarks(
                        playlist.remote.tracks.map { t -> ResolvedPlaylistTrack(t, null) },
                    ),
                ) else it
            })
        } else {
            val priorFingerprints = playlist.resolvedTracks
                .mapNotNull { row -> row.fingerprint?.let { Matcher.trackKey(row.remote) to it } }
                .toMap()
            val priorRows = playlist.resolvedTracks
                .filter { it.match?.local != null }
                .associate { Matcher.trackKey(it.remote) to it }
            val resolved = withRowFingerprints(
                rebindFingerprints(
                    Matcher.applyHolds(
                        applyMarks(
                            Matcher.matchPlaylist(
                                playlist.remote,
                                locals,
                                threshold,
                                links,
                                prior = priorRows,
                            ),
                        ),
                        playlist.heldTrackKeys,
                    ),
                ),
                priorFingerprints,
            )
            val rebound = resolved.mapNotNull { it.match?.local }
                .filter { t -> locals.none { it.filePath == t.filePath } }
            if (rebound.isNotEmpty()) {
                locals = locals + rebound
                host.updateLibrary(locals)
                withContext(Dispatchers.IO) { host.repository.saveLibrary(locals) }
            }
            host.updatePlaylists(host.playlists().map {
                if (it.id == id) it.copy(resolvedTracks = resolved) else it
            })
        }
        withContext(Dispatchers.IO) {
            host.repository.savePlaylists(host.playlists())
            host.upgradeMetadataKeys()
        }
    }
}

/** Overlay [incoming] onto [existing] by playlist id (incoming wins). */
fun mergePlaylists(
    existing: List<AppPlaylist>,
    incoming: List<AppPlaylist>,
): List<AppPlaylist> {
    val incomingIds = incoming.map { it.id }.toSet()
    return existing.filterNot { it.id in incomingIds } + incoming
}
