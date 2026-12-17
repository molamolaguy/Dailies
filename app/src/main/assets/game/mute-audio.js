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
      var origMutedDesc = Object.getOwnPropertyDescriptor(proto, 'muted');
      var origVolDesc = Object.getOwnPropertyDescriptor(proto, 'volume');
      var origPlay = proto.play;

      var forceMuteEl = function (el) {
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
          get: function () { return true; },
          set: function () {
            try { if (origMutedDesc.set) origMutedDesc.set.call(this, true); } catch (_) {}
          }
        });
      }
      if (origVolDesc && origVolDesc.configurable) {
        Object.defineProperty(proto, 'volume', {
          configurable: true,
          enumerable: true,
          get: function () { return 0; },
          set: function () {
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

      if (typeof MutationObserver === 'function') {
        var obs = new MutationObserver(function (mutations) {
          for (var i = 0; i < mutations.length; i++) {
            var nodes = mutations[i].addedNodes;
            for (var j = 0; j < nodes.length; j++) {
              var n = nodes[j];
              if (!n || n.nodeType !== 1) continue;
              var tag = n.tagName;
              if (tag === 'AUDIO' || tag === 'VIDEO') forceMuteEl(n);
              else if (n.querySelectorAll) muteExisting(n);
            }
          }
        });
        var startObs = function () {
          if (document.documentElement) {
            muteExisting(document);
            obs.observe(document.documentElement, { childList: true, subtree: true });
          } else {
            document.addEventListener('DOMContentLoaded', startObs, { once: true });
          }
        };
        startObs();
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
      window.speechSynthesis.speak = function (utterance) {
        if (!utterance) return;
        try { utterance.volume = 0; } catch (_) {}
        setTimeout(function () {
          try {
            if (typeof utterance.dispatchEvent === 'function') {
              utterance.dispatchEvent(new Event('start'));
              utterance.dispatchEvent(new Event('end'));
            } else {
              if (typeof utterance.onstart === 'function') utterance.onstart({ type: 'start', utterance: utterance });
              if (typeof utterance.onend === 'function') utterance.onend({ type: 'end', utterance: utterance });
            }
          } catch (_) {}
        }, 16);
      };
    }
  } catch (_) {}
})();
