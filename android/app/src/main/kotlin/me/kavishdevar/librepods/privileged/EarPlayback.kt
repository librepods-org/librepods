package me.kavishdevar.librepods.privileged

import android.content.Context
import android.media.AudioManager
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.os.SystemClock

/** Keep the media session in the shell process. No track metadata is needed. */
internal class EarPlayback(private val context: Context) {
    private val sessions = context.getSystemService(MediaSessionManager::class.java)
    private val audio = context.getSystemService(AudioManager::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private var pending: Pause? = null

    private inner class Pause(val address: String, val player: MediaController) : MediaController.Callback(), Runnable {
        val started = SystemClock.elapsedRealtime()
        var confirmed = false

        override fun onPlaybackStateChanged(state: PlaybackState?) = synchronized(this@EarPlayback) {
            if (pending !== this) return@synchronized
            when (state?.state) {
                PlaybackState.STATE_PAUSED -> confirmed = true
                PlaybackState.STATE_PLAYING -> if (confirmed) clear()
                else -> clear()
            }
        }

        override fun onSessionDestroyed() = run()
        override fun run() = synchronized(this@EarPlayback) {
            if (pending === this) clear()
        }
    }

    private fun clear() {
        val pause = pending ?: return
        pending = null
        handler.removeCallbacks(pause)
        pause.player.unregisterCallback(pause)
    }

    private fun MediaController.canSend(state: Int, action: Long): Boolean {
        val playback = playbackState ?: return false
        return playback.state == state && playback.actions and (action or PlaybackState.ACTION_PLAY_PAUSE) != 0L &&
            playbackInfo?.playbackType == MediaController.PlaybackInfo.PLAYBACK_TYPE_LOCAL &&
            audio.mode == AudioManager.MODE_NORMAL
    }

    @Synchronized
    fun pause(address: String): Boolean {
        clear()
        val token = sessions.mediaKeyEventSession ?: return false
        val player = MediaController(context, token)
        if (!player.canSend(PlaybackState.STATE_PLAYING, PlaybackState.ACTION_PAUSE)) return false
        val pause = Pause(address, player)
        player.registerCallback(pause, handler)
        pending = pause
        handler.postDelayed(pause, TIMEOUT)
        player.transportControls.pause()
        return true
    }

    @Synchronized
    fun resume(address: String): Boolean {
        val pause = pending ?: return false
        clear()
        if (address != pause.address || !pause.confirmed || audio.isMusicActive ||
            SystemClock.elapsedRealtime() - pause.started > TIMEOUT ||
            sessions.mediaKeyEventSession != pause.player.sessionToken ||
            !pause.player.canSend(PlaybackState.STATE_PAUSED, PlaybackState.ACTION_PLAY)) return false
        pause.player.transportControls.play()
        return true
    }

    private companion object {
        const val TIMEOUT = 60_000L
    }
}
