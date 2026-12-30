package com.uacspoofer.mobile.ui

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import com.uacspoofer.mobile.engine.tor.TorTransport

// Designed on a 300 x 240 sheet, then scaled to the view.
private val hops = listOf(Offset(40f, 170f), Offset(108f, 65f), Offset(190f, 175f), Offset(260f, 70f))
private val core = Color(0xFF0E1420)
private val pixels = listOf(
    -1 to -1, 0 to 0, 1 to -1, -1 to 1, 1 to 1, 2 to 0, 0 to -2, -2 to 0,
)

/**
 * Tor icon: a bridge and three relays.
 * The first node is an arch for WebTunnel, scattered pixels for obfs4.
 *
 * @param built how many of the three links are up (0..3).
 * @param moving false draws a still picture (pause, reduced motion).
 * @param healthy false dims the icon (the ping check failed).
 */
@Composable
internal fun TorHopsView(
    transport: TorTransport?,
    built: Int,
    bytesPerSecond: Long,
    color: Color,
    moving: Boolean,
    healthy: Boolean,
    modifier: Modifier = Modifier,
) {
    val rate by rememberUpdatedState(bytesPerSecond)
    var travel by remember { mutableStateOf(0f) }
    var clock by remember { mutableStateOf(0f) }
    LaunchedEffect(moving) {
        if (!moving) return@LaunchedEffect
        var previous = 0L
        while (true) {
            withFrameNanos { now ->
                if (previous != 0L) {
                    val seconds = (now - previous) / 1e9f
                    travel = (travel + seconds * (0.06f + 0.4f * trafficLevel(rate))) % 1f
                    clock = (clock + seconds * 0.3f) % 1f
                }
                previous = now
            }
        }
    }
    Canvas(modifier) {
        val factor = minOf(size.width / 300f, size.height / 240f)
        val strength = if (healthy) 1f else 0.4f
        scale(factor, pivot = Offset.Zero) {
            links(built, color, strength)
            hops.forEachIndexed { index, center ->
                val tint = color.copy(alpha = strength * if (index <= built) 1f else 0.3f)
                when {
                    index == 0 && transport == TorTransport.WEBTUNNEL -> arch(center, tint)
                    index == 0 && transport == TorTransport.OBFS4 -> scatter(center, tint, clock)
                    else -> relay(center, tint)
                }
            }
            if (built >= 3) {
                // 1..6 light dots: more traffic means more of them, moving faster.
                val count = 1 + (trafficLevel(rate) * 5).toInt()
                repeat(count) { i ->
                    val along = (travel + i.toFloat() / count) % 1f * 3f
                    val link = along.toInt().coerceAtMost(2)
                    val from = hops[link]
                    val to = hops[link + 1]
                    drawCircle(Color.White.copy(alpha = strength), 7f, from + (to - from) * (along - link))
                }
            }
        }
    }
}

/** 0..1 on a log scale: nothing below 1 KB/s, full at about 4 MB/s. */
private fun trafficLevel(rate: Long): Float =
    if (rate <= 1_024) 0f else (kotlin.math.ln(rate / 1024.0) / kotlin.math.ln(4096.0)).coerceIn(0.0, 1.0).toFloat()

private fun DrawScope.links(built: Int, color: Color, strength: Float) {
    val dashes = PathEffect.dashPathEffect(floatArrayOf(6f, 10f))
    for (i in 0 until 3) {
        val up = i < built
        drawLine(
            color.copy(alpha = strength * if (up) 0.55f else 0.15f),
            hops[i], hops[i + 1],
            strokeWidth = 4f, cap = StrokeCap.Round, pathEffect = if (up) null else dashes,
        )
    }
}

private fun DrawScope.relay(center: Offset, color: Color) {
    drawCircle(core, 17f, center)
    drawCircle(color, 17f, center, style = Stroke(5f))
}

private fun DrawScope.arch(center: Offset, color: Color) {
    drawCircle(core, 26f, center)
    for ((radius, top) in listOf(22f to 0f, 10f to 4f)) {
        val y = center.y + top
        val bottom = center.y + 20f
        drawArc(
            color, startAngle = 180f, sweepAngle = 180f, useCenter = false,
            topLeft = Offset(center.x - radius, y - radius), size = Size(radius * 2, radius * 2),
            style = Stroke(5f, cap = StrokeCap.Round),
        )
        drawLine(color, Offset(center.x - radius, y), Offset(center.x - radius, bottom), 5f, StrokeCap.Round)
        drawLine(color, Offset(center.x + radius, y), Offset(center.x + radius, bottom), 5f, StrokeCap.Round)
    }
}

private fun DrawScope.scatter(center: Offset, color: Color, clock: Float) {
    drawCircle(core, 26f, center)
    pixels.forEachIndexed { index, (x, y) ->
        val wave = kotlin.math.abs(kotlin.math.sin(clock * 4f * Math.PI.toFloat() + index * 1.7f))
        drawRect(
            color.copy(alpha = color.alpha * (0.45f + 0.55f * wave)),
            topLeft = Offset(center.x + x * 11f - 5f, center.y + y * 11f - 5f),
            size = Size(10f, 10f),
        )
    }
}
