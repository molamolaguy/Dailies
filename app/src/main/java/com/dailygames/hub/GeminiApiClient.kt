package com.dailygames.hub

import android.graphics.Bitmap
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL

/**
 * Lightweight, zero-dependency Gemini Developer API client (BYOK via Google AI Studio).
 * Streams multimodal responses (live WebView screenshot + visible DOM text) over SSE so the
 * floating Neural Expressive popup works with cloud models like Gemini 4 Hydrogen, Neon, Carbon,
 * and 3.5 Flash-Lite without adding any third-party SDK bloat.
 */
object GeminiApiClient {

    private const val API_BASE = "https://generativelanguage.googleapis.com/v1beta/models"
    private const val MAX_IMAGE_EDGE = 1024
    private const val JPEG_QUALITY = 82

    data class ApiModelSpec(
        val profileId: String,
        val modelId: String,
        val label: String,
        val shortName: String,
        val subtitle: String
    )

    val MODELS: List<ApiModelSpec> = listOf(
        ApiModelSpec(
            profileId = "api:gemini-4-hydrogen",
            modelId = "gemini-4-hydrogen",
            label = "Gemini 4 Hydrogen (API)",
            shortName = "Hydrogen",
            subtitle = "Fast Gemini 4 multimodal model (free & paid API tiers)"
        ),
        ApiModelSpec(
            profileId = "api:gemini-3.5-flash-lite",
            modelId = "gemini-3.5-flash-lite",
            label = "Gemini 3.5 Flash-Lite (API)",
            shortName = "Flash-Lite",
            subtitle = "Ultra-fast, lightweight API model (free & paid tiers)"
        ),
        ApiModelSpec(
            profileId = "api:gemini-4-neon",
            modelId = "gemini-4-neon",
            label = "Gemini 4 Neon (API)",
            shortName = "Neon",
            subtitle = "Deeper reasoning & analysis (paid API tier)"
        ),
        ApiModelSpec(
            profileId = "api:gemini-4-carbon",
            modelId = "gemini-4-carbon",
            label = "Gemini 4 Carbon (API)",
            shortName = "Carbon",
            subtitle = "Strongest frontier reasoning model (paid API tier)"
        )
    )

    fun isApiProfile(profileId: String?): Boolean =
        profileId != null && profileId.startsWith("api:")

    fun specForProfile(profileId: String?): ApiModelSpec? =
        MODELS.firstOrNull { it.profileId == profileId }

    fun shortNameForProfile(profileId: String?): String =
        specForProfile(profileId)?.shortName ?: "Gemini"

    fun maskKey(key: String): String {
        val k = key.trim()
        if (k.length <= 8) return if (k.isEmpty()) "" else "••••"
        return "${k.take(4)}••••${k.takeLast(4)}"
    }

