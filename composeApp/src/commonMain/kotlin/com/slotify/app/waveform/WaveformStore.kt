package com.slotify.app.waveform

import com.slotify.app.data.AppJson

import com.slotify.app.data.AppFiles
import com.slotify.app.data.resolveSymlinkTarget
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable

const val WAVEFORM_FILE = "waveform.json"

/** Symlink-safe cache key (same rule as loudnessKey). */
fun waveformKey(path: String): String = resolveSymlinkTarget(path).replace('\\', '/')

@Serializable
data class WaveformEntry(
    /** Peak amplitude 0..1 per bar. */
    val peaks: List<Float>,
    /** Dominant frequency Hz per bar (0 = silence). */
    val freqs: List<Float> = emptyList(),
    val durationMs: Long = 0L,
    val analysedAt: Long = 0L,
) {
    fun toWaveformData(): WaveformData =
        WaveformData(
            bars = peaks.indices.map { i ->
                WaveformBar(
                    peak = peaks[i],
                    freqHz = freqs.getOrElse(i) { 0f },
                )
            },
            durationMs = durationMs,
        )
}

@Serializable
data class WaveformDocument(
    val tracks: Map<String, WaveformEntry> = emptyMap(),
)

/** App-private `waveform.json` — path → peak/frequency bars for the seek UI. */
class WaveformStore(
    private val read: () -> String?,
    private val write: (String) -> Unit,
    private val now: () -> Long,
) {
    private val json = AppJson
    private var doc: WaveformDocument? = null

    private val _revision = MutableStateFlow(0)
    val revision: StateFlow<Int> = _revision.asStateFlow()

    fun load(): WaveformDocument {
        doc?.let { return it }
        val parsed = read()?.let { text ->
            runCatching { json.decodeFromString<WaveformDocument>(text) }.getOrNull()
        } ?: WaveformDocument()
        doc = parsed
        return parsed
    }

    fun get(path: String): WaveformData? =
        load().tracks[waveformKey(path)]?.toWaveformData()

    fun put(path: String, data: WaveformData) {
        val entry = WaveformEntry(
            peaks = data.bars.map { it.peak },
            freqs = data.bars.map { it.freqHz },
            durationMs = data.durationMs,
            analysedAt = now(),
        )
        val d = load()
        doc = d.copy(tracks = d.tracks + (waveformKey(path) to entry))
        persist()
        _revision.value = _revision.value + 1
    }

    /** Drop every cached graph (shutdown only — not during playback). */
    fun clearAll() {
        val d = load()
        if (d.tracks.isEmpty()) return
        doc = WaveformDocument()
        persist()
        _revision.value = _revision.value + 1
    }

    fun remove(path: String) {
        val d = load()
        val key = waveformKey(path)
        if (key !in d.tracks) return
        doc = d.copy(tracks = d.tracks - key)
        persist()
        _revision.value = _revision.value + 1
    }

    private fun persist() {
        val d = load()
        runCatching { write(json.encodeToString(WaveformDocument.serializer(), d)) }
    }
}

fun appWaveformStore(): WaveformStore = WaveformStore(
    read = { com.slotify.app.db.OperationalSql.readDocument("waveforms") },
    write = { com.slotify.app.db.OperationalSql.writeDocument("waveforms", it) },
    now = { com.slotify.app.platform.nowEpochMs() },
)
