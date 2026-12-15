package com.dailygames.hub

import android.graphics.Bitmap
import android.os.Build
import androidx.annotation.RequiresApi
import com.google.mlkit.genai.common.DownloadStatus
import com.google.mlkit.genai.common.FeatureStatus
import com.google.mlkit.genai.prompt.Generation
import com.google.mlkit.genai.prompt.GenerationConfig
import com.google.mlkit.genai.prompt.GenerativeModel
import com.google.mlkit.genai.prompt.ImagePart
import com.google.mlkit.genai.prompt.ModelConfig
import com.google.mlkit.genai.prompt.ModelPreference
import com.google.mlkit.genai.prompt.ModelReleaseStage
import com.google.mlkit.genai.prompt.TextPart
import com.google.mlkit.genai.prompt.generateContentRequest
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
class GeminiNanoHelper(private var profileId: String = PROFILE_AUTO) {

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

    private var client: Any? = null
    private var clientProfileId: String? = null

    fun setProfile(newProfileId: String) {
        val normalized = normalizeProfileId(newProfileId)
        if (normalized != profileId) {
            close()
            profileId = normalized
        }
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private fun createClientFor(pid: String): GenerativeModel {
        val norm = normalizeProfileId(pid)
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
        return checkStatusFor(profileId)
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private suspend fun checkStatusFor(pid: String): StatusInfo {
        val useCached = (pid == profileId)
        val m = runCatching { if (useCached) model() else createClientFor(pid) }.getOrNull()
            ?: return StatusInfo(Availability.UNAVAILABLE, "", pid)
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
     * (Stable/Preview × Full/Fast) so the user can choose which on-device model to run.
     */
    suspend fun discoverOnDeviceModels(): List<ModelOption> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return emptyList()
        return discoverOnDeviceModelsApi26()
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private suspend fun discoverOnDeviceModelsApi26(): List<ModelOption> {
        // Probe default Auto client first so AICore warms up cleanly before optional profile probes.
        val defaultAuto = checkStatusFor(PROFILE_AUTO)
        val probes = listOf(
            Triple(PROFILE_STABLE_FULL, "Full (Stable)", "Highest quality on-device model"),
            Triple(PROFILE_STABLE_FAST, "Fast (Stable)", "Lower-latency on-device variant"),
            Triple(PROFILE_PREVIEW_FULL, "Full (Preview)", "AICore developer preview / Gemma build"),
            Triple(PROFILE_PREVIEW_FAST, "Fast (Preview)", "Compact preview on-device build")
        )
        val found = ArrayList<ModelOption>()
        var bestAuto: StatusInfo? = if (defaultAuto.availability != Availability.UNAVAILABLE) defaultAuto else null
        val seenKeys = HashSet<String>()

        for ((id, tierLabel, desc) in probes) {
            val info = checkStatusFor(id)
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
        return result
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

    /**
     * Streams a concise hint for the current puzzle using both the captured WebView [bitmap]
     * (scaled down to keep TPU prefill fast) and visible [pageText] extracted from the DOM.
     */
    fun streamHint(
        bitmap: Bitmap?,
        pageText: String,
        gameName: String,
        userRequest: String
    ): Flow<String> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return flow { emit("On-device Agentic Assistance requires Android 8.0 or newer.") }
        }
        return streamHintApi26(bitmap, pageText, gameName, userRequest)
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private fun streamHintApi26(
        bitmap: Bitmap?,
        pageText: String,
        gameName: String,
        userRequest: String
    ): Flow<String> = flow {
        val m = model()
        val prompt = buildPrompt(gameName, pageText, userRequest)
        val scaled = bitmap?.let { scaleForInference(it) }
        val request = if (scaled != null) {
            generateContentRequest(ImagePart(scaled), TextPart(prompt)) {
                temperature = 0.35f
                topK = 24
                maxOutputTokens = 256
            }
        } else {
            generateContentRequest(TextPart(prompt)) {
                temperature = 0.35f
                topK = 24
                maxOutputTokens = 256
            }
        }
        try {
            m.generateContentStream(request).collect { response ->
                val chunk = response.candidates.firstOrNull()?.text.orEmpty()
                if (chunk.isNotEmpty()) emit(chunk)
            }
        } finally {
            if (scaled != null && scaled !== bitmap && !scaled.isRecycled) {
                scaled.recycle()
            }
        }
    }

    fun close() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching { (client as? GenerativeModel)?.close() }
        }
        client = null
        clientProfileId = null
    }

    companion object {
        const val PROFILE_AUTO = "auto"
        const val PROFILE_STABLE_FULL = "stable_full"
        const val PROFILE_STABLE_FAST = "stable_fast"
        const val PROFILE_PREVIEW_FULL = "preview_full"
        const val PROFILE_PREVIEW_FAST = "preview_fast"

        private const val MAX_IMAGE_EDGE = 1024
        private const val MAX_PAGE_TEXT_CHARS = 1800

        fun normalizeProfileId(raw: String?): String = when (raw?.trim()?.lowercase()) {
            PROFILE_STABLE_FULL, PROFILE_STABLE_FAST, PROFILE_PREVIEW_FULL, PROFILE_PREVIEW_FAST -> raw.trim().lowercase()
            else -> PROFILE_AUTO
        }

        fun buildPrompt(gameName: String, pageText: String, userRequest: String): String {
            val cleanGame = gameName.trim().ifEmpty { "Daily Puzzle" }
            val cleanText = pageText.trim().take(MAX_PAGE_TEXT_CHARS)
            val sb = StringBuilder()
            sb.append("You are an on-device puzzle coach helping the player with \"").append(cleanGame).append("\".\n")
            sb.append("Look carefully at the screenshot and the visible text below. ")
            sb.append("Keep your answer brief (2-4 short sentences), clear, and directly grounded in what is on screen. ")
            sb.append("Do not spoil the final answer unless the player explicitly asks for the answer.\n")
            if (cleanText.isNotEmpty()) {
                sb.append("\nVisible page text:\n").append(cleanText).append('\n')
            }
            sb.append("\nPlayer request: ").append(userRequest.trim())
            return sb.toString()
        }

        fun formatModelName(raw: String): String {
            val s = raw.trim()
            if (s.isEmpty()) return "Gemini Nano"
            val gemmaMatch = Regex("gemma[-_ ]?([0-9]+[a-z0-9.]*)", RegexOption.IGNORE_CASE).find(s)
            if (gemmaMatch != null) return "Gemma ${gemmaMatch.groupValues[1]}"
            val vMatch = Regex("nano[-_ ]?v?(\\d+)", RegexOption.IGNORE_CASE).find(s)
            if (vMatch != null) return "Gemini Nano ${vMatch.groupValues[1]}"
            return s
        }

        fun formatShortModelName(raw: String): String {
            val s = raw.trim()
            if (s.isEmpty()) return "Nano"
            if (s.contains("gemma", ignoreCase = true)) return "Gemma"
            val vMatch = Regex("nano[-_ ]?v?(\\d+)", RegexOption.IGNORE_CASE).find(s)
            if (vMatch != null) return "Nano ${vMatch.groupValues[1]}"
            return s
        }

        private fun scaleForInference(src: Bitmap): Bitmap {
            val w = src.width
            val h = src.height
            if (w <= 0 || h <= 0) return src
            val longest = maxOf(w, h)
            if (longest <= MAX_IMAGE_EDGE) return src
            val scale = MAX_IMAGE_EDGE.toFloat() / longest.toFloat()
            val nw = (w * scale).toInt().coerceAtLeast(1)
            val nh = (h * scale).toInt().coerceAtLeast(1)
            return Bitmap.createScaledBitmap(src, nw, nh, true)
        }
    }
}
