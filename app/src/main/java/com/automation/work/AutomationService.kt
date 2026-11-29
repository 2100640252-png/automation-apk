package com.automation.work

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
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
    private var lastForegroundPackage: String = ""
    private var executionCancelled = false

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        statusLine = "无障碍已连接，悬浮窗就绪"
        CoordStore.appendLog(this, "无障碍已连接：坐标引擎就绪")
        showChip()
        notifyState()
    }

    override fun onUnbind(intent: Intent?): Boolean {
        removeAllOverlays()
        instance = null
        statusLine = "无障碍未连接"
        notifyState()
        return super.onUnbind(intent)
    }

    override fun onInterrupt() {}

    // ---------------- 标记记录 ----------------
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val pkg = event.packageName?.toString() ?: ""
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && pkg.isNotBlank()) {
            lastForegroundPackage = pkg
        }
        val category = recordingCategory ?: return
        if (captureView != null) return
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
            name = CoordStore.nextDefaultName(this, category),
            action = if (isLong) StepAction.LONG_PRESS else StepAction.TAP,
            xFrac = xFrac,
            yFrac = yFrac,
            durationMs = if (isLong) 650L else 60L
        )
        val steps = CoordStore.addStep(this, category, step)
        statusLine = "标记中：${category.label} 已记 ${steps.size} 个点"
        CoordStore.appendLog(this, "标记记录：${category.label} ${step.describe()}")
        showFeedbackDot(xFrac, yFrac, steps.size.toString())
        updatePanelStatus()
        notifyState()
    }

    fun startRecording(category: CoordCategory) {
        currentCategory = category
        recordingCategory = category
        statusLine = "全屏标点监控中：${category.label}，滑动点击会被记录并模拟"
        CoordStore.appendLog(this, "开始标点：${category.label} 全屏监控已开，捕获点击/滑动/长按轨迹并立即模拟")
        showCaptureOverlay()
        updatePanelStatus()
        notifyState()
    }

    fun stopRecording() {
        val category = recordingCategory ?: return
        recordingCategory = null
        removeCaptureOverlay()
        val count = CoordStore.loadSteps(this, category).size
        statusLine = "标记完成：${category.label} 共 $count 个点，可回软件命名（可不命名）"
        CoordStore.appendLog(this, "标记完成：${category.label} 共 $count 个点")
        Toast.makeText(this, "标记完成：${category.label} $count 个点", Toast.LENGTH_SHORT).show()
        updatePanelStatus()
        notifyState()
    }

    // ---------------- 手势执行 ----------------
    fun executeCategory(category: CoordCategory) {
        if (executing) {
            CoordStore.appendLog(this, "执行被拒绝：已有执行进行中")
            return
        }
        currentCategory = category
        val steps = CoordStore.loadSteps(this, category)
        if (steps.isEmpty()) {
            statusLine = "执行失败：${category.label} 没有点位，先标记"
            CoordStore.appendLog(this, "执行失败：${category.label} 点位为空；下一步：先开始标记")
            notifyState()
            return
        }
        val platform = CoordStore.platform(this, category)
        val expectedPackage = PlatformRegistry.packageFor(platform)
        if (expectedPackage.isNotBlank() && lastForegroundPackage.isNotBlank() &&
            lastForegroundPackage != expectedPackage && lastForegroundPackage != packageName
        ) {
            statusLine = "执行停止：当前不在$platform"
            CoordStore.appendLog(
                this,
                "执行停止：期望平台=$platform（$expectedPackage），实际前台=$lastForegroundPackage；下一步：先打开$platform 再执行"
            )
            notifyState()
            return
        }
        executing = true
        executionCancelled = false
        val folder = CoordStore.selectedFolder(this, category)
        statusLine = "执行中：${folder.name} 共 ${steps.size} 步，循环 ${folder.repeatCount} 次"
        CoordStore.appendLog(this, "开始执行：${category.label}/${folder.name} 共 ${steps.size} 步，循环 ${folder.repeatCount} 次，平台=$platform")
        updatePanelStatus()
        notifyState()
        runStep(category, steps, 0, 1, folder.repeatCount)
    }

    fun stopExecution() {
        executionCancelled = true
        executing = false
        statusLine = "执行已停止"
        CoordStore.appendLog(this, "执行被手动停止")
        updatePanelStatus()
        notifyState()
    }

    private fun runStep(category: CoordCategory, steps: List<CoordStep>, index: Int, cycle: Int = 1, repeat: Int = 1) {
        if (executionCancelled) return
        if (index >= steps.size) {
            if (cycle < repeat) {
                CoordStore.appendLog(this, "第${cycle}轮完成，继续第${cycle + 1}/$repeat 轮")
                statusLine = "执行中：第${cycle + 1}/$repeat 轮"
                updatePanelStatus()
                mainHandler.postDelayed({ runStep(category, steps, 0, cycle + 1, repeat) }, 600L)
                return
            }
            executing = false
            statusLine = "执行完成：${category.label} ${steps.size} 步 × $repeat 轮全部派发"
            CoordStore.appendLog(this, "执行完成：${category.label} ${steps.size} 步 × $repeat 轮全部派发完成")
            Toast.makeText(this, "执行完成：${category.label}", Toast.LENGTH_SHORT).show()
            updatePanelStatus()
            notifyState()
            return
        }
        val step = steps[index]
        statusLine = "执行中：第${index + 1}/${steps.size}步 ${step.name}"
        updatePanelStatus()
        notifyState()
        when (step.action) {
            StepAction.WAIT -> {
                mainHandler.postDelayed({ runStep(category, steps, index + 1, cycle, repeat) }, step.durationMs.coerceAtLeast(100L))
            }
            StepAction.INPUT -> runInputStep(category, steps, index, step, cycle, repeat)
            else -> dispatchStepGesture(category, steps, index, step, cycle, repeat)
        }
    }

    private fun dispatchStepGesture(category: CoordCategory, steps: List<CoordStep>, index: Int, step: CoordStep, cycle: Int = 1, repeat: Int = 1) {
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
                        { runStep(category, steps, index + 1, cycle, repeat) },
                        step.delayAfterMs.coerceAtLeast(100L)
                    )
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    setOverlaysTouchable(true)
                    failExecution(category, index, step, "系统取消了手势派发")
                }
            },
            mainHandler
        )
        if (!dispatched) {
            setOverlaysTouchable(true)
            failExecution(category, index, step, "手势派发被系统拒绝（dispatchGesture 返回 false）")
        }
    }

    private fun runInputStep(category: CoordCategory, steps: List<CoordStep>, index: Int, step: CoordStep, cycle: Int = 1, repeat: Int = 1) {
        val text = CoordStore.text(this, category)
        if (text.isBlank()) {
            failExecution(category, index, step, "本分类文字为空，先在软件里填写${category.textLabel}")
            return
        }
        val focused = rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (focused == null || !focused.isEditable) {
            failExecution(category, index, step, "当前没有可输入的焦点框，请先点输入框再执行")
            return
        }
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        val ok = focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        if (ok) {
            CoordStore.appendLog(this, "第${index + 1}步已输入文字：${step.name}")
            mainHandler.postDelayed({ runStep(category, steps, index + 1, cycle, repeat) }, step.delayAfterMs.coerceAtLeast(100L))
        } else {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("automation", text))
            val pasted = focused.performAction(AccessibilityNodeInfo.ACTION_PASTE)
            if (pasted) {
                CoordStore.appendLog(this, "第${index + 1}步已粘贴文字：${step.name}")
                mainHandler.postDelayed({ runStep(category, steps, index + 1, cycle, repeat) }, step.delayAfterMs.coerceAtLeast(100L))
            } else {
                failExecution(category, index, step, "文字写入和粘贴都失败")
            }
        }
    }

    private fun failExecution(category: CoordCategory, index: Int, step: CoordStep, reason: String) {
        executing = false
        val platform = CoordStore.platform(this, category)
        val expectedPackage = PlatformRegistry.packageFor(platform)
        statusLine = "执行停止：第${index + 1}步失败"
        CoordStore.appendLog(
            this,
            "执行失败：第${index + 1}步 ${step.describe()}；原因=$reason；期望平台=$platform（$expectedPackage），实际前台=$lastForegroundPackage；下一步：处理后重新执行"
        )
        Toast.makeText(this, "第${index + 1}步失败：$reason", Toast.LENGTH_LONG).show()
        updatePanelStatus()
        notifyState()
    }

    /** 触碰自测：派发一次指定位置点击，只验证手势通道真实可用。 */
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
            name = CoordStore.nextDefaultName(this, category),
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
        val steps = CoordStore.addStep(this, category, step)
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
        setCaptureVisible(false)
        val dispatched = dispatchGesture(
            gesture,
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    captureReplaying = false
                    setCaptureVisible(recordingCategory != null)
                    CoordStore.appendLog(this@AutomationService, "标点模拟已派发：${step.describe()}")
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    captureReplaying = false
                    setCaptureVisible(recordingCategory != null)
                    CoordStore.appendLog(this@AutomationService, "标点模拟失败：手势被系统取消，${step.describe()}")
                }
            },
            mainHandler
        )
        if (!dispatched) {
            captureReplaying = false
            setCaptureVisible(recordingCategory != null)
            CoordStore.appendLog(this, "标点模拟失败：手势派发被系统拒绝，${step.describe()}")
        }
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
        val categoryBtn = smallButton("分类：${currentCategory.label}") {
            currentCategory = when (currentCategory) {
                CoordCategory.COMMENT -> CoordCategory.PUBLISH
                CoordCategory.PUBLISH -> CoordCategory.SEARCH
                CoordCategory.SEARCH -> CoordCategory.COMMENT
            }
            categoryButton?.text = "分类：${currentCategory.label}"
            updatePanelStatus()
        }
        categoryButton = categoryBtn
        val recordBtn = smallButton("开始标记") {
            if (recordingCategory == null) startRecording(currentCategory) else stopRecording()
        }
        recordButton = recordBtn
        row1.addView(categoryBtn)
        row1.addView(recordBtn)
        val row2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row2.addView(smallButton("执行") { executeCategory(currentCategory) })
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
    }

    private fun updatePanelStatus() {
        mainHandler.post {
            val count = CoordStore.loadSteps(this, currentCategory).size
            val folder = CoordStore.selectedFolder(this, currentCategory)
            panelStatus?.text = "$statusLine\n${currentCategory.label}/${folder.name} 点位：$count 个，循环 ${folder.repeatCount} 次"
            recordButton?.text = if (recordingCategory == null) "开始标记" else "停止标记"
        }
    }

    private fun addSpecialStep(action: StepAction) {
        val step = CoordStep(
            id = CoordStore.newId(),
            name = CoordStore.nextDefaultName(this, currentCategory),
            action = action,
            durationMs = if (action == StepAction.WAIT) 1000L else 0L
        )
        val steps = CoordStore.addStep(this, currentCategory, step)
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
                    name = CoordStore.nextDefaultName(this, currentCategory),
                    action = StepAction.SWIPE,
                    xFrac = swipeStartX, yFrac = swipeStartY,
                    x2Frac = xFrac, y2Frac = yFrac, durationMs = 320L
                )
                val steps = CoordStore.addStep(this, currentCategory, step)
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
                    name = CoordStore.nextDefaultName(this, currentCategory),
                    action = StepAction.TAP,
                    xFrac = xFrac, yFrac = yFrac, durationMs = 90L
                )
                val steps = CoordStore.addStep(this, currentCategory, step)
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
                name = CoordStore.nextDefaultName(this, currentCategory),
                action = StepAction.SWIPE,
                xFrac = swipeStartX,
                yFrac = swipeStartY,
                x2Frac = xFrac,
                y2Frac = yFrac,
                durationMs = 320L
            )
            val steps = CoordStore.addStep(this, currentCategory, step)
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
