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

package me.kavishdevar.librepods.services

import android.content.Intent
import android.graphics.drawable.Icon
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import me.kavishdevar.librepods.data.app.LibrePodsIntents
import kotlin.io.encoding.ExperimentalEncodingApi

class AirPodsQSService : TileService() {
    private var listening: Job? = null

    override fun onStartListening() {
        super.onStartListening()
        listening?.cancel()
        listening = CoroutineScope(Dispatchers.Main.immediate).launch {
            LibrePodsService.listeningModes.collect { devices ->
                updateTile(devices.singleOrNull())
            }
        }
    }

    override fun onStopListening() {
        listening?.cancel()
        super.onStopListening()
    }

    override fun onDestroy() {
        listening?.cancel()
        super.onDestroy()
    }

    override fun onClick() {
        super.onClick()
        val modes = LibrePodsService.listeningModes.value.singleOrNull() ?: return
        startForegroundService(Intent(this, LibrePodsService::class.java).apply {
            action = LibrePodsIntents.ACTION_SET_ANC_MODE
            putExtra(LibrePodsIntents.Extras.MAC_ADDRESS, modes.address.value)
            putExtra(LibrePodsIntents.Extras.ANC_MODE, modes.next())
        })
    }

    private fun updateTile(modes: ListeningModes?) {
        val tile = qsTile ?: return
        val (label, icon) = listeningModeResources(modes?.current)
        tile.state = if (modes == null) Tile.STATE_UNAVAILABLE else Tile.STATE_ACTIVE
        tile.label = getString(label)
        tile.subtitle = modes?.let { it.battery?.let { level -> "${modes.name} · $level%" } ?: it.name }
        tile.icon = Icon.createWithResource(this, icon)
        tile.updateTile()
    }
}
