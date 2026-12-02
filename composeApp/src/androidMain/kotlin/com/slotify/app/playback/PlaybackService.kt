package com.slotify.app.playback

import android.app.Notification
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log

/**
 * Media-playback foreground service — keeps the process unfrozen while a track
 * is loaded so prepare/start and MediaSession callbacks still run with the
 * screen locked. Notification content is owned by [AndroidSystemMediaControls];
 * this service only pins process priority via startForeground.
 */
class PlaybackService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val notif = PendingNotification.take() ?: run {
                    Log.w(TAG, "START with no notification — stopping")
                    stopSelf()
                    return START_NOT_STICKY
                }
                if (!startAsForeground(notif)) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                FgState.running = true
            }
            ACTION_UPDATE -> {
                if (!FgState.running) {
                    val notif = PendingNotification.take()
                    if (notif != null && startAsForeground(notif)) {
                        FgState.running = true
                    }
                }
                // Already foreground — notify() from the controls class refreshes it.
            }
            ACTION_STOP -> {
                stopForegroundRemove()
                FgState.running = false
                stopSelf()
                return START_NOT_STICKY
            }
            else -> stopSelf()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        FgState.running = false
        super.onDestroy()
    }

    private fun startAsForeground(notif: Notification): Boolean = try {
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(
                NOTIFICATION_ID,
                notif,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
            )
        } else {
            @Suppress("DEPRECATION")
            startForeground(NOTIFICATION_ID, notif)
        }
        true
    } catch (e: Exception) {
        Log.w(TAG, "startForeground failed: ${e.message}")
        false
    }

    private fun stopForegroundRemove() {
        if (Build.VERSION.SDK_INT >= 24) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
    }

    companion object {
        const val NOTIFICATION_ID = 0x5107
        const val ACTION_START = "com.slotify.app.action.PLAYBACK_START"
        const val ACTION_UPDATE = "com.slotify.app.action.PLAYBACK_UPDATE"
        const val ACTION_STOP = "com.slotify.app.action.PLAYBACK_STOP"
        private const val TAG = "SlotifyPlayback"

        fun start(context: Context, notification: Notification) {
            PendingNotification.set(notification)
            val intent = Intent(context, PlaybackService::class.java).setAction(ACTION_START)
            runCatching {
                if (Build.VERSION.SDK_INT >= 26) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            }.onFailure { e ->
                Log.w(TAG, "startForegroundService failed: ${e.message}")
                FgState.running = false
            }
        }

        fun update(context: Context, notification: Notification) {
            PendingNotification.set(notification)
            if (FgState.running) {
                // Service already foreground — caller notify()s the same ID.
                return
            }
            val intent = Intent(context, PlaybackService::class.java).setAction(ACTION_UPDATE)
            runCatching {
                if (Build.VERSION.SDK_INT >= 26) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            }.onFailure { e -> Log.w(TAG, "update start failed: ${e.message}") }
        }

        fun stop(context: Context) {
            PendingNotification.clear()
            FgState.running = false
            val intent = Intent(context, PlaybackService::class.java).setAction(ACTION_STOP)
            runCatching { context.startService(intent) }
                .onFailure { e -> Log.w(TAG, "stop startService failed: ${e.message}") }
        }
    }
}

/** Process-wide flag: has startForeground succeeded since the last stop? */
internal object FgState {
    @Volatile
    var running: Boolean = false
}

/** Hand-off of the latest media notification into the service onStartCommand. */
private object PendingNotification {
    @Volatile
    private var value: Notification? = null

    fun set(n: Notification) {
        value = n
    }

    fun take(): Notification? = value

    fun clear() {
        value = null
    }
}
