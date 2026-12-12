package com.tabula.v3.data.intent

import java.util.TimeZone

/**
 * 本地规则引擎：先保护、再分类、最后判定过期（路线图第 8 项 / #94）。
 *
 * 判定顺序固定，测试逐条钉住：
 * 1. **保护**：票务、订单、交易凭证、发票、课件、长期保留标记。
 *    命中即排除——即使同一张图上还有「限时优惠已结束」这类清理信号。
 * 2. **文字可用性**：OCR 没读出可用文字 / 置信度过低 → 不确定，不进优先批次。
 * 3. **分类**（按优先级，先命中先算）：
 *    临时码 → 优惠 → 分享 → 活动提醒 → 时效新闻 → 旧比价。
 *    类别的先后不是猜的：`提取码` 只属于分享，`验证码/取件码` 只属于临时码，
 *    `直播预告` 属于新闻而不是活动，否则同一张图会被反复改判。
 * 4. **过期判定**：只有「可核对的截止时间」且已过，或图上明确写「已结束/已过期」，
 *    才算 [ExpiryState.EXPIRED]。**截图存得久不是过期证据**；只有相对有效期而没有
 *    可靠起算点时一律 [ExpiryState.UNKNOWN]。
 *    唯一的例外是**短期临时码**（见 [SHORT_LIVED_WINDOW_MS]）：它不声称「某时刻过期」，
 *    只说「这种码本来只在很短时间有用，而截图已经存了很久」。
 *
 * 本类不产生副作用，不读图片：输入 OCR 行 + 存入时间，输出 [IntentVerdict]。
 */
object IntentRules {

    /** 规则版本：规则改动必须 +1，缓存据此失效（见 [IntentVerdictCache]）。 */
    const val RULES_VERSION = 4

    // v3 recorded the same evidence and deadline. Its only incompatible decision was
    // recommending a still-valid coupon. Adapt that one decision on read, never the OCR.
    internal fun canReuseEvidence(version: Int): Boolean =
        version == RULES_VERSION || (RULES_VERSION == 4 && version == 3)

    /** 低于这个置信度按「读不清」处理，不进优先批次。 */
    const val MIN_OCR_CONFIDENCE = 0.45f

    /** 少于这么多行文字、并且总字数也不够时，按「证据不足」处理。 */
    const val MIN_TEXT_LINES = 2

    /** 单行截图（短信、验证码）至少要这么多个字才算有效证据。 */
    const val MIN_TEXT_CHARS = 8

    /** 即时快讯需要存够这么多天，才当作「内容已经过期」。 */
    const val EPHEMERAL_NEWS_STALE_DAYS = 7
    private const val MILLIS_PER_DAY = 86_400_000L

    /** 短期临时码的窗口：图上写的有效期不超过这么久，才算「短期」。 */
    const val SHORT_LIVED_WINDOW_MS = 24 * 3_600_000L


    // ==================== 保护规则 ====================

    /** 关键词保护。命中即排除。 */
    private val PROTECTION_KEYWORDS: List<Pair<IntentSignal, List<String>>> = listOf(
        IntentSignal.ORDER to listOf(
            "订单详情", "订单号", "我的订单", "待收货", "待发货", "已签收", "退款",
            "售后", "实付款", "实付", "支付成功", "交易成功", "购买须知"
        ),
        IntentSignal.INVOICE to listOf(
            "发票", "开票", "电子发票", "报销", "凭证", "收据", "税号", "金额明细"
        ),
        IntentSignal.TICKET to listOf(
            "车票", "机票", "登机牌", "电影票", "演出票", "座位号", "检票", "乘车人",
            "车厢", "取票号", "请勿删除", "入场码"
        ),
        IntentSignal.COURSEWARE to listOf(
            "课件", "讲义", "习题", "考点", "复习提纲", "读书笔记", "课程笔记"
        ),
        IntentSignal.LONG_TERM to listOf(
            "长期保留", "已加入长期保留", "不再提示清理"
        )
    )

