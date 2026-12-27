package com.tabula.v3

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ActivityScenario
import com.tabula.v3.data.preferences.RecommendMode
import com.tabula.v3.data.preferences.SwipeStyle
import com.tabula.v3.data.repository.AlbumCleanupEngine
import com.tabula.v3.data.repository.HistoryItem
import com.tabula.v3.data.repository.LocalImageRepository
import com.tabula.v3.data.repository.OrganizerHistory
import com.tabula.v3.data.repository.RecycleBinManager
import com.tabula.v3.data.repository.mediaIdentityKey
import com.tabula.v3.ui.components.CardLiveBadgeObservation
import com.tabula.v3.ui.components.CardLiveBadgeProbe
import com.tabula.v3.ui.components.buildMonthInfos
import java.io.File
import java.util.Calendar
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Test

class CleanupSwitchDeviceTest : ViewerGlassDeviceFixture() {
    private data class Target(val id: String, val label: String, val photos: Set<Uri>)
    private enum class Extra { AUTO_NEXT, HELD }
    private val engine get() = AlbumCleanupEngine.getInstance(ctx)

    @Test fun albums() = exercise(byMonth = false)
    @Test fun months() = exercise(byMonth = true)
    @Test fun automaticNextAlbumResumesItsPosition() = exercise(byMonth = false, extra = Extra.AUTO_NEXT)
    @Test fun changedPhotoHoldsProgressUntilConfirmed() = exercise(byMonth = false, extra = Extra.HELD)

    private fun exercise(byMonth: Boolean, extra: Extra? = null) {
        check(Build.VERSION.SDK_INT == 35 && ctx.packageName == "com.tabula.v3.glass45.rc1")
        val qemu = ParcelFileDescriptor.AutoCloseInputStream(
            ins.uiAutomation.executeShellCommand("getprop ro.kernel.qemu")
        ).bufferedReader().use { it.readText().trim() }
        check(qemu == "1") { "Use a dedicated emulator" }
        check(ctx.checkSelfPermission(Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED)
        val repository = LocalImageRepository(ctx)
        check(runBlocking { repository.loadAllData() }.allImages.isEmpty()) { "An empty image library is required" }
        val bin = RecycleBinManager.getInstance(ctx)
        check(runBlocking { bin.readRecycleBinForReview().isEmpty() && bin.pendingDeletionUris().isEmpty() })
        val history = runBlocking { OrganizerHistory.read(ctx) }
        val originalOnboarding = prefs.hasCompletedOnboarding
        val originalDisclaimer = prefs.hasAcknowledgedDisclaimer
        val originalMode = prefs.recommendMode
        val originalStyle = prefs.swipeStyle
        val originalGlass = prefs.liquidGlassLabEnabled
        val originalTarget = prefs.currentCleanupAlbumId
        check(originalTarget == null) { "The candidate must start outside dedicated cleanup" }
        val owned = linkedSetOf<Uri>()
        val eligibleTargets = mutableListOf<Target>()
        val nonce = UUID.randomUUID().toString().take(8)
        val albumNames = (0..1).map { "Cleanup-$nonce-${it + 1}" }
        try {
            prefs.hasCompletedOnboarding = true
            prefs.hasAcknowledgedDisclaimer = true
            prefs.recommendMode = RecommendMode.RANDOM_WALK
            prefs.swipeStyle = SwipeStyle.SHUFFLE
            prefs.liquidGlassLabEnabled = false
            val folders = albumNames.mapIndexed { slot, album ->
                List(3) { index ->
                    val calendar = Calendar.getInstance().apply {
                        clear()
                        set(2009, slot, 10 + index, 12, 0)
                    }
                    seed(
                        album, "photo-$nonce-$slot-$index.jpg", slot * 3 + index,
                        owned, calendar.timeInMillis.takeIf { byMonth }
                    )
                }.toSet()
            }
            val originals = owned.associateWith(::readBytes)
            val images = runBlocking { repository.loadAllData().allImages }
            check(images.map { it.uri }.toSet() == owned)
            val targets = if (byMonth) {
                val months = buildMonthInfos(images)
                folders.map { folder ->
                    val month = months.single { it.images.map { row -> row.uri }.toSet() == folder }
                    Target(month.cleanupAlbumId, month.displayName, folder)
                }
            } else albumNames.zip(folders) { name, folder -> Target(name, name, folder) }
            check(targets.all { engine.getTotalGroups(it.id) == -1 && engine.getCheckpoint(it.id) == null }) {
                "The candidate already has cleanup data for a fixture target"
            }
            eligibleTargets += targets
            ins.runOnMainSync { CardLiveBadgeProbe.enabled = true }
            val identityByUri = images.associate { it.uri to it.mediaIdentityKey() }
            val (a, b) = targets
            if (extra != null) {
                verifyExtra(extra, a, b, identityByUri)
                checkUnchangedMedia(originals, history)
                return
            }
            lateinit var resume: Uri
            lateinit var checkpoint: Pair<List<String>, Int>
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                choose(a, byMonth)
                click("开始整理")
                waitForPickerDismissed()
                val first = front(a)
                val initialCheckpoint = awaitCheckpoint(a, first, identityByUri)

                choose(b, byMonth)
                ins.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
                waitForPickerDismissed()
                check(front(a) == first)
                check(prefs.currentCleanupAlbumId == a.id)
                check(engine.getCheckpoint(a.id) == initialCheckpoint)
                check(engine.getCheckpoint(b.id) == null && engine.getTotalGroups(b.id) == -1)
                advance(scenario, a, first)
                val checkpointA = awaitCheckpoint(a, front(a), identityByUri)

                choose(b, byMonth)
                click("开始整理")
                waitForPickerDismissed()
                val firstB = front(b)
                awaitCheckpoint(b, firstB, identityByUri)
                advance(scenario, b, firstB)
                resume = front(b)
                checkpoint = awaitCheckpoint(b, resume, identityByUri)
                check(checkpoint.second == 1)
                check(engine.getCheckpoint(a.id) == checkpointA)

                click("设置")
                click("显示设置")
                tapSettingsBack("display settings subpage") {
                    visible("每组显示数量") != null && visible("显示设置") != null
                }
                tapSettingsBack("main settings page") {
                    visible("每组显示数量") == null && visible("设置") != null && visible("显示设置") != null
                }
                check(front(b) == resume)
                check(awaitCheckpoint(b, resume, identityByUri) == checkpoint)
            }
            ActivityScenario.launch(MainActivity::class.java).use {
                choose(b, byMonth)
                click("开始整理")
                waitForPickerDismissed()
                check(front(b) == resume)
                check(awaitCheckpoint(b, resume, identityByUri) == checkpoint)
            }
            checkUnchangedMedia(originals, history)
            println("CleanupSwitch byMonth=$byMonth first=${a.id} second=${b.id} resumed=$resume index=${checkpoint.second}")
        } finally {
            try {
                owned.forEach { ctx.contentResolver.delete(it, null, null) }
            } finally {
                try {
                    if (eligibleTargets.isNotEmpty()) {
                        engine.exitCleanupMode()
                        eligibleTargets.forEach(::clearFixtureTarget)
                    }
                } finally {
                    ins.runOnMainSync {
                        CardLiveBadgeProbe.enabled = false
                        CardLiveBadgeProbe.active = null
                    }
                    prefs.hasCompletedOnboarding = originalOnboarding
                    prefs.hasAcknowledgedDisclaimer = originalDisclaimer
                    prefs.recommendMode = originalMode
                    prefs.swipeStyle = originalStyle
                    prefs.liquidGlassLabEnabled = originalGlass
                    prefs.currentCleanupAlbumId = originalTarget
                }
            }
        }
    }

