// UAC Direct Core
// Copyright (c) 2026 Floxu1 (behroozuac) - UAC-authored contributions only.
// SPDX-License-Identifier: AGPL-3.0-only
// Additional terms: core/direct/NOTICE.md (repository root; AGPL-3.0 sections 7(b), 7(c)).
// Third-party rights and attributions are preserved.

package com.uacspoofer.mobile.engine.direct

import android.content.Context
import android.net.VpnService
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import com.uacspoofer.mobile.logging.AppLogRepository
import com.uacspoofer.mobile.logging.LogSource
import com.uacspoofer.mobile.mci.DomesticDirect
import com.uacspoofer.mobile.platform.LocalPorts
import com.uacspoofer.mobile.platform.NativePrograms
import com.uacspoofer.mobile.settings.NetworkGuardStore
import com.uacspoofer.mobile.settings.AdvancedSettingsData
import com.uacspoofer.mobile.vpn.ClockFault
import com.uacspoofer.mobile.vpn.DnsProbeResult
import com.uacspoofer.mobile.vpn.SocksDnsProbe
import com.uacspoofer.mobile.vpn.TunPacketFilter
import com.uacspoofer.mobile.vpn.TunStats
import com.uacspoofer.mobile.vpn.VpnPauseStore
import go.Seq
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import libv2ray.CoreCallbackHandler
import libv2ray.CoreController
import libv2ray.Libv2ray

class DirectConnectionCoordinator(private val context: VpnService) {
    private var controller: CoreController? = null
    private var descriptor: ParcelFileDescriptor? = null
    private var process: Process? = null
    private val maskProcesses = mutableListOf<Process>()
    private val dnsProbe = SocksDnsProbe()
    private val dnsSelector = DirectDnsSelector(dnsProbe)
    private var selectedDns: DirectDnsSelection? = null
    private val memory = DirectPathMemory(context)
    private var sessionSettings = DirectEngineSettings.DEFAULT
    private var sessionNetwork: String? = null
    private var broker: OpenRungBroker? = null
    private var relayLink: OpenRungNetwork? = null
    private var relay: OpenRungRelay? = null
    private var leasedRelay: OpenRungRelay? = null
    private var lease: OpenRungLease? = null
    private var nextRenewal = 0L
    internal val usingOpenRung get() = sessionSettings.openRung
    private var nativePort: Int? = null
    private var learnedRoute: String? = null
    private var rememberTraffic = false
    private var savedTag: String? = null
    private var statsReadAt = -1_000L
    private var foreignRx = 0L
    private var foreignTx = 0L
    private val routeBytes = mutableMapOf<String, Long>()
    private fun dnsKey(settings: DirectEngineSettings) =
        "dns/${settings.wireGuardOverDirect}/${settings.exitProvider.id}/${settings.requestedCountry}"
    private var up = 0L
    private var down = 0L
    @Volatile private var port = 0
    private val wireGuard = DirectWireGuard(context)
    private val countryExit = DirectCountryExit(context)
    @Volatile private var gate: GateExit? = null
    private val exitStart = DirectExitStart()
    private var exitWaitMs = EXIT_WAIT_MS
    private var lineMs = 0L
    private val limits = DirectCheckLimits()
    private val openRungLimits = DirectCheckLimits(OPENRUNG_COLD_TIMEOUT_MS, grows = false, dnsExtraMs = 1_000L)
    private var dnsOnlyRepairs = 0
    private val exitRelay = DirectExitRelay()
    private var relayGivenUp = false
    private var runningConfig: String? = null
    private fun exitRunning(provider: DirectExitProvider = sessionSettings.exitProvider) = when (provider) {
        DirectExitProvider.VPN_GATE, DirectExitProvider.RISEUP -> gate?.isRunning() == true
        DirectExitProvider.PSIPHON -> countryExit.isRunning()
        DirectExitProvider.AUTOMATIC -> true
    }

    private fun exitAlive() = when (sessionSettings.exitProvider) {
        DirectExitProvider.VPN_GATE, DirectExitProvider.RISEUP -> gate?.processAlive() == true
        DirectExitProvider.PSIPHON -> countryExit.isAlive()
        DirectExitProvider.AUTOMATIC -> false
    }

    private val missedRetry = MissedExitRetry()
    @Volatile internal var onMissedExitRetry: (() -> Unit)? = null
    @Volatile private var clockFault: String? = null

    private suspend fun startExit(settings: DirectEngineSettings, base: Int, port: Int, country: String = settings.requestedCountry, previous: String? = null): String = when (settings.exitProvider) {
        DirectExitProvider.VPN_GATE, DirectExitProvider.RISEUP -> GateExit(context, settings.exitProvider).also { gate = it }
            .let { exit ->
                val key = "relay/${settings.exitProvider.id}/$country"
                val preferred = if (settings.learnRoutes) memory.recall(sessionNetwork, key) else null
                val observed = exit.start(base, port, country, settings.gateCacheHours, previous, preferred)
                if (settings.learnRoutes && sessionNetwork == memory.network()) {
                    exit.activeRelay?.let { memory.remember(sessionNetwork, key, it) }
                }
                observed
            }
        DirectExitProvider.PSIPHON -> countryExit.start(base, settings.exitCountryCode.uppercase(java.util.Locale.US), port)
        DirectExitProvider.AUTOMATIC -> error("Automatic has no secondary exit")
    }

    private suspend fun stopExit() {
        exitStart.cancel()
        gate?.stop()
        gate = null
        countryExit.stop()
    }

    internal val exitOnTheWay: Boolean get() = exitStart.onTheWay

    internal suspend fun awaitExitStart() {
        val native = nativePort ?: return
        if (exitStart.isFor(DirectEngineStore.get(context).snapshot(), native)) exitStart.join()
    }
    private var exitSocksPort: Int? = null
    private var exitCountryCode = ""

    internal val changingExit: Boolean get() = exitChanging || carrierSwitching()
    @Volatile private var exitChanging = false
    private val carrierSwitch = DirectCarrierSwitchReader()

    private fun carrierSwitching(): Boolean = runCatching {
        if (nativePort == null || usingOpenRung || !wireGuard.isRunning()) return@runCatching false
        carrierSwitch.switching(
            SystemClock.elapsedRealtime(), DirectNative::lastLog,
            onSwap = { AppLogRepository.info(LogSource.XRAY, "UAC Direct: the route moved to the carrier $it; connections kept") },
            onKept = { AppLogRepository.info(LogSource.XRAY, "UAC Direct: ${it.removePrefix("Direct route switch: ")}") },
            onRoute = { route ->
                wireGuard.routeMoved(route)
                DirectStatusStore.routeMoved(route, connectedDetail())
                AppLogRepository.info(
                    LogSource.XRAY,
                    "UAC Direct: the route moved to ${route.transport.label} ${route.address}" +
                        if (route.plain) ", which is steadier than WireGuard C6" else " again",
                )
            },
        )
    }.getOrDefault(false)

    internal fun canChangeExit(): Boolean = nativePort != null && wireGuard.isRunning() &&
        sessionSettings.sharesRouteWith(DirectEngineStore.get(context).snapshot())

