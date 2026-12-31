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
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.kavishdevar.librepods.data.app.DesignSystem
import me.kavishdevar.librepods.findmy.FindMyAccountManager
import me.kavishdevar.librepods.findmy.FindMyAccountSummary
import me.kavishdevar.librepods.presentation.components.primitives.MaterialButtonStyle
import me.kavishdevar.librepods.presentation.components.primitives.StyledButton
import me.kavishdevar.librepods.presentation.components.primitives.StyledIconButton
import me.kavishdevar.librepods.presentation.components.primitives.StyledList
import me.kavishdevar.librepods.presentation.components.primitives.StyledListItemOrientation
import me.kavishdevar.librepods.presentation.components.primitives.styledListItem
import me.kavishdevar.librepods.presentation.design.LocalDesign
import me.kavishdevar.librepods.presentation.icons.LocalIcons

/**
 * Dedicated Sign-Out screen for Find My in the normal LibrePods app
 * (supports both Material 3 and Liquid Glass).
 */
@Composable
fun FindMySignOutScreen(
    onBack: () -> Unit,
    onSignedOut: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val backdrop = rememberLayerBackdrop()
    val isGlass = LocalDesign.current.system == DesignSystem.Apple

    var summary by remember { mutableStateOf<FindMyAccountSummary?>(null) }
    var signingOut by remember { mutableStateOf(false) }

    LaunchedEffect(context) {
        summary = withContext(Dispatchers.IO) { FindMyAccountManager.readSummary(context) }
    }

    BackHandler(enabled = !signingOut) { onBack() }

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
                onClick = { if (!signingOut) onBack() }
            ) {
                Icon(
                    imageVector = LocalIcons.current.ArrowBack,
                    contentDescription = "Back"
                )
            }
            Text(
                text = "Sign Out of iCloud",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onBackground
            )
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            val s = summary
            StyledList(
                title = "Stored Find My Data",
                surfaceColor = if (isGlass) Color.Transparent else MaterialTheme.colorScheme.surfaceContainerHigh
            ) {
                styledListItem(
                    contentText = "BeaconStore Keys",
                    supportingText = when {
                        s == null -> "Checking…"
                        s.recordCount == 0 -> "No keys stored"
                        else -> "${s.recordCount} key record(s) stored (${s.recordNames.joinToString(", ")})"
                    },
                    orientation = StyledListItemOrientation.Vertical
                )
                styledListItem(
                    contentText = "iCloud Session",
                    supportingText = when {
                        s == null -> "Checking…"
                        s.hasAccountToken -> "Signed in (encrypted token stored)"
                        else -> "No active iCloud token"
                    },
                    orientation = StyledListItemOrientation.Vertical
                )
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(18.dp))
                    .background(
                        if (isGlass) MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.55f)
                        else MaterialTheme.colorScheme.surfaceContainerHigh
                    )
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = "What happens when you sign out?",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = "• Your iCloud Find My session and encrypted account token will be removed.\n" +
                        "• All stored Find My BeaconStore keys, cached locations, and derived BLE/LTK caches will be forgotten.\n" +
                        "• Background Find My auto-refresh will be turned off.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "You can sign back in anytime with your Apple Account and device passcode to recover your Find My keys from iCloud.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            StyledButton(
                onClick = {
                    if (signingOut) return@StyledButton
                    signingOut = true
                    scope.launch {
                        FindMyAccountManager.signOutAndForgetKeys(context)
                        signingOut = false
                        onSignedOut()
                    }
                },
                enabled = !signingOut,
                backdrop = backdrop,
                surfaceColor = MaterialTheme.colorScheme.error,
                materialButtonStyle = MaterialButtonStyle.Filled,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = if (signingOut) "Signing Out…" else "Sign Out & Forget Keys",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onError,
                    textAlign = TextAlign.Center
                )
            }

            StyledButton(
                onClick = { if (!signingOut) onBack() },
                enabled = !signingOut,
                backdrop = backdrop,
                materialButtonStyle = MaterialButtonStyle.Tonal,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = "Cancel",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Medium,
                    textAlign = TextAlign.Center
                )
            }

            Spacer(modifier = Modifier.height(12.dp))
        }
    }
}
