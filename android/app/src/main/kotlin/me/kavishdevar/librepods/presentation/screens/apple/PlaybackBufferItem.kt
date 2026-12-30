package me.kavishdevar.librepods.presentation.screens.apple

import android.widget.Toast
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.presentation.components.primitives.StyledListItem

@Composable
internal fun PlaybackBufferItem(request: (Int) -> Boolean) {
    var open by remember { mutableStateOf(false) }
    val title = stringResource(R.string.playback_buffer)
    StyledListItem(contentText = title, onClick = { open = true })
    if (!open) return

    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var sending by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = { open = false },
        title = { Text(title) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(stringResource(R.string.playback_buffer_hint))
                for (ms in listOf(150, 60, 30)) {
                    val label = when (ms) {
                        150 -> R.string.buffer_normal
                        60 -> R.string.buffer_balanced
                        else -> R.string.buffer_gaming
                    }
                    TextButton(enabled = !sending, onClick = {
                        sending = true
                        scope.launch {
                            val sent = withContext(Dispatchers.IO) { request(ms) }
                            sending = false
                            if (sent) open = false
                            else Toast.makeText(context, R.string.buffer_failed, Toast.LENGTH_LONG).show()
                        }
                    }) { Text(stringResource(label)) }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { open = false }) { Text(stringResource(android.R.string.cancel)) }
        }
    )
}
