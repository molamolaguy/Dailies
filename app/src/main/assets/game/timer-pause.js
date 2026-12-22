// Dailies: Smart Timer Pause (document-start hook).
// In-game timers only advance while the user is actively typing or touching/drawing on the screen,
// freezing ~500ms after input stops.
// Hooks Date.now(), new Date(), and setInterval (>= 100ms) so puzzle countdowns and stopwatches
// (like Krillion's 25s timer) pause cleanly while keeping performance.now(), requestAnimationFrame,
// and setTimeout real-time so animations (sinking effects, map pans, UI transitions) never freeze.
(function () {
  if (window.__dailiesTimerPause) return;
  window.__dailiesTimerPause = true;

  var IDLE_DELAY_MS = 2200;
  var INITIAL_GRACE_MS = 2800;
  var POST_LOAD_GRACE_MS = 600;
  var MAX_INITIAL_GRACE_MS = 6000;
  var MIN_PAUSABLE_INTERVAL_MS = 100;
  var MIN_ONE_SEC_TIMEOUT_MS = 900;
  var MAX_ONE_SEC_TIMEOUT_MS = 1100;
  var POINTER_SAFETY_THROTTLE_MS = 180;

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

  // Record initial page-load midnight floor in BOTH local time and UTC so paused VirtualDate
  // never regresses backwards into yesterday's puzzle date near local or UTC midnight.
  var bootWallNow = RealDateNow();
  var bootMidnightFloorMs = (function (ms) {
    try {
      var localStart = new RealDate(ms);
      localStart.setHours(0, 0, 0, 0);
      var d = new RealDate(ms);
      var utcStart = RealDate.UTC(d.getUTCFullYear(), d.getUTCMonth(), d.getUTCDate());
      return Math.max(localStart.getTime(), utcStart);
    } catch (_) {
      return 0;
    }
  })(bootWallNow);

  var bootReal = realPerfNow();
  var loadCompleteAtReal = document.readyState === 'complete' ? bootReal : null;

  // Clock state: starts active for INITIAL_GRACE_MS (and until readyState === 'complete' + 600ms, capped at 6s)
  // so SPA hydration and load-time polling intervals settle, then pauses until input.
  var isActive = true;
  var totalPausedMs = 0;
  var pausedAtReal = 0;
  var activePointerIds = new Set();
  var pointerSafetyTimerId = null;
  var lastPointerSafetyArmAt = -Infinity;
  var idleTimerId = null;
  var STALE_POINTER_TIMEOUT_MS = 12000;
  var oneSecTimeoutDepth = 0;

  // Virtual timer entries: id -> { fn, args, delay, remaining, handle, scheduledAtReal, cancelled, once, isOneSecTimeout }
  var timers = new Map();
  var nextVirtualId = 900000000;

  function remainingGraceMs() {
    var elapsed = Math.max(0, realPerfNow() - bootReal);
    if (elapsed >= MAX_INITIAL_GRACE_MS) return 0;
    var maxLeft = MAX_INITIAL_GRACE_MS - elapsed;
    if (loadCompleteAtReal === null) {
      if (document.readyState === 'complete') {
        loadCompleteAtReal = realPerfNow();
      } else {
        return maxLeft;
      }
    }
    var targetElapsed = Math.min(
      MAX_INITIAL_GRACE_MS,
      Math.max(INITIAL_GRACE_MS, (loadCompleteAtReal - bootReal) + POST_LOAD_GRACE_MS)
    );
    var left = targetElapsed - elapsed;
    return left > 0 ? left : 0;
  }

  function currentPausedMs() {
    if (isActive) return totalPausedMs;
    return totalPausedMs + Math.max(0, realPerfNow() - pausedAtReal);
  }

  function virtualDateNow() {
    var raw = Math.round(RealDateNow() - currentPausedMs());
    return raw < bootMidnightFloorMs ? bootMidnightFloorMs : raw;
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
      if (entry.once) {
        entry.cancelled = true;
        timers.delete(id);
      } else {
        entry.remaining = entry.delay;
        scheduleEntry(id, entry);
      }
      if (entry.isOneSecTimeout) oneSecTimeoutDepth++;
      try {
        if (typeof entry.fn === 'function') {
          entry.fn.apply(window, entry.args);
        } else if (typeof entry.fn === 'string') {
          (0, eval)(entry.fn);
        }
      } catch (err) {
        realSetTimeout(function () { throw err; }, 0);
      } finally {
        if (entry.isOneSecTimeout) oneSecTimeoutDepth--;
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
    lastPointerSafetyArmAt = -Infinity;
  }

  function armPointerSafetyTimer(throttled) {
    if (activePointerIds.size === 0) {
      clearPointerSafetyTimer();
      return;
    }
    var now = realPerfNow();
    if (throttled && pointerSafetyTimerId !== null && (now - lastPointerSafetyArmAt) < POINTER_SAFETY_THROTTLE_MS) {
      return;
    }
    if (pointerSafetyTimerId !== null) {
      realClearTimeout(pointerSafetyTimerId);
    }
    lastPointerSafetyArmAt = now;
    pointerSafetyTimerId = realSetTimeout(function () {
      pointerSafetyTimerId = null;
      lastPointerSafetyArmAt = -Infinity;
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
    var wait = Math.max(delayMs, remainingGraceMs());
    idleTimerId = realSetTimeout(function () {
      idleTimerId = null;
      if (activePointerIds.size > 0) return;
      var graceLeft = remainingGraceMs();
      if (graceLeft > 0) {
        scheduleIdlePause(graceLeft);
        return;
      }
      pauseClock();
    }, wait);
  }

  function noteActivity(holdOpen, fromMove, fromPeer) {
    resumeClock();
    if (holdOpen) {
      if (idleTimerId !== null) {
        realClearTimeout(idleTimerId);
        idleTimerId = null;
      }
      armPointerSafetyTimer(Boolean(fromMove));
    } else {
      scheduleIdlePause(IDLE_DELAY_MS);
    }
    if (!fromPeer) {
      try {
        if (window.top && window.top !== window && window.top.__dailiesTimerNoteActivity) {
          window.top.__dailiesTimerNoteActivity(holdOpen, fromMove, true);
        }
      } catch (_) {}
      try {
        for (var fi = 0; window.frames && fi < window.frames.length; fi++) {
          var fr = window.frames[fi];
          if (fr && fr !== window && fr.__dailiesTimerNoteActivity) {
            fr.__dailiesTimerNoteActivity(holdOpen, fromMove, true);
          }
        }
      } catch (_) {}
    }
  }
  try {
    Object.defineProperty(window, '__dailiesTimerNoteActivity', { value: noteActivity, configurable: true });
  } catch (_) {
    window.__dailiesTimerNoteActivity = noteActivity;
  }

  function onLoadComplete() {
    if (loadCompleteAtReal !== null) return;
    loadCompleteAtReal = realPerfNow();
    if (isActive && activePointerIds.size === 0) {
      scheduleIdlePause(IDLE_DELAY_MS);
    }
  }

  if (loadCompleteAtReal === null) {
    try {
      document.addEventListener('readystatechange', function () {
        if (document.readyState === 'complete') onLoadComplete();
      }, false);
      window.addEventListener('load', onLoadComplete, { once: true });
    } catch (_) {}
  }

  // Start initial grace timer.
  scheduleIdlePause(INITIAL_GRACE_MS);

  // Listen for real typing, pointer/touch drawing, and keyboard input in capture phase.
  // Use PointerEvent exclusively when supported so detached DOM targets on touchstart never double-increment.
  var onTyping = function () {
    noteActivity(false, false);
  };

  var opts = { capture: true, passive: true };
  try {
    if ('PointerEvent' in window) {
      var pidOf = function (e) { return (e && typeof e.pointerId === 'number') ? e.pointerId : 1; };
      var onPointerDown = function (e) {
        activePointerIds.add(pidOf(e));
        noteActivity(true, false);
      };
      var onPointerMove = function (e) {
        if (activePointerIds.has(pidOf(e)) || activePointerIds.size > 0) noteActivity(true, true);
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
        var isMove = Boolean(e && e.type === 'touchmove');
        activePointerIds.clear();
        var list = e && e.touches;
        if (list && list.length > 0) {
          for (var i = 0; i < list.length; i++) activePointerIds.add(list[i].identifier || i);
          noteActivity(true, isMove);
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

  // Hook setInterval / clearInterval (pauses puzzle clock intervals MIN_PAUSABLE_INTERVAL_MS..2500ms when idle)
  window.setInterval = function (fn, delay) {
    var ms = Number(delay) || 0;
    var args = Array.prototype.slice.call(arguments, 2);
    if (ms < MIN_PAUSABLE_INTERVAL_MS || ms > 2500) {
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
      cancelled: false,
      once: false,
      isOneSecTimeout: false
    };
    timers.set(id, entry);
    if (isActive) scheduleEntry(id, entry);
    return id;
  };

  // Hook recursive ~1s setTimeout(fn, delay) clocks (900..1100ms) when paused while keeping short UI
  // animation timeouts (< 900ms) and one-off post-input animations running in real time.
  window.setTimeout = function (fn, delay) {
    var ms = Number(delay) || 0;
    if (ms < MIN_ONE_SEC_TIMEOUT_MS || ms > MAX_ONE_SEC_TIMEOUT_MS) {
      return realSetTimeout.apply(window, arguments);
    }
    var args = Array.prototype.slice.call(arguments, 2);
    if (oneSecTimeoutDepth > 0) {
      var id = ++nextVirtualId;
      var entry = {
        fn: fn,
        args: args,
        delay: ms,
        remaining: ms,
        handle: null,
        scheduledAtReal: 0,
        cancelled: false,
        once: true,
        isOneSecTimeout: true
      };
      timers.set(id, entry);
      if (isActive) scheduleEntry(id, entry);
      return id;
    }
    return realSetTimeout(function () {
      oneSecTimeoutDepth++;
      try {
        if (typeof fn === 'function') {
          fn.apply(window, args);
        } else if (typeof fn === 'string') {
          (0, eval)(fn);
        }
      } finally {
        oneSecTimeoutDepth--;
      }
    }, ms);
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

  // HTML timers share an ID pool: clearTimeout(intervalId) must also cancel virtual intervals/timeouts.
  window.clearTimeout = function (id) {
    if (cancelVirtualEntry(id)) return;
    realClearTimeout(id);
  };

  // Diagnostic hook for unit/Playwright testing.
  window.__dailiesTimerPauseState = function () {
    return { active: isActive, pausedMs: currentPausedMs(), virtualNow: virtualDateNow() };
  };
})();
