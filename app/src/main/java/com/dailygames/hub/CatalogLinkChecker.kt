package com.dailygames.hub

import android.content.Context
import androidx.core.content.edit
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.URI
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Occasional background link checker for the built-in catalogue of pre-suggested popular daily games
 * (`assets/known-games.js`).
 *
 * Runs automatically in the background on unmetered Wi-Fi with battery not low at most once every
 * [INTERVAL_MS] (14 days). Discovers permanent domain/path redirects or subpath 404s that heal to the
 * site root, and marks genuinely dead (404/410) sites while ignoring CDN walls (401/403/429/503) and
 * temporary login/paywall redirects. Results are persisted atomically in [FILE_NAME] for the Hub to
 * apply to `KnownGames.CATALOG`.
 */
object CatalogLinkChecker {
    private const val PREFS = "dailies_catalog_link_check"
    private const val KEY_LAST_AT = "last_at"
    private const val WORK_NAME = "dailies_catalog_link_check"
    const val FILE_NAME = "catalog_links.json"
    const val INTERVAL_MS = 14L * 24 * 60 * 60_000L
    private const val PASS_BUDGET_MS = 4L * 60_000L

    private const val UA =
        "Mozilla/5.0 (Linux; Android 17) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Mobile Safari/537.36"
    private val HEADERS = mapOf(
        "User-Agent" to UA,
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        "Accept-Language" to "en-US,en;q=0.9",
        "Upgrade-Insecure-Requests" to "1",
        "Sec-Fetch-Dest" to "document",
        "Sec-Fetch-Mode" to "navigate",
        "Sec-Fetch-Site" to "none"
    )

    private val AUTH_OR_WALL_PATH_RE = Regex(
        """(?:/|^)(?:login|log-in|signin|sign-in|signup|sign-up|auth|oauth|sso|uas|checkpoint|subscribe|subscription|paywall|consent|cookie|sorry|error|404|cdn-cgi)(?:/|$|\?)""",
        RegexOption.IGNORE_CASE
    )
    private val AUTH_QUERY_RE = Regex("""(?:^|[?&])(?:session_redirect|redirect_uri|return_to|returnUrl|next)=""", RegexOption.IGNORE_CASE)

    data class CatalogEntry(
        val key: String,
        val name: String,
        val host: String,
        val path: String,
        val url: String
    )

    data class EntryOutcome(
        val status: String,
        val url: String? = null
    )

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private fun file(ctx: Context) = File(ctx.filesDir, FILE_NAME)

