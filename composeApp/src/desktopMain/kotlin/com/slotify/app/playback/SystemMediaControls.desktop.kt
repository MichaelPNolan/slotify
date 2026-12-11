package com.slotify.app.playback

/**
 * Desktop OS media surface: optional MPRIS on the session bus
 * (Noctalia / playerctl / media keys). Off until Settings enables it.
 * Android uses the lock-screen implementation — untouched.
 */
actual fun createSystemMediaControls(
    onPlayPause: () -> Unit,
    onNext: () -> Unit,
    onPrevious: () -> Unit,
    onSeekTo: (Long) -> Unit,
    onStop: () -> Unit,
): SystemMediaControls = DesktopSystemMediaControls(
    onPlayPause = onPlayPause,
    onNext = onNext,
    onPrevious = onPrevious,
    onSeekTo = onSeekTo,
    onStop = onStop,
)

private class DesktopSystemMediaControls(
    onPlayPause: () -> Unit,
    onNext: () -> Unit,
    onPrevious: () -> Unit,
    onSeekTo: (Long) -> Unit,
    onStop: () -> Unit,
) : SystemMediaControls {
    private val mpris = MprisService(
        onPlayPause = onPlayPause,
        onNext = onNext,
        onPrevious = onPrevious,
        onSeekTo = onSeekTo,
        onStop = onStop,
    )

    override fun update(state: SystemMediaState) {
        mpris.update(state)
    }

    override fun setMprisActive(active: Boolean) {
        if (active) mpris.start() else mpris.stop()
    }

    override fun release() {
        mpris.stop()
    }
}
