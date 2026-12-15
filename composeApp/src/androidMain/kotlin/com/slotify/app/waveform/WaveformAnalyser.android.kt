package com.slotify.app.waveform

import android.os.Build
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.ReturnCode
import com.slotify.app.data.androidAppContext
import java.io.File
import java.io.RandomAccessFile

/**
 * Decode via ffmpeg-kit (audio-only build) to mono f32le, then shared
 * [buildWaveform] — same PCM recipe as LoudnessAnalyser, mono to halve I/O.
 */
actual fun analyseFileWaveform(
    path: String,
    barCount: Int,
    useRust: Boolean,
): WaveformData? = runCatching {
    if (Build.VERSION.SDK_INT < 21) return null
    val src = File(path)
    if (!src.isFile || src.length() == 0L) return null
    val ctx = androidAppContext ?: return null
    val pcm = File(ctx.cacheDir, "wave_${src.nameWithoutExtension.hashCode()}.f32")
    try {
        if (pcm.exists()) pcm.delete()
        val args = listOf(
            "-y", "-v", "error",
            "-i", src.absolutePath,
            "-map", "a:0",
            "-ac", "1",
            "-ar", "22050",
            "-f", "f32le",
            pcm.absolutePath,
        )
        val command = args.joinToString(" ") { a ->
            if (a.isEmpty() || a.any { it.isWhitespace() }) "\"$a\"" else a
        }
        val session = FFmpegKit.execute(command)
        if (!ReturnCode.isSuccess(session.returnCode) || !pcm.isFile || pcm.length() < 8L) {
            pcm.delete()
            return null
        }
        val sampleRate = 22050
        val samples = readF32Mono(pcm) ?: return null
        val durationMs = if (sampleRate > 0) {
            (samples.size * 1000L) / sampleRate
        } else {
            0L
        }
        // Keep PCM for the RAM cache (Android) before building bars.
        com.slotify.app.waveform.WaveformRamCache.put(path, samples, sampleRate)
        // buildWaveform already min–max + parabolic shapes peaks for display.
        if (useRust) {
            WaveformRust.build(samples, sampleRate, durationMs, barCount)
                ?: buildWaveform(samples, sampleRate, durationMs, barCount)
        } else {
            buildWaveform(samples, sampleRate, durationMs, barCount)
        }
    } finally {
        pcm.delete()
    }
}.getOrNull()

private fun readF32Mono(file: File): FloatArray? = runCatching {
    val bytes = file.readBytes()
    val count = bytes.size / 4
    if (count <= 0) return null
    val out = FloatArray(count)
    for (i in 0 until count) {
        val o = i * 4
        val bits = (bytes[o].toInt() and 0xff) or
            ((bytes[o + 1].toInt() and 0xff) shl 8) or
            ((bytes[o + 2].toInt() and 0xff) shl 16) or
            ((bytes[o + 3].toInt() and 0xff) shl 24)
        out[i] = Float.fromBits(bits)
    }
    out
}.getOrNull()
