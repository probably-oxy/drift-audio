package io.github.probably_oxy.drift.audio.mix

import io.github.probably_oxy.drift.audio.FileSoundSource
import io.github.probably_oxy.drift.audio.LayerPlayback

/** A sound playing inside the shared decode-once [MixEngine]. */
class PcmLayer(
    private val engine: MixEngine,
    override val source: FileSoundSource,
) : LayerPlayback {

    override fun start(play: Boolean, volume: Float, master: Float) {
        engine.setMasterGain(master)
        engine.addLayer(source, volume)
        engine.setPlaying(play)
    }

    /** Transport is mix-wide; every layer passes the same value. */
    override fun setPlaying(play: Boolean) = engine.setPlaying(play)

    override fun setVolume(volume: Float, master: Float) {
        engine.setMasterGain(master)
        engine.setGain(source.id, volume, source.gainTrim)
    }

    /** EQ sits on the mix bus; every layer passes the same value. */
    override fun setEqEnabled(enabled: Boolean) = engine.setEqEnabled(enabled)

    override fun setGainTrim(gainLinear: Float) = engine.setGain(source.id, source.volume, gainLinear)

    override fun onVariantChanged() = engine.setGap(source)

    override fun releaseWithFadeOut(durationMs: Long) = engine.removeLayer(source.id, durationMs)

    override fun release() = engine.removeLayer(source.id, 0L)
}
