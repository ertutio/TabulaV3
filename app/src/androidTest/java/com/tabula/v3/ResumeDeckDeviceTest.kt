package com.tabula.v3

import android.Manifest
import android.content.ContentUris
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Rect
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
import com.tabula.v3.data.preferences.PickCooldownIndex
import com.tabula.v3.data.preferences.RecommendMode
import com.tabula.v3.data.preferences.SwipeStyle
import com.tabula.v3.data.preferences.TagSelectionMode
import com.tabula.v3.data.preferences.TopBarDisplayMode
import com.tabula.v3.data.preferences.WalkSamplingStrategy
import com.tabula.v3.data.repository.DeckCheckpointStore
import com.tabula.v3.data.repository.LocalImageRepository
import com.tabula.v3.data.repository.RecycleBinManager
import com.tabula.v3.data.repository.mediaIdentityKey
import com.tabula.v3.ui.components.CardLiveBadgeProbe
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Two separate instrumentations with the same fresh tailCase. Force-stop the reader package
 * on TAIL_HOME_READY, then invoke restore. The interrupted save runner is not a passing test.
 * The only persistent test witness is an app-private list of synthetic slots and digests.
 * No inherited fixture insertion is used. Only horizontal card gestures are injected.
 */
class ResumeDeckDeviceTest : ViewerGlassDeviceFixture() {
    private val args = InstrumentationRegistry.getArguments()
    private val count = 5200
    private val batch = 12
    private val consumed = 3
    private val mode = RecommendMode.RANDOM_WALK
    private lateinit var slots: Map<String, Int>
    private lateinit var rows: Map<Int, ImageFile>
    private lateinit var witness: File
    private val store by lazy { DeckCheckpointStore.get(ctx) }

