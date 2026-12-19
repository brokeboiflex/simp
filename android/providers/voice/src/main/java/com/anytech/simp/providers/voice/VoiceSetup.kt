package com.anytech.simp.providers.voice

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.telecom.TelecomManager
import com.anytech.simp.privileged.PrivilegedRuntime
import rikka.shizuku.Shizuku

/** The phone-side steps voice needs, shared by the setup screen and its entry on the main screen. */
internal object VoiceSetup {
    val permissions = arrayOf(
        Manifest.permission.CALL_PHONE,
        Manifest.permission.READ_PHONE_STATE,
        Manifest.permission.ANSWER_PHONE_CALLS,
        Manifest.permission.READ_PHONE_NUMBERS,
    )

    fun permissionsGranted(context: Context) =
        permissions.all { context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    fun isDialer(context: Context) =
        context.getSystemService(TelecomManager::class.java).defaultDialerPackage == context.packageName

    fun builtinBrokerRunning(context: Context) =
        PrivilegedRuntime.get(context).isBrokerConnected()

    fun shizukuRunning() = try {
        Shizuku.pingBinder()
    } catch (_: Throwable) {
        false
    }

    fun shizukuAllowed() = try {
        Shizuku.pingBinder() &&
            Shizuku.getVersion() >= 13 &&
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    } catch (_: Throwable) {
        false
    }

    fun privilegedReady(context: Context) = builtinBrokerRunning(context) || shizukuAllowed()

    fun complete(context: Context) = permissionsGranted(context) && isDialer(context) && privilegedReady(context)
}
