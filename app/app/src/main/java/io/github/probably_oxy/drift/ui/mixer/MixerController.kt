package io.github.probably_oxy.drift.ui.mixer

import android.content.ComponentName
import android.os.Bundle
import android.util.Log
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.platform.LocalContext
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.MoreExecutors
import io.github.probably_oxy.drift.audio.AudioFiles
import io.github.probably_oxy.drift.audio.PlaybackService
import io.github.probably_oxy.drift.data.CustomSound
import io.github.probably_oxy.drift.data.LayerMemoryStore
import io.github.probably_oxy.drift.data.EqBand
import io.github.probably_oxy.drift.data.EqCurve
import io.github.probably_oxy.drift.data.OutputMode
import io.github.probably_oxy.drift.data.Preset
import io.github.probably_oxy.drift.data.PresetLayer
import io.github.probably_oxy.drift.data.PresetStore
import io.github.probably_oxy.drift.data.Sound
import io.github.probably_oxy.drift.data.SoundLibrary
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.debounce
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString

/**
 * The commands the mixer sends to the playback service. An interface so
 * [MixerController]'s state logic can be unit-tested against a fake; the real
 * one ([MediaControllerSession]) wraps a connected [MediaController].
 */
interface MixerSession {
    fun toggleLayer(soundId: String, volume: Float, variantId: String?)
    fun setVolume(soundId: String, volume: Float)
    fun setVariant(soundId: String, variantId: String?)
    fun setTrim(soundId: String, gain: Float)
    fun setTimer(durationMs: Long)
    fun cancelTimer()
    fun setOutputMode(mode: OutputMode)
    fun setEq(mode: OutputMode, curve: EqCurve)
    fun setMuted(muted: Boolean)
    fun applyPreset(preset: Preset)
    fun stop()
}

/**
 * The mixer screen's state and its commands to the playback service — a plain
 * class (no ViewModel, no Context) that MixerScreen reads and calls. Compose
 * observes it through snapshot state. Created and wired to the service by
 * [rememberMixerController].
 *
 * The service is the source of truth for the live mix: it echoes its state
 * back through session extras ([applySessionState]), and local state is only
 * ever an optimistic mirror of that.
 */
