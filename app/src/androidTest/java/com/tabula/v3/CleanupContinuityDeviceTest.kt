package com.tabula.v3

import android.content.ContentUris
import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.tabula.v3.data.cleanup.StagedCleanupRules
import com.tabula.v3.data.cleanup.cleanupIdentityKey
import com.tabula.v3.data.preferences.AppPreferences
import com.tabula.v3.data.relay.RelayMark
import com.tabula.v3.data.relay.RelayMarkState
import com.tabula.v3.data.relay.ShareRelayStore
import com.tabula.v3.data.repository.LocalImageRepository
import com.tabula.v3.data.repository.RecycleBinManager
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/** A fresh emulator and a disposable debug install; all photos are created by this test. */
@RunWith(AndroidJUnit4::class)
class CleanupContinuityDeviceTest {
    private val ui = PartialSelectionUi
    private val ctx = ui.ctx
    private val prefs = AppPreferences(ctx)
    private val bin = RecycleBinManager.getInstance(ctx)
    private val relay = ShareRelayStore.getInstance(ctx)

    private fun exact(label: String): AccessibilityNodeInfo? {
        if (Build.VERSION.SDK_INT >= 33) ui.ins.uiAutomation.clearCache()
        val nodes = mutableListOf<AccessibilityNodeInfo>()
        ui.findAll(ui.ins.uiAutomation.rootInActiveWindow, label, nodes)
        return nodes.firstOrNull { it.text?.toString() == label || it.contentDescription?.toString() == label }
    }

    private fun click(label: String) {
        var target: AccessibilityNodeInfo? = null
        ui.await(label, {
            target = generateSequence(exact(label)) { it.parent }.firstOrNull { it.isClickable && it.isEnabled }
            target != null
        })
        ui.clickNode(requireNotNull(target), label)
    }

    @Test
    fun returningFromRelayRetiresOnlyTheMovedPhoto() = runBlocking {
        check(Build.HARDWARE in setOf("ranchu", "goldfish"))
        check(ctx.packageName == "com.tabula.v3.recyclebin.test")
        check(InstrumentationRegistry.getArguments().getString("allowSyntheticMediaProbe") == "true")
        check(bin.loadRecycleBin().isEmpty() && relay.load().isEmpty())
        val uris = (0..1).map { FullRecoveryStateContract.seedPhoto(ctx, it) }
        val photos = LocalImageRepository(ctx).getAllImages()
        val rows = uris.map { uri ->
            photos.single { it.id == ContentUris.parseId(uri) && it.relativePath == "Pictures/FullRecoveryFixtures/" }
        }
        val (a, b) = rows
        val source = requireNotNull(StagedCleanupRules.stagedSourceKeyOf(a))
        try {
            prefs.hasCompletedOnboarding = true
            prefs.hasAcknowledgedDisclaimer = true
            prefs.stagedCleanupSourceKeys = setOf("${source.volumeName}|${source.relativePath}")
            prefs.hasStagedCleanupSourceChoice = true
            val mark = RelayMark(cleanupIdentityKey(a), a.uri.toString(), a.displayName,
                System.currentTimeMillis(), RelayMarkState.CONFIRMED)
            check(relay.merge(listOf(mark)) is ShareRelayStore.WriteResult.Ok)
            ui.launch()
            ui.waitFor("回收站", 45000)
            click("设置")
            ui.waitFor("外观")
            click("暂存清理")
            click("2 张 · 全选这天")
            ui.await("both selected", { exact("移入回收站（2 张）") != null && exact("2 张 · 取消这天") != null })
            click("分享待清 · 1 张")
            ui.waitFor("已定位原图")
            click("移入回收站")
            ui.waitFor("还没有通过分享产生的待清记录")
            assertEquals(listOf(cleanupIdentityKey(a)), bin.loadRecycleBin().map(::cleanupIdentityKey))
            ui.shell("input keyevent 4")
            ui.waitFor(b.displayName)
            ui.saveScreenshot("return-from-relay")
            ui.await("only the remaining photo stays selected", {
                exact("移入回收站（1 张）") != null && exact(a.displayName) == null &&
                    exact("1 张 · 取消这天") != null
            })
            val before = prefs.totalDeletedCount
            click("移入回收站（1 张）")
            ui.waitFor("这些来源里没有待清理的照片")
            assertEquals(before + 1, prefs.totalDeletedCount)
            assertEquals(rows.map(::cleanupIdentityKey).sorted(), bin.loadRecycleBin().map(::cleanupIdentityKey).sorted())
        } finally {
            bin.removeAllFromRecycleBin(rows)
            relay.remove(listOf(cleanupIdentityKey(a)))
            uris.forEach { ctx.contentResolver.delete(it, null, null) }
        }
    }
}
