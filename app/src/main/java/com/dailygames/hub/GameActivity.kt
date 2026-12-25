package com.dailygames.hub

import androidx.core.graphics.toColorInt
import androidx.core.net.toUri
import androidx.core.graphics.drawable.toDrawable
import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.DownloadManager
import android.content.ClipboardManager
import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.SystemClock
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.PixelCopy
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.view.animation.PathInterpolator
import android.view.inputmethod.EditorInfo
import android.webkit.CookieManager
import android.webkit.DownloadListener
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.ComponentDialog
import androidx.activity.OnBackPressedCallback
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsAnimationCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.ServiceWorkerClientCompat
import androidx.webkit.ServiceWorkerControllerCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.charset.Charset
import java.util.UUID
import java.lang.ref.WeakReference
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.Locale
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Full-screen Material 3 Expressive game player with Edge-to-Edge display, Scaffold window insets
 * (including IME soft keyboard insets), Predictive Back support, and Android 12+ Dynamic Wallpaper colors.
 */
class GameActivity : ComponentActivity() {

    override fun attachBaseContext(newBase: android.content.Context) {
        super.attachBaseContext(newBase)
        val mode = ThemePrefs.mode(newBase)
        val forceNight = mode == "dark" &&
            GamePrefs.darkPages(newBase) &&
            !ThemePrefs.systemIsDark(newBase)
        val forceLight = mode == "light" && ThemePrefs.systemIsDark(newBase)
        if (forceNight) {
            applyOverrideConfiguration(Configuration().apply {
                uiMode = Configuration.UI_MODE_NIGHT_YES
            })
        } else if (forceLight) {
            applyOverrideConfiguration(Configuration().apply {
                uiMode = Configuration.UI_MODE_NIGHT_NO
            })
        }
    }

