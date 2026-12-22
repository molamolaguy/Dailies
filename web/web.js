/*
 * Dailies web app: the parts the Android app does natively, done with browser features.
 * Loaded only by the web build (web/build.mjs adds it to index.html); it does nothing inside the app.
 *
 *  - Games open in a new tab. Coming back to Dailies counts as "back from the game", so the hub asks
 *    "Finished?" with Solved / Missed / Paste, as the app does after its game player.
 *  - Offline: a service worker (sw.js) keeps the hub working without a connection.
 *  - Storage: asks the browser to keep the hub's data (navigator.storage.persist).
 *  - Install hint: on iPhone / iPad Safari, how to add Dailies to the Home Screen; elsewhere, the
 *    browser's own Install prompt.
 */
(function () {
  'use strict';
  if (window.AndroidBridge) return;

  const PENDING_KEY = 'dailies_web_open_game';
  const HINT_KEY = 'dailies_web_install_hint_dismissed';
  const MAX_AWAY_MS = 6 * 3600000;
  const MIN_AWAY_MS = 8000;

  const store = {
    get(k) { try { return localStorage.getItem(k); } catch (e) { return null; } },
    set(k, v) { try { if (v === null) localStorage.removeItem(k); else localStorage.setItem(k, v); } catch (e) {} }
  };
  function readPending() {
    try { const p = JSON.parse(store.get(PENDING_KEY) || 'null'); return p && typeof p.id === 'string' ? p : null; } catch (e) { return null; }
  }
  function writePending(p) { store.set(PENDING_KEY, p ? JSON.stringify(p) : null); }

  function whenAppReady(fn, settleMs = 80) {
    const run = () => setTimeout(fn, settleMs);
    if (document.readyState === 'loading') {
      document.addEventListener('DOMContentLoaded', run, { once: true });
    } else {
      run();
    }
  }

  // ---- Playing a game in another tab, then coming back ----
  function returned(p) {
    const away = Date.now() - Number(p.openedAt || 0);
    if (!p.left && away < MIN_AWAY_MS) return;
    writePending(null);
    if (!(away >= MIN_AWAY_MS) || away > MAX_AWAY_MS) return;
    const report = () => {
      // Do not report raw wall-clock tab-away time as active playTime (user may leave tab open for hours);
      // pass { fromWebTab: true } so the hub still asks "Finished?" without inflating play time.
      if (typeof window.onReturnFromGame === 'function') {
        window.onReturnFromGame(p.id, false, 0, '', p.openedAt, { fromWebTab: true });
      } else if (document.readyState !== 'complete') {
        window.addEventListener('load', () => {
          if (typeof window.onReturnFromGame === 'function') {
            window.onReturnFromGame(p.id, false, 0, '', p.openedAt, { fromWebTab: true });
          }
        }, { once: true });
      }
    };
    // The hub may still be starting (the page was reloaded while away).
    if (typeof window.onReturnFromGame === 'function') setTimeout(report, 50);
    else whenAppReady(report, 80);
  }

  function handleReturnCheck() {
    const p = readPending();
    if (!p) return;
    if (document.visibilityState === 'hidden') {
      if (!p.left) writePending(Object.assign(p, { left: true }));
    } else if (p.left) {
      returned(p);
    }
  }

  window.DailiesWeb = {
    isStandalone: () => Boolean((window.matchMedia && window.matchMedia('(display-mode: standalone)').matches) || window.navigator.standalone),
    openGame(id, url) {
      if (!/^https?:/i.test(String(url || '').trim())) return;
      writePending({ id: String(id), openedAt: Date.now(), left: false });
      window.open(url, '_blank', 'noopener,noreferrer');
    }
  };

  document.addEventListener('visibilitychange', handleReturnCheck);
  window.addEventListener('focus', () => {
    const p = readPending();
    if (p && (p.left || Date.now() - Number(p.openedAt || 0) >= MIN_AWAY_MS)) returned(p);
  });
  window.addEventListener('pageshow', () => {
    if (document.visibilityState !== 'visible') return;
    const p = readPending();
    if (p && (p.left || Date.now() - Number(p.openedAt || 0) >= MIN_AWAY_MS)) returned(p);
  });
  window.addEventListener('pagehide', () => {
    const p = readPending();
    if (p && !p.left) writePending(Object.assign(p, { left: true }));
  });
  // Opened again after the browser closed the page while the game was on screen (common on iPhone).
  const atStart = readPending();
  if (atStart) {
    if (document.visibilityState === 'visible') {
      if (atStart.left || Date.now() - Number(atStart.openedAt || 0) >= MIN_AWAY_MS) returned(atStart);
      else writePending(null);
    } else {
      const onVisibleStart = () => {
        if (document.visibilityState !== 'visible') return;
        document.removeEventListener('visibilitychange', onVisibleStart);
        const p = readPending();
        if (p && (p.left || Date.now() - Number(p.openedAt || 0) >= MIN_AWAY_MS)) returned(p);
      };
      document.addEventListener('visibilitychange', onVisibleStart);
    }
  }

  // Keep PWA browser chrome theme-color aligned with the selected theme & light/dark/AMOLED mode.
  function syncThemeColorMeta() {
    const meta = document.querySelector('meta[name="theme-color"]');
    if (!meta) return;
    const cs = getComputedStyle(document.documentElement);
    const bg = cs.getPropertyValue('--md-surface').trim() || cs.getPropertyValue('--md-background').trim();
    if (bg) meta.setAttribute('content', bg);
  }
  try {
    let tcRaf = 0;
    const scheduleSync = () => {
      if (tcRaf) return;
      tcRaf = requestAnimationFrame(() => { tcRaf = 0; syncThemeColorMeta(); });
    };
    new MutationObserver(scheduleSync).observe(document.documentElement, {
      attributes: true,
      attributeFilter: ['class', 'style', 'data-theme', 'data-amoled', 'data-m4-seed', 'data-gold', 'data-ruby']
    });
    whenAppReady(scheduleSync, 0);
  } catch (e) {}

  // ---- Offline + keeping the data ----
  if ('serviceWorker' in navigator && (location.protocol === 'https:' || location.hostname === 'localhost' || location.hostname === '127.0.0.1')) {
    whenAppReady(() => { navigator.serviceWorker.register('sw.js', { updateViaCache: 'none' }).catch(() => {}); }, 80);
  }
  try { if (navigator.storage && navigator.storage.persist) navigator.storage.persist().catch(() => {}); } catch (e) {}

  // ---- Install hint ----
  let deferredPrompt = null;
  window.addEventListener('beforeinstallprompt', (e) => {
    e.preventDefault();
    deferredPrompt = e;
    showHint();
  });
  function isIosSafari() {
    const ua = navigator.userAgent || '';
    const ios = /iPhone|iPad|iPod/.test(ua) || (navigator.platform === 'MacIntel' && navigator.maxTouchPoints > 1);
    return ios && !window.DailiesWeb.isStandalone();
  }
  function showHint() {
    if (!document.body) return;
    if (store.get(HINT_KEY) || window.DailiesWeb.isStandalone() || document.getElementById('webInstallHint')) return;
    if (!deferredPrompt && !isIosSafari()) return;
    const bar = document.createElement('div');
    bar.id = 'webInstallHint';
    bar.className = 'web-install-hint';
    bar.setAttribute('role', 'status');
    bar.innerHTML = deferredPrompt
      ? '<span class="wih-text"><strong>Install Dailies</strong> for its own icon and a full-screen view.</span><button type="button" class="wih-go">Install</button><button type="button" class="wih-x" aria-label="Dismiss">✕</button>'
      : '<span class="wih-text"><strong>Add Dailies to your Home Screen:</strong> tap <span class="wih-share" aria-label="Share">'
        + '<svg width="15" height="15" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M12 3v12"/><path d="M8 7l4-4 4 4"/><path d="M5 12v7a2 2 0 0 0 2 2h10a2 2 0 0 0 2-2v-7"/></svg>'
        + '</span> Share, then <strong>Add to Home Screen</strong>.</span><button type="button" class="wih-x" aria-label="Dismiss">✕</button>';
    document.body.appendChild(bar);
    bar.querySelector('.wih-x').addEventListener('click', () => { store.set(HINT_KEY, '1'); bar.remove(); });
    const go = bar.querySelector('.wih-go');
    if (go) go.addEventListener('click', async () => {
      bar.remove();
      try { deferredPrompt.prompt(); await deferredPrompt.userChoice; } catch (e) {}
      deferredPrompt = null;
    });
  }
  whenAppReady(showHint, 1500);
  window.addEventListener('appinstalled', () => { const b = document.getElementById('webInstallHint'); if (b) b.remove(); });
})();
