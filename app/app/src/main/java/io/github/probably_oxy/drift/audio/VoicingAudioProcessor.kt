package io.github.probably_oxy.drift.audio

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import java.nio.ByteBuffer

/**
 * Per-deck PCM processing: a constant gain trim (per-sound loudness alignment,
 * see [io.github.probably_oxy.drift.data.Sound.gainTrim]) plus an optional
 * SPEAKER-mode voicing (bass lift + treble tame).
 *
 * Replaces the previous [android.media.audiofx] BassBoost/Equalizer pair, which
 * attached to the shared audio session and ran on vendor DSP — unreliable on
 * some devices when stacked with a shared session across multiple AudioTracks,
 * causing dropouts and loudness pumping (GitHub issue #9). This runs entirely
 * in-process on the decoded samples, so behaviour is identical on every device.
 *
 * One instance per ExoPlayer (each [CrossfadeLayer] deck), since the shelving
 * filters carry per-channel state (see [Biquad]) that must not be shared
 * between independently-playing tracks.
 */
class VoicingAudioProcessor(gainLinear: Float) : BaseAudioProcessor() {

    /**
     * Pre-limiter gain. Set live by [CrossfadeLayer.setGainTrim] for user imports;
     * takes effect on the next decoded buffer, so it is heard after the AudioTrack
     * buffer drains (up to ~2s — see VoicingRenderersFactory).
     */
    @Volatile
    var gainLinear: Float = gainLinear

    /** Toggled live by [CrossfadeLayer.setEqEnabled] when the output mode changes. */
    @Volatile
    var eqEnabled: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            filtersNeedReset = true
        }

    // Written from the main thread (eqEnabled setter), read/written on the
    // audio thread (queueInput) — a stale read just delays a reset by one
    // buffer (inaudible), but make the write visible promptly regardless.
    @Volatile
    private var filtersNeedReset = true
    private var lowShelf = Biquad.IDENTITY
    private var highShelf = Biquad.IDENTITY
    private var channelCount = 0
    private var lowState: Array<Biquad.State> = emptyArray()
    private var highState: Array<Biquad.State> = emptyArray()

    override fun onConfigure(
        inputAudioFormat: AudioProcessor.AudioFormat,
    ): AudioProcessor.AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT) {
            throw AudioProcessor.UnhandledAudioFormatException(inputAudioFormat)
        }
        channelCount = inputAudioFormat.channelCount
        lowState = Array(channelCount) { Biquad.State() }
        highState = Array(channelCount) { Biquad.State() }
        lowShelf = Biquad.lowShelf(LOW_SHELF_HZ, LOW_SHELF_GAIN_DB, inputAudioFormat.sampleRate)
        highShelf = Biquad.highShelf(HIGH_SHELF_HZ, HIGH_SHELF_GAIN_DB, inputAudioFormat.sampleRate)
        filtersNeedReset = true
        return inputAudioFormat // filtering only — format is unchanged
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val outputBuffer = replaceOutputBuffer(inputBuffer.remaining())
        val eq = eqEnabled
        if (filtersNeedReset) {
            lowState.forEach(Biquad.State::reset)
            highState.forEach(Biquad.State::reset)
            filtersNeedReset = false
        }
        val gain = gainLinear
        var channel = 0
        while (inputBuffer.hasRemaining()) {
            var sample = inputBuffer.short.toFloat() * gain
            if (eq) {
                sample = lowShelf.process(sample, lowState[channel])
                sample = highShelf.process(sample, highState[channel])
            }
            outputBuffer.putShort(SoftLimiter.limit(sample).toInt().toShort())
            channel = (channel + 1) % channelCount
        }
        outputBuffer.flip()
    }

    override fun onFlush() {
        filtersNeedReset = true
    }

    override fun onReset() {
        filtersNeedReset = true
    }

    internal companion object {
        /** SPEAKER voicing, shared with the decode-once mixer's bus EQ. */
        const val LOW_SHELF_HZ = 150f
        const val LOW_SHELF_GAIN_DB = 4f
        const val HIGH_SHELF_HZ = 6000f
        const val HIGH_SHELF_GAIN_DB = -3f
    }
}
