package com.automation.work

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * 单服务语义识别器（v5.7.8）。
 *
 * AutomationService 自己读取无障碍树并调用这里的纯逻辑，不再依赖
 * EmbeddedCaptureService / 外部响应器，也不需要用户逐个标点。
 * 识别顺序：明确的文字/描述/resource-id 语义优先；抖音/快手纯图标
 * 右侧操作栏和右上角搜索图标只在几何、顺序、计数证据都强时才推断。
 * 证据弱或候选互相冲突时返回候选与拒绝原因，绝不猜着点击。
 */
enum class SemanticRole(val label: String, val step: String) {
    SEARCH_ENTRY("搜索", "SEARCH_ENTRY"),
    SEARCH_INPUT("搜索输入框", "SEARCH_INPUT"),
    SEARCH_SUBMIT("搜索提交", "SEARCH_SUBMIT"),
    COMMENT_ENTRY("评论", "COMMENT_ENTRY"),
    COMMENT_INPUT("评论输入栏", "COMMENT_INPUT"),
    INPUT("输入框", "INPUT"),
    SEND("发送", "SEND"),
    LIKE("点赞", "LIKE"),
    FAVORITE("收藏", "FAVORITE"),
    SHARE("分享", "SHARE")
}

data class SemanticCandidate(
    val role: SemanticRole,
    val node: EmbeddedNodeSnapshot,
    val score: Int,
    val evidence: String
) {
    val confidencePercent: Int get() = score.coerceIn(0, 97)
    fun centerXFraction(screenWidth: Int): Float =
        if (screenWidth > 0) ((node.tapLeft + node.tapRight) / 2f / screenWidth).coerceIn(0f, 1f) else 0f
    fun centerYFraction(screenHeight: Int): Float =
        if (screenHeight > 0) ((node.tapTop + node.tapBottom) / 2f / screenHeight).coerceIn(0f, 1f) else 0f

    fun describe(screenWidth: Int, screenHeight: Int): String {
        fun pct(v: Float): Int = (v * 100).toInt()
        val left = if (screenWidth > 0) node.tapLeft * 100 / screenWidth else 0
        val top = if (screenHeight > 0) node.tapTop * 100 / screenHeight else 0
        val right = if (screenWidth > 0) node.tapRight * 100 / screenWidth else 0
        val bottom = if (screenHeight > 0) node.tapBottom * 100 / screenHeight else 0
        return "${role.label} 候选：中心=(${pct(centerXFraction(screenWidth))}%,${pct(centerYFraction(screenHeight))}%)，" +
            "范围=[$left%,$top%]-[$right%,$bottom%]，置信度=$confidencePercent%，证据=$evidence"
    }
}

data class SemanticRecognition(
    val matches: Map<SemanticRole, SemanticCandidate>,
    val candidates: List<SemanticCandidate>,
    val notes: List<String>
) {
    fun match(role: SemanticRole): SemanticCandidate? = matches[role]
    fun candidatesFor(role: SemanticRole): List<SemanticCandidate> =
        candidates.filter { it.role == role }.sortedByDescending { it.score }
}

data class SavedPointSet(
    val folderName: String,
    val category: CoordCategory,
    val platform: String,
    val steps: List<CoordStep>,
    val selected: Boolean = false
)

data class SavedCommentResolution(
    val steps: List<CoordStep>?,
    val folderName: String = "",
    val logs: List<String> = emptyList()
)

data class ScoredSearchResult(
    val text: String,
    val score: Int,
    val evidence: String
)

object SemanticControlMatcher {
    const val ACCEPT_SCORE = 58
    private const val REPORT_SCORE = 35
    private const val AMBIGUITY_GAP = 6

    private val synonyms: Map<SemanticRole, List<String>> = mapOf(
        SemanticRole.SEARCH_ENTRY to listOf("搜一搜", "搜索", "查找", "search", "find", "magnifier", "explore"),
        SemanticRole.SEARCH_INPUT to listOf("搜索", "搜一搜", "查找", "search", "find", "query"),
        SemanticRole.SEARCH_SUBMIT to listOf("搜索", "搜一搜", "查找", "search", "find"),
        SemanticRole.COMMENT_ENTRY to listOf("评论", "留言", "addacomment", "comment", "comments", "reply", "replies"),
        SemanticRole.COMMENT_INPUT to listOf(
            // v5.8.1 快手真机：desc=评论框此时你最想@的是...，editable=false。
            "评论框", "此时你最想", "留下你的精彩评论", "想说点什么", "说点什么",
            "发评论", "写评论", "输入评论", "评论输入", "评论一下", "留下你的评论", "留下评论",
            "addcomment", "writecomment", "leavecomment", "postacomment",
            "replyto", "whatshappening", "留下你的想法", "comment"
        ),
        SemanticRole.INPUT to listOf(
            "评论框", "此时你最想", "留下你的精彩评论", "想说点什么", "说点什么",
            "发评论", "写评论", "评论", "留下", "输入", "addacomment",
            "comment", "reply", "message", "whatshappening"
        ),
        SemanticRole.SEND to listOf("发送", "发布", "发表", "send", "post", "publish", "submit", "reply"),
        SemanticRole.LIKE to listOf("点赞", "赞", "like", "liked", "digg", "heart"),
        SemanticRole.FAVORITE to listOf("收藏", "favorite", "favourite", "collect", "bookmark", "save", "star"),
        SemanticRole.SHARE to listOf("分享", "转发", "share", "repost", "retweet", "forward")
    )

    private val resourceTokens: Map<SemanticRole, List<String>> = mapOf(
        SemanticRole.SEARCH_ENTRY to listOf("search", "magnifier", "find"),
        SemanticRole.SEARCH_INPUT to listOf("search", "query", "keyword"),
        SemanticRole.SEARCH_SUBMIT to listOf("search", "submit", "find"),
        SemanticRole.COMMENT_ENTRY to listOf("comment", "reply"),
        SemanticRole.COMMENT_INPUT to listOf("comment", "reply"),
        SemanticRole.INPUT to listOf("comment", "reply", "input", "edit"),
        SemanticRole.SEND to listOf("send", "post", "publish", "submit", "reply"),
        SemanticRole.LIKE to listOf("like", "digg", "heart", "praise"),
        SemanticRole.FAVORITE to listOf("favorite", "favourite", "collect", "bookmark", "star"),
        SemanticRole.SHARE to listOf("share", "repost", "forward")
    )

