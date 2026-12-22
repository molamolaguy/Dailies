package com.dailygames.hub

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicInteger

class NytGamesSyncTest {

    @Test
    fun matchGameUrl_identifiesAllEightSyncedNytGamesAndRejectsClientOnlyOnes() {
        assertEquals(NytGamesSync.NytGame.WORDLE, NytGamesSync.matchGameUrl("https://www.nytimes.com/games/wordle/index.html"))
        assertEquals(NytGamesSync.NytGame.WORDLE, NytGamesSync.matchGameUrl("nytimes.com/games/wordle"))
        assertEquals(NytGamesSync.NytGame.CONNECTIONS, NytGamesSync.matchGameUrl("https://www.nytimes.com/games/connections"))
        assertEquals(NytGamesSync.NytGame.STRANDS, NytGamesSync.matchGameUrl("https://www.nytimes.com/games/strands/"))
        assertEquals(NytGamesSync.NytGame.MINI, NytGamesSync.matchGameUrl("https://www.nytimes.com/crosswords/game/mini"))
        assertEquals(NytGamesSync.NytGame.MIDI, NytGamesSync.matchGameUrl("https://www.nytimes.com/crosswords/game/midi"))
        assertEquals(NytGamesSync.NytGame.MIDI, NytGamesSync.matchGameUrl("https://www.nytimes.com/crosswords/game/midi/2026/12/10"))
        assertEquals(NytGamesSync.NytGame.CROSSWORD, NytGamesSync.matchGameUrl("https://www.nytimes.com/crosswords/game/daily"))
        assertEquals(NytGamesSync.NytGame.SPELLING_BEE, NytGamesSync.matchGameUrl("https://www.nytimes.com/puzzles/spelling-bee"))
        assertEquals(NytGamesSync.NytGame.SUDOKU, NytGamesSync.matchGameUrl("https://www.nytimes.com/puzzles/sudoku/hard"))

        // Non-synced / client-only NYT games or non-NYT hosts
        assertNull(NytGamesSync.matchGameUrl("https://www.nytimes.com/puzzles/letter-boxed"))
        assertNull(NytGamesSync.matchGameUrl("https://www.nytimes.com/puzzles/tiles"))
        assertNull(NytGamesSync.matchGameUrl("https://evilnytimes.com/games/wordle"))
    }

    @Test
    fun extractNytSCookie_parsesValidTokenAndIgnoresDeletedOrEmpty() {
        assertEquals(
            "abc.123_xyz",
            NytGamesSync.extractNytSCookie("nyt-a=foo; NYT-S=abc.123_xyz; nyt-gdpr=0")
        )
        assertEquals(
            "quoted_tok",
            NytGamesSync.extractNytSCookie("NYT-S=\"quoted_tok\"")
        )
        assertNull(NytGamesSync.extractNytSCookie("nyt-a=foo; NYT-S=; other=1"))
        assertNull(NytGamesSync.extractNytSCookie("NYT-S=deleted"))
        assertNull(NytGamesSync.extractNytSCookie(null))
    }

    @Test
    fun cycleKeyForPrintDate_mapsEveningCrosswordsAcrossDeviceTimezones() {
        // Friday's Mini and Midi (print_date = 2026-12-11) come out Thursday 10 PM ET (cycleKey = 2026-12-10)
        // regardless of whether the device is in Pacific, Eastern, UTC, or Tokyo.
        for (tzId in listOf("America/Los_Angeles", "America/New_York", "UTC", "Asia/Tokyo")) {
            val tz = TimeZone.getTimeZone(tzId)
            assertEquals(
                "Failed in $tzId",
                "2026-12-10",
                NytGamesSync.cycleKeyForPrintDate(
                    NytGamesSync.NytGame.MINI,
                    "2026-12-11",
                    "22:00",
                    "America/New_York",
                    tz
                )
            )
            assertEquals(
                "Failed Midi in $tzId",
                "2026-12-10",
                NytGamesSync.cycleKeyForPrintDate(
                    NytGamesSync.NytGame.MIDI,
                    "2026-12-11",
                    "22:00",
                    "America/New_York",
                    tz
                )
            )
            // Spelling Bee (03:00 America/New_York) keeps print_date = 2026-12-11
            assertEquals(
                "2026-12-11",
                NytGamesSync.cycleKeyForPrintDate(
                    NytGamesSync.NytGame.SPELLING_BEE,
                    "2026-12-11",
                    "03:00",
                    "America/New_York",
                    tz
                )
            )
            // Local-midnight Wordle keeps print_date = 2026-12-11
            assertEquals(
                "2026-12-11",
                NytGamesSync.cycleKeyForPrintDate(
                    NytGamesSync.NytGame.WORDLE,
                    "2026-12-11",
                    "00:00",
                    "local",
                    tz
                )
            )
        }
    }

