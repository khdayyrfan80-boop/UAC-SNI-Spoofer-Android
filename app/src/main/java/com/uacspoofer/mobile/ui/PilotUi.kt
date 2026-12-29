package com.uacspoofer.mobile.ui

import android.content.Context
import android.net.VpnService
import android.os.SystemClock
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.uacspoofer.mobile.core.ConnectionState
import com.uacspoofer.mobile.core.ConnectionStateStore
import com.uacspoofer.mobile.core.VpnController
import com.uacspoofer.mobile.engine.EngineMode
import com.uacspoofer.mobile.engine.EngineModeStore
import com.uacspoofer.mobile.engine.pow.PowCoreConfig
import com.uacspoofer.mobile.engine.pow.PowEngineStore
import com.uacspoofer.mobile.license.LicenseManager
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

private enum class Probe { TCP, QUIC, NONE }

private class Route(
    val label: String,
    val probe: Probe,
    val hosts: List<String>,
    val recipe: String? = null,
    val ip: String = "auto",
)

private val routes = listOf(
    Route("H2 \u00B7 IPv4", Probe.TCP, listOf("162.159.198.2", "162.159.199.2", "162.159.199.65"), PowCoreConfig.RECIPE_MASQUE_H2, "v4"),
    Route("H2 \u00B7 IPv6", Probe.TCP, listOf("2606:4700:103::a29f:c34c", "2606:4700:103::a29f:c05d"), PowCoreConfig.RECIPE_MASQUE_H2, "v6"),
    Route("H3 Scout", Probe.QUIC, listOf("162.159.198.2", "162.159.199.2", "2606:4700:103::1"), PowCoreConfig.RECIPE_MASQUE_H3),
    Route("XHope", Probe.NONE, emptyList()),
    Route("WireGuard C6", Probe.NONE, emptyList()),
)

private fun tcp(host: String): Long? = runCatching {
    val start = SystemClock.elapsedRealtime()
    Socket().use { it.connect(InetSocketAddress(InetAddress.getByName(host), 443), 2_500) }
    (SystemClock.elapsedRealtime() - start).coerceAtLeast(1)
}.getOrNull()

/** A QUIC packet with an unknown version makes the server answer with version negotiation. */
private fun quic(host: String): Long? = runCatching {
    val packet = ByteArray(1200)
    java.util.Random().nextBytes(packet)
    byteArrayOf(0xC0.toByte(), 0x1A, 0x2A, 0x3A, 0x4A, 8).copyInto(packet)
    packet[14] = 0
    DatagramSocket().use { socket ->
        socket.soTimeout = 2_500
        socket.connect(InetSocketAddress(InetAddress.getByName(host), 443))
        val start = SystemClock.elapsedRealtime()
        socket.send(DatagramPacket(packet, packet.size))
        socket.receive(DatagramPacket(ByteArray(1500), 1500))
        (SystemClock.elapsedRealtime() - start).coerceAtLeast(1)
    }
}.getOrNull()

/** Every address three times, all at once. Returns the best median, or -1. */
private suspend fun measure(route: Route): Long = coroutineScope {
    route.hosts.map { host ->
        async(Dispatchers.IO) {
            val times = (1..3).mapNotNull { if (route.probe == Probe.TCP) tcp(host) else quic(host) }.sorted()
            times.getOrNull(times.size / 2)
        }
    }.awaitAll().filterNotNull().minOrNull() ?: -1L
}

private suspend fun connectRoute(context: Context, engine: EngineMode, route: Route) {
    if (ConnectionStateStore.state.value == ConnectionState.CONNECTED) {
        VpnController.stop(context)
        withTimeoutOrNull(20_000) {
            while (ConnectionStateStore.state.value != ConnectionState.DISCONNECTED) delay(300)
        }
        delay(1_000)
    }
    val modes = EngineModeStore.get(context)
    modes.setMode(engine)
    if (engine == EngineMode.UAC_POW && route.recipe != null) {
        val store = PowEngineStore.get(context)
        store.save(store.snapshot().copy(linkRecipe = route.recipe, masqueIpVersion = route.ip))
    }
    if (modes.snapshot() == engine) VpnController.start(context)
}

private val purple = Color(0xFFB794F6)

@Composable
internal fun PilotButton() {
    var open by remember { mutableStateOf(false) }
    StudioChip("\u2708 Pilot", purple) { open = true }
    if (open) PilotPage { open = false }
}

@Composable
private fun PilotPage(onClose: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var engine by remember { mutableStateOf(EngineMode.UAC_POW) }
    var round by remember { mutableStateOf(0) }
    var testing by remember { mutableStateOf(true) }
    var message by remember { mutableStateOf("") }
    val pings = remember { mutableStateMapOf<String, Long>() }
    val allowed = LicenseManager.isAllowed(context, engine)

    // runs by itself when the page opens, on tab change and on "Test again"
    LaunchedEffect(engine, round) {
        testing = true
        pings.clear()
        coroutineScope {
            routes.filter { it.probe != Probe.NONE }.forEach { route ->
                launch { pings[route.label] = measure(route) }
            }
        }
        testing = false
    }

    fun connect(route: Route) {
        if (!allowed) {
            message = "Locked by your license."
        } else if (VpnService.prepare(context) != null) {
            message = "Connect once with the power button first, to allow VPN access."
        } else {
            message = "Connecting..."
            onClose()
            kotlinx.coroutines.MainScope().launch { connectRoute(context, engine, route) }
        }
    }

    val ordered = routes.sortedBy { route ->
        val ms = pings[route.label]
        if (ms == null || ms < 0) Long.MAX_VALUE else ms
    }
    val best = ordered.firstOrNull { (pings[it.label] ?: -1L) > 0 }

    StudioPage("UAC Pilot", purple, onClose) {
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            StudioChip("PoW", if (engine == EngineMode.UAC_POW) purple else Color.Gray) { engine = EngineMode.UAC_POW }
            StudioChip("Direct", if (engine == EngineMode.UAC_DIRECT) purple else Color.Gray) { engine = EngineMode.UAC_DIRECT }
        }
        ordered.forEachIndexed { index, route ->
            val ms = pings[route.label]
            val value = when {
                route.probe == Probe.NONE -> "cannot be tested here"
                ms == null -> "testing..."
                ms < 0 -> "no answer"
                else -> "ping $ms ms"
            }
            val color = when {
                ms == null || ms < 0 -> Color.Gray
                ms < 150 -> Color(0xFF4ADE80)
                ms < 400 -> Color(0xFFFFC857)
                else -> Color(0xFFFF8A65)
            }
            StudioCard(purple, highlight = route === best, onClick = if (route.probe == Probe.NONE) null else ({ connect(route) })) {
                Text("${index + 1} \u00B7 ${route.label}", color = Color.White, fontSize = 16.sp)
                Text(value, color = color, fontSize = 14.sp)
            }
        }
        StudioButton(if (testing) "Testing all..." else "Test again", purple, enabled = !testing) { round++ }
        if (best != null) {
            StudioButton("Connect with ${best.label}", Color(0xFF4ADE80), enabled = allowed) { connect(best) }
        }
        if (message.isNotEmpty()) Text(message, color = Color.White, fontSize = 14.sp)
    }
}
