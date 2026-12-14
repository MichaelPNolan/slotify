package com.slotify.app.state

import com.slotify.app.loudness.DYNAMICS_ENGINE_PLATFORM
import com.slotify.app.loudness.DYNAMICS_ENGINE_RUST
import com.slotify.app.loudness.RUST_DYNAMICS_FILTER
import com.slotify.app.loudness.vlcDynamicsMediaOptions
import com.slotify.app.loudness.vlcDynamicsStatus
import com.slotify.app.loudness.vlcRustDynamicsFilterChain
import com.slotify.app.loudness.vlcRustDynamicsMediaOptions
import com.slotify.app.loudness.vlcRustDynamicsStatus
import com.slotify.app.loudness.usesRustDynamics
import com.slotify.app.loudness.LIMITER_RATIO
import com.slotify.app.loudness.LIMITER_ATTACK_MS
import com.slotify.app.loudness.LIMITER_RELEASE_MS

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DynamicsMappingTest {

    @Test
    fun neutralYieldsNoOptions() {
        assertEquals(
            emptyList(),
            vlcDynamicsMediaOptions(boostDb = 0f, enableLimiter = false, limiterThresholdDb = 0f),
        )
        assertEquals(
            emptyList(),
            vlcRustDynamicsMediaOptions(boostDb = 0f, enableLimiter = false, limiterThresholdDb = 0f),
        )
    }

    @Test
    fun boostOnlyUsesGainFilter() {
        val opts = vlcDynamicsMediaOptions(6f, enableLimiter = false, limiterThresholdDb = 0f)
        assertEquals(listOf(":audio-filter=gain"), listOf(opts.first()))
        assertTrue(opts.any { it.startsWith(":gain-value=") })
        assertTrue(opts.none { it.contains("compressor") })
        // +6 dB ≈ ×1.995
        val mult = opts.first { it.startsWith(":gain-value=") }.substringAfter('=').toFloat()
        assertEquals(1.995f, mult, 0.01f)
    }

    @Test
    fun limiterOnlyUsesCompressorWithSharedConstants() {
        val opts = vlcDynamicsMediaOptions(0f, enableLimiter = true, limiterThresholdDb = -1f)
        assertEquals(":audio-filter=compressor", opts.first())
        assertTrue(opts.contains(":compressor-threshold=-1.0"))
        assertTrue(opts.contains(":compressor-ratio=$LIMITER_RATIO"))
        assertTrue(opts.contains(":compressor-attack=$LIMITER_ATTACK_MS"))
        assertTrue(opts.contains(":compressor-release=$LIMITER_RELEASE_MS"))
        assertTrue(opts.contains(":compressor-makeup-gain=0"))
        assertTrue(opts.contains(":compressor-rms-peak=1"))
        assertTrue(opts.none { it.startsWith(":gain-value=") })
    }

    @Test
    fun boostAndLimiterChainGainBeforeCompressor() {
        val opts = vlcDynamicsMediaOptions(6f, enableLimiter = true, limiterThresholdDb = -1f)
        assertEquals(":audio-filter=gain:compressor", opts.first())
        val gainIdx = opts.indexOfFirst { it.startsWith(":gain-value=") }
        val compIdx = opts.indexOfFirst { it.startsWith(":compressor-threshold=") }
        assertTrue(gainIdx in 1 until compIdx, "gain before compressor")
    }

    @Test
    fun thresholdClampedToAndroidRange() {
        val opts = vlcDynamicsMediaOptions(0f, enableLimiter = true, limiterThresholdDb = -99f)
        assertTrue(opts.contains(":compressor-threshold=-24.0"))
        val opts2 = vlcDynamicsMediaOptions(0f, enableLimiter = true, limiterThresholdDb = 5f)
        assertTrue(opts2.contains(":compressor-threshold=0.0"))
    }

    @Test
    fun statusNeutralAndActive() {
        assertEquals(
            "Desktop: correction neutral",
            vlcDynamicsStatus(0f, false, 0f),
        )
        val s = vlcDynamicsStatus(6f, true, -1f)
        assertTrue(s.contains("makeup=6.0dB"))
        assertTrue(s.contains("thr=-1.0dB"))
        assertTrue(s.contains("ratio=$LIMITER_RATIO"))
    }

    @Test
    fun rustEngineFlagAndFilterChain() {
        assertFalse(usesRustDynamics(DYNAMICS_ENGINE_PLATFORM))
        assertTrue(usesRustDynamics(DYNAMICS_ENGINE_RUST))
        assertTrue(usesRustDynamics("rust"))
        assertEquals("", vlcRustDynamicsFilterChain(0f, false))
        assertEquals(RUST_DYNAMICS_FILTER, vlcRustDynamicsFilterChain(6f, false))
        assertEquals(RUST_DYNAMICS_FILTER, vlcRustDynamicsFilterChain(0f, true))
        val opts = vlcRustDynamicsMediaOptions(6f, true, -1f)
        assertEquals(listOf(":audio-filter=$RUST_DYNAMICS_FILTER"), opts)
    }

    @Test
    fun rustStatusReportsMissingPlugin() {
        val s = vlcRustDynamicsStatus(6f, true, -1f, pluginAvailable = false)
        assertTrue(s.contains("plugin not found"))
        val ok = vlcRustDynamicsStatus(6f, true, -1f, pluginAvailable = true)
        assertTrue(ok.contains("Rust dynamics"))
        assertTrue(ok.contains("makeup=6.0dB"))
    }
}
