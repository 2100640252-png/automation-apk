package com.automation.work

import android.content.Context
import java.io.File

/**
 * 开源本地模型包状态（专属总控的模型层）。
 *
 * 当前总控的事实判定与指令理解由确定性检查 + 本地理解引擎完成，
 * 不依赖模型包；模型包用于后续本地语言增强。模型包未安装时如实报告
 * 缺模型包，绝不伪装已接入大模型推理，也绝不阻断检查与执行。
 */
object LocalModelManager {

    const val EXPECTED_MODEL = "Qwen2.5-0.5B-Instruct GGUF"

    data class ModelStatus(
        val installed: Boolean,
        val fileName: String = "",
        val sizeBytes: Long = 0L
    ) {
        fun describe(): String = if (installed) {
            "模型包已安装：$fileName（${sizeBytes / 1024 / 1024}MB）"
        } else {
            "模型包未安装：缺开源模型包（$EXPECTED_MODEL）；总控检查与执行不受影响，" +
                "下一步：把模型包放入应用模型目录后重启总控助手"
        }
    }

    fun modelDir(context: Context): File = File(context.filesDir, "models")

    fun status(context: Context): ModelStatus {
        val dir = modelDir(context)
        val file = dir.listFiles()?.firstOrNull { it.isFile && it.name.endsWith(".gguf", ignoreCase = true) }
        return if (file != null) {
            ModelStatus(installed = true, fileName = file.name, sizeBytes = file.length())
        } else {
            ModelStatus(installed = false)
        }
    }
}
