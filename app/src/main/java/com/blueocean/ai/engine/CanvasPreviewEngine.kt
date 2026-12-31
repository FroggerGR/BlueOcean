package com.blueocean.ai.engine

import com.blueocean.ai.search.WebSource
import org.json.JSONObject

enum class CanvasKind(val label: String) {
    MAP_TIMELINE("Interactive Map"),
    CHART("Interactive Chart"),
    ANIMATION("2D Animation"),
    CALCULATOR("Calculator"),
    GAME("Mini-Game"),
    GENERIC_WEB("Interactive Canvas")
}

data class CanvasIntent(
    val isCanvasRequest: Boolean,
    val kind: CanvasKind,
    val needsResearch: Boolean,
    val theme: String = "blue",
    val hasTimeSlider: Boolean = false,
    val title: String = "Interactive Canvas"
)

data class CanvasPayload(
    val id: String,
    val title: String,
    val kind: CanvasKind,
    val html: String,
    val usedFallback: Boolean = false,
    val sourceSummary: String = "",
    val createdAtMs: Long = System.currentTimeMillis(),
    val defectMessage: String? = null,
    val hasRenderableMarkup: Boolean = true
)

object CanvasPreviewEngine {

    const val JS_BRIDGE_NAME = "BlueOceanCanvasBridge"
    private const val KIT_MARKER_ATTR = "data-bo-kit=\"1\""

    private const val OFFLINE_CSP_META =
        "<meta http-equiv=\"Content-Security-Policy\" content=\"default-src 'none'; style-src 'unsafe-inline'; script-src 'unsafe-inline'; img-src data: blob:; font-src data:;\">"

