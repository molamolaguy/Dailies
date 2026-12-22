package com.dailygames.hub

import java.io.InputStream
import java.util.Locale

/**
 * Network ad / tracker blocker for the game player.
 *
 * Data is compiled by tools/build_adblock.py from EasyList, EasyPrivacy, AdGuard Base, HaGeZi Pro and
 * StevenBlack hosts (see assets/adblock/sources.json):
 *  - [blockedHosts]: ~300k hostnames as sorted 64-bit FNV-1a hashes (a host blocks its subdomains too)
 *  - [importantHosts]: host rules marked `$important` (only `@@…$important` exceptions can undo them)
 *  - URL rules in a subset of Adblock Plus syntax: anchors `||` `|`, wildcards `*`, separator `^`,
 *    options third-party / 1p / resource types (incl. uBO aliases) / domain= / important / match-case,
 *    `@@` exceptions.
 *  - [documentAllowedSites]: sites the lists exempt from blocking entirely (`@@||site^$document`).
 *
 * Precedence (as in ABP/uBO): `$important` blocks beat normal exceptions; `@@…$important` exceptions
 * beat everything; otherwise exceptions beat blocks. Requests to the page's own site are never
 * blocked by the big host lists, so a game can't be broken by its own domain being listed.
 */
class AdBlockEngine(
    private val blockedHosts: LongArray,
    private val blockedThirdPartyHosts: LongArray,
    private val allowedHosts: Set<String>,
    urlRuleLines: Sequence<String>,
    private val importantHosts: LongArray = LongArray(0),
    private val documentAllowedSites: Set<String> = emptySet()
) {
    /** PING / WEBSOCKET / OBJECT are never inferred from a WebView request, so such rules never fire. */
    enum class RequestType { DOCUMENT, SUBDOCUMENT, SCRIPT, STYLESHEET, IMAGE, MEDIA, FONT, XHR, PING, WEBSOCKET, OBJECT, OTHER }

    private class UrlRule(
        val allow: Boolean,
        val pattern: String,          // lower-cased unless matchCase
        val hostAnchor: Boolean,
        val startAnchor: Boolean,
        val endAnchor: Boolean,
        val thirdParty: Boolean?,     // true = 3p only, false = 1p only, null = any
        val typesMask: Int,           // TYPE_ALL_MASK = any type; otherwise bitmask of RequestType.ordinal
        val excludedTypesMask: Int,   // bitmask of RequestType.ordinal
        val includeDomains: List<String>,
        val excludeDomains: List<String>,
        val important: Boolean,
        val matchCase: Boolean
    )

    private class RuleSet {
        val index = HashMap<String, MutableList<UrlRule>>()
        val untokened = ArrayList<UrlRule>()
        fun add(r: UrlRule, token: String?) {
            if (token == null) untokened.add(r) else index.getOrPut(token) { ArrayList(2) }.add(r)
        }
    }

    private val blocks = RuleSet()
    private val importantBlocks = RuleSet()
    private val allows = RuleSet()
    private val importantAllows = RuleSet()
    var ruleCount = 0
        private set

    init {
        for (line in urlRuleLines) {
            val rule = parseRule(line.trim()) ?: continue
            ruleCount++
            val set = when {
                rule.allow && rule.important -> importantAllows
                rule.allow -> allows
                rule.important -> importantBlocks
                else -> blocks
            }
            set.add(rule, bestToken(rule))
        }
    }

    @Volatile private var cachedPageDom: Pair<String, String>? = null

    private fun pageRegistrableDomain(ph: String): String {
        cachedPageDom?.let { if (it.first == ph) return it.second }
        val dom = siteOf(ph)
        cachedPageDom = ph to dom
        return dom
    }

    /**
     * @param url full request URL
     * @param pageHost host of the document that made the request (frame or page; null if unknown)
     */
    fun shouldBlock(url: String, pageHost: String?, type: RequestType, secFetchDest: String? = null): Boolean {
        if (type == RequestType.DOCUMENT) return false // never blank the game page itself
        val lowerUrl = url.lowercase(Locale.US)
        val host = hostOf(lowerUrl) ?: return false
        val ph = pageHost?.lowercase(Locale.US)?.trimEnd('.')?.takeIf { it.isNotEmpty() }
        if (ph != null && isDocumentAllowed(ph)) return false
        val pageRoot = ph?.let { pageRegistrableDomain(it) }
        val thirdParty = ph != null && host != ph && siteOf(host) != pageRoot
        val allowScriptFallback = !(type == RequestType.OTHER && secFetchDest.equals("empty", ignoreCase = true))
        val ctx = Ctx(url, lowerUrl, host, ph, thirdParty, type, allowScriptFallback)

        // 1) $important blocks: only an @@…$important exception can lift them.
        val importantHit = hostHashHit(host, importantHosts) || findMatch(ctx, importantBlocks) != null
        if (importantHit) return findMatch(ctx, importantAllows) == null

        // 2) Normal blocks (host lists, then URL rules), lifted by any exception.
        if (isAllowedHost(host)) return false
        val hostListHit = when {
            thirdParty -> hostHashHit(host, blockedHosts) || hostHashHit(host, blockedThirdPartyHosts)
            ph == null -> hostHashHit(host, blockedHosts)
            else -> pageRoot != null && firstPartySubdomainBlocked(host, ph, pageRoot)
        }
        if (!hostListHit && findMatch(ctx, blocks) == null) return false
        return findMatch(ctx, importantAllows) == null && findMatch(ctx, allows) == null
    }

    /** Sites the filter lists deliberately exempt from all blocking (`@@||site^$document`). */
    fun isDocumentAllowed(pageHost: String): Boolean {
        if (documentAllowedSites.isEmpty()) return false
        val ph = pageHost.lowercase(Locale.US).trimEnd('.')
        return ph.isNotEmpty() && anySuffix(ph) { it in documentAllowedSites }
    }

    private inner class Ctx(
        val url: String,
        val lowerUrl: String,
        val host: String,
        val pageHost: String?,
        val thirdParty: Boolean,
        val type: RequestType,
        val allowScriptFallback: Boolean
    ) {
        private var lazyTokens: Set<String>? = null
        fun tokens(): Set<String> = lazyTokens ?: tokenize(lowerUrl).also { lazyTokens = it }
    }

    // ------------------------------------------------------------------ hosts
    private fun isAllowedHost(host: String): Boolean = anySuffix(host) { it in allowedHosts }

    /**
     * Allows a 1st-party `blockedHosts` hit only when the matched blocked entry is strictly deeper
     * than [pageRoot] (e.g. `ads.nytimes.com` on `www.nytimes.com`), never blocking the site itself
     * or sibling subdomains listed only at the registrable domain level.
     */
    private fun firstPartySubdomainBlocked(host: String, ph: String, pageRoot: String): Boolean =
        blockedHosts.isNotEmpty() && anySuffix(host) { d ->
            d != pageRoot && d.endsWith(".$pageRoot") && d != ph && !ph.endsWith(".$d") &&
                blockedHosts.binarySearch(fnv1a64(d)) >= 0
        }

    /** Checks the host and each parent domain (a.b.example.com, b.example.com, example.com). */
    private fun hostHashHit(host: String, table: LongArray): Boolean =
        table.isNotEmpty() && anySuffix(host) { table.binarySearch(fnv1a64(it)) >= 0 }

    private inline fun anySuffix(host: String, test: (String) -> Boolean): Boolean {
        var h = host
        while (true) {
            if (test(h)) return true
            val dot = h.indexOf('.')
            if (dot < 0 || h.indexOf('.', dot + 1) < 0) return false
            h = h.substring(dot + 1)
        }
    }

    // ------------------------------------------------------------------ URL rules
    private fun findMatch(c: Ctx, set: RuleSet): UrlRule? {
        if (set.index.isEmpty() && set.untokened.isEmpty()) return null
        if (set.index.isNotEmpty()) {
            for (t in c.tokens()) {
                val rules = set.index[t] ?: continue
                for (r in rules) if (applies(r, c)) return r
            }
        }
        for (r in set.untokened) if (applies(r, c)) return r
        return null
    }

    private fun applies(r: UrlRule, c: Ctx): Boolean {
        if (r.thirdParty != null) {
            if (c.pageHost == null) return false
            if (r.thirdParty != c.thirdParty) return false
        }
        if (r.typesMask != TYPE_ALL_MASK && !typeMatches(r.typesMask, c.type, c.thirdParty, c.allowScriptFallback)) return false
        val typeBit = 1 shl c.type.ordinal
        if ((r.excludedTypesMask and typeBit) != 0) return false
        // An unknown-type request might be an XHR: `$~xmlhttprequest` rules must not hit it.
        if (c.type == RequestType.OTHER && (r.excludedTypesMask and XHR_MASK) != 0) return false
        if (r.includeDomains.isNotEmpty() || r.excludeDomains.isNotEmpty()) {
            val ph = c.pageHost ?: return false
            if (r.excludeDomains.any { domainMatches(ph, it) }) return false
            if (r.includeDomains.isNotEmpty() && r.includeDomains.none { domainMatches(ph, it) }) return false
        }
        val subject = if (r.matchCase) c.url else c.lowerUrl
        return matchesPattern(r, subject, c.host)
    }

    /**
     * Requests whose type can't be inferred (OTHER: fetch/XHR without hints) only match rules for
     * xhr/other, plus `$script` rules when the request is third-party and not `Sec-Fetch-Dest: empty`.
     */
    private fun typeMatches(typesMask: Int, type: RequestType, thirdParty: Boolean, allowScriptFallback: Boolean): Boolean {
        val bit = 1 shl type.ordinal
        if ((typesMask and bit) != 0) return true
        if (type != RequestType.OTHER) return false
        return (typesMask and OTHER_FALLBACK_MASK) != 0 ||
            (thirdParty && allowScriptFallback && (typesMask and SCRIPT_MASK) != 0)
    }

    private fun matchesPattern(r: UrlRule, s: String, host: String): Boolean {
        val p = r.pattern
        if (r.hostAnchor) {
            val hostStart = hostStartIndex(s)
            val hostEnd = hostEndIndex(s, hostStart)
            // Strip any trailing FQDN dot(s) in the host portion so `||ads.net^` and `||ads.net/path`
            // still match `https://ads.net./path` and `https://ads.net.:8443/path`.
            val cleanHostEnd = hostStart + host.length
            val subject = if (cleanHostEnd < hostEnd && s[cleanHostEnd] == '.') {
                val dotEnd = skipDots(s, cleanHostEnd, hostEnd)
                s.substring(0, cleanHostEnd) + s.substring(dotEnd)
            } else {
                s
            }
            val effectiveHostEnd = if (cleanHostEnd < hostEnd && s[cleanHostEnd] == '.') cleanHostEnd else hostEnd
            // If `p` starts with `*`: `||*/path` matches any host followed by `/path`; host-label
            // prefixes (e.g. `||*.exaapi.com^` or `||*optout`) stay strictly within the host.
            if (p.startsWith("*")) {
                val tail = p.substring(1)
                if (tail.isEmpty()) return false
                if (tail.startsWith("/") || tail.startsWith("^") || tail.startsWith("?")) {
                    return glob(tail, 0, subject, effectiveHostEnd, r.endAnchor)
                }
                var i = hostStart
                while (i <= effectiveHostEnd) {
                    if (glob(tail, 0, subject, i, r.endAnchor)) return true
                    i++
                }
                return false
            }
            // Must start at the beginning of the host or right after a dot inside it.
            var i = hostStart
            while (i <= effectiveHostEnd) {
                if ((i == hostStart || subject[i - 1] == '.') && glob(p, 0, subject, i, r.endAnchor)) return true
                val next = subject.indexOf('.', i)
                if (next < 0 || next >= effectiveHostEnd) break
                i = next + 1
            }
            return false
        }
        if (r.startAnchor) return glob(p, 0, s, 0, r.endAnchor)
        // Unanchored: try every start position (first char narrows it quickly).
        val first = p.firstOrNull() ?: return true
        if (first == '*') return glob(p, 0, s, 0, r.endAnchor)
        var i = 0
        while (i < s.length) {
            if (first == '^' || s[i] == first) {
                if (glob(p, 0, s, i, r.endAnchor)) return true
            }
            i++
        }
        return first == '^' && glob(p, 0, s, s.length, r.endAnchor)
    }

    private fun hostEndIndex(url: String, hostStart: Int): Int {
        if (hostStart < url.length && url[hostStart] == '[') {
            val close = url.indexOf(']', hostStart)
            return if (close > hostStart) close + 1 else hostStart
        }
        var end = hostStart
        while (end < url.length && url[end] != '/' && url[end] != '?' && url[end] != '#' && url[end] != ':') end++
        return end
    }

    private fun skipDots(s: String, from: Int, limit: Int): Int {
        var i = from
        while (i < limit && s[i] == '.') i++
        return i
    }

    /** ABP glob: `*` any run, `^` separator (non [A-Za-z0-9_.%-]) or end of URL. */
    private fun glob(p: String, pi0: Int, s: String, si0: Int, endAnchor: Boolean): Boolean {
        var pi = pi0
        var si = si0
        var starP = -1
        var starS = -1
        while (true) {
            if (pi == p.length) {
                if (!endAnchor || si == s.length) return true
            } else if (p[pi] == '*') {
                starP = pi; starS = si; pi++; continue
            } else if (p[pi] == '^') {
                if (si == s.length) { pi++; continue }
                if (isSeparator(s[si])) { pi++; si++; continue }
            } else if (si < s.length && p[pi] == s[si]) {
                pi++; si++; continue
            }
            if (starP < 0 || starS >= s.length) return false
            starS++
            si = starS
            pi = starP + 1
        }
    }

    private fun isSeparator(c: Char): Boolean =
        !(c.isLetterOrDigit() || c == '_' || c == '-' || c == '.' || c == '%')

    private fun parseRule(line: String): UrlRule? {
        if (line.isEmpty() || line.startsWith("!")) return null
        var body = line
        val allow = body.startsWith("@@")
        if (allow) body = body.substring(2)
        var opts = ""
        val dollar = body.lastIndexOf('$')
        if (dollar > 0 && OPTS_RE.matches(body.substring(dollar + 1))) {
            opts = body.substring(dollar + 1)
            body = body.substring(0, dollar)
        }
        var thirdParty: Boolean? = null
        var typesMask = 0
        var hasType = false
        var hasAll = false
        var excludedTypesMask = 0
        var include: ArrayList<String>? = null
        var exclude: ArrayList<String>? = null
        var important = false
        var matchCase = false
        if (opts.isNotEmpty()) {
            for (raw in opts.split(',')) {
                val o = raw.trim()
                if (o.isEmpty()) continue // "$script," — same as the build tool
                val neg = o.startsWith("~")
                val name = o.removePrefix("~").substringBefore('=').lowercase(Locale.US)
                when (name) {
                    "third-party", "3p" -> thirdParty = !neg
                    "first-party", "1p" -> thirdParty = neg
                    "important" -> if (!neg) important = true
                    "match-case" -> if (!neg) matchCase = true
                    "all" -> if (!neg) hasAll = true
                    "domain", "from" -> o.substringAfter('=', "").split('|').forEach { d ->
                        val dd = d.trim().lowercase(Locale.US)
                        if (dd.startsWith("~")) {
                            val sub = dd.substring(1)
                            if (sub.isNotEmpty()) (exclude ?: ArrayList<String>(2).also { exclude = it }).add(sub)
                        } else if (dd.isNotEmpty()) {
                            (include ?: ArrayList<String>(2).also { include = it }).add(dd)
                        }
                    }
                    else -> {
                        val t = TYPE_NAMES[name] ?: return null
                        val bit = 1 shl t.ordinal
                        if (neg) excludedTypesMask = excludedTypesMask or bit
                        else {
                            typesMask = typesMask or bit
                            hasType = true
                        }
                    }
                }
            }
        }
        val effectiveTypesMask = if (hasAll || !hasType) TYPE_ALL_MASK else typesMask
        // ABP: a pattern that starts and ends with "/" is a regular expression. Not supported (too slow
        // per request on a phone); the build tool drops them as well.
        if (body.length > 2 && body.startsWith("/") && body.endsWith("/")) return null
        if (body.contains('$')) return null // unparsed options such as $replace=/…/
        var hostAnchor = false
        var startAnchor = false
        var endAnchor = false
        if (body.startsWith("||")) { hostAnchor = true; body = body.substring(2) }
        else if (body.startsWith("|")) { startAnchor = true; body = body.substring(1) }
        if (body.endsWith("|")) { endAnchor = true; body = body.dropLast(1) }
        if (body.isEmpty() || body == "*") return null
        val pattern = if (matchCase) body else body.lowercase(Locale.US)
        return UrlRule(
            allow, pattern, hostAnchor, startAnchor, endAnchor, thirdParty,
            effectiveTypesMask, excludedTypesMask,
            include ?: emptyList(), exclude ?: emptyList(), important, matchCase
        )
    }

    /** Longest [a-z0-9%] run of >= 3 chars that can't be extended by a neighbouring wildcard. */
    private fun bestToken(r: UrlRule): String? {
        val p = r.pattern.lowercase(Locale.US)
        var best: String? = null
        var i = 0
        while (i < p.length) {
            if (!isTokenChar(p[i])) { i++; continue }
            val start = i
            while (i < p.length && isTokenChar(p[i])) i++
            val before = if (start > 0) p[start - 1] else if (r.hostAnchor || r.startAnchor) '|' else '*'
            val after = if (i < p.length) p[i] else if (r.endAnchor) '|' else '*'
            if (before != '*' && after != '*' && i - start >= 3) {
                val tok = p.substring(start, i)
                if (best == null || tok.length > best.length) best = tok
            }
        }
        return best
    }

    private fun tokenize(s: String): Set<String> {
        val out = HashSet<String>(16)
        var i = 0
        while (i < s.length) {
            if (!isTokenChar(s[i])) { i++; continue }
            val start = i
            while (i < s.length && isTokenChar(s[i])) i++
            if (i - start >= 3) out.add(s.substring(start, i))
        }
        return out
    }

    private fun isTokenChar(c: Char) = (c in 'a'..'z') || (c in '0'..'9') || c == '%'

    companion object {
        private const val TYPE_ALL_MASK = -1
        private val SCRIPT_MASK = 1 shl RequestType.SCRIPT.ordinal
        private val XHR_MASK = 1 shl RequestType.XHR.ordinal
        private val OTHER_FALLBACK_MASK = (1 shl RequestType.XHR.ordinal) or (1 shl RequestType.OTHER.ordinal)

        private val OPTS_RE = Regex("""[~a-zA-Z0-9_=|.,\-*]+""")
        private val TYPE_NAMES = mapOf(
            "script" to RequestType.SCRIPT, "image" to RequestType.IMAGE, "stylesheet" to RequestType.STYLESHEET,
            "css" to RequestType.STYLESHEET, "xmlhttprequest" to RequestType.XHR, "xhr" to RequestType.XHR,
            "subdocument" to RequestType.SUBDOCUMENT, "frame" to RequestType.SUBDOCUMENT, "media" to RequestType.MEDIA,
            "font" to RequestType.FONT, "object" to RequestType.OBJECT, "object-subrequest" to RequestType.OBJECT,
            "ping" to RequestType.PING, "beacon" to RequestType.PING, "websocket" to RequestType.WEBSOCKET,
            "other" to RequestType.OTHER
        )

        fun fnv1a64(s: String): Long {
            var h = -0x340d631b7bdddcdbL // 0xcbf29ce484222325
            for (ch in s) {
                h = h xor (ch.code.toLong() and 0xff)
                h *= 0x100000001b3L
            }
            return h
        }

        /** Reads a hosts.bin file: uint32 count + 64-bit FNV-1a hashes (sorted as signed longs). */
        fun readHashes(input: InputStream): LongArray = input.use { raw ->
            val header = ByteArray(4)
            readFully(raw, header, 4)
            val n = java.nio.ByteBuffer.wrap(header).order(java.nio.ByteOrder.BIG_ENDIAN).int
            if (n < 0) throw java.io.IOException("Invalid hash count: $n")
            if (n == 0) return LongArray(0)
            val arr = LongArray(n)
            val chunkLongs = minOf(n, 8192)
            val byteBuf = ByteArray(chunkLongs * 8)
            var pos = 0
            while (pos < n) {
                val take = minOf(chunkLongs, n - pos)
                val byteLen = take * 8
                readFully(raw, byteBuf, byteLen)
                java.nio.ByteBuffer.wrap(byteBuf, 0, byteLen)
                    .order(java.nio.ByteOrder.BIG_ENDIAN)
                    .asLongBuffer()
                    .get(arr, pos, take)
                pos += take
            }
            for (i in 1 until n) {
                if (arr[i] < arr[i - 1]) {
                    arr.sort() // fallback for legacy unsigned-sorted assets
                    break
                }
            }
            arr
        }

        private fun readFully(stream: InputStream, buf: ByteArray, len: Int) {
            var off = 0
            while (off < len) {
                val r = stream.read(buf, off, len - off)
                if (r < 0) throw java.io.EOFException("Unexpected EOF reading host hashes")
                off += r
            }
        }

        /** Index just after "scheme://" and any "user:pass@" in [url]. */
        fun hostStartIndex(url: String): Int {
            val schemeEnd = url.indexOf("://")
            val start = if (schemeEnd < 0) 0 else schemeEnd + 3
            var end = start
            while (end < url.length && url[end] != '/' && url[end] != '?' && url[end] != '#') end++
            val at = url.lastIndexOf('@', end - 1)
            return if (at >= start) at + 1 else start
        }

        /** Lower-cased host of [url] (userinfo and port removed; IPv6 brackets kept off). */
        fun hostOf(url: String): String? {
            if (url.indexOf("://") < 0) return null
            val start = hostStartIndex(url)
            if (start < url.length && url[start] == '[') {
                val close = url.indexOf(']', start)
                return if (close > start) url.substring(start + 1, close).lowercase(Locale.US).ifEmpty { null } else null
            }
            var end = start
            while (end < url.length && url[end] != '/' && url[end] != '?' && url[end] != '#' && url[end] != ':') end++
            return url.substring(start, end).lowercase(Locale.US).trimEnd('.').ifEmpty { null }
        }

        fun domainMatches(host: String, domain: String): Boolean {
            val h = host.lowercase(Locale.US).trimEnd('.')
            val d = domain.lowercase(Locale.US).trimEnd('.')
            if (h.isEmpty() || d.isEmpty()) return false
            if (d.endsWith(".*")) {
                val base = d.dropLast(2)
                if (base.isEmpty()) return false
                val suffix = PublicSuffix.publicSuffixOf(h)
                if (suffix.isEmpty() || h == suffix) return false
                val target = "$base.$suffix"
                return h == target || h.endsWith(".$target")
            }
            return h == d || h.endsWith(".$d")
        }

        /** Same site: same registrable domain (Public Suffix List). */
        fun sameSite(a: String, b: String): Boolean = a == b || siteOf(a) == siteOf(b)

        /** Registrable domain ("eTLD+1") of [host], e.g. a.b.example.co.uk -> example.co.uk. */
        fun siteOf(host: String): String = PublicSuffix.registrableDomain(host)

        /** Best-effort resource type from the URL extension and request headers. */
        fun inferType(
            url: String,
            accept: String?,
            isMainFrame: Boolean,
            requestedWith: String? = null,
            secFetchDest: String? = null
        ): RequestType {
            if (isMainFrame) return RequestType.DOCUMENT
            when (secFetchDest?.trim()?.lowercase(Locale.US)) {
                "document" -> return RequestType.DOCUMENT
                "script", "worker", "sharedworker", "serviceworker" -> return RequestType.SCRIPT
                "style" -> return RequestType.STYLESHEET
                "image" -> return RequestType.IMAGE
                "font" -> return RequestType.FONT
                "iframe", "frame" -> return RequestType.SUBDOCUMENT
                "audio", "video", "track" -> return RequestType.MEDIA
                // "empty" (fetch/XHR/beacon) or unknown values fall back to URL/header heuristics below.
            }
            val path = url.substringBefore('?').substringBefore('#').lowercase(Locale.US)
            val a = accept?.lowercase(Locale.US).orEmpty()
            return when {
                path.endsWith(".js") || path.endsWith(".mjs") -> RequestType.SCRIPT
                path.endsWith(".css") || a.startsWith("text/css") -> RequestType.STYLESHEET
                IMAGE_EXT.any { path.endsWith(it) } || a.startsWith("image/") -> RequestType.IMAGE
                MEDIA_EXT.any { path.endsWith(it) } -> RequestType.MEDIA
                FONT_EXT.any { path.endsWith(it) } -> RequestType.FONT
                a.startsWith("text/html") -> RequestType.SUBDOCUMENT
                requestedWith.equals("XMLHttpRequest", ignoreCase = true) || a.startsWith("application/json") -> RequestType.XHR
                else -> RequestType.OTHER
            }
        }

        private val IMAGE_EXT = listOf(".png", ".jpg", ".jpeg", ".gif", ".webp", ".svg", ".ico", ".avif", ".bmp")
        private val MEDIA_EXT = listOf(".mp4", ".webm", ".m3u8", ".mp3", ".ogg", ".m4a", ".ts", ".mpd")
        private val FONT_EXT = listOf(".woff", ".woff2", ".ttf", ".otf", ".eot")
    }
}

