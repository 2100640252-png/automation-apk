package com.automation.work

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.app.KeyguardManager
import android.content.Intent
import android.os.PowerManager
import android.graphics.Color
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

/**
 * 坐标执行引擎（v5）。
 *
 * 只做三件事：
 * 1. 标记记录：你真实点击时，记下点击位置，按顺序存成点位；不识别控件、不弹命名窗。
 * 2. 手势执行：按点位坐标向系统发送模拟触摸/滑动/长按/输入文字事件，和手指点屏幕一样。
 * 3. 失败停步：哪一步失败停在哪一步，日志写明期望平台、实际前台和失败原因。
 */
class AutomationService : AccessibilityService() {

    companion object {
        @Volatile var instance: AutomationService? = null
            private set

        @Volatile var statusLine: String = "无障碍未连接"
            private set

        @Volatile var recordingCategory: CoordCategory? = null
            private set

        @Volatile var executing: Boolean = false
            private set

        var onStateChanged: (() -> Unit)? = null

        fun isConnected(): Boolean = instance != null

        private fun notifyState() {
            onStateChanged?.invoke()
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var windowManager: WindowManager

    private var chipView: View? = null
    private var chipParams: WindowManager.LayoutParams? = null
    private var panelView: View? = null
    private var panelParams: WindowManager.LayoutParams? = null
    private var panelStatus: TextView? = null
    private var recordButton: Button? = null
    private var categoryButton: Button? = null
    private var platformButton: Button? = null

    private var markerView: View? = null
    private var markerParams: WindowManager.LayoutParams? = null
    private var placementStage = 0 // 0 无，1 放滑动起点，2 放滑动终点
    private var swipeStartX = 0.5f
    private var swipeStartY = 0.5f

    private var feedbackView: View? = null
    private var captureView: View? = null
    private var captureParams: WindowManager.LayoutParams? = null
    private val capturePoints = mutableListOf<Pair<Float, Float>>()
    private var captureDownTime = 0L
    private var captureReplaying = false

    private fun displaySize(): Pair<Int, Int> {
        return if (android.os.Build.VERSION.SDK_INT >= 30) {
            val bounds = windowManager.maximumWindowMetrics.bounds
            bounds.width() to bounds.height()
        } else {
            @Suppress("DEPRECATION")
            val metrics = android.util.DisplayMetrics()
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealMetrics(metrics)
            metrics.widthPixels to metrics.heightPixels
        }
    }

    private var currentCategory: CoordCategory = CoordCategory.COMMENT
    private var currentPlatform: String = "抖音"
    private var recordingPlatform: String? = null
    private var recordingScheduleTaskId: Long? = null
    private var executionScheduleTaskId: Long? = null
    private var executionTextOverride: String? = null
    private var executionLinkOverride: String? = null
    private var executionAttachmentUri: String = ""
    private var executionAttachmentMime: String = ""
    private var executionAttachmentName: String = ""
    private var executionPlatform: String = ""
    private var executionExpectedPackage: String = ""
    private var lastForegroundPackage: String = ""
    private var executionCancelled = false
    private var scheduleMonitorRunning = false
    private var lastScheduleWarningAt = 0L
    private var scheduleControlMissCount = 0

    private fun currentForegroundPackage(): String {
        val rootPkg = runCatching { rootInActiveWindow?.packageName?.toString() }.getOrNull().orEmpty()
        return if (rootPkg.isNotBlank()) rootPkg else lastForegroundPackage
    }

    private fun platformFromForeground(): String? =
        PlatformRegistry.labelForPackage(currentForegroundPackage())

    private fun resolvePlatform(category: CoordCategory, requested: String?): String {
        val clean = requested?.trim().orEmpty()
        return if (clean.isNotBlank()) {
            CoordStore.canonicalPlatform(clean)
        } else {
            platformFromForeground() ?: CoordStore.platform(this, category)
        }
    }

    private fun nextRecordedName(category: CoordCategory, platform: String): String =
        recordingScheduleTaskId?.let { CoordStore.nextScheduleDefaultName(this, it) }
            ?: CoordStore.nextDefaultName(this, category, platform)

    private fun addRecordedStep(category: CoordCategory, platform: String, step: CoordStep): List<CoordStep> =
        recordingScheduleTaskId?.let { CoordStore.addScheduleStep(this, it, step) }
            ?: CoordStore.addStep(this, category, step, platform)

    private fun recordedStepCount(category: CoordCategory, platform: String): Int =
        recordingScheduleTaskId?.let { CoordStore.loadScheduleSteps(this, it).size }
            ?: CoordStore.loadSteps(this, category, platform).size

    private fun finishScheduledExecution(success: Boolean, reason: String) {
        val taskId = executionScheduleTaskId ?: return
        ScheduleStore.updateStatus(
            this,
            taskId,
            if (success) "已执行" else "执行失败",
            reason,
            enabled = false
        )
        if (!success) ScheduleManager.vibrateWarning(this, "预定任务执行失败：$reason")
        executionScheduleTaskId = null
        executionTextOverride = null
        executionLinkOverride = null
        executionAttachmentUri = ""
        executionAttachmentMime = ""
        executionAttachmentName = ""
    }

    private fun isTransientForegroundPackage(pkg: String): Boolean {
        val lower = pkg.lowercase()
        return pkg == "com.android.systemui" ||
            lower.contains("inputmethod") ||
            lower.contains("keyboard") ||
            lower.contains("sogou") ||
            lower.contains("baidu.input")
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        statusLine = "无障碍已连接，悬浮窗就绪"
        CoordStore.appendLog(this, "无障碍已连接：坐标引擎就绪")
        ScheduleManager.scheduleAll(this)
        startScheduleMonitor()
        showChip()
        notifyState()
    }

    override fun onUnbind(intent: Intent?): Boolean {
        val now = System.currentTimeMillis()
        val futureTasks = ScheduleStore.tasks(this).filter { it.enabled && it.triggerAtMillis > now }
        if (futureTasks.isNotEmpty()) {
            ScheduleManager.vibrateWarning(this, "倒计时期间无障碍已关闭，无法控制手机")
            futureTasks.forEach {
                ScheduleStore.updateStatus(this, it.id, "预警：无障碍已关闭", "倒计时期间无障碍已关闭，无法控制手机")
            }
        }
        scheduleMonitorRunning = false
        removeAllOverlays()
        instance = null
        statusLine = "无障碍未连接"
        notifyState()
        return super.onUnbind(intent)
    }

    override fun onInterrupt() {}

    private fun startScheduleMonitor() {
        if (scheduleMonitorRunning) return
        scheduleMonitorRunning = true
        CoordStore.appendLog(this, "预定任务监测已移到无障碍服务：系统闹钟触发，服务每秒兜底检查到点任务")
        mainHandler.postDelayed({ runScheduleMonitor() }, 1000L)
    }

    private fun runScheduleMonitor() {
        if (!scheduleMonitorRunning) return
        val now = System.currentTimeMillis()
        val tasks = ScheduleStore.tasks(this).filter { it.enabled }
        val dueTasks = tasks.filter {
            it.triggerAtMillis <= now &&
                !it.status.startsWith("到点执行中") &&
                !it.status.startsWith("已执行") &&
                !it.status.startsWith("执行失败")
        }.sortedBy { it.triggerAtMillis }
        if (dueTasks.isNotEmpty()) {
            if (!executing) {
                val due = dueTasks.first()
                CoordStore.appendLog(this, "服务兜底触发预定任务：${due.name} ${ScheduleStore.formatTime(due.triggerAtMillis)}")
                executeScheduledTask(due)
            } else {
                dueTasks.forEach {
                    if (!it.status.startsWith("等待执行")) {
                        ScheduleStore.updateStatus(this, it.id, "等待执行", "已有任务执行中，排队等待")
                    }
                }
            }
        }
        val futureTasks = tasks.filter { it.triggerAtMillis > now }
        if (futureTasks.isNotEmpty()) {
            val power = getSystemService(Context.POWER_SERVICE) as PowerManager
            val keyguard = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
            val controlReady = power.isInteractive && !keyguard.isKeyguardLocked && currentForegroundPackage().isNotBlank()
            if (!controlReady) {
                scheduleControlMissCount++
            } else {
                scheduleControlMissCount = 0
            }
            val warning = if (scheduleControlMissCount >= 10) {
                "倒计时期间无法控制手机：屏幕未亮、已锁屏或前台未知"
            } else {
                ""
            }
            if (warning.isNotBlank() && now - lastScheduleWarningAt >= 20000L) {
                lastScheduleWarningAt = now
                ScheduleManager.vibrateWarning(this, warning)
                futureTasks.forEach {
                    ScheduleStore.updateStatus(this, it.id, "预警：$warning", warning)
                }
            }
        } else {
            scheduleControlMissCount = 0
        }
        mainHandler.postDelayed({ runScheduleMonitor() }, 1000L)
    }

    // ---------------- 标记记录 ----------------
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val pkg = event.packageName?.toString() ?: ""
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && pkg.isNotBlank()) {
            lastForegroundPackage = pkg
        }
        val category = recordingCategory ?: return
        if (captureView != null || captureReplaying) return
        if (pkg == packageName) return
        val isClick = event.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED
        val isLong = event.eventType == AccessibilityEvent.TYPE_VIEW_LONG_CLICKED
        if (!isClick && !isLong) return
        val source = event.source ?: return
        val rect = Rect()
        source.getBoundsInScreen(rect)
        if (rect.width() <= 0 || rect.height() <= 0) return
        val (dispW, dispH) = displaySize()
        val xFrac = (rect.centerX().toFloat() / dispW).coerceIn(0f, 1f)
        val yFrac = (rect.centerY().toFloat() / dispH).coerceIn(0f, 1f)
        val step = CoordStep(
            id = CoordStore.newId(),
            name = nextRecordedName(category, recordingPlatform ?: currentPlatform),
            action = if (isLong) StepAction.LONG_PRESS else StepAction.TAP,
            xFrac = xFrac,
            yFrac = yFrac,
            durationMs = if (isLong) 650L else 60L
        )
        val steps = addRecordedStep(category, recordingPlatform ?: currentPlatform, step)
        statusLine = "标记中：${category.label} 已记 ${steps.size} 个点"
        CoordStore.appendLog(this, "标记记录：${category.label} ${step.describe()}")
        showFeedbackDot(xFrac, yFrac, steps.size.toString())
        updatePanelStatus()
        notifyState()
    }

