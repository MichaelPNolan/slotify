package com.slotify.app.metadata

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MetadataSourcesTest {

    @Test
    fun catalogIncludesFanartAndListenBrainz() {
        val ids = MetadataSource.entries.map { it.id }
        assertTrue("fanarttv" in ids)
        assertTrue("listenbrainz" in ids)
        assertTrue("thaimus" in ids)
        assertTrue("musicbrainz" in ids)
    }

    @Test
    fun mergeAppendsNewCatalogRowsAndDropsUnknown() {
        val stored = listOf(
            MetadataSourceState(id = "musicbrainz", enabled = false, priority = 0, status = "OK"),
            MetadataSourceState(id = "ghost-source", enabled = true, priority = 1),
        )
        val merged = mergeMetadataSourceStates(stored)
        assertTrue(merged.none { it.id == "ghost-source" })
        val mb = merged.first { it.id == "musicbrainz" }
        assertFalse(mb.enabled)
        assertTrue(merged.any { it.id == "fanarttv" })
        // Catalog order: priority defaults follow enum order for new rows.
        assertEquals(MetadataSource.entries.map { it.id }, merged.map { it.id })
    }

    @Test
    fun enabledOrderRespectsPriorityThenId() {
        val states = listOf(
            MetadataSourceState(id = "deezer", enabled = true, priority = 2),
            MetadataSourceState(id = "musicbrainz", enabled = true, priority = 1),
            MetadataSourceState(id = "itunes", enabled = false, priority = 0),
            MetadataSourceState(id = "lrclib", enabled = true, priority = 1),
        )
        val order = enabledSourcesInPriorityOrder(states).map { it.id }
        assertEquals(listOf("lrclib", "musicbrainz", "deezer"), order)
    }

    @Test
    fun requiredKeyStatusWhenMissing() {
        assertEquals("Needs API key", statusForSource(MetadataSource.LASTFM, hasKey = false))
        assertEquals("OK", statusForSource(MetadataSource.LASTFM, hasKey = true))
        assertEquals("OK", statusForSource(MetadataSource.MUSICBRAINZ, hasKey = false))
        assertEquals(
            "Needs API key",
            statusForSource(MetadataSource.FANARTTV, hasKey = false),
        )
    }

    @Test
    fun refreshKeepsTransportErrorUntilCleared() {
        val states = listOf(
            MetadataSourceState(id = "musicbrainz", enabled = true, priority = 0, status = "HTTP 500", lastError = "HTTP 500"),
            MetadataSourceState(id = "lastfm", enabled = true, priority = 1, status = "Needs API key"),
        )
        val refreshed = refreshMetadataSourceStatuses(
            states,
            lastfmKey = "k",
            discogsToken = "",
            thaimusKey = "",
            nowEpochMs = 10L,
        )
        // Keyless source still shows last transport error (status was not OK base with error cleared).
        // lastfm now has key → OK (no lastError on that row).
        assertEquals("HTTP 500", refreshed.first { it.id == "musicbrainz" }.status)
        assertEquals("OK", refreshed.first { it.id == "lastfm" }.status)
    }

    @Test
    fun withSourceStatusRecordsError() {
        val states = defaultMetadataSourceStates()
        val next = withSourceStatus(states, "musicbrainz", "HTTP 503", nowEpochMs = 1L, isError = true)
        val row = next.first { it.id == "musicbrainz" }
        assertEquals("HTTP 503", row.status)
        assertEquals("HTTP 503", row.lastError)
    }
}
