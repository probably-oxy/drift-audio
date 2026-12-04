package io.github.probably_oxy.drift.audio.mix

import android.content.Context
import android.content.pm.ApplicationInfo
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.PowerManager
import android.os.Process
import android.util.Log
import androidx.core.content.edit
import io.github.probably_oxy.drift.audio.FileSoundSource
import io.github.probably_oxy.drift.audio.pcm.PcmCache
import io.github.probably_oxy.drift.audio.pcm.PcmClip
import io.github.probably_oxy.drift.data.CustomSound
import io.github.probably_oxy.drift.data.VariantKind
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReferenceArray

/**
 * Decode-once playback (DECODE_ONCE_PLAN.md, P2): every built-in sound in the
 * mix plays through ONE [Mixer] on ONE thread into ONE [AudioTrack], from PCM
 * decoded once into [PcmCache]. Replaces a pair of ExoPlayers per sound, each
 * decoding MP3 all night on its own thread.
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
 *
 * Mute and duck are the track's volume ([setMasterGain]), heard at once. Per-
 * sound volume goes through the mixer, so it's heard after the buffer
 * ([BUFFER_MS]) drains.
 */
class MixEngine(
    context: Context,
    private val audioSessionId: Int,
    /** Called (on a decode thread) when none of a sound's segments could be
     *  decoded, so the caller can play it another way instead of silence. */
    private val onDecodeFailed: (soundId: String) -> Unit = {},
) {

    private val appContext = context.applicationContext
    private val cache = PcmCache(appContext)
    private val mixer = Mixer(PcmCache.TARGET_RATE)
    private val commands = LinkedBlockingQueue<() -> Unit>()

    @Volatile private var released = false
    @Volatile private var masterGain = 1f

    // Mix-thread only.
    private var playing = false
    private var track: AudioTrack? = null
    private var trackRunning = false
    private var flushPending = false
    private val decodes = HashMap<String, Segments>()

    private val firstDecoder = decoderThread("DriftPcmFirst", Thread.NORM_PRIORITY)
    private val restDecoder = decoderThread("DriftPcmRest", Thread.MIN_PRIORITY)

    private val wakeLock =
        (appContext.getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Drift:mix")
            .apply { setReferenceCounted(false) }

    private val thread = Thread(::loop, "DriftMix").apply { start() }

    /** True if [source] can play here: a built-in whose segments are whole files.
     *  User imports stay on the ExoPlayer path (decision 2a). */
    fun supports(source: FileSoundSource): Boolean =
        !source.id.startsWith(CustomSound.ID_PREFIX) && source.segments.all(cache::supports)

    // ── Commands (any thread; applied on the mix thread) ─────────────────────

    fun addLayer(source: FileSoundSource, volume: Float) {
        val id = source.id
        val segments = Segments(source)
        val gainTrim = source.gainTrim
        val gap = gapOf(source)
        post {
            decodes.remove(id)?.cancelled = true
            decodes[id] = segments
            mixer.addLayer(id, segments, volume, gainTrim, gap)
        }
        segments.startDecoding()
    }

    fun removeLayer(id: String, fadeMs: Long) = post {
        decodes.remove(id)?.cancelled = true
        mixer.removeLayer(id, fadeMs)
    }

    fun setGain(id: String, volume: Float, gainTrim: Float) = post { mixer.setGain(id, volume, gainTrim) }

    fun setGap(source: FileSoundSource) {
        val gap = gapOf(source)
        post { mixer.setGap(source.id, gap) }
    }

    fun setEqEnabled(enabled: Boolean) = post { mixer.setEqEnabled(enabled) }

    fun setPlaying(play: Boolean) = post { playing = play }

    /** Mute (0) / duck: applied to the track at once, not via the buffer. */
    fun setMasterGain(gain: Float) {
        if (gain == masterGain) return
        masterGain = gain
        post { track?.setVolume(gain) }
    }

    /** Hard stop: drop every layer and whatever is still queued in the track. */
    fun stopNow() = post {
        decodes.values.forEach { it.cancelled = true }
        decodes.clear()
        mixer.clear()
        flushPending = true
    }

    fun release() {
        released = true
        firstDecoder.shutdownNow()
        restDecoder.shutdownNow()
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

    /** One sound's segments, filled in by the decode threads as they finish. */
    private inner class Segments(private val source: FileSoundSource) : SegmentSet {
        private val clips = AtomicReferenceArray<PcmClip?>(source.segments.size)

        @Volatile var cancelled = false

        override val count: Int get() = clips.length()
        override fun clip(index: Int): PcmClip? = clips.get(index)

        private val finished = AtomicInteger()
        private val failed = AtomicInteger()

        /** First segment (random, as the mixer would pick) ahead of the queue. */
        fun startDecoding() {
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
                        onDecodeFailed(source.id)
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

        private const val PREFS = "drift_debug"
        private const val KEY_ENABLED = "mix_engine"

        /**
         * Always on in release builds. Debug builds keep an adb switch (see
         * MixEngineReceiver) to compare against the old per-sound ExoPlayer
         * path, e.g. for battery reports. Read when the playback service starts.
         */
        fun isEnabled(context: Context): Boolean {
            val debuggable = context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
            return !debuggable ||
                context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, true)
        }

        fun setEnabled(context: Context, enabled: Boolean) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit {
                putBoolean(KEY_ENABLED, enabled)
            }
        }

        fun gapOf(source: FileSoundSource): Mixer.GapMs? =
            source.variants
                .firstOrNull { it.id == source.variantId && it.kind == VariantKind.FREQUENCY }
                ?.let { Mixer.GapMs(it.minGapMs, it.maxGapMs) }
    }
}
