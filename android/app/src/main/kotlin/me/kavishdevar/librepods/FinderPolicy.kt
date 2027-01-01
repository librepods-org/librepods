package me.kavishdevar.librepods

import me.kavishdevar.librepods.core.devices.ComponentStatus
import me.kavishdevar.librepods.core.devices.DeviceComponent
import me.kavishdevar.librepods.core.devices.DeviceComponentState

internal object FinderPolicy {
    fun canPlay(buds: Set<DeviceComponentState>, report: Long, now: Long) =
        report > 0 && now - report in 0..30_000 && buds.size == 2 &&
            buds.all { it.status == ComponentStatus.OUT_OF_EAR } &&
            buds.any { it.component == DeviceComponent.LEFT } &&
            buds.any { it.component == DeviceComponent.RIGHT }

    fun canReleaseCue(buds: Set<DeviceComponentState>, owns: Boolean, sameSession: Boolean) =
        owns && sameSession && buds.none { it.status == ComponentStatus.IN_EAR }

}
