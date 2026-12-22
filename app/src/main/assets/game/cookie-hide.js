// Hide Cookie Banners (1.8.0): hides the cookie / consent pop-ups of the common consent tools on game
// pages and lets the page scroll again. Nothing is clicked or accepted: the banner is only hidden.
(function () {
  if (window.__dailiesCookieHide) return;
  window.__dailiesCookieHide = true;
  var SELECTORS = [
    '#onetrust-consent-sdk', '#onetrust-banner-sdk', '.onetrust-pc-dark-filter',
    '#CybotCookiebotDialog', '#CybotCookiebotDialogBodyUnderlay',
    '.fc-consent-root', '.fc-dialog-overlay',
    '#qc-cmp2-container', '.qc-cmp2-container',
    '#didomi-host', '.didomi-popup-backdrop',
    'div[id^="sp_message_container_"]', '.sp_veil',
    '#usercentrics-root', '#usercentrics-cmp-ui',
    '#truste-consent-track', '#truste-consent-content', '.truste_overlay', '.truste_box_overlay',
    '.osano-cm-window', '.osano-cm-dialog',
    '#cmpbox', '#cmpbox2', '.cmpboxBG',
    '#iubenda-cs-banner', '.iubenda-cs-overlay',
    '.cc-window.cc-banner', '.cc-window.cc-floating', '.cc-grower',
    '.cky-consent-container', '.cky-overlay', '.cky-modal',
    '#cookie-law-info-bar', '.cli-modal-backdrop',
    '#moove_gdpr_cookie_info_bar',
    '#cmplz-cookiebanner-container', '.cmplz-cookiebanner',
    '#termly-code-snippet-support',
    '#klaro', '.klaro .cookie-notice',
    '#axeptio_overlay',
    '#tarteaucitronRoot',
    '.cookiefirst-root',
    '#hs-eu-cookie-confirmation',
    '#gdpr-consent-tool-wrapper', '#_evidon_banner', '.evidon-banner', '#consent_blackbar',
    '#ccc.ccc-module', '#ccc[role="region"]', '#ccc-overlay',
    '#cookie-banner', '#cookieBanner', '#cookie-notice', '#cookieNotice', '#cookie-consent-banner', '#cookieConsent',
    '.cookie-banner', '.cookie-consent-banner', '.cookie-notice-container', '.js-cookie-consent',
    '#gdpr-cookie-message', '#consent-banner', '.consent-banner'
  ];
  // Classes these tools put on <html>/<body> to stop the page scrolling behind the banner.
  var LOCK_CSS = 'html.sp-message-open, html.didomi-popup-open, html.cmplz-banner-open, html.klaro-open'
    + ' { overflow-y: auto !important; }\n'
    + 'html.sp-message-open body, body.didomi-popup-open, body.qc-cmp-showing, body.qc-cmp-ui-showing,'
    + ' body.cky-modal-open, body.cli-barmodal-open, body.iubenda-cs-blocking, body.osano-cm-no-scroll, body.tarteaucitron-modal-open'
    + ' { overflow: visible !important; }';
  var css = SELECTORS.join(',\n') + ' { display: none !important; visibility: hidden !important; pointer-events: none !important; }\n' + LOCK_CSS;
  function addStyle() {
    var root = document.head || document.documentElement;
    if (!root) return false;
    if (document.getElementById('dailies-cookie-hide')) return true;
    var s = document.createElement('style');
    s.id = 'dailies-cookie-hide';
    s.textContent = css;
    root.appendChild(s);
    return true;
  }
  if (!addStyle()) document.addEventListener('readystatechange', addStyle, { once: true });
  // Some tools set overflow:hidden or overflow-y:hidden straight on <html>/<body>: undo that once their banner is (hidden) on the page.
  var joined = SELECTORS.join(',');
  function hasVisibleNonCmpDialog() {
    var dialogs = document.querySelectorAll('dialog[open], [role="dialog"], [role="alertdialog"], [aria-modal="true"]');
    for (var i = 0; i < dialogs.length; i++) {
      var d = dialogs[i];
      if (!d || d.hasAttribute('hidden') || d.getAttribute('aria-hidden') === 'true') continue;
      if (d.matches && d.matches(joined)) continue;
      if (d.closest && d.closest(joined)) continue;
      var cs = window.getComputedStyle(d);
      if (cs.display === 'none' || cs.visibility === 'hidden' || parseFloat(cs.opacity) === 0) continue;
      var r = d.getBoundingClientRect();
      if (r.width > 40 && r.height > 40) return true;
    }
    return false;
  }
  function hasRealBanner() {
    var hits = document.querySelectorAll(joined);
    if (!hits || !hits.length) return false;
    for (var i = 0; i < hits.length; i++) {
      var el = hits[i];
      if (!el || el.nodeType !== 1) continue;
      if (el.hasAttribute('hidden') || el.getAttribute('aria-hidden') === 'true') continue;
      if (el.textContent && el.textContent.trim().length > 0) return true;
      if (el.children && el.children.length > 0) return true;
    }
    return false;
  }
  function unlock() {
    try {
      if (!hasRealBanner() || hasVisibleNonCmpDialog()) return;
      [document.documentElement, document.body].forEach(function (el) {
        if (!el || !el.style) return;
        if (el.style.overflow === 'hidden') el.style.overflow = '';
        if (el.style.overflowY === 'hidden') el.style.overflowY = '';
      });
    } catch (e) {}
  }
  var observer = null;
  var observedBody = null;
  function watchLocks() {
    try {
      if (typeof MutationObserver !== 'function') return;
      if (!observer) {
        var timer = null;
        observer = new MutationObserver(function () {
          if (timer) return;
          timer = setTimeout(function () { timer = null; addStyle(); unlock(); }, 50);
        });
        setTimeout(function () {
          try { if (observer) observer.disconnect(); } catch (e) {}
          observer = null;
        }, 20000);
      }
      if (document.documentElement && !watchedRoot) {
        watchedRoot = true;
        observer.observe(document.documentElement, { attributes: true, attributeFilter: ['class', 'style'] });
      }
      if (document.body && document.body !== observedBody) {
        observedBody = document.body;
        observer.observe(document.body, { attributes: true, attributeFilter: ['class', 'style'] });
      }
    } catch (e) {}
  }
  var watchedRoot = false;
  watchLocks();
  if (!document.body) document.addEventListener('DOMContentLoaded', function () { addStyle(); watchLocks(); unlock(); }, { once: true });
  [800, 2000, 4000, 8000, 15000].forEach(function (ms) { setTimeout(function () { addStyle(); watchLocks(); unlock(); }, ms); });
})();
