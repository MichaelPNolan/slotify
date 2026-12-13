package com.slotify.app.db

import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import uniffi.slotify_engine.LocalTrackSnapshot
import uniffi.slotify_engine.SettingsSnapshot

/**
 * T8/T9 smoke: Kotlin → UniFFI → Rust slotify-db on desktop (linux-x64).
 * Requires `libslotify_engine.so` on `jna.library.path` (set by Gradle).
 *
 * Settings assertions are **PoC only** — production settings stay in
 * `settings.json` (rule 43). The local_tracks full-row round-trip is the
 * T9 gate surface.
 */
class EngineSmokeTest {
    @Test
    fun openSettingsAndLocalTracksRoundTrip() {
        val dir = createTempDirectory("slotify-engine-smoke").toFile()
        try {
            val dbPath = File(dir, "slotify.db").absolutePath

            SlotifyDb.openDatabase(dbPath).use { db ->
                assertEquals(0L, db.countLocalTracks())

                val defaults = db.getSettings()
                assertTrue(defaults.volume > 0.0)

                val s = SettingsSnapshot(
                    volume = 0.5,
                    matchThreshold = 0.8,
                    youtubeBatchMinScore = 0.9,
                    loudnessBalance = true,
                    showLoudnessChips = false,
                    libraryRootsJson = """["/tmp/music"]""",
                )
                db.saveSettings(s)
                val got = db.getSettings()
                assertEquals(0.5, got.volume, 1e-6)
                assertTrue(got.loudnessBalance)
                assertEquals("""["/tmp/music"]""", got.libraryRootsJson)

                val track = LocalTrackSnapshot(
                    filePath = "/tmp/music/Artist - Song.opus",
                    displayPath = "Artist/Song.opus",
                    title = "Song",
                    artist = "Artist",
                    album = "Album",
                    durationMs = 120_000,
                    trackNumber = 7L,
                    isrc = "USUM71200001",
                    fileFormat = "opus",
                    fileSizeBytes = 4_200_000L,
                    mark = "SKIP",
                )
                db.upsertLocalTrack(track)
                assertEquals(1L, db.countLocalTracks())
                val loaded = db.getLocalTrack(track.filePath)
                assertEquals("Song", loaded?.title)
                assertEquals("Artist", loaded?.artist)
                assertEquals("USUM71200001", loaded?.isrc)
                assertEquals("SKIP", loaded?.mark)
                assertEquals(7L, loaded?.trackNumber)

                // Full list (flag-gated loadLibrary uses this)
                val all = db.listLocalTracks()
                assertEquals(1, all.size)
                assertEquals(track.filePath, all[0].filePath)
                assertEquals(4_200_000L, all[0].fileSizeBytes)
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun localTrackDomainRoundTrip() {
        val dir = createTempDirectory("slotify-engine-domain").toFile()
        try {
            SlotifyDb.openDatabase(File(dir, "slotify.db").absolutePath).use { db ->
                val original = com.slotify.app.model.LocalTrack(
                    filePath = "/tmp/music/Band - Track.flac",
                    title = "Track",
                    artist = "Band",
                    album = "Records",
                    durationMs = 240_000,
                    trackNumber = 2,
                    isrc = "GBAYE0000001",
                    fileFormat = "flac",
                    fileSizeBytes = 32_000_000,
                    displayPath = "Band/Track.flac",
                    mark = com.slotify.app.model.RowMark.DELETE,
                )
                db.saveLibrary(listOf(original))
                val loaded = db.loadLibrary()
                assertEquals(1, loaded.size)
                assertEquals(original, loaded[0])
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun playlistsDocumentAndPinsRoundTrip() {
        val dir = createTempDirectory("slotify-engine-playlists").toFile()
        try {
            SlotifyDb.openDatabase(File(dir, "slotify.db").absolutePath).use { db ->
                // Full-fidelity playlist JSON (match LocalTrack snapshot survives).
                val playlistsJson = """
                    [{"remote":{"id":"p1","name":"Mix","trackCount":1},
                      "resolvedTracks":[{"remote":{"id":"t1","name":"Song"},
                        "match":{"local":{"filePath":"/m/a.opus","title":"Song"},
                                 "confidence":0.9,"isManual":true},
                        "mark":"SKIP"}],
                      "importedAtEpochMs":123,"source":"JSON",
                      "markedForDelete":false,"trashed":false,
                      "heldTrackKeys":["ghost-key"]}]
                """.trimIndent()
                db.saveAppDocument("playlists", playlistsJson)
                assertEquals(playlistsJson, db.getAppDocument("playlists"))

                // Pins: flat wire rows
                val pins = """[{"playlistId":"p1","trackKey":"t1","filePath":"/m/a.opus"}]"""
                db.replaceManualLinksJson(pins)
                assertEquals(pins, db.listManualLinksJson())

                // Overwrite pins wholesale
                db.replaceManualLinksJson("[]")
                assertEquals("[]", db.listManualLinksJson())
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun trackMetadataJsonRoundTripAndFts() {
        val dir = createTempDirectory("slotify-engine-meta").toFile()
        try {
            SlotifyDb.openDatabase(File(dir, "slotify.db").absolutePath).use { db ->
                val meta = com.slotify.app.metadata.TrackMetadata(
                    trackKey = "lib:/m/Queen - Bohemian.opus",
                    isrc = "GBUM71000001",
                    title = "Bohemian Rhapsody",
                    artist = "Queen",
                    artists = listOf("Queen"),
                    multiArtist = false,
                    album = "A Night at the Opera",
                    lyrics = "Is this the real life?",
                    genres = listOf("rock"),
                    year = 1975,
                    fetchedAtEpochMs = 1_700_000_000,
                )
                val json = com.slotify.app.data.AppJson.encodeToString(meta)
                db.putTrackMetadataJson(json)
                val loadedJson = db.getTrackMetadataJson(meta.trackKey)
                assertTrue(loadedJson != null, "missing row")
                val loaded = com.slotify.app.data.AppJson
                    .decodeFromString<com.slotify.app.metadata.TrackMetadata>(loadedJson!!)
                assertEquals(meta.trackKey, loaded.trackKey)
                assertEquals(meta.title, loaded.title)
                assertEquals(meta.artist, loaded.artist)
                assertEquals(meta.artists, loaded.artists)
                assertEquals(meta.album, loaded.album)
                assertEquals(meta.lyrics, loaded.lyrics)
                assertEquals(meta.genres, loaded.genres)
                assertEquals(meta.year, loaded.year)

                val hits = db.searchTrackMetadata("bohemian queen", 10)
                assertEquals(listOf(meta.trackKey), hits)

                assertEquals(1, db.listTrackMetadataJson().let {
                    com.slotify.app.data.AppJson.decodeFromString<List<com.slotify.app.metadata.TrackMetadata>>(it).size
                })
                assertTrue(db.deleteTrackMetadata(meta.trackKey))
                assertEquals(null, db.getTrackMetadataJson(meta.trackKey))
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun loudnessWireChipRoundTrip() {
        val dir = createTempDirectory("slotify-loudness-wire").toFile()
        try {
            SlotifyDb.openDatabase(File(dir, "slotify.db").absolutePath).use { db ->
                // Exact wire JSON OperationalSql emits — chip0_99, not chip099.
                val payload = """
                    [{"filePath":"/m/a.opus","integratedLufs":-14.0,"loudnessRange":5.0,
                      "truePeakDbtp":-1.0,"chip0_99":77,"correction":"RECOMMENDED",
                      "customGainDb":0.0,"customLimitThresholdDb":0.0,"analysedAt":1700000000000}]
                """.trimIndent()
                db.replaceLoudnessTracks(payload)
                val back = db.listLoudnessTracksJson()
                assertTrue(back.contains("\"chip0_99\":77"), "got $back")
                assertTrue(!back.contains("\"chip099\""), "serde camelCase leak: $back")
            }
        } finally {
            dir.deleteRecursively()
        }
    }
}
