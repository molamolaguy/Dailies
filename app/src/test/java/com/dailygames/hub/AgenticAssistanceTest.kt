package com.dailygames.hub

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
    fun normalizeProfileId_migratesRemovedPaidModelsToFreeTierHelium() {
        assertEquals("api:gemini-helium", GeminiNanoHelper.normalizeProfileId("api:gemini-4-neon"))
        assertEquals("api:gemini-helium", GeminiNanoHelper.normalizeProfileId("api:gemini-4-carbon"))
        assertEquals("api:gemini-helium", GeminiNanoHelper.normalizeProfileId("api:unknown-paid-model"))
        assertEquals("api:gemini-helium", GeminiNanoHelper.normalizeProfileId("api:gemini-helium"))
        assertEquals("api:gemini-3.8-flash", GeminiNanoHelper.normalizeProfileId("api:gemini-3.8-flash"))
        assertEquals("api:gemini-4-hydrogen", GeminiNanoHelper.normalizeProfileId("api:gemini-4-hydrogen"))
        assertEquals("api:gemini-3.6-flash", GeminiNanoHelper.normalizeProfileId("api:gemini-3.6-flash"))
        assertEquals("api:gemini-3.5-flash-lite", GeminiNanoHelper.normalizeProfileId("api:gemini-3.5-flash-lite"))
        assertEquals(GeminiNanoHelper.PROFILE_AUTO, GeminiNanoHelper.normalizeProfileId("unknown_profile"))
    }

    @Test
    fun modelsLineup_containsOnlyFreeTierModelsWithHeliumFirst() {
        val ids = GeminiApiClient.MODELS.map { it.profileId }
        assertEquals(
            listOf(
                "api:gemini-helium",
                "api:gemini-3.8-flash",
                "api:gemini-4-hydrogen",
                "api:gemini-3.6-flash",
                "api:gemini-3.5-flash-lite"
            ),
            ids
        )
        assertFalse(ids.any { it.contains("neon") || it.contains("carbon") })
        assertEquals("api:gemini-helium", GeminiApiClient.FALLBACK_PROFILE_ID)
        assertEquals("Helium", GeminiApiClient.shortNameForProfile("api:gemini-helium"))
    }

    @Test
    fun fallbackChainFor_cascadesThroughSmartFreeTierModels() {
        val hydrogen = GeminiApiClient.specForProfile("api:gemini-4-hydrogen")!!
        assertEquals(
            listOf(
                "api:gemini-4-hydrogen",
                "api:gemini-helium",
                "api:gemini-3.8-flash",
                "api:gemini-3.6-flash",
                "api:gemini-3.5-flash-lite"
            ),
            GeminiApiClient.fallbackChainFor(hydrogen).map { it.profileId }
        )

        val helium = GeminiApiClient.specForProfile("api:gemini-helium")!!
        assertEquals(
            listOf(
                "api:gemini-helium",
                "api:gemini-3.8-flash",
                "api:gemini-3.6-flash",
                "api:gemini-3.5-flash-lite"
            ),
            GeminiApiClient.fallbackChainFor(helium).map { it.profileId }
        )

        val flash38 = GeminiApiClient.specForProfile("api:gemini-3.8-flash")!!
        assertEquals(
            listOf("api:gemini-3.8-flash", "api:gemini-3.6-flash", "api:gemini-3.5-flash-lite"),
            GeminiApiClient.fallbackChainFor(flash38).map { it.profileId }
        )

        val flash36 = GeminiApiClient.specForProfile("api:gemini-3.6-flash")!!
        assertEquals(
            listOf("api:gemini-3.6-flash", "api:gemini-3.5-flash-lite"),
            GeminiApiClient.fallbackChainFor(flash36).map { it.profileId }
        )

        val lite = GeminiApiClient.specForProfile("api:gemini-3.5-flash-lite")!!
        assertEquals(
            listOf("api:gemini-3.5-flash-lite"),
            GeminiApiClient.fallbackChainFor(lite).map { it.profileId }
        )
    }

    @Test
    fun chooseThinkingLevel_usesHighForGridsAndFollowUpsMediumBaselineAndLowForHints() {
        // Logic grids, word matrices, and multi-constraint games use HIGH
        assertEquals(
            "HIGH",
            GeminiApiClient.chooseThinkingLevel(
                gameName = "Connections",
                gameMeta = "Group sixteen words into four hidden categories.",
                userRequest = "Solve the remaining words"
            )
        )
        assertEquals(
            "HIGH",
            GeminiApiClient.chooseThinkingLevel(
                gameName = "Nintendoku",
                gameMeta = "3x3 Nintendo grid",
                userRequest = "What fits top-right?"
            )
        )
        // Follow-up turns / corrections escalate to HIGH even on geography games
        assertEquals(
            "HIGH",
            GeminiApiClient.chooseThinkingLevel(
                gameName = "Farflung",
                gameMeta = "Geography game",
                userRequest = "Not Slovenia — check the bollards again",
                hasPriorTurns = true
            )
        )
        // Visual trivia / geography uses MEDIUM baseline so clues are verified
        assertEquals(
            "MEDIUM",
            GeminiApiClient.chooseThinkingLevel(
                gameName = "Farflung",
                gameMeta = "Geography game",
                userRequest = "Where is this?"
            )
        )
        // Quick spoiler-free hint requests stay on LOW even on logic grids or follow-up turns
        assertEquals(
            "LOW",
            GeminiApiClient.chooseThinkingLevel(
                gameName = "Connections",
                gameMeta = "Group sixteen words into four hidden categories.",
                userRequest = "Give me a small hint",
                hasPriorTurns = true
            )
        )
    }

    @Test
    fun thoughtSignature_isExtractedFromSseAndPreservedInMultiTurnContents() {
        val thoughtChunk = """
            {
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
        val parsedThought = GeminiApiClient.parseSseChunk(thoughtChunk, "Gemini Helium (API)")
        assertEquals("", parsedThought.visibleText)
        assertTrue(parsedThought.hasActivity)
        assertEquals("sig_abc_123", parsedThought.thoughtSignature)

        val snakeCaseAnswerChunk = """
            {
              "candidates": [{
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
        val parsedAnswer = GeminiApiClient.parseSseChunk(snakeCaseAnswerChunk, "Gemini Helium (API)")
        assertEquals("Christchurch, New Zealand.", parsedAnswer.visibleText)
        assertEquals("sig_xyz_789", parsedAnswer.thoughtSignature)

        val history = listOf(
            GeminiNanoHelper.ChatTurn(
                user = "Where is this?",
                assistant = "Christchurch, New Zealand.",
                thoughtSignature = "sig_xyz_789",
                modelId = "gemini-helium"
            )
        )
        val currentParts = org.json.JSONArray().put(org.json.JSONObject().put("text", "Are you sure?"))
        val withSigs = GeminiApiClient.buildContentsJson(history, currentParts, includeThoughtSignatures = true)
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
            GeminiApiClient.parseSseChunk(err404, "Gemini Helium (API)")
        } catch (e: GeminiApiClient.RetriableApiException) {
            threwRetriable = true
            assertEquals(404, e.httpCode)
        }
        assertTrue(threwRetriable)
    }
}
