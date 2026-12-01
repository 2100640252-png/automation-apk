package com.automation.work

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.VibrationEffect
import android.net.Uri
import android.os.Vibrator
import android.provider.Settings
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/** 预定任务：一个任务只属于一个窗口和一个平台，多个任务可同时倒计时。 */
data class ScheduledTask(
    val id: Long,
    val name: String,
    val category: CoordCategory,
    val platform: String,
    val triggerAtMillis: Long,
    val enabled: Boolean = false,
    val status: String = "待预定",
    val text: String = "",
    val link: String = "",
    val attachmentUri: String = "",
    val attachmentName: String = "",
    val attachmentMime: String = "",
    val attachmentSize: Long = -1L,
    val repeatCount: Int = 1,
    val lastResult: String = ""
)

object ScheduleStore {
    private const val PREFS = "schedule_store_v1"
    private const val KEY_TASKS = "tasks"
    const val MAX_DAYS = 7

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun tasks(context: Context): MutableList<ScheduledTask> {
        val raw = prefs(context).getString(KEY_TASKS, "[]") ?: "[]"
        val result = mutableListOf<ScheduledTask>()
        runCatching {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                result.add(
                    ScheduledTask(
                        id = o.optLong("id", i.toLong()),
                        name = o.optString("name", "预定任务${i + 1}"),
                        category = runCatching { CoordCategory.valueOf(o.optString("category", "COMMENT")) }
                            .getOrDefault(CoordCategory.COMMENT),
                        platform = CoordStore.canonicalPlatform(o.optString("platform", "抖音")),
                        triggerAtMillis = o.optLong("triggerAt", System.currentTimeMillis() + 10 * 60_000L),
                        enabled = o.optBoolean("enabled", false),
                        status = o.optString("status", "待预定"),
                        text = o.optString("text", ""),
                        link = o.optString("link", ""),
                        attachmentUri = o.optString("attachmentUri", ""),
                        attachmentName = o.optString("attachmentName", ""),
                        attachmentMime = o.optString("attachmentMime", ""),
                        attachmentSize = o.optLong("attachmentSize", -1L),
                        repeatCount = o.optInt("repeat", 1).coerceIn(1, 20),
                        lastResult = o.optString("lastResult", "")
                    )
                )
            }
        }
        return result.sortedBy { it.triggerAtMillis }.toMutableList()
    }

    private fun saveAll(context: Context, tasks: List<ScheduledTask>) {
        val arr = JSONArray()
        tasks.forEach { t ->
            arr.put(
                JSONObject()
                    .put("id", t.id)
                    .put("name", t.name)
                    .put("category", t.category.name)
                    .put("platform", t.platform)
                    .put("triggerAt", t.triggerAtMillis)
                    .put("enabled", t.enabled)
                    .put("status", t.status)
                    .put("text", t.text)
                    .put("link", t.link)
                    .put("attachmentUri", t.attachmentUri)
                    .put("attachmentName", t.attachmentName)
                    .put("attachmentMime", t.attachmentMime)
                    .put("attachmentSize", t.attachmentSize)
                    .put("repeat", t.repeatCount)
                    .put("lastResult", t.lastResult)
            )
        }
        prefs(context).edit().putString(KEY_TASKS, arr.toString()).apply()
    }

    fun task(context: Context, taskId: Long): ScheduledTask? =
        tasks(context).firstOrNull { it.id == taskId }

    fun createTask(context: Context): ScheduledTask {
        val list = tasks(context)
        val task = ScheduledTask(
            id = CoordStore.newId(),
            name = "预定任务${list.size + 1}",
            category = CoordCategory.COMMENT,
            platform = CoordStore.platform(context, CoordCategory.COMMENT),
            triggerAtMillis = System.currentTimeMillis() + 10 * 60_000L
        )
        list.add(task)
        saveAll(context, list)
        return task
    }

    fun saveTask(context: Context, task: ScheduledTask) {
        val list = tasks(context)
        val index = list.indexOfFirst { it.id == task.id }
        val clean = task.copy(platform = CoordStore.canonicalPlatform(task.platform), repeatCount = task.repeatCount.coerceIn(1, 20))
        if (index >= 0) list[index] = clean else list.add(clean)
        saveAll(context, list)
    }

    fun deleteTask(context: Context, taskId: Long) {
        ScheduleManager.cancel(context, taskId)
        saveAll(context, tasks(context).filter { it.id != taskId })
        CoordStore.deleteScheduleSteps(context, taskId)
    }

    fun updateStatus(context: Context, taskId: Long, status: String, result: String, enabled: Boolean? = null) {
        val current = task(context, taskId) ?: return
        saveTask(
            context,
            current.copy(
                status = status,
                lastResult = result,
                enabled = enabled ?: current.enabled
            )
        )
    }

    fun isFutureWithinSevenDays(triggerAtMillis: Long, nowMillis: Long = System.currentTimeMillis()): Boolean {
        if (triggerAtMillis <= nowMillis) return false
        val max = Calendar.getInstance().apply {
            timeInMillis = nowMillis
            add(Calendar.DAY_OF_YEAR, MAX_DAYS)
        }.timeInMillis
        return triggerAtMillis <= max
    }

    fun formatTime(triggerAtMillis: Long): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA).format(Date(triggerAtMillis))

    fun countdownText(triggerAtMillis: Long, nowMillis: Long = System.currentTimeMillis()): String {
        val diff = triggerAtMillis - nowMillis
        if (diff <= 0) return "已到点"
        val totalSeconds = diff / 1000
        val days = totalSeconds / 86400
        val hours = (totalSeconds % 86400) / 3600
        val minutes = (totalSeconds % 3600) / 60
        val seconds = totalSeconds % 60
        return if (days > 0) {
            "倒计时 ${days}天 ${hours}时 ${minutes}分 ${seconds}秒"
        } else {
            "倒计时 ${hours}时 ${minutes}分 ${seconds}秒"
        }
    }
}

