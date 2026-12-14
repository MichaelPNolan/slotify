package com.slotify.app.playback

import com.slotify.app.loudness.DynamicBalancingLinux
import com.slotify.app.loudness.REDUCTION_METER_FULL_DB
import com.slotify.app.loudness.vlcDynamicsMediaOptions
import com.slotify.app.loudness.vlcDynamicsStatus
import com.slotify.app.loudness.vlcRustDynamicsMediaOptions
import com.slotify.app.loudness.vlcRustDynamicsStatus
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
import com.sun.jna.Native
import uk.co.caprica.vlcj.factory.MediaPlayerFactory
import uk.co.caprica.vlcj.factory.discovery.NativeDiscovery
import uk.co.caprica.vlcj.player.base.MediaPlayer
import uk.co.caprica.vlcj.player.base.MediaPlayerEventAdapter
import java.io.File

actual fun createAudioPlayer(): AudioPlayer = VlcAudioPlayer()

/**
 * Desktop player backed by system VLC via vlcj.
 *
 * Dynamics PLATFORM: [DynamicBalancingLinux] sets `audio-filter` + gain/compressor.
 * Dynamics RUST: same host, filter `slotify_dynamics` → slotify-dynamic-processor
 * (combined GR polled into [reductionMeter]).
 */
class VlcAudioPlayer : AudioPlayer {

    private val factory = createVlcFactory()
    private val player: MediaPlayer = factory.mediaPlayers().newMediaPlayer()
    // Desktop has no Dispatchers.Main (no kotlinx-coroutines-android / swing).
    // Same choice as Main.kt: Default is the UI-safe fallback here.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var reapplyJob: Job? = null
    private var grJob: Job? = null

