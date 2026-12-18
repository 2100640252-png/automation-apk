package com.automation.work

/**
 * 总控大脑（本地专属理解层）。
 *
 * 职责：把用户在总控聊天面板里说的话解析成总控意图：
 * 查状态/问缺什么/问为什么失败/执行任务/停止/重新捕捉/回放/反馈给Muse/打开设置。
 * 执行类指令（打开软件、百度搜索、QQ微信消息、抖音快手评论）委托给
 * LocalIntentEngine 解析槽位，再由总控做执行前检查后调度自动化服务。
 *
 * 事实判定全部来自确定性检查（MasterDiagnostics），语言层只负责理解和解释，
 * 不猜状态、不编造结果。
 */
enum class MasterIntentType(val label: String) {
    STATUS("检查状态"),
    WHATS_MISSING("缺什么"),
    WHY_FAILED("为什么失败"),
    FEEDBACK("反馈给Muse"),
    STOP("停止任务"),
    RECAPTURE("重新捕捉"),
    REPLAY("回放记住点位"),
    OPEN_SETTINGS("打开无障碍设置"),
    MODEL_STATUS("模型包状态"),
    MODEL_SELF_TEST("模型自检"),
    RESPONDER_START("响应器说明"),
    RECOGNIZE_BUTTONS("识别按钮"),
    GREETING("问候"),
    HELP("帮助"),
    DELEGATE("执行指令"),
    UNKNOWN("未识别")
}

data class MasterIntent(
    val type: MasterIntentType,
    val raw: String,
    val delegate: ParsedIntent? = null,
    val platformLabel: String? = null,
    val forceRecapture: Boolean = false,
    val failureReason: String = ""
)

object TotalControlBrain {

    // 注意：这里绝不能放裸“自检”——“模型自检”含“自检”，放这里会在模型自检
    // 触发词之前命中，导致模型自检永远走到检查状态（v5.7.4 反馈包实测）。
    private val statusTriggers = listOf(
        "检查状态", "查状态", "当前状态", "状态怎么样", "运行状态", "检查一下", "体检"
    )
    private val missingTriggers = listOf(
        "缺什么", "少了什么", "还缺什么", "运行缺什么", "缺哪些", "需要什么", "要注意什么", "注意什么"
    )
    private val whyFailedTriggers = listOf(
        "为什么失败", "为啥失败", "失败原因", "为什么不行", "怎么不行", "为什么没发", "为什么没成功", "哪里出错", "出什么问题"
    )
    private val feedbackTriggers = listOf(
        "反馈给muse", "反馈给 Muse", "生成反馈包", "反馈包", "把问题发给muse", "报告问题"
    )
    private val stopTriggers = listOf(
        "停止任务", "停下", "停止", "取消任务", "别执行了"
    )
    private val settingsTriggers = listOf(
        "打开无障碍设置", "无障碍设置", "去开无障碍", "打开设置"
    )
    private val modelTriggers = listOf(
        "模型包", "本地模型", "开源模型", "ai模型", "模型状态"
    )
    private val modelSelfTestTriggers = listOf(
        "模型自检", "模型测试", "测试模型", "自检模型", "自检"
    )
    private val responderTriggers = listOf(
        "启动响应器", "安装响应器", "响应器启动", "打开响应器", "装响应器"
    )
    private val recognizeTriggers = listOf(
        "识别按钮", "识别控件", "看看按钮", "按钮识别", "识别评论按钮"
    )
    private val greetingTriggers = listOf(
        "你好", "您好", "hello", "hi"
    )
    private val helpTriggers = listOf(
        "帮助", "你能做什么", "怎么用", "使用说明", "功能"
    )