    private lateinit var webView: WebView
    private lateinit var webContainer: FrameLayout
    private lateinit var progress: ProgressBar
    private lateinit var root: LinearLayout
    @Volatile private var gameId = ""
    private var gameUrl = ""
    /** Effective URL after an initial server-side redirect before user interaction. */
    private var effectiveGameUrl = ""
    /** Enabled while there is page history, an overlay card, or fullscreen to undo (predictive back, K1). */
    private val backCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = handleGameBackPress()
    }
    private lateinit var container: FrameLayout
    private var customView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null
    private var fileChooserCallback: ValueCallback<Array<Uri>>? = null
    private var openLogOnReturn = false
    private var foregroundMs = 0L
    private var resumedAt = 0L
    private var gameName = ""
    /** The game's own host: per-site ad-blocking choices are keyed on the game, not wherever it navigated. */
    @Volatile private var gameHost = ""
    private var initialHost = ""
    private var surfaceColor = 0
    private var titleColor = Color.WHITE
    /** Last http(s) page shown, so a replacement WebView can reload it after the renderer is gone. */
    private var lastPageUrl: String? = null
    private var lastRendererCrashAt = 0L
    private var lastRendererGoneAt = 0L
    /** Last real touch / key press anywhere in the player (elapsedRealtime). Pages can't fake these. */
    @Volatile private var lastUserInputAt = 0L
    private var hasUserInteracted = false
    private var lastNightMode = 0

    // ---- Share-result capture (layer 1: clipboard listener, layer 2: page share/copy hooks) ----
    private var openedAt = System.currentTimeMillis()

    // ---- Today's games (switch between them without going back to the hub) ----
    private class LineupGame(
        val id: String,
        val name: String,
        val url: String,
        var done: Boolean,
        var loggedResult: Boolean = false,
        val category: String = "",
        val maxTries: String = "",
        val desc: String = ""
    )
    private val lineup = ArrayList<LineupGame>()
    private var gameCategory = ""
    private var gameMaxTries = ""
    private var gameDesc = ""
    /** This game's files preloaded after its reset (PageCache), or null. */
    @Volatile private var preloaded: PageCache.Index? = null
    @Volatile private var preloadLatch: CountDownLatch? = null

    private fun loadPreloaded(id: String) {
        preloaded = null
        val latch = CountDownLatch(1)
        preloadLatch = latch
        val app = applicationContext
        Thread {
            try {
                val idx = PageCache.load(app, id)
                if (gameId == id && preloadLatch === latch) preloaded = idx
            } finally {
                latch.countDown()
            }
        }.start()
    }

    /** Play all: after each result the player moves on to the next unplayed game by itself. */
    private var playAll = false
    private var autoNext: Runnable? = null
    private var autoNextPill: TextView? = null
    private var autoNextName = ""
    /** Results of games played earlier in this player session, handed to the hub on return. */
    private var earlierResults = JSONArray()
    private var titleView: TextView? = null
    private var logPill: TextView? = null
    private var clearHistoryOnLoad = false
    /** History is cleared again once the new game's page has finished loading (see [switchToGame]). */
    private var clearHistoryAtFinish = false
    /** From [switchToGame] until the new game's page is on screen: the old page can't report results. */
    private var switching = false
    private val endSwitch = Runnable { switching = false }
    private var inFinish = false
    private var findResults = true
    /** True when the active game was already completed with a logged result before entering. */
    private var currentGameLoggedResult = false
    private var shareHookScriptHandler: androidx.webkit.ScriptHandler? = null
    private var darkPagesScriptHandler: androidx.webkit.ScriptHandler? = null
    /** Marks the page hook's messages as the app's own; the page can't read it (see share-hook.js). */
    private val pageKey: String = UUID.randomUUID().toString().replace("-", "")
    /** After the hook says it pressed a Share button: windows, other apps and downloads stay shut. */
    @Volatile private var probeGuardUntil = 0L
    /** A found result counts only right after the hook pressed a button, and once per page. */
    private var probeAcceptUntil = 0L
    private var probeResultsThisPage = 0
    private var lastPromptAt = 0L
    private val openPopups = ArrayList<PopupWindow>()
    private var zoomDialog: ComponentDialog? = null
    private var capturedShare: String? = null
    /** The captured result was confirmed by the player (an on-screen result they chose to log, 1.8.3). */
    private var capturedConfirmed = false
    /** An on-screen result was offered on this page already (once per page). */
    private var screenOfferedThisPage = false
    private var screenPrompt: View? = null
    private var capturedAt = 0L
    private var autoLogEnabled = true
    private var clipboardManager: ClipboardManager? = null
    private val clipListener = ClipboardManager.OnPrimaryClipChangedListener { onClipboardChanged() }
    private lateinit var banner: TextView
    private val hideBanner = Runnable { if (::banner.isInitialized) banner.animate().alpha(0f).setDuration(220).withEndAction { banner.visibility = View.GONE } }

    @Volatile private var selectMenuOpen = false
    @Volatile private var lastDownloadConsumedAt = 0L
    private fun isAutoLogActive(): Boolean = autoLogEnabled && !currentGameLoggedResult

    // ---- Ad blocking ----
    private var blockAdsSetting = true
    @Volatile private var adBlockActive = false
    @Volatile private var pageHost: String? = null
    private val blockedCount = AtomicInteger(0)
    private val shieldUpdatePending = AtomicBoolean(false)
    private var shieldPill: TextView? = null
    private val cosmeticExecutor = Executors.newSingleThreadExecutor()

    // ---- Popup windows (sign-in popups, same-site target=_blank) ----
    private var popupView: WebView? = null
    private var popupDialog: ComponentDialog? = null

    // ---- Upload pickers (Activity Result API). Images/videos use the system Photo Picker, which needs
    // no storage permission; any other file type uses the Storage Access Framework document picker.
    private val pickOneMedia = registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        deliverFiles(listOfNotNull(uri))
    }
    private val pickManyMedia = registerForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(MAX_UPLOADS)) { uris ->
        deliverFiles(uris)
    }
    private val pickOneDocument = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        deliverFiles(listOfNotNull(uri))
    }
    private val pickManyDocuments = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        deliverFiles(uris)
    }
    /** Bundled Google Sans Flex (bold instance, res/font, SIL OFL) cached process-wide across game opens. */
    private val googleSansBold: Typeface
        get() = cachedGoogleSansBold ?: (runCatching {
            androidx.core.content.res.ResourcesCompat.getFont(applicationContext, R.font.google_sans_bold)
        }.getOrNull() ?: Typeface.DEFAULT_BOLD).also { cachedGoogleSansBold = it }

    private var skipInitialResumeStoreCheck = false

    override fun onCreate(savedInstanceState: Bundle?) {
        // Pages see the app's theme as prefers-color-scheme (light theme → light pages).
        if (ThemePrefs.isLight(this)) setTheme(R.style.Theme_Dailies_Light)
        super.onCreate(savedInstanceState)
        CrashLog.install(this)
        skipInitialResumeStoreCheck = savedInstanceState == null

        gameId = intent.getStringExtra(EXTRA_ID).orEmpty()
        gameName = intent.getStringExtra(EXTRA_NAME).orEmpty().ifBlank { "Daily Game" }
        gameUrl = intent.getStringExtra(EXTRA_URL).orEmpty()
        // After switching games and a recreate, carry on with the game that was on screen.
        savedInstanceState?.getString(STATE_GAME_ID)?.takeIf { it.isNotEmpty() }?.let { id ->
            gameId = id
            gameName = savedInstanceState.getString(STATE_GAME_NAME).orEmpty().ifBlank { "Daily Game" }
            gameUrl = savedInstanceState.getString(STATE_GAME_URL).orEmpty()
        }
        effectiveGameUrl = gameUrl
        readLineup(savedInstanceState?.getString(STATE_LINEUP) ?: intent.getStringExtra(EXTRA_LINEUP))
        lineup.firstOrNull { it.id == gameId }?.let { active ->
            gameCategory = active.category
            gameMaxTries = active.maxTries
            gameDesc = active.desc
        }
        currentGameLoggedResult = savedInstanceState?.takeIf { it.containsKey(STATE_LOGGED_RESULT) }
            ?.getBoolean(STATE_LOGGED_RESULT)
            ?: lineup.firstOrNull { it.id == gameId }?.loggedResult
            ?: intent.getBooleanExtra(EXTRA_LOGGED_RESULT, false)
        loadPreloaded(gameId)
        playAll = savedInstanceState?.getBoolean(STATE_PLAY_ALL) ?: intent.getBooleanExtra(EXTRA_PLAY_ALL, false)
        savedInstanceState?.getString(STATE_EARLIER)?.let { earlierResults = runCatching { JSONArray(it) }.getOrDefault(JSONArray()) }

        if (!gameUrl.startsWith("https://", true) && !gameUrl.startsWith("http://", true)) {
            finish()
            return
        }
        var restoredBarCollapsed = false
        if (savedInstanceState != null) {
            openedAt = savedInstanceState.getLong(STATE_OPENED_AT, openedAt)
            if (savedInstanceState.containsKey(STATE_OPENED_ELAPSED)) {
                val age = savedInstanceState.getLong(STATE_OPENED_ELAPSED, 0L).coerceAtLeast(0L)
                openedAtElapsed = (SystemClock.elapsedRealtime() - age).coerceAtLeast(0L)
            } else {
                openedAtElapsed = SystemClock.elapsedRealtime()
            }
            capturedShare = savedInstanceState.getString(STATE_SHARE_TEXT)
            capturedConfirmed = savedInstanceState.getBoolean(STATE_SHARE_CONFIRMED, false)
            capturedAt = savedInstanceState.getLong(STATE_SHARE_AT, 0L)
            foregroundMs = savedInstanceState.getLong(STATE_FOREGROUND_MS, 0L)
            openLogOnReturn = savedInstanceState.getBoolean(STATE_OPEN_LOG, false)
            lastClipStampChecked = savedInstanceState.getLong(STATE_CLIP_STAMP, 0L)
            clearHistoryAtFinish = savedInstanceState.getBoolean(STATE_CLEAR_HISTORY, false)
            lastPageUrl = savedInstanceState.getString(STATE_LAST_PAGE_URL)
            hasUserInteracted = savedInstanceState.getBoolean(STATE_USER_INTERACTED, false)
            restoredBarCollapsed = savedInstanceState.getBoolean(STATE_BAR_COLLAPSED, false)
            savedInstanceState.getString(STATE_EFFECTIVE_GAME_URL)
                ?.takeIf { it.startsWith("https://", true) || it.startsWith("http://", true) }
                ?.let { effectiveGameUrl = it }
        }
        autoLogEnabled = GamePrefs.autoLogShare(this)
        findResults = GamePrefs.findResults(this)
        blockAdsSetting = GamePrefs.blockAds(this)
        keepScreenAwakeActive = GamePrefs.keepScreenAwake(this)
        muteGameAudioActive = GamePrefs.muteGameAudio(this)
        smartTimerPauseActive = GamePrefs.smartTimerPause(this)
        collapsibleBarActive = GamePrefs.collapsibleGameBar(this)
        geminiHelperActive = GamePrefs.geminiHelper(this) &&
            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O ||
                GeminiApiClient.isApiProfile(GamePrefs.agenticModel(this)) ||
                GamePrefs.hasAgenticApiKey(this))
        if (keepScreenAwakeActive) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        val psCtx = applicationContext
        bgIoExecutor.execute {
            runCatching { PublicSuffix.ensureLoaded(psCtx) }
            runCatching {
                listOf("game/dark-pages.js", "game/share-hook.js", "game/cosmetic.js", "game/select-menu.js", "game/download-hook.js")
                    .forEach { pageScript(it) }
            }
        }
        initialHost = gameUrl.toUri().host?.lowercase(Locale.US).orEmpty()
        gameHost = effectiveGameUrl.toUri().host?.lowercase(Locale.US).orEmpty().ifEmpty { initialHost }
        pageHost = gameHost.ifEmpty { null }
        adBlockActive = blockAdsSetting && !GamePrefs.isSiteAllowed(this, gameHost)
        if (blockAdsSetting) AdBlocker.warmUp(this)

        setResultWithLog(openLogOnReturn)

        // Same Display settings as the hub: light / dark theme, AMOLED black, wallpaper colours (Android 12+).
        lastNightMode = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        val light = ThemePrefs.isLight(this)
        val barStyle = if (light) {
            SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
        } else {
            SystemBarStyle.dark(Color.TRANSPARENT)
        }
        enableEdgeToEdge(statusBarStyle = barStyle, navigationBarStyle = barStyle)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            }
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isNavigationBarContrastEnforced = false
        }
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = light
            isAppearanceLightNavigationBars = light
        }
        val amoled = ThemePrefs.isAmoled(this)
        val isDynamic = ThemePrefs.isDynamic(this)
        surfaceColor = ThemePrefs.surfaceColor(this)
        val containerColor0 = when {
            light && isDynamic -> getColor(android.R.color.system_neutral2_50)
            light -> LIGHT_CONTAINER
            amoled -> Color.BLACK
            isDynamic -> getColor(android.R.color.system_neutral2_800)
            else -> CONTAINER
        }
        val primaryColor0 = when { light && isDynamic -> getColor(android.R.color.system_accent1_600); light -> LIGHT_PRIMARY; isDynamic -> getColor(android.R.color.system_accent1_200); else -> PRIMARY }
        val onPrimaryColor0 = when { light -> Color.WHITE; isDynamic -> getColor(android.R.color.system_accent1_800); else -> ON_PRIMARY }
        val primaryContainerColor0 = when { light && isDynamic -> getColor(android.R.color.system_accent1_100); light -> LIGHT_PRIMARY_CONTAINER; isDynamic -> getColor(android.R.color.system_accent1_700); else -> PRIMARY_CONTAINER }
        val onPrimaryContainerColor0 = when { light && isDynamic -> getColor(android.R.color.system_accent1_900); light -> LIGHT_ON_PRIMARY_CONTAINER; isDynamic -> getColor(android.R.color.system_accent1_100); else -> ON_PRIMARY_CONTAINER }
        titleColor = if (light) LIGHT_ON_SURFACE else Color.WHITE
        // The hub's colour theme or gold accents, when one is on.
        val themed = ThemePrefs.playerColors(this)
        val containerColor = if (amoled) containerColor0 else themed["container"] ?: containerColor0
        val primaryColor = themed["primary"] ?: primaryColor0
        val onPrimaryColor = themed["onPrimary"] ?: onPrimaryColor0
        val primaryContainerColor = themed["primaryContainer"] ?: primaryContainerColor0
        val onPrimaryContainerColor = themed["onPrimaryContainer"] ?: onPrimaryContainerColor0
        barColors = intArrayOf(containerColor, primaryContainerColor, onPrimaryContainerColor)
        accentColor = if (light) primaryColor else primaryContainerColor
        accentColors = intArrayOf(primaryColor, onPrimaryColor)
        menuColors = selectMenuColors(light, containerColor, titleColor, primaryColor, primaryContainerColor, onPrimaryContainerColor)

        // ---- Top app bar (Material 3 Expressive tonal pills + Google Sans) ----
        // On phones < 430dp wide, "Collapse game bar" moves into the More menu and bar icon pills
        // tighten slightly so Back + Title (minWidth 88dp) + Next + Shield + AI + More + Log all fit cleanly.
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = barBackground(containerColor, light)
            setPadding(dp(BAR_SIDE_PADDING), dp(6), dp(BAR_SIDE_PADDING), dp(7))
        }
        topBarActionPills.clear()
        val backPill = pill("", "Back to hub", primaryContainerColor, onPrimaryContainerColor, R.drawable.ic_bar_arrow_back) { finish() }.apply {
            (layoutParams as? LinearLayout.LayoutParams)?.marginStart = 0
        }
        topBarActionPills.add(backPill)
        bar.addView(backPill)
        val switchable = lineup.size > 1
        titleView = TextView(this).apply {
            text = gameName
            contentDescription = if (switchable) "$gameName. Switch game" else gameName
            setTextColor(titleColor)
            textSize = 15.5f
            typeface = googleSansBold
            // Google Sans's extra top/bottom font padding is uneven; without it text centres on its letters.
            includeFontPadding = false
            setSingleLine(true)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            minWidth = dp(88)
            gravity = Gravity.CENTER_VERTICAL
            minHeight = dp(48)
            if (switchable) {
                // Tap the title to switch to another of today's games.
                androidx.core.content.ContextCompat.getDrawable(this@GameActivity, R.drawable.ic_bar_expand)?.mutate()?.let { icon ->
                    icon.setBounds(0, 0, dp(18), dp(18))
                    setCompoundDrawablesRelative(null, null, icon, null)
                    androidx.core.widget.TextViewCompat.setCompoundDrawableTintList(this, ColorStateList.valueOf(titleColor))
                    compoundDrawablePadding = dp(4)
                }
                isClickable = true
                setOnClickListener { v -> showGameSwitcher(v) }
            }
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(8)
                marginEnd = dp(2)
            }
        }
        bar.addView(titleView)
        if (switchable) {
            val nextBtn = pill("", "Next game", primaryContainerColor, onPrimaryContainerColor, R.drawable.ic_bar_next) { playNextGame() }
            topBarActionPills.add(nextBtn)
            bar.addView(nextBtn)
        }
        if (blockAdsSetting) {
            shieldPill = pill("", "Ad blocking", primaryContainerColor, onPrimaryContainerColor,
                if (adBlockActive) R.drawable.ic_bar_shield else R.drawable.ic_bar_shield_off) { toggleSiteAdBlocking() }
            bar.addView(shieldPill)
        }
        if (geminiHelperActive) {
            val waveIcon = GeminiSparkleDrawable(dp(20), lightTheme = ThemePrefs.isLight(this)).also { topBarSparkle = it }
            val aiBtn = pill("", "Agentic Assistance", primaryContainerColor, onPrimaryContainerColor) {
                toggleGeminiOverlay()
            }.apply {
                setCompoundDrawablesRelative(waveIcon, null, null, null)
                androidx.core.widget.TextViewCompat.setCompoundDrawableTintList(this, null)
            }
            topBarActionPills.add(aiBtn)
            bar.addView(aiBtn)
        }
        if (collapsibleBarActive) {
            collapseBarPill = pill("", "Collapse game bar", primaryContainerColor, onPrimaryContainerColor, R.drawable.ic_bar_collapse) {
                setTopBarCollapsed(true)
            }.also { p ->
                topBarActionPills.add(p)
                bar.addView(p)
            }
        }
        // Reload, Open in browser, Zoom (and Collapse game bar) live in the More menu.
        val moreBtn = pill("", "More options", primaryContainerColor, onPrimaryContainerColor, R.drawable.ic_bar_more) { v -> showMoreMenu(v) }
        topBarActionPills.add(moreBtn)
        bar.addView(moreBtn)
        logPill = pill("Log", "Log today's result", primaryColor, onPrimaryColor, R.drawable.ic_bar_check) {
            setResultWithLog(true)
            finish()
        }.apply {
            visibility = if (currentGameLoggedResult || NytGamesSync.isActivelyManagedUrl(this@GameActivity, gameUrl)) View.GONE else View.VISIBLE
        }
        bar.addView(logPill)
        topBarView = bar
        applyResponsiveTopBarMetrics()

        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progressTintList = ColorStateList.valueOf(primaryColor)
            progressBackgroundTintList = ColorStateList.valueOf(Color.TRANSPARENT)
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(3), Gravity.TOP)
        }

        webView = createGameWebView()
        webContainer = FrameLayout(this).apply {
            setBackgroundColor(surfaceColor)
            addView(webView)
            addView(progress)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }

        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(surfaceColor)
            addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(webContainer)
        }
        banner = TextView(this).apply {
            setTextColor(onPrimaryContainerColor)
            textSize = 13f
            typeface = googleSansBold
            // Google Sans's extra top/bottom font padding is uneven; without it text centres on its letters.
            includeFontPadding = false
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(10), dp(16), dp(10))
            background = GradientDrawable().apply {
                cornerRadius = dp(24).toFloat()
                setColor(primaryContainerColor)
                setStroke(maxOf(1, dp(1)), sheetStrokeColor())
            }
            elevation = dp(6).toFloat()
            visibility = View.GONE
            androidx.core.content.ContextCompat.getDrawable(this@GameActivity, R.drawable.ic_bar_check)?.mutate()?.let { icon ->
                icon.setBounds(0, 0, dp(18), dp(18))
                setCompoundDrawablesRelative(icon, null, null, null)
                androidx.core.widget.TextViewCompat.setCompoundDrawableTintList(this, ColorStateList.valueOf(onPrimaryContainerColor))
                compoundDrawablePadding = dp(8)
            }
        }
        container = object : FrameLayout(this) {
            override fun requestChildRectangleOnScreen(child: View, rectangle: Rect, immediate: Boolean): Boolean {
                // Never allow EditText cursor focus inside the floating AI card to pan container or ViewRootImpl.
                if (child === geminiCard || imeOwnedByGemini) return false
                return super.requestChildRectangleOnScreen(child, rectangle, immediate)
            }

            override fun scrollTo(x: Int, y: Int) {
                if (imeOwnedByGemini && (x != 0 || y != 0)) {
                    super.scrollTo(0, 0)
                    return
                }
                super.scrollTo(x, y)
            }
        }.apply {
            setBackgroundColor(surfaceColor)
            addView(root, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            addView(banner, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dp(28); marginStart = dp(16); marginEnd = dp(16) })
        }
        if (collapsibleBarActive) {
            collapsedBarPill = buildCollapsedBarPill(containerColor, titleColor).also { pillView ->
                container.addView(
                    pillView,
                    FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        Gravity.TOP or Gravity.CENTER_HORIZONTAL
                    ).apply { topMargin = dp(8) }
                )
            }
            if (restoredBarCollapsed) {
                barCollapsed = true
                bar.visibility = View.GONE
                collapsedBarPill?.apply {
                    visibility = View.VISIBLE
                    alpha = 1f
                }
            }
        }
        setUpPageHooks()
        installServiceWorkerFilter(this)

        // Scaffold Window Insets listener: includes both systemBars/cutout AND IME keyboard insets (K2).
        // When the keyboard opens for the floating AI overlay (`imeOwnedByGemini`), the underlying WebView
        // receives zero IME bottom padding, zero ViewRootImpl panning, and stays freely scrollable/pannable
        // underneath while `geminiCard` glides smoothly above the keyboard purely via GPU `translationY`.
        ViewCompat.setOnApplyWindowInsetsListener(container) { _, windowInsets ->
            val sysBars = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val tappableNav = windowInsets.getInsets(WindowInsetsCompat.Type.tappableElement())
            val ime = windowInsets.getInsets(WindowInsetsCompat.Type.ime())
            val wasImeOpen = lastImeBottomPx > 0
            val imeChanged = lastImeBottomPx != ime.bottom
            lastImeBottomPx = ime.bottom
            lastSysBottomInsetPx = sysBars.bottom

            if (wasImeOpen && ime.bottom == 0 && imeOwnedByGemini) {
                // Keyboard was dismissed (e.g. via system Back / down-arrow or Send): restore normal WebView focus.
                geminiInputFocused = false
                if (geminiInputView?.hasFocus() == true) {
                    geminiInputView?.clearFocus()
                }
                setWebViewTouchFocusEnabled(true)
            }
            if (ime.bottom == 0 && !geminiInputFocused && geminiInputView?.hasFocus() != true) {
                if (imeOwnedByGemini) {
                    imeOwnedByGemini = false
                    setGeminiSoftInputAdjustNothing(false)
                    setWebViewTouchFocusEnabled(true)
                }
            } else if (geminiCard?.visibility == View.VISIBLE && (geminiInputFocused || geminiInputView?.hasFocus() == true)) {
                imeOwnedByGemini = true
                setGeminiSoftInputAdjustNothing(true)
                if (ime.bottom > 0) setWebViewTouchFocusEnabled(false)
            }
            if (imeOwnedByGemini && container.scrollY != 0) {
                container.scrollTo(0, 0)
            }
            val imeForGeminiOverlay = imeOwnedByGemini
            val webImeBottom = if (imeForGeminiOverlay) 0 else ime.bottom

            val density = resources.displayMetrics.density.coerceAtLeast(1f)
            lastSafeBottomDp = (sysBars.bottom / density).toInt()
            lastSafeLeftDp = (sysBars.left / density).toInt()
            lastSafeRightDp = (sysBars.right / density).toInt()
            lastTopInsetPx = sysBars.top
            lastLeftInsetPx = sysBars.left
            lastRightInsetPx = sysBars.right
            bar.setPadding(
                dp(BAR_SIDE_PADDING) + sysBars.left,
                dp(6) + sysBars.top,
                dp(BAR_SIDE_PADDING) + sysBars.right,
                dp(7)
            )
            val overlayBottomInset = maxOf(sysBars.bottom, ime.bottom)
            lastBottomInsetPx = overlayBottomInset
            val rootTopPad = if (barCollapsed && bar.visibility == View.GONE) sysBars.top else 0
            val rootBottomPad = when {
                webImeBottom > 0 -> webImeBottom
                tappableNav.bottom > 0 -> sysBars.bottom
                else -> 0
            }
            if (root.paddingTop != rootTopPad || root.paddingBottom != rootBottomPad) {
                root.setPadding(0, rootTopPad, 0, rootBottomPad)
            }
            (webContainer.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
                if (lp.leftMargin != sysBars.left || lp.rightMargin != sysBars.right) {
                    lp.leftMargin = sysBars.left
                    lp.rightMargin = sysBars.right
                    webContainer.layoutParams = lp
                }
            }
            (collapsedBarPill?.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
                lp.topMargin = sysBars.top + dp(6)
                collapsedBarPill?.layoutParams = lp
            }
            // Non-draggable sheets follow overlayBottomInset via bottomMargin; geminiCard keeps a steady
            // sysBars.bottom margin and floats above the IME purely via GPU translationY so top-dragged
            // cards never jump when the keyboard opens or closes.
            listOfNotNull(donePrompt, screenPrompt).forEach { card ->
                (card.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
                    lp.leftMargin = dp(12) + sysBars.left
                    lp.rightMargin = dp(12) + sysBars.right
                    lp.bottomMargin = dp(20) + overlayBottomInset
                    card.layoutParams = lp
                }
            }
            geminiCard?.let { card ->
                (card.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
                    val lm = dp(12) + sysBars.left
                    val rm = dp(12) + sysBars.right
                    val bm = dp(20) + sysBars.bottom
                    if (lp.leftMargin != lm || lp.rightMargin != rm || lp.bottomMargin != bm) {
                        lp.leftMargin = lm
                        lp.rightMargin = rm
                        lp.bottomMargin = bm
                        card.layoutParams = lp
                    }
                }
            }
            (banner.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
                lp.leftMargin = dp(16) + sysBars.left
                lp.rightMargin = dp(16) + sysBars.right
                lp.bottomMargin = dp(28) + overlayBottomInset
                banner.layoutParams = lp
            }
            if (imeChanged) {
                updateGeminiQuickChipsVisibility()
                if (geminiScrollView?.visibility == View.VISIBLE) {
                    geminiScrollView?.requestLayout()
                }
            }
            clampGeminiCardBounds()
            root.post { clampGeminiCardBounds() }
            pushSafeAreaHintsToWebView(webImeBottom > 0)
            val unconsumedGestureBottom = if (rootBottomPad == 0) sysBars.bottom else 0
            WindowInsetsCompat.Builder(windowInsets)
                .setInsets(WindowInsetsCompat.Type.systemBars(), androidx.core.graphics.Insets.of(0, 0, 0, unconsumedGestureBottom))
                .setInsets(WindowInsetsCompat.Type.displayCutout(), androidx.core.graphics.Insets.NONE)
                .setInsets(WindowInsetsCompat.Type.ime(), androidx.core.graphics.Insets.NONE)
                .build()
        }

        // Smooth 120Hz frame-by-frame IME animation callback so geminiCard glides in lockstep with
        // the Pixel soft keyboard purely via translationY without touching WebView layout.
        ViewCompat.setWindowInsetsAnimationCallback(
            container,
            object : WindowInsetsAnimationCompat.Callback(DISPATCH_MODE_STOP) {
                override fun onProgress(
                    insets: WindowInsetsCompat,
                    runningAnimations: MutableList<WindowInsetsAnimationCompat>
                ): WindowInsetsCompat {
                    val sysBottom = insets.getInsets(
                        WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
                    ).bottom
                    val liveImeBottom = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
                    val imeChanged = lastImeBottomPx != liveImeBottom
                    lastSysBottomInsetPx = sysBottom
                    lastImeBottomPx = liveImeBottom
                    lastBottomInsetPx = maxOf(sysBottom, liveImeBottom)
                    if (imeChanged && geminiScrollView?.visibility == View.VISIBLE) {
                        geminiScrollView?.requestLayout()
                    }
                    clampGeminiCardBounds()
                    return insets
                }
            }
        )

        window.setBackgroundDrawable(surfaceColor.toDrawable())
        setContentView(container)
        onBackPressedDispatcher.addCallback(this, backCallback)

        // If killed mid-switch before the new game finished loading, don't restore old history.
        val restored = savedInstanceState != null && !clearHistoryAtFinish &&
            runCatching { webView.restoreState(savedInstanceState) }.getOrNull() != null
        if (!restored) {
            clearHistoryAtFinish = false
            webView.loadUrl(gameUrl)
        }
        updateBackIntercept()

        // Proactively warm up Android AICore in the background only when an on-device model is active.
        if (geminiHelperActive && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !GeminiApiClient.isApiProfile(GamePrefs.effectiveAgenticModel(this))
        ) {
            geminiScope().launch {
                kotlinx.coroutines.delay(650)
                if (!isFinishing && !isDestroyed && !GeminiApiClient.isApiProfile(GamePrefs.effectiveAgenticModel(this@GameActivity))) {
                    ensureGeminiHelper().prewarm()
                }
            }
        }
    }

    private var keepScreenAwakeActive = false
    private var muteGameAudioActive = false
    private var smartTimerPauseActive = false
    private var collapsibleBarActive = false
    private var geminiHelperActive = false
    private var topBarView: LinearLayout? = null
    private var collapseBarPill: TextView? = null
    private val topBarActionPills = ArrayList<TextView>(6)
    private var collapsedBarPill: View? = null
    private var barCollapsed = false
    private var lastTopInsetPx = 0
    private var lastSysBottomInsetPx = 0
    private var lastBottomInsetPx = 0
    private var lastLeftInsetPx = 0
    private var lastRightInsetPx = 0
    private var lastImeBottomPx = 0
    private var geminiInputFocused = false
    private var imeOwnedByGemini = false
    private var geminiRestTransY = 0f
    private var geminiScopeRef: CoroutineScope? = null
    private fun geminiScope(): CoroutineScope = geminiScopeRef ?: CoroutineScope(
        SupervisorJob() + Dispatchers.Main.immediate + CoroutineExceptionHandler { _, t ->
            runCatching { CrashLog.append(applicationContext, CrashLog.describe(t)) }
        }
    ).also { geminiScopeRef = it }
    private var geminiHelper: GeminiNanoHelper? = null
    private var geminiJob: Job? = null
    private var geminiRequestSeq = 0
    private var geminiStreaming = false
    private var geminiCard: View? = null
    private var geminiOutputView: TextView? = null
    private var geminiTitleView: TextView? = null
    private var geminiCopyBtn: TextView? = null
    private var geminiClearBtn: TextView? = null
    private var geminiQuickChipsRow: HorizontalScrollView? = null
    private var geminiInputView: EditText? = null
    private var geminiInputRowBg: GradientDrawable? = null
    private var geminiSendBtn: TextView? = null
    private var geminiDownloadBtn: TextView? = null
    private var geminiScrollView: ScrollView? = null
    private var geminiModelLabel = "Gemini Nano"
    private var lastConfiguredGeminiProfile = ""
    private val geminiHistory = ArrayDeque<GeminiNanoHelper.ChatTurn>()
    private var cachedHistorySpanned: android.text.SpannableStringBuilder? = null
    private var liveStreamingUserPrompt: String? = null
    private var liveStreamingAssistantText: String? = null
    private var liveStreamingModelLabel: String? = null
    private var lastWebViewBoardMutationAtMs = 0L
    private var ignoreAiClipboardCopyUntilMs = 0L
    private var prewarmSnapshotSeq = 0
    private var prewarmedGeminiSnapshot: PrewarmedGeminiSnapshot? = null
    private var topBarSparkle: GeminiSparkleDrawable? = null
    private var cardAuroraDrawable: GeminiAuroraDrawable? = null
    private var cardLogoSparkle: GeminiSparkleDrawable? = null
    private var lastSafeBottomDp = 0
    private var lastSafeLeftDp = 0
    private var lastSafeRightDp = 0
    private var lastSafeAreaHintSig = ""
    private var safeAreaScriptHandler: androidx.webkit.ScriptHandler? = null
    private var geminiCardOpen = false
    private val destroyed = java.util.concurrent.atomic.AtomicBoolean(false)

    private fun safeAreaHintScript(imeOpen: Boolean = false): String {
        val bottom = if (imeOpen) 0 else lastSafeBottomDp
        return "(function(){try{var r=document.documentElement;if(!r)return;" +
            "r.style.setProperty('--dailies-safe-bottom','${bottom}px');" +
            "r.style.setProperty('--dailies-safe-left','${lastSafeLeftDp}px');" +
            "r.style.setProperty('--dailies-safe-right','${lastSafeRightDp}px');" +
            "}catch(e){}})();"
    }

    private fun pushSafeAreaHintsToWebView(imeOpen: Boolean) {
        if (!::webView.isInitialized) return
        val sig = "$imeOpen|$lastSafeBottomDp|$lastSafeLeftDp|$lastSafeRightDp"
        if (sig == lastSafeAreaHintSig) return
        lastSafeAreaHintSig = sig
        val script = safeAreaHintScript(imeOpen)
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            runCatching {
                safeAreaScriptHandler?.remove()
                safeAreaScriptHandler = WebViewCompat.addDocumentStartJavaScript(webView, script, setOf("*"))
            }
        }
        runCatching { webView.evaluateJavascript(script, null) }
    }

    private var barColors = intArrayOf(0, 0, 0)
    /** The pull-to-refresh ring's color: the theme's accent, dark enough to show on white. */
    private var accentColor = 0
    private var accentColors = intArrayOf(0, 0)
    private var donePrompt: View? = null
    private val m3StandardInterpolator = PathInterpolator(0.2f, 0f, 0f, 1f)
    private val m3AccelerateInterpolator = PathInterpolator(0.4f, 0f, 1f, 1f)

    private fun View.requestHighRefreshRate() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            requestedFrameRate = View.REQUESTED_FRAME_RATE_CATEGORY_HIGH
        }
    }

    private fun isDarkPagesActive(): Boolean = GamePrefs.darkPages(this) && !ThemePrefs.isLight(this)

    private fun darkPagesScript(): String {
        val amoled = ThemePrefs.isAmoled(this)
        return "window.__dailiesDarkCfg={amoled:$amoled};\n" + pageScript("game/dark-pages.js")
    }

    /**
     * Dark theme + "Dark Game Pages": enables Chromium algorithmic darkening for light-only sites
     * while [dark-pages.js] handles NYT Games cleanly, propagates prefers-color-scheme: dark, and
     * protects already-dark games from double-darkening.
     */
    private fun applyDarkPages(view: WebView) {
        val on = isDarkPagesActive()
        if (WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING)) {
            runCatching { androidx.webkit.WebSettingsCompat.setAlgorithmicDarkeningAllowed(view.settings, on) }
        }
        if (::webView.isInitialized && view === webView) {
            syncDarkPagesRegistration()
        }
    }

    // JavaScript is required: the games are web apps.
    @android.annotation.SuppressLint("SetJavaScriptEnabled")
    private fun createGameWebView(): WebView = WebView(this).apply {
        requestHighRefreshRate()
        setBackgroundColor(surfaceColor)
        applyDarkPages(this)
        settings.javaScriptEnabled = true
        // No Android scroll bar on the right while scrolling (1.5.1).
        isVerticalScrollBarEnabled = false
        isHorizontalScrollBarEnabled = false
        settings.domStorageEnabled = true
        // With ad blocking on, scripts can't open pop-ups/pop-unders without a tap.
        settings.javaScriptCanOpenWindowsAutomatically = !adBlockActive
        // New windows go through onCreateWindow: sign-in / same-site popups open in a dialog (so
        // window.opener keeps working), tapped links to other sites open in the browser.
        settings.setSupportMultipleWindows(true)
        settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        settings.mediaPlaybackRequiresUserGesture = false
        settings.allowFileAccess = false
        settings.allowContentAccess = false
        settings.userAgentString = NytGamesSync.cleanWebViewUserAgent(settings.userAgentString)
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
        webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val uri = request?.url ?: return true
                // A share link (X, WhatsApp, a text message…) carries the result itself (1.8.3).
                captureShareLink(uri.toString(), request.hasGesture())
                val scheme = uri.scheme?.lowercase(Locale.US)
                if (scheme == "http" || scheme == "https") {
                    val targetHost = uri.host?.lowercase(Locale.US).orEmpty()
                    val activeHost = pageHost ?: gameHost
                    if ((targetHost == "accounts.google.com" || targetHost.endsWith(".accounts.google.com")) &&
                        isNytHost(activeHost) && !NytGamesSync.isNytWorkSsoHost(activeHost)
                    ) {
                        return true
                    }
                    // A Share button the hook pressed doesn't get to take the game page elsewhere.
                    if (probeGuarded() && request.isForMainFrame && !request.isRedirect) return true
                    if (request.isForMainFrame && request.isRedirect && !hasUserInteracted) {
                        adoptInitialRedirect(uri.toString())
                    }
                    // Ad redirects / pop-unders: a navigation nobody tapped, to a known ad domain.
                    if (adBlockActive && !request.hasGesture()) {
                        val engine = AdBlocker.network(0)
                        if (engine != null && engine.shouldBlock(uri.toString(), pageHost, AdBlockEngine.RequestType.SUBDOCUMENT)) {
                            onRequestBlocked()
                            return true
                        }
                    }
                    return false
                }
                // In-page schemes the WebView handles itself (about:blank frames, blob:/data: documents).
                if (scheme == "about" || scheme == "blob" || scheme == "data" || scheme == "javascript") return false
                // Other apps (Play Store, intent://, tel:, custom schemes) only open from a real tap,
                // whatever the shield says: ads like to bounce there on their own.
                if (!request.hasGesture() || probeGuarded()) {
                    if (adBlockActive) onRequestBlocked()
                    return true
                }
                launchExternalScheme(uri, request.isForMainFrame)
                return true
            }

            override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? =
                request?.let { req ->
                    filterRequest(req) ?: run {
                        if (!req.isForMainFrame && preloaded == null) {
                            preloadLatch?.let { latch -> runCatching { latch.await(100, TimeUnit.MILLISECONDS) } }
                        }
                        PageCache.respond(preloaded, req, nativelyWarmed = GamePrewarmer.isNativelyWarmed(gameId), isOnline = isNetworkAvailable())
                    }
                }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                this@GameActivity.progress.visibility = View.VISIBLE
                // Commit the new page's host now (main-frame requests only record it as pending, so a
                // cancelled navigation can't change which site the blocker treats as first-party).
                val started = url?.toUri()?.host?.lowercase(Locale.US)
                pageHost = started ?: pendingPageHost ?: pageHost
                pendingPageHost = null
                if (view === webView && !hasUserInteracted && url != null) {
                    adoptInitialRedirect(url)
                }
                rememberPageUrl(url)
                // A new document: every frame asks for its page CSS again, and old frames are gone.
                helloAnswered.clear()
                blobFrames.clear()
                if (view === webView) {
                    probeResultsThisPage = 0
                    probeAcceptUntil = 0L
                    screenOfferedThisPage = false
                    selectMenuOpen = false
                    updateBackIntercept()
                }
                if (!documentStartScriptsSupported) injectPageScriptsFallback()
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                this@GameActivity.progress.visibility = View.GONE
                val finishedHost = url?.toUri()?.host?.lowercase(Locale.US)
                if (view === webView && !hasUserInteracted && url != null &&
                    (effectiveGameUrl != gameUrl || AdBlockEngine.sameSite(finishedHost.orEmpty(), gameHost))
                ) {
                    adoptInitialRedirect(url)
                }
                if (isNytHost(finishedHost)) {
                    if (!documentStartScriptsSupported) view?.evaluateJavascript(NytGamesSync.HIDE_GOOGLE_SSO_JS, null)
                    val appCtx = applicationContext
                    bgIoExecutor.execute {
                        runCatching { if (NytGamesSync.isSignedIn()) NytGamesSync.markSignedIn(appCtx) }
                    }
                }
                // The new game's page has loaded: clear once more (the first clear ran while it was loading).
                if (clearHistoryAtFinish && !switching && view === webView) {
                    clearHistoryAtFinish = false
                    view.clearHistory()
                    updateBackIntercept()
                }
                if (view === webView) {
                    invalidatePrewarmedGeminiSnapshot()
                    applySiteZoom()
                }
            }

            override fun onPageCommitVisible(view: WebView?, url: String?) {
                if (view !== webView) return
                // The new game's page is on screen (a cancelled load of the old one never gets here).
                if (switching) {
                    switching = false
                    banner.removeCallbacks(endSwitch)
                }
                // After switching games, Back shouldn't return to the previous game.
                if (clearHistoryOnLoad) {
                    clearHistoryOnLoad = false
                    clearHistoryAtFinish = true
                    view.clearHistory()
                    updateBackIntercept()
                }
                applySiteZoom()
            }

            override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                if (view === webView) invalidatePrewarmedGeminiSnapshot()
                val hashChanged = !url.isNullOrEmpty() && !lastPageUrl.isNullOrEmpty() &&
                    url.substringBefore('#') == lastPageUrl?.substringBefore('#') &&
                    url.substringAfter('#', "") != lastPageUrl?.substringAfter('#', "")
                if (view === webView && !isReload && (capturedShare == null || hashChanged)) {
                    probeResultsThisPage = 0
                    screenOfferedThisPage = false
                    if (hashChanged) {
                        runCatching { view.evaluateJavascript("window.__dailiesResetShareProbe && window.__dailiesResetShareProbe()", null) }
                    }
                }
                rememberPageUrl(url)
                updateBackIntercept()
            }

            override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                // Never let a dead renderer crash the app (K5); rebuild the page instead of closing.
                // On API 24-25 RenderProcessGoneDetail.didCrash() doesn't exist, so treat it as crashed to bound crash loops.
                val crashed = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) detail?.didCrash() == true else true
                recoverFromRendererGone(view, crashed)
                return true
            }
        }
        webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                this@GameActivity.progress.progress = newProgress
                this@GameActivity.progress.visibility = if (newProgress >= 100) View.GONE else View.VISIBLE
            }

            // Fullscreen <video> / canvas games (requestFullscreen()).
            override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                if (view == null) return
                if (customView != null) {
                    callback?.onCustomViewHidden()
                    return
                }
                customView = view
                customViewCallback = callback
                view.setBackgroundColor(Color.BLACK)
                view.elevation = dp(24).toFloat()
                collapsedBarPill?.visibility = View.GONE
                geminiCard?.visibility = View.GONE
                root.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                root.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
                container.addView(view, FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
                ))
                WindowCompat.getInsetsController(window, window.decorView).apply {
                    systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                    hide(WindowInsetsCompat.Type.systemBars())
                }
                syncGeminiAnimators()
                updateBackIntercept()
            }

            override fun onHideCustomView() {
                exitFullscreen()
            }

            override fun onCreateWindow(view: WebView?, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message?): Boolean {
                val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false
                if (probeGuarded()) return false
                val hasRecentGesture = isUserGesture || userActedWithin(1_500L)
                if (!hasRecentGesture && adBlockActive) {
                    onRequestBlocked()
                    return false
                }
                closePopup()
                transport.webView = createPopupWebView(hasRecentGesture)
                resultMsg.sendToTarget()
                return true
            }

            override fun onCloseWindow(window: WebView?) {
                if (window != null && window === popupView) closePopup()
            }

            // <input type="file"> (e.g. uploading an avatar or a puzzle image).
            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                fileChooserCallback?.onReceiveValue(null)
                fileChooserCallback = filePathCallback
                return try {
                    launchUploadPicker(fileChooserParams)
                    true
                } catch (e: Exception) {
                    fileChooserCallback = null
                    false
                }
            }
        }
        // Downloads (share images, exported results), only right after a real tap so ads can't push
        // files or the Save picker on their own. Web links download with the page's cookies; blob: and
        // data: files (made by the page itself) are saved through the system file picker.
        setDownloadListener(DownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
            if (lastUserInputAt <= lastDownloadConsumedAt || !userActedWithin(DOWNLOAD_GESTURE_WINDOW_MS) || probeGuarded()) return@DownloadListener
            if (adBlockActive && (url.startsWith("http://", true) || url.startsWith("https://", true))) {
                val blocked = AdBlocker.network(0)
                    ?.shouldBlock(url, pageHost, AdBlockEngine.RequestType.OTHER) == true
                if (blocked) {
                    onRequestBlocked()
                    return@DownloadListener
                }
            }
            lastDownloadConsumedAt = lastUserInputAt
            when {
                url.startsWith("http://", true) || url.startsWith("https://", true) ->
                    startHttpDownload(url, userAgent, contentDisposition, mimeType)
                url.startsWith("data:", true) -> saveDataUrl(url, contentDisposition, mimeType)
                url.startsWith("blob:", true) -> fetchBlobForSave(url, contentDisposition, mimeType)
            }
        })
        layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
    }

    private fun rememberPageUrl(url: String?) {
        if (url != null && (url.startsWith("https://", true) || url.startsWith("http://", true))) lastPageUrl = url
    }

    /**
     * Adopts a redirected domain/URL observed during the initial load before any user interaction
     * (e.g. m-w.com/games/quordle -> merriam-webster.com/games/quordle) so share hooks, clipboard
     * checks, and ShareResultDetector accept captures from the canonical game host.
     */
    private fun adoptInitialRedirect(url: String) {
        if (switching) return
        if (!url.startsWith("https://", true) && !url.startsWith("http://", true)) return
        val host = url.toUri().host?.lowercase(Locale.US)?.takeIf { it.isNotEmpty() } ?: return
        if (!SafeHttp.allowPrivateHostsForTests && !SafeHttp.isAllowedWebNavigationHost(host)) return
        if (host != gameHost && adBlockActive &&
            AdBlocker.network(0)?.shouldBlock(url, initialHost, AdBlockEngine.RequestType.SUBDOCUMENT) == true
        ) return
        if (host != gameHost) {
            gameHost = host
            if (pageHost.isNullOrEmpty() || pageHost == initialHost) pageHost = host
            adBlockActive = blockAdsSetting && !GamePrefs.isSiteAllowed(this, gameHost)
            if (::webView.isInitialized) webView.settings.javaScriptCanOpenWindowsAutomatically = !adBlockActive
            shieldPill?.let { p ->
                val icon = androidx.core.content.ContextCompat.getDrawable(
                    this, if (adBlockActive) R.drawable.ic_bar_shield else R.drawable.ic_bar_shield_off
                )?.mutate()
                icon?.setBounds(0, 0, dp(20), dp(20))
                p.setCompoundDrawablesRelative(icon, null, null, null)
            }
            updateShieldPill()
        }
        effectiveGameUrl = url
    }

    /**
     * The renderer was killed (low memory, often while the player was in the background) or crashed:
     * put a fresh WebView in place and reload the page. A second crash within a minute (or any rapid
     * renderer loss within 15s) closes the player instead, so a page that always crashes can't loop.
     */
    private fun recoverFromRendererGone(view: WebView?, crashed: Boolean) {
        if (view == null) return
        if (view === popupView) { closePopup(); return }
        if (!::webView.isInitialized || view !== webView) {
            (view.parent as? ViewGroup)?.removeView(view)
            runCatching { view.destroy() }
            return
        }
        dismissTransientPopups()
        dismissGeminiOverlay()
        closePopup()
        exitFullscreen()
        (view.parent as? ViewGroup)?.removeView(view)
        runCatching { view.destroy() }
        val now = SystemClock.elapsedRealtime()
        val repeatedCrash = (crashed && lastRendererCrashAt > 0 && now - lastRendererCrashAt < RENDERER_CRASH_WINDOW_MS) ||
            (lastRendererGoneAt > 0 && now - lastRendererGoneAt < RENDERER_RAPID_GONE_MS)
        if (crashed) lastRendererCrashAt = now
        lastRendererGoneAt = now
        if (repeatedCrash || isFinishing || isDestroyed) {
            if (!isFinishing) finish()
            return
        }
        helloAnswered.clear()
        blobFrames.clear()
        selectMenuOpen = false
        webView = createGameWebView()
        setWebViewTouchFocusEnabled(true)
        webContainer.addView(webView, 0)
        setUpPageHooks()
        webView.loadUrl(lastPageUrl ?: gameUrl)
        updateBackIntercept()
        if (crashed) showBanner(RELOADED_AFTER_CRASH)
    }

    private fun dismissTransientPopups() {
        openPopups.toList().forEach { runCatching { it.dismiss() } }
        openPopups.clear()
        zoomDialog?.let { runCatching { it.dismiss() } }
        zoomDialog = null
    }

    // =====================================================================================
    // Popup windows
    // =====================================================================================

    /**
     * Child WebView for window.open / target=_blank. Its first real address decides where it goes:
     * same-site and sign-in pages stay in a dialog (so the opener keeps its window.opener link), a
     * tapped link to another site opens in the browser, anything else is dropped.
     */
    /** The site the popup is showing, for first-party checks in its ad blocking. */
    @Volatile private var popupHost: String? = null

    // JavaScript is required: popups are sign-in pages and game windows.
    @android.annotation.SuppressLint("SetJavaScriptEnabled")
    private fun createPopupWebView(userGesture: Boolean): WebView {
        popupHost = null
        val child = WebView(this)
        popupView = child
        child.setBackgroundColor(surfaceColor)
        applyDarkPages(child)
        child.settings.javaScriptEnabled = true
        child.settings.domStorageEnabled = true
        child.settings.setSupportMultipleWindows(false)
        child.settings.javaScriptCanOpenWindowsAutomatically = false
        child.settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        child.settings.allowFileAccess = false
        child.settings.allowContentAccess = false
        child.settings.userAgentString = NytGamesSync.cleanWebViewUserAgent(child.settings.userAgentString)
        CookieManager.getInstance().setAcceptThirdPartyCookies(child, true)
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            runCatching {
                WebViewCompat.addDocumentStartJavaScript(
                    child,
                    NytGamesSync.HIDE_GOOGLE_SSO_JS,
                    setOf("https://myaccount.nytimes.com", "https://*.nytimes.com")
                )
            }
        }
        var decided = false
        var shownBlankFallback = false
        /** True to let [uri] load in the popup. */
        fun decide(uri: Uri): Boolean {
            if (decided && !shownBlankFallback) return true
            val scheme = uri.scheme?.lowercase(Locale.US)
            // A share window the game opened (1.8.3): the result is in its address.
            if (scheme != "about" && scheme != "javascript" && scheme != null) captureShareLink(uri.toString(), userGesture)
            // window.open('') / about:blank first, the real address follows.
            if (scheme == "about" || scheme == "javascript" || scheme == null) return true
            decided = true
            shownBlankFallback = false
            if (scheme != "http" && scheme != "https") {
                container.post { closePopup() }
                if (userGesture && !probeGuarded() && scheme != "blob" && scheme != "data") launchExternalScheme(uri, isMainFrame = false)
                return false
            }
            val targetHost = uri.host?.lowercase(Locale.US).orEmpty()
            val openerHost = pageHost ?: gameHost
            if ((targetHost == "accounts.google.com" || targetHost.endsWith(".accounts.google.com")) &&
                isNytHost(openerHost) && !NytGamesSync.isNytWorkSsoHost(openerHost)
            ) {
                container.post { closePopup() }
                return false
            }
            return when (GamePlayerPolicy.popupAction(uri.host, uri.path, gameHost, userGesture)) {
                GamePlayerPolicy.PopupAction.DIALOG -> { showPopupDialog(child, uri.host.orEmpty()); true }
                GamePlayerPolicy.PopupAction.EXTERNAL -> { container.post { closePopup() }; viewExternally(uri); false }
                GamePlayerPolicy.PopupAction.BLOCK -> { container.post { closePopup() }; onRequestBlocked(); false }
            }
        }
        // If the page opened a blank window (window.open(''); w.document.write(...)) and never navigated, show it anyway.
        container.postDelayed({
            if (!decided && popupView === child && !isFinishing && !isDestroyed) {
                shownBlankFallback = true
                popupHost = gameHost.ifEmpty { null }
                showPopupDialog(child, gameHost)
            }
        }, 300)
        child.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val uri = request?.url ?: return true
                if (!decided) return !decide(uri)
                captureShareLink(uri.toString(), request.hasGesture())
                val scheme = uri.scheme?.lowercase(Locale.US)
                if (scheme == "http" || scheme == "https") {
                    val targetHost = uri.host?.lowercase(Locale.US).orEmpty()
                    val activePopupHost = popupHost ?: pageHost ?: gameHost
                    if ((targetHost == "accounts.google.com" || targetHost.endsWith(".accounts.google.com")) &&
                        isNytHost(activePopupHost) && !NytGamesSync.isNytWorkSsoHost(activePopupHost)
                    ) {
                        return true
                    }
                    return false
                }
                if (scheme == "about" || scheme == "blob" || scheme == "data" || scheme == "javascript") return false
                if (request.hasGesture() && !probeGuarded()) launchExternalScheme(uri, isMainFrame = false)
                return true
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                // Fallback in case the first load didn't pass through shouldOverrideUrlLoading.
                if (!decided && url != null && !decide(url.toUri())) view?.stopLoading()
                val h = url?.toUri()?.host?.lowercase(Locale.US)?.takeIf { it.isNotEmpty() }
                popupTitle?.text = h ?: gameHost
                h?.let { popupHost = it }
                if (!documentStartScriptsSupported && blockAdsSetting && adBlockActive &&
                    WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
                    view?.evaluateJavascript(pageScript("game/cosmetic.js"), null)
                }
                if (isNytHost(h)) {
                    view?.evaluateJavascript(NytGamesSync.HIDE_GOOGLE_SSO_JS, null)
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                val h = url?.toUri()?.host?.lowercase(Locale.US)
                if (isNytHost(h)) {
                    view?.evaluateJavascript(NytGamesSync.HIDE_GOOGLE_SSO_JS, null)
                    val appCtx = applicationContext
                    bgIoExecutor.execute {
                        runCatching { if (NytGamesSync.isSignedIn()) NytGamesSync.markSignedIn(appCtx) }
                    }
                }
            }

            // Popups get the same ad and tracker blocking as the game page, judged against the
            // popup's own site (a sign-in page's own scripts are first-party there).
            override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                val r = request ?: return null
                if (r.isForMainFrame) {
                    r.url?.host?.let { popupHost = it.lowercase(Locale.US) }
                    return null
                }
                return blockedResponseFor(r, popupHost)
            }

            override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                container.post { closePopup() }
                return true
            }
        }
        child.webChromeClient = object : WebChromeClient() {
            override fun onCloseWindow(window: WebView?) { closePopup() }
        }
        if (blockAdsSetting) installCosmeticHooks(child)
        return child
    }

    private var popupTitle: TextView? = null

    private fun showPopupDialog(child: WebView, host: String) {
        if (popupDialog != null || isFinishing || isDestroyed) return
        val (containerColor, pillBg, pillFg) = barColors.let { Triple(it[0], it[1], it[2]) }
        val light = ThemePrefs.isLight(this)
        val dlg = ComponentDialog(this, if (light) R.style.Theme_Dailies_Light else R.style.Theme_Dailies)
        val title = TextView(this).apply {
            text = host
            setTextColor(titleColor)
            textSize = 15f
            typeface = googleSansBold
            includeFontPadding = false
            setSingleLine(true)
            gravity = Gravity.CENTER_VERTICAL
            minHeight = dp(48)
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(8) }
        }
        popupTitle = title
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = barBackground(containerColor, light)
            setPadding(dp(BAR_SIDE_PADDING), dp(6), dp(BAR_SIDE_PADDING), dp(7))
            addView(pill("", "Close and return to the game", pillBg, pillFg, R.drawable.ic_bar_arrow_back) { closePopup() }.apply {
                (layoutParams as? LinearLayout.LayoutParams)?.marginStart = 0
            })
            addView(title)
        }
        (child.parent as? ViewGroup)?.removeView(child)
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(surfaceColor)
            addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(child, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        }
        ViewCompat.setOnApplyWindowInsetsListener(layout) { v, insets ->
            val sys = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            bar.setPadding(
                dp(BAR_SIDE_PADDING) + sys.left,
                dp(6) + sys.top,
                dp(BAR_SIDE_PADDING) + sys.right,
                dp(7)
            )
            v.setPadding(0, 0, 0, ime.bottom)
            WindowInsetsCompat.CONSUMED
        }
        dlg.setContentView(layout)
        dlg.window?.let { w ->
            WindowCompat.setDecorFitsSystemWindows(w, false)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                w.attributes = w.attributes.apply {
                    layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                }
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                w.attributes = w.attributes.apply {
                    layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }
            @Suppress("DEPRECATION")
            w.statusBarColor = Color.TRANSPARENT
            @Suppress("DEPRECATION")
            w.navigationBarColor = Color.TRANSPARENT
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                w.isNavigationBarContrastEnforced = false
            }
            WindowCompat.getInsetsController(w, w.decorView).apply {
                isAppearanceLightStatusBars = light
                isAppearanceLightNavigationBars = light
            }
            w.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            @Suppress("DEPRECATION")
            w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
        dlg.onBackPressedDispatcher.addCallback(dlg, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val view = popupView
                val list = view?.copyBackForwardList()
                val prev = if (list != null && list.currentIndex > 0) list.getItemAtIndex(list.currentIndex - 1)?.url else null
                if (view != null && view.canGoBack() && prev != "about:blank") view.goBack() else closePopup()
            }
        })
        dlg.setOnDismissListener { if (popupDialog === dlg) closePopup() }
        popupDialog = dlg
        runCatching { dlg.show() }
    }

    private fun closePopup() {
        val dlg = popupDialog
        val view = popupView
        popupDialog = null
        popupView = null
        popupTitle = null
        if (dlg != null) runCatching { dlg.dismiss() }
        if (view != null) {
            (view.parent as? ViewGroup)?.removeView(view)
            runCatching { view.stopLoading(); view.destroy() }
        }
    }

    // =====================================================================================
    // Share-result capture
    // =====================================================================================

    private var documentStartScriptsSupported = false

    /** Layer 2: page scripts (document start) + origin-scoped message channels (androidx.webkit). */
    private fun setUpPageHooks() {
        documentStartScriptsSupported = false
        shareHookScriptHandler = null
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) return
        val anyOrigin = setOf("*")
        try {
            if (autoLogEnabled) {
                WebViewCompat.addWebMessageListener(webView, "DailesShare", anyOrigin) { _, message, sourceOrigin, isMainFrame, _ ->
                    if (!isAutoLogActive()) return@addWebMessageListener
                    val scheme = sourceOrigin.scheme?.lowercase(Locale.US)
                    if (scheme != "http" && scheme != "https") return@addWebMessageListener
                    // Only the game's own site: its page or a frame from the same site (some games run
                    // inside one), never an ad frame or another site it navigated to...
                    val src = sourceOrigin.host?.lowercase(Locale.US) ?: return@addWebMessageListener
                    if (gameHost.isEmpty() || !AdBlockEngine.sameSite(src, gameHost)) return@addWebMessageListener
                    if (!isMainFrame && pageHost?.let { AdBlockEngine.sameSite(it, gameHost) } == false) return@addWebMessageListener
                    // Only messages from the app's own hook (it carries a key the page can't read)...
                    val msg = runCatching { JSONObject(message.data ?: "") }.getOrNull() ?: return@addWebMessageListener
                    if (msg.optString("n") != pageKey) return@addWebMessageListener
                    val now = SystemClock.elapsedRealtime()
                    if (msg.optString("kind") == "press") {
                        // The hook is about to press the game's Share button on its end screen.
                        if (!findResults) return@addWebMessageListener
                        probeGuardUntil = now + PROBE_GUARD_MS
                        probeAcceptUntil = now + PROBE_ACCEPT_MS
                        return@addWebMessageListener
                    }
                    // A result read off the end screen (no Share button): offered, never logged by itself.
                    if (msg.optString("via") == "screen") {
                        if (findResults) offerScreenResult(msg.optString("text"))
                        return@addWebMessageListener
                    }
                    // ...and only right after the player was really tapped, or right after the hook
                    // pressed the game's own Share button (once per page).
                    val probe = msg.optString("via") == "probe"
                    if (probe) {
                        if (!findResults || now > probeAcceptUntil || probeResultsThisPage >= 1) return@addWebMessageListener
                    } else if (!userActedWithin(SHARE_GESTURE_WINDOW_MS)) return@addWebMessageListener
                    if (offerShare(msg.optString("text"), if (probe) "probe" else "page") && probe) {
                        probeResultsThisPage += 1
                    }
                }
            }
            if (blockAdsSetting) addCosmeticListener(webView)
            WebViewCompat.addWebMessageListener(webView, "DailesDownload", anyOrigin) { _, message, sourceOrigin, _, reply ->
                onDownloadChannelMessage(message.data, sourceOrigin, reply)
            }
            WebViewCompat.addWebMessageListener(webView, "DailiesSelect", anyOrigin) { _, message, _, isMainFrame, _ ->
                if (isMainFrame) {
                    val open = message.data == "1"
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) {
                            selectMenuOpen = open
                            updateBackIntercept()
                        }
                    }
                }
            }
            if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                syncShareHookRegistration()
                if (smartTimerPauseActive) {
                    WebViewCompat.addDocumentStartJavaScript(webView, pageScript("game/timer-pause.js"), anyOrigin)
                }
                if (muteGameAudioActive) {
                    WebViewCompat.addDocumentStartJavaScript(webView, pageScript("game/mute-audio.js"), anyOrigin)
                }
                syncDarkPagesRegistration()
                if (blockAdsSetting) WebViewCompat.addDocumentStartJavaScript(webView, pageScript("game/cosmetic.js"), anyOrigin)
                WebViewCompat.addDocumentStartJavaScript(webView, pageScript("game/download-hook.js"), anyOrigin)
                WebViewCompat.addDocumentStartJavaScript(webView, selectMenuScript(), anyOrigin)
                if (GamePrefs.hideCookies(this)) WebViewCompat.addDocumentStartJavaScript(webView, pageScript("game/cookie-hide.js"), anyOrigin)
                if (GamePrefs.pullRefresh(this)) WebViewCompat.addDocumentStartJavaScript(webView, pullRefreshScript(), anyOrigin)
                WebViewCompat.addDocumentStartJavaScript(
                    webView,
                    NytGamesSync.HIDE_GOOGLE_SSO_JS,
                    setOf("https://myaccount.nytimes.com", "https://*.nytimes.com")
                )
                documentStartScriptsSupported = true
            }
        } catch (e: Exception) {
            // Older WebView: the clipboard listener (layer 1) still captures results.
        }
    }

    private fun isNytHost(host: String?): Boolean {
        val h = host?.lowercase(Locale.US)?.trimEnd('.') ?: return false
        return h == "nytimes.com" || h.endsWith(".nytimes.com")
    }

    private fun syncShareHookRegistration() {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER) ||
            !WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT) ||
            !::webView.isInitialized
        ) return
        runCatching {
            shareHookScriptHandler?.remove()
            shareHookScriptHandler = null
            if (isAutoLogActive()) {
                shareHookScriptHandler = WebViewCompat.addDocumentStartJavaScript(webView, shareHookScript(), setOf("*"))
            }
        }
    }

    private fun syncDarkPagesRegistration() {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT) || !::webView.isInitialized) return
        runCatching {
            darkPagesScriptHandler?.remove()
            darkPagesScriptHandler = null
            if (isDarkPagesActive()) {
                darkPagesScriptHandler = WebViewCompat.addDocumentStartJavaScript(webView, darkPagesScript(), setOf("*"))
            }
        }
    }

    /** Element hiding for [target]: answers cosmetic.js's requests for a page's CSS. */
    private fun addCosmeticListener(target: WebView) {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) return
        WebViewCompat.addWebMessageListener(target, "DailesAdBlock", setOf("*")) { _, message, sourceOrigin, isMainFrame, reply ->
            if (!adBlockActive) {
                // Tell the page script to stop scanning (blocking is off for this site).
                runCatching { reply.postMessage("{\"disabled\":true}") }
                return@addWebMessageListener
            }
            val host = sourceOrigin.host?.lowercase(Locale.US) ?: return@addWebMessageListener
            val data = message.data ?: return@addWebMessageListener
            if (data.length > MAX_COSMETIC_MESSAGE) return@addWebMessageListener
            runCatching {
                cosmeticExecutor.execute {
                    val css = cosmeticCssFor(host, data, isMainFrame) ?: return@execute
                    runOnUiThread { runCatching { reply.postMessage(JSONObject().put("css", css).toString()) } }
                }
            }
        }
    }

    /** Cosmetic filtering for a popup window (the game page sets its hooks up in [setUpPageHooks]). */
    private fun installCosmeticHooks(target: WebView) {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) return
        runCatching {
            addCosmeticListener(target)
            if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                WebViewCompat.addDocumentStartJavaScript(target, pageScript("game/cosmetic.js"), setOf("*"))
            }
        }
    }

    /** Fallback for WebViews without document-start scripts: inject as early as onPageStarted. */
    private fun injectPageScriptsFallback() {
        if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            if (isAutoLogActive()) webView.evaluateJavascript(shareHookScript(), null)
            if (blockAdsSetting && adBlockActive) webView.evaluateJavascript(pageScript("game/cosmetic.js"), null)
            webView.evaluateJavascript(pageScript("game/download-hook.js"), null)
        }
        if (smartTimerPauseActive) webView.evaluateJavascript(pageScript("game/timer-pause.js"), null)
        if (muteGameAudioActive) webView.evaluateJavascript(pageScript("game/mute-audio.js"), null)
        if (isDarkPagesActive()) webView.evaluateJavascript(darkPagesScript(), null)
        webView.evaluateJavascript(selectMenuScript(), null)
        if (GamePrefs.hideCookies(this)) webView.evaluateJavascript(pageScript("game/cookie-hide.js"), null)
        if (GamePrefs.pullRefresh(this)) webView.evaluateJavascript(pullRefreshScript(), null)
        if (isNytHost(pageHost)) webView.evaluateJavascript(NytGamesSync.HIDE_GOOGLE_SSO_JS, null)
    }

    /** The colours of the in-page drop-down menu (select-menu.js), as a JS object literal. */
    private var menuColors = "{}"

    private fun selectMenuColors(light: Boolean, bg: Int, fg: Int, accent: Int, sel: Int, selFg: Int): String {
        fun hex(c: Int) = String.format(Locale.US, "#%06X", 0xFFFFFF and c)
        fun rgba(c: Int, a: Double) = String.format(Locale.US, "rgba(%d,%d,%d,%.2f)", Color.red(c), Color.green(c), Color.blue(c), a)
        return JSONObject()
            .put("light", light)
            .put("bg", hex(bg))
            .put("fg", hex(fg))
            .put("accent", hex(accent))
            .put("sel", hex(sel))
            .put("selFg", hex(selFg))
            .put("outline", rgba(fg, 0.14))
            .put("press", rgba(fg, 0.08))
            .toString()
    }

    /** select-menu.js with the player's colours filled in. */
    private fun selectMenuScript(): String = pageScript("game/select-menu.js").replace("__DAILIES_MENU_COLORS__", menuColors)

    /** pull-refresh.js in the player's accent color. */
    private fun pullRefreshScript(): String =
        pageScript("game/pull-refresh.js").replace("__DAILIES_COLOR__", String.format(Locale.US, "#%06X", 0xFFFFFF and (if (accentColor == 0) LIGHT_PRIMARY else accentColor)))

    /** share-hook.js with this player's key and the Find Results setting filled in. */
    private fun shareHookScript(): String {
        val allowNonDaily = ShareResultDetector.configuredGameAllowsNonDaily(gameName, effectiveGameUrl)
        return pageScript("game/share-hook.js")
            .replace("__DAILIES_NONCE__", pageKey)
            .replace("__DAILIES_FIND__", (isAutoLogActive() && findResults).toString())
            .replace("__DAILIES_NON_DAILY__", allowNonDaily.toString())
    }

    private fun probeGuarded(): Boolean = SystemClock.elapsedRealtime() < probeGuardUntil

    private fun pageScript(path: String): String =
        sharedScriptCache.getOrPut(path) { applicationContext.assets.open(path).bufferedReader().use { it.readText() } }

    /** Layer 1: anything copied while the game is on screen (Android only reports it to the foreground app). */
    private fun onClipboardChanged() {
        if (!isAutoLogActive()) return
        if (SystemClock.elapsedRealtime() < ignoreAiClipboardCopyUntilMs) return
        // Off the game's own site (a sign-in page, an article it linked to), copies aren't results.
        val here = pageHost
        if (here != null && gameHost.isNotEmpty() && !AdBlockEngine.sameSite(here, gameHost)) return
        if (popupDialog != null || switching) return
        val text = runCatching {
            clipboardManager?.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString()
        }.getOrNull()
        offerShare(text, "clipboard")
    }

    private var openedAtElapsed = SystemClock.elapsedRealtime()
    private var lastClipStampChecked = 0L

    /**
     * Catches a result copied while the game was open that the clipboard listener missed (for example
     * while a pop-up had focus). Looks only at the clip's timestamp until there's a new clip, so the
     * "pasted from your clipboard" notice doesn't show for nothing. Android 8+ (needs the timestamp).
     */
    private fun checkClipboardSinceOpen(ignoreFocus: Boolean = false) {
        if (!isAutoLogActive() || Build.VERSION.SDK_INT < Build.VERSION_CODES.O || (!ignoreFocus && !hasWindowFocus())) return
        if (SystemClock.elapsedRealtime() < ignoreAiClipboardCopyUntilMs) return
        val cm = clipboardManager ?: return
        val desc = runCatching { cm.primaryClipDescription }.getOrNull() ?: return
        val stamp = desc.timestamp
        if (!clipNewSinceOpen(stamp) || stamp == lastClipStampChecked) return
        val isText = desc.hasMimeType(android.content.ClipDescription.MIMETYPE_TEXT_PLAIN) ||
            desc.hasMimeType(android.content.ClipDescription.MIMETYPE_TEXT_HTML)
        val isSensitive = desc.extras?.getBoolean("android.content.extra.IS_SENSITIVE", false) == true
        lastClipStampChecked = stamp
        if (!isText || isSensitive) return
        val text = runCatching { cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString() }.getOrNull()
        // Found after the fact, so it must explicitly name this game (not just any `#12` puzzle number).
        if (!ShareResultDetector.mentionsGameExplicitly(text, gameName, effectiveGameUrl)) return
        offerShare(text, "clipboard-late")
    }

    /**
     * Whether a clip's timestamp is after this game was opened. The platform stamps clips with
     * System.currentTimeMillis(); a value that small is treated as elapsedRealtime() instead.
     */
    private fun clipNewSinceOpen(stamp: Long): Boolean =
        if (stamp > WALL_CLOCK_MIN) stamp >= openedAt else stamp >= openedAtElapsed

    /** The current clip's timestamp, without reading the clip (which would show Android's "pasted" notice). */
    private fun currentClipStamp(): Long? =
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) null
        else runCatching { clipboardManager?.primaryClipDescription?.timestamp }.getOrNull()

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) checkClipboardSinceOpen()
    }

    /** Keeps the latest text that passes the strict share-result check; it is logged back in the hub. */
    private fun offerShare(text: String?, via: String): Boolean {
        // While switching games the old page is still alive: whatever it reports isn't the new game's.
        if (!isAutoLogActive() || text.isNullOrBlank() || switching) return false
        val clean = text.replace("\r\n", "\n").trim()
        if (clean == capturedShare) return false
        if (!ShareResultDetector.isStrictShareResult(clean, gameName, effectiveGameUrl)) {
            if (::webView.isInitialized && via == "probe") {
                runCatching { webView.evaluateJavascript("window.__dailiesResetShareProbe && window.__dailiesResetShareProbe()", null) }
            }
            return false
        }
        acceptShare(clean, via, confirmed = false)
        return true
    }

    /** Keeps [clean] as this game's result and shows the "result saved" card. */
    private fun acceptShare(clean: String, via: String, confirmed: Boolean) {
        hideScreenPrompt()
        val entry = lineup.firstOrNull { it.id == gameId }
        val wasDone = entry?.done == true
        capturedShare = clean
        capturedConfirmed = confirmed
        capturedAt = System.currentTimeMillis()
        entry?.done = true
        setResultWithLog(openLogOnReturn)
        if (inFinish || isFinishing || isDestroyed) return
        // Back on a game that was already done: keep the result quietly instead of asking again.
        if (via == "probe" && wasDone) return
        // A page can't keep a card over the game by sending results over and over.
        val now = SystemClock.elapsedRealtime()
        if (donePrompt != null && now - lastPromptAt < PROMPT_MIN_GAP_MS) return
        lastPromptAt = now
        showDonePrompt(clean)
    }

    /**
     * A link the game opens to share its result (1.8.3): X, WhatsApp, a text message… The result is in
     * the link, so it's read without opening anything. Taken like a copy: after the player's own tap,
     * or right after the hook pressed the game's Share button (once per page).
     */
    private fun captureShareLink(link: String, gesture: Boolean) {
        if (!isAutoLogActive()) return
        val text = ShareLinkText.extract(link) ?: return
        val now = SystemClock.elapsedRealtime()
        if (gesture || userActedWithin(SHARE_GESTURE_WINDOW_MS)) {
            offerShare(text, "link")
        } else if (findResults && now <= probeAcceptUntil && probeResultsThisPage < 1) {
            if (offerShare(text, "probe")) probeResultsThisPage += 1
        }
    }

    /**
     * A result the end screen shows when the game has no Share / Copy button (1.8.3), e.g. "Solved in
     * 4 guesses". Never logged by itself: a card asks, and only "Log it" keeps it. Once per page, and
     * not when a result was already found.
     */
    private fun offerScreenResult(raw: String?) {
        if (!isAutoLogActive()) return
        val line = raw?.replace(Regex("\\s+"), " ")?.trim()?.take(80).orEmpty()
        if (line.length < 3 || switching || capturedShare != null || screenOfferedThisPage || donePrompt != null) return
        if (lineup.firstOrNull { it.id == gameId }?.done == true) return
        if (!::container.isInitialized || isFinishing) return
        screenOfferedThisPage = true
        hideScreenPrompt()
        val (containerColor, tonalBg, tonalFg) = Triple(barColors[0], barColors[1], barColors[2])
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(14), dp(12), dp(14))
            background = GradientDrawable().apply {
                cornerRadius = dp(28).toFloat()
                setColor(containerColor)
                setStroke(maxOf(1, dp(1)), sheetStrokeColor())
            }
            elevation = dp(16).toFloat()
            isClickable = true
        }
        card.addView(TextView(this).apply {
            text = getString(R.string.screen_result_title, gameName)
            setTextColor(titleColor)
            textSize = 15f
            typeface = googleSansBold
            includeFontPadding = false
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        })
        card.addView(TextView(this).apply {
            text = line
            setTextColor(titleColor)
            alpha = 0.8f
            textSize = 13.5f
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(4), 0, 0)
        })
        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, 0)
        }
        buttons.addView(pill(getString(R.string.not_now), getString(R.string.not_now), tonalBg, tonalFg, R.drawable.ic_bar_close) { hideScreenPrompt() })
        buttons.addView(pill(getString(R.string.log_it), getString(R.string.log_it), accentColors[0], accentColors[1]) {
            hideScreenPrompt()
            // The game's name in front, so the hub knows whose result it is.
            acceptShare(if (line.contains(gameName, ignoreCase = true)) line else "$gameName: $line", "screen", confirmed = true)
        })
        card.addView(buttons)
        container.addView(card, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM).apply {
            leftMargin = dp(12) + lastLeftInsetPx
            rightMargin = dp(12) + lastRightInsetPx
            bottomMargin = dp(20) + maxOf(lastBottomInsetPx, root.paddingBottom)
        })
        card.translationY = dp(40).toFloat()
        card.alpha = 0f
        card.animate().translationY(0f).alpha(1f).setDuration(220).start()
        card.announceForAccessibility(getString(R.string.screen_result_title, gameName))
        screenPrompt = card
        updateBackIntercept()
    }

    private fun hideScreenPrompt() {
        screenPrompt?.let { v -> (v.parent as? ViewGroup)?.removeView(v) }
        screenPrompt = null
        updateBackIntercept()
    }

    /**
     * After a result is captured: "Play next" (opens the next unplayed game right here) or "Back to
     * hub". ✕ keeps playing. With no game left, only "Back to hub".
     */
    private fun showDonePrompt(result: String) {
        if (!::container.isInitialized || inFinish || isFinishing || isDestroyed) return
        hideDonePrompt()
        banner.removeCallbacks(hideBanner)
        banner.visibility = View.GONE
        val (containerColor, tonalBg, tonalFg) = Triple(barColors[0], barColors[1], barColors[2])
        val next = nextGame()
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(14), dp(12), dp(16))
            background = GradientDrawable().apply {
                cornerRadius = dp(28).toFloat()
                setColor(containerColor)
                setStroke(maxOf(1, dp(1)), sheetStrokeColor())
            }
            elevation = dp(16).toFloat()
            isClickable = true // taps on the card don't reach the game
        }
        val head = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(TextView(this).apply {
            text = getString(R.string.result_saved_title, gameName)
            setTextColor(titleColor)
            textSize = 16f
            typeface = googleSansBold
            includeFontPadding = false
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        })
        texts.addView(TextView(this).apply {
            text = if (next == null) getString(R.string.all_games_done) else result.lineSequence().firstOrNull().orEmpty().take(60)
            setTextColor(titleColor)
            alpha = 0.75f
            textSize = 13f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(4), 0, 0)
        })
        head.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        // The game may say "Copied!" for a result found automatically (nothing was copied): copy it here.
        head.addView(pill("", getString(R.string.copy_result), tonalBg, tonalFg, R.drawable.ic_bar_copy) {
            stopAutoNext()
            runCatching { clipboardManager?.setPrimaryClip(android.content.ClipData.newPlainText(gameName, result)) }
            showBanner(getString(R.string.result_copied))
        })
        head.addView(pill("", getString(R.string.keep_playing), tonalBg, tonalFg, R.drawable.ic_bar_close) { hideDonePrompt() })
        card.addView(head)
        val narrow = next != null && (resources.configuration.screenWidthDp < 380 || resources.configuration.fontScale > 1.15f)
        val buttons = LinearLayout(this).apply {
            orientation = if (narrow) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            gravity = if (narrow) Gravity.END else (Gravity.END or Gravity.CENTER_VERTICAL)
            setPadding(0, dp(12), 0, 0)
        }
        val hubPill = pill(getString(R.string.back_to_hub), getString(R.string.back_to_hub), tonalBg, tonalFg, R.drawable.ic_bar_arrow_back) {
            hideDonePrompt()
            finish()
        }
        buttons.addView(hubPill)
        var nextPill: TextView? = null
        if (next != null) {
            val availWidth = (resources.displayMetrics.widthPixels - root.paddingLeft - root.paddingRight - dp(if (narrow) 72 else 210))
                .coerceAtLeast(dp(140))
            nextPill = pill(getString(R.string.play_next_named, next.name), getString(R.string.play_next_named, next.name),
                accentColors[0], accentColors[1], R.drawable.ic_bar_next) {
                hideDonePrompt()
                switchToGame(next)
            }.apply {
                maxWidth = minOf(dp(240), availWidth)
                ellipsize = TextUtils.TruncateAt.END
                if (narrow) {
                    (layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
                        lp.marginStart = 0
                        lp.topMargin = dp(8)
                        layoutParams = lp
                    }
                }
            }
            buttons.addView(nextPill)
        }
        card.addView(buttons)
        container.addView(card, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM).apply {
            leftMargin = dp(12) + lastLeftInsetPx
            rightMargin = dp(12) + lastRightInsetPx
            bottomMargin = dp(20) + maxOf(lastBottomInsetPx, root.paddingBottom)
        })
        card.translationY = dp(40).toFloat()
        card.alpha = 0f
        card.animate().translationY(0f).alpha(1f).setDuration(220).start()
        card.announceForAccessibility(getString(R.string.result_saved_title, gameName))
        donePrompt = card
        updateBackIntercept()
        // Play all: count down on the Play button, then move on (Keep playing, Copy or a tap stops it).
        if (playAll && next != null && nextPill != null) startAutoNext(card, nextPill, next)
    }

    private fun startAutoNext(card: View, nextPill: TextView, next: LineupGame) {
        stopAutoNext()
        var left = AUTO_NEXT_SECONDS
        autoNextPill = nextPill
        autoNextName = next.name
        nextPill.text = getString(R.string.next_game_in, next.name, left)
        val tick = object : Runnable {
            override fun run() {
                if (donePrompt !== card || autoNext !== this) return
                if (geminiInputFocused || geminiInputView?.hasFocus() == true) {
                    banner.postDelayed(this, 1000)
                    return
                }
                left -= 1
                if (left <= 0) {
                    autoNext = null
                    hideDonePrompt()
                    switchToGame(next)
                    return
                }
                nextPill.text = getString(R.string.next_game_in, next.name, left)
                banner.postDelayed(this, 1000)
            }
        }
        autoNext = tick
        banner.postDelayed(tick, 1000)
    }

    /** Stops Play all's countdown; the button goes back to "Play <game>". */
    private fun stopAutoNext() {
        autoNext?.let { if (::banner.isInitialized) banner.removeCallbacks(it) }
        autoNext = null
        autoNextPill?.text = getString(R.string.play_next_named, autoNextName)
        autoNextPill = null
    }

    private fun hideDonePrompt() {
        stopAutoNext()
        donePrompt?.let { v -> (v.parent as? ViewGroup)?.removeView(v) }
        donePrompt = null
        updateBackIntercept()
    }

    private fun showBanner(text: String) {
        if (!::banner.isInitialized) return
        banner.removeCallbacks(hideBanner)
        banner.animate().cancel()
        banner.animate().withEndAction(null)
        banner.text = text
        banner.alpha = 0f
        banner.visibility = View.VISIBLE
        banner.animate().alpha(1f).setDuration(180).withEndAction(null).start()
        banner.postDelayed(hideBanner, 3500)
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        val a = ev.actionMasked
        if (a == MotionEvent.ACTION_DOWN || a == MotionEvent.ACTION_UP) {
            lastUserInputAt = SystemClock.elapsedRealtime()
            hasUserInteracted = true
        }
        // A real tap is the player's own: nothing the hook pressed is guarded or waiting for probe acceptance.
        if (a == MotionEvent.ACTION_DOWN) {
            probeGuardUntil = 0L
            probeAcceptUntil = 0L
        }
        // Floating AI card keyboard isolation: touches inside geminiCard arm zero-shift IME mode before focus,
        // while touches on the visible game area keep the underlying WebView scrollable/interactive without
        // stealing focus or shifting layout.
        if (a == MotionEvent.ACTION_DOWN) {
            val gCard = geminiCard
            if (gCard != null && gCard.visibility == View.VISIBLE) {
                val loc = IntArray(2)
                gCard.getLocationOnScreen(loc)
                val hitGemini = Rect(loc[0], loc[1], loc[0] + gCard.width, loc[1] + gCard.height)
                    .contains(ev.rawX.toInt(), ev.rawY.toInt())
                if (hitGemini) {
                    imeOwnedByGemini = true
                    setGeminiSoftInputAdjustNothing(true)
                } else {
                    lastWebViewBoardMutationAtMs = SystemClock.elapsedRealtime()
                    if (!geminiInputFocused && geminiInputView?.hasFocus() != true) {
                        imeOwnedByGemini = false
                        setGeminiSoftInputAdjustNothing(false)
                        setWebViewTouchFocusEnabled(true)
                    } else if (lastImeBottomPx == 0) {
                        setWebViewTouchFocusEnabled(true)
                    }
                }
            } else {
                lastWebViewBoardMutationAtMs = SystemClock.elapsedRealtime()
            }
        }
        // Play all: touching the game (not the card) means "I'm still playing".
        if (a == MotionEvent.ACTION_DOWN && autoNext != null) {
            val card = donePrompt
            val hitCard = if (card != null && card.isShown) {
                val loc = IntArray(2)
                card.getLocationOnScreen(loc)
                val r = android.graphics.Rect(loc[0], loc[1], loc[0] + card.width, loc[1] + card.height)
                r.contains(ev.rawX.toInt(), ev.rawY.toInt())
            } else false
            if (!hitCard) stopAutoNext()
        }
        return super.dispatchTouchEvent(ev)
    }

    // Key presses (hardware keyboard, D-pad, accessibility) count as user input too.
    override fun onUserInteraction() {
        super.onUserInteraction()
        lastUserInputAt = SystemClock.elapsedRealtime()
        hasUserInteracted = true
    }

    private fun userActedWithin(ms: Long): Boolean =
        lastUserInputAt > 0 && SystemClock.elapsedRealtime() - lastUserInputAt <= ms

    // =====================================================================================
    // Ad blocking
    // =====================================================================================

    private fun filterRequest(request: WebResourceRequest, fromServiceWorker: Boolean = false): WebResourceResponse? {
        val url = request.url ?: return null
        if (request.isForMainFrame) {
            if (!fromServiceWorker) {
                url.host?.let { pendingPageHost = it.lowercase(Locale.US) }
            }
            return null
        }
        val firstParty = if (fromServiceWorker) {
            GamePlayerPolicy.serviceWorkerFirstPartyHost(request.requestHeaders, pageHost)
        } else {
            pageHost
        }
        return blockedResponseFor(request, firstParty)
    }

    /** The ad-blocking verdict for a sub-resource of a page on [firstPartyHost]: null to let it load. */
    private fun blockedResponseFor(request: WebResourceRequest, firstPartyHost: String?): WebResourceResponse? {
        val url = request.url ?: return null
        if (!adBlockActive) return null
        val scheme = url.scheme?.lowercase(Locale.US)
        if (scheme != "http" && scheme != "https") return null
        val engine = AdBlocker.network() ?: return null
        val s = url.toString()
        val headers = request.requestHeaders.orEmpty()
        val accept = headers.entries.firstOrNull { it.key.equals("Accept", true) }?.value
        val requestedWith = headers.entries.firstOrNull { it.key.equals("X-Requested-With", true) }?.value
        val secFetchDest = headers.entries.firstOrNull { it.key.equals("Sec-Fetch-Dest", true) }?.value
        val type = AdBlockEngine.inferType(s, accept, false, requestedWith, secFetchDest)
        if (!engine.shouldBlock(s, firstPartyHost, type, secFetchDest = secFetchDest)) return null
        onRequestBlocked()
        // Ad libraries a game may call directly get a harmless stand-in so the game doesn't stall.
        if (type == AdBlockEngine.RequestType.SCRIPT || type == AdBlockEngine.RequestType.OTHER) {
            Surrogates.forUrl(s)?.let { js -> return scriptResponse(js) }
        }
        return emptyResponse()
    }

    private fun onRequestBlocked() {
        blockedCount.incrementAndGet()
        if (shieldUpdatePending.compareAndSet(false, true)) {
            container.postDelayed({
                shieldUpdatePending.set(false)
                updateShieldPill()
            }, 250)
        }
    }

    /**
     * Adjusts top bar action pills and Collapse button placement by screen width so narrow phones
     * (< 430dp) keep plenty of room for `titleView` (minWidth 88dp) and never clip `Log` off-screen.
     */
    private fun applyResponsiveTopBarMetrics() {
        val widthDp = resources.configuration.screenWidthDp
        val fontScale = resources.configuration.fontScale
        val compact = widthDp < COMPACT_BAR_DP || fontScale > 1.15f
        val veryNarrow = widthDp < 390 || fontScale > 1.15f
        val iconSidePad = dp(if (veryNarrow) 8 else if (compact) 11 else 14)
        val iconMinW = dp(if (veryNarrow) 36 else if (compact) 42 else 48)
        val gap = dp(if (veryNarrow) 2 else if (compact) 3 else 4)
        titleView?.minWidth = dp(if (veryNarrow) 76 else 88)
        collapseBarPill?.visibility = if (collapsibleBarActive && !compact) View.VISIBLE else View.GONE
        topBarActionPills.forEachIndexed { idx, p ->
            p.minWidth = iconMinW
            p.setPadding(iconSidePad, dp(if (veryNarrow) 12 else 14), iconSidePad, dp(if (veryNarrow) 12 else 14))
            (p.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
                val targetMargin = if (idx == 0) 0 else gap
                if (lp.marginStart != targetMargin) {
                    lp.marginStart = targetMargin
                    p.layoutParams = lp
                }
            }
        }
        logPill?.let { lpView ->
            lpView.setPadding(dp(if (compact) 11 else 14), dp(10), dp(if (compact) 13 else 16), dp(10))
            lpView.compoundDrawablePadding = dp(if (compact) 4 else 6)
            (lpView.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
                if (lp.marginStart != gap) {
                    lp.marginStart = gap
                    lpView.layoutParams = lp
                }
            }
        }
        updateShieldPill()
    }

    /** Shield pill: icon, the blocked count when the bar has room for it, and a spoken state. */
    private fun updateShieldPill() {
        val p = shieldPill ?: return
        val n = blockedCount.get()
        val widthDp = resources.configuration.screenWidthDp
        val compact = widthDp < COMPACT_BAR_DP
        val showCount = adBlockActive && n > 0 && widthDp >= WIDE_BAR_DP
        p.text = if (showCount) (if (n > 999) "999+" else n.toString()) else ""
        p.compoundDrawablePadding = if (p.text.isNullOrEmpty()) 0 else dp(6)
        p.minWidth = dp(if (compact) 42 else 48)
        if (showCount) {
            p.setPadding(dp(14), dp(10), dp(16), dp(10))
        } else {
            val side = dp(if (compact) 11 else 14)
            p.setPadding(side, dp(14), side, dp(14))
        }
        (p.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
            val gap = dp(if (compact) 3 else 4)
            if (lp.marginStart != gap) {
                lp.marginStart = gap
                p.layoutParams = lp
            }
        }
        p.contentDescription = when {
            !adBlockActive -> "Ad blocking off for this site. Tap to block ads."
            n == 1 -> "Ad blocking on, 1 request blocked. Tap to allow ads on this site."
            n > 1 -> "Ad blocking on, $n requests blocked. Tap to allow ads on this site."
            else -> "Ad blocking on. Tap to allow ads on this site."
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        openPopups.toList().forEach { runCatching { it.dismiss() } }
        openPopups.clear()
        val nightMode = newConfig.uiMode and Configuration.UI_MODE_NIGHT_MASK
        if (nightMode != lastNightMode) {
            lastNightMode = nightMode
            val light = ThemePrefs.isLight(this)
            WindowCompat.getInsetsController(window, window.decorView).apply {
                isAppearanceLightStatusBars = light
                isAppearanceLightNavigationBars = light
            }
            surfaceColor = ThemePrefs.surfaceColor(this)
            window.setBackgroundDrawable(surfaceColor.toDrawable())
            if (::container.isInitialized) container.setBackgroundColor(surfaceColor)
            if (::root.isInitialized) root.setBackgroundColor(surfaceColor)
            if (::webContainer.isInitialized) webContainer.setBackgroundColor(surfaceColor)
            if (::webView.isInitialized) {
                webView.setBackgroundColor(surfaceColor)
                applyDarkPages(webView)
            }
            popupView?.let { pv ->
                pv.setBackgroundColor(surfaceColor)
                applyDarkPages(pv)
            }
            val amoled = ThemePrefs.isAmoled(this)
            val isDynamic = ThemePrefs.isDynamic(this)
            val containerColor0 = when {
                light && isDynamic -> getColor(android.R.color.system_neutral2_50)
                light -> LIGHT_CONTAINER
                amoled -> Color.BLACK
                isDynamic -> getColor(android.R.color.system_neutral2_800)
                else -> CONTAINER
            }
            val primaryColor0 = when { light && isDynamic -> getColor(android.R.color.system_accent1_600); light -> LIGHT_PRIMARY; isDynamic -> getColor(android.R.color.system_accent1_200); else -> PRIMARY }
            val onPrimaryColor0 = when { light -> Color.WHITE; isDynamic -> getColor(android.R.color.system_accent1_800); else -> ON_PRIMARY }
            val primaryContainerColor0 = when { light && isDynamic -> getColor(android.R.color.system_accent1_100); light -> LIGHT_PRIMARY_CONTAINER; isDynamic -> getColor(android.R.color.system_accent1_700); else -> PRIMARY_CONTAINER }
            val onPrimaryContainerColor0 = when { light && isDynamic -> getColor(android.R.color.system_accent1_900); light -> LIGHT_ON_PRIMARY_CONTAINER; isDynamic -> getColor(android.R.color.system_accent1_100); else -> ON_PRIMARY_CONTAINER }
            titleColor = if (light) LIGHT_ON_SURFACE else Color.WHITE
            val themed = ThemePrefs.playerColors(this)
            val containerColor = if (amoled) containerColor0 else themed["container"] ?: containerColor0
            val primaryColor = themed["primary"] ?: primaryColor0
            val onPrimaryColor = themed["onPrimary"] ?: onPrimaryColor0
            val primaryContainerColor = themed["primaryContainer"] ?: primaryContainerColor0
            val onPrimaryContainerColor = themed["onPrimaryContainer"] ?: onPrimaryContainerColor0
            barColors = intArrayOf(containerColor, primaryContainerColor, onPrimaryContainerColor)
            accentColor = if (light) primaryColor else primaryContainerColor
            accentColors = intArrayOf(primaryColor, onPrimaryColor)
            menuColors = selectMenuColors(light, containerColor, titleColor, primaryColor, primaryContainerColor, onPrimaryContainerColor)
            topBarView?.background = barBackground(containerColor, light)
            titleView?.setTextColor(titleColor)
            titleView?.let { androidx.core.widget.TextViewCompat.setCompoundDrawableTintList(it, ColorStateList.valueOf(titleColor)) }
            fun recolorPill(p: TextView?, bg: Int, fg: Int) {
                p ?: return
                p.setTextColor(fg)
                val hasSparkle = topBarSparkle != null && p.compoundDrawablesRelative.any { it === topBarSparkle }
                if (!hasSparkle) {
                    androidx.core.widget.TextViewCompat.setCompoundDrawableTintList(p, ColorStateList.valueOf(fg))
                }
                val ripple = p.background as? android.graphics.drawable.RippleDrawable
                val shape = ripple?.findDrawableByLayerId(android.R.id.background) as? GradientDrawable
                    ?: (ripple?.getDrawable(0) as? GradientDrawable)
                    ?: (p.background as? GradientDrawable)
                shape?.setColor(bg)
            }
            topBarSparkle?.setLightTheme(light)
            topBarActionPills.forEach { recolorPill(it, primaryContainerColor, onPrimaryContainerColor) }
            recolorPill(shieldPill, primaryContainerColor, onPrimaryContainerColor)
            recolorPill(logPill, primaryColor, onPrimaryColor)
            if (::progress.isInitialized) progress.progressTintList = ColorStateList.valueOf(primaryColor)
            if (::banner.isInitialized) {
                banner.setTextColor(onPrimaryContainerColor)
                androidx.core.widget.TextViewCompat.setCompoundDrawableTintList(banner, ColorStateList.valueOf(onPrimaryContainerColor))
                (banner.background as? GradientDrawable)?.apply {
                    setColor(primaryContainerColor)
                    setStroke(maxOf(1, dp(1)), sheetStrokeColor())
                }
            }
            (collapsedBarPill?.background as? GradientDrawable)?.apply {
                val bgAlpha = if (light) 0xE0 else 0xD4
                setColor((containerColor and 0x00FFFFFF) or (bgAlpha shl 24))
                setStroke(maxOf(1, dp(1)), sheetStrokeColor())
            }
            cachedHistorySpanned = null
            if (geminiCard != null) {
                val wasOpen = geminiCardOpen
                val savedX = geminiCard?.translationX ?: 0f
                val savedY = geminiCard?.translationY ?: 0f
                val savedDraft = geminiInputView?.text?.toString().orEmpty()
                (geminiCard?.parent as? ViewGroup)?.removeView(geminiCard)
                geminiCard = null
                if (wasOpen) {
                    buildGeminiOverlayViews()
                    if (savedDraft.isNotEmpty()) {
                        geminiInputView?.setText(savedDraft)
                        geminiInputView?.setSelection(savedDraft.length)
                    }
                    geminiCard?.visibility = View.VISIBLE
                    geminiCard?.translationX = savedX
                    geminiCard?.translationY = savedY
                    setGeminiStreamingState(geminiStreaming)
                    if (geminiStreaming && (!liveStreamingUserPrompt.isNullOrEmpty() || !liveStreamingAssistantText.isNullOrEmpty())) {
                        renderGeminiTranscript(
                            liveUserPrompt = liveStreamingUserPrompt,
                            liveAssistantText = liveStreamingAssistantText,
                            liveModelLabel = liveStreamingModelLabel
                        )
                    } else {
                        renderGeminiTranscript()
                    }
                }
            }
            popupDialog?.window?.let { w ->
                WindowCompat.getInsetsController(w, w.decorView).apply {
                    isAppearanceLightStatusBars = light
                    isAppearanceLightNavigationBars = light
                }
            }
        }
        applyResponsiveTopBarMetrics()
        if (::container.isInitialized) {
            container.post {
                clampGeminiCardBounds()
                clampCollapsedBarPill()
            }
        }
    }

    /**
     * Documents already sent their page CSS. Keyed by the per-document nonce cosmetic.js sends, so a
     * reload or the next page on the same host gets its CSS again; cleared on every new page.
     */
    private val helloAnswered = java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<String, Boolean>())

    private fun cosmeticCssFor(host: String, data: String, isMainFrame: Boolean): String? {
        val filters = AdBlocker.cosmeticsForPage(host) ?: return null
        return runCatching {
            val m = JSONObject(data)
            when (m.optString("t")) {
                "hello" -> {
                    // Cap total hello replies (including main frame) so a hostile page can't flood cosmeticExecutor.
                    if (helloAnswered.size >= MAX_FRAME_HELLOS) return@runCatching null
                    val key = host + "|" + isMainFrame + "|" + m.optString("n").take(64)
                    if (helloAnswered.add(key)) filters.pageCss(host, includeComplexGeneric = isMainFrame) else null
                }
                "tokens" -> {
                    val arr: JSONArray = m.optJSONArray("tokens") ?: return@runCatching null
                    val n = minOf(arr.length(), MAX_TOKENS_PER_BATCH)
                    val tokens = ArrayList<String>(n)
                    for (i in 0 until n) tokens.add(arr.optString(i))
                    filters.cssForTokens(host, tokens)
                }
                else -> null
            }
        }.getOrNull()?.takeIf { it.isNotEmpty() }
    }

    /** Shield button: allow ads on this site (e.g. if blocking breaks it) or turn blocking back on. */
    private fun toggleSiteAdBlocking() {
        val host = gameHost.ifEmpty { return }
        val nowActive = !adBlockActive
        GamePrefs.setSiteAllowed(this, host, !nowActive)
        adBlockActive = nowActive
        webView.settings.javaScriptCanOpenWindowsAutomatically = !nowActive
        blockedCount.set(0)
        helloAnswered.clear()
        shieldPill?.let { p ->
            val icon = androidx.core.content.ContextCompat.getDrawable(
                this, if (nowActive) R.drawable.ic_bar_shield else R.drawable.ic_bar_shield_off
            )?.mutate()
            icon?.setBounds(0, 0, dp(20), dp(20))
            p.setCompoundDrawablesRelative(icon, null, null, null)
        }
        updateShieldPill()
        showBanner(getString(if (nowActive) R.string.adblock_on_site else R.string.adblock_off_site, AdBlockEngine.siteOf(host)))
        webView.reload()
    }

    private fun updateBackIntercept() {
        val geminiOpen = geminiCard?.visibility == View.VISIBLE
        backCallback.isEnabled = customView != null || donePrompt != null || screenPrompt != null || geminiOpen || selectMenuOpen ||
            (::webView.isInitialized && webView.canGoBack())
    }

    private fun handleGameBackPress() {
        when {
            customView != null -> exitFullscreen()
            donePrompt != null -> hideDonePrompt()
            screenPrompt != null -> hideScreenPrompt()
            geminiCard?.visibility == View.VISIBLE -> dismissGeminiOverlay()
            selectMenuOpen && ::webView.isInitialized -> {
                selectMenuOpen = false
                updateBackIntercept()
                val answered = java.util.concurrent.atomic.AtomicBoolean(false)
                val fallback = Runnable {
                    if (answered.compareAndSet(false, true) && !isFinishing && !isDestroyed) handleGameBackPress()
                }
                container.postDelayed(fallback, 180L)
                webView.evaluateJavascript("(window.__dailiesCloseSelectMenu ? window.__dailiesCloseSelectMenu() : false)") { closed ->
                    container.removeCallbacks(fallback)
                    if (answered.compareAndSet(false, true) && closed != "true" && !isFinishing && !isDestroyed) handleGameBackPress()
                }
            }
            ::webView.isInitialized && webView.canGoBack() -> {
                val answered = java.util.concurrent.atomic.AtomicBoolean(false)
                val fallback = Runnable {
                    if (answered.compareAndSet(false, true) && ::webView.isInitialized && webView.canGoBack() && !isFinishing && !isDestroyed) webView.goBack()
                }
                container.postDelayed(fallback, 180L)
                webView.evaluateJavascript("(window.__dailiesCloseSelectMenu ? window.__dailiesCloseSelectMenu() : false)") { closed ->
                    container.removeCallbacks(fallback)
                    if (answered.compareAndSet(false, true) && closed != "true" && ::webView.isInitialized && webView.canGoBack() && !isFinishing && !isDestroyed) webView.goBack()
                }
            }
            else -> finish()
        }
    }

    private fun exitFullscreen() {
        val view = customView ?: return
        container.removeView(view)
        customView = null
        root.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
        root.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        if (barCollapsed) collapsedBarPill?.visibility = View.VISIBLE
        if (geminiCardOpen) geminiCard?.visibility = View.VISIBLE
        customViewCallback?.onCustomViewHidden()
        customViewCallback = null
        WindowCompat.getInsetsController(window, window.decorView).show(WindowInsetsCompat.Type.systemBars())
        syncGeminiAnimators()
        updateBackIntercept()
    }

    /** Picks the best system picker for the page's `accept` attribute and `multiple` flag. */
    private fun launchUploadPicker(params: WebChromeClient.FileChooserParams?) {
        val accept = params?.acceptTypes.orEmpty()
            .flatMap { it.split(',') }
            .map { it.trim().lowercase(Locale.US) }
            .filter { it.isNotEmpty() }
        val multiple = params?.mode == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE
        val allImages = accept.isNotEmpty() && accept.all { it.startsWith("image/") || it in IMAGE_EXTENSIONS }
        val allVideos = accept.isNotEmpty() && accept.all { it.startsWith("video/") }
        val allMedia = accept.isNotEmpty() && accept.all { it.startsWith("image/") || it.startsWith("video/") || it in IMAGE_EXTENSIONS }
        val mediaType = when {
            allImages -> ActivityResultContracts.PickVisualMedia.ImageOnly
            allVideos -> ActivityResultContracts.PickVisualMedia.VideoOnly
            allMedia -> ActivityResultContracts.PickVisualMedia.ImageAndVideo
            else -> null
        }
        if (mediaType != null) {
            val request = PickVisualMediaRequest.Builder().setMediaType(mediaType).build()
            if (multiple) pickManyMedia.launch(request) else pickOneMedia.launch(request)
            return
        }
        val mimeMap = android.webkit.MimeTypeMap.getSingleton()
        val mimeTypes = accept.mapNotNull { entry ->
            when {
                entry.contains('/') -> entry
                entry.startsWith('.') && entry.length > 1 -> mimeMap.getMimeTypeFromExtension(entry.substring(1))
                else -> null
            }
        }.distinct().ifEmpty { listOf("*/*") }.toTypedArray()
        if (multiple) pickManyDocuments.launch(mimeTypes) else pickOneDocument.launch(mimeTypes)
    }

    private fun deliverFiles(uris: List<Uri>) {
        fileChooserCallback?.onReceiveValue(if (uris.isEmpty()) null else uris.toTypedArray())
        fileChooserCallback = null
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (::webView.isInitialized) webView.saveState(outState)
        outState.putLong(STATE_OPENED_AT, openedAt)
        outState.putLong(STATE_OPENED_ELAPSED, (SystemClock.elapsedRealtime() - openedAtElapsed).coerceAtLeast(0L))
        capturedShare?.let { outState.putString(STATE_SHARE_TEXT, it) }
        outState.putBoolean(STATE_SHARE_CONFIRMED, capturedConfirmed)
        outState.putLong(STATE_SHARE_AT, capturedAt)
        outState.putLong(STATE_FOREGROUND_MS, foregroundMs + if (resumedAt > 0) SystemClock.elapsedRealtime() - resumedAt else 0L)
        outState.putBoolean(STATE_OPEN_LOG, openLogOnReturn)
        outState.putString(STATE_GAME_ID, gameId)
        outState.putString(STATE_GAME_NAME, gameName)
        outState.putString(STATE_GAME_URL, gameUrl)
        outState.putString(STATE_EFFECTIVE_GAME_URL, effectiveGameUrl)
        lastPageUrl?.let { outState.putString(STATE_LAST_PAGE_URL, it) }
        outState.putBoolean(STATE_USER_INTERACTED, hasUserInteracted)
        outState.putBoolean(STATE_BAR_COLLAPSED, barCollapsed)
        outState.putString(STATE_LINEUP, lineupJson())
        outState.putBoolean(STATE_PLAY_ALL, playAll)
        outState.putBoolean(STATE_LOGGED_RESULT, currentGameLoggedResult)
        outState.putString(STATE_EARLIER, earlierResults.toString())
        outState.putLong(STATE_CLIP_STAMP, lastClipStampChecked)
        outState.putBoolean(STATE_CLEAR_HISTORY, clearHistoryOnLoad || clearHistoryAtFinish)
    }

    /**
     * Runs infinite iridescent/aurora ValueAnimators ONLY while their owning view is actively
     * visible on screen during a resumed session (zero hidden 60-120fps frame drain).
     */
    private var introShimmerPlayed = false
    private fun syncGeminiAnimators() {
        val occluded = popupDialog?.isShowing == true || customView != null
        val active = resumedAt > 0L && !isFinishing && !isDestroyed && !occluded
        val streaming = geminiJob?.isActive == true
        val barIconVisible = active && !barCollapsed && topBarView?.visibility == View.VISIBLE
        if (barIconVisible && streaming) {
            topBarSparkle?.start()
        } else if (barIconVisible && !introShimmerPlayed) {
            introShimmerPlayed = true
            topBarSparkle?.playBurst(1400L)
        } else if (!streaming || !barIconVisible) {
            topBarSparkle?.stop()
        }

        val cardVisible = active && geminiCard?.visibility == View.VISIBLE
        if (cardVisible && streaming) {
            cardAuroraDrawable?.start()
            cardLogoSparkle?.start()
        } else if (!cardVisible || !streaming) {
            cardAuroraDrawable?.stop()
            cardLogoSparkle?.stop()
        }
    }

    override fun onPause() {
        super.onPause()
        stopAutoNext()
        if (resumedAt > 0) foregroundMs += SystemClock.elapsedRealtime() - resumedAt
        resumedAt = 0L
        syncGeminiAnimators()
        // Keep the result current if backgrounded; skip duplicate save if finish() already persisted it.
        if (gameId.isNotEmpty() && !inFinish && !isFinishing) {
            setResultWithLog(openLogOnReturn)
        }
        runCatching { clipboardManager?.removePrimaryClipChangedListener(clipListener) }
        if (::webView.isInitialized) webView.onPause()
        // Flush cookies off the UI thread so exit/switch animations never stutter on disk I/O (K6).
        bgIoExecutor.execute { runCatching { CookieManager.getInstance().flush() } }
    }

    private fun syncClipboardListener() {
        if (isAutoLogActive()) {
            if (clipboardManager == null) {
                clipboardManager = getSystemService(CLIPBOARD_SERVICE) as? ClipboardManager
            }
            runCatching { clipboardManager?.removePrimaryClipChangedListener(clipListener) }
            runCatching { clipboardManager?.addPrimaryClipChangedListener(clipListener) }
        } else {
            runCatching { clipboardManager?.removePrimaryClipChangedListener(clipListener) }
        }
    }

    override fun onResume() {
        super.onResume()
        resumedAt = SystemClock.elapsedRealtime()
        syncGeminiAnimators()
        if (geminiCard != null && !geminiStreaming && GamePrefs.effectiveAgenticModel(this) != lastConfiguredGeminiProfile) {
            refreshGeminiStatusInCard()
        }
        activeFilter = WeakReference(this)
        val activeId = gameId
        if (activeId.isNotEmpty()) {
            if (skipInitialResumeStoreCheck) {
                // Fresh onCreate already received currentGameLoggedResult directly from the hub intent.
                skipInitialResumeStoreCheck = false
            } else {
                val appCtx = applicationContext
                bgIoExecutor.execute {
                    val loggedNow = runCatching { GameStore.completedWithLoggedResultOrNull(appCtx, activeId) }.getOrNull()
                    if (loggedNow != null) {
                        runOnUiThread {
                            if (!isFinishing && !isDestroyed && gameId == activeId && loggedNow != currentGameLoggedResult) {
                                currentGameLoggedResult = loggedNow
                                logPill?.visibility = if (loggedNow || NytGamesSync.isActivelyManagedUrl(this, gameUrl)) View.GONE else View.VISIBLE
                                syncShareHookRegistration()
                            }
                        }
                    }
                }
            }
            if (preloaded?.let { System.currentTimeMillis() >= it.expiresAt } == true) {
                preloaded = null
            }
        }
        syncClipboardListener()
        if (::webView.isInitialized) webView.onResume()
    }

    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations) {
            AppIcon.applyAsync(applicationContext)
        }
    }

    override fun onDestroy() {
        destroyed.set(true)
        topBarSparkle?.stop()
        cardAuroraDrawable?.stop()
        cardLogoSparkle?.stop()
        topBarSparkle = null
        cardAuroraDrawable = null
        cardLogoSparkle = null
        geminiJob?.cancel()
        geminiScopeRef?.cancel()
        geminiScopeRef = null
        geminiHelper?.close()
        geminiHelper = null
        invalidatePrewarmedGeminiSnapshot()
        cachedHistorySpanned = null
        liveStreamingUserPrompt = null
        liveStreamingAssistantText = null
        liveStreamingModelLabel = null
        if (activeFilter.get() === this) activeFilter = WeakReference(null)
        cosmeticExecutor.shutdownNow()
        if (::banner.isInitialized) { banner.removeCallbacks(hideBanner); banner.removeCallbacks(endSwitch) }
        autoNext?.let { if (::banner.isInitialized) banner.removeCallbacks(it) }
        autoNext = null
        dismissTransientPopups()
        fileChooserCallback?.onReceiveValue(null)
        fileChooserCallback = null
        exitFullscreen()
        closePopup()
        if (::webView.isInitialized) {
            (webView.parent as? ViewGroup)?.removeView(webView)
            webView.destroy()
        }
        super.onDestroy()
    }

    // ---- Collapsible Game Bar (Game Enhancements) ----

    @SuppressLint("ClickableViewAccessibility")
    private fun buildCollapsedBarPill(containerColor: Int, fgColor: Int): View {
        val bgAlpha = if (ThemePrefs.isLight(this)) 0xE0 else 0xD4
        val bg = (containerColor and 0x00FFFFFF) or (bgAlpha shl 24)
        val pill = LinearLayout(this).apply {
            requestHighRefreshRate()
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            minimumHeight = dp(42)
            minimumWidth = dp(76)
            setPadding(dp(16), dp(10), dp(16), dp(10))
            background = GradientDrawable().apply {
                cornerRadius = dp(999).toFloat()
                setColor(bg)
                setStroke(maxOf(1, dp(1)), sheetStrokeColor())
            }
            elevation = dp(6).toFloat()
            visibility = View.GONE
            alpha = 0f
            contentDescription = "Expand game bar"
            isClickable = true
            isFocusable = true
        }
        val icon = ImageView(this).apply {
            setImageResource(R.drawable.ic_bar_expand_m3)
            imageTintList = ColorStateList.valueOf(fgColor)
            layoutParams = LinearLayout.LayoutParams(dp(18), dp(18))
        }
        val label = TextView(this).apply {
            text = "Bar"
            setTextColor(fgColor)
            textSize = 12f
            typeface = googleSansBold
            includeFontPadding = false
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(5)
            }
        }
        pill.addView(icon)
        pill.addView(label)

        val touchSlop = android.view.ViewConfiguration.get(this).scaledTouchSlop
        var downRawX = 0f
        var downRawY = 0f
        var startTransX = 0f
        var draggedHoriz = false
        var expandedByPull = false
        pill.setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = ev.rawX
                    downRawY = ev.rawY
                    startTransX = v.translationX
                    draggedHoriz = false
                    expandedByPull = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (expandedByPull) return@setOnTouchListener true
                    val dx = ev.rawX - downRawX
                    val dy = ev.rawY - downRawY
                    if (!draggedHoriz && dy > maxOf(touchSlop, dp(16)) && kotlin.math.abs(dy) > kotlin.math.abs(dx)) {
                        expandedByPull = true
                        setTopBarCollapsed(false)
                        true
                    } else if (draggedHoriz || kotlin.math.abs(dx) > touchSlop) {
                        if (!draggedHoriz) {
                            draggedHoriz = true
                            downRawX = ev.rawX
                            startTransX = v.translationX
                        }
                        val minX = (lastLeftInsetPx + dp(8)).toFloat() - v.left
                        val maxX = (container.width - lastRightInsetPx - dp(8)).toFloat() - v.right
                        v.translationX = (startTransX + (ev.rawX - downRawX)).coerceIn(minOf(minX, maxX), maxOf(minX, maxX))
                        true
                    } else {
                        true
                    }
                }
                MotionEvent.ACTION_UP -> {
                    if (!draggedHoriz && !expandedByPull) {
                        v.performClick()
                    }
                    true
                }
                else -> false
            }
        }
        pill.setOnClickListener { setTopBarCollapsed(false) }
        return pill
    }

    private fun clampCollapsedBarPill() {
        val v = collapsedBarPill ?: return
        if (!::container.isInitialized || v.width <= 0 || container.width <= 0) return
        val minX = (lastLeftInsetPx + dp(8)).toFloat() - v.left
        val maxX = (container.width - lastRightInsetPx - dp(8)).toFloat() - v.right
        v.translationX = v.translationX.coerceIn(minOf(minX, maxX), maxOf(minX, maxX))
    }

    private fun setTopBarCollapsed(collapsed: Boolean) {
        val bar = topBarView ?: return
        val pill = collapsedBarPill ?: return
        if (barCollapsed == collapsed) return
        barCollapsed = collapsed
        bar.requestHighRefreshRate()
        if (collapsed) {
            topBarSparkle?.stop()
            bar.animate().cancel()
            bar.animate()
                .withLayer()
                .translationY(-bar.height.coerceAtLeast(dp(56)).toFloat())
                .alpha(0f)
                .setDuration(195)
                .setInterpolator(m3StandardInterpolator)
                .withEndAction {
                    if (barCollapsed) {
                        bar.visibility = View.GONE
                        bar.translationY = 0f
                        bar.alpha = 1f
                        root.setPadding(0, lastTopInsetPx, 0, root.paddingBottom)
                        syncGeminiAnimators()
                        clampGeminiCardBounds()
                    }
                }
                .start()
            pill.visibility = View.VISIBLE
            pill.post { clampCollapsedBarPill() }
            pill.translationY = -dp(14).toFloat()
            pill.alpha = 0f
            pill.animate()
                .withLayer()
                .translationY(0f)
                .alpha(1f)
                .setDuration(220)
                .setInterpolator(m3StandardInterpolator)
                .start()
        } else {
            pill.animate().cancel()
            pill.animate()
                .withLayer()
                .translationY(-dp(12).toFloat())
                .alpha(0f)
                .setDuration(145)
                .setInterpolator(m3AccelerateInterpolator)
                .withEndAction {
                    if (!barCollapsed) pill.visibility = View.GONE
                }
                .start()
            root.setPadding(0, 0, 0, root.paddingBottom)
            bar.visibility = View.VISIBLE
            syncGeminiAnimators()
            bar.translationY = -dp(48).toFloat()
            bar.alpha = 0f
            bar.animate()
                .withLayer()
                .translationY(0f)
                .alpha(1f)
                .setDuration(220)
                .setInterpolator(m3StandardInterpolator)
                .withEndAction { clampGeminiCardBounds() }
                .start()
            bar.post { clampGeminiCardBounds() }
        }
    }

    // ---- Agentic Assistance Floating Mini Overlay Card (Game Enhancements) ----

    private data class PrewarmedGeminiSnapshot(
        val preEncodedJpegBase64: String?,
        val bitmap: Bitmap?,
        val context: ExtractedGameContext,
        val capturedAtMs: Long,
        val pageUrl: String
    )

    private fun invalidatePrewarmedGeminiSnapshot() {
        prewarmSnapshotSeq += 1
        val prev = prewarmedGeminiSnapshot
        prewarmedGeminiSnapshot = null
        prev?.bitmap?.let { bmp ->
            runCatching { if (!bmp.isRecycled) bmp.recycle() }
        }
    }

    private fun blendOverlayRgb(a: Int, b: Int, t: Float): Int {
        val k = t.coerceIn(0f, 1f)
        val inv = 1f - k
        return Color.rgb(
            (Color.red(a) * inv + Color.red(b) * k + 0.5f).toInt().coerceIn(0, 255),
            (Color.green(a) * inv + Color.green(b) * k + 0.5f).toInt().coerceIn(0, 255),
            (Color.blue(a) * inv + Color.blue(b) * k + 0.5f).toInt().coerceIn(0, 255)
        )
    }

    private fun updateGeminiQuickChipsVisibility() {
        val chips = geminiQuickChipsRow ?: return
        val imeActive = lastImeBottomPx > lastSysBottomInsetPx
        val desired = if (imeActive || geminiStreaming) View.GONE else View.VISIBLE
        if (chips.visibility != desired) {
            chips.visibility = desired
        }
    }

    /**
     * Pre-captures the clean game board and DOM context while `geminiCard` is still hidden (before
     * `card.visibility = View.VISIBLE`), and pre-encodes the JPEG Base64 off-thread on `Dispatchers.Default`.
     * When the user taps a quick-action chip or hits Send without touching the game board first, inference
     * launches in 0ms with zero `View.INVISIBLE` card blink.
     */
    private fun prewarmGeminiBoardSnapshot() {
        if (!::webView.isInitialized || webView.width <= 0 || webView.height <= 0) return
        val currentUrl = webView.url.orEmpty()
        val existing = prewarmedGeminiSnapshot
        val now = SystemClock.elapsedRealtime()
        if (existing != null &&
            existing.pageUrl == currentUrl &&
            existing.capturedAtMs >= lastWebViewBoardMutationAtMs &&
            (now - existing.capturedAtMs) in 0L..12_000L &&
            (existing.preEncodedJpegBase64 != null || existing.bitmap != null)
        ) {
            return
        }
        invalidatePrewarmedGeminiSnapshot()
        val snapSeq = prewarmSnapshotSeq
        val startedAt = SystemClock.elapsedRealtime()
        val useCloudApi = GeminiApiClient.isApiProfile(GamePrefs.effectiveAgenticModel(this)) ||
            GamePrefs.hasAgenticApiKey(this)
        val maxEdge = if (useCloudApi) 896 else 768

        var gotBitmap = false
        var gotContext = false
        var preBmp: Bitmap? = null
        var preCtx = ExtractedGameContext("", "")

        fun tryCommitPrewarm() {
            if (!gotBitmap || !gotContext) return
            if (snapSeq != prewarmSnapshotSeq || isFinishing || isDestroyed || lastWebViewBoardMutationAtMs > startedAt) {
                preBmp?.takeIf { !it.isRecycled }?.recycle()
                preBmp = null
                return
            }
            val bmpToEncode = preBmp
            val ctxToStore = preCtx
            if (useCloudApi && bmpToEncode != null) {
                geminiScope().launch {
                    val encoded = kotlinx.coroutines.withContext(Dispatchers.Default) {
                        runCatching {
                            if (!bmpToEncode.isRecycled) GeminiApiClient.encodePrimarySnapshotBase64(bmpToEncode) else null
                        }.getOrNull()
                    }
                    if (snapSeq != prewarmSnapshotSeq || isFinishing || isDestroyed || lastWebViewBoardMutationAtMs > startedAt) {
                        runCatching { if (!bmpToEncode.isRecycled) bmpToEncode.recycle() }
                        return@launch
                    }
                    prewarmedGeminiSnapshot = PrewarmedGeminiSnapshot(
                        preEncodedJpegBase64 = encoded,
                        bitmap = bmpToEncode,
                        context = ctxToStore,
                        capturedAtMs = startedAt,
                        pageUrl = currentUrl
                    )
                }
            } else {
                prewarmedGeminiSnapshot = PrewarmedGeminiSnapshot(
                    preEncodedJpegBase64 = null,
                    bitmap = bmpToEncode,
                    context = ctxToStore,
                    capturedAtMs = startedAt,
                    pageUrl = currentUrl
                )
            }
        }

        val pill = collapsedBarPill
        val wasPillVisible = pill?.visibility == View.VISIBLE
        if (wasPillVisible) pill?.visibility = View.INVISIBLE
        val restorePill = {
            if (!isFinishing && !isDestroyed && wasPillVisible && barCollapsed && pill?.visibility == View.INVISIBLE) {
                pill.visibility = View.VISIBLE
            }
        }
        val mainHandler = Handler(Looper.getMainLooper())
        val deliveredBmp = AtomicBoolean(false)
        fun deliverPreBmp(b: Bitmap?) {
            restorePill()
            if (deliveredBmp.compareAndSet(false, true)) {
                preBmp = b
                gotBitmap = true
                tryCommitPrewarm()
            } else {
                b?.takeIf { !it.isRecycled }?.recycle()
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val w = webView.width
            val h = webView.height
            val loc = IntArray(2)
            webView.getLocationInWindow(loc)
            val rect = Rect(loc[0], loc[1], loc[0] + w, loc[1] + h)
            val longest = maxOf(w, h)
            val targetW = if (longest > maxEdge) (w * maxEdge.toFloat() / longest).toInt().coerceAtLeast(1) else w
            val targetH = if (longest > maxEdge) (h * maxEdge.toFloat() / longest).toInt().coerceAtLeast(1) else h
            val bmp = runCatching { Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888) }.getOrNull()
            if (bmp == null || rect.width() <= 0 || rect.height() <= 0) {
                deliverPreBmp(fallbackDrawWebView(maxEdge))
            } else {
                try {
                    PixelCopy.request(window, rect, bmp, { result ->
                        if (result == PixelCopy.SUCCESS) {
                            deliverPreBmp(bmp)
                        } else {
                            bmp.takeIf { !it.isRecycled }?.recycle()
                            deliverPreBmp(fallbackDrawWebView(maxEdge))
                        }
                    }, mainHandler)
                } catch (_: Throwable) {
                    bmp.takeIf { !it.isRecycled }?.recycle()
                    deliverPreBmp(fallbackDrawWebView(maxEdge))
                }
            }
        } else {
            deliverPreBmp(fallbackDrawWebView(maxEdge))
        }

        extractGameContext { ctx ->
            preCtx = ctx
            gotContext = true
            tryCommitPrewarm()
        }
    }

    private fun toggleGeminiOverlay() {
        val card = geminiCard
        if (card != null && card.visibility == View.VISIBLE) {
            dismissGeminiOverlay()
            return
        }
        showGeminiOverlay()
    }

    private fun showGeminiOverlay() {
        if (geminiCard == null) {
            buildGeminiOverlayViews()
        }
        val card = geminiCard ?: return
        // Pre-warm TLS 1.3 keep-alive socket + pre-capture clean board BEFORE card becomes VISIBLE!
        if (GamePrefs.hasAgenticApiKey(this)) {
            val apiKey = GamePrefs.agenticApiKey(this)
            val profile = GamePrefs.effectiveAgenticModel(this)
            geminiScope().launch {
                GeminiApiClient.prewarmConnection(apiKey, profile)
            }
        }
        prewarmGeminiBoardSnapshot()

        card.animate().cancel()
        geminiCardOpen = true
        updateGeminiQuickChipsVisibility()
        card.visibility = View.VISIBLE
        cardAuroraDrawable?.playBurst(900L)
        cardLogoSparkle?.playBurst(900L)
        syncGeminiAnimators()
        card.alpha = 0f
        card.scaleX = 0.95f
        card.scaleY = 0.95f
        card.animate()
            .withLayer()
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(215)
            .setInterpolator(m3StandardInterpolator)
            .start()
        card.performHapticFeedback(android.view.HapticFeedbackConstants.CONTEXT_CLICK)
        card.post { clampGeminiCardBounds() }
        updateBackIntercept()
        refreshGeminiStatusInCard()
    }

    private fun dismissGeminiOverlay() {
        geminiCardOpen = false
        geminiRequestSeq += 1
        geminiJob?.cancel()
        geminiJob = null
        setGeminiStreamingState(false)
        hideGeminiKeyboard()
        val card = geminiCard ?: run {
            syncGeminiAnimators()
            updateBackIntercept()
            return
        }
        card.animate().cancel()
        card.animate()
            .withLayer()
            .alpha(0f)
            .scaleX(0.95f)
            .scaleY(0.95f)
            .setDuration(155)
            .setInterpolator(m3AccelerateInterpolator)
            .withEndAction {
                card.visibility = View.GONE
                card.scaleX = 1f
                card.scaleY = 1f
                syncGeminiAnimators()
                updateBackIntercept()
            }
            .start()
        updateBackIntercept()
    }

    private fun hideGeminiKeyboard() {
        geminiInputFocused = false
        val input = geminiInputView
        if (input != null && input.hasFocus()) {
            input.clearFocus()
        }
        runCatching {
            WindowCompat.getInsetsController(window, container).hide(WindowInsetsCompat.Type.ime())
        }
        runCatching {
            val imm = getSystemService(INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager
            val token = input?.windowToken ?: container.windowToken
            if (token != null) imm?.hideSoftInputFromWindow(token, 0)
        }
        if (lastImeBottomPx == 0) {
            imeOwnedByGemini = false
            setGeminiSoftInputAdjustNothing(false)
            setWebViewTouchFocusEnabled(true)
        } else if (::container.isInitialized) {
            container.postDelayed({
                if (!geminiInputFocused && geminiInputView?.hasFocus() != true) {
                    imeOwnedByGemini = false
                    setGeminiSoftInputAdjustNothing(false)
                    setWebViewTouchFocusEnabled(true)
                }
            }, 350L)
        }
    }

    /**
     * On Android 11+ (API 30+, including Pixel 11 Pro XL), `SOFT_INPUT_ADJUST_NOTHING` stops AOSP
     * `ViewRootImpl.scrollToRectOrFocus()` from panning the window (`mCurScrollY > 0`) on the first
     * frame of keyboard open while still delivering full `WindowInsetsCompat.Type.ime()` and 120Hz
     * `WindowInsetsAnimationCompat` progress frames. On API < 30, `ADJUST_NOTHING` would suppress
     * `Type.ime()`, so legacy devices rely on `container.requestChildRectangleOnScreen` returning false.
     */
    @Suppress("DEPRECATION")
    private fun setGeminiSoftInputAdjustNothing(adjustNothing: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setSoftInputMode(
                if (adjustNothing) WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
                else WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
            )
        }
    }

    /**
     * Prevents touch scrolling / panning / tapping on the visible game area from stealing focus away
     * from `geminiInputView` while the AI keyboard is open. Restored automatically as soon as the AI
     * keyboard closes so in-game `<input>` fields work normally.
     */
    private fun setWebViewTouchFocusEnabled(enabled: Boolean) {
        if (!::webView.isInitialized) return
        if (webView.isFocusable != enabled || webView.isFocusableInTouchMode != enabled) {
            webView.isFocusable = enabled
            webView.isFocusableInTouchMode = enabled
        }
    }

    private fun computeGeminiScrollMaxHeightPx(): Int {
        val baseMax = dp(188)
        if (!::container.isInitialized || container.height <= 0) return baseMax
        val imeActive = lastImeBottomPx > lastSysBottomInsetPx
        if (!imeActive) return baseMax
        val topBound = (topBarView?.takeIf { !barCollapsed && it.visibility == View.VISIBLE }?.bottom ?: lastTopInsetPx) + dp(6)
        val bottomGap = dp(10)
        val availAboveKeyboard = container.height - lastBottomInsetPx - bottomGap - topBound
        val chipsExtra = if (geminiQuickChipsRow?.visibility == View.VISIBLE) dp(38) else 0
        val chromeHeight = dp(134) + chipsExtra + (if (geminiDownloadBtn?.visibility == View.VISIBLE) dp(46) else 0)
        return (availAboveKeyboard - chromeHeight).coerceIn(dp(52), baseMax)
    }

    private fun clampGeminiCardBounds() {
        val card = geminiCard ?: return
        if (container.width <= 0 || container.height <= 0) return
        (card.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
            val targetWidth = minOf(
                (container.width - lastLeftInsetPx - lastRightInsetPx - dp(24)).coerceAtLeast(dp(220)),
                dp(380)
            )
            if (lp.width != targetWidth) {
                lp.width = targetWidth
                card.layoutParams = lp
            }
        }
        if (card.visibility != View.VISIBLE || card.width <= 0 || card.height <= 0) return
        val minLeft = (lastLeftInsetPx + dp(6)).toFloat()
        val maxRight = (container.width - lastRightInsetPx - dp(6)).toFloat()
        val minX = minLeft - card.left
        val maxX = maxRight - card.right

        val topBound = (topBarView?.takeIf { !barCollapsed && it.visibility == View.VISIBLE }?.bottom ?: lastTopInsetPx) + dp(6)
        val imeActive = lastImeBottomPx > lastSysBottomInsetPx
        val bottomGap = if (imeActive) dp(10) else dp(6)
        // Never allow bottomBound to extend below the soft keyboard top (`container.height - lastBottomInsetPx - bottomGap`).
        val bottomBound = container.height - lastBottomInsetPx - bottomGap
        val minY = topBound - card.top.toFloat()
        val maxY = bottomBound - card.bottom.toFloat()

        val desiredY = if (imeActive) minOf(geminiRestTransY, maxY) else geminiRestTransY
        val clampedX = card.translationX.coerceIn(minOf(minX, maxX), maxOf(minX, maxX))
        val clampedY = when {
            minY <= maxY -> desiredY.coerceIn(minY, maxY)
            imeActive -> maxY // Always keep prompt input + Send button visible above the soft keyboard
            else -> minY
        }
        if (lastImeBottomPx == 0) {
            geminiRestTransY = clampedY
        }
        if (card.translationX != clampedX) card.translationX = clampedX
        if (card.translationY != clampedY) card.translationY = clampedY
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun buildGeminiOverlayViews() {
        val initialEffective = GamePrefs.effectiveAgenticModel(this)
        if (GeminiApiClient.isApiProfile(initialEffective)) {
            geminiModelLabel = GeminiApiClient.displayNameForProfile(initialEffective)
        }
        val light = ThemePrefs.isLight(this)
        val amoled = !light && ThemePrefs.isAmoled(this)
        val basePageSurface = ThemePrefs.surfaceColor(this)
        val barContainer = barColors.getOrElse(0) { basePageSurface }
        val accentBg = accentColors[0]
        val accentFg = accentColors[1]

        // Match the app's exact active Light, Dark, or AMOLED (#000000 pitch black) theme palette
        // (including Dynamic Wallpaper, Gold, Ruby, and 11 OKLCH presets) while preserving Neural Expressive depth.
        val surfaceBg = when {
            amoled -> Color.BLACK
            light -> (blendOverlayRgb(basePageSurface, barContainer, 0.45f) and 0x00FFFFFF) or (0xF8 shl 24)
            else -> (blendOverlayRgb(basePageSurface, barContainer, 0.55f) and 0x00FFFFFF) or (0xF6 shl 24)
        }
        val subtleText = blendOverlayRgb(
            titleColor,
            if (amoled) Color.BLACK else basePageSurface,
            if (light) 0.42f else 0.35f
        )
        val pillFill = when {
            amoled -> 0xFF050508.toInt()
            light -> (blendOverlayRgb(barContainer, Color.BLACK, 0.06f) and 0x00FFFFFF) or (0x20 shl 24)
            else -> (blendOverlayRgb(barContainer, Color.WHITE, 0.12f) and 0x00FFFFFF) or (0x26 shl 24)
        }
        val pillStroke = if (amoled) {
            amoledOutlineColor(primaryWeight = 0.48f, whiteAlpha = 0.18f)
        } else {
            sheetStrokeColor(lightAlpha = 26, darkAlpha = 36)
        }
        val inputBg = when {
            amoled -> 0xFF040407.toInt()
            light -> (blendOverlayRgb(Color.WHITE, basePageSurface, 0.20f) and 0x00FFFFFF) or (0xEC shl 24)
            else -> (blendOverlayRgb(basePageSurface, Color.BLACK, 0.30f) and 0x00FFFFFF) or (0xDC shl 24)
        }
        val inputIdleStroke = if (amoled) {
            amoledOutlineColor(primaryWeight = 0.56f, whiteAlpha = 0.22f)
        } else {
            sheetStrokeColor(lightAlpha = 34, darkAlpha = 46)
        }
        val inputFocusStroke = (accentBg and 0x00FFFFFF) or ((if (light) 0xCC else 0xDE) shl 24)

        val auroraBg = GeminiAuroraDrawable(
            baseSurfaceColor = surfaceBg,
            cornerRadiusPx = dp(28).toFloat(),
            strokeWidthPx = dp(2).toFloat(),
            lightTheme = light,
            amoledTheme = amoled,
            accentColor = accentBg
        ).also { cardAuroraDrawable = it }

        val card = LinearLayout(this).apply {
            requestHighRefreshRate()
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(10), dp(18), dp(16))
            background = auroraBg
            elevation = dp(14).toFloat()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && !amoled) {
                outlineSpotShadowColor = (accentBg and 0x00FFFFFF) or ((if (light) 0x3A else 0x66) shl 24)
                outlineAmbientShadowColor = (accentBg and 0x00FFFFFF) or ((if (light) 0x22 else 0x3D) shl 24)
            }
            visibility = View.GONE
            isClickable = true
        }

        // Subtle Neural Expressive centered drag handle
        val handlePill = View(this).apply {
            background = GradientDrawable().apply {
                cornerRadius = dp(999).toFloat()
                setColor(
                    when {
                        amoled -> amoledOutlineColor(primaryWeight = 0.52f, whiteAlpha = 0.24f)
                        light -> (titleColor and 0x00FFFFFF) or (0x2E shl 24)
                        else -> 0x38FFFFFF
                    }
                )
            }
            layoutParams = LinearLayout.LayoutParams(dp(36), dp(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(10)
            }
        }
        card.addView(handlePill)

        // Clean header row: waving Gemini logo + short model name + subtle Copy & Clear pills
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(10))
        }
        val logo = ImageView(this).apply {
            setImageDrawable(GeminiSparkleDrawable(dp(22), lightTheme = light).also { cardLogoSparkle = it })
            layoutParams = LinearLayout.LayoutParams(dp(22), dp(22))
        }
        val title = TextView(this).apply {
            text = geminiModelLabel
            setTextColor(titleColor)
            textSize = 16f
            typeface = googleSansBold
            includeFontPadding = false
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(8)
            }
        }
        geminiTitleView = title

        val copyBtn = TextView(this).apply {
            text = "Copy"
            contentDescription = "Copy latest reply"
            setTextColor(subtleText)
            textSize = 11.5f
            typeface = googleSansBold
            includeFontPadding = false
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(5), dp(10), dp(5))
            background = GradientDrawable().apply {
                cornerRadius = dp(999).toFloat()
                setColor(pillFill)
                setStroke(maxOf(1, dp(1)), pillStroke)
            }
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(6)
            }
            visibility = if (geminiHistory.isNotEmpty()) View.VISIBLE else View.GONE
            setOnClickListener { btn ->
                val latest = geminiHistory.lastOrNull()?.assistant?.trim().orEmpty()
                if (latest.isEmpty()) return@setOnClickListener
                btn.performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP)
                ignoreAiClipboardCopyUntilMs = SystemClock.elapsedRealtime() + 1_200L
                runCatching {
                    clipboardManager?.setPrimaryClip(android.content.ClipData.newPlainText("Dailies AI", latest))
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        clipboardManager?.primaryClipDescription?.timestamp?.let { lastClipStampChecked = it }
                    }
                }
                val tv = btn as TextView
                tv.text = "Copied"
                tv.postDelayed({
                    if (!isFinishing && !isDestroyed && tv === geminiCopyBtn) {
                        tv.text = "Copy"
                    }
                }, 1_200L)
            }
        }
        geminiCopyBtn = copyBtn

        val clearBtn = TextView(this).apply {
            text = "Clear"
            contentDescription = "Clear conversation"
            setTextColor(subtleText)
            textSize = 11.5f
            typeface = googleSansBold
            includeFontPadding = false
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(5), dp(10), dp(5))
            background = GradientDrawable().apply {
                cornerRadius = dp(999).toFloat()
                setColor(pillFill)
                setStroke(maxOf(1, dp(1)), pillStroke)
            }
            visibility = if (geminiHistory.isNotEmpty()) View.VISIBLE else View.GONE
            setOnClickListener {
                it.performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP)
                clearGeminiConversation()
            }
        }
        geminiClearBtn = clearBtn
        header.addView(logo)
        header.addView(title)
        header.addView(copyBtn)
        header.addView(clearBtn)

        // Freely draggable anywhere on screen (both X and Y) with touchSlop gating so taps/1px jitter never jump.
        val touchSlop = android.view.ViewConfiguration.get(this).scaledTouchSlop
        var dragStartRawX = 0f
        var dragStartRawY = 0f
        var dragStartTransX = 0f
        var dragStartTransY = 0f
        var draggingCard = false
        val dragListener = View.OnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    dragStartRawX = ev.rawX
                    dragStartRawY = ev.rawY
                    dragStartTransX = card.translationX
                    dragStartTransY = card.translationY
                    draggingCard = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = ev.rawX - dragStartRawX
                    val dy = ev.rawY - dragStartRawY
                    if (!draggingCard) {
                        if (dx * dx + dy * dy < touchSlop * touchSlop) {
                            return@OnTouchListener true
                        }
                        draggingCard = true
                        dragStartRawX = ev.rawX
                        dragStartRawY = ev.rawY
                        dragStartTransX = card.translationX
                        dragStartTransY = card.translationY
                        return@OnTouchListener true
                    }
                    val minLeft = (lastLeftInsetPx + dp(6)).toFloat()
                    val maxRight = (container.width - lastRightInsetPx - dp(6)).toFloat()
                    val minX = minLeft - card.left
                    val maxX = maxRight - card.right

                    val topBound = (topBarView?.takeIf { !barCollapsed && it.visibility == View.VISIBLE }?.bottom ?: lastTopInsetPx) + dp(6)
                    val imeActive = lastImeBottomPx > lastSysBottomInsetPx
                    val bottomGap = if (imeActive) dp(10) else dp(6)
                    val bottomBound = container.height - lastBottomInsetPx - bottomGap
                    val minY = topBound - card.top.toFloat()
                    val maxY = bottomBound - card.bottom.toFloat()

                    val nextX = (dragStartTransX + (ev.rawX - dragStartRawX)).coerceIn(minOf(minX, maxX), maxOf(minX, maxX))
                    val rawNextY = dragStartTransY + (ev.rawY - dragStartRawY)
                    val nextY = when {
                        minY <= maxY -> rawNextY.coerceIn(minY, maxY)
                        imeActive -> maxY
                        else -> minY
                    }
                    card.translationX = nextX
                    card.translationY = nextY
                    if (lastImeBottomPx == 0) {
                        geminiRestTransY = nextY
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    draggingCard = false
                    true
                }
                else -> false
            }
        }
        header.setOnTouchListener(dragListener)
        handlePill.setOnTouchListener(dragListener)
        card.setOnTouchListener(dragListener)
        card.addView(header)

        // Scrollable streaming response area (selectable when idle for easy word/answer copying)
        val outView = TextView(this).apply {
            text = ""
            setTextColor(titleColor)
            textSize = 14f
            setLineSpacing(dp(3).toFloat(), 1f)
            setPadding(dp(2), dp(2), dp(2), dp(8))
            setTextIsSelectable(!geminiStreaming)
        }
        geminiOutputView = outView
        val scroll = object : ScrollView(this) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val maxH = computeGeminiScrollMaxHeightPx()
                val constrained = MeasureSpec.makeMeasureSpec(maxH, MeasureSpec.AT_MOST)
                super.onMeasure(widthMeasureSpec, constrained)
            }
        }.apply {
            isVerticalScrollBarEnabled = true
            visibility = View.GONE
            addView(outView, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(8)
            }
        }
        geminiScrollView = scroll
        card.addView(scroll)

        // Optional Download button (shown only if AICore says DOWNLOADABLE)
        val dlBtn = TextView(this).apply {
            text = "Download on-device model"
            setTextColor(accentFg)
            textSize = 12.5f
            typeface = googleSansBold
            includeFontPadding = false
            gravity = Gravity.CENTER
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = GradientDrawable().apply {
                cornerRadius = dp(999).toFloat()
                setColor(accentBg)
            }
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(8)
            }
            setOnClickListener { startGeminiDownloadInCard() }
        }
        geminiDownloadBtn = dlBtn
        card.addView(dlBtn)

        // 1-tap Neural Expressive quick-action chips (zero keyboard round-trip; auto-hidden when keyboard is up)
        val quickActions = listOf(
            "💡 Hint" to "Give me a small spoiler-free hint",
            "🎯 Best move" to "What is the best next move or answer?",
            "🧩 Explain" to "Explain the key clue or pattern here",
            "✨ Solve" to "What is the exact answer?"
        )
        val chipsInner = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        quickActions.forEachIndexed { idx, (chipLabel, chipPrompt) ->
            val chip = TextView(this).apply {
                text = chipLabel
                setTextColor(titleColor)
                textSize = 12f
                typeface = googleSansBold
                includeFontPadding = false
                gravity = Gravity.CENTER
                setPadding(dp(11), dp(6), dp(11), dp(6))
                background = GradientDrawable().apply {
                    cornerRadius = dp(999).toFloat()
                    setColor(pillFill)
                    setStroke(maxOf(1, dp(1)), pillStroke)
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    if (idx < quickActions.lastIndex) marginEnd = dp(6)
                }
                setOnClickListener {
                    if (geminiStreaming) return@setOnClickListener
                    it.performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP)
                    hideGeminiKeyboard()
                    runGeminiScreenPrompt(chipPrompt)
                }
            }
            chipsInner.addView(chip)
        }
        val quickChipsScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(chipsInner, ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(8)
            }
            visibility = if (lastImeBottomPx > lastSysBottomInsetPx || geminiStreaming) View.GONE else View.VISIBLE
        }
        geminiQuickChipsRow = quickChipsScroll
        card.addView(quickChipsScroll)

        // Clean Neural Expressive prompt box (up to 3 lines) with accent focus stroke & circular Send / Stop button
        val inputRowDrawable = GradientDrawable().apply {
            cornerRadius = dp(24).toFloat()
            setColor(inputBg)
            setStroke(maxOf(1, dp(1)), inputIdleStroke)
        }
        geminiInputRowBg = inputRowDrawable
        val inputRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
            setPadding(dp(15), dp(5), dp(5), dp(5))
            background = inputRowDrawable
        }
        val input = EditText(this).apply {
            hint = "Ask $geminiModelLabel..."
            setHintTextColor(subtleText)
            setTextColor(titleColor)
            textSize = 14f
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or
                android.text.InputType.TYPE_TEXT_FLAG_AUTO_CORRECT
            maxLines = 3
            setHorizontallyScrolling(false)
            background = null
            imeOptions = EditorInfo.IME_ACTION_SEND or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            setPadding(dp(2), dp(8), dp(8), dp(8))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnFocusChangeListener { _, hasFocus ->
                geminiInputFocused = hasFocus
                geminiInputRowBg?.setStroke(
                    maxOf(1, dp(if (hasFocus) 2 else 1)),
                    if (hasFocus) inputFocusStroke else inputIdleStroke
                )
                if (hasFocus) {
                    imeOwnedByGemini = true
                    setGeminiSoftInputAdjustNothing(true)
                    if (lastImeBottomPx > 0) setWebViewTouchFocusEnabled(false)
                }
                ViewCompat.requestApplyInsets(container)
            }
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEND) {
                    submitCustomGeminiPrompt()
                    true
                } else false
            }
        }
        geminiInputView = input
        val sendBtn = TextView(this).apply {
            text = "↑"
            contentDescription = "Send"
            setTextColor(accentFg)
            textSize = 16f
            typeface = googleSansBold
            includeFontPadding = false
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(accentBg)
            }
            layoutParams = LinearLayout.LayoutParams(dp(36), dp(36))
            setOnClickListener {
                it.performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP)
                if (geminiStreaming) {
                    stopGeminiStreaming()
                } else {
                    submitCustomGeminiPrompt()
                }
            }
        }
        geminiSendBtn = sendBtn
        inputRow.addView(input)
        inputRow.addView(sendBtn)
        inputRow.addOnLayoutChangeListener { row, _, _, _, _, _, _, _, _ ->
            val hit = Rect()
            sendBtn.getHitRect(hit)
            val extraX = ((dp(48) - hit.width()).coerceAtLeast(0) + 1) / 2
            val extraY = ((dp(48) - hit.height()).coerceAtLeast(0) + 1) / 2
            hit.inset(-extraX, -extraY)
            row.touchDelegate = android.view.TouchDelegate(hit, sendBtn)
        }
        card.addView(inputRow)
        card.viewTreeObserver.addOnPreDrawListener {
            if (card.visibility == View.VISIBLE && card.width > 0 && card.height > 0) clampGeminiCardBounds()
            true
        }
        card.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            card.post { clampGeminiCardBounds() }
        }

        val availWidth = (container.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels) -
            lastLeftInsetPx - lastRightInsetPx - dp(24)
        val cardWidth = minOf(availWidth.coerceAtLeast(dp(220)), dp(380))
        container.addView(
            card,
            FrameLayout.LayoutParams(cardWidth, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
                leftMargin = dp(12) + lastLeftInsetPx
                rightMargin = dp(12) + lastRightInsetPx
                bottomMargin = dp(20) + lastSysBottomInsetPx
            }
        )
        geminiCard = card
    }

    private fun clearGeminiConversation() {
        val prevTop = geminiCard?.let { it.top + it.translationY }
        geminiRequestSeq += 1
        geminiJob?.cancel()
        geminiJob = null
        setGeminiStreamingState(false)
        geminiHistory.clear()
        cachedHistorySpanned = null
        setGeminiOutputText("")
        val card = geminiCard
        if (card != null && prevTop != null) {
            card.post {
                val delta = prevTop - (card.top + card.translationY)
                card.translationY += delta
                clampGeminiCardBounds()
            }
        }
    }

    private fun ensureGeminiHelper(): GeminiNanoHelper {
        val profile = GamePrefs.agenticModel(this)
        return geminiHelper?.also { it.setProfile(profile) }
            ?: GeminiNanoHelper(profile).also { geminiHelper = it }
    }

    private fun setGeminiStreamingState(active: Boolean) {
        geminiStreaming = active
        if (!active) {
            liveStreamingUserPrompt = null
            liveStreamingAssistantText = null
            liveStreamingModelLabel = null
        }
        geminiOutputView?.let { out ->
            val wantSelectable = !active
            if (out.isTextSelectable != wantSelectable) {
                out.setTextIsSelectable(wantSelectable)
            }
        }
        updateGeminiQuickChipsVisibility()
        geminiSendBtn?.apply {
            text = if (active) "■" else "↑"
            textSize = if (active) 12.5f else 16f
            contentDescription = if (active) "Stop" else "Send"
        }
    }

    private fun stopGeminiStreaming() {
        geminiRequestSeq += 1
        geminiJob?.cancel()
        geminiJob = null
        setGeminiStreamingState(false)
        renderGeminiTranscript()
    }

    /**
     * Appends [raw] onto [ssb] while rendering lightweight fenced ```` ```code``` ```` blocks,
     * `#` headings, bullet lists, `` `code` ``, `**bold**`, and `*italic*` spans cleanly
     * (preserving literal characters if an opening delimiter is still unclosed mid-stream).
     */
    private fun appendGeminiMarkdown(ssb: android.text.SpannableStringBuilder, raw: String, codeBgColor: Int) {
        var i = 0
        val n = raw.length
        var atLineStart = true
        while (i < n) {
            val c = raw[i]
            if (c == '\n') {
                ssb.append('\n')
                atLineStart = true
                i++
                continue
            }
            if (atLineStart) {
                if (c == ' ' || c == '\t') {
                    ssb.append(c)
                    i++
                    continue
                }
                // Fenced ```code``` block
                if (c == '`' && i + 2 < n && raw[i + 1] == '`' && raw[i + 2] == '`') {
                    var contentStart = i + 3
                    val firstNl = raw.indexOf('\n', contentStart)
                    val fenceEnd = raw.indexOf("```", if (firstNl >= 0) firstNl + 1 else contentStart)
                    if (fenceEnd > contentStart) {
                        if (firstNl in contentStart until fenceEnd) {
                            contentStart = firstNl + 1
                        }
                        val trimmedEnd = if (fenceEnd > contentStart && raw[fenceEnd - 1] == '\n') fenceEnd - 1 else fenceEnd
                        val spanStart = ssb.length
                        ssb.append(raw, contentStart, trimmedEnd)
                        val spanEnd = ssb.length
                        if (spanEnd > spanStart) {
                            ssb.setSpan(
                                android.text.style.TypefaceSpan("monospace"),
                                spanStart,
                                spanEnd,
                                android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                            )
                            ssb.setSpan(
                                android.text.style.BackgroundColorSpan(codeBgColor),
                                spanStart,
                                spanEnd,
                                android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                            )
                        }
                        i = fenceEnd + 3
                        atLineStart = false
                        continue
                    }
                }
                // Markdown heading (# / ## / ###)
                if (c == '#') {
                    var hashes = 0
                    while (i + hashes < n && hashes < 4 && raw[i + hashes] == '#') hashes++
                    if (hashes in 1..3 && i + hashes < n && raw[i + hashes] == ' ') {
                        val lineEnd = raw.indexOf('\n', i + hashes + 1).let { if (it < 0) n else it }
                        val spanStart = ssb.length
                        appendGeminiMarkdown(ssb, raw.substring(i + hashes + 1, lineEnd), codeBgColor)
                        val spanEnd = ssb.length
                        if (spanEnd > spanStart) {
                            ssb.setSpan(
                                android.text.style.StyleSpan(Typeface.BOLD),
                                spanStart,
                                spanEnd,
                                android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                            )
                        }
                        i = lineEnd
                        atLineStart = false
                        continue
                    }
                }
                if ((c == '-' || c == '*') && i + 1 < n && raw[i + 1] == ' ') {
                    ssb.append("• ")
                    atLineStart = false
                    i += 2
                    continue
                }
                atLineStart = false
            }
            if (c == '`') {
                val end = raw.indexOf('`', i + 1)
                val nl = raw.indexOf('\n', i + 1)
                if (end > i + 1 && (nl < 0 || end < nl)) {
                    val spanStart = ssb.length
                    ssb.append(raw, i + 1, end)
                    val spanEnd = ssb.length
                    ssb.setSpan(
                        android.text.style.TypefaceSpan("monospace"),
                        spanStart,
                        spanEnd,
                        android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                    ssb.setSpan(
                        android.text.style.BackgroundColorSpan(codeBgColor),
                        spanStart,
                        spanEnd,
                        android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                    i = end + 1
                    continue
                }
            }
            if (c == '*' && i + 1 < n && raw[i + 1] == '*') {
                val end = raw.indexOf("**", i + 2)
                if (end > i + 2) {
                    val spanStart = ssb.length
                    appendGeminiMarkdown(ssb, raw.substring(i + 2, end), codeBgColor)
                    val spanEnd = ssb.length
                    if (spanEnd > spanStart) {
                        ssb.setSpan(
                            android.text.style.StyleSpan(Typeface.BOLD),
                            spanStart,
                            spanEnd,
                            android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                        )
                    }
                    i = end + 2
                    continue
                }
            }
            if (c == '*' && i + 1 < n && raw[i + 1] != '*' && raw[i + 1] != ' ') {
                val nl = raw.indexOf('\n', i + 1)
                val searchLimit = if (nl < 0) n else nl
                var end = i + 1
                var found = -1
                while (end < searchLimit) {
                    if (raw[end] == '*' && raw[end - 1] != ' ' && (end + 1 >= n || raw[end + 1] != '*')) {
                        found = end
                        break
                    }
                    end++
                }
                if (found > i + 1) {
                    val spanStart = ssb.length
                    appendGeminiMarkdown(ssb, raw.substring(i + 1, found), codeBgColor)
                    val spanEnd = ssb.length
                    if (spanEnd > spanStart) {
                        ssb.setSpan(
                            android.text.style.StyleSpan(Typeface.ITALIC),
                            spanStart,
                            spanEnd,
                            android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                        )
                    }
                    i = found + 1
                    continue
                }
            }
            ssb.append(c)
            i++
        }
    }

    private fun formatGeminiMarkdown(text: String): CharSequence {
        if ('*' !in text && '`' !in text && '-' !in text && '#' !in text) return text
        val codeBg = if (ThemePrefs.isLight(this)) 0x16000000 else 0x24FFFFFF
        return android.text.SpannableStringBuilder().also { appendGeminiMarkdown(it, text, codeBg) }
    }

    private fun scrollGeminiToBottom(sv: ScrollView?) {
        sv ?: return
        sv.post {
            if (isFinishing || isDestroyed) return@post
            val child = sv.getChildAt(0) ?: return@post
            val target = (child.bottom + sv.paddingBottom - sv.height).coerceAtLeast(0)
            if (sv.scrollY != target) {
                sv.scrollTo(0, target)
            }
        }
    }

    private fun updateClearButtonVisibility() {
        val hasTurns = geminiHistory.isNotEmpty()
        val vis = if (hasTurns) View.VISIBLE else View.GONE
        geminiClearBtn?.visibility = vis
        geminiCopyBtn?.let { btn ->
            btn.visibility = vis
            if (!hasTurns) btn.text = "Copy"
        }
    }

    private fun setGeminiOutputText(text: String) {
        updateClearButtonVisibility()
        if (text.isBlank() && geminiHistory.isEmpty()) {
            geminiOutputView?.text = ""
            geminiScrollView?.visibility = View.GONE
            return
        }
        if (geminiHistory.isEmpty()) {
            geminiOutputView?.text = formatGeminiMarkdown(text)
            geminiScrollView?.visibility = if (text.isBlank()) View.GONE else View.VISIBLE
        } else {
            renderGeminiTranscript(liveUserPrompt = null, liveAssistantText = text.takeIf { it.isNotBlank() })
        }
    }

    private fun setActiveGeminiModelLabel(label: String) {
        val clean = label.trim().ifEmpty { GeminiApiClient.HELIUM_SPEC.displayName }
        geminiModelLabel = clean
        geminiTitleView?.text = clean
        geminiInputView?.hint = "Ask $clean..."
    }

    private fun renderGeminiTranscript(
        liveUserPrompt: String? = null,
        liveAssistantText: String? = null,
        liveModelLabel: String? = null
    ) {
        val out = geminiOutputView ?: return
        val scroll = geminiScrollView ?: return
        updateClearButtonVisibility()
        if (geminiHistory.isEmpty() && liveAssistantText.isNullOrBlank()) {
            out.text = ""
            scroll.visibility = View.GONE
            return
        }
        // Single-turn look stays clean and unprefixed (card title shows exact model used);
        // multi-turn follow-ups render a crisp thread with each turn's exact model label.
        if (geminiHistory.isEmpty() && liveUserPrompt != null) {
            out.text = formatGeminiMarkdown(liveAssistantText.orEmpty())
            scroll.visibility = View.VISIBLE
            return
        }
        val light = ThemePrefs.isLight(this)
        val amoled = !light && ThemePrefs.isAmoled(this)
        val baseSurface = if (amoled) Color.BLACK else ThemePrefs.surfaceColor(this)
        val mutedColor = blendOverlayRgb(titleColor, baseSurface, if (light) 0.42f else 0.36f)
        val modelBadgeColor = if (light) {
            blendOverlayRgb(accentColors[0], 0xFF1E1B4B.toInt(), 0.18f)
        } else {
            blendOverlayRgb(accentColors[0], Color.WHITE, 0.28f)
        }
        val codeBg = if (light) 0x16000000 else 0x24FFFFFF

        fun appendPromptHeader(target: android.text.SpannableStringBuilder, promptText: String) {
            if (target.isNotEmpty()) target.append("\n\n")
            val start = target.length
            target.append("You: ").append(promptText)
            target.setSpan(
                android.text.style.StyleSpan(Typeface.BOLD),
                start,
                start + 4,
                android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            target.setSpan(
                android.text.style.ForegroundColorSpan(mutedColor),
                start,
                target.length,
                android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            target.append("\n")
        }
        fun appendModelHeader(target: android.text.SpannableStringBuilder, label: String) {
            val clean = label.trim()
            if (clean.isEmpty()) return
            val start = target.length
            target.append(clean).append(": ")
            target.setSpan(
                android.text.style.StyleSpan(Typeface.BOLD),
                start,
                target.length,
                android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            target.setSpan(
                android.text.style.ForegroundColorSpan(modelBadgeColor),
                start,
                target.length,
                android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        }

        val historyPrefix = if (geminiHistory.isEmpty()) {
            null
        } else {
            cachedHistorySpanned ?: android.text.SpannableStringBuilder().also { built ->
                for (turn in geminiHistory) {
                    appendPromptHeader(built, turn.user)
                    val turnModel = turn.modelLabel?.takeIf { it.isNotBlank() }
                        ?: turn.modelId?.takeIf { it.isNotBlank() }?.let { GeminiNanoHelper.formatModelName(it) }
                        ?: geminiModelLabel
                    appendModelHeader(built, turnModel)
                    appendGeminiMarkdown(built, turn.assistant, codeBg)
                }
                cachedHistorySpanned = built
            }
        }

        if (liveUserPrompt.isNullOrBlank() && liveAssistantText.isNullOrBlank() && historyPrefix != null) {
            out.text = historyPrefix
            scroll.visibility = if (historyPrefix.isEmpty()) View.GONE else View.VISIBLE
            return
        }

        val ssb = if (historyPrefix != null) {
            android.text.SpannableStringBuilder(historyPrefix)
        } else {
            android.text.SpannableStringBuilder()
        }
        if (!liveUserPrompt.isNullOrBlank()) {
            appendPromptHeader(ssb, liveUserPrompt)
            appendModelHeader(ssb, liveModelLabel?.takeIf { it.isNotBlank() } ?: geminiModelLabel)
            appendGeminiMarkdown(ssb, liveAssistantText.orEmpty(), codeBg)
        } else if (!liveAssistantText.isNullOrBlank()) {
            if (ssb.isNotEmpty()) ssb.append("\n\n")
            appendGeminiMarkdown(ssb, liveAssistantText, codeBg)
        }
        out.text = ssb
        scroll.visibility = if (ssb.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun recordGeminiTurn(
        userPrompt: String,
        assistantReply: String,
        thoughtSignature: String? = null,
        modelId: String? = null,
        modelLabel: String? = geminiModelLabel
    ) {
        val u = userPrompt.trim()
        val a = assistantReply.trim()
        if (u.isEmpty() || a.isEmpty()) return
        while (geminiHistory.size >= 6) {
            geminiHistory.removeFirst()
        }
        val resolvedLabel = modelLabel?.trim()?.takeIf { it.isNotEmpty() }
            ?: modelId?.trim()?.takeIf { it.isNotEmpty() }?.let { GeminiNanoHelper.formatModelName(it) }
            ?: geminiModelLabel
        geminiHistory.addLast(
            GeminiNanoHelper.ChatTurn(
                user = u,
                assistant = a,
                thoughtSignature = thoughtSignature,
                modelId = modelId,
                modelLabel = resolvedLabel
            )
        )
        cachedHistorySpanned = null
        updateClearButtonVisibility()
    }

    private fun buildGameMetaSummary(scrapedMeta: String): String {
        val parts = ArrayList<String>(3)
        if (gameCategory.isNotBlank() && !gameCategory.equals("Custom Daily", ignoreCase = true)) {
            parts.add("Category: ${gameCategory.trim()}")
        }
        if (gameMaxTries.isNotBlank() && !gameMaxTries.equals("Daily Puzzle", ignoreCase = true)) {
            parts.add("Goal / format: ${gameMaxTries.trim()}")
        }
        val rules = gameDesc.trim().ifEmpty { scrapedMeta.trim() }
        if (rules.isNotEmpty()) {
            parts.add("Rules: $rules")
        }
        return parts.joinToString(" · ")
    }

    private fun submitCustomGeminiPrompt() {
        val q = geminiInputView?.text?.toString()?.trim().orEmpty()
        if (q.isEmpty()) return
        geminiInputView?.setText("")
        hideGeminiKeyboard()
        runGeminiScreenPrompt(q)
    }

    private fun refreshGeminiStatusInCard() {
        val effective = GamePrefs.effectiveAgenticModel(this)
        val profileChanged = effective != lastConfiguredGeminiProfile
        lastConfiguredGeminiProfile = effective
        val preservedTurnLabel = if (!profileChanged) {
            geminiHistory.lastOrNull()?.modelLabel?.takeIf { it.isNotBlank() }
        } else {
            null
        }
        if (GeminiApiClient.isApiProfile(effective)) {
            val configuredName = GeminiApiClient.displayNameForProfile(effective)
            setActiveGeminiModelLabel(preservedTurnLabel ?: configuredName)
            geminiDownloadBtn?.visibility = View.GONE
            if (!GamePrefs.hasAgenticApiKey(this)) {
                setGeminiOutputText("Add your Google AI Studio API key in Settings → Game Enhancements → Agentic Assistance.")
            } else if (geminiHistory.isNotEmpty()) {
                renderGeminiTranscript()
            }
            return
        }
        val hasFallbackKey = GamePrefs.hasAgenticApiKey(this)
        val fbDisplayName = GeminiApiClient.HELIUM_SPEC.displayName
        geminiScope().launch {
            val helper = ensureGeminiHelper()
            val info = helper.checkStatusCached()
            val onDeviceName = GeminiNanoHelper.formatModelName(info.modelName)
            when (info.availability) {
                GeminiNanoHelper.Availability.AVAILABLE -> {
                    setActiveGeminiModelLabel(preservedTurnLabel ?: onDeviceName)
                    geminiDownloadBtn?.visibility = View.GONE
                    if (geminiHistory.isNotEmpty()) renderGeminiTranscript()
                }
                GeminiNanoHelper.Availability.DOWNLOADABLE -> {
                    if (hasFallbackKey) {
                        setActiveGeminiModelLabel(preservedTurnLabel ?: fbDisplayName)
                        geminiDownloadBtn?.visibility = View.VISIBLE
                        if (geminiHistory.isNotEmpty()) renderGeminiTranscript()
                    } else {
                        setActiveGeminiModelLabel(onDeviceName)
                        geminiDownloadBtn?.visibility = View.VISIBLE
                        setGeminiOutputText("An on-device model is ready to download via Android AICore.")
                    }
                }
                GeminiNanoHelper.Availability.DOWNLOADING -> {
                    if (hasFallbackKey) {
                        setActiveGeminiModelLabel(preservedTurnLabel ?: fbDisplayName)
                        geminiDownloadBtn?.visibility = View.GONE
                        if (geminiHistory.isNotEmpty()) renderGeminiTranscript()
                    } else {
                        setActiveGeminiModelLabel(onDeviceName)
                        geminiDownloadBtn?.visibility = View.GONE
                        setGeminiOutputText("Android AICore is downloading the on-device model. Try again in a moment.")
                    }
                }
                GeminiNanoHelper.Availability.UNAVAILABLE -> {
                    if (hasFallbackKey) {
                        setActiveGeminiModelLabel(preservedTurnLabel ?: fbDisplayName)
                        geminiDownloadBtn?.visibility = View.GONE
                        if (geminiHistory.isNotEmpty()) renderGeminiTranscript()
                    } else {
                        setActiveGeminiModelLabel(onDeviceName)
                        geminiDownloadBtn?.visibility = View.GONE
                        setGeminiOutputText("No supported on-device model is available for the selected profile (check Settings → Game Enhancements → Agentic Assistance).")
                    }
                }
            }
        }
    }

    private fun startGeminiDownloadInCard() {
        geminiDownloadBtn?.isEnabled = false
        setGeminiOutputText("Starting on-device model download via AICore...")
        geminiScope().launch {
            val helper = ensureGeminiHelper()
            try {
                helper.downloadModel().collect { upd ->
                    when (upd) {
                        is GeminiNanoHelper.DownloadUpdate.Started -> {
                            setGeminiOutputText("Downloading on-device model via AICore...")
                        }
                        is GeminiNanoHelper.DownloadUpdate.Progress -> {
                            val mb = upd.bytesDownloaded / (1024L * 1024L)
                            setGeminiOutputText("Downloading on-device model (${mb} MB)...")
                        }
                        is GeminiNanoHelper.DownloadUpdate.Completed -> {
                            geminiDownloadBtn?.visibility = View.GONE
                            geminiDownloadBtn?.isEnabled = true
                            refreshGeminiStatusInCard()
                            setGeminiOutputText("")
                        }
                        is GeminiNanoHelper.DownloadUpdate.Failed -> {
                            geminiDownloadBtn?.isEnabled = true
                            setGeminiOutputText("Download failed: ${upd.message}")
                        }
                    }
                }
            } catch (e: Throwable) {
                geminiDownloadBtn?.isEnabled = true
                setGeminiOutputText("Could not download model: ${e.message ?: "Unknown error"}")
            }
        }
    }

    private data class ExtractedGameContext(
        val boardText: String,
        val metaDesc: String
    )

    private fun restoreDraftPromptOnError(prompt: String) {
        val input = geminiInputView ?: return
        if (input.text.isNullOrBlank() && prompt.isNotBlank()) {
            input.setText(prompt)
            input.setSelection(prompt.length)
        }
    }

    private fun runGeminiScreenPrompt(userPrompt: String) {
        if (!::webView.isInitialized) return
        val seq = ++geminiRequestSeq
        val targetGameName = gameName
        val priorTurns = geminiHistory.toList()
        geminiJob?.cancel()
        setGeminiStreamingState(true)

        var snapshotDone = false
        var contextDone = false
        var inferenceStarted = false
        var capturedBitmap: Bitmap? = null
        var preEncodedBase64: String? = null
        var extractedCtx = ExtractedGameContext("", "")

        fun tryStartInference() {
            if (!snapshotDone || !contextDone || inferenceStarted) return
            inferenceStarted = true
            val bitmap = capturedBitmap
            capturedBitmap = null
            val activePreEncodedBase64 = preEncodedBase64
            if (seq != geminiRequestSeq || isFinishing || isDestroyed) {
                bitmap?.takeIf { !it.isRecycled }?.recycle()
                if (seq == geminiRequestSeq) setGeminiStreamingState(false)
                return
            }
            val pageText = extractedCtx.boardText
            val gameMeta = buildGameMetaSummary(extractedCtx.metaDesc)

            var lastRenderAt = 0L
            var pendingRenderRunnable: Runnable? = null
            var liveStreamFinished = false
            fun cancelPendingLiveRender() {
                pendingRenderRunnable?.let { container.removeCallbacks(it) }
                pendingRenderRunnable = null
            }
            fun updateLiveReply(text: String, scrollDown: Boolean = true, liveLabel: String? = null, immediate: Boolean = false) {
                if (liveStreamFinished) return
                val resolvedLabel = liveLabel ?: geminiModelLabel
                liveStreamingUserPrompt = userPrompt
                liveStreamingAssistantText = text
                liveStreamingModelLabel = resolvedLabel
                val doRender = Runnable {
                    pendingRenderRunnable = null
                    if (liveStreamFinished || seq != geminiRequestSeq || isFinishing || isDestroyed) return@Runnable
                    lastRenderAt = SystemClock.elapsedRealtime()
                    val sv = geminiScrollView
                    val child = sv?.getChildAt(0)
                    val nearBottom = sv == null || child == null ||
                        (child.bottom - (sv.height + sv.scrollY)) <= dp(48)
                    renderGeminiTranscript(
                        liveUserPrompt = userPrompt,
                        liveAssistantText = text,
                        liveModelLabel = resolvedLabel
                    )
                    if (scrollDown && nearBottom) {
                        scrollGeminiToBottom(sv)
                    }
                }
                val nowMs = SystemClock.elapsedRealtime()
                val elapsed = nowMs - lastRenderAt
                if (immediate || lastRenderAt == 0L || elapsed >= 32L || text == "Thinking...") {
                    cancelPendingLiveRender()
                    doRender.run()
                } else {
                    cancelPendingLiveRender()
                    pendingRenderRunnable = doRender
                    container.postDelayed(doRender, 32L - elapsed)
                }
            }

            val job = geminiScope().launch {
                try {
                    val profile = GamePrefs.effectiveAgenticModel(this@GameActivity)
                    lastConfiguredGeminiProfile = profile
                    val isApi = GeminiApiClient.isApiProfile(profile)
                    if (isApi) {
                        var activeDisplayName = GeminiApiClient.displayNameForProfile(profile)
                        var latestModelId: String? = GeminiApiClient.specForProfile(profile)?.modelId
                        setActiveGeminiModelLabel(activeDisplayName)
                        val apiKey = GamePrefs.agenticApiKey(this@GameActivity)
                        if (apiKey.isEmpty()) {
                            restoreDraftPromptOnError(userPrompt)
                            updateLiveReply("Add your Google AI Studio API key in Settings → Game Enhancements → Agentic Assistance.", immediate = true)
                            return@launch
                        }
                        updateLiveReply("Thinking...", liveLabel = activeDisplayName, immediate = true)
                        val sb = StringBuilder()
                        var latestSig: String? = null
                        try {
                            GeminiApiClient.streamHint(
                                apiKey = apiKey,
                                profileId = profile,
                                bitmap = bitmap,
                                pageText = pageText,
                                gameName = targetGameName,
                                userRequest = userPrompt,
                                gameMeta = gameMeta,
                                history = priorTurns,
                                onFallback = { fb ->
                                    val prevName = activeDisplayName
                                    activeDisplayName = fb.displayName
                                    latestModelId = fb.modelId
                                    runOnUiThread {
                                        if (seq != geminiRequestSeq || isFinishing || isDestroyed) return@runOnUiThread
                                        setActiveGeminiModelLabel(fb.displayName)
                                        updateLiveReply("$prevName busy · switching to ${fb.displayName}...", liveLabel = fb.displayName)
                                    }
                                },
                                onRetry = { spec, attempt ->
                                    runOnUiThread {
                                        if (seq == geminiRequestSeq && sb.isEmpty() && !isFinishing && !isDestroyed) {
                                            setActiveGeminiModelLabel(spec.displayName)
                                            updateLiveReply("${spec.displayName} busy · retrying ($attempt)...", liveLabel = spec.displayName)
                                        }
                                    }
                                },
                                onReasoning = {
                                    runOnUiThread {
                                        if (seq == geminiRequestSeq && sb.isEmpty() && !isFinishing && !isDestroyed) {
                                            updateLiveReply("Reasoning...", liveLabel = activeDisplayName)
                                        }
                                    }
                                },
                                onThoughtSignature = { sig, modelId ->
                                    if (seq == geminiRequestSeq) {
                                        latestSig = sig
                                        latestModelId = modelId
                                    }
                                },
                                onModelUsed = { modelId, displayName ->
                                    if (seq == geminiRequestSeq) {
                                        latestModelId = modelId
                                        activeDisplayName = displayName
                                        runOnUiThread {
                                            if (seq == geminiRequestSeq && !isFinishing && !isDestroyed) {
                                                setActiveGeminiModelLabel(displayName)
                                            }
                                        }
                                    }
                                },
                                preEncodedJpegBase64 = activePreEncodedBase64
                            ).collect { chunk ->
                                if (seq != geminiRequestSeq) return@collect
                                sb.append(chunk)
                                updateLiveReply(sb.toString().trim(), liveLabel = activeDisplayName)
                            }
                            if (seq == geminiRequestSeq) {
                                val finalReply = sb.toString().trim()
                                if (finalReply.isEmpty()) {
                                    restoreDraftPromptOnError(userPrompt)
                                    updateLiveReply("I couldn't read enough detail from the screen. Try asking a more specific question.", immediate = true)
                                } else {
                                    liveStreamFinished = true
                                    cancelPendingLiveRender()
                                    setActiveGeminiModelLabel(activeDisplayName)
                                    recordGeminiTurn(userPrompt, finalReply, latestSig, latestModelId, activeDisplayName)
                                    renderGeminiTranscript()
                                    scrollGeminiToBottom(geminiScrollView)
                                }
                            }
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (e: Throwable) {
                            if (seq == geminiRequestSeq) {
                                val partial = sb.toString().trim()
                                if (partial.isNotEmpty()) {
                                    cancelPendingLiveRender()
                                    recordGeminiTurn(userPrompt, partial, latestSig, latestModelId, activeDisplayName)
                                    liveStreamFinished = true
                                    renderGeminiTranscript(liveUserPrompt = null, liveAssistantText = "[Connection interrupted]")
                                } else {
                                    restoreDraftPromptOnError(userPrompt)
                                    updateLiveReply(e.message ?: "Couldn't reach Gemini API. Try again.", immediate = true)
                                }
                            }
                        }
                        return@launch
                    }

                    val fallbackApiKey = GamePrefs.agenticApiKey(this@GameActivity)
                    var triedFallback = false
                    suspend fun streamApiFallback(reasonPrefix: String) {
                        triedFallback = true
                        val fbSpec = GeminiApiClient.HELIUM_SPEC
                        var fbDisplayName = fbSpec.displayName
                        var fbModelId: String? = fbSpec.modelId
                        setActiveGeminiModelLabel(fbDisplayName)
                        updateLiveReply("$reasonPrefix · switching to $fbDisplayName...", liveLabel = fbDisplayName)
                        val fbSb = StringBuilder()
                        var fbSig: String? = null
                        try {
                            GeminiApiClient.streamHint(
                                apiKey = fallbackApiKey,
                                profileId = fbSpec.profileId,
                                bitmap = bitmap,
                                pageText = pageText,
                                gameName = targetGameName,
                                userRequest = userPrompt,
                                gameMeta = gameMeta,
                                history = priorTurns,
                                onFallback = { nextSpec ->
                                    fbDisplayName = nextSpec.displayName
                                    fbModelId = nextSpec.modelId
                                    runOnUiThread {
                                        if (seq != geminiRequestSeq || isFinishing || isDestroyed) return@runOnUiThread
                                        setActiveGeminiModelLabel(nextSpec.displayName)
                                        updateLiveReply("Switching to ${nextSpec.displayName}...", liveLabel = nextSpec.displayName)
                                    }
                                },
                                onRetry = { spec, attempt ->
                                    runOnUiThread {
                                        if (seq == geminiRequestSeq && fbSb.isEmpty() && !isFinishing && !isDestroyed) {
                                            setActiveGeminiModelLabel(spec.displayName)
                                            updateLiveReply("${spec.displayName} busy · retrying ($attempt)...", liveLabel = spec.displayName)
                                        }
                                    }
                                },
                                onReasoning = {
                                    runOnUiThread {
                                        if (seq == geminiRequestSeq && fbSb.isEmpty() && !isFinishing && !isDestroyed) {
                                            updateLiveReply("Reasoning...", liveLabel = fbDisplayName)
                                        }
                                    }
                                },
                                onThoughtSignature = { sig, modelId ->
                                    if (seq == geminiRequestSeq) {
                                        fbSig = sig
                                        fbModelId = modelId
                                    }
                                },
                                onModelUsed = { modelId, displayName ->
                                    if (seq == geminiRequestSeq) {
                                        fbModelId = modelId
                                        fbDisplayName = displayName
                                        runOnUiThread {
                                            if (seq == geminiRequestSeq && !isFinishing && !isDestroyed) {
                                                setActiveGeminiModelLabel(displayName)
                                            }
                                        }
                                    }
                                },
                                preEncodedJpegBase64 = activePreEncodedBase64
                            ).collect { chunk ->
                                if (seq != geminiRequestSeq) return@collect
                                fbSb.append(chunk)
                                updateLiveReply(fbSb.toString().trim(), liveLabel = fbDisplayName)
                            }
                            if (seq == geminiRequestSeq) {
                                val finalReply = fbSb.toString().trim()
                                if (finalReply.isEmpty()) {
                                    restoreDraftPromptOnError(userPrompt)
                                    updateLiveReply("I couldn't read enough detail from the screen. Try asking a more specific question.", immediate = true)
                                } else {
                                    liveStreamFinished = true
                                    cancelPendingLiveRender()
                                    setActiveGeminiModelLabel(fbDisplayName)
                                    recordGeminiTurn(userPrompt, finalReply, fbSig, fbModelId, fbDisplayName)
                                    renderGeminiTranscript()
                                    scrollGeminiToBottom(geminiScrollView)
                                }
                            }
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (e: Throwable) {
                            val partial = fbSb.toString().trim()
                            if (seq == geminiRequestSeq && partial.isNotEmpty()) {
                                cancelPendingLiveRender()
                                recordGeminiTurn(userPrompt, partial, fbSig, fbModelId, fbDisplayName)
                                liveStreamFinished = true
                                renderGeminiTranscript(liveUserPrompt = null, liveAssistantText = "[Connection interrupted]")
                            } else {
                                throw e
                            }
                        }
                    }

                    val helper = ensureGeminiHelper()
                    val status = helper.checkStatusCached()
                    if (status.availability != GeminiNanoHelper.Availability.AVAILABLE) {
                        if (fallbackApiKey.isNotEmpty()) {
                            try {
                                streamApiFallback("On-device unavailable")
                            } catch (e: kotlinx.coroutines.CancellationException) {
                                throw e
                            } catch (e: Throwable) {
                                if (seq == geminiRequestSeq) {
                                    restoreDraftPromptOnError(userPrompt)
                                    updateLiveReply(e.message ?: "Couldn't reach Gemini API. Try again.", immediate = true)
                                }
                            }
                            return@launch
                        }
                        if (seq == geminiRequestSeq) {
                            restoreDraftPromptOnError(userPrompt)
                            refreshGeminiStatusInCard()
                        }
                        return@launch
                    }
                    var nanoModelId = status.modelName.trim().ifEmpty { "gemini-nano" }
                    var nanoDisplayName = GeminiNanoHelper.formatModelName(status.modelName)
                    setActiveGeminiModelLabel(nanoDisplayName)
                    updateLiveReply("Thinking...", liveLabel = nanoDisplayName, immediate = true)
                    val sb = StringBuilder()
                    val watchForRefusal = fallbackApiKey.isNotEmpty() && !GeminiNanoHelper.wantsHintOnly(userPrompt)
                    var refusalEscalated = false
                    var refusalClearedEarly = false
                    try {
                        helper.streamHint(
                            bitmap = bitmap,
                            pageText = pageText,
                            gameName = targetGameName,
                            userRequest = userPrompt,
                            gameMeta = gameMeta,
                            history = priorTurns,
                            allowTextOnlyFallback = fallbackApiKey.isEmpty(),
                            onModelUsed = { actualId, actualLabel ->
                                if (seq == geminiRequestSeq) {
                                    nanoModelId = actualId
                                    nanoDisplayName = actualLabel
                                    runOnUiThread {
                                        if (seq == geminiRequestSeq && !isFinishing && !isDestroyed) {
                                            setActiveGeminiModelLabel(actualLabel)
                                        }
                                    }
                                }
                            }
                        ).collect { chunk ->
                            if (seq != geminiRequestSeq || refusalEscalated) return@collect
                            sb.append(chunk)
                            val currentText = sb.toString().trim()
                            if (watchForRefusal) {
                                if (GeminiNanoHelper.isDirectAnswerRefusal(currentText, userPrompt)) {
                                    refusalEscalated = true
                                    throw NanoRefusalEscalationException()
                                }
                                if (!refusalClearedEarly &&
                                    (currentText.length >= 85 ||
                                        (currentText.length >= 20 && !GeminiNanoHelper.mayStartAsRefusal(currentText)))
                                ) {
                                    refusalClearedEarly = true
                                }
                                if (refusalClearedEarly) {
                                    updateLiveReply(currentText, liveLabel = nanoDisplayName)
                                }
                            } else {
                                updateLiveReply(currentText, liveLabel = nanoDisplayName)
                            }
                        }
                        if (seq == geminiRequestSeq && !refusalEscalated) {
                            val finalReply = sb.toString().trim()
                            if (watchForRefusal && GeminiNanoHelper.isDirectAnswerRefusal(finalReply, userPrompt)) {
                                sb.clear()
                                cancelPendingLiveRender()
                                streamApiFallback("$nanoDisplayName declined")
                            } else if (finalReply.isEmpty()) {
                                if (fallbackApiKey.isNotEmpty() && !triedFallback) {
                                    cancelPendingLiveRender()
                                    streamApiFallback(nanoDisplayName)
                                } else {
                                    restoreDraftPromptOnError(userPrompt)
                                    updateLiveReply("I couldn't read enough detail from the screen. Try asking a more specific question.", immediate = true)
                                }
                            } else {
                                liveStreamFinished = true
                                cancelPendingLiveRender()
                                setActiveGeminiModelLabel(nanoDisplayName)
                                recordGeminiTurn(userPrompt, finalReply, null, nanoModelId, nanoDisplayName)
                                renderGeminiTranscript()
                                scrollGeminiToBottom(geminiScrollView)
                            }
                        }
                    } catch (_: NanoRefusalEscalationException) {
                        sb.clear()
                        cancelPendingLiveRender()
                        if (seq == geminiRequestSeq && fallbackApiKey.isNotEmpty() && !triedFallback) {
                            try {
                                streamApiFallback("$nanoDisplayName declined")
                            } catch (fe: kotlinx.coroutines.CancellationException) {
                                throw fe
                            } catch (fe: Throwable) {
                                if (seq == geminiRequestSeq) {
                                    restoreDraftPromptOnError(userPrompt)
                                    updateLiveReply(fe.message ?: "Couldn't reach Gemini API. Try again.", immediate = true)
                                }
                            }
                        }
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        val partial = sb.toString().trim()
                        if (seq == geminiRequestSeq && partial.isEmpty() && fallbackApiKey.isNotEmpty() && !triedFallback) {
                            cancelPendingLiveRender()
                            try {
                                streamApiFallback("$nanoDisplayName busy")
                            } catch (fe: kotlinx.coroutines.CancellationException) {
                                throw fe
                            } catch (fe: Throwable) {
                                if (seq == geminiRequestSeq) {
                                    restoreDraftPromptOnError(userPrompt)
                                    updateLiveReply(fe.message ?: GeminiNanoHelper.describeError(e), immediate = true)
                                }
                            }
                        } else if (seq == geminiRequestSeq) {
                            if (partial.isNotEmpty() && (!watchForRefusal || refusalClearedEarly || partial.length >= 85)) {
                                cancelPendingLiveRender()
                                recordGeminiTurn(userPrompt, partial, null, nanoModelId, nanoDisplayName)
                                liveStreamFinished = true
                                renderGeminiTranscript(liveUserPrompt = null, liveAssistantText = "[Connection interrupted]")
                            } else {
                                restoreDraftPromptOnError(userPrompt)
                                updateLiveReply(GeminiNanoHelper.describeError(e), immediate = true)
                            }
                        }
                    }
                } finally {
                    liveStreamFinished = true
                    cancelPendingLiveRender()
                    if (seq == geminiRequestSeq) {
                        setGeminiStreamingState(false)
                    }
                    // Recycle bitmap ONLY after upstream Dispatchers.IO / AICore inference has completely unwound
                    // (never inside job.invokeOnCompletion on the Main thread while IO may still be encoding/scaling!).
                    if (bitmap != null) {
                        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
                            runCatching { if (!bitmap.isRecycled) bitmap.recycle() }
                        }
                    }
                }
            }
            job.invokeOnCompletion {
                if (seq == geminiRequestSeq) {
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed && seq == geminiRequestSeq) {
                            setGeminiStreamingState(false)
                        }
                    }
                }
            }
            geminiJob = job
        }

        // Fast path: reuse pre-captured & pre-encoded board snapshot from showGeminiOverlay() if board is unchanged!
        val effectiveNow = GamePrefs.effectiveAgenticModel(this)
        val isApiNow = GeminiApiClient.isApiProfile(effectiveNow)
        val snap = prewarmedGeminiSnapshot
        val nowMs = SystemClock.elapsedRealtime()
        val canUsePrewarmed = snap != null &&
            snap.pageUrl == webView.url.orEmpty() &&
            snap.capturedAtMs >= lastWebViewBoardMutationAtMs &&
            (nowMs - snap.capturedAtMs) in 0L..15_000L &&
            (if (isApiNow) (snap.preEncodedJpegBase64 != null || snap.bitmap != null) else snap.bitmap != null)

        if (canUsePrewarmed) {
            capturedBitmap = snap.bitmap
            preEncodedBase64 = snap.preEncodedJpegBase64
            extractedCtx = snap.context
            // Retain preEncodedJpegBase64 + context for rapid cloud follow-ups while transferring bitmap ownership once.
            prewarmedGeminiSnapshot = if (snap.preEncodedJpegBase64 != null) snap.copy(bitmap = null) else null
            snapshotDone = true
            contextDone = true
            tryStartInference()
            return
        }

        invalidatePrewarmedGeminiSnapshot()
        liveStreamingUserPrompt = userPrompt
        liveStreamingAssistantText = "Reading screen..."
        liveStreamingModelLabel = geminiModelLabel
        renderGeminiTranscript(liveUserPrompt = userPrompt, liveAssistantText = "Reading screen...")
        scrollGeminiToBottom(geminiScrollView)

        captureWebViewSnapshot(seq) { bmp ->
            capturedBitmap = bmp
            snapshotDone = true
            tryStartInference()
        }
        extractGameContext { ctx ->
            extractedCtx = ctx
            contextDone = true
            tryStartInference()
        }
    }

    private class NanoRefusalEscalationException : RuntimeException()

    /**
     * Captures the live WebView via PixelCopy (captures WebGL/canvas cleanly) with floating overlays
     * (`geminiCard` and `collapsedBarPill`) briefly hidden, guarding restoration so a dismissed card
     * never pops back to `VISIBLE`.
     */
    private fun captureWebViewSnapshot(captureSeq: Int, onCaptured: (Bitmap?) -> Unit) {
        if (!::webView.isInitialized || webView.width <= 0 || webView.height <= 0) {
            onCaptured(null)
            return
        }
        val useCloudApi = GeminiApiClient.isApiProfile(GamePrefs.effectiveAgenticModel(this)) ||
            GamePrefs.hasAgenticApiKey(this)
        val maxEdge = if (useCloudApi) 896 else 768

        val card = geminiCard
        val pill = collapsedBarPill
        val wasCardVisible = card != null && geminiCardOpen && card.visibility != View.GONE
        val wasPillVisible = pill?.visibility == View.VISIBLE
        if (wasCardVisible) card?.visibility = View.INVISIBLE
        if (wasPillVisible) pill?.visibility = View.INVISIBLE

        val delivered = AtomicBoolean(false)
        val mainHandler = Handler(Looper.getMainLooper())

        val restoreOverlays = {
            if (!isFinishing && !isDestroyed) {
                if (wasCardVisible && geminiCardOpen && card?.visibility == View.INVISIBLE) {
                    card.visibility = View.VISIBLE
                }
                if (wasPillVisible && barCollapsed && pill?.visibility == View.INVISIBLE) {
                    pill.visibility = View.VISIBLE
                }
            }
        }

        val timeoutRunnable = Runnable {
            if (delivered.compareAndSet(false, true)) {
                val fallback = if (!isFinishing && !isDestroyed) fallbackDrawWebView(maxEdge) else null
                restoreOverlays()
                onCaptured(fallback)
            }
        }
        mainHandler.postDelayed(timeoutRunnable, 900L)

        fun deliverOnce(bmp: Bitmap?) {
            mainHandler.removeCallbacks(timeoutRunnable)
            restoreOverlays()
            if (delivered.compareAndSet(false, true)) {
                onCaptured(bmp)
            } else {
                bmp?.takeIf { !it.isRecycled }?.recycle()
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val doCapture = Runnable {
                if (delivered.get()) return@Runnable
                val w = webView.width
                val h = webView.height
                if (isFinishing || isDestroyed || w <= 0 || h <= 0 || captureSeq != geminiRequestSeq) {
                    deliverOnce(null)
                    return@Runnable
                }
                val loc = IntArray(2)
                webView.getLocationInWindow(loc)
                val rect = Rect(loc[0], loc[1], loc[0] + w, loc[1] + h)
                val longest = maxOf(w, h)
                val targetW = if (longest > maxEdge) (w * maxEdge.toFloat() / longest).toInt().coerceAtLeast(1) else w
                val targetH = if (longest > maxEdge) (h * maxEdge.toFloat() / longest).toInt().coerceAtLeast(1) else h
                val bmp = runCatching { Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888) }.getOrNull()
                if (bmp == null || rect.width() <= 0 || rect.height() <= 0) {
                    deliverOnce(fallbackDrawWebView(maxEdge))
                    return@Runnable
                }
                try {
                    PixelCopy.request(window, rect, bmp, { result ->
                        if (result == PixelCopy.SUCCESS) {
                            deliverOnce(bmp)
                        } else {
                            bmp.takeIf { !it.isRecycled }?.recycle()
                            deliverOnce(fallbackDrawWebView(maxEdge))
                        }
                    }, mainHandler)
                } catch (_: Throwable) {
                    bmp.takeIf { !it.isRecycled }?.recycle()
                    deliverOnce(fallbackDrawWebView(maxEdge))
                }
            }
            if (wasCardVisible || wasPillVisible) {
                window.decorView.postOnAnimation { webView.post(doCapture) }
            } else {
                webView.post(doCapture)
            }
        } else {
            val bmp = fallbackDrawWebView(maxEdge)
            deliverOnce(bmp)
        }
    }

    private fun fallbackDrawWebView(maxEdge: Int = 896): Bitmap? {
        if (!::webView.isInitialized) return null
        val w = webView.width
        val h = webView.height
        if (w <= 0 || h <= 0) return null
        return runCatching {
            val longest = maxOf(w, h)
            val scale = if (longest > maxEdge) maxEdge.toFloat() / longest.toFloat() else 1f
            val targetW = (w * scale).toInt().coerceAtLeast(1)
            val targetH = (h * scale).toInt().coerceAtLeast(1)
            val bmp = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            if (scale != 1f) {
                canvas.scale(scale, scale)
            }
            webView.draw(canvas)
            bmp
        }.getOrNull()
    }

    /**
     * Extracts structured board context across light DOM, open Shadow DOMs, same-origin `<iframe>`s,
     * and `<svg>` boards:
     * - Typed `<input>` / `<textarea>` values (current partial guess or crossword letters)
     * - Visible `<svg>` `<text>` labels (NYT Crossword cell numbers/letters, Waffle, SVG maps)
     * - Informative tile/board `aria-label`, `data-state`, `data-status`, `data-key`, and sprite `img[alt]` cues
     * - Line-break-preserving visible puzzle text (preserving 3x3 / 4x4 / 5x5 row alignment!) + `<meta>`
     */
    private fun extractGameContext(onContext: (ExtractedGameContext) -> Unit) {
        val delivered = AtomicBoolean(false)
        fun deliverOnce(ctx: ExtractedGameContext) {
            if (delivered.compareAndSet(false, true)) {
                onContext(ctx)
            }
        }
        // Fallback timeout so capturedBitmap can never leak if evaluateJavascript drops its callback on navigation/destroy.
        val timeoutRunnable = Runnable { deliverOnce(ExtractedGameContext("", "")) }
        if (::container.isInitialized) {
            container.postDelayed(timeoutRunnable, 900L)
        }
        val js = """
            (function(){
              try {
                var roots = [document];
                var inputs = [];
                var cues = [];
                var svgLabels = [];
                var hasVisualClue = false;
                var cueSet = typeof Set === 'function' ? new Set() : null;
                var textParts = [];
                var skipTag = /^(SCRIPT|STYLE|NOSCRIPT|TEMPLATE|NAV|FOOTER|PATH|DEFS|CLIPPATH|LINEARGRADIENT|RADIALGRADIENT|STOP|MASK|SYMBOL|PATTERN)$/i;
                var chromeLabel = /^(close|dismiss|settings?|menu|help|how to play|stats|statistics|share|back|home|log in|sign in|subscribe|logo|icon|toggle|sound|audio|mute|dark mode|theme)$/i;
                var classStateRe = /\b(correct|present|absent|wrong|misplaced|solved|selected|active|found|spangram|hint|locked|eliminated|given|conflict|queen|flagged)\b/i;
                function cleanLine(s) {
                  return String(s || '').replace(/\s+/g, ' ').trim();
                }
                function cleanMultiline(s) {
                  return String(s || '')
                    .replace(/\r\n?/g, '\n')
                    .replace(/[ \t\f\v\u00a0]+/g, ' ')
                    .replace(/ *\n */g, '\n')
                    .replace(/\n{3,}/g, '\n\n')
                    .trim();
                }
                function isSelfVis(el) {
                  if (!el || el.nodeType !== 1) return false;
                  if (el.hasAttribute('hidden') || el.getAttribute('aria-hidden') === 'true') return false;
                  if (typeof el.checkVisibility === 'function') {
                    return el.checkVisibility({ checkOpacity: true, checkVisibilityCSS: true });
                  }
                  var cs = (el.ownerDocument && el.ownerDocument.defaultView || window).getComputedStyle(el);
                  if (!cs || cs.display === 'none' || cs.visibility === 'hidden' || Number(cs.opacity) <= 0.03) return false;
                  return true;
                }
                function addCue(s) {
                  var clean = cleanLine(s);
                  if (clean.length < 2 || clean.length > 110 || chromeLabel.test(clean)) return;
                  if (cueSet) { if (cueSet.has(clean)) return; cueSet.add(clean); }
                  if (cues.length < 240) cues.push(clean);
                }
                function extractSvgText(el) {
                  var tspans = el.children;
                  if (tspans && tspans.length > 1) {
                    var parts = [];
                    for (var ti = 0; ti < tspans.length; ti++) {
                      var pt = cleanLine(tspans[ti].textContent);
                      if (pt) parts.push(pt);
                    }
                    if (parts.length > 1) return parts.join(':');
                  }
                  return cleanLine(el.textContent);
                }
                for (var r = 0; r < roots.length && r < 30; r++) {
                  var root = roots[r];
                  var walkerRoot = root.body || root.documentElement || root;
                  var all = [];
                  if (typeof (root.ownerDocument || root).createTreeWalker === 'function') {
                    var tw = (root.ownerDocument || root).createTreeWalker(walkerRoot, NodeFilter.SHOW_ELEMENT, {
                      acceptNode: function(n) {
                        var t = String(n.tagName || '').toUpperCase();
                        if (t === 'STYLE' || t === 'SCRIPT' || t === 'NOSCRIPT' || t === 'TEMPLATE') return NodeFilter.FILTER_REJECT;
                        var clsAttr = typeof n.className === 'string' ? n.className : (n.getAttribute && n.getAttribute('class') || '');
                        var idCls = ((n.id || '') + ' ' + clsAttr).toLowerCase();
                        if (idCls.indexOf('cookie') >= 0 || idCls.indexOf('onetrust') >= 0) return NodeFilter.FILTER_REJECT;
                        if (!isSelfVis(n)) return NodeFilter.FILTER_REJECT;
                        return NodeFilter.FILTER_ACCEPT;
                      }
                    });
                    var wn;
                    while ((wn = tw.nextNode()) && all.length < 1800) all.push(wn);
                  } else if (root.querySelectorAll) {
                    var q = root.querySelectorAll('*');
                    for (var qi = 0; qi < q.length && all.length < 1800; qi++) {
                      if (isSelfVis(q[qi])) all.push(q[qi]);
                    }
                  }
                  for (var i = 0; i < all.length; i++) {
                    var el = all[i];
                    if (el.shadowRoot && roots.length < 30 && roots.indexOf(el.shadowRoot) < 0) {
                      roots.push(el.shadowRoot);
                    }
                    var tag = String(el.tagName || '').toUpperCase();
                    if ((tag === 'IFRAME' || tag === 'FRAME') && roots.length < 30) {
                      try {
                        var idoc = el.contentDocument;
                        if (idoc && roots.indexOf(idoc) < 0) roots.push(idoc);
                      } catch (_) {}
                      continue;
                    }
                    if (skipTag.test(tag)) continue;
                    if (!hasVisualClue && (tag === 'CANVAS' || tag === 'VIDEO')) {
                      var cr = el.getBoundingClientRect ? el.getBoundingClientRect() : null;
                      if (cr && cr.width >= 140 && cr.height >= 140) hasVisualClue = true;
                    }
                    if (tag === 'TEXT') {
                      var svgTxt = extractSvgText(el);
                      if (svgTxt && svgTxt.length <= 44 && !chromeLabel.test(svgTxt) && svgLabels.length < 260) {
                        var sr = el.getBoundingClientRect ? el.getBoundingClientRect() : { top: 0, left: 0 };
                        svgLabels.push({ t: svgTxt, y: Math.round((sr.top || 0) / 10), x: Math.round(sr.left || 0) });
                      }
                      continue;
                    }
                    if (tag === 'TSPAN') continue;
                    if (tag === 'INPUT' || tag === 'TEXTAREA') {
                      var tp = (el.getAttribute('type') || 'text').toLowerCase();
                      if (tp !== 'password' && tp !== 'hidden' && tp !== 'checkbox' && tp !== 'radio') {
                        var val = String(el.value || '').trim();
                        if (val && inputs.length < 16) inputs.push(val.slice(0, 80));
                      }
                    } else if (tag === 'IMG') {
                      var alt = el.getAttribute('alt');
                      if (alt) addCue(alt);
                      if (!hasVisualClue && el.getBoundingClientRect) {
                        var ir = el.getBoundingClientRect();
                        if (ir && ir.width >= 180 && ir.height >= 140) hasVisualClue = true;
                      }
                    }
                    var aria = el.getAttribute('aria-label');
                    var dState = el.getAttribute('data-state') || el.getAttribute('data-status') || '';
                    if (!dState) {
                      var rawCls = typeof el.className === 'string' ? el.className : (el.getAttribute('class') || '');
                      var cm = rawCls ? classStateRe.exec(rawCls) : null;
                      if (cm && (!el.children || el.children.length <= 2)) {
                        dState = cm[1].toLowerCase();
                      }
                    }
                    var dKey = el.getAttribute('data-key') || el.getAttribute('data-letter') || '';
                    var ariaSel = el.getAttribute('aria-selected') === 'true' || el.getAttribute('aria-pressed') === 'true';
                    if (aria && dState) {
                      addCue(aria + ' [' + dState + ']');
                    } else if (aria && (ariaSel || /\b(correct|present|absent|letter|row|col|clue|tile|cell|selected|across|down|hint|category|mistake|queen|crown)\b/i.test(aria))) {
                      addCue(aria + (ariaSel ? ' [selected]' : ''));
                    } else if (dState && !/^(idle|empty|tbd|default|none|false|closed)$/i.test(dState)) {
                      var txt = cleanLine(dKey || el.innerText || el.textContent || '');
                      if (txt && txt.length <= 28) addCue((dKey && txt.length === 1 ? 'Key ' + txt : txt) + ' [' + dState + ']');
                    }
                  }
                  if (r > 0) {
                    if (root.body) {
                      var ib = cleanMultiline(root.body.innerText);
                      if (ib) textParts.push(ib.slice(0, 1200));
                    } else if (root.textContent) {
                      var st = cleanMultiline(root.textContent);
                      if (st) textParts.push(st.slice(0, 700));
                    }
                  }
                }
                if (document.body) {
                  var bodyText = cleanMultiline(document.body.innerText);
                  if (bodyText) textParts.unshift(bodyText);
                }
                var sections = [];
                if (hasVisualClue) sections.push('Visual canvas/media clue: present');
                if (inputs.length) sections.push('Typed inputs: ' + inputs.join(' | '));
                if (cues.length) sections.push('Board / tile states: ' + cues.join('; ').slice(0, 1900));
                if (svgLabels.length) {
                  svgLabels.sort(function(a, b) { return a.y !== b.y ? a.y - b.y : a.x - b.x; });
                  var svgRows = [];
                  var curRow = [];
                  var lastY = null;
                  for (var si = 0; si < svgLabels.length; si++) {
                    var sl = svgLabels[si];
                    if (lastY !== null && sl.y !== lastY && curRow.length) {
                      svgRows.push(curRow.join(' | '));
                      curRow = [];
                    }
                    curRow.push(sl.t);
                    lastY = sl.y;
                  }
                  if (curRow.length) svgRows.push(curRow.join(' | '));
                  sections.push('SVG board labels:\n' + svgRows.join('\n').slice(0, 1200));
                }
                var vis = cleanMultiline(textParts.join('\n\n')).slice(0, 1800);
                if (vis) sections.push('Visible text:\n' + vis);
                var metaEl = document.querySelector('meta[name="description"], meta[property="og:description"]');
                var metaDesc = metaEl ? cleanLine(metaEl.getAttribute('content')).slice(0, 220) : '';
                return JSON.stringify({ b: sections.join('\n').slice(0, 3800), m: metaDesc });
              } catch (e) {
                return JSON.stringify({ b: '', m: '' });
              }
            })();
        """.trimIndent()
        runCatching {
            webView.evaluateJavascript(js) { raw ->
                if (::container.isInitialized) container.removeCallbacks(timeoutRunnable)
                val parsed = runCatching {
                    if (raw.isNullOrBlank() || raw == "null") null
                    else JSONObject(JSONArray("[$raw]").optString(0, "{}"))
                }.getOrNull()
                deliverOnce(
                    ExtractedGameContext(
                        boardText = parsed?.optString("b", "").orEmpty(),
                        metaDesc = parsed?.optString("m", "").orEmpty()
                    )
                )
            }
        }.onFailure {
            if (::container.isInitialized) container.removeCallbacks(timeoutRunnable)
            deliverOnce(ExtractedGameContext("", ""))
        }
    }

    private fun setResultWithLog(openLog: Boolean) {
        openLogOnReturn = openLog
        val played = foregroundMs + if (resumedAt > 0) SystemClock.elapsedRealtime() - resumedAt else 0L
        val earlierStr = if (earlierResults.length() > 0) earlierResults.toString() else ""
        val adoptedUrl = effectiveGameUrl.takeIf {
            it.isNotBlank() && it != gameUrl && (it.startsWith("https://", true) || it.startsWith("http://", true))
        }.orEmpty()
        val data = Intent().putExtra(EXTRA_ID, gameId).putExtra(EXTRA_LOG, openLog).putExtra(EXTRA_ELAPSED_MS, played)
            .putExtra(EXTRA_OPENED_AT, openedAt)
        capturedShare?.let { data.putExtra(EXTRA_SHARE_TEXT, it) }
        if (capturedShare != null && capturedConfirmed) data.putExtra(EXTRA_SHARE_CONFIRMED, true)
        if (earlierStr.isNotEmpty()) data.putExtra(EXTRA_EARLIER, earlierStr)
        if (adoptedUrl.isNotEmpty()) data.putExtra(EXTRA_EFFECTIVE_URL, adoptedUrl)
        setResult(RESULT_OK, data)
        if (gameId.isNotEmpty()) {
            InFlightGameSession.saveAsync(
                applicationContext,
                InFlightGameSession.Snapshot(
                    gameId = gameId,
                    openLog = openLog,
                    elapsedMs = played,
                    openedAt = openedAt,
                    shareText = capturedShare.orEmpty(),
                    shareConfirmed = capturedShare != null && capturedConfirmed,
                    earlierJson = earlierStr,
                    effectiveUrl = adoptedUrl,
                    savedAt = System.currentTimeMillis()
                )
            )
        }
    }

    /** Every exit path (← Hub, ✓ Log, Back, renderer crash) reports how long the game was on screen. */
    override fun finish() {
        inFinish = true
        checkClipboardSinceOpen(ignoreFocus = true)
        if (gameId.isNotEmpty()) setResultWithLog(openLogOnReturn)
        super.finish()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, R.anim.hub_reenter, R.anim.game_exit)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(R.anim.hub_reenter, R.anim.game_exit)
        }
    }

    @Volatile private var pendingPageHost: String? = null

    // =====================================================================================
    // Today's games: switcher, Next, and in-place switching
    // =====================================================================================

    private fun readLineup(json: String?) {
        lineup.clear()
        val arr = runCatching { JSONArray(json ?: return) }.getOrNull() ?: return
        for (i in 0 until minOf(arr.length(), MAX_LINEUP)) {
            val o = arr.optJSONObject(i) ?: continue
            val url = o.optString("url")
            if (!url.startsWith("https://", true) && !url.startsWith("http://", true)) continue
            val id = o.optString("id").ifEmpty { continue }
            lineup += LineupGame(
                id = id,
                name = o.optString("name").ifBlank { "Daily Game" },
                url = url,
                done = o.optBoolean("done"),
                loggedResult = o.optBoolean("loggedResult", false),
                category = o.optString("category", ""),
                maxTries = o.optString("maxTries", ""),
                desc = o.optString("desc", "")
            )
        }
        if (lineup.none { it.id == gameId }) lineup.clear()
    }

    private fun lineupJson(): String = JSONArray().also { arr ->
        lineup.forEach {
            arr.put(
                JSONObject()
                    .put("id", it.id)
                    .put("name", it.name)
                    .put("url", it.url)
                    .put("done", it.done)
                    .put("loggedResult", it.loggedResult)
                    .put("category", it.category)
                    .put("maxTries", it.maxTries)
                    .put("desc", it.desc)
            )
        }
    }.toString()

    /** The next game not done yet after the current one (in the hub's order, wrapping), or null. */
    private fun nextGame(): LineupGame? {
        val i = lineup.indexOfFirst { it.id == gameId }
        if (i < 0) return null
        for (k in 1 until lineup.size) {
            val g = lineup[(i + k) % lineup.size]
            if (!g.done) return g
        }
        return null
    }

    private fun playNextGame() {
        val next = nextGame()
        if (next == null) showBanner(getString(R.string.all_games_done)) else switchToGame(next)
    }

    private class ExpressiveMenuItem(
        val label: String,
        val contentDesc: String,
        val selected: Boolean = false,
        val trailingBadge: String? = null,
        val leadingMark: String? = null,
        val onClick: () -> Unit
    )

    private fun showGameSwitcher(anchor: View) {
        val items = lineup.map { g ->
            val isCurrent = g.id == gameId
            val mark = when {
                isCurrent -> "▶"
                g.done -> "✓"
                else -> "○"
            }
            // TalkBack reads the state in words, not the glyph.
            val state = getString(
                when {
                    isCurrent -> R.string.switcher_playing
                    g.done -> R.string.switcher_done
                    else -> R.string.switcher_not_done
                }
            )
            ExpressiveMenuItem(
                label = g.name,
                contentDesc = "${g.name}, $state",
                selected = isCurrent,
                leadingMark = mark
            ) { switchToGame(g) }
        }
        showExpressiveMenu(anchor, items)
    }

    private fun showMoreMenu(anchor: View) {
        val zoomPct = "${(siteZoom() * 100).toInt()}%"
        val items = buildList {
            add(
                ExpressiveMenuItem(
                    label = "Reload",
                    contentDesc = "Reload"
                ) {
                    val gid = gameId
                    preloaded = null
                    if (gid.isNotEmpty()) {
                        val appCtx = applicationContext
                        GamePrewarmer.forgetGame(gid)
                        bgIoExecutor.execute { runCatching { PageCache.clear(appCtx, gid) } }
                    }
                    webView.reload()
                }
            )
            add(
                ExpressiveMenuItem(
                    label = "Open in browser",
                    contentDesc = "Open in browser"
                ) {
                    val current = webView.url?.takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) } ?: gameUrl
                    viewExternally(current.toUri())
                }
            )
            add(
                ExpressiveMenuItem(
                    label = "Zoom",
                    contentDesc = "Zoom ($zoomPct)",
                    trailingBadge = zoomPct
                ) { showZoomDialog() }
            )
            if (collapsibleBarActive) {
                add(
                    ExpressiveMenuItem(
                        label = "Collapse game bar",
                        contentDesc = "Collapse game bar"
                    ) { setTopBarCollapsed(true) }
                )
            }
        }
        showExpressiveMenu(anchor, items)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun showExpressiveMenu(anchor: View, items: List<ExpressiveMenuItem>) {
        if (isFinishing || isDestroyed || items.isEmpty()) return
        openPopups.toList().forEach { runCatching { it.dismiss() } }
        openPopups.clear()

        val light = ThemePrefs.isLight(this)
        val strokeColor = sheetStrokeColor(lightAlpha = 32, darkAlpha = 42)
        val pressColor = Color.argb(
            if (light) 20 else 28,
            Color.red(titleColor),
            Color.green(titleColor),
            Color.blue(titleColor)
        )
        val maxMenuHeight = (resources.displayMetrics.heightPixels * 0.58f).toInt().coerceAtLeast(dp(160))
        val popupWidth = minOf(resources.displayMetrics.widthPixels - dp(24), maxOf(dp(220), dp(250)))

        val list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(6), dp(6), dp(6), dp(6))
        }
        val scroll = object : ScrollView(this) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val cappedHeightSpec = when (MeasureSpec.getMode(heightMeasureSpec)) {
                    MeasureSpec.AT_MOST -> MeasureSpec.makeMeasureSpec(
                        minOf(MeasureSpec.getSize(heightMeasureSpec), maxMenuHeight),
                        MeasureSpec.AT_MOST
                    )
                    MeasureSpec.UNSPECIFIED -> MeasureSpec.makeMeasureSpec(maxMenuHeight, MeasureSpec.AT_MOST)
                    else -> heightMeasureSpec
                }
                super.onMeasure(widthMeasureSpec, cappedHeightSpec)
            }
        }.apply {
            requestHighRefreshRate()
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            background = GradientDrawable().apply {
                cornerRadius = dp(24).toFloat()
                setColor(barColors[0])
                setStroke(maxOf(1, dp(1)), strokeColor)
            }
            elevation = dp(12).toFloat()
            clipToOutline = true
            addView(list, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }

        val popup = PopupWindow(scroll, popupWidth, ViewGroup.LayoutParams.WRAP_CONTENT, true).apply {
            isFocusable = true
            isOutsideTouchable = true
            setBackgroundDrawable(Color.TRANSPARENT.toDrawable())
            elevation = dp(14).toFloat()
        }

        var selectedRow: View? = null
        items.forEach { item ->
            val baseRowColor = if (item.selected) barColors[1] else Color.TRANSPARENT
            val restCorner = dp(16).toFloat()
            val pressedCorner = dp(11).toFloat()
            val rowBg = GradientDrawable().apply {
                cornerRadius = restCorner
                setColor(baseRowColor)
            }
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(46)
                setPadding(dp(14), dp(10), dp(14), dp(10))
                background = rowBg
                contentDescription = item.contentDesc
                isClickable = true
                isFocusable = true
                if (item.leadingMark != null) {
                    addView(
                        TextView(this@GameActivity).apply {
                            text = item.leadingMark
                            width = dp(22)
                            gravity = Gravity.CENTER
                            textSize = 13f
                            typeface = googleSansBold
                            includeFontPadding = false
                            setTextColor(if (item.selected) barColors[2] else accentColors[0])
                            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                        },
                        LinearLayout.LayoutParams(dp(22), ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                            marginEnd = dp(8)
                        }
                    )
                }
                addView(
                    TextView(this@GameActivity).apply {
                        text = item.label
                        textSize = 14f
                        typeface = googleSansBold
                        includeFontPadding = false
                        setSingleLine(true)
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                        setTextColor(if (item.selected) barColors[2] else titleColor)
                    },
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                )
                if (item.trailingBadge != null) {
                    addView(
                        TextView(this@GameActivity).apply {
                            text = item.trailingBadge
                            textSize = 12f
                            typeface = googleSansBold
                            includeFontPadding = false
                            gravity = Gravity.CENTER
                            setTextColor(barColors[2])
                            setPadding(dp(9), dp(4), dp(9), dp(4))
                            background = GradientDrawable().apply {
                                cornerRadius = dp(999).toFloat()
                                setColor(barColors[1])
                            }
                        },
                        LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply { marginStart = dp(8) }
                    )
                }
                setOnTouchListener { v, ev ->
                    when (ev.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            rowBg.setColor(if (item.selected) barColors[1] else pressColor)
                            rowBg.cornerRadius = pressedCorner
                            v.animate().cancel()
                            v.animate().scaleX(0.985f).scaleY(0.985f).setDuration(100).setInterpolator(m3StandardInterpolator).start()
                        }
                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                            rowBg.setColor(baseRowColor)
                            rowBg.cornerRadius = restCorner
                            v.animate().cancel()
                            v.animate().scaleX(1f).scaleY(1f).setDuration(150).setInterpolator(m3StandardInterpolator).start()
                        }
                    }
                    false
                }
                setOnClickListener {
                    popup.dismiss()
                    item.onClick()
                }
            }
            if (item.selected && selectedRow == null) selectedRow = row
            list.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }

        val winLoc = IntArray(2)
        container.getLocationOnScreen(winLoc)
        val screenWidth = container.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
        val minEdge = dp(12) + lastLeftInsetPx
        val maxEdge = maxOf(minEdge, screenWidth - dp(12) - lastRightInsetPx - popupWidth)
        val loc = IntArray(2)
        anchor.getLocationOnScreen(loc)
        val anchorLeft = loc[0] - winLoc[0]
        val anchorRight = anchorLeft + anchor.width
        val alignRight = anchorLeft + anchor.width / 2 > screenWidth / 2
        val desiredLeft = if (alignRight) anchorRight - popupWidth else anchorLeft
        val clampedLeft = desiredLeft.coerceIn(minEdge, maxEdge)
        val baseLeft = if (anchor.layoutDirection == View.LAYOUT_DIRECTION_RTL) anchorRight - popupWidth else anchorLeft
        val offsetX = clampedLeft - baseLeft

        openPopups += popup
        popup.setOnDismissListener { openPopups.remove(popup) }
        scroll.alpha = 0f
        scroll.translationY = -dp(6).toFloat()
        scroll.scaleX = 0.96f
        scroll.scaleY = 0.96f
        scroll.pivotY = 0f
        scroll.pivotX = if (alignRight) popupWidth.toFloat() else 0f
        runCatching {
            popup.showAsDropDown(anchor, offsetX, dp(6))
            scroll.animate()
                .withLayer()
                .alpha(1f)
                .translationY(0f)
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(180)
                .setInterpolator(m3StandardInterpolator)
                .start()
            selectedRow?.let { sel ->
                scroll.post {
                    val targetY = (sel.top - scroll.height / 2 + sel.height / 2).coerceAtLeast(0)
                    scroll.scrollTo(0, targetY)
                }
            }
        }
    }

    /** One entry per game in [earlierResults]: play time added up, the latest result kept. */
    private fun addEarlierResult(id: String, playedMs: Long, opened: Long, share: String?, confirmed: Boolean = false) {
        earlierResults = GamePlayerPolicy.mergeEarlierResult(earlierResults, id, playedMs, opened, share, confirmed, MAX_LINEUP)
    }

    /**
     * Swaps the player over to [target]: this game's play time and any captured result are kept for
     * the hub, then the new game loads in the same player with its own timer, ad-block choice and zoom.
     */
    private fun switchToGame(target: LineupGame) {
        if (target.id == gameId) return
        dismissTransientPopups()
        hideDonePrompt()
        checkClipboardSinceOpen()
        if (!capturedShare.isNullOrBlank()) {
            lineup.firstOrNull { it.id == gameId }?.loggedResult = true
        }
        val now = SystemClock.elapsedRealtime()
        val played = foregroundMs + if (resumedAt > 0) now - resumedAt else 0L
        addEarlierResult(gameId, played, openedAt, capturedShare, capturedConfirmed)
        // Whatever is on the clipboard now was there before the new game opened.
        currentClipStamp()?.let { lastClipStampChecked = it }
        // The old page stays live until the new one is on screen; nothing it reports counts.
        switching = true
        banner.removeCallbacks(endSwitch)
        banner.postDelayed(endSwitch, SWITCH_TIMEOUT_MS)
        // A tap in the old game isn't a tap in the new one.
        lastUserInputAt = 0L
        hasUserInteracted = false
        probeGuardUntil = 0L
        probeAcceptUntil = 0L
        probeResultsThisPage = 0
        screenOfferedThisPage = false
        hideScreenPrompt()
        dismissGeminiOverlay()
        invalidatePrewarmedGeminiSnapshot()
        geminiRestTransY = 0f
        geminiCard?.apply {
            translationX = 0f
            translationY = 0f
        }
        geminiHistory.clear()
        cachedHistorySpanned = null
        liveStreamingUserPrompt = null
        liveStreamingAssistantText = null
        liveStreamingModelLabel = null
        setGeminiOutputText("")
        closePopup()
        exitFullscreen()
        selectMenuOpen = false
        updateBackIntercept()
        gameId = target.id
        loadPreloaded(target.id)
        gameName = target.name
        gameUrl = target.url
        gameCategory = target.category
        gameMaxTries = target.maxTries
        gameDesc = target.desc
        effectiveGameUrl = gameUrl
        currentGameLoggedResult = target.loggedResult
        initialHost = gameUrl.toUri().host?.lowercase(Locale.US).orEmpty()
        gameHost = initialHost
        pageHost = gameHost.ifEmpty { null }
        pendingPageHost = null
        openedAt = System.currentTimeMillis()
        openedAtElapsed = now
        foregroundMs = 0L
        if (resumedAt > 0) resumedAt = now
        capturedShare = null
        capturedConfirmed = false
        capturedAt = 0L
        openLogOnReturn = false
        lastPageUrl = null
        adBlockActive = blockAdsSetting && !GamePrefs.isSiteAllowed(this, gameHost)
        webView.settings.javaScriptCanOpenWindowsAutomatically = !adBlockActive
        blockedCount.set(0)
        helloAnswered.clear()
        blobFrames.clear()
        logPill?.visibility = if (currentGameLoggedResult || NytGamesSync.isActivelyManagedUrl(this, gameUrl)) View.GONE else View.VISIBLE
        syncShareHookRegistration()
        if (resumedAt > 0) syncClipboardListener()
        shieldPill?.let { p ->
            val icon = androidx.core.content.ContextCompat.getDrawable(
                this, if (adBlockActive) R.drawable.ic_bar_shield else R.drawable.ic_bar_shield_off
            )?.mutate()
            icon?.setBounds(0, 0, dp(20), dp(20))
            p.setCompoundDrawablesRelative(icon, null, null, null)
        }
        updateShieldPill()
        titleView?.text = gameName
        titleView?.contentDescription = "$gameName. Switch game"
        clearHistoryOnLoad = true
        clearHistoryAtFinish = false
        webView.stopLoading()
        webView.loadUrl(gameUrl)
        setResultWithLog(false)
        val more = lineup.count { !it.done && it.id != gameId }
        showBanner(if (playAll && more > 0) "${getString(R.string.now_playing, gameName)} · ${resources.getQuantityString(R.plurals.play_all_banner, more, more)}"
            else getString(R.string.now_playing, gameName))
    }

    // ---- Zoom per site ----------------------------------------------------------------------

    private fun siteZoom(): Float = GamePrefs.siteZoom(this, pageHost ?: gameHost)

    /** Applies the site's saved zoom to the page (CSS zoom, so it works even where pinch-zoom is off). */
    private fun applySiteZoom() {
        val z = siteZoom()
        val js = if (z == 1f) "document.documentElement&&document.documentElement.style.zoom&&(document.documentElement.style.zoom='')"
        else "document.documentElement&&(document.documentElement.style.zoom='$z')"
        runCatching { webView.evaluateJavascript(js, null) }
    }

    private fun showZoomDialog() {
        if (isFinishing || isDestroyed) return
        val host = pageHost ?: gameHost
        val title = TextView(this).apply {
            text = getString(R.string.zoom_title)
            textSize = 17f
            typeface = googleSansBold
            includeFontPadding = false
            setTextColor(titleColor)
            gravity = Gravity.CENTER
        }
        val label = TextView(this).apply {
            textSize = 14f
            typeface = googleSansBold
            includeFontPadding = false
            setTextColor(titleColor)
            alpha = 0.8f
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(8), dp(8), dp(16))
        }
        fun refresh() {
            label.text = getString(
                R.string.zoom_label,
                (GamePrefs.siteZoom(this, host) * 100).toInt(),
                AdBlockEngine.siteOf(host)
            )
        }
        fun step(delta: Float) {
            val next = ((GamePrefs.siteZoom(this, host) + delta) * 10).let { kotlin.math.round(it) / 10f }
            GamePrefs.setSiteZoom(this, host, next)
            applySiteZoom()
            refresh()
        }
        refresh()
        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            addView(pill("−", "Zoom out", barColors[1], barColors[2]) { step(-0.1f) }.apply {
                (layoutParams as? LinearLayout.LayoutParams)?.marginStart = 0
            })
            addView(pill(getString(R.string.zoom_reset), getString(R.string.zoom_reset), barColors[1], barColors[2]) {
                GamePrefs.setSiteZoom(this@GameActivity, host, 1f)
                applySiteZoom()
                refresh()
            }.apply {
                (layoutParams as? LinearLayout.LayoutParams)?.marginStart = dp(8)
            })
            addView(pill("+", "Zoom in", accentColors[0], accentColors[1]) { step(0.1f) }.apply {
                (layoutParams as? LinearLayout.LayoutParams)?.marginStart = dp(8)
            })
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(20), dp(20), dp(20), dp(20))
            background = GradientDrawable().apply {
                cornerRadius = dp(28).toFloat()
                setColor(barColors[0])
                setStroke(maxOf(1, dp(1)), sheetStrokeColor())
            }
            elevation = dp(12).toFloat()
            addView(title)
            addView(label)
            addView(buttons)
        }
        zoomDialog?.let { runCatching { it.dismiss() } }
        val dlg = ComponentDialog(this)
        dlg.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dlg.setContentView(card)
        dlg.setCanceledOnTouchOutside(true)
        dlg.window?.let { w ->
            w.setBackgroundDrawable(Color.TRANSPARENT.toDrawable())
            val dialogWidth = minOf(resources.displayMetrics.widthPixels - dp(32), dp(320))
            w.setLayout(dialogWidth, ViewGroup.LayoutParams.WRAP_CONTENT)
            w.setGravity(Gravity.CENTER)
        }
        dlg.setOnDismissListener { if (zoomDialog === dlg) zoomDialog = null }
        zoomDialog = dlg
        runCatching { dlg.show() }
    }

    // ---- Other apps ------------------------------------------------------------------------

    private fun isNetworkAvailable(): Boolean = runCatching {
        val cm = getSystemService(android.content.Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager ?: return true
        val net = cm.activeNetwork ?: return false
        cm.getNetworkCapabilities(net)?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
    }.getOrDefault(true)

    /** A tapped link to another app: `intent://` gets its safe form, any other scheme a browsable VIEW. */
    private fun launchExternalScheme(uri: Uri, isMainFrame: Boolean = true) {
        if (uri.scheme.equals("intent", true)) openIntentUri(uri.toString(), isMainFrame) else viewExternally(uri)
    }

    /**
     * `intent://` links (e.g. "open in app"): launched only as a browsable VIEW of another app, never an
     * internal component; falls back to the link's `browser_fallback_url` when no app handles it.
     */
    private fun openIntentUri(raw: String, isMainFrame: Boolean = true) {
        val parsed = runCatching { Intent.parseUri(raw, Intent.URI_INTENT_SCHEME) }.getOrNull() ?: return
        val fallback = parsed.getStringExtra("browser_fallback_url")
        val dataUri = parsed.data
        val dataScheme = dataUri?.scheme?.lowercase(Locale.US)
        val pkg = parsed.`package`
        var launched = false
        if (GamePlayerPolicy.isSafeIntentLaunch(dataScheme, pkg, packageName) && dataUri != null) {
            val safe = Intent(Intent.ACTION_VIEW).apply {
                data = dataUri
                pkg?.let { setPackage(it) }
                addCategory(Intent.CATEGORY_BROWSABLE)
                component = null
                selector = null
            }
            launched = runCatching { startActivity(safe) }.isSuccess
        }
        if (!launched && isMainFrame && !probeGuarded()) {
            val fb = fallback?.toUri()
            val s = fb?.scheme?.lowercase(Locale.US)
            if (fb != null && (s == "https" || s == "http")) {
                val blocked = adBlockActive && AdBlocker.network(0)
                    ?.shouldBlock(fb.toString(), pageHost, AdBlockEngine.RequestType.SUBDOCUMENT) == true
                if (blocked) onRequestBlocked() else webView.loadUrl(fb.toString())
            }
        }
    }

    /**
     * Opens [uri] in another app the way a browser would: only activities that accept BROWSABLE links,
     * never a specific component.
     */
    private fun viewExternally(uri: Uri) {
        val intent = Intent(Intent.ACTION_VIEW, uri).apply {
            addCategory(Intent.CATEGORY_BROWSABLE)
            component = null
            selector = null
        }
        runCatching { startActivity(intent) } // no app for it: ignore
    }

    // ---- Downloads ---------------------------------------------------------------------------
    /** blob: download waiting for its bytes from the page: the frame that made it must answer. */
    private class PendingBlob(val token: String, val origin: String?, val contentDisposition: String?, val mimeType: String?)
    private var pendingSave: Triple<ByteArray, String, String>? = null
    private var pendingBlob: PendingBlob? = null
    /** Frames that created blob: URLs on this page (they said "hi" over DailesDownload), by origin. */
    private val blobFrames = ArrayList<Pair<String, JavaScriptReplyProxy>>()
    private val saveDocument = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val bytes = pendingSave?.first
        pendingSave = null
        val uri = result.data?.data
        if (result.resultCode == RESULT_OK && bytes == null) {
            showBanner(getString(R.string.download_failed))
            return@registerForActivityResult
        }
        if (result.resultCode != RESULT_OK || uri == null || bytes == null) return@registerForActivityResult
        val resolver = applicationContext.contentResolver
        Thread({
            val ok = runCatching { resolver.openOutputStream(uri)?.use { it.write(bytes) } != null }.getOrDefault(false)
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    showBanner(getString(if (ok) R.string.download_saved else R.string.download_failed))
                }
            }
        }, "game-saf-write").start()
    }

    private fun suggestedName(contentDisposition: String?, mime: String): String {
        GamePlayerPolicy.filenameFromContentDisposition(contentDisposition)?.let { return it }
        val ext = android.webkit.MimeTypeMap.getSingleton().getExtensionFromMimeType(mime) ?: "bin"
        return "${gameName.replace(Regex("[^A-Za-z0-9 _-]"), "").trim().ifEmpty { "download" }}.$ext"
    }

    private fun promptSave(bytes: ByteArray, mime: String, name: String) {
        if (bytes.isEmpty()) { showBanner(getString(R.string.download_failed)); return }
        if (bytes.size > MAX_DOWNLOAD_BYTES) { showBanner(DOWNLOAD_TOO_BIG); return }
        pendingSave = Triple(bytes, mime, name)
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
            .setType(mime.ifBlank { "application/octet-stream" }).putExtra(Intent.EXTRA_TITLE, name)
        try { saveDocument.launch(intent) } catch (e: Exception) { pendingSave = null }
    }

    private fun saveDataUrl(url: String, contentDisposition: String?, mimeType: String?) {
        if (url.length > MAX_DATA_URL_CHARS) { showBanner(DOWNLOAD_TOO_BIG); return }
        Thread({
            val decoded = runCatching {
                GamePlayerPolicy.decodeDataUrl(url) { android.util.Base64.decode(it, android.util.Base64.DEFAULT) }
            }.getOrNull()
            if (destroyed.get()) return@Thread
            runOnUiThread {
                if (destroyed.get() || isFinishing || isDestroyed) return@runOnUiThread
                if (decoded == null) { showBanner(getString(R.string.download_failed)); return@runOnUiThread }
                val mime = decoded.mime.ifBlank { mimeType.orEmpty() }.ifBlank { "application/octet-stream" }
                promptSave(decoded.bytes, mime, suggestedName(contentDisposition, mime))
            }
        }, "game-dataurl-decode").start()
    }

    /**
     * Web downloads keep the game's login: on Android 10+ DownloadManager fetches them with the page's
     * cookies into Downloads (no storage permission needed). On Android 7-9, where DownloadManager
     * would need storage permission, the app fetches the file itself and saves it through the system
     * file picker; only if that fails does the link go to the browser.
     */
    private fun startHttpDownload(url: String, userAgent: String?, contentDisposition: String?, mimeType: String?) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) { fetchForSave(url, userAgent, contentDisposition, mimeType); return }
        val rawName = GamePlayerPolicy.filenameFromContentDisposition(contentDisposition)
            ?: URLUtil.guessFileName(url, contentDisposition, mimeType)
        val name = GamePlayerPolicy.sanitizeDownloadFilename(rawName)
        val ok = runCatching {
            val req = DownloadManager.Request(url.toUri()).apply {
                CookieManager.getInstance().getCookie(url)?.let { addRequestHeader("Cookie", it) }
                if (!userAgent.isNullOrBlank()) addRequestHeader("User-Agent", userAgent)
                if (!mimeType.isNullOrBlank()) setMimeType(mimeType)
                setTitle(name)
                setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name)
            }
            (getSystemService(DOWNLOAD_SERVICE) as DownloadManager).enqueue(req)
        }.isSuccess
        if (ok) showBanner("Downloading $name") else viewExternally(url.toUri())
    }

    private fun fetchForSave(url: String, userAgent: String?, contentDisposition: String?, mimeType: String?) {
        showBanner(getString(R.string.download_fetching))
        val cookie = runCatching { CookieManager.getInstance().getCookie(url) }.getOrNull()
        Thread {
            val headers = buildMap {
                if (!cookie.isNullOrBlank()) put("Cookie", cookie)
                if (!userAgent.isNullOrBlank()) put("User-Agent", userAgent)
            }
            val r = SafeHttp.get(url, headers, maxBytes = MAX_DOWNLOAD_BYTES + 1, deadlineMs = 60_000)
            if (destroyed.get()) return@Thread
            runOnUiThread {
                if (destroyed.get() || isFinishing || isDestroyed) return@runOnUiThread
                when {
                    r == null || r.code !in 200..299 -> viewExternally(url.toUri())
                    r.body.size > MAX_DOWNLOAD_BYTES -> showBanner(DOWNLOAD_TOO_BIG)
                    else -> {
                        val mime = mimeType?.takeIf { it.isNotBlank() && it != "application/octet-stream" }
                            ?: r.contentType?.substringBefore(';')?.trim()?.ifBlank { null }
                            ?: "application/octet-stream"
                        val rawName = GamePlayerPolicy.filenameFromContentDisposition(contentDisposition)
                            ?: URLUtil.guessFileName(url, contentDisposition, mime)
                        promptSave(r.body, mime, GamePlayerPolicy.sanitizeDownloadFilename(rawName))
                    }
                }
            }
        }.start()
    }

    /** DailesDownload channel: "hi" from a frame that made blob: URLs, or the bytes of a requested blob. */
    private fun onDownloadChannelMessage(data: String?, sourceOrigin: Uri, reply: JavaScriptReplyProxy) {
        val m = runCatching { JSONObject(data ?: return) }.getOrNull() ?: return
        val origin = GamePlayerPolicy.originOf(sourceOrigin.toString())
        if (m.optString("t") == "hi") {
            if (origin == null) return
            val originHost = sourceOrigin.host?.lowercase(Locale.US).orEmpty()
            if (blobFrames.size >= MAX_BLOB_FRAMES) {
                if (gameHost.isNotEmpty() && originHost.isNotEmpty() && AdBlockEngine.sameSite(originHost, gameHost)) {
                    blobFrames.removeAt(0)
                    blobFrames.add(origin to reply)
                }
            } else {
                blobFrames.add(origin to reply)
            }
            return
        }
        onBlobDownloadMessage(m, origin)
    }

    /**
     * blob: URLs only exist inside the frame that made them, so that frame posts the bytes back
     * (token-guarded). download-hook.js keeps each Blob, so pages that revoke the URL straight after
     * the click still save; without the hook the main frame fetches the URL itself.
     */
    private fun fetchBlobForSave(url: String, contentDisposition: String?, mimeType: String?) {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) return
        val token = UUID.randomUUID().toString()
        val origin = GamePlayerPolicy.blobOrigin(url)
        pendingBlob = PendingBlob(token, origin, contentDisposition, mimeType)
        val request = JSONObject().put("t", "get").put("url", url).put("token", token).put("max", MAX_DOWNLOAD_BYTES).toString()
        val frames = blobFrames.filter { it.first == origin }
        if (frames.isNotEmpty()) {
            frames.forEach { runCatching { it.second.postMessage(request) } }
        } else {
            val js = "(function(){var ch=window.DailesDownload;if(!ch)return;" +
                "fetch(${JSONObject.quote(url)}).then(function(r){return r.blob()}).then(function(b){" +
                "if(b.size>$MAX_DOWNLOAD_BYTES){ch.postMessage(JSON.stringify({token:${JSONObject.quote(token)},error:'size'}));return;}" +
                "var fr=new FileReader();fr.onload=function(){ch.postMessage(JSON.stringify({token:${JSONObject.quote(token)},type:b.type,data:fr.result}))};" +
                "fr.readAsDataURL(b)}).catch(function(){ch.postMessage(JSON.stringify({token:${JSONObject.quote(token)},error:'fetch'}))})})()"
            webView.evaluateJavascript(js, null)
        }
        // No answer at all (frame gone, blob freed): say so instead of failing silently.
        container.postDelayed({
            if (pendingBlob?.token == token) {
                pendingBlob = null
                showBanner(getString(R.string.download_failed))
            }
        }, BLOB_ANSWER_TIMEOUT_MS)
    }

    private fun onBlobDownloadMessage(m: JSONObject, senderOrigin: String?) {
        val pending = pendingBlob ?: return
        if (m.optString("token") != pending.token) return // only the download the user just started
        if (pending.origin != null && senderOrigin != pending.origin) return // only the blob's own frame
        pendingBlob = null
        val dataUrl = m.optString("data")
        when {
            m.optString("error") == "size" -> showBanner(DOWNLOAD_TOO_BIG)
            m.has("error") || !dataUrl.startsWith("data:") -> showBanner(getString(R.string.download_failed))
            else -> saveDataUrl(dataUrl, pending.contentDisposition, m.optString("type").ifBlank { pending.mimeType })
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    /** Top bar fill with a crisp bottom tonal hairline so AMOLED (#000000) and light mode have a clean edge. */
    private fun barBackground(containerColor: Int, light: Boolean): LayerDrawable {
        val fill = containerColor.toDrawable()
        val amoled = !light && ThemePrefs.isAmoled(this)
        val lineColor = if (amoled) amoledOutlineColor(primaryWeight = 0.48f, whiteAlpha = 0.20f) else Color.argb(
            if (light) 26 else 32,
            Color.red(titleColor),
            Color.green(titleColor),
            Color.blue(titleColor)
        )
        val linePx = if (amoled) maxOf(2, (1.5f * resources.displayMetrics.density).toInt()) else maxOf(1, dp(1))
        return LayerDrawable(arrayOf(fill, lineColor.toDrawable())).apply {
            setLayerGravity(1, Gravity.BOTTOM or Gravity.FILL_HORIZONTAL)
            setLayerHeight(1, linePx)
        }
    }

    /** Tonal border stroke for floating 28dp sheets, banners, menus, and dialogs. */
    private fun sheetStrokeColor(lightAlpha: Int = 28, darkAlpha: Int = 38): Int {
        val light = ThemePrefs.isLight(this)
        if (!light && ThemePrefs.isAmoled(this)) {
            return amoledOutlineColor(primaryWeight = 0.60f, whiteAlpha = 0.26f)
        }
        val alpha = if (light) lightAlpha else darkAlpha
        return Color.argb(alpha, Color.red(titleColor), Color.green(titleColor), Color.blue(titleColor))
    }

    /** Bright theme-tinted outline composited over pitch black for AMOLED player bars and sheets. */
    private fun amoledOutlineColor(primaryWeight: Float, whiteAlpha: Float): Int {
        val p = accentColors[0]
        val wWeight = (1f - primaryWeight) * whiteAlpha
        val r = (Color.red(p) * primaryWeight + 255f * wWeight).toInt().coerceIn(0, 255)
        val g = (Color.green(p) * primaryWeight + 255f * wWeight).toInt().coerceIn(0, 255)
        val b = (Color.blue(p) * primaryWeight + 255f * wWeight).toInt().coerceIn(0, 255)
        return Color.rgb(r, g, b)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachPillMorph(view: View, bgDrawable: GradientDrawable, fullRadius: Float, pressedRadius: Float) {
        var currentRadius = fullRadius
        var radiusAnim: ValueAnimator? = null
        fun morphRadius(target: Float, durationMs: Long, restoreFullOnEnd: Boolean) {
            radiusAnim?.cancel()
            val half = if (view.height > 0) view.height / 2f else dp(24).toFloat()
            val start = minOf(currentRadius, half)
            radiusAnim = ValueAnimator.ofFloat(start, target).apply {
                duration = durationMs
                addUpdateListener { anim ->
                    val r = anim.animatedValue as Float
                    currentRadius = r
                    bgDrawable.cornerRadius = r
                }
                if (restoreFullOnEnd) {
                    addListener(object : AnimatorListenerAdapter() {
                        private var cancelled = false
                        override fun onAnimationCancel(animation: Animator) {
                            cancelled = true
                        }
                        override fun onAnimationEnd(animation: Animator) {
                            if (!cancelled) {
                                currentRadius = fullRadius
                                bgDrawable.cornerRadius = fullRadius
                            }
                        }
                    })
                }
                start()
            }
        }
        view.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.animate().cancel()
                    v.animate()
                        .scaleX(0.95f)
                        .scaleY(0.95f)
                        .setDuration(140)
                        .setInterpolator(DecelerateInterpolator())
                        .start()
                    morphRadius(pressedRadius, 140L, restoreFullOnEnd = false)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.animate().cancel()
                    v.animate()
                        .scaleX(1f)
                        .scaleY(1f)
                        .setDuration(200)
                        .setInterpolator(OvershootInterpolator(1.4f))
                        .start()
                    val half = if (v.height > 0) v.height / 2f else dp(24).toFloat()
                    morphRadius(half, 200L, restoreFullOnEnd = true)
                }
            }
            false
        }
    }

    /**
     * Material 3 Expressive tonal pill with an optional icon (tinted to [fg]) before the label,
     * balanced optical padding, and pill-to-squircle spring touch morphing.
     * Every pill is at least a 48 dp touch target; icon-only pills are exact 48 dp circles.
     */
    private fun pill(label: String, desc: String, bg: Int, fg: Int, iconRes: Int = 0, onClick: (View) -> Unit): TextView =
        TextView(this).apply {
            text = label
            if (iconRes != 0) {
                val icon = androidx.core.content.ContextCompat.getDrawable(this@GameActivity, iconRes)?.mutate()
                icon?.setBounds(0, 0, dp(20), dp(20))
                setCompoundDrawablesRelative(icon, null, null, null)
                androidx.core.widget.TextViewCompat.setCompoundDrawableTintList(this, ColorStateList.valueOf(fg))
                compoundDrawablePadding = if (label.isEmpty()) 0 else dp(6)
            }
            contentDescription = desc
            setTextColor(fg)
            textSize = 13f
            typeface = googleSansBold
            // Google Sans's extra top/bottom font padding is uneven; without it text centres on its letters.
            includeFontPadding = false
            gravity = Gravity.CENTER
            setSingleLine(true)
            minWidth = dp(48)
            minHeight = dp(48)
            when {
                label.isEmpty() -> setPadding(dp(14), dp(14), dp(14), dp(14))
                iconRes != 0 -> setPadding(dp(14), dp(10), dp(16), dp(10))
                else -> setPadding(dp(16), dp(10), dp(16), dp(10))
            }
            val fullRadius = dp(100).toFloat()
            val bgDrawable = GradientDrawable().apply {
                cornerRadius = fullRadius
                setColor(bg)
            }
            background = bgDrawable
            attachPillMorph(this, bgDrawable, fullRadius, dp(13).toFloat())
            isClickable = true
            setOnClickListener { v -> onClick(v) }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(4) }
        }

    companion object {
        const val EXTRA_ID = "game_id"
        const val EXTRA_NAME = "game_name"
        const val EXTRA_URL = "game_url"
        const val EXTRA_EFFECTIVE_URL = "effective_url"
        const val EXTRA_LOG = "open_log"
        const val EXTRA_ELAPSED_MS = "elapsed_ms"
        const val EXTRA_OPENED_AT = "opened_at"
        const val EXTRA_SHARE_TEXT = "share_text"
        /** The result was confirmed by the player (an on-screen result they chose to log). */
        const val EXTRA_SHARE_CONFIRMED = "share_confirmed"
        /** Today's games in the hub's order: [{id, name, url, done, loggedResult}]. */
        const val EXTRA_LINEUP = "lineup"
        const val EXTRA_PLAY_ALL = "play_all"
        const val EXTRA_LOGGED_RESULT = "logged_result"
        private const val STATE_PLAY_ALL = "state_play_all"
        private const val STATE_LOGGED_RESULT = "state_logged_result"
        private const val AUTO_NEXT_SECONDS = 4
        /** Games played earlier in this player session: [{id, elapsedMs, openedAt, share}]. */
        const val EXTRA_EARLIER = "earlier_results"
        private const val STATE_GAME_ID = "state_game_id"
        private const val STATE_GAME_NAME = "state_game_name"
        private const val STATE_GAME_URL = "state_game_url"
        private const val STATE_EFFECTIVE_GAME_URL = "state_effective_game_url"
        private const val STATE_LAST_PAGE_URL = "state_last_page_url"
        private const val STATE_USER_INTERACTED = "state_user_interacted"
        private const val STATE_LINEUP = "state_lineup"
        private const val STATE_EARLIER = "state_earlier"
        private const val MAX_LINEUP = 200
        private const val STATE_OPENED_AT = "state_opened_at"
        private const val STATE_OPENED_ELAPSED = "state_opened_elapsed"
        private const val STATE_SHARE_TEXT = "state_share_text"
        private const val STATE_SHARE_CONFIRMED = "state_share_confirmed"
        private const val STATE_SHARE_AT = "state_share_at"
        private const val STATE_FOREGROUND_MS = "state_foreground_ms"
        private const val STATE_OPEN_LOG = "state_open_log"
        private const val STATE_CLIP_STAMP = "state_clip_stamp"
        private const val STATE_CLEAR_HISTORY = "state_clear_history"
        /** How long windows, other apps and downloads stay shut after the hook pressed a Share button. */
        private const val PROBE_GUARD_MS = 2_500L
        /** A found result must arrive this soon after the press. */
        private const val PROBE_ACCEPT_MS = 3_000L
        private const val PROMPT_MIN_GAP_MS = 5_000L
        /** Gives up waiting for the new game's page after this long (a load that never commits). */
        private const val SWITCH_TIMEOUT_MS = 15_000L
        /** Clip timestamps above this are wall-clock times (2001-09-09), smaller ones elapsedRealtime. */
        private const val WALL_CLOCK_MIN = 1_000_000_000_000L
        private const val MAX_COSMETIC_MESSAGE = 512 * 1024
        private const val MAX_TOKENS_PER_BATCH = 2000
        private const val MAX_FRAME_HELLOS = 64
        private const val MAX_BLOB_FRAMES = 32
        private const val MAX_DOWNLOAD_BYTES = 25 * 1024 * 1024
        /** A base64 data: URL of MAX_DOWNLOAD_BYTES, plus room for its header. */
        private const val MAX_DATA_URL_CHARS = (MAX_DOWNLOAD_BYTES + 2) / 3 * 4 + 4096
        private const val BLOB_ANSWER_TIMEOUT_MS = 15_000L
        /** A share/copy hook result counts only this soon after a real tap or key press. */
        // Long enough for games that play a 30–60s results animation before copying or sharing.
        private const val SHARE_GESTURE_WINDOW_MS = 90_000L
        private const val DOWNLOAD_GESTURE_WINDOW_MS = 15_000L
        private const val RENDERER_CRASH_WINDOW_MS = 60_000L
        private const val RENDERER_RAPID_GONE_MS = 15_000L
        private const val STATE_BAR_COLLAPSED = "state_bar_collapsed"
        /** Below this width, Collapse lives in More options and action pills use compact padding so title + Log never clip. */
        private const val COMPACT_BAR_DP = 430
        /** Below this width the shield shows only its icon, so the game title keeps some room. */
        private const val WIDE_BAR_DP = 440
        private const val BAR_SIDE_PADDING = 6
        @Volatile private var cachedGoogleSansBold: Typeface? = null
        private val sharedScriptCache = java.util.concurrent.ConcurrentHashMap<String, String>()
        private val bgIoExecutor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "dailies-game-io").apply { isDaemon = true }
        }
        private const val DOWNLOAD_TOO_BIG = "That file is too big to save (25 MB max)."
        private const val RELOADED_AFTER_CRASH = "The game page stopped and was reloaded."

        private fun scriptResponse(js: String) = WebResourceResponse(
            "application/javascript", "utf-8", 200, "OK",
            mapOf("Access-Control-Allow-Origin" to "*", "Cache-Control" to "no-store"),
            ByteArrayInputStream(js.toByteArray(Charsets.UTF_8))
        )

        private fun emptyResponse() = WebResourceResponse(
            "text/plain", "utf-8", 204, "No Content",
            mapOf("Access-Control-Allow-Origin" to "*", "Cache-Control" to "no-store"),
            ByteArrayInputStream(ByteArray(0))
        )

        /** The game player currently on screen; service-worker requests are filtered through it. */
        @Volatile private var activeFilter: WeakReference<GameActivity> = WeakReference(null)
        private val swInstalled = AtomicBoolean(false)

        /** Service workers fetch outside the page's WebViewClient; route them through the same filter. */
        private fun installServiceWorkerFilter(activity: GameActivity) {
            activeFilter = WeakReference(activity)
            if (!swInstalled.compareAndSet(false, true)) return
            if (!WebViewFeature.isFeatureSupported(WebViewFeature.SERVICE_WORKER_BASIC_USAGE) ||
                !WebViewFeature.isFeatureSupported(WebViewFeature.SERVICE_WORKER_SHOULD_INTERCEPT_REQUEST)
            ) return
            runCatching {
                ServiceWorkerControllerCompat.getInstance().setServiceWorkerClient(object : ServiceWorkerClientCompat() {
                    override fun shouldInterceptRequest(request: WebResourceRequest): WebResourceResponse? =
                        activeFilter.get()?.filterRequest(request, fromServiceWorker = true)
                })
            }
        }
        private const val MAX_UPLOADS = 10
        private val IMAGE_EXTENSIONS = setOf(".png", ".jpg", ".jpeg", ".gif", ".webp", ".heic", ".bmp")

        // Same Material 3 "Iris" dark roles used by the web UI (--md-* variables).
        private val CONTAINER = "#211E2B".toColorInt()
        private val PRIMARY = "#D3BCFF".toColorInt()
        private val ON_PRIMARY = "#381E72".toColorInt()
        private val PRIMARY_CONTAINER = "#4F378B".toColorInt()
        private val ON_PRIMARY_CONTAINER = "#EADDFF".toColorInt()
        // Light theme (Material 3 baseline light roles, as in the hub's light theme).
        private val LIGHT_CONTAINER = "#F3EDF7".toColorInt()
        private val LIGHT_PRIMARY = "#6750A4".toColorInt()
        private val LIGHT_PRIMARY_CONTAINER = "#EADDFF".toColorInt()
        private val LIGHT_ON_PRIMARY_CONTAINER = "#21005D".toColorInt()
        private val LIGHT_ON_SURFACE = "#1D1B20".toColorInt()
    }
}

