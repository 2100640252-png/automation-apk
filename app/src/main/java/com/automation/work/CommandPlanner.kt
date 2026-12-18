package com.automation.work

/**
 * v5.8.3 多步命令规划器：总控要听懂长命令。
 *
 * 「打开快手；搜索GPT；点击第一个结果；然后打开第一条视频」拆成有序步骤，
 * 平台上下文跨步携带；解析不了的子句明确报出原句，绝不塞进搜索词。
 * 确定性解析为主；本地模型只能把含糊子句映射到同一 schema，
 * 且 validateModelSteps 会拒绝命令原文里不存在的参数（不许编步骤）。
 */
enum class PlanAction(val label: String) {
    OPEN_PLATFORM("打开平台"),
    SEARCH("搜索"),
    SUBMIT_SEARCH("点击搜索"),
    OPEN_RESULT("打开结果"),
    COMMENT("评论"),
    SEND_MESSAGE("发消息"),
    SEQUENTIAL_COMMENT("依次评论"),
    SEQUENTIAL_REVIEW("依次打开检查"),
    LIKE("点赞"),
    FAVORITE("收藏"),
    ANALYZE("分析"),
    SHARE("分享"),
    BACK("返回"),
    WAIT("等待")
}

data class PlanStep(
    val action: PlanAction,
    val platformLabel: String = "",
    val packageName: String = "",
    val query: String = "",
    val resultIndex: Int = 1,
    val content: String = "",
    val waitSeconds: Int = 0,
    val clause: String = "",
    /** 依次执行：逐个处理、验证完当前才进下一个，绝不并行/静默跳过。 */
    val sequential: Boolean = false,
    val sequentialMax: Int = 5,
    /** 话题关键词门：只评论含该话题的视频，空则用上一步搜索词。 */
    val topicKeyword: String = "",
    /** v5.8.5 发消息收件人（TG/微信/QQ），发送前必须核对聊天页收件人。 */
    val recipient: String = "",
    /** v5.8.7 依次检查时每条待确认的评论内容序列（如 1；2；3）。 */
    val contents: List<String> = emptyList(),
    /** v5.8.7 随机打开一个（只随机挑一条检查，不随机批量评论）。 */
    val randomPick: Boolean = false,
    /** v5.8.7 执行前要 plain 告诉用户的一句话（如批量请求转依次检查）。 */
    val reviewNote: String = "",
    /** v5.8.8 逐条可点选动作（点赞/收藏/评论/分析），用户点哪样做哪样。 */
    val reviewActions: List<ReviewAction> = emptyList(),
    /** v5.9.0 搜索排序/筛选（点赞最多/最新发布等）与只看视频/图文。 */
    val sortLabel: String = "",
    val onlyVideo: Boolean = false,
    val onlyImageText: Boolean = false
) {
    fun describe(): String = when (action) {
        PlanAction.OPEN_PLATFORM -> "打开$platformLabel"
        PlanAction.SEARCH -> "在${platformLabel.ifBlank { "当前平台" }}搜索「$query」"
        PlanAction.SUBMIT_SEARCH -> "点击「搜索」"
        PlanAction.OPEN_RESULT -> if (randomPick) "随机打开一个结果" else "点击第${resultIndex}个结果"
        PlanAction.COMMENT -> "评论「$content」"
        PlanAction.SEND_MESSAGE -> "给「$recipient」发消息「$content」"
        PlanAction.SEQUENTIAL_COMMENT, PlanAction.SEQUENTIAL_REVIEW ->
            "依次打开检查$sequentialMax 条" +
                (if (topicKeyword.isNotBlank()) "含「$topicKeyword」话题的视频" else "话题匹配的视频") +
                (if (sortLabel.isNotBlank()) "，按$sortLabel" else "") +
                (if (onlyVideo) "，只看视频" else if (onlyImageText) "，只看图文" else "") +
                "，每条可" + reviewActions.ifEmpty { ReviewAction.values().toList() }
                    .joinToString("/") { it.label } + "，回总控说哪样做哪样"
        PlanAction.LIKE -> "点赞"
        PlanAction.FAVORITE -> "收藏"
        PlanAction.ANALYZE -> "分析这条"
        PlanAction.SHARE -> "分享"
        PlanAction.BACK -> "返回"
        PlanAction.WAIT -> "等待${waitSeconds}秒"
    }
}