    private companion object {
        /**
         * VLC 3 dropped `--plugin-path`. User plugins live under
         * `~/.local/lib/vlc/plugins`; expose them via `VLC_PLUGIN_PATH`
         * **before** the first libvlc init (setenv on this process).
         */
        fun ensureVlcPluginEnv() {
            val home = System.getProperty("user.home") ?: ""
            val userPlugins = File(home, ".local/lib/vlc/plugins").absolutePath
            val audioFilterDir = File(userPlugins, "audio_filter").absolutePath
            if (!File(userPlugins).isDirectory) return
            // Include both the plugins root (category dirs) and audio_filter
            // (direct .so) — VLC 3 scans either layout depending on build.
            val wanted = listOf(userPlugins, audioFilterDir).filter { File(it).isDirectory }
            val existing = System.getenv("VLC_PLUGIN_PATH")
            val parts = buildList {
                wanted.forEach { add(it) }
                existing?.split(':')?.filter { it.isNotBlank() }?.forEach { add(it) }
            }.distinct()
            val path = parts.joinToString(":")
            runCatching {
                val libc = Native.load("c", LibC::class.java)
                libc.setenv("VLC_PLUGIN_PATH", path, 1)
                println("VLC_PLUGIN_PATH=$path")
                // Confirm VLC can see the module name after env is set.
                val so = File(audioFilterDir, "libslotify_dynamics_plugin.so")
                println(
                    "slotify_dynamics plugin: " +
                        (if (so.isFile) "found ${so.absolutePath}" else "MISSING"),
                )
                // Fresh log per process — never mix with tests/old sessions.
                runCatching { File("/tmp/slotify_dyn.log").writeText("") }
            }.onFailure {
                println("VLC_PLUGIN_PATH setenv failed: ${it.message}")
            }
        }

        private interface LibC : com.sun.jna.Library {
            fun setenv(name: String, value: String, overwrite: Int): Int
        }

        fun createVlcFactory(): MediaPlayerFactory {
            // Order is load-bearing (proven: VlcNoDiscoveryFirstTest vs RustPathTest):
            // 1) NativeDiscovery().discover() FIRST (vlcj binds native VLC)
            // 2) then setenv VLC_PLUGIN_PATH
            // 3) then MediaPlayerFactory()/libvlc_new
            // Reversing (1) and (2) leaves module_find(slotify_dynamics)=false
            // and aout logs "cannot add user audio filter".
            runCatching { NativeDiscovery().discover() }.onFailure {
                VlcAttachTrace.log("stage0_discover", "failed: ${it.message}")
            }
            VlcAttachTrace.log("stage1_env", "before ensureVlcPluginEnv")
            ensureVlcPluginEnv()
            val home = System.getProperty("user.home") ?: ""
            val so = File(home, ".local/lib/vlc/plugins/audio_filter/libslotify_dynamics_plugin.so")
            VlcAttachTrace.log(
                "stage2_plugin",
                "exists=${so.isFile} path=${so.absolutePath} " +
                    "java getenv VLC_PLUGIN_PATH=${System.getenv("VLC_PLUGIN_PATH")}",
            )
            VlcAttachTrace.log("stage3_factory", "MediaPlayerFactory() starting")
            val f = MediaPlayerFactory()
            VlcAttachTrace.log("stage3_factory", "MediaPlayerFactory() done")
            VlcAttachTrace.moduleInBank("slotify_dynamics")
            return f
        }
    }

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
        val ptr = player.mediaPlayerInstance().pointer
        VlcAttachTrace.log(
            "stage5_push",
            "mpPtr=$ptr rust=${DynamicBalancingLinux.useRustEngine} " +
                "rustAvail=${DynamicBalancingLinux.isRustAvailable} " +
                "boost=$pendingBoostDb limiter=$pendingLimiter thr=$pendingThresholdDb",
        )
        val ok = DynamicBalancingLinux.apply(
            ptr,
            pendingBoostDb,
            pendingLimiter,
            pendingThresholdDb,
        )
        VlcAttachTrace.log("stage5_push", "apply=$ok")
        val rustOn = DynamicBalancingLinux.useRustEngine
        _dynamicsStatus.value = when {
            rustOn && !DynamicBalancingLinux.isRustAvailable ->
                vlcRustDynamicsStatus(
                    pendingBoostDb,
                    pendingLimiter,
                    pendingThresholdDb,
                    pluginAvailable = false,
                )
            rustOn -> {
                val base = vlcRustDynamicsStatus(
                    pendingBoostDb,
                    pendingLimiter,
                    pendingThresholdDb,
                    pluginAvailable = true,
                )
                if (ok) {
                    // Live GR in the status line so metering is visible in Settings.
                    val gr = DynamicBalancingLinux.rustGainReductionDb()
                    if (gr > 0.05f) "$base · GR ${"%.1f".format(gr)}dB" else base
                } else {
                    "$base · plan not applied"
                }
            }
            else -> {
                val base = vlcDynamicsStatus(
                    pendingBoostDb,
                    pendingLimiter,
                    pendingThresholdDb,
                )
                if (ok) base else "$base · vars unavailable"
            }
        }
        ensureGrPolling()
    }

    /** Poll Rust combined GR into [reductionMeter] while playing (platform = 0). */
    private fun ensureGrPolling() {
        if (grJob?.isActive == true) return
        grJob = scope.launch {
            while (true) {
                delay(50)
                if (!DynamicBalancingLinux.useRustEngine) {
                    if (_reductionMeter.value != 0f) _reductionMeter.value = 0f
                    continue
                }
                val gr = DynamicBalancingLinux.rustGainReductionDb()
                val norm = (gr / REDUCTION_METER_FULL_DB).coerceIn(0f, 1f)
                _reductionMeter.value = norm
                // Keep Settings status showing live GR (user confirmation path).
                if (gr > 0.05f) {
                    val base = vlcRustDynamicsStatus(
                        pendingBoostDb,
                        pendingLimiter,
                        pendingThresholdDb,
                        pluginAvailable = DynamicBalancingLinux.isRustAvailable,
                    )
                    val line = "$base · GR ${"%.1f".format(gr)}dB"
                    if (_dynamicsStatus.value != line) {
                        _dynamicsStatus.value = line
                    }
                }
            }
        }
    }

    private fun mediaDynamicsOptions(): Array<String> {
        val opts = if (DynamicBalancingLinux.useRustEngine) {
            vlcRustDynamicsMediaOptions(
                pendingBoostDb,
                pendingLimiter,
                pendingThresholdDb,
            ).toTypedArray()
        } else {
            vlcDynamicsMediaOptions(
                pendingBoostDb,
                pendingLimiter,
                pendingThresholdDb,
            ).toTypedArray()
        }
        VlcAttachTrace.log(
            "stage6_opts",
            "rust=${DynamicBalancingLinux.useRustEngine} opts=${opts.toList()}",
        )
        return opts
    }

    override fun load(path: String, startPaused: Boolean) {
        reapplyJob?.cancel()
        reapplyJob = null
        loadGen++
        loadedPath = path
        errorPath = path
        errorGen = loadGen
        _snapshot.value = PlayerSnapshot(currentPath = path)
        VlcAttachTrace.log("stage7_load", "path=$path startPaused=$startPaused")
        // Must run before play: var_Set audio-filter while the aout is created.
        pushDynamicsConfig()
        val opts = mediaDynamicsOptions()
        VlcAttachTrace.log("stage7_play", "play opts=${opts.toList()}")
        if (startPaused) {
            player.media().startPaused(path, *opts)
        } else {
            player.media().play(path, *opts)
        }
        ensureGrPolling()
        // Surface filter attach on the app console (not only VLC stderr).
        scope.launch {
            delay(800)
            val dyn = runCatching { File("/tmp/slotify_dyn.log").readText() }.getOrDefault("")
            if (dyn.isNotBlank()) {
                println("SlotifyDyn log:\n$dyn")
            }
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
        // Live push: Custom gain must reach the Rust global params **now**,
        // not only after the debounced media reload.
        pushDynamicsConfig()
        ensureGrPolling()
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
        val opts = mediaDynamicsOptions()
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
        grJob?.cancel()
        grJob = null
        runCatching { player.release() }
        runCatching { factory.release() }
        loadedPath = null
        _snapshot.value = PlayerSnapshot()
    }
}
