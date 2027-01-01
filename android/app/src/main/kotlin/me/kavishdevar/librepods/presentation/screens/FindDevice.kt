package me.kavishdevar.librepods.presentation.screens

import android.os.SystemClock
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
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.core.devices.AppleDevice
import me.kavishdevar.librepods.core.devices.ConnectionState

@Composable
internal fun FindDevice(device: AppleDevice, dismiss: () -> Unit) {
    val signal by device.nearbySignal.collectAsStateWithLifecycle()
    val connection by device.connectionState.collectAsStateWithLifecycle()
    var now by remember(signal) { mutableLongStateOf(SystemClock.elapsedRealtimeNanos()) }
    LaunchedEffect(signal) {
        val sample = signal ?: return@LaunchedEffect
        if (sample.isFresh(now)) {
            delay(6001 - (now - sample.time) / 1_000_000L)
            now = SystemClock.elapsedRealtimeNanos()
        }
    }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(device.metadata.value.name) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                BudSignal(device, connection == ConnectionState.CONNECTED, signal?.takeIf { it.isFresh(now) })
                Text(stringResource(R.string.signal_hint))
                FinderControls(device)
            }
        },
        confirmButton = { TextButton(onClick = dismiss) { Text(stringResource(android.R.string.ok)) } }
    )
}