data class CommandPlan(
    val raw: String,
    val steps: List<PlanStep>,
    val unknownClause: String = "",
    val notice: String = "",
    /** v5.8.8 命令冲突（如依次+随机）时先问清，不猜、不执行。 */
    val conflictQuestion: String = ""
) {
    val isMultiStep: Boolean get() = steps.size >= 2
    val hasUnknown: Boolean get() = unknownClause.isNotBlank()
    val hasConflict: Boolean get() = conflictQuestion.isNotBlank()

    fun describePlan(): String =
        steps.mapIndexed { i, step -> "${i + 1}${step.describe()}" }
            .joinToString(" ")
}

object CommandPlanner {

    private val clauseSeparators = Regex("[；;。\\n]+")
    private val commaSeparators = Regex("[，,、]+")
    private val connectives = Regex("(然后|接着|之后|随后)")
    private val numberWords = mapOf(
        "一" to 1, "二" to 2, "两" to 2, "三" to 3, "四" to 4, "五" to 5,
        "六" to 6, "七" to 7, "八" to 8, "九" to 9, "十" to 10
    )

    fun parse(rawInput: String, candidates: List<AppCandidate> = emptyList()): CommandPlan {
        val raw = rawInput.trim()
        if (raw.isBlank()) return CommandPlan(raw, emptyList())
        // 消息类指令不进计划（给某人发消息的逗号不是步骤分隔）。
        if ((raw.contains("发消息") || raw.contains("发信息") || raw.contains("告诉")) &&
            !raw.contains("搜索") && !raw.contains("结果")
        ) {
            return CommandPlan(raw, emptyList())
        }
        val conflict = ReviewActionParser.conflictQuestion(raw)
        if (conflict.isNotBlank()) {
            return CommandPlan(raw, emptyList(), notice = conflict, conflictQuestion = conflict)
        }
        parseReviewCommand(raw, candidates)?.let { return it }
        val clauses = splitClauses(raw)
        if (clauses.size < 2 && !looksCompound(clauses.firstOrNull().orEmpty())) {
            // 单句交给旧解析，避免改变既有单步行为；但复合句
            // （打开抖音搜索美国然后点第一个视频评论测试内容）仍拆。
            val single = parseClauses(clauses, candidates)
            return if (single.steps.size >= 2) single else CommandPlan(raw, emptyList())
        }
        return parseClauses(clauses, candidates)
    }

    private fun looksCompound(clause: String): Boolean =
        clause.contains("然后") || clause.contains("接着") ||
            Regex("(视频|结果)评论").containsMatchIn(clause) ||
            Regex("打开.+搜索").containsMatchIn(clause)

    private fun splitClauses(raw: String): List<String> {
        var parts = listOf(raw)
        for (regex in listOf(clauseSeparators, commaSeparators, connectives)) {
            parts = parts.flatMap { it.split(regex) }
        }
        // 无标点连接：「点第一个视频评论测试内容」在 评论 前断开；
        // 「再点赞」这类 再+动作 也断开。
        parts = parts.flatMap { part ->
            part.split(Regex("(?<=视频|结果)(?=发评论|评论)"))
                .flatMap { it.split(Regex("(?<=.)(?=再(打开|搜索|点|评论|返回|等))")) }
        }
        return parts.map { it.trim().trim('：', ':', ' ') }
            .filter { it.isNotBlank() }
    }

