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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.uacspoofer.mobile.core.ConnectionState
import com.uacspoofer.mobile.engine.pow.PowAutoStore
import com.uacspoofer.mobile.engine.pow.PowCoreConfig
import com.uacspoofer.mobile.engine.pow.PowEngineSettings
import com.uacspoofer.mobile.engine.pow.PowEngineStore
import com.uacspoofer.mobile.engine.pow.PowLane
import com.uacspoofer.mobile.engine.pow.PowPhase
import com.uacspoofer.mobile.engine.pow.PowStatusStore
import kotlinx.coroutines.delay

private val accent = Color(0xFF38BDF8)
private val good = Color(0xFF4ADE80)
private val bad = Color(0xFFFF8A65)
private val muted = Color(0xFF8A9BB0)

private enum class Show { HIDDEN, RUNNING, DONE, FAILED }

/** The only PoW progress panel. Stages come from PowStatusStore, routes from native core events. */
@Composable
internal fun PowRoutesPanel(state: ConnectionState, onOpenDetails: () -> Unit, modifier: Modifier = Modifier) {
    var show by remember { mutableStateOf(Show.HIDDEN) }
    var startedAt by remember { mutableStateOf(0L) }
    var seconds by remember { mutableStateOf(0L) }
    var small by remember { mutableStateOf(false) }
    var closed by remember { mutableStateOf(false) }

    LaunchedEffect(state) {
        when (state) {
            ConnectionState.CONNECTING -> {
                closed = false
                startedAt = System.currentTimeMillis()
                show = Show.RUNNING
                while (true) {
                    seconds = (System.currentTimeMillis() - startedAt) / 1000
                    delay(500)
                }
            }
            ConnectionState.CONNECTED -> if (show == Show.RUNNING) {
                show = Show.DONE
                delay(5_000)
                show = Show.HIDDEN
            }
            ConnectionState.ERROR -> {
                if (show == Show.RUNNING) show = Show.FAILED
            }
            else -> show = Show.HIDDEN
        }
    }
    if (show == Show.HIDDEN || closed) return

    val context = LocalContext.current.applicationContext
    val store = remember(context) { PowEngineStore.get(context) }
    val settings by store.settings.collectAsStateWithLifecycle()
    val status by PowStatusStore.status.collectAsStateWithLifecycle()
    val automatic = settings.linkRecipe == PowCoreConfig.RECIPE_AUTO

    // The core can report many times per second; redraw the routes at a readable pace.
    var lanes by remember(startedAt) { mutableStateOf(PowAutoStore.lanes.value) }
    LaunchedEffect(startedAt) {
        while (true) {
            lanes = PowAutoStore.lanes.value
            delay(500)
        }
    }

    val tone = when (show) {
        Show.DONE -> good
        Show.FAILED -> bad
        else -> accent
    }
    val shape = RoundedCornerShape(24.dp)
    Column(
        modifier = modifier
            .widthIn(max = 420.dp)
            .fillMaxWidth()
            .background(Brush.verticalGradient(listOf(Color(0xF7102238), Color(0xF7081220))), shape)
            .border(1.dp, tone.copy(alpha = 0.6f), shape)
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    when (show) {
                        Show.DONE -> "Connected"
                        Show.FAILED -> "Connection failed"
                        else -> "Connecting"
                    },
                    color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Bold,
                )
                Text(
                    "UAC PoW \u00B7 " + (if (automatic) "Automatic" else settings.linkRecipe) +
                        " \u00B7 %d:%02d".format(seconds / 60, seconds % 60),
                    color = muted, fontSize = 11.sp,
                )
            }
            HeaderButton(if (small) "+" else "\u2013") { small = !small }
            Box(Modifier.width(8.dp))
            HeaderButton("\u2715") { closed = true }
        }

        Stages(status.phase, show)

        Bar(if (show == Show.DONE) 1f else status.progressPercent / 100f, tone)
        val detail = status.detail.ifBlank { status.steps.lastOrNull()?.text.orEmpty() }
        if (detail.isNotBlank()) {
            Text(detail, color = muted, fontSize = 11.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }

        if (!small) {
            if (!automatic) {
                Text(
                    "Automatic is off, so only one method runs. The other routes are not tested.",
                    color = bad, fontSize = 11.sp,
                )
                Text(
                    "Use Automatic from the next connection",
                    color = accent, fontSize = 12.sp, fontWeight = FontWeight.Bold,
                    modifier = Modifier
                        .background(accent.copy(alpha = 0.14f), RoundedCornerShape(10.dp))
                        .clickable {
                            store.save(
                                store.snapshot().copy(
                                    linkRecipe = PowCoreConfig.RECIPE_AUTO,
                                    masqueIpVersion = PowEngineSettings.MASQUE_IP_AUTO,
                                ),
                            )
                        }
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                )
            }
            val used = lanes.filter { it.state != "skipped" }
            val skipped = lanes.filter { it.state == "skipped" }
            if (lanes.isNotEmpty()) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Counter("Checked", used.sumOf { it.checked }, Modifier.weight(1f))
                    Counter("Responded", used.sumOf { it.ok }, Modifier.weight(1f))
                    Counter("Routes", used.size, Modifier.weight(1f))
                }
            }
            Column(
                modifier = Modifier.heightIn(max = 270.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                used.forEach { LaneRow(it) }
                if (skipped.isNotEmpty()) {
                    Text(
                        "Not run this time: " + skipped.joinToString { laneName(it.id) },
                        color = muted, fontSize = 11.sp,
                    )
                }
            }
            Text(
                "Full details \u203A", color = accent, fontSize = 12.sp,
                modifier = Modifier.clickable(onClick = onOpenDetails).padding(vertical = 4.dp),
            )
        }
    }
}

