package me.kavishdevar.librepods.presentation.screens.apple

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.core.bluetooth.aacp.types.ControlCommandIdentifier
import me.kavishdevar.librepods.presentation.components.primitives.StyledList
import me.kavishdevar.librepods.presentation.components.primitives.StyledScaffold
import me.kavishdevar.librepods.presentation.components.primitives.StyledToggle
import me.kavishdevar.librepods.services.HiResMicManager
import me.kavishdevar.librepods.presentation.components.primitives.styledListItem
import me.kavishdevar.librepods.presentation.viewmodel.AppleViewModel

@Composable
fun MicrophoneSettingsRoute(
    viewModel: AppleViewModel,
    navigateBack: (() -> Unit)?
) {
    val uiState by viewModel.uiState.collectAsState()

    val state = uiState.state

    val id = ControlCommandIdentifier.MIC_MODE

    // Research toggle: HiResMicManager listens to this pref and arms/disarms right away.
    val prefs = LocalContext.current.getSharedPreferences(HiResMicManager.PREFS, android.content.Context.MODE_PRIVATE)
    var hiResMic by remember { mutableStateOf(prefs.getBoolean(HiResMicManager.KEY_ENABLED, false)) }
    var onlyBtApps by remember { mutableStateOf(prefs.getBoolean(HiResMicManager.KEY_ONLY_BT_APPS, true)) }

    MicrophoneSettingsScreen(
        hiResMic = hiResMic,
        onHiResMicChanged = {
            hiResMic = it
            prefs.edit().putBoolean(HiResMicManager.KEY_ENABLED, it).apply()
        },
        onlyBtApps = onlyBtApps,
        onOnlyBtAppsChanged = {
            onlyBtApps = it
            prefs.edit().putBoolean(HiResMicManager.KEY_ONLY_BT_APPS, it).apply()
        },
        navigateBack = navigateBack,
        selectedMode = state.controlStates[id]?.getOrNull(0)?.toInt() ?: 0,
        onMicrophoneSettingsChanged = {
            viewModel.setControlCommand(id, it)
        }
    )
}

@Composable
fun MicrophoneSettingsScreen(
    navigateBack: (() -> Unit)?,
    selectedMode: Int,
    onMicrophoneSettingsChanged: (Int) -> Unit,
    hiResMic: Boolean = false,
    onHiResMicChanged: (Boolean) -> Unit = {},
    onlyBtApps: Boolean = true,
    onOnlyBtAppsChanged: (Boolean) -> Unit = {}
) {
    val scrollState = rememberScrollState()

    StyledScaffold(
        title = stringResource(R.string.microphone),
        navigateBack = navigateBack
    ) { topPadding, bottomPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(scrollState)
                .padding(top = 8.dp)
                .padding(horizontal = 16.dp)
        ) {
            Spacer(modifier = Modifier.height(topPadding))

            StyledList {
                styledListItem(
                    contentText = stringResource(R.string.microphone_automatic),
                    selected = selectedMode == 0,
                    onClick = { onMicrophoneSettingsChanged(0) }
                )

                styledListItem(
                    contentText = stringResource(R.string.microphone_always_right),
                    selected = selectedMode == 1,
                    onClick = { onMicrophoneSettingsChanged(1) }
                )

                styledListItem(
                    contentText = stringResource(R.string.microphone_always_left),
                    selected = selectedMode == 2,
                    onClick = { onMicrophoneSettingsChanged(2) }
                )
            }

            Spacer(modifier = Modifier.height(16.dp))

            StyledToggle(
                title = "Research",
                label = "Hi-res mic (test)",
                description = "Apps that record get the AirPods' high-quality mic instead of the phone's. " +
                    "Off: apps use the phone mic.",
                checked = hiResMic,
                onCheckedChange = onHiResMicChanged
            )

            StyledToggle(
                label = "Only apps that ask for the Bluetooth mic",
                description = "On: assistants like Gemini get the hi-res mic instead of call mode, and apps like the " +
                    "Camera keep the phone mic. Off: every recording app gets the hi-res mic.",
                checked = onlyBtApps,
                enabled = hiResMic,
                onCheckedChange = onOnlyBtAppsChanged
            )

            Spacer(modifier = Modifier.height(bottomPadding))
        }
    }
}