    /** 正则保护：章节标题、公式、座位号这类结构化痕迹。 */
    private val PROTECTION_PATTERNS: List<Pair<IntentSignal, Regex>> = listOf(
        IntentSignal.COURSEWARE to Regex("""第\s*[0-9一二三四五六七八九十]+\s*[章节讲]"""),
        IntentSignal.COURSEWARE to Regex("""[=＝]\s*[A-Za-zλμσπ√∑∫]"""),
        IntentSignal.TICKET to Regex("""\d{1,2}\s*排\s*\d{1,3}\s*[座号]"""),
        IntentSignal.TICKET to Regex("""\d{2}\s*车\s*\d{1,3}[A-F]?\s*号"""),
        IntentSignal.ORDER to Regex("""(?i)\b[A-Z]{2,4}\d{10,}\b""")
    )

    // ==================== 分类规则 ====================

    /** 关键词分类。**顺序即优先级**。 */
    private val CATEGORY_KEYWORDS: List<Pair<IntentCategory, List<String>>> = listOf(
        IntentCategory.TEMP_CODE to listOf(
            "验证码", "校验码", "动态码", "取件码", "取餐码", "取货码", "邀请码",
            "兑换码", "激活码", "口令", "临时码", "验证短信"
        ),
        IntentCategory.EXPIRED_COUPON to listOf(
            "优惠券", "券后", "立减", "秒杀", "限时", "折扣", "特价", "包邮",
            "补贴", "仅剩", "活动价", "满减"
        ),
        IntentCategory.SHARE to listOf(
            "复制链接", "扫码观看", "扫码查看", "提取码", "网盘", "文件中转",
            "转存", "分享链接", "链接已", "小程序"
        ),
        IntentCategory.EVENT_REMINDER to listOf(
            "报名", "预约", "抢票", "开售", "开抢", "投票", "问卷", "活动提醒",
            "签到", "抽签", "预约成功", "开奖"
        ),
        IntentCategory.STALE_NEWS to listOf(
            "快讯", "新闻", "头条", "资讯", "报道", "发布会", "直播预告", "开播",
            "热点", "深度阅读", "杂志"
        )
    )

    /** 正则分类：`满199减30`、`5折`、`24:00 截止` 这类形态。 */
    private val CATEGORY_PATTERNS: List<Triple<IntentCategory, Regex, IntentSignal?>> = listOf(
        Triple(IntentCategory.EXPIRED_COUPON, Regex("""满\s*\d+\s*减\s*\d+"""), IntentSignal.COUPON),
        Triple(IntentCategory.EXPIRED_COUPON, Regex("""\d(\.\d)?\s*折"""), IntentSignal.COUPON),
        Triple(IntentCategory.TEMP_CODE, Regex("""验证码\s*[:：]?\s*\d{4,8}"""), IntentSignal.VERIFICATION_CODE),
        Triple(IntentCategory.TEMP_CODE, Regex("""取[件餐货]码\s*[:：]?\s*[\d-]{4,}"""), IntentSignal.PICKUP_CODE),
        Triple(IntentCategory.SHARE, Regex("""(?i)https?://|www\."""), IntentSignal.LINK),
        Triple(IntentCategory.EXPIRED_COUPON, Regex("""(?:今日|今天)?\s*\d{1,2}\s*[:：]\s*\d{2}\s*截止"""), IntentSignal.EXPIRY_DATE)
    )

    /** 长文/资料/收藏型信号：出现即不因「日期旧」上榜。 */
    private val EVERGREEN_HINTS = listOf(
        "深度阅读", "读书笔记", "课程笔记", "收藏", "资料", "长文", "原文",
        "杂志", "专栏", "专栏作者", "参考文献"
    )

    /** 旧比价的弱信号：只有价格，没有截止时间。 */
    private val OLD_PRICE_HINTS = listOf(
        "价格", "原价", "现价", "到手价", "比价", "历史低价", "走势", "历史价格"
    )

