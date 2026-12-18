package com.anytech.simp.providers.signals

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import java.nio.charset.StandardCharsets

/** Pure Android constant mappers, event builder (<= 8 KiB wire limit), and compact health builder for signals. */
object StatusModels {
    const val MAX_EVENT_WIRE_BYTES = 8192

    // Android BatteryManager.BATTERY_STATUS_* constants
    const val BATTERY_STATUS_UNKNOWN = 1
    const val BATTERY_STATUS_CHARGING = 2
    const val BATTERY_STATUS_DISCHARGING = 3
    const val BATTERY_STATUS_NOT_CHARGING = 4
    const val BATTERY_STATUS_FULL = 5

    // Android BatteryManager.BATTERY_PLUGGED_* constants
    const val BATTERY_PLUGGED_NONE = 0
    const val BATTERY_PLUGGED_AC = 1
    const val BATTERY_PLUGGED_USB = 2
    const val BATTERY_PLUGGED_WIRELESS = 4

    // Android BatteryManager.BATTERY_HEALTH_* constants
    const val BATTERY_HEALTH_UNKNOWN = 1
    const val BATTERY_HEALTH_GOOD = 2
    const val BATTERY_HEALTH_OVERHEAT = 3
    const val BATTERY_HEALTH_DEAD = 4
    const val BATTERY_HEALTH_OVER_VOLTAGE = 5
    const val BATTERY_HEALTH_COLD = 7

    // Android TelephonyManager.SIM_STATE_* constants
    const val SIM_STATE_UNKNOWN = 0
    const val SIM_STATE_ABSENT = 1
    const val SIM_STATE_PIN_REQUIRED = 2
    const val SIM_STATE_PUK_REQUIRED = 3
    const val SIM_STATE_NETWORK_LOCKED = 4
    const val SIM_STATE_READY = 5
    const val SIM_STATE_NOT_READY = 6

    // Android TelephonyManager.NETWORK_TYPE_* constants
    const val NETWORK_TYPE_UNKNOWN = 0
    const val NETWORK_TYPE_GPRS = 1
    const val NETWORK_TYPE_EDGE = 2
    const val NETWORK_TYPE_UMTS = 3
    const val NETWORK_TYPE_CDMA = 4
    const val NETWORK_TYPE_EVDO_0 = 5
    const val NETWORK_TYPE_EVDO_A = 6
    const val NETWORK_TYPE_1xRTT = 7
    const val NETWORK_TYPE_HSDPA = 8
    const val NETWORK_TYPE_HSUPA = 9
    const val NETWORK_TYPE_HSPA = 10
    const val NETWORK_TYPE_EVDO_B = 12
    const val NETWORK_TYPE_LTE = 13
    const val NETWORK_TYPE_EHRPD = 14
    const val NETWORK_TYPE_HSPAP = 15
    const val NETWORK_TYPE_GSM = 16
    const val NETWORK_TYPE_TD_SCDMA = 17
    const val NETWORK_TYPE_IWLAN = 18
    const val NETWORK_TYPE_NR = 20

    val VALID_EVENT_REASONS = setOf("initial", "battery", "network", "sim", "periodic")

    private const val SAMPLE_EVENT_ID = "00000000-0000-0000-0000-000000000000"
    private val SIM_STRING_FIELDS = listOf("carrierName", "displayName", "number", "countryIso", "mcc", "mnc", "networkType")

    fun mapBatteryStatus(status: Int): String = when (status) {
        BATTERY_STATUS_CHARGING -> "charging"
        BATTERY_STATUS_DISCHARGING -> "discharging"
        BATTERY_STATUS_FULL -> "full"
        BATTERY_STATUS_NOT_CHARGING -> "not_charging"
        BATTERY_STATUS_UNKNOWN -> "unknown"
        else -> "unknown"
    }

    fun mapBatteryPlugged(plugged: Int): String = when (plugged) {
        BATTERY_PLUGGED_NONE -> "none"
        BATTERY_PLUGGED_AC -> "ac"
        BATTERY_PLUGGED_USB -> "usb"
        BATTERY_PLUGGED_WIRELESS -> "wireless"
        else -> "unknown"
    }

    fun mapBatteryHealth(health: Int): String = when (health) {
        BATTERY_HEALTH_GOOD -> "good"
        BATTERY_HEALTH_OVERHEAT -> "overheat"
        BATTERY_HEALTH_DEAD -> "dead"
        BATTERY_HEALTH_OVER_VOLTAGE -> "over_voltage"
        BATTERY_HEALTH_COLD -> "cold"
        else -> "unknown"
    }

