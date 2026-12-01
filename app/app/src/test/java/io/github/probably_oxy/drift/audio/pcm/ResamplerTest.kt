package io.github.probably_oxy.drift.audio.pcm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

class ResamplerTest {

    /** [seconds] of a sine at [hz], amplitude [amp], as a loop: a whole number
     *  of cycles, so the last sample flows into the first. */
    private fun sine(hz: Double, rate: Int, seconds: Double, amp: Double = 16000.0, channels: Int = 1): ShortArray {
        val frames = (rate * seconds).roundToInt()
        return ShortArray(frames * channels) { i ->
            val f = i / channels
            (amp * sin(2 * PI * hz * f / rate)).roundToInt().toShort()
        }
    }

    private fun rms(x: ShortArray, channels: Int = 1, ch: Int = 0): Double {
        var s = 0.0
        var n = 0
        for (i in ch until x.size step channels) { s += x[i].toDouble() * x[i]; n++ }
        return sqrt(s / n)
    }

    @Test
    fun sameRate_returnsInputUntouched() {
        val x = sine(440.0, 48_000, 0.1)
        assertSame(x, Resampler.resampleLoop(x, 1, 48_000, 48_000))
    }

    @Test
    fun length_scalesExactly() {
        // 26 s at 44.1 kHz -> exactly 26 s at 48 kHz (a built-in's length).
        val x = ShortArray(26 * 44_100)
        assertEquals(26 * 48_000, Resampler.resampleLoop(x, 1, 44_100, 48_000).size)
    }

    @Test
    fun sine_keepsFrequencyAndLevel() {
        // 1 kHz is a whole number of cycles in 1 s at both rates.
        val out = Resampler.resampleLoop(sine(1000.0, 44_100, 1.0), 1, 44_100, 48_000)
        val expected = sine(1000.0, 48_000, 1.0)
        assertEquals(rms(expected), rms(out), rms(expected) * 0.01)
        // Sample-by-sample against the ideal 48 kHz sine: error under -60 dB.
        var err = 0.0
        for (i in out.indices) err += (out[i] - expected[i]).toDouble().let { it * it }
        val errRms = sqrt(err / out.size)
        assertTrue("error rms $errRms", errRms < 16000 / 1000.0)
    }

    @Test
    fun loopSeam_staysSmooth() {
        // A whole-cycle sine resampled as a loop: the wrap from last to first
        // sample must be no bigger a step than any other neighbouring pair.
        val out = Resampler.resampleLoop(sine(300.0, 44_100, 1.0), 1, 44_100, 48_000)
        var maxStep = 0
        for (i in 1 until out.size) maxStep = maxOf(maxStep, abs(out[i] - out[i - 1]))
        val seam = abs(out[0] - out[out.size - 1])
        assertTrue("seam $seam vs max step $maxStep", seam <= maxStep + 2)
    }

    @Test
    fun aboveNewNyquist_isFilteredOut_whenDownsampling() {
        // 23 kHz is fine at 48 kHz but above 44.1 kHz's Nyquist (22.05 kHz).
        val out = Resampler.resampleLoop(sine(23_000.0, 48_000, 0.5), 1, 48_000, 44_100)
        assertTrue("leak rms ${rms(out)}", rms(out) < 16000 / 100.0) // > 40 dB down
    }

    @Test
    fun stereo_channelsStayApart() {
        // Left: a 1 kHz sine. Right: silence.
        val frames = 44_100 / 10
        val x = ShortArray(frames * 2) { i ->
            if (i % 2 == 0) (16000 * sin(2 * PI * 1000 * (i / 2) / 44_100.0)).roundToInt().toShort() else 0
        }
        val out = Resampler.resampleLoop(x, 2, 44_100, 48_000)
        assertEquals(4800 * 2, out.size)
        assertTrue(rms(out, 2, 0) > 10_000)
        assertEquals(0.0, rms(out, 2, 1), 0.0)
    }
}
