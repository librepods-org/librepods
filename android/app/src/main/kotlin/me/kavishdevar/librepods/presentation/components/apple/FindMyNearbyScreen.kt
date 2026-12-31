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

import android.Manifest
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularWavyProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import me.kavishdevar.librepods.core.devices.Battery
import me.kavishdevar.librepods.core.devices.ComponentStatus
import me.kavishdevar.librepods.data.app.DesignSystem
import me.kavishdevar.librepods.findmy.BudSoundPlayer
import me.kavishdevar.librepods.findmy.BudSoundTarget
import me.kavishdevar.librepods.findmy.CaseSoundMode
import me.kavishdevar.librepods.findmy.CaseSoundPhase
import me.kavishdevar.librepods.findmy.CaseSoundPlayer
import me.kavishdevar.librepods.findmy.CaseSoundState
import me.kavishdevar.librepods.findmy.NearbyFinder
import me.kavishdevar.librepods.findmy.NearbyProximityLevel
import me.kavishdevar.librepods.findmy.NearbyTargetKind
import me.kavishdevar.librepods.findmy.NearbyTargetReading
import me.kavishdevar.librepods.presentation.components.primitives.MaterialButtonStyle
import me.kavishdevar.librepods.presentation.components.primitives.StyledButton
import me.kavishdevar.librepods.presentation.components.primitives.StyledIconButton
import me.kavishdevar.librepods.presentation.components.primitives.StyledScaffold
import me.kavishdevar.librepods.presentation.design.LocalDesign
import me.kavishdevar.librepods.presentation.icons.LocalIcons
import me.kavishdevar.librepods.presentation.utils.LocalDebugMode
import java.util.Locale

/**
 * Normal LibrePods BLE RSSI Nearby Finding screen for Charging Case, Left AirPod, and Right AirPod.
 * Supports both **Liquid Glass** (`DesignSystem.Apple`) and **Material 3** automatically.
 * Includes inline Speaker buttons per component (matching ColorOS 17) and gates all debug
 * telemetry and GATT diagnostics strictly behind [LocalDebugMode].
 */
