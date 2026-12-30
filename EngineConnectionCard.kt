package com.uacspoofer.mobile.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.uacspoofer.mobile.core.ConnectionState
import com.uacspoofer.mobile.core.ConnectionStateStore
import com.uacspoofer.mobile.engine.EngineMode
import com.uacspoofer.mobile.engine.direct.DirectVerifyStore
import com.uacspoofer.mobile.engine.pow.PowEngineStore
import com.uacspoofer.mobile.engine.pow.PowLiveExit
import com.uacspoofer.mobile.engine.pow.PowStatusStore
import com.uacspoofer.mobile.engine.direct.DirectLaneState
import com.uacspoofer.mobile.engine.direct.DirectScanStore
import com.uacspoofer.mobile.engine.direct.DirectStatusStore
import com.uacspoofer.mobile.engine.tor.TorEngineStore
import com.uacspoofer.mobile.engine.tor.TorFlowStageId
import com.uacspoofer.mobile.engine.tor.TorLiveFlow
import com.uacspoofer.mobile.profiles.ProfileStore
import com.uacspoofer.mobile.profiles.ProxyProfile
import com.uacspoofer.mobile.vpn.ExitIpInfoRepository
import com.uacspoofer.mobile.vpn.LivePing
import com.uacspoofer.mobile.vpn.TrafficStatsStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

private val green = Color(0xFF4ADE80)
private val grey = Color(0xFF8A9BB0)
private const val SAMPLES = 40

/** Card colour per engine. */
internal fun engineCardColor(engine: EngineMode) = when (engine) {
    EngineMode.UAC_DIRECT -> Color(0xFFF5C451)
    EngineMode.UAC_POW -> Color(0xFFB794F6)
    EngineMode.TOR_WEBTUNNEL -> Color(0xFF60A5FA)
    EngineMode.XRAY_CF -> Color(0xFFF87171)
}

private fun amount(bytes: Long): String = when {
    bytes >= 1L shl 30 -> "%.2f GB".format(bytes / (1L shl 30).toDouble())
    bytes >= 1L shl 20 -> "%.1f MB".format(bytes / (1L shl 20).toDouble())
    bytes >= 1L shl 10 -> "%.0f KB".format(bytes / 1024.0)
    else -> "$bytes B"
}

