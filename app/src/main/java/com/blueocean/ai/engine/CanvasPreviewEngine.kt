package com.blueocean.ai.engine

import com.blueocean.ai.search.WebSource
import org.json.JSONObject
import java.util.Locale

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
    val createdAtMs: Long = System.currentTimeMillis()
)

object CanvasPreviewEngine {

    private const val OFFLINE_CSP_META =
        "<meta http-equiv=\"Content-Security-Policy\" content=\"default-src 'none'; style-src 'unsafe-inline'; script-src 'unsafe-inline'; img-src data: blob:; font-src data:;\">"

    private val buildVerbRegex = Regex(
        "\\b(build|create|make|generate|design|render|draw|animate|visualize|visualise|plot|simulate|overlay|code|write)\\b",
        RegexOption.IGNORE_CASE
    )
    private val canvasNounRegex = Regex(
        "\\b(2d\\s+animation|animation|animated|canvas|interactive|map|flight\\s+path|trajectory|timeline|time\\s*scale|slider|slidable|chart|graph|dashboard|calculator|mini[- ]?app|web\\s*app|widget|simulator|simulation|game|diagram|svg|html5?|webpage|visualization|visualisation)\\b",
        RegexOption.IGNORE_CASE
    )
    private val mapIntentRegex = Regex(
        "\\b(map|overlay|flight|bomber|plane|aircraft|strike|route|track|trajectory|geo|country|coast|island|cuba|usa|united\\s+states|from\\s+where|came\\s+from)\\b",
        RegexOption.IGNORE_CASE
    )
    private val researchNeedRegex = Regex(
        "\\b(research|last\\s*night|lastnight|yesterday|today|tonight|this\\s+week|recent|latest|breaking|news|when\\s+and\\s+where|where\\s+.{1,28}\\s+came\\s+from|coordinates?|real[- ]?world|actual|historical|strike|event|happened)\\b",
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
    private val scriptBodyRegex = Regex("<script\\b[^>]*>([\\s\\S]*?)</script>", RegexOption.IGNORE_CASE)

    fun detectCanvasIntent(prompt: String): CanvasIntent {
        val trimmed = prompt.trim()
        if (trimmed.isBlank()) return CanvasIntent(false, CanvasKind.GENERIC_WEB, false)

        val hasBuild = buildVerbRegex.containsMatchIn(trimmed)
        val hasCanvasNoun = canvasNounRegex.containsMatchIn(trimmed)
        val hasMap = mapIntentRegex.containsMatchIn(trimmed)
        val isCanvas = (hasBuild && (hasCanvasNoun || hasMap)) ||
            Regex("\\b(2d\\s+animation|interactive\\s+(?:map|chart|timeline|app|calculator|game|visualization)|slidable\\s+time\\s*scale)\\b", RegexOption.IGNORE_CASE)
                .containsMatchIn(trimmed)

        if (!isCanvas) return CanvasIntent(false, CanvasKind.GENERIC_WEB, false)

        val kind = when {
            hasMap && (trimmed.contains("map", ignoreCase = true) ||
                trimmed.contains("cuba", ignoreCase = true) ||
                trimmed.contains("flight", ignoreCase = true) ||
                trimmed.contains("bomber", ignoreCase = true)) -> CanvasKind.MAP_TIMELINE
            Regex("\\b(chart|graph|plot|bar|line|pie|dashboard|trend)\\b", RegexOption.IGNORE_CASE).containsMatchIn(trimmed) ->
                CanvasKind.CHART
            Regex("\\b(calculator|converter|mortgage|tip\\s+calc|unit\\s+calc)\\b", RegexOption.IGNORE_CASE).containsMatchIn(trimmed) ->
                CanvasKind.CALCULATOR
            Regex("\\b(game|snake|tetris|pong|flappy|puzzle)\\b", RegexOption.IGNORE_CASE).containsMatchIn(trimmed) ->
                CanvasKind.GAME
            Regex("\\b(animat|simulat|orbit|particle|wave|physics)\\b", RegexOption.IGNORE_CASE).containsMatchIn(trimmed) ->
                CanvasKind.ANIMATION
            else -> CanvasKind.GENERIC_WEB
        }

        val theme = when {
            trimmed.contains("green", ignoreCase = true) -> "green"
            trimmed.contains("red", ignoreCase = true) -> "red"
            else -> "blue"
        }

        return CanvasIntent(
            isCanvasRequest = true,
            kind = kind,
            needsResearch = researchNeedRegex.containsMatchIn(trimmed),
            theme = theme,
            hasTimeSlider = timeSliderRegex.containsMatchIn(trimmed) || kind == CanvasKind.MAP_TIMELINE,
            title = inferTitle(trimmed, kind)
        )
    }

    fun buildCanvasPromptInstruction(intent: CanvasIntent): String =
        "Build a complete, self-contained single-file HTML5 app inside <blueocean_canvas title=\"${intent.title}\">...</blueocean_canvas>. " +
            "Use ZERO external CDN links or external images; use inline CSS + inline JS + <canvas> or <svg>. " +
            "Use a minimal ${intent.theme} dark aesthetic and include interactive controls" +
            (if (intent.hasTimeSlider) " including a working slidable time scale (<input type=\"range\">) with Play/Pause." else ".")

    fun extractHtmlFromModelOutput(rawText: String): String? {
        canvasTagRegex.find(rawText)?.groupValues?.getOrNull(2)?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        fileHtmlTagRegex.find(rawText)?.groupValues?.getOrNull(2)?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }

        fencedHtmlRegex.findAll(rawText).forEach { m ->
            val candidate = m.groupValues[1].trim()
            if (looksLikeMarkup(candidate)) return candidate
        }

        val docIdx = rawText.indexOf("<!DOCTYPE", ignoreCase = true).takeIf { it >= 0 }
            ?: rawText.indexOf("<html", ignoreCase = true).takeIf { it >= 0 }
        if (docIdx != null) {
            val slice = rawText.substring(docIdx)
            val endIdx = slice.indexOf("</html>", ignoreCase = true)
            return if (endIdx >= 0) slice.substring(0, endIdx + 7).trim() else slice.trim()
        }

        val canvasIdx = rawText.indexOf("<canvas", ignoreCase = true).takeIf { it >= 0 }
            ?: rawText.indexOf("<svg", ignoreCase = true).takeIf { it >= 0 }
        if (canvasIdx != null) {
            return rawText.substring(canvasIdx).trim()
        }
        return null
    }

