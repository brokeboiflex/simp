package com.anytech.simp.providers.sms

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.telephony.SmsManager
import android.telephony.SubscriptionInfo
import android.telephony.SubscriptionManager
import androidx.core.content.ContextCompat

/**
 * Local-only manual SMS sender for SIMP's in-app Messages UI.
 * Deliberately decoupled from SMSHelper / InflightSmsTracker / SMSStatusReceiver so manual SMS
 * never triggers backend server sms-status PATCH calls. Because SIMP does not hold ROLE_SMS,
 * Android automatically writes sent messages into content://sms/sent.
 */
internal object LocalSmsSender {
    data class SimOption(val subId: Int, val slotIndex: Int, val label: String)

    fun hasSendSms(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.SEND_SMS) == PackageManager.PERMISSION_GRANTED

    fun activeSims(context: Context): List<SimOption> {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) {
            return emptyList()
        }
        return try {
            val mgr = context.getSystemService(SubscriptionManager::class.java)
            val list: List<SubscriptionInfo> = mgr?.activeSubscriptionInfoList.orEmpty()
            list.map { sub ->
                SimOption(
                    subId = sub.subscriptionId,
                    slotIndex = sub.simSlotIndex,
                    label = "SIM ${sub.simSlotIndex + 1}",
                )
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun send(context: Context, destination: String, body: String, subId: Int? = null): Result<Unit> {
        val number = destination.trim()
        val text = body.trim()
        if (number.isEmpty() || text.isEmpty()) return Result.failure(IllegalArgumentException("Recipient and message are required"))
        if (!hasSendSms(context)) return Result.failure(SecurityException("SEND_SMS permission is required"))

        return try {
            val manager = resolveSmsManager(context, subId)
            val parts = manager.divideMessage(text)
            if (parts != null && parts.size > 1) {
                manager.sendMultipartTextMessage(number, null, parts, null, null)
            } else {
                manager.sendTextMessage(number, null, text, null, null)
            }
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    @Suppress("DEPRECATION")
    private fun resolveSmsManager(context: Context, subId: Int?): SmsManager {
        if (subId != null && subId > 0) {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                context.getSystemService(SmsManager::class.java).createForSubscriptionId(subId)
            } else {
                SmsManager.getSmsManagerForSubscriptionId(subId)
            }
        }
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            context.getSystemService(SmsManager::class.java)
        } else {
            SmsManager.getDefault()
        }
    }
}
