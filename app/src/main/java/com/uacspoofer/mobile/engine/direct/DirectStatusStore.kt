// UAC Direct Core
// Copyright (c) 2026 Floxu1 (behroozuac) - UAC-authored contributions only.
// SPDX-License-Identifier: AGPL-3.0-only
// Additional terms: core/direct/NOTICE.md (repository root; AGPL-3.0 sections 7(b), 7(c)).
// Third-party rights and attributions are preserved.

package com.uacspoofer.mobile.engine.direct

import com.uacspoofer.mobile.engine.pow.PowCoreConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

enum class DirectPhase { IDLE, BUILDING, SCANNING, STARTING, CHECKING, CONNECTED, FAILED }

enum class DirectIpStage { HTTPS, AVAILABLE, WIREGUARD, CHECKING_EXIT, HTTPS_FAILED, WIREGUARD_FAILED, SELECTED }

enum class DirectTransport(val id: String, val label: String) {
    H2_V4("h2_v4", "H2/IPv4"),
    H2_V6("h2_v6", "H2/IPv6"),
    H3_SCOUT("h3_scout", "MASQUE H3 Scout"),
    XHOPE("xhope", PowCoreConfig.XHOPE_LABEL),
    WIREGUARD_C6("wireguard_c6", PowCoreConfig.WIREGUARD_C6_LABEL);

    internal val native: String get() = when (this) {
        H2_V4, H2_V6 -> "h2"
        H3_SCOUT -> PowCoreConfig.NATIVE_H3_STUN
        XHOPE -> PowCoreConfig.NATIVE_XHOPE
        WIREGUARD_C6 -> "h2"
    }

    internal val savedAsCarrier: Boolean get() = this != WIREGUARD_C6

    companion object {
        internal fun fromId(id: String?) = entries.firstOrNull { it.id == id }
    }
}

internal data class DirectCarrierCandidate(val transport: DirectTransport, val address: String, val sni: String?)

data class DirectIpCheck(
    val address: String,
    val fromRange: Boolean,
    val stage: DirectIpStage,
    val pingMs: Long? = null,
    val transport: DirectTransport? = null,
) {
    val finished: Boolean get() = when (stage) {
        DirectIpStage.HTTPS, DirectIpStage.WIREGUARD, DirectIpStage.CHECKING_EXIT -> false
        else -> true
    }
}

