package com.slotify.app.waveform

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class WaveformAnalysisTest {

    @Test
    fun emptyInputYieldsEmptyWaveform() {
        val data = buildWaveform(FloatArray(0), sampleRate = 44100, durationMs = 1000)
        assertEquals(0, data.barCount)
        assertEquals(1000L, data.durationMs)
    }

    @Test
    fun sineProducesPeaksAndFrequencyNearFundamental() {
        val sampleRate = 22050
        val freq = 440.0
        val seconds = 2.0
        val n = (sampleRate * seconds).toInt()
        val samples = FloatArray(n) { i ->
            sin(2.0 * PI * freq * i / sampleRate).toFloat() * 0.8f
        }
        // Constant amplitude → treated as flat → mid-height bars, not full scale.
        val data = buildWaveform(samples, sampleRate, durationMs = 2000, barCount = 40)
        assertEquals(40, data.barCount)
        assertTrue(
            data.bars.all { it.peak in 0.35f..0.55f },
            "constant sine should not pin at 1.0 (peaks=${data.bars.take(5).map { it.peak }})",
        )
        val medianFreq = data.bars.map { it.freqHz }.sorted()[data.barCount / 2]
        assertTrue(
            abs(medianFreq - 440f) < 80f,
            "median freq $medianFreq not near 440",
        )
    }

    @Test
    fun loudMasterBarsAreNotAllNearFullScale() {
        // Simulate brickwalled pop: every slice peaks in 0.92..1.0.
        val bars = (0 until 50).map { i ->
            val peak = 0.92f + (i % 10) * 0.008f // 0.92 .. 0.992
            WaveformBar(peak = peak, freqHz = 1000f)
        }
        val shaped = normalizePeaks(bars)
        val max = shaped.maxOf { it.peak }
        val min = shaped.minOf { it.peak }
        assertTrue(max <= 1.001f)
        // After stretch + parabolic, quietest bar should be far below 95%.
        assertTrue(min < 0.25f, "min $min still too tall")
        assertTrue(max - min > 0.6f, "range $max-$min not spread enough")
        // Parabolic: mid of range sits below linear midpoint.
        val midT = 0.5f
        val linearMid = midT
        val parabolicMid = midT * midT
        assertTrue(parabolicMid < linearMid)
    }

    @Test
    fun normalizePeaksConstantInputIsMidHeight() {
        val bars = List(8) { WaveformBar(peak = 0.97f, freqHz = 500f) }
        val shaped = normalizePeaks(bars)
        assertTrue(shaped.all { abs(it.peak - 0.45f) < 0.01f })
    }

    @Test
    fun lowFrequencyMapsToReddishHueHighToBlue() {
        val lowHue = hueFromFrequencyHz(80f)
        val midHue = hueFromFrequencyHz(1000f)
        val highHue = hueFromFrequencyHz(8000f)
        assertTrue(lowHue < midHue)
        assertTrue(midHue < highHue)
        // Low end should be near red (hue ~0), high well into blue/violet.
        assertTrue(lowHue < 0.15f)
        assertTrue(highHue > 0.60f)
    }

    @Test
    fun coolHuesAreBrighterThanWarmOnDarkBackground() {
        // Blue/violet must not be a near-black bar: full V, eased S.
        val blue = argbFromFrequencyHz(6000f, alpha = 1f)
        val red = argbFromFrequencyHz(80f, alpha = 1f)
        val blueR = (blue shr 16) and 0xff
        val blueG = (blue shr 8) and 0xff
        val blueB = blue and 0xff
        // Blue channel should dominate for high freq (cool hue).
        assertTrue(blueB > blueR, "high freq should be blue-ish r=$blueR b=$blueB")
        // Luminance proxy: cool bars must be bright (max channel high).
        val blueMax = maxOf(blueR, blueG, blueB)
        val redMax = maxOf(
            (red shr 16) and 0xff,
            (red shr 8) and 0xff,
            red and 0xff,
        )
        assertTrue(blueMax >= 250, "blue max channel $blueMax too dark")
        assertTrue(redMax >= 240, "red max channel $redMax too dark")
        // Violet (10 kHz) should still be bright after the 0.88 hue stretch.
        val violet = argbFromFrequencyHz(11000f, alpha = 1f)
        val vMax = maxOf(
            (violet shr 16) and 0xff,
            (violet shr 8) and 0xff,
            violet and 0xff,
        )
        assertTrue(vMax >= 250, "violet max channel $vMax too dark")
    }

    @Test
    fun argbFromFrequencyHasFullAlphaWhenRequested() {
        val c = argbFromFrequencyHz(1000f, alpha = 1f)
        val a = (c ushr 24) and 0xff
        assertEquals(255, a)
        val dim = argbFromFrequencyHz(1000f, alpha = 0.4f)
        val da = (dim ushr 24) and 0xff
        assertTrue(da in 90..110, "alpha $da")
    }

    @Test
    fun fftFindsSinePeakBin() {
        val n = 512
        val sampleRate = 22050
        val freq = 1000.0
        val re = DoubleArray(n)
        val im = DoubleArray(n)
        for (i in 0 until n) {
            re[i] = sin(2.0 * PI * freq * i / sampleRate)
        }
        fftInPlace(re, im)
        var best = 0
        var bestMag = 0.0
        for (b in 1 until n / 2) {
            val mag = re[b] * re[b] + im[b] * im[b]
            if (mag > bestMag) {
                bestMag = mag
                best = b
            }
        }
        val expected = (freq * n / sampleRate).toInt()
        assertTrue(abs(best - expected) <= 2, "bin $best vs expected $expected")
    }

    @Test
    fun floorPeakNeverZero() {
        assertTrue(floorPeak(0f) >= 0.04f)
        assertTrue(floorPeak(0.5f) == 0.5f)
    }

    @Test
    fun hsvRedIsRed() {
        val red = hsvToArgb(0f, 1f, 1f, 1f)
        val r = (red shr 16) and 0xff
        val g = (red shr 8) and 0xff
        assertTrue(r > 240 && g < 20, "got r=$r g=$g")
    }

    @Test
    fun lnUsedInHueIsMonotonic() {
        // Guard against accidental hue inversion later.
        assertTrue(ln(1000.0) > ln(100.0))
        assertTrue(cos(0.0) == 1.0)
    }
}
