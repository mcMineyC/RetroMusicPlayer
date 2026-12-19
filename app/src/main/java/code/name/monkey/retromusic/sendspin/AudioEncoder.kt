package code.name.monkey.retromusic.sendspin

import android.util.Base64
import android.util.Log

/**
 * Encodes Retro's internal PCM (interleaved 16-bit little-endian at the negotiated rate and
 * channel count) into the negotiated Sendspin codec. Each call encodes one audio chunk.
 */
interface AudioEncoder {
    /** `codec_header` for stream/start (standard Base64 with padding), or null. */
    val codecHeader: String?

    fun encode(pcm: ByteArray, offset: Int, frames: Int): ByteArray

    companion object {
        fun create(format: SendspinFormat): AudioEncoder {
            Log.d("AudioEncoder", "Creating encoder for $format")
            return when (format.codec) {
                "flac" -> FlacEncoder(format.sampleRate, format.channels, format.bitDepth)
                else -> PcmEncoder(format.channels, format.bitDepth)
            }
        }

        /** Codecs, bit depths and layouts the encoders can produce. */
        fun canProduce(format: SendspinFormat): Boolean =
            (format.codec == "pcm" || format.codec == "flac") &&
                (format.bitDepth == 16 || format.bitDepth == 24) &&
                format.channels in 1..2 && format.sampleRate in 8_000..192_000
    }
}

/** PCM: little-endian signed; 24-bit is the 16-bit sample shifted up, packed in 3 bytes. */
class PcmEncoder(private val channels: Int, private val bitDepth: Int) : AudioEncoder {
    override val codecHeader: String? = null

    override fun encode(pcm: ByteArray, offset: Int, frames: Int): ByteArray {
        val samples = frames * channels
        if (bitDepth == 16) return pcm.copyOfRange(offset, offset + samples * 2)
        val out = ByteArray(samples * 3)
        for (i in 0 until samples) {
            out[i * 3] = 0
            out[i * 3 + 1] = pcm[offset + i * 2]
            out[i * 3 + 2] = pcm[offset + i * 2 + 1]
        }
        return out
    }
}

/**
 * Minimal streaming FLAC encoder: one frame per chunk, variable-blocksize frames numbered by
 * sample, independent channels, constant / verbatim / fixed-predictor (orders 0–4) subframes with
 * partitioned Rice residuals. 24-bit output carries the 16-bit samples with 8 "wasted" bits, so
 * it costs about the same as 16-bit. Verified bit-exact against libFLAC with a Python prototype
 * of the same algorithm.
 */