@Composable
fun FindMyNearbyScreen(
    initialTarget: NearbyTargetKind = NearbyTargetKind.CASE,
    onClose: () -> Unit
) {
    BackHandler(onBack = onClose)

    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val debugMode = LocalDebugMode.current
    val design = LocalDesign.current
    val isGlass = design.system == DesignSystem.Apple

    val finder = remember(context) { NearbyFinder(context) }
    val budSoundPlayer = remember(context) { BudSoundPlayer(context) }
    val caseSoundPlayer = remember(context) {
        CaseSoundPlayer(context).apply { setMode(CaseSoundMode.AUTO) }
    }
    val state by finder.state.collectAsState()
    val budSoundState by budSoundPlayer.state.collectAsState()
    val caseSoundState by caseSoundPlayer.state.collectAsState()

    var selectedTarget by remember { mutableStateOf(initialTarget) }
    var showDebug by remember { mutableStateOf(false) }
    var showCaseGattDebug by remember { mutableStateOf(false) }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) {
        finder.stop()
        finder.start()
    }

    DisposableEffect(finder, budSoundPlayer, caseSoundPlayer, lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    finder.start()
                    budSoundPlayer.startMonitoring()
                    caseSoundPlayer.refreshOwnerBridgeStatus()
                    caseSoundPlayer.warmUp()
                }
                Lifecycle.Event.ON_PAUSE -> {
                    finder.stop()
                    budSoundPlayer.stopMonitoring()
                    budSoundPlayer.stop()
                    caseSoundPlayer.stopSound()
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            finder.stop()
            budSoundPlayer.release()
            caseSoundPlayer.close()
        }
    }

    val batteries = rememberFindMyBatteries()
    val focused = state.targets[selectedTarget] ?: NearbyTargetReading(kind = selectedTarget)
    val liveCaseMac = state.targets[NearbyTargetKind.CASE]?.matchedMac
    LaunchedEffect(liveCaseMac) {
        if (!liveCaseMac.isNullOrBlank()) {
            caseSoundPlayer.warmUp(preferredMac = liveCaseMac)
        }
    }
    val cardRadius = if (isGlass) 28.dp else 20.dp

    val pulseTransition = rememberInfiniteTransition(label = "nearbySpin")
    val spinProgress by pulseTransition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 900, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "nearbySpinVal"
    )

    StyledScaffold(
        title = "Find Nearby",
        navigateBack = {
            budSoundPlayer.stop()
            caseSoundPlayer.stopSound()
            onClose()
        },
        actionButtons = if (debugMode) {
            listOf { hazeInput ->
                StyledIconButton(
                    hazeInput = hazeInput,
                    onClick = { showDebug = !showDebug },
                    surfaceColor = if (showDebug) {
                        MaterialTheme.colorScheme.primaryContainer
                    } else {
                        Color.Unspecified
                    }
                ) {
                    Text(
                        text = "DBG",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold,
                        color = if (showDebug) {
                            MaterialTheme.colorScheme.onPrimaryContainer
                        } else {
                            MaterialTheme.colorScheme.onSurface
                        }
                    )
                }
            }
        } else {
            emptyList()
        }
    ) { topPadding, bottomPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Spacer(modifier = Modifier.height(topPadding + 4.dp))

            if (!state.bluetoothEnabled) {
                WarningBanner(
                    title = "Bluetooth is off",
                    body = "Turn on Bluetooth to detect your Charging Case and AirPods nearby.",
                    cardRadius = cardRadius
                )
            } else if (!state.hasScanPermission) {
                WarningBanner(
                    title = "Bluetooth scan permission missing",
                    body = "Nearby Bluetooth scanning permission is required to detect beacons.",
                    cardRadius = cardRadius,
                    actionLabel = "Grant permission",
                    onAction = {
                        val perms = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                            arrayOf(
                                Manifest.permission.BLUETOOTH_SCAN,
                                Manifest.permission.BLUETOOTH_CONNECT
                            )
                        } else {
                            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
                        }
                        permissionLauncher.launch(perms)
                    }
                )
            }

            if (!state.hasBeaconKeys) {
                Surface(
                    shape = RoundedCornerShape(cardRadius),
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Text(
                            text = "Local Bluetooth Mode (No iCloud)",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSecondaryContainer
                        )
                        Text(
                            text = if (state.hasLocalMagicKeys) {
                                "Using local Continuity (IRK / ENC_KEY) & connected RSSI fallback. Earbuds, open Charging Case, and Bud sounds work without iCloud; closed-Case Find My beacons require iCloud keys."
                            } else {
                                "Using local Bluetooth model-ID & connected RSSI fallback. Earbuds, open Charging Case, and Bud sounds work without iCloud; closed-Case Find My beacons require iCloud keys."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSecondaryContainer
                        )
                    }
                }
            }

            state.errorMessage?.let { err ->
                if (state.bluetoothEnabled && state.hasScanPermission) {
                    WarningBanner(
                        title = "Notice",
                        body = err,
                        cardRadius = cardRadius
                    )
                }
            }

            // Top Signal Radar Card
            ProximityRadarCard(
                reading = focused,
                isScanning = state.isScanning,
                isMaterial = design.system == DesignSystem.Material,
                cardRadius = cardRadius
            )

            // Device Components Card with inline Speaker buttons (matching ColorOS 17)
            Text(
                text = "Device Components",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 4.dp, start = 4.dp)
            )

            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                NearbyTargetKind.entries.forEach { kind ->
                    val reading = state.targets[kind] ?: NearbyTargetReading(kind = kind)
                    val isCaseRow = kind == NearbyTargetKind.CASE
                    val budTarget = when (kind) {
                        NearbyTargetKind.LEFT_BUD -> BudSoundTarget.LEFT
                        NearbyTargetKind.RIGHT_BUD -> BudSoundTarget.RIGHT
                        NearbyTargetKind.CASE -> null
                    }
                    val rowPlaying = if (isCaseRow) {
                        caseSoundState.isPlaying
                    } else {
                        budSoundState.isPlaying && (
                            budSoundState.activeTarget == budTarget ||
                                budSoundState.activeTarget == BudSoundTarget.BOTH
                        )
                    }
                    val rowBusy = isCaseRow && caseSoundState.isBusy && !caseSoundState.isPlaying
                    val rowDimmed = !isCaseRow && budTarget != null && (
                        budSoundState.isTargetBlockedByInEar(budTarget) ||
                            !budSoundState.bluetoothAudioConnected
                    )

                    TargetSelectionCard(
                        reading = reading,
                        battery = batteries[kind],
                        selected = selectedTarget == kind,
                        isGlass = isGlass,
                        isPlaying = rowPlaying,
                        isBusy = rowBusy,
                        isDimmed = rowDimmed,
                        spinProgress = spinProgress,
                        onClick = { selectedTarget = kind },
                        onToggleSound = {
                            if (isCaseRow) {
                                if (caseSoundState.isPlaying || caseSoundState.isBusy) {
                                    caseSoundPlayer.stopSound()
                                } else {
                                    budSoundPlayer.stop()
                                    caseSoundPlayer.startSound(
                                        preferredDevice = finder.latestDeviceFor(NearbyTargetKind.CASE),
                                        preferredMac = reading.matchedMac,
                                        fmnaState = finder.latestFmnaStateFor(NearbyTargetKind.CASE)
                                    )
                                }
                            } else if (budTarget != null) {
                                if (rowPlaying) {
                                    budSoundPlayer.stop("Sound stopped.")
                                } else {
                                    caseSoundPlayer.stopSound()
                                    budSoundPlayer.toggle(budTarget)
                                }
                            }
                        }
                    )
                }
            }

            // Compact live sound status / warning card (only shown when active or warning)
            val soundBanner: Pair<String, Boolean>? = when {
                caseSoundState.errorMessage != null -> caseSoundState.errorMessage!! to true
                budSoundState.warningMessage != null -> budSoundState.warningMessage!! to true
                caseSoundState.isPlaying || caseSoundState.isBusy ||
                    caseSoundState.phase == CaseSoundPhase.REJECTED ->
                    caseSoundState.userMessage?.let { it to (caseSoundState.phase == CaseSoundPhase.REJECTED) }
                budSoundState.isPlaying ->
                    budSoundState.statusMessage?.let { it to false }
                else -> null
            }
            if (soundBanner != null) {
                val (msg, isWarn) = soundBanner
                Surface(
                    shape = RoundedCornerShape(if (isGlass) 22.dp else 16.dp),
                    color = if (isWarn) {
                        MaterialTheme.colorScheme.errorContainer
                    } else {
                        MaterialTheme.colorScheme.primaryContainer
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        Text(
                            text = if (isWarn) "Sound Notice" else "Playing Sound",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = if (isWarn) {
                                MaterialTheme.colorScheme.onErrorContainer
                            } else {
                                MaterialTheme.colorScheme.onPrimaryContainer
                            }
                        )
                        Text(
                            text = msg,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (isWarn) {
                                MaterialTheme.colorScheme.onErrorContainer
                            } else {
                                MaterialTheme.colorScheme.onPrimaryContainer
                            }
                        )
                    }
                }
            }

            // Debug-only controls (Case Mode selector, GATT Debug, BLE Telemetry) – hidden when Debug Mode is off
            if (debugMode) {
                val vendorIdHook by me.kavishdevar.librepods.utils.XposedState.vendorIdHookFlow.collectAsState()
                AnimatedVisibility(visible = showDebug) {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        CaseSoundDebugControls(
                            caseState = caseSoundState,
                            liveCaseFmnaState = finder.latestFmnaStateFor(NearbyTargetKind.CASE),
                            vendorIdHook = vendorIdHook,
                            showCaseGattDebug = showCaseGattDebug,
                            onToggleCaseGattDebug = { showCaseGattDebug = !showCaseGattDebug },
                            onSelectCaseMode = { caseSoundPlayer.setMode(it) },
                            onClearCaseDebugLog = { caseSoundPlayer.clearDebugLog() }
                        )

                        DebugTelemetryCard(
                            focused = focused,
                            allTargets = state.targets,
                            derivedMacCount = state.derivedMacCount,
                            loadedRecordSummary = state.loadedRecordSummary,
                            unmatchedDultSummary = state.unmatchedDultSummary,
                            activeDeviceName = state.activeDeviceName,
                            activeDeviceConnected = state.activeDeviceConnected
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(bottomPadding + 16.dp))
        }
    }
}

