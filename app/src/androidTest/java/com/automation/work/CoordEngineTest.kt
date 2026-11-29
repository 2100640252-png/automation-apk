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
    fun platformRegistry_routesDouyin() {
        assertEquals("com.ss.android.ugc.aweme", PlatformRegistry.packageFor("抖音"))
        assertEquals("com.smile.gifmaker", PlatformRegistry.packageFor("快手"))
    }
}
