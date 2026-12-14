package io.github.probably_oxy.drift.audio.mix

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.PowerManager
import android.os.Process
import android.util.Log
import io.github.probably_oxy.drift.audio.FileSoundSource
import io.github.probably_oxy.drift.audio.pcm.ImportPcmCache
import io.github.probably_oxy.drift.audio.pcm.PcmCache
import io.github.probably_oxy.drift.audio.pcm.PcmClip
import io.github.probably_oxy.drift.data.CustomSound
import io.github.probably_oxy.drift.data.EqCurve
import io.github.probably_oxy.drift.data.VariantKind
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReferenceArray

/**
 * Decode-once playback (DECODE_ONCE_PLAN.md, MIXER_V2_PLAN.md): every sound in
 * the mix plays through ONE [Mixer] on ONE thread into ONE [AudioTrack].
 * Built-ins are decoded once into [PcmCache]; user imports as [ImportSegments]
 * decides (cached, windowed or streamed — imports can be hours long).
 *
 * Threads:
 * - the caller (main thread) only queues commands — nothing blocks it;
 * - "DriftMix" drains them, renders [BLOCK_FRAMES] at a time and sleeps in
 *   AudioTrack's blocking write, so it wakes ~10× a second while playing and
 *   not at all while paused or empty;
 * - two decode threads fill each sound's [SegmentSet] in the background: one
 *   for each sound's FIRST segment (so a sound can start as soon as possible),
 *   one for the rest. A sound is silent until its first segment is ready
 *   (≈0.2–0.5 s; ≈1.5 s the first time for the 44.1 kHz files), then fades in.
 *   A third, "DriftPcmImport", decodes imports' later windows and stream chunks,
 *   so a long built-in decode never holds up a stream that is playing.
 *
 * Mute and duck are the track's volume ([setMasterGain]), heard at once. Per-
 * sound volume goes through the mixer, so it's heard after the buffer
 * ([BUFFER_MS]) drains.
 */
/** A sound's segments being decoded in the background; [cancel] when it leaves the mix. */
internal interface DecodingSegments : SegmentSet {
    fun start()
    fun cancel()
}

