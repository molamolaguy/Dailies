package com.dailygames.hub

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SharedLinkParserTest {

    @Test
    fun extractSharedUrl_parsesSharedBrowserLinksAndValidatesIntent() {
        val extracted = SharedLinkParser.extractSharedUrl(
            "android.intent.action.SEND",
            "text/plain",
            "Check out this daily puzzle: https://connections.swellgarfo.com/ play now!"
        )
        assertEquals("https://connections.swellgarfo.com/", extracted)

        val rawDomain = SharedLinkParser.extractSharedUrl("android.intent.action.SEND", "text/plain", "  worldle.teuteuf.fr  ")
        assertEquals("worldle.teuteuf.fr", rawDomain)

        assertNull(SharedLinkParser.extractSharedUrl("android.intent.action.MAIN", "text/plain", "https://example.com"))
        assertNull(SharedLinkParser.extractSharedUrl("android.intent.action.SEND", "image/png", "https://example.com"))
        assertNull(SharedLinkParser.extractSharedUrl("android.intent.action.SEND", "text/plain", "   "))
    }

    @Test
    fun sharedTextForLogging_keepsShortResultsAndTruncatesHugeText() {
        assertEquals("Framed #1234\nhttps://framed.wtf", SharedLinkParser.sharedTextForLogging("  Framed #1234\nhttps://framed.wtf \n"))
        assertEquals("", SharedLinkParser.sharedTextForLogging(null))
        val huge = "Wordle 1234 3/6\n" + "x".repeat(9000)
        val logged = SharedLinkParser.sharedTextForLogging(huge)
        assertEquals(8000, logged.length)
        assertEquals(huge.take(8000), logged)
    }

    @Test
    fun extractSharedUrl_acceptsTextPlainWithMimeParameters() {
        assertEquals(
            "https://wordle.example.com/",
            SharedLinkParser.extractSharedUrl(
                "android.intent.action.SEND",
                "text/plain; charset=utf-8",
                "Play https://wordle.example.com/"
            )
        )
        assertEquals(
            "https://example.com/daily",
            SharedLinkParser.extractSharedUrl(
                "android.intent.action.SEND",
                "TEXT/PLAIN; charset=UTF-8",
                "https://example.com/daily"
            )
        )
    }

    @Test
    fun extractSharedUrl_stripsTrailingSentencePunctuationButKeepsBalancedParensAndBrackets() {
        assertEquals(
            "https://example.com/game",
            SharedLinkParser.extractSharedUrl(
                "android.intent.action.SEND",
                "text/plain",
                "Check (https://example.com/game)."
            )
        )
        assertEquals(
            "https://en.wikipedia.org/wiki/Word_(game)",
            SharedLinkParser.extractSharedUrl(
                "android.intent.action.SEND",
                "text/plain",
                "See https://en.wikipedia.org/wiki/Word_(game)!"
            )
        )
        assertEquals(
            "https://en.wikipedia.org/wiki/Word_(game)",
            SharedLinkParser.extractSharedUrl(
                "android.intent.action.SEND",
                "text/plain",
                "(https://en.wikipedia.org/wiki/Word_(game)),"
            )
        )
        assertEquals(
            "https://example.com/game",
            SharedLinkParser.extractSharedUrl(
                "android.intent.action.SEND",
                "text/plain",
                "Play [https://example.com/game]."
            )
        )
        assertEquals(
            "https://example.com/puzzle?cells=[1,2]",
            SharedLinkParser.extractSharedUrl(
                "android.intent.action.SEND",
                "text/plain",
                "Board [https://example.com/puzzle?cells=[1,2]]!"
            )
        )
    }

    @Test
    fun extractSharedUrl_stripsSmartQuotesAndGuillemets() {
        assertEquals(
            "https://example.com/play",
            SharedLinkParser.extractSharedUrl(
                "android.intent.action.SEND",
                "text/plain",
                "Try \u201Chttps://example.com/play\u201D today!"
            )
        )
        assertEquals(
            "https://example.com/play",
            SharedLinkParser.extractSharedUrl(
                "android.intent.action.SEND",
                "text/plain",
                "Try \u00ABhttps://example.com/play\u00BB"
            )
        )
    }
}