    /** Schedules an occasional background WorkManager job on unmetered Wi-Fi + battery not low. */
    fun schedule(ctx: Context) {
        val req = PeriodicWorkRequestBuilder<CatalogLinkCheckWorker>(7, TimeUnit.DAYS)
            .setInitialDelay(6, TimeUnit.HOURS)
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.UNMETERED)
                    .setRequiresBatteryNotLow(true)
                    .build()
            )
            .build()
        WorkManager.getInstance(ctx).enqueueUniquePeriodicWork(WORK_NAME, ExistingPeriodicWorkPolicy.KEEP, req)
    }

    fun isDue(lastAt: Long, nowMs: Long): Boolean =
        lastAt <= 0L || nowMs < lastAt || nowMs - lastAt >= INTERVAL_MS - 60 * 60_000L

    /** Extracts the `CATALOG` entries from `assets/known-games.js` (supporting single- and double-quoted strings). */
    fun parseCatalogJs(js: String): List<CatalogEntry> {
        val marker = "const CATALOG = ["
        val start = js.indexOf(marker)
        if (start < 0) return emptyList()
        val arrayStart = start + marker.length
        val out = ArrayList<CatalogEntry>()
        val seen = HashSet<String>()
        var bracketDepth = 1
        var braceDepth = 0
        var objStart = -1
        var quoteChar = '\u0000'
        var escaped = false
        var i = arrayStart
        while (i < js.length) {
            val ch = js[i]
            if (quoteChar != '\u0000') {
                if (escaped) {
                    escaped = false
                } else if (ch == '\\') {
                    escaped = true
                } else if (ch == quoteChar) {
                    quoteChar = '\u0000'
                }
                i += 1
                continue
            }
            if (ch == '/' && i + 1 < js.length) {
                val next = js[i + 1]
                if (next == '/') {
                    val nl = js.indexOf('\n', i + 2)
                    i = if (nl < 0) js.length else nl + 1
                    continue
                } else if (next == '*') {
                    val endComment = js.indexOf("*/", i + 2)
                    i = if (endComment < 0) js.length else endComment + 2
                    continue
                }
            }
            when (ch) {
                '\'', '"' -> quoteChar = ch
                '[' -> bracketDepth += 1
                ']' -> {
                    bracketDepth -= 1
                    if (bracketDepth == 0) break
                }
                '{' -> {
                    if (braceDepth == 0) objStart = i
                    braceDepth += 1
                }
                '}' -> {
                    braceDepth -= 1
                    if (braceDepth == 0 && objStart >= 0) {
                        val block = js.substring(objStart, i + 1)
                        parseEntryBlock(block)?.let { entry ->
                            if (seen.add(entry.key)) out += entry
                        }
                        objStart = -1
                    }
                }
            }
            i += 1
        }
        return out
    }

    private val HOST_FIELD_RE = Regex("""\bhost\s*:\s*(?:'((?:\\.|[^'\\])*)'|"((?:\\.|[^"\\])*)")""")
    private val PATH_FIELD_RE = Regex("""\bpath\s*:\s*(?:'((?:\\.|[^'\\])*)'|"((?:\\.|[^"\\])*)")""")
    private val URL_FIELD_RE = Regex("""\burl\s*:\s*(?:'((?:\\.|[^'\\])*)'|"((?:\\.|[^"\\])*)")""")
    private val NAME_FIELD_RE = Regex("""\bname\s*:\s*(?:'((?:\\.|[^'\\])*)'|"((?:\\.|[^"\\])*)")""")
    private val ALSO_ARRAY_RE = Regex("""\balso\s*:\s*\[(?:[^\]'"]|'(?:\\.|[^'\\])*'|"(?:\\.|[^"\\])*")*]""")

    private fun extractJsStringField(re: Regex, block: String): String {
        val m = re.find(block) ?: return ""
        val raw = if (m.groups[1] != null) m.groupValues[1] else m.groupValues[2]
        return raw
            .replace("\\'", "'")
            .replace("\\\"", "\"")
            .replace("\\\\", "\\")
            .trim()
    }

    private fun parseEntryBlock(rawBlock: String): CatalogEntry? {
        // Strip nested `also: [{ host: '...', path: '...' }]` so top-level host/path match the entry itself.
        val block = ALSO_ARRAY_RE.replace(rawBlock, "")
        val host = extractJsStringField(HOST_FIELD_RE, block)
        if (host.isEmpty()) return null
        val path = extractJsStringField(PATH_FIELD_RE, block)
        val explicitUrl = extractJsStringField(URL_FIELD_RE, block)
        val name = extractJsStringField(NAME_FIELD_RE, block)
        val url = explicitUrl.ifEmpty { "https://$host${path.ifEmpty { "/" }}" }
        val key = "$host$path"
        return CatalogEntry(key = key, name = name, host = host, path = path, url = url)
    }

    fun isAuthOrWallUrl(url: String): Boolean {
        val u = runCatching { URI(url) }.getOrNull() ?: return true
        val path = u.rawPath.orEmpty()
        val query = u.rawQuery.orEmpty()
        return AUTH_OR_WALL_PATH_RE.containsMatchIn(path) || AUTH_QUERY_RE.containsMatchIn(query)
    }

    private val PARKED_PAGE_RE = Regex(
        """(?:domain is for sale|buy this domain|this domain may be for sale|domain parking|sedoparking|hugedomains|godaddy\.com/forsale|afternic\.com|dan\.com/buy-domain)""",
        RegexOption.IGNORE_CASE
    )

    fun looksLikeParkedDomain(body: String): Boolean =
        body.isNotEmpty() && PARKED_PAGE_RE.containsMatchIn(body.take(20_000))

    private fun normalizeComparableUrl(url: String): String {
        val u = runCatching { URI(url.trim()) }.getOrNull() ?: return url.trim()
        val scheme = (u.scheme ?: "https").lowercase(Locale.US)
        val host = (u.host ?: "").lowercase(Locale.US).removePrefix("www.")
        val path = (u.rawPath ?: "/").trimEnd('/').ifEmpty { "/" }
        val query = u.rawQuery?.takeIf { it.isNotEmpty() }?.let { "?$it" }.orEmpty()
        return "$scheme://$host$path$query"
    }

    private val DAILY_PATH_RE = Regex(
        """(?:/\d{4}[-/]\d{2}[-/]\d{2}(?:/|$)|/\d{4}/\d{2}/|/(?:puzzle|day|game|daily|archive)[/-]?\d{2,}(?:/|$))""",
        RegexOption.IGNORE_CASE
    )

    /**
     * Pure classification of a single catalogue entry's HTTP check (and optional root fallback when a
     * subpath 404s). Returns an [EntryOutcome] ("ok", "moved", "dead", or "skip" on transient/blocked responses).
     */
    fun evaluateEntry(
        entry: CatalogEntry,
        multiGameHosts: Set<String> = emptySet(),
        fetch: (String) -> SafeHttp.Response?
    ): EntryOutcome {
        val resp = fetch(entry.url) ?: return EntryOutcome("skip")
        if (resp.code == 401 || resp.code == 403 || resp.code == 429 || resp.code == 503) {
            return EntryOutcome("skip")
        }
        if (resp.code == 404 || resp.code == 410) {
            val hostLower = entry.host.lowercase(Locale.US)
            if (hostLower !in multiGameHosts) {
                val rootUrl = "https://${entry.host}/"
                if (normalizeComparableUrl(entry.url) != normalizeComparableUrl(rootUrl)) {
                    val rootResp = fetch(rootUrl)
                    if (rootResp != null && rootResp.code in 200..299) {
                        val rootBody = String(rootResp.body, Charsets.UTF_8)
                        val target = rootResp.finalUrl.ifBlank { rootUrl }
                        val targetPath = runCatching { URI(target).rawPath.orEmpty() }.getOrDefault("")
                        if (target.startsWith("https://", true) &&
                            !WebsiteScraper.looksLikeBotChallenge(rootBody) &&
                            !looksLikeParkedDomain(rootBody) &&
                            !isAuthOrWallUrl(target) &&
                            !DAILY_PATH_RE.containsMatchIn(targetPath)
                        ) {
                            return EntryOutcome("moved", target)
                        }
                    }
                }
            }
            return EntryOutcome("dead")
        }
        if (resp.code !in 200..299) return EntryOutcome("skip")

        val body = String(resp.body, Charsets.UTF_8)
        if (WebsiteScraper.looksLikeBotChallenge(body)) return EntryOutcome("skip")
        if (looksLikeParkedDomain(body)) return EntryOutcome("dead")

        val finalUrl = resp.finalUrl.trim()
        if (!finalUrl.startsWith("https://", true) || isAuthOrWallUrl(finalUrl)) {
            return EntryOutcome("ok")
        }
        val origNorm = normalizeComparableUrl(entry.url)
        val finalNorm = normalizeComparableUrl(finalUrl)
        if (origNorm == finalNorm) return EntryOutcome("ok")

        val hostLower = entry.host.lowercase(Locale.US)
        val origPath = runCatching { URI(entry.url).rawPath.orEmpty().trimEnd('/').ifEmpty { "/" } }.getOrDefault("/")
        val finalPath = runCatching { URI(finalUrl).rawPath.orEmpty().trimEnd('/').ifEmpty { "/" } }.getOrDefault("/")
        val finalHost = runCatching { URI(finalUrl).host.orEmpty().lowercase(Locale.US).removePrefix("www.") }.getOrDefault("")
        val sameHostSubpathToRoot = hostLower in multiGameHosts &&
            finalHost == hostLower.removePrefix("www.") &&
            origPath.length > 1 && finalPath == "/"
        if (sameHostSubpathToRoot || DAILY_PATH_RE.containsMatchIn(finalPath)) {
            return EntryOutcome("ok")
        }

        // Adopt a new URL only when all redirect hops were permanent (301/308), ignoring transient 302s.
        if (resp.allPermanentRedirects) {
            return EntryOutcome("moved", finalUrl)
        }
        return EntryOutcome("ok")
    }

    private const val KEY_CURSOR = "cursor"
    private const val MAX_ENTRIES_PER_PASS = 160

    @Synchronized
    fun run(
        ctx: Context,
        force: Boolean = false,
        nowMs: Long = System.currentTimeMillis(),
        entriesOverride: List<CatalogEntry>? = null,
        fetch: (String) -> SafeHttp.Response? = { url ->
            SafeHttp.get(url, headers = HEADERS, maxBytes = 16 * 1024, deadlineMs = 10_000)
        },
        isActive: () -> Boolean = { true }
    ): Int {
        if (!isActive()) return 0
        val sp = prefs(ctx)
        if (!force && !isDue(sp.getLong(KEY_LAST_AT, 0L), nowMs)) return 0

        val allEntries = entriesOverride ?: runCatching {
            ctx.assets.open("known-games.js").bufferedReader(Charsets.UTF_8).use { parseCatalogJs(it.readText()) }
        }.getOrDefault(emptyList())
        if (allEntries.isEmpty()) return 0

        val multiGameHosts = allEntries.groupingBy { it.host.lowercase(Locale.US) }
            .eachCount()
            .filterValues { it > 1 }
            .keys

        val startCursor = if (entriesOverride != null) 0 else (sp.getInt(KEY_CURSOR, 0).coerceAtLeast(0) % allEntries.size)
        val batchSize = if (entriesOverride != null) allEntries.size else minOf(MAX_ENTRIES_PER_PASS, allEntries.size)
        val batch = ArrayList<CatalogEntry>(batchSize)
        for (i in 0 until batchSize) {
            batch += allEntries[(startCursor + i) % allEntries.size]
        }

        val previous = readUpdatesObject(ctx)
        val validKeys = allEntries.mapTo(HashSet(allEntries.size * 2)) { it.key }
        val updates = JSONObject()
        val prevKeys = previous.keys()
        while (prevKeys.hasNext()) {
            val k = prevKeys.next()
            if (k in validKeys) {
                previous.optJSONObject(k)?.let { updates.put(k, JSONObject(it.toString())) }
            }
        }

        val pool = Executors.newFixedThreadPool(minOf(4, batch.size))
        val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(PASS_BUDGET_MS)
        var checked = 0
        try {
            val futures = batch.map { entry ->
                pool.submit(Callable {
                    if (!isActive() || System.nanoTime() > deadlineNs) null
                    else entry.key to runCatching { evaluateEntry(entry, multiGameHosts, fetch) }.getOrDefault(EntryOutcome("skip"))
                })
            }
            for (f in futures) {
                val remMs = TimeUnit.NANOSECONDS.toMillis(deadlineNs - System.nanoTime())
                if (remMs <= 0L || !isActive()) {
                    f.cancel(true)
                    continue
                }
                val pair = runCatching { f.get(minOf(20_000L, remMs), TimeUnit.MILLISECONDS) }.getOrNull() ?: continue
                checked += 1
                val (key, outcome) = pair
                when (outcome.status) {
                    "moved" -> if (!outcome.url.isNullOrBlank()) {
                        updates.put(key, JSONObject().put("status", "moved").put("url", outcome.url))
                    }
                    "dead" -> updates.put(key, JSONObject().put("status", "dead"))
                    "skip" -> {
                        // Leave any existing override untouched.
                    }
                    "ok" -> {
                        // Healthy at its bundled address: drop any stale override.
                        updates.remove(key)
                    }
                }
            }
        } finally {
            pool.shutdownNow()
        }
        if (!isActive() || checked == 0) return 0

        val payload = JSONObject()
            .put("checkedAt", nowMs)
            .put("updates", updates)
        val f = file(ctx)
        val tmp = File(f.parentFile, "$FILE_NAME.tmp")
        tmp.writeText(payload.toString())
        if (!tmp.renameTo(f)) {
            f.writeText(payload.toString())
            tmp.delete()
        }
        sp.edit {
            putLong(KEY_LAST_AT, nowMs)
            if (entriesOverride == null) {
                putInt(KEY_CURSOR, (startCursor + checked.coerceAtLeast(1)) % allEntries.size)
            }
        }
        HubActivity.notifyCatalogLinksUpdated(payload.toString())
        return updates.length()
    }

    private fun readUpdatesObject(ctx: Context): JSONObject = runCatching {
        val raw = file(ctx).takeIf { it.exists() }?.readText().orEmpty()
        if (raw.isEmpty()) JSONObject() else JSONObject(raw).optJSONObject("updates") ?: JSONObject()
    }.getOrDefault(JSONObject())

    /** Stored JSON (`{checkedAt, updates: {...}}`), or `""` when no background pass has saved anything yet. */
    fun readJson(ctx: Context): String = runCatching {
        file(ctx).takeIf { it.exists() }?.readText().orEmpty()
    }.getOrDefault("")
}

class CatalogLinkCheckWorker(appContext: Context, params: WorkerParameters) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        if (!isActive) return@withContext Result.success()
        runCatching { CatalogLinkChecker.run(applicationContext, isActive = { isActive }) }
            .onFailure { runCatching { CrashLog.append(applicationContext, "Catalogue link check failed: ${it.javaClass.simpleName}") } }
        Result.success()
    }
}
