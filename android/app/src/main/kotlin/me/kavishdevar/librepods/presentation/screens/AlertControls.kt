package me.kavishdevar.librepods.presentation.screens

import android.app.NotificationManager
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.core.devices.AppleDevice
import me.kavishdevar.librepods.services.SeparationAlerts

@Composable
internal fun AlertControls(device: AppleDevice, point: org.json.JSONObject?) = key(device) {
    val context = LocalContext.current
    val mac = device.macAddress
    var alert by remember { mutableStateOf(SeparationAlerts.enabled(context, mac)) }
    val notifications = context.getSystemService(NotificationManager::class.java)
    var blocked by remember { mutableStateOf(false) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(R.string.find_alert), Modifier.weight(1f))
        Switch(checked = alert, onCheckedChange = { enabled ->
            blocked = enabled && (!notifications.areNotificationsEnabled() ||
                notifications.getNotificationChannel(SeparationAlerts.CHANNEL)?.importance == NotificationManager.IMPORTANCE_NONE)
            if (!blocked) {
                SeparationAlerts.setEnabled(context, mac, enabled)
                alert = enabled
            }
        })
    }
    Text(stringResource(if (blocked) R.string.find_notify_off else R.string.find_alert_hint))
    if (alert) SafePlaceControls(mac, point)

}