    private fun parseClauses(
        clauses: List<String>,
        candidates: List<AppCandidate>
    ): CommandPlan {
        val steps = mutableListOf<PlanStep>()
        var platformLabel = ""
        var packageName = ""
        var lastContact = ""
        for (clause in clauses) {
            val parsed = parseClause(clause, platformLabel, packageName, candidates, lastContact)
                ?: return CommandPlan(
                    raw = clauses.joinToString("；"),
                    steps = steps,
                    unknownClause = clause
                )
            for (step in parsed) {
                if (step.action == PlanAction.SEARCH &&
                    clause.contains("联系人") && step.query.isNotBlank()
                ) {
                    lastContact = step.query
                }
                if (step.platformLabel.isNotBlank()) {
                    platformLabel = step.platformLabel
                    packageName = step.packageName
                }
                steps += step.copy(
                    platformLabel = step.platformLabel.ifBlank { platformLabel },
                    packageName = step.packageName.ifBlank { packageName }
                )
            }
        }
        return CommandPlan(clauses.joinToString("；"), steps)
    }

    private fun detectPlatform(
        text: String,
        candidates: List<AppCandidate>
    ): Pair<String, String>? {
        val hit = PlatformRegistry.platforms
            .flatMap { info -> (listOf(info.label) + info.aliases).map { it to info } }
            .filter { (name, _) -> name.isNotBlank() && text.contains(name, ignoreCase = true) }
            .maxByOrNull { it.first.length }
        if (hit != null) return hit.second.label to hit.second.packageName
        val app = candidates
            .filter { it.label.isNotBlank() && text.contains(it.label, ignoreCase = true) }
            .maxByOrNull { it.label.length }
        if (app != null) return app.label to app.packageName
        if (text.contains("tg", ignoreCase = true) || text.contains("Telegram", true)) {
            return "Telegram" to PlatformRegistry.packageFor("Telegram")
        }
        return null
    }

