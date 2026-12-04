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
    MESSAGE("发送消息"),
    COMMENT("发送评论"),
    LIST_APPS("查看已安装软件"),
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
        for (platformWord in listOf("在微信", "在qq", "在QQ")) {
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
        if (bestDelimiter in listOf("给他", "给她", "在微信", "在qq", "在QQ")) {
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
        val qqMatch = Regex("(?i)qq").find(s)
        val platformLabel: String?
        val platformEnd: Int
        when {
            wechatIndex >= 0 && (qqMatch == null || wechatIndex < qqMatch.range.first) -> {
                platformLabel = "微信/视频号"
                platformEnd = wechatIndex + 2
            }
            qqMatch != null -> {
                platformLabel = "QQ"
                platformEnd = qqMatch.range.last + 1
            }
            else -> {
                platformLabel = null
                platformEnd = -1
            }
        }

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
        "抖音" to "抖音", "快手" to "快手", "小红书" to "小红书",
        "B站" to "B站", "b站" to "B站", "哔哩哔哩" to "B站", "bilibili" to "B站"
    )

    private fun platformFromLink(link: String): String? {
        val lower = link.lowercase()
        return when {
            lower.contains("douyin") -> "抖音"
            lower.contains("kuaishou") || lower.contains("gifshow") -> "快手"
            lower.contains("xiaohongshu") || lower.contains("xhslink") -> "小红书"
            lower.contains("bilibili") || lower.contains("b23.tv") -> "B站"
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

    fun parse(rawInput: String, candidates: List<AppCandidate> = emptyList()): ParsedIntent {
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

        // 1) 查看已安装软件
        if (listAppTriggers.any { compact.contains(it) }) {
            return ParsedIntent(
                type = AssistantIntentType.LIST_APPS,
                raw = rawInput,
                confidence = 0.95f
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
                    failureReason = "缺少平台：请在确认卡选择QQ或微信"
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
        if ((s.contains("微信") || s.contains("qq", ignoreCase = true)) && s.contains("给")) {
            return ParsedIntent(
                type = AssistantIntentType.MESSAGE,
                raw = rawInput,
                platformLabel = if (s.contains("微信")) "微信/视频号" else "QQ",
                packageName = PlatformRegistry.packageFor(if (s.contains("微信")) "微信/视频号" else "QQ"),
                confidence = 0.4f,
                failureReason = "缺少发送人或消息内容：请写清给谁发、发什么，例如 微信给John说Hello"
            )
        }

        // 3) 百度搜索 / 搜索（含 打开百度，然后搜索X / 打开百度查一下X）
        val searchVerbs = listOf("搜索", "搜一下", "查一下", "百度搜", "百度查")
        var bestVerbIndex = -1
        var bestVerb = ""
        for (verb in searchVerbs) {
            val idx = s.lastIndexOf(verb)
            if (idx < 0) continue
            if (idx > bestVerbIndex || (idx == bestVerbIndex && verb.length > bestVerb.length)) {
                bestVerbIndex = idx
                bestVerb = verb
            }
        }
        if (bestVerbIndex >= 0) {
            val query = s.substring(bestVerbIndex + bestVerb.length)
                .trim().trim(':', ',', '。', ' ')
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
                confidence = if (s.contains("百度")) 0.95f else 0.85f
            )
        }

        // 4) 打开软件
        val openMatch = Regex("^\\s*(打开|开启|启动)\\s*(.+)$").find(s)
        if (openMatch != null) {
            val name = openMatch.groupValues[2].trim().trim(':', ',', '。', ' ')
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
        return lines
    }
}
