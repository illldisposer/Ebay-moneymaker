package com.example.data.listing

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import com.google.firebase.Firebase
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.GenerativeBackend
import com.google.firebase.ai.type.generationConfig
import com.google.firebase.storage.storage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream

class ListingGenerationException(message: String, cause: Throwable? = null) : Exception(message, cause)

data class GeneratedListing(
    val title: String,
    val description: String,
    val imageUrl: String
)

/**
 * Erzeugt aus einem AliExpress-Treffer einen eigenständigen eBay-Titel/-Beschreibung (Firebase AI / Gemini)
 * und eine lokal umgewandelte Bildkopie (kein 1:1-Duplikat der Originaldatei).
 *
 * Wichtig: Das macht aus dem Angebot keine eigene Ware – es bleibt inhaltlich dasselbe Produkt.
 * Die Umgehung automatischer Duplicate-Content-Erkennung ändert nichts daran, dass eBay
 * Dropshipping von einem anderen Marktplatz in den Nutzungsbedingungen untersagt.
 */
class ListingGenerator(private val context: Context, private val http: OkHttpClient) {

    private val model by lazy {
        Firebase.ai(backend = GenerativeBackend.googleAI()).generativeModel(
            modelName = "gemini-2.0-flash",
            generationConfig = generationConfig {
                temperature = 0.6f
                maxOutputTokens = 300
            }
        )
    }

    suspend fun generateTitleAndDescription(aliTitle: String, category: String): Pair<String, String> =
        withContext(Dispatchers.IO) {
            val prompt = """
                Schreibe für ein eBay-Angebot in deutscher Sprache einen neuen, eigenständig formulierten
                Produkttitel (maximal 80 Zeichen, ohne Anführungszeichen, ohne Emojis) und eine kurze
                Verkaufsbeschreibung (3-4 Sätze, sachlich, ohne Herkunfts- oder Markenbehauptungen)
                für folgendes Produkt. Formuliere komplett neu, übersetze/kopiere den Originaltitel nicht wörtlich.

                Kategorie: ${category.ifBlank { "Allgemein" }}
                Original-Produktbezeichnung (nur als Grundlage, nicht übernehmen): $aliTitle

                Antworte exakt in diesem Format, ohne weiteren Text:
                TITEL: <neuer Titel>
                BESCHREIBUNG: <neue Beschreibung>
            """.trimIndent()

            val text = try {
                model.generateContent(prompt).text.orEmpty()
            } catch (e: Exception) {
                throw ListingGenerationException("KI-Titelgenerierung fehlgeschlagen: ${e.message}", e)
            }

            val titleLine = text.lineSequence().firstOrNull { it.startsWith("TITEL:") }
                ?.removePrefix("TITEL:")?.trim()
            val descLine = text.substringAfter("BESCHREIBUNG:", "").trim()

            val title = titleLine?.take(80)?.ifBlank { null }
                ?: throw ListingGenerationException("KI hat keinen verwertbaren Titel geliefert.")
            val description = descLine.ifBlank { "Neuwertiger Artikel, schneller Versand." }
            title to description
        }

    /**
     * Lädt das Originalbild herunter und erzeugt eine veränderte lokale Kopie
     * (gespiegelt, leicht beschnitten, neu komprimiert) statt die Originaldatei zu übernehmen.
     */
    suspend fun transformImage(imageUrl: String, sku: String): File = withContext(Dispatchers.IO) {
        if (imageUrl.isBlank()) throw ListingGenerationException("Keine Bild-URL vorhanden.")

        val request = Request.Builder().url(imageUrl).build()
        val original = http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw ListingGenerationException("Bild-Download fehlgeschlagen (HTTP ${response.code}).")
            val bytes = response.body?.bytes() ?: throw ListingGenerationException("Bild-Download ohne Inhalt.")
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                ?: throw ListingGenerationException("Bild konnte nicht dekodiert werden.")
        }

        try {
            val cropMargin = 0.04f // 4 % je Seite wegschneiden
            val cropX = (original.width * cropMargin).toInt()
            val cropY = (original.height * cropMargin).toInt()
            val croppedWidth = (original.width - 2 * cropX).coerceAtLeast(1)
            val croppedHeight = (original.height - 2 * cropY).coerceAtLeast(1)
            val cropped = Bitmap.createBitmap(original, cropX, cropY, croppedWidth, croppedHeight)

            val matrix = Matrix().apply { preScale(-1f, 1f) } // horizontal spiegeln
            val flipped = Bitmap.createBitmap(cropped, 0, 0, cropped.width, cropped.height, matrix, true)

            val dir = File(context.cacheDir, "generated_listings").apply { mkdirs() }
            val outFile = File(dir, "listing_${sku}.jpg")
            FileOutputStream(outFile).use { out ->
                flipped.compress(Bitmap.CompressFormat.JPEG, 90, out)
            }
            if (cropped !== original) cropped.recycle()
            flipped.recycle()
            outFile
        } finally {
            original.recycle()
        }
    }

    /**
     * Lädt die lokal umgewandelte Bilddatei zu Firebase Storage hoch und gibt die öffentliche
     * Download-URL zurück – eBay muss das Bild von einer erreichbaren URL laden können,
     * ein lokaler Dateipfad auf dem Handy reicht dafür nicht.
     * Voraussetzung: Firebase Storage ist für dieses Firebase-Projekt aktiviert (Firebase-Konsole).
     */
    suspend fun uploadImage(file: File, sku: String): String = withContext(Dispatchers.IO) {
        try {
            val ref = Firebase.storage.reference.child("ebay_listings/$sku.jpg")
            ref.putFile(android.net.Uri.fromFile(file)).await()
            ref.downloadUrl.await().toString()
        } catch (e: Exception) {
            throw ListingGenerationException("Bild-Upload zu Firebase Storage fehlgeschlagen: ${e.message}", e)
        }
    }

    suspend fun generate(aliTitle: String, aliImageUrl: String, category: String, sku: String): GeneratedListing {
        val (title, description) = generateTitleAndDescription(aliTitle, category)
        val localFile = transformImage(aliImageUrl, sku)
        val publicUrl = uploadImage(localFile, sku)
        return GeneratedListing(title, description, publicUrl)
    }
}
