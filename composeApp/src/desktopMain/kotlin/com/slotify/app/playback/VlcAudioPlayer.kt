package com.slotify.app.playback

import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import uk.co.caprica.vlcj.factory.MediaPlayerFactory
import uk.co.caprica.vlcj.player.base.MediaPlayer
import uk.co.caprica.vlcj.player.base.MediaPlayerEventAdapter

actual fun createAudioPlayer(): AudioPlayer = VlcAudioPlayer()

/**
 * Desktop player backed by system VLC via vlcj.
 * VLC is discovered through the normal JNA library search (pacman installs
 * libvlc.so under /usr/lib). Audio-only media — no video window is created.
 */
class VlcAudioPlayer : AudioPlayer {

    private val factory = MediaPlayerFactory()
    private val player: MediaPlayer = factory.mediaPlayers().newMediaPlayer()

    private val _snapshot = MutableStateFlow(PlayerSnapshot())
    override val snapshot: StateFlow<PlayerSnapshot> = _snapshot.asStateFlow()

    private val _events = MutableSharedFlow<PlayerEvent>(
        extraBufferCapacity = 8,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    override val events: SharedFlow<PlayerEvent> = _events.asSharedFlow()

    /** Desktop has no DynamicsProcessing meter — always idle. */
    private val _reductionMeter = MutableStateFlow(0f)
    override val reductionMeter: StateFlow<Float> = _reductionMeter.asStateFlow()

    /**
     * Desktop loudness correction is staged: LUFS analysis + chip scores +
     * correction choices all work; audio DSP is an explicit placeholder until
     * a VLC filter stack matching Android DynamicsProcessing is chosen
     * (user, 2026-11-29). Status says which half is live.
     */
    private val _dynamicsStatus = MutableStateFlow("Desktop: analysis only — DSP pending")
    override val dynamicsStatus: StateFlow<String> = _dynamicsStatus.asStateFlow()

    init {
        player.events().addMediaPlayerEventListener(object : MediaPlayerEventAdapter() {
            override fun playing(mp: MediaPlayer) {
                _snapshot.value = _snapshot.value.copy(isPlaying = true, error = null)
            }

            override fun paused(mp: MediaPlayer) {
                _snapshot.value = _snapshot.value.copy(isPlaying = false)
            }

            override fun timeChanged(mp: MediaPlayer, time: Long) {
                _snapshot.value = _snapshot.value.copy(positionMs = time)
            }

            override fun lengthChanged(mp: MediaPlayer, length: Long) {
                _snapshot.value = _snapshot.value.copy(durationMs = length)
            }

            override fun finished(mp: MediaPlayer) {
                _snapshot.value = _snapshot.value.copy(isPlaying = false)
                _events.tryEmit(PlayerEvent.Completed)
            }

            override fun stopped(mp: MediaPlayer) {
                _snapshot.value = _snapshot.value.copy(isPlaying = false)
            }

            override fun error(mp: MediaPlayer) {
                val path = _snapshot.value.currentPath
                _snapshot.value = _snapshot.value.copy(
                    isPlaying = false,
                    error = "VLC could not play this file",
                )
                _events.tryEmit(PlayerEvent.Failed("VLC could not play this file", path))
            }
        })
    }

    override fun load(path: String, startPaused: Boolean) {
        _snapshot.value = PlayerSnapshot(currentPath = path)
        if (startPaused) {
            player.media().startPaused(path)
        } else {
            player.media().play(path)
        }
    }

    override fun play() {
        player.controls().play()
    }

    override fun pause() {
        player.controls().setPause(true)
    }

    override fun seekTo(positionMs: Long) {
        player.controls().setTime(positionMs)
        _snapshot.value = _snapshot.value.copy(positionMs = positionMs)
    }

    override fun setVolume(volume: Float) {
        player.audio().setVolume((volume.coerceIn(0f, 1f) * 100).toInt())
    }

    private var pendingBoostDb = 0f
    private var pendingLimiter = false
    private var pendingThresholdDb = 0f

    /**
     * Loudness correction contract (mirrors AndroidAudioPlayer). Desktop
     * intentionally does NOT process audio yet — values are held and the
     * status line reports the pending DSP so the feature's analysis half
     * (LUFS chips + correction choices in loudness.json) remains testable.
     */
    override fun setLoudnessCorrection(
        boostDb: Float,
        enableLimiter: Boolean,
        limiterThresholdDb: Float,
    ) {
        pendingBoostDb = boostDb
        pendingLimiter = enableLimiter
        pendingThresholdDb = limiterThresholdDb
        applyCorrectionPlaceholder()
    }

    /**
     * TODO(desktop-dsp): apply [pendingBoostDb] as VLC audio gain and
     * [pendingLimiter]/[pendingThresholdDb] as a limiter stage — chosen to
     * mirror Android DynamicsProcessing (input gain + limiter, 1.5:1 ratio,
     * 5 ms attack) so both platforms sound alike. Until then: no-op on audio.
     */
    private fun applyCorrectionPlaceholder() {
        _dynamicsStatus.value = if (pendingBoostDb == 0f && !pendingLimiter) {
            "Desktop: correction neutral — DSP pending"
        } else {
            "Desktop: analysis only — boost=${pendingBoostDb}dB " +
                "limiter=$pendingLimiter thr=${pendingThresholdDb}dB (DSP pending)"
        }
    }

    override fun stop() {
        player.controls().stop()
        _snapshot.value = PlayerSnapshot()
    }

    override fun release() {
        runCatching { player.release() }
        runCatching { factory.release() }
        _snapshot.value = PlayerSnapshot()
    }
}
