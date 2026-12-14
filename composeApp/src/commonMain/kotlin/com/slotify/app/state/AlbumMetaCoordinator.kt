package com.slotify.app.state

import com.slotify.app.data.AlbumMeta
import com.slotify.app.data.AlbumMetaStore
import com.slotify.app.data.AppFiles
import com.slotify.app.data.AppRepository
import com.slotify.app.metadata.AlbumCreditsFetcher
import com.slotify.app.metadata.MetadataHttpClient
import com.slotify.app.platform.nowEpochMs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Album notes/credits slice: app-private `album_meta.json` + MusicBrainz/Discogs
 * album-level fetch. Never writes track metadata shards (rule 33/38).
 *
 * Second press cancels an in-flight fetch. AppCoordinator keeps thin façades for UI.
 */
class AlbumMetaCoordinator(
    private val scope: CoroutineScope,
    private val emit: (String) -> Unit,
    discogsToken: () -> String,
) {

    private val albumMetaStore = AlbumMetaStore(
        read = { com.slotify.app.db.OperationalSql.readDocument("album_meta") },
        write = { s -> com.slotify.app.db.OperationalSql.writeDocument("album_meta", s) },
        now = { nowEpochMs() },
    )

    private val albumCreditsFetcher = AlbumCreditsFetcher(
        http = MetadataHttpClient(
            userAgent = "Slotify/0.6.2 (local music player; album credits)",
            timeoutMs = 8_000,
            maxRetries = 1,
        ),
        discogsToken = discogsToken,
    )

    private val _revision = MutableStateFlow(0)
    /** Bumped after a successful fetch so AlbumMetaDialog recomposes. */
    val revision: StateFlow<Int> = _revision.asStateFlow()

    private val _status = MutableStateFlow<String?>(null)
    val status: StateFlow<String?> = _status.asStateFlow()

    private var fetchJob: Job? = null

    /** Cached album notes/credits (lowercase artist|album key). */
    fun get(artist: String, album: String): AlbumMeta? =
        albumMetaStore.get(artist, album)

    /**
     * Fetch album date/notes/credits from MusicBrainz + Discogs into
     * [album_meta.json]. Second press cancels. Never overwrites track shards.
     */
    fun fetch(artist: String, album: String) {
        val running = fetchJob
        if (running?.isActive == true) {
            running.cancel()
            _status.value = null
            emit("Album fetch cancelled")
            return
        }
        fetchJob = scope.launch {
            _status.value = "Fetching album notes & credits…"
            try {
                val existing = albumMetaStore.get(artist, album)
                // Reuse source ids when already known (skip search).
                val result = albumCreditsFetcher.fetch(artist, album)
                if (result == null) {
                    _status.value = null
                    emit("No album credits found for “$album”")
                    return@launch
                }
                val merged = result.copy(
                    musicbrainzReleaseId = result.musicbrainzReleaseId.ifBlank {
                        existing?.musicbrainzReleaseId.orEmpty()
                    },
                    discogsReleaseId = result.discogsReleaseId.ifBlank {
                        existing?.discogsReleaseId.orEmpty()
                    },
                )
                albumMetaStore.put(merged)
                _revision.value++
                _status.value = null
                val n = merged.credits.size
                emit(
                    buildString {
                        append("Album meta · ")
                        if (merged.released.isNotBlank()) append(merged.released).append(" · ")
                        append("$n credit(s)")
                        if (merged.notes.isNotBlank()) append(" · notes")
                    },
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _status.value = null
                emit("Album fetch failed: ${e.message ?: "network error"}")
            }
        }
    }
}
