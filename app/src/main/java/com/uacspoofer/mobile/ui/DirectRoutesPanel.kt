package com.uacspoofer.mobile.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.uacspoofer.mobile.core.ConnectionState
import com.uacspoofer.mobile.engine.direct.DirectLaneStore
import com.uacspoofer.mobile.engine.direct.DirectPhase
import com.uacspoofer.mobile.engine.direct.DirectRouteLane
import com.uacspoofer.mobile.engine.direct.DirectStatusStore
import kotlinx.coroutines.delay

private val gold = Color(0xFFF5C451)
private val mint = Color(0xFF5EE6B0)
private val coral = Color(0xFFFF8A65)
private val sand = Color(0xFFB3A78C)

private enum class DirectShow { HIDDEN, RUNNING, DONE, FAILED }

/** Direct progress panel: a stage timeline, the leading route, then the other routes as tiles. */
@Composable
internal fun DirectRoutesPanel(state: ConnectionState, modifier: Modifier = Modifier) {
    var show by remember { mutableStateOf(DirectShow.HIDDEN) }
    var startedAt by remember { mutableStateOf(0L) }
    var seconds by remember { mutableStateOf(0L) }
    var small by remember { mutableStateOf(false) }
    var closed by remember { mutableStateOf(false) }

    LaunchedEffect(state) {
        when (state) {
            ConnectionState.CONNECTING -> {
                closed = false
                startedAt = System.currentTimeMillis()
                seconds = 0
                show = DirectShow.RUNNING
                while (true) {
                    seconds = (System.currentTimeMillis() - startedAt) / 1000
                    delay(500)
                }
            }
            ConnectionState.CONNECTED -> if (show == DirectShow.RUNNING) {
                show = DirectShow.DONE
                delay(5_000)
                show = DirectShow.HIDDEN
            }
            ConnectionState.ERROR -> {
                if (show == DirectShow.RUNNING) show = DirectShow.FAILED
            }
            else -> show = DirectShow.HIDDEN
        }
    }
    if (show == DirectShow.HIDDEN || closed) return

    val status by DirectStatusStore.status.collectAsStateWithLifecycle()
    var lanes by remember(startedAt) { mutableStateOf(DirectLaneStore.lanes.value) }
    LaunchedEffect(startedAt) {
        while (true) {
            lanes = DirectLaneStore.lanes.value
            delay(500)
        }
    }

    val tone = when (show) {
        DirectShow.DONE -> mint
        DirectShow.FAILED -> coral
        else -> gold
    }
    val shape = RoundedCornerShape(topStart = 30.dp, topEnd = 30.dp, bottomStart = 16.dp, bottomEnd = 16.dp)
    Column(
        modifier = modifier
            .widthIn(max = 420.dp)
            .fillMaxWidth()
            .background(Brush.verticalGradient(listOf(Color(0xF72A2110), Color(0xF7100D08))), shape)
            .border(1.dp, tone.copy(alpha = 0.65f), shape)
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier.size(46.dp).border(2.dp, tone, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    "%d:%02d".format(seconds / 60, seconds % 60),
                    color = tone, fontSize = 12.sp, fontWeight = FontWeight.Bold,
                )
            }
            Column(Modifier.weight(1f).padding(horizontal = 10.dp)) {
                Text("UAC Direct", color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                Text(
                    when (show) {
                        DirectShow.DONE -> "Connected"
                        DirectShow.FAILED -> "Connection failed"
                        else -> "Finding a route"
                    },
                    color = tone, fontSize = 11.sp,
                )
            }
            DirectButton(if (small) "+" else "\u2013") { small = !small }
            Box(Modifier.width(8.dp))
            DirectButton("\u2715") { closed = true }
        }

        DirectTimeline(status.phase, status.lastActivePhase, show)
        if (status.detail.isNotBlank()) {
            Text(status.detail, color = sand, fontSize = 11.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }

        if (!small) {
            val ordered = DirectLaneStore.IDS.mapNotNull { lanes[it] }
            val leader = ordered.firstOrNull { it.state == "selected" }
                ?: ordered.firstOrNull { it.state == "validating" }
                ?: ordered.filter { it.state == "available" }.minByOrNull { it.latencyMs ?: Long.MAX_VALUE }
            if (ordered.isEmpty()) {
                Text("No route report from the core yet.", color = sand, fontSize = 11.sp)
            } else {
                Text(
                    "${ordered.sumOf { it.checked }} addresses checked  \u2022  ${ordered.sumOf { it.answered }} answered",
                    color = gold, fontSize = 12.sp, fontWeight = FontWeight.Bold,
                )
            }
            Column(
                modifier = Modifier.heightIn(max = 290.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                leader?.let { DirectTile(it, Modifier.fillMaxWidth(), big = true) }
                ordered.filter { it.id != leader?.id }.chunked(2).forEach { pair ->
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        pair.forEach { DirectTile(it, Modifier.weight(1f), big = false) }
                        if (pair.size == 1) Box(Modifier.weight(1f))
                    }
                }
            }
        }
    }
}

