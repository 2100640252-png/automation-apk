package com.automation.work

/**
 * 本地理解引擎（离线规则解析，不是大模型、不联网）。
 *
 * 把用户在助手页面输入的一句话解析成结构化意图：意图类型 + 槽位
 * （平台/软件/搜索词/发送人/消息内容）+ 置信度 + 明确的解析失败原因。
 * 解析不了就明确说原因和下一步，绝不猜着执行。
 *
 * v2：支持复杂句式——礼貌前缀（帮我/请/麻烦）、打开微信给…、用微信给…发送：…、
 * 在微信里找到…给他发消息…、给…在微信发…、打开百度，然后搜索…。
 * 发送人可为中文、英文带空格、数字、下划线混合；消息按第一个分隔词切分，保留英文原文。
 */
enum class AssistantIntentType(val label: String) {
    OPEN_APP("打开软件"),
    BAIDU_SEARCH("百度搜索"),
    PLATFORM_SEARCH("平台搜索"),
    MESSAGE("发送消息"),
    COMMENT("发送评论"),
    LIST_APPS("查看已安装软件"),
    RECOGNIZE_BUTTONS("识别按钮"),
    PLAN("多步计划"),
    UNKNOWN("未识别")
}

data class AppCandidate(
    val label: String,
    val packageName: String
)

data class ParsedIntent(
    val type: AssistantIntentType,
    val raw: String,
    val platformLabel: String? = null,
    val packageName: String? = null,
    val appName: String? = null,
    val query: String? = null,
    val recipient: String? = null,
    val message: String? = null,
    val link: String? = null,
    val openFirstResult: Boolean = false,
    val commentAfterSearch: String? = null,
    val planSteps: List<PlanStep> = emptyList(),
    val simpleTask: SimpleTask? = null,
    val planNotice: String = "",
    val confidence: Float = 0f,
    val failureReason: String = ""
) {
    val executable: Boolean
        get() = failureReason.isBlank() && type != AssistantIntentType.UNKNOWN

    fun summary(): String {
        val parts = mutableListOf("意图=${type.label}")
        platformLabel?.let { parts.add("平台=$it") }
        appName?.let { parts.add("软件=$it") }
        packageName?.let { parts.add("包名=$it") }
        query?.let { parts.add("搜索词=$it") }
        recipient?.let { parts.add("发送人=$it") }
        message?.let { parts.add(if (type == AssistantIntentType.COMMENT) "评论内容=$it" else "消息=$it") }
        link?.let { parts.add("链接=$it") }
        if (openFirstResult) parts.add("后续动作=点击第一个搜索结果")
        if (planSteps.isNotEmpty()) parts.add("计划=" + planSteps.mapIndexed { i, st -> "${i + 1}${st.describe()}" }.joinToString(" "))
        commentAfterSearch?.let { parts.add("然后评论=$it") }
        parts.add("置信度=${(confidence * 100).toInt()}%")
        if (failureReason.isNotBlank()) parts.add("失败原因=$failureReason")
        return parts.joinToString("，")
    }
}

object LocalIntentEngine {

    private val listAppTriggers = listOf(
        "查看已安装软件", "我手机有什么软件", "手机有什么软件", "已安装软件",
        "已安装应用", "软件列表", "应用列表", "有什么软件", "查看软件"
    )

    private val politePrefixes = listOf("请帮我", "帮我", "麻烦你", "麻烦", "劳驾", "帮忙", "请")

    // 消息分隔词：按出现位置取最早者，同位置取最长者，避免「发消息」被「发」截断。
    private val messageDelimiters = listOf(
        "发消息", "发信息", "发送", "告诉他", "告诉她", "给他发", "给她发",
        "给他", "给她", "说", "发", ":"
    )

    private fun normalizeInput(raw: String): String {
        val sb = StringBuilder()
        for (ch in raw.trim()) {
            sb.append(
                when {
                    ch in '０'..'９' -> '0' + (ch - '０')
                    ch in 'Ａ'..'Ｚ' -> 'A' + (ch - 'Ａ')
                    ch in 'ａ'..'ｚ' -> 'a' + (ch - 'ａ')
                    ch == '：' -> ':'
                    ch == '，' -> ','
                    ch == '　' -> ' '
                    else -> ch
                }
            )
        }
        var s = sb.toString().replace(Regex("\\s+"), " ").trim()
        var stripped = true
        while (stripped) {
            stripped = false
            for (prefix in politePrefixes) {
                if (s.startsWith(prefix)) {
                    s = s.removePrefix(prefix).trim().trimStart(',', '、', ' ')
                    stripped = true
                }
            }
        }
        return s
    }

