package code.name.monkey.retromusic.sendspin

import android.util.Log
import java.nio.ByteBuffer
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/** What a visualizer client asked for in `client/state` (spec: visualizer object). */
data class VisualizerConfig(
    val types: Set<String>,
    val rateMax: Int,
    val bins: Int,
    /** 'mel' | 'log' | 'lin' */
    val scale: String,
    val fMin: Int,
    val fMax: Int,
) {
    /** What this server streams: no `beat` (no beat tracker), periodic rate capped. */
    fun streamed(): VisualizerConfig = copy(
        types = types.intersect(SUPPORTED),
        rateMax = rateMax.coerceIn(1, VisualizerAnalyzer.FRAME_RATE),
        bins = bins.coerceIn(1, MAX_BINS),
    )

    companion object {
        val SUPPORTED = setOf("loudness", "f_peak", "spectrum", "peak")
        const val MAX_BINS = 256
    }
}

/**
 * One analysis frame of the group's audio, shared by every visualizer client.
 *
 * [power] is the A-weighted one-sided power spectrum, normalized so a full-scale sine in one bin
 * band sums to 1 (0 dB).
 */
class VisualizerFrame(
    val timestampUs: Long,
    val power: FloatArray,
    val binHz: Float,
    val loudnessDb: Float,
    val peakHz: Float,
    val peakDb: Float,
    /** Onset strength 1..255, or 0 when this frame has no `peak` event. */
    val onset: Int,
)

/**
 * Audio features for the visualizer role, computed from the PCM the group streams: a Hann
 * windowed FFT at [FRAME_RATE] frames per second, A-weighted and dB-scaled per the spec
 * (−60 dB → 0, 0 dB → 65535), plus live energy-onset (`peak`) detection by spectral flux.
 *
 * Not thread-safe; the streamer calls it from its own thread.
 */
class VisualizerAnalyzer {
    private var sampleRate = 0
    private var n = 0
    private var window = FloatArray(0)
    private var aWeight = FloatArray(0)
    private var ring = FloatArray(0)
    private var ringPos = 0
    private var filled = 0
    private var hop = 0
    private var sinceHop = 0
    private var re = DoubleArray(0)
    private var im = DoubleArray(0)
    private var prevLog = FloatArray(0)
    private val fluxHistory = ArrayDeque<Float>()
    private var lastOnsetUs = Long.MIN_VALUE

    fun reset() {
        ringPos = 0
        filled = 0
        sinceHop = 0
        ring.fill(0f)
        prevLog.fill(0f)
        fluxHistory.clear()
        lastOnsetUs = Long.MIN_VALUE
    }

    private fun configure(rate: Int) {
        Log.d("VisualizerAnalyzer", "Configuring analyzer for ${rate}Hz")
        sampleRate = rate
        n = if (rate > 32_000) 2048 else 1024
        window = FloatArray(n) { (0.5 - 0.5 * cos(2 * PI * it / n)).toFloat() }
        val bins = n / 2 + 1
        aWeight = FloatArray(bins) { k -> aWeightGain(k.toDouble() * rate / n).toFloat() }
        ring = FloatArray(n)
        re = DoubleArray(n)
        im = DoubleArray(n)
        prevLog = FloatArray(bins)
        hop = rate / FRAME_RATE
        reset()
    }

    /**
     * Feeds [frames] frames of interleaved 16-bit PCM whose first frame plays at
     * [timestampUs]; emits a frame every 1/[FRAME_RATE] s of audio.
     */
    fun process(
        pcm: ByteArray,
        offset: Int,
        frames: Int,
        channels: Int,
        rate: Int,
        timestampUs: Long,
        emit: (VisualizerFrame) -> Unit,
    ) {
        if (rate <= 0 || channels <= 0) return
        if (rate != sampleRate) configure(rate)
        var o = offset
        for (i in 0 until frames) {
            var sum = 0
            for (c in 0 until channels) {
                sum += ((pcm[o + 1].toInt() shl 8) or (pcm[o].toInt() and 0xFF)).toShort().toInt()
                o += 2
            }
            ring[ringPos] = sum / (channels * 32768f)
            ringPos = (ringPos + 1) % n
            if (filled < n) filled++
            if (++sinceHop >= hop) {
                sinceHop = 0
                if (filled == n) {
                    // Window centre, in the server's clock.
                    val centreUs = timestampUs + (i + 1 - n / 2) * 1_000_000L / rate
                    emit(analyze(centreUs))
                }
            }
        }
    }

