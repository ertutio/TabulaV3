package com.tabula.v3.ui.screens

import android.util.Log
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CleaningServices
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.DeleteSweep
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import coil.compose.AsyncImage
import coil.request.ImageRequest
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Badge
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tabula.v3.ui.components.TagPosition
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.ui.platform.LocalDensity
import com.tabula.v3.R
import com.tabula.v3.data.model.Album
import com.tabula.v3.data.model.ImageFile
import com.tabula.v3.data.repository.mediaIdentityKey
import com.tabula.v3.data.repository.sameCleanupMemberAs
import com.tabula.v3.ui.util.deckCleanupPrefetchRequest
import com.tabula.v3.ui.util.refreshedViewerImage
import com.tabula.v3.ui.util.refreshedCleanupMonth
import com.tabula.v3.ui.components.buildMonthInfos
import com.tabula.v3.ui.util.relocatedIndexAfterSync
import com.tabula.v3.ui.util.syncCleanupBatchToSnapshot
import com.tabula.v3.data.balance.PendingDelete
import com.tabula.v3.data.balance.Ticket
import com.tabula.v3.ui.util.syncRowsToSnapshot
import com.tabula.v3.data.repository.resolveCoverRow
import com.tabula.v3.ui.util.coverImageRequest

import com.tabula.v3.data.preferences.AlbumCleanupDisplayMode
import com.tabula.v3.data.album.consolidateAlbums
import com.tabula.v3.data.preferences.rememberAppPreferences
import com.tabula.v3.data.preferences.SwipeStyle
import com.tabula.v3.data.preferences.TagSelectionMode
import com.tabula.v3.data.preferences.TopBarDisplayMode
import com.tabula.v3.data.repository.LocalImageRepository
import com.tabula.v3.data.repository.SimilarGroup
import com.tabula.v3.data.burst.BurstSelectionRules
import androidx.compose.ui.geometry.Offset
import com.tabula.v3.ui.components.regularPanel
import com.tabula.v3.ui.components.ActionIconButton
import com.tabula.v3.ui.components.AlbumDropTarget
import com.tabula.v3.ui.components.TAGS_PER_ROW
import com.tabula.v3.ui.components.AlbumEditDialog
import com.tabula.v3.ui.components.BatchCompletionScreen
import com.tabula.v3.ui.components.CategorizedAlbumsView
import com.tabula.v3.ui.components.DraggableAlbumsGrid
import com.tabula.v3.ui.components.FixedTagBar
import com.tabula.v3.ui.components.ModeToggle
import com.tabula.v3.ui.components.SourceRect
import com.tabula.v3.ui.components.FixedTagRequest
import com.tabula.v3.ui.components.SwipeableCardStack
import com.tabula.v3.ui.components.GenieEffectOverlay
import com.tabula.v3.ui.components.rememberGenieAnimationController
import com.tabula.v3.ui.components.TopBar
import com.tabula.v3.ui.components.CardShareState
import com.tabula.v3.ui.util.rememberPhotoShareAction
import com.tabula.v3.ui.components.UndoSnackbar
import com.tabula.v3.ui.components.ViewerOverlay
import com.tabula.v3.ui.components.ViewerState
import com.tabula.v3.ui.components.LocalLiquidGlassEnabled
import com.tabula.v3.ui.theme.LocalIsDarkTheme
import com.tabula.v3.ui.theme.TabulaColors
import com.tabula.v3.ui.util.HapticFeedback
import com.tabula.v3.ui.util.clampSelectionToVisible
import com.tabula.v3.ui.util.selectAllOrClear
import com.tabula.v3.ui.util.resolveAlbumCleanupImages
import com.tabula.v3.ui.components.quickaction.QuickActionButton
import com.tabula.v3.ui.components.quickaction.rememberSafeArea
import com.tabula.v3.ui.components.AlbumCleanupBottomSheet
import com.tabula.v3.ui.components.MonthInfo
import com.tabula.v3.ui.components.AlbumSelectionSheet
import com.tabula.v3.ui.components.ArchiveDeckPhotoState
import com.tabula.v3.data.repository.AlbumCleanupEngine
import com.tabula.v3.data.repository.AlbumCleanupInfo
import com.tabula.v3.data.repository.AlbumUsageTracker
import com.tabula.v3.data.album.RecentAlbumRules
import com.tabula.v3.data.repository.AlbumCleanupBatch
import com.tabula.v3.data.repository.RecycleBinPersistenceException
import com.tabula.v3.di.CoilSetup
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import androidx.compose.runtime.DisposableEffect

/** 审计轮：currentBatch 各赋值来源诊断（uri:dateModified 列表；Log.d 级别）。 */
private fun logBatchRows(site: String, images: List<ImageFile>) {
    android.util.Log.v("DeckScreen", "currentBatch<-[$site]: " +
        images.joinToString(",") { "${it.uri}:${it.dateModified}" })
}

/**
 * Deck 屏幕状态
 */
private enum class DeckState {
    BROWSING,     // 浏览中
    COMPLETED,    // 一组完成
    EMPTY         // 无图片
}

/**
 * 主界面 (Deck Screen) - 卡片堆叠照片清理
 *
 * 核心逻辑：
 * - 从相册随机抽取 batchSize 张作为一组
 * - 滑完一组后显示总结页面
 * - 可选择"再来一组"继续
 *
 * @param allImages 所有图片列表
 * @param batchSize 每组数量
 * @param isLoading 是否正在加载
 * @param topBarDisplayMode 顶部栏显示模式
 * @param onRemove 删除（移到回收站）回调
 * @param onNavigateToTrash 导航到回收站
 * @param onNavigateToSettings 导航到设置
 */
