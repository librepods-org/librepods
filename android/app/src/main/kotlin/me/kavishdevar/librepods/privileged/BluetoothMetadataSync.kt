package me.kavishdevar.librepods.privileged

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.RemoteException
import android.util.Log
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import me.kavishdevar.librepods.core.devices.AirPodsModel
import me.kavishdevar.librepods.core.devices.AirPodsSpecs
import me.kavishdevar.librepods.core.devices.AppleDevice
import me.kavishdevar.librepods.core.devices.Battery
import me.kavishdevar.librepods.core.devices.BatteryComponent
import me.kavishdevar.librepods.core.devices.BatteryStatus
import me.kavishdevar.librepods.core.devices.ConnectionState
import me.kavishdevar.librepods.core.devices.hasSameState
import me.kavishdevar.librepods.utils.BluetoothMetadata as Keys

internal suspend fun Context.syncBluetoothMetadata(device: AppleDevice) {
    combine(PrivilegedClient.service, device.connectionState) { service, state ->
        service.takeIf { state == ConnectionState.CONNECTED }
    }.distinctUntilChanged().collectLatest { service ->
        if (service == null) return@collectLatest

        // Re-send a snapshot after either side reconnects. A missing component is not a zero.
        val sent = mutableMapOf<Int, String>()
        val icons = device.metadata.map { it.model }.distinctUntilChanged().map { model ->
            try {
                iconMetadata(model)
            } catch (e: SecurityException) {
                Log.w("BluetoothMetadata", "Cannot share icons with Settings", e)
                emptyMap()
            }
        }
        val battery = device.state.map { it.battery }
            .distinctUntilChanged { a, b -> a === b || a.hasSameState(b) }
        combine(icons, battery) { images, readings -> images + batteryMetadata(readings) }
            .collect { values ->
                for ((key, value) in values) {
                    if (sent[key] == value) continue
                    try {
                        if (service.setMetadata(device.macAddress.value, key, value)) sent[key] = value
                    } catch (_: RemoteException) {
                        return@collect
                    } catch (e: RuntimeException) {
                        Log.w("BluetoothMetadata", "Cannot update key $key", e)
                        return@collect
                    }
                }
            }
    }
}

private fun Context.iconMetadata(model: AirPodsModel): Map<Int, String> = buildMap {
    if (model == AirPodsModel.UNKNOWN) return@buildMap
    val spec = AirPodsSpecs.getSpec(model)
    val uri = "content://$packageName.bluetooth/" + resources.getResourceEntryName(spec.primaryImageRes)
    put(Keys.METADATA_MAIN_ICON, uri)
    val untethered = uri.endsWith("_buds")
    if (untethered) {
        val prefix = uri.removeSuffix("_buds")
        put(Keys.METADATA_UNTETHERED_LEFT_ICON, "${prefix}_left")
        put(Keys.METADATA_UNTETHERED_RIGHT_ICON, "${prefix}_right")
        put(Keys.METADATA_UNTETHERED_CASE_ICON, "${prefix}_case")
    }
    // Settings takes a persistable read grant before decoding each image.
    for (image in values) {
        grantUriPermission("com.android.settings", Uri.parse(image),
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
    }
    if (untethered) put(Keys.METADATA_IS_UNTETHERED_HEADSET, "true")
}

internal fun batteryMetadata(batteries: Set<Battery>): Map<Int, String> = buildMap {
    for (battery in batteries) {
        if (battery.level !in 0..100 || battery.status == BatteryStatus.DISCONNECTED) continue
        val (level, charging) = when (battery.component) {
            BatteryComponent.LEFT -> Keys.METADATA_UNTETHERED_LEFT_BATTERY to Keys.METADATA_UNTETHERED_LEFT_CHARGING
            BatteryComponent.RIGHT -> Keys.METADATA_UNTETHERED_RIGHT_BATTERY to Keys.METADATA_UNTETHERED_RIGHT_CHARGING
            BatteryComponent.CASE -> Keys.METADATA_UNTETHERED_CASE_BATTERY to Keys.METADATA_UNTETHERED_CASE_CHARGING
            BatteryComponent.HEADSET -> Keys.METADATA_MAIN_BATTERY to Keys.METADATA_MAIN_CHARGING
        }
        put(level, battery.level.toString())
        when (battery.status) {
            BatteryStatus.CHARGING, BatteryStatus.OPTIMIZED_CHARGING -> put(charging, "true")
            BatteryStatus.NOT_CHARGING -> put(charging, "false")
            else -> Unit
        }
    }
}