    fun startRecording(category: CoordCategory, platformLabel: String? = null) {
        startRecordingInternal(category, platformLabel, null)
    }

    fun startRecordingForSchedule(taskId: Long, category: CoordCategory, platformLabel: String? = null) {
        startRecordingInternal(category, platformLabel, taskId)
    }

    private fun startRecordingInternal(category: CoordCategory, platformLabel: String?, scheduleTaskId: Long?) {
        val platform = resolvePlatform(category, platformLabel)
        currentCategory = category
        currentPlatform = platform
        recordingCategory = category
        recordingPlatform = platform
        recordingScheduleTaskId = scheduleTaskId
        CoordStore.setPlatform(this, category, platform)
        statusLine = "全屏标点监控中：${CoordStore.scopeLabel(category, platform)}，记录后立即派发触摸到平台"
        CoordStore.appendLog(this, "开始标点：${CoordStore.scopeLabel(category, platform)} 全屏监控已开，记录点击/滑动/长按后撤下记录层并派发触摸到平台${if (scheduleTaskId != null) "（预定任务配置）" else ""}")
        showCaptureOverlay()
        updatePanelStatus()
        notifyState()
    }

    fun stopRecording() {
        val category = recordingCategory ?: return
        val platform = recordingPlatform ?: currentPlatform
        val count = recordedStepCount(category, platform)
        recordingCategory = null
        recordingPlatform = null
        recordingScheduleTaskId = null
        removeCaptureOverlay()
        statusLine = "标记完成：${CoordStore.scopeLabel(category, platform)} 共 $count 个点，可回软件命名（可不命名）"
        CoordStore.appendLog(this, "标记完成：${CoordStore.scopeLabel(category, platform)} 共 $count 个点")
        Toast.makeText(this, "标记完成：${CoordStore.scopeLabel(category, platform)} $count 个点", Toast.LENGTH_SHORT).show()
        updatePanelStatus()
        notifyState()
    }