    fun recognize(
        nodes: List<EmbeddedNodeSnapshot>,
        screenWidth: Int,
        screenHeight: Int,
        foregroundPackage: String = ""
    ): SemanticRecognition {
        val usable = nodes.filter {
            it.hasBounds && !it.isPassword && it.isVisibleToUser && it.isEnabled
        }
        val all = mutableListOf<SemanticCandidate>()
        for (role in SemanticRole.values()) {
            all += semanticCandidates(role, usable, screenWidth, screenHeight)
        }
        all += structuralCandidates(usable, screenWidth, screenHeight, foregroundPackage)

        val deduped = dedupe(all, screenWidth, screenHeight)
            .filter { it.score >= REPORT_SCORE }
            .sortedWith(compareBy<SemanticCandidate> { it.role.ordinal }.thenByDescending { it.score })
        val matches = mutableMapOf<SemanticRole, SemanticCandidate>()
        val notes = mutableListOf<String>()
        for (role in SemanticRole.values()) {
            val roleCandidates = deduped.filter { it.role == role }.sortedByDescending { it.score }
            val best = roleCandidates.firstOrNull() ?: continue
            if (best.score < ACCEPT_SCORE) {
                notes += "${role.label}证据不足：最高 ${best.score} 分，未达到 $ACCEPT_SCORE 分，不点击"
                continue
            }
            val rival = roleCandidates.drop(1).firstOrNull {
                !sameTarget(best.node, it.node, screenWidth, screenHeight)
            }
            if (rival != null && rival.score >= ACCEPT_SCORE && best.score - rival.score <= AMBIGUITY_GAP) {
                notes += "${role.label}候选冲突：最高 ${best.score} 分与次高 ${rival.score} 分太接近，不点击"
                continue
            }
            matches[role] = best
        }
        return SemanticRecognition(matches, deduped, notes)
    }

    fun match(
        role: SemanticRole,
        nodes: List<EmbeddedNodeSnapshot>,
        screenWidth: Int,
        screenHeight: Int,
        foregroundPackage: String = ""
    ): SemanticCandidate? = recognize(nodes, screenWidth, screenHeight, foregroundPackage).match(role)

    private fun semanticCandidates(
        role: SemanticRole,
        nodes: List<EmbeddedNodeSnapshot>,
        screenWidth: Int,
        screenHeight: Int
    ): List<SemanticCandidate> {
        val result = mutableListOf<SemanticCandidate>()
        for (node in nodes) {
            if (!roleAcceptsNode(role, node)) continue
            var bestScore = 0
            var bestEvidence = ""

            fun consider(score: Int, evidence: String) {
                if (score > bestScore) {
                    bestScore = score
                    bestEvidence = evidence
                }
            }

            resourceEvidence(role, node.viewIdResourceName)?.let {
                consider(56, "resource-id=$it")
            }
            resourceEvidence(role, node.parentViewIdResourceName)?.let {
                consider(46, "父节点resource-id=$it")
            }

            labelScore(role, node.contentDescription, base = 46)?.let { (score, keyword) ->
                consider(score, "contentDescription「${node.contentDescription.trim().take(40)}」含$keyword")
            }
            labelScore(role, node.text, base = 42)?.let { (score, keyword) ->
                consider(score, "文字「${node.text.trim().take(40)}」含$keyword")
            }
            labelScore(role, node.hintText, base = 44)?.let { (score, keyword) ->
                consider(score, "hint「${node.hintText.trim().take(40)}」含$keyword")
            }
            labelScore(role, node.childContentDescription, base = 34)?.let { (score, keyword) ->
                consider(score, "子节点描述含$keyword")
            }
            labelScore(role, node.childText, base = 32)?.let { (score, keyword) ->
                consider(score, "子节点文字含$keyword")
            }
            labelScore(role, node.parentContentDescription, base = 32)?.let { (score, keyword) ->
                consider(score, "父节点描述含$keyword")
            }
            labelScore(role, node.parentText, base = 30)?.let { (score, keyword) ->
                consider(score, "父节点文字含$keyword")
            }

            if (bestScore == 0) {
                // v5.8.0：键盘打开后，目标窗口里已获焦点的无标签编辑框就是输入框；
                // 不能再要求 hint/文字/resource-id 才承认它。
                val widthFrac = if (screenWidth > 0) {
                    (node.tapRight - node.tapLeft).toFloat() / screenWidth
                } else 0f
                val cy = if (screenHeight > 0) {
                    (node.tapTop + node.tapBottom) / 2f / screenHeight
                } else 0f
                when {
                    node.isEditable && node.isFocused &&
                        role in setOf(SemanticRole.INPUT, SemanticRole.SEARCH_INPUT) -> {
                        bestScore = 72
                        bestEvidence = "输入框已获焦点（无标签也可识别）"
                    }
                    node.isEditable && role == SemanticRole.INPUT &&
                        widthFrac >= 0.32f && cy >= 0.42f -> {
                        bestScore = 48
                        bestEvidence = "底部宽编辑框（评论输入区几何）"
                    }
                    node.isEditable && role == SemanticRole.SEARCH_INPUT &&
                        widthFrac >= 0.32f && cy <= 0.34f -> {
                        bestScore = 48
                        bestEvidence = "顶部宽编辑框（搜索输入区几何）"
                    }
                    else -> continue
                }
            }
            var score = bestScore
            val evidenceParts = mutableListOf(bestEvidence)
            if (node.isClickable || node.parentClickable) {
                score += 12
                evidenceParts += "可点击"
            }
            if (node.isEditable && role in setOf(
                    SemanticRole.SEARCH_ENTRY, SemanticRole.SEARCH_INPUT,
                    SemanticRole.COMMENT_INPUT, SemanticRole.INPUT
                )
            ) {
                score += 8
                evidenceParts += "可编辑"
            }
            if (node.isFocused && (role == SemanticRole.INPUT || role == SemanticRole.SEARCH_INPUT)) {
                score += 10
                evidenceParts += "已获焦点"
            }
            if ((node.isSelected || node.isChecked || node.isCheckable) &&
                role in setOf(SemanticRole.LIKE, SemanticRole.FAVORITE)
            ) {
                score += 4
                evidenceParts += "可选中状态"
            }
            val geometry = geometryScore(role, node, screenWidth, screenHeight)
            if (geometry > 0) {
                score += geometry
                evidenceParts += "位置符合${role.label}"
            }
            if ((node.text + node.contentDescription).any { it.isDigit() } &&
                role in setOf(SemanticRole.COMMENT_ENTRY, SemanticRole.LIKE, SemanticRole.FAVORITE, SemanticRole.SHARE)
            ) {
                score += 3
                evidenceParts += "带计数"
            }
            // v5.8.1：底部整宽容器/评论框会因子节点文字被误认成评论入口/发送；
            // 整宽底部条本身是评论输入栏，不是右侧评论入口，也不是发送键。
            val nodeWidthFrac = if (screenWidth > 0) {
                (node.tapRight - node.tapLeft).toFloat() / screenWidth
            } else 0f
            val nodeCy = if (screenHeight > 0) {
                (node.tapTop + node.tapBottom) / 2f / screenHeight
            } else 0f
            if (role in setOf(
                    SemanticRole.COMMENT_ENTRY, SemanticRole.SEND,
                    SemanticRole.LIKE, SemanticRole.FAVORITE, SemanticRole.SHARE
                ) && nodeWidthFrac >= 0.45f && nodeCy >= 0.80f
            ) {
                score -= 38
                evidenceParts += "底部整宽条降权（非入口/发送键）"
            }
            // 正文长句里顺带出现关键词不能当按钮；resource-id/hint 命中不受此限制。
            val labelLength = max(node.text.trim().length, node.contentDescription.trim().length)
            if (labelLength > 28 && !bestEvidence.startsWith("resource-id") && !bestEvidence.startsWith("hint")) {
                score -= 22
                evidenceParts += "长文本降权"
            }
            result += SemanticCandidate(role, node, score, evidenceParts.joinToString("；"))
        }
        return result
    }