/**
 * The game player's pure decisions (popups, download names, data: URLs, earlier results, intent launch),
 * free of Android types so they run in JVM unit tests.
 */
internal object GamePlayerPolicy {
    enum class PopupAction { DIALOG, EXTERNAL, BLOCK }

    const val MAX_EARLIER_SHARE_CHARS = 4000
    private val UNSAFE_INTENT_SCHEMES = setOf("file", "content", "javascript", "data", "blob", "dailies", "intent")
    private val DOWNLOAD_FILENAME_UNSAFE = Regex("""[\\/:*?"<>|]""")

    /** Hosts that are sign-in pages whatever the path. */
    private val AUTH_HOSTS = setOf(
        "accounts.google.com", "appleid.apple.com", "login.microsoftonline.com", "login.live.com",
        "id.twitch.tv", "accounts.spotify.com", "myaccount.nytimes.com", "auth.nytimes.com"
    )
    private val AUTH_HOST_PREFIXES = listOf("login.", "auth.", "accounts.", "account.", "signin.", "sso.", "id.", "oauth.")
    /** Sign-in paths on general sites: facebook.com/dialog/oauth, github.com/login/oauth, x.com/i/oauth2/…, Firebase's /__/auth/. */
    private val AUTH_PATH = Regex("(^|/)(oauth2?|__|auth|authorize|login|signin|sign-in|sso|openid-connect)(/|$)", RegexOption.IGNORE_CASE)