    fun stripCanvasTagsForChatText(rawText: String): String {
        return rawText
            .replace(canvasTagRegex, "")
            .replace(fencedHtmlRegex) { m -> if (looksLikeMarkup(m.groupValues[1])) "" else m.value }
            .replace(Regex("\\n{3,}"), "\n\n")
            .trim()
    }

    fun sanitizeAndRepairHtml(rawHtml: String, title: String = "Interactive Canvas"): String {
        var html = rawHtml.trim()
            .replace(externalScriptRegex, "")
            .replace(externalLinkRegex, "")
            .replace(cssImportRegex, "")
            .replace(externalImgRegex, "$1data:image/gif;base64,R0lGODlhAQABAAAAACw=$2")

        val hasHtmlRoot = html.contains("<html", ignoreCase = true) || html.contains("<!doctype", ignoreCase = true)
        if (!hasHtmlRoot) {
            html = """
                <!DOCTYPE html>
                <html lang="en">
                <head>
                  <meta charset="UTF-8">
                  <meta name="viewport" content="width=device-width,initial-scale=1.0,maximum-scale=1.0,user-scalable=no">
                  <title>\${escapeHtml(title)}</title>
                  \$OFFLINE_CSP_META
                  <style>
                    * { box-sizing: border-box; }
                    html, body { margin: 0; padding: 0; width: 100%; height: 100%; background: #040B18; color: #E2F1FF; font-family: system-ui, -apple-system, sans-serif; overflow: hidden; }
                  </style>
                </head>
                <body>
                \$html
                </body>
                </html>
            """.trimIndent()
        }

        if (countOpenTag(html, "style") > countCloseTag(html, "style")) html += "\n</style>"
        if (countOpenTag(html, "script") > countCloseTag(html, "script")) html += "\n</script>"
        if (!html.contains("</body>", ignoreCase = true)) html += "\n</body>"
        if (!html.contains("</html>", ignoreCase = true)) html += "\n</html>"

        if (!html.contains("Content-Security-Policy", ignoreCase = true)) {
            val headClose = html.indexOf("</head>", ignoreCase = true)
            if (headClose >= 0) {
                html = html.substring(0, headClose) + "\n\$OFFLINE_CSP_META\n" + html.substring(headClose)
            } else {
                val htmlOpenEnd = html.indexOf('>', html.indexOf("<html", ignoreCase = true).coerceAtLeast(0))
                if (htmlOpenEnd >= 0) {
                    html = html.substring(0, htmlOpenEnd + 1) +
                        "\n<head><meta charset=\"UTF-8\"><meta name=\"viewport\" content=\"width=device-width,initial-scale=1.0\">\$OFFLINE_CSP_META</head>\n" +
                        html.substring(htmlOpenEnd + 1)
                }
            }
        }
        return html
    }

