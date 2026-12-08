package com.slotify.app.metadata

/**
 * One timed line from stored LRC lyrics (`TrackMetadata.lyrics` when the
 * provider supplied a synced version). Display-only — never fetched here.
 */
data class TimedLyricLine(
    val startMs: Long,
    val text: String,
)

// [mm:ss], [mm:ss.xx] (centiseconds), [mm:ss:xx], [mm:ss.xxx] (milliseconds)
private val lrcTimestamp = Regex("""\[(\d{1,3}):(\d{2})(?:[.:](\d{1,3}))?\]""")

/**
 * Parse [raw] into timed lines. Returns empty when the text has no
 * line-level timestamps (plain lyrics stay undisplayed in the player bar).
 * A stamp with no text is kept as a blank line — LRC uses that to erase
 * the previous lyric during instrumental stretches. Unstamped text is ignored.
 */
fun parseSyncedLyrics(raw: String?): List<TimedLyricLine> {
    if (raw.isNullOrBlank()) return emptyList()
    val out = mutableListOf<TimedLyricLine>()
    for (line in raw.lineSequence()) {
        val match = lrcTimestamp.find(line) ?: continue
        val min = match.groupValues[1].toLongOrNull() ?: continue
        val sec = match.groupValues[2].toLongOrNull() ?: continue
        if (sec > 59) continue
        val frac = match.groupValues[3]
        val fracMs = when {
            frac.isEmpty() -> 0L
            frac.length == 2 -> frac.toLong() * 10L // LRC centiseconds
            else -> frac.padEnd(3, '0').take(3).toLong()
        }
        val text = line.substring(match.range.last + 1).trim()
        out.add(TimedLyricLine(min * 60_000L + sec * 1000L + fracMs, text))
    }
    return out
}

/**
 * Line active at [positionMs]: the last line whose stamp has passed.
 * Null before the first stamp, and null when that line is blank (seeking
 * into an instrumental gap clears the display rather than holding the
 * previous lyric).
 */
fun currentLyricLine(lines: List<TimedLyricLine>, positionMs: Long): String? {
    if (lines.isEmpty() || positionMs < lines.first().startMs) return null
    var current: TimedLyricLine? = null
    for (line in lines) {
        if (line.startMs > positionMs) break
        current = line
    }
    return current?.text?.takeIf { it.isNotEmpty() }
}
