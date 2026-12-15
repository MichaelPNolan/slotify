package com.slotify.app.state

import com.slotify.app.data.MetaplayMode
import com.slotify.app.model.LocalTrack
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MetaplaylistPickTest {

    private fun track(path: String): LocalTrack =
        LocalTrack(filePath = path, title = path, artist = "A")

    private fun members(vararg lists: List<LocalTrack>): List<List<LocalTrack>> = lists.toList()

    private fun paths(tracks: List<LocalTrack>): List<String> = tracks.map { it.filePath }

    private fun pick(
        mode: MetaplayMode,
        memberLists: List<List<LocalTrack>>,
        count: Int,
        played: Set<String> = emptySet(),
        queued: Set<String> = emptySet(),
        cursor: MetaplayPickCursor = MetaplayPickCursor(),
        seed: Int = 1,
    ) = pickMetaplayUpNext(
        mode = mode,
        memberLists = memberLists,
        count = count,
        playedPaths = played,
        queuedPaths = queued,
        cursor = cursor,
        random = Random(seed),
    )

    @Test
    fun foldLinearInterleavesMembersInOrder() {
        val m = members(
            listOf(track("/a1"), track("/a2"), track("/a3")),
            listOf(track("/b1"), track("/b2")),
            listOf(track("/t1"), track("/t2")),
        )
        val r = pick(MetaplayMode.FOLD_LINEAR, m, count = 6)
        assertEquals(listOf("/a1", "/b1", "/t1", "/a2", "/b2", "/t2"), paths(r.tracks))
        assertEquals(false, r.exhausted)
    }

    @Test
    fun foldLinearSkipsExhaustedMemberAndWraps() {
        val m = members(
            listOf(track("/a1")),
            listOf(track("/b1"), track("/b2"), track("/b3")),
        )
        val r = pick(MetaplayMode.FOLD_LINEAR, m, count = 4)
        assertEquals(listOf("/a1", "/b1", "/b2", "/b3"), paths(r.tracks))
    }

    @Test
    fun linearStaysInMemberUntilEmptyThenAdvances() {
        val m = members(
            listOf(track("/a1"), track("/a2"), track("/a3")),
            listOf(track("/b1"), track("/b2")),
        )
        val r = pick(MetaplayMode.LINEAR, m, count = 5)
        assertEquals(listOf("/a1", "/a2", "/a3", "/b1", "/b2"), paths(r.tracks))
    }

    @Test
    fun linearContinuesAcrossTopUpsWithCursor() {
        val m = members(
            listOf(track("/a1"), track("/a2")),
            listOf(track("/b1"), track("/b2")),
        )
        val first = pick(MetaplayMode.LINEAR, m, count = 2)
        assertEquals(listOf("/a1", "/a2"), paths(first.tracks))
        val queued = first.tracks.map { it.filePath }.toSet()
        val second = pick(
            MetaplayMode.LINEAR,
            m,
            count = 2,
            queued = queued,
            cursor = first.cursor,
        )
        assertEquals(listOf("/b1", "/b2"), paths(second.tracks))
    }

    @Test
    fun foldShuffleOnlyPicksUnplayedInsideMember() {
        val m = members(
            listOf(track("/a1"), track("/a2"), track("/a3")),
            listOf(track("/b1"), track("/b2")),
        )
        val played = setOf("/a1", "/b1")
        val r = pick(MetaplayMode.FOLD_SHUFFLE, m, count = 3, played = played)
        assertEquals(3, r.tracks.size)
        assertTrue(r.tracks.all { it.filePath !in played })
        assertTrue(r.tracks.any { it.filePath.startsWith("/a") })
        assertTrue(r.tracks.any { it.filePath.startsWith("/b") })
    }

    @Test
    fun shufflePicksFromRandomNonEmptyMembersWithoutFlatten() {
        val m = members(
            listOf(track("/a1"), track("/a2")),
            listOf(track("/b1")),
            emptyList(),
        )
        val r = pick(MetaplayMode.SHUFFLE, m, count = 3, seed = 42)
        assertEquals(3, r.tracks.size)
        assertEquals(3, r.tracks.distinctBy { it.filePath }.size)
        assertTrue(r.tracks.all { it.filePath.startsWith("/a") || it.filePath.startsWith("/b") })
    }

    @Test
    fun skipsPlayedOverlapAndQueued() {
        val m = members(
            listOf(track("/a1"), track("/a2")),
            listOf(track("/a1"), track("/b1")), // overlap path /a1 via two members
        )
        val r = pick(
            MetaplayMode.FOLD_LINEAR,
            m,
            count = 10,
            played = setOf("/a1"),
            queued = setOf("/a2"),
        )
        assertEquals(listOf("/b1"), paths(r.tracks))
    }

    @Test
    fun exhaustedWhenNothingLeft() {
        val m = members(listOf(track("/a1")))
        val r = pick(MetaplayMode.FOLD_LINEAR, m, count = 5, played = setOf("/a1"))
        assertTrue(r.tracks.isEmpty())
        assertTrue(r.exhausted)
    }

    @Test
    fun tracksMemberIsLastInWalkOrder() {
        // Caller passes TRACKS last — fold order follows list order.
        val m = members(
            listOf(track("/pl1")),
            listOf(track("/artist1")),
            listOf(track("/t1"), track("/t2")),
        )
        val r = pick(MetaplayMode.FOLD_LINEAR, m, count = 4)
        assertEquals(listOf("/pl1", "/artist1", "/t1", "/t2"), paths(r.tracks))
    }

    @Test
    fun liveSeedNeverReturnsAsUpNext() {
        // Seed already started (marked played + sitting in the queue) — the
        // next pick must be a different track, never the live one again.
        val m = members(
            listOf(track("/seed"), track("/a2"), track("/a3")),
            listOf(track("/b1"), track("/b2")),
        )
        val r = pick(
            MetaplayMode.FOLD_LINEAR,
            m,
            count = 10,
            played = setOf("/seed"),
            queued = setOf("/seed"),
        )
        // Fold interleaves members: a2, b1, a3, b2 — never the live seed.
        assertEquals(listOf("/a2", "/b1", "/a3", "/b2"), paths(r.tracks))
        assertTrue(r.tracks.none { it.filePath == "/seed" })
    }

    @Test
    fun liveSeedExcludedWhenOnlyQueuedNotYetInPlayed() {
        // Prefill can run before markPlayed lands — queuedPaths alone must
        // still keep the live seed out of Up Next.
        val m = members(listOf(track("/seed"), track("/a2")))
        val r = pick(
            MetaplayMode.LINEAR,
            m,
            count = 5,
            played = emptySet(),
            queued = setOf("/seed"),
        )
        assertEquals(listOf("/a2"), paths(r.tracks))
    }

    @Test
    fun emptyOrZeroCount() {
        assertTrue(
            pickMetaplayUpNext(
                MetaplayMode.LINEAR,
                emptyList(),
                5,
                playedPaths = emptySet(),
                queuedPaths = emptySet(),
            ).tracks.isEmpty(),
        )
        assertTrue(
            pickMetaplayUpNext(
                MetaplayMode.LINEAR,
                members(listOf(track("/a"))),
                0,
                playedPaths = emptySet(),
                queuedPaths = emptySet(),
            ).tracks.isEmpty(),
        )
    }
}
