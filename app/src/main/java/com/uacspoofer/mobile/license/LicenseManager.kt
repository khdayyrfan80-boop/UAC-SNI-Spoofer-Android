package com.uacspoofer.mobile.license
import android.content.Context
import com.uacspoofer.mobile.engine.EngineMode
import android.provider.Settings
import android.util.Base64
import androidx.compose.material3.*
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import com.uacspoofer.mobile.settings.AdvancedSettingsStore
import java.net.InetSocketAddress
import java.io.IOException
import java.math.BigInteger
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.X509EncodedKeySpec

object LicenseManager {
    private const val SERVER = "https://license.cladddlare.workers.dev"
    private const val PUBLIC_KEY = "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEc2MES4outrN1oHq6hxbvPI29kb4ljYutpxE5LueORhb1omaKtzCu633wCJaX8hHlq7/SD+mjIlWWJAd6jEansw=="
    private const val GRACE = 72 * 3600_000L // max offline time

    val prompt = mutableStateOf(false)
    val version = mutableStateOf(0) // bumps when the license changes
    var pending: (() -> Unit)? = null // engine switch waiting for a code

    private fun prefs(c: Context) = c.getSharedPreferences("license", Context.MODE_PRIVATE)
    private fun deviceId(c: Context) =
        Settings.Secure.getString(c.contentResolver, Settings.Secure.ANDROID_ID)

    private fun key(engine: EngineMode) = when (engine) {
        EngineMode.XRAY_CF -> "xray"
        EngineMode.UAC_POW -> "pow"
        EngineMode.UAC_DIRECT -> "direct"
        EngineMode.TOR_WEBTUNNEL -> "tor"
    }

    private fun fields(c: Context) = prefs(c).getString("data", null)?.split("|").orEmpty()

    private fun engines(c: Context) = fields(c).getOrNull(3)?.split(",") ?: listOf("xray", "pow", "direct")

    /** Text for the home screen, or null without a valid license. */
    fun status(c: Context): String? {
        if (!isAllowed(c)) return null
        val expires = fields(c).getOrNull(1)?.toLongOrNull() ?: return null
        val left = expires - System.currentTimeMillis()
        val time = if (left > 3000L * 86_400_000L) "Unlimited" else "${(left + 86_399_999L) / 86_400_000L} days left"
        val names = mapOf("xray" to "Xray", "pow" to "PoW", "direct" to "Direct")
        val list = engines(c).mapNotNull { names[it] }
        val which = if (list.size == 3) "All engines" else list.joinToString(" + ").ifEmpty { "Tor only" }
        return "$which · $time"
    }

    /** engine == null: is there any valid license. Tor is always free. */
    fun isAllowed(c: Context, engine: EngineMode? = null): Boolean {
        if (engine != null) {
            if (engine.isTor) return true
            return isAllowed(c) && key(engine) in engines(c)
        }
        val p = prefs(c)
        val data = p.getString("data", null) ?: return false
        val sig = p.getString("sig", null) ?: return false
        val now = System.currentTimeMillis()
        val seen = p.getLong("seen", 0)
        if (now < seen - 600_000) return false // clock moved back
        if (!valid(c, data, sig, now)) return false
        p.edit().putLong("seen", maxOf(now, seen)).apply()
        return true
    }

    private fun valid(c: Context, data: String, sig: String, now: Long): Boolean = try {
        val key = KeyFactory.getInstance("EC").generatePublic(
            X509EncodedKeySpec(Base64.decode(PUBLIC_KEY, Base64.DEFAULT)))
        val ok = Signature.getInstance("SHA256withECDSA").run {
            initVerify(key)
            update(data.toByteArray())
            verify(toDer(Base64.decode(sig, Base64.DEFAULT)))
        }
        val (device, expires, issued) = data.split("|") // 4th field: engines
        ok && device == deviceId(c) && now < expires.toLong() && now - issued.toLong() < GRACE
    } catch (e: Exception) {
        false
    }

    // WebCrypto gives r||s, Java expects DER
    private fun toDer(raw: ByteArray): ByteArray {
        fun int(b: ByteArray): ByteArray {
            val v = BigInteger(1, b).toByteArray()
            return byteArrayOf(2, v.size.toByte()) + v
        }
        val body = int(raw.copyOfRange(0, 32)) + int(raw.copyOfRange(32, 64))
        return byteArrayOf(0x30, body.size.toByte()) + body
    }

    // The app is excluded from its own VPN, so also try the local SOCKS proxies.
    private fun routes(c: Context): List<Proxy> =
        listOf(Proxy.NO_PROXY) + listOf(19_050, AdvancedSettingsStore(c).snapshot().socksPort).map {
            Proxy(Proxy.Type.SOCKS, InetSocketAddress.createUnresolved("127.0.0.1", it))
        }

    /** Returns null on success, otherwise an error message. */
    suspend fun activate(c: Context, code: String): String? = withContext(Dispatchers.IO) {
        for (proxy in routes(c)) {
            try {
                return@withContext request(c, code, proxy)
            } catch (e: IOException) {
                continue
            } catch (e: Exception) {
                return@withContext "Server error"
            }
        }
        "Cannot reach the server. Connect with Tor and try again."
    }

    private fun request(c: Context, code: String, proxy: Proxy): String? {
        val conn = URL("$SERVER/verify").openConnection(proxy) as HttpURLConnection
        conn.connectTimeout = 10_000
        conn.readTimeout = 10_000
        conn.requestMethod = "POST"
        conn.doOutput = true
        val body = JSONObject().put("code", code).put("device", deviceId(c)).toString()
        conn.outputStream.use { it.write(body.toByteArray()) }
        return when (conn.responseCode) {
            200 -> {
                val res = JSONObject(conn.inputStream.bufferedReader().readText())
                version.value++
                prefs(c).edit().putString("code", code)
                    .putString("data", res.getString("data"))
                    .putString("sig", res.getString("sig"))
                    .putLong("seen", System.currentTimeMillis()).apply()
                version.value++
                if (isAllowed(c)) null else "Check your phone date and time"
            }
            403 -> {
                if (code == prefs(c).getString("code", null)) {
                    prefs(c).edit().clear().apply()
                    version.value++
                }
                val reason = runCatching {
                    JSONObject(conn.errorStream.bufferedReader().readText()).getString("error")
                }.getOrDefault("")
                when (reason) {
                    "used" -> "This license has already been used"
                    "revoked" -> "This license has been revoked"
                    "expired" -> "This license has expired"
                    else -> "Wrong code"
                }
            }
            else -> "Server error"
        }
    }

    /** Re-checks the saved code so that revocation takes effect. */
    suspend fun refresh(c: Context) {
        prefs(c).getString("code", null)?.let { activate(c, it) }
    }
}

@Composable
fun LicenseDialog(context: Context, onDismiss: () -> Unit, onSuccess: () -> Unit) {
    var code by remember { mutableStateOf("") }
    var error by remember {
        mutableStateOf(
            if (LicenseManager.isAllowed(context)) "This engine is not in your license. Enter a new code to change it." else ""
        )
    }
    val scope = rememberCoroutineScope()
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("License code") },
        text = {
            Column {
                OutlinedTextField(value = code, onValueChange = { code = it }, singleLine = true)
                Text(error)
            }
        },
        confirmButton = {
            TextButton(onClick = {
                scope.launch {
                    val result = LicenseManager.activate(context, code.trim().uppercase())
                    if (result == null) onSuccess() else error = result
                }
            }) { Text("Activate") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}