    fun isRenderableHtml(html: String): Boolean {
        val hasVisual = html.contains("<canvas", ignoreCase = true) ||
            html.contains("<svg", ignoreCase = true) ||
            (html.contains("<script", ignoreCase = true) && (html.contains("<input", ignoreCase = true) || html.contains("<button", ignoreCase = true)))
        if (!hasVisual) return false
        if (html.contains("<script", ignoreCase = true) && !hasBalancedDelimiters(extractScriptBodies(html))) {
            return false
        }
        return true
    }

    fun buildFallbackOrBestCanvas(
        rawModelOutput: String,
        userPrompt: String,
        sources: List<WebSource>
    ): CanvasPayload {
        val intent = detectCanvasIntent(userPrompt)
        val extracted = extractHtmlFromModelOutput(rawModelOutput)
        val sourceSummary = if (sources.isNotEmpty()) {
            "Sources: " + sources.take(3).joinToString(" · ") { it.domain }
        } else {
            "Illustrative offline preview (no verified live sources)"
        }

        if (extracted != null) {
            val repaired = sanitizeAndRepairHtml(extracted, intent.title)
            if (isRenderableHtml(repaired)) {
                return CanvasPayload(
                    id = "cv_\${System.currentTimeMillis()}",
                    title = intent.title,
                    kind = intent.kind,
                    html = repaired,
                    usedFallback = false,
                    sourceSummary = sourceSummary
                )
            }
        }

        val fallbackHtml = when (intent.kind) {
            CanvasKind.MAP_TIMELINE -> buildUsCubaMapTimelineHtml(intent.title, sources)
            CanvasKind.CHART -> buildOfflineChartHtml(intent.title, sourceSummary)
            else -> buildGenericInteractiveCanvasHtml(intent.title, userPrompt, sourceSummary)
        }
        return CanvasPayload(
            id = "cv_\${System.currentTimeMillis()}",
            title = intent.title,
            kind = intent.kind,
            html = sanitizeAndRepairHtml(fallbackHtml, intent.title),
            usedFallback = true,
            sourceSummary = sourceSummary
        )
    }

    fun toJson(payload: CanvasPayload): String = JSONObject().apply {
        put("id", payload.id)
        put("title", payload.title)
        put("kind", payload.kind.name)
        put("html", payload.html)
        put("usedFallback", payload.usedFallback)
        put("sourceSummary", payload.sourceSummary)
        put("createdAtMs", payload.createdAtMs)
    }.toString()

    fun fromJson(json: String): CanvasPayload? = runCatching {
        if (json.isBlank()) return@runCatching null
        val o = JSONObject(json)
        val html = o.optString("html")
        if (html.isBlank()) return@runCatching null
        CanvasPayload(
            id = o.optString("id", "cv_saved"),
            title = o.optString("title", "Interactive Canvas"),
            kind = runCatching { CanvasKind.valueOf(o.optString("kind")) }.getOrDefault(CanvasKind.GENERIC_WEB),
            html = html,
            usedFallback = o.optBoolean("usedFallback", false),
            sourceSummary = o.optString("sourceSummary", ""),
            createdAtMs = o.optLong("createdAtMs", 0L)
        )
    }.getOrNull()

    private fun looksLikeMarkup(s: String): Boolean =
        s.contains("<html", ignoreCase = true) ||
            s.contains("<!doctype", ignoreCase = true) ||
            s.contains("<canvas", ignoreCase = true) ||
            s.contains("<svg", ignoreCase = true) ||
            (s.contains("<div", ignoreCase = true) && s.contains("<script", ignoreCase = true))

