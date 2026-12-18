package com.automation.work

/**
 * v5.8.8 逐条检查动作：依次/随机打开视频后，每条由用户点选
 * 点赞 / 收藏 / 评论 / 分析。纯逻辑，可桌面同源码测试。
 * 边界：不自动批量点赞评论；分析只用可见证据，未看到的不编造。
 */
enum class ReviewAction(val label: String) {
    LIKE("点赞"), FAVORITE("收藏"), COMMENT("评论"), ANALYZE("分析")
}

object ReviewActionParser {
    private val sequentialWords = listOf(
        "依次点击", "依次打开", "逐个打开", "逐个点击", "依次看", "一个一个打开", "依次评论", "依次执行"
    )
    private val randomWords = listOf("随机打开", "随机播放", "随机挑", "随便挑一个", "随机一个", "随机看")

    /** 依次与随机同时出现是冲突：先问清，不猜。 */
    fun conflictQuestion(raw: String): String {
        val compact = raw.replace(Regex("\\s+"), "")
        val sequential = sequentialWords.any { compact.contains(it) }
        val random = randomWords.any { compact.contains(it) }
        return if (sequential && random) {
            "你同时说了「依次」和「随机」，这两样冲突，我先不执行。" +
                "你选一个：依次打开就说「依次打开看五个」，随机挑一条就说「随机打开一个」。"
        } else {
            ""
        }
    }

    /** 命令里点名的逐条动作；没点名则四样都给用户选。 */
    fun actionsIn(raw: String): List<ReviewAction> {
        val found = mutableListOf<ReviewAction>()
        if (raw.contains("点赞") || raw.contains("点个赞")) found += ReviewAction.LIKE
        if (raw.contains("收藏")) found += ReviewAction.FAVORITE
        if (raw.contains("评论")) found += ReviewAction.COMMENT
        if (raw.contains("分析") || raw.contains("看看数据") || raw.contains("讲讲这条")) {
            found += ReviewAction.ANALYZE
        }
        return found.ifEmpty { ReviewAction.values().toList() }
    }
}

/** 点赞/收藏开关状态核对：点击派发不算成功，状态真的变了才算。 */
object ToggleVerification {
    enum class State { ACTIVE, INACTIVE, UNKNOWN }

    fun stateOf(role: SemanticRole, candidate: SemanticCandidate?): State {
        val node = candidate?.node ?: return State.UNKNOWN
        val text = listOf(node.text, node.contentDescription, node.childText, node.childContentDescription)
            .joinToString(" ")
        val inactiveWords = when (role) {
            SemanticRole.LIKE -> listOf("未点赞", "未喜欢", "not liked")
            SemanticRole.FAVORITE -> listOf("未收藏", "未选中", "not saved")
            else -> emptyList()
        }
        val activeWords = when (role) {
            SemanticRole.LIKE -> listOf("已点赞", "取消点赞", "已喜欢", "liked")
            SemanticRole.FAVORITE -> listOf("已收藏", "取消收藏", "已选中", "saved")
            else -> emptyList()
        }
        if (inactiveWords.any { text.contains(it, ignoreCase = true) }) return State.INACTIVE
        if (activeWords.any { text.contains(it, ignoreCase = true) }) return State.ACTIVE
        if (node.isSelected || node.isChecked) return State.ACTIVE
        return State.UNKNOWN
    }

    fun countOf(candidate: SemanticCandidate?): String {
        val node = candidate?.node ?: return ""
        val text = listOf(node.text, node.contentDescription, node.childText, node.childContentDescription)
            .joinToString(" ")
        return Regex("([0-9]+(?:\\.[0-9]+)?\\s*[万kK]?)").find(text)?.groupValues?.get(1)?.trim().orEmpty()
    }

