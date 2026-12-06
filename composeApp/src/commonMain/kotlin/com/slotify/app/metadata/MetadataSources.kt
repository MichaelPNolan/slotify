package com.slotify.app.metadata

import kotlinx.serialization.Serializable

/** How a metadata source is gated before it can be called. */
enum class SourceKeyRequirement {
    /** No API key. */
    NONE,

    /** Source is skipped until a non-blank key is configured. */
    REQUIRED,

    /** Registers when enabled; missing key only disables part of its surface. */
    OPTIONAL,
}

/**
 * Catalog of every metadata source the app may call (D2).
 * Status strings live in [MetadataSourceState], not here.
 */
enum class MetadataSource(
    val id: String,
    val displayName: String,
    val keyRequirement: SourceKeyRequirement,
) {
    MUSICBRAINZ("musicbrainz", "MusicBrainz", SourceKeyRequirement.NONE),
    COVER_ART_ARCHIVE("coverartarchive", "Cover Art Archive", SourceKeyRequirement.NONE),
    WIKIDATA("wikidata", "Wikidata", SourceKeyRequirement.NONE),
    WIKIPEDIA("wikipedia", "Wikipedia", SourceKeyRequirement.NONE),
    DEEZER("deezer", "Deezer", SourceKeyRequirement.NONE),
    ITUNES("itunes", "iTunes", SourceKeyRequirement.NONE),
    LRCLIB("lrclib", "LRCLIB", SourceKeyRequirement.NONE),
    LASTFM("lastfm", "Last.fm", SourceKeyRequirement.REQUIRED),
    THAIMUS("thaimus", "Thai Music Timeline", SourceKeyRequirement.REQUIRED),
    DISCOGS("discogs", "Discogs", SourceKeyRequirement.REQUIRED),
    FANARTTV("fanarttv", "Fanart.tv", SourceKeyRequirement.REQUIRED),
    LISTENBRAINZ("listenbrainz", "ListenBrainz", SourceKeyRequirement.OPTIONAL);

    companion object {
        fun fromId(id: String): MetadataSource? =
            entries.firstOrNull { it.id == id }
    }
}

/** Persisted enable / priority / status for one source (AppSettings). */
@Serializable
data class MetadataSourceState(
    val id: String,
    val enabled: Boolean = true,
    /** Lower runs first in the fallback chain. */
    val priority: Int = 0,
    /** `OK` / `Needs API key` / last HTTP error message. */
    val status: String = "",
    val statusUpdatedAtEpochMs: Long = 0L,
    val lastError: String? = null,
)

/** Default catalog order = default priority (0…n). */
fun defaultMetadataSourceStates(nowEpochMs: Long = 0L): List<MetadataSourceState> =
    MetadataSource.entries.mapIndexed { index, source ->
        MetadataSourceState(
            id = source.id,
            enabled = true,
            priority = index,
            status = statusForSource(source, hasKey = false),
            statusUpdatedAtEpochMs = nowEpochMs,
        )
    }

/** Merge stored rows with the catalog: new sources appended; removed ids dropped. */
fun mergeMetadataSourceStates(
    stored: List<MetadataSourceState>,
    nowEpochMs: Long = 0L,
): List<MetadataSourceState> {
    val byId = stored.associateBy { it.id }
    return MetadataSource.entries.mapIndexed { index, source ->
        byId[source.id]?.copy(id = source.id)
            ?: MetadataSourceState(
                id = source.id,
                enabled = true,
                priority = index,
                status = statusForSource(source, hasKey = false),
                statusUpdatedAtEpochMs = nowEpochMs,
            )
    }
}

/** Enabled sources, lowest [MetadataSourceState.priority] first. */
fun enabledSourcesInPriorityOrder(states: List<MetadataSourceState>): List<MetadataSourceState> =
    states.filter { it.enabled }
        .sortedWith(compareBy({ it.priority }, { it.id }))

/**
 * Whether [source] may be called given settings keys.
 * Keyless sources are always eligible when enabled; keyed sources need a non-blank key.
 */
fun sourceHasKey(source: MetadataSource, lastfmKey: String, discogsToken: String, thaimusKey: String): Boolean =
    when (source) {
        MetadataSource.LASTFM -> lastfmKey.isNotBlank()
        MetadataSource.DISCOGS -> discogsToken.isNotBlank()
        MetadataSource.THAIMUS -> thaimusKey.isNotBlank()
        MetadataSource.FANARTTV -> false // no settings field yet
        MetadataSource.LISTENBRAINZ -> true // key optional
        else -> true
    }

fun statusForSource(source: MetadataSource, hasKey: Boolean): String =
    when (source.keyRequirement) {
        SourceKeyRequirement.NONE -> "OK"
        SourceKeyRequirement.REQUIRED -> if (hasKey) "OK" else "Needs API key"
        SourceKeyRequirement.OPTIONAL -> if (hasKey) "OK" else "OK (no key)"
    }

/** Recompute status for every row from live keys (ignore lastError unless set separately). */
fun refreshMetadataSourceStatuses(
    states: List<MetadataSourceState>,
    lastfmKey: String,
    discogsToken: String,
    thaimusKey: String,
    nowEpochMs: Long,
): List<MetadataSourceState> =
    states.map { st ->
        val source = MetadataSource.fromId(st.id) ?: return@map st
        val hasKey = sourceHasKey(source, lastfmKey, discogsToken, thaimusKey)
        val base = statusForSource(source, hasKey)
        // Keep a recent transport error visible until the next successful call clears it.
        val status = if (st.lastError != null && base == "OK") {
            st.lastError!!
        } else {
            base
        }
        st.copy(status = status, statusUpdatedAtEpochMs = nowEpochMs)
    }

/** Record a fetch outcome on one source row. */
fun withSourceStatus(
    states: List<MetadataSourceState>,
    sourceId: String,
    status: String,
    nowEpochMs: Long,
    isError: Boolean = false,
): List<MetadataSourceState> =
    states.map { st ->
        if (st.id != sourceId) st
        else st.copy(
            status = status,
            statusUpdatedAtEpochMs = nowEpochMs,
            lastError = if (isError) status else null,
        )
    }
