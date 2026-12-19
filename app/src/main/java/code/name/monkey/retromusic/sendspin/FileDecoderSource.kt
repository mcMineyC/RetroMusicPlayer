package code.name.monkey.retromusic.sendspin

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.util.Log
import java.nio.ByteOrder

/**
 * Decodes local audio files to PCM with MediaExtractor + MediaCodec and converts it to the
 * negotiated format. Holds a "next" URI for gapless transitions: at the end of the current file
 * it opens the next one and bumps the track number.
 *
 * Not thread-safe: [open], [seekTo] and [setNext] are called by SendspinPlayback under the
 * streamer's control, everything else on the streamer thread. SendspinPlayback serializes them
 * through [lock].
 */
class FileDecoderSource(private val context: Context) : PcmSource {

    val lock = Any()

    private class Decoder(val extractor: MediaExtractor, val codec: MediaCodec, val durationUs: Long) {
        var inputDone = false
        var outputDone = false
        var sampleRate = 44100
        var channels = 2
        var encoding = AudioFormat.ENCODING_PCM_16BIT

        fun release() {
            runCatching { codec.stop() }
            runCatching { codec.release() }
            runCatching { extractor.release() }
        }
    }

    private var decoder: Decoder? = null
    private var nextUri: Uri? = null
    private var format: SendspinFormat? = null
    private var converter: PcmConverter? = null
    private val out = PcmBuffer()
    private var track = 0
    /** Media position (µs) of the first frame in [out]. */
    private var outPositionUs = 0L
    /** Drop decoded audio before this presentation time (after a seek). */
    private var skipUntilUs = 0L
    private var shorts = ShortArray(0)

    @Volatile var durationMs: Int = 0
        private set

    /** Opens [uri] as the current track, positioned at the start. Returns false on failure. */
    fun open(uri: Uri): Boolean = synchronized(lock) {
        Log.d(TAG, "Opening URI: $uri")
        decoder?.release()
        decoder = null
        out.clear()
        converter?.reset()
        track++
        outPositionUs = 0
        skipUntilUs = 0
        val d = createDecoder(uri) ?: return false
        decoder = d
        durationMs = (d.durationUs / 1000).toInt()
        true
    }

    fun setNext(uri: Uri?): Unit = synchronized(lock) {
        Log.d(TAG, "Setting next URI: $uri")
        nextUri = uri
    }