@Composable
private fun Stages(phase: PowPhase, show: Show) {
    val names = listOf("Start", "Outer route", "Psiphon", "Routing", "Ready")
    val current = when {
        show == Show.DONE -> names.size
        phase == PowPhase.OUTER -> 1
        phase == PowPhase.INNER -> 2
        phase == PowPhase.BRIDGING -> 3
        phase == PowPhase.CONNECTED -> names.size
        else -> 0
    }
    Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        names.forEachIndexed { index, name ->
            val color = when {
                index < current -> good
                index == current && show == Show.FAILED -> bad
                index == current -> accent
                else -> Color(0x33FFFFFF)
            }
            Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                Box(Modifier.fillMaxWidth().height(4.dp).background(color, RoundedCornerShape(2.dp)))
                Text(name, color = if (index <= current) Color.White else muted, fontSize = 9.sp, maxLines = 1)
            }
        }
    }
}

@Composable
private fun Counter(label: String, value: Int, modifier: Modifier) {
    Column(
        modifier = modifier.background(Color(0x14FFFFFF), RoundedCornerShape(12.dp)).padding(vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(value.toString(), color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.Bold)
        Text(label, color = muted, fontSize = 10.sp)
    }
}

@Composable
private fun Bar(part: Float, color: Color) {
    val value = part.coerceIn(0f, 1f)
    Box(Modifier.fillMaxWidth().height(3.dp).background(Color(0x22FFFFFF))) {
        if (value > 0f) Box(Modifier.fillMaxWidth(value).height(3.dp).background(color))
    }
}

@Composable
private fun HeaderButton(label: String, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .size(32.dp)
            .background(Color(0x22FFFFFF), RoundedCornerShape(10.dp))
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { Text(label, color = Color.White, fontSize = 15.sp) }
}

private fun laneName(id: String) = when (id) {
    "h2_v4" -> "H2 \u00B7 IPv4"
    "h2_v6" -> "H2 \u00B7 IPv6"
    "h3_v4" -> "H3 Scout"
    "xhope" -> "XHope"
    else -> "WireGuard C6"
}

@Composable
private fun LaneRow(lane: PowLane) {
    val (badge, tint) = when (lane.id) {
        "h2_v4" -> "H2" to accent
        "h2_v6" -> "H2" to Color(0xFF60A5FA)
        "h3_v4" -> "H3" to Color(0xFFB794F6)
        "xhope" -> "XH" to Color(0xFFFFC857)
        else -> "C6" to good
    }
    val status = when (lane.state) {
        "testing" -> "Scanning"
        "validating" -> "Checking traffic"
        "available" -> "Ready"
        "selected" -> "Selected"
        "failed" -> "Failed"
        "waiting" -> "Waiting"
        else -> lane.state
    }
    val statusColor = when (lane.state) {
        "available", "selected" -> good
        "failed" -> bad
        "waiting" -> muted
        else -> tint
    }
    val winner = lane.state == "selected"
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(if (winner) good.copy(alpha = 0.12f) else Color(0x12FFFFFF), RoundedCornerShape(14.dp))
            .border(1.dp, if (winner) good.copy(alpha = 0.7f) else tint.copy(alpha = 0.2f), RoundedCornerShape(14.dp))
            .padding(10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier.size(36.dp).background(tint.copy(alpha = 0.18f), RoundedCornerShape(10.dp)),
                contentAlignment = Alignment.Center,
            ) { Text(badge, color = tint, fontSize = 13.sp, fontWeight = FontWeight.Bold) }
            Column(Modifier.weight(1f).padding(horizontal = 10.dp)) {
                Text(laneName(lane.id), color = Color.White, fontSize = 14.sp)
                if (lane.peer.isNotBlank()) Text(lane.peer, color = muted, fontSize = 11.sp, maxLines = 1)
            }
            Column(horizontalAlignment = Alignment.End) {
                Text(status, color = statusColor, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                val numbers = listOfNotNull(
                    if (lane.total > 0) "${lane.checked} / ${lane.total}" else null,
                    if (lane.ms > 0) "best ${lane.ms} ms" else null,
                    if (lane.failures > 1) "failed ${lane.failures}x" else null,
                ).joinToString(" \u00B7 ")
                if (numbers.isNotEmpty()) Text(numbers, color = muted, fontSize = 10.sp)
            }
        }
        if (lane.total > 0 || winner) {
            // The winner's search is over, so its bar is full; the numbers stay as the core reported them.
            Box(Modifier.padding(top = 6.dp)) {
                Bar(if (winner) 1f else lane.checked.toFloat() / lane.total, if (winner) good else tint)
            }
        }
    }
}
