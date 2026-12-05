package com.automation.work

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.concurrent.Executors

/**
 * 本地开源模型运行时（llama.cpp + 内置 Qwen2.5-0.5B-Instruct Q4_K_M）。
 *
 * 模型只做三件事：自由中文理解的受限意图兜底、基于确定性检查事实的解释、
 * 反馈包摘要。模型原文永不直接执行动作；事实与执行仍由确定性检查和确认卡决定。
 * 原生层任何失败都降级回确定性大脑，并以 模型运行失败：<原因> 记录，绝不崩聊天。
 */
object LlamaEngine {

    private val dispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()

    @Volatile
    private var libraryLoaded = false

    @Volatile
    private var libraryFailure: String = ""

    @Volatile
    private var initialized = false

    @Volatile
    private var loadedPath: String = ""

    private external fun nativeInit(nativeLibDir: String): Int
    private external fun nativeLoad(modelPath: String): Int
    private external fun nativeGenerate(prompt: String, maxTokens: Int, timeoutMs: Int): String?
    private external fun nativeCancel()
    private external fun nativeLastError(): String
    private external fun nativeUnload()

    sealed class GenResult {
        data class Ok(val text: String) : GenResult()
        data class Failed(val reason: String) : GenResult()
    }

    data class SelfTestResult(
        val passed: Boolean,
        val output: String = "",
        val reason: String = ""
    )

    private fun ensureLibrary(): String? {
        if (libraryLoaded) return null
        if (libraryFailure.isNotBlank()) return libraryFailure
        return try {
            System.loadLibrary("master-llama")
            libraryLoaded = true
            null
        } catch (e: Throwable) {
            libraryFailure = "原生库加载失败：${e.javaClass.simpleName} ${e.message.orEmpty()}"
            libraryFailure
        }
    }

    private fun chatPrompt(system: String, user: String): String =
        "<|im_start|>system\n$system<|im_end|>\n" +
            "<|im_start|>user\n$user<|im_end|>\n" +
            "<|im_start|>assistant\n"

    private fun cleanOutput(raw: String): String =
        raw.substringBefore("<|im_end|>").trim()

    /**
     * 生成文本。timeoutMs 是原生生成超时；外层再加宽限，超时则取消原生生成并报确切原因。
     */
    suspend fun generate(
        context: Context,
        system: String,
        user: String,
        maxTokens: Int,
        timeoutMs: Int,
        onProgress: (Int) -> Unit = {}
    ): GenResult {
        return try {
            withTimeout(timeoutMs + 120_000L) {
                withContext(dispatcher) {
                    generateBlocking(context, system, user, maxTokens, timeoutMs, onProgress)
                }
            }
        } catch (e: TimeoutCancellationException) {
            runCatching { nativeCancel() }
            val reason = "生成超时（${timeoutMs}ms）"
            LocalModelManager.markFailure(context, reason)
            CoordStore.appendLog(context, "模型运行失败：$reason")
            GenResult.Failed(reason)
        } catch (e: CancellationException) {
            runCatching { nativeCancel() }
            throw e
        } catch (e: Exception) {
            val reason = "${e.javaClass.simpleName} ${e.message.orEmpty()}"
            LocalModelManager.markFailure(context, reason)
            CoordStore.appendLog(context, "模型运行失败：$reason")
            GenResult.Failed(reason)
        }
    }

    private fun generateBlocking(
        context: Context,
        system: String,
        user: String,
        maxTokens: Int,
        timeoutMs: Int,
        onProgress: (Int) -> Unit
    ): GenResult {
        ensureLibrary()?.let { reason ->
            LocalModelManager.markFailure(context, reason)
            CoordStore.appendLog(context, "模型运行失败：$reason")
            return GenResult.Failed(reason)
        }
        when (val prepared = LocalModelManager.ensureExtracted(context, onProgress)) {
            is LocalModelManager.PrepareResult.Failed -> {
                CoordStore.appendLog(context, "模型运行失败：${prepared.reason}")
                return GenResult.Failed(prepared.reason)
            }
            is LocalModelManager.PrepareResult.Ready -> {
                if (!initialized) {
                    val rc = nativeInit(context.applicationInfo.nativeLibraryDir)
                    if (rc != 0) {
                        val reason = "llama 后端初始化失败：${nativeLastError()}"
                        LocalModelManager.markFailure(context, reason)
                        CoordStore.appendLog(context, "模型运行失败：$reason")
                        return GenResult.Failed(reason)
                    }
                    initialized = true
                }
                val path = prepared.file.absolutePath
                if (loadedPath != path) {
                    val rc = nativeLoad(path)
                    if (rc != 0) {
                        val reason = "模型加载失败：${nativeLastError()}"
                        LocalModelManager.markFailure(context, reason)
                        CoordStore.appendLog(context, "模型运行失败：$reason")
                        return GenResult.Failed(reason)
                    }
                    loadedPath = path
                }
            }
        }
        val raw = nativeGenerate(chatPrompt(system, user), maxTokens, timeoutMs)
        if (raw == null) {
            val reason = nativeLastError().ifBlank { "原生生成返回空" }
            LocalModelManager.markFailure(context, reason)
            CoordStore.appendLog(context, "模型运行失败：$reason")
            return GenResult.Failed(reason)
        }
        val text = cleanOutput(raw)
        if (text.isBlank()) {
            val reason = "模型输出为空"
            LocalModelManager.markFailure(context, reason)
            CoordStore.appendLog(context, "模型运行失败：$reason")
            return GenResult.Failed(reason)
        }
        return GenResult.Ok(text)
    }

