package com.slotify.app.playback

import com.slotify.app.loudness.usesRustDynamics

/**
 * Android backend selection (Phase 3).
 *
 * Default remains [AndroidAudioPlayer] (MediaPlayer + DynamicsProcessing).
 * Settings `dynamicsEngine=RUST` selects [ExoPlayerAudioPlayer] via
 * [applyEngine] ← `notifyDynamicsEngine`.
 *
 * [create] always returns an [AndroidPlayerRouter] so the app holds one
 * stable [AudioPlayer]; the router swaps internals on [applyEngine].
 */
object AndroidPlayerBackend {

    /** Preferred backend for the next [create] (and after [applyEngine]). */
    @Volatile
    var preferExoRust: Boolean = false

    /** Live router registered by [AndroidPlayerRouter] init — null before create. */
    @Volatile
    var activeRouter: AndroidPlayerRouter? = null

    fun create(): AudioPlayer = AndroidPlayerRouter(initialRust = preferExoRust)

    /**
     * Apply [engine] from settings (`PLATFORM` / `RUST`).
     * No-ops on desktop-only callers; Android swaps the active router if present.
     */
    fun applyEngine(engine: String) {
        val rust = usesRustDynamics(engine)
        preferExoRust = rust
        activeRouter?.switchBackend(rust)
    }

    /** Debug: force property (still overridable by applyEngine on next settings push). */
    fun refreshFromSystemProperty() {
        preferExoRust =
            System.getProperty("slotify.exoRust") == "1" ||
                System.getProperty("slotify.android.exoRust") == "1"
    }
}