    private fun inferTitle(prompt: String, kind: CanvasKind): String {
        val clean = prompt
            .replace(Regex("^(?:please\s+)?(?:build|create|make|generate|design|draw|animate|visualize)\s+(?:me\s+)?(?:a|an|the)?\s*", RegexOption.IGNORE_CASE), "")
            .replace(Regex("[.?!].*$"), "")
            .trim()
        return if (clean.length in 4..46) {
            clean.replaceFirstChar { it.uppercase() }
        } else {
            kind.label
        }
    }

    private fun countOpenTag(html: String, tag: String): Int =
        Regex("<\$tag\\b[^>]*>", RegexOption.IGNORE_CASE).findAll(html).count()

    private fun countCloseTag(html: String, tag: String): Int =
        Regex("</\$tag\\s*>", RegexOption.IGNORE_CASE).findAll(html).count()

    private fun extractScriptBodies(html: String): String =
        scriptBodyRegex.findAll(html).joinToString("\n") { it.groupValues[1] }

    private fun hasBalancedDelimiters(js: String): Boolean {
        var braces = 0
        var parens = 0
        var inSingle = false
        var inDouble = false
        var inTemplate = false
        var escaped = false
        for (c in js) {
            if (escaped) {
                escaped = false
                continue
            }
            if (c == '\\' && (inSingle || inDouble || inTemplate)) {
                escaped = true
                continue
            }
            when {
                inSingle -> if (c == '\'') inSingle = false
                inDouble -> if (c == '"') inDouble = false
                inTemplate -> if (c == '`') inTemplate = false
                c == '\'' -> inSingle = true
                c == '"' -> inDouble = true
                c == '`' -> inTemplate = true
                c == '{' -> braces++
                c == '}' -> {
                    braces--
                    if (braces < 0) return false
                }
                c == '(' -> parens++
                c == ')' -> {
                    parens--
                    if (parens < 0) return false
                }
            }
        }
        return braces == 0 && parens == 0 && !inSingle && !inDouble && !inTemplate
    }

    private fun escapeHtml(s: String): String = s
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")

    private fun escapeJs(s: String): String = s
        .replace("\\", "\\\\")
        .replace("\"", "\\\"")
        .replace("\n", " ")

    private data class AirbaseOrigin(
        val name: String,
        val code: String,
        val lon: Double,
        val lat: Double,
        val departMin: Int,
        val arriveMin: Int
    )

    private fun resolveOriginsFromSources(sources: List<WebSource>): Pair<List<AirbaseOrigin>, Boolean> {
        val corpus = sources.joinToString(" ") { "\${it.title} \${it.snippet} \${it.fullText}" }.lowercase(Locale.US)
        val catalog = listOf(
            AirbaseOrigin("Whiteman AFB, MO", "WHITEMAN", -93.55, 38.73, 0, 195),
            AirbaseOrigin("Barksdale AFB, LA", "BARKSDALE", -93.66, 32.50, 22, 180),
            AirbaseOrigin("Dyess AFB, TX", "DYESS", -99.85, 32.42, 12, 210),
            AirbaseOrigin("Minot AFB, ND", "MINOT", -101.36, 48.41, 0, 240),
            AirbaseOrigin("MacDill AFB, FL", "MACDILL", -82.52, 27.85, 70, 165),
            AirbaseOrigin("Homestead ARB, FL", "HOMESTEAD", -80.38, 25.49, 95, 160)
        )
        val matched = catalog.filter { corpus.contains(it.code.lowercase(Locale.US)) }
        return if (matched.isNotEmpty()) {
            matched to true
        } else {
            listOf(catalog[0], catalog[1], catalog[2], catalog[4]) to false
        }
    }