/**
 * Public Suffix List lookup ("which part of a host is the registrable site?").
 * Loaded from assets/adblock/psl.txt (compiled by tools/build_adblock.py); until loaded, a small
 * built-in list of common multi-part suffixes is used.
 */
object PublicSuffix {
    private class Snapshot(
        val rules: Set<String>,
        val wildcards: Set<String>,
        val exceptions: Set<String>
    )

    @Volatile private var snapshot = Snapshot(
        rules = setOf(
            "co.uk", "org.uk", "ac.uk", "gov.uk", "com.au", "net.au", "org.au", "co.nz", "co.jp", "ne.jp", "or.jp",
            "com.br", "com.mx", "com.ar", "co.in", "co.za", "com.tr", "com.cn", "com.hk", "com.sg", "co.kr", "github.io"
        ),
        wildcards = emptySet(),
        exceptions = emptySet()
    )
    @Volatile var loaded = false
        private set

    /** Loads assets/adblock/psl.txt once (about 10 ms); safe to call from any thread. */
    fun ensureLoaded(ctx: android.content.Context) {
        if (loaded) return
        synchronized(this) {
            if (loaded) return
            runCatching { ctx.applicationContext.assets.open("adblock/psl.txt").bufferedReader().useLines { load(it) } }
        }
    }

