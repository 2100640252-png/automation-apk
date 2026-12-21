package com.automation.work

import kotlin.math.abs

/**
 * v5.8.0 多窗口识别的纯逻辑。
 *
 * 键盘打开后，rootInActiveWindow 往往是输入法窗口；目标应用的评论
 * 输入框和发送键仍在后面的应用窗口里。这里先按窗口包名/类型选出
 * 目标窗口，再把目标窗口节点交给语义识别器，避免把键盘前台误判为
 * “不在抖音/快手”。
 */
data class WindowDescriptor(
    val index: Int,
    val packageName: String,
    val type: Int,
    val layer: Int,
    val isActive: Boolean = false,
    val isFocused: Boolean = false,
    /** v5.8.3：窗口枚举漏掉目标应用窗口时，由 rootInActiveWindow 合成的回退窗口。 */
    val fromActiveRoot: Boolean = false,
    val left: Int = 0,
    val top: Int = 0,
    val right: Int = 0,
    val bottom: Int = 0
) {
    val area: Long get() = (right - left).coerceAtLeast(0).toLong() *
        (bottom - top).coerceAtLeast(0).toLong()
    val isInputMethod: Boolean get() = type == TYPE_INPUT_METHOD
    val isApplication: Boolean get() = type == TYPE_APPLICATION

    fun typeLabel(): String = when (type) {
        TYPE_APPLICATION -> "应用窗口"
        TYPE_INPUT_METHOD -> "键盘窗口"
        TYPE_SYSTEM -> "系统窗口"
        TYPE_ACCESSIBILITY_OVERLAY -> "无障碍悬浮窗"
        TYPE_SPLIT_SCREEN_DIVIDER -> "分屏分隔"
        else -> "窗口类型$type"
    }

    companion object {
        const val TYPE_APPLICATION = 1
        const val TYPE_INPUT_METHOD = 2
        const val TYPE_SYSTEM = 3
        const val TYPE_ACCESSIBILITY_OVERLAY = 4
        const val TYPE_SPLIT_SCREEN_DIVIDER = 5
    }
}

data class WindowSelection(
    val activePackage: String,
    val expectedPackage: String,
    val selectedIndex: Int?,
    val selectedPackage: String,
    val targetFound: Boolean,
    val keyboardPresent: Boolean,
    val windows: List<WindowDescriptor>,
    /** 目标窗口来自 rootInActiveWindow 回退（枚举漏检），不是 windows 列表。 */
    val fromActiveRoot: Boolean = false,
    /** 枚举时 root 为空被丢弃的窗口数，诊断用。 */
    val droppedWindowCount: Int = 0
) {
    fun summary(): String {
        val targetText = when {
            expectedPackage.isNotBlank() && targetFound -> "目标窗口=已找到($expectedPackage)"
            expectedPackage.isNotBlank() -> "目标窗口=未找到(期望=$expectedPackage)"
            selectedPackage.isNotBlank() -> "目标窗口=$selectedPackage"
            else -> "目标窗口=未找到"
        }
        return "活动窗口=${activePackage.ifBlank { "未知" }}；$targetText" +
            (if (fromActiveRoot) "（活动根窗口回退）" else "") +
            (if (droppedWindowCount > 0) "；枚举丢弃窗口=${droppedWindowCount}个(root为空)" else "") +
            "；键盘窗口=${if (keyboardPresent) "已打开" else "未打开"}"
    }

    fun windowListText(): String = if (windows.isEmpty()) {
        "窗口列表=无"
    } else {
        "窗口列表=" + windows.joinToString("；") { window ->
            "#${window.index} ${window.packageName.ifBlank { "未知包名" }}/" +
                "${window.typeLabel()}/layer=${window.layer}" +
                (if (window.isActive) "/活动" else "") +
                (if (window.isFocused) "/焦点" else "") +
                (if (window.fromActiveRoot) "/活动根窗口回退" else "")
        }
    }
}

object MultiWindowRecognition {

