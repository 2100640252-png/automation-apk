package com.automation.work

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** v5.8.5：TG 发消息 + TikTok/YouTube/推特/小红书与抖音快手同链路。 */
class PlatformParityTest {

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
        bottom: Int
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
        viewIdResourceName = viewId
    )

    @Test
    fun telegramMessageParsed() {
        val direct = LocalIntentEngine.parse("tg给soso发消息你好")
        assertEquals(AssistantIntentType.MESSAGE, direct.type)
        assertEquals("Telegram", direct.platformLabel)
        assertEquals("org.telegram.messenger", direct.packageName)
        assertEquals("soso", direct.recipient)
        assertEquals("你好", direct.message)

        val plan = CommandPlanner.parse("打开tg，搜索联系人soso，给他发消息你好")
        assertFalse(plan.hasUnknown)
        assertEquals(3, plan.steps.size)
        assertEquals(PlanAction.OPEN_PLATFORM, plan.steps[0].action)
        assertEquals("Telegram", plan.steps[0].platformLabel)
        assertEquals(PlanAction.SEARCH, plan.steps[1].action)
        assertEquals("soso", plan.steps[1].query)
        assertEquals(PlanAction.SEND_MESSAGE, plan.steps[2].action)
        assertEquals("soso", plan.steps[2].recipient)
        assertEquals("你好", plan.steps[2].content)
    }

    @Test
    fun recipientGateRejectsWrongChat() {
        assertTrue(ContactMatcher.exactMatches("soso", "soso"))
        assertFalse(ContactMatcher.exactMatches("alice", "soso"))
        assertFalse(ContactMatcher.exactMatches("soso2", "soso"))
    }

    @Test
    fun platformAliasesCanonicalChain() {
        val cases = listOf(
            "打开tiktok，搜索GPT，点击搜索，打开第一条" to ("TikTok" to "com.zhiliaoapp.musically"),
            "打开国际版抖音，搜索GPT，点击搜索，打开第一条" to ("TikTok" to "com.zhiliaoapp.musically"),
            "打开youtube，搜索GPT，点击搜索，打开第一条" to ("YouTube" to "com.google.android.youtube"),
            "打开油管，搜索GPT，点击搜索，打开第一条" to ("YouTube" to "com.google.android.youtube"),
            "打开推特，搜索GPT，点击搜索，打开第一条" to ("X/推特" to "com.twitter.android"),
            "打开twitter，搜索GPT，点击搜索，打开第一条" to ("X/推特" to "com.twitter.android"),
            "打开小红书，搜索GPT，点击搜索，打开第一条" to ("小红书" to "com.xingin.xhs"),
            "打开红书，搜索GPT，点击搜索，打开第一条" to ("小红书" to "com.xingin.xhs"),
            "打开B站，搜索GPT，点击搜索，打开第一条" to ("B站" to "com.bilibili.app.in")
        )
        for ((command, expected) in cases) {
            val plan = CommandPlanner.parse(command)
            assertFalse("$command 不应有未知子句", plan.hasUnknown)
            assertEquals("$command 步数", 4, plan.steps.size)
            assertEquals(expected.first, plan.steps[0].platformLabel)
            assertEquals(expected.second, plan.steps[0].packageName)
            assertEquals(PlanAction.SEARCH, plan.steps[1].action)
            assertEquals("GPT", plan.steps[1].query)
            assertEquals(PlanAction.SUBMIT_SEARCH, plan.steps[2].action)
            assertEquals(PlanAction.OPEN_RESULT, plan.steps[3].action)
        }
    }

    @Test
    fun sequentialCommentWithTopicGateOnNewPlatforms() {
        val plan = CommandPlanner.parse(
            "打开youtube，搜索GPT，点击搜索，依次打开结果并依次评论「测试内容」只评论含GPT话题的视频"
        )
        assertFalse(plan.hasUnknown)
        val last = plan.steps.last()
        assertEquals(PlanAction.SEQUENTIAL_REVIEW, last.action)
        assertEquals("YouTube", last.platformLabel)
        assertEquals("GPT", last.topicKeyword)
        assertTrue(TopicKeywordGate.check("GPT", listOf("ChatGPT tutorial #ai")).matched)
        assertFalse(TopicKeywordGate.check("GPT", listOf("猫咪日常 vlog")).matched)
    }

    @Test
    fun englishLabelsRecognized() {
        val nodes = listOf(
            node(desc = "Search", left = 960, top = 80, right = 1040, bottom = 160),
            node(desc = "Like this video along with 1.2K other people", left = 60, top = 1200, right = 220, bottom = 1300),
            node(text = "Comments", desc = "Comments", left = 40, top = 1500, right = 1040, bottom = 1650),
            node(desc = "Share", left = 500, top = 1200, right = 640, bottom = 1300),
            node(
                text = "Add a comment...", hint = "Add a comment...",
                editable = true, left = 120, top = 2100, right = 900, bottom = 2200
            ),
            node(desc = "Post", left = 920, top = 2100, right = 1040, bottom = 2200)
        )
        val recognition = SemanticControlMatcher.recognize(
            nodes, width, height, "com.google.android.youtube"
        )
        assertNotNull(recognition.match(SemanticRole.SEARCH_ENTRY))
        assertNotNull(recognition.match(SemanticRole.COMMENT_ENTRY))
        assertNotNull(recognition.match(SemanticRole.COMMENT_INPUT))
        assertNotNull(recognition.match(SemanticRole.SEND))
        assertNotNull(recognition.match(SemanticRole.SHARE))
    }

    @Test
    fun xReplyComposerRecognized() {
        val nodes = listOf(
            node(desc = "Reply", left = 80, top = 1400, right = 200, bottom = 1500),
            node(
                hint = "Post your reply", editable = true, focused = true,
                left = 120, top = 300, right = 900, bottom = 420
            ),
            node(text = "Reply", left = 880, top = 180, right = 1040, bottom = 260)
        )
        val recognition = SemanticControlMatcher.recognize(
            nodes, width, height, "com.twitter.android"
        )
        assertNotNull(recognition.match(SemanticRole.COMMENT_ENTRY))
        assertNotNull(recognition.match(SemanticRole.SEND))
    }

    @Test
    fun verificationStatusHonest() {
        assertEquals("已真机验证", PlatformRegistry.verificationStatus("抖音"))
        assertEquals("已真机验证", PlatformRegistry.verificationStatus("快手"))
        assertEquals("待真机验证", PlatformRegistry.verificationStatus("TikTok"))
        assertEquals("待真机验证", PlatformRegistry.verificationStatus("YouTube"))
        assertEquals("待真机验证", PlatformRegistry.verificationStatus("X/推特"))
        assertEquals("待真机验证", PlatformRegistry.verificationStatus("小红书"))
        assertTrue(
            PlatformRegistry.commentPlatformLabels.containsAll(
                listOf("抖音", "快手", "小红书", "B站", "TikTok", "YouTube", "X/推特")
            )
        )
    }
}
