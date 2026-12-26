package com.tabula.v3.ui.components

import android.graphics.Bitmap
import android.os.Build
import android.view.Window
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.activity.findViewTreeOnBackPressedDispatcherOwner
import androidx.annotation.RequiresApi
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.foundation.layout.heightIn
import androidx.compose.ui.layout.layout
import androidx.compose.foundation.Image
import coil.compose.rememberAsyncImagePainter
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.dismiss
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import coil.size.Precision
import coil.size.Size
import com.tabula.v3.R
import com.tabula.v3.BuildConfig
import com.tabula.v3.data.model.Album
import com.tabula.v3.data.model.ImageFile
import com.tabula.v3.data.repository.mediaIdentityKey
import com.tabula.v3.data.repository.resolveCoverRow
import com.tabula.v3.ui.util.gridThumbnailCacheKey

import com.tabula.v3.ui.theme.LocalIsDarkTheme
import com.tabula.v3.ui.util.HapticFeedback
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 图集选择弹层
 *
 * 使用 ModalBottomSheet 实现，支持下拉关闭。
 * 显示竖向滚动的图集列表，每个图集显示：
 * - 缩略图（封面）
 * - 图集名称
 * - 图集路径（用于区分同名图集）
 * - 图片数量
 *
 * @param albums 图集列表
 * @param allImages 所有图片（用于获取封面）
 * @param onAlbumSelected 选中图集回调
 * @param onCreateNewAlbum 新建图集回调
 * @param onDismiss 关闭弹层回调
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AlbumSelectionSheet(
    albums: List<Album>,
    allImages: List<ImageFile>,
    onAlbumSelected: (Album) -> Unit,
    onCreateNewAlbum: () -> Unit,
    onDismiss: () -> Unit,
    // 路线图 #83 第 3 项：最近成功归档过的图集，置顶一排，沿用原归档操作。
    // 传空列表或省略时不显示该区块，弹层行为与改动前完全一致。
    recentAlbums: List<Album> = emptyList(),
    deckPhoto: ArchiveDeckPhoto? = null
) {
    val context = LocalContext.current
    val isDarkTheme = LocalIsDarkTheme.current
    var searching by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    // A landscape IME can leave less height than the normal heading and field.
    // Decide once from the window configuration, not on every keyboard frame.
    val window = LocalConfiguration.current
    val compactSearch = searching && (window.screenHeightDp < 500 || window.screenWidthDp > window.screenHeightDp)
    val stopSearching = {
        searching = false
        query = ""
    }
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true) { target ->
        // Keep a drag or scrim tap from dropping an active search.
        target != SheetValue.Hidden || !searching
    }
    
    val glassEnabled = LocalLiquidGlassEnabled.current && Build.VERSION.SDK_INT >= 35

    // 颜色配置
    val backgroundColor = if (isDarkTheme) Color(0xFF1C1C1E) else Color.White
    val textColor = if (isDarkTheme) Color.White else Color(0xFF1C1C1E)
    val secondaryTextColor = when {
        glassEnabled && isDarkTheme -> Color(0xFFE2E2E6)
        glassEnabled -> Color(0xFF36363A)
        isDarkTheme -> Color(0xFFADADB3)
        else -> Color(0xFF616166)
    }
    val dividerColor = (if (isDarkTheme) Color(0xFF38383A) else Color(0xFFE5E5EA))
        .copy(alpha = if (glassEnabled) 0.55f else 1f)
    
    val nameCounts = remember(albums) { albums.groupingBy { it.name }.eachCount() }

    // 图片映射
    // C1/T03-COVER：多值映射——跨卷同 ID 行不折叠。
    val imageMap = remember(allImages) { allImages.groupBy { it.id } }
    
    val plainHandle: @Composable () -> Unit = {
        Box(
            Modifier.padding(vertical = 12.dp)
                .size(width = 36.dp, height = 4.dp)
                .background(
                    if (isDarkTheme) Color.White.copy(.3f) else Color.Black.copy(.2f),
                    RoundedCornerShape(2.dp)
                )
        )
    }
    val hostDensity = LocalDensity.current
    ModalBottomSheet(
        contentWindowInsets = { if (glassEnabled) WindowInsets(0, 0, 0, 0) else BottomSheetDefaults.windowInsets },
        onDismissRequest = { if (searching) stopSearching() else onDismiss() },
        sheetState = sheetState,
        containerColor = backgroundColor,
        shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp),
        // The glass handle sits inside the same sampled surface as the title.
        dragHandle = if (glassEnabled || compactSearch) null else plainHandle
    ) {
        val dialogView = LocalView.current
        // The modal is a second composition with its own window density.
        CompositionLocalProvider(LocalDensity provides hostDensity) {
            if (searching) ArchiveSearchBackHandler(stopSearching)
            if (glassEnabled) {
                DisposableEffect(dialogView, isDarkTheme) {
                    val window = (dialogView.parent as? DialogWindowProvider)?.window
                    val controller = window?.let { WindowCompat.getInsetsController(it, dialogView) }
                    val previous = controller?.isAppearanceLightStatusBars
                    controller?.isAppearanceLightStatusBars = !isDarkTheme
                    onDispose { if (previous != null) controller.isAppearanceLightStatusBars = previous }
                }
            }
            // One preparation per decoded front card, independent of lazy item lifetime.
            val bitmap = deckPhoto?.bitmap?.takeIf {
                glassEnabled && !it.isRecycled &&
                    !context.getSystemService(android.app.ActivityManager::class.java).isLowRamDevice
            }
            var prepared by remember { mutableStateOf<Pair<Bitmap, Bitmap?>?>(null) }
            var attempts by remember { mutableStateOf(0) }
            var hardwareCopies by remember { mutableStateOf(0) }
            LaunchedEffect(bitmap) {
                if (prepared?.first === bitmap) return@LaunchedEffect
                prepared = null
                if (bitmap == null) return@LaunchedEffect
                val needsCopy = bitmap.config == Bitmap.Config.HARDWARE
                attempts += 1
                if (needsCopy) hardwareCopies += 1
                val decoded = if (needsCopy) withContext(Dispatchers.Default) {
                    runCatching { bitmap.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull()
                } else bitmap
                prepared = bitmap to decoded
            }
            val decoded = prepared?.takeIf { it.first === bitmap }?.second
            val preparation by rememberUpdatedState(
                ArchiveSheetListProbe.BitmapPreparation(attempts, hardwareCopies, bitmap?.config, decoded != null)
            )
            val defaultListState = rememberLazyListState()
            val searchListState = rememberLazyListState()
            val listState = if (searching) searchListState else defaultListState
            val updateQuery: (String) -> Unit = {
                query = it
                searchListState.requestScrollToItem(0)
            }
            val visibleAlbums = remember(albums, query) { filterArchiveAlbums(albums, query) }
            var expanded by rememberSaveable { mutableStateOf(false) }
            val listOverflows by remember(listState) {
                derivedStateOf { listState.canScrollForward || listState.canScrollBackward }
            }
            // The same bundled placeholder is used by every empty album.
            // Keep a single painter scoped to this sheet, never a photo cover.
            val emptyCover = if (glassEnabled && albums.any { it.coverImageId == null }) {
                val side = with(hostDensity) { 56.dp.roundToPx() }
                rememberAsyncImagePainter(remember(context, side) {
                    ImageRequest.Builder(context).data(R.drawable.zpcat1)
                        .size(side, side).crossfade(80).build()
                })
            } else null
            val sheetContent: @Composable () -> Unit = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .imePadding()
                        .navigationBarsPadding()
                ) {
                    if (glassEnabled && !compactSearch) {
                        val scope = rememberCoroutineScope()
                        val close = {
                            if (searching) {
                                stopSearching()
                            } else {
                                scope.launch {
                                    sheetState.hide()
                                    if (!sheetState.isVisible) onDismiss()
                                }
                            }
                            Unit
                        }
                        Box(
                            Modifier.align(Alignment.CenterHorizontally)
                                .semantics { dismiss { close(); true } }
                                .clickable(onClickLabel = "关闭相册列表") { close() }
                                .padding(horizontal = 24.dp, vertical = 12.dp)
                                .size(width = 36.dp, height = 4.dp)
                                .background(textColor.copy(.45f), RoundedCornerShape(2.dp))
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth()
                            .then(if (glassEnabled) Modifier.heightIn(min = 48.dp) else Modifier),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (compactSearch) {
                            ArchiveAlbumSearchField(query, updateQuery, Modifier.weight(1f))
                        } else {
                            Text(
                                text = "选择相册",
                                color = textColor,
                                fontSize = 18.sp,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.weight(1f).padding(horizontal = 20.dp, vertical = 8.dp)
                            )
                        }
                        if (albums.isNotEmpty() || searching) {
                            IconButton(
                                onClick = {
                                    if (searching) stopSearching() else {
                                        searchListState.requestScrollToItem(0)
                                        searching = true
                                    }
                                },
                                modifier = Modifier.testTag("archive_album_search_toggle")
                            ) {
                                Icon(
                                    if (searching) Icons.Rounded.Close else Icons.Rounded.Search,
                                    contentDescription = if (searching) "退出相册搜索" else "搜索相册",
                                    tint = textColor
                                )
                            }
                        }
                        if (glassEnabled && !compactSearch && (expanded || listOverflows)) {
                            IconButton(
                                onClick = { expanded = !expanded },
                                modifier = Modifier.padding(end = 8.dp).testTag("archive_sheet_expand")
                            ) {
                                Icon(
                                    if (expanded) Icons.Rounded.KeyboardArrowDown else Icons.Rounded.KeyboardArrowUp,
                                    contentDescription = if (expanded) "收起相册列表" else "展开相册列表",
                                    tint = textColor
                                )
                            }
                        }
                    }

                    if (searching && !compactSearch) {
                        ArchiveAlbumSearchField(query, updateQuery)
                    }

                    if (BuildConfig.DEBUG && ArchiveSheetListProbe.enabled) {
                        val modalView = LocalView.current
                        DisposableEffect(modalView, listState) {
                            val sheet = ArchiveSheetListProbe.Sheet(modalView, listState) { preparation }
                            ArchiveSheetListProbe.active = sheet
                            onDispose {
                                if (ArchiveSheetListProbe.active === sheet) ArchiveSheetListProbe.active = null
                            }
                        }
                    }
                    // 图集列表
                    LazyColumn(
                        state = listState,
                        modifier = Modifier
                            .testTag("archive_album_list")
                            .fillMaxWidth()
                            .weight(1f, fill = false)
                            .padding(bottom = if (compactSearch) 0.dp else 16.dp)
                    ) {
                        // 第一项：新建图集
                        item(key = "create_new") {
                            CreateNewAlbumRow(
                                onClick = {
                                    HapticFeedback.lightTap(context)
                                    onCreateNewAlbum()
                                },
                                textColor = textColor,
                                secondaryTextColor = secondaryTextColor,
                                isDarkTheme = isDarkTheme,
                                compact = compactSearch
                            )
                            HorizontalDivider(
                                color = dividerColor,
                                thickness = 0.5.dp,
                                modifier = Modifier.padding(start = 80.dp)
                            )
                        }

                        // 路线图 #83 第 3 项：最近归档过的图集置顶一排。
                        // 与下方完整列表同时可见——这里是捷径，不是筛选。
                        if (!searching && recentAlbums.isNotEmpty()) {
                            item(key = "recent_albums") {
                                if (glassEnabled) {
                                    RecentQuickActions(recentAlbums, nameCounts, textColor, secondaryTextColor, isDarkTheme) {
                                        HapticFeedback.lightTap(context)
                                        onAlbumSelected(it)
                                    }
                                } else RecentAlbumsRow(
                                    albums = recentAlbums,
                                    nameCounts = nameCounts,
                                    imageMap = imageMap,
                                    onAlbumSelected = {
                                        HapticFeedback.lightTap(context)
                                        onAlbumSelected(it)
                                    },
                                    textColor = textColor,
                                    secondaryTextColor = secondaryTextColor,
                                    dividerColor = dividerColor,
                                    isDarkTheme = isDarkTheme
                                )
                            }
                        }

                        // 图集列表
                        if (searching && visibleAlbums.isEmpty()) {
                            item(key = "search_no_matches") {
                                Text(
                                    "没有匹配的相册",
                                    modifier = Modifier.padding(horizontal = 20.dp, vertical = if (compactSearch) 2.dp else 16.dp),
                                    color = secondaryTextColor,
                                    fontSize = 15.sp
                                )
                            }
                        }
                        items(visibleAlbums, key = ::archiveAlbumKey) { album ->
                            val coverImage = album.coverImageId?.let { coverId ->
                                resolveCoverRow(album.coverVolumeName, coverId, imageMap[coverId].orEmpty())
                            }

                            AlbumSelectionRow(
                                album = album,
                                coverImage = coverImage,
                                emptyCover = emptyCover,
                                location = archiveAlbumLocation(album, nameCounts.getValue(album.name) > 1),
                                onClick = {
                                    HapticFeedback.lightTap(context)
                                    onAlbumSelected(album)
                                },
                                textColor = textColor,
                                secondaryTextColor = secondaryTextColor,
                                isDarkTheme = isDarkTheme
                            )
                            if (album != visibleAlbums.lastOrNull()) {
                                HorizontalDivider(color = dividerColor, thickness = 0.5.dp, modifier = Modifier.padding(start = 80.dp))
                            }
                        }
                        // 底部留白
                        item {
                            Spacer(modifier = Modifier.height(20.dp))
                        }
                    }
                }
            }
            if (glassEnabled) {
                // Keep short sheets content-sized and let the native sheet own
                // downward dismissal. Resizing never replaces the LazyListState.
                val expansion = animateFloatAsState(
                    if (expanded) 1f else 0f, tween(240), label = "archiveSheetHeight"
                )
                val safe = WindowInsets.safeDrawing
                // Cap the native list in the measure pass. Avoid subcomposing
                // a second time just to recover the window height.
                Box(Modifier.fillMaxWidth().layout { measurable, limits ->
                    val available = (limits.maxHeight - safe.getTop(this) - 12.dp.roundToPx()).coerceAtLeast(0)
                    val normal = minOf((limits.maxHeight * .72f).toInt(), available)
                    val cap = if (compactSearch) available else normal + ((available - normal) * expansion.value).toInt()
                    val panel = measurable.measure(limits.copy(maxHeight = cap.coerceAtLeast(limits.minHeight)))
                    layout(panel.width, panel.height) { panel.place(0, 0) }
                }) {
                    if (deckPhoto != null && decoded != null) {
                        ArchivePanelBackdrop(deckPhoto, decoded, backgroundColor, Modifier.matchParentSize())
                    }
                    sheetContent()
                }
            } else {
                sheetContent()
            }
        }
    }
}