@Composable
internal fun DeckScreen(
    allImages: List<ImageFile>,
    allImagesForCleanup: List<ImageFile> = allImages,
    batchSize: Int,
    isLoading: Boolean,
    loadingProgress: Float = 0f,
    loadingPhase: String = "正在扫描照片...",
    loadingScanned: Int = 0,
    loadingTotal: Int = 0,
    topBarDisplayMode: TopBarDisplayMode = TopBarDisplayMode.INDEX,
    // #90 第五轮：删除是延迟动作，回调必须带上**上滑那一刻**绑定的凭证
    // （照片 + 原索引 + 会话/批次 ticket）。等到超时才去取当前批次，
    // 「再来一组」之后旧批最后一张的删除就会记到新批统计上。
    onRemove: (PendingDelete, ActionReport) -> Unit,
    // #90：上滑发起删除时用于绑定会话/批次凭证（由上层提供当前值）
    currentIntentTicket: () -> Ticket = { Ticket.None },
    onKeep: (ImageFile) -> Unit = {},
    // #90：批次真正切换到新的一批后回调，用于归档本轮统计、避免上一批进入下一批判断
    onBatchAdvanced: () -> Unit = {},
    // #90：把卡片页**实际持有**的批次回报给上层——候选池与提示判定都以它为准，
    // 不能在上层另算一份"当前批次"（两份会漂移，提示就会问一个抽不出来的来源）
    onBatchChanged: (List<ImageFile>) -> Unit = {},
    onNavigateToTrash: () -> Unit,
    onNavigateToSettings: () -> Unit,
    onNavigateToAlbumDetail: (Album) -> Unit = {},
    onNavigateToAlbums: () -> Unit = {},
    showHdrBadges: Boolean = false,
    showMotionBadges: Boolean = false,
    playMotionSound: Boolean = true,
    motionSoundVolume: Int = 100,
    enableSwipeHaptics: Boolean = true,
    isAdaptiveCardStyle: Boolean = false,
    swipeStyle: SwipeStyle = SwipeStyle.SHUFFLE,
    // 标签收纳模式
    tagSelectionMode: TagSelectionMode = TagSelectionMode.SWIPE_AUTO,
    tagsPerRow: Int = TAGS_PER_ROW,
    tagSwitchSpeed: Float = 1.0f,
    // 推荐算法回调
    getRecommendedBatch: suspend (List<ImageFile>, Int) -> List<ImageFile> = { images, size -> 
        images.shuffled().take(size) 
    },
    // 推荐模式刷新触发器（用于切换算法时刷新批次）
    recommendModeRefreshKey: Int = 0,
    // 从冷却池移除照片的回调（切换算法时用于移除未浏览的照片；
    // C1/T03-DECKCOOLDOWN：传照片行，接收端按完整媒体身份键移除）
    onRemoveFromCooldown: (List<ImageFile>) -> Unit = {},
    // 相册归类相关
    albums: List<Album> = emptyList(),
    systemBuckets: List<LocalImageRepository.SystemBucket> = emptyList(),
    currentImageAlbumIds: Set<String> = emptySet(),
    onAlbumSelect: (ImageFile, Album, ActionReport) -> Unit = { _, _, _ -> },
    onCreateAlbum: (name: String, color: Long?, emoji: String?) -> Unit = { _, _, _ -> },
    // 新建图集并归档图片（用于下滑归类时选择"新建"的场景）
    onCreateAlbumAndClassify: (name: String, color: Long?, emoji: String?, ImageFile, ActionReport) -> Unit = { _, _, _, _, _ -> },
    onUndoAlbumAction: () -> Unit = {},
    onCommitArchive: () -> Unit = {},  // Snackbar 消失时提交归档
    onReorderAlbums: (List<String>) -> Unit = {},
    onSystemBucketClick: (String) -> Unit = {},
    onSyncClick: () -> Unit = {},
    lastAlbumActionName: String? = null,
    // 模式切换
    isAlbumMode: Boolean = false,
    onModeChange: (Boolean) -> Unit = {},
    // 显示/隐藏 隐藏的图集
    showHiddenAlbums: Boolean = false,
    onToggleShowHidden: () -> Unit = {},
    // 图集操作回调
    onHideAlbum: ((Album) -> Unit)? = null,  // 隐藏图集
    onExcludeAlbum: ((Album, Boolean) -> Unit)? = null,  // 屏蔽/取消屏蔽图集
    isAlbumExcluded: ((Album) -> Boolean)? = null,  // 检查图集是否被屏蔽
    // 流体云：批次剩余数量回调
    onBatchRemainingChange: (Int) -> Unit = {},
    // 快捷操作按钮
    quickActionEnabled: Boolean = false,
    leftHandButtonX: Float = 0.85f,
    leftHandButtonY: Float = 0.55f,
    onQuickActionPositionChanged: (isLeftHand: Boolean, x: Float, y: Float) -> Unit = { _, _, _ -> },
    // 图集清理模式
    albumCleanupEngine: AlbumCleanupEngine? = null,
    albumCleanupInfos: List<AlbumCleanupInfo> = emptyList(),
    onRefreshAlbumCleanupInfos: () -> Unit = {},
    // 图集清理模式状态（从 TabulaApp 传入，避免导航时丢失）
    isAlbumCleanupMode: Boolean = false,
    onAlbumCleanupModeChange: (Boolean) -> Unit = {},
    selectedCleanupAlbum: Album? = null,
    onSelectedCleanupAlbumChange: (Album?) -> Unit = {},
    // "其他图集"导航
    pinnedAlbumNames: Set<String> = emptySet(),
    onNavigateToOtherAlbums: () -> Unit = {},
    // 原图清理
    pendingCleanupCount: Int = 0,
    onCleanupSourceImages: () -> Unit = {},
    // 连拍选片（路线图第 4 项 / 审计 #87）：推荐引擎返回的真实相似组。
    // 非 null 才提供入口；组身份来自检测器的内容寻址摘要，不在这里重算。
    activeSimilarGroup: SimilarGroup? = null,
    excludedBurstKeys: Set<String> = emptySet(),
    onOpenBurstSelection: ((SimilarGroup) -> Unit)? = null,
    // 路线图 #83 第 7 项（审计 #90）：本轮整理意图提示
    intentSourceName: String? = null,
    onAcceptIntent: (() -> Unit)? = null,
    onDismissIntent: (() -> Unit)? = null,
    // 暂存清理（路线图第 1 项）：进入按来源与存入时间整理的旧图清理
    relayMarkCount: Int = 0,
    onOpenStagedCleanup: () -> Unit = {},
    batchUndo: @Composable (Modifier) -> Unit = {},
    homeIntentStatus: String? = null,
    homeIntentReasons: Map<String, String> = emptyMap(),
    onPauseHomeIntent: (() -> Unit)? = null,
    onOpenHomeIntent: (() -> Unit)? = null,
    progress: DeckProgress? = null,
    onHistory: (() -> Unit)? = null,
    libraryReady: Boolean = true,
    onStyleOffer: ((Boolean) -> Unit)? = null,
    onRetryFirstLoad: (() -> Unit)? = null,
    libraryIsCurrent: () -> Boolean = { true },
    retryOrdinary: (DeckProgress.Round, List<ImageFile>) -> List<ImageFile> = { _, _ -> emptyList() },
    restoreOrdinary: suspend (List<ImageFile>) -> List<ImageFile> = { emptyList() },
    restoredMonth: MonthInfo? = null,
    onMonthChange: (MonthInfo?) -> Unit = {}
) {
    val context = LocalContext.current
    val isDarkTheme = LocalIsDarkTheme.current
    val appPreferences = rememberAppPreferences()
    val imageLoader = remember(context) { CoilSetup.getImageLoader(context) }
    
    // 背景颜色 - 纯白/纯黑，液态玻璃效果只在卡片上
    val backgroundColor = if (isDarkTheme) Color.Black else Color(0xFFF2F2F7)

    // ========== 批次状态 ==========
    var currentBatch by remember { mutableStateOf<List<ImageFile>>(emptyList()) }
    var currentIndex by remember { mutableIntStateOf(0) }
    var markedCount by remember { mutableIntStateOf(0) }
    var deckState by remember { mutableStateOf(DeckState.BROWSING) }

    // ========== 查看器状态 ==========
    var viewerState by remember { mutableStateOf<ViewerState?>(null) }

    // ========== 相册归类状态 ==========
    var showCreateAlbumDialog by remember { mutableStateOf(false) }
    var undoGeneration by remember { mutableStateOf(0L) }
    var showUndoSnackbar by remember { mutableStateOf(false) }
    var undoMessage by remember { mutableStateOf("") }
    
    // 撤销所需的状态：记住最后一次归档操作的图片和位置
    var lastClassifiedImage by remember { mutableStateOf<ImageFile?>(null) }
    var lastClassifiedIndex by remember { mutableIntStateOf(-1) }
    var lastClassifyWasSwipe by remember { mutableStateOf(false) }  // 是否是下滑归类
    
    // ========== 删除撤销状态 ==========
    // #90 第五轮：待删除记录是一个**整体**——照片、原索引、以及上滑那一刻
    // 绑定的会话/批次凭证一起保存在 PendingDelete 里。凭证不能等到提交
    // （撤销超时 / 被下一次删除或归档顶掉）时再取，那时可能已经换批了。
    var pendingDelete by remember { mutableStateOf<PendingDelete?>(null) }
    var deleteReport by remember { mutableStateOf<ActionReport?>(null) }
    val isDeletePending = pendingDelete != null
    
    // 下滑归类模式状态（用于隐藏底部切换按钮）
    var isClassifyMode by remember { mutableStateOf(false) }
    
    // 等待归档的图片（用于新建图集时自动归档）
    var pendingClassifyImage by remember { mutableStateOf<ImageFile?>(null) }
    
    // ========== LIST_POPUP 模式：图集选择弹层状态 ==========
    var sheetPhotoKey by remember { mutableStateOf<String?>(null) }
    var showAlbumSelectionSheet by remember { mutableStateOf(false) }
    var requestedAlbum by remember { mutableStateOf<String?>(null) }
    var sheetMode by remember { mutableStateOf(tagSelectionMode) }

    // Fixed and automatic labels identify a display name only. Let the user
    // choose the actual location before removing the card or queuing a copy.
    fun chooseLocationFirst(image: ImageFile, album: Album): Boolean {
        if (currentBatch.getOrNull(currentIndex) != image || isAlbumMode ||
            deckState != DeckState.BROWSING || showAlbumSelectionSheet) return true
        if (album.copyTarget?.ambiguous != true && album.copyTarget?.confirmLocation != true &&
            systemBuckets.count { it.name == album.name } <= 1) return false
        requestedAlbum = album.id
        sheetMode = tagSelectionMode
        sheetPhotoKey = com.tabula.v3.di.cardMemoryCacheKey(image)
        showAlbumSelectionSheet = true
        return true
    }
    val archiveDeckPhoto = if (LocalLiquidGlassEnabled.current) {
        remember { ArchiveDeckPhotoState() }
    } else null

    // 用于异步初始化批次
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    var needsInitialBatch by remember { mutableStateOf(true) }

    /**
     * 提交待删除记录（#90 第五轮）：带上**记录里存的**凭证，不重取当前值。
     *
     * 三条路径都走这里——撤销超时（[UndoSnackbar] 的 onDismiss）、被下一次
     * 删除/归档顶掉时提前提交、页面进入完成态前收尾。清空记录即清除整条，
     * 照片/索引/凭证一起没了。
     */
    fun commitPendingDelete() {
        pendingDelete?.let { pending ->
            com.tabula.v3.BurstCommitTestHook.traceUndo { "deck-commit op=$undoGeneration key=${pending.image.mediaIdentityKey()}" }
            onRemove(pending, checkNotNull(deleteReport))
            deleteReport = null
        }
        pendingDelete = null
    }
    // #90 第四轮：区分"首次装载"与"旧批全部失效后的自动重取"。
    // 只有后者算真正换批（BatchChange.AUTO_REFILL_AFTER_INVALIDATION）。
    var pendingAutoRefill by remember { mutableStateOf(false) }

    // #90：把**页面实际持有**的批次回报给上层（候选池与提示判定都以它为准）。
    // currentBatch 是所有加载路径（site-1…site-10）的汇合点，所以在这里上报
    // 不会漏掉任何一条装载路径，也不会和上层的猜测漂移。
    androidx.compose.runtime.LaunchedEffect(currentBatch, isAlbumCleanupMode) {
        // 专清模式持有的是 currentCleanupBatch，不是这批普通整理的批次；
        // 那里上报空批次，上层据此不做来源意图判定。
        onBatchChanged(if (isAlbumCleanupMode) emptyList() else currentBatch)
    }
    
    // ========== 快捷操作按钮状态 ==========
    val safeArea = rememberSafeArea()
    
    // 加载下一组的状态（用于显示加载指示器）
    var isLoadingNextBatch by remember { mutableStateOf(false) }
    
    // ========== 图集清理模式状态 ==========
    var showAlbumCleanupSheet by remember { mutableStateOf(false) }
    // isAlbumCleanupMode 和 selectedCleanupAlbum 现在从外部传入（TabulaApp 级别管理）
    var analyzingAlbumId by remember { mutableStateOf<String?>(null) }
    var analysisProgress by remember { mutableStateOf(0f) }
    var currentCleanupBatch by remember { mutableStateOf<AlbumCleanupBatch?>(null) }
    var albumCleanupTotalGroups by remember { mutableIntStateOf(0) }
    var albumCleanupRemainingGroups by remember { mutableIntStateOf(0) }
    var albumCleanupTotalImages by remember { mutableIntStateOf(0) }
    var albumCleanupRemainingImages by remember { mutableIntStateOf(0) }
    var albumCleanupDisplayMode by remember { mutableStateOf(appPreferences.albumCleanupDisplayMode) }
    
    // 月份专清状态
    var selectedCleanupMonth by remember { mutableStateOf(restoredMonth) }
    var isMonthCleanupMode by remember { mutableStateOf(restoredMonth != null) }  // 区分图集清理和月份清理
    
    // 当前分析任务（用于取消快速切换时的旧任务）
    var currentAnalysisJob by remember { mutableStateOf<Job?>(null) }
    
    // 预加载的下一批（用于组切换时无缝衔接）
    var preloadedNextBatch by remember { mutableStateOf<AlbumCleanupBatch?>(null) }
    var isPreloadingNextBatch by remember { mutableStateOf(false) }
    
    var cleanupUnavailable by remember { mutableStateOf(false) }
    // The live list shrinks on archive and recycle. Keep its original size
    // until we publish a different group, including on the completion page.
    var cleanupBatchSize by remember { mutableIntStateOf(0) }
    var confirmRebuild by remember { mutableStateOf<String?>(null) }
    var cleanupVersion by remember { mutableIntStateOf(0) }
    var changeBatchDialog by remember { mutableStateOf(false) }
    val activeTarget = if (!isAlbumCleanupMode) null else if (isMonthCleanupMode) {
        selectedCleanupMonth?.cleanupAlbumId
    } else selectedCleanupAlbum?.id
    val latestTarget by androidx.compose.runtime.rememberUpdatedState(activeTarget)
    var cleanupReadFailed by remember(activeTarget, cleanupVersion) { mutableStateOf(false) }
    var cleanupRetry by remember { mutableIntStateOf(0) }
    val currentLibrary by androidx.compose.runtime.rememberUpdatedState(allImagesForCleanup)
    val currentCandidates by androidx.compose.runtime.rememberUpdatedState(allImages)
    val canPublish by androidx.compose.runtime.rememberUpdatedState(libraryReady)
    val round = if (isAlbumCleanupMode) null else progress?.current
    val decisions = remember(activeTarget, cleanupVersion) {
        progress?.interruptedCleanup?.takeIf { it.owner == activeTarget }?.decisions ?: CleanupDecisions()
    }
    val batchOwner: Any = round ?: decisions
    val latestOwner by androidx.compose.runtime.rememberUpdatedState(batchOwner)
    fun beginAction(row: ImageFile): ActionReport =
        if (isAlbumCleanupMode) decisions.pending(row) else round?.pending(row) ?: { _, _ -> }
    val settling = showUndoSnackbar || decisions.pending > 0 || (round?.receipt?.pending ?: 0) > 0
    val busy = isLoadingNextBatch || settling || analyzingAlbumId != null
    // A recycled ID, a moved row, or a previous permission snapshot is not an undo target.
    fun stillVisible(row: ImageFile): Boolean = canPublish &&
        currentLibrary.singleOrNull { it.id == row.id && it.volumeName == row.volumeName } == row

    // A snapshot may shrink on the way back from Settings. Never persist the previous
    // pool as the initial result of an empty or failed query.
    LaunchedEffect(round, libraryReady, currentBatch, currentIndex, deckState, pendingDelete, showUndoSnackbar) {
        if (libraryReady && !isLoading && !needsInitialBatch && round != null) {
            val tail = if (deckState == DeckState.COMPLETED) emptyList() else currentBatch.drop(currentIndex)
            round.position(tail)
        }
    }

    // Previous cards are still available for recall and undo. They must not
    // become the front card again when the last outstanding action is accepted.
    fun removeFront(image: ImageFile, site: String) {
        if (currentBatch.getOrNull(currentIndex) != image) return
        currentBatch = currentBatch.toMutableList().apply { removeAt(currentIndex) }
        logBatchRows(site, currentBatch)
        if (currentIndex >= currentBatch.size) {
            if (enableSwipeHaptics) HapticFeedback.doubleTap(context)
            deckState = DeckState.COMPLETED
        }
    }

    fun acceptKeep(image: ImageFile) {
        round?.keep(image)
        onKeep(image)
    }

    // No currently accessible batch does not imply that unfinished groups were reviewed.
    fun showCleanupAvailability(cleanupId: String) {
        currentCleanupBatch = null
        preloadedNextBatch = null
        currentBatch = emptyList()
        currentIndex = 0
        needsInitialBatch = false
        albumCleanupTotalGroups = albumCleanupEngine?.getTotalGroups(cleanupId) ?: 0
        albumCleanupRemainingGroups = albumCleanupEngine?.getRemainingGroups(cleanupId) ?: 0
        albumCleanupTotalImages = albumCleanupEngine?.getTotalImages(cleanupId) ?: 0
        albumCleanupRemainingImages = albumCleanupEngine?.getRemainingImages(cleanupId) ?: 0
        cleanupUnavailable = albumCleanupEngine?.isAlbumCompleted(cleanupId) != true
        deckState = if (!cleanupUnavailable) {
            DeckState.COMPLETED
        } else {
            DeckState.BROWSING
        }
    }
    // Store the position in the persisted group order. Removed cards shorten
    // currentBatch but must not shift the checkpoint inside the original group.
    LaunchedEffect(activeTarget, currentIndex, currentBatch, currentCleanupBatch,
        settling, decisions.failures, libraryReady, deckState) {
        val batch = currentCleanupBatch ?: return@LaunchedEffect
        val id = activeTarget ?: return@LaunchedEffect
        // A displayed next card is provisional until the preceding action
        // has completed. Keep the saved position at the last confirmed row.
        if (!libraryReady || settling || decisions.failures.isNotEmpty() ||
            deckState != DeckState.BROWSING || currentBatch.isEmpty() || !libraryIsCurrent()) return@LaunchedEffect
        val front = currentBatch.getOrNull(currentIndex) ?: return@LaunchedEffect
        if (allImagesForCleanup.none { it.sameCleanupMemberAs(front) }) return@LaunchedEffect
        val index = batch.images.indexOfFirst { it.mediaIdentityKey() == front.mediaIdentityKey() }
        if (index >= 0) albumCleanupEngine?.saveCheckpoint(id, batch.groupIds, index)
    }
    LaunchedEffect(selectedCleanupMonth) { onMonthChange(selectedCleanupMonth) }

    val latestRemove by androidx.compose.runtime.rememberUpdatedState(onRemove)
    val latestCommitArchive by androidx.compose.runtime.rememberUpdatedState(onCommitArchive)

    val retainInterruptedGroup by androidx.compose.runtime.rememberUpdatedState {
        val group = currentCleanupBatch
        if (activeTarget != null && group != null &&
            (decisions.pending != 0 || decisions.failures.isNotEmpty())
        ) {
            progress?.interruptedCleanup = InterruptedCleanup(
                activeTarget, group, currentBatch, currentIndex, deckState == DeckState.COMPLETED,
                markedCount, cleanupBatchSize, decisions
            )
        }
    }

    // 使用 Unit 作为 key，确保只在组件销毁时触发一次
    DisposableEffect(Unit) {
        onDispose {
            retainInterruptedGroup()
            // The snackbar clock is cancelled with this composition. Settle the
            // remaining receipt once if navigation removes the Deck.
            if (showUndoSnackbar) {
                val deletion = pendingDelete
                showUndoSnackbar = false
                pendingDelete = null
                if (deletion != null) {
                    com.tabula.v3.BurstCommitTestHook.traceUndo { "deck-dispose op=$undoGeneration key=${deletion.image.mediaIdentityKey()}" }
                    latestRemove(deletion, checkNotNull(deleteReport))
                } else latestCommitArchive()
            }

        }
    }
    
    // 监听批次剩余数量变化，通知流体云
    androidx.compose.runtime.LaunchedEffect(currentBatch, currentIndex, deckState) {
        val remaining = if (deckState == DeckState.BROWSING && currentBatch.isNotEmpty()) {
            (currentBatch.size - currentIndex - 1).coerceAtLeast(0)
        } else {
            0
        }
        onBatchRemainingChange(remaining)
    }
    
    // 图集/月份清理模式：预加载下一批（当剩余 ≤3 张时开始预加载）
    // 只预加载下一批的前 3 张图片，避免内存压力
    androidx.compose.runtime.LaunchedEffect(currentBatch, currentIndex, isAlbumCleanupMode, preloadedNextBatch, currentCleanupBatch, isMonthCleanupMode, activeTarget, cleanupVersion, allImagesForCleanup, libraryReady) {
        val version = cleanupVersion
        if (!libraryReady || analyzingAlbumId != null) return@LaunchedEffect
        if (!isAlbumCleanupMode || albumCleanupEngine == null) return@LaunchedEffect
        if (isPreloadingNextBatch || preloadedNextBatch != null) return@LaunchedEffect
        if (currentCleanupBatch == null) return@LaunchedEffect
        
        // 获取当前清理的 ID 和图片列表（支持图集和月份两种模式）
        val cleanupId: String?
        val cleanupImages: List<ImageFile>
        
        if (isMonthCleanupMode && selectedCleanupMonth != null) {
            cleanupId = selectedCleanupMonth?.cleanupAlbumId
            cleanupImages = selectedCleanupMonth?.images ?: emptyList()
        } else if (!isMonthCleanupMode && selectedCleanupAlbum != null) {
            val album = selectedCleanupAlbum!!
            cleanupId = album.id
            cleanupImages = resolveAlbumCleanupImages(album, allImagesForCleanup)
        } else {
            return@LaunchedEffect
        }
        
        if (cleanupId == null) return@LaunchedEffect
        
        val remaining = (currentBatch.size - currentIndex - 1).coerceAtLeast(0)
        // 【性能优化】更积极的预加载：从 ≤3 改成 ≤5，给预加载更多时间完成
        if (remaining <= 5) {
            // 开始预加载下一批
            isPreloadingNextBatch = true
            // N2（活性，2026-11-08 登记）：标志复位放入 finally——getNextBatch 为
            // 挂起调用，被取消时若不复位将永久拦截本会话的清理预取（实时获取
            // 兜底仍在，但预取通道失效）。
            try {
                // 预取下一批数据，排除当前正在处理的组（避免重复）
                // 分析范围仍是当前图集/月；已保存成员的访问与版本校验使用完整快照，
                // 避免外部编辑跨月或移动图集后把仍可访问的成员误判为权限缺席。
                val currentGroupIds = currentCleanupBatch?.groupIds ?: emptyList()
                val canPrefetch = {
                    version == cleanupVersion && latestTarget == cleanupId &&
                        currentGroupIds == currentCleanupBatch?.groupIds && canPublish &&
                        currentLibrary === allImagesForCleanup && libraryIsCurrent()
                }
                val nextBatch = albumCleanupEngine.getNextBatch(
                    cleanupId, cleanupImages, currentGroupIds, allImagesForCleanup, canCommit = canPrefetch
                )
                if (nextBatch != null && canPrefetch()) {
                    preloadedNextBatch = nextBatch

                    // 只预加载前 3 张图片，使用低优先级
                    nextBatch.images.take(3).forEach { image ->
                        // T06：预取请求规格统一走 deckCleanupPrefetchRequest
                        // （cardMemoryCacheKey 身份/版本键 + cardLoadSize 卡片规格），
                        // 使下一批卡片显示请求真正命中预取条目
                        imageLoader.enqueue(deckCleanupPrefetchRequest(context, image))
                    }
                }
            } catch (failure: RecycleBinPersistenceException) {
                // A failed prefetch does not invalidate the current card or checkpoint.
                // The normal restore path fetches the next batch on demand.
                Log.w("DeckScreen", "Cleanup prefetch could not read recycle bin", failure)
            } finally {
                isPreloadingNextBatch = false
            }
        }
    }

    // 图集/月份清理模式恢复：当从设置返回时，状态已保持但批次数据需要重新加载
    LaunchedEffect(activeTarget, selectedCleanupAlbum, allImagesForCleanup, isLoading,
        currentCleanupBatch, libraryReady, settling, cleanupRetry) {
        if (!libraryReady || settling) return@LaunchedEffect
        // 如果处于清理模式，但批次数据为空（组件重建后丢失），需要恢复
        if (isAlbumCleanupMode && currentCleanupBatch == null && 
            !isLoading && albumCleanupEngine != null) {
            cleanupReadFailed = false
            val snapshot = currentLibrary
            
            // 根据是月份清理还是图集清理，获取对应的 ID 和图片列表
            val cleanupId: String?
            var cleanupImages: List<ImageFile>
            val cleanupName: String?
            
            if (isMonthCleanupMode && selectedCleanupMonth != null) {
                // 月份清理模式
                cleanupId = selectedCleanupMonth?.cleanupAlbumId
                cleanupImages = selectedCleanupMonth?.images ?: emptyList()
                cleanupName = selectedCleanupMonth?.displayName
                val rebuilt = refreshedCleanupMonth(selectedCleanupMonth!!, allImagesForCleanup)
                selectedCleanupMonth = rebuilt
                cleanupImages = rebuilt.images
            } else if (!isMonthCleanupMode && selectedCleanupAlbum != null) {
                // 图集清理模式
                val album = selectedCleanupAlbum!!
                cleanupId = album.id
                cleanupImages = resolveAlbumCleanupImages(album, allImagesForCleanup)
                cleanupName = album.name
            } else {
                // 没有有效的清理目标，退出
                return@LaunchedEffect
            }

            val paused = progress?.interruptedCleanup
            if (paused != null && paused.owner == cleanupId && paused.decisions === decisions) {
                progress.interruptedCleanup = null
                // Never republish a card from a different photo revision. The
                // persistent checkpoint remains authoritative if visibility changed.
                val rows = paused.remaining.mapNotNull { old ->
                    allImagesForCleanup.singleOrNull { it.sameCleanupMemberAs(old) }
                }
                if (rows.size == paused.remaining.size) {
                    currentCleanupBatch = paused.batch
                    currentBatch = rows
                    currentIndex = paused.index
                    markedCount = paused.marked
                    cleanupBatchSize = paused.size
                    deckState = if (paused.completed) DeckState.COMPLETED else DeckState.BROWSING
                    needsInitialBatch = false
                    albumCleanupTotalGroups = albumCleanupEngine.getTotalGroups(paused.owner)
                    albumCleanupRemainingGroups = albumCleanupEngine.getRemainingGroups(paused.owner)
                    albumCleanupTotalImages = albumCleanupEngine.getTotalImages(paused.owner)
                    albumCleanupRemainingImages = albumCleanupEngine.getRemainingImages(paused.owner)
                    return@LaunchedEffect
                }
            }
            if (cleanupId == null || (cleanupImages.isEmpty() && albumCleanupEngine.getTotalGroups(cleanupId) < 0)) {
                // 任务 A：清空可能源于权限收窄/外部删除（暂时不可见）——存在
                // 断点即持有会话（隐藏照片、保留断点与未处理意图），访问恢复
                // 后经本 effect 续接；无断点才退出清理
                val hasHeldIntent = cleanupId != null && albumCleanupEngine.getCheckpoint(cleanupId) != null
                if (hasHeldIntent) {
                    showCleanupAvailability(checkNotNull(cleanupId))
                } else {
                    onAlbumCleanupModeChange(false)
                    onSelectedCleanupAlbumChange(null)
                    selectedCleanupMonth = null
                    isMonthCleanupMode = false
                }
                return@LaunchedEffect
            }
            
            android.util.Log.d("DeckScreen", "Restoring cleanup mode for: $cleanupName")
            
            // A missing checkpoint permits starting another group. A failed read
            // or an inaccessible checkpoint does not.
            val version = cleanupVersion
            val canRestore = {
                version == cleanupVersion && latestTarget == cleanupId &&
                    canPublish && currentLibrary === snapshot && libraryIsCurrent()
            }
            val loaded = try {
                val checkpoint = albumCleanupEngine.getCheckpointBatch(cleanupId, cleanupImages,
                    latestSnapshot = snapshot, canCommit = canRestore)
                if (!canRestore()) return@LaunchedEffect
                if (checkpoint != null || albumCleanupEngine.getCheckpoint(cleanupId) != null) {
                    checkpoint
                } else {
                    albumCleanupEngine.getNextBatch(cleanupId, cleanupImages,
                        latestSnapshot = snapshot, canCommit = canRestore)?.let { it to 0 }
                }
            } catch (failure: RecycleBinPersistenceException) {
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                Log.w("DeckScreen", "Cleanup batch could not read recycle bin", failure)
                if (canRestore()) cleanupReadFailed = true
                return@LaunchedEffect
            }
            if (!canRestore()) return@LaunchedEffect
            if (loaded == null) {
                showCleanupAvailability(cleanupId)
                if (albumCleanupEngine.getCheckpoint(cleanupId) == null) onRefreshAlbumCleanupInfos()
                return@LaunchedEffect
            }
            cleanupUnavailable = false
            val (batch, savedIndex) = loaded
            currentCleanupBatch = batch
            cleanupBatchSize = batch.images.size
            currentBatch = batch.images.also { logBatchRows("batch-site-1", it) }
            currentIndex = savedIndex
            markedCount = 0
            deckState = DeckState.BROWSING
            needsInitialBatch = false
            albumCleanupTotalGroups = albumCleanupEngine.getTotalGroups(cleanupId)
            albumCleanupRemainingGroups = albumCleanupEngine.getRemainingGroups(cleanupId)
            albumCleanupTotalImages = albumCleanupEngine.getTotalImages(cleanupId)
            albumCleanupRemainingImages = albumCleanupEngine.getRemainingImages(cleanupId)
        }
    }

    var lastRecommendModeRefreshKey by remember { mutableIntStateOf(recommendModeRefreshKey) }

    // 异步初始化批次
    androidx.compose.runtime.LaunchedEffect(allImages, isLoading, needsInitialBatch, libraryReady, isAlbumCleanupMode, recommendModeRefreshKey, settling) {
        if (settling || !libraryReady) return@LaunchedEffect
        android.util.Log.d("DeckScreen", "LaunchedEffect: allImages.size=${allImages.size}, isLoading=$isLoading, needsInitialBatch=$needsInitialBatch, currentBatch.isEmpty=${currentBatch.isEmpty()}")
        // 图集清理模式下跳过全局批次初始化
        if (isAlbumCleanupMode) return@LaunchedEffect
        if (currentBatch.isEmpty() && allImages.isNotEmpty() && !isLoading && needsInitialBatch) {
            android.util.Log.d("DeckScreen", "Starting batch fetch...")
            try {
                val tail = if (pendingAutoRefill) emptyList() else restoreOrdinary(allImages)
                val newBatch = tail.ifEmpty { getRecommendedBatch(allImages, batchSize) }
                android.util.Log.d("DeckScreen", "Got batch: size=${newBatch.size}")
                
                lastRecommendModeRefreshKey = recommendModeRefreshKey
                // 只有成功获取后才设置 needsInitialBatch = false
                needsInitialBatch = false
                
                if (newBatch.isNotEmpty()) {
                    currentBatch = newBatch.also { logBatchRows("batch-site-3", it) }
                    currentIndex = 0
                    markedCount = 0
                    deckState = DeckState.BROWSING
                    // #90 第四轮：本条路径既是"首次装载"也是"旧批全部失效后的
                    // 自动重取"。只有后者是真正的换批（清上一批统计、换批次标识）；
                    // 首次装载不换。判据由失效点埋下的 pendingAutoRefill 给出，
                    // 语义映射集中在 BatchChange，装载点不各自猜。
                    if (pendingAutoRefill) {
                        pendingAutoRefill = false
                        onBatchAdvanced()
                    }
                } else {
                    // 如果推荐结果为空（例如都在冷却中），直接显示完成状态
                    deckState = DeckState.COMPLETED
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                // 协程被取消（例如组件重新创建），不做处理，让下次LaunchedEffect重试
                android.util.Log.d("DeckScreen", "Batch fetch cancelled, will retry")
            } catch (e: Exception) {
                android.util.Log.e("DeckScreen", "Error fetching batch", e)
                needsInitialBatch = false  // 出错时也设置，避免无限重试
            }
        }
    }

    // 监听推荐模式切换，实时刷新批次
    // 用于在设置中切换算法后，卡片界面立即显示新算法的推荐结果
    // A media refresh can cancel a suspended request. Only consume the key after
    // publication, so resuming on the new snapshot still performs the switch.
    LaunchedEffect(recommendModeRefreshKey, settling, libraryReady, isAlbumCleanupMode,
        isLoading, allImages, needsInitialBatch) {
        if (settling || !libraryReady || isAlbumCleanupMode || isLoading ||
            allImages.isEmpty() || needsInitialBatch ||
            lastRecommendModeRefreshKey == recommendModeRefreshKey
        ) return@LaunchedEffect
        
        android.util.Log.d("DeckScreen", "Recommend mode changed, refreshing batch...")
        
        // 显示加载状态，避免切换时的视觉闪烁
        isLoadingNextBatch = true
        
        try {
            // 将当前批次中未浏览的照片从冷却池中移除
            // 只针对随机漫步模式的单张照片冷却池有效
            // 相似推荐模式使用的是组冷却池，这里的移除对其无影响
            // 
            // currentIndex 是当前正在看的照片索引：
            // - 索引 0 到 currentIndex 的照片用户已经看过，保留在冷却池
            // - 索引 currentIndex+1 及之后的照片用户还没看，从冷却池移除
            if (currentBatch.isNotEmpty() && currentIndex < currentBatch.size) {
                val unviewedImages = currentBatch.drop(currentIndex + 1)
                if (unviewedImages.isNotEmpty()) {
                    android.util.Log.d("DeckScreen", "Removing ${unviewedImages.size} unviewed images from cooldown")
                    // 在 IO 线程执行移除操作，commit() 会同步完成；
                    // C1/T03-DECKCOOLDOWN：传行而非裸 ID，跨卷同 ID 他卷已看记录不受影响
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        onRemoveFromCooldown(unviewedImages)
                    }
                }
            }
            
            // 获取新的批次
            val newBatch = getRecommendedBatch(allImages, batchSize)
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            lastRecommendModeRefreshKey = recommendModeRefreshKey
            if (newBatch.isNotEmpty()) {
                currentBatch = newBatch.also { logBatchRows("batch-site-4", it) }
                currentIndex = 0
                markedCount = 0
                deckState = DeckState.BROWSING
                android.util.Log.d("DeckScreen", "Got new batch after mode change: size=${newBatch.size}")
            } else {
                currentBatch = emptyList()
                currentIndex = 0
                markedCount = 0
                deckState = DeckState.COMPLETED
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            // 协程被取消（例如用户快速切换页面），不做处理
            android.util.Log.d("DeckScreen", "Batch refresh cancelled")
            throw e  // 必须重新抛出 CancellationException
        } catch (e: Exception) {
            android.util.Log.e("DeckScreen", "Error fetching batch after mode change", e)
            // 出错时保持当前批次，不影响用户体验
        } finally {
            isLoadingNextBatch = false
        }
    }

    // 开始新一组
    fun startNewBatch(replace: Boolean = false) {
        if (busy || isLoadingNextBatch || !libraryReady || !libraryIsCurrent() ||
            batchOwner !== latestOwner || (round?.receipt?.pending ?: 0) > 0) return
        
        scope.launch {
            isLoadingNextBatch = true
            try {
                val failed = if (!replace && round != null && round.receipt.failed > 0) {
                    retryOrdinary(round, allImages)
                } else emptyList()
                val newBatch = failed.ifEmpty { getRecommendedBatch(allImages, batchSize) }
                // A button-initiated request can outlive this composition's pool:
                // unlike the entry effects it isn't restarted by a media refresh.
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                if (!canPublish || !libraryIsCurrent() || currentCandidates !== allImages ||
                    batchOwner !== latestOwner
                ) return@launch
                if (newBatch.isNotEmpty()) {
                    currentBatch = newBatch.also { logBatchRows("batch-site-5", it) }
                    currentIndex = 0
                    markedCount = 0
                    deckState = DeckState.BROWSING
                    // #90：新批次真正装载成功后才归档上一批统计
                    onBatchAdvanced()
                } else {
                    deckState = DeckState.COMPLETED
                }
            } finally {
                isLoadingNextBatch = false
            }
        }
    }
    
    // A gesture finishes the visible deck first. Completing the persisted
    // group is a separate step, after undo and every outstanding write.
    LaunchedEffect(activeTarget, currentCleanupBatch, deckState, settling, libraryReady,
        decisions.failures, allImagesForCleanup) {
        val engine = albumCleanupEngine ?: return@LaunchedEffect
        val owner = activeTarget ?: return@LaunchedEffect
        val completed = currentCleanupBatch ?: return@LaunchedEffect
        if (!libraryReady || settling || !libraryIsCurrent()) return@LaunchedEffect
        if (decisions.failures.isNotEmpty()) {
            val failed = decisions.failures
            decisions.clearFailures()
            val retry = failed.mapNotNull { old -> currentLibrary.singleOrNull { it.sameCleanupMemberAs(old) } }
            if (retry.size != failed.size) {
                showCleanupAvailability(owner)
                return@LaunchedEffect
            }
            currentBatch = (retry + currentBatch).distinctBy { it.mediaIdentityKey() }
            currentIndex = 0
            deckState = DeckState.BROWSING
            return@LaunchedEffect
        }
        if (deckState != DeckState.COMPLETED) return@LaunchedEffect
        if (currentBatch.any { old -> currentLibrary.none { it.sameCleanupMemberAs(old) } }) {
            showCleanupAvailability(owner)
            return@LaunchedEffect
        }
        engine.markGroupsProcessed(owner, completed.groupIds)
        engine.clearCheckpoint(owner)
        albumCleanupRemainingGroups = engine.getRemainingGroups(owner)
        albumCleanupRemainingImages = engine.getRemainingImages(owner)
        val next = preloadedNextBatch?.let { syncCleanupBatchToSnapshot(it, currentLibrary) }
            ?.takeIf { it.images.isNotEmpty() && it.groupIds == preloadedNextBatch?.groupIds }
        cleanupVersion++
        preloadedNextBatch = null
        currentCleanupBatch = next
        currentBatch = next?.images.orEmpty()
        currentIndex = 0
        if (next != null) {
            cleanupBatchSize = next.images.size
            markedCount = 0
            deckState = DeckState.BROWSING
        } else if (engine.isAlbumCompleted(owner)) {
            showCleanupAvailability(owner)
            onRefreshAlbumCleanupInfos()
        } else {
            // The keyed restore effect will fetch a fresh batch for this owner.
            deckState = DeckState.BROWSING
        }
    }

    // C4/T07：回前台刷新（mediaAccessRevision）产生的新快照向可见消费面同步
    //（P2 复审项，纯逻辑见 ui/util/ForegroundRefreshSync）——完整媒体身份
    // 键（卷|ID，O5③ 同口径）。本 effect 声明在完成确认逻辑
    // 之后：不可访问的未处理组保持待恢复，不按用户完成标记。
    // · 普通批次：存活行替换为快照最新 ImageFile（dateModified/尺寸随外部
    //   编辑更新），失效行剔除、顺序保持、currentIndex 对齐（钳制同 deck
    //   移除路径约定）；剪空走 needsInitialBatch 重新取批。
    // · 清理批次：仅保留待处理成员完整可见的组，按组重建边界；缺席组
    //   保留持久处理意图，月份成员从完整新池重建。
    // · 大图查看器：viewerState.image 按新快照校验——身份仍存在则更新图片
    //   对象（保持查看位置），已失效则关闭查看器。
    androidx.compose.runtime.LaunchedEffect(allImages, allImagesForCleanup, isLoading) {
        val pool = if (allImagesForCleanup.isNotEmpty()) allImagesForCleanup else allImages
        // 尚未加载完成：等待首次加载。pool 为空且加载已完成 = 有效空快照（全部
        // 照片被外部删除/权限收窄至空）：各面按空池同步——查看器关闭、批次
        // 清空、清理会话转入持有（不标记完成、不清断点），访问恢复后续接
        if (pool.isEmpty() && isLoading) return@LaunchedEffect

        // C-2/C-3 顺序：预取与月份快照先同步，再处理活动批次。
        preloadedNextBatch?.let { batch ->
            val synced = syncCleanupBatchToSnapshot(batch, pool)
            // 预取批整批失效：直接丢弃（预取 effect 会在刷新后的池上重取；
            // 保留空批会被完成通道消费成空界面）
            preloadedNextBatch = if (synced.images.isEmpty() || synced.groupIds != batch.groupIds) null else synced
        }
        selectedCleanupMonth?.let { month ->
            selectedCleanupMonth = refreshedCleanupMonth(month, pool)
        }
        // The last committed bin entry may remove the final row from the
        // projection. Let the completion effect settle that exact group.
        if (isAlbumCleanupMode && deckState == DeckState.COMPLETED) return@LaunchedEffect
        currentCleanupBatch?.let { batch ->
            val synced = syncCleanupBatchToSnapshot(batch, pool, currentBatch)
            if (synced !== batch) {
                if (synced.images.isEmpty() || synced.groupIds != batch.groupIds) {
                    // 任务 A：批次行整体不可见 ≠ 用户完成——快照缺席区分不了
                    // 外部删除与权限收窄，不得按完成语义标记组。转入持有：
                    // 清运行态批次（恢复通道在访问恢复后按断点/最新快照续接）、
                    // 保留断点与未处理意图、隐藏不可操作照片
                    currentCleanupBatch = null
                    currentBatch = emptyList()
                    currentIndex = 0
                    preloadedNextBatch = null
                    deckState = DeckState.BROWSING
                } else {
                    currentCleanupBatch = synced
                }
            }
        }
        if (currentBatch.isNotEmpty()) {
            // deck 空间同步（C-1：与清理空间分列——deck 已剔除用户已处理行，
            // 清理批仍含之，两空间索引互不可算；索引按当前行身份在同步后
            // 列表中重定位）
            val refreshedDeck = syncRowsToSnapshot(currentBatch, pool)
            val allowedKeys = currentCleanupBatch?.images?.map { it.mediaIdentityKey() }?.toSet()
            val syncedDeck = if (isAlbumCleanupMode && allowedKeys != null) {
                refreshedDeck.filter { it.mediaIdentityKey() in allowedKeys }
            } else refreshedDeck
            if (syncedDeck != currentBatch) {
                if (syncedDeck.isEmpty()) {
                    // deck 可见行全部失效：清理模式下转入持有（同上，不标记
                    // 不清断点）；普通模式清空待重取
                    if (isAlbumCleanupMode && currentCleanupBatch != null) {
                        currentCleanupBatch = null
                        currentBatch = emptyList()
                        currentIndex = 0
                        deckState = DeckState.BROWSING
                    } else {
                        // 旧批可见行全部失效（图库变化 / 权限收窄）：
                        // 清空并标记"这次重取是换批"，由装载点消费
                        currentIndex = 0
                        currentBatch = syncedDeck.also { logBatchRows("batch-site-7", it) }
                        needsInitialBatch = true
                        pendingAutoRefill = true
                    }
                } else {
                    currentIndex = relocatedIndexAfterSync(currentBatch, syncedDeck, currentIndex)
                        .coerceIn(0, syncedDeck.lastIndex)
                    currentBatch = syncedDeck.also { logBatchRows("batch-site-8", it) }
                }
            }
        }

        viewerState?.let { state ->
            val refreshed = refreshedViewerImage(state.image, pool)
            if (refreshed == null) {
                Log.d("DeckScreen", "viewer dismissed: image missing from latest snapshot uri=${state.image.uri}")
                viewerState = null
            } else if (refreshed != state.image) {
                viewerState = state.copy(image = refreshed)
            }
        }
    }

    // 图集清理选择弹窗
    // 抽取图集清理启动逻辑为共用函数
    // Picker choices remain drafts until a matching batch has been resolved.
    fun cancelSelection() {
        currentAnalysisJob?.cancel()
        analyzingAlbumId = null
        showAlbumCleanupSheet = false
    }

    fun openTarget(album: Album, month: MonthInfo? = null, reset: Boolean = false) {
        val engine = albumCleanupEngine ?: return
        if (busy || !libraryReady) return
        currentAnalysisJob?.cancel()
        val id = album.id
        val snapshot = allImagesForCleanup
        currentAnalysisJob = scope.launch {
            analyzingAlbumId = id
            analysisProgress = 0f
            try {
                val currentMonth = month?.let { refreshedCleanupMonth(it, snapshot) }
                val rows = currentMonth?.images ?: resolveAlbumCleanupImages(album, snapshot)
                if (rows.isEmpty() && (reset || engine.getTotalGroups(id) < 0)) {
                    Toast.makeText(context, "没有可整理的照片", Toast.LENGTH_SHORT).show()
                    return@launch
                }
                val version = cleanupVersion
                val canSelect = {
                    version == cleanupVersion && analyzingAlbumId == id &&
                        canPublish && currentLibrary === snapshot && libraryIsCurrent()
                }
                if (reset || engine.getTotalGroups(id) < 0) {
                    var published = false
                    engine.analyzeAlbum(album, rows, reset, canCommit = canSelect).collect {
                        analysisProgress = it
                        published = it == 1f
                    }
                    if (!published) {
                        Toast.makeText(context, "图库已更新，请重新选择", Toast.LENGTH_SHORT).show()
                        return@launch
                    }
                }
                val checkpoint = if (reset) null else engine.getCheckpointBatch(
                    id, rows, latestSnapshot = snapshot, canCommit = canSelect
                )
                val held = checkpoint == null && !reset && engine.getCheckpoint(id) != null
                val batch = if (held || !canSelect()) null else checkpoint?.first ?: engine.getNextBatch(
                    id, rows, latestSnapshot = snapshot, canCommit = canSelect
                )
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                if (!canSelect()) {
                    Toast.makeText(context, "图库已更新，请重新选择", Toast.LENGTH_SHORT).show()
                    return@launch
                }
                cleanupVersion++
                cleanupUnavailable = false
                preloadedNextBatch = null
                isMonthCleanupMode = month != null
                selectedCleanupMonth = currentMonth
                onMonthChange(currentMonth)
                onSelectedCleanupAlbumChange(if (month == null) album else null)
                onAlbumCleanupModeChange(true)
                needsInitialBatch = false
                cleanupBatchSize = batch?.images?.size ?: 0
                if (batch == null) {
                    showCleanupAvailability(id)
                } else {
                    currentCleanupBatch = batch
                    currentBatch = batch.images
                    currentIndex = checkpoint?.second ?: 0
                    markedCount = 0
                    deckState = DeckState.BROWSING
                    albumCleanupTotalGroups = engine.getTotalGroups(id)
                    albumCleanupRemainingGroups = engine.getRemainingGroups(id)
                    albumCleanupTotalImages = engine.getTotalImages(id)
                    albumCleanupRemainingImages = engine.getRemainingImages(id)
                }
                onRefreshAlbumCleanupInfos()
                showAlbumCleanupSheet = false
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                throw cancel
            } catch (failure: RecycleBinPersistenceException) {
                Log.w("DeckScreen", "Could not read recycle bin while opening cleanup", failure)
                Toast.makeText(context, "无法读取回收站记录，请重试", Toast.LENGTH_LONG).show()
            } catch (failure: Exception) {
                Log.e("DeckScreen", "Could not open cleanup batch", failure)
                Toast.makeText(context, "未能载入，请重新选择", Toast.LENGTH_SHORT).show()
            } finally {
                if (analyzingAlbumId == id) analyzingAlbumId = null
            }
        }
    }

    fun startNextCleanupBatch() {
        val engine = albumCleanupEngine ?: return
        val owner = activeTarget ?: return
        if (busy || !libraryReady) return
        if (!engine.isAlbumCompleted(owner)) {
            val month = selectedCleanupMonth
            if (isMonthCleanupMode && month != null) openTarget(month.toVirtualAlbum(), month)
            else selectedCleanupAlbum?.let { openTarget(it) }
            return
        }
        // An automatic target change must use the exact same checkpoint/held logic
        // as explicit selection. A stale list must not pick the completed owner.
        val next = albumCleanupInfos.filter {
            !isMonthCleanupMode && it.album.id != owner && !it.isCompleted && it.remainingGroups > 0
        }.randomOrNull()
        if (next == null) {
            onRefreshAlbumCleanupInfos()
            showAlbumCleanupSheet = true
        } else openTarget(next.album)
    }

    fun switchToGlobal() {
        if (busy) return
        currentAnalysisJob?.cancel()
        analyzingAlbumId = null
        showAlbumCleanupSheet = false
        if (!isAlbumCleanupMode) return
        cleanupVersion++
        cleanupUnavailable = false
        preloadedNextBatch = null
        // 切换回全局整理模式
        onAlbumCleanupModeChange(false)
        onSelectedCleanupAlbumChange(null)
        selectedCleanupMonth = null  // 重置月份选择
        isMonthCleanupMode = false   // 重置月份清理模式标识
        currentCleanupBatch = null
        albumCleanupEngine?.exitCleanupMode()
        showAlbumCleanupSheet = false
        // 清空当前批次并重置索引，触发 LaunchedEffect 重新加载全局批次
        currentBatch = emptyList()
        currentIndex = 0
        markedCount = 0
        deckState = DeckState.BROWSING  // 重置为浏览状态，避免显示"完成"页面
        needsInitialBatch = true
    }

    // 等首页有真实内容或已确认空库。保留正在进行的整理、确认窗口与查看器的优先级。
    if (onStyleOffer != null && libraryReady && !isLoading && !busy && !isAlbumMode &&
        !isAlbumCleanupMode && activeTarget == null && viewerState == null &&
        !showAlbumSelectionSheet && !showCreateAlbumDialog && !showAlbumCleanupSheet &&
        confirmRebuild == null && !changeBatchDialog && deckState == DeckState.BROWSING &&
        (allImages.isEmpty() || currentBatch.isNotEmpty())
    ) {
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { onStyleOffer(false) },
            title = { androidx.compose.material3.Text("试试液态玻璃") },
            text = { androidx.compose.material3.Text("让部分按钮透出照片的颜色。明暗模式不会改变，也可以稍后在设置的「外观」中选择。") },
            confirmButton = {
                androidx.compose.material3.TextButton(onClick = { onStyleOffer(true) }) {
                    androidx.compose.material3.Text("切换到液态玻璃")
                }
            },
            dismissButton = {
                androidx.compose.material3.TextButton(onClick = { onStyleOffer(false) }) {
                    androidx.compose.material3.Text("保留当前风格")
                }
            }
        )
    }

    // 处理返回键（关闭查看器）
    BackHandler(enabled = viewerState != null) {
        viewerState = null
    }

    // ========== 预渲染优化：图集界面滑动过渡动画 ==========
    // 使用水平偏移实现"推入推出"效果
    // 卡片模式: slideProgress = 0f (卡片在中间，图集在右侧屏幕外)
    // 图集模式: slideProgress = 1f (图集在中间，卡片在左侧屏幕外)
    val slideProgress by animateFloatAsState(
        targetValue = if (isAlbumMode) 1f else 0f,
        animationSpec = tween(
            durationMillis = 280,  // 从 350ms 降到 280ms，减少双视图同时渲染的时间
            easing = FastOutSlowInEasing
        ),
        label = "slide_progress"
    )
    
    // 性能优化：记录是否曾进入过图集模式，一旦进入过就保持 AlbumsGridContent 在组合树中
    // 避免反复切换时的重组开销
    var hasEverEnteredAlbumMode by remember { mutableStateOf(isAlbumMode) }
    if (isAlbumMode) hasEverEnteredAlbumMode = true
    
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(backgroundColor)
    ) {
        // ========== 卡片模式内容（AnimatedContent 处理 loading/empty/completed/browsing）==========
        AnimatedContent(
            targetState = when {
                isAlbumCleanupMode && currentCleanupBatch == null && decisions.pending > 0 -> "settling"
                isLoading -> "loading"
                onRetryFirstLoad != null -> "load_failed"
                isAlbumCleanupMode && cleanupReadFailed -> "cleanup_read_failed"
                isAlbumCleanupMode && cleanupUnavailable -> "unavailable"
                deckState == DeckState.COMPLETED -> "completed"
                !isAlbumCleanupMode && allImages.isEmpty() -> "empty"
                currentBatch.isEmpty() -> "loading" // 等待批次加载
                else -> "browsing"
            },
            transitionSpec = {
                // 从 completed 切换到 browsing 时使用更快的动画，减少闪烁感
                when {
                    initialState == "completed" && targetState == "browsing" -> {
                        fadeIn(animationSpec = tween(150)) togetherWith 
                            fadeOut(animationSpec = tween(100))
                    }
                    else -> {
                        fadeIn(animationSpec = tween(300)) togetherWith 
                            fadeOut(animationSpec = tween(300))
                    }
                }
            },
            label = "deck_state",
            modifier = Modifier
                .fillMaxSize()
                // 卡片界面：从中间滑向左侧（slideProgress: 0→1 时，offsetX: 0→-30%）
                // 使用较小的偏移比例，让卡片"被推开"的感觉更自然
                .graphicsLayer { 
                    translationX = -size.width * 0.3f * slideProgress
                    // 轻微缩放，增加层次感
                    val scale = 1f - 0.05f * slideProgress
                    scaleX = scale
                    scaleY = scale
                    // 渐隐效果：完全移出时设为0跳过绘制
                    alpha = if (slideProgress >= 0.99f) 0f else 1f - 0.3f * slideProgress
                }
        ) { state ->
            when (state) {
                "settling" -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    androidx.compose.material3.Text(
                        "正在确认整理结果…",
                        color = if (isDarkTheme) Color.White else Color.Black
                    )
                }
                "loading" -> LoadingState(
                    progress = loadingProgress,
                    phase = loadingPhase,
                    scanned = loadingScanned,
                    total = loadingTotal
                )
                "load_failed" -> Column(
                    Modifier.fillMaxSize().padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = androidx.compose.foundation.layout.Arrangement.Center
                ) {
                    androidx.compose.material3.Text(
                        "未能加载照片",
                        color = if (isDarkTheme) Color.White else Color.Black
                    )
                    androidx.compose.material3.TextButton(
                        enabled = onRetryFirstLoad != null,
                        onClick = { onRetryFirstLoad?.invoke() }
                    ) { androidx.compose.material3.Text("重新加载") }
                }
                "empty" -> EmptyState(
                    onTrashClick = onNavigateToTrash,
                    onSettingsClick = onNavigateToSettings,
                    topBarDisplayMode = topBarDisplayMode
                )
                "cleanup_read_failed" -> Column(
                    Modifier.fillMaxSize().padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = androidx.compose.foundation.layout.Arrangement.Center
                ) {
                    androidx.compose.material3.Text(
                        "无法读取回收站记录，整理进度已保留。",
                        color = if (isDarkTheme) Color.White else Color.Black
                    )
                    androidx.compose.material3.TextButton(
                        enabled = libraryReady && !busy && cleanupReadFailed,
                        onClick = { cleanupRetry++ }
                    ) { androidx.compose.material3.Text("重新载入本组") }
                    androidx.compose.material3.TextButton(onClick = { switchToGlobal() }) {
                        androidx.compose.material3.Text("返回全局整理")
                    }
                }
                "unavailable" -> Column(
                    Modifier.fillMaxSize().padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = androidx.compose.foundation.layout.Arrangement.Center
                ) {
                    androidx.compose.material3.Text(
                        "部分照片已变更或暂时无法访问，原进度已保留。",
                        color = if (isDarkTheme) Color.White else Color.Black
                    )
                    androidx.compose.material3.TextButton(onClick = {
                        onRefreshAlbumCleanupInfos()
                        showAlbumCleanupSheet = true
                    }) { androidx.compose.material3.Text("重新选择整理范围") }
                    androidx.compose.material3.TextButton(
                        enabled = libraryReady && !busy && activeTarget != null,
                        onClick = { confirmRebuild = activeTarget }
                    ) { androidx.compose.material3.Text(if (analyzingAlbumId == null) "重新分析当前范围" else "正在分析…") }
                    androidx.compose.material3.TextButton(onClick = { switchToGlobal() }) {
                        androidx.compose.material3.Text("返回全局整理")
                    }
                }
                "completed" -> {
                    BatchCompletionScreen(
                        receipt = round?.receipt,
                        onOpenHistory = onHistory,
                        totalReviewed = if (isAlbumCleanupMode) cleanupBatchSize else currentBatch.size,
                        totalMarked = markedCount,
                        onContinue = { 
                            // 图集/月份清理模式使用专门的函数处理
                            if (isAlbumCleanupMode) {
                                startNextCleanupBatch()
                            } else {
                                startNewBatch()
                            }
                        },
                        onViewMarked = onNavigateToTrash,
                        isLoading = busy || !libraryReady || (isAlbumCleanupMode && currentCleanupBatch != null)
                    )
                }
                else -> {
                    // 浏览模式
                    val currentImage = currentBatch.getOrNull(currentIndex)

                    // 路线图 #83 第 4 项 + 审计意见（#87）：
                    // 入口使用**推荐引擎返回的真实 SimilarGroup**，不再按
                    // currentBatch 的时间/相册重猜组。
                    // effectiveGroup 会把已滑过、已归档、待删除、已不在批次
                    // 里的成员剔除；剔除后不足两张就不出入口。
                    val burstCandidate: SimilarGroup? = remember(
                        currentBatch,
                        currentIndex,
                        activeSimilarGroup,
                        excludedBurstKeys
                    ) {
                        if (onOpenBurstSelection == null || activeSimilarGroup == null) {
                            null
                        } else {
                            // 审计 #87：按 currentIndex 排除已滑过的成员，
                            // excludedBurstKeys 含回收站与待归档中的成员。
                            BurstSelectionRules.effectiveGroup(
                                group = activeSimilarGroup,
                                currentBatch = currentBatch,
                                currentIndex = currentIndex,
                                excludedIdentityKeys = excludedBurstKeys
                            )
                        }
                    }

                    // A new batch also owns a new animation scope. An old gesture
                    // must not finish against a different target with the same photo.
                    androidx.compose.runtime.key(batchOwner) {
                    // Capture values, not the delegated state getters. The animation can
                    // outlive a permission refresh even if the front index stays zero.
                    val swipeBatch = currentBatch
                    val swipeIndex = currentIndex
                    val swipeLibrary = currentLibrary
                    DeckContent(
                        images = currentBatch,
                        currentIndex = currentIndex,
                        intentReason = currentImage?.takeUnless { isAlbumCleanupMode }
                            ?.let { homeIntentReasons[it.mediaIdentityKey()] },
                        topBarDisplayMode = topBarDisplayMode,
                        showHdrBadges = showHdrBadges,
                        showMotionBadges = showMotionBadges,
                        enableSwipeHaptics = enableSwipeHaptics,
                        isAdaptiveCardStyle = isAdaptiveCardStyle,
                        swipeStyle = swipeStyle,
                        tagSelectionMode = tagSelectionMode,
                        archiveDeckPhoto = archiveDeckPhoto,
                        tagsPerRow = tagsPerRow,
                        tagSwitchSpeed = tagSwitchSpeed,
                        albums = albums.filter { !it.isHidden },
                        currentImageAlbumIds = currentImageAlbumIds,
                        canChangeIndex = {
                            libraryReady && canPublish && libraryIsCurrent() &&
                                deckState == DeckState.BROWSING && !isLoadingNextBatch &&
                                batchOwner === latestOwner && swipeLibrary === currentLibrary &&
                                swipeBatch === currentBatch && swipeIndex == currentIndex &&
                                currentImage != null && currentImage == currentBatch.getOrNull(currentIndex) &&
                                stillVisible(currentImage)
                        },
                        onIndexChange = { newIndex ->
                            if (newIndex >= swipeBatch.size) {
                                currentImage?.let { round?.keep(it) }
                                deckState = DeckState.COMPLETED
                            } else {
                                if (newIndex > swipeIndex) currentImage?.let(::acceptKeep)
                                currentIndex = newIndex.coerceIn(0, swipeBatch.lastIndex)
                            }
                        },
                        onRemove = remove@{ image ->
                            if (batchOwner !== latestOwner || image != currentBatch.getOrNull(currentIndex) ||
                                isLoadingNextBatch || !stillVisible(image) ||
                                deckState != DeckState.BROWSING) return@remove
                            if (showUndoSnackbar && pendingDelete == null) onCommitArchive()
                            // 如果已有待确认的删除操作，先提交它
                            // （它自己的凭证在记录里，不会被这里顶替）
                            commitPendingDelete()
                            
                            // #90 第五轮：在**上滑这一刻**把照片、原索引和当时的
                            // 会话/批次凭证绑成一个待删除记录。之后无论过多久
                            // 才真正写回收站（撤销超时 / 被下一次动作顶掉），
                            // 用的都是这份凭证，不会误记到换批后的新统计上。
                            val imageIndex = currentBatch.indexOf(image)
                            deleteReport = beginAction(image)
                            pendingDelete = PendingDelete(
                                image = image,
                                originalIndex = imageIndex,
                                ticket = currentIntentTicket()
                            )
                            
                            // 显示撤销 Snackbar（延迟执行真正的删除）
                            com.tabula.v3.BurstCommitTestHook.traceUndo { "deck-swipe-accepted key=${image.mediaIdentityKey()}" }
                            undoMessage = "单张：将移入回收站"
                            undoGeneration++
                            showUndoSnackbar = true
                            
                            markedCount++
                            removeFront(image, "batch-site-11")
                        },
                        onCardClick = { image, sourceRect ->
                            Log.d("DeckScreen", "onCardClick image=${image.uri} name=${image.displayName} dm=${image.dateModified}")
                            viewerState = ViewerState(image, sourceRect)
                        },
                        onTrashClick = onNavigateToTrash,
                        onSettingsClick = onNavigateToSettings,
                        onAlbumClick = { album ->
                            currentImage?.let { image ->
                                if (chooseLocationFirst(image, album)) return@let
                                // 如果有待确认的删除操作，先提交它
                                commitPendingDelete()
                                
                                // 记录撤销信息
                                lastClassifiedImage = image
                                lastClassifiedIndex = currentIndex
                                lastClassifyWasSwipe = false
                                
                                onAlbumSelect(image, album, beginAction(image))
                                undoMessage = "待归档至「${album.displayName}」"
                                undoGeneration++
                                showUndoSnackbar = true
                                // 自动进入下一张
                                if (currentIndex < currentBatch.lastIndex) {
                                    currentIndex++
                                    // 归档在 onAlbumSelect 里单独记为成功行为
                                }
                            }
                        },
                        onAddAlbumClick = { image ->
                            pendingClassifyImage = image  // 保存待归档的图片
                            showCreateAlbumDialog = true
                        },
                        onAlbumsClick = onNavigateToAlbums,
                        isAlbumMode = isAlbumMode,
                        onModeChange = onModeChange,
                        // 下滑归类专用回调：使用回调传入的 image 而不是 currentImage
                        // 因为 Genie 动画的 onComplete 是异步的，currentImage 可能已经变化
                        onSwipeClassifyToAlbum = archive@{ image, album ->
                            if (batchOwner !== latestOwner || isLoadingNextBatch || !stillVisible(image) ||
                                chooseLocationFirst(image, album)) return@archive
                            // 如果有待确认的删除操作，先提交它
                            commitPendingDelete()
                            
                            // 记录撤销信息（在移除前记录索引位置）
                            val imageIndex = currentBatch.indexOf(image)
                            lastClassifiedImage = image
                            lastClassifiedIndex = imageIndex
                            lastClassifyWasSwipe = true
                            
                            onAlbumSelect(image, album, beginAction(image))
                            undoMessage = "待归档至「${album.displayName}」"
                            undoGeneration++
                            showUndoSnackbar = true
                            
                            removeFront(image, "batch-site-12")
                        },
                        // 下滑归类模式状态回调
                        onClassifyModeChange = { mode ->
                            isClassifyMode = mode
                        },
                        // 图集清理模式参数
                        isAlbumCleanupMode = isAlbumCleanupMode,
                        albumCleanupName = if (isMonthCleanupMode) selectedCleanupMonth?.displayName else selectedCleanupAlbum?.displayName,
                        albumCleanupTotalGroups = albumCleanupTotalGroups,
                        albumCleanupRemainingGroups = albumCleanupRemainingGroups,
                        albumCleanupTotalImages = albumCleanupTotalImages,
                        albumCleanupRemainingImages = albumCleanupRemainingImages,
                        albumCleanupDisplayMode = albumCleanupDisplayMode,
                        onAlbumCleanupDisplayModeToggle = {
                            // 切换显示模式并持久化保存
                            val newMode = when (albumCleanupDisplayMode) {
                                AlbumCleanupDisplayMode.GROUPS -> AlbumCleanupDisplayMode.PHOTOS
                                AlbumCleanupDisplayMode.PHOTOS -> AlbumCleanupDisplayMode.GROUPS
                            }
                            albumCleanupDisplayMode = newMode
                            appPreferences.albumCleanupDisplayMode = newMode
                        },
                        onAlbumCleanupClick = if (albumCleanupEngine != null) {
                            { 
                                // 打开选择弹窗前先刷新数据，确保显示的剩余组数与当前界面一致
                                onRefreshAlbumCleanupInfos()
                                showAlbumCleanupSheet = true 
                            }
                        } else null,
                        // LIST_POPUP 模式：下滑触发图集选择弹层
                        onShowAlbumSelectionSheet = { expected ->
                            if (!isAlbumMode && deckState == DeckState.BROWSING && !showAlbumSelectionSheet) {
                                currentBatch.getOrNull(currentIndex)?.let {
                                    if (tagSelectionMode == TagSelectionMode.LIST_POPUP &&
                                        com.tabula.v3.di.cardMemoryCacheKey(it) == expected) {
                                        requestedAlbum = null
                                        sheetMode = tagSelectionMode
                                        sheetPhotoKey = expected
                                        if (com.tabula.v3.BuildConfig.DEBUG && com.tabula.v3.ui.components.ArchiveSheetListProbe.enabled) {
                                            com.tabula.v3.ui.components.ArchiveSheetListProbe.openedPhotoKey = expected
                                        }
                                        showAlbumSelectionSheet = true
                                    }
                                }
                            }
                        },
                        // 路线图 #83 第 4 项：连拍选片入口（只有判定像连拍时才非空）
                        onBurstSelectionClick = burstCandidate?.let { group ->
                            {
                                android.util.Log.d(
                                    "DeckScreen",
                                    "Opening burst selection: ${group.size} images, id=${group.id}"
                                )
                                onOpenBurstSelection?.invoke(group)
                            }
                        },
                        // 路线图 #83 第 7 项（审计 #90）：把意图提示透传到内容层
                        homeIntentStatus = homeIntentStatus,
                        onPauseHomeIntent = onPauseHomeIntent,
                        onOpenHomeIntent = onOpenHomeIntent,
                        intentSourceName = intentSourceName,
                        onAcceptIntent = onAcceptIntent,
                        onDismissIntent = onDismissIntent
                    )
                    }
                }
            }
        }

        // ========== 预渲染的图集界面 ==========
        // 性能优化：一旦进入过图集模式，保持 AlbumsGridContent 在组合树中
        // 后续切换时只需移动 graphicsLayer 位置，无需重新组合，消除切换卡顿
        if (hasEverEnteredAlbumMode || slideProgress > 0f) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    // 图集界面：从右侧滑向中间（slideProgress: 0→1 时，offsetX: 100%→0）
                    .graphicsLayer { 
                        translationX = size.width * (1f - slideProgress)
                        // 渐显效果，让出现更柔和
                        alpha = slideProgress
                    }
            ) {
                AlbumsGridContent(
                    albums = albums,
                    systemBuckets = systemBuckets,
                    allImages = allImages,
                    onCreateAlbum = onCreateAlbum,
                    onAlbumClick = onNavigateToAlbumDetail,
                    onSystemBucketClick = onSystemBucketClick,
                    onReorderAlbums = onReorderAlbums,
                    onHideAlbum = onHideAlbum,
                    onExcludeAlbum = onExcludeAlbum,
                    isAlbumExcluded = isAlbumExcluded,
                    onSyncClick = onSyncClick,
                    onSettingsClick = onNavigateToSettings,
                    showHiddenAlbums = showHiddenAlbums,
                    onToggleShowHidden = onToggleShowHidden,
                    pinnedAlbumNames = pinnedAlbumNames,
                    onNavigateToOtherAlbums = onNavigateToOtherAlbums,
                    pendingCleanupCount = pendingCleanupCount,
                    onCleanupSourceImages = onCleanupSourceImages,
                    relayMarkCount = relayMarkCount,
                    onOpenStagedCleanup = onOpenStagedCleanup
                )
            }
        }

        // 底部模式切换器 (悬浮) - 在所有模式下都显示，但下滑归类时隐藏
        // 移到顶层，确保在图片模式和图集模式下都可见
        androidx.compose.animation.AnimatedVisibility(
            visible = !isLoading && allImages.isNotEmpty() && !isClassifyMode && deckState != DeckState.COMPLETED,
            enter = androidx.compose.animation.fadeIn(),
            exit = androidx.compose.animation.fadeOut(),
            modifier = Modifier.align(Alignment.BottomCenter)
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .background(Color.Transparent)
                    .padding(bottom = 24.dp),
                contentAlignment = Alignment.Center
            ) {
                ModeToggle(
                    photo = if (isAlbumMode) null else archiveDeckPhoto?.photoFor(currentBatch.getOrNull(currentIndex))?.bitmap,
                    isAlbumMode = isAlbumMode,
                    onModeChange = onModeChange
                )
            }
        }

        // ========== 快捷操作按钮 ==========
        QuickActionButton(
            visible = quickActionEnabled && 
                !isLoading && 
                currentBatch.isNotEmpty() && 
                !isClassifyMode && 
                !isAlbumMode &&
                deckState == DeckState.BROWSING &&
                viewerState == null,
            hasPrevious = currentIndex > 0,
            hasNext = currentIndex < currentBatch.lastIndex,
            positionX = leftHandButtonX,  // 使用统一的位置设置
            positionY = leftHandButtonY,
            safeArea = safeArea,
            onPrevious = {
                if (currentIndex > 0) {
                    currentIndex--
                }
            },
            onNext = {
                if (currentIndex < currentBatch.lastIndex) {
                    currentBatch.getOrNull(currentIndex)?.let(::acceptKeep)
                    currentIndex++
                }
            },
            onPositionChanged = { x, y ->
                onQuickActionPositionChanged(true, x, y)
            }
        )

        if (homeIntentStatus != null && (
                isAlbumMode || isLoading || allImages.isEmpty() ||
                    deckState == DeckState.COMPLETED || currentBatch.isEmpty()
                )
        ) {
            HomeReviewStatus(
                status = homeIntentStatus,
                onPause = onPauseHomeIntent,
                onOpen = onOpenHomeIntent,
                modifier = Modifier.align(Alignment.BottomCenter).navigationBarsPadding()
                    .padding(start = 12.dp, end = 12.dp, bottom = 76.dp)
            )
        }

        // 查看器覆盖层

        viewerState?.let { state ->
            ViewerOverlay(
                viewerState = state,
                onDismiss = {
                    Log.d("DeckScreen", "viewer dismissed: onDismiss image=${state.image.uri}")
                    viewerState = null
                },
                showHdr = showHdrBadges,
                showMotionPhoto = showMotionBadges,
                playMotionSound = playMotionSound,
                motionSoundVolume = motionSoundVolume
            )
        }

        Column(
            modifier = Modifier.align(Alignment.BottomCenter).navigationBarsPadding(),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            batchUndo(Modifier)
            // 撤销 Snackbar（支持归档撤销和删除撤销）
            val operation = undoGeneration
            UndoSnackbar(
                visible = showUndoSnackbar,
                operationId = operation,
                // A sliding action can initially be hit inside the OS navigation area.
                // Keep the same target from the first layout through dismissal.
                animate = false,
                message = undoMessage,
                undoText = if (isDeletePending) "撤销单张" else "撤销",
                onUndo = action@{
                    if (!showUndoSnackbar || operation != undoGeneration) return@action
                    val original = pendingDelete?.image ?: lastClassifiedImage
                    val canReinsert = original != null && stillVisible(original)
                    if (isDeletePending) {
                        // ========== 删除撤销 ==========
                        pendingDelete?.let { pending -> val image = pending.image
                            // 检查图片是否已在批次中（防止重复插入）
                            com.tabula.v3.BurstCommitTestHook.traceUndo { "deck-undo op=$operation key=${image.mediaIdentityKey()}" }
                            val isDuplicate = currentBatch.any { it.mediaIdentityKey() == image.mediaIdentityKey() }

                            markedCount = (markedCount - 1).coerceAtLeast(0)
                            if (canReinsert && !isDuplicate) {
                                // 将图片重新插入 batch
                                val newBatch = currentBatch.toMutableList()
                                // 使用安全的插入索引：如果原索引仍有效则使用，否则插入到当前位置
                                val insertIndex = if (
                                    pending.originalIndex >= 0 && pending.originalIndex <= newBatch.size
                                ) {
                                    pending.originalIndex
                                } else {
                                    // 原索引无效，插入到当前位置或末尾
                                    currentIndex.coerceIn(0, newBatch.size)
                                }
                                newBatch.add(insertIndex, image)
                                currentBatch = newBatch.also { logBatchRows("batch-site-13", it) }
                                currentIndex = insertIndex
                                // 如果之前进入了完成状态，恢复浏览状态
                                if (deckState == DeckState.COMPLETED) {
                                    deckState = DeckState.BROWSING
                                }
                            }
                        }

                        // #90 第五轮：清除整条待删除记录（照片/索引/凭证一起走）。
                        // 撤销不写回收站，因此也没有任何来源统计要回退。
                        deleteReport?.invoke(DeckProgress.Outcome.CANCELLED, null)
                        deleteReport = null
                        pendingDelete = null
                    } else {
                        // ========== 归档撤销 ==========
                        // 执行数据层撤销（取消待执行的归档操作）
                        onUndoAlbumAction()

                        // 恢复 UI 状态
                        lastClassifiedImage?.takeIf { canReinsert }?.let { image ->
                            // 检查图片是否已在批次中（防止重复插入）
                            val isDuplicate = currentBatch.any { it.mediaIdentityKey() == image.mediaIdentityKey() }

                            if (lastClassifyWasSwipe && !isDuplicate) {
                                // 下滑归类：将图片重新插入 batch
                                val newBatch = currentBatch.toMutableList()
                                // 使用安全的插入索引：如果原索引仍有效则使用，否则插入到当前位置
                                val insertIndex = if (lastClassifiedIndex >= 0 && lastClassifiedIndex <= newBatch.size) {
                                    lastClassifiedIndex
                                } else {
                                    // 原索引无效，插入到当前位置或末尾
                                    currentIndex.coerceIn(0, newBatch.size)
                                }
                                newBatch.add(insertIndex, image)
                                currentBatch = newBatch.also { logBatchRows("batch-site-14", it) }
                                currentIndex = insertIndex
                                // 如果之前进入了完成状态，恢复浏览状态
                                if (deckState == DeckState.COMPLETED) {
                                    deckState = DeckState.BROWSING
                                }
                            } else if (!lastClassifyWasSwipe) {
                                // 点击 Chip 归类：回退索引
                                if (currentIndex > 0 && currentIndex > lastClassifiedIndex) {
                                    currentIndex = lastClassifiedIndex
                                }
                            }
                        }

                        // 清理归档撤销状态
                        lastClassifiedImage = null
                        lastClassifiedIndex = -1
                    }
                    showUndoSnackbar = false
                    if (!canReinsert) {
                        // Cancellation always wins. Never grant completion for an
                        // unavailable specialist member or show a stale thumbnail.
                        activeTarget?.let(::showCleanupAvailability)
                        Toast.makeText(context, "操作已撤销，照片已变更或暂时无法访问", Toast.LENGTH_LONG).show()
                    }
                },
                onDismiss = action@{
                    if (!showUndoSnackbar || operation != undoGeneration) return@action
                    if (isDeletePending) {
                        com.tabula.v3.BurstCommitTestHook.traceUndo { "deck-timeout op=$operation" }
                        // ========== 确认删除 ==========
                        // Snackbar 超时消失 = 用户确认删除。
                        // #90 第五轮：带着记录里**上滑时绑定的**凭证提交，
                        // 即使此刻已经换批也不会记进新批次统计。
                        commitPendingDelete()
                    } else {
                        // ========== 确认归档 ==========
                        // Snackbar 超时消失 = 用户确认归档
                        // 执行真正的复制操作
                        onCommitArchive()

                        // 清理归档撤销状态
                        lastClassifiedImage = null
                        lastClassifiedIndex = -1
                    }
                    showUndoSnackbar = false
                }
            )
        }
    }

    // LIST_POPUP 模式：图集选择弹层（过滤掉隐藏的图集）
    fun sheetMatchesFront() = showAlbumSelectionSheet && !isAlbumMode &&
        !isLoadingNextBatch && tagSelectionMode == sheetMode && deckState == DeckState.BROWSING &&
        currentBatch.getOrNull(currentIndex)?.let { com.tabula.v3.di.cardMemoryCacheKey(it) == sheetPhotoKey } == true
    if (showAlbumSelectionSheet && !sheetMatchesFront()) {
        androidx.compose.runtime.SideEffect { showAlbumSelectionSheet = false }
    }
    if (sheetMatchesFront()) {
        val currentImage = currentBatch.getOrNull(currentIndex)
        val visibleAlbums = remember(albums, systemBuckets, requestedAlbum) {
            val candidates = requestedAlbum?.let { id -> albums.filter { it.id == id } } ?: albums
            com.tabula.v3.data.album.archiveDestinations(candidates, systemBuckets)
        }
        // 路线图 #83 第 3 项：最近成功归档过的图集置顶。
        // 数据取自同一份使用记录（AlbumUsageTracker），每天进弹层时重算一次；
        // RecentAlbumRules 按当前可见列表求交，隐藏/删除的目标不会残留。
        val recentAlbums = remember(visibleAlbums, requestedAlbum) {
            val counts = visibleAlbums.groupingBy { it.id }.eachCount()
            if (requestedAlbum != null) emptyList() else RecentAlbumRules.recentAlbums(
                albums = visibleAlbums.filter { counts[it.id] == 1 && it.copyTarget?.ambiguous != true &&
                    it.copyTarget?.confirmLocation != true },
                stats = AlbumUsageTracker.getInstance(context).getAllAlbumStats()
            )
        }
        AlbumSelectionSheet(
            albums = visibleAlbums,
            allImages = allImages,
            recentAlbums = recentAlbums,
            deckPhoto = archiveDeckPhoto?.photoFor(currentImage),
            onAlbumSelected = { album ->
                if (!sheetMatchesFront() || currentImage != currentBatch.getOrNull(currentIndex)) return@AlbumSelectionSheet
                showAlbumSelectionSheet = false
                currentImage?.let { image ->
                    // 如果有待确认的删除操作，先提交它
                    commitPendingDelete()
                    
                    // 记录撤销信息
                    lastClassifiedImage = image
                    lastClassifiedIndex = currentIndex
                    lastClassifyWasSwipe = true
                    
                    onAlbumSelect(image, album, beginAction(image))
                    undoMessage = "待归档至「${album.displayName}」"
                    undoGeneration++
                    showUndoSnackbar = true
                    
                    removeFront(image, "batch-site-15")
                }
            },
            onCreateNewAlbum = {
                if (!sheetMatchesFront() || currentImage != currentBatch.getOrNull(currentIndex)) return@AlbumSelectionSheet
                showAlbumSelectionSheet = false
                pendingClassifyImage = currentImage
                showCreateAlbumDialog = true
            },
            onDismiss = {
                showAlbumSelectionSheet = false
            }
        )
    }

    // 新建相册对话框
    if (showCreateAlbumDialog) {
        AlbumEditDialog(
            isEdit = false,
            existingAlbumNames = albums.flatMap { listOf(it.name, it.displayName) },
            onConfirm = { name, color, emoji ->
                val pending = pendingClassifyImage
                if (pending != null && (pending != currentBatch.getOrNull(currentIndex) || !canPublish ||
                        isLoadingNextBatch || deckState != DeckState.BROWSING)) {
                    pendingClassifyImage = null
                    showCreateAlbumDialog = false
                    Toast.makeText(context, "照片已变更，请重新选择", Toast.LENGTH_SHORT).show()
                    return@AlbumEditDialog
                }
                if (pending != null) {
                    // 如果有待确认的删除操作，先提交它
                    commitPendingDelete()
                    
                    // 有待归档的图片，创建图集后自动归档
                    onCreateAlbumAndClassify(name, color, emoji, pending, beginAction(pending))
                    pendingClassifyImage = null
                    
                    // 显示成功提示
                    undoMessage = "待归档至「$name」"
                    undoGeneration++
                    showUndoSnackbar = true
                    
                    // 移除当前图片并切换到下一张
                    val imageIndex = currentBatch.indexOf(pending)
                    lastClassifiedImage = pending
                    lastClassifiedIndex = imageIndex
                    lastClassifyWasSwipe = true
                    
                    removeFront(pending, "batch-site-16")
                } else {
                    // 普通新建图集
                    onCreateAlbum(name, color, emoji)
                }
                showCreateAlbumDialog = false
            },
            onDismiss = { 
                showCreateAlbumDialog = false
                pendingClassifyImage = null  // 取消时清除待归档图片
            }
        )
    }
    
    if (cleanupUnavailable && confirmRebuild != null && confirmRebuild == activeTarget) {
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { confirmRebuild = null },
            title = { androidx.compose.material3.Text("重新分析当前范围？") },
            text = {
                val name = selectedCleanupMonth?.displayName ?: selectedCleanupAlbum?.displayName.orEmpty()
                androidx.compose.material3.Text("将按当前可访问的照片重新整理「$name」，清除这个范围的断点和已整理标记。照片和回收站内容不会改变。若只是临时失去权限，建议保留进度。")
            },
            confirmButton = {
                androidx.compose.material3.TextButton(enabled = libraryReady && !busy, onClick = {
                    confirmRebuild = null
                    val month = selectedCleanupMonth
                    if (isMonthCleanupMode && month != null) openTarget(month.toVirtualAlbum(), month, reset = true)
                    else selectedCleanupAlbum?.let { openTarget(it, reset = true) }
                }) { androidx.compose.material3.Text("重新分析") }
            },
            dismissButton = {
                androidx.compose.material3.TextButton(onClick = { confirmRebuild = null }) {
                    androidx.compose.material3.Text("保留进度")
                }
            }
        )
    } else if (changeBatchDialog) {
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { changeBatchDialog = false },
            title = { androidx.compose.material3.Text("换一批照片？") },
            text = { androidx.compose.material3.Text("新批次会替换当前进度，未整理的照片仍保留在图库。") },
            confirmButton = {
                androidx.compose.material3.TextButton(
                    enabled = !busy && libraryReady && !isAlbumCleanupMode,
                    onClick = {
                        changeBatchDialog = false
                        startNewBatch(replace = true)
                    }
                ) { androidx.compose.material3.Text("开始新一批") }
            },
            dismissButton = {
                androidx.compose.material3.TextButton(onClick = { changeBatchDialog = false }) {
                    androidx.compose.material3.Text("继续当前整理")
                }
            }
        )
    }

    if (showAlbumCleanupSheet && albumCleanupEngine != null) {
        var draftAlbum by remember { mutableStateOf(selectedCleanupAlbum) }
        var draftMonth by remember { mutableStateOf(selectedCleanupMonth) }
        AlbumCleanupBottomSheet(
            resumed = round?.resumed == true,
            onReplace = if (round == null || busy || !libraryReady || analyzingAlbumId != null) null else ({
                showAlbumCleanupSheet = false
                changeBatchDialog = true
            }),
            albums = albums,
            albumCleanupInfos = albumCleanupInfos,
            selectedAlbumId = draftAlbum?.id,
            analyzingAlbumId = analyzingAlbumId,
            analysisProgress = analysisProgress,
            onSelectAlbum = { album ->
                draftAlbum = album
            },
            onSwitchToGlobal = { switchToGlobal() },
            onDismiss = ::cancelSelection,
            onStartCleanup = {
                draftAlbum?.let { album ->
                    openTarget(album, reset = false)
                }
            },
            onResetAndStartCleanup = { album ->
                // 重置并重新开始清理（用于已完成的图集）
                openTarget(album, reset = true)
            },
            // 月份专清参数
            allImages = allImagesForCleanup,
            selectedMonthId = draftMonth?.id,
            onSelectMonth = { monthInfo ->
                draftMonth = monthInfo
            },
            onStartMonthCleanup = {
                draftMonth?.let { month ->
                    openTarget(month.toVirtualAlbum(), month, reset = false)
                }
            },
            onResetAndStartMonthCleanup = { month ->
                // 重置并重新开始月份清理（用于已完成的月份）
                openTarget(month.toVirtualAlbum(), month, reset = true)
            }
        )
    }
}

