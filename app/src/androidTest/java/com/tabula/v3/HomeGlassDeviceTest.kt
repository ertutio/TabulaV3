package com.tabula.v3

import android.os.SystemClock
import android.view.MotionEvent
import androidx.test.platform.app.InstrumentationRegistry
import com.tabula.v3.data.preferences.*
import java.io.File
import org.junit.After
import org.junit.Test

class HomeGlassDeviceTest : ViewerGlassDeviceFixture() {
    private val args = InstrumentationRegistry.getArguments()
    private val out by lazy { File(ctx.getExternalFilesDir(null), "materials-"+args.getString("materialRun")).apply { mkdirs() } }
    private val theme = prefs.themeMode
    private val mode = prefs.tagSelectionMode
    @After fun restoreHome() {
        prefs.themeMode = theme
        prefs.tagSelectionMode = mode
    }
    private fun find(label: String) = nodes().firstOrNull {
        it.isVisibleToUser && (it.text?.toString() == label || it.contentDescription?.toString() == label)
    }
    private fun rect(label: String) = bounds(requireNotNull(find(label)) { label })
    private fun snap(label: String) {
        SystemClock.sleep(650)
        val bitmap = requireNotNull(ins.uiAutomation.takeScreenshot())
        File(out, "$label.png").outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it) }
        bitmap.recycle()
        File(out,"nodes.txt").appendText(label+" "+nodes().filter { it.isVisibleToUser }.joinToString { "${it.text ?: it.contentDescription} ${bounds(it)} ${it.isSelected}" }+"\n")
    }
    private fun runHome(dark: Boolean, glass: Boolean, tag: TagSelectionMode = TagSelectionMode.LIST_POPUP) {
        prefs.themeMode = if (dark) ThemeMode.DARK else ThemeMode.LIGHT
        prefs.tagSelectionMode = tag
        val tone = if (dark) FixtureTone.DARK else FixtureTone.FOREST
        startDeck(glass,tone,tone,tone)
        val id = "${dark}-${glass}-$tag"
        SystemClock.sleep(900)
        snap(id)
        val gallery = rect("图库")
        val cards = rect("卡片")
        val tool = rect("设置")
        val time = SystemClock.uptimeMillis()
        touch(time, MotionEvent.ACTION_DOWN,tool.centerX(),tool.centerY())
        snap("$id-press")
        touch(time, MotionEvent.ACTION_CANCEL,tool.centerX(),tool.centerY())
        snap("$id-reset")
        check(find("选择图集") != null)
        fun switch(album: Boolean) {
            val r = if (album) gallery else cards
            tap(r.centerX(),r.centerY())
        }
        switch(true)
        await("gallery") { find("暂存清理") != null }
        snap("$id-gallery")
        switch(false)
        await("deck") { find("选择图集") != null }
        SystemClock.sleep(500)
        repeat(6) { switch(it%2 == 0); SystemClock.sleep(100) }
        await("returned") {
            find("选择图集") != null && find("卡片") != null && find("设置")?.let { bounds(it) } == tool
        }
        snap("$id-return")
    }
    @Test fun settingsAndGallery() {
        val dark = args.getString("uiTone") == "dark"
        prefs.themeMode = if (dark) ThemeMode.DARK else ThemeMode.LIGHT
        prefs.tagSelectionMode = TagSelectionMode.LIST_POPUP
        startDeck(args.getString("uiTone") != "off", FixtureTone.FOREST, FixtureTone.DARK)
        fun open(name: String) {
            await(name) { find(name) != null }
            val r = rect(name)
            tap(r.centerX(), r.centerY())
        }
        fun back() {
            ins.uiAutomation.executeShellCommand("input keyevent 4").use {
                android.os.ParcelFileDescriptor.AutoCloseInputStream(it).readBytes()
            }
            SystemClock.sleep(700)
        }
        open("设置")
        await("settings") { find("主题模式") != null }
        snap("settings")
        open("主题模式")
        await("theme") { find("跟随系统") != null }
        snap("theme")
        back()
        open("返回")
        open("图库")
        await("gallery") { find("暂存清理") != null }
        snap("gallery")
        open("新建图集")
        await("album editor") { find("标签预览") != null }
        snap("editor")
        open("取消")
        await("editor closed") { find("暂存清理") != null }
        open("卡片")
        await("deck") { find("选择图集") != null }
    }

    @Test fun sheetReturnRestoresTapDraw() = sheetReturnRestoresTap(SwipeStyle.DRAW)
    @Test fun sheetReturnRestoresTapShuffle() = sheetReturnRestoresTap(SwipeStyle.SHUFFLE)

    private fun sheetReturnRestoresTap(style: SwipeStyle) {
        val original = prefs.swipeStyle
        try {
            prefs.swipeStyle = style
            prefs.tagSelectionMode = TagSelectionMode.LIST_POPUP
            val glass = args.getString("glass", "true").toBooleanStrict()
            fun exitViewer() {
                if (glass && android.os.Build.VERSION.SDK_INT >= 35) closeViewer()
                else {
                    ins.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
                    waitForViewerToClose()
                }
            }
            startDeck(glass, FixtureTone.BRIGHT, FixtureTone.DARK)
            SystemClock.sleep(1000)
            val photo = openCard()
            exitViewer()
            val x = displayBounds().centerX()
            val h = displayBounds().height()
            for (hold in listOf(false, true)) {
                SystemClock.sleep(650)
                val start = SystemClock.uptimeMillis()
                touch(start, MotionEvent.ACTION_DOWN, x, h * 3 / 10)
                repeat(16) {
                    SystemClock.sleep(22)
                    touch(start, MotionEvent.ACTION_MOVE, x, h * (30 + 3 * it) / 100)
                }
                if (!hold) touch(start, MotionEvent.ACTION_UP, x, h * 3 / 4)
                await("archive modal") { find("选择相册") != null }
                if (hold) {
                    // Dialog focus can cancel the pointer scope before UP or CANCEL reaches the card.
                    ins.runOnMainSync {
                        val detector = com.tabula.v3.data.repository.ImageFeatureDetector
                        val fast = detector.javaClass.getDeclaredField("fastModeEnabled").apply { isAccessible = true }
                        check(!fast.getBoolean(detector)) { "Fast mode still active at modal hand-off" }
                    }
                }
                ins.uiAutomation.executeShellCommand("input keyevent 4").use {
                    android.os.ParcelFileDescriptor.AutoCloseInputStream(it).readBytes()
                }
                if (hold) touch(start, MotionEvent.ACTION_CANCEL, x, h * 3 / 4)
                await("return from sheet") { find("选择图集") != null }
                SystemClock.sleep(750)
                check(openCard().identity == photo.identity)
                exitViewer()
            }
        } finally {
            prefs.swipeStyle = original
        }
    }

    @Test fun tour() {
        prefs.themeMode = ThemeMode.LIGHT
        prefs.tagSelectionMode = TagSelectionMode.LIST_POPUP
        startDeck(true,FixtureTone.DARK,FixtureTone.FOREST)
        SystemClock.sleep(1150)
        val settings = rect("设置")
        val down = SystemClock.uptimeMillis()
        touch(down,MotionEvent.ACTION_DOWN,settings.left,settings.centerY())
        repeat(12) {
            SystemClock.sleep(65)
            touch(down,MotionEvent.ACTION_MOVE,settings.left+it*settings.width()/12,settings.centerY())
        }
        touch(down,MotionEvent.ACTION_CANCEL,settings.centerX(),settings.centerY())
        snap("before")
        val screen = displayBounds()
        val first = nodes().mapNotNull { it.contentDescription?.toString() }.filter { it.startsWith("glass-device") }
        check(first.distinct().size == 2 && find("1 张待整理") != null)
        val front = bounds(nodes().first { it.contentDescription?.toString() in first && bounds(it).centerX() == screen.centerX() })
        fun current() = nodes().singleOrNull {
            it.contentDescription?.toString() in first && bounds(it) == front
        }?.contentDescription?.toString()
        val before = requireNotNull(current())
        swipe(screen.centerX(),screen.centerY(),screen.width()/14,screen.centerY())
        await("one card advanced") { find("0 张待整理") != null }
        snap("next")
        val second = first.single { it != before }
        await("second fixture settled") { current() == second }
        val targets = listOf(rect("图库"),rect("卡片"))
        fun switch(i: Int) {
            val r = targets[i%2]
            tap(r.centerX(),r.centerY())
        }
        switch(0)
        await("gallery") { find("暂存清理") != null }
        snap("gallery")
        switch(1)
        await("same deck") { find("0 张待整理") != null }
        snap("returned")
        repeat(6) { switch(it); SystemClock.sleep(108) }
        SystemClock.sleep(750)
        check(find("0 张待整理") != null && current() == second)
        snap("settled")
    }

    @Test fun selection() {
        prefs.themeMode = ThemeMode.LIGHT
        startDeck(true, FixtureTone.FOREST, FixtureTone.FOREST)
        SystemClock.sleep(1100)
        rect("图库").let { tap(it.centerX(),it.centerY()) }
        await("gallery") { find("暂存清理") != null }
        snap("ready")
        val album = bounds(nodes().first { it.text?.toString()?.startsWith("Glass Fixture") == true })
        val hold = SystemClock.uptimeMillis()
        touch(hold,MotionEvent.ACTION_DOWN,album.centerX(),album.top-album.height()*2)
        SystemClock.sleep(1550)
        touch(hold,MotionEvent.ACTION_UP,album.centerX(),album.top-album.height()*2)
        snap("held")
        await("selection") { find("退出选择") != null }
        if (find("全选") != null) rect("全选").let { tap(it.centerX(),it.centerY()) }
        await("all selected") { find("取消") != null && nodes().any {
            val count = Regex("共 ([0-9]+) 图集 · 已选 ([0-9]+)").matchEntire(it.text?.toString().orEmpty())
            count != null && count.groupValues[1] == count.groupValues[2] && count.groupValues[1] != "0"
        } }
        snap("selection")
        rect("退出选择").let { tap(it.centerX(),it.centerY()) }
        await("leave selection") { find("暂存清理") != null }
        snap("normal")
    }

    private fun measure(glass: Boolean) {
        prefs.themeMode = ThemeMode.LIGHT
        prefs.tagSelectionMode = TagSelectionMode.LIST_POPUP
        startDeck(glass,FixtureTone.FOREST,FixtureTone.FOREST,FixtureTone.FOREST)
        SystemClock.sleep(1300)
        val targets = listOf(rect("图库"),rect("卡片"))
        fun move(i: Int) {
            val r = targets[i%2]
            tap(r.centerX(),r.centerY())
            SystemClock.sleep(500)
            await("switch $i") { find(if (i%2==0) "暂存清理" else "选择图集") != null }
        }
        fun shell(command: String) = ins.uiAutomation.executeShellCommand(command).use {
            android.os.ParcelFileDescriptor.AutoCloseInputStream(it).bufferedReader().readText()
        }
        repeat(2, ::move)
        shell("dumpsys gfxinfo ${ctx.packageName} reset")
        repeat(8, ::move)
        File(out,"$glass-frames.txt").writeText(shell("dumpsys gfxinfo ${ctx.packageName} framestats"))
        File(out,"$glass-memory.txt").writeText(shell("dumpsys meminfo ${ctx.packageName}"))
    }
    @androidx.test.filters.SdkSuppress(minSdkVersion = 35)
    @Test fun labRoundtrip() {
        startDeck(false,FixtureTone.DARK,FixtureTone.BRIGHT)
        val w=displayBounds().width()
        val h=displayBounds().height()
        fun click(label:String) {
            await(label){find(label)!=null}
            rect(label).let{tap(it.centerX(),it.centerY())}
        }
        fun toggle(expected:Boolean) {
            click("设置")
            await("settings"){find("主题模式")!=null}
            await("style"){find("界面风格")!=null}
            snap("before-$expected")
            check(prefs.liquidGlassLabEnabled != expected)
            click(if(expected) "液态玻璃" else "经典")
            await("stored"){prefs.liquidGlassLabEnabled == expected}
            snap("switch-$expected")
            click("返回")
            await("deck"){find("选择图集")!=null}
        }
        toggle(true)
        ins.runOnMainSync {activity.finish()}
        ins.waitForIdleSync()
        activity=ins.startActivitySync(android.content.Intent(ctx,MainActivity::class.java).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
        await("relaunch"){foregroundCard()!=null}
        SystemClock.sleep(900)
        check(AppPreferences(ctx).liquidGlassLabEnabled)
        openCard()
        waitForControlAction("关闭")
        closeViewer()
        toggle(false)
    }

    @Test fun perf() = measure(true)
    @Test fun plain() = measure(false)
    @Test fun light() = runHome(false,true)
    @Test fun dark() = runHome(true,true)
    @Test fun off() = runHome(false,false)
    @Test fun fixed() = runHome(false,true,TagSelectionMode.FIXED_TAP)
    @Test fun auto() = runHome(false,true,TagSelectionMode.SWIPE_AUTO)
}
