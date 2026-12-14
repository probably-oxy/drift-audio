package io.github.probably_oxy.drift.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import io.github.probably_oxy.drift.audio.mix.MixEngine
import java.io.File

/**
 * Debug builds only: delete the decoded-PCM caches (built-ins and imports), to
 * test a cold first play. Stop playback first; the next play decodes afresh.
 *
 *     adb shell am broadcast -n io.github.probably_oxy.drift/.debug.ClearPcmCacheReceiver
 */
class ClearPcmCacheReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        File(context.cacheDir, "pcm").deleteRecursively()
        MixEngine.importCacheDir(context).deleteRecursively()
        Log.i("DriftEngine", "PCM caches cleared")
    }
}
