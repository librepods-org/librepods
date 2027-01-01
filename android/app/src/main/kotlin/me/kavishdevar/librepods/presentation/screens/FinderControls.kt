package me.kavishdevar.librepods.presentation.screens

import androidx.compose.foundation.layout.Row
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.CancellationException
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.audio.BudCue
import me.kavishdevar.librepods.core.devices.AppleDevice

@Composable
internal fun FinderControls(device: AppleDevice) = key(device) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current

    var percent by remember { mutableIntStateOf(60) }
    var side by remember { mutableStateOf<CueSide?>(null) }
    var playing by remember { mutableStateOf(false) }
    var message by remember { mutableIntStateOf(R.string.find_cue_hint) }
    LaunchedEffect(playing, owner) {
        if (!playing) return@LaunchedEffect
        val selected = side ?: return@LaunchedEffect
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            try {
                message = BudCue(context, device).play(selected == CueSide.LEFT, percent) ?: R.string.cue_finished
            } catch (cancelled: CancellationException) {
                message = R.string.find_cue_hint
                throw cancelled
            } catch (_: RuntimeException) {
                message = R.string.find_blocked
            } finally {
                side = null
                playing = false
            }
        }
    }
    if (playing) {
        TextButton(onClick = { playing = false; side = null }) { Text(stringResource(R.string.cue_stop)) }
    } else {
        Text(stringResource(message))
        Row {
            for (value in listOf(60, 80, 100)) {
                FilterChip(selected = percent == value, onClick = { percent = value },
                    label = { Text("$value%") })
            }
        }
        Row {
            TextButton(onClick = { side = CueSide.LEFT }) { Text(stringResource(R.string.find_left)) }
            TextButton(onClick = { side = CueSide.RIGHT }) { Text(stringResource(R.string.find_right)) }
        }
        side?.let {
            AlertDialog(
                onDismissRequest = { side = null },
                title = { Text(stringResource(if (it == CueSide.LEFT) R.string.find_left else R.string.find_right)) },
                text = { Text(stringResource(R.string.find_ready, percent)) },
                confirmButton = { TextButton(onClick = { playing = true }) { Text(stringResource(R.string.find_check)) } },
                dismissButton = { TextButton(onClick = { side = null }) { Text(stringResource(R.string.cancel)) } }
            )
        }
    }
}

private enum class CueSide { LEFT, RIGHT }
