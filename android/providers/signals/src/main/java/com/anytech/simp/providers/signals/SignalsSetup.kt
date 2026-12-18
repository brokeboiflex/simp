package com.anytech.simp.providers.signals

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build

/** Runtime permission checks for signals; explicit local consent is mandatory and never granted silently. */
internal object SignalsSetup {
    val phonePermissions: Array<String> =
        if (Build.VERSION.SDK_INT >= 26) {
            arrayOf(Manifest.permission.READ_PHONE_STATE, Manifest.permission.READ_PHONE_NUMBERS)
        } else {
            arrayOf(Manifest.permission.READ_PHONE_STATE)
        }

    fun hasPhoneState(context: Context): Boolean =
        context.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED

    fun hasPhoneNumbers(context: Context): Boolean =
        Build.VERSION.SDK_INT < 26 ||
            context.checkSelfPermission(Manifest.permission.READ_PHONE_NUMBERS) == PackageManager.PERMISSION_GRANTED

    fun hasPhonePermissions(context: Context): Boolean =
        phonePermissions.all { context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    fun hasCallLogPermission(context: Context): Boolean =
        context.checkSelfPermission(Manifest.permission.READ_CALL_LOG) == PackageManager.PERMISSION_GRANTED

    fun hasSmsLogPermission(context: Context): Boolean =
        context.checkSelfPermission(Manifest.permission.READ_SMS) == PackageManager.PERMISSION_GRANTED

    fun hasWifiStatePermission(context: Context): Boolean =
        context.checkSelfPermission(Manifest.permission.ACCESS_WIFI_STATE) == PackageManager.PERMISSION_GRANTED
}
