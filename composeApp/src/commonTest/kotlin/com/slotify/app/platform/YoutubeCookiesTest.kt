package com.slotify.app.platform

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.assertEquals

class YoutubeCookiesTest {

    @Test
    fun netscapeHeaderAccepted() {
        val body = """
            # Netscape HTTP Cookie File
            .youtube.com	TRUE	/	TRUE	0	CONSENT	YES
        """.trimIndent()
        assertTrue(looksLikeNetscapeCookies(body))
    }

    @Test
    fun tabSeparatedWithoutHeaderAccepted() {
        val body = ".youtube.com\tTRUE\t/\tTRUE\t0\tSID\tabc"
        assertTrue(looksLikeNetscapeCookies(body))
    }

    @Test
    fun htmlLoginPageRejected() {
        val body = "<html><body>Sign in to Google</body></html>"
        assertFalse(looksLikeNetscapeCookies(body))
    }

    @Test
    fun emptyRejected() {
        assertFalse(looksLikeNetscapeCookies("   \n  "))
    }

    @Test
    fun authFailureWithoutCookiesMentionsSettings() {
        val msg = youtubeAuthFailureMessage(hasCookies = false)
        assertTrue(msg.contains("Settings"))
        assertTrue(msg.contains("YouTube cookies"))
        assertFalse(msg.contains("CONSENT=")) // no cookie values
    }

    @Test
    fun authFailureWithCookiesSuggestsRefresh() {
        val msg = youtubeAuthFailureMessage(hasCookies = true)
        assertTrue(msg.contains("expired", ignoreCase = true) || msg.contains("refresh", ignoreCase = true) || msg.contains("sign in", ignoreCase = true))
        assertFalse(msg.contains("/secrets/"))
    }

    @Test
    fun detectsBotCheckPhrases() {
        assertTrue(isYoutubeAuthFailure("ERROR: [youtube] abc: Sign in to confirm you're not a bot."))
        assertTrue(isYoutubeAuthFailure("Use --cookies-from-browser or --cookies for the authentication."))
        assertFalse(isYoutubeAuthFailure("HTTP Error 403: Forbidden"))
    }

    @Test
    fun detectsPageReloadPlayabilityFailure() {
        assertTrue(
            isYoutubePageReloadFailure(
                "DownloadError: ERROR: [youtube] abc: The page needs to be reloaded.",
            ),
        )
        assertTrue(isYoutubePageReloadFailure("The page needs to be reloaded: Download error"))
        assertFalse(isYoutubePageReloadFailure("Requested format is not available"))
        assertFalse(isYoutubePageReloadFailure(""))
    }

    @Test
    fun pageReloadMessageMentionsRetryAndCookiesSettings() {
        val without = youtubePageReloadMessage(hasCookies = false)
        assertTrue(without.contains("reloaded", ignoreCase = true))
        assertTrue(without.contains("Settings"))
        assertTrue(without.contains("YouTube cookies", ignoreCase = true))
        val with = youtubePageReloadMessage(hasCookies = true)
        assertTrue(with.contains("YouTube cookies", ignoreCase = true))
        assertFalse(with.contains("/secrets/"))
    }

    @Test
    fun statusLabelNeverIncludesPathOrContents() {
        // Without a configured file (desktop CI / clean env), label is fixed.
        val label = youtubeCookiesStatusLabel()
        assertTrue(label == "Not configured" || label.startsWith("Configured"))
        assertFalse(label.contains("CONSENT"))
        assertFalse(label.contains("SID="))
    }

    @Test
    fun parsesCookieManagerHeaderAndFormatsValidNetscape() {
        val yt = parseCookieManagerHeader(
            domain = "youtube.com",
            header = "VISITOR_INFO1_LIVE=abc123==; YSC=xyz789; SOCS=CAISNQgDEitib3F; empty=; malformed",
        )
        val mobileYt = parseCookieManagerHeader(
            domain = ".youtube.com",
            header = "YSC=xyz789; PREF=f6=400",
        )
        val netscape = formatNetscapeCookies(yt + mobileYt)
        assertTrue(looksLikeNetscapeCookies(netscape))
        assertTrue(netscape.contains(".youtube.com\tTRUE\t/\tTRUE\t0\tVISITOR_INFO1_LIVE\tabc123=="))
        assertTrue(netscape.contains(".youtube.com\tTRUE\t/\tTRUE\t0\tPREF\tf6=400"))
        assertFalse(netscape.contains("empty="))
        // Deduplication keeps one YSC row.
        assertEquals(1, netscape.lines().count { it.contains("\tYSC\t") })

        val summary = summarizeNetscapeCookies(netscape)
        assertEquals(4, summary.totalCount)
        assertTrue(summary.hasYoutubeDomainCookie)
        assertFalse(summary.hasYoutubeAccountAuth)
    }

    @Test
    fun summarizeDetectsSignedInAccountCookiesWithoutLeakingValues() {
        val google = parseCookieManagerHeader(
            domain = "google.com",
            header = "SAPISID=secret_sapisid_val; HSID=hsid_val",
        )
        val netscape = formatNetscapeCookies(google)
        val summary = summarizeNetscapeCookies(netscape)
        assertEquals(2, summary.totalCount)
        assertTrue(summary.hasYoutubeAccountAuth)
    }

    @Test
    fun detectsActionableCookieErrorMessages() {
        assertTrue(isYoutubeCookieActionableMessage(youtubeAuthFailureMessage(false)))
        assertTrue(isYoutubeCookieActionableMessage(youtubePageReloadMessage(true)))
        assertFalse(isYoutubeCookieActionableMessage("Downloading… 45%"))
        assertFalse(isYoutubeCookieActionableMessage(null))
    }
}
