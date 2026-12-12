package com.tabula.v3

import android.content.ContentValues
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import android.os.SystemClock
import android.provider.MediaStore
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.tabula.v3.data.intent.IntentTesseractFactory
import com.tabula.v3.data.intent.OcrResult
import com.tabula.v3.data.intent.TextRecognizer
import com.tabula.v3.data.preferences.AppPreferences
import com.tabula.v3.data.preferences.ThemeMode
import com.tabula.v3.data.repository.LocalImageRepository
import com.tabula.v3.data.repository.RecycleBinManager
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Compiles against both V4.0.10 and the proposed UI. Only the emulator workflow opts in. */
@RunWith(AndroidJUnit4::class)
class CleanupExperienceDeviceTest {
    private val ins = InstrumentationRegistry.getInstrumentation()
    private val ctx = ins.targetContext
    private val ui = PartialSelectionUi
    private val created = mutableListOf<Uri>()
    private val args = InstrumentationRegistry.getArguments()

    private fun insert(path: String, i: Int, empty: Boolean) {
        val resolver = ctx.contentResolver
        val uri = checkNotNull(resolver.insert(
            MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
            ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, "sample-$i.png")
                put(MediaStore.MediaColumns.MIME_TYPE, "image/png")
                put(MediaStore.MediaColumns.RELATIVE_PATH, path)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
        ))
        created += uri
        val bitmap = Bitmap.createBitmap(720, 1080, Bitmap.Config.ARGB_8888)
        try {
            val paper = Canvas(bitmap)
            paper.drawColor(Color.WHITE)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xff213452.toInt(); textSize = 42f }
            paper.drawText(if (empty) "电子发票" else "周末优惠券", 56f, 128f, paint)
            paint.textSize = 76f
            paper.drawText(if (empty) "订单凭证" else "满199减30", 56f, 345f, paint)
            paint.textSize = 34f
            paper.drawText("有效期至 2025-01-01", 56f, 455f, paint)
            paper.drawText("样图 $i", 56f, 968f, paint)
            checkNotNull(resolver.openOutputStream(uri)).use {
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally {
            bitmap.recycle()
        }
        check(resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) },
            null, null) == 1)
    }

    private fun snapshot(name: String) {
        SystemClock.sleep(500)
        val bitmap = checkNotNull(ins.uiAutomation.takeScreenshot())
        try {
            val directory = File(ctx.filesDir, "cleanup-shots").apply { mkdirs() }
            File(directory, "${args.getString("cleanupSide")}-${args.getString("cleanupProfile")}-$name.png").outputStream().use {
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally {
            bitmap.recycle()
        }
    }

    @Test
    fun configuredSourceOpensCardsWithNoExtraConfirmation() = runBlocking {
        val profile = args.getString("cleanupProfile")
        assumeTrue(profile in listOf("light", "narrow", "empty"))
        check(BuildConfig.DEBUG && ctx.packageName == "com.tabula.v3.recyclebin.test")
        check(ui.shell("getprop ro.kernel.qemu").trim() == "1")
        val old = args.getString("cleanupSide") == "old"
        val empty = profile == "empty"
        val path = "DCIM/TabulaShow-$profile/"
        val prefs = AppPreferences(ctx)
        val bin = RecycleBinManager.getInstance(ctx)
        val before = bin.loadRecycleBin()
        val counts = prefs.totalReviewedCount to prefs.totalDeletedCount
        val repo = LocalImageRepository(ctx)
        prefs.themeMode = if (profile == "narrow") ThemeMode.DARK else ThemeMode.LIGHT
        prefs.hasCompletedOnboarding = true
        prefs.hasAcknowledgedDisclaimer = true
        prefs.hasStagedCleanupSourceChoice = true
        prefs.stagedCleanupSourceKeys = setOf("external_primary|" + path.trimEnd('/').lowercase())
        IntentTesseractFactory.override(object : TextRecognizer {
            override val isAvailable = true
            override val engineId = "experience-$profile"
            override suspend fun recognize(bitmap: Bitmap) = OcrResult.Success(
                if (empty) listOf("电子发票", "订单凭证") else listOf("满199减30", "有效期至 2025-01-01"),
                0.99f
            )
            override fun close() = Unit
        })
        try {
            repeat(3) { insert(path, it + 1, empty) }
            ui.await("3 indexed samples", {
                runBlocking { repo.getAllImages().count { it.relativePath.equals(path, true) } == created.size }
            })
            ins.startActivitySync(Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            ui.waitFor("回收站", timeoutMs = 45000)
            ui.tap("设置")
            ui.tap("暂存清理")
            ui.waitFor("换来源")
            val label = if (old) "按整理目的凑一批" else "按内容"
            fun actionableTab(): AccessibilityNodeInfo? {
                val node = ui.find(ins.uiAutomation.rootInActiveWindow, label)
                return generateSequence(node) { it.parent }.take(5).firstOrNull {
                    it.isVisibleToUser && it.isClickable && it.isEnabled
                }
            }
            ui.await("enabled tab", { actionableTab() != null })
            snapshot("time")
            val tab = checkNotNull(actionableTab())
            val start = SystemClock.uptimeMillis()
            check(tab.performAction(AccessibilityNodeInfo.ACTION_CLICK))
            if (empty) {
                ui.waitFor(if (old) "暂无清理候选" else "这批没有清理建议")
                snapshot("empty")
            } else {
                fun current() = ui.waitFor("当前候选 sample-")
                val first = current()
                val action = first.actionList.single { it.label?.toString() == "加入待清" }
                val firstMs = SystemClock.uptimeMillis() - start
                ui.waitFor("本地检查完成")
                snapshot("card")
                val firstKey = current().contentDescription.toString()
                check(current().performAction(action.id))
                ui.waitFor("待清单 · 1 张")
                ui.await("advanced to the next sample", { current().contentDescription.toString() != firstKey })
                val nextKey = current().contentDescription.toString()
                ui.tap("待清单 · 1 张")
                ui.waitFor("移入回收站（1 张）")
                snapshot("review")
                ui.tap("返回")
                assertEquals(nextKey, current().contentDescription.toString())
                if (!old) {
                    ui.tap("撤回")
                    ui.waitFor("待清单 · 0 张")
                    assertEquals(firstKey, current().contentDescription.toString())
                }
                val side = args.getString("cleanupSide")
                File(ctx.filesDir, "cleanup-shots/$side-$profile.txt").writeText(
                    "side=$side profile=$profile firstActionableMs=$firstMs entryActions=1\n"
                )
            }
            assertEquals(before, bin.loadRecycleBin())
            assertEquals(counts, prefs.totalReviewedCount to prefs.totalDeletedCount)
        } catch (error: Throwable) {
            ui.dumpTree("cleanup-failed")
            runCatching { snapshot("failed") }
            throw error
        } finally {
            IntentTesseractFactory.override(null)
            created.forEach { ctx.contentResolver.delete(it, null, null) }
        }
    }
}
