package io.github.probably_oxy.drift.data

import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EqCurveTest {

    @Test
    fun `bands clamp to the range and snap to whole steps`() {
        val c = EqCurve.FLAT.with(EqBand.LOW, 9f).with(EqBand.MID, -30f).with(EqBand.HIGH, 2.4f)
        assertEquals(EqCurve(6f, -12f, 2f), c)
        assertEquals(EqCurve(0f, 0f, 0f), EqCurve(Float.NaN, 0.4f, -0.4f).sanitized())
    }

    @Test
    fun `pre-gain drops by the largest boost only`() {
        assertEquals(-4f, EqCurve(4f, 0f, -3f).preGainDb)
        assertEquals(-6f, EqCurve(2f, 6f, -12f).preGainDb)
        assertEquals(0f, EqCurve(-5f, -1f, -12f).preGainDb, 0f)
    }

    @Test
    fun `missing or unreadable modes fall back to their factory curve`() {
        val all = EqCurve.allFrom(mapOf("PHONES" to EqCurve(1f, 2f, 3f), "BOGUS" to EqCurve(6f)))
        assertEquals(EqCurve(1f, 2f, 3f), all[OutputMode.PHONES])
        assertEquals(EqCurve.factory(OutputMode.SPEAKER), all[OutputMode.SPEAKER])
        assertEquals(EqCurve.FLAT, all[OutputMode.STEREO])
        assertEquals(3, EqCurve.allFrom(null).size)
    }

    @Test
    fun `curves survive the JSON round trip`() {
        val all = EqCurve.allFrom(null) + (OutputMode.STEREO to EqCurve(-3f, 1f, 0f))
        val json = PresetStore.DriftJson.encodeToString(EqCurve.toStored(all))
        val back = EqCurve.allFrom(PresetStore.DriftJson.decodeFromString<Map<String, EqCurve>>(json))
        assertEquals(all, back)
        assertTrue(json.contains("STEREO"))
    }

    @Test
    fun `speaker factory curve is the old fixed speaker voicing`() {
        assertEquals(EqCurve(lowDb = 4f, highDb = -3f), EqCurve.factory(OutputMode.SPEAKER))
        assertTrue(EqCurve.factory(OutputMode.PHONES).isFlat)
    }
}
