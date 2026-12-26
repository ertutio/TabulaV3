package com.tabula.v3

import android.Manifest
import android.content.ContentValues
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.MediaStore
import android.view.accessibility.AccessibilityNodeInfo
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import com.tabula.v3.data.preferences.AppPreferences
import org.junit.Test
import java.util.UUID

/** Real MainActivity/Gallery refresh with only the unique synthetic rows created here. */
class AlbumRefreshWindowDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val resolver = context.contentResolver
    private val cleanup = CloudFixtureCleanup(context, instrumentation)
    private val photos = mutableListOf<CloudFixtureCleanup.Fixture>()
    private val token = UUID.randomUUID().toString().replace("-", "")
    private val album = "AlbumWindow$token"
    private val directory = "Pictures/Tabula/$album/"
    private val viewerPageLabel = Regex("""\d+ / \d+""")

    @Test
    fun backgroundChangesUpdateOpenAlbumAndCloseViewerWhenCurrentPhotoVanishes() {
        checkIsolatedDevice()
        val prefs = AppPreferences(context)
        val onboarding = prefs.hasCompletedOnboarding
        val disclaimer = prefs.hasAcknowledgedDisclaimer
        val pinned = prefs.pinnedAlbumNames.toSet()
        val failedLoad = prefs.debugForceAlbumLoadFailure
        val loadDelay = prefs.debugAlbumLoadDelayMs
        var testFailure: Throwable? = null
        try {
            prefs.hasCompletedOnboarding = true
            prefs.hasAcknowledgedDisclaimer = true
            prefs.pinAlbum(album)
            prefs.debugForceAlbumLoadFailure = false
            prefs.debugAlbumLoadDelayMs = 0L

            // Recommendation excludes Pictures/Tabula. A separate owned seed keeps the
            // real Deck-to-Gallery entrance available before the detail is opened.
            insertPhoto("deck", "Pictures/AlbumWindowSeed$token/")
            val viewed = insertPhoto("viewed")
            val kept = insertPhoto("kept")
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                click("图库")
                await("gallery list has finished opening") { hasLabel(it, "新建图集") }
                openAlbum()
                await("the initially opened album contains two thumbnails") {
                    hasLabel(it, "返回") && hasLabel(it, "2 张照片") &&
                        hasLabel(it, viewed.name) && hasLabel(it, kept.name)
                }
                click(viewed.name)
                await("selected photo in the two-page viewer") { isViewerShowing(it, viewed.name, 2) }

                scenario.moveToState(Lifecycle.State.CREATED)
                check(scenario.state == Lifecycle.State.CREATED)
                val added = insertPhoto("added")
                scenario.moveToState(Lifecycle.State.RESUMED)
                await("viewer retains its photo and grows to three pages") { isViewerShowing(it, viewed.name, 3) }

                scenario.moveToState(Lifecycle.State.CREATED)
                check(scenario.state == Lifecycle.State.CREATED)
                cleanup.removeFixture(viewed)
                photos.remove(viewed)
                scenario.moveToState(Lifecycle.State.RESUMED)
                await("viewer exits and the open detail shows only the two current rows", stable = 3) { nodes ->
                    hasLabel(nodes, "返回") && hasLabel(nodes, album) && hasLabel(nodes, "2 张照片") &&
                        hasLabel(nodes, added.name) && hasLabel(nodes, kept.name) &&
                        !hasLabel(nodes, viewed.name) && nodes.none { viewerPageLabel.matches(label(it)) }
                }

                click(added.name)
                await("remaining photo still opens normally") { isViewerShowing(it, added.name, 2) }
            }
        } catch (failure: Throwable) {
            testFailure = failure
            throw failure
        } finally {
            prefs.hasCompletedOnboarding = onboarding
            prefs.hasAcknowledgedDisclaimer = disclaimer
            prefs.pinnedAlbumNames = pinned
            prefs.debugForceAlbumLoadFailure = failedLoad
            prefs.debugAlbumLoadDelayMs = loadDelay
            val cleanupFailures = photos.mapNotNull { photo ->
                runCatching { cleanup.removeFixture(photo) }.exceptionOrNull()
            }
            val failure = testFailure
            if (failure != null) {
                cleanupFailures.forEach(failure::addSuppressed)
            } else if (cleanupFailures.isNotEmpty()) {
                throw cleanupFailures.first().apply { cleanupFailures.drop(1).forEach(::addSuppressed) }
            }
        }
    }

    private fun checkIsolatedDevice() {
        check(InstrumentationRegistry.getArguments().getString("allowSyntheticMediaProbe") == "true")
        check(Build.VERSION.SDK_INT == 35 && Build.HARDWARE in setOf("ranchu", "goldfish"))
        check(shell("getprop ro.kernel.qemu") == "1")
        check(context.packageName == "com.tabula.v3.glass45.rc1")
        check(instrumentation.context.packageName == "${context.packageName}.test")
        check(context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0)
        check(context.checkSelfPermission(Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED)
        requireNotNull(resolver.query(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI, arrayOf(MediaStore.MediaColumns._ID),
            null, null, null
        )).use { check(!it.moveToFirst()) { "The fixture requires an empty, isolated media library" } }
    }

    private fun insertPhoto(tag: String, path: String = directory): CloudFixtureCleanup.Fixture {
        val name = "window-$token-$tag.jpg"
        val uri = requireNotNull(resolver.insert(
            MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
            ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
                put(MediaStore.MediaColumns.RELATIVE_PATH, path)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
        ))
        val photo = cleanup.fixture(uri)
        check(photo.name == name && photo.path == path)
        photos.add(photo)
        val bitmap = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(name.hashCode() or -0x1000000)
            requireNotNull(resolver.openOutputStream(uri)).use {
                check(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it))
            }
        } finally {
            bitmap.recycle()
        }
        check(resolver.update(uri, ContentValues().apply {
            put(MediaStore.MediaColumns.IS_PENDING, 0)
        }, null, null) == 1)
        return photo
    }

    private fun isViewerShowing(nodes: List<AccessibilityNodeInfo>, name: String, count: Int): Boolean {
        val screenWidth = context.resources.displayMetrics.widthPixels
        return nodes.any { viewerPageLabel.matches(label(it)) && label(it).endsWith(" / $count") } &&
            nodes.any { label(it) == name && bounds(it).width() > screenWidth / 2 }
    }

    private fun visibleNodes(): List<AccessibilityNodeInfo> = buildList {
        fun collect(node: AccessibilityNodeInfo?) {
            if (node == null) return
            if (node.isVisibleToUser) add(node)
            for (index in 0 until node.childCount) collect(node.getChild(index))
        }
        val root = instrumentation.uiAutomation.rootInActiveWindow
        if (root?.packageName?.toString() == context.packageName) collect(root)
    }

    private fun label(node: AccessibilityNodeInfo): String =
        node.contentDescription?.toString() ?: node.text?.toString().orEmpty()

    private fun hasLabel(nodes: List<AccessibilityNodeInfo>, expected: String): Boolean =
        nodes.any { label(it) == expected || it.text?.toString() == expected }

    private fun bounds(node: AccessibilityNodeInfo): Rect = Rect().also(node::getBoundsInScreen)

    private fun openAlbum() {
        var previousBounds: Rect? = null
        var lastScroll = SystemClock.uptimeMillis()
        var lastClick = lastScroll - 1_000
        var sawDetail = false
        val attempts = mutableListOf<String>()
        await("entered the exact fixture album", diagnostics = { "sawDetail=$sawDetail clicks=$attempts" }) { nodes ->
            val detailVisible = hasLabel(nodes, "返回")
            val galleryVisible = hasLabel(nodes, "新建图集")
            sawDetail = sawDetail || detailVisible
            if (sawDetail || !galleryVisible) {
                previousBounds = null
                return@await detailVisible && !galleryVisible && hasLabel(nodes, album)
            }

            val target = clickTarget(nodes, album)
            val currentBounds = target?.let(::bounds)
            val stable = currentBounds != null && !currentBounds.isEmpty && currentBounds == previousBounds
            previousBounds = currentBounds
            val now = SystemClock.uptimeMillis()
            if (target != null && stable && attempts.size < 3 && now - lastClick >= 1_000) {
                val accepted = target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                attempts.add("bounds=$currentBounds accepted=$accepted")
                lastClick = now
                previousBounds = null
            } else if (target == null && now - lastClick >= 1_000 && now - lastScroll >= 600) {
                lastScroll = now
                nodes.firstOrNull {
                    it.isScrollable && it.actionList.any { action -> action.id == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD }
                }?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
            }
            false
        }
    }

    private fun click(expected: String) {
        var target: AccessibilityNodeInfo? = null
        var lastBounds: Rect? = null
        await("stable clickable target $expected") { nodes ->
            target = clickTarget(nodes, expected)
            val currentBounds = target?.let(::bounds)
            val stable = currentBounds != null && !currentBounds.isEmpty && currentBounds == lastBounds
            lastBounds = currentBounds
            stable
        }
        val node = requireNotNull(target)
        check(node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            "Accessibility action was refused for $expected at ${bounds(node)}"
        }
    }

    private fun clickTarget(nodes: List<AccessibilityNodeInfo>, expected: String): AccessibilityNodeInfo? {
        val candidates = nodes.asSequence()
            .filter { label(it) == expected || it.text?.toString() == expected }
            .mapNotNull(::clickableAncestor)
            .distinct()
            .toList()
        check(candidates.size <= 1) { "Ambiguous clickable target $expected" }
        return candidates.singleOrNull()
    }

    private fun clickableAncestor(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var child: AccessibilityNodeInfo? = node
        while (child != null) {
            if (child.isVisibleToUser && child.isEnabled && child.isClickable) return child
            child = child.parent
        }
        return null
    }

    private fun await(
        description: String, stable: Int = 1, diagnostics: () -> String = { "" },
        check: (List<AccessibilityNodeInfo>) -> Boolean
    ) {
        val deadline = SystemClock.uptimeMillis() + 20_000
        var hits = 0
        var labels = emptyList<String>()
        while (SystemClock.uptimeMillis() < deadline) {
            val nodes = visibleNodes()
            hits = if (check(nodes)) hits + 1 else 0
            if (hits >= stable) return
            labels = nodes.map(::label).filter {
                it.contains(token) || it in setOf("图库", "返回") ||
                    it.endsWith(" 张照片") || viewerPageLabel.matches(it)
            }.distinct()
            SystemClock.sleep(100)
        }
        error("Timed out waiting for $description. Fixture labels: $labels. ${diagnostics()}")
    }

    private fun shell(command: String): String = ParcelFileDescriptor.AutoCloseInputStream(
        instrumentation.uiAutomation.executeShellCommand(command)
    ).bufferedReader().use { it.readText().trim() }
}
