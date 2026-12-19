package code.name.monkey.retromusic.sendspin

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Process
import android.util.Log
import java.nio.ByteBuffer

/**
 * Audio a Sendspin source client streams to us, decoded to 16-bit PCM and kept in a small
 * real-time buffer that the speakers' timeline ([PcmStreamer]) or the phone's own output
 * ([LocalSourcePlayer]) reads from.
 *
 * Sources capture live, so the buffer is kept short: after a stall the backlog is dropped and
 * playback resumes from live audio, as the spec suggests. Rate drift between the source's ADC
 * and our clock is absorbed the same way (the occasional drop), not by resampling.
 */
class SourceInput(private val format: SourceFormat) : PcmSource {
    private val lock = Object()
    private var outFormat: SendspinFormat? = null
    private var converter: PcmConverter? = null
    private val buffer = PcmBuffer()
    private var shorts = ShortArray(0)
    private var position = 0L
    private var primed = false
    private var flac: FlacStreamDecoder? = if (format.codec == "flac") FlacStreamDecoder(format) else null

    /** Rate/channels of the decoded input. */
    val inputRate: Int get() = format.sampleRate
    val inputChannels: Int get() = format.channels

    override fun setOutputFormat(format: SendspinFormat): Unit = synchronized(lock) {
        Log.d(TAG, "Setting output format: $format")
        outFormat = format
        converter = PcmConverter(format.sampleRate, format.channels)
        buffer.clear()
        primed = false
    }

    /** One binary source chunk (whole codec units). Called on the connection's reader thread. */
    fun feed(data: ByteArray, offset: Int, length: Int) {
        val pcm: ShortArray
        val frames: Int
        when (format.codec) {
            "pcm" -> {
                val bytesPerSample = format.bitDepth / 8
                val samples = length / bytesPerSample
                frames = samples / format.channels
                pcm = toShorts(data, offset, frames * format.channels, bytesPerSample)
            }
            "flac" -> {
                val decoded = flac?.decode(data, offset, length) ?: return
                pcm = decoded
                frames = decoded.size / format.channels
            }
            else -> return
        }
        if (frames == 0) return
        synchronized(lock) {
            val conv = converter ?: return
            val out = outFormat ?: return
            conv.convert(pcm, frames, format.sampleRate, format.channels, buffer)
            val maxBytes = out.sampleRate * MAX_BACKLOG_MS / 1000 * out.pcmFrameBytes
            if (buffer.size > maxBytes) {
                // Behind live: drop the oldest audio down to the target latency.
                val keep = out.sampleRate * TARGET_MS / 1000 * out.pcmFrameBytes
                val drop = buffer.size - keep
                Log.d(TAG, "Source input backlog: dropping ${drop / out.pcmFrameBytes} frames")
                buffer.take(drop)
            }
            lock.notifyAll()
        }
    }

    private fun toShorts(data: ByteArray, offset: Int, samples: Int, bytesPerSample: Int): ShortArray {
        if (shorts.size < samples) shorts = ShortArray(samples)
        var o = offset
        for (i in 0 until samples) {
            // Little-endian signed; keep the top 16 bits.
            val hi = data[o + bytesPerSample - 1].toInt()
            val lo = data[o + bytesPerSample - 2].toInt() and 0xFF
            shorts[i] = ((hi shl 8) or lo).toShort()
            o += bytesPerSample
        }
        return shorts.copyOf(samples)
    }

    override fun read(frames: Int): PcmBlock? = synchronized(lock) {
        val out = outFormat ?: return PcmSource.NOT_READY
        val bytes = frames * out.pcmFrameBytes
        // Start once a little audio is buffered, so the first chunks don't run dry.
        if (!primed && buffer.size < out.sampleRate * PRIME_MS / 1000 * out.pcmFrameBytes) return PcmSource.NOT_READY
        if (!primed) {
            Log.d(TAG, "Source input primed")
            primed = true
        }
        if (buffer.size < out.pcmFrameBytes) {
            Log.d(TAG, "Source input ran dry")
            primed = false
            return PcmSource.NOT_READY
        }
        val n = minOf(bytes, buffer.size / out.pcmFrameBytes * out.pcmFrameBytes)
        val block = PcmBlock(buffer.take(n), position * 1_000_000L / out.sampleRate, 0)
        position += n / out.pcmFrameBytes
        block
    }