    /** PSL rule lines ("com", "co.uk", "*.ck", "!www.ck"); comments and blanks ignored. */
    fun load(lines: Sequence<String>) {
        val r = HashSet<String>(16_384)
        val w = HashSet<String>()
        val e = HashSet<String>()
        for (raw in lines) {
            val l = raw.trim().lowercase(Locale.US)
            if (l.isEmpty() || l.startsWith("//")) continue
            when {
                l.startsWith("!") -> e.add(l.substring(1))
                l.startsWith("*.") -> w.add(l.substring(2))
                else -> r.add(l)
            }
        }
        if (r.isEmpty() && w.isEmpty() && e.isEmpty()) return
        snapshot = Snapshot(r, w, e)
        loaded = true
    }

    /** Length (in labels) of the public suffix of [labels]. */
    private fun suffixLabels(labels: List<String>, snap: Snapshot): Int {
        var best = 1 // "*" default rule: the last label is a public suffix
        for (i in labels.indices) {
            val cand = labels.subList(i, labels.size).joinToString(".")
            val n = labels.size - i
            if (cand in snap.exceptions) return n - 1
            if (cand in snap.rules && n > best) best = n
            if (i + 1 < labels.size) {
                val parent = labels.subList(i + 1, labels.size).joinToString(".")
                if (parent in snap.wildcards && n > best) best = n
            }
        }
        return best
    }

    /** Public suffix portion of [host], e.g. `a.b.example.co.uk` -> `co.uk`, or empty string for IPs/empty. */
    fun publicSuffixOf(host: String): String {
        val h = host.lowercase(Locale.US).trimEnd('.')
        if (h.isEmpty() || h.all { it.isDigit() || it == '.' } || h.contains(':')) return "" // IPs
        val labels = h.split('.')
        val n = suffixLabels(labels, snapshot)
        return labels.takeLast(minOf(n, labels.size)).joinToString(".")
    }

    fun registrableDomain(host: String): String {
        val h = host.lowercase(Locale.US).trimEnd('.')
        if (h.isEmpty() || h.all { it.isDigit() || it == '.' } || h.contains(':')) return h // IPs
        val labels = h.split('.')
        val n = suffixLabels(labels, snapshot)
        return if (labels.size <= n) h else labels.takeLast(n + 1).joinToString(".")
    }
}
