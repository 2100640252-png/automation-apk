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
    SEARCH("搜索", "搜索关键词"),
    ASSISTANT_MESSAGE("助手消息", "助手消息内容")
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
    val path: List<Pair<Float, Float>> = emptyList(),
    /** 输入步模板：可填 {{recipient}} / {{message}}，助手消息执行时替换；空则填本分类文字。 */
    val inputTemplate: String = ""
) {
    fun describe(): String {
        val pos = when (action) {
            StepAction.SWIPE -> "(${pct(xFrac)},${pct(yFrac)})→(${pct(x2Frac)},${pct(y2Frac)})"
            StepAction.INPUT -> if (inputTemplate.isBlank()) "填入本分类文字" else "填入模板 $inputTemplate"
            StepAction.WAIT -> "${durationMs}ms"
            else -> "(${pct(xFrac)},${pct(yFrac)})"
        }
        return "$name · ${action.label} $pos"
    }

    private fun pct(v: Float): String = "${(v * 100).toInt()}%"
}

data class ScriptFolder(
    val id: Long,
    val name: String,
    val repeatCount: Int = 1
)

object CoordStore {
    private const val PREFS = "coord_store_v5"
    private const val KEY_LOG = "log"
    private const val KEY_LAST_RECOGNITION_DIAGNOSTIC = "last_recognition_diagnostic"
    private const val MAX_LOG_CHARS = 20000

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /**
     * 关键点位/文字/链接同步写入并回读校验。失败时写日志并返回 false，
     * 调用方和悬浮状态不得把内存中的新值冒充已经持久保存。
     */
    fun commitStringVerified(context: Context, key: String, value: String, label: String): Boolean {
        val committed = runCatching {
            prefs(context).edit().putString(key, value).commit()
        }.getOrDefault(false)
        val readBack = runCatching { prefs(context).getString(key, null) }.getOrNull()
        val ok = committed && readBack == value
        if (!ok) {
            appendLog(
                context,
                "记录保存失败：$label 同步写入${if (committed) "已提交但回读不一致" else "commit 返回 false"}" +
                    "（期望长度=${value.length}，实际长度=${readBack?.length ?: -1}）；下一步：检查应用存储后重试，未按已记录计"
            )
        }
        return ok
    }

    // ---------- 窗口 + 平台分类 ----------
    fun canonicalPlatform(platformLabel: String): String =
        PlatformRegistry.canonicalLabel(platformLabel)

    private fun platformKey(platformLabel: String): String {
        val canonical = canonicalPlatform(platformLabel)
        val pkg = PlatformRegistry.packageFor(canonical)
        return if (pkg.isNotBlank()) pkg.replace('.', '_') else canonical.replace(Regex("[^A-Za-z0-9_]"), "_")
    }

    fun scopeKey(category: CoordCategory, platformLabel: String): String =
        "${category.name}_${platformKey(platformLabel)}"

    fun scopeLabel(category: CoordCategory, platformLabel: String): String =
        "${category.label}/${canonicalPlatform(platformLabel)}"

    private fun defaultFolderId(category: CoordCategory, platformLabel: String): Long =
        10000L + (scopeKey(category, platformLabel).hashCode() and 0x3fffffff).toLong()