@Composable
private fun ProximityRadarCard(
    reading: NearbyTargetReading,
    isScanning: Boolean,
    isMaterial: Boolean,
    cardRadius: androidx.compose.ui.unit.Dp
) {
    val activeColor by animateColorAsState(
        targetValue = proximityColor(reading.proximity, reading.isStale),
        animationSpec = tween(220),
        label = "proximityColor"
    )
    val animatedFraction by animateFloatAsState(
        targetValue = reading.signalLevel.coerceIn(0f, 1f),
        animationSpec = tween(180, easing = FastOutSlowInEasing),
        label = "signalFraction"
    )
    val cardAlpha by animateFloatAsState(
        targetValue = if (reading.isStale) 0.62f else 1f,
        animationSpec = tween(250),
        label = "staleAlpha"
    )

    val pulseTransition = rememberInfiniteTransition(label = "radarPulse")
    val pulse by pulseTransition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(
                durationMillis = when (reading.proximity) {
                    NearbyProximityLevel.IMMEDIATE -> 850
                    NearbyProximityLevel.VERY_NEAR -> 1200
                    NearbyProximityLevel.NEAR -> 1650
                    else -> 2200
                },
                easing = LinearEasing
            ),
            repeatMode = RepeatMode.Restart
        ),
        label = "pulseVal"
    )

    val ringBg = MaterialTheme.colorScheme.outlineVariant

    Surface(
        shape = RoundedCornerShape(cardRadius),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier
            .fillMaxWidth()
            .alpha(cardAlpha)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 22.dp, horizontal = 18.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = reading.kind.label,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold
                )
                if (reading.isOutOfCase) {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.tertiaryContainer
                    ) {
                        Text(
                            text = "Out of case",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onTertiaryContainer,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                        )
                    }
                }
            }

            Box(
                modifier = Modifier.size(188.dp),
                contentAlignment = Alignment.Center
            ) {
                if (isMaterial) {
                    MaterialSignalGauge(
                        fraction = animatedFraction,
                        color = activeColor,
                        isScanning = isScanning,
                        modifier = Modifier.fillMaxSize()
                    )
                } else Canvas(modifier = Modifier.fillMaxSize()) {
                    val center = Offset(size.width / 2f, size.height / 2f)
                    val maxR = size.minDimension / 2f - 8.dp.toPx()

                    drawCircle(
                        color = ringBg.copy(alpha = 0.35f),
                        radius = maxR,
                        center = center,
                        style = Stroke(width = 2.dp.toPx())
                    )
                    drawCircle(
                        color = ringBg.copy(alpha = 0.25f),
                        radius = maxR * 0.68f,
                        center = center,
                        style = Stroke(width = 1.5.dp.toPx())
                    )

                    if (isScanning) {
                        val waveR = maxR * (0.28f + 0.72f * pulse)
                        val waveAlpha = (1f - pulse) * if (animatedFraction > 0f) 0.45f else 0.18f
                        drawCircle(
                            color = activeColor.copy(alpha = waveAlpha),
                            radius = waveR,
                            center = center,
                            style = Stroke(width = 3.dp.toPx())
                        )
                    }

                    val fillR = maxR * (0.26f + 0.64f * animatedFraction)
                    drawCircle(
                        color = activeColor.copy(alpha = 0.16f + 0.24f * animatedFraction),
                        radius = fillR,
                        center = center
                    )

                    if (animatedFraction > 0f) {
                        drawArc(
                            color = activeColor,
                            startAngle = -90f,
                            sweepAngle = 360f * animatedFraction,
                            useCenter = false,
                            style = Stroke(width = 6.dp.toPx(), cap = StrokeCap.Round)
                        )
                    }
                }

                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    val hasSignal = reading.signalLevel > 0f && reading.smoothedRssi != null
                    Text(
                        text = if (hasSignal) String.format(Locale.US, "%.0f", reading.smoothedRssi) else "–",
                        style = MaterialTheme.typography.displaySmall,
                        fontWeight = FontWeight.Bold,
                        color = activeColor
                    )
                    Text(
                        text = if (hasSignal) "dBm" else "no signal",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            Text(
                text = reading.proximity.label,
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
                color = activeColor,
                textAlign = TextAlign.Center
            )

            val subtitle = when {
                reading.proximity == NearbyProximityLevel.SIGNAL_LOST ->
                    "No new packets received for > 30s."
                reading.proximity == NearbyProximityLevel.NO_SIGNAL && !reading.hasBeaconKey ->
                    if (reading.kind == NearbyTargetKind.CASE) {
                        "No Case BeaconStore record imported."
                    } else {
                        "No separate bud record – falls back to connected / 0x07 RSSI."
                    }
                reading.proximity == NearbyProximityLevel.NO_SIGNAL ->
                    "Waiting for BLE packets…"
                else -> {
                    val age = reading.msSinceLastPacket?.let {
                        String.format(Locale.US, " · %.1fs ago", it / 1000f)
                    } ?: ""
                    "${reading.source.label}$age"
                }
            }
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center
            )
        }
    }
}

