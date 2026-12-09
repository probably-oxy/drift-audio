package io.github.probably_oxy.drift.audio.pcm

import org.junit.Assert.assertEquals
import org.junit.Test

class WindowSliceTest {

    private val rate = 48_000

    @Test
    fun blockInsideWindow_keptWhole() {
        assertEquals(0 to 1152, windowSlice(5_000_000, 1152, rate, 1_000_000, 10_000_000))
        assertEquals(0 to 1152, windowSlice(5_000_000, 1152, rate, 0, null))
    }

    @Test
    fun preRoll_droppedToTheSample() {
        // Block starts 10 ms before the window: the first 480 frames go.
        assertEquals(480 to 1152, windowSlice(990_000, 1152, rate, 1_000_000, null))
        // Entirely before the window: nothing.
        assertEquals(1152 to 1152, windowSlice(0, 1152, rate, 1_000_000, null))
    }

    @Test
    fun end_cutToTheSample() {
        // Window ends 10 ms into the block.
        assertEquals(0 to 480, windowSlice(2_000_000, 1152, rate, 0, 2_010_000))
        // Block starts after the end: nothing.
        assertEquals(0 to 0, windowSlice(2_100_000, 1152, rate, 0, 2_000_000))
    }

    @Test
    fun adjacentWindows_shareNoFrameAndMissNone() {
        // Window A ends where B starts: across one straddling block, A's kept
        // frames end exactly where B's begin.
        val pts = 44_987_000L
        val boundary = 45_000_000L
        val (_, aEnd) = windowSlice(pts, 1152, rate, 0, boundary)
        val (bStart, _) = windowSlice(pts, 1152, rate, boundary, null)
        assertEquals(aEnd, bStart)
    }

    @Test
    fun rounding_toNearestFrame_at44k() {
        // 1 frame at 44.1 kHz ≈ 22.68 µs: 30 µs rounds to frame 1, 10 µs to 0.
        assertEquals(1 to 10, windowSlice(0, 10, 44_100, 30, null))
        assertEquals(0 to 10, windowSlice(0, 10, 44_100, 10, null))
    }
}
