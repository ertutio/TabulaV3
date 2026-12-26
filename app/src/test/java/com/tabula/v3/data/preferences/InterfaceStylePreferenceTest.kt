package com.tabula.v3.data.preferences

import android.content.Context
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class InterfaceStylePreferenceTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private fun reopen() = AppPreferences(context)
    private fun legacy(enabled: Boolean) {
        context.getSharedPreferences("tabula_prefs", Context.MODE_PRIVATE).edit()
            .putBoolean("has_completed_onboarding", true)
            .putBoolean("liquid_glass_lab_enabled", enabled).apply()
    }

    @Test fun skippedTutorialDoesNotBecomeUpgrade() {
        assertFalse(reopen().shouldOfferGlass(35))
        reopen().hasCompletedOnboarding = true
        assertFalse(reopen().shouldOfferGlass(35))
        assertFalse(reopen().liquidGlassLabEnabled)
    }

    @Test fun classicUpgradeCanDeclineOnce() {
        legacy(false)
        (31..34).forEach { assertFalse(reopen().shouldOfferGlass(it)) }
        assertTrue(reopen().shouldOfferGlass(35))
        reopen().chooseStyle(false)
        assertFalse(reopen().shouldOfferGlass(36))
        assertFalse(reopen().liquidGlassLabEnabled)
    }

    @Test fun existingGlassIsPreservedAndSwitchingBackDoesNotPrompt() {
        legacy(true)
        assertTrue(reopen().liquidGlassLabEnabled)
        assertFalse(reopen().shouldOfferGlass(35))
        reopen().chooseStyle(false)
        assertFalse(reopen().shouldOfferGlass(35))
    }

    @Test fun selectionSurvivesInterruptedTutorial() {
        reopen().chooseStyle(true)
        assertTrue(reopen().liquidGlassLabEnabled)
        assertFalse(reopen().hasCompletedOnboarding)
        reopen().hasCompletedOnboarding = true
        assertTrue(reopen().liquidGlassLabEnabled)
        assertFalse(reopen().shouldOfferGlass(35))
    }
}
