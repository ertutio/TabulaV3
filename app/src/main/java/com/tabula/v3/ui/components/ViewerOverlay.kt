package com.tabula.v3.ui.components

import android.app.ActivityManager

import android.content.pm.ActivityInfo
import android.os.Build
import android.os.SystemClock
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Share
import com.tabula.v3.ui.util.rememberPhotoShareAction
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.VectorPath
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import coil.compose.AsyncImagePainter
import coil.decode.DataSource
import com.tabula.v3.data.model.ImageFile
import com.tabula.v3.di.CoilSetup
import com.tabula.v3.ui.util.deckViewerThumbnailRequest
import com.tabula.v3.data.repository.mediaIdentityKey
import com.tabula.v3.ui.util.gridThumbnailCacheKey
import com.tabula.v3.ui.util.viewerHdRequest
import com.tabula.v3.ui.util.findActivity
import com.tabula.v3.ui.util.rememberImageFeatures
import com.tabula.v3.ui.components.liquidglass.ViewerBackdropWiring
import com.tabula.v3.ui.components.liquidglass.fitInsideRect
import com.tabula.v3.ui.components.liquidglass.rememberViewerBackdropPhoto
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import com.tabula.v3.ui.components.liquidglass.LiquidGlassPhotoBackdropViewer
import com.tabula.v3.ui.components.liquidglass.LiquidGlassBackdropSpec
import com.tabula.v3.ui.components.liquidglass.ViewerBackdropSync
import com.tabula.v3.ui.components.liquidglass.rememberLiquidGlassBackdropState
import com.tabula.v3.ui.components.liquidglass.PhotoDisplayRect
import com.tabula.v3.ui.components.liquidglass.ViewerBackdropAuditLine
import androidx.compose.material.icons.outlined.Close

/**
 * 查看器覆盖层状态
 */
data class ViewerState(
    val image: ImageFile,
    val sourceRect: SourceRect
)

/**
 * 源卡片位置信息（用于容器变换动画）
 */
data class SourceRect(
    val x: Float = 0f,
    val y: Float = 0f,
    val width: Float = 0f,
    val height: Float = 0f,
    val cornerRadius: Float = 16f
)

/**
 * 沉浸式图片查看器覆盖层 - 苹果级丝滑动画
 *
 * 动画流程：
 * 1. 入场：从卡片位置展开到屏幕中央（原比例显示）
 * 2. 交互：双指缩放 + 双击放大（位置固定，不可拖动）
 * 3. 出场：从中央收缩回卡片原位置
 *
 * @param viewerState 查看器状态（图片 + 源位置）
 * @param onDismiss 关闭回调
 * @param modifier 外部修饰符
 */
