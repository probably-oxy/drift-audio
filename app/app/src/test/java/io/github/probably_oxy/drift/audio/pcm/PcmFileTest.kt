package io.github.probably_oxy.drift.audio.pcm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class PcmFileTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun roundTrip_keepsFormatAndSamples() {
        val file = File(tmp.root, "a/b.pcm")
        val samples = shortArrayOf(0, 1, -1, Short.MAX_VALUE, Short.MIN_VALUE, 1234)
        PcmFile.write(file, 48_000, 2, samples)

        val clip = PcmFile.read(file)!!
        assertEquals(48_000, clip.sampleRate)
        assertEquals(2, clip.channels)
        assertEquals(3, clip.frames)
        assertEquals(samples.toList(), ShortArray(clip.samples.capacity()) { clip.samples.get(it) }.toList())
        assertFalse(File(file.parentFile, "b.pcm.tmp").exists())
    }

    @Test
    fun durationMs_fromFrames() {
        val file = File(tmp.root, "d.pcm")
        PcmFile.write(file, 48_000, 1, ShortArray(48_000 * 26))
        assertEquals(26_000L, PcmFile.read(file)!!.durationMs)
    }

    @Test
    fun missingOrGarbage_readsAsNull() {
        assertNull(PcmFile.read(File(tmp.root, "nope.pcm")))
        val junk = File(tmp.root, "junk.pcm").apply { writeBytes(ByteArray(64) { 7 }) }
        assertNull(PcmFile.read(junk))
    }

    @Test
    fun truncatedSampleData_readsAsNull() {
        val file = File(tmp.root, "t.pcm")
        PcmFile.write(file, 48_000, 2, ShortArray(10))
        file.writeBytes(file.readBytes().copyOf(16 + 10 * 2 - 2)) // half a frame short
        assertNull(PcmFile.read(file))
    }
}
