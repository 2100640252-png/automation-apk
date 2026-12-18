package com.automation.work

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.security.MessageDigest

/** 检查更新结果：状态文案 + 下载所需的地址、大小与期望校验值。 */
data class UpdateInfo(
    val statusText: String,
    val url: String = "",
    val tag: String = "",
    val sizeBytes: Long = 0L,
    val sha256: String = ""
)

/** 下载进度共享状态：前台服务写入，更新界面轮询显示。 */
object UpdateDownloadState {
    @Volatile var running: Boolean = false
    @Volatile var percent: Int = -1
    @Volatile var downloadedBytes: Long = 0L
    @Volatile var totalBytes: Long = 0L
    @Volatile var statusText: String = "更新：未下载"
    @Volatile var finishedOk: Boolean = false

    fun reset() {
        running = false
        percent = -1
        downloadedBytes = 0L
        totalBytes = 0L
        statusText = "更新：未下载"
        finishedOk = false
    }
}

/** 可单测的下载决策逻辑：续传、重试分类、校验。 */
object UpdateDownloadLogic {

    fun rangeHeader(partialBytes: Long): String? =
        if (partialBytes > 0L) "bytes=$partialBytes-" else null

    /** 只有服务器回 206 且本地已有部分文件时才追加写入；回 200 必须从头写。 */
    fun shouldAppend(responseCode: Int, partialBytes: Long): Boolean =
        responseCode == HttpURLConnection.HTTP_PARTIAL && partialBytes > 0L

    fun isRangeUnsatisfiable(responseCode: Int): Boolean =
        responseCode == 416

    /** 返回 (失败类别, 是否值得重试)。 */
    fun classifyHttp(responseCode: Int): Pair<String, Boolean> = when {
        responseCode == 408 || responseCode == 429 -> "网络超时" to true
        responseCode in 500..599 -> "连接中断" to true
        responseCode in 400..499 -> "连接中断" to false
        else -> "连接中断" to true
    }

    fun classifyError(e: Throwable): String = when (e) {
        is SocketTimeoutException -> "网络超时"
        is UnknownHostException, is ConnectException -> "连接中断"
        is IOException -> {
            val msg = e.message.orEmpty()
            if (msg.contains("No space", ignoreCase = true) ||
                msg.contains("ENOSPC", ignoreCase = true)
            ) "存储不足" else "连接中断"
        }
        else -> "连接中断"
    }

    fun backoffMs(attempt: Int): Long = when (attempt) {
        1 -> 2_000L
        2 -> 5_000L
        3 -> 10_000L
        4 -> 20_000L
        else -> 30_000L
    }

    /** 版本号比较：tag v5.9.2 与当前 5.9.1 逐段比，全部数字段参与。 */
    fun compareVersions(a: String, b: String): Int {
        fun parts(v: String) = v.trim().removePrefix("v").removePrefix("V")
            .split(".").map { it.takeWhile { c -> c.isDigit() }.toIntOrNull() ?: 0 }
        val pa = parts(a); val pb = parts(b)
        for (i in 0 until maxOf(pa.size, pb.size)) {
            val d = (pa.getOrElse(i) { 0 }).compareTo(pb.getOrElse(i) { 0 })
            if (d != 0) return d
        }
        return 0
    }

    /** 下载镜像轮换：直连优先，失败换镜像，校验值不变。 */
    fun mirrorUrls(url: String): List<String> = listOf(
        url,
        "https://gh-proxy.com/$url",
        "https://ghfast.top/$url"
    ).distinct()

    fun progressPercent(downloadedBytes: Long, totalBytes: Long): Int =
        if (totalBytes > 0L) ((downloadedBytes * 100L) / totalBytes).toInt().coerceIn(0, 100) else -1

    /**
     * 校验下载文件：大小（已知时）与 sha256（已知时）都必须一致。
     * 返回 null 表示通过；否则返回确切失败原因（含期望/实际）。
     */
    fun verify(file: File, expectedSize: Long, expectedSha256: String): String? {
        if (!file.exists() || file.length() <= 0L) {
            return "校验不一致：文件为空（实际 ${file.length()} 字节）"
        }
        if (expectedSize > 0L && file.length() != expectedSize) {
            return "校验不一致：期望大小 $expectedSize 字节，实际 ${file.length()} 字节"
        }
        if (expectedSha256.isNotBlank()) {
            val actual = UpdateManager.sha256(file)
            if (!actual.equals(expectedSha256, ignoreCase = true)) {
                return "校验不一致：期望 sha256=$expectedSha256，实际 sha256=$actual"
            }
        }
        return null
    }
}

