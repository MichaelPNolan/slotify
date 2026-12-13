// T9 baselines B1/B2/B5 — record numbers BEFORE SQLite cutover (spec §9.1).
//
// Run from repo root:
//   source env.sh
//   ./gradlew :composeApp:benchBaselines
// Optional:
//   ./gradlew :composeApp:benchBaselines --args="--out reports/bench-2026-12-13.md"
//
// B2 = timed JSON bootstrap loads (same files bootstrapStores reads).
// B5 = MetadataStore.get p50/p95 over 1k samples (real shards).
// B1 (cold start splash→shell) is captured separately by launching the app
// and timestamping SPLASH lines — see reports/bench-*.md notes.

package com.slotify.app.tools

import com.slotify.app.data.AppFiles
import com.slotify.app.data.AppJson
import com.slotify.app.data.AppSettings
import com.slotify.app.data.AppRepository
import com.slotify.app.metadata.METADATA_DIR
import com.slotify.app.metadata.MetadataStore
import com.slotify.app.model.LocalTrack
import java.io.File
import kotlin.system.measureNanoTime

fun main(args: Array<String>) {
    val outPath = args.firstOrNull { it.startsWith("--out=") }
        ?.removePrefix("--out=")
        ?: "reports/bench-${java.time.LocalDate.now()}.md"
    val dataDir = File(AppFiles.dataDirPath())
    require(dataDir.isDirectory) { "data dir not found: $dataDir" }

    val repository = AppRepository()
    val json = AppJson

    // ── B2: bootstrap load (JSON parse today) ──
    // Mirrors bootstrapStores: quarantine + library + playlists + pins +
    // playback + metaplays (loudness is a separate store; include parse cost).
    val b2Runs = 5
    val b2TimesMs = LongArray(b2Runs)
    var libraryCount = 0
    var playlistCount = 0
    repeat(b2Runs) { i ->
        val ns = measureNanoTime {
            repository.loadQuarantine()
            val lib = repository.loadLibrary()
            repository.loadPlaylists()
            repository.loadManualLinks()
            repository.loadPlayback()
            repository.loadMetaplaylists()
            // loudness.json is large on the reference host — parse once per run
            val loudnessFile = File(dataDir, "loudness.json")
            if (loudnessFile.isFile) {
                runCatching { json.decodeFromString<com.slotify.app.loudness.LoudnessDocument>(
                    loudnessFile.readText(),
                ) }
            }
            libraryCount = lib.size
            playlistCount = repository.loadPlaylists().size
        }
        b2TimesMs[i] = ns / 1_000_000
    }
    val b2Sorted = b2TimesMs.sorted()
    val b2Median = b2Sorted[b2Sorted.size / 2]
    val b2Min = b2Sorted.first()
    val b2Max = b2Sorted.last()

    // ── B5: metadata get (single trackKey) p50/p95, 1k samples ──
    // Post-cutover: measure SQL path via process-wide SlotifyDb.
    val store = MetadataStore(now = { System.currentTimeMillis() })
    val sampleKeys = store.allEntries().map { it.trackKey }.take(1_000)
    // Warm first get, then measure 1k point lookups.
    if (sampleKeys.isNotEmpty()) store.get(sampleKeys.first())
    val getNanos = LongArray(sampleKeys.size)
    sampleKeys.forEachIndexed { i, key ->
        getNanos[i] = measureNanoTime { store.get(key) }
    }
    val sortedGets = getNanos.sorted()
    val b5p50 = sortedGets[sortedGets.size / 2] / 1_000.0 // µs
    val b5p95 = sortedGets[(sortedGets.size * 95) / 100] / 1_000.0
    val b5mean = sortedGets.average() / 1_000.0

    val report = buildString {
        appendLine("# Slotify bench baselines — ${java.time.LocalDate.now()}")
        appendLine()
        appendLine("Pre-cutover reference numbers (HANDOFF T9 / spec §9.1).")
        appendLine("JSON path is still live; record again after Stage 3 for comparison.")
        appendLine()
        appendLine("| ID | Metric | Result | Method |")
        appendLine("|----|--------|--------|--------|")
        appendLine(
            "| B1 | Cold start → interactive | see note below | " +
                "app launch, timestamped SPLASH show/hide lines |",
        )
        appendLine(
            "| B2 | Bootstrap load (JSON parse) | **median ${b2Median} ms** " +
                "(min ${b2Min} / max ${b2Max}, n=$b2Runs) | " +
                "timed AppRepository quarantine+library+playlists+pins+playback+metaplays+loudness |",
        )
        appendLine(
            "| B5 | Metadata get p50/p95 | **p50 ${"%.1f".format(b5p50)} µs · " +
                "p95 ${"%.1f".format(b5p95)} µs** (mean ${"%.1f".format(b5mean)} µs, " +
                "n=${sampleKeys.size}) | MetadataStore.get on real shards, warm cache |",
        )
        appendLine()
        appendLine("## Context")
        appendLine()
        appendLine("- data dir: `${dataDir.absolutePath}`")
        appendLine("- library.json rows: $libraryCount")
        appendLine("- playlists: $playlistCount")
        appendLine("- metadata keys sampled: ${sampleKeys.size} / shards in `$METADATA_DIR/`")
        appendLine("- host: linux-x64 desktop; rustc/cargo for engine, JSON still operational")
        appendLine()
        appendLine("## B1 note")
        appendLine()
        appendLine("Splash holds until `storesReady` **and** a ≥2 s floor (App.kt gate —")
        appendLine("do not change without permission). Wall-clock splash→shell is therefore")
        appendLine("≥2 s by design; the number that moves with the SQLite cutover is **B2**")
        appendLine("(bootstrap) plus storeReady timing. Capture B1 with:")
        appendLine()
        appendLine("```bash")
        appendLine("source env.sh && ./gradlew :composeApp:run 2>&1 \\")
        appendLine("  | while IFS= read -r l; do echo \"\\$(date +%s.%N) \$l\"; done")
        appendLine("```")
        appendLine()
        appendLine("Look for `SPLASH show` / `SPLASH hide` lines; delta = B1 wall clock.")
    }

    val out = File(outPath)
    out.parentFile?.mkdirs()
    out.writeText(report)
    println(report)
    println("wrote ${out.absolutePath}")
}