    private data class MessageSlots(val platformLabel: String?, val recipient: String, val message: String)

    /** 从发送人段里按第一个分隔词切出发送人与消息；切不出返回 null。 */
    private fun splitRecipientMessage(segment: String): Pair<String, String>? {
        var bestIndex = -1
        var bestDelimiter = ""
        for (delimiter in messageDelimiters) {
            val idx = segment.indexOf(delimiter)
            if (idx < 0) continue
            if (bestIndex < 0 || idx < bestIndex || (idx == bestIndex && delimiter.length > bestDelimiter.length)) {
                bestIndex = idx
                bestDelimiter = delimiter
            }
        }
        // 给X在微信发Y / 给X在QQ发Y：平台词也是发送人边界
        for (platformWord in listOf("在微信", "在qq", "在QQ", "在tg", "在TG", "在telegram")) {
            val idx = segment.indexOf(platformWord, ignoreCase = true)
            if (idx < 0) continue
            if (bestIndex < 0 || idx < bestIndex) {
                bestIndex = idx
                bestDelimiter = platformWord
            }
        }
        if (bestIndex < 0) return null
        val recipient = segment.substring(0, bestIndex).trim().trim(',', '、', ':', ' ')
        var rest = segment.substring(bestIndex + bestDelimiter.length).trim()
        // 分隔词是给他/给她/在微信等时，消息前常再跟发消息/发送/发/说，剥掉一层
        if (bestDelimiter.lowercase() in listOf("给他", "给她", "在微信", "在qq", "在tg", "在telegram")) {
            for (lead in listOf("发消息", "发信息", "发送", "说", "发")) {
                if (rest.startsWith(lead)) {
                    rest = rest.removePrefix(lead).trim()
                    break
                }
            }
        }
        val message = rest.trimStart(':', ',', ' ').trim()
        if (recipient.isBlank() || message.isBlank()) return null
        return recipient to message
    }

    private fun parseMessage(s: String): MessageSlots? {
        val wechatIndex = s.indexOf("微信")
        val qqMatch = Regex("(?i)(?<![a-z0-9])qq(?![a-z0-9])").find(s)
        val tgMatch = Regex("(?i)(?<![a-z0-9])(tg|telegram)(?![a-z0-9])").find(s)
        val hits = mutableListOf<Triple<Int, String, Int>>()
        if (wechatIndex >= 0) hits += Triple(wechatIndex, "微信/视频号", wechatIndex + 2)
        qqMatch?.let { hits += Triple(it.range.first, "QQ", it.range.last + 1) }
        tgMatch?.let { hits += Triple(it.range.first, "Telegram", it.range.last + 1) }
        val first = hits.minByOrNull { it.first }
        val platformLabel: String? = first?.second
        val platformEnd: Int = first?.third ?: -1

        if (platformLabel != null) {
            var rest = s.substring(platformEnd).trim()
            // 剥掉平台后的连接词：里/中/里面/，然后/再/用
            var changed = true
            while (changed) {
                changed = false
                val trimmed = rest.trimStart(',', '、', ' ', '里', '中')
                if (trimmed != rest) {
                    rest = trimmed
                    changed = true
                }
                for (lead in listOf("然后", "再", "里面")) {
                    if (rest.startsWith(lead)) {
                        rest = rest.removePrefix(lead).trim()
                        changed = true
                    }
                }
            }
            val segment: String? = when {
                rest.startsWith("给") -> rest.substring(1)
                rest.startsWith("找到") -> rest.substring(2)
                rest.startsWith("找") -> rest.substring(1)
                rest.startsWith("搜索") -> rest.substring(2)
                rest.contains("给") -> rest.substringAfter("给")
                else -> null
            }
            if (segment != null) {
                splitRecipientMessage(segment)?.let { (recipient, message) ->
                    return MessageSlots(platformLabel, recipient, message)
                }
            }
            // 给X在微信发Y：平台在发送人后面
            val giveIndex = s.indexOf("给")
            if (giveIndex >= 0) {
                splitRecipientMessage(s.substring(giveIndex + 1))?.let { (recipient, message) ->
                    return MessageSlots(platformLabel, recipient, message)
                }
            }
            return null
        }

        // 无平台：给X发消息Y（平台留待确认卡选择）
        val giveIndex = s.indexOf("给")
        if (giveIndex >= 0) {
            splitRecipientMessage(s.substring(giveIndex + 1))?.let { (recipient, message) ->
                return MessageSlots(null, recipient, message)
            }
        }
        return null
    }

