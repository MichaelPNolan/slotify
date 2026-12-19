package com.slotify.app.playback

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import com.slotify.app.data.androidAppContext
import com.slotify.app.loudness.DynamicBalancingAndroidRust
import com.slotify.app.loudness.REDUCTION_METER_FULL_DB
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
import java.io.File

/**
 * Optional Android backend: Media3 ExoPlayer + [SlotifyAudioProcessor] → Rust DSP.
 *
 * Same [AudioPlayer] contract as [AndroidAudioPlayer]. **Not the default** until
 * Phase 3 wires `dynamicsEngine` + stateful swap
 * (`reports/2026-12-14-rust-dynamics-android-optional.md`).
 *
 * GR meter = Rust `sdp_*` (no Visualizer / no RECORD_AUDIO).
 * Does **not** attach OS DynamicsProcessing.
 */
class ExoPlayerAudioPlayer : AudioPlayer {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var positionJob: Job? = null
    private var grJob: Job? = null

    private val audioProcessor = SlotifyAudioProcessor()
    private var exo: ExoPlayer? = null

    private var loadPath: String? = null
    private var pendingPlay = true
    /** One-shot: natural end already reported (STATE_ENDED can miss with custom AudioProcessor). */
    private var endEmitted = false
    private var pendingBoostDb = 0f
    private var pendingLimiter = false
    private var pendingThresholdDb = 0f

    @Volatile
    private var volume: Float = 1f

    private val _snapshot = MutableStateFlow(PlayerSnapshot())
    override val snapshot: StateFlow<PlayerSnapshot> = _snapshot.asStateFlow()

