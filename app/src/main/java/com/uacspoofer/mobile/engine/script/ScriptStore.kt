package com.uacspoofer.mobile.engine.script

import android.content.Context
import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject

val SCRIPT_SNI_POOL = listOf(
    "www.google.com", "mail.google.com", "drive.google.com", "docs.google.com",
    "calendar.google.com", "accounts.google.com", "scholar.google.com", "maps.google.com",
    "chat.google.com", "translate.google.com",
)

data class ScriptSettings(
    val ids: String = "",
    val authKey: String = "",
    val mode: String = "apps_script",
    val frontDomain: String = "www.google.com",
    val googleIp: String = "142.251.36.68",
    val sni: Set<String> = SCRIPT_SNI_POOL.toSet(),
    val customSni: String = "",
    val verifySsl: Boolean = true,
    val logLevel: String = "info",
    val parallelRelay: Int = 1,
    val forceHttp1: Boolean = false,
    val coalesceStepMs: Int = 10,
    val coalesceMaxMs: Int = 1000,
    val blockQuic: Boolean = true,
    val blockStun: Boolean = true,
    val upstreamSocks5: String = "",
    val passthroughHosts: String = "",
    val tunnelDoh: Boolean = true,
    val blockDoh: Boolean = true,
    val bypassDohHosts: String = "",
    val youtubeViaRelay: Boolean = false,
) {
    /** Accepts IDs or /exec URLs, separated by new lines, commas or spaces. */
    fun scriptIds(): List<String> = ids.split(Regex("[\\s,;،]+"))
        .map { raw -> Regex("/s/([^/?#]+)").find(raw)?.groupValues?.get(1) ?: raw.trim() }
        .filter { it.isNotEmpty() }
        .distinct()

    private fun list(text: String) =
        JSONArray(text.split(Regex("[\\s,;،]+")).filter { it.isNotBlank() }.distinct())

    fun configJson(httpPort: Int, socksPort: Int, onlyId: String? = null): String = JSONObject()
        .put("mode", mode)
        .put("listen_host", "127.0.0.1")
        .put("listen_port", httpPort)
        .put("socks5_port", socksPort)
        .put("script_ids", JSONArray(onlyId?.let { listOf(it) } ?: scriptIds()))
        .put("auth_key", authKey.trim())
        .put("front_domain", frontDomain.trim())
        .put("google_ip", googleIp.trim())
        .put("verify_ssl", verifySsl)
        .put("log_level", logLevel)
        .put("parallel_relay", parallelRelay)
        .put("force_http1", forceHttp1)
        .put("coalesce_step_ms", coalesceStepMs)
        .put("coalesce_max_ms", coalesceMaxMs)
        .put("block_quic", blockQuic)
        .put("block_stun", blockStun)
        .put("tunnel_doh", tunnelDoh)
        .put("block_doh", blockDoh)
        .put("youtube_via_relay", youtubeViaRelay)
        .put("fetch_ips_from_api", false)
        .put("max_ips_to_scan", 20)
        .apply {
            val hosts = JSONArray(sni.toList())
            list(customSni).let { extra -> for (i in 0 until extra.length()) hosts.put(extra.getString(i)) }
            if (hosts.length() > 0) put("sni_hosts", hosts)
            if (upstreamSocks5.isNotBlank()) put("upstream_socks5", upstreamSocks5.trim())
            if (passthroughHosts.isNotBlank()) put("passthrough_hosts", list(passthroughHosts))
            if (bypassDohHosts.isNotBlank()) put("bypass_doh_hosts", list(bypassDohHosts))
        }
        .toString()
}

object ScriptStore {
    private fun prefs(context: Context) = context.getSharedPreferences("script_engine", Context.MODE_PRIVATE)

