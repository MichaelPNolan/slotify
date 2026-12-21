package com.slotify.app.playback

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.slotify.app.data.androidAppContext

actual fun createSystemMediaControls(
    onPlayPause: () -> Unit,
    onNext: () -> Unit,
    onPrevious: () -> Unit,
    onSeekTo: (Long) -> Unit,
    onStop: () -> Unit,
): SystemMediaControls {
    val ctx = androidAppContext ?: return NoopSystemMediaControls
    return AndroidSystemMediaControls(ctx, onPlayPause, onNext, onPrevious, onSeekTo, onStop)
}

private object NoopSystemMediaControls : SystemMediaControls {
    override fun update(state: SystemMediaState) {}
    override fun release() {}
}

/**
 * Lock-screen / media-notification controls via a framework [MediaSession]
 * around the app's existing MediaPlayer — playback itself is never touched.
 * Also pauses playback when a Bluetooth output disappears so audio cannot
 * fall through to the phone speakers mid-song.
 *
 * While a track is loaded, the media notification is owned by
 * [PlaybackService] (foreground) so prepare/start still run with the screen
 * locked on devices that freeze cached processes.
 */
private class AndroidSystemMediaControls(
    context: Context,
    private val onPlayPause: () -> Unit,
    private val onNext: () -> Unit,
    private val onPrevious: () -> Unit,
    private val onSeekTo: (Long) -> Unit,
    private val onStop: () -> Unit,
) : SystemMediaControls {

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val notificationManager =
        appContext.getSystemService(NotificationManager::class.java)

    private var last = SystemMediaState()
    private var serviceBound = false
    /** After an explicit seek, ignore stale position pushes for a short window. */
    private var seekBarrierAtMs = 0L
    private var seekBarrierPosMs = 0L
    private var seekUiJob: Runnable? = null
    private var seekUiGeneration = 0

    private val session = MediaSession(appContext, "Slotify").apply {
        setFlags(
            MediaSession.FLAG_HANDLES_MEDIA_BUTTONS or
                MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS,
        )
        setCallback(object : MediaSession.Callback() {
            // Qualified invokes: unqualified onSeekTo/onStop resolve to *this*
            // override (self-recursion) and never reach the app callbacks.
            override fun onPlay() {
                mainHandler.post { if (!last.isPlaying) onPlayPause() }
            }

            override fun onPause() {
                mainHandler.post { if (last.isPlaying) onPlayPause() }
            }

            // Bluetooth / car-stereo play-pause button sends KEYCODE_MEDIA_PLAY_PAUSE;
            // default Callback.onPlayPause() is a no-op unless overridden.
            override fun onPlayPause() {
                mainHandler.post(onPlayPause)
            }

            override fun onSkipToNext() {
                mainHandler.post(onNext)
            }

            override fun onSkipToPrevious() {
                mainHandler.post(onPrevious)
            }

            // Some Bluetooth devices / car stereos send FAST_FORWARD/REWIND for
            // next/previous instead of NEXT/PREVIOUS.
            override fun onFastForward() {
                mainHandler.post(onNext)
            }

            override fun onRewind() {
                mainHandler.post(onPrevious)
            }

            override fun onSeekTo(posMs: Long) {
                // Coalesce scrub bursts — one seek + one PlaybackState per gesture.
                seekUiJob?.let { mainHandler.removeCallbacks(it) }
                seekUiGeneration++
                val gen = seekUiGeneration
                val job = Runnable {
                    if (seekUiGeneration != gen) return@Runnable
                    seekUiJob = null
                    this@AndroidSystemMediaControls.onSeekTo(posMs)
                    if (last.title.isNotEmpty()) {
                        last = last.copy(positionMs = posMs)
                        seekBarrierAtMs = android.os.SystemClock.uptimeMillis()
                        seekBarrierPosMs = posMs
                        publishPlaybackState(last)
                    }
                }
                seekUiJob = job
                mainHandler.postDelayed(job, SEEK_UI_DEBOUNCE_MS)
            }

            override fun onStop() {
                mainHandler.post(this@AndroidSystemMediaControls.onStop)
            }
        })
    }

    // Notification shade buttons → same paths as MediaSession callbacks.
    private val actionReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            when (intent?.action) {
                ACTION_PLAY_PAUSE -> mainHandler.post { onPlayPause() }
                ACTION_NEXT -> mainHandler.post(onNext)
                ACTION_PREVIOUS -> mainHandler.post(onPrevious)
            }
        }
    }

    // Bluetooth disconnect mid-song → pause only on SUSTAINED loss (grace window),
    // so brief momentary A2DP/SCO flaps (signal pulse, reconnect handshake) do
    // not stop playback. Audio may fall back to the speaker during the grace
    // window and resumes BT automatically when the headset reconnects.
    // Sustained disconnect / BT toggle-off / headset out of range stays paused
    // after BT_PAUSE_GRACE_MS so audio never keeps blasting on the phone
    // speaker. Only A2DP/SCO (actual audio outputs). BLE headset types often
    // flap when the screen turns off — pausing those froze Radio on lock (2026-12-09).
    private val audioManager = appContext.getSystemService(AudioManager::class.java)
    private var btPauseJob: Runnable? = null

    private fun isBluetoothAudioOutput(type: Int): Boolean {
        return type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
            type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
    }

    private fun bluetoothOutputPresent(): Boolean {
        return audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .any { isBluetoothAudioOutput(it.type) }
    }

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
            val bluetoothGone = removedDevices.any { isBluetoothAudioOutput(it.type) }
            if (!bluetoothGone || !last.isPlaying) return
            // Debounce: only pause if Bluetooth stays gone past the grace window.
            if (btPauseJob != null) return
            val job = Runnable {
                if (last.isPlaying && !bluetoothOutputPresent()) {
                    onPlayPause()
                }
            }
            btPauseJob = job
            mainHandler.postDelayed(job, BT_PAUSE_GRACE_MS)
        }

        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
            if (addedDevices.any { isBluetoothAudioOutput(it.type) }) {
                // Momentary flap recovered within grace window — keep playing.
                btPauseJob?.let { mainHandler.removeCallbacks(it) }
                btPauseJob = null
            }
        }
    }

    init {
        audioManager.registerAudioDeviceCallback(deviceCallback, mainHandler)
        runCatching {
            if (Build.VERSION.SDK_INT >= 33) {
                appContext.registerReceiver(
                    actionReceiver,
                    IntentFilter().apply {
                        addAction(ACTION_PLAY_PAUSE)
                        addAction(ACTION_NEXT)
                        addAction(ACTION_PREVIOUS)
                    },
                    Context.RECEIVER_NOT_EXPORTED,
                )
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                appContext.registerReceiver(
                    actionReceiver,
                    IntentFilter().apply {
                        addAction(ACTION_PLAY_PAUSE)
                        addAction(ACTION_NEXT)
                        addAction(ACTION_PREVIOUS)
                    },
                )
            }
        }.onFailure { Log.w("SlotifyMedia", "action receiver: ${it.message}") }
    }

    override fun update(state: SystemMediaState) {
        mainHandler.post { apply(state) }
    }

    private fun apply(stateIn: SystemMediaState) {
        val old = last
        // Drop pre-seek position packets that were already on the main queue.
        val state = if (android.os.SystemClock.uptimeMillis() - seekBarrierAtMs < SEEK_BARRIER_MS) {
            stateIn.copy(positionMs = seekBarrierPosMs)
        } else {
            stateIn
        }
        last = state
        if (state.title.isEmpty()) {
            session.isActive = false
            if (serviceBound) {
                serviceBound = false
                PlaybackService.stop(appContext)
            }
            notificationManager.cancel(PlaybackService.NOTIFICATION_ID)
            return
        }
        session.setMetadata(
            MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, state.title)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, state.artist)
                .putLong(MediaMetadata.METADATA_KEY_DURATION, state.durationMs)
                .build(),
        )
        publishPlaybackState(state)
        session.setActive(true)
        val artistLine =
            if (state.radioMode && state.artist.isNotEmpty()) "Radio mode · ${state.artist}"
            else if (state.radioMode) "Radio mode"
            else state.artist
        // Repost on real changes; also if the foreground service died while a
        // track is still loaded (position-only ticks used to never restart it).
        val serviceDead = !serviceBound || !FgState.running
        if (old.title != state.title ||
            old.artist != state.artist ||
            old.radioMode != state.radioMode ||
            old.isPlaying != state.isPlaying ||
            serviceDead
        ) {
            postNotification(state, artistLine)
        }
    }

    private fun publishPlaybackState(state: SystemMediaState) {
        session.setPlaybackState(
            PlaybackState.Builder()
                .setActions(
                    PlaybackState.ACTION_PLAY or
                        PlaybackState.ACTION_PAUSE or
                        PlaybackState.ACTION_PLAY_PAUSE or
                        PlaybackState.ACTION_SKIP_TO_NEXT or
                        PlaybackState.ACTION_SKIP_TO_PREVIOUS or
                        PlaybackState.ACTION_SEEK_TO or
                        PlaybackState.ACTION_FAST_FORWARD or
                        PlaybackState.ACTION_REWIND or
                        PlaybackState.ACTION_STOP,
                )
                .setState(
                    if (state.isPlaying) PlaybackState.STATE_PLAYING
                    else PlaybackState.STATE_PAUSED,
                    state.positionMs,
                    if (state.isPlaying) 1f else 0f,
                )
                .build(),
        )
    }

    private fun postNotification(state: SystemMediaState, artistLine: String) {
        runCatching {
            notificationManager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    "Playback",
                    NotificationManager.IMPORTANCE_LOW,
                ),
            )
        }
        val notification = buildNotification(state, artistLine)
        if (!serviceBound || !FgState.running) {
            serviceBound = true
            PlaybackService.start(appContext, notification)
        } else {
            notificationManager.notify(PlaybackService.NOTIFICATION_ID, notification)
        }
    }

    private fun buildNotification(state: SystemMediaState, artistLine: String): Notification {
        val launchIntent =
            appContext.packageManager.getLaunchIntentForPackage(appContext.packageName)
        val contentIntent = launchIntent?.let {
            PendingIntent.getActivity(appContext, 0, it, PendingIntent.FLAG_IMMUTABLE)
        }
        return Notification.Builder(appContext, CHANNEL_ID)
            .setSmallIcon(appContext.applicationInfo.icon)
            .setContentTitle(state.title)
            .setContentText(artistLine)
            .setContentIntent(contentIntent)
            // Keep pinned while a track is loaded (paused **and** between-track
            // gaps). `setOngoing(isPlaying)` let the FG notification be swiped
            // away when isPlaying flickered false — OEMs then froze Radio with
            // the screen off.
            .setOngoing(state.title.isNotEmpty())
            .addAction(
                Notification.Action.Builder(
                    android.R.drawable.ic_media_previous,
                    "Previous",
                    actionPendingIntent(ACTION_PREVIOUS, 1),
                ).build(),
            )
            .addAction(
                Notification.Action.Builder(
                    if (state.isPlaying) android.R.drawable.ic_media_pause
                    else android.R.drawable.ic_media_play,
                    if (state.isPlaying) "Pause" else "Play",
                    actionPendingIntent(ACTION_PLAY_PAUSE, 2),
                ).build(),
            )
            .addAction(
                Notification.Action.Builder(
                    android.R.drawable.ic_media_next,
                    "Next",
                    actionPendingIntent(ACTION_NEXT, 3),
                ).build(),
            )
            .setStyle(
                Notification.MediaStyle()
                    .setMediaSession(session.sessionToken)
                    .setShowActionsInCompactView(0, 1, 2),
            )
            .build()
    }

    private fun actionPendingIntent(action: String, requestCode: Int): PendingIntent {
        val intent = Intent(action).setPackage(appContext.packageName)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        return PendingIntent.getBroadcast(appContext, requestCode, intent, flags)
    }

    override fun release() {
        seekUiJob?.let { mainHandler.removeCallbacks(it) }
        seekUiJob = null
        btPauseJob?.let { mainHandler.removeCallbacks(it) }
        btPauseJob = null
        runCatching { appContext.unregisterReceiver(actionReceiver) }
        runCatching { audioManager.unregisterAudioDeviceCallback(deviceCallback) }
        runCatching { session.release() }
        if (serviceBound) {
            serviceBound = false
            PlaybackService.stop(appContext)
        }
        notificationManager.cancel(PlaybackService.NOTIFICATION_ID)
    }

    private companion object {
        const val CHANNEL_ID = "slotify_playback"
        const val ACTION_PLAY_PAUSE = "com.slotify.app.action.PLAY_PAUSE"
        const val ACTION_NEXT = "com.slotify.app.action.NEXT"
        const val ACTION_PREVIOUS = "com.slotify.app.action.PREVIOUS"
        /** Window where stale pre-seek PlaybackState packets are ignored. */
        const val SEEK_BARRIER_MS = 1_200L
        /** Coalesce lock-screen scrub onSeekTo bursts. */
        const val SEEK_UI_DEBOUNCE_MS = 60L
        /**
         * Grace window (ms) for Bluetooth A2DP/SCO flaps before pausing playback.
         * Brief momentary disconnections (< BT_PAUSE_GRACE_MS) never pause; only
         * sustained disconnect / BT toggle-off does.
         */
        const val BT_PAUSE_GRACE_MS = 2_500L
    }
}
