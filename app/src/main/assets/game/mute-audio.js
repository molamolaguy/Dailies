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

  // 2. Silence Web Audio API by routing all connections to destination through a 0-gain sink.
  try {
    var AudioNodeProto = window.AudioNode && window.AudioNode.prototype;
    if (AudioNodeProto && typeof AudioNodeProto.connect === 'function') {
      var origConnect = AudioNodeProto.connect;
      var sinkMap = new WeakMap();
      var getSilentSink = function (ctx) {
        if (!ctx || typeof ctx.createGain !== 'function') return null;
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
          if (dest && this.context && dest === this.context.destination) {
            var sink = getSilentSink(this.context);
            if (sink && this !== sink) {
              var args = Array.prototype.slice.call(arguments);
              args[0] = sink;
              return origConnect.apply(this, args);
            }
          }
        } catch (_) {}
        return origConnect.apply(this, arguments);
      };
    }
  } catch (_) {}

  // 3. Silence Web Speech API
  try {
    if (window.speechSynthesis && typeof window.speechSynthesis.speak === 'function') {
      window.speechSynthesis.speak = function () {};
    }
  } catch (_) {}
})();
