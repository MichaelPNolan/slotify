package com.slotify.app.playback

/** Snapshot pushed to OS media surfaces (lock screen, media notification). */
data class SystemMediaState(
    val title: String = "",
    val artist: String = "",
    val isPlaying: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    /** True while a full-library Radio session owns playback (lock-screen label). */
    val radioMode: Boolean = false,
)

/**
 * OS-side media controls around the existing player — the audio engine is not
 * touched. Commands arrive via the callbacks and are routed through the app's
 * normal play/pause/advance/seek paths.
 */
interface SystemMediaControls {
    fun update(state: SystemMediaState)
    /** Desktop MPRIS on/off from Settings (default no-op). Android ignores. */
    fun setMprisActive(active: Boolean) {}
    fun release()
}

expect fun createSystemMediaControls(
    onPlayPause: () -> Unit,
    onNext: () -> Unit,
    onPrevious: () -> Unit,
    onSeekTo: (Long) -> Unit,
    onStop: () -> Unit,
): SystemMediaControls
