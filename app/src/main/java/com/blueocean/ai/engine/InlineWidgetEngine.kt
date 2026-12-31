package com.blueocean.ai.engine

import org.json.JSONArray
import org.json.JSONObject

data class WidgetMetricItem(val label: String, val value: String, val delta: String = "")
data class WidgetBarItem(val label: String, val value: Double, val displayValue: String = "")
data class WidgetTimelineStep(val timeLabel: String, val heading: String, val detail: String = "")
data class WidgetChecklistItem(val id: String, val text: String, val checked: Boolean = false)

sealed class InlineWidgetSpec {
    abstract val id: String
    abstract val title: String

    data class MetricGrid(
        override val id: String,
        override val title: String,
        val metrics: List<WidgetMetricItem>
    ) : InlineWidgetSpec()

    data class BarComparison(
        override val id: String,
        override val title: String,
        val unit: String = "",
        val bars: List<WidgetBarItem>
    ) : InlineWidgetSpec()

    data class TimelineSteps(
        override val id: String,
        override val title: String,
        val steps: List<WidgetTimelineStep>
    ) : InlineWidgetSpec()

    data class ActionChecklist(
        override val id: String,
        override val title: String,
        val items: List<WidgetChecklistItem>
    ) : InlineWidgetSpec()

    data class MiniCalc(
        override val id: String,
        override val title: String,
        val expression: String,
        val result: String,
        val formulaNote: String = ""
    ) : InlineWidgetSpec()
}

/**
 * Astra-style Intelligent Inline UI parser & serializer.
 * Extracts compact <blueocean_widget type="..." title="...">JSON</blueocean_widget> blocks
 * emitted by the model and strips malformed tags cleanly so raw JSON never leaks into chat prose.
 */
object InlineWidgetEngine {
    private val widgetTagRegex = Regex(
        """<blueocean_widget\s+([^>]*)>([\s\S]*?)</blueocean_widget>""",
        setOf(RegexOption.IGNORE_CASE)
    )
    private val unclosedWidgetTailRegex = Regex(
        """<blueocean_widget\b[\s\S]*$""",
        setOf(RegexOption.IGNORE_CASE)
    )
    private val attrRegex = Regex("(\\w+)\\s*=\\s*\"([^\"]*)\"")

    fun extractAndStrip(rawText: String, maxWidgets: Int = 2): Pair<String, List<InlineWidgetSpec>> {
        if (!rawText.contains("<blueocean_widget", ignoreCase = true)) {
            return rawText to emptyList()
        }
        val widgets = mutableListOf<InlineWidgetSpec>()
        var idx = 0
        val cleaned = widgetTagRegex.replace(rawText) { match ->
            if (widgets.size < maxWidgets) {
                val attrs = attrRegex.findAll(match.groupValues[1])
                    .associate { it.groupValues[1].lowercase() to it.groupValues[2].trim() }
                val type = attrs["type"].orEmpty().lowercase()
                val title = attrs["title"].orEmpty().ifBlank { "Summary" }
                val body = match.groupValues[2].trim()
                parseSingle(type, title, body, "w_${idx++}")?.let { widgets += it }
            }
            ""
        }.let { unclosedWidgetTailRegex.replace(it, "") }
            .replace(Regex("\n{3,}"), "\n\n").trim()
        return cleaned to widgets
    }

