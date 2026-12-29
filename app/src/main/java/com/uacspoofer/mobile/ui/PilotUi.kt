package com.uacspoofer.mobile.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import com.uacspoofer.mobile.engine.direct.DirectEngineStore
import com.uacspoofer.mobile.engine.direct.DirectScanMode
import com.uacspoofer.mobile.engine.pow.PowCoreConfig
import com.uacspoofer.mobile.engine.pow.PowEngineStore
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.rememberCoroutineScope
import com.uacspoofer.mobile.auto.AutoConfigStore
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.SystemClock
import android.telephony.TelephonyManager
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.uacspoofer.mobile.core.ConnectionState
import com.uacspoofer.mobile.core.ConnectionStateStore
import com.uacspoofer.mobile.core.VpnController
import com.uacspoofer.mobile.engine.EngineMode
import com.uacspoofer.mobile.engine.EngineModeStore
import com.uacspoofer.mobile.license.LicenseManager
import com.uacspoofer.mobile.vpn.LivePing
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

private enum class Priority(val label: String) {
    SPEED("Speed (download, video)"),
    PING("Low ping (games, calls)"),
    STABLE("Stability (fewest drops)"),
    QUICK("Fastest to connect"),
    LOW_DATA("Data saver (no speed test)"),
}

private class Route(val id: String, val label: String, val engine: EngineMode, val apply: (Context) -> Unit)

private fun pow(id: String, label: String, recipe: String, ip: String = "auto") =
    Route(id, label, EngineMode.UAC_POW) { c ->
        val store = PowEngineStore.get(c)
        store.save(store.snapshot().copy(linkRecipe = recipe, masqueIpVersion = ip))
    }

private fun direct(id: String, label: String, mode: DirectScanMode, ipv6: Boolean) =
    Route(id, label, EngineMode.UAC_DIRECT) { c ->
        val store = DirectEngineStore.get(c)
        store.save(store.snapshot().copy(scanMode = mode, ipv6 = ipv6))
    }

private val powRoutes = listOf(
    pow("h2v4", "MASQUE H2 \u00B7 IPv4", PowCoreConfig.RECIPE_MASQUE_H2, "v4"),
    pow("h2v6", "MASQUE H2 \u00B7 IPv6", PowCoreConfig.RECIPE_MASQUE_H2, "v6"),
    pow("h2split", "MASQUE H2 split", PowCoreConfig.RECIPE_MASQUE_H2_SPLIT),
    pow("h3", "MASQUE H3", PowCoreConfig.RECIPE_MASQUE_H3),
    pow("wg4", "WireGuard", PowCoreConfig.RECIPE_WARP_ANY),
    pow("wg6", "WireGuard \u00B7 IPv6", PowCoreConfig.RECIPE_WARP_V6),
)

private val directRoutes = listOf(
    direct("turbo", "Turbo scan", DirectScanMode.TURBO, false),
    direct("balanced", "Balanced scan", DirectScanMode.BALANCED, false),
    direct("deep", "Deep scan", DirectScanMode.DEEP, false),
    direct("ipv6", "Balanced + IPv6", DirectScanMode.BALANCED, true),
)

private fun routesOf(engine: EngineMode) = if (engine == EngineMode.UAC_POW) powRoutes else directRoutes

private data class Score(val route: Route, val connectMs: Long, val ping: Long, val jitter: Long, val fails: Int, val kbps: Long)

private fun rank(scores: List<Score>, priority: Priority): List<Score> = when (priority) {
    Priority.SPEED -> scores.sortedByDescending { it.kbps }
    Priority.PING, Priority.LOW_DATA -> scores.sortedBy { it.ping }
    Priority.STABLE -> scores.sortedBy { it.fails * 100_000L + it.jitter }
    Priority.QUICK -> scores.sortedBy { it.connectMs }
}

/** Keeps running when the page is closed. */
private object Pilot {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var job: Job? = null
    val running = mutableStateOf(false)
    val status = mutableStateOf("")
    val results = mutableStateListOf<Score>()

