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

package me.kavishdevar.librepods.findmy

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import me.kavishdevar.librepods.LibrePodsApplication

/**
 * Wakeup receiver driven by [android.app.AlarmManager] (`ELAPSED_REALTIME_WAKEUP`) so the
 * 10-minute Owner Keep-Alive & BLE Case Battery refresh runs reliably even while the screen
 * is off and Android/ColorOS Doze suspends coroutine `delay()` timers.
 */
class OwnerKeepAliveAlarmReceiver : BroadcastReceiver() {

    companion object {
        const val ACTION_PERIODIC_PING = "me.kavishdevar.librepods.action.OWNER_KEEP_ALIVE_PING"
    }

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != ACTION_PERIODIC_PING) return
        val app = context.applicationContext as? LibrePodsApplication ?: return
        app.ownerKeepAliveManager.onPeriodicAlarmFired()
    }
}
