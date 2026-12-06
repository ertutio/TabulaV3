package com.tabula.v3.data.intent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 保护优先 + 分类 + 过期判定的单测（#94）。
 *
 * 每个用例都对应路线图第 8 项的一条硬约束。最要紧的是三条：
 * 1. 保护信号压过清理信号；
 * 2. 「截图存得久」不是「已失效」；
 * 3. 证据不足要给「不确定」，不许硬凑。
 */
class IntentRulesTest {

    @Test
    fun keepsProtectedWordSplitAcrossOcrLines() {
        val verdict = IntentRules.classify(
            lines = listOf("内部课", "件仅供学习", "2025-03-01 08:10", "请阅读第三章的说明"),
            savedAtMillis = 0L,
            nowMillis = 1_760_000_000_000L,
            ocrConfidence = .92f
        )
        assertEquals(IntentRecommendation.KEEP, verdict.recommendation)
    }

    @Test
    fun requiresYearAndMatchingStatusSubject() {
        assertEquals(ExpiryState.UNKNOWN, classify("跨年优惠券", "截止时间：1月5日").expiry)
        assertEquals(ExpiryState.UNKNOWN, classify("取件码 8822", "验证码已失效", "请凭取件码取货").expiry)
        assertEquals(ExpiryState.UNKNOWN, classify("取餐码 6621", "已取件").expiry)
        assertEquals(ExpiryState.UNKNOWN, classify("取件码 8822", "验证码截止时间：2026-01-05").expiry)
        assertEquals(ExpiryState.EXPIRED, classify("取件码 8822", "已取件").expiry)
    }

    @Test
    fun preservesExplicitProofAndRecognizesStandaloneEndStatus() {
        assertEquals(IntentRecommendation.KEEP, classify("优惠券已过期", "如果不是本人操作请保留凭证").recommendation)
        assertEquals(IntentRecommendation.RECOMMEND, classify("优惠券已过期", "截图不构成任何购买凭证").recommendation)
        assertEquals(ExpiryState.EXPIRED, classify("分享已失效", "请联系分享者").expiry)
        assertEquals(ExpiryState.EXPIRED, classify("直播已结束", "感谢观看").expiry)
        assertEquals(ExpiryState.UNKNOWN, classify("直播已结束？", "感谢观看").expiry)
    }

    private val now = 1_796_000_000_000L // 2026-11-25 附近，仅用于 ageDays/比较
    private val recent = now - 3 * 86_400_000L
    private val old = now - 40 * 86_400_000L

    private fun classify(
        vararg lines: String,
        savedAt: Long = old,
        confidence: Float = 0.9f,
        retained: Boolean = false,
        aggressive: Boolean = false
    ) = IntentRules.classify(
        lines = lines.toList(),
        savedAtMillis = savedAt,
        nowMillis = now,
        ocrConfidence = confidence,
        retainedOverride = retained,
        aggressive = aggressive
    )

    // ==================== 保护优先 ====================

    @Test
    fun orderScreenshotIsProtected() {
        val verdict = classify("订单详情", "订单号 2024TB0001", "待收货", "实付款 ¥199.00")
        assertEquals(IntentCategory.PROTECTED, verdict.category)
        assertEquals(IntentRecommendation.KEEP, verdict.recommendation)
        assertTrue(verdict.isProtectionExclusion)
    }

    @Test
    fun protectionWinsOverExpiredCouponOnTheSameScreenshot() {
        // 同一张图上既有「限时优惠已结束」也有订单号：必须保住
        val verdict = classify(
            "限时优惠 已结束", "订单详情", "订单号 2024TB0001", "活动已于 2026-11-10 23:59 结束"
        )
        assertEquals(IntentCategory.PROTECTED, verdict.category)
        assertEquals(IntentRecommendation.KEEP, verdict.recommendation)
        assertEquals(ExpiryState.UNKNOWN, verdict.expiry)
    }

    @Test
    fun invoiceTicketCoursewareAreProtected() {
        assertEquals(IntentCategory.PROTECTED, classify("电子发票", "开票金额 ¥88.00").category)
        assertEquals(IntentCategory.PROTECTED, classify("电影票", "座位号 7排8座", "请勿删除").category)
        assertEquals(IntentCategory.PROTECTED, classify("第三章 讲义", "考点：傅里叶变换").category)
    }

    @Test
    fun retainedOverrideBeatsEverything() {
        val verdict = classify("满199减30", "活动已于 2026-11-10 结束", retained = true)
        assertEquals(IntentCategory.PROTECTED, verdict.category)
        assertEquals(IntentRecommendation.KEEP, verdict.recommendation)
        assertTrue(IntentSignal.LONG_TERM in verdict.signals)
    }

    // ==================== 证据不足 ====================

