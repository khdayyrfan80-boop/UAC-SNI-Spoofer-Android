package com.uacspoofer.mobile.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.uacspoofer.mobile.engine.direct.DirectEngineStore
import com.uacspoofer.mobile.engine.direct.DirectLane
import com.uacspoofer.mobile.engine.direct.DirectLaneState
import com.uacspoofer.mobile.engine.direct.DirectPhase
import com.uacspoofer.mobile.engine.direct.DirectScanStore
import com.uacspoofer.mobile.engine.direct.DirectStatusStore
import com.uacspoofer.mobile.engine.direct.DirectTransport
import kotlinx.coroutines.delay

private val amber = Color(0xFFF5C451)
private val good = Color(0xFF4ADE80)
private val busy = Color(0xFF60A5FA)
private val muted = Color(0xFF8A9BB0)

/** The home card while UAC Direct is connecting: gate, stages, every route and the chosen DNS. */
@Composable
internal fun DirectConnectingPanel(motionEnabled: Boolean, modifier: Modifier) {
    val context = LocalContext.current.applicationContext
    val status by DirectStatusStore.status.collectAsStateWithLifecycle()
    val scan by DirectScanStore.state.collectAsStateWithLifecycle()
    val store = remember(context) { DirectEngineStore.get(context) }
    val settings by store.settings.collectAsStateWithLifecycle()
    var seconds by remember { mutableStateOf(0) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(1_000)
            seconds++
        }
    }
    val stage = when (status.phase) {
        DirectPhase.SCANNING -> 1
        DirectPhase.STARTING -> 2
        DirectPhase.CHECKING -> 3
        DirectPhase.CONNECTED -> 4
        else -> 0
    }
    val winner = scan.lanes.entries.firstOrNull { it.value.state == DirectLaneState.SELECTED }?.key

    Column(modifier, verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    "UAC Direct  " + homeLtr("%d:%02d".format(seconds / 60, seconds % 60)),
                    color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.Bold,
                )
                Text(
                    status.detail.ifBlank { homeText("Starting", "در حال شروع") },
                    color = muted, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
            Text(homeLtr("${status.progressPercent}%"), color = amber, fontSize = 22.sp)
        }
        DirectGateView(
            state = "connecting",
            carrier = directCarrierLabel(winner?.id),
            exit = settings.exitProvider.id,
            rings = directRings(status, settings, connected = false),
            downloadBps = 0,
            uploadBps = 0,
            pingMs = 450L,
            moving = motionEnabled,
            modifier = Modifier.fillMaxWidth().height(104.dp),
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            listOf(
                homeText("Build", "آماده‌سازی"), homeText("Scan", "اسکن"),
                homeText("Start", "اتصال"), homeText("Check", "بررسی"),
            ).forEachIndexed { index, name ->
                Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                    val bar = when {
                        index < stage -> good
                        index == stage -> amber
                        else -> Color.White.copy(alpha = 0.1f)
                    }
                    Box(Modifier.fillMaxWidth().height(3.dp).background(bar, RoundedCornerShape(2.dp)))
                    Text(name, color = if (index <= stage) Color.White else muted, fontSize = 10.sp)
                }
            }
        }
        DirectTransport.entries.forEach { transport ->
            scan.lanes[transport]?.let { LaneRow(transport, it, won = winner != null) }
        }
        val addresses = status.ipScan
        if (scan.lanes.isEmpty() && addresses != null) {
            Line(homeText("Addresses checked", "آدرس‌های بررسی‌شده"), "${addresses.checks.size} / ${addresses.total}")
        }
        status.selectedDnsLabel?.let { label ->
            val ms = status.selectedDnsLatencyMs?.let { " \u00B7 $it ms" }.orEmpty()
            Line("DNS", label + ms)
        }
    }
}

@Composable
private fun Line(name: String, value: String) {
    Row(
        Modifier.fillMaxWidth()
            .background(Color.White.copy(alpha = 0.04f), RoundedCornerShape(10.dp))
            .padding(horizontal = 9.dp, vertical = 5.dp),
    ) {
        Text(name, color = muted, fontSize = 11.sp, modifier = Modifier.weight(1f))
        Text(homeLtr(value), color = Color.White, fontSize = 11.sp, maxLines = 1)
    }
}

@Composable
private fun LaneRow(transport: DirectTransport, lane: DirectLane, won: Boolean) {
    val selected = lane.state == DirectLaneState.SELECTED
    val skipped = lane.state == DirectLaneState.SKIPPED
    val label = when (lane.state) {
        DirectLaneState.WAITING -> homeText("Waiting", "در انتظار")
        DirectLaneState.TESTING -> homeText("Scanning", "در حال اسکن")
        DirectLaneState.VALIDATING -> homeText("Checking traffic", "بررسی عبور ترافیک")
        DirectLaneState.AVAILABLE -> homeText("Backup ready", "جایگزین آماده")
        DirectLaneState.SELECTED -> homeText("Selected", "انتخاب شد")
        DirectLaneState.FAILED -> homeText("No route found", "مسیری پیدا نشد")
        DirectLaneState.SKIPPED -> homeText("Not on this network", "این شبکه ندارد")
        DirectLaneState.STOPPED -> homeText("Stopped", "متوقف شد")
    }
    val color = when (lane.state) {
        DirectLaneState.SELECTED -> good
        DirectLaneState.TESTING, DirectLaneState.VALIDATING -> busy
        else -> muted
    }
    val address = lane.route ?: lane.current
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
            Text(homeLtr(transport.label), color = Color.White, fontSize = 11.5.sp, maxLines = 1)
            Text(
                homeLtr(address ?: "\u2014"), color = muted, fontSize = 10.sp,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
        Column(horizontalAlignment = Alignment.End) {
            Text(label, color = color, fontSize = 11.sp, maxLines = 1)
            Text(
                if (lane.total > 0) homeLtr("${lane.checked} / ${lane.total}") else "",
                color = muted, fontSize = 10.sp,
            )
        }
    }
}
