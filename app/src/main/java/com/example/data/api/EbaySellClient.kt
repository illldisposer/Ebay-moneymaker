package com.example.data.api

import android.util.Base64
import com.example.data.local.entity.BotSettingEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

class EbaySellApiException(message: String) : Exception(message)

data class EbayUserToken(
    val accessToken: String,
    val refreshToken: String,
    val expiresAtMillis: Long
)

/**
 * eBay Sell API (Inventory + Account), User-OAuth mit Authorization-Code-Grant.
 * Getrennt von EbayBrowseClient (Application-Token, nur lesend).
 *
 * Login-Ablauf (einmalig, manuell durch den Nutzer):
 * 1) authorizeUrl() im Browser öffnen, bei eBay einloggen und die Scopes bestätigen.
 * 2) eBay leitet auf die hinterlegte RuName-Rückgabeseite um; die URL enthält "?code=...".
 *    Diesen Code aus der Adressleiste kopieren.
 * 3) exchangeCode() tauscht den Code gegen Access-/Refresh-Token.
 * Danach erneuert ensureAccessToken() den Access-Token automatisch per Refresh-Token
 * (eBay-Refresh-Token ist ca. 18 Monate gültig, Access-Token nur ca. 2 Stunden).
 */
class EbaySellClient(private val http: OkHttpClient = DEFAULT_HTTP) {

    private fun authBase(settings: BotSettingEntity): String =
        if (settings.ebayUseSandbox) "https://auth.sandbox.ebay.com" else "https://auth.ebay.com"

    private fun apiBase(settings: BotSettingEntity): String =
        if (settings.ebayUseSandbox) "https://api.sandbox.ebay.com" else "https://api.ebay.com"

    private val scopes = listOf(
        "https://api.ebay.com/oauth/api_scope/sell.inventory",
        "https://api.ebay.com/oauth/api_scope/sell.account"
    ).joinToString(" ")

    /** URL zum Öffnen im Browser für den eBay-Login (Schritt 1 oben). */
    fun authorizeUrl(settings: BotSettingEntity): String {
        if (settings.ebayRuName.isBlank()) throw EbaySellApiException("RuName (Redirect URL name) fehlt in den Einstellungen.")
        return authBase(settings).toHttpUrl().newBuilder()
            .addPathSegment("oauth2")
            .addPathSegment("authorize")
            .addQueryParameter("client_id", settings.ebayClientId.trim())
            .addQueryParameter("redirect_uri", settings.ebayRuName.trim())
            .addQueryParameter("response_type", "code")
            .addQueryParameter("scope", scopes)
            .addQueryParameter("prompt", "login")
            .build()
            .toString()
    }

    /** Tauscht den Code aus der Redirect-URL gegen Access-/Refresh-Token (Schritt 3 oben). */
    suspend fun exchangeCode(settings: BotSettingEntity, code: String): EbayUserToken = withContext(Dispatchers.IO) {
        val body = FormBody.Builder()
            .add("grant_type", "authorization_code")
            .add("code", code.trim())
            .add("redirect_uri", settings.ebayRuName.trim())
            .build()
        tokenRequest(settings, body)
    }

    /** Erneuert den Access-Token per Refresh-Token. */
    suspend fun refresh(settings: BotSettingEntity): EbayUserToken = withContext(Dispatchers.IO) {
        if (settings.ebayUserRefreshToken.isBlank()) throw EbaySellApiException("Kein eBay-Login verbunden (Refresh-Token fehlt).")
        val body = FormBody.Builder()
            .add("grant_type", "refresh_token")
            .add("refresh_token", settings.ebayUserRefreshToken)
            .add("scope", scopes)
            .build()
        tokenRequest(settings, body)
    }

