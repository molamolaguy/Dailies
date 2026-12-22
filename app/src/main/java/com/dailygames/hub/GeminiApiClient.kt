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
import java.io.EOFException
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URL
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLException

/**
 * Lightweight, zero-dependency Gemini Developer API client (BYOK via Google AI Studio).
 * Streams multimodal responses (live WebView screenshot + visible DOM/SVG text) over SSE,
 * prioritizing free-tier Gemini Helium (`gemini-helium`) with multi-layer in-place self-healing
 * (thought-stream keep-alives, heartbeat-aware stalled-shard recovery, fresh-socket retries,
 * HTTP 400 parameter/signature/image healing, 429 quota backoff + thinking step-down, and unary
 * `:generateContent` fallback) so Helium is reliably usable without errors, timeouts, or model downgrades.
 */
object GeminiApiClient {

    internal const val DEFAULT_API_BASE = "https://generativelanguage.googleapis.com/v1beta/models"

    @Volatile
    internal var apiBaseUrl: String = DEFAULT_API_BASE

    private const val MAX_IMAGE_EDGE = 1600
    private const val COMPACT_RETRY_IMAGE_EDGE = 1024
    private const val JPEG_QUALITY = 88
    private const val COMPACT_JPEG_QUALITY = 80
    internal const val HELIUM_MAX_OUTPUT_TOKENS = 65_536
    internal const val DEFAULT_MAX_OUTPUT_TOKENS = 16_384

    const val HELIUM_PROFILE_ID = "api:gemini-helium"
    const val HELIUM_MODEL_ID = "gemini-helium"
    const val FALLBACK_PROFILE_ID = HELIUM_PROFILE_ID

    data class ApiModelSpec(
        val profileId: String,
        val modelId: String,
        val displayName: String,
        val label: String,
        val shortName: String,
        val subtitle: String
    )

    val MODELS: List<ApiModelSpec> = listOf(
        ApiModelSpec(
            profileId = HELIUM_PROFILE_ID,
            modelId = HELIUM_MODEL_ID,
            displayName = "Gemini Helium",
            label = "Gemini Helium (API)",
            shortName = "Helium",
            subtitle = "Fastest frontier reasoning model (free tier, recommended)"
        ),
        ApiModelSpec(
            profileId = "api:gemini-3.8-flash",
            modelId = "gemini-3.8-flash",
            displayName = "Gemini 3.8 Flash",
            label = "Gemini 3.8 Flash (API)",
            shortName = "3.8 Flash",
            subtitle = "Multimodal Flash model (free tier)"
        ),
        ApiModelSpec(
            profileId = "api:gemini-3.6-flash",
            modelId = "gemini-3.6-flash",
            displayName = "Gemini 3.6 Flash",
            label = "Gemini 3.6 Flash (API)",
            shortName = "3.6 Flash",
            subtitle = "Fast, reliable Flash model (free tier)"
        ),
        ApiModelSpec(
            profileId = "api:gemini-3.5-flash-lite",
            modelId = "gemini-3.5-flash-lite",
            displayName = "Gemini 3.5 Flash-Lite",
            label = "Gemini 3.5 Flash-Lite (API)",
            shortName = "Flash-Lite",
            subtitle = "Lightweight low-latency model (free tier)"
        )
    )

    val HELIUM_SPEC: ApiModelSpec get() = MODELS.first()

    fun isApiProfile(profileId: String?): Boolean =
        profileId != null && profileId.startsWith("api:")

    fun isHeliumModel(modelIdOrProfile: String?): Boolean {
        val clean = modelIdOrProfile?.trim()?.lowercase(Locale.US)?.removePrefix("api:")?.removePrefix("models/").orEmpty()
        return clean == HELIUM_MODEL_ID || clean.startsWith("$HELIUM_MODEL_ID-")
    }

    /**
     * Resolves the effective profile to execute. When an API key is saved and the user is on
     * default `auto`, routes directly to [HELIUM_PROFILE_ID] so Gemini Helium is always used.
     */
    fun effectiveProfileId(selectedProfileId: String?, hasApiKey: Boolean): String {
        val norm = GeminiNanoHelper.normalizeProfileId(selectedProfileId)
        return if (hasApiKey && norm == GeminiNanoHelper.PROFILE_AUTO) {
            HELIUM_PROFILE_ID
        } else {
            norm
        }
    }

    fun specForProfile(profileId: String?): ApiModelSpec? {
        if (profileId.isNullOrBlank()) return null
        val clean = profileId.trim().lowercase(Locale.US)
        if (clean == "api:gemini-4-hydrogen" || clean == "api:gemini-hydrogen" || clean == "api:hydrogen") {
            return HELIUM_SPEC
        }
        return MODELS.firstOrNull { it.profileId == clean }
    }

    fun shortNameForProfile(profileId: String?): String =
        specForProfile(profileId)?.shortName ?: "Gemini"

    fun displayNameForProfile(profileId: String?): String =
        specForProfile(profileId)?.displayName ?: "Gemini Helium"

    /**
     * Maps an exact `modelVersion` / `modelId` reported by the Gemini API (e.g. `"gemini-helium"`,
     * `"models/gemini-helium-001"`, `"gemini-3.8-flash-001"`) to a human-readable model name that
     * accurately reflects the exact model that generated the response.
     */
    fun displayNameForModelId(rawModelId: String?, fallbackSpec: ApiModelSpec? = null): String {
        val clean = rawModelId?.trim()?.removePrefix("models/")?.removePrefix("api:").orEmpty()
        if (clean.isEmpty()) return fallbackSpec?.displayName ?: "Gemini Helium"
        val lower = clean.lowercase(Locale.US)
        MODELS.firstOrNull { lower == it.modelId || lower.startsWith("${it.modelId}-") }?.let { spec ->
            return spec.displayName
        }
        if (lower.contains("helium")) return "Gemini Helium"
        if (lower.startsWith("gemini-")) {
            return clean.split('-', '_')
                .filter { it.isNotEmpty() }
                .joinToString(" ") { tok ->
                    when (tok.lowercase(Locale.US)) {
                        "gemini" -> "Gemini"
                        "api" -> "API"
                        "lite" -> "Lite"
                        else -> tok.replaceFirstChar { c -> if (c.isLowerCase()) c.titlecase(Locale.US) else c.toString() }
                    }
                }
                .replace("Flash Lite", "Flash-Lite")
        }
        return clean
    }

