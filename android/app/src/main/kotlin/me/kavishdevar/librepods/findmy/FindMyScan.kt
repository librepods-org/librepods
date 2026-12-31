package me.kavishdevar.librepods.findmy

import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import me.kavishdevar.librepods.core.bluetooth.ble.ScanBudget

/** Keep discovery alive until the last consumer detaches. Silence is normal for a closed case. */
@android.annotation.SuppressLint("MissingPermission")
internal object FindMyScan {
    private val listeners = java.util.concurrent.CopyOnWriteArraySet<ScanCallback>()
    private var active: Session? = null

    private class Session(val scanner: BluetoothLeScanner) : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val clients = synchronized(FindMyScan) {
                if (active !== this) return
                listeners.toList()
            }
            clients.forEach { it.onScanResult(callbackType, result) }
        }

        override fun onBatchScanResults(results: MutableList<ScanResult>) {
            results.forEach { onScanResult(1, it) }
        }

        override fun onScanFailed(errorCode: Int) {
            val clients = synchronized(FindMyScan) {
                if (active !== this) return
                active = null
                listeners.toList().also { listeners.clear() }
            }
            clients.forEach { it.onScanFailed(errorCode) }
        }
    }

    @Synchronized
    fun attach(scanner: BluetoothLeScanner, client: ScanCallback, known: Collection<String> = emptyList()) {
        if (active != null) {
            listeners.add(client)
            return
        }
        val filters = FindMyBeaconMatcher.buildCaseAndFindMyScanFilters(known)
        val wait = ScanBudget.reserve()
        check(wait == 0L) { "BLE scan limit, retry in $wait ms" }
        val session = Session(scanner)
        active = session
        listeners.add(client)
        try {
            scanner.startScan(filters, FindMyBeaconMatcher.buildLowLatencyScanSettings(), session)
        } catch (e: Exception) {
            active = null
            listeners.remove(client)
            throw e
        }
    }

    @Synchronized
    fun detach(client: ScanCallback) {
        if (!listeners.remove(client) || listeners.isNotEmpty()) return
        val session = active ?: return
        // Reuse a single registration across repeated sound requests.
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            synchronized(FindMyScan) {
                if (active === session && listeners.isEmpty()) {
                    active = null
                    runCatching { session.scanner.stopScan(session) }
                }
            }
        }, 12_000L)
    }
}
