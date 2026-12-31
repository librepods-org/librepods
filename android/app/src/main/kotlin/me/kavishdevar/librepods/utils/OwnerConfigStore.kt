package me.kavishdevar.librepods.utils

import android.util.Base64
import java.io.File

/** Runtime-only bridge between the app and the Bluetooth UID (1002).
 *
 * LTK values are accepted and preserved here, but are never logged. The app writes the
 * complete file through `su` using a same-directory temporary file and an atomic rename.
 */
object OwnerConfigStore {
    const val PATH = "/data/misc/bluetooth/librepods_owner.conf"
    const val STAGE2_FLAG_PATH = "/data/misc/bluetooth/librepods_stage2"

    data class Config(val values: Map<String, String>) {
        val enabled: Boolean get() = values["enabled"] == "1"
        val publicMac: String? get() = values["public_mac"]?.takeIf(::isMac)
        val randomMac: String? get() = values["random_mac"]?.takeIf(::isMac)
    }

    fun read(): Config? {
        val file = File(PATH)
        if (!file.isFile) return null
        val values = linkedMapOf<String, String>()
        runCatching {
            file.forEachLine { line ->
                val separator = line.indexOf('=')
                if (separator > 0) {
                    values[line.substring(0, separator).trim()] = line.substring(separator + 1).trim()
                }
            }
        }.getOrNull() ?: return null
        if (values["enabled"] != "1") return null
        if (values["public_mac"]?.let(::isMac) != true) return null
        values["random_mac"]?.let { if (!isMac(it)) values.remove("random_mac") }
        return Config(values)
    }

    @Volatile
    private var cachedRandomMac: String? = null
    @Volatile
    private var cachedRandomMacAtMs: Long = 0L

    /** Records a rotating Case random MAC only after live BLE verification / GATT connection. */
    fun markRandomMacVerified(mac: String?) {
        val normalized = mac?.let(::normalizeMac)?.takeIf { it != "00:00:00:00:00:00" } ?: return
        cachedRandomMac = normalized
        cachedRandomMacAtMs = System.currentTimeMillis()
    }

    /** Clears the in-process fast-path MAC cache after a connect timeout so stale MACs aren't reused. */
    fun clearCachedRandomMac() {
        cachedRandomMac = null
        cachedRandomMacAtMs = 0L
    }

    /**
     * Returns the last verified rotating Case random MAC if known and younger than [maxAgeMs]
     * (AirPods rotate their BLE random MAC roughly every 15 minutes).
     */
    fun getFreshRandomMac(maxAgeMs: Long = 14 * 60_000L): String? {
        val now = System.currentTimeMillis()
        val mem = cachedRandomMac
        if (mem != null && (now - cachedRandomMacAtMs) in 0L..maxAgeMs) {
            return mem
        }
        return null
    }

    fun updateRandomMac(mac: String): Boolean {
        val normalized = normalizeMac(mac) ?: return false
        return patchRootInSingleSu(mapOf("enabled" to "1", "random_mac" to normalized))
    }

    /**
     * Updates both the rotating Case MAC and its freshly derived 16-byte BLE LTK atomically
     * in a single `su` invocation. The LTK value is never logged.
     */
    fun updateRandomSlot(mac: String, ltk: ByteArray, reverse: Boolean = false): Boolean {
        val normalized = normalizeMac(mac) ?: return false
        if (ltk.size != 16) return false
        val ltkHex = ltk.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        return patchRootInSingleSu(
            mapOf(
                "enabled" to "1",
                "random_mac" to normalized,
                "random_ltk" to ltkHex,
                "random_rev_ltk" to if (reverse) "1" else "0"
            )
        )
    }

    /** Enables the native owner bridge on a rooted device without replacing any LTK. */
    fun ensureStage2Enabled(): Boolean {
        val command = """
            set -eu
            flag='$STAGE2_FLAG_PATH'
            mkdir -p "${'$'}(dirname "${'$'}flag")"
            touch "${'$'}flag"
            chown 1002:1002 "${'$'}flag" 2>/dev/null || true
            chmod 0600 "${'$'}flag"
        """.trimIndent()
        return runCatching {
            val process = ProcessBuilder("su", "-c", command).redirectErrorStream(true).start()
            process.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            process.waitFor() == 0
        }.getOrDefault(false)
    }

