package com.automation.work

import android.content.Context
import android.os.Build
import android.provider.Settings

/**
 * 总控监控与诊断引擎。
 *
 * 逐项检查自动化单服务识别、定时任务、日志与模型包，
 * 每项给出 期望 / 实际 / 下一步。v5.7.8 起评论/搜索由
 * AutomationService 自身语义识别，不要求响应器，也不要求标点；
 * 保存点位只作兜底，缺失不算缺项、不阻断执行。
 */
data class DiagSnapshot(
    val automationAccessibilityEnabled: Boolean,
    val automationServiceRunning: Boolean,
    val responderInstalled: Boolean,
    val responderVersion: String = "",
    val responderAccessibilityEnabled: Boolean,
    val douyinCommentPoints: Int = 0,
    val kuaishouCommentPoints: Int = 0,
    val douyinLearnedSummary: String = "",
    val kuaishouLearnedSummary: String = "",
    val scheduledTaskCount: Int = 0,
    val nextScheduledText: String = "",
    val lastFailureLine: String = "",
    val storageWritable: Boolean = true,
    val modelDownloaded: Boolean = false,
    val modelReady: Boolean = false,
    val modelPartialBytes: Long = 0L,
    val modelSelfTestPassed: Boolean = false,
    val modelFailureReason: String = "",
    val modelName: String = "",
    val automationVersion: String = ""
)

data class DiagCheck(
    val name: String,
    val ok: Boolean,
    val expected: String,
    val actual: String,
    val nextStep: String,
    val category: String
)

object MasterDiagnostics {

    /** 独立响应器包名（仅作兜底兼容；v5.7.6 起响应器已内置，不再需要单独安装）。 */
    const val RESPONDER_PACKAGE = "com.response.capture"
    /** 内置捕捉服务类名片段：无障碍已开启列表里形如 com.automation.work/.EmbeddedCaptureService。 */
    const val EMBEDDED_CAPTURE_SERVICE = "EmbeddedCaptureService"

    /** 纯分类：把快照变成逐项检查结果（可单测）。 */
    fun classify(s: DiagSnapshot): List<DiagCheck> {
        val checks = mutableListOf<DiagCheck>()
        checks += DiagCheck(
            name = "自动化无障碍",
            ok = s.automationAccessibilityEnabled && s.automationServiceRunning,
            expected = "无障碍已开启且服务运行中",
            actual = when {
                !s.automationAccessibilityEnabled -> "无障碍未开启"
                !s.automationServiceRunning -> "无障碍已开启但服务未运行"
                else -> "已开启且运行中"
            },
            nextStep = "打开无障碍设置，开启 自动化屏幕控制",
            category = "无障碍未开"
        )
        checks += DiagCheck(
            name = "单服务识别",
            ok = s.automationAccessibilityEnabled && s.automationServiceRunning,
            expected = "自动化屏幕控制自身识别搜索/评论/点赞/收藏/分享/发送",
            actual = if (s.automationAccessibilityEnabled && s.automationServiceRunning) {
                "已启用，无需响应器、无需标点"
            } else {
                "等待自动化屏幕控制开启"
            },
            nextStep = "打开无障碍设置，只开启 自动化屏幕控制",
            category = "无障碍未开"
        )
        checks += pointsCheck("抖音评论识别", s.douyinCommentPoints, s.douyinLearnedSummary)
        checks += pointsCheck("快手评论识别", s.kuaishouCommentPoints, s.kuaishouLearnedSummary)
        checks += DiagCheck(
            name = "平台验证状态",
            ok = true,
            expected = "抖音/快手已真机验证；TikTok/YouTube/X/推特/小红书/B站待真机验证",
            actual = PlatformRegistry.commentPlatformLabels.joinToString("；") { label ->
                "$label=${PlatformRegistry.verificationStatus(label)}"
            } + "；Telegram发消息=待真机验证",
            nextStep = "新平台首次逐个测：先打开第一条，成功后再依次评论；失败点反馈给Muse",
            category = "正常"
        )
        checks += DiagCheck(
            name = "定时任务",
            ok = true,
            expected = "可读取定时任务",
            actual = if (s.scheduledTaskCount == 0) "暂无定时任务"
            else "共 ${s.scheduledTaskCount} 个，下一个：${s.nextScheduledText.ifBlank { "未排期" }}",
            nextStep = "无",
            category = "正常"
        )
        checks += DiagCheck(
            name = "存储",
            ok = s.storageWritable,
            expected = "应用存储可写（日志与点位可保存）",
            actual = if (s.storageWritable) "可写" else "不可写",
            nextStep = "清理手机存储空间后重试",
            category = "存储不可写"
        )
        checks += DiagCheck(
            name = "开源模型",
            ok = s.modelReady,
            expected = "模型包已下载并校验通过（${LocalModelManager.EXPECTED_MODEL}）",
            actual = when {
                s.modelReady && s.modelSelfTestPassed -> "模型包已下载/已就绪/自检通过"
                s.modelReady -> "模型包已下载/已就绪，未自检"
                s.modelPartialBytes > 0L -> "模型包未下载：已下载 ${s.modelPartialBytes} 字节，未完成"
                !s.modelDownloaded && s.modelFailureReason.isBlank() -> "模型包未下载"
                s.modelFailureReason.isNotBlank() -> s.modelFailureReason
                else -> "模型包未就绪：待下载或校验"
            },
            nextStep = if (s.modelReady) {
                "说 模型自检"
            } else {
                "说 模型自检 下载模型包并自检"
            },
            category = when {
                s.modelReady -> "正常"
                !s.modelDownloaded && s.modelFailureReason.isBlank() -> "模型包未下载"
                s.modelFailureReason.contains("模型包未下载") -> "模型包未下载"
                s.modelFailureReason.contains("校验失败") || s.modelFailureReason.contains("校验不一致") -> "模型校验失败"
                s.modelFailureReason.contains("超时") -> "生成超时"
                s.modelFailureReason.isNotBlank() -> "模型运行失败"
                else -> "模型未就绪"
            }
        )
        checks += DiagCheck(
            name = "自动化版本",
            ok = s.automationVersion.isNotBlank(),
            // v5.9.1：不写死版本号，避免自检误报过旧、诱导装旧包。
            expected = "当前安装版本（自检不写死版本号）",
            actual = s.automationVersion.ifBlank { "未知" },
            nextStep = "无；不要用检查更新装旧包，覆盖安装 Muse 发的最新版",
            category = if (s.automationVersion.isBlank()) "版本未知" else "正常"
        )
        return checks
    }

