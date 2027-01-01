package me.kavishdevar.librepods

import me.kavishdevar.librepods.core.devices.ComponentStatus
import me.kavishdevar.librepods.core.devices.DeviceComponent
import me.kavishdevar.librepods.core.devices.DeviceComponentState

internal object AlertPolicy {
    fun canAlert(buds: Set<DeviceComponentState>, owns: Boolean, manual: Long, now: Long) =
        owns && (manual == 0L || now - manual >= 10_000) &&
            buds.any { it.status == ComponentStatus.OUT_OF_EAR } &&
            buds.none { it.status == ComponentStatus.IN_EAR }

    fun stillAway(lostAt: Long, lastSeen: Long, connected: Boolean, enabled: Boolean) =
        enabled && !connected && lastSeen < lostAt
}
