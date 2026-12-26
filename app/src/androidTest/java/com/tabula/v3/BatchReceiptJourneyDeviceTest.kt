package com.tabula.v3

import android.Manifest
import android.content.ContentUris
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.Shader
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.MediaStore.MediaColumns as M
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.platform.app.InstrumentationRegistry
import com.tabula.v3.data.preferences.RecommendMode
import com.tabula.v3.data.preferences.SwipeStyle
import com.tabula.v3.data.preferences.TagSelectionMode
import com.tabula.v3.data.preferences.ThemeMode
import com.tabula.v3.data.preferences.WalkSamplingStrategy
import com.tabula.v3.data.repository.AlbumManager
import com.tabula.v3.data.repository.AlbumUsageTracker
import com.tabula.v3.data.repository.DeckCheckpointStore
import com.tabula.v3.data.repository.LocalImageRepository
import com.tabula.v3.data.repository.OrganizerHistory
import com.tabula.v3.data.repository.RecycleBinManager
import com.tabula.v3.data.repository.mediaIdentityKey
import com.tabula.v3.ui.components.CardLiveBadgeProbe
import com.tabula.v3.ui.components.UNDO_SNACKBAR_DURATION_MS
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.Random
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Empty disposable API 35 reader only. No grant, system deletion, or UI deletion confirmation. */
class BatchReceiptJourneyDeviceTest : ViewerGlassDeviceFixture() {
    private val resolver get() = ctx.contentResolver
    private val manager by lazy { AlbumManager.getInstance(ctx) }
    private val bin by lazy { RecycleBinManager.getInstance(ctx) }
    private val nonce = UUID.randomUUID().toString()
    private var tour = false
    private val album get() = if (tour) "青岚湖徒步纪事 · 雨后群山和湖畔日出" else "Receipt-" + nonce.take(10)
    private val tourRoot get() = "Pictures/旅行手记-${nonce.take(8)}/"
    private val path get() = if (tour) "$tourRoot$album/" else "Pictures/R-$nonce/$album/"
    private val seeds = mutableSetOf<Uri>()
    private val tourSources = mutableSetOf<Uri>()
    private var sources = emptyMap<Uri, Row>()
    private data class Row(val uri: Uri, val name: String, val path: String, val sha: String, val size: Int)

    @Test fun markThenCreateAndReadHistory() = exercise(two = true) {
        val initial = media()
        val first = front(sources.keys)
        gesture(first, up = true)
        await("mark accepted") { "撤销单张" in labels() }
        val second = front(sources.keys - first.uri)
        await("only first in recycle bin") {
            deleted().singleOrNull()?.uri == first.uri && "撤销单张" !in labels()
        }
        check(media() == initial)
        check(history().single { it.rows.isNotEmpty() }.rows.single().uri == first.uri)

        archive(second)
        receipt(reviewed = 1, binned = 1, pending = true)
        check(manager.getLastPendingArchive()?.imageUri == second.uri.toString())
        receipt(reviewed = 2, binned = 1, created = 1)
        val after = media()
        check(after.filterKeys { it in initial } == initial)
        val copy = (after - initial.keys).values.single()
        verifyArchive(second, copy, "已新建副本")
        check(deleted().single().uri == first.uri)
        check(media() == after)
        checkHistoryDialog("已新建副本", copy.uri.toString())
        check(deleted().single().uri == first.uri && media() == after)
    }

    @Test fun undoLastThenReuseExactCopy() = exercise {
        val only = front(sources.keys)
        val existing = seed(only.name, bytes(only.uri))
        val before = media()
        check(before.getValue(existing).sha == only.sha)
        val baseline = history()
        archive(only)
        receipt(reviewed = 0, pending = true)
        press("撤销")
        front(sources.keys)
        SystemClock.sleep(UNDO_SNACKBAR_DURATION_MS + 250)
        check(manager.getLastPendingArchive() == null && media() == before && deleted().isEmpty())
        check(history() == baseline && proof(only) == null && manager.getSourceImagesForAlbum(album).isEmpty())

        archive(only)
        receipt(reviewed = 0, pending = true)
        receipt(reviewed = 1, reused = 1)
        verifyArchive(only, before.getValue(existing), "已复用副本")
        check(media() == before && deleted().isEmpty())
        checkHistoryDialog("已复用副本", existing.toString())
    }

