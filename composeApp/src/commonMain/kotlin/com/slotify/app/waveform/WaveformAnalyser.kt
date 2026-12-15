package com.slotify.app.waveform

/**
 * Decode [path] to mono f32 PCM and build a [WaveformData]. Null on failure.
 * [useRust] → [WaveformRust.build] after decode; else shared Kotlin [buildWaveform].
 */
expect fun analyseFileWaveform(
    path: String,
    barCount: Int = WAVEFORM_BARS,
    useRust: Boolean = false,
): WaveformData?
