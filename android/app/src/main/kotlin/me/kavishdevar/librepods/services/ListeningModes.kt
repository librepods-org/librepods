package me.kavishdevar.librepods.services

import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.core.bluetooth.MacAddress
import me.kavishdevar.librepods.core.bluetooth.aacp.types.ControlCommandIdentifier
import me.kavishdevar.librepods.core.devices.AirPodsModel
import me.kavishdevar.librepods.core.devices.AirPodsSpecs
import me.kavishdevar.librepods.core.devices.AppleDevice
import me.kavishdevar.librepods.core.devices.BaseCapability
import me.kavishdevar.librepods.core.devices.ConnectionState
import me.kavishdevar.librepods.core.devices.NoiseControlMode

internal data class ListeningModes(
    val address: MacAddress,
    val name: String,
    val current: Int?,
    val allowOff: Boolean,
    val adaptive: Boolean
) {
    val available = buildList {
        if (allowOff) add(NoiseControlMode.OFF.ordinal + 1)
        add(NoiseControlMode.TRANSPARENCY.ordinal + 1)
        if (adaptive) add(NoiseControlMode.ADAPTIVE.ordinal + 1)
        add(NoiseControlMode.NOISE_CANCELLATION.ordinal + 1)
    }

    fun next(): Int = available[(available.indexOf(current) + 1) % available.size]
}

internal fun AppleDevice.listeningModes(): ListeningModes? {
    if (connectionState.value != ConnectionState.CONNECTED) return null
    val info = metadata.value
    val capabilities = AirPodsSpecs.getSpec(info.model).baseCapabilities
    if (BaseCapability.LISTENING_MODE !in capabilities) return null
    val controls = state.value.controlStates
    return ListeningModes(
        macAddress,
        info.name,
        controls[ControlCommandIdentifier.LISTENING_MODE]?.firstOrNull()?.toInt(),
        controls[ControlCommandIdentifier.ALLOW_OFF_OPTION]?.firstOrNull()?.toInt() == 1,
        info.model != AirPodsModel.UNKNOWN && BaseCapability.ADAPTIVE_AUDIO in capabilities
    )
}

internal fun listeningModeResources(mode: Int?) = when (mode) {
    1 -> R.string.off to R.drawable.ic_noise_cancellation
    2 -> R.string.noise_cancellation to R.drawable.ic_noise_cancellation
    3 -> R.string.transparency to R.drawable.ic_transparency
    4 -> R.string.adaptive to R.drawable.ic_adaptive
    else -> R.string.listening_mode to R.drawable.ic_airpods
}
