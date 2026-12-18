package com.automation.work

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * 内置响应器捕捉服务：与独立响应器（com.response.capture）同一套捕捉逻辑，
 * 只扫描当前页面找点位并回传坐标，不点击、不输入、不发送。
 * 收到捕捉请求后轮询 UI 树最多 8 秒，命中回传中心坐标（屏幕分数），
 * 未命中回传实际可见文字样本。
 *
 * 安全红线：本服务 canPerformGestures=false，永远不执行手势；
 * 只有 AutomationService（自动化屏幕控制）才能点击/输入/发送。
 */
class EmbeddedCaptureService : AccessibilityService() {

    private val handler = Handler(Looper.getMainLooper())

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        CoordStore.appendLog(this, "内置响应器服务已连接：等待自动化捕捉请求")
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
        pollForPoint(requestId, step, platform, targetPackage, 0)
    }

    private fun stepLabel(step: String): String = when (step) {
        EmbeddedPointMatcher.STEP_COMMENT_ENTRY -> "评论点"
        EmbeddedPointMatcher.STEP_INPUT -> "输入点"
        EmbeddedPointMatcher.STEP_SEND -> "发送点"
        EmbeddedPointMatcher.STEP_SEARCH_ENTRY -> "搜索点"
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
        val match = EmbeddedPointMatcher.match(step, nodes)
        if (match != null) {
            val (dispW, dispH) = displaySize()
            val centerX = (match.node.tapLeft + match.node.tapRight) / 2f
            val centerY = (match.node.tapTop + match.node.tapBottom) / 2f
            val xFrac = if (dispW > 0) (centerX / dispW).coerceIn(0f, 1f) else -1f
            val yFrac = if (dispH > 0) (centerY / dispH).coerceIn(0f, 1f) else -1f
            CoordStore.appendLog(this, "响应器已捕捉：${stepLabel(step)} ${match.evidence}")
            reply(requestId, step, true, xFrac, yFrac, match.evidence, "")
            return
        }
        if (attempt >= 32) {
            val sample = EmbeddedPointMatcher.visibleSample(nodes).ifBlank {
                "前台=${foreground.ifBlank { "未知" }}，无可见文字"
            }
            CoordStore.appendLog(this, "响应器未捕捉到：${stepLabel(step)} 可见=$sample")
            reply(requestId, step, false, -1f, -1f, "", sample)
            return
        }
        handler.postDelayed({ pollForPoint(requestId, step, platform, targetPackage, attempt + 1) }, 250L)
    }

    private fun collectNodes(root: AccessibilityNodeInfo): List<EmbeddedNodeSnapshot> {
        val result = mutableListOf<EmbeddedNodeSnapshot>()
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
                EmbeddedNodeSnapshot(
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
        val intent = Intent(ResponderPointReceiver.ACTION_RESPONDER_POINT).apply {
            setPackage(packageName)
            putExtra(ResponderPointReceiver.EXTRA_REQUEST_ID, requestId)
            putExtra(ResponderPointReceiver.EXTRA_STEP, step)
            putExtra(ResponderPointReceiver.EXTRA_FOUND, found)
            putExtra(ResponderPointReceiver.EXTRA_X_FRAC, xFrac)
            putExtra(ResponderPointReceiver.EXTRA_Y_FRAC, yFrac)
            putExtra(ResponderPointReceiver.EXTRA_EVIDENCE, evidence)
            putExtra(ResponderPointReceiver.EXTRA_VISIBLE_SAMPLE, visibleSample)
        }
        sendBroadcast(intent)
    }

    companion object {
        @Volatile
        var instance: EmbeddedCaptureService? = null
            private set
    }
}

/**
 * 捕捉路由：内置响应器优先，独立响应器（com.response.capture）兜底。
 * 内置服务已连接时直接进程内调用，不走广播；内置未开启时才走外部广播，
 * 且外部未安装/未开启时返回确切原因，不静默失败。
 */
object CaptureRouter {

    sealed class Route {
        /** 内置响应器已接手（进程内直接调用）。 */
        object Embedded : Route()
        /** 独立响应器已接手（广播到 com.response.capture）。 */
        object External : Route()
        /** 两路都不可用：reason 写明哪一步缺了。 */
        data class Unavailable(val reason: String) : Route()
    }

    /** 内置捕捉服务是否在无障碍已开启列表里。 */
    fun embeddedEnabled(context: Context): Boolean =
        enabledServices(context).contains("EmbeddedCaptureService")

    /** 独立响应器捕捉服务是否在无障碍已开启列表里。 */
    fun externalEnabled(context: Context): Boolean =
        enabledServices(context).contains(ResponderPointReceiver.RESPONDER_PACKAGE)

    private fun enabledServices(context: Context): String = runCatching {
        Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        )
    }.getOrNull().orEmpty()

    fun requestStep(
        context: Context,
        requestId: String,
        step: String,
        platform: String,
        targetPackage: String
    ): Route {
        val embedded = EmbeddedCaptureService.instance
        if (embedded != null) {
            embedded.captureStep(requestId, step, platform, targetPackage)
            return Route.Embedded
        }
        if (!embeddedEnabled(context)) {
            // 内置服务未开启：先看外部响应器能不能兜底。
            if (InstalledApps.isInstalled(context, ResponderPointReceiver.RESPONDER_PACKAGE) &&
                externalEnabled(context)
            ) {
                return sendExternal(context, requestId, step, platform, targetPackage)
            }
            return Route.Unavailable(
                "内置响应器未开启（期望=响应器捕捉服务（内置）已开启，实际=未开启）；" +
                    "下一步：在无障碍设置开启 响应器捕捉服务（内置）后重试"
            )
        }
        // 已开启但实例还没连上（服务刚启动）：不静默丢请求。
        return Route.Unavailable(
            "内置响应器服务未连接（期望=服务已连接，实际=已开启但未连接）；" +
                "下一步：到无障碍设置关掉再重开 响应器捕捉服务（内置）后重试"
        )
    }

    private fun sendExternal(
        context: Context,
        requestId: String,
        step: String,
        platform: String,
        targetPackage: String
    ): Route {
        val sent = runCatching {
            val intent = Intent(ResponderPointReceiver.ACTION_CAPTURE_STEP).apply {
                setPackage(ResponderPointReceiver.RESPONDER_PACKAGE)
                putExtra(ResponderPointReceiver.EXTRA_REQUEST_ID, requestId)
                putExtra(ResponderPointReceiver.EXTRA_STEP, step)
                putExtra(ResponderPointReceiver.EXTRA_PLATFORM, platform)
                putExtra(ResponderPointReceiver.EXTRA_TARGET_PACKAGE, targetPackage)
            }
            context.sendBroadcast(intent)
            true
        }.getOrDefault(false)
        return if (sent) Route.External else Route.Unavailable(
            "响应器请求发送失败（期望=广播发出，实际=发送异常）；下一步：重启手机后重试"
        )
    }
}
