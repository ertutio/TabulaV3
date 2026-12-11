package com.tabula.v3.ui.screens

import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import coil.compose.AsyncImage
import com.tabula.v3.data.intent.IntentAssistService
import com.tabula.v3.data.intent.IntentBatch
import com.tabula.v3.data.intent.IntentBatchProgress
import com.tabula.v3.data.intent.IntentCandidate
import com.tabula.v3.data.intent.IntentCategory
import com.tabula.v3.data.intent.IntentRecommendation
import com.tabula.v3.data.preferences.SwipeStyle
import com.tabula.v3.ui.components.SourceRect
import com.tabula.v3.ui.components.ViewerOverlay
import com.tabula.v3.ui.components.ViewerState
import com.tabula.v3.ui.theme.LocalIsDarkTheme
import com.tabula.v3.di.CoilSetup
import com.tabula.v3.ui.util.HapticFeedback

/**
 * 「按整理目的凑一批图」（路线图第 8 项 / #94）。
 *
 * 这一页只做一件事：把暂存清理范围里**最可能愿意清**的图片排在前面，并说清楚为什么。
 * 三条不可越过的边界都体现在界面上：
 * 1. **不自动删**：勾选与「移入回收站」完全复用暂存清理的确认链路（仍走回收站，可撤销）；
 * 2. **保护类不出现**：被保护规则排除的图片不进列表，只在页脚显示张数；
 * 3. **不硬凑**：高置信不够时页脚如实写「只找到 N 张」，不拿低置信项填满。
 *
 * 理由文案由 [com.tabula.v3.data.intent.IntentTextSanitizer] 脱敏，界面不做二次拼接，
 * 因此不会把验证码、提取码或链接正文漏到屏幕上。
 */
