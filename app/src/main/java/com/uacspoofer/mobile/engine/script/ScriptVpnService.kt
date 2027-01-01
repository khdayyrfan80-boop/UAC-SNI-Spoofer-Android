package com.uacspoofer.mobile.engine.script

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.therealaleph.mhrv.Native
import com.uacspoofer.mobile.R
import com.uacspoofer.mobile.engine.tor.TorTunRelayConfig
import com.uacspoofer.mobile.settings.TunBackend
import com.uacspoofer.mobile.ui.MainActivity
import com.uacspoofer.mobile.vpn.AppRoutingMode
import com.uacspoofer.mobile.vpn.AppRoutingPreferences
import com.uacspoofer.mobile.vpn.SocksTunRelay
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableStateFlow

enum class ScriptState { OFF, CONNECTING, ON, ERROR }

data class ScriptStatus(val state: ScriptState = ScriptState.OFF, val detail: String = "")

/** VPN of the Script engine. It is separate from UacVpnService, so the other engines are untouched. */
class ScriptVpnService : VpnService() {
    private val worker = Executors.newSingleThreadExecutor()
    private val relay = SocksTunRelay()
    private var tun: ParcelFileDescriptor? = null
    private var proxy = 0L
    private val sampler = Executors.newSingleThreadScheduledExecutor()

    @Synchronized
    private fun sampleUsage() {
        if (proxy == 0L) return
        runCatching { ScriptUsage.record(this, Native.statsJson(proxy)) }
        if (tun != null) {
            val stats = relay.stats()
            ScriptUsage.bytes(down = stats.rxBytes, up = stats.txBytes)
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        sampler.scheduleWithFixedDelay({ sampleUsage() }, 1, 1, TimeUnit.SECONDS)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action != ACTION_CONNECT) {
            shutdown()
            return START_NOT_STICKY
        }
        startInForeground()
        status.value = ScriptStatus(ScriptState.CONNECTING, "در حال اتصال…")
        worker.execute {
            try {
                connect()
                status.value = ScriptStatus(ScriptState.ON, "متصل")
            } catch (error: Throwable) {
                release()
                status.value = ScriptStatus(ScriptState.ERROR, error.message ?: "اتصال ناموفق بود")
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    @Synchronized
    private fun connect() {
        release()
        check(ScriptStore.isUnlocked(this)) { "برای اتصال لایسنس لازم است" }
        val settings = ScriptStore.load(this)
        Native.setDataDir(dataDir(this).absolutePath)
        val socksPort = freePort()
        ScriptUsage.newSession()
        proxy = Native.startProxy(settings.configJson(freePort(), socksPort))
        check(proxy != 0L) { "هسته روشن نشد. تنظیمات و لاگ را بررسی کن" }
        val builder = Builder()
            .setSession("UAC Script")
            .setMtu(MTU)
            .setBlocking(false)
            .addAddress(TUN_ADDRESS, 32)
            .addRoute("0.0.0.0", 0)
            .addDnsServer(TorTunRelayConfig.MAP_DNS)
        applyAppRouting(builder)
        val descriptor = checkNotNull(builder.establish()) { "مجوز VPN داده نشده" }
        tun = descriptor
        relay.start(this, TunBackend.HEV, descriptor, SocksTunRelay.Config(socksPort, MTU, udp = false)) {
            "script/hev.yml" to TorTunRelayConfig.yaml(mtu = MTU, socksPort = socksPort, tunIpv4 = TUN_ADDRESS)
        }
    }

    private fun applyAppRouting(builder: Builder) {
        val routing = AppRoutingPreferences.snapshot(this)
        val selected = routing.selectedPackages.filter { it != packageName }
        if (routing.mode == AppRoutingMode.VPN_ONLY_SELECTED && selected.isNotEmpty()) {
            selected.forEach { runCatching { builder.addAllowedApplication(it) } }
            return
        }
        // Our own sockets must stay outside the tunnel, otherwise the relay loops.
        builder.addDisallowedApplication(packageName)
        if (routing.mode == AppRoutingMode.BYPASS_SELECTED) {
            selected.forEach { runCatching { builder.addDisallowedApplication(it) } }
        }
    }

    @Synchronized
    private fun release() {
        runCatching { relay.stop() }
        runCatching { tun?.close() }
        tun = null
        // Count the last calls before the core goes away.
        sampleUsage()
        if (proxy != 0L) runCatching { Native.stopProxy(proxy) }
        proxy = 0L
    }

    private fun shutdown() {
        release()
        status.value = ScriptStatus()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onRevoke() {
        shutdown()
    }

    override fun onDestroy() {
        release()
        if (status.value.state != ScriptState.ERROR) status.value = ScriptStatus()
        if (instance === this) instance = null
        worker.shutdown()
        sampler.shutdown()
        super.onDestroy()
    }

    private fun startInForeground() {
        if (Build.VERSION.SDK_INT >= 26) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL, "Script engine", NotificationManager.IMPORTANCE_LOW),
            )
        }
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_vpn)
            .setContentTitle("UAC Script")
            .setContentText("موتور Script")
            .setContentIntent(open)
            .setOngoing(true)
            .build()
        val type = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
        ServiceCompat.startForeground(this, 4201, notification, type)
    }

    companion object {
        private const val ACTION_CONNECT = "com.uacspoofer.mobile.script.CONNECT"
        private const val ACTION_DISCONNECT = "com.uacspoofer.mobile.script.DISCONNECT"
        private const val CHANNEL = "script_engine"
        private const val TUN_ADDRESS = "198.18.0.1"
        private const val MTU = 1500

        val status = MutableStateFlow(ScriptStatus())

        @Volatile
        private var instance: ScriptVpnService? = null

        fun dataDir(context: Context): File = File(context.filesDir, "mhrv").apply { mkdirs() }

        fun connect(context: Context) = ContextCompat.startForegroundService(
            context, Intent(context, ScriptVpnService::class.java).setAction(ACTION_CONNECT),
        )

        fun disconnect(context: Context) {
            context.startService(Intent(context, ScriptVpnService::class.java).setAction(ACTION_DISCONNECT))
        }

        /** Called before another engine connects, so both never share the tunnel library. */
        fun stopForOtherEngine() {
            if (status.value.state != ScriptState.OFF) instance?.shutdown()
        }

        private fun freePort(): Int = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }

        /** Blocking. Starts a temporary proxy for one script and fetches a small page through it. */
        fun testScript(context: Context, settings: ScriptSettings, id: String): String {
            var handle = 0L
            return try {
                Native.setDataDir(dataDir(context).absolutePath)
                val httpPort = freePort()
                handle = Native.startProxy(settings.configJson(httpPort, freePort(), id))
                check(handle != 0L) { "هسته روشن نشد" }
                val started = System.currentTimeMillis()
                Socket().use { socket ->
                    socket.connect(InetSocketAddress("127.0.0.1", httpPort), 3_000)
                    socket.soTimeout = 30_000
                    socket.getOutputStream().write(
                        ("GET http://www.gstatic.com/generate_204 HTTP/1.1\r\n" +
                            "Host: www.gstatic.com\r\nConnection: close\r\n\r\n").toByteArray(),
                    )
                    val line = socket.getInputStream().bufferedReader().readLine().orEmpty()
                    if (" 204" in line) "✅ ${System.currentTimeMillis() - started}ms"
                    else "❌ ${line.ifEmpty { "بدون پاسخ" }}"
                }
            } catch (error: Throwable) {
                "❌ ${error.message ?: "خطا"}"
            } finally {
                if (handle != 0L) runCatching { Native.stopProxy(handle) }
            }
        }
    }
}
