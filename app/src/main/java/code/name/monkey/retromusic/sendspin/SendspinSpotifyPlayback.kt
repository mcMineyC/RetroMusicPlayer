package code.name.monkey.retromusic.sendspin

import android.content.Context
import android.net.Uri
import android.util.Log
import code.name.monkey.retromusic.helper.MusicPlayerRemote
import code.name.monkey.retromusic.model.Song
import code.name.monkey.retromusic.service.playback.Playback
import code.name.monkey.retromusic.spotify.LibrespotEngine
import code.name.monkey.retromusic.spotify.LibrespotPlayback
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Spotify mode on a Sendspin client. librespot keeps owning the queue and playback state
 * ([LibrespotPlayback] does all control), but its audio goes into a FIFO (`pipe` backend) that
 * [SpotifyPipeSource] reads and [PcmStreamer] sends to the speaker.
 *
 * Switching librespot between the speaker and the FIFO restarts it, so playback is restored by
 * MusicService the same way as for any playback switch.
 */
class SendspinSpotifyPlayback(
    context: Context,
    private val manager: SendspinManager,
    private val engine: LibrespotEngine,
    deviceKeys: List<String>,
) : Playback {

    private val delegate = LibrespotPlayback(context, engine)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val source = SpotifyPipeSource(context.cacheDir) { engine.state.value.currentPositionMs() }
    private val streamer = PcmStreamer(source, TARGET_AHEAD_US, object : PcmStreamer.Events {})
    private val pipeReady = CompletableDeferred<Boolean>()
    @Volatile private var released = false
    @Volatile private var lastTrackUri: String? = null
    private var lastPositionMs = 0L
    private var lastDurationMs = 0L

    private val group = manager.openGroup(deviceKeys, streamer, ::pushMetadata)

    override var callbacks: Playback.PlaybackCallbacks?
        get() = delegate.callbacks
        set(value) {
            delegate.callbacks = value
        }

    init {
        Log.d(TAG, "Initializing SendspinSpotifyPlayback")
        // The FIFO's read end must be open before librespot starts writing to it.
        // setDataSource waits for pipeReady, so nothing reaches librespot before the switch.
        scope.launch(Dispatchers.IO) {
            if (released) return@launch
            if (source.open()) {
                if (released) {
                    source.close()
                    return@launch
                }
                Log.d(TAG, "Spotify pipe opened at ${source.path}")
                engine.switchPcmPipe(source.path) {
                    Log.d(TAG, "Spotify engine switched to pipe")
                    pipeReady.complete(true)
                }
            } else {
                Log.e(TAG, "Failed to open Spotify pipe")
                pipeReady.complete(false)
            }
        }
        // librespot can also be paused/resumed from elsewhere (Connect, headset): follow it.
        scope.launch {
            engine.state.map { it.isPlaying to it.track?.uri }.distinctUntilChanged().collect { (playing, uri) ->
                if (released) return@collect
                if (uri != lastTrackUri) {
                    Log.d(TAG, "Spotify track changed: $uri")
                    // librespot writes a track's end just before the next one starts. A change
                    // well before the end is a skip (here, from Connect or the bridge): drop the
                    // old track's audio queued on the speaker instead of letting it play out.
                    val skipped = lastTrackUri != null && lastDurationMs > 0 &&
                        lastDurationMs - lastPositionMs > SKIP_THRESHOLD_MS
                    if (skipped) {
                        Log.d(TAG, "Spotify skip detected, flushing streamer")
                        source.clear()
                        streamer.flush(0)
                    }
                    lastTrackUri = uri
                }
                streamer.setPlaying(playing)
                pushMetadata()
            }
        }
        // Remember where the current track was, to tell skips from natural ends.
        scope.launch {
            while (true) {
                val s = engine.state.value
                if (s.track?.uri == lastTrackUri) {
                    lastPositionMs = s.currentPositionMs()
                    lastDurationMs = s.track?.durationMs ?: 0
                }
                kotlinx.coroutines.delay(POSITION_SAMPLE_MS)
            }
        }
    }

    override val isInitialized: Boolean get() = delegate.isInitialized

    override val isPlaying: Boolean get() = delegate.isPlaying

    override val audioSessionId: Int = 0

    override fun setDataSource(song: Song, force: Boolean, completion: (success: Boolean) -> Unit) {
        Log.d(TAG, "setDataSource: ${song.title}")
        scope.launch {
            if (!pipeReady.await()) {
                Log.e(TAG, "Cannot set data source: pipe not ready")
                completion(false)
                return@launch
            }
            val jump = engine.state.value.track?.uri != song.data
            delegate.setDataSource(song, force) { ok ->
                if (ok && jump) {
                    Log.d(TAG, "Spotify jump, flushing streamer")
                    source.clear()
                    streamer.flush(0)
                    // Already handled; don't treat the uri change as another skip.
                    lastTrackUri = song.data
                }
                completion(ok)
            }
        }
    }

    override fun setNextDataSource(path: Uri?) {}

    override fun start(): Boolean {
        Log.d(TAG, "start")
        delegate.start()
        streamer.setPlaying(true)
        return true
    }

    override fun pause(): Boolean {
        Log.d(TAG, "pause")
        delegate.pause()
        streamer.setPlaying(false)
        return true
    }

    override fun stop() {
        Log.d(TAG, "stop")
        release()
    }

    override fun release() {
        if (released) return
        Log.d(TAG, "release")
        released = true
        delegate.stop()
        streamer.setPlaying(false)
        streamer.release()
        group.close()
        scope.cancel()
        // Put librespot back on the speaker before closing the FIFO's read end under it. If
        // another speaker's pipe already took over, leave librespot on that one.
        if (engine.pcmPipePath != source.path) {
            source.close()
            return
        }
        engine.switchPcmPipe(null) {
            Log.d(TAG, "Spotify engine switched back from pipe, closing source")
            source.close()
        }
    }

    override fun duration(): Int = delegate.duration()

    override fun position(): Int = delegate.position()

    override fun seek(whereto: Int, force: Boolean): Int {
        Log.d(TAG, "seek to $whereto")
        delegate.seek(whereto, force)
        source.clear()
        streamer.flush(whereto * 1000L)
        pushMetadata()
        return whereto
    }

    // Ducking is local; the speaker volume is the route volume.
    override fun setVolume(vol: Float): Boolean = true

    override fun setAudioSessionId(sessionId: Int): Boolean = false

    override fun setCrossFadeDuration(duration: Int) {}

    override fun setPlaybackSpeedPitch(speed: Float, pitch: Float) {}

    private fun pushMetadata() {
        val state = engine.state.value
        val track = state.track ?: return
        manager.sendMetadata(
            SendspinMetadata(
                title = track.name,
                artist = track.artistNames.joinToString(", "),
                albumArtist = null,
                album = track.albumName,
                year = track.year,
                track = track.trackNumber,
                positionMs = state.currentPositionMs(),
                durationMs = track.durationMs,
                playing = state.isPlaying,
                // MusicService mirrors librespot's track as a Song; its art models handle Spotify.
                artwork = MusicPlayerRemote.currentSong.takeIf { it.data == track.uri }?.let(::SendspinArtworkSource),
            )
        )
    }

    private companion object {
        private const val TAG = "SendspinSpotifyPlayback"
        /**
         * librespot's position is what it wrote to the FIFO, so everything queued ahead of the
         * speaker shows up as position skew. Keep the queue short.
         */
        const val TARGET_AHEAD_US = 1_000_000L
        /** A track change with more than this left of the old track is a skip. */
        const val SKIP_THRESHOLD_MS = 3_000L
        const val POSITION_SAMPLE_MS = 500L
    }
}
