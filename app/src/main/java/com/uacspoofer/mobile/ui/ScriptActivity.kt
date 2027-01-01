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
import android.os.Environment
import android.provider.MediaStore
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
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
import java.io.File
import java.net.InetAddress
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** True while the Script engine is the one selected on the home screen's engine rail. */
internal object ScriptSelection {
    var selected by mutableStateOf(ScriptVpnService.status.value.state != ScriptState.OFF)
}

@Composable
internal fun ScriptPanel() {
    CompositionLocalProvider(
        LocalLayoutDirection provides LayoutDirection.Rtl,
        LocalContentColor provides Color.White,
    ) {
        ScriptScreen()
    }
}

private val Accent = Color(0xFF5BB8FF)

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
    var editIds by remember { mutableStateOf(false) }
    var editKey by remember { mutableStateOf(false) }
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

    fun testAll() {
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
    }

    fun installCertificate() {
        scope.launch {
            val saved = withContext(Dispatchers.IO) { runCatching { saveCertificate(context) }.getOrNull() }
            if (saved == null) {
                message = "ساخت گواهی ناموفق بود"
            } else {
                message = "گواهی در $saved ذخیره شد.\nتنظیمات ← امنیت ← نصب گواهی CA ← همین فایل"
                runCatching { context.startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS)) }
            }
        }
    }

    val count = settings.scriptIds().size
    val ring = when (status.state) {
        ScriptState.ON -> Color(0xFF5EE6B0)
        ScriptState.ERROR -> Color(0xFFFF7B7B)
        else -> Accent
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 56.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text("موتور Script", fontSize = 22.sp, fontWeight = FontWeight.ExtraBold)
            val badge = if (unlocked) Color(0xFF5EE6B0) else Color(0xFFFFB074)
            Text(
                if (unlocked) "فعال" else "لایسنس لازم است",
                color = badge,
                fontSize = 12.sp,
                modifier = Modifier.padding(top = 6.dp).clip(CircleShape)
                    .border(1.dp, badge.copy(alpha = 0.5f), CircleShape)
                    .combinedClickable(onClick = {}, onLongClick = { if (!unlocked) codeDialog = true })
                    .padding(horizontal = 14.dp, vertical = 6.dp),
            )
        }

        Box(
            Modifier.padding(top = 20.dp).size(244.dp).border(2.dp, ring.copy(alpha = 0.35f), CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                Modifier.size(204.dp).clip(CircleShape).background(Color(0xFF101B29))
                    .border(4.dp, ring, CircleShape).clickable { toggle() },
                contentAlignment = Alignment.Center,
            ) {
                if (status.state == ScriptState.CONNECTING) {
                    CircularProgressIndicator(Modifier.size(180.dp), color = ring, strokeWidth = 3.dp)
                }
                Text(if (busy) "DISCONNECT" else "CONNECT", color = ring, fontSize = 20.sp, fontWeight = FontWeight.ExtraBold)
            }
        }
        Text(
            when (status.state) {
                ScriptState.ON -> "متصل"
                ScriptState.CONNECTING -> "در حال اتصال…"
                ScriptState.ERROR -> "اتصال ناموفق"
                ScriptState.OFF -> "قطع است"
            },
            color = ring,
            fontSize = 18.sp,
            fontWeight = FontWeight.SemiBold,
        )
        val detail = message.ifEmpty { if (status.state == ScriptState.ERROR) status.detail else "" }
        if (detail.isNotEmpty()) Text(detail, fontSize = 13.sp, textAlign = TextAlign.Center)

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Pill("تست", enabled = !testing && count > 0 && settings.authKey.isNotBlank()) { testAll() }
            Pill("SNI Pool") { sniOpen = true }
            Pill("تنظیمات") { advanced = true }
        }

        Column(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(22.dp)).background(Color(0xFF0E1825))
                .border(1.dp, Color(0xFF27425F), RoundedCornerShape(22.dp)).padding(horizontal = 16.dp),
        ) {
            InfoRow("Deployment ID", if (count == 0) "وارد کن" else "$count اسکریپت", !busy) { editIds = true }
            HorizontalDivider(color = Color(0xFF1C2C40))
            InfoRow("AUTH_KEY", if (settings.authKey.isBlank()) "وارد کن" else "••••••••", !busy) { editKey = true }
        }

        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { installCertificate() }) { Text("نصب گواهی", color = Accent, fontSize = 13.sp) }
            Spacer(Modifier.weight(1f))
            // Hidden entry: press and hold the faint dot.
            Box(
                Modifier.size(44.dp).combinedClickable(onClick = {}, onLongClick = { codeDialog = true }),
                contentAlignment = Alignment.Center,
            ) { Text("•", color = Color.White.copy(alpha = 0.35f)) }
        }
    }

    if (editIds) {
        EditDialog("Deployment ID (هر کدام در یک خط)", settings.ids, false, { editIds = false }) {
            update(settings.copy(ids = it))
        }
    }
    if (editKey) {
        EditDialog("AUTH_KEY", settings.authKey, true, { editKey = false }) { update(settings.copy(authKey = it)) }
    }

    if (sniOpen) {
        Sheet({ sniOpen = false }) {
            OutlinedButton(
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
    }

    if (advanced) {
        Sheet({ advanced = false }) {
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
                    if (wrong) Text(
                        if (ScriptStore.hasOfflineCode(context)) "کد با کد داخل این APK یکی نیست"
                        else "این APK کد آفلاین ندارد",
                    )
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
private fun Pill(text: String, enabled: Boolean = true, onClick: () -> Unit) {
    OutlinedButton(onClick = onClick, enabled = enabled, border = BorderStroke(1.dp, Color(0xFF27425F))) {
        Text(text, color = if (enabled) Color.White else Color.White.copy(alpha = 0.35f))
    }
}

@Composable
private fun InfoRow(label: String, value: String, enabled: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(enabled = enabled, onClick = onClick).padding(vertical = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, Modifier.weight(1f))
        Text("$value  ‹", color = Color(0xFF93A6BC), fontSize = 13.sp)
    }
}

@Composable
private fun EditDialog(title: String, initial: String, secret: Boolean, onClose: () -> Unit, onSave: (String) -> Unit) {
    var text by remember { mutableStateOf(initial) }
    var visible by remember { mutableStateOf(!secret) }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(title, fontSize = 16.sp) },
        text = {
            Column {
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    singleLine = secret,
                    minLines = if (secret) 1 else 3,
                    visualTransformation = if (visible) androidx.compose.ui.text.input.VisualTransformation.None
                    else androidx.compose.ui.text.input.PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth(),
                )
                if (secret) TextButton(onClick = { visible = !visible }) { Text(if (visible) "پنهان" else "نمایش") }
            }
        },
        confirmButton = { TextButton(onClick = { onSave(text); onClose() }) { Text("ذخیره") } },
        dismissButton = { TextButton(onClick = onClose) { Text("لغو") } },
    )
}

@Composable
private fun Sheet(onClose: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    ModalBottomSheet(onDismissRequest = onClose) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            content = content,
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
