package com.slotify.app.waveform

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.sin

/** One vertical bar of the seek-bar waveform. */
data class WaveformBar(
    /** Peak |sample| in 0..1 (bar height). */
    val peak: Float,
    /** Dominant frequency in Hz (drives rainbow hue). */
    val freqHz: Float,
)

data class WaveformData(
    val bars: List<WaveformBar>,
    val durationMs: Long,
) {
    val barCount: Int get() = bars.size
}

/** Seek-bar analysis engine: shared Kotlin FFT (default) or `slotify-waveform` Rust. */
const val WAVEFORM_ENGINE_KOTLIN = "KOTLIN"
const val WAVEFORM_ENGINE_RUST = "RUST"

fun usesRustWaveform(engine: String): Boolean =
    engine.equals(WAVEFORM_ENGINE_RUST, ignoreCase = true)

/** How many bars to render for a typical phone/desktop seek bar. */
const val WAVEFORM_BARS = 240

/** FFT size used per bar (power of two; middle window of the bar). */
const val WAVEFORM_FFT_SIZE = 512

/**
 * Build [barCount] bars from mono PCM in −1..1.
 *
 * Amplitude: peak/RMS blend per equal time slice, then [normalizePeaks]
 * (min–max + parabolic) so loud masters don’t all pin at full height.
 * Frequency: radix-2 FFT on a middle window of each slice → strongest bin.
 */
fun buildWaveform(
    samples: FloatArray,
    sampleRate: Int,
    durationMs: Long,
    barCount: Int = WAVEFORM_BARS,
): WaveformData {
    if (samples.isEmpty() || sampleRate <= 0 || barCount <= 0) {
        return WaveformData(emptyList(), durationMs.coerceAtLeast(0L))
    }
    val bars = ArrayList<WaveformBar>(barCount)
    val total = samples.size
    for (b in 0 until barCount) {
        val start = (b.toLong() * total / barCount).toInt().coerceIn(0, total - 1)
        val end = ((b + 1).toLong() * total / barCount).toInt().coerceIn(start + 1, total)
        val energy = sliceEnergy(samples, start, end)
        val freq = dominantFrequencyHz(samples, start, end, sampleRate)
        bars += WaveformBar(peak = energy, freqHz = freq)
    }
    return normalizePeaks(WaveformData(bars, durationMs.coerceAtLeast(0L)))
}

/**
 * Strongest FFT bin in [start,end), windowed to [WAVEFORM_FFT_SIZE] samples
 * taken from the middle of the slice (enough for a stable hue without a
 * full-file transform). Returns 0f when the slice is silent.
 */
fun dominantFrequencyHz(
    samples: FloatArray,
    start: Int,
    end: Int,
    sampleRate: Int,
): Float {
    val n = (end - start).coerceAtLeast(2)
    val fftSize = WAVEFORM_FFT_SIZE
    if (n < 32) return 0f
    // Prefer a window centered in the slice; pad/shift if the slice is short.
    val window = IntArray(fftSize)
    val center = start + n / 2
    val half = fftSize / 2
    for (i in 0 until fftSize) {
        val idx = center - half + i
        window[i] = idx.coerceIn(start, end - 1)
    }
    val re = DoubleArray(fftSize)
    val im = DoubleArray(fftSize)
    // Hann window to reduce spectral leakage.
    for (i in 0 until fftSize) {
        val hann = 0.5 * (1.0 - kotlin.math.cos(2.0 * PI * i / (fftSize - 1)))
        re[i] = samples[window[i]].toDouble() * hann
    }
        fftInPlace(re, im)
    var bestBin = 0
    var bestMag = 0.0
    // Skip DC (bin 0); up to Nyquist.
    for (bin in 1 until fftSize / 2) {
        val mag = re[bin] * re[bin] + im[bin] * im[bin]
        if (mag > bestMag) {
            bestMag = mag
            bestBin = bin
        }
    }
    if (bestMag < 1e-6) return 0f
    // Parabolic interpolation around the peak for sub-bin accuracy.
    val y0 = magAt(re, im, bestBin - 1)
    val y1 = magAt(re, im, bestBin)
    val y2 = magAt(re, im, bestBin + 1)
    val denom = y0 - 2 * y1 + y2
    val delta = if (abs(denom) > 1e-12) 0.5 * (y0 - y2) / denom else 0.0
    val bin = bestBin + delta.coerceIn(-0.5, 0.5)
    return (bin * sampleRate / fftSize).toFloat().coerceIn(0f, sampleRate / 2f)
}