    private data class CommentSlots(val platformLabel: String, val content: String, val link: String?)

    private val commentPlatformWords = listOf(
        "国际版抖音" to "TikTok", "tiktok" to "TikTok",
        "抖音" to "抖音", "快手" to "快手", "小红书" to "小红书", "红书" to "小红书",
        "B站" to "B站", "b站" to "B站", "哔哩哔哩" to "B站", "bilibili" to "B站",
        "youtube" to "YouTube", "油管" to "YouTube",
        "推特" to "X/推特", "twitter" to "X/推特"
    )

    private fun platformFromLink(link: String): String? {
        val lower = link.lowercase()
        return when {
            lower.contains("douyin") -> "抖音"
            lower.contains("kuaishou") || lower.contains("gifshow") -> "快手"
            lower.contains("xiaohongshu") || lower.contains("xhslink") -> "小红书"
            lower.contains("bilibili") || lower.contains("b23.tv") -> "B站"
            lower.contains("tiktok") -> "TikTok"
            lower.contains("youtube") || lower.contains("youtu.be") -> "YouTube"
            lower.contains("twitter") || lower.contains("x.com") -> "X/推特"
            else -> null
        }
    }

    /** 评论指令：打开抖音发送X / 抖音评论X / 给抖音视频发评论X，可带链接。 */
    private fun parseComment(s: String): CommentSlots? {
        val linkMatch = Regex("https?://\\S+").find(s)
        val link = linkMatch?.value?.trimEnd('。', ',', '，', ')', '）')
        val withoutLink = if (linkMatch != null) {
            (s.substring(0, linkMatch.range.first) + " " + s.substring(linkMatch.range.last + 1)).trim()
        } else {
            s
        }
        var platformLabel: String? = null
        var platformEnd = -1
        for ((word, label) in commentPlatformWords) {
            val idx = withoutLink.indexOf(word, ignoreCase = true)
            if (idx >= 0 && (platformEnd < 0 || idx + word.length < platformEnd)) {
                platformLabel = label
                platformEnd = idx + word.length
            }
        }
        if (platformLabel == null && link != null) {
            platformLabel = platformFromLink(link)
            platformEnd = 0
        }
        if (platformLabel == null) return null
        val hasCommentVerb = withoutLink.contains("评论") || withoutLink.contains("发送") ||
            (link != null && withoutLink.contains("发"))
        if (!hasCommentVerb && link == null) return null
        var rest = withoutLink.substring(platformEnd).trim()
        // 剥掉平台后的连接词
        var changed = true
        while (changed) {
            changed = false
            val trimmed = rest.trimStart(',', '、', ' ', '里', '中')
            if (trimmed != rest) {
                rest = trimmed
                changed = true
            }
            for (lead in listOf("视频", "然后", "再", "里面")) {
                if (rest.startsWith(lead)) {
                    rest = rest.removePrefix(lead).trim()
                    changed = true
                }
            }
        }
        // 找评论动词：发评论/发送评论/评论/发送/发，取最早出现者
        val verbs = listOf("发一条评论", "发送评论", "发评论", "评论", "发送", "发")
        var bestIndex = -1
        var bestVerb = ""
        for (verb in verbs) {
            val idx = rest.indexOf(verb)
            if (idx < 0) continue
            if (bestIndex < 0 || idx < bestIndex || (idx == bestIndex && verb.length > bestVerb.length)) {
                bestIndex = idx
                bestVerb = verb
            }
        }
        if (bestIndex < 0) return null
        val content = rest.substring(bestIndex + bestVerb.length)
            .trim().trimStart(':', ',', ' ').trim()
        if (content.isBlank()) return CommentSlots(platformLabel, "", link)
        return CommentSlots(platformLabel, content, link)
    }

    private data class SearchPlatform(val label: String, val packageName: String, val appName: String)

