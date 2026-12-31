package com.uacspoofer.mobile.auto

import android.content.Context
import android.os.SystemClock
import com.uacspoofer.mobile.core.ConnectionStateStore
import com.uacspoofer.mobile.logging.AppLogRepository
import com.uacspoofer.mobile.logging.LogSource
import com.uacspoofer.mobile.mci.MciEdge
import com.uacspoofer.mobile.mci.MciXrayBatchRoute
import com.uacspoofer.mobile.mci.MciXrayCore
import com.uacspoofer.mobile.mci.MciXrayRuntimeOptions
import com.uacspoofer.mobile.mci.XrayStartTimeoutException
import com.uacspoofer.mobile.profiles.DirectCompatProfile
import com.uacspoofer.mobile.profiles.DirectCompatProfileParser
import com.uacspoofer.mobile.profiles.LocalForwardProfile
import com.uacspoofer.mobile.profiles.ProfileStore
import com.uacspoofer.mobile.profiles.ProfileUriParser
import com.uacspoofer.mobile.profiles.ProxyProfile
import com.uacspoofer.mobile.settings.AdvancedSettingsData
import com.uacspoofer.mobile.settings.CONNECTION_MODE_PROXY
import com.uacspoofer.mobile.vpn.ConnectEdgePoolStore
import com.uacspoofer.mobile.vpn.UnderlyingNetworkSnapshot
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext

class AutoConfigBootstrapper(context: Context) {
    private val appContext = context.applicationContext
    val store = AutoConfigStore(appContext)
    private val edgePoolStore = ConnectEdgePoolStore(appContext)

    private data class Prepared(val candidate: AutoCandidate, val profile: ProxyProfile, val direct: DirectCompatProfile)

    fun networkKey(snapshot: UnderlyingNetworkSnapshot): String = snapshot.fingerprint.learningKey()

    private fun networkKeys(snapshot: UnderlyingNetworkSnapshot): List<String> = snapshot.fingerprint.learningKeys()

    fun healthy(snapshot: UnderlyingNetworkSnapshot, now: Long = System.currentTimeMillis()): List<AutoRankedEntry> =
        AutoRanking.healthy(store.ranking(networkKeys(snapshot)), now)

    fun recordFailure(snapshot: UnderlyingNetworkSnapshot, uri: String) =
        store.update(networkKeys(snapshot)) { AutoRanking.markFailure(it, uri) }

    fun recordSuccess(snapshot: UnderlyingNetworkSnapshot, uri: String) =
        store.update(networkKeys(snapshot)) { AutoRanking.markSuccess(it, uri, System.currentTimeMillis()) }

    /** Copies working configs to the "Auto saved" list on the Configs page. */
    fun saveWorking(found: List<Pair<String, ProxyProfile>>) {
        runCatching {
            ProfileStore(appContext).saveFromAuto(
                found.map { (uri, profile) ->
                    profile.copy(
                        id = ProfileStore.SAVED_PREFIX + AutoCandidateQueue.key(uri),
                        name = PatternihaList.displayName(uri),
                    )
                },
            )
        }.onFailure { log("AUTO could not save working configs: ${it.message}") }
    }

    suspend fun profileFor(
        uri: String,
        snapshot: UnderlyingNetworkSnapshot,
        systemDns: List<InetAddress>,
    ): ProxyProfile? {
        val runtimeUri = withEchKey(uri, snapshot, systemDns, HashMap())
        return runCatching {
            ProfileUriParser.parse(
                runtimeUri,
                id = ProxyProfile.AUTO_RUN_PREFIX + Integer.toHexString(uri.hashCode()),
                nameOverride = "Auto · " + PatternihaList.displayName(uri),
            )
        }.getOrNull()
    }