@Composable
fun IntentBatchContent(
    title: String,
    batch: IntentBatch?,
    selectedIdentityKeys: Set<String>,
    analysisProgress: IntentBatchProgress?,
    isSaving: Boolean,
    engineNote: String?,
    statusLine: String,
    assistAvailable: Boolean,
    assistKeyConfigured: Boolean,
    /**
     * 当前批是否已授权。调用方必须读授权状态机（`IntentAssistAuthorization.granted`），
     * 不要读一份界面自己的副本——两份状态在「重建批次」时会短暂不一致，
     * 表现为「已提交、批次已重建，但开关还显示启用」。
     */
    assistEnabledForBatch: Boolean,
    /** 用户是否已经看过「只发送脱敏文字」的明确说明并同意打开（打开前必须确认）。 */
    assistNoticeAcknowledged: Boolean,
    /**
     * 当前选用的服务。默认 DeepSeek，保持既有调用点不必立刻改签名。
     *
     * 界面显示的是这个值，而不是界面自己记的一份：服务与授权一样只允许一个事实来源。
     */
    assistService: IntentAssistService = IntentAssistService.DEFAULT,
    /**
     * 每个服务各自的 Key 是否已配置。缺省为空集合时退回只看 [assistKeyConfigured]，
     * 保证旧调用点（只传一个布尔）行为不变。
     */
    assistKeyConfiguredByService: Map<IntentAssistService, Boolean> = emptyMap(),
    /** 用户切换服务。实现方负责吊销本批授权并按关闭态重跑本地分析。 */
    onSelectAssistService: (IntentAssistService) -> Unit = {},
    onToggleAssistForBatch: (Boolean) -> Unit,
    onAcknowledgeAssistNotice: () -> Unit,
    onOpenAssistSettings: () -> Unit,
    onToggleImage: (IntentCandidate) -> Unit,
    onRetainSelected: () -> Unit,
    onConfirm: () -> Unit,
    onAnalyze: () -> Unit,
    onStopAnalysis: () -> Unit,
    onNavigateBack: () -> Unit,
    batchUndo: @Composable (Modifier) -> Unit = {},
    navigationTabs: @Composable () -> Unit = {},
    checkedCount: Int = 0,
    totalCount: Int? = null,
    selectionNotice: String? = null,
    selectedOutsideResult: List<IntentCandidate> = emptyList(),
    onContinue: () -> Unit = {},
    onContinueAll: (() -> Unit)? = null,
    awaitingAssistReview: Boolean = false,
    swipeStyle: SwipeStyle? = null,
    adaptiveCards: Boolean = false,
    checkedCards: List<IntentCandidate> = emptyList(),
    onMarkImage: (IntentCandidate) -> Boolean = { false },
    onResumeAnalysis: () -> Unit = onAnalyze,
    waitingSelectedCount: Int = 0,
    reviewSelected: Boolean? = null,
    onReviewSelected: (Boolean) -> Unit = {},
    autoContinueLocal: Boolean = false,
    textReviewSummary: IntentBatchProgress.ReviewingText? = null,
    submitUnavailable: Boolean = false,
    onRetryTextReview: () -> Unit = onResumeAnalysis,
    restoredUnfinishedReviews: Int = 0,
    aggressiveRules: Boolean = false,
    onAggressiveRulesChange: (Boolean) -> Unit = {},
    detailedReviewEnabled: Boolean = false,
    onDetailedReviewChange: (IntentAssistService, Boolean) -> Unit = { _, _ -> },
    resumeCardKey: String? = null,
    onCardKeyChanged: (String) -> Unit = {},
    recoveryStatusLine: String? = null,
    fastScreeningSupported: Boolean = false,
    fastScreeningEnabled: Boolean = false,
    fastScreeningInstalled: Boolean = false,
    fastScreeningDownloadBytes: Long = 0L,
    fastScreeningDownloadReceived: Long? = null,
    fastScreeningDownloadFailed: Boolean = false,
    deferredCount: Int = 0,
    onFastScreeningChange: (Boolean) -> Unit = {},
    onCancelFastScreeningDownload: () -> Unit = {},
    onScanDeferred: () -> Unit = {},
    persistentAssistAuthorized: Boolean = false,
    onPersistentAssistChange: (IntentAssistService, Boolean) -> Unit = { _, _ -> },
    localOcrCount: Int = 0,
    localReuseCount: Int = 0,
    providerCompletedCount: Int = 0,
    providerPendingCount: Int = 0,
    continueOnHome: Boolean = false,
    onContinueOnHomeChange: (Boolean) -> Unit = {},
    preferHomeRanking: Boolean = false,
    onPreferHomeRankingChange: (Boolean) -> Unit = {}
) {
    val context = LocalContext.current
    val isDark = LocalIsDarkTheme.current
    val backgroundColor = if (isDark) Color.Black else Color(0xFFF2F2F7)
    val cardColor = if (isDark) Color(0xFF1C1C1E) else Color.White
    val textColor = if (isDark) Color.White else Color.Black
    val secondary = if (isDark) Color(0xFFAEAEB2) else Color(0xFF606067)
    val accent = if (isDark) Color(0xFF77B7FF) else Color(0xFF005CBF)
    val recycleColor = if (isDark) Color(0xFFFFC078) else Color(0xFF99520D)
    val recycleContent = if (isDark) Color(0xFF271605) else Color.White
    val imageLoader = remember(context) { CoilSetup.getImageLoader(context) }
    // 「开启前确认」对话框：每次进页面回到 false，不跨批次记住。
    val listState = rememberLazyListState()
    var showList by remember { mutableStateOf(swipeStyle == null) }
    var localReviewSelected by remember { mutableStateOf(false) }
    var showAllUncertain by remember { mutableStateOf(false) }
    val reviewingSelection = reviewSelected ?: localReviewSelected
    fun setReviewSelected(value: Boolean) {
        localReviewSelected = value
        onReviewSelected(value)
    }
    LaunchedEffect(reviewingSelection, selectedIdentityKeys.isEmpty(), isSaving) {
        if (reviewingSelection && selectedIdentityKeys.isEmpty() && !isSaving) setReviewSelected(false)
    }
    var cardOrder by remember { mutableStateOf(IntentCardOrder()) }
    val published = remember(batch) { batch?.let { it.ordered + it.uncertain }.orEmpty() }
    val pool = remember(checkedCards, published) { IntentCardPool(published + checkedCards) }
    val cardCandidates = pool.byKey
    var showAggressiveConsent by remember { mutableStateOf(false) }
    var showDetailedConsent by remember(assistService) { mutableStateOf(false) }
    var showRetryConsent by remember(assistService) { mutableStateOf(false) }
    var resumeHandled by remember(resumeCardKey) { mutableStateOf(resumeCardKey == null) }
    val currentOrder = remember(cardOrder, pool, batch, resumeCardKey, resumeHandled) {
        if (batch == null) cardOrder else pool.publish(cardOrder, resumeCardKey.takeUnless { resumeHandled })
    }
    SideEffect {
        if (cardOrder != currentOrder) cardOrder = currentOrder
        if (currentOrder.keys.getOrNull(currentOrder.index) == resumeCardKey && resumeCardKey != null) {
            resumeHandled = true
        }
    }
    var lastMarked by remember { mutableStateOf<IntentCandidate?>(null) }
    val undoMark = lastMarked?.let { previous ->
        val key = intentIdentity(previous)
        cardCandidates[key]?.takeIf { it.image == previous.image && key in selectedIdentityKeys }
    }
    var finishedKey by remember { mutableStateOf<String?>(null) }
    val currentKey = currentOrder.keys.getOrNull(currentOrder.index)
    LaunchedEffect(currentOrder, finishedKey) {
        val finished = finishedKey ?: return@LaunchedEffect
        if (finished != currentKey) finishedKey = null
        else if (currentOrder.index < currentOrder.keys.lastIndex) {
            cardOrder = currentOrder.moveTo(currentOrder.index + 1)
            finishedKey = null
        }
    }
    val cardMode = !showList && !reviewingSelection && swipeStyle != null
    val displayedCardKey = currentKey?.takeIf {
        !showList && !reviewingSelection && it in cardCandidates &&
            (resumeHandled || it == resumeCardKey || analysisProgress == null)
    }
    if (showAggressiveConsent) AlertDialog(
        onDismissRequest = { showAggressiveConsent = false },
        title = { Text("扩大推荐范围？") },
        text = { Text("有明确标题和价格记录的历史比价截图也会进入候选。请在提交前确认是否还需要。") },
        confirmButton = { TextButton(onClick = {
            showAggressiveConsent = false
            onAggressiveRulesChange(true)
        }) { Text("开启") } },
        dismissButton = { TextButton(onClick = { showAggressiveConsent = false }) { Text("取消") } }
    )
    if (showDetailedConsent) AlertDialog(
        onDismissRequest = { showDetailedConsent = false },
        title = { Text("用 ${assistService.displayName} 详细复核？") },
        text = { Text("本批仍需判断的照片可发送完整脱敏文字。图片、受保护项、检测到敏感字段的照片留在本机。自动脱敏可能漏掉个别信息。") },
        confirmButton = { TextButton(onClick = {
            showDetailedConsent = false
            onDetailedReviewChange(assistService, true)
        }) { Text("同意并复核") } },
        dismissButton = { TextButton(onClick = { showDetailedConsent = false }) { Text("取消") } }
    )
    if (showRetryConsent) AlertDialog(
        onDismissRequest = { showRetryConsent = false },
        title = { Text("重试未完成的文字复核？") },
        text = { Text("只将已登记但未完成的项目以脱敏文字摘要发给 ${assistService.displayName}。其他照片不会送审。") },
        confirmButton = { TextButton(onClick = {
            showRetryConsent = false
            onRetryTextReview()
        }) { Text("同意并重试") } },
        dismissButton = { TextButton(onClick = { showRetryConsent = false }) { Text("取消") } }
    )
    val reportCardKey by rememberUpdatedState(onCardKeyChanged)
    LaunchedEffect(displayedCardKey) { displayedCardKey?.let(reportCardKey) }
    var preview by remember { mutableStateOf<ViewerState?>(null) }
    val openPreview: (IntentCandidate) -> Unit = { preview = ViewerState(it.image, SourceRect()) }
    val visiblePreview = preview?.takeIf { state ->
        batch != null && (cardCandidates.values + selectedOutsideResult).any { it.image == state.image }
    }
    LaunchedEffect(visiblePreview) {
        if (visiblePreview == null) preview = null
    }
    visiblePreview?.let { state ->
        Dialog(onDismissRequest = { preview = null }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
            ViewerOverlay(viewerState = state, onDismiss = { preview = null }, allowShare = false)
        }
    }
    var persistentNoticeService by remember { mutableStateOf<IntentAssistService?>(null) }
    var showFastScreeningNotice by remember { mutableStateOf(false) }
    var showAssistNotice by remember { mutableStateOf(false) }
    var showOptions by remember { mutableStateOf(false) }
    var showHomeOptions by remember { mutableStateOf(false) }
    if (showHomeOptions) AlertDialog(
        onDismissRequest = { showHomeOptions = false },
        title = { Text("首页设置") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                HomeReviewSwitch(
                    "回首页继续检查", "返回首页后继续当前任务，切到后台仍会暂停。",
                    continueOnHome, onContinueOnHomeChange
                )
                HomeReviewSwitch(
                    "首页优先显示建议", "下一批优先展示已有建议，不会启动新检查。",
                    preferHomeRanking, onPreferHomeRankingChange
                )
            }
        },
        confirmButton = { TextButton(onClick = { showHomeOptions = false }) { Text("完成") } }
    )
    var showCheckDetails by remember { mutableStateOf(false) }
    var showAssistOptions by remember { mutableStateOf(false) }
    var showLocalOptions by remember { mutableStateOf(false) }
    var showReviewMode by remember { mutableStateOf(false) }
    fun dismissOptions() {
        showOptions = false
        showAssistOptions = false
    }
    // 当前服务自己的 Key 状态：优先用按服务的那张表，缺省时退回旧参数。
    val serviceKeyConfigured = assistKeyConfiguredByService[assistService] ?: assistKeyConfigured

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(backgroundColor)
            .statusBarsPadding()
    ) {
        // ---------- 顶部栏 ----------
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onNavigateBack) {
                Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "返回", tint = textColor)
            }
            Text(if (reviewingSelection) "待清单" else title, color = textColor, fontSize = 19.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
            Box {
                    IconButton(onClick = { showOptions = true }) {
                        Icon(Icons.Outlined.MoreVert, contentDescription = "整理选项", tint = textColor)
                    }
                    DropdownMenu(
                        expanded = showOptions,
                        onDismissRequest = ::dismissOptions,
                        containerColor = cardColor
                    ) {
                        if (swipeStyle != null) {
                            DropdownMenuItem(
                                text = {
                                    Column {
                                        Text(if (showList) "切换到卡片浏览" else "切换到列表浏览", color = textColor)
                                        Text(if (showList) "逐张看大图" else "一起查看多张照片", color = secondary, fontSize = 12.sp)
                                    }
                                },
                                onClick = {
                                    showList = !showList
                                    showCheckDetails = false
                                    setReviewSelected(false)
                                    dismissOptions()
                                }
                            )
                        }
                        if (!showList && batch != null) DropdownMenuItem(
                            text = { Text("查看检查详情", color = textColor) },
                            onClick = { dismissOptions(); showCheckDetails = true }
                        )
                        if (assistAvailable) DropdownMenuItem(
                            text = {
                                    Column {
                                        Text("文字复核", color = textColor)
                                        Text("选择仅本地、摘要复核或详细复核", color = secondary, fontSize = 12.sp)
                                    }
                                },
                            enabled = !isSaving,
                            onClick = { dismissOptions(); showReviewMode = true }
                        )
                        DropdownMenuItem(
                            text = { Text("首页设置", color = textColor) },
                            onClick = { dismissOptions(); showHomeOptions = true }
                        )
                        DropdownMenuItem(
                            text = {
                                    Column {
                                        Text("本地筛选设置", color = textColor)
                                        Text("调整筛选速度和推荐范围", color = secondary, fontSize = 12.sp)
                                    }
                                },
                            onClick = { showLocalOptions = !showLocalOptions }
                        )
                        if (showLocalOptions) DropdownMenuItem(
                            text = {
                                    Column {
                                        Text(if (aggressiveRules) "恢复标准推荐范围" else "扩大清理推荐范围", color = textColor)
                                        Text("扩大后，符合条件的历史比价截图也会被推荐", color = secondary, fontSize = 12.sp)
                                    }
                                },
                            enabled = analysisProgress == null && !isSaving,
                            onClick = {
                                dismissOptions()
                                if (aggressiveRules) onAggressiveRulesChange(false) else showAggressiveConsent = true
                            }
                        )
                        if (showLocalOptions && fastScreeningSupported) {
                            Row(
                                modifier = Modifier.width(288.dp).padding(horizontal = 16.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text("快速凑一批", color = textColor, fontSize = 13.sp)
                                    Text("暂缓可能没有文字的图片，可稍后补扫", color = secondary, fontSize = 12.sp)
                                    if (fastScreeningEnabled && !fastScreeningInstalled) {
                                        Text("筛选组件未就绪", color = secondary, fontSize = 12.sp)
                                    }
                                }
                                Switch(
                                    checked = fastScreeningEnabled,
                                    enabled = !isSaving && fastScreeningDownloadReceived == null,
                                    onCheckedChange = { enabled ->
                                        if (enabled && !fastScreeningInstalled) {
                                            dismissOptions()
                                            showFastScreeningNotice = true
                                        } else onFastScreeningChange(enabled)
                                    },
                                    modifier = Modifier.semantics { contentDescription = "快速凑一批" }
                                )
                            }
                        }
                        if (assistAvailable) {
                            DropdownMenuItem(
                                text = {
                                    Column {
                                        Text("服务设置", color = textColor)
                                        Text("选择服务商、管理密钥和长期授权", color = secondary, fontSize = 12.sp)
                                    }
                                },
                                onClick = { showAssistOptions = !showAssistOptions }
                            )
                            if (showAssistOptions) {
                                Row(
                                    modifier = Modifier.width(288.dp).padding(horizontal = 16.dp),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(
                                        modifier = Modifier.weight(1f).heightIn(min = 48.dp)
                                            .clip(RoundedCornerShape(8.dp))
                                            .clickable {
                                                HapticFeedback.lightTap(context)
                                                dismissOptions()
                                                onOpenAssistSettings()
                                            }
                                            .padding(vertical = 4.dp),
                                        verticalArrangement = Arrangement.Center
                                    ) {
                                        Text("管理服务", color = textColor, fontSize = 13.sp)
                                        Text(
                                            when {
                                                !serviceKeyConfigured -> "未配置 Key"
                                                assistEnabledForBatch -> "本批次已启用"
                                                persistentAssistAuthorized -> "本批次关闭 · 已长期授权"
                                                else -> "默认关闭"
                                            },
                                            color = secondary,
                                            fontSize = 12.sp
                                        )
                                    }
                                    Box(
                                        modifier = Modifier.heightIn(min = 48.dp)
                                            .clip(RoundedCornerShape(8.dp))
                                            .clickable {
                                                HapticFeedback.lightTap(context)
                                                dismissOptions()
                                                onOpenAssistSettings()
                                            }
                                            .padding(horizontal = 4.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text(assistService.displayName, color = accent, fontSize = 12.sp)
                                    }

                                }
                                DropdownMenuItem(
                                    text = { Text(if (persistentAssistAuthorized) "关闭长期授权" else "长期允许 ${assistService.displayName}", color = textColor) },
                                    enabled = !isSaving && (persistentAssistAuthorized || serviceKeyConfigured),
                                    onClick = {
                                        if (persistentAssistAuthorized) onPersistentAssistChange(assistService, false)
                                        else persistentNoticeService = assistService
                                        dismissOptions()
                                    }
                                )
                            }
                        }
                    }
                }
        }

        if (showReviewMode) AlertDialog(
            onDismissRequest = { showReviewMode = false },
            title = { Text("文字复核") },
            text = {
                Column {
                    Text("当前：" + when {
                        detailedReviewEnabled -> "详细复核"
                        assistEnabledForBatch -> "摘要复核"
                        else -> "仅本地"
                    })
                    TextButton(onClick = {
                        showReviewMode = false
                        if (detailedReviewEnabled) onDetailedReviewChange(assistService, false)
                        else onToggleAssistForBatch(false)
                    }) { Text("仅本地") }
                    TextButton(enabled = serviceKeyConfigured && !isSaving, onClick = {
                        showReviewMode = false
                        if (!assistEnabledForBatch || detailedReviewEnabled) {
                            if (!assistNoticeAcknowledged) showAssistNotice = true
                            else onToggleAssistForBatch(true)
                        }
                    }) { Text("摘要复核") }
                    TextButton(enabled = serviceKeyConfigured && !isSaving, onClick = {
                        showReviewMode = false
                        if (!detailedReviewEnabled) showDetailedConsent = true
                    }) { Text("详细复核") }
                    if (!serviceKeyConfigured) Text("未配置 Key，请到服务设置添加", color = secondary, fontSize = 12.sp)
                }
            },
            confirmButton = { TextButton(onClick = { showReviewMode = false }) { Text("关闭") } }
        )

        persistentNoticeService?.let { provider ->
            AlertDialog(
                onDismissRequest = { persistentNoticeService = null },
                title = { Text("长期允许 ${provider.displayName}？") },
                text = { Text("本批及未来批次会默认向 ${provider.displayName} 发送待复核的脱敏文字摘要，不发送图片。自动脱敏可能有遗漏。可在服务设置中关闭长期授权。") },
                confirmButton = { TextButton(onClick = {
                    if (provider == assistService) onPersistentAssistChange(provider, true)
                    persistentNoticeService = null
                }, enabled = !isSaving && provider == assistService) { Text("长期允许") } },
                dismissButton = { TextButton(onClick = { persistentNoticeService = null }) { Text("取消") } }
            )
        }

        if (showFastScreeningNotice) {
            AlertDialog(
                onDismissRequest = { showFastScreeningNotice = false },
                title = { Text("下载并开启快速凑一批？") },
                text = { Text("需要下载模型和运行组件（约 ${android.text.format.Formatter.formatFileSize(context, fastScreeningDownloadBytes)}）。图片在本机处理，不会上传。快速筛选可能漏掉部分文字，图片仍在主界面，可随时补扫。") },
                confirmButton = { TextButton(onClick = {
                    showFastScreeningNotice = false
                    onFastScreeningChange(true)
                }, enabled = !isSaving) { Text("下载并开启") } },
                dismissButton = { TextButton(onClick = { showFastScreeningNotice = false }) { Text("取消") } }
            )
        }

        if (showAssistNotice) {
            AlertDialog(
                onDismissRequest = { showAssistNotice = false },
                title = { Text("开启前请确认") },
                text = {
                    Column {
                        Text(
                            "仅将本地仍待判断、通过保护检查的脱敏文字摘要发送给 ${assistService.displayName}。自动脱敏可能有遗漏。",
                            fontSize = 13.sp
                        )
                        Spacer(Modifier.height(8.dp))
                        Text(
                            "不会发送原图、缩略图、图片编码或文件路径。模型只给分类建议，" +
                                "不能覆盖保护规则，也不能单独认定过期或触发清理。",
                            fontSize = 13.sp
                        )
                        Spacer(Modifier.height(8.dp))
                        Text(
                            "这次选择只用于本批。未来批次是否默认使用，在服务设置中管理。",
                            fontSize = 12.sp,
                            color = secondary
                        )
                    }
                },
                confirmButton = {
                    TextButton(onClick = {
                        onAcknowledgeAssistNotice()
                        onToggleAssistForBatch(true)
                        showAssistNotice = false
                    }) { Text("明白，本批次开启") }
                },
                dismissButton = {
                    TextButton(onClick = { showAssistNotice = false }) { Text("保持关闭") }
                }
            )
        }

        if (!reviewingSelection) navigationTabs()

        // ---------- 主体：加载 / 空 / 失败 三种状态共用同一布局 ----------
        //
        // 之前三种状态各自实现（有的 32dp 内边距、有的没有；有的居中 Box、有的列内），
        // 切换时会看到文字上下跳。现在统一走同一个占位块：同样的居中方式、
        // 同样的 32dp 边距、同样的文字层级（标题 14sp / 说明 12sp / 可选操作按钮）。
        // 照片列表是页面主体，只在真正有候选时才换成列表。
        val remaining = totalCount?.minus(checkedCount + deferredCount)?.coerceAtLeast(0)
        val hasPublishedResult = batch != null && (totalCount != null && totalCount > 0 || !batch.isEmpty)
        val checking = analysisProgress != null && analysisProgress != IntentBatchProgress.Stopped
        if (fastScreeningSupported && fastScreeningDownloadReceived != null) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("正在下载 ${android.text.format.Formatter.formatFileSize(context, fastScreeningDownloadReceived)} / ${android.text.format.Formatter.formatFileSize(context, fastScreeningDownloadBytes)}", modifier = Modifier.weight(1f), color = secondary, fontSize = 12.sp)
                TextButton(onClick = onCancelFastScreeningDownload, enabled = !isSaving) { Text("取消下载") }
            }
        } else if (fastScreeningSupported && fastScreeningDownloadFailed) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("下载失败", modifier = Modifier.weight(1f), color = secondary, fontSize = 12.sp)
                TextButton(onClick = { showFastScreeningNotice = true }, enabled = !isSaving) { Text("重试") }
            }
        }
        if (selectionNotice != null) {
            Text(
                selectionNotice, color = secondary, fontSize = 12.sp,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp)
            )
        }
        if (hasPublishedResult) {
            val liveChecked = when (analysisProgress) {
                is IntentBatchProgress.Checking -> analysisProgress.checked
                is IntentBatchProgress.OrganizingChecked -> analysisProgress.checked
                else -> checkedCount
            }
            val liveDeferred = when (analysisProgress) {
                is IntentBatchProgress.Checking -> analysisProgress.deferred
                is IntentBatchProgress.OrganizingChecked -> analysisProgress.deferred
                else -> deferredCount
            }
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Column(Modifier.weight(1f)) {
                    val unfinished = maxOf(providerPendingCount, restoredUnfinishedReviews, textReviewSummary?.failed ?: 0)
                    Text(
                        intentCheckLabel(
                            analysisProgress, textReviewSummary, liveChecked, liveDeferred, totalCount,
                            assistEnabledForBatch || detailedReviewEnabled, providerCompletedCount
                        ),
                        color = textColor, fontSize = 13.sp
                    )
                    if (unfinished > 0) {
                        val issue = when {
                            (textReviewSummary?.writeFailures ?: 0) > 0 -> "复核进度未保存"
                            (textReviewSummary?.timedOut ?: 0) > 0 -> "复核超时"
                            else -> "部分文字尚未复核"
                        }
                        Text("$issue · $unfinished 张待重试", color = secondary, fontSize = 12.sp)
                    }
                    if ((showList || analysisProgress == IntentBatchProgress.Stopped) && remaining != null && remaining > 0) {
                        val scanNote = when {
                            analysisProgress == IntentBatchProgress.Stopped -> "已停止检查 · 剩余 $remaining 张"
                            analysisProgress is IntentBatchProgress.OrganizingChecked -> "正在整理结果"
                            checking -> null
                            else -> "剩余 $remaining 张"
                        }
                        if (scanNote != null) Text(scanNote, color = secondary, fontSize = 12.sp)
                    }
                    if (engineNote != null) Text(engineNote, color = secondary, fontSize = 12.sp)
                }
                if (checking) {
                    TextButton(onClick = onStopAnalysis, enabled = !isSaving) {
                        Text(if (analysisProgress is IntentBatchProgress.ReviewingText) "暂停复核" else "停止")
                    }
                } else {
                    Column(horizontalAlignment = Alignment.End) {
                        val stopped = analysisProgress == IntentBatchProgress.Stopped
                        if (stopped && remaining == 0 && (assistEnabledForBatch || detailedReviewEnabled) && textReviewSummary != null &&
                            (textReviewSummary.failed == 0 && restoredUnfinishedReviews == 0)) {
                            TextButton(onClick = onResumeAnalysis, enabled = !isSaving) { Text("继续复核") }
                        } else if (maxOf(textReviewSummary?.failed ?: 0, restoredUnfinishedReviews) > 0) {
                            TextButton(
                                onClick = { showRetryConsent = true },
                                enabled = !isSaving && assistAvailable && assistKeyConfigured
                            ) { Text("重试未完成项") }
                        } else if ((remaining ?: 0) > 0 && (stopped || !autoContinueLocal)) {
                            if (deferredCount == 0 && onContinueAll != null && !assistEnabledForBatch) {
                                TextButton(onClick = onContinueAll, enabled = !isSaving) { Text("扫完剩余照片") }
                            }
                            TextButton(onClick = if (stopped) onResumeAnalysis else onContinue, enabled = !isSaving) {
                                Text(if (stopped) "继续检查" else "扫描下一段")
                            }
                        }
                        if (deferredCount > 0 && !reviewingSelection) {
                            TextButton(onClick = onScanDeferred, enabled = !isSaving) {
                                Text(if ((remaining ?: 0) > 0) "完整扫描剩余图片" else "补扫 $deferredCount 张")
                            }
                        }
                    }
                }
            }
            if (showList && !reviewingSelection) TextButton(
                onClick = { showCheckDetails = !showCheckDetails },
                modifier = Modifier.padding(horizontal = 8.dp)
            ) { Text(if (showCheckDetails) "收起检查详情" else "查看检查详情", color = textColor) }
            if (showCheckDetails) {
                val details: @Composable () -> Unit = {
                    if (statusLine.startsWith("本地识别 ")) {
                        Text(statusLine, color = secondary, fontSize = 12.sp)
                    } else {
                        Text("本机 OCR 尝试 $localOcrCount 张 · 复用 $localReuseCount 张", color = secondary, fontSize = 12.sp)
                    }
                    if (!recoveryStatusLine.isNullOrBlank()) {
                        Text(recoveryStatusLine, color = secondary, fontSize = 12.sp)
                    }
                    if (providerCompletedCount > 0 || providerPendingCount > 0 || textReviewSummary != null) {
                        val sent = textReviewSummary?.requests?.let { " · 本轮请求 $it 次" }.orEmpty()
                        Text(
                            "${assistService.displayName} 已复核 $providerCompletedCount 张$sent",
                            color = secondary, fontSize = 12.sp
                        )
                    }
                }
                if (!showList) {
                    AlertDialog(
                        onDismissRequest = { showCheckDetails = false },
                        title = { Text("检查详情") },
                        text = { Column(Modifier.verticalScroll(rememberScrollState())) { details() } },
                        confirmButton = { TextButton(onClick = { showCheckDetails = false }) { Text("关闭") } },
                        containerColor = cardColor,
                        titleContentColor = textColor
                    )
                } else if (!reviewingSelection) {
                    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) { details() }
                }
            }
            if (checking) {
                val progress = (analysisProgress as? IntentBatchProgress.ReviewingText)?.let {
                    it.completed to it.total
                } ?: (liveChecked + liveDeferred to (totalCount ?: 0))
                if (progress.second > 0) {
                    LinearProgressIndicator(
                        progress = { (progress.first.toFloat() / progress.second).coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                        color = accent,
                        trackColor = accent.copy(alpha = 0.16f)
                    )
                }
            }
        }
        val settleState: IntentBatchSettleState? = when {
            hasPublishedResult -> null
            engineNote != null -> IntentBatchSettleState.Failure(engineNote)
            analysisProgress == IntentBatchProgress.Stopped -> IntentBatchSettleState.Stopped
            analysisProgress != null -> IntentBatchSettleState.Loading(analysisProgress)
            batch == null || batch.isEmpty -> IntentBatchSettleState.Empty
            else -> null
        }

        if (!hasPublishedResult && !recoveryStatusLine.isNullOrBlank() && recoveryStatusLine != statusLine && recoveryStatusLine != statusLine.substringBefore("，用时")) {
            Text(recoveryStatusLine, color = secondary, fontSize = 12.sp,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp))
        }
        if (settleState != null) {
            if (statusLine.isNotBlank()) {
                Text(
                    statusLine,
                    color = secondary,
                    fontSize = 12.sp,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp)
                )
            }
            IntentBatchSettlePlaceholder(
                state = settleState,
                accent = accent,
                textColor = textColor,
                secondary = secondary,
                onAnalyze = if (settleState == IntentBatchSettleState.Stopped) onResumeAnalysis else onAnalyze,
                onStopAnalysis = onStopAnalysis
            )
            batchUndo(Modifier.navigationBarsPadding())
        } else {
            // Published results may have no cleanup candidates.
            val visibleBatch = requireNotNull(batch) { "settleState == null 时 batch 必须非空" }
            if (cardMode && (currentKey == null || currentKey == finishedKey)) {
                val more = checking || (remaining ?: 0) > 0 || deferredCount > 0
                Column(
                    Modifier.weight(1f).fillMaxWidth().padding(16.dp),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        when {
                            currentKey != null -> if (more) "已看完当前候选" else "这批已看完"
                            checking -> "还在检查，暂时没有建议"
                            more -> "已检查的照片里暂无清理建议"
                            engineNote != null -> "这批检查未完成"
                            else -> "这批没有清理建议"
                        },
                        color = textColor, fontSize = 16.sp
                    )
                    if (currentKey != null) {
                        TextButton(onClick = {
                            finishedKey = null
                            cardOrder = currentOrder.moveTo(0)
                        }) { Text("回看卡片") }
                    } else if (!more && engineNote != null) {
                        TextButton(onClick = onAnalyze) { Text("重试检查") }
                    }
                }
            } else if (cardMode && swipeStyle != null) {
                IntentBatchCardReview(
                    order = currentOrder,
                    candidates = cardCandidates,
                    selectedKeys = selectedIdentityKeys,
                    swipeStyle = swipeStyle,
                    adaptiveCards = adaptiveCards,
                    enabled = !isSaving,
                    textColor = textColor,
                    backgroundColor = backgroundColor,
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    onNavigate = { index ->
                        if (index == currentOrder.keys.size) {
                            finishedKey = currentKey
                        } else if (index in currentOrder.keys.indices && index != currentOrder.index) {
                            resumeHandled = true
                            cardOrder = currentOrder.moveTo(index)
                        }
                    },
                    onMark = { candidate ->
                        val newlySelected = intentIdentity(candidate) !in selectedIdentityKeys
                        onMarkImage(candidate).also { if (it && newlySelected) lastMarked = candidate }
                    },
                    onPreview = { preview = it }
                )
            } else {
                val dragCandidates = (selectedOutsideResult + visibleBatch.ordered + visibleBatch.uncertain)
                    .associateBy(::intentIdentity)
                val latestCandidates by rememberUpdatedState(dragCandidates)
                val latestSelected by rememberUpdatedState(selectedIdentityKeys)
                val latestToggle by rememberUpdatedState(onToggleImage)
                LazyColumn(
                state = listState,
                modifier = Modifier.weight(1f).fillMaxWidth().pointerInput(listState, isSaving) {
                    if (!isSaving) {
                        var select = true
                        val visited = mutableSetOf<String>()
                        fun hit(y: Float): String? = listState.layoutInfo.visibleItemsInfo
                            .firstOrNull {
                                val itemY = it.offset + listState.layoutInfo.beforeContentPadding
                                y >= itemY && y < itemY + it.size
                            }
                            ?.key as? String
                        fun applyAt(y: Float) {
                            val key = hit(y) ?: return
                            val candidate = latestCandidates[key] ?: return
                            if (visited.add(key) && (key in latestSelected) != select) latestToggle(candidate)
                        }
                        detectDragGesturesAfterLongPress(
                            onDragStart = { offset ->
                                visited.clear()
                                val key = hit(offset.y)
                                select = key !in latestSelected
                                applyAt(offset.y)
                            },
                            onDrag = { change, _ -> change.consume(); applyAt(change.position.y) },
                            onDragEnd = { visited.clear() },
                            onDragCancel = { visited.clear() }
                        )
                    }
                },
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (!reviewingSelection) item(key = "status") {
                    Text(
                        "候选 ${visibleBatch.ordered.size + visibleBatch.uncertain.size} 张",
                        color = textColor,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
                if (selectedOutsideResult.isNotEmpty()) {
                    item(key = "selected_header") {
                        Text("仍可提交的已选照片", color = secondary, fontSize = 12.sp)
                    }
                    items(selectedOutsideResult, key = { intentIdentity(it) }) { candidate ->
                        IntentCandidateRow(
                            candidate = candidate,
                            checked = true,
                            cardColor = cardColor,
                            textColor = textColor,
                            secondary = secondary,
                            accent = accent,
                            imageLoader = imageLoader,
                            onPreview = { openPreview(candidate) },
                            onToggle = { onToggleImage(candidate) }
                        )
                    }
                }
                if (reviewingSelection && selectedIdentityKeys.isEmpty()) {
                    item(key = "empty_selection") {
                        Text("待清单为空", color = textColor, fontSize = 14.sp)
                    }
                } else if (visibleBatch.isEmpty && selectedOutsideResult.isEmpty()) {
                    item(key = "empty_results") {
                        Text("已检查的照片里暂无清理候选", color = textColor, fontSize = 14.sp)
                    }
                }
                items(visibleBatch.ordered.filter { !reviewingSelection || intentIdentity(it) in selectedIdentityKeys }, key = { intentIdentity(it) }) { candidate ->
                    IntentCandidateRow(
                        candidate = candidate,
                        checked = intentIdentity(candidate) in selectedIdentityKeys,
                        cardColor = cardColor,
                        textColor = textColor,
                        secondary = secondary,
                        accent = accent,
                        imageLoader = imageLoader,
                        onPreview = { openPreview(candidate) },
                        onToggle = { onToggleImage(candidate) }
                    )
                }
                val uncertain = visibleBatch.uncertain.filter { !reviewingSelection || intentIdentity(it) in selectedIdentityKeys }
                if (uncertain.isNotEmpty()) {
                    val collapsible = !reviewingSelection && visibleBatch.ordered.isNotEmpty() && uncertain.size > 4
                    val visibleUncertain = if (!collapsible || showAllUncertain) uncertain
                        else uncertain.filter { intentIdentity(it) in selectedIdentityKeys }
                    item(key = "uncertain_header") {
                        if (collapsible) {
                            TextButton(
                                onClick = { showAllUncertain = !showAllUncertain },
                                modifier = Modifier.heightIn(min = 48.dp)
                            ) {
                                Text(if (showAllUncertain) "收起待确认照片" else "查看待确认照片（${uncertain.size} 张）")
                            }
                        } else {
                            Text(
                                "待定 · 需自行确认",
                                color = secondary,
                                fontSize = 12.sp,
                                modifier = Modifier.padding(top = 8.dp)
                            )
                        }
                    }
                    items(visibleUncertain, key = { intentIdentity(it) }) { candidate ->
                        IntentCandidateRow(
                            candidate = candidate,
                            checked = intentIdentity(candidate) in selectedIdentityKeys,
                            cardColor = cardColor,
                            textColor = textColor,
                            secondary = secondary,
                            accent = accent,
                            imageLoader = imageLoader,
                            onPreview = { openPreview(candidate) },
                            onToggle = { onToggleImage(candidate) }
                        )
                    }
                }
                if (!reviewingSelection) item(key = "footer") {
                    Column(modifier = Modifier.padding(top = 12.dp, bottom = 8.dp)) {
                        Text(
                            "推荐清理 ${visibleBatch.recommended.size} 张 · 可以考虑清理 ${visibleBatch.lowerPriority.size} 张" +
                                " · 待定 ${visibleBatch.uncertain.size} 张",
                            color = secondary,
                            fontSize = 12.sp
                        )
                        if (visibleBatch.protectedCount > 0 || visibleBatch.evergreenCount > 0) {
                            Text(
                                "已排除 ${visibleBatch.protectedCount} 张保护项（票务/订单/凭证/课件/长期保留）" +
                                    if (visibleBatch.evergreenCount > 0) "，以及 ${visibleBatch.evergreenCount} 张长文资料" else "",
                                color = secondary,
                                fontSize = 12.sp
                            )
                        }
                        if (visibleBatch.shortOfLimit && (remaining == null || remaining == 0) &&
                            visibleBatch.ordered.isNotEmpty()
                        ) {
                            Text(
                                "只找到 ${visibleBatch.ordered.size} 张符合条件的照片。",
                                color = secondary,
                                fontSize = 12.sp
                            )
                        }
                    }
                }
            }
            }

            batchUndo(Modifier)

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(cardColor)
                    .navigationBarsPadding()
                    .padding(horizontal = 16.dp)
            ) {
                val selectedCount = selectedIdentityKeys.size
                if (cardMode) {
                    if (currentKey != null || selectedCount > 0) Row(
                        Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (undoMark != null) {
                            TextButton(
                                enabled = !isSaving,
                                onClick = {
                                    onToggleImage(undoMark)
                                    lastMarked = null
                                    finishedKey = null
                                    cardOrder = currentOrder.moveTo(currentOrder.keys.indexOf(intentIdentity(undoMark)))
                                }
                            ) { Text("撤回", color = accent) }
                        }
                        TextButton(
                            onClick = { setReviewSelected(true) },
                            enabled = selectedCount > 0 && !isSaving,
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("待清单 · $selectedCount 张",
                                color = if (selectedCount > 0) accent else secondary)
                        }
                    }
                } else {
                    val canAct = selectedCount > 0 && !isSaving
                    if (!reviewingSelection || isSaving) Text(
                        text = when {
                            isSaving -> "正在移入回收站…"
                            selectedCount > 0 -> "已选 $selectedCount 张"
                            else -> "未选择照片"
                        },
                        color = if (selectedCount > 0 || isSaving) textColor else secondary,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = { HapticFeedback.lightTap(context); onRetainSelected() },
                            enabled = canAct,
                            shape = RoundedCornerShape(12.dp),
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = textColor),
                            modifier = Modifier.weight(1f).fillMaxHeight().heightIn(min = 48.dp),
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)
                        ) {
                            Text("长期保留", fontSize = 14.sp)
                        }
                        Button(
                            onClick = { HapticFeedback.mediumTap(context); onConfirm() },
                            enabled = canAct && !awaitingAssistReview && !submitUnavailable,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = recycleColor,
                                contentColor = recycleContent
                            ),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.weight(1f).fillMaxHeight().heightIn(min = 48.dp),
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)
                        ) {
                            Text(
                                if (reviewingSelection && selectedCount > 0) "移入回收站（$selectedCount 张）"
                                else "移入回收站",
                                fontSize = 14.sp,
                                textAlign = TextAlign.Center
                            )
                        }
                    }
                    if (awaitingAssistReview) {
                        Text(
                            if (waitingSelectedCount > 0) "$waitingSelectedCount 张已选照片等待文字结果，可取消勾选或暂停复核"
                            else "已选照片正在复核",
                            color = secondary,
                            fontSize = 12.sp
                        )
                    } else if (submitUnavailable && selectedCount > 0) {
                        Text("正在同步图库或回收站，请稍候", color = secondary, fontSize = 12.sp)
                    }
                }
            }
        }
    }
}