    private fun buildUsCubaMapTimelineHtml(title: String, sources: List<WebSource>): String {
        val (origins, verifiedBases) = resolveOriginsFromSources(sources)
        val badgeText = if (verifiedBases) "SOURCE-GROUNDED BASES" else "ILLUSTRATIVE / UNVERIFIED ROUTES"
        val originsJs = origins.joinToString(",") { o ->
            "{name:\"\${escapeJs(o.name)}\",code:\"\${escapeJs(o.code)}\",lon:\${o.lon},lat:\${o.lat},d:\${o.departMin},a:\${o.arriveMin}}"
        }
        val subtitle = if (sources.isNotEmpty()) {
            escapeHtml(sources.take(2).joinToString(" · ") { it.domain })
        } else {
            "No confirmed strike sources — showing illustrative corridor geometry"
        }

        return """
<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="UTF-8">
<meta name="viewport" content="width=device-width,initial-scale=1.0,maximum-scale=1.0,user-scalable=no">
<title>\${escapeHtml(title)}</title>
\$OFFLINE_CSP_META
<style>
  * { box-sizing: border-box; -webkit-tap-highlight-color: transparent; }
  html, body {
    margin: 0; padding: 0; width: 100%; height: 100%;
    background: #040B18; color: #E2F1FF;
    font-family: system-ui, -apple-system, sans-serif;
    overflow: hidden; display: flex; flex-direction: column;
  }
  .hud-top {
    display: flex; justify-content: space-between; align-items: center;
    padding: 10px 12px 6px; gap: 8px;
  }
  .title { font-size: 13px; font-weight: 600; color: #F1F5F9; letter-spacing: 0.1px; }
  .badge {
    font-size: 9px; font-weight: 700; letter-spacing: 0.5px;
    padding: 3px 7px; border-radius: 999px;
    color: #7DD3FC; border: 1px solid rgba(56,189,248,0.45);
    background: rgba(14,165,233,0.12); white-space: nowrap;
  }
  .stage { position: relative; flex: 1; min-height: 0; width: 100%; }
  canvas { display: block; width: 100%; height: 100%; touch-action: none; }
  .controls {
    padding: 8px 12px 10px;
    background: rgba(6,14,31,0.94);
    border-top: 1px solid rgba(56,189,248,0.22);
  }
  .row { display: flex; align-items: center; gap: 8px; }
  button {
    background: rgba(14,165,233,0.18); color: #7DD3FC;
    border: 1px solid rgba(56,189,248,0.4); border-radius: 8px;
    padding: 5px 10px; font-size: 11px; font-weight: 600;
  }
  input[type=range] { flex: 1; accent-color: #0EA5E9; height: 24px; margin: 0; }
  .time-readout {
    font-variant-numeric: tabular-nums; font-size: 11px; font-weight: 600;
    color: #7DD3FC; min-width: 58px; text-align: right;
  }
  .foot {
    margin-top: 4px; font-size: 9.5px; color: #64748B;
    white-space: nowrap; overflow: hidden; text-overflow: ellipsis;
  }
</style>
</head>
<body>
  <div class="hud-top">
    <div class="title">\${escapeHtml(title)}</div>
    <div class="badge">\$badgeText</div>
  </div>
  <div class="stage"><canvas id="mapCanvas"></canvas></div>
  <div class="controls">
    <div class="row">
      <button id="playBtn">Pause</button>
      <button id="speedBtn">1x</button>
      <input id="timeSlider" type="range" min="0" max="260" step="0.5" value="0" aria-label="Time scale">
      <div class="time-readout" id="timeReadout">T+00:00</div>
    </div>
    <div class="foot">\$subtitle</div>
  </div>
<script>
(function(){
  const canvas = document.getElementById('mapCanvas');
  const ctx = canvas.getContext('2d');
  const slider = document.getElementById('timeSlider');
  const playBtn = document.getElementById('playBtn');
  const speedBtn = document.getElementById('speedBtn');
  const readout = document.getElementById('timeReadout');

  const origins = [\$originsJs];
  const target = { name: "Havana / W. Cuba", lon: -82.36, lat: 23.11 };
  const MAX_T = 260;
  const speeds = [0.5, 1, 2, 4];
  let speedIdx = 1, t = 0, playing = true, lastTs = 0;

  const usPoly = [
    [-104,40],[-96,40.5],[-84,41],[-75,40],[-75.5,35.5],[-80.8,32.1],
    [-81.4,30.5],[-80.0,26.8],[-80.3,25.2],[-81.2,25.2],[-82.2,26.6],
    [-82.8,28.0],[-84.5,29.9],[-87.2,30.3],[-89.5,29.1],[-91.5,29.5],
    [-94.5,29.5],[-97.2,27.8],[-97.5,25.9],[-100.5,28.2],[-104,30.0]
  ];
  const cubaPoly = [
    [-84.95,21.9],[-83.7,22.8],[-82.3,23.15],[-80.8,23.05],[-79.3,22.5],
    [-77.9,21.6],[-76.1,20.9],[-74.15,20.25],[-74.6,19.95],[-76.2,19.9],
    [-77.7,20.2],[-78.9,21.0],[-80.5,22.05],[-82.0,22.4],[-83.9,21.85]
  ];
  const bahamas = [
    [[-78.9,26.6],[-77.6,26.5],[-77.8,26.2],[-78.9,26.4]],
    [[-77.9,25.1],[-77.2,25.0],[-77.4,24.1],[-78.1,24.3]]
  ];

  const LON_MIN = -104, LON_MAX = -72, LAT_MIN = 18.5, LAT_MAX = 41.5;

  function resize() {
    const r = canvas.parentElement.getBoundingClientRect();
    const dpr = Math.min(window.devicePixelRatio || 1, 2);
    canvas.width = Math.max(1, Math.floor(r.width * dpr));
    canvas.height = Math.max(1, Math.floor(r.height * dpr));
    ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
  }

  function proj(lon, lat, w, h) {
    return [((lon - LON_MIN) / (LON_MAX - LON_MIN)) * w, ((LAT_MAX - lat) / (LAT_MAX - LAT_MIN)) * h];
  }

  function drawRing(pts, w, h, fill, stroke) {
    ctx.beginPath();
    pts.forEach((p, i) => {
      const [x, y] = proj(p[0], p[1], w, h);
      if (i === 0) ctx.moveTo(x, y); else ctx.lineTo(x, y);
    });
    ctx.closePath();
    if (fill) { ctx.fillStyle = fill; ctx.fill(); }
    if (stroke) { ctx.strokeStyle = stroke; ctx.lineWidth = 1.1; ctx.stroke(); }
  }

  function quadPt(p0, p1, u) {
    const mx = (p0[0] + p1[0]) * 0.5 + (p1[1] - p0[1]) * 0.12;
    const my = (p0[1] + p1[1]) * 0.5 - Math.abs(p1[0] - p0[0]) * 0.10;
    const inv = 1 - u;
    return [inv*inv*p0[0] + 2*inv*u*mx + u*u*p1[0], inv*inv*p0[1] + 2*inv*u*my + u*u*p1[1]];
  }

  function drawPlane(x, y, ang) {
    ctx.save();
    ctx.translate(x, y);
    ctx.rotate(ang);
    ctx.fillStyle = '#E0F2FE';
    ctx.shadowColor = '#38BDF8';
    ctx.shadowBlur = 10;
    ctx.beginPath();
    ctx.moveTo(9, 0);
    ctx.lineTo(-4, -7);
    ctx.lineTo(-2, 0);
    ctx.lineTo(-4, 7);
    ctx.closePath();
    ctx.fill();
    ctx.restore();
  }

  function fmtTime(mins) {
    const h = Math.floor(mins / 60);
    const m = Math.floor(mins % 60);
    return 'T+' + String(h).padStart(2, '0') + ':' + String(m).padStart(2, '0');
  }

  function render() {
    const r = canvas.parentElement.getBoundingClientRect();
    const w = r.width, h = r.height;
    ctx.clearRect(0, 0, w, h);

    // Subtle minimal blue graticule
    ctx.strokeStyle = 'rgba(56,189,248,0.09)';
    ctx.lineWidth = 0.7;
    for (let lon = -100; lon <= -75; lon += 5) {
      const [x] = proj(lon, 25, w, h);
      ctx.beginPath(); ctx.moveTo(x, 0); ctx.lineTo(x, h); ctx.stroke();
    }
    for (let lat = 20; lat <= 40; lat += 5) {
      const [, y] = proj(-90, lat, w, h);
      ctx.beginPath(); ctx.moveTo(0, y); ctx.lineTo(w, y); ctx.stroke();
    }

    drawRing(usPoly, w, h, 'rgba(14,165,233,0.12)', 'rgba(56,189,248,0.42)');
    drawRing(cubaPoly, w, h, 'rgba(56,189,248,0.20)', 'rgba(125,211,252,0.72)');
    bahamas.forEach(b => drawRing(b, w, h, 'rgba(14,165,233,0.14)', 'rgba(56,189,248,0.35)'));

    const tgt = proj(target.lon, target.lat, w, h);
    let impactActive = false;

    origins.forEach((o) => {
      const p0 = proj(o.lon, o.lat, w, h);
      // Planned route dashed arc
      ctx.save();
      ctx.strokeStyle = 'rgba(56,189,248,0.22)';
      ctx.setLineDash([3, 4]);
      ctx.lineWidth = 1;
      ctx.beginPath();
      for (let s = 0; s <= 24; s++) {
        const pt = quadPt(p0, tgt, s / 24);
        if (s === 0) ctx.moveTo(pt[0], pt[1]); else ctx.lineTo(pt[0], pt[1]);
      }
      ctx.stroke();
      ctx.restore();

      // Origin marker
      ctx.fillStyle = '#38BDF8';
      ctx.beginPath(); ctx.arc(p0[0], p0[1], 3.2, 0, Math.PI * 2); ctx.fill();
      ctx.fillStyle = 'rgba(186,230,253,0.85)';
      ctx.font = '600 9px system-ui, sans-serif';
      ctx.fillText(o.code, p0[0] + 5, p0[1] - 4);

      const u = (t - o.d) / Math.max(1, (o.a - o.d));
      if (u >= 0 && u <= 1.0) {
        // Active contrail
        ctx.strokeStyle = 'rgba(125,211,252,0.85)';
        ctx.lineWidth = 1.8;
        ctx.beginPath();
        const steps = Math.max(4, Math.floor(u * 28));
        for (let s = 0; s <= steps; s++) {
          const pt = quadPt(p0, tgt, (s / steps) * u);
          if (s === 0) ctx.moveTo(pt[0], pt[1]); else ctx.lineTo(pt[0], pt[1]);
        }
        ctx.stroke();

        const cur = quadPt(p0, tgt, u);
        const prev = quadPt(p0, tgt, Math.max(0, u - 0.03));
        const ang = Math.atan2(cur[1] - prev[1], cur[0] - prev[0]);
        drawPlane(cur[0], cur[1], ang);
      }
      if (t >= o.a && t <= o.a + 35) {
        impactActive = true;
        const pulse = (t - o.a) / 35;
        ctx.strokeStyle = 'rgba(56,189,248,' + (1 - pulse).toFixed(2) + ')';
        ctx.lineWidth = 1.6;
        ctx.beginPath();
        ctx.arc(tgt[0], tgt[1], 4 + pulse * 26, 0, Math.PI * 2);
        ctx.stroke();
      }
    });

    // Target beacon
    ctx.fillStyle = impactActive ? '#E0F2FE' : '#0EA5E9';
    ctx.beginPath(); ctx.arc(tgt[0], tgt[1], 4, 0, Math.PI * 2); ctx.fill();
    ctx.fillStyle = '#7DD3FC';
    ctx.font = '700 9.5px system-ui, sans-serif';
    ctx.fillText('CUBA', tgt[0] + 7, tgt[1] + 3);

    readout.textContent = fmtTime(t);
    slider.value = String(t.toFixed(1));
  }

  function loop(ts) {
    if (!lastTs) lastTs = ts;
    const dt = Math.min(0.08, (ts - lastTs) / 1000);
    lastTs = ts;
    if (playing) {
      t += dt * 18 * speeds[speedIdx];
      if (t > MAX_T) t = 0;
    }
    render();
    requestAnimationFrame(loop);
  }

  slider.addEventListener('input', () => {
    t = parseFloat(slider.value) || 0;
    render();
  });
  playBtn.addEventListener('click', () => {
    playing = !playing;
    playBtn.textContent = playing ? 'Pause' : 'Play';
  });
  speedBtn.addEventListener('click', () => {
    speedIdx = (speedIdx + 1) % speeds.length;
    speedBtn.textContent = speeds[speedIdx] + 'x';
  });

  window.addEventListener('resize', resize);
  resize();
  requestAnimationFrame(loop);
})();
</script>
</body>
</html>
        """.trimIndent()
    }