data class DirectIpScan(
    val total: Int = 0,
    val checks: List<DirectIpCheck> = emptyList(),
    val sweepChecked: Int? = null,
    val sniCheck: String? = null,
    val chosenSni: String? = null,
) {
    val selectedPingMs: Long? get() = checks.firstOrNull { it.stage == DirectIpStage.SELECTED }?.pingMs

    companion object {
        private const val PREFIX = "Direct IP "
        private const val SNI = "Direct SNI "
        private const val CHOSEN = "Direct SNI selected "

        internal fun selectedSni(log: String): String? =
            log.substringAfterLast("Direct IP scan ").lineSequence()
                .lastOrNull { it.startsWith(CHOSEN) }?.removePrefix(CHOSEN)?.trim()

        internal fun selectedCarrierAddress(log: String): String? = log.lineSequence()
            .filter { it.startsWith(PREFIX) }
            .map { it.removePrefix(PREFIX).split(' ', limit = 4) }
            .lastOrNull { it.size >= 3 && it[2] == "selected" && (it[1] == "known" || it[1] == "range") }
            ?.first()

        internal fun selectedCarrierIp(log: String): String? = selectedCarrierAddress(log)
            ?.substringBeforeLast(':', "")
            ?.trim('[', ']')
            ?.takeIf(String::isNotEmpty)

        internal fun availableCarriers(log: String): List<DirectCarrierCandidate> = log.lineSequence()
            .filter { it.startsWith("Direct backup ") }
            .mapNotNull { line ->
                val fields = line.removePrefix("Direct backup ").split(' ')
                if (fields.size != 3) return@mapNotNull null
                val transport = DirectTransport.fromId(fields[0]) ?: return@mapNotNull null
                val port = fields[1].substringAfterLast(':').toIntOrNull()
                if (port == null || port !in 1..65535) return@mapNotNull null
                DirectCarrierCandidate(transport, fields[1], fields[2].takeUnless { it == "-" })
            }
            .distinctBy { it.transport to it.address }
            .toList()

        internal fun selectedTransport(log: String): DirectTransport? = log.lineSequence()
            .filter { it.startsWith(PREFIX) }
            .map { it.removePrefix(PREFIX).split(' ') }
            .lastOrNull { it.getOrNull(2) == "selected" }
            ?.getOrNull(4)
            ?.let { DirectTransport.fromId(it) }

        internal fun fromNativeLog(log: String): DirectIpScan? {
            var total = 0
            var sweepChecked: Int? = null
            val checks = linkedMapOf<String, DirectIpCheck>()
            var check: String? = null
            var chosen: String? = null
            for (line in log.lineSequence()) {
                if (line.startsWith(CHOSEN)) {
                    chosen = line.removePrefix(CHOSEN).trim()
                    continue
                }
                if (line.startsWith(SNI)) {
                    check = line.removePrefix(SNI).trim().takeUnless { it.startsWith("H3 Scout ") }
                    continue
                }
                if (!line.startsWith(PREFIX)) continue
                val payload = line.removePrefix(PREFIX)
                if (payload.startsWith("scan ")) {
                    check = null
                    chosen = null
                    total = payload.removePrefix("scan ").toIntOrNull() ?: 0
                    sweepChecked = null
                    checks.clear()
                    continue
                }
                if (payload.startsWith("sweep ") && total > 0) {
                    sweepChecked = payload.removePrefix("sweep ").toIntOrNull()?.coerceIn(0, total)
                    continue
                }
                val fields = payload.split(' ')
                if (total <= 0 || fields.size !in 3..5 || (fields[1] != "known" && fields[1] != "range")) continue
                val stage = when (fields[2]) {
                    "https" -> DirectIpStage.HTTPS
                    "available" -> DirectIpStage.AVAILABLE
                    "wireguard" -> DirectIpStage.WIREGUARD
                    "https_failed" -> DirectIpStage.HTTPS_FAILED
                    "wireguard_failed" -> DirectIpStage.WIREGUARD_FAILED
                    "selected" -> DirectIpStage.SELECTED
                    else -> continue
                }
                val address = fields[0]
                val pingMs = fields.getOrNull(3)?.toLongOrNull()?.takeIf { stage == DirectIpStage.SELECTED && it >= 0 }
                val transport = DirectTransport.fromId(fields.getOrNull(if (stage == DirectIpStage.SELECTED) 4 else 3))
                val key = "${transport?.id.orEmpty()}/$address"
                if (checks[key]?.stage == DirectIpStage.AVAILABLE &&
                    (stage == DirectIpStage.HTTPS || stage == DirectIpStage.HTTPS_FAILED)
                ) continue
                checks[key] = DirectIpCheck(address, fields[1] == "range", stage, pingMs, transport)
            }
            return if (total > 0) DirectIpScan(total, checks.values.toList(), sweepChecked, check, chosen) else null
        }
    }
}

data class DirectStatus(
    val phase: DirectPhase = DirectPhase.IDLE,
    val progressPercent: Int = 0,
    val detail: String = "",
    val startedAt: Long = 0L,
    val usingWireGuard: Boolean = false,
    val plainRoute: Boolean = false,
    val openRung: Boolean = false,
    val exitCountryCode: String = "",
    val ipScan: DirectIpScan? = null,
    val selectedDnsLabel: String? = null,
    val selectedDnsUrl: String? = null,
    val selectedDnsLatencyMs: Long? = null,
    val lastActivePhase: DirectPhase = DirectPhase.BUILDING,
    val openDirectStep: OpenDirectStep? = null,
    val relayAttempt: Int = 0,
    val relayTotal: Int = 0,
    val pendingExit: DirectExitProvider? = null,
    val missedExit: DirectExitProvider? = null,
) {
    val exitLookupKey: String
        get() = if (openRung) "openrung/$exitCountryCode" else if (usingWireGuard) exitCountryCode.lowercase().ifBlank { "warp" } else "direct"
}

object DirectStatusStore {
    private val mutable = MutableStateFlow(DirectStatus())
    val status: StateFlow<DirectStatus> = mutable.asStateFlow()