/**
 * Deck 内容布局
 */
@Composable
private fun HomeReviewStatus(
    status: String,
    onPause: (() -> Unit)?,
    onOpen: (() -> Unit)?,
    modifier: Modifier = Modifier
) {
    androidx.compose.material3.Surface(
        modifier = modifier,
        color = if (LocalIsDarkTheme.current) Color(0xFF292B30) else Color.White,
        shape = RoundedCornerShape(12.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(status, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
            if (onPause != null) TextButton(onClick = onPause) { Text("暂停") }
            if (onOpen != null) TextButton(onClick = onOpen) { Text("返回本批") }
        }
    }
}

@Composable
private fun DeckContent(
    images: List<ImageFile>,
    currentIndex: Int,
    intentReason: String?,
    homeIntentStatus: String?,
    onPauseHomeIntent: (() -> Unit)?,
    onOpenHomeIntent: (() -> Unit)?,
    topBarDisplayMode: TopBarDisplayMode,
    showHdrBadges: Boolean,
    showMotionBadges: Boolean,
    enableSwipeHaptics: Boolean,
    isAdaptiveCardStyle: Boolean,
    swipeStyle: SwipeStyle,
    tagSelectionMode: TagSelectionMode = TagSelectionMode.SWIPE_AUTO,
    tagsPerRow: Int = TAGS_PER_ROW,
    tagSwitchSpeed: Float = 1.0f,
    albums: List<Album>,
    currentImageAlbumIds: Set<String>,
    canChangeIndex: () -> Boolean,
    onIndexChange: (Int) -> Unit,
    onRemove: (ImageFile) -> Unit,
    onCardClick: (ImageFile, SourceRect) -> Unit,
    onTrashClick: () -> Unit,
    onSettingsClick: () -> Unit,
    // 路线图 #83 第 4 项：非空时显示「连拍选片」入口；null = 当前批次不像连拍
    onBurstSelectionClick: (() -> Unit)? = null,
    // 路线图 #83 第 7 项（审计 #90）：本轮整理意图提示。
    // suggestSourceName 非空时显示「这轮再看几张这个相册？」；
    // onAcceptIntent 接受后下一批优先该来源；onDismissIntent 忽略。
    intentSourceName: String? = null,
    onAcceptIntent: (() -> Unit)? = null,
    onDismissIntent: (() -> Unit)? = null,
    onAlbumClick: (Album) -> Unit,
    onAddAlbumClick: (ImageFile?) -> Unit,  // 可选参数：待归档的图片
    onAlbumsClick: () -> Unit,
    isAlbumMode: Boolean = false,
    onModeChange: (Boolean) -> Unit = {},
    // 下滑归类专用回调（携带图片信息，避免异步回调时 currentImage 变化的问题）
    onSwipeClassifyToAlbum: (ImageFile, Album) -> Unit = { _, album -> onAlbumClick(album) },
    // 下滑归类模式状态回调
    onClassifyModeChange: (Boolean) -> Unit = {},
    // 固定标签点击模式的归类回调
    onFixedTagAlbumClick: (Album) -> Unit = onAlbumClick,
    // LIST_POPUP 模式：下滑触发弹层回调
    onShowAlbumSelectionSheet: ((String) -> Unit)? = null,
    archiveDeckPhoto: ArchiveDeckPhotoState? = null,
    // 图集清理模式参数
    isAlbumCleanupMode: Boolean = false,
    albumCleanupName: String? = null,
    albumCleanupTotalGroups: Int = 0,
    albumCleanupRemainingGroups: Int = 0,
    albumCleanupTotalImages: Int = 0,
    albumCleanupRemainingImages: Int = 0,
    albumCleanupDisplayMode: AlbumCleanupDisplayMode = AlbumCleanupDisplayMode.GROUPS,
    onAlbumCleanupDisplayModeToggle: (() -> Unit)? = null,
    onAlbumCleanupClick: (() -> Unit)? = null
) {
    val isDarkTheme = LocalIsDarkTheme.current
    val textColor = if (isDarkTheme) Color.White else TabulaColors.CatBlack
    val shareState = remember { CardShareState() }
    val sharePhoto = rememberPhotoShareAction()

    val hasPrev = currentIndex > 0
    val hasNext = currentIndex < images.lastIndex
    val remaining = (images.size - currentIndex - 1).coerceAtLeast(0)
    val currentImage = images.getOrNull(currentIndex)
    
    // 下滑归类模式状态
    var isClassifyMode by remember { mutableStateOf(false) }
    // 默认选中第一个相册（索引1），因为索引0是新建按钮
    var selectedAlbumIndex by remember(albums) { mutableIntStateOf(if (albums.isNotEmpty()) 1 else 0) }
    
    // 标签位置映射（索引 -> TagPosition）
    // 使用 mutableStateMapOf 代替 mutableStateOf<Map>，避免每次更新单个标签位置时触发整体重组
    val tagPositions = remember { mutableStateMapOf<Int, TagPosition>() }
    
    // 回收站按钮位置（用于上滑删除的 Genie 动画目标点）
    var trashButtonBounds by remember { mutableStateOf(androidx.compose.ui.geometry.Rect.Zero) }
    val genieController = rememberGenieAnimationController()
    
    // 固定标签点击模式：触发 Genie 动画的目标索引和相册
    var fixedTag by remember(currentImage, genieController, isAlbumMode, tagSelectionMode) { mutableStateOf<FixedTagRequest?>(null) }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        Column(
            modifier = Modifier.fillMaxSize()
        ) {
            // 顶部栏（显示时间或索引）
            TopBar(
                currentIndex = currentIndex,
                totalCount = images.size,
                currentImage = currentImage,
                photo = archiveDeckPhoto?.photoFor(currentImage)?.bitmap,
                displayMode = topBarDisplayMode,
                onTrashClick = onTrashClick,
                onSettingsClick = onSettingsClick,
                onShareClick = { shareState.snapshot()?.let(sharePhoto) },
                shareEnabled = currentImage != null && shareState.isAvailable,
                onTrashButtonBoundsChanged = { bounds ->
                    trashButtonBounds = bounds
                },
                // 图集清理模式参数
                isAlbumCleanupMode = isAlbumCleanupMode,
                albumCleanupName = albumCleanupName,
                albumCleanupTotalGroups = albumCleanupTotalGroups,
                albumCleanupRemainingGroups = albumCleanupRemainingGroups,
                albumCleanupTotalImages = albumCleanupTotalImages,
                albumCleanupRemainingImages = albumCleanupRemainingImages,
                albumCleanupDisplayMode = albumCleanupDisplayMode,
                onAlbumCleanupDisplayModeToggle = onAlbumCleanupDisplayModeToggle,
                onAlbumCleanupClick = onAlbumCleanupClick
            )

            if (homeIntentStatus != null && !isAlbumMode) {
                HomeReviewStatus(
                    status = homeIntentStatus,
                    onPause = onPauseHomeIntent,
                    onOpen = onOpenHomeIntent,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
                )
            }

            // 路线图 #83 第 7 项（审计 #90）：本轮整理意图提示。
            // 只在用户确实在集中处理同一来源时出现；接受只影响下一批，
            // 忽略则本次会话不再打扰。
            if (intentSourceName != null && onAcceptIntent != null && onDismissIntent != null) {
                com.tabula.v3.ui.components.RoundIntentBanner(
                    intentSourceName = intentSourceName,
                    onAcceptIntent = onAcceptIntent,
                    onDismissIntent = onDismissIntent
                )
            }

            // 路线图 #83 第 4 项：连拍选片入口。
            // 只在当前批次被判定为一个连拍组时出现，不挤占 TopBar 的既有按钮；
            // 点击进入对比页，那里才做保留/回收决定。
            if (onBurstSelectionClick != null) {
                val burstContext = LocalContext.current
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(
                            (if (LocalIsDarkTheme.current) Color(0xFF2C2C2E) else Color.White)
                        )
                        .clickable {
                            HapticFeedback.lightTap(burstContext)
                            onBurstSelectionClick()
                        }
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Outlined.PhotoLibrary,
                        contentDescription = null,
                        tint = Color(0xFF007AFF),
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = "这批像连拍",
                            color = if (LocalIsDarkTheme.current) Color.White else Color.Black,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium
                        )
                        Text(
                            text = "一起对比，留下想要的那几张",
                            color = Color(0xFF8E8E93),
                            fontSize = 11.sp
                        )
                    }
                    Text(
                        text = "去选片",
                        color = Color(0xFF007AFF),
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium
                    )
                }
            }

            // 卡片堆叠区域
            // 固定标签模式下有双行标签，卡片位置较高；其他模式卡片可以更靠下
            val cardTopPadding = when {
                homeIntentStatus != null || intentSourceName != null || onBurstSelectionClick != null -> 0.dp
                tagSelectionMode == TagSelectionMode.FIXED_TAP -> 32.dp
                else -> 48.dp
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .padding(top = cardTopPadding),  // 卡片向下移动
                contentAlignment = Alignment.Center
            ) {
                if (images.isNotEmpty() && currentIndex < images.size) {
                    SwipeableCardStack(
                        images = images,
                        currentIndex = currentIndex,
                        canChangeIndex = canChangeIndex,
                        onIndexChange = onIndexChange,
                        onRemove = { image -> onRemove(image) },
                        onCardClick = onCardClick,
                        showHdrBadges = showHdrBadges,
                        showMotionBadges = showMotionBadges,
                        enableSwipeHaptics = enableSwipeHaptics,
                        modifier = Modifier.fillMaxSize(),
                        isAdaptiveCardStyle = isAdaptiveCardStyle,
                        swipeStyle = swipeStyle,
                        archivePhotoState = archiveDeckPhoto,
                        // 下滑归类相关参数
                        // SWIPE_AUTO: 启用下滑归类手势
                        // FIXED_TAP: 禁用下滑手势
                        // LIST_POPUP: 禁用下滑归类，但通过 onDownSwipeTrigger 触发弹层
                        enableDownSwipeClassify = tagSelectionMode == TagSelectionMode.SWIPE_AUTO,
                        onDownSwipeTrigger = if (!isAlbumMode && tagSelectionMode == TagSelectionMode.LIST_POPUP) onShowAlbumSelectionSheet else null,
                        albums = albums,
                        onClassifyToAlbum = { image, album ->
                            // 将图片添加到图集（使用新的下滑归类回调）
                            onSwipeClassifyToAlbum(image, album)
                        },
                        onCreateNewAlbum = { image ->
                            // 打开新建图集对话框，并传递待归档的图片
                            onAddAlbumClick(image)
                        },
                        onClassifyModeChange = { mode ->
                            isClassifyMode = mode
                            onClassifyModeChange(mode)  // 同步到外部
                            if (mode) {
                                // 进入归类模式时，默认选中第一个标签（新建后面的）
                                selectedAlbumIndex = if (albums.isNotEmpty()) 1 else 0
                            }
                        },
                        onSelectedIndexChange = { index ->
                            selectedAlbumIndex = index
                        },
                        // 传递标签位置
                        tagPositions = tagPositions,
                        // 每行标签数量和切换速度
                        tagsPerRow = tagsPerRow,
                        tagSwitchSpeed = tagSwitchSpeed,
                        // 传递回收站按钮位置（用于上滑删除的 Genie 动画）
                        trashButtonBounds = trashButtonBounds,
                        // 固定标签点击模式：外部触发 Genie 动画
                        fixedTag = fixedTag,
                        onFixedTagFinished = { finished ->
                            if (fixedTag === finished) fixedTag = null
                        },
                        genieController = genieController,
                        shareState = shareState
                    )
                }
            }

            if (intentReason != null && !isClassifyMode) {
                Text(
                    text = intentReason,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 4.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = textColor.copy(alpha = 0.78f),
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis
                )
            }

            // 底部固定高度区域 - 保持布局稳定，避免下滑时整体移动
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(180.dp) // 固定高度（增加高度以避免标签被遮挡）
            ) {
                // ========== 模式一：下滑自动选择 ==========
                if (tagSelectionMode == TagSelectionMode.SWIPE_AUTO) {
                    // 正常模式：显示剩余提示
                    androidx.compose.animation.AnimatedVisibility(
                        visible = !isClassifyMode,
                        enter = androidx.compose.animation.fadeIn(),
                        exit = androidx.compose.animation.fadeOut()
                    ) {
                        Column(
                            modifier = Modifier.fillMaxSize(),
                            verticalArrangement = Arrangement.Bottom,
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            // 卡片下方统一显示当前批次剩余张数
                            // 图集清理模式的组数信息已在左上角TopBar显示
                            val statusText = if (isAlbumCleanupMode) {
                                "这一组还剩 $remaining 张照片"
                            } else {
                                "${remaining} 张待整理"
                            }
                            Text(
                                text = statusText,
                                style = MaterialTheme.typography.labelMedium.copy(
                                    letterSpacing = 2.sp,
                                    fontWeight = FontWeight.Medium
                                ),
                                color = textColor.copy(alpha = 0.5f),
                                fontSize = 12.sp
                            )
                            // 底部留白，为切换按钮预留空间
                            Spacer(modifier = Modifier.height(96.dp))
                        }
                    }
                    
                    // 归类模式：显示标签选择器
                    // 使用 AnimatedVisibility 控制整个显示/隐藏，确保退出动画能正常执行
                    androidx.compose.animation.AnimatedVisibility(
                        visible = isClassifyMode,
                        enter = androidx.compose.animation.fadeIn(
                            animationSpec = androidx.compose.animation.core.tween(
                                durationMillis = 250,
                                easing = androidx.compose.animation.core.FastOutSlowInEasing
                            )
                        ) + androidx.compose.animation.slideInVertically(
                            animationSpec = androidx.compose.animation.core.tween(
                                durationMillis = 300,
                                easing = androidx.compose.animation.core.FastOutSlowInEasing
                            ),
                            initialOffsetY = { it / 2 }  // 从下方滑入
                        ) + androidx.compose.animation.scaleIn(
                            animationSpec = androidx.compose.animation.core.tween(
                                durationMillis = 250,
                                easing = androidx.compose.animation.core.FastOutSlowInEasing
                            ),
                            initialScale = 0.92f
                        ),
                        exit = androidx.compose.animation.fadeOut(
                            animationSpec = androidx.compose.animation.core.tween(
                                durationMillis = 200,
                                easing = androidx.compose.animation.core.FastOutLinearInEasing
                            )
                        ) + androidx.compose.animation.slideOutVertically(
                            animationSpec = androidx.compose.animation.core.tween(
                                durationMillis = 250,
                                easing = androidx.compose.animation.core.FastOutLinearInEasing
                            ),
                            targetOffsetY = { it / 3 }  // 向下滑出
                        ) + androidx.compose.animation.scaleOut(
                            animationSpec = androidx.compose.animation.core.tween(
                                durationMillis = 200,
                                easing = androidx.compose.animation.core.FastOutLinearInEasing
                            ),
                            targetScale = 0.95f
                        )
                    ) {
                        AlbumDropTarget(
                            albums = albums,
                            selectedIndex = selectedAlbumIndex,
                            onTagPositionChanged = { index, tagPosition ->
                                // 直接更新 Map，mutableStateMapOf 只会触发依赖该 key 的重组
                                tagPositions[index] = tagPosition
                            },
                            modifier = Modifier.fillMaxWidth(),
                            tagsPerRow = tagsPerRow
                        )
                    }
                }
                
                // ========== 模式二：固定标签点击 ==========
                if (tagSelectionMode == TagSelectionMode.FIXED_TAP) {
                    Column(
                        modifier = Modifier.fillMaxSize()
                    ) {
                        // 剩余提示（减少间距让标签往上）
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 4.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            // 卡片下方统一显示当前批次剩余张数
                            val statusText = if (isAlbumCleanupMode) {
                                "这一组还剩 $remaining 张照片"
                            } else {
                                "${remaining} 张待整理"
                            }
                            Text(
                                text = statusText,
                                style = MaterialTheme.typography.labelMedium.copy(
                                    letterSpacing = 2.sp,
                                    fontWeight = FontWeight.Medium
                                ),
                                color = textColor.copy(alpha = 0.5f),
                                fontSize = 12.sp
                            )
                        }
                        
                        // 固定标签栏（过滤掉隐藏的图集）
                        val visibleAlbums = albums.filter { !it.isHidden }
                        FixedTagBar(
                            albums = visibleAlbums,
                            onAlbumClick = { album ->
                                currentImage?.let { image ->
                                    // 找到相册在可见列表中的索引（+1 因为索引0是新建按钮）
                                    val albumIndex = visibleAlbums.indexOf(album) + 1
                                    if (albumIndex > 0 && fixedTag == null && !genieController.isAnimating) {
                                        fixedTag = FixedTagRequest(image, album, albumIndex)
                                    }
                                }
                            },
                            onCreateNewAlbumClick = {
                                if (fixedTag == null && !genieController.isAnimating) onAddAlbumClick(currentImage)
                            },
                            onTagPositionChanged = { index, tagPosition ->
                                // 直接更新 Map，mutableStateMapOf 只会触发依赖该 key 的重组
                                tagPositions[index] = tagPosition
                            },
                            modifier = Modifier.fillMaxWidth()
                        )
                        
                        // 底部留白，为模式切换按钮预留空间
                        Spacer(modifier = Modifier.weight(1f))
                    }
                }
                
                // ========== 模式三：弹层列表选择 ==========
                if (tagSelectionMode == TagSelectionMode.LIST_POPUP) {
                    Column(
                        modifier = Modifier.fillMaxSize(),
                        verticalArrangement = Arrangement.Bottom,
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        // 剩余提示 + 下滑归类提示
                        val statusText = if (isAlbumCleanupMode) {
                            "这一组还剩 $remaining 张照片"
                        } else {
                            "${remaining} 张待整理"
                        }
                        Text(
                            text = statusText,
                            style = MaterialTheme.typography.labelMedium.copy(
                                letterSpacing = 2.sp,
                                fontWeight = FontWeight.Medium
                            ),
                            color = textColor.copy(alpha = 0.5f),
                            fontSize = 12.sp
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "↓ 下滑选择图集",
                            style = MaterialTheme.typography.labelSmall,
                            color = textColor.copy(alpha = 0.35f),
                            fontSize = 11.sp
                        )
                        // 底部留白，为切换按钮预留空间
                        Spacer(modifier = Modifier.height(96.dp))
                    }
                }
            }
        }
        
        // 底部模式切换器已移至 DeckScreen 顶层，确保在图片和图集模式下都可见
        if (genieController.isAnimating) {
            GenieEffectOverlay(
                bitmap = genieController.bitmap,
                sourceBounds = genieController.sourceBounds,
                targetX = genieController.targetX,
                targetY = genieController.targetY,
                progress = genieController.progress,
                screenHeight = genieController.screenHeight,
                direction = genieController.direction,
                modifier = Modifier.fillMaxSize()
            )
        }
    }
}

