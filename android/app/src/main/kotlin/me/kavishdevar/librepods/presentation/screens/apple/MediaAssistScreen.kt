// SPDX-License-Identifier: GPL-3.0-or-later
package me.kavishdevar.librepods.presentation.screens.apple

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.core.bluetooth.att.readHearingThresholds
import me.kavishdevar.librepods.core.devices.AppleDevice
import me.kavishdevar.librepods.data.xposed.XposedRemotePrefProvider
import me.kavishdevar.librepods.media.MediaAssist
import me.kavishdevar.librepods.media.MediaCurve
import me.kavishdevar.librepods.media.MediaStatus
import me.kavishdevar.librepods.presentation.components.primitives.StyledButton
import me.kavishdevar.librepods.presentation.components.primitives.StyledList
import me.kavishdevar.librepods.presentation.components.primitives.StyledScaffold
import me.kavishdevar.librepods.presentation.components.primitives.styledToggle
import kotlin.math.abs
import kotlin.math.roundToInt

@Composable
internal fun MediaAssistScreen(device: AppleDevice, controller: MediaAssist, navigateBack: (() -> Unit)?) {
    val address = device.macAddress.value
    val profiles by controller.state.collectAsState()
    val state = profiles[address] ?: return
    val curve = state.curve
    val scope = rememberCoroutineScope()
    var reading by remember(device) { mutableStateOf(false) }
    var readFailed by remember(device) { mutableStateOf(false) }
    var confirmDelete by remember(device) { mutableStateOf(false) }
    val available = !reading && state.status != MediaStatus.STORE_FAILED
    val ears = listOf(stringResource(R.string.left), stringResource(R.string.right))
    val status = when {
        reading -> R.string.ma_loading
        readFailed -> R.string.ma_read_error
        else -> when (state.status) {
            MediaStatus.OFF -> if (state.saved) R.string.ma_disabled else null
            MediaStatus.WAITING -> R.string.ma_wait
            MediaStatus.WRONG_ROUTE -> R.string.ma_route
            MediaStatus.SUSPENDED -> R.string.ma_pause
            MediaStatus.ACTIVE -> R.string.ma_active
            MediaStatus.UNAVAILABLE -> R.string.ma_unavailable
            MediaStatus.STORE_FAILED -> R.string.ma_store_error
        }
    }

    StyledScaffold(title = stringResource(R.string.media_assist), navigateBack = navigateBack) { top, bottom ->
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Spacer(Modifier.height(top))
            val label = stringResource(R.string.ma_switch)
            val description = status?.let { stringResource(it) }
            StyledList {
                styledToggle(label = label, description = description, checked = curve.enabled,
                    enabled = available, onCheckedChange = { on ->
                        readFailed = false
                        controller.edit(address, immediate = true) { it.enable(on) }
                    })
            }
            if (!curve.enabled) {
                StyledButton(modifier = Modifier.fillMaxWidth(), enabled = available, onClick = {
                    if (reading) return@StyledButton
                    reading = true
                    scope.launch {
                        try {
                            val hook = XposedRemotePrefProvider.create().getBoolean("vendor_id_hook", false)
                            val thresholds = if (hook) device.readHearingThresholds() else null
                            val imported = thresholds?.let(curve::importThresholds)
                            readFailed = imported == null
                            if (imported != null) controller.edit(address, immediate = true) { imported }
                        } finally {
                            reading = false
                        }
                    }
                }) { Text(stringResource(R.string.ma_fetch)) }
            }
            if (curve.imported) {
                val strength = stringResource(R.string.ma_strength)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(strength, Modifier.weight(1f))
                    Text(stringResource(R.string.ma_db, curve.strength / 2f))
                }
                ToneSlider(strength, curve.strength, 0, MediaCurve.MAX_CUT, available) { steps ->
                    controller.edit(address) { it.setStrength(steps) }
                }
            }
            val balance = stringResource(R.string.ma_balance)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(balance, Modifier.weight(1f))
                val side = when {
                    curve.balance < 0 -> ears[0] + " "
                    curve.balance > 0 -> ears[1] + " "
                    else -> ""
                }
                Text(side + stringResource(R.string.ma_db, abs(curve.balance) / 2f))
            }
            ToneSlider(balance, curve.balance, -MediaCurve.MAX_BALANCE, MediaCurve.MAX_BALANCE,
                available) { steps -> controller.edit(address) { it.setBalance(steps) } }
            Text(stringResource(R.string.ma_balance_changes, deltaText(curve.changes(0)),
                deltaText(curve.changes(1))), style = MaterialTheme.typography.bodySmall)
            HorizontalDivider()
            Row(Modifier.fillMaxWidth()) {
                Spacer(Modifier.width(58.dp))
                for (ear in ears) Text(ear, Modifier.weight(1f), textAlign = TextAlign.Center)
            }
            for ((band, hz) in MediaCurve.centers.withIndex()) {
                val frequency = if (hz < 1000) "$hz Hz" else (hz / 1000).toString() + " kHz"
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(frequency, Modifier.width(58.dp), style = MaterialTheme.typography.labelMedium)
                    ears.forEachIndexed { side, ear ->
                        val slot = side * 8 + band
                        Column(Modifier.weight(1f).padding(horizontal = 4.dp),
                            horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(stringResource(R.string.ma_db, curve.level(slot) / 2f),
                                style = MaterialTheme.typography.labelMedium)
                            ToneSlider("$ear $frequency", curve.level(slot), -MediaCurve.MAX_CUT, 0,
                                available) { steps -> controller.edit(address) { it.setLevel(slot, steps) } }
                        }
                    }
                }
            }
            Text(stringResource(R.string.ma_local), style = MaterialTheme.typography.bodySmall)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                TextButton(onClick = { controller.edit(address, true) { it.reset() } },
                    enabled = available && curve.hasEdits) { Text(stringResource(R.string.ma_reset)) }
                TextButton(onClick = { confirmDelete = true },
                    enabled = !reading && (state.saved || state.status == MediaStatus.STORE_FAILED)) {
                    Text(stringResource(R.string.ma_delete), color = MaterialTheme.colorScheme.error)
                }
            }
            Spacer(Modifier.height(bottom))
        }
    }

    if (confirmDelete) AlertDialog(
        onDismissRequest = { confirmDelete = false },
        title = { Text(stringResource(R.string.ma_delete_confirm)) },
        confirmButton = {
            TextButton(onClick = {
                confirmDelete = false
                readFailed = false
                controller.delete(address)
            }) { Text(stringResource(R.string.ma_delete), color = MaterialTheme.colorScheme.error) }
        },
        dismissButton = {
            TextButton(onClick = { confirmDelete = false }) { Text(stringResource(android.R.string.cancel)) }
        }
    )
}

private fun deltaText(steps: IntRange): String {
    fun db(step: Int) = (if (step > 0) "+" else if (step < 0) "−" else "") +
        (kotlin.math.abs(step) / 2f).toString()
    return if (steps.first == steps.last) db(steps.first) else db(steps.first) + " ~ " + db(steps.last)
}

@Composable
private fun ToneSlider(label: String, value: Int, min: Int, max: Int, enabled: Boolean, change: (Int) -> Unit) {
    val state = remember(min, max) {
        SliderState(value.toFloat(), max - min - 1, min.toFloat()..max.toFloat())
    }
    var moving by remember { mutableStateOf(false) }
    LaunchedEffect(value) {
        if (!moving) state.value = value.toFloat()
    }
    Slider(
        state = state,
        enabled = enabled,
        onValueChange = { next ->
            moving = true
            val step = next.roundToInt().coerceIn(min, max)
            if (step != state.value.roundToInt()) change(step)
            state.value = step.toFloat()
        },
        onValueChangeFinished = { moving = false },
        modifier = Modifier.fillMaxWidth().semantics { contentDescription = label }
    )
}