    fun isAuthPage(host: String?, path: String?): Boolean {
        val h = host?.lowercase(Locale.US)?.trimEnd('.').orEmpty()
        if (h.isEmpty()) return false
        if (h in AUTH_HOSTS || AUTH_HOST_PREFIXES.any { h.startsWith(it) }) return true
        return AUTH_PATH.containsMatchIn(path.orEmpty())
    }

    /**
     * Where a new window goes, once its first real address is known: the game's own site and sign-in
     * pages stay in the in-app popup; another site opens in the browser if the user tapped; otherwise
     * (a pop-up nobody asked for) it is dropped.
     */
    fun popupAction(host: String?, path: String?, gameHost: String, userGesture: Boolean): PopupAction {
        val h = host?.lowercase(Locale.US)?.trimEnd('.').orEmpty()
        if (h.isEmpty()) return PopupAction.BLOCK
        if (gameHost.isNotEmpty() && AdBlockEngine.sameSite(h, gameHost.lowercase(Locale.US))) return PopupAction.DIALOG
        if (isAuthPage(h, path)) return PopupAction.DIALOG
        return if (userGesture) PopupAction.EXTERNAL else PopupAction.BLOCK
    }

    /** Rejects dangerous URI schemes and self-package targeting when launching an `intent://` link. */
    fun isSafeIntentLaunch(scheme: String?, targetPackage: String?, selfPackage: String): Boolean {
        val s = scheme?.lowercase(Locale.US)?.trim().orEmpty()
        if (s.isEmpty() || s in UNSAFE_INTENT_SCHEMES) return false
        if (!targetPackage.isNullOrBlank() && targetPackage == selfPackage) return false
        return true
    }