@Composable
fun ViewerOverlay(
    viewerState: ViewerState,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    showHdr: Boolean = false,
    showMotionPhoto: Boolean = false,
    playMotionSound: Boolean = true,
    motionSoundVolume: Int = 100,
    allowShare: Boolean = true
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    val imageLoader = CoilSetup.getImageLoader(context)

    // 容器尺寸（由 BoxWithConstraints 提供，在下方计算）
    var containerWidthPx by remember { mutableFloatStateOf(0f) }
    var containerHeightPx by remember { mutableFloatStateOf(0f) }

    // 源位置信息 - 使用remember保存初始值，确保退出动画时使用正确的位置
    val initialSourceRect = remember { viewerState.sourceRect }
    val image = viewerState.image
    val photoIdentity = image.mediaIdentityKey()
    val sharePhoto = rememberPhotoShareAction()
    
    // 检查源位置是否有效（宽高大于0）
    val isSourceValid = initialSourceRect.width > 0f && initialSourceRect.height > 0f
    
    // 如果源位置无效，使用屏幕中心作为fallback（在容器尺寸确定后计算）
    val source = if (isSourceValid) {
        initialSourceRect
    } else {
        // 无效时使用屏幕中心作为源位置（会产生居中缩放效果）
        SourceRect(
            x = containerWidthPx / 2f - 100f,
            y = containerHeightPx / 2f - 150f,
            width = 200f,
            height = 300f,
            cornerRadius = 16f
        )
    }
    val features = rememberImageFeatures(
        image = image,
        enableHdr = showHdr,
        enableMotion = showMotionPhoto
    )
    val isHdr = showHdr && (features?.isHdr == true)
    val motionInfo = if (showMotionPhoto) features?.motionPhotoInfo else null
    var isHdrComparePressed by remember { mutableStateOf(false) }
    var isLivePressed by remember { mutableStateOf(false) }
    var isPressing by remember { mutableStateOf(false) }
    var wasLongPressing by remember { mutableStateOf(false) }
    var pressStartedAt by remember { mutableLongStateOf(0L) }
    val pressDelayMs = 80L
    
    // 高清图加载状态
    var hdPhotoState by remember(photoIdentity, image.dateModified) {
        mutableStateOf<AsyncImagePainter.State>(AsyncImagePainter.State.Empty)
    }
    var settledHdPhoto by remember(photoIdentity, image.dateModified) {
        mutableStateOf<AsyncImagePainter.State.Success?>(null)
    }
    LaunchedEffect(photoIdentity, image.dateModified, hdPhotoState) {
        settledHdPhoto = null
        val photo = hdPhotoState as? AsyncImagePainter.State.Success ?: return@LaunchedEffect
        val intrinsicSize = photo.painter.intrinsicSize
        if (intrinsicSize == Size.Unspecified || intrinsicSize.width <= 0f || intrinsicSize.height <= 0f) {
            return@LaunchedEffect
        }
        // The displayed HD request crossfades over the thumbnail on a cache miss.
        if (photo.result.dataSource != DataSource.MEMORY_CACHE) delay(200L)
        settledHdPhoto = photo
    }
    
    // 底层缩略图请求：C3/T06-VIEWERKEY——构造统一走 deckViewerThumbnailRequest
    //（ui.util）：键与 deck 卡片位图一致（卷限定 URI+DATE_MODIFIED，跨卷同
    // ID 不串图、编辑后自然失效），内存只读借用卡片位图温命中、不回写挤占。

    // 计算目标位置（居中显示，保持原比例）
    // 使用 actualWidth/actualHeight 考虑 EXIF 旋转，确保收缩动画位置正确
    val imageAspectRatio = if (image.actualHeight > 0) image.actualWidth.toFloat() / image.actualHeight else 1f

    // 计算适配屏幕的目标尺寸（保持原比例，在容器内留出边距）
    val maxWidth = containerWidthPx * 0.95f
    val maxHeight = containerHeightPx * 0.90f  // 在容器内留出边距

    val (targetWidth, targetHeight) = if (containerWidthPx > 0f && containerHeightPx > 0f && maxHeight > 0f) {
        if (imageAspectRatio > maxWidth / maxHeight) {
            // 宽图：以宽度为准
            maxWidth to (maxWidth / imageAspectRatio)
        } else {
            // 高图：以高度为准
            (maxHeight * imageAspectRatio) to maxHeight
        }
    } else {
        0f to 0f
    }

    // 目标位置（在整个容器内居中）
    val targetX = (containerWidthPx - targetWidth) / 2
    val targetY = (containerHeightPx - targetHeight) / 2

    // ========== 动画状态 ==========
    // 0 = 卡片位置，1 = 展开位置
    val animProgress = remember { Animatable(0f) }
    var isExiting by remember { mutableStateOf(false) }

    // 图片内容尺寸
    var contentSize by remember { mutableStateOf(Size.Zero) }
    
    // 跟踪最近的缩放/拖动时间，防止缩放结束后误触发单击退出
    var lastTransformTime by remember { mutableLongStateOf(0L) }

    val minScale = 1f
    val maxScale = 8f
    val doubleTapScale = 3f

    fun clampOffset(
        offset: Offset,
        scale: Float,
        size: Size
    ): Offset {
        if (size.width <= 0f || size.height <= 0f) return Offset.Zero
        val maxOffsetX = ((size.width * scale) - size.width).coerceAtLeast(0f) / 2f
        val maxOffsetY = ((size.height * scale) - size.height).coerceAtLeast(0f) / 2f
        return Offset(
            x = offset.x.coerceIn(-maxOffsetX, maxOffsetX),
            y = offset.y.coerceIn(-maxOffsetY, maxOffsetY)
        )
    }

    // 使用 Animatable 实现丝滑的缩放动画
    val animatedUserScale = remember { Animatable(1f) }
    val animatedUserOffsetX = remember { Animatable(0f) }
    val animatedUserOffsetY = remember { Animatable(0f) }
    
    // 直接从 Animatable 获取当前值用于渲染，避免同步延迟
    val animScale = animatedUserScale.value
    val animOffsetX = animatedUserOffsetX.value
    val animOffsetY = animatedUserOffsetY.value
    
    // 动画恢复到原比例
    fun animateToOriginalScale() {
        scope.launch {
            launch {
                animatedUserScale.animateTo(
                    targetValue = minScale,
                    animationSpec = spring(
                        dampingRatio = 0.8f,
                        stiffness = 400f
                    )
                )
            }
            launch {
                animatedUserOffsetX.animateTo(
                    targetValue = 0f,
                    animationSpec = spring(
                        dampingRatio = 0.8f,
                        stiffness = 400f
                    )
                )
            }
            launch {
                animatedUserOffsetY.animateTo(
                    targetValue = 0f,
                    animationSpec = spring(
                        dampingRatio = 0.8f,
                        stiffness = 400f
                    )
                )
            }
        }
    }

    // 入场动画 - 优化为更丝滑的参数
    LaunchedEffect(Unit) {
        animProgress.animateTo(
            targetValue = 1f,
            animationSpec = spring(
                dampingRatio = 0.9f,  // 更高阻尼，减少弹跳
                stiffness = 500f      // 更高刚度，响应更快
            )
        )
    }

    val activity = context.findActivity()
    val window = activity?.window
    val originalColorMode = remember(window) { window?.colorMode ?: ActivityInfo.COLOR_MODE_DEFAULT }
    LaunchedEffect(isPressing, isHdr, motionInfo) {
        if (!isPressing) {
            isHdrComparePressed = false
            isLivePressed = false
            return@LaunchedEffect
        }
        delay(pressDelayMs)
        if (isPressing) {
            // 优先级：Live Photo > HDR 对比
            // 如果图片同时有 HDR 和 Live Photo，长按只播放 Live Photo
            if (motionInfo != null) {
                isLivePressed = true
                // 不触发 HDR 对比，保持 HDR 效果显示
            } else if (isHdr) {
                // 只有纯 HDR 图片（没有 Live Photo）才触发对比模式
                isHdrComparePressed = true
            }
        }
    }

    val desiredColorMode = when {
        isHdr && !isHdrComparePressed -> ActivityInfo.COLOR_MODE_HDR
        isHdr && isHdrComparePressed -> ActivityInfo.COLOR_MODE_DEFAULT
        else -> originalColorMode
    }

    LaunchedEffect(desiredColorMode, window) {
        if (window != null) {
            window.colorMode = desiredColorMode
        }
    }

    DisposableEffect(window) {
        onDispose {
            if (window != null) {
                window.colorMode = originalColorMode
            }
        }
    }

    /**
     * 执行退出动画 - 优化版本，并行动画更丝滑
     */
    fun exitViewer() {
        if (isExiting) return
        isExiting = true

        scope.launch {
            // 重置缩放和偏移（使用 snapTo 同步重置 Animatable）
            animatedUserScale.snapTo(1f)
            animatedUserOffsetX.snapTo(0f)
            animatedUserOffsetY.snapTo(0f)
            
            // 主收缩动画
            animProgress.animateTo(
                targetValue = 0f,
                animationSpec = spring(
                    dampingRatio = 0.92f,  // 更高阻尼，更平滑
                    stiffness = 600f       // 更高刚度，响应更快
                )
            )
            onDismiss()
        }
    }

    // ========== 计算动画插值 ==========
    val progress = animProgress.value

    // 背景透明度
    val backgroundAlpha = progress * 0.95f

    // 位置插值
    val currentX = lerp(source.x, targetX, progress)
    val currentY = lerp(source.y, targetY, progress)

    // 尺寸插值
    val currentWidth = lerp(source.width, targetWidth, progress).coerceAtLeast(0f)
    val currentHeight = lerp(source.height, targetHeight, progress).coerceAtLeast(0f)

    // 圆角插值 (防止负数导致 Crash)
    val currentCornerRadius = lerp(source.cornerRadius, 4f, progress).coerceAtLeast(0f)

    // 转换为 dp
    val currentWidthDp = with(density) { currentWidth.toDp() }
    val currentHeightDp = with(density) { currentHeight.toDp() }

    // 当内容尺寸或缩放变化时，确保偏移在有效范围内
    LaunchedEffect(contentSize, animScale) {
        if (contentSize.width <= 0f || contentSize.height <= 0f) return@LaunchedEffect
        if (animScale <= minScale) {
            animatedUserOffsetX.snapTo(0f)
            animatedUserOffsetY.snapTo(0f)
        } else {
            val currentOffset = Offset(animatedUserOffsetX.value, animatedUserOffsetY.value)
            val clampedOffset = clampOffset(currentOffset, animScale, contentSize)
            animatedUserOffsetX.snapTo(clampedOffset.x)
            animatedUserOffsetY.snapTo(clampedOffset.y)
        }
    }

    val liquidGlassEnabled = LocalLiquidGlassEnabled.current
    // Keep the glass theme's actions on low-RAM devices, but never start a second
    // image request or feed a sampling layer. A null backdrop selects solid controls.
    val backdropGateOpen = remember(context, liquidGlassEnabled) {
        ViewerBackdropWiring.shouldLoadBackdropPhoto(liquidGlassEnabled, Build.VERSION.SDK_INT) &&
            (ViewerRamTestHook.forceLowRam ?: context.getSystemService(ActivityManager::class.java)?.isLowRamDevice) == false
    }
    val viewerBackdropPhoto = rememberViewerBackdropPhoto(
        gateOpen = backdropGateOpen,
        data = image.uri,
        photoCacheKey = gridThumbnailCacheKey("viewer_backdrop_", image)
    )
    val viewerTransitionSettled = !isExiting && !animProgress.isRunning && progress == 1f
    val viewerSync = ViewerBackdropSync(
        pagerSettled = viewerTransitionSettled && !(motionInfo != null && isLivePressed),
        scale = animScale,
        panX = animOffsetX,
        panY = animOffsetY
    )
    // Use the measured size only once it matches the final layout. The image and
    // sampling host share an origin, so these are the same translations as graphicsLayer.
    val hasSettledPhotoLayout = viewerSync.canSample &&
        targetWidth > 0f && targetHeight > 0f &&
        with(density) {
            contentSize.width == currentWidthDp.roundToPx().toFloat() &&
                contentSize.height == currentHeightDp.roundToPx().toFloat()
        }
    val settledPhotoRect = settledHdPhoto?.takeIf { hasSettledPhotoLayout && it == hdPhotoState }?.let { photo ->
        val photoSize = photo.painter.intrinsicSize
        // Match the decoded painter's centered ContentScale.Fit inside the measured image box.
        fitInsideRect(
            contentWidth = photoSize.width.toInt(),
            contentHeight = photoSize.height.toInt(),
            boxWidth = contentSize.width,
            boxHeight = contentSize.height
        )?.let { fit ->
            val left = currentX + fit.left
            val top = currentY + fit.top
            PhotoDisplayRect.of(Rect(left, top, left + fit.width, top + fit.height))
        }
    }
    val backdropSpec = remember(viewerSync, settledPhotoRect) {
        LiquidGlassBackdropSpec.Default.copy(
            viewerSync = viewerSync,
            photoRectPx = settledPhotoRect
        )
    }
    val viewerBackdropState = rememberLiquidGlassBackdropState()
    val useRegularControls = backdropGateOpen && allowShare

    LiquidGlassPhotoBackdropViewer(
        photo = viewerBackdropPhoto,
        liquidGlassEnabled = liquidGlassEnabled,
        scrimHeightPx = 0f,
        modifier = modifier
            .fillMaxSize()
            .semantics { contentDescription = "viewer_overlay:$photoIdentity" },
        backdropSpec = backdropSpec,
        requirePhotoRect = true,
        state = viewerBackdropState,
        background = Color.Black,
        topBar = { decision ->
            ViewerBackdropAuditLine(
                decision = decision,
                state = viewerBackdropState,
                viewerSync = viewerSync,
                page = 1,
                photoIdentity = photoIdentity,
                sampleBitmapSize = viewerBackdropPhoto?.let { IntSize(it.width, it.height) }
            )
            // Use the fitted photo, never the live zoom/pan transform. Keep both
            // actions together and reachable even for narrow panoramas.
            val actionInset = with(density) {
                if (decision.pilotActive && targetWidth.toDp() >= 132.dp) {
                    (targetX.toDp() + 10.dp).coerceIn(ViewerControlInset, 60.dp)
                } else ViewerControlInset
            }
            if (decision.pilotActive || !allowShare) {
                ViewerControl(
                    icon = Icons.Outlined.Close,
                    contentDescription = "关闭",
                    onClick = ::exitViewer,
                    enabled = !isExiting,
                    regular = useRegularControls, photo = viewerBackdropPhoto, rect = settledPhotoRect,
                    sampled = decision.sampling,
                    modifier = Modifier.align(Alignment.TopEnd),
                    endInset = if (allowShare) actionInset + ViewerControlSize + ViewerControlGap else actionInset
                )
            }
            if (allowShare) ViewerControl(
                icon = Icons.Outlined.Share,
                contentDescription = "分享当前照片",
                onClick = { sharePhoto(image) },
                enabled = !isExiting && !animProgress.isRunning,
                regular = useRegularControls, photo = viewerBackdropPhoto, rect = settledPhotoRect,
                sampled = decision.sampling,
                modifier = Modifier.align(Alignment.TopEnd),
                endInset = actionInset
            )
        },
        content = {
        BoxWithConstraints(
            // 外层玻璃层已 fillMaxSize，这里只承载照片与手势
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = backgroundAlpha))
                .pointerInput(Unit) {
                    // 点击背景退出
                    detectTapGestures(onTap = { exitViewer() })
                },
            contentAlignment = Alignment.TopStart
        ) {
            // 获取实际容器尺寸（在整个屏幕内居中）
            val actualWidth = constraints.maxWidth.toFloat()
            val actualHeight = constraints.maxHeight.toFloat()
        
            // 更新容器尺寸
            LaunchedEffect(actualWidth, actualHeight) {
                containerWidthPx = actualWidth
                containerHeightPx = actualHeight
            }
        
            // 图片容器
            Box(
                modifier = Modifier
                    .graphicsLayer {
                        // 直接使用 Animatable 值，避免同步延迟
                        translationX = currentX + animOffsetX
                        translationY = currentY + animOffsetY
                        scaleX = animScale
                        scaleY = animScale
                        transformOrigin = TransformOrigin(0.5f, 0.5f)
                    }
                    .size(currentWidthDp, currentHeightDp)
                    .onSizeChanged { size ->
                        contentSize = Size(size.width.toFloat(), size.height.toFloat())
                    }
                    .clip(RoundedCornerShape(currentCornerRadius.dp))
                    .background(Color.Black)
                    .pointerInput(Unit) {
                        detectTransformGestures { centroid, pan, zoom, _ ->
                            // 记录缩放/拖动时间，防止误触发单击退出
                            lastTransformTime = SystemClock.uptimeMillis()
                        
                            val size = contentSize
                            // 获取当前最新的 Animatable 值
                            val currentAnimScale = animatedUserScale.value
                            val currentAnimOffset = Offset(animatedUserOffsetX.value, animatedUserOffsetY.value)
                        
                            val newScale = (currentAnimScale * zoom).coerceIn(minScale, maxScale)
                            if (size.width <= 0f || size.height <= 0f) {
                                // 使用 snapTo 保证即时响应
                                scope.launch {
                                    animatedUserScale.snapTo(newScale)
                                    animatedUserOffsetX.snapTo(0f)
                                    animatedUserOffsetY.snapTo(0f)
                                }
                                return@detectTransformGestures
                            }
                            val center = Offset(size.width / 2f, size.height / 2f)
                            val scaleChange = if (currentAnimScale == 0f) 1f else newScale / currentAnimScale
                            // 拖动倍率与缩放比例成正比，放大越多拖动越快
                            val panMultiplier = currentAnimScale.coerceIn(1f, maxScale)
                            val adjustedPan = Offset(pan.x * panMultiplier, pan.y * panMultiplier)
                            val newOffset = (currentAnimOffset + adjustedPan) + (centroid - center) * (1 - scaleChange)
                            val clampedOffset = clampOffset(newOffset, newScale, size)
                        
                            // 使用 snapTo 保证缩放手势即时响应
                            scope.launch {
                                animatedUserScale.snapTo(newScale)
                                if (newScale <= minScale) {
                                    animatedUserOffsetX.snapTo(0f)
                                    animatedUserOffsetY.snapTo(0f)
                                } else {
                                    animatedUserOffsetX.snapTo(clampedOffset.x)
                                    animatedUserOffsetY.snapTo(clampedOffset.y)
                                }
                            }
                        }
                    }
                    .pointerInput(isHdr, motionInfo) {
                        detectTapGestures(
                            onTap = {
                                // 长按后释放不触发单击
                                if (wasLongPressing) {
                                    wasLongPressing = false
                                    return@detectTapGestures
                                }
                                // 防止缩放/拖动刚结束时误触发
                                val timeSinceTransform = SystemClock.uptimeMillis() - lastTransformTime
                                if (timeSinceTransform > 300) {
                                    // 使用动画的目标值判断，避免动画过程中的不确定性
                                    val targetScale = animatedUserScale.targetValue
                                    if (targetScale > 1.05f) {
                                        // 放大状态：动画恢复原比例
                                        animateToOriginalScale()
                                    } else {
                                        // 原比例：退出大图
                                        exitViewer()
                                    }
                                }
                            },
                            onDoubleTap = { tapOffset ->
                                // 双击缩放（使用动画）
                                val currentAnimScale = animatedUserScale.value
                                val currentAnimOffset = Offset(animatedUserOffsetX.value, animatedUserOffsetY.value)
                                val targetScale = if (currentAnimScale > 1.2f) minScale else doubleTapScale
                                val size = contentSize
                                if (size.width <= 0f || size.height <= 0f) {
                                    scope.launch {
                                        animatedUserScale.animateTo(targetScale, spring(dampingRatio = 0.8f, stiffness = 400f))
                                        animatedUserOffsetX.snapTo(0f)
                                        animatedUserOffsetY.snapTo(0f)
                                    }
                                    return@detectTapGestures
                                }
                                if (targetScale <= minScale) {
                                    // 恢复原比例
                                    animateToOriginalScale()
                                } else {
                                    // 放大到点击位置
                                    val center = Offset(size.width / 2f, size.height / 2f)
                                    val scaleChange = if (currentAnimScale == 0f) 1f else targetScale / currentAnimScale
                                    val newOffset = (currentAnimOffset + (tapOffset - center) * (1 - scaleChange))
                                    val clampedOffset = clampOffset(newOffset, targetScale, size)
                                    scope.launch {
                                        launch {
                                            animatedUserScale.animateTo(targetScale, spring(dampingRatio = 0.8f, stiffness = 400f))
                                        }
                                        launch {
                                            animatedUserOffsetX.animateTo(clampedOffset.x, spring(dampingRatio = 0.8f, stiffness = 400f))
                                        }
                                        launch {
                                            animatedUserOffsetY.animateTo(clampedOffset.y, spring(dampingRatio = 0.8f, stiffness = 400f))
                                        }
                                    }
                                }
                            },
                            onLongPress = {
                                // 长按用于 HDR 对比和 Live Photo 触发
                                pressStartedAt = SystemClock.uptimeMillis()
                                wasLongPressing = true
                                isPressing = true
                            },
                            onPress = {
                                // 任何触摸开始时记录
                                pressStartedAt = SystemClock.uptimeMillis()
                                tryAwaitRelease()
                                // 如果触发了长按功能，标记防止后续单击
                                if (isHdrComparePressed || isLivePressed) {
                                    wasLongPressing = true
                                }
                                // 释放时结束 HDR/Live 播放
                                isPressing = false
                            }
                        )
                    },
                contentAlignment = Alignment.Center
            ) {
                // 底层：缩略图（立即可见，避免黑屏）
                // 请求构造统一走 deckViewerThumbnailRequest（ui.util）
                AsyncImage(
                    model = deckViewerThumbnailRequest(context, image),
                    contentDescription = null,
                    imageLoader = imageLoader,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize()
                )
            
                // Layout already knows the viewport on the first frame. The animated
                // bounds above are written later and would initially request a 1px decode.
                // During a double tap use the animation destination, not every spring
                // frame. A pinch uses snapTo, so the destination still follows the fingers.
                val hdTarget = viewerDecodeDimension(
                    actualWidth.toInt(), actualHeight.toInt(),
                    maxOf(image.actualWidth, image.actualHeight), animatedUserScale.targetValue
                )
                // 上层：高清图片
                // 注意：只有在长按播放 Live Photo 时才渲染 MotionPhotoPlayer
                // 否则 TextureView 会覆盖底层的 HDR 图片，导致 HDR 效果消失
                Box(modifier = Modifier.fillMaxSize()) {
                    if (hdTarget != null) AsyncImage(
                        model = remember(context, image, hdTarget) {
                            viewerHdRequest(context, image, coil.size.Size(hdTarget, hdTarget))
                        },
                        contentDescription = image.displayName,
                        imageLoader = imageLoader,
                        contentScale = ContentScale.Fit,
                        modifier = Modifier.fillMaxSize(),
                        onState = { state ->
                            if (backdropGateOpen) hdPhotoState = state
                        }
                    )
                
                    // 只有在长按时才显示 MotionPhotoPlayer，避免 TextureView 覆盖 HDR 图片
                    if (motionInfo != null && isLivePressed) {
                        MotionPhotoPlayer(
                            imageUri = image.uri,
                            motionInfo = motionInfo,
                            modifier = Modifier.fillMaxSize(),
                            playWhen = true,
                            playAudio = playMotionSound,
                            volumePercent = motionSoundVolume
                        )
                    }
                }
            }
        }
        }
    )
}