    // 类别词只决定“像什么”。推荐清理还需要状态行、截止行或独立的版面标记。
    private val COUPON_MARKER = Regex("""优惠券|限时(?:优惠|秒杀|抢购)|满\d+减\d+|(?:立减|券后)\d+|[1-9](?:\.\d)?折""")
    private val SHARE_MARKER = Regex("""网盘|提取码|文件中转|分享链接|链接已(?:过期|失效)""")
    private val VERIFICATION_TOKEN = Regex("""(?:验证码|校验码|动态码)[:：]?[0-9]{4,8}(?!\d)""")
    private val PICKUP_TOKEN = Regex("""取[件餐货]码[:：]?\d[\d-]{3,}(?![\d-])""")
    private val INVITE_TOKEN = Regex("""(?:邀请码|临时码)[:：]?[a-zA-Z0-9-]{4,}""")
    private val LIVE_MARKER = Regex("""^(?:直播预告|本场直播|回到直播间|直播已结束)""")
    private val EVENT_MARKER = Regex("""抢票提醒|^活动提醒|(?:报名|预约|投票|问卷)(?:截止|提醒|已结束|已截止)|^群投票[:：]|^问卷[:：]|(?:\d{1,2}[:：]\d{2})开售$""")
    private val FLASH_MASTHEAD = Regex("""(?:今日|最新|即时|财经|滚动|早间|晚间|新闻)?快讯(?:[:：].{2,48})?""")
    private val CHAT_MARKER = Regex("""聊天记录|搜索聊天内容|与.{1,24}的聊天""")
    private const val PRICE_VALUE = """[:：]?[¥￥]\d+(?:\.\d{1,2})?"""
    private val HISTORICAL_PRICE = Regex("""(?:历史低价|历史价格|当时价格)$PRICE_VALUE""")
    private val CURRENT_PRICE = Regex("""(?:当前价格|现价|到手价)$PRICE_VALUE""")
    private val WHITESPACE = Regex("""\s+""")
    private val CLAUSE_SEPARATOR = Regex("""[。！？!?；;，,]""")

    private const val DATE_VALUE = """(?:20\d{2}[-/.年]\d{1,2}[-/.月]\d{1,2}日?|\d{1,2}月\d{1,2}日)(?:\s*(?:[01]?\d|2[0-3])[:：][0-5]\d)?"""
    private const val DEADLINE_LABEL = """(?:截止(?:时间)?|有效期(?:至|到)?|到期时间|结束时间)"""
    private val DEADLINE_SUBJECT = mapOf(
        IntentCategory.EXPIRED_COUPON to "活动|优惠券|优惠|秒杀",
        IntentCategory.SHARE to "分享|链接|提取码|文件中转",
        IntentCategory.TEMP_CODE to "验证码|校验码|动态码|取件码|取餐码|取货码|邀请码|临时码",
        IntentCategory.EVENT_REMINDER to "报名|预约|活动|投票|问卷",
        IntentCategory.STALE_NEWS to "直播|本场直播"
    )
    private val DEADLINE_LINES = DEADLINE_SUBJECT.mapValues { (_, subject) ->
        Regex("""(?:(?:$subject)\s*)?$DEADLINE_LABEL\s*[:：]?\s*$DATE_VALUE|(?:$subject)\s*已?于\s*$DATE_VALUE\s*(?:结束|截止|失效|到期)""")
    }
    // 独立的系统状态行才作为证据。问句、将来时和叙述中的同一段字不命中。
    private val CODE_SUBJECT = Regex("""验证码|校验码|动态码|邀请码|临时码|取件码|取餐码|取货码""")
    private val EXPLICIT_YEAR = Regex("""20\d{2}[-/.年]""")
    private val ENDED_LINES = mapOf(
        IntentCategory.EXPIRED_COUPON to Regex("""(?:(?:限时)?优惠券?|活动|秒杀)?已(?:结束|过期|失效|截止|核销)"""),
        IntentCategory.SHARE to Regex("""(?:网盘分享|分享链接|分享|链接|提取码)已(?:过期|失效|关闭)"""),
        IntentCategory.TEMP_CODE to Regex("""(?:(?:验证码|校验码|动态码|邀请码|临时码|取件码|取餐码|取货码)已(?:过期|失效)|已取件|已取餐)"""),
        IntentCategory.EVENT_REMINDER to Regex("""(?:抢票|报名|预约|活动|投票|问卷)?已(?:结束|截止|停止|关闭|售罄)"""),
        IntentCategory.STALE_NEWS to Regex("""(?:本场(?:直播)?|直播)已结束""")
    )
    private val CODE_VALIDITY = Regex("""(?:有效期[:：]?\d{1,3}(?:分钟|小时|天)|\d{1,3}(?:分钟|小时|天)(?:内有效|后(?:过期|失效)))""")

