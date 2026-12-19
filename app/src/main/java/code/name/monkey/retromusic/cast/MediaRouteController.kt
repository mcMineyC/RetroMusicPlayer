package code.name.monkey.retromusic.cast

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.support.v4.media.session.MediaSessionCompat
import androidx.mediarouter.media.MediaControlIntent
import androidx.mediarouter.media.MediaRouteSelector
import androidx.mediarouter.media.MediaRouter
import androidx.mediarouter.media.MediaRouterParams
import code.name.monkey.retromusic.sendspin.SendspinRouteProvider
import code.name.monkey.retromusic.sendspin.SendspinRouteSelection
import code.name.monkey.retromusic.service.playback.Playback
import code.name.monkey.retromusic.spotify.SpotifyConnectRouteProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Connects the app's media session to AndroidX MediaRouter so remote routes can be picked
 * from the in-app Cast button and from the system output switcher (the devices button in the
 * media notification), and switches playback between this device and the selected route.
 *
 * Owned by MusicService. All calls must be made on the main thread.
 */
class MediaRouteController(
    context: Context,
    private val mediaSession: MediaSessionCompat,
    private val remotePlaybackFactory: RemotePlaybackFactory,
    private val onRemotePlayback: (Playback) -> Unit,
    private val onLocalPlayback: () -> Unit,
) {
    private val router = MediaRouter.getInstance(context)
    private var remoteRoute: MediaRouter.RouteInfo? = null
    private val handler = Handler(Looper.getMainLooper())

    private val callback = object : MediaRouter.Callback() {
        override fun onRouteSelected(
            router: MediaRouter,
            route: MediaRouter.RouteInfo,
            reason: Int,
        ) {
            Log.d(TAG, "onRouteSelected: ${route.name} id=${route.id} reason=$reason")
            onRouteChosen(route)
        }

        override fun onRouteUnselected(
            router: MediaRouter,
            route: MediaRouter.RouteInfo,
            reason: Int,
        ) {
            Log.d(TAG, "onRouteUnselected: ${route.name} id=${route.id} reason=$reason")
            if (route.id == remoteRoute?.id) {
                // Moving speaker to speaker unselects the old route just before selecting the
                // new one. Going through local playback in between would lose "was playing",
                // so wait for the selection to land first.
                handler.post {
                    if (route.id == remoteRoute?.id && router.selectedRoute.id != route.id) {
                        remoteRoute = null
                        onLocalPlayback()
                    }
                }
            }
        }
    }

    fun start() {
        router.setRouterParams(
            MediaRouterParams.Builder()
                .setOutputSwitcherEnabled(true)
                .setTransferToLocalEnabled(true)
                .build()
        )
        router.setMediaSessionCompat(mediaSession)
        router.addCallback(REMOTE_PLAYBACK_SELECTOR, callback)
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).also { s ->
            s.launch { SendspinRouteSelection.events.collect(::onSendspinEvent) }
        }
        // Pick up a remote route that was already selected before the service started.
        onRouteChosen(router.selectedRoute)
    }

    fun stop() {
        scope?.cancel()
        scope = null
        handler.removeCallbacksAndMessages(null)
        router.removeCallback(callback)
        router.setMediaSessionCompat(null)
        remoteRoute = null
    }

    /**
     * Builds a fresh remote playback for the selected route, e.g. after the library source
     * (local/Spotify) changed and the old remote playback was replaced by a local one.
     */
    fun refreshRemotePlayback() {
        val route = remoteRoute ?: return
        remoteRoute = null
        onRouteChosen(route)
    }

    private fun onRouteChosen(route: MediaRouter.RouteInfo) {
        Log.d(TAG, "onRouteChosen: ${route.name} id=${route.id} default=${route.isDefault} remote=${isRemote(route)} current=${remoteRoute?.id}")
        if (route.id == remoteRoute?.id || !isRemote(route)) return
        val playback = remotePlaybackFactory.create(route)
        Log.d(TAG, "remote playback for ${route.name}: ${playback?.javaClass?.simpleName ?: "none, back to phone"}")
        if (playback == null) {
            // No backend can play to this route; go back to playing on this device.
            router.defaultRoute.select()
            return
        }
        remoteRoute = route
        onRemotePlayback(playback)
    }

    private var scope: CoroutineScope? = null

    /**
     * Sendspin routes are selected by the system calling our provider; the app-side router does
     * not always report that back, so act on the provider's own select/unselect as well. Both
     * paths end in [onRouteChosen], which ignores a route that is already playing.
     */
    private fun onSendspinEvent(event: SendspinRouteSelection.Event) {
        Log.d(TAG, "sendspin event: $event")
        when (event) {
            is SendspinRouteSelection.Event.Selected -> {
                val route = router.routes.firstOrNull {
                    SendspinRouteProvider.deviceKeys(it) == event.keys
                }
                if (route == null) {
                    Log.w(TAG, "no router route for ${event.keys}")
                    return
                }
                onRouteChosen(route)
            }
            is SendspinRouteSelection.Event.Unselected -> {
                // Speaker to speaker selects the new route around the same time: give it a
                // moment, then go local only if this one is still the playing route.
                handler.postDelayed({
                    val current = remoteRoute?.let(SendspinRouteProvider::deviceKeys)
                    if (current == event.keys) {
                        remoteRoute = null
                        onLocalPlayback()
                    }
                }, UNSELECT_DELAY_MS)
            }
        }
    }

    private fun isRemote(route: MediaRouter.RouteInfo): Boolean =
        !route.isDefault && !route.isBluetooth && (
            route.supportsControlCategory(MediaControlIntent.CATEGORY_REMOTE_PLAYBACK) ||
                route.supportsControlCategory(SendspinRouteProvider.CATEGORY_SENDSPIN)
            )

    companion object {
        private const val TAG = "MediaRouteController"
        private const val UNSELECT_DELAY_MS = 750L
        /**
         * Routes that can play media remotely; used by the service and the Cast button. Also
         * asks for Spotify Connect devices, which SpotifyConnectRouteProvider publishes (and
         * handles itself) only in Spotify mode, and for Sendspin clients, which
         * SendspinRouteProvider publishes in both modes while Sendspin is enabled and which
         * play through the RemotePlaybackFactory like any remote route.
         */
        val REMOTE_PLAYBACK_SELECTOR: MediaRouteSelector = MediaRouteSelector.Builder()
            .addControlCategory(MediaControlIntent.CATEGORY_REMOTE_PLAYBACK)
            .addControlCategory(SpotifyConnectRouteProvider.CATEGORY_SPOTIFY_CONNECT)
            .addControlCategory(SendspinRouteProvider.CATEGORY_SENDSPIN)
            .build()
    }
}
