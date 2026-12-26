package com.tabula.v3

import android.Manifest
import android.content.ContentUris
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Base64
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.tabula.v3.data.preferences.AppPreferences
import com.tabula.v3.data.repository.LocalImageRepository
import com.tabula.v3.data.repository.RecycleBinManager
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RecyclePermissionJourneyDeviceTest {
    private val ins = InstrumentationRegistry.getInstrumentation()
    private val ctx = ins.targetContext
    private val testPackage = ins.context.packageName
    private val manager by lazy { RecycleBinManager.getInstance(ctx) }
    private val token = UUID.randomUUID().toString()
    private val directory = "Pictures/TabulaConsent-$token/"
    private val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
    private val fixtures = mutableListOf<Fixture>()
    private val seeds = mutableListOf<File>()

    private data class Fixture(val id: Long, val name: String, val seed: File, val relativePath: String)
    private val interruptState get() = File(ctx.filesDir, "freeze-recycle-interrupt.json")

    @Test
    fun realDenialAllowsRestoreAndRealApprovalDeletesOnlyTheSelectedPhoto(): Unit = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("recycleConsent35") == "true")
        check(Build.VERSION.SDK_INT == 35 && Build.HARDWARE in setOf("ranchu", "goldfish"))
        check(ctx.packageName == "com.tabula.v3.glass45.rc1" && testPackage == "${ctx.packageName}.test")
        check(shell("getprop ro.kernel.qemu").trim() == "1")
        check(ctx.checkSelfPermission(Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED)
        check(ctx.packageManager.getApplicationInfo(testPackage, 0).uid != ctx.applicationInfo.uid)
        check(galleryIds().isEmpty() && shellMediaRows().isEmpty()) { "Dedicated emulator media must be empty" }
        check(manager.loadRecycleBin().isEmpty() && manager.pendingDeletionUris().isEmpty())

        val prefs = AppPreferences(ctx)
        val onboarding = prefs.hasCompletedOnboarding
        val disclaimer = prefs.hasAcknowledgedDisclaimer
        try {
            prefs.hasCompletedOnboarding = true
            prefs.hasAcknowledgedDisclaimer = true
            val retained = createPhoto("retained", 0xff28527a.toInt())
            val deleted = createPhoto("selected", 0xff7a5228.toInt())
            check(galleryIds() == setOf(retained.id, deleted.id) && shellMediaRows().size == 2)
            val images = LocalImageRepository(ctx).getAllImages().associateBy { it.uri }
            val keepRecord = images.getValue(uri(retained))
            val deleteRecord = images.getValue(uri(deleted))
            val records = listOf(keepRecord, deleteRecord)
            manager.addAllToRecycleBin(records)
            check(binUris() == records.map { it.uri }.toSet())
            assertIntact(retained)
            assertIntact(deleted)

            ActivityScenario.launch(MainActivity::class.java).use {
                clickApp("回收站")
                clickApp(retained.name)
                askDelete(retained, setOf(retained.id, deleted.id), approve = false)
                await("rejected request releases its journal") {
                    manager.pendingDeletionUris().isEmpty() && activeApp() &&
                        binUris() == setOf(keepRecord.uri, deleteRecord.uri)
                }
                assertIntact(retained)
                assertIntact(deleted)
                if (!appHas("恢复")) clickApp(retained.name)
                clickApp("恢复")
                await("only the denied photo is restored") { binUris() == setOf(deleteRecord.uri) && activeApp() }
                assertIntact(retained)
                assertIntact(deleted)
                if (appHas("彻底删除") && appHas("关闭")) clickApp("关闭")

                clickApp(deleted.name)
                askDelete(deleted, setOf(retained.id, deleted.id), approve = true)
                await("approved photo and its receipt are consumed") {
                    manager.pendingDeletionUris().isEmpty() && binUris().isEmpty() &&
                        galleryIds() == setOf(retained.id) && activeApp()
                }
                check(fixtureRows(deleted).isEmpty())
                check(shellMediaRows().size == 1)
                assertIntact(retained)
                Log.i(TAG, "DENIED_RESTORED ${keepRecord.uri} APPROVED_REMOVED ${deleteRecord.uri} journal=empty")
            }
        } finally {
            try {
                val pending = manager.pendingDeletionUris().toSet()
                check(pending.all { entry -> fixtures.any { uri(it) == entry } }) { "Unexpected journal entry" }
                if (pending.isNotEmpty()) manager.finishDeletion(emptySet(), covered = pending)
                val ownedUris = fixtures.map(::uri).toSet()
                val leftovers = manager.loadRecycleBin().filter { it.uri in ownedUris }
                if (leftovers.isNotEmpty()) manager.removeBatchRecords(restorable = leftovers, missing = emptyList())
            } finally {
                prefs.hasCompletedOnboarding = onboarding
                prefs.hasAcknowledgedDisclaimer = disclaimer
                fixtures.forEach { photo ->
                    val owned = fixtureRows(photo)
                    if (owned.isNotEmpty()) {
                        check(owned == listOf(expectedRow(photo))) { "Fixture identity changed; withholding cleanup" }
                        content("content delete --uri ${uri(photo)}")
                        check(fixtureRows(photo).isEmpty())
                    }
                }
                seeds.forEach { check(it.delete() || !it.exists()) }
            }
        }
    }

    /** The host must force-stop the package after READY. This phase never clicks system consent. */
    @Test
    fun interruptWhileConsentPending(): Unit = runBlocking {
        requireFreezeInterruptEmulator()
        check(!interruptState.exists())
        check(galleryIds().isEmpty() && shellMediaRows().isEmpty()) { "Dedicated emulator media must be empty" }
        check(manager.loadRecycleBin().isEmpty() && manager.pendingDeletionUris().isEmpty())

        val prefs = AppPreferences(ctx)
        val onboarding = prefs.hasCompletedOnboarding
        val disclaimer = prefs.hasAcknowledgedDisclaimer
        var ready = false
        try {
            prefs.hasCompletedOnboarding = true
            prefs.hasAcknowledgedDisclaimer = true
            val selected = createPhoto("interrupt-selected", 0xff543c9a.toInt())
            val other = createPhoto("interrupt-other", 0xff189c73.toInt())
            val knownIds = setOf(selected.id, other.id)
            val images = LocalImageRepository(ctx).getAllImages().associateBy { it.uri }
            manager.addAllToRecycleBin(listOf(images.getValue(uri(selected)), images.getValue(uri(other))))
            val records = manager.loadRecycleBin().associateBy { it.uri }
            check(records.keys == setOf(uri(selected), uri(other)))
            val saved = JSONObject()
                .put("pid", Process.myPid()).put("token", token)
                .put("onboarding", onboarding).put("disclaimer", disclaimer)
                .put("fixtures", JSONArray(fixtures.map { photo ->
                    JSONObject().put("id", photo.id).put("name", photo.name)
                        .put("sha256", sha256(photo.seed.readBytes()))
                        .put("deletedAt", records.getValue(uri(photo)).deletedAt.also { check(it > 0) })
                }))
            ActivityScenario.launch(MainActivity::class.java).use {
                clickApp("回收站")
                clickApp(selected.name)
                askDelete(selected, knownIds, approve = null)
                interruptState.writeText(saved.toString())
                ready = true
                Log.i(TAG, "FREEZE_INTERRUPT_READY pid=${Process.myPid()} selected=${uri(selected)} journal=1")
                SystemClock.sleep(60_000)
                error("Host did not force-stop during unapproved MediaProvider consent")
            }
        } finally {
            // Once READY, preserve the witness, journal and fixtures for the fresh-process check.
            if (!ready) cleanInterruptedFixtures(onboarding, disclaimer)
        }
    }

    @Test
    fun verifyInterruptedConsentRecovery(): Unit = runBlocking {
        requireFreezeInterruptEmulator()
        val saved = JSONObject(interruptState.readText())
        val previousPid = saved.getInt("pid")
        check(previousPid != Process.myPid()) { "A new app process is required" }
        val savedToken = saved.getString("token")
        check(UUID.fromString(savedToken).toString() == savedToken)
        val fixtureDir = "Pictures/TabulaConsent-$savedToken/"
        val rows = saved.getJSONArray("fixtures")
        check(rows.length() == 2)
        fun photoAt(index: Int, label: String): Fixture {
            val row = rows.getJSONObject(index)
            val name = "$savedToken-$label.jpg"
            check(row.getString("name") == name)
            val seed = File(checkNotNull(ctx.getExternalFilesDir(null)), name)
            check(sha256(seed.readBytes()) == row.getString("sha256"))
            return Fixture(row.getLong("id"), name, seed, fixtureDir)
        }
        val selected = photoAt(0, "interrupt-selected")
        val other = photoAt(1, "interrupt-other")
        check(selected.id != other.id)
        fixtures += listOf(selected, other)
        seeds += listOf(selected.seed, other.seed)
        val knownIds = fixtures.map { it.id }.toSet()
        val expectedRecords = fixtures.mapIndexed { index, photo ->
            uri(photo) to rows.getJSONObject(index).getLong("deletedAt")
        }.toMap()
        suspend fun verifyRecords() {
            val records = manager.loadRecycleBin()
            check(records.size == expectedRecords.size && records.associate { it.uri to it.deletedAt } == expectedRecords)
        }
        try {
            check(manager.pendingDeletionUris() == listOf(uri(selected))) { "Receipt missing before startup" }
            verifyRecords()
            check(galleryIds() == knownIds && shellMediaRows().size == knownIds.size)
            fixtures.forEach(::assertIntact)
            ActivityScenario.launch(MainActivity::class.java).use {
                await("startup reconciles the unapproved journal without requesting consent") {
                    check(ins.uiAutomation.rootInActiveWindow?.packageName?.toString() !in MEDIA_PROVIDERS)
                    manager.pendingDeletionUris().isEmpty() && activeApp()
                }
                verifyRecords()
                clickApp("回收站")
                clickApp(selected.name)
                check(manager.pendingDeletionUris().isEmpty())
                clickApp("恢复")
                await("interrupted selection remains restorable") {
                    check(ins.uiAutomation.rootInActiveWindow?.packageName?.toString() !in MEDIA_PROVIDERS)
                    binUris() == setOf(uri(other)) && activeApp()
                }
                check(manager.loadRecycleBin().single().deletedAt == expectedRecords.getValue(uri(other)))
                check(manager.pendingDeletionUris().isEmpty())
                check(galleryIds() == knownIds && shellMediaRows().size == knownIds.size)
                fixtures.forEach(::assertIntact)
                Log.i(TAG, "FREEZE_INTERRUPT_VERIFIED oldPid=$previousPid pid=${Process.myPid()} " +
                    "originals=2 sha256=match journal=empty restored=${uri(selected)} retained=${uri(other)}")
            }
        } finally {
            cleanInterruptedFixtures(saved.getBoolean("onboarding"), saved.getBoolean("disclaimer"))
        }
    }

    private fun requireFreezeInterruptEmulator() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("freezeInterrupt") == "true")
        check(BuildConfig.DEBUG && Build.VERSION.SDK_INT == 35 && Build.HARDWARE in setOf("ranchu", "goldfish"))
        check(ctx.packageName == "com.tabula.v3.freeze45" && testPackage == "${ctx.packageName}.test")
        check(shell("getprop ro.kernel.qemu").trim() == "1")
        check(ctx.checkSelfPermission(Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED)
        check(ctx.packageManager.getApplicationInfo(testPackage, 0).uid != ctx.applicationInfo.uid)
    }

    private suspend fun cleanInterruptedFixtures(onboarding: Boolean, disclaimer: Boolean) {
        val ownedUris = fixtures.map(::uri).toSet()
        val pending = manager.pendingDeletionUris().toSet()
        check(pending.all { it in ownedUris }) { "Unexpected journal entry; withholding cleanup" }
        fixtures.forEach { photo ->
            val rows = fixtureRows(photo)
            check(rows.isEmpty() || rows == listOf(expectedRow(photo))) { "Fixture identity changed; withholding cleanup" }
        }
        if (pending.isNotEmpty()) manager.finishDeletion(emptySet(), covered = pending)
        val records = manager.loadRecycleBin().filter { it.uri in ownedUris }
        if (records.isNotEmpty()) manager.removeBatchRecords(restorable = records, missing = emptyList())
        fixtures.forEach { photo ->
            if (fixtureRows(photo).isNotEmpty()) {
                content("content delete --uri ${uri(photo)}")
                check(fixtureRows(photo).isEmpty())
            }
        }
        seeds.forEach { check(it.delete() || !it.exists()) }
        AppPreferences(ctx).apply {
            hasCompletedOnboarding = onboarding
            hasAcknowledgedDisclaimer = disclaimer
        }
        check(interruptState.delete() || !interruptState.exists())
        Log.i(TAG, "FREEZE_INTERRUPT_CLEANED ownedRows=${fixtures.size}")
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private suspend fun askDelete(photo: Fixture, knownIds: Set<Long>, approve: Boolean?) {
        clickApp("彻底删除")
        await("app single-photo delete confirmation") { appHas("要允许 Tabula 删除这张照片吗？") }
        val appWindow = checkNotNull(ins.uiAutomation.rootInActiveWindow).windowId
        clickApp("删除")
        var previousWindow: Int? = null
        await("verified MediaProvider single-photo consent and exact receipt") {
            val root = ins.uiAutomation.rootInActiveWindow ?: return@await false
            val owner = root.packageName?.toString() ?: return@await false
            if (owner !in MEDIA_PROVIDERS || root.windowId == appWindow) return@await false
            val nodes = visibleNodes(root, owner)
            val message = nodes.filterNot { it.isClickable }.mapNotNull { it.text?.toString() }.joinToString(" ")
            val appLabel = ctx.applicationInfo.loadLabel(ctx.packageManager).toString()
            val buttons = if (approve == true) ALLOW else DENY
            val button = nodes.singleOrNull {
                it.isClickable && it.isEnabled && buttons.any { label -> label.equals(it.text?.toString(), true) }
            }
            if (button == null || appLabel.isBlank() || !message.contains(appLabel) ||
                !(message.contains("delete", ignoreCase = true) || message.contains("删除")) ||
                !ONE_PHOTO.containsMatchIn(message)
            ) return@await false
            if (previousWindow != root.windowId) {
                previousWindow = root.windowId
                return@await false
            }
            check(manager.pendingDeletionUris().toSet() == setOf(uri(photo))) { "Unexpected deletion receipt" }
            check(galleryIds() == knownIds && shellMediaRows().size == knownIds.size)
            fixtures.forEach(::assertIntact)
            val current = checkNotNull(ins.uiAutomation.rootInActiveWindow)
            check(current.windowId == root.windowId && current.packageName?.toString() == owner)
            if (approve == null) {
                Log.i(TAG, "consent owner=$owner single=true selected=${uri(photo)} clicked=false")
                return@await true
            }
            val clicked = button.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            Log.i(TAG, "consent owner=$owner single=true selected=${uri(photo)} approve=$approve clicked=$clicked")
            clicked
        }
    }

    private fun createPhoto(label: String, color: Int): Fixture {
        val name = "$token-$label.jpg"
        val seed = File(checkNotNull(ctx.getExternalFilesDir(null)), name)
        check(seed.createNewFile())
        seeds += seed
        val bitmap = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(color)
            seed.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.JPEG, 95, it)) }
        } finally {
            bitmap.recycle()
        }
        content(
            "content insert --uri $collection --bind _display_name:s:$name --bind mime_type:s:image/jpeg" +
                " --bind relative_path:s:$directory --bind owner_package_name:s:$testPackage"
        )
        val row = content(
            "content query --uri $collection --projection _id:_display_name:relative_path:owner_package_name" +
                " --where \"_display_name='$name' AND relative_path='$directory'\""
        )
        val id = Regex("""\b_id=(\d+)""").find(row)?.groupValues?.get(1)?.toLong()
            ?: error("New fixture row missing: $row")
        val photo = Fixture(id, name, seed, directory)
        check(fixtureRows(photo) == listOf(expectedRow(photo))) { "Fixture does not belong to the test APK" }
        fixtures += photo
        val mediaPath = "/storage/emulated/0/$directory$name"
        content("cat '${seed.absolutePath}' > '$mediaPath'")
        assertIntact(photo)
        return photo
    }

    private fun assertIntact(photo: Fixture) {
        check(fixtureRows(photo) == listOf(expectedRow(photo)))
        val actual = checkNotNull(ctx.contentResolver.openInputStream(uri(photo))).use { it.readBytes() }
        check(actual.contentEquals(photo.seed.readBytes())) { "Media bytes changed for ${uri(photo)}" }
    }

    private fun uri(photo: Fixture) = ContentUris.withAppendedId(collection, photo.id)

    private fun expectedRow(photo: Fixture) =
        "Row: 0 _id=${photo.id}, _display_name=${photo.name}, relative_path=${photo.relativePath}, owner_package_name=$testPackage"

    private fun fixtureRows(photo: Fixture) = rows(
        "content query --uri ${uri(photo)} --projection _id:_display_name:relative_path:owner_package_name"
    )

    private fun shellMediaRows() = rows(
        "content query --uri content://media/external/file --projection _id --where \"media_type IN (1,2,3,4)\""
    )

    private fun rows(command: String): List<String> {
        val output = content(command)
        if (output == "No result found.") return emptyList()
        return output.lineSequence().filter { it.isNotBlank() }.toList().also {
            check(it.isNotEmpty() && it.all { row -> row.startsWith("Row: ") }) { output }
        }
    }

    private fun galleryIds(): Set<Long> {
        val args = Bundle().apply {
            putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
            putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE)
        }
        val externalImages = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
        return checkNotNull(ctx.contentResolver.query(externalImages, arrayOf("_id", "volume_name"), args, null))
            .use { cursor ->
                buildSet {
                    while (cursor.moveToNext()) {
                        check(cursor.getString(1) == MediaStore.VOLUME_EXTERNAL_PRIMARY)
                        check(add(cursor.getLong(0)))
                    }
                }
            }
    }

    private suspend fun binUris() = manager.loadRecycleBin().map { it.uri }.toSet()

    private fun activeApp() = ins.uiAutomation.rootInActiveWindow?.packageName?.toString() == ctx.packageName

    private fun appHas(label: String) = appNodes(label).isNotEmpty()

    private fun appNodes(label: String): List<AccessibilityNodeInfo> {
        val root = ins.uiAutomation.rootInActiveWindow ?: return emptyList()
        if (root.packageName?.toString() != ctx.packageName) return emptyList()
        return visibleNodes(root, ctx.packageName).filter {
            it.text?.toString() == label || it.contentDescription?.toString() == label
        }
    }

    private suspend fun clickApp(label: String) = await("app control $label") {
        val buttons = appNodes(label).mapNotNull { node ->
            generateSequence(node) { it.parent }.firstOrNull {
                it.packageName?.toString() == ctx.packageName && it.isVisibleToUser && it.isClickable && it.isEnabled
            }
        }.distinct()
        buttons.singleOrNull()?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
    }

    private fun visibleNodes(root: AccessibilityNodeInfo, owner: String): List<AccessibilityNodeInfo> = buildList {
        fun visit(node: AccessibilityNodeInfo?) {
            if (node == null || node.packageName?.toString() != owner) return
            if (node.isVisibleToUser) add(node)
            for (index in 0 until node.childCount) visit(node.getChild(index))
        }
        visit(root)
    }

    private suspend fun await(label: String, predicate: suspend () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 20_000
        while (SystemClock.uptimeMillis() < deadline) {
            if (predicate()) return
            SystemClock.sleep(100)
        }
        error("Timed out waiting for $label. Active package=${ins.uiAutomation.rootInActiveWindow?.packageName}")
    }

    private fun shell(command: String): String = ins.uiAutomation.executeShellCommand(command).use {
        FileInputStream(it.fileDescriptor).use { input -> input.readBytes().toString(Charsets.UTF_8) }
    }

    private fun content(command: String): String {
        val script = "$command 2>&1; code=\$?; printf '\\n__TABULA_EXIT=%s\\n' \$code"
        val encoded = Base64.encodeToString(script.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        val output = shell("/system/bin/sh -c printf\${IFS}%s\${IFS}$encoded|base64\${IFS}-d|/system/bin/sh")
        val match = Regex("""(?s)^(.*)\n__TABULA_EXIT=(\d+)\s*$""").matchEntire(output)
            ?: error("Missing shell exit status: $output")
        val result = match.groupValues[1].trim()
        check(match.groupValues[2] == "0" && !Regex("(?i)exception|\\berror\\b|permission denial").containsMatchIn(result)) {
            "Shell media operation failed: $output"
        }
        return result
    }

    private companion object {
        const val TAG = "TabulaRecycleConsent"
        val MEDIA_PROVIDERS = setOf(
            "com.android.providers.media", "com.android.providers.media.module", "com.google.android.providers.media.module"
        )
        val ALLOW = setOf("Allow", "Delete", "允许", "删除")
        val DENY = setOf("Cancel", "Deny", "Don't allow", "取消", "不允许")
        val ONE_PHOTO = Regex(
            """\bthis (?:photo|image|item|file)\b|(?<!\d)1\s*(?:photos?\b|images?\b|items?\b|files?\b|张照片|张图片)|这张照片|这张图片|此照片""",
            RegexOption.IGNORE_CASE
        )
    }
}
