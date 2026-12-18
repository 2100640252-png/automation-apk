package com.automation.work

/** UI 节点快照（纯数据，便于测试匹配逻辑）。bounds 为屏幕像素坐标。 */
data class EmbeddedNodeSnapshot(
    val text: String = "",
    val contentDescription: String = "",
    val hintText: String = "",
    val className: String = "",
    val isEditable: Boolean = false,
    val isPassword: Boolean = false,
    val isFocused: Boolean = false,
    val isClickable: Boolean = false,
    val left: Int = 0,
    val top: Int = 0,
    val right: Int = 0,
    val bottom: Int = 0,
    val parentClickable: Boolean = false,
    val parentLeft: Int = 0,
    val parentTop: Int = 0,
    val parentRight: Int = 0,
    val parentBottom: Int = 0,
    val viewIdResourceName: String = "",
    val packageName: String = "",
    val isSelected: Boolean = false,
    val isCheckable: Boolean = false,
    val isChecked: Boolean = false,
    val isEnabled: Boolean = true,
    val isVisibleToUser: Boolean = true,
    val childText: String = "",
    val childContentDescription: String = "",
    val parentText: String = "",
    val parentContentDescription: String = "",
    val parentViewIdResourceName: String = ""
) {
    val hasBounds: Boolean get() = right > left && bottom > top
    val tapLeft: Int get() = if (!isClickable && parentClickable && parentRight > parentLeft) parentLeft else left
    val tapTop: Int get() = if (!isClickable && parentClickable && parentBottom > parentTop) parentTop else top
    val tapRight: Int get() = if (!isClickable && parentClickable && parentRight > parentLeft) parentRight else right
    val tapBottom: Int get() = if (!isClickable && parentClickable && parentBottom > parentTop) parentBottom else bottom
}

data class EmbeddedPointMatch(
    val node: EmbeddedNodeSnapshot,
    val evidence: String,
    val score: Int
)

/**
 * 内置点位匹配器：与独立响应器（com.response.capture）的 PointMatcher 逻辑一致，
 * 只根据可见文字/描述找评论点、输入点、发送点，不点击、不推断隐藏控件。
 * 密码框永不参与匹配，文字永不外传。
 */
object EmbeddedPointMatcher {

    const val STEP_COMMENT_ENTRY = "COMMENT_ENTRY"
    const val STEP_INPUT = "INPUT"
    const val STEP_SEND = "SEND"
    const val STEP_SEARCH_ENTRY = "SEARCH_ENTRY"

    fun normalize(text: String): String {
        val sb = StringBuilder()
        for (ch in text.trim()) {
            sb.append(
                when {
                    ch in '０'..'９' -> '0' + (ch - '０')
                    ch in 'Ａ'..'Ｚ' -> 'a' + (ch - 'Ａ')
                    ch in 'ａ'..'ｚ' -> 'a' + (ch - 'ａ')
                    else -> ch.lowercaseChar()
                }
            )
        }
        return sb.toString().replace(Regex("[\\s_\\-·:：,，。.]+"), "")
    }

    private fun containsAny(normalized: String, keywords: List<String>): String? =
        keywords.firstOrNull { normalized.contains(normalize(it)) }

    fun match(step: String, nodes: List<EmbeddedNodeSnapshot>): EmbeddedPointMatch? {
        val candidates = nodes.filter { it.hasBounds && !it.isPassword }
        return when (step) {
            STEP_COMMENT_ENTRY -> matchCommentEntry(candidates)
            STEP_INPUT -> matchInput(candidates)
            STEP_SEND -> matchSend(candidates)
            STEP_SEARCH_ENTRY -> matchSearchEntry(candidates)
            else -> null
        }
    }

