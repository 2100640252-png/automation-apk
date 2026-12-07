package com.automation.work

import android.content.Context
import android.os.Build
import android.provider.Settings

/**
 * 总控监控与诊断引擎。
 *
 * 逐项检查自动化、响应器、点位、定时任务、日志与模型包，
 * 每项给出 期望 / 实际 / 下一步，失败归因只用确切类别：
 * 未安装、无障碍未开、前台不对、点位缺失、输入未验证、发送未验证、
 * 响应器无响应、版本过旧、模型包未下载、模型校验失败、模型运行失败、生成超时。绝不泛泛报失败。
 */
data class DiagSnapshot(
    val automationAccessibilityEnabled: Boolean,
    val automationServiceRunning: Boolean,
    val responderInstalled: Boolean,
    val responderVersion: String = "",
    val responderAccessibilityEnabled: Boolean,
    val douyinCommentPoints: Int = 0,
    val kuaishouCommentPoints: Int = 0,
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
            name = "响应器安装",
            ok = true,
            expected = "响应器已内置（随自动化一起安装）",
            actual = "已内置（版本 ${s.responderVersion.ifBlank { "未知" }}，随自动化一起安装）",
            nextStep = "无",
            category = "正常"
        )
        checks += DiagCheck(
            name = "响应器无障碍",
            ok = s.responderAccessibilityEnabled,
            expected = "响应器捕捉服务（内置）已开启",
            actual = if (s.responderAccessibilityEnabled) "已开启" else "响应器无障碍未开启",
            nextStep = "打开无障碍设置，开启 响应器捕捉服务（内置），或说 启动响应器",
            category = "无障碍未开"
        )
        checks += pointsCheck("抖音评论点位", s.douyinCommentPoints)
        checks += pointsCheck("快手评论点位", s.kuaishouCommentPoints)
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
            expected = "总控助手 v5.7.6",
            actual = s.automationVersion.ifBlank { "未知" },
            nextStep = "覆盖安装最新版 automation-v5.7.6.apk",
            category = "版本过旧"
        )
        return checks
    }

    private fun pointsCheck(name: String, count: Int): DiagCheck = DiagCheck(
        name = name,
        ok = count >= 3,
        expected = "已记住评论点/输入点/发送点共3步",
        actual = when {
            count <= 0 -> "无点位（未捕捉过）"
            count < 3 -> "点位不全（只有 $count 步）"
            else -> "已记住 $count 步，可回放"
        },
        nextStep = "先发一条评论让响应器捕捉并记住，或说 重新捕捉",
        category = "点位缺失"
    )

    fun missing(s: DiagSnapshot): List<DiagCheck> = classify(s).filter { !it.ok }

    /** 执行前检查：评论流程需要的硬性前提，缺一项就报缺项，不盲目执行。 */
    fun commentPrecheckMissing(s: DiagSnapshot): List<DiagCheck> =
        classify(s).filter {
            !it.ok && it.name in setOf("自动化无障碍", "响应器安装", "响应器无障碍")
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
        if (miss.isEmpty()) return "不缺什么：自动化、响应器、点位都齐了，可以直接下指令。"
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
        return buildString {
            appendLine("反馈包：发给Muse")
            appendLine("自动化版本：${s.automationVersion}")
            appendLine("响应器版本：内置 ${s.responderVersion.ifBlank { "未知" }}")
            appendLine("手机：${Build.MANUFACTURER} ${Build.MODEL}，Android ${Build.VERSION.RELEASE}")
            appendLine("用户指令：${userCommand.ifBlank { "无" }}")
            appendLine("检查结果：")
            checks.forEach { c ->
                appendLine("- ${c.name}：${if (c.ok) "正常" else "缺失（${c.category}）"}，期望=${c.expected}，实际=${c.actual}，下一步=${c.nextStep}")
            }
            appendLine("最近失败：${s.lastFailureLine.ifBlank { "无" }}")
            appendLine("最近日志（30行）：")
            logTail.forEach { appendLine(it) }
        }
    }

    fun snapshot(context: Context): DiagSnapshot {
        val enabledServices = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ).orEmpty()
        // v5.7.6 起响应器已内置：安装恒为真，版本即自动化版本；
        // 只检查内置捕捉服务是否在无障碍已开启列表里。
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
            douyinCommentPoints = runCatching {
                CoordStore.loadSteps(context, CoordCategory.COMMENT, "抖音").size
            }.getOrDefault(0),
            kuaishouCommentPoints = runCatching {
                CoordStore.loadSteps(context, CoordCategory.COMMENT, "快手").size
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
