package code.name.monkey.retromusic.sendspin

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import android.os.IBinder
import android.util.Log
import androidx.mediarouter.media.MediaRouteDescriptor
import androidx.mediarouter.media.MediaRouteDiscoveryRequest
import androidx.mediarouter.media.MediaRouteProvider
import androidx.mediarouter.media.MediaRouteProviderDescriptor
import androidx.mediarouter.media.MediaRouteProviderService
import androidx.mediarouter.media.MediaRouter
import code.name.monkey.retromusic.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import org.koin.android.ext.android.get

/**
 * Selection events straight from the route controllers. The system output switcher selects a
 * route by calling the provider, and the app-side MediaRouter does not always report that back
 * (Spotify Connect routes work the same way: they act inside `onSelect`). The app's
 * `MediaRouteController` listens here so a pick always starts playback.
 */
object SendspinRouteSelection {
    sealed interface Event {
        val keys: List<String>
        data class Selected(override val keys: List<String>) : Event
        data class Unselected(override val keys: List<String>) : Event
    }

    private val _events = MutableSharedFlow<Event>(extraBufferCapacity = 16)
    val events: SharedFlow<Event> = _events.asSharedFlow()

    internal fun emit(event: Event) {
        _events.tryEmit(event)
    }
}

/**
 * Hosts [SendspinRouteProvider]. Like the Spotify Connect provider, it answers only the
 * MediaRouter2 binding (Android 11+), whose calls come from the system, so the routes show in
 * Retro's Cast dialog and the system output switcher without letting other apps drive them.
 */
class SendspinRouteProviderService : MediaRouteProviderService() {

    private var provider: SendspinRouteProvider? = null

    override fun onCreateMediaRouteProvider(): MediaRouteProvider =
        SendspinRouteProvider(this, get()).also { provider = it }

    override fun onBind(intent: Intent): IBinder? {
        Log.d("SendspinRouteProvider", "Service onBind: action=${intent.action}")
        return if (intent.action == MEDIA_ROUTE2_PROVIDER_SERVICE) super.onBind(intent) else null
    }

    override fun onDestroy() {
        Log.d("SendspinRouteProvider", "Service onDestroy")
        provider?.release()
        provider = null
        super.onDestroy()
    }

    private companion object {
        const val MEDIA_ROUTE2_PROVIDER_SERVICE = "android.media.MediaRoute2ProviderService"
    }
}

/**
 * Publishes Sendspin clients as media routes while Sendspin is enabled, in both local and
 * Spotify mode (next to the Spotify Connect routes). Routes only carry [CATEGORY_SENDSPIN]; the
 * app's `MediaRouteController` treats them as remote playback and asks
 * [SendspinPlaybackFactory] for the [code.name.monkey.retromusic.service.playback.Playback].
 */