    /**
     * 对一张图做判定。
     *
     * @param lines OCR 出的文本行（原始；本方法不保留）
     * @param savedAtMillis 截图存入时间；只用于「短期临时码」与展示，不当作有效期起算点
     * @param nowMillis 当前时间，测试可注入
     * @param ocrConfidence 0~1；低于 [MIN_OCR_CONFIDENCE] 视为读不清
     * @param retainedOverride 调用方的长期保留标记，命中即保护
     * @param aggressive 将有明确历史比价结构的低优先级项提前展示
     */
    fun classify(
        lines: List<String>,
        savedAtMillis: Long,
        nowMillis: Long,
        ocrConfidence: Float,
        timeZone: TimeZone = TimeZone.getDefault(),
        retainedOverride: Boolean = false,
        aggressive: Boolean = false
    ): IntentVerdict {
        val text = lines.joinToString("\n")
        val compact = text.replace(WHITESPACE, "")
        val evidenceLines = lines.map { it.replace(WHITESPACE, "").trimEnd('。', '！', '!') }
        val protectionClauses = evidenceLines.flatMap { it.split(CLAUSE_SEPARATOR) }
        val matched = mutableSetOf<IntentSignal>()

        // ---------- 1. 保护优先 ----------
        if (retainedOverride) {
            matched += IntentSignal.LONG_TERM
            return protectedVerdict("你已把这张设为长期保留", matched, ocrConfidence)
        }
        PROTECTION_KEYWORDS.forEach { (signal, words) ->
            if (words.any { word ->
                    protectionClauses.any { protectedHit(it, word) } ||
                        evidenceLines.zipWithNext().any { (left, right) ->
                            // Repair only a word split by OCR at a line break. Do not carry negation
                            // from the previous line over to an unrelated word on the next line.
                            (1 until word.length).any { split ->
                                left.endsWith(word.substring(0, split)) &&
                                    right.startsWith(word.substring(split)) && protectedHit(left + right, word)
                            }
                        }
                }) matched += signal
        }
        PROTECTION_PATTERNS.forEach { (signal, regex) ->
            if (regex.containsMatchIn(text)) matched += signal
        }
        if (matched.any { it in PROTECTION_SIGNALS }) {
            return protectedVerdict(protectionReason(matched), matched, ocrConfidence)
        }

        // ---------- 2. 文字可用性 ----------
        // 短信/验证码截图常常只有一行，所以门槛是「行数」与「总字数」两个条件都太弱才算读不清。
        val nonBlank = lines.count { it.isNotBlank() }
        val totalChars = compact.length
        val tooThin = nonBlank == 0 || (nonBlank < MIN_TEXT_LINES && totalChars < MIN_TEXT_CHARS)
        if (tooThin || ocrConfidence < MIN_OCR_CONFIDENCE) {
            return IntentVerdict(
                category = IntentCategory.UNCERTAIN,
                recommendation = IntentRecommendation.UNCERTAIN,
                expiry = ExpiryState.UNKNOWN,
                reason = if (lines.none { it.isNotBlank() }) "没有读出可用文字" else "文字太少或太模糊",
                signals = matched,
                ocrConfidence = ocrConfidence
            )
        }

        // ---------- 3. 分类 ----------
        var category = IntentCategory.UNCERTAIN
        run {
            for ((candidate, words) in CATEGORY_KEYWORDS) {
                if (words.any { compact.contains(it, ignoreCase = true) }) {
                    category = candidate
                    return@run
                }
            }
            for ((candidate, regex, signal) in CATEGORY_PATTERNS) {
                if (regex.containsMatchIn(text)) {
                    category = candidate
                    if (signal != null) matched += signal
                    return@run
                }
            }
            if (evidenceLines.any { ENDED_LINES.getValue(IntentCategory.SHARE).matches(it) }) {
                category = IntentCategory.SHARE
            } else if (evidenceLines.any { ENDED_LINES.getValue(IntentCategory.STALE_NEWS).matches(it) }) {
                category = IntentCategory.STALE_NEWS
            } else if (OLD_PRICE_HINTS.any { compact.contains(it) }) category = IntentCategory.OLD_PRICE
        }

        // 长文/资料/收藏型不因日期旧上榜。
        if ((category == IntentCategory.STALE_NEWS && EVERGREEN_HINTS.any { compact.contains(it) }) ||
            evidenceLines.any { it.startsWith("深度阅读") || it == "参考文献" }
        ) {
            category = IntentCategory.EVERGREEN
        } else if (evidenceLines.any { CHAT_MARKER.containsMatchIn(it) }) {
            category = IntentCategory.UNCERTAIN
        }

        // ---------- 4. 过期 / 有效性 ----------
        val verification = evidenceLines.any { VERIFICATION_TOKEN.containsMatchIn(it) }
        val pickup = evidenceLines.any { PICKUP_TOKEN.containsMatchIn(it) }
        val specificEvidence = when (category) {
            IntentCategory.EXPIRED_COUPON -> COUPON_MARKER.containsMatchIn(compact)
            IntentCategory.STALE_NEWS -> evidenceLines.any { LIVE_MARKER.containsMatchIn(it) }
            IntentCategory.SHARE -> SHARE_MARKER.containsMatchIn(compact) ||
                evidenceLines.any { ENDED_LINES.getValue(IntentCategory.SHARE).matches(it) }
            IntentCategory.TEMP_CODE -> verification || pickup || evidenceLines.any { INVITE_TOKEN.containsMatchIn(it) }
            IntentCategory.EVENT_REMINDER -> evidenceLines.any { EVENT_MARKER.containsMatchIn(it) }
            else -> false
        }
        val tokenSubjects = evidenceLines.flatMap { line ->
            listOf(VERIFICATION_TOKEN, PICKUP_TOKEN, INVITE_TOKEN).flatMap { pattern ->
                pattern.findAll(line).mapNotNull { CODE_SUBJECT.find(it.value)?.value }.toList()
            }
        }.toSet()
        val endedWording = specificEvidence && evidenceLines.any { line ->
            ENDED_LINES[category]?.matches(line) == true &&
                (category != IntentCategory.TEMP_CODE || when (line) {
                    "已取件" -> "取件码" in tokenSubjects || "取货码" in tokenSubjects
                    "已取餐" -> "取餐码" in tokenSubjects
                    else -> CODE_SUBJECT.find(line)?.value in tokenSubjects
                })
        }
        if (text.contains("提取码")) matched += IntentSignal.EXTRACT_CODE
        if (text.contains("验证码")) matched += IntentSignal.VERIFICATION_CODE
        if (text.contains("取件码") || text.contains("取餐码")) matched += IntentSignal.PICKUP_CODE
        if (Regex("""(?i)https?://|www\.|\.(?:com|cn|net)""").containsMatchIn(text)) {
            matched += IntentSignal.LINK
        }
        when (category) {
            IntentCategory.EXPIRED_COUPON -> matched += IntentSignal.COUPON
            IntentCategory.OLD_PRICE -> matched += IntentSignal.OLD_PRICE
            IntentCategory.STALE_NEWS -> matched += IntentSignal.NEWS
            IntentCategory.SHARE -> matched += IntentSignal.SHARE
            IntentCategory.EVENT_REMINDER -> matched += IntentSignal.EVENT
            else -> Unit
        }

        val referenceYear = referenceYear(nowMillis, timeZone)
        val deadlinePattern = DEADLINE_LINES[category]
        val absolute = if (specificEvidence && deadlinePattern != null) {
            // 只从有明确截止语义的同一行读日期，跳过其他发布时间和消息时间戳。
            lines.asSequence()
                .map { it.trim().trimEnd('。', '！', '!') }
                .filter { deadlinePattern.matches(it) && EXPLICIT_YEAR.containsMatchIn(it) }
                .filter { line ->
                    if (category != IntentCategory.TEMP_CODE) true
                    else CODE_SUBJECT.find(line)?.value?.let { it in tokenSubjects } ?: (tokenSubjects.size == 1)
                }
                .mapNotNull { IntentDateExtractor.findAbsoluteDate(it, referenceYear) }
                .maxByOrNull { IntentDateExtractor.toMillis(it, timeZone) }
        } else {
            null
        }
        val relative = IntentDateExtractor.findRelativeDeadline(text)
        val shortLived = relative != null && relativeSpanMillis(relative) <= SHORT_LIVED_WINDOW_MS

        var deadlineMillis: Long? = null
        var expiry = ExpiryState.UNKNOWN
        var dateNote: String? = null
        if (absolute != null) {
            deadlineMillis = IntentDateExtractor.toMillis(absolute, timeZone)
            expiry = if (deadlineMillis <= nowMillis) ExpiryState.EXPIRED else ExpiryState.STILL_VALID
            matched += IntentSignal.EXPIRY_DATE
            dateNote = if (expiry == ExpiryState.EXPIRED) {
                "图上写着截止 ${absolute.source}"
            } else {
                "图上写着截止 ${absolute.source}，还没到"
            }
        } else if (relative != null) {
            matched += IntentSignal.DEADLINE_RELATIVE
            // 只有带数值的验证码/取件码和明确的短时有效期，才可用存入时间作上界。
            val validity = evidenceLines.flatMap { it.split(CLAUSE_SEPARATOR) }.firstOrNull {
                CODE_VALIDITY.matches(it)
            }
            val codeSpan = validity?.let { IntentDateExtractor.findRelativeDeadline(it) }
                ?.let { relativeSpanMillis(it) }
            if (category == IntentCategory.TEMP_CODE && tokenSubjects.size == 1 && (verification || pickup) &&
                codeSpan != null && codeSpan <= SHORT_LIVED_WINDOW_MS &&
                savedAtMillis in 1..nowMillis && nowMillis - savedAtMillis >= codeSpan
            ) {
                deadlineMillis = savedAtMillis + codeSpan
                expiry = ExpiryState.EXPIRED
                dateNote = "截图存入已超过图中临时码的有效时限"
            }
        }

        if (endedWording && expiry == ExpiryState.UNKNOWN) {
            matched += IntentSignal.ENDED
            expiry = ExpiryState.EXPIRED
            dateNote = "图上明确写着已结束或已失效"
        }

        // 纯时间戳加短文字没有新闻来源；任意行中的“通知/推送”也不足以证明。
        val ephemeral = evidenceLines.any { FLASH_MASTHEAD.matches(it) }
        val structuredHistory = aggressive && category == IntentCategory.OLD_PRICE &&
            evidenceLines.any { it == "历史价格对比" || it == "历史比价" } &&
            evidenceLines.any { HISTORICAL_PRICE.matches(it) } &&
            evidenceLines.any { CURRENT_PRICE.matches(it) }
        val (recommendation, reason) = decide(
            category, expiry, matched, dateNote, savedAtMillis, nowMillis, shortLived, ephemeral,
            structuredHistory
        )
        val recheckAtMillis = if (category == IntentCategory.STALE_NEWS && ephemeral &&
            recommendation == IntentRecommendation.LOWER_PRIORITY && savedAtMillis in 1..nowMillis
        ) {
            (savedAtMillis + EPHEMERAL_NEWS_STALE_DAYS * MILLIS_PER_DAY).takeIf { it > nowMillis }
        } else {
            null
        }
        return finish(category, recommendation, expiry, matched, reason, ocrConfidence, deadlineMillis, recheckAtMillis)
    }