@Composable
private fun ArchiveSearchBackHandler(onBack: () -> Unit) {
    val view = LocalView.current
    val window = (view.parent as? DialogWindowProvider)?.window
    if (Build.VERSION.SDK_INT >= 33 && window != null) {
        ArchiveSearchWindowBackHandler(window, onBack)
    }
    // Back via KeyEvent (including API 31/32 and non-predictive hosts) takes
    // ComponentDialog's dispatcher even on a new OS. Register there as well.
    val owner = view.findViewTreeOnBackPressedDispatcherOwner() ?: LocalOnBackPressedDispatcherOwner.current ?: return
    CompositionLocalProvider(LocalOnBackPressedDispatcherOwner provides owner) {
        BackHandler(onBack = onBack)
    }
}

@RequiresApi(33)
@Composable
private fun ArchiveSearchWindowBackHandler(window: Window, onBack: () -> Unit) {
    val latestBack by rememberUpdatedState(onBack)
    DisposableEffect(window) {
        // Register on the dialog window after its sheet callback. Default
        // priority keeps the IME's system Back callback ahead of search.
        val dispatcher = window.onBackInvokedDispatcher
        val callback = OnBackInvokedCallback { latestBack() }
        dispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, callback)
        onDispose { dispatcher.unregisterOnBackInvokedCallback(callback) }
    }
}

