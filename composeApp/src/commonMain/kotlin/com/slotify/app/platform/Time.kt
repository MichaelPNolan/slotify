package com.slotify.app.platform

/** Current wall-clock time in epoch milliseconds. */
expect fun nowEpochMs(): Long

/** Local calendar day as YYYYMMDD (e.g. 20261202) — once-per-day gates. */
expect fun localDayKey(): Long