    internal suspend fun beginExitChange(advanced: AdvancedSettingsData, proxyMode: Boolean) {
        val native = nativePort ?: return
        val wanted = sessionSettings.withExitOf(DirectEngineStore.get(context).snapshot())
        val unchanged = wanted.exitProvider == sessionSettings.exitProvider && wanted.requestedCountry == sessionSettings.requestedCountry
        if (wanted.exitProvider == DirectExitProvider.AUTOMATIC || (unchanged && exitRunning()) || exitStart.isFor(wanted, native)) return
        exitChanging = true
        try {
            if (exitCountryCode.isNotEmpty()) leaveExit(native, advanced.validated(), proxyMode) else stopExit()
            beginExit(wanted, native)
        } finally {
            exitChanging = false
        }
    }

    internal suspend fun changeExit(advanced: AdvancedSettingsData, proxyMode: Boolean) {
        val native = checkNotNull(nativePort) { "Direct route is not running" }
        val s = advanced.validated()
        val wanted = sessionSettings.withExitOf(DirectEngineStore.get(context).snapshot())
        val provider = wanted.exitProvider
        if (exitCountryCode.isEmpty() && !exitStart.isFor(wanted, native)) stopExit()
        if (provider == sessionSettings.exitProvider && wanted.requestedCountry == sessionSettings.requestedCountry && exitRunning()) {
            DirectStatusStore.setExit()
            return
        }
        exitChanging = true
        try {
            DirectStatusStore.setExit(pending = provider)
            val began = SystemClock.elapsedRealtime()
            AppLogRepository.info(LogSource.XRAY, "UAC Direct: changing the exit to ${provider.id} on the connected route")
            val result = changeDirectExit(
                exitWanted = provider != DirectExitProvider.AUTOMATIC,
                exitInUse = exitCountryCode.isNotEmpty(),
                enterExit = { enterExit(wanted, native, s, proxyMode) },
                leaveExit = { leaveExit(native, s, proxyMode) },
                failed = { AppLogRepository.warning(LogSource.XRAY, "UAC Direct: ${provider.id} exit did not start", it) },
            )
            if (result == DirectExitChange.MISSED) missExit(provider) else {
                DirectStatusStore.setExit()
                missedRetry.reset()
            }
            AppLogRepository.info(
                LogSource.XRAY,
                "UAC Direct: exit change finished: $result exit=${exitCountryCode.ifEmpty { "cloudflare" }} " +
                    "after ${SystemClock.elapsedRealtime() - began} ms",
            )
        } finally {
            exitChanging = false
        }
    }

    private suspend fun enterExit(wanted: DirectEngineSettings, native: Int, s: AdvancedSettingsData, proxyMode: Boolean): Boolean {
        if (!exitStart.isFor(wanted, native)) beginExit(wanted, native)
        val exit = checkNotNull(exitStart.await())
        check(exitRunning(wanted.exitProvider)) { "The ${wanted.exitProvider.id} exit ended before it was used" }
        val dns = if (wanted.autoSelectDns) selectTunnelDns(wanted, exit.port, keptDns(wanted)) else null
        useRoute(wanted, exit.port, exit.country, dns, s, proxyMode)
        exitStart.taken()
        if (VpnPauseStore.isPaused()) return true
        repeat(EXIT_CHECK_ROUNDS) { round ->
            if (round > 0) delay(1_000)
            val check = verify(s)
            if (check.ok) {
                if (wanted.learnRoutes && dns != null && sessionNetwork == memory.network()) {
                    memory.remember(sessionNetwork, dnsKey(wanted), dns.resolver.id)
                }
                return true
            }
            AppLogRepository.debug(LogSource.XRAY, "Direct exit check ${round + 1}/$EXIT_CHECK_ROUNDS failed: ${check.detail}")
        }
        return false
    }

    private suspend fun leaveExit(native: Int, s: AdvancedSettingsData, proxyMode: Boolean) {
        returnToRoute(native, s, proxyMode)
        stopExit()
    }

    private suspend fun returnToRoute(native: Int, s: AdvancedSettingsData, proxyMode: Boolean) {
        if (exitSocksPort == native) return
        val plain = sessionSettings.withoutExit()
        val dns = if (plain.autoSelectDns) selectTunnelDns(plain, native, keptDns(plain)) else null
        useRoute(plain, native, "", dns, s, proxyMode)
    }

    private suspend fun beginExit(settings: DirectEngineSettings, native: Int, port: Int = countryExit.allocatePort(),
        country: String = settings.requestedCountry, previous: String? = null) =
        exitStart.begin(settings, native, port) { startExit(settings, native, port, country, previous) }

    private suspend fun selectTunnelDns(
        settings: DirectEngineSettings, port: Int, preferred: String? = recallDns(settings),
    ): DirectDnsSelection? {
        val proxy = loopbackSocks(port)
        val (selection, answerMs) = pickWhileTunnelAnswers(
            pick = { dnsSelector.select(proxy, preferred, timeoutMs = TUNNEL_DNS_TIMEOUT_MS) },
            tunnel = {
                firstVerified(TUNNEL_CHECK_URLS, 0, ProbeResult::ok) { url -> probe(url, proxy, TUNNEL_CHECK_TIMEOUT_MS) }.latencyMs
            },
        )
        lineMs = answerMs ?: selection?.latencyMs ?: 0L
        return selection
    }

    private fun useRoute(
        settings: DirectEngineSettings, socksPort: Int, country: String, dns: DirectDnsSelection?,
        s: AdvancedSettingsData, proxyMode: Boolean,
    ) = synchronized(this) {
        sessionSettings = settings
        exitSocksPort = socksPort
        exitCountryCode = country
        selectedDns = dns
        limits.restart()
        DirectStatusStore.setDnsSelection(dns)
        if (!moveRelay(settings, s, proxyMode)) reloadForPause(s, proxyMode)
        if (rememberTraffic) markConnected()
    }

    private fun keptDns(settings: DirectEngineSettings): String? =
        selectedDns?.resolver?.id?.takeIf { exitRelay.port != null } ?: recallDns(settings)

    private fun aimRelay(wanted: Boolean) {
        val target = exitSocksPort ?: return
        val refuseUdp = exitCountryCode.isNotEmpty()
        if (exitRelay.port != null) {
            exitRelay.setTarget(target, refuseUdp)
        } else if (wanted && !relayGivenUp && !usingOpenRung) {
            val listens = exitRelay.start(LocalPorts.of(DIRECT_RELAY_PORT), target, refuseUdp) ||
                exitRelay.start(0, target, refuseUdp)
            if (!listens) {
                AppLogRepository.warning(LogSource.XRAY, "UAC Direct: the exit relay cannot listen; Xray restarts when the exit changes")
            }
        }
    }

    private fun moveRelay(settings: DirectEngineSettings, s: AdvancedSettingsData, proxyMode: Boolean): Boolean {
        aimRelay(wanted = settings.exitProvider != DirectExitProvider.AUTOMATIC)
        if (exitRelay.port == null || usingOpenRung) return false
        val wanted = writeConfig(settings, s.validated(), proxyMode, noise = settings.udpNoise)
        val coreRuns = if (proxyMode) process?.let { isAliveCompat(it) } == true else controller?.isRunning == true
        if (directRestartNeeded(runningConfig, wanted, coreRuns)) return false
        AppLogRepository.info(LogSource.XRAY, "UAC Direct: the exit changed without a restart of Xray")
        return true
    }