    /**
     * General-purpose 100% offline JS runtime automatically injected before user scripts.
     * Contains ZERO hardcoded country polygons, airbases, charts, or topic-specific demos.
     */
    val BLUEOCEAN_CANVAS_KIT_JS: String = """
(function(){
  if (window.BO && window.BO.__ready) return;

  function ensureStyle() {
    if (document.getElementById('bo-kit-style')) return;
    var s = document.createElement('style');
    s.id = 'bo-kit-style';
    s.textContent = [
      '*{box-sizing:border-box;-webkit-tap-highlight-color:transparent;}',
      'html,body{margin:0;padding:0;width:100%;height:100%;background:#040B18;color:#E2F1FF;font-family:system-ui,-apple-system,sans-serif;overflow:hidden;display:flex;flex-direction:column;}',
      '.bo-hdr{display:flex;justify-content:space-between;align-items:center;padding:8px 12px;background:rgba(7,20,42,0.92);border-bottom:1px solid rgba(56,189,248,0.22);gap:8px;flex-shrink:0;}',
      '.bo-title{font-size:13px;font-weight:600;color:#F1F5F9;white-space:nowrap;overflow:hidden;text-overflow:ellipsis;}',
      '.bo-sub{font-size:10px;color:#7DD3FC;white-space:nowrap;overflow:hidden;text-overflow:ellipsis;margin-top:1px;}',
      '.bo-dock{display:flex;flex-direction:column;gap:6px;padding:8px 12px;background:rgba(6,14,31,0.95);border-top:1px solid rgba(56,189,248,0.22);flex-shrink:0;}',
      '.bo-row{display:flex;align-items:center;gap:8px;flex-wrap:wrap;}',
      '.bo-btn{background:rgba(14,165,233,0.18);color:#7DD3FC;border:1px solid rgba(56,189,248,0.42);border-radius:8px;padding:5px 10px;font-size:11px;font-weight:600;cursor:pointer;}',
      '.bo-btn:active{background:rgba(14,165,233,0.34);}',
      '.bo-slider-wrap{display:flex;align-items:center;gap:8px;flex:1;min-width:140px;}',
      '.bo-label{font-size:11px;color:#93C5FD;white-space:nowrap;}',
      '.bo-range{flex:1;accent-color:#0EA5E9;height:22px;margin:0;}',
      '.bo-readout{font-variant-numeric:tabular-nums;font-size:11px;font-weight:600;color:#7DD3FC;min-width:52px;text-align:right;}',
      '.bo-err-bar{position:fixed;left:8px;right:8px;bottom:8px;z-index:99999;background:rgba(69,10,10,0.94);border:1px solid rgba(248,113,113,0.65);border-radius:10px;padding:8px 10px;color:#FECACA;font-family:ui-monospace,monospace;font-size:11px;line-height:1.35;max-height:110px;overflow:auto;display:none;}',
      'canvas.bo-surface{display:block;flex:1;width:100%;height:100%;min-height:120px;touch-action:none;}'
    ].join('\n');
    (document.head || document.documentElement).appendChild(s);
  }

  function getDock() {
    ensureStyle();
    var dock = document.getElementById('bo-hud-dock');
    if (!dock) {
      dock = document.createElement('div');
      dock.id = 'bo-hud-dock';
      dock.className = 'bo-dock';
      (document.body || document.documentElement).appendChild(dock);
    }
    return dock;
  }

  function notifyAndroidError(message, detail) {
    try {
      var bridge = window.$JS_BRIDGE_NAME;
      if (bridge && typeof bridge.onJsError === 'function') {
        bridge.onJsError(String(message || 'Unknown JS error'), String(detail || ''));
      }
    } catch (_e) {}
  }

  function showErrorOverlay(message, detail) {
    ensureStyle();
    var bar = document.getElementById('bo-err-bar');
    if (!bar) {
      bar = document.createElement('div');
      bar.id = 'bo-err-bar';
      bar.className = 'bo-err-bar';
      (document.body || document.documentElement).appendChild(bar);
    }
    bar.style.display = 'block';
    bar.textContent = 'Runtime error: ' + String(message || 'Unknown error') + (detail ? ' (' + String(detail) + ')' : '');
    notifyAndroidError(message, detail);
  }

  var BO = {
    __ready: true,

    errorOverlay: {
      show: showErrorOverlay,
      clear: function() {
        var bar = document.getElementById('bo-err-bar');
        if (bar) {
          bar.style.display = 'none';
          bar.textContent = '';
        }
      },
      install: function() {
        if (window.__boErrInstalled) return;
        window.__boErrInstalled = true;
        window.addEventListener('error', function(ev) {
          var loc = (ev && ev.lineno) ? ('line ' + ev.lineno) : '';
          showErrorOverlay((ev && ev.message) || 'Script error', loc);
        });
        window.addEventListener('unhandledrejection', function(ev) {
          var r = ev && ev.reason;
          var msg = (r && r.message) ? r.message : String(r || 'Unhandled promise rejection');
          showErrorOverlay(msg, 'promise');
        });
      }
    },

    canvas: function(id) {
      ensureStyle();
      var el = typeof id === 'string' ? document.getElementById(id) : id;
      if (!el) {
        el = document.createElement('canvas');
        if (typeof id === 'string') el.id = id;
        (document.body || document.documentElement).appendChild(el);
      }
      el.classList.add('bo-surface');
      var ctx = el.getContext('2d');
      var state = {
        canvas: el,
        ctx: ctx,
        width: 0,
        height: 0,
        _raf: 0,
        _frameFn: null,
        _lastTs: 0,
        _resize: null,
        onFrame: function(fn) {
          state._frameFn = fn;
          if (!state._raf && typeof fn === 'function') {
            var tick = function(ts) {
              if (!state._lastTs) state._lastTs = ts;
              var dt = Math.min(0.08, Math.max(0, (ts - state._lastTs) / 1000));
              state._lastTs = ts;
              if (state._frameFn) {
                try {
                  state._frameFn(dt, ts / 1000, state);
                } catch (err) {
                  showErrorOverlay(err && err.message ? err.message : String(err), 'onFrame');
                  state._raf = 0;
                  return;
                }
              }
              state._raf = requestAnimationFrame(tick);
            };
            state._raf = requestAnimationFrame(tick);
          }
          return state;
        },
        destroy: function() {
          if (state._raf) cancelAnimationFrame(state._raf);
          state._raf = 0;
          if (state._resize) window.removeEventListener('resize', state._resize);
        }
      };

      function resize() {
        var r = el.getBoundingClientRect();
        var w = Math.max(1, r.width || (el.parentElement ? el.parentElement.clientWidth : window.innerWidth));
        var h = Math.max(1, r.height || (el.parentElement ? el.parentElement.clientHeight : 260));
        var dpr = Math.min(window.devicePixelRatio || 1, 2);
        el.width = Math.max(1, Math.floor(w * dpr));
        el.height = Math.max(1, Math.floor(h * dpr));
        if (ctx) ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
        state.width = w;
        state.height = h;
      }

      state._resize = resize;
      window.addEventListener('resize', resize);
      if (typeof ResizeObserver === 'function' && el.parentElement) {
        try { new ResizeObserver(resize).observe(el.parentElement); } catch (_e) {}
      }
      resize();
      return state;
    },

    ui: {
      header: function(title, subtitle) {
        ensureStyle();
        var existing = document.getElementById('bo-hdr');
        if (existing) existing.remove();
        var hdr = document.createElement('div');
        hdr.id = 'bo-hdr';
        hdr.className = 'bo-hdr';
        var left = document.createElement('div');
        left.style.minWidth = '0';
        var t = document.createElement('div');
        t.className = 'bo-title';
        t.textContent = title || '';
        left.appendChild(t);
        if (subtitle) {
          var sub = document.createElement('div');
          sub.className = 'bo-sub';
          sub.textContent = subtitle;
          left.appendChild(sub);
        }
        hdr.appendChild(left);
        var body = document.body || document.documentElement;
        body.insertBefore(hdr, body.firstChild);
        return hdr;
      },

      button: function(label, onClick) {
        var btn = document.createElement('button');
        btn.type = 'button';
        btn.className = 'bo-btn';
        btn.textContent = label || 'Action';
        if (typeof onClick === 'function') btn.addEventListener('click', onClick);
        getDock().appendChild(btn);
        return btn;
      },

      slider: function(label, opts) {
        var o = opts || {};
        var min = o.min != null ? o.min : 0;
        var max = o.max != null ? o.max : 100;
        var step = o.step != null ? o.step : 1;
        var val = o.value != null ? o.value : min;
        var fmt = typeof o.format === 'function' ? o.format : function(v) { return String(v); };

        var wrap = document.createElement('div');
        wrap.className = 'bo-slider-wrap';
        if (label) {
          var lbl = document.createElement('span');
          lbl.className = 'bo-label';
          lbl.textContent = label;
          wrap.appendChild(lbl);
        }
        var input = document.createElement('input');
        input.type = 'range';
        input.className = 'bo-range';
        input.min = String(min);
        input.max = String(max);
        input.step = String(step);
        input.value = String(val);

        var readout = document.createElement('span');
        readout.className = 'bo-readout';
        readout.textContent = fmt(val);

        input.addEventListener('input', function() {
          var num = parseFloat(input.value);
          readout.textContent = fmt(num);
          if (typeof o.onInput === 'function') o.onInput(num);
        });

        wrap.appendChild(input);
        wrap.appendChild(readout);
        getDock().appendChild(wrap);
        return {
          element: wrap,
          input: input,
          readout: readout,
          getValue: function() { return parseFloat(input.value); },
          setValue: function(v) {
            input.value = String(v);
            readout.textContent = fmt(v);
          }
        };
      },

      timeline: function(opts) {
        var o = opts || {};
        var duration = o.duration != null ? Math.max(0.1, o.duration) : 100;
        var speeds = Array.isArray(o.speeds) && o.speeds.length ? o.speeds : [0.5, 1, 2, 4];
        var speedIdx = speeds.indexOf(o.speed);
        if (speedIdx < 0) speedIdx = speeds.indexOf(1);
        if (speedIdx < 0) speedIdx = 0;

        var formatTime = typeof o.formatTime === 'function'
          ? o.formatTime
          : function(t) { return t.toFixed(1) + 's'; };
        var playing = o.autoplay !== false;
        var current = 0;

        var row = document.createElement('div');
        row.className = 'bo-row';

        var playBtn = BO.ui.button(playing ? 'Pause' : 'Play', function() {
          playing = !playing;
          playBtn.textContent = playing ? 'Pause' : 'Play';
        });
        var speedBtn = BO.ui.button(speeds[speedIdx] + 'x', function() {
          speedIdx = (speedIdx + 1) % speeds.length;
          speedBtn.textContent = speeds[speedIdx] + 'x';
        });

        var input = document.createElement('input');
        input.type = 'range';
        input.className = 'bo-range';
        input.min = '0';
        input.max = String(duration);
        input.step = String(o.step != null ? o.step : duration / 500);
        input.value = '0';

        var readout = document.createElement('span');
        readout.className = 'bo-readout';
        readout.textContent = formatTime(0);

        input.addEventListener('input', function() {
          current = Math.min(duration, Math.max(0, parseFloat(input.value) || 0));
          readout.textContent = formatTime(current);
          if (typeof o.onUpdate === 'function') o.onUpdate(current, current / duration);
        });

        row.appendChild(playBtn);
        row.appendChild(speedBtn);
        row.appendChild(input);
        row.appendChild(readout);
        getDock().appendChild(row);

        return {
          element: row,
          getTime: function() { return current; },
          getProgress: function() { return current / duration; },
          isPlaying: function() { return playing; },
          step: function(dt) {
            if (!playing) return current;
            current += dt * speeds[speedIdx] * (o.rate != null ? o.rate : 1);
            if (current >= duration) {
              if (o.loop === false) {
                current = duration;
                playing = false;
                playBtn.textContent = 'Play';
              } else {
                current = 0;
              }
            }
            input.value = String(current);
            readout.textContent = formatTime(current);
            if (typeof o.onUpdate === 'function') o.onUpdate(current, current / duration);
            return current;
          },
          setTime: function(t) {
            current = Math.min(duration, Math.max(0, t));
            input.value = String(current);
            readout.textContent = formatTime(current);
            if (typeof o.onUpdate === 'function') o.onUpdate(current, current / duration);
          }
        };
      }
    },

    draw: {
      grid: function(ctx, w, h, opts) {
        var o = opts || {};
        var step = Math.max(4, Math.abs(o.step || 40));
        ctx.save();
        ctx.strokeStyle = o.color || 'rgba(56,189,248,0.09)';
        ctx.lineWidth = o.lineWidth || 0.7;
        ctx.beginPath();
        for (var x = 0; x <= w; x += step) {
          ctx.moveTo(x, 0);
          ctx.lineTo(x, h);
        }
        for (var y = 0; y <= h; y += step) {
          ctx.moveTo(0, y);
          ctx.lineTo(w, y);
        }
        ctx.stroke();
        ctx.restore();
      },

      arc: function(ctx, p0, p1, progress, opts) {
        var o = opts || {};
        var uMax = progress != null ? Math.min(1, Math.max(0, progress)) : 1;
        var curve = o.curve != null ? o.curve : 0.16;
        var dx = p1[0] - p0[0];
        var dy = p1[1] - p0[1];
        var mx = (p0[0] + p1[0]) * 0.5 + dy * curve;
        var my = (p0[1] + p1[1]) * 0.5 - Math.abs(dx) * curve;
        var steps = Math.max(8, Math.floor((o.steps || 32) * uMax));
        function ptAt(u) {
          var inv = 1 - u;
          return [
            inv * inv * p0[0] + 2 * inv * u * mx + u * u * p1[0],
            inv * inv * p0[1] + 2 * inv * u * my + u * u * p1[1]
          ];
        }
        ctx.save();
        ctx.strokeStyle = o.color || '#38BDF8';
        ctx.lineWidth = o.lineWidth || 1.8;
        if (o.dashed) ctx.setLineDash(Array.isArray(o.dashed) ? o.dashed : [4, 4]);
        ctx.beginPath();
        for (var i = 0; i <= steps; i++) {
          var p = ptAt((i / steps) * uMax);
          if (i === 0) ctx.moveTo(p[0], p[1]); else ctx.lineTo(p[0], p[1]);
        }
        ctx.stroke();
        ctx.restore();
        var cur = ptAt(uMax);
        var prev = ptAt(Math.max(0, uMax - 0.02));
        return { x: cur[0], y: cur[1], angle: Math.atan2(cur[1] - prev[1], cur[0] - prev[0]) };
      },

      arrow: function(ctx, x, y, angle, opts) {
        var o = opts || {};
        var sz = o.size || 8;
        ctx.save();
        ctx.translate(x, y);
        ctx.rotate(angle || 0);
        ctx.fillStyle = o.color || '#E0F2FE';
        if (o.glow !== false) {
          ctx.shadowColor = o.glowColor || '#38BDF8';
          ctx.shadowBlur = o.glowBlur || 8;
        }
        ctx.beginPath();
        ctx.moveTo(sz, 0);
        ctx.lineTo(-sz * 0.55, -sz * 0.65);
        ctx.lineTo(-sz * 0.28, 0);
        ctx.lineTo(-sz * 0.55, sz * 0.65);
        ctx.closePath();
        ctx.fill();
        ctx.restore();
      },

      pulse: function(ctx, x, y, phase, opts) {
        var o = opts || {};
        var p = ((phase || 0) % 1 + 1) % 1;
        var r0 = o.minRadius || 4;
        var r1 = o.maxRadius || 28;
        ctx.save();
        ctx.strokeStyle = o.color || ('rgba(56,189,248,' + (1 - p).toFixed(2) + ')');
        ctx.lineWidth = o.lineWidth || 1.6;
        ctx.beginPath();
        ctx.arc(x, y, r0 + p * (r1 - r0), 0, Math.PI * 2);
        ctx.stroke();
        ctx.restore();
      },

      label: function(ctx, text, x, y, opts) {
        var o = opts || {};
        ctx.save();
        ctx.font = o.font || '600 10px system-ui, sans-serif';
        ctx.fillStyle = o.color || '#BAE6FD';
        ctx.textAlign = o.align || 'left';
        ctx.textBaseline = o.baseline || 'middle';
        ctx.fillText(String(text != null ? text : ''), x, y);
        ctx.restore();
      },

      polygon: function(ctx, pts, opts) {
        if (!Array.isArray(pts) || pts.length < 2) return;
        var o = opts || {};
        ctx.save();
        ctx.beginPath();
        for (var i = 0; i < pts.length; i++) {
          var p = pts[i];
          if (i === 0) ctx.moveTo(p[0], p[1]); else ctx.lineTo(p[0], p[1]);
        }
        if (o.close !== false) ctx.closePath();
        if (o.fill) { ctx.fillStyle = o.fill; ctx.fill(); }
        if (o.stroke) { ctx.strokeStyle = o.stroke; ctx.lineWidth = o.lineWidth || 1.1; ctx.stroke(); }
        ctx.restore();
      },

      sparkline: function(ctx, vals, rect, opts) {
        if (!Array.isArray(vals) || vals.length < 2) return;
        var r = rect || { x: 0, y: 0, w: 120, h: 40 };
        var o = opts || {};
        var min = o.min != null ? o.min : Math.min.apply(null, vals);
        var max = o.max != null ? o.max : Math.max.apply(null, vals);
        var span = Math.max(1e-6, max - min);
        ctx.save();
        ctx.strokeStyle = o.color || '#38BDF8';
        ctx.lineWidth = o.lineWidth || 1.8;
        ctx.beginPath();
        for (var i = 0; i < vals.length; i++) {
          var px = r.x + (i / (vals.length - 1)) * r.w;
          var py = r.y + r.h - ((vals[i] - min) / span) * r.h;
          if (i === 0) ctx.moveTo(px, py); else ctx.lineTo(px, py);
        }
        ctx.stroke();
        ctx.restore();
      }
    },

    geo: {
      project: function(lon, lat, bounds, w, h) {
        var b = bounds || { lonMin: -180, lonMax: 180, latMin: -85, latMax: 85 };
        var lonSpan = Math.max(1e-6, b.lonMax - b.lonMin);
        var latSpan = Math.max(1e-6, b.latMax - b.latMin);
        return [
          ((lon - b.lonMin) / lonSpan) * w,
          ((b.latMax - lat) / latSpan) * h
        ];
      },

      drawOutline: function(ctx, coords, bounds, w, h, opts) {
        if (!Array.isArray(coords) || coords.length < 2) return;
        var projected = [];
        for (var i = 0; i < coords.length; i++) {
          projected.push(BO.geo.project(coords[i][0], coords[i][1], bounds, w, h));
        }
        BO.draw.polygon(ctx, projected, opts);
      }
    }
  };

  BO.errorOverlay.install();
  window.BO = BO;
})();
    """.trimIndent()

