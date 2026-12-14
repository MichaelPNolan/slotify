package com.slotify.app.state

import com.slotify.app.loudness.LoudnessBar
import com.slotify.app.loudness.gainReductionDb

import kotlin.test.Test
import kotlin.test.assertEquals

class LoudnessBarTest {

    @Test
    fun neutralWhenNoCorrection() {
        assertEquals("Neutral", LoudnessBar().label)
        assertEquals("Neutral", LoudnessBar(boostDb = 0f, limiting = false).label)
    }

    @Test
    fun boostShowsDecimals() {
        assertEquals("Boost +3.5 dB", LoudnessBar(boostDb = 3.5f).label)
        assertEquals("Boost +12.0 dB", LoudnessBar(boostDb = 12f).label)
    }

    @Test
    fun limitingShowsThreshold() {
        assertEquals("Limiting 0.0 dB", LoudnessBar(limiting = true).label)
        assertEquals("Limiting −1.0 dB", LoudnessBar(limiting = true, thresholdDb = -1f).label)
    }

    @Test
    fun bothWhenBoostAndLimiter() {
        assertEquals(
            "Boost +2.0 · Limiting −1.0 dB",
            LoudnessBar(boostDb = 2f, limiting = true, thresholdDb = -1f).label,
        )
    }

    @Test
    fun balanceOffIsExplicit() {
        assertEquals("Balance off", LoudnessBar(balanceOff = true).label)
        assertEquals(
            "Balance off",
            LoudnessBar(boostDb = 3f, limiting = true, balanceOff = true).label,
        )
    }

    @Test
    fun customCutShowsCutNotNeutral() {
        assertEquals("Cut −3.5 dB", LoudnessBar(boostDb = -3.5f).label)
        assertEquals(
            "Cut −6.0 · Limiting −3.0 dB",
            LoudnessBar(boostDb = -6f, limiting = true, thresholdDb = -3f).label,
        )
    }

    @Test
    fun gainReductionZeroAtOrBelowThreshold() {
        assertEquals(0f, gainReductionDb(peakDb = -6f, thresholdDb = 0f, ratio = 1.5f))
        assertEquals(0f, gainReductionDb(peakDb = 0f, thresholdDb = 0f, ratio = 1.5f))
    }

    @Test
    fun gainReductionIsOverageAtRatio() {
        // 3 dB over at 1.5:1 → output 2 dB over → 1 dB attenuation.
        assertEquals(1f, gainReductionDb(peakDb = 0f, thresholdDb = -3f, ratio = 1.5f), 1e-4f)
        // 6 dB over at 2:1 → 3 dB attenuation.
        assertEquals(3f, gainReductionDb(peakDb = 0f, thresholdDb = -6f, ratio = 2f), 1e-4f)
    }

    @Test
    fun chipAndSessionPrefixLabel() {
        assertEquals("Neutral", LoudnessBar(chip0_99 = 50).label)
        assertEquals(
            "Radio · Neutral",
            LoudnessBar(sessionLabel = "Radio").label,
        )
        assertEquals(
            "MetaPlay · Neutral",
            LoudnessBar(sessionLabel = "MetaPlay").label,
        )
        assertEquals(
            "Radio · Boost +1.0 dB",
            LoudnessBar(boostDb = 1f, chip0_99 = 10, sessionLabel = "Radio").label,
        )
        assertEquals(
            "MetaPlay · Boost +1.0 dB",
            LoudnessBar(boostDb = 1f, chip0_99 = 10, sessionLabel = "MetaPlay").label,
        )
    }
}