    /**
     * 在搜索动词之前的文字里找平台/软件名：内置平台（标签+别名，如 tg=Telegram）
     * 与已安装软件名都认。取离搜索动词最近的命中（结束位置最大），同位置取最长，
     * 避免「打开抖音，用百度搜索」这类句子被前面的平台抢走（该句动词本身是百度搜）。
     */
    private fun detectSearchPlatform(prefix: String, candidates: List<AppCandidate>): SearchPlatform? {
        if (prefix.isBlank()) return null
        var best: SearchPlatform? = null
        var bestEnd = -1
        var bestLen = -1
        fun consider(name: String, label: String, packageName: String, appName: String) {
            if (name.isBlank() || packageName.isBlank()) return
            val idx = findNameIndex(prefix, name)
            if (idx < 0) return
            val end = idx + name.length
            if (end > bestEnd || (end == bestEnd && name.length > bestLen)) {
                bestEnd = end
                bestLen = name.length
                best = SearchPlatform(label, packageName, appName)
            }
        }
        for (info in PlatformRegistry.platforms) {
            consider(info.label, info.label, info.packageName, info.label)
            for (alias in info.aliases) {
                consider(alias, info.label, info.packageName, info.label)
            }
        }
        for (candidate in candidates) {
            if (candidate.label.length < 2) continue
            val label = PlatformRegistry.labelForPackage(candidate.packageName) ?: candidate.label
            consider(candidate.label, label, candidate.packageName, candidate.label)
        }
        return best
    }

    /** 短英文别名（tg/qq/x）按词边界找，避免匹配到英文单词内部；其余按子串找。 */
    private fun findNameIndex(text: String, name: String): Int {
        val isShortAscii = name.length <= 3 && name.all { it.isLetterOrDigit() && it.code < 128 }
        if (!isShortAscii) return text.indexOf(name, ignoreCase = true)
        val match = Regex("(?i)(?<![a-z0-9])${Regex.escape(name)}(?![a-z0-9])").find(text)
        return match?.range?.first ?: -1
    }

