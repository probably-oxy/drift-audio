package io.github.probably_oxy.drift.audio.pcm

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import java.io.Closeable
import java.nio.ByteOrder

/**
 * Decodes a user import block by block (MIXER_V2_PLAN.md, A1), where
 * [PcmDecoder] decodes a whole built-in at once. Two uses:
 *
 * - a window [startMs, endMs) of an auto-split file, cut to the sample by
 *   each output block's timestamp ([windowSlice]);
 * - a whole long file streamed front to back by one decoder that never
 *   seeks, so consecutive [read]s join exactly ([ImportPlan.Mode.STREAM]).
 *
 * Blocks come at the file's own rate and channel count; [StreamResampler]
 * brings them to the mixer's rate. Blocking; call off the main thread.
 *
 * Not trimmed for gapless (unlike [PcmDecoder]): a stream can't know the
 * file's decoded length before it ends. The phone's decoders already trim
 * MP3 delay/padding themselves (see [gaplessTrim]); on a decoder that
 * doesn't, an unsplit import's loop seam carries ~25 ms of encoder silence.
 */
class PcmStreamDecoder private constructor(
    private val extractor: MediaExtractor,
    private val codec: MediaCodec,
    inFormat: MediaFormat,
    private val startUs: Long,
    private val endUs: Long?,
) : Closeable {

    var sampleRate: Int = inFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        private set
    var channels: Int = inFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        private set

    /** The container's duration; null if it doesn't say. */
    val durationUs: Long? =
        if (inFormat.containsKey(MediaFormat.KEY_DURATION)) inFormat.getLong(MediaFormat.KEY_DURATION) else null

    private var floatOut = false
    private var inputDone = false
    private var outputDone = false
    private val info = MediaCodec.BufferInfo()

    /**
     * The next block of interleaved 16-bit PCM (at [sampleRate], [channels]),
     * or null once the window or file has ended. Read [sampleRate]/[channels]
     * after the first block: the decoder may change them before any output.
     */
    fun read(): ShortArray? {
        while (!outputDone) {
            if (!inputDone) feedInput()
            val outIndex = codec.dequeueOutputBuffer(info, TIMEOUT_US)
            when {
                outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val f = codec.outputFormat
                    sampleRate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    floatOut = f.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                        f.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
                }
                outIndex >= 0 -> {
                    val block = takeOutput(outIndex)
                    if (block != null && block.isNotEmpty()) return block
                }
            }
        }
        return null
    }

    private fun feedInput() {
        val inIndex = codec.dequeueInputBuffer(TIMEOUT_US)
        if (inIndex < 0) return
        val buffer = codec.getInputBuffer(inIndex)!!
        val size = extractor.readSampleData(buffer, 0)
        // Past the window's end (plus a little, for the decoder's own delay): stop feeding.
        val pastEnd = endUs != null && size >= 0 && extractor.sampleTime > endUs + TAIL_US
        if (size < 0 || pastEnd) {
            codec.queueInputBuffer(inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            inputDone = true
        } else {
            codec.queueInputBuffer(inIndex, 0, size, extractor.sampleTime, 0)
            extractor.advance()
        }
    }

    /** The part of an output buffer inside the window; null when there's none. */
    private fun takeOutput(outIndex: Int): ShortArray? {
        val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
        val buffer = codec.getOutputBuffer(outIndex)!!
        buffer.position(info.offset).limit(info.offset + info.size)
        buffer.order(ByteOrder.nativeOrder())
        val ch = channels
        val samples: ShortArray = if (floatOut) {
            val fb = buffer.asFloatBuffer()
            ShortArray(fb.remaining()) { (fb.get() * 32767f).toInt().coerceIn(-32768, 32767).toShort() }
        } else {
            val sb = buffer.asShortBuffer()
            ShortArray(sb.remaining()).also { sb.get(it) }
        }
        val pts = info.presentationTimeUs
        codec.releaseOutputBuffer(outIndex, false)
        val frames = samples.size / ch
        val (from, to) = windowSlice(pts, frames, sampleRate, startUs, endUs)
        if (eos || (endUs != null && to < frames)) outputDone = true
        if (from >= to) return null
        return if (from == 0 && to == frames) samples else samples.copyOfRange(from * ch, to * ch)
    }

    override fun close() {
        runCatching { codec.stop() }
        codec.release()
        extractor.release()
    }

    companion object {
        private const val TIMEOUT_US = 10_000L

        /** Fed past a window's end so the decoder's own latency still yields its last frames. */
        private const val TAIL_US = 200_000L

        /** Seek this far before a window's start: MP3 frames lean on the one
         *  before (bit reservoir), so the first frame after a seek can be
         *  garbled. It lands in the pre-roll, which [windowSlice] drops. */
        private const val PREROLL_US = 200_000L

        /** Open [uri] at [startMs] (0 = the start, no seek), to [endMs] (null = the end). */
        fun open(context: Context, uri: String, startMs: Long = 0L, endMs: Long? = null): PcmStreamDecoder {
            val extractor = MediaExtractor()
            try {
                PcmDecoder.setSource(extractor, context, uri)
                val track = (0 until extractor.trackCount).firstOrNull {
                    extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
                } ?: error("No audio track in $uri")
                extractor.selectTrack(track)
                val format = extractor.getTrackFormat(track)
                val startUs = startMs * 1000
                if (startUs > 0) {
                    extractor.seekTo((startUs - PREROLL_US).coerceAtLeast(0), MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                }
                val codec = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
                try {
                    codec.configure(format, null, null, 0)
                    codec.start()
                } catch (e: Exception) {
                    codec.release()
                    throw e
                }
                return PcmStreamDecoder(extractor, codec, format, startUs, endMs?.times(1000))
            } catch (e: Exception) {
                extractor.release()
                throw e
            }
        }

        /** Length and channel count of [uri] without decoding it (opens the container only). */
        fun probe(context: Context, uri: String): ImportPlan.FileInfo {
            val extractor = MediaExtractor()
            try {
                PcmDecoder.setSource(extractor, context, uri)
                val format = (0 until extractor.trackCount).map(extractor::getTrackFormat).firstOrNull {
                    it.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
                } ?: error("No audio track in $uri")
                val durationMs = if (format.containsKey(MediaFormat.KEY_DURATION)) {
                    format.getLong(MediaFormat.KEY_DURATION) / 1000
                } else {
                    null
                }
                return ImportPlan.FileInfo(durationMs, format.getInteger(MediaFormat.KEY_CHANNEL_COUNT))
            } finally {
                extractor.release()
            }
        }

        /**
         * Decode window [startMs, endMs) of [uri] whole, at [PcmCache.TARGET_RATE]:
         * one [ImportPlan.Mode.CLIP] segment.
         */
        fun decodeClip(context: Context, uri: String, startMs: Long, endMs: Long?): PcmData {
            open(context, uri, startMs, endMs).use { dec ->
                var resampler: StreamResampler? = null
                var channels = 0
                val out = ShortGrowable()
                while (true) {
                    val block = dec.read() ?: break
                    val r = resampler ?: StreamResampler(dec.channels, dec.sampleRate, PcmCache.TARGET_RATE)
                        .also { resampler = it; channels = dec.channels }
                    out.add(r.push(block))
                }
                resampler?.let { out.add(it.finish()) } ?: error("Nothing decoded from $uri [$startMs, $endMs)")
                return PcmData(PcmCache.TARGET_RATE, channels, out.toArray())
            }
        }
    }
}

/**
 * The frames [from, to) of one decoded block to keep for a window
 * [startUs, endUs): the block starts at [ptsUs] and holds [frames] frames at
 * [rate]. Times round to the nearest frame. Pure; unit-tested.
 */
internal fun windowSlice(ptsUs: Long, frames: Int, rate: Int, startUs: Long, endUs: Long?): Pair<Int, Int> {
    fun frameAt(us: Long): Long = Math.floorDiv((us - ptsUs) * rate + 500_000, 1_000_000L)
    val from = frameAt(startUs).coerceIn(0, frames.toLong()).toInt()
    val to = if (endUs == null) frames else frameAt(endUs).coerceIn(from.toLong(), frames.toLong()).toInt()
    return from to to
}

/** A growable ShortArray. */
private class ShortGrowable {
    private var data = ShortArray(64 * 1024)
    private var size = 0

    fun add(src: ShortArray) {
        if (size + src.size > data.size) data = data.copyOf(maxOf(data.size * 2, size + src.size))
        src.copyInto(data, size)
        size += src.size
    }

    fun toArray(): ShortArray = data.copyOf(size)
}
