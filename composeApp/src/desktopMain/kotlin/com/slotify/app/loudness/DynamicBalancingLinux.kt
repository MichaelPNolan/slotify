package com.slotify.app.loudness

import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.Structure
import kotlin.math.abs
import kotlin.math.pow

/**
 * Desktop (Linux/VLC) dynamic balancing: sets `audio-filter` + gain/compressor
 * params on the media-player object like `libvlc_media_player_set_equalizer`
 * (`var_SetString(p_mi, …)`).
 *
 * Pure filter-chain builders live in [vlcDynamicsFilterChain] /
 * [vlcDynamicsMediaOptions] (common `DynamicBalancing.kt`).
 *
 * `var_Set*` takes `vlc_value_t` **by value** (8-byte union). Using a pointer
 * there segfaults — learned the hard way. Proven in `VlcDynamicsAttachTest`.
 */
object DynamicBalancingLinux {

    private const val VLC_VAR_STRING = 0x0040
    private const val VLC_VAR_FLOAT = 0x0050
    private const val VLC_VAR_DOINHERIT = 0x8000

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

    private val core: LibVlcCore? = runCatching {
        Native.load("vlccore", LibVlcCore::class.java)
    }.getOrNull()

    val isAvailable: Boolean get() = core != null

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
        val api = core ?: return false
        val boost = boostDb.coerceIn(-24f, 24f)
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

    private fun setString(api: LibVlcCore, obj: Pointer, name: String, value: String) {
        api.var_Create(obj, name, VLC_VAR_STRING or VLC_VAR_DOINHERIT)
        // Native C string; var_SetChecked dups it (string_ops.pf_dup).
        val cstr = Memory(value.toByteArray(Charsets.UTF_8).size + 1L)
        cstr.setString(0, value, "UTF-8")
        val rc = api.var_SetChecked(obj, name, VLC_VAR_STRING, VlcValue.ofString(cstr))
        println("var_SetChecked string $name='$value' rc=$rc")
    }

    private fun setFloat(api: LibVlcCore, obj: Pointer, name: String, value: Float) {
        api.var_Create(obj, name, VLC_VAR_FLOAT or VLC_VAR_DOINHERIT)
        val rc = api.var_SetChecked(obj, name, VLC_VAR_FLOAT, VlcValue.ofFloat(value))
        println("var_SetChecked float $name=$value rc=$rc")
    }
}
