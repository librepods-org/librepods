package me.kavishdevar.librepods.presentation.screens

import android.Manifest
import android.content.Intent
import android.location.LocationManager
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.core.devices.AppleDevice
import me.kavishdevar.librepods.core.devices.ConnectionState
import me.kavishdevar.librepods.services.LastSeenService
import org.json.JSONObject
import java.text.DateFormat

@Composable
internal fun LastSeenDialog(device: AppleDevice, dismiss: () -> Unit) {
    val context = LocalContext.current
    val connection by device.connectionState.collectAsStateWithLifecycle()
    val active by LastSeenService.tracking.collectAsStateWithLifecycle()
    val revision by LastSeenService.updates.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var point by remember(device) { mutableStateOf<JSONObject?>(null) }
    val format = remember { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.MEDIUM) }
    val service = Intent(context, LastSeenService::class.java)
    fun unavailable() = Toast.makeText(context, R.string.position_unavailable, Toast.LENGTH_SHORT).show()
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (it.values.any { granted -> granted } && connection == ConnectionState.CONNECTED &&
            context.getSystemService(LocationManager::class.java).isLocationEnabled) {
            runCatching { context.startForegroundService(service.putExtra("address", device.macAddress.value)) }
                .onFailure { unavailable() }
        } else unavailable()
    }
    LaunchedEffect(device, revision) {
        point = LastSeenService.read(context, device.macAddress)
    }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(device.metadata.value.name) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                AlertControls(device, point)
                Text(stringResource(R.string.phone_position_hint))
                if (active == device.macAddress) {
                    TextButton(onClick = { context.stopService(service) }) { Text(stringResource(R.string.stop_local)) }
                } else {
                    TextButton(
                        enabled = active == null && connection == ConnectionState.CONNECTED,
                        onClick = {
                            permission.launch(arrayOf(Manifest.permission.ACCESS_COARSE_LOCATION,
                                Manifest.permission.ACCESS_FINE_LOCATION))
                        }
                    ) { Text(stringResource(R.string.save_phone_position)) }
                }
                point?.let { saved ->
                    val coords = "${saved.optDouble("lat")},${saved.optDouble("lon")}"
                    Text(stringResource(R.string.position_at, format.format(saved.optLong("time")),
                        saved.optInt("accuracy"), coords))
                    if (saved.has("end")) Text(stringResource(R.string.session_end, format.format(saved.optLong("end"))))
                    TextButton(onClick = {
                        val map = Intent(Intent.ACTION_VIEW, Uri.parse("geo:$coords?q=$coords"))
                        runCatching { context.startActivity(map) }.onFailure { unavailable() }
                    }) { Text(stringResource(R.string.send_position_map)) }
                    TextButton(enabled = active != device.macAddress, onClick = {
                        scope.launch { LastSeenService.clear(context, device.macAddress) }
                    }) { Text(stringResource(R.string.erase_point)) }
                } ?: Text(stringResource(R.string.no_local_point))
            }
        },
        confirmButton = { TextButton(onClick = dismiss) { Text(stringResource(android.R.string.ok)) } }
    )
}
