package io.github.probably_oxy.drift.audio

/**
 * One active sound as [PlaybackEngine] drives it. Two implementations:
 * [CrossfadeLayer] (a pair of ExoPlayers — user imports, and everything when
 * the decode-once engine is off) and [io.github.probably_oxy.drift.audio.mix.PcmLayer]
 * (a layer inside the shared decode-once mixer).
 *
 * [master] is the mix-wide factor: 0 while muted, the duck level while ducked,
 * else 1.
 */
interface LayerPlayback {
    val source: FileSoundSource

    fun start(play: Boolean, volume: Float, master: Float)
    fun setPlaying(play: Boolean)
    fun setVolume(volume: Float, master: Float)
    fun setEqEnabled(enabled: Boolean)

    /** [FileSoundSource.gainTrim] changed (user imports' live trim). */
    fun setGainTrim(gainLinear: Float)

    /** [FileSoundSource.variantId] changed; heard from the next segment end. */
    fun onVariantChanged()

    /** Fade out over [durationMs], then release. */
    fun releaseWithFadeOut(durationMs: Long = REMOVE_FADE_MS)
    fun release()

    companion object {
        const val REMOVE_FADE_MS = 800L
    }
}