    private fun finish(
        category: IntentCategory,
        recommendation: IntentRecommendation,
        expiry: ExpiryState,
        signals: Set<IntentSignal>,
        reason: String,
        ocrConfidence: Float,
        deadlineMillis: Long?,
        recheckAtMillis: Long?
    ) = IntentVerdict(
        category = category,
        recommendation = recommendation,
        expiry = expiry,
        reason = IntentTextSanitizer.sanitizeReason(reason),
        signals = signals,
        ocrConfidence = ocrConfidence,
        deadlineMillis = deadlineMillis,
        recheckAtMillis = recheckAtMillis
    )

    private fun protectedVerdict(
        reason: String,
        signals: Set<IntentSignal>,
        ocrConfidence: Float
    ) = IntentVerdict(
        category = IntentCategory.PROTECTED,
        recommendation = IntentRecommendation.KEEP,
        expiry = ExpiryState.UNKNOWN,
        reason = reason,
        signals = signals,
        ocrConfidence = ocrConfidence
    )

    private fun protectionReason(signals: Set<IntentSignal>): String = when {
        IntentSignal.TICKET in signals -> "票券/凭证类，先保留"
        IntentSignal.ORDER in signals -> "订单或交易记录，先保留"
        IntentSignal.INVOICE in signals -> "发票/报销凭证，先保留"
        IntentSignal.COURSEWARE in signals -> "课件/资料，先保留"
        IntentSignal.LONG_TERM in signals -> "已标记长期保留，先保留"
        else -> "命中保护规则，先保留"
    }