class FlacEncoder(
    private val sampleRate: Int,
    private val channels: Int,
    private val bitDepth: Int,
) : AudioEncoder {

    private var sampleNumber = 0L
    private var channel = IntArray(0)
    private var residual = IntArray(0)

    override val codecHeader: String = Base64.encodeToString(streamInfo(), Base64.NO_WRAP)

    private fun streamInfo(): ByteArray {
        val w = BitWriter()
        w.write(16, 16) // min block size
        w.write(MAX_BLOCK, 16)
        w.write(0, 24) // min frame size: unknown
        w.write(0, 24) // max frame size: unknown
        w.write(sampleRate, 20)
        w.write(channels - 1, 3)
        w.write(bitDepth - 1, 5)
        w.writeLong(0, 36) // total samples: unknown (stream)
        repeat(16) { w.write(0, 8) } // MD5: unset
        return byteArrayOf('f'.code.toByte(), 'L'.code.toByte(), 'a'.code.toByte(), 'C'.code.toByte(),
            0x80.toByte(), 0, 0, 34) + w.toByteArray()
    }

    override fun encode(pcm: ByteArray, offset: Int, frames: Int): ByteArray {
        val w = BitWriter()
        // Frame header.
        w.write(0x3FFE, 14)
        w.write(0, 1)
        w.write(1, 1) // variable blocksize: the header carries the sample number
        w.write(7, 4) // block size: 16-bit (n-1) after the number
        w.write(rateCode(sampleRate), 4)
        w.write(channels - 1, 4) // independent channels
        w.write(if (bitDepth == 24) 6 else 4, 3)
        w.write(0, 1)
        w.writeBytes(utf8Number(sampleNumber))
        w.write(frames - 1, 16)
        w.write(crc8(w.bytes(), w.byteCount), 8)

        val wasted = if (bitDepth == 24) 8 else 0
        if (channel.size < frames) channel = IntArray(frames)
        for (c in 0 until channels) {
            for (i in 0 until frames) {
                val o = offset + (i * channels + c) * 2
                // Shifting 16-bit up by 8 and back down by `wasted` leaves the 16-bit value.
                channel[i] = ((pcm[o + 1].toInt() shl 8) or (pcm[o].toInt() and 0xFF)).toShort().toInt()
            }
            subframe(w, channel, frames, bitDepth, wasted)
        }
        w.alignToByte()
        val crc = crc16(w.bytes(), w.byteCount)
        w.write(crc, 16)
        sampleNumber += frames
        return w.toByteArray()
    }

    private fun subframe(w: BitWriter, x: IntArray, n: Int, bps: Int, wasted: Int) {
        val eb = bps - wasted
        var constant = true
        for (i in 1 until n) if (x[i] != x[0]) { constant = false; break }
        if (constant) {
            subframeHeader(w, 0, wasted)
            w.write(x[0] and mask(eb), eb)
            return
        }
        // Pick the cheapest fixed predictor order.
        var bestBits = Long.MAX_VALUE
        var bestOrder = -1
        var bestPlan: RicePlan? = null
        for (order in 0..4) {
            if (order >= n) break
            computeResiduals(x, n, order)
            val plan = ricePlan(n, order) ?: continue
            val bits = plan.bits + order.toLong() * eb
            if (bits < bestBits) {
                bestBits = bits
                bestOrder = order
                bestPlan = plan
            }
        }
        if (bestPlan == null || bestBits >= n.toLong() * eb) {
            subframeHeader(w, 1, wasted) // verbatim
            for (i in 0 until n) w.write(x[i] and mask(eb), eb)
            return
        }
        computeResiduals(x, n, bestOrder)
        subframeHeader(w, 8 or bestOrder, wasted)
        for (i in 0 until bestOrder) w.write(x[i] and mask(eb), eb)
        w.write(0, 2) // Rice, 4-bit parameters
        w.write(bestPlan.partitionOrder, 4)
        val part = n shr bestPlan.partitionOrder
        var start = 0
        for (p in 0 until (1 shl bestPlan.partitionOrder)) {
            val count = part - if (p == 0) bestOrder else 0
            val k = bestPlan.params[p]
            w.write(k, 4)
            for (i in start until start + count) {
                val u = zigzag(residual[i])
                w.unary(u ushr k)
                if (k > 0) w.write(u and mask(k), k)
            }
            start += count
        }
    }

    private fun subframeHeader(w: BitWriter, type: Int, wasted: Int) {
        w.write(0, 1)
        w.write(type, 6)
        if (wasted > 0) {
            w.write(1, 1)
            w.unary(wasted - 1)
        } else {
            w.write(0, 1)
        }
    }

    /** Fills [residual] with n - order residuals of the fixed predictor of [order]. */
    private fun computeResiduals(x: IntArray, n: Int, order: Int) {
        if (residual.size < n) residual = IntArray(n)
        var j = 0
        for (i in order until n) {
            val prediction = when (order) {
                0 -> 0
                1 -> x[i - 1]
                2 -> 2 * x[i - 1] - x[i - 2]
                3 -> 3 * x[i - 1] - 3 * x[i - 2] + x[i - 3]
                else -> 4 * x[i - 1] - 6 * x[i - 2] + 4 * x[i - 3] - x[i - 4]
            }
            residual[j++] = x[i] - prediction
        }
    }

    private class RicePlan(val bits: Long, val partitionOrder: Int, val params: IntArray)

    /** Chooses partition order and Rice parameters for the residuals currently in [residual]. */
    private fun ricePlan(n: Int, order: Int): RicePlan? {
        var best: RicePlan? = null
        for (po in 0..MAX_PARTITION_ORDER) {
            if (n % (1 shl po) != 0) break
            val part = n shr po
            if (part <= order) break
            val params = IntArray(1 shl po)
            var total = 0L
            var start = 0
            for (p in 0 until (1 shl po)) {
                val count = part - if (p == 0) order else 0
                var sum = 0L
                for (i in start until start + count) sum += zigzag(residual[i]).toLong()
                // Estimate k from the mean, then try its neighbours exactly.
                val mean = if (count > 0) sum / count else 0
                val guess = if (mean > 0) (63 - java.lang.Long.numberOfLeadingZeros(mean)).coerceIn(0, 14) else 0
                var bestK = guess
                var bestBits = Long.MAX_VALUE
                for (k in maxOf(0, guess - 1)..minOf(14, guess + 1)) {
                    var bits = count.toLong() * (k + 1)
                    for (i in start until start + count) bits += (zigzag(residual[i]) ushr k).toLong()
                    if (bits < bestBits) {
                        bestBits = bits
                        bestK = k
                    }
                }
                params[p] = bestK
                total += bestBits + 4
                start += count
            }
            if (best == null || total < best.bits) best = RicePlan(total, po, params)
        }
        return best
    }

    private class BitWriter {
        private var buf = ByteArray(4096)
        var byteCount = 0
            private set
        private var acc = 0
        private var nbits = 0

        fun write(value: Int, bits: Int) {
            for (i in bits - 1 downTo 0) bit((value ushr i) and 1)
        }

        fun writeLong(value: Long, bits: Int) {
            for (i in bits - 1 downTo 0) bit(((value ushr i) and 1L).toInt())
        }

        fun writeBytes(bytes: ByteArray) = bytes.forEach { write(it.toInt() and 0xFF, 8) }

        fun unary(zeros: Int) {
            repeat(zeros) { bit(0) }
            bit(1)
        }

        private fun bit(b: Int) {
            acc = (acc shl 1) or b
            if (++nbits == 8) {
                if (byteCount == buf.size) buf = buf.copyOf(buf.size * 2)
                buf[byteCount++] = acc.toByte()
                acc = 0
                nbits = 0
            }
        }

        fun alignToByte() {
            while (nbits != 0) bit(0)
        }

        fun bytes(): ByteArray = buf

        fun toByteArray(): ByteArray = buf.copyOf(byteCount)
    }

    private companion object {
        /** 150 ms at 192 kHz fits; chunks are never longer. */
        const val MAX_BLOCK = 28_800
        const val MAX_PARTITION_ORDER = 4

        fun mask(bits: Int): Int = if (bits >= 32) -1 else (1 shl bits) - 1

        fun zigzag(v: Int): Int = if (v >= 0) v shl 1 else ((-v) shl 1) - 1

        fun rateCode(rate: Int): Int = when (rate) {
            88_200 -> 1; 176_400 -> 2; 192_000 -> 3; 8_000 -> 4; 16_000 -> 5; 22_050 -> 6
            24_000 -> 7; 32_000 -> 8; 44_100 -> 9; 48_000 -> 10; 96_000 -> 11
            else -> 0 // from STREAMINFO
        }

        fun utf8Number(value: Long): ByteArray {
            if (value < 0x80) return byteArrayOf(value.toByte())
            var n = 2
            while (value >= (1L shl (5 * n + 1))) n++
            val out = ByteArray(n)
            var v = value
            for (i in n - 1 downTo 1) {
                out[i] = (0x80 or (v and 0x3F).toInt()).toByte()
                v = v ushr 6
            }
            out[0] = (((0xFF shl (8 - n)) and 0xFF) or v.toInt()).toByte()
            return out
        }

        fun crc8(data: ByteArray, len: Int): Int {
            var c = 0
            for (i in 0 until len) {
                c = c xor (data[i].toInt() and 0xFF)
                repeat(8) { c = if (c and 0x80 != 0) ((c shl 1) xor 0x07) and 0xFF else (c shl 1) and 0xFF }
            }
            return c
        }

        fun crc16(data: ByteArray, len: Int): Int {
            var c = 0
            for (i in 0 until len) {
                c = c xor ((data[i].toInt() and 0xFF) shl 8)
                repeat(8) { c = if (c and 0x8000 != 0) ((c shl 1) xor 0x8005) and 0xFFFF else (c shl 1) and 0xFFFF }
            }
            return c
        }
    }
}
