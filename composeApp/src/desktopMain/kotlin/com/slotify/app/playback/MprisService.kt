package com.slotify.app.playback

import org.freedesktop.dbus.annotations.DBusInterfaceName
import org.freedesktop.dbus.annotations.DBusMemberName
import org.freedesktop.dbus.annotations.DBusProperty
import org.freedesktop.dbus.connections.impl.DBusConnection
import org.freedesktop.dbus.interfaces.DBusInterface
import org.freedesktop.dbus.messages.DBusSignal
import org.freedesktop.dbus.types.Variant
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference

/**
 * Session-bus MPRIS2 player for Noctalia / playerctl / media keys.
 * Commands hop back through the constructor callbacks (same path as
 * lock-screen controls) — never touches VLC. Off until Settings enables it.
 *
 * dbus-java 3.3: @DBusProperty is **class-level**; methods are the getters.
 */
class MprisService(
    private val onPlayPause: () -> Unit,
    private val onNext: () -> Unit,
    private val onPrevious: () -> Unit,
    private val onSeekTo: (Long) -> Unit,
    private val onStop: () -> Unit,
) {
    private var connection: DBusConnection? = null
    private val last = AtomicReference(SystemMediaState())
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "mpris-slotify").apply { isDaemon = true }
    }

    val isActive: Boolean get() = connection != null

    fun start() {
        if (connection != null) return
        try {
            val conn = DBusConnection.getConnection(DBusConnection.DBusBusType.SESSION)
            conn.requestBusName(BUS_NAME)
            conn.exportObject(BUS_PATH, RootImpl())
            conn.exportObject(BUS_PATH, PlayerImpl())
            connection = conn
            publish()
            println("MPRIS: exported $BUS_NAME")
        } catch (e: Exception) {
            println("MPRIS: start failed — ${e.message}")
            runCatching { connection?.close() }
            connection = null
        }
    }

    fun stop() {
        val conn = connection ?: return
        connection = null
        runCatching { conn.releaseBusName(BUS_NAME) }
        runCatching { conn.close() }
    }

    fun update(state: SystemMediaState) {
        last.set(state)
        if (connection == null) return
        executor.execute { publish() }
    }

    private fun publish() {
        val conn = connection ?: return
        val s = last.get()
        runCatching {
            val changed = HashMap<String, Variant<*>>()
            changed["PlaybackStatus"] = Variant(if (s.isPlaying) "Playing" else "Paused")
            changed["Metadata"] = Variant(metadataMap(s))
            changed["Position"] = Variant(s.positionMs * 1000L)
            conn.sendMessage(
                PropertiesChangedSignal(
                    path = BUS_PATH,
                    interfaceName = PLAYER_IFACE,
                    changed = changed,
                    invalidated = emptyList(),
                ),
            )
        }
    }

    private fun metadataMap(s: SystemMediaState): Map<String, Variant<*>> {
        val m = HashMap<String, Variant<*>>()
        m["mpris:trackid"] = Variant("/org/mpris/MediaPlayer2/Track")
        m["mpris:length"] = Variant(s.durationMs.coerceAtLeast(0L) * 1000L)
        m["xesam:title"] = Variant(s.title.ifBlank { "Slotify" })
        val artists = listOf(s.artist).filter { it.isNotBlank() }
        m["xesam:artist"] = Variant(artists)
        return m
    }

    private class PropertiesChangedSignal(
        path: String,
        interfaceName: String,
        changed: Map<String, Variant<*>>,
        invalidated: List<String>,
    ) : DBusSignal(
        path,
        "org.freedesktop.DBus.Properties",
        "PropertiesChanged",
        "sa{sv}as",
        "",
        interfaceName,
        changed,
        invalidated,
    )

    @DBusInterfaceName(ROOT_IFACE)
    @DBusProperty(name = "CanQuit", type = Boolean::class)
    @DBusProperty(name = "CanRaise", type = Boolean::class)
    @DBusProperty(name = "HasTrackList", type = Boolean::class)
    @DBusProperty(name = "Identity", type = String::class)
    @DBusProperty(name = "DesktopEntry", type = String::class)
    @DBusProperty(name = "SupportedUriSchemes", type = List::class)
    @DBusProperty(name = "SupportedMimeTypes", type = List::class)
    inner class RootImpl : DBusInterface {
        override fun getObjectPath(): String = BUS_PATH
        override fun isRemote(): Boolean = false

        fun Raise() = Unit
        fun Quit() = Unit
        fun getCanQuit(): Boolean = false
        fun getCanRaise(): Boolean = false
        fun getHasTrackList(): Boolean = false
        fun getIdentity(): String = "Slotify"
        fun getDesktopEntry(): String = "slotify"
        fun getSupportedUriSchemes(): List<String> = emptyList()
        fun getSupportedMimeTypes(): List<String> = emptyList()
    }

    @DBusInterfaceName(PLAYER_IFACE)
    @DBusProperty(name = "PlaybackStatus", type = String::class)
    @DBusProperty(name = "LoopStatus", type = String::class)
    @DBusProperty(name = "Rate", type = Double::class)
    @DBusProperty(name = "Shuffle", type = Boolean::class)
    @DBusProperty(name = "Metadata", type = Map::class)
    @DBusProperty(name = "Volume", type = Double::class)
    @DBusProperty(name = "Position", type = Long::class)
    @DBusProperty(name = "MinimumRate", type = Double::class)
    @DBusProperty(name = "MaximumRate", type = Double::class)
    @DBusProperty(name = "CanGoNext", type = Boolean::class)
    @DBusProperty(name = "CanGoPrevious", type = Boolean::class)
    @DBusProperty(name = "CanPlay", type = Boolean::class)
    @DBusProperty(name = "CanPause", type = Boolean::class)
    @DBusProperty(name = "CanSeek", type = Boolean::class)
    @DBusProperty(name = "CanControl", type = Boolean::class)
    inner class PlayerImpl : DBusInterface {
        override fun getObjectPath(): String = BUS_PATH
        override fun isRemote(): Boolean = false

        @DBusMemberName("Next")
        fun next() = executor.execute { onNext() }

        @DBusMemberName("Previous")
        fun previous() = executor.execute { onPrevious() }

        @DBusMemberName("Pause")
        fun pause() = executor.execute {
            if (last.get().isPlaying) onPlayPause()
        }

        @DBusMemberName("Play")
        fun play() = executor.execute {
            if (!last.get().isPlaying) onPlayPause()
        }

        @DBusMemberName("PlayPause")
        fun playPause() = executor.execute { onPlayPause() }

        @DBusMemberName("Stop")
        fun stopPlayback() = executor.execute { onStop() }

        /** [offset] microseconds (MPRIS). */
        @DBusMemberName("Seek")
        fun seek(offset: Long) = executor.execute {
            val baseUs = last.get().positionMs * 1000L
            val targetMs = (baseUs + offset) / 1000L
            onSeekTo(targetMs.coerceAtLeast(0L))
        }

        @DBusMemberName("SetPosition")
        fun setPosition(trackId: String, position: Long) = executor.execute {
            onSeekTo((position / 1000L).coerceAtLeast(0L))
        }

        fun getPlaybackStatus(): String =
            if (last.get().isPlaying) "Playing" else "Paused"

        fun getLoopStatus(): String = "None"
        fun getRate(): Double = 1.0
        fun getShuffle(): Boolean = false
        fun getMetadata(): Map<String, Variant<*>> = metadataMap(last.get())
        fun getVolume(): Double = 1.0
        fun getPosition(): Long = last.get().positionMs * 1000L
        fun getMinimumRate(): Double = 1.0
        fun getMaximumRate(): Double = 1.0
        fun getCanGoNext(): Boolean = true
        fun getCanGoPrevious(): Boolean = true
        fun getCanPlay(): Boolean = true
        fun getCanPause(): Boolean = true
        fun getCanSeek(): Boolean = true
        fun getCanControl(): Boolean = true
    }

    companion object {
        const val ROOT_IFACE = "org.mpris.MediaPlayer2"
        const val PLAYER_IFACE = "org.mpris.MediaPlayer2.Player"
        const val BUS_PATH = "/org/mpris/MediaPlayer2"
        const val BUS_NAME = "org.mpris.MediaPlayer2.Slotify"
    }
}
