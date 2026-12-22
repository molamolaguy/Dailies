package com.dailygames.hub

import android.content.Context
import android.webkit.CookieManager
import androidx.core.content.edit
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

/**
 * New York Times Games account integration.
 *
 * Authenticates exclusively with the user's own `NYT-S` browser cookie stored in Android's
 * [CookieManager] after signing in on `myaccount.nytimes.com`. Nothing ever leaves the phone
 * except direct first-party HTTPS requests to `www.nytimes.com/svc/...`.
 */
object NytGamesSync {
    const val NYT_APP_PACKAGE = "com.nytimes.crossword"
    const val PREFS = "dailes_nyt_sync"
    private const val KEY_AUTO_SYNC = "auto_sync"
    private const val KEY_SELECTED_GAMES = "selected_games"
    private const val KEY_SESSION_EXPIRED = "session_expired"
    private const val KEY_LAST_SYNC_AT = "last_sync_at"
    private const val KEY_LAST_SUMMARY = "last_summary"
    private const val KEY_PENDING_RESULTS = "pending_results"
    private const val KEY_MUTE_ALERTS_WITH_NYT_APP = "mute_alerts_with_nyt_app"
    private const val KEY_OPEN_IN_NYT_APP = "open_in_nyt_app"
    private const val KEY_EVER_SIGNED_IN = "ever_signed_in"

    const val LOGIN_URL =
        "https://myaccount.nytimes.com/auth/enter-email?redirect_uri=https%3A%2F%2Fwww.nytimes.com%2Fcrosswords&response_type=cookie&client_id=games&application=crosswords"

    private const val NYT_ORIGIN = "https://www.nytimes.com"
    private const val BROWSER_UA =
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    private const val ARCHIVE_CHUNK_DAYS = 28
    private const val STATE_BATCH_IDS = 25
    private const val AUTO_SYNC_THROTTLE_MS = 45_000L
    private const val MAX_PENDING_RESULTS = 400

    private val syncInFlight = AtomicBoolean(false)
    private val importInFlight = AtomicBoolean(false)
    private val cancelImportFlag = AtomicBoolean(false)
    private val pendingLock = Any()
    private const val NYT_APP_CACHE_MS = 30_000L
    @Volatile private var cachedNytAppInstalled: Pair<Long, Boolean>? = null

    const val DAILIES_FONT_PATH_PREFIX = "/__dailies_assets/fonts/"
    private val SAFE_CSS_TOKEN_RE = Regex("^[#a-zA-Z0-9(),.%\\s/_+-]{1,120}$")
    private val WEBVIEW_TOKEN_RE = Regex(";\\s*wv\\b")
    private val WEBVIEW_VERSION_RE = Regex("\\s+Version/\\d+\\.\\d+(?=\\s+Chrome/)")

    internal fun sanitizeCssToken(raw: String?, fallback: String): String {
        val v = raw?.trim().orEmpty()
        return if (v.isNotEmpty() && SAFE_CSS_TOKEN_RE.matches(v)) v else fallback
    }

    /**
     * Strips Android WebView markers (`; wv` and `Version/4.0`) so NYT's `/svc/lire_ui/` endpoints
     * and anti-abuse protection treat the in-app sign-in WebView as standard mobile Chrome.
     */
    fun cleanWebViewUserAgent(rawUa: String?): String {
        val base = rawUa?.trim().takeUnless { it.isNullOrEmpty() } ?: BROWSER_UA
        return base
            .replace(WEBVIEW_TOKEN_RE, "")
            .replace(WEBVIEW_VERSION_RE, "")
            .replace(Regex("\\s{2,}"), " ")
            .trim()
    }

    /**
     * Injected into `myaccount.nytimes.com` and `auth.nytimes.com` inside [GameActivity] so the
     * "Continue with Google" SSO button and Google One Tap overlay — which Google blocks inside
     * Android WebViews (`403 disallowed_useragent`) — are hidden silently without gaps.
     */
    private const val NYT_OTP_FLOW_BRIDGE_JS: String = """
if(!window.__dailiesNytFetchPatched&&typeof window.fetch==='function'){
  window.__dailiesNytFetchPatched=true;
  var origFetch=window.fetch.bind(window);
  window.fetch=function(input,init){
    try{
      var u=typeof input==='string'?input:(input&&input.url?String(input.url):'');
      var isReqCode=u.indexOf('/svc/lire_ui/request-new-code')>=0&&u.indexOf('/register')<0;
      var isRedeem=u.indexOf('/svc/lire_ui/redeem-otc-code')>=0;
      if((isReqCode||isRedeem)&&init&&typeof init.body==='string'){
        var parsed=JSON.parse(init.body);
        if(parsed&&typeof parsed==='object'&&!parsed.flow_name){
          var flow=window.__dailiesResolvedOtpFlow||'new-regilite-flow';
          var copy1=Object.assign({},init,{body:JSON.stringify(Object.assign({},parsed,{flow_name:flow}))});
          if(isReqCode){
            return origFetch(input,copy1).then(function(res){
              if(res&&res.ok){
                window.__dailiesResolvedOtpFlow=flow;
                return res;
              }
              if(flow==='new-regilite-flow'){
                var alt='forgot-password-verification-code-flow';
                var copy2=Object.assign({},init,{body:JSON.stringify(Object.assign({},parsed,{flow_name:alt}))});
                return origFetch(input,copy2).then(function(res2){
                  if(res2&&res2.ok)window.__dailiesResolvedOtpFlow=alt;
                  return res2;
                });
              }
              return res;
            });
          }
          return origFetch(input,copy1);
        }
      }
    }catch(e){}
    return origFetch(input,init);
  };
  document.addEventListener('click',function(ev){
    try{
      var t=ev&&ev.target&&ev.target.closest?ev.target.closest('[data-testid="welcome-back-page"] [data-testid="create-password-button"],button.black-button[data-testid="create-password-button"]'):null;
      if(t)window.__dailiesPendingWelcomeOtp=Date.now();
    }catch(e){}
  },true);
}"""

    private const val NYT_OTP_SWEEP_JS: String = """
  if(window.__dailiesPendingWelcomeOtp&&(Date.now()-window.__dailiesPendingWelcomeOtp)<15000){
    var vForm=document.querySelector('[data-testid="enter-email-verification-form"]');
    var rBtn=vForm&&vForm.querySelector('[data-testid="re-enter-email-address-link"]');
    if(vForm&&rBtn&&!rBtn.disabled&&!rBtn.classList.contains('disabled')){
      window.__dailiesPendingWelcomeOtp=0;
      setTimeout(function(){try{rBtn.click();}catch(e){}},60);
    }
  }"""

    /**
     * True when [host] is NYT's first-party Lire authentication UI (`myaccount.nytimes.com` and
     * `myaccount-*.nytimes.com`), as opposed to NYT's Auth0 B2B Work/School SSO (`sso.nytimes.com`)
     * or game pages (`www.nytimes.com`).
     */
    fun isNytLireHost(host: String?): Boolean {
        val h = host?.trim()?.lowercase(Locale.US)?.trimEnd('.').orEmpty()
        return h == "myaccount.nytimes.com" ||
            (h.startsWith("myaccount") && h.endsWith(".nytimes.com"))
    }

    /** True when [host] is NYT's Auth0 Work/School Single Sign-On domain (`sso.nytimes.com`). */
    fun isNytWorkSsoHost(host: String?): Boolean {
        val h = host?.trim()?.lowercase(Locale.US)?.trimEnd('.').orEmpty()
        return h == "sso.nytimes.com" || h.endsWith(".sso.nytimes.com")
    }

    const val HIDE_GOOGLE_SSO_JS: String = """(function(){try{
var h=String(location&&location.hostname||'').toLowerCase().replace(/\.$/,'');
if(h.indexOf('nytimes.com')<0||h==='sso.nytimes.com'||/\.sso\.nytimes\.com$/.test(h))return;
var sid='dailies-hide-google-sso';
var css='[data-testid*="google" i]:not([data-testid^="welcome-back"]),[id*="google-login" i],[id*="google_login" i],[id*="google-sso" i],' +
  'button[aria-label*="Google" i],a[aria-label*="Google" i],a[href*="accounts.google.com"],' +
  'iframe[src*="accounts.google.com"],#credential_picker_container,#credential_picker_iframe,' +
  '[class*="g_id_signin"]{display:none!important;}';
var addStyle=function(){
  if(document.getElementById(sid))return;
  var root=document.head||document.documentElement;
  if(!root)return;
  var st=document.createElement('style');
  st.id=sid;
  st.textContent=css;
  root.appendChild(st);
};$NYT_OTP_FLOW_BRIDGE_JS
var sweep=function(){
  addStyle();
  if(!document.body)return;
  var nodes=document.querySelectorAll('button,a,[role="button"]');
  for(var i=0;i<nodes.length;i++){
    var el=nodes[i];
    var txt=String(el.textContent||'').replace(/\s+/g,' ').trim();
    var aria=String(el.getAttribute('aria-label')||'')+' '+String(el.getAttribute('data-testid')||'');
    if(/^(continue|sign\s*in|log\s*in)\s+with\s+google$/i.test(txt)||/google/i.test(aria)&&/(continue|sign|log|sso|oauth)/i.test(aria+' '+txt)){
      el.style.setProperty('display','none','important');
      var p=el.parentElement;
      if(p&&(p.tagName==='LI'||p.children.length===1)){
        p.style.setProperty('display','none','important');
      }
    }
  }$NYT_OTP_SWEEP_JS
};
addStyle();
sweep();
if(!window.__dailiesGoogleSweepObs){
  window.__dailiesGoogleSweepObs=true;
  document.addEventListener('DOMContentLoaded',sweep,{once:true});
  window.addEventListener('load',sweep,{once:true});
  var target=document.documentElement||document;
  if(target){
    var obs=new MutationObserver(function(){sweep();});
    obs.observe(target,{childList:true,subtree:true});
  }
}
}catch(e){}})();"""