    @Test fun openHistoryReceivesSettledArchive() = exercise {
        val only = front(sources.keys)
        val before = media()
        archive(only)
        receipt(reviewed = 0, pending = true)
        press("整理历史")
        await("history open before commit", 2_000) {
            val text = labels()
            "重新核对" in text && "正在核对回收站…" !in text
        }
        check(manager.getLastPendingArchive()?.imageUri == only.uri.toString())
        await("archive recorded on disk") { history().any { it.title == "已新建副本 · $album" } }
        val after = media()
        check(after.filterKeys { it in before } == before)
        val copy = (after - before.keys).values.single()
        verifyArchive(only, copy, "已新建副本")
        await("already-open history reflects settled result", 4_000, diagnostics = { "text=${labels()}" }) {
            val text = labels()
            "已新建副本 · $album" in text && text.any { it.contains(copy.uri.toString()) }
        }
        press("关闭")
        receipt(reviewed = 1, created = 1)
        check(media() == after && deleted().isEmpty())
    }

    @Test fun unavailableTargetRetainsOriginalThenNextBatch() = exercise {
        val only = front(sources.keys)
        val before = media()
        val anchor = seeds.single()
        archive(only)
        // Hide only the test-owned target during the undo window. No physical deletion.
        check(before.getValue(anchor).path == path)
        setPending(anchor, true)
        try {
            check(manager.getLastPendingArchive()?.imageUri == only.uri.toString())
            receipt(reviewed = 0, pending = true)
            val reason = "图集位置已更改或无法访问"
            receipt(reviewed = 0, failure = reason)
            val item = result(reason)
            check(item.detail.contains("原图已保留") && item.detail.contains(only.name))
            check(proof(only) == null && manager.getSourceImagesForAlbum(album).isEmpty())
            checkHistoryDialog(reason, "原图已保留")
        } finally {
            setPending(anchor, false)
        }
        check(media() == before && deleted().isEmpty())
        await("failed photo retained for retry") {
            runBlocking {
                val eligible = LocalImageRepository(ctx).loadAllData().allImages
                DeckCheckpointStore.get(ctx).restore(prefs.recommendMode, eligible).singleOrNull()?.uri == only.uri
            }
        }
        press("再来一组")
        front(sources.keys)
        check("本组有操作失败" !in labels() && media() == before)
        // A subsequent ordinary keep must not carry the failure into the new receipt.
        gesture(only, up = null)
        receipt(reviewed = 1)
        check(deleted().isEmpty() && media() == before)
    }

