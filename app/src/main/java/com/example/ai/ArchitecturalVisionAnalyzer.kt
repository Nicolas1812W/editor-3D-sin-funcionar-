package com.example.ai

import android.graphics.Bitmap
import android.util.Log
import com.google.firebase.Firebase
import com.google.firebase.ai.GenerativeModel
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.QuotaExceededException
import com.google.firebase.ai.type.RequestTimeoutException
import com.google.firebase.ai.type.Schema
import com.google.firebase.ai.type.ServerException
import com.google.firebase.ai.type.ThinkingLevel
import com.google.firebase.ai.type.content
import com.google.firebase.ai.type.generationConfig
import com.google.firebase.ai.type.thinkingConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout
import org.json.JSONObject

private const val TAG = "ArchVisionAnalyzer"
private const val PRIMARY_TIMEOUT_MS = 25_000L
private const val FALLBACK_TIMEOUT_MS = 35_000L

private val TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:429|503|504)\\b")
private val NON_TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:400|401|403)\\b")
private val TRANSIENT_SERVER_ERROR_PHRASES = listOf(
    "unavailable",
    "overloaded",
    "high demand",
    "resource exhausted",
    "resource_exhausted",
    "quota",
    "rate limit",
    "too many requests",
    "deadline exceeded",
)

data class ArchitecturalAiResult(
    val zoneType: String,
    val zoneName: String,
    val wallSide: String,
    val floorMaterial: String,
    val wallMaterial: String,
    val ceilingMaterial: String,
    val hasDoorway: Boolean,
    val hasWindow: Boolean,
    val isBlurry: Boolean,
    val estimatedWidthMeters: Float,
    val estimatedDepthMeters: Float,
    val estimatedHeightMeters: Float,
    val summary: String,
)

/**
 * Multimodal architectural classifier backed by Firebase AI Logic (Gemini).
 * Uses gemini-4-hydrogen (ThinkingLevel.LOW) with split-timeout failover to
 * gemini-3.5-flash-lite (ThinkingLevel.MINIMAL) and strict structured JSON output.
 */
class ArchitecturalVisionAnalyzer {

    private val analysisSchema = Schema.obj(
        properties = mapOf(
            "zoneType" to Schema.enumeration(
                values = listOf("HABITACION", "PASILLO", "BIFURCACION", "PISO", "EXTERIOR"),
                description = "Tipo arquitectónico principal del espacio fotografiado"
            ),
            "zoneName" to Schema.string(
                description = "Nombre corto en español del espacio (ej. Pasillo Norte, Sala Principal, Cocina, Fachada)"
            ),
            "wallSide" to Schema.enumeration(
                values = listOf("FRONTAL", "IZQUIERDA", "DERECHA", "SUELO", "TECHO", "GENERAL"),
                description = "Orientación dominante observada respecto a la dirección de cámara"
            ),
            "floorMaterial" to Schema.string(
                description = "Material detectado en el suelo en español (ej. Madera, Cerámica, Hormigón)"
            ),
            "wallMaterial" to Schema.string(
                description = "Material o acabado de paredes en español (ej. Yeso blanco, Ladrillo, Pintura gris)"
            ),
            "ceilingMaterial" to Schema.string(
                description = "Material o tipo de techo en español (ej. Pladur liso, Hormigón, Cielo abierto)"
            ),
            "hasDoorway" to Schema.boolean(description = "Verdadero si se distingue una puerta o paso abierto"),
            "hasWindow" to Schema.boolean(description = "Verdadero si se distingue una ventana o ventanal"),
            "isBlurry" to Schema.boolean(description = "Verdadero si la foto está borrosa, movida o subexpuesta"),
            "estimatedWidthMeters" to Schema.double(description = "Ancho estimado del espacio en metros (1.2 a 14.0)"),
            "estimatedDepthMeters" to Schema.double(description = "Profundidad estimada del espacio en metros (2.0 a 18.0)"),
            "estimatedHeightMeters" to Schema.double(description = "Altura estimada suelo-techo en metros (2.2 a 5.5)"),
            "summary" to Schema.string(description = "Descripción técnica breve en español de la geometría observada")
        )
    )

    private fun buildConfig(level: ThinkingLevel) = generationConfig {
        responseMimeType = "application/json"
        responseSchema = analysisSchema
        maxOutputTokens = 4096
        thinkingConfig = thinkingConfig {
            thinkingLevel = level
        }
    }

