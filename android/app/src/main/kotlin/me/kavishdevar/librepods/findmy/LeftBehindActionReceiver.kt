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
import android.widget.Toast
import me.kavishdevar.librepods.LibrePodsApplication
import me.kavishdevar.librepods.R

/**
 * Verarbeitet Direkt-Aktionen aus der „Zurückgelassen“-Benachrichtigung:
 * - [ACTION_IGNORE_LOCATION]: Speichert `lastSeenLocation` (+ optionales WLAN) direkt als
 *   neue Safe Zone, zeigt eine kurze Bestätigung und schließt die Benachrichtigung.
 */
class LeftBehindActionReceiver : BroadcastReceiver() {
    companion object {
        const val ACTION_IGNORE_LOCATION = "me.kavishdevar.librepods.action.LEFT_BEHIND_IGNORE_LOCATION"
        const val EXTRA_WIFI_SSID = "librepods_wifi_ssid"
    }

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != ACTION_IGNORE_LOCATION) return
        val monitor = (context.applicationContext as? LibrePodsApplication)?.leftBehindMonitor
            ?: LeftBehindMonitor(context.applicationContext)
        val lat = intent.getDoubleExtra(LeftBehindMonitor.EXTRA_FOCUS_LAT, Double.NaN)
        val lng = intent.getDoubleExtra(LeftBehindMonitor.EXTRA_FOCUS_LNG, Double.NaN)
        val saved = monitor.ignoreLastSeenLocationAsSafeZone(
            alertLocation = if (lat.isNaN() || lng.isNaN()) null else LastSeenLocation(lat, lng, 0f),
            alertWifiSsid = intent.getStringExtra(EXTRA_WIFI_SSID)
        )
        val msg = if (saved != null) {
            context.getString(R.string.left_behind_place_saved, saved.name)
        } else {
            context.getString(R.string.left_behind_no_saved_place)
        }
        Toast.makeText(context.applicationContext, msg, Toast.LENGTH_SHORT).show()
    }
}
