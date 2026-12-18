package com.automation.work

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.speech.RecognizerIntent
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/**
 * 总控助手：一个聊天面板，单服务识别按钮并控制自动化。
 *
 * 用户只在这里说话：查状态、问缺什么、问为什么失败、下执行指令、
 * 停止、重新捕捉、生成反馈包。执行前先做诊断检查，缺前提就报缺项，
 * 不盲目执行；发送类动作在聊天里出确认卡，确认后才发，一次一条。
 * 聊天记录持久保存，重启恢复。
 */
private val MasterBg = Color(0xFF0F172A)
private val MasterSurface = Color(0xFF1E293B)
private val MasterAccent = Color(0xFF14B8A6)
private val MasterText = Color(0xFFF1F5F9)
private val MasterSubText = Color(0xFF94A3B8)

private enum class ChatKind { TEXT, CONFIRM_COMMENT, CONFIRM_MESSAGE, CONFIRM_PLAN, FEEDBACK }

private data class ChatMsg(
    val fromUser: Boolean,
    val text: String,
    val kind: ChatKind = ChatKind.TEXT,
    val platform: String = "",
    val recipient: String = "",
    val content: String = "",
    val link: String = "",
    val planSteps: List<PlanStep> = emptyList()
)

private object MasterChatStore {
    private const val PREFS = "master_control_chat"
    private const val KEY_MESSAGES = "messages"
    private const val MAX_MESSAGES = 200

    fun load(context: Context): List<ChatMsg> {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_MESSAGES, "") ?: ""
        if (raw.isBlank()) return emptyList()
        val result = mutableListOf<ChatMsg>()
        runCatching {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                result.add(
                    ChatMsg(
                        fromUser = o.optBoolean("user"),
                        text = o.optString("text")
                    )
                )
            }
        }
        return result
    }

    fun save(context: Context, messages: List<ChatMsg>) {
        val arr = JSONArray()
        messages.takeLast(MAX_MESSAGES).forEach { m ->
            arr.put(JSONObject().put("user", m.fromUser).put("text", m.text))
        }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_MESSAGES, arr.toString()).apply()
    }
}

/** 进程内只自动检测/安装一次模型：总控每次打开都检测状态，但下载+安装只自动触发一次，避免旋转/重进重复跑。 */
private object ModelAutoInstall {
    @Volatile var launched: Boolean = false
}

class MasterControlActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    background = MasterBg,
                    surface = MasterSurface,
                    primary = MasterAccent,
                    onBackground = MasterText,
                    onSurface = MasterText
                )
            ) {
                Surface(modifier = Modifier.fillMaxSize(), color = MasterBg) {
                    MasterChatScreen()
                }
            }
        }
    }
}

