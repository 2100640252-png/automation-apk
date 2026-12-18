package com.automation.work

import android.content.Context
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 评论流程中可被学习并持久记录的三个阶段。 */
enum class LearnedCommentStage(val label: String) {
    ENTRY("评论入口"),
    INPUT("输入框"),
    SEND("发送按钮")
}

data class LearnedCommentPoint(
    val stage: LearnedCommentStage,
    val xFrac: Float,
    val yFrac: Float,
    val evidence: String,
    val confidencePercent: Int,
    val verifiedAtMillis: Long,
    val verified: Boolean = true
) {
    fun centerPercentText(): String =
        "(${(xFrac * 100).toInt()}%,${(yFrac * 100).toInt()}%)"
}

data class LearnedCommentRecord(
    val platform: String,
    val content: String = "",
    val link: String = "",
    val lastResult: String = "",
    val updatedAtMillis: Long = 0L,
    val points: Map<LearnedCommentStage, LearnedCommentPoint> = emptyMap()
) {
    val verifiedCount: Int get() = points.values.count { it.verified }
    val isComplete: Boolean get() = verifiedCount >= LearnedCommentStage.values().size

    fun summary(): String {
        val stages = LearnedCommentStage.values().joinToString("、") { stage ->
            val point = points[stage]
            if (point?.verified == true) "${stage.label}✓" else "${stage.label}未验证"
        }
        val time = if (updatedAtMillis > 0L) {
            SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(updatedAtMillis))
        } else {
            "无时间"
        }
        val contentText = content.takeIf { it.isNotBlank() }?.let { "，上次内容「${it.take(30)}」" }.orEmpty()
        val resultText = lastResult.takeIf { it.isNotBlank() }?.let { "，上次结果：${it.take(60)}" }.orEmpty()
        return "已记录：${platform}评论流程 $verifiedCount/3（$stages，$time$contentText$resultText）"
    }

    fun fallbackSteps(): List<CoordStep>? {
        val entry = points[LearnedCommentStage.ENTRY]?.takeIf { it.verified } ?: return null
        val input = points[LearnedCommentStage.INPUT]?.takeIf { it.verified } ?: return null
        val send = points[LearnedCommentStage.SEND]?.takeIf { it.verified } ?: return null
        return listOf(
            CoordStep(1L, "已记录评论入口", StepAction.TAP, entry.xFrac, entry.yFrac, durationMs = 90L),
            CoordStep(2L, "已记录输入框", StepAction.INPUT, input.xFrac, input.yFrac),
            CoordStep(3L, "已记录发送按钮", StepAction.TAP, send.xFrac, send.yFrac, durationMs = 90L)
        )
    }
}

data class LearnedSaveResult(
    val success: Boolean,
    val record: LearnedCommentRecord?,
    val error: String = ""
) {
    val summary: String get() = if (success) {
        record?.summary().orEmpty()
    } else {
        "记录保存失败：$error；下一步：检查应用存储后重试，未按已记录计"
    }
}

/** 可注入的同步键值存储，便于测试 commit/readback 失败。 */
interface DurableKeyValueStore {
    fun get(key: String): String?
    fun putCommit(key: String, value: String): Boolean
}

class SharedPreferencesDurableStore(context: Context) : DurableKeyValueStore {
    private val prefs = context.applicationContext
        .getSharedPreferences("learned_comment_records_v1", Context.MODE_PRIVATE)

    override fun get(key: String): String? = prefs.getString(key, null)

    override fun putCommit(key: String, value: String): Boolean =
        runCatching { prefs.edit().putString(key, value).commit() }.getOrDefault(false)
}

/**
 * 已验证评论流程的持久记录。
 *
 * 每个阶段只有在页面效果验证后才写入；写入使用同步 commit 并立即回读
 * 逐字比对。commit 失败或回读不一致都返回明确失败，绝不宣称已记录。
 * 部分进度也保存为部分进度，不会因为发送未验证而整条消失。
 */
class LearnedCommentRepository(private val store: DurableKeyValueStore) {

    fun load(platform: String): LearnedCommentRecord? {
        val canonical = CoordStore.canonicalPlatform(platform)
        val raw = store.get(key(canonical)) ?: return null
        return decode(raw)?.takeIf { CoordStore.canonicalPlatform(it.platform) == canonical }
    }

    fun saveConfig(
        platform: String,
        content: String,
        link: String,
        lastResult: String,
        nowMillis: Long = System.currentTimeMillis()
    ): LearnedSaveResult {
        val canonical = CoordStore.canonicalPlatform(platform)
        val old = load(canonical) ?: LearnedCommentRecord(canonical)
        return persist(
            old.copy(
                platform = canonical,
                content = content,
                link = link,
                lastResult = lastResult,
                updatedAtMillis = nowMillis
            )
        )
    }

