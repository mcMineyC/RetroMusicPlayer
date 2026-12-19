package code.name.monkey.retromusic.sendspin

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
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

    private val attributionContext = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        context.createAttributionContext("sendspin")
    } else {
        context
    }

    private val nsd = attributionContext.applicationContext.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val wifi = attributionContext.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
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
        Log.d(TAG, "Starting Sendspin discovery")
        // Some devices drop multicast replies without a lock held.
        multicastLock = runCatching {
            wifi.createMulticastLock("sendspin-discovery").apply {
                setReferenceCounted(false)
                acquire()
            }
        }.getOrNull()
        val l = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) {
                Log.d(TAG, "Discovery started for $serviceType")
            }
            override fun onDiscoveryStopped(serviceType: String) {
                Log.d(TAG, "Discovery stopped for $serviceType")
            }

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.w(TAG, "Discovery failed to start: $errorCode")
                main.post { if (listener === this) listener = null }
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.w(TAG, "Discovery failed to stop: $errorCode")
            }

            override fun onServiceFound(info: NsdServiceInfo) {
                Log.d(TAG, "Service found: ${info.serviceName}")
                main.post {
                    pending.removeAll { it.serviceName == info.serviceName }
                    pending.addLast(info)
                    resolveNext()
                }
            }

            override fun onServiceLost(info: NsdServiceInfo) {
                Log.d(TAG, "Service lost: ${info.serviceName}")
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
        Log.d(TAG, "Stopping Sendspin discovery")
        listener?.let { runCatching { nsd.stopServiceDiscovery(it) } }
        listener = null
        pending.clear()
        // Keep resolved endpoints so routes don't vanish immediately when a scan stops.
        multicastLock?.let { runCatching { it.release() } }
        multicastLock = null
    }

    @Suppress("DEPRECATION") // resolveService is deprecated on API 34 but still works everywhere.
    private fun resolveNext() {
        if (resolving || listener == null) return
        val next = pending.removeFirstOrNull() ?: return
        resolving = true
        Log.d(TAG, "Resolving service: ${next.serviceName}")
        nsd.resolveService(next, object : NsdManager.ResolveListener {
            override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {
                Log.w(TAG, "Resolve failed for ${info.serviceName}: $errorCode")
                main.post {
                    resolving = false
                    if (errorCode == NsdManager.FAILURE_ALREADY_ACTIVE) {
                        Log.d(TAG, "Resolve failed with FAILURE_ALREADY_ACTIVE, re-queueing ${info.serviceName}")
                        pending.addLast(info)
                    }
                    resolveNext()
                }
            }

            override fun onServiceResolved(info: NsdServiceInfo) {
                Log.d(TAG, "Service resolved: ${info.serviceName}")
                main.post {
                    resolving = false
                    toEndpoint(info)?.let {
                        Log.d(TAG, "New endpoint: ${it.name} (${it.host}:${it.port})")
                        resolved[it.key] = it
                        publish()
                    } ?: Log.d(TAG, "Resolved info could not be converted to endpoint: $info")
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
        Log.d(TAG, "Publishing ${resolved.size} endpoints")
        _endpoints.value = resolved.values.toList()
    }

    companion object {
        private const val TAG = "SendspinDiscovery"
        const val SERVICE_TYPE = "_sendspin._tcp."

        fun keyFor(serviceName: String) = "mdns:$serviceName"
    }
}