    suspend fun bootstrap(
        snapshot: UnderlyingNetworkSnapshot,
        settings: AdvancedSettingsData,
        systemDns: List<InetAddress>,
        downloaded: PatternihaFetcher.Result? = null,
    ): List<AutoRankedEntry> {
        val fingerprint = snapshot.fingerprint
        val key = networkKeys(snapshot)

        val carrier = fingerprint.carrierClass.ifBlank { "unknown" }
        AutoBootstrapStore.stage(AutoStage.OPERATOR, AutoStageState.RUNNING, carrier)
        XrayLiveFlow.done(XrayFlowStageId.OPERATOR, carrier, listOf("IPv6" to fingerprint.hasIpv6.toString()))
        val cachedDpi = store.dpi(key)
        if (cachedDpi != null) {
            XrayLiveFlow.done(XrayFlowStageId.DPI, dpiLabel(cachedDpi), listOf("DPI" to cachedDpi.name, "cache" to "true"))
        }
        AutoBootstrapStore.stage(
            AutoStage.OPERATOR,
            AutoStageState.DONE,
            if (cachedDpi != null) "$carrier · ${dpiLabel(cachedDpi)}" else carrier,
        )
        XrayLiveFlow.start(XrayFlowStageId.LIST, "GitHub → jsDelivr → API")
        coroutineContext.ensureActive()

        // 2. List
        AutoBootstrapStore.stage(AutoStage.LIST, AutoStageState.RUNNING)
        val fetcher = PatternihaFetcher(store, snapshot.network) {
            runCatching { appContext.assets.open(BUILT_IN_LIST).bufferedReader().use { it.readText() } }
                .onFailure { log("AUTO built-in list is missing: ${it.message}") }
                .getOrNull()
        }
        fun isLoopbackHost(address: String): Boolean =
            address.equals(LocalForwardProfile.HOST, ignoreCase = true) ||
                address.equals("localhost", ignoreCase = true)
        fun usable(candidates: List<AutoCandidate>): List<AutoCandidate> = candidates.filter {
            it.variant == AutoVariant.ECH && isLoopbackHost(it.address) || AutoCandidateQueue.isUsable(it.uri)
        }
        var list = downloaded ?: fetcher.load()
        var parsed = list?.let { usable(PatternihaList.parse(it.text)) }.orEmpty()
        if (parsed.isEmpty()) {
            list = fetcher.shipped()
            parsed = list?.let { usable(PatternihaList.parse(it.text)) }.orEmpty()
        }
        if (parsed.isEmpty()) {
            AutoBootstrapStore.fail("لیست کانفیگ دریافت نشد (GitHub/jsDelivr)", AutoStage.LIST)
            XrayLiveFlow.fail(XrayFlowStageId.LIST, "GitHub / jsDelivr / API در دسترس نبود")
            return emptyList()
        }
        AutoBootstrapStore.stage(AutoStage.LIST, AutoStageState.DONE, "${parsed.size} · ${list?.source}")
        XrayLiveFlow.done(
            XrayFlowStageId.LIST,
            "${parsed.size} کانفیگ",
            listOf(
                "source" to (list?.source ?: "-"),
                "ECH" to parsed.count { it.variant == AutoVariant.ECH }.toString(),
                "fm+cs" to parsed.count { it.variant == AutoVariant.FM }.toString(),
            ),
        )
        XrayLiveFlow.start(XrayFlowStageId.CLEAN_IP)
        coroutineContext.ensureActive()

        AutoBootstrapStore.stage(AutoStage.CLEAN_IP, AutoStageState.RUNNING)
        val cleanIps = buildList {
            edgePoolStore.champion(fingerprint, ProxyProfile.AUTO_ID)?.address?.let(::add)
            edgePoolStore.pool(fingerprint, ProxyProfile.AUTO_ID)?.map(MciEdge::address)?.let(::addAll)
            addAll(DEFAULT_CLEAN_IPS)
        }.filter { !it.contains(':') }.distinct().take(CLEAN_IP_ALTERNATES)
        val worked = store.ranking(key).map(AutoRankedEntry::uri)
        val known = parsed.mapTo(HashSet()) { AutoCandidateQueue.key(it.uri) }
        val kept = usable(worked.filter { AutoCandidateQueue.key(it) !in known }.mapNotNull(PatternihaList::classify))
        val dpi = when {
            cachedDpi != null -> cachedDpi
            !PatternihaList.usesDpi(parsed + kept) -> {
                log("AUTO DPI probe skipped: no server of this list is ordered by it")
                XrayLiveFlow.skip(XrayFlowStageId.DPI, "این لیست به آن نیاز ندارد")
                DpiType.UNKNOWN
            }
            else -> {
                XrayLiveFlow.start(XrayFlowStageId.DPI, "تست SNI و IP")
                val counts = DpiProbe(snapshot.network).run()
                val decision = DpiDecision.classify(counts.reachable, counts.fragOk, carrier)
                log("AUTO DPI reachable=${counts.reachable} fragOk=${counts.fragOk} carrier=$carrier -> ${decision.dpi} (${decision.confidence}, ${decision.by})")
                if (decision.dpi != DpiType.UNKNOWN) store.saveDpi(key, decision.dpi)
                AutoBootstrapStore.stage(AutoStage.OPERATOR, AutoStageState.DONE, "$carrier · ${dpiLabel(decision.dpi)}")
                XrayLiveFlow.done(XrayFlowStageId.DPI, dpiLabel(decision.dpi), listOf("DPI" to decision.dpi.name, "cache" to "false"))
                coroutineContext.ensureActive()
                decision.dpi
            }
        }
        val base = PatternihaList.order(parsed, dpi, fingerprint.hasIpv6, Int.MAX_VALUE)
        val copies = base.filter { it.variant == AutoVariant.FM }.take(CLEAN_IP_SOURCES).flatMap { c ->
            cleanIps.filter { it != c.address }.take(2).map { ip ->
                c.copy(uri = PatternihaList.withAddress(c.uri, ip), address = ip, cleanIp = true)
            }
        }
        val echPlaceholders = base.filter { it.variant == AutoVariant.ECH && isLoopbackHost(it.address) }
        val echCopies = echPlaceholders.flatMap { c ->
            cleanIps.take(CLEAN_IP_ALTERNATES).map { ip ->
                c.copy(uri = PatternihaList.withAddress(c.uri, ip), address = ip, cleanIp = true)
            }
        }
        val stripped = parsed.filterNot { it.variant == AutoVariant.ECH && isLoopbackHost(it.address) }
        val tried = store.tried(key)
        val ordered = AutoCandidateQueue.next(
            PatternihaList.order(stripped + copies + echCopies + kept, dpi, fingerprint.hasIpv6, Int.MAX_VALUE),
            worked,
            tried,
            MAX_CANDIDATES,
        )
        log("AUTO list ${list?.source}: usable=${parsed.size} worked before=${worked.size} failed before=${tried.size}")
        log(
            "AUTO clean-IP: ${cleanIps.size} IPs, FM copies=${copies.size}, " +
                "ECH placeholders=${echPlaceholders.size} -> remapped=${echCopies.size}",
        )
        AutoBootstrapStore.stage(AutoStage.CLEAN_IP, AutoStageState.DONE, "${cleanIps.size} IP · ${copies.size + echCopies.size}")
        XrayLiveFlow.done(
            XrayFlowStageId.CLEAN_IP,
            "${cleanIps.size} IP · ${copies.size + echCopies.size} نسخه",
            listOf("IPs" to cleanIps.take(4).joinToString(", ")),
        )
        XrayLiveFlow.start(XrayFlowStageId.ECH, "UDP type-65 → DoH → cache")

        // 4. Batch real-delay test
        AutoBootstrapStore.stage(AutoStage.TEST, AutoStageState.RUNNING, "0/${ordered.size}")
        val echCache = HashMap<String, String>()
        var droppedLoopback = 0
        val prepared = ordered.mapNotNull { c ->
            val testUri = withEchKey(c.uri, snapshot, systemDns, echCache)
            runCatching {
                val profile = ProfileUriParser.parse(testUri)
                val direct = DirectCompatProfileParser.parse(profile)
                if (direct == null) {
                    if (isLoopbackHost(c.address)) droppedLoopback++
                    return@runCatching null
                }
                Prepared(c, profile, direct)
            }.getOrNull()
        }
        val total = prepared.size
        val echReady = prepared.count { it.candidate.variant == AutoVariant.ECH }
        log(
            "AUTO prepared $total/${ordered.size} (ECH=$echReady, keys=${echCache.size}, " +
                "loopback-dropped=$droppedLoopback)",
        )
        XrayLiveFlow.done(XrayFlowStageId.ECH, "${echCache.size} کلید", listOf("domains" to echCache.keys.take(3).joinToString(", ")))
        XrayLiveFlow.start(XrayFlowStageId.BATCH, "0/$total", listOf("batch" to "$BATCH_SIZE", "probe" to "gstatic 204"))
        XrayLiveFlow.progress(0, total, "0/$total")
        val tested = AtomicInteger(0)
        val ok = ArrayList<Pair<AutoCandidate, Long>>()
        val search = Search()
        for (batch in prepared.chunked(BATCH_SIZE).take(MAX_BATCHES)) {
            coroutineContext.ensureActive()
            val limits = if (ok.isEmpty()) AutoTestLimits.FIRST else AutoTestLimits.MORE
            ok += testBatch(batch, settings, BATCH_SIZE, limits, search) {
                val done = tested.incrementAndGet()
                ConnectionStateStore.updateConnectRouteProgress(done, total)
                AutoBootstrapStore.stage(AutoStage.TEST, AutoStageState.RUNNING, "$done/$total")
                XrayLiveFlow.progress(done, total, "$done/$total")
            }
            AutoBootstrapStore.stage(AutoStage.TEST, AutoStageState.RUNNING, "${tested.get()}/$total · ${ok.size} OK")
            XrayLiveFlow.start(XrayFlowStageId.BATCH, "${tested.get()}/$total · ${ok.size} OK")
            if (ok.size >= ENOUGH_WORKING || ok.isNotEmpty() && search.late) break
        }
        if (ok.isEmpty() && prepared.isNotEmpty()) {
            val again = prepared.sortedBy { it.candidate.uri in search.refused }.take(SECOND_PASS)
            log("AUTO nothing passed; ${again.size} servers again, $SECOND_PASS_TOGETHER at a time")
            val repeated = AtomicInteger(0)
            ok += testBatch(again, settings, SECOND_PASS_TOGETHER, AutoTestLimits.FEW, search) {
                val done = repeated.incrementAndGet()
                ConnectionStateStore.updateConnectRouteProgress(done, again.size)
                AutoBootstrapStore.stage(AutoStage.TEST, AutoStageState.RUNNING, "$done/${again.size}")
                XrayLiveFlow.progress(done, again.size, "$done/${again.size}")
            }
        }
        val passed = ok.map { it.first.uri }
        store.saveTried(key, AutoCandidateQueue.remember(tried, search.tested.toList() - passed.toSet(), passed))
        if (ok.isEmpty() && downloaded == null && list?.source == PatternihaFetcher.BUILT_IN) {
            log("AUTO nothing of the built-in list passed; asking the mirrors again with longer limits")
            AutoBootstrapStore.stage(AutoStage.LIST, AutoStageState.RUNNING)
            fetcher.loadPatiently()?.let { return bootstrap(snapshot, settings, systemDns, it) }
            AutoBootstrapStore.stage(AutoStage.LIST, AutoStageState.DONE)
        }
        if (ok.isEmpty()) {
            AutoBootstrapStore.fail("هیچ کانفیگ سالمی پیدا نشد", AutoStage.TEST)
            XrayLiveFlow.fail(XrayFlowStageId.BATCH, "هیچ کانفیگ سالمی پیدا نشد")
            return emptyList()
        }
        val profiles = prepared.associate { it.candidate.uri to it.profile }
        saveWorking(ok.sortedBy { it.second }.mapNotNull { (c, _) -> profiles[c.uri]?.let { c.uri to it } })
        val now = System.currentTimeMillis()
        val fresh = ok.sortedBy { it.second }.map { (c, delay) -> AutoRankedEntry(c.uri, delay, now) }
        val merged = AutoRanking.merge(store.ranking(key), fresh, now)
        store.saveRanking(key, merged)
        ok.minByOrNull { it.second }?.first?.takeIf { it.cleanIp }?.let { best ->
            edgePoolStore.saveChampion(fingerprint, ProxyProfile.AUTO_ID, MciEdge(best.address, 443, "auto-clean", 1))
        }
        AutoBootstrapStore.stage(AutoStage.TEST, AutoStageState.DONE, "${ok.size} OK · ${fresh.first().delayMs} ms")
        XrayLiveFlow.done(XrayFlowStageId.BATCH, "${tested.get()}/$total · ${ok.size} OK")
        XrayLiveFlow.done(
            XrayFlowStageId.RANKING,
            "${merged.size} کانفیگ · بهترین ${fresh.first().delayMs} ms",
            fresh.take(3).mapIndexed { i, e -> "#${i + 1}" to "${e.delayMs} ms · ${PatternihaList.displayName(e.uri)}" },
        )
        log("AUTO ranked ${merged.size} configs for network; best=${fresh.first().delayMs}ms ${PatternihaList.displayName(fresh.first().uri)}")
        return merged
    }

