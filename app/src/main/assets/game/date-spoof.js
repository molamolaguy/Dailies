// Game Enhancements: shift the in-app WebView's JavaScript Date clock forward by +1 day
// so daily games that read the device clock load tomorrow's puzzle.
(function () {
  'use strict';
  if (window.__dailiesDateSpoofed) return;
  window.__dailiesDateSpoofed = true;

  var OFFSET_MS = 86400000; // +1 day (24h)
  var OrigDate = window.Date;
  if (typeof OrigDate !== 'function') return;

  function SpoofedDate() {
    var args = arguments;
    if (!(this instanceof SpoofedDate)) {
      return new OrigDate(OrigDate.now() + OFFSET_MS).toString();
    }
    if (args.length === 0) {
      return new OrigDate(OrigDate.now() + OFFSET_MS);
    }
    if (args.length === 1) {
      return new OrigDate(args[0]);
    }
    return new OrigDate(
      args[0],
      args[1],
      args.length > 2 ? args[2] : 1,
      args.length > 3 ? args[3] : 0,
      args.length > 4 ? args[4] : 0,
      args.length > 5 ? args[5] : 0,
      args.length > 6 ? args[6] : 0
    );
  }

  SpoofedDate.prototype = OrigDate.prototype;
  try {
    Object.setPrototypeOf(SpoofedDate, OrigDate);
  } catch (e) {}

  SpoofedDate.now = function () {
    return OrigDate.now() + OFFSET_MS;
  };
  SpoofedDate.parse = OrigDate.parse;
  SpoofedDate.UTC = OrigDate.UTC;

  try {
    Object.defineProperty(window, 'Date', {
      value: SpoofedDate,
      writable: true,
      configurable: true
    });
  } catch (e) {
    window.Date = SpoofedDate;
  }
})();
