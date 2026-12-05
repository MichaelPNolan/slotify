// Ported from Parachord (MIT License), © Jason Herskowitz.
// https://github.com/Parachord/parachord-mobile — app/.../auth/OAuthManager.kt
// (generateCodeVerifier / generateCodeChallenge / generateOAuthState, L541–574)
// Adaptations for Slotify: single commonMain JVM implementation (both targets
// are JVM; java.util.Base64 is API 26+ / desktop-safe — no android.util.Base64).

package com.slotify.app.spotify

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/**
 * BASE64URL(SHA-256(input)) without `=` padding — the RFC 7636 S256
 * code_challenge transformation. Test vector (RFC 7636 Appendix B):
 * `dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk` →
 * `E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM`.
 */
fun pkceSha256Base64Url(input: String): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
    return Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
}

/** Random URL-safe Base64 (no padding) of roughly [length] chars — RFC 7636 code_verifier / OAuth state. */
fun pkceRandomVerifier(length: Int): String {
    // 4 base64 chars encode 3 bytes; over-provision then trim to [length].
    val bytes = ByteArray((length * 3 + 3) / 4)
    SecureRandom().nextBytes(bytes)
    return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes).take(length)
}
