package com.slotify.app.state

import com.slotify.app.loudness.showLoudnessAnalyseButton

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class VolumeSlotTest {

    @Test
    fun buttonWhenPausedWithActivePlaylist() {
        assertTrue(
            showLoudnessAnalyseButton(
                isPlaying = false,
                hasAnalysableSource = true,
                loudnessSupported = true,
            ),
        )
    }

    @Test
    fun statusWhilePlaying() {
        assertFalse(
            showLoudnessAnalyseButton(
                isPlaying = true,
                hasAnalysableSource = true,
                loudnessSupported = true,
            ),
        )
    }

    @Test
    fun noButtonWithoutSourceOrSupport() {
        assertFalse(
            showLoudnessAnalyseButton(
                isPlaying = false,
                hasAnalysableSource = false,
                loudnessSupported = true,
            ),
        )
        assertFalse(
            showLoudnessAnalyseButton(
                isPlaying = false,
                hasAnalysableSource = true,
                loudnessSupported = false,
            ),
        )
    }

    @Test
    fun buttonWhenPausedWithNonPlaylistSession() {
        // Album / artist / library source — no playlist id required.
        assertTrue(
            showLoudnessAnalyseButton(
                isPlaying = false,
                hasAnalysableSource = true,
                loudnessSupported = true,
            ),
        )
    }
}
