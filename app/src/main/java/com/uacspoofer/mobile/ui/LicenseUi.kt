package com.uacspoofer.mobile.ui

import android.content.Intent
import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.uacspoofer.mobile.core.ConnectionState
import com.uacspoofer.mobile.core.ConnectionStateStore
import com.uacspoofer.mobile.license.LicenseManager
import com.uacspoofer.mobile.vpn.UacVpnService
import com.uacspoofer.mobile.vpn.VpnPauseStore
import kotlinx.coroutines.delay

/** Connection timer inside the power button and a pause/resume button beside it. */
@Composable
internal fun BoxScope.ConnectExtras(state: ConnectionState, accent: Color, diameter: Dp) {
    val context = LocalContext.current
    var now by remember { mutableStateOf(SystemClock.elapsedRealtime()) }
    LaunchedEffect(state) {
        while (state == ConnectionState.CONNECTED) {
            now = SystemClock.elapsedRealtime()
            delay(1_000)
        }
    }
    if (state == ConnectionState.CONNECTED) {
        val total = ((now - ConnectionStateStore.connectedAtMs) / 1000).coerceAtLeast(0)
        val time = "%02d:%02d:%02d".format(total / 3600, total / 60 % 60, total % 60)
        Text(
            text = time,
            color = Color.White,
            fontSize = 13.sp,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.align(Alignment.Center).offset(y = diameter * 0.30f),
        )
    }
    val paused by VpnPauseStore.paused.collectAsState()
    if (state == ConnectionState.CONNECTED) {
        val color = if (paused) Color(0xFFFFB547) else accent
        Column(
            modifier = Modifier.align(Alignment.CenterStart).offset(y = diameter * 0.28f).padding(start = 36.dp).clickable {
                context.startService(
                    Intent(context, UacVpnService::class.java).setAction(UacVpnService.ACTION_PAUSE_TOGGLE),
                )
            },
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(
                modifier = Modifier.size(44.dp).clip(CircleShape)
                    .background(color.copy(alpha = if (paused) 0.9f else 0.16f)).border(1.dp, color, CircleShape),
                contentAlignment = Alignment.Center,
            ) { Text(if (paused) "\u25B6" else "\u275A\u275A", color = if (paused) Color.Black else color, fontSize = 15.sp) }
            Text(if (paused) "Resume" else "Pause", color = color, fontSize = 11.sp)
            if (paused) Text("Tunnel paused", color = color, fontSize = 9.sp)
        }
    }
}

/** Gold capsule above the title; tap for details. Turns orange in the last 3 days. */
@Composable
internal fun LicenseCapsule(refreshKey: Any?) {
    val context = LocalContext.current
    val version = LicenseManager.version.value
    val info = remember(version, refreshKey) { LicenseManager.info(context) } ?: return
    val (engines, expires) = info
    val left = expires - System.currentTimeMillis()
    val day = 86_400_000L
    val unlimited = left > 3000L * day
    val soon = !unlimited && left <= 3L * day
    val color = if (soon) Color(0xFFFF8A3D) else Color(0xFFFFC857)
    val days = (left + day - 1) / day
    val time = if (unlimited) "Unlimited" else "$days days left"
    val which = if (engines.size == 3) "All engines" else engines.joinToString(" + ").ifEmpty { "Tor only" }
    val progress = if (unlimited) 1f else (left.toFloat() / (30L * day)).coerceIn(0.03f, 1f)
    var open by remember { mutableStateOf(false) }
    Column(
        modifier = Modifier.clip(RoundedCornerShape(14.dp))
            .background(color.copy(alpha = 0.12f))
            .border(1.dp, color.copy(alpha = 0.6f), RoundedCornerShape(14.dp))
            .clickable { open = true }
            .padding(horizontal = 12.dp, vertical = 3.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            text = if (soon) "Expires soon \u00B7 $time" else "$which \u00B7 $time",
            color = color, fontSize = 11.sp, fontWeight = FontWeight.SemiBold,
        )
        Box(Modifier.width(110.dp).height(3.dp).clip(CircleShape).background(color.copy(alpha = 0.22f))) {
            Box(Modifier.fillMaxWidth(progress).height(3.dp).background(color))
        }
    }
    Spacer(Modifier.height(3.dp))
    if (open) {
        val date = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.US).format(java.util.Date(expires))
        AlertDialog(
            onDismissRequest = { open = false },
            title = { Text("Your license") },
            text = { Text("Engines: $which\nTime: $time" + if (unlimited) "" else "\nExpires: $date") },
            confirmButton = {
                TextButton(onClick = {
                    open = false
                    LicenseManager.pending = null
                    LicenseManager.prompt.value = true
                }) { Text("Change code") }
            },
            dismissButton = { TextButton(onClick = { open = false }) { Text("Close") } },
        )
    }
}