object UpdateManager {
    private const val LATEST_URL =
        "https://api.github.com/repos/2100640252-png/automation-apk/releases/latest"
    private const val MAX_ATTEMPTS = 5
    private const val BUFFER_SIZE = 64 * 1024

    fun check(context: Context): UpdateInfo {
        return try {
            val conn = URL(LATEST_URL).openConnection() as HttpURLConnection
            conn.connectTimeout = 15000
            conn.readTimeout = 15000
            conn.setRequestProperty("Accept", "application/vnd.github+json")
            val body = conn.inputStream.bufferedReader().readText()
            val json = JSONObject(body)
            val assets = json.optJSONArray("assets")
            var url = ""
            var digest = ""
            var size = 0L
            val tag = json.optString("tag_name", "")
            if (assets != null) {
                for (i in 0 until assets.length()) {
                    val asset = assets.getJSONObject(i)
                    if (asset.optString("name") == "app-release.apk") {
                        url = asset.optString("browser_download_url")
                        digest = asset.optString("digest").removePrefix("sha256:")
                        size = asset.optLong("size", 0L)
                    }
                }
            }
            if (url.isBlank()) {
                CoordStore.appendLog(context, "检查更新失败：最新发布没有 APK 附件")
                return UpdateInfo("更新：没找到安装包")
            }
            val currentVersion = runCatching {
                context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty()
            }.getOrDefault("")
            val currentDigest = sha256(File(context.applicationInfo.sourceDir))
            val legacyCiTag = tag.matches(Regex("v2\\.0\\.\\d+"))
            if (!legacyCiTag && UpdateDownloadLogic.compareVersions(tag, currentVersion) <= 0) {
                UpdateInfo("更新：已是最新（当前 $currentVersion，最新发布 $tag）")
            } else if (digest.isNotBlank() && digest == currentDigest) {
                UpdateInfo("更新：已是最新（$tag）")
            } else {
                CoordStore.appendLog(context, "检查更新：发现新版 $tag（大小 $size 字节）")
                UpdateInfo("更新：有新版 $tag，可下载安装", url, tag, size, digest)
            }
        } catch (e: Exception) {
            CoordStore.appendLog(context, "检查更新失败：${e.javaClass.simpleName} ${e.message}")
            UpdateInfo("更新：检查失败，看日志")
        }
    }

    /** 启动前台下载服务；已在下载时不重复启动。 */
    fun startDownload(context: Context, info: UpdateInfo): Boolean {
        if (info.url.isBlank()) return false
        if (UpdateDownloadState.running) return true
        UpdateDownloadState.reset()
        UpdateDownloadState.running = true
        UpdateDownloadState.totalBytes = info.sizeBytes
        UpdateDownloadState.statusText = "更新：下载中 0%"
        val intent = Intent(context, UpdateDownloadService::class.java).apply {
            putExtra(UpdateDownloadService.EXTRA_URL, info.url)
            putExtra(UpdateDownloadService.EXTRA_TAG, info.tag)
            putExtra(UpdateDownloadService.EXTRA_SIZE, info.sizeBytes)
            putExtra(UpdateDownloadService.EXTRA_SHA256, info.sha256)
        }
        ContextCompat.startForegroundService(context, intent)
        return true
    }

