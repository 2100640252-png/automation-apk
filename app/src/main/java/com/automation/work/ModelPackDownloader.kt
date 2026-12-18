package com.automation.work

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * 模型包下载器：下载 GGUF 到 filesDir/models。
 * 双源（ModelScope 优先、Hugging Face 兜底），同一 partial 文件可跨源续传；
 * 复用更新下载器的续传/重试/分类逻辑；下载后必须通过大小与 sha256 校验，
 * 校验不一致删除部分文件，绝不把残包交给模型运行时。
 *
 * v5.7.4 修复（此前缺失的 4 点）：
 * 1. 重定向 Range 丢失：两源都会 302 跳转（ModelScope -> OSS、Hugging Face -> CDN），
 *    以前 instanceFollowRedirects=true，终点回 200 时 shouldAppend=false 导致
 *    FileOutputStream(partial, append=false) 截断已下载部分。现在手动跟随重定向
 *    （最多 5 跳，每跳重带 Range 头并透传 Cookie），终点回 200 且已有部分文件时
 *    绝不截断，改为保留部分文件、换源重试。
 * 2. 前台服务：下载改由 ModelDownloadService 前台服务执行，离开软件/切后台也不停。
 * 3. 不再 5 次后死掉：前台服务内无限续重试，退避封顶 60 秒，直到成功或用户取消。
 * 4. 慢而不死会换源：60 秒无字节或 60 秒窗口平均速度低于 50KB/s 且剩余超 50MB 时，
 *    中断本次尝试（保留部分文件）并换源。
 */
object ModelPackDownloader {

    const val MODEL_URL =
        "https://huggingface.co/Qwen/Qwen2.5-0.5B-Instruct-GGUF/resolve/main/qwen2.5-0.5b-instruct-q4_k_m.gguf"
    const val MODELSCOPE_URL =
        "https://modelscope.cn/models/Qwen/Qwen2.5-0.5B-Instruct-GGUF/resolve/master/qwen2.5-0.5b-instruct-q4_k_m.gguf"
    private const val BUFFER_SIZE = 256 * 1024

    /** 60 秒收不到任何字节视为停滞（readTimeout 同步设为 60 秒，抛超时后换源重试）。 */
    const val STALL_TIMEOUT_MS = 60_000

    /** 测速窗口：60 秒内平均速度低于该值且剩余量大时换源。 */
    const val SPEED_WINDOW_MS = 60_000L
    const val MIN_SPEED_BPS = 50L * 1024L
    const val SWITCH_REMAINING_BYTES = 50L * 1024L * 1024L

    private const val MAX_REDIRECTS = 5
    private const val MAX_BACKOFF_MS = 60_000L

    /**
     * 下载源：ModelScope 优先、Hugging Face 兜底。两个源是同一文件
     * （ModelScope X-Linked-Etag 与 Hugging Face sha256 一致，首 1MB 逐字节
     * 相同，均支持 Range 206），因此同一 partial 文件可在源之间续传。
     */
    data class ModelSource(val name: String, val url: String)

    val SOURCES: List<ModelSource> = listOf(
        ModelSource("ModelScope", MODELSCOPE_URL),
        ModelSource("HuggingFace", MODEL_URL)
    )

    /** 第 1 次尝试用 ModelScope，第 2 次 Hugging Face，之后无限交替。 */
    fun sourceForAttempt(attempt: Int): ModelSource =
        SOURCES[(attempt - 1).coerceAtLeast(0) % SOURCES.size]

    /** 退避封顶 60 秒：2/5/10/20/30 秒，之后恒为 60 秒。 */
    fun cappedBackoffMs(attempt: Int): Long =
        minOf(UpdateDownloadLogic.backoffMs(attempt), MAX_BACKOFF_MS)

    /**
     * 慢速换源判定（可单测）：测速窗口满 60 秒、剩余量超 50MB、窗口平均速度低于
     * 50KB/s 时返回 true。窗口未满或剩余量小（快下完了）不换源。
     */
    fun shouldSwitchForSlowSpeed(
        windowBytes: Long,
        windowMs: Long,
        remainingBytes: Long
    ): Boolean {
        if (windowMs < SPEED_WINDOW_MS) return false
        if (remainingBytes <= SWITCH_REMAINING_BYTES) return false
        val speedBps = windowBytes * 1000L / windowMs
        return speedBps < MIN_SPEED_BPS
    }

    /**
     * 200 回应拒收判定（可单测）：服务器回 200 表示不支持续传；本地已有部分文件时
     * 绝不能从头写（会截断已下载内容），必须保留部分文件、换源重试。
     */
    fun shouldRejectFullResponse(responseCode: Int, partialBytes: Long): Boolean =
        responseCode == HttpURLConnection.HTTP_OK && partialBytes > 0L

