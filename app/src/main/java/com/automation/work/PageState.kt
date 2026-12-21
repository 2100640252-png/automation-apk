package com.automation.work

/**
 * v5.8.2 页面状态机：同一包名前台不等于同一页面。
 * 视频流、搜索页、搜索结果、视频详情、评论区布局完全不同，
 * 每一步先判页面类型、等页面稳定、验证转场，再重新语义识别；
 * 视频流学到的坐标不盲用到搜索/详情页。
 */
enum class PageState(val label: String) {
    VIDEO_FEED("视频流"),
    SEARCH_PAGE("搜索页"),
    SEARCH_RESULTS("搜索结果页"),
    VIDEO_DETAIL("视频详情"),
    COMMENT_PANEL("评论区"),
    LIVE("直播页"),
    AD("广告页"),
    IMAGE_TEXT("图文页"),
    UNKNOWN("未知页面")
}

data class PageStateResult(
    val state: PageState,
    val evidence: String,
    val keyboardPresent: Boolean,
    val hasCommentEntry: Boolean,
    val hasCommentInput: Boolean
) {
    fun describe(expected: String = ""): String =
        "当前页面=${state.label}（$evidence），键盘=${if (keyboardPresent) "已打开" else "未打开"}，" +
            "评论入口=${if (hasCommentEntry) "有" else "无"}，" +
            "评论输入栏=${if (hasCommentInput) "有" else "无"}" +
            if (expected.isBlank()) "" else "，期望页面=$expected"
}

object PageStateDetector {

