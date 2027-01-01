@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.foundation.ExperimentalFoundationApi::class,
)

package com.uacspoofer.mobile.ui

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.therealaleph.mhrv.Native
import com.uacspoofer.mobile.core.ConnectionState
import com.uacspoofer.mobile.core.ConnectionStateStore
import com.uacspoofer.mobile.engine.script.*
import com.uacspoofer.mobile.ui.theme.UacSniSpooferTheme
import java.io.File
import java.net.InetAddress
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

class ScriptActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            UacSniSpooferTheme {
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                    Surface(Modifier.fillMaxSize(), color = Color(0xFF0B121B), contentColor = Color.White) {
                        ScriptScreen()
                    }
                }
            }
        }
    }
}

private val Accent = Color(0xFF8AB4FF)

@Composable
private fun ScriptScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var settings by remember { mutableStateOf(ScriptStore.load(context)) }
    var unlocked by remember { mutableStateOf(ScriptStore.isUnlocked(context)) }
    val status by ScriptVpnService.status.collectAsState()
    var message by remember { mutableStateOf("") }
    var codeDialog by remember { mutableStateOf(false) }
    var advanced by remember { mutableStateOf(false) }
    var sniOpen by remember { mutableStateOf(false) }
    var showKey by remember { mutableStateOf(false) }
    var testing by remember { mutableStateOf(false) }
    var sniResults by remember { mutableStateOf(mapOf<String, String>()) }
    var logs by remember { mutableStateOf("") }

    fun update(next: ScriptSettings) {
        settings = next
        ScriptStore.save(context, next)
    }

    val permission = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (it.resultCode == android.app.Activity.RESULT_OK) ScriptVpnService.connect(context)
    }
    val busy = status.state == ScriptState.ON || status.state == ScriptState.CONNECTING

    fun toggle() {
        if (busy) return ScriptVpnService.disconnect(context)
        val other = ConnectionStateStore.state.value
        message = when {
            !unlocked -> "برای اتصال لایسنس لازم است"
            settings.scriptIds().isEmpty() || settings.authKey.isBlank() -> "Deployment ID و رمز را وارد کن"
            other != ConnectionState.DISCONNECTED && other != ConnectionState.ERROR -> "اول موتور دیگر را قطع کن"
            else -> ""
        }
        if (message.isNotEmpty()) return
        val intent = VpnService.prepare(context)
        if (intent != null) permission.launch(intent) else ScriptVpnService.connect(context)
    }

    LaunchedEffect(busy) {
        while (busy) {
            val fresh = withContext(Dispatchers.IO) { runCatching { Native.drainLogs() }.getOrDefault("") }
            if (fresh.isNotBlank()) logs = (logs + "\n" + fresh).takeLast(3000)
            delay(1500)
        }
    }

    Box(Modifier.fillMaxSize().systemBarsPadding()) {
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text("موتور Script", fontSize = 22.sp, color = Accent)

            OutlinedTextField(
                value = settings.ids,
                onValueChange = { update(settings.copy(ids = it)) },
                label = { Text("Deployment ID (هر کدام در یک خط)") },
                minLines = 1,
                maxLines = 4,
                enabled = !busy,
                modifier = Modifier.fillMaxWidth(),
            )
            val count = settings.scriptIds().size
            if (count > 1) Text("$count اسکریپت شناسایی شد؛ خودکار بینشان جابه‌جا می‌شود", fontSize = 12.sp, color = Accent)
            OutlinedTextField(
                value = settings.authKey,
                onValueChange = { update(settings.copy(authKey = it)) },
                label = { Text("AUTH_KEY") },
                singleLine = true,
                enabled = !busy,
                visualTransformation = if (showKey) androidx.compose.ui.text.input.VisualTransformation.None
                else androidx.compose.ui.text.input.PasswordVisualTransformation(),
                trailingIcon = { TextButton(onClick = { showKey = !showKey }) { Text(if (showKey) "پنهان" else "نمایش") } },
                modifier = Modifier.fillMaxWidth(),
            )

            Spacer(Modifier.height(8.dp))
            Button(
                onClick = { toggle() },
                shape = androidx.compose.foundation.shape.CircleShape,
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (status.state == ScriptState.ON) Color(0xFF1F9D6A) else Color(0xFF1C4E8A),
                ),
                modifier = Modifier.size(150.dp),
            ) {
                Text(if (busy) "قطع" else if (unlocked) "اتصال" else "اتصال 🔒", fontSize = 20.sp)
            }
            val detail = message.ifEmpty { status.detail }
            if (detail.isNotEmpty()) Text(detail, fontSize = 13.sp)

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    enabled = !testing && count > 0 && settings.authKey.isNotBlank(),
                    onClick = {
                        testing = true
                        message = "در حال تست…"
                        scope.launch {
                            val snapshot = settings
                            val results = withContext(Dispatchers.IO) {
                                snapshot.scriptIds().mapIndexed { i, id ->
                                    "اسکریپت ${i + 1}: " + ScriptVpnService.testScript(context, snapshot, id)
                                }
                            }
                            message = results.joinToString("\n")
                            testing = false
                        }
                    },
                ) { Text("تست اسکریپت‌ها") }
                TextButton(onClick = { sniOpen = !sniOpen }) { Text("SNI Pool") }
                TextButton(onClick = { advanced = !advanced }) { Text("تنظیمات") }
            }

            if (sniOpen) {
                TextButton(
                    enabled = !testing,
                    onClick = {
                        testing = true
                        scope.launch {
                            (SCRIPT_SNI_POOL + settings.customSni.split(Regex("[\\s,]+")).filter { it.isNotBlank() })
                                .forEach { host ->
                                    sniResults = sniResults + (host to "…")
                                    val result = withContext(Dispatchers.IO) {
                                        runCatching {
                                            val o = JSONObject(Native.testSni(settings.googleIp, host))
                                            if (o.optBoolean("ok")) "✅ ${o.optInt("latencyMs")}ms" else "❌"
                                        }.getOrDefault("❌")
                                    }
                                    sniResults = sniResults + (host to result)
                                }
                            testing = false
                        }
                    },
                ) { Text("تست همه SNIها") }
                SCRIPT_SNI_POOL.forEach { host ->
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(
                            checked = host in settings.sni,
                            onCheckedChange = { on ->
                                update(settings.copy(sni = if (on) settings.sni + host else settings.sni - host))
                            },
                        )
                        Text(host, Modifier.weight(1f), fontSize = 13.sp)
                        Text(sniResults[host].orEmpty(), fontSize = 12.sp)
                    }
                }
                Field("SNI دلخواه", settings.customSni) { update(settings.copy(customSni = it)) }
                sniResults.filterKeys { it !in SCRIPT_SNI_POOL }.forEach { (h, r) -> Text("$h  $r", fontSize = 12.sp) }
            }

            if (advanced) {
                Text("تغییرات بعد از قطع و وصل اعمال می‌شوند", fontSize = 12.sp)
                Choice("حالت", listOf("apps_script" to "Apps Script", "full" to "Full (VPS)", "direct" to "Direct"), settings.mode) {
                    update(settings.copy(mode = it))
                }
                Field("Google IP", settings.googleIp) { update(settings.copy(googleIp = it)) }
                TextButton(onClick = {
                    scope.launch {
                        val ip = withContext(Dispatchers.IO) {
                            runCatching { InetAddress.getByName("www.google.com").hostAddress }.getOrNull()
                        }
                        if (ip != null) update(settings.copy(googleIp = ip)) else message = "IP گوگل پیدا نشد"
                    }
                }) { Text("پیدا کردن خودکار IP") }
                Field("Front domain", settings.frontDomain) { update(settings.copy(frontDomain = it)) }
                Choice("Parallel relay", (1..5).map { "$it" to "$it" }, "${settings.parallelRelay}") {
                    update(settings.copy(parallelRelay = it.toInt()))
                }
                Choice("Log level", listOf("warn", "info", "debug", "trace").map { it to it }, settings.logLevel) {
                    update(settings.copy(logLevel = it))
                }
                Field("Coalesce step (ms)", settings.coalesceStepMs.toString()) {
                    update(settings.copy(coalesceStepMs = it.toIntOrNull() ?: 0))
                }
                Field("Coalesce max (ms)", settings.coalesceMaxMs.toString()) {
                    update(settings.copy(coalesceMaxMs = it.toIntOrNull() ?: 0))
                }
                Field("Upstream SOCKS5", settings.upstreamSocks5) { update(settings.copy(upstreamSocks5 = it)) }
                Field("Passthrough hosts", settings.passthroughHosts) { update(settings.copy(passthroughHosts = it)) }
                Field("Bypass DoH hosts", settings.bypassDohHosts) { update(settings.copy(bypassDohHosts = it)) }
                Toggle("Verify SSL", settings.verifySsl) { update(settings.copy(verifySsl = it)) }
                Toggle("Force HTTP/1", settings.forceHttp1) { update(settings.copy(forceHttp1 = it)) }
                Toggle("Block QUIC", settings.blockQuic) { update(settings.copy(blockQuic = it)) }
                Toggle("Block STUN", settings.blockStun) { update(settings.copy(blockStun = it)) }
                Toggle("Tunnel DoH", settings.tunnelDoh) { update(settings.copy(tunnelDoh = it)) }
                Toggle("Block DoH", settings.blockDoh) { update(settings.copy(blockDoh = it)) }
                Toggle("YouTube via relay", settings.youtubeViaRelay) { update(settings.copy(youtubeViaRelay = it)) }
                if (logs.isNotBlank()) Text(logs.trim(), fontSize = 10.sp)
            }
            Spacer(Modifier.height(72.dp))
        }

        TextButton(
            onClick = {
                scope.launch {
                    val saved = withContext(Dispatchers.IO) { runCatching { saveCertificate(context) }.getOrNull() }
                    if (saved == null) {
                        message = "ساخت گواهی ناموفق بود"
                    } else {
                        message = "گواهی در $saved ذخیره شد.\nتنظیمات ← امنیت ← نصب گواهی CA ← همین فایل"
                        runCatching { context.startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS)) }
                    }
                }
            },
            modifier = Modifier.align(Alignment.BottomStart).padding(8.dp),
        ) { Text("نصب گواهی", fontSize = 12.sp) }

        // Hidden entry: press and hold the faint dot.
        Box(
            Modifier.align(Alignment.BottomEnd).padding(8.dp).size(44.dp)
                .combinedClickable(onClick = {}, onLongClick = { codeDialog = true }),
            contentAlignment = Alignment.Center,
        ) { Text("•", color = Color.White.copy(alpha = 0.18f)) }
    }

    if (codeDialog) {
        var code by remember { mutableStateOf("") }
        var wrong by remember { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = { codeDialog = false },
            title = { Text("کد") },
            text = {
                Column {
                    OutlinedTextField(code, { code = it; wrong = false }, singleLine = true)
                    if (wrong) Text("کد درست نیست")
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    if (ScriptStore.unlock(context, code)) {
                        unlocked = true
                        message = "باز شد ✅"
                        codeDialog = false
                    } else {
                        wrong = true
                    }
                }) { Text("تأیید") }
            },
        )
    }
}

