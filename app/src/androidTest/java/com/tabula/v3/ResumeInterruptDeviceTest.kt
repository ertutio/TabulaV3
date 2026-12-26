package com.tabula.v3

import android.Manifest
import android.content.ContentUris
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.MediaStore.MediaColumns as M
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.tabula.v3.data.model.ImageFile
import com.tabula.v3.data.preferences.RecommendMode
import com.tabula.v3.data.preferences.SwipeStyle
import com.tabula.v3.data.repository.AlbumManager
import com.tabula.v3.data.repository.DeckCheckpointStore
import com.tabula.v3.data.repository.LocalImageRepository
import com.tabula.v3.data.repository.RecycleBinManager
import com.tabula.v3.data.repository.mediaIdentityKey
import com.tabula.v3.ui.components.CardLiveBadgeProbe
import com.tabula.v3.ui.components.UNDO_SNACKBAR_DURATION_MS
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test
import java.io.File
import java.security.MessageDigest

/** Independent save and restore runners. A host force-stop is required after the ready status. */
class ResumeInterruptDeviceTest : ViewerGlassDeviceFixture() {
    private enum class Variant(val mode: RecommendMode) {
        SIMILAR(RecommendMode.SIMILAR), PENDING(RecommendMode.RANDOM_WALK), MOVED(RecommendMode.RANDOM_WALK)
    }

    @Test fun similarTail() = exercise(Variant.SIMILAR)
    @Test fun pendingRecycle() = exercise(Variant.PENDING)
    @Test fun movedTail() = exercise(Variant.MOVED)

    private val args get() = InstrumentationRegistry.getArguments()
    private val checkpoint get() = File(ctx.noBackupFilesDir, "deck-tail.bin")
    private val checkpointNew get() = File(ctx.noBackupFilesDir, "deck-tail.bin.new")
    private val store get() = DeckCheckpointStore.get(ctx)
    private val repository get() = LocalImageRepository(ctx)
    private val bin get() = RecycleBinManager.getInstance(ctx)
    private var launched = false

