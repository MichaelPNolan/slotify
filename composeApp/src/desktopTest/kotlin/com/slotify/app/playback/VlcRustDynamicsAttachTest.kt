package com.slotify.app.playback

import com.slotify.app.loudness.DynamicBalancingLinux
import com.sun.jna.Native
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
 * RUST attach probe: same VLC_PLUGIN_PATH + var_Set path as the app.
 * SLOTIFY_AUDIO_TESTS=1. Evidence: VLC log lines + /tmp/slotify_dyn.log.
 */
class VlcRustDynamicsAttachTest {

    private fun audioTestsEnabled(): Boolean =
        System.getenv("SLOTIFY_AUDIO_TESTS") == "1"

    private interface LibC : com.sun.jna.Library {
        fun setenv(name: String, value: String, overwrite: Int): Int
    }

    /** Same path logic as VlcAudioPlayer.ensureVlcPluginEnv. */
    private fun ensureVlcPluginEnv(): String {
        val home = System.getProperty("user.home") ?: ""
        val userPlugins = File(home, ".local/lib/vlc/plugins").absolutePath
        val audioFilterDir = File(userPlugins, "audio_filter").absolutePath
        val wanted = listOf(userPlugins, audioFilterDir).filter { File(it).isDirectory }
        val path = wanted.joinToString(":")
        val libc = Native.load("c", LibC::class.java)
        libc.setenv("VLC_PLUGIN_PATH", path, 1)
        return path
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

    private fun readDynLog(): String {
        val f = File("/tmp/slotify_dyn.log")
        return if (f.isFile) f.readText() else "(no /tmp/slotify_dyn.log)"
    }

    @Test
    fun rustVarSetLoadsSlotifyFilter() = runBlocking {
        if (!audioTestsEnabled()) return@runBlocking
        if (!NativeDiscovery().discover()) return@runBlocking

        val pluginSo = File(
            System.getProperty("user.home"),
            ".local/lib/vlc/plugins/audio_filter/libslotify_dynamics_plugin.so",
        )
        assertTrue(pluginSo.isFile, "plugin missing: $pluginSo — run make install")

        val path = ensureVlcPluginEnv()
        println("VLC_PLUGIN_PATH=$path")

        File("/tmp/slotify_dyn.log").delete()
        val dir = Files.createTempDirectory("slotify-rust").toFile()
        try {
            val file = makeTone(dir)
            val logFile = File(dir, "vlc.log")

            DynamicBalancingLinux.useRustEngine = true
            assertTrue(DynamicBalancingLinux.isRustAvailable, "rust cdylib not loadable")

            val factory = MediaPlayerFactory(
                "--no-video", "--verbose=4", "--file-logging",
                "--logfile=${logFile.absolutePath}",
            )
            val player: MediaPlayer = factory.mediaPlayers().newMediaPlayer()
            val afterFactory = readDynLog()
            println("=== dyn log after factory ===\n$afterFactory")

            try {
                val ok = DynamicBalancingLinux.apply(
                    player.mediaPlayerInstance().pointer,
                    boostDb = 6f,
                    enableLimiter = true,
                    limiterThresholdDb = -1f,
                )
                println("DynamicBalancingLinux.apply(rust)=$ok")
                player.media().play(file.absolutePath)
                runBlocking { delay(1200) }
                player.controls().stop()
                runBlocking { delay(300) }
            } finally {
                runCatching { player.release() }
                runCatching { factory.release() }
                DynamicBalancingLinux.useRustEngine = false
            }

            val dyn = readDynLog()
            val vlcLog = if (logFile.isFile) logFile.readText() else ""
            println("=== dyn log after play ===\n$dyn")
            println("--- vlc log filter lines ---")
            vlcLog.lineSequence()
                .filter {
                    val l = it.lowercase()
                    "slotify" in l || "cannot add" in l || "audio filter module" in l ||
                        "no audio filter" in l
                }
                .take(60)
                .forEach { println("VLC: $it") }

            assertTrue(
                dyn.contains("FILTER_OPEN") || vlcLog.contains("slotify_dynamics", true),
                "RUST attach: filter never opened.\ndyn=$dyn",
            )
            assertTrue(
                !vlcLog.contains("cannot add user audio filter", true),
                "RUST attach: module_need failed.\ndyn=$dyn",
            )
        } finally {
            dir.deleteRecursively()
        }
    }
}
