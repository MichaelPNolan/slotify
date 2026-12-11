package com.slotify.app.data

import kotlinx.serialization.Serializable

/**
 * Play modes for a metaplaylist — all walk a **list of lists** one track at
 * a time. Never flatten / materialize the full upcoming pool (user 2026-12-09).
 *
 * Basic shuffle only — not artist Shuffle-2 / Shuffle-* session modes.
 */
enum class MetaplayMode {
    /** Round-robin members; next unplayed in natural order within each. */
    FOLD_LINEAR,

    /** Round-robin members; random among that member’s remaining unplayed. */
    FOLD_SHUFFLE,

    /** Stay inside one member until empty, then the next member (meta order). */
    LINEAR,

    /** Each pick: random non-empty member, then one unplayed inside it. */
    SHUFFLE,
}

enum class MetaplayMemberKind { PLAYLIST, ARTIST, ALBUM, TRACKS }

@Serializable
data class MetaplayMember(
    val kind: MetaplayMemberKind,
    /** playlistId | artist name | album name */
    val ref: String,
    val label: String,
    /** Album disambiguation credit captured at add time (optional). */
    val albumArtist: String? = null,
)

/**
 * A user-built list of members (playlist / artist / album / list of tracks).
 * [trackPaths] is the list-of-tracks member (add order) — walk **last**.
 */
@Serializable
data class Metaplaylist(
    val id: String,
    val name: String,
    val mode: MetaplayMode = MetaplayMode.FOLD_LINEAR,
    /** Named members in stored order; TRACKS member is [trackPaths], not here. */
    val members: List<MetaplayMember> = emptyList(),
    val trackPaths: List<String> = emptyList(),
    val createdAtEpochMs: Long = 0L,
    val lastAddedAtEpochMs: Long = 0L,
) {
    fun memberSummary(): String {
        val parts = mutableListOf<String>()
        parts += "${members.size} member(s)"
        if (trackPaths.isNotEmpty()) parts += "${trackPaths.size} track(s)"
        return parts.joinToString(" · ")
    }
}

/** One expanded member row for the Metaplaylist detail hierarchy. */
data class MetaplayMemberTracks(
    val kind: MetaplayMemberKind,
    val label: String,
    val ref: String,
    val albumArtist: String?,
    val tracks: List<com.slotify.app.model.LocalTrack>,
)
