package io.github.probably_oxy.drift.audio

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Bundle
import android.os.CountDownTimer
import android.os.SystemClock
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.core.graphics.createBitmap
import androidx.media3.session.CommandButton
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionError
import androidx.media3.session.SessionResult
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import io.github.probably_oxy.drift.R
import io.github.probably_oxy.drift.data.EqCurve
import io.github.probably_oxy.drift.data.OutputMode
import io.github.probably_oxy.drift.data.SoundLibrary
import io.github.probably_oxy.drift.data.Preset
import io.github.probably_oxy.drift.data.PresetStore
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString

/**
 * The MediaSessionService hosts a [PlaybackEngine] (many layers) fronted by a
 * [MixerPlayer] (one transport for the system). Standard play/pause/stop flow
 * through the MixerPlayer; everything that isn't a standard Player operation —
 * toggling a layer, setting a layer's volume, the sleep timer — goes through
 * custom session commands.
 *
 * The sleep timer lives HERE, in the always-alive service, not in the Activity:
 * it must keep counting with the screen off and the app backgrounded (the whole
 * point of a sleep timer). Its end time is broadcast to the UI once, via the
 * session extras, and the UI counts down by itself; the service only wakes
 * once a minute (for the notification subtitle). At zero the mix fades out
 * gently rather than hard-stopping.
 */
class PlaybackService : MediaSessionService() {

    private var mediaSession: MediaSession? = null
    private lateinit var engine: PlaybackEngine
    private lateinit var player: MixerPlayer
    private var sleepTimer: CountDownTimer? = null

    /** When the sleep timer ends, on the [SystemClock.elapsedRealtime] clock;
     *  [TIMER_INACTIVE] when no timer runs. */
    private var timerEndsAt = TIMER_INACTIVE
    private var outputMode = OutputMode.SPEAKER

    /** Each output mode's tone curve (MIXER_V2_PLAN.md Part B); the selected
     *  mode's is the one playing. Saved with the other global settings. */
    private var eqCurves: Map<OutputMode, EqCurve> = EqCurve.allFrom(null)

    private val prefs by lazy { getSharedPreferences("drift_settings", Context.MODE_PRIVATE) }

