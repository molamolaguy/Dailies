package com.dailygames.hub

import android.graphics.Bitmap
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Lightweight, zero-dependency Gemini Developer API client (BYOK via Google AI Studio).
 * Streams multimodal responses (live WebView screenshot + visible DOM text) over SSE so the
 * floating Neural Expressive popup works with free-tier cloud models (Gemini 3.8 Flash,
 * Gemini 4 Hydrogen, Gemini 3.6 Flash, and 3.5 Flash-Lite) without third-party SDK bloat.
 */
object GeminiApiClient {

    private const val API_BASE = "https://generativelanguage.googleapis.com/v1beta/models"
    private const val MAX_IMAGE_EDGE = 1536
    private const val JPEG_QUALITY = 84

    data class ApiModelSpec(
        val profileId: String,
        val modelId: String,
        val label: String,
        val shortName: String,
        val subtitle: String
    )

    val MODELS: List<ApiModelSpec> = listOf(
        ApiModelSpec(
            profileId = "api:gemini-3.8-flash",
            modelId = "gemini-3.8-flash",
            label = "Gemini 3.8 Flash (API)",
            shortName = "3.8 Flash",
            subtitle = "Smartest Flash multimodal model (free tier)"
        ),
        ApiModelSpec(
            profileId = "api:gemini-4-hydrogen",
            modelId = "gemini-4-hydrogen",
            label = "Gemini 4 Hydrogen (API)",
            shortName = "Hydrogen",
            subtitle = "Gemini 4 multimodal model (free tier)"
        ),
        ApiModelSpec(
            profileId = "api:gemini-3.6-flash",
            modelId = "gemini-3.6-flash",
            label = "Gemini 3.6 Flash (API)",
            shortName = "3.6 Flash",
            subtitle = "Fast, reliable Flash model (free tier)"
        ),
        ApiModelSpec(
            profileId = "api:gemini-3.5-flash-lite",
            modelId = "gemini-3.5-flash-lite",
            label = "Gemini 3.5 Flash-Lite (API)",
            shortName = "Flash-Lite",
            subtitle = "High-quota lightweight safety net (free tier)"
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

    const val FALLBACK_PROFILE_ID = "api:gemini-3.8-flash"
    private const val FIRST_TOKEN_FALLBACK_TIMEOUT_MS = 8_500
    private const val STREAM_READ_TIMEOUT_MS = 45_000

    private val FALLBACK_ORDER = listOf(
        "api:gemini-3.8-flash",
        "api:gemini-3.6-flash",
        "api:gemini-3.5-flash-lite"
    )

    private val MULTI_STEP_GAME_RE = Regex(
        "\\b(connections|cryptic|crossword|strands|sudoku|pips|queens|tango|waffle|quordle|octordle|sedecordle|duotrigordle|nerdle|pokedoku|nintendoku|doku|immaculate|letter[- ]?boxed|spelling[- ]?bee|murmurdle|clueless|bracket\\s*city)\\b",
        RegexOption.IGNORE_CASE
    )
    private val MULTI_STEP_PROMPT_RE = Regex(
        "\\b(all (4|four)|categories|groups|spangram|anagram|cryptic|intersect|step by step|explain why|deduce|eliminate|remaining words)\\b",
        RegexOption.IGNORE_CASE
    )

    /**
     * Uses MEDIUM thinking for multi-constraint deduction grids/cryptics (when the user isn't
     * just asking for a quick nudge), and LOW thinking (~1s) everywhere else.
     */
    fun chooseThinkingLevel(gameName: String, gameMeta: String, userRequest: String): String {
        if (GeminiNanoHelper.wantsHintOnly(userRequest)) return "LOW"
        val combinedGame = "$gameName $gameMeta"
        if (MULTI_STEP_PROMPT_RE.containsMatchIn(userRequest) || MULTI_STEP_GAME_RE.containsMatchIn(combinedGame)) {
            return "MEDIUM"
        }
        return "LOW"
    }

    /**
     * Ordered failover chain starting with [spec]:
     * - Hydrogen  -> 3.8 Flash -> 3.6 Flash -> Flash-Lite
     * - 3.8 Flash -> 3.6 Flash -> Flash-Lite
     * - 3.6 Flash -> Flash-Lite
     * - Flash-Lite -> (end of chain)
     */
    fun fallbackChainFor(spec: ApiModelSpec): List<ApiModelSpec> {
        val out = mutableListOf(spec)
        val startIdx = FALLBACK_ORDER.indexOf(spec.profileId)
        val tailIds = if (startIdx >= 0) {
            FALLBACK_ORDER.drop(startIdx + 1)
        } else {
            FALLBACK_ORDER
        }
        for (id in tailIds) {
            specForProfile(id)?.let { out.add(it) }
        }
        return out
    }

    fun fallbackSpecFor(spec: ApiModelSpec): ApiModelSpec? =
        fallbackChainFor(spec).getOrNull(1)

    private class RetriableApiException(val httpCode: Int, message: String) : IllegalStateException(message)
    private class NonRetriableApiException(message: String) : IllegalStateException(message)

    /**
     * Streams a multimodal response from the Gemini Developer API over SSE.
     * Supports multi-turn [history], native `systemInstruction`, catalog [gameMeta], adaptive
     * thinking depth across Gemini 3.5+/4 models, and an 8.5s time-to-first-token multi-hop
     * failover chain (`Hydrogen` → `3.8 Flash` → `3.6 Flash` → `Flash-Lite`).
     */
    fun streamHint(
        apiKey: String,
        profileId: String,
        bitmap: Bitmap?,
        pageText: String,
        gameName: String,
        userRequest: String,
        gameMeta: String = "",
        history: List<GeminiNanoHelper.ChatTurn> = emptyList(),
        onFallback: ((ApiModelSpec) -> Unit)? = null
    ): Flow<String> = flow {
        val key = apiKey.trim()
        if (key.isEmpty()) {
            throw IllegalStateException("Add your Google AI Studio API key in Settings → Game Enhancements → Agentic Assistance.")
        }
        val primarySpec = specForProfile(profileId) ?: MODELS.first()
        val validBitmap = bitmap?.takeIf { !it.isRecycled && it.width > 0 && it.height > 0 }
        val jpegBase64 = validBitmap?.let { encodeJpegBase64(it) }

        val systemInstruction = GeminiNanoHelper.buildSystemInstruction(
            gameName = gameName,
            gameMeta = gameMeta,
            userRequest = userRequest,
            hasScreenshot = jpegBase64 != null,
            hasPageText = pageText.isNotBlank()
        )
        val userPromptText = GeminiNanoHelper.buildApiUserPrompt(
            pageText = pageText,
            userRequest = userRequest
        )
        val thinkingLevel = chooseThinkingLevel(gameName, gameMeta, userRequest)

        val currentUserParts = JSONArray()
        if (jpegBase64 != null) {
            currentUserParts.put(JSONObject().apply {
                put("inlineData", JSONObject().apply {
                    put("mimeType", "image/jpeg")
                    put("data", jpegBase64)
                })
            })
        }
        currentUserParts.put(JSONObject().apply { put("text", userPromptText) })

        val contents = JSONArray()
        for (turn in history.takeLast(6)) {
            val u = turn.user.trim()
            val a = turn.assistant.trim()
            if (u.isEmpty() || a.isEmpty()) continue
            contents.put(JSONObject().apply {
                put("role", "user")
                put("parts", JSONArray().put(JSONObject().put("text", u)))
            })
            contents.put(JSONObject().apply {
                put("role", "model")
                put("parts", JSONArray().put(JSONObject().put("text", a)))
            })
        }
        contents.put(JSONObject().apply {
            put("role", "user")
            put("parts", currentUserParts)
        })

        val specsToTry = fallbackChainFor(primarySpec)
        var lastError: Throwable? = null

        for ((idx, spec) in specsToTry.withIndex()) {
            val hasNextFallback = idx + 1 < specsToTry.size
            if (idx > 0) {
                onFallback?.invoke(spec)
            }
            var emittedAny = false
            try {
                streamSingleModel(
                    apiKey = key,
                    spec = spec,
                    systemInstruction = systemInstruction,
                    contents = contents,
                    thinkingLevel = thinkingLevel,
                    firstTokenTimeoutMs = if (hasNextFallback) FIRST_TOKEN_FALLBACK_TIMEOUT_MS else 0
                ) { chunk ->
                    emittedAny = true
                    emit(chunk)
                }
                if (emittedAny || !hasNextFallback) {
                    return@flow
                }
                lastError = IllegalStateException("${spec.label} returned an empty response.")
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: NonRetriableApiException) {
                throw e
            } catch (e: Throwable) {
                val canFallback = hasNextFallback && !emittedAny && (
                    e is RetriableApiException ||
                        e is java.net.SocketTimeoutException ||
                        e is java.io.IOException
                    )
                if (!canFallback) throw e
                lastError = e
            }
        }
        if (lastError != null) throw lastError
    }.flowOn(Dispatchers.IO)

    private suspend fun streamSingleModel(
        apiKey: String,
        spec: ApiModelSpec,
        systemInstruction: String,
        contents: JSONArray,
        thinkingLevel: String,
        firstTokenTimeoutMs: Int,
        onChunk: suspend (String) -> Unit
    ) = coroutineScope {
        val genConfig = JSONObject().apply {
            put("maxOutputTokens", 4096)
            put("thinkingConfig", JSONObject().apply {
                put("thinkingLevel", thinkingLevel)
            })
        }
        val body = JSONObject().apply {
            put("systemInstruction", JSONObject().apply {
                put("parts", JSONArray().put(JSONObject().put("text", systemInstruction)))
            })
            put("contents", contents)
            put("generationConfig", genConfig)
        }

        var conn: HttpURLConnection? = null
        val firstTokenReceived = AtomicBoolean(false)
        val watchdogTriggered = AtomicBoolean(false)
        val job = currentCoroutineContext()[kotlinx.coroutines.Job]
        val cancelHandle = job?.invokeOnCompletion { cause ->
            if (cause != null) runCatching { conn?.disconnect() }
        }
        val watchdogJob = if (firstTokenTimeoutMs > 0) {
            launch {
                delay(firstTokenTimeoutMs.toLong())
                if (!firstTokenReceived.get()) {
                    watchdogTriggered.set(true)
                    runCatching { conn?.disconnect() }
                }
            }
        } else null

        try {
            val url = URL("$API_BASE/${spec.modelId}:streamGenerateContent?alt=sse")
            conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = if (firstTokenTimeoutMs > 0) firstTokenTimeoutMs else 12_000
                readTimeout = if (firstTokenTimeoutMs > 0) firstTokenTimeoutMs else STREAM_READ_TIMEOUT_MS
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("Accept", "text/event-stream")
                setRequestProperty("x-goog-api-key", apiKey)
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
                val msg = parseHttpError(code, errBody, spec.label)
                if (code == 404 || code == 429 || code in 500..599) {
                    throw RetriableApiException(code, msg)
                }
                throw NonRetriableApiException(msg)
            }

            BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { reader ->
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val line = reader.readLine() ?: break
                    if (!line.startsWith("data:")) continue
                    val jsonStr = line.removePrefix("data:").trim()
                    if (jsonStr.isEmpty() || jsonStr == "[DONE]") continue
                    val textChunk = extractTextFromSseChunk(jsonStr, spec.label)
                    if (textChunk.isNotEmpty()) {
                        if (firstTokenReceived.compareAndSet(false, true)) {
                            watchdogJob?.cancel()
                            runCatching { conn.readTimeout = STREAM_READ_TIMEOUT_MS }
                        }
                        onChunk(textChunk)
                    }
                }
            }
        } catch (e: Throwable) {
            if (watchdogTriggered.get() && !firstTokenReceived.get()) {
                throw java.net.SocketTimeoutException("${spec.shortName} timed out waiting for first token.")
            }
            throw e
        } finally {
            watchdogJob?.cancel()
            cancelHandle?.dispose()
            conn?.disconnect()
        }
    }

