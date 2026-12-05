package com.automation.work

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CommentEntryGateTest {

    @Test
    fun preExistingCommentButtonDesc_doesNotCountAsOpened() {
        // 抖音视频页点击前就可见「评论 123」，点偏后文字不变，不能误报已打开
        val before = listOf("评论 123", "点赞 456")
        val after = listOf("评论 123", "点赞 456")
        assertFalse(CommentEntryGate.isCommentAreaOpened(before, after, hasEditable = false))
    }

    @Test
    fun newCommentHintText_countsAsOpened() {
        val before = listOf("评论 123")
        val after = listOf("评论 123", "说点什么...")
        assertTrue(CommentEntryGate.isCommentAreaOpened(before, after, hasEditable = false))
    }

    @Test
    fun newCommentAreaTitle_countsAsOpened() {
        val before = listOf("评论 123")
        val after = listOf("评论 123", "全部评论")
        assertTrue(CommentEntryGate.isCommentAreaOpened(before, after, hasEditable = false))
    }

    @Test
    fun editableNodePresent_countsAsOpened() {
        val before = listOf("评论 123")
        val after = listOf("评论 123")
        assertTrue(CommentEntryGate.isCommentAreaOpened(before, after, hasEditable = true))
    }

    @Test
    fun unrelatedNewText_doesNotCountAsOpened() {
        val before = listOf("评论 123")
        val after = listOf("评论 123", "广告", "作者推荐")
        assertFalse(CommentEntryGate.isCommentAreaOpened(before, after, hasEditable = false))
    }
}
