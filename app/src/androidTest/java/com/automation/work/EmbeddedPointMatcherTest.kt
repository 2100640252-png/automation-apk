package com.automation.work

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 内置点位匹配器测试：与独立响应器 PointMatcherTest 同一套用例，
 * 保证内置后的找点行为与独立响应器一致。
 */
@RunWith(AndroidJUnit4::class)
class EmbeddedPointMatcherTest {

    private fun node(
        text: String = "",
        desc: String = "",
        hint: String = "",
        editable: Boolean = false,
        password: Boolean = false,
        focused: Boolean = false,
        clickable: Boolean = false,
        parentClickable: Boolean = false
    ) = EmbeddedNodeSnapshot(
        text = text,
        contentDescription = desc,
        hintText = hint,
        isEditable = editable,
        isPassword = password,
        isFocused = focused,
        isClickable = clickable,
        left = 100, top = 100, right = 300, bottom = 200,
        parentClickable = parentClickable,
        parentLeft = 90, parentTop = 90, parentRight = 310, parentBottom = 210
    )

    @Test
    fun commentEntry_matchesDescWithCount() {
        val nodes = listOf(
            node(desc = "点赞 1.2万", clickable = true),
            node(desc = "评论 345", clickable = true),
            node(text = "分享", clickable = true)
        )
        val match = EmbeddedPointMatcher.match(EmbeddedPointMatcher.STEP_COMMENT_ENTRY, nodes)
        assertNotNull(match)
        assertEquals("评论 345", match!!.evidence)
    }

    @Test
    fun commentEntry_excludesEditable() {
        val nodes = listOf(node(hint = "评论", editable = true))
        assertNull(EmbeddedPointMatcher.match(EmbeddedPointMatcher.STEP_COMMENT_ENTRY, nodes))
    }

    @Test
    fun commentEntry_english() {
        val nodes = listOf(node(desc = "Comments 12", clickable = true))
        val match = EmbeddedPointMatcher.match(EmbeddedPointMatcher.STEP_COMMENT_ENTRY, nodes)
        assertNotNull(match)
        assertEquals("Comments 12", match!!.evidence)
    }

    @Test
    fun input_prefersFocused() {
        val nodes = listOf(
            node(hint = "搜索", editable = true),
            node(hint = "说点什么...", editable = true, focused = true)
        )
        val match = EmbeddedPointMatcher.match(EmbeddedPointMatcher.STEP_INPUT, nodes)
        assertNotNull(match)
        assertEquals("说点什么...", match!!.evidence)
    }

    @Test
    fun input_noneWhenNoEditable() {
        assertNull(EmbeddedPointMatcher.match(EmbeddedPointMatcher.STEP_INPUT, listOf(node(text = "评论"))))
    }

    @Test
    fun send_matchesTextExcludesEditable() {
        val nodes = listOf(
            node(text = "发送", editable = true),
            node(text = "发送", clickable = true)
        )
        val match = EmbeddedPointMatcher.match(EmbeddedPointMatcher.STEP_SEND, nodes)
        assertNotNull(match)
        assertEquals(true, match!!.node.isClickable)
    }

    @Test
    fun send_english() {
        val nodes = listOf(node(desc = "Send", clickable = true))
        assertNotNull(EmbeddedPointMatcher.match(EmbeddedPointMatcher.STEP_SEND, nodes))
    }

    @Test
    fun password_neverMatches() {
        val nodes = listOf(node(text = "发送", password = true, clickable = true))
        assertNull(EmbeddedPointMatcher.match(EmbeddedPointMatcher.STEP_SEND, nodes))
    }

    @Test
    fun clickableAncestor_boundsPreferred() {
        val n = node(desc = "评论", clickable = false, parentClickable = true)
        assertEquals(90, n.tapLeft)
        assertEquals(310, n.tapRight)
    }

    @Test
    fun visibleSample_excludesPasswordAndEditable() {
        val nodes = listOf(
            node(text = "视频标题"),
            node(text = "secret", password = true),
            node(text = "输入内容", editable = true)
        )
        assertEquals("视频标题", EmbeddedPointMatcher.visibleSample(nodes))
    }

    @Test
    fun normalize_fullWidthAndCase() {
        assertEquals("johnsmith", EmbeddedPointMatcher.normalize("Ｊｏｈｎ Smith"))
    }

    @Test
    fun unknownStep_returnsNull() {
        assertNull(EmbeddedPointMatcher.match("PING", listOf(node(text = "发送"))))
    }
}