    fun select(
        windows: List<WindowDescriptor>,
        activePackage: String,
        expectedPackage: String,
        ownPackage: String,
        droppedWindowCount: Int = 0
    ): WindowSelection {
        val keyboardPresent = windows.any { it.isInputMethod }
        val expected = expectedPackage.trim()
        val targetCandidates = if (expected.isNotBlank()) {
            windows.filter { it.packageName == expected && !it.isInputMethod }
        } else {
            emptyList()
        }
        // v5.8.3 真机证据：键盘关闭后 windows 枚举漏掉目标应用窗口
        // （root 为空被丢弃），但 rootInActiveWindow 包名就是期望包。
        // 活动根窗口即目标窗口，不能再报“目标窗口未找到”。
        val activeRootFallback = if (
            targetCandidates.isEmpty() && expected.isNotBlank() &&
            activePackage == expected && expected != ownPackage
        ) {
            WindowDescriptor(
                index = ACTIVE_ROOT_INDEX,
                packageName = expected,
                type = WindowDescriptor.TYPE_APPLICATION,
                layer = 0,
                isActive = true,
                isFocused = true,
                fromActiveRoot = true
            )
        } else {
            null
        }
        val selected = when {
            targetCandidates.isNotEmpty() -> targetCandidates.maxWithOrNull(windowComparator())
            activeRootFallback != null -> activeRootFallback
            expected.isNotBlank() -> null
            else -> windows
                .filter {
                    it.packageName.isNotBlank() && it.packageName != ownPackage &&
                        !it.isInputMethod && it.type != WindowDescriptor.TYPE_ACCESSIBILITY_OVERLAY
                }
                .maxWithOrNull(windowComparator())
        }
        return WindowSelection(
            activePackage = activePackage,
            expectedPackage = expected,
            selectedIndex = selected?.index,
            selectedPackage = selected?.packageName.orEmpty(),
            targetFound = expected.isNotBlank() && selected?.packageName == expected,
            keyboardPresent = keyboardPresent,
            windows = if (activeRootFallback != null) windows + activeRootFallback else windows,
            fromActiveRoot = selected?.fromActiveRoot == true,
            droppedWindowCount = droppedWindowCount
        )
    }

    const val ACTIVE_ROOT_INDEX = -1

    private fun windowComparator(): Comparator<WindowDescriptor> =
        compareBy<WindowDescriptor> { if (it.isApplication) 1 else 0 }
            .thenBy { if (it.isFocused) 1 else 0 }
            .thenBy { if (it.isActive) 1 else 0 }
            .thenBy { it.layer }
            .thenBy { it.area }

