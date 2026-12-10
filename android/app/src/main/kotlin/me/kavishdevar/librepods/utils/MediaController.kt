/*
    LibrePods - AirPods liberated from Apple’s ecosystem
    Copyright (C) 2025 LibrePods contributors

    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    any later version.

    This program is distributed in the hope that it will be useful,
    but WITHOUT ANY WARRANTY; without even the implied warranty of
    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
    GNU General Public License for more details.

    You should have received a copy of the GNU General Public License
    along with this program.  If not, see <https://www.gnu.org/licenses/>.
*/

@file:OptIn(ExperimentalEncodingApi::class)

package me.kavishdevar.librepods.utils

import android.app.Activity
import android.app.BroadcastOptions
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import kotlin.io.encoding.ExperimentalEncodingApi

// TODO: fragile play/pause, don't refactor unless needed. userPlayedMedia and iPaused etc. probably should not be here
object MediaController {
    private var initialVolume: Int? = null
    private lateinit var audioManager: AudioManager
    private var appContext: Context? = null
    private var bluetoothPackageName: String? = null
    var iPausedTheMedia = false
    var userPlayedTheMedia = false
    private lateinit var sharedPreferences: SharedPreferences
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var preferenceChangeListener: SharedPreferences.OnSharedPreferenceChangeListener

    var pausedWhileTakingOver = false
    var pausedForOtherDevice = false

    private var lastSelfActionAt: Long = 0L
    private const val SELF_ACTION_IGNORE_MS = 800L
    private const val PLAYBACK_DEBOUNCE_MS = 300L
    private var lastPlaybackCallbackAt: Long = 0L
    private var lastKnownIsMusicActive: Boolean? = null

    private const val PAUSED_FOR_OTHER_DEVICE_CLEAR_MS = 500L
    private val clearPausedForOtherDeviceRunnable = Runnable {
        pausedForOtherDevice = false
        Log.d("MediaController", "Cleared pausedForOtherDevice after timeout, resuming normal playback monitoring")
    }

    private var relativeVolume: Boolean = false
    private var conversationAwarenessVolume: Int = 2
    private var conversationAwarenessPauseMusic: Boolean = false

    var recentlyLostOwnership: Boolean = false
    private val clearRecentlyLostOwnershipRunnable = Runnable {
        recentlyLostOwnership = false
    }

    // The debounce below drops every callback of a burst but the first, and the first is rarely
    // the one that says playback started. Look again once the burst is over.
    private val reevaluatePlaybackRunnable: Runnable = Runnable {
        if (this::audioManager.isInitialized) {
            cb.onPlaybackConfigChanged(audioManager.activePlaybackConfigurations)
        }
    }

    private var lastPlayWithReplay: Boolean = false
    private var lastPlayTime: Long = 0L

    private var localMac: String? = null

    private var musicPlayed: () -> Unit = {}

    fun initialize(context: Context, audioManager: AudioManager, sharedPreferences: SharedPreferences, localMac: String?, musicPlayed: () -> Unit) {
        if (appContext == null) {
            appContext = context.applicationContext
            bluetoothPackageName = resolveBluetoothPackageName(context.applicationContext)
        }
        this.localMac = localMac
        // set on every call: a recreated service passes a callback bound to the new instance
        this.musicPlayed = musicPlayed
        if (this::audioManager.isInitialized) {
            return
        }
        this.audioManager = audioManager
        this.sharedPreferences = sharedPreferences
        Log.d("MediaController", "Initializing MediaController")
        relativeVolume = sharedPreferences.getBoolean("relative_conversation_awareness_volume", false)
        conversationAwarenessVolume = sharedPreferences.getInt("conversation_awareness_volume", (audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC) / 0.4).toInt())
        conversationAwarenessPauseMusic = sharedPreferences.getBoolean("conversation_awareness_pause_music", false)

        preferenceChangeListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            when (key) {
                "relative_conversation_awareness_volume" -> {
                    relativeVolume = sharedPreferences.getBoolean("relative_conversation_awareness_volume", false)
                }
                "conversation_awareness_volume" -> {
                    conversationAwarenessVolume = sharedPreferences.getInt("conversation_awareness_volume", (audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC) * 0.4).toInt())
                }
                "conversation_awareness_pause_music" -> {
                    conversationAwarenessPauseMusic = sharedPreferences.getBoolean("conversation_awareness_pause_music", false)
                }
            }
        }

        sharedPreferences.registerOnSharedPreferenceChangeListener(preferenceChangeListener)

        audioManager.registerAudioPlaybackCallback(cb, null)
    }

    /**
     * Another device took the AirPods. Pause, and keep the pause from being read as the user
     * stopping playback: the next play has to count as new so it triggers [musicPlayed].
     */
    fun onOwnershipLost() {
        // the playback callback runs on the main looper; keep all state changes there
        if (Looper.myLooper() != Looper.getMainLooper()) {
            handler.post { onOwnershipLost() }
            return
        }
        recentlyLostOwnership = true
        handler.removeCallbacks(clearRecentlyLostOwnershipRunnable)
        handler.postDelayed(clearRecentlyLostOwnershipRunnable, 3000L)
        sendPause(force = true)
        pausedForOtherDevice = true
        lastKnownIsMusicActive = false
    }

    val cb: AudioManager.AudioPlaybackCallback = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>?) {
            super.onPlaybackConfigChanged(configs)
            val now = SystemClock.uptimeMillis()
            val isActive = audioManager.isMusicActive
            Log.d("MediaController", "Playback config changed, iPausedTheMedia: $iPausedTheMedia, isActive: $isActive, pausedForOtherDevice: $pausedForOtherDevice, lastKnownIsMusicActive: $lastKnownIsMusicActive")

            if (!isActive && lastPlayWithReplay && now - lastPlayTime < 2500L) {
                Log.d("MediaController", "Music paused shortly after play with replay; retrying play")
                lastPlayWithReplay = false
                sendPlay()
                lastKnownIsMusicActive = true
                return
            }

            if (now - lastPlaybackCallbackAt < PLAYBACK_DEBOUNCE_MS) {
                Log.d("MediaController", "Ignoring playback callback due to debounce (${now - lastPlaybackCallbackAt}ms)")
                lastPlaybackCallbackAt = now
                handler.removeCallbacks(reevaluatePlaybackRunnable)
                handler.postDelayed(reevaluatePlaybackRunnable, PLAYBACK_DEBOUNCE_MS)
                return
            }
            lastPlaybackCallbackAt = now
            handler.removeCallbacks(reevaluatePlaybackRunnable)

            if (now - lastSelfActionAt < SELF_ACTION_IGNORE_MS) {
                Log.d("MediaController", "Ignoring playback callback because it's likely caused by our own action (${now - lastSelfActionAt}ms since last self-action)")
                // Don't record a stale true while a pause-for-other-device is still draining.
                lastKnownIsMusicActive = if (pausedForOtherDevice) false else isActive
                return
            }

            Log.d("MediaController", "Configs received: ${configs?.size ?: 0} configurations")
            // Many players (podcasts, audiobooks, some video apps) tag media playback as speech or
            // unknown content, so also count anything with media usage.
            val hasNewMusicOrMovie = configs?.any { config ->
                Log.d("MediaController", "Processing config: $config, audioAttributes: ${config.audioAttributes}")
                val attrs = config.audioAttributes ?: return@any false
                val contentType = attrs.contentType
                contentType == android.media.AudioAttributes.CONTENT_TYPE_MUSIC ||
                    contentType == android.media.AudioAttributes.CONTENT_TYPE_MOVIE ||
                    (attrs.usage == android.media.AudioAttributes.USAGE_MEDIA &&
                        (contentType == android.media.AudioAttributes.CONTENT_TYPE_SPEECH ||
                            contentType == android.media.AudioAttributes.CONTENT_TYPE_UNKNOWN))
            } == true

            Log.d("MediaController", "Has new music or movie: $hasNewMusicOrMovie")

            if (pausedForOtherDevice) {
                handler.removeCallbacks(clearPausedForOtherDeviceRunnable)
                handler.postDelayed(clearPausedForOtherDeviceRunnable, PAUSED_FOR_OTHER_DEVICE_CLEAR_MS)

                var tookOver = false
                if (isActive) {
                    Log.d("MediaController", "Detected play while pausedForOtherDevice; attempting to take over")
                    if (!recentlyLostOwnership && hasNewMusicOrMovie) {
                        pausedForOtherDevice = false
                        userPlayedTheMedia = true
                        if (!pausedWhileTakingOver) {
//                            TODO
//                            ServiceManager.getService()?.takeOver("music")
                            musicPlayed()
                            tookOver = true
                        }
                    } else {
                        Log.d("MediaController", "Skipping take-over due to recent ownership loss or no new music/movie")
                    }
                } else {
                    Log.d("MediaController", "Still not active while pausedForOtherDevice; will clear state after timeout")
                }

                // Only remember playback we acted on, so a play we skipped still counts as new.
                lastKnownIsMusicActive = tookOver
                return
            }

            if (isActive && !pausedWhileTakingOver && iPausedTheMedia) {
                Log.d("MediaController", "User resumed playback manually; clearing stale iPausedTheMedia")
                iPausedTheMedia = false
            }

            if (configs != null && !iPausedTheMedia) {
                if (localMac.isNullOrBlank()) return
//                ServiceManager.getService()?.aacpManager?.sendMediaInformataion(
//                    localMac,
//                    isActive
//                )
                Log.d("MediaController", "User changed media state themselves; will wait for ear detection pause before auto-play")
                handler.postDelayed({
                    userPlayedTheMedia = audioManager.isMusicActive
                    if (audioManager.isMusicActive) {
                        pausedForOtherDevice = false
                    }
                }, 7)
            }

            Log.d("MediaController", "pausedWhileTakingOver: $pausedWhileTakingOver")
            var skippedForRecentLoss = false
            if (!pausedWhileTakingOver && isActive && hasNewMusicOrMovie) {
                if (lastKnownIsMusicActive != true) {
                    if (!recentlyLostOwnership) {
                        Log.d("MediaController", "Music/movie is active and not pausedWhileTakingOver; requesting takeOver")
//                        TODO
//                        ServiceManager.getService()?.takeOver("music")
                        musicPlayed()
                    } else {
                        skippedForRecentLoss = true
                        Log.d("MediaController", "Skipping take-over due to recent ownership loss")
                    }
                }
            }

            lastKnownIsMusicActive = hasNewMusicOrMovie && isActive && !skippedForRecentLoss
        }
    }

    @Synchronized
    fun getMusicActive(): Boolean {
        return audioManager.isMusicActive
    }

    @Synchronized
    fun sendPlayPause() {
        if (audioManager.isMusicActive) {
            Log.d("MediaController", "Sending pause because music is active")
            sendPause()
        } else {
            Log.d("MediaController", "Sending play because music is not active")
            sendPlay()
        }
    }

    private fun resolveBluetoothPackageName(context: Context): String? =
        listOf("com.google.android.bluetooth", "com.android.bluetooth").firstOrNull { pkg ->
            try {
                context.packageManager.getPackageInfo(pkg, 0)
                true
            } catch (_: Exception) {
                false
            }
        }

    private fun dispatchMediaKeyLocally(keyCode: Int) {
        audioManager.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
        audioManager.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
        lastSelfActionAt = SystemClock.uptimeMillis()
    }

    /**
     * Sends the key through the media key bridge LibrePods' Xposed hook registers in the
     * Bluetooth process (see KotlinModule.hookMediaKeyBridge), so the resumed player gets
     * While-In-Use FGS privileges and Android 17 doesn't mute it. Falls back to dispatching it
     * ourselves when the bridge isn't there (hook inactive, or below API 34).
     */
    private fun dispatchMediaKey(keyCode: Int) {
        lastSelfActionAt = SystemClock.uptimeMillis()
        val context = appContext
        val bluetoothPackage = bluetoothPackageName
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE || context == null || bluetoothPackage == null) {
            dispatchMediaKeyLocally(keyCode)
            return
        }
        context.sendOrderedBroadcast(
            Intent(ACTION_DISPATCH_MEDIA_KEY)
                .setPackage(bluetoothPackage)
                .putExtra(EXTRA_MEDIA_KEY_CODE, keyCode),
            null,
            BroadcastOptions.makeBasic().setShareIdentityEnabled(true).toBundle(),
            object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    if (resultCode == Activity.RESULT_OK) {
                        lastSelfActionAt = SystemClock.uptimeMillis()
                    } else {
                        Log.d("MediaController", "media key bridge didn't handle keyCode=$keyCode, dispatching locally")
                        dispatchMediaKeyLocally(keyCode)
                    }
                }
            },
            handler,
            Activity.RESULT_CANCELED,
            null,
            null
        )
    }

    @Synchronized
    fun sendPreviousTrack() {
        Log.d("MediaController", "Sending previous track")
        dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PREVIOUS)
    }

    @Synchronized
    fun sendNextTrack() {
        Log.d("MediaController", "Sending next track")
        dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_NEXT)
    }

    @Synchronized
    fun sendPause(force: Boolean = false) {
        Log.d("MediaController", "Sending pause with iPausedTheMedia: $iPausedTheMedia, userPlayedTheMedia: $userPlayedTheMedia, isMusicActive: ${audioManager.isMusicActive}, force: $force")
        if ((audioManager.isMusicActive) && (!userPlayedTheMedia || force)) {
            iPausedTheMedia = if (force) audioManager.isMusicActive else true
            userPlayedTheMedia = false
            dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PAUSE)
        }
    }

    @Synchronized
    fun sendPlay(replayWhenPaused: Boolean = false, force: Boolean = false) {
        Log.d("MediaController", "Sending play with iPausedTheMedia: $iPausedTheMedia, replayWhenPaused: $replayWhenPaused, force: $force")
        if (replayWhenPaused) {
            lastPlayWithReplay = true
            lastPlayTime = SystemClock.uptimeMillis()
        }
        if (iPausedTheMedia || force) { // very creative, ik. thanks.
            Log.d("MediaController", "Sending play and setting userPlayedTheMedia to false")
            userPlayedTheMedia = false
            dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY)
        }
        if (!audioManager.isMusicActive) {
            Log.d("MediaController", "Setting iPausedTheMedia to false")
            iPausedTheMedia = false
        }
        if (pausedWhileTakingOver) {
            Log.d("MediaController", "Setting pausedWhileTakingOver to false")
            pausedWhileTakingOver = false
        }
    }

