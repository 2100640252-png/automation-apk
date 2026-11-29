package com.automation.work

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * 语义点位记忆：点位不只是坐标，还保存角色、用户命名、节点签名和前后窗口证据。
 * 坐标存屏幕比例（0~1）。执行时先按签名找控件，找不到再按坐标点，并验证期望转换。
 */
object PointStore {

    private const val PREFS = "tap_points"
    private const val KEY_SEMANTIC = "semantic_points_json"
    private const val KEY_LOOP_PREFIX = "semantic_loop_"
    private const val KEY_MEMORY_STEPS = "memory_steps_json"

    const val CONTEXT_COMMENT = "COMMENT"
    const val CONTEXT_TOPIC_SEARCH = "TOPIC_SEARCH"
    const val CONTEXT_VIDEO_PUBLISH = "VIDEO_PUBLISH"

    val memoryContexts: List<String> = listOf(CONTEXT_COMMENT, CONTEXT_TOPIC_SEARCH, CONTEXT_VIDEO_PUBLISH)

    const val ACTION_TAP = "TAP"
    const val ACTION_FOCUS_INPUT = "FOCUS_INPUT"
    const val ACTION_INPUT_TEXT = "INPUT_TEXT"
    const val ACTION_INPUT_TOPIC = "INPUT_TOPIC"
    const val ACTION_INPUT_CAPTION = "INPUT_CAPTION"
    const val ACTION_OPEN_VIDEO = "OPEN_VIDEO"
    const val ACTION_RECORD_LINK = "RECORD_LINK"
    const val ACTION_VERIFY_RESULTS = "VERIFY_RESULTS"
    const val ACTION_VERIFY_SEND_SUCCESS = "VERIFY_SEND_SUCCESS"
    const val ACTION_VERIFY_PUBLISH_SUCCESS = "VERIFY_PUBLISH_SUCCESS"

    // 兼容旧版 kind 名称；新代码统一使用语义角色。
    const val KIND_COMMENT = "comment"
    const val KIND_SEND = "send"

    const val ROLE_COMMENT_ENTRY = "COMMENT_ENTRY"
    const val ROLE_COMMENT_INPUT = "COMMENT_INPUT"
    const val ROLE_COMMENT_TEXT = "COMMENT_TEXT"
    const val ROLE_SEND = "SEND"
    const val ROLE_SEARCH_BOX = "SEARCH_BOX"
    const val ROLE_SEARCH_SUBMIT = "SEARCH_SUBMIT"
    const val ROLE_VIDEO_RESULT = "VIDEO_RESULT"
    const val ROLE_PUBLISH_ENTRY = "PUBLISH_ENTRY"
    const val ROLE_MEDIA_SELECT = "MEDIA_SELECT"
    const val ROLE_CAPTION_INPUT = "CAPTION_INPUT"
    const val ROLE_PUBLISH_NEXT = "PUBLISH_NEXT"
    const val ROLE_PUBLISH_SUBMIT = "PUBLISH_SUBMIT"
    const val ROLE_CUSTOM = "CUSTOM"

    val roles: List<String> = listOf(
        ROLE_COMMENT_ENTRY,
        ROLE_COMMENT_INPUT,
        ROLE_COMMENT_TEXT,
        ROLE_SEND,
        ROLE_SEARCH_BOX,
        ROLE_SEARCH_SUBMIT,
        ROLE_VIDEO_RESULT,
        ROLE_PUBLISH_ENTRY,
        ROLE_MEDIA_SELECT,
        ROLE_CAPTION_INPUT,
        ROLE_PUBLISH_NEXT,
        ROLE_PUBLISH_SUBMIT,
        ROLE_CUSTOM
    )

    data class TapPoint(val x: Float, val y: Float)

    data class SemanticPoint(
        val platform: String,
        val packageName: String,
        val role: String,
        val label: String,
        val x: Float,
        val y: Float,
        val nodeSignature: String,
        val beforeSignature: String,
        val afterSignature: String,
        val expectedTransition: String,
        val confidence: Int,
        val updatedAt: Long
    )

    data class LoopConfig(
        val roles: List<String> = emptyList(),
        val rounds: Int = 1,
        val intervalSeconds: Int = 2
    )

