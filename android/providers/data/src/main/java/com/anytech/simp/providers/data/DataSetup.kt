package com.anytech.simp.providers.data

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.UserManager
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.anytech.simp.privileged.PrivilegedRuntime
import com.anytech.simp.privileged.PrivilegedSetupActivity

/** Local consent helpers, permission/storage tier checks, and setup intents for `:providers:data`. */
internal object DataSetup {
    internal const val PREFS_NAME = "simp_data"
    internal const val KEY_ENABLED = "enabled"
    internal const val KEY_CONTACTS_PROMPTED = "contacts_prompted"
    internal const val KEY_STORAGE_PROMPTED = "storage_prompted"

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
        prefs.edit().putBoolean(KEY_ENABLED, enabled).apply()
    }

    fun userEnabled(context: Context): Boolean = DataEngine.get(context).enabled()

    fun setUserEnabled(context: Context, enabled: Boolean) {
        prefsOrNull(context)?.let { setUserEnabled(it, enabled) }
        DataEngine.get(context).setEnabled(enabled)
    }

    fun isContactsGranted(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) ==
            PackageManager.PERMISSION_GRANTED &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_CONTACTS) ==
            PackageManager.PERMISSION_GRANTED

    fun isAllFilesStorageGranted(context: Context): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            ContextCompat.checkSelfPermission(context, Manifest.permission.READ_EXTERNAL_STORAGE) ==
                PackageManager.PERMISSION_GRANTED &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
                PackageManager.PERMISSION_GRANTED
        }

    fun isPrivilegedReady(context: Context): Boolean =
        PrivilegedRuntime.get(context).isReady()

    /** Computes `health.data.storageAccess` (`"none" | "scoped" | "all_files" | "privileged"`). */
    fun resolveStorageAccessTier(context: Context, privilegedReady: Boolean = isPrivilegedReady(context)): String {
        if (privilegedReady) return "privileged"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            return if (Environment.isExternalStorageManager()) "all_files" else "scoped"
        }
        val readOk = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.READ_EXTERNAL_STORAGE,
        ) == PackageManager.PERMISSION_GRANTED
        val writeOk = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.WRITE_EXTERNAL_STORAGE,
        ) == PackageManager.PERMISSION_GRANTED
        return when {
            readOk && writeOk -> "all_files"
            readOk -> "scoped"
            else -> "none"
        }
    }

    fun openAppInfoIntent(context: Context): Intent =
        Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.fromParts("package", context.packageName, null),
        )

    fun openManageAllFilesIntent(context: Context): Intent {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            return Intent(
                Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                Uri.fromParts("package", context.packageName, null),
            )
        }
        return openAppInfoIntent(context)
    }

    fun openFallbackManageAllFilesIntent(): Intent =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
        } else {
            Intent(Settings.ACTION_SETTINGS)
        }

    fun openPrivilegedSetupIntent(context: Context): Intent =
        Intent(context, PrivilegedSetupActivity::class.java)
}
