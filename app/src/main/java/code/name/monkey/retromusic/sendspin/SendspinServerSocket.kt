package code.name.monkey.retromusic.sendspin

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.util.Log
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

/**
 * Client-initiated connections: listens for WebSocket upgrades on [SendspinStore.DEFAULT_PATH]
 * (port 8927, or any free port if taken) and advertises `_sendspin-server._tcp` so clients that
 * look for servers can connect. Each upgraded socket is handed to [onAccepted].
 */
class SendspinServerSocket(
    context: Context,
    private val onAccepted: (socket: Socket, transport: AcceptedSocketTransport) -> Unit,
) {
    private val attributionContext = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        context.createAttributionContext("sendspin")
    } else {
        context
    }

    private val nsd = attributionContext.applicationContext.getSystemService(Context.NSD_SERVICE) as NsdManager
    private var server: ServerSocket? = null
    private var registration: NsdManager.RegistrationListener? = null

    val isRunning: Boolean get() = server != null

    /** Starts listening and advertising as [name]. Call off the main thread. */
    @Synchronized
    fun start(name: String) {
        if (server != null) return
        Log.d(TAG, "Starting server socket: name=$name")
        val socket = try {
            ServerSocket().apply {
                reuseAddress = true
                try {
                    bind(InetSocketAddress(DEFAULT_PORT))
                    Log.d(TAG, "Bound to default port $DEFAULT_PORT")
                } catch (e: Exception) {
                    bind(InetSocketAddress(0))
                    Log.d(TAG, "Default port taken, bound to random port $localPort")
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Can't listen for Sendspin clients: ${e.message}")
            return
        }
        server = socket
        Thread({ acceptLoop(socket) }, "sendspin-accept").apply {
            isDaemon = true
            start()
        }
        advertise(name, socket.localPort)
    }

    @Synchronized
    fun stop() {
        Log.d(TAG, "Stopping server socket")
        registration?.let { runCatching { nsd.unregisterService(it) } }
        registration = null
        server?.let { runCatching { it.close() } }
        server = null
    }

    /** Re-advertises under a new name (the TXT `name` should match server/hello). */
    @Synchronized
    fun rename(name: String) {
        val socket = server ?: return
        Log.d(TAG, "Renaming server socket to $name")
        registration?.let { runCatching { nsd.unregisterService(it) } }
        registration = null
        advertise(name, socket.localPort)
    }

    private fun advertise(name: String, port: Int) {
        Log.d(TAG, "Advertising server via mDNS: name=$name, port=$port")
        val info = NsdServiceInfo().apply {
            serviceName = name.take(63)
            serviceType = SERVICE_TYPE
            setPort(port)
            setAttribute("path", SendspinStore.DEFAULT_PATH)
            setAttribute("name", name.take(64))
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(serviceInfo: NsdServiceInfo) {
                Log.d(TAG, "mDNS service registered: ${serviceInfo.serviceName}")
            }
            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                Log.w(TAG, "mDNS registration failed: $errorCode")
            }
            override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) {
                Log.d(TAG, "mDNS service unregistered: ${serviceInfo.serviceName}")
            }
            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {}
        }
        registration = listener
        runCatching { nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener) }
            .onFailure { Log.w(TAG, "registerService failed: ${it.message}") }
    }

    private fun acceptLoop(socket: ServerSocket) {
        while (!socket.isClosed) {
            val client = try {
                socket.accept()
            } catch (e: Exception) {
                break
            }
            Log.d(TAG, "Accepted raw socket from ${client.remoteSocketAddress}")
            Thread({
                try {
                    val transport = AcceptedSocketTransport.upgrade(client, SendspinStore.DEFAULT_PATH)
                    if (transport != null) {
                        Log.d(TAG, "WebSocket upgrade successful for ${client.remoteSocketAddress}")
                        onAccepted(client, transport)
                    } else {
                        Log.w(TAG, "WebSocket upgrade failed (wrong path?) for ${client.remoteSocketAddress}")
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Upgrade failed: ${e.message}")
                    runCatching { client.close() }
                }
            }, "sendspin-upgrade").apply {
                isDaemon = true
                start()
            }
        }
    }

    companion object {
        private const val TAG = "SendspinServerSocket"
        const val SERVICE_TYPE = "_sendspin-server._tcp."
        const val DEFAULT_PORT = 8927
    }
}
