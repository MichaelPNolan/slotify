package com.slotify.app.match

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * #404 — `normalizeStr` must be Unicode-aware and byte-aligned with desktop's
 * (`sync-providers/confidence-scoring.js`, parachord#943). Lives in commonTest so
 * it runs on BOTH the JVM (Android) and Kotlin/Native (iOS simulator): the port
 * leans on `\p{L}` / `\p{N}` / `\p{M}` regex classes and a per-platform NFKD,
 * and only running on both proves they agree.
 *
 * The first block is desktop's own test vectors (tests/resolver/confidence-scoring.test.js),
 * so both clients check the same outputs.
 *
 * scoreConfidence / selectBestMatch removed in S5 — Matcher owns scoring.
 */
class NormalizeStrTest {

    // ── desktop's vectors ──────────────────────────────────────────────

    @Test fun japaneseIsPreserved() = assertEquals("動物寓意譚", normalizeStr("動物寓意譚"))
    @Test fun cyrillicIsPreservedAndLowercasedWithSpacesStripped() = assertEquals("влунномсиянии", normalizeStr("В лунном сиянии"))
    @Test fun umlautFoldsToBaseLetter() = assertEquals("osterreich", normalizeStr("österreich"))
    @Test fun digitsAreKept() = assertEquals("99luftballons", normalizeStr("99 Luftballons"))
    @Test fun nullIsEmpty() = assertEquals("", normalizeStr(null))
    @Test fun emptyIsEmpty() = assertEquals("", normalizeStr(""))

    // ── behaviour the fix is for ───────────────────────────────────────

    @Test fun accentedLatinFoldsInsteadOfLosingLetters() {
        // Pre-#404: "beyonc" / "bjrk" — the accented letter was deleted.
        assertEquals("beyonce", normalizeStr("Beyoncé"))
        assertEquals("bjork", normalizeStr("Björk"))
        assertEquals("sigurros", normalizeStr("Sigur Rós"))
    }

    @Test fun asciiOutputIsUnchanged() {
        // The common case must not move, or every cached comparison shifts.
        assertEquals("comeasyouarefeatdavegrohlremaster", normalizeStr("Come As You Are (feat. Dave Grohl) [Remaster]"))
        assertEquals("helloworld", normalizeStr("Hello, World!"))
    }

    @Test fun arabicIsPreserved() = assertEquals("فيروز", normalizeStr("فيروز"))

    @Test fun hangulDecomposesToJamo_exactlyLikeDesktop() {
        // NFKD splits each Hangul syllable into its conjoining jamo (방 → ᄇ ᅡ ᆼ).
        // Jamo are \p{L}, not marks, so they're KEPT: the result renders the same
        // as the input but is 14 code points, not 5. Desktop's normalize('NFKD')
        // does exactly this, so it's byte-alignment, not a bug — and matching
        // still works because both sides of a comparison are normalized the same
        // way. Expected code points computed independently (Python unicodedata).
        val expected = "방탄소년단"
        assertEquals(expected, normalizeStr("방탄소년단"))
    }

    @Test fun otherNumberCategoryIsKept() {
        // \p{No}: desktop's \p{N} keeps it. Guards the Kotlin/Native workaround —
        // N is spelled Nd+Nl+No there because Native rejects \p{N}; dropping the
        // No arm would silently delete this character on both platforms.
        assertEquals("௰", normalizeStr("௰")) // TAMIL NUMBER TEN (No, no decomposition)
    }

    @Test fun nfkdFoldsCompatibilityForms() {
        // Fullwidth Latin (common in Japanese catalog metadata) folds to ASCII,
        // matching what desktop's .normalize('NFKD') produces.
        assertEquals("abc123", normalizeStr("ＡＢＣ１２３"))
    }

    // ── punctuation-only input normalizes to empty ─────────────────────

    @Test fun punctuationOnlyNormalizesToEmpty() {
        assertEquals("", normalizeStr("!!!"))
        assertEquals("", normalizeStr("???"))
    }
}
