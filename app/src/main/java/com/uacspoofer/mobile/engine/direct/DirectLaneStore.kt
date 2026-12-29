package com.uacspoofer.mobile.engine.direct

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** One route of the Direct race, exactly as the native core reports it. */
data class DirectRouteLane(
    val id: String,
    val state: String,
    val checked: Int,
    val total: Int,
    val answered: Int,
    val current: String,
    val route: String,
    val latencyMs: Long?,
)

object DirectLaneStore {
    val IDS = listOf("h2_v4", "h2_v6", "h3_scout", "xhope", "wireguard_c6")

    private val mutable = MutableStateFlow<Map<String, DirectRouteLane>>(emptyMap())
    val lanes: StateFlow<Map<String, DirectRouteLane>> = mutable.asStateFlow()

    fun clear() {
        mutable.value = emptyMap()
    }

    /** Line format: lane <id> <state> <checked> <total> <answered> <current|-> <route|-> <ms|-> */
    fun apply(report: String) {
        if (report.isBlank()) return
        val next = LinkedHashMap(mutable.value)
        report.lineSequence().forEach { line ->
            val part = line.split(' ')
            if (part.size != 9 || part[0] != "lane" || part[1] !in IDS) return@forEach
            next[part[1]] = DirectRouteLane(
                id = part[1],
                state = part[2],
                checked = part[3].toIntOrNull() ?: return@forEach,
                total = part[4].toIntOrNull() ?: return@forEach,
                answered = part[5].toIntOrNull() ?: return@forEach,
                current = part[6].takeUnless { it == "-" }.orEmpty(),
                route = part[7].takeUnless { it == "-" }.orEmpty(),
                latencyMs = part[8].toLongOrNull(),
            )
        }
        mutable.value = next
    }
}
