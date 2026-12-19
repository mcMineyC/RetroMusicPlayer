package code.name.monkey.retromusic.sendspin

import android.util.Base64
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

/** A WebSocket carrying one Sendspin connection, whichever side opened it. */
interface SendspinTransport {
    interface Callback {
        fun onOpen() {}
        fun onText(text: String)
        /** [receivedUs] is the server clock when the message's last byte arrived. */
        fun onBinary(bytes: ByteArray, receivedUs: Long)
        fun onClosed(failure: Boolean)
    }

    fun start(callback: Callback)
    fun sendText(text: String)
    fun sendBinary(bytes: ByteArray)
    fun close()
}

/** Server-initiated: Retro connects to the client with OkHttp (which sends no Origin header). */
class OkHttpTransport(private val http: OkHttpClient, private val url: String) : SendspinTransport {
    private var socket: WebSocket? = null

    override fun start(callback: SendspinTransport.Callback) {
        Log.d(TAG, "Starting OkHttp WebSocket to $url")
        socket = http.newWebSocket(Request.Builder().url(url).build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                Log.d(TAG, "WebSocket opened to $url")
                callback.onOpen()
            }
            override fun onMessage(webSocket: WebSocket, text: String) = callback.onText(text)
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                val received = SendspinConnection.nowUs()
                callback.onBinary(bytes.toByteArray(), received)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                Log.d(TAG, "WebSocket closing: $code $reason")
                webSocket.close(1000, null)
                callback.onClosed(failure = false)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                Log.w(TAG, "WebSocket failed: ${t.message}")
                callback.onClosed(failure = true)
            }
        })
    }

    override fun sendText(text: String) {
        socket?.send(text)
    }

    override fun sendBinary(bytes: ByteArray) {
        socket?.send(bytes.toByteString())
    }

    override fun close() {
        Log.d(TAG, "Closing WebSocket to $url")
        socket?.close(1000, null)
    }

    private companion object {
        const val TAG = "SendspinTransport"
    }
}

/**
 * Client-initiated: a socket accepted by [SendspinServerSocket], upgraded to a WebSocket here.
 * Minimal RFC 6455 server side: handshake, masked client frames, fragmentation, ping/pong, close.
 */
