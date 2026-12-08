package dev.nanochat.ai.miniapp

/**
 * Shared client-side runtime library (`NanoKit`), utility CSS classes (`.nk-*`),
 * WebView storage/error shims, and standalone HTML export helper for mini-apps.
 */
object MiniAppRuntimeLib {

    val TOP_LEVEL_MEMBERS = setOf(
        "canvas", "loop", "controls", "swipe", "sfx", "chart", "evalMath",
        "collide", "circleHit", "clamp", "lerp", "rand", "randInt", "dist",
        "fmt", "store",
    )

    val SUB_MEMBERS = mapOf(
        "sfx" to setOf("beep", "jump", "coin", "hit", "win", "click"),
        "fmt" to setOf("money", "num", "pct", "time"),
        "store" to setOf("get", "set", "remove"),
    )

    private val NK_CLASS_OR_KIT_REGEX = Regex(
        """\bNanoKit\b|\bnk-(?:app|card|row|hud|btn|pill|bar|msg|controls)\b"""
    )
    private val HEAD_OPEN_REGEX = Regex("<head(?:\\s[^>]*)?>", RegexOption.IGNORE_CASE)
    private val HTML_OPEN_REGEX = Regex("<html\\b[^>]*>", RegexOption.IGNORE_CASE)

    /**
     * Installs an `unhandledrejection` logger and a zero-disk in-memory `Storage` polyfill
     * whenever `localStorage` or `sessionStorage` throws `SecurityError` (e.g. opaque WebView origins).
     */
    const val STORAGE_AND_ERROR_SHIM_JS = """(function(){
  if (!window.__nkErrHook) {
    window.__nkErrHook = true;
    window.addEventListener('unhandledrejection', function(e) {
      var msg = (e && e.reason) ? (e.reason.message || String(e.reason)) : 'unknown';
      console.error('Unhandled rejection: ' + msg);
    });
  }
  function makeMemStorage() {
    var data = Object.create(null);
    return {
      get length() { return Object.keys(data).length; },
      key: function(i) {
        var ks = Object.keys(data);
        return (i >= 0 && i < ks.length) ? ks[i] : null;
      },
      getItem: function(k) {
        var s = String(k);
        return Object.prototype.hasOwnProperty.call(data, s) ? data[s] : null;
      },
      setItem: function(k, v) { data[String(k)] = String(v); },
      removeItem: function(k) { delete data[String(k)]; },
      clear: function() { data = Object.create(null); }
    };
  }
  var props = ['localStorage', 'sessionStorage'];
  for (var i = 0; i < props.length; i++) {
    var prop = props[i];
    var ok = false;
    try {
      var s = window[prop];
      if (s && typeof s.setItem === 'function') {
        var tk = '__nk_test__';
        s.setItem(tk, '1');
        s.removeItem(tk);
        ok = true;
      }
    } catch (_) {
      ok = false;
    }
    if (!ok) {
      try {
        Object.defineProperty(window, prop, {
          value: makeMemStorage(),
          configurable: true
        });
      } catch (_) {}
    }
  }
})();"""

    /** Compact utility classes referencing the host Material 3 CSS variables. */
    const val UTILITY_CSS = """.nk-app { display:flex; flex-direction:column; gap:10px; max-width:480px; margin:0 auto; }
.nk-card { background:var(--surface); border:1px solid var(--border); border-radius:12px; padding:12px; }
.nk-row { display:flex; gap:8px; align-items:center; flex-wrap:wrap; }
.nk-hud { display:flex; justify-content:space-between; align-items:center; gap:8px; font-weight:600; font-size:14px; }
.nk-btn { background:var(--accent); color:var(--accent-fg); border:none; border-radius:10px; padding:10px 14px; font-weight:600; min-height:42px; cursor:pointer; }
.nk-btn-ghost { background:var(--surface-high); color:var(--text); border:1px solid var(--border); border-radius:10px; padding:10px 14px; font-weight:600; min-height:42px; cursor:pointer; }
.nk-pill { display:inline-block; padding:3px 8px; border-radius:999px; background:var(--surface-high); font-size:12px; font-weight:600; }
.nk-bar { width:100%; height:10px; border-radius:999px; background:var(--surface-high); overflow:hidden; }
.nk-bar-fill { height:100%; width:0%; background:var(--accent); transition:width 0.2s; }
.nk-msg { padding:8px 12px; border-radius:10px; background:var(--surface-high); border:1px solid var(--border); font-size:13px; text-align:center; font-weight:600; }
.nk-controls { display:flex; justify-content:center; align-items:center; gap:10px; flex-wrap:wrap; margin-top:4px; }"""

