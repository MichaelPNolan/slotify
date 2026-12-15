package com.slotify.app.waveform

import java.util.concurrent.ConcurrentHashMap

/**
 * Android PCM cache for Up Next analysis — **size-capped**, not unbounded.
 *
 * Per-app RSS is what lmkd sees (not free device RAM). Holding long tracks
 * as `FloatArray` pins pages the kernel would otherwise drop from page cache.
 * This cache:
 * - Caps **total bytes** ([MAX_BYTES], default 12 MiB ≈ 1–2 short tracks).
 * - Evicts least-recently-used entries when over cap.
 * - [onTrimMemory] / [clear] drop everything under memory pressure.
 * - [remove] when a track finishes playback.
 *
 * Linux desktop: OS page cache is enough — `analyseFileWaveform` desktop
 * actual never calls [put]. Drawing always uses [WaveformStore] graphs
 * (~2 KB/track), not this PCM buffer.
 */
object WaveformRamCache {
    /** Hard ceiling on pinned PCM (bytes of f32 samples). */
    const val MAX_BYTES: Int = 12 * 1024 * 1024

    private data class Entry(
        val samples: FloatArray,
        val sampleRate: Int,
        /** Touch order for LRU (monotonic). */
        var lastUse: Long = 0,
    )

    private val map = ConcurrentHashMap<String, Entry>()
    private var clock = 0L
    private var totalBytes = 0

    fun put(path: String, samples: FloatArray, sampleRate: Int) {
        if (path.isEmpty() || samples.isEmpty() || sampleRate <= 0) return
        val key = waveformKey(path)
        val bytes = samples.size * 4
        // Single allocation larger than the whole budget — skip (pathological).
        if (bytes > MAX_BYTES) return
        synchronized(this) {
            map.remove(key)?.let { totalBytes -= it.samples.size * 4 }
            clock += 1
            map[key] = Entry(samples, sampleRate, clock)
            totalBytes += bytes
            evictLocked()
        }
    }

    fun get(path: String): Pair<FloatArray, Int>? {
        val key = waveformKey(path)
        synchronized(this) {
            val e = map[key] ?: return null
            clock += 1
            e.lastUse = clock
            return e.samples to e.sampleRate
        }
    }

    fun remove(path: String) {
        val key = waveformKey(path)
        synchronized(this) {
            map.remove(key)?.let { totalBytes -= it.samples.size * 4 }
        }
    }

    /** Drop everything (shutdown / hard pressure). */
    fun clear() {
        synchronized(this) {
            map.clear()
            totalBytes = 0
        }
    }

    /**
     * ComponentCallbacks2.TRIM_MEMORY_* — [level] >= TRIM_MEMORY_BACKGROUND (40)
     * clears all; moderate levels evict until under half budget.
     */
    fun onTrimMemory(level: Int) {
        synchronized(this) {
            if (level >= 40) { // TRIM_MEMORY_BACKGROUND / COMPLETE
                map.clear()
                totalBytes = 0
                return
            }
            if (level >= 20) { // TRIM_MEMORY_MODERATE
                while (totalBytes > MAX_BYTES / 2 && map.isNotEmpty()) {
                    evictOneLocked()
                }
            }
        }
    }

    fun sizeBytes(): Int = synchronized(this) { totalBytes }
    fun size(): Int = map.size

    private fun evictLocked() {
        while (totalBytes > MAX_BYTES && map.isNotEmpty()) {
            evictOneLocked()
        }
    }

    private fun evictOneLocked() {
        val victim = map.entries.minByOrNull { it.value.lastUse }?.key ?: return
        map.remove(victim)?.let { totalBytes -= it.samples.size * 4 }
    }
}