class MixerController(
    private val persistPresets: (List<Preset>) -> Unit,
    private val isPlayable: (soundId: String) -> Boolean = { id ->
        SoundLibrary.byId(id)?.let(AudioFiles::isPlayable) == true
    },
) {
    /** Null until the service connection is up (and again once it's released). */
    var session by mutableStateOf<MixerSession?>(null)
    val connected: Boolean get() = session != null

    var isPlaying by mutableStateOf(false)
    var muted by mutableStateOf(false)
        private set
    /** When the sleep timer ends ([android.os.SystemClock.elapsedRealtime]
     *  clock), or [PlaybackService.TIMER_INACTIVE]. The UI counts down itself. */
    var timerEndsAt by mutableLongStateOf(PlaybackService.TIMER_INACTIVE)
        private set
    val timerRunning: Boolean get() = timerEndsAt != PlaybackService.TIMER_INACTIVE
    var outputMode by mutableStateOf(OutputMode.SPEAKER)
        private set

    /** Every output mode's tone curve, mirrored from the service. */
    val eqCurves = mutableStateMapOf<OutputMode, EqCurve>().apply { putAll(EqCurve.allFrom(null)) }

    /** The curve playing now: the selected output mode's. */
    val eq: EqCurve get() = eqCurves[outputMode] ?: EqCurve.factory(outputMode)

    /** The selected mode's curve differs from its factory curve (RESET would change it). */
    val eqEdited: Boolean get() = eq != EqCurve.factory(outputMode)

    val activeIds = mutableStateListOf<String>()

    /** Active sounds the service couldn't decode: silent, their card shows an error. */
    val failedIds = mutableStateListOf<String>()

    // Sounds switched on by dragging their meter, awaiting the service's echo —
    // further drag events must adjust volume, not send a second toggle (which
    // would switch the sound straight back off).
    private val pendingOn = mutableStateListOf<String>()

    // Per-sound volume/variant memory: covers every sound the user has touched,
    // not just the active ones, and is saved to disk (layerMemory) so a sound
    // comes back the way it was left — after a toggle, Stop All or a restart.
    val volumes = mutableStateMapOf<String, Float>()
    val variantIds = mutableStateMapOf<String, String?>()
    val userPresets = mutableStateListOf<Preset>()

    // active = layer on AND the transport is running. Mute no longer pauses, so
    // muted layers stay "playing" here (highlighted, spinner running) — just silent.
    val playingNow: Boolean get() = isPlaying && activeIds.isNotEmpty()

    fun volumeOf(sound: Sound): Float = volumes[sound.id] ?: LayerMemoryStore.DEFAULT_VOLUME

    fun variantOf(sound: Sound): String? =
        if (sound.id in variantIds) variantIds[sound.id] else sound.defaultVariantId

    // ── Layer memory ─────────────────────────────────────────────────────────

    /** Fill in remembered values loaded from disk. Live-mix values from the
     *  service ([applyActiveLayers]) win over the loaded ones. */
    fun restoreMemory(layers: List<PresetLayer>) {
        layers.forEach { layer ->
            if (layer.soundId !in volumes) volumes[layer.soundId] = layer.volume
            if (layer.soundId !in variantIds) variantIds[layer.soundId] = layer.variantId
        }
    }

    /** The memory as it should be saved. Reads snapshot state, so it can be
     *  observed with snapshotFlow. */
    fun memorySnapshot(): List<PresetLayer> {
        val variants = variantIds.toMap()
        return volumes.toMap().map { (id, v) -> PresetLayer(id, variants[id], v) }
    }

    // ── State echoed by the service ──────────────────────────────────────────

    /** Everything the service publishes in its session extras. [activeLayers]
     *  is null when the extras carried no (readable) layer list. */
    fun applySessionState(
        timerEndsAt: Long,
        outputMode: OutputMode,
        muted: Boolean,
        activeLayers: List<PresetLayer>?,
        failedIds: List<String> = emptyList(),
        eqCurves: Map<OutputMode, EqCurve>? = null,
    ) {
        eqCurves?.forEach { (mode, curve) -> if (this.eqCurves[mode] != curve) this.eqCurves[mode] = curve }
        this.timerEndsAt = timerEndsAt
        this.outputMode = outputMode
        this.muted = muted
        if (this.failedIds.toList() != failedIds) {
            this.failedIds.clear()
            this.failedIds.addAll(failedIds)
        }
        if (activeLayers != null) applyActiveLayers(activeLayers)
    }

    // Re-derive activeIds (and the active layers' volume/variant) from the
    // service's own record of the live mix rather than trusting local Compose
    // state to have survived — it doesn't survive an Activity recreate (e.g.
    // rotation), while the mix itself keeps playing in the always-alive
    // PlaybackService. Called on every extras publish (every layer change, and
    // every second while the sleep timer runs), so local optimistic mutation in
    // toggle()/setVolume()/setVariant() below is immediately confirmed rather
    // than fought. Inactive sounds' remembered values are deliberately left
    // alone — clearing them here is what used to reset volumes to 100%.
    fun applyActiveLayers(layers: List<PresetLayer>) {
        activeIds.clear()
        layers.forEach { layer ->
            pendingOn.remove(layer.soundId)
            activeIds.add(layer.soundId)
            volumes[layer.soundId] = layer.volume
            variantIds[layer.soundId] = layer.variantId
        }
    }

    // ── Commands ─────────────────────────────────────────────────────────────

    fun toggle(sound: Sound) {
        val s = session ?: return
        // Reuse the last volume/variant the user set for this sound, defaulting
        // only the first time it's ever activated.
        val volume = volumes.getOrPut(sound.id) { LayerMemoryStore.DEFAULT_VOLUME }
        s.toggleLayer(sound.id, volume, variantOf(sound))
        // activeIds is not mutated here: the session's extras echo
        // (applyActiveLayers, above) is the single writer for on/off state.
        // The command can dispatch onCustomCommand/publishExtras/
        // onExtrasChanged synchronously (same-process session) before this call
        // returns, so a manual toggle here could read already-updated state and
        // flip it right back — exactly the bug this replaces.
    }

    fun setVolume(sound: Sound, volume: Float) {
        volumes[sound.id] = volume
        session?.setVolume(sound.id, volume)
    }

    /** Meter drag/tap. On an inactive card it also switches the sound on at
     *  the dragged volume, so the slider alone is enough to start a sound. */
    fun adjustVolume(sound: Sound, volume: Float) {
        if (sound.id in activeIds || sound.id in pendingOn) {
            setVolume(sound, volume)
        } else {
            volumes[sound.id] = volume
            pendingOn.add(sound.id)
            toggle(sound)
        }
    }

    fun setVariant(sound: Sound, variantId: String?) {
        variantIds[sound.id] = variantId
        session?.setVariant(sound.id, variantId)
    }

    fun setTimer(minutes: Int) {
        session?.setTimer(minutes * 60_000L)
    }

    fun cancelTimer() {
        session?.cancelTimer()
    }

    fun setOutput(mode: OutputMode) {
        outputMode = mode // optimistic; the service echoes it back via extras
        session?.setOutputMode(mode)
    }

    /** Set one band of the selected mode's curve (clamped and snapped to a step). */
    fun setEqBand(band: EqBand, db: Float) = sendEq(eq.with(band, db))

    /** Back to the selected mode's factory curve. */
    fun resetEq() = sendEq(EqCurve.factory(outputMode))

    private fun sendEq(curve: EqCurve) {
        val s = session ?: return
        val mode = outputMode
        if (eqCurves[mode] == curve) return
        eqCurves[mode] = curve // optimistic; the service echoes it back via extras
        s.setEq(mode, curve)
    }

    // Mute: silence the mix (effective volume 0) while every layer keeps running
    // and stays highlighted — a volume mute, not a pause. Stop All: tear the whole
    // mix down to nothing.
    fun toggleMute() {
        val s = session ?: return
        val next = !muted
        muted = next // optimistic; the service echoes it back via extras
        s.setMuted(next)
    }

    fun stopAll() {
        session?.stop()
        muted = false
        activeIds.clear() // volumes/variants stay remembered
        pendingOn.clear()
    }

    fun applyPreset(preset: Preset) {
        session?.applyPreset(preset)
        // Mirror the new mix locally; only playable layers actually sound. The
        // preset's values also become those sounds' remembered values.
        activeIds.clear()
        preset.layers.forEach { layer ->
            if (isPlayable(layer.soundId)) {
                activeIds.add(layer.soundId)
                volumes[layer.soundId] = layer.volume
                variantIds[layer.soundId] = layer.variantId
            }
        }
    }

    fun saveCurrentMix(name: String) {
        val layers = activeIds.map {
            PresetLayer(it, variantId = variantIds[it], volume = volumes[it] ?: 1f)
        }
        if (layers.isEmpty()) return
        val label = name.trim().ifBlank { "Mix ${userPresets.size + 1}" }
        userPresets.add(Preset(name = label, layers = layers))
        persistPresets(userPresets.toList())
    }

    fun deletePreset(preset: Preset) {
        userPresets.remove(preset)
        persistPresets(userPresets.toList())
    }

    /** Persist the new trim, then push it to the live layer (if playing). */
    fun setTrim(id: String, trimDb: Float) {
        SoundLibrary.setTrim(id, trimDb)
        // Full gain = catalogue correction × user trim (see SoundLibrary.byId).
        val gain = SoundLibrary.byId(id)?.gainTrim ?: return
        session?.setTrim(id, gain)
    }

    /** Take a user import out of the mix, the library and the layer memory. */
    fun deleteCustom(sound: CustomSound) {
        if (sound.id in activeIds) toggle(sound.toSound()) // fades it out of the mix
        SoundLibrary.delete(sound.id)
        volumes.remove(sound.id)
        variantIds.remove(sound.id)
    }
}

