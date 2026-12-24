package com.serverus.core

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import java.net.Inet4Address
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow

data class Found(val name: String, val proto: Proto, val host: String, val port: Int)

/** 같은 네트워크에서 자기를 알리는 서버 찾기 (mDNS) */
fun discover(ctx: Context) = callbackFlow<List<Found>> {
    val m = ctx.getSystemService(NsdManager::class.java)
    val found = LinkedHashMap<String, Found>()
    val queue = ArrayDeque<Pair<NsdServiceInfo, Proto>>()
    var resolving = false
    fun next() {
        val (s, proto) = synchronized(queue) { if (resolving) return; (queue.removeFirstOrNull() ?: return).also { resolving = true } }
        fun end() { synchronized(queue) { resolving = false }; next() }
        @Suppress("DEPRECATION")
        runCatching { m.resolveService(s, object : NsdManager.ResolveListener {
            override fun onResolveFailed(i: NsdServiceInfo, e: Int) = end()
            override fun onServiceResolved(i: NsdServiceInfo) {
                val h = i.host
                // 이 기기 자신은 뺀다
                val mine = runCatching { java.net.NetworkInterface.getByInetAddress(h) != null }.getOrDefault(false)
                if (h is Inet4Address && !mine) synchronized(found) { found["${s.serviceName}$proto"] = Found(s.serviceName, proto, h.hostAddress!!, i.port); trySend(found.values.toList()) }
                end()
            }
        }) }.onFailure { end() }
    }
    val ls = mapOf("_smb._tcp" to Proto.SMB, "_webdav._tcp" to Proto.WEBDAV, "_webdavs._tcp" to Proto.WEBDAVS, "_sftp-ssh._tcp" to Proto.SFTP, "_ftp._tcp" to Proto.FTP).map { (t, proto) ->
        object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(x: String) {}
            override fun onDiscoveryStopped(x: String) {}
            override fun onStartDiscoveryFailed(x: String, e: Int) {}
            override fun onStopDiscoveryFailed(x: String, e: Int) {}
            override fun onServiceFound(s: NsdServiceInfo) { synchronized(queue) { queue.add(s to proto) }; next() }
            override fun onServiceLost(s: NsdServiceInfo) { synchronized(found) { found.remove("${s.serviceName}$proto"); trySend(found.values.toList()) } }
        }.also { l -> runCatching { m.discoverServices(t, NsdManager.PROTOCOL_DNS_SD, l) } }
    }
    awaitClose { ls.forEach { runCatching { m.stopServiceDiscovery(it) } } }
}