    fun isRootAvailable(): Boolean = runCatching {
        // Different su implementations format `id -u` differently (for example `0`,
        // `uid=0(root)`, or an informational line followed by `0`).  The stage-2
        // provisioning already proves that this process can execute as root, so do not
        // reject a valid grant because of that formatting difference.
        val process = ProcessBuilder("su", "-c", "id -u").redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        val exitCode = process.waitFor()
        val root = exitCode == 0 && output.lineSequence().any { line ->
            val value = line.trim()
            value == "0" || value.startsWith("uid=0") || value.contains("uid=0(")
        }
        android.util.Log.i("OwnerConfigStore", "root check exit=$exitCode result=$root")
        root
    }.getOrDefault(false)

    fun isStage2Enabled(): Boolean = runCatching {
        val process = ProcessBuilder("su", "-c", "test -f '$STAGE2_FLAG_PATH'")
            .redirectErrorStream(true).start()
        process.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        val ok = process.waitFor() == 0
        android.util.Log.i("OwnerConfigStore", "stage2 check exit=${if (ok) 0 else 1}")
        ok
    }.getOrDefault(false)

    private fun patchRootInSingleSu(updates: Map<String, String>): Boolean {
        val removePattern = updates.keys.joinToString("|") { "^$it=" }
        val appendLines = updates.entries.joinToString("\n") { "${it.key}=${it.value}" }
        val encodedAppend = Base64.encodeToString(
            (appendLines + "\n").toByteArray(Charsets.UTF_8),
            Base64.NO_WRAP
        )
        val command = """
            set -eu
            target='$PATH'
            tmp="$PATH.tmp.${'$'}${'$'}"
            if [ -f "${'$'}target" ]; then
              grep -Ev '$removePattern' "${'$'}target" > "${'$'}tmp" || true
            else
              printf 'public_rev_ltk=0\n' > "${'$'}tmp"
            fi
            printf '%s' '$encodedAppend' | base64 -d >> "${'$'}tmp"
            chown 1002:1002 "${'$'}tmp"
            chmod 0600 "${'$'}tmp"
            mv -f "${'$'}tmp" "${'$'}target"
        """.trimIndent()
        return runCatching {
            val process = ProcessBuilder("su", "-c", command).redirectErrorStream(true).start()
            process.inputStream.close()
            process.waitFor() == 0
        }.getOrDefault(false)
    }

    private fun readRoot(): Config? {
        return runCatching {
            val process = ProcessBuilder("su", "-c", "cat '$PATH'")
                .redirectErrorStream(true)
                .start()
            val text = process.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            if (process.waitFor() != 0) return@runCatching null
            val values = text.lineSequence()
                .mapNotNull { line ->
                    val separator = line.indexOf('=')
                    if (separator <= 0) null
                    else line.substring(0, separator).trim() to line.substring(separator + 1).trim()
                }
                .toMap(linkedMapOf())
            if (values["enabled"] != "1" || values["public_mac"]?.let(::isMac) != true) {
                null
            } else {
                Config(values)
            }
        }.getOrNull()
    }

    private fun writeRoot(values: Map<String, String>): Boolean {
        val body = values.toSortedMap().entries.joinToString("\n", postfix = "\n") { "${it.key}=${it.value}" }
        val encoded = Base64.encodeToString(body.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        val command = """
            set -eu
            target='$PATH'
            tmp="$PATH.tmp.${'$'}${'$'}"
            printf '%s' '$encoded' | base64 -d > "${'$'}tmp"
            chown 1002:1002 "${'$'}tmp"
            chmod 0600 "${'$'}tmp"
            mv -f "${'$'}tmp" "${'$'}target"
        """.trimIndent()
        return runCatching {
            val process = ProcessBuilder("su", "-c", command).redirectErrorStream(true).start()
            process.inputStream.close()
            process.waitFor() == 0
        }.getOrDefault(false)
    }

    private fun normalizeMac(value: String): String? {
        val clean = value.replace(":", "").replace("-", "").trim()
        if (clean.length != 12 || clean.any { it.digitToIntOrNull(16) == null }) return null
        return clean.chunked(2).joinToString(":") { it.uppercase() }
    }

    private fun isMac(value: String): Boolean = normalizeMac(value) != null
}
