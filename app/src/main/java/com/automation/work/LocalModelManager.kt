package com.automation.work

import android.content.Context
import java.io.File
import java.security.MessageDigest

/**
 * 内置开源模型管理：模型文件随 APK 打包在 assets 里（构建时下载并校验），
 * 首次使用时解压到 filesDir 并再次校验大小与 sha256，校验通过才算就绪。
 */
object LocalModelManager {

    const val EXPECTED_MODEL = "Qwen2.5-0.5B-Instruct Q4_K_M GGUF"
    const val MODEL_ASSET = "models/qwen2.5-0.5b-instruct-q4_k_m.gguf"
    const val EXPECTED_SIZE = 491400032L
    const val EXPECTED_SHA256 = "74a4da8c9fdbcd15bd1f6d01d621410d31c6fc00986f5eb687824e7b93d7a9db"

    private const val PREFS = "local_model"
    private const val KEY_VERIFIED_SHA = "verified_sha"
    private const val KEY_SELF_TEST_PASSED = "self_test_passed"
    private const val KEY_LAST_FAILURE = "last_failure"

    data class ModelStatus(
        val builtIn: Boolean,
        val ready: Boolean,
        val selfTestPassed: Boolean = false,
        val fileName: String = "",
        val sizeBytes: Long = 0L,
        val failureReason: String = ""
    ) {
        // 兼容旧诊断字段：ready 才算可用。
        val installed: Boolean get() = ready

        fun describe(): String = when {
            !builtIn ->
                "模型资产缺失：APK 内没有 $MODEL_ASSET；下一步：覆盖安装 v5.7.0（模型在包内）"
            ready && selfTestPassed ->
                "模型已内置/已就绪/自检通过：$EXPECTED_MODEL（${sizeBytes / 1024 / 1024}MB）"
            ready ->
                "模型已内置/已就绪，未自检：$EXPECTED_MODEL（${sizeBytes / 1024 / 1024}MB）；下一步：说 模型自检"
            failureReason.isNotBlank() ->
                "模型已内置，未就绪：$failureReason；下一步：说 模型自检 重新准备"
            else ->
                "模型已内置，未就绪：待首次准备；下一步：说 模型自检"
        }
    }

    fun modelDir(context: Context): File = File(context.filesDir, "models")

    fun modelFile(context: Context): File =
        File(modelDir(context), "qwen2.5-0.5b-instruct-q4_k_m.gguf")

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** 快速状态（不算哈希，不阻塞界面）：资产是否存在、解压文件是否已校验、是否自检通过。 */
    fun status(context: Context): ModelStatus {
        val assetLength = runCatching {
            context.assets.openFd(MODEL_ASSET).use { it.length }
        }.getOrDefault(-1L)
        val builtIn = assetLength == EXPECTED_SIZE
        val file = modelFile(context)
        val verified = prefs(context).getString(KEY_VERIFIED_SHA, "") == EXPECTED_SHA256
        val ready = builtIn && file.exists() && file.length() == EXPECTED_SIZE && verified
        return ModelStatus(
            builtIn = builtIn,
            ready = ready,
            selfTestPassed = prefs(context).getBoolean(KEY_SELF_TEST_PASSED, false),
            fileName = if (file.exists()) file.name else "",
            sizeBytes = if (file.exists()) file.length() else assetLength.coerceAtLeast(0),
            failureReason = when {
                assetLength < 0 -> "模型资产缺失：assets/$MODEL_ASSET 不存在"
                !builtIn -> "模型资产大小不对：期望 $EXPECTED_SIZE，实际 $assetLength"
                else -> prefs(context).getString(KEY_LAST_FAILURE, "").orEmpty()
            }
        )
    }

    sealed class PrepareResult {
        data class Ready(val file: File) : PrepareResult()
        data class Failed(val reason: String) : PrepareResult()
    }

    /**
     * 把 assets 里的模型解压到 filesDir 并校验。onProgress 回报 0-100。
     * 成功日志：模型已就绪。失败原因写回状态，供诊断引用。
     */
    fun ensureExtracted(context: Context, onProgress: (Int) -> Unit = {}): PrepareResult {
        val current = status(context)
        if (current.ready) return PrepareResult.Ready(modelFile(context))
        if (!current.builtIn) {
            val reason = current.failureReason.ifBlank { "模型资产缺失：assets/$MODEL_ASSET" }
            markFailure(context, reason)
            return PrepareResult.Failed(reason)
        }
        val dir = modelDir(context)
        if (!dir.exists()) dir.mkdirs()
        val target = modelFile(context)
        val tmp = File(dir, target.name + ".tmp")
        return try {
            val digest = MessageDigest.getInstance("SHA-256")
            var copied = 0L
            var lastPercent = -1
            context.assets.open(MODEL_ASSET).use { input ->
                tmp.outputStream().use { output ->
                    val buffer = ByteArray(1024 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        digest.update(buffer, 0, read)
                        copied += read
                        val percent = (copied * 100 / EXPECTED_SIZE).toInt()
                        if (percent != lastPercent && percent % 10 == 0) {
                            lastPercent = percent
                            onProgress(percent)
                        }
                    }
                }
            }
            val actualSha = digest.digest().joinToString("") { "%02x".format(it) }
            if (copied != EXPECTED_SIZE || actualSha != EXPECTED_SHA256) {
                tmp.delete()
                val reason = "模型校验失败：期望 size=$EXPECTED_SIZE sha256=$EXPECTED_SHA256，" +
                    "实际 size=$copied sha256=$actualSha"
                markFailure(context, reason)
                return PrepareResult.Failed(reason)
            }
            if (target.exists()) target.delete()
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
            prefs(context).edit()
                .putString(KEY_VERIFIED_SHA, EXPECTED_SHA256)
                .remove(KEY_LAST_FAILURE)
                .apply()
            onProgress(100)
            CoordStore.appendLog(context, "模型已就绪：$EXPECTED_MODEL size=$copied sha256=$actualSha")
            PrepareResult.Ready(target)
        } catch (e: Exception) {
            runCatching { tmp.delete() }
            val reason = "模型准备失败：${e.javaClass.simpleName} ${e.message.orEmpty()}"
            markFailure(context, reason)
            PrepareResult.Failed(reason)
        }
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

    fun knowledgeText(context: Context): String = runCatching {
        context.assets.open("master_knowledge.txt").bufferedReader().use { it.readText() }
    }.getOrDefault("")
}
