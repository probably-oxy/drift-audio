package io.github.probably_oxy.drift.audio.pcm

/**
 * How a user import's segments are decoded for the mixer (MIXER_V2_PLAN.md,
 * A1). Imports can be hours long, so unlike built-ins they can't all be
 * decoded whole and kept:
 *
 * - [Mode.CLIP]: a segment up to [CLIP_MAX_MS] (a short file, or one ~45–90 s
 *   window of an auto-split file) is decoded whole, like a built-in segment.
 *   The decoded clips go to the disk cache ([ImportPcmCache]) only if the
 *   whole sound fits in it; a bigger sound would just churn the cache (every
 *   window written, evicted before it plays again — flash writes for nothing),
 *   so its clips are decoded into memory each time they play instead.
 * - [Mode.STREAM]: a longer (or unknown-length) segment — a file imported
 *   with auto-split off — is decoded front to back in chunks by one decoder
 *   that never seeks, so the chunks join seamlessly. Never cached: each chunk
 *   plays once per pass through the file.
 *
 * Pure: no Android types, unit-tested on the JVM.
 */
object ImportPlan {

    /** Longest segment decoded whole. Covers auto-split windows (< 90 s) and
     *  short unsplit files (< 90 s); 100 s of 48 kHz stereo ≈ 18 MB. */
    const val CLIP_MAX_MS = 100_000L

    /** Disk cache size for decoded imports (cacheDir; the system may clear it). */
    const val DISK_CAP_BYTES = 150L * 1024 * 1024

    enum class Mode { CLIP, STREAM }

    /** What one file of an import reports when opened (see [PcmStreamDecoder.probe]). */
    data class FileInfo(val durationMs: Long?, val channels: Int)

    fun modeFor(segmentMs: Long?): Mode =
        if (segmentMs != null && segmentMs <= CLIP_MAX_MS) Mode.CLIP else Mode.STREAM

    /** A segment's length: its window, or what's left of the file after [startMs]. Null if unknown. */
    fun segmentMs(startMs: Long, endMs: Long?, fileDurationMs: Long?): Long? =
        (endMs ?: fileDurationMs)?.minus(startMs)?.coerceAtLeast(0)

    /** Bytes of PCM [ms] of audio takes in the cache, at [rate] Hz, 16-bit. */
    fun pcmBytes(ms: Long, channels: Int, rate: Int = PcmCache.TARGET_RATE): Long =
        ms * rate / 1000 * channels * 2

    /**
     * Should this sound's CLIP segments go to the disk cache? Only when all of
     * them fit in [capBytes] together. [clipBytes]: one entry per CLIP segment.
     */
    fun useDiskCache(clipBytes: List<Long>, capBytes: Long = DISK_CAP_BYTES): Boolean =
        clipBytes.isNotEmpty() && clipBytes.sum() <= capBytes
}
