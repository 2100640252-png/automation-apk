package com.automation.work

import android.content.Intent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FeedbackAndSearchTest {

    @Test
    fun feedbackPackagePrioritizesDiagnosticsOverLogs() {
        val pkg = FeedbackChannelLogic.boundedPackage(
            header = "反馈包：发给Muse\n自动化版本：5.8.2",
            queueStatus = "连续发送队列：共2条，已验证发送 1 条",
            lastFailure = "手势取消",
            diagnostic = "输入发送诊断：目标窗口顶部候选=[desc=搜索]",
            checks = "- 自动化无障碍：正常",
            logs = (1..200).map { "日志$it " + "x".repeat(300) },
            maxChars = 4000
        )
        assertTrue(pkg.length <= 4000)
        assertTrue(pkg.contains("连续发送队列状态"))
        assertTrue(pkg.contains("最近失败：手势取消"))
        assertTrue(pkg.contains("目标窗口顶部候选"))
        assertTrue(pkg.indexOf("最近失败") < pkg.indexOf("最近日志"))
    }

    @Test
    fun shareSpecAndMuseTargetSelection() {
        val spec = FeedbackChannelLogic.shareSpec("反馈内容")
        assertEquals(Intent.ACTION_SEND, spec.action)
        assertEquals("text/plain", spec.type)
        assertEquals("反馈内容", spec.text)
        assertTrue(spec.chooserTitle.contains("请选择Muse发送"))
        val chosen = FeedbackChannelLogic.chooseMuseTarget(
            listOf(
                FeedbackShareTarget("微信", "com.tencent.mm", "ShareActivity"),
                FeedbackShareTarget("Muse", "com.meta.muse", "ShareActivity")
            )
        )
        assertEquals("com.meta.muse", chosen?.packageName)
        assertEquals(
            null,
            FeedbackChannelLogic.chooseMuseTarget(
                listOf(FeedbackShareTarget("微信", "com.tencent.mm", "ShareActivity"))
            )
        )
    }

    @Test
    fun gestureCancelRetriesAtMostTwice() {
        assertTrue(GestureRetryPolicy.shouldRetry(0, cancelledOrRejected = true))
        assertTrue(GestureRetryPolicy.shouldRetry(1, cancelledOrRejected = true))
        assertFalse(GestureRetryPolicy.shouldRetry(2, cancelledOrRejected = true))
        assertFalse(GestureRetryPolicy.shouldRetry(0, cancelledOrRejected = false))
    }

    @Test
    fun searchClauseParsedOutOfKeyword() {
        val parsed = LocalIntentEngine.parse("打开抖音搜索GPT，点击第一个搜索结果")
        assertEquals(AssistantIntentType.PLATFORM_SEARCH, parsed.type)
        assertEquals("抖音", parsed.platformLabel)
        assertEquals("GPT", parsed.query)
        assertTrue(parsed.openFirstResult)

        val plain = LocalIntentEngine.parse("打开抖音搜索仙逆")
        assertEquals("仙逆", plain.query)
        assertFalse(plain.openFirstResult)
    }

    @Test
    fun searchThenCommentChainParsed() {
        val parsed = LocalIntentEngine.parse(
            "打开抖音搜索GPT，点击第一个搜索结果，然后评论「测试内容」"
        )
        assertEquals("GPT", parsed.query)
        assertTrue(parsed.openFirstResult)
        assertEquals("测试内容", parsed.commentAfterSearch)
    }

    @Test
    fun pageStateDistinguishesResultsFromFeed() {
        fun node(text: String, left: Int, top: Int, right: Int, bottom: Int) =
            EmbeddedNodeSnapshot(
                text = text, contentDescription = text, isClickable = true,
                left = left, top = top, right = right, bottom = bottom
            )
        val resultNodes = listOf(
            node("综合", 0, 100, 150, 180),
            node("视频", 160, 100, 310, 180),
            node("用户", 320, 100, 470, 180),
            node("相关搜索", 0, 1500, 1080, 1600),
            node("GPT教程 03:25 播放1.2万", 20, 300, 530, 900)
        )
        val recognition = SemanticControlMatcher.recognize(resultNodes, 1080, 2400, "com.ss.android.ugc.aweme")
        val state = PageStateDetector.detect(
            resultNodes, recognition, 1080, 2400, keyboardPresent = false, query = "GPT"
        )
        assertEquals(PageState.SEARCH_RESULTS, state.state)
        assertFalse(state.hasCommentEntry)
    }

    @Test
    fun searchPageGateRejectsBottomCommentFocus() {
        // 真机证据：键盘未打开、底部评论框获焦，不算搜索页打开。
        assertFalse(
            SearchPageGate.isSearchPageOpened(
                topSearchInput = false,
                focusedEditableTopFraction = 0.94f,
                keyboardPresent = false,
                anyFocusedEditable = true
            )
        )
        assertTrue(
            SearchPageGate.isSearchPageOpened(
                topSearchInput = true,
                focusedEditableTopFraction = null,
                keyboardPresent = false,
                anyFocusedEditable = false
            )
        )
        assertTrue(
            SearchPageGate.isSearchPageOpened(
                topSearchInput = false,
                focusedEditableTopFraction = 0.08f,
                keyboardPresent = true,
                anyFocusedEditable = true
            )
        )
    }
}

