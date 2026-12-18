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

    @Test
    fun modelSelfTest_parse() {
        assertEquals(MasterIntentType.MODEL_SELF_TEST, TotalControlBrain.parse("模型自检").type)
        assertEquals(MasterIntentType.MODEL_SELF_TEST, TotalControlBrain.parse("测试模型").type)
    }

    @Test
    fun modelIntentJson_validAccepted() {
        val parsed = TotalControlBrain.parseModelIntentJson("{\"intent\":\"STATUS\"}", "看看现在咋样")
        assertEquals(MasterIntentType.STATUS, parsed?.type)
    }

    @Test
    fun modelIntentJson_invalidRejected() {
        assertEquals(null, TotalControlBrain.parseModelIntentJson("不是JSON", "x"))
        assertEquals(null, TotalControlBrain.parseModelIntentJson("{\"intent\":\"COMMENT\"}", "x"))
        assertEquals(null, TotalControlBrain.parseModelIntentJson("{\"intent\":\"DELEGATE\"}", "x"))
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
        modelDownloaded = true,
        modelReady = true,
        modelPartialBytes = 0L,
        modelSelfTestPassed = true,
        modelName = "qwen2.5-0.5b-instruct-q4_k_m.gguf",
        automationVersion = "5.7.8"
    )

    @Test
    fun healthySnapshot_hasNoMissing() {
        assertTrue(MasterDiagnostics.missing(healthy()).isEmpty())
        assertTrue(MasterDiagnostics.commentPrecheckMissing(healthy()).isEmpty())
    }

    @Test
    fun responderOffAndNoPoints_notMissingOrBlocking() {
        // v5.7.8 单服务识别：响应器未开、无保存点位都不算缺项、不阻断评论。
        val s = healthy().copy(
            responderInstalled = false,
            responderAccessibilityEnabled = false,
            douyinCommentPoints = 0,
            kuaishouCommentPoints = 0
        )
        val missing = MasterDiagnostics.missing(s)
        assertTrue(missing.none { it.name.contains("响应器") })
        assertTrue(missing.none { it.category == "点位缺失" })
        assertTrue(MasterDiagnostics.commentPrecheckMissing(s).isEmpty())
        assertTrue(MasterDiagnostics.renderStatus(s).contains("无需响应器"))
    }

    @Test
    fun accessibilityOff_classified() {
        val s = healthy().copy(automationAccessibilityEnabled = false, automationServiceRunning = false)
        val missing = MasterDiagnostics.missing(s)
        assertTrue(missing.any { it.name == "自动化无障碍" && it.category == "无障碍未开" })
    }

    @Test
    fun pointsMissing_notClassifiedAsMissing() {
        val s = healthy().copy(douyinCommentPoints = 0, kuaishouCommentPoints = 0)
        assertTrue(MasterDiagnostics.missing(s).none { it.category == "点位缺失" })
        assertTrue(MasterDiagnostics.commentPrecheckMissing(s).isEmpty())
    }

    @Test
    fun modelNotReady_classifiedNotBlocking() {
        val s = healthy().copy(modelReady = false, modelSelfTestPassed = false)
        assertTrue(MasterDiagnostics.missing(s).any { it.category == "模型未就绪" })
        assertTrue(MasterDiagnostics.commentPrecheckMissing(s).isEmpty())
    }

    @Test
    fun modelPackMissing_classified() {
        val s = healthy().copy(modelDownloaded = false, modelReady = false)
        assertTrue(MasterDiagnostics.missing(s).any { it.category == "模型包未下载" })
        assertTrue(MasterDiagnostics.commentPrecheckMissing(s).isEmpty())
    }

    @Test
    fun modelFailure_classifiedWithExactCategory() {
        val s = healthy().copy(
            modelReady = false,
            modelFailureReason = "模型校验失败：sha256 不一致"
        )
        assertTrue(MasterDiagnostics.missing(s).any { it.category == "模型校验失败" })
    }

    @Test
    fun renderStatus_hasAllSections() {
        val text = MasterDiagnostics.renderStatus(healthy())
        assertTrue(text.contains("当前状态"))
        assertTrue(text.contains("缺什么"))
        assertTrue(text.contains("运行还缺什么"))
        assertTrue(text.contains("注意什么"))
        assertTrue(text.contains("下一步"))
    }
}
