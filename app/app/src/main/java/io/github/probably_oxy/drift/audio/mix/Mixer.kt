package io.github.probably_oxy.drift.audio.mix

import io.github.probably_oxy.drift.audio.Biquad
import io.github.probably_oxy.drift.audio.SoftLimiter
import io.github.probably_oxy.drift.data.EqCurve
import io.github.probably_oxy.drift.audio.pcm.PcmClip
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.random.Random

/**
 * A sound's segments as the mixer sees them: [clip] is null until that
 * segment has been decoded (see [io.github.probably_oxy.drift.audio.pcm.PcmCache]),
 * so a layer can start as soon as ANY of its segments is ready. Read from the
 * mixer thread; must be safe to call while another thread fills it in.
 */
interface SegmentSet {
    val count: Int
    fun clip(index: Int): PcmClip?

    /**
     * Non-null when segment [index] is too long to hold whole (an unsplit long
     * user import): it then plays from this stream, chunk after chunk, and
     * [clip] is ignored for it. Only for single-segment sounds — one cursor.
     */
    fun stream(index: Int): PcmStream? = null

    /** The mixer just started segment [index]. Mixer thread: must not block. */
    fun onPlay(index: Int) {}
}

/**
 * A long segment decoded ahead in chunks (MIXER_V2_PLAN.md, A2) and read
 * front to back by the mixer thread. Chunks join back to back without a
 * fade; the last chunk of each pass through the file has [StreamChunk.lapEnd],
 * and the chunk after it starts the next pass (the loop). Must be safe to call
 * while another thread decodes.
 */
interface PcmStream {
    /** The next chunk without taking it; null if it isn't decoded yet. */
    fun peek(): StreamChunk?

    /** Take the next chunk; null if it isn't decoded yet (the mixer plays silence). */
    fun poll(): StreamChunk?
}

class StreamChunk(val clip: PcmClip, val lapEnd: Boolean)

/**
 * The decode-once mixer core (DECODE_ONCE_PLAN.md, P2): every active sound,
 * summed into one interleaved 16-bit stereo stream. Pure Kotlin, no Android
 * types and no threads — [MixEngine] owns the audio thread and calls every
 * method here from it, so nothing in this class is synchronised.
 *
 * Same behaviour (and constants) as the per-sound ExoPlayer path it replaced
 * (CrossfadeLayer, removed in 0.7): each layer plays one segment, and [CROSSFADE_MS] before its
 * end (never earlier than halfway) either equal-power crossfades into the next
 * random, non-repeating segment, or — for a FREQUENCY variant with a gap —
 * fades out, stays silent for a random gap, then fades the next segment in.
 * A single-segment sound simply loops, and re-checks its gap on every lap.
 *
 * All timing is counted in rendered frames, so gaps and fades pause with
 * playback and can't drift from the audio.
 *
 * Per layer: segment × fade envelope × volume × gain trim. On the sum: the
 * master EQ ([setEq], MIXER_V2_PLAN.md Part B) and one soft limiter.
 * Mute and duck are not here — [MixEngine] applies them as the output's track
 * volume, which takes effect at once instead of after the buffer drains.
 */
