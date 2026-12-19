package com.anytech.simp.privileged

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle

/**
 * Receives SIMP's `uid 2000` [IPrivilegedBroker] binder from [SimpBrokerMain].
 *
 * Defense in depth:
 * 1. Manifest guards the provider with `android.permission.INTERACT_ACROSS_USERS_FULL`
 *    (signature/privileged permission held by `com.android.shell`, never third-party apps).
 * 2. Runtime verifies `Binder.getCallingUid()` is `2000` (`shell`) or `0` (`root`).
 * 3. Runtime verifies BOTH the 256-bit random launch token AND the current APK fingerprint
 *    in constant time (`MessageDigest.isEqual`).
 */
class PrivilegedBinderProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        if (method != METHOD_REGISTER_BROKER || extras == null) {
            return null
        }
        val callingUid = Binder.getCallingUid()
        if (callingUid != 2000 && callingUid != 0) {
            throw SecurityException("Rejected broker registration from uid=$callingUid")
        }
        val ctx = context?.applicationContext ?: return null
        val token = extras.getString(EXTRA_LAUNCH_TOKEN)
        val apkFingerprint = extras.getString(EXTRA_APK_FINGERPRINT)
        val rawBinder = extras.getBinder(EXTRA_BROKER_BINDER)
        if (token.isNullOrEmpty() || rawBinder == null || !rawBinder.pingBinder()) {
            return null
        }

        val runtime = PrivilegedRuntime.get(ctx)
        return when (runtime.acceptAuthenticatedBrokerBinder(token, apkFingerprint, rawBinder)) {
            PrivilegedRuntime.TokenCheckResult.ACCEPTED -> Bundle().apply {
                putBinder(EXTRA_APP_BINDER, APP_PROCESS_TOKEN)
            }
            PrivilegedRuntime.TokenCheckResult.SUPERSEDED -> Bundle().apply {
                putBoolean(EXTRA_SUPERSEDED, true)
            }
            PrivilegedRuntime.TokenCheckResult.REJECTED -> null
        }
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0

    companion object {
        const val METHOD_REGISTER_BROKER = "registerBroker"
        const val EXTRA_BROKER_BINDER = "broker_binder"
        const val EXTRA_LAUNCH_TOKEN = "launch_token"
        const val EXTRA_APK_FINGERPRINT = "apk_fingerprint"
        const val EXTRA_APP_BINDER = "app_binder"
        const val EXTRA_SUPERSEDED = "superseded"

        // Process-lifetime binder token so SimpBrokerMain detects app process exit via linkToDeath.
        private val APP_PROCESS_TOKEN = Binder()
    }
}
