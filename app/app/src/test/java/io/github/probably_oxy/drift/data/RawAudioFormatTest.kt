package io.github.probably_oxy.drift.data

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Every shipped res/raw MP3 must be MPEG-1 at 44.1 or 48 kHz. An 8 kHz
 * MPEG-2.5 marswind (fixed-gain path skipped loudnorm's resample) played once
 * and then broke on device, 2026-12-01.
 */
class RawAudioFormatTest {

    @Test
    fun `shipped mp3s are MPEG-1 at 44_1 or 48 kHz`() {
        val files = File("src/main/res/raw").listFiles { f -> f.name.endsWith(".mp3") }.orEmpty()
        assertTrue("no res/raw mp3s found from ${File(".").absolutePath}", files.isNotEmpty())
        val bad = files.mapNotNull { f ->
            when (val rate = firstFrameRate(f.readBytes())) {
                44100, 48000 -> null
                null -> "${f.name}: not MPEG-1"
                else -> "${f.name}: $rate Hz"
            }
        }
        assertTrue("bad formats: $bad", bad.isEmpty())
    }

    /** Sample rate of the first frame if it is MPEG-1, else null. */
    private fun firstFrameRate(b: ByteArray): Int? {
        var i = 0
        if (b.size > 10 && b[0] == 'I'.code.toByte() && b[1] == 'D'.code.toByte() && b[2] == '3'.code.toByte()) {
            i = 10 + ((b[6].toInt() and 0x7f) shl 21 or ((b[7].toInt() and 0x7f) shl 14) or
                ((b[8].toInt() and 0x7f) shl 7) or (b[9].toInt() and 0x7f))
        }
        while (i + 3 < b.size) {
            val b1 = b[i + 1].toInt() and 0xff
            val b2 = b[i + 2].toInt() and 0xff
            val version = (b1 shr 3) and 3 // 3 = MPEG-1, 2 = MPEG-2, 0 = MPEG-2.5, 1 = reserved
            val layer = (b1 shr 1) and 3 // 1 = Layer III
            val bitrateIdx = b2 shr 4
            val rateIdx = (b2 shr 2) and 3
            // A real Layer III header, not a stray 0xFFE in tag/padding bytes.
            if ((b[i].toInt() and 0xff) == 0xff && (b1 and 0xe0) == 0xe0 &&
                version != 1 && layer == 1 && bitrateIdx in 1..14 && rateIdx != 3
            ) {
                return if (version == 3) intArrayOf(44100, 48000, 32000)[rateIdx] else null
            }
            i++
        }
        return null
    }
}