    /** Gibt einen gültigen Access-Token zurück, erneuert ihn bei Bedarf und meldet neue Token über [persist]. */
    suspend fun ensureAccessToken(
        settings: BotSettingEntity,
        persist: suspend (EbayUserToken) -> Unit
    ): String = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        if (settings.ebayUserAccessToken.isNotBlank() && now < settings.ebayUserTokenExpiresAt - 120_000L) {
            return@withContext settings.ebayUserAccessToken
        }
        val token = refresh(settings)
        persist(token)
        token.accessToken
    }

    private fun tokenRequest(settings: BotSettingEntity, body: FormBody): EbayUserToken {
        if (!settings.hasEbayKeys()) throw EbaySellApiException("eBay Client ID / Client Secret fehlen (Einstellungen).")
        val credentials = "${settings.ebayClientId.trim()}:${settings.ebayClientSecret.trim()}"
        val basic = Base64.encodeToString(credentials.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)

        val request = Request.Builder()
            .url("${apiBase(settings)}/identity/v1/oauth2/token")
            .header("Authorization", "Basic $basic")
            .header("Content-Type", "application/x-www-form-urlencoded")
            .post(body)
            .build()

        http.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw EbaySellApiException("eBay-Login fehlgeschlagen (HTTP ${response.code}): ${extractError(text)}")
            }
            val json = JSONObject(text)
            val access = json.optString("access_token")
            if (access.isBlank()) throw EbaySellApiException("eBay-Antwort ohne access_token.")
            // Bei reinem Refresh liefert eBay keinen neuen refresh_token zurück – den alten behalten.
            val refreshToken = json.optString("refresh_token").ifBlank { "" }
            val expiresIn = json.optLong("expires_in", 7200L)
            return EbayUserToken(
                accessToken = access,
                refreshToken = refreshToken,
                expiresAtMillis = System.currentTimeMillis() + expiresIn * 1000L
            )
        }
    }

    /** Legt das Inventar-Objekt an/aktualisiert es (Titel, Beschreibung, Bild, Zustand, Menge). */
    suspend fun upsertInventoryItem(
        settings: BotSettingEntity,
        accessToken: String,
        sku: String,
        title: String,
        description: String,
        imageUrls: List<String>,
        quantity: Int
    ) = withContext(Dispatchers.IO) {
        val json = JSONObject().apply {
            put("condition", "NEW")
            put("product", JSONObject().apply {
                put("title", title.take(80))
                put("description", description)
                put("imageUrls", JSONArray(imageUrls))
            })
            put("availability", JSONObject().apply {
                put("shipToLocationAvailability", JSONObject().apply {
                    put("quantity", quantity.coerceAtLeast(1))
                })
            })
        }

        val request = Request.Builder()
            .url("${apiBase(settings)}/sell/inventory/v1/inventory_item/${sku.urlEncode()}")
            .header("Authorization", "Bearer $accessToken")
            .header("Content-Language", "de-DE")
            .put(json.toString().toRequestBody("application/json".toMediaType()))
            .build()

        http.newCall(request).execute().use { response ->
            if (!response.isSuccessful && response.code != 204) {
                val text = response.body?.string().orEmpty()
                throw EbaySellApiException("Inventar-Objekt anlegen fehlgeschlagen (HTTP ${response.code}): ${extractError(text)}")
            }
        }
    }

    /** Erstellt ein Angebot (Preis, Richtlinien, Kategorie, Standort) für ein vorhandenes Inventar-Objekt und gibt die Offer-ID zurück. */
    suspend fun createOffer(
        settings: BotSettingEntity,
        accessToken: String,
        sku: String,
        price: Double,
        currency: String
    ): String = withContext(Dispatchers.IO) {
        if (!settings.hasListingSetup()) {
            throw EbaySellApiException("Richtlinien/Kategorie/Standort fehlen in den Einstellungen – vor dem Einstellen eintragen.")
        }
        val json = JSONObject().apply {
            put("sku", sku)
            put("marketplaceId", settings.ebayMarketplaceId.ifBlank { "EBAY_DE" })
            put("format", "FIXED_PRICE")
            put("availableQuantity", settings.listingQuantity.coerceAtLeast(1))
            put("categoryId", settings.ebayDefaultCategoryId.trim())
            put("listingDescription", "Automatisch generiertes Angebot.")
            put("pricingSummary", JSONObject().apply {
                put("price", JSONObject().apply {
                    put("value", String.format(java.util.Locale.ROOT, "%.2f", price))
                    put("currency", currency.ifBlank { "EUR" })
                })
            })
            put("listingPolicies", JSONObject().apply {
                put("fulfillmentPolicyId", settings.ebayFulfillmentPolicyId.trim())
                put("paymentPolicyId", settings.ebayPaymentPolicyId.trim())
                put("returnPolicyId", settings.ebayReturnPolicyId.trim())
            })
            put("merchantLocationKey", settings.ebayMerchantLocationKey.trim())
        }

        val request = Request.Builder()
            .url("${apiBase(settings)}/sell/inventory/v1/offer")
            .header("Authorization", "Bearer $accessToken")
            .header("Content-Language", "de-DE")
            .post(json.toString().toRequestBody("application/json".toMediaType()))
            .build()

        http.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw EbaySellApiException("Angebot anlegen fehlgeschlagen (HTTP ${response.code}): ${extractError(text)}")
            }
            val offerId = JSONObject(text).optString("offerId")
            if (offerId.isBlank()) throw EbaySellApiException("eBay-Antwort ohne offerId.")
            offerId
        }
    }

    /** Veröffentlicht ein Angebot live und gibt die (öffentliche) Listing-ID zurück. */
    suspend fun publishOffer(settings: BotSettingEntity, accessToken: String, offerId: String): String =
        withContext(Dispatchers.IO) {
            val request = Request.Builder()
                .url("${apiBase(settings)}/sell/inventory/v1/offer/${offerId.urlEncode()}/publish")
                .header("Authorization", "Bearer $accessToken")
                .post("".toRequestBody(null))
                .build()

            http.newCall(request).execute().use { response ->
                val text = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    throw EbaySellApiException("Veröffentlichen fehlgeschlagen (HTTP ${response.code}): ${extractError(text)}")
                }
                val listingId = JSONObject(text).optString("listingId")
                if (listingId.isBlank()) throw EbaySellApiException("eBay-Antwort ohne listingId.")
                listingId
            }
        }

    fun listingUrl(settings: BotSettingEntity, listingId: String): String =
        if (settings.ebayUseSandbox) "https://sandbox.ebay.de/itm/$listingId" else "https://www.ebay.de/itm/$listingId"

    private fun String.urlEncode(): String = java.net.URLEncoder.encode(this, "UTF-8")

    private fun extractError(body: String): String {
        return try {
            val json = JSONObject(body)
            val errors = json.optJSONArray("errors")
            when {
                errors != null && errors.length() > 0 -> {
                    val e = errors.optJSONObject(0)
                    e?.optString("longMessage").orEmpty().ifBlank { e?.optString("message").orEmpty() }
                }
                json.has("error_description") -> json.optString("error_description")
                json.has("error") -> json.optString("error")
                else -> body.take(200)
            }
        } catch (e: Exception) {
            body.take(200)
        }
    }

    companion object {
        private val DEFAULT_HTTP = OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
    }
}