class AcceptedSocketTransport(
    private val socket: Socket,
    private val input: InputStream,
) : SendspinTransport {

    private val output: OutputStream = socket.getOutputStream()
    /** All frames go out here: callers include the main thread, where socket writes throw. */
    private val writer = Executors.newSingleThreadExecutor { r ->
        Thread(r, "sendspin-ws-out").apply { isDaemon = true }
    }
    @Volatile private var closed = false

    override fun start(callback: SendspinTransport.Callback) {
        Log.d(TAG, "Starting AcceptedSocketTransport for ${socket.remoteSocketAddress}")
        Thread({ readLoop(callback) }, "sendspin-ws-in").apply {
            isDaemon = true
            start()
        }
    }

    private fun readLoop(callback: SendspinTransport.Callback) {
        var failure = false
        try {
            callback.onOpen()
            var messageOpcode = -1
            val message = ByteArrayOutputStream()
            while (!closed) {
                val b0 = readByte()
                val b1 = readByte()
                val fin = b0 and 0x80 != 0
                val opcode = b0 and 0x0F
                val masked = b1 and 0x80 != 0
                var length = (b1 and 0x7F).toLong()
                if (length == 126L) length = ((readByte() shl 8) or readByte()).toLong()
                else if (length == 127L) {
                    length = 0
                    repeat(8) { length = (length shl 8) or readByte().toLong() }
                }
                if (!masked || length > MAX_MESSAGE) throw IllegalStateException("bad frame")
                val mask = ByteArray(4).also { readFully(it) }
                val payload = ByteArray(length.toInt()).also { readFully(it) }
                for (i in payload.indices) payload[i] = (payload[i].toInt() xor mask[i % 4].toInt()).toByte()
                when (opcode) {
                    0x8 -> {
                        Log.d(TAG, "Received close frame from ${socket.remoteSocketAddress}")
                        sendFrame(0x8, ByteArray(0))
                        break
                    }
                    0x9 -> sendFrame(0xA, payload)
                    0xA -> Unit
                    0x0, 0x1, 0x2 -> {
                        if (opcode != 0) {
                            if (messageOpcode != -1) throw IllegalStateException("interleaved message")
                            messageOpcode = opcode
                            message.reset()
                        } else if (messageOpcode == -1) {
                            throw IllegalStateException("stray continuation")
                        }
                        message.write(payload)
                        if (message.size() > MAX_MESSAGE) throw IllegalStateException("message too large")
                        if (fin) {
                            val received = SendspinConnection.nowUs()
                            val bytes = message.toByteArray()
                            if (messageOpcode == 0x1) callback.onText(String(bytes, Charsets.UTF_8))
                            else callback.onBinary(bytes, received)
                            messageOpcode = -1
                        }
                    }
                    else -> throw IllegalStateException("unknown opcode $opcode")
                }
            }
        } catch (e: Exception) {
            if (!closed) {
                failure = e !is EOFException
                Log.w(TAG, "Incoming connection ended: ${e.message}")
            }
        } finally {
            closed = true
            // Close after whatever is still queued (the close frame's echo).
            enqueue { runCatching { socket.close() } }
            writer.shutdown()
            callback.onClosed(failure)
        }
    }

    private fun readByte(): Int {
        val b = input.read()
        if (b < 0) throw EOFException()
        return b
    }

    private fun readFully(buffer: ByteArray) {
        var off = 0
        while (off < buffer.size) {
            val n = input.read(buffer, off, buffer.size - off)
            if (n < 0) throw EOFException()
            off += n
        }
    }

    private fun enqueue(task: () -> Unit) {
        try {
            writer.execute(task)
        } catch (e: RejectedExecutionException) {
            // Already closed.
        }
    }

    private fun sendFrame(opcode: Int, payload: ByteArray) = enqueue { writeFrame(opcode, payload) }

    private fun writeFrame(opcode: Int, payload: ByteArray) {
        if (socket.isClosed) return
        try {
            val header = ByteArrayOutputStream()
            header.write(0x80 or opcode)
            when {
                payload.size < 126 -> header.write(payload.size)
                payload.size < 65536 -> {
                    header.write(126)
                    header.write(payload.size shr 8)
                    header.write(payload.size and 0xFF)
                }
                else -> {
                    header.write(127)
                    for (i in 7 downTo 0) header.write(((payload.size.toLong() ushr (8 * i)) and 0xFF).toInt())
                }
            }
            output.write(header.toByteArray())
            output.write(payload)
            output.flush()
        } catch (e: Exception) {
            Log.w(TAG, "Write failed: ${e.message}")
            runCatching { socket.close() }
        }
    }

    override fun sendText(text: String) = sendFrame(0x1, text.toByteArray(Charsets.UTF_8))

    override fun sendBinary(bytes: ByteArray) = sendFrame(0x2, bytes)

    override fun close() {
        if (closed) return
        Log.d(TAG, "Closing AcceptedSocketTransport for ${socket.remoteSocketAddress}")
        closed = true
        sendFrame(0x8, byteArrayOf(0x03, 0xE8.toByte())) // 1000
        enqueue { runCatching { socket.close() } }
        writer.shutdown()
    }

    companion object {
        private const val TAG = "SendspinTransport"
        private const val MAX_MESSAGE = 1L shl 20
        private const val GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"

        /**
         * Reads the HTTP upgrade request and answers it. Returns the transport, or null after
         * answering with an error (wrong path, not a WebSocket upgrade).
         */
        fun upgrade(socket: Socket, path: String): AcceptedSocketTransport? {
            socket.soTimeout = 10_000
            val input = BufferedInputStream(socket.getInputStream())
            val requestLine = readLine(input) ?: return null
            val headers = HashMap<String, String>()
            while (true) {
                val line = readLine(input) ?: return null
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
            }
            val parts = requestLine.split(' ')
            val requestPath = parts.getOrNull(1)?.substringBefore('?')
            val key = headers["sec-websocket-key"]
            val out = socket.getOutputStream()
            if (parts.getOrNull(0) != "GET" || requestPath != path || key == null ||
                headers["upgrade"]?.equals("websocket", ignoreCase = true) != true
            ) {
                out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                out.flush()
                socket.close()
                return null
            }
            val accept = Base64.encodeToString(
                MessageDigest.getInstance("SHA-1").digest((key + GUID).toByteArray(Charsets.US_ASCII)),
                Base64.NO_WRAP,
            )
            out.write((
                "HTTP/1.1 101 Switching Protocols\r\n" +
                    "Upgrade: websocket\r\nConnection: Upgrade\r\n" +
                    "Sec-WebSocket-Accept: $accept\r\n\r\n"
                ).toByteArray(Charsets.US_ASCII))
            out.flush()
            // Ping/pong comes from the client; no read timeout once upgraded.
            socket.soTimeout = 0
            socket.tcpNoDelay = true
            return AcceptedSocketTransport(socket, input)
        }

        private fun readLine(input: InputStream): String? {
            val sb = StringBuilder()
            while (true) {
                val c = input.read()
                if (c < 0) return null
                if (c == '\n'.code) return sb.toString().trimEnd('\r')
                sb.append(c.toChar())
                if (sb.length > 8192) return null
            }
        }
    }
}
