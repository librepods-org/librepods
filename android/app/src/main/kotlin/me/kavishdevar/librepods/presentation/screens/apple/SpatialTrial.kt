package me.kavishdevar.librepods.presentation.screens.apple

import android.media.AudioManager
import android.os.SystemClock
import me.kavishdevar.librepods.presentation.components.primitives.StyledList
import me.kavishdevar.librepods.presentation.components.primitives.StyledListItemOrientation
import me.kavishdevar.librepods.presentation.components.primitives.styledListItem
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.timeout
import kotlin.time.Duration.Companion.seconds
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.core.utils.HeadTracking
import me.kavishdevar.librepods.privileged.HeadReport
import me.kavishdevar.librepods.privileged.PrivilegedClient

@OptIn(FlowPreview::class)
@Composable
internal fun SpatialTrial(address: String, tracking: HeadTracking, active: Boolean) {
    val context = LocalContext.current
    val audio = context.getSystemService(AudioManager::class.java)
    val owner = LocalLifecycleOwner.current
    var requested by remember(address) { mutableStateOf(false) }
    var status by remember(address) { mutableIntStateOf(R.string.motion_help) }
    val service by PrivilegedClient.service.collectAsState()
    LaunchedEffect(requested, active, owner, service) {
        if (!requested) return@LaunchedEffect
        if (!active) {
            status = R.string.motion_help
            requested = false
            return@LaunchedEffect
        }
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            val remote = service
            var started = false
            try {
                check(remote != null && audio.mode == AudioManager.MODE_NORMAL)
                started = remote.startTracker(address)
                check(started)
                val start = SystemClock.elapsedRealtime()
                status = R.string.motion_wait
                withContext(Dispatchers.IO) {
                    var previous: FloatArray? = null
                    var last = 0L
                    var checked = 0L
                    tracking.headQuaternion.drop(1).timeout(2.seconds).collect { q ->
                        val now = SystemClock.elapsedRealtime()
                        if (now - last < 10) return@collect
                        if (now - checked >= 500) {
                            checked = now
                            check(audio.mode == AudioManager.MODE_NORMAL)
                            val spatial = audio.spatializer
                            status = when {
                                !spatial.isEnabled -> R.string.motion_disabled
                                !spatial.isHeadTrackerAvailable && now - start > 5000 -> R.string.motion_unseen
                                !spatial.isHeadTrackerAvailable -> R.string.motion_wait
                                else -> R.string.motion_ready
                            }
                        }
                        val frame = HeadReport.rotation(q)
                        val dt = now - last
                        previous?.let { old ->
                            if (dt in 1..100) for (i in 0..2) {
                                val delta = frame[i] - old[i]
                                if (kotlin.math.abs(delta) < 1f) frame[i + 3] = delta * 1000 / dt
                            }
                        }
                        check(remote.updateTracker(address, frame))
                        previous = frame
                        last = now
                    }
                }
            } catch (_: TimeoutCancellationException) {
                status = R.string.motion_failed
            } catch (e: CancellationException) {
                status = R.string.motion_help
                throw e
            } catch (_: Exception) {
                status = R.string.motion_failed
            } finally {
                if (started) runCatching { remote?.stopTracker(address) }
                requested = false
            }
        }
    }
    var test by remember(address) { mutableStateOf(false) }
    var failed by remember(address) { mutableStateOf(false) }
    var second by remember(address) { mutableStateOf(false) }
    val ready = requested && status == R.string.motion_ready
    LaunchedEffect(test, owner, ready) {
        if (!ready) {
            test = false
            return@LaunchedEffect
        }
        if (test) owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            try {
                second = false
                val voice = withContext(Dispatchers.IO) { narration(context) }
                withContext(Dispatchers.IO) { playCenter(audio, address, false, voice) }
                second = true
                delay(1500)
                withContext(Dispatchers.IO) { playCenter(audio, address, true, voice) }
            } catch (_: TimeoutCancellationException) {
                failed = true
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                failed = true
            } finally { test = false; second = false }
        }
    }
    StyledList(title = stringResource(R.string.spatial_trial)) {
        styledListItem(
            contentText = stringResource(if (requested) R.string.motion_stop else R.string.motion_start),
            supportingText = stringResource(if (service == null) R.string.motion_needed else status),
            orientation = StyledListItemOrientation.Vertical,
            enabled = requested || (active && service != null),
            onClick = { requested = !requested }
        )
        styledListItem(
            contentText = stringResource(if (test) R.string.center_stop else R.string.center_test),
            supportingText = stringResource(when {
                failed -> R.string.center_failed
                !ready -> R.string.center_wait
                !test -> R.string.center_hint
                second -> R.string.center_b
                else -> R.string.center_a
            }),
            enabled = ready,
            orientation = StyledListItemOrientation.Vertical,
            onClick = { failed = false; test = !test }
        )
    }
}