    private fun roleAcceptsNode(role: SemanticRole, node: EmbeddedNodeSnapshot): Boolean = when (role) {
        SemanticRole.SEARCH_ENTRY -> true
        SemanticRole.SEARCH_INPUT, SemanticRole.INPUT -> node.isEditable
        SemanticRole.COMMENT_INPUT -> true
        SemanticRole.SEARCH_SUBMIT, SemanticRole.COMMENT_ENTRY, SemanticRole.SEND,
        SemanticRole.LIKE, SemanticRole.FAVORITE, SemanticRole.SHARE -> !node.isEditable
    }

    private fun labelScore(role: SemanticRole, raw: String, base: Int): Pair<Int, String>? {
        val trimmed = raw.trim()
        if (trimmed.isBlank()) return null
        val normalized = EmbeddedPointMatcher.normalize(trimmed)
        val keyword = synonyms[role].orEmpty().firstOrNull {
            normalized.contains(EmbeddedPointMatcher.normalize(it))
        } ?: return null
        var score = base
        val keywordNorm = EmbeddedPointMatcher.normalize(keyword)
        if (normalized == keywordNorm) score += 8
        else if (trimmed.length <= 14) score += 4
        else if (trimmed.length > 28) score -= 8
        return score to keyword
    }

    private fun resourceEvidence(role: SemanticRole, resourceId: String): String? {
        if (resourceId.isBlank()) return null
        val tail = resourceId.substringAfterLast('/').lowercase()
        val tokens = tail.split(Regex("[^a-z0-9]+")).filter { it.isNotBlank() }.toMutableSet()
        // commentBtn / btnComment 一类驼峰 id 也拆开。
        tail.replace(Regex("([a-z])([A-Z])"), "$1_$2").lowercase()
            .split(Regex("[^a-z0-9]+")).filter { it.isNotBlank() }.forEach { tokens += it }
        val hit = resourceTokens[role].orEmpty().firstOrNull { token ->
            token in tokens || tail == token || tail.startsWith("${token}_") || tail.endsWith("_$token")
        } ?: return null
        return "$tail($hit)"
    }

    private fun geometryScore(
        role: SemanticRole,
        node: EmbeddedNodeSnapshot,
        screenWidth: Int,
        screenHeight: Int
    ): Int {
        if (screenWidth <= 0 || screenHeight <= 0) return 0
        val cx = (node.tapLeft + node.tapRight) / 2f / screenWidth
        val cy = (node.tapTop + node.tapBottom) / 2f / screenHeight
        val widthFrac = (node.tapRight - node.tapLeft).toFloat() / screenWidth
        return when (role) {
            SemanticRole.SEARCH_ENTRY -> when {
                cy <= 0.16f && cx >= 0.72f -> 12
                cy <= 0.18f -> 8
                cy <= 0.28f -> 3
                else -> 0
            }
            SemanticRole.SEARCH_INPUT -> if (cy <= 0.30f) 10 else 2
            SemanticRole.SEARCH_SUBMIT -> when {
                cy <= 0.30f && cx >= 0.68f -> 10
                cy <= 0.30f -> 5
                else -> 0
            }
            SemanticRole.COMMENT_ENTRY, SemanticRole.LIKE, SemanticRole.FAVORITE, SemanticRole.SHARE -> when {
                cx >= 0.82f && cy in 0.30f..0.92f -> 12
                cx >= 0.72f && cy in 0.25f..0.95f -> 6
                else -> 0
            }
            SemanticRole.COMMENT_INPUT -> when {
                cy >= 0.72f && widthFrac >= 0.28f -> 14
                cy >= 0.72f -> 9
                cy >= 0.58f -> 4
                else -> 0
            }
            SemanticRole.INPUT -> when {
                cy >= 0.55f -> 8
                node.isFocused -> 6
                else -> 0
            }
            SemanticRole.SEND -> when {
                cy >= 0.45f && cx >= 0.62f -> 10
                cy >= 0.45f -> 5
                else -> 0
            }
        }
    }