    private fun missExit(provider: DirectExitProvider) {
        AppLogRepository.warning(LogSource.XRAY, "UAC Direct: ${provider.id} exit is not available; staying on the Direct route")
        DirectStatusStore.setExit(missed = provider)
        missedRetry.missed(
            stillMissed = { DirectStatusStore.status.value.missedExit == provider && !exitChanging && !VpnPauseStore.isPaused() && canChangeExit() },
            retry = {
                AppLogRepository.info(LogSource.XRAY, "UAC Direct: trying the ${provider.id} exit once more")
                onMissedExitRetry?.invoke()
            },
        )
    }

    private fun loopbackSocks(port: Int) = Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", port))

    private fun recallDns(settings: DirectEngineSettings) =
        if (settings.learnRoutes) memory.recall(sessionNetwork, dnsKey(settings)) else null

    suspend fun connect(
        advanced: AdvancedSettingsData,
        proxyMode: Boolean,
        establishTun: () -> ParcelFileDescriptor?,
    ) {
        val settings = DirectEngineStore.get(context).snapshot()
        val s = advanced.validated()
        stop()
        sessionSettings = settings
        if (settings.openRung) {
            check((com.uacspoofer.mobile.BuildConfig.OPENRUNG_TEST || com.uacspoofer.mobile.BuildConfig.DEBUG))
            connectOpenRung(s, proxyMode, establishTun)
            return
        }
        AppLogRepository.info(
            LogSource.XRAY,
            "Direct session: scan=${settings.scanMode.id} auto_dns=${settings.autoSelectDns} " +
                "mode=${if (proxyMode) "proxy" else "vpn"} mtu=${s.tunMtu} cloud_transport=${settings.wireGuardOverDirect}",
        )
        exitWaitMs = EXIT_WAIT_MS
        sessionNetwork = memory.network()
        learnedRoute = if (!settings.wireGuardOverDirect && settings.learnRoutes)
            memory.recall(sessionNetwork, "route") else null
        verifyDirectStartup(
            start = { skipIp ->
                clockFault = null
                startAndVerify(settings, s, proxyMode, establishTun, skipIp).let { it.orClockFault(clockFault) }
            },
            selectedCarrier = { if (settings.wireGuardOverDirect) wireGuard.selectedCarrierIp() else null },
            hasBackup = wireGuard::hasBackup,
            prepareRetry = { failedCarrier, detail ->
                AppLogRepository.warning(
                    LogSource.XRAY,
                    "UAC Direct startup verification failed via $failedCarrier; trying another route: $detail",
                )
                stopConnection(keepTun = true)
            },
        )
    }

    private suspend fun connectOpenRung(s: AdvancedSettingsData, proxyMode: Boolean, establishTun: () -> ParcelFileDescriptor?) {
        val deadline = SystemClock.elapsedRealtime() + 90_000L
        DirectStatusStore.setOpenDirectStep(OpenDirectStep.NETWORK)
        port = s.socksPort
        sessionNetwork = if (sessionSettings.learnRoutes) memory.network() else null
        val country = sessionSettings.openRungCountry
        val memoryKey = "openrung-relay/$country"
        val preferred = memory.recall(sessionNetwork, memoryKey)
        val preferredId = preferred?.substringBefore('|')
        val link = OpenRungNetwork.select(context)
        if (!proxyMode) descriptor = checkNotNull(establishTun()) { "OpenDirect TUN unavailable" }
        relayLink = link
        val client = OpenRungBroker(link.network, context)
        broker = client
        val grant = withContext(Dispatchers.IO) {
            client.access(country = country, progress = { DirectStatusStore.setOpenDirectStep(it) })
        }
        lease = grant
        nextRenewal = grant.renewAt
        AppLogRepository.info(LogSource.XRAY, "OpenDirect: verified Azure broker signature, candidates=${grant.relays.size}")
        var failure = "OpenDirect relay unavailable"
        for ((index, issued) in grant.relays.sortedBy { it.id != preferredId }.withIndex()) {
            leasedRelay = issued
            val publicFirst = preferred == "${issued.id}|public"
            for (viaPublic in listOf(publicFirst, !publicFirst)) {
                currentCoroutineContext().ensureActive()
                check(SystemClock.elapsedRealtime() < deadline) { "OpenDirect connection time budget exhausted" }
                check(SystemClock.elapsedRealtime() < grant.expiresAt) { "OpenDirect relay credential expired" }
                val candidate = if (viaPublic) {
                    try {
                        withContext(Dispatchers.IO) { client.publicAddress(issued) } ?: continue
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        AppLogRepository.warning(LogSource.XRAY, "OpenDirect alternate address unavailable: ${e.javaClass.simpleName}")
                        continue
                    }
                } else issued
                if (viaPublic && !publicFirst && openDirectTcpState(link, candidate) != "reachable") {
                    AppLogRepository.warning(LogSource.XRAY, "OpenDirect alternate address TCP unavailable country=${candidate.country}")
                    continue
                }
                relay = candidate
                val endpoint = if (viaPublic) "public" else "access"
                AppLogRepository.info(LogSource.XRAY,
                    "OpenDirect relay attempt country=${candidate.country} server=${index + 1}/${grant.relays.size} endpoint=$endpoint")
                DirectStatusStore.setOpenDirectStep(OpenDirectStep.CONNECTING, index + 1, grant.relays.size)
                try {
                    synchronized(this) { start(sessionSettings, s, proxyMode, false, establishTun) }
                    DirectStatusStore.setOpenDirectStep(OpenDirectStep.VERIFYING)
                    val probe = kotlinx.coroutines.withTimeoutOrNull((deadline - SystemClock.elapsedRealtime()).coerceAtLeast(1L)) {
                        verify(s)
                    } ?: throw java.io.IOException("OpenDirect connection time budget exhausted")
                    if (probe.ok) {
                        memory.remember(sessionNetwork, memoryKey, if (viaPublic) "${candidate.id}|public" else candidate.id)
                        OpenRungIdentity.selected(context, client.identityGeneration, candidate)
                        AppLogRepository.success(LogSource.XRAY, "OpenDirect payload verified endpoint=$endpoint: ${probe.detail}")
                        return
                    }
                    val tcp = openDirectTcpState(link, candidate)
                    failure = "country=${candidate.country} endpoint=$endpoint relay_tcp=$tcp; ${probe.detail}"
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    failure = "Xray startup failed: ${e.javaClass.simpleName}"
                }
                AppLogRepository.warning(LogSource.XRAY, "OpenDirect relay failed: $failure")
                synchronized(this) { stopLocked(keepTun = true) }
            }
        }
        throw java.io.IOException("OpenDirect: $failure")
    }

    private suspend fun openDirectTcpState(link: OpenRungNetwork, candidate: OpenRungRelay): String = withContext(Dispatchers.IO) {
        try {
            link.network.socketFactory.createSocket().use {
                it.connect(InetSocketAddress(candidate.address, candidate.port), 2_000)
            }
            "reachable"
        } catch (e: java.io.IOException) { e.javaClass.simpleName }
    }