    @Test fun ordinaryTail() {
        assumeTrue("Requires explicit two-process run", args.containsKey("tailPhase"))
        val phase = args.getString("tailPhase")
        val case = requireNotNull(args.getString("tailCase"))
        require(case.matches(Regex("[a-zA-Z0-9_-]{1,48}")) && phase in setOf("save", "restore"))
        check(Build.VERSION.SDK_INT == 35 && ctx.packageName == "com.tabula.v3.glass45.rc1")
        check(ins.context.packageName == "${ctx.packageName}.test" && args.getString("corpusPackage") == ctx.packageName)
        check(args.getString("corpusRun") == "perf1226a" && args.getString("corpusCount") == count.toString())
        check(args.getString("corpusAllow") == "emulator-synthetic")
        check(ctx.checkSelfPermission(Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED)
        val fixture = CorpusFixture(ctx, "perf1226a")
        slots = fixture.photos(count).mapIndexed { index, uri -> uri.toString() to index }.toMap()
        val original = generations()
        val eligible = runBlocking { LocalImageRepository(ctx).loadAllData() }.imagesExcludingTabula
        rows = eligible.associateBy { slots.getValue(it.uri.toString()) }
        check(rows.size == count && eligible.size == count)
        checkBin()
        witness = File(ctx.noBackupFilesDir, "resume-witness-$case.txt")
        ins.runOnMainSync {
            check(!CardLiveBadgeProbe.enabled && CardLiveBadgeProbe.active == null)
            CardLiveBadgeProbe.enabled = true
        }
        try {
            if (phase == "save") save(original) else restore(original)
            check(generations() == original && fixture.photos(count).map { slots.getValue(it.toString()) } == (0 until count).toList())
            checkBin()
        } finally {
            ins.runOnMainSync {
                CardLiveBadgeProbe.enabled = false
                CardLiveBadgeProbe.active = null
            }
        }
    }

    private fun save(original: String) {
        check(!witness.exists()) { "Use a fresh tailCase" }
        val file = File(ctx.noBackupFilesDir, "deck-tail.bin")
        check(!file.exists() || file.delete())
        prefs.apply {
            hasCompletedOnboarding = true
            hasAcknowledgedDisclaimer = true
            recommendMode = mode
            walkSamplingStrategy = WalkSamplingStrategy.UNIFORM
            swipeStyle = SwipeStyle.DRAW
            batchSize = batch
            topBarDisplayMode = TopBarDisplayMode.INDEX
            tagSelectionMode = TagSelectionMode.LIST_POPUP
            smartSortEnabled = false
            preferHomeIntentRanking = false
            continueIntentOnHome = false
            fluidCloudEnabled = false
            liquidGlassLabEnabled = true
        }
        val cold = prefs.getPickCooldownIndex()
        launch()
        val saved = tailOfSize(batch)
        front(saved.first())
        val picked = checkNewPicks(cold, saved)
        repeat(consumed) { step -> advance(saved.drop(step)) }
        val tail = saved.drop(consumed)
        // Verify two successors independently through the actual DRAW deck, then rewind.
        advance(tail)
        advance(tail.drop(1))
        rewind(tail.drop(1))
        rewind(tail)
        check(prefs.getPickCooldownIndex() == picked)
        ParcelFileDescriptor.AutoCloseInputStream(
            ins.uiAutomation.executeShellCommand("input keyevent KEYCODE_HOME")
        ).use { it.readBytes() }
        await("HOME stopped the live activity") {
            var stopped = false
            ins.runOnMainSync {
                stopped = ActivityLifecycleMonitorRegistry.getInstance().getLifecycleStageOf(activity) == Stage.STOPPED &&
                    !activity.isFinishing && !activity.isDestroyed
            }
            stopped
        }
        check(readTail() == tail && prefs.getPickCooldownIndex() == picked)
        check(generations() == original)
        checkBin()
        val digest = fingerprint(picked)
        val fields = listOf(Process.myPid(), original, digest, saved.joinToString(","), tail.joinToString(","),
            checkpointDigest())
        witness.outputStream().use {
            it.write(fields.joinToString("\n").toByteArray())
            it.fd.sync()
        }
        status("TAIL_HOME_READY pid=${Process.myPid()} saved=$saved tail=$tail cooldown=$digest corpus=$original")
        SystemClock.sleep(90_000)
        check(witness.delete())
        error("Host did not stop the dedicated reader after HOME")
    }

    private fun restore(original: String) {
        val fields = witness.readLines()
        check(fields.size == 6 && fields[0].toInt() != Process.myPid() && fields[1] == original)
        val saved = fields[3].split(',').map(String::toInt)
        val tail = fields[4].split(',').map(String::toInt)
        check(saved.size == batch && saved.distinct().size == batch && tail == saved.drop(consumed))
        val picked = prefs.getPickCooldownIndex()
        // The production reader must be first: restore() also cleans abandoned .new files.
        check(fingerprint(picked) == fields[2] && checkpointDigest() == fields[5]) {
            "Persisted state differs before cold launch"
        }
        launch()
        front(tail.first())
        expectTail(tail)
        check(prefs.getPickCooldownIndex() == picked) { "Restore itself consumed another recommendation" }
        advance(tail)
        advance(tail.drop(1))
        rewind(tail.drop(1))
        rewind(tail)
        press("选择图集")
        await("resume notice") { find("已续接上次整理", partial = true) != null }
        press("换一批")
        await("new batch confirmation") { find("开始新一批") != null }
        check(prefs.getPickCooldownIndex() == picked && readTail() == tail)
        status("TAIL_RESTORED pid=${Process.myPid()} prior=${fields[0]} saved=$saved tail=$tail cooldown=${fields[2]}")
        press("开始新一批")
        val next = tailOfSize(batch)
        check(next.none { it in saved })
        front(next.first())
        val updated = checkNewPicks(picked, next)
        status("TAIL_REPLACED slots=$next added=${next.size} cooldown=${fingerprint(updated)}")
    }

    private fun launch() {
        check(prefs.recommendMode == mode && prefs.walkSamplingStrategy == WalkSamplingStrategy.UNIFORM &&
            prefs.swipeStyle == SwipeStyle.DRAW && prefs.batchSize == batch && !prefs.smartSortEnabled &&
            prefs.currentCleanupAlbumId == null && !prefs.preferHomeIntentRanking && !prefs.continueIntentOnHome)
        activity = ins.startActivitySync(Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    private fun checkNewPicks(before: PickCooldownIndex, order: List<Int>): PickCooldownIndex {
        val actual = prefs.getPickCooldownIndex()
        val expected = order.map { rows.getValue(it).mediaIdentityKey() }.toSet()
        check(actual.byLegacyBareId == before.byLegacyBareId &&
            before.byIdentityKey.all { (key, value) -> actual.byIdentityKey[key] == value } &&
            actual.byIdentityKey.keys - before.byIdentityKey.keys == expected) {
            "Expected ${order.size} new picks, got ${actual.byIdentityKey.size - before.byIdentityKey.size}"
        }
        return actual
    }

    private fun fingerprint(index: PickCooldownIndex) = sha(
        index.byIdentityKey.toSortedMap().toString() + "|" + index.byLegacyBareId.toSortedMap().toString()
    )

    private fun checkBin() = runBlocking {
        val bin = RecycleBinManager.getInstance(ctx)
        check(bin.readRecycleBinForReview().isEmpty() && bin.pendingDeletionUris().isEmpty())
    }

    private fun generations(): String {
        val query = Bundle().apply {
            putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
            putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE)
        }
        val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
        val columns = arrayOf(M.VOLUME_NAME, M._ID, M.GENERATION_MODIFIED, M.IS_PENDING, M.IS_TRASHED)
        val identities = arrayOfNulls<String>(count)
        requireNotNull(ctx.contentResolver.query(collection, columns, query, null)).use { cursor ->
            check(cursor.count == count && slots.size == count)
            while (cursor.moveToNext()) {
                val base = MediaStore.Images.Media.getContentUri(cursor.getString(0))
                val item = ContentUris.withAppendedId(base, cursor.getLong(1)).toString()
                val index = slots.getValue(item)
                check(identities[index] == null && cursor.getInt(3) == 0 && cursor.getInt(4) == 0)
                identities[index] = "$item|${cursor.getLong(2)}"
            }
        }
        return sha(identities.joinToString("\n"))
    }

    private fun checkpointDigest() = sha(File(ctx.noBackupFilesDir, "deck-tail.bin").readBytes())
    private fun sha(value: String) = sha(value.toByteArray())
    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { "%02x".format(it) }

    private fun readTail() = runBlocking { store.restore(mode, rows.values.toList()) }
        .map { slots.getValue(it.uri.toString()) }

    private fun tailOfSize(size: Int): List<Int> {
        var current = emptyList<Int>()
        await("saved size=$size", 45_000, diagnostics = { "tail=$current" }) {
            current = readTail()
            current.size == size
        }
        check(current.distinct().size == size)
        return current
    }

    private fun expectTail(expected: List<Int>) {
        var actual = emptyList<Int>()
        await("saved tail=$expected", diagnostics = { "actual=$actual" }) {
            actual = readTail()
            actual == expected
        }
    }

    private fun advance(before: List<Int>) = move(before.first(), before.drop(1), 1)
    private fun rewind(after: List<Int>) = move(after[1], after, -1)

    private fun move(from: Int, after: List<Int>, direction: Int) {
        val card = front(from)
        val reach = card.width() / 4 * direction
        swipe(card.centerX() - reach, card.centerY(), card.centerX() + reach, card.centerY())
        front(after.first())
        expectTail(after)
        status("TAIL_SWIPE from=$from direction=$direction front=${after.first()} remaining=$after")
    }

    private fun front(expected: Int): Rect {
        var observed = -1
        var card: Rect? = null
        await("ready slot=$expected", 45_000, diagnostics = { "observed=$observed" }) {
            ins.runOnMainSync {
                if (!activity.hasWindowFocus()) return@runOnMainSync
                val probe = CardLiveBadgeProbe.active?.invoke() ?: return@runOnMainSync
                val area = probe.imageWindow ?: return@runOnMainSync
                observed = slots.getValue(probe.photoUri)
                if (observed != expected || !probe.photoDecoded || !probe.settled) return@runOnMainSync
                val screen = IntArray(2)
                val window = IntArray(2)
                activity.window.decorView.getLocationOnScreen(screen)
                activity.window.decorView.getLocationInWindow(window)
                card = Rect(area.left, area.top, area.right, area.bottom).apply {
                    offset(screen[0] - window[0], screen[1] - window[1])
                }
            }
            card?.isEmpty == false
        }
        return requireNotNull(card)
    }

    private fun find(label: String, partial: Boolean = false): Rect? = nodes().firstOrNull { node ->
        node.isVisibleToUser && node.isEnabled && node.packageName?.toString() == ctx.packageName &&
            listOf(node.text, node.contentDescription).any {
                if (partial) it?.contains(label) == true else it?.toString() == label
            }
    }?.let(::bounds)?.takeUnless { it.isEmpty }

    private fun press(label: String) {
        var previous: Rect? = null
        await("stable $label") {
            val current = find(label)
            val ready = current != null && current == previous
            previous = current
            ready
        }
        requireNotNull(previous).let { tap(it.centerX(), it.centerY()) }
    }

    private fun status(message: String) = ins.sendStatus(2, Bundle().apply { putString("stream", "$message\n") })
}
