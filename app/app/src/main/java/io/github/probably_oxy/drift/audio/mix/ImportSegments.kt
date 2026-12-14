package io.github.probably_oxy.drift.audio.mix

import android.content.Context
import android.util.Log
import androidx.core.net.toUri
import io.github.probably_oxy.drift.audio.Segment
import io.github.probably_oxy.drift.audio.pcm.ImportPcmCache
import io.github.probably_oxy.drift.audio.pcm.ImportPlan
import io.github.probably_oxy.drift.audio.pcm.PcmCache
import io.github.probably_oxy.drift.audio.pcm.PcmClip
import io.github.probably_oxy.drift.audio.pcm.PcmData
import io.github.probably_oxy.drift.audio.pcm.PcmStreamDecoder
import io.github.probably_oxy.drift.audio.pcm.StreamResampler
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReferenceArray

/**
 * A user import's segments for the mixer (MIXER_V2_PLAN.md, A2), decoded the
 * way [ImportPlan] says once the files have been probed:
 *
 * - **DISK**: every segment is a CLIP and they fit the import cache together:
 *   decoded once into [ImportPcmCache] (memory-mapped), like a built-in.
 * - **RAM**: CLIPs too big to cache together (a long auto-split file): only the
 *   playing window and one decoded ahead are held, in memory. When the mixer
 *   starts a window ([onPlay]) the others are dropped and another random one
 *   is decoded, so it's ready long before the next crossfade (a window plays
 *   ≥ 40 s; decoding one takes ~0.5 s).
 * - **STREAM**: one long or unknown-length segment (auto-split off): an
 *   [ImportStream], decoded front to back a few chunks ahead.
 *
 * Probing and the first decode run on [first] (a sound starts as soon as
 * possible); everything after on [worker].
 */
