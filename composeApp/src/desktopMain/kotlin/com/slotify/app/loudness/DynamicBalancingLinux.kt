package com.slotify.app.loudness

import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.Structure
import com.slotify.app.playback.VlcAttachTrace
import java.io.File
import kotlin.math.abs
import kotlin.math.pow

/**
 * Desktop (Linux/VLC) dynamic balancing.
 *
 * **PLATFORM (default):** sets `audio-filter` + gain/compressor vars on the
 * media-player object (`var_SetChecked` — by value, never a pointer).
 *
 * **RUST (optional):** loads `libslotify_dynamics_plugin.so` and sets
 * `audio-filter=slotify_dynamics`, pushing the same CorrectionPlan through the
 * plugin’s C ABI (`slotify_vlc_set_from_plan`). Combined GR is read from
 * `slotify_vlc_gr_db` (no RECORD_AUDIO).
 */
object DynamicBalancingLinux {

    private const val VLC_VAR_STRING = 0x0040
    private const val VLC_VAR_FLOAT = 0x0050
    private const val VLC_VAR_DOINHERIT = 0x8000

    /** When true, [apply] uses the Rust filter instead of gain:compressor. */
    @Volatile
    var useRustEngine: Boolean = false

    /** 8-byte vlc_value_t union, passed by value. */
    class VlcValue : Structure(), Structure.ByValue {
        @JvmField
        var bits: Long = 0
        override fun getFieldOrder(): List<String> = listOf("bits")

        companion object {
            fun ofFloat(f: Float): VlcValue {
                val v = VlcValue()
                v.bits = (f.toRawBits().toLong() and 0xffffffffL)
                return v
            }

            fun ofString(p: Pointer): VlcValue {
                val v = VlcValue()
                v.bits = Pointer.nativeValue(p)
                return v
            }
        }
    }

    private interface LibVlcCore : Library {
        fun var_Create(obj: Pointer?, name: String?, type: Int): Int
        fun var_SetChecked(obj: Pointer?, name: String?, type: Int, value: VlcValue): Int
        fun config_PutPsz(obj: Pointer?, name: String?, value: String?)
        fun config_PutFloat(obj: Pointer?, name: String?, value: Float)
    }

    /** Exported from `libslotify_dynamic_processor.so` (shared plan + GR). */
    private interface SlotifyDynRust : Library {
        fun sdp_set_global_from_plan(boostDb: Float, enableLimiter: Int, ceilingDb: Float): Int
        fun sdp_last_gain_reduction_db(): Float
    }

    private val core: LibVlcCore? = runCatching {
        Native.load("vlccore", LibVlcCore::class.java)
    }.getOrNull()

    private val rustLib: SlotifyDynRust? by lazy { loadRustLib() }

    val isAvailable: Boolean get() = core != null

    val isRustAvailable: Boolean get() = rustLib != null

    private fun loadRustLib(): SlotifyDynRust? {
        val candidates = buildList {
            System.getenv("SLOTIFY_DYN_RUST")?.let { add(it) }
            val home = System.getProperty("user.home") ?: ""
            add("$home/.local/lib/vlc/plugins/audio_filter/libslotify_dynamic_processor.so")
            add("engine/target/release/libslotify_dynamic_processor.so")
            add("../engine/target/release/libslotify_dynamic_processor.so")
            add("../../engine/target/release/libslotify_dynamic_processor.so")
            add("target/release/libslotify_dynamic_processor.so")
            // Plugin dir also has the rust lib via rpath (may resolve).
            add("$home/.local/lib/vlc/plugins/audio_filter/libslotify_dynamics_plugin.so")
        }
        for (path in candidates) {
            val f = File(path)
            if (!f.isFile) continue
            runCatching {
                return Native.load(f.absolutePath, SlotifyDynRust::class.java)
            }.onFailure {
                println("SlotifyDyn load failed $path: ${it.message}")
            }
        }
        return runCatching {
            Native.load("slotify_dynamic_processor", SlotifyDynRust::class.java)
        }.getOrNull()
    }

    /**
     * Push a [CorrectionPlan] onto config + [mediaPlayer] vars.
     * False if libvlccore is missing.
     */
    fun applyPlan(plan: CorrectionPlan, mediaPlayer: Pointer?): Boolean =
        apply(
            mediaPlayer,
            plan.boostDb,
            plan.enableLimiter,
            plan.limiterThresholdDb,
        )