    private fun parseClause(
        clauseRaw: String,
        contextPlatform: String,
        contextPackage: String,
        candidates: List<AppCandidate>,
        lastContact: String = ""
    ): List<PlanStep>? {
        var clause = clauseRaw.trim()
        for (prefix in listOf("请帮我", "帮我", "麻烦你", "麻烦", "请")) {
            if (clause.startsWith(prefix)) clause = clause.removePrefix(prefix).trim()
        }
        if (clause.isBlank()) return emptyList()

        // 等待
        Regex("^(等|等待|停留)(\\d+)秒?$").find(clause)?.let {
            return listOf(
                PlanStep(
                    PlanAction.WAIT,
                    waitSeconds = it.groupValues[2].toInt().coerceIn(1, 60),
                    clause = clauseRaw
                )
            )
        }
        // 返回
        if (clause in setOf("返回", "后退", "返回上一页", "回到上一页")) {
            return listOf(PlanStep(PlanAction.BACK, clause = clauseRaw))
        }
        // 点赞/收藏/分享（整句就是动作）
        when (clause) {
            "点赞", "点个赞", "喜欢" ->
                return listOf(PlanStep(PlanAction.LIKE, clause = clauseRaw))
            "收藏" -> return listOf(PlanStep(PlanAction.FAVORITE, clause = clauseRaw))
            "分析", "分析这条", "看看数据" ->
                return listOf(PlanStep(PlanAction.ANALYZE, clause = clauseRaw))
            "分享", "转发" -> return listOf(PlanStep(PlanAction.SHARE, clause = clauseRaw))
        }
        // 依次/逐个/一个一个来：顺序执行语义
        if (clause.contains("依次") || clause.contains("逐个") ||
            clause.contains("一个一个")
        ) {
            val content = Regex("[「『\"'](.+?)[」』\"']").find(clause)?.groupValues?.get(1)
                ?: Regex("评论[:：]?(.+?)(只评论|只发|，|$)").find(clause)
                    ?.groupValues?.get(1)?.trim()
            val topic = Regex("""含\s*([A-Za-z0-9\-\u4e00-\u9fa5]+)\s*话题""")
                .find(clause)?.groupValues?.get(1)?.trim().orEmpty()
            if (!content.isNullOrBlank() && clause.contains("评论")) {
                return listOf(
                    PlanStep(
                        PlanAction.SEQUENTIAL_COMMENT,
                        content = content.trim(),
                        clause = clauseRaw,
                        sequential = true,
                        topicKeyword = topic
                    )
                )
            }
            if (clause.contains("打开") && clause.contains("结果")) {
                return listOf(
                    PlanStep(
                        PlanAction.OPEN_RESULT,
                        resultIndex = 1,
                        clause = clauseRaw,
                        sequential = true
                    )
                )
            }
            // 只说依次执行但没说清对什么依次：不猜，报不懂。
            return null
        }
        // 打开第N个结果/视频（两种语序）
        val resultPatterns = listOf(
            Regex("^(点击|点开|打开|点)(一下)?第([一二两三四五六七八九十\\d]+)(个|条)?(搜索)?(结果|视频|条目)?$"),
            Regex("^第([一二两三四五六七八九十\\d]+)(个|条)?(搜索)?(结果|视频|条目)?(点击|点开|打开|点)?$")
        )
        for ((index, pattern) in resultPatterns.withIndex()) {
            pattern.find(clause)?.let { match ->
                val numText = if (index == 0) match.groupValues[3] else match.groupValues[1]
                val n = numText.toIntOrNull() ?: numberWords[numText] ?: 1
                return listOf(
                    PlanStep(
                        PlanAction.OPEN_RESULT,
                        resultIndex = n.coerceIn(1, 20),
                        clause = clauseRaw
                    )
                )
            }
        }
        // 点击搜索（简化链路：打开平台-搜索某某-点击搜索-打开第一条）
        if (clause in setOf(
                "点击搜索", "点搜索", "点击搜索按钮", "点一下搜索", "点搜索按钮",
                "点击页面上的搜索", "确认搜索", "提交搜索"
            )
        ) {
            return listOf(PlanStep(PlanAction.SUBMIT_SEARCH, clause = clauseRaw))
        }
        // v5.8.5 发消息：给X发消息Y / 给他发消息Y（收件人沿用上一步搜的联系人）/
        // tg给soso发消息你好。收件人必须明确，不猜。
        Regex("^(?:打开)?(.+?)?给(.+?)(?:发消息|发信息|发送消息|发送)[:：]?[「『\"']?(.+?)[」』\"']?$")
            .find(clause)?.let { match ->
                val head = match.groupValues[1].trim()
                var recipient = match.groupValues[2].trim()
                val content = match.groupValues[3].trim()
                if (recipient in setOf("他", "她", "它", "对方")) recipient = lastContact
                val platform = detectPlatform(head, candidates)
                    ?: if (contextPlatform.isNotBlank()) contextPlatform to contextPackage else null
                if (platform != null && recipient.isNotBlank() &&
                    recipient !in setOf("他", "她", "它", "对方") && content.isNotBlank()
                ) {
                    return listOf(
                        PlanStep(
                            PlanAction.SEND_MESSAGE,
                            platformLabel = platform.first,
                            packageName = platform.second,
                            content = content,
                            recipient = recipient,
                            clause = clauseRaw
                        )
                    )
                }
                if (content.isNotBlank() && clause.contains("发消息")) return null
            }
        // 评论内容
        Regex("^(发评论|发送评论|评论|留言)[:：]?[「『\"']?(.+?)[」』\"']?$")
            .find(clause)?.let {
                val content = it.groupValues[2].trim()
                if (content.isNotBlank()) {
                    return listOf(
                        PlanStep(PlanAction.COMMENT, content = content, clause = clauseRaw)
                    )
                }
            }
        // 发送<内容>（已有平台上下文时是评论）
        Regex("^(发送|发)[:：]?[「『\"']?(.+?)[」』\"']?$").find(clause)?.let {
            val content = it.groupValues[2].trim()
            if (content.isNotBlank() && contextPlatform.isNotBlank()) {
                return listOf(
                    PlanStep(PlanAction.COMMENT, content = content, clause = clauseRaw)
                )
            }
        }
        // 复合：打开<平台>搜索<词> / 打开<平台>发送<评论>
        Regex("^(打开|开启|启动)(.+?)(搜索|搜一下|查找|搜)(.+)$").find(clause)?.let {
            val platform = detectPlatform(it.groupValues[2], candidates)
            val query = it.groupValues[4].trim().trim('：', ':', ' ')
            if (platform != null && query.isNotBlank()) {
                return listOf(
                    PlanStep(
                        PlanAction.OPEN_PLATFORM,
                        platformLabel = platform.first,
                        packageName = platform.second,
                        clause = clauseRaw
                    ),
                    PlanStep(
                        PlanAction.SEARCH,
                        platformLabel = platform.first,
                        packageName = platform.second,
                        query = query,
                        clause = clauseRaw
                    )
                )
            }
        }
        // 搜索（平台可写在本句，也可沿用上下文）
        Regex("^(在)?(.+?)?(里|内|中)?(搜索|搜一下|查找|查一下|搜)(.+)$")
            .find(clause)?.let {
                val head = it.groupValues[2].orEmpty()
                val query = it.groupValues[5].trim().trim('：', ':', ' ')
                    .removePrefix("联系人").trim()
                val platform = detectPlatform(head, candidates)
                    ?: if (head.isBlank() && contextPlatform.isNotBlank()) {
                        contextPlatform to contextPackage
                    } else {
                        null
                    }
                if (platform != null && query.isNotBlank()) {
                    return listOf(
                        PlanStep(
                            PlanAction.SEARCH,
                            platformLabel = platform.first,
                            packageName = platform.second,
                            query = query,
                            clause = clauseRaw
                        )
                    )
                }
                if (head.isBlank() && query.isNotBlank()) {
                    // 没平台上下文的搜索不进计划，交给旧解析（百度/报错）。
                    return null
                }
            }
        // 打开平台/软件
        Regex("^(打开|开启|启动)(.+)$").find(clause)?.let {
            val rest = it.groupValues[2].trim()
            val platform = detectPlatform(rest, candidates)
            if (platform != null) {
                // 打开<平台>发送<内容> = 打开 + 评论
                val afterPlatform = rest
                    .replace(platform.first, "", ignoreCase = true).trim()
                val sendMatch = Regex("^(发送|发)(.+)$").find(afterPlatform)
                return if (sendMatch != null) {
                    listOf(
                        PlanStep(
                            PlanAction.OPEN_PLATFORM,
                            platformLabel = platform.first,
                            packageName = platform.second,
                            clause = clauseRaw
                        ),
                        PlanStep(
                            PlanAction.COMMENT,
                            platformLabel = platform.first,
                            packageName = platform.second,
                            content = sendMatch.groupValues[2].trim(),
                            clause = clauseRaw
                        )
                    )
                } else {
                    listOf(
                        PlanStep(
                            PlanAction.OPEN_PLATFORM,
                            platformLabel = platform.first,
                            packageName = platform.second,
                            clause = clauseRaw
                        )
                    )
                }
            }
        }
        return null
    }


