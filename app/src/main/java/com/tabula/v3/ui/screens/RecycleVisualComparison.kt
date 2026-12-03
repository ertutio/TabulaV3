package com.tabula.v3.ui.screens

import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.tabula.v3.data.duplicate.RecycleVisualVersions
import com.tabula.v3.data.model.ImageFile
import com.tabula.v3.data.repository.PerceptualHash
import com.tabula.v3.ui.components.PhotoComparisonImage
import com.tabula.v3.ui.components.rememberPhotoComparisonState
import java.text.NumberFormat

@Composable
internal fun RecycleVisualComparison(
    source: ImageFile,
    library: List<ImageFile>,
    excludedKeys: Set<String>,
    onClose: () -> Unit
) {
    val context = LocalContext.current
    val close by rememberUpdatedState(onClose)
    val readHash: suspend (ImageFile) -> Long? = { image ->
        (PerceptualHash.computeDHash(context, image.uri) as? PerceptualHash.HashResult.Success)?.hash
    }
    val comparisonState = rememberPhotoComparisonState()
    var search by remember(source, library, excludedKeys) {
        mutableStateOf<RecycleVisualVersions.SearchResult?>(null)
    }
    val candidates = search?.matches
    var unavailableSource by remember(source, library, excludedKeys) { mutableStateOf(false) }
    var index by remember(source, candidates) { mutableIntStateOf(0) }

    LaunchedEffect(source, library, excludedKeys) {
        val result = RecycleVisualVersions.find(source, library, excludedKeys, readHash)
        search = result
        unavailableSource = result == null
    }

    val target = if (index == 0) source else candidates?.getOrNull(index - 1)
    var showDetails by remember(target, library, excludedKeys) { mutableStateOf(false) }
    var ready by remember(target, library, excludedKeys) { mutableStateOf<ImageFile?>(null) }
    var unavailable by remember(target, library, excludedKeys) { mutableStateOf(false) }
    LaunchedEffect(target, candidates, library, excludedKeys) {
        if (target == null || candidates.isNullOrEmpty()) return@LaunchedEffect
        ready = if (index == 0) {
            source.takeIf { readHash(source) != null }
        } else {
            RecycleVisualVersions.recheck(target, source, library, excludedKeys, readHash)
        }
        unavailable = ready == null
    }

    // Only observe the photos involved in this comparison. A change requires a fresh search.
    val comparedUris = remember(source, candidates) {
        (listOf(source) + candidates.orEmpty()).map { it.uri }.distinct()
    }
    DisposableEffect(context, comparedUris) {
        val resolver = context.contentResolver
        var active = true
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                if (active) close()
            }
        }
        try {
            comparedUris.forEach { resolver.registerContentObserver(it, false, observer) }
        } catch (_: SecurityException) {
            close()
        }
        onDispose {
            active = false
            resolver.unregisterContentObserver(observer)
        }
    }

    Dialog(
        onDismissRequest = onClose,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)
    ) {
        Column(
            Modifier.heightIn(max = LocalConfiguration.current.screenHeightDp.dp)
                .fillMaxSize()
                .background(Color.Black)
                .windowInsetsPadding(WindowInsets.safeDrawing)
        ) {
            val colors = ButtonDefaults.textButtonColors(contentColor = Color.White, disabledContentColor = Color.Gray)
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onClose) {
                    Icon(Icons.AutoMirrored.Outlined.ArrowBack, "返回回收站", tint = Color.White)
                }
                Text(
                    "可能是其他版本",
                    modifier = Modifier.weight(1f),
                    color = Color.White,
                    style = MaterialTheme.typography.titleMedium
                )
                if (search != null) {
                    TextButton(onClick = { showDetails = true }, colors = colors) { Text("详情") }
                }
            }
            if (!candidates.isNullOrEmpty()) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = { index-- }, enabled = index > 0, colors = colors) { Text("上一张") }
                    Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(
                            if (index == 0) "回收站照片" else "图库照片　$index / ${candidates.size}",
                            color = Color.White,
                            style = MaterialTheme.typography.labelLarge
                        )
                        ready?.let { image ->
                            Text(
                                image.bucketDisplayName?.takeIf { it.isNotBlank() } ?: "未知相册",
                                color = Color.LightGray,
                                style = MaterialTheme.typography.bodySmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                    TextButton(onClick = { index++ }, enabled = index < candidates.size, colors = colors) {
                        Text("下一张")
                    }
                }
            }
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                val image = ready
                val message = when {
                    unavailableSource || unavailable -> "这张照片已无法比较"
                    search?.checked == 0 && (search?.unreadable ?: 0) > 0 -> "无法读取待比较的图库照片"
                    candidates?.isEmpty() == true -> "在已检查的图库照片中未找到可能的版本"
                    else -> null
                }
                when {
                    image != null -> PhotoComparisonImage(image, comparisonState, Modifier.fillMaxSize())
                    message != null -> Text(
                        message,
                        Modifier.padding(horizontal = 24.dp),
                        color = Color.White,
                        textAlign = TextAlign.Center
                    )
                    else -> CircularProgressIndicator(color = Color.White)
                }
            }
        }
    }

    val result = search
    if (showDetails && result != null) {
        AlertDialog(
            onDismissRequest = { showDetails = false },
            title = { Text("比较详情") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    ready?.let { image ->
                        Text(image.displayName)
                        val dimensions = if (image.hasDimensionInfo) {
                            "${image.actualWidth} × ${image.actualHeight}"
                        } else "未知尺寸"
                        val bytes = if (image.size > 0) {
                            "${NumberFormat.getIntegerInstance().format(image.size)} 字节"
                        } else "未知大小"
                        Text("$dimensions · $bytes")
                    }
                    val skipped = if (result.unreadable > 0) "，另有 ${result.unreadable} 张无法读取" else ""
                    Text("已检查 ${result.checked} 张$skipped。按日期接近程度最多查找 48 张，显示最多 3 张。")
                    Text("外观相似的照片可能内容不同，删除前请核对。")
                }
            },
            confirmButton = { TextButton(onClick = { showDetails = false }) { Text("完成") } }
        )
    }
}
