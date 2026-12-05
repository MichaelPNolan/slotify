package com.slotify.app.platform

import java.util.Calendar

/** Current wall-clock time in epoch milliseconds. */
fun nowEpochMs(): Long = System.currentTimeMillis()

/** Local calendar day as YYYYMMDD (e.g. 20261202) — once-per-day gates. */
fun localDayKey(): Long {
    val c = Calendar.getInstance()
    return c.get(Calendar.YEAR) * 10000L +
        (c.get(Calendar.MONTH) + 1) * 100L +
        c.get(Calendar.DAY_OF_MONTH)
}
