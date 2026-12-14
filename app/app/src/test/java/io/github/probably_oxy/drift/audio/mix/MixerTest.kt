package io.github.probably_oxy.drift.audio.mix

import io.github.probably_oxy.drift.audio.pcm.PcmClip
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ShortBuffer
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.random.Random

/** Runs at 1 kHz so 1 frame = 1 ms: fade-in 1500 frames, crossfade 4500. */
class MixerTest {

    private fun dc(value: Int, frames: Int) =
        PcmClip(RATE, 1, ShortBuffer.wrap(ShortArray(frames) { value.toShort() }))

    private class Segs(vararg clips: PcmClip?) : SegmentSet {
        val clips = arrayOf(*clips)
        val played = ArrayList<Int>()
        override val count get() = clips.size
        override fun clip(index: Int) = clips[index]
        override fun onPlay(index: Int) {
            played += index
        }
    }

    /**
     * A looping stream whose passes are chunks of [chunkFrames]; each sample is
     * 1 + its frame's position in the pass, so joins can be checked exactly.
     * Only [budget] chunks are "decoded" (null after that = starved).
     */
    private class Ramp(private vararg val chunkFrames: Int, var budget: Int = Int.MAX_VALUE) : PcmStream {
        private var next = 0
        private var made: StreamChunk? = null
        val lap = chunkFrames.sum()

        override fun peek(): StreamChunk? {
            if (budget <= 0) return null
            made?.let { return it }
            val k = next % chunkFrames.size
            val start = chunkFrames.take(k).sum()
            val clip = PcmClip(RATE, 1, ShortBuffer.wrap(ShortArray(chunkFrames[k]) { (1 + start + it).toShort() }))
            return StreamChunk(clip, lapEnd = k == chunkFrames.size - 1).also { made = it }
        }

        override fun poll(): StreamChunk? {
            val c = peek() ?: return null
            made = null
            next++
            budget--
            return c
        }
    }

    private class StreamSegs(val stream: PcmStream) : SegmentSet {
        override val count get() = 1
        override fun clip(index: Int): PcmClip? = null
        override fun stream(index: Int) = stream
    }

    private fun mixer() = Mixer(RATE, Random(1))

    /** Render [frames] and return the left channel (also checks L == R for mono). */
    private fun Mixer.left(frames: Int, checkMono: Boolean = true): IntArray {
        val out = ShortArray(frames * 2)
        render(out, frames)
        return IntArray(frames) { i ->
            if (checkMono) assertEquals("L/R differ at $i", out[2 * i], out[2 * i + 1])
            out[2 * i].toInt()
        }
    }

    @Test
    fun `new layer fades in over 1_5 s, centred`() {
        val m = mixer()
        m.addLayer("a", Segs(dc(1000, 10_000)), 1f, 1f, null)
        val l = m.left(2000)
        assertEquals(0, l[0])
        assertEquals(1000 * sin(PI / 4), l[750].toDouble(), 2.0)
        assertTrue(l.copyOfRange(1500, 2000).all { it == 1000 })
    }

    @Test
    fun `segments crossfade into a different segment every time`() {
        val m = mixer()
        m.addLayer("a", Segs(dc(1000, 10_000), dc(2000, 10_000)), 1f, 1f, null)
        val l = m.left(60_000)
        // Segment 1 starts at 0 and hands over at 5500; each next one 5500 later.
        val settled = listOf(3000) + (0 until 8).map { 10_100 + 5500 * it }
        val values = settled.map { l[it] }
        values.forEach { assertTrue("unexpected $it", it == 1000 || it == 2000) }
        values.zipWithNext().forEach { (a, b) -> assertTrue("repeated $a", a != b) }
        // Mid-crossfade both are audible (no dip to silence, no hard switch).
        val mid = l[5500 + 2250]
        assertTrue("mid-crossfade $mid", mid > 1000)
    }

