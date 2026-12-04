package com.response.capture

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** 自动化捕捉请求入口（签名权限保护）：转交 CaptureService 扫描点位。 */
class CaptureReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_CAPTURE_STEP) return
        val requestId = intent.getStringExtra(CaptureService.EXTRA_REQUEST_ID).orEmpty()
        val step = intent.getStringExtra(CaptureService.EXTRA_STEP).orEmpty()
        val platform = intent.getStringExtra(CaptureService.EXTRA_PLATFORM).orEmpty()
        val targetPackage = intent.getStringExtra(CaptureService.EXTRA_TARGET_PACKAGE).orEmpty()
        val service = CaptureService.instance
        if (service == null) {
            CaptureLog.append(context, "响应器收到请求但服务未开启：request_id=$requestId step=$step；下一步：开启响应器无障碍服务")
            val reply = Intent(CaptureService.ACTION_RESPONDER_POINT).apply {
                setPackage(CaptureService.AUTOMATION_PACKAGE)
                putExtra(CaptureService.EXTRA_REQUEST_ID, requestId)
                putExtra(CaptureService.EXTRA_STEP, step)
                putExtra(CaptureService.EXTRA_FOUND, false)
                putExtra(CaptureService.EXTRA_X_FRAC, -1f)
                putExtra(CaptureService.EXTRA_Y_FRAC, -1f)
                putExtra(CaptureService.EXTRA_EVIDENCE, "")
                putExtra(CaptureService.EXTRA_VISIBLE_SAMPLE, "响应器服务未开启")
            }
            context.sendBroadcast(reply)
            return
        }
        service.captureStep(requestId, step, platform, targetPackage)
    }

    companion object {
        const val ACTION_CAPTURE_STEP = "com.response.capture.CAPTURE_STEP"
    }
}