    /**
     * 输入/发送失败时的可复现测量：只保留目标窗口底部与编辑区附近的
     * 候选节点，密码节点永不输出，文字截断，避免反馈包无限膨胀。
     */
    fun composerDiagnostic(
        selection: WindowSelection,
        nodes: List<EmbeddedNodeSnapshot>,
        recognition: SemanticRecognition,
        screenWidth: Int,
        screenHeight: Int,
        roleLabel: String,
        extraState: String = ""
    ): String {
        fun pct(value: Int, total: Int): Int =
            if (total > 0) (value * 100 / total).coerceIn(0, 100) else 0

        val input = nodes
            .filter { it.hasBounds && !it.isPassword && it.isEditable && it.isVisibleToUser }
            .sortedWith(
                compareByDescending<EmbeddedNodeSnapshot> { it.isFocused }
                    .thenByDescending { it.text.isNotBlank() }
                    .thenByDescending { it.bottom }
            )
            .firstOrNull()
        val relevant = nodes.filter { node ->
            if (!node.hasBounds || node.isPassword || !node.isVisibleToUser) return@filter false
            val cy = if (screenHeight > 0) {
                (node.tapTop + node.tapBottom) / 2f / screenHeight
            } else {
                0f
            }
            val nearInput = input != null &&
                abs((node.tapTop + node.tapBottom) / 2 - (input.top + input.bottom) / 2) <=
                maxOf(160, (input.bottom - input.top) * 2)
            node.isEditable || nearInput || cy >= 0.42f
        }.sortedWith(
            compareByDescending<EmbeddedNodeSnapshot> { it.isEditable }
                .thenByDescending { node ->
                    input != null &&
                        abs((node.tapTop + node.tapBottom) / 2 - (input.top + input.bottom) / 2) <=
                        maxOf(160, (input.bottom - input.top) * 2)
                }
                .thenByDescending { it.tapBottom }
                .thenBy { it.tapLeft }
        ).take(24)

        val candidateScores = recognition.candidates.groupBy { candidate ->
            listOf(
                candidate.node.tapLeft, candidate.node.tapTop,
                candidate.node.tapRight, candidate.node.tapBottom
            ).joinToString(",")
        }
        val nodeText = if (relevant.isEmpty()) {
            "目标窗口底部候选=无"
        } else {
            "目标窗口底部候选=" + relevant.joinToString("；") { node ->
                val key = listOf(node.tapLeft, node.tapTop, node.tapRight, node.tapBottom)
                    .joinToString(",")
                val scored = candidateScores[key].orEmpty()
                    .sortedByDescending { it.score }
                    .take(2)
                val scoreText = if (scored.isEmpty()) {
                    "分数=无/拒绝=无语义或结构证据"
                } else {
                    "分数=" + scored.joinToString("/") {
                        "${it.role.label}${it.score}分(${it.evidence.take(70)})"
                    }
                }
                val label = listOf(
                    node.text.takeIf { it.isNotBlank() }?.let { "text=${it.take(28)}" },
                    node.contentDescription.takeIf { it.isNotBlank() }
                        ?.let { "desc=${it.take(28)}" },
                    node.hintText.takeIf { it.isNotBlank() }?.let { "hint=${it.take(28)}" },
                    node.viewIdResourceName.takeIf { it.isNotBlank() }
                        ?.let { "id=${it.substringAfterLast('/').take(40)}" }
                ).filterNotNull().joinToString(",").ifBlank { "无标签" }
                "[$label bounds=${pct(node.tapLeft, screenWidth)}%,${pct(node.tapTop, screenHeight)}%-" +
                    "${pct(node.tapRight, screenWidth)}%,${pct(node.tapBottom, screenHeight)}% " +
                    "clickable=${node.isClickable || node.parentClickable} editable=${node.isEditable} " +
                    "focused=${node.isFocused} enabled=${node.isEnabled} $scoreText]"
            }
        }
        // v5.8.2：搜索失败要看顶部候选（搜索框在顶部），不能只列底部。
        val topText = if (roleLabel.contains("搜索")) {
            val top = nodes.filter { node ->
                if (!node.hasBounds || node.isPassword || !node.isVisibleToUser) {
                    return@filter false
                }
                val cy = if (screenHeight > 0) {
                    (node.tapTop + node.tapBottom) / 2f / screenHeight
                } else {
                    1f
                }
                cy <= 0.25f &&
                    (node.text.isNotBlank() || node.contentDescription.isNotBlank() ||
                        node.hintText.isNotBlank() || node.isEditable || node.isClickable)
            }.sortedWith(
                compareByDescending<EmbeddedNodeSnapshot> { it.isEditable }
                    .thenBy { it.tapTop }.thenBy { it.tapLeft }
            ).take(16)
            if (top.isEmpty()) {
                "目标窗口顶部候选=无"
            } else {
                "目标窗口顶部候选=" + top.joinToString("；") { node ->
                    val label = listOf(
                        node.text.takeIf { it.isNotBlank() }?.let { "text=${it.take(28)}" },
                        node.contentDescription.takeIf { it.isNotBlank() }
                            ?.let { "desc=${it.take(28)}" },
                        node.hintText.takeIf { it.isNotBlank() }
                            ?.let { "hint=${it.take(28)}" },
                        node.viewIdResourceName.takeIf { it.isNotBlank() }
                            ?.let { "id=${it.substringAfterLast('/').take(40)}" }
                    ).filterNotNull().joinToString(",").ifBlank { "无标签" }
                    "[$label bounds=${pct(node.tapLeft, screenWidth)}%," +
                        "${pct(node.tapTop, screenHeight)}%-${pct(node.tapRight, screenWidth)}%," +
                        "${pct(node.tapBottom, screenHeight)}% " +
                        "clickable=${node.isClickable || node.parentClickable} " +
                        "editable=${node.isEditable} focused=${node.isFocused} " +
                        "enabled=${node.isEnabled}]"
                }
            }
        } else {
            ""
        }
        val notes = recognition.notes.distinct().take(4).joinToString("；")
        // v5.8.1：输入失败时先列 INPUT/COMMENT_INPUT 最高候选与拒绝原因，
        // 不能只看到评论/发送等其他角色的分数。
        val inputCandidates = listOf(SemanticRole.INPUT, SemanticRole.COMMENT_INPUT)
            .flatMap { recognition.candidatesFor(it) }
            .sortedByDescending { it.score }
            .take(4)
        val inputCandidateText = if (inputCandidates.isEmpty()) {
            "输入候选=无（INPUT/COMMENT_INPUT 均无达到报告线的候选）"
        } else {
            "输入候选=" + inputCandidates.joinToString("；") {
                it.describe(screenWidth, screenHeight)
            }
        }
        val inputNotes = recognition.notes.distinct()
            .filter { it.contains("输入") }
            .take(3).joinToString("；")
        return buildString {
            append("输入发送诊断：角色=$roleLabel；")
            append(selection.summary())
            append("；")
            append(selection.windowListText())
            append("；")
            append(inputCandidateText)
            if (inputNotes.isNotBlank()) append("；输入拒绝说明=$inputNotes")
            if (extraState.isNotBlank()) append("；$extraState")
            append("；")
            if (topText.isNotBlank()) {
                append(topText)
                append("；")
            }
            append(nodeText)
            if (notes.isNotBlank()) append("；拒绝说明=$notes")
        }.take(7000)
    }