    internal suspend fun maintainOpenRungLease(): Boolean {
        val grant = lease ?: return true
        val now = SystemClock.elapsedRealtime()
        if (now < nextRenewal) return now < grant.expiresAt
        val client = broker ?: return false
        val active = relay ?: return false
        val issued = leasedRelay ?: return false
        return try {
            val renewed = withContext(Dispatchers.IO) { client.access(active.id) }
            if (broker !== client || relay !== active) return true
            val peer = renewed.relays.single()
            if (peer.credential != issued.credential || peer.address != issued.address || peer.publicKey != issued.publicKey ||
                peer.shortId != issued.shortId || peer.serverName != issued.serverName || peer.port != issued.port) return false
            leasedRelay = peer
            lease = renewed
            nextRenewal = renewed.renewAt
            true
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: java.io.IOException) {
            if (e is OpenRungBroker.Status && e.code in 400..499 && e.code != 429) return false
            nextRenewal = minOf(now + 60_000, grant.expiresAt)
            SystemClock.elapsedRealtime() < grant.expiresAt
        } catch (e: Exception) {
            false
        }
    }

    private suspend fun startAndVerify(
        settings: DirectEngineSettings,
        s: AdvancedSettingsData,
        proxyMode: Boolean,
        establishTun: () -> ParcelFileDescriptor?,
        excludedCarrierIp: String?,
    ): ProbeResult = coroutineScope {
        DirectStatusStore.setDnsSelection(null)
        DirectStatusStore.setExit()
        sessionSettings = settings
        limits.restart()
        dnsOnlyRepairs = 0
        lineMs = 0L
        val chainedPort = if (settings.wireGuardOverDirect) {
            val detail = if (excludedCarrierIp == null) "Preparing WireGuard over Direct" else "Trying another route"
            DirectStatusStore.update(DirectPhase.BUILDING, 10, detail)
            wireGuard.start(settings, excludedCarrierIp)
        } else null
        nativePort = chainedPort
        var extraExit = chainedPort != null && settings.exitProvider != DirectExitProvider.AUTOMATIC
        var selectedExitPort = chainedPort
        val region = if (extraExit) {
            DirectStatusStore.update(DirectPhase.STARTING, 35, "Connecting " + settings.exitProvider.id)
            val began = SystemClock.elapsedRealtime()
            beginExit(settings, checkNotNull(chainedPort))
            val ready = try {
                exitStart.await(exitWaitMs).also { ready ->
                    if (ready == null) {
                        AppLogRepository.info(LogSource.XRAY, "UAC Direct: ${settings.exitProvider.id} exit is still starting; connecting without it")
                        DirectStatusStore.setExit(pending = settings.exitProvider)
                    }
                }
            } catch (error: kotlinx.coroutines.CancellationException) {
                throw error
            } catch (error: Exception) {
                thrownClockFault(error)?.let { throw it }
                AppLogRepository.warning(LogSource.XRAY, "UAC Direct: ${settings.exitProvider.id} exit did not start", error)
                missExit(settings.exitProvider)
                stopExit()
                null
            }
            exitWaitMs = (exitWaitMs - (SystemClock.elapsedRealtime() - began)).coerceAtLeast(0L)
            if (ready != null) {
                exitStart.taken()
                selectedExitPort = ready.port
            } else {
                sessionSettings = settings.withoutExit()
                extraExit = false
            }
            ready?.country
        } else null
        val dns = if (settings.autoSelectDns) {
            DirectStatusStore.update(DirectPhase.STARTING, 45, "Testing secure DNS")
            val selection = selectedExitPort?.let { selectTunnelDns(sessionSettings, it) }
                ?: if (chainedPort == null) dnsSelector.select(Proxy.NO_PROXY, recallDns(sessionSettings)).also { lineMs = directLineMs(it?.latencyMs, lineMs) } else null
            selection.also {
                DirectStatusStore.setDnsSelection(it)
                AppLogRepository.info(
                    LogSource.XRAY,
                    it?.let { "UAC Direct DNS selected: ${it.resolver.id} ${it.latencyMs}ms" }
                        ?: "UAC Direct DNS selection: no resolver passed, using configured DNS",
                )
            }
        } else null
        if (settings.autoSelectDns && dns == null && chainedPort != null && !extraExit) {
            AppLogRepository.debug(LogSource.XRAY, "Direct tunnel check beside DNS selection: answer_ms=$lineMs")
            if (lineMs == 0L) return@coroutineScope ProbeResult(false, "the tunnel stopped carrying data")
        }
        runInterruptible { synchronized(this@DirectConnectionCoordinator) {
            selectedDns = dns
            exitSocksPort = selectedExitPort
            exitCountryCode = region.orEmpty()
            aimRelay(wanted = chainedPort != null && settings.exitProvider != DirectExitProvider.AUTOMATIC)
            port = s.socksPort
            if (chainedPort == null) DirectStatusStore.update(DirectPhase.BUILDING, 20, "Building direct TLS routes")
            AppLogRepository.info(
                LogSource.XRAY,
                "UAC Direct: adaptive=${settings.adaptiveClientHello} manual=${settings.fragmentEnabled}",
            )
            val detail = when {
                chainedPort != null -> "WireGuard handshake and data verified via Direct"
                else -> "Starting Xray with direct outbounds"
            }
            DirectStatusStore.update(DirectPhase.STARTING, 50, detail)
            val attempt = runCatching { start(sessionSettings, s, proxyMode, noise = true, establishTun) }
            attempt.exceptionOrNull()?.let { if (it is InterruptedException) throw it }
            if (attempt.isFailure && settings.udpNoise) {
                AppLogRepository.warning(LogSource.XRAY, "UAC Direct: retrying startup without UDP noise", attempt.exceptionOrNull())
                stopLocked(keepTun = true)
                start(sessionSettings, s, proxyMode, noise = false, establishTun)
            } else {
                attempt.getOrThrow()
            }
        } }

        DirectStatusStore.update(DirectPhase.CHECKING, 75, "Checking DNS and HTTPS payload")
        val backupAvailable = chainedPort != null && wireGuard.hasBackup()
        val rounds = if (region != null) 8 else 3
        val checksBegan = SystemClock.elapsedRealtime()
        suspend fun verifyRound(round: Int): ProbeResult {
            val started = SystemClock.elapsedRealtime()
            val result = verify(s)
            if (!result.ok) {
                AppLogRepository.debug(
                    LogSource.XRAY,
                    "Direct DNS/HTTPS startup check $round/$rounds failed after " +
                        "${SystemClock.elapsedRealtime() - started} ms: ${result.detail}",
                )
            }
            return result
        }
        var result = verifyRound(1)
        var sawResponse = result.dnsOk == true || result.httpsOk == true
        var completedRounds = 1
        while (!result.ok && completedRounds < rounds &&
            (region == null || SystemClock.elapsedRealtime() - checksBegan < EXIT_CHECK_LIMIT_MS) &&
            !shouldAdvanceDirectCarrier(backupAvailable, completedRounds, sawResponse)
        ) {
            delay(if (region != null) 1_000 else 300)
            result = verifyRound(++completedRounds)
            sawResponse = sawResponse || result.dnsOk == true || result.httpsOk == true
        }
        if (!result.ok && !shouldAdvanceDirectCarrier(backupAvailable, completedRounds, sawResponse)) {
            val repaired = try {
                repair(s, proxyMode, result)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLogRepository.warning(LogSource.XRAY, "Direct startup layer repair failed", e)
                null
            }
            if (repaired != null) result = repaired
        }
        if (!result.ok && chainedPort != null && exitCountryCode.isNotEmpty() && wireGuard.isRunning()) {
            missExit(settings.exitProvider)
            leaveExit(chainedPort, s, proxyMode)
            result = verifyRound(++completedRounds)
            if (!result.ok) {
                delay(300)
                result = verifyRound(++completedRounds)
            }
            sawResponse = sawResponse || result.dnsOk == true || result.httpsOk == true
        }
        val fullyVerified = result.ok && result.dnsOk != false && result.httpsOk != false
        if (keepsDirectRoute(result.ok, sawResponse, chainedPort != null && exitCountryCode.isEmpty() && wireGuard.isRunning())) {
            AppLogRepository.warning(LogSource.XRAY, "UAC Direct: the route carries data but not every check passed; keeping it: ${result.detail}")
            result = result.copy(ok = true)
        }
        DirectVerifyStore.record(fullyVerified, result.detail)
        if (result.ok) {
            DirectStatusStore.confirmSelectedRoute()
            if (fullyVerified && settings.learnRoutes && sessionNetwork != null && sessionNetwork == memory.network()) {
                selectedDns?.let { memory.remember(sessionNetwork, dnsKey(sessionSettings), it.resolver.id) }
            }
            if (fullyVerified && chainedPort != null && settings.learnRoutes) wireGuard.rememberVerifiedCompatibilityRoute()
            if (fullyVerified) AppLogRepository.success(LogSource.XRAY, "UAC Direct DNS and HTTPS verified: ${result.detail}")
        }
        result
    }