    fun saveStage(
        platform: String,
        content: String,
        link: String,
        point: LearnedCommentPoint,
        lastResult: String,
        nowMillis: Long = System.currentTimeMillis()
    ): LearnedSaveResult {
        val canonical = CoordStore.canonicalPlatform(platform)
        val old = load(canonical) ?: LearnedCommentRecord(canonical)
        val points = old.points.toMutableMap()
        if (point.verified) {
            points[point.stage] = point.copy(
                xFrac = point.xFrac.coerceIn(0f, 1f),
                yFrac = point.yFrac.coerceIn(0f, 1f),
                confidencePercent = point.confidencePercent.coerceIn(0, 100)
            )
        }
        return persist(
            old.copy(
                platform = canonical,
                content = content.ifBlank { old.content },
                link = link.ifBlank { old.link },
                lastResult = lastResult,
                updatedAtMillis = nowMillis,
                points = points
            )
        )
    }

    fun saveResult(
        platform: String,
        content: String,
        link: String,
        lastResult: String,
        nowMillis: Long = System.currentTimeMillis()
    ): LearnedSaveResult = saveConfig(platform, content, link, lastResult, nowMillis)

    private fun persist(record: LearnedCommentRecord): LearnedSaveResult {
        val key = key(record.platform)
        val encoded = encode(record)
        val committed = runCatching { store.putCommit(key, encoded) }.getOrDefault(false)
        if (!committed) {
            return LearnedSaveResult(
                false,
                null,
                "同步写入 commit 返回 false（平台=${record.platform}，阶段=${record.verifiedCount}/3）"
            )
        }
        val readBack = runCatching { store.get(key) }.getOrNull()
        if (readBack != encoded) {
            return LearnedSaveResult(
                false,
                null,
                "写入后回读不一致（平台=${record.platform}，期望长度=${encoded.length}，" +
                    "实际长度=${readBack?.length ?: -1}）"
            )
        }
        val decoded = decode(readBack)
            ?: return LearnedSaveResult(false, null, "写入后回读无法解析（平台=${record.platform}）")
        return LearnedSaveResult(true, decoded)
    }

    private fun key(platform: String): String {
        val canonical = CoordStore.canonicalPlatform(platform)
        val pkg = PlatformRegistry.packageFor(canonical)
        val suffix = if (pkg.isNotBlank()) pkg.replace('.', '_') else canonical.replace(Regex("[^A-Za-z0-9_]"), "_")
        return "learned_comment_$suffix"
    }

    companion object {
        fun encode(record: LearnedCommentRecord): String {
            val points = JSONObject()
            record.points.values.sortedBy { it.stage.ordinal }.forEach { point ->
                points.put(
                    point.stage.name,
                    JSONObject()
                        .put("x", point.xFrac.toDouble())
                        .put("y", point.yFrac.toDouble())
                        .put("evidence", point.evidence)
                        .put("confidence", point.confidencePercent)
                        .put("verifiedAt", point.verifiedAtMillis)
                        .put("verified", point.verified)
                )
            }
            return JSONObject()
                .put("platform", record.platform)
                .put("content", record.content)
                .put("link", record.link)
                .put("lastResult", record.lastResult)
                .put("updatedAt", record.updatedAtMillis)
                .put("points", points)
                .toString()
        }

        fun decode(raw: String): LearnedCommentRecord? = runCatching {
            val root = JSONObject(raw)
            val pointsJson = root.optJSONObject("points") ?: JSONObject()
            val points = mutableMapOf<LearnedCommentStage, LearnedCommentPoint>()
            for (stage in LearnedCommentStage.values()) {
                val item = pointsJson.optJSONObject(stage.name) ?: continue
                points[stage] = LearnedCommentPoint(
                    stage = stage,
                    xFrac = item.optDouble("x", 0.5).toFloat().coerceIn(0f, 1f),
                    yFrac = item.optDouble("y", 0.5).toFloat().coerceIn(0f, 1f),
                    evidence = item.optString("evidence", ""),
                    confidencePercent = item.optInt("confidence", 0).coerceIn(0, 100),
                    verifiedAtMillis = item.optLong("verifiedAt", 0L),
                    verified = item.optBoolean("verified", false)
                )
            }
            LearnedCommentRecord(
                platform = root.optString("platform", ""),
                content = root.optString("content", ""),
                link = root.optString("link", ""),
                lastResult = root.optString("lastResult", ""),
                updatedAtMillis = root.optLong("updatedAt", 0L),
                points = points
            )
        }.getOrNull()?.takeIf { it.platform.isNotBlank() }
    }
}

object LearnedCommentStore {
    private fun repository(context: Context) =
        LearnedCommentRepository(SharedPreferencesDurableStore(context))

    fun load(context: Context, platform: String): LearnedCommentRecord? =
        repository(context).load(platform)

    fun summary(context: Context, platform: String): String =
        load(context, platform)?.summary()
            ?: "未记录：${CoordStore.canonicalPlatform(platform)}评论流程 0/3（成功验证后会自动记录）"

    fun saveConfig(
        context: Context,
        platform: String,
        content: String,
        link: String,
        lastResult: String
    ): LearnedSaveResult = repository(context).saveConfig(platform, content, link, lastResult)

    fun saveStage(
        context: Context,
        platform: String,
        content: String,
        link: String,
        point: LearnedCommentPoint,
        lastResult: String
    ): LearnedSaveResult = repository(context).saveStage(platform, content, link, point, lastResult)

    fun saveResult(
        context: Context,
        platform: String,
        content: String,
        link: String,
        lastResult: String
    ): LearnedSaveResult = repository(context).saveResult(platform, content, link, lastResult)
}
