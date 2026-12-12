package com.tabula.v3

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.tabula.v3.data.cleanup.cleanupIdentityKey
import com.tabula.v3.data.preferences.AppPreferences
import com.tabula.v3.data.repository.LocalImageRepository
import com.tabula.v3.data.repository.RecycleBinManager
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CleanupManagementDeviceTest {
    private val ui = PartialSelectionUi
    private val ctx = ui.ctx
    private val prefs = AppPreferences(ctx)
    private val uris = mutableListOf<Uri>()
    private var activity: android.app.Activity? = null

    @Before fun setup() {
        check(Build.HARDWARE in setOf("ranchu", "goldfish"))
        check(ctx.packageName == "com.tabula.v3.recyclebin.test")
        check(InstrumentationRegistry.getArguments().getString("allowSyntheticMediaProbe") == "true")
        prefs.hasCompletedOnboarding = true
        prefs.hasAcknowledgedDisclaimer = true
    }

    private fun launch() {
        activity = ui.ins.startActivitySync(Intent(ctx, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        ui.waitFor("图库", 45000)
    }

    private fun waitFor(label: String) {
        ui.await(label, {
            if (Build.VERSION.SDK_INT >= 33) ui.ins.uiAutomation.clearCache()
            ui.find(ui.ins.uiAutomation.rootInActiveWindow, label) != null
        })
    }

    private fun click(label: String) {
        var target: AccessibilityNodeInfo? = null
        ui.await("操作 $label", {
            if (Build.VERSION.SDK_INT >= 33) ui.ins.uiAutomation.clearCache()
            val nodes = mutableListOf<AccessibilityNodeInfo>()
            ui.findAll(ui.ins.uiAutomation.rootInActiveWindow, label, nodes)
            // “取出”也出现在说明段落，点击段落无法验证实际的持久化操作。
            target = nodes.firstOrNull { it.text?.toString() == label || it.contentDescription?.toString() == label }
                ?: nodes.firstOrNull { node ->
                    generateSequence(node) { it.parent }.any { it.isClickable && it.isEnabled }
                }
            target != null
        })
        ui.clickNode(requireNotNull(target), label)
    }

    @After fun cleanup() {
        ui.ins.runOnMainSync { activity?.finish() }
        ui.ins.waitForIdleSync()
        uris.forEach { ctx.contentResolver.delete(it, null, null) }
    }

    @Test fun retainLastPhotoThenReleaseFromEmptyPage() = runBlocking {
        uris += FullRecoveryStateContract.seedPhoto(ctx, 81)
        val image = LocalImageRepository(ctx).getAllImages().single { it.relativePath == "Pictures/FullRecoveryFixtures/" }
        prefs.stagedCleanupSourceKeys = setOf("${image.volumeName}|${image.relativePath}")
        prefs.hasStagedCleanupSourceChoice = true
        launch()
        click("设置")
        ui.waitFor("外观")
        click("暂存清理")
        click("全选这天")
        click("长期保留这 1 张")
        waitFor("这些来源里没有待清理的照片")
        assertTrue(cleanupIdentityKey(image) in AppPreferences(ctx).stagedCleanupRetainedIdentityKeys)
        click("已保留")
        ui.waitFor(image.displayName)
        ui.saveScreenshot("retained")
        click("取消保留")
        waitFor("1 张 · 全选这天")
        assertTrue(cleanupIdentityKey(image) !in AppPreferences(ctx).stagedCleanupRetainedIdentityKeys)
        assertTrue(RecycleBinManager.getInstance(ctx).loadRecycleBin().isEmpty())
    }

    @Test fun otherAlbumCanBePinnedAndAutomaticGroupingRestored() {
        check(prefs.pinnedAlbumNames.isEmpty())
        repeat(31) { i ->
            uris += FullRecoveryStateContract.seedPhoto(ctx, i, "Pictures/SmallAlbum$i/")
        }
        launch()
        click("图库")
        click("其他图集")
        waitFor("31 个图集 · 31 张照片")
        click("取出")
        waitFor("30 个图集 · 30 张照片")
        val name = AppPreferences(ctx).pinnedAlbumNames.single()
        assertTrue(name.startsWith("SmallAlbum"))
        click("返回")
        waitFor("图集")
        waitFor(name)
        ui.saveScreenshot("album-pinned")
        click(name)
        click("更多")
        click("恢复自动收纳")
        ui.await("unpin persisted", { AppPreferences(ctx).pinnedAlbumNames.isEmpty() })
        // Wait for the dropdown's window to close before navigating out of the album.
        waitFor("更多")
        click("返回")
        click("其他图集")
        waitFor("31 个图集 · 31 张照片")
        assertEquals(emptySet<String>(), AppPreferences(ctx).pinnedAlbumNames)
    }
}
