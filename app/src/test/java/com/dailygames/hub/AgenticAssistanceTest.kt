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
    fun normalizeProfileId_migratesRemovedPaidModelsToFreeTier38Flash() {
        assertEquals("api:gemini-3.8-flash", GeminiNanoHelper.normalizeProfileId("api:gemini-4-neon"))
        assertEquals("api:gemini-3.8-flash", GeminiNanoHelper.normalizeProfileId("api:gemini-4-carbon"))
        assertEquals("api:gemini-3.8-flash", GeminiNanoHelper.normalizeProfileId("api:gemini-3.8-flash"))
        assertEquals("api:gemini-4-hydrogen", GeminiNanoHelper.normalizeProfileId("api:gemini-4-hydrogen"))
        assertEquals("api:gemini-3.6-flash", GeminiNanoHelper.normalizeProfileId("api:gemini-3.6-flash"))
        assertEquals("api:gemini-3.5-flash-lite", GeminiNanoHelper.normalizeProfileId("api:gemini-3.5-flash-lite"))
        assertEquals(GeminiNanoHelper.PROFILE_AUTO, GeminiNanoHelper.normalizeProfileId("unknown_profile"))
    }

    @Test
    fun fallbackChainFor_cascadesThroughSmartFreeTierModels() {
        val hydrogen = GeminiApiClient.specForProfile("api:gemini-4-hydrogen")!!
        assertEquals(
            listOf("api:gemini-4-hydrogen", "api:gemini-3.8-flash", "api:gemini-3.6-flash", "api:gemini-3.5-flash-lite"),
            GeminiApiClient.fallbackChainFor(hydrogen).map { it.profileId }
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
    fun chooseThinkingLevel_usesMediumForMultiConstraintGridsAndLowForFastQueries() {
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
                gameName = "Nintendoku",
                gameMeta = "3x3 Nintendo grid",
                userRequest = "What fits top-right?"
            )
        )
        // Quick hint requests stay on LOW for ~1s speed even on logic grids
        assertEquals(
            "LOW",
            GeminiApiClient.chooseThinkingLevel(
                gameName = "Connections",
                gameMeta = "Group sixteen words into four hidden categories.",
                userRequest = "Give me a small hint"
            )
        )
        // Geography / fast identification stays on LOW
        assertEquals(
            "LOW",
            GeminiApiClient.chooseThinkingLevel(
                gameName = "Farflung",
                gameMeta = "Geography game",
                userRequest = "Where is this?"
            )
        )
    }
}
