package com.slotify.app.playback

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.slotify.app.loudness.DynamicBalancingAndroidRust
import com.slotify.app.loudness.usesRustDynamics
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

/**
 * Android [AudioPlayer] façade that owns one active backend and can swap
 * between [AndroidAudioPlayer] (PLATFORM) and [ExoPlayerAudioPlayer] (RUST)
 * without the rest of the app knowing which is live.
 *
 * Phase 3: swap is driven by [AndroidPlayerBackend.applyEngine] ←
 * `notifyDynamicsEngine(settings.dynamicsEngine)`.
 *
 * Swap preserves: current path, position, play/pause, last volume, and last
 * CorrectionPlan (re-pushed after the new backend is ready).
 */
class AndroidPlayerRouter(
    initialRust: Boolean = false,
) : AudioPlayer {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var pipeJob: Job? = null
    private var restoreJob: Job? = null

    private var delegate: AudioPlayer
    private var usingRust: Boolean = false

    private var lastVolume: Float = 1f
    private var lastBoostDb = 0f
    private var lastLimiter = false
    private var lastThresholdDb = 0f
    private var hasPlan = false

    private val _snapshot = MutableStateFlow(PlayerSnapshot())
    override val snapshot: StateFlow<PlayerSnapshot> = _snapshot.asStateFlow()

    private val _events = MutableSharedFlow<PlayerEvent>(
        extraBufferCapacity = 8,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    override val events: SharedFlow<PlayerEvent> = _events.asSharedFlow()

    private val _reductionMeter = MutableStateFlow(0f)
    override val reductionMeter: StateFlow<Float> = _reductionMeter.asStateFlow()

    private val _dynamicsStatus = MutableStateFlow("Dynamics: idle")
    override val dynamicsStatus: StateFlow<String> = _dynamicsStatus.asStateFlow()

    init {
        val preferRust = initialRust && rustAvailable()
        delegate = createBackend(preferRust)
        usingRust = preferRust
        attach(delegate)
        AndroidPlayerBackend.activeRouter = this
        Log.i(TAG, "router init backend=${backendName()}")
    }

    private fun rustAvailable(): Boolean = DynamicBalancingAndroidRust.ensureLoaded()

    private fun createBackend(rust: Boolean): AudioPlayer =
        if (rust) ExoPlayerAudioPlayer() else AndroidAudioPlayer()

    private fun backendName(): String = if (usingRust) "ExoPlayer+Rust" else "MediaPlayer+Platform"

    private fun attach(d: AudioPlayer) {
        pipeJob?.cancel()
        pipeJob = scope.launch {
            launch { d.snapshot.collect { _snapshot.value = it } }
            launch { d.reductionMeter.collect { _reductionMeter.value = it } }
            launch { d.dynamicsStatus.collect { _dynamicsStatus.value = it } }
            launch { d.events.collect { ev -> _events.tryEmit(ev) } }
        }
    }

    /**
     * Swap backends if [preferRust] differs from the active one.
     * Captures playback state, releases the old engine, restores on the new one.
     */
    fun switchBackend(preferRust: Boolean) {
        val wantRust = preferRust && rustAvailable()
        if (preferRust && !wantRust) {
            Log.w(TAG, "RUST requested but libslotify_dynamic_processor missing — stay PLATFORM")
            _dynamicsStatus.value = "Rust unavailable — staying on Platform player"
        }
        if (wantRust == usingRust) return

        val prev = delegate
        val snap = prev.snapshot.value
        val path = snap.currentPath
        val pos = snap.positionMs
        val wasPlaying = snap.isPlaying

        Log.i(TAG, "swap ${backendName()} → ${if (wantRust) "ExoPlayer+Rust" else "MediaPlayer+Platform"} " +
            "path=${path?.let { java.io.File(it).name }} pos=$pos playing=$wasPlaying")

        restoreJob?.cancel()
        pipeJob?.cancel()
        runCatching { prev.stop() }
        runCatching { prev.release() }

        usingRust = wantRust
        val next = createBackend(wantRust)
        delegate = next
        attach(next)

        // Master volume first so restored audio is not full-blast.
        next.setVolume(lastVolume)

        if (hasPlan) {
            next.setLoudnessCorrection(lastBoostDb, lastLimiter, lastThresholdDb)
        }

        if (path.isNullOrBlank()) {
            _dynamicsStatus.value = "Dynamics: ${backendName()} (no track)"
            return
        }

        if (pos <= 0L) {
            next.load(path, startPaused = !wasPlaying)
            _dynamicsStatus.value = "Dynamics: ${backendName()} loaded"
            return
        }

        // Mid-track: load paused, wait for duration, seek, then restore play state.
        next.load(path, startPaused = true)
        restoreJob = scope.launch {
            val deadline = SystemClock.uptimeMillis() + 4_000L
            while (SystemClock.uptimeMillis() < deadline) {
                val s = next.snapshot.value
                if (s.error != null) break
                if (s.durationMs > 0L) break
                delay(50)
            }
            val s = next.snapshot.value
            if (s.error == null && pos > 0L) {
                next.seekTo(pos)
                // Give seek a beat so lock-screen position does not snap back.
                delay(80)
            }
            if (wasPlaying) next.play() else next.pause()
            _dynamicsStatus.value = "Dynamics: ${backendName()} restored pos=$pos"
        }
    }

    // ── AudioPlayer forwarding ──

    override fun load(path: String, startPaused: Boolean) {
        restoreJob?.cancel()
        delegate.load(path, startPaused)
    }

    override fun play() {
        restoreJob?.cancel()
        delegate.play()
    }

    override fun pause() {
        restoreJob?.cancel()
        delegate.pause()
    }

    override fun seekTo(positionMs: Long) {
        delegate.seekTo(positionMs)
    }

    override fun setVolume(volume: Float) {
        lastVolume = volume.coerceIn(0f, 1f)
        delegate.setVolume(lastVolume)
    }

    override fun setLoudnessCorrection(
        boostDb: Float,
        enableLimiter: Boolean,
        limiterThresholdDb: Float,
    ) {
        lastBoostDb = boostDb
        lastLimiter = enableLimiter
        lastThresholdDb = limiterThresholdDb
        hasPlan = true
        delegate.setLoudnessCorrection(boostDb, enableLimiter, limiterThresholdDb)
    }

    override fun reapplyPendingCorrection() {
        delegate.reapplyPendingCorrection()
    }

    override fun stop() {
        restoreJob?.cancel()
        delegate.stop()
    }

    override fun release() {
        restoreJob?.cancel()
        pipeJob?.cancel()
        if (AndroidPlayerBackend.activeRouter === this) {
            AndroidPlayerBackend.activeRouter = null
        }
        runCatching { delegate.release() }
        _snapshot.value = PlayerSnapshot()
        _reductionMeter.value = 0f
    }

    companion object {
        private const val TAG = "SlotifyDyn"
    }
}
