// Pull Down to Refresh (1.8.0): at the top of a game page, pull down and let go to reload it.
// Decided on the page itself, so it never fights a game's own drags: it only starts when the page is
// scrolled to the top, the finger isn't on something the game drags (a canvas, a map, a slider,
// anything with touch-action), and the game didn't take the touch (preventDefault).
(function () {
  if (window.top !== window || window.__dailiesPull) return;
  window.__dailiesPull = true;
  var COLOR = '__DAILIES_COLOR__';
  var START = 14, TRIGGER = 136, MAX = 200;
  var host = null, ring = null, arrow = null, pull = null;
  var pointerTaken = false, activePointerId = null;

  function zoomFactor() {
    try {
      var z = parseFloat((document.documentElement && document.documentElement.style && document.documentElement.style.zoom) || window.getComputedStyle(document.documentElement).zoom);
      return z > 0 && isFinite(z) ? z : 1;
    } catch (e) { return 1; }
  }
  function ui() {
    if (host) {
      var z = zoomFactor();
      host.style.zoom = z !== 1 ? String(1 / z) : '';
      return true;
    }
    if (!document.documentElement) return false;
    host = document.createElement('div');
    host.setAttribute('aria-hidden', 'true');
    var z0 = zoomFactor();
    host.style.cssText = 'position:fixed;left:0;right:0;top:0;height:0;z-index:2147483647;pointer-events:none;' + (z0 !== 1 ? 'zoom:' + (1 / z0) + ';' : '');
    var root = host.attachShadow ? host.attachShadow({ mode: 'closed' }) : host;
    root.innerHTML = '<style>.r{position:absolute;left:50%;top:calc(env(safe-area-inset-top, 0px) + 36px);width:40px;height:40px;margin-left:-20px;border-radius:50%;'
      + 'background:#fff;box-shadow:0 2px 10px rgba(0,0,0,.3);display:flex;align-items:center;justify-content:center;'
      + 'transform:translateY(-84px);opacity:0;transition:none}'
      + '.a{width:22px;height:22px;border-radius:50%;border:3px solid ' + COLOR + ';border-top-color:transparent;box-sizing:border-box}'
      + '.r.go .a{border-color:' + COLOR + ';border-top-color:transparent}'
      + '.r.spin .a{animation:s .8s linear infinite}@keyframes s{to{transform:rotate(360deg)}}</style>'
      + '<div class="r"><div class="a"></div></div>';
    ring = root.querySelector('.r');
    arrow = root.querySelector('.a');
    document.documentElement.appendChild(host);
    return true;
  }
  function atTop() {
    var se = document.scrollingElement || document.documentElement;
    return (window.scrollY || 0) <= 0 && (!se || se.scrollTop <= 0);
  }
  function overscrollDisabled(cs) {
    if (!cs) return false;
    var oby = String(cs.overscrollBehaviorY || '').toLowerCase();
    if (oby === 'none' || oby === 'contain') return true;
    var ob = String(cs.overscrollBehavior || '').toLowerCase();
    if (!ob) return false;
    var parts = ob.trim().split(/\s+/);
    var yVal = parts.length > 1 ? parts[1] : parts[0];
    return yVal === 'none' || yVal === 'contain';
  }
  function viewportBlocked() {
    var html = document.documentElement;
    var body = document.body;
    if (!html) return false;
    var htmlCs = window.getComputedStyle(html);
    var bodyCs = body ? window.getComputedStyle(body) : null;
    if (overscrollDisabled(htmlCs) || overscrollDisabled(bodyCs)) return true;
    var htmlOverflowY = htmlCs.overflowY;
    var bodyOverflowY = bodyCs ? bodyCs.overflowY : '';
    if (bodyOverflowY === 'hidden' || htmlOverflowY === 'hidden' || bodyOverflowY === 'clip' || htmlOverflowY === 'clip') {
      var se = document.scrollingElement || html;
      var docScrollHeight = se ? se.scrollHeight : html.scrollHeight;
      var winInnerHeight = Math.max(window.innerHeight || 0, se ? se.clientHeight : 0);
      if (docScrollHeight <= winInnerHeight + 2) return true;
    }
    return false;
  }
  function blocked(el) {
    if (viewportBlocked()) return true;
    for (var n = el; n && n !== document.documentElement;) {
      if (n.nodeType === 1) {
        var tag = n.tagName;
        if (tag === 'DAILIES-SELECT-MENU' || (tag === 'DIALOG' && n.hasAttribute('open'))
          || n.getAttribute('role') === 'dialog' || n.getAttribute('aria-modal') === 'true') return true;
        if (tag === 'CANVAS' || tag === 'SVG' || tag === 'svg' || tag === 'INPUT' || tag === 'TEXTAREA' || tag === 'SELECT'
          || tag === 'VIDEO' || tag === 'IFRAME' || n.isContentEditable || n.getAttribute('draggable') === 'true') return true;
        var cs = window.getComputedStyle(n);
        if (overscrollDisabled(cs)) return true;
        if (cs.touchAction && cs.touchAction !== 'auto' && cs.touchAction !== 'manipulation' && cs.touchAction.indexOf('pan-y') < 0) return true;
        // Inside a scrollable overlay/list (even at scrollTop === 0 when fixed/sticky) or a scrolled list.
        if ((cs.overflowY === 'auto' || cs.overflowY === 'scroll') && n.scrollHeight > n.clientHeight + 1
          && (n.scrollTop > 0 || cs.position === 'fixed' || cs.position === 'sticky' || cs.position === 'absolute')) return true;
      }
      n = n.parentElement || (n.parentNode && n.parentNode.host) || (n.getRootNode && n.getRootNode().host) || null;
    }
    return false;
  }
  function dampPull(raw) {
    if (raw <= 0) return 0;
    return raw / (1 + raw / 900);
  }
  function show(d) {
    if (!ui()) return;
    var p = Math.min(1, d / TRIGGER);
    var lift = MAX * (1 - Math.exp(-d / 160));
    ring.className = 'r' + (d >= TRIGGER ? ' go' : '');
    ring.style.transition = 'none';
    ring.style.opacity = String(Math.min(1, p * 1.4));
    ring.style.transform = 'translateY(' + (lift * 0.65 - 76) + 'px)';
    arrow.style.transform = 'rotate(' + Math.round(p * 300) + 'deg)';
    arrow.style.opacity = String(0.4 + p * 0.6);
  }
  function hide() {
    if (!ring) return;
    ring.style.transition = 'transform .2s ease-in, opacity .2s';
    ring.style.transform = 'translateY(-48px)';
    ring.style.opacity = '0';
  }
  function hasCaptureOnPath(e) {
    if (!e || e.pointerId == null) return false;
    var path = e.composedPath ? e.composedPath() : null;
    if (path) {
      for (var i = 0; i < path.length; i++) {
        var n = path[i];
        if (n && typeof n.hasPointerCapture === 'function') {
          try { if (n.hasPointerCapture(e.pointerId)) return true; } catch (_) {}
        }
      }
      return false;
    }
    for (var cur = e.target; cur; cur = cur.parentElement) {
      if (typeof cur.hasPointerCapture === 'function') {
        try { if (cur.hasPointerCapture(e.pointerId)) return true; } catch (_) {}
      }
    }
    return false;
  }
  window.addEventListener('pointerdown', function (e) {
    if (e.pointerType && e.pointerType !== 'touch') return;
    if (e.isPrimary === false) {
      pointerTaken = true;
      if (pull) { pull = null; hide(); }
      return;
    }
    activePointerId = e.pointerId;
    pointerTaken = Boolean(e.defaultPrevented || hasCaptureOnPath(e));
  }, { passive: true });
  window.addEventListener('gotpointercapture', function (e) {
    if (e.pointerType && e.pointerType !== 'touch') return;
    if (activePointerId === null || e.pointerId === activePointerId) {
      pointerTaken = true;
      if (pull) { pull = null; hide(); }
    }
  }, { capture: true, passive: true });
  window.addEventListener('pointermove', function (e) {
    if (e.pointerType && e.pointerType !== 'touch') return;
    if (e.defaultPrevented || hasCaptureOnPath(e)) {
      pointerTaken = true;
      if (pull) { pull = null; hide(); }
    }
  }, { passive: true });
  window.addEventListener('touchstart', function (e) {
    pull = null;
    var target = (e.composedPath && e.composedPath()[0]) || e.target;
    if (pointerTaken || e.defaultPrevented || !e.touches || e.touches.length !== 1 || !atTop() || blocked(target)) return;
    pull = { x: e.touches[0].clientX, y: e.touches[0].clientY, d: 0, on: false };
  }, { passive: true });
  // Bubble phase on window: runs after the game's own handlers, so a drag it handles is seen as taken.
  window.addEventListener('touchmove', function (e) {
    if (!pull) return;
    if (pointerTaken || e.defaultPrevented || !e.touches || e.touches.length !== 1 || !atTop()) { pull = null; hide(); return; }
    var dx = e.touches[0].clientX - pull.x, dy = e.touches[0].clientY - pull.y;
    if (!pull.on) {
      if (dy < -4 || (Math.hypot(dx, dy) >= 8 && Math.abs(dx) > Math.abs(dy))) { pull = null; return; }
      if (dy < START) return;
      pull.on = true;
    }
    pull.d = dampPull(Math.max(0, dy - START));
    show(pull.d);
  }, { passive: true });
  function end() {
    pointerTaken = false;
    activePointerId = null;
    if (!pull) return;
    var go = pull.on && pull.d >= TRIGGER;
    pull = null;
    if (!go) { hide(); return; }
    ring.className = 'r go spin';
    ring.style.transition = 'transform .2s ease-out';
    ring.style.transform = 'translateY(24px)';
    try { navigator.vibrate && navigator.vibrate(10); } catch (e) {}
    setTimeout(function () { location.reload(); }, 120);
  }
  window.addEventListener('touchend', end, { passive: true });
  window.addEventListener('touchcancel', function () { pointerTaken = false; activePointerId = null; pull = null; hide(); }, { passive: true });
})();