/**
 * 凑一批页的三种「没有照片可看」状态。
 *
 * 抽成一个 sealed 类而不是三个 `when` 分支，是为了让**布局只有一份**：
 * 加载、空结果、失败共用同一个占位块（相同的居中方式、边距、文字层级），
 * 切换状态时不会看到文字上下跳。
 */
private sealed interface IntentBatchSettleState {
    data class Loading(val progress: IntentBatchProgress) : IntentBatchSettleState

    data object Stopped : IntentBatchSettleState

    /** 这批范围里没有足够明确的候选。 */
    data object Empty : IntentBatchSettleState

    /** 分析失败（引擎不可用等），带一句说明。 */
    data class Failure(val note: String) : IntentBatchSettleState
}

/**
 * 三种状态共用的占位块。
 *
 * 文字层级固定：主文案 14sp、说明 12sp、可选操作按钮。加载态用同样大小的
 * 圆形进度替换主文案位置，因此高度变化只在「有/无按钮」这一处。
 */
@Composable
private fun ColumnScope.IntentBatchSettlePlaceholder(
    state: IntentBatchSettleState,
    accent: Color,
    textColor: Color,
    secondary: Color,
    onAnalyze: () -> Unit,
    onStopAnalysis: () -> Unit
) {
    val title: String
    val detail: String?
    when (state) {
        is IntentBatchSettleState.Loading -> {
            title = when (val progress = state.progress) {
                IntentBatchProgress.Preparing -> "正在准备"
                is IntentBatchProgress.Checking -> "已检查 ${progress.checked} / ${progress.total} 张"
                IntentBatchProgress.Organizing, is IntentBatchProgress.OrganizingChecked -> "正在整理结果"
                is IntentBatchProgress.ReviewingText -> progress.label()
                IntentBatchProgress.Stopped -> error("停止状态不能渲染为加载中")
            }
            detail = if (state.progress is IntentBatchProgress.ReviewingText) "可暂停复核，保留本地检查结果"
                else "只在本机识别，不上传照片"
        }
        IntentBatchSettleState.Stopped -> {
            title = "已停止检查"
            detail = null
        }
        IntentBatchSettleState.Empty -> {
            title = "这批范围里没有找到足够明确的候选。"
            detail = "换个来源，或过几天再试。"
        }
        is IntentBatchSettleState.Failure -> {
            title = state.note
            detail = "可以重试，或返回更换来源。"
        }
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .weight(1f)
            .padding(horizontal = 32.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (state is IntentBatchSettleState.Loading) {
                CircularProgressIndicator(color = accent, modifier = Modifier.size(28.dp))
            }
            Text(title, color = textColor, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
            if (detail != null) Text(detail, color = secondary, fontSize = 14.sp)
            if (state is IntentBatchSettleState.Loading) {
                TextButton(onClick = onStopAnalysis) { Text("停止") }
            } else {
                Spacer(Modifier.height(8.dp))
                Button(onClick = onAnalyze) {
                    Text(if (state == IntentBatchSettleState.Stopped) "继续检查" else "重新分析")
                }
            }
        }
    }
}

@Composable
private fun HomeReviewSwitch(
    title: String,
    description: String,
    checked: Boolean,
    onChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth()
            .toggleable(checked, role = Role.Switch, onValueChange = onChange)
            .padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f).padding(end = 8.dp)) {
            Text(title, fontSize = 15.sp, fontWeight = FontWeight.Medium)
            Text(description, fontSize = 13.sp)
        }
        Switch(checked = checked, onCheckedChange = null)
    }
}

