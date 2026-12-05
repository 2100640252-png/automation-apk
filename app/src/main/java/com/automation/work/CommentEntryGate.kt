package com.automation.work

/**
 * 评论区打开判定：只认点击评论点之后新增的可见文字，或评论输入框真的出现。
 * 抖音视频页在点击前就已有评论按钮描述（如「评论 123」），不能用点击后
 * 全量文字是否含「评论」判定，否则点偏也会误报页面已变化。
 */
object CommentEntryGate {

    private val keywords = listOf("评论", "说点什么", "留下")

    fun isCommentAreaOpened(
        before: List<String>,
        afterOutside: List<String>,
        hasEditable: Boolean
    ): Boolean {
        if (hasEditable) return true
        val newTexts = afterOutside.filterNot { it in before }
        return newTexts.any { text -> keywords.any { text.contains(it) } }
    }
}
