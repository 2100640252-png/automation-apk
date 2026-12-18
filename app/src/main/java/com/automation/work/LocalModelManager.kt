package com.automation.work

import android.content.Context
import java.io.File

/** 可单测的模型包状态判定：缺失、部分下载、待校验、就绪、无效。 */
object ModelPackLogic {

    enum class PackState { ABSENT, PARTIAL, PRESENT_UNVERIFIED, READY, INVALID }

    enum class ResumeDecision { START, RESUME, VERIFY_COMPLETE, RESTART_OVERSIZE }

    data class PackAssessment(
        val state: PackState,
        val downloadedBytes: Long,
        val failureReason: String = ""
    )

    fun assess(
        finalExists: Boolean,
        finalSize: Long,
        verified: Boolean,
        partialBytes: Long,
        expectedSize: Long,
        failureReason: String = ""
    ): PackAssessment = when {
        finalExists && finalSize == expectedSize && verified ->
            PackAssessment(PackState.READY, expectedSize)
        finalExists && finalSize == expectedSize ->
            PackAssessment(
                PackState.PRESENT_UNVERIFIED,
                expectedSize,
                "模型包未校验：下一步：说 模型自检 校验并自检"
            )
        finalExists ->
            PackAssessment(
                PackState.INVALID,
                finalSize,
                "模型校验失败：期望大小 $expectedSize 字节，实际 $finalSize 字节"
            )
        partialBytes > expectedSize ->
            PackAssessment(
                PackState.INVALID,
                partialBytes,
                "模型校验失败：部分文件过大，期望大小 $expectedSize 字节，实际 $partialBytes 字节"
            )
        partialBytes > 0L ->
            PackAssessment(PackState.PARTIAL, partialBytes, failureReason)
        else ->
            PackAssessment(PackState.ABSENT, 0L, failureReason)
    }

    fun resumeDecision(partialBytes: Long, expectedSize: Long): ResumeDecision = when {
        partialBytes <= 0L -> ResumeDecision.START
        partialBytes < expectedSize -> ResumeDecision.RESUME
        partialBytes == expectedSize -> ResumeDecision.VERIFY_COMPLETE
        else -> ResumeDecision.RESTART_OVERSIZE
    }

    /**
     * 校验模型文件；不一致时删除该文件并返回确切原因。
     * 返回 null 表示大小与 sha256 都通过，文件可加载。
     */
    fun verifyAndReject(file: File, expectedSize: Long, expectedSha256: String): String? {
        val error = UpdateDownloadLogic.verify(file, expectedSize, expectedSha256)
            ?.replaceFirst("校验不一致", "模型校验失败")
        if (error != null) {
            runCatching { file.delete() }
        }
        return error
    }
}

/**
 * 开源模型包管理：v5.7.2 起 GGUF 不再打进 APK。
 * 模型包从官方 Hugging Face Qwen 仓库单独下载到 filesDir/models，校验大小与 sha256 后才加载；
 * 缺失时只报“模型包未下载”，确定性总控继续工作，不假装模型可用。
 */
object LocalModelManager {

    const val EXPECTED_MODEL = "Qwen2.5-0.5B-Instruct Q4_K_M GGUF"
    const val MODEL_FILE_NAME = "qwen2.5-0.5b-instruct-q4_k_m.gguf"
    const val MODEL_RELEASE_ASSET = MODEL_FILE_NAME
    const val EXPECTED_SIZE = 491400032L
    const val EXPECTED_SHA256 = "74a4da8c9fdbcd15bd1f6d01d621410d31c6fc00986f5eb687824e7b93d7a9db"

    /** 模型装进总控后的成功文案：聊天面板与模型通知都用这一句。 */
    const val INSTALL_SUCCESS_TEXT = "模型安装成功"

    private const val PREFS = "local_model"
    private const val KEY_VERIFIED_SHA = "verified_sha"
    private const val KEY_SELF_TEST_PASSED = "self_test_passed"
    private const val KEY_LAST_FAILURE = "last_failure"

    data class ModelStatus(
        val downloaded: Boolean,
        val ready: Boolean,
        val partialBytes: Long = 0L,
        val selfTestPassed: Boolean = false,
        val fileName: String = "",
        val sizeBytes: Long = 0L,
        val failureReason: String = ""
    ) {
        // 兼容旧诊断字段：ready 才算可用。
        val installed: Boolean get() = ready

        fun describe(): String = when {
            ready && selfTestPassed ->
                "模型包已下载/已就绪/自检通过：$EXPECTED_MODEL（${sizeBytes / 1024 / 1024}MB）"
            ready ->
                "模型包已下载/已就绪，未自检：$EXPECTED_MODEL（${sizeBytes / 1024 / 1024}MB）；下一步：说 模型自检"
            partialBytes > 0L ->
                "模型包未下载：已下载 $partialBytes 字节，未完成；下一步：说 模型自检 继续下载模型包"
            failureReason.isNotBlank() ->
                "$failureReason；下一步：说 模型自检 下载模型包并自检"
            else ->
                "模型包未下载：$EXPECTED_MODEL（约${EXPECTED_SIZE / 1024 / 1024}MB）；下一步：说 模型自检 下载模型包并自检"
        }
    }

