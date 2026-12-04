package com.automation.work

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * 助手外部指令入口：其他软件可通过广播连接自动化助手。
 *
 * 受签名权限 com.automation.work.permission.ASSISTANT_COMMAND 保护，
 * 只有同签名软件能发。支持 PING / OPEN_PLATFORM / BAIDU_SEARCH 直接转发到
 * 自动化服务同一条执行链；MESSAGE 只暂存待确认，绝不直接发送，
 * 必须用户在自动化助手页面点确认发送。
 */
class AssistantCommandReceiver : BroadcastReceiver() {

    companion object {
        const val ACTION = "com.automation.work.ASSISTANT_COMMAND"
        const val EXTRA_COMMAND_ID = "command_id"
        const val EXTRA_ACTION = "action"
        const val EXTRA_PLATFORM = "platform"
        const val EXTRA_PACKAGE = "package_name"
        const val EXTRA_QUERY = "query"
        const val EXTRA_RECIPIENT = "recipient"
        const val EXTRA_MESSAGE = "message"
    }

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent == null) return
        val commandId = intent.getStringExtra(EXTRA_COMMAND_ID).orEmpty()
        val action = intent.getStringExtra(EXTRA_ACTION).orEmpty().trim().uppercase()
        CoordStore.appendLog(
            context,
            "助手外部指令已接收：action=${action.ifBlank { "空" }} command_id=${commandId.ifBlank { "无" }}"
        )
        val service = AutomationService.instance
        when (action) {
            "PING" -> {
                if (service != null) {
                    service.assistantPing("外部指令 command_id=${commandId.ifBlank { "无" }}")
                } else {
                    AssistantResultStore.setResult(
                        context,
                        "助手未连接：自动化引擎（无障碍）未开启；下一步：打开自动化助手，点开无障碍设置开启 自动化屏幕控制"
                    )
                    CoordStore.appendLog(context, "助手外部指令失败：PING 时无障碍未连接；下一步：开启无障碍后重试")
                }
            }
            "OPEN_PLATFORM" -> {
                val platform = intent.getStringExtra(EXTRA_PLATFORM).orEmpty().trim()
                val pkg = intent.getStringExtra(EXTRA_PACKAGE).orEmpty().trim()
                if (service == null) {
                    AssistantResultStore.setResult(
                        context,
                        "助手打开失败：自动化引擎（无障碍）未开启；下一步：开启无障碍后重试"
                    )
                    CoordStore.appendLog(context, "助手外部指令失败：OPEN_PLATFORM 时无障碍未连接")
                    return
                }
                val label = when {
                    platform.isNotBlank() -> CoordStore.canonicalPlatform(platform)
                    pkg.isNotBlank() -> PlatformRegistry.labelForPackage(pkg) ?: pkg
                    else -> ""
                }
                val targetPkg = pkg.ifBlank { PlatformRegistry.packageFor(label) }
                if (targetPkg.isBlank()) {
                    AssistantResultStore.setResult(
                        context,
                        "助手打开失败：外部指令缺少 platform 或 package_name；下一步：带上平台名或包名重试"
                    )
                    CoordStore.appendLog(context, "助手外部指令失败：OPEN_PLATFORM 缺少平台和包名")
                    return
                }
                service.assistantOpenPlatform(label.ifBlank { targetPkg }, targetPkg, label.ifBlank { targetPkg })
            }
            "BAIDU_SEARCH" -> {
                val query = intent.getStringExtra(EXTRA_QUERY).orEmpty().trim()
                if (query.isBlank()) {
                    AssistantResultStore.setResult(
                        context,
                        "助手搜索失败：外部指令缺少 query；下一步：带上搜索词重试"
                    )
                    CoordStore.appendLog(context, "助手外部指令失败：BAIDU_SEARCH 缺少 query")
                    return
                }
                if (service == null) {
                    AssistantResultStore.setResult(
                        context,
                        "助手搜索失败：自动化引擎（无障碍）未开启；下一步：开启无障碍后重试"
                    )
                    CoordStore.appendLog(context, "助手外部指令失败：BAIDU_SEARCH 时无障碍未连接")
                    return
                }
                service.assistantBaiduSearch(query)
            }
            "MESSAGE" -> {
                val platformRaw = intent.getStringExtra(EXTRA_PLATFORM).orEmpty().trim()
                val platform = if (platformRaw.isBlank()) "" else CoordStore.canonicalPlatform(platformRaw)
                val recipient = intent.getStringExtra(EXTRA_RECIPIENT).orEmpty().trim()
                val message = intent.getStringExtra(EXTRA_MESSAGE).orEmpty().trim()
                if (recipient.isBlank() || message.isBlank()) {
                    AssistantResultStore.setResult(
                        context,
                        "助手外部消息未暂存：缺少 recipient 或 message；下一步：带齐发送人和消息内容重试"
                    )
                    CoordStore.appendLog(context, "助手外部指令失败：MESSAGE 缺少发送人或消息内容")
                    return
                }
                AssistantResultStore.stagePendingMessage(
                    context,
                    platform,
                    recipient,
                    message,
                    "外部指令 command_id=${commandId.ifBlank { "无" }}"
                )
                AssistantResultStore.setResult(
                    context,
                    "外部消息已暂存待确认（未发送）：打开自动化助手，在确认卡核对平台、发送人和消息后点确认发送"
                )
                CoordStore.appendLog(
                    context,
                    "助手外部消息已暂存待确认（未发送）：平台=${platform.ifBlank { "待选择" }} 发送人=$recipient"
                )
            }
            else -> {
                AssistantResultStore.setResult(
                    context,
                    "助手外部指令未识别：action=$action；下一步：使用 PING、OPEN_PLATFORM、BAIDU_SEARCH 或 MESSAGE"
                )
                CoordStore.appendLog(context, "助手外部指令失败：未知 action=$action")
            }
        }
    }
}
