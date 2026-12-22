/*
 * Dailies — blob: download support, injected into every frame at document start (GameActivity).
 *
 * A "save image" button usually does `a.href = URL.createObjectURL(blob); a.click();
 * URL.revokeObjectURL(a.href)`. By the time Android reports the download the URL is already revoked,
 * and only the frame that made it could read it anyway. So this keeps each Blob for a minute after
 * its URL is revoked, says "hi" to the app (`DailesDownload` channel) the first time the frame makes
 * a blob: URL, and answers the app's {t:'get', url, token} with the Blob's bytes. The page's own
 * calls behave exactly as before.
 */
(function () {
  'use strict';
  if (window.__dailesDownloadHook) return;
  try { Object.defineProperty(window, '__dailesDownloadHook', { value: true }); } catch (e) { window.__dailesDownloadHook = true; }
  var channel = window.DailesDownload;
  var U = window.URL;
  if (!channel || typeof channel.postMessage !== 'function' || !U || typeof U.createObjectURL !== 'function' ||
      typeof Map !== 'function' || typeof Blob !== 'function') return;

  var KEEP_AFTER_REVOKE_MS = 15000;
  var MAX_BLOBS = 12;
  var MAX_BLOB_BYTES = 25 * 1024 * 1024;
  var MAX_BLOB_TTL_MS = 300000;
  var blobs = new Map();
  var oversizedUrls = typeof Set === 'function' ? new Set() : null;
  var greeted = false;
  var origCreate = U.createObjectURL;
  var origRevoke = U.revokeObjectURL;

  function post(obj) { try { channel.postMessage(JSON.stringify(obj)); } catch (e) {} }

  function isBlobLike(obj) {
    return obj && (obj instanceof Blob || Object.prototype.toString.call(obj) === '[object Blob]' ||
      (typeof obj.size === 'number' && typeof obj.slice === 'function' && typeof obj.arrayBuffer === 'function'));
  }

  function deleteBlob(url) {
    var entry = blobs.get(url);
    if (!entry) return;
    if (entry.timer) clearTimeout(entry.timer);
    blobs.delete(url);
  }

  function scheduleEvict(url, ms) {
    var entry = blobs.get(url);
    if (!entry) return;
    if (entry.timer) clearTimeout(entry.timer);
    entry.timer = setTimeout(function () { deleteBlob(url); }, ms);
  }

  U.createObjectURL = function createObjectURL(obj) {
    var url = origCreate.apply(this, arguments);
    try {
      if (isBlobLike(obj) && typeof url === 'string') {
        if (!greeted) { greeted = true; post({ t: 'hi' }); }
        if (typeof obj.size === 'number' && obj.size > MAX_BLOB_BYTES) {
          if (oversizedUrls) {
            if (oversizedUrls.size >= 32) oversizedUrls.delete(oversizedUrls.values().next().value);
            oversizedUrls.add(url.split('#')[0]);
          }
          return url;
        }
        if (blobs.has(url)) deleteBlob(url);
        while (blobs.size >= MAX_BLOBS) {
          var oldest = blobs.keys().next().value;
          if (oldest === undefined) break;
          deleteBlob(oldest);
        }
        blobs.set(url, { blob: obj, timer: null });
        scheduleEvict(url, MAX_BLOB_TTL_MS);
      }
    } catch (e) {}
    return url;
  };
  if (typeof origRevoke === 'function') {
    U.revokeObjectURL = function revokeObjectURL(url) {
      var r = origRevoke.apply(this, arguments);
      try {
        var key = typeof url === 'string' ? url.split('#')[0] : url;
        if (blobs.has(key)) scheduleEvict(key, KEEP_AFTER_REVOKE_MS);
        if (oversizedUrls && oversizedUrls.has(key)) setTimeout(function () { oversizedUrls.delete(key); }, KEEP_AFTER_REVOKE_MS);
      } catch (e) {}
      return r;
    };
  }

  channel.onmessage = function (ev) {
    var m;
    try { m = JSON.parse(ev.data); } catch (e) { return; }
    if (!m || m.t !== 'get' || typeof m.url !== 'string' || typeof m.token !== 'string') return;
    var cleanUrl = m.url.split('#')[0];
    if (oversizedUrls && (oversizedUrls.has(m.url) || oversizedUrls.has(cleanUrl))) {
      post({ token: m.token, error: 'size' });
      return;
    }
    var entry = blobs.get(m.url) || blobs.get(cleanUrl);
    var blob = entry && entry.blob;
    var found;
    if (blob) found = Promise.resolve(blob);
    else if (m.url.indexOf('blob:' + location.origin + '/') === 0) found = fetch(m.url).then(function (r) { return r.blob(); });
    else return; // another frame's blob
    found.then(function (b) {
      if (typeof m.max === 'number' && b.size > m.max) { post({ token: m.token, error: 'size' }); return; }
      var fr = new FileReader();
      fr.onload = function () {
        if (typeof fr.result === 'string') post({ token: m.token, type: b.type, data: fr.result });
        else post({ token: m.token, error: 'read' });
      };
      fr.onerror = function () { post({ token: m.token, error: 'read' }); };
      fr.onabort = function () { post({ token: m.token, error: 'read' }); };
      fr.readAsDataURL(b);
    }, function () {
      if (blob || window.top === window) post({ token: m.token, error: 'fetch' });
    });
  };
})();
