package com.automation.work

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * 响应器点位回传入口（签名权限保护）：响应器捕捉到点位后广播到这里，
 * 转交 AutomationService 按 request_id 校验后执行。
 */
class ResponderPointReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_RESPONDER_POINT) return
        val requestId = intent.getStringExtra(EXTRA_REQUEST_ID).orEmpty()
        val step = intent.getStringExtra(EXTRA_STEP).orEmpty()
        val found = intent.getBooleanExtra(EXTRA_FOUND, false)
        val xFrac = intent.getFloatExtra(EXTRA_X_FRAC, -1f)
        val yFrac = intent.getFloatExtra(EXTRA_Y_FRAC, -1f)
        val evidence = intent.getStringExtra(EXTRA_EVIDENCE).orEmpty()
        val sample = intent.getStringExtra(EXTRA_VISIBLE_SAMPLE).orEmpty()
        val service = AutomationService.instance
        if (service == null) {
            CoordStore.appendLog(context, "响应器点位已收到但自动化未连接：request_id=$requestId step=$step；下一步：开启自动化无障碍后重试")
            return
        }
        service.onResponderPoint(requestId, step, found, xFrac, yFrac, evidence, sample)
    }

    companion object {
        const val ACTION_RESPONDER_POINT = "com.automation.work.RESPONDER_POINT"
        const val ACTION_CAPTURE_STEP = "com.response.capture.CAPTURE_STEP"
        const val EXTRA_REQUEST_ID = "request_id"
        const val EXTRA_STEP = "step"
        const val EXTRA_FOUND = "found"
        const val EXTRA_X_FRAC = "x_frac"
        const val EXTRA_Y_FRAC = "y_frac"
        const val EXTRA_EVIDENCE = "evidence"
        const val EXTRA_VISIBLE_SAMPLE = "visible_sample"
        const val EXTRA_PLATFORM = "platform"
        const val EXTRA_TARGET_PACKAGE = "target_package"
        const val RESPONDER_PACKAGE = "com.response.capture"
        const val STEP_COMMENT_ENTRY = "COMMENT_ENTRY"
        const val STEP_INPUT = "INPUT"
        const val STEP_SEND = "SEND"
    }
}
