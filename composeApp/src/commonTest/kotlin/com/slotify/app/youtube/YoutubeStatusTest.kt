package com.slotify.app.youtube

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class YoutubeStatusTest {

    @Test
    fun batchStoppedDoesNotBlockManualDownload() {
        assertFalse(youtubeStatusBlocksDownload(null))
        assertFalse(youtubeStatusBlocksDownload("Batch stopped"))
        assertFalse(youtubeStatusBlocksDownload("Batch done — 3 fetched"))
        assertFalse(youtubeStatusBlocksDownload("Done — added to playlist"))
        assertFalse(youtubeStatusBlocksDownload("Download failed: oops"))
        assertTrue(youtubeStatusBlocksDownload("Batch 3/10: download “x” (90%)…"))
        assertTrue(youtubeStatusBlocksDownload("Starting download…"))
        assertTrue(youtubeStatusBlocksDownload("Indexing new file…"))
    }

    @Test
    fun batchStoppedIsClearableWhenFindOpens() {
        assertTrue(youtubeStatusClearableWhenIdle("Batch stopped"))
        assertTrue(youtubeStatusClearableWhenIdle("Done — added to library"))
        assertFalse(youtubeStatusClearableWhenIdle("Download failed: oops"))
        assertTrue(youtubeStatusClearableWhenIdle("Batch 3/10: download “x” (90%)…").not())
        assertFalse(youtubeStatusClearableWhenIdle("HTTP 403"))
    }

    @Test
    fun formatUnavailableTriggersFallbackList() {
        assertTrue(
            isYtDlpFormatUnavailable(
                "ERROR: [youtube] abc: Requested format is not available. Use --list-formats",
            ),
        )
        assertTrue(
            isYtDlpFormatUnavailable(
                "DownloadError: ERROR: [youtube] … requested format not available",
            ),
        )
        assertFalse(isYtDlpFormatUnavailable("HTTP Error 403: Forbidden"))
        assertFalse(isYtDlpFormatUnavailable(null))
    }

    @Test
    fun formatAttemptsPreferAudioThenAnyStream() {
        assertEquals(
            listOf("251/140/bestaudio/best", "bestaudio/best", "best"),
            YT_DLP_FORMAT_ATTEMPTS,
        )
        // Must end with a selector that matches nearly every YouTube video.
        assertEquals("best", YT_DLP_FORMAT_ATTEMPTS.last())
    }
}
