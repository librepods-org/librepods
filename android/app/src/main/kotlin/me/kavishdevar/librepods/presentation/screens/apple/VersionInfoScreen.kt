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

import me.kavishdevar.librepods.presentation.components.primitives.StyledListItemOrientation
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.presentation.components.primitives.StyledList
import me.kavishdevar.librepods.presentation.components.primitives.styledListItem
import me.kavishdevar.librepods.presentation.components.primitives.StyledScaffold
import me.kavishdevar.librepods.presentation.viewmodel.AppleViewModel

@Composable
fun VersionScreen(
    viewModel: AppleViewModel,
    navigateBack: (() -> Unit)?
) {
    val uiState by viewModel.uiState.collectAsState()

    val context = LocalContext.current
    val metadata = uiState.metadata

    StyledScaffold(
        title = stringResource(R.string.version),
        navigateBack = navigateBack
    ) { topPadding, bottomPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
        ) {
            Spacer(modifier = Modifier.height(topPadding))
            StyledList {
                styledListItem(
                    contentText = stringResource(R.string.version) + " 1",
                    supportingText = metadata.version1,
                    enabled = false
                )

                styledListItem(
                    contentText = stringResource(R.string.version) + " 2",
                    supportingText = metadata.version2,
                    enabled = false
                )

                styledListItem(
                    contentText = stringResource(R.string.version) + " 3",
                    supportingText = metadata.firmwareBuild?.let { "$it (${metadata.version3})" } ?: metadata.version3,
                    enabled = false
                )
                styledListItem(
                    contentText = stringResource(R.string.open_apple_versions),
                    onClick = {
                        val page = Intent(Intent.ACTION_VIEW, Uri.parse("https://support.apple.com/106340"))
                        try {
                            context.startActivity(page)
                        } catch (_: android.content.ActivityNotFoundException) {
                            android.widget.Toast.makeText(context, page.dataString, android.widget.Toast.LENGTH_LONG).show()
                        }
                    }
                )
            }
            val targets = FirmwareCatalog.targets(metadata.modelNumber)
            if (targets.isNotEmpty()) {
                var busy by remember(targets) { mutableStateOf(false) }
                var results by remember(targets) { mutableStateOf<List<String?>?>(null) }
                val scope = rememberCoroutineScope()
                val installed = metadata.firmwareBuild?.takeIf { it.isNotBlank() }
                val message = when {
                    busy -> stringResource(R.string.catalog_checking)
                    results == null -> stringResource(R.string.catalog_hint)
                    else -> buildString {
                        targets.forEachIndexed { index, id ->
                            if (index > 0) append("\n")
                            val build = results?.getOrNull(index)
                            append(stringResource(if (index == 0) R.string.bud_catalog else R.string.case_catalog, id))
                            append(" · ")
                            append(when {
                                build == null -> stringResource(R.string.catalog_missing)
                                index != 0 || installed == null -> stringResource(R.string.catalog_only, build)
                                build == installed -> stringResource(R.string.catalog_same, build)
                                else -> stringResource(R.string.catalog_other, installed, build)
                            })
                        }
                    }
                }
                Spacer(Modifier.height(16.dp))
                StyledList {
                    styledListItem(
                        contentText = stringResource(R.string.online_catalog),
                        orientation = StyledListItemOrientation.Vertical,
                        supportingText = message,
                        enabled = !busy,
                        onClick = {
                            busy = true
                            scope.launch {
                                try {
                                    results = targets.map { id ->
                                        withContext(Dispatchers.IO) { runCatching { FirmwareCatalog.check(id) }.getOrNull() }
                                    }
                                } finally { busy = false }
                            }
                        }
                    )
                }
            }
            Spacer(modifier = Modifier.height(bottomPadding))
        }
    }
}