    private data class RailGroup(
        val node: EmbeddedNodeSnapshot,
        val centerX: Float,
        val centerY: Float,
        val hasCount: Boolean,
        val avatarLike: Boolean,
        val explicitRoles: Set<SemanticRole>
    )

    private fun structuralCandidates(
        nodes: List<EmbeddedNodeSnapshot>,
        screenWidth: Int,
        screenHeight: Int,
        foregroundPackage: String
    ): List<SemanticCandidate> {
        if (screenWidth <= 0 || screenHeight <= 0) return emptyList()
        val result = mutableListOf<SemanticCandidate>()
        result += structuralSearchIcon(nodes, screenWidth, screenHeight, foregroundPackage)
        result += structuralActionRail(nodes, screenWidth, screenHeight, foregroundPackage)
        result += structuralComposerSend(nodes, screenWidth, screenHeight)
        result += structuralComposerInput(nodes, screenWidth, screenHeight)
        result += structuralSearchSubmit(nodes, screenWidth, screenHeight)
        return result
    }


    /**
     * v5.8.4 简化链路：搜索栏右端页面可见的「搜索」按钮优先于键盘回车。
     * 只认顶部、右侧、文字/描述恰为「搜索」的可点击小按钮，避免与
     * 搜索框提示、相关搜索、建议行混淆导致候选冲突而改用 IME 回车。
     */
    private fun structuralSearchSubmit(
        nodes: List<EmbeddedNodeSnapshot>,
        screenWidth: Int,
        screenHeight: Int
    ): List<SemanticCandidate> {
        val buttons = nodes.filter { node ->
            if (node.isEditable) return@filter false
            val label = listOf(
                node.text, node.contentDescription, node.childText,
                node.childContentDescription, node.hintText
            ).map { it.trim().trim('，', ',', '。', '、', '：', ':', ' ') }
            val exactLabel = label.any {
                it == "搜索" || it.equals("Search", ignoreCase = true) ||
                    it == "搜索按钮" || it.equals("Search button", ignoreCase = true)
            }
            if (!exactLabel) return@filter false
            val cx = (node.tapLeft + node.tapRight) / 2f / screenWidth
            val cy = (node.tapTop + node.tapBottom) / 2f / screenHeight
            val widthFrac = (node.tapRight - node.tapLeft).toFloat() / screenWidth
            val heightFrac = (node.tapBottom - node.tapTop).toFloat() / screenHeight
            // v5.8.6 真机：抖音搜索页右端「搜索」文字按钮可能自身/父节点
            // 都不报 clickable，键盘打开时旧规则漏检改走 IME 回车。
            // 顶部右端+恰为搜索+小按钮几何足够证据，坐标点击不依赖 clickable。
            cx >= 0.70f && cy <= 0.15f && widthFrac in 0.03f..0.34f &&
                heightFrac in 0.015f..0.12f
        }
        return groupByTapTarget(buttons, screenWidth, screenHeight).map { node ->
            SemanticCandidate(
                SemanticRole.SEARCH_SUBMIT,
                node,
                90,
                "页面可见「搜索」按钮（搜索栏右端，优先于键盘回车）"
            )
        }
    }

    /**
     * v5.8.1 评论输入栏结构兜底：快手底部评论框 editable=false，
     * 靠“评论框/此时你最想@的是...”占位文案 + 底部整宽可点击条识别。
     * 底部导航（首页/精选/拍摄/消息/我）和好友/@/表情小按钮不认：
     * 必须整宽、贴底、且带评论占位语义，无标签整宽容器不认。
     */
    private fun structuralComposerInput(
        nodes: List<EmbeddedNodeSnapshot>,
        screenWidth: Int,
        screenHeight: Int
    ): List<SemanticCandidate> {
        val placeholders = listOf(
            "评论框", "此时你最想", "说点什么", "想说点什么", "发评论", "写评论",
            "留下你的评论", "留下你的精彩评论", "留下评论", "评论一下", "输入评论"
        )
        val navLabels = setOf("首页", "精选", "拍摄", "消息", "我", "好友", "表情", "@")
        val bars = nodes.filter { node ->
            if (node.isEditable || !(node.isClickable || node.parentClickable)) return@filter false
            val widthFrac = (node.tapRight - node.tapLeft).toFloat() / screenWidth
            val heightFrac = (node.tapBottom - node.tapTop).toFloat() / screenHeight
            val cy = (node.tapTop + node.tapBottom) / 2f / screenHeight
            val bottomFrac = node.tapBottom.toFloat() / screenHeight
            val aggregate = listOf(
                node.text, node.contentDescription, node.hintText,
                node.childText, node.childContentDescription
            ).joinToString(" ")
            val trimmed = aggregate.trim()
            widthFrac >= 0.45f && heightFrac in 0.025f..0.14f &&
                cy >= 0.78f && bottomFrac >= 0.86f &&
                trimmed !in navLabels &&
                placeholders.any { aggregate.contains(it) }
        }
        return groupByTapTarget(bars, screenWidth, screenHeight).map { node ->
            val aggregate = listOf(
                node.text, node.contentDescription, node.hintText,
                node.childText, node.childContentDescription
            ).joinToString(" ")
            val hit = placeholders.firstOrNull { aggregate.contains(it) }.orEmpty()
            SemanticCandidate(
                SemanticRole.COMMENT_INPUT,
                node,
                84,
                "评论输入栏结构推断：底部整宽可点击条，占位文案含「$hit」" +
                    "（editable=false 仍认作评论框，点击后等键盘/获焦输入框）"
            )
        }
    }