    private fun buildOfflineChartHtml(title: String, sourceSummary: String): String = """
<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="UTF-8">
<meta name="viewport" content="width=device-width,initial-scale=1.0">
<title>\${escapeHtml(title)}</title>
\$OFFLINE_CSP_META
<style>
  html,body{margin:0;width:100%;height:100%;background:#040B18;color:#E2F1FF;font-family:system-ui,sans-serif;display:flex;flex-direction:column;overflow:hidden}
  .top{padding:10px 12px;font-size:13px;font-weight:600;display:flex;justify-content:space-between}
  .sub{font-size:10px;color:#7DD3FC}
  canvas{flex:1;width:100%;display:block}
</style>
</head>
<body>
  <div class="top"><span>\${escapeHtml(title)}</span><span class="sub">\${escapeHtml(sourceSummary)}</span></div>
  <canvas id="c"></canvas>
<script>
(function(){
  const c=document.getElementById('c'),ctx=c.getContext('2d');
  const vals=[24,42,38,65,58,82,91];
  function draw(){
    const r=c.getBoundingClientRect(),dpr=Math.min(window.devicePixelRatio||1,2);
    c.width=r.width*dpr;c.height=r.height*dpr;ctx.setTransform(dpr,0,0,dpr,0,0);
    const w=r.width,h=r.height,pad=24,bw=(w-pad*2)/vals.length;
    vals.forEach((v,i)=>{
      const bh=(v/100)*(h-pad*2),x=pad+i*bw+6,y=h-pad-bh;
      ctx.fillStyle='rgba(14,165,233,0.75)';
      ctx.fillRect(x,y,Math.max(8,bw-12),bh);
    });
  }
  window.addEventListener('resize',draw);draw();
})();
</script>
</body>
</html>
    """.trimIndent()

