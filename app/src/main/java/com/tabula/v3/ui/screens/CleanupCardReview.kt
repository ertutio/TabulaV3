package com.tabula.v3.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import coil.compose.AsyncImage
import com.tabula.v3.data.cleanup.cleanupIdentityKey
import com.tabula.v3.data.model.ImageFile
import com.tabula.v3.data.preferences.SwipeStyle
import com.tabula.v3.di.CoilSetup
import com.tabula.v3.ui.components.SourceRect
import com.tabula.v3.ui.components.SubPageHeader
import com.tabula.v3.ui.components.ViewerOverlay
import com.tabula.v3.ui.components.ViewerState
import com.tabula.v3.ui.theme.LocalIsDarkTheme
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// The cleanup pages use fixed surfaces. The glass theme's gold primary is a filled
// button color, not a readable text color on these light backgrounds.
internal fun cleanupActionColor(dark: Boolean) =
    if (dark) Color(0xFF70B8FF) else Color(0xFF005BBF)

internal fun cleanupSecondaryColor(dark: Boolean) =
    if (dark) Color(0xFFB6B6BC) else Color(0xFF545459)

internal fun cleanupCautionColor(dark: Boolean) =
    if (dark) Color(0xFFFFC078) else Color(0xFF99520D)

@Composable
internal fun cleanupTextButtonColors() = ButtonDefaults.textButtonColors(
    contentColor = cleanupActionColor(LocalIsDarkTheme.current)
)

/** An in-memory edit history for one stable set of candidates. Nothing is moved by a gesture. */
internal class CleanupCardSession(private val images: List<ImageFile>) {
    private val edits = mutableStateListOf<Pair<Int, Boolean>>()
    var index by mutableIntStateOf(0)
        private set
    val canUndo get() = edits.isNotEmpty()

    fun navigate(to: Int) {
        index = to.coerceIn(0, images.size)
    }

    fun change(image: ImageFile, selected: Boolean, toggle: (ImageFile) -> Unit) {
        val at = if (images.getOrNull(index) == image) index else images.indexOf(image)
        if (at < 0) return
        edits += at to selected
        toggle(image)
    }

    fun undo(selectedKeys: Set<String>, toggle: (ImageFile) -> Unit) {
        val (at, wasSelected) = edits.removeLastOrNull() ?: return
        val image = images[at]
        if ((cleanupIdentityKey(image) in selectedKeys) != wasSelected) toggle(image)
        navigate(at)
    }
}

