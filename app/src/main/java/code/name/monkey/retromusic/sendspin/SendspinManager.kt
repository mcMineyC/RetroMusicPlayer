package code.name.monkey.retromusic.sendspin

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.localbroadcastmanager.content.LocalBroadcastManager
import androidx.mediarouter.media.MediaRouter
import androidx.preference.PreferenceManager
import code.name.monkey.retromusic.R
import code.name.monkey.retromusic.SENDSPIN_ACCEPT_INCOMING
import code.name.monkey.retromusic.SENDSPIN_ENABLED
import code.name.monkey.retromusic.SENDSPIN_SERVER_NAME
import code.name.monkey.retromusic.helper.MusicPlayerRemote
import code.name.monkey.retromusic.repository.ArtistRepository
import code.name.monkey.retromusic.service.MusicService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import org.json.JSONObject
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/** A Sendspin client as shown in routes and settings. */
data class SendspinDevice(
    val key: String,
    val name: String,
    val endpoint: SendspinEndpoint?,
    val clientId: String?,
    val status: Status,
    val manual: Boolean,
    /** Connected to us (client-initiated); Retro can't open a new connection to it. */
    val incoming: Boolean = false,
    /** Roles the client offered when we last talked to it (empty if never). */
    val roles: List<String> = emptyList(),
    /** Unpaired, but explicitly allowed as an audio source. */
    val sourceApproved: Boolean = false,
) {
    /** The spec requires telling paired/approved clients apart from new ones. */
    enum class Status { PAIRED, APPROVED, NEW }

    val isReachable: Boolean get() = endpoint != null
    val isSource: Boolean get() = "source@v1" in roles
    /** Only roles without audio output (a display, a light): picked like a speaker, plays nothing. */
    val isDisplayOnly: Boolean get() = roles.isNotEmpty() && "player@v1" !in roles
}

/** UI side of a pairing attempt; called on the main thread. */
interface SendspinPairingUi {
    fun onPending(message: String?) {}
    /** Dynamic pairing: ask for the code; [qr] means scan the speaker's `SP:1` QR code. */
    fun onCodeNeeded(retry: Boolean, qr: Boolean) {}
    fun onFinished(success: Boolean, @StringRes message: Int)
}

/** A running pairing attempt the UI can feed a code into or cancel. */
class SendspinPairingSession internal constructor(private val connection: SendspinConnection, private val io: CoroutineScope) {
    fun submitCode(code: String) {
        Log.d("SendspinManager", "Pairing session: submitting code")
        io.launch { connection.submitPairingCode(code) }
    }

    fun cancel() {
        Log.d("SendspinManager", "Pairing session: cancelled by user")
        io.launch { connection.cancelPairing() }
    }
}

/**
 * App-wide Sendspin server state: on/off, server name, discovered, manual and connected-in
 * clients, pairing, the group used for playback (with the metadata, controller, artwork, color
 * and visualizer roles), and listening to a client's audio input (source role).
 * Registered as a Koin single.
 *
 * mDNS browsing runs only while someone actively looks (route dialog active scan, settings
 * screen) or a speaker is in use. The listening socket and `_sendspin-server._tcp` advert run
 * while Sendspin is on and incoming connections are allowed.
 */
class SendspinManager(context: Context, val store: SendspinStore, artists: ArtistRepository) {

    private val appContext = context.applicationContext
    private val prefs = PreferenceManager.getDefaultSharedPreferences(appContext)
    private val main = Handler(Looper.getMainLooper())
    private val io = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val discovery = SendspinDiscovery(appContext)
    /** Serial, so handing an incoming client from one group to the next can't reorder. */
    private val adoption = Executors.newSingleThreadExecutor()
    private var discoveryUsers = 0
    private val artwork = SendspinArtwork(appContext, artists)

    val scheduler: ScheduledExecutorService = Executors.newScheduledThreadPool(2) { r ->
        Thread(r, "sendspin-timer").apply { isDaemon = true }
    }

    val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(15, TimeUnit.SECONDS)
        .build()

    private val serverSocket = SendspinServerSocket(appContext, ::onIncoming)
    /** Connected-in clients by device key ("incoming:<client id>"). */
    private val incoming = ConcurrentHashMap<String, IncomingClient>()

    private val _enabled = MutableStateFlow(prefs.getBoolean(SENDSPIN_ENABLED, false))
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    private val _devices = MutableStateFlow<List<SendspinDevice>>(emptyList())
    val devices: StateFlow<List<SendspinDevice>> = _devices.asStateFlow()

    /** User-defined speaker groups (each one route). */
    private val _groups = MutableStateFlow<List<SpeakerGroup>>(emptyList())
    val groups: StateFlow<List<SpeakerGroup>> = _groups.asStateFlow()

    /** Devices in the playing group and their latest player state (null until ready). */
    private val _active = MutableStateFlow<Map<String, SendspinPlayerState?>>(emptyMap())
    val active: StateFlow<Map<String, SendspinPlayerState?>> = _active.asStateFlow()

    /** Device key of the source being listened to, or null. */
    private val _listeningTo = MutableStateFlow<String?>(null)
    val listeningTo: StateFlow<String?> = _listeningTo.asStateFlow()

    @Volatile private var activeGroup: SendspinGroup? = null
    @Volatile private var listening: Listening? = null