    /**
     * 评论发送图标兜底：抖音/快手发送键常是输入框右侧的无标签箭头。
     * 只认与已聚焦/已填入输入框同一行、位于最右侧的启用图标；表情/@/图片
     * 等有明确语义的按钮先排除。若两个无标签图标都贴近右边缘且难以区分，
     * 返回相近分数候选，由上层冲突规则拒绝点击。
     */
    private fun structuralComposerSend(
        nodes: List<EmbeddedNodeSnapshot>,
        screenWidth: Int,
        screenHeight: Int
    ): List<SemanticCandidate> {
        val anchors = nodes.filter {
            it.isEditable && it.hasBounds && it.isVisibleToUser && it.isEnabled
        }.sortedWith(
            compareByDescending<EmbeddedNodeSnapshot> { it.isFocused && it.text.isNotBlank() }
                .thenByDescending { it.text.isNotBlank() }
                .thenByDescending { it.isFocused }
                .thenByDescending { it.bottom }
        )
        val anchor = anchors.firstOrNull() ?: return emptyList()
        val anchorCenterY = (anchor.top + anchor.bottom) / 2f
        val anchorHeight = (anchor.bottom - anchor.top).coerceAtLeast(1)
        val excludedTokens = listOf(
            "emoji", "emoticon", "sticker", "mention", "image", "photo", "picture",
            "gallery", "voice", "microphone", "mic", "gift", "plus", "add",
            "表情", "贴纸", "图片", "相册", "语音", "礼物", "添加"
        )
        val icons = nodes.filter { node ->
            if (node.isEditable || !(node.isClickable || node.parentClickable)) return@filter false
            val widthFrac = (node.tapRight - node.tapLeft).toFloat() / screenWidth
            val heightFrac = (node.tapBottom - node.tapTop).toFloat() / screenHeight
            val centerX = (node.tapLeft + node.tapRight) / 2f / screenWidth
            val centerY = (node.tapTop + node.tapBottom) / 2f
            val rightFrac = node.tapRight.toFloat() / screenWidth
            val aggregate = listOf(
                node.text, node.contentDescription, node.hintText, node.childText,
                node.childContentDescription, node.viewIdResourceName,
                node.parentViewIdResourceName
            ).joinToString(" ").lowercase()
            val explicitlyOther = excludedTokens.any { aggregate.contains(it) } ||
                aggregate.trim() == "@" || aggregate.contains(" @")
            val explicitRoles = explicitRoles(node)
            !explicitlyOther &&
                (explicitRoles.isEmpty() || SemanticRole.SEND in explicitRoles) &&
                node.tapLeft >= anchor.right - screenWidth * 0.035f &&
                centerX >= 0.76f && rightFrac >= 0.86f &&
                widthFrac in 0.032f..0.19f && heightFrac in 0.022f..0.12f &&
                abs(centerY - anchorCenterY) <= max(anchorHeight * 0.85f, screenHeight * 0.038f)
        }
        val groups = groupByTapTarget(icons, screenWidth, screenHeight)
            .sortedBy { it.tapLeft }
        if (groups.isEmpty()) return emptyList()

        val rightmost = groups.maxByOrNull { it.tapRight }!!
        return groups.map { node ->
            val gapFrac = (node.tapLeft - anchor.right).toFloat() / screenWidth
            val rightFrac = node.tapRight.toFloat() / screenWidth
            val isRightmost = node === rightmost
            var score = 50
            score += when {
                gapFrac <= 0.035f -> 14
                gapFrac <= 0.09f -> 10
                gapFrac <= 0.16f -> 5
                else -> 0
            }
            score += when {
                rightFrac >= 0.94f -> 12
                rightFrac >= 0.90f -> 9
                rightFrac >= 0.86f -> 5
                else -> 0
            }
            score += 10 // 与输入框同一行
            if (anchor.text.isNotBlank()) score += 8
            if (anchor.isFocused) score += 4
            score += 4 // 图标尺寸合理（已由过滤条件保证）
            if (isRightmost) score += 10 else score -= 10
            // 两个无标签图标都贴右边缘时不靠“最右”硬猜，保留冲突让上层拒绝。
            val rivalAtRightEdge = groups.any { other ->
                other !== node && other.tapRight.toFloat() / screenWidth >= 0.90f &&
                    abs(other.tapLeft - node.tapLeft).toFloat() / screenWidth <= 0.11f
            }
            if (rivalAtRightEdge) score = min(score, 82)
            SemanticCandidate(
                SemanticRole.SEND,
                node,
                score,
                "发送图标结构推断：与${if (anchor.isFocused) "已获焦点" else "当前"}输入框同行，" +
                    "位于输入框右侧${if (isRightmost) "最右端" else "但不是最右端"}，" +
                    "输入框${if (anchor.text.isNotBlank()) "已填入文字" else "尚未填入文字"}，" +
                    "无标签图标且已排除表情/@/图片等明确按钮" +
                    if (rivalAtRightEdge) "；右边缘另有相近无标签图标，存在歧义" else ""
            )
        }
    }

    private fun structuralSearchIcon(
        nodes: List<EmbeddedNodeSnapshot>,
        screenWidth: Int,
        screenHeight: Int,
        foregroundPackage: String
    ): List<SemanticCandidate> {
        val known = foregroundPackage in setOf(
            "com.ss.android.ugc.aweme", "com.smile.gifmaker", "org.telegram.messenger",
            "com.xingin.xhs", "com.bilibili.app.in", "com.zhiliaoapp.musically",
            "com.google.android.youtube", "com.twitter.android"
        )
        if (!known) return emptyList()
        val icons = nodes.filter { node ->
            val cx = (node.tapLeft + node.tapRight) / 2f / screenWidth
            val cy = (node.tapTop + node.tapBottom) / 2f / screenHeight
            val w = (node.tapRight - node.tapLeft).toFloat() / screenWidth
            val h = (node.tapBottom - node.tapTop).toFloat() / screenHeight
            !node.isEditable && (node.isClickable || node.parentClickable) &&
                cx >= 0.84f && cy <= 0.15f && w in 0.035f..0.18f && h in 0.025f..0.11f &&
                explicitRoles(node).isEmpty()
        }
        val groups = groupByTapTarget(icons, screenWidth, screenHeight)
        if (groups.size != 1) return emptyList()
        val node = groups.single()
        val hasTopBarContext = nodes.any {
            val cy = (it.top + it.bottom) / 2f / screenHeight
            cy <= 0.18f && (it.text.isNotBlank() || it.contentDescription.isNotBlank() || it.hintText.isNotBlank())
        }
        if (!hasTopBarContext) return emptyList()
        return listOf(
            SemanticCandidate(
                SemanticRole.SEARCH_ENTRY, node, 64,
                "结构推断：已知平台右上角唯一无标签可点击图标，且同处顶部栏"
            )
        )
    }