    data class ProbeResult(
        val ok: Boolean,
        val detail: String,
        val dnsOk: Boolean? = null,
        val latencyMs: Long? = null,
        val httpsOk: Boolean? = null,
    )

    private suspend fun probeLayer(label: String, port: Int, host: String = "127.0.0.1"): ProbeResult {
        val proxy = Proxy(Proxy.Type.SOCKS, InetSocketAddress(host, port))
        val quick = probe(PAYLOAD_DIAGNOSTIC_URL, proxy, timeoutMs = DIAGNOSTIC_TIMEOUT_MS)
        val result = if (quick.ok) quick else probe(PROBE_URLS.first(), proxy, timeoutMs = limits.next().httpsMs)
        AppLogRepository.debug(LogSource.XRAY, "Direct payload layer=$label ok=${result.ok} ${result.detail}")
        return result
    }

    private suspend fun diagnosePayloadFailure(
        nativePort: Int,
        exitPort: Int?,
        settings: AdvancedSettingsData,
        dnsOk: Boolean?,
    ) = coroutineScope {
        val native = async(Dispatchers.IO) { probeLayer("native_after_xray", nativePort) }
        val xray = async(Dispatchers.IO) { probeLayer("xray", settings.socksPort, settings.socksAddress) }
        val exit = exitPort?.takeIf { it != nativePort }?.let {
            async(Dispatchers.IO) { probeLayer("country_exit", it) }
        }
        val nativeOk = native.await().ok
        val xrayOk = xray.await().ok
        val exitOk = exit?.await()?.ok
        val stage = failedDirectLayer(nativeOk, exitOk, xrayOk, dnsOk)
        AppLogRepository.warning(LogSource.XRAY, "Direct payload check: layer=$stage native=$nativeOk xray=$xrayOk exit=$exitOk")
        stage
    }

