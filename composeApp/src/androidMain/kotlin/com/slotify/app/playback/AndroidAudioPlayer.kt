package com.slotify.app.playback

import android.media.MediaPlayer
import android.media.audiofx.AudioEffect
import android.media.audiofx.DynamicsProcessing
import android.media.audiofx.Visualizer
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.slotify.app.state.LIMITER_ATTACK_MS
import com.slotify.app.state.LIMITER_POST_GAIN_DB
import com.slotify.app.state.LIMITER_RATIO
import com.slotify.app.state.LIMITER_RELEASE_MS
import com.slotify.app.state.REDUCTION_METER_FULL_DB
import com.slotify.app.state.gainReductionDb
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

actual fun createAudioPlayer(): AudioPlayer = AndroidAudioPlayer()

/**
 * Android player over android.media.MediaPlayer — handles mp3/flac/ogg/m4a/wav
 * natively. Position is polled while playing (MediaPlayer has no time events).
 *
 * **All MediaPlayer / audiofx calls run on the main thread.** MediaPlayer is
 * not thread-safe: lock-screen seekTo used to race load/reset from a background
 * dispatcher and could deadlock the native player (UI + audio hard-freeze).
 *
 * Dynamics: Android's built-in [DynamicsProcessing] (input gain + optional
 * limiter) attached to the MediaPlayer session. Attach outcomes are non-silent:
 * logcat tag `SlotifyDyn` + [dynamicsStatus].
 */
class AndroidAudioPlayer : AudioPlayer {

    private val player = MediaPlayer()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var pollJob: Job? = null
    private var meterJob: Job? = null
    private var pendingPlay = true
    private var pendingBoostDb = 0f
    private var pendingLimiter = false
    private var pendingLimiterThresholdDb = 0f
    private var dynamics: DynamicsProcessing? = null
    private var dynamicsLimiterOn = false
    private var visualizer: Visualizer? = null
    /** Bumped on every [load] so late native errors cannot blame the next track. */
    private var loadGen = 0
    private var loadPath: String? = null
    /**
     * Async seek target. MediaPlayer.seekTo does not move currentPosition until
     * the native seek finishes — the 400 ms poll would otherwise push the
     * pre-seek position back to the lock screen and the scrubber snaps back.
     */
    @Volatile
    private var seekHoldTarget: Long? = null
    @Volatile
    private var seekHoldDeadlineMs: Long = 0L
    /** Coalesce lock-screen scrub bursts into one native seek. */
    private var seekDebounceJob: Job? = null

    private val _snapshot = MutableStateFlow(PlayerSnapshot())
    override val snapshot: StateFlow<PlayerSnapshot> = _snapshot.asStateFlow()