    @Test
    fun scoreWordleRow_handlesDuplicateLettersAccurately() {
        // Guess "speed" vs solution "crepe":
        // s->⬛, p->🟨 (only one 'p' in crepe), e(idx 2)->🟩, e(idx 3)->🟨 (second 'e' at idx 4), d->⬛
        assertEquals("⬛🟨🟩🟨⬛", NytGamesSync.scoreWordleRow("speed", "crepe"))
        // Guess "llama" vs solution "apple": only one 'l' (idx 0 -> 🟨) and one 'a' (idx 2 -> 🟨), second 'l'/'a' -> ⬛
        assertEquals("🟨⬛🟨⬛⬛", NytGamesSync.scoreWordleRow("llama", "apple"))
        assertEquals("🟩🟩🟩🟩🟩", NytGamesSync.scoreWordleRow("crane", "crane"))
    }

    @Test
    fun parseWordleState_reconstructsWinAndHardModeFailGrids() {
        val meta = JSONObject("""{"id":2104,"solution":"crane","print_date":"2026-12-10","days_since_launch":2000}""")
        val winState = JSONObject(
            """{
                "puzzle_id":"2104",
                "print_date":"2026-12-10",
                "timestamp":1765380000,
                "game_data":{
                    "status":"WIN",
                    "hardMode":true,
                    "boardState":["slate","crane","","","",""]
                }
            }"""
        )
        val win = NytGamesSync.parseWordleState(meta, "2026-12-10", winState)
        assertNotNull(win)
        assertEquals("Completed", win!!.outcome)
        assertEquals("Wordle 2,000 2/6*\n\n⬛⬛🟩⬛🟩\n🟩🟩🟩🟩🟩", win.score)

        val failState = JSONObject(
            """{
                "puzzle_id":"2104",
                "game_data":{
                    "status":"FAIL",
                    "hardMode":false,
                    "boardState":["slate","plumb","vivid","ghost","fjord","nymph"]
                }
            }"""
        )
        val fail = NytGamesSync.parseWordleState(meta, "2026-12-10", failState)
        assertNotNull(fail)
        assertEquals("Failed", fail!!.outcome)
        assertTrue(fail.score.startsWith("Wordle 2,000 X/6\n\n"))

        val inProgress = JSONObject("""{"game_data":{"status":"IN_PROGRESS","boardState":["slate","","","","",""]}}""")
        assertNull(NytGamesSync.parseWordleState(meta, "2026-12-10", inProgress))
    }

    @Test
    fun parseConnectionsState_reconstructsColorRowsForWinsAndFailures() {
        val winState = JSONObject(
            """{
                "game_data":{
                    "puzzleComplete":true,
                    "puzzleWon":true,
                    "mistakes":1,
                    "solvedCategories":[
                        {"level":0,"cards":[0,1,2,3]},
                        {"level":1,"cards":[4,5,6,7]},
                        {"level":2,"cards":[8,9,10,11]},
                        {"level":3,"cards":[12,13,14,15]}
                    ],
                    "guesses":[
                        {"cards":[0,1,2,4]},
                        {"cards":[0,1,2,3]},
                        {"cards":[4,5,6,7]},
                        {"cards":[8,9,10,11]},
                        {"cards":[12,13,14,15]}
                    ]
                }
            }"""
        )
        val win = NytGamesSync.parseConnectionsState("2023-06-12", winState)
        assertNotNull(win)
        assertEquals("Completed", win!!.outcome)
        assertEquals(
            "Connections\nPuzzle #1\n🟨🟨🟨🟩\n🟨🟨🟨🟨\n🟩🟩🟩🟩\n🟦🟦🟦🟦\n🟪🟪🟪🟪",
            win.score
        )

        val failState = JSONObject(
            """{
                "game_data":{
                    "puzzleComplete":true,
                    "puzzleWon":false,
                    "mistakes":4,
                    "solvedCategories":[],
                    "guesses":[{"cards":[0,4,8,12]}]
                }""" + "}"
        )
        val failFallback = NytGamesSync.parseConnectionsState("2023-06-13", failState, null)
        assertNotNull(failFallback)
        assertEquals("Failed", failFallback!!.outcome)
        assertEquals("Connections\nPuzzle #2\nX/4", failFallback.score)
    }

