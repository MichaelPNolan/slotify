package com.slotify.app.waveform

/** Decode [path] to mono f32 PCM and build a [WaveformData]. Null on failure. */
expect fun analyseFileWaveform(
    path: String,
    barCount: Int = WAVEFORM_BARS,
): WaveformData?
