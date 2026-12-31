/*
    LibrePods - AirPods liberated from Apple's ecosystem
    Copyright (C) 2025 LibrePods contributors

    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    any later version.
*/

package me.kavishdevar.librepods.core.findmy

import java.math.BigInteger
import java.security.MessageDigest

/**
 * Der Key-Ratchet eines Find-My-Trackers.
 *
 * Ein Tracker sendet alle ~15 Minuten einen anderen öffentlichen Schlüssel `Pᵢ`, damit
 * Fremdgeräte ihn nicht über die Zeit verketten können. Der Besitzer leitet alle `Pᵢ`
 * deterministisch aus dem Master-Beacon-Key `(d₀, SK₀)` ab — deshalb braucht man für den
 * Abruf keine Verbindung zum Gerät, sondern nur diese beiden Werte.
 *
 * ```text
 * SKᵢ = X9.63-KDF(SKᵢ₋₁, "update")                     32 Byte
 * uᵢ,vᵢ = X9.63-KDF(SKᵢ, "diversify")                  72 Byte, je 36
 * uᵢ' = (uᵢ mod (n-1)) + 1                            Reduktion auf 1..n-1
 * vᵢ' = (vᵢ mod (n-1)) + 1
 * dᵢ  = (uᵢ'·d₀ + vᵢ') mod n                           P-224
 * Pᵢ  = dᵢ · G
 * id  = SHA256(Pᵢ.X)                                 32 Byte (Input: 28 Byte advKey)
 * ```
 *
 * Beide Details sind zwingend: die 36-Byte-Diversifier sind **länger als n**, ohne die
 * Reduktion auf `1..n-1` verschiebt sich jeder abgeleitete Schlüssel, und der Such-Hash
 * läuft ausschließlich über die 28 Byte der X-Koordinate (nicht über `X‖Y`).
 *
 * Aus dem 28-Byte-Beacon auf der Luft lässt sich der Hash nicht bilden – deshalb beginnt
 * alles bei `d₀`/`SK₀` und nicht beim empfangenen Beacon.
 */
object BeaconRatchet {

    private val P = BigInteger("FFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFF000000000000000000000001", 16)
    private val A = P.subtract(BigInteger.valueOf(3))
    private val B = BigInteger("B4050A850C04B3ABF54132565044B0B7D7BFD8BA270B39432355FFB4", 16)
    private val GX = BigInteger("B70E0CBD6BB4BF7F321390B94A03C1D356C21122343280D6115C1D21", 16)
    private val GY = BigInteger("BD376388B5F723FB4C22DFE6CD4375A05A07476444D5819985007E34", 16)
    private val N = BigInteger("FFFFFFFFFFFFFFFFFFFFFFFFFFFF16A2E0B8F03E13DD29455C5C2A3D", 16)

    private const val COORD_BYTES = 28

    /** Länge des 28-Byte-Advertisement-Keys (= X-Koordinate des rotierten Punktes). */
    const val ADV_KEY_BYTES = 28

    /** Länge des Such-Hashes: **volle** 32 Byte SHA-256, Base64 dann 44 Zeichen. */
    const val ID_HASH_BYTES = 32

    init {
        check(isOnCurve(GX to GY)) { "NIST-P-224-Generator liegt nicht auf der Kurve" }
    }