    /** Push dynamics onto config + [mediaPlayer] vars. False if libvlccore missing. */
    fun apply(
        mediaPlayer: Pointer?,
        boostDb: Float,
        enableLimiter: Boolean,
        limiterThresholdDb: Float,
    ): Boolean {
        val api = core
        VlcAttachTrace.log(
            "apply",
            "core=${api != null} mp=${mediaPlayer != null} rust=$useRustEngine " +
                "boost=$boostDb limiter=$enableLimiter thr=$limiterThresholdDb",
        )
        if (api == null) return false
        val boost = boostDb.coerceIn(-24f, 24f)

        if (useRustEngine) {
            return applyRust(api, mediaPlayer, boost, enableLimiter, limiterThresholdDb)
        }

        val needGain = abs(boost) > 0.01f
        val chain = vlcDynamicsFilterChain(boost, enableLimiter)

        api.config_PutPsz(null, "audio-filter", chain)
        if (needGain) {
            api.config_PutFloat(null, "gain-value", 10f.pow(boost / 20f))
        }
        if (enableLimiter) {
            val thr = limiterThresholdDb.coerceIn(-24f, 0f)
            api.config_PutFloat(null, "compressor-threshold", thr)
            api.config_PutFloat(null, "compressor-ratio", LIMITER_RATIO)
            api.config_PutFloat(null, "compressor-attack", LIMITER_ATTACK_MS)
            api.config_PutFloat(null, "compressor-release", LIMITER_RELEASE_MS)
            api.config_PutFloat(null, "compressor-rms-peak", 1f)
            api.config_PutFloat(null, "compressor-knee", 1f)
            api.config_PutFloat(null, "compressor-makeup-gain", 0f)
        }

        if (mediaPlayer != null) {
            setString(api, mediaPlayer, "audio-filter", chain)
            if (needGain) {
                setFloat(api, mediaPlayer, "gain-value", 10f.pow(boost / 20f))
            }
            if (enableLimiter) {
                val thr = limiterThresholdDb.coerceIn(-24f, 0f)
                setFloat(api, mediaPlayer, "compressor-threshold", thr)
                setFloat(api, mediaPlayer, "compressor-ratio", LIMITER_RATIO)
                setFloat(api, mediaPlayer, "compressor-attack", LIMITER_ATTACK_MS)
                setFloat(api, mediaPlayer, "compressor-release", LIMITER_RELEASE_MS)
                setFloat(api, mediaPlayer, "compressor-rms-peak", 1f)
                setFloat(api, mediaPlayer, "compressor-knee", 1f)
                setFloat(api, mediaPlayer, "compressor-makeup-gain", 0f)
            }
        }
        return true
    }

    private fun applyRust(
        api: LibVlcCore,
        mediaPlayer: Pointer?,
        boost: Float,
        enableLimiter: Boolean,
        limiterThresholdDb: Float,
    ): Boolean {
        val rust = rustLib
        if (rust == null) {
            // Do **not** silently flip back to PLATFORM — user chose RUST.
            return false
        }
        val thr = limiterThresholdDb.coerceIn(-24f, 0f)
        val rc = rust.sdp_set_global_from_plan(
            boost,
            if (enableLimiter) 1 else 0,
            thr,
        )
        // Console proof that Custom makeup/limit reached the shared Rust plan.
        println(
            "SlotifyDyn rust plan makeup=${boost}dB " +
                "limiter=$enableLimiter thr=${thr}dB rc=$rc",
        )
        val chain = vlcRustDynamicsFilterChain(boost, enableLimiter)
        VlcAttachTrace.log(
            "applyRust",
            "chain='$chain' rustLib=${rust != null} sdp_rc=$rc mp=${mediaPlayer != null}",
        )
        // Only the media-player object. Global config_PutPsz makes *every* aout
        // (playlist + input) try the filter; the extra aout then logs
        // "cannot add user audio filter" even when the input chain works.
        if (mediaPlayer != null) {
            val setRc = setString(api, mediaPlayer, "audio-filter", chain)
            VlcAttachTrace.log("var_Set", "audio-filter='$chain' rc=$setRc")
        } else {
            VlcAttachTrace.log("var_Set", "SKIPPED null mediaPlayer")
        }
        return rc == 0
    }

    /** Combined GR (dB) from the shared Rust cdylib; 0 when unavailable / platform. */
    fun rustGainReductionDb(): Float {
        if (!useRustEngine) return 0f
        return rustLib?.sdp_last_gain_reduction_db() ?: 0f
    }

    private fun setString(api: LibVlcCore, obj: Pointer, name: String, value: String): Int {
        api.var_Create(obj, name, VLC_VAR_STRING or VLC_VAR_DOINHERIT)
        // Native C string; var_SetChecked dups it (string_ops.pf_dup).
        val cstr = Memory(value.toByteArray(Charsets.UTF_8).size + 1L)
        cstr.setString(0, value, "UTF-8")
        val rc = api.var_SetChecked(obj, name, VLC_VAR_STRING, VlcValue.ofString(cstr))
        // Only log Rust-path filters (avoid spamming platform compressor lines).
        if (value.contains("slotify") || value.isEmpty()) {
            println("var_SetChecked string $name='$value' rc=$rc")
        }
        return rc
    }

    private fun setFloat(api: LibVlcCore, obj: Pointer, name: String, value: Float) {
        api.var_Create(obj, name, VLC_VAR_FLOAT or VLC_VAR_DOINHERIT)
        val rc = api.var_SetChecked(obj, name, VLC_VAR_FLOAT, VlcValue.ofFloat(value))
        if (useRustEngine) {
            println("var_SetChecked float $name=$value rc=$rc")
        }
    }
}
