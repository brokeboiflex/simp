package com.anytech.simp.privileged

import com.anytech.simp.core.SetupStep

internal enum class Step1PrimaryAction {
    OPEN_ABOUT_PHONE,
    OPEN_WIRELESS_DEBUGGING,
    OPEN_DEVELOPER_OPTIONS_SECURITY,
}

internal enum class Step1SecondaryAction {
    NONE,
    OPEN_DEVELOPER_OPTIONS,
    OPEN_WIRELESS_DEBUGGING,
    ACKNOWLEDGE_XIAOMI_SECURITY,
}

internal enum class Step4PrimaryAction {
    GRANT_AND_VERIFY,
    TURN_ON_AUTO_START,
}

internal data class PrivilegedSetupInput(
    val supportedR: Boolean,
    val autoStartEnabled: Boolean,
    val devEnabled: Boolean,
    val wadbEnabled: Boolean,
    val isXiaomi: Boolean,
    val requiresXiaomiSecuritySettings: Boolean,
    val xiaomiSecuritySettingsEnabled: Boolean,
    val xiaomiSecurityAcknowledged: Boolean = false,
    val hasXiaomiSecurityHint: Boolean,
    val paired: Boolean,
    val pairingMessage: String?,
    val brokerActive: Boolean,
    val startingBroker: Boolean,
    val wssGranted: Boolean,
    val extShizukuRunning: Boolean,
    val extShizukuAllowed: Boolean,
    val shizukuVersion: Int,
    val keyguardSecure: Boolean,
    val batteryUnrestricted: Boolean,
    val apiLevel: Int,
    val lastRuntimeMessage: String?,
)

internal data class PrivilegedStepPresentation(
    val number: Int,
    val title: String,
    val caption: String,
    val state: SetupStep.State,
    val primaryActionLabel: String,
)

internal data class PrivilegedSetupPresentation(
    val isAllReady: Boolean,
    val statusOkDot: Boolean,
    val statusTitle: String,
    val statusDetail: String,
    val completedSteps: Int,
    val totalSteps: Int,
    val progressText: String,
    val step1: PrivilegedStepPresentation,
    val step1PrimaryAction: Step1PrimaryAction,
    val step1SecondaryAction: Step1SecondaryAction,
    val step2: PrivilegedStepPresentation,
    val step3: PrivilegedStepPresentation,
    val step4: PrivilegedStepPresentation,
    val step4PrimaryAction: Step4PrimaryAction,
    val showStep4DeveloperOptionsButton: Boolean,
    val showAllowBatteryButton: Boolean,
    val showAllowShizukuButton: Boolean,
    val showRepairButton: Boolean,
    val shouldAutoRetryGrantsOnResume: Boolean,
)

/**
 * Pure 4-step readiness evaluator for [PrivilegedSetupActivity].
 *
 * Ensures the user always gets explicit visual confirmation of:
 * 1. Overall reboot auto-start readiness (status dot, verdict title, `X of 4 steps complete`).
 * 2. Every prerequisite including MIUI/HyperOS `"USB debugging (Security settings)"`
 *    (`persist.security.adbinput`) when `com.miui.securitycenter` is present, with an explicit
 *    one-tap `"I enabled it · Continue"` escape hatch if a future ROM restricts reading that
 *    property, and without regressing Step 1 on non-MIUI Xiaomi AOSP / Android Go builds.
 * 3. Self-confirming `"Verified: …"` captions on every completed step instead of blanking them.
 * 4. Once paired and connected to the built-in `uid 2000` broker, Steps 1–3 remain `DONE` and
 *    Step 4 stays `CURRENT` until `WRITE_SECURE_SETTINGS` is granted and `Auto-start after reboot`
 *    is enabled, so `"Grant & verify"` is never hidden behind a regressed earlier step.
 */
internal object PrivilegedSetupChecklist {
    const val TOTAL_STEPS = 4

