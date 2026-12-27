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

@file:OptIn(ExperimentalEncodingApi::class)

package me.kavishdevar.librepods.presentation.components.apple

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.presentation.components.primitives.StyledList
import me.kavishdevar.librepods.presentation.components.primitives.styledListItem
import me.kavishdevar.librepods.presentation.components.primitives.styledToggle
import kotlin.io.encoding.ExperimentalEncodingApi

@Composable
fun AudioSettings(
    adaptiveVolumeCapability: Boolean,
    conversationAwarenessCapability: Boolean,
    loudSoundReductionCapability: Boolean,
    customEqCapability: Boolean,

    adaptiveVolumeChecked: Boolean,
    onAdaptiveVolumeCheckedChange: (Boolean) -> Unit,

    conversationAwarenessChecked: Boolean,
    onConversationAwarenessCheckedChange: (Boolean) -> Unit,

    loudSoundReductionChecked: Boolean,
    onLoudSoundReductionCheckedChange: (Boolean) -> Unit,

    navigateToEqualizer: () -> Unit,
    navigateToMediaAssist: (() -> Unit)?,

    vendorIdHook: Boolean,
    isPremium: Boolean
) {
    if (adaptiveVolumeCapability || conversationAwarenessCapability || loudSoundReductionCapability || navigateToMediaAssist != null) {
        StyledList(title = stringResource(R.string.audio)) {
            if (adaptiveVolumeCapability) {
                styledToggle(
                    label = stringResource(R.string.personalized_volume),
                    description = stringResource(R.string.personalized_volume_description),
                    checked = adaptiveVolumeChecked,
                    onCheckedChange = onAdaptiveVolumeCheckedChange,
                    enabled = isPremium,
                )
            }

            if (conversationAwarenessCapability) {
                styledToggle(
                    label = stringResource(R.string.conversation_awareness),
                    description = stringResource(R.string.conversation_awareness_description),
                    checked = conversationAwarenessChecked,
                    onCheckedChange = onConversationAwarenessCheckedChange,
                    enabled = isPremium,
                )
            }

            if (loudSoundReductionCapability && vendorIdHook) {
                styledToggle(
                    label = stringResource(R.string.loud_sound_reduction),
                    description = stringResource(R.string.loud_sound_reduction_description),
                    checked = loudSoundReductionChecked,
                    onCheckedChange = onLoudSoundReductionCheckedChange,
                    enabled = isPremium,
                )
            }

            if (navigateToMediaAssist != null) {
                styledListItem(
                    contentText = stringResource(R.string.media_assist),
                    onClick = navigateToMediaAssist
                )
            }

            if (customEqCapability) {
                styledListItem(
                    contentText = stringResource(R.string.equalizer),
                    onClick = navigateToEqualizer,
                )
            }
        }
    }
}