/**
 * 加载状态（带进度条）
 *
 * 显示阶段化的加载进度：
 * - 扫描照片 (0~80%)：显示 "正在扫描照片... 3,247 / 10,532"
 * - 加载图集 (80~95%)：显示 "正在加载图集..."
 * - 即将完成 (95~100%)：显示 "即将完成..."
 */
@Composable
private fun LoadingState(
    progress: Float = 0f,
    phase: String = "正在扫描照片...",
    scanned: Int = 0,
    total: Int = 0
) {
    val isDarkTheme = LocalIsDarkTheme.current
    val textColor = if (isDarkTheme) Color.White else TabulaColors.CatBlack
    val secondaryTextColor = if (isDarkTheme) Color(0xFF8E8E93) else Color(0xFF8E8E93)
    val progressBarColor = if (isDarkTheme) Color.White else TabulaColors.CatBlack
    val trackColor = if (isDarkTheme) Color(0xFF2C2C2E) else Color(0xFFE5E5EA)

    // 平滑动画过渡（避免进度条跳动）
    val animatedProgress by animateFloatAsState(
        targetValue = progress.coerceIn(0f, 1f),
        animationSpec = tween(durationMillis = 300, easing = FastOutSlowInEasing),
        label = "loading_progress"
    )

    // 构建副标题文字
    val subtitleText = if (total > 0 && progress < 0.8f) {
        val formatter = java.text.NumberFormat.getIntegerInstance()
        "${formatter.format(scanned)} / ${formatter.format(total)}"
    } else {
        null
    }

    Box(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.Center
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.padding(horizontal = 48.dp)
        ) {
            // Logo
            Image(
                painter = coil.compose.rememberAsyncImagePainter(model = R.drawable.logo),
                contentDescription = "Tabula Logo",
                modifier = Modifier.size(100.dp)
            )

            Spacer(modifier = Modifier.height(32.dp))

            // 进度条
            LinearProgressIndicator(
                progress = { animatedProgress },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(4.dp)
                    .clip(RoundedCornerShape(2.dp)),
                color = progressBarColor,
                trackColor = trackColor
            )

            Spacer(modifier = Modifier.height(16.dp))

            // 阶段描述
            Text(
                text = phase,
                style = MaterialTheme.typography.bodyLarge,
                color = textColor
            )

            // 数量副标题（仅扫描阶段显示）
            if (subtitleText != null) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = subtitleText,
                    style = MaterialTheme.typography.bodyMedium,
                    color = secondaryTextColor
                )
            }
        }
    }
}

