package io.github.probably_oxy.drift.audio

import android.content.Context
import android.media.AudioManager
import android.media.AudioAttributes as PlatformAudioAttributes
import android.media.AudioFocusRequest
import android.os.Handler
import android.os.Looper
import android.util.Log
import io.github.probably_oxy.drift.audio.mix.MixEngine
import io.github.probably_oxy.drift.data.OutputMode
import io.github.probably_oxy.drift.data.PresetLayer

/**
 * The set of active sounds, global play/pause, volume, mute/duck and audio
 * focus. The audio itself is one [MixEngine] (one mixer thread, one
 * AudioTrack) for every sound, built-in or imported (MIXER_V2_PLAN.md).
 *
 * Audio focus is handled once here for the whole mix: layers are audible only
 * when the user wants playback ([masterPlaying]) AND we hold focus.
 *
 * [onStateChanged] fires after any change so the [MixerPlayer] can refresh what
 * the MediaSession/notification shows.
 */
class PlaybackEngine(private val context: Context) {

    /** Active sounds, in the order they were added. */
    private val layers = LinkedHashMap<String, FileSoundSource>()

    /** Active sounds none of whose audio could be decoded: silent, flagged on their card. */
    private val failed = HashSet<String>()

    /** User intent to play the mix. Actual sound also requires [hasFocus]. */
    private var masterPlaying = false
    private var hasFocus = false

    /** 1.0 normally; lowered while another app transiently ducks us. */
    private var duckFactor = 1f

    /** When true the mix is silenced (effective volume 0) but every layer keeps
     *  running and the transport stays "playing" — a volume mute, not a pause. */
    private var muted = false

    /** Called on the app main thread after any state change. */
    var onStateChanged: (() -> Unit)? = null

    private val audioManager =
        context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private var outputMode = OutputMode.SPEAKER

    private val mainHandler = Handler(Looper.getMainLooper())

    private val mix = MixEngine(context, audioManager.generateAudioSessionId()) { id ->
        mainHandler.post { onDecodeFailed(id) }
    }

    /** SPEAKER applies the bass-lift/treble-tame voicing; STEREO/PHONES are flat. */
    private val eqEnabled: Boolean get() = outputMode == OutputMode.SPEAKER

    private val focusRequest: AudioFocusRequest =
        AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(
                PlatformAudioAttributes.Builder()
                    .setUsage(PlatformAudioAttributes.USAGE_MEDIA)
                    .setContentType(PlatformAudioAttributes.CONTENT_TYPE_MUSIC)
                    .build(),
            )
            .setOnAudioFocusChangeListener(::onFocusChange)
            .build()

    // ── Public state the MixerPlayer reads ──────────────────────────────────

    /** Active sounds that couldn't be decoded (see [failed]). */
    fun failedLayerIds(): Set<String> = failed.toSet()

    /** True when the mix is audibly playing right now. */
    val isPlaying: Boolean get() = masterPlaying && hasFocus && layers.isNotEmpty()

    /** True while the mix is silenced by the mute toggle (layers still running). */
    val isMuted: Boolean get() = muted

    /** True when at least one layer is selected (mix is non-empty). */
    val hasLayers: Boolean get() = layers.isNotEmpty()

    fun isLayerActive(id: String): Boolean = layers.containsKey(id)

    fun activeLayerIds(): Set<String> = layers.keys.toSet()

    /** Snapshot of the live mix (id, variant, volume per active layer), for the
     *  client to rehydrate its own state from — e.g. after an Activity recreate
     *  (rotation) or a fresh MediaController connection. */
    fun activeLayersSnapshot(): List<PresetLayer> =
        layers.map { (id, source) -> PresetLayer(id, source.variantId, source.volume) }

    // ── Layer management ────────────────────────────────────────────────────

    /** Add the layer if absent, remove it if present. Returns now-active?. */
    fun toggleLayer(source: FileSoundSource): Boolean {
        return if (layers.containsKey(source.id)) {
            removeLayer(source.id)
            false
        } else {
            addLayer(source)
            true
        }
    }

    fun addLayer(source: FileSoundSource) {
        if (layers.containsKey(source.id)) return

        // First active layer turns playback intent on (tap-to-play UX).
        if (layers.isEmpty()) masterPlaying = true

        // Insert and acquire focus BEFORE starting: isPlaying depends on the
        // layer count and focus, so both must be settled before the layer fades in.
        layers[source.id] = source
        failed -= source.id // a retry: decoding starts afresh
        ensureFocus()
        mix.setMasterGain(masterGain())
        mix.addLayer(source, source.volume)
        mix.setPlaying(isPlaying)
        onStateChanged?.invoke()
    }

    fun removeLayer(id: String) {
        layers.remove(id) ?: return
        failed -= id
        mix.removeLayer(id, REMOVE_FADE_MS) // ease out rather than hard-cutting a loud moment
        if (layers.isEmpty()) {
            masterPlaying = false
            muted = false // an emptied mix starts fresh — never silently muted
            abandonFocus()
        }
        onStateChanged?.invoke()
    }

