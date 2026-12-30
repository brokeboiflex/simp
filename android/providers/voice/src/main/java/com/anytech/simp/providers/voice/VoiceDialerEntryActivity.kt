package com.anytech.simp.providers.voice

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import com.anytech.simp.core.AppTabContract

/**
 * Manifest entry point for ACTION_DIAL / ACTION_VIEW (tel:) / ACTION_CALL_BUTTON, scoped strictly
 * inside :providers:voice so feature-trimmed builds without voice never declare dialer intents.
 * Routes straight into the host app's MainActivity on the Calls tab with the Keypad sheet open.
 */
class VoiceDialerEntryActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val number = intent?.data?.schemeSpecificPart?.trim().orEmpty()
        val launch = packageManager.getLaunchIntentForPackage(packageName)
        if (launch != null) {
            launch.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            launch.putExtra(AppTabContract.EXTRA_OPEN_TAB, AppTabContract.TAB_CALLS)
            launch.putExtra(AppTabContract.EXTRA_OPEN_ACTION, AppTabContract.ACTION_DIAL)
            if (number.isNotEmpty()) {
                launch.putExtra(AppTabContract.EXTRA_OPEN_VALUE, number)
            }
            startActivity(launch)
        }
        finish()
        overridePendingTransition(0, 0)
    }
}
