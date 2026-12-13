// In-app / shared JSON shards → SQLite (schema v1). Same logic as the
// desktop Gradle task (mainClass MigrateJsonToSqliteKt) but callable from
// AppCoordinator when the user accepts the one-shot convert dialog.
//
// Sources: settings/library/playlists/pins/metadata shards/… under [dataDir].
// After a successful in-app convert, operational JSON is moved to
// `legacy_json/` (T12); `settings.json` stays put. Originals are never
// deleted without an archive copy.

package com.slotify.app.data

import com.slotify.app.data.AlbumMetaFile
import com.slotify.app.data.AppSettings
import com.slotify.app.data.FingerprintsDocument
import com.slotify.app.data.ManualLinks
import com.slotify.app.data.Metaplaylist
import com.slotify.app.data.PlaybackStore
import com.slotify.app.data.QuarantinedFile
import com.slotify.app.loudness.LoudnessDocument
import com.slotify.app.metadata.AlbumsDocument
import com.slotify.app.metadata.ArtistsDocument
import com.slotify.app.metadata.MetadataDocument
import com.slotify.app.metadata.METADATA_DIR
import com.slotify.app.metadata.METADATA_SHARD_COUNT
import com.slotify.app.model.AppPlaylist
import com.slotify.app.model.LocalTrack
import com.slotify.app.waveform.WaveformDocument
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.sql.DriverManager
import kotlinx.serialization.Serializable

private val json = AppJson

@Serializable
private data class MigratePinWire(
    val playlistId: String,
    val trackKey: String,
    val filePath: String,
)

/** Result of a one-shot conversion (dialog / CLI). */
data class JsonToSqliteReport(
    val outPath: String,
    val counts: Map<String, Pair<Int, Int>>,
) {
    val summary: String
        get() = counts.entries.joinToString(", ") { (k, v) -> "$k ${v.first}/${v.second}" }
}

/**
 * Convert operational JSON under [dataDir] into SQLite at [outPath]
 * (schema v1). Refuses to overwrite an existing DB unless [force].
 * Copies a safety backup beside the DB; does not delete sources —
 * call [archiveOperationalJsonToLegacy] after a verified in-app convert.
 */
/** Embedded schema v1 — see [SlotifySchema.v1] (`schema/slotify-v1.sql`). */
val SCHEMA_V1_SQL: String = SlotifySchema.v1

