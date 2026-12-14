package io.github.probably_oxy.drift.audio.pcm

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import androidx.core.net.toUri
import java.nio.ByteOrder

/** A whole file decoded to interleaved 16-bit PCM, at the file's own rate. */
class DecodedPcm(
    val sampleRate: Int,
    val channels: Int,
    val samples: ShortArray,
    /** Gapless trim applied, in frames (from the file's encoder-delay/padding). */
    val trimmedStartFrames: Int,
    val trimmedEndFrames: Int,
    /** The container's own duration, for sanity checks; null if unknown. */
    val containerDurationUs: Long?,
)

/**
 * Decodes one audio file to PCM with the platform MediaCodec — the
 * "decode once" step (see DECODE_ONCE_PLAN.md). Blocking; call it off the
 * main thread.
 *
 * Gapless: an MP3 starts with the encoder's delay (1105 samples for the
 * shipped files) and ends with padding. ExoPlayer trimmed these when it played
 * the file; this decoder trims them too, from the extractor's
 * "encoder-delay"/"encoder-padding" values, so a cached loop is exactly as
 * long as the one ExoPlayer played and still loops without a click.
 */
object PcmDecoder {

    private const val TIMEOUT_US = 10_000L

    fun decode(context: Context, uri: String): DecodedPcm {
        val extractor = MediaExtractor()
        try {
            setSource(extractor, context, uri)
            val track = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: error("No audio track in $uri")
            extractor.selectTrack(track)
            val inFormat = extractor.getTrackFormat(track)
            val mime = inFormat.getString(MediaFormat.KEY_MIME)!!
            val delay = inFormat.intOrNull(KEY_ENCODER_DELAY) ?: 0
            val padding = inFormat.intOrNull(KEY_ENCODER_PADDING) ?: 0
            val durationUs = if (inFormat.containsKey(MediaFormat.KEY_DURATION)) {
                inFormat.getLong(MediaFormat.KEY_DURATION)
            } else {
                null
            }

            val codec = MediaCodec.createDecoderByType(mime)
            try {
                codec.configure(inFormat, null, null, 0)
                codec.start()
                val out = decodeAll(extractor, codec, inFormat, durationUs)
                val frames = out.size / out.channels
                val containerFrames = durationUs?.let { it * out.sampleRate / 1_000_000L }
                val (start, end) = gaplessTrim(frames, containerFrames, delay, padding)
                val trimmed = out.toArray(fromFrame = start, toFrame = frames - end)
                return DecodedPcm(out.sampleRate, out.channels, trimmed, start, end, durationUs)
            } finally {
                runCatching { codec.stop() }
                codec.release()
            }
        } finally {
            extractor.release()
        }
    }

    /**
     * Built-ins arrive as Media3's own `rawresource:///<id>` URIs (see
     * AudioFiles), which MediaExtractor can't resolve — it failed every file
     * with "Failed to instantiate extractor" on device — so those are opened
     * through the resource's file descriptor. Anything else (file://) goes in
     * as a plain URI.
     */
    internal fun setSource(extractor: MediaExtractor, context: Context, uri: String) {
        val parsed = uri.toUri()
        if (parsed.scheme == RAW_RESOURCE_SCHEME) {
            val resId = parsed.lastPathSegment?.toIntOrNull() ?: error("Unsupported raw resource URI: $uri")
            context.resources.openRawResourceFd(resId).use { afd ->
                extractor.setDataSource(afd.fileDescriptor, afd.startOffset, afd.length)
            }
        } else {
            extractor.setDataSource(context, parsed, null)
        }
    }

    private const val RAW_RESOURCE_SCHEME = "rawresource"

