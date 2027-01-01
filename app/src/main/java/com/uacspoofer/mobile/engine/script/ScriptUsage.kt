package com.uacspoofer.mobile.engine.script

import android.content.Context
import android.os.SystemClock
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject

/**
 * calls: relay requests this phone sent today. counted is false until the core has reported a number.
 * accounts and perAccount are the user's own settings for the daily limit.
 */
data class ScriptQuota(
    val calls: Long = 0,
    val counted: Boolean = false,
    val accounts: Int = 1,
    val perAccount: Int = 20_000,
) {
    val limit: Long get() = accounts.toLong() * perAccount
    val percent: Float get() = if (limit > 0) calls * 100f / limit else 0f
}

/** Live speed and session totals of the Script tunnel. */
data class ScriptTraffic(
    val downPerSecond: Long = 0,
    val upPerSecond: Long = 0,
    val downTotal: Long = 0,
    val upTotal: Long = 0,
)

/** Daily count of Apps Script calls. Only this phone's calls are known, so it is an estimate. */
object ScriptUsage {
    val quota = MutableStateFlow(ScriptQuota())

    val traffic = MutableStateFlow(ScriptTraffic())
    private var sampledAt = 0L

    /** The tunnel's byte counters, sampled about once a second. */
    @Synchronized
    fun bytes(down: Long, up: Long) {
        val now = SystemClock.elapsedRealtime()
        val old = traffic.value
        val millis = now - sampledAt
        if (sampledAt != 0L && millis < 500) return
        traffic.value = ScriptTraffic(
            downPerSecond = if (sampledAt == 0L) 0 else (down - old.downTotal).coerceAtLeast(0) * 1_000 / millis,
            upPerSecond = if (sampledAt == 0L) 0 else (up - old.upTotal).coerceAtLeast(0) * 1_000 / millis,
            downTotal = down,
            upTotal = up,
        )
        sampledAt = now
    }

    /** The core's counter at the last sample; it starts from zero with every proxy. */
    private var lastTotal = 0L

    private fun prefs(context: Context) = context.getSharedPreferences("script_usage", Context.MODE_PRIVATE)

    // Google's daily quotas are counted here by the Pacific date.
    private fun today(): String = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        .apply { timeZone = TimeZone.getTimeZone("America/Los_Angeles") }
        .format(Date())

    @Synchronized
    fun refresh(context: Context) {
        val p = prefs(context)
        val same = p.getString("day", null) == today()
        quota.value = ScriptQuota(
            calls = if (same) p.getLong("calls", 0) else 0,
            counted = p.getBoolean("counted", false),
            accounts = p.getInt("accounts", 1),
            perAccount = p.getInt("perAccount", 20_000),
        )
    }

    @Synchronized
    fun setLimit(context: Context, accounts: Int, perAccount: Int) {
        prefs(context).edit()
            .putInt("accounts", accounts.coerceIn(1, 50))
            .putInt("perAccount", perAccount.coerceIn(100, 1_000_000))
            .apply()
        refresh(context)
    }

    /** Call when a new proxy starts. */
    @Synchronized
    fun newSession() {
        lastTotal = 0
        sampledAt = 0
        traffic.value = ScriptTraffic()
    }

    @Synchronized
    fun record(context: Context, statsJson: String) {
        val stats = runCatching { JSONObject(statsJson) }.getOrNull() ?: return
        val total = stats.optLong("relay_calls", -1).takeIf { it >= 0 }
            ?: stats.optLong("today_calls", -1).takeIf { it >= 0 }
            ?: return
        val added = (total - lastTotal).coerceAtLeast(0)
        lastTotal = total
        // Nothing new to write.
        if (added == 0L && quota.value.counted) return
        refresh(context)
        val calls = quota.value.calls + added
        prefs(context).edit()
            .putString("day", today())
            .putLong("calls", calls)
            .putBoolean("counted", true)
            .apply()
        quota.value = quota.value.copy(calls = calls, counted = true)
    }
}
