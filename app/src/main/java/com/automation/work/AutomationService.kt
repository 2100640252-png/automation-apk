package com.automation.work

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.app.KeyguardManager
import android.content.Intent
import android.os.PowerManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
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
    private var realtimeView: View? = null
    private var realtimeParams: WindowManager.LayoutParams? = null
    private var realtimeBody: TextView? = null
    private var realtimeScroll: ScrollView? = null
    private var realtimeToggle: Button? = null
    private var realtimeConfirmButton: Button? = null
    private var realtimeFeedbackButton: Button? = null
    private val realtimeEvents = RealtimeEventBuffer(maxEvents = 8)
    private var realtimeExpanded = false
    private var realtimeMinimized = false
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


    /**
     * 实时悬浮反馈：每一次识别、点击、输入、记录和失败都立即进入这里。
     * 窗口可拖动、可展开/最小化；手势派发时只切为不可触摸，不隐藏内容。
     */
    private fun emitRealtime(message: String, alsoLog: Boolean = false) {
        // v5.8.3：悬浮窗说人话（无包名/乱码），日志保留原文进反馈包诊断。
        val clean = PlainMessage.sanitize(message)
        if (clean.isBlank()) return
        statusLine = clean.take(120)
        realtimeEvents.add(clean)
        if (alsoLog) CoordStore.appendLog(this, message.trim())
        mainHandler.post {
            showRealtimeStatus()
            refreshRealtimeStatus()
            updatePanelStatus()
            notifyState()
        }
    }

    private fun emitRealtimeReport(report: String) {
        realtimeExpanded = true
        realtimeMinimized = false
        realtimeEvents.setReport(report)
        statusLine = report.lineSequence().firstOrNull()?.take(120) ?: statusLine
        mainHandler.post {
            showRealtimeStatus()
            refreshRealtimeStatus()
            updatePanelStatus()
            notifyState()
        }
    }

    private fun showRealtimeStatus() {
        if (realtimeView != null) return
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(5), dp(8), dp(7))
            background = roundedBg(Color.argb(225, 12, 20, 34), 12)
        }
        val header = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val title = TextView(this).apply {
            text = "实时状态（拖动移动）"
            setTextColor(Color.rgb(153, 246, 228))
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(0, dp(30), 1f)
        }
        val toggle = Button(this).apply {
            text = "展开"
            textSize = 11f
            setTextColor(Color.WHITE)
            background = roundedBg(Color.rgb(30, 41, 59), 8)
            layoutParams = LinearLayout.LayoutParams(dp(58), dp(30))
            setOnClickListener {
                when {
                    realtimeMinimized -> {
                        realtimeMinimized = false
                        realtimeExpanded = false
                    }
                    realtimeExpanded -> realtimeMinimized = true
                    else -> realtimeExpanded = true
                }
                refreshRealtimeStatus()
            }
        }
        realtimeToggle = toggle
        header.addView(title)
        header.addView(toggle)
        // v5.9.4 检查等待时：一个大按钮「评论这条」+ 小「停止」，确认不离开
        // 目标应用（回总控会让搜索页被回收）。非检查时保留反馈+停止。
        val feedbackRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val confirmButton = Button(this).apply {
            text = "评论这条"
            textSize = 18f
            setTextColor(Color.WHITE)
            background = roundedBg(Color.rgb(13, 148, 136), 10)
            layoutParams = LinearLayout.LayoutParams(0, dp(56), 3f).apply {
                setMargins(dp(2), dp(2), dp(2), dp(2))
            }
            visibility = View.GONE
            setOnClickListener { commentThisReviewItem() }
        }
        realtimeConfirmButton = confirmButton
        feedbackRow.addView(confirmButton)
        val feedbackButton = smallButton("反馈给Muse") { sendFeedbackToMuse("悬浮窗按钮") }
        realtimeFeedbackButton = feedbackButton
        feedbackRow.addView(feedbackButton)
        feedbackRow.addView(smallButton("停止") { stopExecution() })
        val body = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 12f
            setLineSpacing(0f, 1.08f)
        }
        realtimeBody = body
        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.WRAP_CONTENT
            )
            addView(body)
        }
        realtimeScroll = scroll
        root.addView(header)
        root.addView(feedbackRow)
        root.addView(scroll)
        val params = overlayParams(dp(300), WindowManager.LayoutParams.WRAP_CONTENT, dp(8), dp(64))
        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        val drag = View.OnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX; downY = event.rawY
                    startX = params.x; startY = params.y
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    params.x = (startX + (event.rawX - downX).toInt()).coerceAtLeast(0)
                    params.y = (startY + (event.rawY - downY).toInt()).coerceAtLeast(0)
                    runCatching { windowManager.updateViewLayout(root, params) }
                    true
                }
                else -> false
            }
        }
        title.setOnTouchListener(drag)
        realtimeView = root
        realtimeParams = params
        runCatching { windowManager.addView(root, params) }
        refreshRealtimeStatus()
    }

    private fun refreshRealtimeStatus() {
        val body = realtimeBody ?: return
        realtimeScroll?.visibility = if (realtimeMinimized) View.GONE else View.VISIBLE
        realtimeScroll?.layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            if (realtimeExpanded) dp(460) else WindowManager.LayoutParams.WRAP_CONTENT
        )
        body.text = realtimeEvents.render(expanded = realtimeExpanded, compactLimit = 4)
        val awaitingConfirm = sequentialActive && sequentialAwaitingUser
        realtimeConfirmButton?.visibility = if (awaitingConfirm) View.VISIBLE else View.GONE
        realtimeFeedbackButton?.visibility = if (awaitingConfirm) View.GONE else View.VISIBLE
        if (awaitingConfirm) {
            val content = sequentialContents.getOrNull(sequentialIndex - 1)
                ?: sequentialContents.lastOrNull().orEmpty()
            realtimeConfirmButton?.text =
                if (content.isBlank()) "评论这条" else "评论这条「${content.take(16)}」"
        }
        realtimeToggle?.text = when {
            realtimeMinimized -> "恢复"
            realtimeExpanded -> "最小化"
            else -> "展开"
        }
    }

    private fun candidateCenterPercent(candidate: SemanticCandidate): String {
        val size = displaySize()
        return "(${(candidate.centerXFraction(size.first) * 100).toInt()}%," +
            "${(candidate.centerYFraction(size.second) * 100).toInt()}%)"
    }

    private fun emitRecognitionSuccess(candidate: SemanticCandidate) {
        emitRealtime(
            RealtimeStatusFormatter.recognitionSuccess(
                candidate.role.label,
                candidate.confidencePercent,
                candidate.evidence,
                candidateCenterPercent(candidate)
            )
        )
    }

    private fun emitRecognitionFailure(roleLabel: String, reason: String) {
        val candidatePart = reason.substringAfter("候选=", "").substringBefore("；说明=").trim()
        emitRealtime(
            RealtimeStatusFormatter.recognitionFailure(
                roleLabel,
                reason,
                candidatePart.takeIf { it.isNotBlank() && it != reason }.orEmpty()
            )
        )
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

    // 助手执行链状态（自动化助手页面与外部指令共用同一条链）
    private var assistantActive = false
    private var assistantKind = "" // OPEN / SEARCH / MESSAGE
    private var assistantQuery = ""
    private var assistantOpenFirstResult = false
    private var searchVideoTabClicked = false
    private var assistantCommentAfterSearch = ""
    private var commentPageState: PageState = PageState.UNKNOWN
    private var lastPageTransition = ""
    private var searchEntryRetryUsed = false
    /** 简化链路：下一步是「点击搜索」时，搜索步只输入不提交。 */
    private var assistantSearchDeferSubmit = false
    private var assistantRecipient = ""
    private var assistantMessage = ""
    private var assistantPlatformLabel = ""
    private var assistantInputSeen = 0
    private var assistantFallbackRoute = false

    // v5.8.3 多步长命令计划执行状态
    private var planSteps: List<PlanStep> = emptyList()
    private var planIndex = 0
    private var planActive = false
    private var planLastQuery = ""
    // v5.8.4 依次执行状态：逐个打开结果、话题门核对、评论验证后才下一个
    private var sequentialActive = false
    private var sequentialIndex = 1
    private var sequentialMax = 5
    private var sequentialContent = ""
    private var sequentialTopic = ""
    private var sequentialPlatform = ""
    private var sequentialCommented = 0
    private var sequentialSkipped = 0
    private var sequentialPlanStep: PlanStep? = null
    // v5.8.7 依次打开检查：逐条打开、话题核对，用户点「评论这条」才评论
    private var sequentialContents: List<String> = emptyList()
    private var sequentialAwaitingUser = false
    private var sequentialReturnToResults = true
    private var sequentialLiked = 0
    private var sequentialFavorited = 0
    private var sequentialAnalyzed = 0
    private var sequentialTitle = ""
    private var sequentialScrollAttempts = 0
    private var sequentialSortLabel = ""
    private var sequentialOnlyVideo = false
    private var sequentialOnlyImageText = false
    private var sequentialCardType = ""
    private var sequentialSeenTitles = mutableListOf<String>()
    private var sequentialSeenKeys = mutableSetOf<String>()
    private var sequentialCommentedKeys = mutableSetOf<String>()
    private var sequentialCurrentKey = ""
    private var sequentialResumeSnapshot: ReviewSessionSnapshot? = null
    private var planWatchdogRunnable: Runnable? = null
    private var planStepStartedAtMs = 0L

    // 助手评论链状态（单服务语义识别优先，保存点位仅兜底）
    private var commentPlatform = ""
    private var commentContent = ""
    private var commentLink = ""
    private var commentRequestId = ""
    private var commentPendingStep = ""
    private var commentForceRecapture = false
    private var commentRecaptureTried = false
    private var commentBeforeSnapshot: List<String> = emptyList()
    private var commentSavedSteps: List<CoordStep>? = null
    private var commentSavedFolder: String = ""
    private var commentLearnedRecord: LearnedCommentRecord? = null
    private var commentEntryCandidate: SemanticCandidate? = null
    private var commentInputCandidate: SemanticCandidate? = null
    private var commentInputDiagnosticState: String = ""
    private var commentSendCandidate: SemanticCandidate? = null
    private var commentEntryFallbackStep: CoordStep? = null
    private var commentInputFallbackStep: CoordStep? = null
    private var commentSendFallbackStep: CoordStep? = null
    private var commentTimeoutRunnable: Runnable? = null
    private var lastWindowSummary: String = ""

    // 连续发送队列状态（v5.8.1）：一条验证成功才进下一条，失败立即停。
    private var queueRunning = false
    private var queuePaused = false
    private var queueCurrentId: Long? = null
    private var queueNextRunnable: Runnable? = null

    fun foregroundPackageForUi(): String = currentForegroundPackage()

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
        emitRealtime("实时状态：自动化屏幕控制已连接；${LearnedCommentStore.summary(this, currentPlatform)}")
        resumeReviewSessionIfAny()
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
        val sourceLabel = listOf(
            source.contentDescription?.toString().orEmpty(),
            source.text?.toString().orEmpty(),
            source.viewIdResourceName.orEmpty()
        ).firstOrNull { it.isNotBlank() } ?: "未识别"
        emitRealtime(
            RealtimeStatusFormatter.clicked(
                "你点击的位置",
                xFrac,
                yFrac,
                sourceLabel
            ) + "；已记录 ${steps.size} 个点",
            alsoLog = true
        )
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
        emitRealtime("正在标记：${CoordStore.scopeLabel(category, platform)}，你每点击一次都会实时显示识别结果和坐标")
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
        emitRealtime("已记录：${CoordStore.scopeLabel(category, platform)} 共 $count 个点", alsoLog = true)
        statusLine = "标记完成：${CoordStore.scopeLabel(category, platform)} 共 $count 个点，可回软件命名（可不命名）"
        CoordStore.appendLog(this, "标记完成：${CoordStore.scopeLabel(category, platform)} 共 $count 个点")
        Toast.makeText(this, "标记完成：${CoordStore.scopeLabel(category, platform)} $count 个点", Toast.LENGTH_SHORT).show()
        updatePanelStatus()
        notifyState()
    }

    // ---------------- 手势执行 ----------------
    fun executeCategory(category: CoordCategory, platformLabel: String? = null) {
        if (category == CoordCategory.ASSISTANT_MESSAGE) {
            statusLine = "助手消息未执行：必须在自动化助手确认发送"
            CoordStore.appendLog(this, "助手消息执行被拒绝：助手消息只能在自动化助手确认卡点确认发送后执行，悬浮窗和普通执行不直接发送")
            Toast.makeText(this, "助手消息请在自动化助手确认发送", Toast.LENGTH_LONG).show()
            updatePanelStatus()
            notifyState()
            return
        }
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
        if (task.category == CoordCategory.ASSISTANT_MESSAGE) {
            ScheduleStore.updateStatus(this, task.id, "执行失败", "助手消息不走预定任务，请在自动化助手确认发送", enabled = false)
            ScheduleManager.vibrateWarning(this, "预定任务执行失败：助手消息必须在自动化助手确认发送")
            CoordStore.appendLog(this, "预定任务被拒绝：助手消息不走预定任务，必须在自动化助手确认发送")
            return
        }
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
        if (assistantActive) assistantFailure(reason, nextStep)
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
            CoordStore.appendLog(this, "$platform 执行：只打开平台，跳过链接和附件打开，搜联系人并核对收件人后发送")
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
        ReviewSessionStore.clear(this)
        sequentialActive = false
        sequentialAwaitingUser = false
        planActive = false
        planSteps = emptyList()
        planIndex = 0
        cancelPlanWatchdog()
        executing = false
        assistantActive = false
        assistantKind = ""
        commentTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        commentTimeoutRunnable = null
        commentPendingStep = ""
        finishScheduledExecution(false, "执行被手动停止")
        emitRealtime("执行已停止：用户手动停止", alsoLog = true)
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
        if (executionExpectedPackage.isNotBlank() &&
            scanWindows(executionExpectedPackage).targetFound
        ) {
            return true
        }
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
            if (assistantActive) {
                handleAssistantStepsComplete(category, platform)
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
        emitRealtime("正在执行：第${index + 1}/${steps.size}步 ${step.name}（${step.action.label}）")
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
        repeat: Int = 1,
        gestureAttempt: Int = 0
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
                    emitRealtime(
                        RealtimeStatusFormatter.clicked(
                            step.name,
                            step.xFrac,
                            step.yFrac,
                            "保存点位/已记录点位（${step.action.label}）"
                        ),
                        alsoLog = true
                    )
                    CoordStore.appendLog(this@AutomationService, "第${index + 1}步已派发：${step.describe()}")
                    mainHandler.postDelayed(
                        { runStep(category, platform, steps, index + 1, cycle, repeat) },
                        step.delayAfterMs.coerceAtLeast(100L)
                    )
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    setOverlaysTouchable(true)
                    if (!executionCancelled &&
                        GestureRetryPolicy.shouldRetry(gestureAttempt, cancelledOrRejected = true)
                    ) {
                        emitRealtime(
                            "手势取消重试：第${index + 1}步 ${step.name} 坐标=" +
                                "(${(step.xFrac * 100).toInt()}%,${(step.yFrac * 100).toInt()}%)，" +
                                "第${gestureAttempt + 1}次重试",
                            alsoLog = true
                        )
                        mainHandler.postDelayed({
                            if (!executionCancelled) {
                                dispatchStepGesture(
                                    category, platform, steps, index, step,
                                    cycle, repeat, gestureAttempt + 1
                                )
                            }
                        }, GestureRetryPolicy.delayMs(gestureAttempt))
                    } else {
                        failExecution(
                            category, platform, index, step,
                            "系统取消了手势派发（已重试${gestureAttempt}次，坐标=" +
                                "(${(step.xFrac * 100).toInt()}%,${(step.yFrac * 100).toInt()}%)）"
                        )
                    }
                }
            },
            mainHandler
        )
        if (!dispatched) {
            setOverlaysTouchable(true)
            if (!executionCancelled &&
                GestureRetryPolicy.shouldRetry(gestureAttempt, cancelledOrRejected = true)
            ) {
                emitRealtime(
                    "手势取消重试：第${index + 1}步 ${step.name} 派发被拒绝，第${gestureAttempt + 1}次重试",
                    alsoLog = true
                )
                mainHandler.postDelayed({
                    if (!executionCancelled) {
                        dispatchStepGesture(
                            category, platform, steps, index, step,
                            cycle, repeat, gestureAttempt + 1
                        )
                    }
                }, GestureRetryPolicy.delayMs(gestureAttempt))
            } else {
                failExecution(
                    category, platform, index, step,
                    "手势派发被系统拒绝（dispatchGesture 返回 false，已重试${gestureAttempt}次）"
                )
            }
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
        val text = when {
            assistantActive && category == CoordCategory.ASSISTANT_MESSAGE -> resolveAssistantMessageInput(step)
            assistantActive && category == CoordCategory.SEARCH -> assistantQuery
            else -> executionTextOverride ?: CoordStore.text(this, category, platform)
        }
        if (text.isBlank()) {
            failExecution(category, platform, index, step, "本分类文字为空，先在软件里填写${category.textLabel}")
            return
        }
        writeTextVerified(text, 0, onOk = {
            if (assistantActive && category == CoordCategory.ASSISTANT_MESSAGE) assistantInputSeen++
            emitRealtime(RealtimeStatusFormatter.inputWritten(step.name, text), alsoLog = true)
            CoordStore.appendLog(this, "第${index + 1}步已输入文字并回读确认：${step.name}")
            mainHandler.postDelayed(
                { runStep(category, platform, steps, index + 1, cycle, repeat) },
                step.delayAfterMs.coerceAtLeast(100L)
            )
        }, onFail = { actual ->
            failExecution(
                category, platform, index, step,
                "目标窗口输入框写入未确认（期望=$text，实际=$actual）"
            )
        })
    }

    private fun failExecution(
        category: CoordCategory,
        platform: String,
        index: Int,
        step: CoordStep,
        reason: String
    ) {
        executing = false
        if (assistantActive) assistantFailure("第${index + 1}步失败：$reason", "处理后重新执行")
        finishScheduledExecution(false, "第${index + 1}步失败：$reason")
        val expectedPackage = PlatformRegistry.packageFor(platform)
        statusLine = "执行停止：第${index + 1}步失败"
        CoordStore.appendLog(
            this,
            "执行失败：${CoordStore.scopeLabel(category, platform)} 第${index + 1}步 ${step.describe()}；原因=$reason；期望平台=$platform（$expectedPackage），实际前台=${currentForegroundPackage().ifBlank { "未知" }}；下一步：处理后重新执行"
        )
        emitRealtime("执行失败：第${index + 1}步 ${step.name}，原因=$reason；下一步：处理后重新执行")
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

    // ---------------- 助手执行链 ----------------
    fun assistantPing(source: String = "助手页面") {
        statusLine = "助手连接正常：自动化引擎已连接"
        CoordStore.appendLog(this, "助手连接检查通过：无障碍已连接，来源=$source")
        AssistantResultStore.setResult(this, "助手连接正常：自动化引擎（无障碍）已连接，来源=$source")
        updatePanelStatus()
        notifyState()
    }

    private fun assistantFailure(reason: String, nextStep: String) {
        val actual = currentForegroundPackage().ifBlank { "未知" }
        val text = when (assistantKind) {
            "SEARCH" -> "助手搜索失败：$reason；期望=百度搜索结果页，实际前台=$actual；下一步：$nextStep"
            "MESSAGE" -> "助手消息未验证：期望=消息出现在输入框外且输入框清空，实际=$reason（实际前台=$actual）；下一步：$nextStep"
            else -> "助手打开失败：$reason；期望包名=$executionExpectedPackage，实际前台=$actual；下一步：$nextStep"
        }
        CoordStore.appendLog(this, text)
        AssistantResultStore.setResult(this, text)
        emitRealtime("执行失败：$text")
        statusLine = text.take(60)
        assistantActive = false
        assistantKind = ""
        updatePanelStatus()
        notifyState()
    }

    private fun waitForAssistantForeground(
        expectedPackage: String,
        attempt: Int,
        onOk: () -> Unit,
        onFail: (String) -> Unit
    ) {
        if (executionCancelled) return
        val scan = scanWindows(expectedPackage)
        val actual = scan.selection.activePackage
        if (scan.targetFound) {
            reportWindowScan(scan)
            CoordStore.appendLog(
                this,
                "助手目标窗口已确认：期望=$expectedPackage，${scan.selection.summary()}"
            )
            onOk()
            return
        }
        if (attempt >= 40) {
            onFail("等待目标窗口超时：期望=$expectedPackage，${scan.selection.summary()}")
            return
        }
        statusLine = "助手执行中：等待目标打开（实际前台=${actual.ifBlank { "未知" }}）"
        updatePanelStatus()
        notifyState()
        mainHandler.postDelayed({ waitForAssistantForeground(expectedPackage, attempt + 1, onOk, onFail) }, 300L)
    }

    fun assistantOpenPlatform(platformLabel: String, packageName: String?, appName: String) {
        if (executing) {
            AssistantResultStore.setResult(this, "助手打开失败：已有执行进行中；下一步：等当前执行结束或停止后重试")
            CoordStore.appendLog(this, "助手打开被拒绝：已有执行进行中")
            return
        }
        val pkg = packageName?.takeIf { it.isNotBlank() } ?: PlatformRegistry.packageFor(platformLabel)
        assistantKind = "OPEN"
        assistantPlatformLabel = platformLabel
        executionExpectedPackage = pkg
        if (pkg.isBlank()) {
            assistantActive = true
            assistantFailure("平台未内置：$platformLabel", "换一个已内置平台或已安装软件重试")
            return
        }
        if (!InstalledApps.isInstalled(this, pkg)) {
            assistantActive = true
            assistantFailure("$appName 未安装（$pkg）", "安装 $appName 后重试")
            return
        }
        val intent = packageManager.getLaunchIntentForPackage(pkg)
        if (intent == null) {
            assistantActive = true
            assistantFailure("$appName 没有可启动入口（$pkg）", "确认该软件能从桌面打开后重试")
            return
        }
        executing = true
        executionCancelled = false
        assistantActive = true
        executionPlatform = platformLabel
        statusLine = "助手执行中：打开$appName"
        CoordStore.appendLog(this, "助手开始打开：$appName（$pkg）")
        hidePanel()
        updatePanelStatus()
        notifyState()
        runCatching {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(intent)
        }.onFailure {
            executing = false
            assistantFailure("打开平台失败：${it.javaClass.simpleName} ${it.message}", "检查软件状态后重试")
            return
        }
        waitForAssistantForeground(pkg, 0, onOk = {
            executing = false
            assistantActive = false
            assistantKind = ""
            statusLine = "助手已打开：$appName"
            CoordStore.appendLog(this, "助手打开已确认：$appName 前台=$pkg")
            AssistantResultStore.setResult(this, "已打开 $appName（前台已确认：$pkg）")
            updatePanelStatus()
            notifyState()
        }, onFail = { reason ->
            executing = false
            assistantFailure(reason, "确认 $appName 已打开到目标页面后重新执行")
        })
    }

    // ---------------- v5.8.3 多步长命令计划 ----------------

    private fun planFailurePrefix(): String {
        if (!planActive) return ""
        val step = planSteps.getOrNull(planIndex)
        val prefix = "计划第${planIndex + 1}/共${planSteps.size}步" +
            "「${step?.clause.orEmpty()}」失败，链路已停止；"
        planActive = false
        planSteps = emptyList()
        planIndex = 0
        cancelPlanWatchdog()
        return prefix
    }

    private fun cancelPlanWatchdog() {
        planWatchdogRunnable?.let { mainHandler.removeCallbacks(it) }
        planWatchdogRunnable = null
    }

    /** 每步 90 秒看门狗：每 15 秒在悬浮窗报剩余时间，超时停链说人话。 */
    private fun startPlanWatchdog(step: PlanStep) {
        cancelPlanWatchdog()
        planStepStartedAtMs = System.currentTimeMillis()
        val stepIndexAtStart = planIndex
        fun tick() {
            // v5.9.1：等用户在总控下令时看门狗不杀会话，只报心跳状态。
            if (sequentialActive && sequentialAwaitingUser) {
                emitRealtime(
                    "第$sequentialIndex/共${sequentialMax}条已打开，正在等你在总控下令：" +
                        "评论 / 下一条 / 点赞 / 分析 / 停止"
                )
                val runnable = Runnable { tick() }
                planWatchdogRunnable = runnable
                mainHandler.postDelayed(runnable, StepWatchdog.TICK_MS)
                return
            }
            if (!planActive || executionCancelled || planIndex != stepIndexAtStart) return
            val now = System.currentTimeMillis()
            if (StepWatchdog.isTimedOut(planStepStartedAtMs, now)) {
                val prefix = planFailurePrefix()
                executionCancelled = true
                executing = false
                assistantActive = false
                assistantKind = ""
                val text = PlainMessage.format(
                    step = "计划第${stepIndexAtStart + 1}步「${step.describe()}」",
                    expected = "90秒内完成这一步",
                    actual = "等了90秒还没完成，页面可能卡住或没打开到对的地方",
                    nextStep = "看一眼目标应用停在哪一页，处理后重新发指令；" +
                        "或点悬浮窗「反馈给Muse」把诊断发给我"
                )
                CoordStore.appendLog(this, prefix + text)
                AssistantResultStore.setResult(this, text)
                emitRealtime(text, alsoLog = true)
                statusLine = text.take(60)
                updatePanelStatus()
                notifyState()
                return
            }
            emitRealtime(
                "计划第${stepIndexAtStart + 1}步进行中：${step.describe()}，" +
                    "最多再等${StepWatchdog.remainingSeconds(planStepStartedAtMs, now)}秒；" +
                    "不想等了点悬浮窗「停止执行」"
            )
            val runnable = Runnable { tick() }
            planWatchdogRunnable = runnable
            mainHandler.postDelayed(runnable, StepWatchdog.TICK_MS)
        }
        val first = Runnable { tick() }
        planWatchdogRunnable = first
        mainHandler.postDelayed(first, StepWatchdog.TICK_MS)
    }

    /** 简单模式：一键评论 = 重复上次任务，不用再说一遍命令。 */
    fun runSimpleLastTask() {
        val task = SimpleTaskStore.load(this)
        if (task == null) {
            emitRealtime("还没有上次任务：先在总控说一句 抖音GPT评论plus128", alsoLog = true)
            return
        }
        emitRealtime("开始：${task.oneLine()}", alsoLog = true)
        executeCommandPlan(task.toPlanSteps())
    }

    fun executeCommandPlan(steps: List<PlanStep>) {
        if (executing) {
            AssistantResultStore.setResult(this, "多步计划未执行：已有执行进行中；下一步：等当前执行结束或停止后重试")
            CoordStore.appendLog(this, "多步计划被拒绝：已有执行进行中")
            return
        }
        if (steps.isEmpty()) {
            AssistantResultStore.setResult(this, "多步计划为空：没有可执行步骤")
            return
        }
        planSteps = steps
        planIndex = 0
        planActive = true
        planLastQuery = ""
        executionCancelled = false
        val planText = steps.joinToString(" → ") { it.describe() }
        emitRealtime("开始：$planText", alsoLog = true)
        AssistantResultStore.setResult(this, "计划：$planText")
        runPlanStep()
    }

    private fun advancePlanStep() {
        if (!planActive) return
        cancelPlanWatchdog()
        planIndex++
        executing = false
        assistantActive = false
        assistantKind = ""
        if (planIndex >= planSteps.size) {
            val done = "多步计划完成：共${planSteps.size}步全部验证通过"
            planActive = false
            planSteps = emptyList()
            planIndex = 0
            emitRealtime(done, alsoLog = true)
            AssistantResultStore.setResult(this, done)
            statusLine = done
            updatePanelStatus()
            notifyState()
            return
        }
        mainHandler.postDelayed({ if (!executionCancelled) runPlanStep() }, 600L)
    }

    private fun runPlanStep() {
        if (!planActive || executionCancelled) return
        val step = planSteps.getOrNull(planIndex) ?: run { advancePlanStep(); return }
        executing = false
        assistantActive = false
        if (step.packageName.isNotBlank()) executionExpectedPackage = step.packageName
        if (step.platformLabel.isNotBlank()) assistantPlatformLabel = step.platformLabel
        emitRealtime(
            "计划第${planIndex + 1}/共${planSteps.size}步：${step.describe()}" +
                "（原句「${step.clause}」）",
            alsoLog = true
        )
        statusLine = "计划第${planIndex + 1}/${planSteps.size}步：${step.describe()}"
        updatePanelStatus()
        notifyState()
        startPlanWatchdog(step)
        when (step.action) {
            PlanAction.OPEN_PLATFORM -> {
                val pkg = step.packageName.ifBlank {
                    PlatformRegistry.packageFor(step.platformLabel)
                }
                val intent = packageManager.getLaunchIntentForPackage(pkg)
                if (pkg.isBlank() || intent == null) {
                    val prefix = planFailurePrefix()
                    assistantFailure(
                        "${prefix}打开${step.platformLabel}失败：平台未内置或无启动入口（$pkg）",
                        "确认该软件能从桌面打开后重试"
                    )
                    return
                }
                executing = true
                assistantActive = true
                assistantKind = "OPEN"
                executionPlatform = step.platformLabel
                hidePanel()
                runCatching {
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    startActivity(intent)
                }.onFailure {
                    executing = false
                    val prefix = planFailurePrefix()
                    assistantFailure(
                        "${prefix}打开${step.platformLabel}失败：${it.javaClass.simpleName} ${it.message}",
                        "检查软件状态后重试"
                    )
                    return
                }
                waitForAssistantForeground(pkg, 0, onOk = {
                    emitRealtime("计划步骤完成：${step.platformLabel}已打开并确认前台", alsoLog = true)
                    advancePlanStep()
                }, onFail = { reason ->
                    executing = false
                    val prefix = planFailurePrefix()
                    assistantFailure(prefix + reason, "确认 ${step.platformLabel} 已打开后重试")
                })
            }
            PlanAction.SEARCH -> {
                planLastQuery = step.query
                assistantSearchDeferSubmit =
                    planSteps.getOrNull(planIndex + 1)?.action == PlanAction.SUBMIT_SEARCH
                assistantPlatformSearch(
                    step.platformLabel,
                    step.packageName,
                    step.platformLabel,
                    step.query,
                    openFirstResult = false,
                    commentAfterSearch = ""
                )
            }
            PlanAction.SUBMIT_SEARCH -> {
                // 简化链路第 3 步：点页面可见「搜索」按钮提交（无按钮才键盘回车）。
                assistantQuery = planLastQuery
                assistantOpenFirstResult = false
                executing = true
                assistantActive = true
                assistantKind = "PLATFORM_SEARCH"
                hidePanel()
                submitPlatformSearch()
            }
            PlanAction.OPEN_RESULT -> {
                assistantQuery = planLastQuery
                assistantOpenFirstResult = true
                assistantCommentAfterSearch = ""
                executing = true
                assistantActive = true
                assistantKind = "PLATFORM_SEARCH"
                hidePanel()
                val scan = scanWindows(executionExpectedPackage)
                reportWindowScan(scan)
                if (!scan.targetFound) {
                    val prefix = planFailurePrefix()
                    executing = false
                    platformSearchFail(
                        "${prefix}打开第${step.resultIndex}个结果前目标窗口不存在（${scan.selection.summary()}）",
                        "确认已在${step.platformLabel}搜索结果页后重试（不会改走百度搜索）"
                    )
                    return
                }
                val (outside, _) = collectVisibleTexts(executionExpectedPackage)
                val scored = SemanticControlMatcher.scoreSearchResults(outside, assistantQuery)
                val pickIndex = if (step.randomPick) {
                    val count = SearchResultPicker.cardCount(
                        scan.nodes, assistantQuery, displaySize().first, displaySize().second
                    ).coerceAtLeast(1)
                    (1..count).random().also {
                        emitRealtime("随机挑第 $it 个结果打开给你看，不会自动评论", alsoLog = true)
                    }
                } else {
                    step.resultIndex
                }
                if (step.topicKeyword.isNotBlank()) assistantQuery = step.topicKeyword
                if (step.randomPick) {
                    // 随机打开也进逐条确认：话题核对后等用户在总控下令。
                    sequentialActive = true
                    sequentialAwaitingUser = false
                    sequentialReturnToResults = false
                    sequentialIndex = 1
                    sequentialMax = 1
                    sequentialTopic = step.topicKeyword.ifBlank { planLastQuery }
                    sequentialPlatform = step.platformLabel.ifBlank { assistantPlatformLabel }
                    sequentialContents = listOfNotNull(
                        SimpleTaskStore.load(this)?.content?.takeIf { it.isNotBlank() }
                    )
                    sequentialCommented = 0; sequentialSkipped = 0
                    sequentialLiked = 0; sequentialFavorited = 0; sequentialAnalyzed = 0
                    sequentialPlanStep = step
                }
                openFirstSearchResult(
                    scan,
                    scored.count { it.score > 0 },
                    scored.size,
                    resultIndex = pickIndex
                )
            }
            PlanAction.SEQUENTIAL_COMMENT, PlanAction.SEQUENTIAL_REVIEW -> {
                sequentialActive = true
                sequentialAwaitingUser = false
                sequentialMax = step.sequentialMax.coerceIn(1, 20)
                val resume = sequentialResumeSnapshot
                sequentialIndex = resume?.resumeResultIndex() ?: 1
                sequentialSeenTitles = resume?.seenTitles?.toMutableList() ?: mutableListOf()
                sequentialSeenKeys = sequentialSeenTitles
                    .map { VideoDedupe.keyFromCard(it) }.toMutableSet()
                sequentialCommentedKeys = resume?.commentedKeys?.toMutableSet() ?: mutableSetOf()
                sequentialSeenKeys.addAll(sequentialCommentedKeys)
                sequentialResumeSnapshot = null
                sequentialContents = step.contents.ifEmpty {
                    listOfNotNull(step.content.takeIf { it.isNotBlank() })
                }
                sequentialContent = sequentialContents.firstOrNull().orEmpty()
                sequentialTopic = step.topicKeyword.ifBlank { planLastQuery }
                sequentialPlatform = step.platformLabel.ifBlank { assistantPlatformLabel }
                sequentialCommented = resume?.commented ?: 0
                sequentialSkipped = resume?.skipped ?: 0
                sequentialLiked = 0
                sequentialFavorited = 0
                sequentialAnalyzed = 0
                sequentialReturnToResults = true
                sequentialScrollAttempts = 0
                sequentialSortLabel = step.sortLabel
                sequentialOnlyVideo = step.onlyVideo
                sequentialOnlyImageText = step.onlyImageText
                sequentialPlanStep = step
                assistantQuery = sequentialTopic
                if (step.reviewNote.isNotBlank()) {
                    emitRealtime(step.reviewNote, alsoLog = true)
                }
                emitRealtime(
                    "依次打开检查开始：共看 $sequentialMax 条，逐个打开核对含" +
                        "「$sequentialTopic」话题，每条点悬浮窗大按钮「评论这条」确认，不用回总控",
                    alsoLog = true
                )
                if (sequentialSortLabel.isNotBlank()) {
                    applySearchSort(sequentialSortLabel, onDone = { openSequentialResult() },
                        onFail = { msg -> emitRealtime(msg, alsoLog = true); openSequentialResult() })
                } else {
                    openSequentialResult()
                }
            }
            PlanAction.COMMENT -> {
                // 话题门：搜索后评论前核对当前视频含搜索话题，不串台。
                if (planLastQuery.isNotBlank() && !sequentialActive) {
                    val (outside, _) = collectVisibleTexts(executionExpectedPackage)
                    val gate = TopicKeywordGate.check(planLastQuery, outside)
                    emitRealtime(gate.evidence, alsoLog = true)
                    if (!gate.matched) {
                        executing = false
                        val prefix = planFailurePrefix()
                        assistantFailure(
                            "${prefix}${gate.evidence}，已停止，未评论",
                            "确认打开的是含「$planLastQuery」话题的视频后重试"
                        )
                        return
                    }
                }
                if (step.platformLabel.isNotBlank()) {
                    executionExpectedPackage = step.packageName.ifBlank {
                        PlatformRegistry.packageFor(step.platformLabel)
                    }
                }
                startCommentOnCurrentPage(
                    step.platformLabel.ifBlank { assistantPlatformLabel },
                    step.content
                )
            }
            PlanAction.SEND_MESSAGE -> {
                // v5.8.5 TG/微信/QQ 发消息：完整走搜联系人→核对聊天页收件人→
                // 输入→发送→验证；验证成功才进下一步，收件人不符绝不发。
                executing = false
                assistantSendMessage(
                    step.platformLabel.ifBlank { assistantPlatformLabel },
                    step.recipient,
                    step.content
                )
            }
            PlanAction.LIKE, PlanAction.FAVORITE, PlanAction.SHARE -> {
                val role = when (step.action) {
                    PlanAction.LIKE -> SemanticRole.LIKE
                    PlanAction.FAVORITE -> SemanticRole.FAVORITE
                    else -> SemanticRole.SHARE
                }
                executing = true
                assistantActive = true
                hidePanel()
                awaitSemanticMatch(
                    roles = listOf(role),
                    expectedPackage = executionExpectedPackage,
                    platformLabel = step.platformLabel.ifBlank { assistantPlatformLabel },
                    maxAttempts = 20,
                    onFound = { candidate ->
                        if (role != SemanticRole.SHARE &&
                            ToggleVerification.stateOf(role, candidate) ==
                            ToggleVerification.State.ACTIVE
                        ) {
                            emitRealtime("计划步骤完成：这条本来就已${role.label}，没有重复点", alsoLog = true)
                            advancePlanStep()
                            return@awaitSemanticMatch
                        }
                        tapSemanticCandidate(candidate, onDone = {
                            mainHandler.postDelayed({
                                if (!executionCancelled) {
                                    if (role == SemanticRole.SHARE) {
                                        if (step.recipient.isBlank()) {
                                            val msg = "已打开分享，等待你说发给谁（例如 分享给张三）"
                                            emitRealtime(msg, alsoLog = true)
                                            AssistantResultStore.setResult(this, msg)
                                            advancePlanStep()
                                        } else {
                                            finishShare(step.recipient, wasAwaiting = false)
                                            advancePlanStep()
                                        }
                                    } else {
                                        val after = semanticRecognitionNow(
                                            executionExpectedPackage
                                        ).second.match(role)
                                        val (ok, msg) = ToggleVerification.verify(
                                            role, candidate, after
                                        )
                                        emitRealtime("计划步骤：$msg", alsoLog = true)
                                        if (ok) {
                                            advancePlanStep()
                                        } else {
                                            executing = false
                                            assistantFailure(
                                                planFailurePrefix() + msg,
                                                "确认在视频页后重试，或手动${role.label}"
                                            )
                                        }
                                    }
                                }
                            }, 900L)
                        }, onFail = { reason ->
                            executing = false
                            val prefix = planFailurePrefix()
                            assistantFailure(
                                "${prefix}${step.describe()}点击派发失败（实际=$reason）",
                                "确认在视频页后重试"
                            )
                        })
                    },
                    onFail = { reason ->
                        executing = false
                        val prefix = planFailurePrefix()
                        assistantFailure(
                            "${prefix}未识别到${step.describe()}按钮：$reason",
                            "打开视频页后说 识别按钮 查看候选"
                        )
                    }
                )
            }
            PlanAction.ANALYZE -> {
                val (outside, _) = collectVisibleTexts(executionExpectedPackage)
                val summary = VideoAnalysis.summarize(
                    outside, planLastQuery, sequentialTitle
                )
                emitRealtimeReport(summary)
                CoordStore.appendLog(this, summary.replace("\n", "；"))
                AssistantResultStore.setResult(this, summary)
                mainHandler.postDelayed({ if (!executionCancelled) advancePlanStep() }, 600L)
            }
            PlanAction.BACK -> {
                executing = true
                val ok = runCatching {
                    performGlobalAction(GLOBAL_ACTION_BACK)
                }.getOrDefault(false)
                emitRealtime("计划步骤：返回${if (ok) "已执行" else "执行失败"}", alsoLog = true)
                mainHandler.postDelayed({ if (!executionCancelled) advancePlanStep() }, 900L)
            }
            PlanAction.WAIT -> {
                executing = true
                emitRealtime("计划步骤：等待${step.waitSeconds}秒", alsoLog = true)
                mainHandler.postDelayed(
                    { if (!executionCancelled) advancePlanStep() },
                    step.waitSeconds * 1000L
                )
            }
        }
    }

    fun assistantBaiduSearch(query: String) {
        if (executing) {
            AssistantResultStore.setResult(this, "助手搜索失败：已有执行进行中；下一步：等当前执行结束或停止后重试")
            CoordStore.appendLog(this, "助手搜索被拒绝：已有执行进行中")
            return
        }
        val q = query.trim()
        assistantKind = "SEARCH"
        assistantQuery = q
        assistantPlatformLabel = "百度"
        assistantFallbackRoute = false
        if (q.isBlank()) {
            assistantActive = true
            assistantFailure("搜索内容为空", "输入搜索词后重试，例如 打开百度搜索天气")
            return
        }
        runCatching {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("assistant-search", q))
        }.onSuccess {
            CoordStore.appendLog(this, "助手搜索词已复制到剪贴板（打开百度前）")
        }.onFailure {
            CoordStore.appendLog(this, "助手搜索词复制到剪贴板失败：${it.javaClass.simpleName} ${it.message}")
        }
        val baiduPkg = "com.baidu.searchbox"
        executionExpectedPackage = baiduPkg
        val installed = InstalledApps.isInstalled(this, baiduPkg)
        val steps = CoordStore.loadSteps(this, CoordCategory.SEARCH, "百度")
        executing = true
        executionCancelled = false
        assistantActive = true
        executionPlatform = "百度"
        currentCategory = CoordCategory.SEARCH
        currentPlatform = "百度"
        hidePanel()
        updatePanelStatus()
        notifyState()
        if (installed && steps.isNotEmpty()) {
            statusLine = "助手执行中：百度搜索 $q"
            CoordStore.appendLog(this, "助手百度搜索已打开：百度App路由（$baiduPkg），搜索词=$q，搜索/百度点位 ${steps.size} 步")
            val intent = packageManager.getLaunchIntentForPackage(baiduPkg)
            if (intent == null) {
                executing = false
                assistantFailure("百度没有可启动入口（$baiduPkg）", "确认百度能从桌面打开，或清空搜索点位走网页回退")
                return
            }
            runCatching {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(intent)
            }.onFailure {
                executing = false
                assistantFailure("打开百度失败：${it.javaClass.simpleName} ${it.message}", "检查百度状态后重试")
                return
            }
            waitForAssistantForeground(baiduPkg, 0, onOk = {
                runStep(CoordCategory.SEARCH, "百度", steps, 0, 1, 1)
            }, onFail = { reason ->
                executing = false
                assistantFailure(reason, "确认百度已打开后重新搜索")
            })
        } else {
            assistantFallbackRoute = true
            val reason = if (!installed) "百度App未安装（$baiduPkg）" else "百度搜索窗口未标点（搜索/百度 点位为空）"
            val url = "https://www.baidu.com/s?wd=" + Uri.encode(q)
            statusLine = "助手执行中：网页回退搜索 $q"
            CoordStore.appendLog(this, "助手百度搜索已打开：网页回退路由，原因=$reason，地址=$url（未按百度App成功计）")
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            runCatching { startActivity(intent) }.onFailure {
                executing = false
                assistantFailure("网页回退打开失败：${it.javaClass.simpleName} ${it.message}", "检查浏览器和网络后重试")
                return
            }
            mainHandler.postDelayed({
                if (!executionCancelled) extractAssistantSearchResults(q, fallback = true)
            }, 3500L)
        }
    }

    // ---------------- 单服务语义识别（v5.8.0：多窗口，键盘打开也不丢目标窗口） ----------------
    private data class WindowScan(
        val descriptor: WindowDescriptor,
        val root: AccessibilityNodeInfo,
        val nodes: List<EmbeddedNodeSnapshot>
    )

    private data class MultiWindowScan(
        val selection: WindowSelection,
        val selected: WindowScan?,
        val textFallback: WindowScan?,
        val nodes: List<EmbeddedNodeSnapshot>
    ) {
        val targetRoot: AccessibilityNodeInfo? get() = selected?.root
        val textRoot: AccessibilityNodeInfo? get() = selected?.root ?: textFallback?.root
        val targetFound: Boolean get() = selection.targetFound
    }

    private fun defaultExpectedPackage(): String =
        if ((assistantActive || executing) && executionExpectedPackage.isNotBlank()) {
            executionExpectedPackage
        } else {
            ""
        }

    private fun collectSemanticNodes(root: AccessibilityNodeInfo): List<EmbeddedNodeSnapshot> {
        val result = mutableListOf<EmbeddedNodeSnapshot>()
        var visited = 0

        fun collect(
            node: AccessibilityNodeInfo,
            parent: EmbeddedNodeSnapshot?,
            depth: Int
        ): EmbeddedNodeSnapshot? {
            if (visited >= 1200 || depth > 40) return null
            visited++
            val bounds = Rect()
            node.getBoundsInScreen(bounds)
            val isPassword = runCatching { node.isPassword }.getOrDefault(false)
            val provisional = EmbeddedNodeSnapshot(
                text = if (isPassword) "" else node.text?.toString()?.trim().orEmpty(),
                contentDescription = node.contentDescription?.toString()?.trim().orEmpty(),
                hintText = if (Build.VERSION.SDK_INT >= 26) {
                    node.hintText?.toString()?.trim().orEmpty()
                } else {
                    ""
                },
                className = node.className?.toString().orEmpty(),
                isEditable = node.isEditable,
                isPassword = isPassword,
                isFocused = node.isFocused,
                isClickable = node.isClickable,
                left = bounds.left,
                top = bounds.top,
                right = bounds.right,
                bottom = bounds.bottom,
                parentClickable = parent?.isClickable == true,
                parentLeft = parent?.left ?: 0,
                parentTop = parent?.top ?: 0,
                parentRight = parent?.right ?: 0,
                parentBottom = parent?.bottom ?: 0,
                viewIdResourceName = node.viewIdResourceName?.trim().orEmpty(),
                packageName = node.packageName?.toString().orEmpty(),
                isSelected = node.isSelected,
                isCheckable = node.isCheckable,
                isChecked = node.isChecked,
                isEnabled = node.isEnabled,
                isVisibleToUser = node.isVisibleToUser,
                parentText = parent?.text.orEmpty(),
                parentContentDescription = parent?.contentDescription.orEmpty(),
                parentViewIdResourceName = parent?.viewIdResourceName.orEmpty()
            )
            val children = mutableListOf<EmbeddedNodeSnapshot>()
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                collect(child, provisional, depth + 1)?.let { children += it }
            }
            val childText = children
                .flatMap { listOf(it.text, it.childText) }
                .map { it.trim() }
                .filter { it.isNotBlank() }
                .distinct()
                .take(8)
                .joinToString(" ")
                .take(240)
            val childDesc = children
                .flatMap { listOf(it.contentDescription, it.childContentDescription) }
                .map { it.trim() }
                .filter { it.isNotBlank() }
                .distinct()
                .take(8)
                .joinToString(" ")
                .take(240)
            val snapshot = provisional.copy(
                childText = childText,
                childContentDescription = childDesc
            )
            result += snapshot
            return snapshot
        }

        collect(root, null, 0)
        return result
    }

    /**
     * 枚举所有交互窗口。键盘是独立的输入法窗口时，仍按包名找到后面的
     * 目标应用窗口；只有目标窗口节点参与输入/发送识别，键盘节点不冒充。
     */
    private fun scanWindows(expectedPackage: String = defaultExpectedPackage()): MultiWindowScan {
        val activeRoot = runCatching { rootInActiveWindow }.getOrNull()
        val activePackage = activeRoot?.packageName?.toString().orEmpty()
            .ifBlank { lastForegroundPackage }
        val rawWindows = runCatching { windows }.getOrDefault(emptyList())
        val scans = mutableListOf<WindowScan>()
        var droppedWindowCount = 0
        rawWindows.forEachIndexed { index, window ->
            val root = runCatching { window.root }.getOrNull()
            if (root == null) {
                // v5.8.3：键盘关闭后目标应用窗口 root 可能瞬时为空被丢弃，
                // 计数进诊断，并靠活动根窗口回退补上。
                droppedWindowCount++
                return@forEachIndexed
            }
            val bounds = Rect()
            runCatching { window.getBoundsInScreen(bounds) }
            val descriptor = WindowDescriptor(
                index = index,
                packageName = root.packageName?.toString().orEmpty(),
                type = runCatching { window.type }.getOrDefault(WindowDescriptor.TYPE_APPLICATION),
                layer = runCatching { window.layer }.getOrDefault(0),
                isActive = runCatching { window.isActive }.getOrDefault(false),
                isFocused = runCatching { window.isFocused }.getOrDefault(false),
                left = bounds.left,
                top = bounds.top,
                right = bounds.right,
                bottom = bounds.bottom
            )
            scans += WindowScan(descriptor, root, collectSemanticNodes(root))
        }
        if (scans.isEmpty() && activeRoot != null) {
            val bounds = Rect()
            activeRoot.getBoundsInScreen(bounds)
            val descriptor = WindowDescriptor(
                index = 0,
                packageName = activePackage,
                type = WindowDescriptor.TYPE_APPLICATION,
                layer = 0,
                isActive = true,
                isFocused = true,
                left = bounds.left,
                top = bounds.top,
                right = bounds.right,
                bottom = bounds.bottom
            )
            scans += WindowScan(descriptor, activeRoot, collectSemanticNodes(activeRoot))
        }
        val selection = MultiWindowRecognition.select(
            windows = scans.map { it.descriptor },
            activePackage = activePackage,
            expectedPackage = expectedPackage,
            ownPackage = packageName,
            droppedWindowCount = droppedWindowCount
        )
        val selected = scans.firstOrNull { it.descriptor.index == selection.selectedIndex }
            ?: if (selection.fromActiveRoot && activeRoot != null) {
                val descriptor = selection.windows
                    .first { it.index == MultiWindowRecognition.ACTIVE_ROOT_INDEX }
                WindowScan(descriptor, activeRoot, collectSemanticNodes(activeRoot))
            } else {
                null
            }
        val textFallback = scans
            .filter {
                it.descriptor.packageName.isNotBlank() &&
                    it.descriptor.packageName != packageName &&
                    !it.descriptor.isInputMethod &&
                    it.descriptor.type != WindowDescriptor.TYPE_ACCESSIBILITY_OVERLAY
            }
            .maxWithOrNull(
                compareBy<WindowScan> { if (it.descriptor.isApplication) 1 else 0 }
                    .thenBy { if (it.descriptor.isFocused) 1 else 0 }
                    .thenBy { if (it.descriptor.isActive) 1 else 0 }
                    .thenBy { it.descriptor.layer }
                    .thenBy { it.descriptor.area }
            )
        val nodes = if (expectedPackage.isBlank() || selection.targetFound) {
            selected?.nodes.orEmpty()
        } else {
            emptyList()
        }
        return MultiWindowScan(selection, selected, textFallback, nodes)
    }

    private fun reportWindowScan(scan: MultiWindowScan, force: Boolean = false) {
        val summary = scan.selection.summary()
        if (!force && summary == lastWindowSummary) return
        lastWindowSummary = summary
        emitRealtime("窗口状态：$summary", alsoLog = true)
    }

    private fun semanticRecognitionNow(
        expectedPackage: String = defaultExpectedPackage()
    ): Triple<MultiWindowScan, SemanticRecognition, Pair<Int, Int>> {
        val scan = scanWindows(expectedPackage)
        val size = displaySize()
        val recognition = SemanticControlMatcher.recognize(
            scan.nodes,
            size.first,
            size.second,
            scan.selection.selectedPackage
        )
        return Triple(scan, recognition, size)
    }

    private fun saveInputSendDiagnostic(
        roleLabel: String,
        scan: MultiWindowScan,
        recognition: SemanticRecognition,
        size: Pair<Int, Int>
    ): String {
        val diagnostic = MultiWindowRecognition.composerDiagnostic(
            selection = scan.selection,
            nodes = scan.nodes,
            recognition = recognition,
            screenWidth = size.first,
            screenHeight = size.second,
            roleLabel = roleLabel,
            extraState = commentInputDiagnosticState
        )
        CoordStore.saveLastRecognitionDiagnostic(this, diagnostic)
        CoordStore.appendLog(this, diagnostic)
        emitRealtimeReport(diagnostic)
        return diagnostic
    }

    /** “识别按钮”证明命令：只报告目标窗口识别结果，绝不点击。 */
    /** 一键内部反馈：生成/复制/保存反馈包，并打开分享入口暂存进 Muse。 */
    fun sendFeedbackToMuse(source: String = "悬浮窗按钮"): String {
        emitRealtime("正在生成反馈包：检查、队列、最近失败、诊断和日志")
        val result = runCatching { FeedbackChannel.send(this, source) }
            .getOrElse {
                val text = "反馈包生成失败：${it.javaClass.simpleName} ${it.message}；下一步：到总控说 反馈给Muse 重试"
                emitRealtime(text, alsoLog = true)
                AssistantResultStore.setResult(this, text)
                return text
            }
        CoordStore.appendLog(this, "反馈通道：${result.message}（来源=$source）")
        AssistantResultStore.setResult(this, result.message)
        emitRealtime(result.message, alsoLog = true)
        return result.message
    }

    fun recognizeButtonsReport(): String {
        if (executing) {
            val text = "识别按钮未执行：已有任务执行中，未点击任何按钮；下一步：等当前任务结束后再识别"
            CoordStore.appendLog(this, text)
            AssistantResultStore.setResult(this, text)
            emitRealtime("识别失败：按钮，原因=已有任务执行中；下一步：等当前任务结束后再识别")
            return text
        }
        emitRealtime(RealtimeStatusFormatter.recognizing("搜索/点赞/评论/输入栏/收藏/分享/发送"))
        val (scan, recognition, size) = semanticRecognitionNow(expectedPackage = "")
        reportWindowScan(scan, force = true)
        val selectedPackage = scan.selection.selectedPackage
        val report = if (selectedPackage.isBlank() || selectedPackage == packageName) {
            "单服务识别结果（未点击任何按钮）：${scan.selection.summary()}；" +
                "${scan.selection.windowListText()}；看不到目标平台页面；" +
                "下一步：打开抖音/快手视频页，点悬浮窗里的“识别按钮”。" +
                "识别由自动化屏幕控制单服务完成，无需响应器、无需标点。"
        } else {
            buildString {
                appendLine("窗口状态：${scan.selection.summary()}")
                appendLine(scan.selection.windowListText())
                append(
                    SemanticControlMatcher.recognitionReport(
                        recognition, selectedPackage, size.first, size.second
                    )
                )
                if (recognition.match(SemanticRole.INPUT) == null ||
                    recognition.match(SemanticRole.SEND) == null
                ) {
                    appendLine()
                    append(
                        MultiWindowRecognition.composerDiagnostic(
                            scan.selection, scan.nodes, recognition,
                            size.first, size.second, "输入框/发送"
                        )
                    )
                }
            }
        }
        CoordStore.appendLog(this, report.replace("\n", "；").take(5000))
        AssistantResultStore.setResult(this, report)
        emitRealtimeReport(report)
        statusLine = "识别按钮完成：完整候选已显示在悬浮窗（未点击）"
        updatePanelStatus()
        notifyState()
        return report
    }

    private fun semanticFailureDetail(
        roles: List<SemanticRole>,
        recognition: SemanticRecognition,
        screenWidth: Int,
        screenHeight: Int
    ): String {
        val candidates = roles.flatMap { recognition.candidatesFor(it) }
            .sortedByDescending { it.score }
            .take(4)
        val candidateText = if (candidates.isEmpty()) {
            "候选=无"
        } else {
            "候选=" + candidates.joinToString("；") { it.describe(screenWidth, screenHeight) }
        }
        val notes = recognition.notes.distinct().take(3).joinToString("；")
        return candidateText + if (notes.isBlank()) "" else "；说明=$notes"
    }

    /**
     * 轮询等待语义角色出现。键盘窗口成为活动窗口时，只要目标应用窗口
     * 还在，就继续在目标窗口里找输入框/发送键，不判平台错误。
     */
    private fun awaitSemanticMatch(
        roles: List<SemanticRole>,
        expectedPackage: String,
        platformLabel: String,
        attempt: Int = 0,
        maxAttempts: Int = 32,
        onFound: (SemanticCandidate) -> Unit,
        onFail: (String) -> Unit
    ) {
        if (executionCancelled) return
        if (attempt == 0) {
            emitRealtime(RealtimeStatusFormatter.recognizing(roles.joinToString("/") { it.label }))
        }
        val (scan, recognition, size) = semanticRecognitionNow(expectedPackage)
        reportWindowScan(scan)
        if (scan.targetFound) {
            val priorityMatch = roles.firstNotNullOfOrNull { recognition.match(it) }
            val priorityIndex = priorityMatch?.let { roles.indexOf(it.role) } ?: -1
            if (priorityMatch != null && (priorityIndex == 0 || attempt >= 4 || attempt >= maxAttempts)) {
                CoordStore.appendLog(
                    this,
                    "单服务已识别：平台=$platformLabel ${scan.selection.summary()} " +
                        priorityMatch.describe(size.first, size.second)
                )
                emitRecognitionSuccess(priorityMatch)
                onFound(priorityMatch)
                return
            }
        }
        if (attempt >= maxAttempts) {
            val detail = semanticFailureDetail(roles, recognition, size.first, size.second)
            val diagnostic = if (roles.any {
                    it in setOf(
                        SemanticRole.INPUT, SemanticRole.COMMENT_INPUT,
                        SemanticRole.SEND, SemanticRole.SEARCH_INPUT
                    )
                }
            ) {
                saveInputSendDiagnostic(
                    roles.joinToString("/") { it.label }, scan, recognition, size
                )
            } else {
                ""
            }
            val reason = "平台=$platformLabel，期望包名=$expectedPackage，" +
                "${scan.selection.summary()}，$detail" +
                if (diagnostic.isBlank()) "" else "；$diagnostic"
            emitRecognitionFailure(roles.joinToString("/") { it.label }, reason)
            onFail("单服务未识别到${roles.joinToString("/") { it.label }}：$reason")
            return
        }
        mainHandler.postDelayed({
            awaitSemanticMatch(roles, expectedPackage, platformLabel, attempt + 1, maxAttempts, onFound, onFail)
        }, 250L)
    }

    private fun tapSemanticCandidate(
        candidate: SemanticCandidate,
        onDone: () -> Unit,
        onFail: (String) -> Unit,
        shouldRetry: () -> Boolean = { true }
    ) {
        val node = candidate.node
        tapAtPoint(
            (node.tapLeft + node.tapRight) / 2f,
            (node.tapTop + node.tapBottom) / 2f,
            label = candidate.role.label,
            recognizedAs = "${candidate.role.label} ${candidate.confidencePercent}% 证据=${candidate.evidence}",
            onDone = onDone,
            onFail = onFail,
            shouldRetry = shouldRetry
        )
    }

    // ---------------- 页面状态机（v5.8.2） ----------------
    private fun detectPageStateNow(
        expectedPackage: String = executionExpectedPackage
    ): PageStateResult {
        val (scan, recognition, size) = semanticRecognitionNow(expectedPackage)
        return PageStateDetector.detect(
            scan.nodes, recognition, size.first, size.second,
            scan.selection.keyboardPresent, assistantQuery
        )
    }

    /**
     * 等页面稳定并到达期望状态：节点树签名连续两次相同，或期望控件已出现。
     * 超时报告当前页面/期望页面/键盘状态，不盲点下一步。
     */
    private fun awaitPageSettle(
        expectedStates: Set<PageState>,
        expectedLabel: String,
        attempt: Int = 0,
        lastSignature: Int = Int.MIN_VALUE,
        maxAttempts: Int = 16,
        reportFailure: Boolean = true,
        onOk: (PageStateResult) -> Unit,
        onFail: (PageStateResult) -> Unit
    ) {
        if (executionCancelled) return
        val (scan, recognition, size) = semanticRecognitionNow(executionExpectedPackage)
        reportWindowScan(scan)
        val state = PageStateDetector.detect(
            scan.nodes, recognition, size.first, size.second,
            scan.selection.keyboardPresent, assistantQuery
        )
        val signature = PageStateDetector.signature(scan.nodes)
        if (attempt == 0) {
            emitRealtime(
                "页面状态：${state.describe(expectedLabel)}；等待页面稳定",
                alsoLog = true
            )
        }
        val inExpected = state.state in expectedStates
        val stable = signature == lastSignature
        if (scan.targetFound && inExpected && (stable || attempt >= 3)) {
            lastPageTransition = "已到达${state.state.label}（期望=$expectedLabel）"
            emitRealtime(
                "页面转场成功：${state.describe(expectedLabel)}",
                alsoLog = true
            )
            onOk(state)
            return
        }
        if (attempt >= maxAttempts) {
            lastPageTransition = "转场超时：${state.describe(expectedLabel)}"
            if (reportFailure) {
                emitRealtime(
                    "页面转场失败：${state.describe(expectedLabel)}；上次转场=$lastPageTransition",
                    alsoLog = true
                )
            }
            onFail(state)
            return
        }
        mainHandler.postDelayed({
            awaitPageSettle(
                expectedStates, expectedLabel, attempt + 1, signature,
                maxAttempts, reportFailure, onOk, onFail
            )
        }, 300L)
    }

    // ---------------- 平台内搜索（v5.7.7：识别平台后进该平台搜索，绝不跳百度） ----------------
    private fun platformSearchFail(reason: String, nextStep: String) {
        val planPrefix = planFailurePrefix()
        executing = false
        commentTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        commentTimeoutRunnable = null
        commentPendingStep = ""
        val actual = currentForegroundPackage().ifBlank { "未知" }
        val text = planPrefix + "平台搜索失败：平台=$assistantPlatformLabel，期望包名=$executionExpectedPackage，" +
            "实际前台=$actual，原因=$reason；下一步：$nextStep"
        CoordStore.appendLog(this, text)
        AssistantResultStore.setResult(this, text)
        emitRealtime("识别失败：平台搜索，原因=$reason；下一步：$nextStep")
        statusLine = text.take(60)
        assistantActive = false
        assistantKind = ""
        updatePanelStatus()
        notifyState()
    }

    fun assistantPlatformSearch(
        platformLabel: String,
        packageName: String?,
        appName: String,
        query: String,
        openFirstResult: Boolean = false,
        commentAfterSearch: String = ""
    ) {
        if (executing) {
            AssistantResultStore.setResult(this, "平台搜索失败：已有执行进行中；下一步：等当前执行结束或停止后重试")
            CoordStore.appendLog(this, "平台搜索被拒绝：已有执行进行中")
            return
        }
        val q = query.trim()
        val pkg = packageName?.takeIf { it.isNotBlank() } ?: PlatformRegistry.packageFor(platformLabel)
        assistantKind = "PLATFORM_SEARCH"
        assistantPlatformLabel = platformLabel
        assistantQuery = q
        assistantOpenFirstResult = openFirstResult || commentAfterSearch.isNotBlank()
        assistantCommentAfterSearch = commentAfterSearch.trim()
        searchEntryRetryUsed = false
        executionExpectedPackage = pkg
        assistantActive = true
        if (q.isBlank()) {
            platformSearchFail("搜索内容为空", "补齐搜索词后重试，例如 打开${appName}搜索天气")
            return
        }
        if (pkg.isBlank()) {
            platformSearchFail("平台未内置：$platformLabel", "换一个已内置平台或已安装软件重试")
            return
        }
        if (!InstalledApps.isInstalled(this, pkg)) {
            platformSearchFail("$appName 未安装", "安装 $appName 后重试")
            return
        }
        // v5.7.8 单服务识别：只靠自动化屏幕控制，不要求响应器。
        val intent = packageManager.getLaunchIntentForPackage(pkg)
        if (intent == null) {
            platformSearchFail("$appName 没有可启动入口", "确认 $appName 能从桌面打开后重试")
            return
        }
        executing = true
        executionCancelled = false
        executionPlatform = platformLabel
        statusLine = "助手执行中：$appName 内搜索 $q"
        CoordStore.appendLog(this, "平台搜索开始：平台=$platformLabel（$pkg）搜索词=$q")
        emitRealtime(
            "正在执行：打开$appName，在平台内搜索「$q」" +
                (if (openFirstResult) "，然后点击第一个搜索结果" else "") +
                "（不会改走百度搜索）"
        )
        hidePanel()
        updatePanelStatus()
        notifyState()
        runCatching {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(intent)
        }.onFailure {
            platformSearchFail("打开 $appName 失败：${it.javaClass.simpleName} ${it.message}", "检查软件状态后重试")
            return
        }
        waitForAssistantForeground(pkg, 0, onOk = {
            mainHandler.postDelayed({
                if (!executionCancelled) requestPlatformSearchEntry()
            }, 900L)
        }, onFail = { reason ->
            platformSearchFail(reason, "确认 $appName 已打开到主页面后重试")
        })
    }

    private fun requestPlatformSearchEntry() {
        if (executionCancelled) return
        statusLine = "助手执行中：单服务识别${assistantPlatformLabel}搜索入口"
        updatePanelStatus()
        notifyState()
        awaitSemanticMatch(
            roles = listOf(SemanticRole.SEARCH_INPUT, SemanticRole.SEARCH_ENTRY),
            expectedPackage = executionExpectedPackage,
            platformLabel = assistantPlatformLabel,
            onFound = { candidate -> onPlatformSearchCandidate(candidate) },
            onFail = { reason ->
                platformSearchFail(
                    reason,
                    "把 $assistantPlatformLabel 打开到带搜索框/放大镜的主页面后重试；先说 识别按钮 看候选（不会改走百度搜索）"
                )
            }
        )
    }

    private fun onPlatformSearchCandidate(candidate: SemanticCandidate) {
        if (executionCancelled) return
        CoordStore.appendLog(
            this,
            "平台搜索入口已识别：${candidate.role.label} 证据=${candidate.evidence} 置信度=${candidate.confidencePercent}%"
        )
        tapSemanticCandidate(candidate, onDone = {
            verifyPlatformSearchOpened(candidate, attempt = 0)
        }, onFail = { reason ->
            platformSearchFail("搜索入口点击派发失败（实际=$reason）", "处理后重试（不会改走百度搜索）")
        })
    }

    /** 搜索入口点击后必须验证搜索页真的打开：顶部搜索框或键盘+获焦输入框。 */
    private fun verifyPlatformSearchOpened(firstCandidate: SemanticCandidate, attempt: Int) {
        if (executionCancelled) return
        val (scan, recognition, size) = semanticRecognitionNow(executionExpectedPackage)
        reportWindowScan(scan)
        val focused = findEditableNode(executionExpectedPackage)
        val focusedTopFraction = focused?.takeIf { it.isFocused }?.let { node ->
            val bounds = Rect()
            node.getBoundsInScreen(bounds)
            if (size.second > 0 && !bounds.isEmpty) {
                bounds.exactCenterY() / size.second
            } else {
                null
            }
        }
        val topSearchInput = recognition.candidatesFor(SemanticRole.SEARCH_INPUT)
            .any { it.score >= SemanticControlMatcher.ACCEPT_SCORE &&
                size.second > 0 &&
                (it.node.tapTop + it.node.tapBottom) / 2f / size.second <= 0.40f }
        val opened = scan.targetFound && SearchPageGate.isSearchPageOpened(
            topSearchInput = topSearchInput,
            focusedEditableTopFraction = focusedTopFraction,
            keyboardPresent = scan.selection.keyboardPresent,
            anyFocusedEditable = focused?.isFocused == true
        )
        if (opened) {
            emitRealtime(
                "页面已变化：$assistantPlatformLabel 搜索页已打开" +
                    "（顶部搜索框=$topSearchInput，键盘窗口=" +
                    "${if (scan.selection.keyboardPresent) "已打开" else "未打开"}，" +
                    "获焦输入框=${if (focused?.isFocused == true) "有" else "无"}）",
                alsoLog = true
            )
            mainHandler.postDelayed({
                if (!executionCancelled) writePlatformSearchQuery(retriedAfterInputTap = false)
            }, 350L)
            return
        }
        if (attempt < 8) {
            mainHandler.postDelayed({
                verifyPlatformSearchOpened(firstCandidate, attempt + 1)
            }, 250L)
            return
        }
        // 搜索页未打开：换一个不同位置的搜索入口候选重试一次。
        if (!searchEntryRetryUsed) {
            searchEntryRetryUsed = true
            val alternate = recognition.candidatesFor(SemanticRole.SEARCH_ENTRY)
                .filter { it.score >= SemanticControlMatcher.ACCEPT_SCORE }
                .firstOrNull { alt ->
                    val dx = kotlin.math.abs(
                        (alt.node.tapLeft + alt.node.tapRight) -
                            (firstCandidate.node.tapLeft + firstCandidate.node.tapRight)
                    )
                    val dy = kotlin.math.abs(
                        (alt.node.tapTop + alt.node.tapBottom) -
                            (firstCandidate.node.tapTop + firstCandidate.node.tapBottom)
                    )
                    dx > size.first / 10 || dy > size.second / 10
                }
            if (alternate != null) {
                emitRealtime(
                    "搜索页未打开，换备用搜索入口重试：证据=${alternate.evidence}",
                    alsoLog = true
                )
                tapSemanticCandidate(alternate, onDone = {
                    verifyPlatformSearchOpened(alternate, attempt = 0)
                }, onFail = { reason ->
                    platformSearchFail(
                        "备用搜索入口点击派发失败（实际=$reason）",
                        "手动点 $assistantPlatformLabel 的搜索图标后重试（不会改走百度搜索）"
                    )
                })
                return
            }
        }
        // 语义搜索框没认出但目标窗口已有获焦输入框：直接写入并回读，不先判失败。
        if (scan.targetFound && focused != null && focused.isFocused) {
            emitRealtime(
                "搜索框语义候选未确认，但目标窗口已有获焦输入框，直接写入搜索词并回读",
                alsoLog = true
            )
            writePlatformSearchQuery(retriedAfterInputTap = true)
            return
        }
        val diagnostic = saveInputSendDiagnostic(
            "搜索输入框/输入框", scan, recognition, size
        )
        platformSearchFail(
            "搜索入口点击后搜索页未打开（期望=顶部搜索框/键盘打开，实际=" +
                "${scan.selection.summary()}，获焦输入框=" +
                "${if (focused?.isFocused == true) "有" else "无"}）；$diagnostic",
            "手动点 $assistantPlatformLabel 的搜索图标打开搜索页后重试（不会改走百度搜索）"
        )
    }

    private fun writePlatformSearchQuery(retriedAfterInputTap: Boolean) {
        if (executionCancelled) return
        emitRealtime("正在输入：$assistantPlatformLabel 搜索词「$assistantQuery」")
        writeTextVerified(assistantQuery, 0, onOk = {
            CoordStore.appendLog(this, "平台搜索输入已确认：平台=$assistantPlatformLabel 搜索词=$assistantQuery")
            emitRealtime(RealtimeStatusFormatter.inputWritten("$assistantPlatformLabel 搜索框", assistantQuery))
            if (assistantSearchDeferSubmit && planActive) {
                assistantSearchDeferSubmit = false
                emitRealtime(
                    "计划步骤完成：搜索词「$assistantQuery」已输入，下一步点击「搜索」",
                    alsoLog = true
                )
                advancePlanStep()
            } else {
                submitPlatformSearch()
            }
        }, onFail = { actual ->
            emitRealtime(RealtimeStatusFormatter.inputFailure("$assistantPlatformLabel 搜索框", assistantQuery, actual))
            if (!retriedAfterInputTap) {
                awaitSemanticMatch(
                    roles = listOf(SemanticRole.SEARCH_INPUT, SemanticRole.INPUT),
                    expectedPackage = executionExpectedPackage,
                    platformLabel = assistantPlatformLabel,
                    maxAttempts = 12,
                    onFound = { input ->
                        tapSemanticCandidate(input, onDone = {
                            mainHandler.postDelayed({
                                if (!executionCancelled) writePlatformSearchQuery(retriedAfterInputTap = true)
                            }, 500L)
                        }, onFail = { reason ->
                            platformSearchFail(
                                "搜索输入框点击派发失败（实际=$reason，输入框=$actual）",
                                "手动点 $assistantPlatformLabel 的搜索框后重试（不会改走百度搜索）"
                            )
                        })
                    },
                    onFail = { reason ->
                        platformSearchFail(
                            "搜索词未写入输入框（期望=$assistantQuery，实际输入框=$actual）；$reason",
                            "手动点 $assistantPlatformLabel 的搜索框后重试（不会改走百度搜索）"
                        )
                    }
                )
            } else {
                platformSearchFail(
                    "搜索词未写入输入框（期望=$assistantQuery，实际输入框=$actual，可见=${visibleOutsideSample()}）",
                    "手动点 $assistantPlatformLabel 的搜索框后重试（不会改走百度搜索）"
                )
            }
        })
    }

    private fun submitPlatformSearch() {
        if (executionCancelled) return
        searchVideoTabClicked = false
        val afterSubmit: () -> Unit = {
            mainHandler.postDelayed({
                if (!executionCancelled) reportPlatformSearchResult()
            }, 2500L)
        }
        awaitSemanticMatch(
            roles = listOf(SemanticRole.SEARCH_SUBMIT),
            expectedPackage = executionExpectedPackage,
            platformLabel = assistantPlatformLabel,
            maxAttempts = 8,
            onFound = { submit ->
                CoordStore.appendLog(
                    this,
                    "平台搜索提交：点击页面可见「搜索」按钮，证据=${submit.evidence} 置信度=${submit.confidencePercent}%"
                )
                emitRealtime("正在点击页面上的「搜索」按钮提交", alsoLog = true)
                setOverlaysTouchable(false)
                tapSemanticCandidate(submit, onDone = {
                    setOverlaysTouchable(true)
                    emitRealtime("已点击「搜索」按钮，等待搜索结果页", alsoLog = true)
                    afterSubmit()
                }, onFail = { reason ->
                    setOverlaysTouchable(true)
                    platformSearchFail("搜索按钮点击派发失败（实际=$reason）", "手动点搜索按钮查看结果")
                })
            },
            onFail = { reason ->
                // v5.8.6：改用回车前先记录顶部候选，证明页面确实无可见搜索按钮。
                val (scan, recognition, size) = semanticRecognitionNow(executionExpectedPackage)
                val diagnostic = saveInputSendDiagnostic(
                    "搜索提交按钮", scan, recognition, size
                )
                CoordStore.appendLog(
                    this,
                    "搜索提交按钮未识别：$reason；$diagnostic"
                )
                emitRealtime(
                    "页面顶部未找到「搜索」按钮，顶部候选已记入反馈包，改用键盘回车",
                    alsoLog = true
                )
                val editable = findEditableNode()
                val imeOk = editable != null && Build.VERSION.SDK_INT >= 30 &&
                    runCatching {
                        editable.performAction(
                            AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id
                        )
                    }.getOrDefault(false)
                if (imeOk) {
                    CoordStore.appendLog(this, "平台搜索提交：页面无可见「搜索」按钮，改用 IME 回车")
                    emitRealtime("已提交搜索：页面无可见「搜索」按钮，已用键盘回车")
                } else {
                    CoordStore.appendLog(this, "平台搜索提交：无搜索按钮且 IME 回车不可用，按输入后即时结果读取")
                    emitRealtime("搜索提交未确认：无搜索按钮且键盘回车不可用，正在读取即时结果")
                }
                afterSubmit()
            }
        )
    }

    private fun reportPlatformSearchResult(attempt: Int = 0) {
        if (executionCancelled) return
        val scan = scanWindows(executionExpectedPackage)
        reportWindowScan(scan)
        val actual = scan.selection.activePackage.ifBlank { "未知" }
        val (outside, _) = collectVisibleTexts(executionExpectedPackage)
        val scored = SemanticControlMatcher.scoreSearchResults(outside, assistantQuery)
        if (!scan.targetFound) {
            // v5.8.3：提交后页面转场期间窗口枚举可能瞬时漏检，先短重试再判失败。
            if (attempt < 6) {
                emitRealtime(
                    "搜索后目标窗口暂未确认，正在重试扫描（第${attempt + 1}次，${scan.selection.summary()}）",
                    alsoLog = true
                )
                mainHandler.postDelayed({
                    if (!executionCancelled) reportPlatformSearchResult(attempt + 1)
                }, 400L)
                return
            }
            platformSearchFail(
                "搜索后目标窗口不存在（期望=$executionExpectedPackage，${scan.selection.summary()}；" +
                    "${scan.selection.windowListText()}）",
                "确认 $assistantPlatformLabel 页面状态后重试（不会改走百度搜索）"
            )
            return
        }
        val pageState = PageStateDetector.detect(
            scan.nodes,
            SemanticControlMatcher.recognize(
                scan.nodes, displaySize().first, displaySize().second,
                scan.selection.selectedPackage
            ),
            displaySize().first, displaySize().second,
            scan.selection.keyboardPresent, assistantQuery
        )
        emitRealtime(
            "页面状态：${pageState.describe("搜索结果页")}",
            alsoLog = true
        )
        // v5.8.6 严格结果页门：键盘打开/只有建议行 = 搜索建议页，
        // 不是结果页，建议命中不计条数。等真结果页（键盘关闭+分类
        // 标签+结果卡信号）出现才继续；超时 plain 报告当前页面。
        if (pageState.state != PageState.SEARCH_RESULTS) {
            if (attempt < 10) {
                emitRealtime(
                    "等待真搜索结果页（第${attempt + 1}次检查）：${pageState.describe("搜索结果页")}",
                    alsoLog = true
                )
                mainHandler.postDelayed({
                    if (!executionCancelled) reportPlatformSearchResult(attempt + 1)
                }, 800L)
                return
            }
            // 超时仍是建议页且要打开第一条：点建议行进入结果页，
            // 点后重新走严格结果页门，不把建议行冒充结果。
            if ((assistantOpenFirstResult || planActive) &&
                pageState.state == PageState.SEARCH_PAGE
            ) {
                openFirstSearchResult(scan, 0, 0)
                return
            }
            val diagnostic = saveInputSendDiagnostic(
                "搜索结果页", scan,
                SemanticControlMatcher.recognize(
                    scan.nodes, displaySize().first, displaySize().second,
                    scan.selection.selectedPackage
                ),
                displaySize()
            )
            platformSearchFail(
                "搜索结果页未确认（${pageState.describe("搜索结果页")}，" +
                    "实际前台=$actual，建议行不算结果）；$diagnostic",
                "确认搜索已提交、结果页加载完成后重试（不会改走百度搜索）"
            )
            return
        }
        // v5.9.0：结果页确认后先点「视频」标签确保是视频结果，再选卡。
        if (!searchVideoTabClicked) {
            searchVideoTabClicked = true
            val size = displaySize()
            val videoTab = scan.nodes.firstOrNull { node ->
                node.isVisibleToUser && node.hasBounds && size.second > 0 &&
                    (node.text.trim() == "视频" || node.contentDescription.trim() == "视频") &&
                    (node.tapTop + node.tapBottom) / 2f / size.second <= 0.22f
            }
            if (videoTab != null) {
                emitRealtime("已确认搜索结果页，正在点击「视频」标签看视频结果", alsoLog = true)
                setOverlaysTouchable(false)
                tapAtPoint(
                    (videoTab.tapLeft + videoTab.tapRight) / 2f,
                    (videoTab.tapTop + videoTab.tapBottom) / 2f,
                    label = "视频标签",
                    recognizedAs = "搜索结果页顶部分类标签「视频」",
                    onDone = {
                        setOverlaysTouchable(true)
                        // v5.9.1 真机：点完「视频」标签后不能没下文，
                        // 立即报状态，短等页面稳定就重新扫描选卡。
                        emitRealtime(
                            "已点「视频」标签，正在等视频结果加载、找第一条视频…",
                            alsoLog = true
                        )
                        mainHandler.postDelayed({
                            if (!executionCancelled) reportPlatformSearchResult(0)
                        }, 900L)
                    },
                    onFail = { reason ->
                        setOverlaysTouchable(true)
                        emitRealtime("「视频」标签点击未派发（$reason），按当前结果页继续", alsoLog = true)
                        reportPlatformSearchResult(0)
                    }
                )
                return
            }
            emitRealtime("已确认搜索结果页，未见「视频」标签，按当前结果继续", alsoLog = true)
        }
        if (scored.isEmpty()) {
            // 标签行+搜索框关键词已确认结果页，可见文字稀疏不判失败。
            emitRealtime("结果页已确认，可见文字较少，继续打开结果", alsoLog = true)
        }
        val matched = scored.count { it.score > 0 }
        if (assistantOpenFirstResult) {
            openFirstSearchResult(scan, matched, scored.size)
            return
        }
        if (planActive) {
            emitRealtime(
                "计划步骤完成：${assistantPlatformLabel}搜索「$assistantQuery」结果页已确认" +
                    "（命中 $matched 条），正在打开下一条结果…",
                alsoLog = true
            )
            advancePlanStep()
            return
        }
        executing = false
        val shown = scored.take(20)
        val resultText = buildString {
            appendLine(
                "$assistantPlatformLabel 内搜索「$assistantQuery」可见结果（前台=$actual，" +
                    "关键词/话题命中 $matched 条，去重后 ${scored.size} 条）："
            )
            if (matched == 0) {
                appendLine("未在可见文字中确认关键词或 #话题，以下只是页面实际可见文字，不编造链接。")
            }
            shown.forEachIndexed { index, item ->
                appendLine("${index + 1}. [${item.score}分，${item.evidence}] ${item.text}")
            }
        }.trim().take(2400)
        CoordStore.appendLog(
            this,
            "平台搜索结果已回传：平台=$assistantPlatformLabel 命中=$matched 去重=${scored.size} 前台=$actual"
        )
        AssistantResultStore.setResult(this, resultText)
        emitRealtime("搜索完成：$assistantPlatformLabel「$assistantQuery」命中 $matched 条，去重后 ${scored.size} 条")
        statusLine = "平台搜索完成：结果已回传"
        assistantActive = false
        assistantKind = ""
        updatePanelStatus()
        notifyState()
    }

    /** 第一个结果已打开到视频页后的统一接续（结果卡与建议直达共用）。 */
    private fun handleFirstResultOpened(label: String, state: PageStateResult) {
                    commentPageState = state.state
                    if (!sequentialActive && (state.state in setOf(
                            PageState.LIVE, PageState.AD, PageState.IMAGE_TEXT
                        ) || (!state.hasCommentEntry && !state.hasCommentInput))
                    ) {
                        platformSearchFail(
                            "第一个搜索结果不是可评论视频（${state.describe("视频详情/评论区")}，" +
                                "结果「${label.take(50)}」），已停止，未盲点",
                            "换一个视频结果后重试（不会改走百度搜索）"
                        )
                        return
                    }
                    if (sequentialActive) {
                        sequentialScrollAttempts = 0
                        val (outside, _) = collectVisibleTexts(executionExpectedPackage)
                        val gate = TopicKeywordGate.check(
                            sequentialTopic, outside + label
                        )
                        emitRealtime(
                            "依次执行第$sequentialIndex/共${sequentialMax}条：${gate.evidence}",
                            alsoLog = true
                        )
                        sequentialTitle = label
                        if (!gate.matched) {
                            sequentialSkipped++
                            emitRealtime(
                                "${gate.evidence}，已跳过不评论，返回结果页试下一条",
                                alsoLog = true
                            )
                            backToResultsThenNextSequential()
                            return
                        }
                        // v5.9.1：打开视频不结束。留在会话里等总控下令，
                        // 评论入口没识别到也明说并停在这条，不静默结束。
                        sequentialAwaitingUser = true
                        executing = false
                        assistantActive = false
                        if (label.isNotBlank() && label !in sequentialSeenTitles) {
                            sequentialSeenTitles.add(label)
                        }
                        sequentialCurrentKey = VideoDedupe.keyFromCard(label)
                        sequentialSeenKeys.add(sequentialCurrentKey)
                        persistReviewSession()
                        mainHandler.post { refreshRealtimeStatus() }
                        val nextContent = sequentialContents
                            .getOrNull(sequentialIndex - 1)
                            ?: sequentialContents.lastOrNull()
                            ?: SimpleTaskStore.load(this)?.content.orEmpty()
                        val noEntryNote = if (!state.hasCommentEntry && !state.hasCommentInput) {
                            "（提醒：这条暂时没识别到评论入口，" +
                                "${state.describe("视频详情/评论区")}；" +
                                "回总控说「评论」我再找一次，或说下一条）"
                        } else {
                            ""
                        }
                        val prompt = ReviewSessionCommand.awaitingPrompt(
                            sequentialIndex, sequentialMax, label, sequentialTopic,
                            content = nextContent, evidence = gate.evidence
                        ) + noEntryNote
                        AssistantResultStore.setResult(this, prompt)
                        emitRealtime(prompt, alsoLog = true)
                        sequentialPlanStep?.let { startPlanWatchdog(it) }
                        updatePanelStatus()
                        notifyState()
                        return
                    }
                    if (assistantCommentAfterSearch.isNotBlank()) {
                        val (outside, _) = collectVisibleTexts(executionExpectedPackage)
                        val gate = TopicKeywordGate.check(assistantQuery, outside + label)
                        emitRealtime(gate.evidence, alsoLog = true)
                        if (!gate.matched) {
                            platformSearchFail(
                                "${gate.evidence}，已停止，未评论",
                                "确认打开的是含「$assistantQuery」话题的视频后重试" +
                                    "（不会改走百度搜索）"
                            )
                            return
                        }
                        val content = assistantCommentAfterSearch
                        assistantCommentAfterSearch = ""
                        assistantOpenFirstResult = false
                        emitRealtime(
                            "搜索链路转场完成：已打开第一个结果「${label.take(50)}」，" +
                                "当前页面=${state.state.label}，重新识别评论入口后评论「$content」",
                            alsoLog = true
                        )
                        startCommentOnCurrentPage(assistantPlatformLabel, content)
                        return
                    }
                    if (planActive) {
                        emitRealtime(
                            "计划步骤完成：已打开搜索结果「${label.take(50)}」，" +
                                "当前页面=${state.state.label}",
                            alsoLog = true
                        )
                        advancePlanStep()
                        return
                    }
                    executing = false
                    val text = "$assistantPlatformLabel 内搜索「$assistantQuery」完成，" +
                        "已点击第一个搜索结果「${label.take(80)}」，页面已转到${state.state.label}。"
                    CoordStore.appendLog(this, text)
                    AssistantResultStore.setResult(this, text)
                    emitRealtime(text)
                    statusLine = "平台搜索完成：第一个搜索结果已打开"
                    assistantActive = false
                    assistantKind = ""
                    assistantOpenFirstResult = false
                    updatePanelStatus()
                    notifyState()

    }

    /** 搜索结果页已验证后，点击第一个搜索结果并验证页面变化。 */

    /** v5.9.0 筛选排序：点筛选→选点赞最多/最新发布等→确认选中→回结果页。 */
    private fun applySearchSort(optionLabel: String, onDone: () -> Unit, onFail: (String) -> Unit) {
        if (executionCancelled) return
        val option = SortOption.values().firstOrNull { it.label == optionLabel }
            ?: run { onFail("不认识这个排序「$optionLabel」，没有乱点。"); return }
        emitRealtime("正在按「${option.label}」筛选排序", alsoLog = true)
        fun tapOption(nodes: List<EmbeddedNodeSnapshot>, attempt: Int) {
            val target = SearchFilterPanel.findOption(nodes, option)
            if (target == null) {
                onFail(SearchFilterPanel.notFoundMessage(option, nodes))
                return
            }
            tapAtPoint(
                (target.tapLeft + target.tapRight) / 2f,
                (target.tapTop + target.tapBottom) / 2f,
                label = option.label,
                recognizedAs = "筛选选项「${option.label}」",
                onDone = {
                    mainHandler.postDelayed({
                        if (executionCancelled) return@postDelayed
                        val scan2 = scanWindows(executionExpectedPackage)
                        val again = SearchFilterPanel.findOption(scan2.nodes, option)
                        val selected = again != null && SearchFilterPanel.isSelected(again)
                        val confirm = scan2.nodes.firstOrNull {
                            it.hasBounds && it.isVisibleToUser &&
                                (it.text.trim() in setOf("确定", "完成", "查看结果") ||
                                    it.contentDescription.trim() in setOf("确定", "完成", "查看结果"))
                        }
                        emitRealtime(
                            if (selected) "已选中「${option.label}」" else "已点击「${option.label}」，等待结果刷新",
                            alsoLog = true
                        )
                        if (confirm != null) {
                            tapAtPoint(
                                (confirm.tapLeft + confirm.tapRight) / 2f,
                                (confirm.tapTop + confirm.tapBottom) / 2f,
                                label = "确定", recognizedAs = "筛选确定按钮",
                                onDone = { mainHandler.postDelayed({ if (!executionCancelled) onDone() }, 1200L) },
                                onFail = { onDone() }
                            )
                        } else {
                            mainHandler.postDelayed({ if (!executionCancelled) onDone() }, 1200L)
                        }
                    }, 900L)
                },
                onFail = { reason -> onFail("「${option.label}」没点成功：$reason，没有乱点其他选项。") }
            )
        }
        val scan = scanWindows(executionExpectedPackage)
        if (SearchFilterPanel.findOption(scan.nodes, option) != null &&
            SearchFilterPanel.findFilterButton(scan.nodes) == null
        ) {
            tapOption(scan.nodes, 0); return
        }
        val filterBtn = SearchFilterPanel.findFilterButton(scan.nodes)
        if (filterBtn == null) {
            // 选项直接可见就直接点，否则 plain 报告。
            if (SearchFilterPanel.findOption(scan.nodes, option) != null) tapOption(scan.nodes, 0)
            else onFail("当前页面没找到「筛选」按钮，${SearchFilterPanel.notFoundMessage(option, scan.nodes)}")
            return
        }
        tapAtPoint(
            (filterBtn.tapLeft + filterBtn.tapRight) / 2f,
            (filterBtn.tapTop + filterBtn.tapBottom) / 2f,
            label = "筛选", recognizedAs = "搜索结果页筛选按钮",
            onDone = {
                mainHandler.postDelayed({
                    if (executionCancelled) return@postDelayed
                    val scan2 = scanWindows(executionExpectedPackage)
                    emitRealtime(
                        "筛选面板选项：${SearchFilterPanel.visibleOptions(scan2.nodes).joinToString("、").ifBlank { "未识别到排序选项" }}",
                        alsoLog = true
                    )
                    tapOption(scan2.nodes, 1)
                }, 1000L)
            },
            onFail = { reason -> onFail("「筛选」没点成功：$reason，没有乱点。") }
        )
    }

    private fun openFirstSearchResult(
        scan: MultiWindowScan,
        matched: Int,
        resultCount: Int,
        suggestionHops: Int = 0,
        resultIndex: Int = 1
    ) {
        if (executionCancelled) return
        val size = displaySize()
        // v5.8.3：优先真视频结果卡；只有搜索建议行时先点建议进入结果页。
        val onlyType = when {
            sequentialOnlyVideo -> ResultCardType.VIDEO
            sequentialOnlyImageText -> ResultCardType.IMAGE_TEXT
            else -> null
        }
        val excludeKeys = if (sequentialActive) {
            sequentialSeenKeys + sequentialCommentedKeys
        } else emptySet()
        val pick = SearchResultPicker.pick(
            scan.nodes, assistantQuery, size.first, size.second,
            if (sequentialActive) 1 else resultIndex, onlyType, excludeKeys
        )
        if (pick is SearchResultPicker.Pick.DuplicatesOnly && sequentialActive) {
            emitRealtime(
                "这一屏 ${pick.count} 条都已看过/已评论过，跳过不重复评论，下滑找新视频",
                alsoLog = true
            )
            if (sequentialScrollAttempts < 5) {
                sequentialScrollAttempts++
                swipeResultsPage {
                    mainHandler.postDelayed(
                        { if (!executionCancelled) openSequentialResult() }, 1000L
                    )
                }
            } else {
                emitRealtime("下滑后还是重复视频，没有新视频了，检查结束", alsoLog = true)
                finishSequential()
            }
            return
        }
        if (pick is SearchResultPicker.Pick.SuggestionOnly) {
            if (suggestionHops >= 2) {
                platformSearchFail(
                    "仍停留在搜索建议页，未进入搜索结果页" +
                        "（建议行「${pick.label.take(50)}」，搜索「$assistantQuery」），已停止，未把建议行当结果",
                    "确认搜索已提交、结果页加载完成后重试（不会改走百度搜索）"
                )
                return
            }
            emitRealtime(
                "当前是搜索建议页，先点建议「${pick.label.take(50)}」进入结果页，再选第一个视频结果",
                alsoLog = true
            )
            tapAtPoint(
                (pick.node.tapLeft + pick.node.tapRight) / 2f,
                (pick.node.tapTop + pick.node.tapBottom) / 2f,
                label = "搜索建议",
                recognizedAs = "搜索建议行「${pick.label.take(40)}」",
                onDone = {
                    mainHandler.postDelayed({
                        if (executionCancelled) return@postDelayed
                        val nextScan = scanWindows(executionExpectedPackage)
                        reportWindowScan(nextScan)
                        if (!nextScan.targetFound) {
                            reportPlatformSearchResult()
                        } else if (run {
                                val sz = displaySize()
                                val st = PageStateDetector.detect(
                                    nextScan.nodes,
                                    SemanticControlMatcher.recognize(
                                        nextScan.nodes, sz.first, sz.second,
                                        nextScan.selection.selectedPackage
                                    ),
                                    sz.first, sz.second,
                                    nextScan.selection.keyboardPresent, assistantQuery
                                )
                                if (st.state in setOf(
                                        PageState.VIDEO_FEED, PageState.VIDEO_DETAIL,
                                        PageState.COMMENT_PANEL
                                    ) && (st.hasCommentEntry || st.hasCommentInput)
                                ) {
                                    // 建议行直达视频页（真机证据）：这就是第一个结果。
                                    handleFirstResultOpened(pick.label, st)
                                    true
                                } else {
                                    false
                                }
                            }
                        ) {
                            // 已接续评论/计划，不再重复选卡
                        } else {
                            openFirstSearchResult(
                                nextScan, matched, resultCount, suggestionHops + 1, resultIndex
                            )
                        }
                    }, 1800L)
                },
                onFail = { reason ->
                    platformSearchFail(
                        "搜索建议点击派发失败（实际=$reason，建议「${pick.label.take(50)}」）",
                        "手动点搜索建议进入结果页（不会改走百度搜索）"
                    )
                }
            )
            return
        }
        val first = (pick as? SearchResultPicker.Pick.Card)
            ?.let { it.node to it.label }
        if (first == null) {
            platformSearchFail(
                "搜索完成但未找到可点击的第${resultIndex}个搜索结果" +
                    "（${SearchResultPicker.visibleSummary(scan.nodes, assistantQuery, size.first, size.second)}，" +
                    "关键词命中 $matched 条，去重后 $resultCount 条，实际前台=" +
                    "${scan.selection.activePackage.ifBlank { "未知" }}）",
                "确认结果页加载完成后手动点第一个结果（不会改走百度搜索）"
            )
            return
        }
        val (node, label) = first
        sequentialCardType = (pick as? SearchResultPicker.Pick.Card)?.type?.label.orEmpty()
        emitRealtime(
            "正在打开搜索结果（类型=${sequentialCardType.ifBlank { "未识别类型" }}）：「${label.take(50)}」" +
                "（搜索「$assistantQuery」命中 $matched 条，" +
                ResultCardOpenPolicy.boundsText(node, size.first, size.second) + "）",
            alsoLog = true
        )
        openResultCardAttempt(node, label, attempt = 0)
    }

    /**
     * v5.8.4：结果卡打开最多 3 次尝试，每次验证页面转场。
     * 1 无障碍 ACTION_CLICK（卡片/祖先）2 手势点卡片中心/缩略图区
     * 3 手势点卡内备选点。真机证据：只点标题中心页面没跳。
     */
    private fun openResultCardAttempt(
        node: EmbeddedNodeSnapshot,
        label: String,
        attempt: Int
    ) {
        if (executionCancelled) return
        val size = displaySize()
        val method = ResultCardOpenPolicy.methodFor(attempt)
        val boundsText = ResultCardOpenPolicy.boundsText(node, size.first, size.second)
        fun verifyAfterAttempt() {
            awaitPageSettle(
                expectedStates = setOf(
                    PageState.VIDEO_DETAIL, PageState.VIDEO_FEED,
                    PageState.COMMENT_PANEL, PageState.LIVE,
                    PageState.AD, PageState.IMAGE_TEXT
                ),
                expectedLabel = "视频详情/评论区",
                maxAttempts = if (attempt >= ResultCardOpenPolicy.MAX_ATTEMPTS - 1) 16 else 6,
                reportFailure = attempt >= ResultCardOpenPolicy.MAX_ATTEMPTS - 1,
                onOk = { state ->
                    emitRealtime(
                        "结果卡打开成功：第${attempt + 1}次尝试（${method.label}），" +
                            "页面已转到${state.state.label}",
                        alsoLog = true
                    )
                    handleFirstResultOpened(label, state)
                },
                onFail = { state ->
                    if (attempt + 1 < ResultCardOpenPolicy.MAX_ATTEMPTS) {
                        emitRealtime(
                            "结果卡第${attempt + 1}次尝试（${method.label}）后页面未跳，" +
                                "当前=${state.state.label}，换下一种方式重试",
                            alsoLog = true
                        )
                        openResultCardAttempt(node, label, attempt + 1)
                    } else {
                        platformSearchFail(
                            "第一个搜索结果点了 ${ResultCardOpenPolicy.MAX_ATTEMPTS} 次页面仍未打开" +
                                "（${state.describe("视频详情/评论区")}，结果「${label.take(50)}」，" +
                                "$boundsText）",
                            "手动点第一个搜索结果确认能打开后重试（不会改走百度搜索）"
                        )
                    }
                }
            )
        }
        when (method) {
            ResultCardOpenPolicy.Method.ACCESSIBILITY_CLICK -> {
                val clickEvidence = performAccessibilityCardClick(node, label)
                emitRealtime(
                    "结果卡打开尝试第1/${ResultCardOpenPolicy.MAX_ATTEMPTS}次：" +
                        "${method.label}，$boundsText，$clickEvidence",
                    alsoLog = true
                )
                if (clickEvidence.contains("已派发")) {
                    mainHandler.postDelayed({ if (!executionCancelled) verifyAfterAttempt() }, 600L)
                } else {
                    // 无可点击祖先/ACTION_CLICK 不可用：直接进手势尝试，不白等。
                    openResultCardAttempt(node, label, attempt + 1)
                }
            }
            else -> {
                val (x, y) = ResultCardOpenPolicy.tapPoint(node, attempt)
                emitRealtime(
                    "结果卡打开尝试第${attempt + 1}/${ResultCardOpenPolicy.MAX_ATTEMPTS}次：" +
                        "${method.label}，$boundsText，" +
                        ResultCardOpenPolicy.pointText(x, y, size.first, size.second),
                    alsoLog = true
                )
                tapAtPoint(
                    x, y,
                    label = "第一个搜索结果",
                    recognizedAs = "搜索结果卡「${label.take(40)}」${method.label}",
                    onDone = { verifyAfterAttempt() },
                    onFail = { reason ->
                        if (attempt + 1 < ResultCardOpenPolicy.MAX_ATTEMPTS) {
                            emitRealtime(
                                "结果卡第${attempt + 1}次尝试派发失败（$reason），换备选点重试",
                                alsoLog = true
                            )
                            openResultCardAttempt(node, label, attempt + 1)
                        } else {
                            platformSearchFail(
                                "第一个搜索结果点击派发失败（实际=$reason，" +
                                    "结果「${label.take(50)}」，$boundsText）",
                                "手动点第一个搜索结果（不会改走百度搜索）"
                            )
                        }
                    }
                )
            }
        }
    }

    /**
     * 在目标窗口实时节点树里按卡片范围/标题找回卡片节点，沿祖先链找
     * 支持 ACTION_CLICK 的可点击节点并派发。返回证据文案供悬浮窗/诊断。
     */
    private fun performAccessibilityCardClick(
        card: EmbeddedNodeSnapshot,
        label: String
    ): String {
        val scan = scanWindows(executionExpectedPackage)
        val root = scan.targetRoot ?: return "无障碍点击不可用：目标窗口不存在"
        var bestTarget: AccessibilityNodeInfo? = null
        var bestScore = -1
        var visited = 0
        fun visit(node: AccessibilityNodeInfo, ancestors: List<AccessibilityNodeInfo>, depth: Int) {
            if (visited >= 1200 || depth > 40) return
            visited++
            val bounds = Rect()
            runCatching { node.getBoundsInScreen(bounds) }
            val nodeLabel = listOf(
                node.text?.toString().orEmpty(),
                node.contentDescription?.toString().orEmpty()
            ).joinToString(" ")
            val labelKey = label.take(12)
            val boundsMatch = bounds.left == card.tapLeft && bounds.top == card.tapTop &&
                bounds.right == card.tapRight && bounds.bottom == card.tapBottom
            val containsCardCenter = bounds.contains(
                (card.tapLeft + card.tapRight) / 2, (card.tapTop + card.tapBottom) / 2
            )
            val labelMatch = labelKey.isNotBlank() && nodeLabel.contains(labelKey)
            if (boundsMatch || (containsCardCenter && labelMatch)) {
                val chain = ancestors + node
                val clickable = chain.lastOrNull { candidate ->
                    runCatching {
                        candidate.isClickable && candidate.isEnabled &&
                            candidate.actionList.any {
                                it.id == AccessibilityNodeInfo.ACTION_CLICK
                            }
                    }.getOrDefault(false)
                }
                if (clickable != null) {
                    val score = (if (boundsMatch) 2 else 0) + (if (labelMatch) 1 else 0)
                    if (score > bestScore) {
                        bestScore = score
                        bestTarget = clickable
                    }
                }
            }
            for (i in 0 until node.childCount) {
                val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
                visit(child, ancestors + node, depth + 1)
            }
        }
        visit(root, emptyList(), 0)
        val target = bestTarget ?: return "无障碍点击不可用：卡片及祖先无可点击节点"
        val bounds = Rect()
        runCatching { target.getBoundsInScreen(bounds) }
        val size = displaySize()
        val pointText = ResultCardOpenPolicy.pointText(
            bounds.exactCenterX(), bounds.exactCenterY(), size.first, size.second
        )
        val dispatched = runCatching {
            target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        }.getOrDefault(false)
        return if (dispatched) {
            "无障碍点击已派发（可点击祖先 $pointText）"
        } else {
            "无障碍点击不可用：ACTION_CLICK 返回 false（$pointText）"
        }
    }


    private fun swipeResultsPage(onDone: () -> Unit) {
        val size = displaySize()
        val path = Path().apply {
            moveTo(size.first * 0.5f, size.second * 0.75f)
            lineTo(size.first * 0.5f, size.second * 0.35f)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, 350L))
            .build()
        setOverlaysTouchable(false)
        val dispatched = runCatching {
            dispatchGesture(gesture, object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    setOverlaysTouchable(true); onDone()
                }
                override fun onCancelled(gestureDescription: GestureDescription?) {
                    setOverlaysTouchable(true); onDone()
                }
            }, null)
        }.getOrDefault(false)
        if (!dispatched) {
            setOverlaysTouchable(true)
            onDone()
        }
    }

    /** 依次打开检查：打开第 sequentialIndex 个结果，逐个处理不并行。 */
    private fun openSequentialResult() {
        if (!sequentialActive || executionCancelled) return
        if (sequentialIndex > sequentialMax) {
            finishSequential()
            return
        }
        sequentialPlanStep?.let { startPlanWatchdog(it) }
        assistantQuery = sequentialTopic
        assistantOpenFirstResult = true
        assistantCommentAfterSearch = ""
        executing = true
        assistantActive = true
        assistantKind = "PLATFORM_SEARCH"
        hidePanel()
        emitRealtime(
            "依次打开检查第$sequentialIndex/共${sequentialMax}条：打开第${sequentialIndex}个结果，" +
                "核对含「$sequentialTopic」话题",
            alsoLog = true
        )
        val scan = scanWindows(executionExpectedPackage)
        reportWindowScan(scan)
        if (!scan.targetFound) {
            sequentialActive = false
            executing = false
            val prefix = planFailurePrefix()
            platformSearchFail(
                "${prefix}依次执行第$sequentialIndex/共${sequentialMax}条失败：目标窗口不存在" +
                    "（${scan.selection.summary()}）",
                "确认已在${sequentialPlatform}搜索结果页后重试（不会改走百度搜索）"
            )
            return
        }
        val (outside, _) = collectVisibleTexts(executionExpectedPackage)
        val scored = SemanticControlMatcher.scoreSearchResults(outside, assistantQuery)
        val visibleCards = SearchResultPicker.cardCount(
            scan.nodes, assistantQuery, displaySize().first, displaySize().second
        )
        // v5.9.1：视频标签刚点完结果卡可能还没渲染。找不到卡先报状态
        // 重扫/下滑，最多 3 次；仍没有就 plain 失败报可见卡数与类型，
        // 绝不静默挂住。
        if (visibleCards == 0) {
            val summary = SearchResultPicker.visibleSummary(
                scan.nodes, assistantQuery, displaySize().first, displaySize().second
            )
            if (sequentialScrollAttempts < 3) {
                sequentialScrollAttempts++
                emitRealtime(
                    "第$sequentialIndex/共${sequentialMax}条：$summary，" +
                        "正在重新扫描找视频（第${sequentialScrollAttempts}次）…",
                    alsoLog = true
                )
                swipeResultsPage {
                    mainHandler.postDelayed(
                        { if (!executionCancelled) openSequentialResult() }, 1000L
                    )
                }
                return
            }
            sequentialActive = false
            executing = false
            val prefix = planFailurePrefix()
            platformSearchFail(
                "${prefix}依次打开检查第$sequentialIndex/共${sequentialMax}条失败：" +
                    "结果页没找到可打开的视频卡（$summary，搜索「$assistantQuery」）",
                "确认结果页有视频结果后重新发指令（不会改走百度搜索）"
            )
            return
        }
        if (visibleCards in 1 until sequentialIndex && sequentialScrollAttempts < 3) {
            sequentialScrollAttempts++
            emitRealtime(
                "结果页可见 $visibleCards 条，要看第${sequentialIndex}条，先下滑加载更多",
                alsoLog = true
            )
            val size = displaySize()
            swipeResultsPage {
                mainHandler.postDelayed(
                    { if (!executionCancelled) openSequentialResult() }, 1200L
                )
            }
            return
        }
        if (visibleCards in 1 until sequentialIndex) {
            emitRealtime("结果页没有更多可打开的结果了，检查到这里结束", alsoLog = true)
            sequentialIndex = sequentialMax + 1
            finishSequential()
            return
        }
        openFirstSearchResult(
            scan,
            scored.count { it.score > 0 },
            scored.size,
            resultIndex = sequentialIndex
        )
    }

    /** v5.9.4 会话存盘：页面丢了/进程被杀后靠它重搜恢复。 */
    private fun persistReviewSession() {
        if (!sequentialActive || sequentialPlatform.isBlank() || sequentialTopic.isBlank()) return
        ReviewSessionStore.save(this, ReviewSessionSnapshot(
            platform = sequentialPlatform, keyword = sequentialTopic,
            contents = sequentialContents, cap = sequentialMax,
            index = sequentialIndex.coerceIn(1, sequentialMax.coerceAtLeast(1)),
            seenTitles = sequentialSeenTitles.toList(),
            commented = sequentialCommented, skipped = sequentialSkipped,
            commentedKeys = sequentialCommentedKeys.toList()
        ))
    }

    /** 服务重连时若有未完成检查，自动重搜恢复到当前条，跳过已看的。 */
    private fun resumeReviewSessionIfAny() {
        if (sequentialActive || executing) return
        val snapshot = ReviewSessionStore.load(this) ?: return
        sequentialResumeSnapshot = snapshot
        emitRealtime(snapshot.resumeMessage(), alsoLog = true)
        val pkg = PlatformRegistry.packageFor(snapshot.platform)
        mainHandler.postDelayed({
            if (sequentialActive || executing) return@postDelayed
            executeCommandPlan(listOf(
                PlanStep(PlanAction.OPEN_PLATFORM, platformLabel = snapshot.platform, packageName = pkg),
                PlanStep(PlanAction.SEARCH, platformLabel = snapshot.platform, packageName = pkg, query = snapshot.keyword),
                PlanStep(PlanAction.SUBMIT_SEARCH, platformLabel = snapshot.platform, packageName = pkg),
                PlanStep(PlanAction.SEQUENTIAL_REVIEW, platformLabel = snapshot.platform,
                    packageName = pkg, sequentialMax = snapshot.cap,
                    topicKeyword = snapshot.keyword, contents = snapshot.contents)
            ))
        }, 1200L)
    }

    /** v5.8.9 总控当前检查状态（总控卡片显示用）。 */
    fun reviewSessionStatus(): ReviewSessionStatus = ReviewSessionStatus(
        active = sequentialActive,
        awaiting = sequentialAwaitingUser,
        index = sequentialIndex,
        max = sequentialMax,
        title = sequentialTitle,
        topic = sequentialTopic,
        platform = sequentialPlatform
    )

    /**
     * v5.8.9 总控短命令控制当前条：点赞/收藏/评论/分析/下一条/跳过/停止。
     * 用户切回总控打字时目标应用在后台；执行前把目标应用带回前台，
     * 核对还是刚才那条视频才动手，视频变了 plain 报告不乱动。
     * 返回给总控显示的一句话。
     */
    fun handleReviewSessionCommand(raw: String, destination: String = ""): String {
        val action = ReviewSessionCommand.parse(raw)
            ?: return "没听懂这句。检查中在总控说：点赞 / 收藏 / 评论 / 分析 / 下一条 / 停止"
        if (!sequentialActive || !sequentialAwaitingUser) {
            return ReviewSessionCommand.NO_SESSION_MESSAGE
        }
        if (action == ReviewSessionAction.STOP) {
            stopSequentialReview()
            return "已停止依次检查。"
        }
        val expectedTitle = sequentialTitle
        val topic = sequentialTopic
        if (executionExpectedPackage.isBlank()) {
            executionExpectedPackage = PlatformRegistry.packageFor(sequentialPlatform)
        }
        executionCancelled = false
        emitRealtime("总控下令：${action.label}第$sequentialIndex/共${sequentialMax}条，正在切回$sequentialPlatform 核对视频", alsoLog = true)
        ensureTargetForeground("总控${action.label}", onReady = {
            mainHandler.postDelayed({
                if (!sequentialActive || !sequentialAwaitingUser) return@postDelayed
                val (outside, _) = collectVisibleTexts(executionExpectedPackage)
                if (!ReviewSessionCommand.isSameVideo(expectedTitle, topic, outside)) {
                    val msg = ReviewSessionCommand.wrongVideoMessage(expectedTitle, outside)
                    emitRealtime(msg, alsoLog = true)
                    AssistantResultStore.setResult(this, msg)
                    return@postDelayed
                }
                when (action) {
                    ReviewSessionAction.LIKE -> toggleReviewItem(SemanticRole.LIKE)
                    ReviewSessionAction.FAVORITE -> toggleReviewItem(SemanticRole.FAVORITE)
                    ReviewSessionAction.COMMENT -> commentThisReviewItem()
                    ReviewSessionAction.ANALYZE -> analyzeReviewItem()
                    ReviewSessionAction.SHARE -> shareCurrentVideo(destination)
                    ReviewSessionAction.NEXT, ReviewSessionAction.SKIP -> skipReviewItem()
                    ReviewSessionAction.STOP -> stopSequentialReview()
                }
            }, 700L)
        }, onFail = { reason ->
            val msg = "切回$sequentialPlatform 失败，没有${action.label}：$reason。下一步：手动切回$sequentialPlatform 后在总控再说一次${action.label}"
            emitRealtime(msg, alsoLog = true)
            AssistantResultStore.setResult(this, msg)
        })
        return "收到：${action.label}第$sequentialIndex/共${sequentialMax}条，正在切回$sequentialPlatform 核对还是这条视频，核对对了才执行。"
    }

    /**
     * v5.8.9 直接命令：说干什么就干什么，不确认、不绕弯。
     * 检查中作用于当前条（先核对同一条）；不在检查中作用于当前视频页。
     */
    fun handleDirectCommand(raw: String): String {
        if (SearchSortParser.isSortCommand(raw)) {
            val req = SearchSortParser.parse(raw)
            if (req.onlyVideo) sequentialOnlyVideo = true
            if (req.onlyImageText) sequentialOnlyImageText = true
            val platform = platformFromForeground()
                ?: sequentialPlatform.takeIf { it.isNotBlank() }
                ?: SimpleTaskStore.load(this)?.platformLabel ?: "抖音"
            executionExpectedPackage = PlatformRegistry.packageFor(platform)
            assistantPlatformLabel = platform
            executionCancelled = false
            ensureTargetForeground("筛选排序", onReady = {
                if (req.option != null) {
                    applySearchSort(req.option.label,
                        onDone = { emitRealtime("已按「${req.option.label}」排好，回到搜索结果页", alsoLog = true) },
                        onFail = { msg ->
                            emitRealtime(msg, alsoLog = true)
                            AssistantResultStore.setResult(this, msg)
                        })
                } else {
                    emitRealtime("好，${req.describe()}，下一条按这个类型打开", alsoLog = true)
                }
            }, onFail = { reason ->
                emitRealtime("没切回$platform，筛选没执行：$reason", alsoLog = true)
            })
            return "好，正在${req.describe()}。"
        }
        val direct = DirectCommandParser.parse(raw)
            ?: return "没听懂。直接说：点赞 / 收藏 / 分享 / 评论内容 / 分析 / 下一条 / 停止"
        if (sequentialActive && sequentialAwaitingUser) {
            if (direct.action == ReviewSessionAction.COMMENT && direct.content.isNotBlank()) {
                sequentialContents = listOf(direct.content)
            }
            return handleReviewSessionCommand(direct.action.label, direct.destination)
        }
        if (direct.action == ReviewSessionAction.STOP) {
            stopExecution()
            return "已停止。"
        }
        if (direct.action in setOf(ReviewSessionAction.NEXT, ReviewSessionAction.SKIP)) {
            return ReviewSessionCommand.NO_SESSION_MESSAGE
        }
        // 当前视频页直接执行：目标平台 = 前台平台，或上次平台（用户在总控打字时）。
        val platform = platformFromForeground()
            ?: sequentialPlatform.takeIf { it.isNotBlank() }
            ?: SimpleTaskStore.load(this)?.platformLabel
            ?: "抖音"
        val pkg = PlatformRegistry.packageFor(platform)
        if (pkg.isBlank()) return "不知道要在哪个平台执行，先说 打开抖音 这类平台名。"
        executionExpectedPackage = pkg
        assistantPlatformLabel = platform
        executionCancelled = false
        val step = when (direct.action) {
            ReviewSessionAction.LIKE -> PlanStep(PlanAction.LIKE, platformLabel = platform, packageName = pkg)
            ReviewSessionAction.FAVORITE -> PlanStep(PlanAction.FAVORITE, platformLabel = platform, packageName = pkg)
            ReviewSessionAction.SHARE -> PlanStep(
                PlanAction.SHARE, platformLabel = platform, packageName = pkg,
                recipient = direct.destination
            )
            ReviewSessionAction.ANALYZE -> PlanStep(PlanAction.ANALYZE, platformLabel = platform, packageName = pkg)
            ReviewSessionAction.COMMENT -> {
                val content = direct.content.ifBlank {
                    SimpleTaskStore.load(this)?.content.orEmpty()
                }
                if (content.isBlank()) return "评论什么？直接说 评论加上内容，例如 评论plus128"
                PlanStep(PlanAction.COMMENT, platformLabel = platform, packageName = pkg, content = content)
            }
            else -> return ReviewSessionCommand.NO_SESSION_MESSAGE
        }
        emitRealtime("直接执行：${step.describe()}（$platform）", alsoLog = true)
        ensureTargetForeground("直接${direct.action.label}", onReady = {
            executeCommandPlan(listOf(step))
        }, onFail = { reason ->
            val msg = "没执行${direct.action.label}：切不回$platform（$reason）。手动打开$platform 视频页再说一次。"
            emitRealtime(msg, alsoLog = true)
            AssistantResultStore.setResult(this, msg)
        })
        return "好，正在${direct.action.label}。"
    }

    /** 分享：没说发给谁只打开分享面板；说了目的地才点目的地并确认发送。 */
    fun shareCurrentVideo(destination: String) {
        val wasAwaiting = sequentialActive && sequentialAwaitingUser
        if (wasAwaiting) sequentialAwaitingUser = false
        executionCancelled = false
        awaitSemanticMatch(
            roles = listOf(SemanticRole.SHARE),
            expectedPackage = executionExpectedPackage,
            platformLabel = sequentialPlatform.ifBlank { assistantPlatformLabel },
            maxAttempts = 20,
            onFound = { candidate ->
                tapSemanticCandidate(candidate, onDone = {
                    mainHandler.postDelayed({
                        finishShare(destination, wasAwaiting)
                    }, 1000L)
                }, onFail = { reason ->
                    reportShareResult("分享没点成功：$reason", wasAwaiting)
                })
            },
            onFail = { reason ->
                reportShareResult("没识别到分享按钮，未分享：$reason", wasAwaiting)
            }
        )
    }

    private fun reportShareResult(message: String, wasAwaiting: Boolean) {
        emitRealtime(message, alsoLog = true)
        AssistantResultStore.setResult(this, message)
        if (wasAwaiting && sequentialActive) {
            sequentialAwaitingUser = true
            executing = false
        }
    }

    private fun finishShare(destination: String, wasAwaiting: Boolean) {
        if (executionCancelled) return
        if (destination.isBlank()) {
            reportShareResult("已打开分享，等待你说发给谁（例如 分享给张三）", wasAwaiting)
            return
        }
        val scan = scanWindows(executionExpectedPackage)
        val target = scan.nodes
            .filter { it.hasBounds && it.isVisibleToUser && it.isEnabled }
            .filter {
                it.text.trim() == destination || it.contentDescription.trim() == destination ||
                    it.text.contains(destination) || it.contentDescription.contains(destination)
            }
            .minByOrNull { (it.tapRight - it.tapLeft) * (it.tapBottom - it.tapTop) }
        if (target == null) {
            reportShareResult(
                "分享面板已打开，但没找到「$destination」，没有乱发。看一眼面板里叫什么，再说 分享给那个名字",
                wasAwaiting
            )
            return
        }
        tapAtPoint(
            (target.tapLeft + target.tapRight) / 2f,
            (target.tapTop + target.tapBottom) / 2f,
            label = "分享给$destination",
            recognizedAs = "分享目的地「$destination」",
            onDone = {
                mainHandler.postDelayed({
                    confirmShareSend(destination, wasAwaiting)
                }, 1000L)
            },
            onFail = { reason ->
                reportShareResult("分享给「$destination」没点成功：$reason", wasAwaiting)
            }
        )
    }

    private fun confirmShareSend(destination: String, wasAwaiting: Boolean) {
        if (executionCancelled) return
        val scan = scanWindows(executionExpectedPackage)
        val confirm = scan.nodes.firstOrNull {
            it.hasBounds && it.isVisibleToUser && it.isEnabled &&
                (it.text.trim() in setOf("发送", "确定", "分享") ||
                    it.contentDescription.trim() in setOf("发送", "确定", "分享"))
        }
        if (confirm == null) {
            reportShareResult("已选「$destination」，没看到发送确认按钮，请看一眼屏幕", wasAwaiting)
            return
        }
        tapAtPoint(
            (confirm.tapLeft + confirm.tapRight) / 2f,
            (confirm.tapTop + confirm.tapBottom) / 2f,
            label = "确认分享",
            recognizedAs = "分享确认按钮",
            onDone = {
                mainHandler.postDelayed({
                    reportShareResult("已分享给「$destination」", wasAwaiting)
                }, 800L)
            },
            onFail = { reason ->
                reportShareResult("分享确认没点成功：$reason", wasAwaiting)
            }
        )
    }

    /** 总控说「评论」：用户确认后才评论当前检查的视频。 */
    fun commentThisReviewItem() {
        if (!sequentialActive || !sequentialAwaitingUser) {
            emitRealtime("现在没有等你确认的视频：先说 抖音搜索GPT依次打开看十个", alsoLog = true)
            return
        }
        val content = sequentialContents.getOrNull(sequentialIndex - 1)
            ?: sequentialContents.lastOrNull()
            ?: SimpleTaskStore.load(this)?.content.orEmpty()
        if (content.isBlank()) {
            emitRealtime(
                "还没评论内容：回总控直接说 评论加上内容，或说 下一条",
                alsoLog = true
            )
            return
        }
        sequentialAwaitingUser = false
        sequentialContent = content
        executionCancelled = false
        sequentialPlanStep?.let { startPlanWatchdog(it) }
        emitRealtime(
            "你确认评论第$sequentialIndex/共${sequentialMax}条：「$content」，开始评论",
            alsoLog = true
        )
        startCommentOnCurrentPage(sequentialPlatform, content)
    }

    /** 总控说「点赞/收藏」：用户下令才执行，状态变了才算成功。 */
    fun toggleReviewItem(role: SemanticRole) {
        if (!sequentialActive || !sequentialAwaitingUser) {
            emitRealtime("现在没有等你确认的视频：先说 抖音搜索GPT依次打开看五个", alsoLog = true)
            return
        }
        val before = semanticRecognitionNow(executionExpectedPackage).second.match(role)
        if (before == null) {
            emitRealtime("没识别到${role.label}按钮，这条先不${role.label}；回总控可说 分析/下一条", alsoLog = true)
            return
        }
        if (ToggleVerification.stateOf(role, before) == ToggleVerification.State.ACTIVE) {
            emitRealtime("这条本来就已${role.label}，没有重复点；回总控可继续说 评论/分析/下一条", alsoLog = true)
            return
        }
        sequentialAwaitingUser = false
        executionCancelled = false
        emitRealtime("总控下令${role.label}第$sequentialIndex/共${sequentialMax}条，正在${role.label}", alsoLog = true)
        tapSemanticCandidate(before, onDone = {
            mainHandler.postDelayed({
                if (executionCancelled || !sequentialActive) return@postDelayed
                val after = semanticRecognitionNow(executionExpectedPackage).second.match(role)
                val (ok, msg) = ToggleVerification.verify(role, before, after)
                if (ok) {
                    if (role == SemanticRole.LIKE) sequentialLiked++ else sequentialFavorited++
                }
                emitRealtime(
                    "$msg。还在这条，回总控可继续说 点赞/收藏/评论/分析/下一条/停止",
                    alsoLog = true
                )
                sequentialAwaitingUser = true
                executing = false
                updatePanelStatus(); notifyState()
            }, 900L)
        }, onFail = { reason ->
            emitRealtime("${role.label}点击没派发成功（$reason），还在这条，可重试或跳过", alsoLog = true)
            sequentialAwaitingUser = true
            executing = false
        })
    }

    /** 总控说「分析」：只汇总可见证据，未看到的不编造。 */
    fun analyzeReviewItem() {
        if (!sequentialActive || !sequentialAwaitingUser) {
            emitRealtime("现在没有等你确认的视频：先说 抖音搜索GPT依次打开看五个", alsoLog = true)
            return
        }
        val (outside, _) = collectVisibleTexts(executionExpectedPackage)
        val summary = VideoAnalysis.summarize(outside, sequentialTopic, sequentialTitle)
        sequentialAnalyzed++
        emitRealtimeReport(
            "第$sequentialIndex/共${sequentialMax}条分析：\n$summary\n" +
                "还在这条，回总控可继续说 点赞/收藏/评论/下一条/停止"
        )
        CoordStore.appendLog(this, summary.replace("\n", "；"))
        AssistantResultStore.setResult(this, summary)
    }

    fun skipReviewItem() {
        if (!sequentialActive || !sequentialAwaitingUser) {
            emitRealtime("现在没有等你确认的视频", alsoLog = true)
            return
        }
        sequentialAwaitingUser = false
        sequentialSkipped++
        persistReviewSession()
        executionCancelled = false
        if (!sequentialReturnToResults) {
            emitRealtime("这条已跳过，检查结束", alsoLog = true)
            finishSequential()
            return
        }
        emitRealtime(
            "第$sequentialIndex/共${sequentialMax}条已跳过，返回结果页看下一条",
            alsoLog = true
        )
        backToResultsThenNextSequential()
    }

    fun stopSequentialReview() {
        if (!sequentialActive) {
            emitRealtime("现在没有在依次检查", alsoLog = true)
            return
        }
        sequentialAwaitingUser = false
        emitRealtime("你停止了依次检查", alsoLog = true)
        finishSequential()
    }

    private fun finishSequential() {
        ReviewSessionStore.clear(this)
        val checked = maxOf(sequentialIndex - 1, sequentialCommented + sequentialSkipped).coerceIn(0, sequentialMax)
        sequentialActive = false
        executing = false
        emitRealtime(
            "依次打开检查完成：共检查 $checked 条，点赞 $sequentialLiked 条，" +
                "收藏 $sequentialFavorited 条，评论 $sequentialCommented 条，" +
                "分析 $sequentialAnalyzed 条，跳过 $sequentialSkipped 条",
            alsoLog = true
        )
        AssistantResultStore.setResult(
            this,
            "依次打开检查完成：检查 $checked 条，点赞 $sequentialLiked 条，" +
                "收藏 $sequentialFavorited 条，评论 $sequentialCommented 条，" +
                "分析 $sequentialAnalyzed 条，跳过 $sequentialSkipped 条"
        )
        if (planActive) advancePlanStep()
    }

    /** 当前条处理完（已评论或话题不匹配跳过）后返回结果页试下一条。 */
    private fun backToResultsThenNextSequential() {
        if (!sequentialActive || executionCancelled) return
        sequentialPlanStep?.let { startPlanWatchdog(it) }
        emitRealtime(
            "依次执行第$sequentialIndex/共${sequentialMax}条已处理，返回结果页",
            alsoLog = true
        )
        executing = true
        runCatching { performGlobalAction(GLOBAL_ACTION_BACK) }
        mainHandler.postDelayed({
            if (executionCancelled || !sequentialActive) return@postDelayed
            awaitPageSettle(
                expectedStates = setOf(PageState.SEARCH_RESULTS, PageState.SEARCH_PAGE),
                expectedLabel = "搜索结果页",
                maxAttempts = 12,
                onOk = {
                    sequentialIndex++
                    openSequentialResult()
                },
                onFail = { state ->
                    sequentialActive = false
                    executing = false
                    val prefix = planFailurePrefix()
                    assistantFailure(
                        "${prefix}依次执行返回结果页失败（${state.describe("搜索结果页")}），已停止",
                        "手动返回搜索结果页后重新发指令"
                    )
                }
            )
        }, 900L)
    }

    private fun handleAssistantStepsComplete(category: CoordCategory, platform: String) {
        when (assistantKind) {
            "SEARCH" -> {
                statusLine = "助手执行中：读取搜索结果"
                updatePanelStatus()
                mainHandler.postDelayed({
                    if (!executionCancelled) extractAssistantSearchResults(assistantQuery, fallback = false)
                }, 2500L)
            }
            "MESSAGE" -> {
                statusLine = "助手执行中：验证消息是否发出"
                updatePanelStatus()
                mainHandler.postDelayed({
                    if (!executionCancelled) verifyAssistantMessageAfterSend()
                }, 1500L)
            }
            "COMMENT_REPLAY" -> {
                statusLine = "助手执行中：验证评论是否发出"
                updatePanelStatus()
                mainHandler.postDelayed({
                    if (!executionCancelled) verifyCommentAfterSend()
                }, 1500L)
            }
            else -> {
                executing = false
                assistantActive = false
                assistantKind = ""
                updatePanelStatus()
                notifyState()
            }
        }
    }

    private fun collectVisibleTexts(
        expectedPackage: String = defaultExpectedPackage()
    ): Pair<List<String>, List<String>> {
        val outside = mutableListOf<String>()
        val inputTexts = mutableListOf<String>()
        val scan = scanWindows(expectedPackage)
        val root = scan.textRoot ?: return outside to inputTexts
        if ((root.packageName?.toString() ?: "") == packageName) return outside to inputTexts
        val stack = ArrayDeque<AccessibilityNodeInfo>()
        stack.add(root)
        var visited = 0
        while (stack.isNotEmpty() && visited < 900) {
            val node = stack.removeLast()
            visited++
            val isPassword = runCatching { node.isPassword }.getOrDefault(false)
            if (!isPassword) {
                val text = node.text?.toString()?.trim().orEmpty()
                val desc = node.contentDescription?.toString()?.trim().orEmpty()
                if (node.isEditable) {
                    if (text.isNotBlank()) inputTexts.add(text)
                } else {
                    if (text.length >= 2) outside.add(text)
                    if (desc.length >= 2 && desc != text) outside.add(desc)
                }
            }
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { stack.add(it) }
            }
        }
        return outside.distinct() to inputTexts.distinct()
    }

    private fun extractAssistantSearchResults(query: String, fallback: Boolean) {
        val (outside, _) = collectVisibleTexts()
        val snippets = outside
            .map { it.replace(Regex("\\s+"), " ").take(120) }
            .filter { it.isNotBlank() }
            .take(20)
        executing = false
        if (snippets.isEmpty()) {
            assistantFailure(
                "结果页没有可见文字（期望=搜索结果文字，实际前台=${currentForegroundPackage().ifBlank { "未知" }}）",
                "确认页面加载完成或登录后重试；百度App路由需先在搜索/百度窗口标点"
            )
            return
        }
        val route = if (fallback) "网页回退路由" else "百度App路由"
        val resultText = buildString {
            appendLine("百度搜索「$query」结果（$route，前台=${currentForegroundPackage().ifBlank { "未知" }}）：")
            snippets.forEachIndexed { index, snippet -> appendLine("${index + 1}. $snippet") }
        }.trim().take(2000)
        CoordStore.appendLog(this, "助手搜索结果已回传：共 ${snippets.size} 条（$route）")
        AssistantResultStore.setResult(this, resultText)
        statusLine = "助手搜索完成：结果已回传"
        assistantActive = false
        assistantKind = ""
        updatePanelStatus()
        notifyState()
    }

    private fun resolveAssistantMessageInput(step: CoordStep): String {
        // 只读当前序号、不在此递增：重试同一输入步时不会误把发送人槽位消费掉；
        // 递增发生在 runInputStep 写入成功之后。v2 消息链按阶段显式传文字，不走这里。
        val seenIndex = assistantInputSeen
        return if (step.inputTemplate.isNotBlank()) {
            val resolved = step.inputTemplate
                .replace("{{recipient}}", assistantRecipient)
                .replace("{{message}}", assistantMessage)
            CoordStore.appendLog(this, "助手输入已替换：${step.name} 按模板填入")
            resolved
        } else if (seenIndex == 0) {
            CoordStore.appendLog(this, "助手输入已替换：${step.name} 填发送人")
            assistantRecipient
        } else {
            CoordStore.appendLog(this, "助手输入已替换：${step.name} 填消息内容")
            assistantMessage
        }
    }

    // ---------------- 助手消息链 v2：找联系人带校验，不盲点 ----------------
    private data class VisibleNodeText(
        val text: String,
        val bounds: Rect,
        val tapBounds: Rect,
        val editable: Boolean
    )

    private fun collectVisibleNodeTexts(
        expectedPackage: String = defaultExpectedPackage()
    ): List<VisibleNodeText> {
        val result = mutableListOf<VisibleNodeText>()
        val root = scanWindows(expectedPackage).textRoot ?: return result
        if ((root.packageName?.toString() ?: "") == packageName) return result
        val stack = ArrayDeque<AccessibilityNodeInfo>()
        stack.add(root)
        var visited = 0
        while (stack.isNotEmpty() && visited < 800) {
            val node = stack.removeLast()
            visited++
            val text = node.text?.toString()?.trim().orEmpty()
            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            val label = if (text.isNotBlank()) text else desc
            if (label.isNotBlank()) {
                val bounds = Rect()
                node.getBoundsInScreen(bounds)
                if (!bounds.isEmpty) {
                    var tapBounds = bounds
                    if (!node.isClickable) {
                        var parent = node.parent
                        var hops = 0
                        while (parent != null && hops < 4) {
                            if (parent.isClickable) {
                                val parentBounds = Rect()
                                parent.getBoundsInScreen(parentBounds)
                                if (!parentBounds.isEmpty) tapBounds = parentBounds
                                break
                            }
                            parent = parent.parent
                            hops++
                        }
                    }
                    result.add(VisibleNodeText(label, bounds, tapBounds, node.isEditable))
                }
            }
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { stack.add(it) }
            }
        }
        return result
    }

    private fun visibleOutsideSample(limit: Int = 8): String {
        val texts = collectVisibleNodeTexts()
            .filter { !it.editable }
            .map { it.text.replace(Regex("\\s+"), " ").take(40) }
            .distinct()
            .take(limit)
        return if (texts.isEmpty()) "无可见文字" else texts.joinToString("、")
    }

    private fun findEditableNode(
        expectedPackage: String = defaultExpectedPackage()
    ): AccessibilityNodeInfo? {
        val scan = scanWindows(expectedPackage)
        val root = scan.textRoot ?: return null
        if ((root.packageName?.toString() ?: "") == packageName) return null
        val focused = runCatching {
            root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        }.getOrNull()
        if (focused != null && focused.isEditable &&
            !runCatching { focused.isPassword }.getOrDefault(false)
        ) {
            return focused
        }
        val editables = mutableListOf<AccessibilityNodeInfo>()
        val stack = ArrayDeque<AccessibilityNodeInfo>()
        stack.add(root)
        var visited = 0
        while (stack.isNotEmpty() && visited < 900) {
            val node = stack.removeLast()
            visited++
            if (node.isEditable && !runCatching { node.isPassword }.getOrDefault(false)) {
                val bounds = Rect()
                node.getBoundsInScreen(bounds)
                if (!bounds.isEmpty && node.isVisibleToUser && node.isEnabled) {
                    editables += node
                }
            }
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { stack.add(it) }
            }
        }
        return editables.maxWithOrNull(
            compareBy<AccessibilityNodeInfo> { if (it.isFocused) 1 else 0 }
                .thenBy { if (it.text?.toString()?.isNotBlank() == true) 1 else 0 }
                .thenBy {
                    val bounds = Rect()
                    it.getBoundsInScreen(bounds)
                    bounds.bottom
                }
                .thenBy {
                    val bounds = Rect()
                    it.getBoundsInScreen(bounds)
                    bounds.width()
                }
        )
    }

    private fun currentInputText(
        expectedPackage: String = defaultExpectedPackage()
    ): String {
        val node = findEditableNode(expectedPackage) ?: return ""
        return node.text?.toString()?.trim().orEmpty()
    }

    private fun tapAtPoint(
        xPx: Float,
        yPx: Float,
        label: String = "未命名按钮",
        recognizedAs: String = "未识别",
        onDone: () -> Unit,
        onFail: (String) -> Unit,
        gestureAttempt: Int = 0,
        shouldRetry: () -> Boolean = { true }
    ) {
        if (executionCancelled) return
        val size = displaySize()
        if (gestureAttempt == 0) {
            emitRealtime(
                RealtimeStatusFormatter.clicked(
                    label,
                    if (size.first > 0) xPx / size.first else 0f,
                    if (size.second > 0) yPx / size.second else 0f,
                    recognizedAs
                ),
                alsoLog = true
            )
        }
        val path = Path().apply {
            moveTo(xPx, yPx)
            lineTo(xPx + 1f, yPx + 1f)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, 90L))
            .build()
        fun retryOrFail(reason: String) {
            setOverlaysTouchable(true)
            val coord = if (size.first > 0 && size.second > 0) {
                "(${(xPx / size.first * 100).toInt()}%,${(yPx / size.second * 100).toInt()}%)"
            } else {
                "未知坐标"
            }
            if (!executionCancelled &&
                GestureRetryPolicy.shouldRetry(gestureAttempt, cancelledOrRejected = true) &&
                runCatching { shouldRetry() }.getOrDefault(true)
            ) {
                emitRealtime(
                    "手势取消重试：$label 坐标=$coord，原因=$reason，第${gestureAttempt + 1}次重试",
                    alsoLog = true
                )
                mainHandler.postDelayed({
                    if (!executionCancelled) {
                        tapAtPoint(
                            xPx, yPx, label, recognizedAs, onDone, onFail,
                            gestureAttempt + 1, shouldRetry
                        )
                    }
                }, GestureRetryPolicy.delayMs(gestureAttempt))
            } else {
                emitRealtime(
                    "点击失败：$label 坐标=$coord，原因=$reason（已重试${gestureAttempt}次）；" +
                        "下一步：确认目标页面后重试",
                    alsoLog = true
                )
                onFail("$reason（已重试${gestureAttempt}次，坐标=$coord）")
            }
        }
        setOverlaysTouchable(false)
        val dispatched = dispatchGesture(
            gesture,
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    setOverlaysTouchable(true)
                    onDone()
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    retryOrFail("系统取消了手势派发")
                }
            },
            mainHandler
        )
        if (!dispatched) {
            retryOrFail("手势派发被系统拒绝（dispatchGesture 返回 false）")
        }
    }

    private fun tapCoordStep(step: CoordStep, onDone: () -> Unit, onFail: (String) -> Unit) {
        val (dispW, dispH) = displaySize()
        tapAtPoint(
            step.xFrac * dispW,
            step.yFrac * dispH,
            label = step.name,
            recognizedAs = "保存点位/已记录点位（${step.action.label}）",
            onDone = onDone,
            onFail = onFail
        )
    }

    private fun tapBoundsCenter(
        bounds: Rect,
        label: String = "可见按钮",
        recognizedAs: String = "可见文字匹配",
        onDone: () -> Unit,
        onFail: (String) -> Unit
    ) {
        tapAtPoint(
            bounds.exactCenterX(),
            bounds.exactCenterY(),
            label = label,
            recognizedAs = recognizedAs,
            onDone = onDone,
            onFail = onFail
        )
    }

    /** 写入文字并回读校验：目标窗口输入框 SET_TEXT，失败再剪贴板粘贴。 */
    private fun writeTextVerified(
        text: String,
        focusAttempt: Int,
        onOk: () -> Unit,
        onFail: (String) -> Unit
    ) {
        if (executionCancelled) return
        val expectedPackage = defaultExpectedPackage()
        val scan = scanWindows(expectedPackage)
        reportWindowScan(scan)
        val node = findEditableNode(expectedPackage)
        if (node == null) {
            if (focusAttempt < 12) {
                if (focusAttempt == 0) {
                    emitRealtime(
                        "正在等待输入框：${scan.selection.summary()}；" +
                            "目标窗口内暂未找到可编辑输入框"
                    )
                }
                mainHandler.postDelayed({ writeTextVerified(text, focusAttempt + 1, onOk, onFail) }, 250L)
            } else {
                val (_, recognition, size) = semanticRecognitionNow(expectedPackage)
                saveInputSendDiagnostic("输入框", scan, recognition, size)
                onFail("目标窗口内没有可输入的焦点框；${scan.selection.summary()}")
            }
            return
        }
        emitRealtime(
            if (node.isFocused) {
                "输入框已获焦点：目标窗口=${node.packageName}，键盘窗口=" +
                    if (scan.selection.keyboardPresent) "已打开" else "未打开"
            } else {
                "已找到输入框但未获焦点：目标窗口=${node.packageName}，先请求焦点"
            },
            alsoLog = true
        )
        if (!node.isFocused) {
            runCatching { node.performAction(AccessibilityNodeInfo.ACTION_FOCUS) }
        }
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        val setTextOk = runCatching {
            node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        }.getOrDefault(false)
        emitRealtime("输入尝试：ACTION_SET_TEXT 返回=$setTextOk，正在回读", alsoLog = true)
        mainHandler.postDelayed({
            if (executionCancelled) return@postDelayed
            val actual = currentInputText(expectedPackage)
            emitRealtime(
                "输入回读：SET_TEXT 后实际「${actual.take(40)}」",
                alsoLog = true
            )
            if (ContactMatcher.normalize(actual) == ContactMatcher.normalize(text)) {
                onOk()
                return@postDelayed
            }
            val retryNode = findEditableNode(expectedPackage)
            if (retryNode == null) {
                val (retryScan, recognition, size) = semanticRecognitionNow(expectedPackage)
                saveInputSendDiagnostic("输入框", retryScan, recognition, size)
                onFail(actual.ifBlank { "输入框为空" })
                return@postDelayed
            }
            val clearArgs = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "")
            }
            runCatching { retryNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, clearArgs) }
            runCatching {
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("assistant", text))
            }
            val pasteOk = runCatching {
                retryNode.performAction(AccessibilityNodeInfo.ACTION_PASTE)
            }.getOrDefault(false)
            emitRealtime("输入尝试：剪贴板粘贴返回=$pasteOk，正在回读", alsoLog = true)
            mainHandler.postDelayed({
                if (executionCancelled) return@postDelayed
                val actualAfterPaste = currentInputText(expectedPackage)
                emitRealtime(
                    "输入回读：粘贴后实际「${actualAfterPaste.take(40)}」",
                    alsoLog = true
                )
                if (ContactMatcher.normalize(actualAfterPaste) == ContactMatcher.normalize(text)) {
                    onOk()
                } else {
                    val (retryScan, recognition, size) = semanticRecognitionNow(expectedPackage)
                    saveInputSendDiagnostic("输入框", retryScan, recognition, size)
                    onFail(actualAfterPaste.ifBlank { "输入框为空" })
                }
            }, 350L)
        }, 350L)
    }

    private fun assistantMessageStageFail(resultTextIn: String) {
        val resultText = planFailurePrefix() + resultTextIn
        executing = false
        CoordStore.appendLog(this, resultText)
        AssistantResultStore.setResult(this, resultText)
        statusLine = resultText.take(60)
        assistantActive = false
        assistantKind = ""
        updatePanelStatus()
        notifyState()
    }

    fun assistantSendMessage(platformLabel: String, recipient: String, message: String) {
        if (executing) {
            AssistantResultStore.setResult(this, "助手消息未验证：已有执行进行中，未发送；下一步：等当前执行结束或停止后重试")
            CoordStore.appendLog(this, "助手消息被拒绝：已有执行进行中")
            return
        }
        val platform = CoordStore.canonicalPlatform(platformLabel)
        assistantKind = "MESSAGE"
        assistantPlatformLabel = platform
        assistantRecipient = recipient.trim()
        assistantMessage = message.trim()
        assistantInputSeen = 0
        executionExpectedPackage = PlatformRegistry.packageFor(platform)
        if (platform !in listOf("QQ", "微信/视频号", "Telegram")) {
            assistantActive = true
            assistantFailure(
                "助手消息只支持QQ、微信和Telegram，当前平台=$platform",
                "在确认卡选择QQ、微信或Telegram后重试"
            )
            return
        }
        if (assistantRecipient.isBlank() || assistantMessage.isBlank()) {
            assistantActive = true
            assistantFailure("发送人或消息内容为空", "补齐发送人和消息内容后重新确认")
            return
        }
        val pkg = executionExpectedPackage
        if (!InstalledApps.isInstalled(this, pkg)) {
            assistantActive = true
            assistantFailure("$platform 未安装（期望包名=$pkg）", "安装 $platform 后重试")
            return
        }
        val intent = packageManager.getLaunchIntentForPackage(pkg)
        if (intent == null) {
            assistantActive = true
            assistantFailure("$platform 没有可启动入口（$pkg）", "确认 $platform 能从桌面打开后重试")
            return
        }
        val steps = CoordStore.loadSteps(this, CoordCategory.ASSISTANT_MESSAGE, platform)
        val recipientInputIndex = steps.indexOfFirst {
            it.action == StepAction.INPUT && it.inputTemplate.contains("{{recipient}}")
        }.let { if (it >= 0) it else steps.indexOfFirst { step -> step.action == StepAction.INPUT } }
        val messageInputIndex = steps.indexOfFirst {
            it.action == StepAction.INPUT && it.inputTemplate.contains("{{message}}")
        }.let { idx ->
            if (idx >= 0) idx else steps.indices.firstOrNull { i ->
                i > recipientInputIndex && steps[i].action == StepAction.INPUT
            } ?: -1
        }
        val searchTapStep = if (recipientInputIndex > 0) {
            steps.take(recipientInputIndex).firstOrNull {
                it.action == StepAction.TAP || it.action == StepAction.LONG_PRESS
            }
        } else {
            null
        }
        val sendTapStep = if (messageInputIndex >= 0) {
            steps.drop(messageInputIndex + 1).firstOrNull {
                it.action == StepAction.TAP || it.action == StepAction.LONG_PRESS
            }
        } else {
            null
        }
        executing = true
        executionCancelled = false
        assistantActive = true
        executionPlatform = platform
        currentCategory = CoordCategory.ASSISTANT_MESSAGE
        currentPlatform = platform
        statusLine = "助手执行中：打开$platform 发送消息"
        CoordStore.appendLog(this, "助手消息开始：平台=$platform 发送人=$assistantRecipient（已在助手确认），点位辅助 ${steps.size} 步（联系人按文字匹配选择，不盲点）")
        CoordStore.appendLog(this, "$platform 执行：只打开平台，跳过链接和附件打开，搜联系人并核对收件人后发送")
        hidePanel()
        updatePanelStatus()
        notifyState()
        runCatching {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(intent)
        }.onFailure {
            executing = false
            assistantFailure("打开平台失败：${it.javaClass.simpleName} ${it.message}", "检查 $platform 状态后重试")
            return
        }
        waitForAssistantForeground(pkg, 0, onOk = {
            assistantMessageStageSearchEntry(platform, pkg, searchTapStep, sendTapStep)
        }, onFail = { reason ->
            executing = false
            assistantFailure(reason, "确认 $platform 已打开后重新确认发送")
        })
    }

    private fun assistantMessageStageSearchEntry(
        platform: String,
        pkg: String,
        searchTapStep: CoordStep?,
        sendTapStep: CoordStep?
    ) {
        if (executionCancelled) return
        statusLine = "助手执行中：进入$platform 搜索"
        updatePanelStatus()
        notifyState()
        val afterEntry: () -> Unit = {
            mainHandler.postDelayed({
                assistantMessageStageRecipientInput(platform, pkg, sendTapStep)
            }, 600L)
        }
        if (searchTapStep != null) {
            CoordStore.appendLog(this, "助手联系人搜索入口：使用已标点位 ${searchTapStep.name}")
            tapCoordStep(searchTapStep, onDone = afterEntry, onFail = { reason ->
                assistantMessageStageFail("助手联系人未找到：搜索入口点位派发失败（期望=$platform 搜索框，实际=$reason；下一步：手动点搜索框后重试，未发送）")
            })
            return
        }
        val searchNode = collectVisibleNodeTexts().firstOrNull { node ->
            !node.editable && (ContactMatcher.normalize(node.text) == "搜索" ||
                ContactMatcher.normalize(node.text) == "search")
        }
        if (searchNode != null) {
            CoordStore.appendLog(this, "助手联系人搜索入口：按可见文字「${searchNode.text}」进入")
            tapBoundsCenter(searchNode.tapBounds, label = "搜索入口「${searchNode.text}」", recognizedAs = "搜索入口", onDone = afterEntry, onFail = { reason ->
                assistantMessageStageFail("助手联系人未找到：搜索入口派发失败（期望=$platform 搜索框，实际=$reason；下一步：手动点搜索框后重试，未发送）")
            })
            return
        }
        val semanticSearch = semanticRecognitionNow(pkg).second
            .match(SemanticRole.SEARCH_ENTRY)
        if (semanticSearch != null) {
            CoordStore.appendLog(
                this,
                "助手联系人搜索入口：单服务识别搜索图标，证据=${semanticSearch.evidence}"
            )
            tapSemanticCandidate(semanticSearch, onDone = afterEntry, onFail = { reason ->
                assistantMessageStageFail("助手联系人未找到：搜索入口派发失败（期望=$platform 搜索框，实际=$reason；下一步：手动点搜索图标后重试，未发送）")
            })
            return
        }
        if (findEditableNode() != null) {
            CoordStore.appendLog(this, "助手联系人搜索入口：当前已有输入框，直接输入发送人")
            afterEntry()
            return
        }
        assistantMessageStageFail(
            "助手联系人未找到：缺少搜索入口（期望=$platform 搜索框，实际可见=${visibleOutsideSample()}；下一步：在助手消息窗口补标搜索框点击，未发送）"
        )
    }

    private fun assistantMessageStageRecipientInput(platform: String, pkg: String, sendTapStep: CoordStep?) {
        if (executionCancelled) return
        statusLine = "助手执行中：输入发送人 $assistantRecipient"
        updatePanelStatus()
        notifyState()
        emitRealtime("正在输入：联系人「$assistantRecipient」")
        writeTextVerified(assistantRecipient, 0, onOk = {
            emitRealtime(RealtimeStatusFormatter.inputWritten("联系人搜索框", assistantRecipient))
            CoordStore.appendLog(this, "助手联系人输入已确认：输入框=${currentInputText()}")
            assistantMessageStageFindContact(platform, pkg, sendTapStep, 0)
        }, onFail = { actual ->
            assistantMessageStageFail(
                "助手联系人输入未确认（期望=$assistantRecipient，实际输入框=$actual；下一步：手动点搜索框后重试，未发送）"
            )
        })
    }

    private fun assistantMessageStageFindContact(
        platform: String,
        pkg: String,
        sendTapStep: CoordStep?,
        attempt: Int
    ) {
        if (executionCancelled) return
        val nodes = collectVisibleNodeTexts().filter { !it.editable }
        val matchedText = ContactMatcher.bestMatch(nodes.map { it.text }, assistantRecipient)
        if (matchedText != null) {
            val matchedNode = nodes.first { it.text == matchedText }
            emitRealtime("识别成功：联系人「$matchedText」")
            CoordStore.appendLog(this, "助手联系人已找到：$matchedText")
            statusLine = "助手执行中：打开联系人 $matchedText"
            updatePanelStatus()
            notifyState()
            tapBoundsCenter(matchedNode.tapBounds, label = "联系人「$matchedText」", recognizedAs = "联系人", onDone = {
                assistantMessageStageVerifyChat(platform, pkg, sendTapStep, 0)
            }, onFail = { reason ->
                assistantMessageStageFail("助手联系人校验失败（期望聊天=$assistantRecipient，实际=联系人点击派发失败：$reason；下一步：手动打开该联系人聊天后重试，未发送）")
            })
            return
        }
        if (attempt >= 24) {
            assistantMessageStageFail(
                "助手联系人未找到（期望=$assistantRecipient，实际可见=${visibleOutsideSample()}；下一步：核对备注名拼写（含英文大小写/空格）或手动确认该联系人存在，未发送）"
            )
            return
        }
        mainHandler.postDelayed({
            assistantMessageStageFindContact(platform, pkg, sendTapStep, attempt + 1)
        }, 250L)
    }

    private fun assistantMessageStageVerifyChat(
        platform: String,
        pkg: String,
        sendTapStep: CoordStep?,
        attempt: Int
    ) {
        if (executionCancelled) return
        val foregroundOk = scanWindows(pkg).targetFound
        val nodes = collectVisibleNodeTexts()
        val recipientVisible = nodes.any { !it.editable && ContactMatcher.exactMatches(it.text, assistantRecipient) }
        val searchBoxStillHoldsRecipient = nodes.any {
            it.editable && ContactMatcher.normalize(it.text) == ContactMatcher.normalize(assistantRecipient)
        }
        if (foregroundOk && recipientVisible && !searchBoxStillHoldsRecipient) {
            CoordStore.appendLog(this, "助手联系人校验通过：聊天页可见 $assistantRecipient")
            assistantMessageStageMessageInput(platform, pkg, sendTapStep)
            return
        }
        if (attempt >= 12) {
            assistantMessageStageFail(
                "助手联系人校验失败（期望聊天=$assistantRecipient，实际可见=${visibleOutsideSample()}；下一步：手动打开该联系人聊天后重试，未发送）"
            )
            return
        }
        mainHandler.postDelayed({
            assistantMessageStageVerifyChat(platform, pkg, sendTapStep, attempt + 1)
        }, 250L)
    }

    private fun assistantMessageStageMessageInput(platform: String, pkg: String, sendTapStep: CoordStep?) {
        if (executionCancelled) return
        statusLine = "助手执行中：输入消息"
        updatePanelStatus()
        notifyState()
        val editable = findEditableNode()
        val focusThenWrite: () -> Unit = {
            emitRealtime("正在输入：消息「${assistantMessage.take(40)}」")
            writeTextVerified(assistantMessage, 0, onOk = {
                emitRealtime(RealtimeStatusFormatter.inputWritten("消息输入框", assistantMessage))
                CoordStore.appendLog(this, "助手消息输入已确认：输入框文字与消息一致")
                assistantMessageStageSend(platform, pkg, sendTapStep)
            }, onFail = { actual ->
                assistantMessageStageFail(
                    "助手消息输入未确认（期望=$assistantMessage，实际输入框=$actual；下一步：手动点消息输入框后重试，未发送）"
                )
            })
        }
        if (editable != null) {
            val bounds = Rect()
            editable.getBoundsInScreen(bounds)
            if (!bounds.isEmpty) {
                tapBoundsCenter(bounds, label = "消息输入框", recognizedAs = "输入框", onDone = {
                    mainHandler.postDelayed({ focusThenWrite() }, 300L)
                }, onFail = { focusThenWrite() })
                return
            }
        }
        focusThenWrite()
    }

    private fun assistantMessageStageSend(platform: String, pkg: String, sendTapStep: CoordStep?) {
        if (executionCancelled) return
        val recipientStillVisible = collectVisibleNodeTexts().any {
            !it.editable && ContactMatcher.exactMatches(it.text, assistantRecipient)
        }
        if (!recipientStillVisible || currentForegroundPackage() != pkg) {
            assistantMessageStageFail(
                "助手联系人校验失败（期望聊天=$assistantRecipient，实际可见=${visibleOutsideSample()}；下一步：手动打开该联系人聊天后重试，未发送）"
            )
            return
        }
        statusLine = "助手执行中：发送消息"
        updatePanelStatus()
        notifyState()
        val afterSend: () -> Unit = {
            mainHandler.postDelayed({
                if (!executionCancelled) verifyAssistantMessageAfterSend()
            }, 1500L)
        }
        val sendNode = collectVisibleNodeTexts().firstOrNull { node ->
            !node.editable && (ContactMatcher.normalize(node.text) == "发送" ||
                ContactMatcher.normalize(node.text) == "send")
        }
        if (sendNode != null) {
            CoordStore.appendLog(this, "助手发送入口：按可见文字「${sendNode.text}」发送")
            tapBoundsCenter(sendNode.tapBounds, label = "发送按钮「${sendNode.text}」", recognizedAs = "发送", onDone = afterSend, onFail = { reason ->
                assistantMessageStageFail("助手消息未验证：发送点击派发失败（实际=$reason；下一步：手动点发送后核对，未按已发送计）")
            })
            return
        }
        val semanticSend = semanticRecognitionNow(pkg).second.match(SemanticRole.SEND)
        if (semanticSend != null) {
            CoordStore.appendLog(
                this,
                "助手发送入口：单服务识别发送按钮，证据=${semanticSend.evidence}"
            )
            tapSemanticCandidate(semanticSend, onDone = afterSend, onFail = { reason ->
                assistantMessageStageFail("助手消息未验证：发送点击派发失败（实际=$reason；下一步：手动点发送后核对，未按已发送计）")
            })
            return
        }
        if (sendTapStep != null) {
            CoordStore.appendLog(this, "助手发送入口：使用已标发送点位 ${sendTapStep.name}")
            tapCoordStep(sendTapStep, onDone = afterSend, onFail = { reason ->
                assistantMessageStageFail("助手消息未验证：发送点位派发失败（实际=$reason；下一步：手动点发送后核对，未按已发送计）")
            })
            return
        }
        assistantMessageStageFail(
            "助手消息未验证：缺少发送入口（期望=发送按钮，实际可见=${visibleOutsideSample()}；下一步：在助手消息窗口补标发送按钮点击，未发送）"
        )
    }

    private fun verifyAssistantMessageAfterSend() {
        val message = assistantMessage
        val (outside, inputTexts) = collectVisibleTexts()
        val outsideContains = outside.any {
            it.contains(message) || (message.length >= 8 && it.contains(message.take(8)))
        }
        val inputCleared = inputTexts.none { it.contains(message) }
        val observed = "输入框外${if (outsideContains) "已出现消息" else "未出现消息"}，输入框${if (inputCleared) "已清空" else "仍有消息文字"}，实际前台=${currentForegroundPackage().ifBlank { "未知" }}"
        executing = false
        if (outsideContains && inputCleared) {
            emitRealtime(RealtimeStatusFormatter.pageChanged(true, "消息已出现在输入框外且输入框已清空"))
            CoordStore.appendLog(this, "助手消息已验证发出：平台=$assistantPlatformLabel 发送人=$assistantRecipient，消息已在输入框外出现且输入框已清空")
            AssistantResultStore.setResult(this, "消息已验证发出：$assistantPlatformLabel 给 $assistantRecipient，内容「$message」已在输入框外出现且输入框已清空")
            statusLine = "助手消息已验证发出"
            assistantActive = false
            assistantKind = ""
            if (planActive) advancePlanStep()
        } else {
            assistantFailure("验证未通过（$observed）", "查看目标App页面，手动确认或补标发送点后重试；未按已发送计")
            return
        }
        updatePanelStatus()
        notifyState()
    }

    // ---------------- 连续发送队列（v5.8.1） ----------------
    fun startCommentQueue() {
        if (queueRunning && !queuePaused) {
            emitRealtime("连续发送队列已在运行，未重复启动", alsoLog = true)
            return
        }
        if (executing && queueCurrentId == null) {
            emitRealtime("连续发送队列未启动：已有其他任务执行中；下一步：等任务结束或停止后再开始队列", alsoLog = true)
            return
        }
        val state = CommentQueueStore.load(this)
        val blockMessage = state.startBlockMessage()
        if (blockMessage != null) {
            queueRunning = false
            queuePaused = false
            emitRealtime("连续发送未开始：$blockMessage", alsoLog = true)
            AssistantResultStore.setResult(this, "连续发送未开始：$blockMessage")
            return
        }
        queuePaused = false
        queueRunning = true
        emitRealtime(
            "连续发送开始：${state.progressText()}；一条验证成功才进下一条，失败立即停",
            alsoLog = true
        )
        runNextQueueItem()
    }

    fun pauseCommentQueue() {
        if (!queueRunning) {
            emitRealtime("暂停队列未执行：连续发送队列未运行")
            return
        }
        queuePaused = true
        queueNextRunnable?.let { mainHandler.removeCallbacks(it) }
        queueNextRunnable = null
        emitRealtime(
            if (queueCurrentId != null) {
                "连续发送已暂停：当前条验证完成后停，不再进下一条；点继续队列恢复"
            } else {
                "连续发送已暂停：点继续队列从待发送条目恢复，已验证条目不重发"
            },
            alsoLog = true
        )
    }

    fun resumeCommentQueue() {
        if (!queueRunning) {
            startCommentQueue()
            return
        }
        if (!queuePaused) {
            emitRealtime("继续队列未执行：队列未暂停")
            return
        }
        queuePaused = false
        emitRealtime("连续发送继续：从失败/待发送条目恢复，已验证条目不重发", alsoLog = true)
        if (queueCurrentId == null && !executing) runNextQueueItem()
    }

    fun stopCommentQueue() {
        val currentId = queueCurrentId
        queueRunning = false
        queuePaused = false
        queueCurrentId = null
        queueNextRunnable?.let { mainHandler.removeCallbacks(it) }
        queueNextRunnable = null
        if (currentId != null) {
            val state = CommentQueueStore.load(this)
                .markFailed(currentId, "用户停止队列（未验证发送，恢复时重试本条）", System.currentTimeMillis())
            CommentQueueStore.save(this, state)
            stopExecution()
        }
        emitRealtime(
            "连续发送已停止：不再执行后续条目；已验证条目不重发，恢复从失败/待发送条目继续",
            alsoLog = true
        )
    }

    private fun runNextQueueItem() {
        if (!queueRunning || queuePaused) return
        val state = CommentQueueStore.load(this)
        val next = state.nextRunnable()
        if (next == null) {
            queueRunning = false
            queueCurrentId = null
            val blockMessage = state.startBlockMessage()
            if (blockMessage != null) {
                emitRealtime("连续发送未开始：$blockMessage", alsoLog = true)
                AssistantResultStore.setResult(this, "连续发送未开始：$blockMessage")
            } else {
                emitRealtime(
                    "连续发送完成：${state.progressText()}，全部已验证发送",
                    alsoLog = true
                )
                AssistantResultStore.setResult(this, "连续发送完成：全部条目已验证发送")
            }
            return
        }
        if (next.content.isBlank()) {
            val failed = state.markFailed(next.id, "评论内容为空", System.currentTimeMillis())
            CommentQueueStore.save(this, failed)
            queueRunning = false
            emitRealtime(
                "连续发送已停止：${failed.progressText(next.id)}，本条失败=评论内容为空；" +
                    "下一步：在连续发送页补齐内容后点开始队列恢复",
                alsoLog = true
            )
            return
        }
        val running = state.markRunning(next.id, System.currentTimeMillis())
        if (!CommentQueueStore.save(this, running)) {
            queueRunning = false
            emitRealtime("连续发送已停止：队列状态保存失败，未发送本条", alsoLog = true)
            return
        }
        queueCurrentId = next.id
        emitRealtime(
            "连续发送进度：${running.progressText(next.id)}；当前=${next.platform}「${next.content.take(40)}」" +
                if (next.link.isBlank()) "（当前视频）" else "（链接）",
            alsoLog = true
        )
        assistantSendComment(next.platform, next.content, next.link.ifBlank { null }, false)
    }

    private fun onQueueItemVerified() {
        val currentId = queueCurrentId ?: return
        queueCurrentId = null
        val state = CommentQueueStore.load(this)
            .markVerified(currentId, System.currentTimeMillis())
        CommentQueueStore.save(this, state)
        val next = state.nextRunnable()
        emitRealtime(
            "连续发送进度：${state.progressText(currentId)}，本条已验证发送" +
                when {
                    next == null -> "；队列全部完成"
                    queuePaused -> "；已暂停，不进下一条"
                    !queueRunning -> "；队列已停止，不进下一条"
                    else -> "；${state.intervalSeconds} 秒后下一条"
                },
            alsoLog = true
        )
        if (next == null) {
            queueRunning = false
            AssistantResultStore.setResult(this, "连续发送完成：全部条目已验证发送")
            return
        }
        if (!queueRunning || queuePaused) return
        val runnable = Runnable {
            queueNextRunnable = null
            runNextQueueItem()
        }
        queueNextRunnable = runnable
        mainHandler.postDelayed(runnable, state.intervalSeconds.coerceIn(1, 3600) * 1000L)
    }

    private fun onQueueItemFailed(reason: String) {
        val currentId = queueCurrentId ?: return
        queueCurrentId = null
        queueRunning = false
        queuePaused = false
        queueNextRunnable?.let { mainHandler.removeCallbacks(it) }
        queueNextRunnable = null
        val state = CommentQueueStore.load(this)
            .markFailed(currentId, reason, System.currentTimeMillis())
        CommentQueueStore.save(this, state)
        emitRealtime(
            "连续发送已停止：${state.progressText(currentId)}，本条失败，未进下一条；" +
                "原因=${reason.take(160)}；下一步：处理后点开始队列从本条恢复，已验证条目不重发",
            alsoLog = true
        )
    }

    private fun securityPromptVisible(): String? {
        val (outside, _) = collectVisibleTexts(executionExpectedPackage)
        val prompts = listOf(
            "验证码", "安全验证", "请完成验证", "滑动验证", "账号异常", "登录已过期",
            "请先登录", "登录后", "Sign in", "Log in", "not available in your",
            "所在地区", "地区限制", "服务不可用"
        )
        return outside.firstOrNull { text -> prompts.any { text.contains(it) } }?.take(60)
    }

    // ---------------- 助手评论链（单服务语义识别优先，保存点位仅兜底） ----------------
    private fun commentFail(resultTextIn: String) {
        if (sequentialActive && sequentialReturnToResults && !queueRunning) {
            // v5.9.1：逐条检查中评论失败不结束会话，停在当前条等下令。
            sequentialAwaitingUser = true
            executing = false
            assistantActive = false
            assistantKind = ""
            commentTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
            commentTimeoutRunnable = null
            commentPendingStep = ""
            val msg = ReviewSessionCommand.commentFailureStayMessage(
                sequentialIndex, sequentialMax, resultTextIn.take(300)
            )
            CoordStore.appendLog(this, msg)
            AssistantResultStore.setResult(this, msg)
            emitRealtime(msg, alsoLog = true)
            statusLine = msg.take(60)
            updatePanelStatus()
            notifyState()
            sequentialPlanStep?.let { startPlanWatchdog(it) }
            return
        }
        if (sequentialActive) {
            emitRealtime(
                "依次执行第$sequentialIndex/共${sequentialMax}条失败，已停止，不跳过继续",
                alsoLog = true
            )
            sequentialActive = false
        }
        val resultText = planFailurePrefix() + resultTextIn
        executing = false
        onQueueItemFailed(resultText)
        emitRealtime("执行失败：$resultText")
        if (commentPlatform.isNotBlank() && commentContent.isNotBlank()) {
            persistLearnedResult(resultText)
        }
        commentTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        commentTimeoutRunnable = null
        commentPendingStep = ""
        CoordStore.appendLog(this, resultText)
        AssistantResultStore.setResult(this, resultText)
        statusLine = resultText.take(60)
        assistantActive = false
        assistantKind = ""
        updatePanelStatus()
        notifyState()
    }


    private fun learnedPointFromCandidate(
        stage: LearnedCommentStage,
        candidate: SemanticCandidate
    ): LearnedCommentPoint {
        val size = displaySize()
        return LearnedCommentPoint(
            stage = stage,
            xFrac = candidate.centerXFraction(size.first),
            yFrac = candidate.centerYFraction(size.second),
            evidence = "${candidate.role.label}：${candidate.evidence}",
            confidencePercent = candidate.confidencePercent,
            verifiedAtMillis = System.currentTimeMillis(),
            verified = true
        )
    }

    private fun learnedPointFromStep(
        stage: LearnedCommentStage,
        step: CoordStep,
        evidence: String
    ): LearnedCommentPoint = LearnedCommentPoint(
        stage = stage,
        xFrac = step.xFrac,
        yFrac = step.yFrac,
        evidence = evidence,
        confidencePercent = 60,
        verifiedAtMillis = System.currentTimeMillis(),
        verified = true
    )

    private fun persistLearnedStage(stage: LearnedCommentStage, point: LearnedCommentPoint?, result: String) {
        if (point == null) {
            emitRealtime("记录保存失败：${stage.label}已验证但没有可保存坐标；下一步：重新执行一次，未按已记录计", alsoLog = true)
            return
        }
        val saved = LearnedCommentStore.saveStage(
            this, commentPlatform, commentContent, commentLink, point, result
        )
        if (saved.success) {
            commentLearnedRecord = saved.record
            emitRealtime(saved.summary, alsoLog = true)
        } else {
            emitRealtime(saved.summary, alsoLog = true)
        }
    }

    private fun persistLearnedResult(result: String) {
        if (commentPlatform.isBlank()) return
        val saved = LearnedCommentStore.saveResult(
            this, commentPlatform, commentContent, commentLink, result
        )
        if (saved.success) {
            commentLearnedRecord = saved.record
            emitRealtime(saved.summary, alsoLog = true)
        } else {
            emitRealtime(saved.summary, alsoLog = true)
        }
    }

    private fun learnedFallbackStep(stage: LearnedCommentStage): CoordStep? {
        // 视频流学到的坐标不盲用到搜索/详情等其他页面；非视频页只用语义识别。
        if (commentPageState !in setOf(
                PageState.VIDEO_FEED, PageState.VIDEO_DETAIL,
                PageState.COMMENT_PANEL, PageState.UNKNOWN
            )
        ) {
            return null
        }
        val point = commentLearnedRecord?.points?.get(stage)?.takeIf { it.verified } ?: return null
        return CoordStep(
            id = stage.ordinal + 1L,
            name = "已记录${stage.label}",
            action = if (stage == LearnedCommentStage.INPUT) StepAction.INPUT else StepAction.TAP,
            xFrac = point.xFrac,
            yFrac = point.yFrac,
            durationMs = 90L
        )
    }

    /** 搜索链路：在当前视频详情页直接评论，重新语义识别，不复用视频流坐标。 */
    private fun startCommentOnCurrentPage(platformLabel: String, content: String) {
        val platform = CoordStore.canonicalPlatform(platformLabel)
        assistantKind = "COMMENT_SEMANTIC"
        assistantPlatformLabel = platform
        commentPlatform = platform
        commentContent = content.trim()
        commentLink = ""
        commentForceRecapture = true
        commentRecaptureTried = false
        commentSavedSteps = null
        commentSavedFolder = ""
        commentEntryCandidate = null
        commentInputCandidate = null
        commentSendCandidate = null
        commentEntryFallbackStep = null
        commentInputFallbackStep = null
        commentSendFallbackStep = null
        commentLearnedRecord = LearnedCommentStore.load(this, platform)
        LearnedCommentStore.saveConfig(
            this, platform, commentContent, "", "执行中：搜索链路等待评论验证"
        )
        CoordStore.setText(this, CoordCategory.COMMENT, commentContent, platform)
        executing = true
        executionCancelled = false
        assistantActive = true
        executionPlatform = platform
        currentCategory = CoordCategory.COMMENT
        currentPlatform = platform
        statusLine = "助手执行中：当前页面评论「${commentContent.take(30)}」"
        hidePanel()
        updatePanelStatus()
        notifyState()
        awaitPageSettle(
            expectedStates = setOf(
                PageState.VIDEO_DETAIL, PageState.VIDEO_FEED, PageState.COMMENT_PANEL
            ),
            expectedLabel = "视频详情/评论区",
            onOk = { state ->
                commentPageState = state.state
                startSemanticCommentEntry()
            },
            onFail = { state ->
                commentFail(
                    "助手评论未验证：当前页面不是可评论视频页" +
                        "（${state.describe("视频详情/评论区")}）；下一步：打开视频结果后重试，未发送"
                )
            }
        )
    }

    fun assistantSendComment(platformLabel: String, content: String, link: String?, forceRecapture: Boolean) {
        if (executing) {
            AssistantResultStore.setResult(this, "助手评论未验证：已有执行进行中，未发送；下一步：等当前执行结束或停止后重试")
            CoordStore.appendLog(this, "助手评论被拒绝：已有执行进行中")
            return
        }
        val platform = CoordStore.canonicalPlatform(platformLabel)
        assistantKind = "COMMENT_SEMANTIC"
        assistantPlatformLabel = platform
        commentPlatform = platform
        commentContent = content.trim()
        commentLink = link.orEmpty().trim()
        commentForceRecapture = forceRecapture
        commentRecaptureTried = false
        executionExpectedPackage = PlatformRegistry.packageFor(platform)
        if (platform !in PlatformRegistry.commentPlatformLabels) {
            assistantActive = true
            commentFail(
                "助手评论未验证：只支持" +
                    PlatformRegistry.commentPlatformLabels.joinToString("/") +
                    "，当前平台=$platform；下一步：换支持的平台重试"
            )
            return
        }
        emitRealtime(
            "$platform 评论链路状态：${PlatformRegistry.verificationStatus(platform)}" +
                if (PlatformRegistry.verificationStatus(platform) == "待真机验证") {
                    "（与抖音/快手同一链路，首次请盯着悬浮窗，失败点反馈给Muse）"
                } else {
                    ""
                },
            alsoLog = true
        )
        if (commentContent.isBlank()) {
            assistantActive = true
            commentFail("助手评论未验证：评论内容为空；下一步：补齐评论内容后重新确认")
            return
        }
        val pkg = executionExpectedPackage
        if (!InstalledApps.isInstalled(this, pkg)) {
            assistantActive = true
            commentFail("助手评论未验证：$platform 未安装（期望包名=$pkg）；下一步：安装 $platform 后重试")
            return
        }

        // 保存点位只作兜底：先跨脚本夹解析并记录拒绝原因，执行时仍先语义识别。
        if (forceRecapture) {
            commentSavedSteps = null
            commentSavedFolder = ""
            CoordStore.appendLog(this, "评论识别方式：重新识别，只用单服务语义识别，不用保存点位")
        } else {
            val resolution = SemanticControlMatcher.resolveSavedCommentSteps(
                CoordStore.allSavedPointSets(this), platform
            )
            resolution.logs.forEach { CoordStore.appendLog(this, it) }
            commentSavedSteps = resolution.steps
            commentSavedFolder = resolution.folderName
        }

        commentEntryCandidate = null
        commentInputCandidate = null
        commentSendCandidate = null
        commentEntryFallbackStep = null
        commentInputFallbackStep = null
        commentSendFallbackStep = null
        commentLearnedRecord = LearnedCommentStore.load(this, platform)
        val configSaved = LearnedCommentStore.saveConfig(
            this, platform, commentContent, commentLink, "执行中：等待识别和验证"
        )
        if (configSaved.success) {
            commentLearnedRecord = configSaved.record
            emitRealtime(configSaved.summary, alsoLog = true)
        } else {
            emitRealtime(configSaved.summary, alsoLog = true)
        }
        // 评论配置也同步保存到原分类存储，覆盖安装/重启后仍可恢复。
        CoordStore.setText(this, CoordCategory.COMMENT, commentContent, platform)
        if (commentLink.isNotBlank()) {
            CoordStore.setLinks(this, CoordCategory.COMMENT, listOf(commentLink), platform)
        }
        executing = true
        executionCancelled = false
        assistantActive = true
        executionPlatform = platform
        currentCategory = CoordCategory.COMMENT
        currentPlatform = platform
        statusLine = "助手执行中：打开$platform 发送评论"
        emitRealtime("正在执行：打开$platform 发送评论「${commentContent.take(40)}」")
        CoordStore.appendLog(
            this,
            "助手评论开始：平台=$platform 内容=$commentContent（已在助手确认，单服务语义识别优先，无需响应器/标点）"
        )
        hidePanel()
        updatePanelStatus()
        notifyState()
        val opened = if (commentLink.isNotBlank()) {
            CoordStore.appendLog(this, "助手评论打开链接：$commentLink")
            val viewIntent = Intent(Intent.ACTION_VIEW, Uri.parse(commentLink)).apply {
                setPackage(pkg)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val ok = runCatching { startActivity(viewIntent); true }.getOrDefault(false)
            if (!ok) {
                CoordStore.appendLog(this, "助手评论链接指定包名打开失败，改走系统选择路由")
                runCatching {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(commentLink)).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    })
                    true
                }.getOrDefault(false)
            } else {
                true
            }
        } else {
            val launch = packageManager.getLaunchIntentForPackage(pkg)
            if (launch == null) {
                false
            } else {
                runCatching {
                    launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    startActivity(launch)
                    true
                }.getOrDefault(false)
            }
        }
        if (!opened) {
            commentFail("助手评论未验证：打开 $platform 失败（期望包名=$pkg）；下一步：确认 $platform 能从桌面打开后重试")
            return
        }
        waitForAssistantForeground(pkg, 0, onOk = {
            mainHandler.postDelayed({
                if (!executionCancelled) startSemanticCommentEntry()
            }, 900L)
        }, onFail = { reason ->
            commentFail("助手评论未验证：$reason；下一步：确认 $platform 已打开到视频页面后重新确认发送")
        })
    }

    private fun startSemanticCommentEntry() {
        if (executionCancelled) return
        val pageState = detectPageStateNow()
        commentPageState = pageState.state
        emitRealtime(
            "页面状态：${pageState.describe("视频流/视频详情/评论区")}；" +
                "评论入口将重新语义识别，不复用其他页面坐标",
            alsoLog = true
        )
        when (pageState.state) {
            PageState.COMMENT_PANEL -> {
                commentBeforeSnapshot = collectVisibleTexts().first
                semanticCommentInputStage()
                return
            }
            PageState.SEARCH_PAGE, PageState.SEARCH_RESULTS,
            PageState.LIVE, PageState.AD, PageState.IMAGE_TEXT -> {
                commentFail(
                    "助手评论未验证：当前页面不可直接评论" +
                        "（${pageState.describe("视频流/视频详情/评论区")}）；" +
                        "下一步：先打开视频结果再评论，未盲点、未发送"
                )
                return
            }
            PageState.VIDEO_DETAIL -> {
                // 详情页布局与视频流不同：保存点位不用，只重新语义识别。
                if (commentSavedSteps != null) {
                    CoordStore.appendLog(this, "页面状态=视频详情，保存点位不复用，只用语义识别")
                    commentSavedSteps = null
                    commentSavedFolder = ""
                }
            }
            else -> Unit
        }
        securityPromptVisible()?.let { prompt ->
            commentFail(
                "助手评论未验证：页面出现安全验证（$prompt），已停止，未发送；" +
                    "下一步：手动完成验证后重新确认"
            )
            return
        }
        commentBeforeSnapshot = collectVisibleTexts().first
        statusLine = "助手执行中：单服务识别评论入口"
        updatePanelStatus()
        notifyState()
        awaitSemanticMatch(
            roles = listOf(SemanticRole.COMMENT_INPUT, SemanticRole.COMMENT_ENTRY),
            expectedPackage = executionExpectedPackage,
            platformLabel = commentPlatform,
            onFound = { candidate ->
                commentEntryCandidate = candidate
                CoordStore.appendLog(
                    this,
                    "评论入口已识别：${candidate.role.label} 证据=${candidate.evidence} 置信度=${candidate.confidencePercent}%"
                )
                tapSemanticCandidate(candidate, onDone = {
                    verifyCommentAreaOpened(attempt = 0, onOk = {
                        emitRealtime(RealtimeStatusFormatter.pageChanged(true, "评论区已打开"))
                        persistLearnedStage(
                            LearnedCommentStage.ENTRY,
                            learnedPointFromCandidate(LearnedCommentStage.ENTRY, candidate),
                            "部分完成：评论入口已验证，等待输入"
                        )
                        semanticCommentInputStage()
                    }, onFail = {
                        emitRealtime(RealtimeStatusFormatter.pageChanged(false, "评论入口点击后评论区未打开"))
                        commentFail(
                            "助手评论未验证：${candidate.role.label}点击后页面未变化" +
                                "（期望=评论区/输入框打开，实际前台=${currentForegroundPackage().ifBlank { "未知" }}，" +
                                "可见=${visibleOutsideSample()}）；下一步：确认在视频播放页后说 识别按钮 查看候选"
                        )
                    })
                }, onFail = { reason ->
                    commentFail("助手评论未验证：评论入口点击派发失败（实际=$reason）；下一步：处理后重试")
                })
            },
            onFail = { reason ->
                val learnedEntry = learnedFallbackStep(LearnedCommentStage.ENTRY)
                val savedEntry = learnedEntry ?: commentSavedSteps?.getOrNull(0)
                if (savedEntry != null) {
                    commentEntryFallbackStep = savedEntry
                    val source = if (learnedEntry != null) "已记录评论流程" else "保存点位脚本夹「$commentSavedFolder」"
                    CoordStore.appendLog(
                        this,
                        "语义识别未找到评论入口，改用$source 兜底：${savedEntry.name}"
                    )
                    emitRealtime("识别失败：评论入口，改用$source 兜底点击 ${savedEntry.name}")
                    tapCoordStep(savedEntry, onDone = {
                        verifyCommentAreaOpened(attempt = 0, onOk = {
                            emitRealtime(RealtimeStatusFormatter.pageChanged(true, "评论区已打开"))
                            persistLearnedStage(
                                LearnedCommentStage.ENTRY,
                                learnedPointFromStep(
                                    LearnedCommentStage.ENTRY,
                                    savedEntry,
                                    "$source 兜底且页面变化已验证"
                                ),
                                "部分完成：评论入口已验证，等待输入"
                            )
                            semanticCommentInputStage()
                        }, onFail = {
                            emitRealtime(RealtimeStatusFormatter.pageChanged(false, "兜底评论点点击后评论区未打开"))
                            commentFail(
                                "助手评论未验证：保存评论点点击后页面未变化（期望=评论区打开，" +
                                    "实际前台=${currentForegroundPackage().ifBlank { "未知" }}）；下一步：确认视频页面后重试"
                            )
                        })
                    }, onFail = { tapReason ->
                        commentFail("助手评论未验证：保存评论点派发失败（实际=$tapReason）；下一步：处理后重试")
                    })
                } else {
                    commentFail(
                        "助手评论未验证：$reason；下一步：确认在视频播放页后说 识别按钮 查看候选，" +
                            "无需开启响应器，也无需标点"
                    )
                }
            }
        )
    }

    private fun verifyCommentAreaOpened(attempt: Int, onOk: () -> Unit, onFail: () -> Unit) {
        if (executionCancelled) return
        val (outside, _) = collectVisibleTexts(executionExpectedPackage)
        val (scan, recognition, _) = semanticRecognitionNow(executionExpectedPackage)
        reportWindowScan(scan)
        val inputVisible = findEditableNode(executionExpectedPackage) != null ||
            recognition.match(SemanticRole.INPUT) != null ||
            recognition.match(SemanticRole.COMMENT_INPUT) != null
        val changed = CommentEntryGate.isCommentAreaOpened(
            commentBeforeSnapshot, outside, inputVisible
        )
        if (changed && scan.targetFound) {
            CoordStore.appendLog(this, "助手评论页面已变化：评论区/输入框已打开")
            onOk()
            return
        }
        if (attempt >= 8) {
            onFail()
            return
        }
        mainHandler.postDelayed({ verifyCommentAreaOpened(attempt + 1, onOk, onFail) }, 250L)
    }

    private fun semanticCommentInputStage() {
        if (executionCancelled) return
        commentInputDiagnosticState =
            "评论输入栏已点击=否（尚未识别到可点击输入栏）；键盘/页面变化=未测"
        statusLine = "助手执行中：单服务识别评论输入框"
        updatePanelStatus()
        notifyState()
        val scan = scanWindows(executionExpectedPackage)
        reportWindowScan(scan)
        val focused = findEditableNode(executionExpectedPackage)
        if (scan.targetFound && focused != null && focused.isFocused) {
            emitRealtime(
                "识别成功：输入框已获焦点（目标窗口=${focused.packageName}，" +
                    "键盘窗口=${if (scan.selection.keyboardPresent) "已打开" else "未打开"}），直接写入",
                alsoLog = true
            )
            writeSemanticComment()
            return
        }
        awaitSemanticMatch(
            roles = listOf(SemanticRole.INPUT, SemanticRole.COMMENT_INPUT),
            expectedPackage = executionExpectedPackage,
            platformLabel = commentPlatform,
            maxAttempts = 20,
            onFound = { candidate ->
                commentInputCandidate = candidate
                val keyboardBefore = scanWindows(executionExpectedPackage)
                    .selection.keyboardPresent
                tapSemanticCandidate(candidate, onDone = {
                    mainHandler.postDelayed({
                        if (executionCancelled) return@postDelayed
                        val afterScan = scanWindows(executionExpectedPackage)
                        val focusedAfter = findEditableNode(executionExpectedPackage)
                        commentInputDiagnosticState =
                            "评论输入栏已点击=是（${candidate.role.label}，" +
                                "证据=${candidate.evidence.take(80)}）；" +
                                "点击前键盘窗口=${if (keyboardBefore) "已打开" else "未打开"}；" +
                                "点击后键盘窗口=" +
                                "${if (afterScan.selection.keyboardPresent) "已打开" else "未打开"}；" +
                                "点击后获焦输入框=" +
                                "${if (focusedAfter?.isFocused == true) "有" else "无"}；" +
                                "页面/键盘变化=" +
                                if (afterScan.selection.keyboardPresent != keyboardBefore ||
                                    focusedAfter?.isFocused == true
                                ) "已变化" else "未观察到变化"
                        emitRealtime(commentInputDiagnosticState, alsoLog = true)
                        writeSemanticComment()
                    }, 450L)
                }, onFail = { writeSemanticComment() })
            },
            onFail = { reason ->
                val learnedInput = learnedFallbackStep(LearnedCommentStage.INPUT)
                val savedInput = learnedInput ?: commentSavedSteps?.getOrNull(1)
                if (savedInput != null) {
                    commentInputFallbackStep = savedInput
                    val source = if (learnedInput != null) "已记录评论流程" else "保存点位脚本夹「$commentSavedFolder」"
                    CoordStore.appendLog(
                        this,
                        "语义识别未找到评论输入框，改用$source 兜底：${savedInput.name}"
                    )
                    emitRealtime("识别失败：输入框，改用$source 兜底点击 ${savedInput.name}")
                    tapCoordStep(savedInput, onDone = {
                        mainHandler.postDelayed({
                            if (!executionCancelled) writeSemanticComment()
                        }, 450L)
                    }, onFail = { writeSemanticComment() })
                } else {
                    commentFail(
                        "助手评论输入未确认：$reason；下一步：手动点评论输入框后重试，" +
                            "或说 识别按钮 查看候选"
                    )
                }
            }
        )
    }

    /**
     * v5.8.3 前台恢复：写入/发送前若自家软件在前台或目标窗口丢失，
     * 收起面板并把目标应用带回前台，等目标窗口确认后再继续，
     * 不再直接报“目标窗口内没有可输入的焦点框”。
     */
    private fun ensureTargetForeground(
        stage: String,
        attempt: Int = 0,
        onReady: () -> Unit,
        onFail: (String) -> Unit
    ) {
        if (executionCancelled) return
        val expected = executionExpectedPackage
        val scan = scanWindows(expected)
        reportWindowScan(scan)
        when (ForegroundRecoveryPolicy.decide(
            scan.selection.activePackage, expected, packageName,
            scan.targetFound, attempt
        )) {
            ForegroundRecoveryPolicy.Decision.READY -> onReady()
            ForegroundRecoveryPolicy.Decision.FAIL -> onFail(
                "前台恢复失败（阶段=$stage，期望=$expected，${scan.selection.summary()}；" +
                    "${scan.selection.windowListText()}）"
            )
            ForegroundRecoveryPolicy.Decision.RECOVER -> {
                if (attempt == 0) {
                    emitRealtime(
                        "前台恢复：${ForegroundRecoveryPolicy.reason(
                            scan.selection.activePackage, expected, packageName,
                            scan.targetFound
                        )}；收起面板并把目标应用带回前台后继续$stage",
                        alsoLog = true
                    )
                    hidePanel()
                    packageManager.getLaunchIntentForPackage(expected)?.let { intent ->
                        intent.addFlags(
                            Intent.FLAG_ACTIVITY_NEW_TASK or
                                Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                                Intent.FLAG_ACTIVITY_SINGLE_TOP
                        )
                        runCatching { startActivity(intent) }
                    }
                }
                mainHandler.postDelayed({
                    ensureTargetForeground(stage, attempt + 1, onReady, onFail)
                }, 400L)
            }
        }
    }

    private fun writeSemanticComment() {
        if (executionCancelled) return
        ensureTargetForeground("评论写入", onReady = {
            writeSemanticCommentReady()
        }, onFail = { reason ->
            commentFail("助手评论输入未确认：$reason；下一步：手动切回目标应用评论区后重试")
        })
    }

    private fun writeSemanticCommentReady() {
        if (executionCancelled) return
        emitRealtime("正在输入：评论内容「${commentContent.take(40)}」")
        writeTextVerified(commentContent, 0, onOk = {
            CoordStore.appendLog(this, "助手评论输入已确认：内容已写入输入框")
            emitRealtime(RealtimeStatusFormatter.inputWritten("评论输入框", commentContent))
            val point = commentInputCandidate?.let {
                learnedPointFromCandidate(LearnedCommentStage.INPUT, it)
            } ?: commentInputFallbackStep?.let {
                learnedPointFromStep(LearnedCommentStage.INPUT, it, "兜底输入点且写入已回读确认")
            } ?: findEditableNode()?.let { node ->
                val bounds = Rect()
                node.getBoundsInScreen(bounds)
                val size = displaySize()
                if (!bounds.isEmpty && size.first > 0 && size.second > 0) {
                    LearnedCommentPoint(
                        LearnedCommentStage.INPUT,
                        bounds.exactCenterX() / size.first,
                        bounds.exactCenterY() / size.second,
                        "当前可编辑输入框且写入已回读确认",
                        80,
                        System.currentTimeMillis(),
                        true
                    )
                } else null
            }
            persistLearnedStage(
                LearnedCommentStage.INPUT,
                point,
                "部分完成：评论入口和输入已验证，发送未验证"
            )
            semanticCommentSendStage()
        }, onFail = { actual ->
            emitRealtime(RealtimeStatusFormatter.inputFailure("评论输入框", commentContent, actual))
            val failScan = scanWindows(executionExpectedPackage)
            val failSize = displaySize()
            saveInputSendDiagnostic(
                "输入框写入",
                failScan,
                SemanticControlMatcher.recognize(
                    failScan.nodes, failSize.first, failSize.second,
                    failScan.selection.selectedPackage
                ),
                failSize
            )
            commentFail(
                "助手评论输入未确认（期望=$commentContent，实际输入框=$actual，" +
                    "${scanWindows(executionExpectedPackage).selection.summary()}）；下一步：手动点评论输入框后重试"
            )
        })
    }

    private fun semanticCommentSendStage() {
        if (executionCancelled) return
        ensureTargetForeground("评论发送", onReady = {
            semanticCommentSendStageReady()
        }, onFail = { reason ->
            commentFail("助手评论未验证：$reason；下一步：手动切回目标应用后重试，未发送")
        })
    }

    private fun semanticCommentSendStageReady() {
        if (executionCancelled) return
        statusLine = "助手执行中：单服务识别发送按钮"
        updatePanelStatus()
        notifyState()
        awaitSemanticMatch(
            roles = listOf(SemanticRole.SEND),
            expectedPackage = executionExpectedPackage,
            platformLabel = commentPlatform,
            maxAttempts = 20,
            onFound = { candidate ->
                commentSendCandidate = candidate
                CoordStore.appendLog(
                    this,
                    "发送按钮已识别：证据=${candidate.evidence} 置信度=${candidate.confidencePercent}%"
                )
                tapSemanticCandidate(candidate, onDone = {
                    mainHandler.postDelayed({
                        if (!executionCancelled) verifyCommentAfterSend()
                    }, 1500L)
                }, onFail = { reason ->
                    commentFail("助手评论未验证：发送按钮点击派发失败（实际=$reason）；下一步：处理后重试，未按已发送计")
                }, shouldRetry = {
                    // 手势被取消但评论可能已发出：先查验证证据，已发就不重点击防重复。
                    val (outsideNow, inputNow) = collectVisibleTexts(executionExpectedPackage)
                    !MultiWindowRecognition.isCommentSent(commentContent, outsideNow, inputNow)
                })
            },
            onFail = { reason ->
                val learnedSend = learnedFallbackStep(LearnedCommentStage.SEND)
                val savedSend = learnedSend ?: commentSavedSteps?.getOrNull(2)
                if (savedSend != null) {
                    commentSendFallbackStep = savedSend
                    val source = if (learnedSend != null) "已记录评论流程" else "保存点位脚本夹「$commentSavedFolder」"
                    CoordStore.appendLog(
                        this,
                        "语义识别未找到发送按钮，改用$source 兜底：${savedSend.name}"
                    )
                    emitRealtime("识别失败：发送按钮，改用$source 兜底点击 ${savedSend.name}")
                    tapCoordStep(savedSend, onDone = {
                        mainHandler.postDelayed({
                            if (!executionCancelled) verifyCommentAfterSend()
                        }, 1500L)
                    }, onFail = { tapReason ->
                        commentFail("助手评论未验证：保存发送点派发失败（实际=$tapReason）；下一步：处理后重试，未按已发送计")
                    })
                } else if (!tryImeEnterCommentFallback(reason)) {
                    commentFail(
                        "助手评论未验证：$reason；下一步：确认评论输入框已打开后说 识别按钮 查看候选，未发送"
                    )
                }
            }
        )
    }


    private fun tryImeEnterCommentFallback(recognitionReason: String): Boolean {
        val editable = findEditableNode(executionExpectedPackage) ?: return false
        val actual = editable.text?.toString()?.trim().orEmpty()
        if (ContactMatcher.normalize(actual) != ContactMatcher.normalize(commentContent)) {
            emitRealtime(
                "发送兜底未执行：输入框内容不是待发送评论（实际「${actual.take(40)}」）",
                alsoLog = true
            )
            return false
        }
        if (Build.VERSION.SDK_INT < 30) return false
        val ok = runCatching {
            editable.performAction(
                AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id
            )
        }.getOrDefault(false)
        emitRealtime(
            if (ok) {
                "发送兜底：未识别到发送图标，已执行键盘回车，等待验证（不预先算成功）"
            } else {
                "发送兜底失败：键盘回车不可用；识别原因=$recognitionReason"
            },
            alsoLog = true
        )
        if (!ok) return false
        mainHandler.postDelayed({
            if (!executionCancelled) verifyCommentAfterSend()
        }, 1500L)
        return true
    }

    /**
     * 旧响应器回传的休眠兼容入口：v5.7.8 正常评论/搜索流程不再使用，
     * 收到旧广播只记录并忽略，绝不作为成功或失败依据。
     */
    fun onResponderPoint(
        requestId: String,
        step: String,
        found: Boolean,
        xFrac: Float,
        yFrac: Float,
        evidence: String,
        visibleSample: String
    ) {
        CoordStore.appendLog(
            this,
            "旧响应器回传已忽略（单服务识别不依赖响应器）：request_id=$requestId step=$step found=$found"
        )
    }

    private fun verifyCommentAfterSend(attempt: Int = 0) {
        if (executionCancelled) return
        val content = commentContent
        val scan = scanWindows(executionExpectedPackage)
        reportWindowScan(scan)
        val (outside, inputTexts) = collectVisibleTexts(executionExpectedPackage)
        val outsideContains = outside.any {
            it.contains(content) || (content.length >= 8 && it.contains(content.take(8)))
        }
        val inputCleared = inputTexts.none { it.contains(content) }
        val observed = "输入框外${if (outsideContains) "已出现评论" else "未出现评论"}，" +
            "输入框${if (inputCleared) "已清空" else "仍有评论文字"}，" +
            scan.selection.summary()
        if (scan.targetFound &&
            MultiWindowRecognition.isCommentSent(content, outside, inputTexts)
        ) {
            executing = false
            emitRealtime(RealtimeStatusFormatter.pageChanged(true, "评论已出现在输入框外且输入框已清空"))
            val sendPoint = commentSendCandidate?.let {
                learnedPointFromCandidate(LearnedCommentStage.SEND, it)
            } ?: commentSendFallbackStep?.let {
                learnedPointFromStep(LearnedCommentStage.SEND, it, "兜底发送点且发送已验证")
            }
            persistLearnedStage(
                LearnedCommentStage.SEND,
                sendPoint,
                "已完成：评论已验证发送"
            )
            CoordStore.appendLog(this, "自动化已验证发送：平台=$commentPlatform，评论已在输入框外出现且输入框已清空")
            AssistantResultStore.setResult(
                this,
                "评论已验证发送：$commentPlatform，内容「$content」已在输入框外出现且输入框已清空"
            )
            statusLine = "自动化已验证发送；${LearnedCommentStore.summary(this, commentPlatform)}"
            assistantActive = false
            assistantKind = ""
            updatePanelStatus()
            notifyState()
            onQueueItemVerified()
            if (sequentialActive) {
                sequentialCommented++
                if (sequentialCurrentKey.isNotBlank()) {
                    sequentialCommentedKeys.add(sequentialCurrentKey)
                }
                if (sequentialReturnToResults) {
                    // v5.9.4：评论已确认并验证，自动返回结果页打开下一条
                    // 等悬浮窗确认；下一条不会自动评论。
                    persistReviewSession()
                    if (sequentialIndex >= sequentialMax) {
                        emitRealtime(
                            "第$sequentialIndex/共${sequentialMax}条评论已验证发送，检查完成",
                            alsoLog = true
                        )
                        finishSequential()
                    } else {
                        val msg = "第$sequentialIndex/共${sequentialMax}条评论已验证发送，" +
                            "正在打开下一条等你点「评论这条」。"
                        AssistantResultStore.setResult(this, msg)
                        emitRealtime(msg, alsoLog = true)
                        backToResultsThenNextSequential()
                    }
                } else {
                    emitRealtime(
                        "依次执行第$sequentialIndex/共${sequentialMax}条结果：已验证发送",
                        alsoLog = true
                    )
                    finishSequential()
                }
            } else if (planActive) {
                advancePlanStep()
            }
            return
        }
        if (attempt < 8) {
            emitRealtime("正在验证发送：第${attempt + 1}次，$observed")
            mainHandler.postDelayed({ verifyCommentAfterSend(attempt + 1) }, 400L)
            return
        }
        val (_, recognition, size) = semanticRecognitionNow(executionExpectedPackage)
        val diagnostic = saveInputSendDiagnostic("发送验证", scan, recognition, size)
        commentFail(
            "自动化发送未验证（$observed）；下一步：查看目标App页面手动确认，未按已发送计；$diagnostic"
        )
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
        // 标点时实时状态必须仍可见；置于记录层上方但不可触摸，点击可穿透到记录层。
        realtimeView?.let { view ->
            realtimeParams?.let { realtimeLayout ->
                runCatching { windowManager.removeView(view) }
                realtimeLayout.flags = realtimeLayout.flags or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                runCatching { windowManager.addView(view, realtimeLayout) }
            }
        }
    }

    private fun removeCaptureOverlay() {
        captureView?.let { runCatching { windowManager.removeView(it) } }
        captureView = null
        captureParams = null
        capturePoints.clear()
        realtimeView?.let { view ->
            realtimeParams?.let { realtimeLayout ->
                realtimeLayout.flags = realtimeLayout.flags and
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
                runCatching { windowManager.updateViewLayout(view, realtimeLayout) }
            }
        }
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
        emitRealtime(
            RealtimeStatusFormatter.clicked("你点击的位置", first.first, first.second, "正在识别") +
                "；已记录 ${steps.size} 个点，正在派发到平台",
            alsoLog = true
        )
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
            val (scan, recognition, size) = semanticRecognitionNow(expectedPackage = "")
            val foreground = scan.selection.selectedPackage
            val recognized = recognition.candidates.firstOrNull { candidate ->
                val cx = candidate.centerXFraction(size.first)
                val cy = candidate.centerYFraction(size.second)
                kotlin.math.abs(cx - step.xFrac) <= 0.08f &&
                    kotlin.math.abs(cy - step.yFrac) <= 0.05f
            }
            if (recognized != null) {
                emitRecognitionSuccess(recognized)
            } else {
                emitRealtime(
                    "识别结果：你点击的位置未识别为已知按钮（前台=${foreground.ifBlank { "未知" }}，" +
                        "坐标=(${(step.xFrac * 100).toInt()}%,${(step.yFrac * 100).toInt()}%)），已按原始坐标记录"
                )
            }
            val dispatched = dispatchGesture(
                gesture,
                object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        captureReplaying = false
                        if (recordingCategory != null) showCaptureOverlay()
                        emitRealtime("已派发到平台：${step.describe()}", alsoLog = true)
                        CoordStore.appendLog(this@AutomationService, "标点触摸已派发到平台：${step.describe()}")
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        captureReplaying = false
                        if (recordingCategory != null) showCaptureOverlay()
                        emitRealtime("点击失败：标点触摸被系统取消，${step.describe()}；下一步：重新点击该位置", alsoLog = true)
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
                CoordCategory.SEARCH -> CoordCategory.ASSISTANT_MESSAGE
                CoordCategory.ASSISTANT_MESSAGE -> CoordCategory.COMMENT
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
        val row5 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row5.addView(smallButton("识别按钮") {
            recognizeButtonsReport()
        })
        row5.addView(smallButton("反馈给Muse") { sendFeedbackToMuse("悬浮面板按钮") })
        panel.addView(row5)
        val row6 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row6.addView(smallButton("开始队列") { startCommentQueue() })
        row6.addView(smallButton("暂停队列") { pauseCommentQueue() })
        row6.addView(smallButton("停止队列") { stopCommentQueue() })
        panel.addView(row6)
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
            val learned = LearnedCommentStore.summary(this, currentPlatform)
            panelStatus?.text = "$statusLine\n$learned\n${CoordStore.scopeLabel(currentCategory, currentPlatform)}/$folderLabel 点位：$count 个，循环 ${folder.repeatCount} 次"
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
        emitRealtime("已记录：${action.label}，${currentCategory.label} 共 ${steps.size} 步", alsoLog = true)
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
                emitRealtime(
                    RealtimeStatusFormatter.clicked(step.name, xFrac, yFrac, "手动放点，未识别按钮") +
                        "；已记录 ${steps.size} 个点",
                    alsoLog = true
                )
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
                    emitRealtime("已点击：放点试触发 (${(xFrac * 100).toInt()}%,${(yFrac * 100).toInt()}%)，识别为=手动放点", alsoLog = true)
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
        // 实时状态在手势瞬间保持可见，只切为不可触摸，避免遮挡目标按钮。
        realtimeView?.visibility = View.VISIBLE
        apply(realtimeView, realtimeParams)
    }

    private fun removeAllOverlays() {
        removeCaptureOverlay()
        listOf(chipView, panelView, markerView, realtimeView).forEach { view ->
            view?.let { runCatching { windowManager.removeView(it) } }
        }
        chipView = null
        panelView = null
        markerView = null
        realtimeView = null
        realtimeParams = null
        realtimeBody = null
        realtimeScroll = null
        realtimeToggle = null
        realtimeConfirmButton = null
        realtimeFeedbackButton = null
    }
}
