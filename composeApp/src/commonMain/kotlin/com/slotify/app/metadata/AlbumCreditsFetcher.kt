package com.slotify.app.metadata

import com.slotify.app.data.AlbumCompany
import com.slotify.app.data.AlbumCredit
import com.slotify.app.data.AlbumCreditScope
import com.slotify.app.data.AlbumMeta
import com.slotify.app.data.albumMetaKey
import com.slotify.app.metadata.provider.MusicBrainzMetadataProvider
import com.slotify.app.metadata.provider.ProviderMatch
import org.json.JSONArray
import org.json.JSONObject

/**
 * Fetch album date + notes + **album-level** credits from MusicBrainz and
 * Discogs (release personnel / companies only — no track-specific credits).
 * Join key is [albumMetaKey] (`artist|album`).
 */
class AlbumCreditsFetcher(
    private val http: MetadataHttpClient,
    private val discogsToken: () -> String,
    private val musicBrainzLimiter: MetadataRateLimiter = MetadataRateLimiter(1_100),
    private val discogsLimiter: MetadataRateLimiter = MetadataRateLimiter(1_100),
) {
    /**
     * Search + parse both sources. Never throws; returns null only when both
     * fail hard. On partial success still returns a usable [AlbumMeta].
     */
    suspend fun fetch(artist: String, album: String): AlbumMeta? {
        val a = artist.trim()
        val al = album.trim()
        if (al.isEmpty()) return null
        val key = albumMetaKey(a, al)

        var released = ""
        var notes = ""
        val credits = mutableListOf<AlbumCredit>()
        val companies = mutableListOf<AlbumCompany>()
        var mbId = ""
        var dgId = ""
        var sawAny = false

        // ── MusicBrainz (release-level only) ───────────────────────
        runCatching {
            val releaseId = searchMusicBrainzRelease(a, al) ?: return@runCatching
            mbId = releaseId
            sawAny = true
            val release = getMusicBrainzRelease(releaseId) ?: return@runCatching
            if (released.isBlank()) released = release.optString("date").trim()
            val ann = release.optString("annotation").trim()
            if (notes.isBlank() && ann.isNotBlank()) notes = ann
            val rels = release.optJSONArray("relations") ?: JSONArray()
            for (i in 0 until rels.length()) {
                val r = rels.optJSONObject(i) ?: continue
                val type = r.optString("type")
                if (type.isEmpty()) continue
                val name = r.optJSONObject("artist")?.optString("name").orEmpty()
                if (name.isBlank()) continue
                val attrs = r.optJSONArray("attributes")
                val attrList = (0 until (attrs?.length() ?: 0)).mapNotNull { attrs?.optString(it) }
                    .filter { it.isNotBlank() }
                credits += AlbumCredit(
                    name = name,
                    role = type.replaceFirstChar { it.uppercase() },
                    instrument = attrList.firstOrNull(),
                    scope = AlbumCreditScope.ALBUM,
                    source = "musicbrainz",
                    sourceId = releaseId,
                    creditedAs = r.optString("source-credit").trim().ifBlank { null },
                )
            }
        }

        // ── Discogs (release-level only) ───────────────────────────
        if (discogsToken().isNotBlank()) {
            runCatching {
                val releaseId = searchDiscogsRelease(a, al) ?: return@runCatching
                dgId = releaseId
                sawAny = true
                val rel = getDiscogsRelease(releaseId) ?: return@runCatching
                if (released.isBlank()) {
                    released = rel.optString("released").trim()
                        .ifBlank { rel.optInt("year", 0).takeIf { it > 0 }?.toString().orEmpty() }
                }
                val notesRaw = rel.optString("notes").trim()
                if (notes.isBlank() && notesRaw.isNotBlank()) notes = notesRaw
                // Release-level extraartists only (skip track-scoped entries).
                val eas = rel.optJSONArray("extraartists") ?: JSONArray()
                for (i in 0 until eas.length()) {
                    val e = eas.optJSONObject(i) ?: continue
                    if (e.optString("track").trim().isNotEmpty()) continue
                    val name = e.optString("name").trim()
                    val role = e.optString("role").trim()
                    if (name.isBlank() || role.isBlank()) continue
                    credits += AlbumCredit(
                        name = name,
                        role = role,
                        scope = AlbumCreditScope.ALBUM,
                        source = "discogs",
                        sourceId = releaseId,
                    )
                }
                val comps = rel.optJSONArray("companies") ?: JSONArray()
                for (i in 0 until comps.length()) {
                    val c = comps.optJSONObject(i) ?: continue
                    val name = c.optString("name").trim()
                    val role = c.optString("entity_type_name").trim()
                        .ifBlank { c.optString("entity_type").trim() }
                    if (name.isBlank()) continue
                    companies += AlbumCompany(name = name, role = role, source = "discogs")
                }
            }
        }

        if (!sawAny && released.isBlank() && notes.isBlank() && credits.isEmpty()) return null

        val deduped = credits.distinctBy {
            listOf(it.name, it.role, it.instrument, it.source, it.sourceId)
        }

        return AlbumMeta(
            key = key,
            album = al,
            artist = a,
            released = released,
            notes = notes,
            credits = deduped,
            companies = companies,
            musicbrainzReleaseId = mbId,
            discogsReleaseId = dgId,
            fetchedAtEpochMs = 0L,
            emptyResult = deduped.isEmpty() && released.isBlank() && notes.isBlank(),
        )
    }

    // ── MusicBrainz HTTP ──────────────────────────────────────────

    private suspend fun searchMusicBrainzRelease(artist: String, album: String): String? {
        if (artist.isEmpty()) return null
        val q = """release:"${album.escapeLucene()}" AND artist:"${artist.escapeLucene()}""""
        val url = "${MusicBrainzMetadataProvider.BASE}/ws/2/release?query=${encodeQueryValue(q)}&fmt=json&limit=5"
        val body = musicBrainzLimiter.execute {
            http.getText(url, headers = mapOf("User-Agent" to MusicBrainzMetadataProvider.USER_AGENT))
        }
        val text = (body as? MetadataHttpResult.Ok)?.body ?: return null
        val root = runCatching { JSONObject(text) }.getOrNull() ?: return null
        val releases = root.optJSONArray("releases") ?: return null
        val pool = (0 until releases.length()).mapNotNull { releases.optJSONObject(it) }
        val hit = pool.firstOrNull { r ->
            val title = r.optString("title")
            val credit = (r.optJSONArray("artist-credit") ?: JSONArray()).let { arr ->
                (0 until arr.length()).joinToString(" ") { arr.optJSONObject(it)?.optString("name").orEmpty() }
            }
            ProviderMatch.albumMatches(album, artist, title, credit)
        } ?: pool.firstOrNull() ?: return null
        return hit.optString("id").takeIf { it.isNotBlank() }
    }

    private suspend fun getMusicBrainzRelease(id: String): JSONObject? {
        val url = "${MusicBrainzMetadataProvider.BASE}/ws/2/release/$id?inc=artist-rels+annotation&fmt=json"
        val body = musicBrainzLimiter.execute {
            http.getText(url, headers = mapOf("User-Agent" to MusicBrainzMetadataProvider.USER_AGENT))
        }
        val text = (body as? MetadataHttpResult.Ok)?.body ?: return null
        return runCatching { JSONObject(text) }.getOrNull()
    }

    // ── Discogs HTTP ──────────────────────────────────────────────

    private suspend fun searchDiscogsRelease(artist: String, album: String): String? {
        val token = discogsToken().trim()
        if (token.isEmpty()) return null
        val q = listOf(artist, album).filter { it.isNotEmpty() }.joinToString(" ")
        val url = "${DISCOGS_BASE}/database/search?type=release&q=${encodeQueryValue(q)}&per_page=10"
        val headers = mapOf("Authorization" to "Discogs token=$token")
        val body = discogsLimiter.execute { http.getText(url, headers) }
        val text = (body as? MetadataHttpResult.Ok)?.body ?: return null
        val root = runCatching { JSONObject(text) }.getOrNull() ?: return null
        val results = root.optJSONArray("results") ?: return null
        val pool = (0 until results.length()).mapNotNull { results.optJSONObject(it) }
        val hit = pool.firstOrNull { row ->
            val cand = row.optString("title")
            val parts = cand.split(" - ", limit = 2)
            val albumPart = if (parts.size == 2) parts[1] else cand
            val artistPart = if (parts.size == 2) parts[0] else artist
            ProviderMatch.albumMatches(album, artist, albumPart, artistPart) ||
                ProviderMatch.titleMatches(album, albumPart)
        } ?: return null
        return hit.optInt("id", 0).takeIf { it > 0 }?.toString()
    }

    private suspend fun getDiscogsRelease(id: String): JSONObject? {
        val token = discogsToken().trim()
        if (token.isEmpty()) return null
        val url = "$DISCOGS_BASE/releases/$id"
        val headers = mapOf("Authorization" to "Discogs token=$token")
        val body = discogsLimiter.execute { http.getText(url, headers) }
        val text = (body as? MetadataHttpResult.Ok)?.body ?: return null
        return runCatching { JSONObject(text) }.getOrNull()
    }

    private fun String.escapeLucene(): String =
        replace("""\""", """\\\\""").replace("\"", "\\\"")

    companion object {
        const val DISCOGS_BASE = "https://api.discogs.com"
    }
}