    private fun prefs(c: Context) = c.getSharedPreferences("pilot", Context.MODE_PRIVATE)

    private fun key(c: Context, engine: EngineMode): String {
        val manager = c.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val wifi = manager.getNetworkCapabilities(manager.activeNetwork)
            ?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        val operator = (c.getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager).networkOperatorName
        return (if (wifi) "wifi" else "mobile-$operator") + "|" + engine.name
    }

    fun rotation(c: Context, engine: EngineMode): List<Route> {
        val ids = prefs(c).getString(key(c, engine), null)?.split(",").orEmpty()
        return ids.mapNotNull { id -> routesOf(engine).firstOrNull { it.id == id } }
    }

    private suspend fun disconnect(c: Context) {
        val state = ConnectionStateStore.state.value
        if (state != ConnectionState.DISCONNECTED && state != ConnectionState.ERROR) {
            VpnController.stop(c)
            withTimeoutOrNull(20_000) {
                while (ConnectionStateStore.state.value != ConnectionState.DISCONNECTED &&
                    ConnectionStateStore.state.value != ConnectionState.ERROR
                ) delay(300)
            }
        }
        delay(1_500)
    }

    /** Returns the connect time, or null when the engine did not connect. */
    private suspend fun connect(c: Context, engine: EngineMode): Long? {
        disconnect(c)
        val store = EngineModeStore.get(c)
        store.setMode(engine)
        if (store.snapshot() != engine) return null
        val start = SystemClock.elapsedRealtime()
        VpnController.start(c)
        var began = false
        val ok = withTimeoutOrNull(90_000) {
            var connected: Boolean? = null
            while (connected == null) {
                delay(300)
                when (ConnectionStateStore.state.value) {
                    ConnectionState.CONNECTED -> connected = true
                    ConnectionState.CONNECTING -> began = true
                    else -> if (began || SystemClock.elapsedRealtime() - start > 15_000) connected = false
                }
            }
            connected
        }
        return if (ok == true) SystemClock.elapsedRealtime() - start else null
    }

    private fun download(c: Context): Long = runCatching {
        val (host, port) = LivePing.socksEndpoint(c)
        val proxy = Proxy(Proxy.Type.SOCKS, InetSocketAddress.createUnresolved(host, port))
        val conn = URL("https://speed.cloudflare.com/__down?bytes=2000000").openConnection(proxy) as HttpURLConnection
        conn.connectTimeout = 8_000
        conn.readTimeout = 8_000
        val start = SystemClock.elapsedRealtime()
        var total = 0L
        conn.inputStream.use { input ->
            val buffer = ByteArray(16_384)
            while (SystemClock.elapsedRealtime() - start < 8_000) {
                val read = input.read(buffer)
                if (read < 0) break
                total += read
            }
        }
        total * 8 / (SystemClock.elapsedRealtime() - start).coerceAtLeast(1)
    }.getOrDefault(0L)

    private suspend fun test(c: Context, route: Route, speed: Boolean): Score? {
        disconnect(c)
        route.apply(c)
        val connectMs = connect(c, route.engine) ?: return null
        delay(2_000)
        val pings = mutableListOf<Long>()
        var fails = 0
        repeat(5) {
            val ms = withContext(Dispatchers.IO) { runCatching { LivePing.measure(c) }.getOrNull() }
            if (ms == null) fails++ else pings.add(ms)
            delay(500)
        }
        if (pings.isEmpty()) return null
        pings.sort()
        val kbps = if (speed) withContext(Dispatchers.IO) { download(c) } else 0L
        return Score(route, connectMs, pings[pings.size / 2], pings.last() - pings.first(), fails, kbps)
    }

    /** Tries the routes in order until one connects. */
    private suspend fun rotate(c: Context, routes: List<Route>) {
        for (route in routes) {
            status.value = "Trying ${route.label}..."
            disconnect(c)
            route.apply(c)
            if (connect(c, route.engine) != null) {
                status.value = "Connected with ${route.label}"
                return
            }
        }
        status.value = "No route in the rotation connected. Run a new test."
    }

