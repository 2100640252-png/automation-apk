package com.automation.work

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 坐标点位存储（v5 坐标引擎）。
 *
 * 设计原则：软件不识别控件、不推断角色。每个点位只有坐标、顺序、动作类型和用户给的名字。
 * 点位按分类窗口分开存：评论归评论、视频发布归发布、搜索归搜索，互不混用。
 */
enum class CoordCategory(val label: String, val textLabel: String) {
    COMMENT("评论", "评论内容"),
    PUBLISH("视频发布", "发布文案"),
    SEARCH("搜索", "搜索关键词")
}

enum class StepAction(val label: String) {
    TAP("点击"),
    SWIPE("滑动"),
    LONG_PRESS("长按"),
    INPUT("输入文字"),
    WAIT("等待")
}

data class CoordStep(
    val id: Long,
    val name: String,
    val action: StepAction,
    val xFrac: Float = 0.5f,
    val yFrac: Float = 0.5f,
    val x2Frac: Float = 0.5f,
    val y2Frac: Float = 0.5f,
    val durationMs: Long = 0L,
    val delayAfterMs: Long = 900L,
    val path: List<Pair<Float, Float>> = emptyList()
) {
    fun describe(): String {
        val pos = when (action) {
            StepAction.SWIPE -> "(${pct(xFrac)},${pct(yFrac)})→(${pct(x2Frac)},${pct(y2Frac)})"
            StepAction.INPUT -> "填入本分类文字"
            StepAction.WAIT -> "${durationMs}ms"
            else -> "(${pct(xFrac)},${pct(yFrac)})"
        }
        return "$name · ${action.label} $pos"
    }

    private fun pct(v: Float): String = "${(v * 100).toInt()}%"
}

