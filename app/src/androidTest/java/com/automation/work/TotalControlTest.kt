package com.automation.work

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TotalControlBrainTest {

    @Test
    fun statusTriggers_parseAsStatus() {
        assertEquals(MasterIntentType.STATUS, TotalControlBrain.parse("检查状态").type)
        assertEquals(MasterIntentType.STATUS, TotalControlBrain.parse("当前状态怎么样").type)
    }

    @Test
    fun missingAndWhyFailed_parse() {
        assertEquals(MasterIntentType.WHATS_MISSING, TotalControlBrain.parse("缺什么").type)
        assertEquals(MasterIntentType.WHATS_MISSING, TotalControlBrain.parse("运行缺什么").type)
        assertEquals(MasterIntentType.WHY_FAILED, TotalControlBrain.parse("为什么失败").type)
    }

    @Test
    fun feedbackAndStop_parse() {
        assertEquals(MasterIntentType.FEEDBACK, TotalControlBrain.parse("反馈给Muse").type)
        assertEquals(MasterIntentType.STOP, TotalControlBrain.parse("停止任务").type)
    }

    @Test
    fun douyinComment_delegatesWithRecaptureFlag() {
        val plain = TotalControlBrain.parse("打开抖音发送测试内容")
        assertEquals(MasterIntentType.DELEGATE, plain.type)
        assertEquals(AssistantIntentType.COMMENT, plain.delegate?.type)
        assertFalse(plain.forceRecapture)

        val recapture = TotalControlBrain.parse("重新捕捉后打开抖音发送测试内容")
        assertEquals(MasterIntentType.DELEGATE, recapture.type)
        assertTrue(recapture.forceRecapture)
    }

    @Test
    fun recaptureAlone_isToggle() {
        val intent = TotalControlBrain.parse("重新捕捉")
        assertEquals(MasterIntentType.RECAPTURE, intent.type)
        assertTrue(intent.forceRecapture)
    }

    @Test
    fun unknown_hasFailureReason() {
        val intent = TotalControlBrain.parse("随便说点什么")
        assertEquals(MasterIntentType.UNKNOWN, intent.type)
        assertTrue(intent.failureReason.isNotBlank())
    }
}

@RunWith(AndroidJUnit4::class)
class MasterDiagnosticsTest {

    private fun healthy() = DiagSnapshot(
        automationAccessibilityEnabled = true,
        automationServiceRunning = true,
        responderInstalled = true,
        responderVersion = "1.0.0",
        responderAccessibilityEnabled = true,
        douyinCommentPoints = 3,
        kuaishouCommentPoints = 3,
        scheduledTaskCount = 0,
        storageWritable = true,
        modelInstalled = true,
        modelName = "qwen.gguf",
        automationVersion = "5.6.0"
    )

    @Test
    fun healthySnapshot_hasNoMissing() {
        assertTrue(MasterDiagnostics.missing(healthy()).isEmpty())
        assertTrue(MasterDiagnostics.commentPrecheckMissing(healthy()).isEmpty())
    }

    @Test
    fun missingResponder_classifiedAsNotInstalled() {
        val s = healthy().copy(responderInstalled = false, responderAccessibilityEnabled = false)
        val missing = MasterDiagnostics.missing(s)
        assertTrue(missing.any { it.name == "响应器安装" && it.category == "未安装" })
        assertTrue(MasterDiagnostics.commentPrecheckMissing(s).isNotEmpty())
    }

    @Test
    fun accessibilityOff_classified() {
        val s = healthy().copy(automationAccessibilityEnabled = false, automationServiceRunning = false)
        val missing = MasterDiagnostics.missing(s)
        assertTrue(missing.any { it.name == "自动化无障碍" && it.category == "无障碍未开" })
    }

    @Test
    fun pointsMissing_classifiedButNotBlockingPrecheck() {
        val s = healthy().copy(douyinCommentPoints = 0)
        assertTrue(MasterDiagnostics.missing(s).any { it.category == "点位缺失" })
        // 点位缺失不阻断评论执行前检查：响应器会在执行时捕捉
        assertTrue(MasterDiagnostics.commentPrecheckMissing(s).isEmpty())
    }

    @Test
    fun modelMissing_classifiedNotBlocking() {
        val s = healthy().copy(modelInstalled = false)
        assertTrue(MasterDiagnostics.missing(s).any { it.category == "模型包缺失" })
        assertTrue(MasterDiagnostics.commentPrecheckMissing(s).isEmpty())
    }

    @Test
    fun renderStatus_hasAllSections() {
        val text = MasterDiagnostics.renderStatus(healthy().copy(responderInstalled = false))
        assertTrue(text.contains("当前状态"))
        assertTrue(text.contains("缺什么"))
        assertTrue(text.contains("运行还缺什么"))
        assertTrue(text.contains("注意什么"))
        assertTrue(text.contains("下一步"))
    }
}
