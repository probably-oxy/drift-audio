package io.github.probably_oxy.drift.audio.pcm

import java.io.File
import java.nio.ShortBuffer
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/** Decoded audio in memory, interleaved 16-bit, before it becomes a [PcmClip]. */
class PcmData(val sampleRate: Int, val channels: Int, val samples: ShortArray) {
    /** A clip backed by this array (heap; for imports too big for the disk cache). */
    fun toClip(): PcmClip = PcmClip(sampleRate, channels, ShortBuffer.wrap(samples).asReadOnlyBuffer())
}

/**
 * Disk cache for decoded user-import clips (MIXER_V2_PLAN.md, A1), separate
 * from the built-ins' [PcmCache]: capped at [capBytes], least recently used
 * evicted first. See [ImportPlan] for which clips come here.
 *
 * Keys come from the file's own size and modification time ([key]), not the
 * app version, so an app update keeps the cache and a replaced file re-decodes.
 *
 * Evicting a clip that's still playing is safe: it's memory-mapped, and on
 * Linux a mapping stays valid after its file is deleted.
 *
 * Plain java.io: no Android types, unit-tested on the JVM.
 */
class ImportPcmCache(
    private val dir: File,
    private val capBytes: Long = ImportPlan.DISK_CAP_BYTES,
    private val now: () -> Long = System::currentTimeMillis,
    /** How a cache file is opened; tests swap in a heap copy (Windows can't
     *  delete a memory-mapped file, so eviction couldn't be tested there). */
    private val read: (File) -> PcmClip? = PcmFile::read,
) {
    private val locks = ConcurrentHashMap<String, Any>()

    /** The cached clip for [key], or decode it with [decode], store it and trim the cache. Blocking. */
    fun clipFor(key: String, decode: () -> PcmData): PcmClip {
        cached(key)?.let { return it }
        // One decode per key at a time (a sound removed and re-added mid-decode).
        return synchronized(locks.computeIfAbsent(key) { Any() }) {
            cached(key) ?: run {
                val pcm = decode()
                val file = fileFor(key)
                PcmFile.write(file, pcm.sampleRate, pcm.channels, pcm.samples)
                file.setLastModified(now())
                evict(keep = file)
                read(file) ?: error("Cache file unreadable right after writing: $file")
            }
        }
    }

    /** The cached clip for [key] (marking it recently used), or null. Doesn't decode. */
    fun cached(key: String): PcmClip? {
        val file = fileFor(key)
        val clip = read(file) ?: return null
        file.setLastModified(now())
        return clip
    }

    /** Delete least-recently-used clips until the cache fits in [capBytes]; never [keep]. */
    internal fun evict(keep: File? = null) {
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(EXT) }?.toList() ?: return
        var total = files.sumOf { it.length() }
        if (total <= capBytes) return
        for (f in files.sortedWith(compareBy<File>({ it.lastModified() }, { it.name }))) {
            if (total <= capBytes) break
            if (f == keep) continue
            val size = f.length()
            if (f.delete()) total -= size
        }
    }

    private fun fileFor(key: String): File = File(dir, key + EXT)

    companion object {
        private const val EXT = ".pcm"

        /**
         * Cache key for one segment of an imported file: the file ([uri]) as it
         * is now ([fileLength], [fileModifiedMs]) and the window in it.
         */
        fun key(uri: String, fileLength: Long, fileModifiedMs: Long, startMs: Long, endMs: Long?): String =
            MessageDigest.getInstance("SHA-1")
                .digest("$uri|$fileLength|$fileModifiedMs|$startMs|${endMs ?: "end"}".toByteArray())
                .joinToString("") { "%02x".format(it) }
    }
}
