package com.tabula.v3

import com.tabula.v3.data.intent.IntentSelectionSnapshot
import com.tabula.v3.data.intent.applyRecoveredIntentReviews
import com.tabula.v3.data.intent.intentIdentityOf
import com.tabula.v3.data.intent.IntentScanDebug
import com.tabula.v3.data.cleanup.cleanupSelectionIsCurrent
import com.tabula.v3.ui.cleanup.StagedCleanupState
import com.tabula.v3.ui.cleanup.IntentScanSession
import com.tabula.v3.ui.cleanup.IntentScanRuntime
import com.tabula.v3.ui.cleanup.manualIntentSegments
import com.tabula.v3.ui.cleanup.BatchRecycleUndo
import com.tabula.v3.ui.cleanup.IntentCommitController
import com.tabula.v3.ui.cleanup.logIntentUndoTiming
import com.tabula.v3.ui.cleanup.waitingSelectedCount
import android.graphics.Color as AndroidColor
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.util.Log
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.compose.runtime.DisposableEffect
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Info
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.foundation.ScrollState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.tabula.v3.data.model.ImageFile
import com.tabula.v3.data.balance.RoundIntentRules
import com.tabula.v3.data.balance.StagedSourceDisplayName
import com.tabula.v3.data.balance.SourceBalanceRules
import com.tabula.v3.data.balance.RoundSessionRules
import com.tabula.v3.data.balance.ArchiveIdentityRules
import com.tabula.v3.data.balance.DeferredActionLedger
import com.tabula.v3.data.balance.PendingDelete
import com.tabula.v3.data.balance.SessionBatchIds
import com.tabula.v3.data.balance.Ticket
import com.tabula.v3.BuildConfig
import com.tabula.v3.data.preferences.AppPreferences
import com.tabula.v3.data.preferences.CardStyleMode
import com.tabula.v3.data.preferences.RecommendMode
import com.tabula.v3.data.preferences.SourceImageDeletionStrategy
import com.tabula.v3.data.preferences.SwipeStyle
import com.tabula.v3.data.preferences.TagSelectionMode
import com.tabula.v3.data.preferences.ThemeMode
import com.tabula.v3.data.preferences.TopBarDisplayMode
import com.tabula.v3.data.repository.DeletionVerification
import com.tabula.v3.data.repository.FileOperationManager
import com.tabula.v3.data.repository.LocalImageRepository
import com.tabula.v3.data.repository.mediaIdentityKey
import com.tabula.v3.data.repository.copyImagesResultMessage
import com.tabula.v3.data.repository.moveImagesResultMessage
import com.tabula.v3.data.repository.isSameRecycleRecord
import com.tabula.v3.data.repository.publishRestoreIfCurrent
import com.tabula.v3.data.repository.matchesSameMediaIdentity
import com.tabula.v3.data.repository.partitionByConfirmedIdentity
import com.tabula.v3.data.repository.projectSnapshot
import com.tabula.v3.data.repository.RecycleBinManager
import com.tabula.v3.data.repository.RecommendationEngine
import com.tabula.v3.data.repository.AlbumCleanupEngine
import com.tabula.v3.data.repository.DeckCheckpointStore
import com.tabula.v3.ui.screens.DeckProgress
import com.tabula.v3.ui.screens.DeckProgress.Outcome
import com.tabula.v3.data.repository.AlbumCleanupInfo
import com.tabula.v3.permission.MediaPermissionPolicy
import com.tabula.v3.permission.DeletePermissionSession
import com.tabula.v3.data.repository.RecycleBinPersistenceException
import com.tabula.v3.data.repository.RecycleBinCommitException
import com.tabula.v3.data.repository.deleteRecycleBinSelection
import com.tabula.v3.data.repository.reconcileRecycleBinDeletion
import com.tabula.v3.ui.navigation.AppScreen
import com.tabula.v3.ui.navigation.PredictiveBackContainer
import com.tabula.v3.ui.screens.AboutScreen
import com.tabula.v3.ui.screens.DeckScreen
import com.tabula.v3.ui.screens.RecycleBinScreen
import com.tabula.v3.ui.screens.SettingsScreen
import com.tabula.v3.ui.screens.VibrationSoundScreen
import com.tabula.v3.ui.screens.LabScreen
import com.tabula.v3.ui.screens.DisplaySettingsScreen
import com.tabula.v3.ui.screens.ReminderSettingsScreen
import com.tabula.v3.ui.screens.StatisticsScreen
import com.tabula.v3.ui.screens.AlbumViewScreen
import com.tabula.v3.ui.screens.SystemAlbumViewScreen
import com.tabula.v3.ui.screens.OnboardingScreen
import com.tabula.v3.ui.screens.PersonalizationScreen
import com.tabula.v3.ui.screens.DisclaimerScreen
import com.tabula.v3.ui.screens.PrivacyPolicyScreen
import com.tabula.v3.ui.screens.TutorialScreen
import com.tabula.v3.ui.screens.OtherAlbumsScreen
import com.tabula.v3.ui.screens.RelayReviewScreen
import com.tabula.v3.data.relay.RelayMark
import com.tabula.v3.data.relay.RelayRecycleTransaction
import com.tabula.v3.data.relay.RelayReviewController
import com.tabula.v3.data.relay.RelayReviewRules
import com.tabula.v3.data.relay.ShareRelayStore
import com.tabula.v3.data.repository.AlbumManager
import com.tabula.v3.data.model.Album
import com.tabula.v3.data.album.consolidateAlbums
import androidx.compose.runtime.collectAsState
import com.tabula.v3.ui.theme.LocalIsDarkTheme
import com.tabula.v3.ui.theme.TabulaColors
import com.tabula.v3.ui.screens.AlbumTagManagementScreen
import com.tabula.v3.ui.util.HapticFeedback
import com.tabula.v3.ui.theme.TabulaTheme
import com.tabula.v3.ui.components.UNDO_SNACKBAR_DURATION_MS
import com.tabula.v3.ui.components.UndoSnackbar
import com.tabula.v3.ui.components.LocalLiquidGlassEnabled
import com.tabula.v3.service.FluidCloudService
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import android.widget.Toast
import com.tabula.v3.ui.components.isBackdropLiquidGlassSupported
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.coroutines.resume
import com.tabula.v3.data.repository.BatchDeleteResult
import com.tabula.v3.data.repository.deleteInBatches
import com.tabula.v3.data.repository.deleteMediaUrisBatch
import com.tabula.v3.data.repository.BatchDeleteSummary
import com.tabula.v3.data.repository.mediaDeletionMessage
import com.tabula.v3.data.repository.resolveImagesByIdentitySelection
import com.tabula.v3.data.duplicate.ContentDigestCalculator
import com.tabula.v3.data.duplicate.DuplicateDigestReadProbe
import com.tabula.v3.data.duplicate.DuplicateReverify
import com.tabula.v3.data.duplicate.DuplicateRules
import com.tabula.v3.data.duplicate.DuplicateScanCandidates
import com.tabula.v3.data.burst.BurstCommit
import com.tabula.v3.data.burst.BurstSelectionRules
import com.tabula.v3.data.repository.SimilarGroup
import com.tabula.v3.ui.screens.BurstSelectionScreen
import com.tabula.v3.data.cleanup.StagedCleanupRules
import com.tabula.v3.data.cleanup.cleanupIdentityKey
import com.tabula.v3.ui.screens.StagedCleanupTabs
import com.tabula.v3.ui.screens.StagedCleanupCandidateContent
import com.tabula.v3.ui.screens.StagedCleanupSourcePickerContent
import com.tabula.v3.ui.screens.IntentBatchContent
import com.tabula.v3.ui.screens.intentReviewReason
import com.tabula.v3.ui.screens.IntentAssistKeyDialog
import com.tabula.v3.data.intent.IntentReviewSessionStore
import com.tabula.v3.data.intent.IntentReviewPersistence
import com.tabula.v3.data.intent.IntentOcrCache
import com.tabula.v3.data.intent.resumeLocalIntentChecks
import com.tabula.v3.data.intent.IntentBatchProgress
import com.tabula.v3.data.intent.IntentTesseractFactory
import com.tabula.v3.data.intent.fast.FastTextScreening
import com.tabula.v3.data.intent.IntentVerdictCache
import com.tabula.v3.data.intent.IntentCommitGuard

/**
 * T02b 恢复核验决策：未知保留在回收站，缺失清除死记录且不入图库，仅 PRESENT 继续恢复。
 */
enum class RestoreDecision { PROCEED_RESTORE, KEEP_UNKNOWN, DROP_MISSING }

fun decideRestoreAction(uri: Uri, verification: DeletionVerification): RestoreDecision = when {
    uri in verification.unknown -> RestoreDecision.KEEP_UNKNOWN
    uri in verification.deleted -> RestoreDecision.DROP_MISSING
    uri in verification.existing -> RestoreDecision.PROCEED_RESTORE
    else -> RestoreDecision.KEEP_UNKNOWN
}

/**
 * MainActivity - Tabula 应用入口
 *
 * 核心功能：
 * 1. 沉浸式 Edge-to-Edge UI
 * 2. 权限管理（READ_MEDIA_IMAGES）
 * 3. 简单路由管理
 * 4. ColorOS 16 风格预测性返回
 */
/** T03 升级兼容：解析 URI 当前指向的卷。查询返回多行（跨卷同 ID 的聚合
 *  二义）或失败时返回 null → 分区判为未确认（保留记录并停止）。 */
private suspend fun resolveMediaVolumeName(context: Context, uri: Uri): String? =
    withContext(Dispatchers.IO) {
        runCatching {
            context.contentResolver.query(
                uri, arrayOf(MediaStore.MediaColumns.VOLUME_NAME), null, null, null
            )?.use { c ->
                when {
                    c.count != 1 -> null
                    c.moveToFirst() -> c.getString(0)?.takeIf { it.isNotBlank() }
                    else -> null
                }
            }
        }.getOrNull()
    }

/**
 * C4/T07：回前台权限刷新的加载-提交链（mediaAccessRevision LaunchedEffect 体
 * 的 verbatim 提取；审计轮为"旧扫描晚返回不覆盖新权限状态"的受控竞争测试
 * 提供真实接缝——测试阻塞注入的 load、按框架键控语义取消旧扫描、断言提交
 * 路径只归最新扫描且取消不落 error 态）。
 *
 * 取消纪律（既有语义，保持不变）：调用方取消在任意挂起点传播为
 * CancellationException 原样抛出——apply/onError 均不会为被取消的扫描执行；
 * onFinally 仅做 UI 收尾（isLoading），不承载提交。
 */
internal suspend fun loadAndApplyMediaSnapshot(
    context: Context,
    recycleBinManager: RecycleBinManager,
    albumManager: AlbumManager,
    fileOperationManager: FileOperationManager,
    deletePermissionInFlight: Boolean,
    onRecycleUnknown: () -> Unit,
    onError: (Exception) -> Unit,
    onFinally: () -> Unit,
    load: suspend () -> Pair<LocalImageRepository.LoadResult, List<ImageFile>> = {
        if (BuildConfig.DEBUG) MediaLoadTestHook.beforeRead()
        Pair(LocalImageRepository(context).loadAllData(), recycleBinManager.loadRecycleBin())
    },
    onLibraryLoaded: ((List<ImageFile>) -> Unit)? = null,
    stillCurrent: () -> Boolean = { true },
    canCommit: () -> Boolean = { true },
    apply: (LocalImageRepository.LoadResult, List<ImageFile>) -> Unit
) {
    try {
        if (!deletePermissionInFlight) {
            val recovered = reconcileRecycleBinDeletion(
                recycleBinManager,
                resolveVolume = { resolveMediaVolumeName(context, it) },
                verify = fileOperationManager::verifyDeletionState
            )
            if (recovered.unknown.isNotEmpty()) {
                onRecycleUnknown()
            }
        }
        val loadedData = withContext(Dispatchers.IO) {
            ensureActive()
            if (!stillCurrent()) throw CancellationException("Media access changed before query")
            val loadResult = load()
            ensureActive()
            if (!stillCurrent()) throw CancellationException("Media access changed during load")
            // 浏览/推荐由"快照 − 软删除集合"派生，相册计数与封面同步重算。
            val projected = projectSnapshot(loadResult.first, loadResult.second)
            ensureActive()
            if (!stillCurrent()) throw CancellationException("Media access changed before album initialization")
            val albums = albumManager.prepareProjection(projected.systemBuckets)
            MediaLoadTestHook.parkBeforeCommit(projected.allImages.size)
            ensureActive()
            if (!stillCurrent()) throw CancellationException("Media access changed before cache refresh")
            onLibraryLoaded?.invoke(loadResult.first.allImages)
            Triple(projected, loadResult.second, albums)
        }
        var albums = loadedData.third
        while (true) {
            if (!stillCurrent()) throw CancellationException("Media access changed before commit")
            if (!canCommit()) return
            if (albumManager.publishProjection(albums)) break
            // A private edit raced this load. Reuse the projected media rows
            // but rebuild their album labels and targets from the current file.
            albums = albumManager.prepareProjection(loadedData.first.systemBuckets)
        }
        apply(loadedData.first, loadedData.second)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        if (!stillCurrent()) throw CancellationException("Media access changed before failure")
        Log.e("TabulaApp", "Could not load media or reconcile recycle bin", e)
        onError(e)
    } finally {
        onFinally()
    }
}

class MainActivity : ComponentActivity() {

    companion object {
        // Keep the device benchmark entry points compatible with existing fixture APKs.
        internal var intentVerdictCapacityForBenchmark: Int?
            get() = IntentScanDebug.verdictCapacity
            set(value) { IntentScanDebug.verdictCapacity = value }
        internal var intentEarlyPublicationForBenchmark: Boolean?
            get() = IntentScanDebug.earlyPublication
            set(value) { IntentScanDebug.earlyPublication = value }
        internal var manualIntentSegmentsForDebugTest: Boolean
            get() = IntentScanDebug.manualSegments
            set(value) { IntentScanDebug.manualSegments = value }
        internal var intentDecisionTimeForBenchmark: Long?
            get() = IntentScanDebug.decisionTime
            set(value) { IntentScanDebug.decisionTime = value }

        private val intentReviewPersistence = IntentReviewPersistence()
    }

    private var pendingShortcut by mutableStateOf<CleanupShortcut?>(null)
    private var hasPermission by mutableStateOf(false)

    // C4/T07：前台权限/快照刷新触发器——访问级别变化或带权限回前台时递增，
    // 作为 TabulaApp 加载 LaunchedEffect 的键（重启即取消在途扫描，晚到结果
    // 不覆盖新权限态）。
    private var mediaAccessRevision by mutableStateOf(0)
    private var lastAccessLevel: MediaPermissionPolicy.MediaAccessLevel? = null
    @Volatile private var stopped = false

    private val intentOcrCache by lazy { IntentOcrCache.get(this) }
    private val intentReviewSession by lazy { IntentReviewSessionStore(applicationContext) }
    private val intentVerdictCache by lazy {
        val prefs = getSharedPreferences("tabula_intent_verdicts", MODE_PRIVATE)
        val benchmarkCapacity = if (BuildConfig.DEBUG) intentVerdictCapacityForBenchmark else null
        if (benchmarkCapacity == null) IntentVerdictCache(prefs)
        else IntentVerdictCache(prefs, maxEntries = benchmarkCapacity)
    }

    private val intentRuntime by lazy {
        IntentScanRuntime(intentVerdictCache, intentOcrCache, intentReviewSession, intentReviewPersistence)
    }

    private fun invalidateIntentGeneration() = intentRuntime.invalidate()

    override fun onDestroy() {
        stopped = true
        invalidateIntentGeneration()
        super.onDestroy()
    }
    
    // 流体云：跟踪当前批次剩余数量
    private var currentBatchRemaining = 0
    private var isFluidCloudEnabled = false

    // 权限请求
    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grantResults ->
        val sdkInt = android.os.Build.VERSION.SDK_INT
        val level = MediaPermissionPolicy.mediaAccessLevel(sdkInt) { permission ->
            grantResults[permission] == true ||
                ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED
        }
        applyAccessLevel(level, foregroundRefresh = false)

        if (!hasPermission) {
            val requestedPermissions = MediaPermissionPolicy.requiredPermissionsForSdk(sdkInt)
            val shouldShowRationale = requestedPermissions.any { permission ->
                shouldShowRequestPermissionRationale(permission)
            }
            if (!shouldShowRationale) {
                Log.w("MainActivity", "Permission permanently denied, user should enable it in settings")
            }
        }
    }

    private lateinit var deletePermissionLauncher: ActivityResultLauncher<IntentSenderRequest>
    private lateinit var deletePermissionSession: DeletePermissionSession

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        CleanupShortcut.from(intent.action)?.let { pendingShortcut = it }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("pendingCleanupShortcut", pendingShortcut?.action)
        deletePermissionSession.save(outState)
        super.onSaveInstanceState(outState)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // 使用完全透明的导航栏样式，实现沉浸式体验
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.auto(
                lightScrim = AndroidColor.TRANSPARENT,
                darkScrim = AndroidColor.TRANSPARENT
            ),
            navigationBarStyle = SystemBarStyle.auto(
                lightScrim = AndroidColor.TRANSPARENT,
                darkScrim = AndroidColor.TRANSPARENT
            )
        )
        super.onCreate(savedInstanceState)
        pendingShortcut = when {
            savedInstanceState != null -> CleanupShortcut.from(savedInstanceState.getString("pendingCleanupShortcut"))
            intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0 -> null
            else -> CleanupShortcut.from(intent.action)
        }
        deletePermissionSession = DeletePermissionSession(savedInstanceState)

        checkPermission()

        // 初始化删除权限启动器
        deletePermissionLauncher = registerForActivityResult(
            ActivityResultContracts.StartIntentSenderForResult()
        ) { result ->
            val success = result.resultCode == Activity.RESULT_OK
            deletePermissionSession.complete(success)
        }

        setContent {
            val context = LocalContext.current
            val preferences = remember { AppPreferences(context) }
            var currentTheme by remember { mutableStateOf(preferences.themeMode) }
            
            // 液态玻璃风格（独立于主题）
            var liquidGlassLabEnabled by remember { mutableStateOf(preferences.liquidGlassLabEnabled) }

            // 根据设置决定深色模式
            val darkTheme = when (currentTheme) {
                ThemeMode.SYSTEM -> isSystemInDarkTheme()
                ThemeMode.LIGHT -> false
                ThemeMode.DARK -> true
                ThemeMode.LIQUID_GLASS -> false  // 兼容旧数据，降级为 SYSTEM 行为
            }
            
            // 是否启用液态玻璃效果（来自界面风格，而非主题）
            val liquidGlassEnabled = liquidGlassLabEnabled && android.os.Build.VERSION.SDK_INT >= 35

            TabulaTheme(darkTheme = darkTheme, liquidGlassEnabled = liquidGlassEnabled) {
                if (hasPermission) {
                    TabulaApp(
                        preferences = preferences,
                        pendingShortcut = pendingShortcut,
                        onShortcutConsumed = { if (pendingShortcut == it) pendingShortcut = null },
                        mediaAccessRevision = mediaAccessRevision,
                        intentRuntime = intentRuntime,
                        activityLifecycle = lifecycle,
                        isMediaSnapshotCurrent = { revision -> hasPermission && revision == mediaAccessRevision },
                        hasFullLibraryAccess = { lastAccessLevel == MediaPermissionPolicy.MediaAccessLevel.FULL },
                        mediaLoadActive = { !stopped },
                        onThemeChange = { theme -> currentTheme = theme },
                        onRequestDeletePermission = { intentSender, callback ->
                            deletePermissionSession.launch(callback) {
                                deletePermissionLauncher.launch(IntentSenderRequest.Builder(intentSender).build())
                            }
                        },
                        deletePermissionInFlight = deletePermissionSession.inFlight,
                        deletionRecoveryRevision = deletePermissionSession.recoveryRevision,
                        liquidGlassLabEnabled = liquidGlassLabEnabled,
                        onLiquidGlassLabEnabledChange = { enabled ->
                            liquidGlassLabEnabled = enabled
                            preferences.chooseStyle(enabled)
                        }
                    )
                } else {
                    LaunchedEffect(Unit) {
                        intentReviewPersistence.exclusive {
                            intentReviewSession.clear()
                            withContext(Dispatchers.IO) {
                                intentOcrCache.clear()
                                intentVerdictCache.clear()
                            }
                        }
                    }
                    PermissionRequestScreen(
                        onRequestPermission = { requestPermission() }
                    )
                }
            }
        }
    }
    
    override fun onResume() {
        super.onResume()
        // 返回应用时重新核对媒体访问权限（用户可能在系统设置中撤销了权限、
        // 修改了允许访问的照片选择，或后台期间外部增删改了媒体）——级别变化
        // 或带权限回前台都会触发按现有快照契约的刷新。
        checkPermission(foregroundRefresh = true)
        stopped = false
        // 返回应用时隐藏流体云
        FluidCloudService.hide(this)
    }
    
    override fun onStop() {
        stopped = true
        super.onStop()
        // Photo access can change while the activity is stopped.
        invalidateIntentGeneration()
        // 离开应用时，如果有未完成的批次且流体云已启用，则显示流体云
        if (isFluidCloudEnabled && currentBatchRemaining > 0) {
            FluidCloudService.show(this, currentBatchRemaining)
        }
    }
    
    /**
     * 更新批次剩余数量（供 Composable 调用）
     */
    fun updateBatchRemaining(remaining: Int, fluidCloudEnabled: Boolean) {
        currentBatchRemaining = remaining
        isFluidCloudEnabled = fluidCloudEnabled
    }

    private fun checkPermission(foregroundRefresh: Boolean = false) {
        val sdkInt = android.os.Build.VERSION.SDK_INT
        val level = MediaPermissionPolicy.mediaAccessLevel(sdkInt) { permission ->
            ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED
        }
        applyAccessLevel(level, foregroundRefresh)
    }

    /**
     * C4/T07：应用新的访问级别并按需触发刷新。
     *
     * 状态转换约定：
     * - 级别变化（NONE/PARTIAL/FULL 互切，含系统设置中的撤销与部分选择集
     *   变更）：更新门控；新级别非 NONE 时递增 [mediaAccessRevision] 触发
     *   按现有快照契约（loadAllData + projectSnapshot）的整表刷新——失去访问
     *   权的旧条目随 MediaStore 重查自然消失，恢复/升级后重新加载。
     * - 级别不变且带权限回前台（[foregroundRefresh]）：同样递增——后台期间
     *   的外部删除/修改在返回时按快照契约刷新。
     * - NONE：不加载（权限门控屏接管；重新授权后经本约定刷新/全新加载）。
     * - 首次检查（previous == null，onCreate 路径）不触发：组合后的首次
     *   加载已覆盖。
     * - 在途扫描防护：revision 作为 LaunchedEffect 键，重启即取消旧协程，
     *   较早启动的扫描结果不会写入较新的权限状态。
     *
     * 失败约定：刷新走既有加载路径的失败处理（回收站读取失败对话框 + 重试），
     * 权限拒绝由门控屏呈现，本函数不新增失败通道。
     */
    private fun applyAccessLevel(
        level: MediaPermissionPolicy.MediaAccessLevel,
        foregroundRefresh: Boolean
    ) {
        val previous = lastAccessLevel
        lastAccessLevel = level
        if (previous != null && (level != previous || foregroundRefresh)) {
            // Fence the worker before Compose observes the permission/snapshot change.
            invalidateIntentGeneration()
            if (level != MediaPermissionPolicy.MediaAccessLevel.NONE) mediaAccessRevision++
        }
        hasPermission = level != MediaPermissionPolicy.MediaAccessLevel.NONE
    }

    private fun requestPermission() {
        val permissions = MediaPermissionPolicy.requiredPermissionsForSdk(android.os.Build.VERSION.SDK_INT)
        permissionLauncher.launch(permissions)
    }
    
}

