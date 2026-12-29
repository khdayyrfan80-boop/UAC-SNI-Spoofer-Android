package com.uacspoofer.mobile.ui

import android.content.Context
import android.os.SystemClock
import com.uacspoofer.mobile.core.ConnectionState
import com.uacspoofer.mobile.core.ConnectionStateStore
import com.uacspoofer.mobile.core.VpnController
import com.uacspoofer.mobile.engine.EngineMode
import com.uacspoofer.mobile.engine.EngineModeStore
import com.uacspoofer.mobile.engine.direct.DirectLaneStore
import com.uacspoofer.mobile.engine.pow.PowAutoStore
import com.uacspoofer.mobile.engine.pow.PowCoreConfig
import com.uacspoofer.mobile.engine.pow.PowEngineSettings
import com.uacspoofer.mobile.engine.pow.PowEngineStore
import com.uacspoofer.mobile.license.LicenseManager
import com.uacspoofer.mobile.settings.AdvancedSettingsStore
import com.uacspoofer.mobile.settings.CONNECTION_MODE_PROXY
import com.uacspoofer.mobile.settings.CONNECTION_MODE_TUNNEL
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal enum class PilotStatus { WAITING, TESTING, OK, FAILED, LOCKED, STOPPED }

internal data class PilotMethod(
    val id: String,
    val name: String,
    val state: String = "",
    val address: String = "",
    val checked: Int = 0,
    val total: Int = 0,
    val ms: Long = 0,
)

internal data class PilotResult(
    val engine: EngineMode,
    val status: PilotStatus = PilotStatus.WAITING,
    val connectMs: Long = 0,
    val methods: List<PilotMethod> = emptyList(),
)

private val routeNames = listOf("H2 \u00B7 IPv4", "H2 \u00B7 IPv6", "H3 Scout", "XHope", "WireGuard C6")

private fun emptyMethods(engine: EngineMode): List<PilotMethod> {
    val ids = when (engine) {
        EngineMode.UAC_POW -> PowAutoStore.IDS
        EngineMode.UAC_DIRECT -> DirectLaneStore.IDS
        else -> return emptyList()
    }
    return ids.mapIndexed { i, id -> PilotMethod(id, routeNames[i]) }
}

/**
 * Tests the engines one after another with real connections. Android allows one VPN at a time,
 * so they cannot run side by side; inside PoW and Direct the core races its own routes.
 */
internal object PilotRunner {
    val order = listOf(EngineMode.UAC_POW, EngineMode.UAC_DIRECT, EngineMode.XRAY_CF, EngineMode.TOR_WEBTUNNEL)

    private val mutableResults = MutableStateFlow(order.map { PilotResult(it, methods = emptyMethods(it)) })
    val results = mutableResults.asStateFlow()
    private val mutableRunning = MutableStateFlow(false)
    val running = mutableRunning.asStateFlow()

    private val scope = MainScope()
    private var job: Job? = null

    private fun flags(context: Context) = context.getSharedPreferences("pilot", Context.MODE_PRIVATE)

    /** Tests run in proxy mode. Puts VPN mode back, also if the app was closed during a test. */
    fun restoreConnectionMode(context: Context) {
        if (mutableRunning.value || !flags(context).getBoolean("restore_vpn", false)) return
        AdvancedSettingsStore(context.applicationContext).update { it.copy(connectionMode = CONNECTION_MODE_TUNNEL) }
        flags(context).edit().remove("restore_vpn").apply()
    }

    fun cancel() {
        job?.cancel()
    }

    fun start(context: Context) {
        if (job?.isActive == true || mutableRunning.value) return
        val app = context.applicationContext
        mutableRunning.value = true
        mutableResults.value = order.map { PilotResult(it, methods = emptyMethods(it)) }
        job = scope.launch {
            val modes = EngineModeStore.get(app)
            val pow = PowEngineStore.get(app)
            val oldMode = modes.snapshot()
            val oldPow = pow.snapshot()
            val settings = AdvancedSettingsStore(app)
            val wasVpn = settings.snapshot().connectionMode != CONNECTION_MODE_PROXY
            try {
                // Drop any live connection first, then switch to proxy mode so no device VPN is created.
                disconnect(app)
                if (wasVpn) {
                    flags(app).edit().putBoolean("restore_vpn", true).apply()
                    settings.update { it.copy(connectionMode = CONNECTION_MODE_PROXY) }
                }
                order.forEach { test(app, it) }
            } finally {
                withContext(NonCancellable) {
                    disconnect(app)
                    pow.save(oldPow)
                    modes.setMode(oldMode)
                    mutableResults.update { list ->
                        list.map {
                            if (it.status == PilotStatus.WAITING || it.status == PilotStatus.TESTING) {
                                it.copy(status = PilotStatus.STOPPED)
                            } else it
                        }
                    }
                    mutableRunning.value = false
                    restoreConnectionMode(app)
                }
            }
        }
    }