    private val buildVerbRegex = Regex(
        "\\b(build|create|make|generate|design|render|draw|animate|visualize|visualise|plot|simulate|overlay|code|write)\\b",
        RegexOption.IGNORE_CASE
    )
    private val canvasNounRegex = Regex(
        "\\b(2d\\s+animation|animation|animated|canvas|interactive|map|flight\\s+path|trajectory|timeline|time\\s*scale|slider|slidable|chart|graph|dashboard|calculator|mini[- ]?app|web\\s*app|widget|simulator|simulation|game|diagram|illustration|svg|html5?|webpage|visualization|visualisation)\\b",
        RegexOption.IGNORE_CASE
    )
    private val mapIntentRegex = Regex(
        "\\b(map|overlay|flight|bomber|plane|aircraft|route|track|trajectory|geo|country|coast|island|region|coordinates?|latitude|longitude)\\b",
        RegexOption.IGNORE_CASE
    )
    private val researchNeedRegex = Regex(
        "\\b(research|last\\s*night|lastnight|yesterday|today|tonight|this\\s+week|recent|latest|breaking|news|when\\s+and\\s+where|where\\s+.{1,28}\\s+came\\s+from|coordinates?|real[- ]?world|actual|historical|event|happened)\\b",
        RegexOption.IGNORE_CASE
    )
    private val timeSliderRegex = Regex(
        "\\b(time\\s*scale|timeline|slider|slidable|scrub|scrubbable|playback|replay)\\b",
        RegexOption.IGNORE_CASE
    )