    private fun parseCount(text: String): Int? {
        Regex("(\\d+)").find(text)?.let { return it.groupValues[1].toIntOrNull() }
        if (text.contains("十")) {
            val tail = text.substringAfter("十")
            val extra = numberWords.entries.firstOrNull { tail.startsWith(it.key) }?.value ?: 0
            return 10 + extra
        }
        return numberWords.entries.firstOrNull { text.contains(it.key) }?.value
    }

    /**
     * v5.8.7 依次点击/随机/话题/数量上限：
     * 「打开抖音；搜索GPT；在结果页依次点击视频；评论1；2；直到结果页视频评论完」
     * 「抖音搜索GPT依次打开看十个」「随机打开一个含GPT话题的视频」。
     * 批量评论请求转成依次打开检查：逐条打开、话题核对、用户点确认才评论，
     * 不自动按话题数量批量评论、不随机批量评论。
     */
    private fun parseReviewCommand(raw: String, candidates: List<AppCandidate>): CommandPlan? {
        val compact = raw.replace(Regex("\\s+"), "")
        val sequentialWords = listOf("依次点击", "依次打开", "逐个打开", "逐个点击", "依次看", "一个一个打开", "依次评论")
        val bulkWords = listOf("评论完为止", "评论完", "直到结果页", "评论十个", "评论10个")
        val randomWords = listOf("随机打开", "随机播放", "随机挑", "随便挑一个", "随机一个", "随机看")
        val hasSequential = sequentialWords.any { compact.contains(it) }
        val hasBulk = bulkWords.any { compact.contains(it) } ||
            Regex("评论[一二两三四五六七八九十\\d]+(?:个|次|条)").containsMatchIn(compact)
        val hasRandom = randomWords.any { compact.contains(it) }
        // v5.9.1 真机：依次评论10次 的 10 不能丢（旧正则只认 看X个）。
        val capMatch = Regex("(?:依次评论|评论|看|检查|打开|到第)([一二两三四五六七八九十\\d]+)(?:个|次|条)")
            .find(compact)
        if (!hasSequential && !hasBulk && !hasRandom) return null
        if (!compact.contains("搜索") && !compact.contains("搜")) return null

        val platform = detectPlatform(compact, candidates) ?: return null
        // 搜索词：搜索/搜 之后到 依次/随机/评论/标点 之前
        var query = Regex("(?:搜索|搜一下|搜)([^；;，。、]+)")
            .find(compact)?.groupValues?.get(1)?.trim().orEmpty()
        for (tail in listOf("依次", "逐个", "随机", "随便", "评论", "在结果页", "点击搜索", "打开", "看",
            "点赞最多", "最多点赞", "最新发布", "最多评论", "收藏最多", "只看视频", "只看图文")) {
            val idx = query.indexOf(tail)
            if (idx > 0) query = query.substring(0, idx)
        }
        query = query.removePrefix("联系人").trim().trim(',', '，', '。', '；', ';', '、')
        if (query.isBlank()) return null
        val topic = Regex("含([^话题；;，。、]+?)话题").find(compact)?.groupValues?.get(1)?.trim()
            ?: Regex("话题(?:是|为|[:：])([^；;，。、]+)").find(compact)?.groupValues?.get(1)?.trim()
            ?: query
        // 评论内容序列：评论1；2；3 或 评论「x」
        val contents = mutableListOf<String>()
        Regex("评论[「『\"']([^」』\"']+)[」』\"']").findAll(compact)
            .forEach { contents += it.groupValues[1].trim() }
        // v5.9.1：评论内容拉满/评论内容是拉满，内容就是「拉满」，
        // 不能把「内容拉满」整串当评论发出去。
        Regex("评论内容(?:是|为|[:：])?([^；;，。、]+)").find(compact)
            ?.groupValues?.get(1)?.trim()?.takeIf { it.isNotBlank() }
            ?.let { contents += it }
        if (contents.isEmpty()) {
            val clauses = splitClauses(raw)
            var collecting = false
            for (clause in clauses) {
                val c = clause.replace(" ", "")
                val m = Regex("^评论[:：]?(.+)$").find(c)
                when {
                    m != null && !c.contains("个") && !c.contains("完") &&
                        !Regex("^评论[一二两三四五六七八九十\\d]+次$").matches(c) -> {
                        collecting = true
                        contents += m.groupValues[1]
                            .removePrefix("内容是").removePrefix("内容")
                            .trim('「', '」', '：', ':')
                    }
                    collecting && c.length <= 12 && !c.contains("直到") &&
                        !c.contains("为止") && !c.contains("结果页") -> contents += c
                    c.contains("直到") || c.contains("为止") -> collecting = false
                }
            }
        }
        val cap = when {
            capMatch != null -> parseCount(capMatch.groupValues[1]) ?: 5
            Regex("评论([一二两三四五六七八九十\\d]+)(?:个|次|条)").find(compact) != null ->
                parseCount(Regex("评论([一二两三四五六七八九十\\d]+)(?:个|次|条)").find(compact)!!.groupValues[1]) ?: 10
            hasBulk -> 10
            else -> 5
        }.coerceIn(1, 20)
        val steps = mutableListOf(
            PlanStep(PlanAction.OPEN_PLATFORM, platform.first, platform.second, clause = raw),
            PlanStep(PlanAction.SEARCH, platform.first, platform.second, query = query, clause = raw),
            PlanStep(PlanAction.SUBMIT_SEARCH, platform.first, platform.second, clause = raw)
        )
        return if (hasRandom && !hasSequential && !hasBulk) {
            steps += PlanStep(
                PlanAction.OPEN_RESULT, platform.first, platform.second,
                resultIndex = 1, topicKeyword = topic, randomPick = true, clause = raw
            )
            CommandPlan(raw, steps, notice = "随机挑一条含「$topic」话题的视频打开，回总控说 点赞/收藏/评论/分析/下一条，你说哪样做哪样。")
        } else {
            val actions = ReviewActionParser.actionsIn(raw)
            val actionText = actions.joinToString("/") { it.label }
            val note = if (hasBulk) {
                "我会依次打开检查 $cap 个，每条回总控说$actionText，不会一口气全评论完。"
            } else {
                "依次打开检查 $cap 个，每条回总控说$actionText，你说哪样做哪样。"
            }
            steps += PlanStep(
                PlanAction.SEQUENTIAL_REVIEW, platform.first, platform.second,
                content = contents.firstOrNull().orEmpty(), contents = contents,
                sequential = true, sequentialMax = cap, topicKeyword = topic,
                reviewNote = note, reviewActions = actions, clause = raw,
                sortLabel = SearchSortParser.parse(compact).option?.label.orEmpty(),
                onlyVideo = SearchSortParser.parse(compact).onlyVideo,
                onlyImageText = SearchSortParser.parse(compact).onlyImageText
            )
            CommandPlan(raw, steps, notice = note)
        }
    }