class MixEngine(
    context: Context,
    private val audioSessionId: Int,
    /** Called (on a decode thread) when none of a sound's audio could be
     *  decoded: the layer is silent, and the UI should say so. */
    private val onDecodeFailed: (soundId: String) -> Unit = {},
) {

    private val appContext = context.applicationContext
    private val cache = PcmCache(appContext)
    private val importCache = ImportPcmCache(importCacheDir(appContext).apply { mkdirs() })
    private val mixer = Mixer(PcmCache.TARGET_RATE)
    private val commands = LinkedBlockingQueue<() -> Unit>()

    @Volatile private var released = false
    @Volatile private var masterGain = 1f

    // Mix-thread only.
    private var playing = false
    private var track: AudioTrack? = null
    private var trackRunning = false
    private var flushPending = false
    private val decodes = HashMap<String, DecodingSegments>()

    private val firstDecoder = decoderThread("DriftPcmFirst", Thread.NORM_PRIORITY)
    private val restDecoder = decoderThread("DriftPcmRest", Thread.MIN_PRIORITY)
    private val importDecoder = decoderThread("DriftPcmImport", Thread.MIN_PRIORITY)

    private val wakeLock =
        (appContext.getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Drift:mix")
            .apply { setReferenceCounted(false) }

    private val thread = Thread(::loop, "DriftMix").apply { start() }

    // ── Commands (any thread; applied on the mix thread) ─────────────────────

    fun addLayer(source: FileSoundSource, volume: Float) {
        val id = source.id
        val fail = { onDecodeFailed(id) }
        val segments: DecodingSegments =
            if (id.startsWith(CustomSound.ID_PREFIX) || !source.segments.all(cache::supports)) {
                ImportSegments(appContext, id, source.segments, importCache, firstDecoder, importDecoder, fail)
            } else {
                Segments(source, fail)
            }
        val gainTrim = source.gainTrim
        val gap = gapOf(source)
        post {
            decodes.remove(id)?.cancel()
            decodes[id] = segments
            mixer.addLayer(id, segments, volume, gainTrim, gap)
        }
        segments.start()
    }

    fun removeLayer(id: String, fadeMs: Long) = post {
        decodes.remove(id)?.cancel()
        mixer.removeLayer(id, fadeMs)
    }

    fun setGain(id: String, volume: Float, gainTrim: Float) = post { mixer.setGain(id, volume, gainTrim) }

    fun setGap(source: FileSoundSource) {
        val gap = gapOf(source)
        post { mixer.setGap(source.id, gap) }
    }

    fun setEq(curve: EqCurve) = post { mixer.setEq(curve) }

    fun setPlaying(play: Boolean) = post { playing = play }

    /** Mute (0) / duck: applied to the track at once, not via the buffer. */
    fun setMasterGain(gain: Float) {
        if (gain == masterGain) return
        masterGain = gain
        post { track?.setVolume(gain) }
    }

    /** Hard stop: drop every layer and whatever is still queued in the track. */
    fun stopNow() = post {
        decodes.values.forEach { it.cancel() }
        decodes.clear()
        mixer.clear()
        flushPending = true
    }

    fun release() {
        released = true
        firstDecoder.shutdownNow()
        restDecoder.shutdownNow()
        // Not shutdownNow: lets queued stream closes release their decoders.
        // A decode task still queued sees [released]/its cancel and returns.
        commands.add {
            decodes.values.forEach { it.cancel() }
            decodes.clear()
            importDecoder.shutdown()
        }
        commands.add {} // wake the mix thread so it can exit
    }

    private fun post(command: () -> Unit) {
        commands.add(command)
    }

    // ── Mix thread ───────────────────────────────────────────────────────────

    private fun loop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
        val block = ShortArray(BLOCK_FRAMES * 2)
        try {
            while (!released) {
                while (true) commands.poll()?.invoke() ?: break
                if (flushPending) {
                    flushPending = false
                    track?.let { it.pause(); it.flush() }
                    trackRunning = false
                }
                if (!(playing && mixer.hasLayers)) {
                    idle()
                    commands.take().invoke() // sleep until the next command
                    continue
                }
                val t = ensureTrack() ?: break
                if (!trackRunning) {
                    wakeLock.acquire(WAKE_LOCK_TIMEOUT_MS)
                    t.play()
                    trackRunning = true
                }
                mixer.render(block, BLOCK_FRAMES)
                if (!writeFully(t, block)) {
                    // Dead track (e.g. the audio server restarted): build a new one.
                    Log.w(TAG, "AudioTrack write failed; recreating it")
                    t.release()
                    track = null
                    trackRunning = false
                }
            }
        } catch (e: InterruptedException) {
            // released
        } finally {
            track?.release()
            track = null
            if (wakeLock.isHeld) wakeLock.release()
        }
    }

    /** Nothing to render: pause (user paused, keep the buffer) or stop (mix
     *  empty — lets the last fade play out), and let the CPU sleep. */
    private fun idle() {
        if (trackRunning) {
            track?.let { if (mixer.hasLayers) it.pause() else it.stop() }
            trackRunning = false
        }
        if (wakeLock.isHeld) wakeLock.release()
    }

    private fun writeFully(t: AudioTrack, data: ShortArray): Boolean {
        var off = 0
        while (off < data.size && !released) {
            val n = t.write(data, off, data.size - off)
            if (n < 0) return false
            off += n
        }
        return true
    }

    private fun ensureTrack(): AudioTrack? {
        track?.let { return it }
        return runCatching { buildTrack() }
            .onFailure { Log.e(TAG, "Could not create AudioTrack", it) }
            .getOrNull()
            ?.also {
                it.setVolume(masterGain)
                track = it
            }
    }

    private fun buildTrack(): AudioTrack {
        val rate = PcmCache.TARGET_RATE
        val minBytes = AudioTrack.getMinBufferSize(
            rate, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT,
        )
        val bytes = maxOf(minBytes, rate * BUFFER_MS / 1000 * 4)
        return AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(rate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                    .build(),
            )
            .setBufferSizeInBytes(bytes)
            .setTransferMode(AudioTrack.MODE_STREAM)
            // Lets the platform use its deep (low-wake-up) output path.
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_POWER_SAVING)
            .setSessionId(audioSessionId)
            .build()
    }

    // ── Background decoding ──────────────────────────────────────────────────

    /** A built-in's segments (whole files), filled in by the decode threads as they finish. */
    private inner class Segments(
        private val source: FileSoundSource,
        private val onFailed: () -> Unit,
    ) : DecodingSegments {
        private val clips = AtomicReferenceArray<PcmClip?>(source.segments.size)

        @Volatile private var cancelled = false

        override fun cancel() {
            cancelled = true
        }

        override val count: Int get() = clips.length()
        override fun clip(index: Int): PcmClip? = clips.get(index)

        private val finished = AtomicInteger()
        private val failed = AtomicInteger()

        /** First segment (random, as the mixer would pick) ahead of the queue. */
        override fun start() {
            val order = source.segments.indices.shuffled()
            if (order.isEmpty()) return
            submit(firstDecoder, order.first())
            order.drop(1).forEach { submit(restDecoder, it) }
        }

        private fun submit(executor: ExecutorService, index: Int) {
            runCatching {
                executor.execute {
                    if (cancelled || released) return@execute
                    runCatching { cache.clipFor(source.segments[index]) }
                        .onSuccess { clips.set(index, it) }
                        .onFailure {
                            Log.e(TAG, "Decode failed: ${source.id} #$index", it)
                            failed.incrementAndGet()
                        }
                    if (finished.incrementAndGet() == count && failed.get() == count && !cancelled) {
                        onFailed()
                    }
                }
            } // RejectedExecutionException after release: nothing to do.
        }
    }

    private fun decoderThread(name: String, priority: Int): ExecutorService =
        Executors.newSingleThreadExecutor { r -> Thread(r, name).apply { this.priority = priority } }

    companion object {
        private const val TAG = "DriftMix"

        /** Frames rendered per wake-up: 100 ms. */
        const val BLOCK_FRAMES = PcmCache.TARGET_RATE / 10

        /** Track buffer: how far ahead the mix is rendered, i.e. how late a
         *  slider move is heard. */
        const val BUFFER_MS = 500

        /** Safety net only; released whenever the mix pauses or empties. */
        private const val WAKE_LOCK_TIMEOUT_MS = 24 * 60 * 60 * 1000L

        /** Where decoded imports are cached (outside [PcmCache]'s folder, which
         *  that cache empties on every app update). */
        fun importCacheDir(context: Context): File = File(context.cacheDir, "pcm_import")

        fun gapOf(source: FileSoundSource): Mixer.GapMs? =
            source.variants
                .firstOrNull { it.id == source.variantId && it.kind == VariantKind.FREQUENCY }
                ?.let { Mixer.GapMs(it.minGapMs, it.maxGapMs) }
    }
}
