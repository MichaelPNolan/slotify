package com.slotify.app.metadata

/**
 * Pure helpers for the “Find empty fields” metadata command.
 * Order matters: artist is filled first, then year / genre / album / etc.
 */
enum class EmptyField {
    ARTIST,
    YEAR,
    GENRE,
    ALBUM,
    TITLE,
    LYRICS,
    ARTWORK,
}

/** True for blank, “Unknown artist”, or the literal “artist” placeholder. */
fun isMissingArtistName(value: String?): Boolean {
    val v = value?.trim().orEmpty()
    if (v.isEmpty()) return true
    return v.equals("Unknown artist", ignoreCase = true) ||
        v.equals("Unknown", ignoreCase = true) ||
        v.equals("artist", ignoreCase = true)
}

/** Year from an ISO-ish release date (`"1997"`, `"1997-05-12"`); null if unusable. */
fun parseReleaseYear(releaseDate: String?): Int? {
    val y = releaseDate?.trim()?.take(4)?.toIntOrNull() ?: return null
    return y.takeIf { it in 1000..2999 }
}

/**
 * Which fields are still empty for one track.
 * [fileArtist] / [fileTitle] come from audio tags; [meta] from metadata.json.
 * Never lists ARTIST when the file already has a real artist name.
 */
fun missingEmptyFields(
    fileArtist: String?,
    fileTitle: String?,
    meta: TrackMetadata?,
): List<EmptyField> {
    val fields = mutableListOf<EmptyField>()
    if (isMissingArtistName(fileArtist) && isMissingArtistName(meta?.artist)) {
        fields += EmptyField.ARTIST
    }
    if (meta?.year == null) fields += EmptyField.YEAR
    if (meta == null || meta.genres.isEmpty()) fields += EmptyField.GENRE
    if (meta == null || meta.album.isBlank()) fields += EmptyField.ALBUM
    if (fileTitle.isNullOrBlank() && (meta == null || meta.title.isBlank())) {
        fields += EmptyField.TITLE
    }
    if (meta == null || meta.lyrics.isNullOrBlank()) fields += EmptyField.LYRICS
    if (meta == null || (meta.artworkUrl.isNullOrBlank() && !meta.artworkRejected)) {
        fields += EmptyField.ARTWORK
    }
    return fields
}

/** Summary for the batch status line: “artist, year, genre”. */
fun formatEmptyFields(fields: List<EmptyField>): String =
    fields.joinToString(", ") { it.name.lowercase() }
