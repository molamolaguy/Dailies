package com.dailygames.hub

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class CatalogLinkCheckerTest {
    @Test
    fun parseCatalogJsReadsAllBundledPopularGames() {
        val candidates = listOf(
            File("src/main/assets/known-games.js"),
            File("app/src/main/assets/known-games.js")
        )
        val jsFile = candidates.firstOrNull { it.exists() }
            ?: error("Could not locate known-games.js from ${File(".").absolutePath}")
        val entries = CatalogLinkChecker.parseCatalogJs(jsFile.readText(Charsets.UTF_8))
        assertTrue("expected >= 945 catalogue entries, got ${entries.size}", entries.size >= 945)

        val byName = entries.associateBy { it.name }
        assertEquals("nytimes.com/games/wordle", byName.getValue("Wordle").key)
        assertEquals("https://nytimes.com/games/wordle", byName.getValue("Wordle").url)
        assertEquals("globle-game.com", byName.getValue("Globle").key)
        assertEquals("https://globle-game.com/game", byName.getValue("Globle").url)
        assertEquals("fe-guess.com", byName.getValue("FE Guess").key)
        assertEquals("https://fe-guess.com/", byName.getValue("FE Guess").url)
        // `also` aliases must not clobber the entry's own top-level host/path.
        assertEquals("octordle.com", byName.getValue("Octordle").key)
        assertEquals("merriam-webster.com/games/quordle", byName.getValue("Quordle").key)
    }

    @Test
    fun evaluateEntryAdoptsPermanentMovesIgnoresLoginWallsHealsSubpathsAndSkips403() {
        val okHtml = "<html><head><title>Daily Game</title></head><body>Play today's puzzle</body></html>".toByteArray()
        val entry = CatalogLinkChecker.CatalogEntry(
            key = "example.com/games/daily",
            name = "Example Daily",
            host = "example.com",
            path = "/games/daily",
            url = "https://example.com/games/daily"
        )

        // 1) Healthy 200 at bundled URL -> ok.
        val okOut = CatalogLinkChecker.evaluateEntry(entry) { url ->
            SafeHttp.Response(200, url, "text/html", okHtml, emptyMap(), allPermanentRedirects = true)
        }
        assertEquals("ok", okOut.status)
        assertNull(okOut.url)

        // 2) Permanent 301 redirect to a new path on the same site -> moved.
        val permPathMove = CatalogLinkChecker.evaluateEntry(entry) {
            SafeHttp.Response(200, "https://example.com/play/daily", "text/html", okHtml, emptyMap(), allPermanentRedirects = true)
        }
        assertEquals("moved", permPathMove.status)
        assertEquals("https://example.com/play/daily", permPathMove.url)

        // 3) Temporary 302 redirect to a login/paywall page -> ignored (kept as ok, never overwrites URL).
        val loginRedirect = CatalogLinkChecker.evaluateEntry(entry) {
            SafeHttp.Response(
                200,
                "https://www.linkedin.com/uas/login?session_redirect=%2Fgames%2Fqueens",
                "text/html",
                okHtml,
                emptyMap(),
                allPermanentRedirects = false
            )
        }
        assertEquals("ok", loginRedirect.status)
        assertNull(loginRedirect.url)

        // 3b) Temporary 302 cross-site redirect -> kept as ok (only permanent 301/308 moves overwrite URL).
        val tempCrossSite = CatalogLinkChecker.evaluateEntry(entry) {
            SafeHttp.Response(
                200,
                "https://moved-temp.example/games/daily",
                "text/html",
                okHtml,
                emptyMap(),
                allPermanentRedirects = false
            )
        }
        assertEquals("ok", tempCrossSite.status)
        assertNull(tempCrossSite.url)

        // 4) Subpath 404 where bare origin https://example.com/ works -> heals to root URL for single-game hosts.
        val healedToRoot = CatalogLinkChecker.evaluateEntry(entry) { url ->
            if (url.endsWith("/games/daily")) {
                SafeHttp.Response(404, url, "text/html", ByteArray(0))
            } else {
                SafeHttp.Response(200, "https://example.com/", "text/html", okHtml)
            }
        }
        assertEquals("moved", healedToRoot.status)
        assertEquals("https://example.com/", healedToRoot.url)

        // 4b) Multi-game host 404 must NOT heal subpath to portal root -> dead.
        val multiHost404 = CatalogLinkChecker.evaluateEntry(entry, multiGameHosts = setOf("example.com")) { url ->
            if (url.endsWith("/games/daily")) {
                SafeHttp.Response(404, url, "text/html", ByteArray(0))
            } else {
                SafeHttp.Response(200, "https://example.com/", "text/html", okHtml)
            }
        }
        assertEquals("dead", multiHost404.status)

        // 4c) Parked / for-sale page -> dead.
        val parkedHtml = "<html><body><h1>This domain is for sale via SedoParking</h1></body></html>".toByteArray()
        val parked = CatalogLinkChecker.evaluateEntry(entry) { url ->
            SafeHttp.Response(200, url, "text/html", parkedHtml)
        }
        assertEquals("dead", parked.status)

        // 5) Whole site 404 -> dead.
        val deadSite = CatalogLinkChecker.evaluateEntry(entry) { url ->
            SafeHttp.Response(404, url, "text/html", ByteArray(0))
        }
        assertEquals("dead", deadSite.status)

        // 6) Cloudflare 403 wall (e.g. fe-guess.com) -> skip (never flagged dead).
        val walled = CatalogLinkChecker.evaluateEntry(entry) { url ->
            SafeHttp.Response(403, url, "text/html", ByteArray(0))
        }
        assertEquals("skip", walled.status)
    }

    @Test
    fun isDueRunsOnlyOccasionallyEveryFourteenDays() {
        val t0 = 1_800_000_000_000L
        assertTrue(CatalogLinkChecker.isDue(0L, t0))
        assertFalse(CatalogLinkChecker.isDue(t0, t0 + 3L * 24 * 3600_000L))
        assertFalse(CatalogLinkChecker.isDue(t0, t0 + 13L * 24 * 3600_000L))
        assertTrue(CatalogLinkChecker.isDue(t0, t0 + CatalogLinkChecker.INTERVAL_MS))
    }
}
