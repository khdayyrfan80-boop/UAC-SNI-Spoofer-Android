package com.uacspoofer.mobile.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.runtime.mutableStateMapOf
import com.uacspoofer.mobile.auto.AutoConfigStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.uacspoofer.mobile.core.ConnectionState
import com.uacspoofer.mobile.core.ConnectionStateStore
import com.uacspoofer.mobile.core.VpnController
import com.uacspoofer.mobile.profiles.ConfigHistory
import com.uacspoofer.mobile.profiles.ProfileLatencyTester
import com.uacspoofer.mobile.profiles.ProfileStore
import kotlinx.coroutines.launch

private val ranges = listOf("10 min" to 600_000L, "1 hour" to 3_600_000L, "24 h" to 86_400_000L, "All" to Long.MAX_VALUE)

private val blue = Color(0xFF64D2FF)

private data class Saved(val uri: String?, val id: String?, val name: String, val ms: Long, val at: Long)

private fun label(uri: String) = runCatching { java.net.URLDecoder.decode(uri.substringAfterLast('#', "Config"), "UTF-8") }
    .getOrDefault("Config")

/** Plain TCP connect time to the server of a config link; null if unreachable. */
internal fun tcpPing(uri: String): Long? = runCatching {
    val target = java.net.URI(uri.substringBefore('#').substringBefore('?'))
    val start = android.os.SystemClock.elapsedRealtime()
    java.net.Socket().use { it.connect(java.net.InetSocketAddress(target.host, target.port), 4_000) }
    (android.os.SystemClock.elapsedRealtime() - start).coerceAtLeast(1)
}.getOrNull()

@Composable
internal fun SavedConfigsButton() {
    var open by remember { mutableStateOf(false) }
    StudioChip("\u2605 Configs", blue) { open = true }
    if (open) SavedConfigsPage { open = false }
}

@Composable
private fun SavedConfigsPage(onClose: () -> Unit) {
    val context = LocalContext.current
    val store = remember { ProfileStore(context) }
    val auto = remember { AutoConfigStore(context) }
    val scope = rememberCoroutineScope()
    var range by remember { mutableStateOf(3) }
    var version by remember { mutableStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    val pings = remember { mutableStateMapOf<String, Long>() }
    val now = System.currentTimeMillis()
    val rows = remember(version) {
        val history = ConfigHistory.all(context)
        val manual = store.snapshot().allProfiles.mapNotNull { p ->
            history[p.id]?.let { Saved(null, p.id, p.name, it.first, it.second) }
        }
        val tested = auto.allRanked().filter { it.delayMs > 0 }.sortedByDescending { it.testedAt }
            .distinctBy { it.uri }.map { Saved(it.uri, null, label(it.uri), it.delayMs, it.testedAt) }
        (tested + manual).sortedBy { it.ms }
    }.filter { now - it.at <= ranges[range].second }
    val current = auto.current

    fun use(row: Saved) {
        val id = row.id ?: run {
            val before = store.snapshot().allProfiles.map { it.id }.toSet()
            val library = store.importText(row.uri.orEmpty()).library
            library.allProfiles.firstOrNull { it.id !in before }?.id ?: library.selectedId
        }
        id?.let { store.select(it) }
        version++
        if (ConnectionStateStore.state.value == ConnectionState.CONNECTED) VpnController.switchProfile(context)
    }

    StudioPage("Saved configs", blue, onClose) {
        StudioCard(Color(0xFF4ADE80), highlight = true) {
            Text("CURRENT", color = Color(0xFF4ADE80), fontSize = 11.sp)
            Text(current?.let { label(it) } ?: store.snapshot().let { l -> l.allProfiles.firstOrNull { it.id == l.selectedId }?.name } ?: "-",
                color = Color.White, fontSize = 16.sp)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ranges.forEachIndexed { index, item -> StudioChip(item.first, if (index == range) Color(0xFFFFC857) else Color.Gray) { range = index } }
        }
        StudioButton(if (busy) "Pinging..." else "Re-ping all (TCP)", blue, enabled = !busy && rows.any { it.uri != null }) {
            busy = true
            scope.launch {
                rows.mapNotNull { it.uri }.map { uri ->
                    launch { pings[uri] = withContext(Dispatchers.IO) { tcpPing(uri) } ?: -1L }
                }.forEach { it.join() }
                busy = false
            }
        }
        if (rows.isEmpty()) Text("Nothing tested yet. Connect with Xray (Auto) once.", color = Color.Gray)
        rows.forEach { row ->
            StudioCard(blue, highlight = row.uri != null && row.uri == current, onClick = { use(row) }) {
                Text(row.name, color = Color.White, fontSize = 15.sp)
                val live = row.uri?.let { pings[it] }
                val extra = if (live == null) "" else if (live < 0) " \u00B7 now unreachable" else " \u00B7 now $live ms"
                Text("${row.ms} ms \u00B7 ${(now - row.at) / 60_000} min ago$extra", color = Color.Gray, fontSize = 12.sp)
            }
        }
    }
}
