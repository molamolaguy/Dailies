// Dailies: Smart Timer Pause (document-start hook).
// In-game timers only advance while the user is actively typing or touching/drawing on the screen,
// freezing ~500ms after input stops.
// Hooks Date.now(), new Date(), and setInterval (>= 100ms) so puzzle countdowns and stopwatches
// (like Krillion's 25s timer) pause cleanly while keeping performance.now(), requestAnimationFrame,
// and setTimeout real-time so animations (sinking effects, map pans, UI transitions) never freeze.
(function () {
  if (window.__dailiesTimerPause) return;
  window.__dailiesTimerPause = true;

  var IDLE_DELAY_MS = 500;
  var INITIAL_GRACE_MS = 750;
  var MIN_PAUSABLE_INTERVAL_MS = 100;

  var realSetTimeout = window.setTimeout.bind(window);
  var realClearTimeout = window.clearTimeout.bind(window);
  var realSetInterval = window.setInterval.bind(window);
  var realClearInterval = window.clearInterval.bind(window);
  var realPerf = window.performance;
  var realPerfNow = realPerf && typeof realPerf.now === 'function'
    ? realPerf.now.bind(realPerf)
    : function () { return RealDateNow(); };

  var RealDate = window.Date;
  var RealDateNow = typeof RealDate.now === 'function'
    ? RealDate.now.bind(RealDate)
    : function () { return new RealDate().getTime(); };

  // Clock state: starts active for INITIAL_GRACE_MS so SPA hydration settles, then pauses until input.
  var isActive = true;
  var totalPausedMs = 0;
  var pausedAtReal = 0;
  var activePointerIds = new Set();
  var pointerSafetyTimerId = null;
  var idleTimerId = null;
  var STALE_POINTER_TIMEOUT_MS = 12000;

  // Virtual interval entries: id -> { fn, args, delay, remaining, handle, scheduledAtReal, cancelled }
  var timers = new Map();
  var nextVirtualId = 900000000;

  function currentPausedMs() {
    if (isActive) return totalPausedMs;
    return totalPausedMs + Math.max(0, realPerfNow() - pausedAtReal);
  }

  function virtualDateNow() {
    return Math.round(RealDateNow() - currentPausedMs());
  }

  function scheduleEntry(id, entry) {
    if (entry.cancelled || !isActive) return;
    entry.scheduledAtReal = realPerfNow();
    var wait = Math.max(0, entry.remaining);
    entry.handle = realSetTimeout(function () {
      entry.handle = null;
      if (entry.cancelled) return;
      if (!isActive) {
        // Paused right as it fired; defer until active again.
        entry.remaining = 0;
        return;
      }
      entry.remaining = entry.delay;
      scheduleEntry(id, entry);
      try {
        if (typeof entry.fn === 'function') {
          entry.fn.apply(window, entry.args);
        } else if (typeof entry.fn === 'string') {
          (0, eval)(entry.fn);
        }
      } catch (err) {
        realSetTimeout(function () { throw err; }, 0);
      }
    }, wait);
  }

  function pauseClock() {
    if (!isActive) return;
    isActive = false;
    pausedAtReal = realPerfNow();
    timers.forEach(function (entry) {
      if (entry.cancelled) return;
      if (entry.handle !== null) {
        realClearTimeout(entry.handle);
        entry.handle = null;
        var elapsed = Math.max(0, pausedAtReal - entry.scheduledAtReal);
        entry.remaining = Math.max(0, entry.remaining - elapsed);
      }
    });
  }

  function resumeClock() {
    if (isActive) return;
    var now = realPerfNow();
    totalPausedMs += Math.max(0, now - pausedAtReal);
    isActive = true;
    timers.forEach(function (entry, id) {
      if (!entry.cancelled && entry.handle === null) {
        scheduleEntry(id, entry);
      }
    });
  }

  function clearPointerSafetyTimer() {
    if (pointerSafetyTimerId !== null) {
      realClearTimeout(pointerSafetyTimerId);
      pointerSafetyTimerId = null;
    }
  }

  function armPointerSafetyTimer() {
    clearPointerSafetyTimer();
    if (activePointerIds.size === 0) return;
    pointerSafetyTimerId = realSetTimeout(function () {
      pointerSafetyTimerId = null;
      activePointerIds.clear();
      scheduleIdlePause(IDLE_DELAY_MS);
    }, STALE_POINTER_TIMEOUT_MS);
  }

  function scheduleIdlePause(delayMs) {
    if (idleTimerId !== null) {
      realClearTimeout(idleTimerId);
      idleTimerId = null;
    }
    if (activePointerIds.size > 0) return;
    idleTimerId = realSetTimeout(function () {
      idleTimerId = null;
      if (activePointerIds.size === 0) pauseClock();
    }, delayMs);
  }

  function noteActivity(holdOpen) {
    resumeClock();
    if (holdOpen) {
      if (idleTimerId !== null) {
        realClearTimeout(idleTimerId);
        idleTimerId = null;
      }
      armPointerSafetyTimer();
    } else {
      scheduleIdlePause(IDLE_DELAY_MS);
    }
  }

  // Start initial grace timer.
  scheduleIdlePause(INITIAL_GRACE_MS);

  // Listen for real typing, pointer/touch drawing, and keyboard input in capture phase.
  // Use PointerEvent exclusively when supported so detached DOM targets on touchstart never double-increment.
  var onTyping = function () {
    noteActivity(false);
  };

  var opts = { capture: true, passive: true };
  try {
    if ('PointerEvent' in window) {
      var pidOf = function (e) { return (e && typeof e.pointerId === 'number') ? e.pointerId : 1; };
      var onPointerDown = function (e) {
        activePointerIds.add(pidOf(e));
        noteActivity(true);
      };
      var onPointerMove = function (e) {
        if (activePointerIds.has(pidOf(e)) || activePointerIds.size > 0) noteActivity(true);
      };
      var onPointerUp = function (e) {
        activePointerIds.delete(pidOf(e));
        if (activePointerIds.size === 0) {
          clearPointerSafetyTimer();
          scheduleIdlePause(IDLE_DELAY_MS);
        }
      };
      window.addEventListener('pointerdown', onPointerDown, opts);
      window.addEventListener('pointermove', onPointerMove, opts);
      window.addEventListener('pointerup', onPointerUp, opts);
      window.addEventListener('pointercancel', onPointerUp, opts);
    } else {
      var syncTouches = function (e) {
        activePointerIds.clear();
        var list = e && e.touches;
        if (list && list.length > 0) {
          for (var i = 0; i < list.length; i++) activePointerIds.add(list[i].identifier || i);
          noteActivity(true);
        } else {
          clearPointerSafetyTimer();
          scheduleIdlePause(IDLE_DELAY_MS);
        }
      };
      window.addEventListener('touchstart', syncTouches, opts);
      window.addEventListener('touchmove', syncTouches, opts);
      window.addEventListener('touchend', syncTouches, opts);
      window.addEventListener('touchcancel', syncTouches, opts);
    }
    window.addEventListener('keydown', onTyping, opts);
    window.addEventListener('beforeinput', onTyping, opts);
    window.addEventListener('input', onTyping, opts);
    window.addEventListener('compositionstart', onTyping, opts);
    window.addEventListener('compositionupdate', onTyping, opts);
    window.addEventListener('compositionend', onTyping, opts);
    window.addEventListener('blur', function (e) {
      if (e && e.target !== window) return;
      activePointerIds.clear();
      clearPointerSafetyTimer();
      pauseClock();
    }, false);
    document.addEventListener('visibilitychange', function () {
      if (document.hidden) {
        activePointerIds.clear();
        clearPointerSafetyTimer();
        pauseClock();
      }
    }, false);
  } catch (_) {}

  // Hook Date.now() and Date constructor (preserving prototype, static methods, and instanceof Date)
  try {
    function VirtualDate() {
      var n = arguments.length;
      if (!(this instanceof VirtualDate)) {
        return new RealDate(virtualDateNow()).toString();
      }
      if (n === 0) return new RealDate(virtualDateNow());
      if (n === 1) return new RealDate(arguments[0]);
      if (n === 2) return new RealDate(arguments[0], arguments[1]);
      if (n === 3) return new RealDate(arguments[0], arguments[1], arguments[2]);
      if (n === 4) return new RealDate(arguments[0], arguments[1], arguments[2], arguments[3]);
      if (n === 5) return new RealDate(arguments[0], arguments[1], arguments[2], arguments[3], arguments[4]);
      if (n === 6) return new RealDate(arguments[0], arguments[1], arguments[2], arguments[3], arguments[4], arguments[5]);
      return new RealDate(arguments[0], arguments[1], arguments[2], arguments[3], arguments[4], arguments[5], arguments[6]);
    }
    VirtualDate.prototype = RealDate.prototype;
    VirtualDate.UTC = RealDate.UTC;
    VirtualDate.parse = RealDate.parse;
    VirtualDate.now = function now() { return virtualDateNow(); };
    Object.setPrototypeOf(VirtualDate, RealDate);
    window.Date = VirtualDate;
  } catch (_) {}

  // Hook setInterval / clearInterval (pauses puzzle clock intervals >= MIN_PAUSABLE_INTERVAL_MS when idle)
  window.setInterval = function (fn, delay) {
    var ms = Number(delay) || 0;
    var args = Array.prototype.slice.call(arguments, 2);
    if (ms < MIN_PAUSABLE_INTERVAL_MS) {
      return realSetInterval.apply(window, arguments);
    }
    var id = ++nextVirtualId;
    var entry = {
      fn: fn,
      args: args,
      delay: ms,
      remaining: ms,
      handle: null,
      scheduledAtReal: 0,
      cancelled: false
    };
    timers.set(id, entry);
    if (isActive) scheduleEntry(id, entry);
    return id;
  };

  function cancelVirtualEntry(id) {
    var entry = timers.get(id);
    if (!entry) return false;
    entry.cancelled = true;
    if (entry.handle !== null) realClearTimeout(entry.handle);
    timers.delete(id);
    return true;
  }

  window.clearInterval = function (id) {
    if (cancelVirtualEntry(id)) return;
    realClearInterval(id);
  };

  // HTML timers share an ID pool: clearTimeout(intervalId) must also cancel virtual intervals.
  window.clearTimeout = function (id) {
    if (cancelVirtualEntry(id)) return;
    realClearTimeout(id);
  };

  // Diagnostic hook for unit/Playwright testing.
  window.__dailiesTimerPauseState = function () {
    return { active: isActive, pausedMs: currentPausedMs(), virtualNow: virtualDateNow() };
  };
})();
