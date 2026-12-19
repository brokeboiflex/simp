package com.anytech.simp.privileged

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.UserManager
import android.provider.Settings
import android.service.quicksettings.TileService
import java.util.Locale

/**
 * System-settings navigation and device environment helpers for Wireless-ADB setup.
 * Fixes upstream Shizuku's missing `return` and case-sensitive Xiaomi brand check.
 */
object SettingsNavigator {
    private const val FRAGMENT_ARG_KEY = ":settings:fragment_args_key"

    fun isUserUnlocked(context: Context): Boolean = try {
        context.getSystemService(UserManager::class.java)?.isUserUnlocked != false
    } catch (_: Throwable) {
        true
    }

    fun isXiaomiFamily(
        brand: String? = Build.BRAND,
        manufacturer: String? = Build.MANUFACTURER,
    ): Boolean {
        val b = brand.orEmpty().lowercase(Locale.ROOT)
        val m = manufacturer.orEmpty().lowercase(Locale.ROOT)
        return b in setOf("xiaomi", "redmi", "poco", "blackshark") ||
            b.contains("xiaomi") ||
            m.contains("xiaomi")
    }

    fun isDeveloperOptionsEnabled(context: Context): Boolean = try {
        Settings.Global.getInt(
            context.contentResolver,
            Settings.Global.DEVELOPMENT_SETTINGS_ENABLED,
            0,
        ) != 0
    } catch (_: Throwable) {
        false
    }

    fun isWirelessDebuggingEnabled(context: Context): Boolean = try {
        Settings.Global.getInt(context.contentResolver, "adb_wifi_enabled", 0) != 0
    } catch (_: Throwable) {
        false
    }

    fun buildHighlightDeveloperOptionIntent(fragmentArg: String): Intent =
        Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).apply {
            putExtra(FRAGMENT_ARG_KEY, fragmentArg)
            putExtra(":settings:show_fragment_args", android.os.Bundle().apply {
                putString(FRAGMENT_ARG_KEY, fragmentArg)
            })
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

    fun openWirelessDebugging(context: Context) {
        val highlightIntent = buildHighlightDeveloperOptionIntent("toggle_adb_wireless")
        val adbEnabled = try {
            Settings.Global.getInt(context.contentResolver, Settings.Global.ADB_ENABLED, 0) > 0
        } catch (_: Throwable) {
            false
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && adbEnabled && !isXiaomiFamily()) {
            val qsTileIntent = Intent(TileService.ACTION_QS_TILE_PREFERENCES).apply {
                setPackage("com.android.settings")
                putExtra(
                    Intent.EXTRA_COMPONENT_NAME,
                    ComponentName(
                        "com.android.settings",
                        "com.android.settings.development.qstile.DevelopmentTiles\$WirelessDebugging",
                    ),
                )
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            try {
                context.startActivity(qsTileIntent)
                return
            } catch (_: Throwable) {
            }
        }

        try {
            context.startActivity(highlightIntent)
        } catch (_: Throwable) {
            context.startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }

    fun openAboutPhone(context: Context) {
        try {
            context.startActivity(
                Intent(Settings.ACTION_DEVICE_INFO_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        } catch (_: Throwable) {
            context.startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }

    fun openAppNotifications(context: Context) {
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            }
        } else {
            Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.fromParts("package", context.packageName, null),
            )
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
    }
}
