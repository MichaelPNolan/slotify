package com.slotify.app.platform

import androidx.compose.runtime.Composable

/**
 * In-app browser popup that loads YouTube (anonymous or optional sign-in),
 * collects cookies from the app-private WebView [android.webkit.CookieManager],
 * and exports them in Netscape `cookies.txt` format together with the WebView's
 * matching User-Agent.
 */
@Composable
expect fun YoutubeCookiesBrowserDialog(
    onDismiss: () -> Unit,
    onSave: (netscapeBody: String, userAgent: String) -> Unit,
)