    private val KEY_PREFIX_RE = Regex(
        "^(?:export\\s+)?(?:(?:gemini|google)_?api_?key|api_?key|x-goog-api-key|authorization)\\s*[:=]\\s*",
        RegexOption.IGNORE_CASE
    )
    private val BEARER_PREFIX_RE = Regex("^bearer\\s+", RegexOption.IGNORE_CASE)

    /**
     * Sanitizes a user-pasted Google AI Studio API key so accidental clipboard quotes,
     * `GEMINI_API_KEY=` / `Bearer ` prefixes, wrapped newlines, or zero-width Unicode characters
     * can never trigger `IllegalArgumentException` in HTTP headers or false `400 API_KEY_INVALID` errors.
     */
    fun sanitizeApiKey(raw: String?): String {
        if (raw.isNullOrEmpty()) return ""
        var s = raw.trim()
        while (s.length >= 2 && ((s.startsWith('"') && s.endsWith('"')) ||
                (s.startsWith('\'') && s.endsWith('\'')) ||
                (s.startsWith('`') && s.endsWith('`')))
        ) {
            s = s.substring(1, s.length - 1).trim()
        }
        s = KEY_PREFIX_RE.replaceFirst(s, "").trim()
        s = BEARER_PREFIX_RE.replaceFirst(s, "").trim()
        while (s.length >= 2 && ((s.startsWith('"') && s.endsWith('"')) ||
                (s.startsWith('\'') && s.endsWith('\'')) ||
                (s.startsWith('`') && s.endsWith('`')))
        ) {
            s = s.substring(1, s.length - 1).trim()
        }
        val sb = StringBuilder(s.length)
        for (i in s.indices) {
            val ch = s[i]
            val code = ch.code
            // Valid HTTP header / Google API key characters are printable ASCII without whitespace or quotes.
            if (code in 0x21..0x7E && ch != '"' && ch != '\'' && ch != '`') {
                sb.append(ch)
            }
        }
        return sb.toString()
    }

    /**
     * Removes `\u0000` and any unpaired UTF-16 high/low surrogates while keeping valid emoji pairs intact.
     * Prevents Google's strict proto3 JSON parser from rejecting emoji-sliced puzzle text with HTTP 400.
     */
    fun sanitizeJsonText(raw: String?): String {
        if (raw.isNullOrEmpty()) return ""
        var needsFix = false
        var i = 0
        val len = raw.length
        while (i < len) {
            val c = raw[i]
            if (c == '\u0000') {
                needsFix = true
                break
            } else if (Character.isHighSurrogate(c)) {
                if (i + 1 >= len || !Character.isLowSurrogate(raw[i + 1])) {
                    needsFix = true
                    break
                }
                i += 2
                continue
            } else if (Character.isLowSurrogate(c)) {
                needsFix = true
                break
            }
            i++
        }
        if (!needsFix) return raw
        val sb = StringBuilder(len)
        i = 0
        while (i < len) {
            val c = raw[i]
            if (c == '\u0000') {
                i++
            } else if (Character.isHighSurrogate(c)) {
                if (i + 1 < len && Character.isLowSurrogate(raw[i + 1])) {
                    sb.append(c).append(raw[i + 1])
                    i += 2
                } else {
                    i++
                }
            } else if (Character.isLowSurrogate(c)) {
                i++
            } else {
                sb.append(c)
                i++
            }
        }
        return sb.toString()
    }

    /** Truncates [raw] to at most [maxChars] UTF-16 code units without splitting a surrogate pair. */
    fun safeTruncateUtf16(raw: String?, maxChars: Int): String {
        val clean = sanitizeJsonText(raw)
        if (maxChars <= 0 || clean.isEmpty()) return ""
        if (clean.length <= maxChars) return clean
        var end = maxChars
        if (Character.isHighSurrogate(clean[end - 1])) {
            end -= 1
        }
        return if (end <= 0) "" else clean.substring(0, end)
    }

    fun maskKey(key: String): String {
        val k = sanitizeApiKey(key)
        if (k.length <= 8) return if (k.isEmpty()) "" else "••••"
        return "${k.take(4)}••••${k.takeLast(4)}"
    }

