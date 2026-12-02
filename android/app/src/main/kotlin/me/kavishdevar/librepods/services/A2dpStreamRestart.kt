package me.kavishdevar.librepods.services

import android.content.Context
import android.media.AudioManager
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Fixes the quiet bud after the AirPods mic stream (AACP 0x58) stops.
 *
 * After STOP the AirPods keep playing music, but ~0.5 s later one bud goes much quieter until they are
 * reconnected (seen on Pro 3; also reported in librepods PRs #655 and #888 and in wpods). Upstream fixes
 * it by disconnecting and reconnecting A2DP, which looks like unplugged headphones, so media apps pause.
 * A short AVDTP suspend/start fixes it without a disconnect (tested 2026-12-02: both buds back, Spotify
 * kept playing), same as PR #888 and wpods.
 */
object A2dpStreamRestart {
    private const val TAG = "HiResMic"
    private const val AFTER_STOP_MS = 800L
    private const val GAP_MS = 400L

    fun afterMicStop(context: Context, scope: CoroutineScope, callActive: () -> Boolean = { false }) {
        val am = context.getSystemService(AudioManager::class.java)
        scope.launch {
            delay(AFTER_STOP_MS)
            // During a call AudioService holds A2dpSuspended itself; don't touch it.
            if (am.mode != AudioManager.MODE_NORMAL || callActive()) {
                Log.i(TAG, "A2DP restart skipped: call or Bluetooth call link active (mode ${am.mode})")
                return@launch
            }
            am.setParameters("A2dpSuspended=true")
            delay(GAP_MS)
            if (am.mode != AudioManager.MODE_NORMAL || callActive()) {
                Log.i(TAG, "A2DP restart: call started during the gap, leaving resume to the system")
                return@launch
            }
            am.setParameters("A2dpSuspended=false")
            Log.i(TAG, "A2DP stream restarted after mic STOP (suspended $GAP_MS ms)")
        }
    }
}
