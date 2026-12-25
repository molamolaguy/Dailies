package com.dailygames.hub

import android.graphics.Bitmap
import android.os.Build
import androidx.annotation.RequiresApi
import com.google.mlkit.genai.common.DownloadStatus
import com.google.mlkit.genai.common.FeatureStatus
import com.google.mlkit.genai.common.GenAiException
import com.google.mlkit.genai.prompt.Generation
import com.google.mlkit.genai.prompt.GenerationConfig
import com.google.mlkit.genai.prompt.GenerativeModel
import com.google.mlkit.genai.prompt.ImagePart
import com.google.mlkit.genai.prompt.ModelConfig
import com.google.mlkit.genai.prompt.ModelPreference
import com.google.mlkit.genai.prompt.ModelReleaseStage
import com.google.mlkit.genai.prompt.TextPart
import com.google.mlkit.genai.prompt.generateContentRequest
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map

/**
 * On-device Agentic Assistance powered by Android AICore via the ML Kit GenAI Prompt API.
 * Supports discovering and selecting between on-device model profiles (e.g. Gemini Nano 4 / 3,
 * Full vs Fast, Stable vs Preview / Gemma preview builds) while keeping minSdk 24 via API 26+ guards.
 */
class GeminiNanoHelper(@Volatile private var profileId: String = PROFILE_AUTO) {

    enum class Availability {
        AVAILABLE,
        DOWNLOADABLE,
        DOWNLOADING,
        UNAVAILABLE
    }

    data class StatusInfo(
        val availability: Availability,
        val modelName: String = "",
        val profileId: String = PROFILE_AUTO
    )

    data class ModelOption(
        val id: String,
        val label: String,
        val subtitle: String,
        val availability: Availability,
        val modelName: String
    )

    sealed class DownloadUpdate {
        data object Started : DownloadUpdate()
        data class Progress(val bytesDownloaded: Long) : DownloadUpdate()
        data object Completed : DownloadUpdate()
        data class Failed(val message: String) : DownloadUpdate()
    }

    @Volatile private var client: Any? = null
    @Volatile private var clientProfileId: String? = null
    @Volatile private var cachedAvailableStatus: StatusInfo? = null
    @Volatile private var cachedAvailableAtMs: Long = 0L

    internal fun onDeviceProfileId(raw: String?): String {
        val norm = normalizeProfileId(raw)
        return if (norm.startsWith("api:")) PROFILE_AUTO else norm
    }

    init {
        profileId = onDeviceProfileId(profileId)
    }

    @Synchronized
    fun setProfile(newProfileId: String) {
        val normalized = onDeviceProfileId(newProfileId)
        if (normalized != profileId) {
            close()
            profileId = normalized
        }
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private fun createClientFor(pid: String): GenerativeModel {
        val norm = onDeviceProfileId(pid)
        if (norm == PROFILE_AUTO) return Generation.getClient()
        val stage = if (norm.startsWith("preview_")) ModelReleaseStage.PREVIEW else ModelReleaseStage.STABLE
        val pref = if (norm.endsWith("_fast")) ModelPreference.FAST else ModelPreference.FULL
        val mc = ModelConfig.builder().apply {
            releaseStage = stage
            preference = pref
        }.build()
        val gc = GenerationConfig.Builder().apply {
            modelConfig = mc
        }.build()
        return Generation.getClient(gc)
    }

    @RequiresApi(Build.VERSION_CODES.O)
    @Synchronized
    private fun model(): GenerativeModel {
        val existing = client as? GenerativeModel
        if (existing != null && clientProfileId == profileId) return existing
        close()
        val created = createClientFor(profileId)
        client = created
        clientProfileId = profileId
        return created
    }

    suspend fun checkStatus(): StatusInfo {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return StatusInfo(Availability.UNAVAILABLE, "", profileId)
        }
        return checkStatusFor(profileId).also { info ->
            if (info.availability == Availability.AVAILABLE) {
                cachedAvailableStatus = info
                cachedAvailableAtMs = System.nanoTime() / 1_000_000L
            } else {
                cachedAvailableStatus = null
            }
        }
    }