    @Test
    fun emptyTextIsUncertain() {
        val verdict = classify()
        assertEquals(IntentCategory.UNCERTAIN, verdict.category)
        assertEquals(IntentRecommendation.UNCERTAIN, verdict.recommendation)
    }

    @Test
    fun lowConfidenceIsUncertainEvenWithText() {
        val verdict = classify("满199减30", "活动已于 2026-11-10 结束", confidence = 0.2f)
        assertEquals(IntentCategory.UNCERTAIN, verdict.category)
        assertEquals(IntentRecommendation.UNCERTAIN, verdict.recommendation)
    }

    @Test
    fun singleLineOfTextIsUncertain() {
        val verdict = classify("¥199", confidence = 0.9f)
        assertEquals(IntentCategory.UNCERTAIN, verdict.category)
    }

    // ==================== 过期判定 ====================

    @Test
    fun couponWithPastDeadlineIsRecommended() {
        val verdict = classify("满199减30", "活动已于 2026-11-10 23:59 结束")
        assertEquals(IntentCategory.EXPIRED_COUPON, verdict.category)
        assertEquals(IntentRecommendation.RECOMMEND, verdict.recommendation)
        assertEquals(ExpiryState.EXPIRED, verdict.expiry)
        assertTrue(verdict.deadlineMillis != null)
    }

    @Test
    fun couponWithFutureDeadlineIsNotExpired() {
        val verdict = classify("满199减30", "有效期至 2026-12-31")
        assertEquals(IntentCategory.EXPIRED_COUPON, verdict.category)
        assertEquals(ExpiryState.STILL_VALID, verdict.expiry)
        assertEquals(IntentRecommendation.LOWER_PRIORITY, verdict.recommendation)
    }

    @Test
    fun couponWithoutDeadlineIsLowerPriorityNotExpired() {
        val verdict = classify("满199减30", "仅剩2天", "包邮")
        assertEquals(IntentCategory.EXPIRED_COUPON, verdict.category)
        assertEquals(ExpiryState.UNKNOWN, verdict.expiry)
        assertEquals(IntentRecommendation.LOWER_PRIORITY, verdict.recommendation)
        // 理由里不能出现「已失效」
        assertFalse(verdict.reason.contains("已失效"))
    }

    @Test
    fun oldPriceScreenshotStaysLowPriority() {
        val verdict = classify("原价 ¥299", "现价 ¥199", "到手价 ¥179")
        assertEquals(IntentCategory.OLD_PRICE, verdict.category)
        assertEquals(IntentRecommendation.LOWER_PRIORITY, verdict.recommendation)
        assertEquals(ExpiryState.UNKNOWN, verdict.expiry)
    }

    @Test
    fun relativeValidityWithoutBasisIsNotExpired() {
        val verdict = classify("复制链接", "提取码 3f9k", "分享有效期 7 天")
        // 有「有效期 N 天」但没有起算点：不能认定已失效
        assertFalse(verdict.expiry == ExpiryState.EXPIRED)
    }

    @Test
    fun endedNewsLiveIsRecommended() {
        val verdict = classify("直播预告 11月8日 20:00", "本场直播已结束")
        assertEquals(IntentCategory.STALE_NEWS, verdict.category)
        assertEquals(IntentRecommendation.RECOMMEND, verdict.recommendation)
        assertEquals(ExpiryState.EXPIRED, verdict.expiry)
    }

    @Test
    fun longFormArticleIsNotRecommendedJustBecauseItIsOld() {
        val verdict = classify("深度报道：城市里的旧书店", "记者 张三", savedAt = now - 90 * 86_400_000L)
        assertEquals(IntentRecommendation.LOWER_PRIORITY, verdict.recommendation)
        assertFalse(verdict.recommendation == IntentRecommendation.RECOMMEND)
    }

    // ==================== 分享 ====================

    @Test
    fun shareWithExplicitExpiryIsRecommended() {
        val verdict = classify("百度网盘", "复制链接", "提取码已过期", "有效期至 2026-11-01")
        assertEquals(IntentCategory.SHARE, verdict.category)
        assertEquals(IntentRecommendation.RECOMMEND, verdict.recommendation)
    }

    @Test
    fun shareWithoutExpiryEvidenceIsUncertain() {
        val verdict = classify("某视频平台", "复制链接", "扫码观看")
        assertEquals(IntentCategory.SHARE, verdict.category)
        assertEquals(IntentRecommendation.UNCERTAIN, verdict.recommendation)
    }

    // ==================== 临时码 ====================