    private fun analyze(timestampUs: Long): VisualizerFrame {
        for (i in 0 until n) {
            re[i] = (ring[(ringPos + i) % n] * window[i]).toDouble()
            im[i] = 0.0
        }
        fft(re, im)
        val bins = n / 2 + 1
        val power = FloatArray(bins)
        // Full-scale sine with a Hann window: one-sided Σ|X|² = 3N²/32.
        val norm = 32.0 / (3.0 * n * n)
        var total = 0.0
        var peakK = 0
        var peakP = 0f
        var flux = 0f
        val minK = max(1, (20.0 * n / sampleRate).toInt())
        for (k in 0 until bins) {
            val mag2 = re[k] * re[k] + im[k] * im[k]
            val p = (mag2 * aWeight[k] * aWeight[k] * norm).toFloat()
            power[k] = p
            total += p
            if (k >= minK && p > peakP) {
                peakP = p
                peakK = k
            }
            // Spectral flux on log power for onsets.
            val lg = ln(1f + 1e4f * p)
            val d = lg - prevLog[k]
            if (d > 0) flux += d
            prevLog[k] = lg
        }
        val loudness = db(total)
        var peakHz = 0f
        var peakDb = SILENCE_DB
        if (peakK > 0 && db(peakP.toDouble()) > SILENCE_DB) {
            // Parabolic interpolation around the peak bin.
            val a = if (peakK > 0) power[peakK - 1] else 0f
            val c = if (peakK + 1 < bins) power[peakK + 1] else 0f
            val denom = a - 2 * peakP + c
            val shift = if (denom != 0f) (0.5f * (a - c) / denom).coerceIn(-0.5f, 0.5f) else 0f
            peakHz = (peakK + shift) * sampleRate / n.toFloat()
            peakDb = db((a + peakP + c).toDouble())
        }
        return VisualizerFrame(timestampUs, power, sampleRate / n.toFloat(), loudness, peakHz, peakDb,
            detectOnset(flux, loudness, timestampUs))
    }

    private fun detectOnset(flux: Float, loudnessDb: Float, timestampUs: Long): Int {
        val mean = if (fluxHistory.isEmpty()) 0f else fluxHistory.sum() / fluxHistory.size
        var variance = 0f
        for (f in fluxHistory) variance += (f - mean) * (f - mean)
        val sd = if (fluxHistory.isEmpty()) 0f else sqrt(variance / fluxHistory.size)
        fluxHistory.addLast(flux)
        if (fluxHistory.size > ONSET_HISTORY) fluxHistory.removeFirst()
        if (fluxHistory.size < ONSET_HISTORY / 2 || loudnessDb < ONSET_MIN_DB) return 0
        val threshold = mean + 1.5f * sd + 1f
        if (flux <= threshold) return 0
        if (lastOnsetUs != Long.MIN_VALUE && timestampUs - lastOnsetUs < ONSET_GAP_US) return 0
        lastOnsetUs = timestampUs
        return (((flux - threshold) / (threshold + 1e-3f)) * 255f).toInt().coerceIn(1, 255)
    }

    companion object {
        const val FRAME_RATE = 60
        private const val SILENCE_DB = -60f
        private const val ONSET_HISTORY = 30
        private const val ONSET_MIN_DB = -50f
        private const val ONSET_GAP_US = 100_000L

        const val TYPE_LOUDNESS = 16
        const val TYPE_F_PEAK = 18
        const val TYPE_SPECTRUM = 19
        const val TYPE_PEAK = 20

        fun db(power: Double): Float = if (power <= 1e-12) -120f else (10 * log10(power)).toFloat()

        /** Spec scaling: −60 dB → 0, 0 dB → 65535, linear in between. */
        fun scale(db: Float): Int = (((db + 60f) / 60f).coerceIn(0f, 1f) * 65535f).toInt()

        /** IEC 61672 A-weighting as a linear amplitude gain (≈1 at 1 kHz). */
        fun aWeightGain(f: Double): Double {
            if (f <= 0) return 0.0
            val f2 = f * f
            val ra = (12194.0 * 12194.0 * f2 * f2) /
                ((f2 + 20.6 * 20.6) * sqrt((f2 + 107.7 * 107.7) * (f2 + 737.9 * 737.9)) * (f2 + 12194.0 * 12194.0))
            return ra * 10.0.pow(2.0 / 20.0)
        }

        /** In-place iterative radix-2 FFT. */
        fun fft(re: DoubleArray, im: DoubleArray) {
            val n = re.size
            var j = 0
            for (i in 1 until n) {
                var bit = n shr 1
                while (j and bit != 0) {
                    j = j xor bit
                    bit = bit shr 1
                }
                j = j xor bit
                if (i < j) {
                    var t = re[i]; re[i] = re[j]; re[j] = t
                    t = im[i]; im[i] = im[j]; im[j] = t
                }
            }
            var len = 2
            while (len <= n) {
                val ang = -2 * PI / len
                val wr = cos(ang)
                val wi = sin(ang)
                var i = 0
                while (i < n) {
                    var cr = 1.0
                    var ci = 0.0
                    for (k in 0 until len / 2) {
                        val ar = re[i + k + len / 2] * cr - im[i + k + len / 2] * ci
                        val ai = re[i + k + len / 2] * ci + im[i + k + len / 2] * cr
                        re[i + k + len / 2] = re[i + k] - ar
                        im[i + k + len / 2] = im[i + k] - ai
                        re[i + k] += ar
                        im[i + k] += ai
                        val ncr = cr * wr - ci * wi
                        ci = cr * wi + ci * wr
                        cr = ncr
                    }
                    i += len
                }
                len = len shl 1
            }
        }
    }
}