    fun modelDir(context: Context): File = File(context.filesDir, "models")

    fun modelFile(context: Context): File = File(modelDir(context), MODEL_FILE_NAME)

    fun partialFile(context: Context): File = File(modelDir(context), "$MODEL_FILE_NAME.part")

    /** 进程内自动下载只触发一次的守卫（主界面与总控共用）。 */
    @Volatile
    private var autoDownloadLaunched = false

    /**
     * 打开软件时自动检测模型并开下载（只触发、不等待）：缺失/部分下载/未校验时
     * 启动模型前台服务开始下载；已就绪时什么都不做（加载安装/自检在总控里做）。
     * 只碰 filesDir/models，与更新通道（filesDir/updates）完全独立。
     */
    fun maybeAutoStartModelDownload(context: Context) {
        if (autoDownloadLaunched) return
        val status = status(context)
        if (status.ready) return
        autoDownloadLaunched = true
        CoordStore.appendLog(context, "模型：打开软件自动检测：${status.describe()}；下一步：自动开始前台下载")
        ModelDownloadService.start(context)
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** 快速状态（不算哈希，不阻塞界面）：最终文件、部分文件与已校验标记。 */
    fun status(context: Context): ModelStatus {
        val file = modelFile(context)
        val partial = partialFile(context)
        val verified = prefs(context).getString(KEY_VERIFIED_SHA, "") == EXPECTED_SHA256
        val lastFailure = prefs(context).getString(KEY_LAST_FAILURE, "").orEmpty()
        val assessment = ModelPackLogic.assess(
            finalExists = file.exists(),
            finalSize = if (file.exists()) file.length() else 0L,
            verified = verified,
            partialBytes = if (partial.exists()) partial.length() else 0L,
            expectedSize = EXPECTED_SIZE,
            failureReason = lastFailure
        )
        val downloaded = assessment.state == ModelPackLogic.PackState.READY ||
            assessment.state == ModelPackLogic.PackState.PRESENT_UNVERIFIED
        return ModelStatus(
            downloaded = downloaded,
            ready = assessment.state == ModelPackLogic.PackState.READY,
            partialBytes = if (partial.exists()) partial.length() else 0L,
            selfTestPassed = prefs(context).getBoolean(KEY_SELF_TEST_PASSED, false),
            fileName = if (file.exists()) file.name else "",
            sizeBytes = when {
                file.exists() -> file.length()
                partial.exists() -> partial.length()
                else -> 0L
            },
            failureReason = when (assessment.state) {
                ModelPackLogic.PackState.READY -> ""
                ModelPackLogic.PackState.PRESENT_UNVERIFIED -> assessment.failureReason
                ModelPackLogic.PackState.INVALID -> assessment.failureReason
                ModelPackLogic.PackState.PARTIAL -> ""
                ModelPackLogic.PackState.ABSENT -> lastFailure
            }
        )
    }

    sealed class PrepareResult {
        data class Ready(val file: File) : PrepareResult()
        data class Failed(val reason: String) : PrepareResult()
    }

    /**
     * 只返回已下载且校验通过的模型文件，不触发下载。
     * 文件存在但未校验时现算 sha256；校验失败删除文件并报确切原因。
     */
    fun readyFile(context: Context): PrepareResult {
        val current = status(context)
        if (current.ready) return PrepareResult.Ready(modelFile(context))

        val file = modelFile(context)
        if (file.exists()) {
            val error = ModelPackLogic.verifyAndReject(file, EXPECTED_SIZE, EXPECTED_SHA256)
            if (error != null) {
                clearVerified(context)
                val reason = "$error；下一步：说 模型自检 重新下载模型包"
                markFailure(context, reason)
                return PrepareResult.Failed(reason)
            }
            markVerified(context)
            CoordStore.appendLog(context, "模型已就绪：$EXPECTED_MODEL size=$EXPECTED_SIZE sha256=$EXPECTED_SHA256")
            return PrepareResult.Ready(file)
        }

        val partial = partialFile(context)
        val reason = if (partial.exists() && partial.length() > 0L) {
            "模型包未下载：已下载 ${partial.length()} 字节，未完成；下一步：说 模型自检 继续下载模型包"
        } else {
            "模型包未下载：下一步：说 模型自检 下载模型包并自检"
        }
        return PrepareResult.Failed(reason)
    }

    /**
     * 模型自检专用准备：缺失或部分下载时先下载模型包，校验通过后才返回 Ready。
     * 下载失败只报确切类别，不会把自检伪装成通过。
     *
     * v5.7.4：下载改由 ModelDownloadService 前台服务执行（离开软件也不停，
     * 无限续重试直到成功或用户在通知栏点取消）。这里启动服务后等待它完成；
     * 服务启动失败时退回直接下载（仍无限续重试）。
     */
    fun downloadModelPackIfNeeded(
        context: Context,
        onProgress: (Int) -> Unit = {},
        onStatus: (String) -> Unit = {}
    ): PrepareResult {
        when (val ready = readyFile(context)) {
            is PrepareResult.Ready -> return ready
            is PrepareResult.Failed -> {
                if (!ready.reason.startsWith("模型包未下载") &&
                    !ready.reason.startsWith("模型校验失败")
                ) {
                    return ready
                }
            }
        }
        val serviceStarted = ModelDownloadService.start(context)
        if (!serviceStarted && !ModelDownloadState.running) {
            // 前台服务起不来时的退路：直接下载（无限续重试，取消只能靠下次自检）。
            return downloadDirect(context, onProgress, onStatus)
        }
        while (ModelDownloadState.running) {
            if (ModelDownloadState.percent >= 0) onProgress(ModelDownloadState.percent)
            onStatus(ModelDownloadState.statusText)
            Thread.sleep(500L)
        }
        if (ModelDownloadState.finishedOk) {
            val file = modelFile(context)
            if (file.exists() && file.length() == EXPECTED_SIZE) {
                markVerified(context)
                onProgress(100)
                CoordStore.appendLog(
                    context,
                    "模型已就绪：$EXPECTED_MODEL size=${file.length()} sha256=$EXPECTED_SHA256"
                )
                return PrepareResult.Ready(file)
            }
        }
        val reason = ModelDownloadState.failureReason.ifBlank {
            "模型包下载失败：服务异常结束（已下载 ${partialFile(context).length()} 字节）；下一步：说 模型自检 继续下载"
        }
        markFailure(context, reason)
        return PrepareResult.Failed(reason)
    }

    /** 前台服务起不来时的直接下载退路：与服务内同一套下载逻辑。 */
    private fun downloadDirect(
        context: Context,
        onProgress: (Int) -> Unit,
        onStatus: (String) -> Unit
    ): PrepareResult {
        return when (val result = ModelPackDownloader.download(
            context = context,
            target = modelFile(context),
            partial = partialFile(context),
            expectedSize = EXPECTED_SIZE,
            expectedSha256 = EXPECTED_SHA256,
            onProgress = onProgress,
            onStatus = onStatus
        )) {
            is ModelPackDownloader.Result.Success -> {
                markVerified(context)
                onProgress(100)
                CoordStore.appendLog(
                    context,
                    "模型已就绪：$EXPECTED_MODEL size=${result.file.length()} sha256=$EXPECTED_SHA256"
                )
                PrepareResult.Ready(result.file)
            }
            is ModelPackDownloader.Result.Failed -> {
                markFailure(context, result.reason)
                PrepareResult.Failed(result.reason)
            }
        }
    }

    /** 前台服务下载完成并校验通过后调用：记下已校验标记。 */
    fun markPackReady(context: Context) {
        markVerified(context)
    }

    fun markSelfTest(context: Context, passed: Boolean, detail: String) {
        prefs(context).edit()
            .putBoolean(KEY_SELF_TEST_PASSED, passed)
            .apply {
                if (passed) remove(KEY_LAST_FAILURE) else putString(KEY_LAST_FAILURE, detail)
            }
            .apply()
    }

    fun markFailure(context: Context, reason: String) {
        prefs(context).edit().putString(KEY_LAST_FAILURE, reason).apply()
    }

    private fun markVerified(context: Context) {
        prefs(context).edit()
            .putString(KEY_VERIFIED_SHA, EXPECTED_SHA256)
            .remove(KEY_LAST_FAILURE)
            .apply()
    }

    private fun clearVerified(context: Context) {
        prefs(context).edit()
            .remove(KEY_VERIFIED_SHA)
            .putBoolean(KEY_SELF_TEST_PASSED, false)
            .apply()
    }

    fun knowledgeText(context: Context): String = runCatching {
        context.assets.open("master_knowledge.txt").bufferedReader().use { it.readText() }
    }.getOrDefault("")
}