    @Test
    fun expiredVerificationCodeIsRecommendedAndNeverQuoted() {
        val verdict = classify("【某银行】验证码 123456", "5分钟内有效，请勿转发")
        assertEquals(IntentCategory.TEMP_CODE, verdict.category)
        assertTrue(IntentSignal.VERIFICATION_CODE in verdict.signals)
        assertEquals(IntentRecommendation.RECOMMEND, verdict.recommendation)
        // 理由里不能带码
        assertFalse(verdict.reason.contains("123456"))
    }

    @Test
    fun pickupCodeWithPickedUpStateIsRecommended() {
        val verdict = classify("取件码 8-2-1024", "已取件", "感谢使用")
        assertEquals(IntentCategory.TEMP_CODE, verdict.category)
        assertTrue(IntentSignal.PICKUP_CODE in verdict.signals)
        assertEquals(IntentRecommendation.RECOMMEND, verdict.recommendation)
    }

    @Test
    fun expiredInviteIsRecommended() {
        val verdict = classify("临时邀请码 INV-8842", "有效期至 2026-11-02")
        assertEquals(IntentCategory.TEMP_CODE, verdict.category)
        assertEquals(IntentRecommendation.RECOMMEND, verdict.recommendation)
        assertEquals(ExpiryState.EXPIRED, verdict.expiry)
    }

    // ==================== 活动提醒 ====================

    @Test
    fun endedEventReminderIsRecommended() {
        val verdict = classify("抢票提醒 11月5日 10:00 开售", "已结束")
        assertEquals(IntentCategory.EVENT_REMINDER, verdict.category)
        assertEquals(IntentRecommendation.RECOMMEND, verdict.recommendation)
    }

    @Test
    fun eventWithoutDeadlineAndRecentIsUncertain() {
        val verdict = classify("报名开放中", "点击报名", savedAt = recent)
        assertEquals(IntentCategory.EVENT_REMINDER, verdict.category)
        assertEquals(IntentRecommendation.UNCERTAIN, verdict.recommendation)
    }

    @Test
    fun eventWithoutDeadlineButOldIsLowerPriorityNotRecommended() {
        val verdict = classify("报名开放中", "点击报名", savedAt = old)
        assertEquals(IntentRecommendation.LOWER_PRIORITY, verdict.recommendation)
        assertFalse(verdict.recommendation == IntentRecommendation.RECOMMEND)
    }

    @Test
    fun timestampAndShortChatStayUncertainInBothModes() {
        for (aggressive in listOf(false, true)) {
            val verdict = classify("2026-10-30 07:42", "我到家了", "好，明天见", aggressive = aggressive)
            assertEquals(IntentCategory.UNCERTAIN, verdict.category)
            assertEquals(IntentRecommendation.UNCERTAIN, verdict.recommendation)
            assertEquals(ExpiryState.UNKNOWN, verdict.expiry)
            assertEquals(null, verdict.recheckAtMillis)
        }
    }

    @Test
    fun newsAgeRequiresAnExplicitFlashMasthead() {
        val stamp = "2026-10-30 07:42"
        assertEquals(IntentRecommendation.UNCERTAIN, classify("地铁3号线延长运营时间", stamp).recommendation)
        assertEquals(IntentRecommendation.LOWER_PRIORITY, classify("新闻：会议推送通知", stamp).recommendation)
        assertEquals(IntentRecommendation.RECOMMEND, classify("即时快讯", "地铁3号线延长运营时间", stamp).recommendation)
        assertEquals(IntentRecommendation.UNCERTAIN, classify("微信聊天记录", "即时快讯：我到家了", stamp).recommendation)
        val fresh = classify("即时快讯", "地铁3号线延长运营时间", stamp, savedAt = recent)
        assertEquals(IntentRecommendation.LOWER_PRIORITY, fresh.recommendation)
        assertEquals(recent + 7 * 86_400_000L, fresh.recheckAtMillis)
    }

    @Test
    fun keywordMentionsAndUnrelatedStatusDoNotProveExpiry() {
        val cases = listOf(
            listOf("会议仅剩两分钟", "会议已结束"),
            listOf("这条优惠券已过期了吗", "截图留存"),
            listOf("优惠券", "如遇优惠券已过期，请联系商家"),
            listOf("优惠券", "电影放映已结束"),
            listOf("优惠券", "活动结束", "后续安排待通知"),
            listOf("直播预告", "活动筹备已结束"),
            listOf("新闻报道", "比赛已结束"),
            listOf("HTTPS://example.com/meeting", "会议已结束"),
            listOf("复制链接教程", "链接已失效怎么办"),
            listOf("问卷填写技巧", "讲座已结束"),
            listOf("选举投票结果", "统计已结束"),
            listOf("接收验证码的方法", "5分钟内有效"),
            listOf("验证码 123456", "会议在5分钟内结束"),
            listOf("验证码", "2026-10-30 07:42", "5分钟内有效"),
            listOf("激活码 123456", "验证码已过期"),
            listOf("取件码使用教程", "已取件")
        )
        for (lines in cases) {
            for (aggressive in listOf(false, true)) {
                val verdict = classify(*lines.toTypedArray(), aggressive = aggressive)
                assertFalse(lines.toString(), verdict.recommendation == IntentRecommendation.RECOMMEND)
                assertEquals(lines.toString(), ExpiryState.UNKNOWN, verdict.expiry)
            }
        }
    }