    suspend fun repair(settings: AdvancedSettingsData, proxyMode: Boolean, failure: ProbeResult): ProbeResult? {
        if (VpnPauseStore.isPaused() || usingOpenRung) return null
        val native = nativePort
        val exit = exitSocksPort
        val stage = when {
            native != null && !wireGuard.isRunning() -> return null
            native != null && exitCountryCode.isNotEmpty() && !exitRunning() -> FailedLayer.EXIT
            native != null -> diagnosePayloadFailure(native, exit, settings, failure.dnsOk)
            failure.dnsOk == false -> FailedLayer.DNS
            else -> FailedLayer.XRAY
        }
        when (stage) {
            FailedLayer.HEALTHY -> return ProbeResult(true, "Direct HTTPS payload recovered; DNS verified", true)
            FailedLayer.CARRIER -> return failure.takeIf { native != null && it.httpsOk == true }?.copy(ok = true)
            FailedLayer.EXIT -> {
                if (native == null || exit == null || exitCountryCode.isEmpty()) return null
                val provider = sessionSettings.exitProvider
                val cameBack = !exitRunning() && exitAlive() && awaitOwnReconnect({ exitRunning() }, { exitAlive() })
                if (cameBack) {
                    AppLogRepository.info(LogSource.XRAY, "UAC Direct: the ${provider.id} exit reconnected by itself")
                } else {
                    val previous = gate?.activeRelay
                    val country = if (gate != null) exitCountryCode else sessionSettings.requestedCountry
                    stopExit()
                    beginExit(sessionSettings, native, exit, country, previous)
                    val restarted = try {
                        exitStart.await(EXIT_WAIT_MS)?.let { ready ->
                            exitStart.taken()
                            exitCountryCode = ready.country
                            verify(settings)
                        }
                    } catch (error: Exception) {
                        currentCoroutineContext().ensureActive()
                        AppLogRepository.warning(LogSource.XRAY, "UAC Direct: ${provider.id} exit did not restart", error)
                        null
                    }
                    if (restarted?.ok == true) return restarted
                    if (exitStart.onTheWay) {
                        returnToRoute(native, settings, proxyMode)
                        DirectStatusStore.setExit(pending = provider)
                    } else {
                        missExit(provider)
                        leaveExit(native, settings, proxyMode)
                    }
                }
            }
            FailedLayer.DNS, FailedLayer.XRAY -> {
                if (stage == FailedLayer.DNS && sessionSettings.autoSelectDns) {
                    val proxy = exit?.let { Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", it)) }
                        ?: Proxy(Proxy.Type.SOCKS, InetSocketAddress(settings.socksAddress, settings.socksPort))
                    val alternate = kotlinx.coroutines.withTimeoutOrNull(DNS_REPAIR_LIMIT_MS) {
                        dnsSelector.select(proxy, excluded = selectedDns?.resolver?.id, timeoutMs = if (native != null) TUNNEL_DNS_TIMEOUT_MS else 2_500)
                    }
                    if (alternate == null && (native == null || exitCountryCode.isEmpty())) {
                        return failure.takeIf { native != null && it.httpsOk == true }?.copy(ok = true)
                    }
                    if (alternate != null) {
                        selectedDns = alternate
                        DirectStatusStore.setDnsSelection(selectedDns)
                    }
                }
                if (stage == FailedLayer.XRAY) synchronized(this) {
                    if (exitRelay.port != null) {
                        relayGivenUp = true
                        exitRelay.stop()
                    }
                    if (learnedRoute != null) {
                        memory.forget(sessionNetwork, "route")
                        learnedRoute = null
                        routeBytes.clear()
                        savedTag = null
                    }
                }
                lineMs = maxOf(lineMs, REPAIRED_LINE_MS)
                if (proxyMode) reloadForPause(settings, proxyMode = true)
                else runInterruptible { reloadForPause(settings, proxyMode = false) }
            }
        }
        currentCoroutineContext().ensureActive()
        var result = verify(settings)
        if (!result.ok && native != null && exitCountryCode.isNotEmpty()) {
            missExit(sessionSettings.exitProvider)
            leaveExit(native, settings, proxyMode)
            result = verify(settings)
        }
        dnsOnlyRepairs = if (!result.ok && result.httpsOk != true && result.dnsOk == true) dnsOnlyRepairs + 1 else 0
        val carriesData = result.httpsOk == true || (result.dnsOk == true && dnsOnlyRepairs <= DNS_ONLY_REPAIRS)
        return if (keepsDirectRoute(result.ok, carriesData, native != null)) result.copy(ok = true) else result
    }

    suspend fun verify(settings: AdvancedSettingsData, tryLightCheck: Boolean = false): ProbeResult = coroutineScope {
        val proxy = Proxy(Proxy.Type.SOCKS, InetSocketAddress(settings.socksAddress, settings.socksPort))
        val targets = if (usingOpenRung) OPENRUNG_PROBE_URLS else PROBE_URLS
        if (tryLightCheck) {
            val light = withContext(Dispatchers.IO) { probe(targets.last(), proxy, timeoutMs = 2_000) }
            if (light.ok) return@coroutineScope light
        }
        val checks = if (usingOpenRung) openRungLimits else limits
        val limit = checks.next()
        val dns = async {
            kotlinx.coroutines.withTimeoutOrNull(limit.dnsTotalMs + 500L) {
                detached { dnsProbe.verify(settings, totalTimeoutMs = limit.dnsTotalMs, socketTimeoutMs = limit.dnsMs) }
            } ?: DnsProbeResult(false, settings.nativeDns, detail = "DNS probe timed out after ${limit.dnsTotalMs} ms")
        }
        val https = firstVerified(targets, if (usingOpenRung) 1_200 else 200, ProbeResult::ok) { url -> probe(url, proxy, timeoutMs = limit.httpsMs) }
        val dnsResult = dns.await()
        checks.finished(dnsResult.success && https.ok, https.latencyMs)
        if (dnsResult.success && https.ok) dnsOnlyRepairs = 0
        ProbeResult(
            dnsResult.success && https.ok,
            "DNS=${if (dnsResult.success) "OK" else dnsResult.detail} " +
                "dns_elapsed_ms=${dnsResult.latencyMs ?: "unknown"} dns_rcode=${dnsResult.rcode} " +
                "dns_answers=${dnsResult.answerCount}; ${https.detail}",
            dnsOk = dnsResult.success,
            httpsOk = https.ok,
        )
    }

    private suspend fun probe(url: String, proxy: Proxy, timeoutMs: Int): ProbeResult {
        val target = URL(url)
        val started = android.os.SystemClock.elapsedRealtime()
        var stage = "connect_or_response"
        return runCatching {
            withDirectHttps(target, proxy) { conn ->
                conn.connectTimeout = timeoutMs
                conn.readTimeout = timeoutMs
                conn.instanceFollowRedirects = false
                conn.useCaches = false
                conn.setRequestProperty("Connection", "close")
                val status = conn.responseCode
                stage = "payload_read"
                val payload = if (status in 200..299) conn.inputStream.use { it.read(ByteArray(256)) } else 0
                val ms = android.os.SystemClock.elapsedRealtime() - started
                ProbeResult(payload > 0, "${target.host}=$status/${payload.coerceAtLeast(0)}B/${ms}ms", latencyMs = ms.takeIf { payload > 0 })
            }
        }.getOrElse {
            if (it is kotlinx.coroutines.CancellationException) throw it
            clockFaultOf(it)?.let { fault -> clockFault = fault }
            val failure = it.cause?.message ?: it.message
            val elapsed = SystemClock.elapsedRealtime() - started
            ProbeResult(
                false,
                "${target.host}=${it.javaClass.simpleName} stage=$stage elapsed_ms=$elapsed " +
                    failure.orEmpty().lineSequence().firstOrNull().orEmpty().take(120),
            )
        }
    }

    private fun start(
        settings: DirectEngineSettings,
        s: AdvancedSettingsData,
        proxyMode: Boolean,
        noise: Boolean,
        establishTun: () -> ParcelFileDescriptor?,
    ) {
        val config = writeConfig(settings, s, proxyMode, noise)
        if (proxyMode) {
            startProcess(config.takeIf { usingOpenRung })
            runningConfig = config
            return
        }
        val tun = descriptor ?: checkNotNull(establishTun()) { "VpnService.Builder.establish returned null" }
        descriptor = tun
        startController(config, tun)
        runningConfig = config
        AppLogRepository.info(LogSource.TUN, "UAC Direct TUN started (MTU ${s.tunMtu}, noise=$noise)")
    }

    private fun writeConfig(
        settings: DirectEngineSettings,
        s: AdvancedSettingsData,
        proxyMode: Boolean,
        noise: Boolean,
    ): String {
        if (usingOpenRung) {
            return DirectXrayConfig.openRung(checkNotNull(relay), checkNotNull(relayLink), s.socksAddress, s.socksPort,
                s.tunMtu, nativeTun = !proxyMode, paused = VpnPauseStore.isPaused())
        }
        DomesticDirect.ensure(context)
        DomesticDirect.applyEnabled(NetworkGuardStore.get(context).snapshot().iranDirect)
        stopMasks()
        val masks = if (exitSocksPort == null && settings.adaptiveClientHello && !VpnPauseStore.isPaused()) {
            startMasks(settings.ipv6)
        } else emptyMap()
        val way = directExitWay(exitRelay.port, exitSocksPort, exitCountryCode.isNotEmpty())
        return DirectXrayConfig.build(
            settings, s.socksAddress, s.socksPort, s.tunMtu,
            nativeTun = !proxyMode, noiseAllowed = noise, maskPorts = masks,
            wireGuardSocksPort = way.socksPort,
            countryExit = way.blockUdpInXray,
            sessionDns = selectedDns?.resolver,
            learnedRoute = learnedRoute,
            lineMs = lineMs,
        ).also { File(context.filesDir, "xray-direct.json").writeText(it) }
    }

    private fun startMasks(ipv6: Boolean): Map<String, Int> {
        val binary = NativePrograms.file(context, "libbyedpi.so")
        if (!binary.isFile) return emptyMap()
        val loopback = InetAddress.getByName("127.0.0.1")
        val ports = mutableMapOf<String, Int>()
        for ((name, options) in DirectXrayConfig.localMasks) {
            runCatching {
                val port = ServerSocket(0, 1, loopback).use { it.localPort }
                val command = listOf(
                    binary.absolutePath, "--ip", loopback.hostAddress, "--port", port.toString(),
                    "--no-udp", "--no-domain",
                ) + (if (ipv6) emptyList() else listOf("--no-ipv6")) + options
                val child = ProcessBuilder(command).redirectErrorStream(true).start()
                maskProcesses += child
                Thread {
                    runCatching { child.inputStream.bufferedReader().useLines { lines ->
                        lines.forEach { AppLogRepository.debug(LogSource.XRAY, "Direct $name: $it") }
                    } }
                }.apply { isDaemon = true }.start()
                if (awaitMaskReady(child, loopback, port)) {
                    ports[name] = port
                } else {
                    maskProcesses -= child
                    stopProcess(child)
                    AppLogRepository.warning(LogSource.XRAY, "Direct $name skipped: helper did not answer SOCKS5")
                }
            }.onFailure {
                if (it is InterruptedException) throw it
                AppLogRepository.warning(LogSource.XRAY, "Direct could not start $name", it)
            }
        }
        return ports
    }

    private fun awaitMaskReady(child: Process, address: InetAddress, port: Int): Boolean {
        val deadline = SystemClock.elapsedRealtime() + 400L
        while (isAliveCompat(child) && SystemClock.elapsedRealtime() < deadline) {
            val ready = runCatching {
                Socket().use { socket ->
                    socket.soTimeout = 80
                    socket.connect(InetSocketAddress(address, port), 80)
                    socket.getOutputStream().write(byteArrayOf(5, 1, 0))
                    val input = socket.getInputStream()
                    input.read() == 5 && input.read() == 0
                }
            }.getOrDefault(false)
            if (ready) return true
            Thread.sleep(20)
        }
        return false
    }

    private fun stopMasks() {
        for (child in maskProcesses) stopProcess(child)
        maskProcesses.clear()
    }

    private fun startController(config: String, tun: ParcelFileDescriptor) {
        initRuntime(context)
        val core = Libv2ray.newCoreController(object : CoreCallbackHandler {
            override fun startup(): Long = 0L
            override fun shutdown(): Long = 0L
            override fun onEmitStatus(code: Long, message: String?): Long {
                if (!message.isNullOrBlank()) AppLogRepository.debug(LogSource.XRAY, "Direct status=$code: $message")
                return 0L
            }
        })
        controller = core
        core.startLoop(config, tun.fd)
        check(core.isRunning) { "Native Xray core did not enter running state" }
    }

    private fun startProcess(inMemory: String? = null) {
        val binary = NativePrograms.file(context, "libxray.so")
        check(binary.isFile) { "Xray binary missing" }
        val config = File(context.filesDir, "xray-direct.json")
        val p = ProcessBuilder(binary.absolutePath, "run", "-config", if (inMemory == null) config.absolutePath else "stdin:")
            .directory(context.filesDir).redirectErrorStream(true).start()
        process = p
        if (inMemory != null) p.outputStream.bufferedWriter().use { it.write(inMemory) }
        Thread {
            runCatching { p.inputStream.bufferedReader().useLines { it.forEach { line -> AppLogRepository.info(LogSource.XRAY, line) } } }
        }.apply { isDaemon = true }.start()
        Thread.sleep(350)
        check(isAliveCompat(p)) { "Xray exited during startup" }
    }

    @Synchronized
    fun reloadKeepingTun(advanced: AdvancedSettingsData) {
        val tun = checkNotNull(descriptor) { "Direct TUN is not established" }
        val settings = sessionSettings
        val s = advanced.validated()
        val config = writeConfig(settings, s, proxyMode = false, noise = settings.udpNoise)
        val paused = VpnPauseStore.isPaused()
        val pauseOk = !paused || usingOpenRung || config.contains(DirectXrayConfig.PAUSE_RULE)
        AppLogRepository.info(
            LogSource.TUN,
            "Direct reloadKeepingTun pause=$paused pauseRulePresent=$pauseOk",
        )
        val old = controller
        controller = null
        runningConfig = null
        runCatching { old?.stopLoop() }
            .onFailure { AppLogRepository.warning(LogSource.XRAY, "Direct stop before reload failed", it) }
        startController(config, tun)
        runningConfig = config
        TunPacketFilter.setEngineQuicRejection(!usingOpenRung && settings.blockQuic && !paused)
    }

    @Synchronized
    fun reloadForPause(advanced: AdvancedSettingsData, proxyMode: Boolean) {
        if (!proxyMode) {
            reloadKeepingTun(advanced)
            return
        }
        val settings = sessionSettings
        val s = advanced.validated()
        val config = writeConfig(settings, s, proxyMode = true, noise = settings.udpNoise)
        runningConfig = null
        stopProcess()
        startProcess(config.takeIf { usingOpenRung })
        runningConfig = config
        AppLogRepository.info(
            LogSource.XRAY,
            "Direct proxy reloaded pause=${VpnPauseStore.isPaused()}",
        )
    }

    private fun connectedDetail(): String = when {
        usingOpenRung -> "OpenDirect · DNS / HTTPS verified"
        exitCountryCode.isNotEmpty() -> "WireGuard over Direct · verified exit $exitCountryCode"
        exitSocksPort != null && wireGuard.plainRoute -> "Direct plain route · data verified"
        exitSocksPort != null -> "WireGuard over Direct · data verified"
        else -> "Direct · HTTPS reachability verified"
    }

    @Synchronized
    fun markConnected() {
        tunStats()
        rememberTraffic = true
        DirectStatusStore.update(
            DirectPhase.CONNECTED, 100,
            connectedDetail(),
            openRung = usingOpenRung,
            usingWireGuard = exitSocksPort != null,
            plainRoute = exitSocksPort != null && wireGuard.plainRoute,
            exitCountryCode = if (usingOpenRung) relay?.country.orEmpty() else exitCountryCode,
        )
    }

    suspend fun stop() = stopConnection(keepTun = false)

    private suspend fun stopConnection(keepTun: Boolean) {
        synchronized(this) {
            stopLocked(keepTun)
            relay = null
            leasedRelay = null
            relayLink = null
            broker = null
            lease = null
            nativePort = null
            exitSocksPort = null
            exitCountryCode = ""
            exitRelay.stop()
            relayGivenUp = false
            carrierSwitch.reset()
            selectedDns = null
        }
        missedRetry.reset()
        try {
            stopExit()
        } finally {
            wireGuard.stop()
        }
    }

    private fun stopLocked(keepTun: Boolean) {
        runCatching { controller?.stopLoop() }
        controller = null
        if (!keepTun) {
            runCatching { descriptor?.close() }
            descriptor = null
        }
        stopProcess()
        stopMasks()
        runningConfig = null
        statsReadAt = -1_000L
        foreignTx = 0L
        foreignRx = 0L
        savedTag = null
        routeBytes.clear()
        rememberTraffic = false
        up = 0L
        down = 0L
    }

    private fun stopProcess() {
        val proc = process ?: return
        process = null
        stopProcess(proc)
    }

    private fun stopProcess(proc: Process) {
        runCatching { proc.destroy() }
        runCatching { waitForProcess(proc, 1_500L) }
        if (isAliveCompat(proc)) {
            if (android.os.Build.VERSION.SDK_INT >= 26) runCatching { proc.destroyForcibly() }
            else runCatching { proc.destroy() }
            runCatching { waitForProcess(proc, 1_000L) }
        }
    }

    @Synchronized
    fun isRunning(): Boolean = (exitSocksPort == null || wireGuard.isRunning()) &&
        (exitCountryCode.isEmpty() || exitRunning()) &&
        (controller?.isRunning == true || process?.let { isAliveCompat(it) } == true)

    fun socksPort(): Int = port

    @Synchronized
    fun tunStats(): TunStats {
        val core = controller ?: return TunStats.ZERO
        for (tag in if (usingOpenRung) listOf(DirectXrayConfig.TAG_OPENRUNG) else DirectXrayConfig.trafficTags) {
            val tx = runCatching { core.queryStats(tag, "uplink") }.getOrDefault(0L).coerceAtLeast(0L)
            val rx = runCatching { core.queryStats(tag, "downlink") }.getOrDefault(0L).coerceAtLeast(0L)
            up += tx
            down += rx
            val adaptive = tag == DirectXrayConfig.TAG_WEB_PLAIN || tag.startsWith(DirectXrayConfig.ADAPTIVE_PREFIX)
            if (usingOpenRung || tag == DirectXrayConfig.TAG_WIREGUARD || adaptive || tag == DirectXrayConfig.TAG_TLS) {
                foreignTx += tx
                foreignRx += rx
            }
            if (rememberTraffic && sessionSettings.learnRoutes && nativePort == null && adaptive && rx > 0 &&
                !VpnPauseStore.isPaused() && savedTag == null) {
                val total = (routeBytes[tag] ?: 0L) + rx
                routeBytes[tag] = total
                if (total >= 256 * 1024 && sessionNetwork != null && sessionNetwork == memory.network()) {
                    memory.remember(sessionNetwork, "route", tag)
                    savedTag = tag
                }
            }
        }
        statsReadAt = SystemClock.elapsedRealtime()
        return TunStats(0L, up, 0L, down)
    }


    @Synchronized
    fun foreignTraffic(afterProbe: Boolean = false): Pair<Long, Long>? {
        if (controller == null) return null
        if (afterProbe || SystemClock.elapsedRealtime() - statsReadAt >= 1_000L) tunStats()
        return foreignTx to foreignRx
    }

    fun setBackgroundIdle(idle: Boolean) {
        if (nativePort != null) DirectNative.setIdle(idle)
    }

    private fun waitForProcess(proc: Process, timeoutMs: Long) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (isAliveCompat(proc) && System.currentTimeMillis() < deadline) {
            Thread.sleep(40)
        }
    }