    /**
     * 断点续传下载 + 校验 + 打开安装。由前台服务线程调用。
     * 部分文件保存在 filesDir/updates，进程被杀后再次下载会从已有字节续传。
     */
    fun downloadAndInstall(
        context: Context,
        info: UpdateInfo,
        onProgress: (String) -> Unit = {}
    ): Boolean {
        val dir = File(context.filesDir, "updates").apply { mkdirs() }
        val partial = File(dir, "app-update.apk.part")
        val target = File(dir, "app-update.apk")

        // 已有校验通过的完整包：直接安装，不重复下载。
        if (target.exists() && UpdateDownloadLogic.verify(target, info.sizeBytes, info.sha256) == null) {
            CoordStore.appendLog(context, "更新包已下载并校验通过，直接打开安装")
            return installVerified(context, target)
        }
        if (info.sizeBytes > 0L && partial.length() > info.sizeBytes) {
            partial.delete()
        }

        var lastCategory = "连接中断"
        val mirrors = UpdateDownloadLogic.mirrorUrls(info.url)
        for (attempt in 1..MAX_ATTEMPTS) {
            try {
                val mirrorInfo = info.copy(url = mirrors[(attempt - 1) % mirrors.size])
                if (attempt > 1) {
                    CoordStore.appendLog(context, "更新下载换镜像重试（第 $attempt 次）：${mirrorInfo.url}")
                    setStatus("更新：换镜像续传中（第 $attempt 次）", onProgress)
                }
                downloadOnce(context, mirrorInfo, partial, onProgress)
                val verifyError = UpdateDownloadLogic.verify(partial, info.sizeBytes, info.sha256)
                if (verifyError != null) {
                    val downloaded = partial.length()
                    partial.delete()
                    val msg = "更新下载失败：$verifyError（已下载 $downloaded 字节）；下一步：重新点下载安装"
                    CoordStore.appendLog(context, msg)
                    setStatus("更新：下载失败，校验不一致，看日志", onProgress)
                    return false
                }
                if (target.exists()) target.delete()
                if (!partial.renameTo(target)) {
                    partial.copyTo(target, overwrite = true)
                    partial.delete()
                }
                CoordStore.appendLog(context, "更新下载完成并校验通过：${target.length()} 字节")
                setStatus("更新：下载完成，正在打开安装", onProgress)
                return installVerified(context, target)
            } catch (e: UpdateDownloadException) {
                lastCategory = e.category
                val downloaded = partial.length()
                if (!e.retryable || attempt == MAX_ATTEMPTS) {
                    val msg = "更新下载失败：${e.category}（已下载 $downloaded 字节）；下一步：检查网络后重试，已下载部分会续传"
                    CoordStore.appendLog(context, msg)
                    setStatus("更新：下载失败（${e.category}），看日志", onProgress)
                    return false
                }
                CoordStore.appendLog(
                    context,
                    "更新下载中断：${e.category}（已下载 $downloaded 字节，第 $attempt 次）；下一步：自动续传"
                )
                setStatus("更新：${e.category}，正在续传（已下载 $downloaded 字节）", onProgress)
                Thread.sleep(UpdateDownloadLogic.backoffMs(attempt))
            } catch (e: Exception) {
                lastCategory = UpdateDownloadLogic.classifyError(e)
                val downloaded = partial.length()
                if (attempt == MAX_ATTEMPTS) {
                    val msg = "更新下载失败：$lastCategory（已下载 $downloaded 字节，${e.javaClass.simpleName} ${e.message}）；下一步：检查网络后重试，已下载部分会续传"
                    CoordStore.appendLog(context, msg)
                    setStatus("更新：下载失败（$lastCategory），看日志", onProgress)
                    return false
                }
                CoordStore.appendLog(
                    context,
                    "更新下载中断：$lastCategory（已下载 $downloaded 字节，第 $attempt 次，${e.javaClass.simpleName}）；下一步：自动续传"
                )
                setStatus("更新：$lastCategory，正在续传（已下载 $downloaded 字节）", onProgress)
                Thread.sleep(UpdateDownloadLogic.backoffMs(attempt))
            }
        }
        CoordStore.appendLog(context, "更新下载失败：$lastCategory（重试 $MAX_ATTEMPTS 次仍失败）")
        return false
    }

    private class UpdateDownloadException(
        val category: String,
        val retryable: Boolean,
        message: String
    ) : IOException(message)

