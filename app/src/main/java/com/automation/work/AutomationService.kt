package com.automation.work

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import org.json.JSONArray
import org.json.JSONObject

/**
 * 无障碍屏幕控制服务（v1.8 诊断版）。
 *
 * 只用无障碍服务和它自己的悬浮层。流程（一条用户手动开始的链接）：
 *  步骤1-3 LinkResolver 在后台线程解析链接、直开对应平台 App（绝不走浏览器）
 *  步骤4 验证当前界面确实是目标 App（被浏览器接走就报失败）
 *  步骤5 找评论入口并点开
 *  步骤6 填入评论
 *  步骤7 点发送
 *  步骤8 验证评论真的发出去了（输入框清空或评论出现在界面上）
 * 每一步失败都写明卡在哪一步、为什么，不谎报成功。
 *
 * 本版只处理一条用户手动开始的链接评论任务；触发自检未通过时不开始评论。
 */
class AutomationService : AccessibilityService() {

    companion object {
        var instance: AutomationService? = null
            private set

        var currentTask: CommentTask? = null
        var currentIndex: Int = 0
        var running: Boolean = false
        var lastStatus: String = "未开始"
        var successCount: Int = 0
        var failCount: Int = 0
        var expectedPackage: String? = null
        var expectedPlatform: String = ""

        // 触发优先门禁：服务实例、悬浮按钮添加结果、触发自检回显都必须真实成立。
        @Volatile var overlayReady: Boolean = false
        @Volatile var overlayStatus: String = "悬浮按钮未添加：无障碍服务未连接"
        @Volatile var triggerSelfTestPassed: Boolean = false
        @Volatile var triggerSelfTestStatus: String = "触发自检未通过：尚未运行测试触发"
        @Volatile var triggerSelfTestAtMillis: Long = 0L
        @Volatile var lastTriggerEchoAtMillis: Long = 0L
        @Volatile var lastTriggerEchoSource: String = ""
        @Volatile var overlayTapEchoCount: Int = 0
        @Volatile var lastOverlayTapEchoAtMillis: Long = 0L
        private var pendingSelfTestStartedAt: Long = 0L
        private var pendingSelfTestSource: String = ""

        // 真人介入状态：失败后暂停自动化，弹出悬浮窗让真人操作、设定、报告错误。
        var pausedForHuman: Boolean = false
        var lastFailureReason: String = ""
        var lastFailureKind: String = ""
        var currentFailureCounted: Boolean = false

        // 发视频辅助状态
        var publishRunning: Boolean = false
        var publishPlatform: String = ""
        var publishPackage: String = ""
        var publishCaption: String = ""
        var publishAttempts: Int = 0
        var publishBaselineSuccessCount: Int = -1
        var publishClicked: Boolean = false

        // 搜索辅助与点位循环状态：搜索只停在结果页；循环只跑导航/测试语义点，禁止 SEND。
        var searchRunning: Boolean = false
        var searchPlatform: String = ""
        var searchPackage: String = ""
        var searchTopic: String = ""
        var searchStage: Int = 0
        var searchAttempts: Int = 0
        var searchInputVerified: Boolean = false
        var searchSubmitted: Boolean = false
        var searchCandidateCap: Int = 10
        var searchSessionKeys: MutableSet<String> = linkedSetOf()
        var currentTargetKey: String = ""
        var currentPageMode: Boolean = false
        var loopRunning: Boolean = false
        var loopPlatform: String = ""
        var loopRoles: List<String> = emptyList()
        var loopRounds: Int = 1
        var loopIntervalSeconds: Int = 2
        var loopRound: Int = 1
        var loopIndex: Int = 0

        private val handler = Handler(Looper.getMainLooper())
        private var stepRunnable: Runnable? = null
        private var publishRunnable: Runnable? = null

        private fun timeText(millis: Long): String {
            if (millis <= 0L) return "无"
            return java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date(millis))
        }

        fun gateFailureReason(): String? {
            if (instance == null) {
                return "步骤0 失败：无障碍服务没在运行，请先在设置 > 无障碍里开启“自动化屏幕控制”。"
            }
            if (!overlayReady) {
                return "步骤0 失败：悬浮按钮未有效启用：$overlayStatus"
            }
            if (!triggerSelfTestPassed) {
                return "步骤0 失败：触发自检未通过：$triggerSelfTestStatus"
            }
            return null
        }

        fun statusSummary(): String {
            val serviceText = if (instance == null) "未连接" else "已连接"
            val overlayEcho = if (lastOverlayTapEchoAtMillis > 0L) {
                "已回显 $overlayTapEchoCount 次，最近 ${timeText(lastOverlayTapEchoAtMillis)}"
            } else {
                "未回显"
            }
            return "无障碍服务：$serviceText\n悬浮按钮：$overlayStatus\n触发自检：$triggerSelfTestStatus\n悬浮按钮回显：$overlayEcho\n任务状态：$lastStatus"
        }

        fun markTriggerEcho(context: Context, source: String) {
            lastTriggerEchoAtMillis = System.currentTimeMillis()
            lastTriggerEchoSource = source
            TaskStore.appendLog(context, "触发回显：$source 已收到点击回显，时间=${timeText(lastTriggerEchoAtMillis)}")
        }

        fun runTriggerSelfTest(context: Context, xPx: Int, yPx: Int, source: String, onResult: (Boolean, String) -> Unit) {
            val svc = instance
            if (svc == null) {
                triggerSelfTestPassed = false
                triggerSelfTestStatus = "触发自检失败：无障碍服务未连接，无法派发手势"
                TaskStore.appendLog(context, triggerSelfTestStatus)
                onResult(false, triggerSelfTestStatus)
                return
            }
            svc.runTriggerSelfTestInternal(xPx, yPx, source, onResult)
        }

        fun showOverlayNow(context: Context) {
            val svc = instance
            if (svc == null) {
                overlayReady = false
                overlayStatus = "悬浮按钮添加失败：无障碍服务未连接，无法调用 WindowManager.addView"
                TaskStore.appendLog(context, overlayStatus)
                return
            }
            svc.showMiniOverlay()
        }

        fun startTask(context: Context, task: CommentTask) {
            val gate = gateFailureReason()
            if (gate != null) {
                running = false
                lastStatus = gate
                TaskStore.appendLog(context, lastStatus)
                return
            }
            if (task.items.size != 1) {
                running = false
                lastStatus = "步骤0 失败：本版只允许一条用户手动开始的链接任务，收到 ${task.items.size} 条。"
                TaskStore.appendLog(context, lastStatus)
                return
            }
            if (task.commentText.isBlank() || task.items.first().link.isBlank()) {
                running = false
                lastStatus = "步骤0 失败：链接或评论为空，不能开始。"
                TaskStore.appendLog(context, lastStatus)
                return
            }
            currentTask = task
            currentIndex = 0
            currentPageMode = false
            currentTargetKey = ""
            successCount = 0
            failCount = 0
            pausedForHuman = false
            lastFailureReason = ""
            lastFailureKind = ""
            currentFailureCounted = false
            instance?.showMiniOverlay()
            running = true
            lastStatus = "任务开始：共 ${task.items.size} 条"
            TaskStore.appendLog(context, lastStatus)
            TaskStore.saveCommentTask(
                context,
                task.items.joinToString("\n") { it.link } + "\n---\n" + task.commentText
            )
            openCurrent(context)
        }

        /** 点位校准：弹出可拖动标记，用户把标记拖到语义点位正中心保存。 */
        fun startCalibration(context: Context, platform: String, kind: String) {
            val svc = instance
            if (svc == null) {
                TaskStore.appendLog(context, "校准失败：无障碍服务没在运行，请先在设置 > 无障碍里开启“自动化屏幕控制”。")
                return
            }
            svc.showCalibration(platform, PointStore.kindToRole(kind))
        }

        fun startSyncRecognition(context: Context, platform: String) {
            val svc = instance
            if (svc == null) {
                TaskStore.appendLog(context, "同步识别失败：无障碍服务没在运行，请先开启无障碍。")
                return
            }
            svc.startSyncRecognitionInternal(platform)
        }

        fun testSemanticPoint(context: Context, platform: String, role: String) {
            val svc = instance
            if (svc == null) {
                TaskStore.appendLog(context, "点位真实点击验证失败：无障碍服务没在运行，请先开启无障碍。")
                return
            }
            svc.testSemanticPointInternal(platform, PointStore.kindToRole(role))
        }

        fun startSearchAssist(context: Context, platform: String, topic: String, quantity: Int = 10) {
            val gate = gateFailureReason()
            if (gate != null) {
                lastStatus = gate
                TaskStore.appendLog(context, gate)
                return
            }
            if (topic.isBlank()) {
                lastStatus = "搜索辅助失败：先填写话题。"
                TaskStore.appendLog(context, lastStatus)
                return
            }
            instance?.startSearchAssistInternal(platform, topic.trim(), quantity.coerceIn(1, 100))
        }

        fun startResearchSearch(context: Context, inputs: TaskStore.ResearchInputs) {
            val gate = gateFailureReason()
            if (gate != null) {
                lastStatus = gate
                TaskStore.appendLog(context, gate)
                return
            }
            if (inputs.topic.isBlank()) {
                lastStatus = "话题找素材失败：先填写话题。"
                TaskStore.appendLog(context, lastStatus)
                return
            }
            TaskStore.saveResearchInputs(context, inputs)
            instance?.startResearchSearchInternal(inputs)
        }

        fun collectVisibleResearch(context: Context, inputs: TaskStore.ResearchInputs) {
            val svc = instance
            if (svc == null) {
                lastStatus = "话题找素材失败：无障碍服务没在运行，请先开启无障碍。"
                TaskStore.appendLog(context, lastStatus)
                return
            }
            TaskStore.saveResearchInputs(context, inputs)
            svc.collectVisibleResearchInternal(inputs)
        }

        fun recordCurrentResearchLink(context: Context, inputs: TaskStore.ResearchInputs) {
            val svc = instance
            if (svc == null) {
                lastStatus = "记录当前链接失败：无障碍服务没在运行，请先开启无障碍。"
                TaskStore.appendLog(context, lastStatus)
                return
            }
            TaskStore.saveResearchInputs(context, inputs)
            svc.recordCurrentResearchLinkInternal(inputs)
        }

        fun collectPublicResearch(context: Context, inputs: TaskStore.ResearchInputs) {
            val svc = instance
            if (svc == null) {
                lastStatus = "公开网页采集失败：无障碍服务没在运行，请先开启无障碍。"
                TaskStore.appendLog(context, lastStatus)
                return
            }
            TaskStore.saveResearchInputs(context, inputs)
            svc.collectPublicResearchInternal(inputs)
        }

        fun startCommentCurrentPage(context: Context, platform: String, comment: String) {
            val gate = gateFailureReason()
            if (gate != null) {
                lastStatus = gate
                TaskStore.appendLog(context, gate)
                return
            }
            if (comment.isBlank()) {
                lastStatus = "评论这一条失败：先填写评论内容。"
                TaskStore.appendLog(context, lastStatus)
                return
            }
            instance?.startCommentCurrentPageInternal(platform, comment)
        }

        fun startPointLoop(context: Context, platform: String, roles: List<String>, rounds: Int, intervalSeconds: Int) {
            val gate = gateFailureReason()
            if (gate != null) {
                lastStatus = gate
                TaskStore.appendLog(context, gate)
                return
            }
            instance?.startPointLoopInternal(platform, roles, rounds, intervalSeconds)
        }

        /** 点位预览悬浮窗：把已保存点位直接显示在平台界面上核对位置。 */
        fun startPointPreview(context: Context, platform: String) {
            val svc = instance
            if (svc == null) {
                TaskStore.appendLog(context, "悬浮窗失败：无障碍服务没在运行，请先开启无障碍。")
                return
            }
            svc.showPointPreview(platform)
        }

        fun hidePointPreview() {
            instance?.removeCalibration()
        }


        /** 只打开链接（不评论）：解析链接直达对应平台 App。 */
        fun openLinkOnly(context: Context, link: String) {
            Thread {
                val result = LinkResolver.openVideoLinkDetailed(context, link)
                TaskStore.appendLog(context, "打开链接：${result.reason}")
                if (!result.success) {
                    TaskStore.saveErrorReport(
                        context,
                        "错误报告\n时间：${java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date())}\n任务：只打开链接\n链接：$link\n平台：${result.platform}\n错误：${result.reason}\n"
                    )
                }
            }.start()
        }

        /** 单条链接评论：走状态机自动打开、识别、填评论、发送、验证，不再盲目回放点击序列。 */
        fun startLinkComment(context: Context, link: String, comment: String) {
            if (instance == null) {
                TaskStore.appendLog(context, "开始失败：无障碍服务没在运行，请先开启无障碍。")
                return
            }
            startTask(context, CommentTask.fromLinks(listOf(link), comment))
        }

        fun showInterventionNow(context: Context) {
            val svc = instance
            if (svc == null) {
                TaskStore.appendLog(context, "真人介入窗失败：无障碍服务没在运行，请先开启无障碍。")
                return
            }
            svc.showInterventionPanel(lastFailureReason.ifBlank { "手动打开悬浮控制窗：可以手动操作、重新识别、校准点位、记录点击、保存错误报告。" }, pauseAutomation = false)
        }

        fun stopTask(context: Context) {
            running = false
            publishRunning = false
            searchRunning = false
            loopRunning = false
            pausedForHuman = false
            stepRunnable?.let { handler.removeCallbacks(it) }
            publishRunnable?.let { handler.removeCallbacks(it) }
            instance?.cancelSyncRecognition()
            instance?.cancelMemoryAndReplay()
            lastStatus = "任务已停止"
            TaskStore.appendLog(context, lastStatus)
            instance?.showMiniOverlay()
        }

        fun openCurrent(context: Context) {
            val task = currentTask ?: return
            if (!running || currentIndex >= task.items.size) {
                running = false
                lastStatus = finishStatus()
                TaskStore.appendLog(context, lastStatus)
                return
            }
            val item = task.items[currentIndex]
            lastStatus = "正在处理第 ${item.index} 条：${item.link}"
            TaskStore.appendLog(context, lastStatus)
            // 链接解析要联网，必须在后台线程（主线程联网会被系统禁止，旧版就是这样失效的）。
            Thread {
                val result = LinkResolver.openVideoLinkDetailed(context, item.link)
                handler.post {
                    if (!running) return@post
                    if (!result.success) {
                        instance?.interveneCurrent(context, task, result.reason, "LINK")
                            ?: run {
                                markItemFailed(context, result.reason)
                                currentIndex++
                                running = false
                                lastStatus = finishStatus()
                                TaskStore.appendLog(context, lastStatus)
                            }
                        return@post
                    }
                    expectedPackage = result.packageName
                    expectedPlatform = result.platform
                    currentTargetKey = result.targetKey
                    if (TaskStore.hasCommentedTarget(context, currentTargetKey)) {
                        val reason = "防重复拦截：这个视频已验证评论过，防重复键=$currentTargetKey；已停止，不重复评论同一视频。"
                        lastStatus = reason
                        TaskStore.appendLog(context, reason)
                        instance?.interveneCurrent(context, task, reason, "DEDUPE")
                        return@post
                    }
                    TaskStore.appendLog(context, "步骤4 等待目标窗口：期望前台包名=${result.packageName}，打开方式=${result.method}，防重复键=$currentTargetKey；超时内验证，浏览器在前台或目标未到前台会停在步骤4。")
                    instance?.resetSendState()
                    instance?.scheduleStep(context, 3000L)
                }
            }.start()
        }

        fun markItemSuccess(context: Context) {
            successCount++
            if (currentTargetKey.isNotBlank()) {
                val added = TaskStore.recordCommentedTarget(context, currentTargetKey)
                TaskStore.appendLog(context, "防重复已记录：防重复键=$currentTargetKey，新增记录=$added，已记录总数=${TaskStore.commentedTargetCount(context)}。")
            }
            TaskStore.appendLog(context, "第 ${currentIndex + 1} 条评论已验证发出（成功 $successCount 条）。")
        }

        fun markItemFailed(context: Context, reason: String) {
            failCount++
            TaskStore.appendLog(context, "第 ${currentIndex + 1} 条失败：$reason（失败 $failCount 条）。")
        }

        fun finishStatus(): String {
            return if (failCount == 0) {
                "任务结束：成功 $successCount 条，失败 0 条。"
            } else {
                "任务结束：成功 $successCount 条，失败 $failCount 条。每条失败卡在哪一步都写在日志里。"
            }
        }

        fun startDirectOpenTest(context: Context, link: String) {
            val gate = gateFailureReason()
            if (gate != null) {
                lastStatus = gate
                TaskStore.appendLog(context, gate)
                return
            }
            if (link.isBlank()) {
                lastStatus = "直达测试失败：先填写视频链接。"
                TaskStore.appendLog(context, lastStatus)
                return
            }
            instance?.showMiniOverlay()
            lastStatus = "直达测试开始：正在应用内解析链接并打开目标 App…"
            TaskStore.appendLog(context, lastStatus)
            Thread {
                val result = LinkResolver.openVideoLinkDetailed(context, link)
                handler.post {
                    if (!result.success) {
                        lastStatus = result.reason
                        TaskStore.appendLog(context, "直达测试停止：${result.reason}")
                        TaskStore.saveErrorReport(
                            context,
                            "错误报告\n时间：${java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date())}\n任务：直达测试\n链接：$link\n平台：${result.platform}\n期望包名：${result.packageName ?: "未知"}\n错误：${result.reason}\n"
                        )
                        instance?.showInterventionPanel(result.reason, pauseAutomation = false)
                        return@post
                    }
                    expectedPackage = result.packageName
                    expectedPlatform = result.platform
                    lastStatus = "直达测试：VIEW intent 已发出，等待目标 App 到前台（期望包名=${result.packageName}）"
                    TaskStore.appendLog(context, "步骤4 等待目标窗口：期望前台包名=${result.packageName}，打开方式=${result.method}；超时内验证，浏览器在前台或目标未到前台会停在步骤4。")
                    instance?.scheduleDirectVerify(context, 1500L)
                }
            }.start()
        }