    fun setVolume(id: String, volume: Float) {
        val source = layers[id] ?: return
        source.volume = volume
        mix.setGain(id, source.volume, source.gainTrim)
        onStateChanged?.invoke()
    }

    /** Change the active layer's selected variant (e.g. a FREQUENCY variant's
     *  gap timing). Takes effect at the next segment boundary — never interrupts
     *  a running crossfade or gap. */
    fun setVariant(id: String, variantId: String?) {
        val source = layers[id] ?: return
        source.variantId = variantId
        mix.setGap(source)
        onStateChanged?.invoke()
    }

    /** Live loudness trim (linear gain incl. the catalogue's own correction, pre-limiter). */
    fun setGainTrim(id: String, gainLinear: Float) {
        val source = layers[id] ?: return
        source.gainTrim = gainLinear
        mix.setGain(id, source.volume, gainLinear)
    }

    /** Silence (true) or restore (false) the whole mix without pausing it. Every
     *  layer keeps running, so [isPlaying] and the cards/notification stay live. */
    fun setMuted(value: Boolean) {
        if (value == muted) return
        muted = value
        applyVolume()
        onStateChanged?.invoke()
    }

    /** Global listening-context voicing; applied to every active layer. */
    fun setOutputMode(mode: OutputMode) {
        outputMode = mode
        mix.setEqEnabled(eqEnabled)
    }

    // ── Global transport (drives the notification play/pause) ────────────────

    fun setMasterPlaying(playing: Boolean) {
        if (playing == masterPlaying) return
        masterPlaying = playing
        if (playing) {
            hasFocus = if (layers.isNotEmpty()) requestFocus() else false
        } else {
            abandonFocus()
        }
        applyPlayWhenReady()
        onStateChanged?.invoke()
    }

    /** Stop everything and release. Tears the mix down to empty. */
    fun stopAll() {
        masterPlaying = false
        muted = false
        abandonFocus()
        layers.clear()
        failed.clear()
        mix.stopNow()
        onStateChanged?.invoke()
    }

    /**
     * Gently fade the whole mix to silence over [durationMs], then stop — used
     * when the sleep timer expires so playback doesn't end with a hard cut.
     * Each layer fades and releases itself; the engine empties immediately so
     * state (notification, isPlaying) reflects "stopped" right away.
     */
    fun fadeOutAndStop(durationMs: Long) {
        if (layers.isEmpty()) return
        masterPlaying = false
        muted = false
        abandonFocus()
        layers.keys.forEach { mix.removeLayer(it, durationMs) }
        layers.clear()
        failed.clear()
        onStateChanged?.invoke()
    }

    fun release() {
        mainHandler.removeCallbacksAndMessages(null)
        layers.clear()
        mix.release()
        abandonFocus()
        onStateChanged = null
    }

    // ── Internals ───────────────────────────────────────────────────────────

    /** None of [id]'s audio would decode: it stays in the mix (silent) with an
     *  error on its card, until the user removes it. */
    private fun onDecodeFailed(id: String) {
        if (id !in layers) return
        Log.w("DriftEngine", "No audio decoded for $id")
        failed += id
        onStateChanged?.invoke()
    }

    private fun applyPlayWhenReady() {
        mix.setPlaying(isPlaying)
    }

    private fun applyVolume() {
        mix.setMasterGain(masterGain())
    }

    /** Mix-wide factor on every layer's volume: the mute toggle and the transient duck. */
    private fun masterGain(): Float = if (muted) 0f else duckFactor

    /** Acquire focus if we want playback, have layers, and don't hold it yet. */
    private fun ensureFocus() {
        if (masterPlaying && layers.isNotEmpty() && !hasFocus) {
            hasFocus = requestFocus()
        }
    }

    private fun requestFocus(): Boolean =
        audioManager.requestAudioFocus(focusRequest) ==
            AudioManager.AUDIOFOCUS_REQUEST_GRANTED

    private fun abandonFocus() {
        if (hasFocus) {
            audioManager.abandonAudioFocusRequest(focusRequest)
            hasFocus = false
        }
    }

    private fun onFocusChange(change: Int) {
        when (change) {
            AudioManager.AUDIOFOCUS_GAIN -> {
                hasFocus = true
                duckFactor = 1f
                applyVolume()
                applyPlayWhenReady()
            }
            AudioManager.AUDIOFOCUS_LOSS -> {
                // Permanent: another app took over. Stay paused, drop intent.
                hasFocus = false
                masterPlaying = false
                applyPlayWhenReady()
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                // Temporary (e.g. a call): pause but keep intent to resume.
                hasFocus = false
                applyPlayWhenReady()
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                duckFactor = 0.3f
                applyVolume()
            }
        }
        onStateChanged?.invoke()
    }

    private companion object {
        /** Fade when a single sound is switched off. */
        const val REMOVE_FADE_MS = 800L
    }
}
