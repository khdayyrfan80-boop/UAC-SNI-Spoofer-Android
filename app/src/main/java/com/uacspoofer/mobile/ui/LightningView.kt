package com.uacspoofer.mobile.ui

import android.graphics.Color
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView

/**
 * The lightning animation (assets/lightning.html, unchanged) in embed mode, fed with real numbers.
 * pingMs: -1 means the ping check failed.
 */
@Composable
internal fun LightningView(downloadBps: Long, uploadBps: Long, pingMs: Long, moving: Boolean, modifier: Modifier) {
    var ready by remember { mutableStateOf(false) }
    AndroidView(
        modifier = modifier,
        factory = { context ->
            WebView(context).apply {
                setBackgroundColor(Color.TRANSPARENT)
                @Suppress("SetJavaScriptEnabled")
                settings.javaScriptEnabled = true
                // Only the bundled file runs here; it needs no network.
                settings.blockNetworkLoads = true
                isVerticalScrollBarEnabled = false
                isHorizontalScrollBarEnabled = false
                webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView?, url: String?) {
                        ready = true
                    }
                }
                loadUrl("file:///android_asset/lightning.html?embed=1&ping=450")
            }
        },
        update = { view ->
            if (ready) {
                view.evaluateJavascript(
                    "window.updateTelemetry($downloadBps,$uploadBps,$pingMs);" +
                        "window.setPausedState(${!moving});",
                    null,
                )
            }
        },
        onRelease = { it.destroy() },
    )
}