internal fun viewerDecodeDimension(width: Int, height: Int, source: Int, scale: Float): Int? {
    if (width <= 0 || height <= 0 || width == Int.MAX_VALUE || height == Int.MAX_VALUE) return null
    val limit = if (source > 0) minOf(source, 4096) else 4096
    val zoom = if (scale.isFinite()) scale.coerceAtLeast(1f) else 1f
    return (maxOf(width, height) * zoom).toInt().coerceIn(1, limit)
}

private val ViewerControlSize = 48.dp
private val ViewerControlInset = 12.dp
private val ViewerControlGap = 12.dp

@Composable
private fun ViewerControl(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    enabled: Boolean,
    regular: Boolean,
    photo: android.graphics.Bitmap?,
    rect: PhotoDisplayRect?,
    sampled: Boolean,
    modifier: Modifier,
    endInset: Dp
) {
    val control = modifier
        .statusBarsPadding()
        .padding(top = ViewerControlInset, end = endInset)
        .size(ViewerControlSize)
    if (sampled && regular && photo != null && rect != null) {
        ViewerRegularControl(
            modifier = control,
            photo = photo,
            rect = rect,
            icon = remember(icon) { icon.withViewerContrastOutline() },
            label = contentDescription,
            enabled = enabled,
            onClick = onClick
        )
    } else if (sampled) {
        ActionIconButton(
            icon = remember(icon) { icon.withViewerContrastOutline() },
            contentDescription = contentDescription,
            onClick = onClick,
            backgroundColor = Color.Transparent,
            iconColor = Color.Unspecified,
            enabled = enabled,
            modifier = control
        )
    } else {
        IconButton(
            onClick = onClick,
            enabled = enabled,
            modifier = control
                .clip(RoundedCornerShape(if (LocalLiquidGlassEnabled.current) 18.dp else 12.dp))
                .background(Color(0xFF2C2C2E))
        ) {
            Icon(icon, contentDescription = contentDescription, tint = Color.White)
        }
    }
}

/** The viewer's close and share vectors contain flat, filled paths. */
private fun ImageVector.withViewerContrastOutline(): ImageVector {
    val paths = root.filterIsInstance<VectorPath>()
    val outline = SolidColor(Color(0xFF161619))
    val fill = SolidColor(Color.White)
    return ImageVector.Builder(name, defaultWidth, defaultHeight, viewportWidth, viewportHeight).apply {
        // Paint under the glyph so its white silhouette keeps the original width.
        paths.forEach { path ->
            addPath(
                pathData = path.pathData,
                pathFillType = path.pathFillType,
                fill = outline,
                stroke = outline,
                strokeLineWidth = 2.6f,
                strokeLineJoin = StrokeJoin.Round
            )
        }
        paths.forEach { path ->
            addPath(pathData = path.pathData, pathFillType = path.pathFillType, fill = fill)
        }
    }.build()
}

/**
 * 线性插值
 */
private fun lerp(start: Float, end: Float, fraction: Float): Float {
    return start + (end - start) * fraction
}

