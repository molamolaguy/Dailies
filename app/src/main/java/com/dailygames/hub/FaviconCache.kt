package com.dailygames.hub

import java.io.File
import java.io.FileOutputStream
import java.net.URI
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/**
 * Stores game icons on the device so the hub shows them instantly and offline.
 *
 * The hub requests icons as `https://favicon.dailes.invalid/?src=<original url>`; HubActivity's
 * WebViewClient intercepts that host (it never reaches the network) and answers from [load]. `.invalid`
 * is a reserved TLD, so the address can never belong to a real site.
 *
 * - Downloads go through [SafeHttp] (public hosts only, short deadline, size cap).
 * - Failed downloads are remembered for [FAILURE_BACKOFF_MS] so dead icons don't tie up the WebView.
 * - Icons older than [MAX_AGE_MS] are still served instantly but refreshed in the background.
 * - The cache is capped at [MAX_CACHE_BYTES]; the least recently used icons are evicted.
 */
class FaviconCache(
    private val dir: File,
    private val fetcher: (String) -> Pair<ByteArray, String>? = ::download,
    private val clock: () -> Long = System::currentTimeMillis,
    private val isOnline: () -> Boolean = { true }
) {
    data class Icon(val bytes: ByteArray, val mimeType: String)

    private val locks = Array(64) { Any() }
    private val trimLock = Any()
    private val downloadSem = Semaphore(2)
    private val failures = ConcurrentHashMap<String, Long>()
    private val lastUsedAt = ConcurrentHashMap<String, Long>()
    private val lastDiskTouchAt = ConcurrentHashMap<String, Long>()
    private val refresher = Executors.newSingleThreadExecutor { r -> Thread(r, "favicon-refresh").apply { isDaemon = true } }

    private fun lockForKey(key: String): Any = locks[(key.hashCode() and 0x7fffffff) % locks.size]

    /** Stops the background refresh executor (e.g. from HubActivity.onDestroy). */
    fun shutdown() {
        refresher.shutdownNow()
    }

    /** Clears in-memory failure cooldowns and access timestamps (e.g. after clearing icon files). */
    fun clearMemoryState() {
        failures.clear()
        lastUsedAt.clear()
        lastDiskTouchAt.clear()
    }

    /** Returns the cached icon, downloading and saving it first if needed; null if unavailable. */
    fun load(sourceUrl: String): Icon? {
        if (!isFetchable(sourceUrl)) return null
        val normalized = normalizeUrl(sourceUrl)
        val key = keyFor(normalized)
        var savedNew = false
        val icon = synchronized(lockForKey(key)) {
            readCached(key)?.let { cached ->
                if (clock() - dataFile(key).lastModified() > MAX_AGE_MS) refreshLater(normalized, key)
                return@synchronized cached
            }
            val failedAt = failures[key]
            if (failedAt != null && clock() - failedAt < FAILURE_BACKOFF_MS) return@synchronized null
            if (!runCatching { downloadSem.tryAcquire(2_500L, TimeUnit.MILLISECONDS) }.getOrDefault(false)) {
                return@synchronized null
            }
            val fetched = try {
                fetchAndStore(normalized, key)
            } finally {
                downloadSem.release()
            }
            if (fetched == null) {
                if (isOnline()) failures[key] = clock()
            } else {
                failures.remove(key)
                savedNew = true
            }
            fetched
        }
        if (savedNew) trimAsync()
        return icon
    }

    /** Drops the saved copy so the next request downloads it again (Refresh icons, 1.8.0). */
    fun forget(sourceUrl: String) {
        if (!isFetchable(sourceUrl)) return
        val key = keyFor(normalizeUrl(sourceUrl))
        synchronized(lockForKey(key)) {
            failures.remove(key)
            lastUsedAt.remove(key)
            lastDiskTouchAt.remove(key)
            dataFile(key).delete()
            File(dir, "$key.type").delete()
            File(dir, "$key.used").delete()
            File(dir, "$key.img.tmp").delete()
        }
    }

    fun isCached(sourceUrl: String): Boolean = isFetchable(sourceUrl) && dataFile(keyFor(normalizeUrl(sourceUrl))).exists()

    /** Stores validated icon bytes directly into the cache (e.g. fetched via [PageRenderer] on CDN-walled sites). */
    fun put(sourceUrl: String, bytes: ByteArray, rawMime: String): Boolean {
        if (!isFetchable(sourceUrl) || bytes.isEmpty() || bytes.size > MAX_BYTES) return false
        val declared = rawMime.substringBefore(';').trim().lowercase(Locale.US)
        val sniffed = sniffMime(bytes)
        if (sniffed.isEmpty()) return false
        val mime = if (declared.startsWith("image/") && (!declared.contains("svg") || sniffed.contains("svg"))) declared else sniffed
        if (mime.contains("svg") && !isSafeSvg(bytes)) return false
        val key = keyFor(normalizeUrl(sourceUrl))
        synchronized(lockForKey(key)) {
            failures.remove(key)
            save(key, bytes, mime)
        }
        trimAsync()
        return true
    }

    private fun fetchAndStore(sourceUrl: String, key: String): Icon? {
        val fetched = runCatching { fetcher(sourceUrl) }.getOrNull() ?: return null
        val (bytes, rawMime) = fetched
        val declared = rawMime.substringBefore(';').trim().lowercase(Locale.US)
        if (bytes.isEmpty() || bytes.size > MAX_BYTES || !declared.startsWith("image/")) return null
        val sniffed = sniffMime(bytes)
        if (sniffed.isEmpty()) return null
        val mime = if (declared.contains("svg") && !sniffed.contains("svg")) return null else declared
        if (mime.contains("svg") && !isSafeSvg(bytes)) return null
        save(key, bytes, mime)
        return Icon(bytes, mime)
    }

    private fun refreshLater(sourceUrl: String, key: String) {
        val failedAt = failures[key]
        if (failedAt != null && clock() - failedAt < FAILURE_BACKOFF_MS) return
        runCatching {
            refresher.execute {
                var savedNew = false
                synchronized(lockForKey(key)) {
                    val prevFail = failures[key]
                    if (prevFail != null && clock() - prevFail < FAILURE_BACKOFF_MS) return@synchronized
                    val icon = fetchAndStore(sourceUrl, key)
                    if (icon == null) {
                        if (isOnline()) failures[key] = clock()
                    } else {
                        failures.remove(key)
                        savedNew = true
                    }
                }
                if (savedNew) trim()
            }
        }
    }

    private fun touchUsedIfStale(key: String, force: Boolean = false) {
        val now = clock()
        lastUsedAt[key] = now
        val memTouch = lastDiskTouchAt[key]
        if (!force && memTouch != null && now - memTouch in 0 until USED_TOUCH_INTERVAL_MS) return
        val usedFile = File(dir, "$key.used")
        val diskMtime = if (!force && memTouch == null && usedFile.exists()) usedFile.lastModified() else 0L
        if (!force && diskMtime > 0L && now - diskMtime in 0 until USED_TOUCH_INTERVAL_MS) {
            lastDiskTouchAt[key] = diskMtime
            return
        }
        runCatching {
            if (!usedFile.exists() || !usedFile.setLastModified(now)) {
                usedFile.writeText("")
                usedFile.setLastModified(now)
            }
            lastDiskTouchAt[key] = now
        }
    }

    private fun readCached(key: String): Icon? {
        val data = dataFile(key)
        if (!data.exists()) return null
        return try {
            val mime = File(dir, "$key.type").takeIf { it.exists() }?.readText()?.trim().orEmpty().ifEmpty { "image/png" }
            Icon(data.readBytes(), mime).also {
                // Only touch .used on disk when older than 24h to avoid disk writes on every cache hit.
                touchUsedIfStale(key, force = false)
            }
        } catch (e: Exception) {
            null
        }
    }

    private fun save(key: String, bytes: ByteArray, mime: String) {
        try {
            if (!dir.exists()) dir.mkdirs()
            val tmp = File(dir, "$key.img.tmp")
            FileOutputStream(tmp).use { it.write(bytes) }
            val dest = dataFile(key)
            if (!tmp.renameTo(dest)) {
                if (dest.exists()) dest.delete()
                if (!tmp.renameTo(dest)) {
                    FileOutputStream(dest).use { it.write(bytes) }
                    tmp.delete()
                }
            }
            File(dir, "$key.type").writeText(mime)
            touchUsedIfStale(key, force = true)
        } catch (e: Exception) {
            // Not fatal: the icon is still shown this time and fetched again next time.
        }
    }

    private fun trimAsync() {
        runCatching { refresher.execute { trim() } }
    }

    /** Evicts least-recently-used icons once the cache exceeds [MAX_CACHE_BYTES]. */
    private fun trim() = synchronized(trimLock) {
        val images = dir.listFiles { f -> f.name.endsWith(".img") } ?: return
        var total = images.sumOf { it.length() }
        if (total <= MAX_CACHE_BYTES) return
        val byUse = images.sortedBy { img ->
            val k = img.name.removeSuffix(".img")
            lastUsedAt[k] ?: File(dir, "$k.used").lastModified()
        }
        for (f in byUse) {
            if (total <= MAX_CACHE_BYTES * 3 / 4) break
            val k = f.name.removeSuffix(".img")
            synchronized(lockForKey(k)) {
                if (f.exists()) {
                    total -= f.length()
                    f.delete()
                }
                File(dir, "$k.type").delete()
                File(dir, "$k.used").delete()
                lastUsedAt.remove(k)
                lastDiskTouchAt.remove(k)
            }
        }
    }

    private fun dataFile(key: String) = File(dir, "$key.img")

    companion object {
        const val INTERCEPT_HOST = "favicon.dailes.invalid"
        private const val ICON_UA =
            "Mozilla/5.0 (Linux; Android 17) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Mobile Safari/537.36"
        private const val MAX_BYTES = 512 * 1024
        private const val MAX_CACHE_BYTES = 20L * 1024 * 1024
        private const val MAX_AGE_MS = 30L * 24 * 3600 * 1000
        private const val FAILURE_BACKOFF_MS = 10L * 60 * 1000
        private const val USED_TOUCH_INTERVAL_MS = 86_400_000L
        private val UNSAFE_SVG_REGEX = Regex("""<\s*script\b|on[a-z]+\s*=|javascript\s*:|<\s*foreignObject\b""", RegexOption.IGNORE_CASE)

        private fun normalizeUrl(url: String): String = url.trim().replace(" ", "%20")

        fun isFetchable(url: String): Boolean {
            val scheme = runCatching { URI(normalizeUrl(url)).scheme?.lowercase(Locale.US) }.getOrNull()
            return scheme == "https" || scheme == "http"
        }

        fun keyFor(url: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(normalizeUrl(url).toByteArray(Charsets.UTF_8))
            return digest.take(16).joinToString("") { "%02x".format(it) }
        }

        /** Downloads an image via [SafeHttp] (public hosts only, 5 s deadline, size cap). */
        fun download(url: String): Pair<ByteArray, String>? {
            val resp = SafeHttp.get(
                normalizeUrl(url),
                headers = mapOf(
                    "User-Agent" to ICON_UA,
                    "Accept" to "image/avif,image/webp,image/apng,image/svg+xml,image/*,*/*;q=0.8",
                    "Accept-Language" to "en-US,en;q=0.9"
                ),
                maxBytes = MAX_BYTES + 1,
                deadlineMs = 5000
            ) ?: return null
            if (resp.code !in 200..299 || resp.body.size > MAX_BYTES) return null
            val sniffed = sniffMime(resp.body)
            if (sniffed.isEmpty()) return null
            val mime = resp.contentType?.substringBefore(';')?.trim()?.lowercase(Locale.US).orEmpty()
            val resolved = if (mime.startsWith("image/") && (!mime.contains("svg") || sniffed.contains("svg"))) mime else sniffed
            if (resolved.contains("svg") && !isSafeSvg(resp.body)) return null
            return resp.body to resolved
        }

        fun isSafeSvg(bytes: ByteArray): Boolean {
            val text = String(bytes, Charsets.UTF_8)
            return text.contains("<svg", ignoreCase = true) && !UNSAFE_SVG_REGEX.containsMatchIn(text)
        }

        /** Some servers send icons as application/octet-stream; recognise the common formats. */
        fun sniffMime(bytes: ByteArray): String = when {
            bytes.size >= 4 && bytes[0] == 0x89.toByte() && bytes[1] == 'P'.code.toByte() && bytes[2] == 'N'.code.toByte() && bytes[3] == 'G'.code.toByte() -> "image/png"
            bytes.size >= 3 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() && bytes[2] == 0xFF.toByte() -> "image/jpeg"
            bytes.size >= 4 && bytes[0] == 'G'.code.toByte() && bytes[1] == 'I'.code.toByte() && bytes[2] == 'F'.code.toByte() && bytes[3] == '8'.code.toByte() -> "image/gif"
            bytes.size >= 2 && bytes[0] == 'B'.code.toByte() && bytes[1] == 'M'.code.toByte() -> "image/bmp"
            bytes.size >= 4 && bytes[0] == 0.toByte() && bytes[1] == 0.toByte() && bytes[2] == 1.toByte() && bytes[3] == 0.toByte() -> "image/x-icon"
            bytes.size >= 12 &&
                String(bytes, 0, 4, Charsets.US_ASCII) == "RIFF" &&
                String(bytes, 8, 4, Charsets.US_ASCII) == "WEBP" -> "image/webp"
            String(bytes, 0, minOf(bytes.size, 2048), Charsets.UTF_8).contains("<svg", ignoreCase = true) ->
                if (isSafeSvg(bytes)) "image/svg+xml" else ""
            else -> ""
        }
    }
}
