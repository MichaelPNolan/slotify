// Written fresh for Slotify (no Parachord equivalent in commonMain — their
// currentTimeMillis lived in shared/platform/Platform.kt).
// Single JVM implementation (both targets are JVM). Prefer
// com.slotify.app.platform.nowEpochMs for new code — see S4 clock unify.

package com.slotify.app.spotify

/** Current time in milliseconds since epoch. */
fun currentTimeMillis(): Long = System.currentTimeMillis()