    private fun parseFolders(raw: String): MutableList<ScriptFolder> {
        val result = mutableListOf<ScriptFolder>()
        if (raw.isBlank()) return result
        runCatching {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                result.add(
                    ScriptFolder(
                        id = o.optLong("id", i.toLong()),
                        name = o.optString("name", "脚本夹${i + 1}"),
                        repeatCount = o.optInt("repeat", 1).coerceIn(1, 20)
                    )
                )
            }
        }
        return result
    }

    // ---------- 脚本夹（按窗口 + 平台分开） ----------
    fun folders(
        context: Context,
        category: CoordCategory,
        platformLabel: String = platform(context, category)
    ): MutableList<ScriptFolder> {
        val key = "folders_${scopeKey(category, platformLabel)}"
        val result = parseFolders(prefs(context).getString(key, "") ?: "")
        if (result.isNotEmpty()) return result

        val canonical = canonicalPlatform(platformLabel)
        val stored = canonicalPlatform(platform(context, category))
        val migratedKey = "scope_migrated_${category.name}"
        val alreadyMigrated = prefs(context).getBoolean(migratedKey, false)
        if (!alreadyMigrated && canonical == stored) {
            val legacyFolders = parseFolders(prefs(context).getString("folders_${category.name}", "") ?: "")
            if (legacyFolders.isNotEmpty()) {
                saveFolders(context, category, platformLabel, legacyFolders)
                val legacySelected = prefs(context).getLong(
                    "selected_folder_${category.name}",
                    legacyFolders.first().id
                )
                setSelectedFolderId(
                    context,
                    category,
                    if (legacyFolders.any { it.id == legacySelected }) legacySelected else legacyFolders.first().id,
                    platformLabel
                )
                prefs(context).edit().putBoolean(migratedKey, true).apply()
                return legacyFolders
            }
        }

        val defaultId = defaultFolderId(category, platformLabel)
        val folder = ScriptFolder(id = defaultId, name = "默认脚本夹", repeatCount = 1)
        result.add(folder)
        saveFolders(context, category, platformLabel, result)
        val legacySteps = if (!alreadyMigrated && canonical == stored) {
            prefs(context).getString("steps_${category.name}", "[]") ?: "[]"
        } else {
            "[]"
        }
        prefs(context).edit().putString("steps_folder_$defaultId", legacySteps).apply()
        setSelectedFolderId(context, category, defaultId, platformLabel)
        if (canonical == stored) {
            prefs(context).edit().putBoolean(migratedKey, true).apply()
        }
        return result
    }

    private fun saveFolders(
        context: Context,
        category: CoordCategory,
        platformLabel: String,
        folders: List<ScriptFolder>
    ) {
        val arr = JSONArray()
        folders.forEach { f ->
            arr.put(JSONObject().put("id", f.id).put("name", f.name).put("repeat", f.repeatCount))
        }
        prefs(context).edit().putString("folders_${scopeKey(category, platformLabel)}", arr.toString()).apply()
    }

    fun selectedFolderId(
        context: Context,
        category: CoordCategory,
        platformLabel: String = platform(context, category)
    ): Long {
        val list = folders(context, category, platformLabel)
        val id = prefs(context).getLong("selected_folder_${scopeKey(category, platformLabel)}", list.first().id)
        return if (list.any { it.id == id }) id else list.first().id
    }

    fun setSelectedFolderId(
        context: Context,
        category: CoordCategory,
        folderId: Long,
        platformLabel: String = platform(context, category)
    ) {
        prefs(context).edit().putLong("selected_folder_${scopeKey(category, platformLabel)}", folderId).apply()
    }

    fun selectedFolder(
        context: Context,
        category: CoordCategory,
        platformLabel: String = platform(context, category)
    ): ScriptFolder {
        val id = selectedFolderId(context, category, platformLabel)
        return folders(context, category, platformLabel).first { it.id == id }
    }

    fun createFolder(
        context: Context,
        category: CoordCategory,
        name: String,
        platformLabel: String = platform(context, category)
    ): ScriptFolder {
        val list = folders(context, category, platformLabel)
        val folder = ScriptFolder(id = newId(), name = name.ifBlank { "脚本夹${list.size + 1}" }, repeatCount = 1)
        list.add(folder)
        saveFolders(context, category, platformLabel, list)
        setSelectedFolderId(context, category, folder.id, platformLabel)
        return folder
    }

    fun renameFolder(
        context: Context,
        category: CoordCategory,
        folderId: Long,
        name: String,
        platformLabel: String = platform(context, category)
    ) {
        val list = folders(context, category, platformLabel).map {
            if (it.id == folderId) it.copy(name = name.ifBlank { it.name }) else it
        }
        saveFolders(context, category, platformLabel, list)
    }

    fun deleteFolder(
        context: Context,
        category: CoordCategory,
        folderId: Long,
        platformLabel: String = platform(context, category)
    ) {
        val list = folders(context, category, platformLabel)
        if (list.size <= 1) return
        val next = list.filter { it.id != folderId }
        saveFolders(context, category, platformLabel, next)
        prefs(context).edit().remove("steps_folder_$folderId").apply()
        if (selectedFolderId(context, category, platformLabel) == folderId) {
            setSelectedFolderId(context, category, next.first().id, platformLabel)
        }
    }

    fun setFolderRepeat(
        context: Context,
        category: CoordCategory,
        folderId: Long,
        repeat: Int,
        platformLabel: String = platform(context, category)
    ) {
        val list = folders(context, category, platformLabel).map {
            if (it.id == folderId) it.copy(repeatCount = repeat.coerceIn(1, 20)) else it
        }
        saveFolders(context, category, platformLabel, list)
    }

    /**
     * 枚举所有已保存脚本夹（不创建默认夹），供语义识别失败时跨夹找兜底点位。
     * 分类/平台从 scope key 还原；未知平台保留 key，解析器会写明拒绝原因。
     */
    fun allSavedPointSets(context: Context): List<SavedPointSet> {
        val all = prefs(context).all
        val result = mutableListOf<SavedPointSet>()
        for ((key, value) in all) {
            if (!key.startsWith("folders_") || value !is String) continue
            val scope = key.removePrefix("folders_")
            val categoryName = scope.substringBefore('_')
            val category = runCatching { CoordCategory.valueOf(categoryName) }.getOrNull() ?: continue
            val platformKey = scope.substringAfter('_', "")
            val platform = PlatformRegistry.platforms.firstOrNull {
                it.packageName.replace('.', '_') == platformKey
            }?.label ?: platformKey
            val folders = parseFolders(value)
            val selectedId = prefs(context).getLong("selected_folder_$scope", folders.firstOrNull()?.id ?: -1L)
            for (folder in folders) {
                result += SavedPointSet(
                    folderName = folder.name,
                    category = category,
                    platform = platform,
                    steps = loadFolderSteps(context, folder.id),
                    selected = folder.id == selectedId
                )
            }
        }
        return result
    }

    fun loadFolderSteps(context: Context, folderId: Long): MutableList<CoordStep> {
        val raw = prefs(context).getString("steps_folder_$folderId", "[]") ?: "[]"
        return parseSteps(raw)
    }

    fun saveFolderSteps(context: Context, folderId: Long, steps: List<CoordStep>): Boolean =
        commitStringVerified(context, "steps_folder_$folderId", stepsToJson(steps), "脚本夹点位")

    fun copyStepToClipboard(context: Context, step: CoordStep) {
        prefs(context).edit().putString("clipboard_step", stepsToJson(listOf(step))).apply()
    }

    fun pasteStepFromClipboard(context: Context, folderId: Long): Boolean {
        val raw = prefs(context).getString("clipboard_step", "") ?: ""
        if (raw.isBlank()) return false
        val copied = parseSteps(raw).firstOrNull() ?: return false
        val steps = loadFolderSteps(context, folderId)
        steps.add(copied.copy(id = newId()))
        saveFolderSteps(context, folderId, steps)
        return true
    }

    // ---------- 预定任务点位（每个预定任务独立保存） ----------
    fun loadScheduleSteps(context: Context, taskId: Long): MutableList<CoordStep> {
        val raw = prefs(context).getString("steps_schedule_$taskId", "[]") ?: "[]"
        return parseSteps(raw)
    }

    fun saveScheduleSteps(context: Context, taskId: Long, steps: List<CoordStep>): Boolean =
        commitStringVerified(context, "steps_schedule_$taskId", stepsToJson(steps), "预定任务点位")

    fun addScheduleStep(context: Context, taskId: Long, step: CoordStep): List<CoordStep> {
        val steps = loadScheduleSteps(context, taskId)
        steps.add(step)
        return if (saveScheduleSteps(context, taskId, steps)) steps else loadScheduleSteps(context, taskId)
    }

    fun nextScheduleDefaultName(context: Context, taskId: Long): String =
        "点${loadScheduleSteps(context, taskId).size + 1}"

    fun copyFolderStepsToSchedule(context: Context, taskId: Long, folderId: Long): Int {
        val copied = loadFolderSteps(context, folderId).map { it.copy(id = newId()) }
        saveScheduleSteps(context, taskId, copied)
        return copied.size
    }

    fun deleteScheduleSteps(context: Context, taskId: Long) {
        prefs(context).edit().remove("steps_schedule_$taskId").apply()
    }

    // ---------- 点位（当前窗口 + 平台的当前脚本夹） ----------
    fun loadSteps(
        context: Context,
        category: CoordCategory,
        platformLabel: String = platform(context, category)
    ): MutableList<CoordStep> {
        return loadFolderSteps(context, selectedFolderId(context, category, platformLabel))
    }

    private fun parseSteps(raw: String): MutableList<CoordStep> {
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
                        path = parsePath(o.optJSONArray("path")),
                        inputTemplate = o.optString("template", "")
                    )
                )
            }
        }
        return result
    }

    fun saveSteps(
        context: Context,
        category: CoordCategory,
        steps: List<CoordStep>,
        platformLabel: String = platform(context, category)
    ): Boolean = saveFolderSteps(context, selectedFolderId(context, category, platformLabel), steps)

    private fun stepsToJson(steps: List<CoordStep>): String {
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
                    .put("template", s.inputTemplate)
            )
        }
        return arr.toString()
    }

    fun addStep(
        context: Context,
        category: CoordCategory,
        step: CoordStep,
        platformLabel: String = platform(context, category)
    ): List<CoordStep> {
        val steps = loadSteps(context, category, platformLabel)
        steps.add(step)
        return if (saveSteps(context, category, steps, platformLabel)) {
            steps
        } else {
            loadSteps(context, category, platformLabel)
        }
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

    fun nextDefaultName(
        context: Context,
        category: CoordCategory,
        platformLabel: String = platform(context, category)
    ): String = "点${loadSteps(context, category, platformLabel).size + 1}"

    fun newId(): Long = System.nanoTime()

    // ---------- 分类文字 / 平台 / 链接（文字和链接也按窗口 + 平台分开） ----------
    fun text(
        context: Context,
        category: CoordCategory,
        platformLabel: String = platform(context, category)
    ): String {
        val key = "text_${scopeKey(category, platformLabel)}"
        if (!prefs(context).contains(key) &&
            canonicalPlatform(platformLabel) == canonicalPlatform(platform(context, category))
        ) {
            val legacy = prefs(context).getString("text_${category.name}", "") ?: ""
            prefs(context).edit().putString(key, legacy).apply()
            return legacy
        }
        return prefs(context).getString(key, "") ?: ""
    }

    fun setText(
        context: Context,
        category: CoordCategory,
        value: String,
        platformLabel: String = platform(context, category)
    ): Boolean = commitStringVerified(
        context,
        "text_${scopeKey(category, platformLabel)}",
        value,
        "${scopeLabel(category, platformLabel)}文字"
    )

    fun platform(context: Context, category: CoordCategory): String =
        prefs(context).getString("platform_${category.name}", "抖音") ?: "抖音"

    fun setPlatform(context: Context, category: CoordCategory, value: String) {
        prefs(context).edit().putString("platform_${category.name}", canonicalPlatform(value)).apply()
    }

    /** 顺序链接：填了前一个才出现下一个，下一个空着就结束，不固定条数。 */
    fun links(
        context: Context,
        category: CoordCategory,
        platformLabel: String = platform(context, category)
    ): MutableList<String> {
        val key = "links_${scopeKey(category, platformLabel)}"
        val raw = if (!prefs(context).contains(key) &&
            canonicalPlatform(platformLabel) == canonicalPlatform(platform(context, category))
        ) {
            val legacy = prefs(context).getString("links_${category.name}", "[]") ?: "[]"
            prefs(context).edit().putString(key, legacy).apply()
            legacy
        } else {
            prefs(context).getString(key, "[]") ?: "[]"
        }
        val result = mutableListOf<String>()
        runCatching {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) result.add(arr.optString(i, ""))
        }
        return result
    }

    fun setLinks(
        context: Context,
        category: CoordCategory,
        links: List<String>,
        platformLabel: String = platform(context, category)
    ) {
        val arr = JSONArray()
        links.forEach { arr.put(it) }
        commitStringVerified(
            context,
            "links_${scopeKey(category, platformLabel)}",
            arr.toString(),
            "${scopeLabel(category, platformLabel)}链接"
        )
    }

    fun currentLinkIndex(
        context: Context,
        category: CoordCategory,
        platformLabel: String = platform(context, category)
    ): Int {
        val key = "link_index_${scopeKey(category, platformLabel)}"
        if (!prefs(context).contains(key) &&
            canonicalPlatform(platformLabel) == canonicalPlatform(platform(context, category))
        ) {
            val legacy = prefs(context).getInt("link_index_${category.name}", 0)
            prefs(context).edit().putInt(key, legacy).apply()
            return legacy
        }
        return prefs(context).getInt(key, 0)
    }

    fun setCurrentLinkIndex(
        context: Context,
        category: CoordCategory,
        index: Int,
        platformLabel: String = platform(context, category)
    ) {
        prefs(context).edit().putInt("link_index_${scopeKey(category, platformLabel)}", index).apply()
    }

    fun currentLink(
        context: Context,
        category: CoordCategory,
        platformLabel: String = platform(context, category)
    ): String? {
        val list = links(context, category, platformLabel)
        if (list.isEmpty()) return null
        val index = currentLinkIndex(context, category, platformLabel).coerceIn(0, list.lastIndex)
        return list.getOrNull(index)?.takeIf { it.isNotBlank() }
            ?: list.firstOrNull { it.isNotBlank() }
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

    fun saveLastRecognitionDiagnostic(context: Context, diagnostic: String) {
        prefs(context).edit()
            .putString(KEY_LAST_RECOGNITION_DIAGNOSTIC, diagnostic.take(6000))
            .commit()
    }

    fun lastRecognitionDiagnostic(context: Context): String =
        prefs(context).getString(KEY_LAST_RECOGNITION_DIAGNOSTIC, "").orEmpty().trim()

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
