package com.slotify.app.waveform

import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer

/**
 * JNA bridge to `libslotify_waveform.so` (port of [buildWaveform]).
 * Analysis only — hue/ARGB stay in Kotlin ([argbFromFrequencyHz]).
 */
object WaveformRust {

    interface WaveformLib : Library {
        fun sw_build_waveform(
            samples: FloatArray?,
            len: Long,
            sampleRate: Int,
            durationMs: Long,
            barCount: Int,
            peaks: FloatArray?,
            freqs: FloatArray?,
        ): Int

        fun sw_version(): Int
    }

    @Volatile
    private var lib: WaveformLib? = null

    @Volatile
    var isAvailable: Boolean = false
        private set

    fun ensureLoaded(): Boolean {
        if (lib != null) return true
        synchronized(this) {
            if (lib != null) return true
            val loaded = runCatching {
                val candidates = listOf(
                    System.getProperty("slotify.waveform.rust"),
                    "/data/app/lib/arm64/libslotify_waveform.so",
                    "slotify_waveform",
                ).filterNotNull()
                var last: WaveformLib? = null
                var err: Throwable? = null
                for (c in candidates) {
                    try {
                        if (c.contains("/") && !java.io.File(c).isFile) continue
                        last = Native.load(c, WaveformLib::class.java)
                        break
                    } catch (t: Throwable) {
                        err = t
                    }
                }
                last ?: throw (err ?: error("slotify_waveform not found"))
            }.onSuccess {
                lib = it
                isAvailable = true
            }.onFailure {
                isAvailable = false
            }.getOrNull()
            return loaded != null
        }
    }

    /**
     * Build bars via Rust. Returns null when the native lib is missing or
     * the ABI returns an error — caller falls back to [buildWaveform].
     */
    fun build(
        samples: FloatArray,
        sampleRate: Int,
        durationMs: Long,
        barCount: Int,
    ): WaveformData? {
        if (!ensureLoaded()) return null
        val rust = lib ?: return null
        if (barCount <= 0 || samples.isEmpty()) {
            return WaveformData(emptyList(), durationMs.coerceAtLeast(0L))
        }
        val peaks = FloatArray(barCount)
        val freqs = FloatArray(barCount)
        val n = rust.sw_build_waveform(
            samples,
            samples.size.toLong(),
            sampleRate,
            durationMs,
            barCount,
            peaks,
            freqs,
        )
        if (n <= 0) return null
        val bars = (0 until n).map { i -> WaveformBar(peak = peaks[i], freqHz = freqs[i]) }
        return WaveformData(bars, durationMs.coerceAtLeast(0L))
    }
}
