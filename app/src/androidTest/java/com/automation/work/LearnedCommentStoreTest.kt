package com.automation.work

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LearnedCommentStoreTest {
    private class FakeStore(
        var failCommit: Boolean = false,
        var corruptReadback: Boolean = false
    ) : DurableKeyValueStore {
        val values = mutableMapOf<String, String>()
        override fun get(key: String): String? =
            if (corruptReadback) values[key]?.plus("-corrupt") else values[key]

        override fun putCommit(key: String, value: String): Boolean {
            if (failCommit) return false
            values[key] = value
            return true
        }
    }

    private fun point(stage: LearnedCommentStage, x: Float, y: Float) = LearnedCommentPoint(
        stage = stage,
        xFrac = x,
        yFrac = y,
        evidence = "测试证据-${stage.label}",
        confidencePercent = 92,
        verifiedAtMillis = 123456L,
        verified = true
    )

    @Test
    fun persistenceRoundTripAcrossRepositoryReload() {
        val store = FakeStore()
        val repo = LearnedCommentRepository(store)
        assertTrue(repo.saveConfig("抖音", "测试内容", "https://example.invalid/v", "执行中", 1000L).success)
        assertTrue(
            repo.saveStage(
                "抖音", "测试内容", "https://example.invalid/v",
                point(LearnedCommentStage.ENTRY, 0.91f, 0.62f),
                "部分完成：评论入口已验证", 2000L
            ).success
        )
        assertTrue(
            repo.saveStage(
                "抖音", "测试内容", "https://example.invalid/v",
                point(LearnedCommentStage.INPUT, 0.45f, 0.91f),
                "部分完成：输入已验证，发送未验证", 3000L
            ).success
        )
        val completed = repo.saveStage(
            "抖音", "测试内容", "https://example.invalid/v",
            point(LearnedCommentStage.SEND, 0.93f, 0.88f),
            "已完成：评论已验证发送", 4000L
        )
        assertTrue(completed.success)
        assertEquals(3, completed.record!!.verifiedCount)

        // 新建 repository 模拟 App 重启/覆盖安装后重新读取同一持久存储。
        val reloaded = LearnedCommentRepository(store).load("抖音")
        assertNotNull(reloaded)
        assertEquals("测试内容", reloaded!!.content)
        assertEquals("https://example.invalid/v", reloaded.link)
        assertEquals(3, reloaded.verifiedCount)
        assertTrue(reloaded.summary().contains("已记录：抖音评论流程 3/3"))
        assertNotNull(reloaded.fallbackSteps())
        assertEquals(
            listOf(StepAction.TAP, StepAction.INPUT, StepAction.TAP),
            reloaded.fallbackSteps()!!.map { it.action }
        )
    }

    @Test
    fun partialStageRecordPersistsWithoutClaimingComplete() {
        val store = FakeStore()
        val repo = LearnedCommentRepository(store)
        repo.saveConfig("快手", "你好", "", "执行中", 1000L)
        val partial = repo.saveStage(
            "快手", "你好", "",
            point(LearnedCommentStage.ENTRY, 0.9f, 0.6f),
            "部分完成：评论入口已验证，等待输入", 2000L
        )
        assertTrue(partial.success)
        assertEquals(1, partial.record!!.verifiedCount)
        assertFalse(partial.record.isComplete)
        assertTrue(partial.summary.contains("快手评论流程 1/3"))
        assertTrue(partial.summary.contains("输入框未验证"))
        assertNull(LearnedCommentRepository(store).load("快手")!!.fallbackSteps())
    }

    @Test
    fun commitAndReadbackFailuresAreReported() {
        val commitRepo = LearnedCommentRepository(FakeStore(failCommit = true))
        val commitResult = commitRepo.saveConfig("抖音", "x", "", "执行中", 1000L)
        assertFalse(commitResult.success)
        assertTrue(commitResult.summary.contains("记录保存失败"))
        assertTrue(commitResult.summary.contains("commit 返回 false"))
        assertTrue(commitResult.summary.contains("未按已记录计"))

        val readbackRepo = LearnedCommentRepository(FakeStore(corruptReadback = true))
        val readbackResult = readbackRepo.saveConfig("抖音", "x", "", "执行中", 1000L)
        assertFalse(readbackResult.success)
        assertTrue(readbackResult.summary.contains("回读不一致"))
        assertTrue(readbackResult.summary.contains("未按已记录计"))
    }

    @Test
    fun realtimeFormattingCoversSuccessFailureClickAndRecorded() {
        assertTrue(
            RealtimeStatusFormatter.recognizing("评论入口").contains("正在识别：评论入口")
        )
        val success = RealtimeStatusFormatter.recognitionSuccess(
            "评论", 92, "contentDescription「评论 123」", "(91%,62%)"
        )
        assertTrue(success.contains("识别成功：评论 92%"))
        assertTrue(success.contains("证据="))
        val failure = RealtimeStatusFormatter.recognitionFailure(
            "发送按钮", "证据不足", "发送 候选：置信度=40%"
        )
        assertTrue(failure.contains("识别失败：发送按钮"))
        assertTrue(failure.contains("候选="))
        val clicked = RealtimeStatusFormatter.clicked("评论", 0.91f, 0.62f, "评论 92%")
        assertTrue(clicked.contains("已点击：评论 (91%,62%)"))
        assertTrue(clicked.contains("识别为=评论 92%"))
        assertTrue(
            RealtimeStatusFormatter.recorded("已记录：抖音评论流程 3/3")
                .contains("已记录：抖音评论流程 3/3")
        )
        assertTrue(RealtimeStatusFormatter.saveFailure("回读不一致").contains("未按已记录计"))
    }

    @Test
    fun realtimeBufferKeepsRecentEventsAndFullReport() {
        val buffer = RealtimeEventBuffer(maxEvents = 3)
        buffer.add("正在识别：评论入口")
        buffer.add("识别成功：评论 92%")
        buffer.add("已点击：评论 (91%,62%)")
        buffer.add("已记录：抖音评论流程 1/3")
        assertEquals(3, buffer.snapshot().size)
        assertTrue(buffer.render().contains("已记录：抖音评论流程 1/3"))
        val report = "单服务识别结果\n✓ 评论 候选\n✗ 分享：未识别到足够证据"
        buffer.setReport(report)
        assertTrue(buffer.render(expanded = true).contains("✗ 分享"))
        assertEquals(3, buffer.render(expanded = true).lines().size)
    }

    @Test
    fun recognitionReportListsEveryRequiredRole() {
        val nodes = listOf(
            EmbeddedNodeSnapshot(
                text = "搜索", isClickable = true,
                left = 900, top = 80, right = 1000, bottom = 160
            ),
            EmbeddedNodeSnapshot(
                contentDescription = "点赞 123", isClickable = true,
                left = 930, top = 1200, right = 1030, bottom = 1300
            ),
            EmbeddedNodeSnapshot(
                contentDescription = "评论 45", isClickable = true,
                left = 930, top = 1400, right = 1030, bottom = 1500
            ),
            EmbeddedNodeSnapshot(
                text = "说点什么...", isClickable = true,
                left = 40, top = 2150, right = 760, bottom = 2250
            ),
            EmbeddedNodeSnapshot(
                contentDescription = "收藏 67", isClickable = true,
                left = 930, top = 1600, right = 1030, bottom = 1700
            ),
            EmbeddedNodeSnapshot(
                contentDescription = "分享 89", isClickable = true,
                left = 930, top = 1800, right = 1030, bottom = 1900
            ),
            EmbeddedNodeSnapshot(
                text = "发送", isClickable = true,
                left = 900, top = 2050, right = 1020, bottom = 2130
            )
        )
        val recognition = SemanticControlMatcher.recognize(
            nodes, 1080, 2400, "com.ss.android.ugc.aweme"
        )
        val report = SemanticControlMatcher.recognitionReport(
            recognition, "com.ss.android.ugc.aweme", 1080, 2400
        )
        listOf("搜索", "点赞", "评论", "评论输入栏", "收藏", "分享", "发送").forEach { role ->
            assertTrue("报告缺少 $role：$report", report.contains(role))
        }
        assertTrue(report.contains("置信度="))
        assertTrue(report.contains("证据="))
        assertTrue(report.contains("中心=("))
    }
}
