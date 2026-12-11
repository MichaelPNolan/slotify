package com.slotify.app.state

import com.slotify.app.model.AppPlaylist
import com.slotify.app.platform.readBrowserSpDcCookie
import com.slotify.app.spotify.PublicPlaylistHit
import com.slotify.app.spotify.SpotifyEmbedSource
import com.slotify.app.spotify.SpotifyPublicSearch
import com.slotify.app.spotify.parseSpotifyPlaylistId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Spotify *public* fetch slice: free-text public-playlist search and
 * pasted-URL (embed page) import. Metadata only — never audio.
 *
 * Spotify Web API connect / OAuth / full-library Refresh are **not** here:
 * free accounts cannot use the API (403/quota), so that path was deleted.
 * Application-level effects (playlist merge/save, rematch, portable pins,
 * open detail) stay on [AppState] and arrive through [Host].
 *
 * JSON / zip import-export and trash stay on AppState (not Spotify).
 */
class SpotifyFetchCoordinator(
    private val scope: CoroutineScope,
    private val emit: (String) -> Unit,
    private val host: Host,
) {

    /**
     * AppState-owned integration points for finished imports. Grouped so the
     * coordinator does not reach into playlist storage, matching, or navigation.
     */
    class Host(
        /** Shared Settings/Playlists status line (also used by export). */
        val setImportStatus: (String?) -> Unit,
        /**
         * Merge one embed-imported playlist + portable pins, save, match,
         * report matched counts, open the detail. [progress] reports status.
         */
        val adoptUrlPlaylist: suspend (
            playlist: AppPlaylist,
            progress: (String) -> Unit,
        ) -> Unit,
    )

    // ── Public playlist search (Find → import via embed URL) ─────────

    private val _playlistSearchResults = MutableStateFlow<List<PublicPlaylistHit>>(emptyList())
    val playlistSearchResults: StateFlow<List<PublicPlaylistHit>> =
        _playlistSearchResults.asStateFlow()

    private val _playlistSearchStatus = MutableStateFlow<String?>(null)
    val playlistSearchStatus: StateFlow<String?> = _playlistSearchStatus.asStateFlow()

    private val _playlistSearchRunning = MutableStateFlow(false)
    val playlistSearchRunning: StateFlow<Boolean> = _playlistSearchRunning.asStateFlow()

    private var playlistSearchJob: Job? = null

    // ── Public search ────────────────────────────────────────────────

    /**
     * Search public Spotify playlists by free-text (artist, genre, …).
     * Results are metadata only; pick one to import via the embed path.
     *
     * Pressing Search while a run is in progress **cancels** the old job and
     * starts over with the current field text (button never greys out).
     */
    fun searchPublicPlaylists(query: String) {
        val q = query.trim()
        if (q.isEmpty()) {
            clearPlaylistSearch()
            return
        }
        // Supersede any in-flight search with the new query.
        playlistSearchJob?.cancel()
        val job = scope.launch {
            _playlistSearchRunning.value = true
            _playlistSearchStatus.value = "Searching public playlists for “$q”…"
            try {
                val outcome = SpotifyPublicSearch().searchPlaylists(q, limit = 20)
                if (!isActive) return@launch
                val notes = outcome.engineNotes.joinToString(" · ")
                _playlistSearchResults.value = outcome.hits
                _playlistSearchStatus.value = when {
                    outcome.hits.isNotEmpty() ->
                        "${outcome.hits.size} public playlist(s) — tap Import"
                    outcome.allFailed ->
                        "Search failed — $notes"
                    outcome.enginesFailed > 0 && outcome.hits.isEmpty() ->
                        "No results — $notes"
                    else ->
                        "No public playlists for “$q” — $notes"
                }
            } catch (e: CancellationException) {
                // Replaced by a newer Search press — leave UI to the new job.
                throw e
            } catch (e: Throwable) {
                if (!isActive) return@launch
                val msg = e.message ?: e::class.simpleName ?: "unknown error"
                _playlistSearchResults.value = emptyList()
                _playlistSearchStatus.value = when {
                    msg.contains("timeout", ignoreCase = true) ||
                        msg.contains("timed out", ignoreCase = true) ->
                        "Search timed out — press Search to retry “$q”"
                    else -> "Search failed: $msg"
                }
            } finally {
                if (isActive) {
                    _playlistSearchRunning.value = false
                }
            }
        }
        playlistSearchJob = job
    }

    fun clearPlaylistSearch() {
        playlistSearchJob?.cancel()
        playlistSearchJob = null
        _playlistSearchResults.value = emptyList()
        _playlistSearchStatus.value = null
        _playlistSearchRunning.value = false
    }

    // ── One playlist via pasted URL / search hit (embed path) ────────

    /**
     * Import one playlist from a pasted open.spotify.com URL (or
     * `spotify:playlist:…` URI). Metadata only — never audio.
     *
     * Uses the public embed page (works for public playlists with no login).
     * When a Floorp/Firefox `sp_dc` cookie is present it is attached so
     * private playlists resolve too. Does not require Spotify Web API connect.
     */
    fun importFromUrl(url: String) {
        val playlistId = parseSpotifyPlaylistId(url)
        if (playlistId == null) {
            emit("Not a Spotify playlist — paste open.spotify.com/playlist/… or spotify:playlist:…")
            return
        }
        scope.launch {
            host.setImportStatus("Fetching playlist $playlistId…")
            val cookie = readBrowserSpDcCookie()
            val result = runCatching {
                SpotifyEmbedSource().importPlaylist(
                    playlistId = playlistId,
                    spDcCookie = cookie,
                ) { line -> host.setImportStatus(line) }
            }
            result.onSuccess { playlist ->
                host.adoptUrlPlaylist(playlist) { line ->
                    host.setImportStatus(line)
                }
                // Drop search hits so the list doesn’t stay stale after import.
                clearPlaylistSearch()
            }.onFailure { e ->
                host.setImportStatus("Import failed: ${e.message}")
                emit("Playlist import failed: ${e.message}")
            }
        }
    }
}
