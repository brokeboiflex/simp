package com.anytech.simp.privileged

import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.annotation.RequiresApi
import com.anytech.simp.privileged.adb.AdbMdns

/**
 * Android 11+ (`API 30+`) foreground Wireless-ADB pairing service.
 *
 * Watches local `_adb-tls-pairing._tcp` via [AdbMdns], surfaces an inline [RemoteInput]
 * 6-digit pairing code box in the notification shade while the user views Android's
 * Wireless Debugging dialog, pairs SIMP's [com.anytech.simp.privileged.adb.AdbKey], and
 * immediately spawns [SimpBrokerMain].
 *
 * Uses [ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE] on Android 14+ (`API 34+`) so
 * zero special-use foreground-service permission is required.
 */
@RequiresApi(Build.VERSION_CODES.R)
class WirelessAdbPairingService : Service() {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var adbMdns: AdbMdns? = null
    private var searching = false

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.simp_priv_notif_channel_name),
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = getString(R.string.simp_priv_notif_channel_desc)
            setSound(null, null)
            setShowBadge(false)
            setAllowBubbles(false)
        }
        nm?.createNotificationChannel(channel)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val notification: Notification? = when (intent?.action) {
            ACTION_START -> handleStartSearch()
            ACTION_REPLY -> {
                val rawCode = RemoteInput.getResultsFromIntent(intent)
                    ?.getCharSequence(REMOTE_INPUT_PAIRING_CODE)
                    ?.toString()
                    ?.trim()
                    .orEmpty()
                val host = intent.getStringExtra(EXTRA_PAIRING_HOST)?.takeIf { it.isNotBlank() } ?: "127.0.0.1"
                val port = intent.getIntExtra(EXTRA_PAIRING_PORT, -1)
                if (port in 1..65535) {
                    handleCodeReply(host, port, rawCode)
                } else {
                    handleStartSearch()
                }
            }
            ACTION_STOP -> {
                stopDiscovery()
                PrivilegedRuntime.get(applicationContext).updatePairingState(
                    PrivilegedRuntime.PairingState.IDLE,
                    endpoint = null,
                    message = null,
                )
                stopForegroundCompat(removeNotification = true)
                stopSelf()
                null
            }
            else -> return START_NOT_STICKY
        }

        if (notification != null) {
            promoteToForegroundOrNotify(notification)
        }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int) {
        handleForegroundTimeout()
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        handleForegroundTimeout()
    }

    private fun handleForegroundTimeout() {
        Log.i(TAG, "WirelessAdbPairingService reached shortService timeout; stopping cleanly")
        stopDiscovery()
        val msg = getString(R.string.simp_priv_notif_timeout_text)
        PrivilegedRuntime.get(applicationContext).updatePairingState(
            PrivilegedRuntime.PairingState.FAILED,
            endpoint = null,
            message = msg,
        )
        broadcastResult(success = false, message = msg)
        stopForegroundCompat(removeNotification = true)
        stopSelf()
    }

    override fun onDestroy() {
        stopDiscovery()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun handleStartSearch(): Notification {
        startDiscovery()
        PrivilegedRuntime.get(applicationContext).updatePairingState(
            PrivilegedRuntime.PairingState.SEARCHING,
            endpoint = null,
            message = getString(R.string.simp_priv_notif_searching_text),
        )
        return buildSearchingNotification()
    }

    private fun startDiscovery() {
        if (searching) return
        searching = true
        adbMdns = AdbMdns(this, AdbMdns.TLS_PAIRING) { host, port ->
            mainHandler.post { onPairingEndpointChanged(host, port) }
        }.also { it.start() }
    }

    private fun stopDiscovery() {
        if (!searching) return
        searching = false
        adbMdns?.stop()
        adbMdns = null
    }

    private fun onPairingEndpointChanged(host: String, port: Int) {
        if (!searching) return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val runtime = PrivilegedRuntime.get(applicationContext)

        if (port <= 0) {
            runtime.updatePairingState(
                PrivilegedRuntime.PairingState.SEARCHING,
                endpoint = null,
                message = getString(R.string.simp_priv_notif_searching_text),
            )
            nm.notify(NOTIFICATION_ID, buildSearchingNotification())
            return
        }

        Log.i(TAG, "Discovered Wireless-ADB pairing service at $host:$port")
        runtime.updatePairingState(
            PrivilegedRuntime.PairingState.ENDPOINT_FOUND,
            endpoint = host to port,
            message = getString(R.string.simp_priv_status_port_detected, port),
        )
        nm.notify(NOTIFICATION_ID, buildCodeInputNotification(host, port, errorHint = null))
    }

    private fun handleCodeReply(host: String, port: Int, code: String): Notification {
        if (!PAIRING_CODE_REGEX.matches(code)) {
            return buildCodeInputNotification(
                host = host,
                port = port,
                errorHint = getString(R.string.simp_priv_notif_invalid_code_format),
            )
        }

        stopDiscovery()
        val runtime = PrivilegedRuntime.get(applicationContext)
        runtime.pairManuallyAsync(host, port, code) { success, message ->
            onPairingFinished(success, message)
        }
        return buildWorkingNotification()
    }

    private fun onPairingFinished(success: Boolean, message: String) {
        stopDiscovery()
        stopForegroundCompat(removeNotification = false)
        broadcastResult(success, message)

        val nm = getSystemService(NotificationManager::class.java)
        val openSetupPending = PendingIntent.getActivity(
            this,
            REQ_OPEN_SETUP,
            Intent(this, PrivilegedSetupActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val title = if (success) {
            getString(R.string.simp_priv_notif_paired_title)
        } else {
            getString(R.string.simp_priv_notif_failed_title)
        }

        val builder = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(title)
            .setContentText(message)
            .setStyle(Notification.BigTextStyle().bigText(message))
            .setContentIntent(openSetupPending)
            .setAutoCancel(true)

        if (!success) {
            builder.addAction(buildRetryAction())
        }

        try {
            nm?.notify(NOTIFICATION_ID, builder.build())
        } catch (_: SecurityException) {
        }
        stopSelf()
    }

    private fun broadcastResult(success: Boolean, message: String) {
        val broadcast = Intent(ACTION_PAIRING_RESULT).apply {
            setPackage(packageName)
            putExtra(EXTRA_PAIRING_SUCCESS, success)
            putExtra(EXTRA_PAIRING_MESSAGE, message)
        }
        sendBroadcast(broadcast)
    }

    private fun promoteToForegroundOrNotify(notification: Notification) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE,
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "startForeground fallback to notify", t)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && t is ForegroundServiceStartNotAllowedException) {
                try {
                    getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, notification)
                } catch (_: SecurityException) {
                }
            }
        }
    }

    private fun stopForegroundCompat(removeNotification: Boolean) {
        try {
            stopForeground(if (removeNotification) STOP_FOREGROUND_REMOVE else STOP_FOREGROUND_DETACH)
        } catch (_: Throwable) {
        }
    }

    private fun buildSearchingNotification(): Notification {
        val text = getString(R.string.simp_priv_notif_searching_text)
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(getString(R.string.simp_priv_notif_searching_title))
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setOngoing(true)
            .addAction(buildStopAction())
            .build()
    }

    private fun buildCodeInputNotification(host: String, port: Int, errorHint: String?): Notification {
        val body = errorHint ?: getString(R.string.simp_priv_notif_found_text, port)
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(getString(R.string.simp_priv_notif_found_title))
            .setContentText(body)
            .setStyle(Notification.BigTextStyle().bigText(body))
            .setOngoing(true)
            .addAction(buildReplyAction(host, port))
            .addAction(buildStopAction())
            .build()
    }

    private fun buildWorkingNotification(): Notification =
        Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(getString(R.string.simp_priv_notif_working_title))
            .setContentText(getString(R.string.simp_priv_notif_working_text))
            .setOngoing(true)
            .build()

    private fun buildReplyAction(host: String, port: Int): Notification.Action {
        val remoteInput = RemoteInput.Builder(REMOTE_INPUT_PAIRING_CODE)
            .setLabel(getString(R.string.simp_priv_notif_code_hint))
            .build()

        val intent = Intent(this, WirelessAdbPairingService::class.java).apply {
            action = ACTION_REPLY
            putExtra(EXTRA_PAIRING_HOST, host)
            putExtra(EXTRA_PAIRING_PORT, port)
        }

        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val pendingIntent = PendingIntent.getForegroundService(this, REQ_REPLY, intent, flags)

        return Notification.Action.Builder(
            null,
            getString(R.string.simp_priv_notif_enter_code_action),
            pendingIntent,
        )
            .addRemoteInput(remoteInput)
            .build()
    }

    private fun buildStopAction(): Notification.Action {
        val pending = PendingIntent.getService(
            this,
            REQ_STOP,
            stopIntent(this),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Action.Builder(
            null,
            getString(R.string.simp_priv_notif_cancel_action),
            pending,
        ).build()
    }

    private fun buildRetryAction(): Notification.Action {
        val pending = PendingIntent.getForegroundService(
            this,
            REQ_RETRY,
            startIntent(this),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Action.Builder(
            null,
            getString(R.string.simp_priv_notif_retry_action),
            pending,
        ).build()
    }

    companion object {
        private const val TAG = "SIMP-AdbPairSvc"
        const val CHANNEL_ID = "simp_wireless_adb_pairing"
        const val NOTIFICATION_ID = 7201

        const val ACTION_START = "com.anytech.simp.privileged.action.PAIR_START"
        const val ACTION_STOP = "com.anytech.simp.privileged.action.PAIR_STOP"
        const val ACTION_REPLY = "com.anytech.simp.privileged.action.PAIR_REPLY"

        const val ACTION_PAIRING_RESULT = "com.anytech.simp.privileged.action.PAIRING_RESULT"
        const val EXTRA_PAIRING_SUCCESS = "extra_pairing_success"
        const val EXTRA_PAIRING_MESSAGE = "extra_pairing_message"

        // Distinct intent/RemoteInput keys (fixes upstream Shizuku's key collision).
        const val EXTRA_PAIRING_HOST = "extra_pairing_host"
        const val EXTRA_PAIRING_PORT = "extra_pairing_port"
        const val REMOTE_INPUT_PAIRING_CODE = "remote_input_pairing_code"

        private const val REQ_REPLY = 1
        private const val REQ_STOP = 2
        private const val REQ_RETRY = 3
        private const val REQ_OPEN_SETUP = 4

        private val PAIRING_CODE_REGEX = Regex("^\\d{6}$")

        @JvmStatic
        fun startIntent(context: Context): Intent =
            Intent(context, WirelessAdbPairingService::class.java).setAction(ACTION_START)

        @JvmStatic
        fun stopIntent(context: Context): Intent =
            Intent(context, WirelessAdbPairingService::class.java).setAction(ACTION_STOP)

        @JvmStatic
        fun start(context: Context) {
            val intent = startIntent(context)
            try {
                context.startForegroundService(intent)
            } catch (_: Throwable) {
                try {
                    context.startService(intent)
                } catch (_: Throwable) {
                }
            }
        }
    }
}