    /** 发送成功只能由输入框外出现内容且输入框清空证明。 */
    fun isCommentSent(content: String, outsideTexts: List<String>, inputTexts: List<String>): Boolean {
        val clean = content.trim()
        if (clean.isBlank()) return false
        val outsideContains = outsideTexts.any {
            it.contains(clean) || (clean.length >= 8 && it.contains(clean.take(8)))
        }
        val inputCleared = inputTexts.none { it.contains(clean) }
        return outsideContains && inputCleared
    }
}

/**
 * v5.8.3 前台恢复决策：真机证据显示写入阶段活动窗口变成
 * com.automation.work（自家面板/总控抢前台），目标窗口内找不到获焦
 * 输入框。此时不能直接失败，要先收起自家面板、把目标应用带回前台，
 * 等目标窗口确认后再写入/发送。
 */
object ForegroundRecoveryPolicy {
    enum class Decision { READY, RECOVER, FAIL }

    const val MAX_ATTEMPTS = 8

    fun decide(
        activePackage: String,
        expectedPackage: String,
        ownPackage: String,
        targetFound: Boolean,
        attempt: Int
    ): Decision = when {
        expectedPackage.isBlank() -> Decision.READY
        targetFound && activePackage != ownPackage -> Decision.READY
        attempt >= MAX_ATTEMPTS -> Decision.FAIL
        else -> Decision.RECOVER
    }

    fun reason(
        activePackage: String,
        expectedPackage: String,
        ownPackage: String,
        targetFound: Boolean
    ): String = when {
        activePackage == ownPackage ->
            "自家软件在前台（活动窗口=$activePackage），目标应用=$expectedPackage 被盖住"
        !targetFound ->
            "目标窗口未找到（期望=$expectedPackage，活动窗口=${activePackage.ifBlank { "未知" }}）"
        else -> "前台正常"
    }
}

/**
 * v5.8.3 第一个搜索结果选择：搜索建议行（如「gpt第1条结果点击会怎样」）
 * 不是视频结果卡。优先选真正的视频结果卡（高度大、带时长/播放/点赞等
 * 信号）；只有建议行时明确返回 SuggestionOnly，由调用方先点建议进入
 * 结果页再选卡，而不是把建议行冒充第一个结果。
 */
object SearchResultPicker {

    sealed class Pick {
        data class Card(val node: EmbeddedNodeSnapshot, val label: String, val type: ResultCardType = ResultCardType.UNKNOWN) : Pick()
        data class SuggestionOnly(val node: EmbeddedNodeSnapshot, val label: String) : Pick()
        object None : Pick()
        data class DuplicatesOnly(val count: Int) : Pick()
    }

