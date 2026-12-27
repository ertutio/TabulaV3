package com.tabula.v3.ui.components

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.GridView
import androidx.compose.material.icons.outlined.Style
import androidx.compose.material3.Icon
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.ui.draw.shadow
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tabula.v3.ui.theme.LocalIsDarkTheme
import com.tabula.v3.ui.util.HapticFeedback

/**
 * 模式切换器组件
 * 
 * 用于在照片浏览模式和图集管理模式之间切换的胶囊形切换按钮。
 * 采用 iOS 风格的分段控件设计。
 */
@Composable
fun ModeToggle(
    isAlbumMode: Boolean,
    onModeChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    photo: android.graphics.Bitmap? = null
) {
    if (LocalLiquidGlassEnabled.current) {
        RegularNavigation(isAlbumMode, onModeChange, modifier, photo)
        return
    }
    val context = LocalContext.current
    val isDarkTheme = LocalIsDarkTheme.current
    
    // 容器背景色：iOS 风格 - 高透明度，让背景内容透过来
    val containerTint = if (isDarkTheme) {
        Color(0xFFFFFFFF).copy(alpha = 0.18f)
    } else {
        Color.White.copy(alpha = 0.72f)
    }

    // 高光：深色模式下禁用，保持扁平 2D 风格
    val highlightBrush = if (isDarkTheme) {
        androidx.compose.ui.graphics.Brush.verticalGradient(
            colors = listOf(Color.Transparent, Color.Transparent)
        )
    } else {
        androidx.compose.ui.graphics.Brush.verticalGradient(
            colors = listOf(
                Color.White.copy(alpha = 0.45f),
                Color.White.copy(alpha = 0.08f)
            )
        )
    }
    
    // 边框：深色模式下几乎无边框，保持扁平
    val borderBrush = if (isDarkTheme) {
        androidx.compose.ui.graphics.Brush.verticalGradient(
            colors = listOf(
                Color.Transparent,
                Color.Transparent
            )
        )
    } else {
        androidx.compose.ui.graphics.Brush.verticalGradient(
            colors = listOf(
                Color.White.copy(alpha = 0.8f),
                Color.White.copy(alpha = 0.2f)
            )
        )
    }

    // 滑块颜色：iOS 风格 - 深色滑块与透明容器形成对比
    val selectedBgColor = if (isDarkTheme) {
        Color(0xFF48484A)
    } else {
        Color(0xFFF2F2F7).copy(alpha = 0.9f)
    }
    
    val textColor = if (isDarkTheme) Color.White else Color.Black
    val unselectedTextColor = Color.Gray

    // 滑块动画
    val segmentWidth = 80.dp
    // 字体排版
    val fontSize = 15.sp

    val offsetX by animateDpAsState(
        targetValue = if (isAlbumMode) segmentWidth else 0.dp,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioMediumBouncy,
            stiffness = Spring.StiffnessMedium
        ),
        label = "toggle_offset"
    )

    // 深色模式下减少阴影，保持扁平
    val shadowElevation = if (isDarkTheme) 2.dp else 12.dp
    val shadowAlpha = if (isDarkTheme) 0.05f else 0.15f
    
    AdaptiveGlass(
        modifier = modifier
            .shadow(
                elevation = shadowElevation,
                shape = RoundedCornerShape(100),
                spotColor = Color.Black.copy(alpha = shadowAlpha),
                ambientColor = Color.Black.copy(alpha = shadowAlpha * 0.6f)
            ),
        shape = RoundedCornerShape(100),
        blurRadius = if (isDarkTheme) 16.dp else 20.dp,  // 性能优化：降低模糊半径，减少GPU开销
        tint = containerTint,
        borderBrush = borderBrush,
        borderWidth = if (isDarkTheme) 0.dp else 1.dp,
        highlightBrush = highlightBrush,
        noiseAlpha = if (isDarkTheme) 0f else 0.06f,
        backdropConfig = BackdropLiquidGlassConfig.Bar.copy(cornerRadius = 100.dp),
        contentAlignment = Alignment.CenterStart
    ) {
        Box(
            modifier = Modifier.padding(4.dp),
            contentAlignment = Alignment.CenterStart
        ) {
        // 滑动选中背景 - 深色模式下无阴影，保持扁平
        Box(
            modifier = Modifier
                .offset(x = offsetX)
                .width(segmentWidth)
                .then(
                    if (isDarkTheme) Modifier else Modifier.shadow(
                        elevation = 2.dp,
                        shape = RoundedCornerShape(100),
                        spotColor = Color.Black.copy(alpha = 0.1f)
                    )
                )
                .clip(RoundedCornerShape(100))
                .background(selectedBgColor)
                .padding(vertical = 8.dp)
        ) {
             Text(text = " ", fontSize = fontSize) // Placeholder
        }

        // 按钮
        Row {
            // 卡片模式
            Box(
                modifier = Modifier
                    .width(segmentWidth)
                    .clip(RoundedCornerShape(100))
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null
                    ) {
                        if (isAlbumMode) {
                            HapticFeedback.lightTap(context)
                            onModeChange(false)
                        }
                    }
                    .padding(vertical = 8.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "卡片",
                    fontSize = fontSize,
                    fontWeight = if (!isAlbumMode) FontWeight.SemiBold else FontWeight.Medium,
                    color = if (!isAlbumMode) textColor else unselectedTextColor
                )
            }

            // 图库模式
            Box(
                modifier = Modifier
                    .width(segmentWidth)
                    .clip(RoundedCornerShape(100))
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null
                    ) {
                        if (!isAlbumMode) {
                            HapticFeedback.lightTap(context)
                            onModeChange(true)
                        }
                    }
                    .padding(vertical = 8.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "图库",
                    fontSize = fontSize,
                    fontWeight = if (isAlbumMode) FontWeight.SemiBold else FontWeight.Medium,
                    color = if (isAlbumMode) textColor else unselectedTextColor
                )
            }
        }
        }
    }
}
@Composable
private fun RegularNavigation(album: Boolean, change: (Boolean) -> Unit, modifier: Modifier, photo: android.graphics.Bitmap?) {
    val dark = LocalIsDarkTheme.current
    val context = LocalContext.current
    val width = (100 * LocalDensity.current.fontScale.coerceIn(1f,1.35f)).dp
    val pill = RoundedCornerShape(50)
    val ink = if (dark) Color.White else Color(0xFF142039)
    val accent = if (dark) Color(0xFFB6D9FF) else Color(0xFF084C9B)
    val target = if (album) 1f else 0f
    val progress by animateFloatAsState(target, spring(.93f, 460f), label = "homeMode")
    val move = android.animation.ValueAnimator.areAnimatorsEnabled()
    Box(modifier.widthIn(max = width * 2 + 10.dp).regularPanel(photo, 50.dp).padding(5.dp)) {
        val direction = if (androidx.compose.ui.platform.LocalLayoutDirection.current == androidx.compose.ui.unit.LayoutDirection.Ltr) 1 else -1
        Box(Modifier.matchParentSize().graphicsLayer {
            translationX = direction * (if (move) progress else target) * size.width / 2
        }) {
            Box(Modifier.fillMaxHeight().fillMaxWidth(.5f).shadow(3.dp,pill)
                .background(Brush.verticalGradient(if (dark) listOf(Color(0xFF415672), Color(0xFF2D405C))
                    else listOf(Color.White, Color(0xFFE5F1FF))),pill)
                .border(1.dp, accent.copy(.26f),pill))
        }
        Row(Modifier.selectableGroup()) {
            for (gallery in listOf(false,true)) {
                val selected = album == gallery
                val press = remember { RegularPress() }
                val tint = if (selected) accent else ink.copy(.82f)
                Box(Modifier.weight(1f).heightIn(min = 48.dp)
                    .then(press.observe(true)).selectable(selected, press.source, null, role = Role.Tab) {
                        if (gallery != album) {
                            HapticFeedback.lightTap(context)
                            change(gallery)
                        }
                    }, contentAlignment = Alignment.Center) {
                    Box(Modifier.matchParentSize().then(press.surface(40.dp, light = !dark))
                        .background(tint.copy(.025f),pill))
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (LocalDensity.current.fontScale <= 1.4f) {
                            Icon(if (gallery) Icons.Outlined.GridView else Icons.Outlined.Style,
                                null,Modifier.size(19.dp),tint = tint)
                        }
                        Text(if (gallery) "图库" else "卡片",color = tint, fontSize = 15.sp,
                            maxLines = 1, fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium)
                    }
                }
            }
        }
    }
}
