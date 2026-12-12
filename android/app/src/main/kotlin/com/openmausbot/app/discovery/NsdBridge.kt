package com.openmausbot.app.discovery

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.concurrent.ConcurrentHashMap

data class DiscoveredMausServer(
    val name: String,
    val host: String,
    val port: Int,
)

class NsdBridge(context: Context) {
    private val nsdManager = context.getSystemService(NsdManager::class.java)
    private val found = ConcurrentHashMap<String, DiscoveredMausServer>()
    val servers = MutableStateFlow<List<DiscoveredMausServer>>(emptyList())

    private var discoveryListener: NsdManager.DiscoveryListener? = null

    fun startDiscovery() {
        val mgr = nsdManager ?: return
        if (discoveryListener != null) return
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {}
            override fun onServiceFound(service: NsdServiceInfo) {
                @Suppress("DEPRECATION")
                mgr.resolveService(service, object : NsdManager.ResolveListener {
                    override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {}
                    override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                        @Suppress("DEPRECATION")
                        val host = serviceInfo.host?.hostAddress ?: return
                        found[serviceInfo.serviceName] = DiscoveredMausServer(
                            name = serviceInfo.serviceName,
                            host = host,
                            port = serviceInfo.port,
                        )
                        servers.value = found.values.sortedBy { it.name }
                    }
                })
            }

            override fun onServiceLost(service: NsdServiceInfo) {
                found.remove(service.serviceName)
                servers.value = found.values.sortedBy { it.name }
            }

            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) { discoveryListener = null }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) { discoveryListener = null }
        }
        discoveryListener = listener
        runCatching { mgr.discoverServices("_openmausbot._tcp.", NsdManager.PROTOCOL_DNS_SD, listener) }
    }

    fun stopDiscovery() {
        val listener = discoveryListener ?: return
        discoveryListener = null
        runCatching { nsdManager?.stopServiceDiscovery(listener) }
    }
}
