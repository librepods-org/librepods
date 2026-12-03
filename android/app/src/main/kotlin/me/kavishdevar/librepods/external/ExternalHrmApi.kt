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

import me.kavishdevar.librepods.core.devices.AirPodsSpecs
import me.kavishdevar.librepods.core.devices.AppleDevice
import me.kavishdevar.librepods.core.devices.BaseCapability
import me.kavishdevar.librepods.core.devices.ConnectionState
import me.kavishdevar.librepods.core.devices.Device

/** Wire constants of the external heart rate control API. See docs/EXTERNAL_HRM_API.md. */
object ExternalHrmApi {
    const val ACTION_BIND = "me.kavishdevar.librepods.action.HEART_RATE_CONTROL"

    const val MSG_REQUEST_START = 1
    const val MSG_RELEASE = 2
    const val MSG_GET_STATE = 3
    const val MSG_STATE = 100

    const val KEY_STATE = "state"
    const val KEY_EXTERNAL_SESSION = "external_session"
    const val KEY_HOLDS_REQUEST = "holds_request"
    const val KEY_USER_STOPPED = "user_stopped"
    const val KEY_ERROR = "error"

    const val ERROR_SERVICE_UNAVAILABLE = "librepods_service_unavailable"
    const val ERROR_SESSION_EXPIRED = "session_expired"
}

/**
 * Process-wide glue between LibrePodsService (which owns the devices) and the bound
 * [HrmControlService] / the Heart Rate screen. The service attaches itself in onCreate.
 */
object ExternalHrm {
    @Volatile
    private var provider: (() -> Iterable<Device<*, *, *>>)? = null

    val coordinator = HrmSessionCoordinator(targetProvider = { currentTarget() })

    val isAttached: Boolean get() = provider != null

    fun attach(devices: () -> Iterable<Device<*, *, *>>) {
        provider = devices
    }

    fun detach() {
        provider = null
    }

    private fun currentTarget(): HrmTarget? =
        provider?.invoke()
            ?.filterIsInstance<AppleDevice>()
            ?.firstOrNull {
                it.connectionState.value == ConnectionState.CONNECTED &&
                    AirPodsSpecs.getSpec(it.metadata.value.model).baseCapabilities
                        .contains(BaseCapability.HRM)
            }
            ?.let(::AppleHrmTarget)

    private class AppleHrmTarget(private val device: AppleDevice) : HrmTarget {
        override val isConnected get() = device.connectionState.value == ConnectionState.CONNECTED
        override val hrmState get() = device.state.value.hrmState
        override val alertEnabled get() = device.settings.value.hrmAlertEnabled
        override fun startHr() = device.startHr()
        override fun stopHr() = device.stopHr()
    }
}
