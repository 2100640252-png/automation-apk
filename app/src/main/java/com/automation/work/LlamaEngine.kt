package com.automation.work

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.concurrent.Executors

/**
 * 本地开源模型运行时（llama.cpp + Qwen2.5-0.5B-Instruct Q4_K_M 模型包）。
 *
 * 模型包单独下载到 filesDir/models 并校验后加载；模型只做三件事：
 * 自由中文理解的受限意图兜底、基于确定性检查事实的解释、反馈包摘要。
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
            // 超时后必须把卡住的原生生成彻底复位：只 cancel 不足以保证下一次
            // 调用不排在卡住的生成后面——卸载并复位，下次重新初始化+加载。
            runCatching { nativeCancel() }
            runCatching { nativeUnload() }
            initialized = false
            loadedPath = ""
            val reason = "模型启动失败 [阶段：生成] 生成超时（${timeoutMs}ms）；下一步：说 模型自检 重试（已复位原生运行库）"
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
            val staged = "模型启动失败 [阶段：原生库加载] $reason；下一步：重装最新版后说 模型自检"
            LocalModelManager.markFailure(context, staged)
            CoordStore.appendLog(context, "模型运行失败：$staged")
            return GenResult.Failed(staged)
        }
        when (val prepared = LocalModelManager.readyFile(context)) {
            is LocalModelManager.PrepareResult.Failed -> {
                val staged = "模型启动失败 [阶段：模型包准备] ${prepared.reason}"
                CoordStore.appendLog(context, "模型运行失败：$staged")
                return GenResult.Failed(staged)
            }
            is LocalModelManager.PrepareResult.Ready -> {
                if (!initialized) {
                    val rc = nativeInit(context.applicationInfo.nativeLibraryDir)
                    if (rc != 0) {
                        val reason = "模型启动失败 [阶段：后端初始化] nativeInit rc=$rc，错误=${nativeLastError().ifBlank { "未知" }}；下一步：重装最新版后说 模型自检"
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
                        loadedPath = ""
                        val reason = "模型启动失败 [阶段：模型加载] nativeLoad rc=$rc，错误=${nativeLastError().ifBlank { "未知" }}；下一步：删除模型包后说 模型自检 重新下载"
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
            val reason = "模型启动失败 [阶段：生成] 原生生成返回空，错误=${nativeLastError().ifBlank { "未知" }}；下一步：说 模型自检 重试"
            LocalModelManager.markFailure(context, reason)
            CoordStore.appendLog(context, "模型运行失败：$reason")
            return GenResult.Failed(reason)
        }
        val text = cleanOutput(raw)
        if (text.isBlank()) {
            val reason = "模型启动失败 [阶段：生成] 模型输出为空（原生返回 ${raw.length} 字符，均为空白/结束符）；下一步：说 模型自检 重试"
            LocalModelManager.markFailure(context, reason)
            CoordStore.appendLog(context, "模型运行失败：$reason")
            return GenResult.Failed(reason)
        }
        return GenResult.Ok(text)
    }

    /**
     * 模型自检：下载/校验模型包 -> 加载 -> 回答“只用一句话说明你的任务”。
     * 模型包缺失时先下载；下载或校验失败直接报失败，不假装通过。
     * 通过标准：输出含 总控，且含 检查/诊断/反馈 之一。
     * 手机 CPU 慢：生成超时默认 180 秒；生成失败（超时/空输出/未过门槛）
     * 再以 maxTokens=32 重试一次才算失败。失败原因带阶段与原文截断（200 字）。
     */
    suspend fun selfTest(
        context: Context,
        timeoutMs: Int = 180_000,
        maxTokens: Int = 48,
        onProgress: (Int) -> Unit = {},
        onStatus: (String) -> Unit = {}
    ): SelfTestResult {
        val prepared = withContext(Dispatchers.IO) {
            LocalModelManager.downloadModelPackIfNeeded(context, onProgress, onStatus)
        }
        if (prepared is LocalModelManager.PrepareResult.Failed) {
            LocalModelManager.markSelfTest(context, false, prepared.reason)
            CoordStore.appendLog(context, "模型自检失败：${prepared.reason}")
            return SelfTestResult(passed = false, reason = prepared.reason)
        }
        val knowledge = LocalModelManager.knowledgeText(context)
        val system = knowledge.ifBlank {
            "你是 chenhualong 的总控助手本地大脑，负责检查状态、诊断缺项和失败原因、生成反馈包。"
        }
        val first = runSelfTestAttempt(context, system, maxTokens, timeoutMs)
        if (first.passed) return first
        // 只对生成类失败重试一次（下载/校验失败上面已直接返回，不到这里）。
        val retryable = first.reason.contains("超时") || first.reason.contains("为空") ||
            first.reason.contains("未说明总控任务")
        if (!retryable) return first
        CoordStore.appendLog(
            context,
            "模型自检重试：第一次失败（${first.reason.take(120)}），改用 maxTokens=32 再试一次"
        )
        return runSelfTestAttempt(context, system, 32, timeoutMs)
    }

    private suspend fun runSelfTestAttempt(
        context: Context,
        system: String,
        maxTokens: Int,
        timeoutMs: Int
    ): SelfTestResult {
        return when (val result = generate(
            context, system, "只用一句话说明你的任务", maxTokens, timeoutMs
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
                    val reason = "模型启动失败 [阶段：生成] 输出未说明总控任务，原文（截断200字）：${output.take(200)}"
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

    /**
     * 自由问答（v5.7.7）：用户问的不是指令时，直接让本地模型回答并显示。
     * 不套总控检查门槛；调用方只做合理性过滤（非空/长度/复读），原文记日志。
     */
    suspend fun answerQuestion(context: Context, question: String): GenResult {
        val system = "你是 chenhualong 手机里的本地 AI 助手（总控助手内置开源模型）。" +
            "直接回答用户的问题，用中文，简洁准确；不知道就直说不知道，不要编造，" +
            "不要复述问题，不要输出与问题无关的内容。"
        return generate(context, system, question.take(1000), 192, 90_000)
    }

    /** 基于确定性检查事实做大白话解释；事实由调用方给定，模型不得改动结论。 */
    suspend fun explainFacts(context: Context, facts: String, strict: Boolean = false): GenResult {
        val knowledge = LocalModelManager.knowledgeText(context)
        val strictLine = if (strict) {
            "\n\n只输出总控助手的检查/诊断/反馈结论，用中文短句；不要编造、不要复述无关内容、不要输出英文或乱码。"
        } else ""
        val system = knowledge +
            "\n\n下面是确定性检查给出的事实。用两三句大白话解释：现在缺什么、先补哪一项。" +
            "只能引用事实里的结论，不许新增状态、不许改动缺项。" + strictLine
        return generate(context, system, facts.take(3000), 96, 60_000)
    }

    /** 反馈包摘要：只压缩已有反馈包内容，不新增结论。 */
    suspend fun summarizeFeedback(context: Context, feedbackPackage: String, strict: Boolean = false): GenResult {
        val knowledge = LocalModelManager.knowledgeText(context)
        val strictLine = if (strict) {
            "\n\n只输出总控助手的检查/诊断/反馈结论，用中文短句；不要编造、不要复述无关内容、不要输出英文或乱码。"
        } else ""
        val system = knowledge +
            "\n\n把下面的反馈包压缩成三句摘要：出了什么问题、缺什么、需要 Muse 修什么。" +
            "只能使用反馈包里已有的事实。" + strictLine
        return generate(context, system, feedbackPackage.take(3000), 96, 60_000)
    }
}