    @Test
    fun parseStrandsCrosswordSpellingBeeAndSudokuStates_produceExpectedScores() {
        val strandsState = JSONObject(
            """{
                "game_data":{
                    "isSolved":true,
                    "history":["HINT","THEME","SPANGRAM","THEME","THEME"]
                }
            }"""
        )
        val strands = NytGamesSync.parseStrandsState("2024-03-04", strandsState, "All aboard")
        assertNotNull(strands)
        assertEquals("Strands #1\n“All aboard”\n💡🔵🟡🔵\n🔵", strands!!.score)

        val miniState = JSONObject("""{"game_data":{"firstSolve":47,"completionFraction":1.0,"star":"Gold"}}""")
        val mini = NytGamesSync.parseCrosswordState(NytGamesSync.NytGame.MINI, "2026-12-10", miniState)
        assertNotNull(mini)
        assertEquals("Mini Crossword (2026-12-10) · 0:47", mini!!.score)
        assertEquals(47_000L, mini.timeMs)

        val midiState = JSONObject("""{"game_data":{"firstSolve":215,"completionFraction":1.0,"star":"Gold"}}""")
        val midi = NytGamesSync.parseCrosswordState(NytGamesSync.NytGame.MIDI, "2026-12-10", midiState)
        assertNotNull(midi)
        assertEquals("midi", midi!!.nytKey)
        assertEquals("The Midi (2026-12-10) · 3:35", midi.score)
        assertEquals(215_000L, midi.timeMs)

        // Spelling Bee: 4-letter "bank" = 1 pt, 6-distinct-letter "banking" = 7 pts (no pangram bonus),
        // 7-distinct-letter pangram "backing" (7 chars + 7 bonus) = 14 pts
        assertEquals(8, NytGamesSync.scoreSpellingBeeWords(listOf("bank", "banking")))
        assertEquals(15, NytGamesSync.scoreSpellingBeeWords(listOf("bank", "backing")))
        val sbState = JSONObject("""{"game_data":{"answers":["bank","backing"],"isRevealed":false}}""")
        // Today's puzzle with maxPoints = 20 -> Genius target = 14 -> 15 >= 14 logs Genius!
        val sbToday = NytGamesSync.parseSpellingBeeState("2026-12-10", sbState, maxPoints = 20, isToday = true)
        assertNotNull(sbToday)
        assertEquals("Spelling Bee (2026-12-10)\nGenius · 15 pts · 2 words", sbToday!!.score)
        // Today's puzzle below Genius threshold (maxPoints = 100 -> Genius = 70) waits until finished
        assertNull(NytGamesSync.parseSpellingBeeState("2026-12-10", sbState, maxPoints = 100, isToday = true))
        // Past finished puzzle logs regardless of rank
        assertNotNull(NytGamesSync.parseSpellingBeeState("2026-12-08", sbState, maxPoints = 100, isToday = false))

        // Sudoku picks highest difficulty solved on that date
        val easy = JSONObject("""{"timestamp":100,"game_data":{"firstSolveTime":95,"completionFraction":1.0}}""")
        val hard = JSONObject("""{"timestamp":200,"game_data":{"firstSolveTime":310,"completionFraction":1.0}}""")
        val sudoku = NytGamesSync.parseSudokuStates("2026-12-10", listOf("Easy" to easy, "Hard" to hard))
        assertNotNull(sudoku)
        assertEquals("NYT Sudoku (2026-12-10) · Hard · 5:10", sudoku!!.score)
        assertEquals(310_000L, sudoku.timeMs)
    }

