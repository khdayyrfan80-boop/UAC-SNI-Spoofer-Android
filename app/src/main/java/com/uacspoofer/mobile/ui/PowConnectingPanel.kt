package com.uacspoofer.mobile.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.uacspoofer.mobile.engine.pow.PowAutoPath
import com.uacspoofer.mobile.engine.pow.PowAutoRoute
import com.uacspoofer.mobile.engine.pow.PowAutoState
import com.uacspoofer.mobile.engine.pow.PowPhase
import com.uacspoofer.mobile.engine.pow.PowScanProgress
import com.uacspoofer.mobile.engine.pow.PowScanStore
import com.uacspoofer.mobile.engine.pow.PowStatusStore
import kotlinx.coroutines.delay

private val accent = Color(0xFFB794F6)
private val good = Color(0xFF4ADE80)
private val busy = Color(0xFF60A5FA)
private val muted = Color(0xFF8A9BB0)

/** The home card while UAC PoW is connecting: symbol, four stages and every route being tried. */
@Composable
internal fun PowConnectingPanel(exit: String, motionEnabled: Boolean, modifier: Modifier) {
    val status by PowStatusStore.status.collectAsStateWithLifecycle()
    val routes by PowStatusStore.autoRoutes.collectAsStateWithLifecycle()
    val scan by PowScanStore.state.collectAsStateWithLifecycle()
    var seconds by remember { mutableStateOf(0) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(1_000)
            seconds++
        }
    }
    val stage = when (status.phase) {
        PowPhase.OUTER -> 1
        PowPhase.INNER -> 2
        PowPhase.BRIDGING -> 3
        PowPhase.CONNECTED -> 4
        else -> 0
    }
    val winner = routes.firstOrNull { it.state.active }
    // Internal event codes are not meant to be read.
    val readable = status.steps.map { it.text }.filterNot { it.startsWith("h3_stun_scan") || it.startsWith("sni_") }
    val message = status.detail.ifBlank { readable.lastOrNull() ?: homeText("Starting", "در حال شروع") }

    Column(modifier, verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    "UAC PoW  " + homeLtr("%d:%02d".format(seconds / 60, seconds % 60)),
                    color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.Bold,
                )
                Text(message, color = muted, fontSize = 11.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(homeLtr("${status.progressPercent}%"), color = accent, fontSize = 22.sp)
            }
            PowRingView(
                method = powRingMethod("", "", winner?.path?.id),
                exit = exit,
                state = "connecting",
                progress = status.progressPercent,
                downloadBps = 0,
                uploadBps = 0,
                pingMs = 450L,
                moving = motionEnabled,
                modifier = Modifier.size(84.dp),
            )
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            listOf(
                homeText("Start", "شروع"), homeText("Outer", "لایه بیرونی"),
                homeText("Inner", "لایه درونی"), homeText("Bridge", "پل"),
            ).forEachIndexed { index, name ->
                Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                    val bar = when {
                        index < stage -> good
                        index == stage -> accent
                        else -> Color.White.copy(alpha = 0.1f)
                    }
                    Box(Modifier.fillMaxWidth().height(3.dp).background(bar, RoundedCornerShape(2.dp)))
                    Text(name, color = if (index <= stage) Color.White else muted, fontSize = 10.sp)
                }
            }
        }
        if (routes.isNotEmpty()) {
            routes.forEach { RouteRow(it, scan.lanes[it.path] ?: PowScanProgress(), won = winner != null) }
        } else {
            // A single chosen method has no route list: show the latest steps instead.
            readable.takeLast(5).forEach {
                Text(
                    it, color = muted, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.fillMaxWidth()
                        .background(Color.White.copy(alpha = 0.04f), RoundedCornerShape(10.dp))
                        .padding(horizontal = 9.dp, vertical = 8.dp),
                )
            }
        }
    }
}

@Composable
private fun RouteRow(route: PowAutoRoute, progress: PowScanProgress, won: Boolean) {
    val selected = route.state.active
    val skipped = route.state == PowAutoState.SKIPPED
    val name = when (route.path) {
        PowAutoPath.H2_V4 -> "H2 \u00B7 IPv4"
        PowAutoPath.H2_V6 -> "H2 \u00B7 IPv6"
        PowAutoPath.H3_V4 -> "MASQUE H3 Scout"
        PowAutoPath.XHOPE -> "XHope"
        PowAutoPath.WIREGUARD_C6 -> "WireGuard C6"
    }
    val label = when (route.state) {
        PowAutoState.WAITING -> homeText("Waiting", "در انتظار")
        PowAutoState.TESTING -> homeText("Scanning", "در حال اسکن")
        PowAutoState.VALIDATING -> homeText("Checking traffic", "بررسی عبور ترافیک")
        PowAutoState.AVAILABLE -> homeText("Backup ready", "جایگزین آماده")
        PowAutoState.CARRYING -> homeText("Testing with Psiphon", "آزمایش با سایفون")
        PowAutoState.SELECTED -> homeText("Selected", "انتخاب شد")
        PowAutoState.FAILED -> homeText("No route found", "مسیری پیدا نشد")
        PowAutoState.SKIPPED -> homeText("Not on this network", "این شبکه ندارد")
        PowAutoState.STOPPED -> homeText("Stopped", "متوقف شد")
    }
    val color = when {
        selected -> good
        route.state.searching -> busy
        else -> muted
    }
    val peer = if (route.state == PowAutoState.TESTING) progress.current.ifBlank { route.peer } else route.peer
    Row(
        Modifier.fillMaxWidth()
            .alpha(if (skipped || (won && !selected)) 0.45f else 1f)
            .background(
                if (selected) good.copy(alpha = 0.13f) else Color.White.copy(alpha = 0.04f),
                RoundedCornerShape(10.dp),
            )
            .padding(horizontal = 9.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(homeLtr(name), color = Color.White, fontSize = 11.5.sp, maxLines = 1)
            Text(
                homeLtr(peer.ifBlank { "\u2014" }), color = muted, fontSize = 10.sp,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
        Column(horizontalAlignment = Alignment.End) {
            Text(label, color = color, fontSize = 11.sp, maxLines = 1)
            Text(
                if (progress.total > 0) homeLtr("${progress.checked} / ${progress.total}") else "",
                color = muted, fontSize = 10.sp,
            )
        }
    }
}