    private fun structuralActionRail(
        nodes: List<EmbeddedNodeSnapshot>,
        screenWidth: Int,
        screenHeight: Int,
        foregroundPackage: String
    ): List<SemanticCandidate> {
        if (foregroundPackage !in setOf("com.ss.android.ugc.aweme", "com.smile.gifmaker", "com.zhiliaoapp.musically")) {
            return emptyList()
        }
        val raw = nodes.filter { node ->
            val cx = (node.tapLeft + node.tapRight) / 2f / screenWidth
            val cy = (node.tapTop + node.tapBottom) / 2f / screenHeight
            val w = (node.tapRight - node.tapLeft).toFloat() / screenWidth
            val h = (node.tapBottom - node.tapTop).toFloat() / screenHeight
            !node.isEditable && (node.isClickable || node.parentClickable) &&
                cx >= 0.82f && cy in 0.28f..0.93f && w in 0.045f..0.25f && h in 0.035f..0.19f
        }
        val groups = groupByTapTarget(raw, screenWidth, screenHeight).map { node ->
            val aggregate = listOf(
                node.text, node.contentDescription, node.childText,
                node.childContentDescription, node.parentText, node.parentContentDescription
            ).joinToString(" ")
            RailGroup(
                node = node,
                centerX = (node.tapLeft + node.tapRight) / 2f / screenWidth,
                centerY = (node.tapTop + node.tapBottom) / 2f / screenHeight,
                hasCount = aggregate.split(Regex("\\s+")).any { isCountText(it) } ||
                    isCountText(node.text) || isCountText(node.childText),
                avatarLike = listOf(node.viewIdResourceName, node.parentViewIdResourceName)
                    .joinToString(" ").lowercase().let {
                        it.contains("avatar") || it.contains("head") || it.contains("user") || it.contains("follow")
                    } || aggregate.contains("关注") || aggregate.contains("头像"),
                explicitRoles = explicitRoles(node)
            )
        }.sortedBy { it.centerY }

        if (groups.size < 4) return emptyList()
        val xSpread = groups.maxOf { it.centerX } - groups.minOf { it.centerX }
        if (xSpread > 0.09f) return emptyList()
        val gaps = groups.zipWithNext { a, b -> b.centerY - a.centerY }
        if (gaps.any { it < 0.05f || it > 0.24f }) return emptyList()
        val countGroups = groups.count { it.hasCount }
        if (countGroups < 2) return emptyList()

        val assignments = mutableListOf<Pair<SemanticRole, RailGroup>>()
        when {
            groups.size >= 5 -> {
                // 抖音/快手视频页典型顺序：头像、点赞、评论、收藏、分享。
                // 只取最下面连续五组，避免上方额外入口污染顺序。
                val rail = groups.takeLast(5)
                if (rail.drop(1).count { it.hasCount } < 2) return emptyList()
                assignments += SemanticRole.LIKE to rail[1]
                assignments += SemanticRole.COMMENT_ENTRY to rail[2]
                assignments += SemanticRole.FAVORITE to rail[3]
                assignments += SemanticRole.SHARE to rail[4]
            }
            groups.size == 4 && (groups[0].avatarLike || !groups[0].hasCount) -> {
                // 头像 + 点赞 + 评论 + 分享；收藏缺席时不猜收藏位置。
                if (!groups[1].hasCount || !groups[2].hasCount) return emptyList()
                assignments += SemanticRole.LIKE to groups[1]
                assignments += SemanticRole.COMMENT_ENTRY to groups[2]
                assignments += SemanticRole.SHARE to groups[3]
            }
            groups.size == 4 && groups.take(3).count { it.hasCount } >= 3 -> {
                // 无头像的四动作栏：点赞、评论、收藏、分享。
                assignments += SemanticRole.LIKE to groups[0]
                assignments += SemanticRole.COMMENT_ENTRY to groups[1]
                assignments += SemanticRole.FAVORITE to groups[2]
                assignments += SemanticRole.SHARE to groups[3]
            }
            else -> return emptyList()
        }

        return assignments.mapNotNull { (role, group) ->
            // 已有明确语义标签时交给语义候选；结构推断只补纯图标/计数组。
            if (group.explicitRoles.isNotEmpty() && role !in group.explicitRoles) return@mapNotNull null
            val score = if (group.hasCount) 68 else 63
            SemanticCandidate(
                role, group.node, score,
                "结构推断：右侧竖排操作栏顺序=${role.label}，同列${groups.size}组，计数证据=${if (group.hasCount) "有" else "无"}"
            )
        }
    }

    private fun explicitRoles(node: EmbeddedNodeSnapshot): Set<SemanticRole> {
        val roles = mutableSetOf<SemanticRole>()
        for (role in SemanticRole.values()) {
            val labelHit = listOf(
                node.text, node.contentDescription, node.hintText,
                node.childText, node.childContentDescription
            ).any { labelScore(role, it, 1) != null }
            val resourceHit = resourceEvidence(role, node.viewIdResourceName) != null ||
                resourceEvidence(role, node.parentViewIdResourceName) != null
            if (labelHit || resourceHit) roles += role
        }
        return roles
    }