private fun magAt(re: DoubleArray, im: DoubleArray, bin: Int): Double {
    if (bin < 0 || bin >= re.size) return 0.0
    return re[bin] * re[bin] + im[bin] * im[bin]
}

/** In-place radix-2 FFT (length must be a power of two). */
internal fun fftInPlace(re: DoubleArray, im: DoubleArray) {
    val n = re.size
    require(n > 0 && n and (n - 1) == 0) { "FFT size must be a power of two" }
    // Bit-reversal permutation.
    var j = 0
    for (i in 1 until n) {
        var bit = n shr 1
        while (j and bit != 0) {
            j = j xor bit
            bit = bit shr 1
        }
        j = j or bit
        if (i < j) {
            val tr = re[i]; re[i] = re[j]; re[j] = tr
            val ti = im[i]; im[i] = im[j]; im[j] = ti
        }
    }
    var len = 2
    while (len <= n) {
        val ang = -2.0 * PI / len
        val wRe = kotlin.math.cos(ang)
        val wIm = sin(ang)
        var i = 0
        while (i < n) {
            var curRe = 1.0
            var curIm = 0.0
            for (k in 0 until len / 2) {
                val uRe = re[i + k]
                val uIm = im[i + k]
                val vRe = re[i + k + len / 2] * curRe - im[i + k + len / 2] * curIm
                val vIm = re[i + k + len / 2] * curIm + im[i + k + len / 2] * curRe
                re[i + k] = uRe + vRe
                im[i + k] = uIm + vIm
                re[i + k + len / 2] = uRe - vRe
                im[i + k + len / 2] = uIm - vIm
                val nRe = curRe * wRe - curIm * wIm
                curIm = curRe * wIm + curIm * wRe
                curRe = nRe
            }
            i += len
        }
        len = len shl 1
    }
}

/**
 * Rainbow hue from dominant frequency: low → red/orange, mid → green/cyan,
 * high → blue → violet/magenta (log scale). Pushes further into purple than a
 * 0.75 cap so high bands don’t all collapse into the same dark blue.
 */
fun hueFromFrequencyHz(freqHz: Float): Float {
    val minHz = 40f
    val maxHz = 12_000f
    val f = freqHz.coerceIn(minHz, maxHz)
    val t = (ln(f) - ln(minHz)) / (ln(maxHz) - ln(minHz))
    // 0..0.88 of the HSV wheel: red → yellow → green → cyan → blue → violet.
    return (t * 0.88f).coerceIn(0f, 1f)
}

/**
 * HSV → packed ARGB for a spectrum bar.
 *
 * Cool hues (blue/violet) read as near-black on the dark player chrome —
 * lift value and ease saturation there so purple/dark-blue stay legible
 * and the rainbow spreads instead of pooling in one dark corner.
 */
fun argbFromFrequencyHz(freqHz: Float, alpha: Float = 1f): Int {
    if (freqHz <= 0f) {
        // Silence / unknown — cool grey-violet so empty bars stay readable.
        return withAlpha(alpha, 0.55f, 0.45f, 0.75f)
    }
    val h = hueFromFrequencyHz(freqHz)
    // h ≈ 0.55+ is cyan→blue→violet; those need a brightness/sat lift.
    val isCool = h >= 0.52f
    val isViolet = h >= 0.70f
    val s = when {
        isViolet -> 0.62f // pastel violet — pops on dark bg
        isCool -> 0.72f // lighter blue/cyan
        else -> 0.90f
    }
    val v = when {
        isViolet -> 1f
        isCool -> 1f
        else -> 0.95f
    }
    return hsvToArgb(h, s, v, alpha)
}

