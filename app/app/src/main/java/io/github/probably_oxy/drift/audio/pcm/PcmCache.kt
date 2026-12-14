package io.github.probably_oxy.drift.audio.pcm

import android.content.Context
import android.os.SystemClock
import android.util.Log
import io.github.probably_oxy.drift.audio.Segment
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * Decode-once cache (see DECODE_ONCE_PLAN.md): each audio segment is decoded
 * to PCM at [TARGET_RATE] the first time it's needed and kept in
 * `cacheDir/pcm/`, then memory-mapped on every later play. The system may
 * clear cacheDir; a missing file is simply decoded again.
 *
 * Entries live in a folder named after the app's install time, so any app
 * update (which may change res/raw) starts a fresh cache, and the old folder
 * is deleted.
 *
 * Whole files only (built-in sounds); user imports go through
 * [ImportPcmCache] / the mix engine's import decoding instead.
 */
class PcmCache(context: Context) {

    private val appContext = context.applicationContext
    private val dir: File

    init {
        val stamp = runCatching {
            appContext.packageManager.getPackageInfo(appContext.packageName, 0).lastUpdateTime
        }.getOrDefault(0L)
        val root = File(appContext.cacheDir, "pcm")
        dir = File(root, stamp.toString())
        root.listFiles()?.filter { it != dir }?.forEach { it.deleteRecursively() }
    }

    /** True if [segment] can be served from PCM (a whole file, no clip window). */
    fun supports(segment: Segment): Boolean = segment.startMs == 0L && segment.endMs == null

    /** Cached and decoded already? Cheap; doesn't decode. */
    fun isCached(segment: Segment): Boolean = fileFor(segment).isFile

    /**
     * The segment's PCM at [TARGET_RATE], decoding (and resampling) it first if
     * it isn't cached. Blocking — call off the main thread.
     */
    fun clipFor(segment: Segment): PcmClip {
        require(supports(segment)) { "Clipped segments aren't cached: $segment" }
        val file = fileFor(segment)
        PcmFile.read(file)?.let { return it }
        // One decode per file at a time: two threads (e.g. a sound removed and
        // re-added mid-decode) must not write the same temp file together.
        return synchronized(locks.computeIfAbsent(file.name) { Any() }) {
            PcmFile.read(file) ?: decodeInto(segment, file)
        }
    }

    private fun decodeInto(segment: Segment, file: File): PcmClip {
        val t0 = SystemClock.elapsedRealtime()
        val decoded = PcmDecoder.decode(appContext, segment.uri)
        val t1 = SystemClock.elapsedRealtime()
        val samples = Resampler.resampleLoop(
            decoded.samples, decoded.channels, decoded.sampleRate, TARGET_RATE,
        )
        val t2 = SystemClock.elapsedRealtime()
        PcmFile.write(file, TARGET_RATE, decoded.channels, samples)
        val frames = samples.size / decoded.channels
        Log.i(
            TAG,
            "Cached ${segment.uri}: ${decoded.sampleRate} Hz x${decoded.channels} -> " +
                "$frames frames @ $TARGET_RATE (${frames * 1000L / TARGET_RATE} ms; " +
                "container ${decoded.containerDurationUs?.div(1000)} ms; " +
                "trimmed ${decoded.trimmedStartFrames}+${decoded.trimmedEndFrames} frames); " +
                "decode ${t1 - t0} ms, resample ${t2 - t1} ms",
        )
        return PcmFile.read(file) ?: error("Cache file unreadable right after writing: $file")
    }

    private val locks = ConcurrentHashMap<String, Any>()

    private fun fileFor(segment: Segment): File = File(dir, key(segment.uri) + ".pcm")

    private fun key(uri: String): String =
        MessageDigest.getInstance("SHA-1").digest(uri.toByteArray())
            .joinToString("") { "%02x".format(it) }

    companion object {
        /** The mixer's one sample rate. Every built-in is 48 kHz except wind and
         *  interstellarplasma (44.1 kHz), which are resampled when cached. */
        const val TARGET_RATE = 48_000
        private const val TAG = "DriftPcm"
    }
}
