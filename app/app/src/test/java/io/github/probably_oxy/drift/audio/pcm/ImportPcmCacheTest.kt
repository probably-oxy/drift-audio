package io.github.probably_oxy.drift.audio.pcm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ImportPcmCacheTest {

    @get:Rule val tmp = TemporaryFolder()

    private var clock = 1_000_000L
    private fun tick(): Long { clock += 10_000; return clock }

    /** [frames] mono frames: 2 bytes each, after the 16-byte header. */
    private fun pcm(frames: Int, value: Short = 1) = PcmData(48_000, 1, ShortArray(frames) { value })

    private fun fileBytes(frames: Int) = 16L + frames * 2

    /** Reads cache files into the heap, so they stay deletable on Windows. */
    private val heapRead: (java.io.File) -> PcmClip? = { f ->
        if (!f.isFile) null else {
            val b = java.nio.ByteBuffer.wrap(f.readBytes()).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            val rate = b.getInt(8)
            val channels = b.getInt(12)
            b.position(16)
            val sb = b.slice().order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            PcmData(rate, channels, ShortArray(sb.remaining()).also { sb.get(it) }).toClip()
        }
    }

    private fun cache(cap: Long) = ImportPcmCache(tmp.root, capBytes = cap, now = { tick() }, read = heapRead)

    @Test
    fun key_changesWithFileAndWindow() {
        val base = ImportPcmCache.key("file:///a.mp3", 100, 5, 0, 45_000)
        assertEquals(base, ImportPcmCache.key("file:///a.mp3", 100, 5, 0, 45_000))
        assertNotEquals(base, ImportPcmCache.key("file:///b.mp3", 100, 5, 0, 45_000))
        assertNotEquals(base, ImportPcmCache.key("file:///a.mp3", 101, 5, 0, 45_000)) // replaced file
        assertNotEquals(base, ImportPcmCache.key("file:///a.mp3", 100, 6, 0, 45_000)) // touched file
        assertNotEquals(base, ImportPcmCache.key("file:///a.mp3", 100, 5, 45_000, 90_000))
        assertNotEquals(base, ImportPcmCache.key("file:///a.mp3", 100, 5, 0, null))
    }

    @Test
    fun decodesOnce_thenServesFromDisk() {
        val cache = cache(1_000_000)
        var decodes = 0
        val a = cache.clipFor("k") { decodes++; pcm(100, 7) }
        val b = cache.clipFor("k") { decodes++; pcm(100, 9) }
        assertEquals(1, decodes)
        assertEquals(100, b.frames)
        assertEquals(7.toShort(), b.samples.get(50))
        assertEquals(a.frames, b.frames)
        assertNull(cache.cached("other"))
    }

    @Test
    fun evicts_leastRecentlyUsed_untilUnderCap() {
        val cap = fileBytes(100) * 3 // room for three clips
        val cache = cache(cap)
        cache.clipFor("a") { pcm(100) }
        cache.clipFor("b") { pcm(100) }
        cache.clipFor("c") { pcm(100) }
        assertNotNull(cache.cached("a")) // a is now the most recently used
        cache.clipFor("d") { pcm(100) } // over the cap: b (oldest) goes
        assertNull(cache.cached("b"))
        assertNotNull(cache.cached("a"))
        assertNotNull(cache.cached("c"))
        assertNotNull(cache.cached("d"))
        assertTrue(tmp.root.listFiles()!!.sumOf { it.length() } <= cap)
    }

    @Test
    fun neverEvictsTheClipJustWritten_evenIfAloneOverCap() {
        val cache = cache(10)
        cache.clipFor("small") { pcm(1) }
        val big = cache.clipFor("big") { pcm(1000) }
        assertEquals(1000, big.frames)
        assertNotNull(cache.cached("big"))
        assertNull(cache.cached("small"))
    }

    @Test
    fun evictedClip_staysReadableWhileMapped() {
        // A playing clip whose file is evicted keeps playing (mapping outlives the
        // file). Linux (the phone) semantics: Windows refuses to delete a mapped file.
        org.junit.Assume.assumeFalse(System.getProperty("os.name").startsWith("Windows"))
        val cache = ImportPcmCache(tmp.root, capBytes = fileBytes(100), now = { tick() })
        val playing = cache.clipFor("a") { pcm(100, 42) }
        cache.clipFor("b") { pcm(100) }
        assertNull(cache.cached("a"))
        assertEquals(42.toShort(), playing.samples.get(99))
    }

    @Test
    fun ignoresForeignFiles() {
        tmp.newFile("notes.txt").writeText("x".repeat(10_000))
        val cache = cache(fileBytes(100))
        cache.clipFor("a") { pcm(100) }
        assertNotNull(cache.cached("a"))
        assertTrue(tmp.root.resolve("notes.txt").exists())
        assertFalse(cache.cached("zzz") != null)
    }
}