    fun parse(
        rawInput: String,
        candidates: List<AppCandidate> = emptyList(),
        lastSimpleTask: SimpleTask? = null
    ): MasterIntent {
        val raw = rawInput.trim()
        if (raw.isBlank()) {
            return MasterIntent(
                MasterIntentType.UNKNOWN, raw,
                failureReason = "输入为空；下一步：输入指令，例如 检查状态、打开抖音发送测试内容"
            )
        }
        val lower = raw.lowercase()
        val platform = when {
            raw.contains("快手") -> "快手"
            raw.contains("抖音") -> "抖音"
            else -> null
        }
        val recapture = raw.contains("重新捕捉") || raw.contains("重新捕获")
        val replay = raw.contains("回放") || raw.contains("用记住的点位") || raw.contains("按记住的点位")

        // 识别/旧响应器触发词必须在委托意图之前拦下，避免被打开软件正则误判。
        if (recognizeTriggers.any { raw.contains(it) }) {
            return MasterIntent(MasterIntentType.RECOGNIZE_BUTTONS, raw)
        }
        if (responderTriggers.any { raw.contains(it) }) {
            return MasterIntent(MasterIntentType.RESPONDER_START, raw)
        }

        // 执行类指令优先委托：含评论/消息/搜索/打开软件槽位时先解析执行意图，
        // 避免「重新捕捉后打开抖音发送X」被误判为纯切换指令。
        val delegate = LocalIntentEngine.parse(raw, candidates, lastSimpleTask)
        if (delegate.executable &&
            delegate.type in setOf(
                AssistantIntentType.COMMENT,
                AssistantIntentType.MESSAGE,
                AssistantIntentType.BAIDU_SEARCH,
                AssistantIntentType.PLATFORM_SEARCH,
                AssistantIntentType.OPEN_APP,
                AssistantIntentType.PLAN,
                AssistantIntentType.LIST_APPS
            )
        ) {
            return MasterIntent(
                MasterIntentType.DELEGATE, raw,
                delegate = delegate,
                platformLabel = delegate.platformLabel ?: platform,
                forceRecapture = recapture
            )
        }

        // 顺序很关键（v5.7.4 反馈包实测教训）：模型自检触发词必须在状态触发词
        // 之前检查——“模型自检”含“自检”，若状态先查会把自检误判成检查状态。
        return when {
            feedbackTriggers.any { lower.contains(it.lowercase()) || raw.contains(it) } ->
                MasterIntent(MasterIntentType.FEEDBACK, raw)
            whyFailedTriggers.any { raw.contains(it) } ->
                MasterIntent(MasterIntentType.WHY_FAILED, raw)
            missingTriggers.any { raw.contains(it) } ->
                MasterIntent(MasterIntentType.WHATS_MISSING, raw)
            modelSelfTestTriggers.any { raw.contains(it) } ->
                MasterIntent(MasterIntentType.MODEL_SELF_TEST, raw)
            responderTriggers.any { raw.contains(it) } ->
                MasterIntent(MasterIntentType.RESPONDER_START, raw)
            modelTriggers.any { lower.contains(it.lowercase()) || raw.contains(it) } ->
                MasterIntent(MasterIntentType.MODEL_STATUS, raw)
            statusTriggers.any { raw.contains(it) } || raw == "检查" ->
                MasterIntent(MasterIntentType.STATUS, raw)
            greetingTriggers.any { raw == it || raw.startsWith(it) } ->
                MasterIntent(MasterIntentType.GREETING, raw)
            stopTriggers.any { raw == it || raw.startsWith(it) } ->
                MasterIntent(MasterIntentType.STOP, raw)
            settingsTriggers.any { raw.contains(it) } ->
                MasterIntent(MasterIntentType.OPEN_SETTINGS, raw)
            recapture ->
                MasterIntent(MasterIntentType.RECAPTURE, raw, platformLabel = platform, forceRecapture = true)
            replay ->
                MasterIntent(MasterIntentType.REPLAY, raw, platformLabel = platform)
            helpTriggers.any { raw == it || raw.contains(it) } ->
                MasterIntent(MasterIntentType.HELP, raw)
            delegate.type != AssistantIntentType.UNKNOWN ->
                MasterIntent(
                    MasterIntentType.DELEGATE, raw,
                    delegate = delegate,
                    platformLabel = delegate.platformLabel ?: platform,
                    forceRecapture = recapture
                )
            else -> MasterIntent(
                MasterIntentType.UNKNOWN, raw,
                failureReason = delegate.failureReason.ifBlank {
                    "指令未识别；下一步：试试 检查状态、缺什么、打开抖音发送测试内容、打开百度搜索天气"
                }
            )
        }
    }