    /** Selects the engine and connects; PoW and Direct then pick their fastest route themselves. */
    fun connectWith(context: Context, engine: EngineMode) {
        if (mutableRunning.value) return
        val app = context.applicationContext
        scope.launch {
            disconnect(app)
            select(app, engine)
            if (EngineModeStore.get(app).snapshot() == engine) runCatching { VpnController.start(app) }
        }
    }

    private fun select(context: Context, engine: EngineMode) {
        EngineModeStore.get(context).setMode(engine)
        if (engine == EngineMode.UAC_POW) {
            val store = PowEngineStore.get(context)
            store.save(
                store.snapshot().copy(
                    linkRecipe = PowCoreConfig.RECIPE_AUTO,
                    masqueIpVersion = PowEngineSettings.MASQUE_IP_AUTO,
                ),
            )
        }
    }

    private suspend fun disconnect(context: Context) {
        val state = ConnectionStateStore.state.value
        if (state == ConnectionState.DISCONNECTED) return
        runCatching { VpnController.stop(context) }
        withTimeoutOrNull(20_000) {
            while (ConnectionStateStore.state.value.let {
                    it != ConnectionState.DISCONNECTED && it != ConnectionState.ERROR
                }
            ) delay(250)
        }
        delay(1_500)
    }

    private suspend fun test(context: Context, engine: EngineMode) {
        if (!LicenseManager.isAllowed(context, engine)) {
            change(engine) { it.copy(status = PilotStatus.LOCKED) }
            return
        }
        change(engine) { it.copy(status = PilotStatus.TESTING) }
        try {
            disconnect(context)
            select(context, engine)
            if (EngineModeStore.get(context).snapshot() != engine) {
                change(engine) { it.copy(status = PilotStatus.FAILED) }
                return
            }
            val started = SystemClock.elapsedRealtime()
            VpnController.start(context)
            var began = false
            var connected = false
            val limit = if (engine == EngineMode.TOR_WEBTUNNEL) 150_000L else 90_000L
            while (SystemClock.elapsedRealtime() - started < limit) {
                delay(400)
                collect(engine)
                val state = ConnectionStateStore.state.value
                if (state == ConnectionState.CONNECTING) began = true
                if (state == ConnectionState.CONNECTED) {
                    connected = true
                    break
                }
                if (state == ConnectionState.ERROR) break
                if (state == ConnectionState.DISCONNECTED &&
                    (began || SystemClock.elapsedRealtime() - started > 10_000)
                ) break
            }
            val took = SystemClock.elapsedRealtime() - started
            if (connected) delay(1_000)
            collect(engine)
            change(engine) {
                it.copy(
                    status = if (connected) PilotStatus.OK else PilotStatus.FAILED,
                    connectMs = if (connected) took else 0,
                )
            }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            change(engine) { it.copy(status = PilotStatus.FAILED) }
        }
    }

    /** Copies what the core has reported so far; nothing is measured or guessed here. */
    private fun collect(engine: EngineMode) {
        val reported: List<PilotMethod> = when (engine) {
            EngineMode.UAC_POW -> PowAutoStore.lanes.value.map {
                PilotMethod(it.id, "", it.state, it.peer, it.checked, it.total, it.ms)
            }
            EngineMode.UAC_DIRECT -> DirectLaneStore.lanes.value.values.map {
                PilotMethod(it.id, "", it.state, it.route.ifBlank { it.current }, it.checked, it.total, it.latencyMs ?: 0)
            }
            else -> return
        }
        change(engine) { result ->
            result.copy(
                methods = result.methods.map { old ->
                    reported.firstOrNull { it.id == old.id }?.copy(name = old.name) ?: old
                },
            )
        }
    }

    private fun change(engine: EngineMode, transform: (PilotResult) -> PilotResult) {
        mutableResults.update { list -> list.map { if (it.engine == engine) transform(it) else it } }
    }
}