    @Test
    fun fetchRecentAndHistoricalRecords_chunksArchiveUnder31DaysAndDetectsExpiredAuth() {
        val archiveCalls = AtomicInteger(0)
        val fakeFetcher = NytGamesSync.HttpFetcher { url, headers, _ ->
            assertTrue(headers["User-Agent"]?.contains("Mozilla") == true)
            when {
                url.contains("/svc/games/v1/archive/wordle/") -> {
                    archiveCalls.incrementAndGet()
                    val parts = url.substringAfter("/archive/wordle/").split('/')
                    val span = NytGamesSync.daysBetweenIso(parts[0], parts[1]) + 1
                    assertTrue("Archive span $span must stay <= 31", span <= 31)
                    NytGamesSync.HttpReply(
                        200,
                        """[{"id":901,"solution":"crane","print_date":"${parts[1]}","days_since_launch":1500}]"""
                    )
                }
                url.contains("/svc/games/state/wordleV2/latests") -> {
                    assertEquals("NYT-S=valid_token", headers["Cookie"])
                    NytGamesSync.HttpReply(
                        200,
                        """{"states":[{"puzzle_id":"901","game_data":{"status":"WIN","boardState":["crane","","","","",""]}}]}"""
                    )
                }
                else -> NytGamesSync.HttpReply(404, "{}")
            }
        }

        // 90-day history import must split into multiple <= 28-day archive chunks
        val nowMs = 1765382400000L // 2025-12-10T16:00:00Z
        val hist = NytGamesSync.fetchHistoricalRecords(
            token = "valid_token",
            games = listOf(NytGamesSync.NytGame.WORDLE),
            rangeKey = "90",
            nowMs = nowMs,
            fetcher = fakeFetcher
        )
        assertTrue(hist.ok)
        assertTrue("Expected >= 3 archive chunks for 90 days, got ${archiveCalls.get()}", archiveCalls.get() >= 3)
        assertTrue(hist.records.isNotEmpty())

        // 403 from Moogle marks authExpired = true
        val expiredFetcher = NytGamesSync.HttpFetcher { url, _, _ ->
            if (url.contains("/archive/")) {
                NytGamesSync.HttpReply(200, """[{"id":901,"solution":"crane","print_date":"2025-12-10","days_since_launch":1500}]""")
            } else {
                NytGamesSync.HttpReply(403, """{"error":"unauthorized"}""")
            }
        }
        val recentExpired = NytGamesSync.fetchRecentRecords(
            token = "stale_token",
            games = listOf(NytGamesSync.NytGame.WORDLE),
            nowMs = nowMs,
            perCallDeadlineMs = 2_000L,
            totalDeadlineMs = 5_000L,
            fetcher = expiredFetcher
        )
        assertFalse(recentExpired.ok)
        assertTrue(recentExpired.authExpired)

        // HIDE_GOOGLE_SSO_JS targets Google SSO buttons and credential picker iframes on nytimes.com
        assertTrue(NytGamesSync.HIDE_GOOGLE_SSO_JS.contains("nytimes.com"))
        assertTrue(NytGamesSync.HIDE_GOOGLE_SSO_JS.contains("accounts.google.com"))
        assertTrue(NytGamesSync.HIDE_GOOGLE_SSO_JS.contains("credential_picker_container"))
    }

