package io.github.probably_oxy.drift.audio.pcm

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Offline sample-rate conversion for decode-once (see DECODE_ONCE_PLAN.md):
 * brings the few 44.1 kHz built-ins to the mixer's single rate, once, when
 * they're cached. Runs off the audio path, so it favours quality over speed.
 *
 * Windowed-sinc, polyphase: the rate ratio is reduced to up/down integers, so
 * every output sample uses one of `up` precomputed filter phases. The input
 * is treated as a LOOP (indices wrap around), because every Drift segment is
 * a seamless loop — resampling it as a one-shot would smear its seam.
 */
object Resampler {

    /** Taps on each side of the centre. 32 → ~80 dB stopband with Blackman. */
    internal const val HALF_TAPS = 32

    /** Passband edge, as a fraction of the lower Nyquist (leaves a transition band). */
    internal const val CUTOFF = 0.95

    /**
     * Resample interleaved [input] ([channels] channels) from [fromRate] to
     * [toRate], treating it as a loop. Returns [input] itself when the rates
     * match. Output length is `frames * toRate / fromRate`, rounded.
     */
    fun resampleLoop(input: ShortArray, channels: Int, fromRate: Int, toRate: Int): ShortArray {
        require(channels > 0 && input.size % channels == 0) { "Bad channel layout" }
        require(fromRate > 0 && toRate > 0) { "Bad rates $fromRate -> $toRate" }
        if (fromRate == toRate || input.isEmpty()) return input

        val g = gcd(fromRate, toRate)
        val up = toRate / g // number of filter phases
        val down = fromRate / g // input step per output sample, in phases
        val inFrames = input.size / channels
        val outFrames = (inFrames.toLong() * toRate / fromRate.toDouble()).roundToInt()
        val table = filterTable(up, cutoff = CUTOFF * minOf(1.0, toRate.toDouble() / fromRate))

        val taps = 2 * HALF_TAPS
        val out = ShortArray(outFrames * channels)
        for (i in 0 until outFrames) {
            // Input position of output frame i is (i * down) / up input frames.
            val pos = i.toLong() * down
            val base = (pos / up).toInt()
            val phase = (pos % up).toInt()
            val row = phase * taps
            for (ch in 0 until channels) {
                var acc = 0.0
                for (j in 0 until taps) {
                    val k = Math.floorMod(base - HALF_TAPS + 1 + j, inFrames)
                    acc += input[k * channels + ch] * table[row + j]
                }
                out[i * channels + ch] = acc.roundToInt().coerceIn(-32768, 32767).toShort()
            }
        }
        return out
    }

    /**
     * Coefficients for every phase: `table[phase * taps + j]` weights input
     * frame `base - HALF_TAPS + 1 + j` for an output whose fractional input
     * position is `phase / up`. Each phase is normalised to unity DC gain.
     */
    internal fun filterTable(up: Int, cutoff: Double): DoubleArray {
        val taps = 2 * HALF_TAPS
        val table = DoubleArray(up * taps)
        for (phase in 0 until up) {
            val frac = phase.toDouble() / up
            var sum = 0.0
            for (j in 0 until taps) {
                // Distance from the output position to this input frame.
                val x = (j - HALF_TAPS + 1) - frac
                val w = blackman(x / HALF_TAPS)
                val c = cutoff * sinc(cutoff * x) * w
                table[phase * taps + j] = c
                sum += c
            }
            for (j in 0 until taps) table[phase * taps + j] /= sum
        }
        return table
    }

    private fun sinc(x: Double): Double = if (x == 0.0) 1.0 else sin(PI * x) / (PI * x)

    /** Blackman window over [-1, 1]; 0 outside. */
    private fun blackman(t: Double): Double {
        if (t <= -1.0 || t >= 1.0) return 0.0
        val a = PI * (t + 1.0) // 0..2π across the window
        return 0.42 - 0.5 * cos(a) + 0.08 * cos(2 * a)
    }

    internal tailrec fun gcd(a: Int, b: Int): Int = if (b == 0) a else gcd(b, a % b)
}
