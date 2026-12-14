package io.github.probably_oxy.drift.ui.mixer

import io.github.probably_oxy.drift.data.License
import io.github.probably_oxy.drift.data.LicenseInfo
import io.github.probably_oxy.drift.data.LayerMemoryStore
import io.github.probably_oxy.drift.data.EqBand
import io.github.probably_oxy.drift.data.EqCurve
import io.github.probably_oxy.drift.data.OutputMode
import io.github.probably_oxy.drift.data.Preset
import io.github.probably_oxy.drift.data.PresetLayer
import io.github.probably_oxy.drift.data.Sound
import io.github.probably_oxy.drift.data.SoundType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The optimistic-state / service-echo rules of [MixerController], against a
 * fake service that behaves like PlaybackService: it owns the live mix and
 * echoes it back after every change — synchronously, as the real same-process
 * session can.
 */
class MixerControllerTest {

    private val rain = sound("rain")
    private val wind = sound("wind", defaultVariantId = "often")

    /** Stand-in for the service + engine. [echo] off = the echo is still in flight. */
    private class FakeService(var echo: Boolean = true) : MixerSession {
        lateinit var mixer: MixerController
        val layers = LinkedHashMap<String, PresetLayer>()
        val calls = mutableListOf<String>()
        var mutedNow = false
        var output = OutputMode.SPEAKER
        val curves = EqCurve.allFrom(null).toMutableMap()

        fun publish() {
            mixer.applySessionState(-1L, output, mutedNow, layers.values.toList(), eqCurves = curves.toMap())
        }

        private fun changed(call: String) {
            calls += call
            if (echo) publish()
        }

        override fun toggleLayer(soundId: String, volume: Float, variantId: String?) {
            if (layers.remove(soundId) == null) layers[soundId] = PresetLayer(soundId, variantId, volume)
            changed("toggle $soundId")
        }

        override fun setVolume(soundId: String, volume: Float) {
            layers[soundId]?.let { layers[soundId] = it.copy(volume = volume) }
            changed("volume $soundId")
        }

        override fun setVariant(soundId: String, variantId: String?) {
            layers[soundId]?.let { layers[soundId] = it.copy(variantId = variantId) }
            changed("variant $soundId")
        }

        override fun setTrim(soundId: String, gain: Float) = changed("trim $soundId")
        override fun setTimer(durationMs: Long) = changed("timer $durationMs")
        override fun cancelTimer() = changed("cancelTimer")

        override fun setOutputMode(mode: OutputMode) {
            output = mode
            changed("output $mode")
        }

        override fun setEq(mode: OutputMode, curve: EqCurve) {
            curves[mode] = curve
            changed("eq $mode")
        }

        override fun setMuted(muted: Boolean) {
            mutedNow = muted
            changed("mute $muted")
        }

        override fun applyPreset(preset: Preset) {
            layers.clear()
            preset.layers.forEach { layers[it.soundId] = it }
            changed("preset ${preset.name}")
        }

        override fun stop() {
            layers.clear()
            mutedNow = false
            changed("stop")
        }
    }

    private val saved = mutableListOf<List<Preset>>()

    private fun connected(echo: Boolean = true): Pair<MixerController, FakeService> {
        val service = FakeService(echo)
        val mixer = MixerController(persistPresets = { saved += it }, isPlayable = { it != "synth" })
        service.mixer = mixer
        mixer.session = service
        return mixer to service
    }

    // ── toggle ─────────────────────────────────────────────────────────────

    @Test
    fun toggle_withSynchronousEcho_turnsOnThenOff() {
        val (mixer, service) = connected()
        mixer.toggle(rain)
        assertEquals(listOf("rain"), mixer.activeIds.toList())
        mixer.toggle(rain)
        assertTrue(mixer.activeIds.isEmpty())
        assertEquals(listOf("toggle rain", "toggle rain"), service.calls)
    }

    @Test
    fun toggle_doesNotMarkActiveUntilTheServiceEchoes() {
        val (mixer, service) = connected(echo = false)
        mixer.toggle(rain)
        assertTrue(mixer.activeIds.isEmpty())
        service.publish()
        assertEquals(listOf("rain"), mixer.activeIds.toList())
    }

    @Test
    fun toggle_firstTimeUsesDefaultVolumeAndDefaultVariant() {
        val (mixer, service) = connected()
        mixer.toggle(wind)
        assertEquals(PresetLayer("wind", "often", LayerMemoryStore.DEFAULT_VOLUME), service.layers["wind"])
    }