    private fun checkUnchangedMedia(
        originals: Map<Uri, ByteArray>,
        history: List<HistoryItem>
    ) {
        check(runBlocking { LocalImageRepository(ctx).loadAllData().allImages }.map { it.uri }.toSet() == originals.keys)
        originals.forEach { (uri, bytes) -> check(bytes.contentEquals(readBytes(uri))) }
        val bin = RecycleBinManager.getInstance(ctx)
        check(runBlocking {
            bin.readRecycleBinForReview().isEmpty() && bin.pendingDeletionUris().isEmpty() &&
                OrganizerHistory.read(ctx) == history
        })
    }

    private fun verifyExtra(extra: Extra, a: Target, b: Target, identityByUri: Map<Uri, String>) {
        lateinit var resume: Uri
        lateinit var checkpoint: Pair<List<String>, Int>
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            choose(b, byMonth = false)
            click("开始整理")
            waitForPickerDismissed()
            val firstB = front(b)
            advance(scenario, b, firstB)
            resume = front(b)
            checkpoint = awaitCheckpoint(b, resume, identityByUri)
            check(checkpoint.second == 1)
            if (extra == Extra.AUTO_NEXT) {
                choose(a, byMonth = false)
                click("开始整理")
                waitForPickerDismissed()
                repeat(a.photos.size - 1) { advance(scenario, a, front(a)) }
                swipeForward(scenario, a)
                await("A finished, with the next-group button enabled") {
                    prefs.isAlbumCleanupCompleted(a.id) && engine.getCheckpoint(a.id) == null &&
                        visible("再来一组") != null
                }
                check(engine.getCheckpoint(b.id) == checkpoint)
                click("再来一组")
                check(front(b) == resume)
                check(awaitCheckpoint(b, resume, identityByUri) == checkpoint)
                check(prefs.isAlbumCleanupCompleted(a.id) && engine.getCheckpoint(a.id) == null)
                println("CleanupSwitch autoNext ${a.id} -> ${b.id} at $resume index=${checkpoint.second}")
            }
        }
        if (extra != Extra.HELD) return

