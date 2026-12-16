package code.name.monkey.retromusic.sendspin

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.net.Inet6Address

/**
 * Browses `_sendspin._tcp` for clients that wait for a server to connect. Resolves services one
 * at a time (the pre-API-34 resolver rejects concurrent requests) and publishes the endpoints.
 * All state changes happen on the main thread.
 */
class SendspinDiscovery(context: Context) {

    private val nsd = context.applicationContext.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
    private val main = Handler(Looper.getMainLooper())

    private val _endpoints = MutableStateFlow<List<SendspinEndpoint>>(emptyList())
    val endpoints: StateFlow<List<SendspinEndpoint>> = _endpoints.asStateFlow()

    private val resolved = LinkedHashMap<String, SendspinEndpoint>()
    private val pending = ArrayDeque<NsdServiceInfo>()
    private var resolving = false
    private var listener: NsdManager.DiscoveryListener? = null
    private var multicastLock: WifiManager.MulticastLock? = null

    val isRunning: Boolean get() = listener != null

    fun start() {
        if (listener != null) return
        // Some devices drop multicast replies without a lock held.
        multicastLock = runCatching {
            wifi.createMulticastLock("sendspin-discovery").apply {
                setReferenceCounted(false)
                acquire()
            }
        }.getOrNull()
        val l = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) {}
            override fun onDiscoveryStopped(serviceType: String) {}

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.w(TAG, "Discovery failed to start: $errorCode")
                main.post { if (listener === this) listener = null }
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}

            override fun onServiceFound(info: NsdServiceInfo) {
                main.post {
                    pending.removeAll { it.serviceName == info.serviceName }
                    pending.addLast(info)
                    resolveNext()
                }
            }

            override fun onServiceLost(info: NsdServiceInfo) {
                main.post {
                    pending.removeAll { it.serviceName == info.serviceName }
                    if (resolved.remove(keyFor(info.serviceName)) != null) publish()
                }
            }
        }
        listener = l
        try {
            nsd.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, l)
        } catch (e: Exception) {
            Log.w(TAG, "discoverServices failed", e)
            listener = null
        }
    }

    fun stop() {
        listener?.let { runCatching { nsd.stopServiceDiscovery(it) } }
        listener = null
        pending.clear()
        resolved.clear()
        publish()
        multicastLock?.let { runCatching { it.release() } }
        multicastLock = null
    }

    @Suppress("DEPRECATION") // resolveService is deprecated on API 34 but still works everywhere.
    private fun resolveNext() {
        if (resolving || listener == null) return
        val next = pending.removeFirstOrNull() ?: return
        resolving = true
        nsd.resolveService(next, object : NsdManager.ResolveListener {
            override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {
                main.post {
                    resolving = false
                    if (errorCode == NsdManager.FAILURE_ALREADY_ACTIVE) pending.addLast(info)
                    resolveNext()
                }
            }

            override fun onServiceResolved(info: NsdServiceInfo) {
                main.post {
                    resolving = false
                    toEndpoint(info)?.let {
                        resolved[it.key] = it
                        publish()
                    }
                    resolveNext()
                }
            }
        })
    }

    @Suppress("DEPRECATION") // NsdServiceInfo.host; getHostAddresses() needs API 34.
    private fun toEndpoint(info: NsdServiceInfo): SendspinEndpoint? {
        val address = info.host ?: return null
        if (address.isLoopbackAddress || address.isAnyLocalAddress) return null
        val txt = info.attributes
        val path = txt["path"]?.let { String(it, Charsets.UTF_8) } ?: return null
        // Only connect to a path-absolute path (RFC 3986).
        if (!path.startsWith("/") || path.startsWith("//")) return null
        val name = txt["name"]?.let { String(it, Charsets.UTF_8) }?.ifBlank { null } ?: info.serviceName
        var host = address.hostAddress ?: return null
        if (address is Inet6Address) host = host.substringBefore('%')
        return SendspinEndpoint(keyFor(info.serviceName), name, host, info.port, path)
    }

    private fun publish() {
        _endpoints.value = resolved.values.toList()
    }

    companion object {
        private const val TAG = "SendspinDiscovery"
        const val SERVICE_TYPE = "_sendspin._tcp."

        fun keyFor(serviceName: String) = "mdns:$serviceName"
    }
}
