package com.tabula.v3

import android.content.pm.ApplicationInfo
import android.graphics.Rect
import android.os.Build
import android.os.ParcelFileDescriptor
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.BackEventCompat
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import com.tabula.v3.ui.navigation.AppScreen
import com.tabula.v3.ui.navigation.PredictiveBackContainer
import org.junit.Test
import kotlin.math.abs

/** Exercises the real container with only in-memory controls. */
class ForegroundNavigationDeviceTest : ViewerGlassDeviceFixture() {
    private val selection = "Background selection"
    private val open = "Open foreground"
    private val frontFirst = "Foreground first"
    private val frontSecond = "Foreground second"

    // Read by the instrumentation thread, updated by the real main-thread callbacks.
    @Volatile private var backgroundAttached = false
    @Volatile private var backgroundAttachments = 0
    @Volatile private var backgroundFocus: String? = null
    @Volatile private var frontFocus: String? = null
    @Volatile private var selectionClicks = 0
    @Volatile private var openClicks = 0
    @Volatile private var frontClicks = 0
    @Volatile private var backCommits = 0

    @Test
    fun onlyForegroundReceivesInputUntilPredictiveBackCommits() {
        checkIsolatedDebugPackage()
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            scenario.onActivity { host ->
                host.setContent {
                    var screen by remember { mutableStateOf(AppScreen.DECK) }
                    PredictiveBackContainer(
                        currentScreen = screen,
                        onNavigateBack = { backCommits++; screen = AppScreen.DECK },
                        backgroundContent = {
                            var selected by remember { mutableIntStateOf(0) }
                            DisposableEffect(Unit) {
                                backgroundAttachments++
                                backgroundAttached = true
                                onDispose { backgroundAttached = false }
                            }
                            Column(Modifier.fillMaxSize().padding(24.dp)) {
                                Text("Background count: $selected")
                                Button(
                                    onClick = { selected++; selectionClicks++ },
                                    modifier = Modifier.onFocusChanged {
                                        if (it.isFocused) backgroundFocus = selection
                                        else if (backgroundFocus == selection) backgroundFocus = null
                                    }
                                ) { Text(selection) }
                                Button(
                                    onClick = { openClicks++; screen = AppScreen.ALBUM_VIEW },
                                    modifier = Modifier.onFocusChanged {
                                        if (it.isFocused) backgroundFocus = open
                                        else if (backgroundFocus == open) backgroundFocus = null
                                    }
                                ) { Text(open) }
                            }
                        },
                        foregroundContent = {
                            Column(Modifier.fillMaxSize().padding(24.dp)) {
                                Button(
                                    onClick = { frontClicks++ },
                                    modifier = Modifier.onFocusChanged {
                                        if (it.isFocused) frontFocus = frontFirst
                                        else if (frontFocus == frontFirst) frontFocus = null
                                    }
                                ) { Text(frontFirst) }
                                Button(
                                    onClick = { frontClicks++ },
                                    modifier = Modifier.onFocusChanged {
                                        if (it.isFocused) frontFocus = frontSecond
                                        else if (frontFocus == frontSecond) frontFocus = null
                                    }
                                ) { Text(frontSecond) }
                            }
                        }
                    )
                }
            }

            awaitNavigation("initial background controls") { named(selection) != null && named(open) != null }
            keyboardActivate(selection)
            awaitNavigation("background selection changed") {
                selectionClicks == 1 && named("Background count: 1") != null
            }
            val initialX = bounds(requireNotNull(named(open))).left
            keyboardActivate(open)
            awaitNavigation("only front controls exposed") {
                // Establish resting bounds after the entry slide before measuring back travel.
                named(frontFirst)?.let { abs(bounds(it).left - initialX) <= 3 } == true &&
                    named(frontSecond) != null && backgroundIsHidden()
            }
            keyboardActivate(frontFirst)
            key(KeyEvent.KEYCODE_DPAD_DOWN)
            awaitNavigation("directional focus moves to second foreground control") { frontFocus == frontSecond }
            key(KeyEvent.KEYCODE_ENTER)
            awaitNavigation("two foreground activations") { frontClicks == 2 }
            check(selectionClicks == 1 && openClicks == 1 && backgroundIsHidden())

            val restingLeft = bounds(requireNotNull(named(frontFirst))).left
            val minimumTravel = ctx.resources.displayMetrics.widthPixels / 5
            // The AndroidX dispatcher accepts BackEventCompat on API 31 as well as API 35,
            // exercising the container's real handler without a system navigation setting.
            startHalfBack(scenario)
            awaitNavigation("back preview moves the foreground and keeps background composed") {
                val first = named(frontFirst)
                first != null && bounds(first).left > restingLeft + minimumTravel &&
                    backgroundAttached && backgroundAttachments == 1 && backgroundIsHidden()
            }
            key(KeyEvent.KEYCODE_TAB)
            check(backgroundFocus == null && backgroundIsHidden())
            scenario.onActivity { it.onBackPressedDispatcher.dispatchOnBackCancelled() }
            awaitNavigation("cancel returns foreground to its original position") {
                val first = named(frontFirst)
                first != null && abs(bounds(first).left - restingLeft) <= 3 &&
                    backgroundIsHidden() && backCommits == 0
            }
            keyboardActivate(frontSecond)
            awaitNavigation("foreground still accepts input after cancellation") { frontClicks == 3 }
            check(selectionClicks == 1 && openClicks == 1)

            startHalfBack(scenario)
            awaitNavigation("second gesture in progress") {
                named(frontFirst)?.let { bounds(it).left > restingLeft + minimumTravel } == true
            }
            scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
            awaitNavigation("commit returns to the original background state") {
                backCommits == 1 && named(open) != null && named(selection) != null &&
                    named(frontFirst) == null && named(frontSecond) == null &&
                    named("Background count: 1") != null && backgroundAttachments == 1
            }
            keyboardActivate(selection)
            awaitNavigation("returned background is keyboard operable") {
                selectionClicks == 2 && named("Background count: 2") != null
            }
            check(openClicks == 1 && frontClicks == 3)
        }
    }

    private fun startHalfBack(scenario: ActivityScenario<ComponentActivity>) {
        scenario.onActivity { host ->
            check(host.onBackPressedDispatcher.hasEnabledCallbacks())
            host.onBackPressedDispatcher.dispatchOnBackStarted(BackEventCompat(2f, 300f, 0f, BackEventCompat.EDGE_LEFT))
        }
        scenario.onActivity { host ->
            host.onBackPressedDispatcher.dispatchOnBackProgressed(BackEventCompat(180f, 300f, .5f, BackEventCompat.EDGE_LEFT))
        }
    }

    private fun keyboardActivate(label: String) {
        repeat(5) {
            if (activateIfFocused(label)) return
            key(KeyEvent.KEYCODE_TAB)
            ins.waitForIdleSync()
            android.util.Log.i("ForegroundNavigation", "Tab to " + label + " => " + diagnostics())
        }
        if (activateIfFocused(label)) return
        error("Keyboard could not focus $label. ${diagnostics()}")
    }

    private fun activateIfFocused(label: String): Boolean {
        if (frontFocus != label && backgroundFocus != label) return false
        key(KeyEvent.KEYCODE_ENTER)
        return true
    }

    private fun key(code: Int) = ins.sendKeyDownUpSync(code)

    private fun backgroundIsHidden(): Boolean =
        backgroundFocus == null && nodes().none {
            label(it) == selection || label(it) == open || label(it).startsWith("Background count:")
        }

    private fun named(name: String): AccessibilityNodeInfo? =
        nodes().firstOrNull { it.packageName?.toString() == ctx.packageName && label(it) == name }

    private fun label(node: AccessibilityNodeInfo): String =
        node.text?.toString() ?: node.contentDescription?.toString().orEmpty()

    private fun awaitNavigation(description: String, predicate: () -> Boolean) =
        await(description, diagnostics = ::diagnostics, predicate = predicate)

    private fun diagnostics(): String =
        "attachments=$backgroundAttachments attached=$backgroundAttached backgroundFocus=$backgroundFocus " +
            "frontFocus=$frontFocus clicks=$selectionClicks/$openClicks/$frontClicks back=$backCommits " +
            "nodes=${nodes().filter { label(it).isNotEmpty() }.map { "${label(it)}:${it.isFocused}:${Rect().also(it::getBoundsInScreen)}" }}"

    private fun checkIsolatedDebugPackage() {
        check(Build.VERSION.SDK_INT in setOf(31, 35) && Build.HARDWARE in setOf("ranchu", "goldfish"))
        check(ctx.packageName == "com.tabula.v3.glass45.rc1")
        check(ins.context.packageName == "${ctx.packageName}.test")
        check(ctx.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0)
        val qemu = ParcelFileDescriptor.AutoCloseInputStream(ins.uiAutomation.executeShellCommand("getprop ro.kernel.qemu"))
            .bufferedReader().use { it.readText().trim() }
        check(qemu == "1")
    }
}