    private val primaryModel: GenerativeModel by lazy {
        Firebase.ai.generativeModel(
            modelName = "gemini-4-hydrogen",
            generationConfig = buildConfig(ThinkingLevel.LOW)
        )
    }

    private val fallbackModel: GenerativeModel by lazy {
        Firebase.ai.generativeModel(
            modelName = "gemini-3.5-flash-lite",
            generationConfig = buildConfig(ThinkingLevel.MINIMAL)
        )
    }

    private fun isTransientAiFailure(e: Exception): Boolean {
        if (e is RequestTimeoutException || e is QuotaExceededException) return true
        if (e is ServerException) {
            val msg = e.message.orEmpty().lowercase()
            if ("app check" in msg || NON_TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(msg)) {
                return false
            }
            return TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(msg) ||
                TRANSIENT_SERVER_ERROR_PHRASES.any { it in msg }
        }
        return false
    }

    private suspend fun <T> runWithFallback(block: suspend (GenerativeModel) -> T): T {
        try {
            return withTimeout(PRIMARY_TIMEOUT_MS) { block(primaryModel) }
        } catch (e: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            Log.w(TAG, "Primary model timed out after ${PRIMARY_TIMEOUT_MS}ms; falling back", e)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!isTransientAiFailure(e)) throw e
            Log.w(TAG, "Primary model transient failure; falling back", e)
        }
        return withTimeout(FALLBACK_TIMEOUT_MS) { block(fallbackModel) }
    }

    /**
     * Analyzes a downscaled bitmap keyframe and returns structured architectural metadata.
     * Throws real exceptions on App Check, network, or model failures so callers surface errors transparently.
     */
    suspend fun analyzeKeyframe(
        bitmap: Bitmap,
        previousZoneHint: String?
    ): ArchitecturalAiResult {
        val hintText = if (!previousZoneHint.isNullOrBlank()) {
            "La zona anterior escaneada fue: '$previousZoneHint'. Indica si corresponde al mismo tipo de espacio o a una nueva habitación/pasillo."
        } else {
            "Esta es una fotografía inicial de un escaneo arquitectónico."
        }

        val prompt = content {
            image(bitmap)
            text(
                """
                Actúa como un experto en fotogrametría arquitectónica y topología espacial 3D.
                Analiza esta fotografía real de un entorno interior o exterior.
                $hintText
                Determina el tipo de zona (HABITACION, PASILLO, BIFURCACION, PISO o EXTERIOR), un nombre descriptivo corto en español, la orientación dominante (FRONTAL, IZQUIERDA, DERECHA, SUELO, TECHO o GENERAL), los materiales de suelo/pared/techo, si existen puertas o ventanas, si la toma está desenfocada, y dimensiones aproximadas realistas en metros.
                """.trimIndent()
            )
        }

        val jsonString = runWithFallback { model ->
            val buffer = StringBuilder()
            model.generateContentStream(prompt).collect { chunk ->
                val delta = chunk.text
                if (!delta.isNullOrEmpty()) {
                    buffer.append(delta)
                }
            }
            buffer.toString()
        }

        if (jsonString.isBlank()) {
            throw IllegalStateException("El modelo de visión devolvió una respuesta vacía.")
        }

        val obj = JSONObject(jsonString)
        return ArchitecturalAiResult(
            zoneType = obj.optString("zoneType", "HABITACION"),
            zoneName = obj.optString("zoneName", "Zona Arquitectónica").ifBlank { "Zona Arquitectónica" },
            wallSide = obj.optString("wallSide", "FRONTAL"),
            floorMaterial = obj.optString("floorMaterial", "Superficie estándar"),
            wallMaterial = obj.optString("wallMaterial", "Muro liso"),
            ceilingMaterial = obj.optString("ceilingMaterial", "Techo plano"),
            hasDoorway = obj.optBoolean("hasDoorway", false),
            hasWindow = obj.optBoolean("hasWindow", false),
            isBlurry = obj.optBoolean("isBlurry", false),
            estimatedWidthMeters = obj.optDouble("estimatedWidthMeters", 4.0).toFloat().coerceIn(1.2f, 16.0f),
            estimatedDepthMeters = obj.optDouble("estimatedDepthMeters", 5.0).toFloat().coerceIn(2.0f, 20.0f),
            estimatedHeightMeters = obj.optDouble("estimatedHeightMeters", 2.8).toFloat().coerceIn(2.2f, 6.0f),
            summary = obj.optString("summary", "Espacio arquitectónico analizado.")
        )
    }
}
