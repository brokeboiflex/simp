package com.anytech.simp.privileged

import android.app.KeyguardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.os.UserManager
import android.provider.Settings
import android.service.quicksettings.TileService
import java.util.Locale

/**
 * System-settings navigation and device environment helpers for Wireless-ADB setup.
 * Fixes upstream Shizuku's missing `return`, case-sensitive Xiaomi brand check, and
 * unnecessary HyperOS exclusion from direct Wireless-debugging fragment navigation.
 */
object SettingsNavigator {
    private const val FRAGMENT_ARG_KEY = ":settings:fragment_args_key"

    fun isUserUnlocked(context: Context): Boolean = try {
        context.getSystemService(UserManager::class.java)?.isUserUnlocked != false
    } catch (_: Throwable) {
        true
    }

    fun readSystemProperty(key: String): String = try {
        val cls = Class.forName("android.os.SystemProperties")
        val get = cls.getMethod("get", String::class.java, String::class.java)
        (get.invoke(null, key, "") as? String).orEmpty()
    } catch (_: Throwable) {
        ""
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

    fun isMiuiOrHyperOs(
        miuiVersion: String = readSystemProperty("ro.miui.ui.version.name"),
        hyperOsVersion: String = readSystemProperty("ro.mi.os.version.name"),
    ): Boolean = miuiVersion.trim().isNotEmpty() || hyperOsVersion.trim().isNotEmpty()

    @Suppress("DEPRECATION")
    fun hasMiuiSecurityCenter(context: Context): Boolean = try {
        context.packageManager.getPackageInfo("com.miui.securitycenter", 0)
        true
    } catch (_: Throwable) {
        false
    }

    /**
     * True on Xiaomi / Redmi / POCO phones running full MIUI or HyperOS with
     * `com.miui.securitycenter`, which guards `pm grant WRITE_SECURE_SETTINGS` and
     * input injection behind `"USB debugging (Security settings)"` (`persist.security.adbinput`).
     *
     * Note: Xiaomi's AOSP / Android Go devices (e.g. Redmi A-series) still populate
     * `ro.miui.ui.version.name` in vendor properties even though `com.miui.securitycenter`
     * and the `"USB debugging (Security settings)"` toggle do not exist on those builds.
     */
    fun requiresXiaomiSecuritySettings(
        brand: String? = Build.BRAND,
        manufacturer: String? = Build.MANUFACTURER,
        miuiVersion: String = readSystemProperty("ro.miui.ui.version.name"),
        hyperOsVersion: String = readSystemProperty("ro.mi.os.version.name"),
        hasSecurityCenter: Boolean = true,
    ): Boolean = isXiaomiFamily(brand, manufacturer) &&
        hasSecurityCenter &&
        isMiuiOrHyperOs(miuiVersion, hyperOsVersion)

    fun requiresXiaomiSecuritySettings(context: Context): Boolean =
        requiresXiaomiSecuritySettings(
            brand = Build.BRAND,
            manufacturer = Build.MANUFACTURER,
            miuiVersion = readSystemProperty("ro.miui.ui.version.name"),
            hyperOsVersion = readSystemProperty("ro.mi.os.version.name"),
            hasSecurityCenter = hasMiuiSecurityCenter(context),
        )

    fun isXiaomiUsbDebuggingSecurityEnabled(
        propValue: String = readSystemProperty("persist.security.adbinput"),
    ): Boolean = propValue.trim().lowercase(Locale.ROOT) in setOf("1", "true")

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

    fun isKeyguardSecure(context: Context): Boolean = try {
        context.getSystemService(KeyguardManager::class.java)?.isDeviceSecure == true
    } catch (_: Throwable) {
        false
    }

    fun isIgnoringBatteryOptimizations(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
        return try {
            context.getSystemService(PowerManager::class.java)
                ?.isIgnoringBatteryOptimizations(context.packageName) != false
        } catch (_: Throwable) {
            true
        }
    }

    fun buildHighlightDeveloperOptionIntent(fragmentArg: String): Intent =
        Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).apply {
            putExtra(FRAGMENT_ARG_KEY, fragmentArg)
            putExtra(":settings:show_fragment_args", android.os.Bundle().apply {
                putString(FRAGMENT_ARG_KEY, fragmentArg)
            })
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

    fun openDeveloperOptions(context: Context, highlightArg: String? = null) {
        val intent = if (!highlightArg.isNullOrBlank()) {
            buildHighlightDeveloperOptionIntent(highlightArg)
        } else {
            Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            context.startActivity(intent)
        } catch (_: Throwable) {
            context.startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }

    fun openWirelessDebugging(context: Context) {
        val highlightIntent = buildHighlightDeveloperOptionIntent("toggle_adb_wireless")
        val adbEnabled = try {
            Settings.Global.getInt(context.contentResolver, Settings.Global.ADB_ENABLED, 0) > 0
        } catch (_: Throwable) {
            false
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
            (adbEnabled || isDeveloperOptionsEnabled(context))
        ) {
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

    fun openBatteryOptimizationExemption(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val direct = Intent(
                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.parse("package:${context.packageName}"),
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try {
                context.startActivity(direct)
                return
            } catch (_: Throwable) {
            }
            try {
                context.startActivity(
                    Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
                return
            } catch (_: Throwable) {
            }
        }
        val appDetails = Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.fromParts("package", context.packageName, null),
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(appDetails)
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