//    @Synchronized
//    fun startSpeaking() {
//        Log.d("MediaController", "Starting speaking max vol: ${audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)}, current vol: ${audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)}, conversationAwarenessVolume: $conversationAwarenessVolume, relativeVolume: $relativeVolume")
//
//        if (initialVolume == null) {
//            initialVolume = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
//            Log.d("MediaController", "Initial Volume: $initialVolume")
//            val targetVolume = if (relativeVolume) {
//                (initialVolume!! * conversationAwarenessVolume / 100)
//            } else if (initialVolume!! > (audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC) * conversationAwarenessVolume / 100)) {
//                (audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC) * conversationAwarenessVolume / 100)
//            } else {
//                initialVolume!!
//            }
//            smoothVolumeTransition(initialVolume!!, targetVolume)
//            if (conversationAwarenessPauseMusic) {
//                sendPause(force = true)
//            }
//        }
//        Log.d("MediaController", "Initial Volume: $initialVolume")
//    }

//    @Synchronized
//    fun stopSpeaking() {
//        Log.d("MediaController", "Stopping speaking, initialVolume: $initialVolume")
//        if (initialVolume != null) {
//            smoothVolumeTransition(audioManager.getStreamVolume(AudioManager.STREAM_MUSIC), initialVolume!!)
//            if (conversationAwarenessPauseMusic) {
//                sendPlay()
//            }
//            initialVolume = null
//        }
//    }

    @Synchronized
    fun setVolume(volumePercent: Int) {
        val maxVolume = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val targetVolume = maxVolume * volumePercent / 100

        smoothVolumeTransition(
            audioManager.getStreamVolume(AudioManager.STREAM_MUSIC),
            targetVolume,
        )
    }

    @Synchronized
    fun startSpeaking() {
        if (initialVolume == null) {
            initialVolume = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
        }

        Log.d(
            "MediaController",
            "Starting speaking, initial volume: $initialVolume",
        )
    }


    @Synchronized
    fun stopSpeaking() {
        val original = initialVolume ?: return

        smoothVolumeTransition(
            audioManager.getStreamVolume(AudioManager.STREAM_MUSIC),
            original,
        )

        initialVolume = null
    }

    private fun smoothVolumeTransition(fromVolume: Int, toVolume: Int) {
        Log.d("MediaController", "Smooth volume transition from $fromVolume to $toVolume")
        val step = if (fromVolume < toVolume) 1 else -1
        val delay = 50L
        var currentVolume = fromVolume

        handler.post(object : Runnable {
            override fun run() {
                if (currentVolume != toVolume) {
                    currentVolume += step
                    audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, currentVolume, 0)
                    handler.postDelayed(this, delay)
                }
            }
        })
    }
}