    private val canvasTagRegex = Regex(
        "<blueocean_canvas(?:\\s+title=\"([^\"]*)\")?\\s*>([\\s\\S]*?)</blueocean_canvas>",
        RegexOption.IGNORE_CASE
    )
    private val openCanvasTagRegex = Regex(
        "<blueocean_canvas(?:\\s+title=\"([^\"]*)\")?\\s*>([\\s\\S]*)$",
        RegexOption.IGNORE_CASE
    )
    private val fileHtmlTagRegex = Regex(
        "<blueocean_file\\s+name=\"([^\"]+\\.html?)\"\\s*>([\\s\\S]*?)</blueocean_file>",
        RegexOption.IGNORE_CASE
    )
    private val fencedHtmlRegex = Regex("```(?:html|htm|svg)?\\s*\\n([\\s\\S]*?)```", RegexOption.IGNORE_CASE)
    private val externalScriptRegex = Regex(
        "<script\\b[^>]*\\bsrc\\s*=\\s*[\"'](?:https?:)?//[^\"']+[\"'][^>]*>\\s*</script>",
        RegexOption.IGNORE_CASE
    )
    private val externalLinkRegex = Regex(
        "<link\\b[^>]*\\bhref\\s*=\\s*[\"'](?:https?:)?//[^\"']+[\"'][^>]*/?>",
        RegexOption.IGNORE_CASE
    )
    private val cssImportRegex = Regex("@import\\s+url\\([^)]*https?://[^)]*\\)\\s*;?", RegexOption.IGNORE_CASE)
    private val externalImgRegex = Regex(
        "(<img\\b[^>]*\\bsrc\\s*=\\s*[\"'])(?:https?:)?//[^\"']+([\"'][^>]*>)",
        RegexOption.IGNORE_CASE
    )
    private val scriptBodyRegex = Regex("<script\\b([^>]*)>([\\s\\S]*?)</script>", RegexOption.IGNORE_CASE)
    private val scriptOpenTagRegex = Regex("<script\\b[^>]*>", RegexOption.IGNORE_CASE)
    private val scriptCloseTagRegex = Regex("</script\\s*>", RegexOption.IGNORE_CASE)

