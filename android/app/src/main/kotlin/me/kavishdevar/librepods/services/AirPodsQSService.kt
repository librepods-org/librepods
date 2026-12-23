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

package me.kavishdevar.librepods.services

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.drawable.Icon
import android.os.IBinder
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.core.bluetooth.aacp.types.ControlCommandIdentifier
import me.kavishdevar.librepods.core.devices.AirPodsSpecs
import me.kavishdevar.librepods.core.devices.AppleDevice
import me.kavishdevar.librepods.core.devices.BaseCapability
import me.kavishdevar.librepods.core.devices.ConnectionState

/** Shows the listening mode of the connected AirPods and cycles it on tap. */
class AirPodsQSService : TileService() {
    private var service: LibrePodsService? = null
    private var bound = false
    private val scope: CoroutineScope = MainScope()
    private var refresh: Job? = null

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            service = (binder as LibrePodsService.LocalBinder).getService()
            updateTile()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
            updateTile()
        }
    }

    // Listening only lasts while the panel is open, so a simple poll is enough.
    override fun onStartListening() {
        super.onStartListening()
        if (!bound) bound = bindService(
            Intent(this, LibrePodsService::class.java), connection, Context.BIND_AUTO_CREATE)
        refresh?.cancel()
        refresh = scope.launch(Dispatchers.Main) {
            while (true) {
                updateTile()
                delay(500)
            }
        }
    }

    override fun onStopListening() {
        refresh?.cancel()
        if (bound) unbindService(connection)
        bound = false
        service = null
        super.onStopListening()
    }

    override fun onClick() {
        super.onClick()
        val device = connectedDevice() ?: return
        val modes = modes(device)
        val next = modes[(modes.indexOf(currentMode(device)) + 1) % modes.size]
        device.setControlCommand(ControlCommandIdentifier.LISTENING_MODE, next)
    }

    private fun connectedDevice(): AppleDevice? = service?.devices?.value?.values
        ?.filterIsInstance<AppleDevice>()
        ?.firstOrNull {
            it.connectionState.value == ConnectionState.CONNECTED &&
                BaseCapability.LISTENING_MODE in AirPodsSpecs.getSpec(it.metadata.value.model).baseCapabilities
        }

    private fun currentMode(device: AppleDevice): Int =
        device.state.value.controlStates[ControlCommandIdentifier.LISTENING_MODE]?.getOrNull(0)?.toInt() ?: 0

    // 1 off, 2 noise cancellation, 3 transparency, 4 adaptive
    private fun modes(device: AppleDevice): List<Int> = buildList {
        if (device.state.value.controlStates[ControlCommandIdentifier.ALLOW_OFF_OPTION]?.getOrNull(0)?.toInt() == 1) add(1)
        add(3)
        if (BaseCapability.ADAPTIVE_AUDIO in AirPodsSpecs.getSpec(device.metadata.value.model).baseCapabilities) add(4)
        add(2)
    }

    private fun updateTile() {
        val tile = qsTile ?: return
        val device = connectedDevice()
        if (device == null) {
            tile.state = Tile.STATE_UNAVAILABLE
            tile.label = "AirPods"
            tile.subtitle = getString(R.string.tile_disconnected)
            tile.icon = Icon.createWithResource(this, R.drawable.ic_airpods)
        } else {
            val (label, icon) = when (currentMode(device)) {
                1 -> getString(R.string.off) to R.drawable.ic_noise_cancellation
                2 -> getString(R.string.noise_cancellation) to R.drawable.ic_noise_cancellation
                3 -> getString(R.string.transparency) to R.drawable.ic_transparency
                4 -> getString(R.string.adaptive) to R.drawable.ic_adaptive
                else -> "AirPods" to R.drawable.ic_airpods
            }
            tile.state = Tile.STATE_ACTIVE
            tile.label = label
            tile.subtitle = device.metadata.value.name
            tile.icon = Icon.createWithResource(this, icon)
        }
        tile.updateTile()
    }
}