    private val excludedLabels = setOf(
        "搜索", "相关搜索", "综合", "视频", "用户", "直播", "图文", "商品",
        "首页", "朋友", "拍摄", "消息", "我", "取消", "返回", "精选", "关注", "推荐"
    )

    private val suggestionHints = listOf(
        "会怎样", "怎么办", "是什么", "为什么", "怎么样", "如何", "吗", "呢",
        "下载", "官网", "价格", "教程", "教学"
    )

    /** 可见真结果卡数量（依次检查判断要不要下滑加载）。 */
    fun cardCount(
        nodes: List<EmbeddedNodeSnapshot>,
        query: String,
        screenWidth: Int,
        screenHeight: Int
    ): Int {
        if (screenWidth <= 0 || screenHeight <= 0) return 0
        return nodes.count { node ->
            val label = listOf(node.text, node.contentDescription, node.childText)
                .firstOrNull { it.isNotBlank() }?.trim().orEmpty()
            val cy = (node.tapTop + node.tapBottom) / 2f / screenHeight
            val widthFrac = (node.tapRight - node.tapLeft).toFloat() / screenWidth
            val heightFrac = (node.tapBottom - node.tapTop).toFloat() / screenHeight
            val signals = label + " " + node.childText + " " + node.childContentDescription
            node.hasBounds && !node.isPassword && node.isVisibleToUser && node.isEnabled &&
                (node.isClickable || node.parentClickable) && !node.isEditable &&
                label.length >= 2 && label !in excludedLabels &&
                cy in 0.14f..0.98f && widthFrac >= 0.25f &&
                (heightFrac >= 0.12f || heightFrac >= 0.07f &&
                    (Regex("""\d{1,2}:\d{2}""").containsMatchIn(signals) ||
                        listOf("万", "播放", "点赞", "评论", "收藏", "粉丝", "小时前", "天前", "分钟前")
                            .any { signals.contains(it) } ||
                        node.childText.trim().length >= 12))
        }
    }

    /** v5.9.1：可见结果卡数量与类型汇总，找不到卡时 plain 报告用。 */
    fun visibleSummary(
        nodes: List<EmbeddedNodeSnapshot>,
        query: String,
        screenWidth: Int,
        screenHeight: Int
    ): String {
        if (screenWidth <= 0 || screenHeight <= 0) return "可见结果卡 0 条"
        var video = 0; var imageText = 0; var unknown = 0
        for (node in nodes) {
            val label = listOf(node.text, node.contentDescription, node.childText)
                .firstOrNull { it.isNotBlank() }?.trim().orEmpty()
            val cy = (node.tapTop + node.tapBottom) / 2f / screenHeight
            val widthFrac = (node.tapRight - node.tapLeft).toFloat() / screenWidth
            val heightFrac = (node.tapBottom - node.tapTop).toFloat() / screenHeight
            if (!node.hasBounds || node.isPassword || !node.isVisibleToUser ||
                !node.isEnabled || !(node.isClickable || node.parentClickable) ||
                node.isEditable || label.length < 2 || label in excludedLabels ||
                cy !in 0.14f..0.98f || widthFrac < 0.25f || heightFrac < 0.07f
            ) continue
            when (ResultCardClassifier.classify(node)) {
                ResultCardType.VIDEO -> video++
                ResultCardType.IMAGE_TEXT -> imageText++
                ResultCardType.UNKNOWN -> unknown++
            }
        }
        val total = video + imageText + unknown
        return "可见结果卡 $total 条（视频 $video、图文 $imageText、类型未识别 $unknown）"
    }

