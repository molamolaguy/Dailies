package com.dailygames.hub

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Runs on a real Android (emulator in CI): the hub page, its bridge and the Android-only parts. */
@RunWith(AndroidJUnit4::class)
class HubSmokeTest {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()

    private fun findWebView(v: View): WebView? {
        if (v is WebView && v.visibility == View.VISIBLE) return v
        if (v is ViewGroup) for (i in 0 until v.childCount) findWebView(v.getChildAt(i))?.let { return it }
        return null
    }

    private fun ActivityScenario<HubActivity>.js(script: String): String {
        var result: String? = null
        val latch = CountDownLatch(1)
        onActivity { a ->
            val wv = findWebView(a.window.decorView) ?: error("no WebView")
            wv.evaluateJavascript(script) { result = it; latch.countDown() }
        }
        assertTrue("JS timed out: $script", latch.await(10, TimeUnit.SECONDS))
        return result ?: "null"
    }

    private fun ActivityScenario<HubActivity>.waitForJs(script: String, expected: String, timeoutMs: Long = 20_000) {
        val end = System.currentTimeMillis() + timeoutMs
        var last = ""
        while (System.currentTimeMillis() < end) {
            last = js(script)
            if (last == expected) return
            Thread.sleep(250)
        }
        throw AssertionError("$script was $last, expected $expected")
    }

    @Test
    fun hubLoadsAndSyncsGamesToNative() {
        ActivityScenario.launch(HubActivity::class.java).use { s ->
            s.waitForJs("String(typeof HubCore === 'object' && !!document.getElementById('gamesGrid'))", "\"true\"")
            // Add a game through the hub's own state and let it sync over the bridge.
            s.js(
                "state.games.push({id:'smoke',name:'Smoke Test',url:'https://example.com',resetTime:'00:00',resetZone:'utc'," +
                    "status:'ready',streak:0,notifyEnabled:true,dayHistory:{}}); saveState(); flushSyncNativeNow(); 'ok'"
            )
            val end = System.currentTimeMillis() + 10_000
            var found = false
            while (!found && System.currentTimeMillis() < end) {
                found = GameStore.load(ctx).toString().contains("\"smoke\"")
                if (!found) Thread.sleep(200)
            }
            assertTrue("game reached the native store", found)
            // Clean up so other runs start empty.
            s.js("state.games = state.games.filter(g => g.id !== 'smoke'); saveState(); flushSyncNativeNow(); 'ok'")
        }
    }

    @Test
    fun everyDialogUnlocksThePageWhenItCloses() {
        ActivityScenario.launch(HubActivity::class.java).use { s ->
            s.waitForJs("String(typeof HubCore === 'object' && !!document.getElementById('gamesGrid'))", "\"true\"")
            // Each dialog locks scrolling while it's open (html.modal-open) and must unlock it when it
            // closes, by its own button or by Back. The achievement details once stayed locked (1.6.0).
            val ids = s.js("JSON.stringify(MODAL_IDS)")
            for (id in Regex("modal[A-Za-z]+").findAll(ids).map { it.value }.toList()) {
                s.js("openModal('$id'); 'ok'")
                s.waitForJs("String(document.documentElement.classList.contains('modal-open'))", "\"true\"")
                s.js("window.handleBackPress(); 'ok'")
                s.waitForJs("String(document.documentElement.classList.contains('modal-open'))", "\"false\"", 5_000)
            }
        }
    }

