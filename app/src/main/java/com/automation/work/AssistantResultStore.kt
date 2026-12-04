package com.automation.work

import android.content.Context

/**
 * 助手结果与待确认消息的进程内回传存储。
 * 自动化服务执行完把结果写这里，助手页面每秒读取回显；
 * 外部软件发来的消息指令只暂存到这里，必须用户在助手页面确认后才发送。
 */
object AssistantResultStore {

    private const val PREFS = "assistant_store_v54"
    private const val KEY_COMMAND = "command"
    private const val KEY_RESULT = "result"
    private const val KEY_PENDING_PLATFORM = "pending_platform"
    private const val KEY_PENDING_RECIPIENT = "pending_recipient"
    private const val KEY_PENDING_MESSAGE = "pending_message"
    private const val KEY_PENDING_SOURCE = "pending_source"

    data class PendingMessage(
        val platformLabel: String,
        val recipient: String,
        val message: String,
        val source: String
    )

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun saveCommand(context: Context, text: String) {
        prefs(context).edit().putString(KEY_COMMAND, text).apply()
    }

    fun command(context: Context): String =
        prefs(context).getString(KEY_COMMAND, "") ?: ""

    fun setResult(context: Context, text: String) {
        prefs(context).edit().putString(KEY_RESULT, text).apply()
    }

    fun result(context: Context): String =
        prefs(context).getString(KEY_RESULT, "") ?: ""

    fun stagePendingMessage(
        context: Context,
        platformLabel: String,
        recipient: String,
        message: String,
        source: String
    ) {
        prefs(context).edit()
            .putString(KEY_PENDING_PLATFORM, platformLabel)
            .putString(KEY_PENDING_RECIPIENT, recipient)
            .putString(KEY_PENDING_MESSAGE, message)
            .putString(KEY_PENDING_SOURCE, source)
            .apply()
    }

    fun pendingMessage(context: Context): PendingMessage? {
        val recipient = prefs(context).getString(KEY_PENDING_RECIPIENT, "") ?: ""
        val message = prefs(context).getString(KEY_PENDING_MESSAGE, "") ?: ""
        if (recipient.isBlank() || message.isBlank()) return null
        return PendingMessage(
            platformLabel = prefs(context).getString(KEY_PENDING_PLATFORM, "") ?: "",
            recipient = recipient,
            message = message,
            source = prefs(context).getString(KEY_PENDING_SOURCE, "") ?: ""
        )
    }

    fun clearPendingMessage(context: Context) {
        prefs(context).edit()
            .remove(KEY_PENDING_PLATFORM)
            .remove(KEY_PENDING_RECIPIENT)
            .remove(KEY_PENDING_MESSAGE)
            .remove(KEY_PENDING_SOURCE)
            .apply()
    }
}
