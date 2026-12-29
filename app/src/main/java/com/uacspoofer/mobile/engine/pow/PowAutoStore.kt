package com.uacspoofer.mobile.engine.pow

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONObject

/** One route of the Automatic race. Every value comes from a native core event. */
data class PowLane(
    val id: String,
    val state: String = "waiting",
    val peer: String = "",
    val checked: Int = 0,
    val total: Int = 0,
    val ok: Int = 0,
    val ms: Long = 0,
    val failures: Int = 0,
)

object PowAutoStore {
    val IDS = listOf("h2_v4", "h2_v6", "h3_v4", "xhope", "wg_c6")

    private val mutable = MutableStateFlow<List<PowLane>>(emptyList())
    val lanes: StateFlow<List<PowLane>> = mutable.asStateFlow()

    fun clear() {
        mutable.value = emptyList()
    }

    fun onEvent(status: String, detail: String) {
        when (status) {
            "pow_auto_begin" -> mutable.value = IDS.map { PowLane(it) }
            "pow_xhope_begin" -> change("xhope") { it }
            "pow_auto_route" -> parse(detail)?.let { json ->
                change(json.optString("lane")) { lane ->
                    val next = json.optString("state").ifBlank { lane.state }
                    lane.copy(
                        state = next,
                        failures = lane.failures + if (next == "failed" && lane.state != "failed") 1 else 0,
                        peer = text(json, "peer").ifBlank { lane.peer },
                    )
                }
            }
            "pow_scan" -> parse(detail)?.let { json ->
                var best = 0L
                val results = json.optJSONArray("results")
                if (results != null) {
                    for (i in 0 until results.length()) {
                        val item = results.optJSONObject(i) ?: continue
                        val time = item.optLong("ms")
                        if (item.optString("result") == "ok" && time > 0 && (best == 0L || time < best)) best = time
                    }
                }
                change(json.optString("lane")) { lane ->
                    lane.copy(
                        state = if (lane.state == "waiting") "testing" else lane.state,
                        peer = if (lane.state == "waiting" || lane.state == "testing") {
                            text(json, "current").ifBlank { lane.peer }
                        } else lane.peer,
                        checked = json.optInt("checked", lane.checked),
                        total = json.optInt("total", lane.total),
                        ok = json.optInt("ok", lane.ok),
                        ms = if (best > 0 && (lane.ms == 0L || best < lane.ms)) best else lane.ms,
                    )
                }
            }
        }
    }

    private fun parse(detail: String) = runCatching { JSONObject(detail) }.getOrNull()

    private fun text(json: JSONObject, key: String) = if (json.isNull(key)) "" else json.optString(key)

    private fun change(id: String, transform: (PowLane) -> PowLane) {
        if (id !in IDS) return
        mutable.update { list ->
            val all = if (list.any { it.id == id }) list else (list + PowLane(id)).sortedBy { IDS.indexOf(it.id) }
            all.map { if (it.id == id) transform(it) else it }
        }
    }
}