/** Material 3 Expressive gauge: fills up with the signal, or searches while there is none. */
@Composable
private fun MaterialSignalGauge(
    fraction: Float,
    color: Color,
    isScanning: Boolean,
    modifier: Modifier = Modifier
) {
    val density = LocalDensity.current
    val stroke = remember(density) {
        Stroke(width = with(density) { 10.dp.toPx() }, cap = StrokeCap.Round)
    }
    val trackColor = MaterialTheme.colorScheme.secondaryContainer
    if (fraction <= 0f && isScanning) {
        CircularWavyProgressIndicator(
            modifier = modifier,
            color = color,
            trackColor = trackColor,
            stroke = stroke,
            trackStroke = stroke,
            wavelength = 36.dp
        )
    } else {
        CircularWavyProgressIndicator(
            progress = { fraction },
            modifier = modifier,
            color = color,
            trackColor = trackColor,
            stroke = stroke,
            trackStroke = stroke,
            wavelength = 36.dp
        )
    }
}

@Composable
private fun TargetSelectionCard(
    reading: NearbyTargetReading,
    battery: Battery?,
    selected: Boolean,
    isGlass: Boolean,
    isPlaying: Boolean,
    isBusy: Boolean,
    isDimmed: Boolean,
    spinProgress: Float,
    onClick: () -> Unit,
    onToggleSound: () -> Unit
) {
    val accent = proximityColor(reading.proximity, reading.isStale)
    val progress by animateFloatAsState(
        targetValue = reading.signalLevel.coerceIn(0f, 1f),
        animationSpec = tween(180),
        label = "rowProgress"
    )
    val bgColor = if (selected) {
        MaterialTheme.colorScheme.secondaryContainer
    } else {
        MaterialTheme.colorScheme.surfaceContainerHigh
    }
    val borderColor = if (selected) {
        MaterialTheme.colorScheme.primary
    } else if (reading.isOutOfCase) {
        MaterialTheme.colorScheme.tertiary
    } else {
        Color.Transparent
    }
    val shape = RoundedCornerShape(if (isGlass) 24.dp else 18.dp)
    val hasSig = reading.signalLevel > 0f && reading.smoothedRssi != null

    Surface(
        shape = shape,
        color = bgColor,
        modifier = Modifier
            .fillMaxWidth()
            .border(
                width = if (borderColor != Color.Transparent) 1.5.dp else 0.dp,
                color = borderColor,
                shape = shape
            )
            .clip(shape)
            .clickable(onClick = onClick)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(10.dp)
                                .clip(CircleShape)
                                .background(accent)
                        )
                        Text(
                            text = reading.kind.label,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold
                        )
                        if (reading.isOutOfCase) {
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = MaterialTheme.colorScheme.tertiaryContainer
                            ) {
                                Text(
                                    text = when (reading.componentStatus) {
                                        ComponentStatus.IN_EAR -> "In ear"
                                        else -> "Out of case"
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onTertiaryContainer,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                )
                            }
                        }
                    }

                    Text(
                        text = buildString {
                            append(reading.proximity.label)
                            if (hasSig) {
                                append(String.format(Locale.US, " · %.0f dBm", reading.smoothedRssi))
                            }
                            reading.msSinceLastPacket?.let {
                                append(String.format(Locale.US, " · %.1fs ago", it / 1000f))
                            }
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                battery?.let { FindMyBatteryBadge(it, Modifier.padding(horizontal = 10.dp)) }

                // Inline circular Speaker / Busy / Stop button (matching ColorOS 17)
                val btnBg = when {
                    isPlaying -> MaterialTheme.colorScheme.error.copy(alpha = 0.16f)
                    isBusy -> MaterialTheme.colorScheme.primary.copy(alpha = 0.16f)
                    else -> MaterialTheme.colorScheme.surfaceContainerHighest
                }
                val iconTint = when {
                    isPlaying -> MaterialTheme.colorScheme.error
                    isBusy -> MaterialTheme.colorScheme.primary
                    isDimmed -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f)
                    else -> MaterialTheme.colorScheme.onSurface
                }
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .background(btnBg)
                        .clickable(onClick = onToggleSound),
                    contentAlignment = Alignment.Center
                ) {
                    if (isBusy) {
                        val prim = MaterialTheme.colorScheme.primary
                        Canvas(modifier = Modifier.size(18.dp)) {
                            drawArc(
                                color = prim.copy(alpha = 0.25f),
                                startAngle = 0f,
                                sweepAngle = 360f,
                                useCenter = false,
                                style = Stroke(width = 2.2.dp.toPx(), cap = StrokeCap.Round)
                            )
                            drawArc(
                                color = prim,
                                startAngle = spinProgress * 360f,
                                sweepAngle = 110f,
                                useCenter = false,
                                style = Stroke(width = 2.2.dp.toPx(), cap = StrokeCap.Round)
                            )
                        }
                    } else {
                        Icon(
                            imageVector = if (isPlaying) LocalIcons.current.Close else LocalIcons.current.SpeakerMax,
                            contentDescription = if (isPlaying) "Stop sound" else "Play sound on ${reading.kind.label}",
                            tint = iconTint,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }
            }

            LinearProgressIndicator(
                progress = { progress },
                color = accent,
                trackColor = MaterialTheme.colorScheme.surfaceVariant,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(5.dp)
                    .clip(RoundedCornerShape(3.dp))
            )
        }
    }
}