private fun withAlpha(alpha: Float, r: Float, g: Float, b: Float): Int {
    val a = (alpha.coerceIn(0f, 1f) * 255).toInt()
    val ri = (r.coerceIn(0f, 1f) * 255).toInt()
    val gi = (g.coerceIn(0f, 1f) * 255).toInt()
    val bi = (b.coerceIn(0f, 1f) * 255).toInt()
    return (a shl 24) or (ri shl 16) or (gi shl 8) or bi
}

/** Standard HSV (h in 0..1) → ARGB. */
fun hsvToArgb(h: Float, s: Float, v: Float, alpha: Float = 1f): Int {
    val hh = ((h % 1f) + 1f) % 1f
    val i = (hh * 6f).toInt()
    val f = hh * 6f - i
    val p = v * (1f - s)
    val q = v * (1f - f * s)
    val t = v * (1f - (1f - f) * s)
    val (r, g, b) = when (i % 6) {
        0 -> Triple(v, t, p)
        1 -> Triple(q, v, p)
        2 -> Triple(p, v, t)
        3 -> Triple(p, q, v)
        4 -> Triple(t, p, v)
        else -> Triple(v, p, q)
    }
    return withAlpha(alpha, r, g, b)
}

/**
 * Shape raw peaks for display.
 *
 * Modern pop is brickwalled (peaks clustered near full scale). Linear
 * normalize-to-max leaves every bar at ~95–100%. Instead:
 * 1. Min–max stretch so the track’s own quiet/loud range uses the full 0..1
 * 2. Parabolic pull-down (`t²`) so mid levels sit lower — more “SoundCloud”
 *    contour instead of a solid wall of tall bars.
 *
 * Near-constant amplitude (pure sine) has no range to stretch — use a
 * mid-height bar so the line is still visible without looking maxed out.
 */
fun normalizePeaks(data: WaveformData): WaveformData =
    data.copy(bars = normalizePeaks(data.bars))

/** Shape a bar list for display (min–max stretch + parabolic curve). */
fun normalizePeaks(bars: List<WaveformBar>): List<WaveformBar> {
    if (bars.isEmpty()) return bars
    var minPeak = Float.MAX_VALUE
    var maxPeak = 0f
    for (b in bars) {
        if (b.peak < minPeak) minPeak = b.peak
        if (b.peak > maxPeak) maxPeak = b.peak
    }
    val range = maxPeak - minPeak
    // No dynamic range (constant loudness) — don’t paint a full-scale wall.
    // Tiny float noise from RMS windows still counts as “constant”.
    if (range < 0.02f) {
        return bars.map { it.copy(peak = 0.45f) }
    }
    return bars.map { bar ->
        val t = ((bar.peak - minPeak) / range).coerceIn(0f, 1f)
        // Parabolic: quiet stays low, loud reaches 1.0; mids bow downward.
        val shaped = t * t
        bar.copy(peak = shaped.coerceIn(0f, 1f))
    }
}

/**
 * Per-slice energy for bar height: blend of true peak and RMS.
 * RMS tracks section loudness better than peak alone on compressed masters.
 */
fun sliceEnergy(samples: FloatArray, start: Int, end: Int): Float {
    var peak = 0f
    var sumSq = 0.0
    val n = end - start
    if (n <= 0) return 0f
    for (i in start until end) {
        val a = abs(samples[i])
        if (a > peak) peak = a
        sumSq += a.toDouble() * a.toDouble()
    }
    val rms = kotlin.math.sqrt(sumSq / n).toFloat()
    // Peak keeps transients; RMS carries the “wall” down when the section is dense.
    return (0.35f * peak + 0.65f * rms).coerceIn(0f, 1f)
}

/** Keep a hard floor so silence still paints a thin center line. */
fun floorPeak(peak: Float, min: Float = 0.04f): Float = max(peak, min)