/** Home card for every engine: replaces the traffic boxes, the slogan card and the dotted wave. */
@Composable
internal fun EngineHomeCard(
    engine: EngineMode,
    state: ConnectionState,
    profile: ProxyProfile,
    motionEnabled: Boolean,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current.applicationContext
    val pow = engine == EngineMode.UAC_POW
    val tor = engine.isTor
    val xray = engine.isXray
    val title = when (engine) {
        EngineMode.UAC_POW -> "UAC PoW"
        EngineMode.UAC_DIRECT -> "UAC Direct"
        EngineMode.TOR_WEBTUNNEL -> "Tor"
        EngineMode.XRAY_CF -> "Xray"
    }
    val tone = engineCardColor(engine)
    val connected = state == ConnectionState.CONNECTED
    val directScan by DirectScanStore.state.collectAsStateWithLifecycle()
    val powRoutes by PowStatusStore.autoRoutes.collectAsStateWithLifecycle()
    val powStatus by PowStatusStore.status.collectAsStateWithLifecycle()
    val powPath by PowLiveExit.path.collectAsStateWithLifecycle()
    val warpOnly by PowLiveExit.warpOnlyState.collectAsStateWithLifecycle()
    val powStore = remember(context) { PowEngineStore.get(context) }
    val powSettings by powStore.settings.collectAsStateWithLifecycle()
    val torStore = remember(context) { TorEngineStore.get(context) }
    val torSettings by torStore.settings.collectAsStateWithLifecycle()
    val torFlow by TorLiveFlow.snapshot.collectAsStateWithLifecycle()
    val profileStore = remember(context) { ProfileStore(context) }
    // With automatic selection the running config can differ from the selected one.
    val running = remember(state, profile.id) {
        if (xray && state == ConnectionState.CONNECTED) profileStore.activeProfile() ?: profile else profile
    }
    val bridge = torFlow.stages[TorFlowStageId.CIRCUITS]?.detail.orEmpty()
    val laneId: String?
    val address: String
    if (pow) {
        val route = powRoutes.firstOrNull { it.state.active }
        laneId = route?.path?.id
        address = route?.peer.orEmpty()
    } else if (tor || xray) {
        laneId = null
        address = if (xray) "${running.serverHost}:${running.serverPort}" else ""
    } else {
        val lane = directScan.lanes.entries.firstOrNull { it.value.state == DirectLaneState.SELECTED }
        laneId = lane?.key?.id
        address = lane?.value?.route ?: lane?.value?.current.orEmpty()
    }
    val routeName = when (laneId) {
        "h2_v4" -> "H2 \u00B7 IPv4"
        "h2_v6" -> "H2 \u00B7 IPv6"
        "h3_scout", "h3_v4" -> "H3 Scout"
        "xhope" -> "XHope"
        "wireguard_c6", "wg_c6" -> "WireGuard C6"
        else -> when {
            pow -> powStatus.outerLabel.ifBlank { null }
            tor -> bridge.ifBlank { null }
            xray -> running.name.ifBlank { null }
            else -> null
        }
    }
    val shape = RoundedCornerShape(22.dp)
    val frame = modifier
        .background(Color(0xE60E1420), shape)
        .border(1.5.dp, tone.copy(alpha = if (connected) 0.8f else 0.35f), shape)
        .padding(12.dp)

    if (!connected) {
        Column(frame, verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, color = tone, fontSize = 14.sp, fontWeight = FontWeight.Bold)
            Text(
                if (routeName != null) "Last route: $routeName  $address" else "Not connected",
                color = grey, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
        return
    }

    val traffic by TrafficStatsStore.stats.collectAsStateWithLifecycle()
    val latest by rememberUpdatedState(traffic)
    val status by DirectStatusStore.status.collectAsStateWithLifecycle()
    val check by DirectVerifyStore.check.collectAsStateWithLifecycle()
    val exitRepository = remember(context) { ExitIpInfoRepository.get(context) }
    val exitState by exitRepository.state.collectAsStateWithLifecycle()
    val profileId = profile.id
    val lookupId = ExitIpInfoRepository.lookupId(
        profileId,
        torEngine = tor,
        exitCountryCode = when {
            tor -> torSettings.exitCountryCode
            pow && !warpOnly -> powSettings.exitCountryCode
            else -> ""
        },
        powEngine = pow,
        powWarpOnly = pow && warpOnly,
        directModeKey = status.exitLookupKey.takeIf { engine.isDirect },
    )
    val exit = exitState.info.takeIf { exitState.profileId == lookupId }

    val down = remember { mutableStateListOf<Long>() }
    val up = remember { mutableStateListOf<Long>() }
    var seconds by remember { mutableStateOf(0L) }
    var ping by remember { mutableStateOf<Long?>(null) }

    LaunchedEffect(Unit) {
        while (true) {
            val since = ConnectionStateStore.connectedSince.value
            seconds = if (since == null) 0 else ((android.os.SystemClock.elapsedRealtime() - since) / 1000).coerceAtLeast(0)
            down.add(latest.downloadBytesPerSecond)
            up.add(latest.uploadBytesPerSecond)
            if (down.size > SAMPLES) down.removeAt(0)
            if (up.size > SAMPLES) up.removeAt(0)
            delay(1_000)
        }
    }
    LaunchedEffect(lookupId) {
        delay(2_000)
        repeat(3) {
            exitRepository.refresh(profileId)
            delay(20_000)
        }
    }
    LaunchedEffect(Unit) {
        while (true) {
            if (!LivePing.shouldDefer(context)) {
                ping = withContext(Dispatchers.IO) { runCatching { LivePing.measure(context) }.getOrNull() }
            }
            delay(LivePing.INTERVAL_MS)
        }
    }

    Column(frame, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(8.dp).background(green, CircleShape))
            Text(
                "  $title", color = Color.White, fontSize = 14.sp,
                fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f),
            )
            Text(
                "%02d:%02d:%02d".format(seconds / 3600, seconds / 60 % 60, seconds % 60),
                color = tone, fontSize = 13.sp,
            )
        }
        Text(
            if (routeName != null) "$routeName  \u00B7  $address" else "Route: \u2014",
            color = grey, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
        Row(Modifier.fillMaxWidth()) {
            Speed("\u2193 Download", traffic.downloadBytesPerSecond, traffic.downloadBytes, tone, Modifier.weight(1f))
            Speed("\u2191 Upload", traffic.uploadBytesPerSecond, traffic.uploadBytes, green, Modifier.weight(1f))
        }
        Graph(
            down, up, tone, traffic.downloadBytesPerSecond, traffic.uploadBytesPerSecond,
            motionEnabled, xray, ping,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Tile("Ping", ping?.let { "$it ms" } ?: "\u2014", Modifier.weight(1f))
            val country = exit?.countryCode?.ifBlank { null }
                ?: when {
                    pow -> powStatus.exitRegion
                    engine.isDirect -> status.exitCountryCode
                    else -> ""
                }.ifBlank { null }
            Tile(
                "Exit" + country?.let { " \u00B7 ${flag(it)}$it" }.orEmpty(),
                exit?.ipAddress ?: "\u2014",
                Modifier.weight(1f),
            )
        }
        if (tor || xray) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                if (tor) {
                    Tile("Bridge", bridge.ifBlank { "\u2014" }, Modifier.weight(1f))
                    Tile(
                        "Exit choice",
                        torSettings.exitCountryCode.ifBlank { "Auto" }.uppercase(),
                        Modifier.weight(1f),
                    )
                } else {
                    Tile(
                        "Protocol",
                        listOf(running.protocol.name, running.network, running.security)
                            .filter { it.isNotBlank() }.joinToString(" \u00B7 ").uppercase(),
                        Modifier.weight(1f),
                    )
                    Tile("SNI", running.sni.ifBlank { "\u2014" }, Modifier.weight(1f))
                }
            }
        } else if (pow) {
            // PoW has two layers: the outer WARP tunnel and Psiphon inside it.
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Tile(
                    "Outer layer",
                    listOf(powPath.outerProtocol, powPath.outerTransport)
                        .filter { it.isNotBlank() }.joinToString(" \u00B7 ").uppercase().ifBlank { "\u2014" },
                    Modifier.weight(1f),
                )
                Tile(
                    "Psiphon",
                    if (warpOnly) "Off (WARP only)" else powPath.psiphonProtocol.ifBlank { "\u2014" },
                    Modifier.weight(1f),
                )
            }
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Tile(
                    "DNS" + status.selectedDnsLabel?.let { " \u00B7 $it" }.orEmpty(),
                    status.selectedDnsLatencyMs?.let { "$it ms" } ?: "\u2014",
                    Modifier.weight(1f),
                )
                val result = check
                Tile(
                    "Internet check",
                    when {
                        result == null -> "\u2014"
                        !result.passed -> "Failed"
                        result.httpsMs != null -> "Passed \u00B7 ${result.httpsMs} ms"
                        else -> "Passed"
                    },
                    Modifier.weight(1f),
                )
            }
        }
    }
}

