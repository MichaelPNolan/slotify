package com.slotify.app.playback

import com.slotify.app.loudness.DynamicBalancingLinux
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import uk.co.caprica.vlcj.factory.discovery.NativeDiscovery
import java.io.File
import java.nio.file.Files
import kotlin.test.Test

/** Mono vs stereo negotiation evidence (SLOTIFY_AUDIO_TESTS=1). */
class VlcAudioPlayerMonoNegotiationTest {
    private fun enabled() = System.getenv("SLOTIFY_AUDIO_TESTS") == "1"

    private fun playGenerated(label: String, lavfi: String, expectCh: String) = runBlocking {
        if (!enabled()) return@runBlocking
        if (!NativeDiscovery().discover()) return@runBlocking
        File("/tmp/slotify_dyn.log").delete()
        DynamicBalancingLinux.useRustEngine = true
        try {
            val player = createAudioPlayer()
            player.setLoudnessCorrection(6f, true, -1f)
            val dir = Files.createTempDirectory("neg-$label").toFile()
            val f = File(dir, "a.wav")
            ProcessBuilder("ffmpeg", "-y", "-f", "lavfi", "-i", lavfi, f.absolutePath)
                .redirectErrorStream(true).start().let { p -> p.inputStream.readBytes(); p.waitFor() }
            player.load(f.absolutePath, startPaused = false)
            delay(1200)
            player.stop()
            player.release()
            val dyn = File("/tmp/slotify_dyn.log").let { if (it.isFile) it.readText() else "(none)" }
            println("=== $label expect $expectCh ===\n$dyn")
            check(dyn.contains(expectCh)) { "$label missing $expectCh:\n$dyn" }
        } finally {
            DynamicBalancingLinux.useRustEngine = false
        }
    }

    @Test
    fun monoSine() = playGenerated(
        "mono",
        "aevalsrc=sin(440*2*PI*t):s=44100:d=2",
        "ch=1",
    )

    @Test
    fun stereoAeval() = playGenerated(
        "stereo",
        "aevalsrc=sin(440*2*PI*t)|sin(440*2*PI*t):s=44100:d=2",
        "ch=2",
    )
}
