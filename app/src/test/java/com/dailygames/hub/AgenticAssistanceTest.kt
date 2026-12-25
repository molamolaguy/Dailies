package com.dailygames.hub

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgenticAssistanceTest {

    @Test
    fun wantsHintOnly_distinguishesSpoilerFreeHintsFromDirectAnswerRequests() {
        assertTrue(GeminiNanoHelper.wantsHintOnly("Give me a hint"))
        assertTrue(GeminiNanoHelper.wantsHintOnly("Can I get a nudge without spoiling?"))
        assertTrue(GeminiNanoHelper.wantsHintOnly("Help me with this word, don't tell me the answer"))

        assertFalse(GeminiNanoHelper.wantsHintOnly("What is the answer for this clue?"))
        assertFalse(GeminiNanoHelper.wantsHintOnly("Where is this location?"))
        assertFalse(GeminiNanoHelper.wantsHintOnly("Just tell me the word"))
        assertFalse(GeminiNanoHelper.wantsHintOnly("What country is this?"))
    }

    @Test
    fun isDirectAnswerRefusal_detectsRefusalsOnlyWhenUserWantedDirectHelp() {
        assertTrue(
            GeminiNanoHelper.isDirectAnswerRefusal(
                "I can't just give you the answer, as that would spoil the puzzle! Try looking at the road signs.",
                "What country is this?"
            )
        )
        assertTrue(
            GeminiNanoHelper.isDirectAnswerRefusal(
                "Instead of giving you the direct answer, here is a clue about the architecture.",
                "Just tell me where this is"
            )
        )
        assertTrue(
            GeminiNanoHelper.isDirectAnswerRefusal(
                "I'm sorry, I cannot provide the final word.",
                "What's the word?"
            )
        )

        // Normal direct answers must never trigger refusal escalation
        assertFalse(
            GeminiNanoHelper.isDirectAnswerRefusal(
                "This panorama is in Ljubljana, Slovenia — look for the green highway signs and Alpine hills.",
                "What country is this?"
            )
        )
        // When the player explicitly asked for a hint without spoilers, refusal detection stays off
        assertFalse(
            GeminiNanoHelper.isDirectAnswerRefusal(
                "Without giving you the answer, pay attention to the Cyrillic script on the shopfront.",
                "Give me a hint without spoiling"
            )
        )
    }

    @Test
    fun buildPrompt_includesCatalogRulesMultiTurnHistoryAndBoardContext() {
        val history = listOf(
            GeminiNanoHelper.ChatTurn("Give me a hint", "Look at the driving side and yellow bollards."),
            GeminiNanoHelper.ChatTurn("Is it Australia?", "Very close — look further southeast across the Tasman Sea.")
        )
        val prompt = GeminiNanoHelper.buildPrompt(
            gameName = "Farflung",
            pageText = "Typed inputs: Wellington\nVisible text: Round 3 / 5",
            userRequest = "What city is it?",
            hasScreenshot = true,
            gameMeta = "Category: Geography & Maps · Rules: Guess the world location from the scene.",
            history = history
        )
        assertTrue(prompt.contains("Game rules & context: Category: Geography & Maps"))
        assertTrue(prompt.contains("<recent_conversation>"))
        assertTrue(prompt.contains("Player: Is it Australia?"))
        assertTrue(prompt.contains("<board_context>"))
        assertTrue(prompt.contains("Typed inputs: Wellington"))
        assertTrue(prompt.contains("state your best exact answer immediately"))
    }

    @Test
    fun normalizeProfileId_migratesHydrogenAndRemovedPaidModelsToFreeTierHelium() {
        assertEquals("api:gemini-helium", GeminiNanoHelper.normalizeProfileId("api:gemini-4-hydrogen"))
        assertEquals("api:gemini-helium", GeminiNanoHelper.normalizeProfileId("api:gemini-hydrogen"))
        assertEquals("api:gemini-helium", GeminiNanoHelper.normalizeProfileId("api:hydrogen"))
        assertEquals("api:gemini-helium", GeminiNanoHelper.normalizeProfileId("api:gemini-4-neon"))
        assertEquals("api:gemini-helium", GeminiNanoHelper.normalizeProfileId("api:gemini-4-carbon"))
        assertEquals("api:gemini-helium", GeminiNanoHelper.normalizeProfileId("api:unknown-paid-model"))
        assertEquals("api:gemini-helium", GeminiNanoHelper.normalizeProfileId("api:gemini-helium"))
        assertEquals("api:gemini-3.8-flash", GeminiNanoHelper.normalizeProfileId("api:gemini-3.8-flash"))
        assertEquals("api:gemini-3.6-flash", GeminiNanoHelper.normalizeProfileId("api:gemini-3.6-flash"))
        assertEquals("api:gemini-3.5-flash-lite", GeminiNanoHelper.normalizeProfileId("api:gemini-3.5-flash-lite"))
        assertEquals(GeminiNanoHelper.PROFILE_AUTO, GeminiNanoHelper.normalizeProfileId("unknown_profile"))
    }

    @Test
    fun modelsLineup_containsOnlyFreeTierModelsWithHeliumFirstAndNoHydrogen() {
        val ids = GeminiApiClient.MODELS.map { it.profileId }
        assertEquals(
            listOf(
                "api:gemini-helium",
                "api:gemini-3.8-flash",
                "api:gemini-3.6-flash",
                "api:gemini-3.5-flash-lite"
            ),
            ids
        )
        assertFalse(ids.any { it.contains("hydrogen") || it.contains("neon") || it.contains("carbon") })
        assertEquals("api:gemini-helium", GeminiApiClient.FALLBACK_PROFILE_ID)
        assertEquals("Helium", GeminiApiClient.shortNameForProfile("api:gemini-helium"))
        assertEquals("Gemini Helium", GeminiApiClient.displayNameForProfile("api:gemini-helium"))
        assertEquals("Gemini Helium", GeminiApiClient.displayNameForProfile("api:gemini-4-hydrogen"))
    }

    @Test
    fun effectiveProfileId_routesAutoDirectlyToHeliumWheneverApiKeyIsSaved() {
        assertEquals("api:gemini-helium", GeminiApiClient.effectiveProfileId("auto", hasApiKey = true))
        assertEquals("auto", GeminiApiClient.effectiveProfileId("auto", hasApiKey = false))
        assertEquals("api:gemini-helium", GeminiApiClient.effectiveProfileId("api:gemini-4-hydrogen", hasApiKey = true))
        assertEquals("stable_full", GeminiApiClient.effectiveProfileId("stable_full", hasApiKey = true))
        assertEquals("api:gemini-3.8-flash", GeminiApiClient.effectiveProfileId("api:gemini-3.8-flash", hasApiKey = true))
    }

    @Test
    fun fallbackChainFor_keepsHeliumPrimaryAndAddsLastResortSeparatePoolEscapeHatches() {
        val helium = GeminiApiClient.specForProfile("api:gemini-helium")!!
        assertEquals(
            listOf("gemini-helium", "gemini-4-hydrogen", "gemini-3.8-flash", "gemini-3.5-flash-lite"),
            GeminiApiClient.fallbackChainFor(helium).map { it.modelId }
        )
        assertEquals("gemini-4-hydrogen", GeminiApiClient.fallbackSpecFor(helium)?.modelId)
        assertEquals("Gemini 4 Hydrogen", GeminiApiClient.displayNameForModelId("models/gemini-4-hydrogen-001"))
        assertEquals("Gemini 4 Hydrogen", GeminiNanoHelper.formatModelName("gemini-4-hydrogen"))

        // Legacy saved Hydrogen profile still normalizes directly to Gemini Helium as primary!
        val migratedHydrogen = GeminiApiClient.specForProfile("api:gemini-4-hydrogen")!!
        assertEquals("api:gemini-helium", migratedHydrogen.profileId)
        assertEquals("gemini-helium", migratedHydrogen.modelId)

        // Non-Helium manual selections fail over upward to Gemini Helium first, then separate brownout pools
        val flash38 = GeminiApiClient.specForProfile("api:gemini-3.8-flash")!!
        assertEquals(
            listOf("gemini-3.8-flash", "gemini-helium", "gemini-4-hydrogen", "gemini-3.5-flash-lite"),
            GeminiApiClient.fallbackChainFor(flash38).map { it.modelId }
        )

        // Strict Helium-only mode remains configurable for isolated tests
        GeminiApiClient.enableCrossModelFallbackForHelium = false
        try {
            assertEquals(listOf("gemini-helium"), GeminiApiClient.fallbackChainFor(helium).map { it.modelId })
            assertEquals(null, GeminiApiClient.fallbackSpecFor(helium))
        } finally {
            GeminiApiClient.resetTestConfig()
        }
    }

    @Test
    fun buildGenerationConfigJson_usesRightSized4kOutputMediaResolutionAndClampsThinkingPerModelFamily() {
        val helium = GeminiApiClient.HELIUM_SPEC
        val heliumHigh = GeminiApiClient.buildGenerationConfigJson(
            helium,
            "HIGH",
            mediaResolution = "MEDIA_RESOLUTION_MEDIUM"
        )
        assertEquals(4_096, heliumHigh.getInt("maxOutputTokens"))
        assertEquals("MEDIA_RESOLUTION_MEDIUM", heliumHigh.getString("mediaResolution"))
        assertEquals("HIGH", heliumHigh.getJSONObject("thinkingConfig").getString("thinkingLevel"))
        assertFalse(heliumHigh.getJSONObject("thinkingConfig").has("includeThoughts"))
        assertFalse(heliumHigh.has("temperature"))

        val heliumWithThoughts = GeminiApiClient.buildGenerationConfigJson(helium, "LOW", includeThoughts = true)
        assertTrue(heliumWithThoughts.getJSONObject("thinkingConfig").getBoolean("includeThoughts"))

        val heliumDefault = GeminiApiClient.buildGenerationConfigJson(helium, null)
        assertEquals(4_096, heliumDefault.getInt("maxOutputTokens"))
        assertFalse(heliumDefault.has("thinkingConfig"))
        assertFalse(heliumDefault.has("temperature"))
        assertFalse(heliumDefault.has("mediaResolution"))

        // Gemini 4 Hydrogen clamps MINIMAL -> LOW (since Gemini 4 supports LOW..XHIGH) and omits temperature
        val hydrogenMinimalClamped = GeminiApiClient.buildGenerationConfigJson(
            GeminiApiClient.HYDROGEN_FALLBACK_SPEC,
            "MINIMAL",
            mediaResolution = "MEDIA_RESOLUTION_LOW"
        )
        assertEquals("LOW", hydrogenMinimalClamped.getJSONObject("thinkingConfig").getString("thinkingLevel"))
        assertEquals("MEDIA_RESOLUTION_LOW", hydrogenMinimalClamped.getString("mediaResolution"))
        assertFalse(hydrogenMinimalClamped.has("temperature"))
        val hydrogenNoThinking = GeminiApiClient.buildGenerationConfigJson(GeminiApiClient.HYDROGEN_FALLBACK_SPEC, null)
        assertFalse(hydrogenNoThinking.has("temperature"))

        // Interactions API image blocks explicitly set 560-token "medium" initially and 280-token "low" on retry
        val medInteractions = GeminiApiClient.buildInteractionsInputJson(emptyList(), "YmFzZTY0", "Where?", "medium")
        assertEquals("medium", medInteractions.getJSONObject(0).getString("resolution"))
        val lowInteractions = GeminiApiClient.buildInteractionsInputJson(emptyList(), "YmFzZTY0", "Where?", "low")
        assertEquals("low", lowInteractions.getJSONObject(0).getString("resolution"))

        val flash = GeminiApiClient.specForProfile("api:gemini-3.8-flash")!!
        val flashNoThinking = GeminiApiClient.buildGenerationConfigJson(flash, null)
        assertEquals(4_096, flashNoThinking.getInt("maxOutputTokens"))
        assertTrue(flashNoThinking.has("temperature"))
        val flashXhighClamped = GeminiApiClient.buildGenerationConfigJson(flash, "XHIGH")
        assertEquals("HIGH", flashXhighClamped.getJSONObject("thinkingConfig").getString("thinkingLevel"))

        assertEquals("MEDIUM", GeminiApiClient.stepDownThinkingLevel("HIGH", isHelium = true))
        assertEquals("LOW", GeminiApiClient.stepDownThinkingLevel("MEDIUM", isHelium = true))
        assertEquals("MINIMAL", GeminiApiClient.stepDownThinkingLevel("LOW", isHelium = true))
        assertEquals(null, GeminiApiClient.stepDownThinkingLevel("MINIMAL", isHelium = true))

        // Transient 503/429/timeout recovery drops immediately to MINIMAL from MEDIUM/LOW for fastest admission
        assertEquals("LOW", GeminiApiClient.stepDownThinkingLevelForTransientRetry("HIGH", isHelium = true))
        assertEquals("MINIMAL", GeminiApiClient.stepDownThinkingLevelForTransientRetry("MEDIUM", isHelium = true))
        assertEquals("MINIMAL", GeminiApiClient.stepDownThinkingLevelForTransientRetry("LOW", isHelium = true))
        assertEquals("MINIMAL", GeminiApiClient.stepDownThinkingLevelForTransientRetry("MINIMAL", isHelium = true))
    }

    @Test
    fun parseRetryDelayMs_honorsExplicitServerHintsAndSpaced503SpikeRidingBackoff() {
        assertEquals(3_000L, GeminiApiClient.parseRetryDelayMs("3", "", 429, 0))
        assertEquals(
            1_500L,
            GeminiApiClient.parseRetryDelayMs(
                null,
                """{"error":{"code":429,"details":[{"retryDelay":"1.5s"}]}}""",
                429,
                0
            )
        )
        assertEquals(0L, GeminiApiClient.parseExplicitServerRetryDelayMs(null, "{}"))
        assertEquals(2_200L, GeminiApiClient.parseRetryDelayMs(null, "{}", 429, 0))
        assertEquals(4_500L, GeminiApiClient.parseRetryDelayMs(null, "{}", 429, 1))
        assertEquals(7_500L, GeminiApiClient.parseRetryDelayMs(null, "{}", 429, 2))
        assertEquals(1_600L, GeminiApiClient.parseRetryDelayMs(null, "{}", 503, 0))
        assertEquals(3_600L, GeminiApiClient.parseRetryDelayMs(null, "{}", 503, 1))
        assertEquals(6_500L, GeminiApiClient.parseRetryDelayMs(null, "{}", 503, 2))
    }

    @Test
    fun chooseThinkingLevel_usesMinimalForHintsMediumForExplicitMultiStepAndLowBaseline() {
        // Explicit multi-step board synthesis requests use MEDIUM (~4.5-6.5s) without slow HIGH/XHIGH stalls
        assertEquals(
            "MEDIUM",
            GeminiApiClient.chooseThinkingLevel(
                gameName = "Connections",
                gameMeta = "Group sixteen words into four hidden categories.",
                userRequest = "Solve the remaining words"
            )
        )
        assertEquals(
            "MEDIUM",
            GeminiApiClient.chooseThinkingLevel(
                gameName = "Crossword",
                gameMeta = "Daily crossword",
                userRequest = "Explain why step by step"
            )
        )
        // Standard puzzle clues, grid cells, and follow-up turns use fast LOW baseline (~2.2-3.5s)
        assertEquals(
            "LOW",
            GeminiApiClient.chooseThinkingLevel(
                gameName = "Nintendoku",
                gameMeta = "3x3 Nintendo grid",
                userRequest = "What fits top-right?"
            )
        )
        assertEquals(
            "LOW",
            GeminiApiClient.chooseThinkingLevel(
                gameName = "Farflung",
                gameMeta = "Geography game",
                userRequest = "Not Slovenia — check the bollards again",
                hasPriorTurns = true
            )
        )
        assertEquals(
            "LOW",
            GeminiApiClient.chooseThinkingLevel(
                gameName = "Farflung",
                gameMeta = "Geography game",
                userRequest = "Where is this?"
            )
        )
        // Quick spoiler-free hint requests use ultra-fast MINIMAL (~1.2-2.0s)
        assertEquals(
            "MINIMAL",
            GeminiApiClient.chooseThinkingLevel(
                gameName = "Connections",
                gameMeta = "Group sixteen words into four hidden categories.",
                userRequest = "Give me a small hint",
                hasPriorTurns = true
            )
        )
    }

    @Test
    fun thoughtSignatureAndModelVersion_areExtractedFromSseAndFormattedToExactModelNames() {
        val thoughtChunk = """
            {
              "modelVersion": "models/gemini-helium-001",
              "candidates": [{
                "content": {
                  "role": "model",
                  "parts": [{
                    "thought": true,
                    "text": "Checking yellow bollards and left-hand driving...",
                    "thoughtSignature": "sig_abc_123"
                  }]
                }
              }]
            }
        """.trimIndent()
        val parsedThought = GeminiApiClient.parseSseChunk(thoughtChunk, "Gemini Helium")
        assertEquals("", parsedThought.visibleText)
        assertTrue(parsedThought.hasActivity)
        assertEquals("sig_abc_123", parsedThought.thoughtSignature)
        assertEquals("gemini-helium-001", parsedThought.modelVersion)
        assertEquals("Gemini Helium", GeminiApiClient.displayNameForModelId(parsedThought.modelVersion))

        val snakeCaseAnswerChunk = """
            {
              "modelVersion": "gemini-helium",
              "candidates": [{
                "finishReason": "STOP",
                "content": {
                  "role": "model",
                  "parts": [{
                    "text": "Christchurch, New Zealand.",
                    "thought_signature": "sig_xyz_789"
                  }]
                }
              }]
            }
        """.trimIndent()
        val parsedAnswer = GeminiApiClient.parseSseChunk(snakeCaseAnswerChunk, "Gemini Helium")
        assertEquals("Christchurch, New Zealand.", parsedAnswer.visibleText)
        assertEquals("sig_xyz_789", parsedAnswer.thoughtSignature)
        assertEquals("gemini-helium", parsedAnswer.modelVersion)
        assertEquals("STOP", parsedAnswer.finishReason)

        assertEquals("Gemini Helium", GeminiNanoHelper.formatModelName("gemini-helium-001"))
        assertEquals("Gemini 3.8 Flash", GeminiNanoHelper.formatModelName("models/gemini-3.8-flash-001"))
        assertEquals("Gemini Nano 3", GeminiNanoHelper.formatModelName("nano-v3-it"))
        assertEquals("Gemma 3n-e2b", GeminiNanoHelper.formatModelName("gemma-3n-e2b"))
        assertEquals("Gemini Nano", GeminiNanoHelper.formatModelName(""))

        val history = listOf(
            GeminiNanoHelper.ChatTurn(
                user = "Where is this?",
                assistant = "Christchurch, New Zealand.",
                thoughtSignature = "sig_xyz_789",
                modelId = "gemini-helium-001",
                modelLabel = "Gemini Helium"
            )
        )
        val currentParts = org.json.JSONArray().put(org.json.JSONObject().put("text", "Are you sure?"))
        val withSigs = GeminiApiClient.buildContentsJson(
            history,
            currentParts,
            includeThoughtSignatures = true,
            targetModelId = "gemini-helium"
        )
        assertEquals(3, withSigs.length())
        val modelPartWithSig = withSigs.getJSONObject(1).getJSONArray("parts").getJSONObject(0)
        assertEquals("Christchurch, New Zealand.", modelPartWithSig.getString("text"))
        assertEquals("sig_xyz_789", modelPartWithSig.getString("thoughtSignature"))

        val stripped = GeminiApiClient.buildContentsJson(history, currentParts, includeThoughtSignatures = false)
        val modelPartStripped = stripped.getJSONObject(1).getJSONArray("parts").getJSONObject(0)
        assertFalse(modelPartStripped.has("thoughtSignature"))
    }

    @Test
    fun parseSseChunk_treats404ErrorAsRetriableForModelFailover() {
        val err404 = """{"error":{"code":404,"message":"Model not found"}}"""
        var threwRetriable = false
        try {
            GeminiApiClient.parseSseChunk(err404, "Gemini Helium")
        } catch (e: GeminiApiClient.RetriableApiException) {
            threwRetriable = true
            assertEquals(404, e.httpCode)
        }
        assertTrue(threwRetriable)
    }

    @Test
    fun onDeviceProfileId_sanitizesCloudIds_andTargetModelIdFiltersThoughtSignatures() {
        val helper = GeminiNanoHelper("api:gemini-helium")
        assertEquals(GeminiNanoHelper.PROFILE_AUTO, helper.onDeviceProfileId("api:gemini-helium"))
        assertEquals(GeminiNanoHelper.PROFILE_AUTO, helper.onDeviceProfileId("api:gemini-4-neon"))

        val history = listOf(
            GeminiNanoHelper.ChatTurn(
                user = "Hint?",
                assistant = "Try north.",
                thoughtSignature = "sig_model_a",
                modelId = "gemini-model-a"
            )
        )
        val current = org.json.JSONArray().put(org.json.JSONObject().put("text", "Next?"))
        val sameModel = GeminiApiClient.buildContentsJson(history, current, includeThoughtSignatures = true, targetModelId = "gemini-model-a")
        assertEquals("sig_model_a", sameModel.getJSONObject(1).getJSONArray("parts").getJSONObject(0).getString("thoughtSignature"))

        val otherModel = GeminiApiClient.buildContentsJson(history, current, includeThoughtSignatures = true, targetModelId = "gemini-model-b")
        assertFalse(otherModel.getJSONObject(1).getJSONArray("parts").getJSONObject(0).has("thoughtSignature"))
    }

    @Test
    fun sanitizeApiKey_and_sanitizeJsonText_preventHeaderCrashesAndUnpairedSurrogate400s() {
        assertEquals(
            "AIzaSyTest1234567890",
            GeminiApiClient.sanitizeApiKey("  \"export GEMINI_API_KEY='AIzaSyTest1234\r\n5678\u200B\uFEFF90'\"  ")
        )
        assertEquals(
            "AIzaSyBearerKey999",
            GeminiApiClient.sanitizeApiKey("Bearer AIzaSyBearerKey999")
        )

        val heliumCfg = GeminiApiClient.buildGenerationConfigJson(GeminiApiClient.HELIUM_SPEC, "LOW")
        assertFalse(heliumCfg.getJSONObject("thinkingConfig").has("includeThoughts"))

        // '🟩' is a 2-char UTF-16 surrogate pair (\uD83D\uDFE9) at indices 3..4; truncating to 4 must not leave lone \uD83D
        val truncated = GeminiApiClient.safeTruncateUtf16("abc🟩def", 4)
        assertEquals("abc", truncated)
        for (ch in truncated) {
            assertFalse(Character.isSurrogate(ch))
        }

        val dirtyBoard = "Row 1\u0000: \uD83D lone-high and \uDFE9 lone-low but keep 🟩🟨!"
        val cleanBoard = GeminiApiClient.sanitizeJsonText(dirtyBoard)
        assertEquals("Row 1:  lone-high and  lone-low but keep 🟩🟨!", cleanBoard)

        // Unspecified enum sentinels must never trigger false safety-block errors
        val unspecChunk = """
            {
              "promptFeedback": {"blockReason": "BLOCK_REASON_UNSPECIFIED"},
              "candidates": [{
                "finishReason": "FINISH_REASON_UNSPECIFIED",
                "content": {"role": "model", "parts": [{"text": "Safe puzzle clue"}]}
              }]
            }
        """.trimIndent()
        val parsed = GeminiApiClient.parseSseChunk(unspecChunk, "Gemini Helium")
        assertEquals("Safe puzzle clue", parsed.visibleText)
        assertEquals("", parsed.finishReason)

        // 12s server retryDelay must be honored (up to 12s cap) instead of firing prematurely
        assertEquals(
            12_000L,
            GeminiApiClient.parseRetryDelayMs(
                null,
                """{"error":{"code":429,"details":[{"retryDelay":"12s"}]}}""",
                429,
                0
            )
        )
        assertTrue(GeminiApiClient.isDailyQuotaExhausted("""{"error":{"message":"Quota exceeded for metric: GenerateRequestsPerDayPerProjectPerModel"}}"""))
        assertFalse(GeminiApiClient.isDailyQuotaExhausted("""{"error":{"message":"Quota exceeded for metric: GenerateContentInputTokensPerModelPerMinute"}}"""))
    }

    @Test
    fun liveHttp_heliumRoutesInteractionsFirstByDefaultWithoutDuplicatingCompletedStepsAndPivotsOn503() = kotlinx.coroutines.runBlocking {
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = java.util.concurrent.Executors.newCachedThreadPool()
        val mode = java.util.concurrent.atomic.AtomicReference("INTERACTIONS_OK")
        val paths = java.util.Collections.synchronizedList(mutableListOf<String>())
        val connectionHeaders = java.util.Collections.synchronizedList(mutableListOf<String>())
        val interactionsRequestRef = java.util.concurrent.atomic.AtomicReference("")
        val fallbackStreamRequestRef = java.util.concurrent.atomic.AtomicReference("")

        server.createContext("/") { ex ->
            val path = ex.requestURI.path
            paths.add(path)
            connectionHeaders.add(ex.requestHeaders.getFirst("Connection").orEmpty())
            val reqBody = ex.requestBody.bufferedReader(Charsets.UTF_8).readText()
            if (path == "/v1beta/interactions") {
                interactionsRequestRef.set(reqBody)
                if (mode.get() == "INTERACTIONS_503") {
                    val err = """{"error":{"code":503,"message":"Interactions shard temporarily busy"}}""".toByteArray(Charsets.UTF_8)
                    ex.responseHeaders.add("Content-Type", "application/json")
                    ex.sendResponseHeaders(503, err.size.toLong())
                    ex.responseBody.use { it.write(err) }
                    return@createContext
                }
                ex.responseHeaders.add("Content-Type", "text/event-stream; charset=utf-8")
                ex.sendResponseHeaders(200, 0)
                ex.responseBody.use { os ->
                    // Include BOTH streamed step.delta chunks AND a populated `interaction.completed` `steps` + `outputs`
                    // summary payload + thought text delta to prove streamed text is NEVER duplicated or leaked!
                    val events = listOf(
                        """event: interaction.created""" + "\n" + """data: {"interaction":{"id":"v1_int_fast","status":"in_progress","object":"interaction","model":"models/gemini-helium-001"},"event_type":"interaction.created"}""",
                        """event: step.start""" + "\n" + """data: {"index":0,"step":{"type":"thought"},"event_type":"step.start"}""",
                        """event: step.delta""" + "\n" + """data: {"index":0,"delta":{"type":"text","text":"INTERNAL_THOUGHT_MUST_NOT_LEAK"},"event_type":"step.delta"}""",
                        """event: step.delta""" + "\n" + """data: {"index":0,"delta":{"type":"thought_signature","signature":"sig_int_primary"},"event_type":"step.delta"}""",
                        """event: step.stop""" + "\n" + """data: {"index":0,"event_type":"step.stop"}""",
                        """event: step.start""" + "\n" + """data: {"index":1,"step":{"type":"model_output"},"event_type":"step.start"}""",
                        """event: step.delta""" + "\n" + """data: {"index":1,"delta":{"type":"text","text":"Fast single "},"event_type":"step.delta"}""",
                        """event: step.delta""" + "\n" + """data: {"index":1,"delta":{"type":"text","text":"answer on Helium!"},"event_type":"step.delta"}""",
                        """event: interaction.completed""" + "\n" + """data: {"interaction":{"id":"v1_int_fast","object":"interaction","status":"completed","model":"models/gemini-helium-001","steps":[{"type":"thought","signature":"sig_int_primary"},{"type":"model_output","content":[{"type":"text","text":"Fast single answer on Helium!"}]}],"outputs":[{"type":"text","text":"Fast single answer on Helium!"}]},"event_type":"interaction.completed"}""",
                        """event: done""" + "\n" + """data: [DONE]"""
                    )
                    for (evt in events) {
                        os.write((evt + "\n\n").toByteArray(Charsets.UTF_8))
                        os.flush()
                    }
                }
            } else {
                fallbackStreamRequestRef.set(reqBody)
                val sse = ("""data: {"modelVersion":"gemini-helium","candidates":[{"finishReason":"STOP","content":{"role":"model","parts":[{"text":"Instant failover to streamGenerateContent!"}]}}]}""" + "\n\n").toByteArray(Charsets.UTF_8)
                ex.responseHeaders.add("Content-Type", "text/event-stream")
                ex.sendResponseHeaders(200, sse.size.toLong())
                ex.responseBody.use { it.write(sse) }
            }
        }
        server.start()
        try {
            GeminiApiClient.apiBaseUrl = "http://127.0.0.1:${server.address.port}/v1beta/models"
            GeminiApiClient.maxRetryDelayCapMs = 20L

            var servedModel = ""
            var servedLabel = ""
            var savedSig = ""
            val history = listOf(GeminiNanoHelper.ChatTurn("First clue?", "Try northern Europe."))
            val chunks = mutableListOf<String>()

            GeminiApiClient.streamHint(
                apiKey = "AIzaSyValidTestKey12345",
                profileId = "auto",
                bitmap = null,
                pageText = "Board: Round 2",
                gameName = "Farflung",
                userRequest = "Which country?",
                history = history,
                onModelUsed = { id, label ->
                    servedModel = id
                    servedLabel = label
                },
                onThoughtSignature = { sig, _ -> savedSig = sig }
            ).collect { chunks.add(it) }

            // 1. Answered on Attempt #1 via /v1beta/interactions with keep-alive, zero duplicate text, zero thought leaks!
            assertEquals("Fast single answer on Helium!", chunks.joinToString(""))
            assertEquals(listOf("/v1beta/interactions"), paths)
            assertEquals("keep-alive", connectionHeaders.first().lowercase())
            assertEquals("gemini-helium-001", servedModel)
            assertEquals("Gemini Helium", servedLabel)
            assertEquals("sig_int_primary", savedSig)

            val intJson = org.json.JSONObject(interactionsRequestRef.get())
            assertEquals("gemini-helium", intJson.getString("model"))
            assertFalse(intJson.getBoolean("store"))
            assertTrue(intJson.getBoolean("stream"))
            val intGenCfg = intJson.getJSONObject("generation_config")
            assertEquals(4_096, intGenCfg.getInt("max_output_tokens"))
            assertEquals("low", intGenCfg.getString("thinking_level"))
            assertEquals("none", intGenCfg.getString("thinking_summaries"))
            // Stateless store=false multi-turn uses a single-turn Content[] array with <recent_conversation>
            val inputArr = intJson.getJSONArray("input")
            assertEquals(1, inputArr.length())
            assertEquals("text", inputArr.getJSONObject(0).getString("type"))
            assertTrue(inputArr.getJSONObject(0).getString("text").contains("<recent_conversation>"))
            assertTrue(inputArr.getJSONObject(0).getString("text").contains("Player: First clue?"))

            // 2. When /v1beta/interactions returns 503, pivots immediately to :streamGenerateContent at MINIMAL thinking!
            paths.clear()
            mode.set("INTERACTIONS_503")
            val retries = mutableListOf<Int>()
            val fallbackOut = StringBuilder()
            GeminiApiClient.streamHint(
                apiKey = "AIzaSyValidTestKey12345",
                profileId = "api:gemini-helium",
                bitmap = null,
                pageText = "Board: Round 2",
                gameName = "Farflung",
                userRequest = "Which country?",
                onRetry = { _, attempt -> retries.add(attempt) }
            ).collect { fallbackOut.append(it) }

            assertEquals("Instant failover to streamGenerateContent!", fallbackOut.toString())
            assertEquals(listOf("/v1beta/interactions", "/v1beta/models/gemini-helium:streamGenerateContent"), paths)
            assertEquals(listOf(1), retries)
            val fbJson = org.json.JSONObject(fallbackStreamRequestRef.get())
            assertEquals("MINIMAL", fbJson.getJSONObject("generationConfig").getJSONObject("thinkingConfig").getString("thinkingLevel"))
        } finally {
            GeminiApiClient.resetTestConfig()
            server.stop(0)
        }
    }

    @Test
    fun liveHttp_heliumStreamsWithThoughtHeartbeatsSurvivesLongThinkingAndReportsExactModel() = kotlinx.coroutines.runBlocking {
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = java.util.concurrent.Executors.newCachedThreadPool()
        val requestedPaths = java.util.Collections.synchronizedList(mutableListOf<String>())
        val capturedHeaders = java.util.concurrent.atomic.AtomicReference<String>("")
        val capturedBody = java.util.concurrent.atomic.AtomicReference<String>("")
        server.createContext("/") { ex ->
            requestedPaths.add(ex.requestURI.toString())
            capturedHeaders.set(ex.requestHeaders.getFirst("x-goog-api-key").orEmpty())
            val reqBody = ex.requestBody.bufferedReader(Charsets.UTF_8).readText()
            capturedBody.set(reqBody)
            ex.responseHeaders.add("Content-Type", "text/event-stream; charset=utf-8")
            ex.sendResponseHeaders(200, 0)
            ex.responseBody.use { os ->
                // Stream 6 thought chunks spaced 200ms apart (total 1,200ms > 750ms Stage-1 and > 850ms single
                // heartbeat window, while each 200ms gap has >4x margin against CI runner GC/R8 pauses).
                for (step in 1..6) {
                    Thread.sleep(200)
                    val thoughtEvt = """data: {"modelVersion":"models/gemini-helium-001","candidates":[{"content":{"role":"model","parts":[{"thought":true,"text":"Checking clue $step..."}]}}]}""" + "\n\n"
                    os.write(thoughtEvt.toByteArray(Charsets.UTF_8))
                    os.flush()
                }
                val part1 = """data: {"modelVersion":"models/gemini-helium-001","candidates":[{"content":{"role":"model","parts":[{"text":"CRANE"}]}}]}""" + "\n\n"
                val part2 = """data: {"modelVersion":"models/gemini-helium-001","candidates":[{"finishReason":"STOP","content":{"role":"model","parts":[{"text":" is optimal.","thoughtSignature":"sig_helium_ok"}]}}]}""" + "\n\n"
                os.write(part1.toByteArray(Charsets.UTF_8))
                os.flush()
                os.write(part2.toByteArray(Charsets.UTF_8))
                os.flush()
            }
        }
        server.start()
        try {
            GeminiApiClient.apiBaseUrl = "http://127.0.0.1:${server.address.port}/v1beta/models"
            GeminiApiClient.preferInteractionsForHelium = false
            GeminiApiClient.heliumStage1ConnectTimeoutMs = 750L
            GeminiApiClient.heliumThoughtHeartbeatTimeoutMs = 850L
            GeminiApiClient.heliumMaxThinkingDurationMs = 5_000L

            var reasoningCalled = false
            var fallbackCalled = false
            var usedModelId = ""
            var usedDisplayName = ""
            var savedSig = ""

            val chunks = mutableListOf<String>()
            GeminiApiClient.streamHint(
                apiKey = "  \"GEMINI_API_KEY=AIzaSyCleanKey12345\n\u200B\"  ",
                profileId = "auto",
                bitmap = null,
                pageText = "Board: 🟩🟨⬛\uD83D",
                gameName = "Connections",
                userRequest = "Solve the remaining words",
                onFallback = { fallbackCalled = true },
                onReasoning = { reasoningCalled = true },
                onThoughtSignature = { sig, _ -> savedSig = sig },
                onModelUsed = { id, name ->
                    usedModelId = id
                    usedDisplayName = name
                }
            ).collect { chunks.add(it) }

            assertEquals("CRANE is optimal.", chunks.joinToString(""))
            assertEquals("AIzaSyCleanKey12345", capturedHeaders.get())
            assertTrue(reasoningCalled)
            assertFalse(fallbackCalled)
            assertEquals("gemini-helium-001", usedModelId)
            assertEquals("Gemini Helium", usedDisplayName)
            assertEquals("sig_helium_ok", savedSig)
            assertEquals(listOf("/v1beta/models/gemini-helium:streamGenerateContent?alt=sse"), requestedPaths)

            val sentJson = org.json.JSONObject(capturedBody.get())
            val genCfg = sentJson.getJSONObject("generationConfig")
            assertEquals(4_096, genCfg.getInt("maxOutputTokens"))
            assertFalse(genCfg.has("temperature"))
            assertEquals("MEDIUM", genCfg.getJSONObject("thinkingConfig").getString("thinkingLevel"))
            assertFalse(genCfg.getJSONObject("thinkingConfig").has("includeThoughts"))
        } finally {
            GeminiApiClient.resetTestConfig()
            server.stop(0)
        }
    }

    @Test
    fun liveHttp_heliumRecoversFromStalledShardAnd429InPlaceWithImmediateSlimmingWithoutFallingBack() = kotlinx.coroutines.runBlocking {
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = java.util.concurrent.Executors.newCachedThreadPool()
        val calls = java.util.concurrent.atomic.AtomicInteger(0)
        val paths = java.util.Collections.synchronizedList(mutableListOf<String>())
        val thinkingLevels = java.util.Collections.synchronizedList(mutableListOf<String>())
        val retryConnections = java.util.Collections.synchronizedList(mutableListOf<String>())

        server.createContext("/") { ex ->
            val n = calls.incrementAndGet()
            paths.add(ex.requestURI.path)
            retryConnections.add(ex.requestHeaders.getFirst("Connection").orEmpty())
            val reqJson = org.json.JSONObject(ex.requestBody.bufferedReader(Charsets.UTF_8).readText())
            val thinkingCfg = reqJson.optJSONObject("generationConfig")?.optJSONObject("thinkingConfig")
            val lvl = thinkingCfg?.optString("thinkingLevel", "NONE") ?: "NONE"
            thinkingLevels.add(lvl)

            when (n) {
                1 -> {
                    // Simulate a completely stalled backend shard (never sends response headers before Stage-1 watchdog)
                    try {
                        Thread.sleep(1_200)
                    } catch (_: InterruptedException) {}
                    runCatching { ex.close() }
                }
                2 -> {
                    val err = """{"error":{"code":429,"message":"Resource exhausted","details":[{"retryDelay":"0.05s"}]}}""".toByteArray(Charsets.UTF_8)
                    ex.responseHeaders.add("Content-Type", "application/json")
                    ex.sendResponseHeaders(429, err.size.toLong())
                    ex.responseBody.use { it.write(err) }
                }
                else -> {
                    val unary = """{"modelVersion":"gemini-helium","candidates":[{"finishReason":"STOP","content":{"role":"model","parts":[{"text":"Solved on Helium after retries!"}]}}]}""".toByteArray(Charsets.UTF_8)
                    ex.responseHeaders.add("Content-Type", "application/json")
                    ex.sendResponseHeaders(200, unary.size.toLong())
                    ex.responseBody.use { it.write(unary) }
                }
            }
        }
        server.start()
        try {
            GeminiApiClient.apiBaseUrl = "http://127.0.0.1:${server.address.port}/v1beta/models"
            GeminiApiClient.preferInteractionsForHelium = false
            GeminiApiClient.heliumStage1ConnectTimeoutMs = 350L
            GeminiApiClient.heliumThoughtHeartbeatTimeoutMs = 700L
            GeminiApiClient.maxRetryDelayCapMs = 60L

            var fallbackTriggered = false
            val retryAttempts = mutableListOf<Int>()
            val out = StringBuilder()
            GeminiApiClient.streamHint(
                apiKey = "AIzaSyValidTestKey12345",
                profileId = "api:gemini-4-hydrogen", // Also verifies legacy Hydrogen maps to Helium and stays on Helium!
                bitmap = null,
                pageText = "Clue: 16 words",
                gameName = "Connections",
                userRequest = "Solve",
                onFallback = { fallbackTriggered = true },
                onRetry = { _, attempt -> retryAttempts.add(attempt) }
            ).collect { out.append(it) }

            assertEquals("Solved on Helium after retries!", out.toString())
            assertFalse(fallbackTriggered)
            assertEquals(listOf(1, 2), retryAttempts)
            // Every single attempt stayed strictly on gemini-helium!
            assertEquals(
                listOf(
                    "/v1beta/models/gemini-helium:streamGenerateContent",
                    "/v1beta/models/gemini-helium:streamGenerateContent",
                    "/v1beta/models/gemini-helium:generateContent"
                ),
                paths
            )
            // Thinking started at LOW, slimmed immediately to MINIMAL on Retry 1 and unary safety net
            assertEquals(listOf("LOW", "MINIMAL", "MINIMAL"), thinkingLevels)
            // Retries forced fresh sockets (`Connection: close`)
            assertTrue(retryConnections.drop(1).all { it.equals("close", ignoreCase = true) })
        } finally {
            GeminiApiClient.resetTestConfig()
            server.stop(0)
        }
    }

    @Test
    fun liveHttp_heliumHeals400SignatureThinkingConfigAndMaxTokensInPlace() = kotlinx.coroutines.runBlocking {
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        val calls = java.util.concurrent.atomic.AtomicInteger(0)
        server.createContext("/") { ex ->
            val n = calls.incrementAndGet()
            val bodyStr = ex.requestBody.bufferedReader(Charsets.UTF_8).readText()
            when (n) {
                1 -> {
                    // Reject stale thoughtSignature with HTTP 400 (and verify includeThoughts is omitted by default)
                    assertTrue(bodyStr.contains("stale_sig_1"))
                    assertFalse(bodyStr.contains("includeThoughts"))
                    val err = """{"error":{"code":400,"message":"Invalid thoughtSignature"}}""".toByteArray(Charsets.UTF_8)
                    ex.sendResponseHeaders(400, err.size.toLong())
                    ex.responseBody.use { it.write(err) }
                }
                2 -> {
                    // Verify signature stripped; now simulate 400 on thinkingConfig
                    assertFalse(bodyStr.contains("stale_sig_1"))
                    assertTrue(bodyStr.contains("thinkingConfig"))
                    val err = """{"error":{"code":400,"message":"Invalid field thinkingConfig"}}""".toByteArray(Charsets.UTF_8)
                    ex.sendResponseHeaders(400, err.size.toLong())
                    ex.responseBody.use { it.write(err) }
                }
                3 -> {
                    // Verify thinkingConfig stripped; now return HTTP 200 with 0 visible text & finishReason=MAX_TOKENS
                    assertFalse(bodyStr.contains("thinkingConfig"))
                    val emptyMax = ("""data: {"modelVersion":"gemini-helium","candidates":[{"finishReason":"MAX_TOKENS","content":{"role":"model","parts":[{"thought":true,"text":"long thought"}]}}]}""" + "\n\n").toByteArray(Charsets.UTF_8)
                    ex.responseHeaders.add("Content-Type", "text/event-stream")
                    ex.sendResponseHeaders(200, emptyMax.size.toLong())
                    ex.responseBody.use { it.write(emptyMax) }
                }
                else -> {
                    val ok = ("""data: {"modelVersion":"gemini-helium","candidates":[{"finishReason":"STOP","content":{"role":"model","parts":[{"text":"Healed 400 + MAX_TOKENS on Helium!"}]}}]}""" + "\n\n").toByteArray(Charsets.UTF_8)
                    ex.responseHeaders.add("Content-Type", "text/event-stream")
                    ex.sendResponseHeaders(200, ok.size.toLong())
                    ex.responseBody.use { it.write(ok) }
                }
            }
        }
        server.start()
        try {
            GeminiApiClient.apiBaseUrl = "http://127.0.0.1:${server.address.port}/v1beta/models"
            GeminiApiClient.preferInteractionsForHelium = false
            val history = listOf(
                GeminiNanoHelper.ChatTurn("Turn 1", "Reply 1", thoughtSignature = "stale_sig_1", modelId = "gemini-helium")
            )
            val out = StringBuilder()
            GeminiApiClient.streamHint(
                apiKey = "AIzaSyValidTestKey12345",
                profileId = "api:gemini-helium",
                bitmap = null,
                pageText = "Clue text",
                gameName = "Sudoku",
                userRequest = "Next cell?",
                history = history
            ).collect { out.append(it) }

            assertEquals("Healed 400 + MAX_TOKENS on Helium!", out.toString())
            assertEquals(4, calls.get())
        } finally {
            GeminiApiClient.resetTestConfig()
            server.stop(0)
        }
    }

    @Test
    fun liveHttp_heliumHandles404OnInteractionsProxyJsonArrayAndFallsBackToUnaryGenerateContent() = kotlinx.coroutines.runBlocking {
        val mode = java.util.concurrent.atomic.AtomicReference("PROXY_ARRAY")
        val paths = java.util.Collections.synchronizedList(mutableListOf<String>())
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            val path = ex.requestURI.path
            paths.add(path)
            ex.requestBody.bufferedReader(Charsets.UTF_8).readText()
            if (path == "/v1beta/interactions") {
                val notFound = """{"error":{"code":404,"message":"Not found"}}""".toByteArray(Charsets.UTF_8)
                ex.sendResponseHeaders(404, notFound.size.toLong())
                ex.responseBody.use { it.write(notFound) }
                return@createContext
            }
            if (mode.get() == "PROXY_ARRAY") {
                // Simulate a proxy that stripped ?alt=sse and returned a JSON array on HTTP 200
                val arr = """[{"modelVersion":"gemini-helium","candidates":[{"content":{"role":"model","parts":[{"text":"Proxy JSON "}]}}]},{"candidates":[{"finishReason":"STOP","content":{"role":"model","parts":[{"text":"array works!"}]}}]}]""".toByteArray(Charsets.UTF_8)
                ex.responseHeaders.add("Content-Type", "application/json")
                ex.sendResponseHeaders(200, arr.size.toLong())
                ex.responseBody.use { it.write(arr) }
            } else {
                // Simulate SSE endpoint completely broken by middlebox (502), while unary :generateContent works!
                if (path.endsWith(":streamGenerateContent")) {
                    val err = """{"error":{"code":502,"message":"Bad Gateway on SSE"}}""".toByteArray(Charsets.UTF_8)
                    ex.sendResponseHeaders(502, err.size.toLong())
                    ex.responseBody.use { it.write(err) }
                } else {
                    val unary = """{"modelVersion":"models/gemini-helium-001","candidates":[{"finishReason":"STOP","content":{"role":"model","parts":[{"text":"Unary Helium safety net works!","thoughtSignature":"sig_unary_ok"}]}}]}""".toByteArray(Charsets.UTF_8)
                    ex.responseHeaders.add("Content-Type", "application/json")
                    ex.sendResponseHeaders(200, unary.size.toLong())
                    ex.responseBody.use { it.write(unary) }
                }
            }
        }
        server.start()
        try {
            GeminiApiClient.apiBaseUrl = "http://127.0.0.1:${server.address.port}/v1beta/models"
            GeminiApiClient.maxRetryDelayCapMs = 20L

            val proxyOut = StringBuilder()
            GeminiApiClient.streamHint(
                apiKey = "AIzaSyValidTestKey12345",
                profileId = "api:gemini-helium",
                bitmap = null,
                pageText = "Clue",
                gameName = "Farflung",
                userRequest = "Where?"
            ).collect { proxyOut.append(it) }
            assertEquals("Proxy JSON array works!", proxyOut.toString())

            // Switch to SSE-broken mode and verify automatic unary :generateContent fallback on Gemini Helium!
            paths.clear()
            mode.set("SSE_BROKEN")
            var unaryModel = ""
            var unarySig = ""
            val unaryOut = StringBuilder()
            GeminiApiClient.streamHint(
                apiKey = "AIzaSyValidTestKey12345",
                profileId = "api:gemini-helium",
                bitmap = null,
                pageText = "Clue",
                gameName = "Farflung",
                userRequest = "Where?",
                onModelUsed = { _, name -> unaryModel = name },
                onThoughtSignature = { sig, _ -> unarySig = sig }
            ).collect { unaryOut.append(it) }

            assertEquals("Unary Helium safety net works!", unaryOut.toString())
            assertEquals("Gemini Helium", unaryModel)
            assertEquals("sig_unary_ok", unarySig)
            assertEquals("/v1beta/models/gemini-helium:generateContent", paths.last())
            assertTrue(paths.drop(1).all { it.startsWith("/v1beta/models/gemini-helium:") })
        } finally {
            GeminiApiClient.resetTestConfig()
            server.stop(0)
        }
    }

    @Test
    fun liveHttp_deadSocketEofFastRetriesOnInteractionsAndTestApiKeyRecoversFromTransient503() = kotlinx.coroutines.runBlocking {
        // 1. Raw ServerSocket that drops the very first TCP connection immediately (EOFException) then serves SSE on #2
        val rawServer = java.net.ServerSocket(0, 8, java.net.InetAddress.getByName("127.0.0.1"))
        val acceptThread = Thread {
            runCatching {
                val first = rawServer.accept()
                first.close() // Immediate EOF!
                val second = rawServer.accept()
                second.use { sock ->
                    val ins = sock.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                    var contentLen = 0
                    while (true) {
                        val line = ins.readLine() ?: break
                        if (line.isEmpty()) break
                        if (line.lowercase().startsWith("content-length:")) {
                            contentLen = line.substringAfter(':').trim().toIntOrNull() ?: 0
                        }
                    }
                    val buf = CharArray(contentLen)
                    var read = 0
                    while (read < contentLen) {
                        val n = ins.read(buf, read, contentLen - read)
                        if (n <= 0) break
                        read += n
                    }
                    val payload = """data: {"event_type":"step.delta","index":0,"delta":{"type":"text","text":"Recovered from dead socket!"}}""" + "\n\n"
                    val payloadBytes = payload.toByteArray(Charsets.UTF_8)
                    val headers = "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nContent-Length: ${payloadBytes.size}\r\nConnection: close\r\n\r\n"
                    val os = sock.getOutputStream()
                    os.write(headers.toByteArray(Charsets.ISO_8859_1))
                    os.write(payloadBytes)
                    os.flush()
                }
            }
        }
        acceptThread.start()

        val keyServer = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        val keyAttempts = java.util.concurrent.atomic.AtomicInteger(0)
        keyServer.createContext("/") { ex ->
            if (keyAttempts.incrementAndGet() == 1) {
                val err = """{"error":{"code":503,"message":"Busy"}}""".toByteArray(Charsets.UTF_8)
                ex.sendResponseHeaders(503, err.size.toLong())
                ex.responseBody.use { it.write(err) }
            } else {
                val ok = """{"name":"models/gemini-helium"}""".toByteArray(Charsets.UTF_8)
                ex.sendResponseHeaders(200, ok.size.toLong())
                ex.responseBody.use { it.write(ok) }
            }
        }
        keyServer.start()

        try {
            GeminiApiClient.apiBaseUrl = "http://127.0.0.1:${rawServer.localPort}/v1beta/models"
            GeminiApiClient.maxRetryDelayCapMs = 30L
            val out = StringBuilder()
            GeminiApiClient.streamHint(
                apiKey = "AIzaSyValidTestKey12345",
                profileId = "api:gemini-helium",
                bitmap = null,
                pageText = "Clue",
                gameName = "Wordle",
                userRequest = "Best guess?"
            ).collect { out.append(it) }
            assertEquals("Recovered from dead socket!", out.toString())

            GeminiApiClient.apiBaseUrl = "http://127.0.0.1:${keyServer.address.port}/v1beta/models"
            val (ok, msg) = GeminiApiClient.testApiKey("  \"AIzaSyValidTestKey12345\n\" ", "auto")
            assertTrue(ok)
            assertEquals("API key verified · Gemini Helium ready", msg)
            assertEquals(2, keyAttempts.get())
        } finally {
            GeminiApiClient.resetTestConfig()
            runCatching { rawServer.close() }
            keyServer.stop(0)
            acceptThread.join(1_000L)
        }
    }

    @Test
    fun liveHttp_heliumPivotsToInteractionsFallbackWhenGenerateContentFirstIsConfigured() = kotlinx.coroutines.runBlocking {
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = java.util.concurrent.Executors.newCachedThreadPool()
        val paths = java.util.Collections.synchronizedList(mutableListOf<String>())

        server.createContext("/") { ex ->
            val path = ex.requestURI.path
            paths.add(path)
            ex.requestBody.bufferedReader(Charsets.UTF_8).readText()
            if (path == "/v1beta/interactions") {
                ex.responseHeaders.add("Content-Type", "text/event-stream; charset=utf-8")
                ex.sendResponseHeaders(200, 0)
                ex.responseBody.use { os ->
                    val events = listOf(
                        """event: interaction.created""" + "\n" + """data: {"interaction":{"id":"v1_int_1","status":"in_progress","object":"interaction","model":"gemini-helium"},"event_type":"interaction.created"}""",
                        """event: step.start""" + "\n" + """data: {"index":0,"step":{"type":"thought"},"event_type":"step.start"}""",
                        """event: step.delta""" + "\n" + """data: {"index":0,"delta":{"type":"thought_signature","signature":"sig_interactions_ok"},"event_type":"step.delta"}""",
                        """event: step.stop""" + "\n" + """data: {"index":0,"event_type":"step.stop"}""",
                        """event: step.start""" + "\n" + """data: {"index":1,"step":{"type":"model_output"},"event_type":"step.start"}""",
                        """event: step.delta""" + "\n" + """data: {"index":1,"delta":{"type":"text","text":"Solved via "},"event_type":"step.delta"}""",
                        """event: step.delta""" + "\n" + """data: {"index":1,"delta":{"type":"text","text":"Interactions API on Helium!"},"event_type":"step.delta"}""",
                        """event: interaction.completed""" + "\n" + """data: {"interaction":{"id":"v1_int_1","status":"completed","model":"gemini-helium"},"event_type":"interaction.completed"}""",
                        """event: done""" + "\n" + """data: [DONE]"""
                    )
                    for (evt in events) {
                        os.write((evt + "\n\n").toByteArray(Charsets.UTF_8))
                        os.flush()
                    }
                }
            } else {
                val err = """{"error":{"code":503,"message":"This model is currently experiencing high demand. Please try again later."}}""".toByteArray(Charsets.UTF_8)
                ex.responseHeaders.add("Content-Type", "application/json")
                ex.sendResponseHeaders(503, err.size.toLong())
                ex.responseBody.use { it.write(err) }
            }
        }
        server.start()
        try {
            GeminiApiClient.apiBaseUrl = "http://127.0.0.1:${server.address.port}/v1beta/models"
            GeminiApiClient.preferInteractionsForHelium = false
            GeminiApiClient.maxRetryDelayCapMs = 20L

            var fallbackCalled = false
            var servedModel = ""
            var savedSig = ""
            val out = StringBuilder()

            GeminiApiClient.streamHint(
                apiKey = "AIzaSyValidTestKey12345",
                profileId = "auto",
                bitmap = null,
                pageText = "Board text",
                gameName = "Farflung",
                userRequest = "Where now?",
                onFallback = { fallbackCalled = true },
                onModelUsed = { id, _ -> servedModel = id },
                onThoughtSignature = { sig, _ -> savedSig = sig }
            ).collect { out.append(it) }

            assertEquals("Solved via Interactions API on Helium!", out.toString())
            assertFalse(fallbackCalled)
            assertEquals("gemini-helium", servedModel)
            assertEquals("sig_interactions_ok", savedSig)
            assertEquals("/v1beta/interactions", paths.last())
        } finally {
            GeminiApiClient.resetTestConfig()
            server.stop(0)
        }
    }

    @Test
    fun liveHttp_heliumFailsFastOnDailyQuotaFailsOverAcrossPoolsAndSurfacesExactServerError() = kotlinx.coroutines.runBlocking {
        val mode = java.util.concurrent.atomic.AtomicReference("DAILY_QUOTA_ALL_POOLS")
        val callCount = java.util.concurrent.atomic.AtomicInteger(0)
        val requestedPaths = java.util.Collections.synchronizedList(mutableListOf<String>())
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = java.util.concurrent.Executors.newCachedThreadPool()

        server.createContext("/") { ex ->
            val n = callCount.incrementAndGet()
            val path = ex.requestURI.path
            requestedPaths.add(path)
            ex.requestBody.bufferedReader(Charsets.UTF_8).readText()
            when (mode.get()) {
                "DAILY_QUOTA_ALL_POOLS" -> {
                    val err = """{"error":{"code":429,"message":"Quota exceeded for metric: GenerateRequestsPerDayPerProjectPerModel"}}""".toByteArray(Charsets.UTF_8)
                    ex.sendResponseHeaders(429, err.size.toLong())
                    ex.responseBody.use { it.write(err) }
                }
                "HELIUM_DAILY_QUOTA_HYDROGEN_OK" -> {
                    if (path == "/v1beta/interactions") {
                        val err = """{"error":{"code":429,"message":"Quota exceeded for metric: GenerateRequestsPerDayPerProjectPerModel"}}""".toByteArray(Charsets.UTF_8)
                        ex.sendResponseHeaders(429, err.size.toLong())
                        ex.responseBody.use { it.write(err) }
                    } else {
                        val sse = ("""data: {"modelVersion":"gemini-4-hydrogen","candidates":[{"finishReason":"STOP","content":{"role":"model","parts":[{"text":"Answered on Hydrogen after Helium RPD cap!"}]}}]}""" + "\n\n").toByteArray(Charsets.UTF_8)
                        ex.responseHeaders.add("Content-Type", "text/event-stream")
                        ex.sendResponseHeaders(200, sse.size.toLong())
                        ex.responseBody.use { it.write(sse) }
                    }
                }
                else -> {
                    if (n == 1) {
                        // First attempt (/v1beta/interactions) stalls and triggers watchdog timeout
                        try {
                            Thread.sleep(900)
                        } catch (_: InterruptedException) {}
                        runCatching { ex.close() }
                    } else {
                        // Subsequent calls return concrete 503 high demand from Google
                        val err = """{"error":{"code":503,"message":"This model is currently experiencing high demand."}}""".toByteArray(Charsets.UTF_8)
                        ex.sendResponseHeaders(503, err.size.toLong())
                        ex.responseBody.use { it.write(err) }
                    }
                }
            }
        }
        server.start()
        try {
            GeminiApiClient.apiBaseUrl = "http://127.0.0.1:${server.address.port}/v1beta/models"
            GeminiApiClient.heliumInteractionsConnectTimeoutMs = 250L
            GeminiApiClient.heliumStage1ConnectTimeoutMs = 250L
            GeminiApiClient.maxRetryDelayCapMs = 20L

            // 1. Daily quota exhaustion on Helium fails fast in 1 request per pool (0 internal retries!)
            //    and surfaces Gemini Helium's primary RPD diagnostic if every pool is exhausted.
            var dailyRetries = 0
            var dailyMsg = ""
            try {
                GeminiApiClient.streamHint(
                    apiKey = "AIzaSyValidTestKey12345",
                    profileId = "api:gemini-helium",
                    bitmap = null,
                    pageText = "Clue",
                    gameName = "Wordle",
                    userRequest = "Guess?",
                    onRetry = { _, _ -> dailyRetries++ }
                ).collect {}
            } catch (e: Throwable) {
                dailyMsg = e.message.orEmpty()
            }
            assertEquals(
                listOf(
                    "/v1beta/interactions",
                    "/v1beta/models/gemini-4-hydrogen:streamGenerateContent",
                    "/v1beta/models/gemini-3.8-flash:streamGenerateContent",
                    "/v1beta/models/gemini-3.5-flash-lite:streamGenerateContent"
                ),
                requestedPaths
            )
            assertEquals(0, dailyRetries)
            assertTrue("Expected Gemini Helium RPD diagnostic, got: $dailyMsg", dailyMsg.contains("Gemini Helium daily free-tier request limit reached"))

            // 2. When only Gemini Helium's RPD is exhausted, Hydrogen's separate Free Tier pool answers in 1 hop!
            requestedPaths.clear()
            callCount.set(0)
            mode.set("HELIUM_DAILY_QUOTA_HYDROGEN_OK")
            val rpdFallbackOut = StringBuilder()
            var rpdFallbackModel = ""
            GeminiApiClient.streamHint(
                apiKey = "AIzaSyValidTestKey12345",
                profileId = "auto",
                bitmap = null,
                pageText = "Clue",
                gameName = "Wordle",
                userRequest = "Guess?",
                onModelUsed = { _, label -> rpdFallbackModel = label }
            ).collect { rpdFallbackOut.append(it) }
            assertEquals("Answered on Hydrogen after Helium RPD cap!", rpdFallbackOut.toString())
            assertEquals("Gemini 4 Hydrogen", rpdFallbackModel)
            assertEquals(
                listOf("/v1beta/interactions", "/v1beta/models/gemini-4-hydrogen:streamGenerateContent"),
                requestedPaths
            )

            // 3. Concrete 503 high-demand reason from Helium attempts is preserved instead of Attempt 1's timeout!
            requestedPaths.clear()
            callCount.set(0)
            mode.set("TIMEOUT_THEN_503")
            var highDemandMsg = ""
            try {
                GeminiApiClient.streamHint(
                    apiKey = "AIzaSyValidTestKey12345",
                    profileId = "api:gemini-helium",
                    bitmap = null,
                    pageText = "Clue",
                    gameName = "Wordle",
                    userRequest = "Guess?"
                ).collect {}
            } catch (e: Throwable) {
                highDemandMsg = e.message.orEmpty()
            }
            assertTrue(
                "Expected Gemini Helium high-demand 503 message, got: $highDemandMsg",
                highDemandMsg.contains("Gemini Helium is experiencing high demand on Google's servers (503)")
            )
        } finally {
            GeminiApiClient.resetTestConfig()
            server.stop(0)
        }
    }

    @Test
    fun liveHttp_heliumRidesOut503SpikesSlimsVisionAndFailsOverToSeparatePoolsDuringSustainedBrownout() = kotlinx.coroutines.runBlocking {
        val mode = java.util.concurrent.atomic.AtomicReference("TRANSIENT_2X_503_RECOVER_ON_HELIUM_UNARY")
        val callSequence = java.util.Collections.synchronizedList(mutableListOf<Pair<String, org.json.JSONObject>>())
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = java.util.concurrent.Executors.newCachedThreadPool()

        server.createContext("/") { ex ->
            val path = ex.requestURI.path
            val bodyJson = org.json.JSONObject(ex.requestBody.bufferedReader(Charsets.UTF_8).readText())
            callSequence.add(path to bodyJson)

            val err503 = """{"error":{"code":503,"message":"This model is currently experiencing high demand."}}""".toByteArray(Charsets.UTF_8)
            when (mode.get()) {
                "TRANSIENT_2X_503_RECOVER_ON_HELIUM_UNARY" -> {
                    if (path == "/v1beta/models/gemini-helium:generateContent") {
                        val ok = """{"modelVersion":"models/gemini-helium-001","candidates":[{"finishReason":"STOP","content":{"role":"model","parts":[{"text":"Recovered on Gemini Helium unary!"}]}}]}""".toByteArray(Charsets.UTF_8)
                        ex.responseHeaders.add("Content-Type", "application/json")
                        ex.sendResponseHeaders(200, ok.size.toLong())
                        ex.responseBody.use { it.write(ok) }
                    } else {
                        ex.responseHeaders.add("Content-Type", "application/json")
                        ex.sendResponseHeaders(503, err503.size.toLong())
                        ex.responseBody.use { it.write(err503) }
                    }
                }
                "SUSTAINED_HELIUM_AND_HYDROGEN_503_FLASH_OK" -> {
                    if (path == "/v1beta/models/gemini-3.8-flash:streamGenerateContent") {
                        val sse = ("""data: {"modelVersion":"models/gemini-3.8-flash-001","candidates":[{"finishReason":"STOP","content":{"role":"model","parts":[{"text":"Solved via 3.8 Flash during Helium brownout!"}]}}]}""" + "\n\n").toByteArray(Charsets.UTF_8)
                        ex.responseHeaders.add("Content-Type", "text/event-stream")
                        ex.sendResponseHeaders(200, sse.size.toLong())
                        ex.responseBody.use { it.write(sse) }
                    } else {
                        ex.responseHeaders.add("Content-Type", "application/json")
                        ex.sendResponseHeaders(503, err503.size.toLong())
                        ex.responseBody.use { it.write(err503) }
                    }
                }
                else -> {
                    val sse = ("""event: step.start""" + "\n" +
                        """data: {"index":0,"step":{"type":"model_output"},"event_type":"step.start"}""" + "\n\n" +
                        """event: step.delta""" + "\n" +
                        """data: {"index":0,"delta":{"type":"text","text":"Back on primary Gemini Helium!"},"event_type":"step.delta"}""" + "\n\n").toByteArray(Charsets.UTF_8)
                    ex.responseHeaders.add("Content-Type", "text/event-stream")
                    ex.sendResponseHeaders(200, sse.size.toLong())
                    ex.responseBody.use { it.write(sse) }
                }
            }
        }
        server.start()
        try {
            GeminiApiClient.apiBaseUrl = "http://127.0.0.1:${server.address.port}/v1beta/models"
            GeminiApiClient.maxRetryDelayCapMs = 25L
            GeminiApiClient.testOverrideJpegBase64 = "ZmFrZV9qcGVnX2J5dGVz"

            val richDomBoardText = "Remaining words on board: " +
                "APPLE, BANANA, CHERRY, DATE, ELDERBERRY, FIG, GRAPE, HONEYDEW, " +
                "KIWI, LEMON, MANGO, NECTARINE, ORANGE, PAPAYA, QUINCE, RASPBERRY. " +
                "Solved Group 1 (Yellow): CITRUS FRUITS. Mistakes remaining: 3 of 4."
            assertTrue(richDomBoardText.length >= GeminiApiClient.RICH_BOARD_TEXT_FOR_503_SLIM_CHARS)

            // Scenario A: 2-attempt 503 spike clears on Attempt #3 (unary Gemini Helium) with progressive vision slimming!
            val retriesA = mutableListOf<Int>()
            val fallbacksA = mutableListOf<String>()
            var modelLabelA = ""
            val outA = StringBuilder()
            GeminiApiClient.streamHint(
                apiKey = "AIzaSyValidTestKey12345",
                profileId = "auto",
                bitmap = null,
                pageText = richDomBoardText,
                gameName = "Connections",
                userRequest = "Give me one group",
                onRetry = { _, attempt -> retriesA.add(attempt) },
                onFallback = { spec -> fallbacksA.add(spec.modelId) },
                onModelUsed = { _, label -> modelLabelA = label }
            ).collect { outA.append(it) }

            assertEquals("Recovered on Gemini Helium unary!", outA.toString())
            assertEquals("Gemini Helium", modelLabelA)
            assertEquals(listOf(1, 2), retriesA)
            assertTrue("Should stay 100% on Gemini Helium when unary recovers!", fallbacksA.isEmpty())
            assertEquals(
                listOf(
                    "/v1beta/interactions",
                    "/v1beta/models/gemini-helium:streamGenerateContent",
                    "/v1beta/models/gemini-helium:generateContent"
                ),
                callSequence.map { it.first }
            )
            // Verify progressive vision token slimming across the 3 Helium attempts:
            // Attempt 1 (/v1beta/interactions): image present with `"resolution": "medium"` (560 tokens vs 1,120 default)
            val req1Input = callSequence[0].second.getJSONArray("input")
            assertEquals("image", req1Input.getJSONObject(0).getString("type"))
            assertEquals("medium", req1Input.getJSONObject(0).getString("resolution"))
            // Attempt 2 (:streamGenerateContent): image present with `"mediaResolution": "MEDIA_RESOLUTION_LOW"` (280 tokens) + MINIMAL thinking
            val req2Gen = callSequence[1].second.getJSONObject("generationConfig")
            assertEquals("MEDIA_RESOLUTION_LOW", req2Gen.getString("mediaResolution"))
            assertEquals("MINIMAL", req2Gen.getJSONObject("thinkingConfig").getString("thinkingLevel"))
            val req2Parts = callSequence[1].second.getJSONArray("contents").getJSONObject(0).getJSONArray("parts")
            assertEquals(2, req2Parts.length()) // inline_data + text
            // Attempt 3 (:generateContent): rich DOM board text >= 200 chars -> shed redundant image to 0 vision tokens!
            val req3Gen = callSequence[2].second.getJSONObject("generationConfig")
            assertFalse(req3Gen.has("mediaResolution"))
            val req3Parts = callSequence[2].second.getJSONArray("contents").getJSONObject(0).getJSONArray("parts")
            assertEquals(1, req3Parts.length()) // text-only!
            assertTrue(req3Parts.getJSONObject(0).getString("text").contains("APPLE, BANANA"))

            // Scenario B: Sustained 503 brownout across all 3 Helium attempts AND Hydrogen -> fails over cleanly to 3.8 Flash!
            // Also use short canvas-game text (< 200 chars) to verify visual games KEEP the 280-token image on every attempt!
            callSequence.clear()
            mode.set("SUSTAINED_HELIUM_AND_HYDROGEN_503_FLASH_OK")
            val fallbacksB = mutableListOf<String>()
            var modelLabelB = ""
            val outB = StringBuilder()
            GeminiApiClient.streamHint(
                apiKey = "AIzaSyValidTestKey12345",
                profileId = "auto",
                bitmap = null,
                pageText = "Round 3 / 5", // < 200 chars (visual/canvas panorama game)
                gameName = "Farflung",
                userRequest = "What country is this?",
                onFallback = { spec -> fallbacksB.add(spec.modelId) },
                onModelUsed = { _, label -> modelLabelB = label }
            ).collect { outB.append(it) }

            assertEquals("Solved via 3.8 Flash during Helium brownout!", outB.toString())
            assertEquals("Gemini 3.8 Flash", modelLabelB)
            assertEquals(listOf("gemini-4-hydrogen", "gemini-3.8-flash"), fallbacksB)
            assertEquals(
                listOf(
                    "/v1beta/interactions",
                    "/v1beta/models/gemini-helium:streamGenerateContent",
                    "/v1beta/models/gemini-helium:generateContent",
                    "/v1beta/models/gemini-4-hydrogen:streamGenerateContent",
                    "/v1beta/models/gemini-3.8-flash:streamGenerateContent"
                ),
                callSequence.map { it.first }
            )
            // Visual game (< 200 chars) kept image on Helium unary (#3), Hydrogen (#4, clamped to LOW!), and 3.8 Flash (#5, MINIMAL!)
            val unaryVisualParts = callSequence[2].second.getJSONArray("contents").getJSONObject(0).getJSONArray("parts")
            assertEquals(2, unaryVisualParts.length())
            assertEquals("MEDIA_RESOLUTION_LOW", callSequence[2].second.getJSONObject("generationConfig").getString("mediaResolution"))

            val hydrogenGen = callSequence[3].second.getJSONObject("generationConfig")
            assertEquals("LOW", hydrogenGen.getJSONObject("thinkingConfig").getString("thinkingLevel"))
            assertEquals("MEDIA_RESOLUTION_LOW", hydrogenGen.getString("mediaResolution"))
            assertFalse(hydrogenGen.has("temperature"))

            val flashGen = callSequence[4].second.getJSONObject("generationConfig")
            assertEquals("MINIMAL", flashGen.getJSONObject("thinkingConfig").getString("thinkingLevel"))
            assertEquals("MEDIA_RESOLUTION_LOW", flashGen.getString("mediaResolution"))

            // Scenario C: Next turn starts RIGHT BACK on primary Gemini Helium (/v1beta/interactions)!
            callSequence.clear()
            mode.set("HELIUM_HEALTHY_AGAIN")
            var modelLabelC = ""
            val outC = StringBuilder()
            GeminiApiClient.streamHint(
                apiKey = "AIzaSyValidTestKey12345",
                profileId = "auto",
                bitmap = null,
                pageText = "Round 4 / 5",
                gameName = "Farflung",
                userRequest = "Where now?",
                onModelUsed = { _, label -> modelLabelC = label }
            ).collect { outC.append(it) }
            assertEquals("Back on primary Gemini Helium!", outC.toString())
            assertEquals("Gemini Helium", modelLabelC)
            assertEquals(listOf("/v1beta/interactions"), callSequence.map { it.first })
        } finally {
            GeminiApiClient.resetTestConfig()
            server.stop(0)
        }
    }

    @Test
    fun nanoMayStartAsRefusal_fastUnlocksDirectAnswersAndCatchesRefusalOpenings() {
        // Short partial strings stay conservative until >= 18 chars arrive
        assertTrue(GeminiNanoHelper.mayStartAsRefusal("The answer"))
        // Direct answers (>= 18 chars) immediately clear the prefix guard without waiting 85 chars
        assertFalse(GeminiNanoHelper.mayStartAsRefusal("The answer is **CRANE**."))
        assertFalse(GeminiNanoHelper.mayStartAsRefusal("Ljubljana, Slovenia — look at the signs."))
        assertFalse(GeminiNanoHelper.mayStartAsRefusal("**SPINDLE** fits row 3 across."))
        // Refusal openings remain flagged so they never flash before escalating to Cloud API
        assertTrue(GeminiNanoHelper.mayStartAsRefusal("I can't just give you the exact answer"))
        assertTrue(GeminiNanoHelper.mayStartAsRefusal("I'm sorry, but I cannot spoil"))
        assertTrue(GeminiNanoHelper.mayStartAsRefusal("Instead of giving the solution directly"))
        assertTrue(GeminiNanoHelper.mayStartAsRefusal("As an AI assistant, I should give a hint"))
    }

    @Test
    fun liveHttp_prewarmDebouncesPreEncodedVisualCluePreservesImageOn503AndReasoningMatchesThoughtSteps() = kotlinx.coroutines.runBlocking {
        val getHits = java.util.concurrent.atomic.AtomicInteger(0)
        val postCalls = java.util.Collections.synchronizedList(mutableListOf<Pair<String, JSONObject>>())
        val mode = java.util.concurrent.atomic.AtomicReference("FAST_NO_THOUGHT")
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = java.util.concurrent.Executors.newCachedThreadPool()

        server.createContext("/") { ex ->
            val path = ex.requestURI.path
            if (ex.requestMethod.equals("GET", ignoreCase = true)) {
                getHits.incrementAndGet()
                val ok = """{"name":"models/gemini-helium"}""".toByteArray(Charsets.UTF_8)
                ex.responseHeaders.add("Content-Type", "application/json")
                ex.sendResponseHeaders(200, ok.size.toLong())
                ex.responseBody.use { it.write(ok) }
                return@createContext
            }
            val bodyStr = ex.requestBody.bufferedReader(Charsets.UTF_8).readText()
            postCalls.add(path to JSONObject(bodyStr))
            when (mode.get()) {
                "FAST_NO_THOUGHT" -> {
                    ex.responseHeaders.add("Content-Type", "text/event-stream; charset=utf-8")
                    ex.sendResponseHeaders(200, 0)
                    ex.responseBody.use { os ->
                        val events = listOf(
                            """event: interaction.created""" + "\n" + """data: {"interaction":{"id":"int_fast","status":"in_progress","model":"gemini-helium"},"event_type":"interaction.created"}""",
                            """event: step.start""" + "\n" + """data: {"index":0,"step":{"type":"model_output"},"event_type":"step.start"}""",
                            """event: step.delta""" + "\n" + """data: {"index":0,"delta":{"type":"text","text":"Fast direct answer!"},"event_type":"step.delta"}""",
                            """event: done""" + "\n" + """data: [DONE]"""
                        )
                        for (evt in events) {
                            os.write((evt + "\n\n").toByteArray(Charsets.UTF_8))
                            os.flush()
                        }
                    }
                }
                "VISUAL_503_UNTIL_UNARY" -> {
                    if (path == "/v1beta/models/gemini-helium:generateContent") {
                        val ok = """{"modelVersion":"gemini-helium","candidates":[{"content":{"role":"model","parts":[{"thought":true,"text":"Checking visual clue"},{"text":"Canvas answer: **PARAGUAY**!"}]}}]}""".toByteArray(Charsets.UTF_8)
                        ex.responseHeaders.add("Content-Type", "application/json")
                        ex.sendResponseHeaders(200, ok.size.toLong())
                        ex.responseBody.use { it.write(ok) }
                    } else {
                        val err = """{"error":{"code":503,"message":"High demand"}}""".toByteArray(Charsets.UTF_8)
                        ex.responseHeaders.add("Content-Type", "application/json")
                        ex.sendResponseHeaders(503, err.size.toLong())
                        ex.responseBody.use { it.write(err) }
                    }
                }
            }
        }
        server.start()
        try {
            GeminiApiClient.resetTestConfig()
            GeminiApiClient.apiBaseUrl = "http://127.0.0.1:${server.address.port}/v1beta/models"
            GeminiApiClient.maxRetryDelayCapMs = 15L

            // 1. Pre-warm issues 1 GET and debounces back-to-back calls within the 45s warm TTL
            assertTrue(GeminiApiClient.prewarmConnection("AIzaSyValidTestKey12345", "auto"))
            assertTrue(GeminiApiClient.prewarmConnection("AIzaSyValidTestKey12345", "auto"))
            assertEquals(1, getHits.get())

            // 2. Pre-encoded Base64 is sent directly on Attempt #1, and 0 thought steps does NOT fire onReasoning
            var reasoningCountA = 0
            val outA = StringBuilder()
            GeminiApiClient.streamHint(
                apiKey = "AIzaSyValidTestKey12345",
                profileId = "auto",
                bitmap = null,
                pageText = "Clue row",
                gameName = "Wordle",
                userRequest = "Give me a hint",
                onReasoning = { reasoningCountA++ },
                preEncodedJpegBase64 = "UFJFX0VOQ09ERURfSlBFRw=="
            ).collect { outA.append(it) }
            assertEquals("Fast direct answer!", outA.toString())
            assertEquals(0, reasoningCountA)
            val inputArr = postCalls[0].second.getJSONArray("input")
            assertEquals("UFJFX0VOQ09ERURfSlBFRw==", inputArr.getJSONObject(0).getString("data"))

            // 3. Even when pageText >= 200 chars, "Visual canvas/media clue: present" protects the screenshot
            // on Helium Attempt #3 (:generateContent after two 503s), and thought parts DO fire onReasoning!
            postCalls.clear()
            mode.set("VISUAL_503_UNTIL_UNARY")
            val richVisualDom = "Visual canvas/media clue: present\n" +
                "Guess 1 / 6: Argentina (1,120 km N) · Guess 2 / 6: Bolivia (690 km SE) · " +
                "Visible text: Enter a country or territory name below to guess the silhouette shown on the canvas board!"
            assertTrue(richVisualDom.length >= 200)
            var reasoningCountB = 0
            val outB = StringBuilder()
            GeminiApiClient.streamHint(
                apiKey = "AIzaSyValidTestKey12345",
                profileId = "auto",
                bitmap = null,
                pageText = richVisualDom,
                gameName = "Worldle",
                userRequest = "What country is this?",
                onReasoning = { reasoningCountB++ },
                preEncodedJpegBase64 = "UFJFX0VOQ09ERURfQ0FOVkFT"
            ).collect { outB.append(it) }
            assertEquals("Canvas answer: **PARAGUAY**!", outB.toString())
            assertTrue(reasoningCountB >= 1)
            assertEquals(3, postCalls.size)
            val unaryParts = postCalls[2].second.getJSONArray("contents").getJSONObject(0).getJSONArray("parts")
            assertEquals(2, unaryParts.length())
            assertEquals("UFJFX0VOQ09ERURfQ0FOVkFT", unaryParts.getJSONObject(0).getJSONObject("inlineData").getString("data"))
            assertEquals("MEDIA_RESOLUTION_LOW", postCalls[2].second.getJSONObject("generationConfig").getString("mediaResolution"))
        } finally {
            GeminiApiClient.resetTestConfig()
            server.stop(0)
        }
    }
}