    private fun parseSingle(type: String, title: String, jsonBody: String, id: String): InlineWidgetSpec? {
        val obj = runCatching { JSONObject(jsonBody) }.getOrNull() ?: return null
        return when (type) {
            "metrics", "metric_grid" -> {
                val arr = obj.optJSONArray("metrics") ?: obj.optJSONArray("items") ?: return null
                val list = (0 until arr.length()).mapNotNull { i ->
                    val o = arr.optJSONObject(i) ?: return@mapNotNull null
                    val label = o.optString("label").trim()
                    val value = o.optString("value").trim()
                    if (label.isBlank() || value.isBlank()) null
                    else WidgetMetricItem(label, value, o.optString("delta").trim())
                }.take(8)
                if (list.isEmpty()) null else InlineWidgetSpec.MetricGrid(id, title, list)
            }
            "bars", "bar_comparison" -> {
                val arr = obj.optJSONArray("bars") ?: obj.optJSONArray("items") ?: return null
                val list = (0 until arr.length()).mapNotNull { i ->
                    val o = arr.optJSONObject(i) ?: return@mapNotNull null
                    val label = o.optString("label").trim()
                    val v = o.optDouble("value", Double.NaN)
                    if (label.isBlank() || v.isNaN()) null
                    else WidgetBarItem(label, v, o.optString("display").trim())
                }.take(8)
                if (list.isEmpty()) null else InlineWidgetSpec.BarComparison(id, title, obj.optString("unit").trim(), list)
            }
            "timeline", "timeline_steps" -> {
                val arr = obj.optJSONArray("steps") ?: obj.optJSONArray("items") ?: return null
                val list = (0 until arr.length()).mapNotNull { i ->
                    val o = arr.optJSONObject(i) ?: return@mapNotNull null
                    val heading = o.optString("heading").ifBlank { o.optString("title") }.trim()
                    if (heading.isBlank()) null
                    else WidgetTimelineStep(
                        timeLabel = o.optString("time").ifBlank { o.optString("step", "${i + 1}") }.trim(),
                        heading = heading,
                        detail = o.optString("detail").trim()
                    )
                }.take(8)
                if (list.isEmpty()) null else InlineWidgetSpec.TimelineSteps(id, title, list)
            }
            "checklist", "action_checklist" -> {
                val arr = obj.optJSONArray("items") ?: return null
                val list = (0 until arr.length()).mapNotNull { i ->
                    val item = arr.opt(i)
                    when (item) {
                        is String -> item.trim().takeIf { it.isNotBlank() }?.let { WidgetChecklistItem("c_$i", it, false) }
                        is JSONObject -> {
                            val text = item.optString("text").trim()
                            if (text.isBlank()) null else WidgetChecklistItem("c_$i", text, item.optBoolean("checked", false))
                        }
                        else -> null
                    }
                }.take(12)
                if (list.isEmpty()) null else InlineWidgetSpec.ActionChecklist(id, title, list)
            }
            "calc", "mini_calc" -> {
                val expr = obj.optString("expression").trim()
                val res = obj.optString("result").trim()
                if (expr.isBlank() || res.isBlank()) null
                else InlineWidgetSpec.MiniCalc(id, title, expr, res, obj.optString("note").trim())
            }
            else -> null
        }
    }

    fun toJson(widgets: List<InlineWidgetSpec>): String {
        val arr = JSONArray()
        for (w in widgets) {
            val o = JSONObject().put("id", w.id).put("title", w.title)
            when (w) {
                is InlineWidgetSpec.MetricGrid -> {
                    o.put("type", "metrics")
                    val mArr = JSONArray()
                    w.metrics.forEach { mArr.put(JSONObject().put("label", it.label).put("value", it.value).put("delta", it.delta)) }
                    o.put("metrics", mArr)
                }
                is InlineWidgetSpec.BarComparison -> {
                    o.put("type", "bars").put("unit", w.unit)
                    val bArr = JSONArray()
                    w.bars.forEach { bArr.put(JSONObject().put("label", it.label).put("value", it.value).put("display", it.displayValue)) }
                    o.put("bars", bArr)
                }
                is InlineWidgetSpec.TimelineSteps -> {
                    o.put("type", "timeline")
                    val sArr = JSONArray()
                    w.steps.forEach { sArr.put(JSONObject().put("time", it.timeLabel).put("heading", it.heading).put("detail", it.detail)) }
                    o.put("steps", sArr)
                }
                is InlineWidgetSpec.ActionChecklist -> {
                    o.put("type", "checklist")
                    val cArr = JSONArray()
                    w.items.forEach { cArr.put(JSONObject().put("text", it.text).put("checked", it.checked)) }
                    o.put("items", cArr)
                }
                is InlineWidgetSpec.MiniCalc -> {
                    o.put("type", "calc").put("expression", w.expression).put("result", w.result).put("note", w.formulaNote)
                }
            }
            arr.put(o)
        }
        return arr.toString()
    }
}
