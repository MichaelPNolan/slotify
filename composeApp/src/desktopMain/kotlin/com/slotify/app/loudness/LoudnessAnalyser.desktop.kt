package com.slotify.app.loudness

import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.TimeUnit

/**
 * Desktop analysis is live: system ffmpeg decodes to f32le PCM and the shared
 * pure-Kotlin EBU R128 meter does the rest (same pipeline as Android, which
 * uses ffmpeg-kit). DSP is live via VLC `gain` + `compressor` media filters
 * (see VlcAudioPlayer / DynamicsMapping).
 */
actual fun supportsLoudnessBalance(): Boolean = true

actual fun usesAndroidDynamicsEngine(): Boolean = false

actual fun notifyDynamicsEngine(engine: String) {
    DynamicBalancingLinux.useRustEngine = usesRustDynamics(engine)
}

actual fun desktopDynamicsGainReductionDb(): Float =
    DynamicBalancingLinux.rustGainReductionDb()

actual fun analyseFileLoudness(path: String): LoudnessResult? = runCatching {
    val src = File(path)
    if (!src.isFile || src.length() == 0L) return null
    val pcm = File.createTempFile("loudness_", ".f32")
    try {
        val proc = ProcessBuilder(
            "ffmpeg", "-y", "-v", "error",
            "-i", src.absolutePath,
            "-map", "a:0",
            "-ac", "2",
            "-f", "f32le",
            pcm.absolutePath,
        ).redirectErrorStream(true).start()
        // Drain merged output so ffmpeg can never block on a full pipe.
        val drain = Thread { runCatching { proc.inputStream.readBytes() } }
        drain.isDaemon = true
        drain.start()
        val finished = proc.waitFor(180, TimeUnit.SECONDS)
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
        val sampleRate = probeSampleRate(src.absolutePath) ?: 48000
        val analyser = EbuR128(sampleRate, 2)
        RandomAccessFile(pcm, "r").use { raf ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = raf.read(buf)
                if (n <= 0) break
                val usable = n - (n % 4)
                if (usable == 0) break
                val floats = FloatArray(usable / 4)
                for (i in floats.indices) {
                    val b0 = buf[i * 4].toInt() and 0xff
                    val b1 = buf[i * 4 + 1].toInt() and 0xff
                    val b2 = buf[i * 4 + 2].toInt() and 0xff
                    val b3 = buf[i * 4 + 3].toInt() and 0xff
                    floats[i] = Float.fromBits(b0 or (b1 shl 8) or (b2 shl 16) or (b3 shl 24))
                }
                analyser.processInterleaved(floats, floats.size)
            }
        }
        analyser.finish()
    } finally {
        pcm.delete()
    }
}.getOrNull()

/**
 * Sample rate from ffmpeg probe output (`NNN Hz`). First match mirrors the
 * Android actual; a default of 48000 keeps LUFS within a fraction of a dB
 * when the parse fails.
 */
private fun probeSampleRate(path: String): Int? = runCatching {
    val proc = ProcessBuilder("ffmpeg", "-i", path).redirectErrorStream(true).start()
    val text = StringBuilder()
    val reader = Thread {
        runCatching {
            proc.inputStream.bufferedReader().forEachLine {
                text.append(it).append('\n')
            }
        }
    }
    reader.isDaemon = true
    reader.start()
    if (!proc.waitFor(30, TimeUnit.SECONDS)) {
        proc.destroyForcibly()
    }
    reader.join(3_000)
    val match = Regex("""(\d+) Hz""").find(text.toString()) ?: return null
    match.groupValues[1].toIntOrNull()
}.getOrNull()
