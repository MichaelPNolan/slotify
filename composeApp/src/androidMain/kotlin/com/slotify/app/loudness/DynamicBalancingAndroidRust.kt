package com.slotify.app.loudness

import android.util.Log
import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import java.io.File

/**
 * Android JNA bridge to `libslotify_dynamic_processor.so` (same C ABI as desktop
 * VLC / DynamicBalancingLinux). **No DSP logic here** — only plan push + GR poll
 * + process-handle helpers for [com.slotify.app.playback.SlotifyAudioProcessor].
 *
 * Phase 2: used only by the optional ExoPlayer backend; Settings still default
 * PLATFORM. Does not touch the plugin crate sources.
 */
object DynamicBalancingAndroidRust {

    private const val TAG = "SlotifyDyn"

    /** Exported from packaged `libslotify_dynamic_processor.so`. */
    interface SlotifyDynRust : Library {
        fun sdp_set_global_from_plan(boostDb: Float, enableLimiter: Int, ceilingDb: Float): Int
        fun sdp_last_gain_reduction_db(): Float
        fun sdp_create(sampleRate: Float, channels: Int, params: Pointer?): Pointer?
        fun sdp_destroy(p: Pointer?)
        fun sdp_process_i16(p: Pointer?, samples: ShortArray?, len: Long): Int
        fun sdp_process_f32(p: Pointer?, samples: FloatArray?, len: Long): Int
        fun sdp_sync_global_params(p: Pointer?): Int
        fun sdp_reset(p: Pointer?)
        fun sdp_gain_reduction_db(p: Pointer?): Float
        fun sdp_is_neutral(p: Pointer?): Int
    }

    @Volatile
    private var lib: SlotifyDynRust? = null

    @Volatile
    var isAvailable: Boolean = false
        private set

    val rustLib: SlotifyDynRust?
        get() {
            ensureLoaded()
            return lib
        }

    fun ensureLoaded(): Boolean {
        if (lib != null) return true
        synchronized(this) {
            if (lib != null) return true
            val loaded = runCatching {
                // Unpackaged / test paths first, then the APK lib name.
                val candidates = listOf(
                    System.getProperty("slotify.dyn.rust"),
                    "/data/app/lib/arm64/libslotify_dynamic_processor.so",
                    "slotify_dynamic_processor",
                ).filterNotNull()
                var last: SlotifyDynRust? = null
                var err: Throwable? = null
                for (c in candidates) {
                    try {
                        if (c.contains("/") && !File(c).isFile) continue
                        last = Native.load(c, SlotifyDynRust::class.java)
                        break
                    } catch (t: Throwable) {
                        err = t
                    }
                }
                if (last == null && err != null) throw err
                last ?: error("slotify_dynamic_processor not found")
            }.onSuccess {
                lib = it
                isAvailable = true
                Log.i(TAG, "rust dynamics lib loaded (Android host)")
            }.onFailure {
                isAvailable = false
                Log.w(TAG, "rust dynamics lib load failed: ${it.message}")
            }.getOrNull()
            return loaded != null
        }
    }

    /**
     * Push CorrectionPlan into the process-wide slot (same as desktop).
     * Audio thread picks it up via [sdpSyncGlobalParams] (try_lock).
     */
    fun setGlobalFromPlan(boostDb: Float, enableLimiter: Boolean, ceilingDb: Float): Int {
        val rust = rustLib ?: return -1
        return rust.sdp_set_global_from_plan(
            boostDb,
            if (enableLimiter) 1 else 0,
            ceilingDb.coerceIn(-24f, 0f),
        )
    }

    /** Lock-free process-wide GR (dB ≥ 0); 0 when unavailable. */
    fun lastGainReductionDb(): Float {
        if (!isAvailable) return 0f
        return rustLib?.sdp_last_gain_reduction_db() ?: 0f
    }

    fun create(sampleRate: Float, channels: Int): Pointer? {
        val rust = rustLib ?: return null
        return rust.sdp_create(sampleRate, channels, null)
    }

    fun destroy(p: Pointer?) {
        p ?: return
        rustLib?.sdp_destroy(p)
    }

    fun processI16(p: Pointer?, samples: ShortArray?, len: Long): Int {
        val rust = rustLib ?: return -1
        // sync plan first — same order as VLC filter block
        rust.sdp_sync_global_params(p)
        return rust.sdp_process_i16(p, samples, len)
    }

    fun processF32(p: Pointer?, samples: FloatArray?, len: Long): Int {
        val rust = rustLib ?: return -1
        rust.sdp_sync_global_params(p)
        return rust.sdp_process_f32(p, samples, len)
    }

    fun gainReductionDb(p: Pointer?): Float {
        val rust = rustLib ?: return 0f
        return rust.sdp_gain_reduction_db(p)
    }

    fun reset(p: Pointer?) {
        p ?: return
        rustLib?.sdp_reset(p)
    }
}