@Composable
private fun WarningBanner(
    title: String,
    body: String,
    cardRadius: androidx.compose.ui.unit.Dp,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null
) {
    Surface(
        shape = RoundedCornerShape(cardRadius),
        color = MaterialTheme.colorScheme.errorContainer,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onErrorContainer
            )
            Text(
                text = body,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onErrorContainer
            )
            if (actionLabel != null && onAction != null) {
                StyledButton(
                    onClick = onAction,
                    backdrop = rememberLayerBackdrop(),
                    surfaceColor = MaterialTheme.colorScheme.error,
                    materialButtonStyle = MaterialButtonStyle.Filled
                ) {
                    Text(
                        text = actionLabel,
                        color = MaterialTheme.colorScheme.onError,
                        style = MaterialTheme.typography.labelLarge
                    )
                }
            }
        }
    }
}

@Composable
private fun CaseSoundDebugControls(
    caseState: CaseSoundState,
    liveCaseFmnaState: String?,
    vendorIdHook: Boolean,
    showCaseGattDebug: Boolean,
    onToggleCaseGattDebug: () -> Unit,
    onSelectCaseMode: (CaseSoundMode) -> Unit,
    onClearCaseDebugLog: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Case Sound Debug",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold
                    )
                    val fmnaLabel = liveCaseFmnaState ?: caseState.fmnaAdvertisedState
                    val bridgeLabel = when {
                        !vendorIdHook -> "DULT only (Act as Apple Device off)"
                        caseState.ownerBridgeArmed -> "Owner LTK armed"
                        else -> "DULT only"
                    }
                    Text(
                        text = "$bridgeLabel · State: $fmnaLabel",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Text(
                    text = if (showCaseGattDebug) "Hide GATT ▲" else "GATT Log ▼",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.clickable(onClick = onToggleCaseGattDebug)
                )
            }

            val availableModes = if (vendorIdHook) {
                CaseSoundMode.entries
            } else {
                listOf(CaseSoundMode.AUTO, CaseSoundMode.DULT_ONLY)
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                availableModes.forEach { mode ->
                    val selected = caseState.mode == mode
                    val chipText = when (mode) {
                        CaseSoundMode.AUTO -> if (vendorIdHook) "Auto (A→B)" else "Auto (DULT)"
                        CaseSoundMode.OWNER_ONLY -> "Owner"
                        CaseSoundMode.DULT_ONLY -> "DULT"
                    }
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = if (selected) {
                            MaterialTheme.colorScheme.secondaryContainer
                        } else {
                            MaterialTheme.colorScheme.surfaceVariant
                        },
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(12.dp))
                            .clickable(enabled = !caseState.isBusy && !caseState.isPlaying) {
                                onSelectCaseMode(mode)
                            }
                    ) {
                        Text(
                            text = chipText,
                            style = MaterialTheme.typography.labelMedium,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.padding(vertical = 7.dp, horizontal = 6.dp)
                        )
                    }
                }
            }

            AnimatedVisibility(visible = showCaseGattDebug) {
                CaseGattDebugCard(
                    state = caseState,
                    onClearLog = onClearCaseDebugLog
                )
            }
        }
    }
}