class V583RegressionTest {

    @Test
    fun activeRootFallbackWhenEnumerationMissesTarget() {
        // 真机：活动窗口=com.smile.gifmaker 但枚举里没有目标窗口。
        val windows = listOf(
            WindowDescriptor(0, "com.automation.work", 4, 3),
            WindowDescriptor(1, "com.android.systemui", 3, 1)
        )
        val selection = MultiWindowRecognition.select(
            windows, "com.smile.gifmaker", "com.smile.gifmaker",
            "com.automation.work", droppedWindowCount = 1
        )
        assertTrue(selection.targetFound)
        assertTrue(selection.fromActiveRoot)
        assertTrue(selection.summary().contains("活动根窗口回退"))
        // 活动窗口不是目标时不回退。
        val miss = MultiWindowRecognition.select(
            windows, "com.automation.work", "com.smile.gifmaker", "com.automation.work"
        )
        assertFalse(miss.targetFound)
    }

    @Test
    fun exactLongCommandPlan() {
        val parsed = LocalIntentEngine.parse("打开快手；搜索GPT；点击第一个结果；然后打开第一条视频")
        assertEquals(AssistantIntentType.PLAN, parsed.type)
        assertTrue(parsed.executable)
        assertEquals(
            listOf(
                PlanAction.OPEN_PLATFORM, PlanAction.SEARCH,
                PlanAction.OPEN_RESULT, PlanAction.OPEN_RESULT
            ),
            parsed.planSteps.map { it.action }
        )
        assertEquals("GPT", parsed.planSteps[1].query)
        assertEquals("快手", parsed.planSteps[1].platformLabel)
        assertTrue(parsed.summary().contains("1打开快手"))
    }

    @Test
    fun longCommandVariantsAndPlatformCarryOver() {
        val douyin = LocalIntentEngine.parse("打开抖音搜索美国然后点第一个视频评论测试内容")
        assertEquals(AssistantIntentType.PLAN, douyin.type)
        assertEquals("美国", douyin.planSteps.first { it.action == PlanAction.SEARCH }.query)
        assertEquals(
            "测试内容",
            douyin.planSteps.first { it.action == PlanAction.COMMENT }.content
        )
        assertTrue(douyin.planSteps.all { it.platformLabel == "抖音" })

        val bili = LocalIntentEngine.parse("打开B站，搜索仙逆，点击第一个结果，然后点赞")
        assertEquals(AssistantIntentType.PLAN, bili.type)
        assertEquals("B站", bili.planSteps[1].platformLabel)
        assertEquals(PlanAction.LIKE, bili.planSteps.last().action)

        val tg = LocalIntentEngine.parse("打开tg，搜索soso")
        assertEquals(AssistantIntentType.PLAN, tg.type)
        assertEquals("soso", tg.planSteps.last().query)

        val xhs = LocalIntentEngine.parse("打开小红书；搜索穿搭；打开第一条视频；收藏；返回；等3秒")
        assertEquals(
            listOf(
                PlanAction.OPEN_PLATFORM, PlanAction.SEARCH, PlanAction.OPEN_RESULT,
                PlanAction.FAVORITE, PlanAction.BACK, PlanAction.WAIT
            ),
            xhs.planSteps.map { it.action }
        )
    }