@Composable
private fun ArchiveAlbumSearchField(
    query: String,
    onQueryChanged: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    val fieldColors = if (regularEnabled()) {
        val accent = regularAccent()
        OutlinedTextFieldDefaults.colors(
            focusedLabelColor = accent,
            focusedBorderColor = accent,
            cursorColor = accent
        )
    } else OutlinedTextFieldDefaults.colors()
    LaunchedEffect(focus) {
        focus.requestFocus()
        keyboard?.show()
    }
    OutlinedTextField(
        value = query,
        onValueChange = onQueryChanged,
        modifier = modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 16.dp, bottom = 8.dp)
            .focusRequester(focus)
            .testTag("archive_album_search_field"),
        label = { Text("相册名称") },
        colors = fieldColors,
        singleLine = true,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { keyboard?.hide() })
    )
}

/**
 * 新建图集行
 */
@Composable
private fun CreateNewAlbumRow(
    onClick: () -> Unit,
    textColor: Color,
    secondaryTextColor: Color,
    isDarkTheme: Boolean,
    compact: Boolean
) {
    val iconBgColor = if (isDarkTheme) Color(0xFF2C2C2E) else Color(0xFFF2F2F7)
    val iconColor = if (isDarkTheme) Color(0xFF8E8E93) else Color(0xFF636366)
    
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onClick() }
            .heightIn(min = 48.dp)
            .padding(horizontal = 20.dp, vertical = if (compact) 4.dp else 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // 图标区域
        Box(
            modifier = Modifier
                .size(if (compact) 40.dp else 56.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(iconBgColor),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.Rounded.Add,
                contentDescription = "新建",
                tint = iconColor,
                modifier = Modifier.size(28.dp)
            )
        }
        
        Spacer(modifier = Modifier.width(16.dp))
        
        // 文字区域
        Column(
            modifier = Modifier.weight(1f)
        ) {
            Text(
                text = "新建图集",
                color = textColor,
                fontSize = 17.sp,
                fontWeight = FontWeight.Medium
            )
            if (!compact) Text(
                text = "创建新的图集来归类照片",
                color = secondaryTextColor,
                fontSize = 13.sp
            )
        }
    }
}

