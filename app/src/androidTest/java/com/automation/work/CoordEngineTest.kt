package com.automation.work

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import android.content.Context

@RunWith(AndroidJUnit4::class)
class CoordEngineTest {

    @Test
    fun coordStore_roundTrip_categoriesIsolated() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        CoordStore.saveSteps(context, CoordCategory.COMMENT, emptyList())
        CoordStore.saveSteps(context, CoordCategory.PUBLISH, emptyList())
        val step = CoordStep(
            id = 1L, name = "点1", action = StepAction.TAP,
            xFrac = 0.95f, yFrac = 0.62f
        )
        CoordStore.addStep(context, CoordCategory.COMMENT, step)
        val commentSteps = CoordStore.loadSteps(context, CoordCategory.COMMENT)
        assertEquals(1, commentSteps.size)
        assertEquals(0.95f, commentSteps[0].xFrac, 0.001f)
        assertTrue(CoordStore.loadSteps(context, CoordCategory.PUBLISH).isEmpty())
    }

    @Test
    fun sequentialLinks_roundTrip() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        CoordStore.setLinks(context, CoordCategory.COMMENT, listOf("https://v.douyin.com/a/", "https://v.douyin.com/b/"))
        assertEquals(2, CoordStore.links(context, CoordCategory.COMMENT).size)
    }

    @Test
    fun gestureClassifier_tapSwipeLongPress() {
        val tap = GestureClassifier.classify(listOf(100f to 100f, 102f to 101f), 80L, 2f)
        assertEquals(StepAction.TAP, tap)
        val swipe = GestureClassifier.classify(listOf(100f to 500f, 100f to 300f, 100f to 100f), 300L, 2f)
        assertEquals(StepAction.SWIPE, swipe)
        val longPress = GestureClassifier.classify(listOf(100f to 100f, 101f to 100f), 700L, 2f)
        assertEquals(StepAction.LONG_PRESS, longPress)
    }

    @Test
    fun swipePath_roundTrip() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        CoordStore.saveSteps(context, CoordCategory.SEARCH, emptyList())
        val step = CoordStep(
            id = 7L, name = "点1", action = StepAction.SWIPE,
            xFrac = 0.5f, yFrac = 0.8f, x2Frac = 0.5f, y2Frac = 0.2f,
            durationMs = 300L,
            path = listOf(0.5f to 0.8f, 0.5f to 0.5f, 0.5f to 0.2f)
        )
        CoordStore.addStep(context, CoordCategory.SEARCH, step)
        val loaded = CoordStore.loadSteps(context, CoordCategory.SEARCH)
        assertEquals(3, loaded[0].path.size)
    }

    @Test
    fun scriptFolders_createRenameRepeatCopyPaste() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val folder = CoordStore.createFolder(context, CoordCategory.COMMENT, "测试夹")
        CoordStore.renameFolder(context, CoordCategory.COMMENT, folder.id, "改名夹")
        CoordStore.setFolderRepeat(context, CoordCategory.COMMENT, folder.id, 3)
        val renamed = CoordStore.folders(context, CoordCategory.COMMENT).first { it.id == folder.id }
        assertEquals("改名夹", renamed.name)
        assertEquals(3, renamed.repeatCount)
        val step = CoordStep(id = 9L, name = "点1", action = StepAction.TAP, xFrac = 0.5f, yFrac = 0.5f)
        CoordStore.copyStepToClipboard(context, step)
        assertTrue(CoordStore.pasteStepFromClipboard(context, folder.id))
        assertEquals(1, CoordStore.loadFolderSteps(context, folder.id).size)
    }

    @Test
    fun platformScopes_isolatedWithinCategory() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        CoordStore.setPlatform(context, CoordCategory.COMMENT, "抖音")
        CoordStore.saveSteps(context, CoordCategory.COMMENT, emptyList(), "抖音")
        CoordStore.saveSteps(context, CoordCategory.COMMENT, emptyList(), "快手")
        val step = CoordStep(
            id = 11L, name = "点1", action = StepAction.TAP,
            xFrac = 0.91f, yFrac = 0.62f
        )
        CoordStore.addStep(context, CoordCategory.COMMENT, step, "抖音")
        assertEquals(1, CoordStore.loadSteps(context, CoordCategory.COMMENT, "抖音").size)
        assertTrue(CoordStore.loadSteps(context, CoordCategory.COMMENT, "快手").isEmpty())
        val douyinFolder = CoordStore.createFolder(context, CoordCategory.COMMENT, "抖音夹", "抖音")
        val kuaishouFolder = CoordStore.createFolder(context, CoordCategory.COMMENT, "快手夹", "快手")
        assertTrue(CoordStore.folders(context, CoordCategory.COMMENT, "抖音").any { it.id == douyinFolder.id })
        assertTrue(CoordStore.folders(context, CoordCategory.COMMENT, "快手").any { it.id == kuaishouFolder.id })
        assertTrue(CoordStore.folders(context, CoordCategory.COMMENT, "快手").none { it.id == douyinFolder.id })
        CoordStore.setPlatform(context, CoordCategory.COMMENT, "抖音")
    }

    @Test
    fun platformRegistry_thirdPartyLaunchPlatforms() {
        assertEquals("com.tencent.mm", PlatformRegistry.packageFor("微信"))
        assertEquals("com.tencent.mobileqq", PlatformRegistry.packageFor("QQ"))
        assertEquals("com.whatsapp", PlatformRegistry.packageFor("WhatsApp"))
        assertEquals("org.telegram.messenger", PlatformRegistry.packageFor("Telegram"))
        assertEquals("WhatsApp", PlatformRegistry.labelForPackage("com.whatsapp"))
        assertTrue(PlatformRegistry.isSupported("微信/视频号"))
    }

    @Test
    fun scheduleSteps_copyAndIsolation() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val task = ScheduleStore.createTask(context)
        CoordStore.saveScheduleSteps(context, task.id, emptyList())
        CoordStore.addScheduleStep(context, task.id, CoordStep(id = 21L, name = "点1", action = StepAction.TAP, xFrac = 0.5f, yFrac = 0.5f))
        assertEquals(1, CoordStore.loadScheduleSteps(context, task.id).size)
        val folder = CoordStore.createFolder(context, CoordCategory.COMMENT, "预定复制夹", "抖音")
        CoordStore.saveFolderSteps(context, folder.id, listOf(CoordStep(id = 22L, name = "点1", action = StepAction.INPUT)))
        assertEquals(1, CoordStore.copyFolderStepsToSchedule(context, task.id, folder.id))
        assertEquals(StepAction.INPUT, CoordStore.loadScheduleSteps(context, task.id)[0].action)
        ScheduleStore.deleteTask(context, task.id)
    }

    @Test
    fun scheduleTime_withinSevenDays() {
        val now = System.currentTimeMillis()
        assertTrue(ScheduleStore.isFutureWithinSevenDays(now + 60_000L, now))
        assertTrue(!ScheduleStore.isFutureWithinSevenDays(now - 60_000L, now))
        assertTrue(!ScheduleStore.isFutureWithinSevenDays(now + 8L * 86400000L, now))
    }

    @Test
    fun exactAlarmStatusText_isExplicit() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        assertTrue(ScheduleManager.exactAlarmStatusText(context).contains("系统闹钟"))
        assertTrue(ScheduleStore.formatTime(0L).matches(Regex("\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}")))
    }

    @Test
    fun platformRegistry_routesDouyin() {
        assertEquals("com.ss.android.ugc.aweme", PlatformRegistry.packageFor("抖音"))
        assertEquals("com.smile.gifmaker", PlatformRegistry.packageFor("快手"))
    }
}
