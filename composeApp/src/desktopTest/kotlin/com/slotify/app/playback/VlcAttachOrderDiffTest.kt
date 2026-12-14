package com.slotify.app.playback

import com.slotify.app.loudness.DynamicBalancingLinux
import com.slotify.app.loudness.notifyDynamicsEngine
import com.sun.jna.Native
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import uk.co.caprica.vlcj.factory.MediaPlayerFactory
import uk.co.caprica.vlcj.factory.discovery.NativeDiscovery
import java.io.File
import java.nio.file.Files
import kotlin.test.Test

/**
 * Isolate first divergence: env / factory args / media options / app order.
 * SLOTIFY_AUDIO_TESTS=1
 */
class VlcAttachOrderDiffTest {
    private fun enabled() = System.getenv("SLOTIFY_AUDIO_TESTS") == "1"

    private interface LibC : com.sun.jna.Library {
        fun setenv(name: String, value: String, overwrite: Int): Int
    }

    private fun setPluginEnv(): String {
        val home = System.getProperty("user.home") ?: ""
        val root = File(home, ".local/lib/vlc/plugins").absolutePath
        val af = File(root, "audio_filter").absolutePath
        val path = "$root:$af"
        Native.load("c", LibC::class.java).setenv("VLC_PLUGIN_PATH", path, 1)
        return path
    }

    private fun tone(dir: File): File {
        val f = File(dir, "t.wav")
        ProcessBuilder(
            "ffmpeg", "-y", "-f", "lavfi",
            "-i", "aevalsrc=sin(440*2*PI*t)|sin(440*2*PI*t):s=44100:d=2",
            f.absolutePath,
        ).redirectErrorStream(true).start().let { p -> p.inputStream.readBytes(); p.waitFor() }
        return f
    }

    private fun dyn(): String {
        val f = File("/tmp/slotify_dyn.log")
        return if (f.isFile) f.readText() else ""
    }

    private fun result(label: String, d: String) {
        val open = d.contains("FILTER_OPEN")
        val proc = d.contains("PROCESS")
        println("RESULT $label open=$open process=$proc cannotAdd=${d.contains("FAIL")}")
        File("/tmp/slotify_app_trace.log").appendText("RESULT $label open=$open process=$proc\n")
    }

    @Test
    fun a_env_factory_apply_playNoOpts() = runBlocking {
        if (!enabled() || !NativeDiscovery().discover()) return@runBlocking
        File("/tmp/slotify_app_trace.log").appendText("\n==== A env+factory+apply+play(NO media opts) ====\n")
        File("/tmp/slotify_dyn.log").delete()
        val env = setPluginEnv()
        File("/tmp/slotify_app_trace.log").appendText("env=$env\n")
        DynamicBalancingLinux.useRustEngine = true
        val factory = MediaPlayerFactory("--no-video")
        val mp = factory.mediaPlayers().newMediaPlayer()
        try {
            DynamicBalancingLinux.apply(mp.mediaPlayerInstance().pointer, 6f, true, -1f)
            val f = tone(Files.createTempDirectory("a").toFile())
            mp.media().play(f.absolutePath)
            delay(1200)
            mp.controls().stop()
        } finally {
            runCatching { mp.release() }; runCatching { factory.release() }
            DynamicBalancingLinux.useRustEngine = false
        }
        result("A_no_opts", dyn())
    }

    @Test
    fun b_env_factory_apply_playWithOpts() = runBlocking {
        if (!enabled() || !NativeDiscovery().discover()) return@runBlocking
        File("/tmp/slotify_app_trace.log").appendText("\n==== B env+factory+apply+play(WITH media opts) ====\n")
        File("/tmp/slotify_dyn.log").delete()
        setPluginEnv()
        DynamicBalancingLinux.useRustEngine = true
        val factory = MediaPlayerFactory("--no-video")
        val mp = factory.mediaPlayers().newMediaPlayer()
        try {
            DynamicBalancingLinux.apply(mp.mediaPlayerInstance().pointer, 6f, true, -1f)
            val f = tone(Files.createTempDirectory("b").toFile())
            mp.media().play(f.absolutePath, ":audio-filter=slotify_dynamics")
            delay(1200)
            mp.controls().stop()
        } finally {
            runCatching { mp.release() }; runCatching { factory.release() }
            DynamicBalancingLinux.useRustEngine = false
        }
        result("B_with_opts", dyn())
    }

    @Test
    fun c_createAudioPlayer_load() = runBlocking {
        if (!enabled() || !NativeDiscovery().discover()) return@runBlocking
        File("/tmp/slotify_app_trace.log").appendText("\n==== C createAudioPlayer+load (real app shape) ====\n")
        File("/tmp/slotify_dyn.log").delete()
        DynamicBalancingLinux.useRustEngine = false
        val player = createAudioPlayer()
        notifyDynamicsEngine("RUST")
        player.setLoudnessCorrection(6f, true, -1f)
        val f = tone(Files.createTempDirectory("c").toFile())
        player.load(f.absolutePath, startPaused = false)
        delay(1500)
        player.stop(); player.release()
        DynamicBalancingLinux.useRustEngine = false
        result("C_load", dyn())
    }
}