@Composable
internal fun CleanupCardReview(
    title: String,
    images: List<ImageFile>,
    selectedKeys: Set<String>,
    caption: (ImageFile) -> String,
    swipeStyle: SwipeStyle,
    adaptiveCards: Boolean,
    enabled: Boolean,
    onToggle: (ImageFile) -> Unit,
    onConfirm: () -> Unit,
    onExit: () -> Unit,
    reviewScope: List<*> = images
) {
    val dark = LocalIsDarkTheme.current
    val bg = if (dark) Color.Black else Color(0xFFF2F2F7)
    val text = if (dark) Color.White else Color.Black
    val secondary = cleanupSecondaryColor(dark)
    val session = remember(reviewScope) { CleanupCardSession(images) }
    var reviewing by remember(reviewScope) { mutableStateOf(false) }
    var preview by remember(reviewScope) { mutableStateOf<ViewerState?>(null) }
    var submitted by remember { mutableStateOf(false) }
    val selected = remember(images, selectedKeys, reviewing) {
        if (reviewing) images.filter { cleanupIdentityKey(it) in selectedKeys } else emptyList()
    }
    LaunchedEffect(enabled, submitted, selectedKeys, images) {
        if (images.isEmpty() || (submitted && enabled && selectedKeys.isEmpty())) onExit()
        if (enabled) submitted = false else preview = null
    }
    val active = enabled && !submitted && preview == null
    val back: () -> Unit = {
        if (reviewing) reviewing = false else onExit()
    }
    BackHandler(onBack = back)
    preview?.takeIf { enabled }?.let { state ->
        Dialog(
            onDismissRequest = { preview = null },
            properties = DialogProperties(usePlatformDefaultWidth = false)
        ) {
            ViewerOverlay(viewerState = state, onDismiss = { preview = null }, allowShare = false)
        }
    }
    Column(Modifier.fillMaxSize().background(bg).statusBarsPadding().navigationBarsPadding()) {
        SubPageHeader(
            title = if (reviewing) "待清单" else title,
            textColor = text,
            secondaryTextColor = secondary,
            onNavigateBack = back,
            trailing = {
                if (session.canUndo) {
                    TextButton(enabled = active, colors = cleanupTextButtonColors(), onClick = {
                        session.undo(selectedKeys, onToggle)
                        reviewing = false
                    }) { Text("撤销") }
                }
            }
        )
        if (reviewing) {
            val context = LocalContext.current
            val loader = remember(context) { CoilSetup.getImageLoader(context) }
            LazyColumn(Modifier.weight(1f)) {
                items(selected, key = ::cleanupIdentityKey) { image ->
                    Row(
                        Modifier.fillMaxWidth().clickable(enabled = active) {
                            preview = ViewerState(image, SourceRect())
                        }.padding(horizontal = 16.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        AsyncImage(
                            model = image.uri, imageLoader = loader, contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.size(60.dp).clip(RoundedCornerShape(10.dp))
                        )
                        Column(Modifier.weight(1f)) {
                            Text(image.displayName, color = text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(caption(image), color = secondary, fontSize = 13.sp)
                        }
                        TextButton(enabled = active, colors = cleanupTextButtonColors(), onClick = {
                            session.change(image, true, onToggle)
                            if (selected.size == 1) reviewing = false
                        }) { Text("取消选择") }
                    }
                }
            }
            Button(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                enabled = active && selected.isNotEmpty() && selected.size == selectedKeys.size,
                onClick = {
                    submitted = true
                    onConfirm()
                }
            ) { Text("移入回收站（${selected.size} 张）") }
        } else {
            val image = images.getOrNull(session.index)
            val marked = image != null && cleanupIdentityKey(image) in selectedKeys
            if (image == null) {
                Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                    Text("已看完 ${images.size} 张", color = text)
                }
            } else {
                CleanupCardDeck(
                    images = images, index = session.index, caption = caption(image), selected = marked,
                    swipeStyle = swipeStyle, adaptiveCards = adaptiveCards, enabled = active,
                    textColor = text, backgroundColor = bg,
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    onNavigate = session::navigate,
                    onMark = {
                        if (!marked) session.change(it, false, onToggle)
                        true
                    },
                    onPreview = { preview = it }
                )
            }
            if (image != null) {
                Text(if (marked) "已加入待清" else "左右滑动切换，上滑加入待清",
                    color = secondary, fontSize = 13.sp,
                    modifier = Modifier.padding(horizontal = 16.dp))
            }
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(enabled = active, colors = cleanupTextButtonColors(), onClick = {
                    when {
                        image == null -> session.navigate(0)
                        marked -> session.change(image, true, onToggle)
                        else -> {
                            session.change(image, false, onToggle)
                            session.navigate(session.index + 1)
                        }
                    }
                }) { Text(if (image == null) "从头再看" else if (marked) "取消选择" else "加入待清") }
                Button(enabled = active && selectedKeys.isNotEmpty(), onClick = { reviewing = true }) {
                    Text("待清单 · ${selectedKeys.size} 张")
                }
            }
        }
    }
}

internal fun cleanupDateLabel(time: Long, action: String): String =
    if (time > 0L) SimpleDateFormat("yyyy 年 M 月 d 日", Locale.CHINA).format(Date(time)) + " " + action
    else "时间未知"
