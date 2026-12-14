package com.slotify.app.loudness

import com.slotify.app.data.AppSettings
import kotlin.math.abs
import kotlin.math.pow

// ── Limiter / meter constants (shared Android DynamicsProcessing + VLC) ──

/** Platform DSP (Android DynamicsProcessing / VLC gain+compressor) — default. */
const val DYNAMICS_ENGINE_PLATFORM = "PLATFORM"

/** Optional Rust chain (`slotify-dynamic-processor` via VLC filter on desktop). */
const val DYNAMICS_ENGINE_RUST = "RUST"

/** Limiter stage constants (Android DynamicsProcessing; mirrored on VLC). */
const val LIMITER_RATIO = 1.5f
const val LIMITER_ATTACK_MS = 5f
const val LIMITER_RELEASE_MS = 50f
const val LIMITER_POST_GAIN_DB = -3f

/**
 * Full scale of the volume-row reduction bar: this much gain reduction fills it.
 * 3dB pegged on any real material; 12dB leaves headroom so moderate GR is readable.
 */
const val REDUCTION_METER_FULL_DB = 12f

/**
 * Gain reduction (dB) a [ratio] compressor applies to a peak past [thresholdDb]:
 * the overage is pulled down at [ratio]:1, so attenuation = overage × (1 − 1/ratio).
 * 0 at or below the threshold.
 */
fun gainReductionDb(peakDb: Float, thresholdDb: Float, ratio: Float): Float {
    val over = peakDb - thresholdDb
    return if (over <= 0f) 0f else over * (1f - 1f / ratio)
}

/**
 * What the loudness-balance path is doing to the current track’s audio —
 * shown beside the volume slider. **Not** master [setVolume] (app output 0–1).
 *
 * [balanceOff] — Settings → Loudness balance is disabled (nothing is applied).
 * [boostDb] may be negative (Custom cut); positive is makeup boost.
 * [thresholdDb] — limiter ceiling shown with “Limiting” (dBFS, ≤ 0).
 * [chip0_99] — stored 0–99 chip when the current track has been analysed.
 */
data class LoudnessBar(
    val boostDb: Float = 0f,
    val limiting: Boolean = false,
    val thresholdDb: Float = 0f,
    val balanceOff: Boolean = false,
    val chip0_99: Int? = null,
    /** Session prefix on the volume row: `"Radio"` / `"MetaPlay"` / null. */
    val sessionLabel: String? = null,
) {
    val label: String
        get() {
            val core = when {
                balanceOff -> "Balance off"
                boostDb > 0.05f && limiting ->
                    "Boost +${fmt(boostDb)} · Limiting ${fmtSigned(thresholdDb)} dB"
                boostDb > 0.05f -> "Boost +${fmt(boostDb)} dB"
                boostDb < -0.05f && limiting ->
                    "Cut −${fmt(-boostDb)} · Limiting ${fmtSigned(thresholdDb)} dB"
                boostDb < -0.05f -> "Cut −${fmt(-boostDb)} dB"
                limiting -> "Limiting ${fmtSigned(thresholdDb)} dB"
                else -> "Neutral"
            }
            val parts = listOfNotNull(
                sessionLabel,
                core,
            )
            return parts.joinToString(" · ")
        }

    companion object {
        /** 12 → "12.0"; 3.5 → "3.5" (no Locale/String.format in common). */
        internal fun fmt(db: Float): String {
            var whole = db.toInt()
            var tenths = (((db - whole) * 10f) + 0.5f).toInt()
            if (tenths >= 10) {
                whole += 1
                tenths = 0
            }
            return "$whole.$tenths"
        }

        /** Signed variant for thresholds: −1 → "−1.0", 0 → "0.0". */
        internal fun fmtSigned(db: Float): String =
            if (db < 0f) "−${fmt(-db)}" else fmt(db)
    }
}

// ── Routing: track + mean + settings → boost / limiter plan ──

