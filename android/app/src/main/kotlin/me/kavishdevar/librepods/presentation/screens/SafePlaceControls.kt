package me.kavishdevar.librepods.presentation.screens

import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.core.bluetooth.MacAddress
import me.kavishdevar.librepods.services.SafePlaces
import org.json.JSONObject

@Composable
internal fun SafePlaceControls(mac: MacAddress, point: JSONObject?) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var saved by remember(mac) { mutableStateOf<Set<String>?>(null) }
    var muted by remember(mac) { mutableStateOf(SafePlaces.muted(mac)) }
    var error by remember(mac) { mutableStateOf(false) }
    LaunchedEffect(mac) { saved = SafePlaces.slots(context, mac) }
    LaunchedEffect(muted) {
        while (muted) {
            delay(10_000)
            muted = SafePlaces.muted(mac)
        }
    }
    TextButton(onClick = {
        muted = !muted
        SafePlaces.snooze(mac, muted)
    }) { Text(stringResource(if (muted) R.string.zone_resume else R.string.zone_mute)) }
    var expanded by remember(mac) { mutableStateOf(false) }
    TextButton(onClick = { expanded = !expanded }) { Text(stringResource(R.string.zone_title)) }
    if (!expanded) return
    Text(stringResource(R.string.zone_hint))
    if (point != null && point.optInt("wifi", -1) >= 0) Text(stringResource(R.string.zone_wifi))
    if (error) Text(stringResource(R.string.zone_error))
    for ((slot, label) in listOf("home" to R.string.zone_home, "work" to R.string.zone_work)) {
        val remove = saved?.contains(slot) == true
        TextButton(enabled = saved != null && (remove || point?.optInt("accuracy") in 1..50), onClick = {
            scope.launch {
                error = runCatching {
                    SafePlaces.change(context, mac, slot, if (remove) null else point)
                    saved = SafePlaces.slots(context, mac)
                }.isFailure
            }
        }) { Text(stringResource(if (remove) R.string.zone_remove else R.string.zone_add, stringResource(label))) }
    }
}
