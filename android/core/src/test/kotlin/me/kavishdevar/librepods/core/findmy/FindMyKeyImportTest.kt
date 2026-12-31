package me.kavishdevar.librepods.core.findmy

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class FindMyKeyImportTest {

    private fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

    private fun b64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

    private val privateKey = ByteArray(28) { (it + 1).toByte() }
    private val sharedSecret = ByteArray(32) { (it + 0x40).toByte() }
    private val secondary = ByteArray(32) { (it + 0x80).toByte() }

    @Test
    fun parsesJsonWithBase64Values() {
        val text = """
            {
              "beacon": {
                "privateKey": "${b64(privateKey)}",
                "sharedSecret": "${b64(sharedSecret)}",
                "secondarySharedSecret": "${b64(secondary)}",
                "pairingDate": 1700000000
              }
            }
        """.trimIndent()

        val parsed = FindMyKeyImport.parse(text)

        assertEquals(1, parsed.size)
        assertArrayEquals(privateKey, parsed[0].privateKey)
        assertArrayEquals(sharedSecret, parsed[0].sharedSecret)
        assertArrayEquals(secondary, parsed[0].secondarySharedSecret)
        assertEquals(1_700_000_000_000L, parsed[0].pairingDateEpochMs)
    }

    @Test
    fun parsesPlistStyleHexValues() {
        val text = """
            <dict>
              <key>privateKey</key><data>${hex(privateKey)}</data>
              <key>sharedSecret</key><data>${hex(sharedSecret)}</data>
              <key>alignmentDate</key><string>2026-12-14T10:00:00Z</string>
            </dict>
        """.trimIndent()

        val parsed = FindMyKeyImport.parse(text)

        assertEquals(1, parsed.size)
        assertArrayEquals(privateKey, parsed[0].privateKey)
        assertArrayEquals(sharedSecret, parsed[0].sharedSecret)
        assertNotNull(parsed[0].alignmentDateEpochMs)
        // Alignment gewinnt als Anker.
        assertEquals(parsed[0].alignmentDateEpochMs, parsed[0].ratchetAnchorEpochMs)
    }

    @Test
    fun parsesMultipleRecords() {
        val secondKey = ByteArray(28) { (it + 0x20).toByte() }
        val text = """
            [{"privateKey": "${hex(privateKey)}", "sharedSecret": "${hex(sharedSecret)}"},
             {"privateKey": "${hex(secondKey)}", "sharedSecret": "${hex(secondary)}"}]
        """.trimIndent()

        val parsed = FindMyKeyImport.parse(text)

        assertEquals(2, parsed.size)
        assertArrayEquals(privateKey, parsed[0].privateKey)
        assertArrayEquals(secondKey, parsed[1].privateKey)
        assertArrayEquals(secondary, parsed[1].sharedSecret)
    }

    @Test
    fun keepsFieldsThatPrecedeThePrivateKey() {
        val text = """
            sharedSecret = ${hex(sharedSecret)}
            privateKey   = ${hex(privateKey)}
        """.trimIndent()

        val parsed = FindMyKeyImport.parse(text)

        assertEquals(1, parsed.size)
        assertArrayEquals(sharedSecret, parsed[0].sharedSecret)
    }

    @Test
    fun dropsIncompleteOrWrongSizedRecords() {
        val tooShort = hex(ByteArray(27) { 1 })
        // 1. privateKey falsche Länge, 2. sharedSecret fehlt.
        val text = """
            {"privateKey": "$tooShort", "sharedSecret": "${hex(sharedSecret)}"}
            {"privateKey": "${hex(privateKey)}"}
        """.trimIndent()

        assertTrue(FindMyKeyImport.parse(text).isEmpty())
        assertTrue(FindMyKeyImport.parse("").isEmpty())
    }

    @Test
    fun acceptsSecureLocationsAliasForSecondarySecret() {
        val text = """
            {"privateKey": "${hex(privateKey)}",
             "sharedSecret": "${hex(sharedSecret)}",
             "secureLocationsSharedSecret": "${hex(secondary)}"}
        """.trimIndent()

        val parsed = FindMyKeyImport.parse(text)

        assertEquals(1, parsed.size)
        assertArrayEquals(secondary, parsed[0].secondarySharedSecret)
    }

    @Test
    fun takesTheLast28BytesWhenPublicKeyPrecedesThePrivateKey() {
        val publicKey = ByteArray(28) { (it + 0x7A).toByte() }
        val combined = hex(publicKey + privateKey)
        val text = """
            {"privateKey": "$combined", "sharedSecret": "${hex(sharedSecret)}"}
        """.trimIndent()

        val parsed = FindMyKeyImport.parse(text)

        assertEquals(1, parsed.size)
        assertArrayEquals(privateKey, parsed[0].privateKey)
    }

    @Test
    fun decodesDatesInAllSupportedForms() {
        assertEquals(1_700_000_000_000L, FindMyKeyImport.decodeDate("1700000000"))
        assertEquals(1_700_000_000_000L, FindMyKeyImport.decodeDate("1700000000000"))
        // 2025-12-14T10:00:00Z
        assertEquals(
            1_765_706_400_000L,
            FindMyKeyImport.decodeDate("2025-12-14T10:00:00Z")
        )
        assertNull(FindMyKeyImport.decodeDate("keine-zahl"))
    }
}
