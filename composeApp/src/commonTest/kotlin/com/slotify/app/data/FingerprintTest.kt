package com.slotify.app.data

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FingerprintTest {

    private fun tempFile(name: String, bytes: ByteArray): File =
        File.createTempFile(name, ".mp3").also { it.writeBytes(bytes) }

    @Test
    fun fingerprintSurvivesRenameAndMove() {
        val content = ByteArray(200_000) { (it % 251).toByte() }
        val a = tempFile("fp-a", content)
        val b = File(a.parentFile, "renamed-${a.name}").also { it.writeBytes(content) }
        try {
            val fa = computeFingerprint(a.absolutePath)
            val fb = computeFingerprint(b.absolutePath)
            assertNotNull(fa)
            assertTrue(fa!!.sameContent(fb))
        } finally {
            a.delete()
            b.delete()
        }
    }

    @Test
    fun fingerprintChangesWhenContentChanges() {
        val content = ByteArray(200_000) { (it % 251).toByte() }
        val a = tempFile("fp-a", content)
        val changed = content.copyOf().also { it[0] = (it[0] + 1).toByte() }
        val b = tempFile("fp-b", changed)
        try {
            val fa = computeFingerprint(a.absolutePath)
            val fb = computeFingerprint(b.absolutePath)
            assertNotNull(fa)
            assertNotNull(fb)
            assertFalse(fa!!.sameContent(fb))
        } finally {
            a.delete()
            b.delete()
        }
    }

    @Test
    fun fingerprintIncludesSize() {
        val a = tempFile("fp-s", ByteArray(100) { 1 })
        val b = tempFile("fp-l", ByteArray(200) { 1 })
        try {
            val fa = computeFingerprint(a.absolutePath)
            val fb = computeFingerprint(b.absolutePath)
            assertNotNull(fa)
            assertNotNull(fb)
            assertFalse(fa!!.sameContent(fb))
        } finally {
            a.delete()
            b.delete()
        }
    }

    @Test
    fun missingFileYieldsNull() {
        assertNull(computeFingerprint("/definitely/missing/file.mp3"))
    }

    @Test
    fun storeRoundTripAndReverseLookup() {
        var stored: String? = null
        val store = FingerprintsStore(
            read = { stored },
            write = { stored = it },
            now = { 1L },
        )
        val content = ByteArray(100_000) { (it % 17).toByte() }
        val file = tempFile("fp-store", content)
        try {
            val fp = computeFingerprint(file.absolutePath)!!
            val entry = store.put(file.absolutePath, fp, TrackTags(title = "Song", artist = "Artist"))
            assertEquals("Song", entry.tags.title)
            assertEquals(fp, store.entry(file.absolutePath)?.fingerprint)
            assertEquals(entry.path, store.findByFingerprint(fp)?.path)

            // A moved copy of the same content reverse-lookup to the stored entry.
            val moved = File(file.parentFile, "moved-${file.name}").also { it.writeBytes(content) }
            try {
                val found = store.findByFingerprint(computeFingerprint(moved.absolutePath)!!)
                assertEquals(entry.path, found?.path)
            } finally {
                moved.delete()
            }
        } finally {
            file.delete()
        }
    }

    @Test
    fun ensureComputesWhenMissingAndKeepsExisting() {
        var stored: String? = null
        val store = FingerprintsStore(
            read = { stored },
            write = { stored = it },
            now = { 2L },
        )
        val file = tempFile("fp-ensure", ByteArray(50_000) { 7 })
        try {
            val first = store.ensure(file.absolutePath, TrackTags(title = "T"))
            assertNotNull(first)
            val second = store.ensure(file.absolutePath)
            assertEquals(first!!.fingerprint, second?.fingerprint)
            assertEquals("T", second?.tags?.title)
        } finally {
            file.delete()
        }
    }

    @Test
    fun movePathRekeysEntryToLiveFile() {
        var stored: String? = null
        val store = FingerprintsStore(
            read = { stored },
            write = { stored = it },
            now = { 3L },
        )
        val content = ByteArray(80_000) { (it % 13).toByte() }
        val a = tempFile("fp-move-a", content)
        try {
            val fp = computeFingerprint(a.absolutePath)!!
            store.put(a.absolutePath, fp, TrackTags(artist = "Queen"))
            val dest = File.createTempFile("fp-move-b", ".mp3").also { it.writeBytes(content) }
            try {
                val moved = store.movePath(a.absolutePath, dest.absolutePath)
                assertNotNull(moved)
                assertEquals(dest.absolutePath, moved!!.path)
                assertEquals(fp, moved.fingerprint)
                assertEquals("Queen", store.entry(dest.absolutePath)?.tags?.artist)
                assertNull(store.entry(a.absolutePath))
                assertEquals(dest.absolutePath, store.findByFingerprint(fp)?.path)
            } finally {
                dest.delete()
            }
        } finally {
            a.delete()
        }
    }
}