    private fun matchCommentEntry(nodes: List<EmbeddedNodeSnapshot>): EmbeddedPointMatch? {
        var best: EmbeddedPointMatch? = null
        for (node in nodes) {
            if (node.isEditable) continue
            val descNorm = normalize(node.contentDescription)
            val textNorm = normalize(node.text)
            val keyword = containsAny(descNorm, listOf("评论", "comment", "comments"))
                ?: containsAny(textNorm, listOf("评论", "comment", "comments"))
                ?: continue
            var score = 10
            if (descNorm.contains(normalize(keyword))) score += 5
            if (node.isClickable || node.parentClickable) score += 5
            // 含数字的评论描述（如 评论 123）更像评论入口
            if (node.contentDescription.any { it.isDigit() }) score += 2
            val evidence = node.contentDescription.ifBlank { node.text }.trim().take(60)
            if (best == null || score > best.score) best = EmbeddedPointMatch(node, evidence, score)
        }
        return best
    }

    private fun matchInput(nodes: List<EmbeddedNodeSnapshot>): EmbeddedPointMatch? {
        val editables = nodes.filter { it.isEditable }
        if (editables.isEmpty()) return null
        var best: EmbeddedPointMatch? = null
        for (node in editables) {
            var score = 10
            if (node.isFocused) score += 10
            val hintNorm = normalize(node.hintText + node.contentDescription + node.text)
            val keyword = containsAny(hintNorm, listOf("评论", "说点什么", "输入", "留下", "comment", "reply"))
            if (keyword != null) score += 6
            val evidence = node.hintText.ifBlank { node.contentDescription }.ifBlank { "评论输入框" }.trim().take(60)
            if (best == null || score > best.score) best = EmbeddedPointMatch(node, evidence, score)
        }
        return best
    }

    private fun matchSend(nodes: List<EmbeddedNodeSnapshot>): EmbeddedPointMatch? {
        var best: EmbeddedPointMatch? = null
        for (node in nodes) {
            if (node.isEditable) continue
            val textNorm = normalize(node.text)
            val descNorm = normalize(node.contentDescription)
            val keyword = containsAny(textNorm, listOf("发送", "发布", "send", "post"))
                ?: containsAny(descNorm, listOf("发送", "发布", "send", "post"))
                ?: continue
            var score = 10
            if (textNorm == normalize(keyword) || descNorm == normalize(keyword)) score += 6
            if (node.isClickable || node.parentClickable) score += 5
            val evidence = node.text.ifBlank { node.contentDescription }.trim().take(60)
            if (best == null || score > best.score) best = EmbeddedPointMatch(node, evidence, score)
        }
        return best
    }

    /**
     * 平台内搜索入口：文字/描述/提示含 搜索/Search/搜一搜/查找 的节点。
     * 精确等于搜索词的最优先，可点击加分，页面上方加分；
     * 长句里顺带出现“搜索”的不算入口（避免点到正文）。
     */
    private fun matchSearchEntry(nodes: List<EmbeddedNodeSnapshot>): EmbeddedPointMatch? {
        val keywords = listOf("搜一搜", "搜索", "查找", "search", "find")
        var best: EmbeddedPointMatch? = null
        for (node in nodes) {
            val fields = listOf(node.text, node.contentDescription, node.hintText)
            var score = 0
            var evidence = ""
            for (field in fields) {
                val trimmed = field.trim()
                if (trimmed.isBlank()) continue
                val norm = normalize(trimmed)
                val keyword = containsAny(norm, keywords) ?: continue
                var fieldScore = 10
                if (norm == normalize(keyword)) fieldScore += 8
                else if (trimmed.length <= 12) fieldScore += 3
                else continue
                if (fieldScore > score) {
                    score = fieldScore
                    evidence = trimmed.take(60)
                }
            }
            if (score == 0) continue
            if (node.isClickable || node.parentClickable) score += 5
            if (node.isEditable) score += 2
            if (node.top in 0..600) score += 2
            if (best == null || score > best.score) best = EmbeddedPointMatch(node, evidence, score)
        }
        return best
    }

    fun visibleSample(nodes: List<EmbeddedNodeSnapshot>, limit: Int = 8): String =
        nodes.filter { !it.isPassword && !it.isEditable }
            .map { it.text.ifBlank { it.contentDescription }.trim() }
            .filter { it.length >= 2 }
            .distinct()
            .take(limit)
            .joinToString("、")
            .take(200)
}
