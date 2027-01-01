package me.kavishdevar.librepods.presentation.screens.apple

import java.net.URL
import javax.net.ssl.HttpsURLConnection
import org.w3c.dom.Element
import javax.xml.parsers.DocumentBuilderFactory

internal object FirmwareCatalog {
    private val cache = mutableMapOf<String, Pair<Long, String>>()

    fun targets(model: String?) = when (model) {
        "A3063", "A3064", "A3065" -> listOf("A3064", "A3122")
        "A3055", "A3056", "A3057" -> listOf("A3056")
        "A3047", "A3048", "A3049" -> listOf("A3048", "A2968")
        "A3050", "A3053", "A3054" -> listOf("A3053")
        else -> emptyList()
    }

    @Synchronized
    fun check(model: String): String? {
        require(model.matches(Regex("A[0-9]{4}")))
        val now = System.nanoTime()
        cache[model]?.let { if (now - it.first in 0..900_000_000_000L) return it.second }
        val name = "com_apple_MobileAsset_UARP_$model"
        val connection = URL("https://mesu.apple.com/assets/$name/$name.xml").openConnection() as HttpsURLConnection
        return try {
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 4000
            connection.readTimeout = 4000
            if (connection.responseCode != 200) return null
            val bytes = connection.inputStream.use { it.readNBytes(512 * 1024) }
            parse(model, bytes.decodeToString())?.also { cache[model] = now to it }
        } finally {
            connection.disconnect()
        }
    }

    // Only accept one unambiguous build from the requested product's own asset list.
    fun parse(model: String, xml: String): String? {
        val clean = xml.replace(Regex("<!DOCTYPE plist PUBLIC [^<>\\[\\]]*>"), "")
        if ("<!" in clean) return null
        val root = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(clean.byteInputStream()).documentElement
        fun Element.children() = (0 until childNodes.length).mapNotNull { childNodes.item(it) as? Element }
        fun Element.field(key: String) = children().zipWithNext().singleOrNull {
            it.first.tagName == "key" && it.first.textContent == key
        }?.second
        val catalog = root.children().singleOrNull() ?: return null
        if (catalog.field("AssetType")?.textContent != "com.apple.MobileAsset.UARP.$model") return null
        return catalog.field("Assets")?.children()?.filter {
            it.tagName == "dict" && it.field("DeviceName")?.textContent == model
        }?.mapNotNull { it.field("Build")?.textContent }?.distinct()?.singleOrNull()
            ?.takeIf { it.matches(Regex("[0-9]{1,3}[A-Z][0-9]{1,5}[a-z]?")) }
    }
}
