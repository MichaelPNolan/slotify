package com.slotify.app.playback

import com.slotify.app.loudness.DynamicBalancingLinux
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import uk.co.caprica.vlcj.factory.discovery.NativeDiscovery
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertTrue

/** App path: createAudioPlayer() + RUST engine — same as AppCoordinator. */
class VlcAudioPlayerRustPathTest {
    private fun enabled() = System.getenv("SLOTIFY_AUDIO_TESTS") == "1"

    @Test
    fun createAudioPlayerRustAttach() = runBlocking {
        if (!enabled()) return@runBlocking
        if (!NativeDiscovery().discover()) return@runBlocking

        File("/tmp/slotify_dyn.log").delete()
        DynamicBalancingLinux.useRustEngine = true
        try {
            val player = createAudioPlayer()
            // Same order as AppCoordinator.applyLoudnessToPlayer → play:
            // setLoudnessCorrection (var_Set on media-player object) then load.
            player.setLoudnessCorrection(boostDb = 6f, enableLimiter = true, limiterThresholdDb = -1f)
            println("rust=${DynamicBalancingLinux.isRustAvailable}")

            val dir = Files.createTempDirectory("app-path").toFile()
            val tone = File(dir, "t.wav")
            ProcessBuilder(
                "ffmpeg", "-y", "-f", "lavfi",
                "-i", "aevalsrc=sin(440*2*PI*t)|sin(440*2*PI*t):s=44100:d=2",
                tone.absolutePath,
            ).redirectErrorStream(true).start().let { p -> p.inputStream.readBytes(); p.waitFor() }

            // load via player interface — triggers pushDynamicsConfig internally
            player.load(tone.absolutePath, startPaused = false)
            delay(1500)
            player.stop()
            player.release()

            val dyn = File("/tmp/slotify_dyn.log").let { if (it.isFile) it.readText() else "(none)" }
            println("=== dyn ===\n$dyn")
            assertTrue(dyn.contains("FILTER_OPEN"), "no FILTER_OPEN via createAudioPlayer\ndyn=$dyn")
            assertTrue(dyn.contains("2ch"), "expected stereo 2ch\ndyn=$dyn")
            assertTrue(dyn.contains("PROCESS"), "no PROCESS\ndyn=$dyn")
        } finally {
            DynamicBalancingLinux.useRustEngine = false
        }
    }
}