    data class MemoryStep(
        val id: Long = 0L,
        val platform: String,
        val packageName: String,
        val context: String,
        val order: Int = 0,
        val markerNumber: Int = 0,
        val actionType: String,
        val role: String,
        val label: String,
        val x: Float,
        val y: Float,
        val nodeSignature: String,
        val beforeSignature: String,
        val afterSignature: String,
        val trigger: String,
        val triggerResult: String = "TRIGGERED",
        val triggerReason: String = "真实触发已验证",
        val expectedTransition: String,
        val confidence: Int,
        val confirmed: Boolean,
        val selectorText: String = "",
        val selectorDesc: String = "",
        val selectorViewId: String = "",
        val selectorClass: String = "",
        val selectorDepth: Int = -1,
        val selectorIndex: Int = -1,
        val selectorParent: String = "",
        val afterSelector: String = "",
        val createdAt: Long = System.currentTimeMillis(),
        val updatedAt: Long = System.currentTimeMillis()
    )

    fun contextDisplayName(context: String): String {
        return when (normalizeMemoryContext(context)) {
            CONTEXT_COMMENT -> "评论记忆"
            CONTEXT_TOPIC_SEARCH -> "话题搜索记忆"
            CONTEXT_VIDEO_PUBLISH -> "视频发布记忆"
            else -> context
        }
    }

    fun normalizeMemoryContext(context: String): String {
        return when (context.trim().uppercase()) {
            CONTEXT_TOPIC_SEARCH, "TOPIC", "SEARCH", "RESEARCH" -> CONTEXT_TOPIC_SEARCH
            CONTEXT_VIDEO_PUBLISH, "VIDEO", "PUBLISH" -> CONTEXT_VIDEO_PUBLISH
            else -> CONTEXT_COMMENT
        }
    }

    fun actionDisplayName(actionType: String): String {
        return when (actionType) {
            ACTION_TAP -> "点击"
            ACTION_FOCUS_INPUT -> "聚焦输入框/打开键盘"
            ACTION_INPUT_TEXT -> "输入评论内容"
            ACTION_INPUT_TOPIC -> "输入话题"
            ACTION_INPUT_CAPTION -> "输入文案/标题"
            ACTION_OPEN_VIDEO -> "打开视频/结果"
            ACTION_RECORD_LINK -> "记录当前链接"
            ACTION_VERIFY_RESULTS -> "验证结果页"
            ACTION_VERIFY_SEND_SUCCESS -> "验证发送成功"
            ACTION_VERIFY_PUBLISH_SUCCESS -> "验证发布成功"
            else -> actionType
        }
    }

    fun roleDisplayName(role: String): String {
        return when (role) {
            ROLE_COMMENT_ENTRY -> "评论入口"
            ROLE_COMMENT_INPUT -> "评论输入框"
            ROLE_COMMENT_TEXT -> "输入评论内容"
            ROLE_SEND -> "发送键"
            ROLE_SEARCH_BOX -> "搜索框"
            ROLE_SEARCH_SUBMIT -> "搜索提交"
            ROLE_VIDEO_RESULT -> "视频结果"
            ROLE_PUBLISH_ENTRY -> "发布入口"
            ROLE_MEDIA_SELECT -> "媒体选择/上传入口"
            ROLE_CAPTION_INPUT -> "文案/标题输入框"
            ROLE_PUBLISH_NEXT -> "下一步"
            ROLE_PUBLISH_SUBMIT -> "发布键"
            ROLE_CUSTOM -> "自定义点"
            KIND_SEND -> "发送键"
            KIND_COMMENT -> "评论入口"
            else -> role
        }
    }

    fun displayName(kind: String): String = roleDisplayName(kindToRole(kind))

    fun kindToRole(kind: String): String {
        return when (kind) {
            KIND_COMMENT -> ROLE_COMMENT_ENTRY
            KIND_SEND -> ROLE_SEND
            else -> if (kind in roles) kind else ROLE_CUSTOM
        }
    }

