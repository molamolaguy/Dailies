package com.dailygames.hub

import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.core.graphics.drawable.toDrawable
import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Outline
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.ViewTreeObserver
import android.view.WindowInsets
import android.view.animation.PathInterpolator
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.BackEventCompat
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.res.ResourcesCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class HubActivity : ComponentActivity() {
    private lateinit var scaffoldRoot: FrameLayout
    private lateinit var webView: WebView
    private lateinit var stateStore: HubStateStore
    private var geminiScopeRef: CoroutineScope? = null
    private fun geminiScope(): CoroutineScope = geminiScopeRef ?: CoroutineScope(
        SupervisorJob() + Dispatchers.Main.immediate + CoroutineExceptionHandler { _, t ->
            runCatching { CrashLog.append(applicationContext, CrashLog.describe(t)) }
        }
    ).also { geminiScopeRef = it }
    @Volatile private var geminiHelper: GeminiNanoHelper? = null
    private var pageReady = false
    private val pendingJs = mutableListOf<String>()

    /**
     * Launch (1.8.2): the first frame the user sees is the finished hub, not a blank page. The system
     * launch screen (the app icon on Android 12+, the plain surface colour before) stays up until the
     * hub page has drawn its cards ([holdLaunchScreen]); then a cover in the hub's own background colour
     * stays over the WebView until its first frame with that content is ready ([revealHub]).
     */
    private var launchHeld = false
    private var launchCover: View? = null
    /** For LaunchDeviceTest: whether the launch screen or its cover is still in front of the hub. */
    internal val launchScreenShown: Boolean get() = launchHeld || launchCover != null

    // Read from the JS bridge thread by getInitialLaunchThemeJson(), written on the main thread.
    @Volatile private var lastTopInsetDp = 0
    @Volatile private var lastBottomInsetDp = 0
    @Volatile private var lastImeVisible = false

    private var surfaceColor: Int = ThemePrefs.DEFAULT_SURFACE
    private var lastHubRendererGoneAt = 0L
    private val scrapeExecutor = Executors.newSingleThreadExecutor()
    private val bgSyncExecutor = Executors.newSingleThreadExecutor()
    private val latestPendingGamesSync = AtomicReference<String?>(null)
    private val deferredStartupRan = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile private var latestScrapeRequestId = 0
    @Volatile private var cancelledScrapeRequestId = 0
    private var maxWarmupRunnable: Runnable? = null
    private var maxLaunchHoldRunnable: Runnable? = null
    private fun isNetworkAvailable(): Boolean = runCatching {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager ?: return true
        val net = cm.activeNetwork ?: return false
        cm.getNetworkCapabilities(net)?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
    }.getOrDefault(true)

    private val faviconCacheDelegate = lazy { FaviconCache(File(filesDir, "favicons"), isOnline = { isNetworkAvailable() }) }
    private val faviconCache by faviconCacheDelegate
    private var scrapePageRenderer: PageRenderer? = null
    private var backgroundPageRenderer: PageRenderer? = null
    private val renderLock = Any()
    private var gamePrewarmer: GamePrewarmer? = null
    private var launchingDirectToGame = false
    private var textZoomPercent = 100
    private var lastFontScale = 1f
    private var nytLoginThemeJson: String? = null
    private var nytLoginTitleView: TextView? = null
    private var nytLoginBackBtn: ImageButton? = null
    private var nytLoginPage: LinearLayout? = null
    private var nytLoginTopBar: LinearLayout? = null
    private var nytLoginWebView: WebView? = null
    private var nytLoginClosing = false
    private var nytBackCornerRadiusPx = 0f
    private var nytBackSwipeEdge = BackEventCompat.EDGE_LEFT
    private var nytBackStepMode = false
    private data class CachedGameCompletion(
        val resetTime: String,
        val resetZone: String,
        val status: String,
        val lastCycleKey: String,
        val loggedResultCycle: String
    )
    private val cachedLoggedByGameId = java.util.concurrent.ConcurrentHashMap<String, CachedGameCompletion>()
    private val updateHadError = java.util.concurrent.atomic.AtomicBoolean(false)
    private val m3StandardInterpolator by lazy { PathInterpolator(0.2f, 0f, 0f, 1f) }
    private val googleSansBold: Typeface by lazy {
        runCatching { ResourcesCompat.getFont(this, R.font.google_sans_bold) }.getOrNull()
            ?: Typeface.DEFAULT_BOLD
    }
    private val pendingBackupFile = AtomicReference<File?>(null)
    private val pendingCsvFile = AtomicReference<File?>(null)

    private fun prewarmer(): GamePrewarmer =
        gamePrewarmer ?: GamePrewarmer(scaffoldRoot).also { gamePrewarmer = it }

    override fun dispatchTouchEvent(ev: android.view.MotionEvent): Boolean {
        lastHubTouchRealtimeMs = SystemClock.elapsedRealtime()
        gamePrewarmer?.onUserInteraction(ev.actionMasked)
        return super.dispatchTouchEvent(ev)
    }

    /**
     * Renders [rawUrl] in an invisible [PageRenderer] WebView on the main thread when plain HTTP is
     * blocked by a CDN (such as Cloudflare 403 on `fe-guess.com`), serializing renders one at a time.
     */
    private fun renderPageBlocking(
        rawUrl: String,
        timeoutMs: Long = RENDER_TIMEOUT_MS,
        forScrape: Boolean = false
    ): JSONObject? = synchronized(renderLock) {
        if (isFinishing || isDestroyed) return null
        val url = WebsiteScraper.normalizeUrl(rawUrl)
        val target = runCatching { java.net.URI(url) }.getOrNull() ?: return null
        val web = target.scheme?.lowercase(Locale.US).let { it == "http" || it == "https" }
        if (!web || !SafeHttp.isAllowedForScrape(url)) return null
        val done = java.util.concurrent.CountDownLatch(1)
        var renderedJson: JSONObject? = null
        var completed = false
        try {
            runOnUiThread {
                if (isFinishing || isDestroyed || !::scaffoldRoot.isInitialized) {
                    done.countDown()
                    return@runOnUiThread
                }
                val renderer = if (forScrape) {
                    scrapePageRenderer ?: PageRenderer(scaffoldRoot).also { scrapePageRenderer = it }
                } else {
                    backgroundPageRenderer ?: PageRenderer(scaffoldRoot).also { backgroundPageRenderer = it }
                }
                renderer.render(url, timeoutMs) { json ->
                    renderedJson = json
                    done.countDown()
                }
            }
            completed = runCatching { done.await(timeoutMs + 2_500L, java.util.concurrent.TimeUnit.MILLISECONDS) }.getOrDefault(false)
        } finally {
            if (!completed) {
                runOnUiThread {
                    if (forScrape) scrapePageRenderer?.cancel() else backgroundPageRenderer?.cancel()
                }
            }
        }
        renderedJson?.let { runCatching { GameHealth.cacheRenderedIcon(it, faviconCache) } }
        renderedJson
    }

    private class BackupTooLargeException : Exception()

    // ---- Activity Result API (replaces startActivityForResult / onActivityResult) ----
    private val gameLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        val data = res.data ?: return@registerForActivityResult
        // Normal return from GameActivity: clear persisted in-flight snapshot asynchronously off the UI thread.
        InFlightGameSession.clearAsync(applicationContext)
        val id = data.getStringExtra(GameActivity.EXTRA_ID).orEmpty()
        val openLog = data.getBooleanExtra(GameActivity.EXTRA_LOG, false)
        val elapsedMs = data.getLongExtra(GameActivity.EXTRA_ELAPSED_MS, 0L)
        val openedAt = data.getLongExtra(GameActivity.EXTRA_OPENED_AT, 0L)
        val shareText = data.getStringExtra(GameActivity.EXTRA_SHARE_TEXT).orEmpty()
        val effectiveUrl = data.getStringExtra(GameActivity.EXTRA_EFFECTIVE_URL).orEmpty()
        // Games switched away from inside the player first, then the one it closed on.
        data.getStringExtra(GameActivity.EXTRA_EARLIER)?.let { earlier ->
            val arr = runCatching { JSONArray(earlier) }.getOrNull()
            if (arr != null) runJs("window.onReturnFromEarlierGames && window.onReturnFromEarlierGames(${jsSafeJson(arr.toString())})")
        }
        // A result the player confirmed (read off the end screen) skips the hub's strict check (1.8.3).
        val confirmed = data.getBooleanExtra(GameActivity.EXTRA_SHARE_CONFIRMED, false)
        if (id.isNotBlank()) {
            runJs("window.onReturnFromGame(${jsQuote(id)}, $openLog, $elapsedMs, ${jsQuote(shareText)}, $openedAt, { confirmed: $confirmed, effectiveUrl: ${jsQuote(effectiveUrl)} })")
        }
    }

    /** System "Save to…" picker; the backup is staged in a cache file until a destination is chosen. */
    private val exportLauncher =
        registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
            handleExportResult(uri)
        }

    /** Photo picker for "Read a screenshot" in the log dialog. */
    private val screenshotPicker = registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri == null) runJs("window.onScreenshotText && window.onScreenshotText(null, 'picker', null)")
        else readScreenshot(uri, "picker")
    }

    private fun readScreenshot(uri: Uri, source: String) {
        runJs("window.onScreenshotReading && window.onScreenshotReading()")
        ScreenshotReader.readDetailed(applicationContext, uri) { text, error ->
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                val arg = text?.take(4000)?.let { jsQuote(it) } ?: "null"
                val errArg = error?.let { jsQuote(it) } ?: "null"
                runJs("window.onScreenshotText && window.onScreenshotText($arg, ${jsQuote(source)}, $errArg)")
            }
        }
    }

    /** "Save to…" picker for the CSV history export. */
    private val csvLauncher = registerForActivityResult(ActivityResultContracts.CreateDocument("text/csv")) { uri ->
        val temp = pendingCsvFile.getAndSet(null)
        if (uri == null || temp == null) {
            runCatching { temp?.delete() }
            val reason = if (uri == null) "'cancelled'" else "'io_error'"
            runJs("window.onCsvSaved && window.onCsvSaved(false, $reason)")
            return@registerForActivityResult
        }
        Thread {
            val ok = runCatching {
                if (!temp.exists() || temp.length() == 0L) false
                else (runCatching { contentResolver.openOutputStream(uri, "wt") }.getOrNull() ?: contentResolver.openOutputStream(uri, "w"))
                    ?.use { out -> temp.inputStream().use { it.copyTo(out) }; out.flush(); true } ?: false
            }.getOrDefault(false)
            if (!ok) {
                runCatching { android.provider.DocumentsContract.deleteDocument(contentResolver, uri) }
                    .onFailure { runCatching { contentResolver.delete(uri, null, null) } }
            }
            runCatching { temp.delete() }
            val reason = if (ok) "null" else "'io_error'"
            runOnUiThread { runJs("window.onCsvSaved && window.onCsvSaved($ok, $reason)") }
        }.start()
    }

    /** System document picker (Storage Access Framework) for importing a backup. */
    private val importLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        handleImportResult(uri)
    }

    /** System folder picker for weekly automatic backups. */
    private val backupFolderLauncher = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri == null) {
            runJs("window.onAutoBackupPickerCancelled && window.onAutoBackupPickerCancelled()")
            pushAutoBackupStatus()
            return@registerForActivityResult
        }
        AutoBackup.enable(applicationContext, uri)
        Thread {
            stateStore.flush()
            AutoBackup.runIfDue(applicationContext, force = true)
            runOnUiThread { pushAutoBackupStatus() }
        }.start()
    }

    @Volatile
    private var cachedAutoBackupStatusJson: String? = null

    private fun refreshAndPushAutoBackupStatusAsync() {
        val app = applicationContext
        runCatching {
            bgSyncExecutor.execute {
                val json = AutoBackup.statusJson(app)
                cachedAutoBackupStatusJson = json
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        runJs("window.onAutoBackupStatus && window.onAutoBackupStatus(${jsSafeJson(json)})")
                    }
                }
            }
        }.onFailure {
            val json = AutoBackup.statusJson(app)
            cachedAutoBackupStatusJson = json
            runJs("window.onAutoBackupStatus && window.onAutoBackupStatus(${jsSafeJson(json)})")
        }
    }

    private fun pushAutoBackupStatus() {
        refreshAndPushAutoBackupStatusAsync()
    }

    private val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            runJs("window.onNotificationPermissionResult && window.onNotificationPermissionResult($granted)")
            pushNotificationStatus()
        }

    /**
     * Enabled only while the hub has something to close (page / modal / non-home tab). While disabled the
     * system owns Back, so Android 13+ can play the predictive back-to-home animation (K1). When enabled,
     * Android 14+ predictive back edge-swipe events stream to the WebView so full-screen pages such as
     * Add / Edit Game smoothly scale and reveal the underlying page in real time.
     */
    private val backCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackStarted(backEvent: BackEventCompat) {
            if (!pageReady || !::webView.isInitialized) return
            webView.evaluateJavascript(
                "window.onBackGestureStart && window.onBackGestureStart(${backEvent.swipeEdge}, ${backEvent.touchY})",
                null
            )
        }

        override fun handleOnBackProgressed(backEvent: BackEventCompat) {
            if (!pageReady || !::webView.isInitialized) return
            webView.evaluateJavascript(
                "window.onBackGestureProgress && window.onBackGestureProgress(${backEvent.progress}, ${backEvent.swipeEdge})",
                null
            )
        }

        override fun handleOnBackCancelled() {
            if (!pageReady || !::webView.isInitialized) return
            webView.evaluateJavascript("window.onBackGestureCancel && window.onBackGestureCancel()", null)
        }

        override fun handleOnBackPressed() = handleAppBackPress()
    }

    /**
     * Predictive back callback for the full-screen NYT Sign-In menu page. Mirrors the exact
     * scale/translate/corner-radius curve of `.add-game-page` (`Add Daily Game` and `Achievements`)
     * so edge-swiping reveals `Settings → Account Syncing` live underneath in real time.
     */
    private val nytLoginBackCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackStarted(backEvent: BackEventCompat) {
            val page = nytLoginPage ?: return
            if (nytLoginClosing) return
            page.animate().cancel()
            nytLoginWebView?.animate()?.cancel()
            nytBackSwipeEdge = backEvent.swipeEdge
            nytBackStepMode = nytLoginWebView?.canGoBack() == true
            if (!nytBackStepMode) {
                page.elevation = dpFloat(24f)
                page.clipToOutline = true
                if (page.width > 0 && page.height > 0) {
                    page.pivotX = page.width * (if (backEvent.swipeEdge == BackEventCompat.EDGE_RIGHT) 0.15f else 0.85f)
                    page.pivotY = page.height * 0.5f
                }
            }
        }

        override fun handleOnBackProgressed(backEvent: BackEventCompat) {
            val page = nytLoginPage ?: return
            if (nytLoginClosing) return
            val p = backEvent.progress.coerceIn(0f, 1f)
            val eased = 1f - (1f - p) * (1f - p)
            val edge = backEvent.swipeEdge
            nytBackSwipeEdge = edge
            val dir = if (edge == BackEventCompat.EDGE_RIGHT) -1f else 1f
            if (nytBackStepMode) {
                val wv = nytLoginWebView ?: return
                if (wv.width > 0 && wv.height > 0) {
                    wv.pivotX = wv.width * (if (edge == BackEventCompat.EDGE_RIGHT) 0.2f else 0.8f)
                    wv.pivotY = wv.height * 0.5f
                }
                val scale = 1f - eased * 0.05f
                wv.scaleX = scale
                wv.scaleY = scale
                wv.translationX = dir * eased * dpFloat(22f)
                wv.alpha = 1f - eased * 0.12f
            } else {
                if (page.width > 0 && page.height > 0) {
                    page.pivotX = page.width * (if (edge == BackEventCompat.EDGE_RIGHT) 0.15f else 0.85f)
                    page.pivotY = page.height * 0.5f
                }
                val scale = 1f - eased * 0.09f
                page.scaleX = scale
                page.scaleY = scale
                page.translationX = dir * eased * dpFloat(28f)
                page.alpha = 1f
                nytBackCornerRadiusPx = (p * 3f).coerceAtMost(1f) * dpFloat(28f)
                page.invalidateOutline()
            }
        }

        override fun handleOnBackCancelled() {
            val page = nytLoginPage ?: return
            if (nytLoginClosing) return
            if (nytBackStepMode) {
                nytLoginWebView?.animate()
                    ?.scaleX(1f)
                    ?.scaleY(1f)
                    ?.translationX(0f)
                    ?.alpha(1f)
                    ?.setDuration(200L)
                    ?.setInterpolator(m3StandardInterpolator)
                    ?.start()
            } else {
                page.animate()
                    .scaleX(1f)
                    .scaleY(1f)
                    .translationX(0f)
                    .alpha(1f)
                    .setDuration(220L)
                    .setInterpolator(m3StandardInterpolator)
                    .withEndAction {
                        nytBackCornerRadiusPx = 0f
                        nytBackSwipeEdge = 0
                        page.elevation = 0f
                        page.invalidateOutline()
                    }
                    .start()
            }
        }

        override fun handleOnBackPressed() {
            if (nytLoginClosing) return
            val page = nytLoginPage
            val wv = nytLoginWebView
            if (wv != null && wv.canGoBack()) {
                wv.goBack()
                wv.animate()
                    .scaleX(1f)
                    .scaleY(1f)
                    .translationX(0f)
                    .alpha(1f)
                    .setDuration(180L)
                    .setInterpolator(m3StandardInterpolator)
                    .start()
                if (page != null && (page.scaleX != 1f || page.translationX != 0f)) {
                    page.animate()
                        .scaleX(1f)
                        .scaleY(1f)
                        .translationX(0f)
                        .alpha(1f)
                        .setDuration(180L)
                        .setInterpolator(m3StandardInterpolator)
                        .withEndAction {
                            nytBackCornerRadiusPx = 0f
                            page.elevation = 0f
                            page.invalidateOutline()
                        }
                        .start()
                }
            } else {
                wv?.animate()?.cancel()
                wv?.scaleX = 1f
                wv?.scaleY = 1f
                wv?.translationX = 0f
                wv?.alpha = 1f
                val edge = nytBackSwipeEdge
                nytBackSwipeEdge = 0
                page?.elevation = 0f
                closeNytLoginPage(animated = true, swipeEdge = edge)
            }
        }
    }

    private val updateInProgress = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile private var startupNytSyncInFlight = false
    private var startupNytSyncCompletedAt = 0L
    private var isFreshLaunchInstance = false
    private var launchedExternalNytApp = false

    private fun runDeferredStartupMaintenance(isFreshOpen: Boolean) {
        if (!deferredStartupRan.compareAndSet(false, true)) return
        val appCtx = applicationContext
        Thread {
            runCatching { DailyRefreshWorker.refreshAndSchedule(appCtx, preloadInitialDelayMs = 10_000L) }
            runCatching { AutoBackup.schedule(appCtx) }
            runCatching { GameRecheck.schedule(appCtx) }
            runCatching { CatalogLinkChecker.schedule(appCtx) }
            runCatching { UpdateCheck.scheduleHourlyIfEnabled(appCtx) }
            if (isFreshOpen) {
                runCatching {
                    val current = runCatching {
                        appCtx.packageManager.getPackageInfo(appCtx.packageName, 0).versionName
                    }.getOrNull().orEmpty()
                    val updateJson = UpdateCheck.runBackgroundCheck(appCtx, current, fromStartup = true)
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) {
                            runJs("window.onUpdateCheckResult && window.onUpdateCheckResult(${jsSafeJson(updateJson)})")
                        }
                    }
                }
            }
        }.start()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        CrashLog.install(this)
        stateStore = HubStateStore(File(filesDir, HubStateStore.FILE_NAME), onWriteResult = { ok ->
            // Writer thread: tell the hub that saving is failing (e.g. storage full), or works again.
            runOnUiThread { runJs("window.onHubSaveResult && window.onHubSaveResult($ok)") }
        })
        Notifier.ensureChannel(this)
        val appCtx = applicationContext
        val isFreshOpen = savedInstanceState == null
        isFreshLaunchInstance = isFreshOpen
        lastFontScale = resources.configuration.fontScale
        savedInstanceState?.getString("pendingBackupPath")?.let { path ->
            val f = File(path)
            if (f.exists()) pendingBackupFile.compareAndSet(null, f)
        }
        savedInstanceState?.getString("pendingCsvPath")?.let { path ->
            val f = File(path)
            if (f.exists()) pendingCsvFile.compareAndSet(null, f)
        }
        if (isFreshOpen) {
            // Check NYT cookie & run startup NYT sync strictly off the UI thread without holding the launch cover.
            Thread {
                runCatching { UpdateInstaller.clearDownloads(appCtx) }
                if (!NytGamesSync.autoSyncEnabled(appCtx) || !NytGamesSync.hasSavedNytSessionHint(appCtx) || !NytGamesSync.isSignedIn()) return@Thread
                startupNytSyncInFlight = true
                val json = try {
                    val outcome = NytGamesSync.syncRecent(appCtx, force = true)
                    outcome.toJson {
                        put("auto", true)
                        put("fromStartup", true)
                        put("status", JSONObject(NytGamesSync.statusJson(appCtx)))
                    }
                } catch (_: Throwable) {
                    null
                } finally {
                    startupNytSyncInFlight = false
                }
                if (json != null) {
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        startupNytSyncCompletedAt = SystemClock.elapsedRealtime()
                        runJs("window.onNytSyncResult && window.onNytSyncResult(${jsSafeJson(json)})")
                    }
                }
            }.start()
        }

        // Edge-to-edge: draw behind the status & navigation bars.
        WindowCompat.setDecorFitsSystemWindows(window, false)
        @Suppress("DEPRECATION")
        window.statusBarColor = Color.TRANSPARENT
        @Suppress("DEPRECATION")
        window.navigationBarColor = Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isNavigationBarContrastEnforced = false
        }
        applySystemBarAppearance()
        lastSystemDark = ThemePrefs.systemIsDark(this)

        // Paint the window in the same surface colour the hub will use (wallpaper / AMOLED / Iris), so
        // there is no colour jump between the first frame and the WebView's first paint.
        surfaceColor = ThemePrefs.surfaceColor(this)
        window.setBackgroundDrawable(surfaceColor.toDrawable())

        // Accurate insets before the first layout pass (API 30+), so the page's very first frame already
        // has correct edge-to-edge padding instead of a guess that is corrected later.
        seedInitialInsets()

        scaffoldRoot = FrameLayout(this).apply {
            setBackgroundColor(surfaceColor)
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        createAndAttachWebView()

        // System bars/cutouts AND the IME so text inputs are never covered (K2).
        ViewCompat.setOnApplyWindowInsetsListener(scaffoldRoot) { _, windowInsets ->
            val sysBars = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val ime = windowInsets.getInsets(WindowInsetsCompat.Type.ime())
            val density = resources.displayMetrics.density.coerceAtLeast(1f)
            lastTopInsetDp = (sysBars.top / density).toInt()
            lastBottomInsetDp = (sysBars.bottom / density).toInt()
            lastImeVisible = ime.bottom > 0

            // Clamp bottom padding to at least sysBars.bottom whenever the IME begins opening so
            // switching CSS safe-area bottom inset to 0 never dips content behind the nav bar mid-animation.
            val bottomPadPx = if (ime.bottom > 0) maxOf(ime.bottom, sysBars.bottom) else 0
            scaffoldRoot.setPadding(sysBars.left, 0, sysBars.right, bottomPadPx)
            applyNytPageInsets()
            // applySafeAreaInsets is defined in the page <head>, so push immediately; no need to wait
            // for the page to finish loading.
            pushInsetsToWebView()
            WindowInsetsCompat.CONSUMED
        }

        setContentView(scaffoldRoot)
        holdLaunchScreen()
        onBackPressedDispatcher.addCallback(this, backCallback)
        onBackPressedDispatcher.addCallback(this, nytLoginBackCallback)

        // Only act on the launching intent the first time; a system-restored activity must not re-run it.
        if (savedInstanceState == null) handleIntent(intent)
    }

    private fun seedInitialInsets() {
        val density = resources.displayMetrics.density.coerceAtLeast(1f)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val insets = windowManager.currentWindowMetrics.windowInsets
                .getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            lastTopInsetDp = (insets.top / density).toInt()
            lastBottomInsetDp = (insets.bottom / density).toInt()
            return
        }
        @SuppressLint("DiscouragedApi", "InternalInsetResource")
        val statusBarResId = resources.getIdentifier("status_bar_height", "dimen", "android")
        if (statusBarResId > 0) {
            lastTopInsetDp = (resources.getDimensionPixelSize(statusBarResId) / density).toInt()
        }
        @SuppressLint("DiscouragedApi", "InternalInsetResource")
        val navBarResId = resources.getIdentifier("navigation_bar_height", "dimen", "android")
        if (navBarResId > 0) {
            val isCompactLandscape = resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE &&
                resources.configuration.smallestScreenWidthDp < 600
            lastBottomInsetDp = if (isCompactLandscape) 0 else (resources.getDimensionPixelSize(navBarResId) / density).toInt()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        pendingBackupFile.get()?.takeIf { it.exists() }?.let { outState.putString("pendingBackupPath", it.absolutePath) }
        pendingCsvFile.get()?.takeIf { it.exists() }?.let { outState.putString("pendingCsvPath", it.absolutePath) }
    }

    private fun View.requestHighRefreshRate() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            requestedFrameRate = View.REQUESTED_FRAME_RATE_CATEGORY_HIGH
        }
    }

    private fun applySurfaceBackgroundColor() {
        window.setBackgroundDrawable(surfaceColor.toDrawable())
        if (::scaffoldRoot.isInitialized) scaffoldRoot.setBackgroundColor(surfaceColor)
        if (::webView.isInitialized) webView.setBackgroundColor(surfaceColor)
        launchCover?.setBackgroundColor(surfaceColor)
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createAndAttachWebView() {
        pageReady = false
        if (::webView.isInitialized) {
            (webView.parent as? ViewGroup)?.removeView(webView)
        }
        webView = WebView(this).apply {
            requestHighRefreshRate()
            setBackgroundColor(surfaceColor)
            overScrollMode = View.OVER_SCROLL_NEVER
            settings.javaScriptEnabled = true
            settings.textZoom = Math.round(textZoomPercent * resources.configuration.fontScale).coerceIn(75, 220)
            // No Android scroll bar on the right while scrolling (1.5.1).
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            // The hub UI only ever loads from packaged assets (keep standard WebView cache intact — P1).
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            webChromeClient = WebChromeClient()
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    val uri = request?.url ?: return true
                    // Only our own packaged page may load in this WebView (it holds the JS bridge).
                    if (uri.toString().startsWith(ASSET_PREFIX)) return false
                    val scheme = uri.scheme?.lowercase(Locale.US)
                    if (scheme == "http" || scheme == "https") {
                        launchGame("external", uri.host ?: "Daily Game", uri.toString())
                        return true
                    }
                    openExternal(uri)
                    return true
                }

                /**
                 * Serves game icons from the on-device favicon cache (downloading each once). Runs on a
                 * WebView background thread, so blocking I/O here is fine.
                 */
                override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                    val url = request?.url ?: return null
                    val scheme = url.scheme?.lowercase(Locale.US)
                    if (url.host != FaviconCache.INTERCEPT_HOST) {
                        return if (scheme == "http" || scheme == "https") {
                            WebResourceResponse("text/plain", "utf-8", 403, "Forbidden", emptyMap(), ByteArrayInputStream(ByteArray(0)))
                        } else null
                    }
                    val src = url.getQueryParameter("src").orEmpty()
                    val icon = faviconCache.load(src)
                        ?: return WebResourceResponse("text/plain", "utf-8", 404, "Not Found", emptyMap(), ByteArrayInputStream(ByteArray(0)))
                    return WebResourceResponse(
                        icon.mimeType, null, 200, "OK",
                        mapOf("Cache-Control" to "max-age=31536000", "Access-Control-Allow-Origin" to "*"),
                        ByteArrayInputStream(icon.bytes)
                    )
                }

                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                    pageReady = false
                    setBackIntercept(false)
                }

                override fun onPageCommitVisible(view: WebView?, url: String?) {
                    if (url != null && url.startsWith(ASSET_PREFIX)) pushEdgeToEdgeAndDynamicThemeToWebView()
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    // Fallback only: the page normally signals readiness earlier via AndroidBridge.onHubReady().
                    if (url != null && url.startsWith(ASSET_PREFIX)) markPageReady()
                }

                override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                    val crashed = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && detail?.didCrash() == true
                    val crashAppCtx = applicationContext
                    val crashMsg = if (crashed) "The hub page crashed (WebView renderer)." else "The hub page was stopped to free memory (WebView renderer)."
                    Thread { runCatching { CrashLog.append(crashAppCtx, crashMsg) } }.start()
                    // Clean up auxiliary WebViews sharing the renderer process so no dangling views remain.
                    dismissNytLoginDialog(notifyJs = false)
                    scrapePageRenderer?.cancel()
                    scrapePageRenderer = null
                    backgroundPageRenderer?.cancel()
                    backgroundPageRenderer = null
                    gamePrewarmer?.destroy()
                    gamePrewarmer = null
                    // Recover gracefully if the OS kills the WebView renderer process under low memory (K5),
                    // but stop if it crashes twice within 60s so we don't loop infinitely.
                    (view?.parent as? ViewGroup)?.removeView(view)
                    runCatching { view?.destroy() }
                    val now = SystemClock.elapsedRealtime()
                    val repeatedCrash = crashed && lastHubRendererGoneAt > 0L && now - lastHubRendererGoneAt < HUB_RENDERER_CRASH_WINDOW_MS
                    if (crashed) lastHubRendererGoneAt = now
                    if (repeatedCrash || isFinishing || isDestroyed) {
                        if (!isFinishing) finish()
                        return true
                    }
                    createAndAttachWebView()
                    if (!lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) {
                        webView.onPause()
                    }
                    return true
                }
            }
            addJavascriptInterface(AndroidBridge(), "AndroidBridge")
        }

        scaffoldRoot.addView(
            webView,
            0,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
        )
        webView.loadUrl(ASSET_PREFIX + "index.html")
    }

    /** Main thread. Idempotent: called from AndroidBridge.onHubReady() and, as a fallback, onPageFinished. */
    private fun markPageReady() {
        if (pageReady || isFinishing || isDestroyed) return
        pageReady = true
        pushEdgeToEdgeAndDynamicThemeToWebView()
        val queued = pendingJs.toList()
        pendingJs.clear()
        queued.forEach { webView.evaluateJavascript(it, null) }
        revealHub()
    }

    /** Lifts the launch cover once WebView tab warmup has finished (never blocked on network NYT sync). */
    private fun maybeRevealHub() {
        if (!pageReady || isFinishing || isDestroyed) return
        if (!warmupStarted) {
            revealHub()
            return
        }
        if (warmupDone) {
            liftLaunchCover()
        }
    }

    /**
     * Keeps the launch screen up (no frame of this activity is drawn) until [revealHub]. The page loads
     * and runs meanwhile; only drawing waits. A cover in the surface colour goes over the WebView for the
     * moment between allowing drawing and the WebView's first frame of the hub.
     */
    private fun holdLaunchScreen() {
        launchHeld = true
        launchCover = View(this).apply { setBackgroundColor(surfaceColor); isClickable = true }
        scaffoldRoot.addView(launchCover, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        val content = findViewById<View>(android.R.id.content)
        content.viewTreeObserver.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                if (launchHeld) return false
                content.viewTreeObserver.removeOnPreDrawListener(this)
                return true
            }
        })
        // Hard upper bound on the launch screen, whatever the page does.
        val holdCap = Runnable {
            warmupDone = true
            releaseLaunchScreen()
            removeLaunchCover()
        }
        maxLaunchHoldRunnable = holdCap
        content.postDelayed(holdCap, MAX_LAUNCH_HOLD_MS)
    }

    private fun releaseLaunchScreen() {
        if (!launchHeld) return
        launchHeld = false
        findViewById<View>(android.R.id.content)?.invalidate()
    }

    /**
     * The hub has drawn its cards (onHubReady): let the activity draw, and lift the cover once the WebView's
     * frame is ready. 1.8.11: first, under the cover, the page slides to each of the other pages and back
     * once (warmUnderCover in the page). The first slides after the app starts were slow to draw (stalls of
     * up to half a second on the test emulator, the first swipe after opening the app on a phone); after
     * that rehearsal, nobody sees them.
     */
    private fun revealHub() {
        if (!launchHeld && launchCover == null) return
        releaseLaunchScreen()
        val cover = launchCover ?: return
        if (launchingDirectToGame) {
            warmupStarted = true
            warmupDone = true
            maybeRevealHub()
            return
        }
        if (!warmupStarted) {
            warmupStarted = true
            // Whatever happens, warmup finishes within this.
            val warmupCap = Runnable {
                warmupDone = true
                maybeRevealHub()
            }
            maxWarmupRunnable = warmupCap
            cover.postDelayed(warmupCap, MAX_WARMUP_MS)
            webView.evaluateJavascript("window.warmUnderCover ? (warmUnderCover(), 'started') : 'no'") { r ->
                if (r != "\"started\"") {
                    warmupDone = true
                    maybeRevealHub()
                }
            }
            return
        }
        maybeRevealHub()
    }

    private var warmupStarted = false
    private var warmupDone = false

    /** Lifts the launch cover once the WebView's next frame is ready. */
    private fun liftLaunchCover() {
        val cover = launchCover ?: return
        val done = { removeLaunchCover() }
        if (androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.VISUAL_STATE_CALLBACK)) {
            runCatching { androidx.webkit.WebViewCompat.postVisualStateCallback(webView, 1) { done() } }.onFailure { done() }
            // In case the callback never comes (e.g. the renderer restarted).
            cover.postDelayed(done, 250)
        } else {
            cover.postDelayed(done, 80)
        }
    }

    private fun removeLaunchCover() {
        launchingDirectToGame = false
        val cover = launchCover ?: return
        launchCover = null
        maxWarmupRunnable?.let { cover.removeCallbacks(it) }
        maxWarmupRunnable = null
        maxLaunchHoldRunnable?.let { findViewById<View>(android.R.id.content)?.removeCallbacks(it) }
        maxLaunchHoldRunnable = null
        cover.isClickable = false
        cover.animate()
            .alpha(0f)
            .setDuration(120L)
            .withEndAction { (cover.parent as? ViewGroup)?.removeView(cover) }
            .start()
        val appCtx = applicationContext
        if (::webView.isInitialized) {
            runCatching { PageCache.cacheUserAgent(appCtx, webView.settings.userAgentString) }
        }
        prewarmer().markLaunchCoverRemoved()
        // Defer background warmup & WorkManager/update checks until well after the user's initial
        // swipes or Settings taps after launch so the first several seconds have zero contention.
        scaffoldRoot.postDelayed({
            if (GamePrefs.blockAds(appCtx)) AdBlocker.warmUp(appCtx)
            else Thread { PublicSuffix.ensureLoaded(appCtx) }.start()
        }, 2_200L)
        val freshOpen = isFreshLaunchInstance
        isFreshLaunchInstance = false
        scaffoldRoot.postDelayed({
            runDeferredStartupMaintenance(freshOpen)
        }, 6_000L)
        if (!isFinishing && !isDestroyed && lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) {
            schedulePrewarmerWhenQuiet(3_000L)
            val justSyncedAtStartup = startupNytSyncInFlight || (
                startupNytSyncCompletedAt > 0L &&
                    (SystemClock.elapsedRealtime() - startupNytSyncCompletedAt) < 5_000L
                )
            if (!justSyncedAtStartup) {
                runJs("window.onHubResumedForSync && window.onHubResumedForSync()")
            }
        }
    }

    @Volatile
    private var lastHubTouchRealtimeMs: Long = 0L
    private var pendingPrewarmerRunnable: Runnable? = null

    private fun schedulePrewarmerWhenQuiet(delayMs: Long) {
        if (!::scaffoldRoot.isInitialized) return
        pendingPrewarmerRunnable?.let { scaffoldRoot.removeCallbacks(it) }
        val r = object : Runnable {
            override fun run() {
                if (isFinishing || isDestroyed || !lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) return
                val sinceTouch = SystemClock.elapsedRealtime() - lastHubTouchRealtimeMs
                if (sinceTouch in 0L..1_799L) {
                    scaffoldRoot.postDelayed(this, (1_850L - sinceTouch).coerceAtLeast(450L))
                    return
                }
                pendingPrewarmerRunnable = null
                prewarmer().onHubResumed()
            }
        }
        pendingPrewarmerRunnable = r
        scaffoldRoot.postDelayed(r, delayMs)
    }

    private fun setBackIntercept(enabled: Boolean) {
        backCallback.isEnabled = enabled
    }

    private fun handleAppBackPress() {
        if (!pageReady || !::webView.isInitialized) {
            leaveViaSystemBack()
            return
        }
        // Let the page close modals / return to the dashboard before leaving the app.
        webView.evaluateJavascript("(window.handleBackPress ? window.handleBackPress() : false)") { result ->
            if (result != "true") leaveViaSystemBack()
        }
    }

    /** Nothing left to close: hand Back to the system (moves the task to the background on Android 12+). */
    private fun leaveViaSystemBack() {
        backCallback.isEnabled = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && isTaskRoot) {
            moveTaskToBack(true)
            return
        }
        onBackPressedDispatcher.onBackPressed()
    }

    private fun pushInsetsToWebView() {
        if (!::webView.isInitialized) return
        val effectiveBottomDp = if (lastImeVisible) 0 else lastBottomInsetDp
        webView.evaluateJavascript(
            "window.applySafeAreaInsets && window.applySafeAreaInsets($lastTopInsetDp, $effectiveBottomDp, $lastImeVisible)",
            null
        )
    }

    /** Dark status / navigation bar icons on the light theme, light icons on the dark one. */
    private fun applySystemBarAppearance() {
        val light = ThemePrefs.isLight(this)
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = light
            isAppearanceLightNavigationBars = light
        }
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        if (newConfig.fontScale != lastFontScale) {
            lastFontScale = newConfig.fontScale
            if (::webView.isInitialized) {
                webView.settings.textZoom = Math.round(textZoomPercent * lastFontScale).coerceIn(75, 220)
            }
        }
        // The phone switched between light and dark (uiMode is handled here, not by recreating).
        val dark = ThemePrefs.systemIsDark(this)
        if (dark != lastSystemDark) {
            lastSystemDark = dark
            applySystemBarAppearance()
            surfaceColor = ThemePrefs.surfaceColor(this)
            applySurfaceBackgroundColor()
            refreshNytLoginOverlayColors()
            runJs("window.onSystemThemeChanged && window.onSystemThemeChanged($dark)")
            pushEdgeToEdgeAndDynamicThemeToWebView()
        }
    }

    private fun refreshNytLoginOverlayColors() {
        val page = nytLoginPage ?: return
        val topBar = nytLoginTopBar ?: return
        val wv = nytLoginWebView ?: return
        val light = ThemePrefs.isLight(this)
        val amoled = !light && ThemePrefs.isAmoled(this)
        val bg = if (amoled) Color.BLACK else ThemePrefs.surfaceColor(this)
        val titleFg = if (light) Color.rgb(28, 27, 31) else Color.WHITE
        val iconFg = if (light) Color.rgb(73, 69, 79) else Color.rgb(214, 218, 227)
        val backBtnBg = if (amoled) Color.rgb(24, 24, 30) else if (light) Color.rgb(236, 230, 242) else Color.rgb(38, 35, 48)
        page.setBackgroundColor(bg)
        topBar.setBackgroundColor(bg)
        wv.setBackgroundColor(bg)
        nytLoginTitleView?.setTextColor(titleFg)
        nytLoginBackBtn?.apply {
            imageTintList = ColorStateList.valueOf(iconFg)
            val circle = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(backBtnBg)
            }
            background = android.graphics.drawable.InsetDrawable(circle, dpInt(5f))
        }
        val baseObj = runCatching {
            val raw = nytLoginThemeJson
            if (raw.isNullOrBlank()) JSONObject() else JSONObject(raw)
        }.getOrDefault(JSONObject())
        baseObj.put("light", light).put("amoled", amoled).put("surface", String.format(Locale.US, "#%06X", 0xFFFFFF and bg))
        val updatedJson = baseObj.toString()
        nytLoginThemeJson = updatedJson
        val script = NytGamesSync.buildLoginThemeScript(updatedJson)
        runCatching { wv.evaluateJavascript(script, null) }
    }
    private var lastSystemDark: Boolean? = null

    private fun pushEdgeToEdgeAndDynamicThemeToWebView() {
        if (!::webView.isInitialized) return
        val paletteJson = extractDeviceWallpaperPalette().toString()
        pushInsetsToWebView()
        webView.evaluateJavascript(
            "window.applyDeviceDynamicColors && window.applyDeviceDynamicColors(${jsSafeJson(paletteJson)});",
            null
        )
    }

    /**
     * Android 12+ (API 31+) Material You wallpaper colours from the system tonal palettes.
     * Locale.US keeps hex digits ASCII in Arabic/Persian locales (K7).
     */
    private fun extractDeviceWallpaperPalette(): JSONObject {
        val obj = JSONObject()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            fun hex(resId: Int): String = String.format(Locale.US, "#%06X", 0xFFFFFF and getColor(resId))
            try {
                obj.put("surface", hex(android.R.color.system_neutral1_900))
                obj.put("containerLow", hex(android.R.color.system_neutral1_800))
                obj.put("container", hex(android.R.color.system_neutral2_800))
                obj.put("containerHigh", hex(android.R.color.system_neutral2_700))
                obj.put("containerHighest", hex(android.R.color.system_neutral2_600))
                obj.put("primary", hex(android.R.color.system_accent1_200))
                obj.put("onPrimary", hex(android.R.color.system_accent1_800))
                obj.put("primaryContainer", hex(android.R.color.system_accent1_700))
                obj.put("onPrimaryContainer", hex(android.R.color.system_accent1_100))
                obj.put("secondaryContainer", hex(android.R.color.system_accent2_700))
                obj.put("tertiary", hex(android.R.color.system_accent3_200))
                obj.put("tertiaryContainer", hex(android.R.color.system_accent3_700))
                // Light-theme tones of the same wallpaper palette.
                obj.put("light", JSONObject().apply {
                    put("surface", hex(android.R.color.system_neutral1_10))
                    put("containerLow", hex(android.R.color.system_neutral1_50))
                    put("container", hex(android.R.color.system_neutral2_50))
                    put("containerHigh", hex(android.R.color.system_neutral2_100))
                    put("containerHighest", hex(android.R.color.system_neutral2_200))
                    put("primary", hex(android.R.color.system_accent1_600))
                    put("onPrimary", hex(android.R.color.system_accent1_0))
                    put("primaryContainer", hex(android.R.color.system_accent1_100))
                    put("onPrimaryContainer", hex(android.R.color.system_accent1_900))
                    put("secondaryContainer", hex(android.R.color.system_accent2_100))
                    put("tertiary", hex(android.R.color.system_accent3_600))
                    put("tertiaryContainer", hex(android.R.color.system_accent3_100))
                })
            } catch (e: Exception) {
                // Fall back to the default Iris tokens if system tonal resources are unavailable.
            }
        }
        return obj
    }

    /**
     * Set when the hub itself opens something on top (the game player, a file picker, the share
     * sheet, the installer): changing the launcher entry then would close that screen (Android
     * removes a task whose launcher entry was just disabled), so the icon waits for a real exit.
     */
    private var coveredByOwnScreen = false

    // Every startActivity / ActivityResultLauncher.launch from the hub comes through here.
    override fun startActivityForResult(intent: Intent, requestCode: Int, options: Bundle?) {
        coveredByOwnScreen = true
        try {
            super.startActivityForResult(intent, requestCode, options)
        } catch (t: Throwable) {
            coveredByOwnScreen = false
            throw t
        }
    }

    override fun onStart() {
        super.onStart()
        coveredByOwnScreen = false
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) coveredByOwnScreen = false
    }

    override fun onStop() {
        super.onStop()
        stateStore.flushBlocking(450L)
        // If the user closes the app before the 6s post-launch maintenance timer ran, arm reset schedules now.
        runDeferredStartupMaintenance(isFreshOpen = false)
        // Swap the launcher icon off the main thread once the user has left the app.
        if (!isChangingConfigurations && !coveredByOwnScreen) {
            AppIcon.applyAsync(applicationContext)
        }
    }

    override fun onPause() {
        super.onPause()
        scrapePageRenderer?.cancel()
        gamePrewarmer?.pauseAndStop()
        nytLoginWebView?.onPause()
        // The hub writes its state at a quiet moment (1.8.6): leaving the app writes what's waiting now.
        // Wait for __flushPendingSave's JS callback (bounded by 150ms) before pausing V8 timers.
        if (::webView.isInitialized) {
            val wv = webView
            var paused = false
            val pauseIfStillBackgrounded = Runnable {
                if (!paused) {
                    paused = true
                    stateStore.flushAsync()
                    if (!isDestroyed && !lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) {
                        runCatching { wv.onPause() }
                    }
                }
            }
            wv.postDelayed(pauseIfStillBackgrounded, 150L)
            runCatching {
                wv.evaluateJavascript("window.__flushPendingSave && window.__flushPendingSave()") {
                    wv.removeCallbacks(pauseIfStillBackgrounded)
                    pauseIfStillBackgrounded.run()
                }
            }.onFailure {
                wv.removeCallbacks(pauseIfStillBackgrounded)
                pauseIfStillBackgrounded.run()
            }
        }
        // Make sure already-queued hub state reaches disk before the process can be killed.
        stateStore.flushAsync()
    }

    override fun onResume() {
        super.onResume()
        coveredByOwnScreen = false
        current = java.lang.ref.WeakReference(this)
        nytLoginWebView?.onResume()
        if (::webView.isInitialized) {
            webView.onResume()
            // The wallpaper (and so the Material You palette) may have changed while we were away, and
            // notifications may have been switched on/off in Android Settings.
            if (pageReady) {
                pushEdgeToEdgeAndDynamicThemeToWebView()
                pushNotificationStatus()
                runCatching {
                    bgSyncExecutor.execute {
                        cachedAutoBackupStatusJson = AutoBackup.statusJson(applicationContext)
                    }
                }
                if (launchCover == null) {
                    schedulePrewarmerWhenQuiet(1_400L)
                    if (launchedExternalNytApp) {
                        launchedExternalNytApp = false
                        if (NytGamesSync.hasSavedNytSessionHint(applicationContext) && NytGamesSync.isSignedIn() && NytGamesSync.autoSyncEnabled(applicationContext)) {
                            triggerNytSyncAsync(force = true, source = "resume")
                        } else {
                            runJs("window.onHubResumedForSync && window.onHubResumedForSync()")
                        }
                    } else {
                        runJs("window.onHubResumedForSync && window.onHubResumedForSync()")
                    }
                }
            }
        }
        if (::scaffoldRoot.isInitialized) {
            scaffoldRoot.post {
                if (!isFinishing && !isDestroyed) consumeInterruptedGameSession(interruptedByIntent = false)
            }
        }
    }

    private fun consumeInterruptedGameSession(interruptedByIntent: Boolean = false) {
        InFlightGameSession.consumeAsync(applicationContext) { snap ->
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (snap.earlierJson.isNotBlank()) {
                    val arr = runCatching { JSONArray(snap.earlierJson) }.getOrNull()
                    if (arr != null) {
                        runJs("window.onReturnFromEarlierGames && window.onReturnFromEarlierGames(${jsSafeJson(arr.toString())})")
                    }
                }
                val interrupted = interruptedByIntent || snap.isStale()
                runJs(
                    "window.onReturnFromGame(${jsQuote(snap.gameId)}, ${snap.openLog}, ${snap.elapsedMs}, " +
                        "${jsQuote(snap.shareText)}, ${snap.openedAt}, { confirmed: ${snap.shareConfirmed}, interrupted: $interrupted, effectiveUrl: ${jsQuote(snap.effectiveUrl)} })"
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    /**
     * The pending backup lives only in a cache file (never in the saved-instance Bundle, which is
     * limited to ~1 MB and would throw TransactionTooLargeException for large histories).
     */
    private fun handleExportResult(uri: Uri?) {
        val tempFile = pendingBackupFile.getAndSet(null)
        if (uri == null || tempFile == null) {
            runCatching { tempFile?.delete() }
            val reason = if (uri == null) "'cancelled'" else "'io_error'"
            runJs("window.onBackupFileSaved && window.onBackupFileSaved(false, $reason)")
            return
        }
        Executors.newSingleThreadExecutor().apply {
            execute {
                val ok = try {
                    if (!tempFile.exists() || tempFile.length() == 0L) {
                        false
                    } else {
                        // Some document providers reject "wt"; the file is newly created, so "w" is equivalent.
                        (runCatching { contentResolver.openOutputStream(uri, "wt") }.getOrNull()
                            ?: contentResolver.openOutputStream(uri, "w"))?.use { out ->
                            tempFile.inputStream().use { it.copyTo(out) }
                            out.flush()
                            true
                        } ?: false
                    }
                } catch (e: Exception) {
                    false
                } finally {
                    runCatching { tempFile.delete() }
                }
                if (!ok) {
                    runCatching { android.provider.DocumentsContract.deleteDocument(contentResolver, uri) }
                        .onFailure { runCatching { contentResolver.delete(uri, null, null) } }
                }
                val reason = if (ok) "null" else "'io_error'"
                runOnUiThread { runJs("window.onBackupFileSaved && window.onBackupFileSaved($ok, $reason)") }
            }
            shutdown()
        }
    }

    private fun handleImportResult(uri: Uri?) {
        if (uri == null) {
            runJs("window.onBackupFileImported && window.onBackupFileImported(\"\")")
            return
        }
        Executors.newSingleThreadExecutor().apply {
            execute {
                // Cap the size so picking a huge file by mistake can't exhaust memory.
                val content = try {
                    contentResolver.openInputStream(uri)?.use { input ->
                        val out = java.io.ByteArrayOutputStream()
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            out.write(buf, 0, n)
                            if (out.size() > MAX_IMPORT_BYTES) throw BackupTooLargeException()
                        }
                        out.toString(Charsets.UTF_8.name())
                    } ?: ""
                } catch (e: BackupTooLargeException) {
                    runOnUiThread {
                        runJs("window.showToast && showToast('Backup too large', 'That file is over 50 MB, so it can\\'t be a Dailies backup.', 'indigo')")
                    }
                    return@execute
                } catch (e: Throwable) {
                    // IOException, or OutOfMemoryError on a huge file: report it, never crash.
                    showImportError("Could not read that file")
                    return@execute
                }
                deliverImportToHub(content)
            }
            shutdown()
        }
    }

    private fun showImportError(title: String) {
        runOnUiThread {
            runJs("window.showToast && showToast(${jsQuote(title)}, 'The backup could not be imported. Your current data was not changed.', 'indigo')")
        }
    }

    /**
     * Hands an imported backup to the hub in slices: one evaluateJavascript() call with the whole
     * (up to 50 MB) file quoted into its source could run out of memory and crash the app.
     */
    private fun deliverImportToHub(content: String) {
        try {
            val chunks = ArrayList<String>((content.length / IMPORT_CHUNK_CHARS) + 1)
            var i = 0
            while (i < content.length) {
                var end = minOf(content.length, i + IMPORT_CHUNK_CHARS)
                // Never split a surrogate pair across two slices.
                if (end < content.length && Character.isHighSurrogate(content[end - 1])) end -= 1
                chunks.add(jsQuote(content.substring(i, end)))
                i = end
            }
            runOnUiThread {
                try {
                    runJs("window.__dailiesImportBegin && window.__dailiesImportBegin()")
                    chunks.forEach { runJs("window.__dailiesImportChunk && window.__dailiesImportChunk($it)") }
                    chunks.clear()
                    runJs("window.__dailiesImportEnd ? window.__dailiesImportEnd() : (window.onBackupFileImported && window.onBackupFileImported(\"\"))")
                } catch (e: Throwable) {
                    runJs("window.__dailiesImportAbort && window.__dailiesImportAbort()")
                    showImportError("Backup too large to import")
                }
            }
        } catch (e: Throwable) {
            showImportError("Backup too large to import")
        }
    }

    override fun onDestroy() {
        pendingPrewarmerRunnable?.let {
            if (::scaffoldRoot.isInitialized) scaffoldRoot.removeCallbacks(it)
        }
        pendingPrewarmerRunnable = null
        geminiScopeRef?.cancel()
        geminiScopeRef = null
        geminiHelper?.close()
        geminiHelper = null
        dismissNytLoginDialog(notifyJs = false)
        if (isFinishing) {
            pendingBackupFile.getAndSet(null)?.let { runCatching { it.delete() } }
            pendingCsvFile.getAndSet(null)?.let { runCatching { it.delete() } }
        }
        scrapePageRenderer?.cancel()
        scrapePageRenderer = null
        backgroundPageRenderer?.cancel()
        backgroundPageRenderer = null
        gamePrewarmer?.destroy()
        gamePrewarmer = null
        if (faviconCacheDelegate.isInitialized()) faviconCache.shutdown()
        scrapeExecutor.shutdownNow()
        latestPendingGamesSync.getAndSet(null)?.let { pending ->
            val app = applicationContext
            runCatching {
                bgSyncExecutor.execute {
                    runCatching { GameStore.sync(app, pending) }
                    runCatching { DailyRefreshWorker.refreshAndSchedule(app) }
                }
            }
        }
        bgSyncExecutor.shutdown()
        if (::webView.isInitialized) {
            (webView.parent as? ViewGroup)?.removeView(webView)
            webView.destroy()
        }
        if (::stateStore.isInitialized) {
            if (isFinishing) {
                stateStore.flush()
                stateStore.close()
            } else {
                stateStore.flushAsync()
            }
        }
        super.onDestroy()
    }

    private fun dpFloat(v: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)

    private fun dpInt(v: Float): Int = dpFloat(v).toInt()

    private fun applyNytPageInsets() {
        val page = nytLoginPage ?: return
        val topBar = nytLoginTopBar ?: return
        val topPx = dpInt(lastTopInsetDp.toFloat())
        val bottomPx = if (lastImeVisible) 0 else dpInt(lastBottomInsetDp.toFloat())
        val barHeight = topPx + dpInt(52f)
        topBar.setPadding(dpInt(11f), topPx, dpInt(16f), 0)
        val lp = topBar.layoutParams
        if (lp != null && lp.height != barHeight) {
            lp.height = barHeight
            topBar.layoutParams = lp
        }
        page.setPadding(0, 0, 0, bottomPx)
    }

    private fun dismissNytLoginDialog(notifyJs: Boolean = true) {
        val page = nytLoginPage
        val wv = nytLoginWebView
        nytLoginPage = null
        nytLoginTopBar = null
        nytLoginWebView = null
        nytLoginTitleView = null
        nytLoginBackBtn = null
        nytLoginThemeJson = null
        nytLoginClosing = false
        nytBackCornerRadiusPx = 0f
        nytBackSwipeEdge = 0
        nytBackStepMode = false
        nytLoginBackCallback.isEnabled = false
        if (::webView.isInitialized) {
            webView.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
            webView.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        }
        if (page != null) {
            page.elevation = 0f
            page.animate().cancel()
            (page.parent as? ViewGroup)?.removeView(page)
        }
        if (wv != null) {
            wv.animate().cancel()
            (wv.parent as? ViewGroup)?.removeView(wv)
            runCatching { wv.stopLoading(); wv.destroy() }
        }
        if (notifyJs && page != null && !isFinishing && !isDestroyed) {
            val appCtx = applicationContext
            Thread {
                val st = NytGamesSync.statusJson(appCtx)
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        runJs("window.onNytAuthChanged && window.onNytAuthChanged(${jsSafeJson(st)})")
                    }
                }
            }.start()
        }
    }

    private fun closeNytLoginPage(
        animated: Boolean = true,
        swipeEdge: Int = BackEventCompat.EDGE_LEFT,
        notifyJs: Boolean = true
    ) {
        val page = nytLoginPage
        if (page == null) {
            dismissNytLoginDialog(notifyJs = notifyJs)
            return
        }
        if (!animated || isFinishing || isDestroyed) {
            dismissNytLoginDialog(notifyJs = notifyJs)
            return
        }
        if (nytLoginClosing) return
        nytLoginClosing = true
        nytLoginBackCallback.isEnabled = false
        page.isClickable = false
        nytLoginWebView?.isEnabled = false
        val dir = if (swipeEdge == BackEventCompat.EDGE_RIGHT) -1f else 1f
        page.animate().cancel()
        page.animate()
            .translationX(dir * dpFloat(72f))
            .scaleX(0.88f)
            .scaleY(0.88f)
            .alpha(0f)
            .setDuration(165L)
            .setInterpolator(m3StandardInterpolator)
            .withEndAction { dismissNytLoginDialog(notifyJs = notifyJs) }
            .start()
    }

    private fun triggerNytSyncAsync(force: Boolean, source: String? = null) {
        val appCtx = applicationContext
        Thread {
            val json = try {
                val outcome = NytGamesSync.syncRecent(appCtx, force = force)
                outcome.toJson {
                    put("force", force)
                    if (!source.isNullOrEmpty()) put("source", source)
                    put("status", JSONObject(NytGamesSync.statusJson(appCtx)))
                }
            } catch (t: Throwable) {
                runCatching { CrashLog.append(appCtx, "NYT sync failed: ${t.javaClass.simpleName}") }
                JSONObject()
                    .put("ok", false)
                    .put("message", "Couldn't sync NYT Games right now.")
                    .put("force", force)
                    .apply {
                        if (!source.isNullOrEmpty()) put("source", source)
                        runCatching { put("status", JSONObject(NytGamesSync.statusJson(appCtx))) }
                    }
                    .toString()
            }
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    runJs("window.onNytSyncResult && window.onNytSyncResult(${jsSafeJson(json)})")
                }
            }
        }.start()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun openNytLoginPage(themeJson: String? = null) {
        if (isFinishing || isDestroyed || !::scaffoldRoot.isInitialized) return
        if (nytLoginPage != null && !nytLoginClosing) return
        dismissNytLoginDialog(notifyJs = false)

        val themeObj = runCatching {
            if (themeJson.isNullOrBlank()) null else JSONObject(themeJson)
        }.getOrNull()
        val light = themeObj?.optBoolean("light", ThemePrefs.isLight(this)) ?: ThemePrefs.isLight(this)
        val amoled = !light && (themeObj?.optBoolean("amoled", ThemePrefs.isAmoled(this)) ?: ThemePrefs.isAmoled(this))
        val highContrast = themeObj?.optBoolean("highContrast", false) ?: false
        val gold = themeObj?.optBoolean("gold", false) ?: false
        val ruby = themeObj?.optBoolean("ruby", false) ?: false
        val savedColors = ThemePrefs.playerColors(this)

        val pageBg = when {
            amoled -> Color.BLACK
            else -> ThemePrefs.parseColor(themeObj?.optString("surface")) ?: ThemePrefs.surfaceColor(this)
        }
        val titleFg = if (light) Color.rgb(28, 27, 31) else Color.WHITE
        val accentFg = ThemePrefs.parseColor(themeObj?.optString("primary"))
            ?: savedColors["primary"]
            ?: if (light) Color.rgb(88, 70, 170) else Color.rgb(188, 178, 255)
        val primaryContainerColor = ThemePrefs.parseColor(themeObj?.optString("primaryContainer"))
            ?: savedColors["primaryContainer"]
        val backBtnBg = ThemePrefs.parseColor(themeObj?.optString("backBtnBg"))
            ?.takeIf { Color.alpha(it) > 0 }
            ?: when {
                amoled -> {
                    val base = Color.rgb(11, 11, 16)
                    val tint = primaryContainerColor ?: accentFg
                    val weight = if (primaryContainerColor != null) 0.26f else 0.14f
                    Color.rgb(
                        (Color.red(base) * (1f - weight) + Color.red(tint) * weight).toInt().coerceIn(0, 255),
                        (Color.green(base) * (1f - weight) + Color.green(tint) * weight).toInt().coerceIn(0, 255),
                        (Color.blue(base) * (1f - weight) + Color.blue(tint) * weight).toInt().coerceIn(0, 255)
                    )
                }
                else -> ThemePrefs.parseColor(themeObj?.optString("containerHigh"))
                    ?: if (light) Color.rgb(236, 230, 242) else Color.rgb(38, 35, 48)
            }
        val backBtnIconColor = if (light) Color.rgb(73, 69, 79) else Color.rgb(214, 218, 227)
        val backBtnBorderColor = when {
            amoled && !highContrast -> Color.TRANSPARENT
            amoled && highContrast -> Color.argb(173, 255, 255, 255)
            else -> {
                val rawBorder = ThemePrefs.parseColor(themeObj?.optString("backBtnBorder"))
                    ?: ThemePrefs.parseColor(themeObj?.optString("outline"))
                if (rawBorder == null) {
                    if (highContrast) {
                        if (light) Color.argb(122, 28, 27, 31) else Color.argb(107, 255, 255, 255)
                    } else {
                        if (light) Color.argb(41, 73, 69, 79) else Color.argb(38, 255, 255, 255)
                    }
                } else if (Color.alpha(rawBorder) == 0) {
                    Color.TRANSPARENT
                } else {
                    val maxAlpha = if (highContrast) 128 else if (light) 56 else 51
                    Color.argb(
                        Color.alpha(rawBorder).coerceAtMost(maxAlpha),
                        Color.red(rawBorder),
                        Color.green(rawBorder),
                        Color.blue(rawBorder)
                    )
                }
            }
        }
        val scrollDividerColor = if (amoled) {
            Color.argb(
                104,
                (Color.red(accentFg) * 6 + 255 * 4) / 10,
                (Color.green(accentFg) * 6 + 255 * 4) / 10,
                (Color.blue(accentFg) * 6 + 255 * 4) / 10
            )
        } else if (light) {
            Color.argb(32, 28, 27, 31)
        } else {
            Color.argb(34, 255, 255, 255)
        }

        val effectiveThemeJson = JSONObject().apply {
            put("light", light)
            put("amoled", amoled)
            put("highContrast", highContrast)
            put("gold", gold)
            put("ruby", ruby)
            put("surface", String.format(Locale.US, "#%06X", 0xFFFFFF and pageBg))
            themeObj?.optString("container")?.takeIf { it.isNotBlank() }?.let { put("container", it) }
            themeObj?.optString("containerLow")?.takeIf { it.isNotBlank() }?.let { put("containerLow", it) }
            themeObj?.optString("containerHigh")?.takeIf { it.isNotBlank() }?.let { put("containerHigh", it) }
            put("primary", themeObj?.optString("primary")?.takeIf { it.isNotBlank() }
                ?: String.format(Locale.US, "#%06X", 0xFFFFFF and accentFg))
            themeObj?.optString("onPrimary")?.takeIf { it.isNotBlank() }?.let { put("onPrimary", it) }
            themeObj?.optString("primaryContainer")?.takeIf { it.isNotBlank() }?.let { put("primaryContainer", it) }
            themeObj?.optString("tertiary")?.takeIf { it.isNotBlank() }?.let { put("tertiary", it) }
            themeObj?.optString("outline")?.takeIf { it.isNotBlank() }?.let { put("outline", it) }
        }.toString()
        nytLoginThemeJson = effectiveThemeJson
        val themeScript = NytGamesSync.buildLoginThemeScript(effectiveThemeJson)

        val initialToken = NytGamesSync.currentNytSCookie()
        var completed = false

        val progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progressTintList = ColorStateList.valueOf(accentFg)
            progressBackgroundTintList = ColorStateList.valueOf(Color.TRANSPARENT)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, maxOf(2, dpInt(2f)))
        }

        val scrollDivider = View(this).apply {
            setBackgroundColor(scrollDividerColor)
            alpha = 0f
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                if (amoled) maxOf(2, dpInt(1.5f)) else maxOf(1, dpInt(1f))
            )
        }

        val hadExpiredSession = getSharedPreferences(NytGamesSync.PREFS, Context.MODE_PRIVATE)
            .getBoolean("session_expired", false)

        fun checkCompleted(currentUrl: String?): Boolean {
            if (completed) return true
            val token = NytGamesSync.currentNytSCookie() ?: return false
            val uri = currentUrl?.toUri()
            val host = uri?.host?.lowercase(Locale.US).orEmpty()
            val path = uri?.path?.lowercase(Locale.US).orEmpty()
            val landedOnNyt = (host == "www.nytimes.com" || host == "nytimes.com") &&
                !path.startsWith("/privacy") &&
                !path.startsWith("/content/help") &&
                !path.startsWith("/help") &&
                !path.startsWith("/membercenter")
            val freshToken = token != initialToken
            val validRedirect = initialToken != null && !hadExpiredSession && landedOnNyt &&
                (path.startsWith("/crosswords") || path.startsWith("/games") || path.startsWith("/puzzles"))
            if (freshToken || validRedirect) {
                completed = true
                runCatching { CookieManager.getInstance().flush() }
                NytGamesSync.markSignedIn(applicationContext)
                closeNytLoginPage(animated = true, notifyJs = false)
                val st = NytGamesSync.statusJson(applicationContext)
                runJs("window.onNytAuthChanged && window.onNytAuthChanged(${jsSafeJson(st)})")
                triggerNytSyncAsync(force = true)
                return true
            }
            return false
        }

        fun canvasBgForUrl(url: String?): Int {
            val host = url?.toUri()?.host?.lowercase(Locale.US).orEmpty()
            if (host.isEmpty() || NytGamesSync.isNytLireHost(host)) return pageBg
            return when {
                light -> Color.WHITE
                amoled -> Color.BLACK
                else -> pageBg
            }
        }

        val wvContext = object : android.view.ContextThemeWrapper(
            this,
            if (light) R.style.Theme_Dailies_Light else R.style.Theme_Dailies
        ) {
            init {
                val cfg = android.content.res.Configuration(this@HubActivity.resources.configuration)
                val nightBits = if (light) {
                    android.content.res.Configuration.UI_MODE_NIGHT_NO
                } else {
                    android.content.res.Configuration.UI_MODE_NIGHT_YES
                }
                cfg.uiMode = (cfg.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK.inv()) or nightBits
                applyOverrideConfiguration(cfg)
            }
        }

        val wv = runCatching { WebView(wvContext) }.getOrElse { WebView(this) }.apply {
            requestHighRefreshRate()
            setBackgroundColor(pageBg)
            overScrollMode = View.OVER_SCROLL_NEVER
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false
            if (WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING)) {
                runCatching { WebSettingsCompat.setAlgorithmicDarkeningAllowed(settings, false) }
            }
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.setSupportMultipleWindows(false)
            settings.javaScriptCanOpenWindowsAutomatically = false
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.userAgentString = NytGamesSync.cleanWebViewUserAgent(settings.userAgentString)
            CookieManager.getInstance().setAcceptCookie(true)
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
            if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                runCatching {
                    WebViewCompat.addDocumentStartJavaScript(
                        this,
                        themeScript,
                        setOf("*")
                    )
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                setOnScrollChangeListener { _, _, scrollY, _, _ ->
                    val targetAlpha = if (scrollY > dpInt(4f)) 1f else 0f
                    if (scrollDivider.alpha != targetAlpha) {
                        scrollDivider.animate().alpha(targetAlpha).setDuration(160L).start()
                    }
                }
            }
            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                    val uri = request?.url ?: return null
                    val path = uri.path.orEmpty()
                    if (path.startsWith(NytGamesSync.DAILIES_FONT_PATH_PREFIX)) {
                        val fileName = path.removePrefix(NytGamesSync.DAILIES_FONT_PATH_PREFIX)
                        if (fileName == "GoogleSansFlex.woff2" || fileName == "GoogleSansFlex-LatinExt.woff2") {
                            return runCatching {
                                WebResourceResponse(
                                    "font/woff2",
                                    null,
                                    200,
                                    "OK",
                                    mapOf(
                                        "Access-Control-Allow-Origin" to "*",
                                        "Cache-Control" to "public, max-age=31536000, immutable"
                                    ),
                                    assets.open("fonts/$fileName")
                                )
                            }.getOrNull()
                        }
                    }
                    return null
                }

                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    val uri = request?.url ?: return true
                    val scheme = uri.scheme?.lowercase(Locale.US)
                    if (scheme == "about" || scheme == "javascript" || scheme == "blob" || scheme == "data") {
                        return false
                    }
                    if (scheme != "https") return true
                    val host = uri.host?.lowercase(Locale.US).orEmpty()
                    if ((host == "accounts.google.com" || host.endsWith(".accounts.google.com")) &&
                        NytGamesSync.isNytLireHost(view?.url?.toUri()?.host)
                    ) {
                        return true
                    }
                    if (!SafeHttp.isAllowedWebNavigationHost(host)) return true
                    val path = uri.path?.lowercase(Locale.US).orEmpty()
                    val isExternalHelpOrLegal = host == "help.nytimes.com" ||
                        ((host == "www.nytimes.com" || host == "nytimes.com") &&
                            (path.startsWith("/privacy") ||
                                path.startsWith("/content/help") ||
                                path.startsWith("/help") ||
                                path.startsWith("/membercenter")))
                    if (isExternalHelpOrLegal && request.isForMainFrame && request.hasGesture()) {
                        runCatching { startActivity(Intent(Intent.ACTION_VIEW, uri)) }
                        return true
                    }
                    if (checkCompleted(uri.toString())) return true
                    return false
                }

                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                    progressBar.visibility = View.VISIBLE
                    view?.setBackgroundColor(canvasBgForUrl(url))
                    if (checkCompleted(url)) return
                    view?.evaluateJavascript(themeScript, null)
                }

                override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                    super.doUpdateVisitedHistory(view, url, isReload)
                    view?.setBackgroundColor(canvasBgForUrl(url))
                    if (!checkCompleted(url)) {
                        view?.evaluateJavascript(themeScript, null)
                    }
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    progressBar.visibility = View.GONE
                    view?.setBackgroundColor(canvasBgForUrl(url))
                    view?.evaluateJavascript(themeScript, null)
                    checkCompleted(url)
                }

                override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                    runOnUiThread { dismissNytLoginDialog() }
                    return true
                }
            }
            webChromeClient = object : WebChromeClient() {
                override fun onProgressChanged(view: WebView?, newProgress: Int) {
                    progressBar.progress = newProgress
                    progressBar.visibility = if (newProgress >= 100) View.GONE else View.VISIBLE
                }
            }
        }
        nytLoginWebView = wv

        val backCircle = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(backBtnBg)
            if (backBtnBorderColor != Color.TRANSPARENT) {
                setStroke(maxOf(1, dpInt(1f)), backBtnBorderColor)
            }
        }
        val backBtn = ImageButton(this).apply {
            setImageResource(R.drawable.ic_bar_back)
            imageTintList = ColorStateList.valueOf(backBtnIconColor)
            scaleType = ImageView.ScaleType.CENTER
            contentDescription = "Back"
            background = android.graphics.drawable.InsetDrawable(backCircle, dpInt(5f))
            layoutParams = LinearLayout.LayoutParams(dpInt(48f), dpInt(48f))
            setOnClickListener {
                if (wv.canGoBack()) wv.goBack() else closeNytLoginPage(animated = true)
            }
        }

        val screenWidthDp = resources.configuration.screenWidthDp
        val titleView = TextView(this).apply {
            text = "Sign in to NYT Games"
            setTextColor(titleFg)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (screenWidthDp in 1..379) 18f else 20f)
            typeface = googleSansBold
            letterSpacing = -0.02f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dpInt(5f)
            }
            if (gold || ruby) {
                addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
                    val w = v.width.toFloat()
                    if (w > 0f) {
                        val stops = when {
                            ruby && light -> intArrayOf(
                                Color.rgb(120, 4, 26),
                                Color.rgb(184, 11, 44),
                                Color.rgb(102, 2, 21)
                            )
                            ruby -> intArrayOf(
                                Color.rgb(255, 232, 237),
                                Color.rgb(255, 107, 136),
                                Color.rgb(255, 143, 166)
                            )
                            light -> intArrayOf(
                                Color.rgb(110, 80, 16),
                                Color.rgb(158, 119, 32),
                                Color.rgb(92, 66, 11)
                            )
                            else -> intArrayOf(
                                Color.rgb(255, 245, 214),
                                Color.rgb(223, 184, 88),
                                Color.rgb(242, 213, 126)
                            )
                        }
                        paint.shader = LinearGradient(
                            0f, 0f, w, 0f,
                            stops,
                            floatArrayOf(0f, 0.55f, 1f),
                            Shader.TileMode.CLAMP
                        )
                        invalidate()
                    }
                }
            }
        }

        val topPx = dpInt(lastTopInsetDp.toFloat())
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(pageBg)
            setPadding(dpInt(11f), topPx, dpInt(16f), 0)
            addView(backBtn)
            addView(titleView)
        }
        nytLoginTitleView = titleView
        nytLoginBackBtn = backBtn
        nytLoginTopBar = topBar

        val pageLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true
            isFocusable = true
            setBackgroundColor(pageBg)
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, nytBackCornerRadiusPx)
                }
            }
            addView(topBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, topPx + dpInt(52f)))
            addView(scrollDivider)
            addView(progressBar)
            addView(wv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        }
        nytLoginPage = pageLayout
        applyNytPageInsets()

        pageLayout.alpha = 0f
        pageLayout.translationX = dpFloat(24f)
        val coverIdx = launchCover?.let { scaffoldRoot.indexOfChild(it) } ?: -1
        if (coverIdx >= 0) {
            scaffoldRoot.addView(
                pageLayout,
                coverIdx,
                FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            )
        } else {
            scaffoldRoot.addView(
                pageLayout,
                FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            )
        }
        if (::webView.isInitialized) {
            webView.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            webView.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        }
        nytLoginBackCallback.isEnabled = true

        pageLayout.animate()
            .alpha(1f)
            .translationX(0f)
            .setDuration(220L)
            .setInterpolator(m3StandardInterpolator)
            .start()

        if (hadExpiredSession) {
            runCatching {
                val cm = CookieManager.getInstance()
                val expire = "NYT-S=; Max-Age=0; Expires=Thu, 01 Jan 1970 00:00:00 GMT; Path=/"
                val expireDomain = "NYT-S=; Max-Age=0; Expires=Thu, 01 Jan 1970 00:00:00 GMT; Domain=.nytimes.com; Path=/"
                cm.setCookie("https://www.nytimes.com", expire)
                cm.setCookie("https://www.nytimes.com", expireDomain)
                cm.setCookie("https://nytimes.com", expire)
                cm.setCookie("https://nytimes.com", expireDomain)
                cm.setCookie("https://myaccount.nytimes.com", expire)
                cm.flush()
            }
        }
        wv.loadUrl(NytGamesSync.LOGIN_URL)
    }

    // ---------------------------------------------------------------------------------------
    // Intents: Android Share (Chrome -> Share -> Dailies) and notification taps
    // ---------------------------------------------------------------------------------------
    private fun handleIntent(intent: Intent?) {
        if (intent == null) return

        // If a notification tap or external intent popped GameActivity via CLEAR_TOP without
        // delivering onActivityResult, recover the interrupted session first.
        val isInterrupt = !intent.getStringExtra(Notifier.EXTRA_GAME_ID).isNullOrBlank() ||
            !intent.getStringExtra(UpdateCheck.EXTRA_OPEN_UPDATE).isNullOrBlank() ||
            intent.action == Intent.ACTION_SEND ||
            (intent.action == Intent.ACTION_VIEW && intent.data != null)
        consumeInterruptedGameSession(interruptedByIntent = isInterrupt)

        val gameId = intent.getStringExtra(Notifier.EXTRA_GAME_ID)
        val openUpdateVer = intent.getStringExtra(UpdateCheck.EXTRA_OPEN_UPDATE)
        // HubActivity is exported (launcher + share target): only our own notifications, which carry
        // the app-private token, may ask it to open a game or trigger the update prompt.
        val trusted = intent.getStringExtra(Notifier.EXTRA_TOKEN) == Notifier.intentToken(this)
        if (!gameId.isNullOrBlank() && trusted) {
            launchingDirectToGame = true
            intent.removeExtra(Notifier.EXTRA_GAME_ID)
            runJs("window.openGameInPlayer(${jsQuote(gameId)})")
            return
        }
        if (!openUpdateVer.isNullOrBlank() && trusted) {
            intent.removeExtra(UpdateCheck.EXTRA_OPEN_UPDATE)
            runJs("window.onOpenUpdateNotification && window.onOpenUpdateNotification(${jsQuote(openUpdateVer)})")
            return
        }

        // A screenshot shared to Dailies: read its text on the phone and offer to log it.
        if (intent.action == Intent.ACTION_SEND && intent.type?.startsWith("image/") == true) {
            @Suppress("DEPRECATION")
            val uri = (if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                else intent.getParcelableExtra(Intent.EXTRA_STREAM) as? Uri)
            intent.action = Intent.ACTION_MAIN
            if (uri != null) readScreenshot(uri, "share")
            return
        }

        // A friend's game list: an opened dailies:// link, or a shared message that contains one.
        val listSource = if (intent.action == Intent.ACTION_VIEW && intent.data?.scheme == GameListCodec.SCHEME) intent.dataString
            else intent.getStringExtra(Intent.EXTRA_TEXT)?.takeIf { intent.action == Intent.ACTION_SEND }
        GameListCodec.decode(listSource)?.let { list ->
            intent.action = Intent.ACTION_MAIN
            intent.data = null
            runJs("window.onSharedGameList && window.onSharedGameList(${jsSafeJson(list)})")
            return
        }

        val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT)
        val shared = SharedLinkParser.extractSharedUrl(intent.action, intent.type, sharedText)
        if (!shared.isNullOrBlank()) {
            intent.action = Intent.ACTION_MAIN // mark as consumed
            // The whole text goes along too: a game's share result sent to Dailies is logged, not reopened.
            val fullText = SharedLinkParser.sharedTextForLogging(sharedText)
            runJs("window.handleSharedUrl(${jsQuote(shared)}, ${jsQuote(fullText)})")
        }
    }

    private fun jsQuote(s: String): String =
        JSONObject.quote(s).replace("\u2028", "\\u2028").replace("\u2029", "\\u2029")

    private fun jsSafeJson(json: String): String =
        json.replace("\u2028", "\\u2028").replace("\u2029", "\\u2029")

    /** Runs JS once the hub page is interactive (queues it until then). Main thread only. */
    private fun runJs(js: String) {
        if (isFinishing || isDestroyed) return
        if (pageReady && ::webView.isInitialized) webView.evaluateJavascript(js, null) else pendingJs.add(js)
    }

    private fun launchInNytGamesApp(url: String): Boolean {
        val deepLink = Intent(Intent.ACTION_VIEW, url.toUri())
            .setPackage(NytGamesSync.NYT_APP_PACKAGE)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (runCatching { startActivity(deepLink) }.isSuccess) {
            launchedExternalNytApp = true
            return true
        }
        val launcher = packageManager?.getLaunchIntentForPackage(NytGamesSync.NYT_APP_PACKAGE)
            ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ?: return false
        if (runCatching { startActivity(launcher) }.isSuccess) {
            launchedExternalNytApp = true
            return true
        }
        return false
    }

    private fun launchGame(gameId: String, name: String, url: String, lineup: String? = null, playAll: Boolean = false) {
        val lineupEntry = lineup?.let { json ->
            runCatching {
                val arr = JSONArray(json)
                (0 until arr.length()).asSequence()
                    .mapNotNull { arr.optJSONObject(it) }
                    .firstOrNull { it.optString("id") == gameId }
            }.getOrNull()
        }
        val loggedFromLineup = lineupEntry?.let { if (it.has("loggedResult")) it.optBoolean("loggedResult", false) else null }
        if (!playAll && NytGamesSync.shouldOpenInNytApp(applicationContext, url) && launchInNytGamesApp(url)) {
            return
        }
        val loggedResult = loggedFromLineup ?: cachedLoggedByGameId[gameId]?.let { c ->
            val currentCycle = GameStore.cycleKey(c.resetTime, c.resetZone)
            (c.status == "failed" && c.lastCycleKey == currentCycle) ||
                ((c.status == "completed" || c.status == "failed") && c.loggedResultCycle == currentCycle)
        } ?: GameStore.isCompletedWithLoggedResult(applicationContext, gameId)
        val i = Intent(this, GameActivity::class.java)
            .putExtra(GameActivity.EXTRA_ID, gameId)
            .putExtra(GameActivity.EXTRA_NAME, name)
            .putExtra(GameActivity.EXTRA_URL, url)
            .putExtra(GameActivity.EXTRA_PLAY_ALL, playAll)
            .putExtra(GameActivity.EXTRA_LOGGED_RESULT, loggedResult)
        if (!lineup.isNullOrEmpty() && lineup.length < 200_000) i.putExtra(GameActivity.EXTRA_LINEUP, lineup)
        val animOpts = androidx.core.app.ActivityOptionsCompat.makeCustomAnimation(
            this,
            R.anim.game_enter,
            R.anim.hub_exit
        )
        gameLauncher.launch(i, animOpts)
    }

    private fun openExternal(uri: Uri) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, uri))
        } catch (e: Exception) {
            // No app can handle this link; ignore.
        }
    }

    /**
     * Whether reset alerts can actually reach the user: notifications allowed for the app (this
     * includes the Android 13+ POST_NOTIFICATIONS permission) and the reset-alert channel not blocked.
     */
    @Volatile
    private var cachedNotificationStatusJson: String? = null

    private fun computeNotificationStatusJson(): String {
        val nm = NotificationManagerCompat.from(this)
        val appEnabled = nm.areNotificationsEnabled()
        val channelBlocked = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            nm.getNotificationChannel(Notifier.channelId(this))?.importance == android.app.NotificationManager.IMPORTANCE_NONE
        return JSONObject()
            .put("enabled", appEnabled && !channelBlocked)
            .put("appEnabled", appEnabled)
            .put("channelBlocked", channelBlocked)
            .put("reminderChannelBlocked", Notifier.reminderChannelBlocked(this))
            .toString()
            .also { cachedNotificationStatusJson = it }
    }

    private fun notificationStatusJson(): String =
        cachedNotificationStatusJson ?: computeNotificationStatusJson()

    private fun pushNotificationStatus() {
        runCatching {
            bgSyncExecutor.execute {
                val json = computeNotificationStatusJson()
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        runJs("window.onNotificationStatusChanged && window.onNotificationStatusChanged($json)")
                    }
                }
            }
        }.onFailure {
            runJs("window.onNotificationStatusChanged && window.onNotificationStatusChanged(${computeNotificationStatusJson()})")
        }
    }

    /**
     * "Allow Notifications": shows Android's permission prompt when it still can; otherwise (already
     * denied twice, Android 12 and older, or the alert channel was turned off) opens the app's
     * notification settings so the user can switch them on there.
     */
    private fun requestNotificationPermissionIfNeeded() {
        val nm = NotificationManagerCompat.from(this)
        if (JSONObject(notificationStatusJson()).optBoolean("enabled")) {
            pushNotificationStatus()
            return
        }
        val prefs = getSharedPreferences("dailes_permissions", Context.MODE_PRIVATE)
        val needsRuntimePermission = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        if (needsRuntimePermission) {
            val askedBefore = prefs.getBoolean("asked_post_notifications", false)
            val systemWillShowPrompt = !askedBefore ||
                shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS)
            if (systemWillShowPrompt) {
                prefs.edit { putBoolean("asked_post_notifications", true) }
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                return
            }
        }
        openNotificationSettings(channelOnly = nm.areNotificationsEnabled())
    }

    private fun openNotificationSettings(channelOnly: Boolean) {
        val intent = when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && channelOnly ->
                Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
                    .putExtra(Settings.EXTRA_CHANNEL_ID, Notifier.channelId(this))
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.O ->
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
            else -> Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))
        }
        try {
            startActivity(intent)
            runJs("window.onNotificationSettingsOpened && window.onNotificationSettingsOpened()")
        } catch (e: Exception) {
            runCatching { startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))) }
        }
    }

    // ---------------------------------------------------------------------------------------
    // JS bridge. Only reachable from the packaged hub page (see shouldOverrideUrlLoading).
    // Methods run on a WebView background thread, so UI work is posted to the main thread.
    // ---------------------------------------------------------------------------------------
    inner class AndroidBridge {

        /** Insets + wallpaper palette for the synchronous <head> script, before first paint. */
        @JavascriptInterface
        fun getInitialLaunchThemeJson(): String {
            return JSONObject().apply {
                put("topPx", lastTopInsetDp)
                put("bottomPx", if (lastImeVisible) 0 else lastBottomInsetDp)
                put("imeOpen", lastImeVisible)
                put("palette", extractDeviceWallpaperPalette())
                put("systemDark", ThemePrefs.systemIsDark(this@HubActivity))
            }.toString()
        }

        /** Called at DOMContentLoaded: the hub is interactive even if favicons are still downloading. */
        @JavascriptInterface
        fun onHubReady() {
            runOnUiThread { markPageReady() }
        }

        /** The slides under the launch cover are done (see revealHub). */
        @JavascriptInterface
        fun onWarmDone() {
            runOnUiThread {
                warmupDone = true
                maybeRevealHub()
            }
        }

        /** Full hub state (games, history, logs). Empty string on first run. */
        @JavascriptInterface
        fun loadHubState(): String = stateStore.read()

        /** Moves unreadable saved data aside (never deletes it) so the hub can start fresh. */
        @JavascriptInterface
        fun quarantineHubState(): Boolean = stateStore.quarantine()

        /** Persists the full hub state to app-private storage with no size cap. */
        @JavascriptInterface
        fun saveHubState(json: String) {
            stateStore.write(json)
        }

        /** Mirrors Display settings so the next cold start paints the right surface colour immediately. */
        @JavascriptInterface
        fun setThemePrefs(dynamicWallpaper: Boolean, amoled: Boolean) {
            if (ThemePrefs.isDynamic(applicationContext) == dynamicWallpaper &&
                ThemePrefs.isAmoled(applicationContext) == amoled
            ) return
            ThemePrefs.save(applicationContext, dynamicWallpaper, amoled)
            runOnUiThread {
                surfaceColor = ThemePrefs.surfaceColor(this@HubActivity)
                applySurfaceBackgroundColor()
            }
        }

        /** Settings → Theme: "dark", "light" or "system". */
        @JavascriptInterface
        fun setThemeMode(mode: String) {
            if (ThemePrefs.mode(applicationContext) == mode) return
            ThemePrefs.saveMode(applicationContext, mode)
            runOnUiThread {
                applySystemBarAppearance()
                surfaceColor = ThemePrefs.surfaceColor(this@HubActivity)
                applySurfaceBackgroundColor()
            }
        }

        /** The hub tells us whether Back should close something (modal / non-home tab) or leave the app. */
        @JavascriptInterface
        fun setBackInterceptEnabled(enabled: Boolean) {
            runOnUiThread { if (!isFinishing && !isDestroyed) setBackIntercept(enabled) }
        }

        /** Mirrors the tracked games off-thread (coalesced) so Blink never stalls on SharedPreferences/WorkManager IPC. */
        @JavascriptInterface
        fun syncGames(json: String) {
            val shouldSubmit = latestPendingGamesSync.getAndSet(json) == null
            if (!shouldSubmit) return
            val app = applicationContext
            runCatching {
                bgSyncExecutor.execute {
                    while (true) {
                        val batch = latestPendingGamesSync.getAndSet(null) ?: break
                        runCatching {
                            val arr = JSONArray(batch)
                            val updated = HashMap<String, CachedGameCompletion>(arr.length())
                            for (i in 0 until arr.length()) {
                                val g = arr.optJSONObject(i) ?: continue
                                val id = g.optString("id")
                                if (id.isNotEmpty()) {
                                    updated[id] = CachedGameCompletion(
                                        resetTime = g.optString("resetTime", "00:00"),
                                        resetZone = g.optString("resetZone", "local"),
                                        status = g.optString("status"),
                                        lastCycleKey = g.optString("lastCycleKey"),
                                        loggedResultCycle = g.optString("loggedResultCycle")
                                    )
                                }
                            }
                            cachedLoggedByGameId.clear()
                            cachedLoggedByGameId.putAll(updated)
                        }
                        runCatching { GameStore.sync(app, batch) }
                        runCatching { DailyRefreshWorker.refreshAndSchedule(app) }
                    }
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed && pageReady && launchCover == null &&
                            lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)
                        ) {
                            prewarmer().scheduleWarmup(delayMs = 700L)
                        }
                    }
                }
            }
        }

        /** Weekly automatic backups: pick (or change) the folder, which also turns them on. */
        @JavascriptInterface
        fun chooseAutoBackupFolder() {
            runOnUiThread { runCatching { backupFolderLauncher.launch(null) }.onFailure { pushAutoBackupStatus() } }
        }

        @JavascriptInterface
        fun disableAutoBackup() {
            AutoBackup.disable(applicationContext)
            cachedAutoBackupStatusJson = null
            runOnUiThread { pushAutoBackupStatus() }
        }

        @JavascriptInterface
        fun getAutoBackupStatus(): String =
            cachedAutoBackupStatusJson ?: AutoBackup.statusJson(applicationContext).also {
                cachedAutoBackupStatusJson = it
            }

        @JavascriptInterface
        fun runAutoBackupNow() {
            Thread {
                stateStore.flush()
                AutoBackup.runIfDue(applicationContext, force = true)
                runOnUiThread { pushAutoBackupStatus() }
            }.start()
        }

        /** Manual update check against the GitHub release; answers window.onUpdateCheckResult. */
        @JavascriptInterface
        fun checkForUpdate() {
            val current = runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull() ?: ""
            Thread {
                val json = UpdateCheck.check(current)
                runOnUiThread { runJs("window.onUpdateCheckResult && window.onUpdateCheckResult(${jsSafeJson(json)})") }
            }.start()
        }

        /** Enables or disables the hourly background GitHub update check + phone notification worker. */
        @JavascriptInterface
        fun setHourlyUpdateCheck(on: Boolean) {
            Thread {
                runCatching { UpdateCheck.setHourlyEnabled(applicationContext, on) }
            }.start()
        }

        /**
         * Downloads the latest release's APK and opens Android's install confirmation. Progress goes to
         * window.onUpdateStatus. The page can't choose what is downloaded: the release is fetched again here.
         */
        @JavascriptInterface
        fun downloadAndInstallUpdate() {
            if (!UpdateInstaller.canInstall(this@HubActivity)) {
                reportUpdateStatus("permission", -1, null)
                runOnUiThread {
                    runCatching {
                        startActivity(
                            Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, "package:$packageName".toUri())
                        )
                    }
                }
                return
            }
            if (!updateInProgress.compareAndSet(false, true)) return
            updateHadError.set(false)
            reportUpdateStatus("downloading", 0, null)
            Thread {
                try {
                    when (val r = UpdateInstaller.download(applicationContext) { pct -> reportUpdateStatus("downloading", pct, null) }) {
                        is UpdateInstaller.Result.Failed -> reportUpdateStatus("error", -1, r.message)
                        is UpdateInstaller.Result.Ready -> {
                            reportUpdateStatus("installing", 100, null)
                            val committed = runCatching { UpdateInstaller.install(applicationContext, r.file) }
                                .onFailure { reportUpdateStatus("error", -1, "Android couldn't start the install. Try again.") }
                                .isSuccess
                            if (committed && !updateHadError.get()) {
                                reportUpdateStatus("confirming", 100, null)
                            }
                        }
                    }
                } finally {
                    updateInProgress.set(false)
                }
            }.start()
        }

        /** Opens the latest release page in the browser (a fixed address; the page can't pass one). */
        @JavascriptInterface
        fun openReleasePage() {
            runOnUiThread {
                runCatching {
                    startActivity(Intent(Intent.ACTION_VIEW, UpdateCheck.RELEASES_PAGE.toUri()).addCategory(Intent.CATEGORY_BROWSABLE))
                }
            }
        }

        /** Your game list as a link and a QR code: {link, qr} (qr is a PNG data: URL). */
        @JavascriptInterface
        fun makeGameListShare(gamesJson: String): String {
            val link = GameListCodec.encode(gamesJson) ?: return "{}"
            return JSONObject().put("link", link).put("qr", GameListCodec.qrDataUrl(link) ?: "").toString()
        }

        /** A pasted message or link that holds a friend's game list → the games JSON, or "" if none. */
        @JavascriptInterface
        fun decodeGameList(text: String): String = GameListCodec.decode(text) ?: ""

        /** Saves a CSV the hub built through the system "Save to…" picker; answers window.onCsvSaved. */
        @JavascriptInterface
        fun saveCsvFile(suggestedFileName: String, content: String) {
            if (content.isBlank()) {
                runOnUiThread { runJs("window.onCsvSaved && window.onCsvSaved(false, 'io_error')") }
                return
            }
            val staged = runCatching {
                val f = File.createTempFile("pending_csv_", ".csv", cacheDir)
                f.writeText(content, Charsets.UTF_8)
                f
            }.getOrNull()
            if (staged == null) {
                runOnUiThread { runJs("window.onCsvSaved && window.onCsvSaved(false, 'io_error')") }
                return
            }
            pendingCsvFile.getAndSet(staged)?.let { prev -> if (prev != staged) runCatching { prev.delete() } }
            runOnUiThread {
                runCatching { csvLauncher.launch(suggestedFileName.ifBlank { "dailies_history.csv" }) }
                    .onFailure {
                        pendingCsvFile.compareAndSet(staged, null)
                        runCatching { staged.delete() }
                        runJs("window.onCsvSaved && window.onCsvSaved(false, 'io_error')")
                    }
            }
        }

        /** "Read a screenshot": opens the photo picker; the text arrives in window.onScreenshotText. */
        @JavascriptInterface
        fun pickScreenshot() {
            runOnUiThread {
                runCatching { screenshotPicker.launch(androidx.activity.result.PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }
                    .onFailure { runJs("window.onScreenshotText && window.onScreenshotText(null, 'picker', null)") }
            }
        }

        /** Settings → Display → App Icon: "default", "themed", "midnight", … (applied when leaving the app). */
        @JavascriptInterface
        fun setAppIconStyle(style: String) {
            AppIcon.setStyle(applicationContext, style)
        }

        /** Settings → Game Player → Dark Game Pages. */
        @JavascriptInterface
        fun setDarkGamePages(on: Boolean) {
            GamePrefs.setDarkPages(applicationContext, on)
        }

        /** Android share sheet for a text the hub built (monthly recap, game list). */
        @JavascriptInterface
        fun shareText(text: String, subject: String) {
            if (text.length > 20_000) return
            runOnUiThread {
                val send = Intent(Intent.ACTION_SEND).setType("text/plain")
                    .putExtra(Intent.EXTRA_TEXT, text)
                    .putExtra(Intent.EXTRA_SUBJECT, subject.take(120))
                runCatching { startActivity(Intent.createChooser(send, subject.take(120))) }
            }
        }

        /** "Remind me before a reset" lead time in minutes (0 = off). */
        @JavascriptInterface
        fun setStreakReminder(minutes: Int) {
            StreakReminders.setLeadMinutes(applicationContext, minutes)
        }

        /** In-game options from Settings: ad blocking and auto-logging captured share results. */
        @JavascriptInterface
        fun setGamePrefs(blockAds: Boolean, autoLogShare: Boolean) {
            GamePrefs.save(applicationContext, blockAds, autoLogShare)
        }

        /** Settings → Find Results Automatically. */
        @JavascriptInterface
        fun setFindResults(on: Boolean) {
            GamePrefs.setFindResults(applicationContext, on)
        }

        /** Opens the game in the native full-screen player. */
        @JavascriptInterface
        fun openGame(gameId: String, name: String, url: String) {
            if (!url.startsWith("https://", true) && !url.startsWith("http://", true)) return
            // Start loading the ad-block lists while the player opens.
            if (GamePrefs.blockAds(applicationContext)) AdBlocker.warmUp(applicationContext)
            runOnUiThread { launchGame(gameId, name, url) }
        }

        /** Same as openGame, with today's games ([{id,name,url,done}]) for the player's switcher and Next. */
        @JavascriptInterface
        fun openGameInLineup(gameId: String, name: String, url: String, lineup: String) {
            if (!url.startsWith("https://", true) && !url.startsWith("http://", true)) return
            if (GamePrefs.blockAds(applicationContext)) AdBlocker.warmUp(applicationContext)
            runOnUiThread { launchGame(gameId, name, url, lineup) }
        }

        /** Play all: today's unplayed games in a row; the player moves to the next after each result. */
        @JavascriptInterface
        fun playAllGames(gameId: String, name: String, url: String, lineup: String) {
            if (!url.startsWith("https://", true) && !url.startsWith("http://", true)) return
            if (GamePrefs.blockAds(applicationContext)) AdBlocker.warmUp(applicationContext)
            runOnUiThread { launchGame(gameId, name, url, lineup, playAll = true) }
        }

        /**
         * Icon editor (1.7.0): saves the custom icon (a full-bleed adaptive-icon PNG) and asks the launcher
         * to add a Dailies shortcut with it. Android can't change the app's own icon to a custom image.
         * Answers window.onCustomIconPinned(result): "pinned" (asked), "saved" (no pinning support).
         */
        @JavascriptInterface
        fun pinCustomIcon(base64Png: String, starColor: String) {
            if (base64Png.length > 4_000_000) return
            val bytes = runCatching { android.util.Base64.decode(base64Png, android.util.Base64.DEFAULT) }.getOrNull() ?: return
            val bmp = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return
            val color = ThemePrefs.parseColor(starColor) ?: 0xFFF2C94C.toInt()
            val appCtx = applicationContext
            AppIcon.saveCustom(appCtx, bytes, color)
            runOnUiThread {
                val asked = runCatching {
                    if (isFinishing || isDestroyed) return@runCatching false
                    if (!androidx.core.content.pm.ShortcutManagerCompat.isRequestPinShortcutSupported(this@HubActivity)) return@runCatching false
                    val appLabel = getString(R.string.app_name)
                    val shortcut = androidx.core.content.pm.ShortcutInfoCompat.Builder(this@HubActivity, "dailies-custom-icon")
                        .setShortLabel(appLabel)
                        .setIcon(androidx.core.graphics.drawable.IconCompat.createWithAdaptiveBitmap(bmp))
                        .setIntent(Intent(Intent.ACTION_MAIN).setClass(this@HubActivity, HubActivity::class.java))
                        .build()
                    androidx.core.content.pm.ShortcutManagerCompat.requestPinShortcut(this@HubActivity, shortcut, null)
                }.getOrDefault(false)
                runJs("window.onCustomIconPinned && window.onCustomIconPinned(${if (asked) "'pinned'" else "'saved'"})")
            }
        }

        /** The custom icon without a shortcut ("Use in app"): kept for alerts. */
        @JavascriptInterface
        fun saveCustomIcon(base64Png: String, starColor: String) {
            if (base64Png.isBlank() || base64Png.length > 4_000_000) return
            AppIcon.saveCustom(applicationContext, ByteArray(0), ThemePrefs.parseColor(starColor) ?: 0xFFF2C94C.toInt())
        }

        /** Settings → Text Size: scales every text in the hub (100 = normal). */
        @JavascriptInterface
        fun setTextZoom(percent: Int) {
            textZoomPercent = percent.coerceIn(80, 160)
            runOnUiThread {
                if (::webView.isInitialized) {
                    webView.settings.textZoom = Math.round(textZoomPercent * resources.configuration.fontScale).coerceIn(75, 220)
                }
            }
        }

        /** Settings → Preload Games: fetch a game's page files on Wi-Fi when its puzzle resets. */
        @JavascriptInterface
        fun setPreloadGames(on: Boolean) {
            val app = applicationContext
            val wasEnabled = PageCache.enabled(app)
            PageCache.updateEnabledFlag(app, on)
            Thread {
                if (!on) runCatching { PageCache.cancelAndClear(app) }
                if (on != wasEnabled) runCatching { DailyRefreshWorker.refreshAndSchedule(app) }
            }.start()
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    if (on && pageReady && launchCover == null) prewarmer().resumeAndSchedule(delayMs = 300L)
                    else if (!on) gamePrewarmer?.clearAndStop()
                }
            }
        }

        /** Settings → Check Game Pages for Changes (1.8.5): a weekly background pass on Wi-Fi. */
        @JavascriptInterface
        fun setRecheckGames(on: Boolean) {
            if (on == GameRecheck.enabled(applicationContext)) return
            GameRecheck.setEnabled(applicationContext, on)
        }

        /** What the last background pass found ({at, results}), or "" if there's nothing waiting. */
        @JavascriptInterface
        fun getRecheckResults(): String = GameRecheck.results(applicationContext)

        @JavascriptInterface
        fun clearRecheckResults() {
            GameRecheck.clearResults(applicationContext)
        }

        /** Checks the game pages now (Settings → Check now); replies via window.onRecheckDone(count). */
        @JavascriptInterface
        fun recheckGamesNow() {
            val appCtx = applicationContext
            Thread {
                val n = runCatching {
                    GameRecheck.run(appCtx, force = true, scrape = { url ->
                        WebsiteScraper.fetchAndScrapeWithFallback(
                            rawUrl = url,
                            maxScriptUrls = 1,
                            maxScriptBytes = 512 * 1024,
                            shouldRender = { !it.optBoolean("ok", false) },
                            render = { renderPageBlocking(url) }
                        )
                    })
                }.getOrDefault(-1)
                runOnUiThread { if (!isFinishing && !isDestroyed) runJs("window.onRecheckDone && window.onRecheckDone($n)") }
            }.start()
        }

        /** Background link check results for the built-in Popular Daily Games catalogue, or "". */
        @JavascriptInterface
        fun getCatalogLinkUpdates(): String = CatalogLinkChecker.readJson(applicationContext)

        /** A game was logged (or removed): clear its preloaded files and reconcile any active shade alert. */
        @JavascriptInterface
        fun gameFinished(gameId: String) {
            if (gameId.isBlank() || gameId.length > 200) return
            val app = applicationContext
            GamePrewarmer.forgetGame(gameId)
            Thread {
                runCatching { PageCache.clear(app, gameId) }
                runCatching { Notifier.reconcileFinishedGame(app, gameId) }
            }.start()
        }

        /** The hub's colour theme / gold accents for the game player's bar ("" = the default colours). */
        @JavascriptInterface
        fun setPlayerColors(json: String) {
            ThemePrefs.savePlayerColors(applicationContext, json)
            runOnUiThread {
                surfaceColor = ThemePrefs.surfaceColor(this@HubActivity)
                applySurfaceBackgroundColor()
            }
        }

        /** Android share sheet for a PNG the hub drew (the recap card), with a text for apps that take one. */
        @JavascriptInterface
        fun shareImage(base64Png: String, subject: String, text: String) {
            if (base64Png.length > 12_000_000) return
            val bytes = runCatching { android.util.Base64.decode(base64Png, android.util.Base64.DEFAULT) }.getOrNull() ?: return
            // A PNG starts with these 8 bytes; anything else isn't shared.
            val sig = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
            if (bytes.size < 8 || !bytes.copyOfRange(0, 8).contentEquals(sig)) return
            val file = runCatching {
                val dir = File(cacheDir, "shared").apply { mkdirs() }
                val cutoff = System.currentTimeMillis() - 10 * 60_000L
                dir.listFiles()?.filter {
                    it.isFile && (it.name.startsWith("dailies-recap-") || it.name == "dailies-recap.png") && it.lastModified() < cutoff
                }?.forEach { it.delete() }
                File(dir, "dailies-recap-${System.currentTimeMillis()}.png").also { it.writeBytes(bytes) }
            }.getOrNull() ?: return
            val pkg = packageName
            val subj = subject.take(120)
            val body = text.take(4000)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                runCatching {
                    val uri = androidx.core.content.FileProvider.getUriForFile(this@HubActivity, "$pkg.files", file)
                    val send = Intent(Intent.ACTION_SEND).setType("image/png")
                        .putExtra(Intent.EXTRA_STREAM, uri)
                        .putExtra(Intent.EXTRA_TEXT, body)
                        .putExtra(Intent.EXTRA_SUBJECT, subj)
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    send.clipData = android.content.ClipData.newRawUri("", uri)
                    startActivity(Intent.createChooser(send, subj).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
                }
            }
        }

        /** {"enabled": bool, "appEnabled": bool, "channelBlocked": bool, "reminderChannelBlocked": bool} for the Settings button. */
        @JavascriptInterface
        fun getNotificationStatus(): String = notificationStatusJson()

        /** JSON array of the zone ids java.util.TimeZone knows here, so the picker only offers zones alerts can use. */
        @JavascriptInterface
        fun getSupportedTimeZones(): String = JSONArray(java.util.TimeZone.getAvailableIDs().toList()).toString()

        /** Haptic feedback for drag-to-reorder: "start" (lift), "tick" (passed a card), "drop". */
        @JavascriptInterface
        fun performHaptic(kind: String) {
            runOnUiThread {
                if (!::webView.isInitialized) return@runOnUiThread
                val constant = when (kind) {
                    "start" -> HapticFeedbackConstants.LONG_PRESS
                    "tick" -> HapticFeedbackConstants.CLOCK_TICK
                    else -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) HapticFeedbackConstants.GESTURE_END
                        else HapticFeedbackConstants.VIRTUAL_KEY
                }
                webView.performHapticFeedback(constant)
            }
        }

        @JavascriptInterface
        fun requestNotificationPermission() {
            runOnUiThread { requestNotificationPermissionIfNeeded() }
        }

        /** Opens the system file picker (ACTION_CREATE_DOCUMENT) to save the JSON backup. */
        @JavascriptInterface
        fun saveBackupToFile(suggestedFileName: String, content: String) {
            if (content.isBlank()) {
                runOnUiThread { runJs("window.onBackupFileSaved && window.onBackupFileSaved(false, 'io_error')") }
                return
            }
            val staged = runCatching {
                val f = File.createTempFile("pending_backup_", ".json", cacheDir)
                f.writeText(content, Charsets.UTF_8)
                f
            }.getOrNull()
            if (staged == null) {
                runOnUiThread { runJs("window.onBackupFileSaved && window.onBackupFileSaved(false, 'io_error')") }
                return
            }
            pendingBackupFile.getAndSet(staged)?.let { prev -> if (prev != staged) runCatching { prev.delete() } }
            runOnUiThread {
                try {
                    exportLauncher.launch(suggestedFileName.ifBlank { "dailies_backup.json" })
                } catch (e: Exception) {
                    pendingBackupFile.compareAndSet(staged, null)
                    runCatching { staged.delete() }
                    runJs("window.onBackupFileSaved && window.onBackupFileSaved(false, 'io_error')")
                }
            }
        }

        /** Opens the system file picker (ACTION_OPEN_DOCUMENT) to import a backup (.json or legacy .txt). */
        @JavascriptInterface
        fun openBackupFilePicker() {
            runOnUiThread {
                try {
                    importLauncher.launch(arrayOf("application/json", "text/plain", "application/octet-stream"))
                } catch (e: Exception) {
                    runJs("window.onBackupFileImported && window.onBackupFileImported(\"\")")
                }
            }
        }

        /** True when game icons can be served from the on-device cache (see shouldInterceptRequest). */
        @JavascriptInterface
        fun isFaviconCacheAvailable(): Boolean = true

        /**
         * Current clipboard text, read only when the user taps "Paste" / "Log with score" (the app is in
         * the foreground then, as Android 10+ requires). Android 12+ shows its own "pasted" notice.
         */
        @JavascriptInterface
        fun readClipboardText(requestId: Int) {
            runOnUiThread {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                val text = runCatching {
                    cm?.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this@HubActivity)?.toString()
                }.getOrNull().orEmpty()
                runJs("window.onClipboardText && window.onClipboardText($requestId, ${jsQuote(text)})")
            }
        }

        /** Puts a logged result on the clipboard exactly as written (Copy in the score history). */
        @JavascriptInterface
        fun copyText(text: String) {
            if (text.isEmpty() || text.length > 20_000) return
            runOnUiThread {
                runCatching {
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    cm?.setPrimaryClip(android.content.ClipData.newPlainText("Dailies result", text))
                }
            }
        }

        // ---- 1.8.0 ----

        /** Settings → Hide Cookie Banners and Pull Down to Refresh. */
        @JavascriptInterface
        fun setPlayerPrefs(hideCookies: Boolean, pullRefresh: Boolean) {
            GamePrefs.savePlayer(applicationContext, hideCookies, pullRefresh)
        }

        /** Settings → Game Enhancements (all 5 toggles + Agentic Assistance model profile). */
        @JavascriptInterface
        fun setGameEnhancements(
            keepAwake: Boolean,
            muteAudio: Boolean,
            smartTimerPause: Boolean,
            collapsibleBar: Boolean,
            geminiHelperOn: Boolean
        ) {
            GamePrefs.saveGameEnhancements(
                applicationContext,
                keepAwake,
                muteAudio,
                smartTimerPause,
                collapsibleBar,
                geminiHelperOn,
                GamePrefs.agenticModel(applicationContext)
            )
        }

        /** Settings → Game Enhancements → Agentic Assistance → On-Device / Cloud API model profile. */
        @JavascriptInterface
        fun setAgenticModel(profileId: String) {
            GamePrefs.setAgenticModel(applicationContext, profileId)
            if (!GeminiApiClient.isApiProfile(profileId)) {
                geminiHelper?.setProfile(profileId)
            }
        }

        /** Saves or clears the local-only Google AI Studio API key (never exported in backups). */
        @JavascriptInterface
        fun setAgenticApiKey(key: String) {
            GamePrefs.setAgenticApiKey(applicationContext, key)
        }

        /** Returns masked API key status JSON: { hasKey, masked }. */
        @JavascriptInterface
        fun getAgenticApiKeyState(): String {
            val k = GamePrefs.agenticApiKey(applicationContext)
            return JSONObject().apply {
                put("hasKey", k.isNotEmpty())
                put("masked", GeminiApiClient.maskKey(k))
            }.toString()
        }

        /** Validates the saved Gemini API key against the effective API model; replies via window.onAgenticApiKeyStatus(json). */
        @JavascriptInterface
        fun testAgenticApiKey() {
            runOnUiThread {
                geminiScope().launch {
                    val effective = GamePrefs.effectiveAgenticModel(applicationContext)
                    val key = GamePrefs.agenticApiKey(applicationContext)
                    val (ok, msg) = GeminiApiClient.testApiKey(key, effective)
                    val payload = JSONObject().apply {
                        put("ok", ok)
                        put("message", msg)
                        put("hasKey", key.isNotEmpty())
                        put("masked", GeminiApiClient.maskKey(key))
                    }
                    runJs("window.onAgenticApiKeyStatus && window.onAgenticApiKeyStatus(${JSONObject.quote(payload.toString())});")
                }
            }
        }

        /** Checks on-device models via AICore + appends Cloud API (BYOK) models; replies via window.onGeminiNanoStatus(json). */
        @JavascriptInterface
        fun checkGeminiNanoStatus() {
            runOnUiThread {
                geminiScope().launch {
                    val selected = GamePrefs.agenticModel(applicationContext)
                    val apiKeySaved = GamePrefs.hasAgenticApiKey(applicationContext)
                    val maskedKey = GeminiApiClient.maskKey(GamePrefs.agenticApiKey(applicationContext))
                    try {
                        val effective = GamePrefs.effectiveAgenticModel(applicationContext)
                        val onDeviceSelected = if (GeminiApiClient.isApiProfile(selected)) GeminiNanoHelper.PROFILE_AUTO else selected
                        val helper = geminiHelper?.also { it.setProfile(onDeviceSelected) }
                            ?: GeminiNanoHelper(onDeviceSelected).also { geminiHelper = it }
                        val models = helper.discoverOnDeviceModels()
                        val arr = JSONArray()
                        for (m in models) {
                            val isAutoWithKey = m.id == GeminiNanoHelper.PROFILE_AUTO && apiKeySaved
                            arr.put(JSONObject().apply {
                                put("id", m.id)
                                put("label", if (isAutoWithKey) "Auto · Gemini Helium (Recommended)" else m.label)
                                put("subtitle", if (isAutoWithKey) "Automatically uses Gemini Helium (API)" else m.subtitle)
                                put("status", if (isAutoWithKey) "available" else m.availability.name.lowercase(Locale.US))
                                put("model", if (isAutoWithKey) GeminiApiClient.HELIUM_SPEC.displayName else m.modelName)
                            })
                        }
                        for (apiSpec in GeminiApiClient.MODELS) {
                            arr.put(JSONObject().apply {
                                put("id", apiSpec.profileId)
                                put("label", apiSpec.label)
                                put("subtitle", apiSpec.subtitle)
                                put("status", if (apiKeySaved) "available" else "needs_key")
                                put("model", apiSpec.displayName)
                            })
                        }
                        val payload = if (GeminiApiClient.isApiProfile(effective)) {
                            val spec = GeminiApiClient.specForProfile(effective) ?: GeminiApiClient.HELIUM_SPEC
                            JSONObject().apply {
                                put("status", if (apiKeySaved) "available" else "needs_key")
                                put("model", spec.displayName)
                                put("selected", selected)
                                put("effective", effective)
                                put("hasApiKey", apiKeySaved)
                                put("maskedApiKey", maskedKey)
                                put("models", arr)
                            }
                        } else {
                            val activeInfo = helper.checkStatus()
                            JSONObject().apply {
                                put("status", activeInfo.availability.name.lowercase(Locale.US))
                                put("model", activeInfo.modelName)
                                put("selected", selected)
                                put("effective", effective)
                                put("hasApiKey", apiKeySaved)
                                put("maskedApiKey", maskedKey)
                                put("models", arr)
                            }
                        }
                        runJs("window.onGeminiNanoStatus && window.onGeminiNanoStatus(${JSONObject.quote(payload.toString())});")
                    } catch (e: Throwable) {
                        runCatching { CrashLog.append(applicationContext, CrashLog.describe(e)) }
                        val effective = GamePrefs.effectiveAgenticModel(applicationContext)
                        val arr = JSONArray()
                        if (apiKeySaved) {
                            arr.put(JSONObject().apply {
                                put("id", GeminiNanoHelper.PROFILE_AUTO)
                                put("label", "Auto · Gemini Helium (Recommended)")
                                put("subtitle", "Automatically uses Gemini Helium (API)")
                                put("status", "available")
                                put("model", GeminiApiClient.HELIUM_SPEC.displayName)
                            })
                        }
                        for (apiSpec in GeminiApiClient.MODELS) {
                            arr.put(JSONObject().apply {
                                put("id", apiSpec.profileId)
                                put("label", apiSpec.label)
                                put("subtitle", apiSpec.subtitle)
                                put("status", if (apiKeySaved) "available" else "needs_key")
                                put("model", apiSpec.displayName)
                            })
                        }
                        val isEffApi = GeminiApiClient.isApiProfile(effective)
                        val payload = JSONObject().apply {
                            put("status", if (isEffApi) (if (apiKeySaved) "available" else "needs_key") else "unavailable")
                            put("model", if (isEffApi) GeminiApiClient.displayNameForProfile(effective) else "")
                            put("selected", selected)
                            put("effective", effective)
                            put("hasApiKey", apiKeySaved)
                            put("maskedApiKey", maskedKey)
                            put("models", arr)
                        }
                        runJs("window.onGeminiNanoStatus && window.onGeminiNanoStatus(${JSONObject.quote(payload.toString())});")
                    }
                }
            }
        }

        /** Downloads the selected on-device model via AICore when FeatureStatus.DOWNLOADABLE. */
        @JavascriptInterface
        fun downloadGeminiNano() {
            runOnUiThread {
                geminiScope().launch {
                    val selected = GamePrefs.agenticModel(applicationContext)
                    try {
                        val helper = geminiHelper?.also { it.setProfile(selected) }
                            ?: GeminiNanoHelper(selected).also { geminiHelper = it }
                        helper.downloadModel().collect { upd ->
                            val payload = JSONObject().apply { put("selected", selected) }
                            when (upd) {
                                is GeminiNanoHelper.DownloadUpdate.Started -> {
                                    payload.put("status", "downloading")
                                    payload.put("bytes", 0L)
                                }
                                is GeminiNanoHelper.DownloadUpdate.Progress -> {
                                    payload.put("status", "downloading")
                                    payload.put("bytes", upd.bytesDownloaded)
                                }
                                is GeminiNanoHelper.DownloadUpdate.Completed -> {
                                    val info = helper.checkStatus()
                                    payload.put("status", "available")
                                    payload.put("model", info.modelName)
                                }
                                is GeminiNanoHelper.DownloadUpdate.Failed -> {
                                    payload.put("status", "downloadable")
                                    payload.put("error", upd.message)
                                }
                            }
                            runJs("window.onGeminiNanoStatus && window.onGeminiNanoStatus(${JSONObject.quote(payload.toString())});")
                        }
                    } catch (e: Throwable) {
                        runCatching { CrashLog.append(applicationContext, CrashLog.describe(e)) }
                        val payload = JSONObject().apply {
                            put("status", "unavailable")
                            put("selected", selected)
                            put("error", e.message ?: "Download failed")
                        }
                        runJs("window.onGeminiNanoStatus && window.onGeminiNanoStatus(${JSONObject.quote(payload.toString())});")
                    }
                }
            }
        }

        /** Report a problem: device, Android version and recorded crashes (JSON). */
        @JavascriptInterface
        fun getErrorReport(): String = CrashLog.reportJson(applicationContext)

        @JavascriptInterface
        fun clearErrorLog() = CrashLog.clear(applicationContext)

        /** Opens a new GitHub issue for Dailies in the browser (only that page). */
        @JavascriptInterface
        fun openIssuePage(url: String) {
            if (!url.startsWith("https://github.com/molamolaguy/Dailies/issues/new")) return
            runOnUiThread { openExternal(url.toUri()) }
        }

        /** Checks every game's link; replies via window.onLinksChecked(requestId, json). */
        @JavascriptInterface
        fun checkLinks(requestId: Int, gamesJson: String) {
            Thread {
                val json = GameHealth.checkLinks(gamesJson) { url -> renderPageBlocking(url) }
                runOnUiThread { if (!isFinishing && !isDestroyed) runJs("window.onLinksChecked && window.onLinksChecked($requestId, ${jsQuote(json)})") }
            }.start()
        }

        /** Looks for sharper game icons; replies via window.onIconsRefreshed(requestId, json). */
        @JavascriptInterface
        fun refreshIcons(requestId: Int, gamesJson: String) {
            Thread {
                val json = GameHealth.refreshIcons(gamesJson, faviconCache) { url -> renderPageBlocking(url) }
                runOnUiThread { if (!isFinishing && !isDestroyed) runJs("window.onIconsRefreshed && window.onIconsRefreshed($requestId, ${jsQuote(json)})") }
            }.start()
        }

        @JavascriptInterface
        fun getStorageInfo(): String = GameHealth.storageInfo(applicationContext)

        /** Clears the chosen caches (JSON array of kinds); returns about how many bytes were freed. */
        private fun dirSizeBytes(f: File): Long = when {
            !f.exists() -> 0L
            f.isFile -> f.length()
            else -> f.listFiles()?.sumOf { dirSizeBytes(it) } ?: 0L
        }

        private fun webViewCacheExtraBytes(): Long {
            val wvRoot = File(applicationInfo.dataDir, "app_webview")
            return listOf("Cache", "Code Cache", "GPUCache", "Default/Cache", "Default/Code Cache", "Default/GPUCache")
                .sumOf { dirSizeBytes(File(wvRoot, it)) }
        }

        @JavascriptInterface
        fun clearStorage(kindsJson: String): Long {
            val kinds = runCatching { JSONArray(kindsJson).let { a -> (0 until a.length()).map { a.getString(it) }.toSet() } }.getOrDefault(emptySet())
            val beforeExtra = if ("web" in kinds) webViewCacheExtraBytes() else 0L
            val before = GameHealth.totalOf(GameHealth.storageInfo(applicationContext), kinds) + beforeExtra
            GameHealth.clearFiles(applicationContext, kinds)
            if ("icons" in kinds && faviconCacheDelegate.isInitialized()) {
                faviconCache.clearMemoryState()
            }
            if ("web" in kinds) {
                val cleared = java.util.concurrent.CountDownLatch(1)
                runOnUiThread {
                    try {
                        if (::webView.isInitialized && !isDestroyed) {
                            runCatching { webView.clearCache(true) }
                        }
                    } finally {
                        cleared.countDown()
                    }
                }
                runCatching { cleared.await(250L, java.util.concurrent.TimeUnit.MILLISECONDS) }
            }
            val afterExtra = if ("web" in kinds) webViewCacheExtraBytes() else 0L
            val after = GameHealth.totalOf(GameHealth.storageInfo(applicationContext), kinds) + afterExtra
            return (before - after).coerceAtLeast(0L)
        }

        /** Cancels any in-flight Add Game website scrape / PageRenderer load when the modal closes. */
        @JavascriptInterface
        fun cancelWebsiteScrape() {
            cancelledScrapeRequestId = latestScrapeRequestId
            runOnUiThread { scrapePageRenderer?.cancel() }
        }

        /** Fetches the URL on a single-thread executor; only spins up [PageRenderer] under [renderLock] when plain HTTP misses metadata. */
        @JavascriptInterface
        fun scrapeWebsite(requestId: Int, rawUrl: String) {
            if (requestId > latestScrapeRequestId) latestScrapeRequestId = requestId
            try {
                scrapeExecutor.execute {
                    if (requestId <= cancelledScrapeRequestId || isFinishing || isDestroyed) return@execute
                    val res = WebsiteScraper.fetchAndScrapeWithFallback(
                        rawUrl = rawUrl,
                        shouldRender = { plain ->
                            if (requestId <= cancelledScrapeRequestId || isFinishing || isDestroyed) false
                            else {
                                val parsed = plain.optJSONObject("parsed")
                                !plain.optBoolean("ok", false) ||
                                    parsed == null ||
                                    parsed.optString("name").isBlank() ||
                                    parsed.optString("description").isBlank() ||
                                    !parsed.optBoolean("scheduleDetected", false)
                            }
                        },
                        render = {
                            if (requestId <= cancelledScrapeRequestId || isFinishing || isDestroyed) null
                            else renderPageBlocking(rawUrl, forScrape = true)
                        }
                    )
                    if (requestId <= cancelledScrapeRequestId || isFinishing || isDestroyed) return@execute
                    res.put("requestId", requestId)
                    val payload = res.toString()
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed && requestId > cancelledScrapeRequestId) {
                            runJs("window.onWebsiteScraped && window.onWebsiteScraped(${jsSafeJson(payload)})")
                        }
                    }
                }
            } catch (e: Exception) {
                // Executor shut down because the activity is being destroyed.
            }
        }

        // ---- New York Times Games Account Syncing ----

        @JavascriptInterface
        fun getNytSyncStatus(): String = NytGamesSync.statusJson(applicationContext)

        @JavascriptInterface
        fun setNytSyncPrefs(autoSync: Boolean, selectedGamesJson: String) {
            NytGamesSync.savePrefs(applicationContext, autoSync, selectedGamesJson)
        }

        @JavascriptInterface
        fun setNytMuteAlertsWithApp(enabled: Boolean): String {
            val appCtx = applicationContext
            NytGamesSync.setMuteAlertsWithNytApp(appCtx, enabled)
            Thread { runCatching { DailyRefreshWorker.scheduleNextReset(appCtx) } }.start()
            return NytGamesSync.statusJson(appCtx)
        }

        @JavascriptInterface
        fun setNytOpenInApp(enabled: Boolean): String {
            val appCtx = applicationContext
            NytGamesSync.setOpenInNytApp(appCtx, enabled)
            return NytGamesSync.statusJson(appCtx)
        }

        @JavascriptInterface
        fun openNytLogin(themeJson: String?) {
            runOnUiThread {
                if (!isFinishing && !isDestroyed) openNytLoginPage(themeJson)
            }
        }

        @JavascriptInterface
        fun signOutNyt(): String {
            NytGamesSync.signOut(applicationContext)
            return NytGamesSync.statusJson(applicationContext)
        }

        @JavascriptInterface
        fun clearNytPendingResults() {
            NytGamesSync.clearPendingResults(applicationContext)
        }

        @JavascriptInterface
        fun consumeNytPendingResults(keysJson: String) {
            NytGamesSync.consumePendingResults(applicationContext, keysJson)
        }

        @JavascriptInterface
        fun syncNytNow(force: Boolean) {
            triggerNytSyncAsync(force)
        }

        @JavascriptInterface
        fun startNytHistoryImport(rangeKey: String) {
            val appCtx = applicationContext
            Thread {
                val json = try {
                    var lastProgressSentAt = 0L
                    val outcome = NytGamesSync.importHistory(appCtx, rangeKey) { pct, found, title ->
                        val now = SystemClock.elapsedRealtime()
                        if (pct >= 100 || now - lastProgressSentAt >= 120L) {
                            lastProgressSentAt = now
                            runOnUiThread {
                                if (!isFinishing && !isDestroyed) {
                                    runJs("window.onNytImportProgress && window.onNytImportProgress($pct, $found, ${jsQuote(title)})")
                                }
                            }
                        }
                    }
                    outcome.toJson {
                        put("range", rangeKey)
                        put("status", JSONObject(NytGamesSync.statusJson(appCtx)))
                    }
                } catch (t: Throwable) {
                    runCatching { CrashLog.append(appCtx, "NYT history import failed: ${t.javaClass.simpleName}") }
                    JSONObject()
                        .put("ok", false)
                        .put("message", "Couldn't finish NYT history import. Try again.")
                        .put("range", rangeKey)
                        .apply { runCatching { put("status", JSONObject(NytGamesSync.statusJson(appCtx))) } }
                        .toString()
                }
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        runJs("window.onNytImportDone && window.onNytImportDone(${jsSafeJson(json)})")
                    }
                }
            }.start()
        }

        @JavascriptInterface
        fun cancelNytHistoryImport() {
            NytGamesSync.cancelHistoryImport()
        }
    }

    companion object {
        /** The running hub, for reporting install progress from the package installer's callback. */
        @Volatile private var current: java.lang.ref.WeakReference<HubActivity>? = null

        /** Launches Android's update confirmation from the foreground hub if resumed (avoids Android 14+ BAL blocks). */
        fun launchUpdateConfirm(confirm: Intent): Boolean {
            val a = current?.get() ?: return false
            if (a.isFinishing || a.isDestroyed || !a.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) return false
            a.runOnUiThread {
                if (!a.isFinishing && !a.isDestroyed) {
                    runCatching { a.startActivity(confirm) }
                        .onFailure {
                            if (UpdateInstaller.postConfirmNotification(a.applicationContext, confirm)) {
                                reportUpdateStatus("confirming", 100, null)
                            } else {
                                reportUpdateStatus("error", -1, "Allow notifications or try installing the update again.")
                            }
                        }
                }
            }
            return true
        }

        /** Tells the hub page how an in-app update is going (state: downloading / installing / confirming / permission / error). */
        fun reportUpdateStatus(state: String, percent: Int, message: String?) {
            val a = current?.get() ?: return
            if (state == "error") a.updateHadError.set(true)
            else if (state == "confirming" && a.updateHadError.get()) return
            val json = JSONObject().put("state", state).put("percent", percent).put("message", message ?: "").toString()
            a.runOnUiThread { a.runJs("window.onUpdateStatus && window.onUpdateStatus(${a.jsSafeJson(json)})") }
        }

        /** Pushes fresh popular-game link check overrides to the live hub page if open. */
        fun notifyCatalogLinksUpdated(json: String) {
            val a = current?.get() ?: return
            if (a.isFinishing || a.isDestroyed) return
            a.runOnUiThread {
                if (!a.isFinishing && !a.isDestroyed) {
                    a.runJs("window.onCatalogLinksUpdated && window.onCatalogLinksUpdated(${a.jsSafeJson(json)})")
                }
            }
        }

        /** Notifies a live hub WebView that background reminder sync queued fresh NYT results. */
        fun notifyNytPendingIfAlive() {
            val a = current?.get() ?: return
            if (a.isFinishing || a.isDestroyed) return
            val appCtx = a.applicationContext
            Thread {
                val json = NytGamesSync.statusJson(appCtx)
                a.runOnUiThread {
                    if (!a.isFinishing && !a.isDestroyed) {
                        a.runJs("window.onNytPendingAvailable && window.onNytPendingAvailable(${a.jsSafeJson(json)})")
                    }
                }
            }.start()
        }

        private const val ASSET_PREFIX = "file:///android_asset/"
        /** Longest a pasted link's page is rendered for (PageRenderer). */
        private const val RENDER_TIMEOUT_MS = 8_000L
        /** Longest the launch screen waits for the hub to draw before showing it anyway. */
        private const val STARTUP_NYT_SYNC_CAP_MS = 1_200L
        private const val MAX_LAUNCH_HOLD_MS = 2_200L
        private const val MAX_WARMUP_MS = 1_400L
        private const val HUB_RENDERER_CRASH_WINDOW_MS = 60_000L
        private const val MAX_IMPORT_BYTES = 50 * 1024 * 1024
        /** Characters per slice when handing an imported backup to the page. */
        private const val IMPORT_CHUNK_CHARS = 512 * 1024
    }
}