@Composable
private fun DirectTimeline(phase: DirectPhase, lastActive: DirectPhase, show: DirectShow) {
    val names = listOf("Prepare", "IP scan", "Connect", "Verify")
    val shown = if (phase == DirectPhase.FAILED) lastActive else phase
    val current = if (show == DirectShow.DONE) names.size else when (shown) {
        DirectPhase.SCANNING -> 1
        DirectPhase.STARTING -> 2
        DirectPhase.CHECKING -> 3
        DirectPhase.CONNECTED -> names.size
        else -> 0
    }
    Row(verticalAlignment = Alignment.Top) {
        names.forEachIndexed { index, name ->
            val color = when {
                index < current -> mint
                index == current && show == DirectShow.FAILED -> coral
                index == current -> gold
                else -> Color(0x40FFFFFF)
            }
            Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                Box(Modifier.size(12.dp).background(color, CircleShape))
                Text(name, color = if (index <= current) Color.White else sand, fontSize = 10.sp)
            }
        }
    }
}

@Composable
private fun DirectTile(lane: DirectRouteLane, modifier: Modifier, big: Boolean) {
    val name = when (lane.id) {
        "h2_v4" -> "H2 \u00B7 IPv4"
        "h2_v6" -> "H2 \u00B7 IPv6"
        "h3_scout" -> "H3 Scout"
        "xhope" -> "XHope"
        else -> "WireGuard C6"
    }
    val status = when (lane.state) {
        "waiting" -> "Waiting"
        "testing" -> "Scanning"
        "available" -> "Ready"
        "validating" -> "Checking traffic"
        "selected" -> "Selected"
        "failed" -> "Failed"
        "skipped" -> "Skipped"
        "stopped" -> "Stopped"
        else -> lane.state
    }
    val color = when (lane.state) {
        "available", "selected" -> mint
        "failed" -> coral
        "waiting", "skipped", "stopped" -> sand
        else -> gold
    }
    val winner = lane.state == "selected"
    val shape = RoundedCornerShape(16.dp)
    val part = when {
        winner -> 1f
        lane.total > 0 -> (lane.checked.toFloat() / lane.total).coerceIn(0f, 1f)
        else -> 0f
    }
    Column(
        modifier = modifier
            .background(color.copy(alpha = if (big) 0.14f else 0.07f), shape)
            .border(if (big) 2.dp else 1.dp, color.copy(alpha = if (big) 0.8f else 0.3f), shape)
            .padding(10.dp),
    ) {
        Text(name, color = Color.White, fontSize = if (big) 16.sp else 13.sp, fontWeight = FontWeight.Bold)
        Text(status, color = color, fontSize = if (big) 13.sp else 11.sp)
        val address = lane.route.ifBlank { lane.current }
        if (address.isNotBlank()) {
            Text(address, color = sand, fontSize = 10.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        val numbers = listOfNotNull(
            if (lane.total > 0) "${lane.checked}/${lane.total}" else null,
            lane.latencyMs?.let { "$it ms" },
        ).joinToString("  \u2022  ")
        if (numbers.isNotEmpty()) Text(numbers, color = Color.White, fontSize = 11.sp)
        Box(Modifier.padding(top = 6.dp).fillMaxWidth().height(3.dp).background(Color(0x26FFFFFF))) {
            if (part > 0f) Box(Modifier.fillMaxWidth(part).height(3.dp).background(color))
        }
    }
}

@Composable
private fun DirectButton(label: String, onClick: () -> Unit) {
    Box(
        modifier = Modifier.size(32.dp).background(Color(0x26F5C451), CircleShape).clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { Text(label, color = Color.White, fontSize = 15.sp) }
}
