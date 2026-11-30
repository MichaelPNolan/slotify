package com.slotify.app.state

import kotlin.math.abs
import kotlin.math.pow

/**
 * Shared loudness-dynamics contract: documents what Android actually runs and
 * maps the same numbers onto VLC’s closest audio filters for desktop.
 *
 * ## Android `DynamicsProcessing` (API 28+, null cfg) — exact behaviour
 *
 * Engine stage order (AOSP diagram, per channel):
 *
 * ```
 * inputGain → PreEQ → MBC → PostEQ → Limiter → output
 * ```
 *
 * Slotify only writes **inputGain** (makeup) and **Limiter**. Null-cfg defaults:
 * PreEQ/PostEQ gains 0 dB, MBC ratio 1:1 (transparent). Effective path:
 *
 * 1. **Makeup / threshold calc (AppState)** — Recommended:
 *    `boost = clamp(meanLufs − trackLufs, 0, maxBoost)` (dB, ≥ 0).
 *    Custom: user dB (−12…+24). Bypass: 0.
 * 2. **Makeup gain** — `setInputGainAllChannelsTo(boost)` (−24…+24 dB), **before**
 *    the limiter so quiet peaks are raised, then caught.
 * 3. **Limiter threshold** — Custom uses per-track `customLimitThresholdDb`;
 *    otherwise Settings `loudnessDefaultThresholdDb` coerced to **−24…0 dBFS**
 *    (boost path uses −1 dBFS when Settings is still 0 — peak headroom).
 * 4. **Compression ratio** — [LIMITER_RATIO] **1.5:1** (soft; not brick-wall).
 * 5. **Attack / release** — [LIMITER_ATTACK_MS] **5 ms** / [LIMITER_RELEASE_MS] **50 ms**.
 * 6. **Limiter ceiling** — stage applies GR at [threshold] toward 0 dBFS, then
 *    **[LIMITER_POST_GAIN_DB] −3 dB** postGain. Practical ceiling ≈ threshold − 3 dB
 *    once limited (headroom so makeup + single peaks do not clip).
 *
 * Created as `DynamicsProcessing(0, sid, null)` — never a hand-built Config.
 *
 * ## VLC mapping (desktop)
 *
 * | Android stage | VLC filter | Options |
 * |---------------|------------|---------|
 * | inputGain (signed dB) | `gain` | `gain-value = 10^(dB/20)` |
 * | Limiter | `compressor` | threshold / ratio / attack / release from shared constants |
 *
 * Chain order matches Android: **gain first, then compressor** (`gain:compressor`).
 * VLC `compressor-makeup-gain` is 0…24 only and runs with the GR stage — signed
 * makeup stays on `gain` so Android’s pre-limiter boost is preserved.
 *
 * Limiter close-match knobs: `compressor-rms-peak=1` (peak detect), knee = 1 dB
 * (VLC minimum — Android limiter has no separate knee), makeup 0 on the
 * compressor (makeup already on `gain`).
 *
 * **Attach reality (2026-11-30):** media `:compressor-*` options do **not**
 * reach the filter. Desktop attaches via `VlcDynamicsVars` — `var_SetChecked`
 * on the media-player object (same path `libvlc_media_player_set_equalizer`
 * uses for `audio-filter`). `var_Set*` takes `vlc_value_t` **by value**;
 * passing a pointer segfaults. Proven in `VlcDynamicsAttachTest`:
 * `gain multiplier sets to 2.00x` + `compressor successfully initialized`.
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
        // VLC clamps threshold to −30..0 — our −24..0 is inside that.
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