    suspend fun measureSpeeds(
        snapshot: UnderlyingNetworkSnapshot,
        settings: AdvancedSettingsData,
        systemDns: List<InetAddress>,
        stillWanted: () -> Boolean,
    ) {
        val key = networkKeys(snapshot)
        val now = System.currentTimeMillis()
        if (store.speedTestedWithin(key, now, SPEED_INTERVAL_MS)) return
        val top = healthy(snapshot, now).take(SPEED_CONFIGS)
        if (top.isEmpty() || !stillWanted()) return
        store.markSpeedTested(key, now)
        val prepared = top.mapNotNull { e ->
            val uri = withEchKey(e.uri, snapshot, systemDns, HashMap())
            runCatching {
                val profile = ProfileUriParser.parse(uri)
                val direct = DirectCompatProfileParser.parse(profile) ?: return@runCatching null
                e.uri to Pair(profile, direct)
            }.getOrNull()
        }
        if (prepared.isEmpty()) return
        val ports = prepared.map { ServerSocket(0).use { s -> s.localPort } }
        val routes = prepared.mapIndexed { i, (_, pd) ->
            MciXrayBatchRoute(
                tag = "speed$i",
                edge = MciEdge(pd.second.address, pd.second.port, "auto", 1),
                settings = settings.copy(
                    connectionMode = CONNECTION_MODE_PROXY,
                    socksAddress = "127.0.0.1",
                    socksPort = ports[i],
                    socksUdp = false,
                ).validated(),
                runtimeOptions = MciXrayRuntimeOptions(
                    identityOverride = pd.second.identity,
                    finalmaskEnabled = false,
                    preserveEmptyAlpn = true,
                    preserveTransportFields = true,
                    quietLogging = true,
                ),
            )
        }
        val core = MciXrayCore(appContext)
        val samples = HashMap<String, Long?>()
        try {
            core.startBatch(routes, prepared.first().second.first)
            for ((i, entry) in prepared.withIndex()) {
                coroutineContext.ensureActive()
                if (!stillWanted()) break
                val result = runCatching { withoutWaiting { download(ports[i]) } }
                coroutineContext.ensureActive()
                if (!stillWanted()) break
                val kbps = result.getOrNull()
                samples[entry.first] = kbps
                log("AUTO speed ${PatternihaList.displayName(entry.first)}: ${kbps?.let { "$it kbit/s" } ?: "failed"}")
            }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            log("AUTO speed test skipped: ${e.message}")
        } finally {
            runCatching { core.stop() }
        }
        val speeds = AutoRanking.speedResults(samples)
        if (speeds.isNotEmpty()) store.update(key) { AutoRanking.withSpeed(it, speeds) }
    }