@Composable
private fun CaseGattDebugCard(
    state: CaseSoundState,
    onClearLog: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLowest,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Case GATT Debug",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold
                )
                if (state.debugLogs.isNotEmpty()) {
                    Text(
                        text = "Clear",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.clickable(onClick = onClearLog)
                    )
                }
            }
            DebugRow("Target MAC", "${state.targetMac ?: "–"} (${state.targetAddressType})")
            DebugRow("Channel", state.activeChannel.label)
            DebugRow("Status", "${state.phase.name} · ${state.connectionStatus}")
            DebugRow("CCCD", state.cccdStatus)
            DebugRow("TX Hex", state.lastSentHex)
            DebugRow("RX Ind", state.lastIndicationHex)
            if (state.discoveredServices.isNotEmpty()) {
                DebugRow("Services", state.discoveredServices.joinToString(", "))
            }
            if (state.debugLogs.isNotEmpty()) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = state.debugLogs.takeLast(14).joinToString("\n"),
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.sp,
                    lineHeight = 13.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun DebugTelemetryCard(
    focused: NearbyTargetReading,
    allTargets: Map<NearbyTargetKind, NearbyTargetReading>,
    derivedMacCount: Int,
    loadedRecordSummary: String,
    unmatchedDultSummary: String,
    activeDeviceName: String?,
    activeDeviceConnected: Boolean
) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Text(
                text = "BLE Telemetry (${focused.kind.label})",
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold
            )
            DebugRow("Source", focused.source.label)
            DebugRow("MAC", focused.matchedMac ?: "–")
            DebugRow("Ratchet", focused.ratchetInfo ?: "–")
            DebugRow("Raw RSSI", focused.rawRssi?.let { "$it dBm" } ?: "–")
            DebugRow(
                "Smoothed RSSI",
                focused.smoothedRssi?.let { String.format(Locale.US, "%.1f dBm", it) } ?: "–"
            )
            DebugRow(
                "Last Packet",
                focused.msSinceLastPacket?.let {
                    String.format(Locale.US, "%.1fs ago (%d pkts)", it / 1000f, focused.packetCount)
                } ?: "none"
            )
            DebugRow("Derived MACs", derivedMacCount.toString())
            if (loadedRecordSummary.isNotBlank()) {
                DebugRow("Records", loadedRecordSummary)
            }
            if (unmatchedDultSummary.isNotBlank()) {
                DebugRow("0xFCB2 Seen", unmatchedDultSummary)
            }
            DebugRow(
                "Active Device",
                "${activeDeviceName ?: "none"} (${if (activeDeviceConnected) "connected" else "disconnected"})"
            )
            val budStates = NearbyTargetKind.entries.joinToString(" | ") { k ->
                val r = allTargets[k]
                val tag = when (k) {
                    NearbyTargetKind.CASE -> "C"
                    NearbyTargetKind.LEFT_BUD -> "L"
                    NearbyTargetKind.RIGHT_BUD -> "R"
                }
                "$tag:${r?.componentStatus?.name ?: "?"}"
            }
            DebugRow("AAP Status", budStates)
        }
    }
}