    /** Derives the first-party host for a Service Worker request from Origin/Referer headers, falling back to [fallbackPageHost]. */
    fun serviceWorkerFirstPartyHost(requestHeaders: Map<String, String>?, fallbackPageHost: String?): String? {
        val headers = requestHeaders.orEmpty()
        val origin = headers.entries.firstOrNull { it.key.equals("Origin", true) }?.value
        val referer = headers.entries.firstOrNull { it.key.equals("Referer", true) }?.value
        val initiatorHost = listOfNotNull(origin, referer).firstNotNullOfOrNull { headerUrl ->
            AdBlockEngine.hostOf(headerUrl)
        }
        return initiatorHost ?: fallbackPageHost
    }

    /** Merges a switched-away game's session into [earlierResults] while bounding size and preserving accurate cycle `openedAt`. */
    fun mergeEarlierResult(
        earlierResults: JSONArray,
        id: String,
        playedMs: Long,
        opened: Long,
        share: String?,
        confirmed: Boolean = false,
        maxEntries: Int = 200
    ): JSONArray {
        val boundedShare = share?.take(MAX_EARLIER_SHARE_CHARS)
        val merged = JSONArray()
        var found = false
        for (i in 0 until earlierResults.length()) {
            val o = earlierResults.optJSONObject(i) ?: continue
            if (o.optString("id") == id) {
                found = true
                o.put("elapsedMs", o.optLong("elapsedMs") + playedMs)
                if (!boundedShare.isNullOrEmpty()) {
                    val prevShare = o.optString("share")
                    val prevOpened = o.optLong("openedAt", 0L)
                    if (prevShare.isEmpty() || (opened > 0L && (prevOpened <= 0L || opened > prevOpened))) {
                        o.put("openedAt", opened)
                    }
                    o.put("share", boundedShare)
                    o.put("confirmed", confirmed)
                } else if (opened in 1 until o.optLong("openedAt", Long.MAX_VALUE)) {
                    // The earliest opening tells the hub whether the game reset while it was being played.
                    o.put("openedAt", opened)
                }
            }
            merged.put(o)
        }
        if (!found) {
            merged.put(
                JSONObject()
                    .put("id", id)
                    .put("elapsedMs", playedMs)
                    .put("openedAt", opened)
                    .put("share", boundedShare ?: "")
                    .put("confirmed", confirmed && !boundedShare.isNullOrEmpty())
            )
        }
        if (merged.length() <= maxEntries) return merged
        val capped = JSONArray()
        for (i in (merged.length() - maxEntries) until merged.length()) {
            merged.optJSONObject(i)?.let { capped.put(it) }
        }
        return capped
    }

