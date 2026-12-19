package com.anytech.simp.providers.ui

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.UserManager
import android.provider.Settings
import com.anytech.simp.privileged.AccessibilityServicesSetting
import com.anytech.simp.privileged.PrivilegedRuntime
import com.anytech.simp.privileged.PrivilegedSetupActivity

/** System-settings checks, local consent helpers, and intents for Android Accessibility Access. */
internal object UiSetup {
    internal const val PREFS_NAME = "simp_ui"
    internal const val KEY_ENABLED = "enabled"
    internal const val KEY_STEALTH_DISABLED = "stealth_disabled"

    internal fun prefsOrNull(context: Context): SharedPreferences? = try {
        val appCtx = context.applicationContext ?: context
        val um = appCtx.getSystemService(UserManager::class.java)
        if (um != null && !um.isUserUnlocked) {
            null
        } else {
            appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        }
    } catch (_: Throwable) {
        null
    }

    internal fun isUserEnabled(prefs: SharedPreferences): Boolean =
        prefs.getBoolean(KEY_ENABLED, false)

    internal fun setUserEnabled(prefs: SharedPreferences, enabled: Boolean) {
        val editor = prefs.edit().putBoolean(KEY_ENABLED, enabled)
        if (!enabled) {
            editor.putBoolean(KEY_STEALTH_DISABLED, false)
        }
        editor.apply()
    }

    internal fun isStealthDisabled(prefs: SharedPreferences): Boolean =
        prefs.getBoolean(KEY_STEALTH_DISABLED, false)

    internal fun setStealthDisabled(prefs: SharedPreferences, stealthDisabled: Boolean) {
        prefs.edit().putBoolean(KEY_STEALTH_DISABLED, stealthDisabled).apply()
    }

    fun userEnabled(context: Context): Boolean = UiEngine.get(context).enabled()

    fun setUserEnabled(context: Context, enabled: Boolean) {
        prefsOrNull(context)?.let { setUserEnabled(it, enabled) }
        UiEngine.get(context).setEnabled(enabled)
    }

    fun isStealthDisabled(context: Context): Boolean =
        prefsOrNull(context)?.let { isStealthDisabled(it) } ?: false

    fun setStealthDisabled(context: Context, stealthDisabled: Boolean) {
        prefsOrNull(context)?.let { setStealthDisabled(it, stealthDisabled) }
    }

    fun hasAccessibilityAccess(context: Context): Boolean {
        return try {
            val enabled = Settings.Secure.getInt(context.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 0)
            if (enabled != 1) return false
            val flatList = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            ) ?: return false
            val target = ComponentName(context, SimpAccessibilityService::class.java)
            isServiceListed(flatList, target.packageName, target.className)
        } catch (_: Exception) {
            false
        }
    }

    /** Exact colon-delimited component matching supporting both full and `.Class` shorthand forms. */
    internal fun isServiceListed(flatColonList: String, targetPackage: String, targetClass: String): Boolean =
        AccessibilityServicesSetting.isServiceListed(flatColonList, targetPackage, targetClass)

    fun canAutoEnableAccessibility(context: Context): Boolean {
        val runtime = PrivilegedRuntime.get(context)
        return runtime.hasWriteSecureSettings() || runtime.isReady()
    }

    fun openAccessibilitySettingsIntent(): Intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)

    fun openAppInfoIntent(context: Context): Intent =
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))

    fun openPrivilegedSetupIntent(context: Context): Intent =
        Intent(context, PrivilegedSetupActivity::class.java)
}
