package com.slotify.app.loudness

/** Measure EBU R128 loudness of [path]. Platform failure → null. */
expect fun analyseFileLoudness(path: String): LoudnessResult?

/**
 * Loudness balance UI + DynamicsProcessing apply.
 * Desktop: false. Android: SDK_INT >= 28 (hide feature below API 28).
 */
expect fun supportsLoudnessBalance(): Boolean

/**
 * Settings → “Dynamics engine (Android)” diagnostics (logcat `SlotifyDyn`).
 * Android only — desktop VLC uses the same correction without that section.
 */
expect fun usesAndroidDynamicsEngine(): Boolean

/**
 * Push [engine] ([DYNAMICS_ENGINE_PLATFORM] / [DYNAMICS_ENGINE_RUST]) to the
 * desktop host (VLC filter selection). Android: no-op until the ExoPlayer path.
 */
expect fun notifyDynamicsEngine(engine: String)

/** Live combined dynamics GR in dB from the active engine (0 when idle/platform). */
expect fun desktopDynamicsGainReductionDb(): Float
