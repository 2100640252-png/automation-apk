package com.automation.work

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LocalIntentEngineTest {

    @Test
    fun openBaidu_parses() {
        val parsed = LocalIntentEngine.parse("打开百度")
        assertEquals(AssistantIntentType.OPEN_APP, parsed.type)
        assertEquals("com.baidu.searchbox", parsed.packageName)
        assertTrue(parsed.executable)
    }

    @Test
    fun openQQ_parses() {
        val parsed = LocalIntentEngine.parse("打开QQ")
        assertEquals(AssistantIntentType.OPEN_APP, parsed.type)
        assertEquals("com.tencent.mobileqq", parsed.packageName)
    }

    @Test
    fun openWeChat_parses() {
        val parsed = LocalIntentEngine.parse("打开微信")
        assertEquals(AssistantIntentType.OPEN_APP, parsed.type)
        assertEquals("com.tencent.mm", parsed.packageName)
    }

    @Test
    fun openInstalledApp_fuzzyMatch() {
        val candidates = listOf(
            AppCandidate("高德地图", "com.autonavi.minimap"),
            AppCandidate("百度地图", "com.baidu.BaiduMap")
        )
        val parsed = LocalIntentEngine.parse("打开高德地图", candidates)
        assertEquals(AssistantIntentType.OPEN_APP, parsed.type)
        assertEquals("com.autonavi.minimap", parsed.packageName)
        assertTrue(parsed.executable)
    }

    @Test
    fun openUnknownApp_reportsNotFound() {
        val parsed = LocalIntentEngine.parse("打开不存在的软件xyz", emptyList())
        assertEquals(AssistantIntentType.OPEN_APP, parsed.type)
        assertTrue(parsed.failureReason.contains("未找到"))
        assertTrue(!parsed.executable)
    }

    @Test
    fun searchVariants_parse() {
        assertEquals("天气", LocalIntentEngine.parse("搜索天气").query)
        assertEquals("天气", LocalIntentEngine.parse("在百度搜索天气").query)
        val opened = LocalIntentEngine.parse("打开百度搜索天气")
        assertEquals(AssistantIntentType.BAIDU_SEARCH, opened.type)
        assertEquals("天气", opened.query)
        assertEquals("com.baidu.searchbox", opened.packageName)
    }

    @Test
    fun searchWithoutQuery_reportsMissing() {
        val parsed = LocalIntentEngine.parse("打开百度搜索")
        assertEquals(AssistantIntentType.BAIDU_SEARCH, parsed.type)
        assertTrue(parsed.failureReason.contains("缺少搜索内容"))
    }

    @Test
    fun messageWithoutPlatform_parsesRecipientAndMessage() {
        val parsed = LocalIntentEngine.parse("给张三发消息你好")
        assertEquals(AssistantIntentType.MESSAGE, parsed.type)
        assertEquals("张三", parsed.recipient)
        assertEquals("你好", parsed.message)
        assertNull(parsed.platformLabel)
        assertTrue(parsed.failureReason.contains("缺少平台"))
    }

    @Test
    fun weChatMessage_parses() {
        val parsed = LocalIntentEngine.parse("微信给张三说你好")
        assertEquals(AssistantIntentType.MESSAGE, parsed.type)
        assertEquals("微信/视频号", parsed.platformLabel)
        assertEquals("com.tencent.mm", parsed.packageName)
        assertEquals("张三", parsed.recipient)
        assertEquals("你好", parsed.message)
        assertTrue(parsed.executable)
    }

    @Test
    fun qqMessage_parsesNumberRecipient() {
        val parsed = LocalIntentEngine.parse("QQ给12345发你好")
        assertEquals(AssistantIntentType.MESSAGE, parsed.type)
        assertEquals("QQ", parsed.platformLabel)
        assertEquals("com.tencent.mobileqq", parsed.packageName)
        assertEquals("12345", parsed.recipient)
        assertEquals("你好", parsed.message)
    }

    @Test
    fun listApps_parses() {
        assertEquals(AssistantIntentType.LIST_APPS, LocalIntentEngine.parse("查看已安装软件").type)
        assertEquals(AssistantIntentType.LIST_APPS, LocalIntentEngine.parse("我手机有什么软件").type)
    }

    @Test
    fun unknown_reportsReason() {
        val parsed = LocalIntentEngine.parse("随便说点什么")
        assertEquals(AssistantIntentType.UNKNOWN, parsed.type)
        assertTrue(parsed.failureReason.contains("未识别"))
    }

    @Test
    fun baiduRegistry_searchSupported() {
        assertEquals("com.baidu.searchbox", PlatformRegistry.packageFor("百度"))
        assertTrue(PlatformRegistry.isSearchSupported("百度"))
        assertEquals("百度", PlatformRegistry.labelForPackage("com.baidu.searchbox"))
    }

    @Test
    fun complexMessageForms_parse() {
        val english = LocalIntentEngine.parse("微信给John Smith说Hello")
        assertEquals(AssistantIntentType.MESSAGE, english.type)
        assertEquals("微信/视频号", english.platformLabel)
        assertEquals("John Smith", english.recipient)
        assertEquals("Hello", english.message)
        assertTrue(english.executable)

        val opened = LocalIntentEngine.parse("打开微信给John发消息明天见")
        assertEquals(AssistantIntentType.MESSAGE, opened.type)
        assertEquals("John", opened.recipient)
        assertEquals("明天见", opened.message)

        val polite = LocalIntentEngine.parse("帮我用微信给Alice_01发送：开会了")
        assertEquals(AssistantIntentType.MESSAGE, polite.type)
        assertEquals("Alice_01", polite.recipient)
        assertEquals("开会了", polite.message)

        val found = LocalIntentEngine.parse("在微信里找到Bob给他发消息你好")
        assertEquals(AssistantIntentType.MESSAGE, found.type)
        assertEquals("Bob", found.recipient)
        assertEquals("你好", found.message)

        val qqEnglish = LocalIntentEngine.parse("QQ给John123发消息Hi there")
        assertEquals(AssistantIntentType.MESSAGE, qqEnglish.type)
        assertEquals("QQ", qqEnglish.platformLabel)
        assertEquals("John123", qqEnglish.recipient)
        assertEquals("Hi there", qqEnglish.message)
    }

    @Test
    fun chainedSearch_parses() {
        val parsed = LocalIntentEngine.parse("打开百度，然后搜索天气")
        assertEquals(AssistantIntentType.BAIDU_SEARCH, parsed.type)
        assertEquals("天气", parsed.query)
    }

    @Test
    fun commentForms_parse() {
        val send = LocalIntentEngine.parse("打开抖音发送你好")
        assertEquals(AssistantIntentType.COMMENT, send.type)
        assertEquals("抖音", send.platformLabel)
        assertEquals("com.ss.android.ugc.aweme", send.packageName)
        assertEquals("你好", send.message)
        assertTrue(send.executable)

        val comment = LocalIntentEngine.parse("打开抖音发评论明天见")
        assertEquals(AssistantIntentType.COMMENT, comment.type)
        assertEquals("明天见", comment.message)

        val video = LocalIntentEngine.parse("给抖音视频发评论你好")
        assertEquals(AssistantIntentType.COMMENT, video.type)
        assertEquals("抖音", video.platformLabel)
        assertEquals("你好", video.message)

        val direct = LocalIntentEngine.parse("抖音评论Hello world")
        assertEquals(AssistantIntentType.COMMENT, direct.type)
        assertEquals("Hello world", direct.message)

        val kuaishou = LocalIntentEngine.parse("打开快手发评论你好")
        assertEquals(AssistantIntentType.COMMENT, kuaishou.type)
        assertEquals("快手", kuaishou.platformLabel)

        val linked = LocalIntentEngine.parse("打开抖音发送你好 https://v.douyin.com/abc/")
        assertEquals(AssistantIntentType.COMMENT, linked.type)
        assertEquals("你好", linked.message)
        assertEquals("https://v.douyin.com/abc/", linked.link)
    }

    @Test
    fun platformSearch_neverFallsToBaidu() {
        val tg = LocalIntentEngine.parse("打开tg，在tg里搜索soso")
        assertEquals(AssistantIntentType.PLATFORM_SEARCH, tg.type)
        assertEquals("Telegram", tg.platformLabel)
        assertEquals("org.telegram.messenger", tg.packageName)
        assertEquals("soso", tg.query)

        val kuaishou = LocalIntentEngine.parse("打开快手，用快手搜索仙逆")
        assertEquals(AssistantIntentType.PLATFORM_SEARCH, kuaishou.type)
        assertEquals("快手", kuaishou.platformLabel)
        assertEquals("仙逆", kuaishou.query)

        val tgContact = LocalIntentEngine.parse("打开tg，搜索联系人soso")
        assertEquals(AssistantIntentType.PLATFORM_SEARCH, tgContact.type)
        assertEquals("soso", tgContact.query)

        val wechatContact = LocalIntentEngine.parse("打开微信，搜索联系人A")
        assertEquals(AssistantIntentType.PLATFORM_SEARCH, wechatContact.type)
        assertEquals("微信/视频号", wechatContact.platformLabel)
        assertEquals("A", wechatContact.query)

        val douyin = LocalIntentEngine.parse("打开抖音搜索仙逆")
        assertEquals(AssistantIntentType.PLATFORM_SEARCH, douyin.type)
        assertEquals("抖音", douyin.platformLabel)
        assertEquals("仙逆", douyin.query)

        assertEquals(
            AssistantIntentType.RECOGNIZE_BUTTONS,
            LocalIntentEngine.parse("识别按钮").type
        )

        // 没说平台 / 明说百度，仍走百度。
        assertEquals(AssistantIntentType.BAIDU_SEARCH, LocalIntentEngine.parse("搜索天气").type)
        assertEquals(AssistantIntentType.BAIDU_SEARCH, LocalIntentEngine.parse("打开百度搜索天气").type)
    }

    @Test
    fun modelAnswerSanityFilter() {
        assertEquals("北京是中国的首都。", TotalControlBrain.sanitizeModelAnswer("北京是中国的首都。"))
        assertNull(TotalControlBrain.sanitizeModelAnswer("   "))
        assertNull(TotalControlBrain.sanitizeModelAnswer("好好好\n好好好\n好好好"))
        assertTrue(TotalControlBrain.isQuestionLike("中国的首都是哪里？"))
        assertTrue(!TotalControlBrain.isQuestionLike("打开抖音"))
    }

    @Test
    fun selfTest_allPass() {
        val lines = LocalIntentEngine.selfTest()
        assertTrue(lines.isNotEmpty())
        assertTrue(lines.all { it.startsWith("通过") })
    }
}
