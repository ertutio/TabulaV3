package com.tabula.v3.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.unit.dp
import com.tabula.v3.data.model.ImageFile
import com.tabula.v3.data.repository.HistoryItem
import com.tabula.v3.data.repository.OrganizerHistory
import com.tabula.v3.ui.components.regularAccent
import com.tabula.v3.ui.components.regularEnabled
import kotlinx.coroutines.CancellationException
import java.text.DateFormat
import java.util.Date

@Composable
internal fun OrganizerHistoryDialog(
    onDismiss: () -> Unit,
    restore: (List<ImageFile>) -> Unit,
    historyRevision: Int = 0
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val wide = LocalConfiguration.current.screenWidthDp >= 600
    val accent = if (regularEnabled()) regularAccent() else MaterialTheme.colorScheme.primary
    val actions = ButtonDefaults.textButtonColors(contentColor = accent)
    var entries by remember { mutableStateOf<List<HistoryItem>?>(null) }
    var message by remember { mutableStateOf("正在核对回收站…") }
    var revision by remember { mutableIntStateOf(0) }
    val format = remember { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT) }
    LaunchedEffect(revision, historyRevision) {
        entries = null
        message = "正在核对回收站…"
        try {
            entries = OrganizerHistory.read(context)
            message = "暂无整理记录"
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            message = "核对失败，请检查照片权限和存储空间后重试"
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = !wide),
        title = { CompositionLocalProvider(LocalDensity provides density) { Text("整理历史") } },
        text = {
            // The platform dialog owns another Compose root. Keep the caller's
            // font scale and dp metrics in every slot, including the actions.
            CompositionLocalProvider(LocalDensity provides density) {
                LazyColumn(Modifier.fillMaxWidth().heightIn(max = 480.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    item { Text("显示当前回收站批次和最近 100 次划卡归档、恢复结果。核对不会删除照片。撤销移入会让照片重新出现在图库，归档副本会保留。") }
                    if (entries.isNullOrEmpty()) item { Text(message) }
                    items(entries.orEmpty()) { entry ->
                        HorizontalDivider()
                        Spacer(Modifier.height(8.dp))
                        Text(format.format(Date(entry.time)), style = MaterialTheme.typography.labelMedium)
                        Text(entry.title, style = MaterialTheme.typography.titleSmall)
                        Text(entry.detail)
                        if (entry.rows.isNotEmpty()) {
                            TextButton(onClick = { onDismiss(); restore(entry.rows) }, colors = actions) {
                                Text("撤销移入 · ${entry.rows.size} 张")
                            }
                        }
                    }
                }
            }
        },
        dismissButton = {
            CompositionLocalProvider(LocalDensity provides density) {
                TextButton(onClick = { revision++ }, colors = actions) { Text("重新核对") }
            }
        },
        confirmButton = {
            CompositionLocalProvider(LocalDensity provides density) {
                TextButton(onClick = onDismiss, colors = actions) { Text("关闭") }
            }
        }
    )
}