    fun mapSimState(state: Int): String = when (state) {
        SIM_STATE_READY -> "ready"
        SIM_STATE_ABSENT -> "absent"
        SIM_STATE_PIN_REQUIRED -> "pin_required"
        SIM_STATE_PUK_REQUIRED -> "puk_required"
        SIM_STATE_NETWORK_LOCKED -> "network_locked"
        SIM_STATE_NOT_READY -> "not_ready"
        else -> "unknown"
    }

    fun mapNetworkType(networkType: Int): String = when (networkType) {
        NETWORK_TYPE_NR -> "5G"
        NETWORK_TYPE_LTE -> "LTE"
        NETWORK_TYPE_HSPAP, NETWORK_TYPE_HSPA, NETWORK_TYPE_HSDPA, NETWORK_TYPE_HSUPA -> "HSPA"
        NETWORK_TYPE_UMTS, NETWORK_TYPE_TD_SCDMA -> "UMTS"
        NETWORK_TYPE_EDGE -> "EDGE"
        NETWORK_TYPE_GPRS -> "GPRS"
        NETWORK_TYPE_CDMA, NETWORK_TYPE_1xRTT, NETWORK_TYPE_EVDO_0, NETWORK_TYPE_EVDO_A, NETWORK_TYPE_EVDO_B, NETWORK_TYPE_EHRPD -> "CDMA"
        NETWORK_TYPE_GSM -> "GSM"
        NETWORK_TYPE_IWLAN -> "IWLAN"
        else -> "UNKNOWN"
    }

    fun computeBatteryLevel(rawLevel: Int, rawScale: Int): Int? {
        if (rawLevel < 0 || rawScale <= 0) return null
        return ((rawLevel * 100) / rawScale).coerceIn(0, 100)
    }

    fun computeTemperatureC(rawTenthsC: Int): Double? {
        if (rawTenthsC == Int.MIN_VALUE) return null
        return Math.round(rawTenthsC.toDouble()) / 10.0
    }

    fun computeVoltageMv(rawVoltage: Int): Int? = if (rawVoltage > 0) rawVoltage else null

    fun isCharging(status: String, chargeType: String): Boolean =
        status == "charging" || (status == "full" && (chargeType == "ac" || chargeType == "usb" || chargeType == "wireless"))

    /** Serialized UTF-8 byte length of the full WebSocket event frame `{kind:"event", id, type:"signals.status", data}` (strictly >= HTTP body size). */
    fun eventWireBytes(data: JsonObject): Int {
        val wire = JsonObject().apply {
            addProperty("kind", "event")
            addProperty("id", SAMPLE_EVENT_ID)
            addProperty("type", "signals.status")
            add("data", data)
        }
        return wire.toString().toByteArray(StandardCharsets.UTF_8).size
    }

    /**
     * Builds exact `signals.status` event data `{ collectedAt, reason, battery, network, sims, device, permissions }`
     * and guarantees the full wire event frame stays `<= 8192` UTF-8 bytes.
     */
    fun buildStatusEvent(snapshot: JsonObject, reason: String): JsonObject {
        require(reason in VALID_EVENT_REASONS) { "Invalid signals.status reason: $reason" }
        val data = JsonObject().apply {
            val collectedAt = snapshot.get("collectedAt")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asLong
                ?: 0L
            addProperty("collectedAt", collectedAt.coerceAtLeast(0L))
            addProperty("reason", reason)
            add("battery", objectOrEmpty(snapshot, "battery").deepCopy())
            add("network", objectOrEmpty(snapshot, "network").deepCopy())
            add("sims", arrayOrEmpty(snapshot, "sims").deepCopy())
            if (snapshot.has("device") && snapshot.get("device").isJsonObject) {
                add("device", snapshot.getAsJsonObject("device").deepCopy())
            }
            if (snapshot.has("permissions") && snapshot.get("permissions").isJsonObject) {
                add("permissions", snapshot.getAsJsonObject("permissions").deepCopy())
            }
        }
        if (eventWireBytes(data) <= MAX_EVENT_WIRE_BYTES) return data

        // Step 1: cap SIM string fields to 64 chars.
        truncateSimStrings(data.getAsJsonArray("sims"), 64)
        if (eventWireBytes(data) <= MAX_EVENT_WIRE_BYTES) return data

        // Step 2: cap SIM strings to 32 chars and omit optional `device` block.
        truncateSimStrings(data.getAsJsonArray("sims"), 32)
        data.remove("device")
        if (eventWireBytes(data) <= MAX_EVENT_WIRE_BYTES) return data

        // Step 3: omit optional `permissions` block.
        data.remove("permissions")
        if (eventWireBytes(data) <= MAX_EVENT_WIRE_BYTES) return data

        // Step 4: compact SIM entries to summary fields.
        val compactSims = compactSimsArray(data.getAsJsonArray("sims"), 32)
        data.add("sims", compactSims)
        if (eventWireBytes(data) <= MAX_EVENT_WIRE_BYTES) return data

        // Step 5: trim extra SIM entries if a degenerate payload still exceeds 8 KiB.
        while (compactSims.size() > 0 && eventWireBytes(data) > MAX_EVENT_WIRE_BYTES) {
            compactSims.remove(compactSims.size() - 1)
        }
        return data
    }

