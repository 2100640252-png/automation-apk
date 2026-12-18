package com.automation.work

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * 连续发送队列（v5.8.1）：只执行用户自己添加并确认的链接/内容，
 * 一条验证发送成功才进下一条；失败/验证码/未验证立即停，不跳过。
 * 已验证完成的条目永不重发，恢复只从失败/待发送条目继续。
 */
enum class QueueItemStatus(val label: String) {
    PENDING("待发送"),
    RUNNING("发送中"),
    VERIFIED("已验证发送"),
    FAILED("失败")
}

data class CommentQueueItem(
    val id: Long,
    val platform: String,
    val link: String,
    val content: String,
    val status: QueueItemStatus = QueueItemStatus.PENDING,
    val failureReason: String = "",
    val updatedAtMillis: Long = 0L
)

data class CommentQueueState(
    val items: List<CommentQueueItem> = emptyList(),
    val intervalSeconds: Int = 5
) {
    fun progressText(currentId: Long? = null): String {
        val total = items.size
        val done = items.count { it.status == QueueItemStatus.VERIFIED }
        val currentIndex = items.indexOfFirst { it.id == currentId }
        val currentText = if (currentIndex >= 0) "第${currentIndex + 1}/共${total}条" else "共${total}条"
        return "连续发送队列：$currentText，已验证发送 $done 条，间隔 ${intervalSeconds} 秒"
    }

    /** 下一条可执行：第一个失败（恢复时重试）或待发送；已验证永不重发。 */
    fun nextRunnable(): CommentQueueItem? =
        items.firstOrNull {
            it.status == QueueItemStatus.FAILED || it.status == QueueItemStatus.PENDING
        }

    fun withItem(item: CommentQueueItem): CommentQueueState =
        copy(items = items.map { if (it.id == item.id) item else it })

    fun markRunning(id: Long, now: Long): CommentQueueState =
        withItemStatus(id, QueueItemStatus.RUNNING, "", now)

    fun markVerified(id: Long, now: Long): CommentQueueState =
        withItemStatus(id, QueueItemStatus.VERIFIED, "", now)

    fun markFailed(id: Long, reason: String, now: Long): CommentQueueState =
        withItemStatus(id, QueueItemStatus.FAILED, reason.take(500), now)

    private fun withItemStatus(
        id: Long,
        status: QueueItemStatus,
        reason: String,
        now: Long
    ): CommentQueueState = copy(
        items = items.map {
            if (it.id == id) {
                it.copy(status = status, failureReason = reason, updatedAtMillis = now)
            } else {
                it
            }
        }
    )

    fun move(id: Long, delta: Int): CommentQueueState {
        val index = items.indexOfFirst { it.id == id }
        if (index < 0) return this
        val target = (index + delta).coerceIn(0, items.lastIndex)
        if (target == index) return this
        val mutable = items.toMutableList()
        val item = mutable.removeAt(index)
        mutable.add(target, item)
        return copy(items = mutable)
    }

    fun remove(id: Long): CommentQueueState = copy(items = items.filter { it.id != id })

    fun clearVerified(): CommentQueueState =
        copy(items = items.filter { it.status != QueueItemStatus.VERIFIED })

    /**
     * v5.8.4：空队列/全部发完时不能报“连续发送完成、全部已验证发送”。
     * 返回非空表示不能开始，文案直接说清下一步。
     */
    fun startBlockMessage(): String? = when {
        items.isEmpty() -> "队列是空的，先添加条目再开始"
        nextRunnable() == null -> "已全部发完，可清除已完成或添加新条目"
        else -> null
    }
}

object CommentQueueCodec {
    fun encode(state: CommentQueueState): String {
        val array = JSONArray()
        state.items.forEach { item ->
            array.put(
                JSONObject()
                    .put("id", item.id)
                    .put("platform", item.platform)
                    .put("link", item.link)
                    .put("content", item.content)
                    .put("status", item.status.name)
                    .put("failureReason", item.failureReason)
                    .put("updatedAt", item.updatedAtMillis)
            )
        }
        return JSONObject()
            .put("intervalSeconds", state.intervalSeconds)
            .put("items", array)
            .toString()
    }

    fun decode(raw: String?): CommentQueueState {
        if (raw.isNullOrBlank()) return CommentQueueState()
        return runCatching {
            val root = JSONObject(raw)
            val array = root.optJSONArray("items") ?: JSONArray()
            val items = mutableListOf<CommentQueueItem>()
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                val status = runCatching {
                    QueueItemStatus.valueOf(obj.optString("status", "PENDING"))
                }.getOrDefault(QueueItemStatus.PENDING)
                // 进程被杀时停在“发送中”的条目未验证，恢复为待发送重测，不算已发。
                val safeStatus =
                    if (status == QueueItemStatus.RUNNING) QueueItemStatus.PENDING else status
                items += CommentQueueItem(
                    id = obj.optLong("id", i + 1L),
                    platform = obj.optString("platform", "抖音"),
                    link = obj.optString("link", ""),
                    content = obj.optString("content", ""),
                    status = safeStatus,
                    failureReason = obj.optString("failureReason", ""),
                    updatedAtMillis = obj.optLong("updatedAt", 0L)
                )
            }
            CommentQueueState(
                items = items,
                intervalSeconds = root.optInt("intervalSeconds", 5).coerceIn(1, 3600)
            )
        }.getOrDefault(CommentQueueState())
    }
}

object CommentQueueStore {
    private const val PREFS = "comment_queue_v1"
    private const val KEY = "queue_state"

    fun load(context: Context): CommentQueueState {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY, null)
        return CommentQueueCodec.decode(raw)
    }

    /** 同步 commit 保存并读回确认，杀掉重开不丢队列。 */
    fun save(context: Context, state: CommentQueueState): Boolean {
        val encoded = CommentQueueCodec.encode(state)
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val committed = prefs.edit().putString(KEY, encoded).commit()
        return committed && prefs.getString(KEY, null) == encoded
    }
}
