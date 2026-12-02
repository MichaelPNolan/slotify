package com.slotify.app.platform

import java.util.Calendar

actual fun nowEpochMs(): Long = System.currentTimeMillis()

actual fun localDayKey(): Long {
    val c = Calendar.getInstance()
    return c.get(Calendar.YEAR) * 10000L +
        (c.get(Calendar.MONTH) + 1) * 100L +
        c.get(Calendar.DAY_OF_MONTH)
}