    fun detect(
        nodes: List<EmbeddedNodeSnapshot>,
        recognition: SemanticRecognition,
        screenWidth: Int,
        screenHeight: Int,
        keyboardPresent: Boolean,
        query: String = ""
    ): PageStateResult {
        val labels = nodes
            .filter { it.isVisibleToUser && !it.isPassword }
            .flatMap { listOf(it.text, it.contentDescription, it.hintText) }
            .map { it.trim() }
            .filter { it.isNotBlank() }
        fun has(vararg keys: String): Boolean =
            labels.any { label -> keys.any { label.contains(it) } }
        fun exact(vararg keys: String): Boolean =
            labels.any { it in keys }

        val hasCommentEntry = recognition.match(SemanticRole.COMMENT_ENTRY) != null
        // v5.8.4 真机证据：搜索结果页顶部搜索框获焦时 INPUT 也会命中，
        // 被误报成“评论输入栏=有”。评论输入栏必须有评论专属证据：
        // COMMENT_INPUT 命中，或位于屏幕下半部的 INPUT 且不是搜索框本身。
        val searchInputBounds = recognition.candidatesFor(SemanticRole.SEARCH_INPUT)
            .filter { it.score >= SemanticControlMatcher.ACCEPT_SCORE }
            .map {
                listOf(it.node.tapLeft, it.node.tapTop, it.node.tapRight, it.node.tapBottom)
            }.toSet()
        val bottomInput = recognition.candidatesFor(SemanticRole.INPUT).any { candidate ->
            val node = candidate.node
            val cy = if (screenHeight > 0) {
                (node.tapTop + node.tapBottom) / 2f / screenHeight
            } else 0f
            candidate.score >= SemanticControlMatcher.ACCEPT_SCORE && cy >= 0.50f &&
                listOf(node.tapLeft, node.tapTop, node.tapRight, node.tapBottom) !in searchInputBounds
        }
        val hasCommentInput = recognition.match(SemanticRole.COMMENT_INPUT) != null || bottomInput
        val hasLike = recognition.match(SemanticRole.LIKE) != null
        val hasShare = recognition.match(SemanticRole.SHARE) != null
        val topSearchInput = recognition.candidatesFor(SemanticRole.SEARCH_INPUT)
            .any { candidate ->
                candidate.score >= SemanticControlMatcher.ACCEPT_SCORE &&
                    screenHeight > 0 &&
                    (candidate.node.tapTop + candidate.node.tapBottom) / 2f / screenHeight <= 0.40f
            }
        val tabLabels = listOf(
            "综合", "视频", "用户", "直播", "图文", "商品", "音乐",
            "All", "Videos", "Shorts", "Users", "Channels", "Top", "Latest", "People"
        )
        val resultTabs = tabLabels.count { exact(it) }
        // v5.9.0 真机证据：抖音结果页顶部有综合/视频/用户/商品/直播/音乐
        // 分类标签行，旧分类把“直播”标签当直播页。标签必须在顶部带内
        // 逐个计数，搜索框含关键词 + 键盘关闭即真结果页，优先于直播判定。
        val topTabs = if (screenHeight > 0) {
            tabLabels.count { tab ->
                nodes.any { node ->
                    node.isVisibleToUser && !node.isPassword && node.hasBounds &&
                        (node.text.trim() == tab || node.contentDescription.trim() == tab) &&
                        (node.tapTop + node.tapBottom) / 2f / screenHeight <= 0.22f
                }
            }
        } else 0
        val queryVisible = query.isNotBlank() &&
            labels.any { it.contains(query, ignoreCase = true) }
        val searchBoxKeyword = query.isNotBlank() && nodes.any { node ->
            node.isVisibleToUser && node.isEditable && node.hasBounds &&
                screenHeight > 0 &&
                (node.tapTop + node.tapBottom) / 2f / screenHeight <= 0.20f &&
                node.text.contains(query, ignoreCase = true)
        }
        val tabbedResults = !keyboardPresent && topTabs >= 3 &&
            (searchBoxKeyword || (topSearchInput && queryVisible))
        // v5.9.4 真机证据（快手）：结果页顶部关键词是非编辑文本
        // （text=GPT 15%,4%-78%,8%），右上角「搜索」按钮，分类标签行
        // 无字（y9%-15% 一排无标签分段），下面是「XX的作品」卡片带
        // 时长/点赞数。旧规则要求可编辑搜索框+有字标签，误判未知页面。
        fun centerY(node: EmbeddedNodeSnapshot): Float =
            if (screenHeight > 0) (node.tapTop + node.tapBottom) / 2f / screenHeight else 1f
        fun centerX(node: EmbeddedNodeSnapshot): Float =
            if (screenWidth > 0) (node.tapLeft + node.tapRight) / 2f / screenWidth else 0f
        val topKeywordBar = query.isNotBlank() && nodes.any { node ->
            node.isVisibleToUser && !node.isPassword && node.hasBounds &&
                centerY(node) <= 0.12f && centerX(node) <= 0.70f &&
                (node.tapRight - node.tapLeft).toFloat() / screenWidth.coerceAtLeast(1) >= 0.25f &&
                node.text.contains(query, ignoreCase = true)
        }
        val topSearchButton = nodes.any { node ->
            node.isVisibleToUser && node.hasBounds && centerY(node) <= 0.12f &&
                centerX(node) >= 0.70f &&
                (node.text.trim() == "搜索" || node.contentDescription.trim() == "搜索" ||
                    node.text.trim() == "Search" || node.contentDescription.trim() == "Search")
        }
        // 无字分类标签行：顶部带内一排无标签可点击分段（快手 y9%-15%）。
        val structuralTabRow = nodes.count { node ->
            node.isVisibleToUser && node.hasBounds && node.isClickable &&
                node.text.isBlank() && node.contentDescription.isBlank() &&
                centerY(node) in 0.07f..0.18f &&
                (node.tapRight - node.tapLeft).toFloat() / screenWidth.coerceAtLeast(1) in 0.05f..0.30f &&
                (node.tapBottom - node.tapTop).toFloat() / screenHeight.coerceAtLeast(1) <= 0.10f
        } >= 4
        val workCardSignals = labels.count { label ->
            label.contains("的作品") ||
                Regex("""\d+(\.\d+)?万""").containsMatchIn(label)
        }
        val kuaishouResults = !keyboardPresent && topKeywordBar && topSearchButton &&
            (structuralTabRow || workCardSignals >= 1) && workCardSignals >= 1
        // v5.8.6：真结果卡信号——时长/播放/观看/点赞计数。建议行只有
        // 联想词，没有这些信号，不能冒充结果页（真机误报命中10条）。
        val durationRegex = Regex("""\b\d{1,2}:\d{2}(:\d{2})?\b""")
        val cardSignals = labels.count { label ->
            durationRegex.containsMatchIn(label) ||
                label.contains("播放") || label.contains("次观看") ||
                label.contains("views", ignoreCase = true) ||
                Regex("""(点赞|喜欢|赞)\s*[0-9]""").containsMatchIn(label)
        }
        val trueResults = tabbedResults || kuaishouResults || (!keyboardPresent && cardSignals >= 1 &&
            (resultTabs >= 3 || (resultTabs >= 1 && topSearchInput) || cardSignals >= 2))

        val (state, evidence) = when {
            has("放大评论区") || (hasCommentInput && has("条评论", "全部评论", "评论区")) ||
                (hasCommentInput && has("Comments", "Add a comment", "Add comment")) ->
                PageState.COMMENT_PANEL to "评论输入栏/评论区标识可见"
            trueResults ->
                PageState.SEARCH_RESULTS to
                    ("真结果页：键盘已关闭，顶部分类标签$topTabs 个" +
                        (if (structuralTabRow) "（含无字标签行）" else "") +
                        "，顶部搜索栏含关键词，结果卡信号${cardSignals + workCardSignals} 个")
            // “直播”分类标签不是直播间；直播页要有直播间信号且无搜索标签行。
            topTabs < 3 && (exact("直播中", "进入直播间") ||
                has("直播间", "观众", "礼物", "主播") && !hasCommentEntry) ->
                PageState.LIVE to "直播间标识可见且无视频评论入口"
            has("广告", "立即下载", "立即购买") && !hasCommentEntry ->
                PageState.AD to "广告标识可见且无视频评论入口"
            topSearchInput && !hasLike ->
                PageState.SEARCH_PAGE to
                    if (keyboardPresent) "搜索建议页：顶部搜索框可见且键盘打开，建议行不算结果"
                    else "顶部搜索输入框可见，未见真结果卡"
            hasLike && hasCommentEntry && hasShare &&
                has("返回", "关注", "Subscribe", "Subscribed", "Follow", "Following") &&
                exact("首页", "精选", "Home", "For You").not() ->
                PageState.VIDEO_DETAIL to "点赞/评论/分享操作栏与返回/关注可见"
            hasLike && hasCommentEntry && hasShare ->
                PageState.VIDEO_FEED to "点赞/评论/分享右侧操作栏可见"
            hasCommentInput ->
                PageState.COMMENT_PANEL to "评论输入栏可见"
            exact("图文") && !hasCommentEntry ->
                PageState.IMAGE_TEXT to "图文标识可见且无评论入口"
            else -> PageState.UNKNOWN to "未见足够页面标识"
        }
        return PageStateResult(
            state = state,
            evidence = evidence,
            keyboardPresent = keyboardPresent,
            hasCommentEntry = hasCommentEntry,
            hasCommentInput = hasCommentInput
        )
    }

    /** 节点树签名：连续两次相同视为页面已稳定。 */
    fun signature(nodes: List<EmbeddedNodeSnapshot>): Int =
        nodes.filter { it.isVisibleToUser && it.hasBounds }
            .fold(17) { acc, node ->
                var hash = acc * 31 + node.text.hashCode()
                hash = hash * 31 + node.contentDescription.hashCode()
                hash = hash * 31 + node.tapLeft
                hash = hash * 31 + node.tapTop
                hash * 31 + node.tapRight + node.tapBottom
            }
}
