package com.automation.work

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 模型包状态与自检测试。
 *
 * v5.7.2 起 GGUF 不在 APK 内：缺失时必须报“模型包未下载”，不能假装自检通过；
 * 只有 filesDir/models 下的模型包已下载并校验通过时，才运行生成自检。
 */
@RunWith(AndroidJUnit4::class)
class ModelSelfTestTest {

    @Test
    fun absentModelPack_reportsDownloadNeeded() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        LocalModelManager.modelFile(context).delete()
        LocalModelManager.partialFile(context).delete()

        val status = LocalModelManager.status(context)
        assertFalse("模型包缺失时不应就绪", status.ready)
        assertTrue(status.describe().contains("模型包未下载"))
        assertTrue(status.describe().contains("模型自检"))

        val ready = LocalModelManager.readyFile(context)
        assertTrue(ready is LocalModelManager.PrepareResult.Failed)
        assertTrue(
            (ready as LocalModelManager.PrepareResult.Failed).reason.contains("模型包未下载")
        )
    }

    @Test
    fun downloadedModel_loadsAndKnowsTask() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue(
            "模型包未下载时跳过生成自检；真机先说 模型自检 下载模型包",
            LocalModelManager.status(context).ready
        )

        val result = withTimeout(300_000) {
            LlamaEngine.selfTest(context, timeoutMs = 180_000, maxTokens = 48)
        }
        assertTrue(
            "模型自检应通过，实际 reason=${result.reason} output=${result.output}",
            result.passed
        )
        assertTrue(result.output.contains("总控"))
        assertTrue(
            result.output.contains("检查") ||
                result.output.contains("诊断") ||
                result.output.contains("反馈")
        )
    }
}
