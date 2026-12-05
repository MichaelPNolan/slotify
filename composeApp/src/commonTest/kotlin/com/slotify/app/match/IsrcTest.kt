package com.slotify.app.match

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * Regression guard for the ISRC validation contract (#217).
 * `pickTrackIsrc` / `ResolvedSource` removed in S5 — Matcher uses
 * `validateIsrc` directly on remote/local ISRCs; only validation remains here.
 */
class IsrcTest {

    // ── validateIsrc ────────────────────────────────────────────────

    @Test fun validateIsrc_acceptsCanonical() {
        assertEquals("USRC12500400", validateIsrc("USRC12500400"))
    }

    @Test fun validateIsrc_trimsAndUppercases() {
        assertEquals("USSM12203074", validateIsrc("  ussm12203074 "))
    }

    @Test fun validateIsrc_rejectsMalformed() {
        assertNull(validateIsrc(null))
        assertNull(validateIsrc(""))
        assertNull(validateIsrc("not-an-isrc"))
        assertNull(validateIsrc("US-SM1-22-03074"))      // hyphenated form not accepted
        assertNull(validateIsrc("USSM1220307"))          // too short (6 digits)
        assertNull(validateIsrc("USSM122030745"))        // too long (8 digits)
        assertNull(validateIsrc("1USM12203074"))         // country must be 2 letters
    }
}