    fun detectCanvasIntent(prompt: String): CanvasIntent {
        val trimmed = prompt.trim()
        if (trimmed.isBlank()) return CanvasIntent(false, CanvasKind.GENERIC_WEB, false)

        val hasBuild = buildVerbRegex.containsMatchIn(trimmed)
        val hasCanvasNoun = canvasNounRegex.containsMatchIn(trimmed)
        val hasMap = mapIntentRegex.containsMatchIn(trimmed)
        val isCanvas = (hasBuild && (hasCanvasNoun || hasMap)) ||
            Regex(
                "\\b(2d\\s+animation|interactive\\s+(?:map|chart|timeline|app|calculator|game|visualization|diagram|illustration)|slidable\\s+time\\s*scale)\\b",
                RegexOption.IGNORE_CASE
            ).containsMatchIn(trimmed)

        if (!isCanvas) return CanvasIntent(false, CanvasKind.GENERIC_WEB, false)

        val kind = when {
            hasMap && (trimmed.contains("map", ignoreCase = true) ||
                trimmed.contains("route", ignoreCase = true) ||
                trimmed.contains("trajectory", ignoreCase = true) ||
                trimmed.contains("flight", ignoreCase = true)) -> CanvasKind.MAP_TIMELINE
            Regex("\\b(chart|graph|plot|bar\\s+chart|line\\s+chart|dashboard)\\b", RegexOption.IGNORE_CASE)
                .containsMatchIn(trimmed) -> CanvasKind.CHART
            Regex("\\b(calculator|converter)\\b", RegexOption.IGNORE_CASE)
                .containsMatchIn(trimmed) -> CanvasKind.CALCULATOR
            Regex("\\b(game|arcade|pong|snake|tetris|flappy)\\b", RegexOption.IGNORE_CASE)
                .containsMatchIn(trimmed) -> CanvasKind.GAME
            Regex("\\b(2d|animation|animated|simulate|simulation|illustration|diagram)\\b", RegexOption.IGNORE_CASE)
                .containsMatchIn(trimmed) -> CanvasKind.ANIMATION
            else -> CanvasKind.GENERIC_WEB
        }

        val theme = when {
            trimmed.contains("blue", ignoreCase = true) -> "blue"
            trimmed.contains("green", ignoreCase = true) -> "green"
            trimmed.contains("amber", ignoreCase = true) || trimmed.contains("gold", ignoreCase = true) -> "amber"
            trimmed.contains("light", ignoreCase = true) -> "light"
            else -> "blue"
        }

        val title = inferTitle(trimmed, kind)
        return CanvasIntent(
            isCanvasRequest = true,
            kind = kind,
            needsResearch = researchNeedRegex.containsMatchIn(trimmed),
            theme = theme,
            hasTimeSlider = timeSliderRegex.containsMatchIn(trimmed) || kind == CanvasKind.MAP_TIMELINE,
            title = title
        )
    }

    private fun inferTitle(prompt: String, kind: CanvasKind): String {
        val cleaned = prompt
            .replace(Regex("^/swarm\\s+", RegexOption.IGNORE_CASE), "")
            .replace(Regex("^(?:please\\s+)?(?:build|create|make|generate|design|draw|animate|code|write)\\s+(?:me\\s+)?(?:a|an|the)?\\s*", RegexOption.IGNORE_CASE), "")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (cleaned.isBlank()) return kind.label
        val firstClause = cleaned.split(Regex("[.!?\\n]")).firstOrNull()?.trim().orEmpty()
        return firstClause.take(48).trimEnd(',', ';', ':').ifBlank { kind.label }
    }

