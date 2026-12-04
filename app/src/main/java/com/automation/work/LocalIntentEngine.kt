package com.automation.work

/**
 * 本地理解引擎（离线规则解析，不是大模型、不联网）。
 *
 * 把用户在助手页面输入的一句话解析成结构化意图：意图类型 + 槽位
 * （平台/软件/搜索词/发送人/消息内容）+ 置信度 + 明确的解析失败原因。
 * 解析不了就明确说原因和下一步，绝不猜着执行。
 */
enum class AssistantIntentType(val label: String) {
    OPEN_APP("打开软件"),
    BAIDU_SEARCH("百度搜索"),
    MESSAGE("发送消息"),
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
        message?.let { parts.add("消息=$it") }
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

    private data class MessagePattern(val regex: Regex, val platformLabel: String?)

    private val messagePatterns: List<MessagePattern> = listOf(
        MessagePattern(Regex("^\\s*微信\\s*给\\s*(.+?)\\s*发消息\\s*[:：]?\\s*([\\s\\S]+)$"), "微信/视频号"),
        MessagePattern(Regex("^\\s*微信\\s*给\\s*(.+?)\\s*发送\\s*[:：]?\\s*([\\s\\S]+)$"), "微信/视频号"),
        MessagePattern(Regex("^\\s*微信\\s*给\\s*(.+?)\\s*说\\s*[:：]?\\s*([\\s\\S]+)$"), "微信/视频号"),
        MessagePattern(Regex("^\\s*微信\\s*给\\s*(.+?)\\s*发\\s*[:：]?\\s*([\\s\\S]+)$"), "微信/视频号"),
        MessagePattern(Regex("^\\s*(?i)qq\\s*给\\s*(.+?)\\s*发消息\\s*[:：]?\\s*([\\s\\S]+)$"), "QQ"),
        MessagePattern(Regex("^\\s*(?i)qq\\s*给\\s*(.+?)\\s*发送\\s*[:：]?\\s*([\\s\\S]+)$"), "QQ"),
        MessagePattern(Regex("^\\s*(?i)qq\\s*给\\s*(.+?)\\s*说\\s*[:：]?\\s*([\\s\\S]+)$"), "QQ"),
        MessagePattern(Regex("^\\s*(?i)qq\\s*给\\s*(.+?)\\s*发\\s*[:：]?\\s*([\\s\\S]+)$"), "QQ"),
        MessagePattern(Regex("^\\s*给\\s*(.+?)\\s*发消息\\s*[:：]?\\s*([\\s\\S]+)$"), null),
        MessagePattern(Regex("^\\s*给\\s*(.+?)\\s*发送\\s*[:：]?\\s*([\\s\\S]+)$"), null),
        MessagePattern(Regex("^\\s*给\\s*(.+?)\\s*说\\s*[:：]?\\s*([\\s\\S]+)$"), null)
    )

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
        val compact = raw.replace(" ", "").replace("　", "")

        // 1) 查看已安装软件
        if (listAppTriggers.any { compact.contains(it) }) {
            return ParsedIntent(
                type = AssistantIntentType.LIST_APPS,
                raw = rawInput,
                confidence = 0.95f
            )
        }

        // 2) 发送消息（先于打开/搜索判断，避免「微信给…」被误判）
        for (pattern in messagePatterns) {
            val match = pattern.regex.find(raw) ?: continue
            val recipient = match.groupValues[1].trim().trim('：', ':', '，', ',')
            val message = match.groupValues[2].trim()
            if (recipient.isBlank()) {
                return ParsedIntent(
                    type = AssistantIntentType.MESSAGE,
                    raw = rawInput,
                    platformLabel = pattern.platformLabel,
                    packageName = pattern.platformLabel?.let { PlatformRegistry.packageFor(it) },
                    message = message.ifBlank { null },
                    confidence = 0.4f,
                    failureReason = "缺少发送人：请写清给谁发，例如 微信给张三说你好"
                )
            }
            if (message.isBlank()) {
                return ParsedIntent(
                    type = AssistantIntentType.MESSAGE,
                    raw = rawInput,
                    platformLabel = pattern.platformLabel,
                    packageName = pattern.platformLabel?.let { PlatformRegistry.packageFor(it) },
                    recipient = recipient,
                    confidence = 0.4f,
                    failureReason = "缺少消息内容：请在发送人后面写清要发什么"
                )
            }
            return if (pattern.platformLabel == null) {
                ParsedIntent(
                    type = AssistantIntentType.MESSAGE,
                    raw = rawInput,
                    recipient = recipient,
                    message = message,
                    confidence = 0.6f,
                    failureReason = "缺少平台：请在确认卡选择QQ或微信"
                )
            } else {
                ParsedIntent(
                    type = AssistantIntentType.MESSAGE,
                    raw = rawInput,
                    platformLabel = pattern.platformLabel,
                    packageName = PlatformRegistry.packageFor(pattern.platformLabel),
                    recipient = recipient,
                    message = message,
                    confidence = 0.95f
                )
            }
        }

        // 3) 百度搜索 / 搜索
        val searchQuery: String? = when {
            raw.contains("搜索") -> raw.substringAfterLast("搜索")
            raw.contains("搜一下") -> raw.substringAfterLast("搜一下")
            raw.contains("查一下") -> raw.substringAfterLast("查一下")
            compact.contains("百度搜") -> raw.substringAfterLast("搜")
            else -> null
        }
        if (searchQuery != null) {
            val query = searchQuery.trim().trim('：', ':', '，', ',', '。')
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
                confidence = if (raw.contains("百度")) 0.95f else 0.85f
            )
        }

        // 4) 打开软件
        val openMatch = Regex("^\\s*(打开|开启|启动)\\s*(.+)$").find(raw)
        if (openMatch != null) {
            val name = openMatch.groupValues[2].trim().trim('：', ':', '，', ',', '。')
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
            failureReason = "本地理解引擎未识别这句指令；下一步：换一种说法，例如 打开百度搜索天气、微信给张三说你好、查看已安装软件"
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
        return lines
    }
}
