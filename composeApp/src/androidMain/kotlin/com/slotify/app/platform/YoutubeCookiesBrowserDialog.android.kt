package com.slotify.app.platform

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

private const val URL_ANONYMOUS_ROBOTS = "https://www.youtube.com/robots.txt"
private const val URL_YOUTUBE_MOBILE = "https://m.youtube.com/"
private const val URL_GOOGLE_SIGN_IN =
    "https://accounts.google.com/ServiceLogin?service=youtube&continue=https%3A%2F%2Fm.youtube.com%2F"

@SuppressLint("SetJavaScriptEnabled")
@Composable
actual fun YoutubeCookiesBrowserDialog(
    onDismiss: () -> Unit,
    onSave: (netscapeBody: String, userAgent: String) -> Unit,
) {
    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    var currentUrl by remember { mutableStateOf(URL_ANONYMOUS_ROBOTS) }
    var canGoBack by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf(true) }
    var cookieCount by remember { mutableIntStateOf(0) }
    var hasYoutubeCookies by remember { mutableStateOf(false) }
    var hasAccountAuth by remember { mutableStateOf(false) }

    fun refreshCookieSummary() {
        val body = collectWebViewNetscapeCookies()
        val summary = summarizeNetscapeCookies(body)
        cookieCount = summary.totalCount
        hasYoutubeCookies = summary.hasYoutubeDomainCookie
        hasAccountAuth = summary.hasYoutubeAccountAuth
    }

    fun resetAndLoad(targetUrl: String) {
        loading = true
        val cm = CookieManager.getInstance()
        cm.removeAllCookies {
            cm.flush()
            mainHandler.post {
                webViewRef?.loadUrl(targetUrl)
            }
        }
    }

    fun cleanupWebView() {
        val wv = webViewRef ?: return
        webViewRef = null
        runCatching {
            wv.stopLoading()
            (wv.parent as? android.view.ViewGroup)?.removeView(wv)
            wv.destroy()
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            cleanupWebView()
        }
    }

    Dialog(
        onDismissRequest = {
            cleanupWebView()
            onDismiss()
        },
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 6.dp,
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.90f)
                .padding(horizontal = 10.dp, vertical = 16.dp),
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(
                        onClick = { webViewRef?.takeIf { it.canGoBack() }?.goBack() },
                        enabled = canGoBack,
                    ) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "YouTube browser cookies",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        val statusHint = when {
                            hasYoutubeCookies && hasAccountAuth ->
                                "youtube.com · $cookieCount cookies (signed-in)"
                            hasYoutubeCookies ->
                                "youtube.com · $cookieCount cookies (anonymous)"
                            cookieCount > 0 ->
                                "$cookieCount cookies (waiting for youtube.com…)"
                            else ->
                                "Loading fresh browser session…"
                        }
                        Text(
                            text = statusHint,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (hasYoutubeCookies) {
                                MaterialTheme.colorScheme.tertiary
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (loading) {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(6.dp))
                    }
                    IconButton(onClick = { webViewRef?.reload() }) {
                        Icon(Icons.Default.Refresh, contentDescription = "Reload")
                    }
                }

                // Quick modes: anonymous visitor cookies (default), full YouTube page (for consent/CAPTCHA), or optional sign-in.
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    OutlinedButton(
                        onClick = { resetAndLoad(URL_ANONYMOUS_ROBOTS) },
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(Icons.Default.Shield, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Anonymous", maxLines = 1, style = MaterialTheme.typography.labelMedium)
                    }
                    OutlinedButton(
                        onClick = { resetAndLoad(URL_YOUTUBE_MOBILE) },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("YouTube", maxLines = 1, style = MaterialTheme.typography.labelMedium)
                    }
                    OutlinedButton(
                        onClick = { resetAndLoad(URL_GOOGLE_SIGN_IN) },
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(Icons.Default.Person, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Sign in", maxLines = 1, style = MaterialTheme.typography.labelMedium)
                    }
                }

                Text(
                    text = "Anonymous mints fresh guest cookies. Switch to YouTube for consent/CAPTCHA popups, or Sign in only if YouTube still blocks guest sessions. Saving replaces any imported cookies.txt.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                )

                Text(
                    text = currentUrl,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 2.dp),
                )

                if (loading) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }

                AndroidView(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    factory = { ctx ->
                        val cm = CookieManager.getInstance()
                        cm.setAcceptCookie(true)
                        WebView(ctx).apply {
                            cm.setAcceptThirdPartyCookies(this, true)
                            settings.javaScriptEnabled = true
                            settings.domStorageEnabled = true
                            settings.useWideViewPort = true
                            settings.loadWithOverviewMode = true
                            settings.builtInZoomControls = true
                            settings.displayZoomControls = false
                            webChromeClient = object : WebChromeClient() {
                                override fun onProgressChanged(view: WebView?, newProgress: Int) {
                                    loading = newProgress < 100
                                }
                            }
                            webViewClient = object : WebViewClient() {
                                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                                    loading = true
                                    if (!url.isNullOrBlank()) currentUrl = url
                                }

                                override fun onPageFinished(view: WebView?, url: String?) {
                                    loading = false
                                    canGoBack = view?.canGoBack() == true
                                    if (!url.isNullOrBlank()) currentUrl = url
                                    refreshCookieSummary()
                                }

                                override fun shouldOverrideUrlLoading(
                                    view: WebView?,
                                    request: WebResourceRequest?,
                                ): Boolean {
                                    // Keep navigation inside the popup WebView.
                                    return false
                                }
                            }
                            webViewRef = this
                            resetAndLoad(URL_ANONYMOUS_ROBOTS)
                        }
                    },
                )

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(
                        onClick = {
                            cleanupWebView()
                            onDismiss()
                        },
                    ) {
                        Text("Cancel")
                    }
                    Spacer(Modifier.width(8.dp))
                    Button(
                        enabled = hasYoutubeCookies,
                        onClick = {
                            val body = collectWebViewNetscapeCookies()
                            val ua = webViewRef?.settings?.userAgentString.orEmpty()
                            CookieManager.getInstance().apply {
                                removeAllCookies(null)
                                flush()
                            }
                            cleanupWebView()
                            onSave(body, ua)
                        },
                    ) {
                        Text("Save cookies")
                    }
                }
            }
        }
    }
}

private fun collectWebViewNetscapeCookies(): String {
    val cm = CookieManager.getInstance()
    cm.flush()
    val cookies = buildList {
        addAll(parseCookieManagerHeader(".youtube.com", cm.getCookie("https://www.youtube.com/")))
        addAll(parseCookieManagerHeader(".youtube.com", cm.getCookie("https://m.youtube.com/")))
        addAll(parseCookieManagerHeader(".google.com", cm.getCookie("https://www.google.com/")))
        addAll(parseCookieManagerHeader(".google.com", cm.getCookie("https://accounts.google.com/")))
    }
    return formatNetscapeCookies(cookies)
}