    fun pick(
        nodes: List<EmbeddedNodeSnapshot>,
        query: String,
        screenWidth: Int,
        screenHeight: Int,
        resultIndex: Int = 1,
        onlyType: ResultCardType? = null,
        excludeKeys: Set<String> = emptySet()
    ): Pick {
        if (screenWidth <= 0 || screenHeight <= 0) return Pick.None
        // v5.9.4 快手真机：结果卡是 desc=「XX的作品」节点（可到屏幕
        // 底部 97%），标题/时长/点赞数在同区域兄弟节点里。优先选这类
        // 卡，聚合重叠文字判类型与话题，标题取最像标题的兄弟文字。
        val workCards = nodes.filter { node ->
            node.hasBounds && !node.isPassword && node.isVisibleToUser && node.isEnabled &&
                (node.isClickable || node.parentClickable) && !node.isEditable &&
                node.contentDescription.contains("的作品") &&
                (node.tapTop + node.tapBottom) / 2f / screenHeight in 0.14f..0.98f &&
                (node.tapRight - node.tapLeft).toFloat() / screenWidth >= 0.25f &&
                (node.tapBottom - node.tapTop).toFloat() / screenHeight >= 0.07f
        }
        if (workCards.isNotEmpty()) {
            fun overlapTexts(card: EmbeddedNodeSnapshot): List<String> = nodes.filter { other ->
                other !== card && other.hasBounds && other.isVisibleToUser &&
                    other.text.isNotBlank() &&
                    other.tapLeft < card.tapRight && other.tapRight > card.tapLeft &&
                    other.tapTop < card.tapBottom + screenHeight * 0.35f &&
                    other.tapBottom > card.tapTop - screenHeight * 0.35f &&
                    (other.tapLeft + other.tapRight) / 2 in card.tapLeft..card.tapRight
            }.map { it.text.trim() }.distinct()
            val enriched = workCards.map { card ->
                val texts = overlapTexts(card)
                val author = card.contentDescription.substringBefore("的作品").trim()
                val title = texts.filter { t ->
                    t.length >= 2 && t != author && t !in excludedLabels &&
                        !Regex("""^\d{1,2}:\d{2}(:\d{2})?$""").matches(t) &&
                        !Regex("""^\d+(\.\d+)?万?$""").matches(t) &&
                        !Regex("""^\d{1,2}-\d{1,2}$""").matches(t) &&
                        t != "继续提问"
                }.maxByOrNull { it.length }
                val label = title ?: author.ifBlank { card.contentDescription }
                val node = card.copy(childText = texts.joinToString(" "))
                Triple(node, label, texts.joinToString(" "))
            }
            var pool = enriched.filter { (node, label, signals) ->
                !VideoDedupe.isDuplicate(VideoDedupe.keyFromCard(label, signals), excludeKeys)
            }
            if (pool.isEmpty() && enriched.isNotEmpty()) {
                return Pick.DuplicatesOnly(enriched.size)
            }
            if (onlyType != null) {
                val typed = pool.filter { ResultCardClassifier.classify(it.first) == onlyType }
                if (typed.isNotEmpty()) pool = typed
                else if (pool.any { ResultCardClassifier.classify(it.first) != ResultCardType.UNKNOWN }) {
                    return Pick.None
                }
            }
            val sorted = pool.sortedWith(
                compareByDescending<Triple<EmbeddedNodeSnapshot, String, String>> {
                    if (query.isNotBlank() && it.third.contains(query, ignoreCase = true)) 1 else 0
                }.thenBy { it.first.tapTop }.thenBy { it.first.tapLeft }
            )
            val (node, label, _) = sorted[(resultIndex - 1).coerceIn(0, sorted.lastIndex)]
            return Pick.Card(node, label, ResultCardClassifier.classify(node))
        }
        val candidates = nodes
            .filter { node ->
                node.hasBounds && !node.isPassword && node.isVisibleToUser && node.isEnabled &&
                    (node.isClickable || node.parentClickable) && !node.isEditable
            }
            .map { node ->
                val label = listOf(node.text, node.contentDescription, node.childText)
                    .firstOrNull { it.isNotBlank() }?.trim().orEmpty()
                node to label
            }
            .filter { (node, label) ->
                val cy = (node.tapTop + node.tapBottom) / 2f / screenHeight
                val widthFrac = (node.tapRight - node.tapLeft).toFloat() / screenWidth
                label.length >= 2 && label !in excludedLabels &&
                    cy in 0.14f..0.98f && widthFrac >= 0.25f
            }
        if (candidates.isEmpty()) return Pick.None

        fun heightFrac(node: EmbeddedNodeSnapshot): Float =
            (node.tapBottom - node.tapTop).toFloat() / screenHeight

        fun isCard(node: EmbeddedNodeSnapshot, label: String): Boolean {
            val signals = label + " " + node.childText + " " + node.childContentDescription
            val hasMediaSignal = Regex("""\d{1,2}:\d{2}""").containsMatchIn(signals) ||
                listOf("万", "播放", "点赞", "评论", "收藏", "粉丝", "小时前", "天前", "分钟前")
                    .any { signals.contains(it) } ||
                node.childText.trim().length >= 12
            return heightFrac(node) >= 0.07f && hasMediaSignal ||
                heightFrac(node) >= 0.12f
        }

        fun isSuggestion(node: EmbeddedNodeSnapshot, label: String): Boolean =
            heightFrac(node) < 0.07f &&
                (suggestionHints.any { label.contains(it) } ||
                    (query.isNotBlank() && label.contains(query, ignoreCase = true) &&
                        node.childText.isBlank()))

        val order = compareByDescending<Pair<EmbeddedNodeSnapshot, String>> {
            if (query.isNotBlank() && it.second.contains(query, ignoreCase = true)) 1 else 0
        }.thenBy { it.first.tapTop }.thenBy { it.first.tapLeft }

        var cards = candidates.filter { (node, label) -> isCard(node, label) }
            .filter { (node, label) ->
                !VideoDedupe.isDuplicate(
                    VideoDedupe.keyFromCard(label, node.childText + " " + node.childContentDescription),
                    excludeKeys
                )
            }
        if (cards.isEmpty() && excludeKeys.isNotEmpty() &&
            candidates.any { (node, label) -> isCard(node, label) }
        ) {
            return Pick.DuplicatesOnly(candidates.count { (node, label) -> isCard(node, label) })
        }
        if (onlyType != null) {
            val typed = cards.filter { (node, _) ->
                ResultCardClassifier.classify(node) == onlyType
            }
            // 只看视频跳过图文；类型未识别的卡不冒充目标类型。
            if (typed.isNotEmpty()) cards = typed
            else if (cards.any { ResultCardClassifier.classify(it.first) != ResultCardType.UNKNOWN }) {
                return Pick.None
            }
        }
        if (cards.isNotEmpty()) {
            val sorted = cards.sortedWith(order)
            val (node, label) = sorted[(resultIndex - 1).coerceIn(0, sorted.lastIndex)]
            val expanded = expandToCardContainer(nodes, node, label, screenWidth, screenHeight)
            return Pick.Card(expanded, label, ResultCardClassifier.classify(node))
        }
        val suggestions = candidates.filter { (node, label) -> isSuggestion(node, label) }
        if (suggestions.isNotEmpty()) {
            val (node, label) = suggestions.sortedWith(order).first()
            return Pick.SuggestionOnly(node, label)
        }
        // 既不像卡也不像建议：退回旧行为选最靠前候选，避免无结果。
        val (node, label) = candidates.sortedWith(order).first()
        return Pick.Card(expandToCardContainer(nodes, node, label, screenWidth, screenHeight), label)
    }

