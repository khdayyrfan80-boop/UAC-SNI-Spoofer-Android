package com.uacspoofer.mobile.profiles

import android.content.Context

/** Latest successful ping of every tested config. */
object ConfigHistory {
    private fun prefs(c: Context) = c.getSharedPreferences("config_history", Context.MODE_PRIVATE)

    fun record(c: Context, id: String, millis: Long) {
        if (millis > 0) prefs(c).edit().putString(id, "$millis|${System.currentTimeMillis()}").apply()
    }

    /** id -> (ping ms, tested at) */
    fun all(c: Context): Map<String, Pair<Long, Long>> = prefs(c).all.mapNotNull { (id, raw) ->
        val parts = (raw as? String)?.split("|") ?: return@mapNotNull null
        val millis = parts.getOrNull(0)?.toLongOrNull() ?: return@mapNotNull null
        val at = parts.getOrNull(1)?.toLongOrNull() ?: return@mapNotNull null
        id to (millis to at)
    }.toMap()
}
