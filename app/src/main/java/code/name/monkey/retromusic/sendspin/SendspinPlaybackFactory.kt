package code.name.monkey.retromusic.sendspin

import android.content.Context
import android.util.Log
import androidx.mediarouter.media.MediaRouter
import code.name.monkey.retromusic.cast.RemotePlaybackFactory
import code.name.monkey.retromusic.service.playback.Playback
import code.name.monkey.retromusic.spotify.LibrespotEngine
import code.name.monkey.retromusic.util.PreferenceUtil

/**
 * Builds the Sendspin [Playback] for Sendspin routes (file decoding in local mode, librespot's
 * PCM in Spotify mode) and defers every other route to [fallback].
 */
class SendspinPlaybackFactory(
    private val context: Context,
    private val manager: SendspinManager,
    /** Resolved only in Spotify mode, so local mode never creates the engine. */
    private val engine: () -> LibrespotEngine,
    private val fallback: RemotePlaybackFactory,
) : RemotePlaybackFactory {
    override fun create(route: MediaRouter.RouteInfo): Playback? {
        val keys = SendspinRouteProvider.deviceKeys(route) ?: return fallback.create(route)
        if (!manager.enabled.value) {
            Log.w("SendspinPlaybackFactory", "Cannot create playback: Sendspin disabled")
            return null
        }
        Log.d("SendspinPlaybackFactory", "Creating playback for keys: $keys (spotify=${PreferenceUtil.isSpotifyMode})")
        return if (PreferenceUtil.isSpotifyMode) {
            SendspinSpotifyPlayback(context, manager, engine(), keys)
        } else {
            SendspinPlayback(context, manager, keys)
        }
    }
}