    /**
     * v5.8.4 真机证据：点标题节点中心（25%,42%）页面没跳。结果卡要用
     * 整卡范围：优先父容器 bounds，其次找包含标题中心、子文字含标题的
     * 最小合理容器，点击点落在卡片/缩略图区而不是标题文字边缘。
     */
    fun expandToCardContainer(
        nodes: List<EmbeddedNodeSnapshot>,
        node: EmbeddedNodeSnapshot,
        label: String,
        screenWidth: Int,
        screenHeight: Int
    ): EmbeddedNodeSnapshot {
        var best = node
        if (node.parentClickable && node.parentRight > node.parentLeft &&
            node.parentBottom > node.parentTop
        ) {
            best = node.copy(
                left = node.parentLeft, top = node.parentTop,
                right = node.parentRight, bottom = node.parentBottom,
                isClickable = true
            )
        }
        val cx = (node.tapLeft + node.tapRight) / 2
        val cy = (node.tapTop + node.tapBottom) / 2
        val labelKey = label.take(12)
        val containers = nodes.filter { candidate ->
            if (!candidate.hasBounds || candidate.isPassword || !candidate.isVisibleToUser ||
                !candidate.isEnabled || candidate.isEditable
            ) return@filter false
            val widthFrac = (candidate.tapRight - candidate.tapLeft).toFloat() / screenWidth
            val heightFrac = (candidate.tapBottom - candidate.tapTop).toFloat() / screenHeight
            val containsCenter = cx in candidate.tapLeft..candidate.tapRight &&
                cy in candidate.tapTop..candidate.tapBottom
            val mentionsLabel = labelKey.isNotBlank() &&
                (candidate.childText.contains(labelKey) ||
                    candidate.childContentDescription.contains(labelKey) ||
                    candidate.text.contains(labelKey) ||
                    candidate.contentDescription.contains(labelKey))
            containsCenter && mentionsLabel &&
                widthFrac in 0.28f..1.0f && heightFrac in 0.07f..0.50f &&
                (candidate.tapRight - candidate.tapLeft) * (candidate.tapBottom - candidate.tapTop) >
                (best.tapRight - best.tapLeft) * (best.tapBottom - best.tapTop)
        }
        val container = containers.minByOrNull {
            (it.tapRight - it.tapLeft).toLong() * (it.tapBottom - it.tapTop)
        }
        if (container != null) {
            best = container.copy(
                left = container.tapLeft, top = container.tapTop,
                right = container.tapRight, bottom = container.tapBottom,
                isClickable = container.isClickable || container.parentClickable,
                text = container.text.ifBlank { node.text },
                contentDescription = container.contentDescription.ifBlank { node.contentDescription },
                childText = container.childText.ifBlank { node.childText }
            )
        }
        return best
    }
}

