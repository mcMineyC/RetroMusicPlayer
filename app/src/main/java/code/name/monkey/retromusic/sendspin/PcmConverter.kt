package code.name.monkey.retromusic.sendspin

import android.util.Log

/**
 * Converts interleaved 16-bit PCM from a source format to the negotiated Sendspin format: channel
 * mapping (mono↔stereo, extra channels dropped) and streaming linear resampling. Output is
 * little-endian 16-bit, appended to [PcmBuffer]. Call [reset] at a discontinuity (seek, new track
 * with another rate).
 */
class PcmConverter(private val outRate: Int, private val outChannels: Int) {

    private var inRate = 0
    private var inChannels = 0
    private var step = 1.0
    private var pos = 0.0
    private var prev: ShortArray? = null
    private var mapped = ShortArray(0)

    fun reset() {
        prev = null
        pos = 0.0
    }

    /** [input] holds [frames] frames of [channels]-channel samples at [rate]. */
    fun convert(input: ShortArray, frames: Int, rate: Int, channels: Int, out: PcmBuffer) {
        if (frames <= 0) return
        if (rate != inRate || channels != inChannels) {
            Log.d("PcmConverter", "Input format change: ${rate}Hz, ${channels}ch -> ${outRate}Hz, ${outChannels}ch")
            inRate = rate
            inChannels = channels
            step = rate.toDouble() / outRate
            reset()
        }
        // 1. Channel mapping into `mapped` (outChannels per frame).
        val needed = frames * outChannels
        if (mapped.size < needed) mapped = ShortArray(needed)
        for (f in 0 until frames) {
            val base = f * channels
            if (outChannels == 1) {
                mapped[f] = if (channels == 1) input[base]
                else ((input[base].toInt() + input[base + 1].toInt()) / 2).toShort()
            } else {
                val l = input[base]
                val r = if (channels == 1) l else input[base + 1]
                mapped[f * 2] = l
                mapped[f * 2 + 1] = r
            }
        }
        if (rate == outRate) {
            out.appendShorts(mapped, needed)
            prev = null
            return
        }
        // 2. Linear resampling over [prev frame] + mapped.
        val c = outChannels
        val p = prev
        val total = frames + if (p != null) 1 else 0
        fun sample(frame: Int, ch: Int): Int =
            if (p != null) {
                if (frame == 0) p[ch].toInt() else mapped[(frame - 1) * c + ch].toInt()
            } else {
                mapped[frame * c + ch].toInt()
            }
        while (pos + 1 < total) {
            val i = pos.toInt()
            val frac = pos - i
            for (ch in 0 until c) {
                val a = sample(i, ch)
                val b = sample(i + 1, ch)
                out.appendShort((a + (b - a) * frac).toInt().toShort())
            }
            pos += step
        }
        pos -= (total - 1)
        val last = ShortArray(c)
        for (ch in 0 until c) last[ch] = mapped[(frames - 1) * c + ch]
        prev = last
    }
}

/** Growable little-endian byte buffer of PCM samples, consumed from the front. */
class PcmBuffer {
    private var data = ByteArray(64 * 1024)
    private var start = 0
    private var end = 0

    val size: Int get() = end - start

    private fun ensure(extra: Int) {
        if (end + extra <= data.size) return
        val len = size
        if (len + extra <= data.size && start > 0) {
            System.arraycopy(data, start, data, 0, len)
        } else {
            val grown = ByteArray(maxOf(data.size * 2, len + extra))
            System.arraycopy(data, start, grown, 0, len)
            data = grown
        }
        start = 0
        end = len
    }

    fun appendShort(s: Short) {
        ensure(2)
        data[end++] = s.toInt().toByte()
        data[end++] = (s.toInt() shr 8).toByte()
    }

    fun appendShorts(src: ShortArray, count: Int) {
        ensure(count * 2)
        for (i in 0 until count) {
            val v = src[i].toInt()
            data[end++] = v.toByte()
            data[end++] = (v shr 8).toByte()
        }
    }

    fun take(bytes: Int): ByteArray {
        val n = minOf(bytes, size)
        val out = data.copyOfRange(start, start + n)
        start += n
        if (start == end) {
            start = 0
            end = 0
        }
        return out
    }

    fun clear() {
        start = 0
        end = 0
    }
}
