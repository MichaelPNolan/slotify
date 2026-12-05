package com.slotify.app.library

import java.io.File
import org.jaudiotagger.audio.AudioFileIO
import org.jaudiotagger.tag.FieldKey

/**
 * Write canonical metadata onto a local audio file after download.
 * Used so YouTube-sourced files carry **Spotify** title/artist (what the
 * matcher scores), not the YouTube title/channel from yt-dlp embed.
 *
 * Best-effort: returns false when the container/tagger cannot accept writes
 * (caller should still pin the path for playlist matching).
 *
 * Single JVM implementation — both targets ship jaudiotagger.
 */
fun writeAudioMetadata(
    path: String,
    title: String?,
    artist: String?,
    album: String?,
    isrc: String?,
): Boolean {
    val file = File(path)
    if (!file.isFile) return false
    return try {
        val audio = AudioFileIO.read(file)
        val tag = audio.tag ?: audio.createDefaultTag()
        title?.takeIf { it.isNotBlank() }?.let { tag.setField(FieldKey.TITLE, it) }
        artist?.takeIf { it.isNotBlank() }?.let { tag.setField(FieldKey.ARTIST, it) }
        album?.takeIf { it.isNotBlank() }?.let { tag.setField(FieldKey.ALBUM, it) }
        isrc?.takeIf { it.isNotBlank() }?.let { field ->
            runCatching { tag.setField(FieldKey.ISRC, field) }
        }
        audio.commit()
        true
    } catch (_: Exception) {
        false
    }
}