    @Test
    fun unknownClauseReportedNotSwallowed() {
        val parsed = LocalIntentEngine.parse("打开快手；搜索GPT；把月亮摘下来")
        assertEquals(AssistantIntentType.PLAN, parsed.type)
        assertFalse(parsed.executable)
        assertTrue(parsed.failureReason.contains("把月亮摘下来"))
        assertEquals("GPT", parsed.planSteps.first { it.action == PlanAction.SEARCH }.query)
    }

    @Test
    fun modelStepsValidatedAgainstRawCommand() {
        val raw = "打开快手搜索GPT然后评论测试内容"
        val ok = CommandPlanner.validateModelSteps(
            raw, "OPEN_PLATFORM|快手|\nSEARCH|快手|GPT\nCOMMENT||测试内容"
        )
        assertEquals(3, ok?.size)
        val invented = CommandPlanner.validateModelSteps(raw, "SEARCH|快手|比特币")
        assertEquals(null, invented)
    }

    @Test
    fun suggestionRowIsNotResultCard() {
        fun node(text: String, top: Int, bottom: Int, child: String = "") =
            EmbeddedNodeSnapshot(
                text = text, childText = child, isClickable = true,
                left = 40, top = top, right = 1040, bottom = bottom
            )
        val suggestion = SearchResultPicker.pick(
            listOf(node("gpt第1条结果点击会怎样", 400, 500)),
            "GPT", 1080, 2400
        )
        assertTrue(suggestion is SearchResultPicker.Pick.SuggestionOnly)

        val card = SearchResultPicker.pick(
            listOf(
                node("gpt第1条结果点击会怎样", 400, 500),
                node("GPT最新教程", 560, 940, child = "播放 12.3万 03:25 作者小明")
            ),
            "GPT", 1080, 2400
        )
        assertTrue(card is SearchResultPicker.Pick.Card)
        assertEquals("GPT最新教程", (card as SearchResultPicker.Pick.Card).label)
    }

    @Test
    fun foregroundRecoveryDecision() {
        assertEquals(
            ForegroundRecoveryPolicy.Decision.RECOVER,
            ForegroundRecoveryPolicy.decide(
                "com.automation.work", "com.smile.gifmaker",
                "com.automation.work", targetFound = false, attempt = 0
            )
        )
        assertEquals(
            ForegroundRecoveryPolicy.Decision.READY,
            ForegroundRecoveryPolicy.decide(
                "com.smile.gifmaker", "com.smile.gifmaker",
                "com.automation.work", targetFound = true, attempt = 0
            )
        )
        assertEquals(
            ForegroundRecoveryPolicy.Decision.FAIL,
            ForegroundRecoveryPolicy.decide(
                "com.automation.work", "com.smile.gifmaker",
                "com.automation.work", targetFound = false,
                attempt = ForegroundRecoveryPolicy.MAX_ATTEMPTS
            )
        )
    }
}

class PlainAndWatchdogTest {

    @Test
    fun plainMessageHasNoPackageNamesOrGibberish() {
        val clean = PlainMessage.sanitize(
            "平台搜索失败：期望包名=com.smile.gifmaker，实际前台=com.automation.work，" +
                "layer=3；输入发送诊断：候选=[bounds=0%,0%]"
        )
        assertFalse(clean.contains("com."))
        assertFalse(clean.contains("layer"))
        assertTrue(clean.contains("快手") || clean.contains("目标应用"))
        assertTrue(clean.contains("反馈包"))
        val formatted = PlainMessage.format("搜索", "结果页打开", "还在视频页", "手动点搜索框重试")
        assertTrue(formatted.startsWith("哪一步：搜索"))
        assertTrue(formatted.contains("下一步："))
    }

    @Test
    fun unknownClausePlainMessage() {
        val parsed = LocalIntentEngine.parse("打开快手；搜索GPT；把月亮摘下来")
        assertFalse(parsed.executable)
        assertTrue(parsed.failureReason.contains("没听懂"))
        assertTrue(parsed.failureReason.contains("把月亮摘下来"))
        assertTrue(parsed.failureReason.contains("只执行听懂的"))
        assertFalse(parsed.failureReason.contains("com."))
    }