    /**
     * 本地模型辅助解析的 schema 校验：模型输出每行
     * ACTION|平台|参数（如 SEARCH|快手|GPT、COMMENT||测试内容）。
     * 参数必须能在命令原文中找到，动作必须在枚举内，否则整份拒绝，
     * 不许模型编造命令里没有的步骤。
     */
    fun validateModelSteps(raw: String, modelOutput: String): List<PlanStep>? {
        val steps = mutableListOf<PlanStep>()
        var platformLabel = ""
        var packageName = ""
        for (line in modelOutput.lines().map { it.trim() }.filter { it.isNotBlank() }) {
            val parts = line.split("|").map { it.trim() }
            if (parts.size < 2) return null
            val action = PlanAction.values()
                .firstOrNull { it.name == parts[0].uppercase() } ?: return null
            val platform = parts.getOrNull(1).orEmpty()
            val param = parts.getOrNull(2).orEmpty()
            if (platform.isNotBlank()) {
                if (!raw.contains(platform, ignoreCase = true)) return null
                platformLabel = platform
                packageName = PlatformRegistry.packageFor(platform)
            }
            when (action) {
                PlanAction.SEARCH -> {
                    if (param.isBlank() || !raw.contains(param, ignoreCase = true)) return null
                    steps += PlanStep(
                        action, platformLabel, packageName, query = param, clause = line
                    )
                }
                PlanAction.COMMENT -> {
                    if (param.isBlank() || !raw.contains(param)) return null
                    steps += PlanStep(
                        action, platformLabel, packageName, content = param, clause = line
                    )
                }
                PlanAction.SEND_MESSAGE -> {
                    // 参数格式 收件人:内容，两者都必须出现在原文，不许编。
                    val recipient = param.substringBefore(":", "").trim()
                    val content = param.substringAfter(":", "").trim()
                    if (recipient.isBlank() || content.isBlank() ||
                        !raw.contains(recipient) || !raw.contains(content)
                    ) return null
                    steps += PlanStep(
                        action, platformLabel, packageName,
                        content = content, recipient = recipient, clause = line
                    )
                }
                PlanAction.OPEN_RESULT -> {
                    val n = param.toIntOrNull() ?: 1
                    steps += PlanStep(
                        action, platformLabel, packageName,
                        resultIndex = n.coerceIn(1, 20), clause = line
                    )
                }
                PlanAction.WAIT -> {
                    val sec = param.toIntOrNull() ?: return null
                    steps += PlanStep(
                        action, platformLabel, packageName,
                        waitSeconds = sec.coerceIn(1, 60), clause = line
                    )
                }
                else -> steps += PlanStep(action, platformLabel, packageName, clause = line)
            }
        }
        return steps.takeIf { it.isNotEmpty() }
    }
}

