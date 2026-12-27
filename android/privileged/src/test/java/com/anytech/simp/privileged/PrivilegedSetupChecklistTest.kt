package com.anytech.simp.privileged

import com.anytech.simp.core.SetupStep
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PrivilegedSetupChecklistTest {

    private fun baseInput(
        supportedR: Boolean = true,
        autoStartEnabled: Boolean = true,
        devEnabled: Boolean = true,
        wadbEnabled: Boolean = false,
        isXiaomi: Boolean = false,
        requiresXiaomiSecuritySettings: Boolean = false,
        xiaomiSecuritySettingsEnabled: Boolean = false,
        xiaomiSecurityAcknowledged: Boolean = false,
        hasXiaomiSecurityHint: Boolean = false,
        paired: Boolean = false,
        pairingMessage: String? = null,
        brokerActive: Boolean = false,
        startingBroker: Boolean = false,
        wssGranted: Boolean = false,
        extShizukuRunning: Boolean = false,
        extShizukuAllowed: Boolean = false,
        shizukuVersion: Int = 13,
        keyguardSecure: Boolean = false,
        batteryUnrestricted: Boolean = true,
        apiLevel: Int = 34,
        lastRuntimeMessage: String? = null,
    ) = PrivilegedSetupInput(
        supportedR = supportedR,
        autoStartEnabled = autoStartEnabled,
        devEnabled = devEnabled,
        wadbEnabled = wadbEnabled,
        isXiaomi = isXiaomi,
        requiresXiaomiSecuritySettings = requiresXiaomiSecuritySettings,
        xiaomiSecuritySettingsEnabled = xiaomiSecuritySettingsEnabled,
        xiaomiSecurityAcknowledged = xiaomiSecurityAcknowledged,
        hasXiaomiSecurityHint = hasXiaomiSecurityHint,
        paired = paired,
        pairingMessage = pairingMessage,
        brokerActive = brokerActive,
        startingBroker = startingBroker,
        wssGranted = wssGranted,
        extShizukuRunning = extShizukuRunning,
        extShizukuAllowed = extShizukuAllowed,
        shizukuVersion = shizukuVersion,
        keyguardSecure = keyguardSecure,
        batteryUnrestricted = batteryUnrestricted,
        apiLevel = apiLevel,
        lastRuntimeMessage = lastRuntimeMessage,
    )

    @Test
    fun xiaomiHyperOsWithWirelessDebuggingOnButSecuritySettingsOffStaysOnStep1WithEscapeHatch() {
        val state = PrivilegedSetupChecklist.evaluate(
            baseInput(
                wadbEnabled = true,
                isXiaomi = true,
                requiresXiaomiSecuritySettings = true,
                xiaomiSecuritySettingsEnabled = false,
                extShizukuRunning = true,
                extShizukuAllowed = true,
            ),
        )

        assertFalse(state.isAllReady)
        assertFalse(state.statusOkDot)
        assertEquals(0, state.completedSteps)
        assertEquals("0 of 4 steps complete", state.progressText)
        assertEquals(SetupStep.State.CURRENT, state.step1.state)
        assertEquals(Step1PrimaryAction.OPEN_DEVELOPER_OPTIONS_SECURITY, state.step1PrimaryAction)
        assertEquals(Step1SecondaryAction.ACKNOWLEDGE_XIAOMI_SECURITY, state.step1SecondaryAction)
        assertTrue(state.step1.caption.contains("USB debugging (Security settings)"))
        assertTrue(state.statusTitle.contains("Session fallback only"))
        assertTrue(state.statusDetail.contains("Next: Step 1"))

        // If persist.security.adbinput is ever unreadable on a future ROM, tapping the
        // "I enabled it · Continue" escape hatch advances cleanly to Step 2.
        val acknowledged = PrivilegedSetupChecklist.evaluate(
            baseInput(
                wadbEnabled = true,
                isXiaomi = true,
                requiresXiaomiSecuritySettings = true,
                xiaomiSecuritySettingsEnabled = false,
                xiaomiSecurityAcknowledged = true,
            ),
        )
        assertEquals(1, acknowledged.completedSteps)
        assertEquals(SetupStep.State.DONE, acknowledged.step1.state)
        assertEquals(SetupStep.State.CURRENT, acknowledged.step2.state)
    }

    @Test
    fun nonMiuiXiaomiWithSecurityHintNeverRegressesStep1OrMislabelsVerifiedCaption() {
        // Redmi A3 / Xiaomi Android Go / LineageOS without com.miui.securitycenter:
        // even if a transient grant failure sets hasXiaomiSecurityHint = true, Step 1 must NOT
        // regress to demanding a nonexistent toggle, and Step 4 must remain CURRENT with Grant & verify.
        val transientFailure = PrivilegedSetupChecklist.evaluate(
            baseInput(
                wadbEnabled = false,
                isXiaomi = true,
                requiresXiaomiSecuritySettings = false,
                xiaomiSecuritySettingsEnabled = false,
                hasXiaomiSecurityHint = true,
                paired = true,
                brokerActive = true,
                wssGranted = false,
            ),
        )

        assertEquals(3, transientFailure.completedSteps)
        assertEquals(SetupStep.State.DONE, transientFailure.step1.state)
        assertEquals("Enable Wireless debugging", transientFailure.step1.title)
        assertFalse(transientFailure.step1.caption.contains("Wireless debugging is on"))
        assertFalse(transientFailure.step1.caption.contains("USB debugging (Security settings)"))
        assertEquals(SetupStep.State.CURRENT, transientFailure.step4.state)
        assertEquals(Step4PrimaryAction.GRANT_AND_VERIFY, transientFailure.step4PrimaryAction)
        assertFalse(transientFailure.step4.caption.contains("USB debugging (Security settings)"))
        assertFalse(transientFailure.statusDetail.contains("USB debugging (Security settings)"))
        assertFalse(transientFailure.showStep4DeveloperOptionsButton)
        assertTrue(transientFailure.shouldAutoRetryGrantsOnResume)

        // And once wssGranted succeeds (even if wadbEnabled is still true), Step 1 never claims
        // USB debugging (Security settings) exists on a non-SecurityCenter phone.
        val afterGrant = PrivilegedSetupChecklist.evaluate(
            baseInput(
                wadbEnabled = true,
                isXiaomi = true,
                requiresXiaomiSecuritySettings = false,
                xiaomiSecuritySettingsEnabled = false,
                hasXiaomiSecurityHint = true,
                paired = true,
                brokerActive = true,
                wssGranted = true,
                autoStartEnabled = true,
            ),
        )
        assertTrue(afterGrant.isAllReady)
        assertFalse(afterGrant.step1.caption.contains("USB debugging (Security settings)"))
    }

    @Test
    fun brokerActiveWithoutWriteSecureSettingsKeepsStep4CurrentAndNeverClaimsWadbOnWhenOff() {
        val state = PrivilegedSetupChecklist.evaluate(
            baseInput(
                wadbEnabled = false,
                isXiaomi = true,
                requiresXiaomiSecuritySettings = true,
                xiaomiSecuritySettingsEnabled = false,
                paired = true,
                brokerActive = true,
                wssGranted = false,
            ),
        )

        assertFalse(state.isAllReady)
        assertFalse(state.statusOkDot)
        assertEquals(3, state.completedSteps)
        assertEquals("3 of 4 steps complete", state.progressText)
        assertEquals(SetupStep.State.DONE, state.step1.state)
        assertFalse(state.step1.caption.contains("Wireless debugging is on"))
        assertEquals(SetupStep.State.DONE, state.step2.state)
        assertEquals(SetupStep.State.DONE, state.step3.state)
        assertEquals(SetupStep.State.CURRENT, state.step4.state)
        assertEquals(Step4PrimaryAction.GRANT_AND_VERIFY, state.step4PrimaryAction)
        assertTrue(state.showStep4DeveloperOptionsButton)
        assertTrue(state.statusTitle.contains("Action needed"))
    }

    @Test
    fun allFourStepsCompleteShowsGreenReadyVerdictAndVerifiedCaptions() {
        val state = PrivilegedSetupChecklist.evaluate(
            baseInput(
                wadbEnabled = false, // SIMP automatically turned adb_wifi_enabled back off to 0
                isXiaomi = true,
                requiresXiaomiSecuritySettings = true,
                xiaomiSecuritySettingsEnabled = true,
                paired = true,
                brokerActive = true,
                wssGranted = true,
                autoStartEnabled = true,
                keyguardSecure = false,
                batteryUnrestricted = true,
            ),
        )

        assertTrue(state.isAllReady)
        assertTrue(state.statusOkDot)
        assertEquals(4, state.completedSteps)
        assertEquals("4 of 4 steps complete · You're all set", state.progressText)
        assertEquals("Ready · Auto-start after reboot armed", state.statusTitle)
        assertTrue(state.statusDetail.contains("All 4 checks passed"))
        assertTrue(state.statusDetail.contains("Unattended reboot ready"))
        assertEquals(SetupStep.State.DONE, state.step1.state)
        assertEquals(SetupStep.State.DONE, state.step2.state)
        assertEquals(SetupStep.State.DONE, state.step3.state)
        assertEquals(SetupStep.State.DONE, state.step4.state)
        assertTrue(state.step1.caption.startsWith("Verified:"))
        assertTrue(state.step2.caption.startsWith("Verified:"))
        assertTrue(state.step3.caption.startsWith("Verified:"))
        assertTrue(state.step4.caption.startsWith("Verified:"))
    }

    @Test
    fun autoStartSwitchTurnedOffLeavesStep4CurrentWithTurnOnAction() {
        val state = PrivilegedSetupChecklist.evaluate(
            baseInput(
                paired = true,
                brokerActive = true,
                wssGranted = true,
                autoStartEnabled = false,
            ),
        )

        assertFalse(state.isAllReady)
        assertFalse(state.statusOkDot)
        assertEquals(3, state.completedSteps)
        assertEquals(SetupStep.State.CURRENT, state.step4.state)
        assertEquals(Step4PrimaryAction.TURN_ON_AUTO_START, state.step4PrimaryAction)
        assertTrue(state.statusTitle.startsWith("Paused"))
    }

    @Test
    fun startingBrokerWhenWssAndAutoStartAlreadyEnabledNeverClaimsSwitchIsOff() {
        val state = PrivilegedSetupChecklist.evaluate(
            baseInput(
                paired = true,
                brokerActive = false,
                startingBroker = true,
                wssGranted = true,
                autoStartEnabled = true,
            ),
        )

        assertFalse(state.isAllReady)
        assertEquals(SetupStep.State.CURRENT, state.step3.state)
        assertEquals(SetupStep.State.LATER, state.step4.state)
        assertFalse(state.step4.caption.contains("turned off"))
        assertTrue(state.step4.caption.contains("Waiting for Step 3"))
    }

    @Test
    fun repairResetsStep2EvenWhilePreviousBrokerRemainsConnected() {
        val state = PrivilegedSetupChecklist.evaluate(
            baseInput(
                wadbEnabled = true,
                paired = false,
                brokerActive = true,
                wssGranted = true,
                autoStartEnabled = true,
            ),
        )

        assertFalse(state.isAllReady)
        assertEquals(SetupStep.State.DONE, state.step1.state)
        assertEquals(SetupStep.State.CURRENT, state.step2.state)
        assertEquals(SetupStep.State.LATER, state.step3.state)
        assertEquals(SetupStep.State.LATER, state.step4.state)
    }

    @Test
    fun pinLockAndRestrictedBatterySurfaceExplicitGuidanceWhenArmed() {
        val state = PrivilegedSetupChecklist.evaluate(
            baseInput(
                paired = true,
                brokerActive = true,
                wssGranted = true,
                autoStartEnabled = true,
                keyguardSecure = true,
                batteryUnrestricted = false,
            ),
        )

        assertTrue(state.isAllReady)
        assertTrue(state.statusDetail.contains("Unlock the phone once after reboot"))
        assertTrue(state.statusDetail.contains("unrestricted battery"))
        assertTrue(state.showAllowBatteryButton)
    }

    @Test
    fun settingsNavigatorXiaomiAndMiuiHelpersMatchExpectedProperties() {
        assertTrue(SettingsNavigator.isXiaomiFamily("Redmi", "Xiaomi"))
        assertTrue(SettingsNavigator.isMiuiOrHyperOs(miuiVersion = "V140", hyperOsVersion = ""))
        assertTrue(
            SettingsNavigator.requiresXiaomiSecuritySettings(
                brand = "Redmi",
                manufacturer = "Xiaomi",
                miuiVersion = "V140",
                hyperOsVersion = "",
                hasSecurityCenter = true,
            ),
        )
        // Redmi A-series Android Go / stock AOSP sets ro.miui.ui.version.name in vendor props
        // without com.miui.securitycenter or the USB debugging (Security settings) toggle.
        assertFalse(
            SettingsNavigator.requiresXiaomiSecuritySettings(
                brand = "Redmi",
                manufacturer = "Xiaomi",
                miuiVersion = "V140",
                hyperOsVersion = "",
                hasSecurityCenter = false,
            ),
        )
        assertFalse(
            SettingsNavigator.requiresXiaomiSecuritySettings(
                brand = "Redmi",
                manufacturer = "Xiaomi",
                miuiVersion = "",
                hyperOsVersion = "",
                hasSecurityCenter = false,
            ),
        )
        assertTrue(SettingsNavigator.isXiaomiUsbDebuggingSecurityEnabled("1"))
        assertTrue(SettingsNavigator.isXiaomiUsbDebuggingSecurityEnabled("true"))
        assertFalse(SettingsNavigator.isXiaomiUsbDebuggingSecurityEnabled(""))
        assertFalse(SettingsNavigator.isXiaomiUsbDebuggingSecurityEnabled("0"))
    }

    @Test
    fun pairingPortAutoFillTracksDiscoveredPortRefreshesOnReopenAndPreservesManualInput() {
        // 1. Blank input + mDNS discovers port 37123 -> auto-fills and records 37123.
        val r1 = PrivilegedSetupActivity.computePairingPortAutoFill(
            currentFieldText = "",
            detectedPort = 37123,
            lastAutoFilledPort = null,
        )
        assertTrue(r1.shouldUpdateField)
        assertEquals("37123", r1.nextFieldText)
        assertEquals(37123, r1.nextLastAutoFilledPort)

        // 2. Subsequent render ticks with same port -> no redundant setText (preserves cursor/focus).
        val r2 = PrivilegedSetupActivity.computePairingPortAutoFill(
            currentFieldText = "37123",
            detectedPort = 37123,
            lastAutoFilledPort = r1.nextLastAutoFilledPort,
        )
        assertFalse(r2.shouldUpdateField)
        assertEquals("37123", r2.nextFieldText)
        assertEquals(37123, r2.nextLastAutoFilledPort)

        // 3. Pairing dialog closed and reopened -> mDNS discovers NEW port 41987 while field still
        //    matches lastAutoFilledPort ("37123") -> auto-refreshes to "41987"!
        val r3 = PrivilegedSetupActivity.computePairingPortAutoFill(
            currentFieldText = "37123",
            detectedPort = 41987,
            lastAutoFilledPort = r2.nextLastAutoFilledPort,
        )
        assertTrue(r3.shouldUpdateField)
        assertEquals("41987", r3.nextFieldText)
        assertEquals(41987, r3.nextLastAutoFilledPort)

        // 4. User manually types custom port "44444" -> new mDNS port 51234 MUST NOT overwrite it!
        val r4 = PrivilegedSetupActivity.computePairingPortAutoFill(
            currentFieldText = "44444",
            detectedPort = 51234,
            lastAutoFilledPort = r3.nextLastAutoFilledPort,
        )
        assertFalse(r4.shouldUpdateField)
        assertEquals("44444", r4.nextFieldText)
        assertEquals(41987, r4.nextLastAutoFilledPort)

        // 5. User clears field back to blank -> auto-fills currently discovered port 51234.
        val r5 = PrivilegedSetupActivity.computePairingPortAutoFill(
            currentFieldText = "   ",
            detectedPort = 51234,
            lastAutoFilledPort = r4.nextLastAutoFilledPort,
        )
        assertTrue(r5.shouldUpdateField)
        assertEquals("51234", r5.nextFieldText)
        assertEquals(51234, r5.nextLastAutoFilledPort)

        // 6. Temporary mDNS loss (detectedPort == null) retains lastAutoFilledPort so subsequent
        //    rediscovery on port 55555 still auto-refreshes cleanly.
        val r6 = PrivilegedSetupActivity.computePairingPortAutoFill(
            currentFieldText = "51234",
            detectedPort = null,
            lastAutoFilledPort = r5.nextLastAutoFilledPort,
        )
        assertFalse(r6.shouldUpdateField)
        assertEquals(51234, r6.nextLastAutoFilledPort)

        val r7 = PrivilegedSetupActivity.computePairingPortAutoFill(
            currentFieldText = "51234",
            detectedPort = 55555,
            lastAutoFilledPort = r6.nextLastAutoFilledPort,
        )
        assertTrue(r7.shouldUpdateField)
        assertEquals("55555", r7.nextFieldText)
        assertEquals(55555, r7.nextLastAutoFilledPort)

        // Saved-state keys are distinct.
        val stateKeys = setOf(
            PrivilegedSetupActivity.STATE_XIAOMI_SECURITY_ACK,
            PrivilegedSetupActivity.STATE_SHOW_MANUAL_PAIR_FORM,
            PrivilegedSetupActivity.STATE_SHOW_MANUAL_CONNECT_FORM,
            PrivilegedSetupActivity.STATE_LAST_AUTO_FILLED_PAIR_PORT,
        )
        assertEquals(4, stateKeys.size)
    }
}