class Mixer(
    val sampleRate: Int = 48_000,
    private val random: Random = Random.Default,
) {
    private val layers = LinkedHashMap<String, Layer>()

    /** Removed layers still fading out. Kept apart so a re-added id is a new layer. */
    private val leaving = ArrayList<Layer>()

    /** The master EQ as it sounds now. */
    private var eq = EqChain(EqCurve.FLAT, sampleRate)

    /** The previous EQ, still crossfading out for one block after a change. */
    private var eqFrom: EqChain? = null
    private var eqPending: EqCurve? = null
    private val eqState = Array(2) { Array(3) { Biquad.State() } }
    private val eqFromState = Array(2) { Array(3) { Biquad.State() } }

    private var mixL = FloatArray(0)
    private var mixR = FloatArray(0)

    /** True while anything is (or will soon be) audible — the engine keeps rendering. */
    val hasLayers: Boolean get() = layers.isNotEmpty() || leaving.isNotEmpty()

    fun isActive(id: String): Boolean = layers.containsKey(id)

    // ── Commands ─────────────────────────────────────────────────────────────

    /**
     * Start a layer: it fades in over [FADE_IN_MS] from the first frame one of
     * its segments is ready (silent until then). A no-op if [id] is active.
     */
    fun addLayer(id: String, segments: SegmentSet, volume: Float, gainTrim: Float, gap: GapMs?) {
        if (layers.containsKey(id)) return
        layers[id] = Layer(segments, volume * gainTrim, gap)
    }

    /** Fade the layer out over [fadeMs], then drop it. */
    fun removeLayer(id: String, fadeMs: Long = REMOVE_FADE_MS) {
        val layer = layers.remove(id) ?: return
        layer.beginLeave(msToFrames(fadeMs))
        if (!layer.done) leaving += layer
    }

    /** Fade every layer out over [fadeMs] (sleep timer), then empty. */
    fun removeAll(fadeMs: Long) {
        layers.keys.toList().forEach { removeLayer(it, fadeMs) }
    }

    /** Drop everything at once (hard stop). */
    fun clear() {
        layers.clear()
        leaving.clear()
    }

    /** Volume × gain trim; ramped over the next rendered block, so no zipper or click. */
    fun setGain(id: String, volume: Float, gainTrim: Float) {
        layers[id]?.targetGain = volume * gainTrim
    }

    /** The layer's FREQUENCY gap; null or 0..0 = continuous. Used at the next segment end. */
    fun setGap(id: String, gap: GapMs?) {
        layers[id]?.gap = gap
    }

    /** The master tone curve; heard from the next block, crossfaded over it (no click). */
    fun setEq(curve: EqCurve) {
        eqPending = curve
    }

    // ── Rendering ────────────────────────────────────────────────────────────

    /** Mix the next [frames] frames into [out] as interleaved stereo 16-bit. */
    fun render(out: ShortArray, frames: Int) {
        require(out.size >= frames * 2) { "out too small" }
        if (mixL.size < frames) {
            mixL = FloatArray(frames)
            mixR = FloatArray(frames)
        } else {
            mixL.fill(0f, 0, frames)
            mixR.fill(0f, 0, frames)
        }
        for (layer in layers.values) layer.render(mixL, mixR, frames)
        val it = leaving.iterator()
        while (it.hasNext()) {
            val layer = it.next()
            layer.render(mixL, mixR, frames)
            if (layer.done) it.remove()
        }

        eqPending?.let { curve ->
            eqPending = null
            if (curve != eq.curve) {
                // Run the old and new filters side by side for this block, both
                // from the same history, and crossfade from one to the other.
                eqFrom = eq
                for (ch in 0..1) for (b in 0..2) eqFromState[ch][b].copyFrom(eqState[ch][b])
                eq = EqChain(curve, sampleRate)
            }
        }
        val from = eqFrom
        eqFrom = null
        val to = eq
        for (i in 0 until frames) {
            var l = to.process(mixL[i], eqState[0])
            var r = to.process(mixR[i], eqState[1])
            if (from != null) {
                val t = (i + 1).toFloat() / frames
                val fl = from.process(mixL[i], eqFromState[0])
                val fr = from.process(mixR[i], eqFromState[1])
                l = fl + (l - fl) * t
                r = fr + (r - fr) * t
            }
            out[2 * i] = SoftLimiter.limit(l).toInt().toShort()
            out[2 * i + 1] = SoftLimiter.limit(r).toInt().toShort()
        }
    }

    /** One EQ setting: pre-gain, then low shelf → peak → high shelf (see [EqCurve]). */
    private class EqChain(val curve: EqCurve, rate: Int) {
        private val flat = curve.isFlat
        private val pre = 10f.pow(curve.preGainDb / 20f)

        // A band at or above Nyquist (only in tests at low rates) is left out.
        private val stages: List<Biquad?> = listOf(
            Biquad.lowShelf(EqCurve.LOW_HZ, curve.lowDb, rate),
            Biquad.peaking(EqCurve.MID_HZ, curve.midDb, EqCurve.MID_Q, rate),
            Biquad.highShelf(EqCurve.HIGH_HZ, curve.highDb, rate),
        ).zip(listOf(EqCurve.LOW_HZ, EqCurve.MID_HZ, EqCurve.HIGH_HZ)) { f, hz -> f.takeIf { hz < rate / 2f } }
        private val low = stages[0]
        private val mid = stages[1]
        private val high = stages[2]

        fun process(x: Float, s: Array<Biquad.State>): Float {
            if (flat) {
                // Exactly the input (a 0 dB biquad isn't, quite, in floats), with
                // the history a 0 dB filter would have, so the next change starts clean.
                for (st in s) {
                    st.x2 = st.x1; st.x1 = x
                    st.y2 = st.y1; st.y1 = x
                }
                return x
            }
            var y = x * pre
            if (low != null) y = low.process(y, s[0])
            if (mid != null) y = mid.process(y, s[1])
            if (high != null) y = high.process(y, s[2])
            return y
        }
    }

    private fun msToFrames(ms: Long): Long = ms * sampleRate / 1000

    // ── One sound ────────────────────────────────────────────────────────────

    /**
     * One playing segment with its own fade envelope (from → to over len
     * frames). A clip voice loops its clip; a stream voice ([stream] non-null)
     * moves on to the stream's next chunk at the end of each one.
     */
    private class Voice(
        var clip: PcmClip,
        val seg: Int,
        private val crossfadeFrames: Long,
        val stream: PcmStream? = null,
        /** Stream voices: the current chunk is the last of its pass. */
        var lapEnd: Boolean = false,
    ) {
        var len = clip.frames
        var pos = 0
        var envFrom = 1f
        var envTo = 1f
        var envLen = 0L
        var envPos = 0L
        var triggered = false

        /** Stream voice at a chunk end whose next chunk isn't decoded yet: silent. */
        var starved = false

        /**
         * Frame in the current chunk where the end-of-segment decision is
         * taken; [Int.MAX_VALUE] if it isn't in this chunk (or isn't known yet,
         * for a stream whose last chunk isn't decoded).
         */
        fun triggerAt(): Int {
            if (stream == null) return maxOf(len / 2L, len - crossfadeFrames).toInt()
            val toEnd = framesToLapEnd() ?: return Int.MAX_VALUE
            val at = (pos + toEnd - crossfadeFrames).coerceAtLeast(0)
            return if (at >= len) Int.MAX_VALUE else at.toInt()
        }

        /** Stream voices: frames from [pos] to the end of this pass, if known yet. */
        fun framesToLapEnd(): Long? {
            val here = (len - pos).toLong()
            if (lapEnd) return here
            val next = stream?.peek() ?: return null
            return if (next.lapEnd) here + next.clip.frames else null
        }

        /**
         * At the end of the current chunk, go on to the next. False if the voice
         * can't go on: starved (retried later), or [stopAtLapEnd] and this was
         * the last chunk of its pass.
         */
        fun advance(stopAtLapEnd: Boolean): Boolean {
            val s = stream ?: run {
                pos = 0
                triggered = false // a looping single segment re-decides each lap
                return true
            }
            while (true) {
                if (lapEnd && !starved) {
                    if (stopAtLapEnd) return false
                    triggered = false // a new pass re-decides near its end
                }
                val next = s.poll() ?: run { starved = true; return false }
                starved = false
                clip = next.clip
                len = clip.frames
                pos = 0
                lapEnd = next.lapEnd
                if (len > 0) return true
            }
        }

        fun fade(from: Float, to: Float, frames: Long) {
            envFrom = from
            envTo = to
            envLen = frames
            envPos = 0
        }

        val fading: Boolean get() = envPos < envLen

        /** Equal-power curve: from·cos + to·sin, so a fade-out and fade-in sum to constant power. */
        fun env(): Float {
            if (envPos >= envLen) return envTo
            val p = envPos.toFloat() / envLen * HALF_PI
            return envFrom * cos(p) + envTo * sin(p)
        }
    }

    private inner class Layer(
        val segments: SegmentSet,
        var targetGain: Float,
        var gap: GapMs?,
    ) {
        private var gain = targetGain
        private var cur: Voice? = null
        private var old: Voice? = null
        private var lastSeg = -1

        /** Frames of silence left in a gap; -1 = not in a gap. */
        private var gapLeft = -1L

        /** Gap to start once [old] has faded out; -1 = none. */
        private var pendingGap = -1L

        private var leaveFrom = 1f
        private var leaveLen = -1L // -1 = not leaving
        private var leavePos = 0L
        var done = false
            private set

        private val crossfadeFrames get() = msToFrames(CROSSFADE_MS)

        fun beginLeave(frames: Long) {
            if (cur == null && old == null) {
                done = true
                return
            }
            leaveFrom = if (leaveLen >= 0) leaveEnv() else 1f
            leaveLen = frames.coerceAtLeast(1)
            leavePos = 0
        }

        private fun leaveEnv(): Float {
            if (leaveLen < 0) return 1f
            if (leavePos >= leaveLen) return 0f
            return leaveFrom * cos(leavePos.toFloat() / leaveLen * HALF_PI)
        }

        fun render(outL: FloatArray, outR: FloatArray, frames: Int) {
            if (done) return
            val g0 = gain
            val g1 = targetGain
            gain = g1
            val gStep = (g1 - g0) / frames
            var i = 0
            while (i < frames && !done) {
                if (cur == null && old == null) {
                    if (gapLeft > 0) {
                        val k = min(frames - i.toLong(), gapLeft).toInt()
                        gapLeft -= k
                        advanceLeave(k)
                        i += k
                        continue
                    }
                    if (!startNext()) {
                        // Nothing decoded yet: silent, and a pending removal finishes now.
                        if (leaveLen >= 0) done = true
                        return
                    }
                }
                // A starved stream voice retries here, once per chunk; until its
                // next chunk is decoded it adds nothing (silence, not a stall).
                val c = cur?.takeIf { !it.starved || it.advance(stopAtLapEnd = false) }
                val o = old?.takeIf { !it.starved || it.advance(stopAtLapEnd = true) }
                if (old != null && o == null && !old!!.starved) {
                    endOld() // a fading stream voice reached the end of its pass
                    continue
                }
                // Frames until the next event, so the inner loop is plain math.
                var n = (frames - i).toLong()
                if (c != null) {
                    if (!c.triggered && old == null) n = min(n, (c.triggerAt() - c.pos).toLong().coerceAtLeast(1))
                    n = min(n, (c.len - c.pos).toLong())
                    if (c.fading) n = min(n, c.envLen - c.envPos)
                }
                if (o != null) {
                    n = min(n, (o.len - o.pos).toLong())
                    if (o.fading) n = min(n, o.envLen - o.envPos)
                }
                if (leaveLen >= 0) n = min(n, (leaveLen - leavePos).coerceAtLeast(1))
                val k = n.toInt().coerceAtLeast(1)

                for (j in 0 until k) {
                    val leave = leaveEnv()
                    val g = (g0 + gStep * (i + j)) * leave
                    if (c != null) addFrame(c, g, outL, outR, i + j)
                    if (o != null) addFrame(o, g, outL, outR, i + j)
                    if (leaveLen >= 0) leavePos++
                }
                i += k
                afterChunk()
            }
        }

        private fun addFrame(v: Voice, g: Float, outL: FloatArray, outR: FloatArray, at: Int) {
            if (v.pos >= v.len) return // starved stream voice, or a zero-length chunk
            val a = v.env() * g
            val ch = v.clip.channels
            val s = v.clip.samples
            if (ch == 1) {
                val x = s.get(v.pos) * a
                outL[at] += x
                outR[at] += x
            } else {
                val base = v.pos * ch
                outL[at] += s.get(base) * a
                outR[at] += s.get(base + 1) * a
            }
            v.pos++
            if (v.envPos < v.envLen) v.envPos++
        }

        private fun advanceLeave(k: Int) {
            if (leaveLen >= 0) leavePos += k
            afterChunk()
        }

        /** The fading-out voice is gone: start the gap it was fading into, if any. */
        private fun endOld() {
            old = null
            if (pendingGap >= 0) {
                gapLeft = pendingGap
                pendingGap = -1
            }
        }

        /** Handle whatever event the last chunk ran into. */
        private fun afterChunk() {
            if (leaveLen >= 0 && leavePos >= leaveLen) {
                done = true
                return
            }
            old?.let { o ->
                // A stream voice fading out stops at the end of its pass rather
                // than reading on into the next one (the next voice's start).
                if (o.pos >= o.len && !o.starved && !o.advance(stopAtLapEnd = true) && !o.starved) {
                    endOld()
                } else if (!o.starved && !o.fading && o.envTo == 0f) {
                    endOld()
                }
            }
            val c = cur ?: return
            if (c.pos >= c.len && !c.starved) c.advance(stopAtLapEnd = false)
            if (c.starved) return
            // Deferred while the previous segment is still fading out (only a
            // segment shorter than two crossfades gets here that early).
            if (!c.triggered && old == null && c.pos >= c.triggerAt()) {
                c.triggered = true
                onSegmentNearEnd(c)
            }
        }

        private fun onSegmentNearEnd(c: Voice) {
            if (leaveLen >= 0) return
            val g = gap
            if (g != null && g.maxMs > 0) {
                // Fade to silence, then a random gap, then the next segment fades in.
                // A stream fades out by the end of its pass (sooner if that's known late).
                val fadeLen = if (c.stream == null) crossfadeFrames
                else min(crossfadeFrames, c.framesToLapEnd() ?: crossfadeFrames).coerceAtLeast(1)
                c.fade(c.env(), 0f, fadeLen)
                old = c
                cur = null
                pendingGap = msToFrames(
                    if (g.maxMs > g.minMs) random.nextLong(g.minMs, g.maxMs + 1) else g.maxMs,
                )
            } else if (segments.count > 1) {
                val next = pickNext() ?: return // nothing else decoded yet: keep looping
                c.fade(c.env(), 0f, crossfadeFrames)
                old = c
                next.fade(0f, 1f, crossfadeFrames)
                cur = next
            }
            // else: single segment, continuous — it just loops (a stream plays on
            // into its next pass).
        }

        /** Bring in a segment with the fade-in. False if none is decoded yet. */
        private fun startNext(): Boolean {
            gapLeft = -1
            val next = pickNext() ?: return false
            next.fade(0f, 1f, msToFrames(FADE_IN_MS))
            cur = next
            return true
        }

        /** A random decoded segment, never the previous one unless it's the only choice. */
        private fun pickNext(): Voice? {
            val n = segments.count
            if (n <= 0) return null
            val start = random.nextInt(n)
            var fallback = -1
            for (step in 0 until n) {
                val seg = (start + step) % n
                if (!isReady(seg)) continue
                if (seg == lastSeg && n > 1) {
                    fallback = seg
                    continue
                }
                return voiceFor(seg)
            }
            return if (fallback >= 0) voiceFor(fallback) else null
        }

        private fun isReady(seg: Int): Boolean {
            val stream = segments.stream(seg)
            if (stream != null) return stream.peek() != null
            return (segments.clip(seg)?.frames ?: 0) > 0
        }

        private fun voiceFor(seg: Int): Voice? {
            val stream = segments.stream(seg)
            val voice = if (stream != null) {
                val head = stream.poll() ?: return null
                Voice(head.clip, seg, crossfadeFrames, stream, head.lapEnd).also {
                    if (it.len == 0) it.advance(stopAtLapEnd = false)
                }
            } else {
                Voice(segments.clip(seg) ?: return null, seg, crossfadeFrames)
            }
            lastSeg = seg
            segments.onPlay(seg)
            return voice
        }
    }

    /** A FREQUENCY variant's silent gap range, in ms. */
    data class GapMs(val minMs: Long, val maxMs: Long)

    companion object {
        const val CROSSFADE_MS = 4500L
        const val FADE_IN_MS = 1500L
        const val REMOVE_FADE_MS = 800L
        private const val HALF_PI = (PI / 2).toFloat()

    }
}
