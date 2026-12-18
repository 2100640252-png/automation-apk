package com.automation.work

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SemanticControlMatcherTest {
    private val width = 1080
    private val height = 2400

    private fun node(
        text: String = "",
        desc: String = "",
        hint: String = "",
        viewId: String = "",
        editable: Boolean = false,
        focused: Boolean = false,
        clickable: Boolean = true,
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
        childText: String = ""
    ) = EmbeddedNodeSnapshot(
        text = text,
        contentDescription = desc,
        hintText = hint,
        isEditable = editable,
        isFocused = focused,
        isClickable = clickable,
        left = left,
        top = top,
        right = right,
        bottom = bottom,
        viewIdResourceName = viewId,
        childText = childText
    )

    private fun railNode(centerY: Int, count: String = "") = node(
        left = 930,
        top = centerY - 50,
        right = 1030,
        bottom = centerY + 50,
        childText = count
    )

    @Test
    fun resourceIdOnlyButtons_recognized() {
        val nodes = listOf(
            node(viewId = "com.ss.android.ugc.aweme:id/comment_btn", left = 930, top = 1400, right = 1030, bottom = 1500),
            node(viewId = "com.ss.android.ugc.aweme:id/like_btn", left = 930, top = 1200, right = 1030, bottom = 1300),
            node(viewId = "com.ss.android.ugc.aweme:id/share_btn", left = 930, top = 1800, right = 1030, bottom = 1900),
            node(viewId = "com.ss.android.ugc.aweme:id/search_icon", left = 960, top = 80, right = 1040, bottom = 160),
            node(viewId = "com.ss.android.ugc.aweme:id/send_btn", left = 900, top = 1600, right = 1020, bottom = 1680)
        )
        val result = SemanticControlMatcher.recognize(nodes, width, height, "com.ss.android.ugc.aweme")
        assertNotNull(result.match(SemanticRole.COMMENT_ENTRY))
        assertNotNull(result.match(SemanticRole.LIKE))
        assertNotNull(result.match(SemanticRole.SHARE))
        assertNotNull(result.match(SemanticRole.SEARCH_ENTRY))
        assertNotNull(result.match(SemanticRole.SEND))
        assertTrue(result.match(SemanticRole.COMMENT_ENTRY)!!.evidence.contains("resource-id"))
    }

    @Test
    fun bottomCommentBar_recognizedAsCommentInput() {
        val nodes = listOf(
            node(text = "说点什么...", left = 40, top = 2150, right = 760, bottom = 2250)
        )
        val result = SemanticControlMatcher.recognize(nodes, width, height, "com.ss.android.ugc.aweme")
        assertNotNull(result.match(SemanticRole.COMMENT_INPUT))
    }

    @Test
    fun douyinIconOnlyRightRail_recognizedByOrderAndCounts() {
        val nodes = listOf(
            railNode(1100),
            railNode(1300, "1.2万"),
            railNode(1500, "345"),
            railNode(1700, "678"),
            railNode(1900, "90")
        )
        val result = SemanticControlMatcher.recognize(nodes, width, height, "com.ss.android.ugc.aweme")
        assertNotNull(result.match(SemanticRole.LIKE))
        assertNotNull(result.match(SemanticRole.COMMENT_ENTRY))
        assertNotNull(result.match(SemanticRole.FAVORITE))
        assertNotNull(result.match(SemanticRole.SHARE))
        assertEquals(1500, (result.match(SemanticRole.COMMENT_ENTRY)!!.node.top +
            result.match(SemanticRole.COMMENT_ENTRY)!!.node.bottom) / 2)
        assertTrue(result.match(SemanticRole.COMMENT_ENTRY)!!.evidence.contains("结构推断"))
    }

    @Test
    fun kuaishouIconOnlyRightRail_recognized() {
        val nodes = listOf(
            railNode(1200),
            railNode(1420, "888"),
            railNode(1640, "66"),
            railNode(1860)
        )
        val result = SemanticControlMatcher.recognize(nodes, width, height, "com.smile.gifmaker")
        assertNotNull(result.match(SemanticRole.LIKE))
        assertNotNull(result.match(SemanticRole.COMMENT_ENTRY))
        assertNotNull(result.match(SemanticRole.SHARE))
        assertNull(result.match(SemanticRole.FAVORITE))
    }

    @Test
    fun ambiguousRail_refused() {
        val tooFew = listOf(
            railNode(1300, "1万"),
            railNode(1500, "345"),
            railNode(1700, "90")
        )
        val tooFewResult = SemanticControlMatcher.recognize(
            tooFew, width, height, "com.ss.android.ugc.aweme"
        )
        assertNull(tooFewResult.match(SemanticRole.COMMENT_ENTRY))

        val irregular = listOf(
            railNode(1100),
            node(left = 700, top = 1250, right = 800, bottom = 1350, childText = "1万"),
            railNode(1500, "345"),
            railNode(1700, "678"),
            railNode(1900, "90")
        )
        val irregularResult = SemanticControlMatcher.recognize(
            irregular, width, height, "com.ss.android.ugc.aweme"
        )
        assertNull(irregularResult.match(SemanticRole.COMMENT_ENTRY))
    }

    @Test
    fun topRightSearchIcon_singleRecognizedTwoRefused() {
        val title = node(
            text = "推荐", clickable = false,
            left = 420, top = 90, right = 560, bottom = 150
        )
        val icon = node(left = 960, top = 80, right = 1040, bottom = 160)
        val single = SemanticControlMatcher.recognize(
            listOf(title, icon), width, height, "com.ss.android.ugc.aweme"
        )
        assertNotNull(single.match(SemanticRole.SEARCH_ENTRY))

        val secondIcon = node(left = 850, top = 80, right = 930, bottom = 160)
        val two = SemanticControlMatcher.recognize(
            listOf(title, icon, secondIcon), width, height, "com.ss.android.ugc.aweme"
        )
        assertNull(two.match(SemanticRole.SEARCH_ENTRY))
    }


    @Test
    fun unlabeledFocusedEditable_recognizedAsInput() {
        val nodes = listOf(
            node(
                editable = true,
                focused = true,
                clickable = false,
                left = 40, top = 1450, right = 820, bottom = 1560
            )
        )
        val result = SemanticControlMatcher.recognize(
            nodes, width, height, "com.ss.android.ugc.aweme"
        )
        assertNotNull(result.match(SemanticRole.INPUT))
        assertTrue(result.match(SemanticRole.INPUT)!!.evidence.contains("输入框已获焦点"))
    }

    @Test
    fun iconOnlySendAdjacentToFilledInput_recognized() {
        val nodes = listOf(
            node(
                text = "测试内容",
                editable = true,
                focused = true,
                clickable = false,
                left = 40, top = 1450, right = 800, bottom = 1560
            ),
            // 表情按钮在输入框和发送键之间，有明确语义，应被排除。
            node(
                desc = "表情",
                left = 815, top = 1470, right = 885, bottom = 1540
            ),
            // 无标签发送箭头：同行、最右端。
            node(left = 920, top = 1460, right = 1030, bottom = 1550)
        )
        val result = SemanticControlMatcher.recognize(
            nodes, width, height, "com.ss.android.ugc.aweme"
        )
        val send = result.match(SemanticRole.SEND)
        assertNotNull(send)
        assertEquals(975, (send!!.node.left + send.node.right) / 2)
        assertTrue(send.evidence.contains("发送图标"))
    }

    @Test
    fun ambiguousComposerIcons_refused() {
        val nodes = listOf(
            node(
                text = "测试内容",
                editable = true,
                focused = true,
                clickable = false,
                left = 40, top = 1450, right = 760, bottom = 1560
            ),
            node(left = 850, top = 1460, right = 960, bottom = 1550),
            node(left = 960, top = 1460, right = 1060, bottom = 1550)
        )
        val result = SemanticControlMatcher.recognize(
            nodes, width, height, "com.ss.android.ugc.aweme"
        )
        assertNull(result.match(SemanticRole.SEND))
        assertTrue(result.candidatesFor(SemanticRole.SEND).size >= 2)
    }


    @Test
    fun kuaishouComposerBar_exactOnPhoneNode_recognizedAsCommentInput() {
        // v5.8.0 真机反馈原样节点（1080x2400 换算）：3%,92%-96%,97%。
        val composer = node(
            text = "此时你最想@的是...",
            desc = "评论框此时你最想@的是...",
            left = 32, top = 2208, right = 1037, bottom = 2328
        )
        val nodes = listOf(
            composer,
            // 父/子重复节点：bounds 完全相同，不能判成候选冲突。
            composer.copy(),
            node(text = "首页", desc = "首页", left = 0, top = 2184, right = 216, bottom = 2328),
            node(text = "精选", desc = "精选", left = 216, top = 2184, right = 432, bottom = 2328),
            node(desc = "拍摄", left = 421, top = 2184, right = 648, bottom = 2328),
            node(text = "消息", desc = "消息", left = 648, top = 2184, right = 864, bottom = 2328),
            node(text = "我", desc = "我", left = 864, top = 2184, right = 1080, bottom = 2328),
            node(desc = "好友", left = 680, top = 2208, right = 767, bottom = 2304)
        )
        val result = SemanticControlMatcher.recognize(
            nodes, width, height, "com.smile.gifmaker"
        )
        val input = result.match(SemanticRole.COMMENT_INPUT)
        assertNotNull("快手评论框应识别为评论输入栏，候选=" +
            result.candidatesFor(SemanticRole.COMMENT_INPUT), input)
        assertTrue(input!!.evidence.contains("评论框") || input.evidence.contains("此时你最想"))
        // 整宽评论框不能同时被当成评论入口/发送键。
        assertNull(result.match(SemanticRole.SEND))
    }

    @Test
    fun bottomNavigationOnly_notCommentInput() {
        val nodes = listOf(
            node(text = "首页", desc = "首页", left = 0, top = 2184, right = 216, bottom = 2328),
            node(text = "精选", desc = "精选", left = 216, top = 2184, right = 432, bottom = 2328),
            node(desc = "拍摄", left = 421, top = 2184, right = 648, bottom = 2328),
            node(text = "消息", desc = "消息", left = 648, top = 2184, right = 864, bottom = 2328),
            node(text = "我", desc = "我", left = 864, top = 2184, right = 1080, bottom = 2328),
            node(desc = "好友", left = 680, top = 2208, right = 767, bottom = 2304),
            // 无标签整宽底部容器也不能猜成评论框。
            node(left = 0, top = 2184, right = 1080, bottom = 2328)
        )
        val result = SemanticControlMatcher.recognize(
            nodes, width, height, "com.smile.gifmaker"
        )
        assertNull(result.match(SemanticRole.COMMENT_INPUT))
        assertNull(result.match(SemanticRole.INPUT))
    }

    @Test
    fun duplicateSameBoundsCandidates_notAmbiguous() {
        val entry = node(
            desc = "评论512",
            left = 886, top = 1368, right = 1080, bottom = 1584
        )
        val result = SemanticControlMatcher.recognize(
            listOf(entry, entry.copy(), entry.copy(left = 890, right = 1076)),
            width, height, "com.smile.gifmaker"
        )
        assertNotNull(result.match(SemanticRole.COMMENT_ENTRY))
    }

    @Test
    fun douyinComposerRegression_barFocusedInputAndSendIcon() {
        val bar = SemanticControlMatcher.recognize(
            listOf(node(text = "留下你的精彩评论", left = 40, top = 2150, right = 760, bottom = 2250)),
            width, height, "com.ss.android.ugc.aweme"
        )
        assertNotNull(bar.match(SemanticRole.COMMENT_INPUT))
        val opened = SemanticControlMatcher.recognize(
            listOf(
                node(
                    text = "测试内容", editable = true, focused = true, clickable = false,
                    left = 40, top = 1450, right = 800, bottom = 1560
                ),
                node(left = 920, top = 1460, right = 1030, bottom = 1550)
            ),
            width, height, "com.ss.android.ugc.aweme"
        )
        assertNotNull(opened.match(SemanticRole.INPUT))
        assertNotNull(opened.match(SemanticRole.SEND))
    }

    @Test
    fun namedSavedPointsInNonSelectedFolder_recognizedDespiteOrder() {
        val steps = listOf(
            CoordStep(3, "发送点", StepAction.TAP, 0.9f, 0.7f),
            CoordStep(2, "输入点", StepAction.TAP, 0.5f, 0.9f),
            CoordStep(1, "评论点", StepAction.LONG_PRESS, 0.9f, 0.6f)
        )
        val resolution = SemanticControlMatcher.resolveSavedCommentSteps(
            listOf(
                SavedPointSet("未选中的夹", CoordCategory.COMMENT, "抖音", steps, selected = false),
                SavedPointSet("错平台", CoordCategory.COMMENT, "快手", steps, selected = true),
                SavedPointSet("错分类", CoordCategory.SEARCH, "抖音", steps, selected = true)
            ),
            "抖音"
        )
        assertNotNull(resolution.steps)
        assertEquals("未选中的夹", resolution.folderName)
        assertEquals(listOf("评论点", "输入点", "发送点"), resolution.steps!!.map { it.name })
        assertEquals(
            listOf(StepAction.TAP, StepAction.INPUT, StepAction.TAP),
            resolution.steps.map { it.action }
        )
        assertTrue(resolution.logs.any { it.contains("平台=快手") })
        assertTrue(resolution.logs.any { it.contains("分类=搜索") })
    }

    @Test
    fun savedPointsMissingRole_logsExactReason() {
        val resolution = SemanticControlMatcher.resolveSavedCommentSteps(
            listOf(
                SavedPointSet(
                    "不全的夹", CoordCategory.COMMENT, "抖音",
                    listOf(CoordStep(1, "评论点", StepAction.TAP, 0.9f, 0.6f))
                )
            ),
            "抖音"
        )
        assertNull(resolution.steps)
        assertTrue(resolution.logs.any { it.contains("缺少输入点、发送点") })
    }

    @Test
    fun searchResults_scoredDedupedWithoutInventedLinks() {
        val scored = SemanticControlMatcher.scoreSearchResults(
            listOf("普通视频", "美国旅行记录", "#美国 热门", "美国旅行记录", "https://example.invalid/not-invented"),
            "美国"
        )
        assertEquals(4, scored.size)
        assertEquals("#美国 热门", scored[0].text)
        assertEquals(90, scored[0].score)
        assertEquals("美国旅行记录", scored[1].text)
        assertEquals(80, scored[1].score)
        assertTrue(scored.none { it.evidence.contains("同义词") })
    }
}