    private fun decide(
        category: IntentCategory,
        expiry: ExpiryState,
        signals: Set<IntentSignal>,
        dateNote: String?,
        savedAtMillis: Long,
        nowMillis: Long,
        shortLived: Boolean,
        ephemeral: Boolean,
        structuredHistory: Boolean
    ): Pair<IntentRecommendation, String> {
        val ageDays = if (savedAtMillis > 0) ((nowMillis - savedAtMillis) / MILLIS_PER_DAY).toInt() else -1
        return when (category) {
            IntentCategory.EXPIRED_COUPON -> when (expiry) {
                ExpiryState.EXPIRED -> IntentRecommendation.RECOMMEND to
                    (dateNote ?: "优惠已过截止时间")
                ExpiryState.STILL_VALID -> IntentRecommendation.KEEP to
                    (dateNote ?: "优惠还没到期")
                ExpiryState.UNKNOWN -> IntentRecommendation.LOWER_PRIORITY to
                    "优惠截图，但没写可核对的截止时间"
            }
            IntentCategory.OLD_PRICE -> if (structuredHistory) {
                IntentRecommendation.RECOMMEND to "历史比价记录，可优先检查"
            } else {
                IntentRecommendation.LOWER_PRIORITY to "旧比价截图，没有截止时间"
            }
            IntentCategory.STALE_NEWS -> when {
                expiry == ExpiryState.EXPIRED -> IntentRecommendation.RECOMMEND to
                    (dateNote ?: "已结束的时效内容")
                // 「旧即时快讯」是路线图明确允许的候选：它本身就是一次性推送，
                // 内容只在当天有用。这里说的是「快讯类已过期」，
                // **不是**把任意新闻的日期当失效时间。
                ephemeral && expiry == ExpiryState.UNKNOWN && ageDays >= EPHEMERAL_NEWS_STALE_DAYS ->
                    IntentRecommendation.RECOMMEND to "即时快讯类，只在当天有用（截图已存 $ageDays 天）"
                else -> IntentRecommendation.LOWER_PRIORITY to
                    "新闻/资讯类，日期旧不等于失效"
            }
            IntentCategory.SHARE -> when {
                expiry == ExpiryState.EXPIRED ->
                    IntentRecommendation.RECOMMEND to (dateNote ?: "分享已失效")
                else -> IntentRecommendation.UNCERTAIN to "只有分享页，没有失效证据"
            }
            IntentCategory.TEMP_CODE -> when {
                expiry == ExpiryState.EXPIRED -> IntentRecommendation.RECOMMEND to
                    (dateNote ?: "临时码已过有效期")
                // 短期临时码但缺少可用起算点（没有存入时间，或存入时间在未来）：
                // 停在低优先级，不声称已失效。
                shortLived -> IntentRecommendation.LOWER_PRIORITY to
                    "临时码只在很短时间有效，但没有可核对的起算时间"
                signals.contains(IntentSignal.PICKUP_CODE) ->
                    IntentRecommendation.LOWER_PRIORITY to "取件码，多半只在当时有用"
                signals.contains(IntentSignal.VERIFICATION_CODE) ->
                    IntentRecommendation.LOWER_PRIORITY to "验证码，只在当时有用"
                else -> IntentRecommendation.LOWER_PRIORITY to "临时码/邀请码"
            }
            IntentCategory.EVENT_REMINDER -> when {
                expiry == ExpiryState.EXPIRED -> IntentRecommendation.RECOMMEND to
                    (dateNote ?: "活动提醒已结束")
                expiry == ExpiryState.UNKNOWN && ageDays >= 14 -> IntentRecommendation.LOWER_PRIORITY to "活动提醒，但没写明确截止时间"
                else -> IntentRecommendation.UNCERTAIN to "活动提醒，还没有可靠时间依据"
            }
            IntentCategory.EVERGREEN ->
                IntentRecommendation.KEEP to "长文或资料型内容，不因日期旧就建议清理"
            IntentCategory.UNCERTAIN, IntentCategory.PROTECTED ->
                IntentRecommendation.UNCERTAIN to "看不出明显类型"
        }
    }