@Composable
private fun DebugRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall,
            fontFamily = FontFamily.Monospace,
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.End,
            modifier = Modifier.padding(start = 12.dp)
        )
    }
}

@Composable
private fun proximityColor(level: NearbyProximityLevel, stale: Boolean): Color {
    if (LocalDesign.current.system == DesignSystem.Material) {
        val scheme = MaterialTheme.colorScheme
        return when {
            stale -> scheme.outline
            level == NearbyProximityLevel.IMMEDIATE || level == NearbyProximityLevel.VERY_NEAR -> scheme.primary
            level == NearbyProximityLevel.NEAR -> scheme.secondary
            level == NearbyProximityLevel.FAR -> scheme.tertiary
            else -> scheme.outline
        }
    }
    if (stale || level == NearbyProximityLevel.NO_SIGNAL || level == NearbyProximityLevel.SIGNAL_LOST) {
        return Color(0xFF788496)
    }
    return when (level) {
        NearbyProximityLevel.IMMEDIATE -> Color(0xFF2E7D32)
        NearbyProximityLevel.VERY_NEAR -> Color(0xFF00897B)
        NearbyProximityLevel.NEAR -> Color(0xFF1E88E5)
        NearbyProximityLevel.FAR -> Color(0xFFF57C00)
        NearbyProximityLevel.NO_SIGNAL,
        NearbyProximityLevel.SIGNAL_LOST -> Color(0xFF788496)
    }
}