    @Test
    fun buildLoginThemeScript_appliesBundledFontAndThemeTokensSafely() {
        val amoledRubyPayload = """{
            "light":false,
            "amoled":true,
            "ruby":true,
            "surface":"#000000",
            "containerHigh":"#2E2227",
            "primary":"#E01A41",
            "onPrimary":"#FFFFFF",
            "primaryContainer":"#420B18",
            "tertiary":"#FF758F",
            "outline":"rgba(240, 72, 104, 0.20)"
        }"""
        val amoledRuby = NytGamesSync.buildLoginThemeScript(amoledRubyPayload)
        assertTrue(amoledRuby.contains("GoogleSansFlex.woff2"))
        assertTrue(amoledRuby.contains("#000000"))
        assertTrue(amoledRuby.contains("1.5px"))
        assertTrue(amoledRuby.contains("#E01A41"))
        assertTrue(amoledRuby.contains("#FF758F"))
        assertTrue(amoledRuby.contains("#420B18"))
        assertTrue(amoledRuby.contains("[class*=\\\"FormBox\\\"]"))
        assertTrue(amoledRuby.contains("[class*=\\\"FieldBox\\\"]"))
        assertTrue(amoledRuby.contains("fieldset[type=\\\"hidden\\\"]"))
        assertTrue(amoledRuby.contains("[class*=\\\"HiddenInput\\\"]"))
        assertTrue(amoledRuby.contains("[data-testid$=\\\"-sso-button\\\"] *"))
        assertTrue(amoledRuby.contains("[data-provider=\\\"apple\\\"] svg path"))

        val amoledOcean = NytGamesSync.buildLoginThemeScript(
            """{"light":false,"amoled":true,"primary":"#7EC8FF","onPrimary":"#003354"}"""
        )
        assertTrue(amoledOcean.contains("#7EC8FF"))
        assertTrue(amoledOcean.contains(":not([class*=\\\"HiddenInput\\\"])"))

        val goldAmoled = NytGamesSync.buildLoginThemeScript(
            """{"light":false,"amoled":true,"gold":true,"primary":"#DFB858","primaryContainer":"#3D2E0A","tertiary":"#F0D58C"}"""
        )
        assertTrue(goldAmoled.contains("#F2D57E"))
        assertTrue(goldAmoled.contains("#1F1605"))
        assertTrue(goldAmoled.contains("#F0D58C"))

        val lightIris = NytGamesSync.buildLoginThemeScript("""{"light":true}""")
        assertTrue(lightIris.contains("#FEF7FF"))
        assertTrue(lightIris.contains("#1C1B1F"))

        val untrusted = NytGamesSync.buildLoginThemeScript(
            """{"surface":"red; } body { display:none","light":true}"""
        )
        assertFalse(untrusted.contains("red;"))
        assertTrue(untrusted.contains("#FEF7FF"))

        // Sub-menu, OTP error container, toast portal, and flow_name auto-repair assertions
        assertTrue(amoledRuby.contains(".black-button"))
        assertTrue(amoledRuby.contains("[data-testid=\\\"welcome-back-subheading\\\"]"))
        assertTrue(amoledRuby.contains("[class*=\\\"ErrorContainer\\\"]"))
        assertTrue(amoledRuby.contains("[data-testid=\\\"unified-error\\\"]"))
        assertTrue(amoledRuby.contains("[class*=\\\"ErrorModalBackdrop\\\"]"))
        assertTrue(amoledRuby.contains("[class*=\\\"NoWrap\\\"]"))
        assertTrue(amoledRuby.contains("new-regilite-flow"))
        assertTrue(amoledRuby.contains("forgot-password-verification-code-flow"))
    }

    @Test
    fun cleanWebViewUserAgent_stripsWvAndVersionMarkersWhilePreservingChromeUa() {
        val rawWvUa =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8 Build/UQ1A.240205.004; wv) " +
                "AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/131.0.6778.135 Mobile Safari/537.36"
        val cleaned = NytGamesSync.cleanWebViewUserAgent(rawWvUa)
        assertFalse(cleaned.contains("; wv"))
        assertFalse(cleaned.contains("Version/4.0"))
        assertEquals(
            "Mozilla/5.0 (Linux; Android 14; Pixel 8 Build/UQ1A.240205.004) " +
                "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.6778.135 Mobile Safari/537.36",
            cleaned
        )