    /** Reuses a verified [Availability.AVAILABLE] status within [maxAgeMs] to skip redundant AICore Binder IPC. */
    suspend fun checkStatusCached(maxAgeMs: Long = 30_000L): StatusInfo {
        val cached = cachedAvailableStatus
        val nowMs = System.nanoTime() / 1_000_000L
        if (cached != null && cached.profileId == profileId &&
            cached.availability == Availability.AVAILABLE &&
            (nowMs - cachedAvailableAtMs) in 0L..maxAgeMs
        ) {
            return cached
        }
        return checkStatus()
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private suspend fun checkStatusFor(pid: String): StatusInfo {
        val effectivePid = onDeviceProfileId(pid)
        val useCached = (effectivePid == profileId)
        val m = runCatching { if (useCached) model() else createClientFor(effectivePid) }.getOrNull()
            ?: return StatusInfo(Availability.UNAVAILABLE, "", effectivePid)
        return try {
            val status = try {
                m.checkStatus()
            } catch (_: NullPointerException) {
                delay(250)
                m.checkStatus()
            } catch (_: IllegalStateException) {
                delay(250)
                m.checkStatus()
            }
            val availability = when (status) {
                FeatureStatus.AVAILABLE -> Availability.AVAILABLE
                FeatureStatus.DOWNLOADABLE -> Availability.DOWNLOADABLE
                FeatureStatus.DOWNLOADING -> Availability.DOWNLOADING
                else -> Availability.UNAVAILABLE
            }
            val baseName = if (availability == Availability.AVAILABLE) {
                runCatching { m.getBaseModelName() }.getOrNull().orEmpty()
            } else {
                ""
            }
            StatusInfo(availability, formatModelName(baseName), pid)
        } catch (_: Throwable) {
            StatusInfo(Availability.UNAVAILABLE, "", pid)
        } finally {
            if (!useCached) runCatching { m.close() }
        }
    }

    /**
     * Probes the device's AICore runtime for all available on-device model profiles
     * (Stable/Preview × Full/Fast) concurrently after warming the default client.
     */
    suspend fun discoverOnDeviceModels(): List<ModelOption> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return emptyList()
        return discoverOnDeviceModelsApi26()
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private suspend fun discoverOnDeviceModelsApi26(): List<ModelOption> = coroutineScope {
        // Probe default Auto client first so AICore warms up cleanly before parallel profile probes.
        val defaultAuto = checkStatusFor(PROFILE_AUTO)
        if (profileId == PROFILE_AUTO && defaultAuto.availability == Availability.AVAILABLE) {
            cachedAvailableStatus = defaultAuto
            cachedAvailableAtMs = System.nanoTime() / 1_000_000L
        }
        val probes = listOf(
            Triple(PROFILE_STABLE_FULL, "Full (Stable)", "Highest quality on-device model"),
            Triple(PROFILE_STABLE_FAST, "Fast (Stable)", "Lower-latency on-device variant"),
            Triple(PROFILE_PREVIEW_FULL, "Full (Preview)", "AICore developer preview / Gemma build"),
            Triple(PROFILE_PREVIEW_FAST, "Fast (Preview)", "Compact preview on-device build")
        )
        val probeResults = probes.map { probe ->
            async { probe to checkStatusFor(probe.first) }
        }.awaitAll()

        val found = ArrayList<ModelOption>()
        var bestAuto: StatusInfo? = if (defaultAuto.availability != Availability.UNAVAILABLE) defaultAuto else null
        val seenKeys = HashSet<String>()

        for ((probe, info) in probeResults) {
            val (id, tierLabel, desc) = probe
            if (info.availability == Availability.UNAVAILABLE) continue
            if (bestAuto == null || (bestAuto.availability != Availability.AVAILABLE && info.availability == Availability.AVAILABLE)) {
                bestAuto = info
            }
            val displayModel = info.modelName.ifEmpty {
                if (id.startsWith("preview_")) "AICore Preview Model" else "Gemini Nano"
            }
            val dedupeKey = "${displayModel.lowercase()}|$id"
            if (seenKeys.add(dedupeKey)) {
                found.add(
                    ModelOption(
                        id = id,
                        label = "$displayModel · $tierLabel",
                        subtitle = desc,
                        availability = info.availability,
                        modelName = displayModel
                    )
                )
            }
        }

        val autoStatus = bestAuto ?: defaultAuto
        val autoSubtitle = when (autoStatus.availability) {
            Availability.AVAILABLE -> "Automatically uses ${autoStatus.modelName.ifEmpty { "best on-device model" }}"
            Availability.DOWNLOADABLE -> "Ready to download via Android AICore"
            Availability.DOWNLOADING -> "Downloading via Android AICore..."
            Availability.UNAVAILABLE -> "No supported on-device model detected"
        }
        val result = ArrayList<ModelOption>(found.size + 1)
        result.add(
            ModelOption(
                id = PROFILE_AUTO,
                label = "Auto (Recommended)",
                subtitle = autoSubtitle,
                availability = autoStatus.availability,
                modelName = autoStatus.modelName
            )
        )
        result.addAll(found)
        result
    }

    fun downloadModel(): Flow<DownloadUpdate> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return emptyFlow()
        return downloadModelApi26()
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private fun downloadModelApi26(): Flow<DownloadUpdate> {
        val m = runCatching { model() }.getOrElse { e ->
            return flow { emit(DownloadUpdate.Failed(e.message ?: "On-device AI unavailable")) }
        }
        return runCatching {
            m.download().map { st ->
                when (st) {
                    is DownloadStatus.DownloadStarted -> DownloadUpdate.Started
                    is DownloadStatus.DownloadProgress -> DownloadUpdate.Progress(st.totalBytesDownloaded)
                    is DownloadStatus.DownloadCompleted -> DownloadUpdate.Completed
                    is DownloadStatus.DownloadFailed -> DownloadUpdate.Failed(st.e.message ?: "Download failed")
                }
            }
        }.getOrElse { e ->
            flow { emit(DownloadUpdate.Failed(e.message ?: "Download failed")) }
        }
    }

    data class ChatTurn(
        val user: String,
        val assistant: String,
        val thoughtSignature: String? = null,
        val modelId: String? = null,
        val modelLabel: String? = null
    )

    /** Warms up Android AICore in the background when the player opens so first inference is fast. */
    suspend fun prewarm() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        runCatching { checkStatus() }
    }