    fun evaluate(input: PrivilegedSetupInput): PrivilegedSetupPresentation {
        val showXiaomiInStep1Title = input.requiresXiaomiSecuritySettings
        val xiaomiSecurityRequired = !input.wssGranted && input.requiresXiaomiSecuritySettings
        val xiaomiSecuritySatisfied = !xiaomiSecurityRequired ||
            input.xiaomiSecuritySettingsEnabled ||
            input.xiaomiSecurityAcknowledged

        val step1Done = input.supportedR && (
            (input.paired && input.wssGranted) ||
                (input.paired && input.brokerActive) ||
                (input.devEnabled && input.wadbEnabled && xiaomiSecuritySatisfied)
            )
        val step2Done = input.supportedR && input.paired
        val step3Done = input.supportedR && input.paired && input.brokerActive
        val step4Done = step3Done && input.wssGranted && input.autoStartEnabled

        val done = booleanArrayOf(step1Done, step2Done, step3Done, step4Done)
        val completedCount = done.count { it }
        val currentIndex = done.indexOfFirst { !it } // -1 when all 4 done
        val isAllReady = input.supportedR && currentIndex == -1

        fun stateOf(index: Int): SetupStep.State = when {
            done[index] -> SetupStep.State.DONE
            index == currentIndex -> SetupStep.State.CURRENT
            else -> SetupStep.State.LATER
        }

        // Step 1: Developer options + Wireless debugging (+ Xiaomi security settings on MIUI/HyperOS)
        val step1Title = if (showXiaomiInStep1Title) {
            "Enable Wireless debugging & security settings"
        } else {
            "Enable Wireless debugging"
        }

        val step1PrimaryAction = when {
            !input.devEnabled -> Step1PrimaryAction.OPEN_ABOUT_PHONE
            !input.wadbEnabled -> Step1PrimaryAction.OPEN_WIRELESS_DEBUGGING
            !xiaomiSecuritySatisfied -> Step1PrimaryAction.OPEN_DEVELOPER_OPTIONS_SECURITY
            else -> Step1PrimaryAction.OPEN_WIRELESS_DEBUGGING
        }
        val step1PrimaryLabel = when (step1PrimaryAction) {
            Step1PrimaryAction.OPEN_ABOUT_PHONE -> "Open About phone"
            Step1PrimaryAction.OPEN_WIRELESS_DEBUGGING -> "Open Wireless debugging"
            Step1PrimaryAction.OPEN_DEVELOPER_OPTIONS_SECURITY -> "Open Developer options"
        }
        val step1SecondaryAction = if (stateOf(0) != SetupStep.State.CURRENT) {
            Step1SecondaryAction.NONE
        } else {
            when (step1PrimaryAction) {
                Step1PrimaryAction.OPEN_ABOUT_PHONE -> Step1SecondaryAction.OPEN_DEVELOPER_OPTIONS
                Step1PrimaryAction.OPEN_WIRELESS_DEBUGGING -> Step1SecondaryAction.OPEN_DEVELOPER_OPTIONS
                Step1PrimaryAction.OPEN_DEVELOPER_OPTIONS_SECURITY ->
                    Step1SecondaryAction.ACKNOWLEDGE_XIAOMI_SECURITY
            }
        }

        val step1Caption = when {
            step1Done -> when {
                input.wadbEnabled && showXiaomiInStep1Title && input.xiaomiSecuritySettingsEnabled ->
                    "Verified: Wireless debugging and USB debugging (Security settings) are enabled."
                input.wadbEnabled ->
                    "Verified: Developer options and Wireless debugging are enabled."
                input.wssGranted && input.autoStartEnabled ->
                    "Verified: Managed automatically on boot via WRITE_SECURE_SETTINGS."
                input.wssGranted ->
                    "Verified: WRITE_SECURE_SETTINGS ready for Wireless debugging boot control."
                input.brokerActive ->
                    "Verified: Connected to SIMP's built-in uid 2000 broker."
                else ->
                    "Verified: Prerequisite developer settings are enabled."
            }
            !input.devEnabled -> buildString {
                append("Open About phone and tap Build number (or OS version on Xiaomi) 7 times to unlock Developer options, then connect to Wi-Fi and turn on Wireless debugging.")
                if (showXiaomiInStep1Title) {
                    append(" On Xiaomi / HyperOS, also turn on \"USB debugging (Security settings)\".")
                }
            }
            !input.wadbEnabled -> buildString {
                append("Connect to Wi-Fi and turn on Wireless debugging in Developer options.")
                if (!xiaomiSecuritySatisfied) {
                    append(" Also enable \"USB debugging (Security settings)\" in Developer options so SIMP can auto-start after reboot.")
                }
            }
            !xiaomiSecuritySatisfied ->
                "Wireless debugging is on, but Xiaomi's \"USB debugging (Security settings)\" is still off. Open Developer options, scroll to Debugging, and turn it on."
            else ->
                "Connect to Wi-Fi and turn on Wireless debugging."
        }

        // Step 2: Pair Wireless debugging
        val step2Title = "Pair Wireless debugging"
        val step2Caption = if (step2Done) {
            "Verified: Paired with SIMP's on-device ADB key."
        } else {
            input.pairingMessage?.takeIf { it.isNotBlank() }
                ?: "Tap \"Pair in Settings\", open \"Pair device with pairing code\", and enter the 6-digit code in SIMP's notification (or enter port & code manually)."
        }

        // Step 3: Start built-in privileged broker
        val step3Title = "Start built-in privileged broker"
        val step3Caption = when {
            step3Done ->
                "Verified: SIMP's built-in uid 2000 broker is running."
            input.extShizukuAllowed ->
                "External Shizuku is active as a session fallback, not SIMP's built-in broker. Tap \"Start broker\" while Wireless debugging is on."
            else ->
                "Spawns SIMP's built-in uid 2000 broker over local Wireless debugging."
        }

        // Step 4: Verify auto-start after reboot
        val step4Title = "Verify auto-start after reboot"
        val step4PrimaryAction = if (!input.wssGranted) {
            Step4PrimaryAction.GRANT_AND_VERIFY
        } else {
            Step4PrimaryAction.TURN_ON_AUTO_START
        }
        val step4PrimaryLabel = when (step4PrimaryAction) {
            Step4PrimaryAction.GRANT_AND_VERIFY -> "Grant & verify"
            Step4PrimaryAction.TURN_ON_AUTO_START -> "Turn on auto-start"
        }
        val step4NeedsXiaomiHint = !input.wssGranted &&
            input.requiresXiaomiSecuritySettings &&
            (!input.xiaomiSecuritySettingsEnabled || input.hasXiaomiSecurityHint)
        val step4Caption = when {
            step4Done -> buildString {
                append("Verified: WRITE_SECURE_SETTINGS granted and Auto-start after reboot is on.")
                if (input.keyguardSecure) {
                    append(" Unlock once after reboot because a PIN/pattern/password lock is set.")
                } else {
                    append(" Screen lock is None/Swipe (unattended reboot ready).")
                }
            }
            step4NeedsXiaomiHint ->
                "WRITE_SECURE_SETTINGS requires \"USB debugging (Security settings)\" in Developer options. Turn it on, then tap \"Grant & verify\"."
            !input.wssGranted && input.brokerActive ->
                "Broker is connected, but WRITE_SECURE_SETTINGS is not granted yet. Tap \"Grant & verify\" to arm reboot survival."
            !input.wssGranted ->
                "Grants WRITE_SECURE_SETTINGS through the broker so SIMP can toggle Wireless debugging automatically after reboot."
            !input.autoStartEnabled ->
                "WRITE_SECURE_SETTINGS is granted, but \"Auto-start after reboot\" is turned off above. Tap \"Turn on auto-start\" to finish."
            else ->
                "WRITE_SECURE_SETTINGS is granted and Auto-start after reboot is on. Waiting for Step 3 (built-in broker) to connect."
        }

        val step1 = PrivilegedStepPresentation(
            number = 1,
            title = step1Title,
            caption = step1Caption,
            state = stateOf(0),
            primaryActionLabel = step1PrimaryLabel,
        )
        val step2 = PrivilegedStepPresentation(
            number = 2,
            title = step2Title,
            caption = step2Caption,
            state = stateOf(1),
            primaryActionLabel = "Pair in Settings",
        )
        val step3 = PrivilegedStepPresentation(
            number = 3,
            title = step3Title,
            caption = step3Caption,
            state = stateOf(2),
            primaryActionLabel = if (input.startingBroker) "Starting…" else "Start broker",
        )
        val step4 = PrivilegedStepPresentation(
            number = 4,
            title = step4Title,
            caption = step4Caption,
            state = stateOf(3),
            primaryActionLabel = step4PrimaryLabel,
        )

        val stepsList = listOf(step1, step2, step3, step4)
        val nextStep = if (currentIndex in stepsList.indices) stepsList[currentIndex] else null

        val progressText = if (isAllReady) {
            "$TOTAL_STEPS of $TOTAL_STEPS steps complete · You're all set"
        } else {
            "$completedCount of $TOTAL_STEPS steps complete"
        }

        val statusOkDot = if (input.supportedR) isAllReady else input.extShizukuAllowed

        val stepRatio = "$completedCount\u00A0of\u00A0$TOTAL_STEPS"
        val statusTitle: String
        val statusDetail: String
        if (!input.supportedR) {
            if (input.extShizukuAllowed) {
                statusTitle = "External Shizuku active (manual reboot start)"
                statusDetail =
                    "External Shizuku v${input.shizukuVersion} is authorized for this session. Automatic Wireless-ADB reboot startup requires Android 11+ (API 30+)."
            } else {
                statusTitle = "Auto-start requires Android 11+"
                statusDetail =
                    "API ${input.apiLevel} does not support on-device Wireless debugging. Start external Shizuku over USB ADB after each reboot."
            }
        } else if (isAllReady) {
            statusTitle = "Ready · Auto-start after reboot armed"
            statusDetail = buildString {
                append("All 4 checks passed. SIMP's built-in uid 2000 broker is connected and will start automatically after reboot once Wi-Fi reconnects.")
                if (input.keyguardSecure) {
                    append(" Unlock the phone once after reboot (PIN/pattern/password lock is enabled).")
                } else {
                    append(" Unattended reboot ready (None/Swipe screen lock).")
                }
                if (!input.batteryUnrestricted) {
                    append(" Tip: allow unrestricted battery below so boot jobs are never delayed.")
                }
            }
        } else if (step3Done && input.wssGranted && !input.autoStartEnabled) {
            statusTitle = "Paused · Auto-start switch off ($stepRatio)"
            statusDetail =
                "Built-in uid 2000 broker and WRITE_SECURE_SETTINGS are ready, but Auto-start after reboot is switched off. Turn it on to finish Step 4."
        } else if (input.startingBroker) {
            statusTitle = "Starting built-in broker… ($stepRatio)"
            statusDetail = "Connecting to local Wireless debugging and verifying reboot permissions…"
        } else if (step3Done && !input.wssGranted) {
            statusTitle = "Action needed · Reboot not armed ($stepRatio)"
            statusDetail = if (step4NeedsXiaomiHint) {
                "Built-in uid 2000 broker is running for this session only. Enable \"USB debugging (Security settings)\" in Developer options, then tap \"Grant & verify\" in Step 4."
            } else {
                "Built-in uid 2000 broker is running for this session only because WRITE_SECURE_SETTINGS is not granted yet. Next: Step 4 — Grant & verify."
            }
        } else if (input.extShizukuAllowed) {
            statusTitle = "Session fallback only · Auto-start not armed ($stepRatio)"
            val nextHint = nextStep?.let { "Next: Step ${it.number} — ${it.title}." }.orEmpty()
            statusDetail =
                "External Shizuku v${input.shizukuVersion} is active right now, but single-APK auto-start after reboot is not finished. $nextHint".trim()
        } else {
            statusTitle = "Setup incomplete · Auto-start not armed ($stepRatio)"
            val nextHint = nextStep?.let { "Next: Step ${it.number} — ${it.title}." }.orEmpty()
            val runtimeNote = input.lastRuntimeMessage?.takeIf { it.isNotBlank() }
            statusDetail = if (runtimeNote != null) {
                "$nextHint ($runtimeNote)".trim()
            } else {
                "$nextHint Complete all 4 steps below so SIMP starts its uid 2000 broker automatically after reboot.".trim()
            }
        }

        val showStep4DevBtn = stateOf(3) == SetupStep.State.CURRENT && step4NeedsXiaomiHint

        val showAllowBattery = input.supportedR && !input.batteryUnrestricted
        val showAllowShizuku = !input.brokerActive &&
            input.extShizukuRunning &&
            !input.extShizukuAllowed &&
            input.shizukuVersion >= 13
        val showRepair = input.supportedR && input.paired

        val shouldAutoRetryGrantsOnResume = input.supportedR &&
            step3Done &&
            !input.wssGranted &&
            xiaomiSecuritySatisfied

        return PrivilegedSetupPresentation(
            isAllReady = isAllReady,
            statusOkDot = statusOkDot,
            statusTitle = statusTitle,
            statusDetail = statusDetail,
            completedSteps = completedCount,
            totalSteps = TOTAL_STEPS,
            progressText = progressText,
            step1 = step1,
            step1PrimaryAction = step1PrimaryAction,
            step1SecondaryAction = step1SecondaryAction,
            step2 = step2,
            step3 = step3,
            step4 = step4,
            step4PrimaryAction = step4PrimaryAction,
            showStep4DeveloperOptionsButton = showStep4DevBtn,
            showAllowBatteryButton = showAllowBattery,
            showAllowShizukuButton = showAllowShizuku,
            showRepairButton = showRepair,
            shouldAutoRetryGrantsOnResume = shouldAutoRetryGrantsOnResume,
        )
    }
}