    override fun onCreate() {
        super.onCreate()
        // The service can start without the Activity (e.g. resumed from the
        // notification), so it loads the user's imports itself.
        SoundLibrary.init(this)
        engine = PlaybackEngine(this)
        player = MixerPlayer(engine, logoArtwork())
        // MixerPlayer's init wired engine.onStateChanged to invalidate its own
        // state. Chain a re-publish of the session extras so UI-facing state the
        // engine changes on its own (notably the mute flag auto-resetting when the
        // mix empties) reaches the Activity, not just notification/transport state.
        val notifyPlayer = engine.onStateChanged
        engine.onStateChanged = {
            notifyPlayer?.invoke()
            publishExtras()
        }
        mediaSession = MediaSession.Builder(this, player)
            .setCallback(MixerCallback())
            .build()
        // Notification/lock-screen controls: just play/pause (from MixerPlayer)
        // plus this Stop. With no prev/next commands, Stop takes that slot.
        mediaSession?.setCustomLayout(
            listOf(
                CommandButton.Builder(CommandButton.ICON_STOP)
                    .setDisplayName("Stop")
                    .setSessionCommand(SessionCommand(ACTION_STOP_ALL, Bundle.EMPTY))
                    .build(),
            ),
        )

        // Restore the saved output mode and tone curves (global settings, not
        // part of a preset). No curves saved yet (0.6.x) = factory curves,
        // which sound exactly as the old fixed SPEAKER voicing / flat did.
        outputMode = OutputMode.fromName(prefs.getString(PREF_OUTPUT_MODE, null))
        eqCurves = EqCurve.allFrom(
            prefs.getString(PREF_EQ_CURVES, null)?.let { json ->
                runCatching { PresetStore.DriftJson.decodeFromString<Map<String, EqCurve>>(json) }.getOrNull()
            },
        )
        engine.setEq(currentEq())
        publishExtras()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? =
        mediaSession

    override fun onDestroy() {
        sleepTimer?.cancel()
        sleepTimer = null
        mediaSession?.run {
            player.release() // MixerPlayer.handleRelease() releases the engine
            release()
        }
        mediaSession = null
        super.onDestroy()
    }

    // ── Sleep timer ──────────────────────────────────────────────────────────

    private fun startSleepTimer(durationMs: Long) {
        sleepTimer?.cancel()
        timerEndsAt = SystemClock.elapsedRealtime() + durationMs
        // Battery (GitHub #12): one tick a minute, only to refresh the
        // notification subtitle. This used to tick (and re-send every extra to
        // every controller) once a second, all night.
        sleepTimer = object : CountDownTimer(durationMs, 60_000) {
            override fun onTick(msUntilFinished: Long) = publishExtras()
            override fun onFinish() {
                sleepTimer = null
                timerEndsAt = TIMER_INACTIVE
                publishExtras()
                engine.fadeOutAndStop(TIMER_FADE_MS)
            }
        }.start()
    }

    private fun cancelSleepTimer() {
        sleepTimer?.cancel()
        sleepTimer = null
        timerEndsAt = TIMER_INACTIVE
        publishExtras()
    }

    // ── Presets ────────────────────────────────────────────────────────────────

    /** Set the live mix to exactly [preset]'s layers (skipping any without audio). */
    private fun applyPreset(preset: Preset) {
        val wanted = preset.layers.associateBy { it.soundId }
        engine.activeLayerIds()
            .filter { it !in wanted }
            .forEach { engine.removeLayer(it) }
        preset.layers.forEach { layer ->
            val sound = SoundLibrary.byId(layer.soundId) ?: return@forEach
            val source = AudioFiles.sourceFor(sound) ?: return@forEach // SYN: no audio yet
            source.volume = layer.volume
            // A saved preset may predate a variant being renamed/removed; fall
            // back to the sound's default rather than throwing.
            if (layer.variantId == null || sound.variants.any { it.id == layer.variantId }) {
                source.variantId = layer.variantId
            }
            if (engine.isLayerActive(layer.soundId)) {
                engine.setVolume(layer.soundId, layer.volume)
                if (layer.variantId == null || sound.variants.any { it.id == layer.variantId }) {
                    engine.setVariant(layer.soundId, layer.variantId)
                }
            } else {
                engine.addLayer(source)
            }
        }
    }

    /** Broadcast current UI-facing state (timer + output mode + mute + active
     *  layers) to all controllers. */
    private fun publishExtras() {
        mediaSession?.sessionExtras = Bundle().apply {
            putLong(EXTRA_TIMER_ENDS_AT, timerEndsAt)
            putString(EXTRA_OUTPUT_MODE, outputMode.name)
            putString(EXTRA_EQ_CURVES, PresetStore.DriftJson.encodeToString(EqCurve.toStored(eqCurves)))
            putBoolean(EXTRA_MUTED, engine.isMuted)
            putString(EXTRA_ACTIVE_LAYERS, PresetStore.DriftJson.encodeToString(engine.activeLayersSnapshot()))
            putStringArrayList(EXTRA_FAILED_LAYERS, ArrayList(engine.failedLayerIds()))
        }
        player.subtitle = notificationSubtitle()
    }

    /** "3 sounds · muted · timer 42m". Whole minutes, rounded up but ignoring
     *  up to 1s over (a minute tick can land a few ms early or late). */
    private fun notificationSubtitle(): String {
        val n = engine.activeLayerIds().size
        return buildList {
            add(if (n == 1) "1 sound" else "$n sounds")
            if (engine.isMuted) add("muted")
            if (timerEndsAt != TIMER_INACTIVE) {
                val remainingMs = (timerEndsAt - SystemClock.elapsedRealtime()).coerceAtLeast(0)
                add("timer ${(remainingMs + 59_000) / 60_000}m")
            }
        }.joinToString(" · ")
    }

    private fun setOutputMode(mode: OutputMode) {
        outputMode = mode
        prefs.edit { putString(PREF_OUTPUT_MODE, mode.name) }
        engine.setEq(currentEq())
        publishExtras()
    }

    private fun currentEq(): EqCurve = eqCurves[outputMode] ?: EqCurve.factory(outputMode)

    /** Edit [mode]'s curve (RESET = its factory curve); heard at once if it's the selected mode. */
    private fun setEq(mode: OutputMode, curve: EqCurve) {
        eqCurves = eqCurves + (mode to curve.sanitized())
        prefs.edit {
            putString(PREF_EQ_CURVES, PresetStore.DriftJson.encodeToString(EqCurve.toStored(eqCurves)))
        }
        if (mode == outputMode) engine.setEq(currentEq())
        publishExtras()
    }

    /** Grants and handles Drift's custom session commands. */
    private inner class MixerCallback : MediaSession.Callback {

        override fun onConnect(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
        ): MediaSession.ConnectionResult {
            val sessionCommands =
                MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS.buildUpon()
                    .add(SessionCommand(ACTION_TOGGLE_LAYER, Bundle.EMPTY))
                    .add(SessionCommand(ACTION_SET_VOLUME, Bundle.EMPTY))
                    .add(SessionCommand(ACTION_SET_TIMER, Bundle.EMPTY))
                    .add(SessionCommand(ACTION_CANCEL_TIMER, Bundle.EMPTY))
                    .add(SessionCommand(ACTION_APPLY_PRESET, Bundle.EMPTY))
                    .add(SessionCommand(ACTION_SET_OUTPUT_MODE, Bundle.EMPTY))
                    .add(SessionCommand(ACTION_SET_EQ, Bundle.EMPTY))
                    .add(SessionCommand(ACTION_SET_MUTE, Bundle.EMPTY))
                    .add(SessionCommand(ACTION_SET_VARIANT, Bundle.EMPTY))
                    .add(SessionCommand(ACTION_SET_TRIM, Bundle.EMPTY))
                    .add(SessionCommand(ACTION_STOP_ALL, Bundle.EMPTY))
                    .build()
            return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                .setAvailableSessionCommands(sessionCommands)
                .build()
        }

        override fun onCustomCommand(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
            customCommand: SessionCommand,
            args: Bundle,
        ): ListenableFuture<SessionResult> {
            when (customCommand.customAction) {
                ACTION_TOGGLE_LAYER -> {
                    val id = args.getString(KEY_SOUND_ID)
                    val source = id?.let { SoundLibrary.byId(it) }?.let { AudioFiles.sourceFor(it) }
                    if (source != null) {
                        if (args.containsKey(KEY_VOLUME)) {
                            source.volume = args.getFloat(KEY_VOLUME)
                        }
                        val variantId = args.getString(KEY_VARIANT_ID)
                        if (variantId == null || source.variants.any { it.id == variantId }) {
                            source.variantId = variantId
                        }
                        engine.toggleLayer(source)
                        return success()
                    }
                }
                ACTION_SET_VOLUME -> {
                    val id = args.getString(KEY_SOUND_ID)
                    if (id != null && args.containsKey(KEY_VOLUME)) {
                        engine.setVolume(id, args.getFloat(KEY_VOLUME))
                        return success()
                    }
                }
                ACTION_SET_VARIANT -> {
                    val id = args.getString(KEY_SOUND_ID)
                    val variantId = args.getString(KEY_VARIANT_ID)
                    val sound = id?.let(SoundLibrary::byId)
                    if (sound != null &&
                        (variantId == null || sound.variants.any { it.id == variantId })
                    ) {
                        engine.setVariant(id, args.getString(KEY_VARIANT_ID))
                        return success()
                    }
                }
                ACTION_SET_TRIM -> {
                    val id = args.getString(KEY_SOUND_ID)
                    if (id != null && args.containsKey(KEY_GAIN)) {
                        engine.setGainTrim(id, args.getFloat(KEY_GAIN))
                        return success()
                    }
                }
                ACTION_SET_TIMER -> {
                    val ms = args.getLong(KEY_TIMER_MS, 0L)
                    if (ms > 0L) {
                        startSleepTimer(ms)
                        return success()
                    }
                }
                ACTION_CANCEL_TIMER -> {
                    cancelSleepTimer()
                    return success()
                }
                ACTION_APPLY_PRESET -> {
                    val json = args.getString(KEY_PRESET_JSON)
                    val preset = json?.let {
                        runCatching { PresetStore.DriftJson.decodeFromString<Preset>(it) }.getOrNull()
                    }
                    if (preset != null) {
                        applyPreset(preset)
                        return success()
                    }
                }
                ACTION_SET_OUTPUT_MODE -> {
                    setOutputMode(OutputMode.fromName(args.getString(KEY_OUTPUT_MODE)))
                    return success()
                }
                ACTION_SET_EQ -> {
                    val mode = OutputMode.fromName(args.getString(KEY_OUTPUT_MODE))
                    setEq(
                        mode,
                        EqCurve(
                            lowDb = args.getFloat(KEY_EQ_LOW),
                            midDb = args.getFloat(KEY_EQ_MID),
                            highDb = args.getFloat(KEY_EQ_HIGH),
                        ),
                    )
                    return success()
                }
                ACTION_STOP_ALL -> {
                    // Same path as the in-app STOP (MixerPlayer.handleStop).
                    player.stop()
                    return success()
                }
                ACTION_SET_MUTE -> {
                    // engine.setMuted fires onStateChanged → publishExtras, so the
                    // new mute flag reaches the UI without an explicit publish here.
                    engine.setMuted(args.getBoolean(KEY_MUTED))
                    return success()
                }
            }
            return Futures.immediateFuture(SessionResult(SessionError.ERROR_NOT_SUPPORTED))
        }

        private fun success() =
            Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
    }

    /** The launcher icon (logo on its dark background) as PNG bytes, for the
     *  notification artwork. Null if the drawable can't be loaded. */
    private fun logoArtwork(): ByteArray? {
        val logo = ContextCompat.getDrawable(this, R.drawable.ic_launcher_foreground) ?: return null
        val size = ARTWORK_SIZE_PX
        val bitmap = createBitmap(size, size)
        Canvas(bitmap).apply {
            drawColor(Color.rgb(0x07, 0x0C, 0x07)) // ic_launcher_background
            logo.setBounds(0, 0, size, size)
            logo.draw(this)
        }
        return java.io.ByteArrayOutputStream().use {
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
            it.toByteArray()
        }
    }

    companion object {
        private const val ARTWORK_SIZE_PX = 432 // the logo PNG's native size
        const val ACTION_TOGGLE_LAYER = "io.github.probably_oxy.drift.TOGGLE_LAYER"
        const val ACTION_SET_VOLUME = "io.github.probably_oxy.drift.SET_VOLUME"
        const val ACTION_SET_TIMER = "io.github.probably_oxy.drift.SET_TIMER"
        const val ACTION_CANCEL_TIMER = "io.github.probably_oxy.drift.CANCEL_TIMER"
        const val ACTION_APPLY_PRESET = "io.github.probably_oxy.drift.APPLY_PRESET"
        const val ACTION_SET_OUTPUT_MODE = "io.github.probably_oxy.drift.SET_OUTPUT_MODE"
        const val ACTION_SET_MUTE = "io.github.probably_oxy.drift.SET_MUTE"
        const val ACTION_SET_VARIANT = "io.github.probably_oxy.drift.SET_VARIANT"
        const val ACTION_SET_TRIM = "io.github.probably_oxy.drift.SET_TRIM"
        const val ACTION_STOP_ALL = "io.github.probably_oxy.drift.STOP_ALL"
        const val ACTION_SET_EQ = "io.github.probably_oxy.drift.SET_EQ"
        const val KEY_EQ_LOW = "eqLow"
        const val KEY_EQ_MID = "eqMid"
        const val KEY_EQ_HIGH = "eqHigh"
        const val KEY_SOUND_ID = "soundId"
        const val KEY_GAIN = "gain"
        const val KEY_VOLUME = "volume"
        const val KEY_VARIANT_ID = "variantId"
        const val KEY_TIMER_MS = "timerMs"
        const val KEY_PRESET_JSON = "presetJson"
        const val KEY_OUTPUT_MODE = "outputMode"
        const val KEY_MUTED = "muted"

        /** Session-extras keys the UI reads. The timer's end is an
         *  [SystemClock.elapsedRealtime] time; [TIMER_INACTIVE] = timer off. */
        const val EXTRA_TIMER_ENDS_AT = "timerEndsAt"
        const val EXTRA_OUTPUT_MODE = "outputMode"

        /** Every output mode's tone curve, as JSON (mode name → [EqCurve]). */
        const val EXTRA_EQ_CURVES = "eqCurves"
        const val EXTRA_MUTED = "muted"
        const val EXTRA_ACTIVE_LAYERS = "activeLayers"

        /** Active sounds whose audio couldn't be decoded (silent; card shows an error). */
        const val EXTRA_FAILED_LAYERS = "failedLayers"
        const val TIMER_INACTIVE = -1L

        private const val TIMER_FADE_MS = 4000L
        private const val PREF_OUTPUT_MODE = "outputMode"
        private const val PREF_EQ_CURVES = "eqCurves"
    }
}