/**
 * Turns shared [VisualizerFrame]s into one client's binary messages: its types, its periodic
 * rate, and its spectrum bins (mel/log/lin bands between f_min and f_max).
 */
class VisualizerEncoder(val config: VisualizerConfig) {
    private val periodUs = 1_000_000L / config.rateMax
    private var lastPeriodicUs = Long.MIN_VALUE
    private var edges: FloatArray? = null
    private var edgesBinHz = 0f

    /** Calls [send] with (message type, timestamp, data) for every message due in [frame]. */
    fun encode(frame: VisualizerFrame, send: (Int, Long, ByteArray) -> Unit) {
        val types = config.types
        if ("peak" in types && frame.onset > 0) {
            send(VisualizerAnalyzer.TYPE_PEAK, frame.timestampUs, byteArrayOf(frame.onset.toByte()))
        }
        // Periodic types share one decimation clock so a client gets them in step.
        if (lastPeriodicUs != Long.MIN_VALUE && frame.timestampUs - lastPeriodicUs < periodUs - PERIOD_SLACK_US) return
        lastPeriodicUs = frame.timestampUs
        if ("loudness" in types) {
            send(VisualizerAnalyzer.TYPE_LOUDNESS, frame.timestampUs, u16(VisualizerAnalyzer.scale(frame.loudnessDb)))
        }
        if ("f_peak" in types) {
            val amp = VisualizerAnalyzer.scale(frame.peakDb)
            val freq = if (amp == 0) 0 else frame.peakHz.toInt().coerceIn(1, 65535)
            send(VisualizerAnalyzer.TYPE_F_PEAK, frame.timestampUs,
                ByteBuffer.allocate(4).putShort(freq.toShort()).putShort((if (freq == 0) 0 else amp).toShort()).array())
        }
        if ("spectrum" in types) send(VisualizerAnalyzer.TYPE_SPECTRUM, frame.timestampUs, spectrum(frame))
    }

    /** A stream restart or clear: the next frame is sent regardless of the rate. */
    fun reset() {
        lastPeriodicUs = Long.MIN_VALUE
    }

    private fun spectrum(frame: VisualizerFrame): ByteArray {
        val e = bandEdges(frame.binHz, frame.binHz * (frame.power.size - 1))
        val out = ByteBuffer.allocate(config.bins * 2)
        val p = frame.power
        for (b in 0 until config.bins) {
            val lo = e[b] / frame.binHz
            val hi = e[b + 1] / frame.binHz
            var kLo = kotlin.math.ceil(lo).toInt()
            val kHi = kotlin.math.floor(hi).toInt()
            var sum = 0.0
            if (kHi < kLo) {
                // Narrower than an FFT bin: take the nearest one.
                kLo = ((lo + hi) / 2).toInt().coerceIn(0, p.size - 1)
                sum = p[kLo].toDouble()
            } else {
                for (k in kLo.coerceAtLeast(0)..kHi.coerceAtMost(p.size - 1)) sum += p[k]
            }
            out.putShort(VisualizerAnalyzer.scale(VisualizerAnalyzer.db(sum)).toShort())
        }
        return out.array()
    }

    private fun bandEdges(binHz: Float, nyquist: Float): FloatArray {
        edges?.takeIf { edgesBinHz == binHz }?.let { return it }
        val fMin = config.fMin.toFloat().coerceAtLeast(1f)
        val fMax = config.fMax.toFloat().coerceIn(fMin + 1f, max(fMin + 1f, nyquist))
        val count = config.bins
        val result = FloatArray(count + 1) { i ->
            val t = i / count.toFloat()
            when (config.scale) {
                "lin" -> fMin + (fMax - fMin) * t
                "log" -> 10f.pow(log10(fMin) + (log10(fMax) - log10(fMin)) * t)
                else -> {
                    val mMin = mel(fMin)
                    val mMax = mel(fMax)
                    invMel(mMin + (mMax - mMin) * t)
                }
            }
        }
        edges = result
        edgesBinHz = binHz
        return result
    }

    private fun mel(f: Float) = (2595.0 * log10(1.0 + f / 700.0)).toFloat()
    private fun invMel(m: Float) = (700.0 * (10.0.pow(m / 2595.0) - 1.0)).toFloat()
    private fun u16(v: Int) = ByteBuffer.allocate(2).putShort(v.toShort()).array()

    private companion object {
        /** Frames come every 1/60 s; allow a little jitter when decimating. */
        const val PERIOD_SLACK_US = 2_000L
    }
}