/** [MixerSession] over a connected [MediaController]: one custom session
 *  command per call (see PlaybackService.MixerCallback for the other end). */
private class MediaControllerSession(private val controller: MediaController) : MixerSession {

    private fun send(action: String, args: Bundle = Bundle.EMPTY) {
        controller.sendCustomCommand(SessionCommand(action, Bundle.EMPTY), args)
    }

    override fun toggleLayer(soundId: String, volume: Float, variantId: String?) =
        send(
            PlaybackService.ACTION_TOGGLE_LAYER,
            Bundle().apply {
                putString(PlaybackService.KEY_SOUND_ID, soundId)
                putFloat(PlaybackService.KEY_VOLUME, volume)
                putString(PlaybackService.KEY_VARIANT_ID, variantId)
            },
        )

    override fun setVolume(soundId: String, volume: Float) =
        send(
            PlaybackService.ACTION_SET_VOLUME,
            Bundle().apply {
                putString(PlaybackService.KEY_SOUND_ID, soundId)
                putFloat(PlaybackService.KEY_VOLUME, volume)
            },
        )

    override fun setVariant(soundId: String, variantId: String?) =
        send(
            PlaybackService.ACTION_SET_VARIANT,
            Bundle().apply {
                putString(PlaybackService.KEY_SOUND_ID, soundId)
                putString(PlaybackService.KEY_VARIANT_ID, variantId)
            },
        )

    override fun setTrim(soundId: String, gain: Float) =
        send(
            PlaybackService.ACTION_SET_TRIM,
            Bundle().apply {
                putString(PlaybackService.KEY_SOUND_ID, soundId)
                putFloat(PlaybackService.KEY_GAIN, gain)
            },
        )

    override fun setTimer(durationMs: Long) =
        send(
            PlaybackService.ACTION_SET_TIMER,
            Bundle().apply { putLong(PlaybackService.KEY_TIMER_MS, durationMs) },
        )

    override fun cancelTimer() = send(PlaybackService.ACTION_CANCEL_TIMER)

    override fun setOutputMode(mode: OutputMode) =
        send(
            PlaybackService.ACTION_SET_OUTPUT_MODE,
            Bundle().apply { putString(PlaybackService.KEY_OUTPUT_MODE, mode.name) },
        )

