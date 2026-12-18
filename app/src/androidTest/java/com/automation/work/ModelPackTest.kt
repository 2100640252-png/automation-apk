package com.automation.work

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class ModelPackTest {

    @Test
    fun absent_assessesAsNotDownloaded() {
        val assessment = ModelPackLogic.assess(
            finalExists = false,
            finalSize = 0L,
            verified = false,
            partialBytes = 0L,
            expectedSize = LocalModelManager.EXPECTED_SIZE
        )
        assertEquals(ModelPackLogic.PackState.ABSENT, assessment.state)

        val status = LocalModelManager.ModelStatus(downloaded = false, ready = false)
        assertTrue(status.describe().contains("模型包未下载"))
        assertTrue(status.describe().contains("模型自检"))
    }

    @Test
    fun partial_resumeDecisionUsesRange() {
        val assessment = ModelPackLogic.assess(
            finalExists = false,
            finalSize = 0L,
            verified = false,
            partialBytes = 12345L,
            expectedSize = LocalModelManager.EXPECTED_SIZE
        )
        assertEquals(ModelPackLogic.PackState.PARTIAL, assessment.state)
        assertEquals(
            ModelPackLogic.ResumeDecision.RESUME,
            ModelPackLogic.resumeDecision(12345L, LocalModelManager.EXPECTED_SIZE)
        )
        assertEquals("bytes=12345-", UpdateDownloadLogic.rangeHeader(12345L))
        assertEquals(
            ModelPackLogic.ResumeDecision.VERIFY_COMPLETE,
            ModelPackLogic.resumeDecision(
                LocalModelManager.EXPECTED_SIZE,
                LocalModelManager.EXPECTED_SIZE
            )
        )
        assertEquals(
            ModelPackLogic.ResumeDecision.RESTART_OVERSIZE,
            ModelPackLogic.resumeDecision(
                LocalModelManager.EXPECTED_SIZE + 1,
                LocalModelManager.EXPECTED_SIZE
            )
        )
    }

    @Test
    fun shaMismatch_rejectsAndDeletes() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val file = File(context.cacheDir, "model-pack-mismatch-test.gguf")
        file.writeBytes("not-a-model".toByteArray())

        val error = ModelPackLogic.verifyAndReject(
            file,
            file.length(),
            "0".repeat(64)
        )

        assertTrue(error!!.contains("模型校验失败"))
        assertFalse("校验失败的模型文件应被删除", file.exists())
    }

    @Test
    fun sourceRotation_modelScopeFirstThenHuggingFace() {
        assertEquals("ModelScope", ModelPackDownloader.sourceForAttempt(1).name)
        assertEquals(
            "https://modelscope.cn/models/Qwen/Qwen2.5-0.5B-Instruct-GGUF/resolve/master/qwen2.5-0.5b-instruct-q4_k_m.gguf",
            ModelPackDownloader.sourceForAttempt(1).url
        )
        assertEquals("HuggingFace", ModelPackDownloader.sourceForAttempt(2).name)
        assertTrue(
            ModelPackDownloader.sourceForAttempt(2).url.contains("huggingface.co")
        )
        assertEquals("ModelScope", ModelPackDownloader.sourceForAttempt(3).name)
        assertEquals("HuggingFace", ModelPackDownloader.sourceForAttempt(4).name)
        assertEquals("ModelScope", ModelPackDownloader.sourceForAttempt(5).name)
        assertEquals(2, ModelPackDownloader.SOURCES.size)
    }

    @Test
    fun resumeAcrossSources_sameRangeHeader() {
        // 跨源续传：同一 partial 长度下，第二个源用的 Range 头与第一个源完全相同。
        val partialBytes = 123456L
        assertEquals(
            ModelPackLogic.ResumeDecision.RESUME,
            ModelPackLogic.resumeDecision(partialBytes, LocalModelManager.EXPECTED_SIZE)
        )
        val rangeHeader = UpdateDownloadLogic.rangeHeader(partialBytes)
        assertEquals("bytes=123456-", rangeHeader)
        assertEquals(
            ModelPackDownloader.sourceForAttempt(1).name,
            "ModelScope"
        )
        assertEquals(
            ModelPackDownloader.sourceForAttempt(2).name,
            "HuggingFace"
        )
    }

    @Test
    fun sourceRotation_continuesPastFiveAttempts() {
        // v5.7.4 起不再 5 次后死掉：轮换无限继续，第 6 次回到 ModelScope。
        assertEquals("ModelScope", ModelPackDownloader.sourceForAttempt(6).name)
        assertEquals("HuggingFace", ModelPackDownloader.sourceForAttempt(7).name)
        assertEquals("ModelScope", ModelPackDownloader.sourceForAttempt(11).name)
    }

    @Test
    fun cappedBackoff_neverExceedsSixtySeconds() {
        assertEquals(2_000L, ModelPackDownloader.cappedBackoffMs(1))
        assertEquals(5_000L, ModelPackDownloader.cappedBackoffMs(2))
        assertEquals(10_000L, ModelPackDownloader.cappedBackoffMs(3))
        assertEquals(20_000L, ModelPackDownloader.cappedBackoffMs(4))
        assertEquals(30_000L, ModelPackDownloader.cappedBackoffMs(5))
        assertEquals(30_000L, ModelPackDownloader.cappedBackoffMs(6))
        assertTrue(ModelPackDownloader.cappedBackoffMs(100) <= 60_000L)
    }

    @Test
    fun slowSpeedSwitchesSource_onlyWhenSlowAndLotsRemains() {
        // 60 秒窗口平均 40KB/s、剩余 100MB：换源。
        assertTrue(
            ModelPackDownloader.shouldSwitchForSlowSpeed(
                windowBytes = 40L * 1024L * 60L,
                windowMs = 60_000L,
                remainingBytes = 100L * 1024L * 1024L
            )
        )
        // 平均 100KB/s：不换。
        assertFalse(
            ModelPackDownloader.shouldSwitchForSlowSpeed(
                windowBytes = 100L * 1024L * 60L,
                windowMs = 60_000L,
                remainingBytes = 100L * 1024L * 1024L
            )
        )
        // 慢但只剩 10MB（快下完了）：不换。
        assertFalse(
            ModelPackDownloader.shouldSwitchForSlowSpeed(
                windowBytes = 40L * 1024L * 60L,
                windowMs = 60_000L,
                remainingBytes = 10L * 1024L * 1024L
            )
        )
        // 窗口未满 60 秒：不换。
        assertFalse(
            ModelPackDownloader.shouldSwitchForSlowSpeed(
                windowBytes = 100L * 1024L,
                windowMs = 10_000L,
                remainingBytes = 100L * 1024L * 1024L
            )
        )
    }

    @Test
    fun fullResponseWithPartial_neverTruncates() {
        // 终点回 200 且已有部分文件：必须拒收（保留部分、换源重试），绝不截断。
        assertTrue(ModelPackDownloader.shouldRejectFullResponse(200, 12345L))
        assertFalse(ModelPackDownloader.shouldRejectFullResponse(206, 12345L))
        assertFalse(ModelPackDownloader.shouldRejectFullResponse(200, 0L))
    }

    @Test
    fun installSuccessText_isExact() {
        // 装进总控后的成功文案：聊天面板与模型通知都用这一句，不得改措辞。
        assertEquals("模型安装成功", LocalModelManager.INSTALL_SUCCESS_TEXT)
    }

    @Test
    fun modelChannel_isSeparateFromUpdateChannel() {
        // 模型通道只碰 filesDir/models，更新通道只碰 filesDir/updates，互不干扰。
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertEquals("models", LocalModelManager.modelDir(context).name)
        assertEquals(
            LocalModelManager.modelDir(context),
            LocalModelManager.partialFile(context).parentFile
        )
        assertTrue(LocalModelManager.partialFile(context).name.endsWith(".part"))
        assertEquals(
            LocalModelManager.MODEL_FILE_NAME,
            LocalModelManager.modelFile(context).name
        )
    }

    @Test
    fun verifiedFile_isLoadablePathCandidate() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val file = File(context.cacheDir, "model-pack-verified-test.gguf")
        file.writeBytes("verified-model-bytes".toByteArray())
        val digest = UpdateManager.sha256(file)

        assertNull(ModelPackLogic.verifyAndReject(file, file.length(), digest))
        assertTrue(file.exists())

        val assessment = ModelPackLogic.assess(
            finalExists = true,
            finalSize = LocalModelManager.EXPECTED_SIZE,
            verified = true,
            partialBytes = 0L,
            expectedSize = LocalModelManager.EXPECTED_SIZE
        )
        assertEquals(ModelPackLogic.PackState.READY, assessment.state)
        file.delete()
    }
}
