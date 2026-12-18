package com.anytech.simp.providers.signals

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.os.StatFs
import android.os.SystemClock
import android.telecom.TelecomManager
import android.telephony.CellInfo
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import com.google.gson.JsonArray
import com.google.gson.JsonNull
import com.google.gson.JsonObject

/** Collects live device signals safely across API 24-36; denied permissions never crash. */
internal object SignalsCollector {
    data class SimMappings(
        val subIdToSimNumber: Map<Int, Int>,
        val iccIdToSubAndSlot: Map<String, Pair<Int, Int>>,
        val accountIdToSubAndSlot: Map<String, Pair<Int, Int>> = emptyMap(),
    ) {
        fun resolvePhoneAccountId(phoneAccountId: String?): Pair<Int?, Int?> {
            if (phoneAccountId.isNullOrBlank()) return null to null
            val trimmed = phoneAccountId.trim()
            val byHandle = accountIdToSubAndSlot[trimmed]
            if (byHandle != null) {
                return byHandle.second to byHandle.first
            }
            val asSubId = trimmed.toIntOrNull()
            if (asSubId != null) {
                val slot = subIdToSimNumber[asSubId]
                return slot to if (asSubId >= 0) asSubId else null
            }
            val normalized = trimmed.uppercase()
            val direct = iccIdToSubAndSlot[normalized]
                ?: iccIdToSubAndSlot[normalized.trimEnd('F')]
            if (direct != null) {
                return direct.second to direct.first
            }
            return null to null
        }

        fun simNumberForSubId(subId: Int?): Int? =
            if (subId != null) subIdToSimNumber[subId] else null
    }

    fun collect(context: Context): JsonObject {
        val phoneState = SignalsSetup.hasPhoneState(context)
        val callLog = SignalsSetup.hasCallLogPermission(context)
        val smsLog = SignalsSetup.hasSmsLogPermission(context)

        return JsonObject().apply {
            addProperty("collectedAt", System.currentTimeMillis().coerceAtLeast(0L))
            add("battery", collectBattery(context))
            add("network", collectNetwork(context))
            add("sims", if (phoneState) collectSims(context) else JsonArray())
            add("device", collectDevice(context))
            add(
                "permissions",
                JsonObject().apply {
                    addProperty("phoneState", phoneState)
                    addProperty("callLog", callLog)
                    addProperty("smsLog", smsLog)
                },
            )
        }
    }

    @SuppressLint("MissingPermission")
    fun resolveActiveSimMappings(context: Context): SimMappings {
        if (!SignalsSetup.hasPhoneState(context)) {
            return SimMappings(emptyMap(), emptyMap(), emptyMap())
        }
        val subToSlot = HashMap<Int, Int>()
        val iccToSubSlot = HashMap<String, Pair<Int, Int>>()
        val accountToSubSlot = HashMap<String, Pair<Int, Int>>()
        try {
            val sm = context.getSystemService(SubscriptionManager::class.java)
            val infos = sm?.activeSubscriptionInfoList.orEmpty()
            for (info in infos) {
                val simNumber = info.simSlotIndex + 1
                if (simNumber !in 1..8) continue
                val subId = info.subscriptionId
                subToSlot[subId] = simNumber
                val icc = try {
                    info.iccId?.trim()?.uppercase()
                } catch (_: SecurityException) {
                    null
                } catch (_: Exception) {
                    null
                }
                if (!icc.isNullOrEmpty()) {
                    iccToSubSlot[icc] = subId to simNumber
                    val stripped = icc.trimEnd('F')
                    if (stripped.isNotEmpty()) iccToSubSlot[stripped] = subId to simNumber
                }
            }
            if (Build.VERSION.SDK_INT >= 30 && subToSlot.isNotEmpty()) {
                val telecom = context.getSystemService(TelecomManager::class.java)
                val tm = context.getSystemService(TelephonyManager::class.java)
                for (handle in telecom?.callCapablePhoneAccounts.orEmpty()) {
                    val handleId = handle.id?.trim() ?: continue
                    val subId = try {
                        tm?.createForPhoneAccountHandle(handle)?.subscriptionId
                    } catch (_: SecurityException) {
                        null
                    } catch (_: Exception) {
                        null
                    }
                    if (subId != null) {
                        val slot = subToSlot[subId]
                        if (slot != null) accountToSubSlot[handleId] = subId to slot
                    }
                }
            }
        } catch (_: SecurityException) {
            // Permission revoked concurrently; return empty mapping safely.
        } catch (_: Exception) {
            // Ignore vendor subscription anomalies.
        }
        return SimMappings(subToSlot, iccToSubSlot, accountToSubSlot)
    }