    /** Replaces filesystem-unsafe characters in an HTTP download filename before passing to DownloadManager/SAF. */
    fun sanitizeDownloadFilename(name: String?): String {
        val cleaned = name.orEmpty().replace(DOWNLOAD_FILENAME_UNSAFE, "_").trim()
        return if (cleaned.isEmpty() || cleaned == "." || cleaned == "..") "download" else cleaned
    }

    /** "scheme://host[:port]" of an http(s) origin string, lower-cased; null otherwise. */
    fun originOf(origin: String): String? {
        val s = origin.trim().lowercase(Locale.US)
        val sep = s.indexOf("://")
        if (sep <= 0) return null
        val scheme = s.substring(0, sep)
        if (scheme != "http" && scheme != "https") return null
        val end = s.indexOfAny(charArrayOf('/', '?', '#'), sep + 3).let { if (it < 0) s.length else it }
        val authority = s.substring(sep + 3, end).substringAfterLast('@')
        if (authority.isEmpty()) return null
        return "$scheme://$authority"
    }

    /** Origin a blob: URL belongs to ("blob:https://game.com/uuid" -> "https://game.com"). */
    fun blobOrigin(url: String): String? =
        if (url.startsWith("blob:", ignoreCase = true)) originOf(url.substring(5)) else null

