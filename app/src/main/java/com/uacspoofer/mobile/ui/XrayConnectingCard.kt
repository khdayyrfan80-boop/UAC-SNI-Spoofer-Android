package com.uacspoofer.mobile.ui

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.uacspoofer.mobile.auto.AutoBootstrapStore
import com.uacspoofer.mobile.auto.AutoStage
import com.uacspoofer.mobile.auto.AutoStageState
import com.uacspoofer.mobile.profiles.ProxyProfile
import kotlinx.coroutines.delay

private val red = Color(0xFFF87171)
private val done = Color(0xFF4ADE80)
private val dim = Color(0xFF8A9BB0)

/** Xray while connecting: stage rail, the lightning, and only what the app has reported so far. */
@Composable
internal fun XrayConnectingCard(
    profile: ProxyProfile,
    motionEnabled: Boolean,
    onLogClick: () -> Unit,
    modifier: Modifier,
) {
    val auto by AutoBootstrapStore.snapshot.collectAsStateWithLifecycle()
    var seconds by remember { mutableStateOf(0) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(1_000)
            seconds++
        }
    }
    // A manually chosen config has no search stages, only the connection itself.
    val searching = auto.active
    val stages = if (searching) AutoStage.entries.toList() else listOf(AutoStage.CONNECT)
    fun stateOf(stage: AutoStage) = if (searching) auto.state(stage) else AutoStageState.RUNNING
    val running = stages.lastOrNull { stateOf(it) == AutoStageState.RUNNING }
    val failed = searching && stages.any { stateOf(it) == AutoStageState.FAILED }
    val strong = running == AutoStage.TEST || running == AutoStage.CONNECT
    val connectName = auto.details[AutoStage.CONNECT].orEmpty()
    val name = when {
        !searching -> profile.name
        connectName.isNotBlank() -> connectName
        else -> running?.english ?: "Starting"
    }
    // Connect running while Test never started: the app is using a saved config and did not search.
    val direct = searching && running == AutoStage.CONNECT && auto.state(AutoStage.TEST) == AutoStageState.PENDING
    val note = if (direct) {
        "Saved config \u00B7 no search this time"
    } else if (searching) {
        running?.let { auto.details[it] }.orEmpty().takeIf { it != name }.orEmpty()
    } else {
        "${profile.protocol.name} \u00B7 ${profile.network} \u00B7 ${profile.security}".uppercase()
    }
    // Test detail arrives as "done/total", later "done/total · N OK" or "N OK · M ms".
    val test = auto.details[AutoStage.TEST].orEmpty().takeIf { searching }.orEmpty()
    val tested = Regex("\\d+/\\d+").find(test)?.value
    val working = Regex("(\\d+) OK").find(test)?.groupValues?.get(1)
    val best = Regex("(\\d+) ms").find(test)?.groupValues?.get(1)

    val pulse = rememberInfiniteTransition(label = "bolt")
    val blink by pulse.animateFloat(
        initialValue = 1f,
        targetValue = 0.45f,
        animationSpec = infiniteRepeatable(tween(420), RepeatMode.Reverse),
        label = "blink",
    )
    val shape = RoundedCornerShape(22.dp)
    Column(
        modifier = modifier
            .background(Color(0xE60E1420), shape)
            .border(1.5.dp, red.copy(alpha = 0.8f), shape)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(Modifier.fillMaxWidth()) {
            Text(
                if (failed) "Xray \u00B7 Retrying" else "Xray \u00B7 Connecting",
                color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f),
            )
            Text("%02d:%02d".format(seconds / 60, seconds % 60), color = red, fontSize = 13.sp)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.width(92.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                stages.forEach { stage ->
                    val state = stateOf(stage)
                    val color = when (state) {
                        AutoStageState.DONE -> done
                        AutoStageState.RUNNING -> red
                        AutoStageState.FAILED -> Color(0xFFFFB547)
                        else -> dim
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(8.dp).background(color, CircleShape))
                        Text("  ${stage.english}", color = color, fontSize = 11.sp, maxLines = 1)
                    }
                }
            }
            Column(
                Modifier.weight(1f).background(Color(0x14FFFFFF), RoundedCornerShape(14.dp)).padding(8.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                LightningView(
                    // Animation strength follows the stage; these are not speed measurements.
                    downloadBps = if (strong) 10_000L * 1024 else 0L,
                    uploadBps = if (strong) 10_000L * 1024 else 0L,
                    pingMs = if (failed) -1L else if (strong) 10L else 900L,
                    moving = motionEnabled,
                    modifier = Modifier.size(92.dp).alpha(if (strong && motionEnabled) blink else 1f),
                )
                Text(name, color = Color.White, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (note.isNotBlank()) {
                    Text(note, color = dim, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        if (tested != null || working != null || best != null) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Fact("Tested", tested, Modifier.weight(1f))
                Fact("Working", working, Modifier.weight(1f))
                Fact("Best", best?.let { "$it ms" }, Modifier.weight(1f))
            }
        }
        Text(
            "Logs \u203A", color = red, fontSize = 12.sp,
            modifier = Modifier.clickable(onClick = onLogClick).padding(vertical = 2.dp),
        )
    }
}

@Composable
private fun Fact(label: String, value: String?, modifier: Modifier) {
    Column(modifier.background(Color(0x14FFFFFF), RoundedCornerShape(10.dp)).padding(horizontal = 8.dp, vertical = 5.dp)) {
        Text(label, color = dim, fontSize = 10.sp)
        Text(value ?: "\u2014", color = Color.White, fontSize = 13.sp, maxLines = 1)
    }
}
