package com.slotify.app.data

/**
 * Desktop window box in physical pixels (AWT / X11 space).
 * [w]/[h] ≤ 0 means “never saved”.
 */
data class WindowGeom(
    val x: Int,
    val y: Int,
    val w: Int,
    val h: Int,
)

/**
 * Turn persisted settings geometry into an on-screen box, or null when
 * nothing usable was saved (caller falls back to soft-open size).
 *
 * [screens] are monitor bounds in the same pixel space (primary first).
 * A saved box is kept when its titlebar strip is at least ~80×20 px on
 * any screen (multi-monitor unplug / resolution change). Otherwise it is
 * re-centred on the primary screen — KDE/KWin does this itself for
 * sometimes, but not when the app picks its own initial position.
 */
fun savedWindowGeometry(
    windowWidth: Int,
    windowHeight: Int,
    windowX: Int,
    windowY: Int,
    screens: List<WindowGeom>,
    minW: Int = 400,
    minH: Int = 300,
): WindowGeom? {
    if (windowWidth < minW || windowHeight < minH) return null
    val w = windowWidth
    val h = windowHeight
    var x = windowX
    var y = windowY

    val visible = screens.any { s ->
        val visX1 = maxOf(x, s.x)
        val visY1 = maxOf(y, s.y)
        val visX2 = minOf(x + w, s.x + s.w)
        val visY2 = minOf(y + 48, s.y + s.h) // titlebar strip
        (visX2 - visX1) >= 80 && (visY2 - visY1) >= 20
    }
    if (!visible && screens.isNotEmpty()) {
        val primary = screens.first()
        x = primary.x + ((primary.w - w) / 2).coerceAtLeast(24)
        y = primary.y + ((primary.h - h) / 3).coerceAtLeast(24)
    }
    return WindowGeom(x, y, w, h)
}
