/*
    LibrePods - AirPods liberated from Apple's ecosystem
    Copyright (C) 2025 LibrePods contributors

    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.
*/

package me.kavishdevar.librepods.core.findmy

/** Capture variants observed in the authorized iPhone/iPad HCI traces. */
enum class ReplayCaptureProfile {
    IPHONE,
    IPAD,
    UNKNOWN
}

/**
 * A captured enrollment payload split at the protocol boundary.
 *
 * [phase4aFramed] and [phase4bFramed] still contain the one-byte ATT fragment
 * framing from the capture. They must therefore be sent as 244-byte ATT values
 * when the original MTU 247 is negotiated.
 */
data class ReplayPayload(
    val phase4aFramed: ByteArray,
    val phase4bFramed: ByteArray,
    val commitTail: ByteArray?,
    val profile: ReplayCaptureProfile
)

/** Pure parser/fragmentation helpers so the capture format can be tested without Android. */
object FindMyReplayPayload {
    /** Observed logical capture dimensions in both authorized iPhone/iPad HCI traces. */
    const val ORIGINAL_ATT_VALUE_BYTES = 244
    const val CAPTURE_PHASE4A_FRAMED_BYTES = 278
    /** Inbound device response observed after the outbound 1762-byte block. */
    const val CAPTURE_PHASE4B_FRAMED_BYTES = 1626
    /** Outbound block still missing from the current replay asset. */
    const val REFERENCE_OUTBOUND_PAIRING_BYTES = 1762

    val COMMIT_TAIL: ByteArray = byteArrayOf(
        0x01, 0x04, 0x01, 0x20, 0xB6.toByte(), 0x08, 0x00
    )

    /**
     * Splits a concatenated capture at the first framed `02 01 04` block.
     *
     * The marker is preceded by the first fragment's `0x00` framing byte, so
     * phase 4b starts one byte before the marker.
     */
    fun parse(raw: ByteArray): ReplayPayload {
        require(raw.isNotEmpty()) { "Replay-Payload ist leer" }

        val marker = indexOf(raw, byteArrayOf(0x02, 0x01, 0x04))
        require(marker > 0) { "Phase-4b-Marker 02 01 04 nicht gefunden" }
        val phase4bStart = marker - 1
        require(phase4bStart >= 4) { "Phase-4a-Block ist zu kurz" }

        val phase4a = raw.copyOfRange(0, phase4bStart)
        val rawPhase4b = raw.copyOfRange(phase4bStart, raw.size)
        require(phase4a[0] == 0.toByte() && phase4a[1] == 0.toByte()) {
            "Ungültiges Phase-4a-Framing"
        }
        require(phase4a[2] == 0x01.toByte()) { "Ungültiger Phase-4a-Header" }
        require(rawPhase4b[0] == 0.toByte()) {
            "Ungültiges Phase-4b-Framing"
        }
        require(
            rawPhase4b.size >= 4 &&
                rawPhase4b[1] == 0x02.toByte() &&
                rawPhase4b[2] == 0x01.toByte() &&
                rawPhase4b[3] == 0x04.toByte()
        ) { "Ungültiger Phase-4b-Header" }

        val hasTail = rawPhase4b.size > COMMIT_TAIL.size && rawPhase4b.endsWith(COMMIT_TAIL)
        val phase4b = if (hasTail) {
            rawPhase4b.copyOfRange(0, rawPhase4b.size - COMMIT_TAIL.size)
        } else {
            rawPhase4b
        }

        require(phase4a.size == CAPTURE_PHASE4A_FRAMED_BYTES) {
            "Unerwartete Phase-4a-Größe: ${phase4a.size} B " +
                "(erwartet ${CAPTURE_PHASE4A_FRAMED_BYTES} B aus den Referenz-Captures)"
        }
        require(phase4b.size == CAPTURE_PHASE4B_FRAMED_BYTES) {
            "Unerwartete Phase-4b-Größe: ${phase4b.size} B " +
                "(erwartet ${CAPTURE_PHASE4B_FRAMED_BYTES} B aus den Referenz-Captures)"
        }

        val profile = when (phase4a[3].toInt() and 0xFF) {
            0xF6 -> ReplayCaptureProfile.IPHONE
            0x27 -> ReplayCaptureProfile.IPAD
            else -> ReplayCaptureProfile.UNKNOWN
        }
        require(profile != ReplayCaptureProfile.UNKNOWN) {
            "Unbekanntes Phase-4a-Profil; nur iPhone- und iPad-Captures werden unterstützt"
        }
        return ReplayPayload(
            phase4aFramed = phase4a,
            phase4bFramed = phase4b,
            commitTail = if (hasTail) COMMIT_TAIL.copyOf() else null,
            profile = profile
        )
    }

    /** Splits one captured logical block into original-size ATT values. */
    fun fragment(block: ByteArray, attValueBytes: Int = ORIGINAL_ATT_VALUE_BYTES): List<ByteArray> {
        require(attValueBytes > 0) { "ATT-Wertgröße muss positiv sein" }
        require(block.isNotEmpty()) { "Block ist leer" }
        return buildList {
            var offset = 0
            while (offset < block.size) {
                val end = minOf(offset + attValueBytes, block.size)
                add(block.copyOfRange(offset, end))
                offset = end
            }
        }
    }

    private fun indexOf(data: ByteArray, pattern: ByteArray): Int {
        if (pattern.isEmpty() || data.size < pattern.size) return -1
        for (start in 0..data.size - pattern.size) {
            var matches = true
            for (offset in pattern.indices) {
                if (data[start + offset] != pattern[offset]) {
                    matches = false
                    break
                }
            }
            if (matches) return start
        }
        return -1
    }

    private fun ByteArray.endsWith(suffix: ByteArray): Boolean {
        if (size < suffix.size) return false
        val start = size - suffix.size
        return suffix.indices.all { this[start + it] == suffix[it] }
    }
}
