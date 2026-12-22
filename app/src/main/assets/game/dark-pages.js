/* Smart Dark WebView Mode for Dailies GameActivity.
 * - Propagates prefers-color-scheme: dark to JS (even when Android system theme is Light).
 * - Replaces Chromium's destructive ALGORITHMIC_DARKENING on NYT Games with a tailored dark theme
 *   that preserves puzzle colors (Crossword blocks, Connections categories, Wordle tiles,
 *   Spelling Bee hive, Strands highlights).
 * - Prevents double-darkening on sites that already render a dark background.
 */
(function () {
  'use strict';
  if (window.__dailiesDarkPagesInstalled) return;
  window.__dailiesDarkPagesInstalled = true;

  var cfg = window.__dailiesDarkCfg || {};
  var isAmoled = Boolean(cfg.amoled);
  var bgMain = isAmoled ? '#000000' : '#121213';
  var bgCard = isAmoled ? '#0d0d10' : '#1c1c1f';
  var bgElev = isAmoled ? '#16161b' : '#26262b';
  var borderCol = isAmoled ? '#2c2c34' : '#323238';
  var textMain = '#f2f3f5';
  var textMuted = '#a8adb8';

  // 1. Honor prefers-color-scheme: dark in matchMedia even if the OS is in Light mode.
  try {
    if (typeof window.matchMedia === 'function' && !window.matchMedia.__dailiesDarkPatched) {
      var origMatchMedia = window.matchMedia.bind(window);
      var patched = function (query) {
        var q = String(query || '').toLowerCase();
        var mql = origMatchMedia(query);
        if (q.indexOf('prefers-color-scheme') >= 0) {
          var wantDark = q.indexOf('dark') >= 0;
          var wantLight = q.indexOf('light') >= 0;
          if (wantDark || wantLight) {
            var forced = wantDark && !wantLight;
            try {
              return new Proxy(mql, {
                get: function (target, prop) {
                  if (prop === 'matches') return forced;
                  var v = target[prop];
                  return typeof v === 'function' ? v.bind(target) : v;
                },
                set: function (target, prop, value) {
                  target[prop] = value;
                  return true;
                }
              });
            } catch (e) {
              return mql;
            }
          }
        }
        return mql;
      };
      patched.__dailiesDarkPatched = true;
      window.matchMedia = patched;
    }
  } catch (e) {}

  function ensureColorSchemeDark() {
    try {
      var forcedLight = document.getElementById('dailies-force-light-scheme');
      if (forcedLight && forcedLight.parentNode) forcedLight.parentNode.removeChild(forcedLight);
      var head = document.head || document.documentElement;
      if (!head) return;
      var meta = document.querySelector('meta[name="color-scheme"]');
      if (!meta) {
        meta = document.createElement('meta');
        meta.name = 'color-scheme';
        meta.content = 'dark';
        head.appendChild(meta);
      } else if (String(meta.content || '').toLowerCase().indexOf('dark') < 0) {
        meta.content = 'dark';
      }
      document.documentElement.style.colorScheme = 'dark';
    } catch (e) {}
  }

  function injectStyle(id, css) {
    try {
      var root = document.head || document.documentElement;
      if (!root) return false;
      var el = document.getElementById(id);
      if (!el) {
        el = document.createElement('style');
        el.id = id;
        root.appendChild(el);
      }
      if (el.textContent !== css) el.textContent = css;
      return true;
    } catch (e) {
      return false;
    }
  }

  var host = '';
  var path = '';
  try {
    host = String(location.hostname || '').toLowerCase().replace(/\.$/, '').replace(/^www\./, '').replace(/^m\./, '');
    path = String(location.pathname || '').toLowerCase();
  } catch (e) {}

  var NYT_TAILORED_PATH_RE = /^\/(?:games\/(?:wordle|connections|strands)(?:\/|$)|crosswords(?:\/|$)|puzzles\/(?:spelling-bee|vertex)(?:\/|$)|athletic\/connections-sports-edition(?:\/|$))/;
  var isNytAuth = host === 'myaccount.nytimes.com' || host.indexOf('myaccount') === 0 || host === 'sso.nytimes.com';
  var isNytGames = !isNytAuth && (host === 'nytimes.com' || host.slice(-12) === '.nytimes.com') && NYT_TAILORED_PATH_RE.test(path);

  // 2. NYT Games tailored dark mode: opt out of Chromium's destructive ALGORITHMIC_DARKENING
  //    on tailored NYT puzzles (Wordle, Connections, Strands, Crosswords, Spelling Bee, Vertex)
  //    while letting Sudoku, Letter Boxed, Tiles, and Pips use safe algorithmic darkening.
  if (isNytGames) {
    var nytCss = [
      ':root, html { color-scheme: dark !important; background-color: ' + bgMain + ' !important; }',
      'body, #pz-game-root, .pz-game-screen, .pz-content, .pz-page, [class*="App-module_gameContainer"], [class*="App-module_main"], [class*="Portal-module_portal"], [class*="Vertex"] {',
      '  background-color: ' + bgMain + ' !important;',
      '  color: ' + textMain + ' !important;',
      '}',
      /* Top bars, headers, footers, modals, drawers, welcome screens */
      'header, .pz-header, .pz-nav, .pz-toolbar, .pz-drawer, .pz-modal, .pz-dialog, [role="dialog"], [class*="Modal-module_content"], [class*="Welcome-module_"], [class*="Moment-module_"], [class*="Nav-module_"], [class*="Header-module_"], .xwd__header, .xwd__toolbar {',
      '  background-color: ' + bgCard + ' !important;',
      '  color: ' + textMain + ' !important;',
      '  border-color: ' + borderCol + ' !important;',
      '}',
      /* Zero-specificity modal prose & chrome controls so primary light/white CTA buttons keep their own dark text */
      ':where(header, .pz-header) :where(a, button), :where(.pz-toolbar, .pz-nav) :where(button), :where([role="dialog"], .pz-modal, .pz-dialog, [class*="Modal"], [class*="modal"]) :where(p, h1, h2, h3, h4, li, label) {',
      '  color: inherit;',
      '}',
      ':where([role="dialog"], .pz-modal, .pz-dialog, [class*="Modal"], [class*="modal"]) button:where(:not([class]), [aria-label*="close" i], [class*="close" i], [data-testid*="close" i]) {',
      '  color: ' + textMain + ';',
      '}',
      /* Monochrome UI icons in chrome/toolbars (never game board SVGs or multi-color .pz-icon game logos) */
      'header svg:not([data-preserve-color]), .pz-header svg, .pz-toolbar svg, .xwd__toolbar svg {',
      '  color: ' + textMain + ';',
      '}',
      '.pz-nav__hamburger, .pz-toolbar-button-icon {',
      '  filter: invert(1) brightness(1.15);',
      '}',
      /* Wordle: crisp dark background + dark empty tiles while keeping green/yellow/gray state tiles untouched */
      '[class*="Tile-module_tile"][data-state="empty"], [class*="Tile-module_tile"][data-state="tbd"] {',
      '  background-color: ' + bgMain + ' !important;',
      '  color: ' + textMain + ' !important;',
      '  border-color: ' + borderCol + ' !important;',
      '}',
      '[class*="Key-module_key"]:not([data-state="correct"]):not([data-state="present"]):not([data-state="absent"]) {',
      '  background-color: #4a4a52 !important;',
      '  color: #ffffff !important;',
      '}',
      /* Connections: dark unselected cards, crisp selected cards, untouched yellow/green/blue/purple solved rows */
      '[class*="Card-module_card"]:not([class*="Card-module_selected"]):not([data-selected="true"]), label[class*="Card-module_label"]:not([class*="Card-module_selected"]) {',
      '  background-color: ' + bgElev + ' !important;',
      '  color: ' + textMain + ' !important;',
      '  border-color: ' + borderCol + ' !important;',
      '}',
      '[class*="Card-module_selected"], [class*="Card-module_card"][data-selected="true"] {',
      '  background-color: #e4e4e7 !important;',
      '  color: #111114 !important;',
      '}',
      '[class*="SolvedCategory-module_"], [class*="CompletedCategory-module_"] {',
      '  color: #111114 !important;',
      '}',
      '[class*="MistakesRemaining-module_bubble"] {',
      '  background-color: #d4d4d8 !important;',
      '}',
      '[class*="ActionButton-module_"]:not([disabled]) {',
      '  border-color: #71717a !important;',
      '  color: ' + textMain + ' !important;',
      '  background-color: transparent !important;',
      '}',
      '[class*="ActionButton-module_submit"]:not([disabled]) {',
      '  background-color: #f4f4f5 !important;',
      '  color: #111114 !important;',
      '  border-color: #f4f4f5 !important;',
      '}',
      /* Strands: dark board & clean letter contrast, preserve blue/gold highlights */
      '[class*="Board-module_board"], [class*="Strands"] main {',
      '  background-color: ' + bgMain + ' !important;',
      '}',
      '[class*="ThemeBox-module_"], [class*="HintButton-module_"] {',
      '  background-color: ' + bgCard + ' !important;',
      '  color: ' + textMain + ' !important;',
      '  border-color: ' + borderCol + ' !important;',
      '}',
      /* Crosswords (Mini, Midi, Daily): preserve black block squares, darken empty cells, clue bar & clue lists */
      '.xwd__board--content, .xwd__layout--cluelist, .xwd__clue-list--wrapper, .xwd__clue-list--list, .xwd__clue-bar-mobile--bar {',
      '  background-color: ' + bgMain + ' !important;',
      '  color: ' + textMain + ' !important;',
      '}',
      '.xwd__clue-bar-mobile--bar, .xwd__clue-bar-desktop--bar {',
      '  background-color: #1e293b !important;',
      '  color: #f8fafc !important;',
      '}',
      '.xwd__clue--li {',
      '  color: ' + textMain + ' !important;',
      '  border-color: ' + borderCol + ' !important;',
      '}',
      '.xwd__clue--selected, .xwd__clue--highlighted {',
      '  background-color: #1e3a5f !important;',
      '  color: #ffffff !important;',
      '}',
      'rect.xwd__cell--cell {',
      '  fill: #1c1c21 !important;',
      '  stroke: #464652 !important;',
      '}',
      'rect.xwd__cell--block {',
      '  fill: #000000 !important;',
      '  stroke: #2c2c34 !important;',
      '}',
      'rect.xwd__cell--highlighted {',
      '  fill: #213c5e !important;',
      '}',
      'rect.xwd__cell--selected {',
      '  fill: #d4a617 !important;',
      '}',
      'g.xwd__cell text {',
      '  fill: #f4f4f6 !important;',
      '}',
      'g.xwd__cell:has(rect.xwd__cell--selected) text {',
      '  fill: #09090b !important;',
      '}',
      '.xwd__keyboard, .xwd__keyboard--row, .pz-keyboard {',
      '  background-color: ' + bgCard + ' !important;',
      '}',
      '.xwd__keyboard--key, .pz-keyboard-button {',
      '  background-color: #34343c !important;',
      '  color: #ffffff !important;',
      '}',
      /* Spelling Bee: keep yellow center hexagon, darken outer hexagons and word lists */
      '.sb-content-box, .sb-wordlist-box, .sb-progress-box, .sb-status-box, .sb-hive-controls {',
      '  background-color: ' + bgMain + ' !important;',
      '  color: ' + textMain + ' !important;',
      '  border-color: ' + borderCol + ' !important;',
      '}',
      '.sb-wordlist-window, .sb-wordlist-heading, .sb-modal-content {',
      '  background-color: ' + bgCard + ' !important;',
      '  color: ' + textMain + ' !important;',
      '  border-color: ' + borderCol + ' !important;',
      '}',
      '.hive-cell.outer .cell-fill { fill: #2c2c34 !important; }',
      '.hive-cell.outer .cell-letter { fill: #f4f4f6 !important; }',
      '.hive-cell.center .cell-fill { fill: #f7da21 !important; }',
      '.hive-cell.center .cell-letter { fill: #111114 !important; }',
      '.hive-action { background-color: ' + bgElev + ' !important; color: ' + textMain + ' !important; border-color: ' + borderCol + ' !important; }',
      '.sb-progress-line { background-color: ' + borderCol + ' !important; }',
      '.sb-input-placeholder { color: ' + textMuted + ' !important; }',
      /* General inputs & muted text */
      'input, textarea, select { background-color: ' + bgElev + '; color: ' + textMain + '; border-color: ' + borderCol + '; }'
    ].join('\n');

    var applyNyt = function () {
      var curPath = '';
      try { curPath = String(location.pathname || '').toLowerCase(); } catch (e) {}
      var tailored = NYT_TAILORED_PATH_RE.test(curPath);
      var existing = document.getElementById('dailies-smart-dark-nyt');
      if (tailored) {
        ensureColorSchemeDark();
        injectStyle('dailies-smart-dark-nyt', nytCss);
        var styleEl = document.getElementById('dailies-smart-dark-nyt');
        if (styleEl) styleEl.disabled = false;
        try {
          if (curPath.indexOf('/games/wordle') === 0 && document.body && !document.body.classList.contains('dark')) {
            document.body.classList.add('dark');
          }
        } catch (e) {}
      } else if (existing) {
        existing.disabled = true;
      }
    };
    applyNyt();
    document.addEventListener('DOMContentLoaded', applyNyt, { once: true });
    window.addEventListener('load', applyNyt, { once: true });
    try {
      var hp = window.History && window.History.prototype;
      if (hp && !hp.__dailiesDarkNytHooked) {
        hp.__dailiesDarkNytHooked = true;
        ['pushState', 'replaceState'].forEach(function (fnName) {
          if (typeof hp[fnName] === 'function') {
            var origFn = hp[fnName];
            hp[fnName] = function () {
              var res = origFn.apply(this, arguments);
              applyNyt();
              return res;
            };
          }
        });
      }
      window.addEventListener('popstate', applyNyt);
    } catch (e) {}
    return;
  }

  // 3. General sites: let Chromium's ALGORITHMIC_DARKENING darken light pages, and only opt out
  //    (via color-scheme: dark) when the page itself already renders a dark background with light text.
  //    GameActivity already paints the native WebView surface dark before first paint, so we must NOT
  //    inject an html background here (which would poison computed-background detection).
  var colorProbeCtx = null;
  function parseColorToRgba(str) {
    if (!str || str === 'transparent') return { r: 0, g: 0, b: 0, a: 0 };
    var m = String(str).match(/^rgba?\(\s*([\d.]+)\s*,\s*([\d.]+)\s*,\s*([\d.]+)(?:\s*,\s*([\d.]+))?\s*\)$/i);
    if (m) {
      return {
        r: parseFloat(m[1]),
        g: parseFloat(m[2]),
        b: parseFloat(m[3]),
        a: m[4] === undefined ? 1 : parseFloat(m[4])
      };
    }
    // Modern CSS Color 4 spaces (lab(), oklch(), oklab(), color(display-p3 ...), etc. used by Tailwind v4)
    try {
      if (!colorProbeCtx) {
        var canvas = document.createElement('canvas');
        canvas.width = 1;
        canvas.height = 1;
        colorProbeCtx = canvas.getContext('2d', { willReadFrequently: true });
      }
      if (!colorProbeCtx) return null;
      colorProbeCtx.clearRect(0, 0, 1, 1);
      colorProbeCtx.fillStyle = '#000000';
      colorProbeCtx.fillStyle = str;
      colorProbeCtx.fillRect(0, 0, 1, 1);
      var d = colorProbeCtx.getImageData(0, 0, 1, 1).data;
      return { r: d[0], g: d[1], b: d[2], a: d[3] / 255 };
    } catch (e) {
      return null;
    }
  }

  function luminance(c) {
    if (!c) return null;
    return (0.2126 * c.r + 0.7152 * c.g + 0.0722 * c.b) / 255;
  }

  function isVisibleViewportSurface(el, vw, vh) {
    if (!el || el.nodeType !== 1) return false;
    var cs = getComputedStyle(el);
    if (cs.display === 'none' || cs.visibility === 'hidden' || parseFloat(cs.opacity) < 0.1) return false;
    var r = el.getBoundingClientRect();
    if (vw > 0 && vh > 0) {
      return r.width >= vw * 0.5 && r.height >= vh * 0.4;
    }
    return r.width > 0 && r.height > 0;
  }

  function sampleEffectiveSurface() {
    var bodyCs = getComputedStyle(document.body);
    var htmlCs = getComputedStyle(document.documentElement);
    var fg = parseColorToRgba(bodyCs.color);
    var vw = window.innerWidth || 0;
    var vh = window.innerHeight || 0;
    var candidates = [];
    var seen = new Set();
    function pushCandidate(el, requireLarge) {
      if (!el || el.nodeType !== 1 || seen.has(el)) return;
      if (requireLarge && !isVisibleViewportSurface(el, vw, vh)) return;
      seen.add(el);
      candidates.push(el);
    }
    var spaRoot = document.querySelector('main, #__next, #root, #app, #svelte');
    if (spaRoot) {
      pushCandidate(spaRoot, false);
      var spaKids = spaRoot.children;
      for (var s = 0; spaKids && s < spaKids.length && s < 4; s++) {
        var sk = spaKids[s];
        if (sk.tagName === 'DIV' || sk.tagName === 'MAIN' || sk.tagName === 'CANVAS') pushCandidate(sk, true);
      }
    }
    var bodyKids = document.body.children;
    for (var b = 0; bodyKids && b < bodyKids.length && b < 8; b++) {
      var bk = bodyKids[b];
      var tag = bk.tagName;
      if (tag !== 'DIV' && tag !== 'MAIN' && tag !== 'CANVAS') continue;
      if (getComputedStyle(bk).display === 'contents') {
        var innerKids = bk.children;
        for (var k = 0; innerKids && k < innerKids.length && k < 4; k++) {
          var ik = innerKids[k];
          if (ik.tagName === 'DIV' || ik.tagName === 'MAIN' || ik.tagName === 'CANVAS') pushCandidate(ik, true);
        }
      } else {
        pushCandidate(bk, true);
      }
    }
    var mainCanvas = document.querySelector('canvas');
    if (mainCanvas) pushCandidate(mainCanvas, true);
    pushCandidate(document.body, false);
    pushCandidate(document.documentElement, false);

    var effBg = null;
    var isCanvasSurface = false;
    for (var i = 0; i < candidates.length; i++) {
      var el = candidates[i];
      var elCs = getComputedStyle(el);
      var c = parseColorToRgba(elCs.backgroundColor);
      if (c && c.a >= 0.5) {
        effBg = c;
        isCanvasSurface = el.tagName === 'CANVAS';
        if (el !== document.body && el !== document.documentElement) {
          var elFg = parseColorToRgba(elCs.color);
          if (elFg && elFg.a >= 0.5) fg = elFg;
        }
        break;
      }
    }
    return {
      bg: effBg,
      fg: fg,
      isCanvasSurface: isCanvasSurface,
      htmlScheme: String(htmlCs.colorScheme || '').toLowerCase()
    };
  }

  function stripFalseDarkColorScheme() {
    try {
      var meta = document.querySelector('meta[name="color-scheme"]');
      if (meta && String(meta.content || '').toLowerCase().indexOf('dark') >= 0) {
        meta.content = 'light';
      }
      injectStyle('dailies-force-light-scheme', ':root, html { color-scheme: light !important; }');
    } catch (e) {}
  }

  function detectAndNormalizeDarkPage() {
    try {
      if (!document.body || !document.documentElement) return;
      var s = sampleEffectiveSurface();
      if (!s.bg) return;
      var bgLum = luminance(s.bg);
      if (bgLum === null) return;
      var fgLum = (s.fg && s.fg.a >= 0.5) ? luminance(s.fg) : null;
      // Case A: Page is genuinely dark (dark surface + light text, or a full-viewport dark <canvas>)
      //         -> declare color-scheme: dark so Chromium's ALGORITHMIC_DARKENING does not double-darken it.
      if (bgLum < 0.22 && ((fgLum !== null && fgLum > 0.55) || s.isCanvasSurface)) {
        ensureColorSchemeDark();
        if (isAmoled) {
          injectStyle('dailies-smart-dark-amoled', 'html, body { background-color: #000000; }');
        }
        return;
      }
      // Case B: Page renders a bright white surface with dark text even though it declared
      //         color-scheme: dark / light dark (common in boilerplate templates) -> strip the
      //         false dark declaration so Chromium's ALGORITHMIC_DARKENING activates on it.
      if (bgLum > 0.72 && fgLum !== null && fgLum < 0.38) {
        var meta = document.querySelector('meta[name="color-scheme"]');
        var metaHasDark = Boolean(meta && String(meta.content || '').toLowerCase().indexOf('dark') >= 0);
        var cssHasDark = s.htmlScheme.indexOf('dark') >= 0;
        if (metaHasDark || cssHasDark) {
          stripFalseDarkColorScheme();
          if (!window.__dailiesDarkHydrationRecheck) {
            window.__dailiesDarkHydrationRecheck = true;
            setTimeout(detectAndNormalizeDarkPage, 2800);
          }
        }
      }
    } catch (e) {}
  }

  document.addEventListener('DOMContentLoaded', function () {
    setTimeout(detectAndNormalizeDarkPage, 180);
  }, { once: true });
  window.addEventListener('load', function () {
    setTimeout(detectAndNormalizeDarkPage, 300);
    setTimeout(detectAndNormalizeDarkPage, 1000);
  }, { once: true });
})();