    private fun isAliveCompat(proc: Process): Boolean = try {
        proc.exitValue()
        false
    } catch (_: IllegalThreadStateException) {
        true
    }

    companion object {
        private const val EXIT_WAIT_MS = 25_000L
        private const val EXIT_CHECK_LIMIT_MS = 30_000L
        private const val OPENRUNG_COLD_TIMEOUT_MS = 9_000
        private val OPENRUNG_PROBE_URLS = listOf(
            "https://8.8.8.8/resolve?name=example.org&type=A",
            "https://208.67.222.222/dns-query?dns=AAABAAABAAAAAAAAB2V4YW1wbGUDb3JnAAABAAE",
        )
        private const val DIAGNOSTIC_TIMEOUT_MS = 1_500
        private const val PAYLOAD_DIAGNOSTIC_URL = "https://1.1.1.1/cdn-cgi/trace"
        private const val TUNNEL_DNS_TIMEOUT_MS = 6_000
        private const val DNS_REPAIR_LIMIT_MS = 15_000L
        private const val DNS_ONLY_REPAIRS = 2
        private const val EXIT_CHECK_ROUNDS = 3
        private const val TUNNEL_CHECK_TIMEOUT_MS = 8_000
        private val TUNNEL_CHECK_URLS = listOf(PAYLOAD_DIAGNOSTIC_URL, "https://www.google.com/robots.txt")
        private val PROBE_URLS = listOf(
            "https://m.youtube.com/robots.txt",
            "https://x.com/robots.txt",
            "https://www.google.com/robots.txt",
            "https://www.cloudflare.com/cdn-cgi/trace",
        )
        @Volatile private var runtimeReady = false
        private fun initRuntime(context: Context) {
            if (runtimeReady) return
            synchronized(this) {
                if (runtimeReady) return
                Seq.setContext(context.applicationContext)
                Libv2ray.initCoreEnv(context.filesDir.absolutePath, "dWFjLXNuaS1zcG9vZmVyLW5hdGl2ZS10dW4ta2V5ISE")
                runtimeReady = true
            }
        }
    }
}

