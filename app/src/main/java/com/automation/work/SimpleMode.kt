package com.automation.work

import android.content.Context

/**
 * v5.8.6 简单模式（默认）：用户不用背长命令。
 * 「抖音GPT评论plus128」一句就够，剩下按默认链路走：
 * 打开平台 → 搜索关键词 → 点击「搜索」→ 打开第一条话题匹配结果 → 评论。
 * 上次任务记住，「再来一条/继续/换快手」直接复用。
 */
data class SimpleTask(
    val platformLabel: String,
    val keyword: String,
    val content: String
) {
    fun oneLine(): String =
        if (keyword.isBlank()) "$platformLabel 评论「$content」"
        else "$platformLabel 搜「$keyword」评论「$content」"

    fun toPlanSteps(): List<PlanStep> {
        val pkg = PlatformRegistry.packageFor(platformLabel)
        if (keyword.isBlank()) {
            return listOf(
                PlanStep(PlanAction.OPEN_PLATFORM, platformLabel, pkg, clause = "简单模式"),
                PlanStep(
                    PlanAction.COMMENT, platformLabel, pkg,
                    content = content, clause = "简单模式"
                )
            )
        }
        return listOf(
            PlanStep(PlanAction.OPEN_PLATFORM, platformLabel, pkg, clause = "简单模式"),
            PlanStep(
                PlanAction.SEARCH, platformLabel, pkg,
                query = keyword, clause = "简单模式"
            ),
            PlanStep(PlanAction.SUBMIT_SEARCH, platformLabel, pkg, clause = "简单模式"),
            PlanStep(
                PlanAction.OPEN_RESULT, platformLabel, pkg,
                resultIndex = 1, clause = "简单模式"
            ),
            PlanStep(
                PlanAction.COMMENT, platformLabel, pkg,
                content = content, topicKeyword = keyword, clause = "简单模式"
            )
        )
    }
}

object SimpleTaskStore {
    private const val PREFS = "simple_mode"

    fun load(context: Context): SimpleTask? {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val platform = prefs.getString("platform", "").orEmpty()
        val content = prefs.getString("content", "").orEmpty()
        if (platform.isBlank() || content.isBlank()) return null
        return SimpleTask(platform, prefs.getString("keyword", "").orEmpty(), content)
    }

    fun save(context: Context, task: SimpleTask) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("platform", task.platformLabel)
            .putString("keyword", task.keyword)
            .putString("content", task.content)
            .commit()
    }
}

object SimpleModeParser {

    private val videoPlatforms = listOf(
        "抖音", "快手", "小红书", "红书", "B站", "哔哩哔哩",
        "tiktok", "TikTok", "youtube", "YouTube", "油管", "推特", "twitter", "X"
    )

    private fun canonical(name: String): String = when (name.lowercase()) {
        "红书" -> "小红书"
        "哔哩哔哩" -> "B站"
        "tiktok" -> "TikTok"
        "youtube", "油管" -> "YouTube"
        "推特", "twitter", "x" -> "X/推特"
        else -> name
    }

    /** 解析短命令；不是简单模式返回 null，交给长命令/旧解析。 */
    fun parse(rawInput: String, last: SimpleTask?): SimpleTask? {
        val s = rawInput.trim().replace(Regex("\\s+"), "")
            .trim('。', '！', '!', '，', ',')
        if (s.isBlank()) return null
        // 依次/随机/分析/点赞/收藏是逐条检查命令，不走简单模式截胡。
        if (listOf("依次", "逐个", "随机", "分析", "点赞", "收藏", "评论内容")
                .any { s.contains(it) } ||
            Regex("评论[一二两三四五六七八九十\\d]+(?:个|次|条)").containsMatchIn(s) ||
            Regex("(?:看|检查)[一二两三四五六七八九十\\d]+(?:个|条)").containsMatchIn(s)
        ) return null

        // 重复上次：再来一条 / 继续 / 再来 / 重复
        if (s in setOf("再来一条", "继续", "再来", "重复", "再发一条", "继续发")) {
            return last
        }
        // 换平台：换快手 / 换成抖音
        Regex("^换(成)?(.+)$").find(s)?.let { match ->
            val name = match.groupValues[2]
            if (last != null && videoPlatforms.any { it.equals(name, ignoreCase = true) }) {
                return last.copy(platformLabel = canonical(name))
            }
        }
        // 平台 + [搜/搜索]关键词 + 评论内容；关键词可空（抖音评论测试内容）
        for (name in videoPlatforms.sortedByDescending { it.length }) {
            if (!s.startsWith(name, ignoreCase = true)) continue
            var rest = s.substring(name.length)
            rest = rest.removePrefix("打开").trim()
            val commentIndex = rest.lastIndexOf("评论")
            if (commentIndex < 0) continue
            val content = rest.substring(commentIndex + 2)
                .trim('「', '」', '『', '』', '"', '\'', '：', ':')
            if (content.isBlank()) continue
            var keyword = rest.substring(0, commentIndex)
                .removePrefix("搜索").removePrefix("搜")
                .trim('「', '」', '：', ':', '，', ',')
            // 「抖音评论测试内容」关键词为空；「抖音GPT评论plus128」关键词=GPT
            if (keyword == "视频" || keyword == "第一条") keyword = ""
            return SimpleTask(canonical(name), keyword, content)
        }
        return null
    }
}
