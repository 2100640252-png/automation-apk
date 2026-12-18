package com.automation.work

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** v5.8.2 内部反馈通道：一键生成、复制、保存，并通过系统分享把文本暂存进 Muse。 */
data class FeedbackShareTarget(val label: String, val packageName: String, val className: String)

data class FeedbackShareSpec(
    val action: String,
    val type: String,
    val subject: String,
    val text: String,
    val chooserTitle: String
)

object FeedbackChannelLogic {
    const val MAX_PACKAGE_CHARS = 24_000

    fun shareSpec(text: String): FeedbackShareSpec = FeedbackShareSpec(
        action = Intent.ACTION_SEND,
        type = "text/plain",
        subject = "反馈包：发给Muse",
        text = text,
        chooserTitle = "反馈给Muse：请选择Muse发送"
    )

    fun chooseMuseTarget(targets: List<FeedbackShareTarget>): FeedbackShareTarget? =
        targets.firstOrNull {
            it.label.contains("muse", ignoreCase = true) ||
                it.packageName.contains("muse", ignoreCase = true) ||
                it.className.contains("muse", ignoreCase = true)
        }

    /**
     * 有界组装：头部、队列、最近失败、诊断优先保留；日志最后加入并先截断，
     * 避免长日志把真正有用的诊断挤出分享文本。
     */
    fun boundedPackage(
        header: String,
        queueStatus: String,
        lastFailure: String,
        diagnostic: String,
        checks: String,
        logs: List<String>,
        maxChars: Int = MAX_PACKAGE_CHARS
    ): String {
        val priority = buildString {
            appendLine(header.trim())
            appendLine("连续发送队列状态：${queueStatus.ifBlank { "无队列" }}")
            appendLine("最近失败：${lastFailure.ifBlank { "无" }}")
            if (diagnostic.isNotBlank()) {
                appendLine("最近输入/发送识别诊断：")
                appendLine(diagnostic.trim())
            }
            appendLine("检查结果：")
            appendLine(checks.trim())
        }.trim()
        if (priority.length >= maxChars) {
            return priority.take(maxChars - 30).trimEnd() + "\n…（反馈包已截断，诊断优先保留）"
        }
        val logHeader = "\n最近日志：\n"
        val room = maxChars - priority.length - logHeader.length
        if (room <= 0) return priority
        val logText = logs.joinToString("\n") { it.take(600) }
        val keptLogs = if (logText.length <= room) logText else {
            "…（较早日志已截断）\n" + logText.takeLast((room - 20).coerceAtLeast(0))
        }
        return priority + logHeader + keptLogs
    }
}

object GestureRetryPolicy {
    const val MAX_RETRIES = 2
    fun shouldRetry(attempt: Int, cancelledOrRejected: Boolean): Boolean =
        cancelledOrRejected && attempt < MAX_RETRIES
    fun delayMs(attempt: Int): Long = if (attempt <= 0) 350L else 700L
}

object SearchPageGate {
    /** 搜索页证据：顶部搜索输入框，或键盘打开且有获焦输入框。底部评论框获焦不算。 */
    fun isSearchPageOpened(
        topSearchInput: Boolean,
        focusedEditableTopFraction: Float?,
        keyboardPresent: Boolean,
        anyFocusedEditable: Boolean
    ): Boolean = topSearchInput ||
        (focusedEditableTopFraction != null && focusedEditableTopFraction <= 0.40f) ||
        (keyboardPresent && anyFocusedEditable)
}

object FeedbackChannel {
    data class Result(val text: String, val message: String, val directToMuse: Boolean)

    fun send(context: Context, userCommand: String): Result {
        val pkg = MasterDiagnostics.buildFeedbackPackage(
            context, MasterDiagnostics.snapshot(context), userCommand
        )
        return shareText(context, pkg)
    }

    fun shareText(context: Context, pkg: String): Result {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        runCatching {
            clipboard?.setPrimaryClip(ClipData.newPlainText("反馈包：发给Muse", pkg))
        }
        val saved = saveToAppFiles(context, pkg)
        val spec = FeedbackChannelLogic.shareSpec(pkg)
        val base = Intent(spec.action).apply {
            type = spec.type
            putExtra(Intent.EXTRA_SUBJECT, spec.subject)
            putExtra(Intent.EXTRA_TEXT, spec.text)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val targets = queryTargets(context, base)
        val muse = FeedbackChannelLogic.chooseMuseTarget(targets)
        val savedText = if (saved != null) "已保存到应用文件 ${saved.name}" else "应用文件保存失败"
        return if (muse != null) {
            val direct = Intent(base).apply {
                component = ComponentName(muse.packageName, muse.className)
            }
            runCatching { context.startActivity(direct) }
                .map {
                    Result(
                        pkg,
                        "反馈包已生成、已复制、$savedText；已打开Muse分享入口，请在Muse里点发送",
                        directToMuse = true
                    )
                }
                .getOrElse {
                    startChooser(context, base, spec.chooserTitle)
                    Result(
                        pkg,
                        "反馈包已生成、已复制、$savedText；请选择Muse发送（打开Muse分享入口失败：${it.message}）",
                        directToMuse = false
                    )
                }
        } else {
            startChooser(context, base, spec.chooserTitle)
            Result(
                pkg,
                "反馈包已生成、已复制、$savedText；请选择Muse发送",
                directToMuse = false
            )
        }
    }

    private fun startChooser(context: Context, base: Intent, title: String) {
        val chooser = Intent.createChooser(base, title).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(chooser) }
    }

    private fun queryTargets(context: Context, intent: Intent): List<FeedbackShareTarget> {
        val pm = context.packageManager
        val resolved = runCatching {
            if (Build.VERSION.SDK_INT >= 33) {
                pm.queryIntentActivities(
                    intent,
                    PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_ALL.toLong())
                )
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(intent, PackageManager.MATCH_ALL)
            }
        }.getOrDefault(emptyList())
        return resolved.mapNotNull { info ->
            val activity = info.activityInfo ?: return@mapNotNull null
            FeedbackShareTarget(
                label = runCatching { info.loadLabel(pm).toString() }.getOrDefault(""),
                packageName = activity.packageName.orEmpty(),
                className = activity.name.orEmpty()
            )
        }.filter { it.packageName.isNotBlank() && it.className.isNotBlank() }
    }

    private fun saveToAppFiles(context: Context, pkg: String): File? = runCatching {
        val dir = File(context.filesDir, "feedback").apply { mkdirs() }
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.CHINA).format(Date())
        File(dir, "feedback-$stamp.txt").apply { writeText(pkg) }
    }.getOrNull()
}