    /**
     * Builds the document-start script for the in-app NYT Sign-In menu page so `myaccount.nytimes.com`
     * renders with Dailies' bundled `Google Sans Flex` font, rounded Material 3 card/input/pill shapes,
     * and exact active color theme (including Light, Pure Black AMOLED, Champagne Gold, Star Ruby, and
     * Dynamic Wallpaper palettes), while silently hiding Google Sign-In.
     */
    fun buildLoginThemeScript(themeJson: String? = null): String {
        val obj = runCatching {
            if (themeJson.isNullOrBlank()) null else JSONObject(themeJson)
        }.getOrNull()
        val light = obj?.optBoolean("light", false) ?: false
        val amoled = !light && (obj?.optBoolean("amoled", false) ?: false)
        val highContrast = obj?.optBoolean("highContrast", false) ?: false
        val gold = obj?.optBoolean("gold", false) ?: false
        val ruby = obj?.optBoolean("ruby", false) ?: false

        val primary = sanitizeCssToken(
            obj?.optString("primary"),
            when {
                ruby && light -> "#B00B2B"
                ruby -> "#E01A41"
                gold && light -> "#8A6616"
                gold -> "#DFB858"
                light -> "#5846AA"
                else -> "#BCB2FF"
            }
        )
        val primaryContainer = sanitizeCssToken(
            obj?.optString("primaryContainer"),
            when {
                ruby && light -> "#FFDCE3"
                ruby -> "#420B18"
                gold && light -> "#F8E7B9"
                gold -> "#3D2E0A"
                light -> "#E6DEFF"
                else -> "#3F2E88"
            }
        )
        val linkColor = sanitizeCssToken(
            obj?.optString("tertiary")?.takeIf { ruby || gold },
            when {
                ruby && light -> "#B00B2B"
                ruby -> "#FF758F"
                gold && light -> "#8A6616"
                gold -> "#F0D58C"
                else -> primary
            }
        )
        val onPrimary = sanitizeCssToken(
            obj?.optString("onPrimary"),
            when {
                ruby -> "#FFFFFF"
                gold && !light -> "#1F1605"
                gold -> "#FFFFFF"
                light -> "#FFFFFF"
                else -> "#231769"
            }
        )
        val surface = if (amoled) {
            "#000000"
        } else {
            sanitizeCssToken(obj?.optString("surface"), if (light) "#FEF7FF" else "#121118")
        }
        val cardBg = if (amoled) {
            "#000000"
        } else {
            sanitizeCssToken(obj?.optString("container"), if (light) "#F5EFFA" else "#1D1B24")
        }
        val inputBg = if (amoled) {
            "color-mix(in srgb, $primaryContainer 20%, #08080C)"
        } else {
            sanitizeCssToken(obj?.optString("containerLow"), if (light) "#FFFFFF" else "#17151F")
        }
        val secondaryBg = if (amoled) {
            "color-mix(in srgb, $primaryContainer 26%, #0B0B10)"
        } else {
            sanitizeCssToken(obj?.optString("containerHigh"), if (light) "#ECE6F2" else "#262330")
        }
        val outline = sanitizeCssToken(
            obj?.optString("outline"),
            if (light) "rgba(73, 69, 79, 0.22)" else "rgba(255, 255, 255, 0.14)"
        )
        val textPrimary = if (light) "#1C1B1F" else "#F4EFFA"
        val labelColor = if (light) "#322F37" else "#D5DCE6"
        val textMuted = if (light) "#605D66" else "#94A3B8"
        val placeholderColor = if (light) "#8A8593" else "#64748B"
        val borderPx = if (amoled) "1.5px" else "1px"
        val cardBorder = when {
            amoled && highContrast -> "rgba(255, 255, 255, 0.65)"
            amoled -> "color-mix(in srgb, $primary 60%, rgba(255, 255, 255, 0.26))"
            highContrast && light -> "rgba(28, 27, 31, 0.48)"
            highContrast -> "rgba(255, 255, 255, 0.45)"
            else -> outline
        }
        val inputBorder = when {
            amoled && highContrast -> "rgba(255, 255, 255, 0.58)"
            amoled -> "color-mix(in srgb, $primary 50%, rgba(255, 255, 255, 0.22))"
            light -> "rgba(73, 69, 79, 0.30)"
            else -> "rgba(255, 255, 255, 0.18)"
        }
        val secondaryBorder = when {
            amoled && highContrast -> "1.5px solid rgba(255, 255, 255, 0.58)"
            amoled -> "1px solid color-mix(in srgb, $primary 34%, rgba(255, 255, 255, 0.14))"
            else -> "$borderPx solid $cardBorder"
        }
        val primaryBtnBg = when {
            ruby && light -> "linear-gradient(135deg, #C40E31 0%, #8F051F 100%)"
            ruby -> "linear-gradient(135deg, #E61E45 0%, #AA0827 100%)"
            gold && light -> "linear-gradient(135deg, #9E7720 0%, #7D5C14 100%)"
            gold -> "linear-gradient(135deg, #F2D57E 0%, #C89938 100%)"
            else -> primary
        }
        val primaryBtnBorder = when {
            ruby && light -> "1px solid rgba(176, 11, 43, 0.34)"
            ruby -> "1px solid rgba(255, 194, 206, 0.34)"
            gold && light -> "1px solid rgba(138, 102, 22, 0.34)"
            gold -> "1px solid rgba(255, 236, 179, 0.38)"
            else -> "0"
        }
        val primaryBtnText = when {
            ruby -> "#FFFFFF"
            gold && !light -> "#1F1605"
            gold -> "#FFFFFF"
            else -> onPrimary
        }
        val errorFg = if (light) "#B3261E" else "#FDA4AF"
        val errorBg = if (light) "rgba(179, 38, 30, 0.08)" else "rgba(244, 63, 94, 0.14)"
        val errorBorder = if (light) "rgba(179, 38, 30, 0.28)" else "rgba(251, 113, 133, 0.34)"
        val successBg = if (light) "rgba(22, 101, 52, 0.08)" else "rgba(16, 185, 129, 0.14)"
        val successBorder = if (light) "rgba(22, 101, 52, 0.26)" else "rgba(52, 211, 153, 0.34)"
        val scheme = if (light) "light" else "dark"

        val css = """
@font-face {
  font-family: 'Google Sans Flex';
  src: url('${DAILIES_FONT_PATH_PREFIX}GoogleSansFlex-LatinExt.woff2') format('woff2');
  font-weight: 400 800;
  font-style: normal;
  font-display: swap;
  unicode-range: U+0100-02BA, U+02BD-02C5, U+02C7-02CC, U+02CE-02D7, U+02DD-02FF, U+0300-0309, U+0323, U+0329, U+1D00-1DBF, U+1E00-1E9F, U+1EF2-1EFF, U+2020, U+20A0-20AB, U+20AD-20C1, U+2113, U+2C60-2C7F, U+A720-A7FF;
}
@font-face {
  font-family: 'Google Sans Flex';
  src: url('${DAILIES_FONT_PATH_PREFIX}GoogleSansFlex.woff2') format('woff2');
  font-weight: 400 800;
  font-style: normal;
  font-display: swap;
  unicode-range: U+0000-00FF, U+0102, U+0131, U+0152-0153, U+02BB-02BC, U+02C6, U+02DA, U+02DC, U+0300-0309, U+0323, U+0329, U+2000-206F, U+20AC, U+2122, U+2212, U+FEFF, U+FFFD;
}
:root, html {
  color-scheme: $scheme !important;
  background-color: $surface !important;
  height: auto !important;
}
html, body, #myAccountAuth, #myaccount-auth, #app, main, .full-page {
  background: $surface !important;
  color: $textPrimary !important;
  font-family: 'Google Sans Flex', 'Google Sans', Roboto, system-ui, sans-serif !important;
  -webkit-font-smoothing: antialiased;
  height: auto !important;
  min-height: 0 !important;
}
*, *::before, *::after {
  box-sizing: border-box !important;
  font-family: 'Google Sans Flex', 'Google Sans', Roboto, system-ui, sans-serif !important;
  font-optical-sizing: auto;
  letter-spacing: normal !important;
  -webkit-tap-highlight-color: transparent !important;
}
[class*="NoWrap"],
[class*="Nobr"],
[class*="noWrap"] {
  white-space: normal !important;
}
header, [role="banner"], [data-testid="masthead"], [class*="PageHeader"], [class*="Masthead"] {
  display: none !important;
}
[data-testid*="google" i]:not([data-testid^="welcome-back"]),
[id*="google-login" i], [id*="google_login" i], [id*="google-sso" i],
#js-google-oauth-login, button[aria-label*="Google" i], a[aria-label*="Google" i],
a[href*="accounts.google.com"], iframe[src*="accounts.google.com"],
#credential_picker_container, #credential_picker_iframe, [class*="g_id_signin"] {
  display: none !important;
}
#myAccountAuth > div,
.edabiy60,
[class$="-Container"] {
  flex: 0 0 auto !important;
  height: auto !important;
  min-height: 0 !important;
  min-width: 0 !important;
  max-width: none !important;
  width: 100% !important;
  margin: 0 !important;
  padding: 0 !important;
  background: transparent !important;
}
[data-testid="main-page-body"] {
  max-width: 460px !important;
  width: calc(100% - 32px) !important;
  height: auto !important;
  min-height: 0 !important;
  flex: 0 0 auto !important;
  margin: 10px auto 16px !important;
  padding: 20px 18px !important;
  background: $cardBg !important;
  border: $borderPx solid $cardBorder !important;
  border-radius: 24px !important;
  box-shadow: none !important;
  overflow-x: hidden !important;
}
[data-testid="main-page-body"] form,
[data-testid="main-page-body"] fieldset,
[data-testid="main-page-body"] div:where(:not([class*="FieldBox"], [class*="ErrorContainer"], [data-testid="unified-error"], [data-testid="api-error"], [data-testid="top-level-error"], [class*="emailContainer"], [class*="Banner"])) {
  background: transparent !important;
  background-color: transparent !important;
  box-shadow: none !important;
  height: auto !important;
  min-height: 0 !important;
}
[class*="FormBox"],
[class*="StyledForm"],
[data-testid="welcome-back-page"],
[class*="containerStyle"] {
  background: transparent !important;
  background-color: transparent !important;
  height: auto !important;
  min-height: 0 !important;
  max-width: none !important;
  width: 100% !important;
  flex: 0 0 auto !important;
  padding: 0 !important;
  margin: 0 !important;
}
h1, h2,
[data-testid="email-verification-headline"],
[data-testid="create-password-headline"],
[data-testid="create-password-title"],
[data-testid="account-ready-headline"],
[data-testid="locked-account-heading"] {
  font-size: 18px !important;
  font-weight: 750 !important;
  line-height: 1.32 !important;
  letter-spacing: -0.015em !important;
  color: $textPrimary !important;
  text-align: left !important;
  margin: 0 0 8px 0 !important;
  padding: 0 !important;
  white-space: normal !important;
  overflow-wrap: break-word !important;
}
h3,
p,
[class*="RegiliteBody"],
[class*="LoginSubheader"],
[class*="Subheader"],
[class*="Subhead"],
[class*="Description"],
[class*="Subtitle"],
[class*="HelperText"],
[data-testid="welcome-back-subheading"],
[data-testid="create-password-text"],
[data-testid="create-password-contact-us"],
[data-testid="email-verification-body"],
[data-testid="email-verification-subheading"],
[data-testid="create-password-explanation"],
[data-testid="account-ready-explanation"] {
  color: $textMuted !important;
  font-size: 13px !important;
  font-weight: 450 !important;
  line-height: 1.5 !important;
  text-align: left !important;
  width: 100% !important;
  max-width: 100% !important;
  height: auto !important;
  min-height: 0 !important;
  white-space: normal !important;
  overflow-wrap: break-word !important;
  margin: 0 !important;
}
button + p,
[class*="buttonWrapper"] + p,
[data-testid^="switch-to-"] + p {
  margin-top: 14px !important;
}
[data-testid="welcome-back-subheading"],
[data-testid="email-verification-body"],
[data-testid="email-verification-subheading"],
[data-testid="create-password-explanation"],
[data-testid="account-ready-explanation"] {
  padding-top: 4px !important;
  padding-bottom: 8px !important;
}
[data-testid="create-password-text"],
[data-testid="create-password-contact-us"] {
  padding-top: 14px !important;
}
h3 #email,
h3 strong,
h3 b,
p #email,
p strong,
p b,
[data-testid="verify-email-address"] {
  color: $textPrimary !important;
  font-weight: 650 !important;
  overflow-wrap: anywhere !important;
}
[class*="emailContainer"],
[data-testid="main-page-body"] [class*="emailContainer"],
[class*="Banner"],
[data-testid="main-page-body"] [class*="Banner"] {
  background: $inputBg !important;
  background-color: $inputBg !important;
  border: 1px solid $inputBorder !important;
  border-radius: 16px !important;
  padding: 14px !important;
  margin: 12px 0 !important;
  width: 100% !important;
}
[class*="checkInboxHeading"] {
  color: $textPrimary !important;
  font-size: 14.5px !important;
  font-weight: 700 !important;
}
[class*="emailMessage"] {
  color: $textMuted !important;
  font-size: 12.5px !important;
  line-height: 1.48 !important;
}
[aria-label="Email icon"] path {
  fill: $linkColor !important;
}
[class*="FieldHolder"] {
  padding-top: 12px !important;
  border: 0 !important;
}
label:not([aria-hidden="true"]),
[class*="VerificationLabel"] {
  display: block !important;
  width: 100% !important;
  max-width: 100% !important;
  color: $labelColor !important;
  font-size: 12.5px !important;
  font-weight: 650 !important;
  line-height: 1.35 !important;
  margin: 0 0 6px 0 !important;
  padding: 0 !important;
  text-align: left !important;
}
fieldset[type="hidden"],
[class*="FieldBox"]:has(> input[type="hidden"]),
[class*="HiddenInput"],
input[type="hidden"] {
  display: none !important;
  max-height: 0 !important;
  height: 0 !important;
  min-height: 0 !important;
  padding: 0 !important;
  margin: 0 !important;
  border: 0 !important;
  opacity: 0 !important;
  pointer-events: none !important;
}
[class*="FieldBox"],
[class*="FieldBox"][disabled] {
  display: flex !important;
  align-items: center !important;
  opacity: 1 !important;
  background: $inputBg !important;
  background-color: $inputBg !important;
  border: $borderPx solid $inputBorder !important;
  border-radius: 16px !important;
  overflow: hidden !important;
  outline: none !important;
  box-shadow: none !important;
  transition: border-color 150ms ease, box-shadow 150ms ease !important;
}
[class*="FieldBox"]:focus-within {
  border-color: $linkColor !important;
  box-shadow: 0 0 0 1px $linkColor !important;
  outline: none !important;
}
[class*="FieldBox"]:has(input[aria-invalid="true"]) {
  border-color: $errorFg !important;
}
[class*="FieldBox"] input[class*="InputBox"] {
  background: transparent !important;
  background-color: transparent !important;
  color: $textPrimary !important;
  caret-color: $linkColor !important;
  border: 0 !important;
  border-radius: 0 !important;
  padding: 0 14px !important;
  height: 46px !important;
  min-height: 46px !important;
  font-size: 14px !important;
  font-weight: 500 !important;
  box-shadow: none !important;
  outline: none !important;
}
[class*="FieldBox"] input[class*="InputBox"]:disabled,
[class*="FieldBox"] input[class*="InputBox"][readonly] {
  opacity: 1 !important;
  background: transparent !important;
  background-color: transparent !important;
  color: $textMuted !important;
  -webkit-text-fill-color: $textMuted !important;
}
input:not([class*="InputBox"]):not([type="hidden"]):not([type="checkbox"]):not([type="radio"]):not([class*="HiddenInput"]):not([aria-hidden="true"]) {
  background: $inputBg !important;
  background-color: $inputBg !important;
  color: $textPrimary !important;
  caret-color: $linkColor !important;
  border: $borderPx solid $inputBorder !important;
  border-radius: 16px !important;
  padding: 12px 14px !important;
  min-height: 46px !important;
  font-size: 14px !important;
  font-weight: 500 !important;
  box-shadow: none !important;
  outline: none !important;
}
input:not([class*="InputBox"]):not([type="hidden"]):not([type="checkbox"]):not([type="radio"]):not([class*="HiddenInput"]):focus {
  border-color: $linkColor !important;
  box-shadow: 0 0 0 1px $linkColor !important;
}
[class*="VerificationInputsContainer"],
[data-testid="email-verification-inputs"] {
  width: 100% !important;
  max-width: 100% !important;
  align-items: stretch !important;
  margin-top: 8px !important;
}
[class*="VerificationInputs"] {
  display: flex !important;
  align-items: center !important;
  gap: 8px !important;
  width: 100% !important;
}
input[data-testid^="verification-"],
input[name="verificationCode"],
input[class*="VerificationInput"],
input[class*="VerificationCodeInput"] {
  width: 100% !important;
  height: 48px !important;
  min-height: 48px !important;
  border-radius: 16px !important;
  text-align: center !important;
  font-size: 19px !important;
  font-weight: 750 !important;
  letter-spacing: 0.24em !important;
  padding: 0 12px !important;
}
[data-testid="email-verification-inputs"]:has([class*="ErrorContainer"]) input[data-testid^="verification-"],
form:has([data-testid="unified-error"]:not(:empty):not([class*="-hidden"])) input[data-testid="verification-code"],
input[data-testid="verification-code"][aria-invalid="true"] {
  border-color: $errorFg !important;
}
input[type="checkbox"] {
  accent-color: $primary !important;
  color-scheme: $scheme !important;
}
input[type="checkbox"][class*="CheckBox"] {
  background: $inputBg !important;
  background-color: $inputBg !important;
  border: $borderPx solid $inputBorder !important;
  border-radius: 5px !important;
}
input[type="checkbox"][class*="CheckBox"]:checked {
  background: $primaryBtnBg !important;
  border-color: transparent !important;
}
[class*="IconCheckHolder"] svg path {
  fill: $primaryBtnText !important;
}
input::placeholder {
  color: $placeholderColor !important;
  opacity: 1 !important;
}
input:-webkit-autofill,
input:-webkit-autofill:hover,
input:-webkit-autofill:focus {
  -webkit-box-shadow: 0 0 0 40px ${if (amoled) "#0D080C" else if (light) "#FFFFFF" else "#17151F"} inset !important;
  -webkit-text-fill-color: $textPrimary !important;
}
input[maxlength="1"]:not([class*="HiddenInput"]) {
  border-radius: 14px !important;
  padding: 10px 0 !important;
  text-align: center !important;
  font-size: 18px !important;
  font-weight: 750 !important;
  letter-spacing: normal !important;
}
[class*="WidgetButton"],
button[data-testid="edit-email"],
button[data-testid="show-password"],
button[aria-label*="password" i],
button[data-testid*="show" i],
button[data-testid*="toggle" i] {
  opacity: 1 !important;
  background: transparent !important;
  background-color: transparent !important;
  color: $linkColor !important;
  border: 0 !important;
  border-radius: 10px !important;
  box-shadow: none !important;
  font-size: 12.5px !important;
  font-weight: 700 !important;
  padding: 0 14px !important;
  min-height: 36px !important;
  height: auto !important;
  width: auto !important;
  flex-shrink: 0 !important;
}
[class*="WidgetButton"] * {
  color: $linkColor !important;
}
.black-button,
button.black-button,
a.black-button,
button.black-button[data-testid="create-password-button"],
button[data-testid="re-enter-email-address-link"],
a[data-testid="re-enter-email-address-link"],
[class*="resendLink"],
[class*="resendMessageText"] a {
  display: inline !important;
  width: auto !important;
  height: auto !important;
  min-height: 0 !important;
  padding: 0 !important;
  margin: 0 !important;
  background: transparent !important;
  background-color: transparent !important;
  border: 0 !important;
  border-radius: 0 !important;
  box-shadow: none !important;
  color: $linkColor !important;
  font-size: inherit !important;
  font-weight: 700 !important;
  line-height: inherit !important;
  text-decoration: underline !important;
  text-underline-offset: 3px !important;
  vertical-align: baseline !important;
}
.black-button.disabled,
.black-button:disabled,
[class*="disabledSpan"] {
  color: $textMuted !important;
  opacity: 0.72 !important;
  text-decoration: none !important;
  font-weight: 500 !important;
}
button[class*="backButton"],
[class*="moreLoginOptions"] {
  display: inline-flex !important;
  align-items: center !important;
  gap: 6px !important;
  width: auto !important;
  height: auto !important;
  min-height: 32px !important;
  padding: 4px 0 !important;
  margin: 0 0 10px 0 !important;
  background: transparent !important;
  background-color: transparent !important;
  border: 0 !important;
  box-shadow: none !important;
  color: $linkColor !important;
  font-size: 13px !important;
  font-weight: 700 !important;
}
button[class*="backButton"] *,
[class*="moreLoginOptions"] * {
  color: $linkColor !important;
  text-decoration: none !important;
}
button[class*="backButton"] svg path,
[class*="moreLoginOptions"] svg path {
  fill: $linkColor !important;
}
[class*="buttonWrapper"] {
  padding-top: 16px !important;
  width: 100% !important;
}
button[type="submit"],
button[class*="primaryButton"],
button[data-testid*="submit"],
button[data-testid="register-button"],
button[data-testid="login-button"],
button[data-testid="continue-button"],
button[data-testid="resend-email"],
button[data-testid="account-ready-button"] {
  display: inline-flex !important;
  align-items: center !important;
  justify-content: center !important;
  width: 100% !important;
  background: $primaryBtnBg !important;
  color: $primaryBtnText !important;
  border: $primaryBtnBorder !important;
  border-radius: 9999px !important;
  height: 46px !important;
  min-height: 46px !important;
  line-height: 1.2 !important;
  padding: 0 20px !important;
  font-size: 14px !important;
  font-weight: 750 !important;
  text-decoration: none !important;
  box-shadow: none !important;
  transition: transform 140ms ease, border-radius 140ms ease, filter 140ms ease !important;
}
button[type="submit"] *,
button[class*="primaryButton"] *,
button[data-testid*="submit"] *,
button[data-testid="register-button"] *,
button[data-testid="login-button"] *,
button[data-testid="continue-button"] *,
button[data-testid="resend-email"] *,
button[data-testid="account-ready-button"] * {
  color: $primaryBtnText !important;
  text-decoration: none !important;
}
button[type="submit"] svg path,
button[class*="primaryButton"] svg path {
  fill: $primaryBtnText !important;
}
button[type="submit"]:active,
button[class*="primaryButton"]:active,
button[data-testid*="submit"]:active {
  border-radius: 14px !important;
  transform: scale(0.985) !important;
}
[class*="ButtonsMainContainer"] {
  padding-top: 6px !important;
}
[class*="ButtonContainer"] {
  padding-top: 10px !important;
}
[data-testid$="-sso-button"],
[data-testid="b2b-sso"],
[data-testid^="switch-to-"],
[class*="ButtonContainer"] button,
button[class*="secondaryButton"],
button[class*="SecondaryButton"],
button[class*="MagicLink"],
button.css-1g8ewsb-Button {
  display: inline-flex !important;
  align-items: center !important;
  justify-content: center !important;
  gap: 8px !important;
  width: 100% !important;
  background: $secondaryBg !important;
  background-color: $secondaryBg !important;
  color: $textPrimary !important;
  border: $secondaryBorder !important;
  border-radius: 9999px !important;
  height: 44px !important;
  min-height: 44px !important;
  line-height: 1.25 !important;
  padding: 0 18px !important;
  font-size: 13.5px !important;
  font-weight: 650 !important;
  text-decoration: none !important;
  box-shadow: none !important;
  transition: transform 140ms ease, border-radius 140ms ease !important;
}
button[class*="MagicLink"] {
  margin-top: 10px !important;
}
[data-testid$="-sso-button"] *,
[data-testid="b2b-sso"] *,
[data-testid^="switch-to-"] *,
[class*="ButtonContainer"] button *,
button[class*="secondaryButton"] *,
button[class*="SecondaryButton"] *,
button[class*="MagicLink"] *,
button.css-1g8ewsb-Button * {
  color: $textPrimary !important;
  text-decoration: none !important;
  position: static !important;
  margin-top: 0 !important;
}
[class*="ButtonIcon"] {
  display: inline-flex !important;
  align-items: center !important;
  justify-content: center !important;
  margin-right: 0 !important;
}
[class*="ButtonText"] {
  margin-left: 2px !important;
}
[data-testid$="-sso-button"]:active,
[data-testid="b2b-sso"]:active,
[data-testid^="switch-to-"]:active,
[class*="ButtonContainer"] button:active,
button[class*="secondaryButton"]:active,
button[class*="MagicLink"]:active {
  border-radius: 14px !important;
  transform: scale(0.985) !important;
}
[data-provider="apple"] svg path,
[data-testid$="-sso-button"] svg path[fill="black"],
[data-testid$="-sso-button"] svg path[fill="#000"],
[data-testid$="-sso-button"] svg path[fill="#000000"],
[class*="ButtonContainer"] button svg path[fill="black"] {
  fill: $textPrimary !important;
}
a {
  color: $linkColor !important;
  text-decoration: none !important;
  font-weight: 650 !important;
}
.legal-disclaimer,
.legal-disclaimer p,
[class*="legalDisclaimer"],
[class*="legalDisclaimer"] p,
[class*="legaleseLinks"],
[class*="legaleseLinks"] span,
[class*="ConsentChildren"],
[class*="ConsentChildren"] *,
[class*="CheckBox"] label,
[class*="Consent"] label,
#email-verification-help-container,
#email-verification-help-container * {
  color: $textMuted !important;
  font-size: 11.5px !important;
  line-height: 1.5 !important;
  white-space: normal !important;
  overflow-wrap: break-word !important;
}
#email-verification-help-container a {
  color: $linkColor !important;
  font-weight: 650 !important;
}
.legal-disclaimer,
.legal-disclaimer p,
[class*="legalDisclaimer"],
[class*="legalDisclaimer"] p {
  text-align: center !important;
}
.legal-disclaimer a,
[class*="legalDisclaimer"] a,
[class*="legaleseLinks"] a {
  color: $linkColor !important;
  font-weight: 650 !important;
}
[class*="collapseSsoLegal"] {
  margin-top: 18px !important;
}
[class*="resendMessageContainer"] {
  width: 100% !important;
  max-width: 100% !important;
  align-items: stretch !important;
  padding-top: 12px !important;
}
[class*="resendMessageText"] {
  width: 100% !important;
  max-width: 100% !important;
  height: auto !important;
  min-height: 0 !important;
  margin: 14px 0 0 0 !important;
  padding: 0 !important;
  color: $textMuted !important;
  font-size: 12.5px !important;
  font-weight: 450 !important;
  line-height: 1.48 !important;
  text-align: center !important;
  white-space: normal !important;
  overflow-wrap: break-word !important;
}
hr, [class*="Divider"], [class*="Separator"] {
  border-color: $cardBorder !important;
  color: $textMuted !important;
}
[class*="Divider"] span, [class*="Separator"] span {
  background: $cardBg !important;
  color: $textMuted !important;
  font-size: 11.5px !important;
}
img[class*="errorImage"],
[class*="ErrorIconContainer"] img,
[data-testid="error-icon"] {
  ${if (!light) "filter: brightness(1.35) saturate(1.1) !important;" else ""}
}
img[class*="errorImage"] {
  margin-top: 7px !important;
}
[data-testid="error-message"] {
  background: transparent !important;
  color: $errorFg !important;
  font-size: 12px !important;
  font-weight: 600 !important;
  line-height: 1.42 !important;
  margin-top: 6px !important;
  padding-top: 0 !important;
  padding-right: 0 !important;
  padding-bottom: 0 !important;
  border: 0 !important;
  white-space: normal !important;
  overflow-wrap: break-word !important;
}
img[class*="errorImage"] + [data-testid="error-message"] {
  padding-left: 22px !important;
}
[data-testid="error-message"] span {
  background: transparent !important;
  color: $errorFg !important;
  font-size: 12px !important;
  font-weight: 600 !important;
  line-height: 1.42 !important;
  padding: 0 !important;
  border: 0 !important;
  white-space: normal !important;
  overflow-wrap: break-word !important;
}
[class*="ErrorContainer"],
[data-testid="main-page-body"] [class*="ErrorContainer"] {
  display: flex !important;
  flex-direction: row !important;
  align-items: flex-start !important;
  justify-content: flex-start !important;
  gap: 8px !important;
  width: 100% !important;
  max-width: 100% !important;
  height: auto !important;
  min-height: 0 !important;
  flex: 0 0 auto !important;
  margin: 10px 0 6px 0 !important;
  padding: 10px 12px !important;
  background: $errorBg !important;
  background-color: $errorBg !important;
  border: 1px solid $errorBorder !important;
  border-radius: 14px !important;
}
[class*="ErrorIconContainer"] {
  flex: 0 0 auto !important;
  padding-top: 1px !important;
  margin: 0 !important;
}
[class*="ErrorMessage"] {
  flex: 1 1 auto !important;
  min-width: 0 !important;
  margin: 0 !important;
  padding: 0 !important;
  color: $errorFg !important;
  font-size: 12.5px !important;
  font-weight: 600 !important;
  line-height: 1.44 !important;
  text-align: left !important;
  white-space: normal !important;
  overflow-wrap: break-word !important;
  word-break: normal !important;
}
[data-testid="unified-error"]:empty,
[data-testid="unified-error"][class*="-hidden"],
[data-testid="api-error"]:empty,
[data-testid="api-error"][class*="-hidden"],
[data-testid="top-level-error"]:empty,
[data-testid="top-level-error"][class*="-hidden"] {
  display: none !important;
}
[data-testid="unified-error"]:not(:empty):not([class*="-hidden"]),
[data-testid="main-page-body"] [data-testid="unified-error"]:not(:empty):not([class*="-hidden"]),
[data-testid="api-error"]:not(:empty):not([class*="-hidden"]),
[data-testid="main-page-body"] [data-testid="api-error"]:not(:empty):not([class*="-hidden"]),
[data-testid="top-level-error"]:not(:empty):not([class*="-hidden"]),
[data-testid="main-page-body"] [data-testid="top-level-error"]:not(:empty):not([class*="-hidden"]) {
  display: block !important;
  width: 100% !important;
  max-width: 100% !important;
  height: auto !important;
  max-height: none !important;
  overflow: visible !important;
  opacity: 1 !important;
  transform: none !important;
  background: $errorBg !important;
  background-color: $errorBg !important;
  background-image: none !important;
  border: 1px solid $errorBorder !important;
  border-radius: 14px !important;
  padding: 10px 12px !important;
  margin: 10px 0 6px 0 !important;
  color: $errorFg !important;
  font-size: 12.5px !important;
  font-weight: 600 !important;
  line-height: 1.44 !important;
  text-align: left !important;
  white-space: normal !important;
  overflow-wrap: break-word !important;
}
[data-testid="unified-error"] *,
[data-testid="api-error"] *,
[data-testid="top-level-error"] * {
  color: $errorFg !important;
  font-size: 12.5px !important;
  font-weight: 600 !important;
  line-height: 1.44 !important;
  max-height: none !important;
  white-space: normal !important;
  overflow-wrap: break-word !important;
}
[data-testid="unified-error"] a,
[data-testid="api-error"] a,
[data-testid="top-level-error"] a,
[data-testid="unified-error"] a strong,
[data-testid="api-error"] a strong,
[data-testid="top-level-error"] a strong {
  color: $textPrimary !important;
  text-decoration: underline !important;
  text-underline-offset: 2px !important;
  white-space: normal !important;
}
[class*="ErrorModalBackdrop"],
[class*="SuccessModalBackdrop"] {
  position: fixed !important;
  bottom: 24px !important;
  left: 16px !important;
  right: 16px !important;
  width: auto !important;
  max-width: 428px !important;
  margin: 0 auto !important;
  background: $secondaryBg !important;
  background-color: $secondaryBg !important;
  border: $borderPx solid $errorBorder !important;
  border-radius: 18px !important;
  box-shadow: 0 14px 32px rgba(0, 0, 0, 0.55) !important;
  z-index: 9999 !important;
}
[class*="SuccessModalBackdrop"] {
  border-color: $successBorder !important;
  background: ${if (amoled) "color-mix(in srgb, #064E3B 26%, #0B0B10)" else secondaryBg} !important;
}
[class*="ModalBody"] {
  display: flex !important;
  align-items: center !important;
  gap: 10px !important;
  width: 100% !important;
  padding: 12px 14px !important;
}
[class*="ModalText"],
[class*="ModalText"] * {
  color: $textPrimary !important;
  font-size: 12.5px !important;
  line-height: 1.42 !important;
  margin: 0 !important;
  flex: 1 1 auto !important;
  min-width: 0 !important;
  white-space: normal !important;
  overflow-wrap: anywhere !important;
}
[data-testid="close-icon"] {
  flex: 0 0 auto !important;
  ${if (!light) "filter: invert(1) opacity(0.82) !important;" else "opacity: 0.72 !important;"}
}
footer, [class*="PageFooter"], [class*="Footer"] {
  background: transparent !important;
  border-top: 0 !important;
  color: $textMuted !important;
  margin: 4px auto 0 !important;
  padding: 4px 20px 24px !important;
}
[class*="footerItems"] {
  max-width: 440px !important;
  display: flex !important;
  flex-wrap: wrap !important;
  align-items: center !important;
  justify-content: center !important;
  gap: 6px 14px !important;
  padding: 0 !important;
  margin: 0 !important;
}
[class*="footerItems"] li {
  display: inline-flex !important;
  align-items: center !important;
  padding: 0 !important;
  margin: 0 !important;
}
footer *, [class*="PageFooter"] *, [class*="Footer"] * {
  color: $textMuted !important;
  font-size: 11px !important;
  line-height: 1.4 !important;
  margin: 0 !important;
  padding: 0 !important;
  background: transparent !important;
}
""".trimIndent()

        val jsCssLiteral = JSONObject.quote(css)
        val extDarkSurfaceLiteral = JSONObject.quote(surface)
        val extInvAmount = if (amoled) "1" else "0.928"
        val isLightLiteral = if (light) "true" else "false"
        return """(function(){try{
var h=String(location&&location.hostname||'').toLowerCase().replace(/\.$/,'');
if(!h)return;
var isLire=h==='myaccount.nytimes.com'||/^myaccount[-.].*\.nytimes\.com$/.test(h);
if(!isLire){
  var isLight=$isLightLiteral;
  var darkSurface=$extDarkSurfaceLiteral;
  var isTop=true;
  try{isTop=window===window.top;}catch(e){isTop=false;}
  var extId='dailies-ext-sso-theme';
  var mediaSel='video,canvas,img:not([id*="logo" i]):not([class*="logo" i]):not([alt*="logo" i]):not([alt*="New York Times" i]):not([src*=".svg" i])';
  var parseRgba=function(str){
    var m=/rgba?\(\s*(\d+)[\s,]+(\d+)[\s,]+(\d+)(?:[\s,/]+([0-9.]+))?\s*\)/i.exec(String(str||''));
    if(!m)return null;
    return{r:+m[1],g:+m[2],b:+m[3],a:m[4]===undefined?1:+m[4]};
  };
  var lumOf=function(c){return 0.2126*c.r+0.7152*c.g+0.0722*c.b;};
  var setExtCss=function(nextCss){
    var root=document.head||document.documentElement;
    if(!root)return;
    var st=document.getElementById(extId);
    if(!st){
      st=document.createElement('style');
      st.id=extId;
      st.textContent=nextCss;
      root.appendChild(st);
    }else if(st.textContent!==nextCss){
      st.textContent=nextCss;
    }
  };
  var hasNativeDark=function(){
    var de=document.documentElement;
    if(!de)return false;
    var st=document.getElementById(extId);
    if(st)st.disabled=true;
    try{
      var metas=document.querySelectorAll('meta[name="color-scheme" i]');
      for(var i=0;i<metas.length;i++){
        var mc=String(metas[i].getAttribute('content')||'');
        if(/\bdark\b/i.test(mc))return true;
      }
      var rcs=window.getComputedStyle(de);
      if(/\bdark\b/i.test(String(rcs&&rcs.colorScheme||'')))return true;
      var rBg=parseRgba(rcs&&rcs.backgroundColor);
      if(rBg&&rBg.a>0.2&&lumOf(rBg)<110)return true;
      var body=document.body;
      if(body){
        var bcs=window.getComputedStyle(body);
        if(/\bdark\b/i.test(String(bcs&&bcs.colorScheme||'')))return true;
        var bBg=parseRgba(bcs&&bcs.backgroundColor);
        if(bBg&&bBg.a>0.2&&lumOf(bBg)<110)return true;
        if((!rBg||rBg.a<=0.2)&&(!bBg||bBg.a<=0.2)){
          var bFg=parseRgba(bcs&&bcs.color);
          if(bFg&&bFg.a>0.4&&lumOf(bFg)>165)return true;
        }
      }
      return false;
    }finally{
      if(st)st.disabled=false;
    }
  };
  var applyExt=function(){
    if(isLight){
      if(isTop){
        setExtCss(':root,html{color-scheme:light;background-color:#FFFFFF;}:where(body){background-color:#FFFFFF;}');
      }else{
        var old=document.getElementById(extId);
        if(old&&old.parentNode)old.parentNode.removeChild(old);
      }
      return;
    }
    if(!isTop){
      setExtCss(mediaSel+'{filter:invert(1) hue-rotate(180deg)!important;}');
      return;
    }
    if(document.readyState==='loading'&&!document.body)return;
    if(hasNativeDark()){
      setExtCss(':root,html{color-scheme:dark;background-color:'+darkSurface+';}');
    }else{
      setExtCss(
        'html{background-color:#FFFFFF!important;color-scheme:light!important;min-height:100%!important;' +
        'filter:invert($extInvAmount) hue-rotate(180deg)!important;}' +
        ':where(body){background-color:#FFFFFF;}' +
        mediaSel+'{filter:invert(1) hue-rotate(180deg)!important;}'
      );
    }
  };
  applyExt();
  if(!window.__dailiesExtSsoBound){
    window.__dailiesExtSsoBound=true;
    document.addEventListener('DOMContentLoaded',function(){
      applyExt();
      setTimeout(applyExt,250);
    },{once:true});
    window.addEventListener('load',applyExt,{once:true});
  }
  return;
}
var sid='dailies-nyt-menu-theme';
var css=$jsCssLiteral;
var applyStyle=function(){
  var st=document.getElementById(sid);
  if(!st){
    var root=document.head||document.documentElement;
    if(!root)return;
    st=document.createElement('style');
    st.id=sid;
    st.textContent=css;
    root.appendChild(st);
  }else if(st.textContent!==css){
    st.textContent=css;
  }
};$NYT_OTP_FLOW_BRIDGE_JS
var sweep=function(){
  applyStyle();
  if(!document.body)return;
  var nodes=document.querySelectorAll('button,a,[role="button"]');
  for(var i=0;i<nodes.length;i++){
    var el=nodes[i];
    var txt=String(el.textContent||'').replace(/\s+/g,' ').trim();
    var aria=String(el.getAttribute('aria-label')||'')+' '+String(el.getAttribute('data-testid')||'');
    if(/^(continue|sign\s*in|log\s*in)\s+with\s+google$/i.test(txt)||(/google/i.test(aria)&&/(continue|sign|log|sso|oauth)/i.test(aria+' '+txt))){
      el.style.setProperty('display','none','important');
      var p=el.parentElement;
      if(p&&(p.tagName==='LI'||p.children.length===1)){
        p.style.setProperty('display','none','important');
      }
    }
  }$NYT_OTP_SWEEP_JS
};
applyStyle();
sweep();
if(!window.__dailiesNytThemeObs){
  window.__dailiesNytThemeObs=true;
  document.addEventListener('DOMContentLoaded',sweep,{once:true});
  window.addEventListener('load',sweep,{once:true});
  var target=document.documentElement||document;
  if(target){
    var obs=new MutationObserver(function(){sweep();});
    obs.observe(target,{childList:true,subtree:true});
  }
}
}catch(e){}})();"""
    }

