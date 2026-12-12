package com.tabula.v3

import android.content.ContentUris
import android.content.pm.ShortcutManager
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.tabula.v3.data.cleanup.cleanupIdentityKey
import com.tabula.v3.data.model.ImageFile
import com.tabula.v3.data.preferences.AppPreferences
import com.tabula.v3.data.preferences.SwipeStyle
import com.tabula.v3.data.preferences.ThemeMode
import com.tabula.v3.data.relay.RelayMark
import com.tabula.v3.data.relay.RelayMarkState
import com.tabula.v3.data.relay.ShareRelayStore
import com.tabula.v3.data.repository.LocalImageRepository
import com.tabula.v3.data.repository.RecycleBinManager
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CleanupCardsDeviceTest {
    private val ui = PartialSelectionUi
    private val ctx = ui.ctx
    private val prefs = AppPreferences(ctx)
    private val initialGlass = prefs.liquidGlassLabEnabled
    private val initialTheme = prefs.themeMode
    private val bin = RecycleBinManager.getInstance(ctx)
    private val store = ShareRelayStore.getInstance(ctx)
    private val uris = mutableListOf<Uri>()
    private var photos = emptyList<ImageFile>()
    private val pending = RelayMark(null, "content://pending/42", "still-pending.jpg", 1L, RelayMarkState.PENDING_REVIEW)
    private val marks get() = photos.mapIndexed { index, image ->
        RelayMark(cleanupIdentityKey(image), image.uri.toString(), image.displayName,
            1_800_000_000_000L - index, RelayMarkState.CONFIRMED)
    }

    @Before fun seed() {
        check(Build.HARDWARE in setOf("ranchu", "goldfish"))
        check(ctx.packageName == "com.tabula.v3.recyclebin.test")
        check(InstrumentationRegistry.getArguments().getString("allowSyntheticMediaProbe") == "true")
        check(runBlocking { bin.loadRecycleBin().isEmpty() } && store.load().isEmpty())
        uris += (21..22).map { FullRecoveryStateContract.seedPhoto(ctx, it) }
        val library = runBlocking { LocalImageRepository(ctx).getAllImages() }
        photos = uris.map { uri -> library.single {
            it.id == ContentUris.parseId(uri) && it.relativePath == "Pictures/FullRecoveryFixtures/"
        } }
        prefs.hasCompletedOnboarding = true
        prefs.hasAcknowledgedDisclaimer = true
        prefs.stagedCleanupSourceKeys = setOf("${photos.first().volumeName}|${photos.first().relativePath}")
        prefs.hasStagedCleanupSourceChoice = true
        prefs.swipeStyle = SwipeStyle.SHUFFLE
    }

    private fun main(): MainActivity {
        var result: MainActivity? = null
        ui.ins.runOnMainSync {
            result = ActivityLifecycleMonitorRegistry.getInstance()
                .getActivitiesInStage(Stage.RESUMED).filterIsInstance<MainActivity>().singleOrNull()
        }
        return requireNotNull(result)
    }

    @After fun restore() {
        if (uris.isEmpty()) return
        prefs.liquidGlassLabEnabled = initialGlass
        prefs.themeMode = initialTheme
        val activity = runCatching { main() }.getOrNull()
        ui.ins.runOnMainSync { activity?.finishAndRemoveTask() }
        ui.ins.waitForIdleSync()
        runBlocking { bin.removeAllFromRecycleBin(photos) }
        store.removeExact((marks + pending).toSet())
        uris.forEach { ctx.contentResolver.delete(it, null, null) }
    }

    private fun find(label: String): AccessibilityNodeInfo? {
        if (Build.VERSION.SDK_INT >= 33) ui.ins.uiAutomation.clearCache()
        val nodes = mutableListOf<AccessibilityNodeInfo>()
        ui.findAll(ui.ins.uiAutomation.rootInActiveWindow, label, nodes)
        return nodes.lastOrNull { it.text?.toString() == label || it.contentDescription?.toString() == label }
    }

    private fun visible(label: String) = ui.await(label, { find(label) != null }, 45000)

    private fun click(label: String) {
        var target: AccessibilityNodeInfo? = null
        ui.await("click $label", {
            target = generateSequence(find(label)) { it.parent }.firstOrNull { it.isClickable && it.isEnabled }
            target != null
        })
        ui.clickNode(requireNotNull(target), label)
    }

    private fun shortcut(id: String) {
        val entry = ctx.getSystemService(ShortcutManager::class.java).manifestShortcuts.single { it.id == id }
        val intent = requireNotNull(entry.intent)
        val component = requireNotNull(intent.component)
        assertEquals(ctx.packageName, component.packageName)
        assertEquals(CleanupShortcutActivity::class.java.name, component.className)
        assertTrue(CleanupShortcut.from(intent.action) != null)
        // Match the launcher flags, using the actual shortcut's target and action.
        ui.shell("am start -W -f 0x10008000 -a ${intent.action} -n ${component.flattenToString()}")
    }

    private fun assertNoRecognition() {
        val file = File(ctx.noBackupFilesDir, "intent-ocr-v1.db")
        if (file.exists()) {
            SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                db.rawQuery("SELECT count(*) FROM recognition", null).use {
                    assertTrue(it.moveToFirst())
                    assertEquals(0, it.getInt(0))
                }
            }
        }
        assertTrue(ctx.getSharedPreferences("tabula_intent_verdicts", 0).all.isEmpty())
    }

    @Test fun chronologicalSwipeUndoAndExplicitMove() {
        prefs.themeMode = ThemeMode.LIGHT
        prefs.liquidGlassLabEnabled = true
        shortcut("staged_cleanup")
        visible("2 张 · 全选这天")
        click("划卡")
        visible("待清单 · 0 张")
        val first = photos.single { find("当前候选 ${it.displayName}") != null }
        val other = photos.first { it != first }
        ui.saveScreenshot("time-card")
        val metrics = ctx.resources.displayMetrics
        val x = metrics.widthPixels / 2
        ui.shell("input swipe $x ${metrics.heightPixels * 6 / 10} $x ${metrics.heightPixels / 5} 350")
        visible("待清单 · 1 张")
        visible("当前候选 ${other.displayName}")
        assertTrue(runBlocking { bin.loadRecycleBin() }.isEmpty())
        click("撤销")
        visible("待清单 · 0 张")
        visible("当前候选 ${first.displayName}")
        click("加入待清")
        click("待清单 · 1 张")
        visible(first.displayName)
        assertTrue(runBlocking { bin.loadRecycleBin() }.isEmpty())
        ui.shell("input keyevent 4")
        visible("当前候选 ${other.displayName}")
        click("返回")
        visible("移入回收站（1 张）")
        click("划卡")
        click("待清单 · 1 张")
        click("移入回收站（1 张）")
        visible("1 张 · 全选这天")
        assertEquals(listOf(cleanupIdentityKey(first)), runBlocking { bin.loadRecycleBin() }.map(::cleanupIdentityKey))
        assertNoRecognition()
    }

    @Test fun onlyConfirmedSharesCanBeReviewedAndMovedTogether() {
        prefs.themeMode = ThemeMode.DARK
        prefs.liquidGlassLabEnabled = true
        check(store.merge(marks + pending) is ShareRelayStore.WriteResult.Ok)
        shortcut("share_pending")
        visible("已定位原图，可移入回收站")
        click("划卡")
        visible("当前候选 ${photos.first().displayName}")
        ui.saveScreenshot("relay-card-dark")
        click("加入待清")
        visible("当前候选 ${photos.last().displayName}")
        click("加入待清")
        visible("已看完 2 张")
        click("待清单 · 2 张")
        photos.forEach { visible(it.displayName) }
        ui.saveScreenshot("relay-review")
        click("取消选择")
        visible("移入回收站（1 张）")
        click("撤销")
        visible("待清单 · 2 张")
        click("待清单 · 2 张")
        assertTrue(runBlocking { bin.loadRecycleBin() }.isEmpty())
        assertEquals(marks + pending, store.load())
        click("移入回收站（2 张）")
        visible("指定原图")
        assertEquals(listOf(pending), store.load())
        assertEquals(photos.map(::cleanupIdentityKey).toSet(), runBlocking { bin.loadRecycleBin() }.map(::cleanupIdentityKey).toSet())
        assertTrue(find("划卡") == null)
        assertNoRecognition()
    }

    @Test fun warmShortcutKeepsTheTaskAndDoesNotResubmitACard() {
        store.merge(listOf(pending))
        shortcut("staged_cleanup")
        visible("2 张 · 全选这天")
        val existing = main()
        click("划卡")
        click("加入待清")
        visible("待清单 · 1 张")
        ui.shell("input keyevent 3")
        ui.await("launcher", {
            ui.ins.uiAutomation.rootInActiveWindow?.packageName?.toString()?.let { it != ctx.packageName } == true
        })
        shortcut("share_pending")
        visible("指定原图")
        assertSame(existing, main())
        assertTrue(find("划卡") == null)
        click("返回")
        visible("图库")
        assertTrue(runBlocking { bin.loadRecycleBin() }.isEmpty())
        assertEquals(listOf(pending), store.load())
        assertNoRecognition()
    }
}