    /** Idempotent zero-dependency `window.NanoKit` runtime library. */
    const val NANOKIT_JS = """(function(){
  if (window.NanoKit) return;

  function resolveEl(elOrId) {
    if (typeof elOrId !== 'string') return elOrId;
    var s = elOrId.trim();
    if (!s) return null;
    var id = s.charAt(0) === '#' ? s.slice(1) : s;
    var el = document.getElementById(id);
    if (!el && s.charAt(0) !== '#') {
      try { el = document.querySelector(s); } catch (e) {}
    }
    return el;
  }

  function resolveColor(name, fb) {
    var fallback = fb || '#38bdf8';
    if (!name) return fallback;
    var s = String(name).trim();
    if (!s) return fallback;
    if (s.indexOf('var(') === 0 && s.charAt(s.length - 1) === ')') {
      s = s.slice(4, -1).split(',')[0].trim();
    }
    if (s.indexOf('--') === 0) {
      try {
        var val = getComputedStyle(document.documentElement).getPropertyValue(s).trim();
        return val || fallback;
      } catch (_) {
        return fallback;
      }
    }
    return name;
  }

  function canvas(elOrId, w, h) {
    var el = resolveEl(elOrId);
    if (!el) {
      console.error('NanoKit.canvas: missing element ' + String(elOrId));
      return null;
    }
    if (!el._nkOrigW) {
      el._nkOrigW = parseInt(el.getAttribute('width'), 10) || 0;
      el._nkOrigH = parseInt(el.getAttribute('height'), 10) || 0;
    }
    var lw = w || el._nkOrigW || 360;
    var lh = h || el._nkOrigH || 240;
    var dpr = Math.min(window.devicePixelRatio || 1, 2);
    el.width = Math.round(lw * dpr);
    el.height = Math.round(lh * dpr);
    el.style.width = '100%';
    el.style.maxWidth = lw + 'px';
    el.style.aspectRatio = lw + '/' + lh;
    el.style.height = 'auto';
    el.style.display = 'block';
    el.style.touchAction = 'none';
    var ctx = el.getContext('2d');
    if (ctx) ctx.setTransform(dpr, 0, 0, dpr, 0, 0);

    function clear(col) {
      if (!ctx) return;
      ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
      if (col == null || col === '') {
        ctx.clearRect(0, 0, lw, lh);
      } else {
        ctx.fillStyle = resolveColor(col, '#111827');
        ctx.fillRect(0, 0, lw, lh);
      }
    }

    function rect(x, y, rw, rh, col, r) {
      if (!ctx) return;
      ctx.fillStyle = resolveColor(col, '#38bdf8');
      if (r && r > 0) {
        var rr = Math.min(r, Math.abs(rw) / 2, Math.abs(rh) / 2);
        var x2 = x + rw;
        var y2 = y + rh;
        ctx.beginPath();
        ctx.moveTo(x + rr, y);
        ctx.lineTo(x2 - rr, y);
        ctx.quadraticCurveTo(x2, y, x2, y + rr);
        ctx.lineTo(x2, y2 - rr);
        ctx.quadraticCurveTo(x2, y2, x2 - rr, y2);
        ctx.lineTo(x + rr, y2);
        ctx.quadraticCurveTo(x, y2, x, y2 - rr);
        ctx.lineTo(x, y + rr);
        ctx.quadraticCurveTo(x, y, x + rr, y);
        ctx.closePath();
        ctx.fill();
      } else {
        ctx.fillRect(x, y, rw, rh);
      }
    }

    function circle(cx, cy, r, col) {
      if (!ctx) return;
      ctx.fillStyle = resolveColor(col, '#38bdf8');
      ctx.beginPath();
      ctx.arc(cx, cy, r, 0, Math.PI * 2);
      ctx.fill();
    }

    function line(x1, y1, x2, y2, col, lineW) {
      if (!ctx) return;
      ctx.strokeStyle = resolveColor(col, '#94a3b8');
      ctx.lineWidth = lineW || 2;
      ctx.beginPath();
      ctx.moveTo(x1, y1);
      ctx.lineTo(x2, y2);
      ctx.stroke();
    }

    function text(str, x, y, opts) {
      if (!ctx) return;
      var o = opts || {};
      ctx.fillStyle = resolveColor(o.color || '#f8fafc', '#f8fafc');
      var sz = o.size || 14;
      var wt = o.weight ? (o.weight + ' ') : '';
      var fn = o.font || 'system-ui, sans-serif';
      ctx.font = wt + sz + 'px ' + fn;
      ctx.textAlign = o.align || 'left';
      if (o.baseline) ctx.textBaseline = o.baseline;
      ctx.fillText(String(str), x, y);
    }

    function pointer(cb) {
      var isFn = typeof cb === 'function';
      var isObj = !isFn && cb && typeof cb === 'object';
      if (!isFn && !isObj) return function() {};
      var down = false;
      function pos(e) {
        var r = el.getBoundingClientRect();
        var rw = r.width || 1;
        var rh = r.height || 1;
        return {
          x: ((e.clientX - r.left) / rw) * lw,
          y: ((e.clientY - r.top) / rh) * lh
        };
      }
      function emit(kind, p, isDown, e) {
        var payload = {
          x: p.x,
          y: p.y,
          clientX: e.clientX,
          clientY: e.clientY,
          down: isDown,
          type: e.type
        };
        if (isFn) {
          cb(payload);
        } else {
          var fn = cb[e.type] || cb[kind];
          if (typeof fn === 'function') fn(payload);
        }
      }
      function onDown(e) {
        e.preventDefault();
        down = true;
        try {
          if (el.setPointerCapture && e.pointerId !== undefined) {
            el.setPointerCapture(e.pointerId);
          }
        } catch (_) {}
        emit('down', pos(e), true, e);
      }
      function onMove(e) {
        e.preventDefault();
        emit('move', pos(e), down, e);
      }
      function onUp(e) {
        e.preventDefault();
        down = false;
        emit('up', pos(e), false, e);
      }
      el.addEventListener('pointerdown', onDown);
      el.addEventListener('pointermove', onMove);
      el.addEventListener('pointerup', onUp);
      el.addEventListener('pointercancel', onUp);
      return function() {
        el.removeEventListener('pointerdown', onDown);
        el.removeEventListener('pointermove', onMove);
        el.removeEventListener('pointerup', onUp);
        el.removeEventListener('pointercancel', onUp);
      };
    }

    return {
      el: el,
      canvas: el,
      ctx: ctx,
      w: lw,
      h: lh,
      dpr: dpr,
      color: resolveColor,
      clear: clear,
      rect: rect,
      circle: circle,
      line: line,
      text: text,
      pointer: pointer,
      sfx: sfx,
      collide: collide,
      circleHit: circleHit,
      clamp: clamp
    };
  }

  function loop(stepFn) {
    var rafId = 0;
    var kickId = 0;
    var ticked = false;
    var active = false;
    var prev = 0;

    function tick(ts) {
      if (!active) return;
      ticked = true;
      if (kickId) {
        clearTimeout(kickId);
        kickId = 0;
      }
      var t = ts / 1000;
      var rawDt = prev ? (t - prev) : 0.016;
      prev = t;
      var dt = Math.max(0.001, Math.min(0.05, rawDt));
      if (typeof stepFn === 'function') stepFn(dt, t);
      if (active) rafId = requestAnimationFrame(tick);
    }

    function scheduleKick() {
      if (kickId) clearTimeout(kickId);
      ticked = false;
      kickId = setTimeout(function() {
        kickId = 0;
        if (active && !ticked) {
          tick((window.performance && performance.now) ? performance.now() : Date.now());
        }
      }, 60);
    }

    function start() {
      if (rafId) {
        cancelAnimationFrame(rafId);
        rafId = 0;
      }
      prev = 0;
      active = true;
      rafId = requestAnimationFrame(tick);
      scheduleKick();
    }

    function stop() {
      active = false;
      if (rafId) {
        cancelAnimationFrame(rafId);
        rafId = 0;
      }
      if (kickId) {
        clearTimeout(kickId);
        kickId = 0;
      }
    }

    function pause() {
      stop();
    }

    function resume() {
      if (!active) {
        prev = 0;
        active = true;
        rafId = requestAnimationFrame(tick);
        scheduleKick();
      }
    }

    function running() {
      return active;
    }

    start();
    return { start: start, stop: stop, pause: pause, resume: resume, running: running };
  }

  var CONTROL_PRESETS = {
    platformer: [{ id: 'left', label: '◀' }, { id: 'jump', label: '▲ Jump' }, { id: 'right', label: '▶' }],
    dpad: [{ id: 'left', label: '◀' }, { id: 'up', label: '▲' }, { id: 'down', label: '▼' }, { id: 'right', label: '▶' }],
    lr: [{ id: 'left', label: '◀ Left' }, { id: 'right', label: 'Right ▶' }],
    arcade: [{ id: 'left', label: '◀' }, { id: 'up', label: '▲' }, { id: 'down', label: '▼' }, { id: 'right', label: '▶' }, { id: 'action', label: '●' }]
  };

  function controls(containerOrId, presetOrSpecs, onPress) {
    var container = resolveEl(containerOrId);
    if (containerOrId && !container) {
      console.error('NanoKit.controls: missing container ' + String(containerOrId));
    }
    var specs = Array.isArray(presetOrSpecs)
      ? presetOrSpecs
      : (CONTROL_PRESETS[presetOrSpecs] || CONTROL_PRESETS.arcade);
    var specMap = {};
    for (var i = 0; i < specs.length; i++) {
      if (specs[i] && specs[i].id) specMap[specs[i].id] = true;
    }

    var pressListeners = [];
    if (typeof onPress === 'function') pressListeners.push(onPress);
    function firePress(id) {
      for (var pi = 0; pi < pressListeners.length; pi++) {
        pressListeners[pi](id);
      }
    }

    var state = {
      el: container,
      left: false,
      right: false,
      up: false,
      down: false,
      jump: false,
      action: false,
      pressed: function(k) { return !!state[k]; },
      onPress: function(keyOrFn, maybeFn) {
        if (typeof keyOrFn === 'function') {
          pressListeners.push(keyOrFn);
        } else if (typeof keyOrFn === 'string' && typeof maybeFn === 'function') {
          var target = keyOrFn.trim().toLowerCase();
          pressListeners.push(function(id) {
            if (String(id).toLowerCase() === target) maybeFn(id);
          });
        } else {
          console.error('NanoKit.controls.onPress: expected (fn) or (key, fn)');
        }
        return state;
      },
      reset: function() {
        state.left = false;
        state.right = false;
        state.up = false;
        state.down = false;
        state.jump = false;
        state.action = false;
      }
    };

    function trigger(id, down) {
      var was = !!state[id];
      state[id] = down;
      if (down && !was) {
        firePress(id);
      }
    }

    if (container) {
      while (container.firstChild) container.removeChild(container.firstChild);
      var row = document.createElement('div');
      row.className = 'nk-controls';
      for (var j = 0; j < specs.length; j++) {
        (function(spec) {
          var btn = document.createElement('button');
          btn.type = 'button';
          btn.className = 'nk-btn-ghost';
          btn.textContent = spec.label || spec.id;
          btn.setAttribute('data-nk-key', spec.id);
          btn.addEventListener('pointerdown', function(e) {
            e.preventDefault();
            trigger(spec.id, true);
          });
          var release = function(e) {
            e.preventDefault();
            trigger(spec.id, false);
          };
          btn.addEventListener('pointerup', release);
          btn.addEventListener('pointercancel', release);
          btn.addEventListener('pointerleave', release);
          row.appendChild(btn);
        })(specs[j]);
      }
      container.appendChild(row);
    }

    function mapKey(e) {
      var code = e.code || '';
      var key = e.key || '';
      if (code === 'ArrowLeft' || code === 'KeyA' || key === 'ArrowLeft' || key === 'a' || key === 'A') return ['left'];
      if (code === 'ArrowRight' || code === 'KeyD' || key === 'ArrowRight' || key === 'd' || key === 'D') return ['right'];
      if (code === 'ArrowUp' || code === 'KeyW' || key === 'ArrowUp' || key === 'w' || key === 'W') return ['up'];
      if (code === 'ArrowDown' || code === 'KeyS' || key === 'ArrowDown' || key === 's' || key === 'S') return ['down'];
      if (code === 'Space' || key === ' ') return ['jump', 'action'];
      return null;
    }

    function onKeyDown(e) {
      var ids = mapKey(e);
      if (!ids) return;
      if (e.code === 'Space' || e.key === ' ' || (e.key && e.key.indexOf('Arrow') === 0)) {
        e.preventDefault();
      }
      if (ids.length === 2) {
        var hasJump = !!specMap.jump;
        var hasAction = !!specMap.action;
        var fireBoth = !hasJump && !hasAction;
        var wasJump = state.jump;
        var wasAction = state.action;
        state.jump = true;
        state.action = true;
        if ((hasJump || fireBoth) && !wasJump) firePress('jump');
        if ((hasAction || fireBoth) && !wasAction) firePress('action');
      } else {
        trigger(ids[0], true);
      }
    }

    function onKeyUp(e) {
      var ids = mapKey(e);
      if (!ids) return;
      for (var k = 0; k < ids.length; k++) {
        trigger(ids[k], false);
      }
    }

    window.addEventListener('keydown', onKeyDown);
    window.addEventListener('keyup', onKeyUp);

    return state;
  }

  function swipe(elOrId, onDir) {
    var el = resolveEl(elOrId);
    if (!el || typeof onDir !== 'function') return function() {};
    var tracking = false;
    var sx = 0;
    var sy = 0;

    function onDown(e) {
      tracking = true;
      sx = e.clientX;
      sy = e.clientY;
    }
    function check(e) {
      if (!tracking) return;
      var dx = e.clientX - sx;
      var dy = e.clientY - sy;
      var ax = Math.abs(dx);
      var ay = Math.abs(dy);
      if (Math.max(ax, ay) >= 24) {
        tracking = false;
        if (ax >= ay) {
          onDir(dx > 0 ? 'right' : 'left');
        } else {
          onDir(dy > 0 ? 'down' : 'up');
        }
      }
    }
    function onCancel() {
      tracking = false;
    }

    el.addEventListener('pointerdown', onDown);
    el.addEventListener('pointermove', check);
    el.addEventListener('pointerup', check);
    el.addEventListener('pointercancel', onCancel);
    return function() {
      el.removeEventListener('pointerdown', onDown);
      el.removeEventListener('pointermove', check);
      el.removeEventListener('pointerup', check);
      el.removeEventListener('pointercancel', onCancel);
    };
  }

  var audioCtx = null;
  function getAudio() {
    try {
      var AC = window.AudioContext || window.webkitAudioContext;
      if (!AC) return null;
      if (!audioCtx) audioCtx = new AC();
      if (audioCtx.state === 'suspended' && typeof audioCtx.resume === 'function') {
        audioCtx.resume();
      }
      return audioCtx;
    } catch (_) {
      return null;
    }
  }

  function playTone(freq, dur, type, vol, delay) {
    var ctx = getAudio();
    if (!ctx) return;
    try {
      var t0 = ctx.currentTime + (delay || 0);
      var d = dur || 0.1;
      var v = (vol === undefined) ? 0.25 : vol;
      var osc = ctx.createOscillator();
      var gain = ctx.createGain();
      osc.type = type || 'sine';
      osc.frequency.setValueAtTime(freq || 440, t0);
      gain.gain.setValueAtTime(Math.max(0.001, v), t0);
      gain.gain.exponentialRampToValueAtTime(0.001, t0 + d);
      osc.connect(gain);
      gain.connect(ctx.destination);
      osc.start(t0);
      osc.stop(t0 + d + 0.01);
    } catch (_) {}
  }

  var sfx = {
    beep: function(freq, dur, type, vol) {
      playTone(freq === undefined ? 440 : freq, dur === undefined ? 0.1 : dur, type || 'sine', vol === undefined ? 0.25 : vol, 0);
    },
    jump: function() {
      playTone(300, 0.08, 'square', 0.18, 0);
      playTone(520, 0.09, 'square', 0.14, 0.05);
    },
    coin: function() {
      playTone(988, 0.07, 'sine', 0.2, 0);
      playTone(1319, 0.12, 'sine', 0.2, 0.06);
    },
    hit: function() {
      playTone(140, 0.15, 'sawtooth', 0.24, 0);
    },
    win: function() {
      var notes = [523, 659, 784, 1046];
      for (var i = 0; i < notes.length; i++) {
        playTone(notes[i], 0.12, 'triangle', 0.2, i * 0.07);
      }
    },
    click: function() {
      playTone(720, 0.03, 'triangle', 0.14, 0);
    }
  };

  function chart(canvasOrId, cfg) {
    var c = cfg || {};
    var cv = canvas(canvasOrId, c.width, c.height || 220);
    if (!cv || !cv.ctx) return null;
    var ctx = cv.ctx;
    var w = cv.w;
    var h = cv.h;
    var type = c.type || 'bar';
    var labels = Array.isArray(c.labels) ? c.labels : [];
    var rawVals = Array.isArray(c.values) ? c.values : [];
    var vals = [];
    for (var i = 0; i < rawVals.length; i++) {
      var num = Number(rawVals[i]);
      vals.push(isFinite(num) ? num : 0);
    }
    var formatFn = (typeof c.format === 'function') ? c.format : function(v) { return String(v); };
    var palette = (Array.isArray(c.colors) && c.colors.length)
      ? c.colors
      : [cv.color('--accent', '#38bdf8'), '#22c55e', '#f59e0b', '#ec4899', '#a855f7', '#14b8a6', '#ef4444'];
    var textCol = cv.color('--text', '#f8fafc');
    var mutedCol = cv.color('--muted', '#94a3b8');
    var borderCol = cv.color('--border', '#334155');

    cv.clear();

    var topPad = 12;
    if (c.title) {
      cv.text(String(c.title), w / 2, 18, { color: textCol, size: 13, weight: '600', align: 'center' });
      topPad = 30;
    }

    if (vals.length === 0) {
      cv.text('No data', w / 2, h / 2, { color: mutedCol, size: 13, align: 'center', baseline: 'middle' });
      return cv;
    }

    if (type === 'pie' || type === 'donut') {
      var pos = [];
      var total = 0;
      for (var p = 0; p < vals.length; p++) {
        var pv = vals[p] > 0 ? vals[p] : 0;
        pos.push(pv);
        total += pv;
      }
      var horiz = w >= h * 1.25;
      var availH = h - topPad - (horiz ? 12 : 44);
      var availW = horiz ? (w * 0.52) : w;
      var r = Math.max(20, Math.min(availW, availH) * 0.44);
      var cx = horiz ? (availW * 0.52) : (w / 2);
      var cy = topPad + availH / 2;

      if (total <= 0) {
        ctx.strokeStyle = borderCol;
        ctx.lineWidth = type === 'donut' ? Math.max(8, r * 0.38) : 2;
        ctx.beginPath();
        ctx.arc(cx, cy, type === 'donut' ? r * 0.78 : r, 0, Math.PI * 2);
        ctx.stroke();
        cv.text('No data', cx, cy, { color: mutedCol, size: 12, align: 'center', baseline: 'middle' });
        return cv;
      }

      var ang = -Math.PI / 2;
      var ir = (type === 'donut') ? r * 0.54 : 0;
      for (var s = 0; s < pos.length; s++) {
        if (pos[s] <= 0) continue;
        var slice = (pos[s] / total) * Math.PI * 2;
        ctx.fillStyle = cv.color(palette[s % palette.length], '#38bdf8');
        ctx.beginPath();
        if (ir > 0) {
          ctx.arc(cx, cy, r, ang, ang + slice);
          ctx.arc(cx, cy, ir, ang + slice, ang, true);
        } else {
          ctx.moveTo(cx, cy);
          ctx.arc(cx, cy, r, ang, ang + slice);
        }
        ctx.closePath();
        ctx.fill();
        ang += slice;
      }

      var lx = horiz ? (availW + 8) : 12;
      var ly = horiz ? (topPad + 10) : (cy + r + 14);
      var maxLeg = Math.min(pos.length, horiz ? Math.floor((h - topPad) / 18) : 4);
      for (var li = 0; li < maxLeg; li++) {
        var col = palette[li % palette.length];
        var lbl = labels[li] !== undefined ? String(labels[li]) : ('#' + (li + 1));
        if (lbl.length > 10) lbl = lbl.slice(0, 9) + '…';
        var txt = lbl + ' ' + formatFn(vals[li]);
        if (horiz) {
          cv.rect(lx, ly + li * 18 - 5, 10, 10, col, 2);
          cv.text(txt, lx + 15, ly + li * 18 + 4, { color: textCol, size: 11 });
        } else {
          var colW = (w - 24) / Math.max(1, maxLeg);
          var ix = 12 + li * colW;
          cv.rect(ix, ly, 8, 8, col, 2);
          cv.text(lbl, ix + 12, ly + 8, { color: textCol, size: 10 });
        }
      }
      return cv;
    }

    var padL = 46;
    var padR = 14;
    var padB = 26;
    var padT = topPad + 6;
    var plotW = Math.max(20, w - padL - padR);
    var plotH = Math.max(20, h - padT - padB);

    var minV = 0;
    var maxV = 0;
    for (var vi = 0; vi < vals.length; vi++) {
      if (vals[vi] < minV) minV = vals[vi];
      if (vals[vi] > maxV) maxV = vals[vi];
    }
    if (minV === maxV) {
      maxV = minV + 1;
    }
    var span = (maxV - minV) || 1;
    function yOf(v) {
      return padT + ((maxV - v) / span) * plotH;
    }
    var zeroY = yOf(0);

    var ticks = [maxV, (maxV + minV) / 2, minV];
    for (var ti = 0; ti < ticks.length; ti++) {
      var ty = yOf(ticks[ti]);
      cv.line(padL, ty, w - padR, ty, borderCol, 1);
      var tStr = formatFn(Math.round(ticks[ti] * 100) / 100);
      if (tStr.length > 7) tStr = tStr.slice(0, 7);
      cv.text(tStr, padL - 6, ty + 4, { color: mutedCol, size: 10, align: 'right' });
    }
    cv.line(padL, zeroY, w - padR, zeroY, mutedCol, 1);

    var n = vals.length;
    if (type === 'line') {
      var pts = [];
      for (var k = 0; k < n; k++) {
        var px = (n > 1) ? (padL + (k / (n - 1)) * plotW) : (padL + plotW / 2);
        var py = yOf(vals[k]);
        pts.push({ x: px, y: py });
      }
      if (pts.length > 1) {
        ctx.strokeStyle = cv.color(palette[0], '#38bdf8');
        ctx.lineWidth = 2.5;
        ctx.beginPath();
        ctx.moveTo(pts[0].x, pts[0].y);
        for (var pk = 1; pk < pts.length; pk++) {
          ctx.lineTo(pts[pk].x, pts[pk].y);
        }
        ctx.stroke();
      }
      for (var dk = 0; dk < pts.length; dk++) {
        cv.circle(pts[dk].x, pts[dk].y, 3.5, palette[0]);
      }
    } else {
      var slot = plotW / n;
      var bw = Math.max(4, Math.min(44, slot * 0.66));
      for (var bi = 0; bi < n; bi++) {
        var bx = padL + bi * slot + (slot - bw) / 2;
        var vy = yOf(vals[bi]);
        var topY = Math.min(vy, zeroY);
        var bh = Math.abs(zeroY - vy);
        var bCol = palette[bi % palette.length];
        if (bh >= 1) {
          cv.rect(bx, topY, bw, bh, bCol, Math.min(4, bw / 4, bh / 2));
        } else {
          cv.rect(bx, zeroY - 1, bw, 2, bCol, 0);
        }
      }
    }

    var maxLabels = Math.max(1, Math.floor(plotW / 44));
    var step = Math.max(1, Math.ceil(n / maxLabels));
    for (var xi = 0; xi < n; xi += step) {
      var lxPos = (type === 'line')
        ? ((n > 1) ? (padL + (xi / (n - 1)) * plotW) : (padL + plotW / 2))
        : (padL + xi * (plotW / n) + (plotW / n) / 2);
      var lblText = labels[xi] !== undefined ? String(labels[xi]) : String(xi + 1);
      if (lblText.length > 8) lblText = lblText.slice(0, 7) + '…';
      cv.text(lblText, lxPos, h - 8, { color: mutedCol, size: 10, align: 'center' });
    }

    return cv;
  }

  function collide(a, b) {
    if (!a || !b) return false;
    var aw = (a.w !== undefined) ? a.w : (a.width || 0);
    var ah = (a.h !== undefined) ? a.h : (a.height || 0);
    var bw = (b.w !== undefined) ? b.w : (b.width || 0);
    var bh = (b.h !== undefined) ? b.h : (b.height || 0);
    return a.x < b.x + bw && a.x + aw > b.x && a.y < b.y + bh && a.y + ah > b.y;
  }

  function circleHit(a, b) {
    if (!a || !b) return false;
    var dx = a.x - b.x;
    var dy = a.y - b.y;
    var rr = (a.r || 0) + (b.r || 0);
    return dx * dx + dy * dy <= rr * rr;
  }

  function clamp(v, mn, mx) {
    return Math.max(mn, Math.min(mx, v));
  }

  function lerp(a, b, t) {
    return a + (b - a) * t;
  }

  function rand(mn, mx) {
    return mn + Math.random() * (mx - mn);
  }

  function randInt(mn, mx) {
    return Math.floor(Math.random() * (mx - mn + 1)) + mn;
  }

  function dist(x1, y1, x2, y2) {
    var dx = x2 - x1;
    var dy = y2 - y1;
    return Math.sqrt(dx * dx + dy * dy);
  }

  function addCommas(numStr) {
    var parts = numStr.split('.');
    parts[0] = parts[0].replace(/\B(?=(\d{3})+(?!\d))/g, ',');
    return parts.join('.');
  }

  var fmt = {
    money: function(n, sym) {
      var s = (sym === undefined) ? '$' : String(sym);
      var v = Number(n);
      if (!isFinite(v)) v = 0;
      var neg = v < 0 ? '-' : '';
      return neg + s + addCommas(Math.abs(v).toFixed(2));
    },
    num: function(n, dec) {
      var d = (dec === undefined) ? 0 : dec;
      var v = Number(n);
      if (!isFinite(v)) v = 0;
      return addCommas(v.toFixed(d));
    },
    pct: function(n, dec) {
      var d = (dec === undefined) ? 1 : dec;
      var v = Number(n);
      if (!isFinite(v)) v = 0;
      return v.toFixed(d) + '%';
    },
    time: function(sec) {
      var s = Math.max(0, Math.floor(Number(sec) || 0));
      var m = Math.floor(s / 60);
      var r = s % 60;
      return (m < 10 ? '0' : '') + m + ':' + (r < 10 ? '0' : '') + r;
    }
  };

  var memStore = new Map();
  var store = {
    get: function(key, fb) {
      var fallback = (fb === undefined) ? null : fb;
      var k = String(key);
      var found = false;
      var val = fallback;
      try {
        var raw = window.localStorage.getItem(k);
        if (raw !== null) {
          val = JSON.parse(raw);
          found = true;
        }
      } catch (_) {}
      if (!found && memStore.has(k)) {
        val = memStore.get(k);
        found = true;
      }
      if (!found) return fallback;
      if (typeof val === 'string' && fallback !== null && typeof fallback === 'object') {
        try { val = JSON.parse(val); } catch (_) {}
      }
      if (Array.isArray(fallback) && !Array.isArray(val)) return fallback;
      return val;
    },
    set: function(key, val) {
      var k = String(key);
      memStore.set(k, val);
      try {
        window.localStorage.setItem(k, JSON.stringify(val));
      } catch (_) {}
    },
    remove: function(key) {
      var k = String(key);
      memStore.delete(k);
      try {
        window.localStorage.removeItem(k);
      } catch (_) {}
    }
  };

  function evalMath(expr, vars, opts) {
    if (expr === null || expr === undefined) return NaN;
    if (typeof expr === 'number') return isFinite(expr) ? expr : NaN;
    var raw = String(expr).trim();
    if (!raw) return NaN;
    raw = raw
      .replace(/[\u00d7\u00b7]/g, '*')
      .replace(/\u00f7/g, '/')
      .replace(/[\u2212\u2013\u2014]/g, '-')
      .replace(/\u03c0/g, ' pi ')
      .replace(/\u221a/g, ' sqrt ');

    var tokens = [];
    var idx = 0;
    var len = raw.length;
    while (idx < len) {
      var ch = raw.charAt(idx);
      if (ch === ' ' || ch === '\t' || ch === '\n' || ch === '\r') {
        idx++;
        continue;
      }
      if ((ch >= '0' && ch <= '9') || (ch === '.' && idx + 1 < len && raw.charAt(idx + 1) >= '0' && raw.charAt(idx + 1) <= '9')) {
        var nm = raw.slice(idx).match(/^(?:\d+\.?\d*|\.\d+)(?:[eE][+-]?\d+)?/);
        if (!nm) return NaN;
        tokens.push({ t: 'num', v: parseFloat(nm[0]) });
        idx += nm[0].length;
        continue;
      }
      if ((ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z') || ch === '_') {
        var im = raw.slice(idx).match(/^[A-Za-z_][A-Za-z0-9_]*/);
        tokens.push({ t: 'id', v: im[0] });
        idx += im[0].length;
        continue;
      }
      if (ch === '*' && idx + 1 < len && raw.charAt(idx + 1) === '*') {
        tokens.push({ t: 'op', v: '**' });
        idx += 2;
        continue;
      }
      if ('+-*/%^!(),'.indexOf(ch) >= 0) {
        tokens.push({ t: 'op', v: ch });
        idx++;
        continue;
      }
      return NaN;
    }
    if (!tokens.length) return NaN;

    var useDeg = false;
    if (opts && opts.deg) useDeg = true;
    else if (vars && typeof vars.deg === 'boolean') useDeg = vars.deg;
    var degToRad = Math.PI / 180;
    var radToDeg = 180 / Math.PI;

    function factVal(n) {
      if (!isFinite(n) || n < 0 || Math.floor(n) !== n || n > 170) return NaN;
      var r = 1;
      for (var k = 2; k <= n; k++) r *= k;
      return r;
    }

    var singleFns = {
      sin: function(v) { return Math.sin(useDeg ? v * degToRad : v); },
      cos: function(v) { return Math.cos(useDeg ? v * degToRad : v); },
      tan: function(v) { return Math.tan(useDeg ? v * degToRad : v); },
      asin: function(v) { var r = Math.asin(v); return useDeg ? r * radToDeg : r; },
      acos: function(v) { var r = Math.acos(v); return useDeg ? r * radToDeg : r; },
      atan: function(v) { var r = Math.atan(v); return useDeg ? r * radToDeg : r; },
      sinh: Math.sinh,
      cosh: Math.cosh,
      tanh: Math.tanh,
      sqrt: Math.sqrt,
      cbrt: Math.cbrt,
      abs: Math.abs,
      floor: Math.floor,
      ceil: Math.ceil,
      round: Math.round,
      exp: Math.exp,
      ln: Math.log,
      log: Math.log10,
      log10: Math.log10,
      log2: Math.log2,
      sign: Math.sign,
      fact: factVal,
      rad: function(v) { return v * degToRad; },
      deg: function(v) { return v * radToDeg; }
    };
    var multiFns = {
      pow: function(a) { return a.length === 2 ? Math.pow(a[0], a[1]) : NaN; },
      min: function(a) { return a.length >= 1 ? Math.min.apply(null, a) : NaN; },
      max: function(a) { return a.length >= 1 ? Math.max.apply(null, a) : NaN; },
      atan2: function(a) { if (a.length !== 2) return NaN; var r = Math.atan2(a[0], a[1]); return useDeg ? r * radToDeg : r; },
      hypot: function(a) { return a.length >= 1 ? Math.hypot.apply(null, a) : NaN; },
      mod: function(a) { return (a.length === 2 && a[1] !== 0) ? (a[0] % a[1]) : NaN; }
    };
    function isKnownFn(fnLower) {
      return Object.prototype.hasOwnProperty.call(singleFns, fnLower) || Object.prototype.hasOwnProperty.call(multiFns, fnLower);
    }
    function lookupVar(name) {
      if (!vars || typeof vars !== 'object') return null;
      if (Object.prototype.hasOwnProperty.call(vars, name) && typeof vars[name] !== 'boolean') {
        var vExact = Number(vars[name]);
        return isFinite(vExact) ? vExact : NaN;
      }
      var low = name.toLowerCase();
      if (Object.prototype.hasOwnProperty.call(vars, low) && typeof vars[low] !== 'boolean') {
        var vLow = Number(vars[low]);
        return isFinite(vLow) ? vLow : NaN;
      }
      return null;
    }

    var pos = 0;
    function peek() { return pos < tokens.length ? tokens[pos] : null; }
    function consume() { return tokens[pos++]; }

    function parseExpr() {
      var val = parseTerm();
      while (true) {
        var nt = peek();
        if (nt && nt.t === 'op' && (nt.v === '+' || nt.v === '-')) {
          consume();
          var rhs = parseTerm();
          val = (nt.v === '+') ? (val + rhs) : (val - rhs);
        } else {
          break;
        }
      }
      return val;
    }

    function parseTerm() {
      var val = parseUnary();
      while (true) {
        var nt = peek();
        if (!nt) break;
        if (nt.t === 'op' && (nt.v === '*' || nt.v === '/' || nt.v === '%')) {
          consume();
          var rhs = parseUnary();
          if (nt.v === '*') val = val * rhs;
          else if (nt.v === '/') { if (rhs === 0) return NaN; val = val / rhs; }
          else { if (rhs === 0) return NaN; val = val % rhs; }
        } else if ((nt.t === 'op' && nt.v === '(') || nt.t === 'id') {
          var mulRhs = parseUnary();
          val = val * mulRhs;
        } else {
          break;
        }
      }
      return val;
    }

    function parseUnary() {
      var nt = peek();
      if (nt && nt.t === 'op' && (nt.v === '+' || nt.v === '-')) {
        consume();
        var inner = parseUnary();
        return (nt.v === '-') ? -inner : inner;
      }
      return parsePower();
    }

    function parsePower() {
      var base = parsePostfix();
      var nt = peek();
      if (nt && nt.t === 'op' && (nt.v === '^' || nt.v === '**')) {
        consume();
        var expVal = parseUnary();
        return Math.pow(base, expVal);
      }
      return base;
    }

    function parsePostfix() {
      var val = parsePrimary();
      while (true) {
        var nt = peek();
        if (nt && nt.t === 'op' && nt.v === '!') {
          consume();
          val = factVal(val);
        } else {
          break;
        }
      }
      return val;
    }

    function parsePrimary() {
      var nt = peek();
      if (!nt) return NaN;
      if (nt.t === 'num') {
        consume();
        return nt.v;
      }
      if (nt.t === 'op' && nt.v === '(') {
        consume();
        var inner = parseExpr();
        var close = peek();
        if (!close || close.t !== 'op' || close.v !== ')') return NaN;
        consume();
        return inner;
      }
      if (nt.t === 'id') {
        consume();
        var rawName = nt.v;
        var lowName = rawName.toLowerCase();
        var after = peek();
        if (isKnownFn(lowName) && ((after && after.t === 'op' && after.v === '(') || lookupVar(rawName) === null)) {
          if (after && after.t === 'op' && after.v === '(') {
            consume();
            var args = [];
            var nextAfterOpen = peek();
            if (!(nextAfterOpen && nextAfterOpen.t === 'op' && nextAfterOpen.v === ')')) {
              args.push(parseExpr());
              while (true) {
                var sep = peek();
                if (sep && sep.t === 'op' && sep.v === ',') {
                  consume();
                  args.push(parseExpr());
                } else {
                  break;
                }
              }
            }
            var cp = peek();
            if (!cp || cp.t !== 'op' || cp.v !== ')') return NaN;
            consume();
            if (Object.prototype.hasOwnProperty.call(singleFns, lowName)) {
              return args.length === 1 ? singleFns[lowName](args[0]) : NaN;
            }
            return multiFns[lowName](args);
          }
          if (Object.prototype.hasOwnProperty.call(singleFns, lowName)) {
            var singleArg = parseUnary();
            return singleFns[lowName](singleArg);
          }
          return NaN;
        }
        var varVal = lookupVar(rawName);
        if (varVal !== null) return varVal;
        if (lowName === 'pi') return Math.PI;
        if (lowName === 'e') return Math.E;
        if (lowName === 'tau') return Math.PI * 2;
        return NaN;
      }
      return NaN;
    }

    try {
      var res = parseExpr();
      if (pos !== tokens.length) return NaN;
      return isFinite(res) ? res : NaN;
    } catch (_) {
      return NaN;
    }
  }

  window.NanoKit = {
    canvas: canvas,
    loop: loop,
    controls: controls,
    swipe: swipe,
    sfx: sfx,
    chart: chart,
    evalMath: evalMath,
    collide: collide,
    circleHit: circleHit,
    clamp: clamp,
    lerp: lerp,
    rand: rand,
    randInt: randInt,
    dist: dist,
    fmt: fmt,
    store: store
  };
})();"""

