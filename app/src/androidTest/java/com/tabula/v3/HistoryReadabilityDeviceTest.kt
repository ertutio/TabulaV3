package com.tabula.v3

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import android.view.WindowInsets
import android.view.inspector.WindowInspector
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.tabula.v3.data.model.Album
import com.tabula.v3.data.repository.OrganizerHistory
import com.tabula.v3.data.repository.RecycleBinManager
import com.tabula.v3.data.repository.RecycleBinStorage
import com.tabula.v3.ui.components.AlbumEditDialog
import com.tabula.v3.ui.components.AlbumSelectionSheet
import com.tabula.v3.ui.screens.OrganizerHistoryDialog
import com.tabula.v3.ui.theme.TabulaTheme
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

@RunWith(AndroidJUnit4::class)
class HistoryReadabilityDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val ins get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = ins.targetContext
    private val help = "显示当前回收站批次和最近 100 次划卡归档、恢复结果。核对不会删除照片。撤销移入会让照片重新出现在图库，归档副本会保留。"

    private enum class Layout(val scale: Float, val landscape: Boolean) {
        PORTRAIT(1f, false), NARROW(1.8f, false), LANDSCAPE(1.8f, true)
    }

    @Test fun portraitLight() = history(Layout.PORTRAIT, dark = false)
    @Test fun portraitDark() = history(Layout.PORTRAIT, dark = true)
    @Test fun narrowLargeLight() = history(Layout.NARROW, dark = false)
    @Test fun narrowLargeDark() = history(Layout.NARROW, dark = true)
    @Test fun landscapeLargeLight() = history(Layout.LANDSCAPE, dark = false)
    @Test fun landscapeLargeDark() = history(Layout.LANDSCAPE, dark = true)

    private fun history(layout: Layout, dark: Boolean) {
        checkDevice()
        inOrientation(layout.landscape) { window ->
            val fixture = "history-readability-${UUID.randomUUID()}"
            val isolatedHistoryReads = AtomicInteger()
            val storage = object : ContextWrapper(context) {
                override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
                    if (name != "organizer_history") return super.getSharedPreferences(name, mode)
                    isolatedHistoryReads.incrementAndGet()
                    return super.getSharedPreferences(fixture, mode)
                }
            }
            val bin = RecycleBinManager(EmptyBin(), EmptyBin())
            val longTitle = "归档核对结果 · 迁移旅行照片与家庭影像记录图集 · 可追踪的长标题末尾"
            val longDetail = "原图已保留。请先核对照片访问权限，再检查副本记录和存储空间。"
            val afterRecheck = "重新核对后读取到的新测试记录"
            val label = "history-${layout.name.lowercase()}-${if (dark) "dark" else "light"}"
            var seededReads = 0
            var dialogCallerContextIsFixture = false
            RecycleBinManager.overrideForDebugTest(bin)
            try {
                runBlocking {
                    check(OrganizerHistory.record(storage, longTitle, longDetail))
                    for (i in 1..6) check(OrganizerHistory.record(storage, "测试整理记录 $i", "设备测试"))
                }
                seededReads = isolatedHistoryReads.get()
                var dismissed = false
                compose.setContent {
                    var show by remember { mutableStateOf(true) }
                    val host = LocalDensity.current
                    val density = if (layout == Layout.NARROW) {
                        Density(maxOf(host.density, window.width() / 320f), layout.scale)
                    } else Density(host.density, layout.scale)
                    CompositionLocalProvider(LocalDensity provides density, LocalContext provides storage) {
                        TabulaTheme(darkTheme = dark, liquidGlassEnabled = true) {
                            dialogCallerContextIsFixture = LocalContext.current === storage
                            if (show) OrganizerHistoryDialog(
                                onDismiss = { dismissed = true; show = false },
                                restore = { error("An empty fixture bin cannot contain restorable photos") }
                            )
                        }
                    }
                }
                awaitDialogWindow()
                val title = textLayout("整理历史", layout.scale)
                Log.i("HistoryReadability", "stage=$label fixtureContext=$dialogCallerContextIsFixture " +
                    "fixturePreferenceOpensAfterSeed=${isolatedHistoryReads.get() - seededReads}")
                if (layout == Layout.NARROW) check(window.width() / title.layoutInput.density.density <= 321f)
                textLayout(help, layout.scale)
                assertActions(layout.scale)
                capture("$label-top")

                val list = compose.onNode(hasScrollAction())
                list.performScrollToNode(hasText(longTitle))
                compose.onNodeWithText(longTitle).performScrollTo()
                val detailTitle = textLayout(longTitle, layout.scale)
                if (layout == Layout.NARROW) check(detailTitle.lineCount > 1)
                list.performScrollToNode(hasText(longDetail))
                compose.onNodeWithText(longDetail).performScrollTo()
                textLayout(longDetail, layout.scale)
                assertActions(layout.scale)
                capture("$label-scrolled")

                runBlocking { check(OrganizerHistory.record(storage, afterRecheck, "确认重新核对确实刷新内容")) }
                compose.onNodeWithText(afterRecheck).assertDoesNotExist()
                compose.onNodeWithText("重新核对").performTouchInput { click() }
                list.performScrollToIndex(1)
                compose.waitUntil(10_000) { compose.onAllNodes(hasText(afterRecheck)).fetchSemanticsNodes().isNotEmpty() }
                textLayout(afterRecheck, layout.scale)
                compose.onNodeWithText("关闭").performTouchInput { click() }
                compose.runOnIdle { check(dismissed) }
                compose.onNodeWithText("整理历史").assertDoesNotExist()
            } catch (failure: Throwable) {
                runCatching {
                    Log.i("HistoryReadability", "stage=$label fixtureContext=$dialogCallerContextIsFixture " +
                        "fixturePreferenceOpensAfterSeed=${isolatedHistoryReads.get() - seededReads} ${windowEvidence()}")
                    awaitDialogWindow()
                    capture("$label-failed")
                }.exceptionOrNull()?.let(failure::addSuppressed)
                throw failure
            } finally {
                RecycleBinManager.overrideForDebugTest(null)
                check(context.deleteSharedPreferences(fixture) || !context.getSharedPreferences(fixture, 0).contains("events"))
            }
        }
    }

    @Test
    fun landscapeSearchCanCreateWhileKeyboardRemainsOpen() {
        checkDevice()
        inOrientation(landscape = true) { _ ->
            val album = Album(id = "archive-landscape", name = "Travel")
            compose.setContent {
                var create by remember { mutableStateOf(false) }
                TabulaTheme(darkTheme = false, liquidGlassEnabled = true) {
                    if (create) AlbumEditDialog(
                        onConfirm = { _, _, _ -> error("This fixture must not create media") },
                        onDismiss = { create = false }
                    ) else AlbumSelectionSheet(
                        albums = listOf(album), allImages = emptyList(),
                        onAlbumSelected = { error("Search should have no matching albums") },
                        onCreateNewAlbum = { create = true }, onDismiss = {}
                    )
                }
            }
            compose.onNodeWithTag("archive_album_search_toggle").assertIsDisplayed().performClick()
            compose.waitUntil(10_000) { imeVisible() }
            capture("archive-landscape-ime")
            ins.sendStringSync("zzunmatched")
            val field = compose.onNodeWithTag("archive_album_search_field")
            field.assertIsDisplayed().assertTextContains("zzunmatched")
            check(imeVisible()) { "Keyboard closed during search input" }
            val list = compose.onNodeWithTag("archive_album_list")
            capture("archive-landscape-typed")
            list.performScrollToKey("search_no_matches")
            compose.onNodeWithText("没有匹配的相册").assertIsDisplayed()
            capture("archive-landscape-no-results")
            list.performScrollToKey("create_new")
            val create = compose.onNodeWithText("新建图集").assertIsDisplayed()
            check(imeVisible()) { "Create is only reachable after the IME has closed" }
            create.performTouchInput { click() }
            field.assertDoesNotExist()
            compose.onNodeWithText("新建图集").assertIsDisplayed()
            compose.onNodeWithText("输入图集名称").assertIsDisplayed()
            capture("archive-landscape-create")
        }
    }

    private fun assertActions(scale: Float) {
        textLayout("重新核对", scale)
        textLayout("关闭", scale)
    }

    private fun textLayout(text: String, scale: Float): TextLayoutResult {
        val node = compose.onNodeWithText(text, useUnmergedTree = true).assertIsDisplayed()
        val layouts = mutableListOf<TextLayoutResult>()
        node.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        val layout = layouts.single()
        val bounds = node.fetchSemanticsNode().boundsInWindow
        val input = layout.layoutInput
        val lines = (0 until layout.lineCount).map { line ->
            "$line[start=${layout.getLineStart(line)},end=${layout.getLineEnd(line)}," +
                "left=${layout.getLineLeft(line)},right=${layout.getLineRight(line)}," +
                "bottom=${layout.getLineBottom(line)},ellipsis=${layout.isLineEllipsized(line)}]"
        }
        val evidence = "text='${input.text.text}' expectedScale=$scale actualScale=${input.density.fontScale} " +
            "density=${input.density.density} font=${input.style.fontFamily} size=${input.style.fontSize} " +
            "weight=${input.style.fontWeight} lineHeight=${input.style.lineHeight} constraints=${input.constraints} " +
            "raw=${layout.size} bounds=$bounds paragraph=${layout.multiParagraph.width}x${layout.multiParagraph.height} " +
            "didOverflowWidth=${layout.didOverflowWidth} didOverflowHeight=${layout.didOverflowHeight} " +
            "lines=$lines ${windowEvidence()}"
        Log.i("HistoryReadability", evidence)
        // Semantics rebuilds a paragraph at maxWidth. For a natural-width Text
        // this can be wider than the measured node even with every glyph inside.
        // Check the complete rendered ranges and line bounds against the actual node.
        val last = layout.lineCount - 1
        check(input.text.text == text && last >= 0 && layout.getLineEnd(last) == text.length &&
            (0..last).all { i ->
                !layout.isLineEllipsized(i) &&
                    layout.getLineLeft(i) >= -1f && layout.getLineRight(i) <= layout.size.width + 1f &&
                    layout.getLineTop(i) >= -1f && layout.getLineBottom(i) <= layout.size.height + 1f
            }) { evidence }
        check(abs(layout.layoutInput.density.fontScale - scale) < 0.01f) { evidence }
        check(bounds.height >= layout.size.height - 3 && bounds.width >= layout.size.width - 3) {
            "Text is clipped by its viewport. $evidence"
        }
        return layout
    }

    private fun windowEvidence(): String {
        var activityWindow = ""
        compose.activityRule.scenario.onActivity {
            activityWindow = it.windowManager.currentWindowMetrics.bounds.toString()
        }
        val views = compose.runOnIdle {
            WindowInspector.getGlobalWindowViews().filter { it.isAttachedToWindow }.map { view ->
                val position = IntArray(2)
                view.getLocationOnScreen(position)
                "${view.javaClass.simpleName}@${position[0]},${position[1]} " +
                    "${view.width}x${view.height} focus=${view.hasWindowFocus()}"
            }
        }
        return "activityWindow=$activityWindow windowDecor=$views"
    }

    private fun awaitDialogWindow() {
        // The Android dialog enters in the window manager, outside Compose's idle clock.
        // Wait past the default transition after the real decor has focus and layout.
        var activityDecor: android.view.View? = null
        compose.activityRule.scenario.onActivity { activityDecor = it.window.decorView }
        compose.waitUntil(5_000) {
            compose.runOnIdle {
                WindowInspector.getGlobalWindowViews().any {
                    it !== activityDecor && it.hasWindowFocus() && it.isLaidOut && it.width > 0 && it.height > 0
                }
            }
        }
        SystemClock.sleep(500)
        compose.waitForIdle()
    }

    private fun inOrientation(landscape: Boolean, block: (Rect) -> Unit) {
        var original = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        try {
            compose.activityRule.scenario.onActivity {
                original = it.requestedOrientation
                it.requestedOrientation = if (landscape) ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                else ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            }
            lateinit var bounds: Rect
            compose.waitUntil(10_000) {
                var ready = false
                compose.activityRule.scenario.onActivity {
                    bounds = it.windowManager.currentWindowMetrics.bounds
                    val configuration = it.resources.configuration.orientation
                    ready = if (landscape) configuration == Configuration.ORIENTATION_LANDSCAPE && bounds.width() > bounds.height()
                    else configuration == Configuration.ORIENTATION_PORTRAIT && bounds.height() > bounds.width()
                }
                ready
            }
            Log.i("HistoryReadability", "landscape=$landscape window=$bounds")
            block(bounds)
        } finally {
            compose.activityRule.scenario.onActivity { it.requestedOrientation = original }
        }
    }

    private fun imeVisible(): Boolean = compose.runOnIdle {
        WindowInspector.getGlobalWindowViews().any {
            it.hasWindowFocus() && it.rootWindowInsets?.isVisible(WindowInsets.Type.ime()) == true
        }
    }

    private fun capture(stage: String) {
        if (InstrumentationRegistry.getArguments().getString("historyReadabilityCapture") != "true") return
        val directory = requireNotNull(context.getExternalFilesDir("history-readability"))
        check(directory.isDirectory || directory.mkdirs())
        val bitmap = requireNotNull(ins.uiAutomation.takeScreenshot())
        try {
            File(directory, "$stage.png").outputStream().use {
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally {
            bitmap.recycle()
        }
    }

    private fun checkDevice() {
        check(InstrumentationRegistry.getArguments().getString("historyReadabilityAllow") == "emulator-synthetic")
        check(Build.VERSION.SDK_INT == 35 && Build.HARDWARE in setOf("ranchu", "goldfish"))
        check(context.packageName == "com.tabula.v3.glass45.rc1")
        check(ins.context.packageName == "${context.packageName}.test")
        check(context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0)
        val qemu = ParcelFileDescriptor.AutoCloseInputStream(ins.uiAutomation.executeShellCommand("getprop ro.kernel.qemu"))
            .bufferedReader().use { it.readText().trim() }
        check(qemu == "1")
    }

    private class EmptyBin : RecycleBinStorage {
        override fun read(): String? = null
        override fun write(content: String) = error("Readability fixture does not mutate the bin")
    }
}