    /**
     * Builds the from-scratch HTML5/Canvas/SVG/JS authoring prompt for BlueOcean's on-device LLM.
     * Exposes the injected offline `BO.*` runtime primitives without any topic-specific cheat sheets.
     */
    fun buildCanvasBuilderPrompt(
        userPrompt: String,
        factsBlock: String,
        intent: CanvasIntent
    ): String = buildString {
        appendLine("You are BlueOcean's offline Canvas & Program Builder.")
        appendLine("Write a complete, original, self-contained HTML5 + CSS + JS program from scratch for the user's request:")
        appendLine("USER REQUEST: $userPrompt")
        if (factsBlock.isNotBlank()) {
            appendLine()
            appendLine("VERIFIED RESEARCH FACTS (incorporate accurately; label any unverified details as illustrative):")
            appendLine(factsBlock.take(1800))
        }
        appendLine()
        appendLine("OUTPUT FORMAT (MANDATORY):")
        appendLine("- Output ONLY ONE tag block: <blueocean_canvas title=\"${intent.title}\">...complete HTML...</blueocean_canvas>")
        appendLine("- Zero external CDNs, scripts, fonts, or network fetches (100% offline WebView).")
        appendLine("- Mobile-first dark minimal ${intent.theme} palette (#040B18 background, #38BDF8/#7DD3FC accents) unless the user requested another theme.")
        if (intent.hasTimeSlider) {
            appendLine("- Include a working Play/Pause, speed toggle, and slidable timeline scrubber using BO.ui.timeline({...}).")
        }
        appendLine()
        appendLine("PRE-LOADED OFFLINE RUNTIME API (window.BO is already loaded before your <script>):")
        appendLine("- const stage = BO.canvas('c'); // responsive HiDPI 2D canvas -> { canvas, ctx, width, height, onFrame(fn) }")
        appendLine("  stage.onFrame((dt, t, s) => { /* draw with s.ctx, s.width, s.height */ });")
        appendLine("- BO.ui.header(title, subtitle)")
        appendLine("- BO.ui.slider(label, { min, max, value, step, format, onInput })")
        appendLine("- BO.ui.button(label, onClick)")
        appendLine("- const tl = BO.ui.timeline({ duration, speed, formatTime, onUpdate }); // call tl.step(dt) inside onFrame")
        appendLine("- BO.draw.grid(ctx, w, h, opts)")
        appendLine("- BO.draw.arc(ctx, p0, p1, progress, opts) // returns { x, y, angle }")
        appendLine("- BO.draw.arrow(ctx, x, y, angle, opts)")
        appendLine("- BO.draw.pulse(ctx, x, y, phase, opts)")
        appendLine("- BO.draw.label(ctx, text, x, y, opts)")
        appendLine("- BO.draw.polygon(ctx, pts, opts)")
        appendLine("- BO.draw.sparkline(ctx, vals, rect, opts)")
        appendLine("- BO.geo.project(lon, lat, bounds, w, h) // bounds={lonMin,lonMax,latMin,latMax} -> [x, y]")
        appendLine("- BO.geo.drawOutline(ctx, [[lon,lat],...], bounds, w, h, opts)")
        appendLine("You may use BO.* helpers, raw Canvas 2D, SVG, or interactive HTML/DOM freely. Close all tags, braces, and </blueocean_canvas> cleanly.")
    }

    /** Backward-compatible convenience wrapper. */
    fun buildCanvasPromptInstruction(intent: CanvasIntent): String =
        buildCanvasBuilderPrompt(intent.title, "", intent)

    /**
     * Builds a targeted 1-pass LLM self-repair / continuation prompt when `detectCodeDefects` finds an issue.
     */
    fun buildCanvasRepairPrompt(
        userPrompt: String,
        brokenDraft: String,
        defect: String,
        intent: CanvasIntent
    ): String = buildString {
        appendLine("Fix the HTML5/JS canvas program below so it compiles and renders cleanly offline.")
        appendLine("ORIGINAL REQUEST: $userPrompt")
        appendLine("DETECTED DEFECT: $defect")
        appendLine("RULES:")
        appendLine("- Return ONLY a complete, fixed <blueocean_canvas title=\"${intent.title}\">...complete HTML...</blueocean_canvas> block.")
        appendLine("- Ensure all <script>, braces {}, parentheses (), brackets [], and </blueocean_canvas> tags are balanced and closed.")
        appendLine("- Keep using window.BO.* offline helpers or raw Canvas/SVG/DOM; zero external URLs.")
        appendLine()
        appendLine("DRAFT TO REPAIR:")
        appendLine(brokenDraft.take(3500))
    }

    fun extractRawHtml(modelOutput: String): Pair<String?, String?> {
        canvasTagRegex.find(modelOutput)?.let { m ->
            val title = m.groupValues[1].trim().ifBlank { null }
            val html = m.groupValues[2].trim()
            if (html.isNotBlank()) return title to html
        }
        openCanvasTagRegex.find(modelOutput)?.let { m ->
            val title = m.groupValues[1].trim().ifBlank { null }
            val html = m.groupValues[2].trim()
            if (html.isNotBlank()) return title to html
        }
        fileHtmlTagRegex.find(modelOutput)?.let { m ->
            val title = m.groupValues[1].substringBeforeLast('.').replace('_', ' ').trim().ifBlank { null }
            val html = m.groupValues[2].trim()
            if (html.isNotBlank()) return title to html
        }
        fencedHtmlRegex.find(modelOutput)?.let { m ->
            val html = m.groupValues[1].trim()
            if (html.contains("<canvas", ignoreCase = true) ||
                html.contains("<svg", ignoreCase = true) ||
                html.contains("<html", ignoreCase = true) ||
                html.contains("<!doctype", ignoreCase = true) ||
                html.contains("<script", ignoreCase = true)
            ) {
                return null to html
            }
        }
        val trimmed = modelOutput.trim()
        if (trimmed.contains("<!doctype html", ignoreCase = true) ||
            (trimmed.contains("<html", ignoreCase = true) && trimmed.contains("<body", ignoreCase = true))
        ) {
            val start = trimmed.indexOf('<')
            return null to trimmed.substring(start)
        }
        return null to null
    }

