// Dailies: Smart Timer Pause (document-start hook).
// In-game timers only advance while the user is actively typing or touching/drawing on the screen,
// freezing ~500ms after input stops. Composes cleanly with date-spoof.js (runs after it).
// Covers Date.now(), new Date(), performance.now(), requestAnimationFrame timestamps,
// setInterval (>= 50ms), and setTimeout (>= 250ms) so countdowns like Krillion's 25s timer
// pause cleanly without ever blocking typing, button clicks, or React UI transitions.
(function () {
  if (window.__dailiesTimerPause) return;
  window.__dailiesTimerPause = true;

  var IDLE_DELAY_MS = 500;
  var INITIAL_GRACE_MS = 750;
  var MIN_PAUSABLE_TIMEOUT_MS = 250;
  var MIN_PAUSABLE_INTERVAL_MS = 50;

  var realSetTimeout = window.setTimeout.bind(window);
  var realClearTimeout = window.clearTimeout.bind(window);
  var realSetInterval = window.setInterval.bind(window);
  var realClearInterval = window.clearInterval.bind(window);
  var realRaf = typeof window.requestAnimationFrame === 'function'
    ? window.requestAnimationFrame.bind(window)
    : null;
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
  var activePointers = 0;
  var idleTimerId = null;

  // Virtual timer entries: id -> { fn, args, delay, remaining, repeat, handle, scheduledAtReal, cancelled }
  var timers = new Map();
  var nextVirtualId = 900000000;

  function currentPausedMs() {
    if (isActive) return totalPausedMs;
    return totalPausedMs + Math.max(0, realPerfNow() - pausedAtReal);
  }

  function virtualPerfNow() {
    return Math.max(0, realPerfNow() - currentPausedMs());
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
      if (entry.repeat) {
        entry.remaining = entry.delay;
        scheduleEntry(id, entry);
      } else {
        timers.delete(id);
      }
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

  function scheduleIdlePause(delayMs) {
    if (idleTimerId !== null) {
      realClearTimeout(idleTimerId);
      idleTimerId = null;
    }
    if (activePointers > 0) return;
    idleTimerId = realSetTimeout(function () {
      idleTimerId = null;
      if (activePointers <= 0) pauseClock();
    }, delayMs);
  }

  function noteActivity(holdOpen) {
    resumeClock();
    if (holdOpen) {
      if (idleTimerId !== null) {
        realClearTimeout(idleTimerId);
        idleTimerId = null;
      }
    } else {
      scheduleIdlePause(IDLE_DELAY_MS);
    }
  }

  // Start initial grace timer.
  scheduleIdlePause(INITIAL_GRACE_MS);

  // Listen for real typing, pointer/touch drawing, and keyboard input in capture phase.
  var onPointerDown = function () {
    activePointers = Math.min(10, activePointers + 1);
    noteActivity(true);
  };
  var onPointerMove = function () {
    if (activePointers > 0) noteActivity(true);
  };
  var onPointerUp = function () {
    activePointers = Math.max(0, activePointers - 1);
    if (activePointers === 0) scheduleIdlePause(IDLE_DELAY_MS);
  };
  var onTyping = function () {
    noteActivity(false);
  };

  var opts = { capture: true, passive: true };
  try {
    window.addEventListener('pointerdown', onPointerDown, opts);
    window.addEventListener('pointermove', onPointerMove, opts);
    window.addEventListener('pointerup', onPointerUp, opts);
    window.addEventListener('pointercancel', onPointerUp, opts);
    window.addEventListener('touchstart', onPointerDown, opts);
    window.addEventListener('touchmove', onPointerMove, opts);
    window.addEventListener('touchend', onPointerUp, opts);
    window.addEventListener('touchcancel', onPointerUp, opts);
    window.addEventListener('keydown', onTyping, opts);
    window.addEventListener('beforeinput', onTyping, opts);
    window.addEventListener('input', onTyping, opts);
    window.addEventListener('compositionstart', onTyping, opts);
    window.addEventListener('compositionupdate', onTyping, opts);
    window.addEventListener('compositionend', onTyping, opts);
    window.addEventListener('blur', function (e) {
      if (e && e.target !== window) return;
      activePointers = 0;
      pauseClock();
    }, false);
    document.addEventListener('visibilitychange', function () {
      if (document.hidden) {
        activePointers = 0;
        pauseClock();
      }
    }, false);
  } catch (_) {}

  // Hook performance.now()
  try {
    if (realPerf) {
      Object.defineProperty(realPerf, 'now', {
        configurable: true,
        writable: true,
        value: function now() { return virtualPerfNow(); }
      });
    }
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

  // Hook requestAnimationFrame to deliver virtual timestamps while keeping rendering at 120fps.
  if (realRaf) {
    try {
      window.requestAnimationFrame = function (cb) {
        if (typeof cb !== 'function') return realRaf(cb);
        return realRaf(function () {
          return cb(virtualPerfNow());
        });
      };
    } catch (_) {}
  }

  // Hook setInterval / clearInterval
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
      repeat: true,
      handle: null,
      scheduledAtReal: 0,
      cancelled: false
    };
    timers.set(id, entry);
    if (isActive) scheduleEntry(id, entry);
    return id;
  };

  window.clearInterval = function (id) {
    var entry = timers.get(id);
    if (entry) {
      entry.cancelled = true;
      if (entry.handle !== null) realClearTimeout(entry.handle);
      timers.delete(id);
      return;
    }
    realClearInterval(id);
  };

  // Hook setTimeout / clearTimeout (only timers >= MIN_PAUSABLE_TIMEOUT_MS pause when idle)
  window.setTimeout = function (fn, delay) {
    var ms = Number(delay) || 0;
    var args = Array.prototype.slice.call(arguments, 2);
    if (ms < MIN_PAUSABLE_TIMEOUT_MS) {
      return realSetTimeout.apply(window, arguments);
    }
    var id = ++nextVirtualId;
    var entry = {
      fn: fn,
      args: args,
      delay: ms,
      remaining: ms,
      repeat: false,
      handle: null,
      scheduledAtReal: 0,
      cancelled: false
    };
    timers.set(id, entry);
    if (isActive) scheduleEntry(id, entry);
    return id;
  };

  window.clearTimeout = function (id) {
    var entry = timers.get(id);
    if (entry) {
      entry.cancelled = true;
      if (entry.handle !== null) realClearTimeout(entry.handle);
      timers.delete(id);
      return;
    }
    realClearTimeout(id);
  };

  // Diagnostic hook for unit/Playwright testing.
  window.__dailiesTimerPauseState = function () {
    return { active: isActive, pausedMs: currentPausedMs(), virtualNow: virtualPerfNow() };
  };
})();
