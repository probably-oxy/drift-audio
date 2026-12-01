package io.github.probably_oxy.drift.audio.pcm

import org.junit.Assert.assertEquals
import org.junit.Test

class GaplessTrimTest {

    // Real numbers from the OnePlus check: marswind, 48 kHz, container 20.04 s.
    private val container = 961_920L
    private val delay = 576
    private val padding = 1344

    @Test
    fun `decoder already trimmed - leave it`() {
        assertEquals(0 to 0, gaplessTrim(960_000, container, delay, padding))
    }

    @Test
    fun `decoder did not trim - cut delay and padding`() {
        assertEquals(delay to padding, gaplessTrim(961_920, container, delay, padding))
    }

    @Test
    fun `no container length - trust the extractor`() {
        assertEquals(delay to padding, gaplessTrim(961_920, null, delay, padding))
    }

    @Test
    fun `no gapless info - nothing to cut`() {
        assertEquals(0 to 0, gaplessTrim(960_000, container, 0, 0))
    }

    @Test
    fun `tiny decode never cuts past its end`() {
        assertEquals(10 to 0, gaplessTrim(10, null, delay, padding))
    }
}