/**
 * Pure decision for one path: makeup boost, limiter on/off, threshold, and
 * the volume-row [LoudnessBar]. Platform players only *apply* this plan
 * ([DynamicBalancingAndroid] / [DynamicBalancingLinux]).
 *
 * Master app volume (`setVolume` 0–1) is **not** part of this plan.
 */
data class CorrectionPlan(
    val boostDb: Float,
    val enableLimiter: Boolean,
    val limiterThresholdDb: Float,
    val bar: LoudnessBar,
) {
    val isNeutral: Boolean
        get() = abs(boostDb) <= 0.01f && !enableLimiter

    companion object {
        fun neutral(
            balanceOff: Boolean = false,
            chip0_99: Int? = null,
            sessionLabel: String? = null,
        ): CorrectionPlan = CorrectionPlan(
            boostDb = 0f,
            enableLimiter = false,
            limiterThresholdDb = 0f,
            bar = LoudnessBar(
                balanceOff = balanceOff,
                chip0_99 = chip0_99,
                sessionLabel = sessionLabel,
            ),
        )
    }
}

/**
 * Compute the correction for [path] from stored analysis + playlist/session mean.
 *
 * Recommended → boost-only clamp toward mean; Bypass → neutral; Custom → user dB.
 * Limiter when loud vs mean **or** when boosting (makeup needs a ceiling).
 *
 * @param meanLufs playlist or session mean (null → Recommended boost is 0)
 * @param sessionLabel Radio/MetaPlay prefix on the bar (null → no session mean)
 * @param supported platform can balance (Android API 28+ / desktop always)
 * @param balanceEnabled Settings → Loudness balance
 * @param showChips Settings → show 0–99 chips on the bar
 * @param track stored analysis for this path (null → neutral, brief gap)
 */
fun computeCorrectionPlan(
    path: String,
    track: TrackLoudness?,
    meanLufs: Double?,
    sessionLabel: String?,
    supported: Boolean,
    balanceEnabled: Boolean,
    showChips: Boolean,
    maxBoostDb: Float,
    defaultThresholdDb: Float,
    resolveChip: (String) -> Int? = { null },
): CorrectionPlan {
    fun chip(): Int? = if (showChips) track?.chip0_99 ?: resolveChip(path) else null

    if (!supported) {
        return CorrectionPlan.neutral(chip0_99 = chip(), sessionLabel = sessionLabel)
    }
    if (!balanceEnabled) {
        // Still playing a song — make it obvious why Custom did nothing.
        return CorrectionPlan.neutral(
            balanceOff = true,
            chip0_99 = chip(),
            sessionLabel = sessionLabel,
        )
    }
    if (track == null) {
        // No chip stored → neutral. Up Next lookahead fills the window briefly.
        return CorrectionPlan.neutral(chip0_99 = chip(), sessionLabel = sessionLabel)
    }
    if (track.correction == CorrectionMode.BYPASS) {
        return CorrectionPlan.neutral(chip0_99 = chip(), sessionLabel = sessionLabel)
    }

    val boost = when (track.correction) {
        CorrectionMode.RECOMMENDED ->
            recommendedBoostDb(
                track.integratedLufs,
                meanLufs,
                maxBoostDb.toDouble(),
            ).toFloat()
        CorrectionMode.BYPASS -> 0f
        CorrectionMode.CUSTOM -> track.customGainDb.toFloat()
    }

    // Loud side: integrated above the playlist mean → arm the limiter (no cut).
    // Custom always arms it. Boost also arms it so makeup has a ceiling.
    val loud = meanLufs != null && track.integratedLufs > meanLufs
    val limiting = when (track.correction) {
        CorrectionMode.CUSTOM -> true
        CorrectionMode.BYPASS -> false
        CorrectionMode.RECOMMENDED -> loud || boost > 0.01f
    }
    // Boost path defaults to −1 dBFS ceiling when Settings is still full-scale (0).
    val threshold = when (track.correction) {
        CorrectionMode.CUSTOM -> track.customLimitThresholdDb.toFloat()
        else -> {
            val configured = defaultThresholdDb.coerceIn(-24f, 0f)
            if (boost > 0.01f && configured >= -0.01f) -1f else configured
        }
    }

    return CorrectionPlan(
        boostDb = boost,
        enableLimiter = limiting,
        limiterThresholdDb = threshold,
        bar = LoudnessBar(
            boostDb = boost,
            limiting = limiting,
            thresholdDb = threshold,
            chip0_99 = chip(),
            sessionLabel = sessionLabel,
        ),
    )
}

