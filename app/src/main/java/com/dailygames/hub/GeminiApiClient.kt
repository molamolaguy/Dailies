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

    private const val MAX_IMAGE_EDGE = 896
    private const val COMPACT_RETRY_IMAGE_EDGE = 640
    private const val JPEG_QUALITY = 78
    private const val COMPACT_JPEG_QUALITY = 72
    internal const val HELIUM_MAX_OUTPUT_TOKENS = 4_096
    internal const val DEFAULT_MAX_OUTPUT_TOKENS = 4_096

    internal const val RICH_BOARD_TEXT_FOR_503_SLIM_CHARS = 200
    internal const val VISUAL_CLUE_MARKER = "Visual canvas/media clue: present"
    private const val CONNECTION_WARM_TTL_MS = 45_000L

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

    // Separate Free Tier TPU pool used strictly as an automatic last-resort escape hatch when
    // `gemini-helium` exhausts all in-place `503`/`429` retries during a sustained server brownout.
    internal val HYDROGEN_FALLBACK_SPEC = ApiModelSpec(
        profileId = "api:gemini-4-hydrogen",
        modelId = "gemini-4-hydrogen",
        displayName = "Gemini 4 Hydrogen",
        label = "Gemini 4 Hydrogen (API)",
        shortName = "Hydrogen",
        subtitle = "Frontier reasoning fallback pool (free tier)"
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

    val HELIUM_SPEC: ApiModelSpec get() = MODELS[0]
    internal val FLASH_3_8_SPEC: ApiModelSpec get() = MODELS[1]
    internal val FLASH_3_5_LITE_SPEC: ApiModelSpec get() = MODELS[3]

    fun isApiProfile(profileId: String?): Boolean =
        profileId != null && profileId.startsWith("api:")

    fun isHeliumModel(modelIdOrProfile: String?): Boolean {
        val clean = modelIdOrProfile?.trim()?.lowercase(Locale.US)?.removePrefix("api:")?.removePrefix("models/").orEmpty()
        return clean == HELIUM_MODEL_ID || clean.startsWith("$HELIUM_MODEL_ID-")
    }

    internal fun isGemini4Model(modelIdOrProfile: String?): Boolean {
        val clean = modelIdOrProfile?.trim()?.lowercase(Locale.US)?.removePrefix("api:")?.removePrefix("models/").orEmpty()
        return clean.startsWith("gemini-4")
    }

    /**
     * Resolves the effective profile to execute. When an API key is saved and the user is on
     * default `auto`, routes directly to [HELIUM_PROFILE_ID] so Gemini Helium is always primary.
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
     * `"models/gemini-helium-001"`, `"gemini-4-hydrogen"`, `"gemini-3.8-flash-001"`) to a human-readable
     * model name that accurately reflects the exact model that generated the response.
     */
    fun displayNameForModelId(rawModelId: String?, fallbackSpec: ApiModelSpec? = null): String {
        val clean = rawModelId?.trim()?.removePrefix("models/")?.removePrefix("api:").orEmpty()
        if (clean.isEmpty()) return fallbackSpec?.displayName ?: "Gemini Helium"
        val lower = clean.lowercase(Locale.US)
        if (lower == HYDROGEN_FALLBACK_SPEC.modelId || lower.startsWith("${HYDROGEN_FALLBACK_SPEC.modelId}-")) {
            return HYDROGEN_FALLBACK_SPEC.displayName
        }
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

    private const val HELIUM_HTTP_CONNECT_TIMEOUT_MS = 10_000
    private const val HELIUM_UPLOAD_DEADLINE_MS = 20_000L
    private const val HELIUM_STREAM_READ_TIMEOUT_MS = 60_000
    private const val HELIUM_UNARY_READ_TIMEOUT_MS = 45_000
    private const val NON_HELIUM_HTTP_CONNECT_TIMEOUT_MS = 10_000
    private const val NON_HELIUM_STREAM_READ_TIMEOUT_MS = 45_000

    // `/v1beta/interactions` flushes `event: interaction.created` immediately on admission (<1s on healthy shards),
    // while `:streamGenerateContent` buffers headers until generation starts.
    private const val DEFAULT_HELIUM_INTERACTIONS_CONNECT_TIMEOUT_MS = 10_000L
    private const val DEFAULT_HELIUM_STAGE1_CONNECT_TIMEOUT_MS = 25_000L
    private const val DEFAULT_HELIUM_THOUGHT_HEARTBEAT_TIMEOUT_MS = 30_000L
    private const val DEFAULT_HELIUM_MAX_THINKING_DURATION_MS = 55_000L
    private const val NON_HELIUM_STAGE1_CONNECT_TIMEOUT_MS = 15_000L
    private const val NON_HELIUM_STAGE2_THINKING_TIMEOUT_MS = 25_000L

    private const val DEFAULT_MAX_RETRY_DELAY_CAP_MS = 12_000L
    private const val MAX_HELIUM_TRANSIENT_RETRIES = 1
    private const val MAX_HELIUM_EMPTY_STREAM_RETRIES = 1

    @Volatile
    internal var preferInteractionsForHelium: Boolean = true

    @Volatile
    internal var enableCrossModelFallbackForHelium: Boolean = true

    @Volatile
    internal var heliumInteractionsConnectTimeoutMs: Long = DEFAULT_HELIUM_INTERACTIONS_CONNECT_TIMEOUT_MS

    @Volatile
    internal var heliumStage1ConnectTimeoutMs: Long = DEFAULT_HELIUM_STAGE1_CONNECT_TIMEOUT_MS

    @Volatile
    internal var heliumThoughtHeartbeatTimeoutMs: Long = DEFAULT_HELIUM_THOUGHT_HEARTBEAT_TIMEOUT_MS

    @Volatile
    internal var heliumMaxThinkingDurationMs: Long = DEFAULT_HELIUM_MAX_THINKING_DURATION_MS

    @Volatile
    internal var maxRetryDelayCapMs: Long = DEFAULT_MAX_RETRY_DELAY_CAP_MS

    @Volatile
    internal var testOverrideJpegBase64: String? = null

    private val lastWarmConnectionAtMs = AtomicLong(0L)
    private val prewarmInFlight = AtomicBoolean(false)

    internal fun markConnectionWarm() {
        lastWarmConnectionAtMs.set(monotonicMs())
    }

    internal fun resetTestConfig() {
        apiBaseUrl = DEFAULT_API_BASE
        preferInteractionsForHelium = true
        enableCrossModelFallbackForHelium = true
        heliumInteractionsConnectTimeoutMs = DEFAULT_HELIUM_INTERACTIONS_CONNECT_TIMEOUT_MS
        heliumStage1ConnectTimeoutMs = DEFAULT_HELIUM_STAGE1_CONNECT_TIMEOUT_MS
        heliumThoughtHeartbeatTimeoutMs = DEFAULT_HELIUM_THOUGHT_HEARTBEAT_TIMEOUT_MS
        heliumMaxThinkingDurationMs = DEFAULT_HELIUM_MAX_THINKING_DURATION_MS
        maxRetryDelayCapMs = DEFAULT_MAX_RETRY_DELAY_CAP_MS
        testOverrideJpegBase64 = null
        lastWarmConnectionAtMs.set(0L)
        prewarmInFlight.set(false)
    }

    /** Derives the official Gemini Interactions API endpoint (`/v1beta/interactions`) from [apiBaseUrl]. */
    internal fun interactionsEndpointUrl(): String {
        val base = apiBaseUrl.trimEnd('/')
        return if (base.endsWith("/models")) {
            base.removeSuffix("/models") + "/interactions"
        } else {
            "$base/interactions"
        }
    }

    private val MULTI_STEP_PROMPT_RE = Regex(
        "\\b(all (4|four)|all categories|all groups|entire (board|grid|puzzle)|spangram|anagram|cryptic|step by step|explain why|deduce|remaining words|solve everything)\\b",
        RegexOption.IGNORE_CASE
    )
    private val RPC_RETRY_DELAY_RE = Regex("\"retryDelay\"\\s*:\\s*\"([0-9]+(?:\\.[0-9]+)?)s\"", RegexOption.IGNORE_CASE)
    private val DAILY_QUOTA_RE = Regex(
        "(?:RequestsPerDay|TokensPerDay|PerDayPerProject|GenerateRequestsPerDay|daily\\s+quota|quota.*per\\s+day)",
        RegexOption.IGNORE_CASE
    )

    /**
     * Low-latency adaptive reasoning depth for interactive in-game help:
     * - `"MINIMAL"` (~1.2–2.0s) when the player asks for a quick spoiler-free nudge/hint (`wantsHintOnly`).
     * - `"MEDIUM"` (~4.5–6.5s) strictly when the player explicitly asks for exhaustive multi-step synthesis
     *   (e.g. `"all 4 categories"`, `"remaining words"`, `"step by step"`, `"cryptic"`).
     * - `"LOW"` (~2.2–3.5s) baseline for all standard puzzle clues, visual identification, and follow-ups —
     *   verifies constraints accurately without multi-second thought-token delays.
     */
    @JvmOverloads
    fun chooseThinkingLevel(
        gameName: String,
        gameMeta: String,
        userRequest: String,
        hasPriorTurns: Boolean = false
    ): String {
        if (GeminiNanoHelper.wantsHintOnly(userRequest)) return "MINIMAL"
        if (MULTI_STEP_PROMPT_RE.containsMatchIn(userRequest)) return "MEDIUM"
        return "LOW"
    }

    /**
     * Clamps [level] to the thinking levels supported by [modelId]:
     * - `gemini-helium`: `MINIMAL`, `LOW`, `MEDIUM`, `HIGH`, `XHIGH`
     * - `gemini-4-*` (e.g. `gemini-4-hydrogen`): `LOW`, `MEDIUM`, `HIGH`, `XHIGH` (`MINIMAL` clamps to `LOW`)
     * - `gemini-3.*` (`3.8-flash`, `3.6-flash`, `3.5-flash-lite`): `MINIMAL`, `LOW`, `MEDIUM`, `HIGH`
     */
    internal fun clampThinkingLevelForModel(level: String?, modelId: String): String? {
        val upper = level?.trim()?.uppercase(Locale.US)?.takeIf { it.isNotEmpty() } ?: return null
        return when {
            isHeliumModel(modelId) -> upper
            isGemini4Model(modelId) -> if (upper == "MINIMAL") "LOW" else upper
            else -> if (upper == "XHIGH") "HIGH" else upper
        }
    }

    /** Steps down thinking level by one tier (`XHIGH -> HIGH -> MEDIUM -> LOW -> MINIMAL`). */
    internal fun stepDownThinkingLevel(current: String?, isHelium: Boolean): String? = when (current?.uppercase(Locale.US)) {
        "XHIGH" -> "HIGH"
        "HIGH" -> "MEDIUM"
        "MEDIUM" -> "LOW"
        "LOW" -> if (isHelium) "MINIMAL" else null
        else -> null
    }

    /**
     * Fast retry step-down for transient 503/429/timeout recovery on Helium: drops immediately to
     * `"MINIMAL"` (lowest latency & smallest Free Tier compute slot) from `"MEDIUM"`/`"LOW"`/`"MINIMAL"`.
     */
    internal fun stepDownThinkingLevelForTransientRetry(current: String?, isHelium: Boolean): String? = when (current?.uppercase(Locale.US)) {
        "XHIGH", "HIGH" -> "LOW"
        "MEDIUM", "LOW", "MINIMAL" -> if (isHelium) "MINIMAL" else "LOW"
        else -> if (isHelium) "MINIMAL" else null
    }

    /**
     * Failover policy:
     * - **Gemini Helium is always primary** (`t = 0ms` `/v1beta/interactions` -> spaced `:streamGenerateContent`
     *   -> spaced unary `:generateContent` across ~5.5–6.5s so transient `503` spikes clear on Helium).
     * - **Last-resort brownout failover**: ONLY if `gemini-helium` fails all 3 attempts with `503`/`429`
     *   (and [enableCrossModelFallbackForHelium] is enabled), fails over across separate Free Tier TPU pools:
     *   `gemini-4-hydrogen` -> `gemini-3.8-flash` -> `gemini-3.5-flash-lite` for that single turn, then
     *   automatically returns to `gemini-helium` on the next turn.
     */
    fun fallbackChainFor(spec: ApiModelSpec): List<ApiModelSpec> {
        return if (spec.profileId == HELIUM_PROFILE_ID) {
            if (enableCrossModelFallbackForHelium) {
                listOf(spec, HYDROGEN_FALLBACK_SPEC, FLASH_3_8_SPEC, FLASH_3_5_LITE_SPEC)
            } else {
                listOf(spec)
            }
        } else {
            if (enableCrossModelFallbackForHelium) {
                listOf(spec, HELIUM_SPEC, HYDROGEN_FALLBACK_SPEC, FLASH_3_5_LITE_SPEC)
                    .distinctBy { it.modelId }
            } else {
                listOf(spec, HELIUM_SPEC)
            }
        }
    }

    fun fallbackSpecFor(spec: ApiModelSpec): ApiModelSpec? =
        fallbackChainFor(spec).getOrNull(1)

    @JvmOverloads
    internal fun buildGenerationConfigJson(
        spec: ApiModelSpec,
        thinkingLevel: String?,
        includeThoughts: Boolean = false,
        mediaResolution: String? = null
    ): JSONObject {
        val helium = isHeliumModel(spec.modelId)
        val gemini4 = isGemini4Model(spec.modelId)
        val clampedThinking = clampThinkingLevelForModel(thinkingLevel, spec.modelId)
        return JSONObject().apply {
            put("maxOutputTokens", if (helium) HELIUM_MAX_OUTPUT_TOKENS else DEFAULT_MAX_OUTPUT_TOKENS)
            if (!mediaResolution.isNullOrBlank()) {
                put("mediaResolution", mediaResolution)
            }
            if (clampedThinking != null) {
                put("thinkingConfig", JSONObject().apply {
                    put("thinkingLevel", clampedThinking)
                    if (includeThoughts) {
                        put("includeThoughts", true)
                    }
                })
            } else if (!helium && !gemini4) {
                // Gemini Helium and Gemini 4 models omit custom sampling parameters (temperature / topP / topK).
                put("temperature", 0.35)
            }
        }
    }

    internal fun isDailyQuotaExhausted(errorBody: String): Boolean =
        errorBody.isNotEmpty() && DAILY_QUOTA_RE.containsMatchIn(errorBody)

    /** Extracts an explicit server-requested delay (`Retry-After` header or RPC `retryDelay`), or `0L` if absent. */
    internal fun parseExplicitServerRetryDelayMs(retryAfterHeader: String?, errorBody: String): Long {
        val cap = maxRetryDelayCapMs.coerceAtLeast(50L)
        val floor = 300L.coerceAtMost(cap)
        retryAfterHeader?.trim()?.toLongOrNull()?.let { secs ->
            if (secs in 1..120) return (secs * 1_000L).coerceIn(floor, cap)
        }
        RPC_RETRY_DELAY_RE.find(errorBody)?.groupValues?.getOrNull(1)?.toDoubleOrNull()?.let { secs ->
            if (secs > 0.0) return (secs * 1_000.0).toLong().coerceIn(floor, cap)
        }
        return 0L
    }

    internal fun parseRetryDelayMs(retryAfterHeader: String?, errorBody: String, httpCode: Int, attempt: Int): Long {
        val explicit = parseExplicitServerRetryDelayMs(retryAfterHeader, errorBody)
        if (explicit > 0L) return explicit
        val cap = maxRetryDelayCapMs.coerceAtLeast(50L)
        val base = if (httpCode == 429) {
            when (attempt) {
                0 -> 2_200L
                1 -> 4_500L
                else -> 7_500L
            }
        } else {
            // Spaced 503 spike-riding backoff (`1.6s -> 3.6s -> 6.5s` + jitter): rides out 3–8s Free Tier
            // capacity dips on Gemini Helium without burning 3 requests of RPM/RPD inside <1s.
            when (attempt) {
                0 -> 1_600L
                1 -> 3_600L
                else -> 6_500L
            }
        }
        return base.coerceAtMost(cap)
    }

    private fun addRetryJitterMs(baseMs: Long): Long {
        val cap = maxRetryDelayCapMs.coerceAtLeast(50L)
        if (baseMs >= cap || baseMs < 200L) return baseMs.coerceAtMost(cap)
        val maxJitter = (baseMs / 5L).coerceIn(1L, 900L)
        val jitter = java.util.concurrent.ThreadLocalRandom.current().nextLong(0L, maxJitter + 1L)
        return (baseMs + jitter).coerceAtMost(cap)
    }

    private fun isDeadPooledSocketError(e: Throwable): Boolean {
        if (e is EOFException) return true
        if (e is SocketException || e is SSLException) {
            val m = e.message.orEmpty().lowercase(Locale.US)
            return m.contains("reset") ||
                m.contains("broken pipe") ||
                m.contains("closed") ||
                m.contains("aborted") ||
                m.contains("eof") ||
                m.contains("end of file")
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
     * Pre-establishes a warm TCP + TLS 1.3 keep-alive socket in Android's [HttpURLConnection] pool
     * when the AI overlay opens so hitting Send skips the ~200–700ms DNS + TLS handshake.
     * Debounced with a 45s warm-pool TTL so active conversations pay zero extra calls.
     */
    suspend fun prewarmConnection(apiKey: String, profileId: String): Boolean = withContext(Dispatchers.IO) {
        val key = sanitizeApiKey(apiKey)
        if (key.isEmpty()) return@withContext false
        val now = monotonicMs()
        val lastWarm = lastWarmConnectionAtMs.get()
        if (lastWarm > 0L && (now - lastWarm) in 0L until CONNECTION_WARM_TTL_MS) {
            return@withContext true
        }
        if (!prewarmInFlight.compareAndSet(false, true)) return@withContext false
        try {
            val effective = effectiveProfileId(profileId, hasApiKey = true)
            val spec = specForProfile(effective) ?: HELIUM_SPEC
            val url = URL("$apiBaseUrl/${spec.modelId}")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 4_000
                readTimeout = 4_000
                setRequestProperty("Accept", "application/json")
                setRequestProperty("Connection", "keep-alive")
                setRequestProperty("x-goog-api-key", key)
            }
            val code = conn.responseCode
            // Drain the tiny metadata body so Android's HttpURLConnection recycles the keep-alive TLS socket cleanly!
            runCatching {
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                stream?.use { ins ->
                    val buf = ByteArray(512)
                    while (ins.read(buf) > 0) { /* drain */ }
                }
            }
            if (code in 200..499) {
                markConnectionWarm()
                true
            } else {
                false
            }
        } catch (_: Throwable) {
            false
        } finally {
            prewarmInFlight.set(false)
        }
    }

    /** Encodes [bitmap] off the UI thread ahead of time (e.g. during card-open pre-capture) so Send starts in 0ms. */
    fun encodePrimarySnapshotBase64(bitmap: Bitmap): String? =
        encodeJpegBase64(bitmap, MAX_IMAGE_EDGE, JPEG_QUALITY)

    /**
     * Streams a multimodal response from the Gemini Developer API over SSE.
     * Prioritizes `gemini-helium` with multi-layer in-place self-healing and last-resort cross-pool
     * brownout failover, and reports the exact served `modelVersion` via [onModelUsed].
     */
    @JvmOverloads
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
        onRetry: ((ApiModelSpec, Int) -> Unit)? = null,
        preEncodedJpegBase64: String? = null
    ): Flow<String> = flow {
        val key = sanitizeApiKey(apiKey)
        if (key.isEmpty()) {
            throw IllegalStateException("Add your Google AI Studio API key in Settings → Game Enhancements → Agentic Assistance.")
        }
        val effectiveProfile = effectiveProfileId(profileId, hasApiKey = true)
        val primarySpec = specForProfile(effectiveProfile) ?: HELIUM_SPEC
        val validBitmap = bitmap?.takeIf { !it.isRecycled && it.width > 0 && it.height > 0 }
        val primaryJpegBase64 = preEncodedJpegBase64?.takeIf { it.isNotEmpty() }
            ?: validBitmap?.let { encodeJpegBase64(it, MAX_IMAGE_EDGE, JPEG_QUALITY) }
            ?: testOverrideJpegBase64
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

        val compactJpegBase64 by lazy {
            validBitmap?.let { encodeJpegBase64(it, COMPACT_RETRY_IMAGE_EDGE, COMPACT_JPEG_QUALITY) }
                ?: primaryJpegBase64
        }
        val primaryUserParts = buildUserParts(primaryJpegBase64, userPromptText)
        val compactUserParts by lazy {
            buildUserParts(compactJpegBase64, userPromptText)
        }
        val textOnlyUserParts by lazy {
            buildUserParts(null, userPromptText)
        }

        val hasHistorySignatures = history.takeLast(6).any { !it.thoughtSignature.isNullOrBlank() }
        var stripSignaturesForRemaining = false

        val specsToTry = fallbackChainFor(primarySpec)
        var lastError: Throwable? = null
        var primarySpecError: Throwable? = null
        var priorModelFailedWithCongestion = false

        specLoop@ for ((idx, spec) in specsToTry.withIndex()) {
            currentCoroutineContext().ensureActive()
            val isHelium = isHeliumModel(spec.modelId)
            val hasNextFallback = idx + 1 < specsToTry.size
            if (idx > 0) {
                if (priorModelFailedWithCongestion && (primarySpecError as? RetriableApiException)?.isDailyQuota != true) {
                    delay(350L.coerceAtMost(maxRetryDelayCapMs))
                }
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
            var retriedDefaultThinking = false
            var retriedCompactImage = idx > 0 && priorModelFailedWithCongestion && primaryJpegBase64 != null
            var retriedTextOnly = false
            var emptyStreamRetries = 0
            var currentThinkingLevel: String? = if (idx > 0 && priorModelFailedWithCongestion) {
                clampThinkingLevelForModel("MINIMAL", spec.modelId)
            } else {
                clampThinkingLevelForModel(initialThinkingLevel, spec.modelId)
            }
            var eligibleForHeliumFallback = false
            var interactionsPrimaryAttempted = false
            var interactionsPrimaryErr: Throwable? = null

            // Primary low-latency path for Gemini Helium: call Google AI Studio's official `/v1beta/interactions`
            // endpoint FIRST (t = 0ms, HTTP keep-alive, 560-token `"medium"` image resolution, no thought summaries).
            if (isHelium && preferInteractionsForHelium) {
                interactionsPrimaryAttempted = true
                var interactionsDeadSocketRetried = false
                while (true) {
                    currentCoroutineContext().ensureActive()
                    try {
                        var interactionsModelId = servedModelId
                        var interactionsSig: String? = null
                        streamInteractionsHelium(
                            apiKey = key,
                            spec = spec,
                            systemInstruction = systemInstruction,
                            history = history,
                            jpegBase64 = primaryJpegBase64,
                            imageResolution = "medium",
                            userPromptText = userPromptText,
                            thinkingLevel = currentThinkingLevel,
                            forceFreshConnection = interactionsDeadSocketRetried,
                            onReasoning = onReasoning,
                            onSignature = { sig -> interactionsSig = sig },
                            onServerModelVersion = { serverVer ->
                                if (serverVer.isNotBlank()) {
                                    interactionsModelId = serverVer
                                    onModelUsed?.invoke(interactionsModelId, displayNameForModelId(interactionsModelId, spec))
                                }
                            }
                        ) { chunk ->
                            emittedAny = true
                            emit(chunk)
                        }
                        if (emittedAny) {
                            onModelUsed?.invoke(interactionsModelId, displayNameForModelId(interactionsModelId, spec))
                            interactionsSig?.takeIf { it.isNotBlank() }?.let { sig ->
                                onThoughtSignature?.invoke(sig, interactionsModelId)
                            }
                            return@flow
                        }
                        interactionsPrimaryErr = IllegalStateException("${spec.displayName} returned an empty response.")
                        break
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: NonRetriableApiException) {
                        throw e
                    } catch (e: Throwable) {
                        currentCoroutineContext().ensureActive()
                        if (!emittedAny && !interactionsDeadSocketRetried && isDeadPooledSocketError(e)) {
                            interactionsDeadSocketRetried = true
                            delay(120L.coerceAtMost(maxRetryDelayCapMs))
                            continue
                        }
                        if (emittedAny) throw e
                        if ((e as? RetriableApiException)?.isDailyQuota == true) {
                            if (idx == 0) primarySpecError = e
                            lastError = e
                            if (hasNextFallback) {
                                priorModelFailedWithCongestion = true
                                continue@specLoop
                            }
                            throw e
                        }
                        interactionsPrimaryErr = e
                        break
                    }
                }

                // Seamless in-place failover to `:streamGenerateContent` on Gemini Helium:
                // - HTTP 404 (e.g. local unit-test mock servers that only stub `/v1beta/models/...`): pivot in 0ms silently.
                // - Transient 503/429/5xx: slim thinking to MINIMAL + 280-token `low` 640px image and ride out the spike.
                val primaryErrCode = (interactionsPrimaryErr as? RetriableApiException)?.httpCode ?: 0
                if (primaryErrCode != 404) {
                    stepDownThinkingLevelForTransientRetry(currentThinkingLevel, isHelium = true)?.let {
                        currentThinkingLevel = it
                    }
                    if (primaryJpegBase64 != null) {
                        retriedCompactImage = true
                    }
                    transientRetries = MAX_HELIUM_TRANSIENT_RETRIES
                    attemptNumber = 1
                    onRetry?.invoke(spec, 1)
                    if (primaryErrCode == 429 || primaryErrCode == 503 || primaryErrCode in 500..599) {
                        val waitCode = if (primaryErrCode == 429) 429 else 503
                        val baseWait = (interactionsPrimaryErr as? RetriableApiException)?.retryDelayMs?.takeIf { it > 0L }
                            ?: parseRetryDelayMs(null, "", waitCode, 0)
                        delay(addRetryJitterMs(baseWait))
                    }
                }
            }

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
                val activeThinkingLevel = if (retriedDefaultThinking) null else clampThinkingLevelForModel(currentThinkingLevel, spec.modelId)
                val activeMediaResolution = when {
                    retriedDefaultThinking || retriedTextOnly || primaryJpegBase64 == null -> null
                    retriedCompactImage -> "MEDIA_RESOLUTION_LOW"
                    else -> "MEDIA_RESOLUTION_MEDIUM"
                }

                try {
                    val lastFinishReason = streamSingleModel(
                        apiKey = key,
                        spec = spec,
                        systemInstruction = systemInstruction,
                        contents = activeContents,
                        thinkingLevel = activeThinkingLevel,
                        includeThoughts = false,
                        mediaResolution = activeMediaResolution,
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
                        currentThinkingLevel = stepDownThinkingLevelForTransientRetry(currentThinkingLevel, isHelium = true) ?: "MINIMAL"
                        onRetry?.invoke(spec, emptyStreamRetries)
                        continue
                    }
                    if (isHelium) {
                        eligibleForHeliumFallback = true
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
                        eligibleForHeliumFallback = true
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
                        delay(120L.coerceAtMost(maxRetryDelayCapMs))
                        continue
                    }
                    val isTransient = e is RetriableApiException ||
                        e is SocketTimeoutException ||
                        e is java.io.IOException
                    val is404 = e is RetriableApiException && e.httpCode == 404
                    val isDailyExhausted = (e as? RetriableApiException)?.isDailyQuota == true
                    val maxRetriesForSpec = when {
                        isDailyExhausted -> 0
                        isHelium -> MAX_HELIUM_TRANSIENT_RETRIES
                        else -> 0
                    }
                    if (!emittedAny && isTransient && !is404 && transientRetries < maxRetriesForSpec) {
                        val attemptIdx = transientRetries++
                        val code = (e as? RetriableApiException)?.httpCode ?: 503
                        val baseWaitMs = (e as? RetriableApiException)?.retryDelayMs?.takeIf { it > 0L }
                            ?: parseRetryDelayMs(null, "", code, attemptIdx)
                        val waitMs = addRetryJitterMs(baseWaitMs)

                        // On ANY transient failure on Helium, slim immediately to MINIMAL + 280-token 640px image.
                        if (isHelium) {
                            stepDownThinkingLevelForTransientRetry(currentThinkingLevel, isHelium = true)?.let {
                                currentThinkingLevel = it
                            }
                            if (primaryJpegBase64 != null) {
                                retriedCompactImage = true
                            }
                        }
                        onRetry?.invoke(spec, transientRetries)
                        delay(waitMs)
                        continue
                    }
                    if (isHelium && !emittedAny && isTransient && !is404 && !isDailyExhausted) {
                        lastError = e
                        eligibleForHeliumFallback = true
                        break
                    }
                    if (idx == 0) primarySpecError = preferMostDiagnosticError(e, null, interactionsPrimaryErr) ?: e
                    val canFallback = hasNextFallback && !emittedAny && isTransient
                    if (!canFallback) throw (if (idx == 0) (primarySpecError ?: e) else (preferMostDiagnosticError(e, null, primarySpecError) ?: e))
                    lastError = e
                    priorModelFailedWithCongestion = true
                    break
                }
            }

            // Multi-endpoint Gemini HeliumAttempt #3 safety net before cross-model brownout failover:
            // 1. Spaced backoff on BOTH `503` and `429` (`~3.6–4.3s` on `503`) so multi-second spikes clear on Helium.
            // 2. Slims prefill to text-only if `<board_context>` already captured rich DOM board text (>= 200 chars),
            //    or 280-token `MEDIA_RESOLUTION_LOW` 640px image for visual/canvas games.
            if (isHelium && !emittedAny && eligibleForHeliumFallback) {
                currentCoroutineContext().ensureActive()
                val priorHttpCode = (lastError as? RetriableApiException)?.httpCode
                    ?: (interactionsPrimaryErr as? RetriableApiException)?.httpCode
                    ?: 0
                if (priorHttpCode == 429 || priorHttpCode == 503 || priorHttpCode in 500..599) {
                    val unaryAttemptNum = if (interactionsPrimaryAttempted) 2 else (transientRetries + 1)
                    onRetry?.invoke(spec, unaryAttemptNum)
                    val waitCode = if (priorHttpCode == 429) 429 else 503
                    val explicitServerDelay = (lastError as? RetriableApiException)?.retryDelayMs?.takeIf { it > 0L }
                    val cooldownMs = addRetryJitterMs(
                        explicitServerDelay ?: parseRetryDelayMs(null, "", waitCode, attempt = 1)
                    )
                    delay(cooldownMs)
                }

                val shedImageForCongestion = (priorHttpCode == 503 || priorHttpCode == 429) &&
                    cleanPageText.length >= RICH_BOARD_TEXT_FOR_503_SLIM_CHARS &&
                    !cleanPageText.contains(VISUAL_CLUE_MARKER)
                val useTextOnlyUnary = retriedTextOnly || shedImageForCongestion
                val unaryParts = when {
                    useTextOnlyUnary -> textOnlyUserParts
                    primaryJpegBase64 != null -> compactUserParts
                    else -> primaryUserParts
                }
                val unaryMediaResolution = if (useTextOnlyUnary || primaryJpegBase64 == null || retriedDefaultThinking) {
                    null
                } else {
                    "MEDIA_RESOLUTION_LOW"
                }
                val unaryContents = buildContentsJson(
                    history = history,
                    currentUserParts = unaryParts,
                    includeThoughtSignatures = false,
                    targetModelId = spec.modelId
                )
                val fallbackThinking = if (retriedDefaultThinking) null else "MINIMAL"
                var unaryFailure: Throwable? = null

                try {
                    val unaryRes = callUnaryGenerateContent(
                        apiKey = key,
                        spec = spec,
                        systemInstruction = systemInstruction,
                        contents = unaryContents,
                        thinkingLevel = fallbackThinking,
                        mediaResolution = unaryMediaResolution
                    )
                    if (unaryRes.visibleText.isNotEmpty()) {
                        if (unaryRes.hasThoughtActivity) {
                            onReasoning?.invoke()
                        }
                        val finalModelId = unaryRes.modelVersion?.takeIf { it.isNotBlank() } ?: servedModelId
                        onModelUsed?.invoke(finalModelId, displayNameForModelId(finalModelId, spec))
                        unaryRes.thoughtSignature?.takeIf { it.isNotBlank() }?.let { sig ->
                            onThoughtSignature?.invoke(sig, finalModelId)
                        }
                        emit(unaryRes.visibleText)
                        return@flow
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: NonRetriableApiException) {
                    throw e
                } catch (unaryErr: Throwable) {
                    unaryFailure = unaryErr
                }

                var interactionsFallbackFailure: Throwable? = null
                val unaryDailyExhausted = (unaryFailure as? RetriableApiException)?.isDailyQuota == true
                if (!unaryDailyExhausted && !interactionsPrimaryAttempted) {
                    val unaryCode = (unaryFailure as? RetriableApiException)?.httpCode ?: 0
                    if (unaryCode == 429 || unaryCode == 503) {
                        delay(addRetryJitterMs(parseRetryDelayMs(null, "", unaryCode, attempt = 1)))
                    }
                    try {
                        var interactionsModelId = servedModelId
                        var interactionsSig: String? = null
                        streamInteractionsHelium(
                            apiKey = key,
                            spec = spec,
                            systemInstruction = systemInstruction,
                            history = history,
                            jpegBase64 = if (useTextOnlyUnary) null else compactJpegBase64,
                            imageResolution = "low",
                            userPromptText = userPromptText,
                            thinkingLevel = fallbackThinking,
                            forceFreshConnection = true,
                            onReasoning = onReasoning,
                            onSignature = { sig -> interactionsSig = sig },
                            onServerModelVersion = { serverVer ->
                                if (serverVer.isNotBlank()) {
                                    interactionsModelId = serverVer
                                    onModelUsed?.invoke(interactionsModelId, displayNameForModelId(interactionsModelId, spec))
                                }
                            }
                        ) { chunk ->
                            emittedAny = true
                            emit(chunk)
                        }
                        if (emittedAny) {
                            onModelUsed?.invoke(interactionsModelId, displayNameForModelId(interactionsModelId, spec))
                            interactionsSig?.takeIf { it.isNotBlank() }?.let { sig ->
                                onThoughtSignature?.invoke(sig, interactionsModelId)
                            }
                            return@flow
                        }
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: NonRetriableApiException) {
                        throw e
                    } catch (interactionsErr: Throwable) {
                        interactionsFallbackFailure = interactionsErr
                    }
                }

                val bestHeliumErr = preferMostDiagnosticError(
                    lastError,
                    unaryFailure,
                    interactionsFallbackFailure ?: interactionsPrimaryErr
                )
                if (idx == 0 && bestHeliumErr != null) {
                    primarySpecError = bestHeliumErr
                }
                if (hasNextFallback && bestHeliumErr !is NonRetriableApiException) {
                    lastError = bestHeliumErr ?: lastError
                    priorModelFailedWithCongestion = true
                    continue@specLoop
                }
                if (bestHeliumErr != null) throw bestHeliumErr
                return@flow
            }
        }
        val finalErr = preferMostDiagnosticError(lastError, null, primarySpecError) ?: lastError
        if (finalErr != null) throw finalErr
    }.flowOn(Dispatchers.IO)

    private fun preferMostDiagnosticError(
        primaryErr: Throwable?,
        unaryErr: Throwable?,
        interactionsErr: Throwable?
    ): Throwable? {
        // Ignore a 404 from `/v1beta/interactions` if a `/v1beta/models` error exists
        // (e.g. local unit-test servers that only stub `/v1beta/models/...`).
        val validInteractionsErr = interactionsErr?.takeUnless {
            (it as? RetriableApiException)?.httpCode == 404 && (unaryErr != null || primaryErr != null)
        }
        val candidates = listOfNotNull(validInteractionsErr, unaryErr, primaryErr)
        candidates.firstOrNull { it is NonRetriableApiException }?.let { return it }
        candidates.firstOrNull { (it as? RetriableApiException)?.isDailyQuota == true }?.let { return it }
        candidates.firstOrNull { it is RetriableApiException }?.let { return it }
        return candidates.firstOrNull()
    }

    private fun monotonicMs(): Long = System.nanoTime() / 1_000_000L

    private suspend fun callUnaryGenerateContent(
        apiKey: String,
        spec: ApiModelSpec,
        systemInstruction: String,
        contents: JSONArray,
        thinkingLevel: String?,
        mediaResolution: String? = null
    ): SseChunkResult = coroutineScope {
        val genConfig = buildGenerationConfigJson(
            spec = spec,
            thinkingLevel = thinkingLevel,
            includeThoughts = false,
            mediaResolution = mediaResolution
        )
        val body = JSONObject().apply {
            put("systemInstruction", JSONObject().apply {
                put("parts", JSONArray().put(JSONObject().put("text", systemInstruction)))
            })
            put("contents", contents)
            put("generationConfig", genConfig)
        }
        val payloadBytes = body.toString().toByteArray(Charsets.UTF_8)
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
                setFixedLengthStreamingMode(payloadBytes.size)
                connectTimeout = HELIUM_HTTP_CONNECT_TIMEOUT_MS
                readTimeout = HELIUM_UNARY_READ_TIMEOUT_MS
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("Accept", "application/json")
                setRequestProperty("Connection", "close")
                setRequestProperty("x-goog-api-key", apiKey)
            }
            conn.outputStream.use { os ->
                os.write(payloadBytes)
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

    /**
     * Builds a stateless (`store = false`) `Content[]` input array for `/v1beta/interactions`.
     * Sets explicit per-image `"resolution"` (`"medium"` = 560 tokens vs 1,120 default; `"low"` = 280 tokens
     * on congestion retries) and embeds recent turns inside `<recent_conversation>` to avoid HTTP 400
     * missing-thought-signature rejections on stateless multi-turn chats.
     */
    @JvmOverloads
    internal fun buildInteractionsInputJson(
        history: List<GeminiNanoHelper.ChatTurn>,
        jpegBase64: String?,
        userPromptText: String,
        imageResolution: String? = "medium"
    ): JSONArray {
        val validTurns = history.takeLast(4).mapNotNull { turn ->
            val u = sanitizeJsonText(turn.user.trim())
            val a = sanitizeJsonText(turn.assistant.trim())
            if (u.isEmpty() || a.isEmpty()) null else (u to a)
        }
        val cleanPrompt = sanitizeJsonText(userPromptText)
        val combinedPrompt = if (validTurns.isEmpty() || cleanPrompt.contains("<recent_conversation>")) {
            cleanPrompt
        } else {
            buildString(cleanPrompt.length + 256) {
                append("<recent_conversation>\n")
                for ((u, a) in validTurns) {
                    append("Player: ").append(u.take(360)).append('\n')
                    append("Assistant: ").append(a.take(600)).append('\n')
                }
                append("</recent_conversation>\n\n")
                append(cleanPrompt)
            }
        }
        return JSONArray().apply {
            if (!jpegBase64.isNullOrEmpty()) {
                put(JSONObject().apply {
                    put("type", "image")
                    put("data", jpegBase64)
                    put("mime_type", "image/jpeg")
                    if (!imageResolution.isNullOrBlank()) {
                        put("resolution", imageResolution)
                    }
                })
            }
            put(JSONObject().apply {
                put("type", "text")
                put("text", combinedPrompt)
            })
        }
    }

    /**
     * Parses a single SSE JSON payload (or non-streamed `Interaction` JSON object) from Google's
     * official `/v1beta/interactions` endpoint (`interaction.created`, `step.start`, `step.delta`,
     * `content.start`, `content.delta`, `interaction.completed`, `error`).
     *
     * Strictly restricts `steps` / `outputs` array extraction to non-SSE unary responses (`eventType.isEmpty()`)
     * so `interaction.completed` SSE summary events can NEVER re-emit already-streamed delta text.
     */
    @JvmOverloads
    internal fun parseInteractionsPayload(
        jsonStr: String,
        modelLabel: String,
        stepTypesByIndex: MutableMap<Int, String>? = null
    ): SseChunkResult {
        val obj = runCatching { JSONObject(jsonStr) }.getOrNull() ?: return SseChunkResult("", false, null)
        val eventType = obj.optString("event_type", "")
        val errObj = obj.optJSONObject("error")
        if (errObj != null || eventType == "error") {
            val errCodeStr = errObj?.optString("code", "").orEmpty().lowercase(Locale.US)
            val errCodeInt = errObj?.optInt("code", 0) ?: 0
            val mappedCode = when {
                errCodeInt in 400..599 -> errCodeInt
                errCodeStr.contains("rate_limit") || errCodeStr.contains("quota") || errCodeStr.contains("too_many") || errCodeStr.contains("resource_exhausted") -> 429
                errCodeStr.contains("timeout") || errCodeStr.contains("deadline") -> 504
                errCodeStr.contains("invalid") || errCodeStr.contains("bad_request") -> 400
                errCodeStr.contains("permission") || errCodeStr.contains("unauth") -> 403
                else -> 503
            }
            throw classifyHttpFailure(mappedCode, jsonStr, modelLabel)
        }

        val interactionObj = obj.optJSONObject("interaction") ?: obj.takeIf { it.optString("object") == "interaction" }
        val serverModel = interactionObj?.optString("model", "")
            ?.trim()
            ?.removePrefix("models/")
            ?.takeIf { it.isNotEmpty() }

        if (eventType == "step.start" || eventType == "content.start") {
            val idx = obj.optInt("index", -1)
            val stepObj = obj.optJSONObject("step") ?: obj.optJSONObject("content")
            val st = stepObj?.optString("type", "").orEmpty()
            if (idx >= 0 && st.isNotEmpty()) {
                stepTypesByIndex?.put(idx, st)
            }
            val sig = stepObj?.optString("signature", "")?.takeIf { it.isNotEmpty() }
            return SseChunkResult(
                visibleText = "",
                hasActivity = true,
                thoughtSignature = sig,
                modelVersion = serverModel,
                hasThoughtActivity = st == "thought" || sig != null
            )
        }

        if (eventType == "step.delta" || eventType == "content.delta") {
            val idx = obj.optInt("index", -1)
            val stepType = if (idx >= 0) stepTypesByIndex?.get(idx) else null
            val delta = obj.optJSONObject("delta") ?: return SseChunkResult("", true, null, modelVersion = serverModel)
            return when (delta.optString("type", "")) {
                "text" -> {
                    val isThought = stepType == "thought"
                    val visible = if (isThought) "" else delta.optString("text", "")
                    SseChunkResult(
                        visibleText = visible,
                        hasActivity = true,
                        thoughtSignature = null,
                        modelVersion = serverModel,
                        hasThoughtActivity = isThought
                    )
                }
                "thought_signature" -> SseChunkResult(
                    visibleText = "",
                    hasActivity = true,
                    thoughtSignature = delta.optString("signature", "").takeIf { it.isNotEmpty() },
                    modelVersion = serverModel,
                    hasThoughtActivity = true
                )
                else -> SseChunkResult("", true, null, modelVersion = serverModel, hasThoughtActivity = stepType == "thought")
            }
        }

        // Non-SSE unary Interaction JSON fallback ONLY (`eventType.isEmpty()`): if an SSE event like
        // `interaction.completed` carries a summary `steps` / `outputs` array, ignore it so streamed text is never duplicated!
        if (eventType.isEmpty()) {
            val steps = interactionObj?.optJSONArray("steps") ?: obj.optJSONArray("steps")
            if (steps != null) {
                val sb = StringBuilder()
                var latestSig: String? = null
                var sawThought = false
                for (i in 0 until steps.length()) {
                    val step = steps.optJSONObject(i) ?: continue
                    when (step.optString("type", "")) {
                        "thought" -> {
                            sawThought = true
                            val sig = step.optString("signature", "")
                            if (sig.isNotEmpty()) latestSig = sig
                        }
                        "model_output" -> {
                            val contentArr = step.optJSONArray("content")
                            if (contentArr != null) {
                                for (j in 0 until contentArr.length()) {
                                    val c = contentArr.optJSONObject(j) ?: continue
                                    if (c.optString("type", "text") == "text") {
                                        sb.append(c.optString("text", ""))
                                    }
                                }
                            }
                        }
                    }
                }
                return SseChunkResult(
                    visibleText = sb.toString(),
                    hasActivity = steps.length() > 0 || serverModel != null,
                    thoughtSignature = latestSig,
                    modelVersion = serverModel,
                    finishReason = interactionObj?.optString("status", "").orEmpty().uppercase(Locale.US),
                    hasThoughtActivity = sawThought || latestSig != null
                )
            }

            val outputs = interactionObj?.optJSONArray("outputs") ?: obj.optJSONArray("outputs")
            if (outputs != null) {
                val sb = StringBuilder()
                var latestSig: String? = null
                var sawThought = false
                for (i in 0 until outputs.length()) {
                    val outItem = outputs.optJSONObject(i) ?: continue
                    when (outItem.optString("type", "")) {
                        "thought" -> {
                            sawThought = true
                            val sig = outItem.optString("signature", "")
                            if (sig.isNotEmpty()) latestSig = sig
                        }
                        "text" -> sb.append(outItem.optString("text", ""))
                    }
                }
                return SseChunkResult(
                    visibleText = sb.toString(),
                    hasActivity = outputs.length() > 0 || serverModel != null,
                    thoughtSignature = latestSig,
                    modelVersion = serverModel,
                    finishReason = interactionObj?.optString("status", "").orEmpty().uppercase(Locale.US),
                    hasThoughtActivity = sawThought || latestSig != null
                )
            }
        }

        val hasActivity = eventType.isNotEmpty() || serverModel != null
        return SseChunkResult("", hasActivity, null, modelVersion = serverModel)
    }

    private suspend fun streamInteractionsHelium(
        apiKey: String,
        spec: ApiModelSpec,
        systemInstruction: String,
        history: List<GeminiNanoHelper.ChatTurn>,
        jpegBase64: String?,
        imageResolution: String?,
        userPromptText: String,
        thinkingLevel: String?,
        forceFreshConnection: Boolean,
        onReasoning: (() -> Unit)?,
        onSignature: (String) -> Unit,
        onServerModelVersion: (String) -> Unit,
        onChunk: suspend (String) -> Unit
    ) = coroutineScope {
        val clampedThinking = clampThinkingLevelForModel(thinkingLevel, spec.modelId)
        val body = JSONObject().apply {
            put("model", spec.modelId)
            if (systemInstruction.isNotBlank()) {
                put("system_instruction", systemInstruction)
            }
            put("input", buildInteractionsInputJson(history, jpegBase64, userPromptText, imageResolution = imageResolution))
            put("generation_config", JSONObject().apply {
                put("max_output_tokens", HELIUM_MAX_OUTPUT_TOKENS)
                if (clampedThinking != null) {
                    put("thinking_level", clampedThinking.lowercase(Locale.US))
                    put("thinking_summaries", "none")
                }
            })
            put("store", false)
            put("stream", true)
        }
        val payloadBytes = body.toString().toByteArray(Charsets.UTF_8)
        val stage1Ms = heliumInteractionsConnectTimeoutMs
        val stage2HeartbeatMs = heliumThoughtHeartbeatTimeoutMs
        val startMs = monotonicMs()
        val preUploadAllowanceMs = maxOf(stage1Ms, HELIUM_UPLOAD_DEADLINE_MS)

        val connRef = AtomicReference<HttpURLConnection?>(null)
        val firstVisibleTokenReceived = AtomicBoolean(false)
        val watchdogTriggered = AtomicBoolean(false)
        val reasoningNotified = AtomicBoolean(false)
        val maxThinkingCeilingMs = AtomicLong(startMs + preUploadAllowanceMs + stage2HeartbeatMs)
        val watchdogDeadlineMs = AtomicLong(startMs + preUploadAllowanceMs)

        fun refreshThinkingHeartbeat(notifyReasoning: Boolean = true) {
            val refreshed = (monotonicMs() + stage2HeartbeatMs).coerceAtMost(maxThinkingCeilingMs.get())
            watchdogDeadlineMs.updateAndGet { prev -> maxOf(prev, refreshed) }
            if (notifyReasoning && reasoningNotified.compareAndSet(false, true)) {
                onReasoning?.invoke()
            }
        }

        val job = currentCoroutineContext()[kotlinx.coroutines.Job]
        val cancelHandle = job?.invokeOnCompletion { cause ->
            if (cause != null) runCatching { connRef.get()?.disconnect() }
        }
        val watchdogJob = launch {
            while (!firstVisibleTokenReceived.get()) {
                val remaining = watchdogDeadlineMs.get() - monotonicMs()
                if (remaining <= 0L) {
                    if (!firstVisibleTokenReceived.get()) {
                        watchdogTriggered.set(true)
                        runCatching { connRef.get()?.disconnect() }
                    }
                    break
                }
                delay(remaining.coerceIn(20L, 120L))
            }
        }

        try {
            currentCoroutineContext().ensureActive()
            val url = URL(interactionsEndpointUrl())
            val conn = (url.openConnection() as HttpURLConnection)
            connRef.set(conn)
            if (job != null && !job.isActive) {
                conn.disconnect()
                throw kotlinx.coroutines.CancellationException("Request cancelled before interactions connect")
            }
            conn.apply {
                requestMethod = "POST"
                doOutput = true
                setFixedLengthStreamingMode(payloadBytes.size)
                connectTimeout = HELIUM_HTTP_CONNECT_TIMEOUT_MS
                readTimeout = HELIUM_STREAM_READ_TIMEOUT_MS
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("Accept", "text/event-stream")
                setRequestProperty("Connection", if (forceFreshConnection) "close" else "keep-alive")
                setRequestProperty("x-goog-api-key", apiKey)
            }
            conn.outputStream.use { os ->
                os.write(payloadBytes)
                os.flush()
            }

            val uploadedAtMs = monotonicMs()
            maxThinkingCeilingMs.set(uploadedAtMs + maxOf(heliumMaxThinkingDurationMs, stage1Ms))
            watchdogDeadlineMs.set(uploadedAtMs + stage1Ms)

            val code = conn.responseCode
            if (code !in 200..299) {
                val retryAfterHeader = conn.getHeaderField("Retry-After")
                val errBody = runCatching {
                    conn.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
                }.getOrDefault("")
                throw classifyHttpFailure(code, errBody, spec.displayName, retryAfterHeader)
            }

            if (!forceFreshConnection) markConnectionWarm()
            refreshThinkingHeartbeat(notifyReasoning = false)

            suspend fun applyParsed(parsed: SseChunkResult) {
                parsed.modelVersion?.let(onServerModelVersion)
                parsed.thoughtSignature?.takeIf { it.isNotBlank() }?.let(onSignature)
                if (parsed.visibleText.isNotEmpty()) {
                    if (firstVisibleTokenReceived.compareAndSet(false, true)) {
                        watchdogJob.cancel()
                    }
                    onChunk(parsed.visibleText)
                } else if (parsed.hasActivity && !firstVisibleTokenReceived.get()) {
                    refreshThinkingHeartbeat(notifyReasoning = parsed.hasThoughtActivity)
                }
            }

            BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { reader ->
                val dataBuffer = StringBuilder()
                val rawFallbackBuffer = StringBuilder()
                val stepTypesByIndex = HashMap<Int, String>()
                var sawSseDataLine = false

                suspend fun dispatchPayload() {
                    if (dataBuffer.isEmpty()) return
                    val jsonStr = dataBuffer.toString().trim()
                    dataBuffer.setLength(0)
                    if (jsonStr.isEmpty() || jsonStr == "[DONE]") return
                    applyParsed(parseInteractionsPayload(jsonStr, spec.displayName, stepTypesByIndex))
                }

                while (true) {
                    currentCoroutineContext().ensureActive()
                    val line = reader.readLine()
                    if (line == null) {
                        dispatchPayload()
                        break
                    }
                    if (line.isEmpty()) {
                        dispatchPayload()
                        continue
                    }
                    if (line.startsWith(":")) {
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
                                dispatchPayload()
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

                if (!sawSseDataLine && rawFallbackBuffer.isNotEmpty()) {
                    applyParsed(parseInteractionsPayload(rawFallbackBuffer.toString().trim(), spec.displayName, stepTypesByIndex))
                }
            }
        } catch (e: Throwable) {
            if (watchdogTriggered.get() && !firstVisibleTokenReceived.get()) {
                throw SocketTimeoutException("${spec.displayName} timed out waiting for first token.")
            }
            throw e
        } finally {
            watchdogJob.cancel()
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
        mediaResolution: String? = null,
        forceFreshConnection: Boolean,
        enableWatchdog: Boolean,
        onReasoning: (() -> Unit)?,
        onSignature: (String) -> Unit,
        onServerModelVersion: (String) -> Unit,
        onChunk: suspend (String) -> Unit
    ): String = coroutineScope {
        val isHelium = isHeliumModel(spec.modelId)
        val genConfig = buildGenerationConfigJson(
            spec,
            thinkingLevel,
            includeThoughts = includeThoughts,
            mediaResolution = mediaResolution
        )
        val body = JSONObject().apply {
            put("systemInstruction", JSONObject().apply {
                put("parts", JSONArray().put(JSONObject().put("text", systemInstruction)))
            })
            put("contents", contents)
            put("generationConfig", genConfig)
        }
        val payloadBytes = body.toString().toByteArray(Charsets.UTF_8)

        val stage1Ms = if (isHelium) heliumStage1ConnectTimeoutMs else NON_HELIUM_STAGE1_CONNECT_TIMEOUT_MS
        val stage2HeartbeatMs = if (isHelium) heliumThoughtHeartbeatTimeoutMs else NON_HELIUM_STAGE2_THINKING_TIMEOUT_MS
        val startMs = monotonicMs()
        val preUploadAllowanceMs = if (isHelium) maxOf(stage1Ms, HELIUM_UPLOAD_DEADLINE_MS) else maxOf(stage1Ms, 20_000L)

        val connRef = AtomicReference<HttpURLConnection?>(null)
        val firstVisibleTokenReceived = AtomicBoolean(false)
        val watchdogTriggered = AtomicBoolean(false)
        val reasoningNotified = AtomicBoolean(false)
        val maxThinkingCeilingMs = AtomicLong(startMs + preUploadAllowanceMs + stage2HeartbeatMs)
        val watchdogDeadlineMs = AtomicLong(startMs + preUploadAllowanceMs)
        var latestFinishReason = ""

        fun refreshThinkingHeartbeat(notifyReasoning: Boolean = true) {
            val refreshed = (monotonicMs() + stage2HeartbeatMs).coerceAtMost(maxThinkingCeilingMs.get())
            watchdogDeadlineMs.updateAndGet { prev -> maxOf(prev, refreshed) }
            if (notifyReasoning && reasoningNotified.compareAndSet(false, true)) {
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
                    delay(remaining.coerceIn(20L, 120L))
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
                setFixedLengthStreamingMode(payloadBytes.size)
                connectTimeout = if (isHelium) HELIUM_HTTP_CONNECT_TIMEOUT_MS else NON_HELIUM_HTTP_CONNECT_TIMEOUT_MS
                readTimeout = if (isHelium) HELIUM_STREAM_READ_TIMEOUT_MS else NON_HELIUM_STREAM_READ_TIMEOUT_MS
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("Accept", "text/event-stream")
                setRequestProperty("Connection", if (forceFreshConnection) "close" else "keep-alive")
                setRequestProperty("x-goog-api-key", apiKey)
            }
            conn.outputStream.use { os ->
                os.write(payloadBytes)
                os.flush()
            }

            // Start the Stage-1 prefill/first-token clock ONLY AFTER the request body has finished uploading
            // over the network so mobile image upload time never steals from Gemini Helium's reasoning budget!
            val uploadedAtMs = monotonicMs()
            maxThinkingCeilingMs.set(
                uploadedAtMs + if (isHelium) maxOf(heliumMaxThinkingDurationMs, stage1Ms) else (stage1Ms + stage2HeartbeatMs)
            )
            watchdogDeadlineMs.set(uploadedAtMs + stage1Ms)

            val code = conn.responseCode
            if (code !in 200..299) {
                val retryAfterHeader = conn.getHeaderField("Retry-After")
                val errBody = runCatching {
                    conn.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
                }.getOrDefault("")
                throw classifyHttpFailure(code, errBody, spec.displayName, retryAfterHeader)
            }

            if (!forceFreshConnection) markConnectionWarm()
            refreshThinkingHeartbeat(notifyReasoning = false)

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
                    refreshThinkingHeartbeat(notifyReasoning = parsed.hasThoughtActivity)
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
            var anyThought = false
            var latestSig: String? = null
            var latestVer: String? = null
            var latestFinish = ""
            for (i in 0 until arr.length()) {
                val elem = arr.optJSONObject(i) ?: continue
                val res = parseSseChunk(elem.toString(), modelLabel)
                if (res.visibleText.isNotEmpty()) sb.append(res.visibleText)
                if (res.hasActivity) anyActivity = true
                if (res.hasThoughtActivity) anyThought = true
                if (!res.thoughtSignature.isNullOrBlank()) latestSig = res.thoughtSignature
                if (!res.modelVersion.isNullOrBlank()) latestVer = res.modelVersion
                if (res.finishReason.isNotEmpty()) latestFinish = res.finishReason
            }
            return SseChunkResult(
                visibleText = sb.toString(),
                hasActivity = anyActivity,
                thoughtSignature = latestSig,
                modelVersion = latestVer,
                finishReason = latestFinish,
                hasThoughtActivity = anyThought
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
        val finishReason: String = "",
        val hasThoughtActivity: Boolean = false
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
                parseExplicitServerRetryDelayMs(retryAfterHeader, rawBody)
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
            finishReason = finishReason,
            hasThoughtActivity = sawThought || latestSignature != null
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
            JSONObject(rawBody).optJSONObject("error")?.optString("message", "").orEmpty().trim()
        }.getOrDefault("")
        val cleanSnippet = apiMsg
            .lineSequence()
            .firstOrNull()
            ?.trim()
            ?.take(140)
            .orEmpty()
        return when (code) {
            400 -> if (isInvalidApiKeyError(apiMsg, rawBody)) {
                "Invalid Gemini API key. Check your key in Settings → Game Enhancements."
            } else {
                apiMsg.ifEmpty { "$modelLabel rejected that request (400)." }
            }
            401, 403 -> if (apiMsg.contains("Region", ignoreCase = true) || apiMsg.contains("location", ignoreCase = true) || apiMsg.contains("country", ignoreCase = true)) {
                "$modelLabel free tier requires a billing-linked Google AI Studio project in your region."
            } else if (cleanSnippet.isNotEmpty() && !isInvalidApiKeyError(apiMsg, rawBody)) {
                "$modelLabel access denied ($code): $cleanSnippet"
            } else {
                "Invalid or unauthorized Gemini API key. Verify it in Google AI Studio."
            }
            404 -> "$modelLabel isn't enabled for this API key in Google AI Studio."
            429 -> if (isDailyQuotaExhausted(rawBody)) {
                "$modelLabel daily free-tier request limit reached (resets at midnight Pacific time)."
            } else {
                "$modelLabel free-tier rate limit reached (429) — wait 15–30 seconds and try again."
            }
            408, 504 -> "$modelLabel timed out ($code) — try again."
            500, 502, 503 -> if (apiMsg.contains("high demand", ignoreCase = true) || apiMsg.contains("overloaded", ignoreCase = true)) {
                "$modelLabel is experiencing high demand on Google's servers ($code) — try again in a moment."
            } else {
                "$modelLabel is temporarily busy ($code) — try again in a moment."
            }
            else -> apiMsg.ifEmpty { "$modelLabel error ($code). Try again." }
        }
    }
}