    private fun downloadOnce(
        context: Context,
        info: UpdateInfo,
        partial: File,
        onProgress: (String) -> Unit
    ) {
        val partialBytes = partial.length()
        val conn = URL(info.url).openConnection() as HttpURLConnection
        conn.connectTimeout = 20_000
        conn.readTimeout = 120_000
        conn.instanceFollowRedirects = true
        conn.setRequestProperty("User-Agent", "automation-work-updater")
        UpdateDownloadLogic.rangeHeader(partialBytes)?.let { conn.setRequestProperty("Range", it) }

        val code = conn.responseCode
        if (UpdateDownloadLogic.isRangeUnsatisfiable(code)) {
            conn.disconnect()
            if (info.sizeBytes > 0L && partialBytes == info.sizeBytes) return
            partial.delete()
            throw UpdateDownloadException("连接中断", true, "Range 不可满足 HTTP 416，已清除部分文件重下")
        }
        if (code != HttpURLConnection.HTTP_OK && code != HttpURLConnection.HTTP_PARTIAL) {
            val (category, retryable) = UpdateDownloadLogic.classifyHttp(code)
            conn.disconnect()
            throw UpdateDownloadException(category, retryable, "HTTP $code")
        }

        val append = UpdateDownloadLogic.shouldAppend(code, partialBytes)
        val startBytes = if (append) partialBytes else 0L
        val contentLength = conn.contentLengthLong
        val total = when {
            info.sizeBytes > 0L -> info.sizeBytes
            contentLength > 0L -> startBytes + contentLength
            else -> 0L
        }
        UpdateDownloadState.totalBytes = total

        val remaining = if (total > 0L) total - startBytes else 0L
        if (remaining > 0L) {
            val usable = partial.parentFile?.usableSpace ?: Long.MAX_VALUE
            if (usable < remaining) {
                conn.disconnect()
                throw UpdateDownloadException(
                    "存储不足", false,
                    "可用空间 $usable 字节，仍需 $remaining 字节"
                )
            }
        }

        var downloaded = startBytes
        var lastPercent = -1
        var lastLogBytes = startBytes
        conn.inputStream.use { input ->
            FileOutputStream(partial, append).use { output ->
                val buffer = ByteArray(BUFFER_SIZE)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    output.write(buffer, 0, read)
                    downloaded += read
                    val percent = UpdateDownloadLogic.progressPercent(downloaded, total)
                    UpdateDownloadState.downloadedBytes = downloaded
                    if (percent >= 0 && percent != lastPercent) {
                        lastPercent = percent
                        UpdateDownloadState.percent = percent
                        setStatus("更新：下载中 $percent%（$downloaded/$total 字节）", onProgress)
                        if (downloaded - lastLogBytes >= 10L * 1024 * 1024) {
                            lastLogBytes = downloaded
                            CoordStore.appendLog(context, "更新下载进度：已下载 $percent%（$downloaded/$total 字节）")
                        }
                    }
                }
                output.flush()
            }
        }
        if (total > 0L && downloaded != total) {
            throw UpdateDownloadException(
                "连接中断", true,
                "下载提前结束：期望 $total 字节，实际 $downloaded 字节"
            )
        }
    }

    private fun installVerified(context: Context, file: File): Boolean {
        if (Build.VERSION.SDK_INT >= 26 &&
            !context.packageManager.canRequestPackageInstalls()
        ) {
            CoordStore.appendLog(
                context,
                "更新安装被拦：安装权限被拦，本应用未获安装未知应用权限；下一步：在系统设置里允许本应用安装后，再点下载安装更新（已下载包会直接打开）"
            )
            UpdateDownloadState.statusText = "更新：安装权限被拦，看日志"
            val settingsIntent = Intent(
                android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                android.net.Uri.parse("package:" + context.packageName)
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { context.startActivity(settingsIntent) }
            return false
        }
        val uri = androidx.core.content.FileProvider.getUriForFile(
            context,
            context.packageName + ".fileprovider",
            file
        )
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
        CoordStore.appendLog(context, "更新已下载并打开安装：${file.length()} 字节")
        UpdateDownloadState.finishedOk = true
        UpdateDownloadState.statusText = "更新：已打开安装"
        return true
    }

    private fun setStatus(text: String, onProgress: (String) -> Unit) {
        UpdateDownloadState.statusText = text
        onProgress(text)
    }

    fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(1024 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}

/** 更新下载前台服务：下载在后台继续，通知显示进度，进程被杀后部分文件可续传。 */
class UpdateDownloadService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val url = intent?.getStringExtra(EXTRA_URL).orEmpty()
        if (url.isBlank()) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (worker?.isAlive == true) return START_NOT_STICKY
        val info = UpdateInfo(
            statusText = "更新：下载中",
            url = url,
            tag = intent?.getStringExtra(EXTRA_TAG).orEmpty(),
            sizeBytes = intent?.getLongExtra(EXTRA_SIZE, 0L) ?: 0L,
            sha256 = intent?.getStringExtra(EXTRA_SHA256).orEmpty()
        )
        startForegroundWith(buildNotification("更新：下载中 0%", 0))
        worker = Thread {
            try {
                UpdateManager.downloadAndInstall(applicationContext, info) { text ->
                    val percent = UpdateDownloadState.percent
                    val manager = getSystemService(NotificationManager::class.java)
                    manager?.notify(NOTIFICATION_ID, buildNotification(text, percent))
                }
            } finally {
                UpdateDownloadState.running = false
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }.apply { start() }
        return START_NOT_STICKY
    }

    private fun startForegroundWith(notification: Notification) {
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun buildNotification(text: String, percent: Int): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) {
            val channel = NotificationChannel(
                CHANNEL_ID, "软件更新下载", NotificationManager.IMPORTANCE_LOW
            )
            manager?.createNotificationChannel(channel)
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("自动化工作更新")
            .setContentText(text)
            .setProgress(100, if (percent in 0..100) percent else 0, percent < 0)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    companion object {
        const val EXTRA_URL = "update_url"
        const val EXTRA_TAG = "update_tag"
        const val EXTRA_SIZE = "update_size"
        const val EXTRA_SHA256 = "update_sha256"
        private const val CHANNEL_ID = "update_download"
        private const val NOTIFICATION_ID = 5701
        @Volatile private var worker: Thread? = null
    }
}