    private fun pointsCheck(name: String, count: Int, learnedSummary: String = ""): DiagCheck = DiagCheck(
        name = name,
        ok = true,
        expected = "单服务语义识别优先，已记录流程和保存点位仅兜底",
        actual = buildString {
            append(learnedSummary.ifBlank { "未记录：评论流程 0/3（成功验证后会自动记录）" })
            if (count > 0) append("；另有 $count 步保存点位兜底")
        },
        nextStep = "无；可在视频页说 识别按钮 先看识别结果",
        category = "正常"
    )

    fun missing(s: DiagSnapshot): List<DiagCheck> = classify(s).filter { !it.ok }

    /** 执行前检查：评论只依赖自动化屏幕控制单服务，响应器/点位不阻断。 */
    fun commentPrecheckMissing(s: DiagSnapshot): List<DiagCheck> =
        classify(s).filter {
            !it.ok && it.name in setOf("自动化无障碍", "单服务识别")
        }

    fun renderStatus(s: DiagSnapshot): String {
        val checks = classify(s)
        val miss = checks.filter { !it.ok }
        return buildString {
            appendLine("当前状态：")
            checks.forEach { c ->
                appendLine("${if (c.ok) "✓" else "✗"} ${c.name}：${c.actual}")
            }
            appendLine("缺什么：${if (miss.isEmpty()) "不缺，可以执行" else miss.joinToString("、") { it.name }}")
            appendLine("运行还缺什么：${if (miss.isEmpty()) "无" else miss.joinToString("；") { "${it.name}（期望=${it.expected}，实际=${it.actual}）" }}")
            appendLine("注意什么：发送一次只发一条，确认后才执行；成功以输入框外出现内容为准")
            append("下一步：${miss.firstOrNull()?.nextStep ?: "直接下指令，例如 打开抖音发送测试内容"}")
        }
    }

    fun renderMissing(s: DiagSnapshot): String {
        val miss = missing(s)
        if (miss.isEmpty()) return "不缺什么：自动化单服务识别已就绪，无需响应器、无需标点，可以直接下指令。"
        return buildString {
            appendLine("缺什么（共 ${miss.size} 项）：")
            miss.forEach { c ->
                appendLine("· ${c.name}：期望=${c.expected}，实际=${c.actual}；下一步：${c.nextStep}")
            }
            append("补齐第一项后再说 检查状态，我重新核对。")
        }
    }

    fun renderWhyFailed(s: DiagSnapshot): String {
        val miss = missing(s)
        return buildString {
            if (s.lastFailureLine.isNotBlank()) {
                appendLine("最近一次失败：${s.lastFailureLine}")
            } else {
                appendLine("最近日志里没有失败记录。")
            }
            if (miss.isNotEmpty()) {
                appendLine("当前缺项（可能就是失败原因）：")
                miss.forEach { c ->
                    appendLine("· ${c.name}（${c.category}）：实际=${c.actual}；下一步：${c.nextStep}")
                }
            }
            append("把上面补齐后重试；还失败就说 反馈给Muse，我生成反馈包。")
        }
    }