    private fun exercise(variant: Variant) {
        check(args.getString("interruptAllow") == "emulator-synthetic")
        val phase = requireNotNull(args.getString("interruptPhase"))
        val case = requireNotNull(args.getString("interruptCase"))
        require(phase in setOf("save", "restore", "cleanup") && case.matches(Regex("[a-zA-Z0-9_-]{1,40}")))
        check(Build.VERSION.SDK_INT == 35 && ctx.packageName == "com.tabula.v3.glass45.rc1")
        check(ins.context.packageName == "${ctx.packageName}.test")
        check(shell("getprop ro.kernel.qemu").trim() == "1")
        check(ctx.checkSelfPermission(Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED)
        val witness = File(ctx.noBackupFilesDir, "resume-interrupt-${variant.name.lowercase()}-$case.json")
        ins.runOnMainSync { CardLiveBadgeProbe.enabled = true }
        try {
            when (phase) {
                "save" -> save(variant, case, witness)
                "restore" -> restore(variant, case, witness)
                else -> cleanup(case, witness, JSONObject(witness.readText()))
            }
        } finally {
            ins.runOnMainSync {
                CardLiveBadgeProbe.enabled = false
                CardLiveBadgeProbe.active = null
            }
        }
    }

    private fun save(variant: Variant, case: String, witness: File) {
        check(!witness.exists() && !checkpoint.exists() && !checkpointNew.exists()) {
            "Use a fresh dedicated candidate with no existing ordinary checkpoint"
        }
        check(mediaUris().isEmpty() && prefs.currentCleanupAlbumId == null)
        checkNoDecision()
        val savedPrefs = settings()
        val owned = mutableListOf<Uri>()
        try {
            prefs.hasCompletedOnboarding = true
            prefs.hasAcknowledgedDisclaimer = true
            prefs.recommendMode = variant.mode
            prefs.swipeStyle = SwipeStyle.DRAW
            prefs.batchSize = 8
            prefs.smartSortEnabled = false
            prefs.preferHomeIntentRanking = false
            prefs.continueIntentOnHome = false
            prefs.fluidCloudEnabled = false
            prefs.liquidGlassLabEnabled = false
            repeat(8) { seed(case, it, owned) }
            val rows = verifiedRows(owned.toSet())
            val oldGroups = prefs.getSimilarGroupCooldownIds()
            val state = JSONObject().apply {
                put("pid", Process.myPid())
                put("variant", variant.name)
                put("settings", savedPrefs)
                put("rows", JSONObject().apply {
                    owned.forEach { put(it.toString(), hash(readBytes(it))) }
                })
            }
            persist(witness, state)
            launch()
            val initial = awaitTail(variant.mode, rows) { it.size >= 4 }
            val first = front(initial.first())
            val newGroups = prefs.getSimilarGroupCooldownIds() - oldGroups
            val algorithm = when {
                variant != Variant.SIMILAR -> "random-walk"
                newGroups.isNotEmpty() -> "similar-group"
                else -> "similar-mode-random-fallback"
            }
            horizontal(first)
            val tail = initial.drop(1)
            val next = front(tail.first())
            awaitTail(variant.mode, rows) { it == tail }
            state.apply {
                put("algorithm", algorithm)
                put("cooldownGroups", JSONArray(newGroups.toList()))
                put("tail", JSONArray(tail.map(Uri::toString)))
            }
            if (variant == Variant.PENDING) {
                // Write the witness before starting the three-second undo clock.
                persist(witness, state)
                swipe(next.centerX(), next.centerY(), next.centerX(),
                    (next.centerY() - next.height() * 2 / 3).coerceAtLeast(80))
                await("pending deletion before host interruption", timeoutMs = 2_200) {
                    label("撤销单张") && label("单张：将移入回收站")
                }
                check(awaitTail(variant.mode, rows, timeoutMs = 700) { it == tail }.first() == tail.first())
                status("TAIL_PENDING_READY pid=${Process.myPid()} case=$case pending=${tail.first()} tail=$tail")
                // The host must force-stop while the live snackbar is still pending.
                SystemClock.sleep(7_000)
            } else {
                shell("input keyevent KEYCODE_HOME")
                await("HOME stopped the live activity") {
                    var stopped = false
                    ins.runOnMainSync {
                        stopped = ActivityLifecycleMonitorRegistry.getInstance().getLifecycleStageOf(activity) == Stage.STOPPED &&
                            !activity.isFinishing && !activity.isDestroyed
                    }
                    stopped
                }
                check(awaitTail(variant.mode, rows) { it == tail } == tail)
                state.put("checkpoint", hash(checkpoint.readBytes()))
                persist(witness, state)
                status("TAIL_HOME_READY pid=${Process.myPid()} case=$case algorithm=$algorithm tail=$tail")
                SystemClock.sleep(60_000)
            }
            error("Host did not stop the dedicated candidate in time")
        } finally {
            // A successful phase is terminated by the host. This path handles only failures.
            closeActivity()
            if (witness.exists()) cleanup(case, witness, JSONObject(witness.readText()))
            else {
                owned.forEach { ctx.contentResolver.delete(it, null, null) }
                restoreSettings(savedPrefs)
            }
        }
    }

    private fun restore(variant: Variant, case: String, witness: File) {
        val state = JSONObject(witness.readText())
        check(state.getString("variant") == variant.name && state.getInt("pid") != Process.myPid())
        check(prefs.recommendMode == variant.mode && prefs.swipeStyle == SwipeStyle.DRAW)
        val owned = manifest(state)
        val saved = state.getJSONArray("tail").let { array -> List(array.length()) { Uri.parse(array.getString(it)) } }
        check(saved.size >= 3 && saved.distinct().size == saved.size && owned.keys.containsAll(saved))
        try {
            checkNoDecision()
            val rows = verifiedRows(owned.keys)
            owned.forEach { (uri, digest) -> check(hash(readBytes(uri)) == digest) }
            check(checkpoint.exists())
            if (variant != Variant.PENDING) check(hash(checkpoint.readBytes()) == state.getString("checkpoint"))
            val expected = if (variant == Variant.MOVED) {
                val moved = saved.first()
                val target = "Pictures/ResumeMoved-$case/"
                check(ctx.contentResolver.update(moved, ContentValues().apply {
                    put(M.RELATIVE_PATH, target)
                }, null, null) == 1)
                await("moved URI has updated MediaStore path") {
                    runBlocking { repository.loadAllData() }.allImages.any { it.uri == moved && it.relativePath == target }
                }
                saved.drop(1)
            } else saved
            launch()
            val current = front(expected.first())
            awaitTail(variant.mode, verifiedRows(owned.keys)) { it == expected }
            if (variant == Variant.PENDING) {
                SystemClock.sleep(UNDO_SNACKBAR_DURATION_MS + 350)
                checkNoDecision()
                check(!label("撤销单张") && !label("单张：将移入回收站"))
                front(expected.first())
            }
            horizontal(current)
            front(expected[1])
            awaitTail(variant.mode, verifiedRows(owned.keys)) { it == expected.drop(1) }
            checkNoDecision()
            owned.forEach { (uri, digest) -> check(hash(readBytes(uri)) == digest) }
            status("TAIL_INTERRUPT_RESTORED pid=${Process.myPid()} case=$case variant=$variant " +
                "algorithm=${state.getString("algorithm")} expected=$expected next=${expected[1]}")
        } finally {
            closeActivity()
            cleanup(case, witness, state)
        }
    }

    private fun cleanup(case: String, witness: File, state: JSONObject) {
        val owned = manifest(state).keys
        val resolver = ctx.contentResolver
        val rows = runBlocking { repository.loadAllData().allImages }
        val allowed = setOf("Pictures/Resume-$case/", "Pictures/ResumeMoved-$case/")
        val candidates = rows.filter { it.uri in owned }
        check(candidates.all { it.relativePath in allowed && it.displayName.startsWith("resume-$case-") })
        check(mediaUris().all { it in owned }) { "Foreign MediaStore row found at cleanup" }
        runBlocking {
            val binned = bin.readRecycleBinForReview().filter { it.uri in owned }
            if (binned.isNotEmpty()) bin.removeAllFromRecycleBin(binned)
        }
        prefs.removeImagesFromCooldownByIdentity(candidates.map { it.mediaIdentityKey() })
        state.optJSONArray("cooldownGroups")?.let { groups ->
            val editor = ctx.getSharedPreferences("tabula_similar_groups", android.content.Context.MODE_PRIVATE).edit()
            repeat(groups.length()) {
                val id = groups.getString(it)
                editor.remove("time_$id").remove("days_$id")
            }
            check(editor.commit())
        }
        store.save(prefs.recommendMode, emptyList())
        // Queue a non-empty read behind the clear to wait for the disk operation.
        if (candidates.isNotEmpty()) runBlocking { store.restore(prefs.recommendMode, candidates) }
        await("test checkpoint cleared") { !checkpoint.exists() && !checkpointNew.exists() }
        owned.forEach { resolver.delete(it, null, null) }
        restoreSettings(state.getJSONObject("settings"))
        check(witness.delete())
    }

    private fun closeActivity() {
        if (launched) {
            ins.runOnMainSync { activity.finish() }
            ins.waitForIdleSync()
            launched = false
        }
    }

    private fun launch() {
        activity = ins.startActivitySync(Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        launched = true
    }

    private fun verifiedRows(expected: Set<Uri>): List<ImageFile> {
        check(mediaUris() == expected)
        return runBlocking { repository.loadAllData().imagesExcludingTabula }.also { rows ->
            check(rows.map { it.uri }.toSet() == expected)
        }
    }

    private fun awaitTail(
        mode: RecommendMode,
        rows: List<ImageFile>,
        timeoutMs: Long = 35_000,
        condition: (List<Uri>) -> Boolean
    ): List<Uri> {
        var actual = emptyList<Uri>()
        await("checkpoint order", timeoutMs, diagnostics = { "tail=$actual" }) {
            actual = runBlocking { store.restore(mode, rows) }.map { it.uri }
            condition(actual)
        }
        return actual
    }

    private fun front(uri: Uri): Rect {
        var rect: Rect? = null
        var observed: String? = null
        await("decoded front $uri", 45_000, diagnostics = { "observed=$observed" }) {
            ins.runOnMainSync {
                val probe = CardLiveBadgeProbe.active?.invoke() ?: return@runOnMainSync
                observed = probe.photoUri
                val area = probe.imageWindow ?: return@runOnMainSync
                if (probe.photoUri != uri.toString() || !probe.settled || !probe.photoDecoded) return@runOnMainSync
                val screen = IntArray(2)
                val window = IntArray(2)
                activity.window.decorView.getLocationOnScreen(screen)
                activity.window.decorView.getLocationInWindow(window)
                rect = Rect(area.left, area.top, area.right, area.bottom).apply {
                    offset(screen[0] - window[0], screen[1] - window[1])
                }
            }
            rect?.isEmpty == false
        }
        return checkNotNull(rect)
    }

    private fun horizontal(rect: Rect) {
        val reach = rect.width() / 4
        swipe(rect.centerX() - reach, rect.centerY(), rect.centerX() + reach, rect.centerY())
    }

    private fun checkNoDecision() = runBlocking {
        check(bin.readRecycleBinForReview().isEmpty() && bin.pendingDeletionUris().isEmpty())
        check(AlbumManager.getInstance(ctx).getLastPendingArchive() == null)
    }

    private fun label(text: String): Boolean = nodes().any {
        it.isVisibleToUser && (it.text?.toString() == text || it.contentDescription?.toString() == text)
    }

    private fun settings() = JSONObject().apply {
        put("onboarding", prefs.hasCompletedOnboarding)
        put("disclaimer", prefs.hasAcknowledgedDisclaimer)
        put("recommend", prefs.recommendMode.name)
        put("swipe", prefs.swipeStyle.name)
        put("size", prefs.batchSize)
        put("smart", prefs.smartSortEnabled)
        put("ranking", prefs.preferHomeIntentRanking)
        put("continue", prefs.continueIntentOnHome)
        put("cloud", prefs.fluidCloudEnabled)
        put("glass", prefs.liquidGlassLabEnabled)
    }

    private fun restoreSettings(old: JSONObject) {
        prefs.hasCompletedOnboarding = old.getBoolean("onboarding")
        prefs.hasAcknowledgedDisclaimer = old.getBoolean("disclaimer")
        prefs.recommendMode = RecommendMode.valueOf(old.getString("recommend"))
        prefs.swipeStyle = SwipeStyle.valueOf(old.getString("swipe"))
        prefs.batchSize = old.getInt("size")
        prefs.smartSortEnabled = old.getBoolean("smart")
        prefs.preferHomeIntentRanking = old.getBoolean("ranking")
        prefs.continueIntentOnHome = old.getBoolean("continue")
        prefs.fluidCloudEnabled = old.getBoolean("cloud")
        prefs.liquidGlassLabEnabled = old.getBoolean("glass")
    }

    private fun manifest(state: JSONObject): Map<Uri, String> = state.getJSONObject("rows").let { rows ->
        rows.keys().asSequence().associate { Uri.parse(it) to rows.getString(it) }.also {
            check(it.size == 8 && it.keys.all { uri ->
                uri.scheme == "content" && uri.authority == "media" &&
                    uri.pathSegments.take(3) == listOf("external_primary", "images", "media") &&
                    uri.lastPathSegment?.toLongOrNull()?.let { id -> id > 0 } == true
            })
        }
    }

    private fun mediaUris(): Set<Uri> {
        val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
        val query = Bundle().apply {
            putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
            putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE)
        }
        return checkNotNull(ctx.contentResolver.query(collection, arrayOf(M.VOLUME_NAME, M._ID), query, null)).use {
            buildSet {
                while (it.moveToNext()) add(ContentUris.withAppendedId(MediaStore.Images.Media.getContentUri(it.getString(0)), it.getLong(1)))
            }
        }
    }

    private fun seed(case: String, slot: Int, owned: MutableList<Uri>) {
        val resolver = ctx.contentResolver
        val uri = checkNotNull(resolver.insert(
            MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
            ContentValues().apply {
                put(M.DISPLAY_NAME, "resume-$case-$slot.jpg")
                put(M.RELATIVE_PATH, "Pictures/Resume-$case/")
                put(M.MIME_TYPE, "image/jpeg")
                put(M.IS_PENDING, 1)
            }
        ))
        owned.add(uri)
        val bitmap = Bitmap.createBitmap(240, 320, Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(0xff266889.toInt())
            val paint = Paint().apply { color = 0xffeeae69.toInt() }
            Canvas(bitmap).drawRect(34f + slot, 54f, 164f + slot, 248f, paint)
            checkNotNull(resolver.openOutputStream(uri)).use {
                check(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it))
            }
        } finally {
            bitmap.recycle()
        }
        check(resolver.update(uri, ContentValues().apply { put(M.IS_PENDING, 0) }, null, null) == 1)
    }

    private fun persist(witness: File, state: JSONObject) = witness.outputStream().use {
        it.write(state.toString().toByteArray())
        it.fd.sync()
    }

    private fun shell(command: String) = ParcelFileDescriptor.AutoCloseInputStream(
        ins.uiAutomation.executeShellCommand(command)
    ).bufferedReader().use { it.readText() }

    private fun readBytes(uri: Uri) = checkNotNull(ctx.contentResolver.openInputStream(uri)).use { it.readBytes() }
    private fun hash(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    private fun status(message: String) = ins.sendStatus(2, Bundle().apply { putString("stream", "$message\n") })
}