    // ---------------- 手势执行 ----------------
    fun executeCategory(category: CoordCategory, platformLabel: String? = null) {
        if (executing) {
            CoordStore.appendLog(this, "执行被拒绝：已有执行进行中")
            return
        }
        val platform = resolvePlatform(category, platformLabel)
        currentCategory = category
        currentPlatform = platform
        executionPlatform = platform
        CoordStore.setPlatform(this, category, platform)
        val folder = CoordStore.selectedFolder(this, category, platform)
        val steps = CoordStore.loadSteps(this, category, platform)
        if (steps.isEmpty()) {
            failStart(category, platform, "点位为空", "先在${CoordStore.scopeLabel(category, platform)}开始标点")
            return
        }
        val expectedPackage = PlatformRegistry.packageFor(platform)
        if (expectedPackage.isBlank() || !PlatformRegistry.isSupported(platform)) {
            failStart(
                category,
                platform,
                PlatformRegistry.unsupportedReason(platform).ifBlank { "平台未内置：$platform" },
                "换一个已内置平台后重试"
            )
            return
        }
        executing = true
        executionCancelled = false
        executionExpectedPackage = expectedPackage
        statusLine = "执行准备：打开${CoordStore.scopeLabel(category, platform)}"
        CoordStore.appendLog(
            this,
            "开始执行：${CoordStore.scopeLabel(category, platform)}/${folder.name} 共 ${steps.size} 步，循环 ${folder.repeatCount} 次；先打开目标并确认前台，再派发点位"
        )
        hidePanel()
        updatePanelStatus()
        notifyState()
        openTargetThenRun(category, platform, folder, steps)
    }

    fun executeScheduledTask(task: ScheduledTask) {
        if (executing) {
            ScheduleStore.updateStatus(this, task.id, "等待执行", "已有任务执行中，排队等待", enabled = true)
            CoordStore.appendLog(this, "预定任务排队等待：${task.name}，已有任务执行中")
            return
        }
        val platform = CoordStore.canonicalPlatform(task.platform)
        val steps = CoordStore.loadScheduleSteps(this, task.id)
        if (steps.isEmpty()) {
            ScheduleStore.updateStatus(this, task.id, "执行失败", "预定任务点位为空，先配置标点或复制脚本夹", enabled = false)
            ScheduleManager.vibrateWarning(this, "预定任务执行失败：点位为空")
            return
        }
        val expectedPackage = PlatformRegistry.packageFor(platform)
        if (expectedPackage.isBlank() || !PlatformRegistry.isSupported(platform)) {
            ScheduleStore.updateStatus(this, task.id, "执行失败", PlatformRegistry.unsupportedReason(platform).ifBlank { "平台未内置：$platform" }, enabled = false)
            ScheduleManager.vibrateWarning(this, "预定任务执行失败：平台未内置")
            return
        }
        currentCategory = task.category
        currentPlatform = platform
        executionPlatform = platform
        executionScheduleTaskId = task.id
        executionTextOverride = task.text
        executionLinkOverride = task.link
        executionAttachmentUri = task.attachmentUri
        executionAttachmentMime = task.attachmentMime
        executionAttachmentName = task.attachmentName
        executing = true
        executionCancelled = false
        executionExpectedPackage = expectedPackage
        ScheduleStore.updateStatus(this, task.id, "到点执行中", "预定时间 ${ScheduleStore.formatTime(task.triggerAtMillis)}")
        statusLine = "预定任务执行：${task.name}"
        CoordStore.appendLog(this, "预定任务到点执行：${task.name} ${CoordStore.scopeLabel(task.category, platform)} 共 ${steps.size} 步，附件=${task.attachmentName.ifBlank { "无" }}")
        hidePanel()
        updatePanelStatus()
        notifyState()
        openTargetThenRun(task.category, platform, ScriptFolder(task.id, task.name, task.repeatCount), steps)
    }

    private fun failStart(category: CoordCategory, platform: String, reason: String, nextStep: String) {
        executing = false
        finishScheduledExecution(false, reason)
        statusLine = "执行停止：$reason"
        CoordStore.appendLog(
            this,
            "执行失败：${CoordStore.scopeLabel(category, platform)}；原因=$reason；期望包名=${PlatformRegistry.packageFor(platform)}，实际前台=${currentForegroundPackage().ifBlank { "未知" }}；下一步：$nextStep"
        )
        Toast.makeText(this, "执行停止：$reason", Toast.LENGTH_LONG).show()
        updatePanelStatus()
        notifyState()
    }

    private fun launchPlatformForExecution(platform: String): LinkResolver.OpenResult {
        val pkg = PlatformRegistry.packageFor(platform)
        if (pkg.isBlank()) {
            return LinkResolver.OpenResult(false, platform, null, "打开平台", "平台未内置：$platform")
        }
        val intent = packageManager.getLaunchIntentForPackage(pkg)
            ?: return LinkResolver.OpenResult(false, platform, pkg, "打开平台", "$platform 未安装（$pkg）")
        return runCatching {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(intent)
            LinkResolver.OpenResult(true, platform, pkg, "打开平台", "")
        }.getOrElse {
            LinkResolver.OpenResult(false, platform, pkg, "打开平台", "打开平台失败：${it.javaClass.simpleName} ${it.message}")
        }
    }

    private fun openAttachmentForExecution(platform: String): LinkResolver.OpenResult {
        val pkg = PlatformRegistry.packageFor(platform)
        val uri = runCatching { Uri.parse(executionAttachmentUri) }.getOrNull()
            ?: return LinkResolver.OpenResult(false, platform, pkg, "打开附件", "附件地址无效")
        if (pkg.isBlank()) return LinkResolver.OpenResult(false, platform, null, "打开附件", "平台未内置：$platform")
        return runCatching {
            grantUriPermission(pkg, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = executionAttachmentMime.ifBlank { "*/*" }
                putExtra(Intent.EXTRA_STREAM, uri)
                val text = executionTextOverride.orEmpty()
                if (text.isNotBlank()) putExtra(Intent.EXTRA_TEXT, text)
                setPackage(pkg)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val resolved = intent.resolveActivity(packageManager)
                ?: return LinkResolver.OpenResult(false, platform, pkg, "打开附件", "$platform 不接这个文件分享，附件=${executionAttachmentName.ifBlank { uri.toString() }}")
            startActivity(intent)
            CoordStore.appendLog(this, "预定任务附件已打开：$platform 接管=${resolved.flattenToString()} 附件=${executionAttachmentName.ifBlank { uri.toString() }}，软件不设文件大小上限")
            LinkResolver.OpenResult(true, platform, pkg, "打开附件", "")
        }.getOrElse {
            LinkResolver.OpenResult(false, platform, pkg, "打开附件", "打开附件失败：${it.javaClass.simpleName} ${it.message}")
        }
    }

    private fun copyCommentToClipboardBeforeOpen(category: CoordCategory, platform: String) {
        if (category != CoordCategory.COMMENT) return
        val text = executionTextOverride ?: CoordStore.text(this, category, platform)
        if (text.isBlank()) {
            CoordStore.appendLog(this, "评论内容为空，打开平台前未复制到剪贴板")
            return
        }
        runCatching {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("comment", text))
        }.onSuccess {
            CoordStore.appendLog(this, "评论内容已复制到剪贴板（打开平台前）")
        }.onFailure {
            CoordStore.appendLog(this, "评论内容复制到剪贴板失败：${it.javaClass.simpleName} ${it.message}")
        }
    }

