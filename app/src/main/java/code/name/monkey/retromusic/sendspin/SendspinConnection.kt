package code.name.monkey.retromusic.sendspin

import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.annotation.RequiresApi
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/** Where a Sendspin client is (or, for client-initiated connections, where it came from). */
data class SendspinEndpoint(
    /** Stable key for routes and settings: mDNS service, manual address, or incoming client. */
    val key: String,
    val name: String,
    val host: String,
    val port: Int,
    val path: String,
)

data class SendspinFormat(val codec: String, val channels: Int, val sampleRate: Int, val bitDepth: Int) {
    fun toJson(): JSONObject = JSONObject()
        .put("codec", codec).put("sample_rate", sampleRate).put("channels", channels).put("bit_depth", bitDepth)

    /** Bytes per frame of Retro's internal PCM (always 16-bit) in this rate/channel layout. */
    val pcmFrameBytes: Int get() = channels * 2

    companion object {
        fun fromJson(o: JSONObject?): SendspinFormat? {
            o ?: return null
            return SendspinFormat(
                o.optString("codec"),
                o.optInt("channels"),
                o.optInt("sample_rate"),
                o.optInt("bit_depth", 16),
            )
        }
    }
}

data class SendspinPlayerState(
    val volume: Int?,
    val muted: Boolean?,
    val outputDelayMs: Int,
    val requiredLeadTimeMs: Int,
    val minBufferMs: Int,
    val supportedCommands: Set<String>,
    val preferredFormat: SendspinFormat?,
)

/** The controller role's `server/state` object. */
data class SendspinControllerState(
    val supportedCommands: List<String>,
    val volume: Int,
    val muted: Boolean,
    /** 'off' | 'one' | 'all' */
    val repeat: String,
    val shuffle: Boolean,
    val seekMaxMs: Long?,
)

data class SendspinMetadata(
    val title: String?,
    val artist: String?,
    val albumArtist: String?,
    val album: String?,
    val year: Int,
    val track: Int,
    val positionMs: Long,
    val durationMs: Long,
    val playing: Boolean,
    /** What the artwork and color roles show; null keeps the current images. */
    val artwork: SendspinArtworkSource? = null,
)

/** One artwork channel as a client configured it (`client/state` artwork object). */
data class ArtworkChannel(
    /** 'album' | 'artist' | 'none' */
    val source: String,
    /** 'jpeg' | 'png' */
    val format: String,
    val width: Int,
    val height: Int,
) {
    val streamed: Boolean get() = source != "none"

    fun toJson(): JSONObject {
        val o = JSONObject().put("source", source)
        if (streamed) o.put("format", format).put("width", width).put("height", height)
        return o
    }

    companion object {
        val NONE = ArtworkChannel("none", "", 0, 0)

        /** Parses one channel; unusable entries (unknown format, absurd size) become 'none'. */
        fun fromJson(o: JSONObject?): ArtworkChannel {
            val source = o?.optString("source") ?: return NONE
            if (source != "album" && source != "artist") return NONE
            val format = o.optString("format")
            val width = o.optInt("width")
            val height = o.optInt("height")
            if (format != "jpeg" && format != "png" || width !in 1..MAX_SIDE || height !in 1..MAX_SIDE) return NONE
            return ArtworkChannel(source, format, width, height)
        }

        private const val MAX_SIDE = 4096
    }
}

/** A source client's input stream (`client-stream/start` source object). */
data class SourceFormat(val codec: String, val channels: Int, val sampleRate: Int, val bitDepth: Int, val codecHeader: ByteArray?)

/** Why a connection ended, for the UI and reconnect decisions. */
enum class SendspinCloseReason {
    NORMAL,
    NETWORK,
    HANDSHAKE_FAILED,
    /** The client does not admit unpaired servers; the user has to pair it first. */
    PAIRING_REQUIRED,
    /** We hold a pairing record the client no longer recognizes; pair again. */
    CREDENTIAL_MISMATCH,
    /** The client has no role this server can serve, or no audio format it can produce. */
    UNSUPPORTED,
    /** The client left for another server, or refused us under the multi-server rules. */
    ANOTHER_SERVER,
    UNAUTHORIZED,
    PAIRING_FAILED,
    /** The client doesn't offer the pairing method the user picked. */
    PAIRING_METHOD_UNSUPPORTED,
    CLIENT_GOODBYE,
}

/** How the user asked to pair. */
sealed interface PairingRequest {
    /** Pairing PSK flow with a version-0 `SP:0…` token (typed, pasted or scanned). */
    class Token(val token: PairingToken) : PairingRequest
    /** Static Pairing Code flow: the speaker's fixed 8-digit code, entered up front. */
    class StaticCode(val code: String) : PairingRequest
    /**
     * Dynamic Pairing Code flow: the speaker shows or speaks a code per attempt. With [preferQr]
     * the speaker is asked for a QR code (an `SP:1…` token) when it offers one.
     */
    class DynamicCode(val preferQr: Boolean) : PairingRequest
}

/** Pairing progress for the UI. Calls come on connection threads; they must not block. */
interface SendspinPairingListener {
    fun onPending(message: String?) {}
    /** Dynamic pairing: ask for the code ([qr]: scan the `SP:1` QR code instead of digits). */
    fun onCodeNeeded(retry: Boolean, qr: Boolean) {}
    fun onPaired() {}
    /** The attempt ended without pairing; the connection may stay open. */
    fun onFailed(reason: SendspinCloseReason) {}
}

/**
 * One Sendspin connection over a [SendspinTransport]: the Noise KKpsk2 handshake (the server is
 * always the initiator), hello/activate, clock sync replies, every role (player, metadata,
 * controller, artwork, visualizer, color, source), and pairing (token, static code, dynamic code
 * as digits or QR) with the in-band re-handshakes, on a fresh or an existing connection.
 *
 * Modes: a playback connection activates its roles right after `client/hello`; a pairing
 * connection ([pairingOnly]) pairs and closes; an idle connection (a client that connected to
 * us) holds empty activities until [activate] adopts it, and can be paired in place.
 *
 * Incoming messages arrive on the transport's reader thread and, like the public state-changing
 * calls, run under [stateLock]. Outgoing frames are serialized by [sendLock] so Noise nonces
 * follow wire order. Listener calls happen under [stateLock]; they must not block.
 */