    private fun download(port: Int): Long? {
        val proxy = Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", port))
        Socket(proxy).use { raw ->
            raw.soTimeout = SPEED_TIMEOUT_MS
            raw.connect(InetSocketAddress.createUnresolved(SPEED_HOST, 443), SPEED_TIMEOUT_MS)
            val tls = (SSLSocketFactory.getDefault() as SSLSocketFactory)
                .createSocket(raw, SPEED_HOST, 443, true) as SSLSocket
            tls.use {
                it.startHandshake()
                it.outputStream.apply {
                    write("GET /__down?bytes=$SPEED_BYTES HTTP/1.1\r\nHost: $SPEED_HOST\r\nUser-Agent: Mozilla/5.0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                    flush()
                }
                val input = it.inputStream
                if (!statusLine(input).contains(" 200")) return null
                val started = SystemClock.elapsedRealtime()
                val buf = ByteArray(16 * 1024)
                var total = 0L
                while (total < SPEED_BYTES) {
                    val n = input.read(buf)
                    if (n < 0) break
                    total += n
                }
                val ms = (SystemClock.elapsedRealtime() - started).coerceAtLeast(1)
                if (total < SPEED_BYTES / 2) return null
                return total * 8 / ms
            }
        }
    }

    private suspend fun withEchKey(
        uri: String,
        snapshot: UnderlyingNetworkSnapshot,
        systemDns: List<InetAddress>,
        cache: MutableMap<String, String>,
    ): String {
        val ech = PatternihaList.echValue(uri)
        if (ech.isBlank() || EchDns.isBase64List(ech)) return uri
        val key = cache.getOrPut(ech) {
            EchKeyResolver(store, snapshot.network, systemDns).resolve(ech).value
        }
        return if (key.isNotBlank() && key != ech) PatternihaList.withEchKey(uri, key) else uri
    }

    private class Search {
        val tested = LinkedHashSet<String>()

        val refused: MutableSet<String> = ConcurrentHashMap.newKeySet()
        var late = false
        val starts = AutoStartBudget()
    }

    private suspend fun testBatch(
        batch: List<Prepared>,
        settings: AdvancedSettingsData,
        together: Int,
        limits: AutoTestLimits,
        search: Search,
        onTested: () -> Unit,
    ): List<Pair<AutoCandidate, Long>> = testAutoBatch(
        batch,
        search.starts,
        rejected = {
            log("AUTO Xray does not accept ${PatternihaList.displayName(it.candidate.uri)}")
            search.tested += it.candidate.uri
            search.refused += it.candidate.uri
        },
        notRaced = { part -> part.forEach { onTested() } },
    ) { part -> startAndTest(part, settings, together, limits, search, onTested) }

    private suspend fun startAndTest(
        batch: List<Prepared>,
        settings: AdvancedSettingsData,
        together: Int,
        limits: AutoTestLimits,
        search: Search,
        onTested: () -> Unit,
    ): AutoBatchOutcome<Pair<AutoCandidate, Long>> {
        val ports = batch.map { ServerSocket(0).use { s -> s.localPort } }
        val routes = batch.mapIndexed { i, p ->
            MciXrayBatchRoute(
                tag = "auto$i",
                edge = MciEdge(p.direct.address, p.direct.port, "auto", 1),
                settings = settings.copy(
                    connectionMode = CONNECTION_MODE_PROXY,
                    socksAddress = "127.0.0.1",
                    socksPort = ports[i],
                    socksUdp = false,
                ).validated(),
                runtimeOptions = MciXrayRuntimeOptions(
                    identityOverride = p.direct.identity,
                    finalmaskEnabled = false,
                    preserveEmptyAlpn = true,
                    preserveTransportFields = true,
                    quietLogging = true,
                ),
            )
        }
        val core = MciXrayCore(appContext)
        try {
            val started = runCatching { core.startBatch(routes, batch.first().profile, logLevel = BATCH_LOG_LEVEL) }
            if (started.isFailure) {
                log("AUTO batch of ${batch.size} failed to start: ${started.exceptionOrNull()?.message}")
                runCatching { core.stop() }
                coroutineContext.ensureActive()
                return AutoBatchOutcome.NotStarted(slow = started.exceptionOrNull() is XrayStartTimeoutException)
            }
            batch.mapTo(search.tested) { it.candidate.uri }
            val result = raceAutoServers(
                servers = batch.size,
                together = together,
                enough = ENOUGH_WORKING,
                limits = limits,
                probe = { i, passed -> withContext(Dispatchers.IO) { probe(i, batch[i].candidate, ports[i], search, passed) } },
                onTested = onTested,
            )
            if (result.late) search.late = true
            log("AUTO batch ${batch.size}, $together at a time: ${result.delays.size} OK${if (result.late) ", slow line" else ""}")
            return AutoBatchOutcome.Tested(result.delays.map { (i, delay) -> batch[i].candidate to delay })
        } finally {
            runCatching { core.stop() }
        }
    }

    private fun probe(i: Int, server: AutoCandidate, port: Int, search: Search, passed: (Long) -> Unit) {
        val answer = runCatching { firstAnswer(port) }
        val delay = answer.getOrNull()
        if (delay == null) {
            val error = answer.exceptionOrNull()
            if (error !is SocketTimeoutException) search.refused += server.uri
            log("AUTO probe auto$i ${server.variant} ${PatternihaList.displayName(server.uri)} failed: ${error?.let { it::class.java.simpleName + " " + it.message } ?: "bad status"}")
            return
        }
        passed(delay + PAGE_PENALTY_MS)
        val proxy = Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", port))
        if (runCatching { pageCheck(proxy) }.getOrDefault(false)) passed(delay)
    }

    private fun firstAnswer(port: Int): Long? {
        val proxy = Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", port))
        val started = SystemClock.elapsedRealtime()
        Socket(proxy).use { s ->
            s.soTimeout = PROBE_TIMEOUT_MS
            s.connect(InetSocketAddress.createUnresolved("www.gstatic.com", 80), PROBE_TIMEOUT_MS)
            s.getOutputStream().apply {
                write("GET /generate_204 HTTP/1.1\r\nHost: www.gstatic.com\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                flush()
            }
            if (!statusLine(s.getInputStream()).contains(" 204")) return null
        }
        return SystemClock.elapsedRealtime() - started
    }

    private fun pageCheck(proxy: Proxy): Boolean {
        Socket(proxy).use { raw ->
            raw.soTimeout = PAGE_TIMEOUT_MS
            raw.connect(InetSocketAddress.createUnresolved(PAGE_HOST, 443), PAGE_TIMEOUT_MS)
            val ssl = (SSLSocketFactory.getDefault() as SSLSocketFactory)
                .createSocket(raw, PAGE_HOST, 443, true) as SSLSocket
            ssl.use { tls ->
                tls.startHandshake()
                tls.outputStream.apply {
                    write("GET /robots.txt HTTP/1.1\r\nHost: $PAGE_HOST\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                    flush()
                }
                val status = statusLine(tls.inputStream)
                return Regex("^HTTP/\\d(?:\\.\\d)? [23]\\d\\d").containsMatchIn(status)
            }
        }
    }

    private fun statusLine(input: InputStream): String {
        val out = StringBuilder()
        while (out.length < 256) {
            val b = input.read()
            if (b < 0 || b == '\n'.code) break
            out.append(b.toChar())
        }
        return out.toString()
    }

    private fun dpiLabel(dpi: DpiType) = when (dpi) {
        DpiType.SNI -> "SNI"
        DpiType.IP -> "IP"
        DpiType.UNKNOWN -> "?"
    }

    private fun log(message: String) = runCatching {
        AppLogRepository.info(LogSource.ADAPTIVE, message)
        android.util.Log.i("UAC-SNI", message)
    }

    companion object {
        const val BATCH_SIZE = 24
        const val MAX_BATCHES = 2
        const val MAX_CANDIDATES = 48
        const val ENOUGH_WORKING = 3
        const val SECOND_PASS = 12
        const val SECOND_PASS_TOGETHER = 4

        const val BUILT_IN_LIST = "auto/freeport-builtin.txt"

        const val PROBE_TIMEOUT_MS = 15_000
        const val PAGE_PENALTY_MS = 1_500L
        const val PAGE_TIMEOUT_MS = 2_000
        const val SPEED_INTERVAL_MS = 6L * 60 * 60 * 1000
        const val SPEED_CONFIGS = 3
        const val SPEED_BYTES = 262_144L
        const val SPEED_TIMEOUT_MS = 12_000
        private const val SPEED_HOST = "speed.cloudflare.com"
        const val BATCH_LOG_LEVEL = "warning"
        const val CLEAN_IP_SOURCES = 6
        const val CLEAN_IP_ALTERNATES = 3
        private const val PAGE_HOST = "www.google.com"
        val DEFAULT_CLEAN_IPS = listOf("104.26.13.100", "104.26.14.40", "104.18.8.83")
    }
}