    /**
     * 模型自检：准备模型 -> 加载 -> 回答“只用一句话说明你的任务”。
     * 通过标准：输出含 总控，且含 检查/诊断/反馈 之一。
     */
    suspend fun selfTest(
        context: Context,
        timeoutMs: Int = 90_000,
        maxTokens: Int = 48,
        onProgress: (Int) -> Unit = {}
    ): SelfTestResult {
        val knowledge = LocalModelManager.knowledgeText(context)
        val system = knowledge.ifBlank {
            "你是 chenhualong 的总控助手本地大脑，负责检查状态、诊断缺项和失败原因、生成反馈包。"
        }
        return when (val result = generate(
            context, system, "只用一句话说明你的任务", maxTokens, timeoutMs, onProgress
        )) {
            is GenResult.Ok -> {
                val output = result.text.replace("\n", " ").trim()
                val passed = output.contains("总控") &&
                    (output.contains("检查") || output.contains("诊断") || output.contains("反馈"))
                if (passed) {
                    LocalModelManager.markSelfTest(context, true, output)
                    CoordStore.appendLog(context, "模型自检通过：$output")
                    SelfTestResult(passed = true, output = output)
                } else {
                    val reason = "输出未说明总控任务：$output"
                    LocalModelManager.markSelfTest(context, false, reason)
                    CoordStore.appendLog(context, "模型自检失败：$reason")
                    SelfTestResult(passed = false, output = output, reason = reason)
                }
            }
            is GenResult.Failed -> {
                LocalModelManager.markSelfTest(context, false, result.reason)
                CoordStore.appendLog(context, "模型自检失败：${result.reason}")
                SelfTestResult(passed = false, reason = result.reason)
            }
        }
    }

    /** 自由中文理解兜底：让模型只输出受限意图 JSON，解析失败返回 null 并记录。 */
    suspend fun parseIntentWithModel(context: Context, userText: String): MasterIntent? {
        val knowledge = LocalModelManager.knowledgeText(context)
        val system = knowledge + "\n\n现在只做意图分类。只输出一个 JSON 对象，不要解释。" +
            "intent 只能是 STATUS、WHATS_MISSING、WHY_FAILED、FEEDBACK、STOP、RECAPTURE、REPLAY、" +
            "OPEN_SETTINGS、MODEL_SELF_TEST、HELP、UNKNOWN 之一。" +
            "格式：{\"intent\":\"STATUS\"}"
        return when (val result = generate(context, system, userText, 32, 45_000)) {
            is GenResult.Ok -> {
                val parsed = TotalControlBrain.parseModelIntentJson(result.text, userText)
                if (parsed == null) {
                    CoordStore.appendLog(context, "模型意图解析失败：输出不是受限意图 JSON：${result.text.take(120)}")
                }
                parsed
            }
            is GenResult.Failed -> {
                CoordStore.appendLog(context, "模型意图解析失败：${result.reason}")
                null
            }
        }
    }

    /** 基于确定性检查事实做大白话解释；事实由调用方给定，模型不得改动结论。 */
    suspend fun explainFacts(context: Context, facts: String): GenResult {
        val knowledge = LocalModelManager.knowledgeText(context)
        val system = knowledge +
            "\n\n下面是确定性检查给出的事实。用两三句大白话解释：现在缺什么、先补哪一项。" +
            "只能引用事实里的结论，不许新增状态、不许改动缺项。"
        return generate(context, system, facts.take(3000), 96, 60_000)
    }

    /** 反馈包摘要：只压缩已有反馈包内容，不新增结论。 */
    suspend fun summarizeFeedback(context: Context, feedbackPackage: String): GenResult {
        val knowledge = LocalModelManager.knowledgeText(context)
        val system = knowledge +
            "\n\n把下面的反馈包压缩成三句摘要：出了什么问题、缺什么、需要 Muse 修什么。" +
            "只能使用反馈包里已有的事实。"
        return generate(context, system, feedbackPackage.take(3000), 96, 60_000)
    }
}