    fun expectedTransitionFor(role: String): String {
        return when (kindToRole(role)) {
            ROLE_COMMENT_ENTRY -> "评论输入框或评论面板出现"
            ROLE_COMMENT_INPUT -> "评论输入框获得焦点且键盘打开"
            ROLE_COMMENT_TEXT -> "键盘打开且评论输入框文字等于配置评论"
            ROLE_SEND -> "输入框清空且输入框外同文案评论数量增加"
            ROLE_SEARCH_BOX -> "搜索输入框出现、获得焦点或可填入话题"
            ROLE_SEARCH_SUBMIT -> "结果页出现并包含话题或结果条目"
            ROLE_VIDEO_RESULT -> "进入视频页或视频相关窗口出现"
            ROLE_PUBLISH_ENTRY -> "发布/上传页面或媒体选择入口出现"
            ROLE_MEDIA_SELECT -> "媒体选择/上传页面出现或已选媒体状态变化"
            ROLE_CAPTION_INPUT -> "文案/标题输入框获得焦点且键盘打开"
            ROLE_PUBLISH_NEXT -> "进入发布设置或下一步页面"
            ROLE_PUBLISH_SUBMIT -> "发布成功状态新出现或新作品被验证"
            else -> "窗口签名发生变化"
        }
    }

    fun expectedTransitionForMemory(actionType: String, role: String): String {
        return when (actionType) {
            ACTION_INPUT_TEXT -> "键盘打开且评论输入框文字等于配置评论"
            ACTION_INPUT_TOPIC -> "搜索输入框文字等于配置话题"
            ACTION_INPUT_CAPTION -> "文案/标题输入框文字等于配置文案"
            ACTION_RECORD_LINK -> "当前页暴露 URL/ID 后生成链接，否则待补链接"
            ACTION_VERIFY_RESULTS -> "期望包名前台且结果状态/结果卡片已验证"
            ACTION_VERIFY_SEND_SUCCESS -> "发送成功：输入框外同文案评论数量增加且输入框不再含评论"
            ACTION_VERIFY_PUBLISH_SUCCESS -> "发布成功：发布成功状态新出现或新作品被验证"
            ACTION_OPEN_VIDEO -> "进入视频页或视频相关窗口出现"
            else -> expectedTransitionFor(role)
        }
    }

    private fun oldKey(platform: String, kind: String, axis: String) = "${platform}_${kind}_$axis"

