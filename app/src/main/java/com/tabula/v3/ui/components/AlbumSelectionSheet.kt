package com.tabula.v3.ui.components

import android.graphics.Bitmap
import android.os.Build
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
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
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
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    
    val glassEnabled = LocalLiquidGlassEnabled.current

    // 颜色配置
    val backgroundColor = if (isDarkTheme) Color(0xFF1C1C1E) else Color.White
    val textColor = if (isDarkTheme) Color.White else Color(0xFF1C1C1E)
    val secondaryTextColor = if (!glassEnabled) Color(0xFF8E8E93)
        else if (isDarkTheme) Color(0xFFAEAEB2) else Color(0xFF636366)
    val dividerColor = if (isDarkTheme) Color(0xFF38383A) else Color(0xFFE5E5EA)
    
    val nameCounts = remember(albums) { albums.groupingBy { it.name }.eachCount() }

    // 图片映射
    // C1/T03-COVER：多值映射——跨卷同 ID 行不折叠。
    val imageMap = remember(allImages) { allImages.groupBy { it.id } }
    
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = backgroundColor,
        shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp),
        dragHandle = {
            Box(
                modifier = Modifier
                    .padding(vertical = 12.dp)
                    .width(36.dp)
                    .height(4.dp)
                    .background(
                        color = if (isDarkTheme) Color.White.copy(alpha = 0.3f)
                        else Color.Black.copy(alpha = 0.2f),
                        shape = RoundedCornerShape(2.dp)
                    )
            )
        }
    ) {
        // The selected divider changes as lazy rows come and go. Own the copy here so
        // it follows the current decoded bitmap, independently of those divider rows.
        val bitmap = deckPhoto?.bitmap?.takeIf { glassEnabled && Build.VERSION.SDK_INT >= 35 }
        var prepared by remember { mutableStateOf<Pair<Bitmap, Bitmap?>?>(null) }
        var attempts by remember { mutableStateOf(0) }
        var hardwareCopies by remember { mutableStateOf(0) }
        LaunchedEffect(bitmap) {
            if (bitmap == null || prepared?.first === bitmap) return@LaunchedEffect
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
        val sheetContent: @Composable () -> Unit = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
            ) {
                // 标题
                Text(
                    text = "选择相册",
                    color = textColor,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp, vertical = 8.dp)
                )

                val listState = rememberLazyListState()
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
                val dividerKeys = remember(albums) { albums.dropLast(1).map { it.id }.toSet() }
                val sampledDivider by remember(listState, dividerKeys) {
                    derivedStateOf {
                        if (listState.isScrollInProgress) return@derivedStateOf null
                        val layout = listState.layoutInfo
                        val center = (layout.viewportStartOffset + layout.viewportEndOffset) / 2
                        layout.visibleItemsInfo
                            .filter { (it.key as? String) in dividerKeys }
                            .minByOrNull { kotlin.math.abs(it.offset + it.size - center) }
                            ?.key
                    }
                }
                // 图集列表
                LazyColumn(
                    state = listState,
                    modifier = Modifier
                        .testTag("archive_album_list")
                        .fillMaxWidth()
                        .weight(1f, fill = false)
                        .padding(bottom = 16.dp)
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
                            isDarkTheme = isDarkTheme
                        )
                        HorizontalDivider(
                            color = dividerColor,
                            thickness = 0.5.dp,
                            modifier = Modifier.padding(start = 80.dp)
                        )
                    }

                    // 路线图 #83 第 3 项：最近归档过的图集置顶一排。
                    // 与下方完整列表同时可见——这里是捷径，不是筛选。
                    if (recentAlbums.isNotEmpty()) {
                        item(key = "recent_albums") {
                            RecentAlbumsRow(
                                albums = recentAlbums,
                                allImages = allImages,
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
                    items(albums, key = { it.id }) { album ->
                        val coverImage = album.coverImageId?.let { coverId ->
                            resolveCoverRow(album.coverVolumeName, coverId, imageMap[coverId].orEmpty())
                        }

                        val row: @Composable () -> Unit = {
                            AlbumSelectionRow(
                                album = album,
                                coverImage = coverImage,
                                sharedName = nameCounts.getValue(album.name) > 1,
                                onClick = {
                                    HapticFeedback.lightTap(context)
                                    onAlbumSelected(album)
                                },
                                textColor = textColor,
                                secondaryTextColor = secondaryTextColor,
                                isDarkTheme = isDarkTheme
                            )
                        }
                        if (album == albums.lastOrNull()) {
                            row()
                        } else {
                            ArchiveAlbumRowWithDivider(
                                color = dividerColor,
                                photo = deckPhoto.takeIf { album.id == sampledDivider },
                                decoded = decoded,
                                isScrolling = { listState.isScrollInProgress },
                                row = row
                            )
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
            PhysicalLiquidGlassBox(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp),
                config = PhysicalLiquidGlassConfig.iOSCleanGlass.copy(
                    cornerRadius = 20.dp,
                    surfaceAlpha = 0.12f,
                    tintStrength = 0.08f,
                    topRimLightAlpha = 0.35f,
                    bottomInnerHighlightAlpha = 0f,
                    topInnerDarkAlpha = 0f
                ),
                contentAlignment = Alignment.TopStart
            ) { sheetContent() }
        } else {
            sheetContent()
        }
    }
}

/**
 * 新建图集行
 */
@Composable
private fun CreateNewAlbumRow(
    onClick: () -> Unit,
    textColor: Color,
    secondaryTextColor: Color,
    isDarkTheme: Boolean
) {
    val iconBgColor = if (isDarkTheme) Color(0xFF2C2C2E) else Color(0xFFF2F2F7)
    val iconColor = if (isDarkTheme) Color(0xFF8E8E93) else Color(0xFF636366)
    
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onClick() }
            .padding(horizontal = 20.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // 图标区域
        Box(
            modifier = Modifier
                .size(56.dp)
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
            Text(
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
    sharedName: Boolean,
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
    var loadFailed by remember { mutableStateOf(false) }
    
    val parentPath = album.systemAlbumPath?.trimEnd('/')?.substringBeforeLast('/', "")
    val displayPath = when {
        sharedName -> album.systemAlbumPath ?: "App 图集"
        parentPath.isNullOrEmpty() -> album.systemAlbumPath?.takeIf { it.isNotBlank() }
        parentPath.equals("Pictures/Tabula", ignoreCase = true) -> null
        else -> "$parentPath/"
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onClick() }
            .padding(horizontal = 20.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // 缩略图
        Box(
            modifier = Modifier
                .size(56.dp)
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
            } else {
                // 无封面或加载失败，显示默认图片
                AsyncImage(
                    model = ImageRequest.Builder(context)
                        .data(R.drawable.zpcat1)
                        .crossfade(80)
                        .build(),
                    contentDescription = "空图集封面",
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize()
                )
            }
        }
        
        Spacer(modifier = Modifier.width(16.dp))
        
        // 名称和路径
        Column(
            modifier = Modifier.weight(1f)
        ) {
            Text(
                text = album.name,
                color = textColor,
                fontSize = 17.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (displayPath != null) {
                Text(
                    text = displayPath,
                    color = secondaryTextColor,
                    fontSize = 13.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        
        Spacer(modifier = Modifier.width(12.dp))
        
        // 图片数量
        Text(
            text = "${album.imageCount}",
            color = secondaryTextColor,
            fontSize = 15.sp
        )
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
private fun RecentAlbumsRow(
    albums: List<com.tabula.v3.data.model.Album>,
    allImages: List<ImageFile>,
    onAlbumSelected: (com.tabula.v3.data.model.Album) -> Unit,
    textColor: Color,
    secondaryTextColor: Color,
    dividerColor: Color,
    isDarkTheme: Boolean
) {
    val imageMap = remember(allImages) { allImages.groupBy { it.id } }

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
                .padding(horizontal = 16.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            albums.forEach { album ->
                val cover = album.coverImageId?.let { coverId ->
                    resolveCoverRow(album.coverVolumeName, coverId, imageMap[coverId].orEmpty())
                }
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(12.dp))
                        .background(
                            if (isDarkTheme) Color(0xFF2C2C2E) else Color(0xFFF2F2F7)
                        )
                        .clickable { onAlbumSelected(album) }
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
                                contentDescription = album.name,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxSize()
                            )
                        } else {
                            Text(
                                text = album.name.take(1),
                                color = secondaryTextColor,
                                fontSize = 18.sp,
                                modifier = Modifier.align(Alignment.Center)
                            )
                        }
                    }
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = album.name,
                        color = textColor,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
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
