package com.uacspoofer.mobile.ui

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
    PRIVACY("Privacy (Tor first)"),
}

private data class Score(
    val engine: EngineMode,
    val connectMs: Long,
    val ping: Long,
    val jitter: Long,
    val fails: Int,
    val kbps: Long,
)

private fun name(engine: EngineMode) = when (engine) {
    EngineMode.XRAY_CF -> "Xray"
    EngineMode.UAC_POW -> "PoW"
    EngineMode.UAC_DIRECT -> "Direct"
    EngineMode.TOR_WEBTUNNEL -> "Tor"
}

private fun privacy(engine: EngineMode) = when (engine) {
    EngineMode.TOR_WEBTUNNEL -> 4
    EngineMode.UAC_POW -> 3
    EngineMode.XRAY_CF -> 2
    EngineMode.UAC_DIRECT -> 1
}

private fun rank(scores: List<Score>, priority: Priority): List<Score> = when (priority) {
    Priority.SPEED -> scores.sortedByDescending { it.kbps }
    Priority.PING, Priority.LOW_DATA -> scores.sortedBy { it.ping }
    Priority.STABLE -> scores.sortedBy { it.fails * 100_000L + it.jitter }
    Priority.QUICK -> scores.sortedBy { it.connectMs }
    Priority.PRIVACY -> scores.sortedByDescending { privacy(it.engine) }
}

/** Keeps running when the dialog is closed. */
private object Pilot {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var job: Job? = null
    val running = mutableStateOf(false)
    val status = mutableStateOf("")
    val results = mutableStateListOf<Score>()

    private fun prefs(c: Context) = c.getSharedPreferences("pilot", Context.MODE_PRIVATE)

    private fun network(c: Context): String {
        val manager = c.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val wifi = manager.getNetworkCapabilities(manager.activeNetwork)
            ?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        val operator = (c.getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager).networkOperatorName
        return if (wifi) "wifi" else "mobile-$operator"
    }

    fun remembered(c: Context): EngineMode? {
        val saved = prefs(c).getString(network(c), null)
        return EngineMode.entries.firstOrNull { it.name == saved && LicenseManager.isAllowed(c, it) }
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

    private suspend fun test(c: Context, engine: EngineMode, speed: Boolean): Score? {
        val connectMs = connect(c, engine) ?: return null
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
        return Score(engine, connectMs, pings[pings.size / 2], pings.last() - pings.first(), fails, kbps)
    }

    fun start(c: Context, priority: Priority) {
        if (running.value) return
        if (VpnService.prepare(c) != null) {
            status.value = "Connect once with the power button first, to allow VPN access."
            return
        }
        running.value = true
        results.clear()
        job = scope.launch {
            try {
                val engines = EngineMode.entries.filter { LicenseManager.isAllowed(c, it) }
                engines.forEachIndexed { index, engine ->
                    status.value = "Testing ${name(engine)} (${index + 1}/${engines.size})..."
                    test(c, engine, priority != Priority.LOW_DATA)?.let { results.add(it) }
                }
                disconnect(c)
                val best = rank(results, priority).firstOrNull()
                if (best == null) {
                    status.value = "No engine worked on this network."
                } else {
                    prefs(c).edit().putString(network(c), best.engine.name).apply()
                    status.value = "Connecting to the best: ${name(best.engine)}"
                    val connected = connect(c, best.engine) != null
                    status.value = if (connected) "Connected with ${name(best.engine)}" else "Could not reconnect ${name(best.engine)}"
                }
            } finally {
                running.value = false
            }
        }
    }

    fun useRemembered(c: Context, engine: EngineMode) {
        if (running.value) return
        running.value = true
        job = scope.launch {
            try {
                status.value = "Connecting ${name(engine)}..."
                status.value = if (connect(c, engine) != null) "Connected with ${name(engine)}" else "Failed. Run a new test."
            } finally {
                running.value = false
            }
        }
    }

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
    var scanning by remember { mutableStateOf(false) }
    val quick = remember { mutableStateMapOf<String, Long>() }
    val running = Pilot.running.value
    val last = remember(running) { Pilot.remembered(context) }

    fun scan() {
        scanning = true
        quick.clear()
        scope.launch {
            val configs = AutoConfigStore(context).allRanked().map { it.uri }.distinct().take(30)
            val targets = mapOf(
                "Cloudflare H2 (Direct / PoW)" to listOf("tcp://162.159.198.2:443", "tcp://162.159.199.2:443"),
                "Xray saved configs" to configs,
            )
            targets.map { (title, uris) ->
                launch {
                    val best = uris.map { async(Dispatchers.IO) { tcpPing(it) } }.awaitAll().filterNotNull().minOrNull()
                    quick[title] = best ?: -1L
                }
            }.forEach { it.join() }
            scanning = false
        }
    }

    StudioPage("UAC Pilot", purple, onClose) {
        StudioButton(if (scanning) "Scanning..." else "\u26A1 Quick scan (all at once)", purple, enabled = !scanning && !running) { scan() }
        quick.entries.sortedBy { if (it.value < 0) Long.MAX_VALUE else it.value }.forEach { (title, ms) ->
            StudioCard(purple) {
                Text(title, color = Color.White, fontSize = 15.sp)
                Text(if (ms < 0) "not reachable" else "reachable, $ms ms", color = if (ms < 0) Color(0xFFFF8A65) else Color(0xFF4ADE80), fontSize = 13.sp)
            }
        }
        Text("Choose what matters", color = Color.White, fontSize = 16.sp)
        Priority.entries.forEach { item ->
            StudioCard(purple, highlight = item == priority, onClick = { if (!running) priority = item }) {
                Text(item.label, color = Color.White, fontSize = 14.sp)
            }
        }
        if (running) {
            StudioButton("Cancel test", Color(0xFFFF8A65)) { Pilot.cancel(context) }
        } else {
            StudioButton("Deep test and connect", Color(0xFF4ADE80)) { Pilot.start(context, priority) }
            if (last != null) StudioButton("Use last best: ${name(last)}", Color(0xFFFFC857)) { Pilot.useRemembered(context, last) }
        }
        if (Pilot.status.value.isNotEmpty()) Text(Pilot.status.value, color = Color.White, fontSize = 14.sp)
        rank(Pilot.results, priority).forEachIndexed { index, s ->
            StudioCard(Color(0xFF4ADE80), highlight = index == 0) {
                Text("${index + 1}. ${name(s.engine)}", color = Color.White, fontSize = 16.sp)
                Text("ping ${s.ping} ms \u00B7 lost ${s.fails}/5 \u00B7 ${s.kbps} kbit/s", color = Color.Gray, fontSize = 12.sp)
            }
        }
    }
}