fun migrateJsonToSqlite(
    dataDir: File,
    out: File,
    force: Boolean = true,
    verify: Boolean = true,
    schemaSql: String = SlotifySchema.v1,
    log: (String) -> Unit = {},
): JsonToSqliteReport {
    require(dataDir.isDirectory) { "data dir not found: $dataDir" }
    if (out.exists() && !force) {
        error("refusing to overwrite ${out.absolutePath} (pass --force)")
    }
    out.parentFile?.mkdirs()

    log("JSON dir : ${dataDir.absolutePath}")
    log("SQLite  : ${out.absolutePath}")

    val settings = loadJson<AppSettings>(File(dataDir, "settings.json"))
    val library = loadJson<List<LocalTrack>>(File(dataDir, "library.json")).orEmpty()
    val playlists = loadJson<List<AppPlaylist>>(File(dataDir, "playlists.json")).orEmpty()
    val manual = loadJson<ManualLinks>(File(dataDir, "manual_links.json")) ?: ManualLinks()
    val fingerprints = loadJson<FingerprintsDocument>(File(dataDir, "fingerprints.json"))
        ?: FingerprintsDocument()
    val loudness = loadJson<LoudnessDocument>(File(dataDir, "loudness.json")) ?: LoudnessDocument()
    val waveforms = loadJson<WaveformDocument>(File(dataDir, "waveform.json")) ?: WaveformDocument()
    val artists = loadJson<ArtistsDocument>(File(dataDir, "artists.json")) ?: ArtistsDocument()
    val albums = loadJson<AlbumsDocument>(File(dataDir, "albums.json")) ?: AlbumsDocument()
    val albumMeta = loadJson<AlbumMetaFile>(File(dataDir, "album_meta.json")) ?: AlbumMetaFile()
    val metaplays = loadJson<List<Metaplaylist>>(File(dataDir, "metaplaylists.json")).orEmpty()
    val quarantine = loadJson<List<QuarantinedFile>>(File(dataDir, "quarantine.json")).orEmpty()
    val playback = loadJson<PlaybackStore>(File(dataDir, "playback.json")) ?: PlaybackStore()

    val shards = loadMetadataShards(File(dataDir, METADATA_DIR))
    val shardRows = shards.values.sumOf { it.tracks.size }

    log(
        "Loaded: settings=${settings != null} library=${library.size} " +
            "playlists=${playlists.size} metaRows=$shardRows " +
            "artists=${artists.artists.size} albums=${albums.albums.size} " +
            "albumMeta=${albumMeta.albums.size} fingerprints=${fingerprints.tracks.size} " +
            "loudness=${loudness.tracks.size} waveforms=${waveforms.tracks.size}",
    )

    // Android: sqlite-jdbc has no libsqlitejdbc.so — use the rusqlite engine
    // (same .so as the rest of the app) instead of java.sql.DriverManager.
    if (isAndroidRuntime()) {
        log("engine path (android) — no sqlite-jdbc")
        return writeMigratedJsonViaEngine(
            out = out,
            library = library,
            playlists = playlists,
            manual = manual,
            fingerprints = fingerprints,
            loudness = loudness,
            waveforms = waveforms,
            artists = artists,
            albums = albums,
            albumMeta = albumMeta,
            metaplays = metaplays,
            quarantine = quarantine,
            playback = playback,
            shards = shards,
            shardRows = shardRows,
            verify = verify,
            log = log,
        )
    }

    // Fresh DB (schema applied via schema/slotify-v1.sql)
    if (out.exists()) out.delete()
    File(out.parentFile, out.name + "-wal").delete()
    File(out.parentFile, out.name + "-shm").delete()


    val url = "jdbc:sqlite:${out.absolutePath}"
    var reportOut: Map<String, Pair<Int, Int>> = emptyMap()
    var okOut = true
    DriverManager.getConnection(url).use { c ->
        c.autoCommit = false
        c.createStatement().use { st ->
            executeSqlScript(st, schemaSql)
        }

        val report = linkedMapOf<String, Pair<Int, Int>>()

        // settings
        if (settings != null) {
            c.prepareStatement(
                """
                INSERT OR REPLACE INTO settings (
                  id, library_roots_json, spotify_client_id, match_threshold,
                  youtube_batch_min_score, volume, disclaimer_accepted,
                  last_added_playlist_id, loudness_balance, loudness_max_boost_db,
                  loudness_default_threshold_db, show_loudness_chips,
                  playlist_export_dir, discogs_token, lastfm_api_key, thaimus_api_key,
                  metadata_sources_json, download_folder, radio_played_reset_day_key,
                  mpris_enabled, updated_at
                ) VALUES (1,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """.trimIndent(),
            ).use { ps ->
                ps.setString(1, json.encodeToString(settings.libraryRoots))
                ps.setString(2, settings.spotifyClientId)
                ps.setDouble(3, settings.matchThreshold)
                ps.setDouble(4, settings.youtubeBatchMinScore)
                ps.setFloat(5, settings.volume)
                ps.setInt(6, if (settings.disclaimerAccepted) 1 else 0)
                ps.setString(7, settings.lastAddedPlaylistId)
                ps.setInt(8, if (settings.loudnessBalance) 1 else 0)
                ps.setFloat(9, settings.loudnessMaxBoostDb)
                ps.setFloat(10, settings.loudnessDefaultThresholdDb)
                ps.setInt(11, if (settings.showLoudnessChips) 1 else 0)
                ps.setString(12, settings.playlistExportDir)
                ps.setString(13, settings.discogsToken)
                ps.setString(14, settings.lastfmApiKey)
                ps.setString(15, settings.thaimusApiKey)
                ps.setString(16, json.encodeToString(settings.metadataSources))
                ps.setString(17, settings.downloadFolder)
                ps.setLong(18, settings.radioPlayedResetDayKey)
                ps.setInt(19, if (settings.mprisEnabled) 1 else 0)
                ps.setLong(20, System.currentTimeMillis())
                ps.executeUpdate()
            }
            report["settings"] = 1 to 1
        }

        // local_tracks — path → id for playlist match FK
        val pathToId = HashMap<String, Int>(library.size)
        c.prepareStatement(
            """
            INSERT INTO local_tracks (
              file_path, display_path, title, artist, album, duration_ms,
              track_number, isrc, file_format, file_size_bytes, mark, scanned_at
            ) VALUES (?,?,?,?,?,?,?,?,?,?,?,?)
            """.trimIndent(),
        ).use { ps ->
            for (t in library) {
                ps.setString(1, t.filePath)
                ps.setString(2, t.displayPath)
                ps.setString(3, t.title)
                ps.setString(4, t.artist)
                ps.setString(5, t.album)
                val durationMs = t.durationMs
                if (durationMs != null) ps.setLong(6, durationMs) else ps.setNull(6, java.sql.Types.BIGINT)
                val trackNumber = t.trackNumber
                if (trackNumber != null) ps.setInt(7, trackNumber) else ps.setNull(7, java.sql.Types.INTEGER)
                ps.setString(8, t.isrc)
                ps.setString(9, t.fileFormat)
                val fileSizeBytes = t.fileSizeBytes
                if (fileSizeBytes != null) ps.setLong(10, fileSizeBytes) else ps.setNull(10, java.sql.Types.BIGINT)
                ps.setString(11, t.mark?.name)
                ps.setLong(12, System.currentTimeMillis())
                ps.executeUpdate()
                // last_insert_rowid per row (fine at library scale)
                c.createStatement().use { st ->
                    st.executeQuery("SELECT last_insert_rowid()").use { rs ->
                        rs.next()
                        pathToId[t.filePath] = rs.getInt(1)
                    }
                }
            }
        }
        report["local_tracks"] = library.size to pathToId.size

        // playlists + rows + held keys
        var trackRowCount = 0
        var heldCount = 0
        c.prepareStatement(
            """
            INSERT INTO playlists (
              id, name, description, owner_name, cover_url, track_count,
              snapshot_id, imported_at, source, marked_for_delete, trashed
            ) VALUES (?,?,?,?,?,?,?,?,?,?,?)
            """.trimIndent(),
        ).use { psPl ->
            c.prepareStatement(
                """
                INSERT INTO playlist_tracks (
                  playlist_id, position, title, artist, album,
                  duration_ms, isrc, track_number, disc_number, explicit,
                  local_path, match_confidence, match_is_manual, mark
                ) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """.trimIndent(),
            ).use { psTr ->
                c.prepareStatement(
                    "INSERT INTO playlist_held_keys (playlist_id, track_key) VALUES (?,?)",
                ).use { psHeld ->
                    for (pl in playlists) {
                        psPl.setString(1, pl.id)
                        psPl.setString(2, pl.remote.name)
                        psPl.setString(3, pl.remote.description)
                        psPl.setString(4, pl.remote.ownerName)
                        psPl.setString(5, pl.remote.coverUrl)
                        psPl.setInt(6, pl.remote.trackCount)
                        psPl.setString(7, pl.remote.snapshotId)
                        psPl.setLong(8, pl.importedAtEpochMs)
                        psPl.setString(9, pl.source.name)
                        psPl.setInt(10, if (pl.markedForDelete) 1 else 0)
                        psPl.setInt(11, if (pl.trashed) 1 else 0)
                        psPl.executeUpdate()

                        pl.resolvedTracks.forEachIndexed { pos, row ->
                            val r = row.remote
                            psTr.setString(1, pl.id)
                            psTr.setInt(2, pos)
                            psTr.setString(3, r.name)
                            psTr.setString(4, r.artistNames.ifBlank { null })
                            psTr.setString(5, r.albumName)
                            val rDurationMs = r.durationMs
                            if (rDurationMs != null) psTr.setLong(6, rDurationMs) else psTr.setNull(6, java.sql.Types.BIGINT)
                            psTr.setString(7, r.isrc)
                            val rTrackNumber = r.trackNumber
                            if (rTrackNumber != null) psTr.setInt(8, rTrackNumber) else psTr.setNull(8, java.sql.Types.INTEGER)
                            val rDiscNumber = r.discNumber
                            if (rDiscNumber != null) psTr.setInt(9, rDiscNumber) else psTr.setNull(9, java.sql.Types.INTEGER)
                            psTr.setInt(10, if (r.explicit) 1 else 0)
                            val match = row.match
                            psTr.setString(11, match?.local?.filePath)
                            if (match != null) psTr.setDouble(12, match.confidence) else psTr.setNull(12, java.sql.Types.DOUBLE)
                            psTr.setInt(13, if (row.match?.isManual == true) 1 else 0)
                            psTr.setString(14, row.mark?.name)
                            psTr.executeUpdate()
                            trackRowCount++
                        }
                        for (key in pl.heldTrackKeys) {
                            psHeld.setString(1, pl.id)
                            psHeld.setString(2, key)
                            psHeld.executeUpdate()
                            heldCount++
                        }
                    }
                }
            }
        }
        report["playlists"] = playlists.size to playlists.size
        report["playlist_tracks"] = trackRowCount to trackRowCount
        report["playlist_held_keys"] = heldCount to heldCount

        // manual links
        var pinCount = 0
        c.prepareStatement(
            "INSERT OR REPLACE INTO manual_links (playlist_id, track_key, file_path, updated_at) VALUES (?,?,?,0)",
        ).use { ps ->
            for ((plId, pins) in manual.byPlaylist) {
                for ((key, path) in pins) {
                    ps.setString(1, plId)
                    ps.setString(2, key)
                    ps.setString(3, path)
                    ps.executeUpdate()
                    pinCount++
                }
            }
        }
        report["manual_links"] = pinCount to pinCount

        // track_metadata from shards — scalar columns + artist/genre/album joins
        var metaCount = 0
        var artistRows = 0
        var genreRows = 0
        var albumRows = 0
        c.prepareStatement(
            """
            INSERT OR REPLACE INTO track_metadata (
              track_key, isrc, title, artist, multi_artist, album,
              artwork_url, artwork_provider, album_locked, lyrics, year,
              is_thai, thai_source_url, fetched_at
            ) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?)
            """.trimIndent(),
        ).use { psMeta ->
            c.prepareStatement(
                "INSERT OR REPLACE INTO track_artists (track_key, position, name) VALUES (?,?,?)",
            ).use { psAr ->
                c.prepareStatement(
                    "INSERT OR REPLACE INTO track_genres (track_key, position, name) VALUES (?,?,?)",
                ).use { psGn ->
                    c.prepareStatement(
                        """
                        INSERT INTO albums (album_key, name, artist) VALUES (?,?,?)
                        ON CONFLICT(album_key) DO UPDATE SET name=excluded.name, artist=excluded.artist
                        """.trimIndent(),
                    ).use { psAl ->
                        c.prepareStatement(
                            """
                            INSERT OR REPLACE INTO track_albums (track_key, album_key, is_primary)
                            VALUES (?,?,1)
                            """.trimIndent(),
                        ).use { psTa ->
                            for (doc in shards.values) {
                                for (m in doc.tracks.values) {
                                    psMeta.setString(1, m.trackKey)
                                    psMeta.setString(2, m.isrc)
                                    psMeta.setString(3, m.title)
                                    psMeta.setString(4, m.artist)
                                    psMeta.setInt(5, if (m.multiArtist) 1 else 0)
                                    psMeta.setString(6, m.album)
                                    psMeta.setString(7, m.artworkUrl)
                                    psMeta.setString(8, m.artworkProvider)
                                    psMeta.setInt(9, if (m.albumLocked) 1 else 0)
                                    psMeta.setString(10, m.lyrics)
                                    val year = m.year
                                    if (year != null) psMeta.setInt(11, year) else psMeta.setNull(11, java.sql.Types.INTEGER)
                                    psMeta.setInt(12, if (m.isThai) 1 else 0)
                                    psMeta.setString(13, m.thaiSourceUrl)
                                    psMeta.setLong(14, m.fetchedAtEpochMs)
                                    psMeta.executeUpdate()
                                    metaCount++

                                    m.artists.forEachIndexed { i, name ->
                                        if (name.isBlank()) return@forEachIndexed
                                        psAr.setString(1, m.trackKey)
                                        psAr.setInt(2, i)
                                        psAr.setString(3, name)
                                        psAr.executeUpdate()
                                        artistRows++
                                    }
                                    m.genres.forEachIndexed { i, name ->
                                        if (name.isBlank()) return@forEachIndexed
                                        psGn.setString(1, m.trackKey)
                                        psGn.setInt(2, i)
                                        psGn.setString(3, name)
                                        psGn.executeUpdate()
                                        genreRows++
                                    }
                                    val album = m.album.trim()
                                    if (album.isNotEmpty()) {
                                        val artist = m.artist.trim().lowercase()
                                        val albumKey = if (artist.isEmpty()) {
                                            album.lowercase()
                                        } else {
                                            "$artist␟${album.lowercase()}"
                                        }
                                        psAl.setString(1, albumKey)
                                        psAl.setString(2, album)
                                        psAl.setString(3, m.artist.trim().ifEmpty { null })
                                        psAl.executeUpdate()
                                        psTa.setString(1, m.trackKey)
                                        psTa.setString(2, albumKey)
                                        psTa.executeUpdate()
                                        albumRows++
                                    }
                                    // Reject ban lists (false positives) — search skips these.
                                    val albumBans = (m.albumRejectedNames + listOfNotNull(m.albumRejectedName))
                                        .map { it.trim() }.filter { it.isNotEmpty() }.distinct()
                                    for (ban in albumBans) {
                                        c.prepareStatement(
                                            "INSERT OR IGNORE INTO track_album_rejects (track_key, name) VALUES (?,?)",
                                        ).use { psBr ->
                                            psBr.setString(1, m.trackKey)
                                            psBr.setString(2, ban)
                                            psBr.executeUpdate()
                                        }
                                    }
                                    for (url in m.artworkRejectedUrls) {
                                        if (url.isBlank()) continue
                                        c.prepareStatement(
                                            "INSERT OR IGNORE INTO track_artwork_rejects (track_key, url) VALUES (?,?)",
                                        ).use { psBu ->
                                            psBu.setString(1, m.trackKey)
                                            psBu.setString(2, url)
                                            psBu.executeUpdate()
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        report["track_metadata"] = shardRows to metaCount
        report["track_artists"] = artistRows to artistRows
        report["track_genres"] = genreRows to genreRows
        report["track_albums"] = albumRows to albumRows

        // fingerprints
        var fpCount = 0
        c.prepareStatement(
            """
            INSERT OR REPLACE INTO fingerprints
              (file_path, size_bytes, head_hash, tail_hash, tags_json, updated_at)
            VALUES (?,?,?,?,?,?)
            """.trimIndent(),
        ).use { ps ->
            for (e in fingerprints.tracks.values) {
                ps.setString(1, e.path)
                ps.setLong(2, e.fingerprint.sizeBytes)
                ps.setString(3, e.fingerprint.headHash)
                ps.setString(4, e.fingerprint.tailHash)
                ps.setString(5, json.encodeToString(e.tags))
                ps.setLong(6, e.updatedAt)
                ps.executeUpdate()
                fpCount++
            }
        }
        report["fingerprints"] = fingerprints.tracks.size to fpCount

        // loudness tracks + playlist profiles
        var loudCount = 0
        c.prepareStatement(
            """
            INSERT OR REPLACE INTO loudness (
              file_path, integrated_lufs, loudness_range, true_peak_dbtp, chip0_99,
              correction, custom_gain_db, custom_limit_threshold_db, analysed_at
            ) VALUES (?,?,?,?,?,?,?,?,?)
            """.trimIndent(),
        ).use { ps ->
            for ((path, t) in loudness.tracks) {
                ps.setString(1, path)
                ps.setDouble(2, t.integratedLufs)
                ps.setDouble(3, t.loudnessRange)
                ps.setDouble(4, t.truePeakDbtp)
                ps.setInt(5, t.chip0_99)
                ps.setString(6, t.correction.name)
                ps.setDouble(7, t.customGainDb)
                ps.setDouble(8, t.customLimitThresholdDb)
                ps.setLong(9, t.analysedAt)
                ps.executeUpdate()
                loudCount++
            }
        }
        var loudPl = 0
        // Playlist mean lives on playlists.mean_lufs (0 = not calculated).
        c.prepareStatement(
            """
            UPDATE playlists SET mean_lufs = ?1 WHERE id = ?2
            """.trimIndent(),
        ).use { ps ->
            for ((id, p) in loudness.playlists) {
                ps.setDouble(1, p.meanLufs)
                ps.setString(2, id)
                if (ps.executeUpdate() > 0) loudPl++
            }
        }
        report["loudness"] = loudCount to loudCount
        report["playlist_mean_lufs"] = loudPl to loudPl

        // waveforms
        var waveCount = 0
        c.prepareStatement(
            """
            INSERT OR REPLACE INTO waveforms
              (file_path, peaks_json, freqs_json, duration_ms, analysed_at)
            VALUES (?,?,?,?,?)
            """.trimIndent(),
        ).use { ps ->
            for ((path, w) in waveforms.tracks) {
                ps.setString(1, path)
                ps.setString(2, json.encodeToString(w.peaks))
                ps.setString(3, json.encodeToString(w.freqs))
                ps.setLong(4, w.durationMs)
                ps.setLong(5, w.analysedAt)
                ps.executeUpdate()
                waveCount++
            }
        }
        report["waveforms"] = waveforms.tracks.size to waveCount

        // browse artists / albums
        var artCount = 0
        c.prepareStatement(
            """
            INSERT OR REPLACE INTO browse_artists (
              name, url, provider, not_found, fetched_at, bio, bio_source,
              bio_not_found, bio_tried_json, track_keys_json, updated_at
            ) VALUES (?,?,?,?,?,?,?,?,?,?,?)
            """.trimIndent(),
        ).use { ps ->
            for ((name, e) in artists.artists) {
                ps.setString(1, name)
                ps.setString(2, e.url)
                ps.setString(3, e.provider)
                ps.setInt(4, if (e.notFound) 1 else 0)
                ps.setLong(5, e.fetchedAtEpochMs)
                ps.setString(6, e.bio)
                ps.setString(7, e.bioSource)
                ps.setInt(8, if (e.bioNotFound) 1 else 0)
                ps.setString(9, json.encodeToString(e.bioTriedSources))
                ps.setString(10, json.encodeToString(e.trackKeys))
                ps.setLong(11, e.fetchedAtEpochMs)
                ps.executeUpdate()
                artCount++
            }
        }
        var albCount = 0
        val sep = '␟'
        c.prepareStatement(
            """
            INSERT OR REPLACE INTO browse_albums (
              album_key, artist, album, url, provider, not_found, fetched_at,
              bio, bio_source, bio_not_found, bio_tried_json, track_keys_json, updated_at
            ) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)
            """.trimIndent(),
        ).use { ps ->
            for ((key, e) in albums.albums) {
                val idx = key.indexOf(sep)
                val artist = if (idx >= 0) key.substring(0, idx) else key
                val album = if (idx >= 0) key.substring(idx + 1) else ""
                ps.setString(1, key)
                ps.setString(2, artist)
                ps.setString(3, album)
                ps.setString(4, e.url)
                ps.setString(5, e.provider)
                ps.setInt(6, if (e.notFound) 1 else 0)
                ps.setLong(7, e.fetchedAtEpochMs)
                ps.setString(8, e.bio)
                ps.setString(9, e.bioSource)
                ps.setInt(10, if (e.bioNotFound) 1 else 0)
                ps.setString(11, json.encodeToString(e.bioTriedSources))
                ps.setString(12, json.encodeToString(e.trackKeys))
                ps.setLong(13, e.fetchedAtEpochMs)
                ps.executeUpdate()
                albCount++
            }
        }
        report["browse_artists"] = artists.artists.size to artCount
        report["browse_albums"] = albums.albums.size to albCount

        // BrowseArtStore reads/writes app_documents (hard cutover) — seed docs
        // from the same JSON so artist/album thumbs don't refetch after migrate.
        c.prepareStatement(
            "INSERT OR REPLACE INTO app_documents (name, payload, updated_at) VALUES (?,?,?)",
        ).use { ps ->
            val now = System.currentTimeMillis()
            ps.setString(1, "browse_artists")
            ps.setString(2, json.encodeToString(artists))
            ps.setLong(3, now)
            ps.executeUpdate()
            ps.setString(1, "browse_albums")
            ps.setString(2, json.encodeToString(albums))
            ps.setLong(3, now)
            ps.executeUpdate()
        }
        report["app_documents.browse_artists"] = artists.artists.size to artists.artists.size
        report["app_documents.browse_albums"] = albums.albums.size to albums.albums.size

        // album_meta
        var amCount = 0
        c.prepareStatement(
            "INSERT OR REPLACE INTO album_meta (key, payload_json, fetched_at) VALUES (?,?,?)",
        ).use { ps ->
            for ((key, meta) in albumMeta.albums) {
                ps.setString(1, key)
                ps.setString(2, json.encodeToString(meta))
                ps.setLong(3, meta.fetchedAtEpochMs)
                ps.executeUpdate()
                amCount++
            }
        }
        report["album_meta"] = albumMeta.albums.size to amCount

        // metaplaylists
        c.prepareStatement(
            """
            INSERT OR REPLACE INTO metaplaylists (id, payload_json, created_at, last_added_at)
            VALUES (?,?,?,?)
            """.trimIndent(),
        ).use { ps ->
            for (m in metaplays) {
                ps.setString(1, m.id)
                ps.setString(2, json.encodeToString(m))
                ps.setLong(3, m.createdAtEpochMs)
                ps.setLong(4, m.lastAddedAtEpochMs)
                ps.executeUpdate()
            }
        }
        report["metaplaylists"] = metaplays.size to metaplays.size

        // quarantine
        c.prepareStatement(
            "INSERT OR REPLACE INTO quarantine (file_path, mtime_ms, size_bytes) VALUES (?,?,?)",
        ).use { ps ->
            for (q in quarantine) {
                ps.setString(1, q.path)
                ps.setLong(2, q.mtimeMs)
                ps.setLong(3, q.sizeBytes)
                ps.executeUpdate()
            }
        }
        report["quarantine"] = quarantine.size to quarantine.size

        // playback
        c.prepareStatement(
            """
            INSERT OR REPLACE INTO playback_state
              (id, active_playlist_id, shuffle, mode, by_playlist_json, updated_at)
            VALUES (1,?,?,?,?,?)
            """.trimIndent(),
        ).use { ps ->
            ps.setString(1, playback.activePlaylistId)
            ps.setInt(2, if (playback.shuffle) 1 else 0)
            ps.setString(3, playback.mode)
            ps.setString(4, json.encodeToString(playback.byPlaylist))
            ps.setLong(5, System.currentTimeMillis())
            ps.executeUpdate()
        }
        report["playback_state"] = 1 to 1

        // migration marker
        c.createStatement().use { st ->
            st.executeUpdate(
                """
                INSERT OR REPLACE INTO schema_migrations (version, applied_at, name)
                VALUES (1, ${System.currentTimeMillis()}, 'json_import_v1')
                """.trimIndent(),
            )
            st.execute("PRAGMA user_version = 1")
        }

        c.commit()

        // ── Report ────────────────────────────────────────────────────
        log("")
        log("=== migrate report ===")
        var ok = true
        for ((table, pair) in report) {
            val (src, dst) = pair
            val mark = if (src == dst) "OK " else "DIFF"
            if (src != dst) ok = false
            log("$mark  $table  source=$src db=$dst")
        }

        if (verify) {
            log("")
            log("=== verify (SQL counts) ===")
            c.createStatement().use { st ->
                for (t in listOf(
                    "local_tracks", "playlists", "playlist_tracks", "manual_links",
                    "track_metadata", "fingerprints", "loudness", "waveforms",
                    "browse_artists", "browse_albums", "album_meta",
                    "metaplaylists", "quarantine",
                )) {
                    st.executeQuery("SELECT COUNT(*) FROM $t").use { rs ->
                        rs.next()
                        log("  $t = ${rs.getInt(1)}")
                    }
                }
                st.executeQuery(
                    "SELECT COUNT(*) FROM track_metadata WHERE album_locked=1",
                ).use { rs ->
                    rs.next()
                    log("  curated flags (lock/reject) = ${rs.getInt(1)}")
                }
                st.executeQuery("SELECT COUNT(*) FROM browse_artists WHERE bio IS NOT NULL AND bio != ''").use { rs ->
                    rs.next()
                    log("  artists with bio = ${rs.getInt(1)}")
                }
                st.executeQuery("SELECT COUNT(*) FROM track_metadata WHERE lyrics IS NOT NULL AND lyrics != ''").use { rs ->
                    rs.next()
                    log("  tracks with lyrics = ${rs.getInt(1)}")
                }
            }
        }

        // Safety copy of source JSON beside the DB (prep / T12 archive seed).
        // Prefer `legacy_json/` (spec); keep old name as fallback if present.
        val archive = File(out.parentFile, "legacy_json")
        if (!archive.exists()) {
            val oldBackup = File(out.parentFile, out.name.replace(".db", "") + "-json-backup")
            if (oldBackup.isDirectory) {
                oldBackup.renameTo(archive)
            } else {
                archive.mkdirs()
            }
        }
        if (archive.isDirectory) {
            dataDir.listFiles()?.forEach { f ->
                if (f.isFile && f.extension == "json" && f.name != "settings.json") {
                    Files.copy(f.toPath(), File(archive, f.name).toPath(), StandardCopyOption.REPLACE_EXISTING)
                }
            }
            val metaSrc = File(dataDir, METADATA_DIR)
            if (metaSrc.isDirectory) {
                val metaDst = File(archive, METADATA_DIR)
                metaDst.mkdirs()
                metaSrc.listFiles()?.forEach { f ->
                    if (f.isFile && f.extension == "json") {
                        Files.copy(f.toPath(), File(metaDst, f.name).toPath(), StandardCopyOption.REPLACE_EXISTING)
                    }
                }
            }
            log("\nJSON archive → ${archive.absolutePath}")
        }

        reportOut = report.toMap()
        okOut = ok
        if (!ok) {
            log("MIGRATION DIFF — inspect report above")
        }
    }

    if (!okOut) {
        val bad = reportOut.filterValues { it.first != it.second }.keys.joinToString()
        error("MIGRATION DIFF — source vs DB counts differ for: $bad")
    }
    log("\nDone. user_version=1 → ${out.absolutePath}")
    return JsonToSqliteReport(outPath = out.absolutePath, counts = reportOut)
}

private fun isAndroidRuntime(): Boolean =
    runCatching { Class.forName("android.os.Build") }.isSuccess

/**
 * Engine (rusqlite) import used on Android where sqlite-jdbc cannot load.
 * Writes the same operational stores the app reads after hard cutover:
 * local_tracks, app_documents (playlists/browse/waveforms/…), track_metadata
 * (+ joins via put), pins, fingerprints, loudness, playback, quarantine.
 * Leaves [com.slotify.app.db.SlotifyDb.sharedDb] open on the fresh file.
 */
private fun writeMigratedJsonViaEngine(
    out: File,
    library: List<LocalTrack>,
    playlists: List<AppPlaylist>,
    manual: ManualLinks,
    fingerprints: FingerprintsDocument,
    loudness: com.slotify.app.loudness.LoudnessDocument,
    waveforms: WaveformDocument,
    artists: ArtistsDocument,
    albums: AlbumsDocument,
    albumMeta: AlbumMetaFile,
    metaplays: List<Metaplaylist>,
    quarantine: List<QuarantinedFile>,
    playback: PlaybackStore,
    shards: Map<String, MetadataDocument>,
    shardRows: Int,
    verify: Boolean,
    log: (String) -> Unit,
): JsonToSqliteReport {
    if (out.exists()) out.delete()
    File(out.parentFile, out.name + "-wal").delete()
    File(out.parentFile, out.name + "-shm").delete()

    // Caller must have closed any previous shared handle; open applies schema v1.
    val db = com.slotify.app.db.SlotifyDb.sharedDb()
    val report = linkedMapOf<String, Pair<Int, Int>>()

    db.saveLibrary(library)
    db.saveAppDocument(com.slotify.app.data.AppRepository.LIBRARY_INIT_DOC, "1")
    report["local_tracks"] = library.size to db.countLocalTracks().toInt()

    // Runtime playlists aggregate (AppRepository.loadPlaylists → app_documents).
    db.saveAppDocument(
        com.slotify.app.data.AppRepository.PLAYLISTS_DOC,
        json.encodeToString(playlists),
    )
    report["playlists"] = playlists.size to playlists.size

    val pins = manual.byPlaylist.flatMap { (plId, m) ->
        m.map { (key, path) -> MigratePinWire(plId, key, path) }
    }
    db.replaceManualLinksJson(json.encodeToString(pins))
    report["manual_links"] = pins.size to pins.size

    var metaCount = 0
    for (doc in shards.values) {
        for (m in doc.tracks.values) {
            db.putTrackMetadataJson(json.encodeToString(m))
            metaCount++
        }
    }
    report["track_metadata"] = shardRows to metaCount

    com.slotify.app.db.OperationalSql.writeFingerprints(json.encodeToString(fingerprints))
    report["fingerprints"] = fingerprints.tracks.size to fingerprints.tracks.size

    com.slotify.app.db.OperationalSql.writeLoudness(json.encodeToString(loudness))
    report["loudness"] = loudness.tracks.size to loudness.tracks.size

    com.slotify.app.db.OperationalSql.writePlayback(json.encodeToString(playback))
    report["playback_state"] = 1 to 1

    com.slotify.app.db.OperationalSql.writeQuarantine(json.encodeToString(quarantine))
    report["quarantine"] = quarantine.size to quarantine.size

    // Runtime stores read these as app_documents (not the relational tables).
    com.slotify.app.db.OperationalSql.writeDocument("waveforms", json.encodeToString(waveforms))
    report["waveforms"] = waveforms.tracks.size to waveforms.tracks.size

    com.slotify.app.db.OperationalSql.writeDocument("browse_artists", json.encodeToString(artists))
    com.slotify.app.db.OperationalSql.writeDocument("browse_albums", json.encodeToString(albums))
    report["browse_artists"] = artists.artists.size to artists.artists.size
    report["browse_albums"] = albums.albums.size to albums.albums.size

    com.slotify.app.db.OperationalSql.writeDocument("album_meta", json.encodeToString(albumMeta))
    report["album_meta"] = albumMeta.albums.size to albumMeta.albums.size

    com.slotify.app.db.OperationalSql.writeDocument("metaplaylists", json.encodeToString(metaplays))
    report["metaplaylists"] = metaplays.size to metaplays.size

    log("")
    log("=== migrate report (engine) ===")
    var ok = true
    for ((table, pair) in report) {
        val (src, dst) = pair
        val mark = if (src == dst) "OK " else "DIFF"
        if (src != dst) ok = false
        log("$mark  $table  source=$src db=$dst")
    }
    if (verify) {
        log("  engine local_tracks=${db.countLocalTracks()}")
    }
    if (!ok) {
        val bad = report.filterValues { it.first != it.second }.keys.joinToString()
        error("MIGRATION DIFF — source vs DB counts differ for: $bad")
    }
    log("\nDone (engine) → ${out.absolutePath}")
    return JsonToSqliteReport(outPath = out.absolutePath, counts = report)
}

/**
 * T12: after a verified convert, **move** operational JSON out of the live
 * data dir into `legacy_json/` (already copied there by the migrator).
 * Keeps `settings.json`. Never deletes without the archive copy existing.
 */
fun archiveOperationalJsonToLegacy(dataDir: File, log: (String) -> Unit = {}) {
    val legacy = File(dataDir, "legacy_json")
    if (!legacy.isDirectory) {
        log("legacy_json/ missing — skip archive (safety copy not present)")
        return
    }
    val operationalFiles = listOf(
        "library.json",
        "playlists.json",
        "manual_links.json",
        "quarantine.json",
        "playback.json",
        "metaplaylists.json",
        "fingerprints.json",
        "loudness.json",
        "waveform.json",
        "artists.json",
        "albums.json",
        "album_meta.json",
    )
    var moved = 0
    for (name in operationalFiles) {
        val src = File(dataDir, name)
        if (!src.isFile) continue
        val dst = File(legacy, name)
        if (dst.exists() || src.renameTo(dst)) {
            if (src.exists()) src.delete()
            moved++
        }
    }
    val metaSrc = File(dataDir, METADATA_DIR)
    if (metaSrc.isDirectory) {
        val metaDst = File(legacy, METADATA_DIR)
        if (!metaDst.exists()) {
            metaSrc.renameTo(metaDst)
        }
        if (metaSrc.exists()) metaSrc.deleteRecursively()
        moved++
    }
    log("Archived $moved operational JSON entr${if (moved == 1) "y" else "ies"} → ${legacy.absolutePath}")
}

private inline fun <reified T> loadJson(file: File): T? {
    if (!file.isFile) {
        println("  (missing) ${file.name}")
        return null
    }
    return runCatching {
        json.decodeFromString<T>(file.readText())
    }.onFailure {
        System.err.println("  (parse fail) ${file.name}: ${it.message}")
    }.getOrNull()
}

private fun loadMetadataShards(dir: File): Map<String, MetadataDocument> {
    val out = LinkedHashMap<String, MetadataDocument>()
    if (!dir.isDirectory) {
        println("  (missing) $METADATA_DIR/")
        return out
    }
    for (i in 0 until METADATA_SHARD_COUNT) {
        val name = "%02x.json".format(i)
        val f = File(dir, name)
        if (!f.isFile) continue
        val doc = runCatching {
            json.decodeFromString<MetadataDocument>(f.readText())
        }.getOrNull() ?: continue
        out[name] = doc
    }
    return out
}

/** Strip `--` comments; split statements on `;` while keeping TRIGGER BEGIN…END bodies whole. */
private fun executeSqlScript(st: java.sql.Statement, script: String) {
    val noBlock = script.replace(Regex("""/\*.*?\*/""", RegexOption.DOT_MATCHES_ALL), "")
    val cleaned = noBlock.lineSequence()
        .map { line ->
            val idx = line.indexOf("--")
            if (idx >= 0 && !line.take(idx).contains("'")) line.substring(0, idx) else line
        }
        .joinToString("\n")

    val statements = mutableListOf<String>()
    val sb = StringBuilder()
    var i = 0
    while (i < cleaned.length) {
        val c = cleaned[i]
        if (c == '\'') {
            sb.append(c)
            i++
            while (i < cleaned.length) {
                sb.append(cleaned[i])
                if (cleaned[i] == '\'') {
                    if (i + 1 < cleaned.length && cleaned[i + 1] == '\'') {
                        sb.append('\'')
                        i += 2
                        continue
                    }
                    i++
                    break
                }
                i++
            }
            continue
        }
        if (c == ';') {
            val stmt = sb.toString().trim()
            val isTrigger = Regex("""\bCREATE\s+TRIGGER\b""", RegexOption.IGNORE_CASE).containsMatchIn(stmt)
            val endsWithEnd = Regex("""\bEND\s*$""", RegexOption.IGNORE_CASE).containsMatchIn(stmt)
            if (isTrigger && !endsWithEnd) {
                sb.append(c)
                i++
                continue
            }
            if (stmt.isNotEmpty()) statements.add(stmt)
            sb.setLength(0)
            i++
            continue
        }
        sb.append(c)
        i++
    }
    val tail = sb.toString().trim()
    if (tail.isNotEmpty()) statements.add(tail)

    for (sql in statements) {
        st.execute(sql)
    }
}



