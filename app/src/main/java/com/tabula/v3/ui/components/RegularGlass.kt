package com.tabula.v3.ui.components

import android.animation.ValueAnimator
import android.graphics.Bitmap
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.unit.*
import com.tabula.v3.ui.theme.LocalIsDarkTheme

// Observe only. Clickable owns cancellation, accessibility and the stable hit bounds.
internal class RegularPress {
    val source = MutableInteractionSource()
    private var point by mutableStateOf(Offset.Unspecified)

    fun observe(enabled: Boolean) = Modifier.pointerInput(enabled) {
        if (enabled) awaitPointerEventScope {
            while (true) {
                val change = awaitPointerEvent(PointerEventPass.Initial).changes.first()
                if (change.pressed) point = change.position
            }
        }
    }

    @Composable
    fun surface(radius: Dp, enabled: Boolean = true, light: Boolean = false): Modifier {
        if (!enabled) return Modifier
        val pressed by source.collectIsPressedAsState()
        val motion = ValueAnimator.areAnimatorsEnabled()
        val stretch by animateFloatAsState(if (motion && pressed) 1f else 0f,
            spring(dampingRatio = .68f, stiffness = 390f), label = "regularPress")
        return Modifier.graphicsLayer {
            scaleX = 1f + .045f * stretch
            scaleY = 1f - .055f * stretch
        }.drawWithContent {
            drawContent()
            val corner = androidx.compose.ui.geometry.CornerRadius(radius.toPx())
            val ink = if (light) Color(0xFF265280) else Color.White
            if (!motion && pressed) drawRoundRect(ink.copy(.09f), cornerRadius = corner)
            else if (stretch > 0f) {
                val spot = if (point == Offset.Unspecified) center else point
                drawRoundRect(Brush.radialGradient(
                    listOf(ink.copy(.19f * stretch.coerceAtMost(1f)), Color.Transparent),
                    spot, size.minDimension * .48f
                ), cornerRadius = corner)
            }
        }
    }
}

// Use three single colour samples, never read hardware pixels back to the CPU.
// The photo itself is neither repositioned nor drawn behind the controls.
@Composable
internal fun Modifier.regularPanel(photo: Bitmap?, radius: Dp): Modifier {
    val dark = LocalIsDarkTheme.current
    val shape = RoundedCornerShape(radius)
    val ink = if (dark) Color.White else Color(0xFF203450)
    val base = if (dark) Color(0xFF1B2331) else Color(0xFFE9F0FA)
    val image = remember(photo) { photo?.takeUnless { it.isRecycled }?.asImageBitmap() }
    val amount = remember(photo) { androidx.compose.animation.core.Animatable(0f) }
    LaunchedEffect(image) { if (image != null) amount.animateTo(.11f) }
    return shadow(7.dp, shape, ambientColor = Color.Black.copy(.24f),
        spotColor = Color.Black.copy(.24f)).clip(shape).background(base)
        .drawBehind {
            if (image != null && photo != null && !photo.isRecycled &&
                (photo.config != Bitmap.Config.HARDWARE || drawContext.canvas.nativeCanvas.isHardwareAccelerated)) {
                for (i in 1..3) drawImage(image, srcOffset = IntOffset(image.width*i/4,image.height/3),
                    srcSize = IntSize(1,1), dstSize = IntSize(size.width.toInt(),size.height.toInt()),
                    alpha = amount.value, filterQuality = FilterQuality.None)
            }
        }.background(Brush.verticalGradient(listOf(Color.White.copy(if (dark) .09f else .48f), Color.Transparent)))
        .border(1.dp, ink.copy(if (dark) .24f else .13f),shape)
}

@Composable
internal fun RegularTool(icon: ImageVector, label: String, color: Color, enabled: Boolean,
                         modifier: Modifier, onClick: () -> Unit) {
    val press = remember { RegularPress() }
    val dark = LocalIsDarkTheme.current
    val focused by press.source.collectIsFocusedAsState()
    Box(modifier.size(48.dp).alpha(if (enabled) 1f else .42f)
        .then(press.observe(enabled))
        .clickable(press.source, null, enabled, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center) {
        // The enclosing toolbar supplies the only resting surface. The local
        // response is below the symbol and never changes its hit target.
        Box(Modifier.matchParentSize().then(press.surface(15.dp, light = !dark))
            .then(if (focused) Modifier.background(color.copy(.13f), RoundedCornerShape(15.dp)) else Modifier))
        Icon(icon,label,Modifier.size(24.dp),tint = color)
    }
}


@Composable
internal fun regularEnabled() = LocalLiquidGlassEnabled.current && android.os.Build.VERSION.SDK_INT >= 35

@Composable
internal fun regularAccent() = if (LocalIsDarkTheme.current) Color(0xFFA6D4FF) else Color(0xFF155889)

// Use stable type and hit bounds for long rows. Only the wash responds to touch.
@Composable
internal fun Modifier.regularRow(onClick: () -> Unit, checked: Boolean? = null): Modifier {
    if (!regularEnabled()) return clickable(onClick = onClick)
    val press = remember { RegularPress() }
    val down by press.source.collectIsPressedAsState()
    val focused by press.source.collectIsFocusedAsState()
    val accent = regularAccent()
    return then(if (checked != null) Modifier.semantics { selected = checked } else Modifier)
        .then(press.observe(true))
        .clickable(press.source, null, onClick = onClick)
        .drawBehind {
            if (checked == true || focused) drawRect(accent.copy(.10f))
            if (down) drawRect(accent.copy(.09f))
        }
}
