package com.slotify.app.metadata

import com.slotify.app.db.SlotifyDb
import java.io.File
import kotlin.io.path.createTempDirectory

/**
 * Test [MetadataStore] bound to a throwaway SQL file (hard cutover — no shard fakes).
 * Caller should [closeTestStore] when done, or rely on temp-dir cleanup.
 */
fun testMetadataStore(nowValue: Long = 1L): MetadataStore {
    val dir = createTempDirectory("slotify-meta-test").toFile()
    dir.deleteOnExit()
    val db = SlotifyDb.openDatabase(File(dir, "slotify.db").absolutePath)
    return MetadataStore(db = { db }, now = { nowValue })
}