private fun intentIdentity(candidate: IntentCandidate): String =
    "${candidate.image.volumeName ?: ""}|${candidate.image.id}"

@Composable
private fun IntentCandidateRow(
    candidate: IntentCandidate,
    checked: Boolean,
    cardColor: Color,
    textColor: Color,
    secondary: Color,
    accent: Color,
    imageLoader: coil.ImageLoader,
    onPreview: () -> Unit,
    onToggle: () -> Unit
) {
    val verdict = candidate.verdict
    val shape = RoundedCornerShape(12.dp)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(cardColor)
            .then(if (checked) Modifier.border(1.dp, accent, shape) else Modifier)
            .toggleable(value = checked, role = Role.Checkbox, onValueChange = { onToggle() })
            .padding(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box {
            AsyncImage(
                model = candidate.image.uri,
                imageLoader = imageLoader,
                contentDescription = "预览 ${candidate.image.displayName}",
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .size(width = 62.dp, height = 72.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .clickable(role = Role.Button, onClick = onPreview)
            )
            if (checked) {
                Icon(
                    Icons.Outlined.CheckCircle,
                    contentDescription = "已选中",
                    tint = accent,
                    modifier = Modifier.size(20.dp).align(Alignment.TopEnd)
                )
            }
        }
        Spacer(Modifier.width(10.dp))
        Column(
            modifier = Modifier.weight(1f).semantics { contentDescription = candidate.image.displayName },
            verticalArrangement = Arrangement.spacedBy(3.dp)
        ) {
            Text(categoryLabel(verdict.category), color = accent, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
            Text(intentReviewReason(verdict), color = textColor, fontSize = 14.sp)
            val details = buildList {
                if (verdict.recommendation == IntentRecommendation.LOWER_PRIORITY && !verdict.assistantUsed) add("可以考虑清理")
                if (verdict.recommendation == IntentRecommendation.UNCERTAIN) add("待定")
                if (verdict.assistantUsed) add("文字复核")
            }
            if (details.isNotEmpty()) {
                Text(details.joinToString(" · "), color = secondary, fontSize = 12.sp)
            }
        }
    }
}

/** 分类的界面文案。刻意短，且不含任何原文片段。 */
internal fun categoryLabel(category: IntentCategory): String = when (category) {
    IntentCategory.EXPIRED_COUPON -> "优惠"
    IntentCategory.OLD_PRICE -> "旧比价"
    IntentCategory.STALE_NEWS -> "时效内容"
    IntentCategory.SHARE -> "分享"
    IntentCategory.TEMP_CODE -> "临时码"
    IntentCategory.EVENT_REMINDER -> "活动提醒"
    IntentCategory.PROTECTED -> "保护"
    IntentCategory.EVERGREEN -> "长文资料"
    IntentCategory.UNCERTAIN -> "看不清"
}

/**
 * 文字辅助的 Key 管理对话框（**按服务**）。
 *
 * 行为对齐 #94 方案：可单独重填、更换、删除；删除后本地规则照常工作，
 * 不阻塞任何本地功能。输入框不回显已存内容（只显示「已配置」状态）。
 *
 * ## 多服务（本次新增）
 *
 * 两个服务各有独立 Key 文件，因此对话框**逐服务显示状态、逐服务写入/删除**：
 * 在这里删掉 Go 的 Key 不会影响 DeepSeek 的那份（反之亦然）。用户不需要先切服务
 * 才能管理另一家的 Key——但只有当前服务的 Key 会真正被用于外发。
 *
 * 参数保持向后兼容：不传 [services] / [onSaveForService] 时退化成单服务语义
 * （#95 的调用点行为不变）。
 */
// FlowRow 仍是 experimental（compose-foundation 1.7.x）。
// 用它是因为服务名在 1.5× 字体下必须能换行——Row 会把两个服务名挤在一起。
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun IntentAssistKeyDialog(
    currentState: String,
    onSave: (String) -> Unit,
    onDelete: () -> Unit,
    onDismiss: () -> Unit,
    /** 当前服务（决定标题与「正在编辑哪一家」）。 */
    service: IntentAssistService = IntentAssistService.DEFAULT,
    /** 每个服务的 Key 状态文案（`describeState()` 的结果），用于并列展示。 */
    serviceStates: Map<IntentAssistService, String> = emptyMap(),
    /** 逐服务保存；提供时优先于 [onSave]。 */
    onSaveForService: ((IntentAssistService, String) -> Unit)? = null,
    /** 逐服务删除；提供时优先于 [onDelete]。 */
    onDeleteForService: ((IntentAssistService) -> Unit)? = null,
    /**
     * 当前批次**实际在使用**的服务（不是正在编辑哪一个）。
     *
     * 与 [service] / `editing` 分工：
     * - [service]：打开弹层时选中的编辑对象；
     * - `editing`：弹层内正在编辑哪套 Key；
     * - [activeService]：当前批真正会外发的服务。
     *
     * 三者必须分开，否则「看 Key」这个动作会顺带改外发对象——那是一次授权变更。
     */
    activeService: IntentAssistService = service,
    /**
     * 用户确认「使用此服务」。
     *
     * 传 null 时弹层退化为「只管理 Key」的旧语义（没有切换服务的入口）。
     * 实现方负责吊销本批授权并按关闭态重跑本地分析（见 `MainActivity`）。
     */
    onUseService: ((IntentAssistService) -> Unit)? = null
) {
    var input by remember { mutableStateOf("") }
    // 对话框内可切换编辑哪一家的 Key——不必先回页面切服务。
    var editing by remember(service) { mutableStateOf(service) }
    // 输入框聚焦态：键盘弹出后正文可滚，底栏固定；这里只用来选标题文案。
    val focusRequester = remember { FocusRequester() }
    val isDark = LocalIsDarkTheme.current
    val textColor = if (isDark) Color.White else Color.Black
    val secondary = Color(0xFF8E8E93)
    val accent = Color(0xFF007AFF)
    val danger = Color(0xFFFF3B30)
    val cardColor = if (isDark) Color(0xFF1C1C1E) else Color.White
    val stateForEditing = serviceStates[editing] ?: currentState

    /**
     * 弹层用自绘 `Dialog` 而不是 `AlertDialog`。
     *
     * `AlertDialog` 把 `confirmButton` / `dismissButton` 排成一行 `FlowRow`，
     * 字体 1.5× 时「删除 DeepSeek 的 Key」与「关闭」同一行放不下、换行后
     * 「关闭」被挤出弹层（本轮复现的直接原因）。它也不给正文加滚动，
     * 键盘弹出后可用高度再缩一截，正文和按钮一起被顶出去。
     *
     * 这里固定三段结构：
     *   标题（不滚） / 正文（可滚，`LazyColumn`） / 底栏（不滚，永远可见）
     * 底栏只有「保存」和「关闭」两个短动作；删除属于**当前服务的配置**，
     * 放进正文的服务区，长文案不再和关闭按钮争同一行。
     */
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            // 自绘宽度，才能在窄屏/大字体下自己决定内边距
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false
        )
    ) {
        val keyboardVisible = WindowInsets.ime.getBottom(LocalDensity.current) > 0
        Box(
            modifier = Modifier
                .fillMaxSize()
                .imePadding()
                .padding(
                    start = 20.dp,
                    end = 20.dp,
                    top = 24.dp,
                    bottom = if (keyboardVisible) 48.dp else 24.dp
                ),
            contentAlignment = Alignment.Center
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(cardColor)
            ) {
                // ===== 标题：不滚动 =====
                Text(
                    text = "文字辅助 API Key",
                    color = textColor,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 18.dp, bottom = 4.dp)
                )
                Text(
                    "Key 保存在本机，复核时用于向对应服务验证身份。未配置或失效时继续用本地规则。",
                    color = secondary,
                    fontSize = 12.sp,
                    modifier = Modifier.padding(horizontal = 20.dp)
                )

                // ===== 正文：可滚动 =====
                LazyColumn(
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .fillMaxWidth(),
                    contentPadding = PaddingValues(horizontal = 20.dp, vertical = 10.dp)
                ) {
                    // ---- 服务选择 ----
                    if (serviceStates.isNotEmpty()) {
                        item(key = "service_label") {
                            // 两种含义必须分开：
                            //   点服务名 = 编辑它的 Key（不影响外发对象）
                            //   「使用此服务」= 真的把这一批切到它（会吊销本批授权）
                            Text("选择要配置的服务", color = secondary, fontSize = 11.sp)
                            Spacer(Modifier.height(6.dp))
                            // 用 FlowRow：1.5× 字体下两个服务名放不下就换行，
                            // 不会再互相挤压或被裁掉
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                IntentAssistService.entries.forEach { candidate ->
                                    val isEditing = candidate == editing
                                    val hasKey = serviceStates[candidate]?.let { it != "未配置" } ?: false
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(6.dp))
                                            .background(
                                                if (isEditing) accent.copy(alpha = 0.12f)
                                                else Color.Transparent
                                            )
                                            .clickable {
                                                editing = candidate
                                                input = ""
                                            }
                                            .heightIn(min = 48.dp)
                                            .padding(horizontal = 8.dp, vertical = 4.dp)
                                    ) {
                                        Text(
                                            candidate.displayName,
                                            color = if (isEditing) accent else secondary,
                                            fontSize = 12.sp,
                                            fontWeight = if (isEditing) FontWeight.SemiBold
                                            else FontWeight.Normal
                                        )
                                        if (hasKey) {
                                            Text(" ·", color = accent, fontSize = 12.sp)
                                        }
                                    }
                                }
                            }
                            Spacer(Modifier.height(10.dp))
                        }
                    }

                    // ---- 当前服务的配置区（含删除） ----
                    item(key = "service_config") {
                        Text(
                            "${editing.displayName} 当前：$stateForEditing",
                            color = textColor,
                            fontSize = 12.sp
                        )
                        // 「使用此服务」：明确的**切换外发对象**操作
                        if (onUseService != null && editing != activeService) {
                            Spacer(Modifier.height(8.dp))
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(accent.copy(alpha = 0.10f))
                                    .clickable {
                                        onUseService(editing)
                                        input = ""
                                        onDismiss()
                                    }
                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        "使用 ${editing.displayName}",
                                        color = accent,
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.Medium
                                    )
                                    Text(
                                        "切换会撤销原服务的本批授权，已长期授权的服务可自动复核",
                                        color = secondary,
                                        fontSize = 11.sp
                                    )
                                }
                            }
                        } else if (onUseService != null && editing == activeService) {
                            Spacer(Modifier.height(8.dp))
                            Text(
                                "本批正在使用 ${activeService.displayName}",
                                color = secondary,
                                fontSize = 11.sp
                            )
                        }

                        Spacer(Modifier.height(12.dp))
                        OutlinedTextField(
                            value = input,
                            onValueChange = { input = it },
                            label = { Text("粘贴新的 Key（${editing.keyHint}，留空表示不修改）") },
                            singleLine = true,
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedTextColor = textColor,
                                unfocusedTextColor = textColor
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .focusRequester(focusRequester)
                        )
                        Spacer(Modifier.height(6.dp))
                        Text(
                            "两个服务的 Key 分开存放：在这里更换或删除只影响 ${editing.displayName}。",
                            color = secondary,
                            fontSize = 11.sp
                        )

                        // 「删除」放在**当前服务**这一块：它是一次针对该服务的破坏性动作，
                        // 与「保存/关闭」不是同一层。放底栏会和关闭争同一行（1.5× 时被挤走）。
                        if (stateForEditing != "未配置") {
                            Spacer(Modifier.height(6.dp))
                            Text(
                                "删除 ${editing.displayName} 的 Key",
                                color = danger,
                                fontSize = 12.sp,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .clickable {
                                        val deleteForService = onDeleteForService
                                        if (deleteForService != null) deleteForService(editing)
                                        else onDelete()
                                        input = ""
                                    }
                                    .padding(vertical = 6.dp, horizontal = 2.dp)
                            )
                        }
                    }
                }

                // ===== 底栏：不滚动，永远可见 =====
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 12.dp, end = 12.dp, top = 4.dp, bottom = 8.dp),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    TextButton(onClick = onDismiss) {
                        Text("关闭", color = secondary, fontSize = 14.sp)
                    }
                    Spacer(Modifier.width(4.dp))
                    TextButton(onClick = {
                        if (input.isNotBlank()) {
                            val saveForService = onSaveForService
                            if (saveForService != null) saveForService(editing, input) else onSave(input)
                        }
                        input = ""
                        onDismiss()
                    }) {
                        Text("保存", color = accent, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                    }
                }
            }
        }
    }
}