private const val REPAIRED_LINE_MS = 3_000L

internal fun directLineMs(measuredMs: Long?, knownMs: Long): Long = measuredMs ?: maxOf(knownMs, REPAIRED_LINE_MS)

internal fun clockFaultOf(error: Throwable, behind: Boolean = ClockFault.behind()): String? =
    if (ClockFault.inCauses(error) || (behind && error is javax.net.ssl.SSLException))
        "certificates are refused for their dates" else null

internal fun DirectConnectionCoordinator.ProbeResult.orClockFault(fault: String?): DirectConnectionCoordinator.ProbeResult {
    if (!ok && fault != null) throw ClockFault.error(fault)
    return this
}

internal fun thrownClockFault(error: Throwable?): Throwable? =
    generateSequence(error) { e -> e.cause.takeIf { it !== e } }.take(12).firstOrNull { it.message?.startsWith(ClockFault.MARK) == true }

internal enum class FailedLayer { CARRIER, EXIT, DNS, XRAY, HEALTHY }

internal enum class DirectExitChange { DIRECT, EXIT, MISSED }

internal suspend fun changeDirectExit(
    exitWanted: Boolean,
    exitInUse: Boolean,
    enterExit: suspend () -> Boolean,
    leaveExit: suspend () -> Unit,
    failed: (Exception) -> Unit = {},
): DirectExitChange {
    if (exitInUse) leaveExit()
    if (!exitWanted) return DirectExitChange.DIRECT
    val entered = try {
        enterExit()
    } catch (error: Exception) {
        currentCoroutineContext().ensureActive()
        failed(error)
        false
    }
    if (entered) return DirectExitChange.EXIT
    leaveExit()
    return DirectExitChange.MISSED
}

internal fun shouldAdvanceDirectCarrier(backupAvailable: Boolean, completedRounds: Int, sawResponse: Boolean): Boolean =
    backupAvailable && completedRounds >= 2 && !sawResponse

internal fun keepsDirectRoute(verified: Boolean, carriesData: Boolean, routeRuns: Boolean): Boolean =
    !verified && carriesData && routeRuns

internal fun failedDirectLayer(nativeOk: Boolean, exitOk: Boolean?, xrayOk: Boolean, dnsOk: Boolean?): FailedLayer =
    when {
        xrayOk && dnsOk == true -> FailedLayer.HEALTHY
        xrayOk && dnsOk == false -> FailedLayer.DNS
        !nativeOk && exitOk != true -> FailedLayer.CARRIER
        exitOk == false -> FailedLayer.EXIT
        else -> FailedLayer.XRAY
    }

internal suspend fun verifyDirectStartup(
    start: suspend (excludedCarrierIp: String?) -> DirectConnectionCoordinator.ProbeResult,
    selectedCarrier: () -> String?,
    prepareRetry: suspend (failedCarrierIp: String, failureDetail: String) -> Unit,
    hasBackup: () -> Boolean = { false },
) {
    var result = start(null)
    if (result.ok) return
    var freshSearches = 0
    repeat(4) {
        val failedCarrier = selectedCarrier()
            ?: error("UAC Direct DNS or HTTPS check failed (${result.detail})")
        if (!hasBackup()) {
            check(freshSearches < 2) {
                "UAC Direct DNS or HTTPS check failed on the alternate route (${result.detail})"
            }
            freshSearches++
        }
        prepareRetry(failedCarrier, result.detail)
        currentCoroutineContext().ensureActive()
        result = start(failedCarrier)
        if (result.ok) return
    }
    error("UAC Direct DNS or HTTPS check failed on the alternate route (${result.detail})")
}