    sealed class Result {
        data class Success(val file: File) : Result()
        data class Failed(val reason: String) : Result()
    }

    private data class ReleaseAsset(
        val url: String,
        val tag: String,
        val sizeBytes: Long,
        val sha256: String
    )

    private class ModelDownloadException(
        val category: String,
        val retryable: Boolean,
        message: String
    ) : IOException(message)

    /**
     * 下载模型包：无限续重试直到成功或取消（isCancelled 为 true 时停）。
     * 每次失败换源（ModelScope/Hugging Face 交替），退避封顶 60 秒；
     * 每次尝试都记录来源、已下载字节与本次速度；校验通过后把 partial 改名为目标文件。
     * 调用方应在前台服务里跑（见 ModelDownloadService），离开软件也不停。
     */
    fun download(
        context: Context,
        target: File,
        partial: File,
        expectedSize: Long,
        expectedSha256: String,
        onProgress: (Int) -> Unit = {},
        onStatus: (String) -> Unit = {},
        isCancelled: () -> Boolean = { false }
    ): Result {
        target.parentFile?.mkdirs()
        // 目标文件已存在时先校验：通过就直接用，不重复下载；校验失败则删除后重下。
        if (target.exists()) {
            if (ModelPackLogic.verifyAndReject(target, expectedSize, expectedSha256) == null) {
                CoordStore.appendLog(
                    context,
                    "模型：目标文件已存在并校验通过：${target.length()} 字节，不重复下载"
                )
                onStatus("模型包下载完成并校验通过")
                return Result.Success(target)
            }
        }
        if (ModelPackLogic.resumeDecision(partial.length(), expectedSize) ==
            ModelPackLogic.ResumeDecision.RESTART_OVERSIZE
        ) {
            partial.delete()
        }

        var attempt = 0
        while (!isCancelled()) {
            attempt++
            val source = sourceForAttempt(attempt)
            val attemptStartBytes = partial.length()
            val attemptStartMs = System.currentTimeMillis()
            try {
                CoordStore.appendLog(
                    context,
                    "模型：下载来源：${source.name}（第 $attempt 次尝试；已下载 $attemptStartBytes 字节，断点续传）"
                )
                val asset = modelAsset(source, expectedSize, expectedSha256)
                downloadOnce(context, asset, partial, expectedSize, onProgress, onStatus, isCancelled)
                onStatus("模型包校验中…")
                val verifyError = ModelPackLogic.verifyAndReject(partial, expectedSize, expectedSha256)
                if (verifyError != null) {
                    val reason = "$verifyError；下一步：说 模型自检 重新下载模型包"
                    CoordStore.appendLog(context, "模型：下载失败：$reason")
                    onStatus("模型：下载失败：校验不一致，看日志")
                    return Result.Failed(reason)
                }
                if (target.exists()) target.delete()
                if (!partial.renameTo(target)) {
                    partial.copyTo(target, overwrite = true)
                    partial.delete()
                }
                CoordStore.appendLog(
                    context,
                    "模型：下载完成并校验通过：${target.length()} 字节 sha256=$expectedSha256" +
                        "（来源：${source.name}，本次速度：${attemptSpeedBps(attemptStartBytes, attemptStartMs, target.length())} 字节/秒）"
                )
                onStatus("模型包下载完成并校验通过")
                return Result.Success(target)
            } catch (e: ModelDownloadException) {
                val downloaded = partial.length()
                val speed = attemptSpeedBps(attemptStartBytes, attemptStartMs, downloaded)
                if (e.category == "已取消" || !e.retryable) {
                    val reason = if (e.category == "已取消") {
                        "模型包下载已取消（已下载 $downloaded 字节）；下一步：说 模型自检 继续下载"
                    } else {
                        failureReason(e.category, downloaded, e.message.orEmpty())
                    }
                    CoordStore.appendLog(context, "模型：下载失败：$reason（来源：${source.name}，本次速度：$speed 字节/秒）")
                    onStatus("模型包下载失败（${e.category}），看日志")
                    return Result.Failed(reason)
                }
                CoordStore.appendLog(
                    context,
                    "模型：下载中断：${e.category}（已下载 $downloaded 字节，第 $attempt 次；来源：${source.name}，本次速度：$speed 字节/秒）；下一步：换源自动续传"
                )
                onStatus("模型：下载中断：${e.category}，正在换源续传（已下载 $downloaded 字节）")
                sleepCapped(attempt, isCancelled)
            } catch (e: Exception) {
                val category = UpdateDownloadLogic.classifyError(e)
                val downloaded = partial.length()
                val speed = attemptSpeedBps(attemptStartBytes, attemptStartMs, downloaded)
                CoordStore.appendLog(
                    context,
                    "模型：下载中断：$category（已下载 $downloaded 字节，第 $attempt 次，${e.javaClass.simpleName}；来源：${source.name}，本次速度：$speed 字节/秒）；下一步：换源自动续传"
                )
                onStatus("模型：下载中断：$category，正在换源续传（已下载 $downloaded 字节）")
                sleepCapped(attempt, isCancelled)
            }
        }
        val reason = "模型包下载已取消（已下载 ${partial.length()} 字节）；下一步：说 模型自检 继续下载"
        CoordStore.appendLog(context, "模型：下载失败：$reason")
        return Result.Failed(reason)
    }

