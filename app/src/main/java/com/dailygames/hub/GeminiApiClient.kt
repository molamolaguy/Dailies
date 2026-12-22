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
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Lightweight, zero-dependency Gemini Developer API client (BYOK via Google AI Studio).
 * Streams multimodal responses (live WebView screenshot + visible DOM/SVG text) over SSE so the
 * floating Neural Expressive popup works with 100% free-tier cloud models (Gemini Helium,
 * Gemini 3.8 Flash, Gemini 4 Hydrogen, Gemini 3.6 Flash, and 3.5 Flash-Lite) without SDK bloat.
 */
object GeminiApiClient {

    private const val API_BASE = "https://generativelanguage.googleapis.com/v1beta/models"
    private const val MAX_IMAGE_EDGE = 1600
    private const val JPEG_QUALITY = 88
    private const val MAX_OUTPUT_TOKENS = 16_384

    data class ApiModelSpec(
        val profileId: String,
        val modelId: String,
        val label: String,
        val shortName: String,
        val subtitle: String
    )

    val MODELS: List<ApiModelSpec> = listOf(
        ApiModelSpec(
            profileId = "api:gemini-helium",
            modelId = "gemini-helium",
            label = "Gemini Helium (API)",
            shortName = "Helium",
            subtitle = "Latest fast reasoning model (free tier)"
        ),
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

    const val FALLBACK_PROFILE_ID = "api:gemini-helium"
    private const val HTTP_CONNECT_TIMEOUT_MS = 8_000
    private const val STAGE1_CONNECT_TIMEOUT_MS = 9_000L
    private const val STAGE2_THINKING_TIMEOUT_MS = 26_000L
    private const val STREAM_READ_TIMEOUT_MS = 60_000
    private const val PRIMARY_503_RETRY_DELAY_MS = 450L

    private val FALLBACK_ORDER = listOf(
        "api:gemini-helium",
        "api:gemini-3.8-flash",
        "api:gemini-3.6-flash",
        "api:gemini-3.5-flash-lite"
    )

    private val MULTI_STEP_GAME_RE = Regex(
        "\\b(connections|cryptic|crossword|strands|sudoku|pips|queens|tango|waffle|quordle|octordle|sedecordle|duotrigordle|nerdle|pokedoku|nintendoku|doku|immaculate|letter[- ]?boxed|spelling[- ]?bee|murmurdle|clueless|bracket\\s*city|knotwords|vertex|digits)\\b",
        RegexOption.IGNORE_CASE
    )
    private val MULTI_STEP_PROMPT_RE = Regex(
        "\\b(all (4|four)|categories|groups|spangram|anagram|cryptic|intersect|step by step|explain why|deduce|eliminate|remaining words|cross-?check)\\b",
        RegexOption.IGNORE_CASE
    )

    /**
     * Adaptive reasoning depth:
     * - `"LOW"` strictly when the player asks for a quick spoiler-free nudge/hint (`wantsHintOnly`).
     * - `"HIGH"` for follow-up / correction turns (`hasPriorTurns`), multi-constraint logic/word/grid/cryptic
     *   games, or explicit multi-step deduction requests.
     * - `"MEDIUM"` baseline everywhere else (geography, visual trivia, general identification) so models
     *   always verify visual and contextual clues before answering.
     */
    @JvmOverloads
    fun chooseThinkingLevel(
        gameName: String,
        gameMeta: String,
        userRequest: String,
        hasPriorTurns: Boolean = false
    ): String {
        if (GeminiNanoHelper.wantsHintOnly(userRequest)) return "LOW"
        val combinedGame = "$gameName $gameMeta"
        if (hasPriorTurns ||
            MULTI_STEP_PROMPT_RE.containsMatchIn(userRequest) ||
            MULTI_STEP_GAME_RE.containsMatchIn(combinedGame)
        ) {
            return "HIGH"
        }
        return "MEDIUM"
    }

    /**
     * Ordered free-tier failover chain starting with [spec]:
     * - Hydrogen  -> Helium -> 3.8 Flash -> 3.6 Flash -> Flash-Lite
     * - Helium    -> 3.8 Flash -> 3.6 Flash -> Flash-Lite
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

    internal class RetriableApiException(val httpCode: Int, message: String) : IllegalStateException(message)
    internal class NonRetriableApiException(message: String) : IllegalStateException(message)
    private class Http400ApiException(
        val mentionsThoughtSignature: Boolean,
        message: String
    ) : IllegalStateException(message)

    internal fun buildContentsJson(
        history: List<GeminiNanoHelper.ChatTurn>,
        currentUserParts: JSONArray,
        includeThoughtSignatures: Boolean = true
    ): JSONArray {
        val contents = JSONArray()
        for (turn in history.takeLast(6)) {
            val u = turn.user.trim()
            val a = turn.assistant.trim()
            if (u.isEmpty() || a.isEmpty()) continue
            contents.put(JSONObject().apply {
                put("role", "user")
                put("parts", JSONArray().put(JSONObject().put("text", u)))
            })
            val modelPart = JSONObject().apply {
                put("text", a)
                val sig = turn.thoughtSignature?.trim()
                if (includeThoughtSignatures && !sig.isNullOrEmpty()) {
                    put("thoughtSignature", sig)
                }
            }
            contents.put(JSONObject().apply {
                put("role", "model")
                put("parts", JSONArray().put(modelPart))
            })
        }
        contents.put(JSONObject().apply {
            put("role", "user")
            put("parts", currentUserParts)
        })
        return contents
    }

    /**
     * Streams a multimodal response from the Gemini Developer API over SSE.
     * Supports multi-turn [history] with `thoughtSignature` preservation, native `systemInstruction`,
     * catalog [gameMeta], adaptive thinking depth, and a two-stage reasoning-aware multi-hop failover chain.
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
        onFallback: ((ApiModelSpec) -> Unit)? = null,
        onReasoning: (() -> Unit)? = null,
        onThoughtSignature: ((String, String) -> Unit)? = null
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
        val hasPriorTurns = history.any { it.user.isNotBlank() && it.assistant.isNotBlank() }
        val thinkingLevel = chooseThinkingLevel(gameName, gameMeta, userRequest, hasPriorTurns = hasPriorTurns)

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

        val hasHistorySignatures = history.takeLast(6).any { !it.thoughtSignature.isNullOrBlank() }
        val contentsWithSigs = buildContentsJson(history, currentUserParts, includeThoughtSignatures = true)
        val contentsNoSigs by lazy { buildContentsJson(history, currentUserParts, includeThoughtSignatures = false) }
        var stripSignaturesForRemaining = false

        val specsToTry = fallbackChainFor(primarySpec)
        var lastError: Throwable? = null

        for ((idx, spec) in specsToTry.withIndex()) {
            val hasNextFallback = idx + 1 < specsToTry.size
            if (idx > 0) {
                onFallback?.invoke(spec)
            }
            var emittedAny = false
            var capturedSignature: String? = null
            var retried503 = false
            var retriedWithoutSigs = false
            var retriedWithoutThinking = false

            while (true) {
                val activeContents = if (stripSignaturesForRemaining || retriedWithoutSigs || retriedWithoutThinking) {
                    if (hasHistorySignatures) contentsNoSigs else contentsWithSigs
                } else {
                    contentsWithSigs
                }
                val activeThinkingLevel = if (retriedWithoutThinking) null else thinkingLevel

                try {
                    streamSingleModel(
                        apiKey = key,
                        spec = spec,
                        systemInstruction = systemInstruction,
                        contents = activeContents,
                        thinkingLevel = activeThinkingLevel,
                        enableWatchdog = hasNextFallback,
                        onReasoning = onReasoning,
                        onSignature = { sig -> capturedSignature = sig }
                    ) { chunk ->
                        emittedAny = true
                        emit(chunk)
                    }
                    if (emittedAny) {
                        capturedSignature?.takeIf { it.isNotBlank() }?.let { sig ->
                            onThoughtSignature?.invoke(sig, spec.modelId)
                        }
                        return@flow
                    }
                    if (!hasNextFallback) {
                        return@flow
                    }
                    lastError = IllegalStateException("${spec.label} returned an empty response.")
                    break
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: NonRetriableApiException) {
                    throw e
                } catch (e: Http400ApiException) {
                    if (!emittedAny && e.mentionsThoughtSignature && hasHistorySignatures && !retriedWithoutSigs && !stripSignaturesForRemaining) {
                        retriedWithoutSigs = true
                        stripSignaturesForRemaining = true
                        continue
                    }
                    if (!emittedAny && !retriedWithoutThinking) {
                        retriedWithoutThinking = true
                        if (hasHistorySignatures) stripSignaturesForRemaining = true
                        continue
                    }
                    val asRetriable = RetriableApiException(400, e.message ?: "Gemini API rejected that request (400).")
                    if (!hasNextFallback || emittedAny) throw asRetriable
                    lastError = asRetriable
                    break
                } catch (e: Throwable) {
                    if (!emittedAny && idx == 0 && !retried503 && e is RetriableApiException && e.httpCode == 503) {
                        retried503 = true
                        delay(PRIMARY_503_RETRY_DELAY_MS)
                        continue
                    }
                    val canFallback = hasNextFallback && !emittedAny && (
                        e is RetriableApiException ||
                            e is java.net.SocketTimeoutException ||
                            e is java.io.IOException
                        )
                    if (!canFallback) throw e
                    lastError = e
                    break
                }
            }
        }
        if (lastError != null) throw lastError
    }.flowOn(Dispatchers.IO)

    private fun monotonicMs(): Long = System.nanoTime() / 1_000_000L

    private suspend fun streamSingleModel(
        apiKey: String,
        spec: ApiModelSpec,
        systemInstruction: String,
        contents: JSONArray,
        thinkingLevel: String?,
        enableWatchdog: Boolean,
        onReasoning: (() -> Unit)?,
        onSignature: (String) -> Unit,
        onChunk: suspend (String) -> Unit
    ) = coroutineScope {
        val genConfig = JSONObject().apply {
            put("maxOutputTokens", MAX_OUTPUT_TOKENS)
            if (thinkingLevel != null) {
                put("thinkingConfig", JSONObject().apply {
                    put("thinkingLevel", thinkingLevel)
                })
            } else {
                put("temperature", 0.35)
            }
        }
        val body = JSONObject().apply {
            put("systemInstruction", JSONObject().apply {
                put("parts", JSONArray().put(JSONObject().put("text", systemInstruction)))
            })
            put("contents", contents)
            put("generationConfig", genConfig)
        }

        val connRef = AtomicReference<HttpURLConnection?>(null)
        val firstVisibleTokenReceived = AtomicBoolean(false)
        val watchdogTriggered = AtomicBoolean(false)
        val reasoningNotified = AtomicBoolean(false)
        val watchdogDeadlineMs = AtomicLong(monotonicMs() + STAGE1_CONNECT_TIMEOUT_MS)

        fun enterStage2Reasoning() {
            watchdogDeadlineMs.set(monotonicMs() + STAGE2_THINKING_TIMEOUT_MS)
            if (reasoningNotified.compareAndSet(false, true)) {
                onReasoning?.invoke()
            }
        }

        val job = currentCoroutineContext()[kotlinx.coroutines.Job]
        val cancelHandle = job?.invokeOnCompletion { cause ->
            if (cause != null) runCatching { connRef.get()?.disconnect() }
        }
        val watchdogJob = if (enableWatchdog) {
            launch {
                while (!firstVisibleTokenReceived.get()) {
                    val remaining = watchdogDeadlineMs.get() - monotonicMs()
                    if (remaining <= 0L) {
                        if (!firstVisibleTokenReceived.get()) {
                            watchdogTriggered.set(true)
                            runCatching { connRef.get()?.disconnect() }
                        }
                        break
                    }
                    delay(remaining.coerceAtLeast(50L))
                }
            }
        } else null

        try {
            val url = URL("$API_BASE/${spec.modelId}:streamGenerateContent?alt=sse")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                // Always configure timeouts BEFORE opening outputStream / inputStream.
                connectTimeout = HTTP_CONNECT_TIMEOUT_MS
                readTimeout = STREAM_READ_TIMEOUT_MS
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("Accept", "text/event-stream")
                setRequestProperty("x-goog-api-key", apiKey)
            }
            connRef.set(conn)
            conn.outputStream.use { os ->
                os.write(body.toString().toByteArray(Charsets.UTF_8))
                os.flush()
            }

            val code = conn.responseCode
            if (code !in 200..299) {
                val errBody = runCatching {
                    conn.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
                }.getOrDefault("")
                throw classifyHttpFailure(code, errBody, spec.label)
            }

            // Stage 2: HTTP 200 SSE stream established; allow full reasoning window for first visible token.
            enterStage2Reasoning()

            BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { reader ->
                val dataBuffer = StringBuilder()

                suspend fun dispatchSsePayload() {
                    if (dataBuffer.isEmpty()) return
                    val jsonStr = dataBuffer.toString().trim()
                    dataBuffer.setLength(0)
                    if (jsonStr.isEmpty() || jsonStr == "[DONE]") return
                    val parsed = parseSseChunk(jsonStr, spec.label)
                    parsed.thoughtSignature?.takeIf { it.isNotBlank() }?.let(onSignature)
                    if (parsed.visibleText.isNotEmpty()) {
                        if (firstVisibleTokenReceived.compareAndSet(false, true)) {
                            watchdogJob?.cancel()
                        }
                        onChunk(parsed.visibleText)
                    } else if (parsed.hasActivity && !firstVisibleTokenReceived.get()) {
                        enterStage2Reasoning()
                    }
                }

                while (true) {
                    currentCoroutineContext().ensureActive()
                    val line = reader.readLine()
                    if (line == null) {
                        dispatchSsePayload()
                        break
                    }
                    if (line.isEmpty()) {
                        dispatchSsePayload()
                        continue
                    }
                    if (line.startsWith(":")) continue
                    if (line.startsWith("data:")) {
                        // Support both W3C multi-line `data:` events and back-to-back single-line JSON `data:` frames.
                        if (dataBuffer.isNotEmpty()) {
                            val buffered = dataBuffer.toString().trim()
                            if (buffered == "[DONE]" ||
                                (buffered.startsWith("{") && buffered.endsWith("}") && runCatching { JSONObject(buffered) }.isSuccess)
                            ) {
                                dispatchSsePayload()
                            } else {
                                dataBuffer.append('\n')
                            }
                        }
                        val piece = line.removePrefix("data:").let { if (it.startsWith(" ")) it.substring(1) else it }
                        dataBuffer.append(piece)
                    }
                }
            }
        } catch (e: Throwable) {
            if (watchdogTriggered.get() && !firstVisibleTokenReceived.get()) {
                throw java.net.SocketTimeoutException("${spec.shortName} timed out waiting for first token.")
            }
            throw e
        } finally {
            watchdogJob?.cancel()
            cancelHandle?.dispose()
            runCatching { connRef.getAndSet(null)?.disconnect() }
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

    internal data class SseChunkResult(
        val visibleText: String,
        val hasActivity: Boolean,
        val thoughtSignature: String?
    )

    private fun isInvalidApiKeyError(apiMsg: String, rawBody: String): Boolean =
        apiMsg.contains("API key", ignoreCase = true) ||
            apiMsg.contains("key not valid", ignoreCase = true) ||
            rawBody.contains("API_KEY_INVALID", ignoreCase = true)

    private fun mentionsThoughtSignatureError(apiMsg: String, rawBody: String): Boolean =
        apiMsg.contains("thought_signature", ignoreCase = true) ||
            apiMsg.contains("thoughtSignature", ignoreCase = true) ||
            rawBody.contains("thought_signature", ignoreCase = true) ||
            rawBody.contains("thoughtSignature", ignoreCase = true)

    private fun classifyHttpFailure(code: Int, rawBody: String, modelLabel: String): IllegalStateException {
        val apiMsg = runCatching {
            JSONObject(rawBody).optJSONObject("error")?.optString("message", "").orEmpty()
        }.getOrDefault("")
        val msg = parseHttpError(code, rawBody, modelLabel)
        if (code == 400 && !isInvalidApiKeyError(apiMsg, rawBody)) {
            return Http400ApiException(
                mentionsThoughtSignature = mentionsThoughtSignatureError(apiMsg, rawBody),
                message = msg
            )
        }
        if (code == 404 || code == 429 || code in 500..599) {
            return RetriableApiException(code, msg)
        }
        return NonRetriableApiException(msg)
    }

    internal fun parseSseChunk(jsonStr: String, modelLabel: String): SseChunkResult {
        val obj = runCatching { JSONObject(jsonStr) }.getOrNull() ?: return SseChunkResult("", false, null)
        val errObj = obj.optJSONObject("error")
        if (errObj != null) {
            val code = errObj.optInt("code", 500)
            throw classifyHttpFailure(code, jsonStr, modelLabel)
        }
        val blockReason = obj.optJSONObject("promptFeedback")?.optString("blockReason", "").orEmpty()
        if (blockReason.isNotEmpty()) {
            throw NonRetriableApiException("Gemini API's safety filter blocked this screen. Try describing the clue in text.")
        }
        val hasMetaActivity = obj.has("usageMetadata") || obj.has("modelVersion")
        val candidates = obj.optJSONArray("candidates")
            ?: return SseChunkResult("", hasMetaActivity, null)
        if (candidates.length() == 0) return SseChunkResult("", true, null)
        val firstCand = candidates.optJSONObject(0) ?: return SseChunkResult("", true, null)
        val finishReason = firstCand.optString("finishReason", "").uppercase()
        val content = firstCand.optJSONObject("content")
        val parts = content?.optJSONArray("parts")
        val sb = StringBuilder()
        var sawThought = false
        var latestSignature: String? = null
        if (parts != null) {
            for (i in 0 until parts.length()) {
                val part = parts.optJSONObject(i) ?: continue
                val sig = part.optString("thoughtSignature", "")
                    .ifEmpty { part.optString("thought_signature", "") }
                if (sig.isNotEmpty()) {
                    latestSignature = sig
                }
                // Skip internal thinking text so the compact popup stays crisp and direct.
                if (part.optBoolean("thought", false)) {
                    sawThought = true
                    continue
                }
                val t = part.optString("text", "")
                if (t.isNotEmpty()) sb.append(t)
            }
        }
        if (sb.isEmpty() && finishReason in BLOCKED_FINISH_REASONS) {
            throw NonRetriableApiException("Gemini API's safety filter blocked this screen. Try describing the clue in text.")
        }
        return SseChunkResult(
            visibleText = sb.toString(),
            hasActivity = sawThought || hasMetaActivity || parts != null,
            thoughtSignature = latestSignature
        )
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
            400 -> if (isInvalidApiKeyError(apiMsg, rawBody)) {
                "Invalid Gemini API key. Check your key in Settings → Game Enhancements."
            } else {
                apiMsg.ifEmpty { "Gemini API rejected that request (400)." }
            }
            401, 403 -> "Invalid or unauthorized Gemini API key. Verify it in Google AI Studio."
            404 -> "$modelLabel isn't enabled for this API key (try Gemini Helium, 3.8 Flash, 3.6 Flash, or 3.5 Flash-Lite)."
            429 -> "Gemini API rate limit or quota reached — try again in a moment."
            else -> apiMsg.ifEmpty { "Gemini API error ($code). Try again." }
        }
    }
}
