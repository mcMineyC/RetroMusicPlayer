package code.name.monkey.retromusic.sendspin

import android.os.Process
import android.util.Log

/** A block of PCM in the group's layout, with where it sits in the media timeline. */
class PcmBlock(
    /** Interleaved 16-bit little-endian PCM. */
    val data: ByteArray,
    /** Media position of the first frame, in µs from the start of its track. */
    val positionUs: Long,
    /** Changes when the block belongs to the next track (gapless transition). */
    val track: Int,
)

/** Produces PCM in the layout the streamer asks for. Called on the streamer thread only. */
interface PcmSource {
    /** Called whenever the group's PCM layout (rate, channels) is (re)chosen. */
    fun setOutputFormat(format: SendspinFormat)

    /**
     * Returns the next block of about [frames] frames, [NOT_READY] if nothing is available yet,
     * or [END] when the source has finished (no next track).
     */
    fun read(frames: Int): PcmBlock?

    companion object {
        val NOT_READY: PcmBlock? = null
        val END = PcmBlock(ByteArray(0), 0, -1)
    }
}

/**
 * Sends a [PcmSource] in real time to a group of Sendspin players on one shared timeline: each
 * player gets its own format and encoder, the startup lead is the largest any player needs,
 * every player's buffer capacity is respected, a pause ends the streams (unplayed audio is kept
 * and re-sent on resume), a seek clears them, and a player that joins mid-stream gets only
 * future audio, so it starts in sync.
 *
 * The source produces one PCM layout (the first player's format); players that negotiated
 * another rate or channel count get a per-player conversion.
 *
 * Runs its own thread. Public methods are thread-safe.
 */
