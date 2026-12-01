package io.github.probably_oxy.drift.audio.pcm

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.ShortBuffer
import java.nio.channels.FileChannel

/**
 * Decoded audio ready for the mixer: interleaved 16-bit samples.
 * [samples] is usually a read-only view of a memory-mapped cache file, so it
 * costs no Java heap and the OS can page it out and back in.
 */
class PcmClip(
    val sampleRate: Int,
    val channels: Int,
    val samples: ShortBuffer,
) {
    val frames: Int get() = samples.capacity() / channels
    val durationMs: Long get() = frames * 1000L / sampleRate
}

/**
 * The decode-once cache's file format: a 16-byte header then little-endian
 * interleaved 16-bit PCM.
 *
 *     0  "DPCM"        magic
 *     4  int version   [VERSION]
 *     8  int sampleRate
 *    12  int channels
 *    16  samples…
 *
 * Plain java.io/nio, no Android types, so it is unit-tested on the JVM.
 * Writes go to a temp file that is renamed into place, so a reader never sees
 * a half-written file (e.g. if the process dies mid-decode).
 */
object PcmFile {

    private const val MAGIC = 0x4D435044 // "DPCM" read little-endian
    const val VERSION = 1
    private const val HEADER_BYTES = 16

    fun write(file: File, sampleRate: Int, channels: Int, samples: ShortArray) {
        require(channels > 0 && samples.size % channels == 0) { "Bad channel layout" }
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        val buf = ByteBuffer.allocate(HEADER_BYTES + samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(MAGIC).putInt(VERSION).putInt(sampleRate).putInt(channels)
        buf.asShortBuffer().put(samples)
        tmp.outputStream().use { it.write(buf.array()) }
        if (!tmp.renameTo(file)) {
            tmp.delete()
            error("Could not move ${tmp.name} into place")
        }
    }

    /** The clip in [file], memory-mapped; null if it is missing or not a valid cache file. */
    fun read(file: File): PcmClip? {
        if (!file.isFile || file.length() < HEADER_BYTES) return null
        return runCatching {
            RandomAccessFile(file, "r").use { raf ->
                val map = raf.channel.map(FileChannel.MapMode.READ_ONLY, 0, raf.length())
                    .order(ByteOrder.LITTLE_ENDIAN)
                if (map.getInt(0) != MAGIC || map.getInt(4) != VERSION) return null
                val rate = map.getInt(8)
                val channels = map.getInt(12)
                val dataBytes = raf.length() - HEADER_BYTES
                if (rate <= 0 || channels <= 0 || dataBytes % (2L * channels) != 0L) return null
                map.position(HEADER_BYTES)
                // The mapping stays valid after the file is closed.
                val samples = map.slice().order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                PcmClip(rate, channels, samples)
            }
        }.getOrNull()
    }
}
