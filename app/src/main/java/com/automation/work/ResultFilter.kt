package com.automation.work

/** v5.9.0 结果卡类型 + 搜索筛选/排序标签识别。 */
enum class ResultCardType(val label: String) {
    VIDEO("视频"), IMAGE_TEXT("图文"), UNKNOWN("未识别类型")
}

object ResultCardClassifier {
    fun classify(node: EmbeddedNodeSnapshot): ResultCardType {
        val signals = listOf(
            node.text, node.contentDescription, node.childText, node.childContentDescription
        ).joinToString(" ")
        val image = signals.contains("图文") || signals.contains("图片笔记") ||
            Regex("""\d+\s*张(图片|图)""").containsMatchIn(signals) ||
            (signals.contains("笔记") && !Regex("""\d{1,2}:\d{2}""").containsMatchIn(signals))
        val video = Regex("""\d{1,2}:\d{2}(:\d{2})?""").containsMatchIn(signals) ||
            signals.contains("播放") || signals.contains("观看") ||
            signals.contains("视频", ignoreCase = true) && signals.contains("点赞")
        return when {
            video && !image -> ResultCardType.VIDEO
            image && !video -> ResultCardType.IMAGE_TEXT
            video -> ResultCardType.VIDEO
            image -> ResultCardType.IMAGE_TEXT
            else -> ResultCardType.UNKNOWN
        }
    }
}

enum class SortOption(val label: String, val aliases: List<String>) {
    MOST_LIKED("点赞最多", listOf("点赞最多", "最多点赞", "点赞最高", "按点赞")),
    LATEST("最新发布", listOf("最新发布", "最新", "按时间", "发布时间最新")),
    COMPREHENSIVE("综合排序", listOf("综合排序", "综合")),
    MOST_COMMENTED("最多评论", listOf("最多评论", "评论最多", "评论最高")),
    MOST_FAVORITED("收藏最多", listOf("收藏最多", "最多收藏", "收藏最高")),
    WITHIN_DAY("一天内", listOf("一天内", "24小时内", "今天")),
    WITHIN_WEEK("一周内", listOf("一周内", "7天内", "本周")),
    WITHIN_HALF_YEAR("半年内", listOf("半年内", "6个月内")),
    PUBLISH_TIME("发布时间", listOf("发布时间"))
}

data class SortRequest(
    val option: SortOption? = null,
    val onlyVideo: Boolean = false,
    val onlyImageText: Boolean = false
) {
    val isEmpty: Boolean get() = option == null && !onlyVideo && !onlyImageText
    fun describe(): String = listOfNotNull(
        option?.label,
        if (onlyVideo) "只看视频" else null,
        if (onlyImageText) "只看图文" else null
    ).joinToString("，")
}

object SearchSortParser {
    fun parse(raw: String): SortRequest {
        val compact = raw.replace(Regex("\\s+"), "")
        val option = SortOption.values().firstOrNull { opt ->
            opt.aliases.any { compact.contains(it) }
        }
        return SortRequest(
            option = option,
            onlyVideo = compact.contains("只看视频") || compact.contains("只要视频") ||
                Regex("(点赞最多|最多点赞|最新发布|最新)的视频").containsMatchIn(compact),
            onlyImageText = compact.contains("只看图文") || compact.contains("只要图文") ||
                compact.contains("只看图片")
        )
    }

    fun isSortCommand(raw: String): Boolean {
        val compact = raw.replace(Regex("\\s+"), "")
        if (compact.length > 24) return false
        return parse(compact).let { !it.isEmpty } &&
            listOf("排", "排序", "筛选", "只看", "最新", "点赞最多", "最多", "一天内", "一周内", "半年内")
                .any { compact.contains(it) }
    }
}

object SearchFilterPanel {
    fun findFilterButton(nodes: List<EmbeddedNodeSnapshot>): EmbeddedNodeSnapshot? =
        nodes.filter { it.hasBounds && it.isVisibleToUser && it.isEnabled }
            .firstOrNull {
                it.text.trim() == "筛选" || it.contentDescription.trim() == "筛选" ||
                    it.contentDescription.contains("筛选")
            }

    fun findOption(
        nodes: List<EmbeddedNodeSnapshot>,
        option: SortOption
    ): EmbeddedNodeSnapshot? =
        nodes.filter { it.hasBounds && it.isVisibleToUser && it.isEnabled }
            .filter { node ->
                val label = node.text.trim().ifBlank { node.contentDescription.trim() }
                option.aliases.any { label == it || label.contains(it) }
            }
            .minByOrNull { (it.tapRight - it.tapLeft).toLong() * (it.tapBottom - it.tapTop) }

    fun visibleOptions(nodes: List<EmbeddedNodeSnapshot>): List<String> =
        SortOption.values().filter { findOption(nodes, it) != null }.map { it.label }

    fun notFoundMessage(option: SortOption, nodes: List<EmbeddedNodeSnapshot>): String {
        val visible = visibleOptions(nodes)
        return if (visible.isEmpty()) {
            "筛选里没找到「${option.label}」，也没看到其他排序选项，没有乱点。"
        } else {
            "筛选里没找到「${option.label}」，看到的选项有：${visible.joinToString("、")}。说其中一个我就按那个排。"
        }
    }

    fun isSelected(node: EmbeddedNodeSnapshot): Boolean =
        node.isSelected || node.isChecked ||
            node.contentDescription.contains("已选") || node.text.contains("已选")
}