    /** Validates the API key against the model metadata endpoint (zero token cost, 1 automatic fresh-socket retry). */
    suspend fun testApiKey(apiKey: String, profileId: String): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val key = sanitizeApiKey(apiKey)
        if (key.isEmpty()) return@withContext false to "No API key saved yet."
        val effective = effectiveProfileId(profileId, hasApiKey = true)
        val spec = specForProfile(effective) ?: HELIUM_SPEC
        for (attempt in 0..1) {
            var conn: HttpURLConnection? = null
            try {
                val url = URL("$apiBaseUrl/${spec.modelId}")
                conn = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 12_000
                    readTimeout = 12_000
                    setRequestProperty("x-goog-api-key", key)
                    setRequestProperty("Accept", "application/json")
                    if (attempt > 0) setRequestProperty("Connection", "close")
                }
                val code = conn.responseCode
                if (code in 200..299) {
                    return@withContext true to "API key verified · ${spec.displayName} ready"
                }
                val errBody = runCatching {
                    conn.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
                }.getOrDefault("")
                if (attempt == 0 && code in 500..599) {
                    delay(350L)
                    continue
                }
                return@withContext false to parseHttpError(code, errBody, spec.displayName)
            } catch (e: Throwable) {
                if (attempt == 0) {
                    delay(250L)
                    continue
                }
                return@withContext false to "Couldn't reach Gemini API: ${e.message ?: "check internet connection"}."
            } finally {
                conn?.disconnect()
            }
        }
        false to "Couldn't reach Gemini API."
    }

    private const val HELIUM_HTTP_CONNECT_TIMEOUT_MS = 20_000
    private const val HELIUM_STREAM_READ_TIMEOUT_MS = 90_000
    private const val HELIUM_UNARY_READ_TIMEOUT_MS = 60_000
    private const val NON_HELIUM_HTTP_CONNECT_TIMEOUT_MS = 10_000
    private const val NON_HELIUM_STREAM_READ_TIMEOUT_MS = 60_000

    private const val DEFAULT_HELIUM_STAGE1_CONNECT_TIMEOUT_MS = 18_000L
    private const val DEFAULT_HELIUM_THOUGHT_HEARTBEAT_TIMEOUT_MS = 28_000L
    private const val DEFAULT_HELIUM_MAX_THINKING_DURATION_MS = 65_000L
    private const val NON_HELIUM_STAGE1_CONNECT_TIMEOUT_MS = 10_000L
    private const val NON_HELIUM_STAGE2_THINKING_TIMEOUT_MS = 28_000L

    private const val DEFAULT_MAX_RETRY_DELAY_CAP_MS = 16_000L
    private const val MAX_HELIUM_TRANSIENT_RETRIES = 4
    private const val MAX_HELIUM_EMPTY_STREAM_RETRIES = 2

    @Volatile
    internal var heliumStage1ConnectTimeoutMs: Long = DEFAULT_HELIUM_STAGE1_CONNECT_TIMEOUT_MS

    @Volatile
    internal var heliumThoughtHeartbeatTimeoutMs: Long = DEFAULT_HELIUM_THOUGHT_HEARTBEAT_TIMEOUT_MS

    @Volatile
    internal var heliumMaxThinkingDurationMs: Long = DEFAULT_HELIUM_MAX_THINKING_DURATION_MS

    @Volatile
    internal var maxRetryDelayCapMs: Long = DEFAULT_MAX_RETRY_DELAY_CAP_MS

    internal fun resetTestConfig() {
        apiBaseUrl = DEFAULT_API_BASE
        heliumStage1ConnectTimeoutMs = DEFAULT_HELIUM_STAGE1_CONNECT_TIMEOUT_MS
        heliumThoughtHeartbeatTimeoutMs = DEFAULT_HELIUM_THOUGHT_HEARTBEAT_TIMEOUT_MS
        heliumMaxThinkingDurationMs = DEFAULT_HELIUM_MAX_THINKING_DURATION_MS
        maxRetryDelayCapMs = DEFAULT_MAX_RETRY_DELAY_CAP_MS
    }

    private val MULTI_STEP_GAME_RE = Regex(
        "\\b(connections|cryptic|crossword|strands|sudoku|pips|queens|tango|waffle|quordle|octordle|sedecordle|duotrigordle|nerdle|pokedoku|nintendoku|doku|immaculate|letter[- ]?boxed|spelling[- ]?bee|murmurdle|clueless|bracket\\s*city|knotwords|vertex|digits)\\b",
        RegexOption.IGNORE_CASE
    )
    private val MULTI_STEP_PROMPT_RE = Regex(
        "\\b(all (4|four)|categories|groups|spangram|anagram|cryptic|intersect|step by step|explain why|deduce|eliminate|remaining words|cross-?check)\\b",
        RegexOption.IGNORE_CASE
    )
    private val RPC_RETRY_DELAY_RE = Regex("\"retryDelay\"\\s*:\\s*\"([0-9]+(?:\\.[0-9]+)?)s\"", RegexOption.IGNORE_CASE)
    private val DAILY_QUOTA_RE = Regex(
        "(?:RequestsPerDay|TokensPerDay|PerDayPerProject|GenerateRequestsPerDay|daily\\s+quota|quota.*per\\s+day)",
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

    /** Steps down thinking level during in-place Helium recovery (`HIGH -> MEDIUM -> LOW -> MINIMAL`). */
    internal fun stepDownThinkingLevel(current: String?, isHelium: Boolean): String? = when (current?.uppercase(Locale.US)) {
        "XHIGH" -> "HIGH"
        "HIGH" -> "MEDIUM"
        "MEDIUM" -> "LOW"
        "LOW" -> if (isHelium) "MINIMAL" else null
        else -> null
    }

    /**
     * Failover policy:
     * - **Gemini Helium NEVER falls back to any other model** (`listOf(HELIUM_SPEC)`): transient 429/5xx,
     *   timeouts, stalled shards, 400 parameter/signature/image mismatches, empty streams, and SSE proxy breaks
     *   are all healed in place on Helium.
     * - If a user manually selected a non-Helium model (3.8 Flash / 3.6 Flash / Flash-Lite) and it fails,
     *   it upgrades to Gemini Helium (and then stays on Helium).
     */
    fun fallbackChainFor(spec: ApiModelSpec): List<ApiModelSpec> {
        return if (spec.profileId == HELIUM_PROFILE_ID) {
            listOf(spec)
        } else {
            listOf(spec, HELIUM_SPEC)
        }
    }

    fun fallbackSpecFor(spec: ApiModelSpec): ApiModelSpec? =
        fallbackChainFor(spec).getOrNull(1)

    @JvmOverloads
    internal fun buildGenerationConfigJson(
        spec: ApiModelSpec,
        thinkingLevel: String?,
        includeThoughts: Boolean = true
    ): JSONObject {
        val helium = isHeliumModel(spec.modelId)
        return JSONObject().apply {
            put("maxOutputTokens", if (helium) HELIUM_MAX_OUTPUT_TOKENS else DEFAULT_MAX_OUTPUT_TOKENS)
            if (thinkingLevel != null) {
                put("thinkingConfig", JSONObject().apply {
                    put("thinkingLevel", thinkingLevel)
                    if (includeThoughts) {
                        // Stream thought summaries as SSE keep-alive heartbeats so mobile NATs and socket
                        // read timeouts never drop the connection while Helium reasons on HIGH thinking!
                        put("includeThoughts", true)
                    }
                })
            } else if (!helium) {
                // Gemini Helium omits custom sampling parameters (temperature / topP / topK).
                put("temperature", 0.35)
            }
        }
    }

    internal fun isDailyQuotaExhausted(errorBody: String): Boolean =
        errorBody.isNotEmpty() && DAILY_QUOTA_RE.containsMatchIn(errorBody)

    internal fun parseRetryDelayMs(retryAfterHeader: String?, errorBody: String, httpCode: Int, attempt: Int): Long {
        val cap = maxRetryDelayCapMs.coerceAtLeast(50L)
        val floor = 400L.coerceAtMost(cap)
        retryAfterHeader?.trim()?.toLongOrNull()?.let { secs ->
            if (secs in 1..120) return (secs * 1_000L).coerceIn(floor, cap)
        }
        RPC_RETRY_DELAY_RE.find(errorBody)?.groupValues?.getOrNull(1)?.toDoubleOrNull()?.let { secs ->
            if (secs > 0.0) return (secs * 1_000.0).toLong().coerceIn(floor, cap)
        }
        val base = if (httpCode == 429) {
            when (attempt) {
                0 -> 1_100L
                1 -> 2_400L
                2 -> 4_500L
                else -> 7_500L
            }
        } else {
            when (attempt) {
                0 -> 500L
                1 -> 1_200L
                2 -> 2_400L
                else -> 4_000L
            }
        }
        return base.coerceAtMost(cap)
    }

    private fun isDeadPooledSocketError(e: Throwable): Boolean {
        if (e is EOFException) return true
        if (e is SocketException || e is SSLException) {
            val m = e.message.orEmpty().lowercase(Locale.US)
            return m.contains("reset") || m.contains("broken pipe") || m.contains("closed") || m.contains("aborted") || m.contains("eof")
        }
        return false
    }

    internal class RetriableApiException(
        val httpCode: Int,
        message: String,
        val retryDelayMs: Long = 0L,
        val isDailyQuota: Boolean = false
    ) : IllegalStateException(message)

    internal class NonRetriableApiException(message: String) : IllegalStateException(message)

    private class Http400ApiException(
        val mentionsThoughtSignature: Boolean,
        message: String
    ) : IllegalStateException(message)

    internal fun buildContentsJson(
        history: List<GeminiNanoHelper.ChatTurn>,
        currentUserParts: JSONArray,
        includeThoughtSignatures: Boolean = true,
        targetModelId: String? = null
    ): JSONArray {
        val contents = JSONArray()
        for (turn in history.takeLast(6)) {
            val u = sanitizeJsonText(turn.user.trim())
            val a = sanitizeJsonText(turn.assistant.trim())
            if (u.isEmpty() || a.isEmpty()) continue
            contents.put(JSONObject().apply {
                put("role", "user")
                put("parts", JSONArray().put(JSONObject().put("text", u)))
            })
            val modelPart = JSONObject().apply {
                put("text", a)
                val sig = turn.thoughtSignature?.trim()
                val turnModel = turn.modelId?.trim()?.removePrefix("models/")
                val targetClean = targetModelId?.trim()?.removePrefix("models/")
                val modelMatches = targetClean == null ||
                    turnModel.isNullOrEmpty() ||
                    turnModel == targetClean ||
                    (isHeliumModel(turnModel) && isHeliumModel(targetClean))
                if (includeThoughtSignatures && modelMatches && !sig.isNullOrEmpty()) {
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

    private fun buildUserParts(jpegBase64: String?, userPromptText: String): JSONArray {
        val parts = JSONArray()
        if (jpegBase64 != null) {
            parts.put(JSONObject().apply {
                put("inlineData", JSONObject().apply {
                    put("mimeType", "image/jpeg")
                    put("data", jpegBase64)
                })
            })
        }
        parts.put(JSONObject().apply { put("text", sanitizeJsonText(userPromptText)) })
        return parts
    }

    /**
     * Streams a multimodal response from the Gemini Developer API over SSE.
     * Prioritizes `gemini-helium` with multi-layer in-place self-healing (never falling back away from Helium)
     * and reports the exact served `modelVersion` via [onModelUsed].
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
        onThoughtSignature: ((String, String) -> Unit)? = null,
        onModelUsed: ((String, String) -> Unit)? = null,
        onRetry: ((ApiModelSpec, Int) -> Unit)? = null
    ): Flow<String> = flow {
        val key = sanitizeApiKey(apiKey)
        if (key.isEmpty()) {
            throw IllegalStateException("Add your Google AI Studio API key in Settings → Game Enhancements → Agentic Assistance.")
        }
        val effectiveProfile = effectiveProfileId(profileId, hasApiKey = true)
        val primarySpec = specForProfile(effectiveProfile) ?: HELIUM_SPEC
        val validBitmap = bitmap?.takeIf { !it.isRecycled && it.width > 0 && it.height > 0 }
        val primaryJpegBase64 = validBitmap?.let { encodeJpegBase64(it, MAX_IMAGE_EDGE, JPEG_QUALITY) }
        val cleanPageText = sanitizeJsonText(pageText)
        val cleanUserRequest = sanitizeJsonText(userRequest)
        val cleanGameName = sanitizeJsonText(gameName)
        val cleanGameMeta = sanitizeJsonText(gameMeta)

        val systemInstruction = sanitizeJsonText(
            GeminiNanoHelper.buildSystemInstruction(
                gameName = cleanGameName,
                gameMeta = cleanGameMeta,
                userRequest = cleanUserRequest,
                hasScreenshot = primaryJpegBase64 != null,
                hasPageText = cleanPageText.isNotBlank()
            )
        )
        val userPromptText = sanitizeJsonText(
            GeminiNanoHelper.buildApiUserPrompt(
                pageText = cleanPageText,
                userRequest = cleanUserRequest
            )
        )
        val hasPriorTurns = history.any { it.user.isNotBlank() && it.assistant.isNotBlank() }
        val initialThinkingLevel = chooseThinkingLevel(cleanGameName, cleanGameMeta, cleanUserRequest, hasPriorTurns = hasPriorTurns)

        val primaryUserParts = buildUserParts(primaryJpegBase64, userPromptText)
        val compactUserParts by lazy {
            val compactJpeg = validBitmap?.let { encodeJpegBase64(it, COMPACT_RETRY_IMAGE_EDGE, COMPACT_JPEG_QUALITY) }
            buildUserParts(compactJpeg ?: primaryJpegBase64, userPromptText)
        }
        val textOnlyUserParts by lazy {
            buildUserParts(null, userPromptText)
        }

        val hasHistorySignatures = history.takeLast(6).any { !it.thoughtSignature.isNullOrBlank() }
        var stripSignaturesForRemaining = false

        val specsToTry = fallbackChainFor(primarySpec)
        var lastError: Throwable? = null

        for ((idx, spec) in specsToTry.withIndex()) {
            currentCoroutineContext().ensureActive()
            val isHelium = isHeliumModel(spec.modelId)
            val hasNextFallback = idx + 1 < specsToTry.size
            if (idx > 0) {
                onFallback?.invoke(spec)
            }
            onModelUsed?.invoke(spec.modelId, spec.displayName)

            var emittedAny = false
            var capturedSignature: String? = null
            var servedModelId = spec.modelId
            var attemptNumber = 0
            var transientRetries = 0
            var deadSocketFastRetried = false
            var retriedWithoutSigs = false
            var retriedWithoutIncludeThoughts = false
            var retriedDefaultThinking = false
            var retriedCompactImage = false
            var retriedTextOnly = false
            var emptyStreamRetries = 0
            var currentThinkingLevel: String? = initialThinkingLevel
            var eligibleForHeliumUnaryFallback = false

            while (true) {
                currentCoroutineContext().ensureActive()
                val forceFreshConnection = attemptNumber > 0
                attemptNumber++

                val userParts = when {
                    retriedTextOnly -> textOnlyUserParts
                    retriedCompactImage -> compactUserParts
                    else -> primaryUserParts
                }
                val includeSigs = !stripSignaturesForRemaining && !retriedWithoutSigs && !retriedDefaultThinking && hasHistorySignatures
                val activeContents = buildContentsJson(
                    history = history,
                    currentUserParts = userParts,
                    includeThoughtSignatures = includeSigs,
                    targetModelId = spec.modelId
                )
                val activeThinkingLevel = if (retriedDefaultThinking) null else currentThinkingLevel
                val includeThoughts = !retriedWithoutIncludeThoughts && !retriedDefaultThinking

                try {
                    val lastFinishReason = streamSingleModel(
                        apiKey = key,
                        spec = spec,
                        systemInstruction = systemInstruction,
                        contents = activeContents,
                        thinkingLevel = activeThinkingLevel,
                        includeThoughts = includeThoughts,
                        forceFreshConnection = forceFreshConnection,
                        enableWatchdog = isHelium || hasNextFallback,
                        onReasoning = onReasoning,
                        onSignature = { sig -> capturedSignature = sig },
                        onServerModelVersion = { serverVer ->
                            if (serverVer.isNotBlank() && serverVer != servedModelId) {
                                servedModelId = serverVer
                                onModelUsed?.invoke(servedModelId, displayNameForModelId(servedModelId, spec))
                            }
                        }
                    ) { chunk ->
                        emittedAny = true
                        emit(chunk)
                    }
                    if (emittedAny) {
                        onModelUsed?.invoke(servedModelId, displayNameForModelId(servedModelId, spec))
                        capturedSignature?.takeIf { it.isNotBlank() }?.let { sig ->
                            onThoughtSignature?.invoke(sig, servedModelId)
                        }
                        return@flow
                    }

                    // Server completed HTTP 200 with 0 visible tokens: check finishReason and heal in place on Helium!
                    if (lastFinishReason == "MISSING_THOUGHT_SIGNATURE" && !retriedWithoutSigs && !stripSignaturesForRemaining) {
                        retriedWithoutSigs = true
                        stripSignaturesForRemaining = true
                        continue
                    }
                    if (isHelium && emptyStreamRetries < MAX_HELIUM_EMPTY_STREAM_RETRIES) {
                        emptyStreamRetries++
                        currentThinkingLevel = stepDownThinkingLevel(currentThinkingLevel, isHelium = true) ?: "MINIMAL"
                        onRetry?.invoke(spec, emptyStreamRetries)
                        continue
                    }
                    if (isHelium) {
                        eligibleForHeliumUnaryFallback = true
                        break
                    }
                    if (!hasNextFallback) {
                        return@flow
                    }
                    lastError = IllegalStateException("${spec.displayName} returned an empty response.")
                    break
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: NonRetriableApiException) {
                    throw e
                } catch (e: Http400ApiException) {
                    currentCoroutineContext().ensureActive()
                    if (!emittedAny && (e.mentionsThoughtSignature || hasHistorySignatures) && !retriedWithoutSigs && !stripSignaturesForRemaining) {
                        retriedWithoutSigs = true
                        stripSignaturesForRemaining = true
                        continue
                    }
                    if (!emittedAny && !retriedWithoutIncludeThoughts && activeThinkingLevel != null) {
                        retriedWithoutIncludeThoughts = true
                        continue
                    }
                    if (!emittedAny && !retriedDefaultThinking) {
                        retriedDefaultThinking = true
                        if (hasHistorySignatures) stripSignaturesForRemaining = true
                        continue
                    }
                    if (!emittedAny && isHelium && !retriedCompactImage && primaryJpegBase64 != null) {
                        retriedCompactImage = true
                        continue
                    }
                    if (!emittedAny && isHelium && !retriedTextOnly && primaryJpegBase64 != null && cleanPageText.isNotBlank()) {
                        retriedTextOnly = true
                        continue
                    }
                    val asRetriable = RetriableApiException(400, e.message ?: "${spec.displayName} rejected that request (400).")
                    if (isHelium && !emittedAny) {
                        lastError = asRetriable
                        eligibleForHeliumUnaryFallback = true
                        break
                    }
                    if (!hasNextFallback || emittedAny) throw asRetriable
                    lastError = asRetriable
                    break
                } catch (e: Throwable) {
                    currentCoroutineContext().ensureActive()
                    if (!emittedAny && !deadSocketFastRetried && isDeadPooledSocketError(e)) {
                        // Android HttpURLConnection occasionally reuses an idle pooled socket closed by GFE;
                        // retry immediately on a fresh `Connection: close` socket without burning retry quota.
                        deadSocketFastRetried = true
                        delay(150L.coerceAtMost(maxRetryDelayCapMs))
                        continue
                    }
                    val isTransient = e is RetriableApiException ||
                        e is SocketTimeoutException ||
                        e is java.io.IOException
                    val is404 = e is RetriableApiException && e.httpCode == 404
                    val isDailyExhausted = (e as? RetriableApiException)?.isDailyQuota == true
                    val maxRetriesForSpec = when {
                        isDailyExhausted -> 1
                        isHelium -> MAX_HELIUM_TRANSIENT_RETRIES
                        idx == 0 -> 1
                        else -> 0
                    }
                    if (!emittedAny && isTransient && !is404 && transientRetries < maxRetriesForSpec) {
                        val attemptIdx = transientRetries++
                        val code = (e as? RetriableApiException)?.httpCode ?: 503
                        val waitMs = if (isDailyExhausted) {
                            400L.coerceAtMost(maxRetryDelayCapMs)
                        } else {
                            (e as? RetriableApiException)?.retryDelayMs?.takeIf { it > 0L }
                                ?: parseRetryDelayMs(null, "", code, attemptIdx)
                        }
                        // On rate-limit (429) or timeout on Helium, step down thinking and compact the image
                        // so input + reasoning token footprint shrinks and succeeds inside Free Tier TPM limits.
                        if (isHelium && (code == 429 || e is SocketTimeoutException)) {
                            stepDownThinkingLevel(currentThinkingLevel, isHelium = true)?.let {
                                currentThinkingLevel = it
                            }
                            if (code == 429 && attemptIdx >= 1 && primaryJpegBase64 != null) {
                                retriedCompactImage = true
                            }
                        }
                        onRetry?.invoke(spec, transientRetries)
                        delay(waitMs)
                        continue
                    }
                    if (isHelium && !emittedAny && isTransient && !is404 && !isDailyExhausted) {
                        lastError = e
                        eligibleForHeliumUnaryFallback = true
                        break
                    }
                    val canFallback = hasNextFallback && !emittedAny && isTransient
                    if (!canFallback) throw e
                    lastError = e
                    break
                }
            }

            // Final Helium safety net: if SSE streaming failed due to proxy buffering, mid-handshake resets,
            // timeouts, or empty SSE streams, run a clean unary `:generateContent` request on Gemini Helium!
            if (isHelium && !emittedAny && eligibleForHeliumUnaryFallback) {
                currentCoroutineContext().ensureActive()
                val unaryParts = when {
                    retriedTextOnly -> textOnlyUserParts
                    primaryJpegBase64 != null -> compactUserParts
                    else -> primaryUserParts
                }
                val unaryContents = buildContentsJson(
                    history = history,
                    currentUserParts = unaryParts,
                    includeThoughtSignatures = false,
                    targetModelId = spec.modelId
                )
                val unaryThinking = if (retriedDefaultThinking) null else "LOW"
                try {
                    val unaryRes = callUnaryGenerateContent(
                        apiKey = key,
                        spec = spec,
                        systemInstruction = systemInstruction,
                        contents = unaryContents,
                        thinkingLevel = unaryThinking
                    )
                    if (unaryRes.visibleText.isNotEmpty()) {
                        val finalModelId = unaryRes.modelVersion?.takeIf { it.isNotBlank() } ?: servedModelId
                        onModelUsed?.invoke(finalModelId, displayNameForModelId(finalModelId, spec))
                        unaryRes.thoughtSignature?.takeIf { it.isNotBlank() }?.let { sig ->
                            onThoughtSignature?.invoke(sig, finalModelId)
                        }
                        emit(unaryRes.visibleText)
                        return@flow
                    }
                    if (lastError != null) throw lastError
                    return@flow
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: NonRetriableApiException) {
                    throw e
                } catch (unaryErr: Throwable) {
                    throw (lastError ?: unaryErr)
                }
            }
        }
        if (lastError != null) throw lastError
    }.flowOn(Dispatchers.IO)

    private fun monotonicMs(): Long = System.nanoTime() / 1_000_000L

    private suspend fun callUnaryGenerateContent(
        apiKey: String,
        spec: ApiModelSpec,
        systemInstruction: String,
        contents: JSONArray,
        thinkingLevel: String?
    ): SseChunkResult = coroutineScope {
        val genConfig = buildGenerationConfigJson(spec, thinkingLevel, includeThoughts = false)
        val body = JSONObject().apply {
            put("systemInstruction", JSONObject().apply {
                put("parts", JSONArray().put(JSONObject().put("text", systemInstruction)))
            })
            put("contents", contents)
            put("generationConfig", genConfig)
        }
        val connRef = AtomicReference<HttpURLConnection?>(null)
        val job = currentCoroutineContext()[kotlinx.coroutines.Job]
        val cancelHandle = job?.invokeOnCompletion { cause ->
            if (cause != null) runCatching { connRef.get()?.disconnect() }
        }
        try {
            currentCoroutineContext().ensureActive()
            val url = URL("$apiBaseUrl/${spec.modelId}:generateContent")
            val conn = (url.openConnection() as HttpURLConnection)
            connRef.set(conn)
            if (job != null && !job.isActive) {
                conn.disconnect()
                throw kotlinx.coroutines.CancellationException("Request cancelled before unary connect")
            }
            conn.apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = HELIUM_HTTP_CONNECT_TIMEOUT_MS
                readTimeout = HELIUM_UNARY_READ_TIMEOUT_MS
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("Accept", "application/json")
                setRequestProperty("Connection", "close")
                setRequestProperty("x-goog-api-key", apiKey)
            }
            conn.outputStream.use { os ->
                os.write(body.toString().toByteArray(Charsets.UTF_8))
                os.flush()
            }
            val code = conn.responseCode
            if (code !in 200..299) {
                val retryAfterHeader = conn.getHeaderField("Retry-After")
                val errBody = runCatching {
                    conn.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
                }.getOrDefault("")
                throw classifyHttpFailure(code, errBody, spec.displayName, retryAfterHeader)
            }
            val rawJson = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            parseJsonPayloadToResult(rawJson, spec.displayName)
        } finally {
            cancelHandle?.dispose()
            runCatching { connRef.getAndSet(null)?.disconnect() }
        }
    }

    private suspend fun streamSingleModel(
        apiKey: String,
        spec: ApiModelSpec,
        systemInstruction: String,
        contents: JSONArray,
        thinkingLevel: String?,
        includeThoughts: Boolean,
        forceFreshConnection: Boolean,
        enableWatchdog: Boolean,
        onReasoning: (() -> Unit)?,
        onSignature: (String) -> Unit,
        onServerModelVersion: (String) -> Unit,
        onChunk: suspend (String) -> Unit
    ): String = coroutineScope {
        val isHelium = isHeliumModel(spec.modelId)
        val genConfig = buildGenerationConfigJson(spec, thinkingLevel, includeThoughts = includeThoughts)
        val body = JSONObject().apply {
            put("systemInstruction", JSONObject().apply {
                put("parts", JSONArray().put(JSONObject().put("text", systemInstruction)))
            })
            put("contents", contents)
            put("generationConfig", genConfig)
        }

        val stage1Ms = if (isHelium) heliumStage1ConnectTimeoutMs else NON_HELIUM_STAGE1_CONNECT_TIMEOUT_MS
        val stage2HeartbeatMs = if (isHelium) heliumThoughtHeartbeatTimeoutMs else NON_HELIUM_STAGE2_THINKING_TIMEOUT_MS
        val startMs = monotonicMs()
        val maxThinkingCeilingMs = startMs + if (isHelium) heliumMaxThinkingDurationMs else (stage1Ms + stage2HeartbeatMs)

        val connRef = AtomicReference<HttpURLConnection?>(null)
        val firstVisibleTokenReceived = AtomicBoolean(false)
        val watchdogTriggered = AtomicBoolean(false)
        val reasoningNotified = AtomicBoolean(false)
        val watchdogDeadlineMs = AtomicLong(startMs + stage1Ms)
        var latestFinishReason = ""

        fun refreshThinkingHeartbeat() {
            val refreshed = (monotonicMs() + stage2HeartbeatMs).coerceAtMost(maxThinkingCeilingMs)
            watchdogDeadlineMs.updateAndGet { prev -> maxOf(prev, refreshed) }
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
                    delay(remaining.coerceIn(25L, 500L))
                }
            }
        } else null

        try {
            currentCoroutineContext().ensureActive()
            val url = URL("$apiBaseUrl/${spec.modelId}:streamGenerateContent?alt=sse")
            val conn = (url.openConnection() as HttpURLConnection)
            connRef.set(conn)
            if (job != null && !job.isActive) {
                conn.disconnect()
                throw kotlinx.coroutines.CancellationException("Request cancelled before connect")
            }
            conn.apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = if (isHelium) HELIUM_HTTP_CONNECT_TIMEOUT_MS else NON_HELIUM_HTTP_CONNECT_TIMEOUT_MS
                readTimeout = if (isHelium) HELIUM_STREAM_READ_TIMEOUT_MS else NON_HELIUM_STREAM_READ_TIMEOUT_MS
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("Accept", "text/event-stream")
                setRequestProperty("Connection", if (forceFreshConnection) "close" else "keep-alive")
                setRequestProperty("x-goog-api-key", apiKey)
            }
            conn.outputStream.use { os ->
                os.write(body.toString().toByteArray(Charsets.UTF_8))
                os.flush()
            }

            val code = conn.responseCode
            if (code !in 200..299) {
                val retryAfterHeader = conn.getHeaderField("Retry-After")
                val errBody = runCatching {
                    conn.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
                }.getOrDefault("")
                throw classifyHttpFailure(code, errBody, spec.displayName, retryAfterHeader)
            }

            refreshThinkingHeartbeat()

            suspend fun applyParsedResult(parsed: SseChunkResult) {
                parsed.modelVersion?.let(onServerModelVersion)
                if (parsed.finishReason.isNotEmpty()) {
                    latestFinishReason = parsed.finishReason
                }
                parsed.thoughtSignature?.takeIf { it.isNotBlank() }?.let(onSignature)
                if (parsed.visibleText.isNotEmpty()) {
                    if (firstVisibleTokenReceived.compareAndSet(false, true)) {
                        watchdogJob?.cancel()
                    }
                    onChunk(parsed.visibleText)
                } else if (parsed.hasActivity && !firstVisibleTokenReceived.get()) {
                    refreshThinkingHeartbeat()
                }
            }

            BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { reader ->
                val dataBuffer = StringBuilder()
                val rawFallbackBuffer = StringBuilder()
                var sawSseDataLine = false

                suspend fun dispatchSsePayload() {
                    if (dataBuffer.isEmpty()) return
                    val jsonStr = dataBuffer.toString().trim()
                    dataBuffer.setLength(0)
                    if (jsonStr.isEmpty() || jsonStr == "[DONE]") return
                    applyParsedResult(parseSseChunk(jsonStr, spec.displayName))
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
                    if (line.startsWith(":")) {
                        // SSE keep-alive comment line — refresh thinking heartbeat!
                        if (!firstVisibleTokenReceived.get()) refreshThinkingHeartbeat()
                        continue
                    }
                    if (line.startsWith("data:")) {
                        sawSseDataLine = true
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
                    } else if (!sawSseDataLine &&
                        !line.startsWith("event:") &&
                        !line.startsWith("id:") &&
                        !line.startsWith("retry:")
                    ) {
                        if (rawFallbackBuffer.length < 256_000) {
                            rawFallbackBuffer.append(line).append('\n')
                        }
                    }
                }

                // If a proxy stripped `?alt=sse` and returned a raw JSON array/object on HTTP 200, parse it cleanly!
                if (!sawSseDataLine && rawFallbackBuffer.isNotEmpty()) {
                    applyParsedResult(parseJsonPayloadToResult(rawFallbackBuffer.toString(), spec.displayName))
                }
            }
            latestFinishReason
        } catch (e: Throwable) {
            if (watchdogTriggered.get() && !firstVisibleTokenReceived.get()) {
                throw SocketTimeoutException("${spec.displayName} timed out waiting for first token.")
            }
            throw e
        } finally {
            watchdogJob?.cancel()
            cancelHandle?.dispose()
            runCatching { connRef.getAndSet(null)?.disconnect() }
        }
    }

    /** Parses either a single `GenerateContentResponse` JSON object or a JSON array of streamed response objects. */
    internal fun parseJsonPayloadToResult(rawJson: String, modelLabel: String): SseChunkResult {
        val trimmed = rawJson.trim()
        if (trimmed.isEmpty()) return SseChunkResult("", false, null)
        if (trimmed.startsWith("[")) {
            val arr = runCatching { JSONArray(trimmed) }.getOrNull() ?: return SseChunkResult("", false, null)
            val sb = StringBuilder()
            var anyActivity = false
            var latestSig: String? = null
            var latestVer: String? = null
            var latestFinish = ""
            for (i in 0 until arr.length()) {
                val elem = arr.optJSONObject(i) ?: continue
                val res = parseSseChunk(elem.toString(), modelLabel)
                if (res.visibleText.isNotEmpty()) sb.append(res.visibleText)
                if (res.hasActivity) anyActivity = true
                if (!res.thoughtSignature.isNullOrBlank()) latestSig = res.thoughtSignature
                if (!res.modelVersion.isNullOrBlank()) latestVer = res.modelVersion
                if (res.finishReason.isNotEmpty()) latestFinish = res.finishReason
            }
            return SseChunkResult(
                visibleText = sb.toString(),
                hasActivity = anyActivity,
                thoughtSignature = latestSig,
                modelVersion = latestVer,
                finishReason = latestFinish
            )
        }
        return parseSseChunk(trimmed, modelLabel)
    }

    private val BLOCKED_FINISH_REASONS = setOf(
        "SAFETY",
        "RECITATION",
        "PROHIBITED_CONTENT",
        "BLOCKLIST",
        "SPII",
        "IMAGE_SAFETY",
        "IMAGE_PROHIBITED_CONTENT"
    )

    internal data class SseChunkResult(
        val visibleText: String,
        val hasActivity: Boolean,
        val thoughtSignature: String?,
        val modelVersion: String? = null,
        val finishReason: String = ""
    )

    private fun isInvalidApiKeyError(apiMsg: String, rawBody: String): Boolean =
        apiMsg.contains("API key", ignoreCase = true) ||
            apiMsg.contains("key not valid", ignoreCase = true) ||
            rawBody.contains("API_KEY_INVALID", ignoreCase = true)

    private fun mentionsThoughtSignatureError(apiMsg: String, rawBody: String): Boolean =
        apiMsg.contains("thought_signature", ignoreCase = true) ||
            apiMsg.contains("thoughtSignature", ignoreCase = true) ||
            rawBody.contains("thought_signature", ignoreCase = true) ||
            rawBody.contains("thoughtSignature", ignoreCase = true) ||
            rawBody.contains("MISSING_THOUGHT_SIGNATURE", ignoreCase = true)

    private fun classifyHttpFailure(
        code: Int,
        rawBody: String,
        modelLabel: String,
        retryAfterHeader: String? = null
    ): IllegalStateException {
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
        if (code == 404 || code == 408 || code == 429 || code in 500..599) {
            val daily = code == 429 && isDailyQuotaExhausted(rawBody)
            val hintDelay = if ((code == 429 || code == 503) && !daily) {
                parseRetryDelayMs(retryAfterHeader, rawBody, code, attempt = 0)
            } else 0L
            return RetriableApiException(code, msg, hintDelay, isDailyQuota = daily)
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
        if (blockReason.isNotEmpty() && !blockReason.equals("BLOCK_REASON_UNSPECIFIED", ignoreCase = true)) {
            throw NonRetriableApiException("Gemini API's safety filter blocked this screen. Try describing the clue in text.")
        }
        val serverModelVersion = obj.optString("modelVersion", "")
            .trim()
            .removePrefix("models/")
            .takeIf { it.isNotEmpty() }
        val hasMetaActivity = obj.has("usageMetadata") || serverModelVersion != null
        val candidates = obj.optJSONArray("candidates")
            ?: return SseChunkResult("", hasMetaActivity, null, modelVersion = serverModelVersion)
        if (candidates.length() == 0) {
            return SseChunkResult("", true, null, modelVersion = serverModelVersion)
        }
        val firstCand = candidates.optJSONObject(0)
            ?: return SseChunkResult("", true, null, modelVersion = serverModelVersion)
        val finishReason = firstCand.optString("finishReason", "")
            .uppercase(Locale.US)
            .let { if (it == "FINISH_REASON_UNSPECIFIED") "" else it }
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
            thoughtSignature = latestSignature,
            modelVersion = serverModelVersion,
            finishReason = finishReason
        )
    }

    private fun encodeJpegBase64(src: Bitmap, maxEdge: Int = MAX_IMAGE_EDGE, quality: Int = JPEG_QUALITY): String? {
        if (src.isRecycled) return null
        val w = src.width
        val h = src.height
        if (w <= 0 || h <= 0) return null
        val longest = maxOf(w, h)
        val scaled = if (longest > maxEdge) {
            val scale = maxEdge.toFloat() / longest.toFloat()
            runCatching {
                Bitmap.createScaledBitmap(
                    src,
                    (w * scale).toInt().coerceAtLeast(1),
                    (h * scale).toInt().coerceAtLeast(1),
                    true
                )
            }.getOrNull() ?: return null
        } else {
            src
        }
        return try {
            val baos = ByteArrayOutputStream(96 * 1024)
            if (!scaled.compress(Bitmap.CompressFormat.JPEG, quality, baos)) return null
            val bytes = baos.toByteArray()
            if (bytes.isEmpty()) null else Base64.encodeToString(bytes, Base64.NO_WRAP)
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
                apiMsg.ifEmpty { "$modelLabel rejected that request (400)." }
            }
            401, 403 -> if (apiMsg.contains("Region", ignoreCase = true) || apiMsg.contains("location", ignoreCase = true) || apiMsg.contains("country", ignoreCase = true)) {
                "$modelLabel free tier requires a billing-linked Google AI Studio project in your region."
            } else {
                "Invalid or unauthorized Gemini API key. Verify it in Google AI Studio."
            }
            404 -> "$modelLabel isn't enabled for this API key in Google AI Studio."
            429 -> if (isDailyQuotaExhausted(rawBody)) {
                "$modelLabel daily free-tier request limit reached (resets at midnight Pacific time)."
            } else {
                "$modelLabel rate limit reached — wait a few seconds and try again."
            }
            408, 504 -> "$modelLabel timed out — try again."
            500, 502, 503 -> "$modelLabel is temporarily busy — try again in a moment."
            else -> apiMsg.ifEmpty { "$modelLabel error ($code). Try again." }
        }
    }
}
