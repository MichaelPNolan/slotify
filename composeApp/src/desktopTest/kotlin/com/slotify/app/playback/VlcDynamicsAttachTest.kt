package com.slotify.app.playback

import com.slotify.app.loudness.DynamicBalancingLinux

import com.slotify.app.loudness.vlcDynamicsFilterChain
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import uk.co.caprica.vlcj.factory.MediaPlayerFactory
import uk.co.caprica.vlcj.factory.discovery.NativeDiscovery
import uk.co.caprica.vlcj.player.base.MediaPlayer
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Simple attach probes. SLOTIFY_AUDIO_TESTS=1. Uses VLC --file-logging.
 * Failures here are expected while we iterate — each one teaches something.
 */
class VlcDynamicsAttachTest {

    private fun audioTestsEnabled(): Boolean =
        System.getenv("SLOTIFY_AUDIO_TESTS") == "1"

    private fun toolAvailable(cmd: String): Boolean = try {
        ProcessBuilder(cmd, "-version").redirectErrorStream(true).start().let { p ->
            p.inputStream.readBytes(); p.waitFor() == 0
        }
    } catch (_: Exception) {
        false
    }

    private fun makeTone(dir: File): File {
        val file = File(dir, "tone.wav")
        val rc = ProcessBuilder(
            "ffmpeg", "-y", "-f", "lavfi", "-i", "sine=frequency=440:duration=2",
            file.absolutePath,
        ).redirectErrorStream(true).start().let { p -> p.inputStream.readBytes(); p.waitFor() }
        check(rc == 0) { "ffmpeg failed" }
        return file
    }

    private fun runPlayer(
        logFile: File,
        args: List<String>,
        play: (MediaPlayer) -> Unit,
    ): String {
        val factory = MediaPlayerFactory(
            "--no-video", "--verbose=4", "--file-logging",
            "--logfile=${logFile.absolutePath}", *args.toTypedArray(),
        )
        val player: MediaPlayer = factory.mediaPlayers().newMediaPlayer()
        try {
            play(player)
        } finally {
            runCatching { player.release() }
            runCatching { factory.release() }
        }
        runBlocking { delay(300) }
        return if (logFile.isFile) logFile.readText() else ""
    }

    private fun dump(log: String, tag: String) {
        println("--- $tag len=${log.length}")
        log.lineSequence()
            .filter {
                val l = it.lowercase()
                "gain" in l || "compressor" in l || "audio filter module" in l ||
                    "cannot add" in l || "user audio" in l
            }
            .take(40)
            .forEach { println("VLC: $it") }
    }

    @Test
    fun mediaPlayerVarSetLoadsFilters() = runBlocking {
        if (!audioTestsEnabled()) return@runBlocking
        if (!toolAvailable("ffmpeg")) return@runBlocking
        if (!NativeDiscovery().discover()) return@runBlocking

        val dir = Files.createTempDirectory("slotify-var").toFile()
        try {
            val file = makeTone(dir)
            val logFile = File(dir, "vlc.log")
            val log = runPlayer(logFile, emptyList()) { player ->
                // Equalizer-style: var_Set on the media-player object.
                val ok = DynamicBalancingLinux.apply(
                    player.mediaPlayerInstance().pointer,
                    boostDb = 6f,
                    enableLimiter = true,
                    limiterThresholdDb = -1f,
                )
                println("DynamicBalancingLinux.apply=$ok available=${DynamicBalancingLinux.isAvailable}")
                player.media().play(file.absolutePath)
                runBlocking { delay(900) }
                player.controls().stop()
                runBlocking { delay(200) }
            }
            dump(log, "var-set")
            val chain = vlcDynamicsFilterChain(6f, enableLimiter = true)
            println("expected chain=$chain")
            assertTrue(
                log.contains("gain", true) && log.contains("compressor", true),
                "var_Set path: filters not loaded. chain=$chain",
            )
        } finally {
            dir.deleteRecursively()
        }
    }
}