    /** 可中断的退避等待：退避封顶 60 秒，取消时立即返回。 */
    private fun sleepCapped(attempt: Int, isCancelled: () -> Boolean) {
        val waitMs = cappedBackoffMs(attempt)
        val deadline = System.currentTimeMillis() + waitMs
        while (!isCancelled()) {
            val left = deadline - System.currentTimeMillis()
            if (left <= 0L) return
            Thread.sleep(minOf(left, 500L))
        }
    }

    private fun failureReason(category: String, downloadedBytes: Long, detail: String): String {
        val suffix = if (detail.isBlank()) "" else "，$detail"
        return "模型：下载失败：$category（已下载 $downloadedBytes 字节$suffix）；" +
            "下一步：检查网络和存储后说 模型自检 继续下载"
    }

    private fun attemptSpeedBps(startBytes: Long, startMs: Long, endBytes: Long): Long {
        val elapsedMs = System.currentTimeMillis() - startMs
        if (elapsedMs <= 0L) return 0L
        return (endBytes - startBytes).coerceAtLeast(0L) * 1000L / elapsedMs
    }

    private fun modelAsset(source: ModelSource, expectedSize: Long, expectedSha256: String): ReleaseAsset {
        // 双源：ModelScope 优先、Hugging Face 兜底；同一文件可跨源续传。
        // downloadOnce 负责 HTTP 分类、Range 续传和进度；下载后仍按
        // expectedSize/expectedSha256 做最终大小与 sha256 校验。
        return ReleaseAsset(
            url = source.url,
            tag = "${source.name}/Qwen2.5-0.5B-Instruct-GGUF",
            sizeBytes = expectedSize,
            sha256 = expectedSha256
        )
    }

    private fun downloadOnce(
        context: Context,
        asset: ReleaseAsset,
        partial: File,
        expectedSize: Long,
        onProgress: (Int) -> Unit,
        onStatus: (String) -> Unit,
        isCancelled: () -> Boolean = { false }
    ) {
        val decision = ModelPackLogic.resumeDecision(partial.length(), expectedSize)
        if (decision == ModelPackLogic.ResumeDecision.VERIFY_COMPLETE) return
        if (decision == ModelPackLogic.ResumeDecision.RESTART_OVERSIZE) partial.delete()

        val partialBytes = partial.length()
        val conn = openWithRedirects(asset.url, partialBytes)

        val code = conn.responseCode
        if (UpdateDownloadLogic.isRangeUnsatisfiable(code)) {
            conn.disconnect()
            if (partialBytes == expectedSize) return
            partial.delete()
            throw ModelDownloadException("连接中断", true, "Range 不可满足 HTTP 416，已清除部分文件重下")
        }
        if (code != HttpURLConnection.HTTP_OK && code != HttpURLConnection.HTTP_PARTIAL) {
            val (category, retryable) = UpdateDownloadLogic.classifyHttp(code)
            conn.disconnect()
            throw ModelDownloadException(category, retryable, "HTTP $code")
        }
        // 关键修复：服务器回 200 表示不支持续传；已有部分文件时绝不从头写
        // （FileOutputStream(partial, append=false) 会截断已下载内容），
        // 保留部分文件、抛可重试错误，让外层换源续传。
        if (shouldRejectFullResponse(code, partialBytes)) {
            conn.disconnect()
            throw ModelDownloadException(
                "连接中断", true,
                "服务器回 200 未支持续传，已保留 $partialBytes 字节，换源重试"
            )
        }

        val append = UpdateDownloadLogic.shouldAppend(code, partialBytes)
        val startBytes = if (append) partialBytes else 0L
        val contentLength = conn.contentLengthLong
        val total = when {
            expectedSize > 0L -> expectedSize
            asset.sizeBytes > 0L -> asset.sizeBytes
            contentLength > 0L -> startBytes + contentLength
            else -> 0L
        }

        val remaining = if (total > 0L) total - startBytes else 0L
        if (remaining > 0L) {
            val usable = partial.parentFile?.usableSpace ?: Long.MAX_VALUE
            if (usable < remaining) {
                conn.disconnect()
                throw ModelDownloadException(
                    "存储不足",
                    false,
                    "可用空间 $usable 字节，仍需 $remaining 字节"
                )
            }
        }

        var downloaded = startBytes
        var lastPercent = -1
        var lastLogBytes = startBytes
        var windowStartMs = System.currentTimeMillis()
        var windowStartBytes = startBytes
        conn.inputStream.use { input ->
            FileOutputStream(partial, append).use { output ->
                val buffer = ByteArray(BUFFER_SIZE)
                while (true) {
                    if (isCancelled()) {
                        throw ModelDownloadException("已取消", false, "用户取消下载")
                    }
                    val read = input.read(buffer)
                    if (read < 0) break
                    output.write(buffer, 0, read)
                    downloaded += read
                    val nowMs = System.currentTimeMillis()
                    // 慢速换源：60 秒窗口平均速度低于 50KB/s 且剩余超 50MB 时，
                    // 中断本次尝试（保留部分文件），外层换源续传。
                    if (nowMs - windowStartMs >= SPEED_WINDOW_MS) {
                        val windowBytes = downloaded - windowStartBytes
                        val windowMs = nowMs - windowStartMs
                        val remainingNow = if (total > 0L) total - downloaded else 0L
                        if (shouldSwitchForSlowSpeed(windowBytes, windowMs, remainingNow)) {
                            val speedKbps = windowBytes * 1000L / windowMs / 1024L
                            throw ModelDownloadException(
                                "下载过慢", true,
                                "60 秒平均速度 ${speedKbps}KB/s，剩余 $remainingNow 字节，换源重试"
                            )
                        }
                        windowStartMs = nowMs
                        windowStartBytes = downloaded
                    }
                    val percent = UpdateDownloadLogic.progressPercent(downloaded, total)
                    if (percent >= 0 && percent != lastPercent) {
                        lastPercent = percent
                        onProgress(percent)
                        onStatus("模型包下载中 $percent%（$downloaded/$total 字节）")
                        if (downloaded - lastLogBytes >= 10L * 1024 * 1024) {
                            lastLogBytes = downloaded
                            CoordStore.appendLog(
                                context,
                                "模型：下载进度：已下载 $percent%（$downloaded/$total 字节）"
                            )
                        }
                    }
                }
                output.flush()
            }
        }
        if (total > 0L && downloaded != total) {
            throw ModelDownloadException(
                "连接中断",
                true,
                "下载提前结束：期望 $total 字节，实际 $downloaded 字节"
            )
        }
    }