    @Test fun failedArchiveRetriesAloneBeforeAnUnvisitedFullBatch() = exercise(many = retryBatchSize * 3) {
        val before = media()
        val anchor = seeds.single()
        val reason = "图集位置已更改或无法访问"
        val repository = LocalImageRepository(ctx)
        val versions = runBlocking { repository.loadAllData() }.allImages.associateBy { it.uri }
        val firstBatch = waitForTail("initial full recommendation") { it.size == retryBatchSize }
        check(firstBatch.distinct().size == retryBatchSize)
        val unvisited = sources.keys - firstBatch.toSet()
        check(unvisited.size >= retryBatchSize)
        val picked = prefs.getPickCooldownIndex()
        check(firstBatch.all { picked.byIdentityKey.containsKey(versions.getValue(it).mediaIdentityKey()) })
        check(unvisited.none { picked.byIdentityKey.containsKey(versions.getValue(it).mediaIdentityKey()) })

        firstBatch.dropLast(1).forEachIndexed { index, uri ->
            gesture(front(setOf(uri)), up = null)
            waitForTail("first batch advanced from $uri") { it == firstBatch.drop(index + 1) }
        }
        val failed = front(setOf(firstBatch.last()))
        archive(failed)
        setPending(anchor, true)
        try {
            check(manager.getLastPendingArchive()?.imageUri == failed.uri.toString())
            receipt(reviewed = retryBatchSize - 1, pending = true)
            receipt(reviewed = retryBatchSize - 1, failure = reason)
            val failure = result(reason)
            check(failure.detail.contains(failed.name) && failure.detail.contains("原图已保留"))
            check(proof(failed) == null && manager.getSourceImagesForAlbum(album).isEmpty())
        } finally {
            setPending(anchor, false)
        }
        check(media() == before && deleted().isEmpty())
        waitForTail("failed original is the only persisted retry") { it == listOf(failed.uri) }
        check(prefs.getPickCooldownIndex() == picked) { "A full first batch must leave its cool-down records intact" }
        check(runBlocking { repository.loadAllData() }.allImages.single { it.uri == failed.uri } ==
            versions.getValue(failed.uri))

        press("再来一组")
        front(setOf(failed.uri))
        waitForTail("retry is a standalone group") { it == listOf(failed.uri) }
        check(prefs.getPickCooldownIndex() == picked) { "Opening the retry unexpectedly pulled a recommendation" }
        archive(failed)
        receipt(reviewed = 0, pending = true)
        receipt(reviewed = 1, created = 1)
        val after = media()
        check(after.filterKeys { it in before } == before)
        val copy = (after - before.keys).values.single()
        check(copy.path == path && copy.name == failed.name && copy.sha == failed.sha && copy.size == failed.size)
        val evidence = requireNotNull(proof(failed))
        check(evidence.albumId == album && evidence.destinationUri == copy.uri.toString() &&
            evidence.sha256Hex == failed.sha && evidence.byteCount == failed.size.toLong())
        check(manager.getSourceImagesForAlbum(album) == listOf(failed.uri))
        val results = history().filter { it.title.endsWith(" · $album") }
        check(results.map { it.title } == listOf("已新建副本 · $album", "$reason · $album"))
        check(results.all { it.detail.contains(failed.name) && it.detail.contains(path.trimEnd('/')) })
        check(results.first().detail.contains(copy.uri.toString()) && results.last().detail.contains("原图已保留"))
        check(sources.values.filterNot { it.uri == failed.uri }.all { proof(it) == null })

        press("再来一组")
        val fresh = waitForTail("full unvisited recommendation after the standalone retry") {
            it.size == retryBatchSize && it.all(unvisited::contains)
        }
        check(fresh.distinct().size == retryBatchSize)
        front(setOf(fresh.first()))
        check(prefs.getPickCooldownIndex().byIdentityKey.keys - picked.byIdentityKey.keys ==
            fresh.map { versions.getValue(it).mediaIdentityKey() }.toSet())
        check(media() == after && deleted().isEmpty())
        println("BatchReceipt retry original=${failed.uri} first=$firstBatch copy=${copy.uri} fresh=$fresh")
    }