/** Two-letter country code to its flag emoji; empty for anything else. */
private fun flag(code: String): String {
    val letters = code.trim().uppercase()
    if (letters.length != 2 || letters.any { it !in 'A'..'Z' }) return ""
    return letters.map { String(Character.toChars(0x1F1E6 + (it - 'A'))) }.joinToString("") + " "
}

@Composable
private fun Speed(label: String, rate: Long, total: Long, color: Color, modifier: Modifier) {
    Column(modifier) {
        Text(label, color = color, fontSize = 11.sp)
        Text("${amount(rate)}/s", color = Color.White, fontSize = 19.sp, fontWeight = FontWeight.Bold)
        Text("Total ${amount(total)}", color = grey, fontSize = 10.sp)
    }
}

@Composable
private fun Tile(label: String, value: String, modifier: Modifier) {
    Column(modifier.background(Color(0x14FFFFFF), RoundedCornerShape(10.dp)).padding(horizontal = 8.dp, vertical = 5.dp)) {
        Text(label, color = grey, fontSize = 10.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(value, color = Color.White, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** 0..1 on a log scale: nothing below 1 KB/s, full at about 4 MB/s. */
private fun speedLevel(rate: Long): Float =
    if (rate <= 1_024) 0f else (kotlin.math.ln(rate / 1024.0) / kotlin.math.ln(4096.0)).coerceIn(0.0, 1.0).toFloat()

/** Speed history. Xray shows a fixed lightning bolt that branches with traffic; others show moving dots. */
@Composable
private fun Graph(
    down: List<Long>,
    up: List<Long>,
    tone: Color,
    downRate: Long,
    upRate: Long,
    motionEnabled: Boolean,
    lightning: Boolean,
    ping: Long?,
) {
    val speed by rememberUpdatedState(downRate + upRate)
    val pingLevel = if (ping != null) ((1_000 - ping) / 900f).coerceIn(0f, 1f) else 0f
    val duration = if (motionEnabled) 700 else 0
    val downLevel by animateFloatAsState(speedLevel(downRate), tween(duration), label = "bolt-down")
    val upLevel by animateFloatAsState(speedLevel(upRate), tween(duration), label = "bolt-up")
    val quality by animateFloatAsState(pingLevel, tween(duration), label = "bolt-ping")
    var shift by remember { mutableStateOf(0f) }
    LaunchedEffect(motionEnabled, lightning) {
        if (!motionEnabled || lightning) return@LaunchedEffect
        var previous = 0L
        while (true) {
            withFrameNanos { now ->
                if (previous != 0L && speed > 1_024) {
                    // 1 KB/s barely moves; about 4 MB/s is full speed.
                    val level = (kotlin.math.ln(speed / 1024.0) / kotlin.math.ln(4096.0)).coerceIn(0.0, 1.0)
                    shift = (shift + ((now - previous) / 1e9 * (0.02 + 0.3 * level)).toFloat()) % 1f
                }
                previous = now
            }
        }
    }
    Canvas(Modifier.fillMaxWidth().height(if (lightning) 92.dp else 46.dp).clipToBounds()) {
        val top = maxOf(down.maxOrNull() ?: 0L, up.maxOrNull() ?: 0L, 10_240L).toFloat()
        if (lightning) {
            // Bolt on top, speed history in its own strip below so they never cross.
            val boltHeight = size.height * 0.68f
            bolt(boltHeight, downLevel, upLevel, quality, tone)
            line(down, top, tone, boltHeight)
            line(up, top, green, boltHeight)
        } else {
            repeat(36) { i ->
                val x = ((i * 0.618f + shift) % 1f) * size.width
                val y = size.height * (0.55f + 0.42f * ((i * 0.377f) % 1f))
                drawCircle(tone.copy(alpha = 0.5f), radius = (1 + i % 2).dp.toPx(), center = Offset(x, y))
            }
            line(down, top, tone)
            line(up, top, green)
        }
    }
}

/** Fixed spine of the bolt: x as a fraction of the width, y as an offset from the middle (-1..1). */
private val spine = listOf(
    0.00f to 0.00f, 0.07f to -0.14f, 0.13f to 0.10f, 0.22f to -0.06f, 0.28f to 0.18f,
    0.37f to -0.02f, 0.44f to -0.18f, 0.51f to 0.08f, 0.60f to -0.08f, 0.66f to 0.16f,
    0.75f to -0.04f, 0.82f to -0.16f, 0.89f to 0.06f, 0.95f to -0.05f, 1.00f to 0.00f,
)

/** Spine points that sprout branches, ordered so that even a few branches are spread out. */
private val branchSpots = intArrayOf(6, 3, 10, 8, 1, 12, 5, 9, 2, 11)

/**
 * The shape never moves. Download grows branches below, upload grows branches above,
 * and a good ping makes the spine brighter and thicker.
 */
private fun DrawScope.bolt(height: Float, down: Float, up: Float, quality: Float, tone: Color) {
    val points = spine.map { (x, y) -> Offset(x * size.width, height / 2f + y * height * 0.5f) }
    val path = Path().apply {
        moveTo(points.first().x, points.first().y)
        points.drop(1).forEach { lineTo(it.x, it.y) }
    }
    branches(points, height, up, -1f, green)
    branches(points, height, down, 1f, tone)
    fun stroke(width: Float) = Stroke(width = width, cap = StrokeCap.Round, join = StrokeJoin.Round)
    drawPath(path, tone.copy(alpha = 0.10f + 0.18f * quality), style = stroke((5f + 4f * quality).dp.toPx()))
    drawPath(path, Color.White.copy(alpha = 0.55f + 0.4f * quality), style = stroke((1.2f + 0.8f * quality).dp.toPx()))
}

private fun DrawScope.branches(points: List<Offset>, height: Float, level: Float, side: Float, color: Color) {
    val amount = level * branchSpots.size
    branchSpots.forEachIndexed { order, spot ->
        // The newest branch grows out gradually instead of popping in.
        val grown = (amount - order).coerceIn(0f, 1f)
        if (grown <= 0f) return@forEachIndexed
        val from = points[spot]
        val length = height * (0.24f + 0.04f * (order % 4)) * grown
        val lean = if (spot % 2 == 0) 1f else 0.6f
        val knee = from + Offset(length * 0.45f * lean, side * length * 0.45f)
        val end = knee + Offset(length * 0.6f, side * length * 0.35f)
        val fork = knee + Offset(length * 0.05f, side * length * 0.55f)
        val width = 1.4.dp.toPx()
        drawLine(color.copy(alpha = 0.85f), from, knee, width, StrokeCap.Round)
        drawLine(color.copy(alpha = 0.65f), knee, end, width * 0.75f, StrokeCap.Round)
        if (order % 2 == 0) drawLine(color.copy(alpha = 0.45f), knee, fork, width * 0.6f, StrokeCap.Round)
    }
}

private fun DrawScope.line(values: List<Long>, top: Float, color: Color, from: Float = 0f) {
    if (values.size < 2) return
    val path = Path()
    values.forEachIndexed { i, value ->
        val x = size.width * (SAMPLES - values.size + i) / (SAMPLES - 1)
        val y = size.height - 3f - (size.height - from - 6f) * (value / top).coerceIn(0f, 1f)
        if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
    }
    drawPath(path, color, style = Stroke(width = 2.dp.toPx()))
}
