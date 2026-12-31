package com.uacspoofer.mobile.vpn

import android.os.SystemClock
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** Who is using VPN share right now, counted from the proxy's own connections. */
object LanShareClients {
    class Client(val ip: String) {
        val active = AtomicInteger()
        val downloaded = AtomicLong()
        val uploaded = AtomicLong()
        @Volatile var lastSeen = SystemClock.elapsedRealtime()
        @Volatile var protocol = ""
    }

    private val clients = ConcurrentHashMap<String, Client>()

    fun open(ip: String, http: Boolean): Client = clients.getOrPut(ip) { Client(ip) }.also {
        it.active.incrementAndGet()
        it.protocol = if (http) "HTTP / PAC" else "SOCKS5"
        it.lastSeen = SystemClock.elapsedRealtime()
    }

    fun close(client: Client) {
        client.active.decrementAndGet()
        client.lastSeen = SystemClock.elapsedRealtime()
    }

    /** Devices with an open connection, or one in the last two minutes. */
    fun snapshot(): List<Client> {
        val now = SystemClock.elapsedRealtime()
        return clients.values
            .filter { it.active.get() > 0 || now - it.lastSeen < 120_000 }
            .sortedBy { it.ip }
    }

    fun clear() = clients.clear()
}