    fun seekTo(positionMs: Int): Unit = synchronized(lock) {
        val d = decoder ?: return
        val us = positionMs * 1000L
        Log.d(TAG, "Seeking to ${positionMs}ms")
        d.extractor.seekTo(us, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        runCatching { d.codec.flush() }
        d.inputDone = false
        d.outputDone = false
        out.clear()
        converter?.reset()
        skipUntilUs = us
        outPositionUs = us
    }

    fun release(): Unit = synchronized(lock) {
        Log.d(TAG, "Releasing FileDecoderSource")
        decoder?.release()
        decoder = null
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
        val wanted = frames * f.pcmFrameBytes
        var guard = 0
        while (out.size < wanted && guard++ < 64) {
            val d = decoder ?: break
            if (d.outputDone) {
                if (!advanceToNext()) break
                continue
            }
            decodeSome(d)
        }
        if (out.size == 0) {
            return if (decoder == null || decoder?.outputDone == true) PcmSource.END else PcmSource.NOT_READY
        }
        val take = minOf(wanted, out.size) / f.pcmFrameBytes * f.pcmFrameBytes
        if (take == 0) return PcmSource.NOT_READY
        val block = PcmBlock(out.take(take), outPositionUs, track)
        outPositionUs += take / f.pcmFrameBytes * 1_000_000L / f.sampleRate
        block
    }

    private fun advanceToNext(): Boolean {
        val uri = nextUri ?: return false
        Log.d(TAG, "Advancing to next URI: $uri")
        nextUri = null
        decoder?.release()
        decoder = null
        val d = createDecoder(uri) ?: return false
        decoder = d
        durationMs = (d.durationUs / 1000).toInt()
        // Remaining audio of the previous track was already handed out (out is empty here).
        track++
        outPositionUs = 0
        skipUntilUs = 0
        return true
    }

    private fun createDecoder(uri: Uri): Decoder? {
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(context, uri, null)
            val index = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: throw IllegalArgumentException("no audio track")
            extractor.selectTrack(index)
            val trackFormat = extractor.getTrackFormat(index)
            val mime = trackFormat.getString(MediaFormat.KEY_MIME)!!
            val codec = MediaCodec.createDecoderByType(mime)
            codec.configure(trackFormat, null, null, 0)
            codec.start()
            val duration = if (trackFormat.containsKey(MediaFormat.KEY_DURATION)) trackFormat.getLong(MediaFormat.KEY_DURATION) else 0L
            Log.d(TAG, "Created decoder for $mime, duration=${duration / 1000}ms")
            Decoder(extractor, codec, duration).apply {
                sampleRate = trackFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                channels = trackFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Can't decode $uri: ${e.message}")
            extractor.release()
            null
        }
    }

    private fun decodeSome(d: Decoder) {
        if (!d.inputDone) {
            val inIndex = d.codec.dequeueInputBuffer(TIMEOUT_US)
            if (inIndex >= 0) {
                val buffer = d.codec.getInputBuffer(inIndex)!!
                val size = d.extractor.readSampleData(buffer, 0)
                if (size < 0) {
                    d.codec.queueInputBuffer(inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    d.inputDone = true
                } else {
                    d.codec.queueInputBuffer(inIndex, 0, size, d.extractor.sampleTime, 0)
                    d.extractor.advance()
                }
            }
        }
        val info = MediaCodec.BufferInfo()
        val outIndex = d.codec.dequeueOutputBuffer(info, TIMEOUT_US)
        when {
            outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                val of = d.codec.outputFormat
                d.sampleRate = of.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                d.channels = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                d.encoding = if (of.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                    of.getInteger(MediaFormat.KEY_PCM_ENCODING)
                } else {
                    AudioFormat.ENCODING_PCM_16BIT
                }
                Log.d(TAG, "Decoder output format changed: ${d.sampleRate}Hz, ${d.channels}ch")
            }
            outIndex >= 0 -> {
                val buffer = d.codec.getOutputBuffer(outIndex)
                if (buffer != null && info.size > 0) {
                    buffer.position(info.offset)
                    buffer.limit(info.offset + info.size)
                    buffer.order(ByteOrder.LITTLE_ENDIAN)
                    val samples = toShorts(buffer, d.encoding)
                    var frames = samples / d.channels
                    var start = 0
                    if (info.presentationTimeUs < skipUntilUs) {
                        // Drop the part before the seek target.
                        val skipFrames = ((skipUntilUs - info.presentationTimeUs) * d.sampleRate / 1_000_000L).toInt()
                        start = minOf(skipFrames, frames)
                        frames -= start
                    }
                    if (frames > 0) {
                        skipUntilUs = 0
                        val src = if (start == 0) shorts else shorts.copyOfRange(start * d.channels, (start + frames) * d.channels)
                        converter?.convert(src, frames, d.sampleRate, d.channels, out)
                    }
                }
                d.codec.releaseOutputBuffer(outIndex, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) d.outputDone = true
            }
        }
    }

    /** Converts the codec output to 16-bit samples in [shorts]; returns the sample count. */
    private fun toShorts(buffer: java.nio.ByteBuffer, encoding: Int): Int {
        val bytes = buffer.remaining()
        val count = when (encoding) {
            AudioFormat.ENCODING_PCM_FLOAT, AudioFormat.ENCODING_PCM_32BIT -> bytes / 4
            ENCODING_PCM_24BIT_PACKED -> bytes / 3
            AudioFormat.ENCODING_PCM_8BIT -> bytes
            else -> bytes / 2
        }
        if (shorts.size < count) shorts = ShortArray(count)
        when (encoding) {
            AudioFormat.ENCODING_PCM_FLOAT -> for (i in 0 until count) {
                shorts[i] = (buffer.float.coerceIn(-1f, 1f) * 32767f).toInt().toShort()
            }
            AudioFormat.ENCODING_PCM_32BIT -> for (i in 0 until count) {
                shorts[i] = (buffer.int shr 16).toShort()
            }
            ENCODING_PCM_24BIT_PACKED -> for (i in 0 until count) {
                buffer.get() // Lowest byte: dropped.
                val b1 = buffer.get().toInt() and 0xFF
                val b2 = buffer.get().toInt()
                shorts[i] = ((b2 shl 8) or b1).toShort()
            }
            AudioFormat.ENCODING_PCM_8BIT -> for (i in 0 until count) {
                shorts[i] = (((buffer.get().toInt() and 0xFF) - 128) shl 8).toShort()
            }
            else -> buffer.asShortBuffer().get(shorts, 0, count)
        }
        return count
    }

    companion object {
        private const val TAG = "FileDecoderSource"
        private const val TIMEOUT_US = 5_000L
        /** AudioFormat.ENCODING_PCM_24BIT_PACKED (API 31). */
        private const val ENCODING_PCM_24BIT_PACKED = 21
    }
}
