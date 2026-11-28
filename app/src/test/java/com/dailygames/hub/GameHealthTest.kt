package com.dailygames.hub

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 1.8.0: Check links & icons, and the crash log's formatting. */
class GameHealthTest {
    @Test
    fun linkStatuses() {
        val u = "https://www.example.com/game"
        assertEquals("unreachable" to null, GameHealth.classify(u, null, null, false))
        assertEquals("dead", GameHealth.classify(u, 404, u, false).first)
        assertEquals("dead", GameHealth.classify(u, 410, u, false).first)
        assertEquals("error", GameHealth.classify(u, 500, u, false).first)
        assertEquals("blocked", GameHealth.classify(u, 403, u, false).first)
        assertEquals("blocked", GameHealth.classify(u, 200, u, true).first)
        assertEquals("ok", GameHealth.classify(u, 200, u, false).first)
        // www. or a path change on the same site isn't a move.
        assertEquals("ok", GameHealth.classify(u, 200, "https://example.com/play", false).first)
        assertEquals("moved" to "https://newsite.io/game", GameHealth.classify(u, 200, "https://newsite.io/game", false))
    }

    @Test
    fun parseGamesSkipsBadLinks() {
        val games = GameHealth.parseGames("""[{"id":"a","url":"https://a.com/","icon":""},{"id":"b","url":"javascript:alert(1)"},{"id":"c","url":"http://c.org"}]""")
        assertEquals(listOf("a", "c"), games.map { it.id })
        assertTrue(GameHealth.parseGames("not json").isEmpty())
    }

    @Test
    fun onlyBiggerIconsReplace() {
        assertEquals("https://a.com/apple-touch-icon.png", GameHealth.pickBetter(32, listOf("https://a.com/favicon.ico" to 16, "https://a.com/apple-touch-icon.png" to 180)))
        assertNull(GameHealth.pickBetter(192, listOf("https://a.com/apple-touch-icon.png" to 180)))
        assertNull(GameHealth.pickBetter(0, listOf("https://a.com/x.png" to 0)))
        assertEquals("https://a.com/x.png", GameHealth.pickBetter(0, listOf("https://a.com/x.png" to 64)))
    }

    @Test
    fun crashDescriptionHasTypeMessageAndCause() {
        val e = IllegalStateException("outer", RuntimeException("inner"))
        val d = CrashLog.describe(e)
        assertTrue(d.startsWith("java.lang.IllegalStateException: outer"))
        assertTrue(d.contains("Caused by: java.lang.RuntimeException: inner"))
        assertTrue(d.contains("\n    at "))
    }

    @Test
    fun siteOfNormalizesMobilePrefixAndOriginPreservesPort() {
        assertEquals("ok", GameHealth.classify("https://example.com/game", 200, "https://m.example.com/game", false).first)
        assertEquals("https://example.com:8443", GameHealth.originOf("https://example.com:8443/play"))
        assertEquals("https://example.com", GameHealth.originOf("https://example.com:443/play"))
        assertTrue(GameHealth.isGoogleS2Fallback("https://www.google.com/s2/favicons?domain=x.com&sz=128"))
    }

    @Test
    fun iconWidthValidatesSvgContent() {
        assertEquals(512, GameHealth.iconWidth("<svg xmlns='http://www.w3.org/2000/svg'></svg>".toByteArray(), "image/svg+xml"))
        assertEquals(0, GameHealth.iconWidth("<html><body>404</body></html>".toByteArray(), "image/svg+xml"))
        assertEquals(0, GameHealth.iconWidth("<svg><script>alert(1)</script></svg>".toByteArray(), "image/svg+xml"))
    }

    @Test
    fun classifyRenderedRecoversCloudflareBlockedGameAndDetectsMovesOrChallenges() {
        val feUrl = "https://fe-guess.com/"
        val validRendered = org.json.JSONObject()
            .put("title", "FE Guess — Daily Fire Emblem Character")
            .put("url", "https://fe-guess.com/")
            .put("text", "Guess today's Fire Emblem character in 8 tries.")
        assertEquals("ok" to null, GameHealth.classifyRendered(feUrl, validRendered))

        val movedRendered = org.json.JSONObject()
            .put("title", "FE Guess")
            .put("url", "https://feguess.gg/play")
            .put("text", "Guess today's Fire Emblem character in 8 tries.")
        assertEquals("moved" to "https://feguess.gg/play", GameHealth.classifyRendered(feUrl, movedRendered))

        val challengeRendered = org.json.JSONObject()
            .put("title", "Just a moment...")
            .put("url", feUrl)
            .put("text", "Verify you are human by completing the action below.")
        assertNull(GameHealth.classifyRendered(feUrl, challengeRendered))

        val deadRendered = org.json.JSONObject()
            .put("title", "404 Page Not Found")
            .put("url", feUrl)
            .put("text", "Sorry, nothing is here.")
        assertEquals("dead" to null, GameHealth.classifyRendered(feUrl, deadRendered))
    }

    @Test
    fun checkLinksUsesRenderFallbackWhenPlainHttpGets403() {
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/blocked") { ex ->
            val body = "<html><title>Just a moment...</title></html>".toByteArray()
            ex.responseHeaders.add("Server", "cloudflare")
            ex.sendResponseHeaders(403, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.start()
        val prevAllow = SafeHttp.allowPrivateHostsForTests
        SafeHttp.allowPrivateHostsForTests = true
        try {
            val url = "http://127.0.0.1:${server.address.port}/blocked"
            val gamesJson = org.json.JSONArray()
                .put(org.json.JSONObject().put("id", "fe").put("url", url).put("icon", ""))
                .toString()

            // Without fallback: 403 is classified as "blocked".
            val withoutFallback = org.json.JSONArray(GameHealth.checkLinks(gamesJson)).getJSONObject(0)
            assertEquals("blocked", withoutFallback.getString("status"))
            assertEquals(403, withoutFallback.getInt("code"))

            // With PageRenderer fallback: recovers cleanly to "ok" (200).
            val withFallback = org.json.JSONArray(
                GameHealth.checkLinks(gamesJson) {
                    org.json.JSONObject()
                        .put("title", "FE Guess")
                        .put("url", url)
                        .put("text", "Guess the Fire Emblem character in up to 8 guesses.")
                }
            ).getJSONObject(0)
            assertEquals("ok", withFallback.getString("status"))
            assertEquals(200, withFallback.getInt("code"))
        } finally {
            SafeHttp.allowPrivateHostsForTests = prevAllow
            server.stop(0)
        }
    }

    @Test
    fun decodeIconDataUrlValidatesImagesAndRejectsUnsafeSvg() {
        val decoder: (String) -> ByteArray = { s -> java.util.Base64.getDecoder().decode(s) }
        val safeSvg = "<svg xmlns='http://www.w3.org/2000/svg' viewBox='0 0 32 32'></svg>".toByteArray()
        val encodedSafe = java.util.Base64.getEncoder().encodeToString(safeSvg)
        val ok = GameHealth.decodeIconDataUrl("data:image/svg+xml;base64,$encodedSafe", decoder)
        assertEquals("image/svg+xml", ok?.second)

        val badSvg = "<svg><script>evil()</script></svg>".toByteArray()
        val encodedBad = java.util.Base64.getEncoder().encodeToString(badSvg)
        assertNull(GameHealth.decodeIconDataUrl("data:image/svg+xml;base64,$encodedBad", decoder))
    }
}