    @Test
    fun resetAlertsTakeTheIconsColourWithoutASecondIcon() {
        if (Build.VERSION.SDK_INT >= 33) {
            InstrumentationRegistry.getInstrumentation().uiAutomation
                .grantRuntimePermission(ctx.packageName, android.Manifest.permission.POST_NOTIFICATIONS)
        }
        val nm = ctx.getSystemService(NotificationManager::class.java)
        org.junit.Assume.assumeTrue("notifications are allowed", nm.areNotificationsEnabled())
        AppIcon.setStyle(ctx, "sunset")
        try {
            Notifier.postResetNotifications(ctx, listOf(Notifier.ReadyGame("icon-test", "Icon Test", "Icon Test has refreshed", "body")))
            var posted: android.app.Notification? = null
            val end = SystemClock.uptimeMillis() + 5_000
            while (posted == null && SystemClock.uptimeMillis() < end) {
                posted = nm.activeNotifications.firstOrNull {
                    it.notification.extras.getCharSequence(android.app.Notification.EXTRA_TITLE)?.toString() == "Icon Test has refreshed"
                }?.notification
                if (posted == null) Thread.sleep(100)
            }
            assertNotNull("alert posted", posted)
            assertEquals("tinted with the Sunset icon's color", AppIcon.accentColor(ctx), posted!!.color)
            // 1.8.3: no large picture of the icon as well; Android already shows the app's icon.
            assertNull("no second copy of the app icon on the alert", posted.getLargeIcon())
        } finally {
            nm.cancelAll()
            AppIcon.setStyle(ctx, "default")
        }
    }

    @Test
    fun lightThemeAppliesFromSettings() {
        ActivityScenario.launch(HubActivity::class.java).use { s ->
            s.waitForJs("String(typeof applyThemeAndSettings)", "\"function\"")
            s.js("state.settings.themeMode='light'; applyThemeAndSettings(); 'ok'")
            assertEquals("\"light\"", s.js("document.documentElement.getAttribute('data-theme')"))
            s.js("state.settings.themeMode='dark'; applyThemeAndSettings(); saveState(); 'ok'")
        }
    }

    @Test
    fun silentLegacyAlertChannelIsReplacedByOneWithSound() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = ctx.getSystemService(NotificationManager::class.java)
        ctx.getSharedPreferences("dailes_notifier", Context.MODE_PRIVATE).edit().remove("channel_id").commit()
        nm.deleteNotificationChannel(Notifier.SOUND_CHANNEL_ID)
        nm.createNotificationChannel(NotificationChannel(Notifier.LEGACY_CHANNEL_ID, "Reset Alerts", NotificationManager.IMPORTANCE_DEFAULT).apply { setSound(null, null) })