internal class ImportSegments(
    private val context: Context,
    private val id: String,
    private val segments: List<Segment>,
    private val cache: ImportPcmCache,
    private val first: Executor,
    private val worker: Executor,
    /** None of the sound's audio could be decoded (any thread). */
    private val onFailed: () -> Unit,
) : DecodingSegments {

    private enum class Mode { DISK, RAM, STREAM }

    private val clips = AtomicReferenceArray<PcmClip?>(segments.size)
    @Volatile private var mode: Mode? = null
    @Volatile private var stream: ImportStream? = null
    @Volatile private var cancelled = false

    /** Segments that failed to decode; skipped from then on. */
    private val bad = java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<Int, Boolean>())

    /** RAM mode: the window being decoded ahead (-1 = none). */
    private val wanted = AtomicInteger(-1)
    @Volatile private var playing = -1

    override val count: Int get() = segments.size
    override fun clip(index: Int): PcmClip? = clips.get(index)
    override fun stream(index: Int): PcmStream? = stream

    override fun onPlay(index: Int) {
        if (mode != Mode.RAM) return
        playing = index
        for (j in 0 until count) if (j != index && j != wanted.get()) clips.set(j, null)
        // The window just started was the one decoded ahead: pick the next.
        if (wanted.get() == index || wanted.get() < 0) decodeAhead()
    }

    override fun start() = submit(first) {
        val m = plan()
        mode = m
        when (m) {
            Mode.STREAM -> {
                val st = ImportStream(context, segments[0].uri, worker, ::fail)
                stream = st
                if (cancelled) st.close() else st.fill() // cancel() may have run mid-plan
            }
            Mode.DISK -> {
                val order = segments.indices.shuffled()
                decode(order.first(), disk = true)
                order.drop(1).forEach { i -> submit(worker) { decode(i, disk = true) } }
            }
            Mode.RAM -> {
                val i = segments.indices.random()
                if (!decode(i, disk = false)) decodeAhead()
            }
        }
    }

    override fun cancel() {
        cancelled = true
        stream?.close()
        for (j in 0 until count) clips.set(j, null)
    }

    // ── Planning ─────────────────────────────────────────────────────────────

    private fun plan(): Mode {
        val infos = segments.map { it.uri }.distinct().associateWith { uri ->
            runCatching { PcmStreamDecoder.probe(context, uri) }
                .onFailure { Log.w(TAG, "Probe failed: $uri", it) }
                .getOrNull()
        }
        val lengths = segments.map { s ->
            ImportPlan.segmentMs(s.startMs, s.endMs, infos[s.uri]?.durationMs)
        }
        // Only a single-segment sound can stream (one cursor per sound); a split
        // file always knows its windows' lengths, so this is just a safety net.
        if (count == 1 && ImportPlan.modeFor(lengths[0]) == ImportPlan.Mode.STREAM) {
            Log.i(TAG, "$id: STREAM (${lengths[0]} ms)")
            return Mode.STREAM
        }
        val bytes = segments.indices.map { i ->
            ImportPlan.pcmBytes(lengths[i] ?: ImportPlan.CLIP_MAX_MS, infos[segments[i].uri]?.channels ?: 2)
        }
        val m = if (ImportPlan.useDiskCache(bytes)) Mode.DISK else Mode.RAM
        Log.i(TAG, "$id: $m, $count segment(s), ${bytes.sum() / 1_048_576} MB PCM")
        return m
    }

    // ── Clip decoding ────────────────────────────────────────────────────────

    /** Decode segment [i] into [clips]. False if it failed (or was cancelled). */
    private fun decode(i: Int, disk: Boolean): Boolean {
        if (cancelled) return false
        val seg = segments[i]
        val clip = runCatching {
            if (disk) cache.clipFor(keyFor(seg)) { decodeWhole(seg) } else decodeWhole(seg).toClip()
        }.onFailure {
            Log.e(TAG, "Decode failed: $id #$i", it)
            bad += i
            if (bad.size == count) fail()
        }.getOrNull() ?: return false
        if (cancelled) return false
        if (disk || wanted.get() == i || playing < 0) clips.set(i, clip)
        return true
    }

    private fun decodeWhole(seg: Segment): PcmData =
        PcmStreamDecoder.decodeClip(context, seg.uri, seg.startMs, seg.endMs)

    /** RAM mode: decode another random window (not the playing one, not a bad one). */
    private fun decodeAhead() {
        val choices = (0 until count).filter { it != playing && it !in bad }
        if (choices.isEmpty()) return
        val next = choices.random()
        wanted.set(next)
        submit(worker) {
            if (wanted.get() != next) return@submit
            if (!decode(next, disk = false) && !cancelled) decodeAhead()
        }
    }

    private fun keyFor(seg: Segment): String {
        val file = File(seg.uri.toUri().path ?: seg.uri)
        return ImportPcmCache.key(seg.uri, file.length(), file.lastModified(), seg.startMs, seg.endMs)
    }

    private fun fail() {
        if (!cancelled) onFailed()
    }

    private fun submit(executor: Executor, task: () -> Unit) {
        try {
            executor.execute { if (!cancelled) task() }
        } catch (_: RejectedExecutionException) {
            // Engine released.
        }
    }

    private companion object {
        const val TAG = "DriftImport"
    }
}

/**
 * One long import decoded front to back, [AHEAD] chunks of [CHUNK_FRAMES]
 * ahead of the mixer, looping at the file's end (MIXER_V2_PLAN.md, A2). One
 * decoder reads the file and never seeks, and [StreamResampler]'s output
 * doesn't depend on how its input is cut, so chunks join sample-exactly.
 * Each pass through the file reopens the decoder; that loop seam is the file's
 * own end→start join, as with any looping file.
 *
 * Decoding happens on [worker] (a single thread, which also serialises the
 * decoder's use); the mixer thread only takes finished chunks.
 */