    @Test
    fun `frequency gap is exactly the chosen silence, then a fade-in`() {
        val m = mixer()
        m.addLayer("a", Segs(dc(1000, 10_000)), 1f, 1f, Mixer.GapMs(2000, 2000))
        val l = m.left(16_000)
        assertTrue(l[9_990] in 1..999) // fading out
        assertTrue(l.copyOfRange(10_000, 12_001).all { it == 0 })
        assertTrue(l[12_100] > 0)
        assertEquals(1000, l[13_600])
    }

    @Test
    fun `single segment without a gap just loops, no fades`() {
        val m = mixer()
        m.addLayer("a", Segs(dc(1000, 3000)), 1f, 1f, null)
        val l = m.left(20_000)
        assertTrue(l.copyOfRange(1500, 20_000).all { it == 1000 })
    }

    @Test
    fun `single segment picks up a gap chosen while playing`() {
        val m = mixer()
        m.addLayer("a", Segs(dc(1000, 3000)), 1f, 1f, null)
        m.left(5000)
        m.setGap("a", Mixer.GapMs(2000, 2000))
        val l = m.left(12_000) // frames 5000..17000
        // Next lap's decision at 7500, fade-out to 12000, silence to 14000.
        assertTrue(l.copyOfRange(12_000 - 5000, 14_001 - 5000).all { it == 0 })
        // Fades back in from 14000 (a 3 s clip then decides again at 15500).
        assertTrue(l[15_400 - 5000] > 990)
    }

    @Test
    fun `removed layer fades out over 0_8 s and is gone`() {
        val m = mixer()
        m.addLayer("a", Segs(dc(1000, 10_000)), 1f, 1f, null)
        m.left(2000)
        m.removeLayer("a")
        assertFalse(m.isActive("a"))
        assertTrue(m.hasLayers)
        val l = m.left(1000)
        assertTrue(l[0] > 990)
        assertTrue(l[400] in 600..800) // cos(π/4) ≈ 0.707
        assertTrue(l.copyOfRange(800, 1000).all { it == 0 })
        assertFalse(m.hasLayers)
    }

    @Test
    fun `layer is silent until a segment is decoded, then fades in`() {
        val m = mixer()
        val segs = Segs(null, null)
        m.addLayer("a", segs, 1f, 1f, null)
        assertTrue(m.left(1000).all { it == 0 })
        segs.clips[1] = dc(1000, 10_000)
        val l = m.left(2000)
        assertEquals(0, l[0])
        assertEquals(1000, l[1600])
    }

    @Test
    fun `removing a layer that never started ends at once`() {
        val m = mixer()
        m.addLayer("a", Segs(null), 1f, 1f, null)
        m.left(100)
        m.removeLayer("a")
        assertFalse(m.hasLayers)
    }

    @Test
    fun `re-adding a fading-out id starts a fresh layer`() {
        val m = mixer()
        m.addLayer("a", Segs(dc(1000, 10_000)), 1f, 1f, null)
        m.left(2000)
        m.removeLayer("a")
        m.addLayer("a", Segs(dc(2000, 10_000)), 1f, 1f, null)
        assertTrue(m.isActive("a"))
        val l = m.left(3000)
        assertEquals(2000, l[2000])
    }

    @Test
    fun `volume and trim multiply, and changes ramp over one block`() {
        val m = mixer()
        m.addLayer("a", Segs(dc(1000, 100_000)), 0.5f, 2f, null)
        assertEquals(1000, m.left(2000)[1999])
        m.setGain("a", 0.25f, 2f)
        val l = m.left(100)
        assertTrue(l.first() > 990)
        assertEquals(500, l.last(), 6)
        l.toList().zipWithNext().forEach { (a, b) -> assertTrue("step ${a - b}", abs(a - b) <= 6) }
    }

    @Test
    fun `the sum is soft-limited inside 16-bit range`() {
        val m = mixer()
        repeat(3) { m.addLayer("l$it", Segs(dc(30_000, 10_000)), 1f, 1f, null) }
        val l = m.left(3000)
        assertTrue(l.copyOfRange(1500, 3000).all { it in 27_000..32_000 })
    }

