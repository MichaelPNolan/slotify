package com.slotify.app.playback

import com.slotify.app.loudness.DynamicBalancingLinux

import com.slotify.app.loudness.vlcDynamicsMediaOptions
import com.slotify.app.loudness.vlcDynamicsStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import uk.co.caprica.vlcj.factory.MediaPlayerFactory
import uk.co.caprica.vlcj.player.base.MediaPlayer
import uk.co.caprica.vlcj.player.base.MediaPlayerEventAdapter

actual fun createAudioPlayer(): AudioPlayer = VlcAudioPlayer()

/**
 * Desktop player backed by system VLC via vlcj.
 *
 * Dynamics: [DynamicBalancingLinux] sets `audio-filter` + gain/compressor params on
 * the media-player object (same as libvlc equalizer). Media options stay as a
 * belt-and-suspenders attach on load. Live Custom-slider changes debounce then
 * reload once (avoids mjpeg demux “cannot peek”).
 */
class VlcAudioPlayer : AudioPlayer {

    private val factory = MediaPlayerFactory()
    private val player: MediaPlayer = factory.mediaPlayers().newMediaPlayer()
    // Desktop has no Dispatchers.Main (no kotlinx-coroutines-android / swing).
    // Same choice as Main.kt: Default is the UI-safe fallback here.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var reapplyJob: Job? = null

    private val _snapshot = MutableStateFlow(PlayerSnapshot())
    override val snapshot: StateFlow<PlayerSnapshot> = _snapshot.asStateFlow()

    private val _events = MutableSharedFlow<PlayerEvent>(
        extraBufferCapacity = 8,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    override val events: SharedFlow<PlayerEvent> = _events.asSharedFlow()

    private val _reductionMeter = MutableStateFlow(0f)
    override val reductionMeter: StateFlow<Float> = _reductionMeter.asStateFlow()

    private val _dynamicsStatus = MutableStateFlow("Desktop: correction neutral")
    override val dynamicsStatus: StateFlow<String> = _dynamicsStatus.asStateFlow()

    private var pendingBoostDb = 0f
    private var pendingLimiter = false
    private var pendingThresholdDb = 0f
    private var loadedPath: String? = null
    /** Bumped on every [load]/[stop] so a late VLC error cannot blame the next track. */
    private var loadGen = 0
    private var errorPath: String? = null
    private var errorGen = 0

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
                // Path is captured at load() time. A late error from a previous
                // media is dropped when loadGen has already advanced past the
                // generation that error belongs to — but VLC only delivers one
                // error per media, so match against the path we still hold.
                val path = errorPath ?: return
                if (errorGen != loadGen) return
                _snapshot.value = _snapshot.value.copy(
                    isPlaying = false,
                    error = "VLC could not play this file",
                )
                _events.tryEmit(PlayerEvent.Failed("VLC could not play this file", path))
            }
        })
    }

    private fun pushDynamicsConfig() {
        val ok = DynamicBalancingLinux.apply(
            player.mediaPlayerInstance().pointer,
            pendingBoostDb,
            pendingLimiter,
            pendingThresholdDb,
        )
        val base = vlcDynamicsStatus(
            pendingBoostDb,
            pendingLimiter,
            pendingThresholdDb,
        )
        _dynamicsStatus.value = if (ok) base else "$base · vars unavailable"
    }

    override fun load(path: String, startPaused: Boolean) {
        reapplyJob?.cancel()
        reapplyJob = null
        loadGen++
        loadedPath = path
        errorPath = path
        errorGen = loadGen
        _snapshot.value = PlayerSnapshot(currentPath = path)
        pushDynamicsConfig()
        val opts = vlcDynamicsMediaOptions(
            pendingBoostDb,
            pendingLimiter,
            pendingThresholdDb,
        ).toTypedArray()
        if (startPaused) {
            player.media().startPaused(path, *opts)
        } else {
            player.media().play(path, *opts)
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

    override fun setLoudnessCorrection(
        boostDb: Float,
        enableLimiter: Boolean,
        limiterThresholdDb: Float,
    ) {
        pendingBoostDb = boostDb
        pendingLimiter = enableLimiter
        pendingThresholdDb = limiterThresholdDb.coerceIn(-24f, 0f)
        _dynamicsStatus.value = vlcDynamicsStatus(
            pendingBoostDb,
            pendingLimiter,
            pendingThresholdDb,
        )
    }

    /** Debounced so a Custom gain drag applies once after the finger settles. */
    override fun reapplyPendingCorrection() {
        val path = loadedPath ?: return
        reapplyJob?.cancel()
        reapplyJob = scope.launch {
            delay(300)
            reloadWithDynamics(path)
        }
    }

    private fun reloadWithDynamics(path: String) {
        if (loadedPath != path) return
        val pos = _snapshot.value.positionMs
        val wasPlaying = _snapshot.value.isPlaying
        runCatching { player.controls().stop() }
        pushDynamicsConfig()
        val opts = vlcDynamicsMediaOptions(
            pendingBoostDb,
            pendingLimiter,
            pendingThresholdDb,
        ).toTypedArray()
        _snapshot.value = PlayerSnapshot(currentPath = path, positionMs = 0)
        if (wasPlaying) {
            player.media().play(path, *opts)
        } else {
            player.media().startPaused(path, *opts)
        }
        if (pos > 0) {
            scope.launch {
                repeat(30) {
                    delay(100)
                    if (_snapshot.value.durationMs > 0) {
                        player.controls().setTime(pos)
                        return@launch
                    }
                }
                player.controls().setTime(pos)
            }
        }
    }

    override fun stop() {
        reapplyJob?.cancel()
        reapplyJob = null
        loadGen++
        errorPath = null
        errorGen = loadGen
        player.controls().stop()
        loadedPath = null
        _snapshot.value = PlayerSnapshot()
    }

    override fun release() {
        reapplyJob?.cancel()
        reapplyJob = null
        runCatching { player.release() }
        runCatching { factory.release() }
        loadedPath = null
        _snapshot.value = PlayerSnapshot()
    }
}
