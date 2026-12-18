package com.automation.work

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.delay

private val AssistantBg = Color(0xFF0F172A)
private val AssistantSurface = Color(0xFF1E293B)
private val AssistantAccent = Color(0xFF14B8A6)
private val AssistantAccentDark = Color(0xFF0F766E)
private val AssistantText = Color(0xFFF1F5F9)
private val AssistantSubText = Color(0xFF94A3B8)
private val AssistantWarn = Color(0xFFF87171)

class AssistantActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // v5.6.0 起自动化助手入口统一转到总控助手聊天面板。
        startActivity(Intent(this, MasterControlActivity::class.java))
        finish()
        return
        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    background = AssistantBg,
                    surface = AssistantSurface,
                    primary = AssistantAccent,
                    onBackground = AssistantText,
                    onSurface = AssistantText
                )
            ) {
                Surface(modifier = Modifier.fillMaxSize(), color = AssistantBg) {
                    AssistantScreen()
                }
            }
        }
    }
}

@Composable
private fun AssistantScreen() {
    val context = LocalContext.current
    var refresh by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(1000)
            refresh++
        }
    }

    var command by remember { mutableStateOf(AssistantResultStore.command(context)) }
    var resultText by remember { mutableStateOf(AssistantResultStore.result(context)) }
    var voiceStatus by remember { mutableStateOf("语音：未开始。文字输入走离线本地理解引擎；系统语音识别可能联网") }
    var appFilter by remember { mutableStateOf("") }
    var confirmPlatform by remember { mutableStateOf<String?>(null) }
    var forceRecapture by remember { mutableStateOf(false) }

    LaunchedEffect(refresh) {
        val stored = AssistantResultStore.result(context)
        if (stored.isNotBlank() && stored != resultText) resultText = stored
    }

    val installedApps = remember(refresh) { InstalledApps.listLaunchable(context) }
    val candidates = remember(installedApps) {
        installedApps.map { AppCandidate(it.label, it.packageName) }
    }
    val parsed = remember(command, candidates) { LocalIntentEngine.parse(command, candidates) }
    val connected = AutomationService.isConnected()
    val pending = remember(refresh) { AssistantResultStore.pendingMessage(context) }

    fun showResult(text: String) {
        resultText = text
        AssistantResultStore.setResult(context, text)
    }

    fun requireService(actionName: String): AutomationService? {
        val service = AutomationService.instance
        if (service == null) {
            val text = "自动化引擎未连接：无障碍未开启，无法$actionName；下一步：点下方开无障碍设置，开启 自动化屏幕控制 后返回本页"
            showResult(text)
            CoordStore.appendLog(context, "助手执行停止：$text")
        }
        return service
    }

    // ---------- 语音 ----------
    val recognizer = remember {
        if (SpeechRecognizer.isRecognitionAvailable(context)) {
            SpeechRecognizer.createSpeechRecognizer(context)
        } else {
            null
        }
    }
    DisposableEffect(recognizer) {
        onDispose { recognizer?.destroy() }
    }
    fun startVoice() {
        val rec = recognizer
        if (rec == null) {
            voiceStatus = "语音：本机系统语音识别不可用；下一步：用文字输入（离线本地理解）"
            CoordStore.appendLog(context, "助手语音失败：系统语音识别不可用")
            return
        }
        rec.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                voiceStatus = "语音：正在听，请说话"
            }
            override fun onBeginningOfSpeech() {
                voiceStatus = "语音：已开始说话"
            }
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {
                voiceStatus = "语音：识别中"
            }
            override fun onError(error: Int) {
                voiceStatus = "语音：识别失败（错误码 $error）；下一步：重试或用文字输入"
                CoordStore.appendLog(context, "助手语音失败：系统识别错误码 $error")
            }
            override fun onResults(results: Bundle?) {
                val text = results
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                    .orEmpty()
                if (text.isNotBlank()) {
                    command = text
                    AssistantResultStore.saveCommand(context, text)
                    voiceStatus = "语音：已识别「$text」"
                    CoordStore.appendLog(context, "助手语音已识别：$text")
                } else {
                    voiceStatus = "语音：没有识别到内容；下一步：重试或用文字输入"
                }
            }
            override fun onPartialResults(partialResults: Bundle?) {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "zh-CN")
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        }
        voiceStatus = "语音：启动中。系统识别可能联网，文字理解为离线本地理解引擎"
        CoordStore.appendLog(context, "助手语音识别开始：系统识别可能联网，文字理解为离线本地理解引擎")
        runCatching { rec.startListening(intent) }.onFailure {
            voiceStatus = "语音：启动失败（${it.javaClass.simpleName}）；下一步：用文字输入"
            CoordStore.appendLog(context, "助手语音失败：启动失败 ${it.javaClass.simpleName} ${it.message}")
        }
    }
    val audioPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            startVoice()
        } else {
            voiceStatus = "语音：录音权限被拒绝；下一步：在系统设置允许录音，或用文字输入"
            CoordStore.appendLog(context, "助手语音失败：录音权限被拒绝")
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(14.dp)
            .verticalScroll(rememberScrollState())
    ) {
        Text("自动化助手", color = AssistantText, fontSize = 22.sp, fontWeight = FontWeight.Bold)
        Text(
            "本地理解引擎：离线文字理解，不是大模型。你说一句，助手连接自动化执行，并把结果反馈回来。",
            color = AssistantSubText,
            fontSize = 13.sp
        )
        Spacer(Modifier.height(10.dp))

        // ---------- 连接卡 ----------
        Card(
            colors = CardDefaults.cardColors(containerColor = AssistantSurface),
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(12.dp)) {
                Text("连接状态", color = AssistantText, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                Text(
                    if (connected) "自动化引擎：已连接（无障碍已开启）" else "自动化引擎：未连接（无障碍未开启）",
                    color = if (connected) AssistantAccent else AssistantWarn,
                    fontSize = 13.sp
                )
                Text(AutomationService.statusLine, color = AssistantSubText, fontSize = 12.sp)
                if (!connected) {
                    Text(
                        "下一步：点开无障碍设置，找到 自动化屏幕控制 并开启，然后返回本页。",
                        color = AssistantSubText,
                        fontSize = 12.sp
                    )
                }
                val baiduInstalled = InstalledApps.isInstalled(context, "com.baidu.searchbox")
                val qqInstalled = InstalledApps.isInstalled(context, "com.tencent.mobileqq")
                val wechatInstalled = InstalledApps.isInstalled(context, "com.tencent.mm")
                Text(
                    "百度：${if (baiduInstalled) "已安装" else "未安装（搜索将走网页回退路由）"}",
                    color = AssistantSubText, fontSize = 12.sp
                )
                Text(
                    "QQ：${if (qqInstalled) "已安装" else "未安装（QQ消息无法执行）"}",
                    color = AssistantSubText, fontSize = 12.sp
                )
                Text(
                    "微信：${if (wechatInstalled) "已安装" else "未安装（微信消息无法执行）"}",
                    color = AssistantSubText, fontSize = 12.sp
                )
                Spacer(Modifier.height(6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    AssistantAction("开无障碍设置") {
                        context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                    }
                    AssistantAction("打开自动化工作") {
                        context.startActivity(Intent(context, MainActivity::class.java))
                    }
                    AssistantAction("自检") {
                        val lines = LocalIntentEngine.selfTest(candidates)
                        val passed = lines.count { it.startsWith("通过") }
                        val text = buildString {
                            appendLine("助手自检：本地理解引擎 $passed/${lines.size} 通过")
                            lines.forEach { appendLine(it) }
                            appendLine("已安装软件：${installedApps.size} 个")
                            appendLine("自动化引擎：${if (connected) "已连接" else "未连接，下一步开启无障碍"}")
                        }.trim()
                        showResult(text)
                        CoordStore.appendLog(context, "助手自检完成：本地理解引擎 $passed/${lines.size} 通过，已安装软件 ${installedApps.size} 个，引擎=${if (connected) "已连接" else "未连接"}")
                    }
                }
            }
        }
        Spacer(Modifier.height(10.dp))

        // ---------- 指令输入 ----------
        Text("指令", color = AssistantText, fontSize = 15.sp, fontWeight = FontWeight.Bold)
        Text(
            "例如：打开百度搜索天气 / 微信给张三说你好 / QQ给12345发你好 / 查看已安装软件",
            color = AssistantSubText,
            fontSize = 12.sp
        )
        OutlinedTextField(
            value = command,
            onValueChange = {
                command = it
                AssistantResultStore.saveCommand(context, it)
                confirmPlatform = null
            },
            label = { Text("输入指令（每次输入自动保存）") },
            modifier = Modifier.fillMaxWidth()
        )
        Text(voiceStatus, color = AssistantSubText, fontSize = 12.sp)
        Spacer(Modifier.height(6.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            AssistantAction("语音输入") {
                val granted = ContextCompat.checkSelfPermission(
                    context, Manifest.permission.RECORD_AUDIO
                ) == PackageManager.PERMISSION_GRANTED
                if (granted) startVoice() else audioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            }
            if (parsed.type != AssistantIntentType.MESSAGE && parsed.type != AssistantIntentType.COMMENT) {
                AssistantAction("执行") {
                    when (parsed.type) {
                        AssistantIntentType.LIST_APPS -> {
                            showResult("已安装软件共 ${installedApps.size} 个，见下方列表，点任意软件即可打开")
                            CoordStore.appendLog(context, "助手已列出已安装软件：共 ${installedApps.size} 个")
                        }
                        AssistantIntentType.OPEN_APP -> {
                            if (!parsed.executable) {
                                showResult(parsed.failureReason)
                                CoordStore.appendLog(context, "助手执行停止：${parsed.failureReason}")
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
                                showResult(parsed.failureReason)
                                CoordStore.appendLog(context, "助手执行停止：${parsed.failureReason}")
                            } else {
                                requireService("百度搜索")?.assistantBaiduSearch(parsed.query.orEmpty())
                            }
                        }
                        AssistantIntentType.RECOGNIZE_BUTTONS -> {
                            requireService("识别按钮")?.recognizeButtonsReport()
                        }
                        AssistantIntentType.PLATFORM_SEARCH -> {
                            if (!parsed.executable) {
                                showResult(parsed.failureReason)
                                CoordStore.appendLog(context, "助手执行停止：${parsed.failureReason}")
                            } else {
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
                        AssistantIntentType.PLAN -> {
                            if (!parsed.executable) {
                                showResult(parsed.failureReason)
                                CoordStore.appendLog(context, "助手执行停止：${parsed.failureReason}")
                            } else {
                                showResult(
                                    "计划：" + parsed.planSteps.mapIndexed { i, step ->
                                        "${i + 1}${step.describe()}"
                                    }.joinToString(" ")
                                )
                                requireService("多步计划")?.executeCommandPlan(parsed.planSteps)
                            }
                        }
                        else -> {
                            showResult(parsed.failureReason.ifBlank { "指令未识别" })
                            CoordStore.appendLog(context, "助手执行停止：${parsed.failureReason}")
                        }
                    }
                }
            }
        }
        Spacer(Modifier.height(8.dp))

        // ---------- 解析预览 ----------
        Card(
            colors = CardDefaults.cardColors(containerColor = AssistantSurface),
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(12.dp)) {
                Text("本地理解引擎解析", color = AssistantText, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                Text(parsed.summary(), color = AssistantSubText, fontSize = 12.sp)
                if (parsed.type == AssistantIntentType.MESSAGE) {
                    Text("消息不会直接发送：核对下方确认卡后点确认发送。", color = AssistantSubText, fontSize = 12.sp)
                }
                if (parsed.type == AssistantIntentType.COMMENT) {
                    Text("评论不会直接发送：核对下方确认卡后点确认发送，单服务语义识别按钮后执行。", color = AssistantSubText, fontSize = 12.sp)
                }
            }
        }
        Spacer(Modifier.height(10.dp))

        // ---------- 消息确认卡（本页指令） ----------
        if (parsed.type == AssistantIntentType.MESSAGE &&
            !parsed.recipient.isNullOrBlank() && !parsed.message.isNullOrBlank()
        ) {
            val effectivePlatform = confirmPlatform ?: parsed.platformLabel
            Card(
                colors = CardDefaults.cardColors(containerColor = AssistantSurface),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Text("发送确认", color = AssistantText, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                    Text("平台：${effectivePlatform ?: "未选择，请选QQ、微信或Telegram"}", color = AssistantSubText, fontSize = 13.sp)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        AssistantAction("用QQ") { confirmPlatform = "QQ" }
                        AssistantAction("用微信") { confirmPlatform = "微信/视频号" }
                        AssistantAction("用Telegram") { confirmPlatform = "Telegram" }
                    }
                    Text("发送人（按输入原文）：${parsed.recipient}", color = AssistantSubText, fontSize = 13.sp)
                    Text("消息内容（按输入原文）：${parsed.message}", color = AssistantSubText, fontSize = 13.sp)
                    Text("一次只发一个人，不批量发送。点确认发送后才执行。", color = AssistantSubText, fontSize = 12.sp)
                    Spacer(Modifier.height(6.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        AssistantAction("确认发送") {
                            val platform = effectivePlatform
                            if (platform.isNullOrBlank()) {
                                showResult("发送停止：未选择平台；下一步：先点用QQ、用微信或用Telegram，再点确认发送")
                                CoordStore.appendLog(context, "助手消息停止：未选择平台")
                            } else {
                                requireService("发送消息")?.assistantSendMessage(
                                    platform,
                                    parsed.recipient.orEmpty(),
                                    parsed.message.orEmpty()
                                )
                            }
                        }
                        AssistantAction("取消") {
                            confirmPlatform = null
                            showResult("已取消发送：未执行任何发送")
                            CoordStore.appendLog(context, "助手消息已取消：用户取消，未发送")
                        }
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
        }

        // ---------- 评论确认卡（助手 → 响应器 → 自动化） ----------
        if (parsed.type == AssistantIntentType.COMMENT && !parsed.message.isNullOrBlank()) {
            Card(
                colors = CardDefaults.cardColors(containerColor = AssistantSurface),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Text("评论发送确认", color = AssistantText, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                    Text("平台：${parsed.platformLabel.orEmpty()}", color = AssistantSubText, fontSize = 13.sp)
                    if (!parsed.link.isNullOrBlank()) {
                        Text("链接：${parsed.link}", color = AssistantSubText, fontSize = 13.sp)
                    }
                    Text("评论内容（按输入原文）：${parsed.message}", color = AssistantSubText, fontSize = 13.sp)
                    Text(
                        "识别方式：自动化单服务语义识别，无需响应器、无需标点；只开自动化屏幕控制。",
                        color = AssistantSubText, fontSize = 12.sp
                    )
                    Text("一次只发一条评论。点确认发送后，单服务识别评论/输入/发送按钮并验证。", color = AssistantSubText, fontSize = 12.sp)
                    Spacer(Modifier.height(6.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        AssistantAction(if (forceRecapture) "重新识别：开" else "重新识别：关") {
                            forceRecapture = !forceRecapture
                        }
                        AssistantAction("确认发送") {
                            requireService("发送评论")?.assistantSendComment(
                                parsed.platformLabel.orEmpty(),
                                parsed.message.orEmpty(),
                                parsed.link,
                                forceRecapture
                            )
                        }
                        AssistantAction("取消") {
                            showResult("已取消发送：未执行任何发送")
                            CoordStore.appendLog(context, "助手评论已取消：用户取消，未发送")
                        }
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
        }

        // ---------- 外部指令待确认消息 ----------
        if (pending != null) {
            Card(
                colors = CardDefaults.cardColors(containerColor = AssistantSurface),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Text("外部指令待确认消息", color = AssistantText, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                    Text("来源：${pending.source}", color = AssistantSubText, fontSize = 12.sp)
                    Text("平台：${pending.platformLabel.ifBlank { "未选择，请选QQ、微信或Telegram" }}", color = AssistantSubText, fontSize = 13.sp)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        AssistantAction("用QQ") { confirmPlatform = "QQ" }
                        AssistantAction("用微信") { confirmPlatform = "微信/视频号" }
                        AssistantAction("用Telegram") { confirmPlatform = "Telegram" }
                    }
                    Text("发送人（按原文）：${pending.recipient}", color = AssistantSubText, fontSize = 13.sp)
                    Text("消息内容（按原文）：${pending.message}", color = AssistantSubText, fontSize = 13.sp)
                    Spacer(Modifier.height(6.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        AssistantAction("确认发送") {
                            val platform = confirmPlatform ?: pending.platformLabel.takeIf { it.isNotBlank() }
                            if (platform.isNullOrBlank()) {
                                showResult("发送停止：未选择平台；下一步：先点用QQ、用微信或用Telegram，再点确认发送")
                            } else {
                                val service = requireService("发送消息")
                                if (service != null) {
                                    AssistantResultStore.clearPendingMessage(context)
                                    service.assistantSendMessage(platform, pending.recipient, pending.message)
                                }
                            }
                        }
                        AssistantAction("丢弃") {
                            AssistantResultStore.clearPendingMessage(context)
                            showResult("已丢弃外部待确认消息：未发送")
                            CoordStore.appendLog(context, "助手外部消息已丢弃：用户丢弃，未发送")
                        }
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
        }

        // ---------- 结果反馈 ----------
        Text("结果反馈", color = AssistantText, fontSize = 15.sp, fontWeight = FontWeight.Bold)
        Card(
            colors = CardDefaults.cardColors(containerColor = AssistantSurface),
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(12.dp)) {
                Text(
                    resultText.ifBlank { "暂无结果。执行打开、搜索或自检后，结果会反馈到这里。" },
                    color = AssistantSubText,
                    fontSize = 12.sp
                )
            }
        }
        Spacer(Modifier.height(10.dp))

        // ---------- 已安装软件 ----------
        Text("已安装软件（${installedApps.size} 个）", color = AssistantText, fontSize = 15.sp, fontWeight = FontWeight.Bold)
        Text("点软件名，助手会连接自动化打开它并确认前台。", color = AssistantSubText, fontSize = 12.sp)
        OutlinedTextField(
            value = appFilter,
            onValueChange = { appFilter = it },
            label = { Text("筛选软件名") },
            modifier = Modifier.fillMaxWidth()
        )
        val filteredApps = installedApps.filter {
            appFilter.isBlank() || it.label.contains(appFilter, ignoreCase = true) ||
                it.packageName.contains(appFilter, ignoreCase = true)
        }
        filteredApps.take(80).forEach { app ->
            Card(
                colors = CardDefaults.cardColors(containerColor = AssistantSurface),
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 3.dp)
            ) {
                Row(
                    modifier = Modifier.padding(10.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(app.label, color = AssistantText, fontSize = 13.sp)
                        Text(app.packageName, color = AssistantSubText, fontSize = 11.sp)
                    }
                    AssistantAction("打开") {
                        requireService("打开软件")?.assistantOpenPlatform(
                            PlatformRegistry.labelForPackage(app.packageName) ?: app.label,
                            app.packageName,
                            app.label
                        )
                    }
                }
            }
        }
        if (filteredApps.size > 80) {
            Text("只显示前 80 个，用筛选缩小范围。", color = AssistantSubText, fontSize = 12.sp)
        }
        Spacer(Modifier.height(10.dp))

        // ---------- 步骤日志 ----------
        Text("步骤日志", color = AssistantText, fontSize = 15.sp, fontWeight = FontWeight.Bold)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            AssistantAction("复制日志") {
                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("assistant-log", CoordStore.readLog(context)))
                Toast.makeText(context, "日志已复制", Toast.LENGTH_SHORT).show()
            }
            AssistantAction("清空日志") {
                CoordStore.clearLog(context)
                refresh++
            }
        }
        val logText = remember(refresh) { CoordStore.readLog(context) }
        Text(
            if (logText.isBlank()) "暂无日志" else logText.takeLast(4000),
            color = AssistantSubText,
            fontSize = 11.sp
        )
        Spacer(Modifier.height(16.dp))
    }
}

@Composable
private fun AssistantAction(label: String, onClick: () -> Unit) {
    Button(
        onClick = onClick,
        colors = ButtonDefaults.buttonColors(containerColor = AssistantAccentDark, contentColor = Color.White),
        shape = RoundedCornerShape(8.dp)
    ) { Text(label, fontSize = 13.sp) }
}