        fun startPublishAssistByLink(context: Context, link: String, caption: String) {
            val gate = gateFailureReason()
            if (gate != null) {
                lastStatus = gate
                TaskStore.appendLog(context, gate)
                return
            }
            if (link.isBlank()) {
                lastStatus = "发布辅助失败：先填写视频链接。"
                TaskStore.appendLog(context, lastStatus)
                return
            }
            instance?.showMiniOverlay()
            publishRunning = false
            publishCaption = caption
            publishAttempts = 0
            publishBaselineSuccessCount = -1
            publishClicked = false
            lastStatus = "发布辅助开始：正在应用内解析视频链接并直达目标 App…"
            TaskStore.appendLog(context, lastStatus)
            Thread {
                val result = LinkResolver.openVideoLinkDetailed(context, link)
                handler.post {
                    expectedPackage = result.packageName
                    expectedPlatform = result.platform
                    publishPlatform = result.platform
                    publishPackage = result.packageName ?: ""
                    if (!result.success) {
                        publishRunning = false
                        lastStatus = result.reason
                        TaskStore.appendLog(context, "发布辅助停止：${result.reason}")
                        TaskStore.saveErrorReport(
                            context,
                            "错误报告\n时间：${java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date())}\n任务：发布辅助\n链接：$link\n平台：${result.platform}\n期望包名：${result.packageName ?: "未知"}\n错误：${result.reason}\n"
                        )
                        instance?.showInterventionPanel(result.reason, pauseAutomation = false)
                        return@post
                    }
                    publishRunning = true
                    pausedForHuman = false
                    lastFailureReason = ""
                    lastFailureKind = ""
                    lastStatus = "发布辅助：已直达${result.platform}，等待目标窗口和发布页验证…"
                    TaskStore.appendLog(context, "步骤4 等待目标窗口：期望前台包名=${result.packageName}，打开方式=${result.method}；发布成功只认点击后新出现的发布成功状态。")
                    instance?.schedulePublishStep(context, 2500L)
                }
            }.start()
        }
    }

    private var attempts: Int = 0
    private var directVerifyAttempts: Int = 0
    private var sendStage: Int = 0
    private var sendWaitAttempts: Int = 0
    private var pasteTried: Boolean = false
    private var lastVisionSummary: String = "未使用截图视觉兜底"
    private var preSendProbeCount: Int = 0
    private var interventionRoot: View? = null
    private var overlaySelfTestTarget: Button? = null
    private var interventionNote: EditText? = null
    private var interventionStatus: TextView? = null
    private var interventionSnapshot: TextView? = null
    private var panelRefreshScheduled: Boolean = false
    private var overlayPlatform: String = "抖音"
    private var overlayMode: String = "none"
    private var panelReason: String = ""
    private var gestureInProgress: Boolean = false
    private var semanticTapInProgress: Boolean = false
    private var syncActive: Boolean = false
    private var syncPlatform: String = "抖音"
    private var syncBefore: WindowSnapshot? = null
    private var syncTappedNode: NodeSignature? = null
    private var syncPollAttempts: Int = 0
    private var memoryActive: Boolean = false
    private var memoryPlatform: String = "抖音"
    private var memoryContext: String = PointStore.CONTEXT_COMMENT
    private var memoryPanelPlatform: String = "抖音"
    private var memoryPanelContext: String = PointStore.CONTEXT_COMMENT
    private var memoryPanelMessage: String = ""
    private var memoryLastSnapshot: WindowSnapshot? = null
    private var memoryPendingMarker: PendingMemoryMarker? = null
    private var memoryMarkerLocked: Boolean = false
    private var memoryPendingToken: Int = 0
    private var memoryCaptureFeedback: String = ""
    private var memoryLastCaptureKey: String = ""
    private var memoryLastCaptureAtMillis: Long = 0L
    private var memoryWindowCaptureToken: Int = 0
    private var memoryBaselineOutside: Int = 0
    private var memoryBaselinePublishSuccess: Int = 0
    private var memoryReplayRunning: Boolean = false
    private var memoryReplaySteps: List<PointStore.MemoryStep> = emptyList()
    private var memoryReplayIndex: Int = 0
    private var memoryReplayPlatform: String = "抖音"
    private var memoryReplayContext: String = PointStore.CONTEXT_COMMENT
    private var memoryReplayComment: String = ""
    private var memoryReplayTopic: String = ""
    private var memoryReplayCaption: String = ""
    private var memoryReplayLink: String = ""
    private var memoryReplayBaselineOutside: Int = 0
    private var memoryReplayBaselinePublishSuccess: Int = 0
    private var memoryReplayAttempts: Int = 0
    private var memoryReplayResultsVerified: Boolean = false
    private var memoryReplayLinkRecorded: Boolean = false
    private var memorySuccessUnlocked: Boolean = false
    private var memorySuccessGateText: String = "成功门控：未解锁；只有发送成功/结果验证/发布成功后解锁下一链接或下一动作。"
    private var markerRoot: View? = null
    private var lastEventClassName: String = ""
    private var searchRunnable: Runnable? = null
    private var researchMode: Boolean = false
    private var researchInputs: TaskStore.ResearchInputs = TaskStore.ResearchInputs()

    private data class NodeSignature(
        val text: String,
        val description: String,
        val className: String,
        val viewId: String,
        val x: Float,
        val y: Float,
        val boundsText: String,
        val clickable: Boolean,
        val editable: Boolean,
        val focused: Boolean,
        val depth: Int = -1,
        val indexInParent: Int = -1,
        val parentSummary: String = "",
        val visible: Boolean = true,
        val enabled: Boolean = true
    ) {
        fun summary(): String {
            return "text=${text.take(40)} desc=${description.take(40)} class=$className viewId=$viewId bounds=$boundsText clickable=$clickable editable=$editable focused=$focused depth=$depth index=$indexInParent parent=${parentSummary.take(80)} visible=$visible enabled=$enabled"
        }
    }

    private data class NodeSelector(
        val text: String,
        val desc: String,
        val viewId: String,
        val className: String,
        val boundsText: String,
        val clickable: Boolean,
        val editable: Boolean,
        val depth: Int,
        val indexInParent: Int,
        val parentSummary: String
    )

    private data class WindowSnapshot(
        val packageName: String,
        val activityName: String,
        val signature: String,
        val allText: String,
        val hasCommentInput: Boolean,
        val hasCommentPanel: Boolean,
        val hasSearchEditable: Boolean,
        val searchFocused: Boolean,
        val hasResults: Boolean,
        val hasSend: Boolean,
        val editableText: String,
        val outsideProbeCount: Int,
        val signatures: List<NodeSignature>
    )

    private data class SyncCandidate(
        val role: String,
        val label: String,
        val x: Float,
        val y: Float,
        val nodeSignature: String,
        val evidence: String,
        val confidence: Int
    )

    private data class PendingMemoryMarker(
        val markerNumber: Int,
        val platform: String,
        val packageName: String,
        val context: String,
        val x: Float,
        val y: Float,
        val tappedNode: NodeSignature?,
        val before: WindowSnapshot,
        var after: WindowSnapshot? = null,
        var inferredStep: PointStore.MemoryStep? = null,
        var triggerResult: String = "PENDING",
        var triggerReason: String = "记忆标点已显示，等待真实触发验证",
        val createdAt: Long = System.currentTimeMillis()
    )

    private data class MemoryMarkerDraw(
        val number: Int,
        val x: Float,
        val y: Float,
        val state: String
    )

    private data class ResearchTextEntry(
        val bounds: Rect,
        val text: String
    )

    private data class ResearchCard(
        val bounds: Rect,
        val texts: List<String>
    )

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        overlayReady = false
        overlayStatus = "无障碍服务已连接，正在用 TYPE_ACCESSIBILITY_OVERLAY 添加悬浮按钮"
        triggerSelfTestPassed = false
        triggerSelfTestStatus = "触发自检未通过：服务刚连接，尚未运行测试触发"
        triggerSelfTestAtMillis = 0L
        TaskStore.appendLog(this, "无障碍服务已连接：服务实例已建立，立即添加悬浮按钮；评论开始前必须先通过测试触发。")
        showMiniOverlay()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        lastEventClassName = event.className?.toString() ?: lastEventClassName
        if (memoryActive) {
            handleMemoryEvent(event)
            return
        }
        if (memoryReplayRunning) {
            if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && interventionRoot == null && calibrationRoot == null) {
                showMiniOverlay()
            }
            return
        }
        if (syncActive) {
            handleSyncEvent(event)
            return
        }
        if (gestureInProgress) return
        if (event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            event.eventType != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        ) return
        val overlayDetached = interventionRoot?.isAttachedToWindow == false
        if ((interventionRoot == null || overlayDetached) && calibrationRoot == null) {
            when (overlayMode) {
                "panel" -> showInterventionPanel(panelReason.ifBlank { "悬浮控制窗" }, pauseAutomation = pausedForHuman)
                "mini" -> showMiniOverlay()
                "manual" -> showManualBar()
                "memory" -> showMemoryBar()
                "memoryPanel" -> showMemoryPanel(memoryPanelPlatform, memoryPanelContext)
                else -> {
                    if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && !overlayReady) {
                        showMiniOverlay()
                    }
                }
            }
        }
        if (pausedForHuman) return
        if (publishRunning) {
            schedulePublishStep(this, 1500L)
            return
        }
        if (searchRunning) {
            scheduleSearchStep(1200L)
            return
        }
        if (!running) return
        scheduleStep(this, 1500L)
    }

    private fun scheduleStep(context: Context, delayMs: Long) {
        if (pausedForHuman || gestureInProgress || semanticTapInProgress) return
        stepRunnable?.let { handler.removeCallbacks(it) }
        val r = Runnable { tryOneStep(context) }
        stepRunnable = r
        handler.postDelayed(r, delayMs)
    }

    private fun schedulePublishStep(context: Context, delayMs: Long) {
        if (pausedForHuman) return
        publishRunnable?.let { handler.removeCallbacks(it) }
        val r = Runnable { tryPublishStep(context) }
        publishRunnable = r
        handler.postDelayed(r, delayMs)
    }

    private fun scheduleSearchStep(delayMs: Long) {
        if (pausedForHuman || gestureInProgress || semanticTapInProgress) return
        searchRunnable?.let { handler.removeCallbacks(it) }
        val r = Runnable { trySearchStep() }
        searchRunnable = r
        handler.postDelayed(r, delayMs)
    }

    private fun scheduleDirectVerify(context: Context, delayMs: Long) {
        handler.postDelayed({ verifyDirectForeground(context) }, delayMs)
    }

    private fun verifyDirectForeground(context: Context) {
        val expected = expectedPackage
        val root = rootInActiveWindow
        val pkg = root?.packageName?.toString() ?: ""
        if (expected != null && pkg == expected) {
            directVerifyAttempts = 0
            lastStatus = "直达验证通过：前台包名=$pkg，平台=$expectedPlatform"
            TaskStore.appendLog(context, "步骤4 直达验证通过：期望前台包名=$expected，实际前台包名=$pkg")
            showMiniOverlay()
            return
        }
        if (pkg in browserPackages) {
            val reason = "步骤4 失败：浏览器在前台（实际包名=$pkg），目标 App 没有接管；已停止，不用浏览器页面状态作证明"
            lastStatus = reason
            saveCurrentErrorReport(context, reason, "")
            TaskStore.appendLog(context, reason)
            showInterventionPanel(reason, pauseAutomation = false)
            return
        }
        directVerifyAttempts++
        TaskStore.appendLog(context, "步骤4 直达验证：期望前台包名=${expected ?: "未知"}，实际前台包名=${pkg.ifBlank { "拿不到窗口" }}（第 $directVerifyAttempts 次）")
        if (directVerifyAttempts >= 5) {
            directVerifyAttempts = 0
            val reason = "步骤4 失败：超时后目标 App 仍未到前台（期望包名=${expected ?: "未知"}，实际包名=${pkg.ifBlank { "拿不到窗口" }}）"
            lastStatus = reason
            saveCurrentErrorReport(context, reason, "")
            TaskStore.appendLog(context, reason)
            showInterventionPanel(reason, pauseAutomation = false)
        } else {
            scheduleDirectVerify(context, 2000L)
        }
    }

    private val browserPackages = setOf(
        "com.android.chrome", "com.android.browser", "org.mozilla.firefox",
        "com.microsoft.emmx", "com.opera.browser", "com.heytap.browser",
        "com.coloros.browser", "com.vivo.browser", "com.mi.globalbrowser"
    )

    private fun treeText(root: AccessibilityNodeInfo): String {
        val sb = StringBuilder()
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        while (queue.isNotEmpty()) {
            val n = queue.removeFirst()
            n.text?.let { sb.append(it).append(' ') }
            n.contentDescription?.let { sb.append(it).append(' ') }
            for (i in 0 until n.childCount) n.getChild(i)?.let { queue.add(it) }
        }
        return sb.toString()
    }

    private fun commentProbe(task: CommentTask): String {
        val normalized = task.commentText.trim().replace(Regex("\\s+"), " ")
        return normalized.take(12).ifBlank { normalized }
    }

    private fun textOutsideInput(root: AccessibilityNodeInfo, input: AccessibilityNodeInfo?): String {
        val sb = StringBuilder()
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        while (queue.isNotEmpty()) {
            val n = queue.removeFirst()
            val isInput = n === input || n.isEditable || n.className?.toString()?.contains("EditText") == true
            if (!isInput) {
                n.text?.let { sb.append(it).append(' ') }
                n.contentDescription?.let { sb.append(it).append(' ') }
                n.hintText?.let { sb.append(it).append(' ') }
            }
            if (!isInput) {
                for (i in 0 until n.childCount) n.getChild(i)?.let { queue.add(it) }
            }
        }
        return sb.toString()
    }

    private fun countOccurrences(text: String, probe: String): Int {
        if (probe.isBlank()) return 0
        var count = 0
        var index = 0
        while (true) {
            val found = text.indexOf(probe, index)
            if (found < 0) break
            count++
            index = found + probe.length
        }
        return count
    }

    private fun normalizedText(text: String): String {
        return text.trim().replace(Regex("\\s+"), " ")
    }

    private fun inputMatchesComment(inputText: String, commentText: String): Boolean {
        val input = normalizedText(inputText)
        val comment = normalizedText(commentText)
        if (comment.isBlank()) return false
        return input == comment || input.contains(comment)
    }

    private fun isLoginBlock(text: String): Boolean {
        return listOf("请先登录", "立即登录", "登录后", "登录账号", "未登录", "去登录").any { text.contains(it) }
    }

    private fun isSecurityBlock(text: String): Boolean {
        return listOf(
            "验证码", "滑块", "安全验证", "身份验证", "人机验证", "请完成验证",
            "拖动滑块", "账号异常", "风险提示", "操作频繁", "请稍后再试"
        ).any { text.contains(it) }
    }

    fun resetSendState() {
        sendStage = 0
        sendWaitAttempts = 0
        pasteTried = false
        lastVisionSummary = "未使用截图视觉兜底"
        preSendProbeCount = 0
    }

    private fun packageForPlatform(platform: String): String {
        return PlatformRegistry.packageFor(platform)
    }

    private fun currentForegroundPackage(): String {
        return rootInActiveWindow?.packageName?.toString()?.ifBlank { "未知" } ?: "未知"
    }

    private fun searchFailureMessage(
        category: String,
        step: String,
        platform: String,
        expectedPackage: String,
        actualPackage: String,
        cause: String,
        nextStep: String
    ): String {
        return "失败类别：$category\n步骤：$step\n平台：$platform\n期望包名：$expectedPackage\n实际前台包名：${actualPackage.ifBlank { "未知" }}\n原因：$cause\n下一步：$nextStep"
    }

    private fun failSearchCategory(
        category: String,
        step: String,
        info: PlatformRegistry.PlatformInfo?,
        actualPackage: String,
        cause: String,
        nextStep: String
    ) {
        val platform = info?.label ?: searchPlatform.ifBlank { "未知平台" }
        val expected = info?.packageName ?: searchPackage.ifBlank { "未知" }
        val message = searchFailureMessage(category, step, platform, expected, actualPackage, cause, nextStep)
        failSearch(message)
    }

    private fun researchFailure(
        category: String,
        step: String,
        info: PlatformRegistry.PlatformInfo,
        actualPackage: String,
        cause: String,
        nextStep: String
    ): String {
        val message = searchFailureMessage(category, step, info.label, info.packageName, actualPackage, cause, nextStep)
        lastStatus = message
        TaskStore.appendLog(this, message)
        showInterventionPanel(message, pauseAutomation = false)
        return message
    }

    private fun loginOrSecurityCategory(text: String): String? {
        if (isSecurityBlock(text)) return "SEARCH_CAPTCHA_OR_SECURITY"
        if (isLoginBlock(text)) return "SEARCH_LOGIN_REQUIRED"
        return null
    }

    private fun loginOrSecurityNextStep(category: String): String {
        return if (category == "SEARCH_CAPTCHA_OR_SECURITY") {
            "请手动完成验证码/安全验证后重试；软件不会绕过安全检查。"
        } else {
            "请先在所选 App 登录后重试；软件不会代替登录。"
        }
    }

    private fun hasNoResultsText(text: String): Boolean {
        return listOf("没有找到", "暂无结果", "无搜索结果", "没有相关", "未找到相关", "No results", "No results found", "no results").any { text.contains(it, ignoreCase = true) }
    }

    private fun verifiedSearchResults(root: AccessibilityNodeInfo, info: PlatformRegistry.PlatformInfo): Boolean {
        val snapshot = captureWindowSnapshot(searchTopic, "")
        if (snapshot.packageName != info.packageName) return false
        val cards = extractResearchCards(root)
        if (cards.isNotEmpty()) return true
        val text = treeText(root)
        if (hasNoResultsText(text)) return false
        val resultTabs = listOf("综合", "视频", "用户", "图文", "笔记", "搜索结果", "相关搜索", "作品").any { text.contains(it) }
        return snapshot.hasResults && resultTabs && text.contains(searchTopic)
    }

    private fun platformInfoOrFail(platform: String): PlatformRegistry.PlatformInfo? {
        val info = PlatformRegistry.find(platform)
        if (info == null) {
            val message = searchFailureMessage(
                category = "SEARCH_UNSUPPORTED_PLATFORM_MODE",
                step = "平台校验",
                platform = platform,
                expectedPackage = "未内置",
                actualPackage = currentForegroundPackage(),
                cause = "未内置平台：$platform",
                nextStep = "请选择内置平台后重试；已停止，不回退其他平台或浏览器。"
            )
            lastStatus = message
            TaskStore.appendLog(this, message)
            showInterventionPanel(message, pauseAutomation = false)
            return null
        }
        if (!info.supported) {
            val message = searchFailureMessage(
                category = "SEARCH_UNSUPPORTED_PLATFORM_MODE",
                step = "平台校验",
                platform = info.label,
                expectedPackage = info.packageName,
                actualPackage = currentForegroundPackage(),
                cause = info.unsupportedReason,
                nextStep = "请选择支持的平台后重试；已停止，不回退其他平台或浏览器。"
            )
            lastStatus = message
            TaskStore.appendLog(this, message)
            showInterventionPanel(message, pauseAutomation = false)
            return null
        }
        TaskStore.appendLog(this, PlatformRegistry.routeSummary(info.label))
        return info
    }

    private fun searchHintScore(node: AccessibilityNodeInfo, info: PlatformRegistry.PlatformInfo?): Int {
        if (info == null) return 0
        val text = nodeText(node)
        val viewId = node.viewIdResourceName ?: ""
        var score = 0
        if (info.searchTexts.any { it.isNotBlank() && text.contains(it, ignoreCase = true) }) score += 700
        if (info.searchDescriptions.any { it.isNotBlank() && text.contains(it, ignoreCase = true) }) score += 500
        if (info.searchViewIdHints.any { it.isNotBlank() && viewId.contains(it, ignoreCase = true) }) score += 900
        if (viewId.contains("search", ignoreCase = true)) score += 350
        return score
    }

    private fun nodeSignature(node: AccessibilityNodeInfo, depth: Int = -1, indexInParent: Int = -1, parentSummary: String = ""): NodeSignature {
        val b = nodeBounds(node)
        val dm = resources.displayMetrics
        val x = if (dm.widthPixels > 0) b.centerX().toFloat() / dm.widthPixels else 0.5f
        val y = if (dm.heightPixels > 0) b.centerY().toFloat() / dm.heightPixels else 0.5f
        return NodeSignature(
            text = node.text?.toString()?.trim() ?: "",
            description = node.contentDescription?.toString()?.trim() ?: "",
            className = node.className?.toString() ?: "",
            viewId = node.viewIdResourceName ?: "",
            x = x.coerceIn(0f, 1f),
            y = y.coerceIn(0f, 1f),
            boundsText = "${b.left},${b.top},${b.right},${b.bottom}",
            clickable = node.isClickable,
            editable = node.isEditable,
            focused = node.isFocused,
            depth = depth,
            indexInParent = indexInParent,
            parentSummary = parentSummary,
            visible = node.isVisibleToUser,
            enabled = node.isEnabled
        )
    }

    private fun collectSignatures(root: AccessibilityNodeInfo): List<NodeSignature> {
        val out = mutableListOf<NodeSignature>()
        val queue = ArrayDeque<Triple<AccessibilityNodeInfo, Int, Pair<Int, String>>>()
        queue.add(Triple(root, 0, -1 to ""))
        var visited = 0
        while (queue.isNotEmpty() && visited < 1200 && out.size < 220) {
            val (node, depth, meta) = queue.removeFirst()
            visited++
            val text = nodeText(node)
            val relevant = node.isClickable || node.isEditable || node.isFocused ||
                listOf("评论", "搜索", "发送", "发布", "视频", "综合", "全部").any { text.contains(it) }
            if (relevant) out.add(nodeSignature(node, depth, meta.first, meta.second))
            val parentSummary = "${node.className ?: ""}:${node.viewIdResourceName ?: ""}:${nodeText(node).take(24)}"
            for (i in 0 until node.childCount) node.getChild(i)?.let { queue.add(Triple(it, depth + 1, i to parentSummary)) }
        }
        return out
    }

    private fun selectorFromSignature(sig: NodeSignature): NodeSelector {
        return NodeSelector(sig.text, sig.description, sig.viewId, sig.className, sig.boundsText, sig.clickable, sig.editable, sig.depth, sig.indexInParent, sig.parentSummary)
    }

    private fun selectorFromStep(step: PointStore.MemoryStep): NodeSelector {
        val sig = step.nodeSignature
        fun field(name: String): String = Regex("$name=([^\\s]+)").find(sig)?.groupValues?.getOrNull(1)?.trim().orEmpty()
        return NodeSelector(
            text = step.selectorText.ifBlank { Regex("text=(.*?) desc=").find(sig)?.groupValues?.getOrNull(1)?.trim().orEmpty() },
            desc = step.selectorDesc.ifBlank { Regex("desc=(.*?) class=").find(sig)?.groupValues?.getOrNull(1)?.trim().orEmpty() },
            viewId = step.selectorViewId.ifBlank { field("viewId") },
            className = step.selectorClass.ifBlank { field("class") },
            boundsText = field("bounds"),
            clickable = sig.contains("clickable=true"),
            editable = sig.contains("editable=true"),
            depth = if (step.selectorDepth >= 0) step.selectorDepth else field("depth").toIntOrNull() ?: -1,
            indexInParent = if (step.selectorIndex >= 0) step.selectorIndex else field("index").toIntOrNull() ?: -1,
            parentSummary = step.selectorParent.ifBlank { Regex("parent=(.*?) visible=").find(sig)?.groupValues?.getOrNull(1)?.trim().orEmpty() }
        )
    }

    private fun findNodeBySelector(root: AccessibilityNodeInfo, selector: NodeSelector, targetX: Float? = null, targetY: Float? = null): AccessibilityNodeInfo? {
        val dm = resources.displayMetrics
        val targetPx = if (targetX != null && dm.widthPixels > 0) targetX * dm.widthPixels else null
        val targetPy = if (targetY != null && dm.heightPixels > 0) targetY * dm.heightPixels else null
        val savedBounds = selector.boundsText.split(",").mapNotNull { it.toIntOrNull() }.takeIf { it.size == 4 }?.let { Rect(it[0], it[1], it[2], it[3]) }
        val queue = ArrayDeque<Triple<AccessibilityNodeInfo, Int, Pair<Int, String>>>()
        queue.add(Triple(root, 0, -1 to ""))
        var best: AccessibilityNodeInfo? = null
        var bestScore = Int.MIN_VALUE
        while (queue.isNotEmpty()) {
            val (node, depth, meta) = queue.removeFirst()
            val target = if (node.isEditable) node else clickableAncestor(node) ?: node
            val b = nodeBounds(target)
            if (b.width() > 0 && b.height() > 0 && target.isVisibleToUser) {
                var score = 0
                val nodeTextValue = node.text?.toString()?.trim() ?: ""
                val nodeDesc = node.contentDescription?.toString()?.trim() ?: ""
                if (selector.viewId.isNotBlank() && (node.viewIdResourceName == selector.viewId || target.viewIdResourceName == selector.viewId)) score += 1200
                if (selector.text.isNotBlank()) {
                    if (nodeTextValue == selector.text) score += 800 else if (nodeTextValue.contains(selector.text)) score += 500
                }
                if (selector.desc.isNotBlank()) {
                    if (nodeDesc == selector.desc) score += 800 else if (nodeDesc.contains(selector.desc)) score += 500
                }
                if (selector.className.isNotBlank() && (node.className?.toString() == selector.className || target.className?.toString() == selector.className)) score += 150
                if (savedBounds != null && b == savedBounds) score += 900
                if (targetPx != null && targetPy != null) {
                    if (b.contains(targetPx.toInt(), targetPy.toInt())) score += 800
                    val dx = (b.centerX() - targetPx) / maxOf(1, dm.widthPixels)
                    val dy = (b.centerY() - targetPy) / maxOf(1, dm.heightPixels)
                    val dist = kotlin.math.sqrt(dx * dx + dy * dy)
                    if (dist < 0.35f) score += (350 - dist * 1000).toInt()
                }
                if (selector.clickable && target.isClickable) score += 150
                if (selector.editable && target.isEditable) score += 200
                if (selector.depth >= 0 && depth == selector.depth) score += 120
                if (selector.indexInParent >= 0 && meta.first == selector.indexInParent) score += 120
                if (selector.parentSummary.isNotBlank() && meta.second.isNotBlank() && (meta.second.contains(selector.parentSummary.take(24)) || selector.parentSummary.contains(meta.second.take(24)))) score += 200
                if (target.isEnabled) score += 30
                if (score > bestScore) {
                    bestScore = score
                    best = target
                }
            }
            val parentSummary = "${node.className ?: ""}:${node.viewIdResourceName ?: ""}:${nodeText(node).take(24)}"
            for (i in 0 until node.childCount) node.getChild(i)?.let { queue.add(Triple(it, depth + 1, i to parentSummary)) }
        }
        return if (bestScore >= 400) best else null
    }

    private fun nodeAtPoint(root: AccessibilityNodeInfo, x: Float, y: Float): NodeSignature? {
        val dm = resources.displayMetrics
        val px = (x * dm.widthPixels).toInt()
        val py = (y * dm.heightPixels).toInt()
        val queue = ArrayDeque<Triple<AccessibilityNodeInfo, Int, Pair<Int, String>>>()
        queue.add(Triple(root, 0, -1 to ""))
        var best: NodeSignature? = null
        var bestArea = Long.MAX_VALUE
        var bestScore = Int.MIN_VALUE
        while (queue.isNotEmpty()) {
            val (node, depth, meta) = queue.removeFirst()
            val b = nodeBounds(node)
            if (b.contains(px, py) && b.width() > 0 && b.height() > 0 && node.isVisibleToUser) {
                val target = if (node.isEditable) node else clickableAncestor(node) ?: node
                val tb = nodeBounds(target)
                val area = tb.width().toLong() * tb.height().toLong()
                var score = 0
                if (target.isEditable) score += 500
                if (target.isClickable) score += 400
                if (nodeText(target).isNotBlank()) score += 100
                if (score > bestScore || (score == bestScore && area < bestArea)) {
                    bestScore = score
                    bestArea = area
                    best = nodeSignature(target, depth, meta.first, meta.second).copy(x = x.coerceIn(0f, 1f), y = y.coerceIn(0f, 1f))
                }
            }
            val parentSummary = "${node.className ?: ""}:${node.viewIdResourceName ?: ""}:${nodeText(node).take(24)}"
            for (i in 0 until node.childCount) node.getChild(i)?.let { queue.add(Triple(it, depth + 1, i to parentSummary)) }
        }
        return best
    }

    private fun waitUntilStable(timeoutMs: Long, intervalMs: Long = 250L, condition: () -> Boolean, onDone: (Boolean) -> Unit) {
        val start = System.currentTimeMillis()
        var stableCount = 0
        fun poll() {
            val ok = try { condition() } catch (_: Exception) { false }
            stableCount = if (ok) stableCount + 1 else 0
            if (stableCount >= 2) {
                onDone(true)
                return
            }
            if (System.currentTimeMillis() - start >= timeoutMs) {
                onDone(false)
                return
            }
            handler.postDelayed({ poll() }, intervalMs)
        }
        poll()
    }

    private fun captureWindowSnapshot(topic: String = "", probe: String = ""): WindowSnapshot {
        val root = rootInActiveWindow
        if (root == null) {
            return WindowSnapshot("", lastEventClassName, "no-window", "", false, false, false, false, false, false, "", 0, emptyList())
        }
        val pkg = root.packageName?.toString() ?: ""
        val allText = treeText(root)
        val input = findEditableCommentBox(root)
        val searchBox = findSearchBox(root)
        val signatures = collectSignatures(root)
        val clickableCount = signatures.count { it.clickable }
        val hasCommentInput = input != null
        val hasCommentPanel = hasCommentInput || listOf("全部评论", "评论区", "留下你的精彩评论", "写评论").any { allText.contains(it) }
        val hasSearchEditable = searchBox != null
        val searchFocused = searchBox?.isFocused == true
        val topicHit = topic.isBlank() || allText.contains(topic)
        val resultIndicators = listOf("综合", "视频", "用户", "全部", "相关", "作品", "搜索结果").any { allText.contains(it) }
        val hasResults = topicHit && (resultIndicators || clickableCount >= 8) && !hasSearchEditable
        val hasSend = findSendButton(root, input) != null
        val editableText = input?.text?.toString() ?: searchBox?.text?.toString() ?: ""
        val outsideCount = if (probe.isBlank()) 0 else countOccurrences(textOutsideInput(root, input), probe)
        val textHash = normalizedText(allText).take(800).hashCode()
        val signature = "pkg=$pkg activity=$lastEventClassName input=$hasCommentInput panel=$hasCommentPanel search=$hasSearchEditable focused=$searchFocused results=$hasResults send=$hasSend editableLen=${editableText.length} outside=$outsideCount clickable=$clickableCount textHash=$textHash"
        return WindowSnapshot(pkg, lastEventClassName, signature, allText, hasCommentInput, hasCommentPanel, hasSearchEditable, searchFocused, hasResults, hasSend, editableText, outsideCount, signatures)
    }

    private fun snapshotSummary(snapshot: WindowSnapshot): String {
        val texts = snapshot.signatures.map { listOf(it.text, it.description).firstOrNull { s -> s.isNotBlank() } ?: "" }
            .filter { it.isNotBlank() }.distinct().take(8).joinToString(" / ")
        return "${snapshot.signature} texts=$texts"
    }

    private fun findNodeBySignature(root: AccessibilityNodeInfo, signatureText: String, targetX: Float? = null, targetY: Float? = null): AccessibilityNodeInfo? {
        if (signatureText.isBlank() || signatureText.contains("无节点签名")) return null
        val viewId = Regex("viewId=([^\\s]+)").find(signatureText)?.groupValues?.getOrNull(1)?.trim().orEmpty()
        val label = Regex("text=(.*?) desc=").find(signatureText)?.groupValues?.getOrNull(1)?.trim().orEmpty().ifBlank {
            Regex("text=(.*?) class=").find(signatureText)?.groupValues?.getOrNull(1)?.trim().orEmpty()
        }
        val descLabel = Regex("desc=(.*?) class=").find(signatureText)?.groupValues?.getOrNull(1)?.trim().orEmpty()
        val className = Regex("class=([^\\s]+)").find(signatureText)?.groupValues?.getOrNull(1)?.trim().orEmpty()
        val boundsText = Regex("bounds=([^\\s]+)").find(signatureText)?.groupValues?.getOrNull(1)?.trim().orEmpty()
        val savedBounds = boundsText.split(",").mapNotNull { it.toIntOrNull() }.takeIf { it.size == 4 }?.let { Rect(it[0], it[1], it[2], it[3]) }
        val savedClickable = signatureText.contains("clickable=true")
        val savedEditable = signatureText.contains("editable=true")
        val dm = resources.displayMetrics
        val targetPx = if (targetX != null && dm.widthPixels > 0) targetX * dm.widthPixels else null
        val targetPy = if (targetY != null && dm.heightPixels > 0) targetY * dm.heightPixels else null
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var best: AccessibilityNodeInfo? = null
        var bestScore = Int.MIN_VALUE
        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()
            val target = if (node.isEditable) node else clickableAncestor(node) ?: node
            val b = nodeBounds(target)
            if (b.width() > 0 && b.height() > 0) {
                var score = 0
                val text = nodeText(node)
                val targetText = nodeText(target)
                if (viewId.isNotBlank() && (node.viewIdResourceName == viewId || target.viewIdResourceName == viewId)) score += 1200
                if (label.isNotBlank()) {
                    if (text.trim() == label || targetText.trim() == label) score += 700
                    else if (text.contains(label) || targetText.contains(label)) score += 450
                }
                if (descLabel.isNotBlank()) {
                    val nodeDesc = node.contentDescription?.toString()?.trim() ?: ""
                    if (nodeDesc == descLabel) score += 700
                    else if (nodeDesc.contains(descLabel)) score += 450
                }
                if (className.isNotBlank() && (node.className?.toString() == className || target.className?.toString() == className)) score += 120
                if (savedBounds != null && b == savedBounds) score += 900
                if (targetPx != null && targetPy != null) {
                    if (b.contains(targetPx.toInt(), targetPy.toInt())) score += 800
                    val dx = (b.centerX() - targetPx) / maxOf(1, dm.widthPixels)
                    val dy = (b.centerY() - targetPy) / maxOf(1, dm.heightPixels)
                    val dist = kotlin.math.sqrt(dx * dx + dy * dy)
                    if (dist < 0.35f) score += (350 - dist * 1000).toInt()
                }
                if (savedClickable && target.isClickable) score += 150
                if (savedEditable && target.isEditable) score += 200
                if (target.isEnabled) score += 30
                if (score > bestScore) {
                    bestScore = score
                    best = target
                }
            }
            for (i in 0 until node.childCount) node.getChild(i)?.let { queue.add(it) }
        }
        return if (bestScore >= 350) best else null
    }

    private fun findSearchBox(root: AccessibilityNodeInfo, platform: String = ""): AccessibilityNodeInfo? {
        val info = PlatformRegistry.find(platform.ifBlank { searchPlatform })
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var best: AccessibilityNodeInfo? = null
        var bestScore = Int.MIN_VALUE
        val rootBounds = nodeBounds(root)
        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()
            if (node.isEditable) {
                val text = nodeText(node)
                val b = nodeBounds(node)
                var score = searchHintScore(node, info)
                if (text.contains("搜索") || text.contains("search", ignoreCase = true)) score += 800
                if (node.isFocused) score += 300
                if (b.centerY() < rootBounds.height() * 0.45) score += 250
                if (b.width() > rootBounds.width() * 0.3) score += 100
                if (score > bestScore) {
                    bestScore = score
                    best = node
                }
            }
            for (i in 0 until node.childCount) node.getChild(i)?.let { queue.add(it) }
        }
        return if (bestScore >= 250) best else null
    }

    private fun findSearchEntry(root: AccessibilityNodeInfo, platform: String = ""): AccessibilityNodeInfo? {
        val info = PlatformRegistry.find(platform.ifBlank { searchPlatform })
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var best: AccessibilityNodeInfo? = null
        var bestScore = Int.MIN_VALUE
        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()
            val text = nodeText(node)
            val hintScore = searchHintScore(node, info)
            if (hintScore > 0 || text.contains("搜索") || text.contains("search", ignoreCase = true)) {
                val target = clickableAncestor(node) ?: node
                var score = hintScore + nodeBounds(target).centerY()
                if (clickableAncestor(node) != null) score += 500
                if (score > bestScore) {
                    bestScore = score
                    best = target
                }
            }
            for (i in 0 until node.childCount) node.getChild(i)?.let { queue.add(it) }
        }
        return best
    }

    private fun findSearchSubmit(root: AccessibilityNodeInfo, input: AccessibilityNodeInfo?, platform: String = ""): AccessibilityNodeInfo? {
        val info = PlatformRegistry.find(platform.ifBlank { searchPlatform })
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        val inputBounds = input?.let { nodeBounds(it) }
        var best: AccessibilityNodeInfo? = null
        var bestScore = Int.MIN_VALUE
        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()
            val text = nodeText(node)
            val hintScore = searchHintScore(node, info)
            if (hintScore > 0 || listOf("搜索", "Search", "确定").any { text.contains(it) }) {
                val target = clickableAncestor(node) ?: node
                if (target === input) continue
                val b = nodeBounds(target)
                var score = hintScore
                if (clickableAncestor(node) != null) score += 500
                if (inputBounds != null && kotlin.math.abs(b.centerY() - inputBounds.centerY()) < 220) score += 300
                if (b.centerX() > nodeBounds(root).width() * 0.55) score += 150
                if (score > bestScore) {
                    bestScore = score
                    best = target
                }
            }
            for (i in 0 until node.childCount) node.getChild(i)?.let { queue.add(it) }
        }
        return best
    }

    private fun findRoleNode(root: AccessibilityNodeInfo, role: String, platform: String = ""): AccessibilityNodeInfo? {
        return when (PointStore.kindToRole(role)) {
            PointStore.ROLE_COMMENT_ENTRY -> findCommentEntry(root) ?: findPlaceholderInput(root)
            PointStore.ROLE_COMMENT_INPUT, PointStore.ROLE_COMMENT_TEXT -> findEditableCommentBox(root) ?: findPlaceholderInput(root)
            PointStore.ROLE_SEND -> findSendButton(root, findEditableCommentBox(root))?.first
            PointStore.ROLE_SEARCH_BOX -> findSearchBox(root, platform) ?: findSearchEntry(root, platform)
            PointStore.ROLE_SEARCH_SUBMIT -> findSearchSubmit(root, findSearchBox(root, platform), platform)
            PointStore.ROLE_VIDEO_RESULT -> findVideoResultNode(root)
            PointStore.ROLE_PUBLISH_ENTRY -> findPublishEntryNode(root)
            PointStore.ROLE_MEDIA_SELECT -> findMediaSelectNode(root)
            PointStore.ROLE_CAPTION_INPUT -> findCaptionInput(root)
            PointStore.ROLE_PUBLISH_NEXT -> findPublishNextNode(root)
            PointStore.ROLE_PUBLISH_SUBMIT -> findPublishSubmitNode(root)
            else -> null
        }
    }

    private fun findNodeByKeywords(root: AccessibilityNodeInfo, keywords: List<String>, preferLower: Boolean = false): AccessibilityNodeInfo? {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        val rootBounds = nodeBounds(root)
        var best: AccessibilityNodeInfo? = null
        var bestScore = Int.MIN_VALUE
        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()
            val text = nodeText(node)
            if (keywords.any { text.contains(it, ignoreCase = true) }) {
                val target = clickableAncestor(node) ?: node
                val b = nodeBounds(target)
                var score = 0
                if (clickableAncestor(node) != null) score += 600
                if (target.isEnabled) score += 100
                if (preferLower && b.centerY() > rootBounds.height() * 0.45) score += 200
                score += b.centerY() / 20
                if (score > bestScore) {
                    bestScore = score
                    best = target
                }
            }
            for (i in 0 until node.childCount) node.getChild(i)?.let { queue.add(it) }
        }
        return best
    }

    private fun findPublishEntryNode(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        return findNodeByKeywords(root, listOf("发布作品", "发布视频", "投稿", "上传视频", "发视频", "发布", "Post", "Upload"), preferLower = true)
    }

    private fun findMediaSelectNode(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        return findNodeByKeywords(root, listOf("选择视频", "选择照片", "相册", "上传", "媒体", "照片", "视频", "Select", "Upload"), preferLower = false)
    }

    private fun findCaptionInput(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        val rootBounds = nodeBounds(root)
        var best: AccessibilityNodeInfo? = null
        var bestScore = Int.MIN_VALUE
        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()
            if (node.isEditable) {
                val text = nodeText(node)
                val b = nodeBounds(node)
                var score = 0
                if (listOf("标题", "文案", "描述", "作品描述", "添加标题", "说点什么", "caption", "title", "description").any { text.contains(it, ignoreCase = true) }) score += 800
                if (node.isFocused) score += 300
                if (b.width() > rootBounds.width() * 0.35) score += 150
                score += b.centerY() / 10
                if (score > bestScore) {
                    bestScore = score
                    best = node
                }
            }
            for (i in 0 until node.childCount) node.getChild(i)?.let { queue.add(it) }
        }
        return best ?: findEditableCommentBox(root)
    }

    private fun findPublishNextNode(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        return findNodeByKeywords(root, listOf("下一步", "Next", "继续"), preferLower = true)
    }

    private fun findPublishSubmitNode(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        return findNodeByKeywords(root, listOf("发布", "投稿", "发表", "Post", "Share"), preferLower = true)
            ?: findPublishButton(root)
    }

    private fun publishSuccessCount(text: String): Int {
        return listOf("发布成功", "已发布", "投稿成功", "发布完成", "发布成功状态").sumOf { countOccurrences(text, it) }
    }

    private fun focusedEditable(snapshot: WindowSnapshot): Boolean {
        return snapshot.signatures.any { it.editable && it.focused } || snapshot.searchFocused
    }

    private fun publishPageVisible(text: String): Boolean {
        return listOf("发布作品", "添加标题", "作品描述", "发布设置", "选择视频", "上传视频", "投稿", "发布").any { text.contains(it) }
    }

    private fun findVideoResultNode(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var best: AccessibilityNodeInfo? = null
        var bestScore = Int.MIN_VALUE
        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()
            val target = clickableAncestor(node)
            if (target != null) {
                val text = nodeText(node).trim()
                val b = nodeBounds(target)
                if (text.length >= 4 && b.width() > 120 && b.height() > 60) {
                    val score = b.width() + b.height() + text.length
                    if (score > bestScore) {
                        bestScore = score
                        best = target
                    }
                }
            }
            for (i in 0 until node.childCount) node.getChild(i)?.let { queue.add(it) }
        }
        return best
    }

    private fun verifySemanticTransition(role: String, before: WindowSnapshot, after: WindowSnapshot, topic: String, probe: String): Boolean {
        return when (PointStore.kindToRole(role)) {
            PointStore.ROLE_COMMENT_ENTRY -> after.hasCommentInput || (after.hasCommentPanel && !before.hasCommentPanel) || focusedEditable(after)
            PointStore.ROLE_COMMENT_INPUT -> after.hasCommentInput && (focusedEditable(after) || after.signature != before.signature)
            PointStore.ROLE_COMMENT_TEXT -> probe.isNotBlank() && after.editableText.contains(probe)
            PointStore.ROLE_SEND -> {
                val inputCleared = probe.isBlank() || !after.editableText.contains(probe)
                if (probe.isNotBlank()) inputCleared && after.outsideProbeCount > before.outsideProbeCount
                else before.editableText.isNotBlank() && after.editableText.isBlank() && after.hasCommentPanel
            }
            PointStore.ROLE_SEARCH_BOX -> after.hasSearchEditable && (after.searchFocused || !before.hasSearchEditable || after.signature != before.signature)
            PointStore.ROLE_SEARCH_SUBMIT -> after.hasResults || (topic.isNotBlank() && after.allText.contains(topic) && after.signature != before.signature)
            PointStore.ROLE_VIDEO_RESULT -> after.signature != before.signature && (after.hasCommentPanel || after.allText.contains("评论") || !after.hasResults)
            PointStore.ROLE_PUBLISH_ENTRY -> publishPageVisible(after.allText) && after.signature != before.signature
            PointStore.ROLE_MEDIA_SELECT -> after.signature != before.signature && listOf("相册", "选择", "上传", "媒体", "照片", "视频").any { after.allText.contains(it) }
            PointStore.ROLE_CAPTION_INPUT -> after.hasCommentInput && (focusedEditable(after) || after.signature != before.signature)
            PointStore.ROLE_PUBLISH_NEXT -> after.signature != before.signature && publishPageVisible(after.allText)
            PointStore.ROLE_PUBLISH_SUBMIT -> publishSuccessCount(after.allText) > publishSuccessCount(before.allText)
            else -> after.signature != before.signature
        }
    }

    private fun executeSemanticPoint(
        platform: String,
        role: String,
        label: String,
        topic: String = "",
        commentProbe: String = "",
        onResult: (Boolean, Boolean, String) -> Unit
    ) {
        val normalizedRole = PointStore.kindToRole(role)
        if (semanticTapInProgress) {
            onResult(false, false, "点位真实点击验证失败：已有语义点位正在执行")
            return
        }
        val point = PointStore.loadSemantic(this, platform, normalizedRole)
        if (point == null) {
            val msg = "点位真实点击验证失败：$platform ${PointStore.roleDisplayName(normalizedRole)} 未配置语义点位"
            TaskStore.appendLog(this, msg)
            onResult(false, false, msg)
            return
        }
        semanticTapInProgress = true
        removeCalibration()
        val before = captureWindowSnapshot(topic, commentProbe)
        fun finishAfterAction(gestureOk: Boolean, method: String) {
            handler.postDelayed({
                val after = captureWindowSnapshot(topic, commentProbe)
                val transitionOk = gestureOk && verifySemanticTransition(normalizedRole, before, after, topic, commentProbe)
                semanticTapInProgress = false
                val msg = "点位真实点击验证：平台=$platform 角色=${PointStore.roleDisplayName(normalizedRole)} 方法=$method 手势完成=$gestureOk 转换验证=$transitionOk 期望=${point.expectedTransition} before=${snapshotSummary(before)} after=${snapshotSummary(after)}"
                TaskStore.appendLog(this, msg)
                onResult(gestureOk, transitionOk, msg)
            }, if (normalizedRole == PointStore.ROLE_SEND) 1500L else 1000L)
        }
        val root = rootInActiveWindow
        val node = root?.let { findNodeBySignature(it, point.nodeSignature, point.x, point.y) ?: findRoleNode(it, normalizedRole, platform) }
        if (node != null) {
            if (clickNode(node)) {
                TaskStore.appendLog(this, "$label：已按语义签名/角色控件点击，等待转换验证")
                finishAfterAction(true, "控件点击")
            } else {
                tapNodeCenter(node, label) { ok -> finishAfterAction(ok, "控件坐标点击") }
            }
        } else {
            tapAtFraction(point.x, point.y, label) { ok -> finishAfterAction(ok, "语义坐标点击") }
        }
    }

    private fun testSemanticPointInternal(platform: String, role: String) {
        val point = PointStore.loadSemantic(this, platform, role)
        if (point == null) {
            val msg = "点位真实点击验证失败：$platform ${PointStore.roleDisplayName(role)} 未配置，先同步识别或重新校准"
            lastStatus = msg
            TaskStore.appendLog(this, msg)
            showInterventionPanel(msg, pauseAutomation = false)
            return
        }
        lastStatus = "点位真实点击验证进行中：$platform ${PointStore.roleDisplayName(role)}"
        TaskStore.appendLog(this, "点位真实点击验证开始：平台=$platform 角色=${PointStore.roleDisplayName(role)} 标签=${point.label} 坐标 X ${(point.x * 100).toInt()}% · Y ${(point.y * 100).toInt()}%")
        executeSemanticPoint(platform, role, "测试点位点击", searchTopic, "") { gestureOk, transitionOk, msg ->
            lastStatus = if (gestureOk && transitionOk) {
                "点位真实点击验证通过：手势完成且转换验证通过"
            } else {
                "点位真实点击验证失败：手势完成=$gestureOk 转换验证=$transitionOk"
            }
            TaskStore.appendLog(this, lastStatus)
            if (!(gestureOk && transitionOk)) showInterventionPanel(msg, pauseAutomation = false) else showMiniOverlay()
        }
    }

    private fun startSyncRecognitionInternal(platform: String) {
        syncActive = true
        syncPlatform = platform
        overlayPlatform = platform
        syncTappedNode = null
        syncPollAttempts = 0
        val rootPkg = rootInActiveWindow?.packageName?.toString() ?: ""
        syncBefore = if (rootPkg.isNotBlank() && rootPkg != packageName && rootPkg !in browserPackages) {
            captureWindowSnapshot(searchTopic, "")
        } else {
            null
        }
        TaskStore.appendLog(this, "同步识别开始：平台=$platform。切到目标 App 后工具记录点击前窗口；你点目标按钮后，工具对比变化并反馈候选角色，确认命名后才保存。")
        showSyncControl()
        handler.postDelayed({ pollSyncRecognition() }, 800L)
    }

    fun cancelSyncRecognition() {
        if (!syncActive) return
        syncActive = false
        syncBefore = null
        syncTappedNode = null
        TaskStore.appendLog(this, "同步识别已取消")
    }

    private fun showSyncControl() {
        removeIntervention()
        val wm = getSystemService(WindowManager::class.java) ?: return
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.argb(235, 15, 23, 42))
            setPadding(16, 10, 16, 10)
            gravity = Gravity.CENTER_VERTICAL
        }
        val label = TextView(this).apply {
            text = if (syncBefore == null) "同步识别：切到目标App" else "同步识别：点目标按钮"
            setTextColor(Color.WHITE)
            textSize = 13f
        }
        bar.addView(label, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        bar.addView(Button(this).apply {
            text = "记录点击前"
            setOnClickListener {
                syncBefore = captureWindowSnapshot(searchTopic, "")
                syncPollAttempts = 0
                TaskStore.appendLog(this@AutomationService, "同步识别已记录点击前窗口：${syncBefore?.let { snapshotSummary(it) } ?: "无"}")
                showSyncControl()
            }
        })
        bar.addView(Button(this).apply {
            text = "识别变化"
            setOnClickListener { finishSyncRecognition("手动识别") }
        })
        bar.addView(Button(this).apply {
            text = "取消"
            setOnClickListener {
                cancelSyncRecognition()
                showMiniOverlay()
            }
        })
        try {
            wm.addView(bar, interventionParams(Gravity.TOP, focusable = false))
            interventionRoot = bar
            overlayMode = "sync"
            overlayReady = true
            overlayStatus = "同步识别小控制条已显示：只保留顶部小条可触摸，目标 App 可正常点击"
            TaskStore.appendLog(this, overlayStatus)
        } catch (e: Exception) {
            overlayReady = false
            overlayStatus = "同步识别小控制条添加失败：WindowManager.addView 失败：${e.javaClass.simpleName}: ${e.message}"
            TaskStore.appendLog(this, overlayStatus)
        }
    }

    private fun handleSyncEvent(event: AccessibilityEvent) {
        if (event.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED) {
            event.source?.let { syncTappedNode = nodeSignature(it) }
            if (syncBefore != null) {
                handler.postDelayed({ finishSyncRecognition("点击事件") }, 900L)
            }
        } else if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED || event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
            handler.postDelayed({ pollSyncRecognition() }, 500L)
        }
    }

    private fun pollSyncRecognition() {
        if (!syncActive) return
        val rootPkg = rootInActiveWindow?.packageName?.toString() ?: ""
        if (syncBefore == null) {
            if (rootPkg.isNotBlank() && rootPkg != packageName && rootPkg !in browserPackages) {
                syncBefore = captureWindowSnapshot(searchTopic, "")
                syncPollAttempts = 0
                TaskStore.appendLog(this, "同步识别已记录点击前窗口：${snapshotSummary(syncBefore!!)}")
                showSyncControl()
            } else {
                handler.postDelayed({ pollSyncRecognition() }, 800L)
            }
            return
        }
        syncPollAttempts++
        val after = captureWindowSnapshot(searchTopic, "")
        if (after.signature != syncBefore!!.signature && after.packageName == syncBefore!!.packageName) {
            finishSyncRecognition("窗口变化")
            return
        }
        if (syncPollAttempts >= 40) {
            val msg = "同步识别失败：超时内没检测到窗口变化，请确认已点目标按钮，或点“识别变化”手动对比"
            TaskStore.appendLog(this, msg)
            showInterventionPanel(msg, pauseAutomation = false)
            syncActive = false
            return
        }
        handler.postDelayed({ pollSyncRecognition() }, 800L)
    }

    private fun finishSyncRecognition(source: String) {
        if (!syncActive) return
        val before = syncBefore
        if (before == null) {
            TaskStore.appendLog(this, "同步识别未完成：还没记录点击前窗口，先切到目标 App 并点“记录点击前”")
            showSyncControl()
            return
        }
        val after = captureWindowSnapshot(searchTopic, "")
        syncActive = false
        val candidate = inferSyncCandidate(before, after, syncTappedNode)
        TaskStore.appendLog(this, "同步识别候选：来源=$source 角色=${PointStore.roleDisplayName(candidate.role)} 置信度=${candidate.confidence}% 证据=${candidate.evidence} before=${snapshotSummary(before)} after=${snapshotSummary(after)}")
        showSyncCandidatePanel(before, after, candidate)
    }

    private fun inferSyncCandidate(before: WindowSnapshot, after: WindowSnapshot, tapped: NodeSignature?): SyncCandidate {
        fun sigFor(role: String): NodeSignature? {
            if (tapped != null) return tapped
            return when (role) {
                PointStore.ROLE_COMMENT_ENTRY -> before.signatures.firstOrNull { it.text.contains("评论") || it.description.contains("评论") }
                PointStore.ROLE_SEARCH_BOX -> after.signatures.firstOrNull { it.editable && (it.text.contains("搜索") || it.description.contains("搜索") || it.focused) }
                    ?: before.signatures.firstOrNull { it.text.contains("搜索") || it.description.contains("搜索") }
                PointStore.ROLE_SEARCH_SUBMIT -> before.signatures.firstOrNull { it.text.contains("搜索") || it.description.contains("搜索") }
                PointStore.ROLE_SEND -> before.signatures.firstOrNull { it.text.contains("发送") || it.description.contains("发送") || it.text.contains("发布") }
                PointStore.ROLE_VIDEO_RESULT -> before.signatures.firstOrNull { it.clickable && it.text.length >= 4 }
                else -> before.signatures.firstOrNull { it.clickable } ?: after.signatures.firstOrNull { it.clickable }
            }
        }
        val tappedText = listOf(tapped?.text ?: "", tapped?.description ?: "").joinToString(" ")
        val role: String
        val evidence: String
        val confidence: Int
        when {
            after.hasCommentInput && !before.hasCommentInput -> {
                role = PointStore.ROLE_COMMENT_ENTRY
                evidence = "点击后评论输入框/评论面板出现"
                confidence = 88
            }
            after.hasSearchEditable && (!before.hasSearchEditable || after.searchFocused) -> {
                role = PointStore.ROLE_SEARCH_BOX
                evidence = "点击后搜索输入框出现或获得焦点"
                confidence = 86
            }
            after.hasResults && !before.hasResults -> {
                role = if (before.hasSearchEditable || tappedText.contains("搜索")) PointStore.ROLE_SEARCH_SUBMIT else PointStore.ROLE_VIDEO_RESULT
                evidence = "点击后结果页出现并包含话题/结果条目"
                confidence = 84
            }
            before.editableText.isNotBlank() && after.editableText.isBlank() && after.hasCommentPanel -> {
                role = PointStore.ROLE_SEND
                evidence = "点击后输入框清空且评论面板仍在"
                confidence = 72
            }
            tappedText.contains("评论") -> {
                role = PointStore.ROLE_COMMENT_ENTRY
                evidence = "被点控件文字包含评论"
                confidence = 76
            }
            tappedText.contains("搜索") -> {
                role = if (after.hasResults) PointStore.ROLE_SEARCH_SUBMIT else PointStore.ROLE_SEARCH_BOX
                evidence = "被点控件文字包含搜索"
                confidence = 74
            }
            tappedText.contains("发送") || tappedText.contains("发布") -> {
                role = PointStore.ROLE_SEND
                evidence = "被点控件文字包含发送/发布"
                confidence = 74
            }
            else -> {
                role = PointStore.ROLE_CUSTOM
                evidence = "窗口签名发生变化，但角色证据不足，请手动选择"
                confidence = 40
            }
        }
        val sig = sigFor(role)
        return SyncCandidate(
            role = role,
            label = PointStore.roleDisplayName(role),
            x = sig?.x ?: 0.5f,
            y = sig?.y ?: 0.5f,
            nodeSignature = sig?.summary() ?: "同步识别：无节点签名",
            evidence = evidence,
            confidence = confidence
        )
    }

    private fun showSyncCandidatePanel(before: WindowSnapshot, after: WindowSnapshot, candidate: SyncCandidate) {
        removeIntervention()
        val wm = getSystemService(WindowManager::class.java) ?: return
        var selectedRole = candidate.role
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.argb(242, 15, 23, 42))
            setPadding(24, 18, 24, 18)
        }
        val title = TextView(this).apply {
            text = "同步识别结果：请确认命名"
            setTextColor(Color.WHITE)
            textSize = 17f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }
        val detail = TextView(this).apply {
            text = "候选角色：${PointStore.roleDisplayName(selectedRole)} · 置信度 ${candidate.confidence}%\n证据：${candidate.evidence}\n坐标：X ${(candidate.x * 100).toInt()}% · Y ${(candidate.y * 100).toInt()}%\n节点：${candidate.nodeSignature}\n期望转换：${PointStore.expectedTransitionFor(selectedRole)}"
            setTextColor(Color.rgb(203, 213, 225))
            textSize = 13f
        }
        val labelInput = EditText(this).apply {
            setText(candidate.label)
            hint = "给这个点位命名，例如：评论点"
            setTextColor(Color.WHITE)
            setHintTextColor(Color.GRAY)
        }
        fun refreshDetail() {
            detail.text = "候选角色：${PointStore.roleDisplayName(selectedRole)} · 置信度 ${candidate.confidence}%\n证据：${candidate.evidence}\n坐标：X ${(candidate.x * 100).toInt()}% · Y ${(candidate.y * 100).toInt()}%\n节点：${candidate.nodeSignature}\n期望转换：${PointStore.expectedTransitionFor(selectedRole)}"
        }
        panel.addView(title)
        panel.addView(detail)
        panel.addView(labelInput)
        PointStore.roles.chunked(3).forEach { chunk ->
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            chunk.forEach { role ->
                row.addView(Button(this).apply {
                    text = PointStore.roleDisplayName(role)
                    setOnClickListener {
                        selectedRole = role
                        if (labelInput.text?.toString().isNullOrBlank() || labelInput.text.toString() == candidate.label) {
                            labelInput.setText(PointStore.roleDisplayName(role))
                        }
                        refreshDetail()
                    }
                }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            }
            panel.addView(row)
        }
        val actionRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        actionRow.addView(Button(this).apply {
            text = "确认保存"
            setOnClickListener {
                val label = labelInput.text?.toString()?.trim().orEmpty().ifBlank { PointStore.roleDisplayName(selectedRole) }
                val point = PointStore.SemanticPoint(
                    platform = syncPlatform,
                    packageName = after.packageName.ifBlank { before.packageName },
                    role = selectedRole,
                    label = label,
                    x = candidate.x,
                    y = candidate.y,
                    nodeSignature = candidate.nodeSignature,
                    beforeSignature = snapshotSummary(before),
                    afterSignature = snapshotSummary(after),
                    expectedTransition = PointStore.expectedTransitionFor(selectedRole),
                    confidence = if (selectedRole == candidate.role) maxOf(candidate.confidence, 70) else 65,
                    updatedAt = System.currentTimeMillis()
                )
                val ok = PointStore.saveSemantic(this@AutomationService, point)
                TaskStore.appendLog(this@AutomationService, "同步识别已保存：平台=$syncPlatform 角色=${PointStore.roleDisplayName(selectedRole)} 标签=$label 保存=$ok 证据=${candidate.evidence}")
                Toast.makeText(this@AutomationService, if (ok) "语义点位已保存：$label" else "保存失败", Toast.LENGTH_SHORT).show()
                showMiniOverlay()
            }
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        actionRow.addView(Button(this).apply {
            text = "取消"
            setOnClickListener { showMiniOverlay() }
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        panel.addView(actionRow)
        val scroll = ScrollView(this).apply { addView(panel) }
        try {
            wm.addView(scroll, interventionParams(Gravity.BOTTOM, focusable = true))
            interventionRoot = scroll
            overlayMode = "syncCandidate"
            overlayReady = true
            overlayStatus = "同步识别候选已显示：确认角色和命名后才保存"
            TaskStore.appendLog(this, overlayStatus)
        } catch (e: Exception) {
            overlayReady = false
            overlayStatus = "同步识别候选添加失败：WindowManager.addView 失败：${e.javaClass.simpleName}: ${e.message}"
            TaskStore.appendLog(this, overlayStatus)
        }
    }

    fun cancelMemoryAndReplay() {
        memoryActive = false
        memoryReplayRunning = false
        memoryPendingMarker = null
        memoryMarkerLocked = false
        memoryCaptureFeedback = ""
        memoryLastCaptureKey = ""
        memoryLastCaptureAtMillis = 0L
        memoryWindowCaptureToken++
        removeMemoryMarkers()
    }

    private fun configuredMemoryText(context: String): String {
        return when (PointStore.normalizeMemoryContext(context)) {
            PointStore.CONTEXT_TOPIC_SEARCH -> TaskStore.loadResearchInputs(this).topic.ifBlank { TaskStore.loadSearchInputs(this).topic }
            PointStore.CONTEXT_VIDEO_PUBLISH -> TaskStore.loadVideoInputs(this).caption
            else -> TaskStore.loadCommentInputs(this).second
        }
    }

    private fun memoryProbe(context: String): String {
        val text = configuredMemoryText(context).trim().replace(Regex("\\s+"), " ")
        return if (PointStore.normalizeMemoryContext(context) == PointStore.CONTEXT_COMMENT) text.take(12) else text
    }

    private fun captureMemorySnapshot(): WindowSnapshot {
        val ctx = if (memoryReplayRunning) memoryReplayContext else memoryContext
        val topic = if (ctx == PointStore.CONTEXT_TOPIC_SEARCH) configuredMemoryText(ctx) else searchTopic
        return captureWindowSnapshot(topic, memoryProbe(ctx))
    }

    private fun platformFromForegroundOrSelected(selected: String): String {
        val pkg = rootInActiveWindow?.packageName?.toString() ?: ""
        val byPackage = PlatformRegistry.platforms.firstOrNull { it.packageName == pkg }?.label
        return PlatformRegistry.canonicalLabel(byPackage ?: selected.ifBlank { platformForIntervention() })
    }

    private fun startMemoryInternal(platform: String, context: String) {
        val info = platformInfoOrFail(platform) ?: return
        memoryPlatform = info.label
        memoryPanelPlatform = info.label
        memoryContext = PointStore.normalizeMemoryContext(context)
        memoryPanelContext = memoryContext
        memoryPanelMessage = ""
        memoryActive = true
        memoryPendingMarker = null
        memoryMarkerLocked = false
        memoryCaptureFeedback = ""
        memoryLastCaptureKey = ""
        memoryLastCaptureAtMillis = 0L
        memoryWindowCaptureToken++
        memorySuccessUnlocked = false
        memorySuccessGateText = "成功门控：未解锁；只有发送成功/结果验证/发布成功后解锁下一链接或下一动作。"
        memoryLastSnapshot = captureMemorySnapshot()
        val foreground = memoryLastSnapshot?.packageName ?: ""
        if (foreground.isNotBlank() && foreground != packageName && foreground !in browserPackages && foreground != info.packageName) {
            memoryActive = false
            memoryPanelMessage = searchFailureMessage(
                category = "MEMORY_WRONG_FOREGROUND",
                step = "开始记忆",
                platform = info.label,
                expectedPackage = info.packageName,
                actualPackage = foreground,
                cause = "当前前台不是所选平台，不能把其他 App 的点击记到 ${info.label}。",
                nextStep = "请切到 ${info.label} 目标页面后，再从悬浮“记忆”开始。"
            )
            lastStatus = memoryPanelMessage
            TaskStore.appendLog(this, memoryPanelMessage)
            showMemoryPanel(info.label, memoryContext)
            return
        }
        memoryBaselineOutside = memoryLastSnapshot?.outsideProbeCount ?: 0
        memoryBaselinePublishSuccess = publishSuccessCount(memoryLastSnapshot?.allText ?: "")
        lastStatus = "记忆已开始：${PointStore.contextDisplayName(memoryContext)} · ${info.label}（${info.packageName}）。在目标 App 里点位置会显示记忆标点，真实触发验证后命名，命名后继续下一个标点。"
        TaskStore.appendLog(this, lastStatus)
        showMemoryBar()
    }

    private fun stopMemoryInternal(showPanel: Boolean = true) {
        memoryActive = false
        memoryPendingMarker = null
        memoryMarkerLocked = false
        memoryWindowCaptureToken++
        val count = PointStore.memoryCount(this, memoryPlatform, memoryContext)
        lastStatus = "记忆已停止：${PointStore.contextDisplayName(memoryContext)} · $memoryPlatform 已保存 $count 个记忆标点。"
        TaskStore.appendLog(this, lastStatus)
        if (showPanel) showMemoryPanel(memoryPlatform, memoryContext) else showMiniOverlay()
    }

    private fun showMemoryCaptureFeedback(message: String, toast: Boolean = true) {
        memoryCaptureFeedback = message
        lastStatus = message
        TaskStore.appendLog(this, message)
        if (toast) Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        if (memoryActive && !memoryMarkerLocked && calibrationRoot == null && (interventionRoot == null || overlayMode == "memory")) showMemoryBar()
    }

    private fun memoryCaptureKey(tapped: NodeSignature): String {
        return listOf(
            memoryPlatform,
            memoryContext,
            tapped.viewId,
            tapped.text,
            tapped.description,
            tapped.boundsText,
            String.format("%.2f", tapped.x),
            String.format("%.2f", tapped.y)
        ).joinToString("|")
    }

    private fun memoryNodeUsable(tapped: NodeSignature): Boolean {
        return tapped.boundsText != "0,0,0,0" && tapped.x in 0f..1f && tapped.y in 0f..1f && !(tapped.x == 0f && tapped.y == 0f)
    }

    private fun memorySavedDuplicate(tapped: NodeSignature): PointStore.MemoryStep? {
        return PointStore.loadMemorySteps(this, memoryPlatform, memoryContext).firstOrNull { step ->
            step.confirmed && step.triggerResult == "TRIGGERED" &&
                (step.nodeSignature == tapped.summary() ||
                    (kotlin.math.abs(step.x - tapped.x) < 0.03f && kotlin.math.abs(step.y - tapped.y) < 0.03f && step.nodeSignature.contains("bounds=${tapped.boundsText}")))
        }
    }

    private fun memorySavedDuplicateForStep(step: PointStore.MemoryStep): PointStore.MemoryStep? {
        return PointStore.loadMemorySteps(this, step.platform, step.context).firstOrNull { saved ->
            saved.confirmed && saved.triggerResult == "TRIGGERED" && saved.role == step.role &&
                (saved.nodeSignature == step.nodeSignature ||
                    (kotlin.math.abs(saved.x - step.x) < 0.03f && kotlin.math.abs(saved.y - step.y) < 0.03f))
        }
    }

    private fun memoryMeaningfulChange(before: WindowSnapshot, after: WindowSnapshot): Boolean {
        return before.packageName != after.packageName ||
            before.activityName != after.activityName ||
            before.hasCommentInput != after.hasCommentInput ||
            before.hasCommentPanel != after.hasCommentPanel ||
            before.hasSearchEditable != after.hasSearchEditable ||
            before.searchFocused != after.searchFocused ||
            before.hasResults != after.hasResults ||
            before.hasSend != after.hasSend ||
            before.editableText != after.editableText ||
            before.outsideProbeCount != after.outsideProbeCount ||
            focusedEditable(before) != focusedEditable(after) ||
            publishSuccessCount(before.allText) != publishSuccessCount(after.allText)
    }

    private fun inferMemoryTappedNode(before: WindowSnapshot, after: WindowSnapshot): NodeSignature? {
        val configured = configuredMemoryText(memoryContext)
        val role = when {
            sendSuccessVerified(before.outsideProbeCount, after, configured) -> PointStore.ROLE_SEND
            publishSuccessCount(after.allText) > publishSuccessCount(before.allText) -> PointStore.ROLE_PUBLISH_SUBMIT
            after.hasResults && !before.hasResults -> PointStore.ROLE_SEARCH_SUBMIT
            configured.isNotBlank() && (inputMatchesComment(after.editableText, configured) || after.editableText.contains(configured)) &&
                !(inputMatchesComment(before.editableText, configured) || before.editableText.contains(configured)) -> when (PointStore.normalizeMemoryContext(memoryContext)) {
                    PointStore.CONTEXT_TOPIC_SEARCH -> PointStore.ROLE_SEARCH_BOX
                    PointStore.CONTEXT_VIDEO_PUBLISH -> PointStore.ROLE_CAPTION_INPUT
                    else -> PointStore.ROLE_COMMENT_TEXT
                }
            after.hasCommentInput && !before.hasCommentInput -> PointStore.ROLE_COMMENT_ENTRY
            focusedEditable(after) && !focusedEditable(before) -> when (PointStore.normalizeMemoryContext(memoryContext)) {
                PointStore.CONTEXT_TOPIC_SEARCH -> PointStore.ROLE_SEARCH_BOX
                PointStore.CONTEXT_VIDEO_PUBLISH -> PointStore.ROLE_CAPTION_INPUT
                else -> PointStore.ROLE_COMMENT_INPUT
            }
            after.hasSearchEditable && (!before.hasSearchEditable || after.searchFocused) -> PointStore.ROLE_SEARCH_BOX
            publishPageVisible(after.allText) && !publishPageVisible(before.allText) -> PointStore.ROLE_PUBLISH_ENTRY
            else -> PointStore.ROLE_VIDEO_RESULT
        }
        val beforeSummaries = before.signatures.map { it.summary() }.toSet()
        return memorySignatureFor(role, before, after, null)
            ?: after.signatures.firstOrNull { (it.focused || it.editable) && memoryNodeUsable(it) }
            ?: after.signatures.firstOrNull { it.clickable && it.summary() !in beforeSummaries && memoryNodeUsable(it) }
            ?: before.signatures.firstOrNull { it.clickable && memoryNodeUsable(it) }
    }

    private fun handleMemoryClickWithoutSource() {
        val before = memoryLastSnapshot ?: captureMemorySnapshot()
        val after = captureMemorySnapshot()
        val node = inferMemoryTappedNode(before, after)
        if (node != null && memoryNodeUsable(node)) {
            beginMemoryMarker(node, "点击(控件未暴露)", before)
        } else {
            memoryLastSnapshot = after
            val expectedPkg = PlatformRegistry.packageFor(memoryPlatform)
            showMemoryCaptureFeedback("已收到点击，但平台未暴露被点控件，未生成标点；期望包名=$expectedPkg，实际包名=${after.packageName.ifBlank { "拿不到窗口" }}。请点带按钮/输入框的位置，或重新点一次。")
        }
    }

    private fun scheduleMemoryWindowCapture(before: WindowSnapshot) {
        val token = ++memoryWindowCaptureToken
        handler.postDelayed({
            if (!memoryActive || memoryMarkerLocked || token != memoryWindowCaptureToken) return@postDelayed
            val after = captureMemorySnapshot()
            if (!memoryMeaningfulChange(before, after)) {
                memoryLastSnapshot = after
                return@postDelayed
            }
            val node = inferMemoryTappedNode(before, after)
            if (node != null && memoryNodeUsable(node)) {
                beginMemoryMarker(node, "窗口变化", before)
            } else {
                memoryLastSnapshot = after
                showMemoryCaptureFeedback("页面已变化，但平台未暴露被点控件，未生成标点；请点带按钮/输入框的位置，或重新点一次。")
            }
        }, 350L)
    }

    private fun handleMemoryEvent(event: AccessibilityEvent) {
        val eventPackage = event.packageName?.toString() ?: ""
        if (eventPackage == packageName) return
        if (memoryMarkerLocked) {
            if (event.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED) {
                val number = memoryPendingMarker?.markerNumber ?: 0
                TaskStore.appendLog(this, "记忆标点 #$number 未命名，捕获已锁定；命名后继续下一个标点，或丢弃当前标点。")
            }
            return
        }
        when (event.eventType) {
            AccessibilityEvent.TYPE_VIEW_CLICKED -> {
                val source = event.source
                if (source == null) {
                    handleMemoryClickWithoutSource()
                    return
                }
                val tapped = nodeSignature(source)
                if (!memoryNodeUsable(tapped)) {
                    handleMemoryClickWithoutSource()
                    return
                }
                beginMemoryMarker(tapped, "点击")
            }
            AccessibilityEvent.TYPE_VIEW_FOCUSED -> {
                val source = event.source ?: return
                if (source.isEditable) beginMemoryMarker(nodeSignature(source), "聚焦")
            }
            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> {
                val source = event.source ?: return
                if (!source.isEditable) return
                val after = captureMemorySnapshot()
                val configured = configuredMemoryText(memoryContext)
                val matches = if (configured.isNotBlank()) {
                    inputMatchesComment(after.editableText, configured) || after.editableText.contains(configured)
                } else {
                    after.editableText.isNotBlank() && after.editableText != (memoryLastSnapshot?.editableText ?: "")
                }
                if (matches) beginMemoryMarker(nodeSignature(source), "输入")
            }
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> {
                val before = memoryLastSnapshot
                val after = captureMemorySnapshot()
                if (before == null) {
                    memoryLastSnapshot = after
                    if (interventionRoot == null && calibrationRoot == null) showMemoryBar()
                    return
                }
                if (!memoryMeaningfulChange(before, after)) {
                    memoryLastSnapshot = after
                    if (interventionRoot == null && calibrationRoot == null) showMemoryBar()
                    return
                }
                scheduleMemoryWindowCapture(before)
                if (interventionRoot == null && calibrationRoot == null) showMemoryBar()
            }
        }
    }

    private fun beginMemoryMarker(tapped: NodeSignature, source: String, beforeOverride: WindowSnapshot? = null) {
        if (!memoryActive || memoryMarkerLocked) return
        val before = beforeOverride ?: memoryLastSnapshot ?: captureMemorySnapshot()
        val expectedPkg = PlatformRegistry.packageFor(memoryPlatform)
        if (before.packageName.isBlank() || before.packageName == packageName || before.packageName in browserPackages || before.packageName != expectedPkg) {
            val current = captureMemorySnapshot()
            if (current.packageName == expectedPkg) {
                memoryLastSnapshot = current
                showMemoryCaptureFeedback("已刷新到 $memoryPlatform 窗口，请再点一次目标位置生成记忆标点。")
            } else {
                showMemoryCaptureFeedback("记忆标点未生成：当前不在目标 App 窗口（期望包名=$expectedPkg，实际包名=${current.packageName.ifBlank { before.packageName.ifBlank { "拿不到窗口" } }}）；请切到 $memoryPlatform 后再点。")
            }
            return
        }
        val now = System.currentTimeMillis()
        val captureKey = memoryCaptureKey(tapped)
        if (captureKey == memoryLastCaptureKey && now - memoryLastCaptureAtMillis < 2500L) {
            showMemoryCaptureFeedback("重复点击事件已忽略：同一位置刚识别过，未重复生成标点。")
            return
        }
        val duplicate = memorySavedDuplicate(tapped)
        if (duplicate != null) {
            memoryLastCaptureKey = captureKey
            memoryLastCaptureAtMillis = now
            memoryLastSnapshot = captureMemorySnapshot()
            showMemoryCaptureFeedback("该位置已识别为记忆标点 #${duplicate.markerNumber}（${PointStore.roleDisplayName(duplicate.role)}），已跳过重复识别。")
            return
        }
        memoryLastCaptureKey = captureKey
        memoryLastCaptureAtMillis = now
        val number = PointStore.nextMemoryMarkerNumber(this, memoryPlatform, memoryContext)
        memoryPendingMarker = PendingMemoryMarker(
            markerNumber = number,
            platform = memoryPlatform,
            packageName = before.packageName,
            context = memoryContext,
            x = tapped.x,
            y = tapped.y,
            tappedNode = tapped,
            before = before
        )
        memoryMarkerLocked = true
        showMemoryMarkers()
        memoryCaptureFeedback = "记忆标点 #$number 已截取：来源=$source 坐标 X ${(tapped.x * 100).toInt()}% · Y ${(tapped.y * 100).toInt()}% 节点=${tapped.summary()}；等待真实触发验证，命名后继续下一个标点。"
        lastStatus = memoryCaptureFeedback
        Toast.makeText(this, "记忆标点 #$number 已截取，等待真实触发验证", Toast.LENGTH_SHORT).show()
        TaskStore.appendLog(this, memoryCaptureFeedback)
        val token = ++memoryPendingToken
        handler.postDelayed({ waitForPendingTrigger(token) }, 300L)
    }

    private fun waitForPendingTrigger(token: Int) {
        val pending = memoryPendingMarker ?: return
        if (token != memoryPendingToken || !memoryActive) return
        waitUntilStable(timeoutMs = 6000L, condition = {
            val current = memoryPendingMarker ?: return@waitUntilStable false
            if (token != memoryPendingToken || !memoryActive) return@waitUntilStable false
            val after = captureMemorySnapshot()
            val inferred = inferMemoryStep(current.before, after, current.tappedNode, current.markerNumber)
            memoryTriggerVerification(current.before, after, inferred).first
        }, onDone = { verifyPendingMemoryMarker(token, true) })
    }

    private fun verifyPendingMemoryMarker(token: Int, recheck: Boolean = false) {
        val pending = memoryPendingMarker ?: return
        if (token != memoryPendingToken || !memoryActive) return
        val after = captureMemorySnapshot()
        pending.after = after
        val inferred = inferMemoryStep(pending.before, after, pending.tappedNode, pending.markerNumber)
        val verification = memoryTriggerVerification(pending.before, after, inferred)
        if (!verification.first && !recheck &&
            (inferred.role == PointStore.ROLE_SEND || inferred.role == PointStore.ROLE_PUBLISH_SUBMIT) &&
            verification.second.contains("未出现期望转换")
        ) {
            val waitingStep = inferred.copy(
                triggerResult = "PENDING",
                triggerReason = "发送/发布成功等待复检：${verification.second}",
                confidence = minOf(inferred.confidence, 40),
                confirmed = false,
                updatedAt = System.currentTimeMillis()
            )
            pending.inferredStep = waitingStep
            pending.triggerResult = waitingStep.triggerResult
            pending.triggerReason = waitingStep.triggerReason
            memoryLastSnapshot = after
            showMemoryMarkers()
            TaskStore.appendLog(this, "记忆标点 #${pending.markerNumber} 发送/发布成功未在首次检测出现，1.5秒后自动复检；复检前不判未触发。")
            handler.postDelayed({ verifyPendingMemoryMarker(token, true) }, 1500L)
            return
        }
        val step = inferred.copy(
            triggerResult = if (verification.first) "TRIGGERED" else "NO_TRIGGER",
            triggerReason = verification.second,
            confidence = if (verification.first) inferred.confidence else minOf(inferred.confidence, 40),
            confirmed = false,
            updatedAt = System.currentTimeMillis()
        )
        pending.inferredStep = step
        pending.triggerResult = step.triggerResult
        pending.triggerReason = step.triggerReason
        memoryLastSnapshot = after
        if (verification.first) {
            val duplicate = memorySavedDuplicateForStep(step)
            if (duplicate != null) {
                memoryPendingMarker = null
                memoryMarkerLocked = false
                memoryCaptureFeedback = "该位置已识别为记忆标点 #${duplicate.markerNumber}（${PointStore.roleDisplayName(duplicate.role)}），已跳过重复识别。"
                lastStatus = memoryCaptureFeedback
                Toast.makeText(this, memoryCaptureFeedback, Toast.LENGTH_LONG).show()
                TaskStore.appendLog(this, memoryCaptureFeedback)
                showMemoryMarkers()
                showMemoryBar()
                return
            }
        }
        showMemoryMarkers()
        if (verification.first) {
            memoryCaptureFeedback = "记忆标点 #${pending.markerNumber} 已截取并真实触发：${PointStore.roleDisplayName(step.role)}；${verification.second}。请命名/确认角色，命名后继续下一个标点。"
            Toast.makeText(this, "标点 #${pending.markerNumber} 已截取：${PointStore.roleDisplayName(step.role)}，请命名", Toast.LENGTH_LONG).show()
            TaskStore.appendLog(this, memoryCaptureFeedback)
        } else {
            memoryCaptureFeedback = "记忆标点 #${pending.markerNumber} 已截取但未触发：${verification.second}；未推进记忆序列，请丢弃标点或重新操作。"
            Toast.makeText(this, "标点 #${pending.markerNumber} 未触发，请看命名窗原因", Toast.LENGTH_LONG).show()
            TaskStore.appendLog(this, memoryCaptureFeedback)
        }
        lastStatus = memoryCaptureFeedback
        showMemoryMarkerNamingPanel(pending)
    }

    private fun memoryTriggerVerification(before: WindowSnapshot, after: WindowSnapshot, step: PointStore.MemoryStep): Pair<Boolean, String> {
        val signatureChanged = after.signature != before.signature
        val stateChanged = before.packageName != after.packageName ||
            before.hasCommentInput != after.hasCommentInput ||
            before.hasCommentPanel != after.hasCommentPanel ||
            before.hasSearchEditable != after.hasSearchEditable ||
            before.searchFocused != after.searchFocused ||
            before.hasResults != after.hasResults ||
            before.hasSend != after.hasSend ||
            before.editableText != after.editableText ||
            before.outsideProbeCount != after.outsideProbeCount ||
            focusedEditable(before) != focusedEditable(after) ||
            publishSuccessCount(before.allText) != publishSuccessCount(after.allText)
        if (!signatureChanged && !stateChanged) {
            return false to "未触发：点击前后窗口签名和关键状态无变化"
        }
        val transitionOk = verifyMemoryTransition(step, before, after, configuredMemoryText(step.context))
        if (step.role != PointStore.ROLE_CUSTOM && !transitionOk) {
            return false to "未触发：窗口有变化，但未出现期望转换：${step.expectedTransition}"
        }
        return true to "真实触发已验证：窗口签名/关键状态发生变化，期望转换=${step.expectedTransition}"
    }

    private fun verifyMemoryTransition(step: PointStore.MemoryStep, before: WindowSnapshot, after: WindowSnapshot, configuredText: String): Boolean {
        val probe = configuredText.trim().replace(Regex("\\s+"), " ").take(12)
        return when (step.actionType) {
            PointStore.ACTION_INPUT_TEXT -> if (configuredText.isBlank()) after.editableText.isNotBlank() && after.editableText != before.editableText else inputMatchesComment(after.editableText, configuredText)
            PointStore.ACTION_INPUT_TOPIC -> if (configuredText.isBlank()) after.editableText.isNotBlank() && after.editableText != before.editableText else after.editableText.contains(configuredText)
            PointStore.ACTION_INPUT_CAPTION -> if (configuredText.isBlank()) after.editableText.isNotBlank() && after.editableText != before.editableText else inputMatchesComment(after.editableText, configuredText)
            PointStore.ACTION_VERIFY_RESULTS -> after.hasResults || (configuredText.isNotBlank() && after.allText.contains(configuredText) && !after.hasSearchEditable && after.signature != before.signature)
            PointStore.ACTION_VERIFY_SEND_SUCCESS -> sendSuccessVerified(before.outsideProbeCount, after, configuredText)
            PointStore.ACTION_VERIFY_PUBLISH_SUCCESS -> publishSuccessCount(after.allText) > publishSuccessCount(before.allText)
            PointStore.ACTION_RECORD_LINK -> after.packageName == before.packageName && after.signature.isNotBlank()
            else -> when (PointStore.kindToRole(step.role)) {
                PointStore.ROLE_COMMENT_ENTRY -> after.hasCommentInput || (after.hasCommentPanel && !before.hasCommentPanel) || focusedEditable(after)
                PointStore.ROLE_COMMENT_INPUT, PointStore.ROLE_CAPTION_INPUT -> after.hasCommentInput && (focusedEditable(after) || after.signature != before.signature)
                PointStore.ROLE_COMMENT_TEXT -> if (configuredText.isBlank()) after.editableText.isNotBlank() else inputMatchesComment(after.editableText, configuredText)
                PointStore.ROLE_SEND -> sendSuccessVerified(before.outsideProbeCount, after, configuredText)
                PointStore.ROLE_SEARCH_BOX -> after.hasSearchEditable && (after.searchFocused || !before.hasSearchEditable || after.signature != before.signature)
                PointStore.ROLE_SEARCH_SUBMIT -> after.hasResults || (configuredText.isNotBlank() && after.allText.contains(configuredText) && !after.hasSearchEditable && after.signature != before.signature)
                PointStore.ROLE_VIDEO_RESULT -> after.signature != before.signature && after.packageName == before.packageName
                PointStore.ROLE_PUBLISH_ENTRY -> publishPageVisible(after.allText) && after.signature != before.signature
                PointStore.ROLE_MEDIA_SELECT -> after.signature != before.signature && listOf("相册", "选择", "上传", "媒体", "照片", "视频").any { after.allText.contains(it) }
                PointStore.ROLE_PUBLISH_NEXT -> after.signature != before.signature && publishPageVisible(after.allText)
                PointStore.ROLE_PUBLISH_SUBMIT -> publishSuccessCount(after.allText) > publishSuccessCount(before.allText)
                else -> after.signature != before.signature || probe.isNotBlank() && after.allText.contains(probe)
            }
        }
    }

    private fun sendSuccessVerified(baselineOutside: Int, after: WindowSnapshot, commentText: String): Boolean {
        val probe = commentText.trim().replace(Regex("\\s+"), " ").take(12)
        if (probe.isBlank()) return false
        val inputContains = after.editableText.contains(probe) || inputMatchesComment(after.editableText, commentText)
        val explicitSuccess = listOf("发送成功", "评论成功", "已发送").any { after.allText.contains(it) }
        return !inputContains && (after.outsideProbeCount > baselineOutside || explicitSuccess)
    }

    private fun memoryVerificationActionType(role: String, fallbackActionType: String): String {
        return when (PointStore.kindToRole(role)) {
            PointStore.ROLE_SEND -> PointStore.ACTION_VERIFY_SEND_SUCCESS
            PointStore.ROLE_PUBLISH_SUBMIT -> PointStore.ACTION_VERIFY_PUBLISH_SUCCESS
            PointStore.ROLE_COMMENT_TEXT -> PointStore.ACTION_INPUT_TEXT
            PointStore.ROLE_SEARCH_SUBMIT -> PointStore.ACTION_VERIFY_RESULTS
            PointStore.ROLE_VIDEO_RESULT -> PointStore.ACTION_OPEN_VIDEO
            PointStore.ROLE_CAPTION_INPUT -> if (fallbackActionType == PointStore.ACTION_INPUT_CAPTION) fallbackActionType else PointStore.ACTION_TAP
            PointStore.ROLE_SEARCH_BOX -> if (fallbackActionType == PointStore.ACTION_INPUT_TOPIC) fallbackActionType else PointStore.ACTION_TAP
            else -> PointStore.ACTION_TAP
        }
    }

    private fun memorySavedActionType(step: PointStore.MemoryStep, role: String, after: WindowSnapshot?): String {
        val configured = configuredMemoryText(step.context)
        return when (PointStore.kindToRole(role)) {
            PointStore.ROLE_SEND, PointStore.ROLE_PUBLISH_SUBMIT, PointStore.ROLE_SEARCH_SUBMIT -> PointStore.ACTION_TAP
            PointStore.ROLE_COMMENT_TEXT -> PointStore.ACTION_INPUT_TEXT
            PointStore.ROLE_SEARCH_BOX -> if (step.actionType == PointStore.ACTION_INPUT_TOPIC || (after != null && configured.isNotBlank() && after.editableText.contains(configured))) PointStore.ACTION_INPUT_TOPIC else PointStore.ACTION_FOCUS_INPUT
            PointStore.ROLE_COMMENT_INPUT -> PointStore.ACTION_FOCUS_INPUT
            PointStore.ROLE_CAPTION_INPUT -> if (step.actionType == PointStore.ACTION_INPUT_CAPTION || (after != null && configured.isNotBlank() && inputMatchesComment(after.editableText, configured))) PointStore.ACTION_INPUT_CAPTION else PointStore.ACTION_FOCUS_INPUT
            PointStore.ROLE_VIDEO_RESULT -> PointStore.ACTION_OPEN_VIDEO
            PointStore.ROLE_CUSTOM -> if (step.actionType == PointStore.ACTION_RECORD_LINK) PointStore.ACTION_RECORD_LINK else PointStore.ACTION_TAP
            else -> PointStore.ACTION_TAP
        }
    }

    private fun memoryRoleVerificationStep(step: PointStore.MemoryStep, role: String): PointStore.MemoryStep {
        val normalizedRole = PointStore.kindToRole(role)
        val actionType = memoryVerificationActionType(normalizedRole, step.actionType)
        return step.copy(
            role = normalizedRole,
            actionType = actionType,
            expectedTransition = PointStore.expectedTransitionForMemory(actionType, normalizedRole)
        )
    }

    private fun memoryRoleVerificationFailureText(role: String): String {
        return when (PointStore.kindToRole(role)) {
            PointStore.ROLE_SEND -> "发送成功未验证，不能保存为发送标点"
            PointStore.ROLE_PUBLISH_SUBMIT -> "发布成功未验证，不能保存为发布标点"
            else -> "命名复验未通过，不能按所选角色保存"
        }
    }

    private fun summaryBool(summary: String, key: String): Boolean {
        return Regex("$key=(true|false)").find(summary)?.groupValues?.getOrNull(1) == "true"
    }

    private fun summaryInt(summary: String, key: String): Int {
        return Regex("$key=(-?\\d+)").find(summary)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
    }

    private fun summaryPkg(summary: String): String {
        return Regex("pkg=([^\\s]+)").find(summary)?.groupValues?.getOrNull(1).orEmpty()
    }

    private fun savedMemoryEvidenceSatisfiesRole(step: PointStore.MemoryStep, role: String): Pair<Boolean, String> {
        val normalizedRole = PointStore.kindToRole(role)
        val before = step.beforeSignature
        val after = step.afterSignature
        val signatureChanged = before != after
        val stateChanged = listOf("input", "panel", "search", "focused", "results", "send").any { summaryBool(before, it) != summaryBool(after, it) } ||
            summaryInt(before, "editableLen") != summaryInt(after, "editableLen") ||
            summaryInt(before, "outside") != summaryInt(after, "outside")
        val configured = configuredMemoryText(step.context).trim()
        val probe = configured.replace(Regex("\\s+"), " ").take(12)
        val expected = PointStore.expectedTransitionForMemory(memoryVerificationActionType(normalizedRole, step.actionType), normalizedRole)
        val ok = when (normalizedRole) {
            PointStore.ROLE_SEND -> {
                val outsideIncreased = summaryInt(after, "outside") > summaryInt(before, "outside")
                val inputCleared = summaryInt(after, "editableLen") == 0
                val explicit = listOf("发送成功", "评论成功", "已发送").any { after.contains(it) } || step.trigger.contains("发送成功已识别")
                inputCleared && (outsideIncreased || explicit)
            }
            PointStore.ROLE_PUBLISH_SUBMIT -> {
                listOf("发布成功", "投稿成功", "已发布", "作品已发布").any { after.contains(it) && !before.contains(it) } || step.trigger.contains("发布成功状态新出现")
            }
            PointStore.ROLE_COMMENT_ENTRY -> summaryBool(after, "input") || (summaryBool(after, "panel") && !summaryBool(before, "panel"))
            PointStore.ROLE_COMMENT_INPUT, PointStore.ROLE_CAPTION_INPUT -> (summaryBool(after, "input") && signatureChanged) || step.trigger.contains("获得焦点") || step.trigger.contains("键盘打开")
            PointStore.ROLE_COMMENT_TEXT -> (probe.isNotBlank() && after.contains(probe) && summaryInt(after, "editableLen") > 0) || step.trigger.contains("评论输入框文字等于配置评论")
            PointStore.ROLE_SEARCH_BOX -> summaryBool(after, "search") && (summaryBool(after, "focused") || !summaryBool(before, "search") || signatureChanged)
            PointStore.ROLE_SEARCH_SUBMIT -> summaryBool(after, "results") || (configured.isNotBlank() && after.contains(configured) && !summaryBool(after, "search") && signatureChanged) || step.trigger.contains("结果页")
            PointStore.ROLE_VIDEO_RESULT -> signatureChanged && summaryPkg(before) == summaryPkg(after)
            PointStore.ROLE_PUBLISH_ENTRY -> signatureChanged && (listOf("发布", "上传", "投稿").any { after.contains(it) } || step.trigger.contains("发布/上传页面出现"))
            PointStore.ROLE_MEDIA_SELECT -> signatureChanged && (listOf("相册", "选择", "上传", "媒体", "照片", "视频").any { after.contains(it) } || step.trigger.contains("媒体选择"))
            PointStore.ROLE_PUBLISH_NEXT -> signatureChanged && (after.contains("下一步") || after.contains("发布") || step.trigger.contains("下一步"))
            else -> signatureChanged || stateChanged
        }
        return if (ok) {
            true to "命名复验已通过：保存证据满足期望转换：$expected"
        } else {
            false to "${memoryRoleVerificationFailureText(normalizedRole)}；期望转换：$expected；before=$before；after=$after"
        }
    }

    private fun memorySignatureFor(role: String, before: WindowSnapshot, after: WindowSnapshot, tapped: NodeSignature?): NodeSignature? {
        if (tapped != null) return tapped
        val all = before.signatures + after.signatures
        return when (role) {
            PointStore.ROLE_COMMENT_ENTRY -> all.firstOrNull { it.text.contains("评论") || it.description.contains("评论") }
            PointStore.ROLE_COMMENT_INPUT, PointStore.ROLE_COMMENT_TEXT, PointStore.ROLE_CAPTION_INPUT -> after.signatures.firstOrNull { it.editable } ?: before.signatures.firstOrNull { it.editable }
            PointStore.ROLE_SEND -> before.signatures.firstOrNull { it.text.contains("发送") || it.description.contains("发送") || it.text.contains("发布") }
            PointStore.ROLE_SEARCH_BOX -> after.signatures.firstOrNull { it.editable && (it.text.contains("搜索") || it.description.contains("搜索") || it.focused) } ?: before.signatures.firstOrNull { it.text.contains("搜索") || it.description.contains("搜索") }
            PointStore.ROLE_SEARCH_SUBMIT -> before.signatures.firstOrNull { it.text.contains("搜索") || it.description.contains("搜索") }
            PointStore.ROLE_VIDEO_RESULT -> before.signatures.firstOrNull { it.clickable && it.text.length >= 4 }
            PointStore.ROLE_PUBLISH_ENTRY -> all.firstOrNull { it.text.contains("发布") || it.text.contains("投稿") || it.text.contains("上传") }
            PointStore.ROLE_MEDIA_SELECT -> all.firstOrNull { it.text.contains("相册") || it.text.contains("选择") || it.text.contains("上传") || it.text.contains("视频") }
            PointStore.ROLE_PUBLISH_NEXT -> before.signatures.firstOrNull { it.text.contains("下一步") || it.description.contains("下一步") }
            PointStore.ROLE_PUBLISH_SUBMIT -> before.signatures.firstOrNull { it.text.contains("发布") || it.text.contains("投稿") || it.text.contains("Post") }
            else -> before.signatures.firstOrNull { it.clickable } ?: after.signatures.firstOrNull { it.clickable }
        }
    }

    private fun inferMemoryStep(before: WindowSnapshot, after: WindowSnapshot, tapped: NodeSignature?, markerNumber: Int): PointStore.MemoryStep {
        val ctx = memoryContext
        val configured = configuredMemoryText(ctx)
        val tappedText = listOf(tapped?.text ?: "", tapped?.description ?: "").joinToString(" ")
        var role = PointStore.ROLE_CUSTOM
        var actionType = PointStore.ACTION_TAP
        var trigger = "窗口签名发生变化，但角色证据不足，请手动选择"
        var confidence = 40
        when (ctx) {
            PointStore.CONTEXT_TOPIC_SEARCH -> {
                when {
                    after.hasResults && !before.hasResults -> {
                        role = PointStore.ROLE_SEARCH_SUBMIT
                        trigger = "点击后结果页/结果卡片已验证"
                        confidence = 90
                    }
                    configured.isNotBlank() && after.editableText.contains(configured) && !before.editableText.contains(configured) -> {
                        role = PointStore.ROLE_SEARCH_BOX
                        actionType = PointStore.ACTION_INPUT_TOPIC
                        trigger = "搜索输入框文字等于配置话题，键盘已打开"
                        confidence = 92
                    }
                    after.hasSearchEditable && (!before.hasSearchEditable || after.searchFocused) -> {
                        role = PointStore.ROLE_SEARCH_BOX
                        actionType = if (tapped?.editable == true) PointStore.ACTION_FOCUS_INPUT else PointStore.ACTION_TAP
                        trigger = "点击后搜索输入框出现或获得焦点，键盘打开"
                        confidence = 88
                    }
                    before.hasResults && after.signature != before.signature && after.packageName == before.packageName -> {
                        role = PointStore.ROLE_VIDEO_RESULT
                        actionType = PointStore.ACTION_OPEN_VIDEO
                        trigger = "点击后打开结果视频/图文"
                        confidence = 76
                    }
                    tappedText.contains("搜索") || tappedText.contains("Search", ignoreCase = true) -> {
                        role = if (after.hasResults) PointStore.ROLE_SEARCH_SUBMIT else PointStore.ROLE_SEARCH_BOX
                        trigger = "被点控件文字包含搜索"
                        confidence = 74
                    }
                }
            }
            PointStore.CONTEXT_VIDEO_PUBLISH -> {
                when {
                    publishSuccessCount(after.allText) > publishSuccessCount(before.allText) -> {
                        role = PointStore.ROLE_PUBLISH_SUBMIT
                        trigger = "点击后发布成功状态新出现"
                        confidence = 95
                    }
                    configured.isNotBlank() && inputMatchesComment(after.editableText, configured) && !inputMatchesComment(before.editableText, configured) -> {
                        role = PointStore.ROLE_CAPTION_INPUT
                        actionType = PointStore.ACTION_INPUT_CAPTION
                        trigger = "文案/标题输入框文字等于配置文案，键盘已打开"
                        confidence = 92
                    }
                    focusedEditable(after) && !focusedEditable(before) -> {
                        role = PointStore.ROLE_CAPTION_INPUT
                        actionType = PointStore.ACTION_FOCUS_INPUT
                        trigger = "点击后文案/标题输入框获得焦点，键盘打开"
                        confidence = 84
                    }
                    publishPageVisible(after.allText) && !publishPageVisible(before.allText) -> {
                        role = PointStore.ROLE_PUBLISH_ENTRY
                        trigger = "点击后发布/上传页面出现"
                        confidence = 86
                    }
                    tappedText.contains("下一步") || tappedText.contains("Next", ignoreCase = true) -> {
                        role = PointStore.ROLE_PUBLISH_NEXT
                        trigger = "被点控件文字包含下一步"
                        confidence = 80
                    }
                    listOf("相册", "选择", "上传", "媒体", "照片", "视频").any { tappedText.contains(it) } -> {
                        role = PointStore.ROLE_MEDIA_SELECT
                        trigger = "被点控件文字包含媒体选择/上传"
                        confidence = 76
                    }
                    tappedText.contains("发布") || tappedText.contains("投稿") || tappedText.contains("Post", ignoreCase = true) -> {
                        role = PointStore.ROLE_PUBLISH_SUBMIT
                        trigger = "被点控件文字包含发布/投稿"
                        confidence = 74
                    }
                }
            }
            else -> {
                when {
                    sendSuccessVerified(before.outsideProbeCount, after, configured) -> {
                        role = PointStore.ROLE_SEND
                        trigger = "发送成功已识别：输入框外同文案评论数量增加"
                        confidence = 95
                    }
                    configured.isNotBlank() && inputMatchesComment(after.editableText, configured) && !inputMatchesComment(before.editableText, configured) -> {
                        role = PointStore.ROLE_COMMENT_TEXT
                        actionType = PointStore.ACTION_INPUT_TEXT
                        trigger = "评论输入框文字等于配置评论，键盘已打开"
                        confidence = 92
                    }
                    after.hasCommentInput && !before.hasCommentInput -> {
                        role = PointStore.ROLE_COMMENT_ENTRY
                        trigger = "点击后评论输入框/评论面板出现，键盘打开"
                        confidence = 88
                    }
                    focusedEditable(after) && !focusedEditable(before) -> {
                        role = PointStore.ROLE_COMMENT_INPUT
                        actionType = PointStore.ACTION_FOCUS_INPUT
                        trigger = "点击后评论输入框获得焦点，键盘打开"
                        confidence = 86
                    }
                    tappedText.contains("发送") || tappedText.contains("发布") || tappedText.contains("Send", ignoreCase = true) -> {
                        role = PointStore.ROLE_SEND
                        trigger = "被点控件文字包含发送/发布"
                        confidence = 74
                    }
                    tappedText.contains("评论") || tappedText.contains("comment", ignoreCase = true) -> {
                        role = PointStore.ROLE_COMMENT_ENTRY
                        trigger = "被点控件文字包含评论"
                        confidence = 76
                    }
                    after.signature != before.signature && after.packageName == before.packageName -> {
                        role = PointStore.ROLE_VIDEO_RESULT
                        actionType = PointStore.ACTION_OPEN_VIDEO
                        trigger = "点击后打开平台视频页或窗口变化"
                        confidence = 65
                    }
                }
            }
        }
        val sig = memorySignatureFor(role, before, after, tapped)
        return PointStore.MemoryStep(
            platform = memoryPlatform,
            packageName = after.packageName.ifBlank { before.packageName },
            context = ctx,
            markerNumber = markerNumber,
            actionType = actionType,
            role = role,
            label = PointStore.roleDisplayName(role),
            x = sig?.x ?: tapped?.x ?: 0.5f,
            y = sig?.y ?: tapped?.y ?: 0.5f,
            nodeSignature = sig?.summary() ?: "记忆标点：无节点签名",
            beforeSignature = snapshotSummary(before),
            afterSignature = snapshotSummary(after),
            trigger = trigger,
            triggerResult = "PENDING",
            triggerReason = "等待真实触发验证",
            expectedTransition = PointStore.expectedTransitionForMemory(actionType, role),
            confidence = confidence,
            confirmed = false,
            selectorText = sig?.text ?: "",
            selectorDesc = sig?.description ?: "",
            selectorViewId = sig?.viewId ?: "",
            selectorClass = sig?.className ?: "",
            selectorDepth = sig?.depth ?: -1,
            selectorIndex = sig?.indexInParent ?: -1,
            selectorParent = sig?.parentSummary ?: "",
            afterSelector = after.signatures.firstOrNull { it.focused || it.editable }?.summary() ?: "",
            createdAt = System.currentTimeMillis(),
            updatedAt = System.currentTimeMillis()
        )
    }

    private fun rolesForMemoryContext(context: String): List<String> {
        return when (PointStore.normalizeMemoryContext(context)) {
            PointStore.CONTEXT_TOPIC_SEARCH -> listOf(PointStore.ROLE_SEARCH_BOX, PointStore.ROLE_SEARCH_SUBMIT, PointStore.ROLE_VIDEO_RESULT, PointStore.ROLE_CUSTOM)
            PointStore.CONTEXT_VIDEO_PUBLISH -> listOf(PointStore.ROLE_PUBLISH_ENTRY, PointStore.ROLE_MEDIA_SELECT, PointStore.ROLE_CAPTION_INPUT, PointStore.ROLE_PUBLISH_NEXT, PointStore.ROLE_PUBLISH_SUBMIT, PointStore.ROLE_CUSTOM)
            else -> listOf(PointStore.ROLE_COMMENT_ENTRY, PointStore.ROLE_COMMENT_INPUT, PointStore.ROLE_COMMENT_TEXT, PointStore.ROLE_SEND, PointStore.ROLE_VIDEO_RESULT, PointStore.ROLE_CUSTOM)
        }
    }

    private fun confirmPendingMemoryMarker(role: String, label: String) {
        val pending = memoryPendingMarker ?: return
        val step = pending.inferredStep ?: return
        if (pending.triggerResult != "TRIGGERED") {
            Toast.makeText(this, "未触发的标点不能命名保存，请丢弃标点或重新操作", Toast.LENGTH_SHORT).show()
            return
        }
        val selectedRole = PointStore.kindToRole(role)
        val after = captureMemorySnapshot()
        pending.after = after
        val verificationStep = memoryRoleVerificationStep(step, selectedRole)
        val verification = memoryTriggerVerification(pending.before, after, verificationStep)
        if (!verification.first) {
            val failure = memoryRoleVerificationFailureText(selectedRole)
            pending.triggerReason = "命名复验未通过：$failure；${verification.second}"
            pending.inferredStep = step.copy(triggerReason = pending.triggerReason, updatedAt = System.currentTimeMillis())
            TaskStore.appendLog(this, "记忆标点 #${pending.markerNumber} 命名复验未通过：所选角色=${PointStore.roleDisplayName(selectedRole)} 期望转换=${verificationStep.expectedTransition} before=${snapshotSummary(pending.before)} after=${snapshotSummary(after)}；标点保持锁定，请重新检测或丢弃。")
            Toast.makeText(this, failure, Toast.LENGTH_LONG).show()
            showMemoryMarkerNamingPanel(pending)
            return
        }
        val savedActionType = memorySavedActionType(step, selectedRole, after)
        val normalized = step.copy(
            role = selectedRole,
            actionType = savedActionType,
            label = label.ifBlank { PointStore.roleDisplayName(selectedRole) },
            confirmed = true,
            triggerResult = "TRIGGERED",
            triggerReason = verification.second,
            expectedTransition = PointStore.expectedTransitionForMemory(savedActionType, selectedRole),
            confidence = step.confidence,
            updatedAt = System.currentTimeMillis()
        )
        val saved = PointStore.appendMemoryStep(this, normalized)
        if (saved == null) {
            Toast.makeText(this, "记忆标点保存失败", Toast.LENGTH_SHORT).show()
            return
        }
        memoryPendingMarker = null
        memoryMarkerLocked = false
        memoryLastSnapshot = captureMemorySnapshot()
        memoryBaselineOutside = memoryLastSnapshot?.outsideProbeCount ?: memoryBaselineOutside
        memoryBaselinePublishSuccess = publishSuccessCount(memoryLastSnapshot?.allText ?: "")
        TaskStore.appendLog(this, "记忆标点 #${saved.markerNumber} 已命名保存：${PointStore.describeMemoryStep(saved)}；命名后继续下一个标点。")
        Toast.makeText(this, "记忆标点 #${saved.markerNumber} 已保存", Toast.LENGTH_SHORT).show()
        showMemoryBar()
    }

    private fun discardPendingMemoryMarker() {
        val number = memoryPendingMarker?.markerNumber ?: 0
        memoryPendingMarker = null
        memoryMarkerLocked = false
        memoryLastSnapshot = captureMemorySnapshot()
        TaskStore.appendLog(this, "记忆标点 #$number 已丢弃；未推进记忆序列，可以重新点目标位置。")
        showMemoryBar()
    }

    private fun recordMemoryCurrentLink() {
        if (memoryContext != PointStore.CONTEXT_TOPIC_SEARCH) {
            Toast.makeText(this, "记录链接只用于话题搜索记忆", Toast.LENGTH_SHORT).show()
            return
        }
        if (memoryMarkerLocked) {
            Toast.makeText(this, "当前标点未命名，命名后继续下一个标点", Toast.LENGTH_SHORT).show()
            return
        }
        val inputs = TaskStore.loadResearchInputs(this).copy(platform = memoryPlatform)
        val root = rootInActiveWindow
        val combined = root?.let { treeText(it) } ?: ""
        val link = LinkResolver.extractResearchLink(memoryPlatform, combined)
        recordCurrentResearchLinkInternal(inputs)
        if (link.isNullOrBlank()) {
            TaskStore.appendLog(this, "记忆记录链接未推进：SEARCH_LINK_NOT_EXPOSED，当前页没有暴露 URL/ID，已保存待补链接。")
            showMemoryBar()
            return
        }
        val before = memoryLastSnapshot ?: captureMemorySnapshot()
        val after = captureMemorySnapshot()
        val step = PointStore.MemoryStep(
            platform = memoryPlatform,
            packageName = after.packageName,
            context = memoryContext,
            markerNumber = PointStore.nextMemoryMarkerNumber(this, memoryPlatform, memoryContext),
            actionType = PointStore.ACTION_RECORD_LINK,
            role = PointStore.ROLE_VIDEO_RESULT,
            label = "记录当前链接",
            x = 0.5f,
            y = 0.5f,
            nodeSignature = "记录当前链接：$link",
            beforeSignature = snapshotSummary(before),
            afterSignature = snapshotSummary(after),
            trigger = "当前页已暴露 URL/ID，链接已识别",
            triggerResult = "TRIGGERED",
            triggerReason = "真实触发已验证：链接已识别",
            expectedTransition = PointStore.expectedTransitionForMemory(PointStore.ACTION_RECORD_LINK, PointStore.ROLE_VIDEO_RESULT),
            confidence = 90,
            confirmed = true
        )
        PointStore.appendMemoryStep(this, step)
        memoryLastSnapshot = after
        showMemoryBar()
    }

    private inner class MemoryMarkerView(context: Context, private val markers: List<MemoryMarkerDraw>) : View(context) {
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 6f
            color = Color.WHITE
        }
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 44f
            isFakeBoldText = true
            textAlign = Paint.Align.CENTER
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val dm = resources.displayMetrics
            markers.forEach { marker ->
                val x = marker.x.coerceIn(0f, 1f) * dm.widthPixels
                val y = marker.y.coerceIn(0f, 1f) * dm.heightPixels
                fillPaint.color = when (marker.state) {
                    "NO_TRIGGER" -> Color.rgb(220, 38, 38)
                    "TRIGGERED" -> Color.rgb(22, 163, 74)
                    "PENDING" -> Color.rgb(234, 179, 8)
                    else -> Color.rgb(37, 99, 235)
                }
                canvas.drawCircle(x, y, 58f, fillPaint)
                canvas.drawCircle(x, y, 58f, strokePaint)
                canvas.drawLine(x - 78f, y, x + 78f, y, strokePaint)
                canvas.drawLine(x, y - 78f, x, y + 78f, strokePaint)
                canvas.drawText(marker.number.toString(), x, y + 16f, textPaint)
            }
        }
    }

    private fun showMemoryMarkers() {
        removeMemoryMarkers()
        val platform = if (memoryReplayRunning) memoryReplayPlatform else memoryPlatform
        val ctx = if (memoryReplayRunning) memoryReplayContext else memoryContext
        val markers = mutableListOf<MemoryMarkerDraw>()
        PointStore.loadMemorySteps(this, platform, ctx)
            .filter { it.markerNumber > 0 }
            .forEach { markers.add(MemoryMarkerDraw(it.markerNumber, it.x, it.y, if (it.confirmed) "CONFIRMED" else it.triggerResult)) }
        memoryPendingMarker?.let { markers.add(MemoryMarkerDraw(it.markerNumber, it.x, it.y, it.triggerResult)) }
        if (markers.isEmpty()) return
        val wm = getSystemService(WindowManager::class.java) ?: return
        val view = MemoryMarkerView(this, markers)
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.START }
        try {
            wm.addView(view, params)
            markerRoot = view
            TaskStore.appendLog(this, "记忆标点已显示：共 ${markers.size} 个标点，标点层不可触摸，不拦截目标 App 点击。")
        } catch (e: Exception) {
            TaskStore.appendLog(this, "记忆标点显示失败：WindowManager.addView 失败：${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun removeMemoryMarkers() {
        val root = markerRoot ?: return
        markerRoot = null
        try {
            getSystemService(WindowManager::class.java)?.removeView(root)
        } catch (_: Exception) {
        }
    }

    private fun showMemoryBar() {
        removeIntervention()
        val wm = getSystemService(WindowManager::class.java) ?: return
        val count = PointStore.memoryCount(this, memoryPlatform, memoryContext)
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.argb(238, 15, 23, 42))
            setPadding(16, 10, 16, 10)
        }
        val label = TextView(this).apply {
            val base = if (memoryMarkerLocked) {
                "记忆标点 #${memoryPendingMarker?.markerNumber ?: 0} 待命名，命名后继续下一个标点"
            } else {
                "记忆中：${PointStore.contextDisplayName(memoryContext)} · $memoryPlatform · 已记 $count 步；点目标位置生成标点"
            }
            text = if (memoryCaptureFeedback.isNotBlank()) "$base\n$memoryCaptureFeedback" else base
            setTextColor(Color.WHITE)
            textSize = 13f
        }
        bar.addView(label)
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(Button(this).apply {
            text = "停止记忆"
            setOnClickListener { stopMemoryInternal(true) }
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(Button(this).apply {
            text = "查看记忆"
            setOnClickListener { showMemoryPanel(memoryPlatform, memoryContext) }
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        if (memoryContext == PointStore.CONTEXT_TOPIC_SEARCH) {
            row.addView(Button(this).apply {
                text = "记录链接"
                setOnClickListener { recordMemoryCurrentLink() }
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }
        row.addView(Button(this).apply {
            text = "最小化"
            setOnClickListener { showMiniOverlay() }
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        bar.addView(row)
        try {
            wm.addView(bar, interventionParams(Gravity.TOP, focusable = false))
            interventionRoot = bar
            overlayMode = "memory"
            overlayReady = true
            overlayStatus = "记忆小控制条已显示：目标 App 内可直接打开记忆，记忆标点层不可触摸"
            TaskStore.appendLog(this, overlayStatus)
            showMemoryMarkers()
        } catch (e: Exception) {
            overlayReady = false
            overlayStatus = "记忆小控制条添加失败：WindowManager.addView 失败：${e.javaClass.simpleName}: ${e.message}"
            TaskStore.appendLog(this, overlayStatus)
        }
    }

    private fun showMemoryMarkerNamingPanel(pending: PendingMemoryMarker) {
        removeIntervention()
        val wm = getSystemService(WindowManager::class.java) ?: run {
            val message = "记忆标点 #${pending.markerNumber} 已截取，但命名窗打开失败：WindowManager 不可用；请停止记忆后重新开始，或查看日志。"
            memoryCaptureFeedback = message
            lastStatus = message
            Toast.makeText(this, message, Toast.LENGTH_LONG).show()
            TaskStore.appendLog(this, message)
            return
        }
        val step = pending.inferredStep
        var selectedRole = step?.role ?: PointStore.ROLE_CUSTOM
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.argb(242, 15, 23, 42))
            setPadding(24, 18, 24, 18)
        }
        fun addText(text: String, size: Float = 13f, color: Int = Color.rgb(203, 213, 225), bold: Boolean = false) {
            panel.addView(TextView(this).apply {
                this.text = text
                setTextColor(color)
                textSize = size
                if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
            })
        }
        addText("记忆标点 #${pending.markerNumber}", 17f, Color.WHITE, true)
        if (pending.triggerResult == "TRIGGERED" && step != null) {
            val namingFailed = pending.triggerReason.startsWith("命名复验未通过")
            addText(if (namingFailed) pending.triggerReason else "真实触发已验证：${pending.triggerReason}", 13f, if (namingFailed) Color.rgb(254, 202, 202) else Color.rgb(203, 213, 225))
            addText("候选角色：${PointStore.roleDisplayName(selectedRole)} · 置信度 ${step.confidence}%\n触发：${step.trigger}\n坐标：X ${(step.x * 100).toInt()}% · Y ${(step.y * 100).toInt()}%\n节点：${step.nodeSignature}\n期望转换：${step.expectedTransition}")
            val labelInput = EditText(this).apply {
                setText(step.label)
                hint = "给这个标点命名，例如：评论点"
                setTextColor(Color.WHITE)
                setHintTextColor(Color.GRAY)
            }
            panel.addView(labelInput)
            rolesForMemoryContext(pending.context).chunked(3).forEach { chunk ->
                val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                chunk.forEach { role ->
                    row.addView(Button(this).apply {
                        text = PointStore.roleDisplayName(role)
                        setOnClickListener {
                            selectedRole = role
                            if (labelInput.text?.toString().isNullOrBlank() || labelInput.text.toString() == step.label) {
                                labelInput.setText(PointStore.roleDisplayName(role))
                            }
                        }
                    }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                }
                panel.addView(row)
            }
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            row.addView(Button(this).apply {
                text = "命名后继续下一个标点"
                setOnClickListener { confirmPendingMemoryMarker(selectedRole, labelInput.text?.toString()?.trim().orEmpty()) }
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(Button(this).apply {
                text = "丢弃标点"
                setOnClickListener { discardPendingMemoryMarker() }
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            panel.addView(row)
            panel.addView(Button(this).apply {
                text = "重新检测"
                setOnClickListener { verifyPendingMemoryMarker(memoryPendingToken) }
            })
        } else {
            addText("未触发：${pending.triggerReason}", 14f, Color.rgb(254, 202, 202))
            addText("这个标点没有推进记忆序列。请丢弃标点后重新点目标位置，或重新检测当前窗口。")
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            row.addView(Button(this).apply {
                text = "重新检测"
                setOnClickListener { verifyPendingMemoryMarker(memoryPendingToken) }
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(Button(this).apply {
                text = "丢弃标点"
                setOnClickListener { discardPendingMemoryMarker() }
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            panel.addView(row)
        }
        val scroll = ScrollView(this).apply { addView(panel) }
        try {
            wm.addView(scroll, interventionParams(Gravity.BOTTOM, focusable = true))
            interventionRoot = scroll
            overlayMode = "memoryPanel"
            overlayReady = true
            overlayStatus = "记忆标点命名窗已显示：命名后继续下一个标点"
            TaskStore.appendLog(this, overlayStatus)
            showMemoryMarkers()
        } catch (e: Exception) {
            overlayReady = false
            overlayStatus = "记忆标点命名窗添加失败：WindowManager.addView 失败：${e.javaClass.simpleName}: ${e.message}"
            memoryCaptureFeedback = overlayStatus
            lastStatus = overlayStatus
            Toast.makeText(this, overlayStatus, Toast.LENGTH_LONG).show()
            TaskStore.appendLog(this, overlayStatus)
        }
    }

    private fun showMemoryConfirmPanel(step: PointStore.MemoryStep) {
        removeIntervention()
        val wm = getSystemService(WindowManager::class.java) ?: return
        var selectedRole = step.role
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.argb(242, 15, 23, 42))
            setPadding(24, 18, 24, 18)
        }
        panel.addView(TextView(this).apply {
            text = "确认/命名步骤"
            setTextColor(Color.WHITE)
            textSize = 17f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        })
        panel.addView(TextView(this).apply {
            text = PointStore.describeMemoryStep(step) + "\n节点：${step.nodeSignature}"
            setTextColor(Color.rgb(203, 213, 225))
            textSize = 13f
        })
        val labelInput = EditText(this).apply {
            setText(step.label)
            hint = "给这个标点命名"
            setTextColor(Color.WHITE)
            setHintTextColor(Color.GRAY)
        }
        panel.addView(labelInput)
        rolesForMemoryContext(step.context).chunked(3).forEach { chunk ->
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            chunk.forEach { role ->
                row.addView(Button(this).apply {
                    text = PointStore.roleDisplayName(role)
                    setOnClickListener {
                        selectedRole = role
                        labelInput.setText(PointStore.roleDisplayName(role))
                    }
                }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            }
            panel.addView(row)
        }
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(Button(this).apply {
            text = "确认保存"
            setOnClickListener {
                val selected = PointStore.kindToRole(selectedRole)
                val evidence = savedMemoryEvidenceSatisfiesRole(step, selected)
                if (!evidence.first) {
                    TaskStore.appendLog(this@AutomationService, "记忆标点 #${step.markerNumber} 改名保存被拦截：所选角色=${PointStore.roleDisplayName(selected)} ${evidence.second}；请重新记忆该标点。")
                    Toast.makeText(this@AutomationService, memoryRoleVerificationFailureText(selected), Toast.LENGTH_LONG).show()
                    return@setOnClickListener
                }
                val savedActionType = memorySavedActionType(step, selected, null)
                val updated = step.copy(
                    role = selected,
                    actionType = savedActionType,
                    label = labelInput.text?.toString()?.trim().orEmpty().ifBlank { PointStore.roleDisplayName(selected) },
                    confirmed = true,
                    triggerResult = "TRIGGERED",
                    triggerReason = evidence.second,
                    expectedTransition = PointStore.expectedTransitionForMemory(savedActionType, selected),
                    confidence = step.confidence,
                    updatedAt = System.currentTimeMillis()
                )
                val ok = PointStore.updateMemoryStep(this@AutomationService, updated)
                Toast.makeText(this@AutomationService, if (ok) "记忆标点已确认" else "保存失败", Toast.LENGTH_SHORT).show()
                showMemoryPanel(step.platform, step.context)
            }
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(Button(this).apply {
            text = "取消"
            setOnClickListener { showMemoryPanel(step.platform, step.context) }
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        panel.addView(row)
        val scroll = ScrollView(this).apply { addView(panel) }
        try {
            wm.addView(scroll, interventionParams(Gravity.BOTTOM, focusable = true))
            interventionRoot = scroll
            overlayMode = "memoryPanel"
            overlayReady = true
            showMemoryMarkers()
        } catch (e: Exception) {
            overlayReady = false
            overlayStatus = "记忆确认窗添加失败：WindowManager.addView 失败：${e.javaClass.simpleName}: ${e.message}"
            TaskStore.appendLog(this, overlayStatus)
        }
    }

    private fun showMemoryPanel(platform: String, context: String) {
        removeIntervention()
        val wm = getSystemService(WindowManager::class.java) ?: return
        memoryPanelPlatform = PlatformRegistry.canonicalLabel(platform.ifBlank { platformFromForegroundOrSelected(memoryPlatform) })
        memoryPanelContext = PointStore.normalizeMemoryContext(context)
        val info = PlatformRegistry.find(memoryPanelPlatform)
        val steps = PointStore.loadMemorySteps(this, memoryPanelPlatform, memoryPanelContext)
        val currentLink = TaskStore.loadCommentInputs(this).first.firstOrNull().orEmpty()
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.argb(242, 15, 23, 42))
            setPadding(24, 18, 24, 18)
        }
        fun addText(text: String, size: Float = 13f, color: Int = Color.rgb(203, 213, 225), bold: Boolean = false) {
            panel.addView(TextView(this).apply {
                this.text = text
                setTextColor(color)
                textSize = size
                if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
            })
        }
        fun row(vararg buttons: Button): LinearLayout {
            return LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                buttons.forEach { addView(it, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)) }
            }
        }
        fun btn(text: String, action: () -> Unit): Button {
            return Button(this).apply {
                this.text = text
                setOnClickListener { action() }
            }
        }
        addText("记忆", 18f, Color.WHITE, true)
        addText("当前平台：$memoryPanelPlatform（${info?.packageName ?: "未内置"}）\n记忆上下文：${PointStore.contextDisplayName(memoryPanelContext)}（$memoryPanelContext）\n已学步骤：${steps.size} 个记忆标点\n悬浮状态：$overlayStatus\n$memorySuccessGateText")
        if (memoryPanelMessage.isNotBlank()) addText(memoryPanelMessage, 13f, Color.rgb(255, 220, 160))
        addText("当前链接：${currentLink.ifBlank { "未填写；可在目标 App 当前页按记忆执行当前项" }}\n配置内容：${configuredMemoryText(memoryPanelContext).ifBlank { "未填写" }}")
        panel.addView(row(
            btn("平台：$memoryPanelPlatform") {
                val platforms = PlatformRegistry.labels
                val current = PlatformRegistry.canonicalLabel(memoryPanelPlatform)
                memoryPanelPlatform = platforms[(platforms.indexOf(current).coerceAtLeast(0) + 1) % platforms.size]
                showMemoryPanel(memoryPanelPlatform, memoryPanelContext)
            },
            btn("评论记忆") { showMemoryPanel(memoryPanelPlatform, PointStore.CONTEXT_COMMENT) },
            btn("话题记忆") { showMemoryPanel(memoryPanelPlatform, PointStore.CONTEXT_TOPIC_SEARCH) },
            btn("发布记忆") { showMemoryPanel(memoryPanelPlatform, PointStore.CONTEXT_VIDEO_PUBLISH) }
        ))
        panel.addView(row(
            btn("开始记忆") { startMemoryInternal(memoryPanelPlatform, memoryPanelContext) },
            btn("放点采集") { showPointPlacement(memoryPanelPlatform, memoryPanelContext) },
            btn("停止记忆") { stopMemoryInternal(true) },
            btn("查看记忆") { showMemoryPanel(memoryPanelPlatform, memoryPanelContext) },
            btn("清除记忆") {
                PointStore.clearMemory(this, memoryPanelPlatform, memoryPanelContext)
                memoryPendingMarker = null
                memoryMarkerLocked = false
                memoryPanelMessage = "记忆已清除：$memoryPanelPlatform · ${PointStore.contextDisplayName(memoryPanelContext)}"
                showMemoryPanel(memoryPanelPlatform, memoryPanelContext)
            }
        ))
        panel.addView(row(
            btn("记忆点识别自检") { runMemoryRecognitionSelfTest(memoryPanelPlatform, memoryPanelContext) },
            btn("按记忆执行当前链接/当前项") { startMemoryReplayInternal(memoryPanelPlatform, memoryPanelContext) },
            btn("成功后解锁下一链接") { unlockNextMemoryAction() },
            btn("最小化") { showMiniOverlay() }
        ))
        if (steps.isEmpty()) {
            addText("暂无记忆标点。点开始记忆后，在目标 App 里点位置生成标点，真实触发验证后命名。")
        } else {
            steps.forEach { step ->
                addText(PointStore.describeMemoryStep(step))
                panel.addView(row(
                    btn("确认/命名步骤") { showMemoryConfirmPanel(step) }
                ))
            }
        }
        val scroll = ScrollView(this).apply { addView(panel) }
        try {
            wm.addView(scroll, interventionParams(Gravity.BOTTOM, focusable = true))
            interventionRoot = scroll
            overlayMode = "memoryPanel"
            overlayReady = true
            overlayStatus = "记忆面板已显示：可在目标 App 内直接打开记忆，不用回主界面"
            TaskStore.appendLog(this, overlayStatus)
            showMemoryMarkers()
        } catch (e: Exception) {
            overlayReady = false
            overlayStatus = "记忆面板添加失败：WindowManager.addView 失败：${e.javaClass.simpleName}: ${e.message}"
            TaskStore.appendLog(this, overlayStatus)
        }
    }

    private fun unlockNextMemoryAction() {
        if (!memorySuccessUnlocked) {
            Toast.makeText(this, "成功门控未解锁：只有发送成功/结果验证/发布成功后解锁", Toast.LENGTH_SHORT).show()
            return
        }
        if (memoryReplayContext == PointStore.CONTEXT_COMMENT) {
            val links = TaskStore.loadCommentInputs(this).first
            val next = links.firstOrNull { it != memoryReplayLink }
            if (!next.isNullOrBlank()) {
                memoryReplayLink = next
                memorySuccessUnlocked = false
                memorySuccessGateText = "成功门控：已按用户确认打开下一链接；下一链接仍需验证发送成功后解锁。"
                openLinkOnly(this, next)
                showMemoryPanel(memoryReplayPlatform, memoryReplayContext)
                return
            }
        }
        memorySuccessGateText = "成功门控：已解锁下一动作；请手动打开下一链接/下一项后，再点按记忆执行。"
        Toast.makeText(this, "已解锁：请手动打开下一项后按记忆执行", Toast.LENGTH_SHORT).show()
        showMemoryPanel(memoryReplayPlatform, memoryReplayContext)
    }

    private fun memoryExpectedPackage(): String {
        return PlatformRegistry.packageFor(memoryReplayPlatform)
    }

    private fun memoryFailure(category: String, step: PointStore.MemoryStep?, cause: String, nextStep: String) {
        memoryReplayRunning = false
        val stepText = if (step == null) "记忆执行" else "记忆标点 #${step.markerNumber} ${step.label}"
        val message = searchFailureMessage(
            category = category,
            step = stepText,
            platform = memoryReplayPlatform,
            expectedPackage = memoryExpectedPackage().ifBlank { "未知" },
            actualPackage = currentForegroundPackage(),
            cause = cause,
            nextStep = nextStep
        )
        memoryPanelMessage = message
        lastStatus = message
        saveCurrentErrorReport(this, message, "")
        TaskStore.appendLog(this, message)
        showMemoryPanel(memoryReplayPlatform, memoryReplayContext)
    }

    private fun showPointPlacement(platform: String, context: String) {
        removeIntervention()
        val wm = getSystemService(WindowManager::class.java) ?: return
        val dm = resources.displayMetrics
        val markerSize = 84
        var markerX = (dm.widthPixels / 2 - markerSize / 2).coerceAtLeast(0)
        var markerY = (dm.heightPixels / 2 - markerSize / 2).coerceAtLeast(0)
        val marker = TextView(this).apply {
            text = "点"
            setTextColor(Color.WHITE)
            textSize = 18f
            gravity = Gravity.CENTER
            setBackgroundColor(Color.argb(220, 220, 38, 38))
        }
        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        marker.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    startX = markerX
                    startY = markerY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    markerX = (startX + (event.rawX - downX).toInt()).coerceIn(0, maxOf(0, dm.widthPixels - markerSize))
                    markerY = (startY + (event.rawY - downY).toInt()).coerceIn(0, maxOf(0, dm.heightPixels - markerSize))
                    val lp = view.layoutParams as? FrameLayout.LayoutParams
                    if (lp != null) {
                        lp.leftMargin = markerX
                        lp.topMargin = markerY
                        view.layoutParams = lp
                    }
                    true
                }
                else -> true
            }
        }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.argb(242, 15, 23, 42))
            setPadding(16, 12, 16, 12)
        }
        fun barBtn(text: String, action: () -> Unit): Button {
            return Button(this).apply {
                this.text = text
                setOnClickListener { action() }
            }
        }
        bar.addView(barBtn("采集此点") {
            val cx = (markerX + markerSize / 2f) / maxOf(1, dm.widthPixels)
            val cy = (markerY + markerSize / 2f) / maxOf(1, dm.heightPixels)
            val root = rootInActiveWindow
            val sig = if (root != null) nodeAtPoint(root, cx, cy) else null
            val tapped = sig ?: NodeSignature("", "", "", "", cx, cy, "", false, false, false)
            removeIntervention()
            startMemoryInternal(platform, context)
            val before = captureMemorySnapshot()
            beginMemoryMarker(tapped, "放点采集", before)
            tapAtFraction(cx, cy, "放点采集试触发") {}
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        bar.addView(barBtn("取消") { showMemoryPanel(platform, context) }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        val container = FrameLayout(this).apply {
            addView(marker, FrameLayout.LayoutParams(markerSize, markerSize, Gravity.TOP or Gravity.START).apply {
                leftMargin = markerX
                topMargin = markerY
            })
            addView(bar, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
        }
        try {
            wm.addView(container, WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                PixelFormat.TRANSLUCENT
            ))
            interventionRoot = container
            overlayMode = "pointPlacement"
            overlayReady = true
            overlayStatus = "放点采集：拖动红色点到目标位置，点采集此点后软件会找点下控件并试触发。"
            TaskStore.appendLog(this, overlayStatus)
            Toast.makeText(this, "拖动红色点到目标位置，再点采集此点", Toast.LENGTH_LONG).show()
        } catch (e: Exception) {
            overlayReady = false
            overlayStatus = "放点采集添加失败：${e.javaClass.simpleName}: ${e.message}"
            TaskStore.appendLog(this, overlayStatus)
        }
    }

    private fun runMemoryRecognitionSelfTest(platform: String, context: String) {
        val gate = gateFailureReason()
        if (gate != null) {
            memoryPanelMessage = "记忆点识别自检未通过：$gate"
            lastStatus = memoryPanelMessage
            TaskStore.appendLog(this, memoryPanelMessage)
            showMemoryPanel(platform, context)
            return
        }
        val info = platformInfoOrFail(platform) ?: return
        val ctx = PointStore.normalizeMemoryContext(context)
        val steps = PointStore.loadMemorySteps(this, info.label, ctx)
        if (steps.isEmpty()) {
            memoryPanelMessage = "记忆点识别自检未通过：没有已保存的记忆标点。请先开始记忆并命名保存。"
            lastStatus = memoryPanelMessage
            TaskStore.appendLog(this, memoryPanelMessage)
            showMemoryPanel(info.label, ctx)
            return
        }
        val root = rootInActiveWindow
        val actualPkg = root?.packageName?.toString() ?: ""
        if (root == null || actualPkg != info.packageName) {
            memoryPanelMessage = "记忆点识别自检未通过：当前前台不是 ${info.label}（期望包名=${info.packageName}，实际包名=${actualPkg.ifBlank { "拿不到窗口" }}）。请切到目标页面后自检。"
            lastStatus = memoryPanelMessage
            TaskStore.appendLog(this, memoryPanelMessage)
            showMemoryPanel(info.label, ctx)
            return
        }
        val snapshot = captureMemorySnapshot()
        val dm = resources.displayMetrics
        var failed = 0
        val lines = mutableListOf<String>()
        steps.forEach { step ->
            val validCoord = step.x in 0f..1f && step.y in 0f..1f
            val selectorNode = findNodeBySelector(root, selectorFromStep(step), step.x, step.y)
            val signatureNode = if (selectorNode == null) findNodeBySignature(root, step.nodeSignature, step.x, step.y) else null
            val roleNode = if (selectorNode == null && signatureNode == null) findRoleNode(root, step.role, info.label) else null
            val px = step.x * dm.widthPixels
            val py = step.y * dm.heightPixels
            val coordNode = snapshot.signatures.firstOrNull { sig ->
                val parts = sig.boundsText.split(",").mapNotNull { it.toIntOrNull() }
                parts.size == 4 && px >= parts[0] && px <= parts[2] && py >= parts[1] && py <= parts[3]
            }
            val method = when {
                selectorNode != null -> "选择器匹配"
                signatureNode != null -> "签名匹配"
                roleNode != null -> "角色匹配"
                coordNode != null -> "坐标命中节点"
                validCoord -> "坐标可用(无节点)"
                else -> "坐标无效"
            }
            val ok = validCoord && step.confirmed
            if (!ok) failed++
            lines.add("#${step.markerNumber} ${step.label} ${PointStore.roleDisplayName(step.role)} X ${(step.x * 100).toInt()}% Y ${(step.y * 100).toInt()}% 识别=$method ${if (ok) "通过" else "未通过"}")
        }
        memoryPanelMessage = if (failed == 0) {
            "记忆点识别自检通过：触发自检已通过，${steps.size} 个记忆点均可按签名/角色/坐标识别。\n" + lines.joinToString("\n")
        } else {
            "记忆点识别自检未通过：$failed 个记忆点坐标无效或未确认命名。\n" + lines.joinToString("\n")
        }
        lastStatus = memoryPanelMessage
        TaskStore.appendLog(this, memoryPanelMessage)
        Toast.makeText(this, if (failed == 0) "记忆点识别自检通过" else "记忆点识别自检未通过", Toast.LENGTH_LONG).show()
        showMemoryPanel(info.label, ctx)
    }

    private fun startMemoryReplayInternal(platform: String, context: String) {
        val gate = gateFailureReason()
        if (gate != null) {
            memoryPanelMessage = gate
            lastStatus = gate
            TaskStore.appendLog(this, gate)
            showMemoryPanel(platform, context)
            return
        }
        val info = platformInfoOrFail(platform) ?: return
        val ctx = PointStore.normalizeMemoryContext(context)
        val steps = PointStore.loadMemorySteps(this, info.label, ctx)
        memoryReplayPlatform = info.label
        memoryReplayContext = ctx
        memoryPanelPlatform = info.label
        memoryPanelContext = ctx
        if (steps.isEmpty()) {
            memoryFailure("MEMORY_NO_STEPS", null, "没有已保存的记忆标点。", "请先开始记忆，点目标位置生成标点，真实触发验证后命名保存。")
            return
        }
        val unconfirmed = steps.firstOrNull { !it.confirmed && it.confidence < 70 && it.triggerResult == "TRIGGERED" }
        if (unconfirmed != null) {
            memoryFailure("MEMORY_STEP_UNCONFIRMED", unconfirmed, "这个记忆标点置信度不足且未确认命名。", "请点确认/命名步骤，确认角色和期望转换后再按记忆执行。")
            return
        }
        memoryReplaySteps = steps
        memoryReplayIndex = 0
        memoryReplayAttempts = 0
        memoryReplayResultsVerified = false
        memoryReplayLinkRecorded = false
        memoryReplayComment = TaskStore.loadCommentInputs(this).second
        memoryReplayTopic = configuredMemoryText(PointStore.CONTEXT_TOPIC_SEARCH)
        memoryReplayCaption = TaskStore.loadVideoInputs(this).caption
        memoryReplayLink = TaskStore.loadCommentInputs(this).first.firstOrNull().orEmpty()
        memorySuccessUnlocked = false
        memorySuccessGateText = "成功门控：未解锁；只有发送成功/结果验证/发布成功后解锁下一链接或下一动作。"
        val snapshot = captureMemorySnapshot()
        memoryReplayBaselineOutside = snapshot.outsideProbeCount
        memoryReplayBaselinePublishSuccess = publishSuccessCount(snapshot.allText)
        if (ctx == PointStore.CONTEXT_COMMENT && memoryReplayComment.isBlank()) {
            memoryFailure("MEMORY_COMMENT_MISSING", null, "评论内容为空。", "请先在软件内填写要评论的内容。")
            return
        }
        if (ctx == PointStore.CONTEXT_TOPIC_SEARCH && memoryReplayTopic.isBlank()) {
            memoryFailure("SEARCH_INPUT_FAILED", null, "话题为空。", "请先填写话题后再按记忆执行。")
            return
        }
        memoryReplayRunning = true
        running = false
        searchRunning = false
        loopRunning = false
        pausedForHuman = false
        memoryPanelMessage = ""
        lastStatus = "按记忆执行开始：${PointStore.contextDisplayName(ctx)} · ${info.label}，共 ${steps.size} 个记忆标点；每个标点都要手势完成加转换验证。"
        TaskStore.appendLog(this, lastStatus)
        showMiniOverlay()
        openMemoryReplayTargetIfNeeded()
    }

    private fun openMemoryReplayTargetIfNeeded() {
        val expected = memoryExpectedPackage()
        val foreground = currentForegroundPackage()
        if (foreground == expected) {
            handler.postDelayed({ runMemoryReplayStep() }, 800L)
            return
        }
        if (memoryReplayContext == PointStore.CONTEXT_COMMENT && memoryReplayLink.isNotBlank()) {
            Thread {
                val result = LinkResolver.openVideoLinkDetailed(this, memoryReplayLink)
                handler.post {
                    if (!memoryReplayRunning) return@post
                    if (!result.success) {
                        memoryFailure("MEMORY_OPEN_LINK_FAILED", null, result.reason, "请确认当前链接可直达目标 App，或手动打开视频页后重试。")
                        return@post
                    }
                    expectedPackage = result.packageName
                    expectedPlatform = result.platform
                    currentTargetKey = result.targetKey
                    handler.postDelayed({ runMemoryReplayStep() }, 2500L)
                }
            }.start()
            return
        }
        val launch = packageManager.getLaunchIntentForPackage(expected)
        if (launch == null) {
            val category = if (memoryReplayContext == PointStore.CONTEXT_TOPIC_SEARCH) "SEARCH_APP_NOT_INSTALLED" else "MEMORY_APP_NOT_INSTALLED"
            memoryFailure(category, null, "手机没装 $memoryReplayPlatform，需要下载/安装所选 App；这不是搜索框缺失。", "下载/安装 $memoryReplayPlatform 并登录后重试。")
            return
        }
        try {
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(launch)
            handler.postDelayed({ runMemoryReplayStep() }, 2500L)
        } catch (e: Exception) {
            val category = if (memoryReplayContext == PointStore.CONTEXT_TOPIC_SEARCH) "SEARCH_APP_OPEN_FAILED" else "MEMORY_APP_OPEN_FAILED"
            memoryFailure(category, null, "打开 $memoryReplayPlatform 出错 ${e.javaClass.simpleName}: ${e.message}", "请手动打开 $memoryReplayPlatform 后重试。")
        }
    }

    private fun memoryConfiguredTextForReplay(): String {
        return when (memoryReplayContext) {
            PointStore.CONTEXT_TOPIC_SEARCH -> memoryReplayTopic
            PointStore.CONTEXT_VIDEO_PUBLISH -> memoryReplayCaption
            else -> memoryReplayComment
        }
    }

    private fun runMemoryReplayStep() {
        if (!memoryReplayRunning) return
        if (memoryReplayIndex >= memoryReplaySteps.size) {
            finishMemoryReplay()
            return
        }
        val step = memoryReplaySteps[memoryReplayIndex]
        val root = rootInActiveWindow
        if (root == null) {
            memoryFailure(if (memoryReplayContext == PointStore.CONTEXT_TOPIC_SEARCH) "SEARCH_WRONG_FOREGROUND" else "MEMORY_WRONG_FOREGROUND", step, "拿不到当前窗口，无法验证目标 App 前台。", "请打开 $memoryReplayPlatform 后重试。")
            return
        }
        val pkg = root.packageName?.toString() ?: ""
        val expected = memoryExpectedPackage()
        if (pkg in browserPackages || pkg != expected) {
            memoryFailure(if (memoryReplayContext == PointStore.CONTEXT_TOPIC_SEARCH) "SEARCH_WRONG_FOREGROUND" else "MEMORY_WRONG_FOREGROUND", step, "当前前台不是目标 App。", "请打开 $memoryReplayPlatform 目标页面后重试；已停止，不回退浏览器。")
            return
        }
        val allText = treeText(root)
        val blockCategory = loginOrSecurityCategory(allText)
        if (blockCategory != null) {
            val category = if (memoryReplayContext == PointStore.CONTEXT_TOPIC_SEARCH) blockCategory else if (blockCategory == "SEARCH_CAPTCHA_OR_SECURITY") "MEMORY_CAPTCHA_OR_SECURITY" else "MEMORY_LOGIN_REQUIRED"
            memoryFailure(category, step, if (blockCategory == "SEARCH_CAPTCHA_OR_SECURITY") "$memoryReplayPlatform 出现验证码或安全检查。" else "$memoryReplayPlatform 需要登录。", loginOrSecurityNextStep(blockCategory))
            return
        }
        TaskStore.appendLog(this, "按记忆执行：记忆标点 #${step.markerNumber} ${step.label} ${PointStore.actionDisplayName(step.actionType)} 期望=${step.expectedTransition}")
        when (step.actionType) {
            PointStore.ACTION_INPUT_TEXT -> executeMemoryInputStep(step, memoryReplayComment, false)
            PointStore.ACTION_INPUT_TOPIC -> executeMemoryInputStep(step, memoryReplayTopic, true)
            PointStore.ACTION_INPUT_CAPTION -> executeMemoryInputStep(step, memoryReplayCaption, false)
            PointStore.ACTION_RECORD_LINK -> executeMemoryRecordLinkStep(step)
            PointStore.ACTION_VERIFY_RESULTS -> executeMemoryVerifyStep(step)
            PointStore.ACTION_VERIFY_SEND_SUCCESS -> executeMemoryVerifyStep(step)
            PointStore.ACTION_VERIFY_PUBLISH_SUCCESS -> executeMemoryVerifyStep(step)
            else -> executeMemoryTapStep(step)
        }
    }

    private fun advanceMemoryReplay() {
        val completed = memoryReplaySteps.getOrNull(memoryReplayIndex)
        if (completed?.role == PointStore.ROLE_SEARCH_SUBMIT || completed?.actionType == PointStore.ACTION_VERIFY_RESULTS) {
            memoryReplayResultsVerified = true
        }
        if (completed?.actionType == PointStore.ACTION_RECORD_LINK) {
            memoryReplayLinkRecorded = true
        }
        memoryReplayIndex++
        memoryReplayAttempts = 0
        showMemoryMarkers()
        handler.postDelayed({ runMemoryReplayStep() }, 800L)
    }

    private fun executeMemoryTapStep(step: PointStore.MemoryStep) {
        val before = captureMemorySnapshot()
        if (step.role == PointStore.ROLE_SEND) {
            memoryReplayBaselineOutside = before.outsideProbeCount
        }
        val root = rootInActiveWindow ?: run {
            memoryFailure("MEMORY_WRONG_FOREGROUND", step, "拿不到当前窗口。", "请打开 $memoryReplayPlatform 后重试。")
            return
        }
        val selectorNode = findNodeBySelector(root, selectorFromStep(step), step.x, step.y)
        val signatureNode = if (selectorNode == null) findNodeBySignature(root, step.nodeSignature, step.x, step.y) else null
        val roleNode = if (selectorNode == null && signatureNode == null) findRoleNode(root, step.role, memoryReplayPlatform) else null
        val node = selectorNode ?: signatureNode ?: roleNode
        val matchInfo = when {
            selectorNode != null -> "选择器匹配=${nodeSignature(selectorNode).summary()}"
            signatureNode != null -> "签名匹配=${nodeSignature(signatureNode).summary()}"
            roleNode != null -> "角色匹配=${nodeSignature(roleNode).summary()}"
            else -> "节点匹配=无，使用记忆坐标"
        }
        TaskStore.appendLog(this, "记忆点识别：标点 #${step.markerNumber} ${step.label} 坐标 X ${(step.x * 100).toInt()}% · Y ${(step.y * 100).toInt()}% $matchInfo 期望=${step.expectedTransition}")
        fun failMemoryTap(gestureOk: Boolean, method: String) {
            val category = when {
                step.role == PointStore.ROLE_SEND -> "MEMORY_SEND_SUCCESS_NOT_VERIFIED"
                step.role == PointStore.ROLE_SEARCH_BOX -> "SEARCH_BOX_NOT_FOUND"
                step.role == PointStore.ROLE_SEARCH_SUBMIT -> "SEARCH_SUBMIT_FAILED"
                step.role == PointStore.ROLE_PUBLISH_SUBMIT -> "MEMORY_PUBLISH_SUCCESS_NOT_VERIFIED"
                else -> "MEMORY_TRANSITION_FAILED"
            }
            memoryFailure(category, step, "记忆标点方法=$method 手势完成=$gestureOk，但没有出现期望转换：${step.expectedTransition}；$matchInfo", "请先运行记忆点识别自检；自检显示坐标/节点不匹配时，重新记忆这个标点。")
        }
        var verifyAfterRef: ((Boolean, String, Boolean, Boolean) -> Unit)? = null
        fun tryNodeRetry() {
            val retryNode = node ?: run {
                failMemoryTap(true, "记忆坐标真实触碰")
                return
            }
            if (step.actionType == PointStore.ACTION_FOCUS_INPUT) {
                clickNode(retryNode)
                val focused = retryNode.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                verifyAfterRef?.invoke(focused, "控件聚焦", false, true)
            } else if (clickNode(retryNode)) {
                verifyAfterRef?.invoke(true, "控件点击", false, true)
            } else {
                tapNodeCenter(retryNode, "记忆标点 #${step.markerNumber}") { ok -> verifyAfterRef?.invoke(ok, "控件坐标点击", false, true) }
            }
        }
        fun verifyAfter(gestureOk: Boolean, method: String, allowNodeRetry: Boolean, allowRecheck: Boolean) {
            if (!gestureOk) {
                if (allowNodeRetry) tryNodeRetry() else failMemoryTap(gestureOk, method)
                return
            }
            var lastAfter: WindowSnapshot? = null
            val timeout = if (step.role == PointStore.ROLE_SEND || step.role == PointStore.ROLE_PUBLISH_SUBMIT) 7000L else 5000L
            waitUntilStable(timeoutMs = timeout, condition = {
                if (!memoryReplayRunning) return@waitUntilStable false
                val after = captureMemorySnapshot()
                lastAfter = after
                verifyMemoryTransition(step, before, after, memoryConfiguredTextForReplay())
            }, onDone = { transitionOk: Boolean ->
                if (!memoryReplayRunning) return@waitUntilStable
                val after = lastAfter ?: captureMemorySnapshot()
                TaskStore.appendLog(this, "记忆标点 #${step.markerNumber} 回放验证：方法=$method 手势完成=$gestureOk 等待引擎转换验证=$transitionOk $matchInfo before=${snapshotSummary(before)} after=${snapshotSummary(after)}")
                if (transitionOk) advanceMemoryReplay() else if (allowNodeRetry) tryNodeRetry() else failMemoryTap(gestureOk, method)
            })
        }
        verifyAfterRef = { gestureOk, method, allowNodeRetry, allowRecheck -> verifyAfter(gestureOk, method, allowNodeRetry, allowRecheck) }
        tapAtFraction(step.x, step.y, "记忆标点 #${step.markerNumber}") { ok -> verifyAfter(ok, "记忆坐标真实触碰", allowNodeRetry = true, allowRecheck = true) }
    }

    private fun executeMemoryInputStep(step: PointStore.MemoryStep, text: String, isTopic: Boolean) {
        if (text.isBlank()) {
            memoryFailure(if (isTopic) "SEARCH_INPUT_FAILED" else "MEMORY_INPUT_FAILED", step, "配置内容为空。", "请先填写配置内容后再按记忆执行。")
            return
        }
        val root = rootInActiveWindow ?: run {
            memoryFailure("MEMORY_WRONG_FOREGROUND", step, "拿不到当前窗口。", "请打开 $memoryReplayPlatform 后重试。")
            return
        }
        val input = if (isTopic) findSearchBox(root, memoryReplayPlatform) else if (step.role == PointStore.ROLE_CAPTION_INPUT) findCaptionInput(root) else findEditableCommentBox(root)
        if (input == null) {
            memoryFailure(if (isTopic) "SEARCH_BOX_NOT_FOUND" else "MEMORY_INPUT_NOT_FOUND", step, "没有找到可输入的输入框。", "请重新记忆输入框标点，或手动点输入框打开键盘后重试。")
            return
        }
        clickNode(input)
        input.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        handler.postDelayed({
            if (!memoryReplayRunning) return@postDelayed
            val freshRoot = rootInActiveWindow
            val freshInput = (if (isTopic) {
                freshRoot?.let { findSearchBox(it, memoryReplayPlatform) }
            } else if (step.role == PointStore.ROLE_CAPTION_INPUT) {
                freshRoot?.let { findCaptionInput(it) }
            } else {
                freshRoot?.let { findEditableCommentBox(it) }
            }) ?: input
            val ok = if (isTopic) {
                searchPlatform = memoryReplayPlatform
                searchTopic = text
                fillSearchText(freshInput, text).first
            } else {
                fillCommentText(freshInput, text, text.take(12))
            }
            val after = captureMemorySnapshot()
            val verified = ok && (if (isTopic) after.editableText.contains(text) else inputMatchesComment(after.editableText, text))
            TaskStore.appendLog(this, "记忆标点 #${step.markerNumber} 输入验证：键盘聚焦后输入验证=$verified 期望=${step.expectedTransition} after=${snapshotSummary(after)}")
            if (verified) {
                if (memoryReplayContext == PointStore.CONTEXT_COMMENT) memoryReplayBaselineOutside = after.outsideProbeCount
                advanceMemoryReplay()
            } else {
                memoryFailure(if (isTopic) "SEARCH_INPUT_FAILED" else "MEMORY_INPUT_FAILED", step, "输入框已聚焦，但文本设置/粘贴失败或文本不匹配。", "请重新记忆输入标点，或手动输入后重试。")
            }
        }, 900L)
    }

    private fun executeMemoryRecordLinkStep(step: PointStore.MemoryStep) {
        val inputs = TaskStore.loadResearchInputs(this).copy(platform = memoryReplayPlatform, topic = memoryReplayTopic)
        val root = rootInActiveWindow ?: run {
            memoryFailure("SEARCH_WRONG_FOREGROUND", step, "拿不到当前窗口。", "请打开 $memoryReplayPlatform 结果页后重试。")
            return
        }
        val link = LinkResolver.extractResearchLink(memoryReplayPlatform, treeText(root))
        recordCurrentResearchLinkInternal(inputs)
        if (link.isNullOrBlank()) {
            memoryFailure("SEARCH_LINK_NOT_EXPOSED", step, "当前页没有暴露 URL 或平台 ID；已保存待补链接，不编造 URL。", "请打开分享/复制链接页面，或手动补链接后重试。")
            return
        }
        TaskStore.appendLog(this, "记忆标点 #${step.markerNumber} 记录链接成功：$link")
        advanceMemoryReplay()
    }

    private fun executeMemoryVerifyStep(step: PointStore.MemoryStep) {
        val after = captureMemorySnapshot()
        val ok = when (step.actionType) {
            PointStore.ACTION_VERIFY_RESULTS -> {
                val info = PlatformRegistry.find(memoryReplayPlatform)
                val root = rootInActiveWindow
                info != null && root != null && verifiedSearchResults(root, info)
            }
            PointStore.ACTION_VERIFY_SEND_SUCCESS -> sendSuccessVerified(memoryReplayBaselineOutside, after, memoryReplayComment)
            PointStore.ACTION_VERIFY_PUBLISH_SUCCESS -> publishSuccessCount(after.allText) > memoryReplayBaselinePublishSuccess
            else -> verifyMemoryTransition(step, after, after, memoryConfiguredTextForReplay())
        }
        if (ok) {
            advanceMemoryReplay()
        } else {
            val category = when (step.actionType) {
                PointStore.ACTION_VERIFY_RESULTS -> if (hasNoResultsText(after.allText)) "SEARCH_NO_RESULTS" else "SEARCH_SUBMIT_FAILED"
                PointStore.ACTION_VERIFY_SEND_SUCCESS -> "MEMORY_SEND_SUCCESS_NOT_VERIFIED"
                PointStore.ACTION_VERIFY_PUBLISH_SUCCESS -> "MEMORY_PUBLISH_SUCCESS_NOT_VERIFIED"
                else -> "MEMORY_TRANSITION_FAILED"
            }
            memoryFailure(category, step, "没有验证到期望状态：${step.expectedTransition}", "请停在正确页面后重试，或重新记忆这个标点。")
        }
    }

    private fun finishMemoryReplay() {
        val after = captureMemorySnapshot()
        val ok = when (memoryReplayContext) {
            PointStore.CONTEXT_TOPIC_SEARCH -> {
                val info = PlatformRegistry.find(memoryReplayPlatform)
                val root = rootInActiveWindow
                memoryReplayResultsVerified || memoryReplayLinkRecorded || (info != null && root != null && verifiedSearchResults(root, info))
            }
            PointStore.CONTEXT_VIDEO_PUBLISH -> publishSuccessCount(after.allText) > memoryReplayBaselinePublishSuccess
            else -> sendSuccessVerified(memoryReplayBaselineOutside, after, memoryReplayComment)
        }
        if (!ok) {
            val category = when (memoryReplayContext) {
                PointStore.CONTEXT_TOPIC_SEARCH -> if (hasNoResultsText(after.allText)) "SEARCH_NO_RESULTS" else "SEARCH_SUBMIT_FAILED"
                PointStore.CONTEXT_VIDEO_PUBLISH -> "MEMORY_PUBLISH_SUCCESS_NOT_VERIFIED"
                else -> "MEMORY_SEND_SUCCESS_NOT_VERIFIED"
            }
            val cause = when (memoryReplayContext) {
                PointStore.CONTEXT_TOPIC_SEARCH -> "记忆标点已执行完，但没有验证到期望包名前台和结果状态/结果卡片。"
                PointStore.CONTEXT_VIDEO_PUBLISH -> "记忆标点已执行完，但没有验证到发布成功状态新出现；点发布本身不算成功。"
                else -> "记忆标点已执行完，但没有验证到发送成功；键盘关闭本身不算成功。"
            }
            memoryFailure(category, memoryReplaySteps.lastOrNull(), cause, "请停在正确页面后重试，或重新记忆失败标点。")
            return
        }
        memoryReplayRunning = false
        memorySuccessUnlocked = true
        memorySuccessGateText = "成功门控：已验证成功，成功后解锁下一链接/下一动作；下一动作仍需用户确认，不自动跑队列。"
        if (memoryReplayContext == PointStore.CONTEXT_COMMENT && currentTargetKey.isNotBlank()) {
            TaskStore.recordCommentedTarget(this, currentTargetKey)
        }
        lastStatus = when (memoryReplayContext) {
            PointStore.CONTEXT_TOPIC_SEARCH -> "记忆执行成功：结果页已验证；成功后解锁下一动作，需用户确认后继续。"
            PointStore.CONTEXT_VIDEO_PUBLISH -> "记忆执行成功：发布成功已验证；成功后解锁下一动作，需用户确认后继续。"
            else -> "记忆执行成功：发送成功已验证；成功后解锁下一链接，需用户确认后继续。"
        }
        TaskStore.appendLog(this, lastStatus)
        showMemoryPanel(memoryReplayPlatform, memoryReplayContext)
    }

    private fun startSearchAssistInternal(platform: String, topic: String, quantity: Int) {
        val info = platformInfoOrFail(platform) ?: return
        val pkg = info.packageName
        val launch = packageManager.getLaunchIntentForPackage(pkg)
        if (launch == null) {
            val message = searchFailureMessage(
                category = "SEARCH_APP_NOT_INSTALLED",
                step = "检查 App",
                platform = info.label,
                expectedPackage = pkg,
                actualPackage = currentForegroundPackage(),
                cause = "手机没装 ${info.label}，需要下载/安装所选 App；这不是搜索框缺失。",
                nextStep = "下载/安装 ${info.label} 并登录后重试；已停止，不回退其他平台或浏览器。"
            )
            lastStatus = message
            TaskStore.appendLog(this, message)
            showInterventionPanel(message, pauseAutomation = false)
            return
        }
        searchRunning = true
        searchPlatform = info.label
        searchPackage = pkg
        searchTopic = topic
        searchCandidateCap = quantity.coerceIn(1, 100)
        searchSessionKeys = linkedSetOf()
        searchStage = 0
        searchAttempts = 0
        searchInputVerified = false
        searchSubmitted = false
        expectedPlatform = info.label
        expectedPackage = pkg
        pausedForHuman = false
        showMiniOverlay()
        lastStatus = "搜索辅助开始：打开 ${info.label}（$pkg）搜索“$topic”，候选确认上限 $searchCandidateCap 条；停在结果页，不自动评论。"
        TaskStore.appendLog(this, lastStatus)
        try {
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(launch)
            scheduleSearchStep(2500L)
        } catch (e: Exception) {
            failSearchCategory(
                category = "SEARCH_APP_OPEN_FAILED",
                step = "打开 App",
                info = info,
                actualPackage = currentForegroundPackage(),
                cause = "启动 ${info.label} 失败：${e.javaClass.simpleName}: ${e.message}",
                nextStep = "请手动打开 ${info.label} 后重试；已停止，不回退其他平台或浏览器。"
            )
        }
    }

    private fun startResearchSearchInternal(inputs: TaskStore.ResearchInputs) {
        val info = platformInfoOrFail(inputs.platform) ?: return
        researchInputs = inputs.copy(platform = info.label, limit = inputs.limit.coerceIn(1, 100))
        researchMode = true
        TaskStore.appendLog(this, "话题找素材开始：${PlatformRegistry.routeSummary(info.label)}，话题=“${researchInputs.topic}”，类型=${researchInputs.contentType}，排序=${researchInputs.sortPreference}，采集上限=${researchInputs.limit}；只采集链接清单，不自动评论。")
        startSearchAssistInternal(info.label, researchInputs.topic, researchInputs.limit)
        if (!searchRunning) researchMode = false
    }

    private fun failSearch(reason: String) {
        searchRunning = false
        lastStatus = reason
        saveCurrentErrorReport(this, reason, "")
        TaskStore.appendLog(this, reason)
        showInterventionPanel(reason, pauseAutomation = false)
    }

    private fun fillSearchText(input: AccessibilityNodeInfo, topic: String): Pair<Boolean, String> {
        if (setText(input, topic)) {
            val fresh = rootInActiveWindow?.let { findSearchBox(it, searchPlatform) } ?: input
            val actual = fresh.text?.toString() ?: ""
            if (actual.contains(topic)) return true to actual
        }
        val fresh = rootInActiveWindow?.let { findSearchBox(it, searchPlatform) } ?: input
        val pasted = pasteText(fresh, topic, topic)
        val after = rootInActiveWindow?.let { findSearchBox(it, searchPlatform) } ?: fresh
        val actual = after.text?.toString() ?: ""
        return (pasted && actual.contains(topic)) to actual
    }

    private fun trySearchStep() {
        if (!searchRunning || pausedForHuman || semanticTapInProgress) return
        val info = PlatformRegistry.find(searchPlatform)
        if (info == null) {
            failSearchCategory(
                category = "SEARCH_UNSUPPORTED_PLATFORM_MODE",
                step = "平台校验",
                info = null,
                actualPackage = currentForegroundPackage(),
                cause = "未内置平台：$searchPlatform",
                nextStep = "请选择内置平台后重试；已停止，不回退其他平台或浏览器。"
            )
            return
        }
        val root = rootInActiveWindow ?: run {
            searchAttempts++
            if (searchAttempts >= 5) {
                failSearchCategory(
                    category = "SEARCH_WRONG_FOREGROUND",
                    step = "验证前台 App",
                    info = info,
                    actualPackage = "未知",
                    cause = "超时后拿不到当前窗口，无法验证所选 App 已到前台。",
                    nextStep = "请手动打开 ${searchPlatform} 后重试；已停止，不回退其他平台或浏览器。"
                )
            } else scheduleSearchStep(2000L)
            return
        }
        val pkg = root.packageName?.toString() ?: ""
        if (pkg in browserPackages) {
            failSearchCategory(
                category = "SEARCH_WRONG_FOREGROUND",
                step = "验证前台 App",
                info = info,
                actualPackage = pkg,
                cause = "浏览器在前台，已停止，不用浏览器页面状态作证明。",
                nextStep = "请打开 ${searchPlatform} App 后重试；不要用浏览器打开搜索。"
            )
            return
        }
        if (pkg != searchPackage) {
            searchAttempts++
            TaskStore.appendLog(this, "搜索辅助验证窗口：期望前台包名=$searchPackage，实际前台包名=$pkg（第 $searchAttempts 次）")
            if (searchAttempts >= 5) {
                failSearchCategory(
                    category = "SEARCH_WRONG_FOREGROUND",
                    step = "验证前台 App",
                    info = info,
                    actualPackage = pkg,
                    cause = "超时后 $searchPlatform 仍未到前台。",
                    nextStep = "请确认 ${searchPlatform} 已安装并手动打开到前台后重试；已停止，不回退其他平台或浏览器。"
                )
            } else scheduleSearchStep(2000L)
            return
        }
        val allText = treeText(root)
        val blockCategory = loginOrSecurityCategory(allText)
        if (blockCategory != null && !verifiedSearchResults(root, info)) {
            failSearchCategory(
                category = blockCategory,
                step = "验证登录/安全状态",
                info = info,
                actualPackage = pkg,
                cause = if (blockCategory == "SEARCH_CAPTCHA_OR_SECURITY") "$searchPlatform 出现验证码或安全检查。" else "$searchPlatform 需要登录后才能继续搜索。",
                nextStep = loginOrSecurityNextStep(blockCategory)
            )
            return
        }
        if (hasNoResultsText(allText) && searchSubmitted) {
            failSearchCategory(
                category = "SEARCH_NO_RESULTS",
                step = "验证结果页",
                info = info,
                actualPackage = pkg,
                cause = "已进入搜索结果页，但页面提示没有结果或没有可见结果卡片。",
                nextStep = "请换一个话题，或手动调整筛选后重试。"
            )
            return
        }
        when (searchStage) {
            0 -> {
                val input = findSearchBox(root, searchPlatform)
                if (input != null) {
                    clickNode(input)
                    input.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                    handler.postDelayed({
                        val fresh = rootInActiveWindow?.let { findSearchBox(it, searchPlatform) } ?: input
                        val fill = fillSearchText(fresh, searchTopic)
                        if (fill.first) {
                            searchInputVerified = true
                            searchStage = 1
                            searchAttempts = 0
                            TaskStore.appendLog(this, "搜索框已填入话题：$searchTopic，准备提交搜索")
                            scheduleSearchStep(900L)
                        } else {
                            searchAttempts++
                            if (searchAttempts >= 4) {
                                failSearchCategory(
                                    category = "SEARCH_INPUT_FAILED",
                                    step = "输入话题",
                                    info = info,
                                    actualPackage = currentForegroundPackage(),
                                    cause = "搜索框已找到，但文本设置/粘贴失败或文本不匹配；期望话题=“$searchTopic”，实际文本=“${fill.second.take(60)}”。",
                                    nextStep = "请先同步识别该平台搜索框（SEARCH_BOX，平台=$searchPlatform，期望包名=$searchPackage），或手动输入话题后重试。"
                                )
                            } else scheduleSearchStep(1500L)
                        }
                    }, 700L)
                    return
                }
                val point = PointStore.loadSemantic(this, searchPlatform, PointStore.ROLE_SEARCH_BOX)
                if (point != null) {
                    executeSemanticPoint(searchPlatform, PointStore.ROLE_SEARCH_BOX, "搜索框", searchTopic, "") { _, transitionOk, msg ->
                        if (transitionOk) scheduleSearchStep(800L) else {
                            searchAttempts++
                            if (searchAttempts >= 3) {
                                failSearchCategory(
                                    category = "SEARCH_BOX_NOT_FOUND",
                                    step = "找搜索框",
                                    info = info,
                                    actualPackage = currentForegroundPackage(),
                                    cause = "正确 App 已在前台，但搜索框语义点位没有产生期望转换。$msg",
                                    nextStep = "请先同步识别该平台搜索框（SEARCH_BOX，平台=$searchPlatform，期望包名=$searchPackage）。"
                                )
                            } else scheduleSearchStep(1500L)
                        }
                    }
                    return
                }
                val entry = findSearchEntry(root, searchPlatform)
                if (entry != null) {
                    if (clickNode(entry)) {
                        TaskStore.appendLog(this, "搜索框：已点搜索入口，等待搜索输入框出现")
                        scheduleSearchStep(1200L)
                    } else {
                        tapNodeCenter(entry, "搜索框") { ok ->
                            if (ok) scheduleSearchStep(1200L) else {
                                searchAttempts++
                                if (searchAttempts >= 3) {
                                    failSearchCategory(
                                        category = "SEARCH_BOX_NOT_FOUND",
                                        step = "找搜索框",
                                        info = info,
                                        actualPackage = currentForegroundPackage(),
                                        cause = "正确 App 已在前台，但搜索入口点击后没有出现可用搜索框。",
                                        nextStep = "请先同步识别该平台搜索框（SEARCH_BOX，平台=$searchPlatform，期望包名=$searchPackage）。"
                                    )
                                } else scheduleSearchStep(1500L)
                            }
                        }
                    }
                    return
                }
                searchAttempts++
                if (searchAttempts >= 4) {
                    failSearchCategory(
                        category = "SEARCH_BOX_NOT_FOUND",
                        step = "找搜索框",
                        info = info,
                        actualPackage = pkg,
                        cause = "正确 App 已在前台，但没有找到搜索入口或搜索输入框；这不是未安装。",
                        nextStep = "请先同步识别该平台搜索框（SEARCH_BOX，平台=$searchPlatform，期望包名=$searchPackage）；已停止，不回退其他平台或浏览器。"
                    )
                } else scheduleSearchStep(2000L)
            }
            1 -> {
                val input = findSearchBox(root, searchPlatform)
                val submit = findSearchSubmit(root, input, searchPlatform)
                if (submit != null) {
                    if (clickNode(submit)) {
                        searchSubmitted = true
                        searchStage = 2
                        TaskStore.appendLog(this, "搜索提交：已点搜索提交控件，等待结果页验证")
                        scheduleSearchStep(1600L)
                    } else {
                        tapNodeCenter(submit, "搜索提交") { ok ->
                            if (ok) {
                                searchSubmitted = true
                                searchStage = 2
                                scheduleSearchStep(1600L)
                            } else {
                                searchAttempts++
                                if (searchAttempts >= 3) {
                                    failSearchCategory(
                                        category = "SEARCH_SUBMIT_FAILED",
                                        step = "提交搜索",
                                        info = info,
                                        actualPackage = currentForegroundPackage(),
                                        cause = "话题已输入，但搜索提交点击没有触发结果转换。",
                                        nextStep = "请手动点搜索提交后重试，或同步识别搜索提交点位。"
                                    )
                                } else scheduleSearchStep(1500L)
                            }
                        }
                    }
                    return
                }
                val point = PointStore.loadSemantic(this, searchPlatform, PointStore.ROLE_SEARCH_SUBMIT)
                if (point != null) {
                    executeSemanticPoint(searchPlatform, PointStore.ROLE_SEARCH_SUBMIT, "搜索提交", searchTopic, "") { gestureOk, transitionOk, msg ->
                        if (gestureOk) {
                            searchSubmitted = true
                            searchStage = 2
                            scheduleSearchStep(1200L)
                        } else if (!transitionOk) {
                            searchAttempts++
                            if (searchAttempts >= 3) {
                                failSearchCategory(
                                    category = "SEARCH_SUBMIT_FAILED",
                                    step = "提交搜索",
                                    info = info,
                                    actualPackage = currentForegroundPackage(),
                                    cause = "话题已输入，但搜索提交语义点位没有产生结果转换。$msg",
                                    nextStep = "请手动点搜索提交后重试，或同步识别搜索提交点位。"
                                )
                            } else scheduleSearchStep(1500L)
                        }
                    }
                    return
                }
                if (input != null && input.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)) {
                    searchSubmitted = true
                    searchStage = 2
                    TaskStore.appendLog(this, "搜索提交：已用键盘回车提交，等待结果页验证")
                    scheduleSearchStep(1600L)
                    return
                }
                searchAttempts++
                if (searchAttempts >= 4) {
                    failSearchCategory(
                        category = "SEARCH_SUBMIT_FAILED",
                        step = "提交搜索",
                        info = info,
                        actualPackage = pkg,
                        cause = "话题已输入（输入验证=$searchInputVerified），但没有找到搜索提交控件或回车没有触发结果转换。",
                        nextStep = "请手动点搜索提交后重试，或同步识别搜索提交点位；已停止，不回退其他平台或浏览器。"
                    )
                } else scheduleSearchStep(1500L)
            }
            else -> {
                val snapshot = captureWindowSnapshot(searchTopic, "")
                if (verifiedSearchResults(root, info)) {
                    searchRunning = false
                    lastStatus = if (researchMode) {
                        "话题找素材已停在结果页：话题“$searchTopic”，已验证 ${info.label}（${info.packageName}）前台和结果卡片/结果状态；请手动滑动后点“采集当前可见”；只采集链接清单，不自动评论。"
                    } else {
                        "搜索辅助已停在结果页：话题“$searchTopic”，已验证 ${info.label}（${info.packageName}）前台和结果卡片/结果状态；候选确认上限 $searchCandidateCap 条。请手动选择一条视频，确认后再点“评论这一条”。"
                    }
                    TaskStore.appendLog(this, if (researchMode) "话题找素材停在结果页：${snapshotSummary(snapshot)}" else "搜索辅助停在结果页：${snapshotSummary(snapshot)}")
                    researchMode = false
                    showMiniOverlay()
                } else {
                    searchAttempts++
                    TaskStore.appendLog(this, "搜索辅助验证结果页：还没验证到结果卡片/结果状态（第 $searchAttempts 次）${snapshotSummary(snapshot)}")
                    if (searchAttempts >= 5) {
                        failSearchCategory(
                            category = "SEARCH_SUBMIT_FAILED",
                            step = "验证结果页",
                            info = info,
                            actualPackage = pkg,
                            cause = "话题已输入并提交（输入验证=$searchInputVerified，提交=$searchSubmitted），但没有验证到结果卡片或结果状态转换。",
                            nextStep = "请确认已停在 ${searchPlatform} 搜索结果页；若页面提示无结果，请换话题重试。"
                        )
                    } else scheduleSearchStep(1800L)
                }
            }
        }
    }

    private fun verifyResearchForeground(info: PlatformRegistry.PlatformInfo, action: String): AccessibilityNodeInfo? {
        val root = rootInActiveWindow
        if (root == null) {
            researchFailure(
                category = "SEARCH_WRONG_FOREGROUND",
                step = action,
                info = info,
                actualPackage = "未知",
                cause = "拿不到当前窗口，无法验证所选 App 已到前台。",
                nextStep = "请打开 ${info.label} 搜索结果页后重试。"
            )
            return null
        }
        val pkg = root.packageName?.toString() ?: ""
        if (pkg in browserPackages) {
            researchFailure(
                category = "SEARCH_WRONG_FOREGROUND",
                step = action,
                info = info,
                actualPackage = pkg,
                cause = "浏览器在前台，已停止，不用浏览器页面采集。",
                nextStep = "请打开 ${info.label} App 搜索结果页后重试。"
            )
            return null
        }
        if (pkg != info.packageName) {
            researchFailure(
                category = "SEARCH_WRONG_FOREGROUND",
                step = action,
                info = info,
                actualPackage = pkg.ifBlank { "未知" },
                cause = "当前前台不是所选 App。",
                nextStep = "请先打开 ${info.label} 搜索结果页后重试。"
            )
            return null
        }
        val allText = treeText(root)
        val blockCategory = loginOrSecurityCategory(allText)
        if (blockCategory != null) {
            researchFailure(
                category = blockCategory,
                step = action,
                info = info,
                actualPackage = pkg,
                cause = if (blockCategory == "SEARCH_CAPTCHA_OR_SECURITY") "${info.label} 出现验证码或安全检查，已停止采集。" else "${info.label} 需要登录后才能继续采集。",
                nextStep = loginOrSecurityNextStep(blockCategory)
            )
            return null
        }
        return root
    }

    private fun collectVisibleResearchInternal(inputs: TaskStore.ResearchInputs) {
        val info = platformInfoOrFail(inputs.platform) ?: return
        researchInputs = inputs.copy(platform = info.label, limit = inputs.limit.coerceIn(1, 100))
        val root = verifyResearchForeground(info, "采集当前可见") ?: return
        val cards = extractResearchCards(root)
        val items = cards.mapNotNull { researchItemFromCard(info, researchInputs, it) }
        if (items.isEmpty()) {
            researchFailure(
                category = "SEARCH_COLLECT_NO_VISIBLE_CARDS",
                step = "采集当前可见",
                info = info,
                actualPackage = root.packageName?.toString() ?: info.packageName,
                cause = "当前可见区域没有识别到素材卡片。",
                nextStep = "请确认已停在 ${info.label} 搜索结果页，或手动滑动后再次点“采集当前可见”。"
            )
            return
        }
        val merge = TaskStore.addResearchItems(this, items, researchInputs)
        val top = merge.items.take(3).joinToString("；") { "${it.title.take(24)}（${it.scoreReason}）" }
        lastStatus = "话题找素材采集完成：新增 ${merge.added}，去重 ${merge.deduped}，当前清单 ${merge.items.size}；请手动滑动后再次点“采集当前可见”。"
        TaskStore.appendLog(this, "话题找素材采集：平台=${info.label} 话题=${researchInputs.topic} 新增=${merge.added} 去重=${merge.deduped} 当前清单=${merge.items.size} 排序=${researchInputs.sortPreference} 高流量/新发 Top=$top")
        showMiniOverlay()
    }

    private fun recordCurrentResearchLinkInternal(inputs: TaskStore.ResearchInputs) {
        val info = platformInfoOrFail(inputs.platform) ?: return
        researchInputs = inputs.copy(platform = info.label, limit = inputs.limit.coerceIn(1, 100))
        val root = verifyResearchForeground(info, "记录当前链接") ?: return
        val entries = collectResearchTextEntries(root)
        val texts = entries.map { it.text }.distinct()
        val combined = (treeText(root) + " " + texts.joinToString(" ")).trim()
        val link = LinkResolver.extractResearchLink(info.label, combined)
        val title = chooseResearchTitle(texts, researchInputs.topic).ifBlank { "当前页面素材" }
        val author = extractResearchAuthor(texts, combined, title)
        val metric = parseResearchMetric(combined, info)
        val time = parseResearchTime(combined, info)
        val contentType = classifyResearchContentType(combined, info)
        val score = researchScore(metric.first, time.first, researchInputs.sortPreference)
        val dedupeKey = if (!link.isNullOrBlank()) {
            "${info.label}|$link"
        } else {
            "${info.label}|${normalizedKeyPart(title)}|${normalizedKeyPart(author)}|${metric.first / 1000}"
        }
        val item = TaskStore.ResearchItem(
            platform = info.label,
            topic = researchInputs.topic,
            title = title,
            author = author,
            metricsText = metric.second,
            metricScore = metric.first,
            timeText = time.second,
            newnessScore = time.first,
            score = score.first,
            scoreReason = score.second,
            contentType = contentType,
            link = link ?: "",
            status = if (link.isNullOrBlank()) "待补链接" else "已识别链接",
            dedupeKey = dedupeKey,
            capturedAt = System.currentTimeMillis()
        )
        val merge = TaskStore.upsertResearchItem(this, item, researchInputs)
        if (link.isNullOrBlank()) {
            val message = searchFailureMessage(
                category = "SEARCH_LINK_NOT_EXPOSED",
                step = "记录当前链接",
                platform = info.label,
                expectedPackage = info.packageName,
                actualPackage = root.packageName?.toString() ?: info.packageName,
                cause = "当前页已识别到素材，但没有暴露 URL 或平台 ID；已保存为待补链接，不编造 URL。当前清单 ${merge.items.size} 条。",
                nextStep = "请打开分享/复制链接页面，或手动补链接后重试。"
            )
            lastStatus = message
            TaskStore.appendLog(this, message)
        } else {
            lastStatus = "记录当前链接：已识别链接 $link；当前清单 ${merge.items.size} 条。"
        }
        TaskStore.appendLog(this, "话题找素材记录当前链接：平台=${info.label} 标题=${title.take(40)} 作者=${author.ifBlank { "未知" }} 状态=${item.status} 链接=${link ?: "待补链接"} 新增=${merge.added} 去重=${merge.deduped}")
        showMiniOverlay()
    }

    private fun collectPublicResearchInternal(inputs: TaskStore.ResearchInputs) {
        val info = platformInfoOrFail(inputs.platform) ?: return
        researchInputs = inputs.copy(platform = info.label, limit = inputs.limit.coerceIn(1, 100), collectionMode = "公开网页")
        if (!info.publicWebSupported) {
            researchFailure(
                category = "SEARCH_UNSUPPORTED_PLATFORM_MODE",
                step = "公开网页采集",
                info = info,
                actualPackage = currentForegroundPackage(),
                cause = info.publicWebReason,
                nextStep = "请使用 App内搜索，并确保 ${info.packageName} 已安装登录。"
            )
            return
        }
        lastStatus = "公开网页采集中：${info.label} 只采集公开可见结果，可能不完整；不用于评论有效性证明。"
        TaskStore.appendLog(this, lastStatus)
        Thread {
            val result = runCatching { collectYouTubePublicResearch(info, researchInputs) }
            handler.post {
                result.onSuccess { items ->
                    if (items.isEmpty()) {
                        researchFailure(
                            category = "SEARCH_NO_RESULTS",
                            step = "公开网页采集",
                            info = info,
                            actualPackage = currentForegroundPackage(),
                            cause = "公开网页没有解析到公开可见视频；公开网页结果可能不完整。",
                            nextStep = "请改用 App内搜索，并确保 ${info.packageName} 已安装登录。"
                        )
                    } else {
                        val merge = TaskStore.addResearchItems(this, items, researchInputs)
                        lastStatus = "公开网页采集完成：新增 ${merge.added}，去重 ${merge.deduped}，当前清单 ${merge.items.size}；公开网页结果可能不完整。"
                        TaskStore.appendLog(this, "话题找素材公开网页采集：平台=${info.label} 话题=${researchInputs.topic} 新增=${merge.added} 去重=${merge.deduped} 当前清单=${merge.items.size}；只采集公开可见链接，不自动评论。")
                        showMiniOverlay()
                    }
                }.onFailure { e ->
                    researchFailure(
                        category = "SEARCH_UNSUPPORTED_PLATFORM_MODE",
                        step = "公开网页采集",
                        info = info,
                        actualPackage = currentForegroundPackage(),
                        cause = "公开网页模式本次不可用：${e.javaClass.simpleName}: ${e.message}",
                        nextStep = "请改用 App内搜索，并确保 ${info.packageName} 已安装登录。"
                    )
                }
            }
        }.start()
    }

    private fun collectYouTubePublicResearch(info: PlatformRegistry.PlatformInfo, inputs: TaskStore.ResearchInputs): List<TaskStore.ResearchItem> {
        val query = URLEncoder.encode(inputs.topic, "UTF-8")
        val url = URL("https://www.youtube.com/results?search_query=$query")
        val conn = url.openConnection() as HttpURLConnection
        conn.connectTimeout = 10000
        conn.readTimeout = 10000
        conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36")
        conn.setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
        val html = conn.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
            val sb = StringBuilder()
            val buf = CharArray(8192)
            while (true) {
                val n = reader.read(buf)
                if (n <= 0) break
                sb.append(buf, 0, n)
                if (sb.length > 2_000_000) break
            }
            sb.toString()
        }
        conn.disconnect()
        val jsonText = extractYouTubeInitialData(html) ?: return emptyList()
        val root = JSONObject(jsonText)
        val renderers = mutableListOf<JSONObject>()
        collectYouTubeVideoRenderers(root, renderers)
        val items = mutableListOf<TaskStore.ResearchItem>()
        for (renderer in renderers) {
            val videoId = renderer.optString("videoId", "").trim()
            if (videoId.isBlank()) continue
            val title = youtubeRunsText(renderer.optJSONObject("title")).ifBlank { "YouTube 公开视频" }
            val author = youtubeRunsText(renderer.optJSONObject("ownerText"))
            val viewText = renderer.optJSONObject("viewCountText")?.optString("simpleText", "") ?: ""
            val published = renderer.optJSONObject("publishedTimeText")?.optString("simpleText", "") ?: ""
            val length = renderer.optJSONObject("lengthText")?.optString("simpleText", "") ?: ""
            val combined = listOf(title, author, viewText, published, length).joinToString(" ")
            val metric = parseResearchMetric(combined, info)
            val time = parseResearchTime(combined, info)
            val score = researchScore(metric.first, time.first, inputs.sortPreference)
            val link = "https://www.youtube.com/watch?v=$videoId"
            items.add(
                TaskStore.ResearchItem(
                    platform = info.label,
                    topic = inputs.topic,
                    title = title.take(90),
                    author = author,
                    metricsText = metric.second.ifBlank { viewText },
                    metricScore = metric.first,
                    timeText = time.second.ifBlank { published },
                    newnessScore = time.first,
                    score = score.first,
                    scoreReason = score.second,
                    contentType = "视频",
                    link = link,
                    status = "公开网页已识别链接",
                    dedupeKey = "${info.label}|$link",
                    capturedAt = System.currentTimeMillis()
                )
            )
            if (items.size >= inputs.limit) break
        }
        return items
    }

    private fun extractYouTubeInitialData(html: String): String? {
        val markers = listOf("var ytInitialData = ", "ytInitialData = ", "\"ytInitialData\":")
        for (marker in markers) {
            val start = html.indexOf(marker)
            if (start < 0) continue
            val jsonStart = html.indexOf('{', start)
            if (jsonStart < 0) continue
            var depth = 0
            var inString = false
            var escaped = false
            for (i in jsonStart until html.length) {
                val ch = html[i]
                if (escaped) {
                    escaped = false
                    continue
                }
                if (ch == '\\') {
                    escaped = true
                    continue
                }
                if (ch == '"') inString = !inString
                if (!inString) {
                    if (ch == '{') depth++
                    if (ch == '}') {
                        depth--
                        if (depth == 0) return html.substring(jsonStart, i + 1)
                    }
                }
            }
        }
        return null
    }

    private fun collectYouTubeVideoRenderers(value: Any?, out: MutableList<JSONObject>) {
        when (value) {
            is JSONObject -> {
                value.optJSONObject("videoRenderer")?.let { out.add(it) }
                val keys = value.keys()
                while (keys.hasNext()) {
                    collectYouTubeVideoRenderers(value.opt(keys.next()), out)
                }
            }
            is JSONArray -> {
                for (i in 0 until value.length()) collectYouTubeVideoRenderers(value.opt(i), out)
            }
        }
    }

    private fun youtubeRunsText(obj: JSONObject?): String {
        if (obj == null) return ""
        obj.optString("simpleText", "").takeIf { it.isNotBlank() }?.let { return it }
        val runs = obj.optJSONArray("runs") ?: return ""
        val sb = StringBuilder()
        for (i in 0 until runs.length()) {
            sb.append(runs.optJSONObject(i)?.optString("text", "") ?: "")
        }
        return sb.toString().trim()
    }

    private fun collectResearchTextEntries(root: AccessibilityNodeInfo): List<ResearchTextEntry> {
        val dm = resources.displayMetrics
        val out = mutableListOf<ResearchTextEntry>()
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0
        while (queue.isNotEmpty() && visited < 700) {
            val node = queue.removeFirst()
            visited++
            val raw = listOf(
                node.text?.toString() ?: "",
                node.contentDescription?.toString() ?: "",
                node.hintText?.toString() ?: ""
            ).joinToString(" ")
            val text = normalizedText(raw)
            val b = nodeBounds(node)
            if (text.length >= 2 && b.width() > 0 && b.height() > 0 &&
                b.centerX() in 0..dm.widthPixels && b.centerY() in 0..dm.heightPixels
            ) {
                out.add(ResearchTextEntry(Rect(b), text.take(180)))
            }
            for (i in 0 until node.childCount) node.getChild(i)?.let { queue.add(it) }
        }
        return out.distinctBy { "${it.bounds.flattenToString()}|${it.text}" }
    }

    private fun collectResearchCardRoots(root: AccessibilityNodeInfo): List<Rect> {
        val dm = resources.displayMetrics
        val boundsList = mutableListOf<Rect>()
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0
        while (queue.isNotEmpty() && visited < 700) {
            val node = queue.removeFirst()
            visited++
            if (node.isClickable) {
                val b = nodeBounds(node)
                val maxHeight = (dm.heightPixels * 0.62f).toInt()
                if (b.width() > dm.widthPixels * 0.30 && b.height() in 70..maxHeight &&
                    b.top >= 0 && b.bottom <= dm.heightPixels + 40
                ) {
                    boundsList.add(Rect(b))
                }
            }
            for (i in 0 until node.childCount) node.getChild(i)?.let { queue.add(it) }
        }
        val kept = mutableListOf<Rect>()
        for (b in boundsList.distinctBy { it.flattenToString() }.sortedByDescending { it.width() * it.height() }) {
            val overlapped = kept.any { old ->
                val inter = Rect()
                inter.setIntersect(old, b)
                val interArea = inter.width().coerceAtLeast(0) * inter.height().coerceAtLeast(0)
                val minArea = minOf(old.width() * old.height(), b.width() * b.height()).coerceAtLeast(1)
                interArea.toFloat() / minArea > 0.65f
            }
            if (!overlapped) kept.add(b)
        }
        return kept.sortedWith(compareBy<Rect> { it.top }.thenBy { it.left })
    }

    private fun extractResearchCards(root: AccessibilityNodeInfo): List<ResearchCard> {
        val entries = collectResearchTextEntries(root)
        val cards = mutableListOf<ResearchCard>()
        for (bounds in collectResearchCardRoots(root)) {
            val texts = entries.filter { e ->
                e.bounds.centerX() in (bounds.left - 12)..(bounds.right + 12) &&
                    e.bounds.centerY() in (bounds.top - 12)..(bounds.bottom + 12)
            }.map { it.text }.distinct()
            val combined = texts.joinToString(" ")
            if (texts.size >= 2 || combined.length >= 10) cards.add(ResearchCard(Rect(bounds), texts))
        }
        if (cards.size >= 2) return cards.distinctBy { it.texts.joinToString("|").take(180) }
        val sorted = entries.sortedWith(compareBy<ResearchTextEntry> { it.bounds.top }.thenBy { it.bounds.left })
        var i = 0
        while (i < sorted.size) {
            val startTop = sorted[i].bounds.top
            val band = mutableListOf<ResearchTextEntry>()
            var j = i
            while (j < sorted.size && sorted[j].bounds.top - startTop <= 300) {
                band.add(sorted[j])
                j++
            }
            val texts = band.map { it.text }.distinct()
            val combined = texts.joinToString(" ")
            if (combined.length >= 10) {
                val left = band.minOf { it.bounds.left }
                val top = band.minOf { it.bounds.top }
                val right = band.maxOf { it.bounds.right }
                val bottom = band.maxOf { it.bounds.bottom }
                cards.add(ResearchCard(Rect(left, top, right, bottom), texts))
            }
            i = if (j == i) i + 1 else j
        }
        return cards.distinctBy { it.texts.joinToString("|").take(180) }
    }

    private fun researchItemFromCard(
        info: PlatformRegistry.PlatformInfo,
        inputs: TaskStore.ResearchInputs,
        card: ResearchCard
    ): TaskStore.ResearchItem? {
        val texts = card.texts.map { normalizedText(it) }.filter { it.isNotBlank() }.distinct()
        val combined = texts.joinToString(" ")
        if (combined.length < 6 || isResearchChrome(combined, inputs.topic)) return null
        val metric = parseResearchMetric(combined, info)
        val time = parseResearchTime(combined, info)
        val contentType = classifyResearchContentType(combined, info)
        if (inputs.contentType == "视频" && contentType == "图文") return null
        if (inputs.contentType == "图文" && contentType == "视频") return null
        val title = chooseResearchTitle(texts, inputs.topic)
        if (title.isBlank()) return null
        val author = extractResearchAuthor(texts, combined, title)
        val link = LinkResolver.extractResearchLink(info.label, combined)
        val score = researchScore(metric.first, time.first, inputs.sortPreference)
        val dedupeKey = if (!link.isNullOrBlank()) {
            "${info.label}|$link"
        } else {
            "${info.label}|${normalizedKeyPart(title)}|${normalizedKeyPart(author)}|${metric.first / 1000}"
        }
        return TaskStore.ResearchItem(
            platform = info.label,
            topic = inputs.topic,
            title = title,
            author = author,
            metricsText = metric.second,
            metricScore = metric.first,
            timeText = time.second,
            newnessScore = time.first,
            score = score.first,
            scoreReason = score.second,
            contentType = contentType,
            link = link ?: "",
            status = if (link.isNullOrBlank()) "待补链接" else "已识别链接",
            dedupeKey = dedupeKey,
            capturedAt = System.currentTimeMillis()
        )
    }

    private fun isResearchChrome(text: String, topic: String): Boolean {
        val clean = normalizedText(text)
        if (clean.length < 6) return true
        val chrome = listOf("综合", "视频", "用户", "全部", "相关", "作品", "搜索结果", "Search", "Home", "Shorts", "Subscriptions")
        val withoutChrome = chrome.fold(clean) { acc, word -> acc.replace(word, "") }.trim()
        return withoutChrome.length < 4 || (topic.isNotBlank() && withoutChrome == topic)
    }

    private fun parseResearchMetric(text: String, info: PlatformRegistry.PlatformInfo): Pair<Long, String> {
        val labels = (info.metricHints + listOf("点赞", "赞", "喜欢", "评论", "分享", "收藏", "播放", "观看", "阅读", "转发", "弹幕", "投币", "likes", "like", "comments", "shares", "views", "view")).distinct()
        val labelPattern = labels.joinToString("|") { Regex.escape(it) }
        val regex = Regex("(?i)($labelPattern)?\\s*[:：]?\\s*(\\d+(?:\\.\\d+)?)(万|亿|k|w|m)?")
        var score = 0L
        val tokens = mutableListOf<String>()
        for (m in regex.findAll(text)) {
            val label = m.groupValues.getOrNull(1)?.trim().orEmpty()
            val suffix = m.groupValues.getOrNull(3)?.trim().orEmpty()
            if (label.isBlank() && suffix.isBlank()) continue
            val value = m.groupValues.getOrNull(2)?.toDoubleOrNull() ?: continue
            val multiplier = when (suffix.lowercase()) {
                "万" -> 10000.0
                "亿" -> 100000000.0
                "k", "w" -> 1000.0
                "m" -> 1000000.0
                else -> 1.0
            }
            val weight = when {
                label.contains("评论") || label.contains("comment", ignoreCase = true) -> 3.0
                label.contains("分享") || label.contains("share", ignoreCase = true) || label.contains("转发") -> 4.0
                label.contains("收藏") -> 2.0
                label.contains("播放") || label.contains("观看") || label.contains("view", ignoreCase = true) -> 0.2
                else -> 1.0
            }
            score += (value * multiplier * weight).toLong()
            tokens.add(m.value.trim())
            if (tokens.size >= 5) break
        }
        return score to tokens.distinct().joinToString(" · ")
    }

    private fun parseResearchTime(text: String, info: PlatformRegistry.PlatformInfo): Pair<Int, String> {
        val patterns: List<Pair<Regex, (MatchResult) -> Int>> = listOf(
            Regex("刚刚|just now", RegexOption.IGNORE_CASE) to { 100 },
            Regex("(\\d+)\\s*分钟前|(\\d+)\\s*minutes? ago", RegexOption.IGNORE_CASE) to { m ->
                val n = (m.groupValues.getOrNull(1)?.toIntOrNull() ?: m.groupValues.getOrNull(2)?.toIntOrNull() ?: 0)
                (100 - n / 10).coerceIn(55, 100)
            },
            Regex("(\\d+)\\s*小时前|(\\d+)\\s*hours? ago", RegexOption.IGNORE_CASE) to { m ->
                val n = (m.groupValues.getOrNull(1)?.toIntOrNull() ?: m.groupValues.getOrNull(2)?.toIntOrNull() ?: 0)
                (90 - n * 2).coerceIn(35, 90)
            },
            Regex("今天|today", RegexOption.IGNORE_CASE) to { 75 },
            Regex("昨天|yesterday", RegexOption.IGNORE_CASE) to { 60 },
            Regex("前天") to { 45 },
            Regex("(\\d+)\\s*天前|(\\d+)\\s*days? ago", RegexOption.IGNORE_CASE) to { m ->
                val n = (m.groupValues.getOrNull(1)?.toIntOrNull() ?: m.groupValues.getOrNull(2)?.toIntOrNull() ?: 0)
                (70 - n * 5).coerceIn(10, 70)
            },
            Regex("\\d{4}[-/]\\d{1,2}[-/]\\d{1,2}|\\d{1,2}月\\d{1,2}日") to { 30 }
        )
        for ((regex, scorer) in patterns) {
            val match = regex.find(text) ?: continue
            return scorer(match) to match.value.trim()
        }
        val hint = info.timeHints.firstOrNull { text.contains(it, ignoreCase = true) }
        return if (hint != null) 35 to hint else 10 to ""
    }

    private fun classifyResearchContentType(text: String, info: PlatformRegistry.PlatformInfo): String {
        val hasDuration = Regex("\\d{1,2}:\\d{2}").containsMatchIn(text)
        return when {
            listOf("图文", "图片", "笔记", "相册", "photo").any { text.contains(it, ignoreCase = true) } -> "图文"
            hasDuration || listOf("视频", "播放", "观看", "views", "view").any { text.contains(it, ignoreCase = true) } -> "视频"
            info.label == "小红书" -> "图文"
            info.label in listOf("抖音", "快手", "B站", "YouTube", "TikTok") -> "视频"
            else -> "未知"
        }
    }

    private fun chooseResearchTitle(texts: List<String>, topic: String): String {
        val chrome = listOf("综合", "视频", "用户", "全部", "相关", "作品", "搜索", "关注", "点赞", "评论", "分享", "收藏", "播放", "Search", "Home", "Shorts", "Subscriptions")
        val candidates = texts.map { normalizedText(it) }.filter { text ->
            text.length >= 4 &&
                !Regex("^[\\d.]+(万|亿|k|w|m)?$", RegexOption.IGNORE_CASE).matches(text) &&
                !Regex("^(刚刚|今天|昨天|前天|\\d+\\s*(分钟前|小时前|天前))$").matches(text) &&
                chrome.none { it == text } &&
                !(topic.isNotBlank() && text == topic)
        }
        return candidates.maxByOrNull { it.length }?.take(90) ?: ""
    }

    private fun extractResearchAuthor(texts: List<String>, combined: String, title: String): String {
        Regex("@([^\\s·|]{2,30})").find(combined)?.groupValues?.getOrNull(1)?.let { return it.trim() }
        val titleIndex = texts.indexOfFirst { normalizedText(it) == title }
        val start = if (titleIndex >= 0) titleIndex + 1 else 0
        for (i in start until texts.size) {
            val text = normalizedText(texts[i])
            if (text.length in 2..24 && text != title &&
                !Regex("^[\\d.]+(万|亿|k|w|m)?$", RegexOption.IGNORE_CASE).matches(text) &&
                !listOf("分钟前", "小时前", "昨天", "今天", "点赞", "评论", "分享", "收藏", "播放", "views", "likes").any { text.contains(it, ignoreCase = true) }
            ) {
                return text.removePrefix("@")
            }
        }
        return ""
    }

    private fun researchScore(metricScore: Long, newnessScore: Int, sortPreference: String): Pair<Double, String> {
        val traffic = if (metricScore <= 0) 0.0 else (kotlin.math.ln(metricScore.toDouble() + 1.0) / kotlin.math.ln(10.0) * 20.0).coerceIn(0.0, 100.0)
        val score = when (sortPreference) {
            "高流量优先" -> traffic * 0.8 + newnessScore * 0.2
            "新发优先" -> newnessScore * 0.8 + traffic * 0.2
            else -> traffic * 0.55 + newnessScore * 0.45
        }
        val reason = when (sortPreference) {
            "高流量优先" -> "高流量 $metricScore · 新发 $newnessScore"
            "新发优先" -> "新发 $newnessScore · 高流量 $metricScore"
            else -> "综合 高流量 $metricScore · 新发 $newnessScore"
        }
        return score to reason
    }

    private fun normalizedKeyPart(text: String): String {
        return text.lowercase().replace(Regex("[^a-z0-9\\u4e00-\\u9fa5]"), "").take(40)
    }

    private fun currentPageTargetKey(platform: String, snapshot: WindowSnapshot): String {
        val excluded = listOf("评论", "发送", "搜索", "关注", "点赞", "收藏", "分享", "全部评论", "发布")
        val stable = snapshot.signatures.map { listOf(it.text, it.description).firstOrNull { s -> s.isNotBlank() } ?: "" }
            .map { normalizedText(it) }
            .filter { it.length >= 4 && excluded.none { ex -> it == ex } }
            .distinct()
            .take(5)
            .joinToString("|")
        val basis = if (stable.isNotBlank()) stable else snapshot.signature
        return "$platform|current|${basis.hashCode().toString(16)}"
    }

    private fun startCommentCurrentPageInternal(platform: String, comment: String) {
        val snapshot = captureWindowSnapshot(searchTopic, "")
        val pkg = snapshot.packageName
        if (pkg.isBlank() || pkg == packageName || pkg in browserPackages) {
            lastStatus = "评论这一条失败：当前不在目标 App 视频页（实际包名=${pkg.ifBlank { "拿不到窗口" }}）"
            TaskStore.appendLog(this, lastStatus)
            showInterventionPanel(lastStatus, pauseAutomation = false)
            return
        }
        val key = currentPageTargetKey(platform, snapshot)
        if (TaskStore.hasCommentedTarget(this, key)) {
            lastStatus = "防重复拦截：这一条已验证评论过，防重复键=$key；已停止，不重复评论同一视频。"
            TaskStore.appendLog(this, lastStatus)
            showInterventionPanel(lastStatus, pauseAutomation = false)
            return
        }
        if (key !in searchSessionKeys && searchSessionKeys.size >= searchCandidateCap) {
            lastStatus = "候选确认上限已达：本轮最多确认 $searchCandidateCap 条不同视频；已停止，不自动评论更多视频。"
            TaskStore.appendLog(this, lastStatus)
            showInterventionPanel(lastStatus, pauseAutomation = false)
            return
        }
        searchSessionKeys.add(key)
        currentPageMode = true
        currentTargetKey = key
        currentTask = CommentTask.fromLinks(listOf("current-page"), comment)
        currentIndex = 0
        successCount = 0
        failCount = 0
        pausedForHuman = false
        lastFailureReason = ""
        lastFailureKind = ""
        currentFailureCounted = false
        expectedPlatform = platform
        expectedPackage = pkg
        attempts = 0
        resetSendState()
        running = true
        lastStatus = "评论这一条已确认：第 ${searchSessionKeys.size}/$searchCandidateCap 条不同候选，防重复键=$key；只评论当前这一条。"
        TaskStore.appendLog(this, lastStatus)
        showMiniOverlay()
        scheduleStep(this, 800L)
    }

    private fun startPointLoopInternal(platform: String, roles: List<String>, rounds: Int, intervalSeconds: Int) {
        val cleanRoles = roles.map { PointStore.kindToRole(it) }.filter { it != PointStore.ROLE_SEND }.distinct()
        if (cleanRoles.isEmpty()) {
            lastStatus = "点位循环失败：没有可循环的导航/测试语义点位，SEND 不允许循环"
            TaskStore.appendLog(this, lastStatus)
            return
        }
        PointStore.saveLoop(this, platform, cleanRoles, rounds, intervalSeconds)
        loopRunning = true
        loopPlatform = platform
        loopRoles = cleanRoles
        loopRounds = rounds.coerceIn(1, 20)
        loopIntervalSeconds = intervalSeconds.coerceIn(1, 60)
        loopRound = 1
        loopIndex = 0
        lastStatus = "点位循环开始：平台=$platform 角色=${cleanRoles.joinToString { PointStore.roleDisplayName(it) }} 轮数=$loopRounds 间隔=${loopIntervalSeconds}秒；SEND 已排除"
        TaskStore.appendLog(this, lastStatus)
        showMiniOverlay()
        runNextLoopPoint()
    }

    private fun runNextLoopPoint() {
        if (!loopRunning) return
        if (loopRound > loopRounds) {
            loopRunning = false
            lastStatus = "点位循环完成：共 $loopRounds 轮，每一步转换验证都通过"
            TaskStore.appendLog(this, lastStatus)
            showMiniOverlay()
            return
        }
        val role = loopRoles.getOrNull(loopIndex)
        if (role == null) {
            loopRunning = false
            lastStatus = "点位循环停止：没有下一个语义点位"
            TaskStore.appendLog(this, lastStatus)
            return
        }
        executeSemanticPoint(loopPlatform, role, "点位循环", searchTopic, "") { _, transitionOk, msg ->
            if (!loopRunning) return@executeSemanticPoint
            if (!transitionOk) {
                loopRunning = false
                lastStatus = "点位循环停止：第 $loopRound 轮 ${PointStore.roleDisplayName(role)} 转换验证失败"
                TaskStore.appendLog(this, lastStatus)
                showInterventionPanel(msg, pauseAutomation = false)
                return@executeSemanticPoint
            }
            loopIndex++
            if (loopIndex >= loopRoles.size) {
                loopIndex = 0
                loopRound++
            }
            handler.postDelayed({ runNextLoopPoint() }, loopIntervalSeconds * 1000L)
        }
    }

    private fun tryOneStep(context: Context) {
        if (!running || pausedForHuman) return
        val task = currentTask ?: return
        if (currentIndex >= task.items.size) {
            openCurrent(context)
            return
        }
        val root = rootInActiveWindow ?: run {
            attempts++
            TaskStore.appendLog(context, "步骤4 验证界面：拿不到当前窗口（第 $attempts 次），重试…")
            if (attempts >= 3) {
                attempts = 0
                interveneCurrent(context, task, "步骤4 失败：打不开页面，拿不到窗口")
            } else scheduleStep(context, 3000L)
            return
        }
        // 步骤4：验证当前确实在目标 App 里。
        val rootPkg = root.packageName?.toString() ?: ""
        val expected = expectedPackage
        if (expected != null && rootPkg != expected) {
            if (rootPkg in browserPackages) {
                interveneCurrent(context, task, "步骤4 失败：链接被浏览器打开了，$expectedPlatform 没有接管（当前应用：$rootPkg）")
                return
            }
            attempts++
            TaskStore.appendLog(context, "步骤4 验证界面：当前不在$expectedPlatform（当前：$rootPkg），等它打开…（第 $attempts 次）")
            if (attempts >= 3) {
                attempts = 0
                interveneCurrent(context, task, "步骤4 失败：打开后不在目标 App（当前：$rootPkg，应为：$expected）")
            } else scheduleStep(context, 3000L)
            return
        }
        val allText = treeText(root)
        if (isLoginBlock(allText)) {
            interveneCurrent(context, task, "步骤5 失败：$expectedPlatform 要求登录。期望状态=已登录的视频页，实际状态=页面出现登录提示；请先在 App 里登录账号")
            return
        }
        if (isSecurityBlock(allText)) {
            interveneCurrent(context, task, "步骤5 失败：$expectedPlatform 弹出了安全检查。期望状态=可评论的视频页，实际状态=页面出现验证码/滑块/安全验证；已停止自动操作")
            return
        }
        // 步骤6：找评论输入框。快手/抖音的发送键常是右下角图标、没有文字，
        // 必须先点输入框拿到焦点、填入并验证文字真的进去了，再找发送键。
        val input = findEditableCommentBox(root)
        if (input != null) {
            val probe = commentProbe(task)
            val existingText = input.text?.toString() ?: ""
            if (inputMatchesComment(existingText, task.commentText)) {
                if (sendStage == 0) {
                    preSendProbeCount = countOccurrences(textOutsideInput(root, input), probe)
                    TaskStore.appendLog(context, "步骤6 填评论：输入框里已有评论，直接进入发送（发送前评论区同文案出现 $preSendProbeCount 次）。")
                    handler.postDelayed({ trySend(context, task) }, 500L)
                } else {
                    handler.postDelayed({ verifySent(context, task) }, 500L)
                }
                return
            }
            clickNode(input)
            input.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            handler.postDelayed({
                val freshRoot = rootInActiveWindow
                val freshInput = freshRoot?.let { findEditableCommentBox(it) } ?: input
                val verified = fillCommentText(freshInput, task.commentText, probe)
                if (verified) {
                    sendStage = 0
                    sendWaitAttempts = 0
                    val rootNow = rootInActiveWindow
                    val inputNow = rootNow?.let { findEditableCommentBox(it) }
                    preSendProbeCount = if (rootNow != null) countOccurrences(textOutsideInput(rootNow, inputNow), probe) else 0
                    TaskStore.appendLog(context, "步骤6 填评论：已填入并验证文字在输入框里，正在找发送键…（发送前评论区同文案出现 $preSendProbeCount 次）")
                    handler.postDelayed({ trySend(context, task) }, 1500L)
                } else {
                    attempts++
                    TaskStore.appendLog(context, "步骤6 填评论：填入后验证不到文字（第 $attempts 次）")
                    if (attempts >= 3) {
                        attempts = 0
                        interveneCurrent(context, task, "步骤6 失败：评论填不进去（输入框不接受填入）")
                    } else scheduleStep(context, 3000L)
                }
            }, 1200L)
            return
        }
        // 用户配置了语义评论入口就按角色执行：先签名/控件，后坐标；必须等手势回调并验证评论框出现。
        val commentPoint = PointStore.loadSemantic(context, expectedPlatform, PointStore.ROLE_COMMENT_ENTRY)
        if (commentPoint != null) {
            executeSemanticPoint(expectedPlatform, PointStore.ROLE_COMMENT_ENTRY, "步骤5 打开评论区", searchTopic, "") { gestureOk, transitionOk, msg ->
                if (gestureOk && transitionOk) {
                    attempts = 0
                    scheduleStep(context, 900L)
                } else {
                    attempts++
                    if (attempts >= 3) {
                        attempts = 0
                        interveneCurrent(context, task, "步骤5 失败：语义评论入口没有产生期望转换。$msg")
                    } else scheduleStep(context, 1800L)
                }
            }
            return
        }
        // 输入框还没变成可编辑时，评论区底部常是一个“说点什么”占位，先点它。
        val placeholder = findPlaceholderInput(root)
        if (placeholder != null) {
            if (clickNode(placeholder)) {
                TaskStore.appendLog(context, "步骤5 打开评论区：已点评论输入框，等待键盘和输入框出现…")
            } else {
                tapNodeCenter(placeholder, "步骤5 打开评论区")
                TaskStore.appendLog(context, "步骤5 打开评论区：评论输入框控件点击无效，已按它的位置坐标点击…")
            }
            attempts++
            if (attempts >= 6) {
                attempts = 0
                interveneCurrent(context, task, "步骤5 失败：点了评论输入框但输入框一直不出现")
            } else scheduleStep(context, 2200L)
            return
        }
        // 步骤5：找评论入口点开。
        val commentBtn = findCommentEntry(root)
        if (commentBtn != null) {
            if (clickNode(commentBtn)) {
                TaskStore.appendLog(context, "步骤5 打开评论区：已点评论入口，等评论框出现…")
            } else {
                tapNodeCenter(commentBtn, "步骤5 打开评论区")
                TaskStore.appendLog(context, "步骤5 打开评论区：评论入口控件点击无效，已按它的位置坐标点击…")
            }
            attempts++
            if (attempts >= 6) {
                attempts = 0
                interveneCurrent(context, task, "步骤5 失败：点了评论入口但评论框一直不出现")
            } else scheduleStep(context, 2500L)
            return
        }
        if (treeText(root).contains("全部评论") && attempts < 3) {
            tapAtFraction(0.5f, 0.92f, "步骤5 打开评论区")
            TaskStore.appendLog(context, "步骤5 打开评论区：页面已有全部评论但输入框没露出来，已点底部评论栏位置…")
            attempts++
            scheduleStep(context, 2200L)
            return
        }
        if ((expectedPlatform == "抖音" || expectedPlatform == "快手") && attempts < 3) {
            val y = listOf(0.60f, 0.64f, 0.56f)[attempts]
            tapAtFraction(0.925f, y, "步骤5 打开评论区")
            TaskStore.appendLog(context, "步骤5 打开评论区：界面没暴露评论入口，已按$expectedPlatform 右侧评论图标位置坐标点击（y=$y）…")
            attempts++
            scheduleStep(context, 2500L)
            return
        }
        attempts++
        TaskStore.appendLog(context, "步骤5 打开评论区：界面上没有评论入口（第 $attempts 次）")
        if (attempts >= 3) {
            attempts = 0
            interveneCurrent(context, task, "步骤5 失败：页面里没有评论入口（可能不是视频页，或评论被关闭）")
        } else scheduleStep(context, 3000L)
    }

    private fun trySend(context: Context, task: CommentTask) {
        if (!running || pausedForHuman) return
        val root = rootInActiveWindow
        if (root == null) {
            attempts++
            if (attempts >= 3) {
                attempts = 0
                interveneCurrent(context, task, "步骤7 失败：找不到发送键（拿不到界面）")
            } else scheduleStep(context, 3000L)
            return
        }
        val input = findEditableCommentBox(root)
        val probe = commentProbe(task)
        val inputText = input?.text?.toString() ?: ""
        if (input == null || !inputMatchesComment(inputText, task.commentText)) {
            TaskStore.appendLog(context, "步骤7 点发送：输入框里没有待发送评论，回到填评论步骤重新确认。")
            scheduleStep(context, 1200L)
            return
        }
        // 用户配置了语义发送键就先按角色执行；手势完成后仍由步骤8防假成功验证，不把手势完成当发送成功。
        val sendPoint = PointStore.loadSemantic(context, expectedPlatform, PointStore.ROLE_SEND)
        if (sendPoint != null && sendStage == 0) {
            sendStage = 1
            executeSemanticPoint(expectedPlatform, PointStore.ROLE_SEND, "步骤7 点发送", searchTopic, probe) { gestureOk, _, _ ->
                if (gestureOk) {
                    handler.postDelayed({ verifySent(context, task) }, 500L)
                } else {
                    handler.postDelayed({ trySend(context, task) }, 500L)
                }
            }
            return
        }
        val found = findSendButton(root, input)
        if (found == null && sendStage == 0 && sendWaitAttempts < 3) {
            sendWaitAttempts++
            if (sendWaitAttempts == 1) {
                input.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                clickNode(input)
                TaskStore.appendLog(context, "步骤7 点发送：发送键还没出现，已重新聚焦输入框触发发送键显示…")
            } else if (sendWaitAttempts == 2 && !pasteTried) {
                pasteTried = true
                if (pasteText(input, task.commentText, probe)) {
                    TaskStore.appendLog(context, "步骤7 点发送：发送键还没出现，已用粘贴方式重新填入评论，等待发送键激活…")
                }
            } else {
                TaskStore.appendLog(context, "步骤7 点发送：发送键还没出现，等键盘和发送键稳定后重试（第 $sendWaitAttempts 次）…")
            }
            handler.postDelayed({ trySend(context, task) }, 1300L)
            return
        }
        if (found != null) sendWaitAttempts = 0
        when (sendStage) {
            0 -> {
                sendStage = 1
                if (found != null && clickNode(found.first)) {
                    TaskStore.appendLog(context, "步骤7 点发送：已用${found.second}点击发送控件，正在验证…")
                    handler.postDelayed({ verifySent(context, task) }, 1600L)
                    return
                }
                TaskStore.appendLog(context, "步骤7 点发送：发送控件点击无效，改用坐标点击…")
                handler.postDelayed({ trySend(context, task) }, 500L)
                return
            }
            1 -> {
                sendStage = 2
                if (found != null) {
                    tapNodeCenter(found.first, "步骤7 点发送") {
                        TaskStore.appendLog(context, "步骤7 点发送：已用${found.second}坐标点击发送控件，正在验证…")
                        handler.postDelayed({ verifySent(context, task) }, 1600L)
                    }
                    return
                }
                handler.postDelayed({ trySend(context, task) }, 300L)
                return
            }
            2 -> {
                sendStage = 3
                findSendByScreenshot(input) { point ->
                    if (point != null) {
                        tapAtFraction(point.first, point.second, "步骤7 点发送") {
                            TaskStore.appendLog(context, "步骤7 点发送：已按截图视觉找到的发送图标点击，正在验证…")
                            handler.postDelayed({ verifySent(context, task) }, 1600L)
                        }
                    } else {
                        TaskStore.appendLog(context, "步骤7 点发送：截图视觉没找到发送图标，改用输入框右侧位置…")
                        handler.postDelayed({ trySend(context, task) }, 300L)
                    }
                }
                return
            }
            3 -> {
                sendStage = 4
                tapInputRight(input, "步骤7 点发送") {
                    TaskStore.appendLog(context, "步骤7 点发送：已按输入框右侧发送图标位置点击，正在验证…")
                    handler.postDelayed({ verifySent(context, task) }, 1600L)
                }
                return
            }
            4 -> {
                sendStage = 5
                if (input.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)) {
                    TaskStore.appendLog(context, "步骤7 点发送：已用回车发送，正在验证…")
                    handler.postDelayed({ verifySent(context, task) }, 1600L)
                    return
                }
            }
        }
        attempts++
        TaskStore.appendLog(context, "步骤7 点发送：发送键没找到或点击没生效（第 $attempts 次，发送阶段 $sendStage）")
        if (attempts >= 3 || sendStage >= 5) {
            attempts = 0
            interveneCurrent(context, task, "步骤7 失败：发送键点击没有生效（已试控件点击、发送键坐标、截图视觉、输入框右侧位置和回车；请真人确认发送键位置或校准发送点）")
        } else scheduleStep(context, 2500L)
    }

    private fun verifySent(context: Context, task: CommentTask) {
        if (!running || pausedForHuman) return
        val root = rootInActiveWindow
        val probe = commentProbe(task)
        val allText = root?.let { treeText(it) } ?: ""
        if (isLoginBlock(allText) || isSecurityBlock(allText)) {
            interveneCurrent(context, task, "步骤8 失败：发送后出现登录或安全检查。期望状态=评论出现在输入框外，实际状态=页面出现登录/验证码/安全验证；已停止自动操作")
            return
        }
        val input = root?.let { findEditableCommentBox(it) }
        val inputText = input?.text?.toString() ?: ""
        val outsideText = root?.let { textOutsideInput(it, input) } ?: ""
        val outsideCount = countOccurrences(outsideText, probe)
        val inputContains = inputText.contains(probe) || inputMatchesComment(inputText, task.commentText)
        val inputCleared = input == null || inputText.isBlank() || !inputContains
        val sent = !inputContains && outsideCount > preSendProbeCount
        TaskStore.appendLog(context, "步骤8 防假成功验证：期望输入框外同文案 > $preSendProbeCount，实际 $outsideCount；输入框仍含评论=$inputContains（输入框文字不计入成功）。")
        if (sent) {
            TaskStore.appendLog(context, "步骤8 验证：评论已发出（输入框外同文案从 $preSendProbeCount 次变为 $outsideCount 次）。")
            markItemSuccess(context)
            attempts = 0
            advance(context, task)
        } else if (inputContains) {
            TaskStore.appendLog(context, "步骤8 验证：输入框里还有评论，说明还没发出去（发送阶段 $sendStage）。")
            if (sendStage < 5) {
                handler.postDelayed({ trySend(context, task) }, 900L)
            } else {
                interveneCurrent(context, task, "步骤8 失败：输入框里还有评论，发送点击没有生效（已试控件点击、发送键坐标、截图视觉、输入框右侧位置和回车）")
            }
        } else if (inputCleared) {
            interveneCurrent(context, task, "步骤8 失败：输入框已清空，但没有在输入框外验证到新评论出现，已暂停等真人确认，避免重复发送")
        } else {
            attempts++
            TaskStore.appendLog(context, "步骤8 验证：没验证到评论发出（第 $attempts 次）")
            if (attempts >= 2) {
                attempts = 0
                interveneCurrent(context, task, "步骤8 失败：点了发送但没有验证到评论发出（可能被平台拦截、需要登录或验证）")
            } else scheduleStep(context, 3000L)
        }
    }

    private fun tryPublishStep(context: Context) {
        if (!publishRunning || pausedForHuman) return
        val root = rootInActiveWindow ?: run {
            publishAttempts++
            TaskStore.appendLog(context, "发视频步骤4 验证窗口：拿不到当前窗口（第 $publishAttempts 次），期望包名=$publishPackage")
            if (publishAttempts >= 6) {
                intervenePublish(context, "发视频步骤4 失败：超时后拿不到目标窗口（期望包名=$publishPackage）")
            } else schedulePublishStep(context, 3000L)
            return
        }
        val rootPkg = root.packageName?.toString() ?: ""
        if (rootPkg in browserPackages) {
            intervenePublish(context, "发视频步骤4 失败：浏览器在前台（实际包名=$rootPkg），目标 App 没有接管；已停止，不用浏览器页面状态作证明")
            return
        }
        if (rootPkg != publishPackage) {
            publishAttempts++
            TaskStore.appendLog(context, "发视频步骤4 验证窗口：期望前台包名=$publishPackage，实际前台包名=$rootPkg（第 $publishAttempts 次）")
            if (publishAttempts >= 6) {
                intervenePublish(context, "发视频步骤4 失败：超时后目标 App 仍未到前台（期望包名=$publishPackage，实际包名=$rootPkg）")
            } else schedulePublishStep(context, 3000L)
            return
        }
        val allText = treeText(root)
        if (isLoginBlock(allText) || isSecurityBlock(allText)) {
            intervenePublish(context, "发视频步骤5 失败：$publishPlatform 出现登录或安全检查。期望状态=已登录的发布页，实际状态=页面出现登录/验证码/安全验证；已停止自动操作")
            return
        }
        fun successCount(): Int {
            return listOf("发布成功", "已发布", "投稿成功", "发布完成").sumOf { countOccurrences(allText, it) }
        }
        val currentSuccessCount = successCount()
        if (publishBaselineSuccessCount < 0) {
            publishBaselineSuccessCount = currentSuccessCount
            TaskStore.appendLog(context, "发视频步骤5 记录基线：点击发布前成功字样出现 $publishBaselineSuccessCount 次；已有字样不计入本次成功。")
        }
        if (publishClicked && currentSuccessCount > publishBaselineSuccessCount) {
            publishRunning = false
            pausedForHuman = false
            showMiniOverlay()
            lastStatus = "视频发布已验证：$publishPlatform 出现新的发布成功状态（基线 $publishBaselineSuccessCount -> $currentSuccessCount）。"
            TaskStore.appendLog(context, "发视频步骤8 验证：$publishPlatform 出现新的发布成功状态（基线 $publishBaselineSuccessCount -> $currentSuccessCount）。")
            return
        }
        val input = findEditableCommentBox(root)
        val publishIndicators = listOf("发布作品", "添加标题", "标题", "作品描述", "发布设置", "下一步", "发布", "Post")
        val isPublishPage = input != null || publishIndicators.any { allText.contains(it) }
        if (!isPublishPage) {
            publishAttempts++
            val summary = allText.replace(Regex("\\s+"), " ").trim().take(120)
            TaskStore.appendLog(context, "发视频步骤6 识别发布页：已直达 $publishPlatform，但当前不是发布页（第 $publishAttempts 次），页面摘要=$summary")
            if (publishAttempts >= 6) {
                intervenePublish(context, "发视频步骤6 失败：已直达目标 App，但当前不是发布页；请手动进入发布页后点继续")
            } else schedulePublishStep(context, 3000L)
            return
        }
        if (publishCaption.isNotBlank()) {
            if (input == null) {
                publishAttempts++
                TaskStore.appendLog(context, "发视频步骤6 填文案：发布页没有可填输入框（第 $publishAttempts 次）")
                if (publishAttempts >= 6) {
                    intervenePublish(context, "发视频步骤6 失败：发布页找不到可填文案的输入框")
                } else schedulePublishStep(context, 3000L)
                return
            }
            val cur = input.text?.toString() ?: ""
            if (!inputMatchesComment(cur, publishCaption)) {
                val filled = fillCommentText(input, publishCaption, publishCaption.take(12))
                if (filled) {
                    TaskStore.appendLog(context, "发视频步骤6 填文案：已填入并验证文案在输入框里。")
                } else {
                    publishAttempts++
                    TaskStore.appendLog(context, "发视频步骤6 填文案：填入后验证不到完整文案（第 $publishAttempts 次）")
                    if (publishAttempts >= 6) {
                        intervenePublish(context, "发视频步骤6 失败：文案填不进去或验证不到完整文案")
                    } else schedulePublishStep(context, 3000L)
                    return
                }
            }
        }
        val btn = findPublishButton(root)
        if (btn != null) {
            if (clickNode(btn)) {
                publishClicked = true
                publishAttempts++
                TaskStore.appendLog(context, "发视频步骤7 点发布：已点击发布控件，等待点击后新出现的发布成功状态（第 $publishAttempts 次）")
                if (publishAttempts >= 8) {
                    intervenePublish(context, "发视频步骤8 失败：点了发布但没有验证到新的发布成功状态（基线 $publishBaselineSuccessCount，当前 $currentSuccessCount）")
                } else schedulePublishStep(context, 3000L)
                return
            }
            publishClicked = true
            publishAttempts++
            tapNodeCenter(btn, "发视频步骤7 点发布") {
                TaskStore.appendLog(context, "发视频步骤7 点发布：发布控件点击无效，已按坐标点击，等待新的发布成功状态")
                if (publishAttempts >= 8) {
                    intervenePublish(context, "发视频步骤8 失败：点了发布但没有验证到新的发布成功状态（基线 $publishBaselineSuccessCount，当前 $currentSuccessCount）")
                } else schedulePublishStep(context, 3000L)
            }
            return
        }
        publishAttempts++
        TaskStore.appendLog(context, "发视频步骤7 点发布：发布页上没有找到发布按钮（第 $publishAttempts 次）")
        if (publishAttempts >= 6) {
            intervenePublish(context, "发视频步骤7 失败：找不到发布按钮，请手动点发布")
        } else schedulePublishStep(context, 3000L)
    }

    fun failCurrentAndAdvance(context: Context, task: CommentTask, reason: String = "打不开链接") {
        interveneCurrent(context, task, reason)
    }

    private fun advance(context: Context, task: CommentTask) {
        currentIndex++
        attempts = 0
        resetSendState()
        expectedPackage = null
        pausedForHuman = false
        lastFailureReason = ""
        lastFailureKind = ""
        currentFailureCounted = false
        if (currentIndex >= task.items.size) {
            showMiniOverlay()
            running = false
            lastStatus = if (currentPageMode) {
                "这一条已完成：已记录防重复。搜索辅助不会自动评论下一条，请手动选择下一条后再点“评论这一条”。"
            } else {
                finishStatus()
            }
            TaskStore.appendLog(context, lastStatus)
            return
        }
        showMiniOverlay()
        val delayMs = (task.intervalSeconds.coerceAtLeast(1) * 1000L)
        lastStatus = "等 ${task.intervalSeconds} 秒后处理下一条…"
        TaskStore.appendLog(context, lastStatus)
        handler.postDelayed({ openCurrent(context) }, delayMs)
    }

    // ---------- 真人介入：失败报错、暂停、悬浮窗、错误报告 ----------

    fun interveneCurrent(context: Context, task: CommentTask, reason: String, kind: String = "STEP") {
        lastFailureReason = reason
        lastFailureKind = kind
        pausedForHuman = true
        stepRunnable?.let { handler.removeCallbacks(it) }
        lastStatus = "需要真人介入：$reason"
        saveCurrentErrorReport(context, reason, "")
        TaskStore.appendLog(context, "真人介入：$reason 已暂停，悬浮窗里可以手动操作、重新识别、校准、记录点击、保存报告。")
        showInterventionPanel(reason)
    }

    private fun intervenePublish(context: Context, reason: String) {
        lastFailureReason = reason
        lastFailureKind = "PUBLISH"
        pausedForHuman = true
        publishRunnable?.let { handler.removeCallbacks(it) }
        lastStatus = "需要真人介入：$reason"
        saveCurrentErrorReport(context, reason, "")
        TaskStore.appendLog(context, "真人介入：$reason 已暂停，悬浮窗里可以手动操作、重新识别、校准、记录点击、保存报告。")
        showInterventionPanel(reason)
    }

    private fun platformForIntervention(): String {
        if (publishRunning && publishPlatform.isNotBlank()) return publishPlatform
        if (expectedPlatform.isNotBlank()) return expectedPlatform
        val itemPlatform = currentTask?.items?.getOrNull(currentIndex)?.platform ?: ""
        return itemPlatform.ifBlank { overlayPlatform }
    }

    private fun saveCurrentErrorReport(context: Context, reason: String, userNote: String) {
        val report = buildDiagnosticReport(reason, userNote)
        TaskStore.saveErrorReport(context, report)
        TaskStore.appendLog(context, "错误报告已保存：$reason")
    }

    private fun buildDiagnosticReport(reason: String, userNote: String): String {
        val root = rootInActiveWindow
        val rootPkg = root?.packageName?.toString() ?: "拿不到窗口"
        val pageText = root?.let { treeText(it).replace(Regex("\\s+"), " ").trim().take(600) } ?: ""
        val item = currentTask?.items?.getOrNull(currentIndex)
        val time = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date())
        return buildString {
            appendLine("错误报告")
            appendLine("时间：$time")
            appendLine("错误：$reason")
            appendLine("失败类型：${lastFailureKind.ifBlank { "STEP" }}")
            appendLine("平台：${platformForIntervention()}")
            appendLine("期望包名：${expectedPackage ?: publishPackage.ifBlank { "未知" }}")
            appendLine("当前包名：$rootPkg")
            if (item != null) {
                appendLine("第几条：第 ${item.index} 条")
                appendLine("链接：${item.link}")
                appendLine("评论：${currentTask?.commentText ?: ""}")
            }
            if (publishRunning) {
                appendLine("发视频平台：$publishPlatform")
                appendLine("视频文案：$publishCaption")
            }
            if (userNote.isNotBlank()) appendLine("真人补充：$userNote")
            appendLine("发送状态：阶段=$sendStage 等待次数=$sendWaitAttempts 粘贴兜底=$pasteTried")
            appendLine("截图视觉摘要：$lastVisionSummary")
            appendLine("页面文字摘要：$pageText")
            appendLine("控件摘要：")
            append(nodeSummary(root))
        }
    }

    private fun nodeSummary(root: AccessibilityNodeInfo?): String {
        if (root == null) return "拿不到当前窗口控件。\n"
        val lines = mutableListOf<String>()
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0
        while (queue.isNotEmpty() && visited < 160 && lines.size < 40) {
            val node = queue.removeFirst()
            visited++
            val text = nodeText(node).replace(Regex("\\s+"), " ").trim()
            if (node.isClickable || node.isEditable || text.isNotBlank()) {
                val b = Rect()
                node.getBoundsInScreen(b)
                val cls = node.className?.toString()?.substringAfterLast('.') ?: ""
                lines.add("- $cls text=${text.take(60)} bounds=${b.left},${b.top},${b.right},${b.bottom} clickable=${node.isClickable} editable=${node.isEditable} focused=${node.isFocused}")
            }
            for (i in 0 until node.childCount) node.getChild(i)?.let { queue.add(it) }
        }
        return if (lines.isEmpty()) "没有可读控件。\n" else lines.joinToString("\n") + "\n"
    }

    private fun resumeAfterIntervention(context: Context) {
        showMiniOverlay()
        pausedForHuman = false
        attempts = 0
        publishAttempts = 0
        TaskStore.appendLog(context, "真人介入结束：重新识别当前页面并继续。")
        if (publishRunning) {
            schedulePublishStep(context, 800L)
        } else if (lastFailureKind == "LINK") {
            val rootPkg = rootInActiveWindow?.packageName?.toString() ?: ""
            if (rootPkg.isNotBlank() && rootPkg !in browserPackages && rootPkg != packageName) {
                expectedPackage = rootPkg
                if (expectedPlatform.isBlank()) expectedPlatform = platformForIntervention()
                scheduleStep(context, 800L)
            } else {
                openCurrent(context)
            }
        } else {
            scheduleStep(context, 800L)
        }
    }

    private fun skipAfterIntervention(context: Context) {
        showMiniOverlay()
        pausedForHuman = false
        if (publishRunning) {
            publishRunning = false
            lastStatus = "发视频已跳过：${lastFailureReason}"
            TaskStore.appendLog(context, lastStatus)
            return
        }
        val task = currentTask ?: return
        if (!currentFailureCounted) {
            markItemFailed(context, lastFailureReason.ifBlank { "真人跳过" })
            currentFailureCounted = true
        }
        advance(context, task)
    }

    private fun interventionParams(gravityValue: Int, focusable: Boolean): WindowManager.LayoutParams {
        val flags = if (focusable) {
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        } else {
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        }
        return WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            flags,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = gravityValue }
    }

    fun showInterventionPanel(reason: String, pauseAutomation: Boolean = true) {
        removeIntervention()
        pausedForHuman = pauseAutomation
        panelReason = reason
        val wm = getSystemService(WindowManager::class.java)
        if (wm == null) {
            overlayReady = false
            overlayStatus = "悬浮控制窗添加失败：WindowManager 不可用，无法调用 addView"
            TaskStore.appendLog(this, overlayStatus)
            return
        }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.argb(238, 18, 18, 18))
            setPadding(24, 18, 24, 18)
        }
        val title = TextView(this).apply {
            text = "悬浮控制窗"
            setTextColor(Color.WHITE)
            textSize = 17f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }
        val status = TextView(this).apply {
            setTextColor(Color.rgb(147, 197, 253))
            textSize = 13f
        }
        interventionStatus = status
        val error = TextView(this).apply {
            text = reason
            setTextColor(Color.rgb(255, 220, 160))
            textSize = 14f
        }
        val snapshot = TextView(this).apply {
            setTextColor(Color.LTGRAY)
            textSize = 12f
        }
        interventionSnapshot = snapshot
        val note = EditText(this).apply {
            hint = "补充错误说明（可选）：比如按钮在右下角、页面弹了登录"
            setTextColor(Color.WHITE)
            setHintTextColor(Color.GRAY)
            minLines = 1
            maxLines = 3
        }
        interventionNote = note
        fun row(vararg buttons: Button): LinearLayout {
            return LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                buttons.forEach { addView(it, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)) }
            }
        }
        fun btn(text: String, action: () -> Unit): Button {
            return Button(this).apply {
                this.text = text
                setOnClickListener { action() }
            }
        }
        panel.addView(title)
        panel.addView(status)
        panel.addView(error)
        panel.addView(snapshot)
        panel.addView(note)
        val selfTestTarget = Button(this).apply {
            text = "触发检测区：未回显"
            setOnClickListener {
                markTriggerEcho(this@AutomationService, "悬浮窗检测区")
                text = "触发检测区：已回显 ${timeText(lastTriggerEchoAtMillis)}"
                updateInterventionPanel()
            }
        }
        overlaySelfTestTarget = selfTestTarget
        panel.addView(selfTestTarget)
        panel.addView(row(
            btn("重试当前步") { resumeAfterIntervention(this) },
            btn("我来操作") { showManualBar() },
            btn("开始/继续") { resumeAfterIntervention(this) }
        ))
        panel.addView(row(
            btn("平台：${platformForIntervention()}") {
                val platforms = PlatformRegistry.labels
                val current = PlatformRegistry.canonicalLabel(platformForIntervention())
                overlayPlatform = platforms[(platforms.indexOf(current).coerceAtLeast(0) + 1) % platforms.size]
                updateInterventionPanel()
                Toast.makeText(this, "校准平台已切到$overlayPlatform（${PlatformRegistry.routeSummary(overlayPlatform)}）", Toast.LENGTH_SHORT).show()
            },
            btn("同步识别") {
                startSyncRecognitionInternal(platformForIntervention())
            },
            btn("测试评论点") {
                testSemanticPointInternal(platformForIntervention(), PointStore.ROLE_COMMENT_ENTRY)
            }
        ))
        panel.addView(row(
            btn("记忆") { showMemoryPanel(platformForIntervention(), memoryPanelContext) },
            btn("开始记忆") { startMemoryInternal(platformForIntervention(), memoryPanelContext) },
            btn("按记忆执行当前链接/当前项") { startMemoryReplayInternal(platformForIntervention(), memoryPanelContext) }
        ))
        panel.addView(row(
            btn("保存报告") {
                saveCurrentErrorReport(this, reason, note.text?.toString() ?: "")
                Toast.makeText(this, "错误报告已保存", Toast.LENGTH_SHORT).show()
            },
            btn("测试触发") { runOverlayTriggerSelfTest() },
            btn("刷新状态") { updateInterventionPanel() }
        ))
        panel.addView(row(
            btn("跳过这一条") { skipAfterIntervention(this) },
            btn("停止任务") { stopTask(this) },
            btn("最小化") { showMiniOverlay() }
        ))
        val scroll = ScrollView(this).apply { addView(panel) }
        try {
            wm.addView(scroll, interventionParams(Gravity.BOTTOM, focusable = true))
            interventionRoot = scroll
            overlayMode = "panel"
            overlayReady = true
            overlayStatus = "悬浮控制窗已显示：TYPE_ACCESSIBILITY_OVERLAY 添加成功"
            TaskStore.appendLog(this, overlayStatus)
            updateInterventionPanel()
            schedulePanelRefresh()
        } catch (e: Exception) {
            overlayReady = false
            overlayStatus = "悬浮控制窗添加失败：WindowManager.addView 失败：${e.javaClass.simpleName}: ${e.message}"
            TaskStore.appendLog(this, overlayStatus)
        }
    }

    private fun updateInterventionPanel() {
        val platform = platformForIntervention()
        val lastLog = TaskStore.loadLog(this).lines().lastOrNull { it.isNotBlank() } ?: "暂无日志"
        val semanticSummary = PointStore.roles.joinToString(" · ") { role ->
            "${PointStore.roleDisplayName(role)}=${PointStore.describe(this, platform, role)}"
        }
        val memorySummary = PointStore.memoryContexts.joinToString(" · ") { ctx ->
            "${PointStore.contextDisplayName(ctx)}=${PointStore.memoryCount(this, platform, ctx)}个标点"
        }
        interventionStatus?.text = "实时状态：$lastStatus\n悬浮按钮：$overlayStatus\n触发自检：$triggerSelfTestStatus\n最新日志：$lastLog\n记忆：$platform · $memorySummary\n$memorySuccessGateText\n语义点位：$platform · $semanticSummary"
        val root = rootInActiveWindow
        val pkg = root?.packageName?.toString() ?: "拿不到窗口"
        val txt = root?.let { treeText(it).replace(Regex("\\s+"), " ").trim().take(180) } ?: ""
        interventionSnapshot?.text = "当前应用：$pkg\n页面摘要：$txt"
    }

    private fun schedulePanelRefresh() {
        if (panelRefreshScheduled) return
        panelRefreshScheduled = true
        handler.postDelayed({
            panelRefreshScheduled = false
            if (interventionRoot != null) {
                updateInterventionPanel()
                schedulePanelRefresh()
            }
        }, 1000L)
    }

    fun showMiniOverlay() {
        removeIntervention()
        val wm = getSystemService(WindowManager::class.java)
        if (wm == null) {
            overlayReady = false
            overlayStatus = "悬浮按钮添加失败：WindowManager 不可用，无法调用 addView"
            TaskStore.appendLog(this, overlayStatus)
            return
        }
        val mini = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.argb(235, 15, 23, 42))
            setPadding(8, 8, 8, 8)
        }
        mini.addView(Button(this).apply {
            text = "控"
            textSize = 15f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.argb(235, 15, 23, 42))
            setOnClickListener {
                overlayTapEchoCount++
                lastOverlayTapEchoAtMillis = System.currentTimeMillis()
                text = "已点"
                TaskStore.appendLog(this@AutomationService, "悬浮按钮回显：右侧“控”按钮被点击，第 $overlayTapEchoCount 次，时间=${timeText(lastOverlayTapEchoAtMillis)}")
                handler.postDelayed({
                    showInterventionPanel(panelReason.ifBlank { "悬浮控制窗" }, pauseAutomation = pausedForHuman)
                }, 250L)
            }
        })
        mini.addView(Button(this).apply {
            text = "记忆"
            textSize = 15f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.argb(235, 37, 99, 235))
            setOnClickListener {
                overlayTapEchoCount++
                lastOverlayTapEchoAtMillis = System.currentTimeMillis()
                TaskStore.appendLog(this@AutomationService, "悬浮按钮回显：右侧“记忆”按钮被点击，直接打开记忆面板，不回主界面。")
                showMemoryPanel(platformFromForegroundOrSelected(memoryPanelPlatform), memoryPanelContext)
            }
        })
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.END or Gravity.CENTER_VERTICAL }
        try {
            wm.addView(mini, params)
            interventionRoot = mini
            overlayMode = "mini"
            overlayReady = true
            overlayStatus = "悬浮按钮已显示：TYPE_ACCESSIBILITY_OVERLAY 添加成功，右侧“控/记忆”按钮可见；目标 App 内可直接打开记忆"
            TaskStore.appendLog(this, overlayStatus)
            if (memoryActive || memoryReplayRunning) showMemoryMarkers()
        } catch (e: Exception) {
            overlayReady = false
            overlayStatus = "悬浮按钮添加失败：WindowManager.addView 失败：${e.javaClass.simpleName}: ${e.message}；记忆入口不可用"
            TaskStore.appendLog(this, overlayStatus)
        }
    }

    private fun showManualBar() {
        removeIntervention()
        pausedForHuman = true
        val wm = getSystemService(WindowManager::class.java)
        if (wm == null) {
            overlayReady = false
            overlayStatus = "真人操作条添加失败：WindowManager 不可用，无法调用 addView"
            TaskStore.appendLog(this, overlayStatus)
            return
        }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.argb(225, 18, 18, 18))
            setPadding(16, 10, 16, 10)
            gravity = Gravity.CENTER_VERTICAL
        }
        val label = TextView(this).apply {
            text = "真人操作中"
            setTextColor(Color.WHITE)
            textSize = 14f
        }
        bar.addView(label, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        bar.addView(Button(this).apply {
            text = "控制窗"
            setOnClickListener { showInterventionPanel(lastFailureReason.ifBlank { "手动打开悬浮控制窗" }) }
        })
        bar.addView(Button(this).apply {
            text = "继续识别"
            setOnClickListener { resumeAfterIntervention(this@AutomationService) }
        })
        bar.addView(Button(this).apply {
            text = "保存报告"
            setOnClickListener {
                saveCurrentErrorReport(this@AutomationService, lastFailureReason.ifBlank { "真人手动报告" }, "")
                Toast.makeText(this@AutomationService, "错误报告已保存", Toast.LENGTH_SHORT).show()
            }
        })
        bar.addView(Button(this).apply {
            text = "停止"
            setOnClickListener { stopTask(this@AutomationService) }
        })
        try {
            wm.addView(bar, interventionParams(Gravity.TOP, focusable = false))
            interventionRoot = bar
            overlayMode = "manual"
            overlayReady = true
            overlayStatus = "真人操作条已显示：TYPE_ACCESSIBILITY_OVERLAY 添加成功"
            TaskStore.appendLog(this, "真人接管：自动化已暂停，你可以手动操作；处理完点顶部“继续识别”。")
        } catch (e: Exception) {
            overlayReady = false
            overlayStatus = "真人操作条添加失败：WindowManager.addView 失败：${e.javaClass.simpleName}: ${e.message}"
            TaskStore.appendLog(this, overlayStatus)
        }
    }

    fun removeIntervention() {
        val root = interventionRoot
        interventionRoot = null
        overlaySelfTestTarget = null
        interventionNote = null
        interventionStatus = null
        interventionSnapshot = null
        panelRefreshScheduled = false
        overlayMode = "none"
        overlayReady = false
        if (root == null) return
        try {
            getSystemService(WindowManager::class.java)?.removeView(root)
        } catch (_: Exception) {
        }
    }

    private fun nodeText(node: AccessibilityNodeInfo): String {
        return (node.text?.toString() ?: "") + " " +
            (node.contentDescription?.toString() ?: "") + " " +
            (node.hintText?.toString() ?: "") + " " +
            (node.viewIdResourceName ?: "")
    }

    private fun findEditableCommentBox(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        val rootBounds = nodeBounds(root)
        var best: AccessibilityNodeInfo? = null
        var bestScore = Int.MIN_VALUE
        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()
            if (node.isEditable) {
                val b = nodeBounds(node)
                val text = nodeText(node)
                var score = 0
                if (node.className?.toString()?.contains("EditText") == true) score += 120
                if (text.contains("评论") || text.contains("说点什么") || text.contains("精彩") || text.contains("写评论")) score += 600
                if (node.isFocused) score += 250
                if (b.centerY() > rootBounds.height() * 0.5) score += 250
                if (b.width() > rootBounds.width() * 0.35) score += 120
                score += b.centerY() / 10
                if (score > bestScore) {
                    bestScore = score
                    best = node
                }
            }
            for (i in 0 until node.childCount) node.getChild(i)?.let { queue.add(it) }
        }
        return best
    }

    private fun findPlaceholderInput(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        val rootBounds = nodeBounds(root)
        val keywords = listOf(
            "说点什么", "写评论", "发评论", "善语结善缘", "发条友善的评论", "Add comment", "发表评论",
            "留下你的精彩评论吧", "留下你的精彩评论", "精彩评论", "写下你的评论", "评论一下", "说点什么吧", "爱评论的人运气都不差"
        )
        var best: AccessibilityNodeInfo? = null
        var bestScore = Int.MIN_VALUE
        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()
            val text = nodeText(node)
            if (keywords.any { text.contains(it) }) {
                val target = clickableAncestor(node) ?: node
                val b = nodeBounds(target)
                var score = b.centerY()
                if (clickableAncestor(node) != null) score += 500
                if (b.centerY() > rootBounds.height() * 0.55) score += 500
                if (b.width() > rootBounds.width() * 0.35) score += 200
                if (score > bestScore) {
                    bestScore = score
                    best = target
                }
            }
            for (i in 0 until node.childCount) node.getChild(i)?.let { queue.add(it) }
        }
        return best
    }

    private fun findCommentEntry(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        val rootBounds = nodeBounds(root)
        val keywords = listOf("评论", "留言", "comment", "Comment")
        var best: AccessibilityNodeInfo? = null
        var bestScore = Int.MIN_VALUE
        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()
            val text = nodeText(node)
            if (keywords.any { text.contains(it) }) {
                val target = clickableAncestor(node) ?: node
                val b = nodeBounds(target)
                var score = 0
                if (clickableAncestor(node) != null) score += 600
                if (b.centerX() > rootBounds.width() * 0.68) score += 500
                if (b.centerY() > rootBounds.height() * 0.3 && b.centerY() < rootBounds.height() * 0.85) score += 250
                if (text.trim() == "评论" || text.contains("评论 ")) score += 200
                if (b.width() <= rootBounds.width() * 0.3 && b.height() <= rootBounds.height() * 0.2) score += 150
                score += b.centerX() / 10
                if (score > bestScore) {
                    bestScore = score
                    best = target
                }
            }
            for (i in 0 until node.childCount) node.getChild(i)?.let { queue.add(it) }
        }
        return best
    }

    private fun nodeBounds(node: AccessibilityNodeInfo): Rect {
        val rect = Rect()
        node.getBoundsInScreen(rect)
        return rect
    }

    private fun clickableAncestor(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var cur: AccessibilityNodeInfo? = node
        repeat(5) {
            val current = cur ?: return null
            if (current.isClickable) return current
            cur = current.parent
        }
        return null
    }

    private fun tapNodeCenter(node: AccessibilityNodeInfo, label: String, onDone: ((Boolean) -> Unit)? = null) {
        val bounds = nodeBounds(node)
        val dm = resources.displayMetrics
        val x = if (dm.widthPixels > 0) bounds.centerX().toFloat() / dm.widthPixels else 0.9f
        val y = if (dm.heightPixels > 0) bounds.centerY().toFloat() / dm.heightPixels else 0.9f
        tapAtFraction(x.coerceIn(0.01f, 0.99f), y.coerceIn(0.01f, 0.99f), label, onDone)
    }

    private fun tapInputRight(input: AccessibilityNodeInfo, label: String, onDone: ((Boolean) -> Unit)? = null) {
        val bounds = nodeBounds(input)
        val dm = resources.displayMetrics
        val xPx = if (bounds.right < dm.widthPixels * 0.88) {
            bounds.right + dm.widthPixels * 0.045f
        } else {
            bounds.right - dm.widthPixels * 0.035f
        }
        val x = if (dm.widthPixels > 0) xPx / dm.widthPixels else 0.94f
        val y = if (dm.heightPixels > 0) bounds.centerY().toFloat() / dm.heightPixels else 0.9f
        tapAtFraction(x.coerceIn(0.01f, 0.99f), y.coerceIn(0.01f, 0.99f), label, onDone)
    }

    private fun findSendByScreenshot(input: AccessibilityNodeInfo, onResult: (Pair<Float, Float>?) -> Unit) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            lastVisionSummary = "截图视觉不可用：系统版本低于 Android 11"
            onResult(null)
            return
        }
        val inputBounds = nodeBounds(input)
        try {
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                java.util.concurrent.Executors.newSingleThreadExecutor(),
                object : AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
                        var point: Pair<Float, Float>? = null
                        try {
                            val hardwareBitmap = Bitmap.wrapHardwareBuffer(screenshot.hardwareBuffer, screenshot.colorSpace)
                            val bitmap = hardwareBitmap?.copy(Bitmap.Config.ARGB_8888, false)
                            if (bitmap != null) {
                                point = findRedSendIcon(bitmap, inputBounds)
                                bitmap.recycle()
                            } else {
                                lastVisionSummary = "截图视觉失败：截图转成可读图片失败"
                            }
                            hardwareBitmap?.recycle()
                        } catch (e: Exception) {
                            lastVisionSummary = "截图视觉失败：${e.message}"
                        } finally {
                            try {
                                screenshot.hardwareBuffer.close()
                            } catch (_: Exception) {
                            }
                        }
                        handler.post { onResult(point) }
                    }

                    override fun onFailure(errorCode: Int) {
                        lastVisionSummary = "截图视觉失败：系统截图错误码 $errorCode"
                        handler.post { onResult(null) }
                    }
                }
            )
        } catch (e: Exception) {
            lastVisionSummary = "截图视觉失败：${e.message}"
            onResult(null)
        }
    }

    private fun findRedSendIcon(bitmap: Bitmap, inputBounds: Rect): Pair<Float, Float>? {
        val width = bitmap.width
        val height = bitmap.height
        if (width <= 0 || height <= 0) return null
        val xStart = maxOf(0, inputBounds.right - (width * 0.24f).toInt())
        val xEnd = width
        val yStart = maxOf(0, inputBounds.centerY() - (height * 0.09f).toInt())
        val yEnd = minOf(height, inputBounds.centerY() + (height * 0.09f).toInt())
        var count = 0
        var sumX = 0L
        var sumY = 0L
        val step = 3
        var y = yStart
        while (y < yEnd) {
            var x = xStart
            while (x < xEnd) {
                val pixel = bitmap.getPixel(x, y)
                val r = Color.red(pixel)
                val g = Color.green(pixel)
                val b = Color.blue(pixel)
                if (r > 165 && g < 115 && b < 135 && r - g > 65) {
                    count++
                    sumX += x
                    sumY += y
                }
                x += step
            }
            y += step
        }
        if (count < 25) {
            lastVisionSummary = "截图视觉：输入框右侧没找到红色发送图标（红色像素样本=$count）"
            return null
        }
        val cx = (sumX / count).toFloat() / width
        val cy = (sumY / count).toFloat() / height
        lastVisionSummary = "截图视觉：找到红色发送图标候选 x=${"%.3f".format(cx)} y=${"%.3f".format(cy)} 红色像素样本=$count"
        return cx.coerceIn(0.01f, 0.99f) to cy.coerceIn(0.01f, 0.99f)
    }

    /** 找发送键：只认可点击且可用的控件；文字发送键优先，图标发送键按输入框右侧位置匹配。 */
    private fun findSendButton(root: AccessibilityNodeInfo, input: AccessibilityNodeInfo?): Pair<AccessibilityNodeInfo, String>? {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        val keywords = listOf("发送", "发布", "发表", "Send", "Post")
        val all = mutableListOf<AccessibilityNodeInfo>()
        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()
            all.add(node)
            for (i in 0 until node.childCount) node.getChild(i)?.let { queue.add(it) }
        }
        val rootBounds = nodeBounds(root)
        val inputBounds = input?.let { nodeBounds(it) }
        var best: AccessibilityNodeInfo? = null
        var bestMethod = ""
        var bestScore = Int.MIN_VALUE
        for (node in all) {
            if (node === input) continue
            val clickable = clickableAncestor(node)
            if (clickable != null && !clickable.isEnabled) continue
            val target = clickable ?: node
            val b = nodeBounds(target)
            if (b.width() <= 0 || b.height() <= 0) continue
            val combinedText = nodeText(node) + " " + nodeText(target)
            val textMatch = keywords.any { combinedText.contains(it) }
            val nearInput = inputBounds == null ||
                (b.centerX() > inputBounds.centerX() && kotlin.math.abs(b.centerY() - inputBounds.centerY()) <= maxOf(180, inputBounds.height() * 3))
            val lowerArea = b.centerY() > rootBounds.height() * 0.4
            val verticalDistance = if (inputBounds != null) kotlin.math.abs(b.centerY() - inputBounds.centerY()) else 0
            val clickableBonus = if (clickable != null) 250 else 0
            val score: Int
            val method: String
            if (textMatch && nearInput) {
                score = 1200 + clickableBonus + (if (lowerArea) 100 else 0) - verticalDistance
                method = "文字匹配"
            } else if (textMatch && clickable != null) {
                score = 900 + clickableBonus + (if (lowerArea) 100 else 0) - verticalDistance
                method = "文字匹配"
            } else if (nearInput && lowerArea && b.width() <= rootBounds.width() * 0.3 && b.height() <= rootBounds.height() * 0.16) {
                score = 600 + clickableBonus + b.centerX() - verticalDistance
                method = "输入框右侧图标匹配"
            } else {
                continue
            }
            if (score > bestScore) {
                bestScore = score
                best = target
                bestMethod = method
            }
        }
        return best?.let { it to bestMethod }
    }

    private fun findPublishButton(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        val keywords = listOf("发布", "下一步", "发送", "Post", "Share", "完成")
        var fallback: AccessibilityNodeInfo? = null
        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()
            val text = nodeText(node)
            if (keywords.any { text.contains(it) }) {
                if (text.contains("发布") || text.contains("Post")) return node
                if (fallback == null) fallback = node
            }
            for (i in 0 until node.childCount) node.getChild(i)?.let { queue.add(it) }
        }
        return fallback
    }

    private fun clickNode(node: AccessibilityNodeInfo): Boolean {
        var cur: AccessibilityNodeInfo? = node
        repeat(5) {
            val current = cur ?: return false
            if (current.isClickable && current.isEnabled && current.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            cur = current.parent
        }
        return false
    }

    private fun setText(node: AccessibilityNodeInfo, text: String): Boolean {
        val args = Bundle()
        args.putCharSequence(
            AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
            text
        )
        return node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    private fun inputContains(node: AccessibilityNodeInfo, probe: String): Boolean {
        return node.text?.toString()?.contains(probe) == true
    }

    private fun pasteText(node: AccessibilityNodeInfo, text: String, probe: String): Boolean {
        return try {
            val clipboard = getSystemService(ClipboardManager::class.java) ?: return false
            clipboard.setPrimaryClip(ClipData.newPlainText("automation_comment", text))
            node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            val pasted = node.performAction(AccessibilityNodeInfo.ACTION_PASTE)
            val fresh = rootInActiveWindow?.let { findEditableCommentBox(it) } ?: node
            pasted && inputMatchesComment(fresh.text?.toString() ?: "", text)
        } catch (_: Exception) {
            false
        }
    }

    private fun fillCommentText(node: AccessibilityNodeInfo, text: String, probe: String): Boolean {
        if (setText(node, text)) {
            val afterSet = rootInActiveWindow?.let { findEditableCommentBox(it) } ?: node
            if (inputMatchesComment(afterSet.text?.toString() ?: "", text)) return true
        }
        val fresh = rootInActiveWindow?.let { findEditableCommentBox(it) } ?: node
        if (inputMatchesComment(fresh.text?.toString() ?: "", text)) return true
        pasteTried = true
        return pasteText(fresh, text, probe)
    }

    // ---------- 点位校准浮窗与坐标点击 ----------

    private var calibrationRoot: FrameLayout? = null

    /** 全屏十字线：横线竖线贯穿全屏，圆心就是要保存的点击位置，拖动任意处移动。 */
    private inner class CrosshairView(context: Context, private val labelText: String) : View(context) {
        var cx: Float = 0f
        var cy: Float = 0f
        private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.RED
            style = Paint.Style.STROKE
            strokeWidth = 4f
        }
        private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.RED
            style = Paint.Style.FILL
        }
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.RED
            textSize = 44f
            isFakeBoldText = true
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            canvas.drawLine(0f, cy, width.toFloat(), cy, linePaint)
            canvas.drawLine(cx, 0f, cx, height.toFloat(), linePaint)
            canvas.drawCircle(cx, cy, 70f, linePaint)
            canvas.drawCircle(cx, cy, 10f, dotPaint)
            canvas.drawText(labelText, (cx + 84f).coerceAtMost(width - 260f), (cy - 84f).coerceAtLeast(60f), textPaint)
        }
    }

    /** 语义点位预览：把已保存语义点位显示在悬浮窗里，拖动哪个就更新哪个坐标。 */
    private inner class PreviewView(context: Context, private val platform: String) : View(context) {
        private val dm = resources.displayMetrics
        private val points = PointStore.listSemantic(context, platform).toMutableList()
        private var draggingRole: String? = null
        private var dragX: Float = 0f
        private var dragY: Float = 0f

        private fun colorFor(role: String): Int = when (role) {
            PointStore.ROLE_COMMENT_ENTRY -> Color.GREEN
            PointStore.ROLE_SEND -> Color.RED
            PointStore.ROLE_SEARCH_BOX -> Color.CYAN
            PointStore.ROLE_SEARCH_SUBMIT -> Color.rgb(251, 146, 60)
            PointStore.ROLE_COMMENT_INPUT -> Color.rgb(96, 165, 250)
            PointStore.ROLE_VIDEO_RESULT -> Color.rgb(192, 132, 252)
            else -> Color.YELLOW
        }

        private fun paint(color: Int) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            style = Paint.Style.STROKE
            strokeWidth = 5f
        }
        private fun textPaint(color: Int) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            textSize = 42f
            isFakeBoldText = true
        }

        private fun drawPoint(canvas: Canvas, point: PointStore.SemanticPoint) {
            val x = if (point.role == draggingRole) dragX else point.x * dm.widthPixels
            val y = if (point.role == draggingRole) dragY else point.y * dm.heightPixels
            val color = colorFor(point.role)
            canvas.drawCircle(x, y, 62f, paint(color))
            canvas.drawLine(x - 86f, y, x + 86f, y, paint(color))
            canvas.drawLine(x, y - 86f, x, y + 86f, paint(color))
            canvas.drawText(point.label, (x + 74f).coerceAtMost(width - 260f), (y - 74f).coerceAtLeast(60f), textPaint(color))
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            points.forEach { drawPoint(canvas, it) }
            if (points.isEmpty()) {
                canvas.drawText("这个平台还没配语义点位", 60f, height / 2f, textPaint(Color.RED))
            }
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    val nearest = points.minByOrNull { p ->
                        kotlin.math.hypot(event.x - p.x * dm.widthPixels, event.y - p.y * dm.heightPixels)
                    }
                    val dist = nearest?.let { kotlin.math.hypot(event.x - it.x * dm.widthPixels, event.y - it.y * dm.heightPixels) } ?: Float.MAX_VALUE
                    draggingRole = if (dist < 240f) nearest?.role else null
                    dragX = event.x
                    dragY = event.y
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (draggingRole != null) {
                        dragX = event.x
                        dragY = event.y
                        invalidate()
                    }
                    return true
                }
                MotionEvent.ACTION_UP -> {
                    val role = draggingRole
                    draggingRole = null
                    if (role != null && width > 0 && height > 0) {
                        val fx = dragX / width
                        val fy = dragY / height
                        val ok = PointStore.updateCoordinate(this@AutomationService, platform, role, fx, fy)
                        TaskStore.appendLog(this@AutomationService, "语义点位坐标已更新：$platform ${PointStore.roleDisplayName(role)} X ${(fx * 100).toInt()}% · Y ${(fy * 100).toInt()}% 保存=$ok；请再点“测试点位点击”验证真实转换")
                        val idx = points.indexOfFirst { it.role == role }
                        if (idx >= 0) points[idx] = points[idx].copy(x = fx, y = fy)
                        invalidate()
                    }
                    return true
                }
            }
            return super.onTouchEvent(event)
        }
    }

    private fun overlayParams() = WindowManager.LayoutParams(
        WindowManager.LayoutParams.MATCH_PARENT,
        WindowManager.LayoutParams.MATCH_PARENT,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
        PixelFormat.TRANSLUCENT
    ).apply { gravity = Gravity.TOP or Gravity.START }

    private fun topBar(labelText: String, buttons: List<Button>): LinearLayout {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.argb(210, 0, 0, 0))
            setPadding(24, 16, 24, 16)
        }
        val label = TextView(this).apply {
            text = labelText
            setTextColor(Color.WHITE)
            textSize = 14f
        }
        bar.addView(label, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        buttons.forEach { bar.addView(it) }
        return bar
    }

    fun showCalibration(platform: String, kind: String) {
        removeCalibration()
        val wm = getSystemService(WindowManager::class.java) ?: return
        val root = FrameLayout(this)
        val role = PointStore.kindToRole(kind)
        val kindName = PointStore.roleDisplayName(role)
        val cross = CrosshairView(this, kindName)
        val saved = PointStore.loadSemantic(this, platform, role)
        root.post {
            cross.cx = (saved?.x ?: 0.5f) * root.width
            cross.cy = (saved?.y ?: 0.5f) * root.height
            cross.invalidate()
        }
        cross.setOnTouchListener { _, event ->
            if (event.action == MotionEvent.ACTION_DOWN || event.action == MotionEvent.ACTION_MOVE) {
                cross.cx = event.x.coerceIn(0f, root.width.toFloat())
                cross.cy = event.y.coerceIn(0f, root.height.toFloat())
                cross.invalidate()
            }
            true
        }
        fun nudge(dx: Float, dy: Float) {
            cross.cx = (cross.cx + dx).coerceIn(0f, root.width.toFloat())
            cross.cy = (cross.cy + dy).coerceIn(0f, root.height.toFloat())
            cross.invalidate()
        }
        val saveBtn = Button(this).apply {
            text = "保存点位"
            setOnClickListener {
                if (root.width <= 0 || root.height <= 0) {
                    Toast.makeText(this@AutomationService, "校准窗还没准备好，先等一下再保存", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                val fx = cross.cx / root.width
                val fy = cross.cy / root.height
                val pkg = rootInActiveWindow?.packageName?.toString() ?: packageForPlatform(platform)
                val savedOk = PointStore.saveManual(this@AutomationService, platform, pkg, role, fx, fy)
                val verified = PointStore.loadSemantic(this@AutomationService, platform, role)
                if (savedOk && verified != null) {
                    TaskStore.appendLog(
                        this@AutomationService,
                        "语义点位已保存：$platform $kindName X ${(verified.x * 100).toInt()}% · Y ${(verified.y * 100).toInt()}%；这只证明坐标写进去，请再点“测试点位点击”验证真实转换。"
                    )
                    Toast.makeText(this@AutomationService, "语义点位已保存：$platform $kindName", Toast.LENGTH_SHORT).show()
                } else {
                    TaskStore.appendLog(this@AutomationService, "语义点位保存失败：$platform $kindName 没写进去")
                    Toast.makeText(this@AutomationService, "语义点位保存失败", Toast.LENGTH_SHORT).show()
                }
                removeCalibration()
                afterSettingOverlayClosed()
            }
        }
        val cancelBtn = Button(this).apply {
            text = "取消"
            setOnClickListener {
                removeCalibration()
                afterSettingOverlayClosed()
            }
        }
        val barLabel = if (role == PointStore.ROLE_SEND) {
            "$platform $kindName：先打开键盘让发送键可见，再对准发送键中心"
        } else {
            "$platform $kindName：十字圆心对准按键中心"
        }
        val bar = topBar(barLabel, listOf(saveBtn, cancelBtn))
        val nudgeBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.argb(180, 0, 0, 0))
            setPadding(24, 8, 24, 8)
        }
        listOf("←" to (-6f to 0f), "→" to (6f to 0f), "↑" to (0f to -6f), "↓" to (0f to 6f)).forEach { (label, d) ->
            nudgeBar.addView(Button(this).apply {
                text = label
                setOnClickListener { nudge(d.first, d.second) }
            })
        }
        val bottom = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        bottom.addView(nudgeBar)
        root.addView(cross, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        root.addView(bar, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP))
        root.addView(bottom, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
        try {
            wm.addView(root, overlayParams())
            calibrationRoot = root
            val warning = if (role == PointStore.ROLE_SEND) "发送键要在键盘打开、发送键可见时校准；" else ""
            TaskStore.appendLog(this, "校准悬浮窗已打开：$platform $kindName，$warning 切到 $platform 视频页，十字圆心对准按键中心点保存。")
        } catch (e: Exception) {
            TaskStore.appendLog(this, "校准悬浮窗打开失败：${e.message}")
        }
    }

    /** 点位预览悬浮窗：把已保存的评论点、发送点直接显示在平台界面上，拖动即可改。 */
    fun showPointPreview(platform: String) {
        removeCalibration()
        val wm = getSystemService(WindowManager::class.java) ?: return
        val root = FrameLayout(this)
        val preview = PreviewView(this, platform)
        val closeBtn = Button(this).apply {
            text = "关闭悬浮窗"
            setOnClickListener {
                removeCalibration()
                showMiniOverlay()
            }
        }
        val bar = topBar("$platform 语义点位悬浮窗：拖动可改坐标，改后必须测试点位点击", listOf(closeBtn))
        root.addView(preview, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        root.addView(bar, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP))
        try {
            wm.addView(root, overlayParams())
            calibrationRoot = root
            TaskStore.appendLog(this, "点位悬浮窗已打开：$platform，切到 $platform 视频页就能看到评论点和发送点对的位置。")
        } catch (e: Exception) {
            TaskStore.appendLog(this, "点位悬浮窗打开失败：${e.message}")
        }
    }

    private fun removeCalibration() {
        val root = calibrationRoot ?: return
        calibrationRoot = null
        try {
            getSystemService(WindowManager::class.java)?.removeView(root)
        } catch (_: Exception) {
        }
    }

    private fun afterSettingOverlayClosed() {
        if (pausedForHuman) {
            showInterventionPanel(lastFailureReason.ifBlank { "悬浮控制窗：点位和状态已更新" })
        } else {
            showMiniOverlay()
        }
    }


    private fun runTriggerSelfTestInternal(xPx: Int, yPx: Int, source: String, onResult: (Boolean, String) -> Unit) {
        if (xPx <= 0 || yPx <= 0) {
            triggerSelfTestPassed = false
            triggerSelfTestStatus = "触发自检失败：检测目标坐标无效（X=$xPx Y=$yPx）"
            TaskStore.appendLog(this, triggerSelfTestStatus)
            onResult(false, triggerSelfTestStatus)
            return
        }
        pendingSelfTestStartedAt = System.currentTimeMillis()
        pendingSelfTestSource = source
        triggerSelfTestPassed = false
        triggerSelfTestStatus = "触发自检进行中：正在向$source 派发无障碍手势（X=$xPx Y=$yPx）"
        TaskStore.appendLog(this, "触发自检开始：期望手势完成且$source 回显，目标坐标 X=$xPx Y=$yPx")
        tapAtPixel(xPx.toFloat(), yPx.toFloat(), "触发自检", suspendOwnOverlays = source != "悬浮窗检测区") { gestureOk ->
            if (!gestureOk) {
                triggerSelfTestPassed = false
                triggerSelfTestStatus = "触发自检失败：手势未完成（派发失败或被系统取消），检测目标没有可信回显"
                TaskStore.appendLog(this, triggerSelfTestStatus)
                onResult(false, triggerSelfTestStatus)
                return@tapAtPixel
            }
            handler.postDelayed({
                val echoOk = lastTriggerEchoAtMillis >= pendingSelfTestStartedAt && lastTriggerEchoSource == source
                if (echoOk) {
                    triggerSelfTestPassed = true
                    triggerSelfTestAtMillis = System.currentTimeMillis()
                    triggerSelfTestStatus = "触发自检通过：手势完成且$source 已回显，时间=${timeText(lastTriggerEchoAtMillis)}"
                } else {
                    triggerSelfTestPassed = false
                    triggerSelfTestStatus = "触发自检失败：手势已完成，但$source 没有回显（期望回显来源=$source，实际来源=${lastTriggerEchoSource.ifBlank { "无" }}；目标可能不在前台、坐标不对或被遮挡）"
                }
                TaskStore.appendLog(this, triggerSelfTestStatus)
                onResult(triggerSelfTestPassed, triggerSelfTestStatus)
            }, 900L)
        }
    }

    private fun runOverlayTriggerSelfTest() {
        val target = overlaySelfTestTarget
        if (target == null || target.width <= 0 || target.height <= 0) {
            triggerSelfTestPassed = false
            triggerSelfTestStatus = "触发自检失败：悬浮窗检测区还没显示或尺寸为 0"
            TaskStore.appendLog(this, triggerSelfTestStatus)
            updateInterventionPanel()
            return
        }
        val loc = IntArray(2)
        target.getLocationOnScreen(loc)
        val cx = loc[0] + target.width / 2
        val cy = loc[1] + target.height / 2
        target.text = "触发检测区：等待回显"
        runTriggerSelfTestInternal(cx, cy, "悬浮窗检测区") { ok, message ->
            overlaySelfTestTarget?.text = if (ok) {
                "触发检测区：已回显 ${timeText(lastTriggerEchoAtMillis)}"
            } else {
                "触发检测区：未回显"
            }
            Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
            updateInterventionPanel()
        }
    }

    private fun dispatchTap(xPx: Float, yPx: Float, label: String, suspendOwnOverlays: Boolean, onDone: ((Boolean) -> Unit)? = null) {
        val dm = resources.displayMetrics
        val fx = if (dm.widthPixels > 0) xPx / dm.widthPixels else 0f
        val fy = if (dm.heightPixels > 0) yPx / dm.heightPixels else 0f
        val coordText = "X=${xPx.toInt()} Y=${yPx.toInt()}（X ${(fx * 100).toInt()}% · Y ${(fy * 100).toInt()}%）"
        var suspended = false
        if (suspendOwnOverlays) {
            removeCalibration()
            removeMemoryMarkers()
            if (interventionRoot != null) {
                removeIntervention()
                suspended = true
            }
            TaskStore.appendLog(this, "$label：点位真实点击验证，点击前已移除校准/预览、记忆标点和自身悬浮层，避免拦截手势（$coordText）")
        }
        gestureInProgress = true
        val path = Path().apply {
            moveTo(xPx, yPx)
            lineTo(xPx, yPx)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 120))
            .build()
        var finished = false
        fun restoreOverlay() {
            if (memoryActive) {
                showMemoryBar()
                return
            }
            if (memoryReplayRunning) {
                showMiniOverlay()
                showMemoryMarkers()
                return
            }
            if (!suspended) return
            if (pausedForHuman) {
                showInterventionPanel(panelReason.ifBlank { lastFailureReason.ifBlank { "悬浮控制窗" } })
            } else if (!syncActive) {
                showMiniOverlay()
            }
        }
        fun finish(ok: Boolean, message: String) {
            if (finished) return
            finished = true
            gestureInProgress = false
            TaskStore.appendLog(this@AutomationService, message)
            restoreOverlay()
            onDone?.invoke(ok)
        }
        val dispatched = dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                finish(true, "$label：手势已完成（$coordText）")
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                finish(false, "$label：手势被系统取消（$coordText）")
            }
        }, handler)
        if (!dispatched) {
            finish(false, "$label：手势派发失败（$coordText）")
        } else {
            TaskStore.appendLog(this, "$label：手势已派发，等待系统完成回调（$coordText）")
        }
    }

    private fun tapAtPixel(xPx: Float, yPx: Float, label: String, suspendOwnOverlays: Boolean = true, onDone: ((Boolean) -> Unit)? = null) {
        dispatchTap(xPx, yPx, label, suspendOwnOverlays, onDone)
    }

    /** 按保存的屏幕比例真实点击一次（手势注入，点的是屏幕坐标），并等待系统完成/取消回调。 */
    private fun tapAtFraction(x: Float, y: Float, label: String, onDone: ((Boolean) -> Unit)? = null) {
        val dm = resources.displayMetrics
        val px = x.coerceIn(0f, 1f) * dm.widthPixels
        val py = y.coerceIn(0f, 1f) * dm.heightPixels
        dispatchTap(px, py, label, suspendOwnOverlays = true, onDone = onDone)
    }

    override fun onInterrupt() {
        running = false
        publishRunning = false
    }

    override fun onUnbind(intent: Intent?): Boolean {
        syncActive = false
        memoryActive = false
        memoryReplayRunning = false
        searchRunning = false
        loopRunning = false
        removeCalibration()
        removeMemoryMarkers()
        removeIntervention()
        overlayReady = false
        overlayStatus = "悬浮按钮已移除：无障碍服务已解绑"
        triggerSelfTestPassed = false
        triggerSelfTestStatus = "触发自检未通过：无障碍服务已解绑"
        instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        syncActive = false
        memoryActive = false
        memoryReplayRunning = false
        searchRunning = false
        loopRunning = false
        removeCalibration()
        removeMemoryMarkers()
        removeIntervention()
        overlayReady = false
        overlayStatus = "悬浮按钮已移除：无障碍服务已销毁"
        triggerSelfTestPassed = false
        triggerSelfTestStatus = "触发自检未通过：无障碍服务已销毁"
        super.onDestroy()
        instance = null
    }
}