        assertEquals(Notifier.SOUND_CHANNEL_ID, Notifier.channelId(ctx))
        assertNull(nm.getNotificationChannel(Notifier.LEGACY_CHANNEL_ID))
        val channel = nm.getNotificationChannel(Notifier.SOUND_CHANNEL_ID)
        assertNotNull(channel)
        assertNotNull("new channel has the default sound", channel.sound)
        assertNotNull(nm.getNotificationChannel(ReminderChannel.ID))
    }

    @Test
    fun streakReminderSettingIsStoredAndValidated() {
        StreakReminders.setLeadMinutes(ctx, 60)
        assertEquals(60, StreakReminders.leadMinutes(ctx))
        StreakReminders.setLeadMinutes(ctx, 45) // not an offered choice
        assertEquals(0, StreakReminders.leadMinutes(ctx))
    }

    /** Taps the element matched by [selector] with real touch events, like a finger on the screen. */
    private fun ActivityScenario<HubActivity>.tapElement(selector: String) {
        val rect = js("(function(){const e=document.querySelector(${org.json.JSONObject.quote(selector)}); if(!e) return ''; e.scrollIntoView({block:'center'}); const r=e.getBoundingClientRect(); return (r.left+r.width/2)+','+(r.top+r.height/2);})()")
            .trim('"')
        assertTrue("element $selector not found", rect.contains(','))
        Thread.sleep(300)
        val again = js("(function(){const r=document.querySelector(${org.json.JSONObject.quote(selector)}).getBoundingClientRect(); return (r.left+r.width/2)+','+(r.top+r.height/2);})()").trim('"')
        val (cx, cy) = again.split(',').map { it.toFloat() }
        var sx = 0f
        var sy = 0f
        onActivity { a ->
            val wv = findWebView(a.window.decorView)!!
            val loc = IntArray(2)
            wv.getLocationOnScreen(loc)
            val density = a.resources.displayMetrics.density
            sx = loc[0] + cx * density
            sy = loc[1] + cy * density
        }
        DeviceInput.tapScreen(this, sx, sy)
        Thread.sleep(600)
    }

    /** A real finger swipe across the hub page, from fraction [fromX] to [toX] of its width, at height [atY]. */
    private fun ActivityScenario<HubActivity>.swipe(fromX: Float, toX: Float, atY: Float, steps: Int = 14) {
        var x0 = 0f
        var x1 = 0f
        var y = 0f
        onActivity { a ->
            val wv = findWebView(a.window.decorView)!!
            val loc = IntArray(2)
            wv.getLocationOnScreen(loc)
            x0 = loc[0] + wv.width * fromX
            x1 = loc[0] + wv.width * toX
            y = loc[1] + wv.height * atY
        }
        DeviceInput.swipeScreen(this, x0, x1, y, steps, stepSleepMs = 16L, syntheticStepDeltaMs = 16L)
    }

    /** True once a slide has finished: no page or the bar's highlight still moving, and every page at rest. */
    private val settledJs = "String(!tabAnimating && !Pager.neighbour && !Pager.drag && document.getAnimations().every(a => !a.effect || !a.effect.target || " +
        "!(a.effect.target.classList.contains('tab-page') || a.effect.target.id === 'navIndicator')) && " +
        "getComputedStyle(document.getElementById(TAB_VIEW_IDS[activeTab])).transform === 'none')"

    /** How far the bar's highlight is from the current tab's button (CSS px), the larger of x and width. */
    private val highlightOffJs = "(function(){const i=document.getElementById('navIndicator').getBoundingClientRect();" +
        "const b=document.querySelector('.nav-btn[data-nav=\"'+activeTab+'\"]').getBoundingClientRect();" +
        "return String(Math.round(Math.max(Math.abs(i.left-b.left),Math.abs(i.width-b.width),Math.abs(i.top-b.top))*100)/100);})()"

    @Test
    fun swipingBetweenPagesWithAFingerMovesTabAndSettles() {
        ActivityScenario.launch(HubActivity::class.java).use { s ->
            s.waitForJs("String(typeof renderGamesGrid === 'function' && typeof Pager === 'object')", "\"true\"")
            s.js("window.__errs=[]; window.addEventListener('error', e => window.__errs.push(String(e.message))); switchNavigation('dashboard', { settled: true }); 'ok'")
            Thread.sleep(2_500) // the pages beside the screen are drawn ahead
            // Left: hub -> My Results, then Settings.
            s.swipe(0.85f, 0.1f, 0.12f)
            s.waitForJs("activeTab", "\"stats\"", 5_000)
            s.waitForJs(settledJs, "\"true\"", 5_000)
            // A short swipe springs back.
            s.swipe(0.6f, 0.5f, 0.12f)
            s.waitForJs(settledJs, "\"true\"", 5_000)
            assertEquals("\"stats\"", s.js("activeTab"))
            s.swipe(0.85f, 0.1f, 0.12f)
            s.waitForJs("activeTab", "\"settings\"", 5_000)
            s.waitForJs(settledJs, "\"true\"", 5_000)
            // Right: back to My Results.
            s.swipe(0.15f, 0.9f, 0.12f)
            s.waitForJs("activeTab", "\"stats\"", 5_000)
            s.waitForJs(settledJs, "\"true\"", 5_000)
            val off = s.js(highlightOffJs).trim('"').toFloat()
            assertTrue("the bar's highlight is $off px from its tab", off < 1f)
            assertEquals("no page errors", "\"[]\"", s.js("JSON.stringify(window.__errs)"))
        }
    }

    @Test
    fun doneTodaySectionFoldsWithARealTap() {
        ActivityScenario.launch(HubActivity::class.java).use { s ->
            s.waitForJs("String(typeof renderGamesGrid)", "\"function\"")
            s.js(
                "window.__errs=[]; window.addEventListener('error', e => window.__errs.push(String(e.message)));" +
                    "const mk=(id,done)=>{const g={id,name:id,url:'https://example.com/'+id,resetTime:'00:00',resetZone:'utc',status:done?'completed':'ready'," +
                    "streak:0,notifyEnabled:false,dayHistory:{}}; g.lastCycleKey=getCycleDateKey(g.resetTime,g.resetZone); if(done) g.dayHistory[g.lastCycleKey]='completed'; return g;};" +
                    "state.games=[mk('fold-open',false),mk('fold-done',true)]; state.activeFilter='all'; state.settings.groupDone=true; doneSectionOpen=false;" +
                    "switchNavigation('dashboard'); renderGamesGrid(); 'ok'"
            )
            s.waitForJs("String(!!document.querySelector('.done-section-head'))", "\"true\"")
            // Folded by default: only the unplayed game shows.
            assertEquals("\"false\"", s.js("document.querySelector('.done-section-head').getAttribute('aria-expanded')"))
            assertEquals("\"1\"", s.js("String(document.querySelectorAll('#gamesGrid [data-card-game-id]').length)"))
            s.tapElement(".done-section-head")
            assertEquals("unfolded after one tap; errors: " + s.js("JSON.stringify(window.__errs)"),
                "\"true\"", s.js("String(document.querySelector('.done-section-head').getAttribute('aria-expanded'))"))
            assertEquals("\"2\"", s.js("String(document.querySelectorAll('#gamesGrid [data-card-game-id]').length)"))
            s.tapElement(".done-section-head")
            assertEquals("\"false\"", s.js("String(document.querySelector('.done-section-head').getAttribute('aria-expanded'))"))
            // Even when ALL games are completed on the All filter, they remain folded into "Done today" by default.
            s.js("state.games=[mk('fold-all-1',true),mk('fold-all-2',true)]; doneSectionOpen=false; renderGamesGrid(); 'ok'")
            s.waitForJs("String(!!document.querySelector('.done-section-head'))", "\"true\"")
            assertEquals("\"false\"", s.js("document.querySelector('.done-section-head').getAttribute('aria-expanded')"))
            assertEquals("\"0\"", s.js("String(document.querySelectorAll('#gamesGrid [data-card-game-id]').length)"))
            // Score History entries do not display completion time (.hist-time) next to each entry.
            assertEquals("\"false\"", s.js("String(historyRowHtml({gameId:'g1',gameName:'Wordle',outcome:'Completed',score:'Wordle 3/6',streak:4,timeMs:65000,date:'2026-12-21'}, []).includes('hist-time'))"))
            s.js("state.games=[]; saveState(); flushSyncNativeNow(); 'ok'")
        }
    }

    @Test
    fun aFriendsListLinkOpensTheAddGamesDialog() {
        val link = GameListCodec.encode("""[{"name":"Smoke List Game","url":"https://example.org/daily","resetTime":"00:00","resetZone":"utc"}]""")!!
        ActivityScenario.launch(HubActivity::class.java).use { s ->
            s.waitForJs("String(typeof window.onSharedGameList)", "\"function\"")
            // The hub is singleTask: a tapped link or scanned QR code reaches the running hub (onNewIntent).
            // Exactly what Android does for a singleTask activity that's already running.
            val intent = android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(link))
                .setClass(ctx, HubActivity::class.java)
            var launchIntent: android.content.Intent? = null
            s.onActivity { a ->
                launchIntent = android.content.Intent(a.intent)
                InstrumentationRegistry.getInstrumentation().callActivityOnNewIntent(a, intent)
            }
            s.waitForJs("String(!document.getElementById('modalImportList').classList.contains('hidden'))", "\"true\"")
            assertEquals("\"Smoke List Game\"", s.js("document.querySelector('#importListRows .name').textContent"))
            s.js("closeModal('modalImportList'); 'ok'")
            // ActivityScenario follows the hub by the intent it launched; onNewIntent replaced it with the
            // link, so put the launch intent back before closing, or its lifecycle events are ignored.
            s.onActivity { it.intent = launchIntent }
        }
    }

    @Test
    fun qrCodeIsGeneratedForAGameList() {
        val link = GameListCodec.encode("""[{"name":"Wordle","url":"https://www.nytimes.com/games/wordle","resetTime":"00:00","resetZone":"local"}]""")!!
        val qr = GameListCodec.qrDataUrl(link)
        assertNotNull(qr)
        assertTrue(qr!!.startsWith("data:image/png;base64,"))
    }

    @Test
    fun failedShareLogsAsFailedWhileUnfinishedGameRollsOverAsMissed() {
        ActivityScenario.launch(HubActivity::class.java).use { s ->
            s.waitForJs("String(typeof window.onReturnFromGame === 'function' && typeof checkDailyRollovers === 'function')", "\"true\"")
            val res = s.js(
                "(function(){" +
                    "const today = getCycleDateKey('00:00', 'utc');" +
                    "const yday = HubCore.addDaysToCycleKey(today, -1);" +
                    "const twoAgo = HubCore.addDaysToCycleKey(today, -2);" +
                    "state.games = [" +
                    "  {id:'w-fail',name:'Wordle',url:'https://www.nytimes.com/games/wordle',resetTime:'00:00',resetZone:'utc',status:'ready',streak:1,bestStreak:1,totalPlayed:1,totalWon:1,lastCycleKey:today,dayHistory:{[yday]:'completed'}}," +
                    "  {id:'g-unfin',name:'Globle',url:'https://globle-game.com/game',resetTime:'00:00',resetZone:'utc',status:'ready',streak:1,bestStreak:1,totalPlayed:1,totalWon:1,lastCycleKey:yday,dayHistory:{[twoAgo]:'completed'}}" +
                    "];" +
                    "state.historyLogs = [];" +
                    // 1) Wordle attempted & lost -> auto-logged as 'failed', streak broken to 0, totalWon stays 1.
                    "window.onReturnFromGame('w-fail', false, 45000, 'Wordle 1,623 X/6\\n⬛⬛⬛⬛⬛', Date.now(), {});" +
                    "const wf = state.games.find(g => g.id === 'w-fail');" +
                    "const wfRow = state.historyLogs.find(l => l.gameId === 'w-fail' && l.date === today);" +
                    // Re-entering and exiting a failed game does NOT show #returnPrompt, and syncs loggedResultCycle to native.
                    "hideReturnPrompt();" +
                    "window.onReturnFromGame('w-fail', false, 25000, '', Date.now(), {});" +
                    "const promptShown = !document.getElementById('returnPrompt').classList.contains('hidden');" +
                    "flushSyncNativeNow();" +
                    // 2) Globle started yesterday (playTime > 0) without finishing -> rolls over to 'missed', NOT 'failed'.
                    "const gu = state.games.find(g => g.id === 'g-unfin');" +
                    "addPlayTime(gu, yday, 35000);" +
                    "checkDailyRollovers({ silent: true });" +
                    "const guRow = state.historyLogs.find(l => l.gameId === 'g-unfin' && l.date === yday);" +
                    "return JSON.stringify({" +
                    "  wfStatus: wf.status, wfStreak: wf.streak, wfWon: wf.totalWon, wfPlayed: wf.totalPlayed, wfOutcome: wfRow && wfRow.outcome, promptShown," +
                    "  guYday: gu.dayHistory[yday], guStatus: gu.status, guStreak: gu.streak, guWon: gu.totalWon, guOutcome: guRow && guRow.outcome" +
                    "});" +
                "})()"
            )
            val parsed = org.json.JSONObject(org.json.JSONTokener(res).nextValue() as String)
            assertEquals("failed", parsed.getString("wfStatus"))
            assertEquals(0, parsed.getInt("wfStreak"))
            assertEquals(1, parsed.getInt("wfWon"))
            assertEquals(2, parsed.getInt("wfPlayed"))
            assertEquals("Failed", parsed.getString("wfOutcome"))
            assertEquals(false, parsed.getBoolean("promptShown"))
            val end = System.currentTimeMillis() + 5_000
            while (!GameStore.isCompletedWithLoggedResult(ctx, "w-fail") && System.currentTimeMillis() < end) {
                Thread.sleep(100)
            }
            assertTrue("failed game suppresses WebView Log button & auto-logger via GameStore", GameStore.isCompletedWithLoggedResult(ctx, "w-fail"))

            assertEquals("missed", parsed.getString("guYday"))
            assertEquals("ready", parsed.getString("guStatus"))
            assertEquals(0, parsed.getInt("guStreak"))
            assertEquals(1, parsed.getInt("guWon"))
            assertEquals("Missed", parsed.getString("guOutcome"))

            s.js("state.games=[]; state.historyLogs=[]; saveState(); flushSyncNativeNow(); 'ok'")
        }
    }

    @Test
    fun checkLinksRecoversBlockedPageViaPageRendererInHub() {
        val server = java.net.ServerSocket(0, 8, java.net.InetAddress.getByName("127.0.0.1"))
        val hits = java.util.concurrent.atomic.AtomicInteger(0)
        val serverThread = Thread {
            while (!server.isClosed) {
                val client = runCatching { server.accept() }.getOrNull() ?: break
                Thread {
                    runCatching {
                        client.use { sock ->
                            sock.soTimeout = 3000
                            val reader = sock.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                            val reqLine = runCatching { reader.readLine() }.getOrNull().orEmpty()
                            while (runCatching { reader.readLine() }.getOrNull()?.isNotEmpty() == true) {
                                // drain headers
                            }
                            val n = hits.incrementAndGet()
                            val out = sock.getOutputStream()
                            if (n == 1) {
                                // First hit (SafeHttp.get): simulate Cloudflare 403 block.
                                val body = "<html><title>Just a moment...</title></html>".toByteArray()
                                val head = "HTTP/1.1 403 Forbidden\r\nServer: cloudflare\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
                                out.write(head.toByteArray(Charsets.ISO_8859_1))
                                out.write(body)
                            } else if (reqLine.contains("favicon") || reqLine.contains("apple-touch-icon")) {
                                val svg = "<svg xmlns='http://www.w3.org/2000/svg' viewBox='0 0 64 64'><circle cx='32' cy='32' r='28' fill='#cba854'/></svg>".toByteArray()
                                val head = "HTTP/1.1 200 OK\r\nContent-Type: image/svg+xml\r\nContent-Length: ${svg.size}\r\nConnection: close\r\n\r\n"
                                out.write(head.toByteArray(Charsets.ISO_8859_1))
                                out.write(svg)
                            } else {
                                // Subsequent hit (PageRenderer WebView): real game page loads normally.
                                val body = "<!doctype html><html><head><title>FE Guess</title></head><body>Guess today's Fire Emblem character in 8 tries.</body></html>".toByteArray()
                                val head = "HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
                                out.write(head.toByteArray(Charsets.ISO_8859_1))
                                out.write(body)
                            }
                            out.flush()
                        }
                    }
                }.start()
            }
        }.apply { isDaemon = true; start() }

        val prevAllow = SafeHttp.allowPrivateHostsForTests
        SafeHttp.allowPrivateHostsForTests = true
        try {
            val url = "http://127.0.0.1:${server.localPort}/"
            ActivityScenario.launch(HubActivity::class.java).use { s ->
                s.waitForJs("String(typeof window.AndroidBridge === 'object' && typeof startLinkCheck === 'function')", "\"true\"")
                s.js(
                    "window.__linkCheckOut = '';" +
                        "const origCb = window.onLinksChecked;" +
                        "window.onLinksChecked = function(id, json) { window.__linkCheckOut = json; origCb(id, json); };" +
                        "state.games = [{id:'fe-guess',name:'FE Guess',url:${org.json.JSONObject.quote(url)},resetTime:'00:00',resetZone:'utc',status:'ready',streak:0,notifyEnabled:false,dayHistory:{}}];" +
                        "openGameHealth(); startLinkCheck(); 'ok'"
                )
                val end = System.currentTimeMillis() + 15_000
                var outJson = ""
                while (System.currentTimeMillis() < end) {
                    val raw = s.js("window.__linkCheckOut")
                    outJson = (org.json.JSONTokener(raw).nextValue() as? String).orEmpty()
                    if (outJson.isNotEmpty()) break
                    Thread.sleep(250)
                }
                assertTrue("checkLinks returned JSON", outJson.isNotEmpty())
                val first = org.json.JSONArray(outJson).getJSONObject(0)
                assertEquals("ok", first.getString("status"))
                assertEquals(200, first.getInt("code"))
                s.js("closeModal('modalGameHealth'); state.games=[]; saveState(); flushSyncNativeNow(); 'ok'")
            }
        } finally {
            SafeHttp.allowPrivateHostsForTests = prevAllow
            runCatching { server.close() }
            serverThread.join(1000)
        }
    }

    @Test
    fun hubToastTimersResultDropdownCalendarCountsAndAchievementsPage() {
        ActivityScenario.launch(HubActivity::class.java).use { s ->
            s.waitForJs("String(typeof showToast === 'function' && typeof renderGamesGrid === 'function')", "\"true\"")
            // 1) Stacked toasts: only front toast runs an expiry timer; promoting behind toast starts its timer.
            val toastJson = s.js(
                "(function(){" +
                    "const c = document.getElementById('toastContainer'); c.innerHTML = '';" +
                    "showToast('First', '1', 'indigo');" +
                    "showToast('Second', '2', 'emerald');" +
                    "layoutToastStack(c);" +
                    "const list = [...c.children];" +
                    "const firstPaused = list[0].dataset.depth === '1' && list[0]._timer === null && list[0]._remainingMs >= TOAST_DURATION_MS - 1000 && list[0]._remainingMs <= TOAST_DURATION_MS;" +
                    "const secondActive = list[1].dataset.depth === '0' && list[1]._timer !== null;" +
                    "dismissToast(list[1]);" +
                    "const firstPromoted = list[0].dataset.depth === '0' && list[0]._timer !== null;" +
                    "dismissToast(list[0]);" +
                    "return JSON.stringify({ firstPaused, secondActive, firstPromoted });" +
                "})()"
            )
            val toastRes = org.json.JSONObject(org.json.JSONTokener(toastJson).nextValue() as String)
            assertTrue("stacked back toast pauses timer", toastRes.getBoolean("firstPaused"))
            assertTrue("front toast runs timer", toastRes.getBoolean("secondActive"))
            assertTrue("promoted toast starts its own timer", toastRes.getBoolean("firstPromoted"))

            // 2) Daily Hub completed result dropdown + Calendar combined Missed/Failed X count + Achievements page & predictive back.
            val uiJson = s.js(
                "(function(){" +
                    "const today = getCycleDateKey('00:00', 'utc');" +
                    "const d1 = today.slice(0, 8) + '01';" +
                    "const d2 = today.slice(0, 8) + '02';" +
                    "state.games = [{" +
                    "  id: 'w-res', name: 'Wordle', url: 'https://www.nytimes.com/games/wordle', resetTime: '00:00', resetZone: 'utc'," +
                    "  status: 'completed', streak: 1, bestStreak: 1, totalPlayed: 3, totalWon: 1, lastCycleKey: today," +
                    "  dayHistory: { [d1]: 'missed', [d2]: 'failed', [today]: 'completed' }" +
                    "}];" +
                    "state.historyLogs = [" +
                    "  { gameId: 'w-res', gameName: 'Wordle', date: d1, outcome: 'Missed', score: 'Auto-marked missed', streak: 0 }," +
                    "  { gameId: 'w-res', gameName: 'Wordle', date: d2, outcome: 'Failed', score: 'Wordle 1,001 X/6', streak: 0 }," +
                    "  { gameId: 'w-res', gameName: 'Wordle', date: today, outcome: 'Completed', score: 'Wordle 1,002 3/6\\n🟩🟩🟩🟩🟩', streak: 1 }" +
                    "];" +
                    "state.settings.groupDone = false; state.settings.compactCards = false;" +
                    "switchNavigation('dashboard', { settled: true }); renderGamesGrid();" +
                    "const toggle = document.querySelector('[data-action=\"toggle-card-result\"][data-id=\"w-res\"]');" +
                    "const panelBefore = !document.getElementById('gcResult_w-res').classList.contains('is-open');" +
                    "toggle.click();" +
                    "const panelAfter = document.getElementById('gcResult_w-res').classList.contains('is-open') && toggle.closest('.gc-result-wrap').classList.contains('is-open');" +
                    "const chipText = toggle.querySelector('.gc-result-chip').textContent;" +
                    "const preText = document.querySelector('#gcResult_w-res .gc-result-score').textContent;" +
                    "selectedCalendarGameId = 'w-res';" +
                    "const parts = today.split('-').map(Number); calendarYear = parts[0]; calendarMonth = parts[1] - 1;" +
                    "switchNavigation('stats', { settled: true }); renderStatsAndCharts();" +
                    "const subPlaysHtml = document.getElementById('calSummarySubPlays').innerHTML;" +
                    "const subPlaysText = document.getElementById('calSummarySubPlays').textContent.replace(/\\s+/g, ' ').trim();" +
                    "const monthHtml = document.getElementById('calSummaryMonthCounts').innerHTML;" +
                    "document.getElementById('btnOpenAchievements').click();" +
                    "const achOpen = isModalOpen('modalAchievements');" +
                    "openAchievementDetails(0);" +
                    "const bothOpen = isModalOpen('modalAchievements') && isModalOpen('modalAchievement');" +
                    "window.handleBackPress();" +
                    "const afterFirstBack = isModalOpen('modalAchievements') && !isModalOpen('modalAchievement');" +
                    "window.onBackGestureStart(0); window.onBackGestureProgress(0.4, 0); window.onBackGestureCancel();" +
                    "window.handleBackPress();" +
                    "const afterSecondBack = !isModalOpen('modalAchievements');" +
                    "state.games = []; state.historyLogs = []; saveState(); flushSyncNativeNow();" +
                    "return JSON.stringify({ panelBefore, panelAfter, chipText, hasScore: preText.includes('3/6')," +
                    "  noFailedIco: !subPlaysHtml.includes('ico-failed') && !monthHtml.includes('ico-failed'), subPlaysText," +
                    "  achOpen, bothOpen, afterFirstBack, afterSecondBack });" +
                "})()"
            )
            val ui = org.json.JSONObject(org.json.JSONTokener(uiJson).nextValue() as String)
            assertTrue(ui.getBoolean("panelBefore"))
            assertTrue(ui.getBoolean("panelAfter"))
            assertEquals("3/6", ui.getString("chipText"))
            assertTrue(ui.getBoolean("hasScore"))
            assertTrue("calendar Current & Plays combine missed and failed under X", ui.getBoolean("noFailedIco"))
            assertEquals("1 2", ui.getString("subPlaysText"))
            assertTrue(ui.getBoolean("achOpen"))
            assertTrue(ui.getBoolean("bothOpen"))
            assertTrue(ui.getBoolean("afterFirstBack"))
            assertTrue(ui.getBoolean("afterSecondBack"))
        }
    }
}


