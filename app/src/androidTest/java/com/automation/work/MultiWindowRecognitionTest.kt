package com.automation.work

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MultiWindowRecognitionTest {

    @Test
    fun imeActive_targetAppWindowStillSelected() {
        val windows = listOf(
            WindowDescriptor(
                index = 0,
                packageName = "com.ss.android.ugc.aweme",
                type = WindowDescriptor.TYPE_APPLICATION,
                layer = 1,
                isFocused = true,
                left = 0, top = 0, right = 1080, bottom = 2400
            ),
            WindowDescriptor(
                index = 1,
                packageName = "com.example.keyboard",
                type = WindowDescriptor.TYPE_INPUT_METHOD,
                layer = 10,
                isActive = true,
                isFocused = true,
                left = 0, top = 1500, right = 1080, bottom = 2400
            )
        )
        val selection = MultiWindowRecognition.select(
            windows = windows,
            activePackage = "com.example.keyboard",
            expectedPackage = "com.ss.android.ugc.aweme",
            ownPackage = "com.automation.work"
        )
        assertTrue(selection.targetFound)
        assertTrue(selection.keyboardPresent)
        assertEquals(0, selection.selectedIndex)
        assertEquals("com.ss.android.ugc.aweme", selection.selectedPackage)
        assertTrue(selection.summary().contains("键盘窗口=已打开"))
    }

    @Test
    fun sendVerification_textStillInInputIsNotSent() {
        assertFalse(
            MultiWindowRecognition.isCommentSent(
                content = "测试内容",
                outsideTexts = listOf("评论区"),
                inputTexts = listOf("测试内容")
            )
        )
        assertTrue(
            MultiWindowRecognition.isCommentSent(
                content = "测试内容",
                outsideTexts = listOf("测试内容"),
                inputTexts = emptyList()
            )
        )
    }

    @Test
    fun composerDiagnostic_includesWindowsBoundsScoresAndSanitizesPassword() {
        val selection = MultiWindowRecognition.select(
            windows = listOf(
                WindowDescriptor(
                    0, "com.ss.android.ugc.aweme",
                    WindowDescriptor.TYPE_APPLICATION, 1,
                    left = 0, top = 0, right = 1080, bottom = 2400
                ),
                WindowDescriptor(
                    1, "com.example.keyboard",
                    WindowDescriptor.TYPE_INPUT_METHOD, 10,
                    isActive = true,
                    left = 0, top = 1500, right = 1080, bottom = 2400
                )
            ),
            activePackage = "com.example.keyboard",
            expectedPackage = "com.ss.android.ugc.aweme",
            ownPackage = "com.automation.work"
        )
        val nodes = listOf(
            EmbeddedNodeSnapshot(
                text = "测试内容",
                isEditable = true,
                isFocused = true,
                left = 40, top = 1450, right = 800, bottom = 1560,
                packageName = "com.ss.android.ugc.aweme"
            ),
            EmbeddedNodeSnapshot(
                text = "secret",
                isEditable = true,
                isPassword = true,
                left = 40, top = 1300, right = 800, bottom = 1400,
                packageName = "com.ss.android.ugc.aweme"
            ),
            EmbeddedNodeSnapshot(
                isClickable = true,
                left = 920, top = 1460, right = 1030, bottom = 1550,
                packageName = "com.ss.android.ugc.aweme"
            )
        )
        val recognition = SemanticControlMatcher.recognize(
            nodes, 1080, 2400, "com.ss.android.ugc.aweme"
        )
        val diagnostic = MultiWindowRecognition.composerDiagnostic(
            selection, nodes, recognition, 1080, 2400, "发送"
        )
        assertTrue(diagnostic.contains("键盘窗口"))
        assertTrue(diagnostic.contains("bounds="))
        assertTrue(diagnostic.contains("分数="))
        assertTrue(diagnostic.contains("输入候选="))
        assertFalse(diagnostic.contains("secret"))
    }
}
