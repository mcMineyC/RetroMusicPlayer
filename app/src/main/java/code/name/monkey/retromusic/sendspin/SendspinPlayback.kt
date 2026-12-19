package code.name.monkey.retromusic.sendspin

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import code.name.monkey.retromusic.extensions.uri
import code.name.monkey.retromusic.helper.MusicPlayerRemote
import code.name.monkey.retromusic.model.Song
import code.name.monkey.retromusic.service.playback.Playback
import java.util.concurrent.Executors

/**
 * Plays local files on a Sendspin client: decodes them on this device ([FileDecoderSource]) and
 * streams PCM through [PcmStreamer]. MusicService keeps owning the queue, exactly as with the
 * on-device players; gapless transitions use [setNextDataSource].
 *
 * Created by [SendspinPlaybackFactory] when a Sendspin route is selected. PlaybackManager calls
 * [stop] when switching away, so [stop] tears everything down like [release].
 */
class SendspinPlayback(
    context: Context,
    private val manager: SendspinManager,
    deviceKeys: List<String>,
) : Playback {

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "sendspin-decoder") }
    private val source = FileDecoderSource(context.applicationContext)

    private val streamer = PcmStreamer(source, TARGET_AHEAD_US, object : PcmStreamer.Events {
        override fun onTrackStarted(track: Int) {
            main.post {
                Log.d(TAG, "Track started on streamer: $track")
                callbacks?.onTrackWentToNext()
                // MusicService moved its position to the next song; describe that one.
                current = MusicPlayerRemote.currentSong.takeIf { it.id != Song.emptySong.id }
                pushMetadata()
            }
        }

        override fun onEnded() {
            Log.d(TAG, "Streamer ended")
            main.post { callbacks?.onTrackEnded() }
        }
    })

    @Volatile private var current: Song? = null
    @Volatile private var playing = false
    @Volatile private var initialized = false
    @Volatile private var pendingSeekMs: Int? = null
    @Volatile private var released = false

    private val group = manager.openGroup(deviceKeys, streamer, ::pushMetadata)

    override var callbacks: Playback.PlaybackCallbacks? = null

    override val isInitialized: Boolean get() = initialized

    override val isPlaying: Boolean get() = playing

    override val audioSessionId: Int = 0

    override fun setDataSource(song: Song, force: Boolean, completion: (success: Boolean) -> Unit) {
        Log.d(TAG, "setDataSource: ${song.title}")
        initialized = false
        runOnWorker execute@ {
            if (released) return@execute
            val ok = source.open(song.uri)
            // A track jump inside a running stream is a stream/clear, not a new stream.
            streamer.flush(0)
            current = song
            initialized = ok
            pushMetadata()
            main.post { completion(ok) }
        }
    }

    override fun setNextDataSource(path: Uri?) {
        Log.d(TAG, "setNextDataSource: $path")
        runOnWorker { source.setNext(path) }
    }

    override fun start(): Boolean {
        Log.d(TAG, "start")
        playing = true
        streamer.setPlaying(true)
        pushMetadata()
        return true
    }

    override fun pause(): Boolean {
        Log.d(TAG, "pause")
        playing = false
        streamer.setPlaying(false)
        pushMetadata()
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
        playing = false
        initialized = false
        streamer.setPlaying(false)
        streamer.release()
        group.close()
        worker.execute { source.release() }
        worker.shutdown()
    }

    override fun duration(): Int = if (initialized) source.durationMs else 0

    override fun position(): Int {
        pendingSeekMs?.let { return it }
        return if (initialized) (streamer.positionUs / 1000).toInt() else 0
    }

    override fun seek(whereto: Int, force: Boolean): Int {
        Log.d(TAG, "seek to $whereto")
        pendingSeekMs = whereto
        runOnWorker execute@ {
            if (released) return@execute
            source.seekTo(whereto)
            streamer.flush(whereto * 1000L)
            pendingSeekMs = null
            pushMetadata()
        }
        return whereto
    }

    // Fades and ducking are local effects; the speaker's volume is the route volume.
    override fun setVolume(vol: Float): Boolean = true

    override fun setAudioSessionId(sessionId: Int): Boolean = false

    override fun setCrossFadeDuration(duration: Int) {}

    override fun setPlaybackSpeedPitch(speed: Float, pitch: Float) {}

    /** After release the executor is shut down; late calls from MusicService are dropped. */
    private fun runOnWorker(block: () -> Unit) {
        if (released) return
        try {
            worker.execute(block)
        } catch (e: java.util.concurrent.RejectedExecutionException) {
            // Released concurrently.
        }
    }

    private fun pushMetadata() {
        val song = current ?: return
        manager.sendMetadata(
            SendspinMetadata(
                title = song.title,
                artist = song.artistName,
                albumArtist = song.albumArtist,
                album = song.albumName,
                year = song.year,
                track = song.trackNumber % 1000,
                positionMs = position().toLong(),
                durationMs = duration().toLong().takeIf { it > 0 } ?: song.duration,
                playing = playing,
                artwork = SendspinArtworkSource(song),
            )
        )
    }

    private companion object {
        private const val TAG = "SendspinPlayback"
        /** Local files are buffered sources: keep a few seconds queued on the speaker. */
        const val TARGET_AHEAD_US = 4_000_000L
    }
}
