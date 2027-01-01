package me.kavishdevar.librepods.services

import android.content.Context
import android.location.Location
import android.os.SystemClock
import android.util.AtomicFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.kavishdevar.librepods.core.bluetooth.MacAddress
import org.json.JSONObject

internal object SafePlaces {
    private val lock = Mutex()
    private val muted = mutableMapOf<MacAddress, Long>()
    private fun file(context: Context, mac: MacAddress) =
        AtomicFile(context.noBackupFilesDir.resolve("zones-" + mac.value.replace(":", "")))

    private fun read(file: AtomicFile) =
        runCatching { JSONObject(file.readFully().decodeToString()) }.getOrElse { JSONObject() }

    suspend fun slots(context: Context, mac: MacAddress) = withContext(Dispatchers.IO) {
        lock.withLock { read(file(context, mac)).keys().asSequence().toSet() }
    }

    suspend fun change(context: Context, mac: MacAddress, key: String, point: JSONObject?) =
        withContext(Dispatchers.IO) {
            lock.withLock {
                val file = file(context, mac)
                val places = read(file)
                if (point == null) places.remove(key) else places.put(key, JSONObject(point, arrayOf("lat", "lon", "accuracy", "wifi")))
                if (places.length() == 0) file.delete() else {
                    val out = file.startWrite()
                    try {
                        out.write(places.toString().encodeToByteArray())
                        file.finishWrite(out)
                    } catch (e: Exception) {
                        file.failWrite(out)
                        throw e
                    }
                }
            }
        }

    suspend fun inside(context: Context, mac: MacAddress, lostAt: Long): Boolean {
        val point = LastSeenService.read(context, mac) ?: return false
        if (LastSeenService.session < 0 || point.optLong("session") != LastSeenService.session || point.has("end") &&
            System.currentTimeMillis() - point.optLong("end") !in 0..5000) return false
        val age = lostAt - point.optLong("elapsed")
        if (age !in 0..90_000) return false
        val places = withContext(Dispatchers.IO) { lock.withLock { read(file(context, mac)) } }
        return places.keys().asSequence().any { key ->
            val saved = places.optJSONObject(key) ?: return@any false
            val distance = FloatArray(1)
            if (!listOf(point, saved).all { it.optDouble("lat") in -90.0..90.0 &&
                    it.optDouble("lon") in -180.0..180.0 }) return@any false
            Location.distanceBetween(point.optDouble("lat"), point.optDouble("lon"),
                saved.optDouble("lat"), saved.optDouble("lon"), distance)
            val network = saved.optInt("wifi", -1)
            withinZone(distance[0], saved.optInt("accuracy", 999), point.optInt("accuracy", 999),
                network, point.optInt("wifi", -1))
        }
    }

    fun snooze(mac: MacAddress, enabled: Boolean) {
        if (enabled) muted[mac] = SystemClock.elapsedRealtime() + 3_600_000 else muted.remove(mac)
    }

    fun muted(mac: MacAddress) = SystemClock.elapsedRealtime() < (muted[mac] ?: 0L)
}