    private val BLOCKED_FINISH_REASONS = setOf(
        "SAFETY",
        "RECITATION",
        "PROHIBITED_CONTENT",
        "BLOCKLIST",
        "SPII",
        "IMAGE_SAFETY"
    )

    private fun extractTextFromSseChunk(jsonStr: String, modelLabel: String): String {
        val obj = runCatching { JSONObject(jsonStr) }.getOrNull() ?: return ""
        val errObj = obj.optJSONObject("error")
        if (errObj != null) {
            val code = errObj.optInt("code", 500)
            val msg = parseHttpError(code, jsonStr, modelLabel)
            if (code == 429 || code in 500..599) throw RetriableApiException(code, msg)
            throw NonRetriableApiException(msg)
        }
        val blockReason = obj.optJSONObject("promptFeedback")?.optString("blockReason", "").orEmpty()
        if (blockReason.isNotEmpty()) {
            throw NonRetriableApiException("Gemini API's safety filter blocked this screen. Try describing the clue in text.")
        }
        val candidates = obj.optJSONArray("candidates") ?: return ""
        if (candidates.length() == 0) return ""
        val firstCand = candidates.optJSONObject(0) ?: return ""
        val finishReason = firstCand.optString("finishReason", "").uppercase()
        val content = firstCand.optJSONObject("content")
        val parts = content?.optJSONArray("parts")
        val sb = StringBuilder()
        if (parts != null) {
            for (i in 0 until parts.length()) {
                val part = parts.optJSONObject(i) ?: continue
                // Skip internal thinking parts so the compact popup stays crisp and direct.
                if (part.optBoolean("thought", false)) continue
                val t = part.optString("text", "")
                if (t.isNotEmpty()) sb.append(t)
            }
        }
        if (sb.isEmpty() && finishReason in BLOCKED_FINISH_REASONS) {
            throw NonRetriableApiException("Gemini API's safety filter blocked this screen. Try describing the clue in text.")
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
            404 -> "$modelLabel isn't enabled for this API key (try Gemini 3.8 Flash, 3.6 Flash, or 3.5 Flash-Lite)."
            429 -> "Gemini API rate limit or quota reached — try again in a moment."
            else -> apiMsg.ifEmpty { "Gemini API error ($code). Try again." }
        }
    }
}