    private fun openTargetThenRun(
        category: CoordCategory,
        platform: String,
        folder: ScriptFolder,
        steps: List<CoordStep>
    ) {
        copyCommentToClipboardBeforeOpen(category, platform)
        val platformOnly = platform == "QQ" || platform == "微信/视频号"
        val link = if (platformOnly) {
            ""
        } else {
            executionLinkOverride ?: if (category == CoordCategory.PUBLISH) {
                ""
            } else {
                CoordStore.currentLink(this, category, platform).orEmpty()
            }
        }
        if (platformOnly) {
            CoordStore.appendLog(this, "QQ/微信执行：只打开平台，跳过链接和附件打开，直接执行配置点位")
        }
        statusLine = if (platformOnly) "执行准备：只打开$platform" else if (link.isBlank()) "执行准备：打开$platform" else "执行准备：打开当前链接"
        updatePanelStatus()
        notifyState()
        Thread {
            val result = if (platformOnly) {
                launchPlatformForExecution(platform)
            } else if (executionAttachmentUri.isNotBlank()) {
                openAttachmentForExecution(platform)
            } else if (link.isBlank()) {
                launchPlatformForExecution(platform)
            } else {
                LinkResolver.openVideoLinkDetailed(this, link)
            }
            mainHandler.post {
                if (executionCancelled) return@post
                if (!result.success) {
                    failStart(category, platform, "打开目标失败：${result.reason}", "检查链接、平台安装和登录状态后重试")
                    return@post
                }
                val resultPlatform = result.platform.takeIf { it.isNotBlank() }
                    ?.let { CoordStore.canonicalPlatform(it) }
                if (resultPlatform != null && resultPlatform != platform) {
                    failStart(
                        category,
                        platform,
                        "链接平台不一致：链接属于$resultPlatform，当前脚本夹属于$platform",
                        "切到$resultPlatform 的脚本夹或换${platform}链接后重试"
                    )
                    return@post
                }
                CoordStore.appendLog(
                    this,
                    "执行目标已打开：${CoordStore.scopeLabel(category, platform)} 方式=${result.method} 包名=${result.packageName ?: executionExpectedPackage}"
                )
                waitForForegroundThenRun(category, platform, folder, steps, 0)
            }
        }.start()
    }

    private fun waitForForegroundThenRun(
        category: CoordCategory,
        platform: String,
        folder: ScriptFolder,
        steps: List<CoordStep>,
        attempt: Int
    ) {
        if (executionCancelled) return
        val actual = currentForegroundPackage()
        if (actual == executionExpectedPackage) {
            CoordStore.appendLog(this, "执行前台已确认：期望=$executionExpectedPackage，实际=$actual")
            runStep(category, platform, steps, 0, 1, folder.repeatCount)
            return
        }
        if (attempt >= 40) {
            failStart(
                category,
                platform,
                "等待目标前台超时：期望=$executionExpectedPackage，实际=${actual.ifBlank { "未知" }}",
                "确认$platform 已打开到目标页面后重新执行"
            )
            return
        }
        statusLine = "执行准备：等待$platform 打开（实际前台=${actual.ifBlank { "未知" }}）"
        updatePanelStatus()
        notifyState()
        mainHandler.postDelayed({ waitForForegroundThenRun(category, platform, folder, steps, attempt + 1) }, 300L)
    }

    fun stopExecution() {
        executionCancelled = true
        executing = false
        finishScheduledExecution(false, "执行被手动停止")
        statusLine = "执行已停止"
        CoordStore.appendLog(this, "执行被手动停止")
        updatePanelStatus()
        notifyState()
    }

    private fun verifyStepForeground(
        category: CoordCategory,
        platform: String,
        index: Int,
        step: CoordStep
    ): Boolean {
        val actual = currentForegroundPackage()
        if (actual == packageName) {
            failExecution(category, platform, index, step, "已回到本软件，目标页面不在前台")
            return false
        }
        val actualPlatform = PlatformRegistry.labelForPackage(actual)
        if (actualPlatform != null && actualPlatform != platform) {
            failExecution(category, platform, index, step, "当前前台平台不一致：期望$platform，实际$actualPlatform（$actual）")
            return false
        }
        if (actual.isNotBlank() && actual != executionExpectedPackage && !isTransientForegroundPackage(actual)) {
            failExecution(category, platform, index, step, "目标页面不在前台：期望=$executionExpectedPackage，实际=$actual")
            return false
        }
        return true
    }

    private fun runStep(
        category: CoordCategory,
        platform: String,
        steps: List<CoordStep>,
        index: Int,
        cycle: Int = 1,
        repeat: Int = 1
    ) {
        if (executionCancelled) return
        if (index >= steps.size) {
            if (cycle < repeat) {
                CoordStore.appendLog(this, "第${cycle}轮完成，继续第${cycle + 1}/$repeat 轮")
                statusLine = "执行中：第${cycle + 1}/$repeat 轮"
                updatePanelStatus()
                mainHandler.postDelayed({ runStep(category, platform, steps, 0, cycle + 1, repeat) }, 600L)
                return
            }
            executing = false
            finishScheduledExecution(true, "执行完成：${steps.size} 步 × $repeat 轮全部派发")
            statusLine = "执行完成：${CoordStore.scopeLabel(category, platform)} ${steps.size} 步 × $repeat 轮全部派发"
            CoordStore.appendLog(this, "执行完成：${CoordStore.scopeLabel(category, platform)} ${steps.size} 步 × $repeat 轮全部派发完成")
            Toast.makeText(this, "执行完成：${CoordStore.scopeLabel(category, platform)}", Toast.LENGTH_SHORT).show()
            updatePanelStatus()
            notifyState()
            return
        }
        val step = steps[index]
        if (!verifyStepForeground(category, platform, index, step)) return
        statusLine = "执行中：第${index + 1}/${steps.size}步 ${step.name}"
        updatePanelStatus()
        notifyState()
        when (step.action) {
            StepAction.WAIT -> {
                mainHandler.postDelayed({ runStep(category, platform, steps, index + 1, cycle, repeat) }, step.durationMs.coerceAtLeast(100L))
            }
            StepAction.INPUT -> runInputStep(category, platform, steps, index, step, cycle, repeat)
            else -> dispatchStepGesture(category, platform, steps, index, step, cycle, repeat)
        }
    }

