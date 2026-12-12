package com.tabula.v3

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.tabula.v3.data.preferences.AppPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CleanupShortcutGateDeviceTest {
    private val ui = PartialSelectionUi
    private val ctx = ui.ctx

    private fun visible(label: String): Boolean {
        if (Build.VERSION.SDK_INT >= 33) ui.ins.uiAutomation.clearCache()
        return ui.find(ui.ins.uiAutomation.rootInActiveWindow, label) != null
    }

    private fun await(label: String) = ui.await(label, { visible(label) }, 45000)
    private fun click(label: String) {
        await(label)
        ui.clickNode(ui.waitFor(label), label)
    }

    @Test fun freshLaunchWaitsForPhotoAccessOnboardingAndDisclaimer() {
        check(Build.HARDWARE in setOf("ranchu", "goldfish"))
        check(ctx.packageName == "com.tabula.v3.recyclebin.test")
        check(InstrumentationRegistry.getArguments().getString("allowSyntheticMediaProbe") == "true")
        val pkg = ctx.packageName
        val prefs = AppPreferences(ctx)
        check(!prefs.hasCompletedOnboarding && !prefs.hasAcknowledgedDisclaimer)
        val permission = Manifest.permission.READ_MEDIA_IMAGES
        assertEquals(PackageManager.PERMISSION_DENIED, ctx.checkSelfPermission(permission))
        ui.shell("am start -W -f 0x10008000 -a com.tabula.v3.action.SHARE_PENDING -n $pkg/com.tabula.v3.CleanupShortcutActivity")
        await("授权访问照片")
        check(!visible("分享待清"))
        click("授权访问照片")
        ui.tapAny(listOf("Allow all", "Allow full access", "全部允许", "允许全部"), "allow synthetic photos")
        await("欢迎使用 Tabula")
        assertEquals(PackageManager.PERMISSION_GRANTED, ctx.checkSelfPermission(permission))
        ui.saveScreenshot("shortcut-onboarding")
        check(!visible("分享待清"))
        val bounds = ctx.resources.displayMetrics
        val w = bounds.widthPixels
        val h = bounds.heightPixels
        for (label in listOf("简单手势，高效整理", "不了，直接使用")) {
            ui.shell("input swipe ${w * 8 / 10} ${h / 2} ${w / 5} ${h / 2} 350")
            await(label)
            SystemClock.sleep(400)
        }
        click("不了，直接使用")
        await("使用前须知")
        check(!visible("分享待清"))
        val acknowledgment = "我已知晓，开始使用"
        for (i in 0 until 5) {
            if (visible(acknowledgment)) break
            ui.shell("input swipe ${w / 2} ${h * 7 / 10} ${w / 2} ${h / 4} 420")
            SystemClock.sleep(300)
        }
        click(acknowledgment)
        await("还没有通过分享产生的待清记录")
        assertTrue(prefs.hasCompletedOnboarding && prefs.hasAcknowledgedDisclaimer)
        click("返回")
        ui.await("empty deck after shortcut", {
            visible("没有找到照片") && visible("设置") && !visible("还没有通过分享产生的待清记录")
        })
        ui.shell("input keyevent 3")
        ui.await("launcher", {
            ui.ins.uiAutomation.rootInActiveWindow?.packageName?.toString()?.let { it != pkg } == true
        })
        ui.shell("am start -W -f 0x30000000 -n $pkg/com.tabula.v3.MainActivity")
        ui.await("empty deck after shortcut", {
            visible("没有找到照片") && visible("设置") && !visible("还没有通过分享产生的待清记录")
        })
        ui.saveScreenshot("shortcut-consumed")
    }
}
