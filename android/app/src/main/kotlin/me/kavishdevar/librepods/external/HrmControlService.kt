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

package me.kavishdevar.librepods.external

import android.app.Service
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.RemoteException
import android.util.Log
import me.kavishdevar.librepods.services.LibrePodsService

private const val TAG = "HrmControlService"

/**
 * Bound service other apps use to request heart rate monitoring (see docs/EXTERNAL_HRM_API.md).
 *
 * Any app may use it. The caller is identified by the uid Android attaches to each Messenger message, so
 * several apps never mix up their requests. Because clients bind to this service, Android tells us when the
 * client process dies or unbinds: a crashed client can never leave monitoring running.
 */
class HrmControlService : Service() {
    private val handler = Handler(Looper.getMainLooper()) { msg -> handle(msg); true }
    private val messenger = Messenger(handler)
    private val deathRecipients = mutableMapOf<String, Pair<IBinder, IBinder.DeathRecipient>>()

    private val watchdog = Runnable {
        Log.w(TAG, "External heart rate session hit the safety limit, releasing")
        clearDeathRecipients()
        ExternalHrm.coordinator.releaseAll()
    }

    override fun onBind(intent: Intent?): IBinder? =
        if (intent?.action == ExternalHrmApi.ACTION_BIND) messenger.binder else null

    override fun onUnbind(intent: Intent?): Boolean {
        // Every client is gone (including a client whose process died): stop what we started.
        handler.removeCallbacks(watchdog)
        clearDeathRecipients()
        ExternalHrm.coordinator.releaseAll()
        return false
    }

    override fun onDestroy() {
        handler.removeCallbacks(watchdog)
        clearDeathRecipients()
        ExternalHrm.coordinator.releaseAll()
        super.onDestroy()
    }

    private fun handle(msg: Message) {
        val owner = ownerOf(msg.sendingUid)
        when (msg.what) {
            ExternalHrmApi.MSG_REQUEST_START -> start(owner, msg.replyTo)
            ExternalHrmApi.MSG_RELEASE -> {
                release(owner)
                reply(msg.replyTo, stateBundle(owner))
            }
            ExternalHrmApi.MSG_GET_STATE -> reply(msg.replyTo, stateBundle(owner))
        }
    }

    private fun start(owner: String, replyTo: Messenger?) {
        if (replyTo == null) {
            // Without a reply channel we cannot detect the client dying, so we refuse.
            return
        }
        if (!ExternalHrm.isAttached) {
            try {
                startForegroundService(Intent(this, LibrePodsService::class.java))
            } catch (e: Exception) {
                Log.w(TAG, "Could not start LibrePodsService", e)
                reply(replyTo, errorBundle(ExternalHrmApi.ERROR_SERVICE_UNAVAILABLE))
                return
            }
        }
        watch(owner, replyTo)
        ExternalHrm.coordinator.request(owner)
        handler.removeCallbacks(watchdog)
        handler.postDelayed(watchdog, ExternalHrmApi.MAX_SESSION_MS)
        reply(replyTo, stateBundle(owner))
    }

    private fun release(owner: String) {
        unwatch(owner)
        val snapshot = ExternalHrm.coordinator.release(owner)
        if (snapshot.owners.isEmpty()) handler.removeCallbacks(watchdog)
    }

    private fun watch(owner: String, replyTo: Messenger) {
        val binder = replyTo.binder
        deathRecipients[owner]?.let { (old, recipient) ->
            if (old === binder) return
            old.unlinkToDeath(recipient, 0)
        }
        val recipient = IBinder.DeathRecipient {
            handler.post {
                Log.i(TAG, "Client $owner died, releasing its heart rate request")
                deathRecipients.remove(owner)
                release(owner)
            }
        }
        try {
            binder.linkToDeath(recipient, 0)
            deathRecipients[owner] = binder to recipient
        } catch (e: RemoteException) {
            // Already dead.
            ExternalHrm.coordinator.release(owner)
        }
    }

    private fun unwatch(owner: String) {
        deathRecipients.remove(owner)?.let { (binder, recipient) ->
            runCatching { binder.unlinkToDeath(recipient, 0) }
        }
    }

    private fun clearDeathRecipients() {
        deathRecipients.keys.toList().forEach(::unwatch)
    }

    private fun ownerOf(uid: Int): String =
        packageManager.getPackagesForUid(uid)?.firstOrNull() ?: "uid:$uid"

    private fun stateBundle(owner: String): Bundle {
        val snapshot = ExternalHrm.coordinator.snapshot()
        return Bundle().apply {
            putString(ExternalHrmApi.KEY_STATE, snapshot.state.name)
            putBoolean(ExternalHrmApi.KEY_EXTERNAL_SESSION, snapshot.externalSession)
            putBoolean(ExternalHrmApi.KEY_HOLDS_REQUEST, owner in snapshot.owners)
        }
    }

    private fun errorBundle(error: String) = Bundle().apply {
        putString(ExternalHrmApi.KEY_ERROR, error)
    }

    private fun reply(to: Messenger?, data: Bundle) {
        if (to == null) return
        try {
            to.send(Message.obtain(null, ExternalHrmApi.MSG_STATE).also { it.data = data })
        } catch (e: RemoteException) {
            Log.w(TAG, "Client went away before the reply", e)
        }
    }
}
