package io.github.probably_oxy.drift.data

/**
 * Global listening-context setting — how the mix is voiced for the output
 * device. Deliberately NOT part of a [Preset] (an existing architecture rule:
 * output mode is a global setting, not saved per-mix).
 *
 * Each mode is in effect an EQ preset: it selects its own [EqCurve], which the
 * user can edit. SPEAKER's factory curve is a small-speaker voicing (bass lift
 * + treble tame); STEREO and PHONES start flat.
 */
enum class OutputMode(val label: String) {
    SPEAKER("SPEAKER"),
    STEREO("STEREO"),
    PHONES("PHONES");

    companion object {
        fun fromName(name: String?): OutputMode =
            entries.firstOrNull { it.name == name } ?: SPEAKER
    }
}