    private fun decodeAll(
        extractor: MediaExtractor,
        codec: MediaCodec,
        inFormat: MediaFormat,
        durationUs: Long?,
    ): PcmBuilder {
        var sampleRate = inFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        var channels = inFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        var floatOut = false
        val expected = durationUs?.let { (it * sampleRate / 1_000_000L * channels).toInt() } ?: 0
        val pcm = PcmBuilder(channels, initialCapacity = expected + sampleRate * channels)
        val info = MediaCodec.BufferInfo()
        var inputDone = false
        while (true) {
            if (!inputDone) {
                val inIndex = codec.dequeueInputBuffer(TIMEOUT_US)
                if (inIndex >= 0) {
                    val buffer = codec.getInputBuffer(inIndex)!!
                    val size = extractor.readSampleData(buffer, 0)
                    if (size < 0) {
                        codec.queueInputBuffer(inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputDone = true
                    } else {
                        codec.queueInputBuffer(inIndex, 0, size, extractor.sampleTime, 0)
                        extractor.advance()
                    }
                }
            }
            val outIndex = codec.dequeueOutputBuffer(info, TIMEOUT_US)
            when {
                outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val f = codec.outputFormat
                    sampleRate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    floatOut = f.intOrNull(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
                    pcm.reset(channels)
                }
                outIndex >= 0 -> {
                    val buffer = codec.getOutputBuffer(outIndex)!!
                    buffer.position(info.offset).limit(info.offset + info.size)
                    buffer.order(ByteOrder.nativeOrder())
                    if (floatOut) pcm.addFloats(buffer.asFloatBuffer()) else pcm.addShorts(buffer.asShortBuffer())
                    codec.releaseOutputBuffer(outIndex, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                }
            }
        }
        pcm.sampleRate = sampleRate
        return pcm
    }

    private fun MediaFormat.intOrNull(key: String): Int? =
        if (containsKey(key)) runCatching { getInteger(key) }.getOrNull() else null

    // MediaFormat.KEY_ENCODER_DELAY/PADDING are API 30 constants; the strings
    // are what the extractor sets on every version.
    private const val KEY_ENCODER_DELAY = "encoder-delay"
    private const val KEY_ENCODER_PADDING = "encoder-padding"
}

/**
 * Frames to cut from the (start, end) of a decode for gapless looping.
 *
 * Some platform decoders already drop the encoder delay/padding, others don't,
 * so this compares the decoded length with the container's (untrimmed)
 * length: if the decode is already about `delay + padding` shorter, trimming
 * again would cut real audio. On the OnePlus/Android 16 test phone the decoder
 * trims itself (every built-in decoded to exactly its true duration; the
 * first P1 build trimmed twice and came out 1920 frames short per 48 kHz file).
 * Without a container length, trust the extractor's values.
 */
internal fun gaplessTrim(decodedFrames: Int, containerFrames: Long?, delay: Int, padding: Int): Pair<Int, Int> {
    val untrimmedLength = containerFrames
    if (untrimmedLength != null && delay + padding > 0) {
        val shortfall = untrimmedLength - decodedFrames
        // Nearer to "already trimmed" than to "not trimmed" → leave it alone.
        if (shortfall * 2 >= delay + padding) return 0 to 0
    }
    val start = delay.coerceIn(0, decodedFrames)
    val end = padding.coerceIn(0, decodedFrames - start)
    return start to end
}

/** A growable interleaved ShortArray. */
private class PcmBuilder(var channels: Int, initialCapacity: Int) {
    var sampleRate = 0
    private var data = ShortArray(maxOf(initialCapacity, 4096))
    var size = 0
        private set

    /** Format changed before any output (the usual case): start over. */
    fun reset(newChannels: Int) {
        channels = newChannels
        size = 0
    }

    private fun ensure(extra: Int) {
        if (size + extra > data.size) data = data.copyOf(maxOf(data.size * 2, size + extra))
    }

    fun addShorts(src: java.nio.ShortBuffer) {
        val n = src.remaining()
        ensure(n)
        src.get(data, size, n)
        size += n
    }

    fun addFloats(src: java.nio.FloatBuffer) {
        val n = src.remaining()
        ensure(n)
        repeat(n) {
            data[size++] = (src.get() * 32767f).toInt().coerceIn(-32768, 32767).toShort()
        }
    }

    fun toArray(fromFrame: Int, toFrame: Int): ShortArray =
        data.copyOfRange(fromFrame * channels, toFrame * channels)
}
