package io.github.probably_oxy.drift.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import io.github.probably_oxy.drift.audio.AudioFiles
import io.github.probably_oxy.drift.audio.pcm.PcmCache
import io.github.probably_oxy.drift.data.Catalogue
import kotlin.concurrent.thread

/**
 * Debug builds only. Decodes every built-in segment through [PcmCache] and logs
 * each result under tag `DriftPcmCheck` as `<id>_<n> frames=<n> ms=<n>`, for the
 * decode-once device check (DECODE_ONCE_PLAN.md, "P1 status"). PcmCache itself
 * logs decode/resample timings under `DriftPcm`. Works with the screen locked:
 *
 *     adb shell am broadcast -n io.github.probably_oxy.drift/.debug.PcmCheckReceiver
 */
class PcmCheckReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        val app = context.applicationContext
        thread(name = "PcmCheck") {
            try {
                val cache = PcmCache(app)
                Catalogue.sounds.forEach { sound ->
                    AudioFiles.sourceFor(sound)?.segments?.forEachIndexed { i, seg ->
                        val clip = runCatching { cache.clipFor(seg) }
                        Log.i(
                            TAG,
                            clip.fold(
                                { "${sound.id}_$i frames=${it.frames} ms=${it.durationMs} rate=${it.sampleRate} ch=${it.channels}" },
                                { "${sound.id}_$i FAILED: $it" },
                            ),
                        )
                    }
                }
                Log.i(TAG, "done")
            } finally {
                pending.finish()
            }
        }
    }

    private companion object {
        const val TAG = "DriftPcmCheck"
    }
}
