package com.dailygames.hub

import android.content.Context
import android.graphics.BitmapFactory
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URI
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Settings → Data & Backup → Check links & icons, and Storage (1.8.0).
 *
 * - [checkLinks]: does each game's page still load? Gone (404/410), erroring, unreachable, moved to
 *   another site, or blocked by a bot check.
 * - [refreshIcons]: looks for the sharpest icon each site offers (apple-touch-icon, the page's own
 *   icon, the site's /apple-touch-icon.png) and keeps it only if it's bigger than the current one.
 * - [storageInfo] / [clearStorage]: the caches Dailies keeps, by kind.
 */
object GameHealth {
    private const val UA = "Mozilla/5.0 (Linux; Android 17) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Mobile Safari/537.36"
    private val BROWSER_HEADERS = mapOf(
        "User-Agent" to UA,
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        "Accept-Language" to "en-US,en;q=0.9",
        "Upgrade-Insecure-Requests" to "1",
        "Sec-Fetch-Dest" to "document",
        "Sec-Fetch-Mode" to "navigate",
        "Sec-Fetch-Site" to "none",
        "Sec-Fetch-User" to "?1"
    )
    private val DEAD_TITLE_RE = Regex(
        """^(?:404\b|410\b|page not found\b|not found\b|error 404\b)|domain\b[^.\n]{0,30}\bparked|domain is for sale|this site can'?t be reached|account suspended|suspended domain""",
        RegexOption.IGNORE_CASE
    )
    private val HTML_TITLE_RE = Regex("""<title[^>]*>([\s\S]*?)</title>""", RegexOption.IGNORE_CASE)

    data class Game(val id: String, val url: String, val icon: String)

    fun parseGames(json: String): List<Game> = runCatching {
        val arr = JSONArray(json)
        (0 until minOf(arr.length(), 300)).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val url = o.optString("url")
            if (!url.startsWith("http://", true) && !url.startsWith("https://", true)) null
            else Game(o.optString("id"), url, o.optString("icon"))
        }
    }.getOrDefault(emptyList())

    private const val PASS_DEADLINE_MS = 60_000L

    private fun <T> inParallel(items: List<Game>, passBudgetMs: Long = PASS_DEADLINE_MS, work: (Game) -> T): List<T?> {
        if (items.isEmpty()) return emptyList()
        val pool = Executors.newFixedThreadPool(minOf(4, items.size))
        val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(passBudgetMs)
        return try {
            val futures = items.map { g -> pool.submit(Callable { runCatching { work(g) }.getOrNull() }) }
            futures.map { f ->
                val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNs - System.nanoTime())
                if (remainingMs <= 0L) {
                    f.cancel(true)
                    null
                } else {
                    runCatching { f.get(minOf(25_000L, remainingMs), TimeUnit.MILLISECONDS) }.getOrNull()
                }
            }
        } finally {
            pool.shutdownNow()
        }
    }

    // ---- Dead links ----

    /** Pure: what a fetch result means for a game link. */
    fun classify(
        originalUrl: String,
        code: Int?,
        finalUrl: String?,
        botCheck: Boolean,
        allPermanentRedirects: Boolean = true
    ): Pair<String, String?> {
        if (code == null) return "unreachable" to null
        if (botCheck || code == 401 || code == 403 || code == 429) return "blocked" to null
        if (code == 404 || code == 410) return "dead" to null
        if (code >= 400) return "error" to null
        val fromHost = siteOf(originalUrl)
        val toHost = finalUrl?.let { siteOf(it) }
        val fromSite = fromHost?.let { AdBlockEngine.siteOf(it).ifBlank { it } }
        val toSite = toHost?.let { AdBlockEngine.siteOf(it).ifBlank { it } }
        if (allPermanentRedirects && finalUrl != null && !CatalogLinkChecker.isAuthOrWallUrl(finalUrl) &&
            toSite != null && fromSite != null && toSite != fromSite
        ) {
            return "moved" to finalUrl
        }
        return "ok" to null
    }

    /**
     * Pure: classifies a [PageRenderer] result when plain HTTP was blocked by a CDN (e.g. Cloudflare 403
     * on `fe-guess.com` while the real Chromium WebView loads the game normally). Returns null if the
     * rendered page is empty or is itself a bot challenge.
     */
    fun classifyRendered(originalUrl: String, rendered: JSONObject?): Pair<String, String?>? {
        if (rendered == null) return null
        val title = rendered.optString("title").trim()
        val text = rendered.optString("text").trim()
        if (WebsiteScraper.looksLikeBotChallenge(title) || WebsiteScraper.looksLikeBotChallenge(text)) return null
        val metaCount = rendered.optJSONObject("meta")?.length() ?: 0
        if (title.isEmpty() && text.length < 40 && metaCount == 0) return null
        if (title.isNotEmpty() && DEAD_TITLE_RE.containsMatchIn(title)) return "dead" to null
        val finalUrl = rendered.optString("url").takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) }
            ?: originalUrl
        return classify(originalUrl, 200, finalUrl, false)
    }

    /** The site of a URL without leading "www." or "m.". */
    fun siteOf(url: String): String? = runCatching {
        URI(url).host?.lowercase(Locale.US)?.removePrefix("www.")?.removePrefix("m.")
    }.getOrNull()

    fun checkLinks(json: String, renderFallback: ((String) -> JSONObject?)? = null): String {
        val games = parseGames(json)
        val results = inParallel(games) { g ->
            val resp = SafeHttp.get(
                g.url,
                BROWSER_HEADERS,
                maxBytes = 64 * 1024,
                deadlineMs = 12_000
            )
            val bodyText = if (resp != null && resp.code in 200..299) String(resp.body, Charsets.UTF_8) else ""
            val bot = bodyText.isNotEmpty() && WebsiteScraper.looksLikeBotChallenge(bodyText)
            val softDead = !bot && bodyText.isNotEmpty() && run {
                val title = HTML_TITLE_RE.find(bodyText)?.groupValues?.get(1)?.let { WebsiteScraper.decodeHtmlEntities(it).trim() }.orEmpty()
                title.isNotEmpty() && DEAD_TITLE_RE.containsMatchIn(title)
            }
            // A 403/503 from a bot wall still means the site is there.
            val wall = resp != null && resp.code in setOf(403, 503) && (resp.headers["server"].orEmpty().contains("cloudflare", true) || resp.headers.containsKey("cf-ray"))
            val (status, moved) = if (softDead) {
                "dead" to null
            } else {
                classify(g.url, resp?.code, resp?.finalUrl, bot || wall, resp?.allPermanentRedirects ?: true)
            }
            JSONObject().put("id", g.id).put("status", status).put("code", resp?.code ?: 0).apply { if (moved != null) put("finalUrl", moved) }
        }
        val out = JSONArray()
        val renderDeadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(24_000L)
        results.forEachIndexed { i, r ->
            var item = r ?: JSONObject().put("id", games[i].id).put("status", "skipped").put("code", 0)
            val status = item.optString("status")
            if (renderFallback != null && (status == "blocked" || status == "unreachable") && System.nanoTime() < renderDeadlineNs) {
                val rendered = runCatching { renderFallback(games[i].url) }.getOrNull()
                val recovered = classifyRendered(games[i].url, rendered)
                if (recovered != null) {
                    val (newStatus, moved) = recovered
                    item = JSONObject()
                        .put("id", games[i].id)
                        .put("status", newStatus)
                        .put("code", if (newStatus == "dead") 404 else 200)
                        .apply { if (moved != null) put("finalUrl", moved) }
                }
            }
            out.put(item)
        }
        return out.toString()
    }

    // ---- Icons ----

    /** Pixel width of an image (valid SVG counts as large: it scales), or 0 if it can't be read. */
    fun iconWidth(bytes: ByteArray, mime: String): Int {
        if (bytes.isEmpty()) return 0
        if (mime.contains("svg", ignoreCase = true)) {
            val head = String(bytes, 0, minOf(bytes.size, 2048), Charsets.UTF_8)
            return if (head.contains("<svg", ignoreCase = true) && FaviconCache.isSafeSvg(bytes)) 512 else 0
        }
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        return maxOf(0, minOf(opts.outWidth, opts.outHeight))
    }

    /** Decodes a `data:<mime>;base64,<payload>` string from [PageRenderer]'s `iconData`. */
    fun decodeIconDataUrl(
        dataUrl: String,
        b64Decode: (String) -> ByteArray = { android.util.Base64.decode(it, android.util.Base64.DEFAULT) }
    ): Pair<ByteArray, String>? {
        if (!dataUrl.startsWith("data:", ignoreCase = true)) return null
        val comma = dataUrl.indexOf(',')
        if (comma <= 5) return null
        val header = dataUrl.substring(5, comma)
        if (!header.contains(";base64", ignoreCase = true)) return null
        val rawMime = header.substringBefore(';').trim().lowercase(Locale.US)
        val bytes = runCatching { b64Decode(dataUrl.substring(comma + 1).trim()) }.getOrNull()
            ?: return null
        if (bytes.isEmpty()) return null
        val mime = if (rawMime.startsWith("image/")) rawMime else FaviconCache.sniffMime(bytes)
        if (!mime.startsWith("image/")) return null
        if (mime.contains("svg") && !FaviconCache.isSafeSvg(bytes)) return null
        return bytes to mime
    }

    /** Pure: the best candidate, if it beats the current icon's size. */
    fun pickBetter(currentWidth: Int, candidates: List<Pair<String, Int>>): String? {
        val best = candidates.filter { it.second > 0 }.maxByOrNull { it.second } ?: return null
        return if (best.second > currentWidth) best.first else null
    }

    fun isGoogleS2Fallback(url: String): Boolean = url.contains("google.com/s2/favicons", ignoreCase = true)

    fun originOf(url: String): String? = runCatching {
        val u = URI(url)
        val scheme = u.scheme?.lowercase(Locale.US) ?: return@runCatching null
        val host = u.host ?: return@runCatching null
        val defaultPort = if (scheme == "https") 443 else 80
        val portPart = if (u.port > 0 && u.port != defaultPort) ":${u.port}" else ""
        "$scheme://$host$portPart"
    }.getOrNull()

    /** Caches `iconData` from [PageRenderer] into [cache] if present and returns `(url, width)`. */
    fun cacheRenderedIcon(
        rendered: JSONObject?,
        cache: FaviconCache?,
        b64Decode: (String) -> ByteArray = { android.util.Base64.decode(it, android.util.Base64.DEFAULT) }
    ): Pair<String, Int>? {
        val iconObj = rendered?.optJSONObject("iconData") ?: return null
        val url = iconObj.optString("url").trim()
        if (!url.startsWith("http://", true) && !url.startsWith("https://", true)) return null
        val (bytes, mime) = decodeIconDataUrl(iconObj.optString("dataUrl"), b64Decode) ?: return null
        val w = iconWidth(bytes, mime)
        if (w <= 0) return null
        cache?.put(url, bytes, mime)
        return url to w
    }

    fun refreshIcons(
        json: String,
        cache: FaviconCache?,
        renderFallback: ((String) -> JSONObject?)? = null
    ): String {
        val games = parseGames(json)
        fun measureAndStore(url: String): Int {
            val cachedIcon = cache?.takeIf { it.isCached(url) }?.load(url)
            if (cachedIcon != null) return iconWidth(cachedIcon.bytes, cachedIcon.mimeType)
            val downloaded = FaviconCache.download(url) ?: return 0
            val (b, m) = downloaded
            val w = iconWidth(b, m)
            if (w > 0) cache?.put(url, b, m)
            return w
        }
        data class PassOne(val game: Game, val currentWidth: Int, val scrapedIcon: String, val ok: Boolean)
        val firstPass = inParallel(games) { g ->
            val isS2 = isGoogleS2Fallback(g.icon)
            val current = if (g.icon.startsWith("http", true) && !isS2) measureAndStore(g.icon) else 0
            val scrapeRes = runCatching { WebsiteScraper.fetchAndScrape(g.url, fetchExtras = false) }.getOrNull()
            val scraped = scrapeRes?.optJSONObject("parsed")?.optString("faviconUrl").orEmpty()
            PassOne(g, current, scraped, scrapeRes?.optBoolean("ok", false) == true)
        }
        val renderDeadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(24_000L)
        val out = JSONArray()
        firstPass.forEachIndexed { idx, p1 ->
            val g = p1?.game ?: games[idx]
            val current = p1?.currentWidth ?: 0
            var scraped = p1?.scrapedIcon.orEmpty()
            var renderedIconPair: Pair<String, Int>? = null
            if (renderFallback != null && p1?.ok != true && System.nanoTime() < renderDeadlineNs) {
                val rendered = runCatching { renderFallback(g.url) }.getOrNull()
                if (rendered != null) {
                    renderedIconPair = cacheRenderedIcon(rendered, cache)
                    val renderedIcon = rendered.optString("icon").trim()
                    if (scraped.isBlank() || isGoogleS2Fallback(scraped)) {
                        if (renderedIcon.startsWith("http://", true) || renderedIcon.startsWith("https://", true)) {
                            scraped = renderedIcon
                        } else if (renderedIcon.isNotBlank()) {
                            WebsiteScraper.resolveUrl(rendered.optString("url").ifBlank { g.url }, renderedIcon)?.let { scraped = it }
                        }
                    }
                }
            }
            val origin = originOf(g.url)
            val candidateUrls = listOfNotNull(
                renderedIconPair?.first,
                scraped.takeIf { it.startsWith("http", true) && !isGoogleS2Fallback(it) },
                origin?.let { "$it/apple-touch-icon.png" }
            ).distinct().filter { it != g.icon }
            val candidates = candidateUrls.map { u ->
                val w = if (renderedIconPair?.first == u) renderedIconPair.second else measureAndStore(u)
                u to w
            }
            val better = pickBetter(current, candidates)
            if (better != null && current > 0) cache?.forget(g.icon)
            out.put(JSONObject().put("id", g.id).apply { if (better != null) put("icon", better) })
        }
        return out.toString()
    }

    // ---- Storage ----

    private fun size(f: File): Long = when {
        !f.exists() -> 0L
        f.isFile -> f.length()
        else -> f.listFiles()?.sumOf { size(it) } ?: 0L
    }

    private fun tempFiles(ctx: Context): List<File> =
        listOf(File(ctx.cacheDir, "shared")) + (ctx.cacheDir.listFiles()?.filter { it.isFile && it.name.startsWith("pending_") } ?: emptyList())

    private val OWN_CACHE_DIRS = setOf("pagecache", "updates", "shared")

    /** Bytes by kind: pages, icons, web (the WebView's own cache), updates, temp; and data (your games). */
    fun storageInfo(ctx: Context): String {
        val pages = size(File(ctx.cacheDir, "pagecache"))
        val updates = size(File(ctx.cacheDir, "updates"))
        val temp = tempFiles(ctx).sumOf { size(it) }
        val web = (ctx.cacheDir.listFiles() ?: emptyArray()).filter { !(it.isDirectory && it.name in OWN_CACHE_DIRS) && !(it.isFile && it.name.startsWith("pending_")) }.sumOf { size(it) }
        val icons = size(File(ctx.filesDir, "favicons"))
        val data = size(File(ctx.filesDir, HubStateStore.FILE_NAME))
        val parts = JSONObject().put("pages", pages).put("icons", icons).put("web", web).put("updates", updates).put("temp", temp)
        return JSONObject().put("parts", parts).put("data", data).toString()
    }

    /** Clears the chosen kinds (not "web": the caller clears the WebView cache on the main thread). */
    fun clearFiles(ctx: Context, kinds: Set<String>) {
        if ("pages" in kinds || "web" in kinds) GamePrewarmer.clearWarmedState()
        if ("pages" in kinds) PageCache.clearAll(ctx)
        if ("icons" in kinds) File(ctx.filesDir, "favicons").listFiles()?.forEach { it.deleteRecursively() }
        if ("updates" in kinds) UpdateInstaller.clearDownloads(ctx)
        if ("temp" in kinds) tempFiles(ctx).forEach { it.deleteRecursively() }
        if ("web" in kinds) {
            // What WebView.clearCache leaves: anything else in the cache folder that isn't Dailies' own.
            (ctx.cacheDir.listFiles() ?: emptyArray()).filter {
                !(it.isDirectory && (it.name in OWN_CACHE_DIRS || it.name == "WebView" || it.name == "org.chromium.android_webview")) &&
                    !(it.isFile && it.name.startsWith("pending_"))
            }.forEach { it.deleteRecursively() }
        }
    }

    fun totalOf(json: String, kinds: Set<String>): Long = runCatching {
        val parts = JSONObject(json).getJSONObject("parts")
        kinds.sumOf { parts.optLong(it, 0L) }
    }.getOrDefault(0L)
}