    @Test
    fun toggle_reusesRememberedVolumeAndVariant_evenAnExplicitNullVariant() {
        val (mixer, service) = connected()
        mixer.restoreMemory(listOf(PresetLayer("wind", null, 0.3f)))
        mixer.toggle(wind)
        assertEquals(PresetLayer("wind", null, 0.3f), service.layers["wind"])
    }

    @Test
    fun toggle_withoutAConnection_doesNothing() {
        val mixer = MixerController(persistPresets = {})
        mixer.toggle(rain)
        assertTrue(mixer.activeIds.isEmpty())
        assertTrue(mixer.volumes.isEmpty())
    }

    // ── meter drag ─────────────────────────────────────────────────────────

    @Test
    fun drag_onInactiveSound_togglesOnce_thenOnlyAdjustsVolume() {
        // Echo in flight: every drag event after the first must be a volume
        // change, never a second toggle (which would switch it back off).
        val (mixer, service) = connected(echo = false)
        mixer.adjustVolume(rain, 0.2f)
        mixer.adjustVolume(rain, 0.4f)
        mixer.adjustVolume(rain, 0.6f)
        assertEquals(listOf("toggle rain", "volume rain", "volume rain"), service.calls)
        assertEquals(0.6f, mixer.volumes["rain"])
        service.publish()
        assertEquals(listOf("rain"), mixer.activeIds.toList())
    }

    @Test
    fun drag_startsTheSoundAtTheDraggedVolume() {
        val (mixer, service) = connected()
        mixer.adjustVolume(rain, 0.2f)
        assertEquals(0.2f, service.layers["rain"]?.volume)
    }

    @Test
    fun drag_afterEchoAndSwitchOff_canSwitchTheSoundOnAgain() {
        val (mixer, service) = connected()
        mixer.adjustVolume(rain, 0.2f) // on (echoed, pending cleared)
        mixer.toggle(rain) // off
        mixer.adjustVolume(rain, 0.5f) // must toggle on again, not just set volume
        assertEquals(listOf("rain"), mixer.activeIds.toList())
        assertEquals(0.5f, service.layers["rain"]?.volume)
    }

    // ── service echo ───────────────────────────────────────────────────────

    @Test
    fun echo_replacesActiveSet_andKeepsInactiveSoundsMemory() {
        val (mixer, _) = connected()
        mixer.restoreMemory(listOf(PresetLayer("rain", null, 0.4f)))
        mixer.applyActiveLayers(listOf(PresetLayer("wind", "rare", 0.9f)))
        assertEquals(listOf("wind"), mixer.activeIds.toList())
        assertEquals(0.9f, mixer.volumes["wind"])
        assertEquals("rare", mixer.variantIds["wind"])
        assertEquals(0.4f, mixer.volumes["rain"]) // not reset
    }

    @Test
    fun echo_withoutLayerList_updatesTheRestAndLeavesTheMixAlone() {
        val (mixer, _) = connected()
        mixer.toggle(rain)
        mixer.applySessionState(60_000L, OutputMode.PHONES, true, activeLayers = null)
        assertEquals(listOf("rain"), mixer.activeIds.toList())
        assertEquals(60_000L, mixer.timerEndsAt)
        assertEquals(OutputMode.PHONES, mixer.outputMode)
        assertTrue(mixer.muted)
    }

    @Test
    fun restoreMemory_doesNotOverrideLiveValues() {
        val (mixer, _) = connected()
        mixer.applyActiveLayers(listOf(PresetLayer("rain", "a", 0.9f)))
        mixer.restoreMemory(listOf(PresetLayer("rain", "b", 0.1f), PresetLayer("wind", null, 0.5f)))
        assertEquals(0.9f, mixer.volumes["rain"])
        assertEquals("a", mixer.variantIds["rain"])
        assertEquals(0.5f, mixer.volumes["wind"])
    }

    // ── EQ ─────────────────────────────────────────────────────────────────

