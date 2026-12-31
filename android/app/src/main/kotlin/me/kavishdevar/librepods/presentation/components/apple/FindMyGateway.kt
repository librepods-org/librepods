/*
    LibrePods - AirPods liberated from Apple’s ecosystem
    Copyright (C) 2025 LibrePods contributors

    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    any later version.

    This program is distributed in the hope that it will be useful,
    but WITHOUT ANY WARRANTY; without even the implied warranty of
    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
    GNU General Public License for more details.

    You should have received a copy of the GNU General Public License
    along with this program.  If not, see <https://www.gnu.org/licenses/>.
*/

package me.kavishdevar.librepods.presentation.components.apple

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import me.kavishdevar.librepods.debug.FindMyKeyVault
import me.kavishdevar.librepods.findmy.NearbyTargetKind
import me.kavishdevar.librepods.presentation.components.primitives.MaterialButtonStyle
import me.kavishdevar.librepods.presentation.components.primitives.StyledButton
import me.kavishdevar.librepods.presentation.components.primitives.StyledIconButton
import me.kavishdevar.librepods.presentation.icons.LocalIcons

/**
 * Entry point for Find My in the normal LibrePods app.
 * Shows the Find My map when BeaconStore keys are stored, or the iCloud Sign-In flow otherwise
 * (with direct access to local Bluetooth Nearby RSSI Finding without iCloud).
 */
@Composable
fun FindMyGateway(
    onClose: () -> Unit,
    initialFocus: FindMyFocusTarget? = null
) {
    // Sub-screens register their own handler, which takes precedence over this one.
    BackHandler(onBack = onClose)

    val context = LocalContext.current
    val keys = remember(context) { FindMyKeyVault(context) }

    var hasKeys by remember { mutableStateOf(keys.exists()) }
    var focusTarget by remember(initialFocus) { mutableStateOf(initialFocus) }
    var openNearbyWithoutIcloud by remember { mutableStateOf(false) }

    if (hasKeys || focusTarget != null) {
        FindMyMapScreen(
            onClose = onClose,
            onNeedsLogin = {
                focusTarget = null
                hasKeys = false
            },
            initialFocus = focusTarget
        )
        return
    }

    if (openNearbyWithoutIcloud) {
        FindMyNearbyScreen(
            initialTarget = NearbyTargetKind.CASE,
            onClose = { openNearbyWithoutIcloud = false }
        )
        return
    }

    val backdrop = rememberLayerBackdrop()
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            StyledIconButton(
                onClick = onClose
            ) {
                Icon(
                    imageVector = LocalIcons.current.ArrowBack,
                    contentDescription = "Back"
                )
            }
            Text(
                text = "Find My",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onBackground
            )
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = MaterialTheme.colorScheme.secondaryContainer,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = "Find Nearby without iCloud",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSecondaryContainer
                    )
                    Text(
                        text = "Locate your earbuds and open Charging Case using local Bluetooth signal strength (RSSI) and play Bud sounds without signing in to iCloud.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSecondaryContainer
                    )
                    StyledButton(
                        onClick = { openNearbyWithoutIcloud = true },
                        backdrop = backdrop,
                        materialButtonStyle = MaterialButtonStyle.Filled
                    ) {
                        Text("Open Find Nearby")
                    }
                }
            }

            FindMyLoginCard(
                backdrop = backdrop,
                onKeysRecovered = { hasKeys = true }
            )
        }
    }
}
