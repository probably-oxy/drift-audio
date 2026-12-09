package io.github.probably_oxy.drift.audio.pcm

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

class StreamResamplerTest {

    private fun sine(hz: Double, rate: Int, seconds: Double, channels: Int = 1, amp: Double = 16000.0): ShortArray {
        val frames = (rate * seconds).roundToInt()
        return ShortArray(frames * channels) { i ->
            val f = i / channels
            val phase = if (i % channels == 1) PI / 3 else 0.0 // channels differ
            (amp * sin(2 * PI * hz * f / rate + phase)).roundToInt().toShort()
        }
    }

    /** Feed [input] in chunks of the given frame sizes (cycled), then finish. */
    private fun stream(input: ShortArray, channels: Int, from: Int, to: Int, chunkFrames: (Int) -> Int): ShortArray {
        val r = StreamResampler(channels, from, to)
        val out = ArrayList<Short>()
        var pos = 0
        var n = 0
        while (pos < input.size) {
            val take = minOf(chunkFrames(n++) * channels, input.size - pos)
            r.push(input.copyOfRange(pos, pos + take)).forEach { out += it }
            pos += take
        }
        r.finish().forEach { out += it }
        return out.toShortArray()
    }

    @Test
    fun output_doesNotDependOnChunking() {
        // The seamless-join guarantee: one piece, tiny pieces, random pieces — same samples.
        val x = sine(440.0, 44_100, 0.5, channels = 2)
        val whole = stream(x, 2, 44_100, 48_000) { Int.MAX_VALUE / 4 }
        val ones = stream(x, 2, 44_100, 48_000) { 1 }
        val rnd = Random(7)
        val random = stream(x, 2, 44_100, 48_000) { rnd.nextInt(1, 5000) }
        assertArrayEquals(whole, ones)
        assertArrayEquals(whole, random)
    }

    @Test
    fun length_isRoundedRatio() {
        val x = sine(440.0, 44_100, 1.234)
        val out = stream(x, 1, 44_100, 48_000) { 1000 }
        assertEquals((x.size * 48_000.0 / 44_100).roundToInt(), out.size)
        val down = stream(sine(440.0, 48_000, 0.777), 1, 48_000, 22_050) { 999 }
        assertEquals((0.777 * 48_000).roundToInt().let { (it * 22_050.0 / 48_000).roundToInt() }, down.size)
    }

    @Test
    fun sameRate_passesThrough() {
        val x = sine(440.0, 48_000, 0.1, channels = 2)
        assertArrayEquals(x, stream(x, 2, 48_000, 48_000) { 333 })
    }

    @Test
    fun sine_keepsLevelAndFrequency() {
        // 1 kHz at 44.1 kHz -> 48 kHz: the middle of the output is the same sine at 48 kHz.
        val out = stream(sine(1000.0, 44_100, 1.0), 1, 44_100, 48_000) { 4096 }
        val ref = sine(1000.0, 48_000, 1.0)
        var err = 0.0
        var sig = 0.0
        for (i in 4800 until 43_200) { // skip the edges, which fade in from silence
            err += (out[i] - ref[i]).toDouble().let { it * it }
            sig += ref[i].toDouble().let { it * it }
        }
        val snrDb = 10 * kotlin.math.log10(sig / err)
        assertTrue("SNR $snrDb dB", snrDb > 60)
    }

    @Test
    fun matchesLoopResampler_awayFromTheEdges() {
        // Same filter as Resampler: only the loop wrap at the ends differs.
        val x = sine(300.0, 44_100, 0.5, channels = 2)
        val streamed = stream(x, 2, 44_100, 48_000) { 777 }
        val looped = Resampler.resampleLoop(x, 2, 44_100, 48_000)
        assertEquals(looped.size, streamed.size)
        for (i in 200 until streamed.size - 200) {
            assertTrue("sample $i", abs(streamed[i] - looped[i]) <= 1)
        }
    }

    @Test
    fun noWrapAround_betweenTheEnds() {
        // A click in the last input frame: the loop resampler smears it into the
        // start (the input is a loop); a stream must not (silence before frame 0).
        val x = ShortArray(44_100)
        x[x.size - 1] = 30_000
        val streamed = stream(x, 1, 44_100, 48_000) { 500 }
        val looped = Resampler.resampleLoop(x, 1, 44_100, 48_000)
        val headStream = (0 until 16).maxOf { abs(streamed[it].toInt()) }
        val headLoop = (0 until 16).maxOf { abs(looped[it].toInt()) }
        assertEquals(0, headStream)
        assertTrue("loop head $headLoop", headLoop > 100)
        val rmsTail = sqrt((streamed.size - 64 until streamed.size).sumOf { streamed[it].toDouble().let { v -> v * v } } / 64)
        assertTrue("click survives at the end: $rmsTail", rmsTail > 1000)
    }
}