/**
 * 图集选择行
 *
 * 显示：缩略图 | 名称+路径 | 数量
 */
@Composable
private fun AlbumSelectionRow(
    album: Album,
    coverImage: ImageFile?,
    emptyCover: androidx.compose.ui.graphics.painter.Painter?,
    location: ArchiveAlbumLocation,
    onClick: () -> Unit,
    textColor: Color,
    secondaryTextColor: Color,
    isDarkTheme: Boolean
) {
    val context = LocalContext.current
    
    // C1/T03-COVER：封面 URI = 解析行的卷限定 URI；解析失败 → null 占位
    // （聚合 URI fallback 为跨卷串图向量，已移除）。
    val coverUri = coverImage?.uri
    
    // 图片加载失败状态
    var loadFailed by remember(coverUri) { mutableStateOf(false) }
    val largeText = LocalDensity.current.fontScale >= 1.3f

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("archive_album_${archiveAlbumKey(album)}")
            .clickable(enabled = location.canSelect, onClick = onClick)
            .padding(horizontal = if (largeText) 12.dp else 20.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // 缩略图
        Box(
            modifier = Modifier
                .size(if (largeText) 44.dp else 56.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(if (isDarkTheme) Color(0xFF2C2C2E) else Color(0xFFF2F2F7))
        ) {
            if (coverUri != null && !loadFailed) {
                // C1/T03-COVER：键 = 封面行身份 + 内容版本。
                val cacheKey = remember(coverImage?.mediaIdentityKey(), coverImage?.dateModified) {
                    gridThumbnailCacheKey("album_select_", coverImage)
                }
                AsyncImage(
                    model = ImageRequest.Builder(context)
                        .data(coverUri)
                        .size(Size(120, 120))
                        .precision(Precision.INEXACT)
                        .bitmapConfig(Bitmap.Config.RGB_565)
                        .memoryCacheKey(cacheKey)
                        .diskCacheKey(cacheKey)
                        .crossfade(false)
                        .build(),
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                    onError = { loadFailed = true }
                )
            } else if (emptyCover != null) {
                Image(emptyCover, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            } else {
                // 无封面或加载失败，显示默认图片
                AsyncImage(
                    model = ImageRequest.Builder(context)
                        .data(R.drawable.zpcat1)
                        .crossfade(80)
                        .build(),
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize()
                )
            }
        }
        
        Spacer(modifier = Modifier.width(if (largeText) 12.dp else 16.dp))
        
        // 名称和路径
        Column(
            modifier = Modifier.weight(1f)
        ) {
            ArchiveAlbumText(album.displayName, location.detail, textColor, secondaryTextColor, isRecent = false)
            if (largeText) {
                Text("${album.imageCount} 张", color = secondaryTextColor, fontSize = 13.sp)
            }
        }
        
        if (!largeText) {
            Spacer(modifier = Modifier.width(12.dp))
            Text("${album.imageCount}", color = secondaryTextColor, fontSize = 15.sp)
        }
    }
}

@Composable
private fun ArchiveAlbumText(
    name: String,
    detail: String?,
    textColor: Color,
    secondaryTextColor: Color,
    isRecent: Boolean
) {
    // Use the same width for the main-list paragraph and its visible column.
    val textWidth = if (isRecent) Modifier else Modifier.fillMaxWidth()
    Text(
        name,
        modifier = textWidth,
        color = textColor,
        fontSize = if (isRecent) 15.sp else 17.sp,
        lineHeight = if (isRecent) 20.sp else 22.sp,
        fontWeight = FontWeight.Medium
    )
    if (detail != null) {
        Text(detail, modifier = textWidth, color = secondaryTextColor, fontSize = 13.sp, lineHeight = 18.sp)
    }
}

/**
 * 路线图 #83 第 3 项：最近归档过的图集，置顶一排。
 *
 * 只是一条捷径：点击走与下方列表完全相同的 [onAlbumSelected]，不做任何
 * 额外的归档动作，也不改变完整列表。数量上限由 [RecentAlbumRules.MAX_RECENT]
 * 决定，不足时按实际个数显示，不占位。
 */
@Composable
private fun RecentQuickActions(
    albums: List<Album>, counts: Map<String, Int>, text: Color, secondary: Color, dark: Boolean, select: (Album) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth().testTag("recent_quick_actions")
            .horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.Top
    ) {
        Text("最近归档", fontSize = 13.sp, color = secondary, modifier = Modifier.align(Alignment.CenterVertically))
        albums.forEach { album ->
            val location = archiveAlbumLocation(album, (counts[album.name] ?: 0) > 1)
            Box(
                Modifier.widthIn(min = 48.dp, max = 192.dp).heightIn(min = 48.dp)
                    .testTag("quick_${album.id}")
                    .clip(RoundedCornerShape(16.dp))
                    .background(if (dark) Color.White.copy(.12f) else Color.Black.copy(.065f))
                    .clickable(enabled = location.canSelect, onClickLabel = "归档到${album.displayName}") { select(album) }
                    .padding(horizontal = 14.dp, vertical = 6.dp),
                contentAlignment = Alignment.Center
            ) {
                Column {
                    ArchiveAlbumText(album.displayName, location.detail, text, secondary, isRecent = true)
                }
            }
        }
    }
}

@Composable
private fun RecentAlbumsRow(
    albums: List<Album>,
    nameCounts: Map<String, Int>,
    imageMap: Map<Long, List<ImageFile>>,
    onAlbumSelected: (Album) -> Unit,
    textColor: Color,
    secondaryTextColor: Color,
    dividerColor: Color,
    isDarkTheme: Boolean
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = "最近归档",
            color = secondaryTextColor,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 6.dp)
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .testTag("recent_quick_actions")
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            albums.forEach { album ->
                val location = archiveAlbumLocation(album, (nameCounts[album.name] ?: 0) > 1)
                val cover = album.coverImageId?.let { coverId ->
                    resolveCoverRow(album.coverVolumeName, coverId, imageMap[coverId].orEmpty())
                }
                Column(
                    modifier = Modifier
                        .widthIn(min = 64.dp, max = 192.dp)
                        .heightIn(min = 48.dp)
                        .testTag("quick_${album.id}")
                        .clip(RoundedCornerShape(12.dp))
                        .background(
                            if (isDarkTheme) Color(0xFF2C2C2E) else Color(0xFFF2F2F7)
                        )
                        .clickable(enabled = location.canSelect) { onAlbumSelected(album) }
                        .padding(vertical = 10.dp, horizontal = 8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Box(
                        modifier = Modifier
                            .size(44.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(if (isDarkTheme) Color(0xFF3A3A3C) else Color.White)
                    ) {
                        if (cover != null) {
                            AsyncImage(
                                model = cover.uri,
                                contentDescription = null,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxSize()
                            )
                        } else {
                            Text(
                                text = album.displayName.take(1),
                                color = secondaryTextColor,
                                fontSize = 18.sp,
                                modifier = Modifier.align(Alignment.Center)
                            )
                        }
                    }
                    Spacer(modifier = Modifier.height(6.dp))
                    ArchiveAlbumText(album.displayName, location.detail, textColor, secondaryTextColor, isRecent = true)
                }
            }
        }
        HorizontalDivider(
            color = dividerColor,
            thickness = 0.5.dp,
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp)
        )
    }
}
