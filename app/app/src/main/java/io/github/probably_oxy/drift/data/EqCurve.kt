package io.github.probably_oxy.drift.data

import kotlinx.serialization.Serializable
import kotlin.math.max
import kotlin.math.roundToInt

/** The master EQ's three bands (MIXER_V2_PLAN.md, Part B). */
enum class EqBand(val label: String, val spoken: String) {
    LOW("LO", "Bass"),
    MID("MID", "Mid"),
    HIGH("HI", "Treble"),
}

/**
 * The master tone curve, in dB per [EqBand]: a low shelf at [LOW_HZ], a peak
 * at [MID_HZ] and a high shelf at [HIGH_HZ], each from [MIN_DB] to [MAX_DB].
 *
 * Global like [OutputMode], never part of a [Preset]. Each output mode keeps
 * its own curve ([factory] until the user edits it), so the mode buttons are
 * in effect EQ presets: SPEAKER's factory curve is the old fixed speaker
 * voicing (bass lift, treble tame); STEREO and PHONES start flat.
 */
@Serializable
data class EqCurve(
    val lowDb: Float = 0f,
    val midDb: Float = 0f,
    val highDb: Float = 0f,
) {
    operator fun get(band: EqBand): Float = when (band) {
        EqBand.LOW -> lowDb
        EqBand.MID -> midDb
        EqBand.HIGH -> highDb
    }

    /** This curve with [band] set to [db], clamped and snapped to [STEP_DB]. */
    fun with(band: EqBand, db: Float): EqCurve {
        val v = snap(db)
        return when (band) {
            EqBand.LOW -> copy(lowDb = v)
            EqBand.MID -> copy(midDb = v)
            EqBand.HIGH -> copy(highDb = v)
        }
    }

    /** Every band in range and on a step (e.g. after reading old or hand-edited prefs). */
    fun sanitized(): EqCurve = EqCurve(snap(lowDb), snap(midDb), snap(highDb))

    val isFlat: Boolean get() = lowDb == 0f && midDb == 0f && highDb == 0f

    /**
     * Gain applied before the filters: down by the largest boost, so a boost
     * reshapes the tone without pushing the mix into the soft limiter
     * (decision 2026-12-08). Cuts don't raise it.
     */
    val preGainDb: Float get() = -max(0f, max(lowDb, max(midDb, highDb)))

    companion object {
        const val MIN_DB = -12f
        const val MAX_DB = 6f
        const val STEP_DB = 1f

        const val LOW_HZ = 150f
        const val MID_HZ = 1000f
        const val MID_Q = 0.7f
        const val HIGH_HZ = 6000f

        val FLAT = EqCurve()

        /** A mode's curve before the user edits it (and after RESET). */
        fun factory(mode: OutputMode): EqCurve = when (mode) {
            OutputMode.SPEAKER -> EqCurve(lowDb = 4f, highDb = -3f)
            OutputMode.STEREO, OutputMode.PHONES -> FLAT
        }

        private fun snap(db: Float): Float {
            if (db.isNaN()) return 0f
            val stepped = (db / STEP_DB).roundToInt() * STEP_DB
            return stepped.coerceIn(MIN_DB, MAX_DB)
        }

        /** Stored curves by mode name → one per mode; missing or unreadable = factory. */
        fun allFrom(stored: Map<String, EqCurve>?): Map<OutputMode, EqCurve> =
            OutputMode.entries.associateWith { mode ->
                stored?.get(mode.name)?.sanitized() ?: factory(mode)
            }

        /** The form [allFrom] reads back. */
        fun toStored(curves: Map<OutputMode, EqCurve>): Map<String, EqCurve> =
            curves.mapKeys { it.key.name }
    }
}