    enum class NytGame(
        val key: String,
        val title: String,
        val canonicalUrl: String,
        val pathPrefix: String,
        val moogleGame: String,
        val archiveSlug: String?,
        val liveCrosswordV6Slug: String?,
        val launchDate: String,
        val easternAnchored: Boolean
    ) {
        WORDLE(
            key = "wordle",
            title = "Wordle",
            canonicalUrl = "https://www.nytimes.com/games/wordle/index.html",
            pathPrefix = "/games/wordle",
            moogleGame = "wordleV2",
            archiveSlug = "wordle",
            liveCrosswordV6Slug = null,
            launchDate = "2021-06-19",
            easternAnchored = false
        ),
        CONNECTIONS(
            key = "connections",
            title = "Connections",
            canonicalUrl = "https://www.nytimes.com/games/connections",
            pathPrefix = "/games/connections",
            moogleGame = "connections",
            archiveSlug = "connections",
            liveCrosswordV6Slug = null,
            launchDate = "2023-06-12",
            easternAnchored = false
        ),
        STRANDS(
            key = "strands",
            title = "Strands",
            canonicalUrl = "https://www.nytimes.com/games/strands",
            pathPrefix = "/games/strands",
            moogleGame = "strands",
            archiveSlug = "strands",
            liveCrosswordV6Slug = null,
            launchDate = "2024-03-04",
            easternAnchored = false
        ),
        MINI(
            key = "mini",
            title = "Mini Crossword",
            canonicalUrl = "https://www.nytimes.com/crosswords/game/mini",
            pathPrefix = "/crosswords/game/mini",
            moogleGame = "crossword_mini",
            archiveSlug = "crossword_mini",
            liveCrosswordV6Slug = "mini",
            launchDate = "2014-08-21",
            easternAnchored = true
        ),
        MIDI(
            key = "midi",
            title = "The Midi",
            canonicalUrl = "https://www.nytimes.com/crosswords/game/midi",
            pathPrefix = "/crosswords/game/midi",
            moogleGame = "crossword_midi",
            archiveSlug = "crossword_midi",
            liveCrosswordV6Slug = "midi",
            launchDate = "2026-02-25",
            easternAnchored = true
        ),
        CROSSWORD(
            key = "crossword",
            title = "The Crossword",
            canonicalUrl = "https://www.nytimes.com/crosswords/game/daily",
            pathPrefix = "/crosswords/game/daily",
            moogleGame = "crossword_daily",
            archiveSlug = "crossword_daily",
            liveCrosswordV6Slug = "daily",
            launchDate = "1993-11-21",
            easternAnchored = true
        ),
        SPELLING_BEE(
            key = "spelling_bee",
            title = "Spelling Bee",
            canonicalUrl = "https://www.nytimes.com/puzzles/spelling-bee",
            pathPrefix = "/puzzles/spelling-bee",
            moogleGame = "spelling_bee",
            archiveSlug = null,
            liveCrosswordV6Slug = null,
            launchDate = "2018-05-09",
            easternAnchored = true
        ),
        SUDOKU(
            key = "sudoku",
            title = "NYT Sudoku",
            canonicalUrl = "https://www.nytimes.com/puzzles/sudoku",
            pathPrefix = "/puzzles/sudoku",
            moogleGame = "sudoku",
            archiveSlug = null,
            liveCrosswordV6Slug = null,
            launchDate = "2023-04-18",
            easternAnchored = false
        );

        companion object {
            private val byKey = entries.associateBy { it.key }
            val DEFAULT_KEYS: List<String> = listOf("wordle", "connections", "strands", "mini", "midi")

            fun fromKey(key: String?): NytGame? = byKey[key?.trim()?.lowercase(Locale.US)]
        }
    }

