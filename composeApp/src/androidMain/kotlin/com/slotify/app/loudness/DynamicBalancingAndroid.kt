package com.slotify.app.loudness

import android.media.audiofx.AudioEffect
import android.media.audiofx.DynamicsProcessing

/**
 * Android OS built-in dynamic balancing: `DynamicsProcessing` (API 28+, null cfg).
 * Applies a [CorrectionPlan] as input-gain makeup + limiter — never a hand-built
 * `Config.Builder` (rejected with “bad parameter value”).
 *
 * Stage order (AOSP): `inputGain → PreEQ → MBC → PostEQ → Limiter → output`.
 * Slotify only writes **inputGain** and **Limiter** (null-cfg defaults transparent).
 */
class DynamicBalancingAndroid(
    @Suppress("UNUSED_PARAMETER") private val log: (String) -> Unit = {},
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
        if (android.os.Build.VERSION.SDK_INT < 28) {
            return false
        }
        if (!needsDynamics()) {
            clear("neutral")
            return true
        }
        return applyBuiltin(audioSessionId)
    }

    fun clear(@Suppress("UNUSED_PARAMETER") reason: String = "") {
        runCatching { dynamics?.release() }
        dynamics = null
        limiterOn = false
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
            }.getOrDefault(false)
            if (ok) return true
            clear()
        }
        return createBuiltin(sid)
    }

    private fun createBuiltin(sid: Int): Boolean {
        if (sid <= 0) return false
        // null cfg → engine default configuration; binds to this session.
        val dpp = runCatching { DynamicsProcessing(0, sid, null) }.getOrElse {
            return false
        }
        val setEn = dpp.setEnabled(true)
        if (setEn != AudioEffect.SUCCESS) {
            dpp.release()
            return false
        }
        dynamics = dpp
        limiterOn = pendingLimiter
        runCatching {
            dpp.setInputGainAllChannelsTo(pendingBoostDb.coerceIn(-24f, 24f))
            if (pendingLimiter) {
                dpp.setLimiterAllChannelsTo(buildLimiter())
            }
        }
        return true
    }
}