    private fun relativeSpanMillis(relative: IntentDateExtractor.RelativeDeadline): Long =
        when (relative.unit) {
            IntentDateExtractor.RelativeDeadline.Unit.MINUTE -> relative.amount * 60_000L
            IntentDateExtractor.RelativeDeadline.Unit.HOUR -> relative.amount * 3_600_000L
            IntentDateExtractor.RelativeDeadline.Unit.DAY -> relative.amount * 86_400_000L
        }

    /** 否定语境：出现在保护词之前，就认为这次命中不算。 */
    private val NEGATION_WORDS = listOf("不构成", "不视为", "不作为", "不是", "并非", "不作为凭证")

    /** 否定词往前看多少个字符（够跨过「截图不构成任何购买」这类短语）。 */
    private const val NEGATION_WINDOW = 10
    private val NEGATED_PROOF_SUFFIX = Regex("""(?:任何)?(?:购买|付款|报销|有效)""")

    /**
     * 保护词是否真的命中（排除否定语境）。
     *
     * 为什么需要：真实 OCR 会把促销页的免责声明读进来，例如
     * 「截图**不构成**任何购买凭证」。若「凭证」无脑命中，整张优惠截图会被当成
     * 报销凭证保护起来——方向安全（不误删），但会让功能明显变钝。
     * 这里对「不构成 / 不视为 / 不是 / 并非」等否定词做就近排除。
     */
    private fun protectedHit(text: String, word: String): Boolean {
        var from = 0
        while (true) {
            val at = text.indexOf(word, from)
            if (at < 0) return false
            val windowStart = (at - NEGATION_WINDOW).coerceAtLeast(0)
            val window = text.substring(windowStart, at)
            val negated = NEGATION_WORDS.any { window.endsWith(it) || NEGATED_PROOF_SUFFIX.matches(window.substringAfterLast(it, "\n")) }
            if (!negated) return true
            from = at + word.length
        }
    }

    private val PROTECTION_SIGNALS = setOf(
        IntentSignal.ORDER, IntentSignal.INVOICE, IntentSignal.TICKET,
        IntentSignal.COURSEWARE, IntentSignal.LONG_TERM
    )

    private fun referenceYear(nowMillis: Long, timeZone: TimeZone): Int =
        java.util.Calendar.getInstance(timeZone).apply { timeInMillis = nowMillis }
            .get(java.util.Calendar.YEAR)
}
