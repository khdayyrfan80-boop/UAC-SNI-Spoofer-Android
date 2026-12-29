package com.uacspoofer.mobile.ui

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import java.io.File

private var installed = false

/** Saves Java crash traces so they can be copied on the next start. */
private fun install(context: Context) {
    if (installed) return
    installed = true
    val file = File(context.filesDir, "crash.txt")
    val previous = Thread.getDefaultUncaughtExceptionHandler()
    Thread.setDefaultUncaughtExceptionHandler { thread, error ->
        runCatching { file.writeText("Thread ${thread.name}\n${error.stackTraceToString().take(6_000)}") }
        previous?.uncaughtException(thread, error)
    }
}

private fun lastCrash(context: Context): String? {
    val prefs = context.getSharedPreferences("crash", Context.MODE_PRIVATE)
    val file = File(context.filesDir, "crash.txt")
    val report = StringBuilder()
    if (file.exists()) {
        report.append(file.readText()).append('\n')
        file.delete()
    }
    if (Build.VERSION.SDK_INT >= 30) {
        val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val exit = manager.getHistoricalProcessExitReasons(null, 0, 8).firstOrNull {
            it.reason == ApplicationExitInfo.REASON_CRASH ||
                it.reason == ApplicationExitInfo.REASON_CRASH_NATIVE ||
                it.reason == ApplicationExitInfo.REASON_ANR
        }
        if (exit != null && exit.timestamp > prefs.getLong("seen", 0)) {
            prefs.edit().putLong("seen", exit.timestamp).apply()
            report.append("reason=${exit.reason} status=${exit.status} ${exit.description}\n")
            runCatching {
                exit.traceInputStream?.use { input ->
                    val text = input.readBytes().toString(Charsets.ISO_8859_1)
                    Regex("[ -~]{6,}").findAll(text).map { it.value }
                        .filter { ".so" in it || "abort" in it.lowercase() || "panic" in it || "SIG" in it }
                        .distinct().take(40).forEach { report.append(it).append('\n') }
                }
            }
        }
    }
    return report.toString().ifBlank { null }
}

@Composable
internal fun CrashReportDialog() {
    val context = LocalContext.current.applicationContext
    var report by remember {
        install(context)
        mutableStateOf(runCatching { lastCrash(context) }.getOrNull())
    }
    val text = report ?: return
    AlertDialog(
        onDismissRequest = { report = null },
        title = { Text("The app closed unexpectedly") },
        text = { Text("Copy the report and send it for fixing.") },
        confirmButton = {
            TextButton(onClick = {
                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("crash", text))
                report = null
            }) { Text("Copy report") }
        },
        dismissButton = { TextButton(onClick = { report = null }) { Text("Close") } },
    )
}
