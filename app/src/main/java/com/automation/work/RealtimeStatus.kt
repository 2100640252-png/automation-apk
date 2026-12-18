package com.automation.work

/**
 * 实时悬浮状态的纯格式化与事件缓冲。
 *
 * AutomationService 负责把这里生成的每一行立即显示到悬浮窗；
 * 这里不做识别、不点击，只保证成功、失败、点击和记录事件说法一致、可测试。
 */
object RealtimeStatusFormatter {
    fun recognizing(roleLabel: String): String = "实时状态：正在识别：$roleLabel"

    fun recognitionSuccess(
        roleLabel: String,
        confidencePercent: Int,
        evidence: String,
        centerPercent: String = ""
    ): String {
        val center = centerPercent.takeIf { it.isNotBlank() }?.let { " 位置=$it" }.orEmpty()
        return "识别成功：$roleLabel ${confidencePercent.coerceIn(0, 100)}% 证据=${evidence.ifBlank { "无" }}$center"
    }

    fun recognitionFailure(roleLabel: String, reason: String, candidates: String = ""): String {
        val candidateText = candidates.takeIf { it.isNotBlank() }?.let { " 候选=$it" }.orEmpty()
        return "识别失败：$roleLabel，原因=${reason.ifBlank { "未找到足够证据" }}$candidateText"
    }

    fun clicked(label: String, xFrac: Float, yFrac: Float, recognizedAs: String = ""): String {
        val role = recognizedAs.takeIf { it.isNotBlank() }?.let { "，识别为=$it" }.orEmpty()
        return "已点击：$label (${(xFrac.coerceIn(0f, 1f) * 100).toInt()}%,${(yFrac.coerceIn(0f, 1f) * 100).toInt()}%)$role"
    }

    fun pageChanged(success: Boolean, detail: String): String =
        if (success) "页面变化：成功，$detail" else "页面变化：失败，$detail"

    fun recorded(summary: String): String =
        if (summary.startsWith("已记录")) summary else "已记录：$summary"

    fun saveFailure(error: String): String =
        "记录保存失败：$error；下一步：检查应用存储后重试，未按已记录计"

    fun inputWritten(label: String, text: String): String =
        "输入成功：$label 已写入「${text.take(40)}」并回读确认"

    fun inputFailure(label: String, expected: String, actual: String): String =
        "输入失败：$label，期望「${expected.take(40)}」，实际「${actual.take(40)}」；下一步：手动点输入框后重试"
}

class RealtimeEventBuffer(private val maxEvents: Int = 8) {
    private val events = ArrayDeque<String>()
    var expandedReport: String = ""
        private set

    fun add(event: String): List<String> {
        val clean = event.trim()
        if (clean.isBlank()) return snapshot()
        if (events.lastOrNull() != clean) events.addLast(clean)
        while (events.size > maxEvents) events.removeFirst()
        return snapshot()
    }

    fun setReport(report: String): List<String> {
        expandedReport = report.trim()
        return snapshot(expanded = true)
    }

    fun snapshot(expanded: Boolean = false): List<String> =
        if (expanded && expandedReport.isNotBlank()) {
            expandedReport.lines().filter { it.isNotBlank() }
        } else {
            events.toList()
        }

    fun render(expanded: Boolean = false, compactLimit: Int = 4): String {
        val lines = snapshot(expanded)
        val shown = if (expanded) lines else lines.takeLast(compactLimit)
        return shown.joinToString("\n").ifBlank { "实时状态：等待操作" }
    }
}
