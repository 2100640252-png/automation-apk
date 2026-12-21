package com.automation.work

import android.content.Context

/**
 * v5.9.4 依次检查会话持久化：回总控确认会让目标应用搜索页被系统回收，
 * 所以确认改到悬浮窗大按钮；万一页面丢了/进程被杀，靠存盘的
 * 平台/关键词/内容/上限/进度/已看标题重搜恢复，跳过已看的。
 */
data class ReviewSessionSnapshot(
    val platform: String,
    val keyword: String,
    val contents: List<String>,
    val cap: Int,
    val index: Int,
    val seenTitles: List<String>,
    val commented: Int = 0,
    val commentedKeys: List<String> = emptyList(),
    val skipped: Int = 0,
    val savedAtMs: Long = 0L
) {
    fun resumeMessage(): String =
        "检查进度还在：正在恢复到第$index/共${cap}条，重新搜索「$keyword」" +
            "并跳过已看的 ${seenTitles.size} 条，不用回总控。"

    /** 恢复时要打开的结果序号：已看的按位置跳过，至少从当前进度开始。 */
    fun resumeResultIndex(): Int = maxOf(index, seenTitles.size + 1).coerceIn(1, cap.coerceAtLeast(1))

    fun encode(): String = listOf(
        platform, keyword, cap.toString(), index.toString(),
        commented.toString(), skipped.toString(), savedAtMs.toString(),
        contents.joinToString(SEP), seenTitles.joinToString(SEP),
        commentedKeys.joinToString(SEP)
    ).joinToString("\n")

    companion object {
        private const val SEP = "\u0001"
        const val MAX_AGE_MS = 2L * 60 * 60 * 1000

        fun decode(raw: String?): ReviewSessionSnapshot? {
            if (raw.isNullOrBlank()) return null
            val parts = raw.split("\n")
            if (parts.size < 9) return null
            val cap = parts[2].toIntOrNull() ?: return null
            val index = parts[3].toIntOrNull() ?: return null
            if (parts[0].isBlank() || parts[1].isBlank() || cap !in 1..20 || index !in 1..cap) {
                return null
            }
            return ReviewSessionSnapshot(
                platform = parts[0], keyword = parts[1], cap = cap, index = index,
                commented = parts[4].toIntOrNull() ?: 0,
                skipped = parts[5].toIntOrNull() ?: 0,
                savedAtMs = parts[6].toLongOrNull() ?: 0L,
                contents = parts[7].split(SEP).filter { it.isNotBlank() },
                seenTitles = parts[8].split(SEP).filter { it.isNotBlank() },
                commentedKeys = parts.getOrNull(9)?.split(SEP)?.filter { it.isNotBlank() }
                    ?: emptyList()
            )
        }

        fun isFresh(snapshot: ReviewSessionSnapshot, nowMs: Long): Boolean =
            snapshot.savedAtMs > 0 && nowMs - snapshot.savedAtMs in 0..MAX_AGE_MS
    }
}

object ReviewSessionStore {
    private const val PREFS = "review_session_v1"
    private const val KEY = "snapshot"

    fun save(context: Context, snapshot: ReviewSessionSnapshot) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY, snapshot.copy(savedAtMs = System.currentTimeMillis()).encode())
            .commit()
    }

    fun load(context: Context): ReviewSessionSnapshot? =
        ReviewSessionSnapshot.decode(
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null)
        )?.takeIf { ReviewSessionSnapshot.isFresh(it, System.currentTimeMillis()) }

    fun clear(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(KEY).commit()
    }
}

/** 严格去重键：标题+作者+时长归一化，同一视频永不重复打开/评论。 */
object VideoDedupe {
    fun key(title: String, author: String = "", duration: String = ""): String {
        fun norm(t: String) = t.lowercase().replace(Regex("[\\s#@，。！？、：:；;·・_-]+"), "")
        return listOf(norm(title), norm(author), duration.trim()).joinToString("|")
    }

    /** 从结果卡标签+聚合信号提取去重键（作者取「XX的作品」，时长取 mm:ss）。 */
    fun keyFromCard(label: String, signals: String = ""): String {
        val author = Regex("([^\\s，,]{1,30})的作品").find(signals + " " + label)
            ?.groupValues?.get(1).orEmpty()
        val duration = Regex("""\b\d{1,2}:\d{2}(:\d{2})?\b""")
            .find(signals + " " + label)?.value.orEmpty()
        val title = label.removeSuffix("的作品").trim()
        return key(title, author, duration)
    }

    fun isDuplicate(key: String, seenKeys: Collection<String>): Boolean {
        if (key.isBlank()) return false
        if (key in seenKeys) return true
        // 恢复时存盘只有标题，标题段相同也算同一条，不重复评论。
        val title = key.substringBefore("|")
        return title.length >= 2 && seenKeys.any { it.substringBefore("|") == title }
    }
}