    private fun buildGenericInteractiveCanvasHtml(title: String, prompt: String, sourceSummary: String): String = """
<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="UTF-8">
<meta name="viewport" content="width=device-width,initial-scale=1.0">
<title>\${escapeHtml(title)}</title>
\$OFFLINE_CSP_META
<style>
  html,body{margin:0;width:100%;height:100%;background:#040B18;color:#E2F1FF;font-family:system-ui,sans-serif;display:flex;flex-direction:column;overflow:hidden}
  .hdr{padding:10px 12px 4px;font-size:13px;font-weight:600}
  .sub{padding:0 12px 6px;font-size:10px;color:#7DD3FC}
  canvas{flex:1;width:100%;display:block}
  .bar{display:flex;align-items:center;gap:8px;padding:8px 12px;background:rgba(6,14,31,0.92);border-top:1px solid rgba(56,189,248,0.2)}
  input[type=range]{flex:1;accent-color:#0EA5E9}
</style>
</head>
<body>
  <div class="hdr">\${escapeHtml(title)}</div>
  <div class="sub">\${escapeHtml(sourceSummary.ifBlank { prompt.take(64) })}</div>
  <canvas id="c"></canvas>
  <div class="bar"><span style="font-size:11px;color:#7DD3FC">Scale</span><input id="s" type="range" min="1" max="100" value="45"></div>
<script>
(function(){
  const c=document.getElementById('c'),ctx=c.getContext('2d'),s=document.getElementById('s');
  let phase=0;
  function render(){
    const r=c.getBoundingClientRect(),dpr=Math.min(window.devicePixelRatio||1,2);
    if(c.width!==Math.floor(r.width*dpr)){c.width=r.width*dpr;c.height=r.height*dpr;}
    ctx.setTransform(dpr,0,0,dpr,0,0);
    const w=r.width,h=r.height,amp=(parseFloat(s.value)||45)/100*(h*0.32);
    ctx.clearRect(0,0,w,h);
    ctx.strokeStyle='#38BDF8';ctx.lineWidth=2;ctx.beginPath();
    for(let x=0;x<=w;x+=4){
      const y=h*0.5+Math.sin(x*0.025+phase)*amp*Math.cos(x*0.008);
      if(x===0)ctx.moveTo(x,y);else ctx.lineTo(x,y);
    }
    ctx.stroke();
    phase+=0.04;
    requestAnimationFrame(render);
  }
  requestAnimationFrame(render);
})();
</script>
</body>
</html>
    """.trimIndent()
}
