package com.tabula.v3.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
internal fun InterfaceStyleChoice(glass: Boolean, ink: Color, onChoice: (Boolean) -> Unit) {
    val accent = if (ink.luminance() > .5f) Color(0xFF87C5FF) else Color(0xFF095DBB)
    Column(Modifier.fillMaxWidth().padding(16.dp)) {
        Text("界面风格", color = ink, fontSize = 17.sp, fontWeight = FontWeight.Medium)
        Spacer(Modifier.height(10.dp))
        Row(Modifier.fillMaxWidth().selectableGroup().height(IntrinsicSize.Min),
            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            for (sample in listOf(false, true)) {
                val active = sample == glass
                val shape = RoundedCornerShape(16.dp)
                Column(Modifier.weight(1f).fillMaxHeight().clip(shape)
                    .background(if (active) accent.copy(alpha = .09f) else ink.copy(alpha = .04f))
                    .border(if (active) 2.dp else 1.dp, if (active) accent else ink.copy(alpha = .16f), shape)
                    .selectable(active, role = Role.RadioButton) { onChoice(sample) }
                    .padding(8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    // 同一幅配色上的两种控件底板，示意遮盖程度。
                    Box(Modifier.fillMaxWidth().height(46.dp).clip(RoundedCornerShape(10.dp))
                        .background(Brush.linearGradient(listOf(Color(0xFF32649F), Color(0xFF93D6CA), Color(0xFFF2B776)))),
                        contentAlignment = Alignment.Center) {
                        val pill = RoundedCornerShape(12.dp)
                        Row(Modifier.background(Color.White.copy(alpha = if (sample) .46f else 1f), pill)
                            .border(1.dp, Color.White.copy(alpha = .7f), pill).padding(9.dp),
                            horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            repeat(3) { Box(Modifier.size(5.dp).background(Color(0xFF213248), pill)) }
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (active) Icon(Icons.Rounded.Check, null, Modifier.size(18.dp), tint = accent)
                        Text(if (sample) "液态玻璃" else "经典", color = ink, fontSize = 15.sp)
                    }
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        Text(if (glass) "部分控件透出照片色彩，按下时轻微回弹。" else "控件使用简洁的底色。可随时在设置中更改。",
            fontSize = 14.sp, color = ink.copy(alpha = .8f))
    }
}