    /** 返回 (是否验证成功, 大白话说明)。 */
    fun verify(
        role: SemanticRole,
        before: SemanticCandidate?,
        after: SemanticCandidate?
    ): Pair<Boolean, String> {
        val label = role.label
        val beforeState = stateOf(role, before)
        val afterState = stateOf(role, after)
        val beforeCount = countOf(before)
        val afterCount = countOf(after)
        return when {
            after == null -> false to "${label}未验证：点完后没再识别到${label}按钮，不算成功"
            afterState == State.ACTIVE && beforeState != State.ACTIVE ->
                true to "${label}已验证：状态已变成已${label}" +
                    if (afterCount.isNotBlank()) "，计数 $afterCount" else ""
            beforeState == State.ACTIVE && afterState == State.ACTIVE ->
                true to "这条本来就已${label}，没有重复点"
            beforeCount.isNotBlank() && afterCount.isNotBlank() && beforeCount != afterCount ->
                true to "${label}已验证：计数从 $beforeCount 变成 $afterCount"
            else -> false to "${label}未验证：点完状态没确认变化（点前=$beforeState，点后=$afterState），不算成功"
        }
    }
}

/** 分析这条：只汇总页面可见证据，未看到的数据明说未看到。 */
object VideoAnalysis {
    fun summarize(
        visibleTexts: List<String>,
        topic: String,
        titleHint: String = "",
        commentTexts: List<String> = emptyList()
    ): String {
        val texts = visibleTexts.map { it.replace(Regex("\\s+"), " ").trim() }
            .filter { it.length >= 2 }.distinct()
        val gate = TopicKeywordGate.check(topic, texts + titleHint)
        val title = titleHint.trim().takeIf { it.length >= 4 }
            ?: texts.filter { !isCountText(it) && !it.startsWith("@") }
                .maxByOrNull { it.length }?.take(80).orEmpty()
        val author = texts.firstNotNullOfOrNull { text ->
            Regex("@([^\\s，。:：]{1,30})").find(text)?.groupValues?.get(1)
                ?: Regex("作者[:：]\\s*([^\\s，。]{1,30})").find(text)?.groupValues?.get(1)
        }.orEmpty()
        fun count(labelWords: List<String>): String {
            for (text in texts) {
                for (word in labelWords) {
                    Regex("$word[^0-9]{0,6}([0-9]+(?:\\.[0-9]+)?\\s*[万kK]?)")
                        .find(text)?.let { return it.groupValues[1].trim() }
                    Regex("([0-9]+(?:\\.[0-9]+)?\\s*[万kK]?)\\s*$word")
                        .find(text)?.let { return it.groupValues[1].trim() }
                }
            }
            return ""
        }
        val like = count(listOf("点赞", "喜欢"))
        val comment = count(listOf("评论"))
        val favorite = count(listOf("收藏"))
        val share = count(listOf("分享", "转发"))
        val topComments = commentTexts.map { it.trim() }
            .filter { it.length >= 4 && it != title }.distinct().take(3)
        return buildString {
            appendLine("分析这条（只看页面可见内容，未看到的不编造）：")
            appendLine("标题/文案：" + title.ifBlank { "未读到" })
            appendLine("作者：" + if (author.isBlank()) "未看到" else "@$author")
            appendLine(gate.evidence)
            appendLine(
                "数据：点赞" + like.ifBlank { "未看到" } +
                    "，评论" + comment.ifBlank { "未看到" } +
                    "，收藏" + favorite.ifBlank { "未看到" } +
                    "，分享" + share.ifBlank { "未看到" }
            )
            if (topComments.isEmpty()) {
                appendLine("热门评论：评论区未打开或未读到，不编造")
            } else {
                appendLine("可见评论：")
                topComments.forEachIndexed { i, c -> appendLine("${i + 1}. ${c.take(80)}") }
            }
        }.trim()
    }

    private fun isCountText(text: String): Boolean =
        Regex("^(未点赞|已点赞|未收藏|已收藏|评论|分享|收藏|点赞|喜欢)[0-9.万kK\\s，,]*$").matches(text)
}
