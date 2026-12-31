package me.kavishdevar.librepods.presentation.components.apple

import android.content.ClipData
import android.content.ClipboardManager
import android.widget.Toast
import android.annotation.SuppressLint
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import me.kavishdevar.librepods.core.findmy.FindMyKeyImport
import me.kavishdevar.librepods.debug.FindMyKeyVault
import me.kavishdevar.librepods.debug.OwnerKeepAliveTester
import me.kavishdevar.librepods.debug.CaseSoundController
import me.kavishdevar.librepods.presentation.components.primitives.MaterialButtonStyle
import me.kavishdevar.librepods.presentation.components.primitives.StyledButton
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.kavishdevar.librepods.core.findmy.BeaconKeyMaterial

@SuppressLint("MissingPermission")
@Composable
fun OwnerDebugCard(backdrop: Backdrop = rememberLayerBackdrop()) {
    val context = LocalContext.current
    val tester = remember(context) { OwnerKeepAliveTester(context) }
    val soundController = remember(context) { CaseSoundController(context, tester) }
    val logs by tester.logs.collectAsState()
    val soundBusy by soundController.busy.collectAsState()
    val soundStatus by soundController.status.collectAsState()
    val keyVault = remember(context) { FindMyKeyVault(context) }
    var materials by remember { mutableStateOf<List<BeaconKeyMaterial>>(emptyList()) }
    var selectedSlot by remember { mutableStateOf(OwnerKeepAliveTester.Slot.RANDOM) }
    val scroll = rememberScrollState()

    LaunchedEffect(keyVault) {
        materials = withContext(Dispatchers.IO) {
            keyVault.load()?.let(FindMyKeyImport::parse).orEmpty()
        }
    }

    DisposableEffect(Unit) {
        onDispose { soundController.close() }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(androidx.compose.foundation.shape.RoundedCornerShape(24.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text("Owner debug", style = MaterialTheme.typography.titleMedium)
        Text(
            text = "Tests the encrypted owner connection without the pairing control point. " +
                "Random uses the material#3 ratchet MAC; Public uses the fixed case address.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text("Owner slot", style = MaterialTheme.typography.titleSmall)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            StyledButton(
                onClick = { selectedSlot = OwnerKeepAliveTester.Slot.RANDOM },
                backdrop = backdrop,
                surfaceColor = if (selectedSlot == OwnerKeepAliveTester.Slot.RANDOM) {
                    MaterialTheme.colorScheme.primary
                } else Color.Unspecified,
                materialButtonStyle = if (selectedSlot == OwnerKeepAliveTester.Slot.RANDOM) {
                    MaterialButtonStyle.Filled
                } else MaterialButtonStyle.Outlined,
                modifier = Modifier.weight(1f)
            ) {
                Text("Random-Slot (Ratchet-MAC)", color = Color.Black, textAlign = TextAlign.Center)
            }
            StyledButton(
                onClick = { selectedSlot = OwnerKeepAliveTester.Slot.PUBLIC },
                backdrop = backdrop,
                surfaceColor = if (selectedSlot == OwnerKeepAliveTester.Slot.PUBLIC) {
                    MaterialTheme.colorScheme.primary
                } else Color.Unspecified,
                materialButtonStyle = if (selectedSlot == OwnerKeepAliveTester.Slot.PUBLIC) {
                    MaterialButtonStyle.Filled
                } else MaterialButtonStyle.Outlined,
                modifier = Modifier.weight(1f)
            ) {
                Text("Public-Slot\n78:79:84:2C:FD:25", textAlign = TextAlign.Center)
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            StyledButton(
                onClick = {
                    tester.setMaterials(materials)
                    tester.startKeepAlive(selectedSlot)
                },
                backdrop = backdrop,
                surfaceColor = MaterialTheme.colorScheme.primary,
                materialButtonStyle = MaterialButtonStyle.Filled,
                modifier = Modifier.weight(1f)
            ) {
                Text("Owner-Keep-Alive testen", color = Color.Black, textAlign = TextAlign.Center)
            }
            StyledButton(
                onClick = { soundController.play(materials, selectedSlot) },
                backdrop = backdrop,
                enabled = !soundBusy,
                surfaceColor = MaterialTheme.colorScheme.secondaryContainer,
                modifier = Modifier.weight(1f)
            ) {
                Text(
                    if (soundBusy) "Sende Case-Ton…" else "Case-Ton abspielen (Experimentell)",
                    textAlign = TextAlign.Center
                )
            }
        }

        StyledButton(
            onClick = { soundController.inspectClassicGatt() },
            backdrop = backdrop,
            enabled = !soundBusy,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                if (soundBusy) "Classic GATT wird geprüft …" else "Classic GATT (PSM 0x001F) prüfen",
                textAlign = TextAlign.Center
            )
        }

        Text(
            text = "Experimentell · Case-Ton: $soundStatus",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        StyledButton(
            onClick = { tester.close() },
            backdrop = backdrop,
            modifier = Modifier.fillMaxWidth()
        ) { Text("Owner-Verbindung trennen", textAlign = TextAlign.Center) }

        Text(
            text = if (logs.isEmpty()) "Noch kein Owner-Test ausgeführt."
            else logs.joinToString("\n"),
            style = MaterialTheme.typography.bodySmall.copy(
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                lineHeight = 15.sp
            ),
            modifier = Modifier
                .fillMaxWidth()
                .height(150.dp)
                .background(MaterialTheme.colorScheme.surfaceContainerLowest)
                .padding(8.dp)
                .verticalScroll(scroll)
        )

        StyledButton(
            onClick = {
                val text = if (logs.isEmpty()) {
                    "Noch kein Owner-Test ausgeführt."
                } else {
                    logs.joinToString("\n")
                }
                val clipboard = context.getSystemService(ClipboardManager::class.java)
                clipboard?.setPrimaryClip(ClipData.newPlainText("LibrePods Owner Debug Log", text))
                Toast.makeText(context, "Owner-Log kopiert", Toast.LENGTH_SHORT).show()
            },
            backdrop = backdrop,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Owner-Log kopieren", textAlign = TextAlign.Center)
        }
    }
}
