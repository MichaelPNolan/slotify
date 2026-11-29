package com.slotify.app.loudness

import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class LoudnessAnalyserDesktopTest {

    /**
     * Real-file EBU R128 analysis through system ffmpeg — opt-in via
     * SLOTIFY_LOUDNESS_FILE=/path/to/song.flac (skipped when unset, matching
     * the SLOTIFY_AUDIO_TESTS convention).
     */
    @Test
    fun analysesRealFileWhenEnvProvided() {
        val path = System.getenv("SLOTIFY_LOUDNESS_FILE") ?: return
        val result = analyseFileLoudness(path)
        println("SLOTIFY_LOUDNESS_FILE=$path")
        println("analysis result: $result")
        assertNotNull(result, "analysis returned null — is ffmpeg on PATH?")
        assertTrue(
            result.integratedLufs in -70.0..5.0,
            "integrated LUFS out of range: ${result.integratedLufs}",
        )
        assertTrue(result.loudnessRange >= 0.0, "negative LRA: ${result.loudnessRange}")
        assertTrue(result.truePeakDbtp <= 3.0, "implausible true peak: ${result.truePeakDbtp}")
    }
}
