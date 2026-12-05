package com.slotify.app.platform

/**
 * Unicode NFKD normalization — shared text-matching primitive.
 * Both targets are JVM; single implementation (was android/desktop twins).
 */
fun nfkd(input: String): String =
    java.text.Normalizer.normalize(input, java.text.Normalizer.Form.NFKD)