class PcmStreamer(
    private val source: PcmSource,
    /** How far ahead of the play head to keep audio queued. */
    private val targetAheadUs: Long,
    private val events: Events,
) {
    interface Events {
        /** The first block of a new [track] started playing on the speakers. */
        fun onTrackStarted(track: Int) {}
        /** The source ended and everything sent has played. */
        fun onEnded() {}
    }

    /** A chunk on the shared timeline. */
    private class Sent(val timestampUs: Long, val durationUs: Long, val block: PcmBlock)

    /** A chunk as accounted against one player's buffer. */
    private class Accounted(val timestampUs: Long, val durationUs: Long, val wireBytes: Int)

    private inner class Target(val connection: SendspinConnection) {
        /** Plays audio; false for a client in the group for its visualizer only. */
        val player: Boolean get() = connection.playerActive
        var visualizer: VisualizerEncoder? = null
        var format: SendspinFormat? = null
        var encoder: AudioEncoder? = null
        /** Non-null when this player's layout differs from the group's. */
        var converter: PcmConverter? = null
        var streamActive = false
        val accounted = ArrayDeque<Accounted>()
        private var shorts = ShortArray(0)
        private val converted = PcmBuffer()

        val outputDelayUs: Long get() = (connection.playerState?.outputDelayMs ?: 0) * 1000L

        val leadUs: Long
            get() {
                val s = connection.playerState
                val leadMs = maxOf(s?.minBufferMs ?: 0, s?.requiredLeadTimeMs ?: 0, MIN_LEAD_MS)
                return (leadMs + (s?.outputDelayMs ?: 0)) * 1000L
            }

        val ready: Boolean get() = if (player) connection.isPlayerReady else connection.isStreamable

        fun buffered(): Int = accounted.sumOf { it.wireBytes }

        fun prune(now: Long) {
            val delay = outputDelayUs
            while (accounted.isNotEmpty() && accounted.first().timestampUs + accounted.first().durationUs - delay <= now) {
                accounted.removeFirst()
            }
        }

        fun choose(groupLayout: SendspinFormat?): SendspinFormat? {
            val c = connection
            c.playerState?.preferredFormat?.takeIf { AudioEncoder.canProduce(it) }?.let { return it }
            val producible = c.supportedFormats.filter { AudioEncoder.canProduce(it) }
            // Prefer the group's layout to avoid a second resampling, else the client's order.
            return producible.firstOrNull {
                groupLayout != null && it.sampleRate == groupLayout.sampleRate && it.channels == groupLayout.channels
            } ?: producible.firstOrNull()
        }

        fun apply(f: SendspinFormat, groupLayout: SendspinFormat) {
            format = f
            encoder = AudioEncoder.create(f)
            converter = if (f.sampleRate == groupLayout.sampleRate && f.channels == groupLayout.channels) null
            else PcmConverter(f.sampleRate, f.channels)
        }

        /** Encodes [frames] frames of group PCM at [offset] for this player. */
        fun encode(pcm: ByteArray, offset: Int, frames: Int, groupLayout: SendspinFormat): ByteArray? {
            val enc = encoder ?: return null
            val conv = converter ?: return enc.encode(pcm, offset, frames)
            val samples = frames * groupLayout.channels
            if (shorts.size < samples) shorts = ShortArray(samples)
            for (i in 0 until samples) {
                val o = offset + i * 2
                shorts[i] = ((pcm[o + 1].toInt() shl 8) or (pcm[o].toInt() and 0xFF)).toShort()
            }
            conv.convert(shorts, frames, groupLayout.sampleRate, groupLayout.channels, converted)
            val f = format!!
            val outFrames = converted.size / f.pcmFrameBytes
            if (outFrames == 0) return ByteArray(0)
            val bytes = converted.take(outFrames * f.pcmFrameBytes)
            return enc.encode(bytes, 0, outFrames)
        }
    }

    private val lock = Object()
    private val targets = ArrayList<Target>()
    /** Rate/channels the source produces; the first player's format. */
    private var layout: SendspinFormat? = null
    private var playing = false
    /** True while the shared timeline runs (some player is streaming). */
    private var timelineActive = false
    private var nextTimestampUs = 0L
    private val timeline = ArrayDeque<Sent>()
    private val requeued = ArrayDeque<PcmBlock>()
    private var endReported = false
    private var lastTrackReported = Int.MIN_VALUE
    /** Position to report while nothing is playing. */
    private var idlePositionUs = 0L
    private var released = false
    /** Live audio (a Sendspin source) playing instead of [source] while set. */
    private var override: PcmSource? = null
    private var overrideAheadUs = 0L
    private val analyzer = VisualizerAnalyzer()
    /** Analysed frames not yet displayed, for visualizer clients that join a running stream. */
    private val visualHistory = ArrayDeque<VisualizerFrame>()

    init {
        Thread(::loop, "sendspin-stream").apply {
            isDaemon = true
            start()
        }
    }

    /**
     * Adds a group member that streams on the timeline: a player (once it reported its player
     * state) and/or a visualizer client.
     */
    fun addTarget(connection: SendspinConnection): Unit = synchronized(lock) {
        if (!connection.playerActive && !connection.visualizerActive) return
        if (targets.any { it.connection === connection }) return
        Log.d(TAG, "Adding target: ${connection.clientName}")
        targets += Target(connection)
        lock.notifyAll()
    }

    /** Removes a player; with no players left, unplayed audio is kept for the next one. */
    fun removeTarget(connection: SendspinConnection): Unit = synchronized(lock) {
        val target = targets.firstOrNull { it.connection === connection } ?: return
        Log.d(TAG, "Removing target: ${connection.clientName}")
        targets.remove(target)
        if (targets.none { it.streamActive && it.player }) {
            Log.d(TAG, "No more active players, pausing timeline")
            requeueUnplayed(includeAll = true)
            timelineActive = false
        }
        if (targets.none { it.player }) {
            Log.d(TAG, "No players left, clearing layout")
            layout = null
        }
        lock.notifyAll()
    }

    fun setPlaying(play: Boolean): Unit = synchronized(lock) {
        if (playing == play) return
        Log.d(TAG, "setPlaying: $play")
        if (override != null) {
            // The queue is paused under live audio; only remember the state for later.
            playing = play
            return
        }
        if (!play) {
            idlePositionUs = currentPositionLocked()
            requeueUnplayed(includeAll = false)
            for (t in targets) {
                if (t.streamActive) {
                    Log.d(TAG, "Ending stream for ${t.connection.clientName} (pause)")
                    t.connection.sendStreamEnd()
                }
                t.streamActive = false
                t.accounted.clear()
                t.connection.sendGroupUpdate(false)
            }
            // Re-sent audio is analysed again when playback resumes.
            resetVisuals()
            timelineActive = false
        }
        playing = play
        lock.notifyAll()
    }

    /** Drops everything queued or sent: seek, track jump. [positionUs] is the new position. */
    fun flush(positionUs: Long): Unit = synchronized(lock) {
        Log.d(TAG, "Flushing streamer at ${positionUs / 1000}ms")
        if (override != null) {
            // Live audio owns the streams; just forget the queue's unplayed audio.
            requeued.clear()
            idlePositionUs = positionUs
            endReported = false
            return
        }
        timeline.clear()
        requeued.clear()
        endReported = false
        // A jump is not a gapless transition: don't report the new track as "went to next".
        lastTrackReported = Int.MIN_VALUE
        idlePositionUs = positionUs
        val now = SendspinConnection.nowUs()
        for (t in targets) {
            t.accounted.clear()
            if (t.streamActive) t.connection.sendStreamClear()
        }
        resetVisuals()
        if (timelineActive) nextTimestampUs = now + maxLeadUs()
        lock.notifyAll()
    }

    /** A player's state changed (delay, timing, preferred format). */
    fun onPlayerStateChanged(connection: SendspinConnection): Unit = synchronized(lock) {
        val t = targets.firstOrNull { it.connection === connection } ?: return
        val group = layout
        if (t.streamActive && group != null) {
            val f = t.choose(group)
            if (f != null && f != t.format) {
                Log.d(TAG, "Format change for ${connection.clientName}: $f")
                // In-place update: the timeline continues; new chunks use the new format.
                t.apply(f, group)
                t.connection.sendStreamStart(f, t.encoder?.codecHeader)
            }
        }
        lock.notifyAll()
    }

    /**
     * Plays [live] (a source's audio, [aheadUs] queued ahead) instead of the queue, or goes back
     * to the queue with null. Either way the current streams end and fresh ones start, and the
     * queue's unplayed audio is kept for when it resumes.
     */
    fun setOverride(live: PcmSource?, aheadUs: Long): Unit = synchronized(lock) {
        if (override === live) return
        Log.d(TAG, "setOverride: ${if (live != null) "active" else "inactive"}")
        for (t in targets) {
            if (t.streamActive) t.connection.sendStreamEnd()
            t.streamActive = false
            t.accounted.clear()
        }
        if (override == null) {
            idlePositionUs = currentPositionLocked()
            requeueUnplayed(includeAll = false)
        } else {
            timeline.clear()
        }
        resetVisuals()
        timelineActive = false
        lastTrackReported = Int.MIN_VALUE
        endReported = false
        override = live
        overrideAheadUs = aheadUs
        layout?.let { live?.setOutputFormat(it) }
        lock.notifyAll()
    }

    /** A visualizer client changed what it wants; an active stream is updated in place. */
    fun onVisualizerConfigChanged(connection: SendspinConnection): Unit = synchronized(lock) {
        val t = targets.firstOrNull { it.connection === connection } ?: return
        if (!t.streamActive) return
        val config = connection.visualizerConfig?.streamed() ?: return
        if (t.visualizer?.config == config) return
        Log.d(TAG, "Visualizer config changed for ${connection.clientName}")
        t.visualizer = VisualizerEncoder(config)
        connection.sendVisualizerStreamStart(config)
    }

    val positionUs: Long get() = synchronized(lock) { currentPositionLocked() }

    fun release(): Unit = synchronized(lock) {
        if (released) return
        Log.d(TAG, "Releasing streamer")
        for (t in targets) if (t.streamActive) runCatching { t.connection.sendStreamEnd() }
        targets.clear()
        released = true
        lock.notifyAll()
    }

    // -------------------------------------------------------------------------------------

    private fun maxLeadUs(): Long = targets.filter { it.player && it.connection.isPlayerReady }.maxOfOrNull { it.leadUs }
        ?: (MIN_LEAD_MS * 1000L)

    private fun resetVisuals() {
        analyzer.reset()
        visualHistory.clear()
        targets.forEach { it.visualizer?.reset() }
    }

    /** Analyses one chunk on the timeline and sends the frames to the visualizer clients. */
    private fun visualize(pcm: ByteArray, offset: Int, frames: Int, group: SendspinFormat, timestampUs: Long, streaming: List<Target>) {
        val clients = streaming.filter { it.visualizer != null }
        if (clients.isEmpty()) return
        analyzer.process(pcm, offset, frames, group.channels, group.sampleRate, timestampUs) { frame ->
            visualHistory.addLast(frame)
            for (t in clients) t.visualizer!!.encode(frame) { type, ts, data -> t.connection.sendVisualizer(type, ts, data) }
        }
        val now = SendspinConnection.nowUs()
        while (visualHistory.isNotEmpty() && visualHistory.first().timestampUs <= now) visualHistory.removeFirst()
    }

    private fun currentPositionLocked(): Long {
        if (!playing || timeline.isEmpty() || override != null) {
            return requeued.firstOrNull()?.positionUs ?: idlePositionUs
        }
        // Clients start output early by their output delay, so a chunk is heard at its timestamp.
        val heard = SendspinConnection.nowUs()
        val chunk = timeline.lastOrNull { it.timestampUs <= heard } ?: return timeline.first().block.positionUs
        return chunk.block.positionUs + (heard - chunk.timestampUs).coerceAtMost(chunk.durationUs)
    }

    private fun requeueUnplayed(includeAll: Boolean) {
        val now = SendspinConnection.nowUs()
        val unplayed = timeline.filter { includeAll || it.timestampUs + it.durationUs > now }
        if (unplayed.isNotEmpty()) Log.d(TAG, "Requeuing ${unplayed.size} unplayed chunks")
        for (i in unplayed.indices.reversed()) requeued.addFirst(unplayed[i].block)
        timeline.clear()
    }

    private fun loop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        while (true) {
            synchronized(lock) {
                if (released) return
                val waitMs = try {
                    step()
                } catch (e: Exception) {
                    Log.w(TAG, "Streaming step failed", e)
                    50L
                }
                if (waitMs > 0) lock.wait(waitMs)
            }
        }
    }

    /** Starts the streams for a ready member; late joiners get the queued future data. */
    private fun startTarget(t: Target, group: SendspinFormat, now: Long) {
        Log.d(TAG, "Starting streams for ${t.connection.clientName}")
        t.connection.sendGroupUpdate(true)
        t.connection.visualizerConfig?.streamed()?.takeIf { t.connection.visualizerActive }?.let { config ->
            t.visualizer = VisualizerEncoder(config)
            t.connection.sendVisualizerStreamStart(config)
            if (timelineActive) {
                val v = t.visualizer!!
                for (frame in visualHistory) v.encode(frame) { type, ts, data -> t.connection.sendVisualizer(type, ts, data) }
            }
        }
        t.streamActive = true
        if (!t.player) return
        val f = t.choose(group) ?: return
        t.apply(f, group)
        t.accounted.clear()
        t.connection.sendStreamStart(f, t.encoder?.codecHeader)
        if (!timelineActive) return
        // Joining a running stream: only audio far enough in the future for this player.
        val earliest = now + t.leadUs
        var caughtUp = 0
        for (s in timeline) {
            if (s.timestampUs < earliest) continue
            val frames = s.block.data.size / group.pcmFrameBytes
            val payload = t.encode(s.block.data, 0, frames, group) ?: continue
            if (payload.isEmpty()) continue
            if (t.buffered() + payload.size + 13 > t.connection.bufferCapacity) break
            if (!t.connection.sendAudio(s.timestampUs, payload, 0, payload.size)) break
            t.accounted.addLast(Accounted(s.timestampUs, s.durationUs, payload.size + 13))
            caughtUp++
        }
        if (caughtUp > 0) Log.d(TAG, "Sent $caughtUp future chunks to late-joining ${t.connection.clientName}")
    }

    /** One scheduling pass. Returns how long to wait before the next. */
    private fun step(): Long {
        val live = override
        if (!playing && live == null) return IDLE_WAIT_MS
        val ready = targets.filter { it.ready }
        if (ready.isEmpty()) return IDLE_WAIT_MS
        val now = SendspinConnection.nowUs()

        // The group's PCM layout follows the first player (a visualizer-only group: 48k stereo).
        var group = layout
        if (group == null) {
            group = ready.firstOrNull { it.player }?.choose(null) ?: SendspinFormat("pcm", 2, 48_000, 16)
            Log.d(TAG, "Group layout chosen: $group")
            layout = group
            source.setOutputFormat(group)
            live?.setOutputFormat(group)
            requeued.clear()
        }

        for (t in ready) if (!t.streamActive) startTarget(t, group, now)
        if (!timelineActive) {
            Log.d(TAG, "Timeline starting")
            timelineActive = true
            nextTimestampUs = now + maxLeadUs()
            timeline.clear()
        }
        val streaming = ready.filter { it.streamActive }
        if (streaming.isEmpty()) return IDLE_WAIT_MS

        streaming.forEach { it.prune(now) }
        while (timeline.isNotEmpty() && timeline.first().timestampUs + timeline.first().durationUs <= now) {
            timeline.removeFirst()
        }
        if (live == null) reportTrackChange(now)

        if (nextTimestampUs < now) {
            // Fell behind (stall, slow source): restart the timeline with a fresh lead.
            Log.w(TAG, "Timeline fell behind by ${(now - nextTimestampUs) / 1000}ms, restarting with fresh lead")
            nextTimestampUs = now + maxLeadUs()
        }

        val frameBytes = group.pcmFrameBytes
        val chunkFrames = group.sampleRate * CHUNK_MS / 1000
        val maxBytes = group.sampleRate * MAX_CHUNK_MS / 1000 * frameBytes
        val lead = maxLeadUs()
        val ahead = if (live != null) overrideAheadUs else targetAheadUs
        while (nextTimestampUs - now < ahead + lead) {
            val block = if (live != null) live.read(chunkFrames) else requeued.removeFirstOrNull() ?: source.read(chunkFrames)
            if (block == null) return SOURCE_WAIT_MS
            if (block === PcmSource.END) {
                // Everything sent has been heard.
                if (!endReported && now >= nextTimestampUs) {
                    Log.d(TAG, "Source ended, timeline caught up")
                    endReported = true
                    events.onEnded()
                }
                return IDLE_WAIT_MS
            }
            endReported = false
            // Every player must have room (worst case on the wire) before anything is encoded.
            val full = streaming.filter { it.player }.any { t ->
                val worst = block.data.size / 2 * ((t.format?.bitDepth ?: 16) / 8) + 64
                t.buffered() + worst > t.connection.bufferCapacity
            }
            if (full) {
                // Live audio that doesn't fit is dropped rather than queued: it stays live.
                if (live == null) requeued.addFirst(block)
                break
            }
            // Split oversized blocks so no chunk exceeds 150 ms.
            var offset = 0
            while (offset < block.data.size) {
                val len = minOf(maxBytes, block.data.size - offset)
                val frames = len / frameBytes
                if (frames == 0) break
                val durationUs = frames * 1_000_000L / group.sampleRate
                for (t in streaming) {
                    if (!t.player) continue
                    val payload = t.encode(block.data, offset, frames, group) ?: continue
                    if (payload.isEmpty()) continue
                    if (t.connection.sendAudio(nextTimestampUs, payload, 0, payload.size)) {
                        t.accounted.addLast(Accounted(nextTimestampUs, durationUs, payload.size + 13))
                    }
                }
                val part = if (offset == 0 && len == block.data.size) block else PcmBlock(
                    block.data.copyOfRange(offset, offset + len),
                    block.positionUs + offset / frameBytes * 1_000_000L / group.sampleRate,
                    block.track,
                )
                visualize(block.data, offset, frames, group, nextTimestampUs, streaming)
                timeline.addLast(Sent(nextTimestampUs, durationUs, part))
                nextTimestampUs += durationUs
                offset += len
            }
        }
        return FULL_WAIT_MS
    }

    private fun reportTrackChange(heardUs: Long) {
        val playingChunk = timeline.lastOrNull { it.timestampUs <= heardUs } ?: return
        val track = playingChunk.block.track
        if (track == lastTrackReported) return
        val first = lastTrackReported == Int.MIN_VALUE
        lastTrackReported = track
        if (!first) {
            Log.d(TAG, "New track started on speakers: $track")
            events.onTrackStarted(track)
        }
    }

    companion object {
        private const val TAG = "PcmStreamer"
        const val CHUNK_MS = 40
        private const val MAX_CHUNK_MS = 150
        private const val MIN_LEAD_MS = 250
        private const val IDLE_WAIT_MS = 100L
        private const val SOURCE_WAIT_MS = 10L
        private const val FULL_WAIT_MS = 20L
    }
}
