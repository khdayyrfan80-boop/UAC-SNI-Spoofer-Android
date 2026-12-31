package com.uacspoofer.mobile.vpn

import com.uacspoofer.mobile.settings.LanShareMode
import java.io.BufferedInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

internal class LanShareServer(
    listenPort: Int,
    private val upstreamHost: String,
    private val upstreamPort: Int,
    private val mode: LanShareMode,
    private val protect: ((Socket) -> Boolean)? = null,
) : AutoCloseable {
    private val gate = Any()
    private val sockets = mutableSetOf<Socket>()
    private var streams = 0
    @Volatile private var closed = false
    private val listener = ServerSocket().apply {
        reuseAddress = true
        try { bind(InetSocketAddress(InetAddress.getByName("0.0.0.0"), listenPort), 32) }
        catch (error: Exception) { close(); throw error }
    }
    private val acceptThread = Thread(::acceptLoop, "uac-lan-share").apply { isDaemon = true }
    val port: Int get() = listener.localPort
    val isRunning: Boolean get() = !closed && !listener.isClosed && acceptThread.isAlive
    internal val activeConnections: Int get() = synchronized(gate) { streams }

    fun start(): LanShareServer {
        try { acceptThread.start() } catch (error: Throwable) { close(); throw error }
        return this
    }

    override fun close() {
        val snapshot = synchronized(gate) {
            if (closed) return
            closed = true
            sockets.toList().also { sockets.clear() }
        }
        runCatching { listener.close() }
        LanShareClients.clear()
        snapshot.forEach { runCatching { it.close() } }
        if (Thread.currentThread() !== acceptThread) runCatching { acceptThread.join(400) }
    }

    private fun acceptLoop() {
        while (!closed && !listener.isClosed) {
            val client = try {
                listener.accept()
            } catch (_: IOException) {
                if (runCatching { Thread.sleep(100) }.isFailure) break
                continue
            }
            val admitted = synchronized(gate) {
                if (closed || streams >= LanSharePolicy.MAX_STREAMS ||
                    !LanSharePolicy.acceptClient(client.inetAddress?.hostAddress)) false
                else { streams++; sockets.add(client); true }
            }
            if (!admitted) { runCatching { client.close() }; continue }
            runCatching {
                Thread({ handle(client) }, "uac-lan-share-stream").apply { isDaemon = true }.start()
            }.onFailure { release(client, null); runCatching { client.close() } }
        }
        close()
    }

    private fun register(socket: Socket): Boolean = synchronized(gate) {
        if (closed) false else { sockets.add(socket); true }
    }

    private fun release(client: Socket, upstream: Socket?) = synchronized(gate) {
        sockets.remove(client)
        if (upstream != null) sockets.remove(upstream)
        streams--
    }

    private fun handle(client: Socket) {
        var upstream: Socket? = null
        var responseStarted = false
        var socksAccepted = false
        var isHttp = false
        var device: LanShareClients.Client? = null
        try {
            client.tcpNoDelay = true
            client.keepAlive = true
            client.soTimeout = HANDSHAKE_TIMEOUT_MS
            val input = BufferedInputStream(client.getInputStream())
            val output = client.getOutputStream()
            // SOCKS5 starts with byte 5; anything else is HTTP, so PAC clients work in either mode.
            input.mark(1)
            isHttp = input.read() != 5
            input.reset()
            if (isHttp && servePac(client, input, output)) return
            val address = client.inetAddress?.hostAddress
            if (address != null && !address.startsWith("127.")) device = LanShareClients.open(address, isHttp)
            val http = if (isHttp) LanHttpProtocol.read(input) else null
            val request = if (http != null) {
                LanShareSocks.request(http.host, http.port)
            } else {
                val bytes = LanShareSocks.readClient(input, output) ?: return
                socksAccepted = true
                if (bytes[1] != 1.toByte()) {
                    output.write(LanShareSocks.failure(7)); output.flush(); return
                }
                bytes
            }
            val remote = Socket()
            upstream = remote
            if (!register(remote)) return
            protect?.invoke(remote)
            remote.tcpNoDelay = true
            remote.keepAlive = true
            remote.connect(InetSocketAddress(upstreamHost, upstreamPort), HANDSHAKE_TIMEOUT_MS)
            remote.soTimeout = ANSWER_TIMEOUT_MS
            val upIn = BufferedInputStream(remote.getInputStream())
            val upOut = remote.getOutputStream()
            val reply = LanShareSocks.connect(upIn, upOut, request)
            if (http == null) {
                output.write(reply); output.flush(); responseStarted = true
                if (reply[1] != 0.toByte()) return
            } else {
                if (reply[1] != 0.toByte()) throw IOException("upstream refused target")
                if (http.tunnel) {
                    output.write(CONNECT_OK); output.flush(); responseStarted = true
                } else {
                    upOut.write(http.forwardedHead); upOut.flush(); responseStarted = true
                }
            }
            client.soTimeout = 0
            remote.soTimeout = 0
            val body = if (http != null && !http.tunnel) http.body(input) else input
            splice(client, remote, body, output, upIn, upOut, device)
        } catch (error: Exception) {
            if (!responseStarted) runCatching {
                if (isHttp) {
                    val status = (error as? LanHttpError)?.status ?: 502
                    val reason = (error as? LanHttpError)?.reason ?: "Bad Gateway"
                    client.getOutputStream().write("HTTP/1.1 $status $reason\r\nConnection: close\r\nContent-Length: 0\r\n\r\n".toByteArray(Charsets.US_ASCII))
                } else if (socksAccepted) client.getOutputStream().write(LanShareSocks.failure(1))
            }
        } catch (_: OutOfMemoryError) {
        } finally {
            device?.let(LanShareClients::close)
            release(client, upstream)
            runCatching { upstream?.close() }
            runCatching { client.close() }
        }
    }

    /** Answers GET /proxy.pac with a script that sends the client through this proxy. */
    private fun servePac(client: Socket, input: BufferedInputStream, output: OutputStream): Boolean {
        input.mark(4096)
        val line = StringBuilder()
        while (line.length < 2048) {
            val next = input.read()
            if (next < 0 || next == '\n'.code) break
            line.append(next.toChar())
        }
        input.reset()
        val parts = line.toString().trim().split(' ')
        if (parts.size < 2 || parts[0] != "GET") return false
        val path = parts[1].substringBefore('?')
        if (!path.endsWith("/proxy.pac") && !path.endsWith("/setup")) return false
        // The address the client reached us on: right for hotspot and Wi-Fi alike.
        val host = client.localAddress.hostAddress ?: return false
        // No DIRECT fallback: if sharing stops, clients must not silently bypass the VPN.
        val script = "function FindProxyForURL(url, host) {\n" +
            "  if (isPlainHostName(host)) return \"DIRECT\";\n" +
            "  return \"PROXY $host:${listener.localPort}\";\n}\n"
        val setup = path.endsWith("/setup")
        val body = if (setup) setupPage(host, listener.localPort) else script.toByteArray(Charsets.US_ASCII)
        val type = if (setup) "text/html; charset=utf-8" else "application/x-ns-proxy-autoconfig"
        output.write(
            ("HTTP/1.1 200 OK\r\nContent-Type: $type\r\n" +
                "Cache-Control: no-store\r\nConnection: close\r\nContent-Length: ${body.size}\r\n\r\n")
                .toByteArray(Charsets.US_ASCII),
        )
        output.write(body)
        output.flush()
        return true
    }

    /** Page opened by the QR code on the second phone: copy the PAC URL, or set up apps that ignore PAC. */
    private fun setupPage(host: String, port: Int): ByteArray {
        val pac = "http://$host:$port/proxy.pac"
        val v2ray = "socks://Og==@$host:$port#UAC-Share"
        return """<!doctype html><html lang="fa" dir="rtl"><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1"><title>UAC Share</title>
<style>body{font-family:sans-serif;background:#0b1220;color:#fff;padding:16px;line-height:1.8}
button,a.b{display:block;box-sizing:border-box;width:100%;padding:16px;margin:8px 0;border:0;border-radius:14px;
background:#2dd47f;color:#04130b;font-size:17px;font-weight:bold;text-align:center;text-decoration:none}
code{display:block;direction:ltr;word-break:break-all;background:#17233a;padding:10px;border-radius:10px}</style>
<h3>تلگرام</h3><a class="b" href="tg://socks?server=$host&port=$port">افزودن پروکسی به تلگرام</a>
<h3>همه‌ی برنامه‌ها (با v2rayNG)</h3><button onclick="c('v')">کپی لینک v2rayNG</button><code id="v">$v2ray</code>
<p>در v2rayNG: علامت + و بعد «وارد کردن از کلیپ‌بورد». در تنظیمات، Remote DNS را https://1.1.1.1/dns-query بگذارید.</p>
<h3>فقط مرورگر (PAC)</h3><button onclick="c('p')">کپی آدرس PAC</button><code id="p">$pac</code>
<p>وای‌فای ← تنظیمات شبکه ← Proxy ← Auto-config و آدرس را بچسبانید.</p>
<script>function c(i){var t=document.createElement('textarea');t.value=document.getElementById(i).textContent;
document.body.appendChild(t);t.select();var ok=document.execCommand('copy');t.remove();
alert(ok?'کپی شد':'کپی نشد، دستی کپی کنید')}</script></html>""".toByteArray(Charsets.UTF_8)
    }

    private fun splice(client: Socket, upstream: Socket, input: InputStream, output: OutputStream,
                       upIn: InputStream, upOut: OutputStream, device: LanShareClients.Client?) {
        val upload = Thread({
            runCatching { copy(input, upOut, device?.uploaded) }
            runCatching { upstream.shutdownOutput() }
        }, "uac-lan-share-up").apply { isDaemon = true }
        upload.start()
        runCatching { copy(upIn, output, device?.downloaded) }
        runCatching { client.shutdownOutput() }
        runCatching { upload.join(1_000) }
    }

    private fun copy(input: InputStream, output: OutputStream, counter: java.util.concurrent.atomic.AtomicLong?) {
        val buffer = ByteArray(32 * 1024)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) return
            if (count > 0) {
                output.write(buffer, 0, count)
                counter?.addAndGet(count.toLong())
            }
        }
    }

    companion object {
        private const val HANDSHAKE_TIMEOUT_MS = 8_000
        private const val ANSWER_TIMEOUT_MS = 45_000
        private val CONNECT_OK = "HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray(Charsets.US_ASCII)
    }
}

