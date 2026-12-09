package io.github.probably_oxy.drift.audio.pcm

import io.github.probably_oxy.drift.data.CustomSound
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ImportPlanTest {

    @Test
    fun everyAutoSplitWindow_isDecodedWhole() {
        // Whatever the file length, split windows stay within CLIP_MAX_MS.
        for (minutes in listOf(1.5, 2.0, 3.3, 10.0, 59.9, 240.0)) {
            val durationMs = (minutes * 60_000).toLong()
            val segments = CustomSound.split("f.mp3", durationMs, autoSplit = true)
            segments.forEach { s ->
                val ms = ImportPlan.segmentMs(s.startMs, s.endMs, durationMs)
                assertEquals("$minutes min, $s", ImportPlan.Mode.CLIP, ImportPlan.modeFor(ms))
            }
        }
    }

    @Test
    fun shortFile_isClip_longOrUnknown_isStream() {
        assertEquals(ImportPlan.Mode.CLIP, ImportPlan.modeFor(89_000))
        assertEquals(ImportPlan.Mode.CLIP, ImportPlan.modeFor(ImportPlan.CLIP_MAX_MS))
        assertEquals(ImportPlan.Mode.STREAM, ImportPlan.modeFor(ImportPlan.CLIP_MAX_MS + 1))
        assertEquals(ImportPlan.Mode.STREAM, ImportPlan.modeFor(3_600_000))
        assertEquals(ImportPlan.Mode.STREAM, ImportPlan.modeFor(null))
    }

    @Test
    fun segmentMs_windowOrRestOfFile() {
        assertEquals(45_000L, ImportPlan.segmentMs(90_000, 135_000, 200_000))
        assertEquals(65_000L, ImportPlan.segmentMs(135_000, null, 200_000))
        assertNull(ImportPlan.segmentMs(0, null, null))
        assertEquals(0L, ImportPlan.segmentMs(300_000, null, 200_000))
    }

    @Test
    fun pcmBytes_48kStereo() {
        assertEquals(48_000L * 2 * 2, ImportPlan.pcmBytes(1000, channels = 2))
        assertEquals(48_000L * 2 * 60, ImportPlan.pcmBytes(60_000, channels = 1))
    }

    @Test
    fun diskCache_onlyWhenTheWholeSoundFits() {
        val window = ImportPlan.pcmBytes(45_000, channels = 2) // ≈ 8.2 MB
        assertTrue(ImportPlan.useDiskCache(List(10) { window })) // 7.5 min
        assertFalse(ImportPlan.useDiskCache(List(80) { window })) // 1 h: would churn
        assertFalse(ImportPlan.useDiskCache(emptyList()))
        assertTrue(ImportPlan.useDiskCache(listOf(100, 50), capBytes = 150))
        assertFalse(ImportPlan.useDiskCache(listOf(100, 51), capBytes = 150))
    }
}