    /**
     * Strips external CDN/network references, injects offline CSP + `BLUEOCEAN_CANVAS_KIT_JS`,
     * and performs minimal tag-closure syntax repair ONLY (never replacing the LLM's program with a fake demo).
     */
    fun sanitizeAndInjectKit(rawHtml: String, title: String = "Interactive Canvas"): String {
        var html = rawHtml.trim()
            .replace(externalScriptRegex, "")
            .replace(externalLinkRegex, "")
            .replace(cssImportRegex, "")
            .replace(externalImgRegex, "$1data:image/gif;base64,R0lGODlhAQABAIAAAAAAAP///ywAAAAAAQABAAACAUwAOw==$2")

        // Close unclosed <script> tag if truncated right before </script>
        val openScripts = scriptOpenTagRegex.findAll(html).count()
        val closeScripts = scriptCloseTagRegex.findAll(html).count()
        if (openScripts > closeScripts) {
            html += "\n</script>"
        }

        val kitTag = "<script $KIT_MARKER_ATTR>\n$BLUEOCEAN_CANVAS_KIT_JS\n</script>"
        val hasHtmlWrapper = html.contains("<html", ignoreCase = true) || html.contains("<!doctype", ignoreCase = true)

        if (!hasHtmlWrapper) {
            return """<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no">
$OFFLINE_CSP_META
<title>${escapeHtml(title)}</title>
$kitTag
</head>
<body>
$html
</body>
</html>"""
        }

        if (!Regex("<meta[^>]+http-equiv\\s*=\\s*[\"']Content-Security-Policy[\"']", RegexOption.IGNORE_CASE).containsMatchIn(html)) {
            val headMatch = Regex("<head[^>]*>", RegexOption.IGNORE_CASE).find(html)
            val htmlMatch = Regex("<html[^>]*>", RegexOption.IGNORE_CASE).find(html)
            val doctypeMatch = Regex("<!DOCTYPE[^>]*>", RegexOption.IGNORE_CASE).find(html)
            html = when {
                headMatch != null ->
                    html.replaceRange(headMatch.range, "${headMatch.value}\n$OFFLINE_CSP_META")
                htmlMatch != null ->
                    html.replaceRange(htmlMatch.range, "${htmlMatch.value}\n<head>\n$OFFLINE_CSP_META\n</head>")
                doctypeMatch != null ->
                    html.replaceRange(doctypeMatch.range, "${doctypeMatch.value}\n<head>\n$OFFLINE_CSP_META\n</head>")
                else -> "$OFFLINE_CSP_META\n$html"
            }
        }

        if (!html.contains(KIT_MARKER_ATTR)) {
            val closeHeadMatch = Regex("</head>", RegexOption.IGNORE_CASE).find(html)
            val bodyMatch = Regex("<body[^>]*>", RegexOption.IGNORE_CASE).find(html)
            html = when {
                closeHeadMatch != null ->
                    html.replaceRange(closeHeadMatch.range, "$kitTag\n${closeHeadMatch.value}")
                bodyMatch != null ->
                    html.replaceRange(bodyMatch.range, "${bodyMatch.value}\n$kitTag")
                else -> "$kitTag\n$html"
            }
        }

        if (!html.contains("</body>", ignoreCase = true) && html.contains("<body", ignoreCase = true)) {
            html += "\n</body>"
        }
        if (!html.contains("</html>", ignoreCase = true) && html.contains("<html", ignoreCase = true)) {
            html += "\n</html>"
        }

        return html
    }

    /** Backward-compatible alias for sanitizeAndInjectKit. */
    fun sanitizeOfflineHtml(rawHtml: String): String = sanitizeAndInjectKit(rawHtml)

    /**
     * Inspects raw LLM output or HTML and returns a specific actionable defect string if broken/truncated,
     * or `null` if the program is structurally valid and ready to render.
     */
    fun detectCodeDefects(rawModelOutputOrHtml: String): String? {
        if (rawModelOutputOrHtml.isBlank()) return "Empty model output: no HTML or canvas markup was generated."
        val (_, extracted) = extractRawHtml(rawModelOutputOrHtml)
        val html = (extracted ?: rawModelOutputOrHtml).trim()
        if (html.length < 40) return "Output too short (${html.length} chars) to be a complete interactive program."

        val hasVisualMarkup = html.contains("<canvas", ignoreCase = true) ||
            html.contains("BO.canvas", ignoreCase = false) ||
            html.contains("<svg", ignoreCase = true) ||
            html.contains("<input", ignoreCase = true) ||
            html.contains("<button", ignoreCase = true) ||
            html.contains("<div", ignoreCase = true)
        if (!hasVisualMarkup) {
            return "Missing renderable <canvas>, <svg>, BO.canvas(), or interactive DOM markup."
        }

        val openScripts = scriptOpenTagRegex.findAll(html).count()
        val closeScripts = scriptCloseTagRegex.findAll(html).count()
        if (openScripts > closeScripts) {
            return "Truncated <script> block: missing closing </script> tag."
        }

        val userScripts = scriptBodyRegex.findAll(html)
            .filterNot { it.groupValues[1].contains("data-bo-kit") }
            .map { it.groupValues[2] }
            .toList()

        for (js in userScripts) {
            val balanceDefect = checkDelimiterBalance(js)
            if (balanceDefect != null) return balanceDefect
        }
        return null
    }

    fun isRenderableHtml(html: String): Boolean = detectCodeDefects(html) == null

