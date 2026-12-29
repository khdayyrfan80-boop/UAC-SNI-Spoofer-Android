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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.uacspoofer.mobile.engine.pow.PowAutoStore
import com.uacspoofer.mobile.engine.pow.PowLane

private val accent = Color(0xFF38BDF8)

/** Live view of the Automatic route race. Shown only when the core reports routes. */
@Composable
internal fun PowRoutesPanel(connecting: Boolean) {
    val lanes by PowAutoStore.lanes.collectAsStateWithLifecycle()
    var closed by remember(connecting) { mutableStateOf(false) }
    var small by remember { mutableStateOf(false) }
    if (!connecting || closed || lanes.isEmpty()) return

    Popup(alignment = Alignment.BottomCenter) {
        Column(
            modifier = Modifier
                .padding(horizontal = 16.dp, vertical = 12.dp)
                .fillMaxWidth()
                .background(Color(0xF20B1726), RoundedCornerShape(22.dp))
                .border(1.dp, accent.copy(alpha = 0.6f), RoundedCornerShape(22.dp))
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "Connection routes", color = Color.White, fontSize = 16.sp,
                    fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f),
                )
                HeaderButton(if (small) "+" else "\u2013") { small = !small }
                Box(Modifier.width(8.dp))
                HeaderButton("\u2715") { closed = true }
            }
            if (!small) lanes.forEach { LaneRow(it) }
        }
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

@Composable
private fun LaneRow(lane: PowLane) {
    val (name, badge, tint) = when (lane.id) {
        "h2_v4" -> Triple("H2 \u00B7 IPv4", "H2", accent)
        "h2_v6" -> Triple("H2 \u00B7 IPv6", "H2", Color(0xFF60A5FA))
        "h3_v4" -> Triple("H3 Scout", "H3", Color(0xFFB794F6))
        "xhope" -> Triple("XHope", "XH", Color(0xFFFFC857))
        else -> Triple("WireGuard C6", "C6", Color(0xFF4ADE80))
    }
    val status = when (lane.state) {
        "testing" -> "Scanning"
        "validating" -> "Checking traffic"
        "available" -> "Ready"
        "selected" -> "Selected"
        "failed" -> "Failed"
        "skipped" -> "Skipped"
        "waiting" -> "Waiting"
        else -> lane.state
    }
    val statusColor = when (lane.state) {
        "available", "selected" -> Color(0xFF4ADE80)
        "failed" -> Color(0xFFFF8A65)
        "waiting", "skipped" -> Color.Gray
        else -> tint
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(Color(0x14FFFFFF), RoundedCornerShape(14.dp))
            .padding(10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier.size(36.dp).background(tint.copy(alpha = 0.18f), RoundedCornerShape(10.dp)),
                contentAlignment = Alignment.Center,
            ) { Text(badge, color = tint, fontSize = 13.sp, fontWeight = FontWeight.Bold) }
            Column(Modifier.weight(1f).padding(horizontal = 10.dp)) {
                Text(name, color = Color.White, fontSize = 14.sp)
                if (lane.peer.isNotBlank()) Text(lane.peer, color = Color.Gray, fontSize = 11.sp, maxLines = 1)
            }
            Column(horizontalAlignment = Alignment.End) {
                Text(status, color = statusColor, fontSize = 12.sp)
                val numbers = listOfNotNull(
                    if (lane.total > 0) "${lane.checked} / ${lane.total}" else null,
                    if (lane.ms > 0) "${lane.ms} ms" else null,
                ).joinToString("  ")
                if (numbers.isNotEmpty()) Text(numbers, color = Color.Gray, fontSize = 11.sp)
            }
        }
        if (lane.total > 0) {
            val part = (lane.checked.toFloat() / lane.total).coerceIn(0f, 1f)
            Box(Modifier.padding(top = 6.dp).fillMaxWidth().height(3.dp).background(Color(0x22FFFFFF))) {
                if (part > 0f) Box(Modifier.fillMaxWidth(part).height(3.dp).background(tint))
            }
        }
    }
}
