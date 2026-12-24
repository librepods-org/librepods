package me.kavishdevar.librepods.presentation.screens.apple

import android.content.Context
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.PermissionController
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.HeartRateRecord
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.*
import me.kavishdevar.librepods.LibrePodsApplication

private enum class Access { CHECKING, UNAVAILABLE, ASK, GRANTED, ERROR }

@Composable
internal fun HeartHistoryCard() {
    val context = LocalContext.current
    val app = context.applicationContext as LibrePodsApplication
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val permission = remember { HealthPermission.getReadPermission(HeartRateRecord::class) }
    val prefs = remember { app.getSharedPreferences("comparison", Context.MODE_PRIVATE) }
    var enabled by remember { mutableStateOf(prefs.getBoolean("fitbit", false)) }
    var refresh by remember { mutableIntStateOf(0) }
    var access by remember { mutableStateOf(Access.CHECKING) }
    var boundaries by remember { mutableStateOf(emptyList<Long>()) }
    val before = boundaries.lastOrNull()
    var history by remember(before) { mutableStateOf<History?>(null) }
    var localError by remember(before) { mutableStateOf(false) }
    val air = history?.air.orEmpty()
    val first = air.keys.firstOrNull()
    val latestAir by rememberUpdatedState(air)
    var wrist by remember(first, enabled) { mutableStateOf(emptyMap<Long, Int>()) }
    var reading by remember(first) { mutableStateOf(false) }
    var denied by remember { mutableStateOf(false) }
    fun enable(value: Boolean) {
        enabled = value
        prefs.edit().putBoolean("fitbit", value).apply()
        refresh++
    }
    val request = rememberLauncherForActivityResult(
        PermissionController.createRequestPermissionResultContract()
    ) { granted ->
        denied = permission !in granted
        enable(!denied)
    }

    LaunchedEffect(lifecycle, before, refresh) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (isActive) {
                try {
                    history = withContext(Dispatchers.IO) {
                        app.heartRateRepository.history(before ?: (System.currentTimeMillis() + 1))
                    }
                    localError = false
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { localError = true }
                if (before != null) break
                delay(10000)
            }
        }
    }
    LaunchedEffect(lifecycle, first, enabled, refresh) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            try {
                while (isActive) {
                    try {
                        val client = withContext(Dispatchers.IO) {
                            if (HealthConnectClient.getSdkStatus(app) == HealthConnectClient.SDK_AVAILABLE)
                                HealthConnectClient.getOrCreate(app) else null
                        }
                        if (client == null) {
                            access = Access.UNAVAILABLE
                            wrist = emptyMap()
                            break
                        }
                        if (permission !in client.permissionController.getGrantedPermissions()) {
                            access = Access.ASK
                            wrist = emptyMap()
                            break
                        }
                        access = Access.GRANTED
                        if (!enabled || first == null) break
                        reading = true
                        val end = latestAir.keys.lastOrNull() ?: break
                        wrist = withContext(Dispatchers.IO) { client.fitbitSeconds(first, end) }
                    } catch (e: CancellationException) { throw e }
                    catch (_: SecurityException) {
                        wrist = emptyMap()
                        access = Access.ASK
                        break
                    } catch (_: Exception) {
                        wrist = emptyMap()
                        access = Access.ERROR
                    } finally { reading = false }
                    delay(60000)
                }
            } finally {
                wrist = emptyMap()
                reading = false
            }
        }
    }

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween) {
                Text("Heart rate history", style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f))
                TextButton(onClick = { refresh++ }) { Text("Refresh") }
            }
            when {
                localError -> Text("Couldn’t load saved readings. Tap Refresh to try again.")
                history == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
                air.isEmpty() -> Text("Start AirPods monitoring to see your first graph.")
                else -> {
                    HeartChart(air, wrist)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        TextButton(enabled = history?.earlier != null, onClick = {
                            history?.earlier?.let { boundaries = boundaries + it }
                        }) { Text("Earlier") }
                        TextButton(enabled = before != null, onClick = {
                            boundaries = boundaries.dropLast(1)
                        }) { Text("Newer") }
                        TextButton(enabled = before != null, onClick = {
                            boundaries = emptyList()
                        }) { Text("Latest") }
                    }
                }
            }
            HorizontalDivider()
            Text("Compare with Fitbit", style = MaterialTheme.typography.titleSmall)
            Text(when {
                access == Access.UNAVAILABLE -> "Install or update Health Connect to compare readings."
                access == Access.ERROR -> "Couldn’t read Health Connect. Check access and tap Refresh."
                access == Access.ASK && (denied || enabled) -> "Allow LibrePods to read heart rate in Health Connect. Writing heart rate is optional."
                !enabled || access == Access.ASK -> "Allow read access to compare Fitbit heart rate on this phone. Your relay continues to send AirPods readings only."
                first == null -> "Comparison starts when you have AirPods readings."
                reading || access == Access.CHECKING -> "Checking Fitbit readings…"
                wrist.isEmpty() -> "No Fitbit readings for this period yet. Sync your watch and allow Fitbit to write heart rate to Health Connect. Older history may be unavailable."
                else -> "Checks Health Connect every minute while this screen is open. Fitbit may sync after your workout."
            }, style = MaterialTheme.typography.bodySmall)
            if (access == Access.ASK || (access == Access.GRANTED && !enabled)) {
                Button(onClick = {
                    if (access == Access.GRANTED) enable(true)
                    else try { request.launch(setOf(permission)) }
                    catch (_: android.content.ActivityNotFoundException) { access = Access.UNAVAILABLE }
                }) { Text(if (access == Access.GRANTED) "Enable comparison" else "Allow Fitbit comparison") }
            }
            if (enabled) TextButton(onClick = { enable(false) }) { Text("Turn off comparison") }
            if (denied || access == Access.ERROR || access == Access.ASK || (enabled && wrist.isEmpty())) {
                TextButton(onClick = {
                    try { context.startActivity(Intent(HealthConnectClient.ACTION_HEALTH_CONNECT_SETTINGS)) }
                    catch (_: android.content.ActivityNotFoundException) { access = Access.UNAVAILABLE }
                }) { Text("Health Connect settings") }
            }
        }
    }
}