    @Test fun captureTour45() {
        assumeTrue("Enable explicitly with -e tour45 true",
            InstrumentationRegistry.getArguments().getString("tour45") == "true")
        tour = true
        exercise {
            val dir = File(requireNotNull(ctx.getExternalFilesDir(null)), "tour45/$nonce")
            check(dir.mkdirs())
            Log.i(TOUR_TAG, "READY path=${dir.absolutePath}")
            val before = media()
            val marked = front(sources.keys)
            tourFrame(dir, "01-deck", 4_000)
            gesture(marked, up = true)
            await("recycle undo", 2_500) { "撤销单张" in labels() || tourNode("撤销单张") != null }
            tourFrame(dir, "02-recycle-undo", 1_000)
            await("one marked photo") { deleted().singleOrNull()?.uri == marked.uri }

            val kept = front(sources.keys - marked.uri)
            tourFrame(dir, "03-keep-card", 2_000)
            gesture(kept, up = null)
            val archived = front(sources.keys - setOf(marked.uri, kept.uri))
            gesture(archived, up = false)
            await("archive chooser") { "选择相册" in labels() && tourNode("搜索相册") != null }
            tourFrame(dir, "04-archive-chooser", 4_000)
            val search = requireNotNull(tourNode("搜索相册"))
            bounds(search).let { tap(it.centerX(), it.centerY()) }
            var field: AccessibilityNodeInfo? = null
            await("search input") {
                field = tourNodes().firstOrNull { it.isEditable }
                field != null
            }
            val query = "雨后群山"
            check(requireNotNull(field).performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, query)
            }))
            val imeSearch = AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id
            tourNodes().firstOrNull { it.isEditable && it.actionList.any { action -> action.id == imeSearch } }
                ?.performAction(imeSearch)
            await("filtered target", diagnostics = { "text=${labels()}" }) {
                val shown = labels()
                tourNodes().any { it.isEditable && it.text?.toString() == query } &&
                    album in shown && tourDecoys.none { it in shown }
            }
            tourFrame(dir, "05-filtered-destination", 4_000)
            press(album)
            await("chosen target pending", 2_200) { manager.getLastPendingArchive() != null }
            val pending = requireNotNull(manager.getLastPendingArchive())
            check(pending.imageUri == archived.uri.toString() && pending.albumId == album &&
                pending.copyTarget?.volumeName == MediaStore.VOLUME_EXTERNAL_PRIMARY &&
                pending.copyTarget?.relativePath?.trimEnd('/') == path.trimEnd('/'))
            receipt(reviewed = 2, binned = 1, pending = true)
            tourFrame(dir, "06-archive-pending", 900)
            receipt(reviewed = 3, binned = 1, created = 1)
            val after = media()
            check(after.filterKeys { it in before } == before)
            val copy = (after - before.keys).values.single()
            verifyArchive(archived, copy, "已新建副本")
            check(copy.size == archived.size && deleted().single().uri == marked.uri)
            check(history().any { it.rows.singleOrNull()?.uri == marked.uri })
            check(sources.values.filter { it != archived }.all { proof(it) == null })
            tourFrame(dir, "07-completed-receipt", 5_000)

            press("整理历史")
            await("history shows archive and exact returned URI") {
                val shown = labels()
                "已新建副本 · $album" in shown && shown.any { it.contains(copy.uri.toString()) }
            }
            tourFrame(dir, "08-history", 5_000)
            press("关闭")
            receipt(reviewed = 3, binned = 1, created = 1)
            tourFrame(dir, "09-returned-receipt", 3_000)
            press("再来一组")
            front(sources.keys - marked.uri)
            tourFrame(dir, "10-next-batch", 3_000)
            check(media() == after && deleted().single().uri == marked.uri)
            Log.i(TOUR_TAG, "COMPLETE original=${archived.uri} copy=${copy.uri} bin=${marked.uri} path=$dir")
        }
    }

    private fun tourNodes() = nodes().filter { it.isVisibleToUser && it.packageName?.toString() == ctx.packageName }

    private fun tourNode(label: String) = tourNodes().firstOrNull {
        it.text?.toString() == label || it.contentDescription?.toString() == label
    }

    private fun tourFrame(dir: File, stage: String, holdMs: Long) {
        val bitmap = requireNotNull(ins.uiAutomation.takeScreenshot())
        val file = File(dir, "$stage.png")
        try {
            file.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally {
            bitmap.recycle()
        }
        Log.i(TOUR_TAG, "FRAME $stage ${file.absolutePath}")
        SystemClock.sleep(holdMs)
    }

    private val tourDecoys = listOf("林间步道 · 初秋", "海岸散步 · 傍晚")

    private fun startTourDeck() {
        val title = listOf("湖畔晨光", "群山薄雾", "林间暮色")
        title.forEachIndexed { index, name ->
            insertFixture("$name.png", landscape(index), "${tourRoot}旅途影像/", tourSources)
        }
        tourDecoys.forEachIndexed { index, name ->
            insertFixture("封面.png", landscape(index + 1), "$tourRoot$name/", seeds)
        }
        runBlocking {
            (tourDecoys + album).forEach { manager.setAlbumExcludedFromRecommend(it, true) }
        }
        activity = ins.startActivitySync(Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    private fun landscape(scene: Int): ByteArray {
        val width = 720
        val height = 960
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        val sky = listOf(0xff668ca1, 0xff81989d, 0xff756b8e)[scene].toInt()
        val horizon = listOf(0xfff6c88f, 0xffcadaae, 0xffdfaa96)[scene].toInt()
        val random = Random(94L + scene)
        try {
            paint.shader = LinearGradient(0f, 0f, 0f, 610f, sky, horizon, Shader.TileMode.CLAMP)
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), paint)
            paint.shader = null
            paint.color = 0x99fff4cf.toInt()
            canvas.drawCircle(475f - scene * 95f, 303f + scene * 11f, 31f, paint)
            val ridgeColors = listOf(0xff879c9c, 0xff5e7a79, 0xff405f5e)
            ridgeColors.forEachIndexed { layer, color ->
                val ridge = Path().apply {
                    moveTo(0f, 640f)
                    for (step in 0..80) {
                        val x = step * 9f
                        val base = 430f + layer * 39f
                        val hills = kotlin.math.sin(step * 0.087 + layer * 0.91 + scene * 1.2) * 95
                        val rock = kotlin.math.sin(step * 0.39 - layer * 1.6) * 26
                        lineTo(x, (base + hills + rock + random.nextInt(14)).toFloat())
                    }
                    lineTo(width.toFloat(), 640f)
                    close()
                }
                paint.color = color.toInt()
                canvas.drawPath(ridge, paint)
            }
            paint.alpha = 255
            paint.shader = LinearGradient(0f, 610f, 0f, height.toFloat(), 0xff7d9b98.toInt(),
                0xff304f59.toInt(), Shader.TileMode.CLAMP)
            canvas.drawRect(0f, 612f, width.toFloat(), height.toFloat(), paint)
            paint.shader = null
            repeat(230) {
                val x = random.nextInt(width).toFloat()
                val y = 615f + random.nextInt(345)
                paint.color = if (it % 3 == 0) 0x36e6cfaa else 0x2cb5d1ca
                paint.strokeWidth = 1f + (y - 615f) / 190f
                canvas.drawLine(x, y, x + 4 + random.nextInt(80), y, paint)
            }
            return ByteArrayOutputStream().use {
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
                it.toByteArray()
            }
        } finally {
            bitmap.recycle()
        }
    }

    private fun exercise(two: Boolean = false, many: Int? = null, scenario: () -> Unit) {
        check(Build.VERSION.SDK_INT == 35 && ctx.packageName == "com.tabula.v3.glass45.rc1")
        check(ins.context.packageName == "${ctx.packageName}.test" &&
            Build.HARDWARE in setOf("ranchu", "goldfish"))
        val qemu = ParcelFileDescriptor.AutoCloseInputStream(
            ins.uiAutomation.executeShellCommand("getprop ro.kernel.qemu")
        ).bufferedReader().use { it.readText().trim() }
        check(qemu == "1" && ctx.checkSelfPermission(Manifest.permission.READ_MEDIA_IMAGES) ==
            PackageManager.PERMISSION_GRANTED)
        check(media(requireEmpty = true).isEmpty() && deleted().isEmpty() && pendingDeletion().isEmpty())
        check(history().size < 98 && history().none { it.title.endsWith(" · $album") })
        if (tour) check(history().isEmpty()) { "The tour requires an empty isolated history" }
        check(manager.getLastPendingArchive() == null && prefs.currentCleanupAlbumId == null)
        val style = prefs.swipeStyle
        val mode = prefs.tagSelectionMode
        val sort = prefs.smartSortEnabled
        val oldBatchSize = prefs.batchSize
        val oldWalk = prefs.walkSamplingStrategy
        val oldRanking = prefs.preferHomeIntentRanking
        val oldOnboarding = prefs.hasCompletedOnboarding
        val oldDisclaimer = prefs.hasAcknowledgedDisclaimer
        val oldRecommendation = prefs.recommendMode
        val oldGlass = prefs.liquidGlassLabEnabled
        val oldTheme = prefs.themeMode
        val metadata = File(ctx.filesDir, "albums_metadata.json")
        val originalMetadata = if (tour && metadata.exists()) metadata.readBytes() else null
        var started = false
        try {
            prefs.swipeStyle = SwipeStyle.DRAW
            prefs.tagSelectionMode = TagSelectionMode.LIST_POPUP
            prefs.smartSortEnabled = false
            if (many != null || tour) {
                prefs.batchSize = retryBatchSize
                prefs.walkSamplingStrategy = WalkSamplingStrategy.UNIFORM
                prefs.preferHomeIntentRanking = false
            }
            val image = Bitmap.createBitmap(48, 48, Bitmap.Config.ARGB_8888)
            val stream = ByteArrayOutputStream()
            try {
                if (tour) {
                    stream.write(landscape(0))
                } else {
                    image.eraseColor(0xff28816b.toInt())
                    check(image.compress(Bitmap.CompressFormat.PNG, 100, stream))
                }
            } finally {
                image.recycle()
            }
            // startDeck excludes this pre-existing physical bucket only from recommendations.
            seed(if (tour) "湖畔封面.png" else "anchor-$nonce.png", stream.toByteArray())
            ins.runOnMainSync { CardLiveBadgeProbe.enabled = true }
            when {
                tour -> {
                    prefs.hasCompletedOnboarding = true
                    prefs.hasAcknowledgedDisclaimer = true
                    prefs.recommendMode = RecommendMode.RANDOM_WALK
                    prefs.liquidGlassLabEnabled = true
                    prefs.themeMode = if (InstrumentationRegistry.getArguments().getString("tourDark") == "true") {
                        ThemeMode.DARK
                    } else ThemeMode.LIGHT
                    startTourDeck()
                }
                many != null -> startDeck(true, *Array(many) { index ->
                    if (index % 2 == 0) FixtureTone.BRIGHT else FixtureTone.DARK
                })
                two -> startDeck(true, FixtureTone.BRIGHT, FixtureTone.DARK)
                else -> startDeck(true, FixtureTone.BRIGHT)
            }
            started = true
            if (tour) {
                val before = media()
                check(before.keys == tourSources + seeds)
                sources = before - seeds
                front(tourSources)
            } else {
                val first = openCard()
                val before = media()
                if (many == null) {
                    val known = if (two) listOf(first, otherFixture(first)) else listOf(first)
                    check(before.keys == known.map { it.uri }.toSet() + seeds)
                    check(known.all { before.getValue(it.uri).name == it.name })
                } else {
                    val fixtureRows = before - seeds
                    check(fixtureRows.size == many && first.uri in fixtureRows)
                    check(fixtureRows.values.all { it.path == before.getValue(first.uri).path })
                }
                sources = before - seeds
                closeViewer()
                front(setOf(first.uri))
            }
            scenario()
            check(manager.getLastPendingArchive() == null && pendingDeletion().isEmpty())
        } finally {
            try {
                if (started) {
                    // Closing a Deck with a live undo can commit it. Let the original timer drain.
                    if (manager.getLastPendingArchive() != null || "撤销单张" in labels()) {
                        SystemClock.sleep(UNDO_SNACKBAR_DURATION_MS + 500)
                    }
                    ins.runOnMainSync { activity.finish() }
                    ins.waitForIdleSync()
                }
                val marked = deleted().filter { it.uri in sources }
                if (marked.isNotEmpty()) runBlocking { bin.removeAllFromRecycleBin(marked) }
                if (sources.isNotEmpty()) {
                    val copies = media().values.filter { copy ->
                        copy.uri !in seeds && copy.path == path && sources.values.any {
                            it.name == copy.name && it.sha == copy.sha && it.size == copy.size
                        }
                    }
                    copies.forEach { check(resolver.delete(it.uri, null, null) == 1) }
                    runBlocking { manager.clearDeletedUris(sources.keys.map { it.toString() }.toSet()) }
                }
            } finally {
                ins.runOnMainSync {
                    CardLiveBadgeProbe.enabled = false
                    CardLiveBadgeProbe.active = null
                }
                prefs.swipeStyle = style
                prefs.tagSelectionMode = mode
                prefs.smartSortEnabled = sort
                if (many != null || tour) {
                    prefs.batchSize = oldBatchSize
                    prefs.walkSamplingStrategy = oldWalk
                    prefs.preferHomeIntentRanking = oldRanking
                    val cooldownKeys = sources.keys.map { "${MediaStore.VOLUME_EXTERNAL_PRIMARY}|${ContentUris.parseId(it)}" }
                    prefs.removeImagesFromCooldownByIdentity(cooldownKeys)
                }
                AlbumUsageTracker.getInstance(ctx).clearAlbumRecords(album)
                try {
                    (seeds + tourSources).forEach { check(resolver.delete(it, null, null) == 1) }
                } finally {
                    if (tour) {
                        prefs.hasCompletedOnboarding = oldOnboarding
                        prefs.hasAcknowledgedDisclaimer = oldDisclaimer
                        prefs.recommendMode = oldRecommendation
                        prefs.themeMode = oldTheme
                        prefs.liquidGlassLabEnabled = oldGlass
                        if (originalMetadata == null) {
                            check(!metadata.exists() || metadata.delete())
                        } else {
                            metadata.writeBytes(originalMetadata)
                        }
                        runBlocking { manager.initialize() }
                    }
                }
            }
        }
    }

    private val retryBatchSize = 5

    private fun waitForTail(description: String, condition: (List<Uri>) -> Boolean): List<Uri> {
        var current = emptyList<Uri>()
        await(description, diagnostics = { "tail=$current text=${labels()}" }) {
            current = runBlocking {
                val eligible = LocalImageRepository(ctx).loadAllData().allImages.filter { it.uri in sources }
                DeckCheckpointStore.get(ctx).restore(prefs.recommendMode, eligible).map { it.uri }
            }
            condition(current)
        }
        return current
    }

    private fun front(allowed: Set<Uri>): Row {
        var current: Row? = null
        await("decoded front among $allowed") {
            ins.runOnMainSync {
                val state = CardLiveBadgeProbe.active?.invoke()
                if (state != null && state.settled && state.photoDecoded && state.imageWindow != null &&
                    activity.hasWindowFocus()) {
                    current = sources[Uri.parse(state.photoUri)]?.takeIf { it.uri in allowed }
                }
            }
            current != null
        }
        return requireNotNull(current)
    }

    private fun gesture(row: Row, up: Boolean?) {
        front(setOf(row.uri))
        val screen = displayBounds()
        val x = screen.centerX()
        val y = screen.centerY()
        val delta = screen.height() / 4
        when (up) {
            true -> swipe(x, y + delta / 2, x, y - delta)
            false -> swipe(x, y - delta / 2, x, y + delta)
            null -> swipe(x - screen.width() / 4, y, x + screen.width() / 4, y)
        }
    }

    private fun archive(row: Row) {
        gesture(row, up = false)
        await("real album selection") { "选择相册" in labels() }
        press(album)
        await("pending archive", 2_500) { manager.getLastPendingArchive() != null }
        val action = requireNotNull(manager.getLastPendingArchive())
        check(action.imageUri == row.uri.toString() && action.albumId == album &&
            action.copyTarget?.volumeName == MediaStore.VOLUME_EXTERNAL_PRIMARY &&
            action.copyTarget?.relativePath?.trimEnd('/') == path.trimEnd('/'))
    }

    private fun receipt(
        reviewed: Int, binned: Int = 0, created: Int = 0, reused: Int = 0,
        pending: Boolean = false, failure: String? = null
    ) {
        val required = buildSet {
            add(when {
                pending -> "整理结果待确认"
                failure != null -> "本组有操作失败"
                else -> "本组整理结果"
            })
            add("已处理 $reviewed 张照片")
            add("已归档 ${created + reused} 次")
            add("新建副本 $created 次 · 复用已有副本 $reused 次")
            add("已移入回收站 $binned 次")
            if (pending) {
                add("待确认 1 次")
                add("撤销")
            } else add("再来一组")
            if (failure != null) {
                add("失败 1 次")
                add("最近一次失败：$failure")
            }
        }
        var seen = emptySet<String>()
        await("receipt $required", if (pending) 2_600 else 15_000, diagnostics = { "seen=$seen" }) {
            seen = labels()
            seen.containsAll(required) && (pending || seen.none { it.startsWith("待确认 ") }) &&
                (failure != null || seen.none { it.startsWith("失败 ") })
        }
        if (pending) check(manager.getLastPendingArchive() != null)
        println("BatchReceipt $album $required")
    }

    private fun verifyArchive(source: Row, copy: Row, title: String) {
        check(copy.path == path && copy.uri != source.uri && copy.name == source.name && copy.sha == source.sha)
        val entry = result(title)
        check(entry.detail.contains(source.name) && entry.detail.contains(copy.uri.toString()))
        val proof = requireNotNull(proof(source))
        check(proof.albumId == album && proof.destinationUri == copy.uri.toString() &&
            proof.sha256Hex == source.sha && proof.byteCount == source.size.toLong())
        check(manager.getSourceImagesForAlbum(album) == listOf(source.uri))
        println("BatchReceipt $title original=${source.uri} destination=${copy.uri} bytes=${copy.size}")
    }

    private fun result(title: String): com.tabula.v3.data.repository.HistoryItem {
        await("history for $album") { history().any { it.title.endsWith(" · $album") } }
        return history().single { it.title.endsWith(" · $album") }.also {
            check(it.title == "$title · $album" && it.detail.contains(path.trimEnd('/')))
        }
    }

    private fun checkHistoryDialog(title: String, detail: String) {
        press("整理历史")
        await("receipt history with $detail") {
            val text = labels()
            "$title · $album" in text && text.any { it.contains(detail) }
        }
        press("关闭")
        await("back to receipt") { "再来一组" in labels() }
    }

    private fun labels() = nodes().filter { it.isVisibleToUser && it.packageName?.toString() == ctx.packageName }
        .mapNotNull { it.text?.toString() }.toSet()

    private fun press(label: String) {
        var last: Rect? = null
        await("stable $label", diagnostics = { "text=${labels()}" }) {
            val current = nodes().firstOrNull {
                it.packageName?.toString() == ctx.packageName && it.isVisibleToUser && it.isEnabled &&
                    it.text?.toString() == label && !bounds(it).isEmpty
            }?.let(::bounds)
            val stable = last != null && current == last
            last = current
            stable
        }
        requireNotNull(last).let { tap(it.centerX(), it.centerY()) }
    }

    private fun deleted() = runBlocking { bin.readRecycleBinForReview() }
    private fun pendingDeletion() = runBlocking { bin.pendingDeletionUris() }
    private fun history() = runBlocking { OrganizerHistory.read(ctx) }
    private fun proof(row: Row) = runBlocking { manager.copyEvidenceStore.loadAll()[row.uri.toString()] }
    private fun bytes(uri: Uri) = requireNotNull(resolver.openInputStream(uri)).use { it.readBytes() }

    private fun media(requireEmpty: Boolean = false): Map<Uri, Row> {
        val query = Bundle().apply {
            putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
            putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE)
        }
        val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
        val columns = arrayOf(M.VOLUME_NAME, M._ID, M.DISPLAY_NAME, M.RELATIVE_PATH, M.OWNER_PACKAGE_NAME,
            M.IS_PENDING, M.IS_TRASHED)
        return requireNotNull(resolver.query(collection, columns, query, null)).use { cursor ->
            if (requireEmpty) check(cursor.count == 0) { "Empty image table required, including pending and trash" }
            buildMap {
                while (cursor.moveToNext()) {
                    check(cursor.getString(4) == ctx.packageName && cursor.getInt(5) == 0 && cursor.getInt(6) == 0)
                    val volume = MediaStore.Images.Media.getContentUri(cursor.getString(0))
                    val uri = ContentUris.withAppendedId(volume, cursor.getLong(1))
                    val content = bytes(uri)
                    val sha = MessageDigest.getInstance("SHA-256").digest(content).joinToString("") { "%02x".format(it) }
                    put(uri, Row(uri, cursor.getString(2), cursor.getString(3), sha, content.size))
                }
            }
        }
    }

    private fun setPending(uri: Uri, value: Boolean) {
        check(uri in seeds)
        check(resolver.update(uri, ContentValues().apply { put(M.IS_PENDING, if (value) 1 else 0) }, null, null) == 1)
    }

    private fun seed(name: String, data: ByteArray): Uri = insertFixture(name, data, path, seeds)

    private fun insertFixture(name: String, data: ByteArray, relativePath: String, owned: MutableSet<Uri>): Uri {
        val base = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val uri = requireNotNull(resolver.insert(base, ContentValues().apply {
            put(M.RELATIVE_PATH, relativePath)
            put(M.DISPLAY_NAME, name)
            put(M.MIME_TYPE, "image/png")
            put(M.IS_PENDING, 1)
        }))
        owned.add(uri)
        requireNotNull(resolver.openOutputStream(uri)).use { it.write(data) }
        check(resolver.update(uri, ContentValues().apply { put(M.IS_PENDING, 0) }, null, null) == 1)
        return uri
    }

    private companion object {
        const val TOUR_TAG = "TabulaTour45"
    }
}
