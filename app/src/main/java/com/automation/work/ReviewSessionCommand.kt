package com.automation.work

/**
 * v5.8.9 总控逐条控制：依次/随机检查时，用户在总控里说短命令控制当前条，
 * 悬浮窗只报状态。纯逻辑，可桌面测试。
 */
enum class ReviewSessionAction(val label: String) {
    LIKE("点赞"), FAVORITE("收藏"), COMMENT("评论"), ANALYZE("分析"),
    SHARE("分享"), NEXT("下一条"), SKIP("跳过"), STOP("停止")
}

object ReviewSessionCommand {
    private val aliases: Map<String, ReviewSessionAction> = mapOf(
        "点赞" to ReviewSessionAction.LIKE, "点赞这条" to ReviewSessionAction.LIKE,
        "给这条点赞" to ReviewSessionAction.LIKE,
        "收藏" to ReviewSessionAction.FAVORITE, "收藏这条" to ReviewSessionAction.FAVORITE,
        "评论" to ReviewSessionAction.COMMENT, "评论这条" to ReviewSessionAction.COMMENT,
        "分析" to ReviewSessionAction.ANALYZE, "分析这条" to ReviewSessionAction.ANALYZE,
        "分享" to ReviewSessionAction.SHARE, "分享这条" to ReviewSessionAction.SHARE,
        "看看数据" to ReviewSessionAction.ANALYZE,
        "下一条" to ReviewSessionAction.NEXT, "下一个" to ReviewSessionAction.NEXT,
        "继续下一条" to ReviewSessionAction.NEXT,
        "跳过" to ReviewSessionAction.SKIP, "跳过这条" to ReviewSessionAction.SKIP,
        "停止" to ReviewSessionAction.STOP, "停止检查" to ReviewSessionAction.STOP,
        "停" to ReviewSessionAction.STOP
    )

    /** 只认整句短命令，避免把长命令里的词误当逐条控制。 */
    fun parse(raw: String): ReviewSessionAction? {
        val text = raw.trim().trim('。', '！', '!', '，', ',', '；', ';', ' ')
        return aliases[text]
    }

    const val NO_SESSION_MESSAGE =
        "现在没有正在依次检查的视频。先在总控说：抖音搜索GPT依次打开看五个，" +
            "打开第一条后，再说 点赞 / 分析 / 下一条。"

    /**
     * v5.9.4：回总控确认会让目标应用搜索页被回收，确认必须留在目标应用里。
     * 检查等待时悬浮窗只有一个大按钮「评论这条」+ 小「停止」+ 状态行；
     * 点赞/收藏/分析/分享/跳过不在悬浮窗，仍可在总控说（可选）。
     * 非检查状态悬浮窗保留「反馈给Muse」+「停止」。
     */
    val FLOATING_REVIEW_BUTTONS = listOf("评论这条", "停止")
    val FLOATING_STATUS_ONLY_BUTTONS = listOf("反馈给Muse", "停止")

    fun awaitingPrompt(
        index: Int, max: Int, title: String, topic: String,
        content: String = "", evidence: String = ""
    ): String =
        "第$index/共${max}条已打开：「${title.take(50)}」" +
            (if (evidence.isNotBlank()) "，$evidence" else "，话题「$topic」匹配") +
            "。不用回总控，点悬浮窗大按钮「评论这条」我就评论「${content}」，" +
            "评论完自动打开下一条等你确认。检查没结束，我在这里等你点。"

    /** v5.9.1：评论入口没找到/评论失败不结束会话，留在当前条等下令。 */
    fun commentFailureStayMessage(index: Int, max: Int, reason: String): String =
        "第$index/共${max}条评论没完成：$reason" +
            "检查没结束，还停在这条。点悬浮窗「评论这条」重试，或点小「停止」结束。"

    /**
     * 防串台：从总控切回目标应用后，确认还是刚才那条视频。
     * 标题关键片段命中可见文字，或话题+标题片段同时命中，才算同一条。
     */
    fun isSameVideo(expectedTitle: String, topic: String, visibleTexts: List<String>): Boolean {
        val joined = visibleTexts.joinToString(" ")
        val title = expectedTitle.trim()
        if (title.isBlank()) return TopicKeywordGate.check(topic, visibleTexts).matched
        val core = title.replace(Regex("[#@\\s]+"), " ").trim()
        val fragments = core.split(" ")
            .map { it.trim('，', ',', '。', '！', '!', '？', '?', '：', ':') }
            .filter { it.length >= 4 }
            .sortedByDescending { it.length }
            .take(3)
        if (fragments.any { joined.contains(it, ignoreCase = true) }) return true
        val head = core.take(12)
        if (head.length >= 6 && joined.contains(head, ignoreCase = true)) return true
        return false
    }

    fun wrongVideoMessage(expectedTitle: String, visibleTexts: List<String>): String {
        val seen = visibleTexts.firstOrNull { it.length in 4..60 }.orEmpty()
        return "视频已经变了，没有执行：刚才检查的是「${expectedTitle.take(40)}」" +
            (if (seen.isNotBlank()) "，现在看到的是「${seen.take(40)}」" else "") +
            "。回总控说 下一条 继续检查，或说 停止 结束。"
    }
}

/** 总控显示的当前检查状态。 */
data class ReviewSessionStatus(
    val active: Boolean,
    val awaiting: Boolean,
    val index: Int,
    val max: Int,
    val title: String,
    val topic: String,
    val platform: String
) {
    fun describe(): String =
        if (!active) "当前没有依次检查"
        else "正在检查第$index/共${max}条（$platform）：「${title.take(50)}」" +
            "，话题「$topic」" + if (awaiting) "。在总控说 点赞/收藏/评论/分析/下一条/停止" else "，正在打开…"
}

/** v5.8.9 直接命令：说干什么就干什么，不确认、不绕弯。 */
data class DirectCommand(
    val action: ReviewSessionAction,
    val content: String = "",
    val destination: String = ""
)

object DirectCommandParser {
    fun parse(raw: String): DirectCommand? {
        val text = raw.trim().trim('。', '！', '!', ' ')
        ReviewSessionCommand.parse(text)?.let { return DirectCommand(it) }
        // 评论plus128 / 评论：xxx / 评论 xxx
        if (text.startsWith("评论") && text.length > 2) {
            val content = text.removePrefix("评论").trim('：', ':', ' ', '，', ',')
            if (content.isNotBlank() && content != "这条") {
                return DirectCommand(ReviewSessionAction.COMMENT, content = content)
            }
        }
        // 分享给张三 / 分享到微信 / 分享给微信好友
        for (prefix in listOf("分享给", "分享到", "转发给", "转发到")) {
            if (text.startsWith(prefix) && text.length > prefix.length) {
                val dest = text.removePrefix(prefix).trim('：', ':', ' ')
                if (dest.isNotBlank()) {
                    return DirectCommand(ReviewSessionAction.SHARE, destination = dest)
                }
            }
        }
        return null
    }
}
