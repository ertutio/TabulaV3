package com.tabula.v3.ui.screens

import android.content.Context
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.tabula.v3.data.preferences.BackupMatches
import com.tabula.v3.data.preferences.BackupRollbackFailure
import com.tabula.v3.data.preferences.OrganizerBackup
import com.tabula.v3.data.preferences.OrganizerBackupTransfer
import com.tabula.v3.ui.theme.LocalIsDarkTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private class SaveBackup : ActivityResultContracts.CreateDocument("application/json") {
    override fun createIntent(context: Context, input: String): Intent =
        super.createIntent(context, input).putExtra(Intent.EXTRA_LOCAL_ONLY, true)
}

private class OpenBackup : ActivityResultContracts.OpenDocument() {
    override fun createIntent(context: Context, input: Array<String>): Intent =
        super.createIntent(context, input).putExtra(Intent.EXTRA_LOCAL_ONLY, true)
}

@Composable
fun OrganizerBackupSection(onRestored: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val transfer = remember(context) { OrganizerBackupTransfer(context) }
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf<String?>(null) }
    var scan by remember { mutableStateOf<Job?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    var preview by remember { mutableStateOf<OrganizerBackup?>(null) }
    var matches by remember { mutableStateOf<BackupMatches?>(null) }

    fun <T> operate(label: String, failure: String, work: suspend () -> T, done: (T) -> Unit): Job {
        busy = label
        return scope.launch {
            try {
                done(withContext(Dispatchers.IO) { work() })
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: BackupRollbackFailure) {
                notice = "存储写入失败，无法确认设置已恢复原状。请检查可用空间，重新打开应用核对设置。"
            } catch (_: Exception) {
                notice = failure
            } finally {
                busy = null
                scan = null
            }
        }
    }

    val save = rememberLauncherForActivityResult(remember { SaveBackup() }) { uri ->
        if (uri != null) operate("正在生成并校验备份…", "导出或校验失败，请勿使用该文件。请检查空间和写入权限。",
            { transfer.export(uri) }) { notice = it }
    }
    val open = rememberLauncherForActivityResult(remember { OpenBackup() }) { uri ->
        if (uri != null) operate("正在检查文件…", "无法读取备份。请检查文件版本、完整性和访问权限。",
            { transfer.read(uri) }) {
            matches = null
            preview = it
        }
    }

    val colors = MaterialTheme.colorScheme
    SectionHeader("整理数据备份", colors.onSurface)
    SettingsGroup(if (LocalIsDarkTheme.current) Color(0xFF1C1C1E) else Color.White) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
            Text(
                "备份偏好、查看次数、常用图集和长期保留记录，不含原图。文件含图集名称摘要和照片内容摘要，未加密，请妥善保管。",
                style = MaterialTheme.typography.bodyMedium, color = colors.onSurface
            )
            val actionInk = if (com.tabula.v3.ui.components.regularEnabled())
                com.tabula.v3.ui.components.regularAccent() else Color.Unspecified
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                TextButton(onClick = {
                    runCatching { save.launch("Tabula-" + System.currentTimeMillis() + ".json") }
                        .onFailure { notice = "未找到可用的文件选择器。" }
                }) { Text("导出备份", color = actionInk) }
                TextButton(onClick = {
                    runCatching { open.launch(arrayOf("application/json", "application/octet-stream")) }
                        .onFailure { notice = "未找到可用的文件选择器。" }
                }) { Text("从文件恢复", color = actionInk) }
            }
        }
    }
    busy?.let { message ->
        AlertDialog(onDismissRequest = {}, text = { Text(message) }, confirmButton = {
            scan?.let { job -> TextButton(onClick = { job.cancel() }) { Text("取消查找") } }
        })
        return
    }
    notice?.let {
        AlertDialog(onDismissRequest = { notice = null }, text = { Text(it) },
            confirmButton = { TextButton(onClick = { notice = null }) { Text("知道了") } })
        return
    }
    preview?.let { file ->
        BackupPreview(file, matches, onDismiss = { preview = null }, onMatch = {
            scan = operate("正在本机比对照片内容…", "比对失败，未更改本机数据。",
                { transfer.match(file) }) { matches = it }
        }, onRestore = { selection ->
            preview = null
            operate("正在核对并恢复…", "恢复失败。请检查照片是否变化、访问权限和可用空间。",
                { transfer.restore(file, selection) }) {
                onRestored()
                notice = "已恢复设置，新增或保留所选记录。请完全退出并重新打开应用，让所有设置生效。"
            }
        })
    }
}

@Composable
private fun BackupPreview(
    file: OrganizerBackup,
    matches: BackupMatches?,
    onDismiss: () -> Unit,
    onMatch: () -> Unit,
    onRestore: (BackupMatches) -> Unit
) {
    var pins by remember(file) { mutableStateOf(emptySet<String>()) }
    var photos by remember(file) { mutableStateOf(emptySet<String>()) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("确认恢复整理数据") },
        text = {
            LazyColumn(Modifier.heightIn(max = 380.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                item {
                    Text("将覆盖 " + file.settings.size + " 项偏好，包括主题、声音、卡片、图集标签与排序。累计查看 " +
                        file.reviewed + " 张，与本机取较大值。")
                }
                item {
                    Text("请只恢复可信的备份。不修改照片、回收站、删除策略或联网授权。清理断点与识别记录不会迁移。")
                }
                if (file.pins.isNotEmpty() || file.kept.isNotEmpty()) {
                    item {
                        Text("常用图集 " + file.pins.size + " 个，长期保留 " + file.kept.size +
                            " 张。只添加手动勾选的记录，保留本机原有记录。")
                    }
                    if (matches == null) {
                        item {
                            Text("查找会在本机读取大小相同的照片并比对内容。也可直接恢复偏好和查看次数。")
                            TextButton(onClick = onMatch) { Text("查找本机匹配项") }
                        }
                    } else {
                        item {
                            Text("仅列出本机同名的可见图集和内容唯一匹配的照片。请逐项核对。共找到 " +
                                (matches.pins.size + matches.photos.size) + " 项。")
                        }
                        items(matches.pins.sorted()) { name ->
                            BackupChoice("常用图集 · $name", name in pins) {
                                pins = if (it) pins + name else pins - name
                            }
                        }
                        items(matches.photos.keys.toList()) { key ->
                            val photo = matches.photos.getValue(key)
                            BackupChoice("长期保留 · " + photo.bucketDisplayName + " / " + photo.displayName,
                                key in photos) { photos = if (it) photos + key else photos - key }
                        }
                    }
                }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
        confirmButton = {
            TextButton(onClick = {
                onRestore(BackupMatches(pins, matches?.photos.orEmpty().filterKeys { it in photos }))
            }) { Text("确认恢复") }
        }
    )
}

@Composable
private fun BackupChoice(label: String, checked: Boolean, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().toggleable(checked, role = Role.Checkbox, onValueChange = change)
        .padding(vertical = 10.dp)) {
        Checkbox(checked, onCheckedChange = null)
        Text(label, Modifier.padding(start = 10.dp))
    }
}
