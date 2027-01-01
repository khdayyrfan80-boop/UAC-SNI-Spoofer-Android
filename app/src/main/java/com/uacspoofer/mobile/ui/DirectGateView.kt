package com.uacspoofer.mobile.ui

import android.graphics.Color
import android.view.ViewGroup
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import com.uacspoofer.mobile.engine.direct.DirectEngineSettings
import com.uacspoofer.mobile.engine.direct.DirectExitProvider
import com.uacspoofer.mobile.engine.direct.DirectPhase
import com.uacspoofer.mobile.engine.direct.DirectStatus

/** Each ring is one of "off", "wait", "busy", "on" or "fail". */
internal data class DirectRings(val warp: String, val exit: String, val dns: String)

internal fun directRings(status: DirectStatus, settings: DirectEngineSettings, connected: Boolean): DirectRings {
    val sites = !settings.wireGuardOverDirect || status.openRung || (connected && !status.usingWireGuard)
    val routeUp = connected || status.phase == DirectPhase.STARTING || status.phase == DirectPhase.CHECKING
    val warp = when {
        sites -> "off"
        routeUp -> "on"
        else -> "busy"
    }
    // Automatic means no separate exit service.
    val exit = when {
        sites || settings.exitProvider == DirectExitProvider.AUTOMATIC -> "off"
        status.missedExit != null -> "fail"
        status.exitCountryCode.isNotBlank() -> "on"
        status.pendingExit != null || routeUp -> "busy"
        else -> "wait"
    }
    val dns = when {
        status.selectedDnsLabel != null -> "on"
        connected -> "off"
        status.phase == DirectPhase.CHECKING -> "busy"
        else -> "wait"
    }
    return DirectRings(warp, exit, dns)
}

internal fun directCarrierLabel(laneId: String?): String = when (laneId) {
    "h2_v4", "h2_v6" -> "H2"
    "h3_scout" -> "H3"
    "xhope" -> "X"
    "wireguard_c6" -> "C6"
    else -> "WARP"
}

/** The arrow through its rings (assets/uac_direct.html), fed with real values. pingMs null: ping failed. */
@Composable
internal fun DirectGateView(
    state: String,
    carrier: String,
    exit: String,
    rings: DirectRings,
    downloadBps: Long,
    uploadBps: Long,
    pingMs: Long?,
    moving: Boolean,
    modifier: Modifier,
) {
    var ready by remember { mutableStateOf(false) }
    AndroidView(
        modifier = modifier,
        factory = { context ->
            WebView(context).apply {
                // Without explicit size the page sees a 0 px high window and draws nothing.
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                )
                setBackgroundColor(Color.TRANSPARENT)
                @Suppress("SetJavaScriptEnabled")
                settings.javaScriptEnabled = true
                settings.blockNetworkLoads = true
                isVerticalScrollBarEnabled = false
                isHorizontalScrollBarEnabled = false
                webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView?, url: String?) {
                        ready = true
                    }
                }
                loadUrl("file:///android_asset/uac_direct.html#app")
            }
        },
        // Only fixed words from the app go into the script, never free text.
        update = { view ->
            if (ready) {
                view.evaluateJavascript(
                    "window.setDirect({state:'$state',carrier:'$carrier',exit:'$exit'," +
                        "warpRing:'${rings.warp}',exitRing:'${rings.exit}',dnsRing:'${rings.dns}'," +
                        "downloadBps:$downloadBps,uploadBps:$uploadBps,pingMs:$pingMs,moving:$moving});",
                    null,
                )
            }
        },
        onRelease = { it.destroy() },
    )
}
