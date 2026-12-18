package com.automation.work

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CommentQueueTest {

    private fun state() = CommentQueueState(
        items = listOf(
            CommentQueueItem(1L, "抖音", "https://example.invalid/1", "测试一"),
            CommentQueueItem(2L, "快手", "", "测试二"),
            CommentQueueItem(3L, "抖音", "https://example.invalid/3", "测试三")
        ),
        intervalSeconds = 7
    )

    @Test
    fun advanceOnlyOnVerified_stopOnFailure() {
        var queue = state()
        assertEquals(1L, queue.nextRunnable()!!.id)
        queue = queue.markRunning(1L, 100L)
        // 发送中未验证时不能进下一条：nextRunnable 只看待发送/失败，
        // 服务层以 queueCurrentId 锁定当前条，验证前不调用下一条。
        queue = queue.markVerified(1L, 200L)
        assertEquals(2L, queue.nextRunnable()!!.id)
        queue = queue.markRunning(2L, 300L).markFailed(2L, "输入框未识别", 400L)
        // 失败后恢复从失败条目继续，不跳到第 3 条，也不重发第 1 条。
        assertEquals(2L, queue.nextRunnable()!!.id)
        assertEquals(QueueItemStatus.VERIFIED, queue.items[0].status)
        assertTrue(queue.progressText(2L).contains("第2/共3条"))
    }

    @Test
    fun resumeNeverResendsCompleted() {
        var queue = state()
            .markVerified(1L, 100L)
            .markVerified(2L, 200L)
            .markFailed(3L, "发送未验证", 300L)
        assertEquals(3L, queue.nextRunnable()!!.id)
        queue = queue.markVerified(3L, 400L)
        assertNull(queue.nextRunnable())
        assertTrue(queue.progressText().contains("已验证发送 3 条"))
    }

    @Test
    fun persistenceRoundTrip_runningBecomesPending() {
        val original = state().markVerified(1L, 100L).markRunning(2L, 200L)
        val decoded = CommentQueueCodec.decode(CommentQueueCodec.encode(original))
        assertEquals(7, decoded.intervalSeconds)
        assertEquals(3, decoded.items.size)
        assertEquals(QueueItemStatus.VERIFIED, decoded.items[0].status)
        // 进程被杀时“发送中”未验证，恢复为待发送，不算已发。
        assertEquals(QueueItemStatus.PENDING, decoded.items[1].status)
        assertEquals("测试二", decoded.items[1].content)
        assertEquals(2L, decoded.nextRunnable()!!.id)
    }

    @Test
    fun reorderDeleteClearVerified() {
        var queue = state().markVerified(1L, 100L)
        queue = queue.move(3L, -1)
        assertEquals(listOf(1L, 3L, 2L), queue.items.map { it.id })
        queue = queue.remove(2L)
        assertEquals(listOf(1L, 3L), queue.items.map { it.id })
        queue = queue.clearVerified()
        assertEquals(listOf(3L), queue.items.map { it.id })
    }
}
