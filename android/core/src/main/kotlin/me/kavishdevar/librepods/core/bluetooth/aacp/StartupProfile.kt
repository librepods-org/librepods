package me.kavishdevar.librepods.core.bluetooth.aacp

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import me.kavishdevar.librepods.core.bluetooth.aacp.types.MessageOpcode

internal data class Revision(val model: String, val firmware: List<String>)

internal data class Coverage(
    val revision: Revision,
    val messages: Set<MessageOpcode>,
    val commands: Set<Int>,
    val capabilities: Set<Byte>,
    val batteries: Set<String>,
) {
    // A partial recovery must never teach us to require less on the next socket.
    fun extendedBy(other: Coverage) = copy(
        messages = messages + other.messages,
        commands = commands + other.commands,
        capabilities = capabilities + other.capabilities,
        batteries = batteries + other.batteries,
    )
}

/** Written by one socket reader. Snapshot only between packets, never from cached state. */
internal class StartupEvidence {
    private val firstRead = CompletableDeferred<Unit>()

    // Keep a snapshot from including half a packet when the timer expires.
    @Synchronized
    fun onRead(parse: () -> Unit) {
        firstRead.complete(Unit)
        runCatching(parse).onFailure { uncertain = true }.getOrThrow()
    }

    suspend fun awaitFirstRead() = withTimeoutOrNull(1_000L) { firstRead.await() } != null

    @Volatile var uncertain = false
    private var revision: Revision? = null
    private val seen = mutableSetOf<MessageOpcode>()
    private val controls = mutableSetOf<Int>()
    private val capabilities = mutableSetOf<Byte>()
    private val batteries = mutableSetOf<String>()

    fun identify(model: String, vararg versions: String) {
        val current = Revision(model, versions.toList())
        if (model.isBlank() || versions.all { it.isBlank() } ||
            (revision != null && revision != current)) uncertain = true
        revision = current
    }

    fun capabilities(ids: Collection<Byte>) {
        if (ids.isEmpty()) uncertain = true
        capabilities.addAll(ids)
    }

    fun battery(components: Collection<String>) {
        if (components.isEmpty()) uncertain = true
        batteries.addAll(components)
    }

    fun record(kind: MessageOpcode, command: Int? = null) {
        seen += kind
        if (kind == MessageOpcode.CONTROL_COMMAND) {
            if (command == null) uncertain = true else controls += command
        }
    }

    // A delayed report from the first pass must not confirm the retry.
    @Synchronized
    fun expectBattery() {
        seen.remove(MessageOpcode.BATTERY_INFO)
    }

    @Synchronized
    fun snapshot(): Coverage? {
        val current = revision ?: return null
        if (uncertain || MessageOpcode.INFORMATION !in seen ||
            MessageOpcode.BATTERY_INFO !in seen || batteries.isEmpty() ||
            (controls.isEmpty() && capabilities.isEmpty())) return null
        return Coverage(current, seen.toSet(), controls.toSet(), capabilities.toSet(), batteries.toSet())
    }
}

internal enum class StartupDecision { INCOMPLETE, LEARN, CHANGED, REFRESH, COMPLETE }

/** Per-device, in-memory only. Learn from two matching two-pass sessions.
 * Recheck periodically even if the device continues to report its old firmware.
 */
internal class StartupProfile {
    private var expected: Coverage? = null
    private var confirmations = 0
    private var skipped = 0
    private var generation = 0L

    @Synchronized
    fun begin(): Long = ++generation

    // Keep additions even if recovery is interrupted. Never shrink a profile on a partial read.
    private fun include(sample: Coverage) {
        val old = expected?.takeIf { it.revision == sample.revision }
        val merged = old?.extendedBy(sample) ?: sample
        if (merged != expected) {
            expected = merged
            confirmations = 0
            skipped = 0
        }
    }

    @Synchronized
    fun decide(token: Long, first: Coverage?): StartupDecision {
        if (token != generation || first == null) return StartupDecision.INCOMPLETE
        if (first != expected) {
            val changed = first.revision == expected?.revision
            include(first)
            return if (changed) StartupDecision.CHANGED else StartupDecision.LEARN
        }
        if (confirmations < 2) return StartupDecision.LEARN
        if (skipped >= 8) return StartupDecision.REFRESH
        skipped++
        return StartupDecision.COMPLETE
    }

    @Synchronized
    fun learn(token: Long, full: Coverage?) {
        if (token != generation || full == null) return
        generation++ // Count each connection only once.
        include(full)
        if (full == expected) {
            confirmations = (confirmations + 1).coerceAtMost(2)
            skipped = 0
        }
    }
}
