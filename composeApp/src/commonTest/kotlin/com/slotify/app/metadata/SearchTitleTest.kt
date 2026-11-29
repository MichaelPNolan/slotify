package com.slotify.app.metadata

import kotlin.test.Test
import kotlin.test.assertEquals

class SearchTitleTest {

    @Test
    fun stripsRemasterSuffixes() {
        assertEquals("Smoke On The Water", searchTitle("Smoke On The Water - 2024 Remaster"))
        assertEquals("Child in Time", searchTitle("Child in Time - 1995 Remaster"))
        assertEquals("Highway Star", searchTitle("Highway Star - Remastered 2012"))
        assertEquals("Hush", searchTitle("Hush - 1998 Remaster"))
        assertEquals("Black Night", searchTitle("Black Night (1995 Remaster)"))
    }

    @Test
    fun stripsVersionSuffixes() {
        assertEquals(
            "Soldier Of Fortune",
            searchTitle("Soldier Of Fortune - Quadrophonic version"),
        )
        assertEquals("Lazy", searchTitle("Lazy - Album version"))
    }

    @Test
    fun keepsCleanTitles() {
        assertEquals("Wasted Sunsets", searchTitle("Wasted Sunsets"))
        assertEquals("Perfect Strangers", searchTitle("Perfect Strangers"))
        assertEquals("Throw My Bones", searchTitle("  Throw My Bones  "))
    }
}
