// Ported from Parachord (MIT License), © Jason Herskowitz.
// https://github.com/Parachord/parachord-mobile — shared/resolver/ResolverModels.kt
// Adapted for Slotify: package rename, nfkd indirection.
// Scoring/selectBestMatch/pickTrackIsrc removed in S5 — Matcher owns scoring;
// only normalizeStr + validateIsrc remain in production use.

package com.slotify.app.match

import com.slotify.app.platform.nfkd

/**
 * Unicode letters + numbers as a regex class body.
 *
 * `\p{N}` is spelled out as `\p{Nd}\p{Nl}\p{No}` for engine portability; N is by
 * definition the union of Nd ∪ Nl ∪ No, so the match set is identical.
 */
internal const val LETTER_OR_NUMBER_CLASS = "\\p{L}\\p{Nd}\\p{Nl}\\p{No}"

private val COMBINING_MARKS = Regex("\\p{M}")
private val NOT_LETTER_OR_DIGIT = Regex("[^$LETTER_OR_NUMBER_CLASS]")

/**
 * Normalize a string for comparison:
 * lowercase → NFKD → strip combining marks (\p{M}) → keep only \p{L}\p{N}.
 * Unicode-aware: accented letters fold ("Beyoncé" → "beyonce") and non-Latin
 * scripts are preserved instead of being deleted.
 */
fun normalizeStr(s: String?): String {
    if (s.isNullOrEmpty()) return ""
    return nfkd(s.lowercase())
        .replace(COMBINING_MARKS, "")
        .replace(NOT_LETTER_OR_DIGIT, "")
}

// ── ISRC capture / walk ─────────────────────────────────────────────

/** Canonical ISRC: 2-letter country, 3-char alphanumeric registrant, 7 digits. */
private val ISRC_REGEX = Regex("^[A-Z]{2}[A-Z0-9]{3}[0-9]{7}$")

/**
 * Normalize + validate a raw ISRC: trim, uppercase, require canonical shape.
 * Returns null for malformed/blank input.
 */
fun validateIsrc(raw: String?): String? =
    raw?.trim()?.uppercase()?.takeIf { ISRC_REGEX.matches(it) }
