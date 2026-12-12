package com.slotify.app.loudness

import android.media.audiofx.AudioEffect
import android.media.audiofx.DynamicsProcessing
import android.util.Log

/**
 * Android OS built-in dynamic balancing: `DynamicsProcessing` (API 28+, null cfg).
 * Applies a [CorrectionPlan] as input-gain makeup + limiter — never a hand-built
 * `Config.Builder` (rejected with “bad parameter value”).
 *
 * Stage order (AOSP): `inputGain → PreEQ → MBC → PostEQ → Limiter → output`.
 * Slotify only writes **inputGain** and **Limiter** (null-cfg defaults transparent).
 *
 * Created as `DynamicsProcessing(0, sid, null)`. Attach is non-silent:
 * logcat tag **`SlotifyDyn`**.
 */
class DynamicBalancingAndroid(
    private val log: (String) -> Unit = { Log.i(DYN_TAG, it) },
) {

    private var dynamics: DynamicsProcessing? = null
    private var limiterOn: Boolean = false

    var pendingBoostDb: Float = 0f
        private set
    var pendingLimiter: Boolean = false
        private set
    var pendingLimiterThresholdDb: Float = 0f
        private set

    val isActive: Boolean get() = dynamics != null

    /**
     * Store the plan and push it onto the session’s effect (call on the
     * player thread). [audioSessionId] must be the MediaPlayer/AudioTrack sid.
     */
    fun apply(plan: CorrectionPlan, audioSessionId: Int): Boolean {
        pendingBoostDb = plan.boostDb
        pendingLimiter = plan.enableLimiter
        pendingLimiterThresholdDb = plan.limiterThresholdDb.coerceIn(-24f, 0f)
        log(
            "setCorrection boost=${fmtDb(pendingBoostDb)} " +
                "limiter=$pendingLimiter thr=${fmtDb(pendingLimiterThresholdDb)} " +
                "sid=$audioSessionId",
        )
        if (android.os.Build.VERSION.SDK_INT < 28) {
            log("skip DynamicsProcessing: SDK ${android.os.Build.VERSION.SDK_INT} < 28")
            return false
        }
        if (!needsDynamics()) {
            clear("neutral")
            log("neutral (no boost/limit) — effect cleared")
            return true
        }
        return applyBuiltin(audioSessionId)
    }

    fun clear(reason: String) {
        val had = dynamics != null
        runCatching { dynamics?.release() }
        dynamics = null
        limiterOn = false
        if (had) {
            log("clearDynamics ($reason)")
        }
    }

    fun release() = clear("release")

    private fun needsDynamics(): Boolean =
        pendingLimiter || pendingBoostDb > 0.01f || pendingBoostDb < -0.01f

    private fun buildLimiter(): DynamicsProcessing.Limiter =
        DynamicsProcessing.Limiter(
            true,
            true,
            0,
            LIMITER_ATTACK_MS,
            LIMITER_RELEASE_MS,
            LIMITER_RATIO,
            pendingLimiterThresholdDb,
            LIMITER_POST_GAIN_DB,
        )

    private fun applyBuiltin(sid: Int): Boolean {
        val existing = dynamics
        if (existing != null) {
            val ok = runCatching {
                if (pendingLimiter != limiterOn) return@runCatching false
                existing.setInputGainAllChannelsTo(pendingBoostDb.coerceIn(-24f, 24f))
                if (pendingLimiter) {
                    existing.setLimiterAllChannelsTo(buildLimiter())
                }
                if (existing.setEnabled(true) != AudioEffect.SUCCESS) {
                    return@runCatching false
                }
                true
            }.getOrElse { e ->
                log("builtin update error: ${e.message}")
                false
            }
            if (ok) {
                log(
                    "builtin update ok boost=${fmtDb(pendingBoostDb)} " +
                        "limiter=$pendingLimiter thr=${fmtDb(pendingLimiterThresholdDb)} " +
                        "control=${runCatching { existing.hasControl() }.getOrDefault(false)} " +
                        "enabled=${runCatching { existing.getEnabled() }.getOrDefault(false)} " +
                        "gain0=${runCatching { existing.getInputGainByChannelIndex(0) }.getOrDefault(Float.NaN)}",
                )
                return true
            }
            clear("builtin-recreate")
        }
        return createBuiltin(sid)
    }

    private fun createBuiltin(sid: Int): Boolean {
        if (sid <= 0) {
            log("builtin SKIP: invalid session sid=$sid")
            return false
        }
        // null cfg → engine default configuration; binds to this session.
        val dpp = runCatching { DynamicsProcessing(0, sid, null) }.getOrElse { e ->
            log("builtin FAIL sid=$sid: ${e.message}")
            return false
        }
        val setEn = dpp.setEnabled(true)
        if (setEn != AudioEffect.SUCCESS) {
            dpp.release()
            log("builtin FAIL sid=$sid: setEnabled=$setEn")
            return false
        }
        dynamics = dpp
        limiterOn = pendingLimiter
        runCatching {
            dpp.setInputGainAllChannelsTo(pendingBoostDb.coerceIn(-24f, 24f))
            if (pendingLimiter) {
                dpp.setLimiterAllChannelsTo(buildLimiter())
            }
        }.onFailure { log("builtin param apply failed (attached anyway): ${it.message}") }
        val lim = if (pendingLimiter) {
            runCatching {
                val l = dpp.getLimiterByChannelIndex(0)
                "inUse=${l.isInUse} en=${l.isEnabled} thr=${l.threshold} " +
                    "ratio=${l.ratio} post=${l.postGain}"
            }.getOrDefault("limiter-read-fail")
        } else {
            "limiter=off"
        }
        log(
            "builtin OK sid=$sid control=${runCatching { dpp.hasControl() }.getOrDefault(false)} " +
                "enabled=${runCatching { dpp.getEnabled() }.getOrDefault(false)} " +
                "gain0=${runCatching { dpp.getInputGainByChannelIndex(0) }.getOrDefault(Float.NaN)} " +
                "$lim",
        )
        return true
    }

    private fun fmtDb(v: Float): String {
        val whole = v.toInt()
        val tenths = (((v - whole) * 10f) + 0.5f).toInt().coerceIn(0, 9)
        return if (v < 0 && whole == 0) "-0.$tenths" else "$whole.$tenths"
    }

    private companion object {
        const val DYN_TAG = "SlotifyDyn"
    }
}