    private val prefListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        when (key) {
            SENDSPIN_ENABLED -> {
                val newValue = prefs.getBoolean(SENDSPIN_ENABLED, false)
                Log.d(TAG, "Sendspin enabled changed: $newValue")
                _enabled.value = newValue
                if (!_enabled.value) stopListening()
                updateDiscovery()
                updateServerSocket()
                refreshDevices()
            }
            SENDSPIN_ACCEPT_INCOMING -> {
                Log.d(TAG, "Sendspin accept incoming changed")
                updateServerSocket()
            }
            SENDSPIN_SERVER_NAME -> {
                Log.d(TAG, "Sendspin server name changed: $serverName")
                io.launch { serverSocket.rename(serverName) }
            }
        }
    }

    /** Pushes controller state when the queue, play state or modes change. */
    private val playerReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            activeGroup?.pushControllerState()
        }
    }

    /** Music starting again ends listening to a source. */
    private val listeningReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (MusicPlayerRemote.isPlaying) {
                Log.d(TAG, "Music started playing, stopping source listening")
                stopListening()
            }
        }
    }

    init {
        prefs.registerOnSharedPreferenceChangeListener(prefListener)
        io.launch {
            discovery.endpoints.collect {
                Log.d(TAG, "Discovery endpoints updated: ${it.size} found")
                refreshDevices()
            }
        }
        io.launch { _groups.value = store.speakerGroups() }
        updateServerSocket()
    }

    val serverName: String
        get() = prefs.getString(SENDSPIN_SERVER_NAME, null)?.trim()?.ifEmpty { null } ?: defaultServerName

    val defaultServerName: String
        get() = appContext.getString(R.string.sendspin_default_server_name, Build.MODEL)

    private val acceptIncoming: Boolean get() = prefs.getBoolean(SENDSPIN_ACCEPT_INCOMING, true)

    // -------------------------------------------------------------------------------------
    // Discovery and devices
    // -------------------------------------------------------------------------------------

    /** Main thread. Pair with [releaseDiscovery]. */
    fun acquireDiscovery() {
        discoveryUsers++
        Log.d(TAG, "acquireDiscovery: users=$discoveryUsers")
        updateDiscovery()
    }

    fun releaseDiscovery() {
        discoveryUsers = (discoveryUsers - 1).coerceAtLeast(0)
        Log.d(TAG, "releaseDiscovery: users=$discoveryUsers")
        updateDiscovery()
    }

    private fun updateDiscovery() {
        main.post {
            val wanted = _enabled.value && (discoveryUsers > 0 || activeGroup != null || listening != null)
            Log.d(TAG, "updateDiscovery: enabled=${_enabled.value}, users=$discoveryUsers, activeGroup=${activeGroup != null}, listening=${listening != null} -> wanted=$wanted")
            if (wanted && !discovery.isRunning) {
                Log.d(TAG, "Starting discovery")
                discovery.start()
            }
            if (!wanted && discovery.isRunning) {
                Log.d(TAG, "Stopping discovery")
                discovery.stop()
            }
        }
    }

    private fun updateServerSocket() {
        io.launch {
            if (_enabled.value && acceptIncoming) {
                Log.d(TAG, "Starting server socket as '$serverName'")
                serverSocket.start(serverName)
            } else {
                Log.d(TAG, "Stopping server socket (enabled=${_enabled.value}, acceptIncoming=$acceptIncoming)")
                serverSocket.stop()
                incoming.values.toList().forEach { it.connection.close() }
            }
        }
    }

    fun refreshDevices(): Job = io.launch {
        if (!_enabled.value) {
            Log.d(TAG, "refreshDevices: Sendspin disabled, clearing devices")
            _devices.value = emptyList()
            return@launch
        }
        val known = store.knownClients()
        fun device(key: String, name: String, endpoint: SendspinEndpoint?, id: String?, manual: Boolean, incoming: Boolean) =
            SendspinDevice(key, name, endpoint, id, statusOf(id), manual, incoming,
                id?.let(store::knownRoles).orEmpty(), id?.let(store::isSourceApproved) == true)
        val incomingDevices = incoming.values.mapNotNull { client ->
            val id = client.connection.clientId ?: return@mapNotNull null
            if (!client.helloDone) return@mapNotNull null
            device(client.key, client.connection.clientName, client.connection.endpoint, id, manual = false, incoming = true)
        }
        val outgoing = (discovery.endpoints.value + store.manualClients().map {
            SendspinEndpoint(it.key, it.host, it.host, it.port, it.path)
        }).distinctBy { it.key }.map { endpoint ->
            val clientId = known.entries.firstOrNull { it.value.second == endpoint.key }?.key
            val name = clientId?.let { known[it]?.first }?.ifBlank { null } ?: endpoint.name
            device(endpoint.key, name, endpoint, clientId, endpoint.key.startsWith("manual:"), incoming = false)
        }.filter { device -> incomingDevices.none { it.clientId != null && it.clientId == device.clientId } }
        val list = incomingDevices + outgoing
        // Paired or approved clients that are offline right now still show in settings.
        val offline = known.filter { (id, _) -> list.none { it.clientId == id } && statusOf(id) != SendspinDevice.Status.NEW }
            .map { (id, v) ->
                device(v.second, v.first, null, id, v.second.startsWith("manual:"), v.second.startsWith(INCOMING_PREFIX))
            }
        val allDevices = list + offline
        Log.d(TAG, "refreshDevices: ${allDevices.size} devices total (${incomingDevices.size} incoming, ${outgoing.size} outgoing, ${offline.size} offline)")
        allDevices.forEach { Log.d(TAG, "  Device: ${it.name} (${it.key}), status=${it.status}, reachable=${it.isReachable}") }
        _devices.value = allDevices
    }

    private fun statusOf(clientId: String?): SendspinDevice.Status = when {
        clientId == null -> SendspinDevice.Status.NEW
        store.isPaired(clientId) -> SendspinDevice.Status.PAIRED
        store.isApproved(clientId) -> SendspinDevice.Status.APPROVED
        else -> SendspinDevice.Status.NEW
    }

    fun device(key: String): SendspinDevice? = _devices.value.firstOrNull { it.key == key }

    fun addManualClient(client: ManualClient) = io.launch {
        Log.d(TAG, "Adding manual client: ${client.host}:${client.port}")
        store.setManualClients(store.manualClients().filter { it.key != client.key } + client)
        refreshDevices()
    }

    fun removeManualClient(key: String) = io.launch {
        Log.d(TAG, "Removing manual client: $key")
        store.setManualClients(store.manualClients().filter { it.key != key })
        refreshDevices()
    }

    fun forget(clientId: String) = io.launch {
        Log.d(TAG, "Forgetting client: $clientId")
        store.forgetClient(clientId)
        refreshDevices()
    }

    /**
     * Starts pairing with the device at [key]. For an already connected client (incoming or
     * members of the playing group) it pairs in place; otherwise it opens a new connection.
     */
    fun startPairing(key: String, request: PairingRequest, ui: SendspinPairingUi): SendspinPairingSession? {
        val device = device(key) ?: return null
        Log.d(TAG, "Starting pairing with ${device.name} ($key)")
        val endpoint = device.endpoint

        val listener = object : SendspinPairingListener {
            override fun onPending(message: String?) {
                Log.d(TAG, "Pairing with ${device.name}: pending, message=$message")
                ui.onPending(message)
            }
            override fun onCodeNeeded(retry: Boolean, qr: Boolean) {
                Log.d(TAG, "Pairing with ${device.name}: code needed, retry=$retry, qr=$qr")
                ui.onCodeNeeded(retry, qr)
            }
            override fun onPaired() {
                Log.d(TAG, "Pairing with ${device.name}: successful")
                ui.onFinished(true, R.string.sendspin_pair_done)
            }
            override fun onFailed(reason: SendspinCloseReason) {
                Log.w(TAG, "Pairing with ${device.name}: failed, reason=$reason")
                ui.onFinished(false, failureMessage(reason))
            }
        }

        // 1. Existing incoming connection?
        incoming[key]?.let { client ->
            Log.d(TAG, "Using existing incoming connection for pairing with ${device.name}")
            if (client.connection.beginPairing(request, listener)) {
                return SendspinPairingSession(client.connection, io)
            }
        }

        // 2. Existing outgoing connection in the playing group?
        activeGroup?.links?.get(key)?.connection?.let { connection ->
            Log.d(TAG, "Using existing group connection for pairing with ${device.name}")
            if (connection.beginPairing(request, listener)) {
                return SendspinPairingSession(connection, io)
            }
        }

        // 3. New connection just for pairing.
        if (endpoint == null) {
            Log.w(TAG, "Cannot start pairing with ${device.name}: no endpoint")
            return null
        }
        Log.d(TAG, "Opening new connection for pairing with ${device.name} at ${endpoint.host}")
        val connection = SendspinConnection(store, scheduler, endpoint, serverName,
            initialPairing = request,
            transport = OkHttpTransport(http, urlFor(endpoint)),
            incoming = false,
            listener = object : SendspinConnection.Listener {
                override fun onPaired(connection: SendspinConnection) {
                    refreshDevices()
                }
                override fun onClosed(connection: SendspinConnection, reason: SendspinCloseReason) {
                    // Re-discovery might be needed if this was the last activity.
                    updateDiscovery()
                }
            },
            initialPairingListener = listener)
        io.launch { connection.start() }
        return SendspinPairingSession(connection, io)
    }

    fun saveSpeakerGroup(name: String, keys: List<String>, id: String = java.util.UUID.randomUUID().toString()) = io.launch {
        Log.d(TAG, "Saving speaker group '$name' with ${keys.size} members")
        val groups = store.speakerGroups().filter { it.id != id } + SpeakerGroup(id, name, keys.distinct())
        store.setSpeakerGroups(groups)
        _groups.value = groups
    }

    fun deleteSpeakerGroup(id: String) = io.launch {
        Log.d(TAG, "Deleting speaker group: $id")
        val groups = store.speakerGroups().filter { it.id != id }
        store.setSpeakerGroups(groups)
        _groups.value = groups
    }

    private fun onIncoming(socket: Socket, transport: AcceptedSocketTransport) {
        Log.d(TAG, "Incoming connection from ${socket.remoteSocketAddress}")
        val client = IncomingClient(socket, transport, store, scheduler, serverName) { c ->
            Log.d(TAG, "Incoming client hello done: ${c.key} (${c.connection.clientName})")
            incoming[c.key] = c
            refreshDevices()
        }
        client.onClosedHandler = {
            Log.d(TAG, "Incoming connection closed: ${client.key}")
            if (incoming[client.key] === client) {
                incoming.remove(client.key)
                refreshDevices()
            }
        }
        io.launch { client.start() }
    }

    fun setSourceApproved(clientId: String, approved: Boolean) = io.launch {
        Log.d(TAG, "Setting source approval for $clientId to $approved")
        store.setSourceApproved(clientId, approved)
        refreshDevices()
    }

    fun setApproved(clientId: String, approved: Boolean) = io.launch {
        Log.d(TAG, "Setting approval for $clientId to $approved")
        store.setApproved(clientId, approved)
        refreshDevices()
    }

    private fun toast(text: String) {
        main.post {
            Toast.makeText(appContext, text, Toast.LENGTH_SHORT).show()
        }
    }

    private fun failureMessage(reason: SendspinCloseReason): Int = when (reason) {
        SendspinCloseReason.NETWORK -> R.string.sendspin_error_connection
        SendspinCloseReason.HANDSHAKE_FAILED -> R.string.sendspin_error_unsupported
        SendspinCloseReason.PAIRING_FAILED -> R.string.sendspin_pair_failed
        SendspinCloseReason.PAIRING_REQUIRED -> R.string.sendspin_error_pairing_required
        SendspinCloseReason.CREDENTIAL_MISMATCH -> R.string.sendspin_error_credential_mismatch
        SendspinCloseReason.ANOTHER_SERVER -> R.string.sendspin_error_another_server
        else -> R.string.sendspin_error_unsupported
    }

    // -------------------------------------------------------------------------------------
    // Playback group and control
    // -------------------------------------------------------------------------------------

    fun groupVolume(): Int? = active.value.values.mapNotNull { it?.volume }.firstOrNull()

    fun setVolume(key: String, volume: Int) {
        activeGroup?.links?.get(key)?.connection?.sendVolume(volume)
    }

    fun setGroupVolume(volume: Int) {
        Log.d(TAG, "Setting group volume to $volume")
        activeGroup?.connections()?.forEach { it.sendVolume(volume) }
    }

    fun setGroupMute(mute: Boolean) {
        Log.d(TAG, "Setting group mute to $mute")
        activeGroup?.connections()?.forEach { it.sendMute(mute) }
    }

    fun openGroup(keys: List<String>, streamer: PcmStreamer, onMetadataWanted: () -> Unit): SendspinGroup {
        Log.d(TAG, "Opening playback group with ${keys.size} members")
        stopGroup()
        val g = SendspinGroup(streamer, onMetadataWanted)
        activeGroup = g
        updateDiscovery()
        g.setMembers(keys)
        return g
    }

    fun stopGroup() {
        val g = activeGroup ?: return
        Log.d(TAG, "Stopping playback group")
        activeGroup = null
        updateDiscovery()
        g.close()
    }

    internal fun runControllerCommand(group: SendspinGroup, c: JSONObject) {
        val command = c.optString("command")
        Log.d(TAG, "Running controller command: $command")
        when (command) {
            "play" -> MusicPlayerRemote.resumePlaying()
            "pause" -> MusicPlayerRemote.pauseSong()
            "toggle_pause" -> if (MusicPlayerRemote.isPlaying) MusicPlayerRemote.pauseSong() else MusicPlayerRemote.resumePlaying()
            "next" -> MusicPlayerRemote.playNextSong()
            "previous" -> MusicPlayerRemote.back()
            "volume" -> if (c.has("volume")) setGroupVolume(c.optInt("volume"))
            "mute" -> if (c.has("mute")) setGroupMute(c.optBoolean("mute"))
            "repeat_off" -> setRepeat(MusicService.REPEAT_MODE_NONE)
            "repeat_one" -> setRepeat(MusicService.REPEAT_MODE_THIS)
            "repeat_all" -> setRepeat(MusicService.REPEAT_MODE_ALL)
            "shuffle" -> MusicPlayerRemote.setShuffleMode(MusicService.SHUFFLE_MODE_SHUFFLE)
            "unshuffle" -> MusicPlayerRemote.setShuffleMode(MusicService.SHUFFLE_MODE_NONE)
            "seek" -> {
                val target = c.optLong("position_ms", -1)
                val max = MusicPlayerRemote.songDurationMillis
                if (target in 0..max) MusicPlayerRemote.seekTo(target.toInt())
            }
            "seek_relative" -> {
                val max = MusicPlayerRemote.songDurationMillis
                val target = (MusicPlayerRemote.songProgressMillis + c.optLong("offset_ms")).coerceIn(0, max.toLong())
                MusicPlayerRemote.seekTo(target.toInt())
            }
        }
        group.pushControllerState()
    }

    /** MusicService only cycles repeat modes; cycle until the requested one. */
    private fun setRepeat(mode: Int) {
        repeat(3) {
            if (MusicPlayerRemote.repeatMode == mode) return
            MusicPlayerRemote.cycleRepeatMode()
        }
    }

    private fun controllerState(group: SendspinGroup): SendspinControllerState {
        val max = MusicPlayerRemote.songDurationMillis.toLong()
        return SendspinControllerState(
            supportedCommands = listOf("play", "pause", "toggle_pause", "next", "previous", "volume", "mute",
                "repeat_off", "repeat_one", "repeat_all", "shuffle", "unshuffle", "seek", "seek_relative"),
            volume = 100, // Group volume is handled by Retro, not individual speakers.
            muted = false,
            repeat = when (MusicPlayerRemote.repeatMode) {
                MusicService.REPEAT_MODE_THIS -> "one"
                MusicService.REPEAT_MODE_ALL -> "all"
                else -> "off"
            },
            shuffle = MusicPlayerRemote.shuffleMode == MusicService.SHUFFLE_MODE_SHUFFLE,
            seekMaxMs = if (max > 0) max else null
        )
    }

    private fun urlFor(endpoint: SendspinEndpoint): String {
        // IPv6 literals need brackets, or OkHttp rejects the URL.
        val host = endpoint.host.let { if (':' in it && !it.startsWith("[")) "[$it]" else it }
        return "http://$host:${endpoint.port}${endpoint.path}"
    }

    fun sendMetadata(m: SendspinMetadata) {
        activeGroup?.onMetadata(m)
    }

    /**
     * The clients a [SendspinPlayback] plays to: one [SendspinLink] per client, all fed by one
     * [PcmStreamer] on a shared timeline. Members can come and go while playing. Besides
     * players, members can be displays (metadata, artwork, color, visualizer) and controllers.
     */
    inner class SendspinGroup internal constructor(
        val streamer: PcmStreamer,
        private val onMetadataWanted: () -> Unit,
    ) {
        val links = ConcurrentHashMap<String, SendspinLink>()
        @Volatile private var closed = false
        private var receiverRegistered = false

        /** The queue's latest metadata, and what live input shows instead while listening. */
        @Volatile private var metadata: SendspinMetadata? = null
        @Volatile private var liveMetadata: SendspinMetadata? = null
        @Volatile private var artworkSource: SendspinArtworkSource? = null
        @Volatile private var colors: SendspinColorState? = null

        fun connections(): List<SendspinConnection> = links.values.mapNotNull { it.connection }

        fun setMembers(keys: List<String>) {
            if (closed) return
            Log.d(TAG, "Group: setting members to $keys")
            (links.keys - keys.toSet()).forEach { links.remove(it)?.close() }
            keys.filter { !links.containsKey(it) }.forEach { key ->
                SendspinLink(key, this).also {
                    links[key] = it
                    it.connect()
                }
            }
            publishActive()
        }

        internal fun publishActive() {
            if (activeGroup === this) _active.value = links.mapValues { it.value.connection?.playerState }
        }

        internal fun onMemberReady(connection: SendspinConnection) {
            Log.d(TAG, "Group member ready: ${connection.clientName}")
            streamer.addTarget(connection)
            publishActive()
            refreshDevices()
            val shown = liveMetadata ?: metadata
            if (shown != null) io.launch { connection.sendMetadata(shown) } else onMetadataWanted()
            io.launch {
                sendArtwork(connection, connection.startArtworkStream())
                if (connection.colorActive) connection.sendColor(colors ?: artworkSource?.let(artwork::colors))
            }
            main.post { registerReceiver() }
            pushControllerState()
        }

        internal fun onMemberFailed(link: SendspinLink, reason: SendspinCloseReason) {
            Log.w(TAG, "Group member failed: ${link.name}, reason=$reason")
            if (links[link.key] === link) links.remove(link.key)
            publishActive()
            toast(appContext.getString(failureMessage(reason), link.name))
            main.post {
                if (activeGroup === this && links.isEmpty()) {
                    Log.d(TAG, "All group members failed, switching back to default route")
                    // Nothing left to play on; MediaRouteController switches back to this device.
                    MediaRouter.getInstance(appContext).defaultRoute.select()
                }
            }
        }

        /** What the queue plays; ignored for display while live input is shown. */
        internal fun onMetadata(m: SendspinMetadata) {
            metadata = m
            if (liveMetadata != null) return
            val targets = connections()
            io.launch { targets.forEach { it.sendMetadata(m) } }
            m.artwork?.takeIf { it != artworkSource }?.let(::showArtwork)
        }

        /** Live input (a source) shows its own title; null goes back to the queue's. */
        internal fun setLiveMetadata(m: SendspinMetadata?) {
            liveMetadata = m
            val shown = m ?: metadata ?: return
            val targets = connections()
            io.launch { targets.forEach { it.sendMetadata(shown) } }
        }

        /** Renders the new track's images and colors off the main thread, then sends them. */
        private fun showArtwork(source: SendspinArtworkSource) {
            artworkSource = source
            colors = null
            io.launch {
                val members = connections()
                Log.d(TAG, "Group: showing artwork for $source on ${members.size} members")
                for (c in members) {
                    if (artworkSource !== source) return@launch
                    if (c.artworkStreamActive) sendArtwork(c, c.artworkChannels.indices.toList(), source)
                }
                if (members.any { it.colorActive }) {
                    val state = artwork.colors(source)
                    if (artworkSource !== source) return@launch
                    colors = state
                    connections().forEach { it.sendColor(state) }
                }
            }
        }

        /** IO thread: renders and sends the current images for [channels] of [c]. */
        internal fun sendArtwork(c: SendspinConnection, channels: List<Int>, source: SendspinArtworkSource? = artworkSource) {
            source ?: return
            for (i in channels) {
                val channel = c.artworkChannels.getOrNull(i) ?: continue
                if (!channel.streamed) continue
                val image = artwork.image(source, channel)
                if (artworkSource !== source) return
                c.sendArtwork(i, SendspinConnection.nowUs(), image)
            }
        }

        /** Sends the controller state to every member with the role, built on the main thread. */
        fun pushControllerState() {
            if (connections().none { it.controllerActive }) return
            main.post {
                val state = controllerState(this)
                io.launch { connections().forEach { it.sendControllerState(state) } }
            }
        }

        internal fun runCommand(command: JSONObject) {
            main.post { runControllerCommand(this, command) }
        }

        private fun registerReceiver() {
            if (receiverRegistered || closed) return
            receiverRegistered = true
            LocalBroadcastManager.getInstance(appContext).registerReceiver(playerReceiver, IntentFilter().apply {
                addAction(MusicService.META_CHANGED)
                addAction(MusicService.PLAY_STATE_CHANGED)
                addAction(MusicService.REPEAT_MODE_CHANGED)
                addAction(MusicService.SHUFFLE_MODE_CHANGED)
            })
        }

        fun close() {
            if (closed) return
            closed = true
            Log.d(TAG, "Group: closing")
            links.values.toList().forEach { it.close() }
            links.clear()
            main.post {
                if (receiverRegistered) {
                    receiverRegistered = false
                    LocalBroadcastManager.getInstance(appContext).unregisterReceiver(playerReceiver)
                }
            }
            if (activeGroup === this) {
                activeGroup = null
                _active.value = emptyMap()
                updateDiscovery()
                // Audio input being listened to comes back to the phone.
                listening?.routeOutput()
            }
        }
    }

    /**
     * One client of a [SendspinGroup]. For a discovered/manual client it opens (and reconnects)
     * an outgoing connection; for a client that connected to us it adopts that connection and
     * hands it back idle on close.
     */
    inner class SendspinLink internal constructor(
        val key: String,
        private val group: SendspinGroup,
    ) {
        @Volatile var connection: SendspinConnection? = null
            private set
        @Volatile private var closed = false
        private var attempts = 0
        private var adopted: IncomingClient? = null

        val name: String get() = connection?.clientName ?: device(key)?.name ?: key

        internal fun connect() {
            if (closed) return
            Log.d(TAG, "Link to $key: connecting (attempt ${attempts + 1})")
            incoming[key]?.let { client ->
                Log.d(TAG, "Link to $key: adopting incoming connection")
                adopted = client
                connection = client.connection
                client.target = listener
                adoption.execute { client.connection.activate() }
                return
            }
            val endpoint = device(key)?.endpoint
            if (endpoint == null || key.startsWith(INCOMING_PREFIX)) {
                // Not resolved (yet), or an incoming client that hasn't reconnected: wait a bit.
                Log.d(TAG, "Link to $key: endpoint not available, retrying later")
                retry(SendspinCloseReason.NETWORK)
                return
            }
            val c = SendspinConnection(store, scheduler, endpoint, serverName, null,
                OkHttpTransport(http, urlFor(endpoint)), incoming = false, listener = listener)
            connection = c
            io.launch { c.start() }
        }

        private val listener = object : SendspinConnection.Listener {
            override fun onReady(connection: SendspinConnection) {
                if (closed || this@SendspinLink.connection !== connection) return
                Log.d(TAG, "Link to $name: ready")
                attempts = 0
                group.onMemberReady(connection)
                // A speaker in the group can also be the input being listened to.
                listening?.takeIf { it.key == key }?.attach(connection)
            }

            override fun onPlayerState(connection: SendspinConnection, state: SendspinPlayerState) {
                if (this@SendspinLink.connection !== connection) return
                group.publishActive()
                group.streamer.onPlayerStateChanged(connection)
                group.pushControllerState()
            }

            override fun onAvailabilityChanged(connection: SendspinConnection, available: Boolean) {
                if (this@SendspinLink.connection !== connection || available) return
                Log.w(TAG, "Link to $name: became unavailable")
                // Taken over by something else. Alone, that stops playback; in a group, the
                // speaker leaves for a solo group (stopped). Never resume on our own.
                if (group.links.size == 1) main.post { MusicPlayerRemote.pauseSong() }
                else {
                    group.streamer.removeTarget(connection)
                    connection.sendStreamEnd()
                    connection.sendGroupUpdate(false)
                }
            }

            override fun onControllerCommand(connection: SendspinConnection, command: JSONObject) {
                if (this@SendspinLink.connection === connection) group.runCommand(command)
            }

            override fun onArtworkChannels(connection: SendspinConnection) {
                if (this@SendspinLink.connection !== connection) return
                io.launch { group.sendArtwork(connection, connection.startArtworkStream()) }
            }

            override fun onVisualizerConfig(connection: SendspinConnection) {
                if (this@SendspinLink.connection === connection) group.streamer.onVisualizerConfigChanged(connection)
            }

            override fun onSourceSignal(connection: SendspinConnection, present: Boolean) {
                listening?.takeIf { it.connection === connection }?.onSignal(present)
            }

            override fun onSourceStream(connection: SendspinConnection, format: SourceFormat?) {
                listening?.takeIf { it.connection === connection }?.onStream(format)
            }

            override fun onSourceAudio(connection: SendspinConnection, timestampUs: Long, data: ByteArray, offset: Int, length: Int) {
                listening?.takeIf { it.connection === connection }?.onAudio(data, offset, length)
            }

            override fun onPaired(connection: SendspinConnection) {
                refreshDevices()
            }

            override fun onClosed(connection: SendspinConnection, reason: SendspinCloseReason) {
                if (closed || this@SendspinLink.connection !== connection) return
                Log.d(TAG, "Link to $name: closed, reason=$reason")
                group.streamer.removeTarget(connection)
                this@SendspinLink.connection = null
                listening?.takeIf { it.connection === connection }?.onLost()
                when {
                    adopted != null -> {
                        // The client went away; it has to connect to us again.
                        adopted = null
                        retry(reason)
                    }
                    reason == SendspinCloseReason.NETWORK || reason == SendspinCloseReason.HANDSHAKE_FAILED ||
                        reason == SendspinCloseReason.CLIENT_GOODBYE -> retry(reason)
                    else -> {
                        closed = true
                        group.onMemberFailed(this@SendspinLink, reason)
                    }
                }
            }
        }

        private fun retry(reason: SendspinCloseReason) {
            if (closed) return
            if (++attempts > MAX_ATTEMPTS) {
                Log.w(TAG, "Link to $key: max retry attempts reached")
                closed = true
                group.onMemberFailed(this, reason)
                return
            }
            val delayMs = (RETRY_BASE_MS shl (attempts - 1).coerceAtMost(4)).coerceAtMost(RETRY_MAX_MS)
            Log.d(TAG, "Link to $key: retrying in ${delayMs}ms")
            scheduler.schedule({ connect() }, delayMs, TimeUnit.MILLISECONDS)
        }

        fun close() {
            val wasClosed = closed
            closed = true
            Log.d(TAG, "Link to $name: closing")
            val c = connection
            connection = null
            c?.let { group.streamer.removeTarget(it) }
            val client = adopted
            if (client != null) {
                // Hand the client back idle; we can't reconnect to it later.
                client.target = null
                adoption.execute { c?.deactivate() }
            } else if (!wasClosed) {
                c?.close()
            }
        }
    }

    /** A client that connected to our server socket; hands over to [onReady]. */
    private inner class IncomingClient(
        socket: Socket,
        transport: SendspinTransport,
        store: SendspinStore,
        scheduler: ScheduledExecutorService,
        serverName: String,
        private val onReady: (IncomingClient) -> Unit,
    ) {
        var target: SendspinConnection.Listener? = null
        var onClosedHandler: (() -> Unit)? = null

        val connection = SendspinConnection(store, scheduler,
            SendspinEndpoint(INCOMING_PREFIX, "", socket.inetAddress.hostAddress ?: "", socket.port, SendspinStore.DEFAULT_PATH),
            serverName, null, transport, incoming = true, listener = object : SendspinConnection.Listener {
                override fun onHello(connection: SendspinConnection) {
                    helloDone = true
                    onReady(this@IncomingClient)
                }

                override fun onPaired(connection: SendspinConnection) {
                    refreshDevices()
                }

                override fun onClosed(connection: SendspinConnection, reason: SendspinCloseReason) {
                    target?.onClosed(connection, reason)
                    onClosedHandler?.invoke()
                }

                override fun onReady(connection: SendspinConnection) { target?.onReady(connection) }
                override fun onPlayerState(connection: SendspinConnection, state: SendspinPlayerState) { target?.onPlayerState(connection, state) }
                override fun onAvailabilityChanged(connection: SendspinConnection, available: Boolean) { target?.onAvailabilityChanged(connection, available) }
                override fun onControllerCommand(connection: SendspinConnection, command: JSONObject) { target?.onControllerCommand(connection, command) }
                override fun onArtworkChannels(connection: SendspinConnection) { target?.onArtworkChannels(connection) }
                override fun onVisualizerConfig(connection: SendspinConnection) { target?.onVisualizerConfig(connection) }
                override fun onSourceSignal(connection: SendspinConnection, present: Boolean) { target?.onSourceSignal(connection, present) }
                override fun onSourceStream(connection: SendspinConnection, format: SourceFormat?) { target?.onSourceStream(connection, format) }
                override fun onSourceAudio(connection: SendspinConnection, timestampUs: Long, data: ByteArray, offset: Int, length: Int) {
                    target?.onSourceAudio(connection, timestampUs, data, offset, length)
                }
            })

        val key: String get() = connection.endpoint.key
        var helloDone = false
            private set

        fun start() = connection.start()
    }

    // -------------------------------------------------------------------------------------
    // Listening to a source (audio input on a Sendspin client)
    // -------------------------------------------------------------------------------------

    /**
     * Plays the audio input of the client at [key] (its source role): on the selected Sendspin
     * speakers if there are any, else on this phone. The queue is paused; playing music again
     * stops listening. Unpaired clients need [setSourceApproved] first.
     */
    fun startListening(key: String) {
        Log.d(TAG, "Start listening to source: $key")
        stopListening()
        val device = device(key) ?: run {
            Log.w(TAG, "Cannot start listening: device $key offline")
            toast(appContext.getString(R.string.sendspin_device_offline))
            return
        }
        val id = device.clientId
        if (id == null || (!store.isPaired(id) && !store.isSourceApproved(id))) {
            Log.w(TAG, "Cannot start listening: source $key not allowed")
            toast(appContext.getString(R.string.sendspin_source_not_allowed, device.name))
            return
        }
        val session = Listening(key, device.name)
        listening = session
        _listeningTo.value = key
        updateDiscovery()
        main.post {
            MusicPlayerRemote.pauseSong()
            LocalBroadcastManager.getInstance(appContext)
                .registerReceiver(listeningReceiver, IntentFilter(MusicService.PLAY_STATE_CHANGED))
        }
        io.launch { session.open() }
    }

    fun stopListening() {
        val session = listening ?: return
        Log.d(TAG, "Stop listening to source")
        listening = null
        _listeningTo.value = null
        updateDiscovery()
        main.post {
            runCatching { LocalBroadcastManager.getInstance(appContext).unregisterReceiver(listeningReceiver) }
        }
        io.launch { session.close() }
    }

    private inner class Listening(val key: String, val name: String) {
        @Volatile var connection: SendspinConnection? = null
        /** A connection opened (or an idle incoming one adopted) just for listening. */
        private var own: SendspinConnection? = null
        private var adopted: IncomingClient? = null
        private var input: SourceInput? = null
        private var local: LocalSourcePlayer? = null
        private var onSpeakers: PcmStreamer? = null
        @Volatile private var closed = false

        private val listener = object : SendspinConnection.Listener {
            override fun onReady(connection: SendspinConnection) = attach(connection)
            override fun onSourceSignal(connection: SendspinConnection, present: Boolean) = onSignal(present)
            override fun onSourceStream(connection: SendspinConnection, format: SourceFormat?) = onStream(format)
            override fun onSourceAudio(connection: SendspinConnection, timestampUs: Long, data: ByteArray, offset: Int, length: Int) =
                onAudio(data, offset, length)
            override fun onClosed(connection: SendspinConnection, reason: SendspinCloseReason) {
                if (connection === this@Listening.connection) onLost()
            }
        }

        fun open() {
            Log.d(TAG, "Listening to $name: opening connection")
            // Already a member of the playing group: use that connection.
            activeGroup?.links?.get(key)?.connection?.let { c ->
                if (c.isStreamable) {
                    Log.d(TAG, "Listening to $name: using existing group connection")
                    attach(c)
                }
                return
            }
            incoming[key]?.let { client ->
                Log.d(TAG, "Listening to $name: adopting incoming connection")
                adopted = client
                client.target = listener
                connection = client.connection
                client.connection.roleFilter = setOf("source@v1")
                client.connection.activate()
                return
            }
            val endpoint = device(key)?.endpoint ?: return fail(R.string.sendspin_device_offline)
            Log.d(TAG, "Listening to $name: opening new connection to ${endpoint.host}")
            val c = SendspinConnection(store, scheduler, endpoint, serverName, null,
                OkHttpTransport(http, urlFor(endpoint)), incoming = false, listener = listener)
            // Only the input: listening must not take the device over as a speaker.
            c.roleFilter = setOf("source@v1")
            own = c
            connection = c
            c.start()
        }

        fun attach(c: SendspinConnection) {
            if (closed) return
            Log.d(TAG, "Listening to $name: attached to connection")
            connection = c
            if (!c.sourceActive) return fail(R.string.sendspin_source_not_allowed)
            c.startSource()
            activeGroup?.setLiveMetadata(SendspinMetadata(name, null, null, null, 0, 0, 0, 0, true))
        }

        fun onSignal(present: Boolean) {
            Log.d(TAG, "Listening to $name: signal present=$present")
            // A new signal after the input ended: ask again (each start opens one stream).
            if (present && !closed) connection?.startSource()
        }

        fun onStream(format: SourceFormat?) {
            Log.d(TAG, "Listening to $name: stream format=$format")
            synchronized(this) {
                releaseOutput()
                if (format == null || closed) return
                input = try {
                    SourceInput(format)
                } catch (e: Exception) {
                    Log.e(TAG, "Listening to $name: failed to create SourceInput", e)
                    toast(appContext.getString(R.string.sendspin_source_failed, name))
                    return
                }
            }
            routeOutput()
        }

        fun onAudio(data: ByteArray, offset: Int, length: Int) {
            input?.feed(data, offset, length)
        }

        /** Sends the input to the active group's speakers, or to the phone without one. */
        fun routeOutput(): Unit = synchronized(this) {
            val src = input ?: return
            val streamer = activeGroup?.streamer
            if (streamer != null) {
                Log.d(TAG, "Listening to $name: routing to group speakers")
                local?.stop()
                local = null
                if (onSpeakers !== streamer) {
                    onSpeakers?.setOverride(null, 0)
                    onSpeakers = streamer
                    streamer.setOverride(src, LIVE_AHEAD_US)
                }
            } else {
                Log.d(TAG, "Listening to $name: routing to local phone speakers")
                onSpeakers = null
                if (local == null) local = LocalSourcePlayer(src).also { it.start() }
            }
        }

        private fun releaseOutput() {
            onSpeakers?.setOverride(null, 0)
            onSpeakers = null
            local?.stop()
            local = null
            input?.release()
            input = null
        }

        fun onLost() {
            if (closed) return
            Log.w(TAG, "Listening to $name: source lost")
            toast(appContext.getString(R.string.sendspin_source_lost, name))
            stopListening()
        }

        private fun fail(@StringRes message: Int) {
            Log.w(TAG, "Listening to $name: failed")
            toast(appContext.getString(message, name))
            stopListening()
        }

        fun close() {
            closed = true
            Log.d(TAG, "Listening to $name: closing session")
            synchronized(this) { releaseOutput() }
            activeGroup?.setLiveMetadata(null)
            val c = connection
            connection = null
            c?.stopSource()
            when {
                own != null -> own?.close()
                adopted != null -> {
                    adopted?.target = null
                    c?.deactivate()
                    c?.roleFilter = null
                }
            }
        }
    }

    private companion object {
        private const val TAG = "SendspinManager"
        const val INCOMING_PREFIX = "incoming:"
        const val MAX_ATTEMPTS = 6
        const val RETRY_BASE_MS = 1_000L
        const val RETRY_MAX_MS = 10_000L
        /** How far ahead live input is queued on the speakers: low latency, little slack. */
        const val LIVE_AHEAD_US = 150_000L
    }
}