/**
 * 空状态
 */
@Composable
private fun EmptyState(
    onTrashClick: () -> Unit,
    onSettingsClick: () -> Unit,
    topBarDisplayMode: TopBarDisplayMode = TopBarDisplayMode.INDEX
) {
    val isDarkTheme = LocalIsDarkTheme.current
    val textColor = if (isDarkTheme) Color.White else TabulaColors.CatBlack

    Column(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        // 空图库同样保留顶部栏：回收站与设置是用户在图库为空时唯一还能做的两件事。
        // 缺了它，图库一旦为空（权限刚恢复、照片被外部清空、暂存清理把可见照片
        // 全部移入回收站），用户就被困在一个只有 Logo 的页面上，连回收站都进不去。
        // 这是产品缺陷，不是测试问题（#84 的 fullPageFlowThroughHardRestart 正是
        // 撞在这里：它把唯一一张照片移入回收站后重启，图库为空 → 顶部栏消失 →
        // 找不到「回收站」，而回收站里恰恰躺着那张待恢复的照片）。
        TopBar(
            currentIndex = 0,
            totalCount = 0,
            currentImage = null,
            displayMode = topBarDisplayMode,
            onTrashClick = onTrashClick,
            onSettingsClick = onSettingsClick
        )

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
            contentAlignment = Alignment.Center
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
                modifier = Modifier.padding(32.dp)
            ) {
                // Logo
                Image(
                    painter = coil.compose.rememberAsyncImagePainter(model = R.drawable.logo),
                    contentDescription = "Tabula Logo",
                    modifier = Modifier.size(120.dp)
                )
                Spacer(modifier = Modifier.height(24.dp))
                Text(
                    text = "没有找到照片",
                    style = MaterialTheme.typography.headlineMedium.copy(
                        fontWeight = FontWeight.Bold
                    ),
                    color = textColor
                )
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = "请确保已授权访问相册",
                    style = MaterialTheme.typography.bodyMedium,
                    color = textColor.copy(alpha = 0.6f),
                    textAlign = TextAlign.Center
                )
            }
        }
    }
}