/**
 * v5.8.4 话题关键词门（不要串台）：从搜索打开视频后，评论前核对
 * 可见标题/文案/话题标签/作者描述里真的含搜索话题。大小写不敏感，
 * GPT 可匹配 ChatGPT/gpt-4 等近变体；证据文案回显给用户。
 */
object TopicKeywordGate {

    data class Result(val matched: Boolean, val evidence: String, val sampleTitle: String)

    fun normalize(text: String): String =
        text.lowercase().replace(Regex("[\\s\\-_#·・,，。:：/]+"), "")

    fun check(topic: String, visibleTexts: List<String>): Result {
        val cleanTopic = topic.trim()
        val sample = visibleTexts
            .map { it.trim() }
            .filter { it.length >= 4 }
            .maxByOrNull { it.length }
            ?.take(60).orEmpty()
        if (cleanTopic.isBlank()) {
            return Result(true, "无话题关键词限制", sample)
        }
        val needle = normalize(cleanTopic)
        val hit = visibleTexts.firstOrNull { text ->
            needle.isNotBlank() && normalize(text).contains(needle)
        }
        return if (hit != null) {
            Result(
                true,
                "话题匹配：期望含「$cleanTopic」，实际文案「${hit.trim().take(60)}」含$cleanTopic",
                sample
            )
        } else {
            Result(
                false,
                "话题不匹配：期望含「$cleanTopic」，实际标题「${sample.ifBlank { "未读到标题" }}」",
                sample
            )
        }
    }
}