    /** Blocks up to [timeoutMs] for audio; for the local player thread. */
    fun await(timeoutMs: Long) = synchronized(lock) {
        if (buffer.size == 0) lock.wait(timeoutMs)
    }

    fun release() {
        Log.d(TAG, "Releasing SourceInput")
        flac?.release()
        flac = null
        synchronized(lock) { lock.notifyAll() }
    }

    private companion object {
        private const val TAG = "SourceInput"
        const val PRIME_MS = 60
        const val TARGET_MS = 120
        const val MAX_BACKLOG_MS = 400
    }
}

/**
 * Decodes a FLAC elementary stream (complete frames per chunk) with the platform decoder.
 * `codec_header` is the `fLaC` marker plus STREAMINFO, which is what the decoder takes as csd-0.
 */
private class FlacStreamDecoder(format: SourceFormat) {
    private val codec: MediaCodec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_FLAC)
    private val info = MediaCodec.BufferInfo()
    private val channels = format.channels

    init {
        val f = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_FLAC, format.sampleRate, format.channels)
        f.setByteBuffer("csd-0", ByteBuffer.wrap(format.codecHeader ?: ByteArray(0)))
        f.setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
        codec.configure(f, null, null, 0)
        codec.start()
    }

    fun decode(data: ByteArray, offset: Int, length: Int): ShortArray? {
        val out = ArrayList<ShortArray>()
        try {
            val inIndex = codec.dequeueInputBuffer(INPUT_TIMEOUT_US)
            if (inIndex >= 0) {
                val input = codec.getInputBuffer(inIndex)!!
                input.clear()
                input.put(data, offset, minOf(length, input.remaining()))
                codec.queueInputBuffer(inIndex, 0, input.position(), 0, 0)
            }
            while (true) {
                val outIndex = codec.dequeueOutputBuffer(info, 0)
                if (outIndex < 0) break
                val buf = codec.getOutputBuffer(outIndex)!!
                buf.position(info.offset)
                buf.limit(info.offset + info.size)
                val s = ShortArray(info.size / 2)
                buf.order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(s)
                out += s
                codec.releaseOutputBuffer(outIndex, false)
            }
        } catch (e: Exception) {
            Log.w("SourceInput", "FLAC decode failed: ${e.message}")
            return null
        }
        if (out.isEmpty()) return null
        val total = out.sumOf { it.size } / channels * channels
        val result = ShortArray(total)
        var p = 0
        for (s in out) {
            val n = minOf(s.size, total - p)
            System.arraycopy(s, 0, result, p, n)
            p += n
        }
        return result
    }

    fun release() {
        runCatching { codec.stop() }
        runCatching { codec.release() }
    }

    private companion object {
        const val INPUT_TIMEOUT_US = 20_000L
    }
}

/** Plays a [SourceInput] on this phone (no Sendspin speaker selected). */
class LocalSourcePlayer(private val input: SourceInput) {
    @Volatile private var running = true
    private val thread = Thread(::run, "sendspin-source-out")

    fun start() = thread.start()

    fun stop() {
        running = false
        thread.interrupt()
    }

    private fun run() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val rate = input.inputRate
        val channels = if (input.inputChannels == 1) 1 else 2
        Log.d("LocalSourcePlayer", "Starting local source playback at ${rate}Hz, ${channels}ch")
        input.setOutputFormat(SendspinFormat("pcm", channels, rate, 16))
        val mask = if (channels == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
        val minBuffer = AudioTrack.getMinBufferSize(rate, mask, AudioFormat.ENCODING_PCM_16BIT)
        val track = try {
            AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build())
                .setAudioFormat(AudioFormat.Builder()
                    .setSampleRate(rate)
                    .setChannelMask(mask)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .build())
                .setBufferSizeInBytes(maxOf(minBuffer, rate * channels * 2 / 10))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        } catch (e: Exception) {
            Log.w("LocalSourcePlayer", "No audio output: ${e.message}")
            return
        }
        track.play()
        try {
            val chunk = rate / 100
            while (running) {
                val block = input.read(chunk)
                if (block == null) {
                    input.await(20)
                    continue
                }
                track.write(block.data, 0, block.data.size)
            }
        } catch (e: InterruptedException) {
            // Stopped.
        } finally {
            Log.d("LocalSourcePlayer", "Stopping local source playback")
            runCatching { track.stop() }
            track.release()
        }
    }
}