/** Convenience overload from [AppSettings] + resolved chip. */
fun computeCorrectionPlan(
    path: String,
    track: TrackLoudness?,
    meanLufs: Double?,
    sessionLabel: String?,
    supported: Boolean,
    settings: AppSettings,
    resolveChip: (String) -> Int? = { null },
): CorrectionPlan = computeCorrectionPlan(
    path = path,
    track = track,
    meanLufs = meanLufs,
    sessionLabel = sessionLabel,
    supported = supported,
    balanceEnabled = settings.loudnessBalance,
    showChips = settings.showLoudnessChips,
    maxBoostDb = settings.loudnessMaxBoostDb,
    defaultThresholdDb = settings.loudnessDefaultThresholdDb,
    resolveChip = resolveChip,
)

// ── VLC filter mapping (pure — applied on desktop via DynamicBalancingLinux) ──

/**
 * Shared loudness-dynamics contract: maps correction numbers onto VLC’s
 * closest audio filters for desktop. Android runs native `DynamicsProcessing`
 * (see [DynamicBalancingAndroid] / docs on the Android side).
 *
 * Chain order matches Android: **gain first, then compressor** (`gain:compressor`).
 * VLC `compressor-makeup-gain` is 0…24 only — signed makeup stays on `gain`.
 *
 * **Attach reality (2026-11-30):** media `:compressor-*` options do **not**
 * reach the filter. Desktop attaches via [DynamicBalancingLinux] — `var_SetChecked`
 * on the media-player object. `var_Set*` takes `vlc_value_t` **by value**;
 * passing a pointer segfaults. Proven in `VlcDynamicsAttachTest`.
 */

/** `gain:compressor` / `gain` / `compressor` / empty — one audio-filter string. */
fun vlcDynamicsFilterChain(
    boostDb: Float,
    enableLimiter: Boolean,
): String {
    val needGain = abs(boostDb.coerceIn(-24f, 24f)) > 0.01f
    return when {
        needGain && enableLimiter -> "gain:compressor"
        needGain -> "gain"
        enableLimiter -> "compressor"
        else -> ""
    }
}

/** VLC option list for [boostDb] + optional limiter — empty when neutral. */
fun vlcDynamicsMediaOptions(
    boostDb: Float,
    enableLimiter: Boolean,
    limiterThresholdDb: Float,
): List<String> {
    val boost = boostDb.coerceIn(-24f, 24f)
    val needGain = abs(boost) > 0.01f
    if (!needGain && !enableLimiter) return emptyList()

    val chain = vlcDynamicsFilterChain(boost, enableLimiter)
    val options = mutableListOf(":audio-filter=$chain")
    if (needGain) {
        options += ":gain-value=${10f.pow(boost / 20f)}"
    }
    if (enableLimiter) {
        val thr = limiterThresholdDb.coerceIn(-24f, 0f)
        options += ":compressor-threshold=$thr"
        options += ":compressor-ratio=$LIMITER_RATIO"
        options += ":compressor-attack=$LIMITER_ATTACK_MS"
        options += ":compressor-release=$LIMITER_RELEASE_MS"
        options += ":compressor-rms-peak=1"
        options += ":compressor-knee=1"
        options += ":compressor-makeup-gain=0"
    }
    return options
}

