package code.name.monkey.retromusic.sendspin

import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import android.util.Log
import java.io.File
import java.io.FileDescriptor

/**
 * Reads the PCM go-librespot writes with its `pipe` backend (44.1 kHz stereo s16le) from a FIFO
 * and converts it to the negotiated Sendspin format.
 *
 * The read end is opened non-blocking before librespot starts: librespot opens the write end
 * with O_NONBLOCK and fails if there is no reader. librespot blocks when the FIFO is full, so
 * the streamer pulling at real time paces Spotify playback.
 */
class SpotifyPipeSource(dir: File, private val positionMs: () -> Long) : PcmSource {

    /** Unique per instance: a new speaker's pipe is opened before the old one is released. */
    val path: String = File(dir, "sendspin-pcm-${System.nanoTime()}.fifo").path
    private var fd: FileDescriptor? = null
    private var converter: PcmConverter? = null
    private var format: SendspinFormat? = null
    private val out = PcmBuffer()
    private val raw = ByteArray(16 * 1024)
    private val work = ByteArray(raw.size + FRAME_BYTES)
    private val partial = ByteArray(FRAME_BYTES)
    private var partialLen = 0
    private val shorts = ShortArray(work.size / 2)
    private val lock = Any()

    /** Creates the FIFO and opens its read end. Returns false if that failed. */
    fun open(): Boolean = synchronized(lock) {
        if (fd != null) return true
        Log.d(TAG, "Opening Spotify pipe at $path")
        return try {
            File(path).delete()
            Os.mkfifo(path, "600".toInt(8))
            fd = Os.open(path, OsConstants.O_RDONLY or OsConstants.O_NONBLOCK, 0)
            true
        } catch (e: ErrnoException) {
            Log.w(TAG, "Can't create the PCM FIFO: ${e.message}")
            false
        }
    }

    fun close(): Unit = synchronized(lock) {
        Log.d(TAG, "Closing Spotify pipe")
        fd?.let { runCatching { Os.close(it) } }
        fd = null
        File(path).delete()
    }

    /** Drops converted audio not yet handed out (seek, track jump). */
    fun clear(): Unit = synchronized(lock) {
        Log.d(TAG, "Clearing Spotify pipe buffer")
        out.clear()
        partialLen = 0
        converter?.reset()
    }

    override fun setOutputFormat(format: SendspinFormat): Unit = synchronized(lock) {
        if (this.format == format) return
        Log.d(TAG, "Setting output format: $format")
        this.format = format
        converter = PcmConverter(format.sampleRate, format.channels)
        out.clear()
    }

    override fun read(frames: Int): PcmBlock? = synchronized(lock) {
        val f = format ?: return PcmSource.NOT_READY
        val descriptor = fd ?: return PcmSource.NOT_READY
        val wanted = frames * f.pcmFrameBytes
        while (out.size < wanted) {
            val n = readSome(descriptor)
            if (n <= 0) break
        }
        if (out.size < wanted) return PcmSource.NOT_READY
        val take = wanted / f.pcmFrameBytes * f.pcmFrameBytes
        // librespot reports the position of what it has handed to the pipe; close enough.
        PcmBlock(out.take(take), positionMs() * 1000L, 0)
    }

    /** Waits briefly for data and converts what arrived. Returns bytes read. */
    private fun readSome(descriptor: FileDescriptor): Int {
        val poll = StructPollfd().apply {
            this.fd = descriptor
            events = OsConstants.POLLIN.toShort()
        }
        try {
            if (Os.poll(arrayOf(poll), POLL_MS) <= 0) return 0
            // Keep a partial frame from the previous read in front of the new bytes.
            System.arraycopy(partial, 0, work, 0, partialLen)
            val n = Os.read(descriptor, work, partialLen, raw.size)
            if (n <= 0) return 0 // No writer: librespot hasn't opened its output yet.
            val total = partialLen + n
            val frames = total / FRAME_BYTES
            val samples = frames * SOURCE_CHANNELS
            for (i in 0 until samples) {
                val o = i * 2
                shorts[i] = ((work[o + 1].toInt() shl 8) or (work[o].toInt() and 0xFF)).toShort()
            }
            partialLen = total - frames * FRAME_BYTES
            System.arraycopy(work, frames * FRAME_BYTES, partial, 0, partialLen)
            converter?.convert(shorts, frames, SOURCE_RATE, SOURCE_CHANNELS, out)
            return n
        } catch (e: ErrnoException) {
            if (e.errno != OsConstants.EAGAIN) Log.w(TAG, "FIFO read failed: ${e.message}")
            return 0
        }
    }

    private companion object {
        const val TAG = "SpotifyPipeSource"
        const val SOURCE_RATE = 44100
        const val SOURCE_CHANNELS = 2
        const val POLL_MS = 15
        const val FRAME_BYTES = 4
    }
}
