package com.example.data.local.entity

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "bot_settings")
data class BotSettingEntity(
    @PrimaryKey
    val id: Int = 1,

    // eBay Browse API (Application Token, Client Credentials)
    val ebayClientId: String = "",
    val ebayClientSecret: String = "",
    val ebayUseSandbox: Boolean = false,
    val ebayMarketplaceId: String = "EBAY_DE",

    // AliExpress Affiliate API
    val aliAppKey: String = "",
    val aliAppSecret: String = "",
    val aliTrackingId: String = "",

    // Scan
    val searchKeywords: String = "Handyhalterung, LED Streifen, Kabelorganizer",
    val productsPerKeyword: Int = 10,
    val ebayCandidatesPerProduct: Int = 5,

    // Zuordnung
    val minConfidence: Int = 40, // darunter wird ein Treffer verworfen
    val autoAcceptConfidence: Int = 85, // ab hier gilt ein Treffer als sicher
    val autoAdjustThreshold: Boolean = true, // Auto-Schwelle aus Prüf-Entscheidungen lernen

    val notificationsEnabled: Boolean = true,
    val lastScanRun: Long = 0L,

    // eBay Sell API (User-OAuth, Authorization-Code-Grant) – fürs automatische Einstellen
    val ebayRuName: String = "", // "eBay Redirect URL name" aus dem Developer-Portal
    val ebayUserAccessToken: String = "",
    val ebayUserRefreshToken: String = "",
    val ebayUserTokenExpiresAt: Long = 0L,
    val ebayFulfillmentPolicyId: String = "",
    val ebayPaymentPolicyId: String = "",
    val ebayReturnPolicyId: String = "",
    val ebayMerchantLocationKey: String = "",
    val ebayDefaultCategoryId: String = "",

    // Titel-/Bild-Neugenerierung + automatisches Einstellen
    val autoListEnabled: Boolean = false, // Hauptschalter: AUS lassen, bis alles geprüft und eingerichtet ist
    val listingMarkupPercent: Int = 20, // Aufschlag auf den eBay-Vergleichspreis für den eigenen Angebotspreis
    val listingQuantity: Int = 1
) {
    fun hasEbayKeys(): Boolean = ebayClientId.isNotBlank() && ebayClientSecret.isNotBlank()

    fun hasAliKeys(): Boolean = aliAppKey.isNotBlank() && aliAppSecret.isNotBlank() && aliTrackingId.isNotBlank()

    fun keywordList(): List<String> =
        searchKeywords.split(",", ";", "\n").map { it.trim() }.filter { it.isNotEmpty() }

    fun hasEbayUserToken(): Boolean = ebayUserRefreshToken.isNotBlank()

    /** Alles vorhanden, was zum tatsächlichen Einstellen bei eBay nötig ist. */
    fun hasListingSetup(): Boolean =
        hasEbayUserToken() &&
            ebayFulfillmentPolicyId.isNotBlank() &&
            ebayPaymentPolicyId.isNotBlank() &&
            ebayReturnPolicyId.isNotBlank() &&
            ebayMerchantLocationKey.isNotBlank() &&
            ebayDefaultCategoryId.isNotBlank()
}
