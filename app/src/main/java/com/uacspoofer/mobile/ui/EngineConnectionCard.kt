package com.uacspoofer.mobile.ui

import androidx.compose.foundation.Canvas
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
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.platform.LocalConfiguration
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
import com.uacspoofer.mobile.engine.direct.DirectEngineStore
import com.uacspoofer.mobile.engine.pow.PowEngineSettings
import com.uacspoofer.mobile.engine.pow.PowEngineStore
import com.uacspoofer.mobile.engine.pow.PowLiveExit
import com.uacspoofer.mobile.engine.pow.PowStatusStore
import com.uacspoofer.mobile.engine.direct.DirectLaneState
import com.uacspoofer.mobile.engine.direct.DirectScanStore
import com.uacspoofer.mobile.engine.direct.DirectStatusStore
import com.uacspoofer.mobile.engine.tor.TorEngineStore
import com.uacspoofer.mobile.engine.tor.TorFlowStageId
import com.uacspoofer.mobile.engine.tor.TorLiveFlow
import com.uacspoofer.mobile.engine.tor.TorTransport
import com.uacspoofer.mobile.profiles.ProfileStore
import com.uacspoofer.mobile.profiles.ProxyProfile
import com.uacspoofer.mobile.vpn.ExitIpInfoRepository
import com.uacspoofer.mobile.vpn.LivePing
import com.uacspoofer.mobile.vpn.TrafficStatsStore
import com.uacspoofer.mobile.vpn.VpnPauseStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

private val green = Color(0xFF4ADE80)
private val grey = Color(0xFF8A9BB0)
private const val SAMPLES = 40
private const val MAX_BPS = 10_000L * 1024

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

/** The ring's name for the WARP method that is carrying the tunnel. */
internal fun powRingMethod(protocol: String, transport: String, laneId: String?): String = when {
    protocol == "gool" -> "wow"
    protocol == "wireguard" || transport.startsWith("wireguard") -> "wg"
    transport == "xhope" -> "xhope"
    transport == "h2" -> if (laneId == "h2_v6") "h2v6" else "h2v4"
    transport.startsWith("h3") -> "masque"
    // No WARP protocol in a connected session means Psiphon alone.
    protocol.isEmpty() -> "psiphon"
    else -> "auto"
}