    fun parse(
        rawInput: String,
        candidates: List<AppCandidate> = emptyList(),
        lastSimpleTask: SimpleTask? = null
    ): ParsedIntent {
        val raw = rawInput.trim()
        if (raw.isBlank()) {
            return ParsedIntent(
                type = AssistantIntentType.UNKNOWN,
                raw = rawInput,
                confidence = 0f,
                failureReason = "指令为空：先输入要做什么，例如 打开百度搜索天气"
            )
        }
        val s = normalizeInput(raw)
        val compact = s.replace(" ", "")

        // 0.0) 简单模式（默认）：「抖音GPT评论plus128」一句走默认链路，
        // 「再来一条/继续/换快手」复用上次任务。不用背长命令。
        SimpleModeParser.parse(s, lastSimpleTask)?.let { task ->
            return ParsedIntent(
                type = AssistantIntentType.PLAN,
                raw = rawInput,
                platformLabel = task.platformLabel,
                packageName = PlatformRegistry.packageFor(task.platformLabel),
                query = task.keyword.ifBlank { null },
                message = task.content,
                planSteps = task.toPlanSteps(),
                simpleTask = task,
                confidence = 0.97f
            )
        }

        // 0) 多步长命令规划（v5.8.3）：拆句、平台上下文携带；
        // 有未知子句时明确报出原句，绝不塞进搜索词。
        val plan = CommandPlanner.parse(s, candidates)
        if (plan.isMultiStep || plan.hasUnknown || plan.hasConflict) {
            val firstPlatform = plan.steps.firstOrNull { it.platformLabel.isNotBlank() }
            return ParsedIntent(
                type = AssistantIntentType.PLAN,
                raw = rawInput,
                platformLabel = firstPlatform?.platformLabel,
                packageName = firstPlatform?.packageName,
                planSteps = plan.steps,
                planNotice = plan.notice,
                confidence = if (plan.hasUnknown || plan.hasConflict) 0.4f else 0.95f,
                failureReason = if (plan.hasConflict) {
                    plan.conflictQuestion
                } else if (plan.hasUnknown) {
                    "有一句我没听懂：「${plan.unknownClause}」，先不执行。" +
                        "我听懂的是：" + plan.describePlan().ifBlank { "还没有听懂的步骤" } +
                        "。下一步：把没听懂那句换个说法，例如 打开快手、搜索GPT、" +
                        "点击第一个结果、评论测试内容、返回、等3秒；" +
                        "也可以只执行听懂的步骤，或取消。我不会猜，也不会把没听懂的话塞进搜索词。"
                } else {
                    ""
                }
            )
        }

        // 1) 查看已安装软件
        if (listAppTriggers.any { compact.contains(it) }) {
            return ParsedIntent(
                type = AssistantIntentType.LIST_APPS,
                raw = rawInput,
                confidence = 0.95f
            )
        }

        // 1.2) 识别按钮：只报告当前页面按钮证据，不点击。
        if (listOf("识别按钮", "识别控件", "看看按钮", "按钮识别", "识别评论按钮")
                .any { compact.contains(it) }
        ) {
            return ParsedIntent(
                type = AssistantIntentType.RECOGNIZE_BUTTONS,
                raw = rawInput,
                confidence = 0.98f
            )
        }

        // 1.5) 发送评论（先于消息判断，避免「给抖音视频发评论」被误判为消息）
        val commentSlots = parseComment(s)
        if (commentSlots != null) {
            return if (commentSlots.content.isBlank()) {
                ParsedIntent(
                    type = AssistantIntentType.COMMENT,
                    raw = rawInput,
                    platformLabel = commentSlots.platformLabel,
                    packageName = PlatformRegistry.packageFor(commentSlots.platformLabel),
                    link = commentSlots.link,
                    confidence = 0.4f,
                    failureReason = "缺少评论内容：请写清要发什么，例如 打开抖音发送你好"
                )
            } else {
                ParsedIntent(
                    type = AssistantIntentType.COMMENT,
                    raw = rawInput,
                    platformLabel = commentSlots.platformLabel,
                    packageName = PlatformRegistry.packageFor(commentSlots.platformLabel),
                    message = commentSlots.content,
                    link = commentSlots.link,
                    confidence = 0.95f
                )
            }
        }

        // 2) 发送消息（先于打开/搜索判断，避免「打开微信给…」被误判为只打开）
        val slots = parseMessage(s)
        if (slots != null) {
            return if (slots.platformLabel == null) {
                ParsedIntent(
                    type = AssistantIntentType.MESSAGE,
                    raw = rawInput,
                    recipient = slots.recipient,
                    message = slots.message,
                    confidence = 0.6f,
                    failureReason = "缺少平台：请在确认卡选择QQ、微信或Telegram"
                )
            } else {
                ParsedIntent(
                    type = AssistantIntentType.MESSAGE,
                    raw = rawInput,
                    platformLabel = slots.platformLabel,
                    packageName = PlatformRegistry.packageFor(slots.platformLabel),
                    recipient = slots.recipient,
                    message = slots.message,
                    confidence = 0.95f
                )
            }
        }
        // 形似消息但缺槽位时给出明确原因（有平台+给，但切不出发送人/消息）
        val msgPlatform = when {
            s.contains("微信") -> "微信/视频号"
            Regex("(?i)(?<![a-z0-9])(tg|telegram)(?![a-z0-9])").containsMatchIn(s) -> "Telegram"
            s.contains("qq", ignoreCase = true) -> "QQ"
            else -> null
        }
        if (msgPlatform != null && s.contains("给")) {
            return ParsedIntent(
                type = AssistantIntentType.MESSAGE,
                raw = rawInput,
                platformLabel = msgPlatform,
                packageName = PlatformRegistry.packageFor(msgPlatform),
                confidence = 0.4f,
                failureReason = "缺少发送人或消息内容：请写清给谁发、发什么，例如 微信给John说Hello"
            )
        }

        // 3) 搜索：先识别平台，再识别该平台的搜索（v5.7.7 修复）。
        // 说了抖音/快手/tg/微信/QQ 等平台就进该平台内搜索，绝不跳百度；
        // 只有明说百度、或完全没说平台时，才走百度搜索。
        val searchVerbs = listOf("百度搜索", "百度搜", "百度查", "搜索", "搜一下", "查找", "查一下", "搜")
        var bestVerbIndex = -1
        var bestVerb = ""
        for (verb in searchVerbs) {
            val idx = s.indexOf(verb, ignoreCase = true)
            if (idx < 0) continue
            if (bestVerbIndex < 0 || idx < bestVerbIndex ||
                (idx == bestVerbIndex && verb.length > bestVerb.length)
            ) {
                bestVerbIndex = idx
                bestVerb = verb
            }
        }
        if (bestVerbIndex >= 0) {
            val prefix = s.substring(0, bestVerbIndex)
            val explicitBaidu = bestVerb.startsWith("百度")
            val platform = if (explicitBaidu) null else detectSearchPlatform(prefix, candidates)
            var query = s.substring(bestVerbIndex + bestVerb.length)
                .trim().trim(':', ',', '，', '。', ' ')
            // v5.8.2 全链路：「搜索GPT，点击第一个搜索结果，然后评论「测试内容」」
            // 评论尾句与点击尾句都是后续动作，不是搜索词。
            var commentAfterSearch: String? = null
            val commentClause = Regex(
                "[,，、;；。\\s]*(然后|再)?(发评论|发送评论|评论)\\s*[「『\"']?(.+?)[」』\"']?[。!！]?$"
            )
            commentClause.find(query)?.let { match ->
                val content = match.groupValues[3].trim()
                if (content.isNotBlank() && !content.contains("搜索结果")) {
                    commentAfterSearch = content
                    query = query.removeRange(match.range)
                        .trim().trim(':', ',', '，', '。', ' ')
                }
            }
            // v5.8.2：「搜索GPT，点击第一个搜索结果」的尾句是后续动作，不是搜索词。
            // v5.8.3 真机说法：「搜索GPT，第一条结果点击，然后打开第一条视频」
            // 顺序反过来、且可叠两句，都要剥离，搜索词只剩 GPT。
            val firstResultClauses = listOf(
                Regex(
                    "[,，、;；。\\s]*(然后|再)?(点击|点开|打开|点)(一下)?" +
                        "(第一个|首个|第一条|首条|第一)(搜索)?(结果|视频|条目)?[。!！]?$"
                ),
                Regex(
                    "[,，、;；。\\s]*(然后|再)?(第一个|首个|第一条|首条|第一)" +
                        "(搜索)?(结果|视频|条目)?(点击|点开|打开|点)(一下)?[。!！]?$"
                )
            )
            var openFirstResult = false
            var stripped = true
            while (stripped) {
                stripped = false
                for (clause in firstResultClauses) {
                    if (clause.containsMatchIn(query)) {
                        openFirstResult = true
                        query = clause.replace(query, "")
                            .trim().trim(':', ',', '，', '。', ' ')
                        stripped = true
                    }
                }
            }
            // tg/微信/QQ 里「搜索联系人X」是该应用的联系人搜索，搜索词是 X。
            val contactApps = setOf("Telegram", "微信/视频号", "QQ")
            if (platform != null && platform.label in contactApps && query.startsWith("联系人")) {
                query = query.removePrefix("联系人").trim().trim(':', ',', '，', '。', ' ')
            }
            if (platform == null || platform.label == "百度") {
                if (query.isBlank()) {
                    return ParsedIntent(
                        type = AssistantIntentType.BAIDU_SEARCH,
                        raw = rawInput,
                        platformLabel = "百度",
                        packageName = PlatformRegistry.packageFor("百度"),
                        confidence = 0.4f,
                        failureReason = "缺少搜索内容：例如 打开百度搜索天气"
                    )
                }
                return ParsedIntent(
                    type = AssistantIntentType.BAIDU_SEARCH,
                    raw = rawInput,
                    platformLabel = "百度",
                    packageName = PlatformRegistry.packageFor("百度"),
                    query = query,
                    openFirstResult = openFirstResult,
                    commentAfterSearch = commentAfterSearch,
                    confidence = if (explicitBaidu || prefix.contains("百度")) 0.95f else 0.85f
                )
            }
            if (query.isBlank()) {
                return ParsedIntent(
                    type = AssistantIntentType.PLATFORM_SEARCH,
                    raw = rawInput,
                    platformLabel = platform.label,
                    packageName = platform.packageName,
                    appName = platform.appName,
                    confidence = 0.4f,
                    failureReason = "缺少搜索内容：例如 打开${platform.appName}搜索天气"
                )
            }
            return ParsedIntent(
                type = AssistantIntentType.PLATFORM_SEARCH,
                raw = rawInput,
                platformLabel = platform.label,
                packageName = platform.packageName,
                appName = platform.appName,
                query = query,
                openFirstResult = openFirstResult,
                commentAfterSearch = commentAfterSearch,
                confidence = 0.95f
            )
        }

        // 4) 打开软件
        val openMatch = Regex("^\\s*(打开|开启|启动)\\s*(.+)$").find(s)
        if (openMatch != null) {
            val name = openMatch.groupValues[2].trim().trim(':', ',', '，', '。', ' ')
            if (name.isBlank()) {
                return ParsedIntent(
                    type = AssistantIntentType.OPEN_APP,
                    raw = rawInput,
                    confidence = 0.3f,
                    failureReason = "缺少要打开的软件名：例如 打开百度"
                )
            }
            val registryHit = PlatformRegistry.platforms.firstOrNull { info ->
                info.label == name ||
                    info.aliases.any { it.equals(name, ignoreCase = true) } ||
                    info.label.contains(name) ||
                    name.contains(info.label)
            }
            if (registryHit != null) {
                return ParsedIntent(
                    type = AssistantIntentType.OPEN_APP,
                    raw = rawInput,
                    platformLabel = registryHit.label,
                    packageName = registryHit.packageName,
                    appName = registryHit.label,
                    confidence = 0.95f
                )
            }
            val exact = candidates.firstOrNull { it.label.equals(name, ignoreCase = true) }
            val fuzzy = exact ?: candidates
                .filter { it.label.contains(name, ignoreCase = true) || name.contains(it.label, ignoreCase = true) }
                .minByOrNull { kotlin.math.abs(it.label.length - name.length) }
            if (fuzzy != null) {
                return ParsedIntent(
                    type = AssistantIntentType.OPEN_APP,
                    raw = rawInput,
                    platformLabel = PlatformRegistry.labelForPackage(fuzzy.packageName),
                    packageName = fuzzy.packageName,
                    appName = fuzzy.label,
                    confidence = if (exact != null) 0.95f else 0.8f
                )
            }
            return ParsedIntent(
                type = AssistantIntentType.OPEN_APP,
                raw = rawInput,
                appName = name,
                confidence = 0.4f,
                failureReason = "已安装软件中未找到：$name；下一步：检查软件名，或先安装该软件"
            )
        }

        // 5) 未识别
        return ParsedIntent(
            type = AssistantIntentType.UNKNOWN,
            raw = rawInput,
            confidence = 0f,
            failureReason = "本地理解引擎未识别这句指令；下一步：换一种说法，例如 打开百度搜索天气、微信给John说Hello、查看已安装软件"
        )
    }