/**
 * 图集网格内容
 * 
 * 显示用户创建的图集列表，支持毛玻璃导航栏效果。
 */
@Composable
private fun AlbumsGridContent(
    albums: List<Album>,
    systemBuckets: List<LocalImageRepository.SystemBucket> = emptyList(),
    allImages: List<ImageFile>,
    onCreateAlbum: (String, Long?, String?) -> Unit,
    onAlbumClick: (Album) -> Unit,
    onSystemBucketClick: (String) -> Unit = {},
    onReorderAlbums: (List<String>) -> Unit = {},
    onHideAlbum: ((Album) -> Unit)? = null,  // 隐藏图集
    onExcludeAlbum: ((Album, Boolean) -> Unit)? = null,  // 屏蔽/取消屏蔽图集
    isAlbumExcluded: ((Album) -> Boolean)? = null,  // 检查图集是否被屏蔽
    onSyncClick: () -> Unit = {},
    onSettingsClick: () -> Unit = {},
    showHiddenAlbums: Boolean = false,
    onToggleShowHidden: () -> Unit = {},
    pinnedAlbumNames: Set<String> = emptySet(),
    onNavigateToOtherAlbums: () -> Unit = {},
    pendingCleanupCount: Int = 0,
    onCleanupSourceImages: () -> Unit = {},
    relayMarkCount: Int = 0,
    onOpenStagedCleanup: () -> Unit = {}
) {
    val isDarkTheme = LocalIsDarkTheme.current
    val context = LocalContext.current
    val backgroundColor = if (isDarkTheme) Color.Black else Color(0xFFF2F2F7)
    val textColor = if (isDarkTheme) Color.White else Color(0xFF1C1C1E)
    val secondaryTextColor = if (isDarkTheme) Color(0xFF8E8E93) else Color(0xFF8E8E93)

    var showCreateDialog by remember { mutableStateOf(false) }
    
    // 计算是否有隐藏的图集
    val hasHiddenAlbums = albums.any { it.isHidden }
    
    // 简化后只显示 App 图集，移除了 Tab 切换功能

    // 内容层的滚动状态
    val listState = rememberLazyListState()
    var topBarHeight by remember { mutableStateOf(0.dp) }
    
    val density = LocalDensity.current

    val topBarVisibleHeight = if (topBarHeight > 0.dp) {
        topBarHeight
    } else {
        // 默认高度，状态栏+标题栏
        100.dp
    }

    // 顶部内容间距
    val contentTopPadding = topBarVisibleHeight + 8.dp

    val (displayAlbums, otherAlbums) = remember(albums, showHiddenAlbums, pinnedAlbumNames) {
        consolidateAlbums(albums, showHiddenAlbums, pinnedAlbumNames)
    }

    // ========== 多选模式状态 ==========
    var isSelectionMode by remember { mutableStateOf(false) }
    var selectedAlbumIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var showBulkActionDialog by remember { mutableStateOf(false) }

    // 可选中的图集 ID 集合
    val selectableIds = remember(displayAlbums) {
        displayAlbums.map { it.id }.toSet()
    }

    // 当可见集合变化时，裁剪选中集合
    LaunchedEffect(selectableIds) {
        val clamped = clampSelectionToVisible(selectedAlbumIds, selectableIds)
        if (clamped != selectedAlbumIds) {
            selectedAlbumIds = clamped
        }
        if (selectedAlbumIds.isEmpty() && isSelectionMode) {
            isSelectionMode = false
        }
    }

    // 多选模式返回键处理
    BackHandler(enabled = isSelectionMode) {
        isSelectionMode = false
        selectedAlbumIds = emptySet()
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(backgroundColor)
    ) {
        // 内容区域
        CategorizedAlbumsView(
                appAlbums = displayAlbums,
                systemBuckets = null,  // 简化：只显示 App 图集
                allImages = allImages,
                onAppAlbumClick = onAlbumClick,
                onSystemBucketClick = onSystemBucketClick,
                onReorderAlbums = onReorderAlbums,
                onCreateAlbumClick = { showCreateDialog = true },
                isSelectionMode = isSelectionMode,
                selectedIds = selectedAlbumIds,
                onSelectionChange = { selectedAlbumIds = it },
                onEnterSelectionMode = { initialId ->
                    isSelectionMode = true
                    selectedAlbumIds = setOf(initialId)
                },
                textColor = textColor,
                secondaryTextColor = secondaryTextColor,
                isDarkTheme = isDarkTheme,
                hideHeaders = true,  // 只有 App 图集，不需要分类标题
                listState = listState,
                topPadding = contentTopPadding,
                headerContent = null,
                userScrollEnabled = true,
                otherAlbums = otherAlbums,
                onOtherAlbumsClick = onNavigateToOtherAlbums
            )

        // ========== 顶部导航栏（纯色背景，移除毛玻璃效果以提升性能）==========
        Box(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .background(backgroundColor)
                .onSizeChanged { size ->
                    topBarHeight = with(density) { size.height.toDp() }
                },
            contentAlignment = Alignment.TopCenter
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .padding(bottom = 8.dp)
            ) {
                // 顶部栏内容 - 与照片界面保持一致的padding
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 12.dp, start = 20.dp, end = 20.dp)
                ) {
                    if (isSelectionMode) {
                        // ========== 多选模式顶部栏 ==========
                        Row(
                            modifier = Modifier.fillMaxWidth().then(
                                if (LocalLiquidGlassEnabled.current) Modifier.regularPanel(null, 20.dp) else Modifier
                            ),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            // 左侧关闭按钮
                            IconButton(
                                onClick = {
                                    HapticFeedback.lightTap(context)
                                    isSelectionMode = false
                                    selectedAlbumIds = emptySet()
                                }
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.Close,
                                    contentDescription = "退出选择",
                                    tint = textColor,
                                    modifier = Modifier.size(24.dp)
                                )
                            }

                            // 中间标题 - 使用 weight 避免重叠
                            Text(
                                text = "共 ${selectableIds.size} 图集 · 已选 ${selectedAlbumIds.size}",
                                color = textColor,
                                fontSize = 16.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier
                                    .weight(1f)
                                    .padding(horizontal = 8.dp),
                                textAlign = TextAlign.Center
                            )

                            // 右侧按钮组
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                // 全选/取消全选
                                val allSelected = selectableIds.isNotEmpty() && selectedAlbumIds.containsAll(selectableIds)
                                TextButton(
                                    onClick = {
                                        HapticFeedback.lightTap(context)
                                        selectedAlbumIds = selectAllOrClear(selectableIds.toList(), selectedAlbumIds)
                                    }
                                ) {
                                    Text(
                                        text = if (allSelected) "取消" else "全选",
                                        color = Color(0xFF007AFF),
                                        fontSize = 15.sp,
                                        fontWeight = FontWeight.Medium
                                    )
                                }
                                // 操作按钮
                                TextButton(
                                    onClick = {
                                        HapticFeedback.lightTap(context)
                                        showBulkActionDialog = true
                                    },
                                    enabled = selectedAlbumIds.isNotEmpty()
                                ) {
                                    Text(
                                        text = "操作",
                                        color = if (selectedAlbumIds.isNotEmpty()) Color(0xFF007AFF) else Color(0xFF8E8E93),
                                        fontSize = 15.sp,
                                        fontWeight = FontWeight.Medium
                                    )
                                }
                            }
                        }
                    } else {
                        // ========== 正常模式顶部栏 ==========
                        val glassHeader = LocalLiquidGlassEnabled.current
                        val availableWidth = androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp - 40
                        val tools = 2 + (if (hasHiddenAlbums) 1 else 0) + (if (pendingCleanupCount > 0) 1 else 0)
                        val stackTools = glassHeader && availableWidth < tools * 50 + 20 + 68 * density.fontScale
                        // 标题
                        Text(
                            text = "图集",
                            color = textColor,
                            fontSize = 32.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.align(if (stackTools) Alignment.TopStart else Alignment.CenterStart)
                        )

                        // 右侧按钮组
                        val buttonBgColor = if (isDarkTheme) TabulaColors.CatBlackLight else Color.White
                        val buttonIconColor = if (isDarkTheme) Color.White else TabulaColors.CatBlack
                        
                        Row(
                            modifier = Modifier.align(Alignment.CenterEnd)
                                .then(if (stackTools) Modifier.padding(top = with(density) { 48.sp.toDp() }) else Modifier)
                                .then(
                                if (glassHeader) Modifier.regularPanel(null, 20.dp).padding(3.dp)
                                else Modifier
                            ),
                            horizontalArrangement = Arrangement.spacedBy(if (LocalLiquidGlassEnabled.current) 2.dp else 8.dp)
                        ) {
                            // 显示/隐藏 隐藏图集按钮（仅当有隐藏图集时显示）
                            if (hasHiddenAlbums) {
                                ActionIconButton(
                                    homeTool = true,
                                    icon = if (showHiddenAlbums) Icons.Outlined.Visibility else Icons.Outlined.VisibilityOff,
                                    contentDescription = if (showHiddenAlbums) "隐藏已隐藏的图集" else "显示隐藏的图集",
                                    onClick = {
                                        com.tabula.v3.ui.util.HapticFeedback.lightTap(context)
                                        onToggleShowHidden()
                                    },
                                    backgroundColor = if (showHiddenAlbums) {
                                        Color(0xFF007AFF).copy(alpha = 0.15f)
                                    } else {
                                        buttonBgColor
                                    },
                                    iconColor = if (showHiddenAlbums) {
                                        Color(0xFF007AFF)
                                    } else {
                                        buttonIconColor
                                    }
                                )
                            }
                            
                            // 清理原图按钮（有待清理的原图时显示）
                            if (pendingCleanupCount > 0) {
                                ActionIconButton(
                                    homeTool = true,
                                    icon = Icons.Outlined.CleaningServices,
                                    contentDescription = "清理原图",
                                    onClick = {
                                        com.tabula.v3.ui.util.HapticFeedback.lightTap(context)
                                        onCleanupSourceImages()
                                    },
                                    backgroundColor = Color(0xFFFF9500).copy(alpha = 0.15f),
                                    iconColor = Color(0xFFFF9500)
                                )
                            }
                            
                            // 暂存清理按钮（截图与下载旧图，按来源与存入时间整理）
                            Box {
                                ActionIconButton(
                                    homeTool = true,
                                    icon = Icons.Outlined.PhotoLibrary,
                                    contentDescription = "暂存清理",
                                    onClick = {
                                        com.tabula.v3.ui.util.HapticFeedback.lightTap(context)
                                        onOpenStagedCleanup()
                                    },
                                    backgroundColor = buttonBgColor,
                                    iconColor = buttonIconColor
                                )
                                if (relayMarkCount > 0) {
                                    Badge(
                                        modifier = Modifier.align(Alignment.TopEnd),
                                        containerColor = Color(0xFF1261C1),
                                        contentColor = Color.White
                                    ) { Text(if (relayMarkCount > 99) "99+" else relayMarkCount.toString()) }
                                }
                            }

                            // 设置按钮
                            ActionIconButton(
                                    homeTool = true,
                                icon = Icons.Outlined.Settings,
                                contentDescription = "设置",
                                onClick = {
                                    com.tabula.v3.ui.util.HapticFeedback.lightTap(context)
                                    onSettingsClick()
                                },
                                backgroundColor = buttonBgColor,
                                iconColor = buttonIconColor
                            )
                        }
                    }
                }
            }
        }
    }
    
    // 新建图集对话框
    if (showCreateDialog) {
        AlbumEditDialog(
            existingAlbumNames = albums.flatMap { listOf(it.name, it.displayName) },
            onDismiss = { showCreateDialog = false },
            onConfirm = { name, color, emoji ->
                onCreateAlbum(name, color, emoji)
                showCreateDialog = false
            }
        )
    }

    // ========== 批量操作对话框 ==========
    if (showBulkActionDialog) {
        var checkExclude by remember { mutableStateOf(false) }
        var checkHide by remember { mutableStateOf(false) }

        AlertDialog(
            onDismissRequest = { showBulkActionDialog = false },
            title = {
                Text(
                    text = "批量操作",
                    fontWeight = FontWeight.Bold,
                    fontSize = 18.sp
                )
            },
            text = {
                Column {
                    Text(
                        text = "已选 ${selectedAlbumIds.size} 个图集，选择要执行的操作：",
                        fontSize = 14.sp,
                        color = Color(0xFF8E8E93),
                        modifier = Modifier.padding(bottom = 12.dp)
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { checkExclude = !checkExclude }
                            .padding(vertical = 4.dp)
                    ) {
                        Checkbox(
                            checked = checkExclude,
                            onCheckedChange = { checkExclude = it }
                        )
                        Text(
                            text = "屏蔽图集",
                            fontSize = 16.sp,
                            modifier = Modifier.padding(start = 4.dp)
                        )
                    }
                    Text(
                        text = "屏蔽后图集中的照片不会出现在推荐流中",
                        fontSize = 12.sp,
                        color = Color(0xFF8E8E93),
                        modifier = Modifier.padding(start = 48.dp, bottom = 8.dp)
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { checkHide = !checkHide }
                            .padding(vertical = 4.dp)
                    ) {
                        Checkbox(
                            checked = checkHide,
                            onCheckedChange = { checkHide = it }
                        )
                        Text(
                            text = "隐藏图集",
                            fontSize = 16.sp,
                            modifier = Modifier.padding(start = 4.dp)
                        )
                    }
                    Text(
                        text = "隐藏后图集不会在图集列表中显示",
                        fontSize = 12.sp,
                        color = Color(0xFF8E8E93),
                        modifier = Modifier.padding(start = 48.dp)
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val selectedAlbumsList = displayAlbums.filter { it.id in selectedAlbumIds }
                        selectedAlbumsList.forEach { album ->
                            if (checkExclude) onExcludeAlbum?.invoke(album, true)
                            if (checkHide) onHideAlbum?.invoke(album)
                        }
                        showBulkActionDialog = false
                        isSelectionMode = false
                        selectedAlbumIds = emptySet()
                    },
                    enabled = checkHide || checkExclude
                ) {
                    Text(
                        text = "确定",
                        color = if (checkHide || checkExclude) Color(0xFF007AFF) else Color(0xFF8E8E93),
                        fontWeight = FontWeight.SemiBold
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { showBulkActionDialog = false }) {
                    Text(
                        text = "取消",
                        color = Color(0xFF8E8E93)
                    )
                }
            }
        )
    }
}