    private val _events = MutableSharedFlow<PlayerEvent>(
        extraBufferCapacity = 8,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    override val events: SharedFlow<PlayerEvent> = _events.asSharedFlow()

    private val _reductionMeter = MutableStateFlow(0f)
    override val reductionMeter: StateFlow<Float> = _reductionMeter.asStateFlow()

    private val _dynamicsStatus = MutableStateFlow("Dynamics: ExoPlayer+Rust idle")
    override val dynamicsStatus: StateFlow<String> = _dynamicsStatus.asStateFlow()

    private fun dynLog(msg: String) {
        Log.i(DYN_TAG, msg)
        _dynamicsStatus.value = msg
    }

    private fun onPlayerThread(block: () -> Unit) {
        mainHandler.post(block)
    }

    init {
        pushPlanToRust()
        ensureGrPolling()
    }

    private fun ensureExo(): ExoPlayer? {
        exo?.let { return it }
        val ctx = androidAppContext
        if (ctx == null) {
            dynLog("ExoPlayer FAIL: androidAppContext null")
            return null
        }
        if (!DynamicBalancingAndroidRust.ensureLoaded()) {
            dynLog("ExoPlayer FAIL: libslotify_dynamic_processor missing")
            return null
        }
        return runCatching {
            val renderers = object : DefaultRenderersFactory(ctx) {
                override fun buildAudioSink(
                    context: Context,
                    enableFloatOutput: Boolean,
                    enableAudioTrackPlaybackParams: Boolean,
                ): AudioSink {
                    return DefaultAudioSink.Builder(context)
                        .setAudioProcessors(arrayOf<AudioProcessor>(audioProcessor))
                        .setEnableFloatOutput(enableFloatOutput)
                        .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                        .build()
                }
            }
            val player = ExoPlayer.Builder(ctx, renderers)
                .setWakeMode(PowerManager.PARTIAL_WAKE_LOCK)
                .build()
            player.addListener(object : Player.Listener {
                override fun onPlaybackStateChanged(state: Int) {
                    dynLog(
                        "STATE=${stateName(state)}($state) pwr=${player.playWhenReady} " +
                            "isPlaying=${player.isPlaying} supp=${player.playbackSuppressionReason} " +
                            "pos=${player.currentPosition} dur=${player.duration} " +
                            "path=${loadPath?.let { File(it).name }}",
                    )
                    when (state) {
                        Player.STATE_ENDED -> {
                            stopPositionPolling()
                            endEmitted = true
                            val dur = player.duration
                            _snapshot.value = _snapshot.value.copy(
                                isPlaying = false,
                                positionMs = if (dur > 0) dur else _snapshot.value.positionMs,
                                durationMs = if (dur > 0) dur else _snapshot.value.durationMs,
                            )
                            _events.tryEmit(PlayerEvent.Completed)
                            dynLog("ENDED path=${loadPath?.let { File(it).name }}")
                        }
                        Player.STATE_READY -> {
                            val dur = player.duration
                            _snapshot.value = _snapshot.value.copy(
                                durationMs = if (dur > 0) dur else _snapshot.value.durationMs,
                                error = null,
                            )
                            if (pendingPlay) {
                                player.play()
                                _snapshot.value = _snapshot.value.copy(isPlaying = true)
                            }
                            startPositionPolling()
                            dynLog(
                                "READY path=${loadPath?.let { File(it).name }} " +
                                    "boost=$pendingBoostDb limiter=$pendingLimiter " +
                                    "thr=$pendingThresholdDb pwr=${player.playWhenReady} " +
                                    "isPlaying=${player.isPlaying} pos=${player.currentPosition} dur=$dur",
                            )
                        }
                    }
                }

                override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                    Log.i(
                        DYN_TAG,
                        "PWR=$playWhenReady reason=$reason state=${stateName(player.playbackState)} " +
                            "isPlaying=${player.isPlaying} supp=${player.playbackSuppressionReason} " +
                            "pos=${player.currentPosition} dur=${player.duration}",
                    )
                }

                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    Log.i(
                        DYN_TAG,
                        "IS_PLAYING=$isPlaying pwr=${player.playWhenReady} " +
                            "state=${stateName(player.playbackState)} " +
                            "supp=${player.playbackSuppressionReason} " +
                            "pos=${player.currentPosition} dur=${player.duration}",
                    )
                }

                override fun onPlaybackSuppressionReasonChanged(playbackSuppressionReason: Int) {
                    Log.i(
                        DYN_TAG,
                        "SUPPRESSION=$playbackSuppressionReason pwr=${player.playWhenReady} " +
                            "state=${stateName(player.playbackState)} isPlaying=${player.isPlaying}",
                    )
                }

                override fun onAudioSessionIdChanged(audioSessionId: Int) {
                    Log.i(DYN_TAG, "AUDIO_SESSION id=$audioSessionId")
                }

                override fun onPlayerError(error: PlaybackException) {
                    stopPositionPolling()
                    val message = error.message ?: "Playback failed"
                    dynLog(
                        "ERROR code=${error.errorCodeName} msg=$message " +
                            "cause=${error.cause?.javaClass?.simpleName}:${error.cause?.message}",
                    )
                    _snapshot.value = _snapshot.value.copy(isPlaying = false, error = message)
                    _events.tryEmit(PlayerEvent.Failed(message, loadPath))
                }
            })
            exo = player
            dynLog("ExoPlayer created (Rust AudioProcessor attached)")
            player
        }.onFailure {
            dynLog("ExoPlayer create failed: ${it.message}")
        }.getOrNull()
    }

    override fun load(path: String, startPaused: Boolean) {
        onPlayerThread { loadOnPlayerThread(path, startPaused) }
    }

    private fun loadOnPlayerThread(path: String, startPaused: Boolean) {
        loadPath = path
        pendingPlay = !startPaused
        endEmitted = false
        stopPositionPolling()
        pushPlanToRust()
        val player = ensureExo() ?: run {
            _snapshot.value = PlayerSnapshot(
                currentPath = path,
                isPlaying = false,
                error = "ExoPlayer unavailable",
            )
            _events.tryEmit(PlayerEvent.Failed("ExoPlayer unavailable", path))
            return
        }
        Log.i(DYN_TAG, "LOAD path=${File(path).name} startPaused=$startPaused")
        _snapshot.value = PlayerSnapshot(currentPath = path, isPlaying = pendingPlay)
        val media = when {
            path.startsWith("content://") || path.startsWith("file://") ->
                MediaItem.fromUri(path)
            else -> MediaItem.fromUri(android.net.Uri.fromFile(File(path)))
        }
        runCatching {
            player.setMediaItem(media)
            player.volume = volume
            player.prepare()
            if (pendingPlay) {
                player.play()
                _snapshot.value = _snapshot.value.copy(isPlaying = true)
            } else {
                player.playWhenReady = false
            }
            Log.i(
                DYN_TAG,
                "LOAD_SUBMITTED state=${stateName(player.playbackState)} " +
                    "pwr=${player.playWhenReady} isPlaying=${player.isPlaying} " +
                    "pos=${player.currentPosition} dur=${player.duration}",
            )
        }.onFailure { e ->
            val message = e.message ?: "Cannot open file"
            dynLog("load FAILED: $message")
            _snapshot.value = _snapshot.value.copy(isPlaying = false, error = message)
            _events.tryEmit(PlayerEvent.Failed(message, path))
        }
    }

    override fun play() {
        pendingPlay = true
        onPlayerThread {
            val player = exo ?: return@onPlayerThread
            runCatching {
                val dur = player.duration
                val pos = player.currentPosition
                if (dur > 0 && pos >= dur - 250) {
                    endEmitted = true
                    stopPositionPolling()
                    _snapshot.value = _snapshot.value.copy(
                        isPlaying = false,
                        positionMs = dur,
                        durationMs = dur,
                    )
                    _events.tryEmit(PlayerEvent.Completed)
                    return@onPlayerThread
                }
                Log.i(
                    DYN_TAG,
                    "PLAY req state=${stateName(player.playbackState)} pwr=${player.playWhenReady} " +
                        "isPlaying=${player.isPlaying} pos=$pos dur=$dur",
                )
                player.play()
                _snapshot.value = _snapshot.value.copy(isPlaying = true)
                startPositionPolling()
            }.onFailure {
                _snapshot.value = _snapshot.value.copy(isPlaying = false)
            }
        }
    }

    override fun pause() {
        pendingPlay = false
        onPlayerThread {
            Log.i(
                DYN_TAG,
                "PAUSE req state=${exo?.let { stateName(it.playbackState) }} " +
                    "pos=${exo?.currentPosition}",
            )
            runCatching { exo?.pause() }
            _snapshot.value = _snapshot.value.copy(isPlaying = false)
            stopPositionPolling()
        }
    }

    override fun seekTo(positionMs: Long) {
        val target = positionMs.coerceAtLeast(0L)
        _snapshot.value = _snapshot.value.copy(positionMs = target)
        onPlayerThread {
            val p = exo
            Log.i(
                DYN_TAG,
                "SEEK req=$target state=${p?.let { stateName(it.playbackState) }} " +
                    "pwr=${p?.playWhenReady} isPlaying=${p?.isPlaying} " +
                    "pos=${p?.currentPosition} dur=${p?.duration}",
            )
            runCatching { p?.seekTo(target) }
        }
    }

    override fun setVolume(volume: Float) {
        this.volume = volume.coerceIn(0f, 1f)
        onPlayerThread { runCatching { exo?.volume = this.volume } }
    }

    override fun setLoudnessCorrection(
        boostDb: Float,
        enableLimiter: Boolean,
        limiterThresholdDb: Float,
    ) {
        pendingBoostDb = boostDb
        pendingLimiter = enableLimiter
        pendingThresholdDb = limiterThresholdDb.coerceIn(-24f, 0f)
        pushPlanToRust()
        dynLog(
            "setCorrection boost=$pendingBoostDb limiter=$pendingLimiter thr=$pendingThresholdDb",
        )
    }

    private fun pushPlanToRust() {
        val rc = DynamicBalancingAndroidRust.setGlobalFromPlan(
            pendingBoostDb,
            pendingLimiter,
            pendingThresholdDb,
        )
        dynLog(
            "rust plan makeup=${pendingBoostDb}dB limiter=$pendingLimiter " +
                "thr=${pendingThresholdDb}dB rc=$rc",
        )
    }

    private fun ensureGrPolling() {
        if (grJob?.isActive == true) return
        grJob = scope.launch {
            while (true) {
                delay(50)
                if (!DynamicBalancingAndroidRust.isAvailable) {
                    if (_reductionMeter.value != 0f) _reductionMeter.value = 0f
                    continue
                }
                val gr = audioProcessor.gainReductionDb().takeIf { it > 0f }
                    ?: DynamicBalancingAndroidRust.lastGainReductionDb()
                val norm = (gr / REDUCTION_METER_FULL_DB).coerceIn(0f, 1f)
                _reductionMeter.value = norm
                if (gr > 0.05f) {
                    val line =
                        "ExoPlayer+Rust makeup=${pendingBoostDb}dB " +
                            "limiter=$pendingLimiter thr=${pendingThresholdDb}dB · " +
                            "GR ${"%.1f".format(gr)}dB"
                    if (_dynamicsStatus.value != line) _dynamicsStatus.value = line
                }
            }
        }
    }

    private fun startPositionPolling() {
        if (positionJob?.isActive == true) return
        positionJob = scope.launch {
            var lastPollKey = ""
            var lastPos = -1L
            var samePosTicks = 0
            while (true) {
                val player = exo
                if (player != null) {
                    val pos = player.currentPosition
                    val dur = player.duration
                    val state = player.playbackState
                    val playing = player.isPlaying
                    val pwr = player.playWhenReady
                    val supp = player.playbackSuppressionReason
                    val atEos = dur > 0 && pos >= dur - 250
                    val forceEos = dur > 0 && pos >= dur - 50
                    if (!endEmitted &&
                        (state == Player.STATE_ENDED || (atEos && !playing) || forceEos)
                    ) {
                        endEmitted = true
                        _snapshot.value = _snapshot.value.copy(
                            isPlaying = false,
                            positionMs = if (dur > 0) dur else pos.coerceAtLeast(0L),
                            durationMs = if (dur > 0) dur else _snapshot.value.durationMs,
                        )
                        _events.tryEmit(PlayerEvent.Completed)
                        dynLog(
                            "EOS path=${loadPath?.let { File(it).name }} " +
                                "state=${stateName(state)} pos=$pos dur=$dur playing=$playing",
                        )
                        return@launch
                    }
                    val pollKey = "$state/$pwr/$playing/$supp"
                    if (pos == lastPos) samePosTicks++ else samePosTicks = 0
                    if (pollKey != lastPollKey || (samePosTicks > 0 && samePosTicks % 3 == 0)) {
                        lastPollKey = pollKey
                        Log.i(
                            DYN_TAG,
                            "POLL state=${stateName(state)} pwr=$pwr playing=$playing " +
                                "supp=$supp pos=$pos dur=$dur sameTicks=$samePosTicks",
                        )
                    }
                    lastPos = pos
                    _snapshot.value = _snapshot.value.copy(
                        positionMs = pos.coerceAtLeast(0L),
                        durationMs = if (dur > 0) dur else _snapshot.value.durationMs,
                        isPlaying = playing && state == Player.STATE_READY,
                    )
                }
                delay(400)
            }
        }
    }

    private fun stopPositionPolling() {
        positionJob?.cancel()
        positionJob = null
    }

    override fun reapplyPendingCorrection() {
        onPlayerThread { pushPlanToRust() }
    }

    override fun stop() {
        onPlayerThread {
            stopPositionPolling()
            runCatching {
                exo?.stop()
                exo?.clearMediaItems()
            }
            endEmitted = false
            _snapshot.value = PlayerSnapshot()
            dynLog("stop")
        }
    }

    override fun release() {
        onPlayerThread {
            stopPositionPolling()
            runCatching { exo?.release() }
            exo = null
            audioProcessor.reset()
            endEmitted = false
            _snapshot.value = PlayerSnapshot()
            _reductionMeter.value = 0f
            dynLog("release")
        }
    }

    companion object {
        private const val DYN_TAG = "SlotifyDyn"

        private fun stateName(state: Int): String = when (state) {
            Player.STATE_IDLE -> "IDLE"
            Player.STATE_BUFFERING -> "BUFFERING"
            Player.STATE_READY -> "READY"
            Player.STATE_ENDED -> "ENDED"
            else -> "UNKNOWN($state)"
        }
    }
}