    /** 自检：跑固定用例，返回逐条通过/失败说明（供助手页面自检按钮回显）。 */
    fun selfTest(candidates: List<AppCandidate> = emptyList()): List<String> {
        val lines = mutableListOf<String>()
        fun check(raw: String, expectType: AssistantIntentType, extra: (ParsedIntent) -> Boolean = { true }) {
            val parsed = parse(raw, candidates)
            val ok = parsed.type == expectType && extra(parsed)
            lines.add("${if (ok) "通过" else "失败"}：「$raw」-> ${parsed.summary()}")
        }
        check("打开百度", AssistantIntentType.OPEN_APP) { it.packageName == "com.baidu.searchbox" }
        check("打开QQ", AssistantIntentType.OPEN_APP) { it.packageName == "com.tencent.mobileqq" }
        check("打开微信", AssistantIntentType.OPEN_APP) { it.packageName == "com.tencent.mm" }
        check("搜索天气", AssistantIntentType.BAIDU_SEARCH) { it.query == "天气" }
        check("在百度搜索天气", AssistantIntentType.BAIDU_SEARCH) { it.query == "天气" }
        check("打开百度搜索天气", AssistantIntentType.BAIDU_SEARCH) { it.query == "天气" }
        check("给张三发消息你好", AssistantIntentType.MESSAGE) { it.recipient == "张三" && it.message == "你好" }
        check("微信给张三说你好", AssistantIntentType.MESSAGE) {
            it.platformLabel == "微信/视频号" && it.recipient == "张三" && it.message == "你好"
        }
        check("QQ给12345发你好", AssistantIntentType.MESSAGE) {
            it.platformLabel == "QQ" && it.recipient == "12345" && it.message == "你好"
        }
        check("查看已安装软件", AssistantIntentType.LIST_APPS)
        check("我手机有什么软件", AssistantIntentType.LIST_APPS)
        check("打开不存在的软件xyz", AssistantIntentType.OPEN_APP) { it.failureReason.contains("未找到") }
        check("微信给John Smith说Hello", AssistantIntentType.MESSAGE) {
            it.platformLabel == "微信/视频号" && it.recipient == "John Smith" && it.message == "Hello"
        }
        check("打开微信给John发消息明天见", AssistantIntentType.MESSAGE) {
            it.platformLabel == "微信/视频号" && it.recipient == "John" && it.message == "明天见"
        }
        check("帮我用微信给Alice_01发送：开会了", AssistantIntentType.MESSAGE) {
            it.platformLabel == "微信/视频号" && it.recipient == "Alice_01" && it.message == "开会了"
        }
        check("在微信里找到Bob给他发消息你好", AssistantIntentType.MESSAGE) {
            it.platformLabel == "微信/视频号" && it.recipient == "Bob" && it.message == "你好"
        }
        check("QQ给John123发消息Hi there", AssistantIntentType.MESSAGE) {
            it.platformLabel == "QQ" && it.recipient == "John123" && it.message == "Hi there"
        }
        check("打开百度，然后搜索天气", AssistantIntentType.BAIDU_SEARCH) { it.query == "天气" }
        check("打开抖音发送你好", AssistantIntentType.COMMENT) {
            it.platformLabel == "抖音" && it.message == "你好"
        }
        check("打开抖音发评论明天见", AssistantIntentType.COMMENT) {
            it.platformLabel == "抖音" && it.message == "明天见"
        }
        check("给抖音视频发评论你好", AssistantIntentType.COMMENT) {
            it.platformLabel == "抖音" && it.message == "你好"
        }
        check("抖音评论Hello world", AssistantIntentType.COMMENT) {
            it.platformLabel == "抖音" && it.message == "Hello world"
        }
        check("打开快手发评论你好", AssistantIntentType.COMMENT) {
            it.platformLabel == "快手" && it.message == "你好"
        }
        check("打开抖音发送你好 https://v.douyin.com/abc/", AssistantIntentType.COMMENT) {
            it.platformLabel == "抖音" && it.message == "你好" && it.link == "https://v.douyin.com/abc/"
        }
        // v5.7.7 平台搜索：说了平台就进该平台搜索，绝不跳百度（反馈包四例 + 抖音）。
        check("打开tg，在tg里搜索soso", AssistantIntentType.PLATFORM_SEARCH) {
            it.platformLabel == "Telegram" && it.packageName == "org.telegram.messenger" && it.query == "soso"
        }
        check("打开快手，用快手搜索仙逆", AssistantIntentType.PLATFORM_SEARCH) {
            it.platformLabel == "快手" && it.packageName == "com.smile.gifmaker" && it.query == "仙逆"
        }
        check("打开tg，搜索联系人soso", AssistantIntentType.PLATFORM_SEARCH) {
            it.platformLabel == "Telegram" && it.query == "soso"
        }
        check("打开微信，搜索联系人A", AssistantIntentType.PLATFORM_SEARCH) {
            it.platformLabel == "微信/视频号" && it.packageName == "com.tencent.mm" && it.query == "A"
        }
        check("打开抖音搜索仙逆", AssistantIntentType.PLATFORM_SEARCH) {
            it.platformLabel == "抖音" && it.packageName == "com.ss.android.ugc.aweme" && it.query == "仙逆"
        }
        check("识别按钮", AssistantIntentType.RECOGNIZE_BUTTONS)
        check("打开QQ搜索联系人张三", AssistantIntentType.PLATFORM_SEARCH) {
            it.platformLabel == "QQ" && it.query == "张三"
        }
        check("打开抖音搜索GPT，点击第一个搜索结果", AssistantIntentType.PLATFORM_SEARCH) {
            it.platformLabel == "抖音" && it.query == "GPT" && it.openFirstResult
        }
        check("打开抖音搜索GPT点第一个", AssistantIntentType.PLATFORM_SEARCH) {
            it.query == "GPT" && it.openFirstResult
        }
        check("打开抖音搜索GPT，点击第一个搜索结果，然后评论「测试内容」", AssistantIntentType.PLATFORM_SEARCH) {
            it.query == "GPT" && it.openFirstResult && it.commentAfterSearch == "测试内容"
        }
        check("打开快手搜索仙逆，点击第一个搜索结果，然后评论你好", AssistantIntentType.PLATFORM_SEARCH) {
            it.platformLabel == "快手" && it.query == "仙逆" && it.commentAfterSearch == "你好"
        }
        // v5.8.3 真机原句：第一条结果点击 / 然后打开第一条视频。
        check("打开快手，搜索GPT，第一条结果点击，然后打开第一条视频", AssistantIntentType.PLATFORM_SEARCH) {
            it.platformLabel == "快手" && it.query == "GPT" && it.openFirstResult
        }
        check("打开快手搜索GPT，首条视频打开，然后评论「测试内容」", AssistantIntentType.PLATFORM_SEARCH) {
            it.query == "GPT" && it.openFirstResult && it.commentAfterSearch == "测试内容"
        }
        return lines
    }
}
