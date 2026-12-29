package com.uacspoofer.mobile.ui

import android.net.VpnService
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.uacspoofer.mobile.engine.EngineMode

private val purple = Color(0xFFB794F6)
private val good = Color(0xFF4ADE80)
private val bad = Color(0xFFFF8A65)
private val busy = Color(0xFFFFC857)

private var pilotOpen by mutableStateOf(false)

@Composable
internal fun PilotButton() {
    StudioChip("\u2708 Pilot", purple) { pilotOpen = true }
}

/** Lives at the top of the screen: the home header (and the button) is rebuilt while engines connect. */
@Composable
internal fun PilotHost() {
    val context = LocalContext.current.applicationContext
    LaunchedEffect(Unit) { PilotRunner.restoreConnectionMode(context) }
    if (pilotOpen) PilotPage { pilotOpen = false }
}

private fun title(engine: EngineMode) = when (engine) {
    EngineMode.UAC_POW -> "UAC PoW"
    EngineMode.UAC_DIRECT -> "UAC Direct"
    EngineMode.XRAY_CF -> "Xray"
    EngineMode.TOR_WEBTUNNEL -> "Tor"
}

private fun color(status: PilotStatus) = when (status) {
    PilotStatus.OK -> good
    PilotStatus.FAILED -> bad
    PilotStatus.TESTING -> busy
    else -> Color.Gray
}

@Composable
private fun PilotPage(onClose: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val results by PilotRunner.results.collectAsStateWithLifecycle()
    val running by PilotRunner.running.collectAsStateWithLifecycle()
    var message by remember { mutableStateOf("") }
    val best = results.filter { it.status == PilotStatus.OK }.minByOrNull { it.connectMs }

    fun ready(): Boolean {
        val needsPermission = VpnService.prepare(context) != null
        message = if (needsPermission) "Connect once with the power button first, to allow VPN access." else ""
        return !needsPermission
    }

    StudioPage("UAC Pilot", purple, onClose) {
        Text(
            "Real tests, one engine at a time, without turning on the phone VPN. Keep the app open.",
            color = Color.Gray, fontSize = 12.sp,
        )
        StudioButton(if (running) "Stop test" else "Test everything", if (running) bad else purple, enabled = true) {
            if (running) PilotRunner.cancel() else PilotRunner.start(context)
        }
        if (best != null && !running) {
            StudioButton("Connect with fastest: ${title(best.engine)}", good, enabled = true) {
                if (ready()) {
                    PilotRunner.connectWith(context, best.engine)
                    onClose()
                }
            }
        }
        if (message.isNotEmpty()) Text(message, color = bad, fontSize = 13.sp)

        results.forEach { result ->
            val usable = result.status == PilotStatus.OK && !running
            StudioCard(
                purple,
                highlight = result.engine == best?.engine,
                onClick = if (usable) ({
                    if (ready()) {
                        PilotRunner.connectWith(context, result.engine)
                        onClose()
                    }
                }) else null,
            ) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(title(result.engine), color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.Bold)
                    Text(
                        when (result.status) {
                            PilotStatus.WAITING -> "Not tested"
                            PilotStatus.TESTING -> "Testing..."
                            PilotStatus.OK -> "Connected in %.1f s".format(result.connectMs / 1000.0)
                            PilotStatus.FAILED -> "Did not connect"
                            PilotStatus.LOCKED -> "Locked by license"
                            PilotStatus.STOPPED -> "Stopped"
                        },
                        color = color(result.status), fontSize = 13.sp,
                    )
                }
                result.methods.forEach { MethodRow(it, result.status) }
            }
        }
    }
}

@Composable
private fun MethodRow(method: PilotMethod, engine: PilotStatus) {
    val finished = engine == PilotStatus.OK || engine == PilotStatus.FAILED
    val state = when (method.state) {
        "selected" -> "Selected"
        "available" -> "Ready"
        "validating" -> "Checking"
        "testing" -> if (finished) "Not finished" else "Scanning"
        "failed" -> "Failed"
        "skipped" -> "Skipped"
        "stopped" -> "Stopped"
        "waiting" -> "Waiting"
        "" -> if (finished) "No report" else "-"
        else -> method.state
    }
    val tone = when (method.state) {
        "selected", "available" -> good
        "failed" -> bad
        "testing", "validating" -> busy
        else -> Color.Gray
    }
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(method.name, color = Color.White, fontSize = 13.sp)
            Text(state, color = tone, fontSize = 12.sp)
        }
        val detail = listOfNotNull(
            method.address.ifBlank { null },
            if (method.total > 0) "${method.checked}/${method.total}" else null,
            if (method.ms > 0) "${method.ms} ms" else null,
        ).joinToString(" \u00B7 ")
        if (detail.isNotEmpty()) Text(detail, color = Color.Gray, fontSize = 10.sp, maxLines = 1)
    }
}