    fun helpText(): String = buildString {
        appendLine("我是总控助手，自动化单服务识别按钮。你可以直接说：")
        appendLine("· 检查状态 / 缺什么 / 为什么失败：我查自动化权限、单服务识别、版本和最近失败，逐项告诉你缺什么和下一步")
        appendLine("· 识别按钮：在抖音/快手视频页只报告搜索/点赞/评论/收藏/分享/发送的位置和证据，不点击")
        appendLine("· 打开抖音发送测试内容：我先做执行前检查，齐了再让你确认，单服务语义识别按钮后发送")
        appendLine("· 打开百度搜索天气、打开微信给张三发消息你好、打开快手")
        appendLine("· 重新识别：下一次评论只用语义识别，不用保存点位兜底")
        appendLine("· 停止任务、打开无障碍设置、反馈给Muse（生成反馈包，你复制或分享发给我）")
        appendLine("· 模型自检：检查内置开源模型是否就绪并知道自己的总控任务")
        appendLine("· 无需响应器、无需标点：只开自动化屏幕控制")
        append("发送类动作一次只发一条，确认后才执行；没验证成功我不会报成功。")
    }

    /**
     * 聊天门槛：模型原文只有通过这道门才能当聊天回复显示——必须提到总控，
     * 且提到 检查/诊断/反馈 之一。通不过的一律不进聊天，只记日志备查。
     */
    fun passesChatGate(text: String): Boolean =
        text.contains("总控") &&
            (text.contains("检查") || text.contains("诊断") || text.contains("反馈"))

    /** 像不像自由提问（不是指令）：含疑问词/问号时直接走模型问答，不先猜意图。 */
    fun isQuestionLike(text: String): Boolean {
        val t = text.trim()
        if (t.isBlank()) return false
        if (t.contains("?") || t.contains("？")) return true
        return listOf(
            "什么", "为什么", "怎么", "如何", "谁", "哪", "吗", "呢", "多少",
            "介绍", "解释", "讲讲", "说说", "聊聊", "写一", "帮我写"
        ).any { t.contains(it) }
    }

    /**
     * 模型自由问答的合理性过滤（不套总控门槛）：非空、长度上限、
     * 明显复读/乱码拦截。返回可显示的文本，拦截时返回 null。
     */
    fun sanitizeModelAnswer(raw: String): String? {
        val text = raw
            .replace("<|im_end|>", "")
            .replace("<|im_start|>", "")
            .trim()
        if (text.isBlank()) return null
        if (text.length > 1000) return text.take(1000).trim().ifBlank { null }
        val badChars = text.count { it == '�' || (it.code < 32 && it != '\n' && it != '\t') }
        if (badChars > text.length / 10 + 2) return null
        val lines = text.lines().map { it.trim() }.filter { it.isNotBlank() }
        if (lines.size >= 3) {
            val mostRepeated = lines.groupingBy { it }.eachCount().values.maxOrNull() ?: 0
            if (mostRepeated >= 3) return null
        }
        // 同一短片段占满全文的复读（如“好好好好…”）
        if (text.length >= 40) {
            val chunk = text.take(8)
            val occurrences = text.windowed(8).count { it == chunk }
            if (occurrences > text.length / 16) return null
        }
        return text
    }

    /**
     * 解析模型输出的受限意图 JSON。只接受总控类意图；
     * 执行/发送类意图一律拒绝（模型原文不执行动作），非法 JSON 返回 null。
     */
    fun parseModelIntentJson(modelOutput: String, raw: String): MasterIntent? {
        val start = modelOutput.indexOf('{')
        val end = modelOutput.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        val jsonText = modelOutput.substring(start, end + 1)
        val intentName = runCatching {
            org.json.JSONObject(jsonText).optString("intent").trim().uppercase()
        }.getOrNull() ?: return null
        val type = when (intentName) {
            "STATUS" -> MasterIntentType.STATUS
            "WHATS_MISSING" -> MasterIntentType.WHATS_MISSING
            "WHY_FAILED" -> MasterIntentType.WHY_FAILED
            "FEEDBACK" -> MasterIntentType.FEEDBACK
            "STOP" -> MasterIntentType.STOP
            "RECAPTURE" -> MasterIntentType.RECAPTURE
            "REPLAY" -> MasterIntentType.REPLAY
            "OPEN_SETTINGS" -> MasterIntentType.OPEN_SETTINGS
            "MODEL_SELF_TEST" -> MasterIntentType.MODEL_SELF_TEST
            "HELP" -> MasterIntentType.HELP
            else -> return null
        }
        return MasterIntent(type, raw)
    }
}