/**
 * v5.8.3 说人话：用户看到的消息不报乱码——不出现包名、堆栈、
 * 无法解释的代码；格式固定为哪一步/期望/实际/下一步。
 * 技术细节只进反馈包诊断区（日志保留原文）。
 */
object PlainMessage {

    private val packageNames = mapOf(
        "com.ss.android.ugc.aweme" to "抖音",
        "com.smile.gifmaker" to "快手",
        "com.xingin.xhs" to "小红书",
        "com.bilibili.app.in" to "B站",
        "com.tencent.mm" to "微信",
        "com.tencent.mobileqq" to "QQ",
        "org.telegram.messenger" to "Telegram",
        "com.automation.work" to "本软件",
        "com.baidu.searchbox" to "百度",
        "com.google.android.youtube" to "YouTube",
        "com.zhiliaoapp.musically" to "TikTok",
        "com.twitter.android" to "X/推特"
    )

    fun sanitize(raw: String): String {
        var text = raw.replace("�", "")
        for ((pkg, name) in packageNames) {
            text = text.replace(pkg, name)
        }
        // 其余包名一律换成「目标应用」，不把代码甩给用户。
        text = text.replace(Regex("""\b[a-z][a-z0-9_]*(\.[a-z][a-z0-9_]*){2,}\b"""), "目标应用")
        text = text.replace(Regex("""期望包名=[^，；）)]*"""), "期望打开目标应用")
        text = text.replace(Regex("""layer=\d+"""), "")
        // 长诊断截断：详细候选只进反馈包。
        val diagIndex = text.indexOf("输入发送诊断")
        if (diagIndex > 0) {
            text = text.substring(0, diagIndex).trimEnd('；', '，', ' ') +
                "（详细诊断已放进反馈包，点悬浮窗「反馈给Muse」可发给我）"
        }
        return text.replace(Regex("""\s+"""), " ").trim()
    }

    fun format(step: String, expected: String, actual: String, nextStep: String): String =
        "哪一步：$step；期望：$expected；实际看到：${sanitize(actual)}；下一步：$nextStep"
}

/** v5.8.3 步骤看门狗：每步有界超时，悬浮窗报剩余秒数，不卡死。 */
object StepWatchdog {
    const val TIMEOUT_MS = 90_000L
    const val TICK_MS = 15_000L

    fun remainingSeconds(startedAtMs: Long, nowMs: Long): Int =
        ((TIMEOUT_MS - (nowMs - startedAtMs)).coerceAtLeast(0) / 1000).toInt()

    fun isTimedOut(startedAtMs: Long, nowMs: Long): Boolean =
        nowMs - startedAtMs >= TIMEOUT_MS
}