object ScheduleManager {
    private const val ACTION = "com.automation.work.SCHEDULE_TASK"

    private fun pendingIntent(context: Context, taskId: Long): PendingIntent {
        val intent = Intent(context, ScheduleReceiver::class.java).apply {
            action = ACTION
            putExtra("task_id", taskId)
        }
        val requestCode = (taskId and 0x7fffffffL).toInt()
        return PendingIntent.getBroadcast(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    fun exactAlarmAllowed(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < 31) return true
        val alarm = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        return alarm.canScheduleExactAlarms()
    }

    fun exactAlarmStatusText(context: Context): String =
        "系统闹钟：已接入，预定任务精确到秒触发；无障碍服务会每秒兜底检查到点任务"

    private fun showPendingIntent(context: Context, taskId: Long): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            putExtra("schedule_task_id", taskId)
        }
        val requestCode = ((taskId and 0x7fffffffL).toInt() xor 0x5a5a)
        return PendingIntent.getActivity(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    fun openExactAlarmSettings(context: Context) {
        val intent = if (Build.VERSION.SDK_INT >= 31) {
            Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM).apply {
                data = Uri.parse("package:${context.packageName}")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        } else {
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:${context.packageName}")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
        runCatching { context.startActivity(intent) }.onFailure {
            CoordStore.appendLog(context, "打开精确闹钟授权页失败：${it.javaClass.simpleName} ${it.message}")
            runCatching {
                context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = Uri.parse("package:${context.packageName}")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                })
            }
        }
    }