        val changedName = "renamed-${resume.lastPathSegment}.jpg"
        check(ctx.contentResolver.update(resume, ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, changedName)
        }, null, null) == 1)
        await("owned B photo renamed in MediaStore") {
            runBlocking { LocalImageRepository(ctx).loadAllData() }.allImages.any {
                it.uri == resume && it.displayName == changedName && it.bucketDisplayName == b.label
            }
        }
        val unchangedMarkers = prefs.getAlbumPermanentlyProcessedGroups(b.id)
        val analyzedAt = prefs.getAlbumAnalyzedAt(b.id)
        val held = "部分照片已变更或暂时无法访问，原进度已保留。"
        fun checkHeldProgress() {
            check(engine.getCheckpoint(b.id) == checkpoint)
            check(prefs.getAlbumPermanentlyProcessedGroups(b.id) == unchangedMarkers)
            check(prefs.getAlbumAnalyzedAt(b.id) == analyzedAt)
        }

        ActivityScenario.launch(MainActivity::class.java).use {
            choose(b, byMonth = false)
            click("开始整理")
            await("changed-member notice and reanalysis entry") {
                visible(held) != null && visible("重新分析当前范围") != null
            }
            checkHeldProgress()
            click("重新分析当前范围")
            await("reanalysis confirmation") {
                visible("重新分析当前范围？") != null &&
                    visible("保留进度") != null && visible("重新分析") != null
            }
            checkHeldProgress()
            click("保留进度")
            await("cancel returned to held cleanup") {
                visible(held) != null && visible("重新分析当前范围？") == null
            }
            checkHeldProgress()
            click("重新分析当前范围")
            await("reanalysis confirmation reopened") { visible("重新分析当前范围？") != null }
            checkHeldProgress()
            click("重新分析")
            val fresh = front(b)
            val replacement = awaitCheckpoint(b, fresh, identityByUri)
            check(replacement.second == 0 && prefs.getAlbumAnalyzedAt(b.id) > analyzedAt) {
                "Reanalysis of ${b.id}: old=$checkpoint, new=$replacement, front=$fresh, " +
                    "analyzedAt=$analyzedAt -> ${prefs.getAlbumAnalyzedAt(b.id)}. ${visibleUi()}"
            }
            // AnimatedContent briefly exposes the outgoing holding page with the new deck.
            await("held notice disappears after the fresh B card", diagnostics = ::visibleUi) {
                visible(held) == null
            }
        }
        println("CleanupSwitch held ${b.id} preserved $resume index=${checkpoint.second} until reanalysis confirmed")
    }

    private fun visible(label: String): AccessibilityNodeInfo? = nodes().firstOrNull {
        it.isVisibleToUser && it.packageName?.toString() == ctx.packageName &&
            (it.text?.toString() == label || it.contentDescription?.toString() == label)
    }

    private fun click(label: String) {
        await("clickable $label", diagnostics = ::visibleUi) { visible(label) != null }
        var target = requireNotNull(visible(label))
        while (!target.isClickable && target.parent != null) target = requireNotNull(target.parent)
        check(target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) { "Click rejected for $label. ${visibleUi()}" }
    }

    private fun tapSettingsBack(page: String, isPageVisible: () -> Boolean) {
        var previous: android.graphics.Rect? = null
        await("stable back control on $page", diagnostics = ::visibleUi) {
            val current = if (isPageVisible()) visible("返回")?.let(::bounds)?.takeUnless { it.isEmpty } else null
            val stable = current != null && current == previous
            previous = current
            stable
        }
        val target = checkNotNull(previous)
        tap(target.centerX(), target.centerY())
    }

    private fun visibleUi(): String = nodes().asSequence()
        .filter { it.isVisibleToUser && it.packageName?.toString() == ctx.packageName }
        .flatMap { sequenceOf(it.text, it.contentDescription) }
        .filterNotNull().map(CharSequence::toString).distinct().take(40).joinToString(prefix = "UI=[", postfix = "]")

    private fun choose(target: Target, byMonth: Boolean) {
        click("选择图集")
        if (byMonth) click("月份")
        click(target.label)
        await("target draft options") { visible("开始整理") != null }
    }

    private fun waitForPickerDismissed() = await("cleanup picker dismissed") {
        visible("开始整理") == null && visible("选择图集进行整理") == null && visible("已续接上次整理") == null
    }

    private fun settled(target: Target, after: Uri? = null): CardLiveBadgeObservation {
        var observed: CardLiveBadgeObservation? = null
        await("stable front card for ${target.label}", timeoutMs = 45_000, diagnostics = { "last=$observed" }) {
            ins.runOnMainSync { observed = CardLiveBadgeProbe.active?.invoke() }
            observed?.let {
                val uri = Uri.parse(it.photoUri)
                it.settled && it.photoDecoded && it.imageWindow != null && uri != after &&
                    uri in target.photos && prefs.currentCleanupAlbumId == target.id
            } == true && visible("选择图集") != null
        }
        return requireNotNull(observed)
    }

    private fun front(target: Target, after: Uri? = null): Uri = Uri.parse(settled(target, after).photoUri)

    private fun clearFixtureTarget(target: Target) {
        val groupIds = prefs.getAlbumGroupIds(target.id)
        engine.clearCheckpoint(target.id)
        engine.resetAlbumState(target.id)
        // Reset leaves cached counts and group member rows. Remove only this fixture's keys.
        val editor = ctx.getSharedPreferences("tabula_album_cleanup", Context.MODE_PRIVATE).edit()
            .remove("total_images_${target.id}")
        groupIds.forEach { group ->
            editor.remove("group_size_${target.id}_$group")
            editor.remove("group_images_${target.id}_$group")
        }
        check(editor.commit())
    }

    private fun awaitCheckpoint(target: Target, front: Uri, identityByUri: Map<Uri, String>): Pair<List<String>, Int> {
        var checkpoint: Pair<List<String>, Int>? = null
        await("checkpoint for ${target.label} at $front", diagnostics = {
            val ids = checkpoint?.first.orEmpty()
            "target=${prefs.currentCleanupAlbumId}, checkpoint=$checkpoint, " +
                "members=${ids.flatMap { prefs.getGroupImageIds(target.id, it).orEmpty() }}. ${visibleUi()}"
        }) {
            checkpoint = engine.getCheckpoint(target.id)
            checkpoint?.let { (ids, index) ->
                val members = ids.flatMap { prefs.getGroupImageIds(target.id, it).orEmpty() }
                members.all { key -> target.photos.any { identityByUri[it] == key } } &&
                    members.getOrNull(index) == identityByUri.getValue(front)
            } == true
        }
        return requireNotNull(checkpoint)
    }

    private fun advance(scenario: ActivityScenario<MainActivity>, target: Target, before: Uri) {
        swipeForward(scenario, target)
        front(target, after = before)
    }

    private fun swipeForward(scenario: ActivityScenario<MainActivity>, target: Target) {
        val rect = requireNotNull(settled(target).imageWindow)
        val screen = IntArray(2)
        val window = IntArray(2)
        scenario.onActivity {
            it.window.decorView.getLocationOnScreen(screen)
            it.window.decorView.getLocationInWindow(window)
        }
        val x = rect.left + rect.width / 2 + screen[0] - window[0]
        val y = rect.top + rect.height / 2 + screen[1] - window[1]
        val reach = rect.width / 4
        swipe(x + reach, y, x - reach, y)
    }

    private fun seed(album: String, name: String, slot: Int, owned: MutableSet<Uri>, modified: Long?): Uri {
        val resolver = ctx.contentResolver
        val uri = requireNotNull(resolver.insert(
            MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
            ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.RELATIVE_PATH, "Pictures/$album/")
                put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
        ))
        owned.add(uri)
        val bitmap = Bitmap.createBitmap(240, 320, Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(0xff273b60.toInt() + 0x001d1204 * slot)
            requireNotNull(resolver.openOutputStream(uri)).use {
                check(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it))
            }
        } finally {
            bitmap.recycle()
        }
        check(resolver.update(uri, ContentValues().apply {
            put(MediaStore.MediaColumns.IS_PENDING, 0)
        }, null, null) == 1)
        if (modified != null) {
            val path = requireNotNull(resolver.query(uri, arrayOf(MediaStore.MediaColumns.DATA), null, null, null)).use {
                check(it.moveToFirst())
                it.getString(0)
            }
            val file = File(path)
            check(file.name == name && file.parentFile?.name == album)
            check(file.setLastModified(modified)) { "Cannot date fixture $name" }
            MediaScannerConnection.scanFile(ctx, arrayOf(path), arrayOf("image/jpeg"), null)
            await("MediaStore date for $name") {
                resolver.query(uri, arrayOf(MediaStore.MediaColumns.DATE_MODIFIED), null, null, null)?.use {
                    it.moveToFirst() && it.getLong(0) == modified / 1000
                } == true
            }
        }
        return uri
    }

    private fun readBytes(uri: Uri): ByteArray =
        requireNotNull(ctx.contentResolver.openInputStream(uri)).use { it.readBytes() }
}