    data class SyncedRecord(
        val nytKey: String,
        val printDate: String,
        val outcome: String, // "Completed" | "Failed"
        val score: String,
        val timeMs: Long = 0L,
        val timestampSec: Long = 0L
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("nytKey", nytKey)
            .put("printDate", printDate)
            .put("outcome", outcome)
            .put("score", score)
            .put("timeMs", timeMs)
            .put("timestampSec", timestampSec)

        companion object {
            fun fromJson(o: JSONObject?): SyncedRecord? {
                if (o == null) return null
                val k = o.optString("nytKey")
                val d = o.optString("printDate")
                val out = o.optString("outcome")
                if (k.isEmpty() || !DATE_RE.matches(d) || (out != "Completed" && out != "Failed")) return null
                return SyncedRecord(
                    nytKey = k,
                    printDate = d,
                    outcome = out,
                    score = o.optString("score"),
                    timeMs = o.optLong("timeMs", 0L),
                    timestampSec = o.optLong("timestampSec", 0L)
                )
            }
        }
    }

    class HttpReply(val code: Int, val body: String)

    fun interface HttpFetcher {
        fun get(url: String, headers: Map<String, String>, deadlineMs: Long): HttpReply?
    }

    private val defaultFetcher = HttpFetcher { url, headers, deadlineMs ->
        val res = SafeHttp.get(url, headers = headers, maxBytes = 1_500_000, deadlineMs = deadlineMs)
        res?.let { HttpReply(it.code, String(it.body, Charsets.UTF_8)) }
    }

    data class SyncOutcome(
        val ok: Boolean,
        val authExpired: Boolean = false,
        val signedIn: Boolean = true,
        val records: List<SyncedRecord> = emptyList(),
        val message: String = "",
        val cancelled: Boolean = false,
        val authenticatedOk: Boolean = false,
        val alreadyRunning: Boolean = false
    ) {
        fun toJson(extra: (JSONObject.() -> Unit)? = null): String = JSONObject().apply {
            put("ok", ok)
            put("authExpired", authExpired)
            put("signedIn", signedIn)
            put("cancelled", cancelled)
            if (alreadyRunning) put("alreadyRunning", true)
            put("message", message)
            val arr = JSONArray()
            records.forEach { arr.put(it.toJson()) }
            put("records", arr)
            extra?.invoke(this)
        }.toString()
    }

    private val DATE_RE = Regex("""^\d{4}-\d{2}-\d{2}$""")
    private val WINDOW_GAME_DATA_PREFIX_RE = Regex("""window\.gameData\s*=\s*\{""")

