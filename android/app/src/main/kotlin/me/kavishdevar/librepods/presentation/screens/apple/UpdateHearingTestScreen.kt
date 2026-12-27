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

package me.kavishdevar.librepods.presentation.screens.apple

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.core.bluetooth.att.Audiogram
import me.kavishdevar.librepods.data.app.Design
import me.kavishdevar.librepods.data.app.DesignSystem
import me.kavishdevar.librepods.presentation.components.primitives.StyledButton
import me.kavishdevar.librepods.presentation.components.primitives.StyledScaffold
import me.kavishdevar.librepods.presentation.design.LibrePodsTheme
import me.kavishdevar.librepods.presentation.viewmodel.AppleViewModel

@Composable
fun UpdateHearingTestRoute(
    viewModel: AppleViewModel,
    navigateBack: (() -> Unit)?
) {
    key(viewModel) {
        UpdateHearingTestScreen(navigateBack, viewModel::readAudiogram, viewModel::saveAudiogram)
    }
}

private fun Float.displayValue() = if (this == toInt().toFloat()) toInt().toString() else toString()

@Composable
private fun UpdateHearingTestScreen(
    navigateBack: (() -> Unit)?,
    read: suspend () -> List<Float>?,
    save: suspend (List<Float>) -> List<Float>?
) {
    // Keep partial input local to this screen. Device events must not submit or replace it.
    var fields by remember { mutableStateOf(List(16) { "" }) }
    var readback by remember { mutableStateOf<List<Float>?>(null) }
    var message by remember { mutableStateOf<Int?>(null) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val values = fields.map(Audiogram::parse)
    val ears = listOf(stringResource(R.string.left), stringResource(R.string.right))

    fun submit(write: Boolean) {
        if (busy || (write && null in values)) return
        busy = true
        readback = null
        message = null
        scope.launch {
            try {
                val actual = if (write) save(values.requireNoNulls()) else read()
                if (actual == null) {
                    message = if (write) R.string.chart_interrupted else R.string.chart_compare_failed
                    return@launch
                }
                readback = actual
                if (!write && fields.all { it.isBlank() }) {
                    fields = actual.map { it.displayValue() }
                    return@launch
                }
                message = when {
                    actual == values -> R.string.chart_verified
                    write -> R.string.chart_mismatch
                    else -> R.string.chart_compare_difference
                }
            } finally {
                busy = false
            }
        }
    }

    StyledScaffold(
        title = stringResource(R.string.update_hearing_test),
        navigateBack = navigateBack
    ) { topPadding, bottomPadding ->
        Column(
            modifier = Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Spacer(Modifier.height(topPadding))
            Text(
                text = stringResource(R.string.hearing_test_value_instruction),
                style = MaterialTheme.typography.labelMedium,
                textAlign = TextAlign.Center
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Spacer(Modifier.width(60.dp))
                for (ear in ears) Text(ear, Modifier.weight(1f), textAlign = TextAlign.Center,
                    style = MaterialTheme.typography.labelMediumEmphasized)
            }
            val frequencies = listOf("250Hz", "500Hz", "1kHz", "2kHz", "3kHz", "4kHz", "6kHz", "8kHz")
            frequencies.forEachIndexed { band, frequency ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(frequency, Modifier.width(60.dp).align(Alignment.CenterVertically),
                        textAlign = TextAlign.End, style = MaterialTheme.typography.labelSmall)
                    ears.forEachIndexed { side, ear ->
                        val slot = band + side * 8
                        val different = readback?.get(slot)?.takeIf { it != values[slot] }
                        Column(Modifier.weight(1f)) {
                            OutlinedTextField(
                                value = fields[slot],
                                onValueChange = { text ->
                                    fields = fields.toMutableList().apply { set(slot, text) }
                                    message = null
                                    readback = null
                                },
                                singleLine = true,
                                enabled = !busy,
                                isError = different != null || (fields[slot].isNotBlank() && values[slot] == null),
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                                textStyle = MaterialTheme.typography.labelSmall,
                                modifier = Modifier.fillMaxWidth().semantics {
                                    contentDescription = "$ear $frequency"
                                }
                            )
                            if (different != null) Text(
                                stringResource(R.string.chart_read_value, different.displayValue()),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.error
                            )
                        }
                    }
                }
            }
            if (fields.indices.any { fields[it].isNotBlank() && values[it] == null })
                Text(stringResource(R.string.chart_invalid), color = MaterialTheme.colorScheme.error)
            StyledButton(onClick = { submit(false) }, modifier = Modifier.fillMaxWidth(), enabled = !busy) {
                Text(stringResource(R.string.chart_read_only))
            }
            StyledButton(onClick = { submit(true) }, modifier = Modifier.fillMaxWidth(),
                enabled = !busy && null !in values) {
                Text(stringResource(R.string.chart_write_verify))
            }
            val result = if (busy) R.string.chart_checking else message
            if (result != null) Text(
                stringResource(result),
                color = if (busy || result == R.string.chart_verified) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.error,
                textAlign = TextAlign.Center
            )
            Spacer(Modifier.height(bottomPadding))
        }
    }
}

@Preview(name = "Apple")
@Composable
fun UpdateHearingTestScreenPreviewApple() {
    LibrePodsTheme(
        design = Design(
            system = DesignSystem.Apple
        )
    ) {
        UpdateHearingTestScreen(navigateBack = null, read = { null }, save = { null })
    }
}

@Preview(name = "Material")
@Composable
fun UpdateHearingTestScreenPreviewMaterial() {
    LibrePodsTheme(
        design = Design(
            system = DesignSystem.Material
        )
    ) {
        UpdateHearingTestScreen(navigateBack = null, read = { null }, save = { null })
    }
}