internal class ImportStream(
    private val context: Context,
    private val uri: String,
    private val worker: Executor,
    private val onFailed: () -> Unit,
) : PcmStream {

    private val queue = ConcurrentLinkedQueue<StreamChunk>()
    private val queued = AtomicInteger()
    private val scheduled = AtomicBoolean()
    @Volatile private var closed = false
    @Volatile private var failed = false

    // Worker-thread state.
    private var decoder: PcmStreamDecoder? = null
    private var resampler: StreamResampler? = null
    private var channels = 0
    private var pending = ShortArray(0)
    private var pendingSamples = 0
    private var lapFrames = 0L

    override fun peek(): StreamChunk? = queue.peek()

    override fun poll(): StreamChunk? {
        val chunk = queue.poll()
        if (chunk != null) queued.decrementAndGet()
        fill()
        return chunk
    }

    /** Make sure chunks are being decoded until [AHEAD] are ready. Any thread; doesn't block. */
    fun fill() {
        if (closed || failed || queued.get() >= AHEAD) return
        if (!scheduled.compareAndSet(false, true)) return
        try {
            worker.execute(::produce)
        } catch (_: RejectedExecutionException) {
            scheduled.set(false)
        }
    }

    fun close() {
        closed = true
        queue.clear()
        try {
            worker.execute(::closeDecoder)
        } catch (_: RejectedExecutionException) {
            // Engine released; its worker ran out. Nothing else can use the decoder.
        }
    }

    private fun produce() {
        try {
            while (!closed && queued.get() < AHEAD) {
                queue.add(nextChunk())
                queued.incrementAndGet()
            }
        } catch (e: Exception) {
            Log.e("DriftImport", "Stream decode failed: $uri", e)
            failed = true
            closeDecoder()
            pendingSamples = 0
            if (!closed) onFailed()
        } finally {
            scheduled.set(false)
        }
        if (closed) closeDecoder() else if (queued.get() < AHEAD) fill()
    }

    /** Decode up to one chunk; the last chunk of a pass may be shorter (or longer). */
    private fun nextChunk(): StreamChunk {
        while (true) {
            if (channels > 0 && pendingSamples >= CHUNK_FRAMES * channels) return take(CHUNK_FRAMES, lapEnd = false)
            val dec = decoder ?: PcmStreamDecoder.open(context, uri).also {
                decoder = it
                resampler = null
            }
            val block = dec.read()
            if (block == null) {
                resampler?.let { append(it.finish()) }
                closeDecoder()
                val frames = if (channels > 0) pendingSamples / channels else 0
                check(lapFrames + frames > 0) { "Nothing decoded from $uri" }
                lapFrames = 0
                return take(frames, lapEnd = true)
            }
            val r = resampler ?: StreamResampler(dec.channels, dec.sampleRate, PcmCache.TARGET_RATE).also {
                resampler = it
                check(channels == 0 || channels == dec.channels) { "Channel count changed in $uri" }
                channels = dec.channels
            }
            append(r.push(block))
        }
    }

    private fun append(samples: ShortArray) {
        if (pendingSamples + samples.size > pending.size) {
            pending = pending.copyOf(maxOf(pendingSamples + samples.size, (CHUNK_FRAMES + CHUNK_FRAMES / 4) * 2))
        }
        samples.copyInto(pending, pendingSamples)
        pendingSamples += samples.size
    }

    private fun take(frames: Int, lapEnd: Boolean): StreamChunk {
        val n = frames * channels
        val out = pending.copyOf(n)
        pending.copyInto(pending, 0, n, pendingSamples)
        pendingSamples -= n
        lapFrames += frames
        return StreamChunk(PcmData(PcmCache.TARGET_RATE, channels, out).toClip(), lapEnd)
    }

    private fun closeDecoder() {
        decoder?.let { runCatching { it.close() } }
        decoder = null
        resampler = null
    }

    companion object {
        /** 10 s per chunk: ~1.9 MB of stereo PCM, longer than a crossfade, so the
         *  pass's end is always known one chunk ahead (see Mixer's stream voice). */
        const val CHUNK_FRAMES = PcmCache.TARGET_RATE * 10

        /** Chunks decoded ahead of the one playing (~20 s lead). */
        const val AHEAD = 2
    }
}
