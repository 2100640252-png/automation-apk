package com.automation.work

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SequentialReviewTest {

    @Test
    fun sequentialClickWithCommentSequenceBecomesReview() {
        val parsed = LocalIntentEngine.parse(
            "打开抖音；搜索GPT；在结果页依次点击视频；评论1；2；直到结果页视频评论完"
        )
        assertTrue(parsed.executable)
        val last = parsed.planSteps.last()
        assertEquals(PlanAction.SEQUENTIAL_REVIEW, last.action)
        assertEquals(listOf("1", "2"), last.contents)
        assertEquals("GPT", last.topicKeyword)
        assertTrue(parsed.planNotice.contains("每条你点选"))
    }

    @Test
    fun shortSequentialReviewCommand() {
        val parsed = LocalIntentEngine.parse("抖音搜索GPT依次打开看十个")
        assertTrue(parsed.executable)
        val last = parsed.planSteps.last()
        assertEquals(PlanAction.SEQUENTIAL_REVIEW, last.action)
        assertEquals(10, last.sequentialMax)
        assertEquals("GPT", last.topicKeyword)
    }

    @Test
    fun bulkCommentRequestConvertsToReviewCap() {
        val parsed = LocalIntentEngine.parse("打开抖音，搜索GPT，评论十个评论完为止")
        assertTrue(parsed.executable)
        val last = parsed.planSteps.last()
        assertEquals(PlanAction.SEQUENTIAL_REVIEW, last.action)
        assertEquals(10, last.sequentialMax)
        assertTrue(parsed.planNotice.contains("不会一口气全评论完"))
    }

    @Test
    fun randomOpenSingleTopicVideo() {
        val parsed = LocalIntentEngine.parse("打开抖音，搜索GPT，随机打开一个含GPT话题的视频")
        assertTrue(parsed.executable)
        val last = parsed.planSteps.last()
        assertEquals(PlanAction.OPEN_RESULT, last.action)
        assertTrue(last.randomPick)
        assertEquals("GPT", last.topicKeyword)
    }

    @Test
    fun sequentialRandomConflictAsksFirst() {
        val parsed = LocalIntentEngine.parse("打开抖音，搜索GPT，依次打开随机看五个")
        assertFalse(parsed.executable)
        assertTrue(parsed.failureReason.contains("冲突"))
        assertTrue(parsed.failureReason.contains("你选一个"))
    }

    @Test
    fun reviewActionsParsed() {
        val parsed = LocalIntentEngine.parse("抖音搜索GPT依次打开看五个，每条点赞收藏评论分析")
        assertTrue(parsed.executable)
        val last = parsed.planSteps.last()
        assertEquals(5, last.sequentialMax)
        assertEquals(ReviewAction.values().toList(), last.reviewActions)
    }

    @Test
    fun analysisUsesVisibleEvidenceOnly() {
        val text = VideoAnalysis.summarize(
            listOf("@小明", "ChatGPT教程 #GPT", "未点赞，喜欢37.4万", "评论2626"),
            "GPT", "ChatGPT教程 #GPT", listOf("讲得很清楚")
        )
        assertTrue(text.contains("@小明"))
        assertTrue(text.contains("37.4万"))
        assertTrue(text.contains("收藏未看到"))
        assertTrue(VideoAnalysis.summarize(listOf("一个视频"), "GPT").contains("不编造"))
    }

    @Test
    fun toggleVerificationNeedsStateChange() {
        fun cand(role: SemanticRole, desc: String, selected: Boolean = false) = SemanticCandidate(
            role,
            EmbeddedNodeSnapshot(
                contentDescription = desc, isClickable = true, isSelected = selected,
                left = 900, top = 1000, right = 1050, bottom = 1150
            ),
            80, "test"
        )
        assertTrue(
            ToggleVerification.verify(
                SemanticRole.LIKE,
                cand(SemanticRole.LIKE, "未点赞，喜欢37.4万"),
                cand(SemanticRole.LIKE, "已点赞，喜欢37.4万", true)
            ).first
        )
        assertFalse(
            ToggleVerification.verify(
                SemanticRole.LIKE,
                cand(SemanticRole.LIKE, "未点赞，喜欢37.4万"),
                cand(SemanticRole.LIKE, "未点赞，喜欢37.4万")
            ).first
        )
        assertTrue(
            ToggleVerification.verify(
                SemanticRole.FAVORITE,
                cand(SemanticRole.FAVORITE, "未收藏，收藏6977"),
                cand(SemanticRole.FAVORITE, "已收藏，收藏6978", true)
            ).first
        )
        assertFalse(
            ToggleVerification.verify(
                SemanticRole.FAVORITE,
                cand(SemanticRole.FAVORITE, "未收藏，收藏6977"),
                null
            ).first
        )
    }

    @Test
    fun topicMismatchSkipsComment() {
        assertFalse(TopicKeywordGate.check("GPT", listOf("猫咪日常")).matched)
        assertTrue(TopicKeywordGate.check("GPT", listOf("ChatGPT教程")).matched)
    }
}