    @Test
    fun watchdogTimeoutBounded() {
        assertFalse(StepWatchdog.isTimedOut(0L, StepWatchdog.TIMEOUT_MS - 1))
        assertTrue(StepWatchdog.isTimedOut(0L, StepWatchdog.TIMEOUT_MS))
        assertEquals(90, StepWatchdog.remainingSeconds(0L, 0L))
        assertEquals(0, StepWatchdog.remainingSeconds(0L, StepWatchdog.TIMEOUT_MS + 5000))
    }
}


class V584RegressionTest {

    @Test
    fun resultCardAttemptSequenceAndPointsInsideCard() {
        assertEquals(3, ResultCardOpenPolicy.MAX_ATTEMPTS)
        assertEquals(
            ResultCardOpenPolicy.Method.ACCESSIBILITY_CLICK,
            ResultCardOpenPolicy.methodFor(0)
        )
        assertEquals(
            ResultCardOpenPolicy.Method.GESTURE_CENTER,
            ResultCardOpenPolicy.methodFor(1)
        )
        assertEquals(
            ResultCardOpenPolicy.Method.GESTURE_ALTERNATE,
            ResultCardOpenPolicy.methodFor(2)
        )
        // 真机卡片约在左列：整卡范围而非标题行，点击点必须落在卡内。
        val card = EmbeddedNodeSnapshot(
            text = "平时最喜欢和那款ai聊天呢", isClickable = true,
            left = 20, top = 700, right = 530, bottom = 1250
        )
        for (attempt in 1..2) {
            val (x, y) = ResultCardOpenPolicy.tapPoint(card, attempt)
            assertTrue(x > card.left && x < card.right)
            assertTrue(y > card.top && y < card.bottom)
        }
        assertTrue(
            ResultCardOpenPolicy.boundsText(card, 1080, 2400).contains("卡片范围=")
        )
    }

    @Test
    fun pickerExpandsTitleNodeToCardContainer() {
        val title = EmbeddedNodeSnapshot(
            text = "平时最喜欢和那款ai聊天呢 #人工智能", isClickable = true,
            left = 40, top = 1050, right = 500, bottom = 1250,
            childText = "播放 1.2万"
        )
        val container = EmbeddedNodeSnapshot(
            isClickable = true,
            left = 20, top = 700, right = 530, bottom = 1300,
            childText = "平时最喜欢和那款ai聊天呢 #人工智能 播放 1.2万 03:25"
        )
        val pick = SearchResultPicker.pick(listOf(title, container), "GPT", 1080, 2400)
        assertTrue(pick is SearchResultPicker.Pick.Card)
        val node = (pick as SearchResultPicker.Pick.Card).node
        assertEquals(20, node.tapLeft)
        assertEquals(700, node.tapTop)
        assertEquals(530, node.tapRight)
        assertEquals(1300, node.tapBottom)
    }

    @Test
    fun searchBarIsNotCommentInputBar() {
        // 真机证据：搜索结果页顶部搜索框获焦，旧分类误报评论输入栏=有。
        fun node(text: String, left: Int, top: Int, right: Int, bottom: Int) =
            EmbeddedNodeSnapshot(
                text = text, contentDescription = text, isClickable = true,
                left = left, top = top, right = right, bottom = bottom
            )
        val nodes = listOf(
            EmbeddedNodeSnapshot(
                text = "GPT", hintText = "搜索", isEditable = true, isFocused = true,
                isClickable = true, left = 120, top = 90, right = 900, bottom = 190
            ),
            node("综合", 0, 220, 150, 300),
            node("视频", 160, 220, 310, 300),
            node("用户", 320, 220, 470, 300),
            node("相关搜索", 0, 2000, 1080, 2100),
            node("GPT教程 03:25 播放1.2万", 20, 400, 530, 1000)
        )
        val recognition = SemanticControlMatcher.recognize(
            nodes, 1080, 2400, "com.ss.android.ugc.aweme"
        )
        val state = PageStateDetector.detect(
            nodes, recognition, 1080, 2400, keyboardPresent = false, query = "GPT"
        )
        assertEquals(PageState.SEARCH_RESULTS, state.state)
        assertFalse("顶部搜索框不能算评论输入栏", state.hasCommentInput)
    }