    fun buildFeedbackPackage(
        context: Context,
        s: DiagSnapshot,
        userCommand: String
    ): String {
        val checks = classify(s)
        val logTail = CoordStore.readLog(context).lines().filter { it.isNotBlank() }.takeLast(30)
        val queue = runCatching { CommentQueueStore.load(context) }.getOrNull()
        val queueStatus = if (queue == null || queue.items.isEmpty()) {
            "无队列条目"
        } else {
            queue.progressText() + "；" + queue.items.mapIndexed { index, item ->
                "第${index + 1}条 ${item.platform}「${item.content.take(30)}」=${item.status.label}" +
                    if (item.failureReason.isNotBlank()) "（${item.failureReason.take(160)}）" else ""
            }.joinToString("；")
        }
        val time = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.CHINA)
            .format(java.util.Date())
        val header = buildString {
            appendLine("反馈包：发给Muse")
            appendLine("生成时间：$time")
            appendLine("自动化版本：${s.automationVersion}")
            appendLine("识别方式：单服务语义识别（无需响应器、无需标点）")
            appendLine("手机：${Build.MANUFACTURER} ${Build.MODEL}，Android ${Build.VERSION.RELEASE}")
            append("用户指令：${userCommand.ifBlank { "无" }}")
        }
        val checksText = checks.joinToString("\n") { c ->
            "- ${c.name}：${if (c.ok) "正常" else "缺失（${c.category}）"}，" +
                "期望=${c.expected}，实际=${c.actual}，下一步=${c.nextStep}"
        }
        return FeedbackChannelLogic.boundedPackage(
            header = header,
            queueStatus = queueStatus,
            lastFailure = s.lastFailureLine,
            diagnostic = CoordStore.lastRecognitionDiagnostic(context),
            checks = checksText,
            logs = logTail
        )
    }

    fun snapshot(context: Context): DiagSnapshot {
        val enabledServices = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ).orEmpty()
        // v5.7.8 起正常流程只用 AutomationService 单服务识别；
        // responder 字段仅保留兼容，不参与诊断或阻断。
        val version = runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty()
        }.getOrDefault("")
        val log = CoordStore.readLog(context)
        val lastFailure = log.lines().lastOrNull { line ->
            line.contains("失败") || line.contains("未捕捉到") || line.contains("未找到") ||
                line.contains("校验失败") || line.contains("页面未变化") || line.contains("无响应")
        }.orEmpty()
        val tasks = runCatching { ScheduleStore.tasks(context) }.getOrDefault(emptyList())
        val nextTask = tasks.filter { it.triggerAtMillis > System.currentTimeMillis() }
            .minByOrNull { it.triggerAtMillis }
        val model = LocalModelManager.status(context)
        return DiagSnapshot(
            automationAccessibilityEnabled = enabledServices.contains(context.packageName),
            automationServiceRunning = AutomationService.isConnected(),
            responderInstalled = true,
            responderVersion = version,
            responderAccessibilityEnabled = enabledServices.contains(EMBEDDED_CAPTURE_SERVICE),
            douyinLearnedSummary = runCatching {
                LearnedCommentStore.summary(context, "抖音")
            }.getOrDefault(""),
            kuaishouLearnedSummary = runCatching {
                LearnedCommentStore.summary(context, "快手")
            }.getOrDefault(""),
            douyinCommentPoints = runCatching {
                SemanticControlMatcher.resolveSavedCommentSteps(
                    CoordStore.allSavedPointSets(context), "抖音"
                ).steps?.size ?: 0
            }.getOrDefault(0),
            kuaishouCommentPoints = runCatching {
                SemanticControlMatcher.resolveSavedCommentSteps(
                    CoordStore.allSavedPointSets(context), "快手"
                ).steps?.size ?: 0
            }.getOrDefault(0),
            scheduledTaskCount = tasks.size,
            nextScheduledText = nextTask?.let { ScheduleStore.formatTime(it.triggerAtMillis) }.orEmpty(),
            lastFailureLine = lastFailure,
            storageWritable = runCatching { context.filesDir.canWrite() }.getOrDefault(false),
            modelDownloaded = model.downloaded,
            modelReady = model.ready,
            modelPartialBytes = model.partialBytes,
            modelSelfTestPassed = model.selfTestPassed,
            modelFailureReason = model.failureReason,
            modelName = model.fileName,
            automationVersion = version
        )
    }
}
