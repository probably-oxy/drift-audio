package io.github.probably_oxy.drift.audio

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * DSP for the decode-once mixer's master bus
 * ([io.github.probably_oxy.drift.audio.mix.Mixer]).
 */
internal object SoftLimiter {
    /**
     * Soft-knee saturation instead of a hard clamp, on a sample in 16-bit
     * units. The bass shelf alone can push a loud, bass-heavy source (e.g.
     * Fireplace) a few dB over 0 dBFS — measured via ffmpeg astats before
     * shipping (fire seg 3 + gainTrim + this shelf hit +3 dBFS). A hard clamp
     * there would be an audible, harsh clip. tanh saturation rolls occasional
     * peaks off smoothly instead; it's memoryless (no lookahead/attack-release),
     * which is fine for ambient/nature material with no sharp percussive
     * transients to pump audibly.
     */
    fun limit(x: Float): Float {
        val magnitude = abs(x)
        if (magnitude <= THRESHOLD) return x
        val sign = if (x < 0f) -1f else 1f
        val over = magnitude - THRESHOLD
        return sign * (THRESHOLD + KNEE * tanh(over / KNEE))
    }

    // Starts rolling off at ~-1.7 dBFS, asymptotes to ~-2.1 dBFS max
    // (32000/32767) — always inside 16-bit range, so no separate hard clamp
    // is needed after this.
    const val THRESHOLD = 27000f
    const val KNEE = 5000f
}

/**
 * A single biquad filter — shelving or peaking (RBJ Audio EQ Cookbook
 * formulas), Direct Form I. Coefficients are fixed at construction; [State] carries the
 * per-channel history so one [Biquad] instance can filter multiple channels.
 */
internal class Biquad(
    private val b0: Float,
    private val b1: Float,
    private val b2: Float,
    private val a1: Float,
    private val a2: Float,
) {
    class State {
        var x1 = 0f
        var x2 = 0f
        var y1 = 0f
        var y2 = 0f

        fun reset() {
            x1 = 0f; x2 = 0f; y1 = 0f; y2 = 0f
        }

        fun copyFrom(o: State) {
            x1 = o.x1; x2 = o.x2; y1 = o.y1; y2 = o.y2
        }
    }

    fun process(x: Float, s: State): Float {
        val y = b0 * x + b1 * s.x1 + b2 * s.x2 - a1 * s.y1 - a2 * s.y2
        s.x2 = s.x1
        s.x1 = x
        s.y2 = s.y1
        s.y1 = y
        return y
    }

    companion object {
        /** Pass-through — used before the filter has been configured. */
        val IDENTITY = Biquad(1f, 0f, 0f, 0f, 0f)

        fun lowShelf(f0Hz: Float, gainDb: Float, sampleRate: Int): Biquad =
            shelf(f0Hz, gainDb, sampleRate, isLow = true)

        fun highShelf(f0Hz: Float, gainDb: Float, sampleRate: Int): Biquad =
            shelf(f0Hz, gainDb, sampleRate, isLow = false)

        /** Peaking (bell) filter: [gainDb] at [f0Hz], bandwidth set by [q]. */
        fun peaking(f0Hz: Float, gainDb: Float, q: Float, sampleRate: Int): Biquad {
            val a = 10.0.pow(gainDb / 40.0)
            val w0 = 2.0 * Math.PI * f0Hz / sampleRate
            val alpha = sin(w0) / (2.0 * q)
            val cosW0 = cos(w0)
            val a0 = 1 + alpha / a
            return Biquad(
                ((1 + alpha * a) / a0).toFloat(),
                (-2 * cosW0 / a0).toFloat(),
                ((1 - alpha * a) / a0).toFloat(),
                (-2 * cosW0 / a0).toFloat(),
                ((1 - alpha / a) / a0).toFloat(),
            )
        }

        private fun shelf(f0Hz: Float, gainDb: Float, sampleRate: Int, isLow: Boolean): Biquad {
            val a = 10.0.pow(gainDb / 40.0)
            val w0 = 2.0 * Math.PI * f0Hz / sampleRate
            val cosW0 = cos(w0)
            val sinW0 = sin(w0)
            val shelfSlope = 1.0
            val alpha = sinW0 / 2.0 * sqrt((a + 1.0 / a) * (1.0 / shelfSlope - 1.0) + 2.0)
            val sqrtA = sqrt(a)

            val b0: Double
            val b1: Double
            val b2: Double
            val a0: Double
            val a1: Double
            val a2: Double
            if (isLow) {
                b0 = a * ((a + 1) - (a - 1) * cosW0 + 2 * sqrtA * alpha)
                b1 = 2 * a * ((a - 1) - (a + 1) * cosW0)
                b2 = a * ((a + 1) - (a - 1) * cosW0 - 2 * sqrtA * alpha)
                a0 = (a + 1) + (a - 1) * cosW0 + 2 * sqrtA * alpha
                a1 = -2 * ((a - 1) + (a + 1) * cosW0)
                a2 = (a + 1) + (a - 1) * cosW0 - 2 * sqrtA * alpha
            } else {
                b0 = a * ((a + 1) + (a - 1) * cosW0 + 2 * sqrtA * alpha)
                b1 = -2 * a * ((a - 1) + (a + 1) * cosW0)
                b2 = a * ((a + 1) + (a - 1) * cosW0 - 2 * sqrtA * alpha)
                a0 = (a + 1) - (a - 1) * cosW0 + 2 * sqrtA * alpha
                a1 = 2 * ((a - 1) - (a + 1) * cosW0)
                a2 = (a + 1) - (a - 1) * cosW0 - 2 * sqrtA * alpha
            }
            return Biquad(
                (b0 / a0).toFloat(),
                (b1 / a0).toFloat(),
                (b2 / a0).toFloat(),
                (a1 / a0).toFloat(),
                (a2 / a0).toFloat(),
            )
        }
    }
}
