// Dailies: Mute Game Audio (document-start hook).
// Silences HTMLMediaElement (<audio>/<video>), Web Audio API (AudioContext), and SpeechSynthesis
// while keeping audio clocks advancing normally so games synced to audio time never stall.
(function () {
  if (window.__dailiesMuteAudio) return;
  window.__dailiesMuteAudio = true;

  // 1. Silence HTMLMediaElement (<audio> and <video>)
  try {
    var proto = window.HTMLMediaElement && window.HTMLMediaElement.prototype;
    if (proto) {
      var origDefaultMutedDesc = Object.getOwnPropertyDescriptor(proto, 'defaultMuted');
      var origPlay = proto.play;
      var virtualMutedMap = typeof WeakMap === 'function' ? new WeakMap() : null;
      var virtualVolMap = typeof WeakMap === 'function' ? new WeakMap() : null;

      var forceMuteEl = function (el) {
        try {
          if (origDefaultMutedDesc && origDefaultMutedDesc.set) origDefaultMutedDesc.set.call(el, true);
        } catch (_) {}
        try {
          if (origMutedDesc && origMutedDesc.set) origMutedDesc.set.call(el, true);
          else el.muted = true;
        } catch (_) {}
        try {
          if (origVolDesc && origVolDesc.set) origVolDesc.set.call(el, 0);
          else el.volume = 0;
        } catch (_) {}
      };

      if (origMutedDesc && origMutedDesc.configurable) {
        Object.defineProperty(proto, 'muted', {
          configurable: true,
          enumerable: true,
          get: function () { return virtualMutedMap && virtualMutedMap.has(this) ? virtualMutedMap.get(this) : false; },
          set: function (v) {
            if (virtualMutedMap) virtualMutedMap.set(this, Boolean(v));
            try { if (origMutedDesc.set) origMutedDesc.set.call(this, true); } catch (_) {}
          }
        });
      }
      if (origVolDesc && origVolDesc.configurable) {
        Object.defineProperty(proto, 'volume', {
          configurable: true,
          enumerable: true,
          get: function () { return virtualVolMap && virtualVolMap.has(this) ? virtualVolMap.get(this) : 1; },
          set: function (v) {
            var num = Number(v);
            if (virtualVolMap && isFinite(num)) virtualVolMap.set(this, Math.max(0, Math.min(1, num)));
            try { if (origVolDesc.set) origVolDesc.set.call(this, 0); } catch (_) {}
          }
        });
      }
      if (typeof origPlay === 'function') {
        proto.play = function () {
          forceMuteEl(this);
          return origPlay.apply(this, arguments);
        };
      }

      if (typeof Document !== 'undefined' && Document.prototype && typeof Document.prototype.createElement === 'function') {
        var origCreateElement = Document.prototype.createElement;
        Document.prototype.createElement = function (tagName) {
          var el = origCreateElement.apply(this, arguments);
          try {
            var t = String(tagName || '').toLowerCase();
            if (t === 'audio' || t === 'video') forceMuteEl(el);
          } catch (_) {}
          return el;
        };
      }

      if (typeof window.Audio === 'function') {
        var OrigAudio = window.Audio;
        var MutedAudio = function (src) {
          var el = arguments.length === 0 ? new OrigAudio() : new OrigAudio(src);
          forceMuteEl(el);
          return el;
        };
        MutedAudio.prototype = OrigAudio.prototype;
        try { Object.setPrototypeOf(MutedAudio, OrigAudio); } catch (_) {}
        window.Audio = MutedAudio;
      }

      var onMediaEvent = function (e) {
        var t = e && e.target;
        if (t && (t.tagName === 'AUDIO' || t.tagName === 'VIDEO' || (window.HTMLMediaElement && t instanceof window.HTMLMediaElement))) {
          forceMuteEl(t);
        }
      };
      window.addEventListener('play', onMediaEvent, true);
      window.addEventListener('playing', onMediaEvent, true);
      window.addEventListener('volumechange', onMediaEvent, true);

      var muteExisting = function (root) {
        if (!root || !root.querySelectorAll) return;
        var els = root.querySelectorAll('audio, video');
        for (var i = 0; i < els.length; i++) forceMuteEl(els[i]);
      };

      muteExisting(document);
      if (typeof MutationObserver === 'function') {
        var mediaObs = new MutationObserver(function (mutations) {
          for (var i = 0; i < mutations.length; i++) {
            var added = mutations[i].addedNodes;
            for (var j = 0; added && j < added.length; j++) {
              var n = added[j];
              if (!n || n.nodeType !== 1) continue;
              if (n.tagName === 'AUDIO' || n.tagName === 'VIDEO') forceMuteEl(n);
              else if (n.querySelectorAll) muteExisting(n);
            }
          }
        });
        mediaObs.observe(document.documentElement || document, { childList: true, subtree: true });
      }
      if (document.readyState === 'loading') {
        document.addEventListener('DOMContentLoaded', function () {
          muteExisting(document);
        }, { once: true });
      }
    }
  } catch (_) {}

  // 2. Silence live Web Audio API contexts by routing connections to destination through a 0-gain sink,
  // preserving OfflineAudioContext buffer synthesis and AudioNode.disconnect(ctx.destination) semantics.
  try {
    var AudioNodeProto = window.AudioNode && window.AudioNode.prototype;
    if (AudioNodeProto && typeof AudioNodeProto.connect === 'function') {
      var origConnect = AudioNodeProto.connect;
      var origDisconnect = AudioNodeProto.disconnect;
      var sinkMap = new WeakMap();
      var isOfflineCtx = function (ctx) {
        return Boolean(window.OfflineAudioContext && ctx instanceof window.OfflineAudioContext);
      };
      var getSilentSink = function (ctx) {
        if (!ctx || isOfflineCtx(ctx) || typeof ctx.createGain !== 'function') return null;
        var sink = sinkMap.get(ctx);
        if (!sink) {
          sink = ctx.createGain();
          try { sink.gain.value = 0; } catch (_) {}
          try { origConnect.call(sink, ctx.destination); } catch (_) {}
          sinkMap.set(ctx, sink);
        }
        return sink;
      };
      AudioNodeProto.connect = function (dest) {
        try {
          if (dest && this.context && dest === this.context.destination && !isOfflineCtx(this.context)) {
            var sink = getSilentSink(this.context);
            if (sink && this !== sink) {
              var args = Array.prototype.slice.call(arguments);
              args[0] = sink;
              origConnect.apply(this, args);
              return dest;
            }
          }
        } catch (_) {}
        return origConnect.apply(this, arguments);
      };
      if (typeof origDisconnect === 'function') {
        AudioNodeProto.disconnect = function (dest) {
          try {
            if (dest && this.context && dest === this.context.destination && sinkMap.has(this.context)) {
              var sink = sinkMap.get(this.context);
              if (sink && this !== sink) {
                var args = Array.prototype.slice.call(arguments);
                args[0] = sink;
                return origDisconnect.apply(this, args);
              }
            }
          } catch (_) {}
          return origDisconnect.apply(this, arguments);
        };
      }
    }
  } catch (_) {}

  // 3. Silence Web Speech API without hanging games that await utterance start/end callbacks.
  try {
    if (window.speechSynthesis && typeof window.speechSynthesis.speak === 'function') {
      var speechTimers = [];
      var makeSpeechEvent = function (type, utterance, elapsed) {
        var ev = null;
        try {
          if (typeof SpeechSynthesisEvent === 'function') {
            ev = new SpeechSynthesisEvent(type, { utterance: utterance, charIndex: 0, elapsedTime: elapsed });
          }
        } catch (_) {}
        if (!ev) {
          ev = new Event(type);
          try {
            Object.defineProperties(ev, {
              utterance: { value: utterance },
              charIndex: { value: 0 },
              elapsedTime: { value: elapsed }
            });
          } catch (_) {}
        }
        return ev;
      };
      var origCancel = typeof window.speechSynthesis.cancel === 'function'
        ? window.speechSynthesis.cancel.bind(window.speechSynthesis)
        : null;
      window.speechSynthesis.cancel = function () {
        while (speechTimers.length) clearTimeout(speechTimers.pop());
        if (origCancel) { try { origCancel(); } catch (_) {} }
      };
      window.speechSynthesis.speak = function (utterance) {
        if (!utterance) return;
        try { utterance.volume = 0; } catch (_) {}
        var t = setTimeout(function () {
          var idx = speechTimers.indexOf(t);
          if (idx >= 0) speechTimers.splice(idx, 1);
          try {
            var sEv = makeSpeechEvent('start', utterance, 0);
            var eEv = makeSpeechEvent('end', utterance, 16);
            if (typeof utterance.dispatchEvent === 'function') {
              utterance.dispatchEvent(sEv);
              utterance.dispatchEvent(eEv);
            } else {
              if (typeof utterance.onstart === 'function') utterance.onstart(sEv);
              if (typeof utterance.onend === 'function') utterance.onend(eEv);
            }
          } catch (_) {}
        }, 16);
        speechTimers.push(t);
      };
    }
  } catch (_) {}
})();