    /**
     * File name from a Content-Disposition header: RFC 5987 `filename*=charset''percent-encoded`
     * first, then `filename=` (quoted or not). Path parts and control characters are removed.
     */
    fun filenameFromContentDisposition(cd: String?): String? {
        if (cd.isNullOrBlank()) return null
        Regex("filename\\*\\s*=\\s*\"?([A-Za-z0-9_-]*)'[^']*'([^\";]+)", RegexOption.IGNORE_CASE).find(cd)?.let { m ->
            val charset = runCatching { Charset.forName(m.groupValues[1].ifBlank { "UTF-8" }) }.getOrDefault(Charsets.UTF_8)
            val decoded = runCatching { String(percentDecode(m.groupValues[2].trim(), charset), charset) }.getOrNull()
            cleanFileName(decoded)?.let { return it }
        }
        Regex("(?<![*A-Za-z])filename\\s*=\\s*(?:\"([^\"]*)\"|([^;]+))", RegexOption.IGNORE_CASE).find(cd)?.let { m ->
            cleanFileName(m.groupValues[1].ifEmpty { m.groupValues[2] })?.let { return it }
        }
        return null
    }

    private fun cleanFileName(raw: String?): String? {
        val name = raw?.substringAfterLast('/')?.substringAfterLast('\\')
            ?.filter { it >= ' ' && it != '\u007F' }?.trim()?.take(120)
        return name?.takeIf { it.isNotEmpty() && it != "." && it != ".." }
    }