    private fun loadAll(context: Context): MutableList<SemanticPoint> {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_SEMANTIC, null) ?: return mutableListOf()
        val out = mutableListOf<SemanticPoint>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val role = kindToRole(o.optString("role", ROLE_CUSTOM))
                out.add(
                    SemanticPoint(
                        platform = o.optString("platform", ""),
                        packageName = o.optString("packageName", ""),
                        role = role,
                        label = o.optString("label", roleDisplayName(role)),
                        x = o.optDouble("x", 0.5).toFloat().coerceIn(0f, 1f),
                        y = o.optDouble("y", 0.5).toFloat().coerceIn(0f, 1f),
                        nodeSignature = o.optString("nodeSignature", ""),
                        beforeSignature = o.optString("beforeSignature", ""),
                        afterSignature = o.optString("afterSignature", ""),
                        expectedTransition = o.optString("expectedTransition", expectedTransitionFor(role)),
                        confidence = o.optInt("confidence", 30).coerceIn(0, 100),
                        updatedAt = o.optLong("updatedAt", 0L)
                    )
                )
            }
        } catch (_: Exception) {
            return mutableListOf()
        }
        return out
    }

    private fun saveAll(context: Context, points: List<SemanticPoint>): Boolean {
        val arr = JSONArray()
        points.forEach { p ->
            val o = JSONObject()
            o.put("platform", p.platform)
            o.put("packageName", p.packageName)
            o.put("role", kindToRole(p.role))
            o.put("label", p.label.ifBlank { roleDisplayName(p.role) })
            o.put("x", p.x.coerceIn(0f, 1f).toDouble())
            o.put("y", p.y.coerceIn(0f, 1f).toDouble())
            o.put("nodeSignature", p.nodeSignature)
            o.put("beforeSignature", p.beforeSignature)
            o.put("afterSignature", p.afterSignature)
            o.put("expectedTransition", p.expectedTransition.ifBlank { expectedTransitionFor(p.role) })
            o.put("confidence", p.confidence.coerceIn(0, 100))
            o.put("updatedAt", p.updatedAt)
            arr.put(o)
        }
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_SEMANTIC, arr.toString())
            .commit()
    }

    private fun migrateOldPoint(context: Context, platform: String, kind: String): SemanticPoint? {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val xk = oldKey(platform, kind, "x")
        val yk = oldKey(platform, kind, "y")
        if (!prefs.contains(xk) || !prefs.contains(yk)) return null
        val role = kindToRole(kind)
        val point = SemanticPoint(
            platform = platform,
            packageName = "",
            role = role,
            label = roleDisplayName(role),
            x = prefs.getFloat(xk, 0.5f).coerceIn(0f, 1f),
            y = prefs.getFloat(yk, 0.5f).coerceIn(0f, 1f),
            nodeSignature = "旧版坐标迁移：无节点签名",
            beforeSignature = "",
            afterSignature = "",
            expectedTransition = expectedTransitionFor(role),
            confidence = 25,
            updatedAt = System.currentTimeMillis()
        )
        saveSemantic(context, point)
        return point
    }

    fun saveSemantic(context: Context, point: SemanticPoint): Boolean {
        val role = kindToRole(point.role)
        val normalized = point.copy(
            role = role,
            label = point.label.ifBlank { roleDisplayName(role) },
            x = point.x.coerceIn(0f, 1f),
            y = point.y.coerceIn(0f, 1f),
            expectedTransition = point.expectedTransition.ifBlank { expectedTransitionFor(role) },
            confidence = point.confidence.coerceIn(0, 100),
            updatedAt = if (point.updatedAt > 0L) point.updatedAt else System.currentTimeMillis()
        )
        val all = loadAll(context)
        all.removeAll { it.platform == normalized.platform && it.role == normalized.role }
        all.add(normalized)
        val ok = saveAll(context, all)
        if (ok) {
            val kind = when (normalized.role) {
                ROLE_COMMENT_ENTRY -> KIND_COMMENT
                ROLE_SEND -> KIND_SEND
                else -> null
            }
            if (kind != null) {
                context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                    .putFloat(oldKey(normalized.platform, kind, "x"), normalized.x)
                    .putFloat(oldKey(normalized.platform, kind, "y"), normalized.y)
                    .apply()
            }
        }
        return ok
    }

    fun loadSemantic(context: Context, platform: String, role: String): SemanticPoint? {
        val normalizedRole = kindToRole(role)
        val existing = loadAll(context).firstOrNull { it.platform == platform && it.role == normalizedRole }
        if (existing != null) return existing
        return when (normalizedRole) {
            ROLE_COMMENT_ENTRY -> migrateOldPoint(context, platform, KIND_COMMENT)
            ROLE_SEND -> migrateOldPoint(context, platform, KIND_SEND)
            else -> null
        }
    }

    fun listSemantic(context: Context, platform: String): List<SemanticPoint> {
        loadSemantic(context, platform, ROLE_COMMENT_ENTRY)
        loadSemantic(context, platform, ROLE_SEND)
        val byRole = loadAll(context).filter { it.platform == platform }.associateBy { it.role }
        return roles.mapNotNull { byRole[it] }
    }

    fun deleteSemantic(context: Context, platform: String, role: String) {
        val normalizedRole = kindToRole(role)
        val all = loadAll(context)
        all.removeAll { it.platform == platform && it.role == normalizedRole }
        saveAll(context, all)
        val kind = when (normalizedRole) {
            ROLE_COMMENT_ENTRY -> KIND_COMMENT
            ROLE_SEND -> KIND_SEND
            else -> null
        }
        if (kind != null) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .remove(oldKey(platform, kind, "x"))
                .remove(oldKey(platform, kind, "y"))
                .apply()
        }
    }

    fun updateCoordinate(context: Context, platform: String, role: String, x: Float, y: Float): Boolean {
        val existing = loadSemantic(context, platform, role) ?: return false
        return saveSemantic(
            context,
            existing.copy(
                x = x.coerceIn(0f, 1f),
                y = y.coerceIn(0f, 1f),
                confidence = minOf(existing.confidence, 45),
                updatedAt = System.currentTimeMillis()
            )
        )
    }

    fun saveManual(context: Context, platform: String, packageName: String, role: String, x: Float, y: Float): Boolean {
        val normalizedRole = kindToRole(role)
        val existing = loadSemantic(context, platform, normalizedRole)
        return saveSemantic(
            context,
            SemanticPoint(
                platform = platform,
                packageName = packageName.ifBlank { existing?.packageName ?: "" },
                role = normalizedRole,
                label = existing?.label ?: roleDisplayName(normalizedRole),
                x = x,
                y = y,
                nodeSignature = existing?.nodeSignature ?: "手动校准：无节点签名",
                beforeSignature = existing?.beforeSignature ?: "",
                afterSignature = existing?.afterSignature ?: "",
                expectedTransition = expectedTransitionFor(normalizedRole),
                confidence = 45,
                updatedAt = System.currentTimeMillis()
            )
        )
    }

    fun describeSemantic(point: SemanticPoint?): String {
        if (point == null) return "未配置"
        val evidence = point.nodeSignature.ifBlank { "无节点签名" }.take(90)
        return "${point.label} · X ${(point.x * 100).toInt()}% · Y ${(point.y * 100).toInt()}% · 置信度 ${point.confidence}% · 期望：${point.expectedTransition} · 证据：$evidence"
    }

    fun describe(context: Context, platform: String, kind: String): String {
        return describeSemantic(loadSemantic(context, platform, kindToRole(kind)))
    }

    private fun memoryStepToJson(step: MemoryStep): JSONObject {
        val o = JSONObject()
        o.put("id", step.id)
        o.put("platform", step.platform)
        o.put("packageName", step.packageName)
        o.put("context", normalizeMemoryContext(step.context))
        o.put("order", step.order)
        o.put("markerNumber", step.markerNumber)
        o.put("actionType", step.actionType)
        o.put("role", kindToRole(step.role))
        o.put("label", step.label.ifBlank { roleDisplayName(step.role) })
        o.put("x", step.x.coerceIn(0f, 1f).toDouble())
        o.put("y", step.y.coerceIn(0f, 1f).toDouble())
        o.put("nodeSignature", step.nodeSignature)
        o.put("beforeSignature", step.beforeSignature)
        o.put("afterSignature", step.afterSignature)
        o.put("trigger", step.trigger)
        o.put("triggerResult", step.triggerResult)
        o.put("triggerReason", step.triggerReason)
        o.put("expectedTransition", step.expectedTransition.ifBlank { expectedTransitionForMemory(step.actionType, step.role) })
        o.put("confidence", step.confidence.coerceIn(0, 100))
        o.put("confirmed", step.confirmed)
        o.put("selectorText", step.selectorText)
        o.put("selectorDesc", step.selectorDesc)
        o.put("selectorViewId", step.selectorViewId)
        o.put("selectorClass", step.selectorClass)
        o.put("selectorDepth", step.selectorDepth)
        o.put("selectorIndex", step.selectorIndex)
        o.put("selectorParent", step.selectorParent)
        o.put("afterSelector", step.afterSelector)
        o.put("createdAt", step.createdAt)
        o.put("updatedAt", step.updatedAt)
        return o
    }

    private fun memoryStepFromJson(o: JSONObject): MemoryStep {
        val role = kindToRole(o.optString("role", ROLE_CUSTOM))
        val actionType = o.optString("actionType", ACTION_TAP)
        return MemoryStep(
            id = o.optLong("id", 0L),
            platform = o.optString("platform", ""),
            packageName = o.optString("packageName", ""),
            context = normalizeMemoryContext(o.optString("context", CONTEXT_COMMENT)),
            order = o.optInt("order", 0),
            markerNumber = o.optInt("markerNumber", o.optInt("order", 0)),
            actionType = actionType,
            role = role,
            label = o.optString("label", roleDisplayName(role)),
            x = o.optDouble("x", 0.5).toFloat().coerceIn(0f, 1f),
            y = o.optDouble("y", 0.5).toFloat().coerceIn(0f, 1f),
            nodeSignature = o.optString("nodeSignature", ""),
            beforeSignature = o.optString("beforeSignature", ""),
            afterSignature = o.optString("afterSignature", ""),
            trigger = o.optString("trigger", ""),
            triggerResult = o.optString("triggerResult", "TRIGGERED"),
            triggerReason = o.optString("triggerReason", "真实触发已验证"),
            expectedTransition = o.optString("expectedTransition", expectedTransitionForMemory(actionType, role)),
            confidence = o.optInt("confidence", 40).coerceIn(0, 100),
            confirmed = o.optBoolean("confirmed", false),
            selectorText = o.optString("selectorText", ""),
            selectorDesc = o.optString("selectorDesc", ""),
            selectorViewId = o.optString("selectorViewId", ""),
            selectorClass = o.optString("selectorClass", ""),
            selectorDepth = o.optInt("selectorDepth", -1),
            selectorIndex = o.optInt("selectorIndex", -1),
            selectorParent = o.optString("selectorParent", ""),
            afterSelector = o.optString("afterSelector", ""),
            createdAt = o.optLong("createdAt", 0L),
            updatedAt = o.optLong("updatedAt", o.optLong("createdAt", 0L))
        )
    }

    private fun loadAllMemorySteps(context: Context): MutableList<MemoryStep> {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_MEMORY_STEPS, null)
            ?: return mutableListOf()
        return try {
            val arr = JSONArray(raw)
            val out = mutableListOf<MemoryStep>()
            for (i in 0 until arr.length()) {
                arr.optJSONObject(i)?.let { out.add(memoryStepFromJson(it)) }
            }
            out.sortedWith(compareBy<MemoryStep> { it.platform }.thenBy { it.context }.thenBy { it.order }.thenBy { it.markerNumber }.thenBy { it.createdAt }).toMutableList()
        } catch (_: Exception) {
            mutableListOf()
        }
    }

    private fun saveAllMemorySteps(context: Context, steps: List<MemoryStep>): Boolean {
        val arr = JSONArray()
        steps.forEach { arr.put(memoryStepToJson(it)) }
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_MEMORY_STEPS, arr.toString())
            .commit()
    }

    fun loadMemorySteps(context: Context, platform: String, workflowContext: String): List<MemoryStep> {
        val ctx = normalizeMemoryContext(workflowContext)
        return loadAllMemorySteps(context)
            .filter { it.platform == platform && it.context == ctx }
            .sortedWith(compareBy<MemoryStep> { it.order }.thenBy { it.markerNumber }.thenBy { it.createdAt })
    }

    fun nextMemoryMarkerNumber(context: Context, platform: String, workflowContext: String): Int {
        val steps = loadMemorySteps(context, platform, workflowContext)
        return (steps.maxOfOrNull { it.markerNumber } ?: 0) + 1
    }

    fun appendMemoryStep(context: Context, step: MemoryStep): MemoryStep? {
        val ctx = normalizeMemoryContext(step.context)
        val existing = loadMemorySteps(context, step.platform, ctx)
        val now = System.currentTimeMillis()
        val markerNumber = if (step.markerNumber > 0) step.markerNumber else nextMemoryMarkerNumber(context, step.platform, ctx)
        val normalized = step.copy(
            id = if (step.id > 0L) step.id else now,
            context = ctx,
            order = existing.size + 1,
            markerNumber = markerNumber,
            role = kindToRole(step.role),
            label = step.label.ifBlank { roleDisplayName(step.role) },
            x = step.x.coerceIn(0f, 1f),
            y = step.y.coerceIn(0f, 1f),
            expectedTransition = step.expectedTransition.ifBlank { expectedTransitionForMemory(step.actionType, step.role) },
            confidence = step.confidence.coerceIn(0, 100),
            createdAt = if (step.createdAt > 0L) step.createdAt else now,
            updatedAt = now
        )
        val duplicate = existing.firstOrNull {
            it.confirmed && it.triggerResult == "TRIGGERED" && it.nodeSignature == normalized.nodeSignature && it.role == normalized.role
        }
        if (duplicate != null) return duplicate
        val all = loadAllMemorySteps(context)
        all.add(normalized)
        if (!saveAllMemorySteps(context, all)) return null
        if (normalized.confirmed) saveSemanticFromMemory(context, normalized)
        return normalized
    }

    fun updateMemoryStep(context: Context, step: MemoryStep): Boolean {
        val all = loadAllMemorySteps(context)
        val index = all.indexOfFirst { it.id == step.id && it.id > 0L }
        if (index < 0) return false
        val normalized = step.copy(
            context = normalizeMemoryContext(step.context),
            role = kindToRole(step.role),
            label = step.label.ifBlank { roleDisplayName(step.role) },
            x = step.x.coerceIn(0f, 1f),
            y = step.y.coerceIn(0f, 1f),
            expectedTransition = step.expectedTransition.ifBlank { expectedTransitionForMemory(step.actionType, step.role) },
            confidence = step.confidence.coerceIn(0, 100),
            updatedAt = System.currentTimeMillis()
        )
        all[index] = normalized
        val ok = saveAllMemorySteps(context, all)
        if (ok && normalized.confirmed) saveSemanticFromMemory(context, normalized)
        return ok
    }

    fun clearMemory(context: Context, platform: String, workflowContext: String): Boolean {
        val ctx = normalizeMemoryContext(workflowContext)
        val all = loadAllMemorySteps(context)
        all.removeAll { it.platform == platform && it.context == ctx }
        return saveAllMemorySteps(context, all)
    }

    fun memoryCount(context: Context, platform: String, workflowContext: String): Int {
        return loadMemorySteps(context, platform, workflowContext).size
    }

    fun describeMemoryStep(step: MemoryStep): String {
        val markerText = if (step.markerNumber > 0) "记忆标点 #${step.markerNumber}" else "记忆步骤"
        val confirmText = if (step.confirmed) "已确认" else "待确认"
        return "$markerText · ${contextDisplayName(step.context)} · ${roleDisplayName(step.role)} · ${actionDisplayName(step.actionType)} · ${step.triggerResult} · 置信度 ${step.confidence}% · $confirmText · 触发：${step.trigger.ifBlank { step.triggerReason }} · 期望：${step.expectedTransition}"
    }

    fun memorySummary(context: Context, platform: String, workflowContext: String): String {
        val steps = loadMemorySteps(context, platform, workflowContext)
        if (steps.isEmpty()) return "暂无记忆标点"
        return steps.joinToString("\n") { describeMemoryStep(it) }
    }

    private fun saveSemanticFromMemory(context: Context, step: MemoryStep) {
        if (step.actionType == ACTION_VERIFY_RESULTS || step.actionType == ACTION_VERIFY_SEND_SUCCESS ||
            step.actionType == ACTION_VERIFY_PUBLISH_SUCCESS || step.actionType == ACTION_RECORD_LINK
        ) return
        val role = kindToRole(step.role)
        if (role == ROLE_CUSTOM && step.nodeSignature.isBlank()) return
        saveSemantic(
            context,
            SemanticPoint(
                platform = step.platform,
                packageName = step.packageName,
                role = role,
                label = step.label.ifBlank { roleDisplayName(role) },
                x = step.x,
                y = step.y,
                nodeSignature = step.nodeSignature,
                beforeSignature = step.beforeSignature,
                afterSignature = step.afterSignature,
                expectedTransition = step.expectedTransition.ifBlank { expectedTransitionForMemory(step.actionType, role) },
                confidence = step.confidence,
                updatedAt = System.currentTimeMillis()
            )
        )
    }

    // 兼容旧调用：保存坐标时同步写入语义点位。
    fun save(context: Context, platform: String, kind: String, x: Float, y: Float): Boolean {
        return saveManual(context, platform, "", kindToRole(kind), x, y)
    }

    fun load(context: Context, platform: String, kind: String): TapPoint? {
        val p = loadSemantic(context, platform, kindToRole(kind)) ?: return null
        return TapPoint(p.x, p.y)
    }

    fun clear(context: Context, platform: String, kind: String) {
        deleteSemantic(context, platform, kindToRole(kind))
    }

    fun saveLoop(context: Context, platform: String, roles: List<String>, rounds: Int, intervalSeconds: Int): Boolean {
        val cleanRoles = roles.map { kindToRole(it) }.filter { it != ROLE_SEND }.distinct()
        val o = JSONObject()
        val arr = JSONArray()
        cleanRoles.forEach { arr.put(it) }
        o.put("roles", arr)
        o.put("rounds", rounds.coerceIn(1, 20))
        o.put("intervalSeconds", intervalSeconds.coerceIn(1, 60))
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_LOOP_PREFIX + platform, o.toString())
            .commit()
    }

    fun loadLoop(context: Context, platform: String): LoopConfig {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_LOOP_PREFIX + platform, null) ?: return LoopConfig()
        return try {
            val o = JSONObject(raw)
            val arr = o.optJSONArray("roles") ?: JSONArray()
            val roles = mutableListOf<String>()
            for (i in 0 until arr.length()) {
                val role = kindToRole(arr.optString(i))
                if (role != ROLE_SEND && role !in roles) roles.add(role)
            }
            LoopConfig(
                roles = roles,
                rounds = o.optInt("rounds", 1).coerceIn(1, 20),
                intervalSeconds = o.optInt("intervalSeconds", 2).coerceIn(1, 60)
            )
        } catch (_: Exception) {
            LoopConfig()
        }
    }
}