    fun schedule(context: Context, task: ScheduledTask): Boolean {
        cancel(context, task.id)
        if (!task.enabled) return true
        if (task.triggerAtMillis <= System.currentTimeMillis()) {
            ScheduleStore.updateStatus(context, task.id, "到点待执行", "预定时间 ${ScheduleStore.formatTime(task.triggerAtMillis)} 已到，等待无障碍服务兜底执行")
            CoordStore.appendLog(context, "预定任务已到点：${task.name} ${ScheduleStore.formatTime(task.triggerAtMillis)}，等待服务兜底执行")
            return true
        }
        if (!ScheduleStore.isFutureWithinSevenDays(task.triggerAtMillis)) {
            ScheduleStore.updateStatus(context, task.id, "时间无效", "预定时间必须在未来 7 天内", enabled = false)
            CoordStore.appendLog(context, "预定任务时间无效：${task.name} ${ScheduleStore.formatTime(task.triggerAtMillis)}")
            return false
        }
        val alarm = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val pending = pendingIntent(context, task.id)
        return runCatching {
            val systemAlarm = runCatching {
                alarm.setAlarmClock(
                    AlarmManager.AlarmClockInfo(task.triggerAtMillis, showPendingIntent(context, task.id)),
                    pending
                )
                true
            }.getOrElse {
                CoordStore.appendLog(context, "系统闹钟接入失败，改用精确/普通闹钟兜底：${it.javaClass.simpleName} ${it.message}")
                false
            }
            if (!systemAlarm) {
                val exactAllowed = exactAlarmAllowed(context)
                if (exactAllowed) {
                    alarm.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, task.triggerAtMillis, pending)
                } else {
                    alarm.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, task.triggerAtMillis, pending)
                    CoordStore.appendLog(context, "预定任务提醒：系统闹钟接入失败且未获精确闹钟权限，已用普通闹钟兜底，可能延迟")
                }
            }
            ScheduleStore.updateStatus(
                context,
                task.id,
                if (systemAlarm) "倒计时中（系统闹钟，精确到秒）" else "倒计时中（闹钟兜底）",
                "预定时间 ${ScheduleStore.formatTime(task.triggerAtMillis)}"
            )
            CoordStore.appendLog(context, "预定任务已开始：${task.name} ${CoordStore.scopeLabel(task.category, task.platform)} ${ScheduleStore.formatTime(task.triggerAtMillis)}，系统闹钟=${systemAlarm}")
            true
        }.getOrElse {
            ScheduleStore.updateStatus(context, task.id, "排程失败", "${it.javaClass.simpleName}: ${it.message}", enabled = false)
            CoordStore.appendLog(context, "预定任务排程失败：${task.name} ${it.javaClass.simpleName}: ${it.message}")
            false
        }
    }

    fun cancel(context: Context, taskId: Long) {
        val alarm = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        alarm.cancel(pendingIntent(context, taskId))
    }

    fun scheduleAll(context: Context) {
        ScheduleStore.tasks(context).filter { it.enabled }.forEach { schedule(context, it) }
    }

    fun vibrateWarning(context: Context, reason: String) {
        CoordStore.appendLog(context, "预定任务预警：$reason")
        runCatching {
            val vibrator = context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            if (Build.VERSION.SDK_INT >= 26) {
                vibrator.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 250, 120, 250, 120, 400), -1))
            } else {
                @Suppress("DEPRECATION")
                vibrator.vibrate(longArrayOf(0, 250, 120, 250, 120, 400), -1)
            }
        }
    }
}

class ScheduleReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val taskId = intent?.getLongExtra("task_id", -1L) ?: -1L
        val task = ScheduleStore.task(context, taskId) ?: return
        if (!task.enabled) return
        if (task.status.startsWith("到点执行中") || task.status.startsWith("已执行") || task.status.startsWith("执行失败")) return
        CoordStore.appendLog(context, "系统闹钟已触发：${task.name} ${ScheduleStore.formatTime(task.triggerAtMillis)}")
        val service = AutomationService.instance
        if (service == null) {
            val reason = "系统闹钟已触发，但无障碍未连接，无法控制手机，预定任务未执行"
            ScheduleStore.updateStatus(context, task.id, "预警未执行", reason, enabled = false)
            ScheduleManager.vibrateWarning(context, "${task.name}：$reason")
            runCatching {
                context.startActivity(Intent(context, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    putExtra("schedule_task_id", task.id)
                })
            }.onFailure {
                CoordStore.appendLog(context, "系统闹钟触发后打开软件失败：${it.javaClass.simpleName} ${it.message}")
            }
            return
        }
        ScheduleStore.updateStatus(context, task.id, "到点执行中", "预定时间 ${ScheduleStore.formatTime(task.triggerAtMillis)}")
        service.executeScheduledTask(task)
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        ScheduleManager.scheduleAll(context)
    }
}