    @Test
    fun eq_eachOutputModeKeepsItsOwnCurve() {
        val (mixer, service) = connected()
        assertEquals(EqCurve.factory(OutputMode.SPEAKER), mixer.eq)
        assertFalse(mixer.eqEdited)
        mixer.setEqBand(EqBand.LOW, 6f)
        assertEquals(6f, mixer.eq.lowDb)
        assertTrue(mixer.eqEdited)
        mixer.setOutput(OutputMode.PHONES)
        assertEquals(EqCurve.FLAT, mixer.eq)
        mixer.setEqBand(EqBand.HIGH, -20f) // clamped
        assertEquals(EqCurve.MIN_DB, mixer.eq.highDb)
        mixer.setOutput(OutputMode.SPEAKER)
        assertEquals(6f, mixer.eq.lowDb)
        assertEquals(6f, service.curves[OutputMode.SPEAKER]!!.lowDb)
    }

    @Test
    fun eq_resetRestoresTheModesFactoryCurve_andSkipsNoOps() {
        val (mixer, service) = connected()
        mixer.setEqBand(EqBand.MID, -4f)
        mixer.resetEq()
        assertEquals(EqCurve.factory(OutputMode.SPEAKER), mixer.eq)
        val n = service.calls.size
        mixer.resetEq() // already factory: nothing sent
        mixer.setEqBand(EqBand.MID, 0.2f) // snaps to 0 = unchanged
        assertEquals(n, service.calls.size)
    }

    @Test
    fun echo_carriesTheFailedLayers() {
        val (mixer, _) = connected()
        mixer.applySessionState(-1L, OutputMode.SPEAKER, false, emptyList(), failedIds = listOf("user:x"))
        assertEquals(listOf("user:x"), mixer.failedIds.toList())
        mixer.applySessionState(-1L, OutputMode.SPEAKER, false, emptyList())
        assertTrue(mixer.failedIds.isEmpty())
    }

    // ── mute / stop / presets ──────────────────────────────────────────────

    @Test
    fun mute_isOptimistic_andStopClearsIt() {
        val (mixer, service) = connected(echo = false)
        mixer.applyActiveLayers(listOf(PresetLayer("rain", null, 0.4f)))
        mixer.toggleMute()
        assertTrue(mixer.muted)
        assertEquals("mute true", service.calls.last())
        mixer.stopAll()
        assertFalse(mixer.muted)
        assertTrue(mixer.activeIds.isEmpty())
        assertEquals(0.4f, mixer.volumes["rain"]) // remembered
    }

    @Test
    fun stop_clearsAPendingDrag() {
        val (mixer, service) = connected(echo = false)
        mixer.adjustVolume(rain, 0.2f)
        mixer.stopAll()
        mixer.adjustVolume(rain, 0.3f)
        assertEquals(listOf("toggle rain", "stop", "toggle rain"), service.calls)
    }

    @Test
    fun applyPreset_mirrorsOnlyPlayableLayers() {
        val (mixer, _) = connected(echo = false)
        mixer.applyActiveLayers(listOf(PresetLayer("wind", null, 1f)))
        mixer.applyPreset(
            Preset("p", layers = listOf(PresetLayer("rain", "x", 0.5f), PresetLayer("synth", null, 0.5f))),
        )
        assertEquals(listOf("rain"), mixer.activeIds.toList())
        assertEquals(0.5f, mixer.volumes["rain"])
        assertEquals("x", mixer.variantIds["rain"])
        assertFalse("synth" in mixer.volumes)
    }

    @Test
    fun saveCurrentMix_savesActiveLayers_andNamesBlankOnes() {
        val (mixer, _) = connected()
        mixer.saveCurrentMix("nothing playing")
        assertTrue(saved.isEmpty())
        mixer.adjustVolume(rain, 0.2f)
        mixer.saveCurrentMix("  ")
        val expected = Preset("Mix 1", layers = listOf(PresetLayer("rain", null, 0.2f)))
        assertEquals(listOf(listOf(expected)), saved)
        mixer.deletePreset(expected)
        assertEquals(emptyList<Preset>(), saved.last())
    }

    @Test
    fun memorySnapshot_coversEverySoundTouched() {
        val (mixer, _) = connected()
        mixer.toggle(wind)
        mixer.toggle(wind)
        mixer.setVariant(rain, "x")
        mixer.setVolume(rain, 0.1f)
        assertEquals(
            setOf(PresetLayer("wind", "often", LayerMemoryStore.DEFAULT_VOLUME), PresetLayer("rain", "x", 0.1f)),
            mixer.memorySnapshot().toSet(),
        )
    }

    private fun sound(id: String, defaultVariantId: String? = null) = Sound(
        id = id,
        name = id,
        description = "",
        type = SoundType.REC,
        license = LicenseInfo(License.CC0),
        segmentCount = 1,
        defaultVariantId = defaultVariantId,
    )
}