/** Home card for every engine: replaces the traffic boxes, the slogan card and the dotted wave. */
@Composable
internal fun EngineHomeCard(
    engine: EngineMode,
    state: ConnectionState,
    profile: ProxyProfile,
    motionEnabled: Boolean,
    paused: Boolean,
    onLogClick: () -> Unit,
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
    // While paused nothing goes through the tunnel, so the card turns amber and hides tunnel data.
    val tone = if (paused) Color(0xFFFFB547) else engineCardColor(engine)
    val connected = state == ConnectionState.CONNECTED || paused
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

    // Known once a bridge has carried the circuit; until then the first node is a plain circle.
    val torTransport = torFlow.stages[TorFlowStageId.CIRCUITS]?.facts
        ?.firstOrNull { it.first == "transport" }?.second?.let { TorTransport.fromId(it) }

    // The connect button gets whatever height the card leaves. Without a limit a tall connecting card
    // shrinks it to nothing (and closes the app on some phones), so the card scrolls instead.
    val tallest = (LocalConfiguration.current.screenHeightDp * 0.36f).dp
    val connectingScroll = rememberScrollState()

    if (xray && state == ConnectionState.CONNECTING && !paused) {
        XrayConnectingCard(
            profile, motionEnabled, onLogClick,
            modifier.heightIn(max = tallest).verticalScroll(connectingScroll),
        )
        return
    }

    if (pow && state == ConnectionState.CONNECTING && !paused) {
        PowConnectingPanel(
            exit = powSettings.exitMode,
            motionEnabled = motionEnabled,
            modifier = modifier
                .heightIn(max = tallest)
                .background(Color(0xE60E1420), shape)
                .border(1.5.dp, tone.copy(alpha = 0.8f), shape)
                .verticalScroll(connectingScroll)
                .padding(12.dp),
        )
        return
    }

    if (engine.isDirect && state == ConnectionState.CONNECTING && !paused) {
        DirectConnectingPanel(
            motionEnabled = motionEnabled,
            modifier = modifier
                .heightIn(max = tallest)
                .background(Color(0xE60E1420), shape)
                .border(1.5.dp, tone.copy(alpha = 0.8f), shape)
                .verticalScroll(connectingScroll)
                .padding(12.dp),
        )
        return
    }

    if (!connected) {
        val directStatus by DirectStatusStore.status.collectAsStateWithLifecycle()
        val building = tor && state == ConnectionState.CONNECTING
        val percent = torFlow.percent
        Row(frame, verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(title, color = tone, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                Text(
                    when {
                        building -> "Connecting\u2026 $percent%"
                        // The top bar is gone for PoW, so a failure is reported here.
                        pow && state == ConnectionState.ERROR && powStatus.detail.isNotBlank() -> powStatus.detail
                        engine.isDirect && state == ConnectionState.ERROR && directStatus.detail.isNotBlank() ->
                            directStatus.detail
                        routeName != null -> "Last route: $routeName  $address"
                        else -> "Not connected"
                    },
                    color = grey, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
            if (building) {
                TorHopsView(
                    transport = null,
                    // Follows Tor's own bootstrap percentage.
                    built = when {
                        torFlow.percent >= 75 -> 2
                        torFlow.percent >= 15 -> 1
                        else -> 0
                    },
                    bytesPerSecond = 0,
                    color = tone,
                    moving = motionEnabled,
                    healthy = true,
                    modifier = Modifier.size(96.dp),
                )
            }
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
    var pingTried by remember { mutableStateOf(false) }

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
            if (!VpnPauseStore.isPaused()) exitRepository.refresh(profileId)
            delay(20_000)
        }
    }
    LaunchedEffect(Unit) {
        while (true) {
            if (!VpnPauseStore.isPaused() && !LivePing.shouldDefer(context)) {
                ping = withContext(Dispatchers.IO) { runCatching { LivePing.measure(context) }.getOrNull() }
                pingTried = true
            }
            delay(LivePing.INTERVAL_MS)
        }
    }

    Column(frame, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(8.dp).background(if (paused) tone else green, CircleShape))
            Text(
                if (paused) "  $title \u00B7 Paused" else "  $title", color = Color.White, fontSize = 14.sp,
                fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f),
            )
            Text(
                "%02d:%02d:%02d".format(seconds / 3600, seconds / 60 % 60, seconds % 60),
                color = tone, fontSize = 13.sp,
            )
        }
        Text(
            when {
                paused -> "Traffic is not going through the tunnel"
                routeName != null -> "$routeName  \u00B7  $address"
                else -> "Route: \u2014"
            },
            color = grey, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
        Row(Modifier.fillMaxWidth()) {
            Speed("\u2193 Download", if (paused) 0 else traffic.downloadBytesPerSecond, traffic.downloadBytes, tone, Modifier.weight(1f))
            Speed("\u2191 Upload", if (paused) 0 else traffic.uploadBytesPerSecond, traffic.uploadBytes, green, Modifier.weight(1f))
            if (xray) {
                LightningView(
                    // Paused: the animation's full-power flashing look, as a pause signal (not a measurement).
                    downloadBps = if (paused) MAX_BPS else traffic.downloadBytesPerSecond,
                    uploadBps = if (paused) MAX_BPS else traffic.uploadBytesPerSecond,
                    // Until the first measurement show the weakest ping; a failed one is a real -1.
                    pingMs = if (paused) 10L else ping ?: if (pingTried) -1L else 450L,
                    moving = motionEnabled,
                    modifier = Modifier.size(96.dp),
                )
            } else if (tor) {
                TorHopsView(
                    transport = torTransport,
                    built = 3,
                    bytesPerSecond = traffic.downloadBytesPerSecond + traffic.uploadBytesPerSecond,
                    color = tone,
                    moving = motionEnabled && !paused,
                    healthy = paused || ping != null || !pingTried,
                    modifier = Modifier.size(96.dp),
                )
            } else if (engine.isDirect) {
                val directStore = remember(context) { DirectEngineStore.get(context) }
                val directSettings by directStore.settings.collectAsStateWithLifecycle()
                val rings = directRings(status, directSettings, connected = true)
                DirectGateView(
                    state = if (paused) "paused" else "connected",
                    carrier = directCarrierLabel(laneId),
                    exit = directSettings.exitProvider.id,
                    rings = rings,
                    downloadBps = traffic.downloadBytesPerSecond,
                    uploadBps = traffic.uploadBytesPerSecond,
                    pingMs = ping ?: if (pingTried) null else 450L,
                    moving = motionEnabled,
                    modifier = Modifier.size(width = 124.dp, height = 90.dp),
                )
            } else if (pow) {
                PowRingView(
                    method = powRingMethod(powPath.outerProtocol, powPath.outerTransport, laneId),
                    exit = when {
                        warpOnly -> PowEngineSettings.EXIT_WARP
                        powPath.mode == PowEngineSettings.EXIT_PSIPHON || powPath.mode == "direct" ->
                            PowEngineSettings.EXIT_PSIPHON
                        else -> PowEngineSettings.EXIT_CHAIN
                    },
                    state = if (paused) "paused" else "connected",
                    progress = 100,
                    downloadBps = traffic.downloadBytesPerSecond,
                    uploadBps = traffic.uploadBytesPerSecond,
                    // Until the first measurement show a weak ping; a failed one is null.
                    pingMs = ping ?: if (pingTried) null else 450L,
                    moving = motionEnabled,
                    modifier = Modifier.size(96.dp),
                )
            }
        }
        if (!paused) Graph(down, up, tone, traffic.downloadBytesPerSecond + traffic.uploadBytesPerSecond, motionEnabled, false, ping)
        if (paused) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Tile("Ping", "\u2014", Modifier.weight(1f))
                Tile("Exit", "Off tunnel", Modifier.weight(1f))
                Tile("Logs \u203A", "Open", Modifier.weight(1f).clickable(onClick = onLogClick))
            }
        } else {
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

/** Speed history with dots behind it; the dots move faster when more real traffic flows. */
@Composable
private fun Graph(
    down: List<Long>,
    up: List<Long>,
    tone: Color,
    rate: Long,
    motionEnabled: Boolean,
    lightning: Boolean,
    ping: Long?,
) {
    val speed by rememberUpdatedState(rate)
    // 0..1 from real numbers: mostly speed, plus how low the ping is.
    val speedLevel = if (rate > 1_024) (kotlin.math.ln(rate / 1024.0) / kotlin.math.ln(4096.0)).coerceIn(0.0, 1.0) else 0.0
    val pingLevel = if (ping != null) ((1_000 - ping) / 900.0).coerceIn(0.0, 1.0) else 0.0
    val energy = (0.65 * speedLevel + 0.35 * pingLevel).toFloat()
    var seed by remember { mutableStateOf(1) }
    if (lightning) {
        LaunchedEffect(motionEnabled) {
            while (motionEnabled) {
                delay(120)
                seed++
            }
        }
    }
    var shift by remember { mutableStateOf(0f) }
    LaunchedEffect(motionEnabled) {
        if (!motionEnabled) return@LaunchedEffect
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
    Canvas(Modifier.fillMaxWidth().height(if (lightning) 64.dp else 46.dp).clipToBounds()) {
        if (lightning) bolts(energy, seed, tone) else repeat(36) { i ->
            val x = ((i * 0.618f + shift) % 1f) * size.width
            val y = size.height * (0.55f + 0.42f * ((i * 0.377f) % 1f))
            drawCircle(tone.copy(alpha = 0.5f), radius = (1 + i % 2).dp.toPx(), center = Offset(x, y))
        }
        val top = maxOf(down.maxOrNull() ?: 0L, up.maxOrNull() ?: 0L, 10_240L).toFloat()
        line(down, top, tone)
        line(up, top, green)
    }
}

/** Electric arcs: more energy means longer, more numerous and more branched bolts. */
private fun DrawScope.bolts(energy: Float, seed: Int, tone: Color) {
    if (energy <= 0f) return
    val random = java.util.Random(seed.toLong())
    val reach = size.width * (0.2f + 0.8f * energy)
    val start = (size.width - reach) / 2f
    repeat(1 + (energy * 3).toInt()) { bolt ->
        val path = Path()
        var x = start
        var y = size.height * (0.3f + 0.4f * random.nextFloat())
        path.moveTo(x, y)
        val steps = 14
        for (step in 1..steps) {
            x = start + reach * step / steps
            y = (y + (random.nextFloat() - 0.5f) * size.height * (0.25f + 0.45f * energy))
                .coerceIn(2f, size.height - 2f)
            path.lineTo(x, y)
            if (random.nextFloat() < energy * 0.3f) {
                val end = Offset(x + 18.dp.toPx() * random.nextFloat(), y + (random.nextFloat() - 0.5f) * size.height * 0.7f)
                drawLine(tone.copy(alpha = 0.45f), Offset(x, y), end, strokeWidth = 1.dp.toPx())
            }
        }
        val strength = if (bolt == 0) 1f else 0.5f
        drawPath(path, tone.copy(alpha = 0.2f * strength), style = Stroke(width = (4f + 5f * energy).dp.toPx()))
        drawPath(path, Color.White.copy(alpha = 0.65f * strength), style = Stroke(width = 1.dp.toPx()))
    }
}

private fun DrawScope.line(values: List<Long>, top: Float, color: Color) {
    if (values.size < 2) return
    val path = Path()
    values.forEachIndexed { i, value ->
        val x = size.width * (SAMPLES - values.size + i) / (SAMPLES - 1)
        val y = size.height - 3f - (size.height - 6f) * (value / top).coerceIn(0f, 1f)
        if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
    }
    drawPath(path, color, style = Stroke(width = 2.dp.toPx()))
}