internal fun intentCheckLabel(
    progress: IntentBatchProgress?,
    summary: IntentBatchProgress.ReviewingText?,
    checked: Int,
    deferred: Int,
    total: Int?,
    assisted: Boolean,
    reviewed: Int
): String = when {
    progress is IntentBatchProgress.ReviewingText -> progress.label()
    progress == IntentBatchProgress.Stopped && summary != null -> "已暂停 · ${summary.label()}"
    assisted && progress is IntentBatchProgress.OrganizingChecked -> "正在准备文字复核"
    total == null -> "已检查 $checked 张"
    checked + deferred >= total && deferred == 0 && reviewed > 0 && assisted ->
        "本地检查完成 · 已复核 $reviewed 张"
    checked + deferred >= total && deferred == 0 -> "本地检查完成 · $checked 张"
    checked + deferred >= total -> "已检查 $checked 张 · 待补扫 $deferred 张"
    deferred > 0 -> "已检查 $checked / $total 张 · 待补扫 $deferred 张"
    else -> "已检查 $checked / $total 张"
}

private fun IntentBatchProgress.ReviewingText.label(): String =
    if (total == 0) "无需文字复核" else "文字复核 $completed / $total 张"

/** 小号提示条：用于「OCR 不可用」这类**必须让用户知道**的降级说明。 */
@Composable
fun IntentNotice(text: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            Icons.Outlined.Info,
            contentDescription = null,
            tint = Color(0xFF8E8E93),
            modifier = Modifier.size(14.dp)
        )
        Spacer(Modifier.width(6.dp))
        Text(text, color = Color(0xFF8E8E93), fontSize = 11.sp)
    }
}

internal fun intentReviewReason(verdict: com.tabula.v3.data.intent.IntentVerdict): String {
    if (!verdict.assistantUsed) return verdict.reason
    val reason = when (verdict.reason) {
        "文字辅助判断为低优先级", "文字辅助判断为应保留" -> ""
        else -> verdict.reason
    }
    val advice = when (verdict.recommendation) {
        IntentRecommendation.LOWER_PRIORITY -> "可以考虑清理"
        IntentRecommendation.KEEP -> "建议保留"
        else -> return verdict.reason
    }
    return if (reason.isBlank()) advice else "$advice · $reason"
}