    private fun collectBattery(context: Context): JsonObject {
        val intent = try {
            context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        } catch (_: Exception) {
            null
        }
        val rawLevel = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val rawScale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val level = StatusModels.computeBatteryLevel(rawLevel, rawScale)

        val rawStatus = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN)
            ?: BatteryManager.BATTERY_STATUS_UNKNOWN
        val status = StatusModels.mapBatteryStatus(rawStatus)

        val rawPlugged = if (intent != null) intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) else -1
        val chargeType = StatusModels.mapBatteryPlugged(rawPlugged)
        val charging = StatusModels.isCharging(status, chargeType)

        val rawHealth = intent?.getIntExtra(BatteryManager.EXTRA_HEALTH, BatteryManager.BATTERY_HEALTH_UNKNOWN)
            ?: BatteryManager.BATTERY_HEALTH_UNKNOWN
        val health = StatusModels.mapBatteryHealth(rawHealth)

        val rawTemp = intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE) ?: Int.MIN_VALUE
        val temperatureC = StatusModels.computeTemperatureC(rawTemp)

        val rawVoltage = intent?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, -1) ?: -1
        val voltageMv = StatusModels.computeVoltageMv(rawVoltage)

        val powerSaveMode = try {
            context.getSystemService(PowerManager::class.java)?.isPowerSaveMode == true
        } catch (_: Exception) {
            false
        }

        return JsonObject().apply {
            addNullableInt("level", level)
            addProperty("charging", charging)
            addProperty("chargeType", chargeType)
            addProperty("status", status)
            addProperty("health", health)
            addNullableDouble("temperatureC", temperatureC)
            addNullableInt("voltageMv", voltageMv)
            addProperty("powerSaveMode", powerSaveMode)
        }
    }

    @SuppressLint("MissingPermission")
    private fun collectNetwork(context: Context): JsonObject {
        var connected = false
        var transport = "none"
        var validated = false
        var metered = false
        var wifiRssiDbm: Int? = null

        try {
            val cm = context.getSystemService(ConnectivityManager::class.java)
            val active = cm?.activeNetwork
            val caps = if (active != null) cm.getNetworkCapabilities(active) else null
            if (caps != null) {
                connected = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                metered = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
                transport = when {
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "vpn"
                    else -> "other"
                }
                if (transport == "wifi") {
                    wifiRssiDbm = readWifiRssi(context, caps)
                }
            }
        } catch (_: SecurityException) {
            // Leave safe defaults if network state is restricted.
        } catch (_: Exception) {
            // Leave safe defaults on vendor failures.
        }

        return JsonObject().apply {
            addProperty("connected", connected)
            addProperty("transport", transport)
            addProperty("validated", validated)
            addProperty("metered", metered)
            addNullableInt("wifiRssiDbm", wifiRssiDbm)
        }
    }

    @SuppressLint("MissingPermission")
    private fun readWifiRssi(context: Context, caps: NetworkCapabilities): Int? {
        var rssi: Int? = null
        if (Build.VERSION.SDK_INT >= 29) {
            try {
                val info = caps.transportInfo as? WifiInfo
                if (info != null) rssi = info.rssi
            } catch (_: Exception) {
                // Fall through to WifiManager below.
            }
        }
        if ((rssi == null || rssi <= -127 || rssi > 0) && SignalsSetup.hasWifiStatePermission(context)) {
            try {
                val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                @Suppress("DEPRECATION")
                val info = wm?.connectionInfo
                if (info != null) rssi = info.rssi
            } catch (_: SecurityException) {
                rssi = null
            } catch (_: Exception) {
                rssi = null
            }
        }
        return if (rssi != null && rssi > -127 && rssi <= 0) rssi else null
    }

    @SuppressLint("MissingPermission")
    private fun collectSims(context: Context): JsonArray {
        val result = JsonArray()
        if (!SignalsSetup.hasPhoneState(context)) return result

        try {
            val sm = context.getSystemService(SubscriptionManager::class.java) ?: return result
            val tm = context.getSystemService(TelephonyManager::class.java)
            val infos = sm.activeSubscriptionInfoList?.sortedBy { it.simSlotIndex } ?: return result

            val defaultVoiceSub = SubscriptionManager.getDefaultVoiceSubscriptionId()
            val defaultSmsSub = SubscriptionManager.getDefaultSmsSubscriptionId()
            val defaultDataSub = SubscriptionManager.getDefaultDataSubscriptionId()

            for (info in infos) {
                val slotIndex = info.simSlotIndex
                val simNumber = slotIndex + 1
                if (simNumber !in 1..8) continue
                val subId = info.subscriptionId
                val perSubTm = try {
                    tm?.createForSubscriptionId(subId)
                } catch (_: Exception) {
                    null
                } ?: tm

                val carrierName = info.carrierName?.toString()?.takeIf { it.isNotBlank() }
                val displayName = info.displayName?.toString()?.takeIf { it.isNotBlank() }
                val countryIso = info.countryIso?.takeIf { it.isNotBlank() }

                val mcc = if (Build.VERSION.SDK_INT >= 29) {
                    info.mccString?.takeIf { it.isNotBlank() }
                } else {
                    @Suppress("DEPRECATION")
                    info.mcc.takeIf { it in 1..999 }?.toString()
                }
                val mnc = if (Build.VERSION.SDK_INT >= 29) {
                    info.mncString?.takeIf { it.isNotBlank() }
                } else {
                    @Suppress("DEPRECATION")
                    info.mnc.takeIf { it in 0..999 && info.mcc in 1..999 }?.toString()
                }

                val number = try {
                    if (Build.VERSION.SDK_INT >= 33) {
                        if (SignalsSetup.hasPhoneNumbers(context)) {
                            sm.getPhoneNumber(subId).takeIf { it.isNotBlank() }
                        } else {
                            null
                        }
                    } else {
                        @Suppress("DEPRECATION")
                        info.number?.takeIf { it.isNotBlank() }
                    }
                } catch (_: SecurityException) {
                    null
                } catch (_: Exception) {
                    null
                }

                val isEmbedded = if (Build.VERSION.SDK_INT >= 28) info.isEmbedded else false
                val roaming = try {
                    perSubTm?.isNetworkRoaming == true
                } catch (_: SecurityException) {
                    false
                } catch (_: Exception) {
                    false
                }

                val dataEnabled: Boolean? = if (Build.VERSION.SDK_INT >= 26) {
                    try {
                        perSubTm?.isDataEnabled
                    } catch (_: SecurityException) {
                        null
                    } catch (_: Exception) {
                        null
                    }
                } else {
                    null
                }

                val rawSimState = try {
                    if (Build.VERSION.SDK_INT >= 26) {
                        tm?.getSimState(slotIndex) ?: TelephonyManager.SIM_STATE_UNKNOWN
                    } else {
                        tm?.simState ?: TelephonyManager.SIM_STATE_UNKNOWN
                    }
                } catch (_: SecurityException) {
                    TelephonyManager.SIM_STATE_UNKNOWN
                } catch (_: Exception) {
                    TelephonyManager.SIM_STATE_UNKNOWN
                }
                val simState = StatusModels.mapSimState(rawSimState)

                val rawDataNetType = try {
                    perSubTm?.dataNetworkType ?: TelephonyManager.NETWORK_TYPE_UNKNOWN
                } catch (_: SecurityException) {
                    TelephonyManager.NETWORK_TYPE_UNKNOWN
                } catch (_: Exception) {
                    TelephonyManager.NETWORK_TYPE_UNKNOWN
                }
                val effectiveNetType = if (rawDataNetType == TelephonyManager.NETWORK_TYPE_UNKNOWN) {
                    try {
                        @Suppress("DEPRECATION")
                        perSubTm?.networkType ?: TelephonyManager.NETWORK_TYPE_UNKNOWN
                    } catch (_: SecurityException) {
                        TelephonyManager.NETWORK_TYPE_UNKNOWN
                    } catch (_: Exception) {
                        TelephonyManager.NETWORK_TYPE_UNKNOWN
                    }
                } else {
                    rawDataNetType
                }
                val networkType = StatusModels.mapNetworkType(effectiveNetType)

                var signalLevel: Int? = null
                var signalDbm: Int? = null
                if (Build.VERSION.SDK_INT >= 28) {
                    try {
                        val ss = perSubTm?.signalStrength
                        if (ss != null) {
                            val lvl = ss.level
                            if (lvl in 0..4) signalLevel = lvl
                            if (Build.VERSION.SDK_INT >= 29) {
                                for (cell in ss.cellSignalStrengths) {
                                    if (signalLevel == null && cell.level in 0..4) {
                                        signalLevel = cell.level
                                    }
                                    val dbm = cell.dbm
                                    if (dbm != CellInfo.UNAVAILABLE && dbm in -160..-1) {
                                        signalDbm = dbm
                                        break
                                    }
                                }
                            }
                        }
                    } catch (_: SecurityException) {
                        // Signal strength unavailable without permission.
                    } catch (_: Exception) {
                        // Ignore OEM signal anomalies.
                    }
                }

                val validSub = subId != SubscriptionManager.INVALID_SUBSCRIPTION_ID
                val simObj = JsonObject().apply {
                    addProperty("simNumber", simNumber)
                    addProperty("subscriptionId", subId)
                    addNullableString("carrierName", carrierName)
                    addNullableString("displayName", displayName)
                    addNullableString("countryIso", countryIso)
                    addNullableString("mcc", mcc)
                    addNullableString("mnc", mnc)
                    addNullableString("number", number)
                    addProperty("isEmbedded", isEmbedded)
                    addProperty("roaming", roaming)
                    addNullableBoolean("dataEnabled", dataEnabled)
                    addProperty("simState", simState)
                    addProperty("networkType", networkType)
                    addNullableInt("signalLevel", signalLevel)
                    addNullableInt("signalDbm", signalDbm)
                    addProperty("defaultVoice", validSub && subId == defaultVoiceSub)
                    addProperty("defaultSms", validSub && subId == defaultSmsSub)
                    addProperty("defaultData", validSub && subId == defaultDataSub)
                }
                result.add(simObj)
            }
        } catch (_: SecurityException) {
            return JsonArray()
        } catch (_: Exception) {
            return result
        }
        return result
    }

    private fun collectDevice(context: Context): JsonObject {
        val uptimeMs = SystemClock.elapsedRealtime().coerceAtLeast(0L)
        var storageFreeBytes = 0L
        var storageTotalBytes = 0L
        try {
            val stat = StatFs(Environment.getDataDirectory().path)
            storageFreeBytes = stat.availableBytes.coerceAtLeast(0L)
            storageTotalBytes = stat.totalBytes.coerceAtLeast(0L)
        } catch (_: Exception) {
            // Leave zero defaults on unexpected filesystem errors.
        }

        val memInfo = ActivityManager.MemoryInfo()
        try {
            context.getSystemService(ActivityManager::class.java)?.getMemoryInfo(memInfo)
        } catch (_: Exception) {
            // Leave default MemoryInfo.
        }

        return JsonObject().apply {
            addProperty("uptimeMs", uptimeMs)
            addProperty("storageFreeBytes", storageFreeBytes)
            addProperty("storageTotalBytes", storageTotalBytes)
            addProperty("memoryAvailBytes", memInfo.availMem.coerceAtLeast(0L))
            addProperty("memoryTotalBytes", memInfo.totalMem.coerceAtLeast(0L))
            addProperty("lowMemory", memInfo.lowMemory)
        }
    }

    private fun JsonObject.addNullableInt(key: String, value: Int?) {
        if (value != null) addProperty(key, value) else add(key, JsonNull.INSTANCE)
    }

    private fun JsonObject.addNullableDouble(key: String, value: Double?) {
        if (value != null) addProperty(key, value) else add(key, JsonNull.INSTANCE)
    }

    private fun JsonObject.addNullableBoolean(key: String, value: Boolean?) {
        if (value != null) addProperty(key, value) else add(key, JsonNull.INSTANCE)
    }

    private fun JsonObject.addNullableString(key: String, value: String?) {
        if (value != null) addProperty(key, value) else add(key, JsonNull.INSTANCE)
    }
}