/** One-line Settings status for desktop VLC (mirrors Android `SlotifyDyn` shape). */
fun vlcDynamicsStatus(
    boostDb: Float,
    enableLimiter: Boolean,
    limiterThresholdDb: Float,
): String {
    val boost = boostDb.coerceIn(-24f, 24f)
    if (abs(boost) <= 0.01f && !enableLimiter) {
        return "Desktop: correction neutral"
    }
    val thr = limiterThresholdDb.coerceIn(-24f, 0f)
    return buildString {
        append("Desktop VLC dynamics")
        if (abs(boost) > 0.01f) {
            append(" makeup=${boost}dB")
        }
        if (enableLimiter) {
            append(" limit thr=${thr}dB ratio=$LIMITER_RATIO")
            append(" atk=${LIMITER_ATTACK_MS}ms rel=${LIMITER_RELEASE_MS}ms")
            append(" post=${LIMITER_POST_GAIN_DB}dB")
        }
    }
}

// ── Optional Rust dynamics (slotify-dynamic-processor) on desktop VLC ──

/** True when settings ask for the Rust engine (desktop host only for now). */
fun usesRustDynamics(engine: String): Boolean =
    engine.equals(DYNAMICS_ENGINE_RUST, ignoreCase = true)

/** VLC filter chain for the Rust engine — empty when the plan is neutral. */
fun vlcRustDynamicsFilterChain(
    boostDb: Float,
    enableLimiter: Boolean,
): String {
    val need = abs(boostDb.coerceIn(-24f, 24f)) > 0.01f || enableLimiter
    return if (need) RUST_DYNAMICS_FILTER else ""
}

/** VLC media options for RUST engine (filter name only; params go via C ABI). */
fun vlcRustDynamicsMediaOptions(
    boostDb: Float,
    enableLimiter: Boolean,
    limiterThresholdDb: Float,
): List<String> {
    val chain = vlcRustDynamicsFilterChain(boostDb, enableLimiter)
    if (chain.isEmpty()) return emptyList()
    return listOf(":audio-filter=$chain")
}

/** Settings/status line for the Rust desktop path. */
fun vlcRustDynamicsStatus(
    boostDb: Float,
    enableLimiter: Boolean,
    limiterThresholdDb: Float,
    pluginAvailable: Boolean,
): String {
    if (!pluginAvailable) {
        return "Rust dynamics: plugin not found (make -C …/vlc && make install)"
    }
    val boost = boostDb.coerceIn(-24f, 24f)
    if (abs(boost) <= 0.01f && !enableLimiter) {
        return "Desktop Rust dynamics: neutral"
    }
    val thr = limiterThresholdDb.coerceIn(-24f, 0f)
    return buildString {
        append("Desktop Rust dynamics")
        if (abs(boost) > 0.01f) append(" makeup=${boost}dB")
        if (enableLimiter) append(" limit thr=${thr}dB")
    }
}

/** VLC module shortcut for the Rust audio filter. */
const val RUST_DYNAMICS_FILTER = "slotify_dynamics"

// ── Volume-row UX helpers ──

/**
 * Playlist the volume-row Analyse action should target: the **open detail**
 * first (what the user is looking at), else the last **played** playlist.
 * Never analyse playback-active while another playlist is open on screen.
 */
fun loudnessTargetPlaylistId(
    openDetailPlaylistId: String?,
    activePlaybackPlaylistId: String?,
): String? = openDetailPlaylistId ?: activePlaybackPlaylistId

/**
 * True when the volume row’s right-hand slot should be the
 * “Analyse loudness” button instead of Neutral/Boost/Limiting text.
 *
 * Playing → remedy text; paused / not playing → the button (when balance is
 * supported and there is an **analysable source**: open/active playlist **or**
 * a live non-playlist session — album / artist / library).
 */
fun showLoudnessAnalyseButton(
    isPlaying: Boolean,
    hasAnalysableSource: Boolean,
    loudnessSupported: Boolean,
): Boolean =
    loudnessSupported && hasAnalysableSource && !isPlaying