object CoordStore {
    private const val PREFS = "coord_store_v5"
    private const val KEY_LOG = "log"
    private const val MAX_LOG_CHARS = 20000

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    // ---------- 点位 ----------
    fun loadSteps(context: Context, category: CoordCategory): MutableList<CoordStep> {
        val raw = prefs(context).getString("steps_${category.name}", "[]") ?: "[]"
        val result = mutableListOf<CoordStep>()
        runCatching {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                result.add(
                    CoordStep(
                        id = o.optLong("id", i.toLong()),
                        name = o.optString("name", "点${i + 1}"),
                        action = runCatching { StepAction.valueOf(o.optString("action", "TAP")) }
                            .getOrDefault(StepAction.TAP),
                        xFrac = o.optDouble("x", 0.5).toFloat(),
                        yFrac = o.optDouble("y", 0.5).toFloat(),
                        x2Frac = o.optDouble("x2", 0.5).toFloat(),
                        y2Frac = o.optDouble("y2", 0.5).toFloat(),
                        durationMs = o.optLong("duration", 0L),
                        delayAfterMs = o.optLong("delay", 900L),
                        path = parsePath(o.optJSONArray("path"))
                    )
                )
            }
        }
        return result
    }

    fun saveSteps(context: Context, category: CoordCategory, steps: List<CoordStep>) {
        val arr = JSONArray()
        steps.forEach { s ->
            arr.put(
                JSONObject()
                    .put("id", s.id)
                    .put("name", s.name)
                    .put("action", s.action.name)
                    .put("x", s.xFrac.toDouble())
                    .put("y", s.yFrac.toDouble())
                    .put("x2", s.x2Frac.toDouble())
                    .put("y2", s.y2Frac.toDouble())
                    .put("duration", s.durationMs)
                    .put("delay", s.delayAfterMs)
                    .put("path", pathToJson(s.path))
            )
        }
        prefs(context).edit().putString("steps_${category.name}", arr.toString()).apply()
    }

    fun addStep(context: Context, category: CoordCategory, step: CoordStep): List<CoordStep> {
        val steps = loadSteps(context, category)
        steps.add(step)
        saveSteps(context, category, steps)
        return steps
    }

    private fun parsePath(arr: JSONArray?): List<Pair<Float, Float>> {
        if (arr == null) return emptyList()
        val result = mutableListOf<Pair<Float, Float>>()
        for (i in 0 until arr.length()) {
            val pair = arr.optJSONArray(i) ?: continue
            result.add(pair.optDouble(0, 0.5).toFloat() to pair.optDouble(1, 0.5).toFloat())
        }
        return result
    }

    private fun pathToJson(path: List<Pair<Float, Float>>): JSONArray {
        val arr = JSONArray()
        path.forEach { arr.put(JSONArray().put(it.first.toDouble()).put(it.second.toDouble())) }
        return arr
    }

    fun nextDefaultName(context: Context, category: CoordCategory): String =
        "点${loadSteps(context, category).size + 1}"

    fun newId(): Long = System.nanoTime()

    // ---------- 分类文字 / 平台 / 链接 ----------
    fun text(context: Context, category: CoordCategory): String =
        prefs(context).getString("text_${category.name}", "") ?: ""

    fun setText(context: Context, category: CoordCategory, value: String) {
        prefs(context).edit().putString("text_${category.name}", value).apply()
    }

    fun platform(context: Context, category: CoordCategory): String =
        prefs(context).getString("platform_${category.name}", "抖音") ?: "抖音"

    fun setPlatform(context: Context, category: CoordCategory, value: String) {
        prefs(context).edit().putString("platform_${category.name}", value).apply()
    }

    /** 顺序链接：填了前一个才出现下一个，下一个空着就结束，不固定条数。 */
    fun links(context: Context, category: CoordCategory): MutableList<String> {
        val raw = prefs(context).getString("links_${category.name}", "[]") ?: "[]"
        val result = mutableListOf<String>()
        runCatching {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) result.add(arr.optString(i, ""))
        }
        return result
    }

    fun setLinks(context: Context, category: CoordCategory, links: List<String>) {
        val arr = JSONArray()
        links.forEach { arr.put(it) }
        prefs(context).edit().putString("links_${category.name}", arr.toString()).apply()
    }

    fun currentLinkIndex(context: Context, category: CoordCategory): Int =
        prefs(context).getInt("link_index_${category.name}", 0)

    fun setCurrentLinkIndex(context: Context, category: CoordCategory, index: Int) {
        prefs(context).edit().putInt("link_index_${category.name}", index).apply()
    }

    // ---------- 日志 ----------
    fun appendLog(context: Context, line: String) {
        val time = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
        val old = prefs(context).getString(KEY_LOG, "") ?: ""
        val next = (old + "\n[$time] $line").takeLast(MAX_LOG_CHARS)
        prefs(context).edit().putString(KEY_LOG, next).apply()
    }

    fun readLog(context: Context): String =
        (prefs(context).getString(KEY_LOG, "") ?: "").trim()

    fun clearLog(context: Context) {
        prefs(context).edit().putString(KEY_LOG, "").apply()
    }
}


/** 全屏监控捕获到的原始触摸轨迹分类：只看轨迹和时长，不识别控件。 */
object GestureClassifier {
    fun classify(pointsPx: List<Pair<Float, Float>>, durationMs: Long, density: Float): StepAction {
        if (pointsPx.isEmpty()) return StepAction.TAP
        val first = pointsPx.first()
        var maxDist = 0f
        for (pt in pointsPx) {
            val dx = pt.first - first.first
            val dy = pt.second - first.second
            val d = kotlin.math.sqrt(dx * dx + dy * dy)
            if (d > maxDist) maxDist = d
        }
        val swipeThresholdPx = 36f * density
        val longPressMaxMovePx = 24f * density
        return when {
            maxDist >= swipeThresholdPx -> StepAction.SWIPE
            durationMs >= 550L && maxDist <= longPressMaxMovePx -> StepAction.LONG_PRESS
            else -> StepAction.TAP
        }
    }
}