internal object LanShareSocks {
    fun failure(code: Int) = byteArrayOf(5, code.toByte(), 0, 1, 0, 0, 0, 0, 0, 0)

    fun readClient(input: InputStream, output: OutputStream): ByteArray? {
        val greeting = exact(input, 2)
        if (greeting[0] != 5.toByte()) throw IOException("SOCKS version")
        val methods = exact(input, greeting[1].toInt() and 255)
        val accepted = methods.any { it == 0.toByte() }
        output.write(byteArrayOf(5, if (accepted) 0 else 0xff.toByte())); output.flush()
        if (!accepted) return null
        val head = exact(input, 4)
        if (head[0] != 5.toByte() || head[2] != 0.toByte()) throw IOException("SOCKS request")
        return head + address(input, head[3].toInt() and 255)
    }

    fun request(host: String, port: Int): ByteArray {
        val address = if (host.contains(':')) {
            val bytes = InetAddress.getByName(host).address
            byteArrayOf(if (bytes.size == 16) 4 else 1) + bytes
        } else {
            val bytes = host.toByteArray(Charsets.US_ASCII)
            require(bytes.size in 1..255)
            byteArrayOf(3, bytes.size.toByte()) + bytes
        }
        return byteArrayOf(5, 1, 0) + address + byteArrayOf((port ushr 8).toByte(), port.toByte())
    }

    fun connect(input: InputStream, output: OutputStream, request: ByteArray): ByteArray {
        output.write(byteArrayOf(5, 1, 0)); output.flush()
        if (!exact(input, 2).contentEquals(byteArrayOf(5, 0))) throw IOException("upstream auth")
        output.write(request); output.flush()
        val head = exact(input, 4)
        if (head[0] != 5.toByte() || head[2] != 0.toByte()) throw IOException("upstream SOCKS reply")
        return head + address(input, head[3].toInt() and 255)
    }

    private fun address(input: InputStream, type: Int): ByteArray = when (type) {
        1 -> exact(input, 6)
        4 -> exact(input, 18)
        3 -> exact(input, 1).let { length ->
            val count = length[0].toInt() and 255
            if (count == 0) throw IOException("SOCKS domain length")
            length + exact(input, count + 2)
        }
        else -> throw IOException("SOCKS address type")
    }

    private fun exact(input: InputStream, count: Int): ByteArray {
        val bytes = ByteArray(count)
        var offset = 0
        while (offset < count) {
            val read = input.read(bytes, offset, count - offset)
            if (read < 0) throw EOFException("SOCKS EOF")
            offset += read
        }
        return bytes
    }
}