    @Test
    fun `stereo clips keep their channels`() {
        val m = mixer()
        val clip = PcmClip(RATE, 2, ShortBuffer.wrap(ShortArray(20_000) { if (it % 2 == 0) 1000 else -1000 }))
        m.addLayer("a", Segs(clip), 1f, 1f, null)
        val out = ShortArray(4000)
        m.render(out, 2000)
        assertEquals(1000, out[2 * 1800].toInt())
        assertEquals(-1000, out[2 * 1800 + 1].toInt())
    }

    @Test
    fun `speaker EQ lifts the bass by 4 dB, and is flat when off`() {
        // At the real rate: the 6 kHz shelf doesn't exist at 1 kHz.
        val m = Mixer(48_000, Random(1))
        m.addLayer("a", Segs(PcmClip(48_000, 1, ShortBuffer.wrap(ShortArray(480_000) { 1000 }))), 1f, 1f, null)
        assertEquals(1000, m.left(96_000)[95_999])
        m.setEqEnabled(true)
        val l = m.left(48_000)
        assertEquals(1585.0, l.last().toDouble(), 5.0) // 10^(4/20) at DC
    }

    @Test
    fun `stream chunks join sample-exactly and loop at the end of each pass`() {
        val m = mixer()
        val ramp = Ramp(2000, 2000, 700)
        m.addLayer("a", StreamSegs(ramp), 1f, 1f, null)
        val l = m.left(20_000)
        for (t in 1500 until 20_000) assertEquals("frame $t", 1 + t % ramp.lap, l[t])
    }

    @Test
    fun `a starved stream is silent, then resumes where it stopped`() {
        val m = mixer()
        val ramp = Ramp(2000, 2000, 2000, budget = 1)
        m.addLayer("a", StreamSegs(ramp), 1f, 1f, null)
        val out = IntArray(4000)
        for (b in 0 until 40) m.left(100).copyInto(out, b * 100) // 100-frame blocks, like the engine
        assertEquals(1 + 1999, out[1999])
        assertTrue(out.copyOfRange(2000, 4000).all { it == 0 })
        ramp.budget = Int.MAX_VALUE
        val l = m.left(1000)
        // Picks up at the next block with the next chunk's first frame: nothing skipped.
        assertEquals(1 + 2000, l[0])
        assertEquals(1 + 2999, l[999])
    }

    @Test
    fun `a stream with a gap fades out by the end of its pass, then starts the next pass`() {
        val m = mixer()
        val ramp = Ramp(5000, 5000, 3000) // a 13 s pass; its end is known one chunk ahead
        m.addLayer("a", StreamSegs(ramp), 1f, 1f, Mixer.GapMs(2000, 2000))
        val l = m.left(20_000)
        assertEquals(1 + 8000, l[8000]) // full level until the decision at 13000 − 4500
        assertTrue(l[12_990] in 1..200) // nearly faded
        assertTrue(l.copyOfRange(13_000, 15_001).all { it == 0 })
        // The next pass starts from its first frame (the fading voice didn't eat into it).
        assertEquals(1 + 1500 + 10, l[15_000 + 1500 + 10])
    }

    @Test
    fun `a stream whose pass end is known late still fades out in time`() {
        val m = mixer()
        val ramp = Ramp(2000, 2000, 2000) // chunks shorter than the 4.5 s fade
        m.addLayer("a", StreamSegs(ramp), 1f, 1f, Mixer.GapMs(1000, 1000))
        val l = m.left(10_000)
        assertTrue(l[5990] in 1..100)
        assertTrue(l.copyOfRange(6000, 7001).all { it == 0 })
        assertEquals(1 + 1600, l[7000 + 1600])
    }

    @Test
    fun `the mixer reports each segment it starts`() {
        val m = mixer()
        val segs = Segs(dc(1000, 10_000), dc(2000, 10_000), dc(3000, 10_000))
        m.addLayer("a", segs, 1f, 1f, null)
        m.left(30_000)
        assertTrue(segs.played.size >= 5)
        segs.played.zipWithNext().forEach { (a, b) -> assertTrue("repeated $a", a != b) }
    }

    private companion object {
        const val RATE = 1000
    }
}

private fun assertEquals(expected: Int, actual: Int, delta: Int) =
    assertTrue("expected $expected ±$delta, got $actual", abs(expected - actual) <= delta)