class SendspinConnection(
    private val store: SendspinStore,
    private val scheduler: ScheduledExecutorService,
    endpoint: SendspinEndpoint,
    private val serverName: String,
    /** Set for a connection opened only to pair; it closes once pairing ends. */
    initialPairing: PairingRequest?,
    private val transport: SendspinTransport,
    /** True when the client opened the WebSocket (we can't reconnect to it). */
    val incoming: Boolean,
    private val listener: Listener,
    initialPairingListener: SendspinPairingListener? = null,
) {
    interface Listener {
        /** `client/hello` arrived; [clientId] and [clientName] are known. */
        fun onHello(connection: SendspinConnection) {}
        /** Activated, and the client reported the state its active roles need. */
        fun onReady(connection: SendspinConnection) {}
        fun onPlayerState(connection: SendspinConnection, state: SendspinPlayerState) {}
        fun onAvailabilityChanged(connection: SendspinConnection, available: Boolean) {}
        /** A validated controller command (`client/command` controller object). */
        fun onControllerCommand(connection: SendspinConnection, command: JSONObject) {}
        /** The artwork channel configuration changed after [onReady]. */
        fun onArtworkChannels(connection: SendspinConnection) {}
        /** The visualizer configuration changed after [onReady]. */
        fun onVisualizerConfig(connection: SendspinConnection) {}
        fun onSourceSignal(connection: SendspinConnection, present: Boolean) {}
        /** The source opened ([format]) or ended (null) its input stream. */
        fun onSourceStream(connection: SendspinConnection, format: SourceFormat?) {}
        /** Source audio; [data] is reused by the caller after return. */
        fun onSourceAudio(connection: SendspinConnection, timestampUs: Long, data: ByteArray, offset: Int, length: Int) {}
        /** Pairing promoted this connection to a paired session. */
        fun onPaired(connection: SendspinConnection) {}
        fun onClosed(connection: SendspinConnection, reason: SendspinCloseReason) {}
    }

    private enum class Phase { CONNECTING, AWAIT_HANDSHAKE, HELLO, ACTIVE, REHANDSHAKE, CLOSED }

    /** Why a re-handshake runs, and so what the activation after it declares. */
    private enum class Rehandshake { TO_PAIRING_PSK, TO_LONG_TERM }

    @Volatile var endpoint: SendspinEndpoint = endpoint
        private set

    @Volatile private var phase = Phase.CONNECTING
    private val sendLock = Any()
    private val stateLock = Any()

    @Volatile var clientId: String? = null
        private set
    @Volatile var clientName: String = endpoint.name
        private set

    private val pairingOnly = initialPairing != null
    private var pairing: PairingRequest? = initialPairing
    @Volatile private var pairingListener: SendspinPairingListener? = initialPairingListener

    private var suite = NoiseSuite.CHACHA_POLY
    private var handshake: NoiseInitiator? = null
    private var handshakePsk: ByteArray = SendspinPsk.SENTINEL
    private var handshakeCategory = CATEGORY_SENTINEL
    private var credentialMismatch = false
    private var sendCipher: NoiseCipherState? = null
    private var receiveCipher: NoiseCipherState? = null
    private var handshakeHash = ByteArray(0)
    private var rehandshakePurpose = Rehandshake.TO_LONG_TERM
    /** Application messages held back during a re-handshake, sent after the new activation. */
    private val deferred = ArrayList<Pair<Int, ByteArray>>()

    private var fragmentType = -1
    private var fragmentBuffer: ByteArrayOutputStream? = null

    // From client/hello.
    @Volatile var helloRoles: List<String> = emptyList()
        private set
    private var unpairedAccess = false
    private var pairMethods: JSONObject = JSONObject()

    @Volatile var playerState: SendspinPlayerState? = null
        private set
    @Volatile var available = false
        private set
    /** Formats from client/hello, in the client's priority order. */
    @Volatile var supportedFormats: List<SendspinFormat> = emptyList()
        private set
    @Volatile var bufferCapacity = DEFAULT_BUFFER_CAPACITY
        private set
    @Volatile private var visualizerCapacity = 0

    // Activation.
    @Volatile private var playbackDeclared = false
    @Volatile var playerActive = false
        private set
    @Volatile var metadataActive = false
        private set
    @Volatile var controllerActive = false
        private set
    @Volatile var artworkActive = false
        private set
    @Volatile var visualizerActive = false
        private set
    @Volatile var colorActive = false
        private set
    @Volatile var sourceActive = false
        private set
    private var readyReported = false
    private var readyFired = false
    @Volatile private var controllerCommands: Set<String> = emptySet()

    // Role state from client/state.
    @Volatile var artworkChannels: List<ArtworkChannel> = emptyList()
        private set
    @Volatile var visualizerConfig: VisualizerConfig? = null
        private set
    @Volatile var sourceSignal: Boolean? = null
        private set

    // Streams (server → client), guarded by sendLock.
    @Volatile var playerStreamActive = false
        private set
    @Volatile var visualizerStreamActive = false
        private set
    @Volatile var artworkStreamActive = false
        private set
    private var streamedArtwork: List<ArtworkChannel> = emptyList()
    private val visualizerSent = ArrayDeque<Pair<Long, Int>>()
    private var visualizerBuffered = 0

    // Artwork transfers (one in flight across channels), guarded by sendLock.
    private class ArtTransfer(val channel: Int, val data: ByteArray, var offset: Int)
    private var artInFlight: ArtTransfer? = null
    private val artQueue = LinkedHashMap<Int, Pair<Long, ByteArray>>()
    private var artPartScheduled = false

    // Source (client → server).
    private var sourceStartOutstanding = false
    @Volatile var sourceStreamOpen = false
        private set
    @Volatile private var sourceWanted = false

    // Pairing state.
    private var pairingIndex = 0
    private var round = 0
    private var cpace: CPaceInitiator? = null
    private var cpaceSid = ByteArray(0)
    private var nonceA: ByteArray? = null
    private var commitB: ByteArray? = null
    private var enteredCode: ByteArray? = null
    private var codeConfirmed = false
    private var pairingQr = false

    @Volatile var closeReason: SendspinCloseReason? = null
        private set

    private val isActive: Boolean get() = phase == Phase.ACTIVE

    /** Messages may be sent: now, or (during a re-handshake) once the new keys are in place. */
    private val isOpen: Boolean get() = phase == Phase.ACTIVE || phase == Phase.REHANDSHAKE

    /** Activated for playback with the player role: stream and command messages may be sent. */
    private val canControlPlayer: Boolean get() = isOpen && playerActive

    val isPlayerReady: Boolean get() = canControlPlayer && playerState != null && available

    /** Ready for a server-to-client stream of any role. */
    val isStreamable: Boolean get() = isOpen && readyFired && available && playbackDeclared

    /** Paired with us (long-term PSK session). */
    val isPaired: Boolean get() = handshakeCategory == CATEGORY_LONG_TERM && !credentialMismatch

    /** Whether the user may pair this connection now, and with which methods. */
    val offeredPairMethods: Set<String> get() = pairMethods.keys().asSequence().toSet()

    val isPairing: Boolean get() = pairing != null

    fun start() {
        Log.d(TAG, "Starting connection to ${endpoint.name} (${endpoint.host}:${endpoint.port})")
        transport.start(transportCallback)
        scheduler.schedule({
            if (phase != Phase.ACTIVE && phase != Phase.REHANDSHAKE && phase != Phase.CLOSED) {
                Log.w(TAG, "Handshake with ${endpoint.name} timed out in $phase")
                close(SendspinCloseReason.HANDSHAKE_FAILED)
            }
        }, HANDSHAKE_TIMEOUT_S, TimeUnit.SECONDS)
    }

    fun close(reason: SendspinCloseReason = SendspinCloseReason.NORMAL) {
        val pl: SendspinPairingListener?
        synchronized(stateLock) {
            if (phase == Phase.CLOSED) return
            Log.d(TAG, "Closing connection to $clientName: reason=$reason")
            phase = Phase.CLOSED
            closeReason = reason
            pl = if (pairing != null) pairingListener else null
            pairing = null
        }
        transport.close()
        pl?.onFailed(if (reason == SendspinCloseReason.NORMAL) SendspinCloseReason.PAIRING_FAILED else reason)
        listener.onClosed(this, reason)
    }

    // -------------------------------------------------------------------------------------
    // Outgoing
    // -------------------------------------------------------------------------------------

    private fun sendJson(type: String, payload: JSONObject) {
        val body = JSONObject().put("type", type).put("payload", payload).toString().toByteArray(Charsets.UTF_8)
        if (phase == Phase.REHANDSHAKE && type != "noise/handshake") {
            // Between Noise message 1 and the new server/activate only the handshake may go
            // out. A server/time reply is useless later; everything else waits for the new keys.
            if (type != "server/time") synchronized(sendLock) { deferred += 0 to body }
            return
        }
        sendBinary(0, body)
    }

    private fun sendBinary(id: Int, body: ByteArray) {
        if (body.size + 1 <= MAX_PLAINTEXT) {
            sendEncrypted(byteArrayOf(id.toByte()) + body)
            return
        }
        // Larger than one Noise message: fragment, holding the lock so nothing interleaves.
        synchronized(sendLock) {
            var offset = 0
            var first = true
            while (offset < body.size) {
                val room = MAX_PLAINTEXT - if (first) 3 else 2
                val end = minOf(body.size, offset + room)
                val last = end == body.size
                val flags = (if (first) 0x02 else 0) or (if (last) 0x01 else 0)
                val header = if (first) byteArrayOf(1, flags.toByte(), id.toByte()) else byteArrayOf(1, flags.toByte())
                sendEncrypted(header + body.copyOfRange(offset, end))
                offset = end
                first = false
            }
        }
    }

    private fun sendEncrypted(plaintext: ByteArray): Unit = synchronized(sendLock) {
        val cipher = sendCipher ?: return
        if (phase == Phase.CLOSED) return
        if (phase == Phase.REHANDSHAKE) {
            // Binary role data (audio, artwork, visualizer) waits for the new keys too.
            deferred += -1 to plaintext
            return
        }
        transport.sendBinary(cipher.encrypt(ByteArray(0), plaintext))
    }

    private fun flushDeferred(): Unit = synchronized(sendLock) {
        if (deferred.isNotEmpty()) Log.d(TAG, "Flushing ${deferred.size} deferred messages to $clientName")
        val pending = ArrayList(deferred)
        deferred.clear()
        for ((id, body) in pending) if (id == 0) sendBinary(0, body) else sendEncrypted(body)
    }

    /** server/time is stamped just before encryption, as the spec asks. */
    private fun sendTime(clientTransmitted: Long, serverReceived: Long): Unit = synchronized(sendLock) {
        val payload = JSONObject()
            .put("client_transmitted", clientTransmitted)
            .put("server_received", serverReceived)
            .put("server_transmitted", nowUs())
        sendJson("server/time", payload)
    }

    fun sendStreamStart(format: SendspinFormat, codecHeader: String?): Unit = synchronized(sendLock) {
        if (!canControlPlayer || !available) return
        Log.d(TAG, "Starting player stream to $clientName: $format")
        val player = format.toJson()
        codecHeader?.let { player.put("codec_header", it) }
        sendJson("stream/start", JSONObject().put("server_transmitted", nowUs()).put("player", player))
        playerStreamActive = true
    }

    /** Starts (or reconfigures in place) the visualizer stream with [config]. */
    fun sendVisualizerStreamStart(config: VisualizerConfig): Unit = synchronized(sendLock) {
        if (!visualizerActive || !isStreamable) return
        Log.d(TAG, "Starting visualizer stream to $clientName")
        val o = JSONObject().put("types", JSONArray(config.types.toList())).put("rate_max", config.rateMax)
        if ("spectrum" in config.types) {
            o.put("spectrum", JSONObject().put("n_disp_bins", config.bins).put("scale", config.scale)
                .put("f_min", config.fMin).put("f_max", config.fMax))
        }
        sendJson("stream/start", JSONObject().put("server_transmitted", nowUs()).put("visualizer", o))
        if (!visualizerStreamActive) resetVisualizerAccounting()
        visualizerStreamActive = true
    }

    /** Clears the player and visualizer buffers (seek, track jump). */
    fun sendStreamClear(): Unit = synchronized(sendLock) {
        if (!isOpen) return
        val roles = JSONArray()
        if (playerStreamActive) roles.put("player")
        if (visualizerStreamActive) roles.put("visualizer")
        if (roles.length() == 0) return
        Log.d(TAG, "Clearing streams for $clientName: $roles")
        sendJson("stream/clear", JSONObject().put("server_transmitted", nowUs()).put("roles", roles))
        if (visualizerStreamActive) resetVisualizerAccounting()
    }

    /** Ends the player and visualizer streams (pause, stop); artwork keeps showing. */
    fun sendStreamEnd(): Unit = synchronized(sendLock) {
        endStreams(player = true, visualizer = true, artwork = false)
    }

    /** Ends just the visualizer stream (its client left the timeline). */
    fun sendVisualizerStreamEnd(): Unit = synchronized(sendLock) {
        endStreams(player = false, visualizer = true, artwork = false)
    }

    private fun endStreams(player: Boolean, visualizer: Boolean, artwork: Boolean) {
        if (!isOpen) return
        val roles = JSONArray()
        if (player && playerStreamActive) roles.put("player")
        if (visualizer && visualizerStreamActive) roles.put("visualizer")
        if (artwork && artworkStreamActive) {
            cancelArtworkTransfer()
            roles.put("artwork")
        }
        if (roles.length() == 0) return
        Log.d(TAG, "Ending streams for $clientName: $roles")
        sendJson("stream/end", JSONObject().put("roles", roles))
        if (player) playerStreamActive = false
        if (visualizer) {
            visualizerStreamActive = false
            resetVisualizerAccounting()
        }
        if (artwork) {
            artworkStreamActive = false
            streamedArtwork = emptyList()
        }
    }

    /** Sends one player audio chunk; returns false if the connection can't take it. */
    fun sendAudio(timestampUs: Long, data: ByteArray, offset: Int, length: Int): Boolean = synchronized(sendLock) {
        if (!canControlPlayer || !playerStreamActive) return false
        val buffer = ByteBuffer.allocate(13 + length)
        buffer.put(4)
        buffer.putLong(timestampUs)
        val ahead = timestampUs - nowUs()
        buffer.putInt(if (ahead <= 0) 0 else if (ahead > 0xFFFFFFFFL) -1 else ahead.toInt())
        buffer.put(data, offset, length)
        sendEncrypted(buffer.array())
        true
    }

    /**
     * Sends one visualizer frame if it fits the client's `buffer_capacity` (counting messages
     * with future timestamps). Returns false when it was dropped.
     */
    fun sendVisualizer(type: Int, timestampUs: Long, data: ByteArray): Boolean = synchronized(sendLock) {
        if (!visualizerStreamActive || !isOpen) return false
        val now = nowUs()
        while (visualizerSent.isNotEmpty() && visualizerSent.first().first <= now) {
            visualizerBuffered -= visualizerSent.removeFirst().second
        }
        // Stale frames are dropped by the client anyway.
        if (timestampUs <= now) return false
        val size = 9 + data.size
        if (visualizerBuffered + size > visualizerCapacity) return false
        val buffer = ByteBuffer.allocate(size)
        buffer.put(type.toByte())
        buffer.putLong(timestampUs)
        buffer.put(data)
        sendEncrypted(buffer.array())
        visualizerSent.addLast(timestampUs to size)
        visualizerBuffered += size
        true
    }

    private fun resetVisualizerAccounting() {
        visualizerSent.clear()
        visualizerBuffered = 0
    }

    fun sendGroupUpdate(playing: Boolean) {
        if (!isOpen || !playbackDeclared) return
        sendJson("group/update", JSONObject()
            .put("playback_state", if (playing) "playing" else "stopped")
            .put("group_id", store.groupId)
            .put("group_name", truncate(serverName, 64)))
    }

    fun sendVolume(volume: Int) {
        if (!canControlPlayer || playerState?.supportedCommands?.contains("volume") != true) return
        sendJson("server/command", JSONObject().put("player",
            JSONObject().put("command", "volume").put("volume", volume.coerceIn(0, 100))))
    }

    fun sendMute(muted: Boolean) {
        if (!canControlPlayer || playerState?.supportedCommands?.contains("mute") != true) return
        sendJson("server/command", JSONObject().put("player",
            JSONObject().put("command", "mute").put("mute", muted)))
    }

    /** Sends the metadata role's state, if the client has it. */
    fun sendMetadata(metadata: SendspinMetadata) {
        if (!metadataActive || !isOpen) return
        val o = JSONObject().put("timestamp", nowUs())
        metadata.title?.takeIf { it.isNotBlank() }?.let { o.put("title", truncate(it, 255)) }
        metadata.artist?.takeIf { it.isNotBlank() }?.let { o.put("artist", truncate(it, 255)) }
        metadata.albumArtist?.takeIf { it.isNotBlank() }?.let { o.put("album_artist", truncate(it, 255)) }
        metadata.album?.takeIf { it.isNotBlank() }?.let { o.put("album", truncate(it, 255)) }
        if (metadata.year > 0) o.put("year", metadata.year)
        if (metadata.track > 0) o.put("track", metadata.track)
        o.put("progress", JSONObject()
            .put("track_progress", metadata.positionMs.coerceAtLeast(0))
            .put("track_duration", metadata.durationMs.coerceAtLeast(0))
            .put("playback_speed", if (metadata.playing) 1000 else 0))
        sendJson("server/state", JSONObject().put("metadata", o))
    }

    /** Sends the controller role's state, if the client has it. */
    fun sendControllerState(state: SendspinControllerState) {
        if (!controllerActive || !isOpen) return
        controllerCommands = state.supportedCommands.toSet()
        val o = JSONObject()
            .put("supported_commands", JSONArray(state.supportedCommands))
            .put("volume", state.volume.coerceIn(0, 100))
            .put("muted", state.muted)
            .put("repeat", state.repeat)
            .put("shuffle", state.shuffle)
        if ("seek" in state.supportedCommands && state.seekMaxMs != null) o.put("seek_max_ms", state.seekMaxMs)
        sendJson("server/state", JSONObject().put("controller", o))
    }

    /** Sends the color role's state (always with a present timestamp: it applies now). */
    fun sendColor(colors: SendspinColorState?) {
        if (!colorActive || !isOpen) return
        val o = colors?.toJson(nowUs()) ?: JSONObject().put("timestamp", nowUs())
        sendJson("server/state", JSONObject().put("color", o))
    }

    // -------------------------------------------------------------------------------------
    // Artwork
    // -------------------------------------------------------------------------------------

    /**
     * Starts the artwork stream, or updates it in place for the client's current channels.
     * Returns the channels whose image must be (re)sent, by index.
     */
    fun startArtworkStream(): List<Int> = synchronized(sendLock) {
        // The channels come in client/state; nothing streams before they arrived.
        if (!artworkActive || !isStreamable || artworkChannels.isEmpty()) return emptyList()
        val wanted = artworkChannels
        val previous = if (artworkStreamActive) streamedArtwork else emptyList()
        if (artworkStreamActive && wanted == previous) return emptyList()
        val changed = (0 until maxOf(wanted.size, previous.size)).filter {
            wanted.getOrElse(it) { ArtworkChannel.NONE } != previous.getOrElse(it) { ArtworkChannel.NONE }
        }
        artInFlight?.let { if (it.channel in changed) cancelArtworkTransfer() }
        changed.forEach { artQueue.remove(it) }
        if (artworkStreamActive) {
            // A channel switching to 'none' is cleared first, with a present timestamp.
            for (i in changed) {
                if (previous.getOrElse(i) { ArtworkChannel.NONE }.streamed && !wanted.getOrElse(i) { ArtworkChannel.NONE }.streamed) {
                    sendArtworkAnnounce(i, nowUs(), 0)
                }
            }
        }
        val last = wanted.indexOfLast { it.streamed }
        val channels = JSONArray()
        for (i in 0..last) channels.put(wanted[i].toJson())
        Log.d(TAG, "Starting artwork stream to $clientName: $last+1 channels")
        sendJson("stream/start", JSONObject().put("server_transmitted", nowUs())
            .put("artwork", JSONObject().put("channels", channels)))
        artworkStreamActive = true
        streamedArtwork = wanted
        val toSend = if (previous.isEmpty()) wanted.indices.toList() else changed
        toSend.filter { wanted.getOrElse(it) { ArtworkChannel.NONE }.streamed }
    }

    /**
     * Queues [image] (already encoded at the channel's exact size; empty clears the channel)
     * for display at [timestampUs]. Parts are paced so large images don't delay audio.
     */
    fun sendArtwork(channel: Int, timestampUs: Long, image: ByteArray): Unit = synchronized(sendLock) {
        if (!artworkStreamActive || !isOpen) return
        if (!streamedArtwork.getOrElse(channel) { ArtworkChannel.NONE }.streamed && image.isNotEmpty()) return
        val inFlight = artInFlight
        if (inFlight != null) {
            if (inFlight.channel == channel) {
                // Replace the transfer still in flight: cancel it first.
                cancelArtworkTransfer()
            } else {
                artQueue[channel] = timestampUs to image
                return
            }
        }
        beginArtworkTransfer(channel, timestampUs, image)
    }

    private fun beginArtworkTransfer(channel: Int, timestampUs: Long, image: ByteArray) {
        Log.d(TAG, "Starting artwork transfer for $clientName ch$channel: ${image.size} bytes")
        sendArtworkAnnounce(channel, timestampUs, image.size)
        if (image.isEmpty()) {
            nextQueuedArtwork()
            return
        }
        artInFlight = ArtTransfer(channel, image, 0)
        scheduleArtworkPart()
    }

    private fun sendArtworkAnnounce(channel: Int, timestampUs: Long, size: Int) {
        val b = ByteBuffer.allocate(14)
        b.put((ART_TYPE_BASE + channel).toByte())
        b.put(ART_FLAG_ANNOUNCE.toByte())
        b.putLong(timestampUs)
        b.putInt(size)
        sendEncrypted(b.array())
    }

    private fun cancelArtworkTransfer() {
        val t = artInFlight ?: return
        Log.d(TAG, "Cancelling artwork transfer for $clientName ch${t.channel}")
        artInFlight = null
        sendEncrypted(byteArrayOf((ART_TYPE_BASE + t.channel).toByte(), ART_FLAG_CANCEL.toByte()))
    }

    private fun scheduleArtworkPart() {
        if (artPartScheduled) return
        artPartScheduled = true
        scheduler.schedule({
            synchronized(sendLock) {
                artPartScheduled = false
                sendArtworkPart()
            }
        }, ART_PART_INTERVAL_MS, TimeUnit.MILLISECONDS)
    }

    private fun sendArtworkPart() {
        val t = artInFlight ?: return
        if (!artworkStreamActive || phase == Phase.CLOSED) {
            artInFlight = null
            return
        }
        val len = minOf(ART_PART_BYTES, t.data.size - t.offset)
        val part = ByteArray(2 + len)
        part[0] = (ART_TYPE_BASE + t.channel).toByte()
        part[1] = 0
        System.arraycopy(t.data, t.offset, part, 2, len)
        sendEncrypted(part)
        t.offset += len
        if (t.offset >= t.data.size) {
            artInFlight = null
            nextQueuedArtwork()
        } else {
            scheduleArtworkPart()
        }
    }

    private fun nextQueuedArtwork() {
        val next = artQueue.entries.firstOrNull() ?: return
        artQueue.remove(next.key)
        beginArtworkTransfer(next.key, next.value.first, next.value.second)
    }

    // -------------------------------------------------------------------------------------
    // Source
    // -------------------------------------------------------------------------------------

    /** Asks the source to stream to us. No effect while a start is pending or a stream is open. */
    fun startSource(): Unit = synchronized(stateLock) {
        sourceWanted = true
        if (!sourceActive || !isOpen || !playbackDeclared || sourceSignal == null || !available) return
        if (sourceStartOutstanding || sourceStreamOpen) return
        Log.d(TAG, "Asking $clientName to start source stream")
        sourceStartOutstanding = true
        sendJson("server/command", JSONObject().put("source", JSONObject().put("command", "start")))
    }

    fun stopSource(): Unit = synchronized(stateLock) {
        sourceWanted = false
        if (!sourceActive || !isOpen) return
        if (!sourceStartOutstanding && !sourceStreamOpen) return
        Log.d(TAG, "Asking $clientName to stop source stream")
        // In-flight answers to the earlier start stay valid until client-stream/end arrives.
        sendJson("server/command", JSONObject().put("source", JSONObject().put("command", "stop")))
    }

    // -------------------------------------------------------------------------------------
    // Public control
    // -------------------------------------------------------------------------------------

    /** Roles [activate] may turn on; null for all. A source-only connection sets `source@v1`. */
    @Volatile var roleFilter: Set<String>? = null

    private fun offers(role: String) = helloRoles.contains(role) && roleFilter.let { it == null || role in it }

    /**
     * Activates playback with every role this server implements that the client offers.
     * Called after `client/hello` for playback connections, or later to adopt an idle incoming
     * connection. Closes with the reason when the client can't be used.
     */
    fun activate(): Unit = synchronized(stateLock) {
        if (phase != Phase.ACTIVE && phase != Phase.HELLO) return
        if (playbackDeclared) return
        val id = clientId ?: return
        if (credentialMismatch && store.isPaired(id)) {
            // Must not declare playback while our record exists; the user has to re-pair.
            Log.w(TAG, "Refusing activation for $clientName: credential mismatch")
            activateEmpty()
            close(SendspinCloseReason.CREDENTIAL_MISMATCH)
            return
        }
        if (!isPaired && !unpairedAccess) {
            Log.w(TAG, "Refusing activation for $clientName: pairing required")
            activateEmpty()
            close(SendspinCloseReason.PAIRING_REQUIRED)
            return
        }
        val playerOffered = offers("player@v1")
        val player = playerOffered && supportedFormats.any { AudioEncoder.canProduce(it) }
        val roles = JSONArray()
        // A support object is required for player and visualizer; without it the role stays off.
        if (player) roles.put("player@v1")
        metadataActive = offers("metadata@v1")
        if (metadataActive) roles.put("metadata@v1")
        controllerActive = offers("controller@v1")
        if (controllerActive) roles.put("controller@v1")
        artworkActive = offers("artwork@v1")
        if (artworkActive) roles.put("artwork@v1")
        visualizerActive = offers("visualizer@v1") && visualizerCapacity > 0
        if (visualizerActive) roles.put("visualizer@v1")
        colorActive = offers("color@v1")
        if (colorActive) roles.put("color@v1")
        // Unpaired sources need explicit approval; playing to the device does not imply it.
        sourceActive = offers("source@v1") && (isPaired || store.isSourceApproved(id))
        if (sourceActive) roles.put("source@v1")
        if ((playerOffered && !player) || roles.length() == 0) {
            Log.w(TAG, "Refusing activation for $clientName: unsupported roles (offered=${helloRoles.filter { it.endsWith("@v1") }})")
            metadataActive = false; controllerActive = false; artworkActive = false
            visualizerActive = false; colorActive = false; sourceActive = false
            activateEmpty()
            close(SendspinCloseReason.UNSUPPORTED)
            return
        }
        // Selecting the device to play on is the operator action that approves unpaired access.
        if (!isPaired) store.setApproved(id, true)
        playerActive = player
        playbackDeclared = true
        readyReported = false
        readyFired = false
        phase = Phase.ACTIVE
        Log.d(TAG, "Activating playback for $clientName with roles: $roles")
        sendJson("server/activate", JSONObject()
            .put("activities", activities())
            .put("active_roles", roles))
        sendGroupUpdate(playing = false)
        if (colorActive) sendColor(null)
    }

    /**
     * Drops playback but keeps the connection (incoming connections can't be re-opened by us).
     * Ends the streams first, as the spec requires before removing roles.
     */
    fun deactivate(): Unit = synchronized(stateLock) {
        if (!isActive || !playbackDeclared) return
        Log.d(TAG, "Deactivating playback for $clientName")
        synchronized(sendLock) { endStreams(player = true, visualizer = true, artwork = true) }
        if (sourceStreamOpen || sourceStartOutstanding) stopSource()
        sendGroupUpdate(playing = false)
        playbackDeclared = false
        clearRoles()
        sendJson("server/activate", JSONObject().put("activities", activities()).put("active_roles", JSONArray()))
    }

    private fun clearRoles() {
        playerActive = false
        metadataActive = false
        controllerActive = false
        artworkActive = false
        visualizerActive = false
        colorActive = false
        sourceActive = false
        readyReported = false
        readyFired = false
        playerState = null
        sourceSignal = null
        sourceStreamOpen = false
        sourceStartOutstanding = false
    }

    private fun activities(): JSONArray = JSONArray().apply {
        if (playbackDeclared) put("playback")
        if (pairing != null && pairingIndex > 0) put("pairing")
    }

    /**
     * Pairs on this already-open connection (a client that connected to us, or one we're playing
     * to). Token pairing first re-handshakes to the pairing PSK; code pairing runs on a
     * Sentinel-keyed session. Returns false when it can't start here.
     */
    fun beginPairing(request: PairingRequest, ui: SendspinPairingListener): Boolean = synchronized(stateLock) {
        if (!isActive || pairing != null || clientId == null) return false
        Log.d(TAG, "Beginning pairing with $clientName: method=${request.javaClass.simpleName}")
        if (request is PairingRequest.Token) {
            if (!request.token.clientKey.contentEquals(B64Url.decode(clientId!!))) return false
            if (!offeredPairMethods.contains("pairing_psk")) return false
            // ['playback', 'pairing'] under the pairing PSK needs unpaired access.
            if (playbackDeclared && !unpairedAccess) return false
            pairing = request
            pairingListener = ui
            startRehandshake(request.token.pairingPsk, CATEGORY_PAIRING, Rehandshake.TO_PAIRING_PSK)
            return true
        }
        // A long-term session can't declare 'pairing'; the client is paired already.
        if (handshakeCategory == CATEGORY_LONG_TERM) {
            Log.d(TAG, "Already paired with $clientName")
            return false
        }
        pairing = request
        pairingListener = ui
        activatePairing()
        true
    }

    /** Dynamic pairing: the code the user read from the speaker (digits), or its `SP:1` token. */
    fun submitPairingCode(code: String): Unit = synchronized(stateLock) {
        if (pairing !is PairingRequest.DynamicCode || nonceA == null || !isActive) return
        Log.d(TAG, "Submitting pairing code for $clientName")
        val prs = if (pairingQr) {
            PairingToken.parseDynamicCode(code) ?: return
        } else {
            val digits = code.filter(Char::isDigit)
            if (digits.length != 6) return
            digits.toByteArray(Charsets.UTF_8)
        }
        enteredCode = prs
        startCpaceRound(prs)
    }

    /** The user cancelled pairing in the UI. */
    fun cancelPairing(): Unit = synchronized(stateLock) {
        if (pairing == null || phase == Phase.CLOSED) return
        Log.d(TAG, "User cancelled pairing with $clientName")
        if (isActive && pairingIndex > 0) sendJson("pair/abort", JSONObject().put("reason", "user_cancelled"))
        endPairing(SendspinCloseReason.PAIRING_FAILED)
    }

    /** Ends the pairing attempt without pairing; a pairing-only connection closes. */
    private fun endPairing(reason: SendspinCloseReason) {
        val pl = pairingListener
        pairing = null
        pairingListener = null
        resetPairingState()
        if (pairingOnly || phase != Phase.ACTIVE) {
            if (isActive) activateEmpty()
            closeQuietly(reason)
        } else {
            // Leave pairing, keeping whatever playback the connection had.
            sendJson("server/activate", JSONObject().put("activities", activities()))
        }
        pl?.onFailed(reason)
    }

    /** Closes without reporting a pairing failure (already reported). */
    private fun closeQuietly(reason: SendspinCloseReason) {
        synchronized(stateLock) {
            if (phase == Phase.CLOSED) return
            phase = Phase.CLOSED
            closeReason = reason
        }
        transport.close()
        listener.onClosed(this, reason)
    }

    private fun resetPairingState() {
        pairingIndex = 0
        round = 0
        cpace = null
        nonceA = null
        commitB = null
        enteredCode = null
        codeConfirmed = false
        pairingQr = false
    }

    private fun activateEmpty() {
        sendJson("server/activate", JSONObject().put("activities", JSONArray()).put("active_roles", JSONArray()))
    }

    // -------------------------------------------------------------------------------------
    // Incoming
    // -------------------------------------------------------------------------------------

    private val transportCallback = object : SendspinTransport.Callback {
        override fun onOpen() {
            if (phase == Phase.CONNECTING) phase = Phase.AWAIT_HANDSHAKE
        }

        override fun onText(text: String) {
            try {
                synchronized(stateLock) { onTextMessage(text) }
            } catch (e: Exception) {
                Log.w(TAG, "Bad handshake message from ${endpoint.name}: ${e.message}")
                close(SendspinCloseReason.HANDSHAKE_FAILED)
            }
        }

        override fun onBinary(bytes: ByteArray, receivedUs: Long) {
            try {
                synchronized(stateLock) { onBinaryMessage(bytes, receivedUs) }
            } catch (e: Exception) {
                // Protocol errors close the connection without a message.
                Log.w(TAG, "Protocol error from ${endpoint.name}: ${e.message}")
                close(if (pairing != null) SendspinCloseReason.PAIRING_FAILED else SendspinCloseReason.NETWORK)
            }
        }

        override fun onClosed(failure: Boolean) {
            close(closeReason ?: if (phase == Phase.ACTIVE) SendspinCloseReason.NETWORK else SendspinCloseReason.HANDSHAKE_FAILED)
        }
    }

    private fun onTextMessage(text: String) {
        val raw = text.toByteArray(Charsets.UTF_8)
        val message = JSONObject(text)
        val payload = message.optJSONObject("payload") ?: JSONObject()
        when (message.optString("type")) {
            "client/init" -> if (phase == Phase.AWAIT_HANDSHAKE && handshake == null) onClientInit(raw, payload)
            "noise/handshake" -> if (phase == Phase.AWAIT_HANDSHAKE && handshake != null) {
                onHandshakeMessage2(B64Url.decode(payload.getString("data")))
            }
            // Cleartext after switching to transport mode is a silent failure.
            else -> close(SendspinCloseReason.HANDSHAKE_FAILED)
        }
    }

    private fun onClientInit(raw: ByteArray, payload: JSONObject) {
        if (!payload.has("version") || payload.opt("version") !is Int) return initFailure("malformed")
        if (payload.getInt("version") != 1) return initFailure("unsupported_version")
        val chosen = NoiseSuite.fromWire(payload.optString("suite")) ?: return initFailure("unsupported_suite")
        val id = payload.optString("client_id")
        val key = runCatching { B64Url.decode(id) }.getOrNull()
        if (id.length != 43 || key == null || key.size != 32) return initFailure("malformed")
        suite = chosen
        clientId = id

        when (val request = pairing) {
            is PairingRequest.Token -> {
                // The token's key must match the client on this connection.
                if (!request.token.clientKey.contentEquals(key)) {
                    Log.w(TAG, "Pairing token is for a different device than ${endpoint.name}")
                    close(SendspinCloseReason.PAIRING_FAILED)
                    return
                }
                handshakePsk = request.token.pairingPsk
                handshakeCategory = CATEGORY_PAIRING
            }
            // Code-based pairing runs over a Sentinel-keyed connection.
            is PairingRequest.StaticCode, is PairingRequest.DynamicCode -> {
                handshakePsk = SendspinPsk.SENTINEL
                handshakeCategory = CATEGORY_SENTINEL
            }
            null -> {
                val lt = store.longTermPsk(id)
                handshakePsk = lt ?: SendspinPsk.SENTINEL
                handshakeCategory = if (lt != null) CATEGORY_LONG_TERM else CATEGORY_SENTINEL
            }
        }
        Log.d(TAG, "Initializing handshake with $id, category=$handshakeCategory")

        val serverInit = JSONObject().put("type", "server/init").put("payload",
            JSONObject().put("server_id", store.serverId).put("version", 1)).toString()
        val initiator = NoiseInitiator(suite, store.serverKey, key, raw + serverInit.toByteArray(Charsets.UTF_8))
        handshake = initiator
        val message1 = initiator.writeMessage1(msg1Payload())
        transport.sendText(serverInit)
        transport.sendText(JSONObject().put("type", "noise/handshake")
            .put("payload", JSONObject().put("data", B64Url.encode(message1))).toString())
    }

    private fun msg1Payload(): ByteArray = JSONObject()
        .put("psk_id", SendspinPsk.pskId(handshakePsk))
        .put("psk_category", handshakeCategory)
        .toString().toByteArray(Charsets.UTF_8)

    private fun initFailure(reason: String) {
        transport.sendText(JSONObject().put("type", "server/error")
            .put("payload", JSONObject().put("reason", reason)).toString())
        close(SendspinCloseReason.HANDSHAKE_FAILED)
    }

    /** Returns the result or null after closing silently. */
    private fun finishHandshake(initiator: NoiseInitiator, message2: ByteArray, allowFallback: Boolean): NoiseInitiator.Result? {
        var result = initiator.readMessage2(message2, handshakePsk)
        if (result == null && allowFallback && !handshakePsk.contentEquals(SendspinPsk.SENTINEL)) {
            // The client could not use the PSK we referenced: an authenticated credential mismatch.
            Log.d(TAG, "Handshake PSK rejected by ${endpoint.name}, falling back to Sentinel")
            result = initiator.readMessage2(message2, SendspinPsk.SENTINEL)
            if (result != null) credentialMismatch = true
        }
        val ok = result != null && runCatching {
            JSONObject(String(result.payload, Charsets.UTF_8))
        }.isSuccess
        if (!ok) {
            close(SendspinCloseReason.HANDSHAKE_FAILED)
            return null
        }
        return result
    }

    private fun onHandshakeMessage2(message2: ByteArray) {
        val result = finishHandshake(handshake ?: return, message2, allowFallback = true) ?: return
        synchronized(sendLock) {
            sendCipher = result.send
            receiveCipher = result.receive
            handshakeHash = result.handshakeHash
        }
        if (credentialMismatch && pairing is PairingRequest.Token) {
            // Fell back to the Sentinel: the token doesn't match this client's pairing PSK.
            Log.w(TAG, "Token pairing failed for ${endpoint.name}: credential mismatch")
            close(SendspinCloseReason.PAIRING_FAILED)
            return
        }
        Log.d(TAG, "Handshake complete for $clientName, category=$handshakeCategory, paired=$isPaired")
        phase = Phase.HELLO
        val hello = JSONObject().put("name", truncate(serverName, 64))
        java.util.Locale.getDefault().toLanguageTag().takeIf { it.isNotEmpty() && it != "und" }?.let {
            hello.put("languages", JSONArray().put(it))
        }
        hello.put("source@v1_support", JSONObject().put("supported_codecs", JSONArray().put("flac").put("pcm")))
        sendJson("server/hello", hello)
    }

    private fun onBinaryMessage(ciphertext: ByteArray, received: Long) {
        if (phase == Phase.AWAIT_HANDSHAKE || phase == Phase.CONNECTING) {
            close(SendspinCloseReason.HANDSHAKE_FAILED)
            return
        }
        if (phase == Phase.CLOSED) return
        val cipher = receiveCipher ?: return
        val plain = try {
            cipher.decrypt(ByteArray(0), ciphertext)
        } catch (e: Exception) {
            close(SendspinCloseReason.HANDSHAKE_FAILED)
            return
        }
        if (plain.isEmpty()) throw IllegalStateException("empty message")
        val id = plain[0].toInt() and 0xFF
        if (id == 1) return onFragment(plain, received)
        if (fragmentBuffer != null) throw IllegalStateException("message inside a fragment sequence")
        dispatch(id, plain, 1, received)
    }

    private fun onFragment(plain: ByteArray, received: Long) {
        if (plain.size < 2) throw IllegalStateException("fragment without flags")
        val flags = plain[1].toInt() and 0xFF
        if (flags and 0xFC != 0) throw IllegalStateException("reserved fragment flags")
        val first = flags and 0x02 != 0
        val last = flags and 0x01 != 0
        if (first) {
            if (fragmentBuffer != null) throw IllegalStateException("nested fragment")
            if (plain.size < 3) throw IllegalStateException("first fragment without type")
            fragmentType = plain[2].toInt() and 0xFF
            if (fragmentType == 1) throw IllegalStateException("fragment of fragments")
            fragmentBuffer = ByteArrayOutputStream().apply { write(plain, 3, plain.size - 3) }
        } else {
            val buffer = fragmentBuffer ?: throw IllegalStateException("stray fragment")
            buffer.write(plain, 2, plain.size - 2)
            if (buffer.size() > MAX_REASSEMBLY) throw IllegalStateException("fragmented message too large")
        }
        if (last) {
            val body = fragmentBuffer!!.toByteArray()
            fragmentBuffer = null
            dispatch(fragmentType, byteArrayOf(fragmentType.toByte()) + body, 1, received)
        }
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private fun dispatch(id: Int, data: ByteArray, offset: Int, received: Long) {
        if (id == SOURCE_AUDIO) return onSourceAudio(data, offset)
        if (id != 0) return // Other client→server binary types are unassigned or inactive.
        val message = JSONObject(String(data, offset, data.size - offset, Charsets.UTF_8))
        val type = message.getString("type")
        val payload = message.getJSONObject("payload")
        when (type) {
            "client/time" -> sendTime(payload.getLong("client_transmitted"), received)
            "client/hello" -> if (phase == Phase.HELLO) onClientHello(payload)
            "client/state" -> onClientState(payload)
            "client/command" -> onClientCommand(payload)
            "client/goodbye" -> onGoodbye(payload.optString("reason"))
            "client/leave" -> Unit // Single-device groups: nothing to leave.
            "client-stream/start" -> onSourceStreamStart(payload)
            "client-stream/end" -> onSourceStreamEnd(payload)
            "client/pair-pending" -> if (pairing != null) {
                pairingListener?.onPending(payload.optString("message").ifBlank { null }?.let { truncate(it, 200) })
            }
            "client/pair-init" -> if (pairing != null) onPairInit(payload)
            "client/pair-auth" -> if (pairing != null) onPairAuth(payload)
            "client/pair-retry" -> if (pairing != null) onPairRetry()
            "client/pair-confirm" -> if (pairing != null) onPairConfirm(payload)
            "client/pair-finalize" -> if (pairing != null) onPairFinalize(payload)
            "pair/abort" -> if (pairing != null) {
                Log.w(TAG, "$clientName aborted pairing: ${payload.optString("reason")}")
                endPairing(if (payload.optString("reason") == "method_not_supported") {
                    SendspinCloseReason.PAIRING_METHOD_UNSUPPORTED
                } else {
                    SendspinCloseReason.PAIRING_FAILED
                })
            }
            "noise/handshake" -> if (phase == Phase.REHANDSHAKE) onRehandshakeMessage2(payload)
            else -> Unit
        }
    }

    private fun onClientHello(payload: JSONObject) {
        clientName = payload.optString("name").ifBlank { endpoint.name }
        // Incoming connections get their device key from the client id ("incoming:" + id).
        if (incoming) endpoint = endpoint.copy(key = endpoint.key + clientId.orEmpty(), name = clientName)
        helloRoles = payload.optJSONArray("supported_roles").strings()
        unpairedAccess = payload.optJSONObject("unpaired_access")?.optBoolean("enabled") == true
        pairMethods = payload.optJSONObject("supported_pair_methods") ?: JSONObject()
        val support = payload.optJSONObject("player@v1_support")
        supportedFormats = support?.optJSONArray("supported_formats")?.let { array ->
            (0 until array.length()).mapNotNull { SendspinFormat.fromJson(array.optJSONObject(it)) }
        }.orEmpty()
        bufferCapacity = (support?.optInt("buffer_capacity", DEFAULT_BUFFER_CAPACITY) ?: DEFAULT_BUFFER_CAPACITY)
            .coerceAtLeast(MIN_BUFFER_CAPACITY)
        visualizerCapacity = payload.optJSONObject("visualizer@v1_support")?.optInt("buffer_capacity", 0)?.coerceAtLeast(0) ?: 0
        Log.d(TAG, "Client hello from $clientName: roles=$helloRoles, formats=${supportedFormats.size}")
        clientId?.let { store.rememberClient(it, clientName, endpoint.key, helloRoles) }
        listener.onHello(this)

        when {
            pairing != null -> activatePairing()
            incoming -> {
                // Hold the client idle until the user picks it.
                Log.d(TAG, "Holding incoming connection from $clientName idle")
                phase = Phase.ACTIVE
                activateEmpty()
            }
            else -> activate()
        }
    }

    private fun activatePairing() {
        val (method, format) = when (val request = pairing) {
            is PairingRequest.Token -> "pairing_psk" to null
            is PairingRequest.StaticCode -> "static_pairing_code" to null
            is PairingRequest.DynamicCode -> {
                val formats = pairMethods.optJSONObject("dynamic_pairing_code")?.optJSONArray("formats").strings()
                "dynamic_pairing_code" to when {
                    request.preferQr && "qr_code" in formats -> "qr_code"
                    "digits" in formats -> "digits"
                    "qr_code" in formats -> "qr_code"
                    else -> "digits"
                }
            }
            null -> return
        }
        Log.d(TAG, "Activating pairing for $clientName: method=$method, format=$format")
        val descriptor = pairMethods.optJSONObject(method)
        val formatOffered = format == null ||
            descriptor?.optJSONArray("formats").strings().contains(format)
        if (descriptor == null || !formatOffered) {
            Log.w(TAG, "$clientName does not offer $method ${format ?: ""}")
            if (pairingOnly || phase == Phase.HELLO) activateEmpty()
            endPairing(SendspinCloseReason.PAIRING_METHOD_UNSUPPORTED)
            return
        }
        pairingQr = format == "qr_code"
        pairingIndex++
        round = 0
        phase = Phase.ACTIVE
        val p = JSONObject().put("method", method)
        format?.let { p.put("format", it) }
        val activation = JSONObject().put("activities", activities()).put("pairing", p)
        // The first activation must carry active_roles; later ones persist them when omitted.
        if (!playbackDeclared) activation.put("active_roles", JSONArray())
        sendJson("server/activate", activation)
        // The spec asks servers to bound the wait for client/pair-init.
        val index = pairingIndex
        scheduler.schedule({
            synchronized(stateLock) {
                if (pairing != null && pairingIndex == index && round == 0 && cpace == null && nonceA == null) {
                    Log.w(TAG, "$clientName never started pairing")
                    cancelPairing()
                }
            }
        }, PAIR_INIT_TIMEOUT_S, TimeUnit.SECONDS)
    }

    private fun onClientState(payload: JSONObject) {
        if (!isActive) return
        val wasAvailable = available
        available = payload.optBoolean("available", available)
        if (!playbackDeclared) return
        val p = payload.optJSONObject("player")
        var playerChanged = false
        if (p != null && playerActive) {
            playerState = SendspinPlayerState(
                volume = if (p.has("volume")) p.optInt("volume") else null,
                muted = if (p.has("muted")) p.optBoolean("muted") else null,
                outputDelayMs = p.optInt("output_delay_ms").coerceIn(0, 5000),
                requiredLeadTimeMs = p.optInt("required_lead_time_ms").coerceAtLeast(0),
                minBufferMs = p.optInt("min_buffer_ms").coerceIn(0, 5000),
                supportedCommands = p.optJSONArray("supported_commands").strings().toSet(),
                preferredFormat = SendspinFormat.fromJson(p.optJSONObject("format")),
            )
            playerChanged = true
        }
        var artworkChanged = false
        payload.optJSONObject("artwork")?.takeIf { artworkActive }?.let { a ->
            val array = a.optJSONArray("channels")
            val channels = (0 until minOf(4, array?.length() ?: 0)).map { ArtworkChannel.fromJson(array!!.optJSONObject(it)) }
            if (channels != artworkChannels) {
                artworkChannels = channels
                artworkChanged = true
            }
        }
        var visualizerChanged = false
        payload.optJSONObject("visualizer")?.takeIf { visualizerActive }?.let { v ->
            val types = v.optJSONArray("types").strings().toSet()
            val spectrum = v.optJSONObject("spectrum")
            if ("spectrum" in types && spectrum == null) throw IllegalStateException("spectrum requested without its configuration")
            val config = VisualizerConfig(
                types = types,
                rateMax = v.optInt("rate_max", 30).coerceAtLeast(1),
                bins = spectrum?.optInt("n_disp_bins", 32) ?: 0,
                scale = spectrum?.optString("scale")?.takeIf { it in setOf("mel", "log", "lin") } ?: "mel",
                fMin = spectrum?.optInt("f_min", 20) ?: 20,
                fMax = spectrum?.optInt("f_max", 20_000) ?: 20_000,
            )
            if (config != visualizerConfig) {
                visualizerConfig = config
                visualizerChanged = true
            }
        }
        payload.optJSONObject("source")?.takeIf { sourceActive }?.let { s ->
            val present = s.optString("signal") == "present"
            val first = sourceSignal == null
            if (first || present != sourceSignal) {
                Log.d(TAG, "$clientName source signal changed: $present")
                sourceSignal = present
                if (readyFired) listener.onSourceSignal(this, present)
            }
            if (first && sourceWanted) startSource()
        }
        if (!readyReported) {
            // The player role needs its state object before anything can stream.
            if (playerActive && playerState == null) return
            readyReported = true
        }
        if (!readyFired) {
            // Clients report unavailable until their clock is synced; ready means both.
            if (!available) return
            Log.d(TAG, "Connection to $clientName is ready for roles")
            readyFired = true
            listener.onReady(this)
            if (sourceWanted) startSource()
            return
        }
        if (playerChanged) listener.onPlayerState(this, playerState!!)
        if (artworkChanged) listener.onArtworkChannels(this)
        if (visualizerChanged) listener.onVisualizerConfig(this)
        if (wasAvailable != available) {
            Log.d(TAG, "$clientName availability changed: $available")
            if (!available) {
                // A source that went unavailable stopped streaming (an implicit stop).
                sourceStartOutstanding = false
            } else if (sourceWanted) {
                // Becoming available again doesn't resume a source without a new start.
                startSource()
            }
            // On false the link stops playback, which ends the stream and reports 'stopped'.
            listener.onAvailabilityChanged(this, available)
        }
    }

    private fun onClientCommand(payload: JSONObject) {
        val c = payload.optJSONObject("controller") ?: return
        if (!controllerActive) return // Inactive role: ignore, don't validate.
        val command = c.optString("command")
        if (command !in controllerCommands) return
        Log.d(TAG, "Received command from $clientName: $command")
        listener.onControllerCommand(this, c)
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private fun onSourceStreamStart(payload: JSONObject) {
        val s = payload.optJSONObject("source") ?: return
        if (!sourceActive) return
        if (!sourceStreamOpen && !sourceStartOutstanding) throw IllegalStateException("unsolicited source stream")
        val codec = s.optString("codec")
        val header = s.optString("codec_header").ifEmpty { null }?.let {
            runCatching { java.util.Base64.getDecoder().decode(it) }.getOrNull()
                ?: throw IllegalStateException("bad codec_header")
        }
        val format = SourceFormat(codec, s.optInt("channels"), s.optInt("sample_rate"), s.optInt("bit_depth", 16), header)
        if (codec !in setOf("pcm", "flac") || format.channels !in 1..8 || format.sampleRate !in 8_000..384_000 ||
            (codec == "pcm" && format.bitDepth !in setOf(16, 24, 32)) || (codec == "flac" && header == null)
        ) {
            throw IllegalStateException("unsupported source format $format")
        }
        Log.d(TAG, "$clientName started source stream: $codec")
        sourceStartOutstanding = false
        sourceStreamOpen = true
        listener.onSourceStream(this, format)
    }

    private fun onSourceStreamEnd(payload: JSONObject) {
        val roles = payload.optJSONArray("roles")?.strings()
        if (roles != null && "source" !in roles) return
        Log.d(TAG, "$clientName ended source stream")
        // Also a decline when no stream was open.
        sourceStartOutstanding = false
        if (sourceStreamOpen) {
            sourceStreamOpen = false
            listener.onSourceStream(this, null)
        }
    }

    private fun onSourceAudio(data: ByteArray, offset: Int) {
        if (!sourceActive) return // Inactive role: discard.
        if (data.size - offset < 8) throw IllegalStateException("short source audio message")
        if (!sourceStreamOpen || !available) throw IllegalStateException("source audio without an open stream")
        if (!sourceWanted) return // Stopped; in-flight audio may be discarded.
        val ts = ByteBuffer.wrap(data, offset, 8).long
        listener.onSourceAudio(this, ts, data, offset + 8, data.size - offset - 8)
    }

    private fun onGoodbye(reason: String) {
        Log.i(TAG, "$clientName said goodbye: $reason")
        close(when (reason) {
            "another_server", "concurrent_attempt" -> SendspinCloseReason.ANOTHER_SERVER
            "pairing_required" -> SendspinCloseReason.PAIRING_REQUIRED
            "unauthorized" -> SendspinCloseReason.UNAUTHORIZED
            else -> SendspinCloseReason.CLIENT_GOODBYE
        })
    }

    // -------------------------------------------------------------------------------------
    // Pairing
    // -------------------------------------------------------------------------------------

    private fun requirePairing(): PairingRequest {
        val request = pairing
        if (request == null || pairingIndex == 0 || phase != Phase.ACTIVE) {
            throw IllegalStateException("pairing message out of sequence")
        }
        return request
    }

    private fun onPairInit(payload: JSONObject) {
        val request = requirePairing()
        val index = payload.getInt("pairing_index")
        if (index < pairingIndex) return // Leftover from a superseded pairing.
        if (index > pairingIndex) throw IllegalStateException("pairing_index from the future")
        Log.d(TAG, "Pairing init from $clientName: index=$index, round=$round")
        when (request) {
            is PairingRequest.Token -> Unit // client/pair-finalize follows at once.
            is PairingRequest.StaticCode -> {
                round = 1
                val code = request.code.toByteArray(Charsets.UTF_8)
                enteredCode = code
                startCpaceRound(code)
            }
            is PairingRequest.DynamicCode -> {
                val commit = B64Url.decode(payload.getString("commit_B"))
                if (commit.size != 32) throw IllegalStateException("bad commit_B")
                commitB = commit
                round = 1
                val nonce = ByteArray(32).also { SecureRandom().nextBytes(it) }
                nonceA = nonce
                sendJson("server/pair-init", JSONObject().put("nonce_A", B64Url.encode(nonce)))
                pairingListener?.onCodeNeeded(retry = false, qr = pairingQr)
            }
        }
    }

    private fun startCpaceRound(prs: ByteArray) {
        Log.d(TAG, "Starting CPace round for $clientName, round=$round")
        val sid = "sendspin-pair-pake-v1".toByteArray(Charsets.UTF_8) + handshakeHash +
            ByteBuffer.allocate(8).putInt(pairingIndex).putInt(round).array()
        cpaceSid = sid
        val run = CPaceInitiator(prs, sid)
        cpace = run
        sendJson("server/pair-auth", JSONObject().put("pake_msg_1", B64Url.encode(run.publicShare)))
    }

    private fun onPairAuth(payload: JSONObject) {
        requirePairing()
        Log.d(TAG, "Pairing auth from $clientName")
        val run = cpace ?: throw IllegalStateException("pair-auth before pair-auth was sent")
        val yb = B64Url.decode(payload.getString("pake_msg_2"))
        if (!run.receive(yb)) throw IllegalStateException("bad CPace share")
        sendJson("server/pair-confirm", JSONObject().put("server_kc", B64Url.encode(run.serverTag())))
    }

    private fun onPairRetry() {
        if (requirePairing() !is PairingRequest.DynamicCode) throw IllegalStateException("retry outside dynamic pairing")
        Log.d(TAG, "Pairing retry requested by $clientName, new round=${round + 1}")
        if (round >= MAX_ROUNDS) {
            Log.w(TAG, "Pairing failed: too many retries")
            sendJson("pair/abort", JSONObject().put("reason", "pairing_code_mismatch"))
            endPairing(SendspinCloseReason.PAIRING_FAILED)
            return
        }
        round++
        cpace = null
        sendJson("server/pair-init", JSONObject())
        pairingListener?.onCodeNeeded(retry = true, qr = pairingQr)
    }

    private fun onPairConfirm(payload: JSONObject) {
        val request = requirePairing()
        Log.d(TAG, "Pairing confirm from $clientName")
        val run = cpace ?: throw IllegalStateException("pair-confirm before CPace")
        val isk = run.isk ?: throw IllegalStateException("pair-confirm before pair-auth")
        if (!run.verifyClientTag(B64Url.decode(payload.getString("client_kc")))) {
            Log.w(TAG, "Pairing failed: client tag mismatch")
            sendJson("pair/abort", JSONObject().put("reason", "pairing_code_mismatch"))
            endPairing(SendspinCloseReason.PAIRING_FAILED)
            return
        }
        if (request is PairingRequest.DynamicCode) {
            // The opened commitment must match, and the code must be the one derived from it.
            val nonceB = unwrap("sendspin-pair-nonce-wrap-v1", isk, B64Url.decode(payload.getString("wrapped_nonce_B")))
            val commit = sha256("sendspin-pair-commit-v1".toByteArray(Charsets.UTF_8), nonceB)
            if (!MessageDigest.isEqual(commit, commitB)) throw IllegalStateException("commit_B mismatch")
            val digest = sha256("sendspin-pairing-code-derive-v1".toByteArray(Charsets.UTF_8), handshakeHash, nonceA!!, nonceB)
            val code = if (pairingQr) {
                digest.copyOf(PairingToken.QR_CODE_BYTES)
            } else {
                BigInteger(1, digest).mod(BigInteger.valueOf(1_000_000)).toString().padStart(6, '0')
                    .toByteArray(Charsets.UTF_8)
            }
            if (!MessageDigest.isEqual(code, enteredCode)) throw IllegalStateException("pairing code binding failed")
        }
        codeConfirmed = true
        Log.d(TAG, "Pairing code confirmed for $clientName")
    }

    private fun unwrap(label: String, isk: ByteArray, wrapped: ByteArray): ByteArray {
        if (wrapped.size != 48) throw IllegalStateException("bad wrapped value")
        val key = sha256(label.toByteArray(Charsets.UTF_8), cpaceSid, isk)
        return NoiseCipherState(suite, key).decrypt(ByteArray(0), wrapped)
    }

    private fun onPairFinalize(payload: JSONObject) {
        val request = requirePairing()
        Log.d(TAG, "Pairing finalize from $clientName")
        val psk = when (request) {
            is PairingRequest.Token -> B64Url.decode(payload.getString("long_term_psk"))
            else -> {
                if (!codeConfirmed) throw IllegalStateException("pair-finalize before confirmation")
                unwrap("sendspin-pair-psk-wrap-v1", cpace!!.isk!!, B64Url.decode(payload.getString("wrapped_psk")))
            }
        }
        if (psk.size != 32 || psk.contentEquals(SendspinPsk.SENTINEL) ||
            (request is PairingRequest.Token && psk.contentEquals(request.token.pairingPsk))
        ) {
            throw IllegalStateException("unusable long-term PSK")
        }
        Log.d(TAG, "Successfully paired with $clientName")
        store.setLongTermPsk(clientId!!, psk)
        sendJson("server/pair-finalize", JSONObject())
        startRehandshake(psk, CATEGORY_LONG_TERM, Rehandshake.TO_LONG_TERM)
    }

    /** In-band re-handshake to [psk] (category [category]) under the current keys. */
    private fun startRehandshake(psk: ByteArray, category: String, purpose: Rehandshake) {
        Log.d(TAG, "Starting re-handshake with $clientName, category=$category, purpose=$purpose")
        val key = B64Url.decode(clientId!!)
        val initiator = NoiseInitiator(suite, store.serverKey, key, handshakeHash)
        handshake = initiator
        handshakePsk = psk
        handshakeCategory = category
        credentialMismatch = false
        rehandshakePurpose = purpose
        val message1 = initiator.writeMessage1(msg1Payload())
        // Sent as an ordinary encrypted JSON message under the current keys, then quiet.
        sendJson("noise/handshake", JSONObject().put("data", B64Url.encode(message1)))
        phase = Phase.REHANDSHAKE
    }

    private fun onRehandshakeMessage2(payload: JSONObject) {
        val initiator = handshake ?: return
        val result = finishHandshake(initiator, B64Url.decode(payload.getString("data")), allowFallback = false) ?: return
        synchronized(sendLock) {
            sendCipher = result.send
            receiveCipher = result.receive
            handshakeHash = result.handshakeHash
        }
        Log.d(TAG, "Re-handshake complete for $clientName, category=$handshakeCategory, purpose=$rehandshakePurpose")
        phase = Phase.ACTIVE
        when (rehandshakePurpose) {
            // Now on the pairing PSK: the activation that starts pairing is the first message.
            Rehandshake.TO_PAIRING_PSK -> {
                activatePairing()
                flushDeferred()
            }
            Rehandshake.TO_LONG_TERM -> {
                // Pairing is over; the first message under the new keys declares what remains.
                val pl = pairingListener
                pairing = null
                pairingListener = null
                resetPairingState()
                sendJson("server/activate", JSONObject().put("activities", activities()).apply {
                    if (!playbackDeclared) put("active_roles", JSONArray())
                })
                flushDeferred()
                pl?.onPaired()
                listener.onPaired(this)
                // A pairing-only connection is done; closing at once can drop the activation.
                if (pairingOnly) scheduler.schedule({ closeQuietly(SendspinCloseReason.NORMAL) }, 1, TimeUnit.SECONDS)
            }
        }
    }

    companion object {
        private const val TAG = "SendspinConnection"
        private const val CATEGORY_LONG_TERM = "lt"
        private const val CATEGORY_PAIRING = "pr"
        private const val CATEGORY_SENTINEL = "sn"
        private const val HANDSHAKE_TIMEOUT_S = 30L
        private const val PAIR_INIT_TIMEOUT_S = 150L
        /** 65535 − 16-byte tag. */
        private const val MAX_PLAINTEXT = 65519
        private const val MAX_REASSEMBLY = 1 shl 20
        private const val DEFAULT_BUFFER_CAPACITY = 1 shl 20
        private const val MIN_BUFFER_CAPACITY = 64 * 1024
        private const val MAX_ROUNDS = 20
        private const val SOURCE_AUDIO = 12
        private const val ART_TYPE_BASE = 8
        private const val ART_FLAG_CANCEL = 0x01
        private const val ART_FLAG_ANNOUNCE = 0x02
        /** Artwork part payload; well under the 65519-byte message cap. */
        private const val ART_PART_BYTES = 16 * 1024
        private const val ART_PART_INTERVAL_MS = 8L

        /** Server clock: monotonic microseconds. */
        fun nowUs(): Long = SystemClock.elapsedRealtimeNanos() / 1000

        private fun truncate(text: String, maxBytes: Int): String {
            if (text.toByteArray(Charsets.UTF_8).size <= maxBytes) return text
            var end = text.length
            while (end > 0 && text.substring(0, end).toByteArray(Charsets.UTF_8).size > maxBytes) end--
            return text.substring(0, end)
        }

        private fun JSONArray?.strings(): List<String> =
            if (this == null) emptyList() else (0 until length()).map { optString(it) }
    }
}