class SendspinRouteProvider(
    context: Context,
    private val manager: SendspinManager,
) : MediaRouteProvider(context) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var scanDiscovery = false

    init {
        scope.launch {
            combine(manager.enabled, manager.devices, manager.active, manager.groups) { enabled, devices, active, groups ->
                Published(enabled, devices, active, groups)
            }.collect { p ->
                if (p.enabled) publish(p.devices, p.active, p.groups) else publish(emptyList(), emptyMap(), emptyList())
            }
        }
    }

    private data class Published(
        val enabled: Boolean,
        val devices: List<SendspinDevice>,
        val active: Map<String, SendspinPlayerState?>,
        val groups: List<SpeakerGroup>,
    )

    fun release() {
        Log.d(TAG, "Releasing provider")
        if (scanDiscovery) manager.releaseDiscovery()
        scanDiscovery = false
        scope.cancel()
    }

    override fun onDiscoveryRequestChanged(request: MediaRouteDiscoveryRequest?) {
        // Browse mDNS during active scans (an open route dialog) or whenever Sendspin routes
        // are requested and we are already active. RouteControllers also hold discovery locks.
        val wanted = request != null && request.selector.hasControlCategory(CATEGORY_SENDSPIN) &&
            (request.isActiveScan || manager.active.value.isNotEmpty())
        
        if (wanted == scanDiscovery) return
        Log.d(TAG, "onDiscoveryRequestChanged: scanDiscovery=$wanted (activeScan=${request?.isActiveScan})")
        scanDiscovery = wanted
        if (wanted) manager.acquireDiscovery() else manager.releaseDiscovery()
    }

    override fun onCreateRouteController(routeId: String): RouteController? {
        Log.d(TAG, "onCreateRouteController: routeId=$routeId")
        return when {
            routeId.startsWith(GROUP_ID_PREFIX) -> GroupRouteController(routeId.removePrefix(GROUP_ID_PREFIX))
            routeId.startsWith(ROUTE_ID_PREFIX) -> SendspinRouteController(routeId.removePrefix(ROUTE_ID_PREFIX))
            else -> null
        }
    }

    private fun baseRoute(id: String, name: String, description: String, volume: Int?, settable: Boolean) =
        MediaRouteDescriptor.Builder(id, name)
            .setDescription(description)
            .addControlFilter(IntentFilter().apply { addCategory(CATEGORY_SENDSPIN) })
            .setPlaybackType(MediaRouter.RouteInfo.PLAYBACK_TYPE_REMOTE)
            .setVolumeHandling(
                if (settable) MediaRouter.RouteInfo.PLAYBACK_VOLUME_VARIABLE
                else MediaRouter.RouteInfo.PLAYBACK_VOLUME_FIXED
            )
            .setVolumeMax(100)
            .setVolume(volume ?: 100)

    private fun publish(
        devices: List<SendspinDevice>,
        active: Map<String, SendspinPlayerState?>,
        groups: List<SpeakerGroup>,
    ) {
        // Paired or approved devices stay in the route list even when offline, so the system
        // doesn't unselect them mid-transfer and discovery can find them when they come back.
        val published = devices.filter { device ->
            device.isReachable || device.status != SendspinDevice.Status.NEW
        }
        
        // Single routes are for clients that play audio. Displays (artwork, visualizer, color)
        // and controllers join through speaker groups; audio inputs are used from settings.
        val routes = published.filter { it.roles.isEmpty() || "player@v1" in it.roles }.map { device ->
            // Per-device volume only when that device plays alone.
            val state = active[device.key]?.takeIf { active.size == 1 }
            val isSelected = active.containsKey(device.key)
            baseRoute(
                ROUTE_ID_PREFIX + device.key,
                device.name,
                context.getString(when (device.status) {
                    SendspinDevice.Status.PAIRED -> R.string.sendspin_route_paired
                    SendspinDevice.Status.APPROVED -> R.string.sendspin_route_unpaired
                    SendspinDevice.Status.NEW -> R.string.sendspin_route_new
                }),
                state?.volume,
                state?.supportedCommands?.contains("volume") == true,
            )
                .setDeviceType(MediaRouter.RouteInfo.DEVICE_TYPE_REMOTE_SPEAKER)
                .setEnabled(true)
                .setConnectionState(if (isSelected) MediaRouter.RouteInfo.CONNECTION_STATE_CONNECTED else MediaRouter.RouteInfo.CONNECTION_STATE_DISCONNECTED)
                .setExtras(Bundle().apply { putStringArrayList(EXTRA_DEVICE_KEYS, arrayListOf(device.key)) })
                .build()
        }.toMutableList()

        // A group shows while at least one of its speakers is known (reachable or paired).
        for (group in groups) {
            val members = group.keys.filter { key -> published.any { it.key == key } }
            if (members.isEmpty()) continue
            val playing = active.keys == group.keys.toSet()
            val volume = if (playing) manager.groupVolume() else null
            routes += baseRoute(
                GROUP_ID_PREFIX + group.id,
                group.name,
                context.resources.getQuantityString(R.plurals.sendspin_route_group, members.size, members.size),
                volume,
                volume != null,
            )
                .setDeviceType(MediaRouter.RouteInfo.DEVICE_TYPE_REMOTE_SPEAKER)
                .setConnectionState(if (playing) MediaRouter.RouteInfo.CONNECTION_STATE_CONNECTED else MediaRouter.RouteInfo.CONNECTION_STATE_DISCONNECTED)
                .setExtras(Bundle().apply { putStringArrayList(EXTRA_DEVICE_KEYS, ArrayList(group.keys)) })
                .build()
        }
        Log.d(TAG, "Publishing ${routes.size} routes")
        descriptor = MediaRouteProviderDescriptor.Builder().addRoutes(routes).build()
    }

    private inner class SendspinRouteController(private val key: String) : RouteController() {
        init {
            // Hold a discovery lock while this route is selected or being selected, so it
            // doesn't vanish when the Cast dialog closes.
            manager.acquireDiscovery()
        }

        @Deprecated("Deprecated in Java")
        override fun onSetVolume(volume: Int) {
            Log.d(TAG, "RouteController($key): onSetVolume($volume)")
            manager.setVolume(key, volume)
        }

        @Deprecated("Deprecated in Java")
        override fun onUpdateVolume(delta: Int) {
            val current = manager.active.value[key]?.volume ?: return
            Log.d(TAG, "RouteController($key): onUpdateVolume($delta) current=$current")
            manager.setVolume(key, (current + delta).coerceIn(0, 100))
        }

        override fun onSelect() {
            Log.d(TAG, "RouteController($key): onSelect")
            SendspinRouteSelection.emit(SendspinRouteSelection.Event.Selected(listOf(key)))
        }

        override fun onUnselect() {
            Log.d(TAG, "RouteController($key): onUnselect")
            SendspinRouteSelection.emit(SendspinRouteSelection.Event.Unselected(listOf(key)))
        }

        override fun onRelease() {
            Log.d(TAG, "RouteController($key): onRelease")
            manager.releaseDiscovery()
        }
    }

    private inner class GroupRouteController(private val groupId: String) : RouteController() {
        init {
            manager.acquireDiscovery()
        }

        private fun keys(): List<String> =
            manager.groups.value.firstOrNull { it.id == groupId }?.keys?.toList().orEmpty()

        @Deprecated("Deprecated in Java")
        override fun onSetVolume(volume: Int) {
            Log.d(TAG, "GroupRouteController: onSetVolume($volume)")
            manager.setGroupVolume(volume)
        }

        @Deprecated("Deprecated in Java")
        override fun onUpdateVolume(delta: Int) {
            val current = manager.groupVolume() ?: return
            Log.d(TAG, "GroupRouteController: onUpdateVolume($delta) current=$current")
            manager.setGroupVolume((current + delta).coerceIn(0, 100))
        }

        override fun onSelect() {
            Log.d(TAG, "GroupRouteController: onSelect")
            SendspinRouteSelection.emit(SendspinRouteSelection.Event.Selected(keys()))
        }

        override fun onUnselect() {
            Log.d(TAG, "GroupRouteController: onUnselect")
            SendspinRouteSelection.emit(SendspinRouteSelection.Event.Unselected(keys()))
        }

        override fun onRelease() {
            Log.d(TAG, "GroupRouteController: onRelease")
            manager.releaseDiscovery()
        }
    }

    companion object {
        private const val TAG = "SendspinRouteProvider"
        /** Control category of Sendspin routes; add it to a selector to show them. */
        const val CATEGORY_SENDSPIN = "code.name.monkey.retromusic.CATEGORY_SENDSPIN"
        const val EXTRA_DEVICE_KEYS = "sendspin_device_keys"
        private const val ROUTE_ID_PREFIX = "sendspin:"
        private const val GROUP_ID_PREFIX = "sendspin-group:"

        /** The Sendspin device keys a route plays to (one, or a group's), or null for other routes. */
        fun deviceKeys(route: MediaRouter.RouteInfo): List<String>? {
            if (!route.supportsControlCategory(CATEGORY_SENDSPIN)) return null
            route.extras?.getStringArrayList(EXTRA_DEVICE_KEYS)?.takeIf { it.isNotEmpty() }?.let { return it }
            return route.id.substringAfter(ROUTE_ID_PREFIX, "").ifEmpty { null }?.let { listOf(it) }
        }
    }
}
