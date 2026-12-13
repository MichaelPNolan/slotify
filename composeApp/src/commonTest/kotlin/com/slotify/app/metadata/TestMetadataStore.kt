package com.slotify.app.metadata

import com.slotify.app.db.OperationalDb
import com.slotify.app.db.SlotifyDb
import java.io.File
import kotlin.io.path.createTempDirectory

/** Test [MetadataStore] bound to a throwaway SQL file (hard cutover — no shard fakes). */
fun testMetadataStore(nowValue: Long = 1L): MetadataStore =
    testMetadataHandle(nowValue).store

/** Store + live DB handle + data dir for outbox / drain tests. */
data class MetadataTestHandle(
    val store: MetadataStore,
    val db: OperationalDb,
    val dataDir: File,
)

fun testMetadataHandle(nowValue: Long = 1L): MetadataTestHandle {
    val dir = createTempDirectory("slotify-meta-test").toFile()
    dir.deleteOnExit()
    val db = SlotifyDb.openDatabase(File(dir, "slotify.db").absolutePath)
    val store = MetadataStore(db = { db }, now = { nowValue })
    return MetadataTestHandle(store, db, dir)
}