    fun load(context: Context): ScriptSettings {
        val o = runCatching { JSONObject(prefs(context).getString("settings", "{}")!!) }.getOrDefault(JSONObject())
        val d = ScriptSettings()
        return ScriptSettings(
            ids = o.optString("ids", d.ids),
            authKey = o.optString("authKey", d.authKey),
            mode = o.optString("mode", d.mode),
            frontDomain = o.optString("frontDomain", d.frontDomain),
            googleIp = o.optString("googleIp", d.googleIp),
            sni = o.optJSONArray("sni")?.let { a -> (0 until a.length()).map(a::getString).toSet() } ?: d.sni,
            customSni = o.optString("customSni", d.customSni),
            verifySsl = o.optBoolean("verifySsl", d.verifySsl),
            logLevel = o.optString("logLevel", d.logLevel),
            parallelRelay = o.optInt("parallelRelay", d.parallelRelay),
            forceHttp1 = o.optBoolean("forceHttp1", d.forceHttp1),
            coalesceStepMs = o.optInt("coalesceStepMs", d.coalesceStepMs),
            coalesceMaxMs = o.optInt("coalesceMaxMs", d.coalesceMaxMs),
            blockQuic = o.optBoolean("blockQuic", d.blockQuic),
            blockStun = o.optBoolean("blockStun", d.blockStun),
            upstreamSocks5 = o.optString("upstreamSocks5", d.upstreamSocks5),
            passthroughHosts = o.optString("passthroughHosts", d.passthroughHosts),
            tunnelDoh = o.optBoolean("tunnelDoh", d.tunnelDoh),
            blockDoh = o.optBoolean("blockDoh", d.blockDoh),
            bypassDohHosts = o.optString("bypassDohHosts", d.bypassDohHosts),
            youtubeViaRelay = o.optBoolean("youtubeViaRelay", d.youtubeViaRelay),
        )
    }

    fun save(context: Context, s: ScriptSettings) {
        val o = JSONObject()
            .put("ids", s.ids).put("authKey", s.authKey).put("mode", s.mode)
            .put("frontDomain", s.frontDomain).put("googleIp", s.googleIp)
            .put("sni", JSONArray(s.sni.toList())).put("customSni", s.customSni)
            .put("verifySsl", s.verifySsl).put("logLevel", s.logLevel)
            .put("parallelRelay", s.parallelRelay).put("forceHttp1", s.forceHttp1)
            .put("coalesceStepMs", s.coalesceStepMs).put("coalesceMaxMs", s.coalesceMaxMs)
            .put("blockQuic", s.blockQuic).put("blockStun", s.blockStun)
            .put("upstreamSocks5", s.upstreamSocks5).put("passthroughHosts", s.passthroughHosts)
            .put("tunnelDoh", s.tunnelDoh).put("blockDoh", s.blockDoh)
            .put("bypassDohHosts", s.bypassDohHosts).put("youtubeViaRelay", s.youtubeViaRelay)
        prefs(context).edit().putString("settings", o.toString()).apply()
    }

    /**
     * SHA-256 of the offline code (letters and digits only, upper case). Only the hash is kept here;
     * the code is long and random, so it cannot be guessed from this. Change it to replace the code.
     */
    private const val CODE_HASH = "1d99bdcb696b7cb346ff296cbe1856b3052c6ade234b08bbba2fa96c5755863b"

    private fun expectedHash(@Suppress("UNUSED_PARAMETER") context: Context): String = CODE_HASH

    fun isUnlocked(context: Context): Boolean {
        val expected = expectedHash(context)
        return expected.isNotEmpty() && prefs(context).getString("unlock", null) == expected
    }

    /** True when the build workflow put a code hash into this APK. */
    fun hasOfflineCode(context: Context): Boolean = expectedHash(context).isNotEmpty()

    fun unlock(context: Context, code: String): Boolean {
        // Only letters and digits count, so dashes, spaces, letter case and the invisible direction
        // marks that come with copying from Persian text cannot break the match. build.yml does the same.
        val clean = code.uppercase().filter { it in 'A'..'Z' || it in '0'..'9' }
        val hash = MessageDigest.getInstance("SHA-256").digest(clean.toByteArray())
            .joinToString("") { "%02x".format(it) }
        if (hash != expectedHash(context)) return false
        prefs(context).edit().putString("unlock", hash).apply()
        return true
    }
}