        val plainChromeUa =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
        assertEquals(plainChromeUa, NytGamesSync.cleanWebViewUserAgent(plainChromeUa))
        assertTrue(NytGamesSync.cleanWebViewUserAgent(null).contains("Chrome/"))
        assertTrue(NytGamesSync.cleanWebViewUserAgent("   ").contains("Chrome/"))
    }

    @Test
    fun isNytLireHostAndExternalSsoScript_supportLightDarkAndAmoledModesWithoutPollutingAuth0OrApple() {
        assertTrue(NytGamesSync.isNytLireHost("myaccount.nytimes.com"))
        assertTrue(NytGamesSync.isNytLireHost("MYACCOUNT-STG.NYTIMES.COM."))
        assertFalse(NytGamesSync.isNytLireHost("sso.nytimes.com"))
        assertFalse(NytGamesSync.isNytLireHost("www.nytimes.com"))
        assertFalse(NytGamesSync.isNytLireHost("appleid.apple.com"))
        assertFalse(NytGamesSync.isNytLireHost(null))

        assertTrue(NytGamesSync.isNytWorkSsoHost("sso.nytimes.com"))
        assertTrue(NytGamesSync.isNytWorkSsoHost("tenant.sso.nytimes.com."))
        assertFalse(NytGamesSync.isNytWorkSsoHost("myaccount.nytimes.com"))

        // HIDE_GOOGLE_SSO_JS skips sso.nytimes.com so Work/School Google Workspace IdP flows work
        assertTrue(NytGamesSync.HIDE_GOOGLE_SSO_JS.contains("sso.nytimes.com"))

        val lightScript = NytGamesSync.buildLoginThemeScript("""{"light":true}""")
        val darkScript = NytGamesSync.buildLoginThemeScript("""{"light":false,"amoled":false,"surface":"#121118"}""")
        val amoledScript = NytGamesSync.buildLoginThemeScript("""{"light":false,"amoled":true,"surface":"#000000"}""")

        assertTrue(lightScript.contains("var isLight=true;"))
        assertTrue(lightScript.contains("dailies-ext-sso-theme"))
        assertTrue(lightScript.contains("color-scheme:light;background-color:#FFFFFF;"))

        assertTrue(darkScript.contains("var isLight=false;"))
        assertTrue(darkScript.contains("filter:invert(0.928) hue-rotate(180deg)"))
        assertTrue(darkScript.contains("hasNativeDark"))
        assertTrue(darkScript.contains("#121118"))

        assertTrue(amoledScript.contains("var isLight=false;"))
        assertTrue(amoledScript.contains("filter:invert(1) hue-rotate(180deg)"))
        assertTrue(amoledScript.contains(":not([id*=\"logo\" i])"))
    }

    @Test
    fun themePrefsParseColor_preservesTranslucentRgbaAndHex8AlphaForBackButtonBorders() {
        assertEquals(0, ThemePrefs.parseColor("transparent"))
        assertEquals(0, ThemePrefs.parseColor("rgba(0, 0, 0, 0)"))

        val irisOutline = ThemePrefs.parseColor("rgba(211, 188, 255, 0.16)")
        assertNotNull(irisOutline)
        val alpha = (irisOutline!! ushr 24) and 0xFF
        assertEquals(41, alpha)
        assertEquals(211, (irisOutline ushr 16) and 0xFF)
        assertEquals(188, (irisOutline ushr 8) and 0xFF)
        assertEquals(255, irisOutline and 0xFF)

        val slashPct = ThemePrefs.parseColor("rgb(240 72 104 / 20%)")
        assertNotNull(slashPct)
        assertEquals(51, (slashPct!! ushr 24) and 0xFF)

        val opaqueRgb = ThemePrefs.parseColor("rgb(38, 35, 48)")
        assertNotNull(opaqueRgb)
        assertEquals(255, (opaqueRgb!! ushr 24) and 0xFF)

        val hex8 = ThemePrefs.parseColor("#FF008020")
        assertNotNull(hex8)
        assertEquals(0x20, (hex8!! ushr 24) and 0xFF)
        assertEquals(0xFF, (hex8 ushr 16) and 0xFF)
    }

    @Test
    fun isAnyNytGameUrl_matchesSyncedAndUnsyncedNytGamesOnly() {
        assertTrue(NytGamesSync.isAnyNytGameUrl("https://www.nytimes.com/games/wordle/index.html"))
        assertTrue(NytGamesSync.isAnyNytGameUrl("https://www.nytimes.com/games/connections"))
        assertTrue(NytGamesSync.isAnyNytGameUrl("https://www.nytimes.com/games/strands"))
        assertTrue(NytGamesSync.isAnyNytGameUrl("https://www.nytimes.com/crosswords/game/mini"))
        assertTrue(NytGamesSync.isAnyNytGameUrl("https://www.nytimes.com/crosswords/game/midi"))
        assertTrue(NytGamesSync.isAnyNytGameUrl("https://www.nytimes.com/puzzles/spelling-bee"))
        assertTrue(NytGamesSync.isAnyNytGameUrl("https://www.nytimes.com/puzzles/letter-boxed"))
        assertTrue(NytGamesSync.isAnyNytGameUrl("https://www.nytimes.com/puzzles/tiles"))
        assertTrue(NytGamesSync.isAnyNytGameUrl("https://www.nytimes.com/games/pips"))
        assertTrue(NytGamesSync.isAnyNytGameUrl("https://www.nytimes.com/athletic/connections-sports-edition/"))
        assertFalse(NytGamesSync.isAnyNytGameUrl("https://www.nytimes.com/2026/12/13/world/news.html"))
        assertFalse(NytGamesSync.isAnyNytGameUrl("https://globle-game.com/game"))
        assertFalse(NytGamesSync.isAnyNytGameUrl("https://www.minutecryptic.com/"))
        assertFalse(NytGamesSync.isAnyNytGameUrl(""))
    }

    @Test
    fun dailyRefreshProcessor_suppressesNytNotificationsWhenPredicateMatches() {
        val day1Ms = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("UTC")).apply {
            clear()
            set(2026, java.util.Calendar.DECEMBER, 12, 12, 0, 0)
        }.timeInMillis
        val day2Ms = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("UTC")).apply {
            clear()
            set(2026, java.util.Calendar.DECEMBER, 13, 1, 0, 0)
        }.timeInMillis
        val storage = InMemoryGameStorage()
        val repo = GameRepository(storage, clock = { day1Ms }, localTimeZone = java.util.TimeZone.getTimeZone("UTC"))
        val gamesJson = """
            [
              {"id": "nyt-wordle", "name": "Wordle", "url": "https://www.nytimes.com/games/wordle/index.html", "resetTime": "00:00", "resetZone": "utc", "notifyEnabled": true},
              {"id": "globle", "name": "Globle", "url": "https://globle-game.com/game", "resetTime": "00:00", "resetZone": "utc", "notifyEnabled": true}
            ]
        """.trimIndent()
        repo.sync(gamesJson)

        val notified = mutableListOf<String>()
        val started = mutableListOf<String>()
        val dispatcher = object : NotificationDispatcher {
            override fun onCycleStarted(gameId: String) { started += gameId }
            override fun notifyGameRefresh(gameId: String, title: String, body: String) { notified += gameId }
        }
        val processor = DailyRefreshProcessor(
            repository = repo,
            dispatcher = dispatcher,
            localTimeZone = java.util.TimeZone.getTimeZone("UTC"),
            isNotificationSuppressed = { g -> NytGamesSync.isAnyNytGameUrl(g.optString("url")) }
        )
        val count = processor.processRefresh(day2Ms)
        assertEquals(1, count)
        assertEquals(listOf("globle"), notified)
        assertEquals(listOf("nyt-wordle", "globle"), started)
        assertEquals("2026-12-13", repo.lastNotifiedKey("nyt-wordle"))
        assertEquals("2026-12-13", repo.lastNotifiedKey("globle"))
    }

    @Test
    fun streakReminderPlanner_suppressesNytRemindersWhenPredicateMatches() {
        val games = org.json.JSONArray()
            .put(org.json.JSONObject().put("id", "nyt-mini").put("name", "The Mini").put("url", "https://www.nytimes.com/crosswords/game/mini").put("resetTime", "00:00").put("resetZone", "utc").put("streak", 7).put("notifyEnabled", true))
            .put(org.json.JSONObject().put("id", "globle").put("name", "Globle").put("url", "https://globle-game.com/game").put("resetTime", "00:00").put("resetZone", "utc").put("streak", 4).put("notifyEnabled", true))
        val planner = StreakReminderPlanner(
            localTimeZone = java.util.TimeZone.getTimeZone("UTC"),
            isNotificationSuppressed = { g -> NytGamesSync.isAnyNytGameUrl(g.optString("url")) }
        )
        // 2026-12-13T23:30:00Z (30 min before UTC midnight reset)
        val nowMs = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("UTC")).apply {
            clear()
            set(2026, java.util.Calendar.DECEMBER, 13, 23, 30, 0)
        }.timeInMillis
        val due = planner.due(games, nowMs, 60 * 60_000L) { null }
        assertEquals(listOf("globle"), due.map { it.id })
    }

    @Test
    fun spellingBeeActivePrintDate_anchorsTo3AmEasternSoWestCoastEveningGamesStayOpen() {
        // 2026-12-11T06:30:00Z = 01:30 AM EST on Dec 11 (10:30 PM PST on Dec 10): active puzzle is still 2026-12-10.
        val before3AmEt = java.util.Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
            clear()
            set(2026, java.util.Calendar.DECEMBER, 11, 6, 30, 0)
        }.timeInMillis
        assertEquals("2026-12-10", NytGamesSync.spellingBeeActivePrintDate(before3AmEt))

        // 2026-12-11T08:05:00Z = 03:05 AM EST on Dec 11: active puzzle rolls over to 2026-12-11.
        val after3AmEt = java.util.Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
            clear()
            set(2026, java.util.Calendar.DECEMBER, 11, 8, 5, 0)
        }.timeInMillis
        assertEquals("2026-12-11", NytGamesSync.spellingBeeActivePrintDate(after3AmEt))
    }

    @Test
    fun fetchRecentRecords_unauthenticatedEmptyArchiveNeverMasksMoogle403AuthExpiry() {
        // Game 1 (Wordle) gets 403 from Moogle; Game 2 (Connections) gets an empty archive array (never hits Moogle).
        val fetcher = NytGamesSync.HttpFetcher { url, _, _ ->
            when {
                url.contains("/archive/wordle/") ->
                    NytGamesSync.HttpReply(200, """[{"id":901,"solution":"crane","print_date":"2026-12-10","days_since_launch":1800}]""")
                url.contains("/archive/connections/") ->
                    NytGamesSync.HttpReply(200, "[]")
                url.contains("/svc/games/state/wordleV2/latests") ->
                    NytGamesSync.HttpReply(403, """{"error":"forbidden"}""")
                else -> NytGamesSync.HttpReply(404, "{}")
            }
        }
        val nowMs = 1796918400000L
        val outcome = NytGamesSync.fetchRecentRecords(
            token = "expired_token",
            games = listOf(NytGamesSync.NytGame.WORDLE, NytGamesSync.NytGame.CONNECTIONS),
            nowMs = nowMs,
            perCallDeadlineMs = 2_000L,
            totalDeadlineMs = 5_000L,
            fetcher = fetcher
        )
        assertFalse(outcome.ok)
        assertTrue(outcome.authExpired)
    }

    @Test
    fun historicalSudokuDifficulties_andSelectivePendingResultConsumption_preserveData() {
        val easySt = JSONObject("""{"puzzle_id":3001,"timestamp":100,"game_data":{"firstSolveTime":70,"completionFraction":1.0}}""")
        val medSt = JSONObject("""{"puzzle_id":3002,"timestamp":150,"game_data":{"firstSolveTime":160,"completionFraction":1.0}}""")
        val hardSt = JSONObject("""{"puzzle_id":3003,"timestamp":200,"game_data":{"firstSolveTime":420,"completionFraction":1.0}}""")
        val resolved = NytGamesSync.resolveHistoricalSudokuDifficulties(
            listOf("" to easySt, "" to medSt, "" to hardSt),
            listOf("Easy", "Medium", "Hard")
        )
        val rec = NytGamesSync.parseSudokuStates("2026-11-20", resolved)
        assertNotNull(rec)
        assertEquals("NYT Sudoku (2026-11-20) · Hard · 7:00", rec!!.score)

        // Selective pending consumption removes only consumed keys while keeping concurrently-added ones.
        val r1 = NytGamesSync.SyncedRecord("wordle", "2026-12-10", "Completed", "Wordle 1 2/6").toJson()
        val r2 = NytGamesSync.SyncedRecord("mini", "2026-12-11", "Completed", "Mini · 0:42").toJson()
        val existing = org.json.JSONArray().put(r1).put(r2)
        val remaining = NytGamesSync.filterOutConsumedPending(existing, """["wordle|2026-12-10"]""")
        assertEquals(1, remaining.length())
        assertEquals("mini", remaining.getJSONObject(0).getString("nytKey"))

        val alreadyJson = JSONObject(NytGamesSync.SyncOutcome(ok = true, alreadyRunning = true, message = "Sync already running.").toJson())
        assertTrue(alreadyJson.getBoolean("alreadyRunning"))
    }

    @Test
    fun extractWindowGameDataJson_handlesNestedBracesAndScriptCloseInsideStrings() {
        val html = """<script>window.gameData = {"today":{"note":"}</script> and {brace}"},"id":42}; window.other = {"ignore":true};</script>"""
        val raw = NytGamesSync.extractWindowGameDataJson(html)
        assertNotNull(raw)
        val obj = JSONObject(raw!!)
        assertEquals(42, obj.getInt("id"))
        assertEquals("}</script> and {brace}", obj.getJSONObject("today").getString("note"))
        assertNull(NytGamesSync.extractWindowGameDataJson("<script>window.gameData = {\"unclosed\":1</script>"))
    }
}
