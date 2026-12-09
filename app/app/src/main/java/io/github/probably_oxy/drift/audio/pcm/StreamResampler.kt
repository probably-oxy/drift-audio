package io.github.probably_oxy.drift.audio.pcm

import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * Sample-rate conversion for audio that arrives in pieces (MIXER_V2_PLAN.md,
 * A1): a user import decoded block by block. Same windowed-sinc filter as
 * [Resampler], but the input is a one-shot STREAM, not a loop: silence is
 * assumed before the first frame and after the last.
 *
 * The output doesn't depend on how the input was cut into blocks — feeding a
 * file in one piece or in a thousand gives the same samples — so chunks of a
 * long file join without a seam. Each [push] returns every output frame whose
 * filter window is complete; [finish] flushes the tail.
 */
class StreamResampler(
    private val channels: Int,
    fromRate: Int,
    toRate: Int,
) {
    init {
        require(channels > 0) { "Bad channel count $channels" }
        require(fromRate > 0 && toRate > 0) { "Bad rates $fromRate -> $toRate" }
    }

    private val passthrough = fromRate == toRate
    private val ratio = toRate.toDouble() / fromRate
    private val up: Int
    private val down: Int
    private val table: DoubleArray

    init {
        val g = Resampler.gcd(fromRate, toRate)
        up = toRate / g
        down = fromRate / g
        table = if (passthrough) DoubleArray(0) else
            Resampler.filterTable(up, cutoff = Resampler.CUTOFF * minOf(1.0, ratio))
    }

    /** Input frames still needed by a future output, interleaved. */
    private var buf = ShortArray(0)
    private var bufFrames = 0

    /** Absolute input frame index of buf's first frame. */
    private var bufStart = 0L
    private var inTotal = 0L
    private var outIndex = 0L
    private var finished = false

    /** Add interleaved [input]; returns the output frames now complete (maybe none). */
    fun push(input: ShortArray): ShortArray {
        check(!finished) { "push after finish" }
        require(input.size % channels == 0) { "Bad channel layout" }
        if (passthrough) {
            inTotal += input.size / channels
            return input.copyOf()
        }
        append(input)
        return produce(final = false)
    }

    /** End of input: the remaining output, up to `round(inFrames × toRate / fromRate)` frames in all. */
    fun finish(): ShortArray {
        check(!finished) { "finish twice" }
        finished = true
        if (passthrough) return ShortArray(0)
        return produce(final = true)
    }

    private fun append(input: ShortArray) {
        val frames = input.size / channels
        val need = (bufFrames + frames) * channels
        if (need > buf.size) buf = buf.copyOf(maxOf(need, buf.size * 2))
        input.copyInto(buf, bufFrames * channels)
        bufFrames += frames
        inTotal += frames
    }

    private fun produce(final: Boolean): ShortArray {
        val half = Resampler.HALF_TAPS
        val taps = 2 * half
        val target = if (final) (inTotal * ratio).roundToLong() else Long.MAX_VALUE
        var out = ShortArray(0)
        var outFrames = 0
        while (outIndex < target) {
            val pos = outIndex * down
            val base = pos / up
            // Last input frame this output reads is base + half; wait for it.
            if (!final && base + half >= inTotal) break
            val row = (pos % up).toInt() * taps
            if ((outFrames + 1) * channels > out.size) out = out.copyOf(maxOf(64 * channels, out.size * 2))
            for (ch in 0 until channels) {
                var acc = 0.0
                for (j in 0 until taps) {
                    val k = base - half + 1 + j
                    if (k < 0 || k >= inTotal) continue
                    acc += buf[((k - bufStart) * channels).toInt() + ch] * table[row + j]
                }
                out[outFrames * channels + ch] = acc.roundToInt().coerceIn(-32768, 32767).toShort()
            }
            outFrames++
            outIndex++
        }
        discardBefore(outIndex * down / up - half + 1)
        return out.copyOf(outFrames * channels)
    }

    /** Drop buffered frames before absolute index [frame]; no output needs them any more. */
    private fun discardBefore(frame: Long) {
        val drop = (frame - bufStart).coerceIn(0, bufFrames.toLong()).toInt()
        if (drop == 0) return
        buf.copyInto(buf, 0, drop * channels, bufFrames * channels)
        bufFrames -= drop
        bufStart += drop
    }
}