    private val _events = MutableSharedFlow<PlayerEvent>(
        extraBufferCapacity = 8,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    override val events: SharedFlow<PlayerEvent> = _events.asSharedFlow()

    private val _reductionMeter = MutableStateFlow(0f)
    /** 0..1 — how far the monitored peak sits above the limiter threshold. */
    override val reductionMeter: StateFlow<Float> = _reductionMeter.asStateFlow()

    private val _dynamicsStatus = MutableStateFlow("Dynamics: idle")
    override val dynamicsStatus: StateFlow<String> = _dynamicsStatus.asStateFlow()

    private fun dynLog(msg: String) {
        Log.i(DYN_TAG, msg)
        _dynamicsStatus.value = msg
    }

    /**
     * Run [block] on the thread that owns [player] (main). Never call MediaPlayer
     * from Dispatchers.Default/IO — that is what froze the device on lock-screen seek.
     */
    private fun onPlayerThread(block: () -> Unit) {
        // ALWAYS post — running setDataSource on Main inside a click froze
        // Radio / play-from-UI for the whole prepare (disk + MediaPlayer).
        mainHandler.post(block)
    }

    init {
        // Keep the CPU partially awake while preparing/playing so start still
        // works with the screen locked (Doze / deep sleep on older phones).
        runCatching {
            val ctx = com.slotify.app.data.androidAppContext
            if (ctx != null) {
                player.setWakeMode(ctx, android.os.PowerManager.PARTIAL_WAKE_LOCK)
            }
        }
        player.setOnPreparedListener {
            _snapshot.value = _snapshot.value.copy(
                durationMs = player.duration.toLong(),
                error = null,
            )
            if (pendingPlay) {
                player.start()
                // Must flip isPlaying here — prepareAsync leaves it false, so the
                // playlist Stop button never appeared until a second click.
                _snapshot.value = _snapshot.value.copy(isPlaying = true)
            } else {
                _snapshot.value = _snapshot.value.copy(isPlaying = false)
            }
            dynLog(
                "onPrepared sid=${safeSid()} " +
                    "boost=${fmtDb(pendingBoostDb)} limiter=$pendingLimiter " +
                    "thr=${fmtDb(pendingLimiterThresholdDb)}",
            )
            applyDynamics()
            ensureMeter()
            startPositionPolling()
        }
        player.setOnCompletionListener {
            stopPositionPolling()
            stopMeter()
            _snapshot.value = _snapshot.value.copy(
                isPlaying = false,
                positionMs = _snapshot.value.durationMs,
            )
            _events.tryEmit(PlayerEvent.Completed)
        }
        installErrorListener()
    }

    /**
     * Re-bound on every [load] with a generation token. A prepare/error from
     * the previous file can land after we already advanced — without the gen
     * check it reported the *new* path as failed and self-heal quarantined it.
     */
    private fun installErrorListener() {
        val gen = loadGen
        val path = loadPath
        player.setOnErrorListener { _, what, extra ->
            if (gen != loadGen) return@setOnErrorListener true
            stopPositionPolling()
            stopMeter()
            val message = "Playback failed (what=$what extra=$extra)"
            _snapshot.value = _snapshot.value.copy(isPlaying = false, error = message)
            _events.tryEmit(PlayerEvent.Failed(message, path))
            true
        }
    }

    override fun load(path: String, startPaused: Boolean) {
        // Gen/path must advance on the player thread with reset/prepareAsync.
        onPlayerThread { loadOnPlayerThread(path, startPaused) }
    }

    private fun loadOnPlayerThread(path: String, startPaused: Boolean) {
        loadGen++
        loadPath = path
        val gen = loadGen
        pendingPlay = !startPaused
        seekHoldTarget = null
        seekDebounceJob?.cancel()
        stopPositionPolling()
        stopMeter()
        clearDynamics("load")
        installErrorListener()
        runCatching {
            // Context may have been null at construction (player is created
            // before Activity attaches) — bind wake mode before every prepare.
            runCatching {
                com.slotify.app.data.androidAppContext?.let {
                    player.setWakeMode(it, android.os.PowerManager.PARTIAL_WAKE_LOCK)
                }
            }
            player.reset()
            when {
                path.startsWith("content://") -> {
                    val ctx = com.slotify.app.data.androidAppContext
                        ?: error("Android context not ready")
                    player.setDataSource(ctx, android.net.Uri.parse(path))
                }
                else -> player.setDataSource(path)
            }
            _snapshot.value = PlayerSnapshot(
                currentPath = path,
                isPlaying = pendingPlay,
            )
            dynLog("load sid=${safeSid()} prepareAsync…")
            player.prepareAsync()
        }.onFailure { e ->
            if (gen != loadGen) return@onFailure
            val message = e.message ?: "Cannot open file"
            dynLog("load FAILED: $message")
            _snapshot.value = _snapshot.value.copy(isPlaying = false, error = message)
            _events.tryEmit(PlayerEvent.Failed(message, path))
        }
    }

    override fun play() {
        pendingPlay = true
        onPlayerThread {
            runCatching {
                // At EOS, start() would rewind and replay the same song —
                // AppState watchdog/Completed must advance instead.
                val dur = player.duration
                val pos = player.currentPosition
                if (dur > 0 && pos >= dur - 250) {
                    _snapshot.value = _snapshot.value.copy(isPlaying = false)
                    _events.tryEmit(PlayerEvent.Completed)
                    return@onPlayerThread
                }
                player.start()
                _snapshot.value = _snapshot.value.copy(isPlaying = true)
                startPositionPolling()
                ensureMeter()
            }.onFailure {
                _snapshot.value = _snapshot.value.copy(isPlaying = false)
            }
        }
    }

    override fun pause() {
        pendingPlay = false
        onPlayerThread {
            runCatching { player.pause() }
            _snapshot.value = _snapshot.value.copy(isPlaying = false)
            stopPositionPolling()
            stopMeter()
        }
    }

    override fun seekTo(positionMs: Long) {
        val target = positionMs.coerceAtLeast(0L)
        // Optimistic UI position immediately (snapshot is thread-safe).
        seekHoldTarget = target
        seekHoldDeadlineMs = SystemClock.uptimeMillis() + SEEK_HOLD_MS
        _snapshot.value = _snapshot.value.copy(positionMs = target)
        // Scrub gestures emit a burst of onSeekTo — only issue one native seek.
        seekDebounceJob?.cancel()
        seekDebounceJob = scope.launch {
            delay(SEEK_DEBOUNCE_MS)
            val latest = seekHoldTarget ?: return@launch
            onPlayerThread {
                runCatching {
                    player.setOnSeekCompleteListener {
                        if (seekHoldTarget == latest) seekHoldTarget = null
                    }
                    player.seekTo(latest.toInt())
                }
            }
        }
    }

    override fun setVolume(volume: Float) {
        val v = volume.coerceIn(0f, 1f)
        onPlayerThread { runCatching { player.setVolume(v, v) } }
    }

    override fun setLoudnessCorrection(
        boostDb: Float,
        enableLimiter: Boolean,
        limiterThresholdDb: Float,
    ) {
        pendingBoostDb = boostDb
        pendingLimiter = enableLimiter
        pendingLimiterThresholdDb = limiterThresholdDb.coerceIn(-24f, 0f)
        dynLog(
            "setCorrection boost=${fmtDb(pendingBoostDb)} " +
                "limiter=$pendingLimiter thr=${fmtDb(pendingLimiterThresholdDb)} " +
                "sid=${safeSid()}",
        )
        onPlayerThread {
            applyDynamics()
            if (pendingLimiter && _snapshot.value.isPlaying) {
                ensureMeter()
            } else if (!pendingLimiter) {
                stopMeter()
            }
        }
    }

    private fun clearDynamics(reason: String) {
        val hadDx = dynamics != null
        runCatching { dynamics?.release() }
        dynamics = null
        dynamicsLimiterOn = false
        if (hadDx) {
            dynLog("clearDynamics ($reason)")
        }
    }

    private fun needsDynamics(): Boolean =
        pendingLimiter || pendingBoostDb > 0.01f || pendingBoostDb < -0.01f

    // Limiter(inUse, enabled, linkGroup, attackMs, releaseMs, ratio, thresholdDb, postGainDb)
    private fun buildLimiter(): DynamicsProcessing.Limiter =
        DynamicsProcessing.Limiter(
            true,
            true,
            0,
            LIMITER_ATTACK_MS,
            LIMITER_RELEASE_MS,
            LIMITER_RATIO,
            pendingLimiterThresholdDb,
            LIMITER_POST_GAIN_DB,
        )

    private fun safeSid(): Int =
        runCatching { player.audioSessionId }.getOrDefault(-1)

    private fun fmtDb(v: Float): String {
        val whole = v.toInt()
        val tenths = (((v - whole) * 10f) + 0.5f).toInt().coerceIn(0, 9)
        return if (v < 0 && whole == 0) "-0.$tenths" else "$whole.$tenths"
    }

    private fun applyDynamics() {
        if (android.os.Build.VERSION.SDK_INT < 28) {
            dynLog("skip DynamicsProcessing: SDK ${android.os.Build.VERSION.SDK_INT} < 28")
            return
        }
        if (!needsDynamics()) {
            clearDynamics("neutral")
            dynLog("neutral (no boost/limit) — effect cleared")
            return
        }
        applyBuiltinDynamics()
    }

    private fun applyBuiltinDynamics() {
        val existing = dynamics
        if (existing != null) {
            val ok = runCatching {
                if (pendingLimiter != dynamicsLimiterOn) return@runCatching false
                existing.setInputGainAllChannelsTo(pendingBoostDb.coerceIn(-24f, 24f))
                if (pendingLimiter) {
                    existing.setLimiterAllChannelsTo(buildLimiter())
                }
                if (existing.setEnabled(true) != AudioEffect.SUCCESS) {
                    return@runCatching false
                }
                true
            }.getOrElse { e ->
                dynLog("builtin update error: ${e.message}")
                false
            }
            if (ok) {
                dynLog(
                    "builtin update ok boost=${fmtDb(pendingBoostDb)} " +
                        "limiter=$pendingLimiter thr=${fmtDb(pendingLimiterThresholdDb)} " +
                        "control=${runCatching { existing.hasControl() }.getOrDefault(false)} " +
                        "enabled=${runCatching { existing.getEnabled() }.getOrDefault(false)} " +
                        "gain0=${runCatching { existing.getInputGainByChannelIndex(0) }.getOrDefault(Float.NaN)}",
                )
                return
            }
            clearDynamics("builtin-recreate")
        }
        createBuiltinDynamics()
    }

    private fun createBuiltinDynamics() {
        val sid = safeSid()
        if (sid <= 0) {
            dynLog("builtin SKIP: invalid session sid=$sid")
            return
        }
        // Docs: null cfg → engine default configuration; binds to this session's
        // MediaPlayer/AudioTrack. Do not hand-build a Config here — that is what
        // the engine rejected with "bad parameter value".
        val dpp = runCatching { DynamicsProcessing(0, sid, null) }.getOrElse { e ->
            dynLog("builtin FAIL sid=$sid: ${e.message}")
            return
        }
        val setEn = dpp.setEnabled(true)
        if (setEn != AudioEffect.SUCCESS) {
            dpp.release()
            dynLog("builtin FAIL sid=$sid: setEnabled=$setEn")
            return
        }
        dynamics = dpp
        dynamicsLimiterOn = pendingLimiter
        runCatching {
            dpp.setInputGainAllChannelsTo(pendingBoostDb.coerceIn(-24f, 24f))
            if (pendingLimiter) {
                dpp.setLimiterAllChannelsTo(buildLimiter())
            }
        }.onFailure { dynLog("builtin param apply failed (attached anyway): ${it.message}") }
        val lim = if (pendingLimiter) {
            runCatching {
                val l = dpp.getLimiterByChannelIndex(0)
                "inUse=${l.isInUse} en=${l.isEnabled} thr=${l.threshold} " +
                    "ratio=${l.ratio} post=${l.postGain}"
            }.getOrDefault("limiter-read-fail")
        } else {
            "limiter=off"
        }
        dynLog(
            "builtin OK sid=$sid control=${runCatching { dpp.hasControl() }.getOrDefault(false)} " +
                "enabled=${runCatching { dpp.getEnabled() }.getOrDefault(false)} " +
                "gain0=${runCatching { dpp.getInputGainByChannelIndex(0) }.getOrDefault(Float.NaN)} " +
                "$lim",
        )
    }

    // ── Reduction meter (Visualizer peak vs limiter threshold) ────────

    private fun ensureMeter() {
        if (!pendingLimiter) return
        if (meterJob?.isActive == true) return
        val sid = safeSid()
        if (sid <= 0) return
        runCatching {
            val v = Visualizer(sid)
            v.setMeasurementMode(Visualizer.MEASUREMENT_MODE_PEAK_RMS)
            v.setEnabled(true)
            visualizer = v
        }.onFailure {
            visualizer = null
            _reductionMeter.value = 0f
            return
        }
        val v = visualizer ?: return
        meterJob = scope.launch {
            val m = Visualizer.MeasurementPeakRms()
            while (true) {
                delay(50)
                val code = runCatching { v.getMeasurementPeakRms(m) }.getOrDefault(-1)
                if (code != Visualizer.SUCCESS) continue
                // mPeak is millibels (100 mB = 1 dB) below full scale.
                val peakDb = m.mPeak / 100f
                if (!pendingLimiter) {
                    _reductionMeter.value = 0f
                    continue
                }
                _reductionMeter.value =
                    (gainReductionDb(peakDb, pendingLimiterThresholdDb, LIMITER_RATIO) /
                        REDUCTION_METER_FULL_DB).coerceIn(0f, 1f)
            }
        }
    }

    private fun stopMeter() {
        meterJob?.cancel()
        meterJob = null
        runCatching { visualizer?.release() }
        visualizer = null
        _reductionMeter.value = 0f
    }

    override fun stop() {
        onPlayerThread {
            seekHoldTarget = null
            seekDebounceJob?.cancel()
            stopPositionPolling()
            stopMeter()
            clearDynamics("stop")
            runCatching {
                player.stop()
                player.reset()
            }
            _snapshot.value = PlayerSnapshot()
            dynLog("stop")
        }
    }

    override fun release() {
        onPlayerThread {
            seekDebounceJob?.cancel()
            stopPositionPolling()
            stopMeter()
            clearDynamics("release")
            runCatching { player.release() }
            _snapshot.value = PlayerSnapshot()
            dynLog("release")
        }
    }

    private fun startPositionPolling() {
        if (pollJob?.isActive == true) return
        pollJob = scope.launch {
            while (true) {
                val hold = seekHoldTarget
                val hardwarePos = runCatching { player.currentPosition.toLong() }.getOrNull()
                val pos = resolvePosition(hold, hardwarePos)
                if (pos != null) {
                    _snapshot.value = _snapshot.value.copy(
                        positionMs = pos,
                        durationMs = runCatching { player.duration.toLong() }
                            .getOrDefault(_snapshot.value.durationMs),
                    )
                }
                delay(400)
            }
        }
    }

    /**
     * While a seek is in flight, report the target — not [hardwarePos] — so
     * the lock-screen scrubber does not jump back to the pre-seek position.
     * Drop the hold when native catches up, the one-shot listener fires, or
     * [SEEK_HOLD_MS] elapses.
     */
    private fun resolvePosition(hold: Long?, hardwarePos: Long?): Long? {
        if (hold == null) return hardwarePos
        val now = SystemClock.uptimeMillis()
        if (now >= seekHoldDeadlineMs) {
            seekHoldTarget = null
            return hardwarePos
        }
        if (hardwarePos != null && kotlin.math.abs(hardwarePos - hold) <= SEEK_CATCHUP_TOLERANCE_MS) {
            seekHoldTarget = null
            return hardwarePos
        }
        return hold
    }

    private fun stopPositionPolling() {
        pollJob?.cancel()
        pollJob = null
    }

    private companion object {
        const val DYN_TAG = "SlotifyDyn"
        const val SEEK_HOLD_MS = 2_000L
        const val SEEK_CATCHUP_TOLERANCE_MS = 400L
        const val SEEK_DEBOUNCE_MS = 80L
    }
}