    /** Validates the API key against the model metadata endpoint (zero token cost). */
    suspend fun testApiKey(apiKey: String, profileId: String): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val key = apiKey.trim()
        if (key.isEmpty()) return@withContext false to "No API key saved yet."
        val spec = specForProfile(profileId) ?: MODELS.first()
        var conn: HttpURLConnection? = null
        try {
            val url = URL("$API_BASE/${spec.modelId}")
            conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 10_000
                readTimeout = 10_000
                setRequestProperty("x-goog-api-key", key)
                setRequestProperty("Accept", "application/json")
            }
            val code = conn.responseCode
            if (code in 200..299) {
                true to "API key verified · ${spec.label} ready"
            } else {
                val errBody = runCatching {
                    conn.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
                }.getOrDefault("")
                false to parseHttpError(code, errBody, spec.label)
            }
        } catch (e: Throwable) {
            false to "Couldn't reach Gemini API: ${e.message ?: "check internet connection"}."
        } finally {
            conn?.disconnect()
        }
    }

    /** Streams a multimodal response from the Gemini Developer API over SSE. */
    fun streamHint(
        apiKey: String,
        profileId: String,
        bitmap: Bitmap?,
        pageText: String,
        gameName: String,
        userRequest: String
    ): Flow<String> = flow {
        val key = apiKey.trim()
        if (key.isEmpty()) {
            throw IllegalStateException("Add your Google AI Studio API key in Settings → Game Enhancements → Agentic Assistance.")
        }
        val spec = specForProfile(profileId) ?: MODELS.first()
        val hasImage = bitmap != null && !bitmap.isRecycled && bitmap.width > 0 && bitmap.height > 0
        val jpegBase64 = if (hasImage && bitmap != null) encodeJpegBase64(bitmap) else null

        val prompt = GeminiNanoHelper.buildPrompt(
            gameName = gameName,
            pageText = pageText,
            userRequest = userRequest,
            hasScreenshot = jpegBase64 != null
        )

        val parts = JSONArray()
        if (jpegBase64 != null) {
            parts.put(JSONObject().apply {
                put("inlineData", JSONObject().apply {
                    put("mimeType", "image/jpeg")
                    put("data", jpegBase64)
                })
            })
        }
        parts.put(JSONObject().apply { put("text", prompt) })

        val body = JSONObject().apply {
            put("contents", JSONArray().apply {
                put(JSONObject().apply {
                    put("role", "user")
                    put("parts", parts)
                })
            })
            put("generationConfig", JSONObject().apply {
                put("temperature", 0.4)
                put("maxOutputTokens", 512)
            })
        }

        var conn: HttpURLConnection? = null
        try {
            val url = URL("$API_BASE/${spec.modelId}:streamGenerateContent?alt=sse")
            conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 15_000
                readTimeout = 45_000
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("Accept", "text/event-stream")
                setRequestProperty("x-goog-api-key", key)
            }
            conn.outputStream.use { os ->
                os.write(body.toString().toByteArray(Charsets.UTF_8))
                os.flush()
            }

            val code = conn.responseCode
            if (code !in 200..299) {
                val errBody = runCatching {
                    conn.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
                }.getOrDefault("")
                throw IllegalStateException(parseHttpError(code, errBody, spec.label))
            }

            BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { reader ->
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val line = reader.readLine() ?: break
                    if (!line.startsWith("data:")) continue
                    val jsonStr = line.removePrefix("data:").trim()
                    if (jsonStr.isEmpty() || jsonStr == "[DONE]") continue
                    val textChunk = extractTextFromSseChunk(jsonStr)
                    if (textChunk.isNotEmpty()) emit(textChunk)
                }
            }
        } finally {
            conn?.disconnect()
        }
    }.flowOn(Dispatchers.IO)

    private fun extractTextFromSseChunk(jsonStr: String): String {
        val obj = runCatching { JSONObject(jsonStr) }.getOrNull() ?: return ""
        val candidates = obj.optJSONArray("candidates") ?: return ""
        if (candidates.length() == 0) return ""
        val content = candidates.optJSONObject(0)?.optJSONObject("content") ?: return ""
        val parts = content.optJSONArray("parts") ?: return ""
        val sb = StringBuilder()
        for (i in 0 until parts.length()) {
            val part = parts.optJSONObject(i) ?: continue
            // Skip internal thinking parts so the compact popup stays crisp and direct.
            if (part.optBoolean("thought", false)) continue
            val t = part.optString("text", "")
            if (t.isNotEmpty()) sb.append(t)
        }
        return sb.toString()
    }

    private fun encodeJpegBase64(src: Bitmap): String? {
        val w = src.width
        val h = src.height
        if (w <= 0 || h <= 0) return null
        val longest = maxOf(w, h)
        val scaled = if (longest > MAX_IMAGE_EDGE) {
            val scale = MAX_IMAGE_EDGE.toFloat() / longest.toFloat()
            Bitmap.createScaledBitmap(
                src,
                (w * scale).toInt().coerceAtLeast(1),
                (h * scale).toInt().coerceAtLeast(1),
                true
            )
        } else {
            src
        }
        return try {
            val baos = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, baos)
            Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
        } catch (_: Throwable) {
            null
        } finally {
            if (scaled !== src && !scaled.isRecycled) scaled.recycle()
        }
    }

    private fun parseHttpError(code: Int, rawBody: String, modelLabel: String): String {
        val apiMsg = runCatching {
            JSONObject(rawBody).optJSONObject("error")?.optString("message", "").orEmpty()
        }.getOrDefault("")
        return when (code) {
            400 -> if (apiMsg.contains("API key", ignoreCase = true)) {
                "Invalid Gemini API key. Check your key in Settings → Game Enhancements."
            } else {
                apiMsg.ifEmpty { "Gemini API rejected that request (400)." }
            }
            401, 403 -> "Invalid or unauthorized Gemini API key. Verify it in Google AI Studio."
            404 -> "$modelLabel isn't enabled for this API key (try Gemini 4 Hydrogen or 3.5 Flash-Lite)."
            429 -> "Gemini API rate limit or quota reached — try again in a moment."
            else -> apiMsg.ifEmpty { "Gemini API error ($code). Try again." }
        }
    }
}