    /**
     * 手动跟随重定向（最多 5 跳）：每跳都重带 Range 头，并把服务器 Set-Cookie
     * 透传到下一跳。两源都会 302 跳转（ModelScope -> OSS、Hugging Face -> CDN），
     * 自动跟随会丢 Range，导致终点回 200、已下载部分被截断。
     * 返回已定位到最终响应的连接，调用方负责 disconnect。
     */
    private fun openWithRedirects(startUrl: String, partialBytes: Long): HttpURLConnection {
        var currentUrl = startUrl
        val cookies = mutableListOf<String>()
        var hops = 0
        while (true) {
            val conn = URL(currentUrl).openConnection() as HttpURLConnection
            conn.connectTimeout = 20_000
            // 60 秒收不到任何字节即超时：停滞的连接不再无限挂着，抛超时后换源重试。
            conn.readTimeout = STALL_TIMEOUT_MS
            conn.instanceFollowRedirects = false
            conn.setRequestProperty("User-Agent", "automation-work-model-pack")
            UpdateDownloadLogic.rangeHeader(partialBytes)?.let { conn.setRequestProperty("Range", it) }
            if (cookies.isNotEmpty()) {
                conn.setRequestProperty("Cookie", cookies.joinToString("; "))
            }
            val code = conn.responseCode
            // 收集本跳的 Cookie，供下一跳使用。
            conn.headerFields["Set-Cookie"]?.forEach { raw ->
                val pair = raw.substringBefore(";").trim()
                if (pair.isNotBlank() && cookies.none { it.substringBefore("=") == pair.substringBefore("=") }) {
                    cookies.add(pair)
                }
            }
            if (code !in listOf(
                    HttpURLConnection.HTTP_MOVED_PERM,
                    HttpURLConnection.HTTP_MOVED_TEMP,
                    HttpURLConnection.HTTP_SEE_OTHER,
                    307, 308
                )
            ) {
                return conn
            }
            val location = conn.getHeaderField("Location")
            conn.disconnect()
            if (location.isNullOrBlank()) {
                throw ModelDownloadException("连接中断", true, "重定向无 Location（HTTP $code）")
            }
            hops++
            if (hops > MAX_REDIRECTS) {
                throw ModelDownloadException("连接中断", true, "重定向超过 $MAX_REDIRECTS 跳")
            }
            currentUrl = URL(URL(currentUrl), location).toString()
        }
    }
}
