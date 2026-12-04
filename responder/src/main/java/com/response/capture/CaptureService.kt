package com.response.capture

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * 响应器捕捉服务：只扫描当前页面找点位并回传坐标，不点击、不输入、不发送。
 * 收到自动化 CAPTURE_STEP 请求后轮询 UI 树最多 8 秒，命中回传中心坐标（屏幕分数），
 * 未命中回传实际可见文字样本。
 */
class CaptureService : AccessibilityService() {

    private val handler = Handler(Looper.getMainLooper())

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        CaptureLog.append(this, "响应器服务已连接：等待自动化捕捉请求")
    }

    override fun onUnbind(intent: Intent?): Boolean {
        instance = null
        return super.onUnbind(intent)
    }

    override fun onInterrupt() {}

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // 只在收到捕捉请求时扫描；事件本身不触发任何点击或回传。
    }

    fun captureStep(requestId: String, step: String, platform: String, targetPackage: String) {
        if (!CaptureLog.isListening(this)) {
            reply(requestId, step, false, -1f, -1f, "", "响应器监听已暂停")
            CaptureLog.append(this, "响应器未捕捉到：${stepLabel(step)} 监听已暂停")
            return
        }
        pollForPoint(requestId, step, platform, targetPackage, 0)
    }

    private fun stepLabel(step: String): String = when (step) {
        PointMatcher.STEP_COMMENT_ENTRY -> "评论点"
        PointMatcher.STEP_INPUT -> "输入点"
        PointMatcher.STEP_SEND -> "发送点"
        else -> step
    }

    private fun pollForPoint(
        requestId: String,
        step: String,
        platform: String,
        targetPackage: String,
        attempt: Int
    ) {
        val root = rootInActiveWindow
        val foreground = root?.packageName?.toString().orEmpty()
        val nodes = if (root != null && (targetPackage.isBlank() || foreground == targetPackage)) {
            collectNodes(root)
        } else {
            emptyList()
        }
        val match = PointMatcher.match(step, nodes)
        if (match != null) {
            val (dispW, dispH) = displaySize()
            val centerX = (match.node.tapLeft + match.node.tapRight) / 2f
            val centerY = (match.node.tapTop + match.node.tapBottom) / 2f
            val xFrac = if (dispW > 0) (centerX / dispW).coerceIn(0f, 1f) else -1f
            val yFrac = if (dispH > 0) (centerY / dispH).coerceIn(0f, 1f) else -1f
            CaptureLog.append(this, "响应器已捕捉：${stepLabel(step)} ${match.evidence}")
            reply(requestId, step, true, xFrac, yFrac, match.evidence, "")
            return
        }
        if (attempt >= 32) {
            val sample = PointMatcher.visibleSample(nodes).ifBlank {
                "前台=${foreground.ifBlank { "未知" }}，无可见文字"
            }
            CaptureLog.append(this, "响应器未捕捉到：${stepLabel(step)} 可见=$sample")
            reply(requestId, step, false, -1f, -1f, "", sample)
            return
        }
        handler.postDelayed({ pollForPoint(requestId, step, platform, targetPackage, attempt + 1) }, 250L)
    }

    private fun collectNodes(root: AccessibilityNodeInfo): List<NodeSnapshot> {
        val result = mutableListOf<NodeSnapshot>()
        val stack = ArrayDeque<Pair<AccessibilityNodeInfo, AccessibilityNodeInfo?>>()
        stack.add(root to null)
        var visited = 0
        while (stack.isNotEmpty() && visited < 800) {
            val (node, parent) = stack.removeLast()
            visited++
            val bounds = Rect()
            node.getBoundsInScreen(bounds)
            val parentBounds = Rect()
            parent?.getBoundsInScreen(parentBounds)
            val isPassword = runCatching { node.isPassword }.getOrDefault(false)
            result.add(
                NodeSnapshot(
                    text = if (isPassword) "" else node.text?.toString()?.trim().orEmpty(),
                    contentDescription = node.contentDescription?.toString()?.trim().orEmpty(),
                    hintText = if (android.os.Build.VERSION.SDK_INT >= 26) {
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
                    parentLeft = parentBounds.left,
                    parentTop = parentBounds.top,
                    parentRight = parentBounds.right,
                    parentBottom = parentBounds.bottom
                )
            )
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { stack.add(it to node) }
            }
        }
        return result
    }

    private fun displaySize(): Pair<Int, Int> {
        val metrics = resources.displayMetrics
        return metrics.widthPixels to metrics.heightPixels
    }

    private fun reply(
        requestId: String,
        step: String,
        found: Boolean,
        xFrac: Float,
        yFrac: Float,
        evidence: String,
        visibleSample: String
    ) {
        val intent = Intent(ACTION_RESPONDER_POINT).apply {
            setPackage(AUTOMATION_PACKAGE)
            putExtra(EXTRA_REQUEST_ID, requestId)
            putExtra(EXTRA_STEP, step)
            putExtra(EXTRA_FOUND, found)
            putExtra(EXTRA_X_FRAC, xFrac)
            putExtra(EXTRA_Y_FRAC, yFrac)
            putExtra(EXTRA_EVIDENCE, evidence)
            putExtra(EXTRA_VISIBLE_SAMPLE, visibleSample)
        }
        sendBroadcast(intent)
    }

    companion object {
        @Volatile
        var instance: CaptureService? = null
            private set

        const val ACTION_RESPONDER_POINT = "com.automation.work.RESPONDER_POINT"
        const val AUTOMATION_PACKAGE = "com.automation.work"
        const val EXTRA_REQUEST_ID = "request_id"
        const val EXTRA_STEP = "step"
        const val EXTRA_FOUND = "found"
        const val EXTRA_X_FRAC = "x_frac"
        const val EXTRA_Y_FRAC = "y_frac"
        const val EXTRA_EVIDENCE = "evidence"
        const val EXTRA_VISIBLE_SAMPLE = "visible_sample"
        const val EXTRA_PLATFORM = "platform"
        const val EXTRA_TARGET_PACKAGE = "target_package"
    }
}
