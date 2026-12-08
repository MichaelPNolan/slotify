package com.slotify.app.metadata

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TagSeedRuleTest {

    @Test
    fun tagsMaySeedOnlyWhenJsonHasNoUsableArtist() {
        // First download / import — no JSON yet.
        assertTrue(canSeedArtistFromTags(null))
        assertTrue(canSeedArtistFromTags(""))
        assertTrue(canSeedArtistFromTags("   "))
        assertTrue(canSeedArtistFromTags("Unknown artist"))
        assertTrue(canSeedArtistFromTags("unknown artist"))
    }

    @Test
    fun tagsNeverOverwriteStoredOrManualArtist() {
        // Manual edit / prior seed — even if file tags later say something else.
        assertFalse(canSeedArtistFromTags("Jackson Wang"))
        assertFalse(canSeedArtistFromTags("9821huihui"))
        assertFalse(canSeedArtistFromTags("A; B"))
        // Rule 26: a changed tag is not a new track — do not re-seed.
        assertFalse(canSeedArtistFromTags("Jackson Wang".trim()))
    }

    @Test
    fun fillBlankArtistLeavesNonBlankStored() {
        val store = MetadataStore(readShard = { null }, writeShard = { _, _ -> }, now = { 1L })
        store.put(TrackMetadata(trackKey = "lib:/x/a.mp3", artist = "Jackson Wang", album = ""))
        val writer = TrackMetadataWriter(store) { 1L }
        writer.fillBlankFields(
            audioPath = null,
            source = TrackMetadata(trackKey = "remote", artist = "9821huihui", album = "LMLY"),
            keys = listOf("remote", "lib:/x/a.mp3"),
        )
        assertEquals("Jackson Wang", store.get("lib:/x/a.mp3")?.artist)
        // Blank album may fill; artist must not.
        assertEquals("LMLY", store.get("lib:/x/a.mp3")?.album)
    }
}