@Composable
private fun MasterChatScreen() {
    val context = LocalContext.current
    var messages by remember {
        mutableStateOf(
            MasterChatStore.load(context).ifEmpty {
                listOf(
                    ChatMsg(
                        fromUser = false,
                        text = "直接说短的就行，例如：抖音GPT评论plus128。说 再来一条 就重复上次，换快手 就换平台。"
                    )
                )
            }
        )
    }
    var input by remember { mutableStateOf("") }
    var forceRecapture by remember { mutableStateOf(false) }
    var lastCommand by remember { mutableStateOf("") }
    var lastResult by remember { mutableStateOf(AssistantResultStore.result(context)) }
    var reviewStatus by remember {
        mutableStateOf(AutomationService.instance?.reviewSessionStatus())
    }
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()

    fun append(msg: ChatMsg) {
        messages = messages + msg
        MasterChatStore.save(context, messages)
    }

    fun reply(text: String) = append(ChatMsg(fromUser = false, text = text))

    // 自动化执行结果回传：结果变化时作为助手消息进聊天。
    LaunchedEffect(Unit) {
        while (true) {
            delay(1000)
            reviewStatus = AutomationService.instance?.reviewSessionStatus()
            val current = AssistantResultStore.result(context)
            if (current.isNotBlank() && current != lastResult) {
                lastResult = current
                append(ChatMsg(fromUser = false, text = current))
            }
        }
    }
    // 打开总控自动检测模型在 runModelSelfTest 定义之后触发（见下方 LaunchedEffect），
    // 避免在声明前引用本地函数。
    LaunchedEffect(messages.size) {
        if (messages.isNotEmpty()) listState.animateScrollToItem(messages.size - 1)
    }

    val voiceLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val spoken = result.data
                ?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
                ?.firstOrNull().orEmpty()
            if (spoken.isNotBlank()) {
                input = spoken
            } else {
                reply("语音没识别到内容；下一步：再点语音说一次，或直接打字")
            }
        } else {
            reply("语音输入已取消或不可用；下一步：直接打字输入指令")
        }
    }

    fun requireService(actionLabel: String): AutomationService? {
        val service = AutomationService.instance
        if (service == null) {
            val snap = MasterDiagnostics.snapshot(context)
            reply(
                "不能执行$actionLabel：自动化无障碍未开启或服务未运行。\n" +
                    MasterDiagnostics.renderMissing(snap)
            )
            CoordStore.appendLog(context, "总控执行停止：$actionLabel 时无障碍未连接")
        }
        return service
    }

    fun handleDelegate(parsed: ParsedIntent, recapture: Boolean) {
        when (parsed.type) {
            AssistantIntentType.LIST_APPS -> {
                val apps = InstalledApps.listLaunchable(context)
                reply(
                    "已安装可打开软件共 ${apps.size} 个：" +
                        apps.take(30).joinToString("、") { it.label } +
                        if (apps.size > 30) " 等" else ""
                )
            }
            AssistantIntentType.OPEN_APP -> {
                if (!parsed.executable) {
                    reply(parsed.failureReason)
                } else {
                    requireService("打开软件")?.assistantOpenPlatform(
                        parsed.platformLabel ?: parsed.appName.orEmpty(),
                        parsed.packageName,
                        parsed.appName ?: parsed.platformLabel.orEmpty()
                    )
                }
            }
            AssistantIntentType.BAIDU_SEARCH -> {
                if (!parsed.executable) {
                    reply(parsed.failureReason)
                } else {
                    requireService("百度搜索")?.assistantBaiduSearch(parsed.query.orEmpty())
                }
            }
            AssistantIntentType.PLATFORM_SEARCH -> {
                if (!parsed.executable) {
                    reply(parsed.failureReason)
                } else {
                    reply(
                        "已识别平台：${parsed.platformLabel}，在该平台内搜索「${parsed.query}」" +
                            (if (parsed.openFirstResult) "，然后点击第一个搜索结果" else "") +
                            "（不走百度）"
                    )
                    requireService("平台搜索")?.assistantPlatformSearch(
                        parsed.platformLabel.orEmpty(),
                        parsed.packageName,
                        parsed.appName ?: parsed.platformLabel.orEmpty(),
                        parsed.query.orEmpty(),
                        parsed.openFirstResult,
                        parsed.commentAfterSearch.orEmpty()
                    )
                }
            }
            AssistantIntentType.MESSAGE -> {
                val snap = MasterDiagnostics.snapshot(context)
                if (!snap.automationServiceRunning) {
                    reply("不能发消息：自动化无障碍未开启。\n" + MasterDiagnostics.renderMissing(snap))
                } else {
                    append(
                        ChatMsg(
                            fromUser = false,
                            text = "发送确认（一次只发一个人，确认后才发）",
                            kind = ChatKind.CONFIRM_MESSAGE,
                            platform = parsed.platformLabel.orEmpty(),
                            recipient = parsed.recipient.orEmpty(),
                            content = parsed.message.orEmpty()
                        )
                    )
                }
            }
            AssistantIntentType.COMMENT -> {
                val snap = MasterDiagnostics.snapshot(context)
                val missing = MasterDiagnostics.commentPrecheckMissing(snap)
                if (missing.isNotEmpty()) {
                    reply(
                        "不能发评论，执行前检查缺项：\n" + missing.joinToString("\n") {
                            "· ${it.name}：期望=${it.expected}，实际=${it.actual}；下一步：${it.nextStep}"
                        } + "\n补齐后再发一次指令。"
                    )
                    CoordStore.appendLog(context, "总控评论停止：执行前检查缺项 ${missing.joinToString(",") { it.name }}")
                } else {
                    append(
                        ChatMsg(
                            fromUser = false,
                            text = "评论发送确认（一次只发一条，确认后单服务语义识别按钮并发送）",
                            kind = ChatKind.CONFIRM_COMMENT,
                            platform = parsed.platformLabel.orEmpty(),
                            content = parsed.message.orEmpty(),
                            link = parsed.link.orEmpty()
                        )
                    )
                    if (recapture) forceRecapture = true
                }
            }
            AssistantIntentType.PLAN -> {
                if (!parsed.executable) {
                    if (parsed.planSteps.isNotEmpty()) {
                        append(
                            ChatMsg(
                                fromUser = false,
                                text = parsed.failureReason,
                                kind = ChatKind.CONFIRM_PLAN,
                                planSteps = parsed.planSteps
                            )
                        )
                    } else {
                        reply(parsed.failureReason)
                    }
                } else {
                    val simple = parsed.simpleTask
                    if (simple != null) {
                        SimpleTaskStore.save(context, simple)
                        reply("开始：${simple.oneLine()}")
                    } else {
                        reply(
                            (if (parsed.planNotice.isNotBlank()) parsed.planNotice + "\n" else "") +
                                "开始：" + parsed.planSteps.joinToString(" → ") { it.describe() }
                        )
                    }
                    requireService("多步计划")?.executeCommandPlan(parsed.planSteps)
                }
            }
            else -> reply(parsed.failureReason.ifBlank { "指令未识别；下一步：说 帮助 看可用指令" })
        }
    }

    /**
     * 模型自检 / 自动安装：下载（缺失或部分下载时）-> 校验 -> 加载 -> 生成检查。
     * autoInstall=true 是打开总控时的自动流程：先报“正在检测模型…”；
     * 已就绪且已自检通过时只报“模型已就绪”；通过后报“模型安装成功”
     * （聊天面板 + 模型通知）并记日志“模型已就绪”，失败报确切类别与下一步，
     * 绝不假装成功。autoInstall=false 是手动说“模型自检”的原流程。
     */
    fun runModelSelfTest(autoInstall: Boolean = false) {
        scope.launch {
            val status = LocalModelManager.status(context)
            if (autoInstall) {
                reply("正在检测模型…")
                if (status.ready && status.selfTestPassed) {
                    reply("模型已就绪")
                    return@launch
                }
            }
            if (status.ready) {
                reply("模型包已就绪，正在自检…")
            } else {
                reply(status.describe())
                reply("正在下载模型包，下载完成并校验通过后自动自检…")
            }
            var lastPercent = -1
            val result = LlamaEngine.selfTest(
                context,
                onProgress = { percent ->
                    if (percent in listOf(0, 25, 50, 75, 100) && percent != lastPercent) {
                        lastPercent = percent
                        scope.launch { reply("模型包下载中…$percent%") }
                    }
                },
                onStatus = { text ->
                    if (text.contains("中断") || text.contains("失败") ||
                        text.contains("校验通过") || text.contains("校验中")
                    ) {
                        scope.launch { reply(text) }
                    }
                }
            )
            if (result.passed) {
                if (autoInstall) {
                    reply(LocalModelManager.INSTALL_SUCCESS_TEXT)
                    CoordStore.appendLog(
                        context,
                        "模型已就绪：${LocalModelManager.EXPECTED_MODEL}，自检通过"
                    )
                    ModelDownloadService.notifyInstalled(context)
                } else {
                    reply("模型自检通过：${result.output}")
                }
            } else {
                if (autoInstall) {
                    reply("模型安装失败：${result.reason}")
                } else {
                    reply("模型自检失败：${result.reason}")
                }
            }
        }
    }

    // 打开总控自动检测模型：缺失/部分下载/未校验时自动开始前台下载并安装，
    // 不用等用户说 模型自检；手动说 模型自检 仍可重新检查/重试。
    // 进程内只自动触发一次，避免旋转/重进重复跑。
    LaunchedEffect("modelAutoInstall") {
        if (ModelAutoInstall.launched) return@LaunchedEffect
        ModelAutoInstall.launched = true
        runModelSelfTest(autoInstall = true)
    }

    /**
     * 模型原文门槛：只有通过 TotalControlBrain.passesChatGate 的模型输出才能
     * 当聊天回复显示；通不过就用更严格的提示重试一次，还通不过就丢弃原文
     * （只记日志备查，截断 200 字），改回确定性文案，绝不把莫名其妙的话贴进聊天。
     */
    fun explainWithModel(facts: String) {
        scope.launch {
            val first = LlamaEngine.explainFacts(context, facts)
            val text = (first as? LlamaEngine.GenResult.Ok)?.text
            if (text != null && TotalControlBrain.passesChatGate(text)) {
                reply("模型说明：$text")
                return@launch
            }
            if (text != null) {
                CoordStore.appendLog(context, "模型说明未过门槛，已丢弃原文（截断200字）：${text.take(200)}")
            }
            val retry = LlamaEngine.explainFacts(context, facts, strict = true)
            val retryText = (retry as? LlamaEngine.GenResult.Ok)?.text
            if (retryText != null && TotalControlBrain.passesChatGate(retryText)) {
                reply("模型说明：$retryText")
                return@launch
            }
            if (retryText != null) {
                CoordStore.appendLog(context, "模型说明重试仍未过门槛，已丢弃原文（截断200字）：${retryText.take(200)}")
                reply("模型说明未通过检查，已按上面的检查结果为准（确定性检查结果不变）。")
            }
            // 模型不可用（GenResult.Failed）时保持沉默：失败已由模型层记录，不贴乱码。
        }
    }

    fun summarizeWithModel(feedbackPackage: String) {
        scope.launch {
            val first = LlamaEngine.summarizeFeedback(context, feedbackPackage)
            val text = (first as? LlamaEngine.GenResult.Ok)?.text
            if (text != null && TotalControlBrain.passesChatGate(text)) {
                reply("模型摘要：$text")
                return@launch
            }
            if (text != null) {
                CoordStore.appendLog(context, "模型摘要未过门槛，已丢弃原文（截断200字）：${text.take(200)}")
            }
            val retry = LlamaEngine.summarizeFeedback(context, feedbackPackage, strict = true)
            val retryText = (retry as? LlamaEngine.GenResult.Ok)?.text
            if (retryText != null && TotalControlBrain.passesChatGate(retryText)) {
                reply("模型摘要：$retryText")
                return@launch
            }
            if (retryText != null) {
                CoordStore.appendLog(context, "模型摘要重试仍未过门槛，已丢弃原文（截断200字）：${retryText.take(200)}")
                reply("模型摘要未通过检查，反馈包原文见上方。")
            }
        }
    }

    /**
     * v5.7.8 起无需响应器：旧“启动响应器”指令只说明单服务识别状态，
     * 不再要求开启第二个无障碍服务。
     */
    fun startResponder() {
        val snap = MasterDiagnostics.snapshot(context)
        if (snap.automationAccessibilityEnabled && snap.automationServiceRunning) {
            reply("无需响应器：自动化屏幕控制单服务已就绪，可直接识别搜索/评论/点赞/收藏/分享/发送，也无需标点。")
            CoordStore.appendLog(context, "响应器说明：单服务识别已就绪，无需响应器")
        } else {
            reply("无需响应器；现在只缺自动化屏幕控制。正在打开无障碍设置，只开启“自动化屏幕控制”即可。")
            CoordStore.appendLog(context, "响应器说明：只缺自动化屏幕控制，打开无障碍设置")
            runCatching {
                context.startActivity(
                    Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }.onFailure {
                reply("打开无障碍设置失败：${it.message}；下一步：手动到系统设置→无障碍，只开启 自动化屏幕控制")
            }
        }
    }

    fun recognizeButtons() {
        val service = requireService("识别按钮") ?: return
        reply("正在识别当前前台按钮（只报告证据，不点击）…")
        service.recognizeButtonsReport()
    }

    fun routeMaster(intent: MasterIntent, text: String) {
        when (intent.type) {
            MasterIntentType.STATUS -> {
                val rendered = MasterDiagnostics.renderStatus(MasterDiagnostics.snapshot(context))
                reply(rendered)
                explainWithModel(rendered)
            }
            MasterIntentType.WHATS_MISSING -> {
                val rendered = MasterDiagnostics.renderMissing(MasterDiagnostics.snapshot(context))
                reply(rendered)
                explainWithModel(rendered)
            }
            MasterIntentType.WHY_FAILED -> {
                val rendered = MasterDiagnostics.renderWhyFailed(MasterDiagnostics.snapshot(context))
                reply(rendered)
                explainWithModel(rendered)
            }
            MasterIntentType.MODEL_STATUS ->
                reply(LocalModelManager.status(context).describe())
            MasterIntentType.MODEL_SELF_TEST -> runModelSelfTest()
            MasterIntentType.RESPONDER_START -> startResponder()
            MasterIntentType.RECOGNIZE_BUTTONS -> recognizeButtons()
            MasterIntentType.GREETING ->
                reply("你好，我是总控助手，自动化单服务识别按钮。你可以直接说 检查状态、识别按钮、模型自检，或 打开抖音发送测试内容。")
            MasterIntentType.HELP -> reply(TotalControlBrain.helpText())
            MasterIntentType.STOP -> {
                val service = AutomationService.instance
                if (service != null) {
                    service.stopExecution()
                    reply("已停止当前任务。")
                } else {
                    reply("没有正在运行的任务（自动化服务未运行）。")
                }
                CoordStore.appendLog(context, "总控停止任务")
            }
            MasterIntentType.OPEN_SETTINGS -> {
                reply("正在打开无障碍设置：只开启 自动化屏幕控制 后回来再说 检查状态。")
                runCatching {
                    context.startActivity(
                        Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                }.onFailure {
                    reply("打开无障碍设置失败：${it.message}；下一步：手动到系统设置→无障碍开启")
                }
            }
            MasterIntentType.RECAPTURE -> {
                forceRecapture = true
                reply("已切换：下一次评论重新识别，只用单服务语义识别，不用保存点位兜底。")
            }
            MasterIntentType.REPLAY -> {
                forceRecapture = false
                val snap = MasterDiagnostics.snapshot(context)
                reply(
                    "已切换：下一次评论仍先单服务语义识别；保存点位只在识别不到时兜底。" +
                        "当前抖音兜底 ${snap.douyinCommentPoints} 步、快手兜底 ${snap.kuaishouCommentPoints} 步。"
                )
            }
            MasterIntentType.FEEDBACK -> {
                // 一键内部通道：生成/复制/保存后直接打开分享入口，优先 Muse。
                val result = runCatching { FeedbackChannel.send(context, lastCommand) }
                result.onSuccess {
                    append(ChatMsg(fromUser = false, text = it.text, kind = ChatKind.FEEDBACK))
                    reply(it.message)
                    CoordStore.appendLog(context, "反馈通道：${it.message}")
                }.onFailure {
                    reply("反馈包生成失败：${it.message}；下一步：重试 反馈给Muse")
                }
            }
            MasterIntentType.DELEGATE -> {
                val parsed = intent.delegate
                if (parsed == null) {
                    reply(intent.failureReason.ifBlank { "指令未识别；下一步：说 帮助 看可用指令" })
                } else {
                    handleDelegate(parsed, intent.forceRecapture)
                }
            }
            MasterIntentType.UNKNOWN ->
                reply(intent.failureReason.ifBlank { "指令未识别；下一步：说 帮助 看可用指令" })
        }
    }

    Column(modifier = Modifier.fillMaxSize().padding(12.dp)) {
    /**
     * 不是指令的话走模型：像提问的直接自由问答；不像提问的先让模型猜总控意图，
     * 猜不出再自由问答。模型已安装就必须真正回答，不再回老一套确定性说法；
     * 只有模型不可用/生成失败/输出明显复读乱码时才回确定性文案，并写明确切原因。
     */
    fun modelFallback(text: String, failureReason: String) {
        scope.launch {
            if (!TotalControlBrain.isQuestionLike(text)) {
                val parsed = LlamaEngine.parseIntentWithModel(context, text)
                if (parsed != null) {
                    routeMaster(parsed, text)
                    return@launch
                }
            }
            reply("模型思考中…")
            when (val result = LlamaEngine.answerQuestion(context, text)) {
                is LlamaEngine.GenResult.Ok -> {
                    CoordStore.appendLog(
                        context,
                        "模型问答原文（截断200字）：${result.text.take(200)}"
                    )
                    val answer = TotalControlBrain.sanitizeModelAnswer(result.text)
                    if (answer != null) {
                        reply(answer)
                    } else {
                        CoordStore.appendLog(context, "模型问答被合理性过滤拦截：原文复读/乱码/为空")
                        reply(
                            "模型回答未通过合理性检查（输出复读或乱码，已丢弃原文，日志可查）。" +
                                "确定性回复：$failureReason"
                        )
                    }
                }
                is LlamaEngine.GenResult.Failed -> {
                    reply("模型回答失败：${result.reason}。确定性回复：$failureReason")
                }
            }
        }
    }

    fun handle(rawText: String) {
        val text = rawText.trim()
        if (text.isBlank()) return
        append(ChatMsg(fromUser = true, text = text))
        lastCommand = text
        // v5.8.9 直接命令：说干什么就干什么，不确认、不绕弯。
        if (DirectCommandParser.parse(text) != null || SearchSortParser.isSortCommand(text)) {
            val service = AutomationService.instance
            if (service == null) {
                reply("自动化服务没运行，先开启无障碍「自动化屏幕控制」再说一次。")
            } else {
                reply(service.handleDirectCommand(text))
            }
            return
        }
        val candidates = InstalledApps.candidates(context)
        val intent = TotalControlBrain.parse(text, candidates, SimpleTaskStore.load(context))
        CoordStore.appendLog(context, "总控指令：$text → ${intent.type.label}")
        if (intent.type == MasterIntentType.UNKNOWN) {
            modelFallback(
                text,
                intent.failureReason.ifBlank { "指令未识别；下一步：说 帮助 看可用指令" }
            )
            return
        }
        routeMaster(intent, text)
    }

        Text("总控助手", color = MasterText, fontSize = 20.sp, fontWeight = FontWeight.Bold)
        Text(
            "短命令就行：抖音GPT评论plus128；再来一条重复上次",
            color = MasterSubText, fontSize = 12.sp
        )
        Spacer(Modifier.height(8.dp))
        // 简单模式卡片：上次任务预填，改一个框点一次。
        var simplePlatform by remember {
            mutableStateOf(SimpleTaskStore.load(context)?.platformLabel ?: "抖音")
        }
        var simpleKeyword by remember {
            mutableStateOf(SimpleTaskStore.load(context)?.keyword ?: "GPT")
        }
        var simpleContent by remember {
            mutableStateOf(SimpleTaskStore.load(context)?.content ?: "plus128")
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            OutlinedTextField(
                value = simplePlatform, onValueChange = { simplePlatform = it },
                label = { Text("平台", color = MasterSubText, fontSize = 11.sp) },
                modifier = Modifier.weight(1f), singleLine = true
            )
            OutlinedTextField(
                value = simpleKeyword, onValueChange = { simpleKeyword = it },
                label = { Text("关键词", color = MasterSubText, fontSize = 11.sp) },
                modifier = Modifier.weight(1f), singleLine = true
            )
            OutlinedTextField(
                value = simpleContent, onValueChange = { simpleContent = it },
                label = { Text("评论内容", color = MasterSubText, fontSize = 11.sp) },
                modifier = Modifier.weight(1.4f), singleLine = true
            )
            Button(
                onClick = {
                    handle(
                        simplePlatform.trim() + simpleKeyword.trim() +
                            "评论" + simpleContent.trim()
                    )
                },
                colors = ButtonDefaults.buttonColors(containerColor = MasterAccent),
                shape = RoundedCornerShape(12.dp)
            ) {
                Text("一键评论", color = MasterBg, fontWeight = FontWeight.Bold)
            }
        }
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf("检查状态", "识别按钮", "缺什么", "为什么失败", "反馈给Muse", "停止任务").forEach { chip ->
                Button(
                    onClick = { handle(chip) },
                    colors = ButtonDefaults.buttonColors(containerColor = MasterSurface),
                    shape = RoundedCornerShape(16.dp)
                ) {
                    Text(chip, color = MasterText, fontSize = 12.sp)
                }
            }
        }
        reviewStatus?.takeIf { it.active }?.let { status ->
            Spacer(Modifier.height(8.dp))
            Card(
                colors = CardDefaults.cardColors(containerColor = MasterSurface),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(10.dp)) {
                    Text(status.describe(), color = MasterText, fontSize = 13.sp)
                    Text(
                        "直接在下面输入框说：点赞 / 收藏 / 分享 / 评论 / 分析 / 下一条 / 停止",
                        color = MasterSubText, fontSize = 12.sp
                    )
                    Spacer(Modifier.height(6.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf("点赞", "收藏", "分享", "评论", "分析", "下一条", "停止").forEach { word ->
                            Button(
                                onClick = { handle(word) },
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = MasterAccent
                                ),
                                shape = RoundedCornerShape(16.dp)
                            ) {
                                Text(word, color = MasterBg, fontSize = 12.sp)
                            }
                        }
                    }
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        LazyColumn(
            state = listState,
            modifier = Modifier.weight(1f).fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            items(messages) { msg ->
                ChatBubble(
                    msg = msg,
                    forceRecapture = forceRecapture,
                    onToggleRecapture = { forceRecapture = !forceRecapture },
                    onConfirmComment = { m ->
                        requireService("发送评论")?.assistantSendComment(
                            m.platform, m.content, m.link.ifBlank { null }, forceRecapture
                        )
                    },
                    onConfirmMessage = { m, platform ->
                        requireService("发送消息")?.assistantSendMessage(
                            platform, m.recipient, m.content
                        )
                    },
                    onConfirmPlan = { m ->
                        reply(
                            "好，只执行听懂的步骤：" + m.planSteps.mapIndexed { i, step ->
                                "${i + 1}${step.describe()}"
                            }.joinToString(" ")
                        )
                        requireService("多步计划")?.executeCommandPlan(m.planSteps)
                    },
                    onCancel = {
                        reply("已取消：未执行任何发送。")
                        CoordStore.appendLog(context, "总控发送已取消：用户取消，未发送")
                    },
                    onCopyFeedback = { text ->
                        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        clipboard.setPrimaryClip(ClipData.newPlainText("feedback", text))
                        Toast.makeText(context, "反馈包已复制", Toast.LENGTH_SHORT).show()
                    },
                    onShareFeedback = { text ->
                        val result = runCatching { FeedbackChannel.shareText(context, text) }
                        result.onSuccess { reply(it.message) }
                            .onFailure {
                                reply("分享失败：${it.message}；下一步：点复制反馈包，粘贴发给Muse")
                            }
                    }
                )
            }
        }
        Spacer(Modifier.height(8.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            OutlinedTextField(
                value = input,
                onValueChange = { input = it },
                placeholder = { Text("直接说：点赞/分享/评论plus128/分析/下一条", color = MasterSubText) },
                modifier = Modifier.weight(1f)
            )
            Button(
                onClick = {
                    val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                        putExtra(
                            RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                            RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
                        )
                        putExtra(RecognizerIntent.EXTRA_LANGUAGE, "zh-CN")
                        putExtra(RecognizerIntent.EXTRA_PROMPT, "说指令")
                    }
                    runCatching { voiceLauncher.launch(intent) }.onFailure {
                        reply("语音输入不可用：${it.message}；下一步：直接打字输入指令")
                    }
                },
                colors = ButtonDefaults.buttonColors(containerColor = MasterSurface),
                shape = RoundedCornerShape(12.dp)
            ) {
                Text("语音", color = MasterText)
            }
            Button(
                onClick = {
                    val text = input
                    input = ""
                    handle(text)
                },
                colors = ButtonDefaults.buttonColors(containerColor = MasterAccent),
                shape = RoundedCornerShape(12.dp)
            ) {
                Text("发送", color = MasterBg, fontWeight = FontWeight.Bold)
            }
        }
    }
}

@Composable
private fun ChatBubble(
    msg: ChatMsg,
    forceRecapture: Boolean,
    onToggleRecapture: () -> Unit,
    onConfirmComment: (ChatMsg) -> Unit,
    onConfirmMessage: (ChatMsg, String) -> Unit,
    onConfirmPlan: (ChatMsg) -> Unit,
    onCancel: () -> Unit,
    onCopyFeedback: (String) -> Unit,
    onShareFeedback: (String) -> Unit
) {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = if (msg.fromUser) MasterAccent else MasterSurface
        ),
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(10.dp)) {
            Text(
                if (msg.fromUser) "我" else "总控助手",
                color = if (msg.fromUser) MasterBg else MasterSubText,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold
            )
            Text(
                msg.text,
                color = if (msg.fromUser) MasterBg else MasterText,
                fontSize = 13.sp
            )
            when (msg.kind) {
                ChatKind.CONFIRM_COMMENT -> {
                    Spacer(Modifier.height(4.dp))
                    Text("平台：${msg.platform}", color = MasterSubText, fontSize = 12.sp)
                    if (msg.link.isNotBlank()) {
                        Text("链接：${msg.link}", color = MasterSubText, fontSize = 12.sp)
                    }
                    Text("评论内容：${msg.content}", color = MasterSubText, fontSize = 12.sp)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Button(
                            onClick = onToggleRecapture,
                            colors = ButtonDefaults.buttonColors(containerColor = MasterBg),
                            shape = RoundedCornerShape(10.dp)
                        ) {
                            Text(
                                if (forceRecapture) "重新识别：开" else "重新识别：关",
                                color = MasterText, fontSize = 12.sp
                            )
                        }
                        Button(
                            onClick = { onConfirmComment(msg) },
                            colors = ButtonDefaults.buttonColors(containerColor = MasterAccent),
                            shape = RoundedCornerShape(10.dp)
                        ) {
                            Text("确认发送", color = MasterBg, fontSize = 12.sp)
                        }
                        Button(
                            onClick = onCancel,
                            colors = ButtonDefaults.buttonColors(containerColor = MasterBg),
                            shape = RoundedCornerShape(10.dp)
                        ) {
                            Text("取消", color = MasterText, fontSize = 12.sp)
                        }
                    }
                }
                ChatKind.CONFIRM_MESSAGE -> {
                    Spacer(Modifier.height(4.dp))
                    Text("发送人：${msg.recipient}", color = MasterSubText, fontSize = 12.sp)
                    Text("消息内容：${msg.content}", color = MasterSubText, fontSize = 12.sp)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (msg.platform.isBlank()) {
                            Button(
                                onClick = { onConfirmMessage(msg, "QQ") },
                                colors = ButtonDefaults.buttonColors(containerColor = MasterAccent),
                                shape = RoundedCornerShape(10.dp)
                            ) {
                                Text("用QQ发送", color = MasterBg, fontSize = 12.sp)
                            }
                            Button(
                                onClick = { onConfirmMessage(msg, "微信/视频号") },
                                colors = ButtonDefaults.buttonColors(containerColor = MasterAccent),
                                shape = RoundedCornerShape(10.dp)
                            ) {
                                Text("用微信发送", color = MasterBg, fontSize = 12.sp)
                            }
                        } else {
                            Text("平台：${msg.platform}", color = MasterSubText, fontSize = 12.sp)
                            Button(
                                onClick = { onConfirmMessage(msg, msg.platform) },
                                colors = ButtonDefaults.buttonColors(containerColor = MasterAccent),
                                shape = RoundedCornerShape(10.dp)
                            ) {
                                Text("确认发送", color = MasterBg, fontSize = 12.sp)
                            }
                        }
                        Button(
                            onClick = onCancel,
                            colors = ButtonDefaults.buttonColors(containerColor = MasterBg),
                            shape = RoundedCornerShape(10.dp)
                        ) {
                            Text("取消", color = MasterText, fontSize = 12.sp)
                        }
                    }
                }
                ChatKind.CONFIRM_PLAN -> {
                    Spacer(Modifier.height(4.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Button(
                            onClick = { onConfirmPlan(msg) },
                            colors = ButtonDefaults.buttonColors(containerColor = MasterAccent),
                            shape = RoundedCornerShape(10.dp)
                        ) {
                            Text("只执行听懂的", color = MasterBg, fontSize = 12.sp)
                        }
                        Button(
                            onClick = onCancel,
                            colors = ButtonDefaults.buttonColors(containerColor = MasterBg),
                            shape = RoundedCornerShape(10.dp)
                        ) {
                            Text("取消", color = MasterText, fontSize = 12.sp)
                        }
                    }
                }
                ChatKind.FEEDBACK -> {
                    Spacer(Modifier.height(4.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Button(
                            onClick = { onCopyFeedback(msg.text) },
                            colors = ButtonDefaults.buttonColors(containerColor = MasterAccent),
                            shape = RoundedCornerShape(10.dp)
                        ) {
                            Text("复制反馈包", color = MasterBg, fontSize = 12.sp)
                        }
                        Button(
                            onClick = { onShareFeedback(msg.text) },
                            colors = ButtonDefaults.buttonColors(containerColor = MasterBg),
                            shape = RoundedCornerShape(10.dp)
                        ) {
                            Text("反馈给Muse", color = MasterText, fontSize = 12.sp)
                        }
                    }
                }
                ChatKind.TEXT -> Unit
            }
        }
    }
}