    /**
     * Ein rotierter Schlüssel samt seinem Such-Hash.
     *
     * @param index Zeitfenster seit dem Enrollment. 0 = der bei der Provisionierung
     *   erzeugte Schlüssel, jeder Schritt entspricht 15 Minuten.
     */
    data class DerivedKey(
        val index: Int,
        val privateKeyD: ByteArray,
        val idHash: ByteArray,
        /** 28-Byte-Advertisement-Key = X-Koordinate des rotierten Punktes. */
        val advKey: ByteArray
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is DerivedKey) return false
            return index == other.index && idHash.contentEquals(other.idHash)
        }

        override fun hashCode(): Int = 31 * index + idHash.contentHashCode()
    }

    /**
     * Leitet die Schlüssel für die Zeitfenster `fromIndex..toIndex` ab.
     *
     * Beginnt bewusst bei Index 0 und rechnet vorwärts, weil jeder Schritt auf dem
     * vorherigen aufbaut — ein Direktsprung ist nicht möglich.
     */
    fun deriveRange(
        material: BeaconKeyMaterial,
        fromIndex: Int,
        toIndex: Int
    ): List<DerivedKey> = derive(material, material.sharedSecret, fromIndex, toIndex)

    /**
     * Ableitung über den **Secondary**-Ratchet (24-Stunden-Schritte).
     *
     * Im Separated-Modus sendet das Gerät je nach Trennungsdauer den Secondary-Key;
     * ohne diesen Pfad matcht ein Live-Beacon nie, obwohl die Krypto stimmt.
     */
    fun deriveSecondaryRange(
        material: BeaconKeyMaterial,
        fromIndex: Int,
        toIndex: Int
    ): List<DerivedKey> {
        val seed = material.secondarySharedSecret ?: return emptyList()
        return derive(material, seed, fromIndex, toIndex)
    }

    private val skCheckpointLock = Any()
    private var lastCheckpointSeedHash: Int = 0
    private var lastCheckpointStep: Int = -1
    private var lastCheckpointSk: ByteArray? = null

    /**
     * Berechnet den symmetrischen Ratchet-Key `SKᵢ` für Schritt `step` aus `seed` (`SK₀`).
     * Nutzt einen In-Memory-Checkpoint, damit wiederholte Abrufe im selben/nächsten Fenster
     * in ~0 ms statt 1000+ SHA-256-Runden laufen.
     */
    fun deriveSymmetricKey(seed: ByteArray, step: Int): ByteArray {
        require(step >= 0) { "step darf nicht negativ sein" }
        require(seed.size == 32) { "SK0 muss 32 Byte lang sein" }
        val seedHash = seed.contentHashCode()
        var startStep = 0
        var sk: ByteArray = seed.copyOf()
        synchronized(skCheckpointLock) {
            val cached = lastCheckpointSk
            if (cached != null && lastCheckpointSeedHash == seedHash && lastCheckpointStep in 0..step) {
                startStep = lastCheckpointStep
                sk = cached.copyOf()
            }
        }
        repeat(step - startStep) {
            sk = kdf(sk, "update", 32)
        }
        synchronized(skCheckpointLock) {
            lastCheckpointSeedHash = seedHash
            lastCheckpointStep = step
            lastCheckpointSk = sk.copyOf()
        }
        return sk
    }

    /**
     * Berechnet mehrere `SKᵢ`-Werte in einem einzigen Vorwärtsdurchlauf (statt N× ab 0).
     */
    fun deriveSymmetricKeys(seed: ByteArray, steps: Collection<Int>): Map<Int, ByteArray> {
        if (steps.isEmpty()) return emptyMap()
        require(seed.size == 32) { "SK0 muss 32 Byte lang sein" }
        val sorted = steps.filter { it >= 0 }.distinct().sorted()
        if (sorted.isEmpty()) return emptyMap()
        val seedHash = seed.contentHashCode()
        val minStep = sorted.first()
        var curStep = 0
        var sk = seed.copyOf()
        synchronized(skCheckpointLock) {
            val cached = lastCheckpointSk
            if (cached != null && lastCheckpointSeedHash == seedHash && lastCheckpointStep in 0..minStep) {
                curStep = lastCheckpointStep
                sk = cached.copyOf()
            }
        }
        val out = LinkedHashMap<Int, ByteArray>(sorted.size)
        for (target in sorted) {
            while (curStep < target) {
                sk = kdf(sk, "update", 32)
                curStep++
            }
            out[target] = sk.copyOf()
        }
        synchronized(skCheckpointLock) {
            // Save the lowest requested step so nearby steps (±1..±2) also hit the checkpoint!
            val anchorStep = sorted.first()
            out[anchorStep]?.let { anchorSk ->
                lastCheckpointSeedHash = seedHash
                lastCheckpointStep = anchorStep
                lastCheckpointSk = anchorSk.copyOf()
            }
        }
        return out
    }

    /**
     * Leitet den rotierenden 16-Byte-BLE-LTK für einen FMNA-Ratchet-Schritt ab:
     * `IKᵢ = X9.63-KDF(SKᵢ, "intermediate", 32)`
     * `LTKᵢ = X9.63-KDF(IKᵢ, "connect", 16)`
     */
    fun deriveOwnerLtkFromSk(sk: ByteArray): ByteArray {
        require(sk.size == 32) { "SKᵢ muss 32 Byte lang sein" }
        val ik = kdf(sk, "intermediate", 32)
        return kdf(ik, "connect", 16)
    }

    fun deriveOwnerLtk(seed: ByteArray, step: Int): ByteArray =
        deriveOwnerLtkFromSk(deriveSymmetricKey(seed, step))

    fun deriveOwnerLtks(seed: ByteArray, steps: Collection<Int>): Map<Int, ByteArray> =
        deriveSymmetricKeys(seed, steps).mapValues { (_, sk) -> deriveOwnerLtkFromSk(sk) }

    fun x963Kdf(z: ByteArray, sharedInfo: String, length: Int): ByteArray =
        kdf(z, sharedInfo, length)

    private fun derive(
        material: BeaconKeyMaterial,
        seed: ByteArray,
        fromIndex: Int,
        toIndex: Int
    ): List<DerivedKey> {
        require(fromIndex >= 0) { "fromIndex darf nicht negativ sein" }
        require(toIndex >= fromIndex) { "toIndex muss >= fromIndex sein" }
        require(material.privateKey.size == COORD_BYTES) {
            "P-224-Privatschlüssel muss $COORD_BYTES Byte lang sein"
        }
        require(seed.size == 32) { "SK0 muss 32 Byte lang sein" }

        val d0 = BigInteger(1, material.privateKey)
        require(d0 > BigInteger.ZERO && d0 < N) {
            "P-224-Privatschlüssel muss im Bereich 1..n-1 liegen"
        }
        var sk = seed
        var index = 0
        val out = mutableListOf<DerivedKey>()

        while (index <= toIndex) {
            if (index >= fromIndex) {
                val diversify = kdf(sk, "diversify", 72)
                val u = reduceToScalar(diversify.copyOfRange(0, 36))
                val v = reduceToScalar(diversify.copyOfRange(36, 72))
                val di = u.multiply(d0).add(v).mod(N)
                require(di != BigInteger.ZERO) { "Rotierter P-224-Schlüssel ist ungültig (dᵢ=0)" }

                val point = multiply(di, GX to GY)
                val x = toFixed(point.first)

                // Input ist der 28-Byte-Advertisement-Key (X-Koordinate), Output die vollen
                // 32 Byte SHA-256 – so macht es auch FindMy.py (digest() ohne Kürzung).
                val hash = MessageDigest.getInstance("SHA-256").digest(x)

                out += DerivedKey(index, toFixed(di), hash, x)
            }

            // Ein Fenster weiter: SKᵢ = KDF(SKᵢ₋₁, "update")
            sk = kdf(sk, "update", 32)
            index++
        }
        return out
    }

    /** Zeitraster: Primary rotiert alle 15 Minuten, Secondary alle 24 Stunden. */
    const val PRIMARY_STEP_MS = 15 * 60 * 1000L
    const val SECONDARY_STEP_MS = 24 * 60 * 60 * 1000L

    /**
     * Bildet aus dem 28-Byte-`advKey` (X-Koordinate des P-224-Punkts) die erwartete 6-Byte-BLE-MAC:
     * die ersten 6 Byte mit gesetzten oberen 2 Bits (`11` = Static Random Address).
     */
    fun expectedBleMac(advKey: ByteArray): ByteArray {
        require(advKey.size == ADV_KEY_BYTES) {
            "advKey muss $ADV_KEY_BYTES Byte lang sein"
        }
        return ByteArray(6).also { mac ->
            mac[0] = ((advKey[0].toInt() and 0x3F) or 0xC0).toByte()
            System.arraycopy(advKey, 1, mac, 1, 5)
        }
    }

    /** Formatiert 6 MAC-Bytes als großgeschriebene `AA:BB:CC:DD:EE:FF`-Zeichenkette. */
    fun formatBleMac(mac: ByteArray): String {
        require(mac.size == 6) { "MAC muss 6 Byte haben" }
        return mac.joinToString(":") { "%02X".format(it) }
    }

    /** Vorberechnete Ziel-MAC für den schnellen `O(1)`-Abgleich im BLE-Scan-Callback. */
    data class ExpectedMacEntry(
        val macAddress: String,
        val advKey: ByteArray,
        val kind: AdvertisementMatch.Kind,
        val step: Int,
        val delta: Int
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is ExpectedMacEntry) return false
            return macAddress == other.macAddress &&
                kind == other.kind &&
                step == other.step &&
                advKey.contentEquals(other.advKey)
        }

        override fun hashCode(): Int {
            var result = macAddress.hashCode()
            result = 31 * result + kind.hashCode()
            result = 31 * result + step
            result = 31 * result + advKey.contentHashCode()
            return result
        }
    }

    /**
     * Berechnet die erwarteten BLE-MACs rund um [nowEpochMs] (mindestens vorheriges, aktuelles
     * und nächstes 15-Minuten-Fenster plus Clock-Drift-Puffer sowie optional Secondary-24h-Fenster).
     */
    fun deriveExpectedMacs(
        material: BeaconKeyMaterial,
        nowEpochMs: Long,
        primaryHalfWindow: Int = 4,
        secondaryHalfWindow: Int = 1
    ): List<ExpectedMacEntry> {
        val anchor = material.ratchetAnchorEpochMs ?: return emptyList()
        val halfPrimary = primaryHalfWindow.coerceAtLeast(1)
        val currentStep = ((nowEpochMs - anchor) / PRIMARY_STEP_MS).toInt().coerceAtLeast(0)
        val out = mutableListOf<ExpectedMacEntry>()

        deriveRange(
            material,
            (currentStep - halfPrimary).coerceAtLeast(0),
            currentStep + halfPrimary
        ).forEach { derived ->
            out += ExpectedMacEntry(
                macAddress = formatBleMac(expectedBleMac(derived.advKey)),
                advKey = derived.advKey,
                kind = AdvertisementMatch.Kind.PRIMARY,
                step = derived.index,
                delta = derived.index - currentStep
            )
        }

        if (material.secondarySharedSecret != null) {
            val halfSecondary = secondaryHalfWindow.coerceAtLeast(1)
            val currentDay = ((nowEpochMs - anchor) / SECONDARY_STEP_MS).toInt().coerceAtLeast(0)
            deriveSecondaryRange(
                material,
                (currentDay - halfSecondary).coerceAtLeast(0),
                currentDay + halfSecondary
            ).forEach { derived ->
                out += ExpectedMacEntry(
                    macAddress = formatBleMac(expectedBleMac(derived.advKey)),
                    advKey = derived.advKey,
                    kind = AdvertisementMatch.Kind.SECONDARY,
                    step = derived.index,
                    delta = derived.index - currentDay
                )
            }
        }
        return out
    }

    /**
     * Ein Treffer aus dem Live-Scan.
     *
     * @param kind welcher Ratchet getroffen hat (Primary 15 min / Secondary 24 h).
     * @param step das Zeitfenster, das zum Beacon passt.
     * @param delta Abweichung zum erwarteten Fenster (`step - erwartet`). Ein kleiner
     *   Betrag bedeutet Alignment-Offset oder Uhrendrift, nicht falsche Krypto.
     */
    data class AdvertisementMatch(
        val materialIndex: Int,
        val kind: Kind,
        val step: Int,
        val delta: Int
    ) {
        enum class Kind { PRIMARY, SECONDARY }
    }

    /**
     * Kurz-Check gegen die **BLE-MAC-Adresse** (Near-Owner-Modus).
     *
     * Solange das Gerät noch nicht getrennt ist, sendet es kein `12 19`, sondern das
     * DULT-Paket (`0xFCB2`). Dort gilt: `MAC = (advKey[0] | 0xC0) ‖ advKey[1..5]`.
     * Damit lässt sich das Ratchet live prüfen, ohne 15–30 Minuten auf den
     * Separated-Modus zu warten.
     */
    fun matchMacPrefix(
        materials: List<BeaconKeyMaterial>,
        mac: ByteArray,
        nowEpochMs: Long,
        primaryWindow: Int = 24,
        secondaryWindow: Int = 2
    ): AdvertisementMatch? {
        if (mac.size != 6) return null

        materials.forEachIndexed { index, material ->
            val anchor = material.ratchetAnchorEpochMs ?: return@forEachIndexed
            val step = ((nowEpochMs - anchor) / PRIMARY_STEP_MS).toInt().coerceAtLeast(0)

            deriveRange(material, (step - primaryWindow).coerceAtLeast(0), step + primaryWindow)
                .firstOrNull { derived ->
                    val key = derived.advKey
                    mac[0] == ((key[0].toInt() and 0x3F) or 0xC0).toByte() &&
                        (1..5).all { mac[it] == key[it] }
                }?.let { hit ->
                    return AdvertisementMatch(
                        index,
                        AdvertisementMatch.Kind.PRIMARY,
                        hit.index,
                        hit.index - step
                    )
                }

            if (material.secondarySharedSecret != null) {
                val day = ((nowEpochMs - anchor) / SECONDARY_STEP_MS).toInt().coerceAtLeast(0)
                deriveSecondaryRange(
                    material,
                    (day - secondaryWindow).coerceAtLeast(0),
                    day + secondaryWindow
                ).firstOrNull { derived ->
                    val key = derived.advKey
                    mac[0] == ((key[0].toInt() and 0x3F) or 0xC0).toByte() &&
                        (1..5).all { mac[it] == key[it] }
                }?.let { hit ->
                    return AdvertisementMatch(
                        index,
                        AdvertisementMatch.Kind.SECONDARY,
                        hit.index,
                        hit.index - day
                    )
                }
            }
        }
        return null
    }

    /**
     * Sucht den empfangenen 28-Byte-Advertisement-Key in den abgeleiteten Schlüsseln.
     *
     * Das Fenster ist bewusst grosszügig: Alignment-Offsets und Uhrendrift am Gerät sorgen
     * sonst dafür, dass ein korrektes Schlüsselmaterial „nicht passt“.
     */
    fun matchAdvertisementKey(
        materials: List<BeaconKeyMaterial>,
        advKey: ByteArray,
        nowEpochMs: Long,
        primaryWindow: Int = 24,
        secondaryWindow: Int = 2
    ): AdvertisementMatch? {
        if (advKey.size != ADV_KEY_BYTES) return null

        materials.forEachIndexed { index, material ->
            val anchor = material.ratchetAnchorEpochMs ?: return@forEachIndexed

            val step = ((nowEpochMs - anchor) / PRIMARY_STEP_MS).toInt().coerceAtLeast(0)
            deriveRange(
                material,
                (step - primaryWindow).coerceAtLeast(0),
                step + primaryWindow
            ).firstOrNull { it.advKey.contentEquals(advKey) }?.let { hit ->
                return AdvertisementMatch(index, AdvertisementMatch.Kind.PRIMARY, hit.index, hit.index - step)
            }

            if (material.secondarySharedSecret != null) {
                val day = ((nowEpochMs - anchor) / SECONDARY_STEP_MS).toInt().coerceAtLeast(0)
                deriveSecondaryRange(
                    material,
                    (day - secondaryWindow).coerceAtLeast(0),
                    day + secondaryWindow
                ).firstOrNull { it.advKey.contentEquals(advKey) }?.let { hit ->
                    return AdvertisementMatch(index, AdvertisementMatch.Kind.SECONDARY, hit.index, hit.index - day)
                }
            }
        }
        return null
    }

    /**
     * Reduziert einen 36-Byte-Diversifier auf einen gültigen P-224-Skalar `1..n-1`.
     *
     * Die Rohwerte sind 288 Bit breit und damit größer als `n`; ohne diesen Schritt gilt
     * `(u·d₀ + v) mod n ≠ (u'·d₀ + v') mod n` und keine einzige abgeleitete Kennung passt.
     */
    private fun reduceToScalar(raw: ByteArray): BigInteger =
        BigInteger(1, raw).mod(N.subtract(BigInteger.ONE)).add(BigInteger.ONE)

    /**
     * Selbsttest für importiertes Schlüsselmaterial: `d₀ · G` muss die X-Koordinate des
     * öffentlichen Schlüssels ergeben. Fängt falsche Byte-Offsets beim BeaconStore-Import ab.
     */
    fun matchesPublicKey(material: BeaconKeyMaterial, publicKeyX: ByteArray): Boolean {
        if (material.privateKey.size != COORD_BYTES || publicKeyX.size != COORD_BYTES) return false
        val d0 = BigInteger(1, material.privateKey)
        if (d0 <= BigInteger.ZERO || d0 >= N) return false
        return toFixed(multiply(d0, GX to GY).first).contentEquals(publicKeyX)
    }

    /**
     * ANSI X9.63 KDF.
     *
     * `KDF(Z, SharedInfo) = SHA256(Z ‖ counter(1)) ‖ SHA256(Z ‖ counter(2)) ‖ …`
     * mit 4-Byte-Big-Endian-Zähler ab 1.
     */
    internal fun kdf(z: ByteArray, sharedInfo: String, length: Int): ByteArray =
        kdf(z, sharedInfo.toByteArray(Charsets.US_ASCII), length)

    /**
     * Dieselbe KDF mit **binaerem** `SharedInfo` - fuer die Report-Entschluesselung.
     *
     * Dort ist `SharedInfo` kein Text, sondern `00000001 ‖ ephPub(57)`: der Zaehler, den die
     * Textvariante selbst schreibt, steht hier im SharedInfo. Deshalb braucht es diesen
     * eigenen Einstieg statt eines Strings.
     */
    internal fun kdf(z: ByteArray, info: ByteArray, length: Int): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        val out = ByteArray(length)
        var written = 0
        var counter = 1
        while (written < length) {
            digest.reset()
            digest.update(z)
            digest.update(
                byteArrayOf(
                    (counter ushr 24).toByte(),
                    (counter ushr 16).toByte(),
                    (counter ushr 8).toByte(),
                    counter.toByte()
                )
            )
            digest.update(info)
            val block = digest.digest()
            val take = minOf(block.size, length - written)
            block.copyInto(out, written, 0, take)
            written += take
            counter++
        }
        return out
    }

    /**
     * Der ECDH-Schritt fuer die Report-Entschluesselung: die gemeinsame X-Koordinate `d · P`.
     *
     * **Warum hier und nicht ueber JCA.** `KeyAgreement` mit `secp224r1` gibt es auf Android
     * (Conscrypt), aber nicht auf jedem Desktop-JDK - die Unit-Tests liefen damit nur auf dem
     * Geraet. Die Kurvenarithmetik liegt in dieser Datei ohnehin schon, also rechnet sie auch
     * diesen Schritt; damit ist der Weg auf beiden Seiten derselbe.
     *
     * @param privateKeyD `dᵢ`, 28 Byte
     * @param publicPoint unkomprimierter Punkt `0x04 ‖ X ‖ Y`, 57 Byte
     * @return die X-Koordinate, 28 Byte, oder `null` bei ungueltigem Punkt/Skalar
     */
    internal fun sharedSecretX(privateKeyD: ByteArray, publicPoint: ByteArray): ByteArray? {
        if (privateKeyD.size != COORD_BYTES) return null
        if (publicPoint.size != 1 + COORD_BYTES * 2) return null
        if (publicPoint[0] != 0x04.toByte()) return null

        val x = BigInteger(1, publicPoint.copyOfRange(1, 1 + COORD_BYTES))
        val y = BigInteger(1, publicPoint.copyOfRange(1 + COORD_BYTES, publicPoint.size))
        if (x >= P || y >= P || !isOnCurve(x to y)) return null

        val d = BigInteger(1, privateKeyD)
        if (d <= BigInteger.ZERO || d >= N) return null

        return toFixed(multiply(d, x to y).first)
    }

    /** Nur fuer Tests: `k · G` als unkomprimierter Punkt (`0x04 ‖ X ‖ Y`). */
    internal fun pointForScalar(k: ByteArray): ByteArray {
        val point = multiply(reduceToScalar(k), GX to GY)
        return ByteArray(1 + COORD_BYTES * 2).also {
            it[0] = 0x04
            toFixed(point.first).copyInto(it, 1)
            toFixed(point.second).copyInto(it, 1 + COORD_BYTES)
        }
    }

    private fun isOnCurve(point: Pair<BigInteger, BigInteger>): Boolean {
        val (x, y) = point
        val left = y.pow(2).mod(P)
        val right = x.pow(3).add(A.multiply(x)).add(B).mod(P)
        return left == right
    }

    /** Skalarmultiplikation `k·G` über Double-and-Add in affinen Koordinaten. */
    private fun multiply(
        k: BigInteger,
        point: Pair<BigInteger, BigInteger>
    ): Pair<BigInteger, BigInteger> {
        var result: Pair<BigInteger, BigInteger>? = null
        var addend: Pair<BigInteger, BigInteger>? = point
        var e = k.mod(N)
        while (e > BigInteger.ZERO) {
            if (e.testBit(0)) {
                result = add(result, addend!!)
            }
            addend = double(addend!!)
            e = e.shiftRight(1)
        }
        return result ?: throw IllegalStateException("Punkt im Unendlichen")
    }

    private fun add(
        p: Pair<BigInteger, BigInteger>?,
        q: Pair<BigInteger, BigInteger>
    ): Pair<BigInteger, BigInteger> {
        if (p == null) return q
        val (x1, y1) = p
        val (x2, y2) = q
        if (x1 == x2) {
            if (y1 != y2 || y1 == BigInteger.ZERO) throw IllegalStateException("Punkt im Unendlichen")
            return double(p)
        }
        val lambda = y2.subtract(y1).multiply(x2.subtract(x1).modInverse(P)).mod(P)
        val x3 = lambda.pow(2).subtract(x1).subtract(x2).mod(P)
        val y3 = lambda.multiply(x1.subtract(x3)).subtract(y1).mod(P)
        return x3 to y3
    }

    private fun double(p: Pair<BigInteger, BigInteger>): Pair<BigInteger, BigInteger> {
        val (x, y) = p
        if (y == BigInteger.ZERO) throw IllegalStateException("Punkt im Unendlichen")
        val lambda = x.pow(2).multiply(BigInteger.valueOf(3)).add(A)
            .multiply(y.shiftLeft(1).modInverse(P)).mod(P)
        val x3 = lambda.pow(2).subtract(x.shiftLeft(1)).mod(P)
        val y3 = lambda.multiply(x.subtract(x3)).subtract(y).mod(P)
        return x3 to y3
    }

    /** Feste 28-Byte-Darstellung, links mit Nullen aufgefüllt. */
    private fun toFixed(v: BigInteger): ByteArray {
        val raw = v.toByteArray()
        return when {
            raw.size == COORD_BYTES -> raw
            raw.size > COORD_BYTES -> raw.copyOfRange(raw.size - COORD_BYTES, raw.size)
            else -> ByteArray(COORD_BYTES - raw.size) + raw
        }
    }
}
