package me.kavishdevar.librepods.privileged

import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.concurrent.thread

// Fixed Android head tracker only. Descriptor adapted from hanslauch325-eng/librepods-find-my
// and O-Pose (MIT). See assets/head_tracker_licenses.txt.
internal class HeadSensor(val address: String) {
    @Volatile private var running = true
    @Volatile private var last = SystemClock.elapsedRealtime()
    @Volatile private var sample: FloatArray? = null

    fun start(): Boolean = runCatching {
        val fd = Os.open("/dev/uhid", OsConstants.O_RDWR or OsConstants.O_NONBLOCK or OsConstants.O_CLOEXEC, 0)
        try {
            val create = HeadReport.create(address)
            check(Os.write(fd, create, 0, create.size) == create.size)
            thread(name = "Lab head sensor") {
                try {
                    val poll = arrayOf(StructPollfd().apply {
                        this.fd = fd
                        events = OsConstants.POLLIN.toShort()
                    })
                    val input = ByteBuffer.allocate(4380).order(ByteOrder.LITTLE_ENDIAN)
                    var feature: Byte? = null
                    var sent: FloatArray? = null
                    fun write(packet: ByteArray) {
                        check(Os.write(fd, packet, 0, packet.size) == packet.size)
                    }
                    while (running && SystemClock.elapsedRealtime() - last < 3000) {
                        if (Os.poll(poll, 5) > 0) {
                            val size = Os.read(fd, input.array(), 0, input.capacity())
                            check(size >= 4)
                            if (size >= 14 && input.getInt(0) == 13 && input.get(8).toInt() == 1 &&
                                input.get(9).toInt() == 0 && input.getShort(10).toInt() == 2) {
                                feature = input.get(13)
                            }
                            if (size >= 10) HeadReport.reply(input, address, feature ?: 0)?.let(::write)
                        }
                        val next = sample
                        if (next != null && next !== sent && (feature == null || feature.toInt() and 3 == 3)) {
                            write(HeadReport.pose(next))
                            sent = next
                        }
                    }
                } catch (_: Exception) {
                    // A failed sensor must not interrupt the Bluetooth service.
                } finally {
                    running = false
                    runCatching { Os.close(fd) }
                }
            }
        } catch (e: Exception) {
            Os.close(fd)
            throw e
        }
        true
    }.getOrDefault(false)

    fun update(pose: FloatArray): Boolean {
        if (!running || pose.size != 6 || !pose.all { it.isFinite() }) return false
        last = SystemClock.elapsedRealtime()
        sample = pose
        return true
    }

    fun close() { running = false }
}