@Composable
private fun Field(label: String, value: String, onChange: (String) -> Unit) {
    OutlinedTextField(value, onChange, label = { Text(label) }, modifier = Modifier.fillMaxWidth())
}

@Composable
private fun Toggle(label: String, value: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f))
        Switch(checked = value, onCheckedChange = onChange)
    }
}

@Composable
private fun Choice(label: String, options: List<Pair<String, String>>, selected: String, onSelect: (String) -> Unit) {
    Column(Modifier.fillMaxWidth()) {
        Text(label, fontSize = 12.sp)
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            options.forEach { (key, title) ->
                FilterChip(selected = key == selected, onClick = { onSelect(key) }, label = { Text(title) })
            }
        }
    }
}

private fun saveCertificate(context: Context): String {
    Native.setDataDir(ScriptVpnService.dataDir(context).absolutePath)
    val temp = File(context.cacheDir, "uac-script-ca.crt")
    check(Native.exportCa(temp.absolutePath))
    if (Build.VERSION.SDK_INT >= 29) {
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, "uac-script-ca.crt")
            put(MediaStore.Downloads.MIME_TYPE, "application/x-x509-ca-cert")
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
        }
        val uri = checkNotNull(context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values))
        checkNotNull(context.contentResolver.openOutputStream(uri)).use { out -> temp.inputStream().use { it.copyTo(out) } }
        return "پوشه Download"
    }
    val target = File(context.getExternalFilesDir(null), "uac-script-ca.crt")
    temp.copyTo(target, overwrite = true)
    return target.absolutePath
}
