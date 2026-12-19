package com.anytech.simp.providers.ui

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings

/** System-settings checks and intents for Android Accessibility Access. */
internal object UiSetup {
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
    internal fun isServiceListed(flatColonList: String, targetPackage: String, targetClass: String): Boolean {
        for (entry in flatColonList.split(':')) {
            val trimmed = entry.trim()
            if (trimmed.isEmpty()) continue
            val slash = trimmed.indexOf('/')
            if (slash <= 0 || slash >= trimmed.length - 1 || trimmed.indexOf('/', slash + 1) >= 0) continue
            val pkg = trimmed.substring(0, slash)
            val rawCls = trimmed.substring(slash + 1)
            val fullCls = if (rawCls.startsWith(".")) pkg + rawCls else rawCls
            if (pkg == targetPackage && fullCls == targetClass) return true
        }
        return false
    }

    fun openAccessibilitySettingsIntent(): Intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)

    fun openAppInfoIntent(context: Context): Intent =
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
}