    /**
     * Builds a `CanvasPayload` strictly from the LLM's own from-scratch code.
     * NEVER substitutes a pre-programmed topic map, fake chart, or canned sine-wave demo.
     * Returns `null` when the model produced no renderable HTML at all, or a payload with
     * `hasRenderableMarkup = false` + `defectMessage` when syntax defects remain after repair.
     */
    fun buildFromScratchCanvas(
        rawModelOutput: String,
        userPrompt: String,
        sources: List<WebSource> = emptyList()
    ): CanvasPayload? {
        val intent = detectCanvasIntent(userPrompt)
        val (extractedTitle, extractedHtml) = extractRawHtml(rawModelOutput)
        val title = extractedTitle ?: intent.title
        val sourceSummary = if (sources.isNotEmpty()) {
            "Grounded in ${sources.size} live web source(s)."
        } else {
            "Generated from scratch offline."
        }

        if (extractedHtml.isNullOrBlank()) {
            return null
        }

        val defect = detectCodeDefects(extractedHtml)
        val injectedHtml = sanitizeAndInjectKit(extractedHtml, title)

        return CanvasPayload(
            id = "canvas_${System.currentTimeMillis()}",
            title = title,
            kind = intent.kind,
            html = injectedHtml,
            usedFallback = false,
            sourceSummary = sourceSummary,
            defectMessage = defect,
            hasRenderableMarkup = defect == null
        )
    }

    fun stripCanvasTagsForChatText(rawText: String): String {
        return rawText
            .replace(canvasTagRegex, "")
            .replace(openCanvasTagRegex, "")
            .replace(fileHtmlTagRegex, "")
            .replace(Regex("<blueocean_canvas\\b[\\s\\S]*$", RegexOption.IGNORE_CASE), "")
            .replace(Regex("```(?:html|htm|svg)\\s*\\n[\\s\\S]*?```", RegexOption.IGNORE_CASE), "")
            .replace(Regex("\\n{3,}"), "\n\n")
            .trim()
    }

    fun toJson(payload: CanvasPayload): String {
        return JSONObject().apply {
            put("id", payload.id)
            put("title", payload.title)
            put("kind", payload.kind.name)
            put("html", payload.html)
            put("usedFallback", payload.usedFallback)
            put("sourceSummary", payload.sourceSummary)
            put("createdAtMs", payload.createdAtMs)
            if (payload.defectMessage != null) put("defectMessage", payload.defectMessage)
            put("hasRenderableMarkup", payload.hasRenderableMarkup)
        }.toString()
    }

    fun fromJson(raw: String?): CanvasPayload? {
        if (raw.isNullOrBlank()) return null
        return runCatching {
            val obj = JSONObject(raw)
            val kind = runCatching { CanvasKind.valueOf(obj.optString("kind", CanvasKind.GENERIC_WEB.name)) }
                .getOrDefault(CanvasKind.GENERIC_WEB)
            val html = obj.optString("html", "")
            if (html.isBlank()) return null
            CanvasPayload(
                id = obj.optString("id", "canvas_${System.currentTimeMillis()}"),
                title = obj.optString("title", kind.label),
                kind = kind,
                html = html,
                usedFallback = obj.optBoolean("usedFallback", false),
                sourceSummary = obj.optString("sourceSummary", ""),
                createdAtMs = obj.optLong("createdAtMs", System.currentTimeMillis()),
                defectMessage = obj.optString("defectMessage", "").ifBlank { null },
                hasRenderableMarkup = obj.optBoolean("hasRenderableMarkup", true)
            )
        }.getOrNull()
    }

    /**
     * Balanced-delimiter checker for JS that respects string literals (`'`, `"`, `` ` ``),
     * single-line comments (`//`), and block comments (`/* ... */`).
     */
    private fun checkDelimiterBalance(js: String): String? {
        var braces = 0
        var parens = 0
        var brackets = 0
        var inSingle = false
        var inDouble = false
        var inBacktick = false
        var inLineComment = false
        var inBlockComment = false
        var escaped = false

        var i = 0
        while (i < js.length) {
            val ch = js[i]
            val next = if (i + 1 < js.length) js[i + 1] else '\u0000'

            if (inLineComment) {
                if (ch == '\n') inLineComment = false
                i++
                continue
            }
            if (inBlockComment) {
                if (ch == '*' && next == '/') {
                    inBlockComment = false
                    i += 2
                    continue
                }
                i++
                continue
            }
            if (escaped) {
                escaped = false
                i++
                continue
            }
            if (inSingle) {
                if (ch == '\\') escaped = true else if (ch == '\'') inSingle = false
                i++
                continue
            }
            if (inDouble) {
                if (ch == '\\') escaped = true else if (ch == '"') inDouble = false
                i++
                continue
            }
            if (inBacktick) {
                if (ch == '\\') escaped = true else if (ch == '`') inBacktick = false
                i++
                continue
            }

            if (ch == '/' && next == '/') {
                inLineComment = true
                i += 2
                continue
            }
            if (ch == '/' && next == '*') {
                inBlockComment = true
                i += 2
                continue
            }

            when (ch) {
                '\'' -> inSingle = true
                '"' -> inDouble = true
                '`' -> inBacktick = true
                '{' -> braces++
                '}' -> {
                    braces--
                    if (braces < 0) return "Unbalanced JS syntax: unexpected closing '}'."
                }
                '(' -> parens++
                ')' -> {
                    parens--
                    if (parens < 0) return "Unbalanced JS syntax: unexpected closing ')'."
                }
                '[' -> brackets++
                ']' -> {
                    brackets--
                    if (brackets < 0) return "Unbalanced JS syntax: unexpected closing ']'."
                }
            }
            i++
        }

        if (inSingle || inDouble || inBacktick) return "Unclosed string literal in <script>."
        if (inBlockComment) return "Unclosed /* block comment in <script>."
        if (braces != 0) return "Unbalanced JS braces: $braces unclosed '{'."
        if (parens != 0) return "Unbalanced JS parentheses: $parens unclosed '('."
        if (brackets != 0) return "Unbalanced JS brackets: $brackets unclosed '['."
        return null
    }

    private fun escapeHtml(s: String): String =
        s.replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
}
