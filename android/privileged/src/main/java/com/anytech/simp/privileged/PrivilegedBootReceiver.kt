package com.anytech.simp.privileged

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build

/**
 * Triggers OS-anchored Wi-Fi-aware Wireless-ADB broker startup after reboot or app upgrade once
 * user credential-encrypted storage (`AndroidKeyStore` + `SharedPreferences`) is unlocked.
 */
class PrivilegedBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) {
        val ctx = context?.applicationContext ?: context ?: return
        val action = intent?.action ?: return
        if (!HANDLED_ACTIONS.contains(action)) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        if (!SettingsNavigator.isUserUnlocked(ctx)) return

        val runtime = PrivilegedRuntime.get(ctx)
        if (action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            // Invalidate any prior APK launch token and disconnect any stale broker before auto-start.
            runtime.invalidateForPackageReplaced()
        }
        runtime.recoverDanglingAdbWifiToggleAsync()
        PrivilegedAutoStarter.trigger(ctx, resetBackoff = true)
    }

    companion object {
        internal val HANDLED_ACTIONS = setOf(
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            "android.intent.action.QUICKBOOT_POWERON",
        )
    }
}
