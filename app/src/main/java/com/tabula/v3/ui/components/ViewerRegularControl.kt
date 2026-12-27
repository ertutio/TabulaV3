package com.tabula.v3.ui.components

import android.graphics.Bitmap
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.tabula.v3.ui.components.liquidglass.LiquidGlassBackdropSpec
import com.tabula.v3.ui.components.liquidglass.PhotoDisplayRect

private val ControlRadius = 15.dp
private val ControlBackdrop = LiquidGlassBackdropSpec(13.dp, 5.dp, .02f, 18.dp)

@Composable
internal fun ViewerRegularControl(
    modifier: Modifier,
    photo: Bitmap,
    rect: PhotoDisplayRect,
    icon: ImageVector,
    label: String,
    enabled: Boolean,
    onClick: () -> Unit
) {
    val press = remember { RegularPress() }
    val focused by press.source.collectIsFocusedAsState()
    var center by remember { mutableStateOf(Offset.Unspecified) }
    val bright = remember(photo, rect, center) { brightBehind(photo, rect, center) }
    val ink = if (bright) Color.Black else Color.White
    val shape = remember { RoundedCornerShape(ControlRadius) }
    val config = remember {
        compactActionGlassConfig(true).copy(
            cornerRadius = ControlRadius, borderAlpha = .45f, surfaceAlpha = .16f,
            subtleMotionEnabled = false
        )
    }
    Box(
        modifier.onGloballyPositioned {
            center = it.positionInRoot() + Offset(it.size.width / 2f, it.size.height / 2f)
        }.then(press.observe(enabled))
            .clickable(press.source, null, enabled, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        // Deform the lens independently of the glyph, focus outline and hit bounds.
        PhysicalLiquidGlassBox(
            modifier = Modifier.matchParentSize().then(press.surface(ControlRadius, enabled)).drawWithContent {
                drawContent()
                val corner = CornerRadius(ControlRadius.toPx())
                drawRoundRect(if (bright) Color(0x990F1B2E) else Color(0x77334059), cornerRadius = corner)
                drawRoundRect(ink.copy(.32f), cornerRadius = corner, style = Stroke(1.dp.toPx()))
            },
            shape = shape,
            config = config,
            backdropState = LocalLiquidGlassBackdrop.current,
            backdropSpec = ControlBackdrop
        ) {}
        if (focused) {
            Box(Modifier.matchParentSize().drawWithContent {
                val inset = 2.dp.toPx()
                val outlineSize = androidx.compose.ui.geometry.Size(size.width - 2 * inset, size.height - 2 * inset)
                val corner = CornerRadius(ControlRadius.toPx() - inset)
                drawRoundRect(Color.Black, Offset(inset, inset), outlineSize, corner, style = Stroke(4.dp.toPx()))
                drawRoundRect(Color.White, Offset(inset, inset), outlineSize, corner, style = Stroke(2.dp.toPx()))
            })
        }
        Icon(icon, label, Modifier.size(24.dp), tint = Color.Unspecified)
    }
}

// Nine software thumbnail pixels per settled position. Never read back a GPU bitmap.
private fun brightBehind(photo: Bitmap, rect: PhotoDisplayRect, center: Offset): Boolean {
    if (center == Offset.Unspecified || !rect.isValid || photo.isRecycled ||
        photo.config == Bitmap.Config.HARDWARE
    ) return false
    val u = (center.x - rect.left) / rect.width
    val v = (center.y - rect.top) / rect.height
    if (u !in 0f..1f || v !in 0f..1f) return false
    var sum = 0f
    for (i in -1..1) for (j in -1..1) {
        val x = ((u * photo.width).toInt() + i * 6).coerceIn(0, photo.width - 1)
        val y = ((v * photo.height).toInt() + j * 6).coerceIn(0, photo.height - 1)
        sum += Color(photo.getPixel(x, y)).luminance()
    }
    return sum > 9 * .38f
}