    private fun groupByTapTarget(
        nodes: List<EmbeddedNodeSnapshot>,
        screenWidth: Int,
        screenHeight: Int
    ): List<EmbeddedNodeSnapshot> {
        val groups = mutableListOf<MutableList<EmbeddedNodeSnapshot>>()
        for (node in nodes.sortedByDescending { (it.tapRight - it.tapLeft) * (it.tapBottom - it.tapTop) }) {
            val group = groups.firstOrNull { sameTarget(it.first(), node, screenWidth, screenHeight) }
            if (group == null) groups += mutableListOf(node) else group += node
        }
        return groups.map { group ->
            group.maxWithOrNull(
                compareBy<EmbeddedNodeSnapshot> {
                    (if (it.isClickable) 2 else 0) +
                        (if (it.text.isNotBlank() || it.contentDescription.isNotBlank()) 1 else 0)
                }.thenBy { (it.tapRight - it.tapLeft) * (it.tapBottom - it.tapTop) }
            )!!
        }
    }

    private fun dedupe(
        candidates: List<SemanticCandidate>,
        screenWidth: Int,
        screenHeight: Int
    ): List<SemanticCandidate> {
        val result = mutableListOf<SemanticCandidate>()
        for (candidate in candidates.sortedByDescending { it.score }) {
            val existingIndex = result.indexOfFirst {
                it.role == candidate.role && sameTarget(it.node, candidate.node, screenWidth, screenHeight)
            }
            if (existingIndex < 0) {
                result += candidate
            } else {
                val existing = result[existingIndex]
                if (!existing.evidence.contains(candidate.evidence)) {
                    result[existingIndex] = existing.copy(
                        evidence = (existing.evidence + "；" + candidate.evidence).take(220)
                    )
                }
            }
        }
        return result
    }

    private fun sameTarget(
        a: EmbeddedNodeSnapshot,
        b: EmbeddedNodeSnapshot,
        screenWidth: Int,
        screenHeight: Int
    ): Boolean {
        if (screenWidth <= 0 || screenHeight <= 0) return false
        val ax = (a.tapLeft + a.tapRight) / 2f / screenWidth
        val ay = (a.tapTop + a.tapBottom) / 2f / screenHeight
        val bx = (b.tapLeft + b.tapRight) / 2f / screenWidth
        val by = (b.tapTop + b.tapBottom) / 2f / screenHeight
        if (abs(ax - bx) <= 0.035f && abs(ay - by) <= 0.035f) return true
        // v5.8.1：父/子重复节点 bounds 相同或近相同（每边差 <=4% 屏宽/高）
        // 视为同一目标，去重后再判冲突；位置真正不同的候选仍保留歧义拒绝。
        val edgeClose =
            abs(a.tapLeft - b.tapLeft).toFloat() / screenWidth <= 0.04f &&
                abs(a.tapRight - b.tapRight).toFloat() / screenWidth <= 0.04f &&
                abs(a.tapTop - b.tapTop).toFloat() / screenHeight <= 0.04f &&
                abs(a.tapBottom - b.tapBottom).toFloat() / screenHeight <= 0.04f
        if (edgeClose) return true
        val overlapW = min(a.tapRight, b.tapRight) - max(a.tapLeft, b.tapLeft)
        val overlapH = min(a.tapBottom, b.tapBottom) - max(a.tapTop, b.tapTop)
        if (overlapW <= 0 || overlapH <= 0) return false
        val overlap = overlapW.toLong() * overlapH.toLong()
        val areaA = (a.tapRight - a.tapLeft).toLong() * (a.tapBottom - a.tapTop).toLong()
        val areaB = (b.tapRight - b.tapLeft).toLong() * (b.tapBottom - b.tapTop).toLong()
        val smaller = min(areaA, areaB)
        return smaller > 0 && overlap.toFloat() / smaller >= 0.82f &&
            abs(ax - bx) <= 0.08f && abs(ay - by) <= 0.08f
    }

    private fun isCountText(raw: String): Boolean {
        val text = raw.trim().replace(",", "")
        return text.matches(Regex("(?i)\\d+(\\.\\d+)?[万亿wk]?\\+?"))
    }

    /**
     * 保存点位兜底解析：先按分类+平台过滤，再按名字认评论/输入/发送，
     * 顺序不同也认；同范围缺角色、错分类、错平台都写明拒绝原因。
     */
    fun resolveSavedCommentSteps(
        sets: List<SavedPointSet>,
        platform: String
    ): SavedCommentResolution {
        val canonical = CoordStore.canonicalPlatform(platform)
        val logs = mutableListOf<String>()
        var best: SavedCommentResolution? = null
        var bestScore = Int.MIN_VALUE

        for (set in sets) {
            val setPlatform = CoordStore.canonicalPlatform(set.platform)
            val looksLikeCommentSet = set.steps.any { step ->
                val name = step.name
                name.contains("评论") || name.contains("输入") || name.contains("发送") ||
                    name.contains("comment", ignoreCase = true) ||
                    name.contains("send", ignoreCase = true)
            }
            if (set.category != CoordCategory.COMMENT) {
                if (looksLikeCommentSet) {
                    logs += "保存点位未采用：脚本夹「${set.folderName}」分类=${set.category.label}，期望=评论"
                }
                continue
            }
            if (setPlatform != canonical) {
                if (looksLikeCommentSet) {
                    logs += "保存点位未采用：脚本夹「${set.folderName}」平台=$setPlatform，期望=$canonical"
                }
                continue
            }

            val entry = findSavedRole(set.steps, SavedRole.ENTRY)
            val input = findSavedRole(set.steps, SavedRole.INPUT)
            val send = findSavedRole(set.steps, SavedRole.SEND)
            val missing = mutableListOf<String>()
            if (entry == null) missing += "评论点"
            if (input == null) missing += "输入点"
            if (send == null) missing += "发送点"
            if (missing.isNotEmpty()) {
                logs += "保存点位未采用：脚本夹「${set.folderName}」平台=$canonical 缺少${missing.joinToString("、")}"
                continue
            }

            val namedCount = listOf(entry!!, input!!, send!!).count { it.second }
            val orderBonus = if (
                set.steps.indexOf(entry.first) < set.steps.indexOf(input.first) &&
                set.steps.indexOf(input.first) < set.steps.indexOf(send.first)
            ) 2 else 0
            val score = namedCount * 10 + orderBonus + if (set.selected) 3 else 0
            val normalized = listOf(
                entry.first.copy(action = StepAction.TAP),
                input.first.copy(action = StepAction.INPUT),
                send.first.copy(action = StepAction.TAP)
            )
            logs += "保存点位可用：脚本夹「${set.folderName}」平台=$canonical，" +
                "评论点=${entry.first.name}，输入点=${input.first.name}，发送点=${send.first.name}"
            if (score > bestScore) {
                bestScore = score
                best = SavedCommentResolution(normalized, set.folderName, emptyList())
            }
        }
        return SavedCommentResolution(best?.steps, best?.folderName.orEmpty(), logs)
    }

