package com.slotify.app.platform

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect

@Composable
actual fun YoutubeCookiesBrowserDialog(
    onDismiss: () -> Unit,
    onSave: (netscapeBody: String, userAgent: String) -> Unit,
) {
    // In-app browser popup is only offered on Android (supportsYoutubeCookiesBrowser() == false).
    LaunchedEffect(Unit) { onDismiss() }
}
