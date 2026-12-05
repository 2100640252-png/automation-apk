package com.automation.work

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 内置模型真机/模拟器自检：资产存在 -> 解压校验 -> 原生加载 -> 短生成。
 * 模拟器 x86_64 结果只证明运行时链路，不证明真机速度；真机以 模型自检 日志为准。
 */
@RunWith(AndroidJUnit4::class)
class ModelSelfTestTest {

    @Test
    fun builtInModel_loadsAndKnowsTask() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val status = LocalModelManager.status(context)
        assertTrue("模型资产应内置在 APK 中", status.builtIn)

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
