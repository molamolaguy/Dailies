package com.dailygames.hub

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Renders a pasted game link with its scripts run, to read what a single-page app only builds in
 * JavaScript: its title, meta tags, JSON-LD and text, including "How to play" / rules sections that
 * are hidden until opened (1.8.3).
 *
 * The page loads in a WebView placed behind the hub (covered by it, so it lays out and runs normally
 * but is never seen). It has no JavaScript bridge, no file or content access, loads no images, never
 * leaves public http(s) hosts, blocks WebSocket/WebRTC probing, and is destroyed after one read. Main thread only.
 */
class PageRenderer(private val host: ViewGroup) {
    private val main = Handler(Looper.getMainLooper())
    private val active = HashSet<() -> Unit>()

    /** Cancels and destroys any in-flight render (e.g. from HubActivity.onDestroy). */
    fun cancel() {
        val copy = active.toList()
        active.clear()
        copy.forEach { runCatching { it() } }
    }

    /**
     * Loads [url] and calls [done] once with what the page shows ([EXTRACT_JS]'s JSON), or null if it
     * couldn't be read. Reads [SETTLE_MS] after the page finished loading, and never later than [timeoutMs].
     */
    @SuppressLint("SetJavaScriptEnabled")
    fun render(url: String, timeoutMs: Long, done: (JSONObject?) -> Unit) {
        var finished = false
        val token = Any()
        val hostCache = ConcurrentHashMap<String, Pair<Boolean, Long>>()
        lateinit var wv: WebView
        lateinit var wrapper: FrameLayout
        lateinit var cancelThis: () -> Unit
        fun finish(json: JSONObject?) {
            if (finished) return
            finished = true
            active.remove(cancelThis)
            main.removeCallbacksAndMessages(token)
            runCatching { done(json) }
            runCatching {
                wv.stopLoading()
                (wrapper.parent as? ViewGroup)?.removeView(wrapper)
                wv.destroy()
            }
        }
        fun isAllowedUrl(rawUrl: String?, hostStr: String?): Boolean {
            if (rawUrl.isNullOrBlank()) return false
            val key = hostStr?.trim('[', ']')?.lowercase(Locale.US)?.trimEnd('.').orEmpty()
            if (key.isEmpty()) return false
            val nowEl = android.os.SystemClock.elapsedRealtime()
            hostCache[key]?.let { (ok, at) ->
                if (nowEl - at < 2_000L) return ok
            }
            val ok = SafeHttp.isAllowedForScrape(rawUrl)
            hostCache[key] = ok to nowEl
            return ok
        }
        cancelThis = { finish(null) }
        fun read() {
            if (finished) return
            runCatching {
                wv.evaluateJavascript(EXTRACT_JS) { raw ->
                    // evaluateJavascript hands back the returned string JSON-encoded.
                    val json = runCatching { JSONObject(JSONArray("[$raw]").getString(0)) }.getOrNull()
                    val candidateUrl = json?.optString("url")?.takeIf { it.isNotBlank() } ?: wv.url
                    val uri = runCatching { android.net.Uri.parse(candidateUrl.orEmpty()) }.getOrNull()
                    val scheme = uri?.scheme?.lowercase(Locale.US)
                    val hostKey = uri?.host?.trim('[', ']')?.lowercase(Locale.US)?.trimEnd('.').orEmpty()
                    if (scheme != "http" && scheme != "https") {
                        finish(null)
                        return@evaluateJavascript
                    }
                    val cached = hostCache[hostKey]
                    val freshOk = cached != null && cached.first && (android.os.SystemClock.elapsedRealtime() - cached.second) < 2_000L
                    if (freshOk) {
                        finish(json?.takeIf { it.length() > 0 })
                    } else {
                        Thread {
                            val ok = isAllowedUrl(candidateUrl, uri?.host)
                            main.post { finish(if (ok) json?.takeIf { it.length() > 0 } else null) }
                        }.start()
                    }
                }
            }.onFailure { finish(null) }
        }
        try {
            wv = WebView(host.context)
        } catch (e: Throwable) {
            done(null)
            return
        }
        active.add(cancelThis)
        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = false
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            mediaPlaybackRequiresUserGesture = true
            blockNetworkImage = true
            setSupportMultipleWindows(false)
            javaScriptCanOpenWindowsAutomatically = false
        }
        runCatching { android.webkit.CookieManager.getInstance().setAcceptThirdPartyCookies(wv, false) }
        wv.visibility = View.INVISIBLE
        wv.isFocusable = false
        wv.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        val docStartInstalled = if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            runCatching { WebViewCompat.addDocumentStartJavaScript(wv, DISABLE_NET_APIS_JS, setOf("*")) }.isSuccess
        } else {
            false
        }
        val now = android.os.SystemClock.uptimeMillis()
        var deadlineUptime = now + timeoutMs
        val hardFinishToken = Any()
        wv.webViewClient = object : WebViewClient() {
            private var loads = 0
            @Volatile private var currentPageHost: String? =
                runCatching { android.net.Uri.parse(url).host?.lowercase(Locale.US) }.getOrNull()

            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val u = request?.url ?: return true
                val scheme = u.scheme?.lowercase(Locale.US)
                if (scheme != "http" && scheme != "https") return true
                return !SafeHttp.isAllowedWebNavigationHost(u.host)
            }

            override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                val req = request ?: return blockedResponse()
                val u = req.url ?: return blockedResponse()
                val scheme = u.scheme?.lowercase(Locale.US)
                if (scheme != "http" && scheme != "https") return blockedResponse()
                val urlStr = u.toString()
                if (!isAllowedUrl(urlStr, u.host)) {
                    if (req.isForMainFrame) main.post { finish(null) }
                    return blockedResponse()
                }
                if (req.isForMainFrame) {
                    currentPageHost = u.host?.lowercase(Locale.US)
                } else {
                    val engine = AdBlocker.network(0)
                    if (engine != null) {
                        val headers = req.requestHeaders
                        val secFetchDest = headers?.get("Sec-Fetch-Dest")
                        val type = AdBlockEngine.inferType(
                            urlStr,
                            headers?.get("Accept"),
                            false,
                            headers?.get("X-Requested-With"),
                            secFetchDest
                        )
                        if (engine.shouldBlock(urlStr, currentPageHost, type, secFetchDest)) return blockedResponse()
                    }
                }
                return null
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                loads += 1
                if (!docStartInstalled) {
                    runCatching { view?.evaluateJavascript(DISABLE_NET_APIS_JS, null) }
                }
            }

            /** The page crashed its renderer (or it was stopped for memory): give up on it, never crash. */
            override fun onRenderProcessGone(view: WebView?, detail: android.webkit.RenderProcessGoneDetail?): Boolean {
                main.post { finish(null) }
                return true
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                // A redirect chain finishes several pages: read once the last one has settled.
                val at = loads
                runCatching { view?.evaluateJavascript(PREFETCH_ICON_JS, null) }
                val cur = android.os.SystemClock.uptimeMillis()
                val rem = deadlineUptime - cur
                val settleDelay = if (rem < 1_800L) minOf(SETTLE_MS, 1_800L) else SETTLE_MS
                val readAt = cur + settleDelay
                if (readAt > deadlineUptime) {
                    deadlineUptime = readAt + 200L
                    main.removeCallbacksAndMessages(hardFinishToken)
                    main.postAtTime({ finish(null) }, hardFinishToken, deadlineUptime + 1_500L)
                }
                main.postAtTime({ if (at == loads) read() }, token, readAt)
            }
        }
        // Attach a 360x640dp WebView inside a clipped 1x1 container so responsive SPAs lay out normally without disturbing scaffoldRoot.
        val density = host.resources.displayMetrics.density.coerceAtLeast(1f)
        wrapper = FrameLayout(host.context).apply {
            visibility = View.INVISIBLE
            isFocusable = false
            clipChildren = true
            clipToPadding = true
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            addView(wv, FrameLayout.LayoutParams((360 * density).toInt(), (640 * density).toInt()))
        }
        runCatching { host.addView(wrapper, 0, FrameLayout.LayoutParams(1, 1)) }
        main.postAtTime({ read() }, token, deadlineUptime)
        // A read that never answers (a hung page) still ends.
        main.postAtTime({ finish(null) }, hardFinishToken, deadlineUptime + 1_500L)
        runCatching { wv.loadUrl(url) }.onFailure { finish(null) }
    }

    private fun blockedResponse() =
        WebResourceResponse("text/plain", "utf-8", 403, "Forbidden", emptyMap(), ByteArrayInputStream(ByteArray(0)))

    companion object {
        /** Wait after the page finished loading, for a single-page app to build its screen. */
        const val SETTLE_MS = 2_000L

        private const val DISABLE_NET_APIS_JS = """(function(){try{
var nope=function(){throw new Error('Blocked');};
if(typeof window!=='undefined'){
try{Object.defineProperty(window,'WebSocket',{value:nope,configurable:false});}catch(e){window.WebSocket=nope;}
try{Object.defineProperty(window,'RTCPeerConnection',{value:nope,configurable:false});}catch(e){window.RTCPeerConnection=nope;}
try{Object.defineProperty(window,'webkitRTCPeerConnection',{value:nope,configurable:false});}catch(e){window.webkitRTCPeerConnection=nope;}
}
}catch(e){}})();"""

        /**
         * Prefetches the sharpest page icon inside the rendered WebView during [SETTLE_MS] so sites
         * whose CDN blocks non-browser HTTP clients still yield cached icon bytes for Refresh icons.
         */
        private const val PREFETCH_ICON_JS = """(function(){try{
if(window.__dailiesIconStarted)return;window.__dailiesIconStarted=true;
var q=Array.prototype.slice.call(document.querySelectorAll('link[rel*="apple-touch-icon" i][href],link[rel*="icon" i][href]')).filter(function(l){return !/mask-icon/i.test(l.getAttribute('rel')||'');});
var cands=q.map(function(l){return String(l.href||'');}).concat([location.origin+'/apple-touch-icon.png',location.origin+'/favicon.ico']).filter(function(u,i,a){return /^https?:/i.test(u)&&a.indexOf(u)===i;}).slice(0,3);
(function next(idx){
if(idx>=cands.length)return;
var target=cands[idx];
fetch(target,{credentials:'omit'}).then(function(r){
if(!r.ok)throw 0;
return r.blob().then(function(b){return {url:r.url||target,blob:b};});
}).then(function(o){
if(!o.blob||o.blob.size<=0||o.blob.size>262144)throw 0;
var fr=new FileReader();
fr.onloadend=function(){if(typeof fr.result==='string'&&fr.result.indexOf('data:')===0)window.__dailiesIconData={url:o.url,dataUrl:fr.result};else next(idx+1);};
fr.onerror=function(){next(idx+1);};
fr.readAsDataURL(o.blob);
}).catch(function(){next(idx+1);});
})(0);
}catch(e){}})();"""

        /**
         * Runs in the rendered page: its title and address, meta tags (first of each), JSON-LD blocks,
         * icon link, and text: what's on screen plus help / rules / FAQ / about / dialog / details
         * sections (and open shadow roots) that are often hidden until opened.
         */
        const val EXTRACT_JS = """(function(){try{
var q=function(s,r){try{return Array.prototype.slice.call((r||document).querySelectorAll(s));}catch(e){return [];}};
var meta={};q('meta[name],meta[property]').forEach(function(m){var k=(m.getAttribute('property')||m.getAttribute('name')||'').toLowerCase();if(k&&!(k in meta))meta[k]=String(m.getAttribute('content')||'').slice(0,600);});
var ld=q('script[type="application/ld+json"]').slice(0,6).map(function(s){return String(s.textContent||'').slice(0,20000);});
var iconEl=q('link[rel*="apple-touch-icon" i][href],link[rel*="icon" i][href]').filter(function(l){return !/mask-icon/i.test(l.getAttribute('rel')||'');})[0];
var icon=iconEl?String(iconEl.href||'').slice(0,500):'';
var iconData=window.__dailiesIconData||null;
var lines=function(el){var out=[],w=document.createTreeWalker(el,NodeFilter.SHOW_TEXT),n;while((n=w.nextNode())&&out.length<240){var p=n.parentNode&&n.parentNode.nodeName;var t=String(n.nodeValue||'').trim();if(t&&!/^(script|style|noscript|svg)$/i.test(p))out.push(t);}return out.join('\n');};
var sel='details,dialog,[role="dialog"],[id*="help" i],[class*="help" i],[id*="how" i],[class*="how-to" i],[class*="howto" i],[id*="rules" i],[class*="rules" i],[id*="instructions" i],[class*="instructions" i],[id*="tutorial" i],[class*="tutorial" i],[id*="about" i],[class*="about" i],[id*="faq" i],[class*="faq" i],[aria-label*="how" i],[aria-label*="help" i],[aria-label*="rules" i],[aria-label*="about" i]';
var help=q(sel).slice(0,14).map(lines).join('\n');
var shadow=[];q('*').slice(0,600).forEach(function(el){if(el.shadowRoot&&shadow.length<6){var st=lines(el.shadowRoot);if(st)shadow.push(st);}});
var text=((document.body&&document.body.innerText)||'')+(shadow.length?'\n'+shadow.join('\n'):'')+'\nHow to play\n'+help;
var frames=q('iframe[src]').filter(function(f){var r=f.getBoundingClientRect();return /^https?:/i.test(f.src)&&r.width>=150&&r.height>=150;}).slice(0,8).map(function(f){return String(f.src).slice(0,500);});
return JSON.stringify({title:document.title||'',url:location.href,icon:icon,iconData:iconData,meta:meta,ld:ld,frames:frames,text:text.replace(/[ \t\u00a0]+/g,' ').replace(/\n\s*\n+/g,'\n').slice(0,45000)});
}catch(e){return '{}';}})()"""
    }
}
