package io.github.probably_oxy.drift.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import io.github.probably_oxy.drift.audio.mix.MixEngine
import java.io.File

/**
 * Debug builds only: the decode-once P2 flag (DECODE_ONCE_PLAN.md). The new
 * engine is ON by default in debug builds. Takes effect the next time the
 * playback service starts (stop playback and swipe Drift away first):
 *
 *     adb shell am broadcast -n io.github.probably_oxy.drift/.debug.MixEngineReceiver --ez on false
 *     adb shell am broadcast -n io.github.probably_oxy.drift/.debug.MixEngineReceiver --ez on true
 *
 * `--ez clear true` also deletes the PCM cache, to test the cold first play.
 */
class MixEngineReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.hasExtra("on")) {
            MixEngine.setEnabled(context, intent.getBooleanExtra("on", true))
        }
        if (intent.getBooleanExtra("clear", false)) {
            File(context.cacheDir, "pcm").deleteRecursively()
        }
        Log.i(
            "DriftEngine",
            "decode-once mixer flag = ${MixEngine.isEnabled(context)} (applies on next service start)",
        )
    }
}
