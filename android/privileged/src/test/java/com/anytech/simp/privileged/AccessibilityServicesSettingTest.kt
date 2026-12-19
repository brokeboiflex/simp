package com.anytech.simp.privileged

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AccessibilityServicesSettingTest {
    private val pkg = "com.anytech.simp"
    private val fullClass = "com.anytech.simp.providers.ui.SimpAccessibilityService"
    private val shortClass = ".providers.ui.SimpAccessibilityService"

    @Test
    fun enablesAndDisablesWhenNoOtherServicesExist() {
        val enabled = AccessibilityServicesSetting.updateServicesList(null, pkg, shortClass, enabled = true)
        assertEquals("$pkg/$fullClass", enabled.enabledServices)
        assertEquals(1, enabled.accessibilityEnabled)
        assertTrue(AccessibilityServicesSetting.isServiceListed(enabled.enabledServices, pkg, fullClass))
        assertTrue(AccessibilityServicesSetting.isServiceListed(enabled.enabledServices, pkg, shortClass))

        val disabled = AccessibilityServicesSetting.updateServicesList(
            enabled.enabledServices,
            pkg,
            fullClass,
            enabled = false,
        )
        assertEquals("", disabled.enabledServices)
        assertEquals(0, disabled.accessibilityEnabled)
        assertFalse(AccessibilityServicesSetting.isServiceListed(disabled.enabledServices, pkg, fullClass))
    }

    @Test
    fun preservesThirdPartyServicesAndDeduplicatesBothShorthandAndFullEntries() {
        val existing =
            "com.google.android.marvin.talkback/com.google.android.marvin.talkback.TalkBackService:" +
                "$pkg/$shortClass:" +
                "com.example.helper/.HelperService:" +
                "$pkg/$fullClass"

        assertTrue(AccessibilityServicesSetting.isServiceListed(existing, pkg, fullClass))

        // Enabling deduplicates SIMP while preserving third-party services in order.
        val dedupedOn = AccessibilityServicesSetting.updateServicesList(existing, pkg, fullClass, enabled = true)
        assertEquals(
            "com.google.android.marvin.talkback/com.google.android.marvin.talkback.TalkBackService:" +
                "com.example.helper/.HelperService:" +
                "$pkg/$fullClass",
            dedupedOn.enabledServices,
        )
        assertEquals(1, dedupedOn.accessibilityEnabled)

        // Disabling removes only SIMP and keeps ACCESSIBILITY_ENABLED == 1 for remaining third-party services.
        val stealthOff = AccessibilityServicesSetting.updateServicesList(existing, pkg, shortClass, enabled = false)
        assertEquals(
            "com.google.android.marvin.talkback/com.google.android.marvin.talkback.TalkBackService:" +
                "com.example.helper/.HelperService",
            stealthOff.enabledServices,
        )
        assertEquals(1, stealthOff.accessibilityEnabled)
        assertFalse(AccessibilityServicesSetting.isServiceListed(stealthOff.enabledServices, pkg, fullClass))

        // Re-enabling from stealth restores SIMP cleanly without disturbing third-party services.
        val restored = AccessibilityServicesSetting.updateServicesList(
            stealthOff.enabledServices,
            pkg,
            fullClass,
            enabled = true,
        )
        assertEquals(
            "com.google.android.marvin.talkback/com.google.android.marvin.talkback.TalkBackService:" +
                "com.example.helper/.HelperService:" +
                "$pkg/$fullClass",
            restored.enabledServices,
        )
        assertEquals(1, restored.accessibilityEnabled)
    }

    @Test
    fun rejectsMalformedTargetComponentNames() {
        for (bad in listOf("", "   ", "com.other/BadClass", "com.anytech.simp:BadClass")) {
            var rejected = false
            try {
                AccessibilityServicesSetting.normalizeComponentClass(pkg, bad)
            } catch (_: IllegalArgumentException) {
                rejected = true
            }
            assertTrue("Expected '$bad' to be rejected", rejected)
        }
    }
}