    /**
     * Streams a concise hint or direct answer for the current puzzle using both the captured WebView
     * [bitmap] (scaled down to keep TPU prefill fast), structured [pageText] extracted from the DOM,
     * optional catalog [gameMeta], and recent [history] turns.
     */
    fun streamHint(
        bitmap: Bitmap?,
        pageText: String,
        gameName: String,
        userRequest: String,
        gameMeta: String = "",
        history: List<ChatTurn> = emptyList(),
        allowTextOnlyFallback: Boolean = true,
        onModelUsed: ((String, String) -> Unit)? = null
    ): Flow<String> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return flow { emit("On-device Agentic Assistance requires Android 8.0 or newer.") }
        }
        return streamHintApi26(bitmap, pageText, gameName, userRequest, gameMeta, history, allowTextOnlyFallback, onModelUsed)
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private fun streamHintApi26(
        bitmap: Bitmap?,
        pageText: String,
        gameName: String,
        userRequest: String,
        gameMeta: String,
        history: List<ChatTurn>,
        allowTextOnlyFallback: Boolean,
        onModelUsed: ((String, String) -> Unit)?
    ): Flow<String> = flow {
        val m = model()
        val rawBaseName = runCatching { m.getBaseModelName() }.getOrNull().orEmpty().trim()
        val formattedName = formatModelName(rawBaseName)
        onModelUsed?.invoke(rawBaseName.ifEmpty { "gemini-nano" }, formattedName)
        val validBitmap = bitmap?.takeIf { !it.isRecycled && it.width > 0 && it.height > 0 }
        val hasImage = validBitmap != null
        val hasPageText = pageText.isNotBlank()

        // Ordered fallback ladder: never fall back to a completely blind (0-image, 0-page-text)
        // prompt when screen context existed, and when a Cloud API fallback key is saved
        // (allowTextOnlyFallback == false), let image rejections fail over to multimodal Cloud AI.
        data class Attempt(val maxImageEdge: Int, val includePageText: Boolean)
        val attempts = buildList {
            if (hasImage) {
                add(Attempt(MAX_IMAGE_EDGE, hasPageText))
                add(Attempt(COMPACT_IMAGE_EDGE, false))
            }
            if (hasPageText && (!hasImage || allowTextOnlyFallback)) {
                add(Attempt(0, true))
            }
            if (!hasImage && !hasPageText) {
                add(Attempt(0, false))
            }
        }.distinct()

        var lastError: Throwable? = null
        for ((idx, attempt) in attempts.withIndex()) {
            val scaled = if (attempt.maxImageEdge > 0 && validBitmap != null) {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                    scaleForInference(validBitmap, attempt.maxImageEdge)
                }
            } else {
                null
            }
            val prompt = buildPrompt(
                gameName = gameName,
                pageText = if (attempt.includePageText) pageText else "",
                userRequest = userRequest,
                hasScreenshot = scaled != null,
                gameMeta = gameMeta,
                history = history
            )
            val request = if (scaled != null) {
                generateContentRequest(ImagePart(scaled), TextPart(prompt)) {
                    temperature = 0.35f
                    topK = 24
                    maxOutputTokens = 512
                }
            } else {
                generateContentRequest(TextPart(prompt)) {
                    temperature = 0.35f
                    topK = 24
                    maxOutputTokens = 512
                }
            }
            var emitted = false
            try {
                m.generateContentStream(request).collect { response ->
                    val chunk = response.candidates.firstOrNull()?.text.orEmpty()
                    if (chunk.isNotEmpty()) {
                        emitted = true
                        emit(chunk)
                    }
                }
                return@flow
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                lastError = e
                val canFallback = !emitted && idx < attempts.lastIndex && isFallbackEligible(e)
                if (!canFallback) throw e
            } finally {
                if (scaled != null && scaled !== validBitmap && !scaled.isRecycled) {
                    scaled.recycle()
                }
            }
        }
        if (lastError != null) throw lastError
    }

    @Synchronized
    fun close() {
        val old = client
        client = null
        clientProfileId = null
        cachedAvailableStatus = null
        cachedAvailableAtMs = 0L
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching { (old as? GenerativeModel)?.close() }
        }
    }

    companion object {
        const val PROFILE_AUTO = "auto"
        const val PROFILE_STABLE_FULL = "stable_full"
        const val PROFILE_STABLE_FAST = "stable_fast"
        const val PROFILE_PREVIEW_FULL = "preview_full"
        const val PROFILE_PREVIEW_FAST = "preview_fast"

        private const val MAX_IMAGE_EDGE = 768
        private const val COMPACT_IMAGE_EDGE = 512
        private const val MAX_NANO_PAGE_TEXT_CHARS = 1800
        private const val MAX_API_PAGE_TEXT_CHARS = 3000
        private const val MAX_NANO_HISTORY_CHARS = 700

        private val EXPLICIT_NO_SPOILER_RE = Regex(
            "\\b(without spoiling|don't spoil|do not spoil|no spoilers?|don't (tell|give) me (the )?(final )?(answer|solution)|just a (hint|clue|nudge))\\b",
            RegexOption.IGNORE_CASE
        )
        private val ASKS_FOR_HINT_RE = Regex("\\b(hint|clue|nudge)\\b", RegexOption.IGNORE_CASE)
        private val ASKS_DIRECT_ANSWER_RE = Regex(
            "\\b(what('s| is| are) (the |this )?(answer|word|country|city|place|location|movie|game|pokemon|character|person|song|group|categories|solution)|give me (the )?(answer|word|solution)|tell me (the )?(answer|word|location|country|solution)|solve (it|this)|just tell me|who is (this|it)|where is (this|it))\\b",
            RegexOption.IGNORE_CASE
        )
        private val REFUSAL_RE = Regex(
            "(?:^|\\b)(i (?:can't|cannot|won't|will not|am unable to|am not able to|'m unable to|'m not able to) (?:just )?(?:give|provide|tell|reveal|spoil|share|solve)|" +
                "i(?:'m| am) sorry,? (?:but )?i (?:can't|cannot|won't|am unable)|" +
                "(?:instead of|rather than) (?:just )?(?:giving|telling|providing|revealing) (?:you )?(?:the )?(?:direct |exact |final )?(?:answer|word|solution|country|location)|" +
                "giving (?:you |away )?the (?:direct |exact |final )?(?:answer|word|solution) would (?:spoil|ruin)|" +
                "as an ai(?: assistant| language model)?,? i (?:can't|cannot|don't))",
            RegexOption.IGNORE_CASE
        )
        private val POTENTIAL_REFUSAL_START_RE = Regex(
            "^\\s*(?:i\\b|i'm\\b|im\\b|sorry\\b|apologies\\b|unfortunately\\b|instead\\b|rather\\b|giving\\b|without\\b|as\\s+an?\\b)",
            RegexOption.IGNORE_CASE
        )

        fun wantsHintOnly(userRequest: String): Boolean {
            val req = userRequest.trim()
            val explicitNoSpoiler = EXPLICIT_NO_SPOILER_RE.containsMatchIn(req)
            val asksForHint = ASKS_FOR_HINT_RE.containsMatchIn(req)
            val asksDirect = ASKS_DIRECT_ANSWER_RE.containsMatchIn(req)
            return explicitNoSpoiler || (asksForHint && !asksDirect)
        }

        /**
         * Fast opening-prefix guard for live streaming: returns true only when [partialText] begins with
         * words that *could* evolve into a direct-answer refusal (`"I can't..."`, `"Sorry..."`, `"Instead of..."`).
         * Direct answers like `"The answer is **CRANE**"` or `"Slovenia — look at..."` return false at ~20 chars!
         */
        fun mayStartAsRefusal(partialText: String): Boolean {
            val trimmed = partialText.trimStart()
            if (trimmed.length < 18) return true
            return POTENTIAL_REFUSAL_START_RE.containsMatchIn(trimmed.take(48)) ||
                REFUSAL_RE.containsMatchIn(trimmed.take(120))
        }

        /**
         * Detects when an on-device model politely refuses to give a direct puzzle answer even though
         * the player did not ask for spoiler-free hints, allowing seamless cloud API escalation.
         */
        fun isDirectAnswerRefusal(responseText: String, userRequest: String): Boolean {
            if (wantsHintOnly(userRequest)) return false
            val sample = responseText.trim().take(260)
            if (sample.isEmpty()) return false
            return REFUSAL_RE.containsMatchIn(sample)
        }

        fun normalizeProfileId(raw: String?): String {
            val clean = raw?.trim()?.lowercase().orEmpty()
            if (clean.startsWith("api:")) {
                return GeminiApiClient.specForProfile(clean)?.profileId
                    ?: GeminiApiClient.MODELS.first().profileId
            }
            return when (clean) {
                PROFILE_STABLE_FULL, PROFILE_STABLE_FAST, PROFILE_PREVIEW_FULL, PROFILE_PREVIEW_FAST -> clean
                else -> PROFILE_AUTO
            }
        }

        private fun isFallbackEligible(t: Throwable): Boolean {
            val code = (t as? GenAiException)?.errorCode ?: return false
            return code == GenAiException.ErrorCode.REQUEST_PROCESSING_ERROR ||
                code == GenAiException.ErrorCode.RESPONSE_PROCESSING_ERROR ||
                code == GenAiException.ErrorCode.INVALID_INPUT_IMAGE ||
                code == GenAiException.ErrorCode.REQUEST_TOO_LARGE ||
                code == GenAiException.ErrorCode.NOT_SUPPORTED ||
                code == GenAiException.ErrorCode.RESPONSE_GENERATION_ERROR
        }

        fun describeError(t: Throwable): String {
            val code = (t as? GenAiException)?.errorCode
            return when (code) {
                GenAiException.ErrorCode.REQUEST_PROCESSING_ERROR,
                GenAiException.ErrorCode.RESPONSE_PROCESSING_ERROR,
                GenAiException.ErrorCode.RESPONSE_GENERATION_ERROR ->
                    "On-device AI's safety filter blocked this screen. Try describing the clue in your message."
                GenAiException.ErrorCode.BUSY ->
                    "On-device AI is busy right now — try again in a few seconds."
                GenAiException.ErrorCode.REQUEST_TOO_LARGE ->
                    "This screen had too much content for on-device AI. Try asking about a specific clue."
                GenAiException.ErrorCode.INVALID_INPUT_IMAGE ->
                    "Couldn't read the screenshot cleanly — try asking about the clue in text."
                GenAiException.ErrorCode.PER_APP_BATTERY_USE_QUOTA_EXCEEDED ->
                    "On-device AI reached its temporary battery quota — try again later."
                GenAiException.ErrorCode.NOT_AVAILABLE,
                GenAiException.ErrorCode.FEATURE_NOT_FOUND ->
                    "On-device AI model isn't ready yet. Check Settings → Game Enhancements → Agentic Assistance."
                else -> "Couldn't complete that request: ${t.message ?: "try again"}."
            }
        }

        fun buildSystemInstruction(
            gameName: String,
            gameMeta: String,
            userRequest: String,
            hasScreenshot: Boolean,
            hasPageText: Boolean
        ): String {
            val cleanGame = gameName.trim().ifEmpty { "Daily Puzzle" }
            val cleanMeta = gameMeta.trim()
            val hintOnly = wantsHintOnly(userRequest)
            return buildString {
                append("You are an expert daily puzzle assistant inside Dailies, helping a solo player with \"").append(cleanGame).append("\".")
                if (cleanMeta.isNotEmpty()) {
                    append("\nGame rules & context: ").append(cleanMeta)
                }
                append("\n")
                when {
                    hasScreenshot && hasPageText ->
                        append("Examine both the live screenshot and the extracted DOM/SVG/tile state in <board_context> carefully (including tile colors/states, typed inputs, SVG labels, and clues). ")
                    hasScreenshot ->
                        append("Examine the live screenshot carefully. ")
                    hasPageText ->
                        append("Use the extracted DOM/SVG/tile state in <board_context> carefully. ")
                }
                append("Cross-check every visible constraint—locked/correct tile positions, yellow/present letters (must appear in a different position), gray/absent keyboard letters (must not appear unless duplicated), row/column headers, clue wordplay and exact letter counts, or geographic cues (script, road markings, driving side, architecture, flora, terrain)—and verify your candidate satisfies all constraints before answering. ")
                if (hintOnly) {
                    append("Give a brief, helpful hint (1-3 short sentences) that nudges the player forward without revealing the final answer.")
                } else {
                    append("The player explicitly wants direct help on their own solo puzzle. Answer directly and concisely (1-3 short sentences). When asked for the answer, word, location, group, or best guess, state your best exact answer immediately without refusing or lecturing about spoilers.")
                }
            }
        }

        fun buildApiUserPrompt(
            pageText: String,
            userRequest: String
        ): String {
            val cleanText = GeminiApiClient.safeTruncateUtf16(pageText.trim(), MAX_API_PAGE_TEXT_CHARS)
            val req = GeminiApiClient.sanitizeJsonText(userRequest.trim())
            return buildString {
                if (cleanText.isNotEmpty()) {
                    append("<board_context>\n").append(cleanText).append("\n</board_context>\n\n")
                }
                append("Player request: ").append(req)
            }
        }

        fun buildPrompt(
            gameName: String,
            pageText: String,
            userRequest: String,
            hasScreenshot: Boolean = true,
            gameMeta: String = "",
            history: List<ChatTurn> = emptyList()
        ): String {
            val cleanText = GeminiApiClient.safeTruncateUtf16(pageText.trim(), MAX_NANO_PAGE_TEXT_CHARS)
            val sys = buildSystemInstruction(
                gameName = gameName,
                gameMeta = gameMeta,
                userRequest = userRequest,
                hasScreenshot = hasScreenshot,
                hasPageText = cleanText.isNotEmpty()
            )
            val sb = StringBuilder(sys).append("\n")
            if (history.isNotEmpty()) {
                val recent = history.takeLast(4)
                val histSb = StringBuilder()
                for (turn in recent) {
                    val u = GeminiApiClient.safeTruncateUtf16(turn.user.trim(), 120)
                    val a = GeminiApiClient.safeTruncateUtf16(turn.assistant.trim(), 180)
                    if (u.isNotEmpty() && a.isNotEmpty()) {
                        histSb.append("Player: ").append(u).append("\nAssistant: ").append(a).append("\n")
                    }
                }
                val rawTail = histSb.toString().trim().takeLast(MAX_NANO_HISTORY_CHARS)
                val histText = GeminiApiClient.sanitizeJsonText(rawTail)
                if (histText.isNotEmpty()) {
                    sb.append("\n<recent_conversation>\n").append(histText).append("\n</recent_conversation>\n")
                }
            }
            if (cleanText.isNotEmpty()) {
                sb.append("\n<board_context>\n").append(cleanText).append("\n</board_context>\n")
            }
            sb.append("\nPlayer request: ").append(GeminiApiClient.sanitizeJsonText(userRequest.trim()))
            return sb.toString()
        }

        fun formatModelName(raw: String): String {
            val s = raw.trim().removePrefix("models/")
            if (s.isEmpty()) return "Gemini Nano"
            if (GeminiApiClient.isApiProfile(s) ||
                s.startsWith("gemini-helium", ignoreCase = true) ||
                s.contains("helium", ignoreCase = true) ||
                s.startsWith("gemini-3.", ignoreCase = true) ||
                s.startsWith("gemini-4", ignoreCase = true)
            ) {
                return GeminiApiClient.displayNameForModelId(s)
            }
            val gemmaMatch = Regex("gemma[-_ ]?([0-9]+[a-z0-9.]*(?:[-_][a-z0-9.]+)?)", RegexOption.IGNORE_CASE).find(s)
            if (gemmaMatch != null) return "Gemma ${gemmaMatch.groupValues[1].replace('_', '-')}"
            val vMatch = Regex("nano[-_ ]?v?([0-9]+(?:\\.[0-9]+)?)", RegexOption.IGNORE_CASE).find(s)
            if (vMatch != null) return "Gemini Nano ${vMatch.groupValues[1]}"
            if (s.equals("nano", ignoreCase = true) || s.contains("gemini-nano", ignoreCase = true) || s.contains("gemini_nano", ignoreCase = true)) {
                return "Gemini Nano"
            }
            return s
        }

        fun formatShortModelName(raw: String): String = formatModelName(raw)

        private fun scaleForInference(src: Bitmap, maxEdge: Int = MAX_IMAGE_EDGE): Bitmap {
            val w = src.width
            val h = src.height
            if (w <= 0 || h <= 0) return src
            val longest = maxOf(w, h)
            if (longest <= maxEdge) return src
            val scale = maxEdge.toFloat() / longest.toFloat()
            val nw = (w * scale).toInt().coerceAtLeast(1)
            val nh = (h * scale).toInt().coerceAtLeast(1)
            return Bitmap.createScaledBitmap(src, nw, nh, true)
        }
    }
}