    private enum class SavedRole { ENTRY, INPUT, SEND }

    private fun findSavedRole(
        steps: List<CoordStep>,
        role: SavedRole
    ): Pair<CoordStep, Boolean>? {
        fun usable(step: CoordStep): Boolean =
            step.action != StepAction.SWIPE && step.action != StepAction.WAIT &&
                step.xFrac in 0f..1f && step.yFrac in 0f..1f

        val named = steps.firstOrNull { step ->
            if (!usable(step)) return@firstOrNull false
            val name = step.name.trim()
            val lower = name.lowercase()
            when (role) {
                SavedRole.ENTRY ->
                    (name.contains("评论点") || name.contains("评论入口") || lower.contains("comment")) &&
                        !name.contains("输入") && !name.contains("发送")
                SavedRole.INPUT ->
                    name.contains("输入点") || name.contains("评论输入") || name.contains("输入框") ||
                        lower.contains("input")
                SavedRole.SEND ->
                    name.contains("发送点") || name.contains("发布点") || name.contains("发送") ||
                        lower.contains("send") || lower.contains("post")
            }
        }
        if (named != null) return named to true

        val inputIndex = steps.indexOfFirst { it.action == StepAction.INPUT && usable(it) }
        val fallback = when (role) {
            SavedRole.ENTRY -> steps.firstOrNull {
                usable(it) && (it.action == StepAction.TAP || it.action == StepAction.LONG_PRESS) &&
                    (inputIndex < 0 || steps.indexOf(it) < inputIndex)
            }
            SavedRole.INPUT -> steps.getOrNull(inputIndex)
            SavedRole.SEND -> steps.drop(max(0, inputIndex + 1)).firstOrNull {
                usable(it) && (it.action == StepAction.TAP || it.action == StepAction.LONG_PRESS)
            }
        }
        return fallback?.let { it to false }
    }

    /**
     * 平台搜索结果可见文字评分：只认用户原词、#话题形式和去#形式；
     * 不 invent 同义词、不 invent 链接。相同文字去重，命中排前。
     */
    fun scoreSearchResults(texts: List<String>, query: String): List<ScoredSearchResult> {
        val q = query.trim()
        val bare = q.removePrefix("#").trim()
        val variants = listOf(q, bare, "#$bare", "＃$bare")
            .filter { it.isNotBlank() }
            .distinct()
        val seen = mutableSetOf<String>()
        val scored = mutableListOf<Pair<Int, ScoredSearchResult>>()
        texts.forEachIndexed { index, raw ->
            val text = raw.replace(Regex("\\s+"), " ").trim().take(160)
            if (text.isBlank()) return@forEachIndexed
            val key = EmbeddedPointMatcher.normalize(text)
            if (key.isBlank() || !seen.add(key)) return@forEachIndexed
            var score = 0
            var evidence = "可见结果（未确认含关键词）"
            for (variant in variants) {
                when {
                    text.equals(variant, ignoreCase = true) -> {
                        score = max(score, 100)
                        evidence = "与关键词完全一致：$variant"
                    }
                    text.contains(variant, ignoreCase = true) -> {
                        val variantScore = if (variant.startsWith("#") || variant.startsWith("＃")) 90 else 80
                        if (variantScore > score) {
                            score = variantScore
                            evidence = "可见文字含${if (variantScore == 90) "话题" else "关键词"}：$variant"
                        }
                    }
                }
            }
            scored += index to ScoredSearchResult(text, score, evidence)
        }
        return scored
            .sortedWith(compareByDescending<Pair<Int, ScoredSearchResult>> { it.second.score }.thenBy { it.first })
            .map { it.second }
    }

    fun recognitionReport(
        recognition: SemanticRecognition,
        foregroundPackage: String,
        screenWidth: Int,
        screenHeight: Int
    ): String {
        val roles = listOf(
            SemanticRole.SEARCH_ENTRY,
            SemanticRole.LIKE,
            SemanticRole.COMMENT_ENTRY,
            SemanticRole.COMMENT_INPUT,
            SemanticRole.FAVORITE,
            SemanticRole.SHARE,
            SemanticRole.SEND
        )
        return buildString {
            appendLine("单服务识别结果（未点击任何按钮）：前台=${foregroundPackage.ifBlank { "未知" }}")
            for (role in roles) {
                val match = recognition.match(role)
                if (match != null) {
                    appendLine("✓ ${match.describe(screenWidth, screenHeight)}")
                } else {
                    val candidates = recognition.candidatesFor(role).take(3)
                    if (candidates.isEmpty()) {
                        appendLine("✗ ${role.label}：未识别到足够证据")
                    } else {
                        appendLine("✗ ${role.label}：证据不足或冲突，未采用")
                        candidates.forEach { appendLine("  ${it.describe(screenWidth, screenHeight)}") }
                    }
                }
            }
            recognition.notes.distinct().forEach { appendLine("说明：$it") }
            append("识别由自动化屏幕控制单服务完成，无需响应器、无需标点。")
        }
    }
}
