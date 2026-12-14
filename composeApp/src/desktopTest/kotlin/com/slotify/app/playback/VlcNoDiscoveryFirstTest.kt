package com.slotify.app.playback

import com.slotify.app.loudness.DynamicBalancingLinux
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import kotlin.test.Test

/**
 * App-accurate order: NO NativeDiscovery() before createAudioPlayer().
 * SLOTIFY_AUDIO_TESTS=1
 */
class VlcNoDiscoveryFirstTest {
    private fun enabled() = System.getenv("SLOTIFY_AUDIO_TESTS") == "1"

    @Test
    fun appWithoutPriorNativeDiscovery() = runBlocking {
        if (!enabled()) return@runBlocking
        File("/tmp/slotify_app_trace.log").appendText("\n==== NO NativeDiscovery before createAudioPlayer ====\n")
        File("/tmp/slotify_dyn.log").delete()

        DynamicBalancingLinux.useRustEngine = true
        try {
            val player = createAudioPlayer()
            player.setLoudnessCorrection(6f, true, -1f)
            val dir = Files.createTempDirectory("no-disc").toFile()
            val f = File(dir, "t.wav")
            ProcessBuilder(
                "ffmpeg", "-y", "-f", "lavfi",
                "-i", "aevalsrc=sin(440*2*PI*t)|sin(440*2*PI*t):s=44100:d=2",
                f.absolutePath,
            ).redirectErrorStream(true).start().let { p -> p.inputStream.readBytes(); p.waitFor() }
            player.load(f.absolutePath, startPaused = false)
            delay(1500)
            player.stop()
            player.release()
        } finally {
            DynamicBalancingLinux.useRustEngine = false
        }
        val dyn = File("/tmp/slotify_dyn.log").let { if (it.isFile) it.readText() else "" }
        val trace = File("/tmp/slotify_app_trace.log").readText()
        val bankLine = trace.lineSequence().lastOrNull { it.contains("stage3b_bank") }
        println("NO_DISC_RESULT bank=$bankLine")
        println("NO_DISC_RESULT open=${dyn.contains("FILTER_OPEN")}")
    }
}
