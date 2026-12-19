package com.anytech.simp.providers.screen

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.UserManager
import com.anytech.simp.privileged.PrivilegedRuntime
import com.anytech.simp.privileged.PrivilegedSetupActivity

/** Local consent helpers, privileged readiness checks, and setup intents for live screen streaming. */
internal object ScreenSetup {
    internal const val PREFS_NAME = "simp_screen"
    internal const val KEY_ENABLED = "enabled"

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

    fun userEnabled(context: Context): Boolean = ScreenEngine.get(context).enabled()

    fun setUserEnabled(context: Context, enabled: Boolean) {
        prefsOrNull(context)?.let { setUserEnabled(it, enabled) }
        ScreenEngine.get(context).setEnabled(enabled)
    }

    fun isPrivilegedReady(context: Context): Boolean =
        PrivilegedRuntime.get(context).isReady()

    fun openPrivilegedSetupIntent(context: Context): Intent =
        Intent(context, PrivilegedSetupActivity::class.java)
}
