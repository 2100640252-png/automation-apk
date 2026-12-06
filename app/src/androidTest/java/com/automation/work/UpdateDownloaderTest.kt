package com.automation.work

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import java.net.SocketTimeoutException

@RunWith(AndroidJUnit4::class)
class UpdateDownloaderTest {

    @Test
    fun rangeHeader_onlyWhenPartialExists() {
        assertNull(UpdateDownloadLogic.rangeHeader(0L))
        assertEquals("bytes=12345-", UpdateDownloadLogic.rangeHeader(12345L))
    }

    @Test
    fun append_onlyOn206WithPartial() {
        assertTrue(UpdateDownloadLogic.shouldAppend(206, 100L))
        assertFalse(UpdateDownloadLogic.shouldAppend(200, 100L))
        assertFalse(UpdateDownloadLogic.shouldAppend(206, 0L))
        assertTrue(UpdateDownloadLogic.isRangeUnsatisfiable(416))
    }

    @Test
    fun classify_timeoutAndStorage() {
        assertEquals("网络超时", UpdateDownloadLogic.classifyError(SocketTimeoutException("timeout")))
        assertEquals("存储不足", UpdateDownloadLogic.classifyError(IOException("No space left on device")))
        assertEquals("连接中断", UpdateDownloadLogic.classifyError(IOException("reset")))
    }

    @Test
    fun classifyHttp_retryableServerNotClient() {
        assertTrue(UpdateDownloadLogic.classifyHttp(503).second)
        assertTrue(UpdateDownloadLogic.classifyHttp(408).second)
        assertFalse(UpdateDownloadLogic.classifyHttp(404).second)
    }

    @Test
    fun backoff_increases() {
        assertTrue(UpdateDownloadLogic.backoffMs(2) > UpdateDownloadLogic.backoffMs(1))
        assertTrue(UpdateDownloadLogic.backoffMs(4) > UpdateDownloadLogic.backoffMs(3))
    }

    @Test
    fun progressPercent_bounds() {
        assertEquals(50, UpdateDownloadLogic.progressPercent(50L, 100L))
        assertEquals(100, UpdateDownloadLogic.progressPercent(150L, 100L))
        assertEquals(-1, UpdateDownloadLogic.progressPercent(10L, 0L))
    }

    @Test
    fun verify_acceptsMatchingDigestAndRejectsMismatch() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val file = File(context.cacheDir, "update-verify-test.bin")
        file.writeBytes("automation-update-test".toByteArray())
        val digest = UpdateManager.sha256(file)
        assertNull(UpdateDownloadLogic.verify(file, file.length(), digest))
        val mismatch = UpdateDownloadLogic.verify(file, file.length(), "0".repeat(64))
        assertTrue(mismatch!!.contains("校验不一致"))
        val sizeMismatch = UpdateDownloadLogic.verify(file, file.length() + 1, digest)
        assertTrue(sizeMismatch!!.contains("期望大小"))
        file.delete()
    }
}