    /**
     * Builds compact `health.signals` for `hello`/`heartbeat` frames, staying well under the 16 KiB combined health budget.
     */
    fun buildCompactHealth(enabled: Boolean, status: String, snapshot: JsonObject): JsonObject {
        val rawBattery = objectOrEmpty(snapshot, "battery")
        val rawNetwork = objectOrEmpty(snapshot, "network")
        val rawPerms = objectOrEmpty(snapshot, "permissions")
        val rawSims = arrayOrEmpty(snapshot, "sims")

        val battery = JsonObject().apply {
            copyField(rawBattery, this, "level", JsonNull.INSTANCE)
            copyField(rawBattery, this, "charging", false)
            copyField(rawBattery, this, "chargeType", "unknown")
            copyField(rawBattery, this, "temperatureC", JsonNull.INSTANCE)
            copyField(rawBattery, this, "health", "unknown")
            copyField(rawBattery, this, "powerSaveMode", false)
        }
        val network = JsonObject().apply {
            copyField(rawNetwork, this, "connected", false)
            copyField(rawNetwork, this, "transport", "none")
            copyField(rawNetwork, this, "validated", false)
            copyField(rawNetwork, this, "metered", false)
            copyField(rawNetwork, this, "wifiRssiDbm", JsonNull.INSTANCE)
        }
        val permissions = JsonObject().apply {
            copyField(rawPerms, this, "phoneState", false)
            copyField(rawPerms, this, "callLog", false)
            copyField(rawPerms, this, "smsLog", false)
        }
        val sims = compactSimsArray(rawSims, 64, maxEntries = 8)

        return JsonObject().apply {
            addProperty("enabled", enabled)
            addProperty("status", status)
            add("permissions", permissions)
            add("battery", battery)
            add("network", network)
            add("sims", sims)
        }
    }

    private fun truncateSimStrings(sims: JsonArray, maxLen: Int) {
        for (el in sims) {
            if (!el.isJsonObject) continue
            val sim = el.asJsonObject
            for (field in SIM_STRING_FIELDS) {
                val value = sim.get(field)
                if (value != null && value.isJsonPrimitive && value.asJsonPrimitive.isString) {
                    val (trimmed, changed) = LogQuery.truncateBody(value.asString, maxLen)
                    if (changed) sim.addProperty(field, trimmed)
                }
            }
        }
    }

    private fun compactSimsArray(rawSims: JsonArray, maxNameLen: Int, maxEntries: Int = Int.MAX_VALUE): JsonArray {
        val out = JsonArray()
        for (el in rawSims) {
            if (out.size() >= maxEntries) break
            if (!el.isJsonObject) continue
            val sim = el.asJsonObject
            out.add(JsonObject().apply {
                copyField(sim, this, "simNumber", 0)
                val carrier = sim.get("carrierName")
                if (carrier != null && carrier.isJsonPrimitive && carrier.asJsonPrimitive.isString) {
                    addProperty("carrierName", LogQuery.truncateBody(carrier.asString, maxNameLen).first)
                } else {
                    add("carrierName", JsonNull.INSTANCE)
                }
                copyField(sim, this, "simState", "unknown")
                copyField(sim, this, "networkType", "UNKNOWN")
                copyField(sim, this, "signalLevel", JsonNull.INSTANCE)
                copyField(sim, this, "signalDbm", JsonNull.INSTANCE)
                copyField(sim, this, "roaming", false)
            })
        }
        return out
    }

    private fun objectOrEmpty(parent: JsonObject, key: String): JsonObject =
        parent.get(key)?.takeIf { it.isJsonObject }?.asJsonObject ?: JsonObject()

    private fun arrayOrEmpty(parent: JsonObject, key: String): JsonArray =
        parent.get(key)?.takeIf { it.isJsonArray }?.asJsonArray ?: JsonArray()

    private fun copyField(src: JsonObject, dst: JsonObject, key: String, fallback: Any) {
        val value: JsonElement? = src.get(key)
        if (value != null && !value.isJsonNull) {
            dst.add(key, value.deepCopy())
        } else {
            when (fallback) {
                is JsonElement -> dst.add(key, fallback)
                is Boolean -> dst.addProperty(key, fallback)
                is Number -> dst.addProperty(key, fallback)
                is String -> dst.addProperty(key, fallback)
                else -> dst.add(key, JsonNull.INSTANCE)
            }
        }
    }
}