    /**
     * Upgrades standalone exported HTML that references `NanoKit` or `.nk-*` classes with a
     * fallback `:root` palette, [UTILITY_CSS], [STORAGE_AND_ERROR_SHIM_JS], and [NANOKIT_JS].
     * Leaves plain HTML untouched and is idempotent if `id="nanochat-nanokit"` is already present.
     */
    fun makeStandaloneExport(rawHtml: String): String {
        if (rawHtml.contains("id=\"nanochat-nanokit\"")) return rawHtml
        if (!NK_CLASS_OR_KIT_REGEX.containsMatchIn(rawHtml)) return rawHtml

        val injection = buildString {
            append("\n<style id=\"nanochat-export-theme\">\n")
            append(":root {\n")
            append("  color-scheme: dark;\n")
            append("  --bg: #0f172a;\n")
            append("  --surface: #1e293b;\n")
            append("  --surface-high: #334155;\n")
            append("  --text: #f8fafc;\n")
            append("  --muted: #94a3b8;\n")
            append("  --accent: #38bdf8;\n")
            append("  --accent-fg: #082f49;\n")
            append("  --border: #475569;\n")
            append("  --error: #f87171;\n")
            append("}\n")
            append("* { box-sizing: border-box; }\n")
            append("html, body { margin: 0; padding: 0; background: var(--bg); color: var(--text); ")
            append("font-family: system-ui, -apple-system, Roboto, sans-serif; }\n")
            append("body { padding: 12px; line-height: 1.4; }\n")
            append(UTILITY_CSS).append('\n')
            append("</style>\n")
            append("<script id=\"nanochat-shim\">").append(STORAGE_AND_ERROR_SHIM_JS).append("</script>\n")
            append("<script id=\"nanochat-nanokit\">").append(NANOKIT_JS).append("</script>\n")
        }

        val headMatch = HEAD_OPEN_REGEX.find(rawHtml)
        if (headMatch != null) {
            val insertAt = headMatch.range.last + 1
            return rawHtml.substring(0, insertAt) + injection + rawHtml.substring(insertAt)
        }

        val htmlMatch = HTML_OPEN_REGEX.find(rawHtml)
        if (htmlMatch != null) {
            val insertAt = htmlMatch.range.last + 1
            return rawHtml.substring(0, insertAt) + "<head>$injection</head>" + rawHtml.substring(insertAt)
        }

        return "<!DOCTYPE html><html><head>$injection</head><body>$rawHtml</body></html>"
    }
}
