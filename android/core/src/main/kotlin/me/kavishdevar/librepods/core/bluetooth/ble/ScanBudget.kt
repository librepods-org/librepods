package me.kavishdevar.librepods.core.bluetooth.ble

import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanSettings
import android.os.SystemClock

/** Process-wide. Keep the current scan running until a replacement has a slot. */
internal fun scanFreshnessMs(delayMs: Long): Long =
    if (delayMs > 0) delayMs + 5_000L + 2_500L else 5_000L

internal fun proximityFrame(data: ByteArray): ByteArray? {
    var start = 0
    while (start + 2 <= data.size) {
        val end = start + 2 + (data[start + 1].toInt() and 31)
        if (end > data.size) return null
        if (data[start].toInt() == 7 && end - start >= 27 && data[start + 2].toInt() != 6) {
            return if (start == 0 && end == data.size) data else data.copyOfRange(start, end)
        }
        start = end
    }
    return null
}

internal fun budsFrameEnd(data: ByteArray): Int? {
    // 11 bytes of fields (including type and length) plus a 16-byte block.
    if (data.size < 27 || data[0].toInt() != 7 || data[2].toInt() == 6) return null
    return (2 + (data[1].toInt() and 0x1f)).takeIf { it in 27..data.size }
}

object ScanBudget {
    private val window = ScanWindow()
    fun reserve(): Long = window.reserve(SystemClock.elapsedRealtime())
}

internal class ScanWindow {
    private val starts = ArrayDeque<Long>()

    @Synchronized
    fun reserve(now: Long): Long {
        while (starts.isNotEmpty() && now - starts.first() >= 30_250L) starts.removeFirst()
        if (starts.size >= 5) return starts.first() + 30_250L - now
        starts.addLast(now)
        return 0L
    }
}

@android.annotation.SuppressLint("MissingPermission")
fun BluetoothLeScanner.startBudgetedScan(
    filters: List<ScanFilter>?, settings: ScanSettings, callback: ScanCallback
) {
    val wait = ScanBudget.reserve()
    if (wait == 0L) startScan(filters, settings, callback)
    else android.os.Handler(android.os.Looper.getMainLooper()).post {
        callback.onScanFailed(ScanCallback.SCAN_FAILED_SCANNING_TOO_FREQUENTLY)
    }
}
