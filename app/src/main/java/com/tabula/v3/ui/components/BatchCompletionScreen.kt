package com.tabula.v3.ui.components

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.tabula.v3.R
import com.tabula.v3.ui.theme.LocalIsDarkTheme
import com.tabula.v3.ui.theme.TabulaColors
import com.tabula.v3.ui.util.HapticFeedback

/** Counts are operations, except [reviewed], which counts distinct successfully processed photos. */
data class BatchReceipt(
    val reviewed: Int,
    val created: Int,
    val reused: Int,
    val binned: Int,
    val failed: Int,
    val pending: Int,
    val lastFailure: String? = null
)

@Composable
fun BatchCompletionScreen(
    totalReviewed: Int,
    totalMarked: Int,
    onContinue: () -> Unit,
    onViewMarked: () -> Unit,
    isLoading: Boolean = false,
    modifier: Modifier = Modifier,
    receipt: BatchReceipt? = null,
    onOpenHistory: (() -> Unit)? = null
) {
    val context = LocalContext.current
    val dark = LocalIsDarkTheme.current
    val regular = regularEnabled()
    val surface = if (dark) TabulaColors.CatBlackLight else Color.White
    val textColor = if (dark) Color.White else TabulaColors.CatBlack
    val secondary = if (dark) Color(0xFFBFC1C7) else Color(0xFF52555D)
    val primary = if (dark) TabulaColors.EyeGold else TabulaColors.CatBlack
    val primaryText = if (dark) TabulaColors.CatBlack else Color.White
    val actionShape = RoundedCornerShape(16.dp)
    val panelShape = RoundedCornerShape(20.dp)
    val panel = if (regular) Modifier.regularPanel(photo = null, radius = 20.dp)
        else Modifier.background(surface, panelShape)
    val title = when {
        receipt == null -> "本组浏览结束"
        receipt.pending > 0 -> "整理结果待确认"
        receipt.failed > 0 -> "本组有操作失败"
        else -> "本组整理结果"
    }

    Box(
        modifier = modifier.fillMaxSize()
            .background(if (dark) Color(0xFF101116) else Color(0xFFF2F2F7))
            .verticalScroll(rememberScrollState()),
        contentAlignment = Alignment.Center
    ) {
        Column(
            modifier = Modifier.widthIn(max = 520.dp).fillMaxWidth().padding(20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Image(
                painterResource(R.drawable.cat_seq_01),
                contentDescription = null,
                modifier = Modifier.size(52.dp)
            )
            Text(
                title,
                color = textColor,
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.semantics { heading() }
            )
            Column(
                modifier = Modifier.fillMaxWidth().then(panel).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                if (receipt == null) {
                    ReceiptLine("已浏览 $totalReviewed 张照片", textColor)
                    ReceiptLine("已标记 $totalMarked 张照片", secondary)
                } else {
                    ReceiptLine("已处理 ${receipt.reviewed} 张照片", textColor)
                    ReceiptLine("已归档 ${receipt.created.toLong() + receipt.reused} 次", textColor)
                    ReceiptLine("新建副本 ${receipt.created} 次 · 复用已有副本 ${receipt.reused} 次", secondary)
                    ReceiptLine("已移入回收站 ${receipt.binned} 次", textColor)
                    if (receipt.pending > 0) ReceiptLine("待确认 ${receipt.pending} 次", textColor)
                    if (receipt.failed > 0) {
                        ReceiptLine("失败 ${receipt.failed} 次", textColor)
                        ReceiptLine("再来一组时，优先显示仍可整理的失败照片。", secondary)
                        receipt.lastFailure?.takeIf { it.isNotBlank() }?.let {
                            ReceiptLine("最近一次失败：$it", secondary)
                        }
                    }
                }
            }

            Button(
                onClick = {
                    HapticFeedback.mediumTap(context)
                    onContinue()
                },
                modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
                enabled = !isLoading,
                colors = ButtonDefaults.buttonColors(
                    containerColor = primary,
                    contentColor = primaryText,
                    disabledContainerColor = primary.copy(alpha = 0.6f),
                    disabledContentColor = primaryText.copy(alpha = 0.8f)
                ),
                shape = actionShape
            ) {
                if (isLoading) {
                    CircularProgressIndicator(modifier = Modifier.size(20.dp), color = primaryText, strokeWidth = 2.dp)
                    Spacer(Modifier.width(10.dp))
                    Text(if ((receipt?.pending ?: 0) > 0) "等待操作确认" else "正在准备照片…")
                } else {
                    Text("再来一组", fontWeight = FontWeight.Bold)
                }
            }
            val secondaryColors = ButtonDefaults.buttonColors(containerColor = surface, contentColor = textColor)
            Button(
                onClick = {
                    HapticFeedback.mediumTap(context)
                    onViewMarked()
                },
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                colors = secondaryColors,
                shape = actionShape
            ) {
                Icon(Icons.Outlined.Visibility, contentDescription = null, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(8.dp))
                Text("查看标记")
            }
            if (receipt != null && onOpenHistory != null) {
                Button(
                    onClick = onOpenHistory,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    colors = secondaryColors,
                    shape = actionShape
                ) {
                    Text("整理历史")
                }
            }
        }
    }
}

@Composable
private fun ReceiptLine(text: String, color: Color) {
    Text(text, color = color, style = MaterialTheme.typography.bodyMedium)
}