    fun update(
        phase: DirectPhase,
        percent: Int,
        detail: String,
        usingWireGuard: Boolean = false,
        exitCountryCode: String = "",
        openRung: Boolean = false,
        plainRoute: Boolean = false,
    ) {
        mutable.update { previous ->
            previous.copy(
                phase = phase,
                progressPercent = percent.coerceIn(0, 100),
                detail = detail,
                startedAt = previous.startedAt.takeIf { it != 0L } ?: System.currentTimeMillis(),
                openRung = openRung || (phase == DirectPhase.FAILED && previous.openRung),
                usingWireGuard = usingWireGuard,
                plainRoute = plainRoute,
                exitCountryCode = exitCountryCode,
                lastActivePhase = if (phase == DirectPhase.FAILED) previous.lastActivePhase else phase,
            )
        }
    }

    internal fun setExit(pending: DirectExitProvider? = null, missed: DirectExitProvider? = null) =
        mutable.update { it.copy(pendingExit = pending, missedExit = missed) }

    internal fun setOpenDirectStep(step: OpenDirectStep, attempt: Int = 0, total: Int = 0) {
        mutable.update {
            it.copy(
                phase = step.phase,
                progressPercent = step.percent,
                detail = step.englishDetail,
                startedAt = it.startedAt.takeIf { at -> at != 0L } ?: System.currentTimeMillis(),
                openRung = true,
                openDirectStep = step,
                relayAttempt = if (attempt > 0) attempt else it.relayAttempt,
                relayTotal = if (total > 0) total else it.relayTotal,
                lastActivePhase = step.phase,
            )
        }
    }

    internal fun beginIpScan() {
        DirectScanStore.reset()
        DirectVerifyStore.clear()
        mutable.update { it.copy(ipScan = DirectIpScan()) }
    }

    internal fun markScanning() = mutable.update {
        if (it.ipScan == null || it.phase != DirectPhase.BUILDING) it
        else it.copy(phase = DirectPhase.SCANNING, progressPercent = 25, lastActivePhase = DirectPhase.SCANNING)
    }

    internal fun setDnsSelection(selection: DirectDnsSelection?) = mutable.update {
        it.copy(
            selectedDnsLabel = selection?.resolver?.label,
            selectedDnsUrl = selection?.resolver?.url,
            selectedDnsLatencyMs = selection?.latencyMs,
        )
    }

    internal fun updateIpScan(scan: DirectIpScan) = mutable.update {
        val pending = scan.copy(checks = scan.checks.map { check ->
            if (check.stage == DirectIpStage.SELECTED && check.transport != null) {
                check.copy(stage = DirectIpStage.CHECKING_EXIT)
            } else check
        })
        if (it.ipScan == null || (it.phase != DirectPhase.BUILDING && it.phase != DirectPhase.SCANNING)) it
        else it.copy(phase = DirectPhase.SCANNING, progressPercent = 25, ipScan = pending, lastActivePhase = DirectPhase.SCANNING)
    }

    internal fun confirmSelectedRoute() = mutable.update { status ->
        status.copy(ipScan = status.ipScan?.let { scan ->
            scan.copy(checks = scan.checks.map { check ->
                if (check.stage == DirectIpStage.CHECKING_EXIT) check.copy(stage = DirectIpStage.SELECTED) else check
            })
        })
    }

    internal fun routeMoved(route: DirectMovedRoute, detail: String) = mutable.update { status ->
        val serving = DirectIpCheck(route.address, fromRange = true, DirectIpStage.SELECTED, route.pingMs, route.transport)
        val shown = status.copy(ipScan = status.ipScan?.let { scan ->
            scan.copy(checks = scan.checks.filterNot {
                it.stage == DirectIpStage.SELECTED || it.stage == DirectIpStage.CHECKING_EXIT ||
                    (it.transport == route.transport && it.address == route.address)
            } + serving)
        })
        if (status.phase != DirectPhase.CONNECTED || !status.usingWireGuard) shown
        else shown.copy(detail = detail, plainRoute = route.plain)
    }

    fun reset() {
        DirectScanStore.reset()
        DirectVerifyStore.clear()
        mutable.value = DirectStatus()
    }
}
