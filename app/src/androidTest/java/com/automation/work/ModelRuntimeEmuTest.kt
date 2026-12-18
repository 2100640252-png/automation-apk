package com.automation.work

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.MessageDigest

/**
 * Emulator-only runtime proof for the separate model-pack flow.
 *
 * The identical model file is pushed to /data/local/tmp, copied into the app
 * filesDir model location, sha256-verified against the same expected values
 * LocalModelManager uses, then loaded through LlamaEngine's native bridge
 * with the same ChatML prompt and knowledge text as the shipped self-test.
 *
 * Proves: Android native runtime loads the identical GGUF from filesDir and
 * generates text meeting the same pass criteria. CI without a pushed model
 * skips this manual proof instead of failing the whole emulator suite.
 */
@RunWith(AndroidJUnit4::class)
class ModelRuntimeEmuTest {

    @Test
    fun pushedModel_loadsAndKnowsTask() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val pushed = File("/data/local/tmp/qwen2.5-0.5b-instruct-q4_k_m.gguf")
        assumeTrue("pushed model not present; manual emulator proof only", pushed.exists())

        val target = LocalModelManager.modelFile(context)
        target.parentFile?.mkdirs()
        if (!target.exists() || target.length() != LocalModelManager.EXPECTED_SIZE) {
            pushed.copyTo(target, overwrite = true)
        }
        assertEquals(LocalModelManager.EXPECTED_SIZE, target.length())
        val sha = sha256Of(target)
        Log.i(TAG, "model sha256=$sha size=${target.length()}")
        assertEquals(LocalModelManager.EXPECTED_SHA256, sha)

        System.loadLibrary("master-llama")
        val engineClass = LlamaEngine::class.java
        val nativeInit = engineClass.getDeclaredMethod("nativeInit", String::class.java)
            .apply { isAccessible = true }
        val nativeLoad = engineClass.getDeclaredMethod("nativeLoad", String::class.java)
            .apply { isAccessible = true }
        val nativeGenerate = engineClass.getDeclaredMethod(
            "nativeGenerate", String::class.java, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType
        ).apply { isAccessible = true }
        val nativeLastError = engineClass.getDeclaredMethod("nativeLastError")
            .apply { isAccessible = true }

        val initRc = nativeInit.invoke(LlamaEngine, context.applicationInfo.nativeLibraryDir) as Int
        Log.i(TAG, "nativeInit rc=$initRc err=${nativeLastError.invoke(LlamaEngine)}")
        assertEquals("nativeInit failed: ${nativeLastError.invoke(LlamaEngine)}", 0, initRc)

        val loadStart = System.currentTimeMillis()
        val loadRc = nativeLoad.invoke(LlamaEngine, target.absolutePath) as Int
        val loadMs = System.currentTimeMillis() - loadStart
        Log.i(TAG, "nativeLoad rc=$loadRc loadMs=$loadMs err=${nativeLastError.invoke(LlamaEngine)}")
        assertEquals("nativeLoad failed: ${nativeLastError.invoke(LlamaEngine)}", 0, loadRc)

        val knowledge = LocalModelManager.knowledgeText(context)
        val system = knowledge.ifBlank {
            "你是 chenhualong 的总控助手本地大脑，负责检查状态、诊断缺项和失败原因、生成反馈包。"
        }
        val prompt = "<|im_start|>system\n$system<|im_end|>\n" +
            "<|im_start|>user\n只用一句话说明你的任务<|im_end|>\n" +
            "<|im_start|>assistant\n"

        val genStart = System.currentTimeMillis()
        // TCG prompt evaluation is extremely slow (>100 CPU-min observed);
        // route-3 rerun uses a 4h native timeout, pass criteria unchanged.
        val raw = nativeGenerate.invoke(LlamaEngine, prompt, 24, 14_400_000) as String?
        val genMs = System.currentTimeMillis() - genStart
        val output = raw?.substringBefore("<|im_end|>")?.replace("\n", " ")?.trim().orEmpty()
        Log.i(TAG, "nativeGenerate genMs=$genMs output=$output err=${nativeLastError.invoke(LlamaEngine)}")
        println("EMU_MODEL_OUTPUT genMs=$genMs loadMs=$loadMs output=$output")

        assertTrue("generation returned empty: ${nativeLastError.invoke(LlamaEngine)}", output.isNotBlank())
        assertTrue("output must contain 总控: $output", output.contains("总控"))
        assertTrue(
            "output must contain 检查/诊断/反馈: $output",
            output.contains("检查") || output.contains("诊断") || output.contains("反馈")
        )
    }

    private fun sha256Of(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(1024 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    companion object {
        private const val TAG = "ModelRuntimeEmuTest"
    }
}
