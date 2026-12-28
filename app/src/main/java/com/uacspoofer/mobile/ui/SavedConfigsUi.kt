package com.uacspoofer.mobile.ui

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

@Composable
internal fun SavedConfigsButton() {
    var open by remember { mutableStateOf(false) }
    Text(
        "\u2605 Configs",
        color = Color(0xFF64D2FF),
        fontSize = 11.sp,
        modifier = Modifier.clickable { open = true }.padding(horizontal = 8.dp, vertical = 4.dp),
    )
    if (open) SavedConfigsDialog { open = false }
}

@Composable
private fun SavedConfigsDialog(onClose: () -> Unit) {
    val context = LocalContext.current
    val store = remember { ProfileStore(context) }
    val tester = remember { ProfileLatencyTester(context) }
    val scope = rememberCoroutineScope()
    var range by remember { mutableStateOf(3) }
    var version by remember { mutableStateOf(0) }
    var progress by remember { mutableStateOf("") }
    val library = remember(version) { store.snapshot() }
    val history = remember(version) { ConfigHistory.all(context) }
    val now = System.currentTimeMillis()
    val current = library.allProfiles.firstOrNull { it.id == library.selectedId }
    val rows = library.allProfiles
        .mapNotNull { p -> history[p.id]?.let { p to it } }
        .filter { now - it.second.second <= ranges[range].second }
        .sortedBy { it.second.first }

    fun ping(all: Boolean) {
        val targets = if (all) library.allProfiles else rows.map { it.first }
        scope.launch {
            targets.forEachIndexed { index, profile ->
                progress = "Testing ${index + 1}/${targets.size}..."
                runCatching { tester.measure(profile) }
                version++
            }
            progress = ""
        }
    }

    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("Saved configs") },
        text = {
            Column {
                Text("Current: ${current?.name ?: "-"}", color = Color(0xFF4ADE80), fontSize = 13.sp)
                Row {
                    ranges.forEachIndexed { index, item ->
                        TextButton(onClick = { range = index }) {
                            Text(item.first, fontSize = 11.sp, color = if (index == range) Color(0xFFFFC857) else Color.Gray)
                        }
                    }
                }
                if (progress.isNotEmpty()) Text(progress, fontSize = 12.sp)
                Column(Modifier.heightIn(max = 300.dp).verticalScroll(rememberScrollState())) {
                    if (rows.isEmpty()) Text("No tested configs yet. Tap Test all.", fontSize = 12.sp)
                    rows.forEach { (profile, result) ->
                        val minutes = (now - result.second) / 60_000
                        Column(
                            Modifier.fillMaxWidth().clickable {
                                store.select(profile.id)
                                version++
                                if (ConnectionStateStore.state.value == ConnectionState.CONNECTED) {
                                    VpnController.switchProfile(context)
                                }
                            }.padding(vertical = 6.dp),
                        ) {
                            val mark = if (profile.id == library.selectedId) "\u25CF " else ""
                            Text(mark + profile.name, fontSize = 13.sp)
                            Text("${result.first} ms \u00B7 $minutes min ago", fontSize = 11.sp, color = Color.Gray)
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(enabled = progress.isEmpty(), onClick = { ping(true) }) { Text("Test all") } },
        dismissButton = {
            Row {
                TextButton(enabled = progress.isEmpty() && rows.isNotEmpty(), onClick = { ping(false) }) { Text("Re-ping list") }
                TextButton(onClick = onClose) { Text("Close") }
            }
        },
    )
}
