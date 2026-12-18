package com.automation.work

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

/** 模型包下载共享状态：前台服务写入，总控界面/自检轮询显示。 */
object ModelDownloadState {
    @Volatile var running: Boolean = false
    @Volatile var percent: Int = -1
    @Volatile var downloadedBytes: Long = 0L
    @Volatile var totalBytes: Long = LocalModelManager.EXPECTED_SIZE
    @Volatile var statusText: String = "模型包：未下载"
    @Volatile var finishedOk: Boolean = false
    @Volatile var failureReason: String = ""
    @Volatile var cancelRequested: Boolean = false

    fun reset() {
        running = false
        percent = -1
        downloadedBytes = 0L
        totalBytes = LocalModelManager.EXPECTED_SIZE
        statusText = "模型包：未下载"
        finishedOk = false
        failureReason = ""
        cancelRequested = false
    }
}

/**
 * 模型包下载前台服务：v5.7.4 起模型下载在这里跑，离开软件、切后台、锁屏也不停，
 * 通知栏常驻进度，可点“取消下载”停下。无限续重试直到成功或取消，退避封顶 60 秒，
 * 每次失败换源；同一 partial 文件断点续传，v5.7.3 已下的部分不用重下。
 */
class ModelDownloadService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) {
            ModelDownloadState.cancelRequested = true
            ModelDownloadState.statusText = "模型包下载已取消"
            return START_NOT_STICKY
        }
        if (worker?.isAlive == true) return START_NOT_STICKY
        ModelDownloadState.reset()
        ModelDownloadState.running = true
        ModelDownloadState.statusText = "模型包下载中 0%"
        startForegroundWith(buildNotification("模型包下载中 0%", 0))
        worker = Thread {
            try {
                val appContext = applicationContext
                val result = ModelPackDownloader.download(
                    context = appContext,
                    target = LocalModelManager.modelFile(appContext),
                    partial = LocalModelManager.partialFile(appContext),
                    expectedSize = LocalModelManager.EXPECTED_SIZE,
                    expectedSha256 = LocalModelManager.EXPECTED_SHA256,
                    onProgress = { percent ->
                        ModelDownloadState.percent = percent
                        val manager = getSystemService(NotificationManager::class.java)
                        manager?.notify(
                            NOTIFICATION_ID,
                            buildNotification(ModelDownloadState.statusText, percent)
                        )
                    },
                    onStatus = { text ->
                        ModelDownloadState.statusText = text
                        val manager = getSystemService(NotificationManager::class.java)
                        manager?.notify(
                            NOTIFICATION_ID,
                            buildNotification(text, ModelDownloadState.percent)
                        )
                    },
                    isCancelled = { ModelDownloadState.cancelRequested }
                )
                when (result) {
                    is ModelPackDownloader.Result.Success -> {
                        LocalModelManager.markPackReady(appContext)
                        ModelDownloadState.finishedOk = true
                        ModelDownloadState.percent = 100
                        ModelDownloadState.downloadedBytes = result.file.length()
                        ModelDownloadState.statusText = "模型包下载完成并校验通过"
                    }
                    is ModelPackDownloader.Result.Failed -> {
                        ModelDownloadState.failureReason = result.reason
                        ModelDownloadState.statusText = "模型：下载失败：${result.reason}"
                    }
                }
            } catch (e: Exception) {
                ModelDownloadState.failureReason = "模型：下载失败：${e.javaClass.simpleName} ${e.message.orEmpty()}"
                ModelDownloadState.statusText = ModelDownloadState.failureReason
                CoordStore.appendLog(applicationContext, ModelDownloadState.failureReason)
            } finally {
                ModelDownloadState.running = false
                val manager = getSystemService(NotificationManager::class.java)
                manager?.notify(
                    NOTIFICATION_ID,
                    buildNotification(ModelDownloadState.statusText, ModelDownloadState.percent)
                )
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }.apply { start() }
        return START_NOT_STICKY
    }

    companion object {
        const val ACTION_CANCEL = "com.automation.work.action.CANCEL_MODEL_DOWNLOAD"
        private const val CHANNEL_ID = "model_pack_download"
        private const val NOTIFICATION_ID = 5702
        private const val INSTALLED_NOTIFICATION_ID = 5703
        @Volatile private var worker: Thread? = null

        /** 启动前台下载；已在下载时不重复启动，返回 true 表示已在跑或已启动。 */
        fun start(context: Context): Boolean {
            if (ModelDownloadState.running) return true
            return try {
                val intent = Intent(context, ModelDownloadService::class.java)
                ContextCompat.startForegroundService(context, intent)
                true
            } catch (e: Exception) {
                CoordStore.appendLog(context, "模型：前台服务启动失败：${e.javaClass.simpleName} ${e.message}；下一步：说 模型自检 改走直接下载")
                false
            }
        }

        /**
         * 模型装进总控成功后发一条独立通知（与下载进度通知不同 ID，不会被
         * stopForeground 清掉）：标题“总控助手模型包”，内容正是“模型安装成功”。
         * 由总控在自检通过后调用；下载通道与更新通道（5701）互不干扰。
         */
        fun notifyInstalled(context: Context) {
            val manager =
                context.getSystemService(NotificationManager::class.java) ?: return
            if (Build.VERSION.SDK_INT >= 26) {
                manager.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL_ID, "模型包下载", NotificationManager.IMPORTANCE_LOW
                    )
                )
            }
            val notification = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle("总控助手模型包")
                .setContentText(LocalModelManager.INSTALL_SUCCESS_TEXT)
                .setOngoing(false)
                .setAutoCancel(true)
                .setOnlyAlertOnce(true)
                .build()
            manager.notify(INSTALLED_NOTIFICATION_ID, notification)
        }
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
                CHANNEL_ID, "模型包下载", NotificationManager.IMPORTANCE_LOW
            )
            manager?.createNotificationChannel(channel)
        }
        val cancelIntent = Intent(this, ModelDownloadService::class.java).apply {
            action = ACTION_CANCEL
        }
        val cancelPending = PendingIntent.getService(
            this, 0, cancelIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("总控助手模型包")
            .setContentText(text)
            .setProgress(100, if (percent in 0..100) percent else 0, percent < 0)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "取消下载", cancelPending)
            .build()
    }
}