    override fun setEq(mode: OutputMode, curve: EqCurve) =
        send(
            PlaybackService.ACTION_SET_EQ,
            Bundle().apply {
                putString(PlaybackService.KEY_OUTPUT_MODE, mode.name)
                putFloat(PlaybackService.KEY_EQ_LOW, curve.lowDb)
                putFloat(PlaybackService.KEY_EQ_MID, curve.midDb)
                putFloat(PlaybackService.KEY_EQ_HIGH, curve.highDb)
            },
        )

    override fun setMuted(muted: Boolean) =
        send(
            PlaybackService.ACTION_SET_MUTE,
            Bundle().apply { putBoolean(PlaybackService.KEY_MUTED, muted) },
        )

    override fun applyPreset(preset: Preset) =
        send(
            PlaybackService.ACTION_APPLY_PRESET,
            Bundle().apply {
                putString(PlaybackService.KEY_PRESET_JSON, PresetStore.DriftJson.encodeToString(preset))
            },
        )

    override fun stop() = controller.stop()
}

/** Feed one session-extras bundle from the service into the controller. */
private fun MixerController.applyExtras(extras: Bundle) {
    applySessionState(
        timerEndsAt = extras.getLong(
            PlaybackService.EXTRA_TIMER_ENDS_AT,
            PlaybackService.TIMER_INACTIVE,
        ),
        outputMode = OutputMode.fromName(extras.getString(PlaybackService.EXTRA_OUTPUT_MODE)),
        muted = extras.getBoolean(PlaybackService.EXTRA_MUTED, false),
        activeLayers = extras.getString(PlaybackService.EXTRA_ACTIVE_LAYERS)?.let { json ->
            runCatching {
                PresetStore.DriftJson.decodeFromString<List<PresetLayer>>(json)
            }.getOrNull()
        },
        failedIds = extras.getStringArrayList(PlaybackService.EXTRA_FAILED_LAYERS).orEmpty(),
        eqCurves = extras.getString(PlaybackService.EXTRA_EQ_CURVES)?.let { json ->
            runCatching {
                EqCurve.allFrom(PresetStore.DriftJson.decodeFromString<Map<String, EqCurve>>(json))
            }.getOrNull()
        },
    )
}

/**
 * The screen's [MixerController], connected to [PlaybackService] for as long
 * as the caller stays in the composition. Also loads the saved presets and the
 * layer memory, and keeps the memory saved.
 */
@OptIn(FlowPreview::class) // Flow.debounce, for the layer-memory save
@Composable
fun rememberMixerController(): MixerController {
    val context = LocalContext.current
    val presetStore = remember { PresetStore(context) }
    val layerMemory = remember { LayerMemoryStore(context) }
    val mixer = remember { MixerController(persistPresets = presetStore::save) }

    LaunchedEffect(Unit) { mixer.userPresets.addAll(presetStore.load()) }

    // Load the memory once, then save it whenever it settles (debounced, so a
    // slider drag writes once at the end rather than on every frame).
    LaunchedEffect(Unit) {
        mixer.restoreMemory(layerMemory.load())
        snapshotFlow { mixer.memorySnapshot() }
            .debounce(500)
            .collect { layerMemory.save(it) }
    }

    DisposableEffect(Unit) {
        val token = SessionToken(context, ComponentName(context, PlaybackService::class.java))
        var controller: MediaController? = null
        val future = MediaController.Builder(context, token)
            // The service broadcasts the sleep-timer countdown via session extras.
            .setListener(object : MediaController.Listener {
                override fun onExtrasChanged(controller: MediaController, extras: Bundle) {
                    mixer.applyExtras(extras)
                }
            })
            .buildAsync()
        var listener: Player.Listener? = null
        future.addListener(
            {
                val c =
                    try {
                        future.get()
                    } catch (e: InterruptedException) {
                        Thread.currentThread().interrupt()
                        Log.e("Drift", "MediaController connection interrupted", e)
                        return@addListener
                    } catch (e: java.util.concurrent.ExecutionException) {
                        Log.e("Drift", "MediaController connection failed", e.cause ?: e)
                        return@addListener
                    }
                controller = c
                mixer.session = MediaControllerSession(c)
                mixer.isPlaying = c.isPlaying
                mixer.applyExtras(c.sessionExtras)
                listener = object : Player.Listener {
                    override fun onIsPlayingChanged(playing: Boolean) {
                        mixer.isPlaying = playing
                    }
                }.also(c::addListener)
            },
            MoreExecutors.directExecutor(),
        )
        onDispose {
            listener?.let { controller?.removeListener(it) }
            MediaController.releaseFuture(future)
            mixer.session = null
        }
    }
    return mixer
}