    @Test
    fun realDeadlineIsReadFromItsOwnLineAndFutureDeadlineWins() {
        val cases = listOf(
            listOf("优惠券", "2026-11-01 08:30", "截止时间待定"),
            listOf("活动提醒", "押金退款时间截至 2026-11-01"),
            listOf("网盘分享", "截至 2026-11-01 共有 10 次下载")
        )
        for (lines in cases) {
            val verdict = classify(*lines.toTypedArray())
            assertEquals(lines.toString(), ExpiryState.UNKNOWN, verdict.expiry)
            assertEquals(lines.toString(), null, verdict.deadlineMillis)
        }
        val past = classify("满199减30", "发布于 2026-11-01 09:00", "活动截止 2026-11-12")
        assertEquals(IntentRecommendation.RECOMMEND, past.recommendation)
        assertTrue(past.reason.contains("2026-11-12"))
        val future = classify("优惠券", "活动截止 2026-11-12", "有效期至 2026-12-31", "活动已结束")
        assertEquals(ExpiryState.STILL_VALID, future.expiry)
        assertEquals(IntentRecommendation.LOWER_PRIORITY, future.recommendation)
    }

    @Test
    fun codeValidityUpperBoundCannotProveStillValid() {
        val verdict = classify("验证码 123456", "5分钟内有效", savedAt = now - 60_000)
        assertEquals(ExpiryState.UNKNOWN, verdict.expiry)
        assertEquals(IntentRecommendation.LOWER_PRIORITY, verdict.recommendation)
        assertEquals(null, verdict.deadlineMillis)
    }

    @Test
    fun negationOnlySuppressesProtectionWithinItsOwnClause() {
        val coupon = classify("优惠券已过期", "截图不构成任何购买凭证")
        assertEquals(IntentRecommendation.RECOMMEND, coupon.recommendation)
        val protectedCases = listOf(
            listOf("限时优惠已结束", "购票须知：这不是优惠券，电影票"),
            listOf("限时优惠已结束", "不是折扣", "发票明细"),
            listOf("限时优惠已结束", "8 排 12 座"),
            listOf("限时优惠已结束", "A·x = λ·x"),
            listOf("限时优惠已结束", "TB202411250001"),
            listOf("限时优惠已结束", "已加入长期保留")
        )
        for (lines in protectedCases) {
            val verdict = classify(*lines.toTypedArray(), aggressive = true)
            assertEquals(lines.toString(), IntentRecommendation.KEEP, verdict.recommendation)
            assertTrue(lines.toString(), verdict.isProtectionExclusion)
        }
    }

    @Test
    fun aggressiveModeOnlyPromotesStructuredHistoryComparison() {
        val comparison = arrayOf("历史价格对比", "历史低价 ¥199", "当前价格 ¥259")
        assertEquals(IntentRecommendation.LOWER_PRIORITY, classify(*comparison).recommendation)
        val promoted = classify(*comparison, aggressive = true)
        assertEquals(IntentCategory.OLD_PRICE, promoted.category)
        assertEquals(IntentRecommendation.RECOMMEND, promoted.recommendation)
        assertEquals(ExpiryState.UNKNOWN, promoted.expiry)
        assertEquals(IntentRecommendation.LOWER_PRIORITY, classify("价格走势", "现价 ¥199", aggressive = true).recommendation)
        assertEquals(IntentRecommendation.LOWER_PRIORITY, classify("历史价格对比", "现价 ¥199", "当前价格 ¥259", aggressive = true).recommendation)
        assertEquals(IntentRecommendation.KEEP, classify(*comparison, "订单详情", aggressive = true).recommendation)
        assertEquals(IntentRecommendation.KEEP, classify(*comparison, retained = true, aggressive = true).recommendation)
        assertEquals(IntentRecommendation.UNCERTAIN, classify(*comparison, confidence = 0.2f, aggressive = true).recommendation)
    }

    // ==================== 理由脱敏 ====================

    @Test
    fun reasonNeverContainsCodesOrLinks() {
        val verdict = classify(
            "取件码 8-2-1024", "取餐码 6621", "https://example.com/abc", "手机号 13800000000"
        )
        listOf("8-2-1024", "6621", "example.com", "13800000000").forEach {
            assertFalse("理由不应包含 $it", verdict.reason.contains(it))
        }
    }
}