@Composable
private fun AlbumsGrid(
    albums: List<Album>,
    allImages: List<ImageFile>,
    onAlbumClick: (Album) -> Unit,
    textColor: Color,
    secondaryTextColor: Color,
    isDarkTheme: Boolean
) {
    val context = LocalContext.current
    
    // 建立 ID 到 ImageFile 的映射，加速查找
    // C1/T03-COVER：多值映射——跨卷同 ID 行不折叠。
    val imageMap = remember(allImages) { allImages.groupBy { it.id } }

    LazyVerticalGrid(
        columns = GridCells.Fixed(2),
        contentPadding = PaddingValues(16.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalArrangement = Arrangement.spacedBy(24.dp),
        modifier = Modifier.fillMaxSize()
    ) {
        // 提示文字
        item(span = { GridItemSpan(2) }) {
            Text(
                text = "点击查看详情",
                color = secondaryTextColor,
                fontSize = 13.sp,
                modifier = Modifier.padding(bottom = 8.dp)
            )
        }

        items(albums) { album ->
            // C1/T03-COVER：封面解析按完整媒体身份（卷|ID）——跨卷同 ID 不串图。
            val coverImage = album.coverImageId?.let { coverId ->
                resolveCoverRow(album.coverVolumeName, coverId, imageMap[coverId].orEmpty())
            }
            val coverUri = coverImage?.uri 
            
            // 跟踪图片加载状态
            var loadFailed by remember { mutableStateOf(false) }
            
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier
                    .clickable { 
                        com.tabula.v3.ui.util.HapticFeedback.lightTap(context)
                        onAlbumClick(album) 
                    }
            ) {
                // 封面图容器
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .aspectRatio(1f) // 正方形
                        .clip(RoundedCornerShape(20.dp))
                        .background(
                            color = if (isDarkTheme) Color(0xFF1C1C1E) else Color.White
                        )
                ) {
                   if (coverUri != null && !loadFailed) {
                       // C1/T03-COVERKEY：封面请求经生产构造器（身份+内容版本键）。
                       AsyncImage(
                           model = coverImageRequest(
                               context, coverImage!!, "deck_album_cover_", crossfade = true
                           ),
                           contentDescription = null,
                           contentScale = ContentScale.Crop,
                           modifier = Modifier.fillMaxSize(),
                           onError = { loadFailed = true }
                       )
                   } else {
                       // 没有图片或加载失败时的背景色
                       val albumColor = album.color?.let { Color(it) } ?: Color(0xFF7986CB)
                       Box(
                           modifier = Modifier
                               .fillMaxSize()
                               .background(albumColor.copy(alpha = 0.2f)),
                           contentAlignment = Alignment.Center
                       ) {
                           if (album.emoji != null) {
                               Text(
                                   text = album.emoji,
                                   fontSize = 32.sp
                               )
                           } else {
                               Box(
                                   modifier = Modifier
                                       .size(32.dp)
                                       .background(albumColor, RoundedCornerShape(8.dp))
                               )
                           }
                       }
                   }
                }
                
                Spacer(modifier = Modifier.height(8.dp))
                
                // 标题
                Text(
                    text = album.displayName,
                    color = textColor,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Medium,
                    textAlign = TextAlign.Center,
                    maxLines = 1
                )
                
                // 数量
                Text(
                    text = "${album.imageCount} 张",
                    color = secondaryTextColor,
                    fontSize = 13.sp,
                )
            }
        }
        
        // 底部留白，为了不被 toggle 遮挡
        item(span = { GridItemSpan(2) }) {
            Spacer(modifier = Modifier.height(80.dp))
        }
    }
}