/**
 * v5.8.4 结果卡打开尝试顺序：先无障碍 ACTION_CLICK（卡片/祖先），
 * 页面没跳再手势点卡片中心/缩略图区，再点卡内备选点。最多 3 次，
 * 每次都验证页面转场，派发本身不算打开成功。
 */
object ResultCardOpenPolicy {
    const val MAX_ATTEMPTS = 3

    enum class Method(val label: String) {
        ACCESSIBILITY_CLICK("无障碍点击卡片"),
        GESTURE_CENTER("手势点卡片中心"),
        GESTURE_ALTERNATE("手势点卡片备选点")
    }

    fun methodFor(attempt: Int): Method = when (attempt) {
        0 -> Method.ACCESSIBILITY_CLICK
        1 -> Method.GESTURE_CENTER
        else -> Method.GESTURE_ALTERNATE
    }

    /** 卡内相对点击点：中心偏上（缩略图区），备选点左上区，避开标题边缘。 */
    fun relativePoint(attempt: Int): Pair<Float, Float> = when (attempt) {
        1 -> 0.50f to 0.40f
        else -> 0.30f to 0.35f
    }

    fun tapPoint(node: EmbeddedNodeSnapshot, attempt: Int): Pair<Float, Float> {
        val (rx, ry) = relativePoint(attempt)
        return (node.tapLeft + (node.tapRight - node.tapLeft) * rx) to
            (node.tapTop + (node.tapBottom - node.tapTop) * ry)
    }

    fun boundsText(node: EmbeddedNodeSnapshot, screenWidth: Int, screenHeight: Int): String {
        fun px(value: Int, total: Int): Int =
            if (total > 0) (value * 100 / total).coerceIn(0, 100) else 0
        return "卡片范围=${px(node.tapLeft, screenWidth)}%,${px(node.tapTop, screenHeight)}%-" +
            "${px(node.tapRight, screenWidth)}%,${px(node.tapBottom, screenHeight)}%，" +
            "可点击=${node.isClickable || node.parentClickable}"
    }

    fun pointText(x: Float, y: Float, screenWidth: Int, screenHeight: Int): String {
        val px = if (screenWidth > 0) (x / screenWidth * 100).toInt() else 0
        val py = if (screenHeight > 0) (y / screenHeight * 100).toInt() else 0
        return "点击点=($px%,$py%)"
    }
}