    internal fun extractWindowGameDataJson(html: String): String? {
        val m = WINDOW_GAME_DATA_PREFIX_RE.find(html) ?: return null
        val start = m.range.last
        var depth = 0
        var quote: Char? = null
        var escaped = false
        for (i in start until html.length) {
            val ch = html[i]
            if (quote != null) {
                if (escaped) {
                    escaped = false
                } else if (ch == '\\') {
                    escaped = true
                } else if (ch == quote) {
                    quote = null
                }
                continue
            }
            when (ch) {
                '"', '\'' -> quote = ch
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return html.substring(start, i + 1)
                }
            }
        }
        return null
    }

    /** Matches a game URL against the 7 account-synced NYT games. */
    fun matchGameUrl(rawUrl: String?): NytGame? {
        if (rawUrl.isNullOrBlank()) return null
        val trimmed = rawUrl.trim()
        val withScheme = if (trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true)) {
            trimmed
        } else {
            "https://$trimmed"
        }
        val uri = runCatching { URI(withScheme) }.getOrNull() ?: return null
        val host = uri.host?.lowercase(Locale.US)?.trimEnd('.')?.removePrefix("www.")?.removePrefix("m.") ?: return null
        if (host != "nytimes.com") return null
        val path = (uri.path ?: "").lowercase(Locale.US).trimEnd('/').ifEmpty { "/" }
        return NytGame.entries.firstOrNull { g ->
            path == g.pathPrefix || path.startsWith(g.pathPrefix + "/") || path.startsWith(g.pathPrefix + ".")
        }
    }

    /** Extracts the `NYT-S` token from a raw `Cookie` header string, or null if absent/blank. */
    fun extractNytSCookie(cookieHeader: String?): String? {
        if (cookieHeader.isNullOrBlank()) return null
        for (part in cookieHeader.split(';')) {
            val eq = part.indexOf('=')
            if (eq <= 0) continue
            val name = part.substring(0, eq).trim()
            if (name == "NYT-S") {
                val value = part.substring(eq + 1).trim().trim('"')
                if (value.isNotEmpty() && !value.equals("deleted", ignoreCase = true)) return value
            }
        }
        return null
    }

    /** Reads the active `NYT-S` cookie from Android's [CookieManager], or null if signed out. */
    fun currentNytSCookie(): String? {
        val cm = runCatching { CookieManager.getInstance() }.getOrNull() ?: return null
        return extractNytSCookie(runCatching { cm.getCookie(NYT_ORIGIN) }.getOrNull())
            ?: extractNytSCookie(runCatching { cm.getCookie("https://nytimes.com") }.getOrNull())
            ?: extractNytSCookie(runCatching { cm.getCookie("https://myaccount.nytimes.com") }.getOrNull())
    }

    fun isSignedIn(): Boolean = currentNytSCookie() != null

    fun hasSavedNytSessionHint(ctx: Context): Boolean {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return p.getBoolean(KEY_EVER_SIGNED_IN, false) || p.getLong(KEY_LAST_SYNC_AT, 0L) > 0L
    }

    fun markSignedIn(ctx: Context) {
        runCatching { CookieManager.getInstance().flush() }
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit(commit = true) {
            putBoolean(KEY_SESSION_EXPIRED, false)
            putBoolean(KEY_EVER_SIGNED_IN, true)
        }
    }

    /** Clears NYT authentication cookies from [CookieManager] and resets session error state. */
    fun signOut(ctx: Context) {
        runCatching {
            val cm = CookieManager.getInstance()
            val names = listOf("NYT-S", "NYT-MPS", "nyt-a", "SIDNY", "NYT-BCET", "nyt-jkidd", "b2b_uid")
            val origins = listOf(
                "https://www.nytimes.com",
                "https://myaccount.nytimes.com",
                "https://nytimes.com",
                "https://sso.nytimes.com"
            )
            for (origin in origins) {
                for (n in names) {
                    cm.setCookie(origin, "$n=; Max-Age=0; Expires=Thu, 01 Jan 1970 00:00:00 GMT; Path=/")
                }
            }
            for (origin in listOf("https://www.nytimes.com", "https://nytimes.com")) {
                for (n in names) {
                    cm.setCookie(origin, "$n=; Max-Age=0; Expires=Thu, 01 Jan 1970 00:00:00 GMT; Domain=.nytimes.com; Path=/")
                }
            }
            cm.flush()
        }
        synchronized(pendingLock) {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit(commit = true) {
                putBoolean(KEY_SESSION_EXPIRED, false)
                remove(KEY_EVER_SIGNED_IN)
                remove(KEY_PENDING_RESULTS)
                putString(KEY_LAST_SUMMARY, "Signed out")
            }
        }
    }

    fun autoSyncEnabled(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_AUTO_SYNC, true)

    fun selectedGameKeys(ctx: Context): List<String> {
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_SELECTED_GAMES, null)
        if (raw == null) {
            // Default to any NYT games already in the user's hub, or the core 4 if none are tracked yet.
            val inHub = LinkedHashSet<String>()
            val games = GameStore.load(ctx)
            for (i in 0 until games.length()) {
                val url = games.optJSONObject(i)?.optString("url")
                matchGameUrl(url)?.let { inHub += it.key }
            }
            return if (inHub.isNotEmpty()) inHub.toList() else NytGame.DEFAULT_KEYS
        }
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return NytGame.DEFAULT_KEYS
        val out = LinkedHashSet<String>()
        for (i in 0 until arr.length()) {
            val k = arr.optString(i)
            if (NytGame.fromKey(k) != null) out += k.lowercase(Locale.US)
        }
        return out.toList()
    }

    fun savePrefs(ctx: Context, autoSync: Boolean, selectedGamesJson: String?) {
        val clean = JSONArray()
        if (!selectedGamesJson.isNullOrBlank()) {
            val arr = runCatching { JSONArray(selectedGamesJson) }.getOrNull()
            if (arr != null) {
                val seen = HashSet<String>()
                for (i in 0 until arr.length()) {
                    val g = NytGame.fromKey(arr.optString(i)) ?: continue
                    if (seen.add(g.key)) clean.put(g.key)
                }
            }
        }
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit(commit = true) {
            putBoolean(KEY_AUTO_SYNC, autoSync)
            if (selectedGamesJson != null) putString(KEY_SELECTED_GAMES, clean.toString())
        }
    }

    /** Matches any New York Times Games URL (synced or unsynced, e.g. Wordle, Connections, Strands, Crosswords, Spelling Bee, Letter Boxed, Tiles, Sudoku, Pips). */
    fun isAnyNytGameUrl(rawUrl: String?): Boolean {
        if (matchGameUrl(rawUrl) != null) return true
        if (rawUrl.isNullOrBlank()) return false
        val trimmed = rawUrl.trim()
        val withScheme = if (trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true)) {
            trimmed
        } else {
            "https://$trimmed"
        }
        val uri = runCatching { URI(withScheme) }.getOrNull() ?: return false
        val host = uri.host?.lowercase(Locale.US)?.trimEnd('.')?.removePrefix("www.")?.removePrefix("m.") ?: return false
        if (host != "nytimes.com") return false
        val path = (uri.path ?: "").lowercase(Locale.US).trimEnd('/').ifEmpty { "/" }
        return path == "/games" || path.startsWith("/games/") ||
            path == "/crosswords" || path.startsWith("/crosswords/") ||
            path == "/puzzles" || path.startsWith("/puzzles/") ||
            path == "/athletic/connections-sports-edition" || path.startsWith("/athletic/connections-sports-edition/")
    }

    /** True when the official NYT Games Android app (`com.nytimes.crossword`) is installed on this device. */
    fun isNytAppInstalled(ctx: Context): Boolean {
        val now = android.os.SystemClock.elapsedRealtime()
        cachedNytAppInstalled?.let { (at, installed) ->
            if (now - at in 0 until NYT_APP_CACHE_MS) return installed
        }
        val pm = ctx.packageManager ?: return false
        val installed = runCatching { pm.getLaunchIntentForPackage(NYT_APP_PACKAGE) != null }.getOrDefault(false) ||
            runCatching {
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                    pm.getPackageInfo(NYT_APP_PACKAGE, android.content.pm.PackageManager.PackageInfoFlags.of(0))
                } else {
                    @Suppress("DEPRECATION")
                    pm.getPackageInfo(NYT_APP_PACKAGE, 0)
                }
                true
            }.getOrDefault(false)
        cachedNytAppInstalled = now to installed
        return installed
    }

    fun muteAlertsWithNytApp(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_MUTE_ALERTS_WITH_NYT_APP, false)

    fun setMuteAlertsWithNytApp(ctx: Context, enabled: Boolean) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit(commit = true) {
            putBoolean(KEY_MUTE_ALERTS_WITH_NYT_APP, enabled)
        }
    }

    fun openInNytApp(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_OPEN_IN_NYT_APP, false)

    fun setOpenInNytApp(ctx: Context, enabled: Boolean) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit(commit = true) {
            putBoolean(KEY_OPEN_IN_NYT_APP, enabled)
        }
    }

    /** True when reset alerts and streak reminders should be silenced for [rawUrl] because the NYT Games app is installed. */
    fun shouldSuppressNytNotifications(ctx: Context, rawUrl: String?): Boolean =
        muteAlertsWithNytApp(ctx) && isAnyNytGameUrl(rawUrl) && isNytAppInstalled(ctx)

    /** True when Play should launch the NYT Games app instead of the in-app WebView for [rawUrl]. */
    fun shouldOpenInNytApp(ctx: Context, rawUrl: String?): Boolean =
        openInNytApp(ctx) && isAnyNytGameUrl(rawUrl) && isNytAppInstalled(ctx)

    /** True when NYT account auto-sync is signed in, not expired, enabled, and selected for [rawUrl]. */
    fun isActivelyManagedUrl(ctx: Context, rawUrl: String?): Boolean {
        val game = matchGameUrl(rawUrl) ?: return false
        if (!isSignedIn() || !autoSyncEnabled(ctx)) return false
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getBoolean(KEY_SESSION_EXPIRED, false)) return false
        return game.key in selectedGameKeys(ctx)
    }

    fun statusJson(ctx: Context): String {
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val signedIn = isSignedIn()
        val expired = prefs.getBoolean(KEY_SESSION_EXPIRED, false)
        val selected = JSONArray().apply { selectedGameKeys(ctx).forEach { put(it) } }
        val pending = synchronized(pendingLock) {
            val raw = prefs.getString(KEY_PENDING_RESULTS, null)
            runCatching { if (raw.isNullOrBlank()) JSONArray() else JSONArray(raw) }.getOrDefault(JSONArray())
        }
        return JSONObject()
            .put("signedIn", signedIn)
            .put("sessionExpired", expired)
            .put("autoSync", prefs.getBoolean(KEY_AUTO_SYNC, true))
            .put("selectedGames", selected)
            .put("lastSyncAt", prefs.getLong(KEY_LAST_SYNC_AT, 0L))
            .put("lastSummary", prefs.getString(KEY_LAST_SUMMARY, "").orEmpty())
            .put("syncRunning", syncInFlight.get())
            .put("importRunning", importInFlight.get())
            .put("pendingResults", pending)
            .put("nytAppInstalled", isNytAppInstalled(ctx))
            .put("muteAlertsWithNytApp", prefs.getBoolean(KEY_MUTE_ALERTS_WITH_NYT_APP, false))
            .put("openInNytApp", prefs.getBoolean(KEY_OPEN_IN_NYT_APP, false))
            .toString()
    }

    fun clearPendingResults(ctx: Context) {
        synchronized(pendingLock) {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit(commit = true) {
                remove(KEY_PENDING_RESULTS)
            }
        }
    }

    internal fun filterOutConsumedPending(existing: JSONArray, keysJson: String): JSONArray {
        val consumedArr = runCatching { JSONArray(keysJson) }.getOrNull() ?: return existing
        val consumed = HashSet<String>(consumedArr.length())
        for (i in 0 until consumedArr.length()) {
            val obj = consumedArr.optJSONObject(i)
            if (obj != null) {
                val k = obj.optString("nytKey").trim()
                val d = obj.optString("printDate").trim()
                if (k.isNotEmpty() && d.isNotEmpty()) consumed += "$k|$d"
            } else {
                val s = consumedArr.optString(i).trim()
                if (s.contains('|')) consumed += s
            }
        }
        if (consumed.isEmpty()) return existing
        val remaining = JSONArray()
        for (i in 0 until existing.length()) {
            val item = existing.optJSONObject(i) ?: continue
            val r = SyncedRecord.fromJson(item) ?: continue
            if ("${r.nytKey}|${r.printDate}" !in consumed) {
                remaining.put(item)
            }
        }
        return remaining
    }

    /** Removes only the specified `nytKey|printDate` pairs so records enqueued concurrently are preserved. */
    fun consumePendingResults(ctx: Context, keysJson: String) {
        if (keysJson.isBlank()) return
        synchronized(pendingLock) {
            val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val raw = prefs.getString(KEY_PENDING_RESULTS, null)
            if (raw.isNullOrBlank()) return
            val existing = runCatching { JSONArray(raw) }.getOrNull() ?: return
            val remaining = filterOutConsumedPending(existing, keysJson)
            prefs.edit(commit = true) {
                if (remaining.length() == 0) remove(KEY_PENDING_RESULTS)
                else putString(KEY_PENDING_RESULTS, remaining.toString())
            }
        }
    }

    private fun enqueuePendingResults(ctx: Context, records: List<SyncedRecord>) {
        if (records.isEmpty()) return
        synchronized(pendingLock) {
            val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val existing = runCatching {
                JSONArray(prefs.getString(KEY_PENDING_RESULTS, "[]").orEmpty())
            }.getOrDefault(JSONArray())
            val byKey = LinkedHashMap<String, SyncedRecord>()
            for (i in 0 until existing.length()) {
                val r = SyncedRecord.fromJson(existing.optJSONObject(i)) ?: continue
                byKey["${r.nytKey}|${r.printDate}"] = r
            }
            for (r in records) {
                byKey["${r.nytKey}|${r.printDate}"] = r
            }
            val trimmed = byKey.values.toList().takeLast(MAX_PENDING_RESULTS)
            val out = JSONArray()
            trimmed.forEach { out.put(it.toJson()) }
            prefs.edit(commit = true) { putString(KEY_PENDING_RESULTS, out.toString()) }
        }
    }

    fun cancelHistoryImport() {
        cancelImportFlag.set(true)
    }

    /**
     * Maps an NYT `print_date` (`YYYY-MM-DD`) onto Dailies' `cycleKey` for a game with
     * `(resetTime, resetZone)`. Eastern-anchored games (`Mini Crossword`, `The Crossword`,
     * `Spelling Bee`) are evaluated at 12:00 Noon `America/New_York` on `printDate`, so an evening
     * `22:00 America/New_York` reset automatically maps Friday's `print_date` onto Thursday night's
     * cycle key across every device timezone.
     */
    fun cycleKeyForPrintDate(
        game: NytGame,
        printDate: String,
        resetTime: String,
        resetZone: String,
        localTimeZone: TimeZone = TimeZone.getDefault()
    ): String {
        val parts = printDate.split('-')
        if (parts.size != 3) return printDate
        val y = parts[0].toIntOrNull() ?: return printDate
        val m = parts[1].toIntOrNull() ?: return printDate
        val d = parts[2].toIntOrNull() ?: return printDate
        val anchorTz = if (game.easternAnchored) {
            TimeZone.getTimeZone("America/New_York")
        } else {
            GameStore.resolveZone(resetZone, localTimeZone)
        }
        val noonMs = Calendar.getInstance(anchorTz).apply {
            clear()
            set(y, m - 1, d, 12, 0, 0)
        }.timeInMillis
        return GameStore.cycleKey(resetTime, resetZone, noonMs, localTimeZone)
    }

    /**
     * Runs right before [StreakReminders] evaluates due notifications. If any unlogged game with an
     * open reminder window is a selected NYT game, queries NYT (bounded to 6.5s) and marks newly
     * discovered solves as logged in [GameStore] so no false reminder fires, queuing the full
     * [SyncedRecord]s for the hub WebView to merge on next open/resume.
     */
    fun syncBeforeReminderCheck(
        ctx: Context,
        nowMs: Long = System.currentTimeMillis(),
        tokenOverride: String? = null,
        fetcher: HttpFetcher = defaultFetcher
    ) {
        if (!autoSyncEnabled(ctx)) return
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getBoolean(KEY_SESSION_EXPIRED, false)) return
        val token = tokenOverride ?: currentNytSCookie() ?: return
        val selected = selectedGameKeys(ctx).toSet()
        if (selected.isEmpty()) return

        val leadMs = StreakReminders.leadMinutes(ctx) * 60_000L
        val gamesSnapshot = GameStore.load(ctx)
        val planner = StreakReminderPlanner()
        val openCandidates = planner.openDue(gamesSnapshot, nowMs, leadMs).map { it.id }.toSet()
        if (openCandidates.isEmpty()) return

        val dueNytGames = LinkedHashSet<NytGame>()
        for (i in 0 until gamesSnapshot.length()) {
            val g = gamesSnapshot.optJSONObject(i) ?: continue
            val id = g.optString("id")
            if (id !in openCandidates) continue
            val nyt = matchGameUrl(g.optString("url")) ?: continue
            if (nyt.key in selected) dueNytGames += nyt
        }
        if (dueNytGames.isEmpty()) return

        val outcome = fetchRecentRecords(
            token = token,
            games = dueNytGames.toList(),
            nowMs = nowMs,
            perCallDeadlineMs = 4_500L,
            totalDeadlineMs = 6_500L,
            fetcher = fetcher
        )
        if (outcome.authExpired) {
            prefs.edit(commit = true) { putBoolean(KEY_SESSION_EXPIRED, true) }
            return
        }
        if (outcome.records.isEmpty()) return

        // Update GameStore's loggedCycle for any game whose current cycle was solved/failed on NYT,
        // and queue the full records for HubActivity to merge into hub_state.json.
        enqueuePendingResults(ctx, outcome.records)
        synchronized(ScheduleLock) {
            val repo = GameStore.repository(ctx)
            val stored = repo.load()
            var changed = false
            for (i in 0 until stored.length()) {
                val g = stored.optJSONObject(i) ?: continue
                val nyt = matchGameUrl(g.optString("url")) ?: continue
                val resetTime = g.optString("resetTime", "00:00")
                val resetZone = g.optString("resetZone", "local")
                val currentCycle = GameStore.cycleKey(resetTime, resetZone, nowMs)
                val hit = outcome.records.firstOrNull { r ->
                    if (r.nytKey != nyt.key) return@firstOrNull false
                    val mapped = cycleKeyForPrintDate(nyt, r.printDate, resetTime, resetZone)
                    mapped == currentCycle
                } ?: continue
                if (g.optString("loggedCycle") != currentCycle) {
                    g.put("loggedCycle", currentCycle)
                    g.put("lastLoggedCycle", currentCycle)
                    g.put("lastCycleKey", currentCycle)
                    g.put("status", if (hit.outcome == "Failed") "failed" else "completed")
                    if (hit.outcome == "Completed") {
                        g.put("loggedResultCycle", currentCycle)
                    }
                    changed = true
                }
            }
            if (changed) repo.saveGames(stored)
        }
        prefs.edit(commit = true) {
            putLong(KEY_LAST_SYNC_AT, nowMs)
        }
    }

    /**
     * Foreground recent sync (app open, app resume, or manual "Sync now").
     * Checks the recent 3-day window across the user's selected NYT games.
     */
    fun syncRecent(
        ctx: Context,
        force: Boolean = false,
        nowMs: Long = System.currentTimeMillis(),
        tokenOverride: String? = null,
        fetcher: HttpFetcher = defaultFetcher
    ): SyncOutcome {
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val token = tokenOverride ?: currentNytSCookie()
        if (token.isNullOrBlank()) {
            return SyncOutcome(ok = false, signedIn = false, message = "Not signed in to NYT Games.")
        }
        if (!force) {
            if (!autoSyncEnabled(ctx)) {
                return SyncOutcome(ok = true, signedIn = true, message = "Auto-sync is off.")
            }
            val lastAt = prefs.getLong(KEY_LAST_SYNC_AT, 0L)
            if (lastAt > 0L && nowMs - lastAt in 0 until AUTO_SYNC_THROTTLE_MS) {
                return SyncOutcome(ok = true, signedIn = true, message = "Up to date.")
            }
        }
        val selected = selectedGameKeys(ctx).mapNotNull { NytGame.fromKey(it) }
        if (selected.isEmpty()) {
            return SyncOutcome(ok = true, signedIn = true, message = "No NYT games selected to sync.")
        }
        if (!syncInFlight.compareAndSet(false, true)) {
            return SyncOutcome(
                ok = true,
                signedIn = true,
                alreadyRunning = true,
                message = "Sync already running."
            )
        }
        try {
            val outcome = fetchRecentRecords(
                token = token,
                games = selected,
                nowMs = nowMs,
                perCallDeadlineMs = 8_000L,
                totalDeadlineMs = 25_000L,
                fetcher = fetcher
            )
            prefs.edit(commit = true) {
                putBoolean(KEY_SESSION_EXPIRED, outcome.authExpired)
                if (outcome.ok) {
                    putLong(KEY_LAST_SYNC_AT, nowMs)
                    putString(KEY_LAST_SUMMARY, outcome.message)
                }
            }
            return outcome
        } finally {
            syncInFlight.set(false)
        }
    }

    /**
     * Historical import for `"30"`, `"90"`, `"365"`, or `"all"` across the user's selected NYT games.
     */
    fun importHistory(
        ctx: Context,
        rangeKey: String,
        nowMs: Long = System.currentTimeMillis(),
        tokenOverride: String? = null,
        fetcher: HttpFetcher = defaultFetcher,
        onProgress: ((pct: Int, found: Int, gameTitle: String) -> Unit)? = null
    ): SyncOutcome {
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val token = tokenOverride ?: currentNytSCookie()
        if (token.isNullOrBlank()) {
            return SyncOutcome(ok = false, signedIn = false, message = "Sign in to your NYT account first.")
        }
        val selected = selectedGameKeys(ctx).mapNotNull { NytGame.fromKey(it) }
        if (selected.isEmpty()) {
            return SyncOutcome(ok = false, signedIn = true, message = "Select at least one NYT game first.")
        }
        if (!importInFlight.compareAndSet(false, true)) {
            return SyncOutcome(ok = false, signedIn = true, message = "An import is already running.")
        }
        cancelImportFlag.set(false)
        try {
            val outcome = fetchHistoricalRecords(
                token = token,
                games = selected,
                rangeKey = rangeKey,
                nowMs = nowMs,
                fetcher = fetcher,
                isCancelled = { cancelImportFlag.get() },
                onProgress = onProgress
            )
            prefs.edit(commit = true) {
                putBoolean(KEY_SESSION_EXPIRED, outcome.authExpired)
                if (outcome.ok) {
                    putLong(KEY_LAST_SYNC_AT, System.currentTimeMillis())
                    putString(KEY_LAST_SUMMARY, outcome.message)
                }
            }
            return outcome
        } finally {
            importInFlight.set(false)
        }
    }

    internal fun fetchRecentRecords(
        token: String,
        games: List<NytGame>,
        nowMs: Long,
        perCallDeadlineMs: Long,
        totalDeadlineMs: Long,
        fetcher: HttpFetcher
    ): SyncOutcome {
        val deadline = System.currentTimeMillis() + totalDeadlineMs
        val etToday = formatDateInZone(nowMs, TimeZone.getTimeZone("America/New_York"))
        val sbToday = spellingBeeActivePrintDate(nowMs)
        val startDate = addDaysIso(etToday, -2)
        val endDate = addDaysIso(etToday, 1)

        if (games.isEmpty()) {
            return SyncOutcome(ok = true, signedIn = true, records = emptyList(), message = "No NYT games selected to sync.")
        }

        val allRecords = ArrayList<SyncedRecord>()
        var anySuccess = false
        var anyAuthSuccess = false
        var authExpired = false

        if (games.size == 1) {
            val game = games[0]
            val res = syncSingleGameWindow(
                token = token,
                game = game,
                startDate = maxOf(startDate, game.launchDate),
                endDate = endDate,
                todayEt = sbToday,
                isRecentWindow = true,
                perCallDeadlineMs = perCallDeadlineMs,
                fetcher = fetcher
            )
            if (res.authExpired) {
                return SyncOutcome(ok = false, authExpired = true, signedIn = true, message = "NYT session expired — please sign in again.")
            }
            anySuccess = res.ok
            anyAuthSuccess = res.authenticatedOk
            allRecords += res.records
        } else {
            val poolSize = minOf(games.size, 6)
            val pool = java.util.concurrent.Executors.newFixedThreadPool(poolSize)
            try {
                val futures = games.map { game ->
                    pool.submit(java.util.concurrent.Callable {
                        if (System.currentTimeMillis() >= deadline) {
                            null
                        } else {
                            syncSingleGameWindow(
                                token = token,
                                game = game,
                                startDate = maxOf(startDate, game.launchDate),
                                endDate = endDate,
                                todayEt = sbToday,
                                isRecentWindow = true,
                                perCallDeadlineMs = perCallDeadlineMs,
                                fetcher = fetcher
                            )
                        }
                    })
                }
                for (f in futures) {
                    val remaining = (deadline - System.currentTimeMillis()).coerceAtLeast(1L)
                    val res = runCatching { f.get(remaining, java.util.concurrent.TimeUnit.MILLISECONDS) }.getOrNull()
                        ?: continue
                    if (res.authExpired) {
                        authExpired = true
                    } else {
                        if (res.ok) anySuccess = true
                        if (res.authenticatedOk) anyAuthSuccess = true
                        allRecords += res.records
                    }
                }
            } finally {
                pool.shutdownNow()
            }
            if (authExpired && !anyAuthSuccess) {
                return SyncOutcome(
                    ok = false,
                    authExpired = true,
                    signedIn = true,
                    message = "NYT session expired — please sign in again."
                )
            }
        }

        return if (!anySuccess) {
            SyncOutcome(ok = false, signedIn = true, message = "Couldn't reach NYT Games right now.")
        } else {
            SyncOutcome(
                ok = true,
                signedIn = true,
                authenticatedOk = anyAuthSuccess,
                records = allRecords,
                message = "Checked ${games.size} NYT ${if (games.size == 1) "game" else "games"}."
            )
        }
    }

    internal fun fetchHistoricalRecords(
        token: String,
        games: List<NytGame>,
        rangeKey: String,
        nowMs: Long,
        fetcher: HttpFetcher,
        isCancelled: () -> Boolean = { false },
        onProgress: ((pct: Int, found: Int, gameTitle: String) -> Unit)? = null
    ): SyncOutcome {
        val etToday = formatDateInZone(nowMs, TimeZone.getTimeZone("America/New_York"))
        val sbToday = spellingBeeActivePrintDate(nowMs)
        val endDate = addDaysIso(etToday, 1)
        val requestedDays = when (rangeKey.trim().lowercase(Locale.US)) {
            "30" -> 30
            "90" -> 90
            "365" -> 365
            else -> -1 // "all"
        }

        // Pre-plan work units across all selected games so progress percentage moves smoothly 0..100%.
        data class ChunkTask(val game: NytGame, val kind: String, val startDate: String = "", val endDate: String = "", val idBatch: List<Int> = emptyList())

        val tasks = ArrayList<ChunkTask>()
        val sbMetaById = HashMap<Int, JSONObject>()
        val sudokuDiffById = HashMap<Int, String>()
        var sudokuIdOrder: List<String> = emptyList()
        var sbTodayId = 0
        var sudokuTodayMaxId = 0

        for (game in games) {
            if (isCancelled()) return SyncOutcome(ok = false, cancelled = true, message = "Import cancelled.")
            val minDate = if (requestedDays > 0) {
                maxOf(game.launchDate, addDaysIso(etToday, -(requestedDays - 1)))
            } else {
                // For The Crossword "all", cap archive sweep to 2014-01-01 (~12+ years) so mobile imports finish in <1 min.
                if (game == NytGame.CROSSWORD) "2014-01-01" else game.launchDate
            }
            if (game.archiveSlug != null) {
                var cursorEnd = endDate
                while (cursorEnd >= minDate) {
                    val cursorStart = maxOf(minDate, addDaysIso(cursorEnd, -(ARCHIVE_CHUNK_DAYS - 1)))
                    tasks += ChunkTask(game = game, kind = "archive", startDate = cursorStart, endDate = cursorEnd)
                    cursorEnd = addDaysIso(cursorStart, -1)
                }
            } else if (game == NytGame.SPELLING_BEE) {
                val gd = fetchWindowGameData(game.canonicalUrl, 8_000L, fetcher)
                if (gd != null) {
                    collectSpellingBeeGameData(gd, sbMetaById)
                    sbTodayId = gd.optJSONObject("today")?.optInt("id", 0) ?: 0
                }
                val knownIds = sbMetaById.entries
                    .filter { it.value.optString("printDate") >= minDate }
                    .map { it.key }
                if (requestedDays in 1..14 && knownIds.isNotEmpty()) {
                    knownIds.chunked(STATE_BATCH_IDS).forEach { batch ->
                        tasks += ChunkTask(game = game, kind = "sb_ids", startDate = minDate, idBatch = batch)
                    }
                } else {
                    // Spelling Bee IDs are not strictly monotonic by date; for 30d/90d/365d scan a generous
                    // window around todayId + knownIds, and for "all" sweep 1..(todayId + 500).
                    val topId = maxOf(sbTodayId + 400, (sbMetaById.keys.maxOrNull() ?: 24_500) + 400)
                    val lowId = when (requestedDays) {
                        30 -> maxOf(1, topId - 2_500)
                        90 -> maxOf(1, topId - 6_000)
                        365 -> maxOf(1, topId - 14_000)
                        else -> 1
                    }
                    val idSet = LinkedHashSet<Int>()
                    idSet.addAll(knownIds)
                    for (id in topId downTo lowId) idSet.add(id)
                    idSet.chunked(STATE_BATCH_IDS).forEach { batch ->
                        tasks += ChunkTask(game = game, kind = "sb_ids", startDate = minDate, idBatch = batch)
                    }
                }
            } else if (game == NytGame.SUDOKU) {
                val gd = fetchWindowGameData("https://www.nytimes.com/puzzles/sudoku/easy", 8_000L, fetcher)
                if (gd != null) {
                    val todayTriples = ArrayList<Triple<Int, String, String>>()
                    for ((key, label) in listOf("easy" to "Easy", "medium" to "Medium", "hard" to "Hard")) {
                        val obj = gd.optJSONObject(key) ?: continue
                        val pid = obj.optInt("puzzle_id", 0)
                        val pd = obj.optString("print_date")
                        if (pid > 0) {
                            sudokuDiffById[pid] = label
                            todayTriples += Triple(pid, label, pd)
                        }
                    }
                    sudokuTodayMaxId = todayTriples.maxOfOrNull { it.first } ?: 0
                    if (todayTriples.size == 3 && todayTriples.map { it.third }.toSet().size == 1) {
                        sudokuIdOrder = todayTriples.sortedBy { it.first }.map { it.second }
                    }
                }
                if (sudokuTodayMaxId > 0) {
                    val daysToScan = if (requestedDays > 0) requestedDays + 2 else 1_500
                    val lowId = maxOf(1, sudokuTodayMaxId - daysToScan * 4)
                    (sudokuTodayMaxId downTo lowId).chunked(STATE_BATCH_IDS).forEach { batch ->
                        tasks += ChunkTask(game = game, kind = "sudoku_ids", startDate = minDate, idBatch = batch)
                    }
                }
            }
        }

        if (tasks.isEmpty()) {
            return SyncOutcome(ok = true, records = emptyList(), message = "No puzzles found in range.")
        }

        val collected = LinkedHashMap<String, SyncedRecord>()
        val sudokuBuckets = LinkedHashMap<String, MutableList<Pair<String, JSONObject>>>()
        val baseDelayMs = 90L
        var delayMs = baseDelayMs
        var cleanStreak = 0

        for ((idx, task) in tasks.withIndex()) {
            var rateLimitedThisTask = false
            val onRateLimit = {
                rateLimitedThisTask = true
                cleanStreak = 0
                delayMs = (delayMs * 2).coerceAtMost(2_500L)
            }
            if (isCancelled()) {
                return SyncOutcome(
                    ok = false,
                    cancelled = true,
                    records = collected.values.toList(),
                    message = "Import cancelled."
                )
            }
            val pct = ((idx * 100) / tasks.size).coerceIn(0, 99)
            onProgress?.invoke(pct, collected.size, task.game.title)

            when (task.kind) {
                "archive" -> {
                    val res = syncSingleGameWindow(
                        token = token,
                        game = task.game,
                        startDate = task.startDate,
                        endDate = task.endDate,
                        todayEt = sbToday,
                        isRecentWindow = false,
                        perCallDeadlineMs = 9_000L,
                        fetcher = fetcher,
                        onRateLimited = onRateLimit
                    )
                    if (res.authExpired) {
                        return SyncOutcome(
                            ok = false,
                            authExpired = true,
                            message = "NYT session expired — please sign in again."
                        )
                    }
                    for (r in res.records) {
                        collected["${r.nytKey}|${r.printDate}"] = r
                    }
                }
                "sb_ids" -> {
                    val stateRes = fetchMoogleStatesWithRetry(
                        token = token,
                        moogleGame = NytGame.SPELLING_BEE.moogleGame,
                        puzzleIds = task.idBatch,
                        deadlineMs = 9_000L,
                        fetcher = fetcher,
                        onRateLimited = onRateLimit
                    )
                    if (stateRes.authExpired) {
                        return SyncOutcome(
                            ok = false,
                            authExpired = true,
                            message = "NYT session expired — please sign in again."
                        )
                    }
                    val states = stateRes.states
                    for (i in 0 until states.length()) {
                        val st = states.optJSONObject(i) ?: continue
                        val pid = st.optString("puzzle_id").toIntOrNull() ?: st.optInt("puzzle_id", 0)
                        val meta = sbMetaById[pid]
                        val printDate = st.optString("print_date").ifEmpty { meta?.optString("printDate").orEmpty() }
                        if (!DATE_RE.matches(printDate) || printDate < task.startDate) continue
                        val maxPts = meta?.let { computeSpellingBeeMaxPoints(it) }
                        val rec = parseSpellingBeeState(
                            printDate = printDate,
                            stateObj = st,
                            maxPoints = maxPts,
                            isToday = printDate >= sbToday
                        )
                        if (rec != null) collected["${rec.nytKey}|${rec.printDate}"] = rec
                    }
                }
                "sudoku_ids" -> {
                    val stateRes = fetchMoogleStatesWithRetry(
                        token = token,
                        moogleGame = NytGame.SUDOKU.moogleGame,
                        puzzleIds = task.idBatch,
                        deadlineMs = 9_000L,
                        fetcher = fetcher,
                        onRateLimited = onRateLimit
                    )
                    if (stateRes.authExpired) {
                        return SyncOutcome(
                            ok = false,
                            authExpired = true,
                            message = "NYT session expired — please sign in again."
                        )
                    }
                    val states = stateRes.states
                    for (i in 0 until states.length()) {
                        val st = states.optJSONObject(i) ?: continue
                        val printDate = st.optString("print_date")
                        if (!DATE_RE.matches(printDate) || printDate < task.startDate) continue
                        val pid = st.optString("puzzle_id").toIntOrNull() ?: st.optInt("puzzle_id", 0)
                        val knownDiff = sudokuDiffById[pid].orEmpty().ifEmpty { inferSudokuDifficulty(st) }
                        sudokuBuckets.getOrPut(printDate) { ArrayList() }.add(knownDiff to st)
                    }
                }
            }
            if (!rateLimitedThisTask) {
                cleanStreak++
                if (cleanStreak >= 3 && delayMs > baseDelayMs) {
                    delayMs = maxOf(baseDelayMs, (delayMs * 3) / 4)
                    cleanStreak = 0
                }
            }
            if (idx + 1 < tasks.size && delayMs > 0L) {
                try { Thread.sleep(delayMs) } catch (_: InterruptedException) { break }
            }
        }

        for ((printDate, entries) in sudokuBuckets) {
            val resolvedEntries = resolveHistoricalSudokuDifficulties(entries, sudokuIdOrder)
            parseSudokuStates(printDate, resolvedEntries)?.let { rec ->
                collected["${rec.nytKey}|${rec.printDate}"] = rec
            }
        }

        onProgress?.invoke(100, collected.size, "")
        return SyncOutcome(
            ok = true,
            records = collected.values.toList(),
            message = "Found ${collected.size} completed/played NYT ${if (collected.size == 1) "puzzle" else "puzzles"}."
        )
    }

    private fun syncSingleGameWindow(
        token: String,
        game: NytGame,
        startDate: String,
        endDate: String,
        todayEt: String,
        isRecentWindow: Boolean,
        perCallDeadlineMs: Long,
        fetcher: HttpFetcher,
        onRateLimited: (() -> Unit)? = null
    ): SyncOutcome {
        if (game == NytGame.SPELLING_BEE) {
            val gd = fetchWindowGameData(game.canonicalUrl, perCallDeadlineMs, fetcher)
                ?: return SyncOutcome(ok = false)
            val metaById = LinkedHashMap<Int, JSONObject>()
            collectSpellingBeeGameData(gd, metaById)
            val wanted = metaById.filterValues {
                val pd = it.optString("printDate")
                DATE_RE.matches(pd) && pd in startDate..endDate
            }
            if (wanted.isEmpty()) return SyncOutcome(ok = true, authenticatedOk = false)
            val stateRes = fetchMoogleStatesWithRetry(
                token, game.moogleGame, wanted.keys.toList(), perCallDeadlineMs, fetcher, onRateLimited
            )
            if (stateRes.authExpired) return SyncOutcome(ok = false, authExpired = true)
            if (!stateRes.ok) return SyncOutcome(ok = false)
            val out = ArrayList<SyncedRecord>()
            for (i in 0 until stateRes.states.length()) {
                val st = stateRes.states.optJSONObject(i) ?: continue
                val pid = st.optString("puzzle_id").toIntOrNull() ?: st.optInt("puzzle_id", 0)
                val meta = wanted[pid] ?: metaById[pid]
                val pd = st.optString("print_date").ifEmpty { meta?.optString("printDate").orEmpty() }
                if (!DATE_RE.matches(pd)) continue
                val maxPts = meta?.let { computeSpellingBeeMaxPoints(it) }
                parseSpellingBeeState(pd, st, maxPts, isToday = pd >= todayEt)?.let { out += it }
            }
            return SyncOutcome(ok = true, authenticatedOk = true, records = out)
        }

        if (game == NytGame.SUDOKU) {
            val gd = fetchWindowGameData("https://www.nytimes.com/puzzles/sudoku/easy", perCallDeadlineMs, fetcher)
                ?: return SyncOutcome(ok = false)
            val idToDiff = LinkedHashMap<Int, Pair<String, String>>() // id -> (Difficulty, printDate)
            for ((key, label) in listOf("easy" to "Easy", "medium" to "Medium", "hard" to "Hard")) {
                val obj = gd.optJSONObject(key) ?: continue
                val pid = obj.optInt("puzzle_id", 0)
                val pd = obj.optString("print_date")
                if (pid > 0 && DATE_RE.matches(pd)) idToDiff[pid] = label to pd
            }
            if (idToDiff.isEmpty()) return SyncOutcome(ok = true, authenticatedOk = false)
            val queryIds = LinkedHashSet<Int>(idToDiff.keys)
            val minToday = idToDiff.keys.minOrNull() ?: 0
            if (minToday > 1) {
                for (extra in (minToday - 1) downTo maxOf(1, minToday - 9)) {
                    queryIds += extra
                }
            }
            val stateRes = fetchMoogleStatesWithRetry(
                token, game.moogleGame, queryIds.toList(), perCallDeadlineMs, fetcher, onRateLimited
            )
            if (stateRes.authExpired) return SyncOutcome(ok = false, authExpired = true)
            if (!stateRes.ok) return SyncOutcome(ok = false)
            val byDate = LinkedHashMap<String, MutableList<Pair<String, JSONObject>>>()
            for (i in 0 until stateRes.states.length()) {
                val st = stateRes.states.optJSONObject(i) ?: continue
                val pid = st.optString("puzzle_id").toIntOrNull() ?: st.optInt("puzzle_id", 0)
                val info = idToDiff[pid]
                val pd = st.optString("print_date").ifEmpty { info?.second.orEmpty() }
                if (!DATE_RE.matches(pd)) continue
                val diff = info?.first.orEmpty().ifEmpty { inferSudokuDifficulty(st) }
                byDate.getOrPut(pd) { ArrayList() }.add(diff to st)
            }
            val idOrder = idToDiff.entries.sortedBy { it.key }.map { it.value.first }
            val out = byDate.mapNotNull { (pd, list) -> parseSudokuStates(pd, resolveHistoricalSudokuDifficulties(list, idOrder)) }
            return SyncOutcome(ok = true, authenticatedOk = true, records = out)
        }

        // Archive-backed games: Wordle, Connections, Strands, Mini Crossword, The Crossword.
        val archiveSlug = game.archiveSlug ?: return SyncOutcome(ok = false)
        val metaById = LinkedHashMap<Int, JSONObject>()

        // For live Mini / Midi / Daily Crossword, also check /svc/crosswords/v6/puzzle/{mini|midi|daily}.json so an
        // evening or weekend puzzle published at 6 PM / 10 PM ET (+1 day publicationDate) is always included immediately.
        if (isRecentWindow && game.liveCrosswordV6Slug != null) {
            val v6Reply = fetcher.get(
                url = "$NYT_ORIGIN/svc/crosswords/v6/puzzle/${game.liveCrosswordV6Slug}.json",
                headers = mapOf(
                    "User-Agent" to BROWSER_UA,
                    "Accept" to "application/json",
                    "X-Games-Auth-Bypass" to "true"
                ),
                deadlineMs = perCallDeadlineMs
            )
            if (v6Reply != null && v6Reply.code == 200) {
                val v6 = runCatching { JSONObject(v6Reply.body) }.getOrNull()
                val id = v6?.optInt("id", 0) ?: 0
                val pd = v6?.optString("publicationDate").orEmpty()
                    .ifEmpty { v6?.optString("print_date").orEmpty() }
                    .ifEmpty { v6?.optString("printDate").orEmpty() }
                if (id > 0 && DATE_RE.matches(pd)) {
                    metaById[id] = JSONObject().put("id", id).put("print_date", pd)
                }
            }
        }

        if (startDate <= endDate) {
            val archUrl = "$NYT_ORIGIN/svc/games/v1/archive/$archiveSlug/$startDate/$endDate"
            val archReply = fetcher.get(
                url = archUrl,
                headers = mapOf("User-Agent" to BROWSER_UA, "Accept" to "application/json"),
                deadlineMs = perCallDeadlineMs
            )
            if (archReply != null && archReply.code == 429) onRateLimited?.invoke()
            if (archReply != null && archReply.code == 200) {
                val arr = parseArchiveArray(archReply.body)
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val item = arr.optJSONObject(i) ?: continue
                        val id = item.optInt("id", 0)
                        if (id > 0) metaById[id] = item
                    }
                }
            } else if (metaById.isEmpty()) {
                return SyncOutcome(ok = false)
            }
        }

        if (metaById.isEmpty()) return SyncOutcome(ok = true, authenticatedOk = false)

        val out = ArrayList<SyncedRecord>()
        var anyBatchOk = false
        for (batch in metaById.keys.chunked(STATE_BATCH_IDS)) {
            val stateRes = fetchMoogleStatesWithRetry(
                token, game.moogleGame, batch, perCallDeadlineMs, fetcher, onRateLimited
            )
            if (stateRes.authExpired) return SyncOutcome(ok = false, authExpired = true)
            if (!stateRes.ok) continue
            anyBatchOk = true
            for (i in 0 until stateRes.states.length()) {
                val st = stateRes.states.optJSONObject(i) ?: continue
                val pid = st.optString("puzzle_id").toIntOrNull() ?: st.optInt("puzzle_id", 0)
                val meta = metaById[pid]
                val pd = st.optString("print_date").ifEmpty {
                    meta?.optString("print_date").orEmpty().ifEmpty { meta?.optString("printDate").orEmpty() }
                }
                if (!DATE_RE.matches(pd)) continue
                val rec = when (game) {
                    NytGame.WORDLE -> parseWordleState(meta, pd, st)
                    NytGame.CONNECTIONS -> {
                        val gd = st.optJSONObject("game_data")
                        val needsBoardFetch = isRecentWindow && gd != null &&
                            gd.optBoolean("puzzleComplete", false) && !gd.optBoolean("puzzleWon", false)
                        val catMap = if (needsBoardFetch) fetchConnectionsCardLevels(pd, perCallDeadlineMs, fetcher) else null
                        parseConnectionsState(pd, st, catMap)
                    }
                    NytGame.STRANDS -> {
                        val clue = if (isRecentWindow) fetchStrandsClue(pd, perCallDeadlineMs, fetcher) else null
                        parseStrandsState(pd, st, clue)
                    }
                    NytGame.MINI -> parseCrosswordState(NytGame.MINI, pd, st)
                    NytGame.MIDI -> parseCrosswordState(NytGame.MIDI, pd, st)
                    NytGame.CROSSWORD -> parseCrosswordState(NytGame.CROSSWORD, pd, st)
                    else -> null
                }
                if (rec != null) out += rec
            }
        }
        return if (anyBatchOk) SyncOutcome(ok = true, authenticatedOk = true, records = out) else SyncOutcome(ok = false)
    }

    private class MoogleFetchResult(val ok: Boolean, val authExpired: Boolean = false, val states: JSONArray = JSONArray())

    private fun fetchMoogleStatesWithRetry(
        token: String,
        moogleGame: String,
        puzzleIds: List<Int>,
        deadlineMs: Long,
        fetcher: HttpFetcher,
        onRateLimited: (() -> Unit)? = null
    ): MoogleFetchResult {
        if (puzzleIds.isEmpty()) return MoogleFetchResult(ok = true)
        val idsParam = puzzleIds.joinToString(",")
        val url = "$NYT_ORIGIN/svc/games/state/$moogleGame/latests?puzzle_ids=$idsParam"
        val headers = mapOf(
            "User-Agent" to BROWSER_UA,
            "Accept" to "application/json",
            "Cookie" to "NYT-S=$token"
        )
        for (attempt in 0..1) {
            val reply = fetcher.get(url, headers, deadlineMs) ?: return MoogleFetchResult(ok = false)
            if (reply.code == 401 || reply.code == 403) {
                return MoogleFetchResult(ok = false, authExpired = true)
            }
            if (reply.code == 429 || reply.code >= 500) {
                onRateLimited?.invoke()
                if (attempt == 0) {
                    try { Thread.sleep(if (reply.code == 429) 1_200L else 400L) } catch (_: InterruptedException) { break }
                    continue
                }
                return MoogleFetchResult(ok = false)
            }
            if (reply.code != 200) return MoogleFetchResult(ok = false)
            val json = runCatching { JSONObject(reply.body) }.getOrNull() ?: return MoogleFetchResult(ok = false)
            val states = json.optJSONArray("states") ?: JSONArray()
            return MoogleFetchResult(ok = true, states = states)
        }
        return MoogleFetchResult(ok = false)
    }

    private fun parseArchiveArray(body: String): JSONArray? {
        val trimmed = body.trim()
        if (trimmed.startsWith("[")) return runCatching { JSONArray(trimmed) }.getOrNull()
        val obj = runCatching { JSONObject(trimmed) }.getOrNull() ?: return null
        return obj.optJSONArray("results") ?: obj.optJSONArray("puzzles")
    }

    private fun fetchWindowGameData(url: String, deadlineMs: Long, fetcher: HttpFetcher): JSONObject? {
        val reply = fetcher.get(
            url = url,
            headers = mapOf("User-Agent" to BROWSER_UA, "Accept" to "text/html"),
            deadlineMs = deadlineMs
        ) ?: return null
        if (reply.code != 200) return null
        val rawJson = extractWindowGameDataJson(reply.body) ?: return null
        return runCatching { JSONObject(rawJson) }.getOrNull()
    }

    private fun collectSpellingBeeGameData(gd: JSONObject, out: MutableMap<Int, JSONObject>) {
        listOf("today", "yesterday").forEach { k ->
            val o = gd.optJSONObject(k)
            val id = o?.optInt("id", 0) ?: 0
            if (id > 0) out[id] = o!!
        }
        val past = gd.optJSONObject("pastPuzzles") ?: return
        listOf("thisWeek", "lastWeek").forEach { k ->
            val arr = past.optJSONArray(k) ?: return@forEach
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optInt("id", 0)
                if (id > 0) out[id] = o
            }
        }
    }

    internal fun computeSpellingBeeMaxPoints(puzzleObj: JSONObject): Int? {
        val answers = puzzleObj.optJSONArray("answers") ?: return null
        if (answers.length() == 0) return null
        val words = ArrayList<String>(answers.length())
        for (i in 0 until answers.length()) {
            val w = answers.optString(i).trim()
            if (w.isNotEmpty()) words += w
        }
        return scoreSpellingBeeWords(words)
    }

    internal fun scoreSpellingBeeWords(words: List<String>): Int {
        var total = 0
        val seen = HashSet<String>()
        for (raw in words) {
            val w = raw.trim().lowercase(Locale.US)
            if (w.length < 4 || !seen.add(w)) continue
            val base = if (w.length == 4) 1 else w.length
            val distinctLetters = w.filter { it in 'a'..'z' }.toSet().size
            val pangramBonus = if (distinctLetters >= 7) 7 else 0
            total += base + pangramBonus
        }
        return total
    }

    private fun fetchConnectionsCardLevels(printDate: String, deadlineMs: Long, fetcher: HttpFetcher): Map<String, Int>? {
        val reply = fetcher.get(
            url = "$NYT_ORIGIN/svc/connections/v2/$printDate.json",
            headers = mapOf("User-Agent" to BROWSER_UA, "Accept" to "application/json"),
            deadlineMs = deadlineMs
        ) ?: return null
        if (reply.code != 200) return null
        val json = runCatching { JSONObject(reply.body) }.getOrNull() ?: return null
        val cats = json.optJSONArray("categories") ?: return null
        val out = HashMap<String, Int>()
        for (lvl in 0 until cats.length()) {
            val cards = cats.optJSONObject(lvl)?.optJSONArray("cards") ?: continue
            for (j in 0 until cards.length()) {
                val c = cards.optJSONObject(j) ?: continue
                if (c.has("position")) out[c.optInt("position").toString()] = lvl
                val content = c.optString("content").trim()
                if (content.isNotEmpty()) out[content.uppercase(Locale.US)] = lvl
            }
        }
        return out.takeIf { it.isNotEmpty() }
    }

    private fun fetchStrandsClue(printDate: String, deadlineMs: Long, fetcher: HttpFetcher): String? {
        val reply = fetcher.get(
            url = "$NYT_ORIGIN/svc/strands/v2/$printDate.json",
            headers = mapOf("User-Agent" to BROWSER_UA, "Accept" to "application/json"),
            deadlineMs = deadlineMs
        ) ?: return null
        if (reply.code != 200) return null
        return runCatching { JSONObject(reply.body).optString("clue").trim().takeIf { it.isNotEmpty() } }.getOrNull()
    }

    // =========================================================================
    // Pure per-game state parsers & share-text reconstructors
    // =========================================================================

    internal fun parseWordleState(meta: JSONObject?, printDate: String, stateObj: JSONObject): SyncedRecord? {
        val gd = stateObj.optJSONObject("game_data") ?: return null
        val status = gd.optString("status").uppercase(Locale.US)
        if (status != "WIN" && status != "FAIL") return null
        val boardArr = gd.optJSONArray("boardState") ?: JSONArray()
        val guesses = ArrayList<String>()
        for (i in 0 until boardArr.length()) {
            val g = boardArr.optString(i).trim().lowercase(Locale.US)
            if (g.length == 5) guesses += g
        }
        val puzzleNum = if (meta != null && meta.has("days_since_launch")) {
            meta.optInt("days_since_launch")
        } else {
            daysBetweenIso("2021-06-19", printDate)
        }
        val numFormatted = String.format(Locale.US, "%,d", puzzleNum.coerceAtLeast(0))
        val hardStar = if (gd.optBoolean("hardMode", false)) "*" else ""
        val triesToken = if (status == "WIN") guesses.size.coerceIn(1, 6).toString() else "X"
        val solution = meta?.optString("solution")?.trim()?.lowercase(Locale.US).orEmpty()
        val grid = if (solution.length == 5 && guesses.isNotEmpty()) {
            guesses.joinToString("\n") { scoreWordleRow(it, solution) }
        } else ""
        val scoreText = if (grid.isNotEmpty()) {
            "Wordle $numFormatted $triesToken/6$hardStar\n\n$grid"
        } else {
            "Wordle $numFormatted $triesToken/6$hardStar"
        }
        return SyncedRecord(
            nytKey = NytGame.WORDLE.key,
            printDate = printDate,
            outcome = if (status == "WIN") "Completed" else "Failed",
            score = scoreText,
            timestampSec = stateObj.optLong("timestamp", 0L)
        )
    }

    internal fun scoreWordleRow(guess: String, solution: String): String {
        val res = Array(5) { "⬛" }
        val remaining = IntArray(26)
        for (i in 0 until 5) {
            val g = guess[i]
            val s = solution[i]
            if (g == s) {
                res[i] = "🟩"
            } else if (s in 'a'..'z') {
                remaining[s - 'a']++
            }
        }
        for (i in 0 until 5) {
            if (res[i] == "🟩") continue
            val g = guess[i]
            if (g in 'a'..'z' && remaining[g - 'a'] > 0) {
                res[i] = "🟨"
                remaining[g - 'a']--
            }
        }
        return res.joinToString("")
    }

    private val CONNECTIONS_EMOJIS = arrayOf("🟨", "🟩", "🟦", "🟪", "🟧", "🟥")

    internal fun parseConnectionsState(
        printDate: String,
        stateObj: JSONObject,
        externalCardLevels: Map<String, Int>? = null
    ): SyncedRecord? {
        val gd = stateObj.optJSONObject("game_data") ?: return null
        if (!gd.optBoolean("puzzleComplete", false)) return null
        val won = gd.optBoolean("puzzleWon", false)
        val puzzleNum = (daysBetweenIso("2023-06-12", printDate) + 1).coerceAtLeast(1)

        val cardLevels = HashMap<String, Int>()
        externalCardLevels?.let { cardLevels.putAll(it) }
        val solvedCats = gd.optJSONArray("solvedCategories")
        if (solvedCats != null) {
            for (i in 0 until solvedCats.length()) {
                val cat = solvedCats.optJSONObject(i) ?: continue
                val level = cat.optInt("level", i).coerceIn(0, CONNECTIONS_EMOJIS.lastIndex)
                val cards = cat.optJSONArray("cards") ?: continue
                for (j in 0 until cards.length()) {
                    val tok = cardToken(cards.opt(j))
                    if (tok.isNotEmpty()) cardLevels[tok] = level
                }
            }
        }

        val guesses = gd.optJSONArray("guesses")
        val rows = ArrayList<String>()
        var mixedRowCount = 0
        var pureRowCount = 0
        var allMapped = true
        if (guesses != null && guesses.length() > 0) {
            for (i in 0 until guesses.length()) {
                val g = guesses.optJSONObject(i)
                val cards = g?.optJSONArray("cards") ?: guesses.optJSONArray(i)
                if (cards == null || cards.length() == 0) continue
                val row = StringBuilder()
                var firstLvl = -1
                var isPure = true
                for (j in 0 until cards.length()) {
                    val tok = cardToken(cards.opt(j))
                    val lvl = cardLevels[tok]
                    if (lvl == null) {
                        allMapped = false
                        break
                    }
                    val clamped = lvl.coerceIn(0, CONNECTIONS_EMOJIS.lastIndex)
                    if (j == 0) firstLvl = clamped else if (clamped != firstLvl) isPure = false
                    row.append(CONNECTIONS_EMOJIS[clamped])
                }
                if (!allMapped) break
                if (cards.length() == 4 && isPure) pureRowCount += 1 else mixedRowCount += 1
                rows += row.toString()
            }
        }

        val mistakes = gd.optInt("mistakes", if (won) 0 else 4)
        val validGrid = allMapped && rows.size >= 4 && ((won && pureRowCount >= 4) || (!won && mixedRowCount >= 4))
        val mistakeLabel = if (mistakes == 1) "1 mistake" else "$mistakes mistakes"
        val scoreText = if (validGrid) {
            "Connections\nPuzzle #$puzzleNum\n${rows.joinToString("\n")}"
        } else if (won) {
            "Connections\nPuzzle #$puzzleNum\n$mistakeLabel"
        } else {
            "Connections\nPuzzle #$puzzleNum\nX/4"
        }
        return SyncedRecord(
            nytKey = NytGame.CONNECTIONS.key,
            printDate = printDate,
            outcome = if (won) "Completed" else "Failed",
            score = scoreText,
            timestampSec = stateObj.optLong("timestamp", 0L)
        )
    }

    private fun cardToken(raw: Any?): String = when (raw) {
        null -> ""
        is Number -> raw.toInt().toString()
        is JSONObject -> {
            if (raw.has("position")) raw.optInt("position").toString()
            else raw.optString("content").trim().uppercase(Locale.US)
        }
        else -> raw.toString().trim().uppercase(Locale.US)
    }

    internal fun parseStrandsState(printDate: String, stateObj: JSONObject, clue: String? = null): SyncedRecord? {
        val gd = stateObj.optJSONObject("game_data") ?: return null
        if (!gd.optBoolean("isSolved", false)) return null
        val puzzleNum = (daysBetweenIso("2024-03-04", printDate) + 1).coerceAtLeast(1)
        val hist = gd.optJSONArray("history")
        val emojis = ArrayList<String>()
        if (hist != null) {
            for (i in 0 until hist.length()) {
                val item = hist.opt(i)
                val kind = when (item) {
                    is JSONObject -> item.optString("t").ifEmpty { item.optString("type") }
                    is String -> item
                    else -> ""
                }.uppercase(Locale.US)
                val em = when (kind) {
                    "SPANGRAM", "S" -> "🟡"
                    "HINT", "DOUBLE_HINT", "H" -> "💡"
                    "THEME", "T" -> "🔵"
                    else -> if (kind.contains("HINT")) "💡" else if (kind.contains("SPAN")) "🟡" else "🔵"
                }
                emojis += em
            }
        }
        val grid = if (emojis.isNotEmpty()) {
            emojis.chunked(4).joinToString("\n") { it.joinToString("") }
        } else "🟡🔵🔵🔵"
        val clueLine = if (!clue.isNullOrBlank()) "\n“${clue.trim()}”" else ""
        return SyncedRecord(
            nytKey = NytGame.STRANDS.key,
            printDate = printDate,
            outcome = "Completed",
            score = "Strands #$puzzleNum$clueLine\n$grid",
            timestampSec = stateObj.optLong("timestamp", 0L)
        )
    }

    internal fun parseCrosswordState(game: NytGame, printDate: String, stateObj: JSONObject): SyncedRecord? {
        val gd = stateObj.optJSONObject("game_data") ?: return null
        val firstSolve = gd.optInt("firstSolve", 0)
        val playTime = gd.optInt("playTimeSeconds", 0)
        val completion = gd.optDouble("completionFraction", 0.0)
        val star = gd.optString("star")
        val isSolved = firstSolve > 0 ||
            completion >= 1.0 ||
            star.equals("Gold", ignoreCase = true) ||
            star.equals("Blue", ignoreCase = true) ||
            gd.optBoolean("solved", false)
        if (!isSolved) return null
        val secs = (if (firstSolve > 0) firstSolve else playTime).coerceAtLeast(0)
        val scoreText = if (secs > 0) {
            "${game.title} ($printDate) · ${formatClockSeconds(secs)}"
        } else {
            "${game.title} ($printDate) · Solved"
        }
        return SyncedRecord(
            nytKey = game.key,
            printDate = printDate,
            outcome = "Completed",
            score = scoreText,
            timeMs = if (secs > 0) secs * 1000L else 0L,
            timestampSec = stateObj.optLong("timestamp", 0L)
        )
    }

    internal fun parseSpellingBeeState(
        printDate: String,
        stateObj: JSONObject,
        maxPoints: Int?,
        isToday: Boolean
    ): SyncedRecord? {
        val gd = stateObj.optJSONObject("game_data") ?: return null
        val ansArr = gd.optJSONArray("answers") ?: return null
        val words = ArrayList<String>(ansArr.length())
        for (i in 0 until ansArr.length()) {
            val w = ansArr.optString(i).trim()
            if (w.length >= 4) words += w
        }
        if (words.isEmpty()) return null
        val pts = scoreSpellingBeeWords(words)
        val isRevealed = gd.optBoolean("isRevealed", false)
        val geniusTarget = if (maxPoints != null && maxPoints > 0) (maxPoints * 0.70).roundToInt() else null
        // For today's still-open puzzle, wait until the player reaches Genius/Queen Bee (or reveals answers)
        // so an in-progress morning game with 2 words isn't closed prematurely; for finished past days,
        // log the player's achieved score whenever they played.
        if (isToday && !isRevealed && (geniusTarget == null || pts < geniusTarget)) {
            return null
        }
        val rankLabel = when {
            maxPoints != null && maxPoints > 0 && pts >= maxPoints -> "Queen Bee · "
            geniusTarget != null && pts >= geniusTarget -> "Genius · "
            maxPoints != null && maxPoints > 0 && pts >= (maxPoints * 0.50).roundToInt() -> "Amazing · "
            maxPoints != null && maxPoints > 0 && pts >= (maxPoints * 0.40).roundToInt() -> "Great · "
            else -> ""
        }
        val wordUnit = if (words.size == 1) "word" else "words"
        return SyncedRecord(
            nytKey = NytGame.SPELLING_BEE.key,
            printDate = printDate,
            outcome = "Completed",
            score = "Spelling Bee ($printDate)\n$rankLabel$pts pts · ${words.size} $wordUnit",
            timestampSec = stateObj.optLong("timestamp", 0L)
        )
    }

    internal fun normalizeSudokuDifficultyLabel(raw: String?): String {
        return when (raw?.trim()?.lowercase(Locale.US)) {
            "hard", "3" -> "Hard"
            "medium", "2" -> "Medium"
            "easy", "1" -> "Easy"
            else -> ""
        }
    }

    internal fun inferSudokuDifficulty(stateObj: JSONObject): String {
        normalizeSudokuDifficultyLabel(stateObj.optString("difficulty")).takeIf { it.isNotEmpty() }?.let { return it }
        normalizeSudokuDifficultyLabel(stateObj.optString("level")).takeIf { it.isNotEmpty() }?.let { return it }
        val gd = stateObj.optJSONObject("game_data") ?: return ""
        normalizeSudokuDifficultyLabel(gd.optString("difficulty")).takeIf { it.isNotEmpty() }?.let { return it }
        normalizeSudokuDifficultyLabel(gd.optString("level")).takeIf { it.isNotEmpty() }?.let { return it }
        normalizeSudokuDifficultyLabel(gd.optString("tier")).takeIf { it.isNotEmpty() }?.let { return it }
        return ""
    }

    internal fun resolveHistoricalSudokuDifficulties(
        entries: List<Pair<String, JSONObject>>,
        idOrder: List<String>
    ): List<Pair<String, JSONObject>> {
        val withMeta = entries.map { (diff, st) ->
            val resolved = normalizeSudokuDifficultyLabel(diff).ifEmpty { inferSudokuDifficulty(st) }
            resolved to st
        }
        if (withMeta.all { it.first.isNotEmpty() } || idOrder.size != 3) return withMeta
        // When all 3 daily puzzles were returned for the same print_date, map their sorted puzzle_ids onto today's observed ID ordering.
        val distinctIds = withMeta.mapNotNull { (_, st) ->
            (st.optString("puzzle_id").toIntOrNull() ?: st.optInt("puzzle_id", 0)).takeIf { it > 0 }
        }.distinct().sorted()
        if (distinctIds.size != 3) return withMeta
        val byId = distinctIds.zip(idOrder).toMap()
        return withMeta.map { (diff, st) ->
            if (diff.isNotEmpty()) diff to st
            else {
                val pid = st.optString("puzzle_id").toIntOrNull() ?: st.optInt("puzzle_id", 0)
                (byId[pid].orEmpty()) to st
            }
        }
    }

    internal fun parseSudokuStates(
        printDate: String,
        statesWithDiff: List<Pair<String, JSONObject>>
    ): SyncedRecord? {
        data class SolvedDiff(val diff: String, val secs: Int, val ts: Long)
        val solved = ArrayList<SolvedDiff>()
        for ((rawDiff, st) in statesWithDiff) {
            val gd = st.optJSONObject("game_data") ?: continue
            val firstSolve = gd.optInt("firstSolveTime", 0)
            val playTime = gd.optInt("playTimeSeconds", 0)
            val completion = gd.optDouble("completionFraction", 0.0)
            if (firstSolve > 0 || completion >= 1.0) {
                val secs = (if (firstSolve > 0) firstSolve else playTime).coerceAtLeast(0)
                val diff = normalizeSudokuDifficultyLabel(rawDiff).ifEmpty { inferSudokuDifficulty(st) }
                solved += SolvedDiff(diff, secs, st.optLong("timestamp", 0L))
            }
        }
        if (solved.isEmpty()) return null
        val diffRank = mapOf("Hard" to 3, "Medium" to 2, "Easy" to 1)
        val primary = solved.sortedWith(
            compareByDescending<SolvedDiff> { diffRank[it.diff] ?: 0 }
                .thenBy { if (it.secs > 0) it.secs else Int.MAX_VALUE }
        ).first()
        val diffPart = if (primary.diff.isNotEmpty()) " · ${primary.diff}" else ""
        val timePart = if (primary.secs > 0) " · ${formatClockSeconds(primary.secs)}" else " · Solved"
        return SyncedRecord(
            nytKey = NytGame.SUDOKU.key,
            printDate = printDate,
            outcome = "Completed",
            score = "NYT Sudoku ($printDate)$diffPart$timePart",
            timeMs = if (primary.secs > 0) primary.secs * 1000L else 0L,
            timestampSec = solved.maxOf { it.ts }
        )
    }

    internal fun formatClockSeconds(totalSeconds: Int): String {
        val s = totalSeconds.coerceAtLeast(0)
        val h = s / 3600
        val m = (s % 3600) / 60
        val sec = s % 60
        return if (h > 0) {
            String.format(Locale.US, "%d:%02d:%02d", h, m, sec)
        } else {
            String.format(Locale.US, "%d:%02d", m, sec)
        }
    }

    /**
     * Spelling Bee resets at 03:00 America/New_York, so between 00:00 and 02:59 ET (9 PM–Midnight PT)
     * the still-active puzzle carries the previous ET calendar date as its `print_date`.
     */
    internal fun spellingBeeActivePrintDate(nowMs: Long): String {
        val nyTz = TimeZone.getTimeZone("America/New_York")
        val cal = Calendar.getInstance(nyTz).apply {
            timeInMillis = nowMs
            if (get(Calendar.HOUR_OF_DAY) < 3) {
                add(Calendar.DAY_OF_MONTH, -1)
            }
        }
        return String.format(
            Locale.US,
            "%04d-%02d-%02d",
            cal.get(Calendar.YEAR),
            cal.get(Calendar.MONTH) + 1,
            cal.get(Calendar.DAY_OF_MONTH)
        )
    }

    internal fun formatDateInZone(ms: Long, tz: TimeZone): String {
        val cal = Calendar.getInstance(tz).apply { timeInMillis = ms }
        return String.format(
            Locale.US,
            "%04d-%02d-%02d",
            cal.get(Calendar.YEAR),
            cal.get(Calendar.MONTH) + 1,
            cal.get(Calendar.DAY_OF_MONTH)
        )
    }

    internal fun addDaysIso(isoDate: String, deltaDays: Int): String {
        val p = isoDate.split('-')
        if (p.size != 3) return isoDate
        val y = p[0].toIntOrNull() ?: return isoDate
        val m = p[1].toIntOrNull() ?: return isoDate
        val d = p[2].toIntOrNull() ?: return isoDate
        val cal = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
            clear()
            set(y, m - 1, d)
            add(Calendar.DAY_OF_MONTH, deltaDays)
        }
        return String.format(
            Locale.US,
            "%04d-%02d-%02d",
            cal.get(Calendar.YEAR),
            cal.get(Calendar.MONTH) + 1,
            cal.get(Calendar.DAY_OF_MONTH)
        )
    }

    internal fun daysBetweenIso(startIso: String, endIso: String): Int {
        fun toEpochDay(s: String): Long? {
            val p = s.split('-')
            if (p.size != 3) return null
            val y = p[0].toIntOrNull() ?: return null
            val m = p[1].toIntOrNull() ?: return null
            val d = p[2].toIntOrNull() ?: return null
            val cal = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
                clear()
                set(y, m - 1, d)
            }
            return cal.timeInMillis / 86_400_000L
        }
        val a = toEpochDay(startIso) ?: return 0
        val b = toEpochDay(endIso) ?: return 0
        return (b - a).toInt()
    }
}