    private fun dispatchStepGesture(
        category: CoordCategory,
        platform: String,
        steps: List<CoordStep>,
        index: Int,
        step: CoordStep,
        cycle: Int = 1,
        repeat: Int = 1
    ) {
        val (dispW, dispH) = displaySize()
        val x = step.xFrac * dispW
        val y = step.yFrac * dispH
        val path = Path().apply { moveTo(x, y) }
        val duration = when (step.action) {
            StepAction.SWIPE -> {
                if (step.path.size >= 2) {
                    step.path.drop(1).forEach { path.lineTo(it.first * dispW, it.second * dispH) }
                } else {
                    path.lineTo(step.x2Frac * dispW, step.y2Frac * dispH)
                }
                step.durationMs.coerceIn(150L, 1200L)
            }
            StepAction.LONG_PRESS -> {
                path.lineTo(x + 1f, y + 1f)
                650L
            }
            else -> {
                path.lineTo(x + 1f, y + 1f)
                90L
            }
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, duration))
            .build()
        setOverlaysTouchable(false)
        val dispatched = dispatchGesture(
            gesture,
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    setOverlaysTouchable(true)
                    CoordStore.appendLog(this@AutomationService, "第${index + 1}步已派发：${step.describe()}")
                    mainHandler.postDelayed(
                        { runStep(category, platform, steps, index + 1, cycle, repeat) },
                        step.delayAfterMs.coerceAtLeast(100L)
                    )
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    setOverlaysTouchable(true)
                    failExecution(category, platform, index, step, "系统取消了手势派发")
                }
            },
            mainHandler
        )
        if (!dispatched) {
            setOverlaysTouchable(true)
            failExecution(category, platform, index, step, "手势派发被系统拒绝（dispatchGesture 返回 false）")
        }
    }

    private fun runInputStep(
        category: CoordCategory,
        platform: String,
        steps: List<CoordStep>,
        index: Int,
        step: CoordStep,
        cycle: Int = 1,
        repeat: Int = 1,
        attempt: Int = 0
    ) {
        if (executionCancelled) return
        val text = executionTextOverride ?: CoordStore.text(this, category, platform)
        if (text.isBlank()) {
            failExecution(category, platform, index, step, "本分类文字为空，先在软件里填写${category.textLabel}")
            return
        }
        val focused = rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (focused == null || !focused.isEditable) {
            if (attempt < 8) {
                statusLine = "执行中：第${index + 1}步等待输入框焦点"
                updatePanelStatus()
                mainHandler.postDelayed(
                    { runInputStep(category, platform, steps, index, step, cycle, repeat, attempt + 1) },
                    250L
                )
            } else {
                failExecution(category, platform, index, step, "当前没有可输入的焦点框，请先点输入框再执行")
            }
            return
        }
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        val ok = focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        if (ok) {
            CoordStore.appendLog(this, "第${index + 1}步已输入文字：${step.name}")
            mainHandler.postDelayed({ runStep(category, platform, steps, index + 1, cycle, repeat) }, step.delayAfterMs.coerceAtLeast(100L))
        } else {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("automation", text))
            val pasted = focused.performAction(AccessibilityNodeInfo.ACTION_PASTE)
            if (pasted) {
                CoordStore.appendLog(this, "第${index + 1}步已粘贴文字：${step.name}")
                mainHandler.postDelayed({ runStep(category, platform, steps, index + 1, cycle, repeat) }, step.delayAfterMs.coerceAtLeast(100L))
            } else {
                failExecution(category, platform, index, step, "文字写入和粘贴都失败")
            }
        }
    }

    private fun failExecution(
        category: CoordCategory,
        platform: String,
        index: Int,
        step: CoordStep,
        reason: String
    ) {
        executing = false
        finishScheduledExecution(false, "第${index + 1}步失败：$reason")
        val expectedPackage = PlatformRegistry.packageFor(platform)
        statusLine = "执行停止：第${index + 1}步失败"
        CoordStore.appendLog(
            this,
            "执行失败：${CoordStore.scopeLabel(category, platform)} 第${index + 1}步 ${step.describe()}；原因=$reason；期望平台=$platform（$expectedPackage），实际前台=${currentForegroundPackage().ifBlank { "未知" }}；下一步：处理后重新执行"
        )
        Toast.makeText(this, "第${index + 1}步失败：$reason", Toast.LENGTH_LONG).show()
        updatePanelStatus()
        notifyState()
    }

    fun runTouchSelfTestAt(xPx: Int, yPx: Int) {
        val path = Path().apply {
            moveTo(xPx.toFloat(), yPx.toFloat())
            lineTo(xPx + 1f, yPx + 1f)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, 90L))
            .build()
        setOverlaysTouchable(false)
        val dispatched = dispatchGesture(
            gesture,
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    setOverlaysTouchable(true)
                    statusLine = "触碰自测手势已派发，等自测按钮确认"
                    CoordStore.appendLog(this@AutomationService, "触碰自测通过：dispatchGesture 完成回调已收到")
                    notifyState()
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    setOverlaysTouchable(true)
                    statusLine = "触碰自测失败：手势被系统取消"
                    CoordStore.appendLog(this@AutomationService, "触碰自测失败：手势被系统取消")
                    notifyState()
                }
            },
            mainHandler
        )
        if (!dispatched) {
            setOverlaysTouchable(true)
            statusLine = "触碰自测失败：手势派发被拒绝"
            CoordStore.appendLog(this, "触碰自测失败：dispatchGesture 返回 false")
            notifyState()
        }
    }

    // ---------------- 全屏标点监控 ----------------
    private fun showCaptureOverlay() {
        if (captureView != null) return
        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.argb(10, 20, 184, 166))
        }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(6), dp(4), dp(6), dp(4))
            background = roundedBg(Color.argb(220, 16, 24, 40), 10)
        }
        val label = TextView(this).apply {
            text = "标点监控中"
            setTextColor(Color.rgb(153, 246, 228))
            textSize = 12f
        }
        bar.addView(label)
        bar.addView(smallButton("停止标点") { stopRecording() })
        bar.addView(smallButton("加输入") { addSpecialStep(StepAction.INPUT) })
        bar.addView(smallButton("加等待") { addSpecialStep(StepAction.WAIT) })
        root.addView(
            bar,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP
            )
        )
        root.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    capturePoints.clear()
                    capturePoints.add(event.rawX to event.rawY)
                    captureDownTime = event.eventTime
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val last = capturePoints.lastOrNull()
                    if (last == null || kotlin.math.abs(event.rawX - last.first) > 10f ||
                        kotlin.math.abs(event.rawY - last.second) > 10f
                    ) {
                        capturePoints.add(event.rawX to event.rawY)
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    capturePoints.add(event.rawX to event.rawY)
                    finishCapture(event.eventTime - captureDownTime)
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    capturePoints.clear()
                    true
                }
                else -> false
            }
        }
        val params = overlayParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            0, 0
        )
        captureView = root
        captureParams = params
        windowManager.addView(root, params)
    }

    private fun removeCaptureOverlay() {
        captureView?.let { runCatching { windowManager.removeView(it) } }
        captureView = null
        captureParams = null
        capturePoints.clear()
    }

    private fun finishCapture(durationMs: Long) {
        val category = recordingCategory ?: return
        if (capturePoints.isEmpty() || captureReplaying) return
        val (dispW, dispH) = displaySize()
        val density = resources.displayMetrics.density
        val action = GestureClassifier.classify(capturePoints, durationMs, density)
        val pathFrac = capturePoints.map {
            (it.first / dispW).coerceIn(0f, 1f) to (it.second / dispH).coerceIn(0f, 1f)
        }
        val first = pathFrac.first()
        val last = pathFrac.last()
        val step = CoordStep(
            id = CoordStore.newId(),
            name = nextRecordedName(category, recordingPlatform ?: currentPlatform),
            action = action,
            xFrac = first.first,
            yFrac = first.second,
            x2Frac = last.first,
            y2Frac = last.second,
            durationMs = when (action) {
                StepAction.SWIPE -> durationMs.coerceIn(150L, 1200L)
                StepAction.LONG_PRESS -> 650L
                else -> 90L
            },
            path = if (action == StepAction.SWIPE) pathFrac else emptyList()
        )
        val steps = addRecordedStep(category, recordingPlatform ?: currentPlatform, step)
        statusLine = "已记录：${step.describe()}（共 ${steps.size} 步），正在模拟"
        CoordStore.appendLog(this, "全屏标点记录：${category.label} ${step.describe()}")
        showFeedbackDot(last.first, last.second, steps.size.toString())
        updatePanelStatus()
        notifyState()
        replayCapturedStep(step)
    }

    private fun replayCapturedStep(step: CoordStep) {
        val (dispW, dispH) = displaySize()
        val path = Path().apply {
            moveTo(step.xFrac * dispW, step.yFrac * dispH)
            when (step.action) {
                StepAction.SWIPE -> {
                    if (step.path.size >= 2) {
                        step.path.drop(1).forEach { lineTo(it.first * dispW, it.second * dispH) }
                    } else {
                        lineTo(step.x2Frac * dispW, step.y2Frac * dispH)
                    }
                }
                else -> lineTo(step.xFrac * dispW + 1f, step.yFrac * dispH + 1f)
            }
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, step.durationMs.coerceAtLeast(90L)))
            .build()
        captureReplaying = true
        removeCaptureOverlay()
        mainHandler.postDelayed({
            if (recordingCategory == null) {
                captureReplaying = false
                return@postDelayed
            }
            val dispatched = dispatchGesture(
                gesture,
                object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        captureReplaying = false
                        if (recordingCategory != null) showCaptureOverlay()
                        CoordStore.appendLog(this@AutomationService, "标点触摸已派发到平台：${step.describe()}")
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        captureReplaying = false
                        if (recordingCategory != null) showCaptureOverlay()
                        CoordStore.appendLog(this@AutomationService, "标点触摸失败：手势被系统取消，${step.describe()}")
                    }
                },
                mainHandler
            )
            if (!dispatched) {
                captureReplaying = false
                if (recordingCategory != null) showCaptureOverlay()
                CoordStore.appendLog(this, "标点触摸失败：手势派发被系统拒绝，${step.describe()}")
            }
        }, 150L)
    }

    private fun setCaptureVisible(visible: Boolean) {
        val view = captureView ?: return
        val params = captureParams ?: return
        view.visibility = if (visible) View.VISIBLE else View.INVISIBLE
        params.flags = if (visible) {
            params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        } else {
            params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        }
        runCatching { windowManager.updateViewLayout(view, params) }
    }

    // ---------------- 悬浮窗 ----------------
    private fun overlayParams(width: Int, height: Int, x: Int, y: Int): WindowManager.LayoutParams =
        WindowManager.LayoutParams(
            width, height,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            this.x = x
            this.y = y
        }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun roundedBg(color: Int, radiusDp: Int): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(radiusDp).toFloat()
        }

    private fun showChip() {
        if (chipView != null) return
        val chip = TextView(this).apply {
            text = "控"
            setTextColor(Color.WHITE)
            textSize = 15f
            gravity = Gravity.CENTER
            background = roundedBg(Color.rgb(13, 148, 136), 24)
        }
        val params = overlayParams(dp(48), dp(48), dp(8), dp(160))
        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var moved = false
        chip.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX; downY = event.rawY
                    startX = params.x; startY = params.y
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - downX).toInt()
                    val dy = (event.rawY - downY).toInt()
                    if (kotlin.math.abs(dx) > dp(6) || kotlin.math.abs(dy) > dp(6)) moved = true
                    params.x = startX + dx
                    params.y = startY + dy
                    windowManager.updateViewLayout(chip, params)
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) showPanel()
                    true
                }
                else -> false
            }
        }
        chipView = chip
        chipParams = params
        windowManager.addView(chip, params)
    }

    private fun showPanel() {
        if (panelView != null) return
        currentPlatform = platformFromForeground() ?: CoordStore.platform(this, currentCategory)
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = roundedBg(Color.argb(235, 16, 24, 40), 14)
        }
        val title = TextView(this).apply {
            text = "坐标控制（按住拖动移动）"
            setTextColor(Color.WHITE)
            textSize = 14f
            setPadding(dp(4), dp(10), dp(4), dp(10))
            background = roundedBg(Color.rgb(30, 41, 59), 8)
        }
        val status = TextView(this).apply {
            setTextColor(Color.rgb(153, 246, 228))
            textSize = 12f
        }
        panelStatus = status
        val row1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val categoryBtn = smallButton(currentCategory.label) {
            currentCategory = when (currentCategory) {
                CoordCategory.COMMENT -> CoordCategory.PUBLISH
                CoordCategory.PUBLISH -> CoordCategory.SEARCH
                CoordCategory.SEARCH -> CoordCategory.COMMENT
            }
            currentPlatform = platformFromForeground() ?: CoordStore.platform(this, currentCategory)
            categoryButton?.text = currentCategory.label
            platformButton?.text = currentPlatform
            updatePanelStatus()
        }
        categoryButton = categoryBtn
        val platformBtn = smallButton(currentPlatform) {
            val supported = PlatformRegistry.platforms.filter { it.supported }.map { it.label }
            val index = supported.indexOf(currentPlatform).coerceAtLeast(0)
            currentPlatform = supported[(index + 1) % supported.size]
            CoordStore.setPlatform(this, currentCategory, currentPlatform)
            platformButton?.text = currentPlatform
            updatePanelStatus()
        }
        platformButton = platformBtn
        val recordBtn = smallButton("开始标记") {
            if (recordingCategory == null) startRecording(currentCategory, currentPlatform) else stopRecording()
        }
        recordButton = recordBtn
        row1.addView(categoryBtn)
        row1.addView(platformBtn)
        row1.addView(recordBtn)
        val row2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row2.addView(smallButton("执行") { executeCategory(currentCategory, currentPlatform) })
        row2.addView(smallButton("停止") { stopExecution() })
        row2.addView(smallButton("收起") { hidePanel() })
        val row3 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row3.addView(smallButton("加滑动") { startSwipePlacement() })
        row3.addView(smallButton("加输入") { addSpecialStep(StepAction.INPUT) })
        row3.addView(smallButton("加等待") { addSpecialStep(StepAction.WAIT) })
        val row4 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row4.addView(smallButton("放点记录") { startTapPlacement() })
        row4.addView(smallButton("定此点") { confirmPlacement() })
        row4.addView(smallButton("取消放点") { cancelPlacement() })
        panel.addView(title)
        panel.addView(status)
        panel.addView(row1)
        panel.addView(row2)
        panel.addView(row3)
        panel.addView(row4)
        val params = overlayParams(dp(300), WindowManager.LayoutParams.WRAP_CONTENT, dp(8), dp(120))
        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        val dragListener = View.OnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX; downY = event.rawY
                    startX = params.x; startY = params.y
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    params.x = startX + (event.rawX - downX).toInt()
                    params.y = startY + (event.rawY - downY).toInt()
                    windowManager.updateViewLayout(panel, params)
                    true
                }
                else -> false
            }
        }
        title.setOnTouchListener(dragListener)
        status.setOnTouchListener(dragListener)
        panel.setOnTouchListener(dragListener)
        panelView = panel
        panelParams = params
        windowManager.addView(panel, params)
        updatePanelStatus()
    }

    private fun smallButton(text: String, onClick: () -> Unit): Button =
        Button(this).apply {
            this.text = text
            textSize = 12f
            setTextColor(Color.WHITE)
            background = roundedBg(Color.rgb(30, 41, 59), 8)
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(0, dp(38), 1f).apply {
                setMargins(dp(2), dp(2), dp(2), dp(2))
            }
        }

    private fun hidePanel() {
        panelView?.let { runCatching { windowManager.removeView(it) } }
        panelView = null
        panelStatus = null
        recordButton = null
        categoryButton = null
        platformButton = null
    }

    private fun updatePanelStatus() {
        mainHandler.post {
            val count = recordedStepCount(currentCategory, currentPlatform)
            val folder = CoordStore.selectedFolder(this, currentCategory, currentPlatform)
            val folderLabel = recordingScheduleTaskId?.let { ScheduleStore.task(this, it)?.name ?: "预定任务" } ?: folder.name
            panelStatus?.text = "$statusLine\n${CoordStore.scopeLabel(currentCategory, currentPlatform)}/$folderLabel 点位：$count 个，循环 ${folder.repeatCount} 次"
            categoryButton?.text = currentCategory.label
            platformButton?.text = currentPlatform
            recordButton?.text = if (recordingCategory == null) "开始标记" else "停止标记"
        }
    }

    private fun addSpecialStep(action: StepAction) {
        val step = CoordStep(
            id = CoordStore.newId(),
            name = nextRecordedName(currentCategory, currentPlatform),
            action = action,
            durationMs = if (action == StepAction.WAIT) 1000L else 0L
        )
        val steps = addRecordedStep(currentCategory, currentPlatform, step)
        statusLine = "已加${action.label}：${currentCategory.label} 共 ${steps.size} 步"
        CoordStore.appendLog(this, "加特殊步：${currentCategory.label} ${step.describe()}")
        updatePanelStatus()
        notifyState()
    }

    private fun startTapPlacement() {
        placementStage = 3
        statusLine = "放点记录：拖红点到目标位置，再点定此点"
        showMarker()
        updatePanelStatus()
    }

    private fun cancelPlacement() {
        placementStage = 0
        markerView?.let { runCatching { windowManager.removeView(it) } }
        markerView = null
        statusLine = "已取消放点"
        updatePanelStatus()
    }

    private fun confirmPlacement() {
        val params = markerParams ?: run {
            statusLine = "没有正在放的点，先点放点记录或加滑动"
            updatePanelStatus()
            return
        }
        val (dispW, dispH) = displaySize()
        val xFrac = ((params.x + dp(18)).toFloat() / dispW).coerceIn(0f, 1f)
        val yFrac = ((params.y + dp(18)).toFloat() / dispH).coerceIn(0f, 1f)
        when (placementStage) {
            1 -> {
                swipeStartX = xFrac
                swipeStartY = yFrac
                placementStage = 2
                statusLine = "放滑动终点：拖红点到终点，再点定此点"
                updatePanelStatus()
            }
            2 -> {
                val step = CoordStep(
                    id = CoordStore.newId(),
                    name = nextRecordedName(currentCategory, currentPlatform),
                    action = StepAction.SWIPE,
                    xFrac = swipeStartX, yFrac = swipeStartY,
                    x2Frac = xFrac, y2Frac = yFrac, durationMs = 320L
                )
                val steps = addRecordedStep(currentCategory, currentPlatform, step)
                cancelPlacement()
                statusLine = "滑动已记录：${currentCategory.label} 共 ${steps.size} 步"
                CoordStore.appendLog(this, "滑动记录：${currentCategory.label} ${step.describe()}")
                showFeedbackDot(xFrac, yFrac, steps.size.toString())
                updatePanelStatus()
                notifyState()
            }
            3 -> {
                val step = CoordStep(
                    id = CoordStore.newId(),
                    name = nextRecordedName(currentCategory, currentPlatform),
                    action = StepAction.TAP,
                    xFrac = xFrac, yFrac = yFrac, durationMs = 90L
                )
                val steps = addRecordedStep(currentCategory, currentPlatform, step)
                cancelPlacement()
                statusLine = "放点已记录：${step.describe()}，正在试触发"
                CoordStore.appendLog(this, "放点记录：${currentCategory.label} ${step.describe()}")
                showFeedbackDot(xFrac, yFrac, steps.size.toString())
                updatePanelStatus()
                notifyState()
                testTap(xFrac, yFrac)
            }
        }
    }

    private fun testTap(xFrac: Float, yFrac: Float) {
        val (dispW, dispH) = displaySize()
        val x = xFrac * dispW
        val y = yFrac * dispH
        val path = Path().apply {
            moveTo(x, y)
            lineTo(x + 1f, y + 1f)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, 90L))
            .build()
        setOverlaysTouchable(false)
        dispatchGesture(
            gesture,
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    setOverlaysTouchable(true)
                    CoordStore.appendLog(this@AutomationService, "放点试触发已派发：(${x.toInt()},${y.toInt()})")
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    setOverlaysTouchable(true)
                    CoordStore.appendLog(this@AutomationService, "放点试触发失败：手势被系统取消")
                }
            },
            mainHandler
        )
    }

    private fun showFeedbackDot(xFrac: Float, yFrac: Float, label: String) {
        feedbackView?.let { runCatching { windowManager.removeView(it) } }
        val (dispW, dispH) = displaySize()
        val dot = TextView(this).apply {
            text = label
            setTextColor(Color.WHITE)
            textSize = 13f
            gravity = Gravity.CENTER
            background = roundedBg(Color.rgb(20, 184, 166), 16)
        }
        val params = overlayParams(
            dp(32), dp(32),
            (xFrac * dispW).toInt() - dp(16),
            (yFrac * dispH).toInt() - dp(16)
        ).apply {
            flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        }
        feedbackView = dot
        runCatching { windowManager.addView(dot, params) }
        mainHandler.postDelayed({
            runCatching { windowManager.removeView(dot) }
            if (feedbackView === dot) feedbackView = null
        }, 900L)
    }

    private fun startSwipePlacement() {
        placementStage = 1
        statusLine = "放滑动起点：拖动红点到起点，再点悬浮窗任意处确认"
        showMarker()
        updatePanelStatus()
    }

    private fun showMarker() {
        if (markerView != null) return
        val marker = TextView(this).apply {
            text = "点"
            setTextColor(Color.WHITE)
            textSize = 12f
            gravity = Gravity.CENTER
            background = roundedBg(Color.rgb(220, 38, 38), 18)
        }
        val params = overlayParams(dp(36), dp(36), dp(120), dp(300))
        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var moved = false
        marker.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX; downY = event.rawY
                    startX = params.x; startY = params.y
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - downX).toInt()
                    val dy = (event.rawY - downY).toInt()
                    if (kotlin.math.abs(dx) > dp(6) || kotlin.math.abs(dy) > dp(6)) moved = true
                    params.x = startX + dx
                    params.y = startY + dy
                    windowManager.updateViewLayout(marker, params)
                    true
                }
                MotionEvent.ACTION_UP -> true
                else -> false
            }
        }
        markerView = marker
        markerParams = params
        windowManager.addView(marker, params)
    }

    private fun confirmMarker(params: WindowManager.LayoutParams) {
        val metrics = resources.displayMetrics
        val xFrac = ((params.x + dp(18)).toFloat() / metrics.widthPixels).coerceIn(0f, 1f)
        val yFrac = ((params.y + dp(18)).toFloat() / metrics.heightPixels).coerceIn(0f, 1f)
        if (placementStage == 1) {
            swipeStartX = xFrac
            swipeStartY = yFrac
            placementStage = 2
            statusLine = "放滑动终点：拖动红点到终点，再点红点确认"
            updatePanelStatus()
        } else if (placementStage == 2) {
            val step = CoordStep(
                id = CoordStore.newId(),
                name = nextRecordedName(currentCategory, currentPlatform),
                action = StepAction.SWIPE,
                xFrac = swipeStartX,
                yFrac = swipeStartY,
                x2Frac = xFrac,
                y2Frac = yFrac,
                durationMs = 320L
            )
            val steps = addRecordedStep(currentCategory, currentPlatform, step)
            placementStage = 0
            markerView?.let { runCatching { windowManager.removeView(it) } }
            markerView = null
            statusLine = "滑动已记录：${currentCategory.label} 共 ${steps.size} 步"
            CoordStore.appendLog(this, "滑动记录：${currentCategory.label} ${step.describe()}")
            updatePanelStatus()
            notifyState()
        }
    }

    private fun setOverlaysTouchable(touchable: Boolean) {
        val visibility = if (touchable) View.VISIBLE else View.INVISIBLE
        chipView?.visibility = visibility
        panelView?.visibility = visibility
        markerView?.visibility = visibility
        fun apply(view: View?, params: WindowManager.LayoutParams?) {
            if (view == null || params == null) return
            params.flags = if (touchable) {
                params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
            } else {
                params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            }
            runCatching { windowManager.updateViewLayout(view, params) }
        }
        apply(chipView, chipParams)
        apply(panelView, panelParams)
        apply(markerView, markerParams)
    }

    private fun removeAllOverlays() {
        removeCaptureOverlay()
        listOf(chipView, panelView, markerView).forEach { view ->
            view?.let { runCatching { windowManager.removeView(it) } }
        }
        chipView = null
        panelView = null
        markerView = null
    }
}