    @Test
    fun emptyAndCompletedQueuePlainMessages() {
        assertEquals(
            "队列是空的，先添加条目再开始",
            CommentQueueState().startBlockMessage()
        )
        val done = CommentQueueState(
            items = listOf(
                CommentQueueItem(1L, "抖音", "", "测试", QueueItemStatus.VERIFIED)
            )
        )
        assertEquals("已全部发完，可清除已完成或添加新条目", done.startBlockMessage())
        val pending = CommentQueueState(
            items = listOf(CommentQueueItem(1L, "抖音", "", "测试"))
        )
        assertEquals(null, pending.startBlockMessage())
    }

    @Test
    fun plannerLongCommandRegression() {
        val parsed = LocalIntentEngine.parse(
            "打开抖音；搜索GPT；点击第一个结果；然后评论「测试内容」"
        )
        assertTrue(parsed.executable)
        assertEquals("GPT", parsed.planSteps.first { it.action == PlanAction.SEARCH }.query)
    }
}


class SequentialTopicGateTest {

    @Test
    fun canonicalSimpleChainPlanned() {
        val parsed = LocalIntentEngine.parse("打开抖音，搜索GPT，点击搜索，打开第一条")
        assertTrue(parsed.executable)
        assertEquals(
            listOf(
                PlanAction.OPEN_PLATFORM, PlanAction.SEARCH,
                PlanAction.SUBMIT_SEARCH, PlanAction.OPEN_RESULT
            ),
            parsed.planSteps.map { it.action }
        )
        assertEquals("GPT", parsed.planSteps[1].query)
    }

    @Test
    fun sequentialCommentPlanParsed() {
        val parsed = LocalIntentEngine.parse(
            "打开抖音，搜索GPT，点击搜索，依次打开结果并依次评论「测试内容」只评论含GPT话题的视频"
        )
        assertTrue(parsed.executable)
        val seq = parsed.planSteps.last()
        assertEquals(PlanAction.SEQUENTIAL_REVIEW, seq.action)
        assertEquals("测试内容", seq.content)
        assertEquals("GPT", seq.topicKeyword)
        assertTrue(seq.sequential)
    }

    @Test
    fun topicGateMatchesVariantsAndRejectsMismatch() {
        val ok = TopicKeywordGate.check(
            "GPT",
            listOf("平时最喜欢和那款ai聊天呢 #chatgpt4", "作者小明")
        )
        assertTrue(ok.matched)
        assertTrue(ok.evidence.contains("话题匹配"))
        assertTrue(
            TopicKeywordGate.check("GPT", listOf("GPT-4 最新玩法")).matched
        )
        val bad = TopicKeywordGate.check(
            "GPT",
            listOf("今天做一碗牛肉面 #美食 #家常菜", "作者小红")
        )
        assertFalse("话题不匹配必须拦截评论", bad.matched)
        assertTrue(bad.evidence.contains("话题不匹配"))
        assertTrue(bad.evidence.contains("牛肉面"))
    }

    @Test
    fun visibleSearchButtonStructuralCandidate() {
        val nodes = listOf(
            EmbeddedNodeSnapshot(
                text = "GPT", hintText = "搜索", isEditable = true, isFocused = true,
                isClickable = true, left = 120, top = 90, right = 820, bottom = 190
            ),
            EmbeddedNodeSnapshot(
                text = "搜索", isClickable = true,
                left = 850, top = 90, right = 1010, bottom = 190
            ),
            EmbeddedNodeSnapshot(
                text = "相关搜索", isClickable = true,
                left = 0, top = 2000, right = 1080, bottom = 2100
            )
        )
        val recognition = SemanticControlMatcher.recognize(
            nodes, 1080, 2400, "com.ss.android.ugc.aweme"
        )
        val submit = recognition.match(SemanticRole.SEARCH_SUBMIT)
        assertTrue(submit != null)
        assertTrue(submit!!.evidence.contains("页面可见「搜索」按钮"))
    }
}


class V586SearchSubmitTest {