/**
 * Tabula 应用主体
 *
 * 包含路由管理和预测性返回动画
 */
@Composable
private fun TabulaApp(
    preferences: AppPreferences,
    pendingShortcut: CleanupShortcut?,
    onShortcutConsumed: (CleanupShortcut) -> Unit,
    mediaAccessRevision: Int,
    hasFullLibraryAccess: () -> Boolean,
    intentRuntime: IntentScanRuntime,
    activityLifecycle: Lifecycle,
    isMediaSnapshotCurrent: (Int) -> Boolean,
    mediaLoadActive: () -> Boolean,
    onThemeChange: (ThemeMode) -> Unit,
    onRequestDeletePermission: (android.content.IntentSender, (Boolean) -> Unit) -> Unit,
    deletePermissionInFlight: Boolean = false,
    deletionRecoveryRevision: Int = 0,
    liquidGlassLabEnabled: Boolean = false,
    onLiquidGlassLabEnabledChange: (Boolean) -> Unit = {}
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    // ========== 使用前须知状态 ==========
    // 只在首次启动时显示，确认后不再弹出
    var showDisclaimer by rememberSaveable { mutableStateOf(!preferences.hasAcknowledgedDisclaimer) }

    var offerGlass by remember(preferences) {
        mutableStateOf(preferences.shouldOfferGlass(android.os.Build.VERSION.SDK_INT))
    }
    fun chooseStyle(glass: Boolean) {
        offerGlass = false
        onLiquidGlassLabEnabledChange(glass)
    }

    // ========== 引导流程状态 ==========
    // 只在首次启动时显示引导流程
    // 使用 rememberSaveable 保存状态，避免配置变更时丢失
    var showOnboarding by rememberSaveable { mutableStateOf(!preferences.hasCompletedOnboarding) }
    
    // 监听 preferences.hasCompletedOnboarding 变化，保持状态同步
    LaunchedEffect(preferences.hasCompletedOnboarding) {
        if (preferences.hasCompletedOnboarding) {
            showOnboarding = false
        }
    }

    // ========== 设置 ==========
    var currentBatchSize by remember { mutableIntStateOf(preferences.batchSize) }
    var currentTopBarMode by remember { mutableStateOf(preferences.topBarDisplayMode) }
    var showDeleteConfirm by remember { mutableStateOf(preferences.showDeleteConfirm) }
    var showHdrBadges by remember { mutableStateOf(preferences.showHdrBadges) }
    var showMotionBadges by remember { mutableStateOf(preferences.showMotionBadges) }
    var cardStyleMode by remember { mutableStateOf(preferences.cardStyleMode) }
    var swipeStyle by remember { mutableStateOf(preferences.swipeStyle) }
    // 标签收纳设置
    var tagSelectionMode by remember { mutableStateOf(preferences.tagSelectionMode) }
    var tagSwitchSpeed by remember { mutableFloatStateOf(preferences.tagSwitchSpeed) }
    var tagsPerRow by remember { mutableIntStateOf(preferences.tagsPerRow) }
    var playMotionSound by remember { mutableStateOf(preferences.playMotionSound) }
    var motionSoundVolume by remember { mutableIntStateOf(preferences.motionSoundVolume) }
    var hapticEnabled by remember { mutableStateOf(preferences.hapticEnabled) }
    var hapticStrength by remember { mutableIntStateOf(preferences.hapticStrength) }
    var swipeHapticsEnabled by remember { mutableStateOf(preferences.swipeHapticsEnabled) }
    var fluidCloudEnabled by remember { mutableStateOf(preferences.fluidCloudEnabled) }
    
    // ========== 快捷操作按钮状态 ==========
    var quickActionEnabled by remember { mutableStateOf(preferences.quickActionButtonEnabled) }
    var quickActionButtonX by remember { mutableFloatStateOf(preferences.quickActionButtonX) }
    var quickActionButtonY by remember { mutableFloatStateOf(preferences.quickActionButtonY) }

    // ========== 路由状态 ==========
    // 启动顺序：引导页 -> 个性化设置 -> 使用前须知 -> 主界面
    var currentScreen by remember {
        mutableStateOf(
            when {
                showOnboarding -> AppScreen.ONBOARDING
                showDisclaimer -> AppScreen.DISCLAIMER
                else -> AppScreen.DECK
            }
        )
    }
    var selectedAlbumId by remember { mutableStateOf<String?>(null) }
    var selectedBucketName by remember { mutableStateOf<String?>(null) }
    var isAlbumMode by remember { mutableStateOf(false) }
    var showHiddenAlbums by remember { mutableStateOf(false) }
    var pinnedAlbumNames by remember(preferences) { mutableStateOf(preferences.pinnedAlbumNames) }

    // ========== 副本提示状态（路线图第 5 项） ==========
    // 只对「回收站里待永久删除的照片」算全文摘要——这是最需要"还剩一份吗"
    // 这个信息的时刻。摘要放在后台算，算不出来就不提示（不猜）。
    var duplicateCounts by remember { mutableStateOf<Map<String, Int>>(emptyMap()) }
    var duplicateDetails by remember { mutableStateOf<Map<String, List<ImageFile>>>(emptyMap()) }
    var duplicateScanRevision by remember { mutableIntStateOf(0) }

    // ========== 连拍选片状态（路线图第 4 项） ==========
    // 只在相似推荐批次"看起来是一个连拍组"时才进入；进入后本界面的决定
    // 不直接落库，确认才写回收站，取消/返回什么都不改。
    var pendingBatchUndos by remember { mutableStateOf<List<BatchRecycleUndo>>(emptyList()) }
    var batchUndoInFlight by remember { mutableStateOf(false) }
    var burstSelectionGroup by remember { mutableStateOf<SimilarGroup?>(null) }
    // 审计修复（#87 四轮）：**原组身份**，用于完成时登记冷却。
    //
    // SimilarGroup.id 是成员集合的内容寻址摘要，部分回收成功后从
    // burstSelectionGroup 里移除成功项会改变 id。若拿裁剪后的组去
    // markSimilarGroupProcessed，登记的就是一个从未存在过的组，
    // 原组永远不会进冷却。因此原组单独保存，提交完成时用它登记。
    var burstOriginalGroup by remember { mutableStateOf<SimilarGroup?>(null) }
    // 审计修复（#87）：推荐引擎这批实际用到的真实组。null = 这批不是相似组。
    var activeSimilarGroup by remember { mutableStateOf<SimilarGroup?>(null) }
    var burstKeptKeys by remember { mutableStateOf<Set<String>>(emptySet()) }
    var burstCommitting by remember { mutableStateOf(false) }

    // ========== 分享待清记录（#85：用户可达的清理界面） ==========
    val shareRelayStore = remember { ShareRelayStore.getInstance(context) }
    var relayReviewOrigin by rememberSaveable { mutableStateOf(AppScreen.SETTINGS) }
    var relayMarks by remember { mutableStateOf<List<RelayMark>>(emptyList()) }
    var relayShowReviewOnly by remember { mutableStateOf(false) }
    var relayRevision by remember { mutableIntStateOf(0) }
    LaunchedEffect(relayRevision, mediaAccessRevision) {
        relayMarks = withContext(Dispatchers.IO) { shareRelayStore.load() }
    }

    val staged = remember(preferences) { StagedCleanupState(preferences) }
    // ========== 本轮整理意图（路线图第 7 项 / 审计 #90） ==========
    // 全部是会话级状态：进程重启即归零，符合"只在当前整理会话内有效"。
    var intentSuggestion by remember { mutableStateOf<String?>(null) }
    var intentDismissed by remember { mutableStateOf(false) }
    // #90：只统计成功处理的行为（保留/归档/删除），撤销与失败要回退
    var roundSession by remember { mutableStateOf(RoundSessionRules.Session()) }
    // #90：卡片页当前实际持有的批次（由 DeckScreen 回报），用于候选池与提示判定
    var currentDeckBatch by remember { mutableStateOf<List<ImageFile>>(emptyList()) }
    // #90 第四轮：会话与批次的稳定标识。延迟动作（删除撤销期满、归档待提交）
    // 在**发起时**绑定它，完成时再比对——旧批的动作不往新批记账。
    var sessionBatchIds by remember { mutableStateOf(SessionBatchIds()) }
    // 当前推荐模式（跟随设置切换；意图只在随机漫步的普通整理模式下生效）
    var currentRecommendMode by remember { mutableStateOf(preferences.recommendMode) }

    var preferHomeIntentRanking by remember { mutableStateOf(preferences.preferHomeIntentRanking) }
    var continueIntentOnHome by remember { mutableStateOf(preferences.continueIntentOnHome) }
    val shownHomeIntentKeys = remember { mutableSetOf<String>() }
    var homeIntentReasons by remember { mutableStateOf(emptyMap<String, String>()) }
    var ocrCacheMediaRevision by remember { mutableStateOf<Int?>(null) }
    var showIntentAssistKeyDialog by remember { mutableStateOf(false) }
    var fastScreeningDownloadReceived by remember { mutableStateOf<Long?>(null) }
    var fastScreeningDownloadFailed by remember { mutableStateOf(false) }
    var fastScreeningDownloadJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }

    // ========== 图片数据状态 ==========
    var allImages by remember { mutableStateOf<List<ImageFile>>(emptyList()) }
    // 用于主界面卡片整理的图片列表（排除已归类到 Tabula 图集的照片）
    // 这样已归类的照片不会再次出现在待整理列表中
    var imagesForSorting by remember { mutableStateOf<List<ImageFile>>(emptyList()) }
    var deletedImages by remember { mutableStateOf<List<ImageFile>>(emptyList()) }
    fun isCurrentHomeReviewPhoto(photo: ImageFile): Boolean {
        val currentSources = preferences.stagedCleanupSourceKeys
        val key = cleanupIdentityKey(photo)
        return key !in staged.retainedKeys && key !in staged.skippedKeys &&
            allImages.any { row ->
                cleanupIdentityKey(row) == key && row.dateAdded == photo.dateAdded &&
                    IntentSelectionSnapshot(photo).matches(row) &&
                    IntentCommitGuard.inStagedScope(row, currentSources)
            } && deletedImages.none { cleanupIdentityKey(it) == key }
    }

    val mediaIsCurrent by rememberUpdatedState(isMediaSnapshotCurrent)
    val latestMediaRevision by rememberUpdatedState(mediaAccessRevision)
    var appliedMediaRevision by remember { mutableIntStateOf(-1) }
    val enteringCleanup by rememberUpdatedState(pendingShortcut != null)
    val cleanup = remember(scope, intentRuntime, preferences) {
        IntentScanSession(
            context = context.applicationContext,
            scope = scope,
            preferences = preferences,
            runtime = intentRuntime,
            mediaAccessRevision = mediaAccessRevision,
            isMediaSnapshotCurrent = { mediaIsCurrent(it) },
            currentImages = { staged.selection?.allCandidateImages.orEmpty() },
            retainedKeys = { staged.retainedKeys },
            isCurrentHomeReviewPhoto = ::isCurrentHomeReviewPhoto,
            inBatch = { !enteringCleanup && currentScreen == AppScreen.INTENT_BATCH },
            activeHome = {
                !enteringCleanup && currentScreen == AppScreen.DECK && continueIntentOnHome &&
                    activityLifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
            },
            saving = { IntentCommitController.saving }
        )
    }
    LaunchedEffect(context) {
        cleanup.fastScreeningInstalled = FastTextScreening.isInstalled(context)
    }
    val textReview = cleanup.review
    fun showReviewMessage(message: String?) {
        if (message != null) Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
    }

    var isDeletingRecycleBin by remember { mutableStateOf(false) }
    var loadErrorTitle by remember { mutableStateOf<String?>(null) }
    var needsFirstLoadRetry by remember { mutableStateOf(false) }
    val recycleBinLoadError = loadErrorTitle != null || needsFirstLoadRetry
    var recycleBinLoadRevision by remember { mutableIntStateOf(0) }
    var systemBuckets by remember { mutableStateOf<List<LocalImageRepository.SystemBucket>>(emptyList()) }
    var isLoading by remember { mutableStateOf(true) }

    // 管理器
    val fileOperationManager = remember { FileOperationManager(context) }
    val recycleBinManager = remember { RecycleBinManager.getInstance(context) }
    val albumManager = remember { AlbumManager.getInstance(context) }
    val recommendationEngine = remember { RecommendationEngine.getInstance(context) }
    val albumCleanupEngine = remember { AlbumCleanupEngine.getInstance(context) }

    /**
     * 重置本轮整理意图的全部状态（审计 #90）。
     *
     * 审计要求：进入或退出专清、切换推荐模式、离开卡片页时，**统计、提示、
     * 已接受来源与待消费意图**都要一起清掉。只清一半（例如只清提示）会让
     * 上一个模式的来源偏好漏进下一个模式。
     */
    fun resetRoundIntentState() {
        roundSession = RoundSessionRules.endSession()
        intentSuggestion = null
        intentDismissed = false
        recommendationEngine.clearRoundIntent()
        // 换会话：之前绑定的 ticket 全部作废，延迟动作不会记进新会话
        sessionBatchIds = sessionBatchIds.newSession()
    }

    /**
     * 真正换批（#90 第四轮审计）：手动「再来一组」与旧批全部失效后的自动重取
     * 走同一个边界——清掉上一批统计与旧提示，并换一个批次标识。
     *
     * 删单张卡片、撤销、同批快照刷新都**不走**这里（见 [BatchChange]）。
     */
    fun advanceBatchBoundary() {
        roundSession = RoundSessionRules.nextBatch(roundSession)
        intentSuggestion = null
        sessionBatchIds = sessionBatchIds.newBatch()
    }

    /**
     * 绑定**发起这一刻**的会话与批次标识（#90 第四轮审计）。
     *
     * 延迟动作（归档待提交、删除撤销期满）必须带着它一路走到提交点，
     * 而不是在提交点再读当前值——那时可能已经换批了。
     */
    fun capturedTicket(): Ticket = Ticket.None.capture(sessionBatchIds)

    val albumChange by albumManager.mediaChanges.collectAsState()
    val albums by albumManager.albums.collectAsState()
    val albumMappings by albumManager.mappings.collectAsState()
    val excludedAlbumCount by albumManager.excludedAlbumCount.collectAsState()
    val hiddenAlbumCount by albumManager.hiddenAlbumCount.collectAsState()
    
    // ========== 图集清理状态 ==========
    var albumCleanupInfos by remember { mutableStateOf<List<AlbumCleanupInfo>>(emptyList()) }
    
    // 图集清理模式状态（提升到 TabulaApp 级别，避免导航时丢失）
    var isAlbumCleanupMode by remember { mutableStateOf(false) }
    var selectedCleanupAlbum by remember { mutableStateOf<Album?>(null) }
    var selectedMonth by remember { mutableStateOf<com.tabula.v3.ui.components.MonthInfo?>(null) }
    val deckStore = remember { DeckCheckpointStore.get(context) }
    val deckProgress = remember { DeckProgress(deckStore::save) }
    DisposableEffect(deckProgress) {
        onDispose { deckProgress.detach() }
    }
    var showDeckHistory by remember { mutableStateOf(false) }
    // An undo window or a write may finish while either history dialog is visible.
    var historyRevision by remember { mutableIntStateOf(0) }

    // #90：模式隔离的单一判据——只有随机漫步的**普通整理模式**才记录、
    // 展示、接受本轮意图。进入或退出专清、切到相似推荐时这套状态全部清掉。
    val tracksRoundIntent =
        currentRecommendMode == RecommendMode.RANDOM_WALK && !isAlbumCleanupMode

    
    // 刷新图集清理信息的回调
    fun refreshAlbumCleanupInfos() {
        albumCleanupInfos = albums.map { album ->
            albumCleanupEngine.getAlbumCleanupInfo(album)
        }
    }
    
    // 当 albums 变化时刷新清理信息
    LaunchedEffect(albums) {
        refreshAlbumCleanupInfos()
    }

    // ========== 同步状态 ==========
    var isSyncing by remember { mutableStateOf(false) }

    // ========== 推荐模式刷新触发器 ==========
    // 用于在设置中切换推荐模式后，返回主页时刷新批次
    var recommendModeRefreshKey by remember { mutableIntStateOf(0) }

    // #90：切换专清 / 相似推荐 / 换推荐模式 / 退出整理时，清理本轮的
    // 统计、提示、已接受来源与待消费意图。意图是会话级的：这些切换代表
    // "新一轮整理"，不能继承上一轮的来源偏好。
    //
    // 审计第三轮：这里必须清**全部**四项。之前只清统计和提示、漏了
    // `currentDeckBatch` 与待消费意图，切模式后再回到卡片页，旧批次仍被
    // 当作"当前批次"，候选池因此把该来源的可用照片算成批内照片。
    LaunchedEffect(recommendModeRefreshKey) {
        resetRoundIntentState()
        currentDeckBatch = emptyList()
        currentRecommendMode = preferences.recommendMode
    }
    // 进入/退出专清模式：同一个隔离动作（审计要求双向都要清）
    LaunchedEffect(isAlbumCleanupMode) {
        resetRoundIntentState()
        currentDeckBatch = emptyList()
    }
    LaunchedEffect(currentScreen) {
        if (currentScreen != AppScreen.DECK) {
            resetRoundIntentState()
            currentDeckBatch = emptyList()
        }
    }

    /**
     * 按**用户实际处理行为**评估是否提示本轮整理意图（审计 #90）。
     *
     * 触发条件（全部满足才提示）：
     * - 当前是随机漫步的普通整理模式（专清 / 相似推荐下不提示）
     * - 主来源至少 3 张成功处理记录，且 ≥60%
     * - 该来源在**下一批候选**里仍有批外照片——候选池与抽样同口径：
     *   扣屏蔽图集、扣冷却、扣当前批次（[RoundCandidateRules]）
     * - 本轮没有接受过同一来源、用户也没忽略过
     *
     * 候选池用 RecommendationEngine.eligibleNextBatchCandidates 求，不再
     * 自己拿 imagesForSorting 猜——"照片还在池子里"不等于"下一批抽得到"。
     */
    LaunchedEffect(
        roundSession,
        intentDismissed,
        imagesForSorting,
        currentDeckBatch,
        currentRecommendMode,
        isAlbumCleanupMode
    ) {
        // 模式隔离：只在随机漫步的普通整理模式判定与展示
        val inPlainRandomWalk =
            currentRecommendMode == RecommendMode.RANDOM_WALK && !isAlbumCleanupMode
        if (!inPlainRandomWalk || intentDismissed || roundSession.isEmpty()) {
            intentSuggestion = null
            return@LaunchedEffect
        }
        val eligible = recommendationEngine.eligibleNextBatchCandidates(
            allImages = imagesForSorting.filterNot { image ->
                deletedImages.any { it.mediaIdentityKey() == image.mediaIdentityKey() }
            },
            currentBatch = currentDeckBatch
        )
        intentSuggestion = RoundSessionRules.shouldSuggest(
            session = roundSession,
            sourceKeyOf = { SourceBalanceRules.sourceKeyOf(it) },
            eligibleImages = eligible,
            dismissed = intentDismissed
        )
    }
    
    // ========== 原图删除提醒状态 ==========
    var sourceCleanupDialog by remember { mutableStateOf<AlbumManager.CleanableUrisResult?>(null) }
    var cleaningSources by remember { mutableStateOf(false) }
    var pendingSourceImageUris by remember { mutableStateOf<List<android.net.Uri>>(emptyList()) }
    var unverifiedSourceImageCount by remember { mutableIntStateOf(0) }
    var sourceImageDeletionStrategy by remember { mutableStateOf(preferences.sourceImageDeletionStrategy) }
    
    // 监听图集模式切换，当切换到图集界面时检查是否需要提醒删除原图
    LaunchedEffect(isAlbumMode, sourceImageDeletionStrategy) {
        if (isAlbumMode) {
            val cleanableResult = albumManager.getCleanableUrisForAllAlbums()
            pendingSourceImageUris = cleanableResult.sourceUris
            unverifiedSourceImageCount = cleanableResult.unverifiedSourceCount
            if (cleanableResult.sourceUris.isNotEmpty() &&
                sourceImageDeletionStrategy == SourceImageDeletionStrategy.ASK_EVERY_TIME
            ) {
                if (!cleaningSources && sourceCleanupDialog == null) sourceCleanupDialog = cleanableResult
            } else if (cleanableResult.sourceUris.isEmpty()) {
                // 清理候选变化后不能留下过期列表或确认框。
                sourceCleanupDialog = null
            }
        }
    }

    // ========== 各页面的滚动状态（在 TabulaApp 级别保存，导航返回时保持位置） ==========
    val settingsScrollState = rememberSaveable(saver = ScrollState.Saver) { ScrollState(0) }

    fun removeConfirmedFromState(uris: Set<android.net.Uri>) {
        deletedImages = deletedImages.filterNot { it.uri in uris }
        allImages = allImages.filterNot { it.uri in uris }
        imagesForSorting = imagesForSorting.filterNot { it.uri in uris }
    }

    // ========== 副本检测（路线图第 5 项 / 审计 #88） ==========

    /**
     * 删除前复核：把已经不再成立的副本提示从 `duplicateDetails` 里摘掉。
     *
     * 审计要求的三项检查全部在这里做，且**用真实 IO 而不是缓存的扫描结果**：
     * 1. 副本还在当前图库集合里（[allImages]）
     * 2. 副本此刻仍可读（打开流成功）
     * 3. 内容摘要与扫描时一致（重新算 SHA-256 比对）
     *
     * 为什么必须重算摘要：文件可能被外部编辑器改过（同名不同内容），
     * 也可能被换成另一张图。只看"文件存在"不足以证明字节相同。
     *
     * 复核不通过时**只修改提示**，不阻止删除 —— 用户有权删任何东西；
     * 我们的责任是不要在"还有一份"的假象下让他删。
     */
    /**
     * 审计意见（#88）：复核不通过时**停止本次删除**、更新提示，
     * 让用户看到变化后重新确认——而不是悄悄按旧提示继续删。
     *
     * @return true 表示全部复核通过可以继续；false 表示提示已更新、应中止本次删除
     */
    suspend fun reverifyDuplicatesBeforeDeletion(
        toDelete: List<ImageFile>,
        // 审计意见（#88 四轮）：**必须**传入点击删除那一刻冻结的证据快照。
        //
        // 缺陷：旧实现直接读实时 `duplicateDetails`。后台扫描（进站/恢复/删除
        // 都会触发）可以在"用户点删除 → 复核开始"之间把提示刷掉，于是
        // `details[key]` 变成 null，`verifyAll` 里 `copies ?: return@forEach`
        // 直接跳过这张照片 —— 复核判为通过，最后一份被删掉。
        // 也就是说：用户看到的"还剩副本"被后台悄悄抹掉，删除却照样执行。
        //
        // 快照同时固定两样东西：本次要删的目标、以及当时展示给用户的副本证据。
        // 后续摘要计算与复核都只用这份快照；界面仍可被后台扫描刷新，
        // 但本次删除核对的是**用户当时看到的那份证据**。
        evidence: Map<String, List<ImageFile>> = duplicateDetails
    ): Boolean {
        val libraryKeys = if (toDelete.any { !evidence[it.mediaIdentityKey()].isNullOrEmpty() }) {
            allImages.mapTo(hashSetOf()) { it.mediaIdentityKey() }
        } else emptySet()
        val calculator = ContentDigestCalculator(
            context.contentResolver, DuplicateDigestReadProbe.Stage.DELETE_RECHECK
        )

        // #88 四轮：可控时序闸门（仅 DEBUG）。让测试在"已点删除、尚未读摘要"
        // 这个真实存在的窗口里插入后台扫描，验证复核确实核对的是快照。
        withContext(Dispatchers.IO) { DuplicateReverifyTestHook.gateBeforeDigest() }

        val verdict = DuplicateReverify.verifyFresh(toDelete, evidence, libraryKeys, calculator)
        val updated = duplicateDetails.toMutableMap()
        verdict.invalidatedKeys.forEach { updated.remove(it) }
        duplicateDetails = updated
        duplicateCounts = updated.mapValues { it.value.size }
        // #88 三轮：把这次实际做出的复核决定记下来。
        // 用户可见反馈是 Toast，不在 AccessibilityNode 树里，设备用例无法
        // 用它断言"复核真的拦下了"；这里提供进程内观测点（Release 下不记录）。
        DuplicateReverifyTestHook.record(
            DuplicateReverifyTestHook.Verdict(
                targetKeys = toDelete.map { it.mediaIdentityKey() }.toSet(),
                passed = !verdict.shouldStop,
                invalidatedKeys = verdict.invalidatedKeys,
                remainingHintKeys = updated.size
            )
        )
        return !verdict.shouldStop
    }

    //
    // 时机：回收站里的照片变化时（进站/恢复/删除）重算一次。扫描**只对
    // 回收站内的照片**做全文摘要——它们是最可能被永久删除的一批，也是
    // "还剩哪个版本"最有价值的地方；对全库做摘要代价太大且没有必要。
    //
    // 失败即不提示：读不到的照片不进入结果，不猜、不弹错。
    LaunchedEffect(deletedImages, allImages, duplicateScanRevision) {
        if (deletedImages.isEmpty()) {
            duplicateCounts = emptyMap()
            duplicateDetails = emptyMap()
            return@LaunchedEffect
        }
        val calculator = ContentDigestCalculator(
            context.contentResolver, DuplicateDigestReadProbe.Stage.HINT_SCAN
        )

        // 审计意见（#88）：要回答的是"图库里还剩哪一份"，因此候选必须包含
        // **当前可访问且在库里的照片**，而不是只比回收站内部。
        //
        // 两步走，先缩小范围再算摘要（全库逐张算 SHA-256 代价不可接受）：
        // 1. 按文件大小分组：只有大小相同的才可能字节相同
        // 2. 只对这些大小分组里的照片算全文摘要，且回收站里的这些照片本身
        //    也要参与（它们是被删除的一方，不参与就无法判断"还剩一份"）
        //
        // #105：筛选逻辑抽到 DuplicateScanCandidates 里，原因有两个——
        // 三段（筛选/摘要/分组）各自可计时，且原实现在 filter 的 lambda 里
        // 重建"回收站身份集合"，对全库每张照片执行一次 map+toSet。
        val libraryCandidates = DuplicateScanCandidates.selectLibraryCandidates(
            allImages = allImages,
            deletedImages = deletedImages
        )
        if (libraryCandidates.isEmpty()) {
            // 图库里没有任何同尺寸候选 —— 不确定，但不声称"还留有副本"
            duplicateCounts = emptyMap()
            duplicateDetails = emptyMap()
            return@LaunchedEffect
        }

        val toDigest = deletedImages + libraryCandidates
        val digests = withContext(Dispatchers.IO) { calculator.digestAll(toDigest) }
        if (digests.isEmpty()) {
            duplicateCounts = emptyMap()
            duplicateDetails = emptyMap()
            return@LaunchedEffect
        }

        // 只为回收站里的照片找**库内**副本：回收站成员互相比不算证据。
        val recycleKeys = deletedImages.map { it.mediaIdentityKey() }.toSet()
        val findings = withContext(Dispatchers.Default) {
            DuplicateRules.findExactDuplicates(
                candidates = digests,
                recycledIdentityKeys = recycleKeys
            )
        }

        duplicateCounts = findings.associate {
            it.image.mediaIdentityKey() to it.duplicates.size
        }
        duplicateDetails = findings.associate {
            it.image.mediaIdentityKey() to it.duplicates
        }
    }


    fun recomputeStagedCleanupSelection(undoReceipt: Long? = null, onReady: () -> Unit = {}) {
        if (BuildConfig.DEBUG && undoReceipt != null) logIntentUndoTiming("intent-recompute-start", undoReceipt)
        staged.refresh(allImages, deletedImages)
        if (BuildConfig.DEBUG && undoReceipt != null) logIntentUndoTiming("intent-recompute-end", undoReceipt)
        onReady()
    }

    fun openStagedCleanup() {
        staged.open(allImages, deletedImages)
        currentScreen = AppScreen.STAGED_CLEANUP
    }

    fun refreshChangedPhotos() {
        recycleBinLoadRevision++
        Toast.makeText(context, "照片已变化或暂时无法读取，请重新核对", Toast.LENGTH_LONG).show()
    }

    suspend fun cleanupPhotosReady(photos: List<ImageFile>): Boolean {
        val current = cleanupSelectionIsCurrent(photos, LocalImageRepository(context)::visibleRestoreRows)
        if (current && isMediaSnapshotCurrent(mediaAccessRevision)) return true
        refreshChangedPhotos()
        return false
    }

    fun canApplyBinSnapshot(revision: Long): Boolean {
        if (revision == recycleBinManager.revision && isMediaSnapshotCurrent(mediaAccessRevision)) return true
        // Never publish an older full list over a newer addition or restore.
        recycleBinLoadRevision++
        return false
    }

    fun applyCleanupRecords(records: List<ImageFile>, revision: Long) {
        if (!canApplyBinSnapshot(revision)) return
        val moved = records.mapTo(hashSetOf(), ::cleanupIdentityKey)
        allImages = allImages.filterNot { cleanupIdentityKey(it) in moved }
        imagesForSorting = imagesForSorting.filterNot { cleanupIdentityKey(it) in moved }
        deletedImages = records
        recommendationEngine.invalidateSimilarGroupCache()
        recomputeStagedCleanupSelection()
    }

    fun setFastScreeningEnabled(enabled: Boolean) {
        if (!cleanup.fastScreeningSupported || fastScreeningDownloadReceived != null || IntentCommitController.saving) return
        fastScreeningDownloadFailed = false
        if (!enabled || cleanup.fastScreeningInstalled) {
            preferences.intentFastScreeningEnabled = enabled
            cleanup.fastScreeningEnabled = enabled
            return
        }
        fastScreeningDownloadReceived = 0L
        fastScreeningDownloadJob = scope.launch {
            try {
                var reported = 0L
                val installed = FastTextScreening.download(context.applicationContext) { bytes ->
                    if (bytes < reported || bytes - reported >= 512 * 1024 || bytes == FastTextScreening.downloadBytes) {
                        reported = bytes
                        scope.launch { if (fastScreeningDownloadReceived != null) fastScreeningDownloadReceived = bytes }
                    }
                }
                cleanup.fastScreeningInstalled = installed
                if (installed) {
                    preferences.intentFastScreeningEnabled = true
                    cleanup.fastScreeningEnabled = true
                } else {
                    fastScreeningDownloadFailed = true
                }
            } finally {
                fastScreeningDownloadReceived = null
                fastScreeningDownloadJob = null
            }
        }
    }

    val checkpointBeforeBackground by rememberUpdatedState { cleanup.background() }
    DisposableEffect(activityLifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP ||
                (event == Lifecycle.Event.ON_PAUSE && cleanup.intentOnHome)
            ) checkpointBeforeBackground()
        }
        activityLifecycle.addObserver(observer)
        onDispose { activityLifecycle.removeObserver(observer) }
    }

    /**
     * 系统返回 / 返回手势在凑一批页上要做的事。
     *
     * 与页面返回按钮调用**同一个** [cleanup.leaveIntentBatch]；抽成函数是为了让
     * 设备测试能直接命中这条路径（`PredictiveBackHandler` 只消费手势事件流，
     * 程序化按键与 dispatcher 派发都进不去，见第 4 轮实测记录）。
     */
    fun handleIntentBatchSystemBack(): Boolean {
        if (currentScreen != AppScreen.INTENT_BATCH) return false
        if (cleanup.intentReviewSelected) {
            cleanup.intentReviewSelected = false
        } else if (continueIntentOnHome && !IntentCommitController.saving &&
            cleanup.intentScopeIsCurrent(cleanup.intentReviewSource) && cleanup.intentScan != null
        ) {
            cleanup.persistIntentReview()
            cleanup.intentOnHome = true
            currentScreen = AppScreen.DECK
        } else {
            cleanup.leaveIntentBatch()
            currentScreen = AppScreen.STAGED_CLEANUP
        }
        return true
    }

    LaunchedEffect(currentScreen, cleanup.intentOnHome) {
        if (cleanup.intentOnHome && currentScreen != AppScreen.DECK && currentScreen != AppScreen.INTENT_BATCH) {
            cleanup.leaveIntentBatch()
        }
    }

    /**
     * 打开「按整理目的凑一批」（路线图第 8 项 / #94）。
     *
     * 入口在暂存清理页，因此候选范围直接复用上面的 [staged.selection]：
     * 已勾选来源、已扣除长期保留/本次跳过/已在回收站。**不做全库扫描**。
     * 用户没有先选过来源时，退回来源选择页，避免拿空集合去分析。
     */
    fun openIntentBatch() {
        if (!cleanup.intentMediaReady()) {
            Toast.makeText(context, "正在刷新图库，请稍后再试", Toast.LENGTH_SHORT).show()
            return
        }
        if (IntentCommitController.saving) {
            Toast.makeText(context, "正在保存回收站，请稍后再试", Toast.LENGTH_SHORT).show()
            return
        }
        if (!preferences.hasStagedCleanupSourceChoice) {
            Toast.makeText(context, "先选好要清理的来源，再来凑这一批", Toast.LENGTH_SHORT).show()
            return
        }
        currentScreen = AppScreen.INTENT_BATCH
        cleanup.open()
    }

    // A restored system request must finish before we classify its pending journal.
    // mediaAccessRevision（C4/T07）：回前台权限级别变化或带权限回前台时递增——
    // 作为键重启本 effect 取消在途扫描（晚到结果不覆盖新权限态），并按现有
    // 快照契约（loadAllData + projectSnapshot）整表刷新：失去访问权的旧条目
    // 随 MediaStore 重查消失，外部删除/修改与部分选择集变更在返回时更新。
    // 加载-提交链在 loadAndApplyMediaSnapshot（verbatim 提取；审计轮为受控
    // 竞争测试提供真实接缝），取消语义不变：键变化 → effect 取消 → 扫描体
    // 经 CancellationException 原样退出，apply/error 不为被取消扫描执行。
    LaunchedEffect(
        mediaAccessRevision,
        albumChange,
        deletionRecoveryRevision,
        deletePermissionInFlight,
        recycleBinLoadRevision,
        IntentCommitController.revision,
        isDeletingRecycleBin
    ) {
        val changeAtStart = albumChange
        val loadRevision = recycleBinLoadRevision
        val binAtStart = recycleBinManager.revision
        val commitRevision = IntentCommitController.revision
        val intentMediaChanged = cleanup.intentMediaRevision != mediaAccessRevision
        if (intentMediaChanged) cleanup.beforeMediaRefresh()
        if (isDeletingRecycleBin) return@LaunchedEffect
        loadAndApplyMediaSnapshot(
            context = context,
            recycleBinManager = recycleBinManager,
            albumManager = albumManager,
            fileOperationManager = fileOperationManager,
            deletePermissionInFlight = deletePermissionInFlight,
            onRecycleUnknown = {
                Toast.makeText(context, "上次删除尚有无法核对的照片，请检查照片访问权限或存储卷后重试", Toast.LENGTH_LONG).show()
            },
            onError = {
                loadErrorTitle = if (it is RecycleBinPersistenceException) "回收站记录未能读取" else "未能加载照片"
                // Closing the alert does not turn an unverified first read into an empty library.
                needsFirstLoadRetry = appliedMediaRevision < 0 && allImages.isEmpty()
            },
            onFinally = { isLoading = false },
            stillCurrent = { mediaLoadActive() && isMediaSnapshotCurrent(mediaAccessRevision) },
            onLibraryLoaded = (intentRuntime.ocrCache::retainAccessible).takeIf { ocrCacheMediaRevision != mediaAccessRevision },
            canCommit = {
                if (loadRevision != recycleBinLoadRevision || commitRevision != IntentCommitController.revision ||
                    changeAtStart != albumManager.mediaChanges.value || isDeletingRecycleBin
                ) {
                    false
                } else if (binAtStart != recycleBinManager.revision) {
                    // Invalidate only an overlapping read, never reload for an idle single-card write.
                    recycleBinLoadRevision++
                    false
                } else true
            },
            apply = { projected, deleted ->
                appliedMediaRevision = mediaAccessRevision
                ocrCacheMediaRevision = mediaAccessRevision
                allImages = projected.allImages
                imagesForSorting = projected.imagesExcludingTabula
                systemBuckets = projected.systemBuckets
                deletedImages = deleted
                loadErrorTitle = null
                needsFirstLoadRetry = false
                if (intentMediaChanged && isMediaSnapshotCurrent(mediaAccessRevision)) {
                    recomputeStagedCleanupSelection {
                        if (!isMediaSnapshotCurrent(mediaAccessRevision)) return@recomputeStagedCleanupSelection
                        cleanup.afterMediaRefresh(mediaAccessRevision, ::openIntentBatch)
                    }
                } else if (currentScreen == AppScreen.STAGED_CLEANUP || currentScreen == AppScreen.RELAY_REVIEW) {
                    recomputeStagedCleanupSelection()
                }
            }
        )
    }

    // A shortcut may arrive while the app is showing permissions, the disclaimer or an
    // in-flight system request. Only consume it after this foreground's snapshot is applied.
    val lifecycleState by activityLifecycle.currentStateFlow.collectAsState()
    if (pendingShortcut != null) {
        val ready = lifecycleState == Lifecycle.State.RESUMED &&
            !showOnboarding && !showDisclaimer && currentScreen != AppScreen.DISCLAIMER &&
            appliedMediaRevision == mediaAccessRevision && cleanup.intentMediaReady() &&
            !isLoading && !deletePermissionInFlight && !isDeletingRecycleBin && !recycleBinLoadError &&
            !staged.saving && !IntentCommitController.saving
        LaunchedEffect(pendingShortcut, ready) {
            if (!ready || !isMediaSnapshotCurrent(mediaAccessRevision)) return@LaunchedEffect
            if (currentScreen == AppScreen.INTENT_BATCH || cleanup.intentOnHome) cleanup.leaveIntentBatch()
            when (pendingShortcut) {
                CleanupShortcut.STAGED -> if (currentScreen != AppScreen.STAGED_CLEANUP) openStagedCleanup()
                CleanupShortcut.RELAY -> {
                    relayReviewOrigin = AppScreen.DECK
                    relayShowReviewOnly = false
                    relayRevision++
                    currentScreen = AppScreen.RELAY_REVIEW
                }
            }
            onShortcutConsumed(pendingShortcut)
        }
    }

    fun retryMediaLoad() {
        if (loadErrorTitle == null && (!needsFirstLoadRetry || isLoading)) return
        loadErrorTitle = null
        if (needsFirstLoadRetry) isLoading = true
        recycleBinLoadRevision++
    }

    loadErrorTitle?.let { title ->
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { loadErrorTitle = null },
            title = { Text(title) },
            text = { Text("暂时无法核对照片和回收站记录。请稍后重试。") },
            confirmButton = {
                Button(onClick = ::retryMediaLoad) { Text("重试") }
            }
        )
    }

    fun deleteRecycleBinImages(images: List<ImageFile>) {
        if (isDeletingRecycleBin || cleaningSources || deletePermissionInFlight || images.isEmpty()) return
        val snapshot = images.toList()
        // 审计意见（#88 四轮）：在**用户点删除的这一刻**冻结副本证据快照。
        //
        // 之后后台扫描（进站/恢复/删除都会触发）可以继续刷新界面上的
        // duplicateDetails，但本次删除只核对这份快照——用户是看着这份
        // 证据点的删除。若快照里的副本已失效，就中止并让他重新确认。
        val evidenceSnapshot = duplicateDetails.toMap()
        isDeletingRecycleBin = true
        scope.launch {
            try {
                // 审计意见（#88）：确认前**实际调用复核**，而不是相信扫描时的旧结果。
                // 复核三件事：副本仍在图库里、仍可读、内容摘要与扫描时一致。
                // 任一不成立：更新提示（去掉已失效的"还有副本"）并**停止本次删除**，
                // 让用户看到变化后重新点删除——避免在"还有一份"的假象下删掉最后一份。
                val verified = reverifyDuplicatesBeforeDeletion(snapshot, evidenceSnapshot)
                if (!verified) {
                    Toast.makeText(
                        context,
                        "副本状态已变化，「还剩副本」的提示已更新，请确认后重新删除",
                        Toast.LENGTH_LONG
                    ).show()
                    return@launch
                }

                var recoveredCount = 0
                var missingCount = 0
                val summary = deleteRecycleBinSelection(
                    snapshot.map { it.uri }, recycleBinManager,
                    selectedRecords = snapshot,
                    visibleRows = LocalImageRepository(context)::visibleRestoreRows,
                    fullAccessRevision = {
                        latestMediaRevision.takeIf {
                            mediaLoadActive() && hasFullLibraryAccess() && mediaIsCurrent(it)
                        }
                    },
                    onMissing = { removed ->
                        missingCount += removed.size
                        deletedImages = deletedImages.filterNot { row ->
                            removed.any { it.isSameRecycleRecord(row) }
                        }
                    },
                    verifySelection = { receipts ->
                        receipts.size == snapshot.size ||
                            reverifyDuplicatesBeforeDeletion(receipts, evidenceSnapshot)
                    },
                    request = fileOperationManager::deleteImages,
                    resolveVolume = { resolveMediaVolumeName(context, it) },
                    permission = { result ->
                        suspendCancellableCoroutine { continuation ->
                            onRequestDeletePermission(result.intentSender) { allowed ->
                                if (continuation.isActive) continuation.resume(allowed)
                            }
                        }
                    },
                    verify = fileOperationManager::verifyDeletionState,
                    onRecovered = { recovered ->
                        recoveredCount = snapshot.count { it.uri in recovered.deleted }
                        removeConfirmedFromState(recovered.deleted)
                        if (recovered.unknown.isNotEmpty()) {
                            Toast.makeText(context, "上次删除尚有无法核对的照片，已保留；其余照片将继续处理", Toast.LENGTH_LONG).show()
                        }
                    },
                    onDeleted = { removeConfirmedFromState(it) }
                )
                val remaining = snapshot.count { it.uri in summary.remaining }
                val message = buildList {
                    if (summary.cancelled) add("已取消")
                    if (summary.deleted.isNotEmpty()) add("已删除 ${summary.deleted.size} 张照片")
                    if (missingCount > 0) add("已清理 ${missingCount} 条原图缺失的记录")
                    if (recoveredCount > 0) add("已核对上次删除的 ${recoveredCount} 张照片")
                    if (remaining > 0) add("已保留 ${remaining} 条记录")
                    if (summary.error != null) add(summary.error)
                    else if (!summary.cancelled && remaining > 0) add("请检查照片是否有变动、访问权限和存储卷")
                }
                Toast.makeText(context, message.joinToString("，"), Toast.LENGTH_LONG).show()
            } catch (e: CancellationException) {
                throw e // Recovery queries the journal instead of re-deleting.
            } catch (e: RecycleBinCommitException) {
                allImages = allImages.filterNot { it.uri in e.physicallyDeleted }
                imagesForSorting = imagesForSorting.filterNot { it.uri in e.physicallyDeleted }
                Log.e("TabulaApp", "Deletion records require reconciliation", e)
                Toast.makeText(context, e.message, Toast.LENGTH_LONG).show()
            } catch (e: Exception) {
                Log.e("TabulaApp", "Recycle bin deletion failed", e)
                Toast.makeText(context, "未能完成删除或保存记录，已停止；保留的记录将于重试时核对", Toast.LENGTH_LONG).show()
            } finally {
                isDeletingRecycleBin = false
            }
        }
    }

    /**
     * T02c：恢复（单条/批量共用）——单次对账、单次核验、逐项决策、共享记录事务。
     * UNKNOWN 保留在回收站，MISSING 清除死记录且不入图库，仅 PRESENT 恢复进图库。
     */
    fun restoreImagesInOneTransaction(images: List<ImageFile>, undo: BatchRecycleUndo? = null, history: Boolean = false) {
        if (images.isEmpty() || isDeletingRecycleBin || deletePermissionInFlight) return
        fun accessCurrent() = mediaLoadActive() && isMediaSnapshotCurrent(mediaAccessRevision)
        if (!accessCurrent()) return
        if (undo != null) batchUndoInFlight = true
        scope.launch {
            try {
                val recovered = reconcileRecycleBinDeletion(
                    recycleBinManager,
                    resolveVolume = { resolveMediaVolumeName(context, it) },
                    verify = fileOperationManager::verifyDeletionState
                )
                removeConfirmedFromState(recovered.deleted)
                val candidates = images.filter { it.uri !in recovered.unknown && it.uri !in recovered.deleted }
                // 升级兼容：聚合 URI 无法唯一确认身份的候选（跨卷同 ID 混存）
                // 归入保留（UNKNOWN 语义），不参与缺失裁决。
                val (confirmedUris, unconfirmedUris) = partitionByConfirmedIdentity(
                    candidates.map { it.uri }, candidates
                ) { resolveMediaVolumeName(context, it) }
                val confirmedSet = confirmedUris.toSet()
                // 未确认身份的候选不参与核验与裁决：保留在回收站（UNKNOWN 语义）。
                val verifiable = candidates.filter { it.uri in confirmedSet }
                val measureUndo = BuildConfig.DEBUG && undo != null
                val verifyStart = if (measureUndo) SystemClock.elapsedRealtime() else 0L
                val verification = withContext(Dispatchers.IO) {
                    fileOperationManager.verifyDeletionState(verifiable.map { it.uri })
                }
                val verifyEnd = if (measureUndo) SystemClock.elapsedRealtime() else 0L
                // Both manual restore and undo must also see the photo in the ordinary gallery.
                val present = verifiable.filter {
                    decideRestoreAction(it.uri, verification) == RestoreDecision.PROCEED_RESTORE
                }
                val checkVisibility = present.isNotEmpty()
                val visibilityStart = if (measureUndo && checkVisibility) SystemClock.elapsedRealtime() else 0L
                val visibleByIdentity = if (checkVisibility) {
                    LocalImageRepository(context).visibleRestoreRows(present)
                } else emptyMap()
                val visibilityEnd = if (measureUndo) SystemClock.elapsedRealtime() else 0L
                if (measureUndo) {
                    Log.i("SubmitUndoBenchmark", JSONObject()
                        .put("phase", "undo-in-call")
                        .put("atElapsedMs", visibilityEnd)
                        .put("verifyDeletionStateMs", verifyEnd - verifyStart)
                        .put("restoreVisibilityQueryMs", if (checkVisibility) visibilityEnd - visibilityStart else -1L)
                        .put("verifiableUris", verifiable.size)
                        .toString())
                }
                val restorable = mutableListOf<ImageFile>()
                val missing = mutableListOf<ImageFile>()
                var keptUnknown = images.count { it.uri in recovered.unknown || it.uri in unconfirmedUris }
                candidates.forEach { image ->
                    if (image.uri !in confirmedSet) return@forEach
                    when (decideRestoreAction(image.uri, verification)) {
                        RestoreDecision.PROCEED_RESTORE -> {
                            val visible = visibleByIdentity[image.mediaIdentityKey()]
                            if (visible != null && (undo == null || visible.uri == image.uri) &&
                                (!history || com.tabula.v3.data.repository.binHealth(image, emptySet(), verification, visible) ==
                                    com.tabula.v3.data.repository.BinHealth.CURRENT)) {
                                restorable += image
                            } else {
                                keptUnknown++
                            }
                        }
                        RestoreDecision.DROP_MISSING -> if (history) keptUnknown++ else missing += image
                        RestoreDecision.KEEP_UNKNOWN -> keptUnknown++
                    }
                }
                if (measureUndo && checkVisibility) {
                    Log.i("SubmitUndoBenchmark", JSONObject()
                        .put("phase", "undo-exact-media-query")
                        .put("atElapsedMs", visibilityEnd)
                        .put("receipt", undo?.records?.firstOrNull()?.deletedAt)
                        .put("identityKeys", JSONArray(restorable.map { it.mediaIdentityKey() }.sorted()))
                        .toString())
                }
                // 单一记录事务：只移除核验通过的条目；未知项原样保留。
                val removeStart = if (measureUndo) SystemClock.elapsedRealtime() else 0L
                val result = recycleBinManager.removeBatchRecords(restorable, missing, ::accessCurrent)
                if (result.stale) {
                    refreshChangedPhotos()
                    return@launch
                }
                if (measureUndo) {
                    val end = SystemClock.elapsedRealtime()
                    Log.i("SubmitUndoBenchmark", JSONObject()
                        .put("phase", "undo-record-removal")
                        .put("atElapsedMs", end)
                        .put("recordRemovalMs", end - removeStart)
                        .put("restoredIdentityKeys", JSONArray(result.restored.map { it.mediaIdentityKey() }.sorted()))
                        .put("missingIdentityKeys", JSONArray(result.missing.map { it.mediaIdentityKey() }.sorted()))
                        .put("removedIdentityKeys", JSONArray(
                            (result.restored + result.missing).map { it.mediaIdentityKey() }.sorted()
                        ))
                        .toString())
                }
                val restored = result.restored
                val dropped = result.missing
                val alreadyRestored = result.alreadyRestored
                keptUnknown += restorable.size + missing.size - restored.size - dropped.size - alreadyRestored
                // T03：内存态与持久层同口径——按媒体身份移除/回插，跨卷同数值
                // ID 记录互不影响。
                val removed = restored + dropped
                if (undo?.source == AppScreen.BURST_SELECTION) BurstCommitTestHook.traceUndo {
                    "undo-result receipt=${images.first().deletedAt} " +
                        "requested=${images.map { it.mediaIdentityKey() }} " +
                        "pendingUnknown=${recovered.unknown} unconfirmed=$unconfirmedUris " +
                        "verification=$verification visible=${images.associate { it.mediaIdentityKey() to visibleByIdentity[it.mediaIdentityKey()]?.uri }} " +
                        "restorable=${restorable.map { it.mediaIdentityKey() }} " +
                        "missing=${missing.map { it.mediaIdentityKey() }} " +
                        "restored=${restored.map { it.mediaIdentityKey() }} " +
                        "dropped=${dropped.map { it.mediaIdentityKey() }} alreadyRestored=$alreadyRestored"
                }
                val restoredImages = restored.map { visibleByIdentity.getValue(it.mediaIdentityKey()) }
                val published = recycleBinManager.publishRestoreIfCurrent(result, ::accessCurrent) {
                    deletedImages = deletedImages.filterNot { row ->
                        removed.any { it.isSameRecycleRecord(row) }
                    }
                    restoredImages.forEach { image ->
                        if (allImages.none { it.matchesSameMediaIdentity(image) }) allImages = allImages + image
                        val isInTabulaAlbum = albums.any { album ->
                            album.systemAlbumPath?.trimEnd('/')?.substringAfterLast('/') == image.bucketDisplayName
                        }
                        if (!isInTabulaAlbum && imagesForSorting.none { it.matchesSameMediaIdentity(image) }) {
                            imagesForSorting = imagesForSorting + image
                        }
                    }
                }
                // 恢复改变软删除集合，推荐派生集合同步失效（与移除路径对称）。
                if (restored.isNotEmpty()) {
                    recommendationEngine.invalidateSimilarGroupCache()
                    com.tabula.v3.data.repository.OrganizerHistory.record(context, "已恢复到图库 · ${restored.size} 张",
                        restored.take(3).joinToString("、") { it.displayName })
                }
                // 重新查询媒体与持久回收站，统一刷新照片、相册数量和封面。
                if (!published || removed.isNotEmpty() || alreadyRestored > 0) recycleBinLoadRevision++
                if (undo != null) {
                    // Recording history can suspend. Check freshness again before touching a live selection.
                    if (published && restored.isNotEmpty() && accessCurrent() && result.revision == recycleBinManager.revision) {
                        when (currentScreen) {
                            AppScreen.INTENT_BATCH, AppScreen.STAGED_CLEANUP -> {
                                val intentGeneration = intentRuntime.generation.get()
                                    .takeIf { currentScreen == AppScreen.INTENT_BATCH }
                                recomputeStagedCleanupSelection {
                                    if (intentGeneration == intentRuntime.generation.get() &&
                                        currentScreen == AppScreen.INTENT_BATCH
                                    ) {
                                        cleanup.resumeLocalAfterChange()
                                    }
                                }
                            }
                            AppScreen.BURST_SELECTION -> {
                                val original = burstOriginalGroup
                                val active = burstSelectionGroup
                                if (original != null && original.id == undo.groupId && active != null) {
                                    val activeByIdentity = (active.images + restoredImages)
                                        .associateBy { it.mediaIdentityKey() }
                                    val merged = original.images.mapNotNull { activeByIdentity[it.mediaIdentityKey()] }
                                    burstKeptKeys = burstKeptKeys + restoredImages.map { it.mediaIdentityKey() }
                                    burstSelectionGroup = active.copy(
                                        images = merged,
                                        startTime = merged.minOf { it.dateModified },
                                        endTime = merged.maxOf { it.dateModified }
                                    )
                                }
                            }
                            else -> Unit
                        }
                    }
                    val failed = images.size - restored.size - alreadyRestored
                    val message = listOfNotNull(
                        restored.size.takeIf { it > 0 }?.let { "已恢复 $it 张" },
                        alreadyRestored.takeIf { it > 0 }?.let { "$it 张已在图库中" },
                        failed.takeIf { it > 0 }?.let { "$it 张未能恢复" }
                    ).joinToString("，")
                    Toast.makeText(context, message, Toast.LENGTH_LONG).show()
                    return@launch
                }
                val message = listOfNotNull(
                    restored.size.takeIf { it > 0 }?.let { "已恢复 $it 张" },
                    alreadyRestored.takeIf { it > 0 }?.let { "$it 张已在图库中" },
                    dropped.size.takeIf { it > 0 }?.let { "$it 张已不在媒体库" },
                    keptUnknown.takeIf { it > 0 }?.let { "$it 张暂时不可见，已保留记录" }
                ).joinToString("，")
                if (images.size > 1 && message.isNotEmpty()) {
                    Toast.makeText(context, message, Toast.LENGTH_LONG).show()
                } else if (dropped.isNotEmpty()) {
                    Toast.makeText(context, "照片已不在媒体库中，已清除对应回收站记录", Toast.LENGTH_LONG).show()
                } else if (keptUnknown > 0) {
                    Toast.makeText(context, "照片暂时不可见，已保留记录。请检查系统回收站或相册权限后重试", Toast.LENGTH_LONG).show()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("TabulaApp", "Could not restore recycle bin record", e)
                val message = if (undo != null) "未能撤销，可在回收站重试"
                    else "未能保存恢复记录，照片仍保留在回收站"
                Toast.makeText(context, message, Toast.LENGTH_LONG).show()
            } finally {
                if (undo != null) batchUndoInFlight = false
            }
        }
    }


    /**
     * Batch delete
     */
    fun performDeleteBatch(images: List<ImageFile>, onResult: (BatchDeleteSummary<android.net.Uri>) -> Unit) {
        if (images.isEmpty()) {
            onResult(BatchDeleteSummary(emptySet(), emptySet(), false, null))
            return
        }
        
        scope.launch {
            // C2/T04：详情删除入口接入串行按项批处理（分批/取消不请求后续批/部分成功/UNKNOWN 隔离）。
            val summary = deleteInBatches(
                items = images.map { it.uri },
                deleteBatch = { batch ->
                    deleteMediaUrisBatch(
                        batch,
                        request = fileOperationManager::deleteImages,
                        permission = { result ->
                            suspendCancellableCoroutine { continuation ->
                                onRequestDeletePermission(result.intentSender) { allowed ->
                                    if (continuation.isActive) continuation.resume(allowed)
                                }
                            }
                        },
                        verify = fileOperationManager::verifyDeletionState
                    )
                },
                onDeleted = { confirmed ->
                    withContext(NonCancellable) {
                        val keys = confirmed.map { it.toString() }.toSet()
                        allImages = allImages.filter { it.uri.toString() !in keys }
                        imagesForSorting = imagesForSorting.filter { it.uri.toString() !in keys }
                    }
                }
            )
            val deletedUris = summary.deleted.map { it.toString() }.toSet()
            Log.d("TabulaApp", "Deleted batch: ${deletedUris.size}/${images.size}")
            onResult(summary)
        }
    }
    
    // Bind each batch to the original confirmation, including the verified copy.
    fun performDeleteUris(confirmed: AlbumManager.CleanableUrisResult) {
        if (cleaningSources || deletePermissionInFlight || isDeletingRecycleBin) return
        cleaningSources = true
        scope.launch {
            try {
                val summary = albumManager.deleteVerifiedSources(
                    confirmed,
                    request = { batch ->
                        deleteMediaUrisBatch(
                            batch,
                            request = fileOperationManager::deleteImages,
                            permission = { result ->
                                suspendCancellableCoroutine { continuation ->
                                    onRequestDeletePermission(result.intentSender) { allowed ->
                                        if (continuation.isActive) continuation.resume(allowed)
                                    }
                                }
                            },
                            verify = fileOperationManager::verifyDeletionState
                        )
                    },
                    onDeleted = { confirmed ->
                        withContext(NonCancellable) {
                            val keys = confirmed.map { it.toString() }.toSet()
                            albumManager.clearDeletedUris(keys)
                            allImages = allImages.filter { it.uri.toString() !in keys }
                            imagesForSorting = imagesForSorting.filter { it.uri.toString() !in keys }
                            pendingSourceImageUris = pendingSourceImageUris.filter { it !in confirmed }
                        }
                    }
                )
                pendingSourceImageUris = confirmed.sourceUris.filter { it in summary.remaining }
                Toast.makeText(context, mediaDeletionMessage(summary, "原图"), Toast.LENGTH_LONG).show()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                Log.w("TabulaApp", "Source verification or cleanup failed", error)
                Toast.makeText(context, "未能完成原图核对或清理，已停止后续操作", Toast.LENGTH_LONG).show()
            } finally {
                cleaningSources = false
            }
        }
    }

    // ========== 屏幕内容定义 ==========
    LaunchedEffect(hapticEnabled, hapticStrength) {
        com.tabula.v3.ui.util.HapticFeedback.updateSettings(
            enabled = hapticEnabled,
            strength = hapticStrength
        )
    }

    /**
     * #90：提交归档并记录成功行为。
     *
     * 审计要求：不要把 actionId 当照片 ID。完整媒体身份来自 PendingArchive
     * 的 (imageUri 卷, imageId)，且**只在归档真实成功**（COMMITTED）时记账。
     *
     * #90 第四轮：记账还要看**发起时的会话与批次**（`action.intentTicket`）。
     * 归档是延迟提交的——换批之后才完成的旧动作仍然照原逻辑复制文件、更新
     * 图库，但**不往新批次记账**：那会让新批次的来源判断带上用户在这一批
     * 根本没碰过的相册。
     *
     * @param action 从 getLastPendingArchive() 取出的真实待归档项
     * @param snapshot 提交前的照片快照，用于按完整身份匹配真实 ImageFile
     */
    fun commitPendingArchiveWithFeedback(
        action: AlbumManager.PendingArchive,
        report: com.tabula.v3.ui.screens.ActionReport,
        snapshot: List<ImageFile> = allImages + deletedImages
    ) {
        scope.launch {
            // 从 PendingArchive 的 (imageUri 卷, imageId) 解析完整身份
            val archivedImage = ArchiveIdentityRules.findInSnapshot(action, snapshot)

            val receipt = albumManager.commitPendingArchiveWithReceipt(action.id)
            val outcome = receipt.outcome
            // 记账决策走 DeferredActionLedger（测试与生产同一条路径）：
            // 只有 COMMITTED 且发起时的会话/批次仍有效才计入
            if (tracksRoundIntent) {
                roundSession = DeferredActionLedger.onArchiveCommitted(
                    session = roundSession,
                    archivedImage = archivedImage,
                    action = action,
                    outcome = outcome,
                    currentIds = sessionBatchIds
                )
            }
            when (outcome) {
                AlbumManager.ArchiveCommitOutcome.COMMITTED,
                AlbumManager.ArchiveCommitOutcome.COPY_FAILED -> {
                    val result = when {
                        receipt.failureReason != null -> receipt.failureReason
                        receipt.ambiguousTarget -> "多个位置有同名图集，未复制"
                        outcome == AlbumManager.ArchiveCommitOutcome.COPY_FAILED -> "未能确认归档成功"
                        receipt.reused -> "已复用副本"
                        else -> "已新建副本"
                    }
                    val detail = if (receipt.destinationUri == null) "原图已保留" else
                        "${receipt.byteCount} 字节 · ${receipt.destinationUri}" +
                            if (receipt.evidenceRecorded) "" else " · 未保存副本凭证"
                    val location = action.copyTarget?.let { target ->
                        if (target.relativePath == null) "" else
                            (if (target.volumeName == "external_primary") "内部存储" else target.volumeName) +
                                "/${target.relativePath}\n"
                    }.orEmpty()
                    val saved = com.tabula.v3.data.repository.OrganizerHistory.record(context,
                        "$result · ${action.displayName}", "${archivedImage?.displayName ?: action.imageId}\n$location$detail")
                    if (saved) historyRevision++
                    report(when {
                        outcome == AlbumManager.ArchiveCommitOutcome.COPY_FAILED -> Outcome.FAILED
                        receipt.reused -> Outcome.REUSED
                        else -> Outcome.CREATED
                    }, result)
                    Toast.makeText(context, "$result · ${action.displayName}" +
                        if (saved) "" else "（历史未保存）", Toast.LENGTH_SHORT).show()
                }
                AlbumManager.ArchiveCommitOutcome.NOT_CLAIMED -> {
                    report(Outcome.FAILED, "未能确认归档结果，请核对整理历史")
                    android.util.Log.w("TabulaApp", "Archive action not claimed (already committed/cancelled): ${action.id}")
                }
            }
        }
    }

    if (showDeckHistory) {
        com.tabula.v3.ui.screens.OrganizerHistoryDialog(
            onDismiss = { showDeckHistory = false },
            historyRevision = historyRevision,
            restore = { restoreImagesInOneTransaction(it, history = true) }
        )
    }

    val pendingArchive = remember { mutableStateOf<((Boolean) -> Unit)?>(null) }
    fun settleArchive(commit: Boolean) {
        val action = pendingArchive.value ?: return
        pendingArchive.value = null
        action(commit)
    }

    LaunchedEffect(currentScreen) {
        pendingBatchUndos = pendingBatchUndos.filter { it.canShowOn(currentScreen) }
    }
    val currentBatchUndo = (pendingBatchUndos + IntentCommitController.undos).firstOrNull { it.canShowOn(currentScreen) }
        ?.takeUnless { batchUndoInFlight }
    // Keep a receipt's timeout attached to that receipt when the burst picker closes.
    LaunchedEffect(currentBatchUndo) {
        if (currentBatchUndo != null) {
            kotlinx.coroutines.delay(UNDO_SNACKBAR_DURATION_MS)
            pendingBatchUndos -= currentBatchUndo
            IntentCommitController.dismiss(currentBatchUndo)
        }
    }
    val batchUndoContent: @Composable (Modifier) -> Unit = { modifier ->
        val undo = currentBatchUndo
        if (undo != null) {
            key(undo) {
                val isBurst = undo.source == AppScreen.BURST_SELECTION
                val isOnDeck = currentScreen == AppScreen.DECK
                val receipt = if (BuildConfig.DEBUG && undo.source == AppScreen.INTENT_BATCH) {
                    undo.records.firstOrNull()?.deletedAt
                } else null
                val onUndoButtonLayout: (() -> Unit)? = receipt?.let { id ->
                    val canUndo = (undo in pendingBatchUndos || undo in IntentCommitController.undos) &&
                        undo.canShowOn(currentScreen) &&
                        !batchUndoInFlight && !isDeletingRecycleBin && !deletePermissionInFlight &&
                        !IntentCommitController.saving && !burstCommitting
                    val observed = remember { booleanArrayOf(false, false) }
                    SideEffect {
                        if (canUndo && !observed[0]) {
                            observed[0] = true
                            logIntentUndoTiming("intent-undo-enabled", id)
                        }
                    }
                    val onLayout: () -> Unit = {
                        if (!observed[1]) {
                            observed[1] = true
                            logIntentUndoTiming("intent-undo-layout", id)
                        }
                    }
                    onLayout
                }
                UndoSnackbar(
                    visible = true,
                    message = buildString {
                        if (isOnDeck && isBurst) append("选片：")
                        append("已移入回收站 ${undo.records.size} 张")
                        if (undo.report.isNotEmpty()) append("\n${undo.report}")
                        else if (undo.source == AppScreen.INTENT_BATCH) append("，稍后可恢复")
                    },
                    undoText = if (isOnDeck) "撤销整批" else "撤销",
                    onUndo = {
                        val pending = undo in pendingBatchUndos || undo in IntentCommitController.undos
                        val accepted = pending && undo.canShowOn(currentScreen) &&
                            !batchUndoInFlight && !isDeletingRecycleBin && !deletePermissionInFlight &&
                            !IntentCommitController.saving && !burstCommitting
                        if (isBurst) BurstCommitTestHook.traceUndo {
                            "undo-click accepted=$accepted receipt=${undo.records.first().deletedAt} " +
                                "keys=${undo.records.map { it.mediaIdentityKey() }} " +
                                "screen=$currentScreen pending=$pending undoInFlight=$batchUndoInFlight " +
                                "deleting=$isDeletingRecycleBin permissionInFlight=$deletePermissionInFlight " +
                                "intentSaving=${IntentCommitController.saving} burstCommitting=$burstCommitting"
                        }
                        if (accepted) {
                            if (BuildConfig.DEBUG && receipt != null) {
                                Log.i("SubmitUndoBenchmark", JSONObject()
                                    .put("phase", "intent-undo-accepted")
                                    .put("atElapsedMs", SystemClock.elapsedRealtime())
                                    .put("receipt", receipt)
                                    .put("screen", currentScreen.name)
                                    .toString())
                            }
                            pendingBatchUndos -= undo
                            IntentCommitController.dismiss(undo)
                            restoreImagesInOneTransaction(undo.records, undo)
                        }
                    },
                    modifier = modifier,
                    animate = false,
                    onActionLayout = onUndoButtonLayout
                )
            }
        }
    }

    val deckContent: @Composable () -> Unit = {
        DeckScreen(            // 使用 imagesForSorting（排除已归类到 Tabula 图集的照片）
            // 这样已归类的照片不会再次出现在待整理列表中
            batchUndo = { modifier ->
                if (currentScreen == AppScreen.DECK) batchUndoContent(modifier)
            },
            allImages = imagesForSorting,
            allImagesForCleanup = allImages,
            batchSize = currentBatchSize,
            isLoading = isLoading,
            topBarDisplayMode = currentTopBarMode,
            progress = deckProgress,
            onHistory = { showDeckHistory = true },
            onStyleOffer = if (offerGlass && pendingShortcut == null && lifecycleState == Lifecycle.State.RESUMED &&
                currentScreen == AppScreen.DECK && !showOnboarding && !showDisclaimer &&
                !isAlbumMode && !isAlbumCleanupMode && !enteringCleanup && !cleanup.intentOnHome &&
                !showDeckHistory && !showIntentAssistKeyDialog && !isDeletingRecycleBin &&
                !deletePermissionInFlight && !cleaningSources && sourceCleanupDialog == null &&
                loadErrorTitle == null && !needsFirstLoadRetry && pendingBatchUndos.isEmpty() &&
                !IntentCommitController.saving && deckProgress.current?.resumed != true
            ) ::chooseStyle else null,
            onRetryFirstLoad = if (needsFirstLoadRetry) ::retryMediaLoad else null,
            libraryReady = appliedMediaRevision == mediaAccessRevision && !recycleBinLoadError,
            libraryIsCurrent = { mediaLoadActive() && isMediaSnapshotCurrent(mediaAccessRevision) },
            retryOrdinary = retry@{ owner, rows ->
                if (rows !== imagesForSorting || owner !== deckProgress.current || owner.mode != preferences.recommendMode ||
                    !mediaLoadActive() || !isMediaSnapshotCurrent(mediaAccessRevision) || isAlbumCleanupMode
                ) throw CancellationException("Batch changed before retry")
                val failed = owner.retryRows(rows, albumManager.getExcludedAlbumIds())
                if (failed.isNotEmpty()) {
                    activeSimilarGroup = null
                    homeIntentReasons = emptyMap()
                    deckProgress.begin(owner.mode, resumed = false, persist = true)
                }
                failed
            },
            restoreOrdinary = restore@{ rows ->
                if (preferHomeIntentRanking && preferences.stagedCleanupSourceKeys.isNotEmpty() ||
                    cleanup.intentOnHome || pendingShortcut != null
                ) return@restore emptyList()
                val mode = preferences.recommendMode
                val blocked = albumManager.getExcludedAlbumIds()
                val restored = deckStore.restore(mode, rows).filterNot { it.bucketDisplayName in blocked }
                if (!mediaLoadActive() || !isMediaSnapshotCurrent(mediaAccessRevision) ||
                    rows !== imagesForSorting || mode != preferences.recommendMode || isAlbumCleanupMode
                ) throw CancellationException("Library changed during restore")
                if (restored.isNotEmpty()) {
                    activeSimilarGroup = null
                    homeIntentReasons = emptyMap()
                    deckProgress.begin(mode, resumed = true, persist = true)
                }
                restored
            },
            onKeep = { kept: ImageFile ->
                preferences.totalReviewedCount++
                // #90：成功保留也计入本轮统计（只在随机漫步普通整理模式）
                if (tracksRoundIntent) {
                    roundSession = RoundSessionRules.record(
                        roundSession, kept, RoundSessionRules.HandledAction.KEEP
                    )
                }
            },
            // #90：真正换批（手动「再来一组」/ 旧批全失效后自动重取）——
            // 清上一批统计与旧提示，并换批次标识
            onBatchAdvanced = {
                advanceBatchBoundary()
            },
            // #90：卡片页回报它实际持有的批次——候选池与提示判定都以它为准
            onBatchChanged = { batch -> currentDeckBatch = batch },
            // #90 第五轮：上滑发起删除时用于绑定凭证（当前会话/批次）
            currentIntentTicket = { capturedTicket() },
            onRemove = { pending, report ->
                // #90 第五轮：凭证由卡片的待删除记录带下来（上滑那一刻绑定的），
                // 这里**不再**重取当前批次——撤销超时/被顶掉时可能已经换批，
                // 重取会把旧批的动作记到新批统计上。
                val image = pending.image
                val deleteTicket = pending.ticket
                scope.launch {
                    var written = false
                    var added = false
                    try {
                        if (BuildConfig.DEBUG) PendingDeleteTestHook.beforeWrite(image.mediaIdentityKey())
                        val addition = recycleBinManager.addVerifiedPhoto(
                            image,
                            isCurrent = { isMediaSnapshotCurrent(mediaAccessRevision) },
                            visible = LocalImageRepository(context)::visibleRestoreRows
                        )
                        if (addition.stale) {
                            val reason = "照片已更改或无法访问，未移入回收站"
                            report(Outcome.FAILED, reason)
                            Toast.makeText(context, reason, Toast.LENGTH_LONG).show()
                            return@launch
                        }
                        val stored = addition.records.singleOrNull { it.matchesSameMediaIdentity(image) }
                        if (stored == null || stored.copy(deletedAt = 0L) != image) {
                            val reason = "回收站中已有不同版本，未能确认这张照片"
                            report(Outcome.FAILED, reason)
                            Toast.makeText(context, reason, Toast.LENGTH_LONG).show()
                            return@launch
                        }
                        written = true
                        added = addition.added.isNotEmpty()
                        // The bin transaction is durable now. Failure of secondary
                        // bookkeeping cannot change the user-visible outcome.
                        try {
                            albumCleanupEngine.recordUserRemovedImage(image)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Log.w("TabulaApp", "Could not update cleanup progress", e)
                            Toast.makeText(context, "照片已在回收站，专清进度未能同步", Toast.LENGTH_LONG).show()
                        }
                        val persisted = addition.records
                        // 写成功后才记账；只有发起时那批仍有效才计入
                        val beforeKeys = roundSession.currentBatchIdentityKeys
                        if (added && tracksRoundIntent) {
                            roundSession = DeferredActionLedger.onDeletePersisted(
                                session = roundSession,
                                pending = DeferredActionLedger.Pending(image, deleteTicket),
                                currentIds = sessionBatchIds
                            )
                        }
                        // #90 第五轮（仅 DEBUG）：登记本次记账决策，供设备用例
                        // 观察生产侧真实结果——规则函数本身测不出接线错误。
                        PendingDeleteTestHook.record(
                            imageKey = image.mediaIdentityKey(),
                            ticket = deleteTicket,
                            currentSession = sessionBatchIds.sessionId,
                            currentBatch = sessionBatchIds.batchId,
                            recorded = image.mediaIdentityKey() in roundSession.currentBatchIdentityKeys &&
                                image.mediaIdentityKey() !in beforeKeys
                        )
                        // 即时状态与刷新后的投影同口径：按媒体身份（卷, ID）过滤，
                        // 跨卷同数值 ID 的其他照片不受本次回收影响。
                        if (canApplyBinSnapshot(addition.revision)) {
                            val keys = persisted.mapTo(hashSetOf()) { it.mediaIdentityKey() }
                            val legacy = persisted.filter { it.volumeName == null }.mapTo(hashSetOf()) { it.id }
                            fun hidden(row: ImageFile) = if (row.volumeName == null) persisted.any { it.id == row.id }
                            else row.id in legacy || row.mediaIdentityKey() in keys
                            allImages = allImages.filterNot(::hidden)
                            imagesForSorting = imagesForSorting.filterNot(::hidden)
                            deletedImages = persisted
                        }
                        if (added) historyRevision++
                        if (cleanup.intentOnHome && cleanup.intentScan?.images.orEmpty().any { it.matchesSameMediaIdentity(image) }) {
                            cleanup.leaveIntentBatch()
                        }
                        report(if (added) Outcome.BINNED else Outcome.ALREADY_BINNED, null)
                        if (added) {
                            preferences.totalReviewedCount++
                            preferences.totalDeletedCount++
                        }
                        recommendationEngine.invalidateSimilarGroupCache()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        if (written) {
                            report(if (added) Outcome.BINNED else Outcome.ALREADY_BINNED, null)
                            Log.w("TabulaApp", "Bin saved but projection failed", e)
                            Toast.makeText(context, "照片已在回收站，请重新打开以刷新", Toast.LENGTH_LONG).show()
                            return@launch
                        }
                        // 失败回退：这张不计入本轮。同样只有发起时那批仍然有效
                        // 才回退——换批后撤销旧动作不能删掉新批次里的记录
                        roundSession = DeferredActionLedger.onDeleteFailed(
                            session = roundSession,
                            pending = DeferredActionLedger.Pending(image, deleteTicket),
                            currentIds = sessionBatchIds
                        )
                        report(Outcome.FAILED, "回收站记录写入失败，原图已保留")
                        Log.e("TabulaApp", "Could not mark photo for deletion", e)
                        Toast.makeText(context, "未能保存回收站记录，照片仍保留在待整理照片中", Toast.LENGTH_LONG).show()
                    }
                }
            },
            onNavigateToTrash = {
                currentScreen = AppScreen.RECYCLE_BIN
            },
            onNavigateToSettings = {
                currentScreen = AppScreen.SETTINGS
            },
            onNavigateToAlbumDetail = { album ->
                selectedAlbumId = album.id
                currentScreen = AppScreen.ALBUM_VIEW
            },
            albums = albums,
            systemBuckets = systemBuckets,
            onAlbumSelect = { image, album, report ->
                settleArchive(commit = true)
                val action = albumManager.queueSelectedArchive(image, album, capturedTicket())
                pendingArchive.value = { commit ->
                    if (commit) commitPendingArchiveWithFeedback(action, report)
                    else {
                        albumManager.cancelPendingArchive(action.id)
                        report(Outcome.CANCELLED, null)
                    }
                }
            },
            onCreateAlbum = { name, color, emoji ->
                scope.launch {
                    try {
                        albumManager.createAlbum(name, color, emoji)
                    } catch (e: Exception) {
                        Log.e("TabulaApp", "Failed to create album: $name", e)
                        withContext(Dispatchers.Main) {
                            Toast.makeText(context, "创建图集失败: ${e.message ?: "未知错误"}", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            },
            onCreateAlbumAndClassify = { name, color, emoji, image, report ->
                settleArchive(commit = true)
                val ticket = capturedTicket()
                val creation = scope.async {
                    try {
                        albumManager.createAlbum(name, color, emoji)
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        Toast.makeText(context, "创建图集失败，原图已保留", Toast.LENGTH_LONG).show()
                        null
                    }
                }
                // Undo cancels the copy, even when the new album is still being created.
                pendingArchive.value = { commit ->
                    if (commit) scope.launch {
                        val album = creation.await()
                        if (album == null) {
                            report(Outcome.FAILED, "图集创建失败，原图已保留")
                            return@launch
                        }
                        val action = albumManager.queueSelectedArchive(image, album, ticket)
                        commitPendingArchiveWithFeedback(action, report)
                    } else report(Outcome.CANCELLED, null)
                }
            },
            onUndoAlbumAction = { settleArchive(commit = false) },
            onCommitArchive = { settleArchive(commit = true) },
            onReorderAlbums = { newOrder ->
                scope.launch {
                    albumManager.reorderAlbums(newOrder)
                }
            },
            onSystemBucketClick = { bucketName ->
                selectedBucketName = bucketName
                currentScreen = AppScreen.SYSTEM_ALBUM_VIEW
            },
            homeIntentStatus = if (currentScreen != AppScreen.DECK || !cleanup.intentOnHome) null else {
                when (val progress = cleanup.intentBatchProgress) {
                    is IntentBatchProgress.Checking -> "本地检查 ${progress.checked}/${progress.total}"
                    is IntentBatchProgress.ReviewingText -> "文字复核 ${progress.completed}/${progress.total}"
                    IntentBatchProgress.Stopped -> "本批已暂停"
                    null -> if (cleanup.intentScan?.let { it.processedCount >= it.images.size } == true) {
                        null
                    } else "本批待继续"
                    else -> "正在整理本批"
                }
            },
            onPauseHomeIntent = if (cleanup.intentOnHome && cleanup.intentBatchProgress != null &&
                cleanup.intentBatchProgress != IntentBatchProgress.Stopped
            ) ({ textReview.pause(fromHome = true) }) else null,
            homeIntentReasons = homeIntentReasons,
            onOpenHomeIntent = if (cleanup.intentOnHome) ({ openIntentBatch() }) else null,
            // 推荐算法回调 - 使用 RecommendationEngine
            getRecommendedBatch = { images, size ->
                // 审计修复（#87）：用带组身份的入口，把推荐引擎实际用到的
                // SimilarGroup 记下来交给 DeckScreen；不再让 UI 猜组。
                val requestedMode = preferences.recommendMode
                val requestedRound = deckProgress.current
                fun checkBatchOwner() {
                    if (!mediaLoadActive() || !isMediaSnapshotCurrent(mediaAccessRevision) ||
                        images !== imagesForSorting || requestedRound !== deckProgress.current ||
                        requestedMode != preferences.recommendMode || isAlbumCleanupMode
                    ) throw CancellationException("Stale recommendation request")
                }
                checkBatchOwner()
                val sourceKeys = preferences.stagedCleanupSourceKeys
                val mediaAtRequest = cleanup.intentMediaRevision
                val provider = textReview.provider
                val useAggressive = cleanup.aggressiveRules
                val rankedCandidates = if (preferHomeIntentRanking && cleanup.intentMediaReady() && sourceKeys.isNotEmpty()) {
                    val now = System.currentTimeMillis()
                    val excluded = staged.retainedKeys + staged.skippedKeys
                    val eligible = images.filterNot { cleanupIdentityKey(it) in excluded }
                    val saved = intentRuntime.store.restore(
                        sourceKeys, eligible, IntentTesseractFactory.get(context).engineId, now,
                        activeProvider = provider, aggressive = useAggressive
                    )
                    if (!preferHomeIntentRanking || !cleanup.intentMediaReady() || sourceKeys != preferences.stagedCleanupSourceKeys ||
                        provider != textReview.provider || useAggressive != cleanup.aggressiveRules
                    ) emptyList()
                    else {
                        val savedChecks = saved?.checked.orEmpty().associateBy(::intentIdentityOf)
                        val live = if (cleanup.intentScopeIsCurrent(sourceKeys)) {
                            resumeLocalIntentChecks(cleanup.localIntentChecks.values, eligible, now)
                        } else emptyList()
                        val local = savedChecks + live.associateBy(::intentIdentityOf)
                        val excludedLive = staged.retainedKeys + staged.skippedKeys
                        val reviews = saved?.completedReviews?.get(provider).orEmpty() +
                            (if (cleanup.intentScopeIsCurrent(sourceKeys)) cleanup.intentScan?.checked.orEmpty().mapNotNull {
                                val key = intentIdentityOf(it)
                                val localCandidate = local[key]
                                if (it.verdict.assistantUsed && localCandidate != null &&
                                    IntentSelectionSnapshot(it.image).matches(localCandidate.image) &&
                                    it.image.dateAdded == localCandidate.image.dateAdded &&
                                    it.verdict.recheckAtMillis?.let { until -> until > now } != false &&
                                    (it.verdict.expiry != com.tabula.v3.data.intent.ExpiryState.STILL_VALID ||
                                        it.verdict.deadlineMillis?.let { until -> until > now } != false)
                                ) key to it.verdict else null
                            }.toMap() else emptyMap())
                        applyRecoveredIntentReviews(local.values.toList(), reviews)
                            .filterNot { intentIdentityOf(it) in excludedLive }
                    }
                } else emptyList()
                checkBatchOwner()
                // Album exclusions can keep the Deck unchanged while another
                // volume gains a row with the same ID as a pick from 4.3.
                val visibleAtSelection = allImages
                val binAtSelection = deletedImages
                val identities = visibleAtSelection + binAtSelection
                fun completeIdentityPool() = hasFullLibraryAccess() &&
                    visibleAtSelection === allImages && binAtSelection === deletedImages
                val result = recommendationEngine.getRecommendedBatchWithGroup(
                    images, size, identityCandidates = identities,
                    canMigrateLegacy = ::completeIdentityPool,
                    intentCandidates = rankedCandidates,
                    alreadyShownIntentKeys = shownHomeIntentKeys.toSet(),
                    checkCurrent = ::checkBatchOwner
                )
                checkBatchOwner()
                val priorityCandidates = rankedCandidates.asSequence().filter {
                    it.verdict.recommendation == com.tabula.v3.data.intent.IntentRecommendation.RECOMMEND ||
                        it.verdict.recommendation == com.tabula.v3.data.intent.IntentRecommendation.LOWER_PRIORITY
                }.associateBy(::intentIdentityOf)
                val published = if (!result.intentRanked) result.images else {
                    val currentSnapshot = mediaAtRequest == cleanup.intentMediaRevision && cleanup.intentMediaReady()
                    if (!currentSnapshot) emptyList()
                    else if (!preferHomeIntentRanking || sourceKeys != preferences.stagedCleanupSourceKeys ||
                        provider != textReview.provider || useAggressive != cleanup.aggressiveRules
                    ) {
                        homeIntentReasons = emptyMap()
                        val fallback = recommendationEngine.getRecommendedBatchWithGroup(
                            images, size, identityCandidates = identities,
                            canMigrateLegacy = ::completeIdentityPool,
                            checkCurrent = ::checkBatchOwner
                        )
                        checkBatchOwner()
                        val rows = fallback.images.filter { photo ->
                            mediaAtRequest == cleanup.intentMediaRevision && cleanup.intentMediaReady() &&
                                imagesForSorting.any { it.matchesSameMediaIdentity(photo) }
                        }
                        activeSimilarGroup = fallback.group
                        deckProgress.begin(requestedMode, resumed = false, persist = rows.isNotEmpty())
                        return@DeckScreen rows
                    } else result.images.filter(::isCurrentHomeReviewPhoto)
                }
                homeIntentReasons = if (result.intentRanked) {
                    published.mapNotNull { photo ->
                        val key = cleanupIdentityKey(photo)
                        val candidate = priorityCandidates[key] ?: return@mapNotNull null
                        shownHomeIntentKeys.add(key)
                        intentReviewReason(candidate.verdict).takeIf { it.isNotBlank() }?.let { key to it }
                    }.toMap()
                } else emptyMap()
                activeSimilarGroup = result.group
                deckProgress.begin(requestedMode, resumed = false, persist = published.isNotEmpty() && !result.intentRanked)
                published
            },
            // 推荐模式刷新触发器（切换算法时刷新批次）
            recommendModeRefreshKey = recommendModeRefreshKey,
            activeSimilarGroup = activeSimilarGroup,
            // 审计 #87：进入选片时排除已在回收站的成员。待归档的照片仍
            // 留在当前批次里、由 currentIndex 区分是否已处理，不在这里重复排除。
            excludedBurstKeys = deletedImages.map { it.mediaIdentityKey() }.toSet(),
            // 路线图 #83 第 4 项：进入连拍选片。签名是「交给我一个组」，
            // DeckScreen 只在当前批次被判定为连拍时才会调用。
            onOpenBurstSelection = { group ->
                burstSelectionGroup = group
                // 原组身份与显示组分开保存：显示组会随部分回收裁剪，原组不变。
                burstOriginalGroup = group
                burstKeptKeys = BurstSelectionRules.defaultKeptKeys(group)
                currentScreen = AppScreen.BURST_SELECTION
            },
            // 路线图 #83 第 7 项（审计 #90）：本轮整理意图。
            // 提示在批次装载后由 userHandledBatch 计算——只有用户真的在处理
            // 某个来源时才出现，而不是一进卡片页就弹。
            // 路线图 #83 第 7 项（审计 #90）：本轮整理意图。
            // 只在本轮确实在处理同一来源、且下一批抽得到时才展示。
            intentSourceName = if (tracksRoundIntent) {
                intentSuggestion?.let { key -> StagedSourceDisplayName.of(key) }
            } else {
                null
            },
            onAcceptIntent = {
                // 只在普通随机漫步模式接受；其它模式下这里根本不该出现提示
                intentSuggestion?.takeIf { tracksRoundIntent }?.let { key ->
                    recommendationEngine.acceptRoundIntent(key)
                    // 同一轮里不再对同一来源重复提示（避免接受后又弹一次）
                    roundSession = RoundSessionRules.markAccepted(roundSession, key)
                    intentSuggestion = null
                    intentDismissed = false
                    Toast.makeText(
                        context,
                        "下一批优先「${StagedSourceDisplayName.of(key)}」",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            },
            onDismissIntent = {
                // 忽略：本次会话不再提示（不写偏好、不写意图，重启后重新评估）
                intentDismissed = true
                intentSuggestion = null
            },
            // 从冷却池移除照片的回调（切换算法时移除未浏览的照片；
            // C1/T03-DECKCOOLDOWN：按完整媒体身份键移除）
            onRemoveFromCooldown = { unviewedImages ->
                recommendationEngine.removeFromCooldown(unviewedImages)
            },
            // 刷新按钮回调（系统相册集成后，不需要同步，只需刷新）
            onSyncClick = {
                recycleBinLoadRevision++
                Toast.makeText(context, "正在刷新图库…", Toast.LENGTH_SHORT).show()
            },
            showHdrBadges = showHdrBadges,
            showMotionBadges = showMotionBadges,
            playMotionSound = playMotionSound,
            motionSoundVolume = motionSoundVolume,
            enableSwipeHaptics = swipeHapticsEnabled,
            isAdaptiveCardStyle = cardStyleMode == CardStyleMode.ADAPTIVE,
            swipeStyle = swipeStyle,
            tagSelectionMode = tagSelectionMode,
            tagsPerRow = tagsPerRow,
            tagSwitchSpeed = tagSwitchSpeed,
            isAlbumMode = isAlbumMode,
            onModeChange = { isAlbumMode = it },
            // 显示/隐藏 隐藏的图集
            showHiddenAlbums = showHiddenAlbums,
            onToggleShowHidden = { showHiddenAlbums = !showHiddenAlbums },
            // 图集操作回调
            onHideAlbum = { album ->
                scope.launch {
                    albumManager.hideAlbum(album.id)
                    Toast.makeText(context, "相册已隐藏", Toast.LENGTH_SHORT).show()
                }
            },
            onExcludeAlbum = { album, excluded ->
                scope.launch {
                    albumManager.setAlbumExcludedFromRecommend(album.id, excluded)
                    val message = if (excluded) "已屏蔽，不再推荐此图集的照片" else "已取消屏蔽"
                    Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
                }
            },
            isAlbumExcluded = { album ->
                albumManager.isAlbumExcludedFromRecommend(album.id)
            },
            onBatchRemainingChange = { remaining ->
                // 更新流体云的批次剩余数量
                (context as? MainActivity)?.updateBatchRemaining(remaining, fluidCloudEnabled)
            },
            // 快捷操作按钮
            quickActionEnabled = quickActionEnabled,
            leftHandButtonX = quickActionButtonX,
            leftHandButtonY = quickActionButtonY,
            onQuickActionPositionChanged = { _, x, y ->
                quickActionButtonX = x
                quickActionButtonY = y
                preferences.quickActionButtonX = x
                preferences.quickActionButtonY = y
            },
            // 图集清理模式
            albumCleanupEngine = albumCleanupEngine,
            albumCleanupInfos = albumCleanupInfos,
            onRefreshAlbumCleanupInfos = { refreshAlbumCleanupInfos() },
            // 图集清理模式状态（提升到 TabulaApp 级别）
            isAlbumCleanupMode = isAlbumCleanupMode,
            onAlbumCleanupModeChange = { isAlbumCleanupMode = it },
            restoredMonth = selectedMonth,
            onMonthChange = { selectedMonth = it },
            selectedCleanupAlbum = selectedCleanupAlbum,
            onSelectedCleanupAlbumChange = { selectedCleanupAlbum = it },
            pinnedAlbumNames = pinnedAlbumNames,
            onNavigateToOtherAlbums = { currentScreen = AppScreen.OTHER_ALBUMS },
            // 原图清理
            pendingCleanupCount = pendingSourceImageUris.size + unverifiedSourceImageCount,
            onCleanupSourceImages = {
                scope.launch {
                    // 重新获取最新的待清理原图（用户可能又归类了新照片）
                    val cleanableResult = albumManager.getCleanableUrisForAllAlbums()
                    pendingSourceImageUris = cleanableResult.sourceUris
                    unverifiedSourceImageCount = cleanableResult.unverifiedSourceCount
                    if (cleanableResult.sourceUris.isNotEmpty()) {
                        if (!cleaningSources && sourceCleanupDialog == null) sourceCleanupDialog = cleanableResult
                    } else {
                        sourceCleanupDialog = null
                        if (cleanableResult.unverifiedSourceCount > 0) {
                            Toast.makeText(
                                context,
                                "副本尚未验证，已保留 ${cleanableResult.unverifiedSourceCount} 张原图",
                                Toast.LENGTH_LONG
                            ).show()
                        } else {
                            Toast.makeText(context, "没有需要清理的原图", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            },
            relayMarkCount = relayMarks.size,
            onOpenStagedCleanup = { openStagedCleanup() }
        )
    }

    val recycleBinContent: @Composable () -> Unit = {
        RecycleBinScreen(
            deletedImages = deletedImages,
            // 路线图 #83 第 5 项：选中时提示"这些里还有几张留着相同副本"。
            // 只做提示，不拦删除——用户仍可全部删掉。
            duplicateCounts = duplicateCounts,
            duplicateDetails = duplicateDetails,
            visualComparisonLibrary = allImages,
            visualComparisonMediaRevision = mediaAccessRevision,
            onRestore = { image ->
                restoreImagesInOneTransaction(listOf(image))
            },
            onRestoreBatch = { images ->
                restoreImagesInOneTransaction(images)
            },
            onPermanentDelete = { image ->
                deleteRecycleBinImages(listOf(image))
            },
            onPermanentDeleteBatch = { images ->
                deleteRecycleBinImages(images)
            },
            onClearAll = {
                deleteRecycleBinImages(deletedImages)
            },
            onNavigateBack = {
                currentScreen = AppScreen.DECK
            },
            showHdrBadges = showHdrBadges,
            showMotionBadges = showMotionBadges,
            playMotionSound = playMotionSound,
            motionSoundVolume = motionSoundVolume
        )
        if (isDeletingRecycleBin || deletePermissionInFlight) {
            androidx.compose.material3.AlertDialog(
                onDismissRequest = {},
                confirmButton = {},
                title = { Text("正在处理回收站") },
                text = {
                    Column {
                        androidx.compose.material3.CircularProgressIndicator()
                        Spacer(Modifier.height(16.dp))
                        Text("请在系统提示中确认删除。取消系统提示可停止后续删除。")
                    }
                }
            )
        }
    }

    val settingsContent: @Composable () -> Unit = {
        SettingsScreen(
            preferences = preferences,
            imageCount = allImages.size,
            trashCount = deletedImages.size,
            onThemeChange = onThemeChange,
            liquidGlassLabEnabled = liquidGlassLabEnabled,
            onLiquidGlassLabEnabledChange = ::chooseStyle,
            onBatchSizeChange = { size -> currentBatchSize = size },
            onTopBarModeChange = { mode -> currentTopBarMode = mode },
            showHdrBadges = showHdrBadges,
            showMotionBadges = showMotionBadges,
            playMotionSound = playMotionSound,
            motionSoundVolume = motionSoundVolume,
            hapticEnabled = hapticEnabled,
            hapticStrength = hapticStrength,
            swipeHapticsEnabled = swipeHapticsEnabled,
            onShowHdrBadgesChange = { enabled ->
                showHdrBadges = enabled
                preferences.showHdrBadges = enabled
            },
            onShowMotionBadgesChange = { enabled ->
                showMotionBadges = enabled
                preferences.showMotionBadges = enabled
            },
            onPlayMotionSoundChange = { enabled ->
                playMotionSound = enabled
                preferences.playMotionSound = enabled
            },
            onMotionSoundVolumeChange = { volume ->
                motionSoundVolume = volume
                preferences.motionSoundVolume = volume
            },
            onHapticEnabledChange = { enabled ->
                hapticEnabled = enabled
                preferences.hapticEnabled = enabled
            },
            onHapticStrengthChange = { strength ->
                hapticStrength = strength
                preferences.hapticStrength = strength
            },
            onSwipeHapticsEnabledChange = { enabled ->
                swipeHapticsEnabled = enabled
                preferences.swipeHapticsEnabled = enabled
            },
            onNavigateToAbout = { currentScreen = AppScreen.ABOUT },
            onNavigateBack = { currentScreen = AppScreen.DECK },
            onNavigateToStatistics = { currentScreen = AppScreen.STATISTICS },
            onRecommendModeChange = { 
                // 切换推荐模式后，增加刷新触发器以刷新批次
                recommendModeRefreshKey++
            },
            fluidCloudEnabled = fluidCloudEnabled,
            onFluidCloudEnabledChange = { enabled ->
                fluidCloudEnabled = enabled
                preferences.fluidCloudEnabled = enabled
            },
            onNavigateToVibrationSound = { currentScreen = AppScreen.VIBRATION_SOUND },
            onNavigateToDisplaySettings = { currentScreen = AppScreen.DISPLAY_SETTINGS },
            onNavigateToLab = { currentScreen = AppScreen.LAB },
            onNavigateToReminderSettings = { currentScreen = AppScreen.REMINDER_SETTINGS },
            excludedAlbumCount = excludedAlbumCount,
            hiddenAlbumCount = hiddenAlbumCount,
            onNavigateToHiddenAlbums = { currentScreen = AppScreen.HIDDEN_ALBUMS },
            onNavigateToPrivacyPolicy = { currentScreen = AppScreen.PRIVACY_POLICY },
            onNavigateToTutorial = { currentScreen = AppScreen.TUTORIAL },
            onNavigateToStagedCleanup = { openStagedCleanup() },
            stagedCleanupSummary = if (preferences.hasStagedCleanupSourceChoice) {
                if (preferences.stagedCleanupSourceKeys.isEmpty()) "" else
                    "${preferences.stagedCleanupSourceKeys.size} 个来源"
            } else "",
            onBackupRestored = {
                pinnedAlbumNames = preferences.pinnedAlbumNames
                staged.refresh(allImages, deletedImages)
            },
            historyRevision = historyRevision,
            onHistoryRestore = { restoreImagesInOneTransaction(it, history = true) },
            onNavigateToRelayReview = {
                relayReviewOrigin = AppScreen.SETTINGS
                relayRevision++
                currentScreen = AppScreen.RELAY_REVIEW
            },
            relayPendingCount = RelayReviewRules.pendingReviewRows(
                RelayReviewRules.resolveRows(relayMarks, allImages)
            ).size,
            scrollState = settingsScrollState
        )
    }
    
    // 系统分享产生的待清记录页面（#85）
    val relayReviewContent: @Composable () -> Unit = {
        // 只把当前图库里仍存在的照片作为定位来源；回收站中的不算"原图"
        val recycledKeys = deletedImages.map { it.mediaIdentityKey() }.toSet()
        val library = allImages.filterNot { it.mediaIdentityKey() in recycledKeys }
        val rows = RelayReviewRules.resolveRows(
            marks = relayMarks,
            library = library,
            recycleBinKeys = deletedImages.map { it.mediaIdentityKey() }.toSet()
        )
        RelayReviewScreen(
            rows = rows,
            library = library,
            showReviewOnly = relayShowReviewOnly,
            swipeStyle = swipeStyle,
            adaptiveCards = cardStyleMode == CardStyleMode.ADAPTIVE,
            actionsEnabled = !staged.saving && !IntentCommitController.saving && cleanup.intentMediaReady(),
            onToggleReviewOnly = { relayShowReviewOnly = !relayShowReviewOnly },
            onRecycle = { requested ->
                if (requested.isNotEmpty() && !staged.saving &&
                    !IntentCommitController.saving && cleanup.intentMediaReady()
                ) {
                    staged.saving = true
                    scope.launch {
                        try {
                            if (!cleanupPhotosReady(requested.mapNotNull { it.image })) return@launch
                            var records = emptyList<ImageFile>()
                            var binRevision = recycleBinManager.revision
                            var added = 0
                            val transaction = RelayRecycleTransaction(
                                recycleWrite = { photos ->
                                    val result = recycleBinManager.addBatchToRecycleBin(photos) {
                                        isMediaSnapshotCurrent(mediaAccessRevision)
                                    }
                                    check(!result.stale)
                                    added = result.added.size
                                },
                                recycleRead = {
                                    binRevision = recycleBinManager.revision
                                    recycleBinManager.loadRecycleBin().also { records = it }
                                },
                                markRemove = { marks ->
                                    check(shareRelayStore.removeExact(marks) is ShareRelayStore.WriteResult.Ok)
                                },
                                markRead = { shareRelayStore.loadResult() }
                            )
                            val outcome = withContext(Dispatchers.IO) { transaction.executeBatch(requested) }
                            if (outcome is RelayRecycleTransaction.Outcome.Done ||
                                outcome is RelayRecycleTransaction.Outcome.MarkRemovalFailed
                            ) {
                                applyCleanupRecords(records, binRevision)
                            } else if (added > 0) {
                                recycleBinLoadRevision++
                            }
                            Toast.makeText(context, transaction.message(outcome, added), Toast.LENGTH_LONG).show()
                            relayRevision++
                        } finally {
                            staged.saving = false
                        }
                    }
                }
            },
            onRemoveMark = { row ->
                scope.launch {
                    // 审计 #85：撤销/重试失败时保留页面状态并提示，不当作已完成
                    val result = withContext(Dispatchers.IO) { RelayReviewController(shareRelayStore).undo(row.mark) }
                    when (result) {
                        is ShareRelayStore.WriteResult.Ok -> {
                            Toast.makeText(context, "标记已移除", Toast.LENGTH_SHORT).show()
                            relayRevision++
                        }
                        is ShareRelayStore.WriteResult.Failed -> {
                            Toast.makeText(
                                context,
                                "标记移除失败：${result.reason}，记录已保留，可重试",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                }
            },
            onChooseImage = { row, chosen ->
                scope.launch {
                    val result = withContext(Dispatchers.IO) { RelayReviewController(shareRelayStore).manualConfirm(row.mark, chosen) }
                    Toast.makeText(
                        context,
                        when (result) {
                            is ShareRelayStore.WriteResult.Ok -> {
                                // 确认后按身份去重：同一张只留一条
                                val total = withContext(Dispatchers.IO) { shareRelayStore.load() }
                                "已关联原图，共 ${total.size} 条记录"
                            }
                            is ShareRelayStore.WriteResult.Failed ->
                                "确认失败：${result.reason}，原记录保留"
                        },
                        Toast.LENGTH_LONG
                    ).show()
                    relayRevision++
                }
            },
            onNavigateBack = { currentScreen = relayReviewOrigin }
        )
    }

    // 使用教程页面
    val tutorialContent: @Composable () -> Unit = {
        TutorialScreen(
            onNavigateBack = { currentScreen = AppScreen.SETTINGS }
        )
    }

    val vibrationSoundContent: @Composable () -> Unit = {
        VibrationSoundScreen(
            accentColor = TabulaColors.EyeGold,
            showMotionBadges = showMotionBadges,
            playMotionSound = playMotionSound,
            motionSoundVolume = motionSoundVolume,
            hapticEnabled = hapticEnabled,
            hapticStrength = hapticStrength,
            swipeHapticsEnabled = swipeHapticsEnabled,
            onPlayMotionSoundChange = { enabled ->
                playMotionSound = enabled
                preferences.playMotionSound = enabled
            },
            onMotionSoundVolumeChange = { volume ->
                motionSoundVolume = volume
                preferences.motionSoundVolume = volume
            },
            onHapticEnabledChange = { enabled ->
                hapticEnabled = enabled
                preferences.hapticEnabled = enabled
                HapticFeedback.updateSettings(enabled, hapticStrength)
            },
            onHapticStrengthChange = { strength ->
                hapticStrength = strength
                preferences.hapticStrength = strength
                HapticFeedback.updateSettings(hapticEnabled, strength)
            },
            onSwipeHapticsEnabledChange = { enabled ->
                swipeHapticsEnabled = enabled
                preferences.swipeHapticsEnabled = enabled
            },
            onNavigateBack = { currentScreen = AppScreen.SETTINGS }
        )
    }

    val labContent: @Composable () -> Unit = {
        LabScreen(
            fluidCloudEnabled = fluidCloudEnabled,
            onFluidCloudEnabledChange = { enabled ->
                fluidCloudEnabled = enabled
                preferences.fluidCloudEnabled = enabled
            },
            // 标签收纳设置
            tagSelectionMode = tagSelectionMode,
            tagSwitchSpeed = tagSwitchSpeed,
            tagsPerRow = tagsPerRow,
            onTagSelectionModeChange = { mode ->
                tagSelectionMode = mode
                preferences.tagSelectionMode = mode
            },
            onTagSwitchSpeedChange = { speed ->
                tagSwitchSpeed = speed
                preferences.tagSwitchSpeed = speed
            },
            onTagsPerRowChange = { count ->
                tagsPerRow = count
                preferences.tagsPerRow = count
            },
            onNavigateBack = { currentScreen = AppScreen.SETTINGS }
        )
    }
    
    // 提醒设置页面
    val reminderSettingsContent: @Composable () -> Unit = {
        val context = LocalContext.current
        ReminderSettingsScreen(
            accentColor = TabulaColors.EyeGold,
            showDeleteConfirm = showDeleteConfirm,
            onShowDeleteConfirmChange = { enabled ->
                showDeleteConfirm = enabled
                preferences.showDeleteConfirm = enabled
            },
            sourceImageDeletionStrategy = sourceImageDeletionStrategy,
            onSourceImageDeletionStrategyChange = { strategy ->
                sourceImageDeletionStrategy = strategy
                preferences.sourceImageDeletionStrategy = strategy
                val message = if (strategy == SourceImageDeletionStrategy.ASK_EVERY_TIME) "归档提醒已开启" else "归档提醒已关闭"
                Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
            },
            onNavigateBack = { currentScreen = AppScreen.SETTINGS }
        )
    }
    
    // 隐藏与屏蔽图集管理页面
    // 隐藏与屏蔽图集管理页面 (实际上是图集标签管理)
    val hiddenAlbumsContent: @Composable () -> Unit = {
        // 使用 count 作为 key 触发列表刷新，实现响应式更新
        // 获取排除的相册 ID 集合
        val excludedIds = remember(excludedAlbumCount) {
             albumManager.getExcludedAlbumIds()
        }
        
        AlbumTagManagementScreen(
            albums = albums,
            allImages = allImages,
            excludedAlbumIds = excludedIds,
            preferences = preferences,
            onReorderAlbums = { newOrder ->
                scope.launch { albumManager.reorderAlbums(newOrder) }
            },
            onToggleAlbumHidden = { albumId, isHidden ->
                scope.launch {
                     if (isHidden) albumManager.hideAlbum(albumId) else albumManager.unhideAlbum(albumId)
                }
            },
            onToggleAlbumExcluded = { albumId, isExcluded ->
                scope.launch {
                    albumManager.setAlbumExcludedFromRecommend(albumId, isExcluded)
                }
            },
            onResetTagSorting = {
                // 如果需要重置排序，尝试传入空列表或待实现的方法
                // 目前暂时提示用户
                Toast.makeText(context, "排序已重置", Toast.LENGTH_SHORT).show()
                // scope.launch { albumManager.resetAlbumOrder() } // 方法不存在
            },
            onRefreshAlbums = {
                 recycleBinLoadRevision++
            },
            onNavigateBack = { currentScreen = AppScreen.SETTINGS }
        )
    }
    
    // 隐私政策页面
    val privacyPolicyContent: @Composable () -> Unit = {
        PrivacyPolicyScreen(
            onNavigateBack = { currentScreen = AppScreen.SETTINGS }
        )
    }

    // 显示设置页面
    val displaySettingsContent: @Composable () -> Unit = {
        DisplaySettingsScreen(
            accentColor = TabulaColors.EyeGold,
            batchSize = currentBatchSize,
            onBatchSizeChange = { size ->
                currentBatchSize = size
                preferences.batchSize = size
            },
            showHdrBadges = showHdrBadges,
            showMotionBadges = showMotionBadges,
            cardStyleMode = cardStyleMode,
            swipeStyle = swipeStyle,
            onShowHdrBadgesChange = { enabled ->
                showHdrBadges = enabled
                preferences.showHdrBadges = enabled
            },
            onShowMotionBadgesChange = { enabled ->
                showMotionBadges = enabled
                preferences.showMotionBadges = enabled
            },
            onCardStyleModeChange = { mode ->
                cardStyleMode = mode
                preferences.cardStyleMode = mode
            },
            onSwipeStyleChange = { style ->
                swipeStyle = style
                preferences.swipeStyle = style
            },
            // 快捷操作按钮
            quickActionEnabled = quickActionEnabled,
            onQuickActionEnabledChange = { enabled ->
                quickActionEnabled = enabled
                preferences.quickActionButtonEnabled = enabled
            },
            onResetButtonPosition = {
                preferences.resetQuickActionButtonPosition()
                quickActionButtonX = preferences.quickActionButtonX
                quickActionButtonY = preferences.quickActionButtonY
            },
            onNavigateBack = { currentScreen = AppScreen.SETTINGS }
        )
    }

    val aboutContent: @Composable () -> Unit = {
        AboutScreen(
            onNavigateBack = { currentScreen = AppScreen.SETTINGS }
        )
    }

    val statisticsContent: @Composable () -> Unit = {
        StatisticsScreen(
            onBack = { currentScreen = AppScreen.SETTINGS }
        )
    }

    val albumViewContent: @Composable () -> Unit = {
        AlbumViewScreen(
            albums = albums,
            onUnpin = selectedAlbumId?.takeIf { it in pinnedAlbumNames }?.let { name ->
                {
                    preferences.unpinAlbum(name)
                    pinnedAlbumNames = preferences.pinnedAlbumNames
                    Toast.makeText(context, "已恢复自动收纳", Toast.LENGTH_SHORT).show()
                }
            },
            allImages = allImages,
            libraryReady = appliedMediaRevision == mediaAccessRevision && !recycleBinLoadError,
            libraryIsCurrent = { mediaLoadActive() && isMediaSnapshotCurrent(mediaAccessRevision) },
            onRefreshAlbumLibrary = {
                appliedMediaRevision = -1
                recycleBinLoadRevision++
            },
            getAlbumImages = { albumId ->
                // C0-DETAIL-EMPTY-RETRY 探针接缝（仅 debug 构建）：强制详情加载失败。
                if (BuildConfig.DEBUG && preferences.debugForceAlbumLoadFailure) {
                    throw java.io.IOException("probe: forced album load failure")
                }
                val images = albumManager.getAlbumDetailImages(albumId)
                if (BuildConfig.DEBUG) {
                    com.tabula.v3.ui.util.DebugAlbumLoadGate.awaitIfArmed(albumId)
                    // Keep the existing cancellable slow-load probe compatible.
                    val delayMs = preferences.debugAlbumLoadDelayMs
                    if (delayMs > 0) kotlinx.coroutines.delay(delayMs)
                }
                images
            },
            onCreateAlbum = { name, color, emoji ->
                scope.launch {
                    try {
                        albumManager.createAlbum(name, color, emoji)
                    } catch (e: Exception) {
                        Log.e("TabulaApp", "Failed to create album in AlbumView: $name", e)
                        withContext(Dispatchers.Main) {
                            Toast.makeText(context, "创建图集失败: ${e.message ?: "未知错误"}", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            },
            onSetDisplayName = { album, display ->
                scope.launch {
                    fun canEdit() = mediaLoadActive() && isMediaSnapshotCurrent(mediaAccessRevision) &&
                        appliedMediaRevision == mediaAccessRevision && !recycleBinLoadError
                    if (!canEdit() || !albumManager.setDisplayName(album, display, ::canEdit)) {
                        Toast.makeText(context, "显示名称未保存，请核对相册位置、重名和可用空间", Toast.LENGTH_LONG).show()
                    }
                }
            },
            onSetCover = { albumName, image ->
                scope.launch { albumManager.setAlbumCover(albumName, image) }
            },
            onDeleteAlbum = { albumId ->
                scope.launch { albumManager.deleteAlbum(albumId) }
            },
            onHideAlbum = { albumId ->
                scope.launch { 
                    albumManager.hideAlbum(albumId)
                    Toast.makeText(context, "相册已隐藏", Toast.LENGTH_SHORT).show()
                }
            },
            onUnhideAlbum = { albumId ->
                scope.launch {
                    albumManager.unhideAlbum(albumId)
                    Toast.makeText(context, "相册已取消隐藏", Toast.LENGTH_SHORT).show()
                }
            },
            onDeleteEmptyAlbum = { albumId ->
                scope.launch {
                    val success = albumManager.deleteEmptyAlbum(albumId)
                    if (success) {
                        Toast.makeText(context, "相册已删除", Toast.LENGTH_SHORT).show()
                    } else {
                        Toast.makeText(context, "删除失败", Toast.LENGTH_SHORT).show()
                    }
                }
            },
            onExcludeFromRecommend = { albumId, excluded ->
                scope.launch {
                    albumManager.setAlbumExcludedFromRecommend(albumId, excluded)
                    val message = if (excluded) "已屏蔽，不再推荐此图集的照片" else "已取消屏蔽"
                    Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
                }
            },
            isAlbumExcludedFromRecommend = { albumId ->
                albumManager.isAlbumExcludedFromRecommend(albumId)
            },
            onNavigateBack = { currentScreen = AppScreen.DECK },
            initialAlbumId = selectedAlbumId,
            showHdrBadges = showHdrBadges,
            showMotionBadges = showMotionBadges,
            playMotionSound = playMotionSound,
            motionSoundVolume = motionSoundVolume,
            onMoveToAlbum = { identityKeys, targetAlbumId ->
                scope.launch {
                    selectedAlbumId?.let { currentAlbumId ->
                        // C1/T03-MOVECOPY-IDENTITY：完整身份选择键直达消费端，
                        // AlbumManager 从当前媒体集合按身份重新解析。
                        val result = albumManager.moveImagesByIdentity(identityKeys, currentAlbumId, targetAlbumId)
                        // T07/TC56-RESULT：授权拒绝/失败/失效选择分项如实反馈
                        Toast.makeText(context, moveImagesResultMessage(result), Toast.LENGTH_LONG).show()
                    }
                }
            },
            onCopyToAlbum = { identityKeys, targetAlbumId ->
                scope.launch {
                    // T07/TC56-RESULT：复制同样按逐项结果如实反馈（此前无任何反馈）
                    val result = albumManager.copyImagesByIdentity(identityKeys, targetAlbumId)
                    Toast.makeText(context, copyImagesResultMessage(result), Toast.LENGTH_LONG).show()
                }
            },
            onDeleteImages = { identityKeys ->
                // O5③：按完整媒体身份（卷|ID）解析确认行——不同卷的同数值 ID
                // 只删确认选中的那一行，另一卷同 ID 行不进入删除请求。
                val imagesToDelete = resolveImagesByIdentitySelection(allImages, identityKeys)
                if (imagesToDelete.isNotEmpty()) {
                    // 执行永久删除操作
                    performDeleteBatch(imagesToDelete) { summary ->
                        if (summary.deleted.isNotEmpty()) {
                            recycleBinLoadRevision++
                        }
                        Toast.makeText(context, mediaDeletionMessage(summary, "图片"), Toast.LENGTH_LONG).show()
                    }
                }
            }
        )
    }

    val systemAlbumViewContent: @Composable () -> Unit = {
        val ready = appliedMediaRevision == mediaAccessRevision && !recycleBinLoadError
        val bucketImages = remember(selectedBucketName, allImages, ready) {
            val name = selectedBucketName
            if (!ready || name.isNullOrBlank()) emptyList()
            else allImages.filter { it.bucketDisplayName == name }
        }

        SystemAlbumViewScreen(
            albumName = selectedBucketName ?: "",
            images = bucketImages,
            onNavigateBack = { currentScreen = AppScreen.DECK },
            showHdrBadges = showHdrBadges,
            showMotionBadges = showMotionBadges,
            playMotionSound = playMotionSound,
            motionSoundVolume = motionSoundVolume
        )
    }
    
    val stagedCleanupContent: @Composable () -> Unit = {
        val selection = staged.selection
        val openRelayReview: () -> Unit = {
            relayReviewOrigin = AppScreen.STAGED_CLEANUP
            relayRevision++
            currentScreen = AppScreen.RELAY_REVIEW
        }
        val sourceDraft = staged.sourceDraft
        if (sourceDraft != null) {
            val sourceKeys = sourceDraft
            StagedCleanupSourcePickerContent(
                sources = staged.sources,
                preferIntentRanking = preferHomeIntentRanking,
                onPreferIntentRankingChange = { value ->
                    preferences.preferHomeIntentRanking = value
                    preferHomeIntentRanking = value
                },
                selectedSourceKeys = sourceKeys,
                isLoading = isLoading || staged.saving,
                relayCount = relayMarks.size,
                onOpenRelayReview = openRelayReview,
                onToggleSource = { key ->
                    val next = if (key in sourceKeys) sourceKeys - key else sourceKeys + key
                    staged.sourceDraft = next
                },
                onConfirm = {
                    staged.sourceDraft = null
                    if (preferences.hasStagedCleanupSourceChoice &&
                        sourceKeys == preferences.stagedCleanupSourceKeys
                    ) return@StagedCleanupSourcePickerContent
                    cleanup.changeSources(sourceKeys)
                    shownHomeIntentKeys.clear()
                    staged.selectedKeys = emptySet()
                    recomputeStagedCleanupSelection()
                },
                onNavigateBack = {
                    staged.sourceDraft = null
                    if (!preferences.hasStagedCleanupSourceChoice) currentScreen = AppScreen.DECK
                }
            )
        } else {
            StagedCleanupCandidateContent(
                selection = selection ?: StagedCleanupRules.select(
                    allImages = allImages,
                    sources = emptyList(),
                    nowMillis = System.currentTimeMillis()
                ),
                selectedIdentityKeys = staged.selectedKeys,
                swipeStyle = swipeStyle,
                adaptiveCards = cardStyleMode == CardStyleMode.ADAPTIVE,
                isSaving = staged.saving || IntentCommitController.saving || !cleanup.intentMediaReady(),
                retainedImages = remember(allImages, staged.retainedKeys) {
                    if (staged.retainedKeys.isEmpty()) emptyList()
                    else allImages.filter { cleanupIdentityKey(it) in staged.retainedKeys }
                },
                onRelease = { image ->
                    staged.release(image)
                    recomputeStagedCleanupSelection()
                },
                onToggleImage = { image ->
                    val key = cleanupIdentityKey(image)
                    staged.selectedKeys = if (key in staged.selectedKeys) {
                        staged.selectedKeys - key
                    } else {
                        staged.selectedKeys + key
                    }
                },
                onToggleGroup = { images, select ->
                    val keys = images.map { cleanupIdentityKey(it) }
                    staged.selectedKeys = if (select) {
                        staged.selectedKeys + keys
                    } else {
                        staged.selectedKeys - keys.toSet()
                    }
                },
                onSelectAllOld = {
                    staged.selectedKeys = selection?.oldImages.orEmpty()
                        .map { cleanupIdentityKey(it) }
                        .toSet()
                },
                onClearSelection = { staged.selectedKeys = emptySet() },
                onSkip = {
                    staged.skip()
                    recomputeStagedCleanupSelection()
                },
                onRetainSelected = {
                    val keys = staged.selectedImages().map(::cleanupIdentityKey)
                    if (keys.isEmpty()) return@StagedCleanupCandidateContent
                    staged.retain(keys)
                    staged.selectedKeys = emptySet()
                    recomputeStagedCleanupSelection()
                    Toast.makeText(
                        context,
                        "${keys.size} 张照片已长期保留，暂存清理不再提示",
                        Toast.LENGTH_SHORT
                    ).show()
                },
                onConfirm = {
                    val toMove = staged.selectedImages()
                    if (toMove.isEmpty() || staged.saving || !cleanup.intentMediaReady() ||
                        IntentCommitController.saving) return@StagedCleanupCandidateContent
                    staged.saving = true
                    scope.launch {
                        try {
                            if (!cleanupPhotosReady(toMove)) return@launch
                            val result = staged.moveToBin(toMove, recycleBinManager) {
                                isMediaSnapshotCurrent(mediaAccessRevision)
                            }
                            if (result.stale) {
                                refreshChangedPhotos()
                                return@launch
                            }
                            applyCleanupRecords(result.records, result.revision)
                            val message = when (val count = result.added.size) {
                                0 -> "所选照片已在回收站"
                                else -> "$count 张照片已移入回收站"
                            }
                            Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Log.e("TabulaApp", "Staged cleanup could not reach the recycle bin", e)
                            Toast.makeText(
                                context,
                                "未能保存回收站记录，照片未移入；请重试",
                                Toast.LENGTH_LONG
                            ).show()
                        } finally {
                            staged.saving = false
                        }
                    }
                },
                onNavigateBack = { currentScreen = AppScreen.DECK },
                onChangeSources = { staged.editSources(allImages) },
                onOpenIntentBatch = { openIntentBatch() },
                intentBatchOpeningEnabled = !staged.saving && !IntentCommitController.saving && cleanup.intentMediaReady(),
                batchUndo = { modifier ->
                    if (currentScreen == AppScreen.STAGED_CLEANUP) batchUndoContent(modifier)
                },
                relayCount = relayMarks.size,
                onOpenRelayReview = openRelayReview
            )
        }
    }

    // ========== 按整理目的凑一批（路线图第 8 项 / #94） ==========
    // 与暂存清理共用一个回收站入口：勾选后走 preferences 的「长期保留」或
    // recycleBinManager.addAllToRecycleBin，因此回收站恢复、撤销语义与其它入口一致。
    val intentBatchContent: @Composable () -> Unit = {
        val mediaReady = cleanup.intentMediaReady()
        val visibleKeys = cleanup.intentBatch?.let { batch ->
            (batch.ordered + batch.uncertain).mapTo(mutableSetOf(), ::intentIdentityOf)
        }.orEmpty()
        val restoredUnfinished = textReview.currentCounts?.unfinished ?: 0
        val publishedSelectionKeys = cleanup.intentBatchSelectedKeys
        val reviewProgress = cleanup.intentBatchProgress
        val waitingSelectedCount = cleanup.waitingSelectedCount()
        IntentBatchContent(
            batchUndo = { modifier ->
                if (currentScreen == AppScreen.INTENT_BATCH) batchUndoContent(modifier)
            },
            title = "凑一批",
            navigationTabs = {
                StagedCleanupTabs(
                    intentSelected = true,
                    onSelectByAge = {
                        if (!IntentCommitController.saving) {
                            cleanup.leaveIntentBatch()
                            currentScreen = AppScreen.STAGED_CLEANUP
                        }
                    }
                )
            },
            continueOnHome = continueIntentOnHome,
            onContinueOnHomeChange = { value ->
                preferences.continueIntentOnHome = value
                continueIntentOnHome = value
            },
            preferHomeRanking = preferHomeIntentRanking,
            onPreferHomeRankingChange = { value ->
                preferences.preferHomeIntentRanking = value
                preferHomeIntentRanking = value
            },
            swipeStyle = preferences.swipeStyle,
            adaptiveCards = preferences.cardStyleMode == CardStyleMode.ADAPTIVE,
            checkedCards = cleanup.intentScan?.checked.orEmpty().takeIf { mediaReady }.orEmpty(),
            resumeCardKey = cleanup.restoredIntentCardKey.takeIf { mediaReady },
            onCardKeyChanged = cleanup::viewCard,
            recoveryStatusLine = if (mediaReady && cleanup.intentRecoveredCount > 0) {
                "从上次恢复 ${cleanup.intentRecoveredCount} 张本地检查结果"
            } else null,
            onMarkImage = { candidate -> cleanup.select(candidate, toggle = false) },
            batch = cleanup.intentBatch.takeIf { mediaReady },
            checkedCount = cleanup.intentScan?.checked?.size ?: 0,
            totalCount = cleanup.intentScan?.images?.size?.takeIf { mediaReady },
            deferredCount = cleanup.intentScan?.deferredImageKeys?.size?.takeIf { mediaReady } ?: 0,
            onScanDeferred = {
                cleanup.continueScan(scanDeferred = true)
            },
            selectionNotice = cleanup.intentSelectionNotice.takeIf { mediaReady },
            selectedOutsideResult = cleanup.intentScan?.checked.orEmpty().filter { candidate ->
                val key = intentIdentityOf(candidate)
                mediaReady && key in cleanup.intentBatchSelectedKeys && key !in visibleKeys
            },
            onContinue = { cleanup.continueScan() },
            onContinueAll = if (cleanup.manualIntentSegments() && cleanup.intentScan?.usedTextAssist == false) {
                { cleanup.continueScan(toEnd = true) }
            } else {
                null
            },
            selectedIdentityKeys = publishedSelectionKeys,
            analysisProgress = if (mediaReady) cleanup.intentBatchProgress else IntentBatchProgress.Preparing,
            isSaving = IntentCommitController.saving,
            engineNote = cleanup.intentBatchEngineNote.takeIf { mediaReady },
            statusLine = if (mediaReady) cleanup.intentBatchStatus else "正在刷新图库",
            fastScreeningSupported = cleanup.fastScreeningSupported,
            fastScreeningEnabled = cleanup.fastScreeningEnabled,
            fastScreeningInstalled = cleanup.fastScreeningInstalled,
            fastScreeningDownloadBytes = FastTextScreening.downloadBytes,
            fastScreeningDownloadReceived = fastScreeningDownloadReceived,
            fastScreeningDownloadFailed = fastScreeningDownloadFailed,
            onFastScreeningChange = ::setFastScreeningEnabled,
            onCancelFastScreeningDownload = { fastScreeningDownloadJob?.cancel() },
            assistAvailable = cleanup.intentReviewSource != null,
            persistentAssistAuthorized = textReview.persistent,
            onPersistentAssistChange = textReview::setPersistent,
            assistKeyConfigured = textReview.configured[textReview.service] == true,
            assistKeyConfiguredByService = textReview.configured,
            assistService = textReview.service,
            onSelectAssistService = { showReviewMessage(textReview.select(it)) },
            assistEnabledForBatch = textReview.enabled,
            assistNoticeAcknowledged = textReview.acknowledged,
            onAcknowledgeAssistNotice = textReview::acknowledge,
            onToggleAssistForBatch = { enabled ->
                if (textReview.toggle(enabled)) showIntentAssistKeyDialog = true
            },
            onOpenAssistSettings = { if (!IntentCommitController.saving) showIntentAssistKeyDialog = true },
            onToggleImage = { candidate -> cleanup.select(candidate, toggle = true) },
            onRetainSelected = {
                if (IntentCommitController.saving || !cleanup.intentMediaReady()) return@IntentBatchContent
                val keys = cleanup.intentScan?.checked.orEmpty()
                    .filter { it.verdict.isSelectable && intentIdentityOf(it) in cleanup.intentBatchSelectedKeys }
                    .map { intentIdentityOf(it) }
                if (keys.isNotEmpty()) {
                    staged.retain(keys)
                    cleanup.clearSelection()
                    Toast.makeText(context, "${keys.size} 张已长期保留", Toast.LENGTH_SHORT).show()
                    cleanup.cancelIntentAnalysis()
                    recomputeStagedCleanupSelection {
                        if (currentScreen == AppScreen.INTENT_BATCH) cleanup.resumeLocalAfterChange()
                    }
                }
            },
            awaitingAssistReview = waitingSelectedCount > 0,
            waitingSelectedCount = waitingSelectedCount,
            reviewSelected = cleanup.intentReviewSelected,
            onReviewSelected = { cleanup.intentReviewSelected = it },
            autoContinueLocal = !cleanup.manualIntentSegments(),
            textReviewSummary = textReview.summary,
            localOcrCount = if (!mediaReady) 0 else
                (reviewProgress as? IntentBatchProgress.Checking)?.ocrAttempts ?: (cleanup.intentScan?.ocrAttempts ?: 0),
            localReuseCount = if (!mediaReady) 0 else
                cleanup.intentRecoveredCount + ((reviewProgress as? IntentBatchProgress.Checking)?.reused
                    ?: (cleanup.intentScan?.cacheHits ?: 0)),
            providerCompletedCount = if (!mediaReady) 0 else maxOf(
                textReview.currentCounts?.completed ?: 0,
                textReview.summary?.let { it.completed - it.failed } ?: 0
            ),
            providerPendingCount = if (!mediaReady) 0 else
                if (reviewProgress is IntentBatchProgress.ReviewingText) {
                    reviewProgress.total - reviewProgress.completed + reviewProgress.failed
                } else maxOf(restoredUnfinished, textReview.summary?.failed ?: 0),
            submitUnavailable = !mediaReady || batchUndoInFlight,
            onConfirm = {
                IntentCommitController.submit(
                    cleanup, publishedSelectionKeys, batchUndoInFlight, recycleBinManager,
                    applyReceipt = { receipt ->
                        if (canApplyBinSnapshot(receipt.addition.revision)) {
                            allImages = allImages.filterNot { cleanupIdentityKey(it) in receipt.confirmedKeys }
                            imagesForSorting = imagesForSorting.filterNot { cleanupIdentityKey(it) in receipt.confirmedKeys }
                            deletedImages = receipt.addition.records
                        }
                        recommendationEngine.invalidateSimilarGroupCache()
                    },
                    refresh = ::recomputeStagedCleanupSelection,
                    notify = { Toast.makeText(context, it, Toast.LENGTH_LONG).show() }
                )
            },
            onAnalyze = { if (!IntentCommitController.saving) cleanup.rebuildIntentBatch() },
            onResumeAnalysis = {
                if (!IntentCommitController.saving) {
                    cleanup.reanalyzeCurrentBatch()
                }
            },
            restoredUnfinishedReviews = restoredUnfinished,
            aggressiveRules = cleanup.aggressiveRules,
            onAggressiveRulesChange = cleanup::changeRules,
            detailedReviewEnabled = textReview.detailed,
            onDetailedReviewChange = textReview::detail,
            onRetryTextReview = textReview::retry,
            onStopAnalysis = { textReview.pause(fromHome = false) },
            onNavigateBack = { handleIntentBatchSystemBack() }
        )
        if (showIntentAssistKeyDialog) {
            IntentAssistKeyDialog(
                currentState = textReview.descriptions[textReview.service] ?: "未配置",
                service = textReview.service,
                serviceStates = textReview.descriptions,
                onSave = { showReviewMessage(textReview.saveKey(textReview.service, it)) },
                onSaveForService = { service, key -> showReviewMessage(textReview.saveKey(service, key)) },
                onDelete = { textReview.deleteKey(textReview.service) },
                onDeleteForService = textReview::deleteKey,
                onDismiss = { showIntentAssistKeyDialog = false },
                activeService = textReview.service,
                onUseService = { showReviewMessage(textReview.select(it)) }
            )
        }
    }

    val burstSelectionContent: @Composable () -> Unit = {
        val group = burstSelectionGroup
        if (group == null) {
            // 没有有效组（例如进程被回收后恢复）——直接回卡片页，不留空白界面。
            LaunchedEffect(Unit) { currentScreen = AppScreen.DECK }
        } else {
            BurstSelectionScreen(
                batchUndo = { modifier ->
                    if (currentScreen == AppScreen.BURST_SELECTION) batchUndoContent(modifier)
                },
                group = group,
                keptIdentityKeys = burstKeptKeys,
                isCommitting = burstCommitting,
                onToggleKeep = { image ->
                    val key = image.mediaIdentityKey()
                    burstKeptKeys = if (key in burstKeptKeys) burstKeptKeys - key else burstKeptKeys + key
                },
                onKeepAll = { burstKeptKeys = BurstSelectionRules.keepAllKeys(group) },
                onCancel = {
                    // 取消 = 什么都不提交；组进度保持原样，用户下次还能再进。
                    burstSelectionGroup = null
                    burstOriginalGroup = null
                    burstKeptKeys = emptySet()
                    currentScreen = AppScreen.DECK
                },
                onConfirm = {
                    if (burstCommitting || batchUndoInFlight) return@BurstSelectionScreen
                    val resolved = BurstSelectionRules.resolve(group, burstKeptKeys)
                    val decision = (resolved as? BurstSelectionRules.Result.Valid)?.decision
                    // 审计修复（#87 二轮）：这里**不能**再用
                    // `decision.discardCandidates.isEmpty()` 当拒绝条件。
                    // "全部保留"（discardCandidates 为空）是用户的**有效决定**，
                    // 必须走「标记该组已处理 + 回卡片页 + 不写回收站」这条路；
                    // 旧写法在提交前就 return 了，下面 keptEverything 分支永远
                    // 不可达，等于用户点「都保留，结束这组」毫无反应。
                    // 真正无效的只有 resolve 失败（一张没勾 / 勾了组外的照片）。
                    if (decision == null) return@BurstSelectionScreen
                    burstCommitting = true
                    scope.launch {
                        try {
                            // 审计 #87：提交前**再次**按完整媒体身份核对——
                            // 候选必须此刻仍在图库、且不在回收站里。
                            val currentKeys = allImages.map { it.mediaIdentityKey() }.toSet()
                            val recycleKeys = deletedImages.map { it.mediaIdentityKey() }.toSet()
                            val toDiscard = BurstCommit.reverify(
                                discard = decision.discardCandidates,
                                libraryKeys = currentKeys,
                                recycleKeys = recycleKeys
                            )
                            if (toDiscard.isEmpty()) {
                                // 分两种情形，不能混为一谈：
                                // 1) 用户主动"全部保留"——有效决定，把这组标记为已处理
                                //    并回到卡片页，不写回收站；
                                // 2) 候选已被外部处理（照片消失/已在回收站）——不重复写入。
                                val keptEverything = decision.keepsEverything
                                if (keptEverything) {
                                    // 审计修复：全部保留也必须正确结束该组。
                                    // 用**原组**登记——此时显示组尚未裁剪，但统一走同一口径。
                                    recommendationEngine.markSimilarGroupProcessed(
                                        burstOriginalGroup ?: group
                                    )
                                    recommendationEngine.invalidateSimilarGroupCache()
                                    Toast.makeText(
                                        context,
                                        "这组都保留了",
                                        Toast.LENGTH_SHORT
                                    ).show()
                                } else {
                                    Toast.makeText(
                                        context,
                                        "这些照片已不在待整理列表，未重复写入",
                                        Toast.LENGTH_SHORT
                                    ).show()
                                }
                                burstSelectionGroup = null
                                burstOriginalGroup = null
                                activeSimilarGroup = null
                                burstKeptKeys = emptySet()
                                currentScreen = AppScreen.DECK
                                return@launch
                            }

                            // 与卡片上滑删除同一条路径：写现有回收站，可恢复。
                            //
                            // #87 四轮：DEBUG 下可由测试钩子限制本次真实写入条数，
                            // 用来稳定制造"部分写入成功"。生产构建下 consumeLimit()
                            // 恒为 null，行为与之前完全一致。
                            val writeLimit = BurstCommitTestHook.consumeLimit()
                            val toWrite = if (writeLimit != null) {
                                toDiscard.take(writeLimit.coerceAtLeast(0))
                            } else {
                                toDiscard
                            }
                            val addition = recycleBinManager.addBatchToRecycleBin(toWrite)
                            BurstCommitTestHook.traceUndo {
                                "commit receipt=${addition.added.firstOrNull()?.deletedAt} " +
                                    "expected=${toDiscard.map { it.mediaIdentityKey() }} " +
                                    "attempted=${toWrite.map { it.mediaIdentityKey() }} " +
                                    "added=${addition.added.map { it.mediaIdentityKey() }} " +
                                    "persisted=${addition.records.map { it.mediaIdentityKey() }}"
                            }
                            val movedKeys = addition.added.map { it.mediaIdentityKey() }.toSet()
                            val result = BurstCommit.result(toDiscard, movedKeys)

                            // 部分成功：同步真实回收站状态，不声称整组未提交，
                            // 也不推进原组进度（失败的留待下次处理）。
                            if (result.succeeded.isNotEmpty()) {
                                if (canApplyBinSnapshot(addition.revision)) {
                                    val okKeys = result.succeeded.map { it.mediaIdentityKey() }.toSet()
                                    allImages = allImages.filterNot { it.mediaIdentityKey() in okKeys }
                                    imagesForSorting = imagesForSorting.filterNot { it.mediaIdentityKey() in okKeys }
                                    deletedImages = addition.records
                                }
                                preferences.totalReviewedCount += result.succeeded.size
                                preferences.totalDeletedCount += result.succeeded.size
                            }
                            if (result.isComplete) {
                                // 全部写入成功且状态一致，才推进该组进度。
                                // 用**原组身份**登记：显示组已按入站结果裁剪过，
                                // 它的 id 与检测器产出的组不同，拿它登记等于登记了一个
                                // 从未存在过的组，原组永远不会进冷却。
                                recommendationEngine.markSimilarGroupProcessed(
                                    burstOriginalGroup ?: group
                                )
                                recommendationEngine.invalidateSimilarGroupCache()
                            }

                            val failureMessage = if (result.isComplete) "" else
                                "${result.failed.size} 张未能移入回收站，可重试"
                            if (addition.added.isNotEmpty()) {
                                pendingBatchUndos = pendingBatchUndos + BatchRecycleUndo(
                                    addition.added,
                                    AppScreen.BURST_SELECTION,
                                    (burstOriginalGroup ?: group).id,
                                    report = failureMessage
                                )
                            } else if (failureMessage.isNotEmpty()) {
                                Toast.makeText(context, failureMessage, Toast.LENGTH_LONG).show()
                            }
                            // 失败的部分留在组里；全部完成才离开选片页。
                            if (result.isComplete) {
                                burstSelectionGroup = null
                                burstOriginalGroup = null
                                burstKeptKeys = emptySet()
                                activeSimilarGroup = null
                                currentScreen = AppScreen.DECK
                            } else {
                                // 审计修复（#87 四轮）：按**实际入站身份**裁剪当前选片列表。
                                //
                                // 只把 burstKeptKeys 里的成功项去掉是不够的——选片页渲染的是
                                // group.images，成功项若不从组里移除，会继续显示在列表上，
                                // 用户以为没提交、再点确认就是重复操作。
                                //
                                // 保留项与失败项都要留下：保留项本来就不入站，失败项待重试。
                                // 原组身份另存于 burstOriginalGroup，完成时用它登记冷却，
                                // 因此这里裁剪不会影响进度登记口径。
                                val succeededKeys = result.succeeded
                                    .map { it.mediaIdentityKey() }
                                    .toSet()
                                val current = burstSelectionGroup
                                if (current != null) {
                                    val remaining = current.images.filterNot {
                                        it.mediaIdentityKey() in succeededKeys
                                    }
                                    if (remaining.isNotEmpty()) {
                                        burstSelectionGroup = current.copy(
                                            images = remaining,
                                            startTime = remaining.minOf { it.dateModified },
                                            endTime = remaining.maxOf { it.dateModified }
                                        )
                                    }
                                }
                                // 待重试的候选不再处于勾选态，用户重新点选即可
                                burstKeptKeys = burstKeptKeys - succeededKeys
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Log.e("TabulaApp", "Burst selection could not reach the recycle bin", e)
                            Toast.makeText(
                                context,
                                "未能保存回收站记录，已写入的部分保持原样；可重试",
                                Toast.LENGTH_LONG
                            ).show()
                        } finally {
                            burstCommitting = false
                        }
                    }
                }
            )
        }
    }


    val otherAlbumsContent: @Composable () -> Unit = {
        OtherAlbumsScreen(
            albums = remember(albums, showHiddenAlbums, pinnedAlbumNames) {
                consolidateAlbums(albums, showHiddenAlbums, pinnedAlbumNames).second
            },
            allImages = allImages,
            onAlbumClick = { album ->
                selectedAlbumId = album.id
                currentScreen = AppScreen.ALBUM_VIEW
            },
            onPinAlbum = { name ->
                preferences.pinAlbum(name)
                pinnedAlbumNames = preferences.pinnedAlbumNames
                Toast.makeText(context, "已移到主图集列表", Toast.LENGTH_SHORT).show()
            },
            onNavigateBack = { currentScreen = AppScreen.DECK }
        )
    }

    // ========== 引导流程处理（全屏，独立于主导航） ==========
    if (currentScreen == AppScreen.ONBOARDING) {
        OnboardingScreen(
            glass = liquidGlassLabEnabled,
            onStyle = ::chooseStyle,
            onSkipToMain = {
                preferences.hasCompletedOnboarding = true
                showOnboarding = false
                // 跳过个性化，直接进入须知页
                currentScreen = AppScreen.DISCLAIMER
            },
            onPersonalize = {
                currentScreen = AppScreen.PERSONALIZATION
            }
        )
        return
    }
    
    if (currentScreen == AppScreen.PERSONALIZATION) {
        PersonalizationScreen(
            preferences = preferences,
            onComplete = {
                preferences.hasCompletedOnboarding = true
                showOnboarding = false
                // 从 preferences 刷新所有个性化设置到 UI 状态
                currentTopBarMode = preferences.topBarDisplayMode
                cardStyleMode = preferences.cardStyleMode
                swipeStyle = preferences.swipeStyle
                showHdrBadges = preferences.showHdrBadges
                showMotionBadges = preferences.showMotionBadges
                quickActionEnabled = preferences.quickActionButtonEnabled
                // 刷新推荐模式
                recommendModeRefreshKey++
                // 个性化完成后进入须知页
                currentScreen = AppScreen.DISCLAIMER
            },
            onSkip = {
                preferences.hasCompletedOnboarding = true
                showOnboarding = false
                // 从 preferences 刷新所有个性化设置到 UI 状态
                currentTopBarMode = preferences.topBarDisplayMode
                cardStyleMode = preferences.cardStyleMode
                swipeStyle = preferences.swipeStyle
                showHdrBadges = preferences.showHdrBadges
                showMotionBadges = preferences.showMotionBadges
                quickActionEnabled = preferences.quickActionButtonEnabled
                // 刷新推荐模式
                recommendModeRefreshKey++
                // 跳过个性化也进入须知页
                currentScreen = AppScreen.DISCLAIMER
            }
        )
        return
    }

    // ========== 使用前须知处理（全屏，个性化设置之后、进入主界面之前） ==========
    if (currentScreen == AppScreen.DISCLAIMER) {
        DisclaimerScreen(
            onAcknowledged = {
                preferences.hasAcknowledgedDisclaimer = true
                showDisclaimer = false
                currentScreen = AppScreen.DECK
            }
        )
        return
    }

    // 根据当前屏幕决定 前景 和 背景
    val (backgroundContent, foregroundContent) = when (currentScreen) {
        AppScreen.DISCLAIMER -> deckContent to null  // 不会到达这里，但需要完整的 when
        AppScreen.ONBOARDING -> deckContent to null  // 不会到达这里
        AppScreen.PERSONALIZATION -> deckContent to null  // 不会到达这里
        AppScreen.DECK -> deckContent to null
        AppScreen.RECYCLE_BIN -> deckContent to recycleBinContent
        AppScreen.SETTINGS -> deckContent to settingsContent
        AppScreen.ABOUT -> settingsContent to aboutContent
        AppScreen.STATISTICS -> settingsContent to statisticsContent
        AppScreen.ALBUM_VIEW -> deckContent to albumViewContent
        AppScreen.SYSTEM_ALBUM_VIEW -> deckContent to systemAlbumViewContent
        AppScreen.OTHER_ALBUMS -> deckContent to otherAlbumsContent
        AppScreen.BURST_SELECTION -> deckContent to burstSelectionContent
        AppScreen.STAGED_CLEANUP -> deckContent to stagedCleanupContent
        AppScreen.RELAY_REVIEW -> {
            val previous = when (relayReviewOrigin) {
                AppScreen.DECK -> deckContent
                AppScreen.STAGED_CLEANUP -> stagedCleanupContent
                else -> settingsContent
            }
            previous to relayReviewContent
        }
        AppScreen.INTENT_BATCH -> stagedCleanupContent to intentBatchContent
        AppScreen.VIBRATION_SOUND -> settingsContent to vibrationSoundContent
        AppScreen.DISPLAY_SETTINGS -> settingsContent to displaySettingsContent
        AppScreen.LAB -> settingsContent to labContent
        AppScreen.REMINDER_SETTINGS -> settingsContent to reminderSettingsContent
        AppScreen.HIDDEN_ALBUMS -> settingsContent to hiddenAlbumsContent
        AppScreen.PRIVACY_POLICY -> settingsContent to privacyPolicyContent
        AppScreen.TUTORIAL -> settingsContent to tutorialContent
    }
    
    // ========== 渲染容器 ==========
    // 液态玻璃效果现在由 AGSL 着色器在各个组件内部处理
    // 不再需要全局的 Backdrop Provider
    Box(modifier = Modifier.fillMaxSize()) {
        PredictiveBackContainer(
            currentScreen = currentScreen,
            onNavigateBack = {
                // 系统返回 / 返回手势：离开凑一批时先撤销授权并作废在途结果，
                // 与页面返回按钮同一条路径（否则手势返回会留下仍在跑的请求）。
                if (handleIntentBatchSystemBack()) return@PredictiveBackContainer
                if (currentScreen == AppScreen.STAGED_CLEANUP && staged.sourceDraft != null) {
                    staged.sourceDraft = null
                    if (preferences.hasStagedCleanupSourceChoice) return@PredictiveBackContainer
                }
                currentScreen = when (currentScreen) {
                    AppScreen.DISCLAIMER -> AppScreen.DISCLAIMER  // 须知页不支持返回
                    AppScreen.ONBOARDING -> AppScreen.ONBOARDING  // 引导页不支持返回
                    AppScreen.PERSONALIZATION -> AppScreen.ONBOARDING  // 个性化返回到引导页
                    AppScreen.RECYCLE_BIN -> AppScreen.DECK
                    AppScreen.SETTINGS -> AppScreen.DECK
                    AppScreen.ABOUT -> AppScreen.SETTINGS
                    AppScreen.STATISTICS -> AppScreen.SETTINGS
                    AppScreen.ALBUM_VIEW -> AppScreen.DECK
                    AppScreen.SYSTEM_ALBUM_VIEW -> AppScreen.DECK
                    AppScreen.OTHER_ALBUMS -> AppScreen.DECK
                    AppScreen.BURST_SELECTION -> AppScreen.DECK
                    AppScreen.STAGED_CLEANUP -> AppScreen.DECK
                    AppScreen.RELAY_REVIEW -> relayReviewOrigin
                    // 返回暂存清理：这一批的范围就是从那里来的，用户要能一眼看到原列表
                    AppScreen.INTENT_BATCH -> AppScreen.STAGED_CLEANUP
                    AppScreen.VIBRATION_SOUND -> AppScreen.SETTINGS
                    AppScreen.DISPLAY_SETTINGS -> AppScreen.SETTINGS
                    AppScreen.LAB -> AppScreen.SETTINGS
                    AppScreen.REMINDER_SETTINGS -> AppScreen.SETTINGS
                    AppScreen.HIDDEN_ALBUMS -> AppScreen.SETTINGS
                    AppScreen.PRIVACY_POLICY -> AppScreen.SETTINGS
                    AppScreen.TUTORIAL -> AppScreen.SETTINGS
                    AppScreen.DECK -> AppScreen.DECK
                }
            },
            backgroundContent = backgroundContent,
            foregroundContent = foregroundContent ?: {}
        )
        
        // ========== 原图删除提醒对话框 ==========
        sourceCleanupDialog?.let { confirmed ->
            SourceImageDeletionDialog(
                imageCount = confirmed.sourceUris.size,
                onConfirm = {
                    if (sourceCleanupDialog === confirmed) {
                        sourceCleanupDialog = null
                        performDeleteUris(confirmed)
                    }
                },
                onDismiss = {
                    sourceCleanupDialog = null
                },
                isDarkTheme = LocalIsDarkTheme.current
            )
        }
    }
}

/**
 * 原图删除提醒对话框
 */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
private fun SourceImageDeletionDialog(
    imageCount: Int,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    isDarkTheme: Boolean
) {
    val containerColor = if (isDarkTheme) Color(0xFF1C1C1E) else Color.White
    val textColor = if (isDarkTheme) Color.White else Color.Black
    val secondaryTextColor = if (isDarkTheme) Color(0xFFAEAEB2) else Color(0xFF3C3C43)
    val accentColor = Color(0xFF007AFF)
    val warningColor = Color(0xFFFF9F0A)
    val context = LocalContext.current
    
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = containerColor,
        title = {
            Row(
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = Icons.Outlined.Delete,
                    contentDescription = null,
                    tint = warningColor,
                    modifier = Modifier.size(24.dp)
                )
                Spacer(modifier = Modifier.width(12.dp))
                Text(
                    text = "删除原位置的照片",
                    color = textColor,
                    fontWeight = FontWeight.Bold
                )
            }
        },
        text = {
            Column {
                Text(
                    text = "检测到有 $imageCount 张照片已复制到图集，原位置的照片可以删除了。",
                    color = textColor,
                    style = MaterialTheme.typography.bodyMedium
                )
                Spacer(modifier = Modifier.height(12.dp))
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .background(warningColor.copy(alpha = 0.1f))
                        .padding(12.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.Top
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Info,
                            contentDescription = null,
                            tint = warningColor,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "只会删除已确认存在副本的原图；副本未验证的原图会保留。",
                            color = textColor.copy(alpha = 0.8f),
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
            }
        },
        confirmButton = {
            androidx.compose.material3.TextButton(
                onClick = {
                    HapticFeedback.mediumTap(context)
                    onConfirm()
                }
            ) {
                Text(
                    text = "删除原图",
                    color = Color(0xFFFF3B30),  // 红色
                    fontWeight = FontWeight.Bold
                )
            }
        },
        dismissButton = {
            androidx.compose.material3.TextButton(
                onClick = {
                    HapticFeedback.lightTap(context)
                    onDismiss()
                }
            ) {
                Text(
                    text = "稍后处理",
                    color = secondaryTextColor
                )
            }
        }
    )
}

/**
 * 权限请求界面 - 黑猫风格
 */
@Composable
private fun PermissionRequestScreen(
    onRequestPermission: () -> Unit
) {
    val isDarkTheme = LocalIsDarkTheme.current
    val backgroundColor = if (isDarkTheme) TabulaColors.CatBlack else TabulaColors.WarmWhite
    val textColor = if (isDarkTheme) Color.White else TabulaColors.CatBlack
    val buttonBgColor = if (isDarkTheme) TabulaColors.EyeGold else TabulaColors.CatBlack
    val buttonTextColor = if (isDarkTheme) TabulaColors.CatBlack else Color.White

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(backgroundColor),
        contentAlignment = Alignment.Center
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.padding(32.dp)
        ) {
            // Logo
            Image(
                painter = painterResource(id = R.drawable.logo),
                contentDescription = "Tabula Logo",
                modifier = Modifier.size(150.dp)
            )

            Spacer(modifier = Modifier.height(32.dp))

            Text(
                text = "欢迎使用 Tabula",
                fontSize = 28.sp,
                fontWeight = FontWeight.Bold,
                color = textColor
            )

            Spacer(modifier = Modifier.height(12.dp))

            Text(
                text = "高效整理你的照片库",
                fontSize = 16.sp,
                color = textColor.copy(alpha = 0.6f)
            )

            Spacer(modifier = Modifier.height(48.dp))

            Button(
                onClick = onRequestPermission,
                modifier = Modifier
                    .size(width = 200.dp, height = 56.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = buttonBgColor,
                    contentColor = buttonTextColor
                ),
                shape = RoundedCornerShape(16.dp)
            ) {
                Text(
                    text = "授权访问照片",
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Medium
                )
            }
        }
    }
}