    class DataUrl(val mime: String, val bytes: ByteArray)

    /**
     * Decodes a data: URL to its bytes. Percent-escapes become raw bytes (so binary survives), other
     * characters are UTF-8; `;base64` payloads go through [base64] after removing escapes and spaces.
     */
    fun decodeDataUrl(url: String, base64: (String) -> ByteArray): DataUrl? {
        if (!url.startsWith("data:", ignoreCase = true)) return null
        val comma = url.indexOf(',')
        if (comma < 0) return null
        val meta = url.substring(5, comma)
        val params = meta.split(';').map { it.trim() }
        val mime = params.first().lowercase(Locale.US)
        val payload = url.substring(comma + 1)
        val bytes = if (params.drop(1).any { it.equals("base64", true) }) {
            val clean = if ('%' in payload) String(percentDecode(payload, Charsets.UTF_8), Charsets.ISO_8859_1) else payload
            val ascii = clean.filterNot { it.isWhitespace() }
            base64(ascii)
        } else {
            percentDecode(payload, Charsets.UTF_8)
        }
        return DataUrl(mime, bytes)
    }

    /** `%XX` escapes to their byte; every other character encoded in [charset]. */
    fun percentDecode(s: String, charset: Charset): ByteArray {
        val out = ByteArrayOutputStream(s.length)
        var i = 0
        val plain = StringBuilder()
        fun flushPlain() {
            if (plain.isNotEmpty()) { out.write(plain.toString().toByteArray(charset)); plain.setLength(0) }
        }
        while (i < s.length) {
            val c = s[i]
            if (c == '%' && i + 2 < s.length) {
                val hi = Character.digit(s[i + 1], 16)
                val lo = Character.digit(s[i + 2], 16)
                if (hi >= 0 && lo >= 0) {
                    flushPlain()
                    out.write(hi * 16 + lo)
                    i += 3
                    continue
                }
            }
            plain.append(c)
            i++
        }
        flushPlain()
        return out.toByteArray()
    }
}