    @Test
    fun topRightSearchButtonRecognizedWithKeyboardOpen() {
        // 真机：抖音搜索页右端「搜索」文字按钮自身/父节点不报 clickable。
        val nodes = listOf(
            EmbeddedNodeSnapshot(
                text = "GPT", isEditable = true, isFocused = true, isClickable = true,
                left = 120, top = 90, right = 880, bottom = 190
            ),
            EmbeddedNodeSnapshot(
                text = "搜索", isClickable = false, parentClickable = false,
                left = 900, top = 90, right = 1050, bottom = 190
            ),
            EmbeddedNodeSnapshot(
                text = "chatgpt", isClickable = true,
                left = 40, top = 300, right = 1040, bottom = 420
            )
        )
        val recognition = SemanticControlMatcher.recognize(
            nodes, 1080, 2400, "com.ss.android.ugc.aweme"
        )
        val submit = recognition.match(SemanticRole.SEARCH_SUBMIT)
        assertTrue("顶部右端搜索按钮必须识别", submit != null)
        assertTrue(submit!!.evidence.contains("页面可见「搜索」按钮"))
    }

    @Test
    fun suggestionPageIsNotResultsPage() {
        fun node(text: String, left: Int, top: Int, right: Int, bottom: Int) =
            EmbeddedNodeSnapshot(
                text = text, contentDescription = text, isClickable = true,
                left = left, top = top, right = right, bottom = bottom
            )
        val nodes = listOf(
            EmbeddedNodeSnapshot(
                text = "GPT", hintText = "搜索", isEditable = true, isFocused = true,
                isClickable = true, left = 120, top = 90, right = 880, bottom = 190
            ),
            node("chatgpt", 40, 300, 1040, 420),
            node("gpt怎么用", 40, 440, 1040, 560),
            node("相关搜索", 0, 700, 1080, 800)
        )
        val recognition = SemanticControlMatcher.recognize(
            nodes, 1080, 2400, "com.ss.android.ugc.aweme"
        )
        val state = PageStateDetector.detect(
            nodes, recognition, 1080, 2400, keyboardPresent = true, query = "GPT"
        )
        assertEquals(PageState.SEARCH_PAGE, state.state)
    }

    @Test
    fun trueResultsRequireCardsAndKeyboardClosed() {
        fun node(text: String, left: Int, top: Int, right: Int, bottom: Int) =
            EmbeddedNodeSnapshot(
                text = text, contentDescription = text, isClickable = true,
                left = left, top = top, right = right, bottom = bottom
            )
        val nodes = listOf(
            node("综合", 0, 220, 150, 300),
            node("视频", 160, 220, 310, 300),
            node("用户", 320, 220, 470, 300),
            node("GPT教程 03:25 播放1.2万", 20, 400, 530, 1000)
        )
        val recognition = SemanticControlMatcher.recognize(
            nodes, 1080, 2400, "com.ss.android.ugc.aweme"
        )
        assertEquals(
            PageState.SEARCH_RESULTS,
            PageStateDetector.detect(
                nodes, recognition, 1080, 2400, keyboardPresent = false, query = "GPT"
            ).state
        )
        assertFalse(
            PageStateDetector.detect(
                nodes, recognition, 1080, 2400, keyboardPresent = true, query = "GPT"
            ).state == PageState.SEARCH_RESULTS
        )
    }
}

class SimpleModeTest {

    @Test
    fun shortCommandsUnderstood() {
        val a = LocalIntentEngine.parse("抖音GPT评论plus128")
        assertEquals("抖音", a.simpleTask?.platformLabel)
        assertEquals("GPT", a.simpleTask?.keyword)
        assertEquals("plus128", a.simpleTask?.content)
        assertEquals(5, a.planSteps.size)

        val b = LocalIntentEngine.parse("快手搜GPT评论测试内容")
        assertEquals("快手", b.simpleTask?.platformLabel)
        assertEquals("GPT", b.simpleTask?.keyword)
        assertEquals("测试内容", b.simpleTask?.content)

        val c = LocalIntentEngine.parse("抖音评论测试内容")
        assertEquals("抖音", c.simpleTask?.platformLabel)
        assertEquals("", c.simpleTask?.keyword)
        assertEquals("测试内容", c.simpleTask?.content)
    }

    @Test
    fun repeatAndSwitchReuseLast() {
        val last = SimpleTask("抖音", "GPT", "plus128")
        assertEquals(last, SimpleModeParser.parse("再来一条", last))
        assertEquals(last, SimpleModeParser.parse("继续", last))
        val switched = SimpleModeParser.parse("换快手", last)
        assertEquals("快手", switched?.platformLabel)
        assertEquals("GPT", switched?.keyword)
        assertEquals("plus128", switched?.content)
    }
}
