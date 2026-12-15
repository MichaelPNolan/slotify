package com.slotify.app.waveform

import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Desktop: system ffmpeg → mono f32le @ 22 kHz → shared [buildWaveform].
 * Same drain/timeout pattern as LoudnessAnalyser.desktop.kt.
 */
actual fun analyseFileWaveform(
    path: String,
    barCount: Int,
    useRust: Boolean,
): WaveformData? = runCatching {
    val src = File(path)
    if (!src.isFile || src.length() == 0L) return null
    val pcm = File.createTempFile("wave_", ".f32")
    try {
        val proc = ProcessBuilder(
            "ffmpeg", "-y", "-v", "error",
            "-i", src.absolutePath,
            "-map", "a:0",
            "-ac", "1",
            "-ar", "22050",
            "-f", "f32le",
            pcm.absolutePath,
        ).redirectErrorStream(true).start()
        val drain = Thread { runCatching { proc.inputStream.readBytes() } }
        drain.isDaemon = true
        drain.start()
        val finished = proc.waitFor(120, TimeUnit.SECONDS)
        if (!finished) {
            proc.destroyForcibly()
            pcm.delete()
            return null
        }
        drain.join(2_000)
        if (proc.exitValue() != 0 || !pcm.isFile || pcm.length() < 8L) {
            pcm.delete()
            return null
        }
        val sampleRate = 22050
        val samples = readF32Mono(pcm) ?: return null
        val durationMs = (samples.size * 1000L) / sampleRate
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