    private fun run(c: Context, block: suspend () -> Unit) {
        if (running.value) return
        if (VpnService.prepare(c) != null) {
            status.value = "Connect once with the power button first, to allow VPN access."
            return
        }
        running.value = true
        job = scope.launch {
            try {
                block()
            } finally {
                running.value = false
            }
        }
    }

    fun start(c: Context, engine: EngineMode, priority: Priority) = run(c) {
        results.clear()
        val powStore = PowEngineStore.get(c)
        val directStore = DirectEngineStore.get(c)
        val oldPow = powStore.snapshot()
        val oldDirect = directStore.snapshot()
        var finished = false
        try {
            val routes = routesOf(engine)
            routes.forEachIndexed { index, route ->
                status.value = "Testing ${route.label} (${index + 1}/${routes.size})..."
                test(c, route, priority != Priority.LOW_DATA)?.let { results.add(it) }
            }
            val order = rank(results, priority).map { it.route }
            if (order.isEmpty()) {
                status.value = "No route worked on this network."
            } else {
                prefs(c).edit().putString(key(c, engine), order.joinToString(",") { it.id }).apply()
                finished = true
                rotate(c, order)
            }
            disconnectIfFailed(c)
        } finally {
            if (!finished) {
                powStore.save(oldPow)
                directStore.save(oldDirect)
            }
        }
    }

    private suspend fun disconnectIfFailed(c: Context) {
        if (ConnectionStateStore.state.value != ConnectionState.CONNECTED) disconnect(c)
    }

    fun useRotation(c: Context, routes: List<Route>) = run(c) { rotate(c, routes) }

    fun cancel(c: Context) {
        job?.cancel()
        VpnController.stop(c)
        status.value = "Cancelled"
    }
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
    var priority by remember { mutableStateOf(Priority.SPEED) }
    var engine by remember { mutableStateOf(EngineMode.UAC_POW) }
    val running = Pilot.running.value
    val allowed = LicenseManager.isAllowed(context, engine)
    val rotation = remember(running, engine) { Pilot.rotation(context, engine) }

    StudioPage("UAC Pilot", purple, onClose) {
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            listOf(EngineMode.UAC_POW to "PoW routes", EngineMode.UAC_DIRECT to "Direct routes").forEach { (mode, title) ->
                StudioChip(title, if (engine == mode) purple else Color.Gray) {
                    if (!running) {
                        engine = mode
                        Pilot.results.clear()
                        Pilot.status.value = ""
                    }
                }
            }
        }
        Text("Choose what matters", color = Color.White, fontSize = 16.sp)
        Priority.entries.forEach { item ->
            StudioCard(purple, highlight = item == priority, onClick = { if (!running) priority = item }) {
                Text(item.label, color = Color.White, fontSize = 14.sp)
            }
        }
        if (running) {
            StudioButton("Cancel", Color(0xFFFF8A65)) { Pilot.cancel(context) }
        } else {
            StudioButton(if (allowed) "Test all routes" else "Locked by your license", Color(0xFF4ADE80), enabled = allowed) {
                Pilot.start(context, engine, priority)
            }
            if (allowed && rotation.isNotEmpty()) {
                StudioButton("Connect with best rotation", Color(0xFFFFC857)) { Pilot.useRotation(context, rotation) }
                Text(rotation.joinToString("  \u2192  ") { it.label }, color = Color.Gray, fontSize = 12.sp)
            }
        }
        if (Pilot.status.value.isNotEmpty()) Text(Pilot.status.value, color = Color.White, fontSize = 14.sp)
        rank(Pilot.results, priority).forEachIndexed { index, s ->
            StudioCard(Color(0xFF4ADE80), highlight = index == 0) {
                Text("${index + 1}. ${s.route.label}", color = Color.White, fontSize = 16.sp)
                Text(
                    "ping ${s.ping} ms \u00B7 lost ${s.fails}/5 \u00B7 ${s.kbps} kbit/s \u00B7 connected in ${s.connectMs / 1000}s",
                    color = Color.Gray, fontSize = 12.sp,
                )
            }
        }
    }
}
