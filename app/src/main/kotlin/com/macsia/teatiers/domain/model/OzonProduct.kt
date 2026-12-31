package com.macsia.teatiers.domain.model

import kotlinx.serialization.Serializable
import java.security.MessageDigest

@Serializable
data class OzonProduct(val title: String, val sku: String? = null, val shortCode: String? = null) {
    init {
        require(title.length <= 200 && title.none { it.isISOControl() })
        require(sku == null || sku.matches(Regex("[1-9][0-9]{0,18}")))
        require(shortCode == null || (sku == null && shortCode.matches(Regex("[a-zA-Z0-9_-]{1,80}"))))
        require(title.isNotBlank() || sku != null || shortCode != null)
    }

    val link: String? get() = when {
        sku != null -> "https://www.ozon.ru/product/$sku/"
        shortCode != null -> "https://ozon.ru/t/$shortCode"
        else -> null
    }

    // A snapshot has no order identifier. Remember the product, never guess quantities.
    val key: String by lazy { MessageDigest.getInstance("SHA-256")
        .digest((link ?: title.trim().lowercase()).toByteArray())
        .joinToString("") { "%02x".format(it) }
    }

    fun sample(name: String, type: TeaType, previous: Tea?, alreadyRecorded: Boolean): Tea {
        require(previous != null || (name.isNotBlank() && name.length <= 200))
        val tea = previous?.newPack(Inventory()) ?: Tea("", nameRu = name.trim(), type = type)
        val source = link?.let { PurchaseLocation.Marketplace(it, "Ozon") }
            ?: PurchaseLocation.FreeText("Ozon")
        return tea.copy(purchaseLocations = listOf(source), receiptKey = if (alreadyRecorded) null else key)
    }
}

private val productUrl = Regex(
    """(?i)(?:^|\s)https://(?:www\.)?ozon\.ru/(?:product/(?:[^\s/?#]+-)?([1-9][0-9]{0,18})|t/([a-z0-9_-]{1,80}))/?(?:[?#]\S*)?(?=\s|$)""",
)

fun sharedOzon(text: String): OzonProduct? {
    if (text.length > 4096 || Regex("(?i)https?://").findAll(text).count() != 1) return null
    val match = productUrl.find(text.trim()) ?: return null
    val name = text.trim().take(match.range.first).trim().lineSequence().last().trim().take(200)
    return runCatching {
        OzonProduct(name, match.groups[1]?.value, match.groups[2]?.value)
    }.getOrNull()
}
