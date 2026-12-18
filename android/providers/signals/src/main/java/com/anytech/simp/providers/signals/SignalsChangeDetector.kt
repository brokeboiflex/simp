package com.anytech.simp.providers.signals

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import kotlin.math.abs

/** Pure, JUnit-testable change detection and throttling for `signals.status` events. */
class SignalsChangeDetector {
    data class SimSummary(
        val simNumber: Int,
        val carrierName: String?,
        val simState: String,
        val roaming: Boolean,
        val signalLevel: Int?,
    )

    data class SnapshotSummary(
        val batteryLevel: Int?,
        val charging: Boolean,
        val powerSaveMode: Boolean,
        val networkConnected: Boolean,
        val networkTransport: String,
        val sims: List<SimSummary>,
    ) {
        companion object {
            fun fromSnapshot(snapshot: JsonObject): SnapshotSummary {
                val battery = snapshot.get("battery")?.takeIf { it.isJsonObject }?.asJsonObject ?: JsonObject()
                val network = snapshot.get("network")?.takeIf { it.isJsonObject }?.asJsonObject ?: JsonObject()
                val simsArr = snapshot.get("sims")?.takeIf { it.isJsonArray }?.asJsonArray
                val sims = ArrayList<SimSummary>()
                if (simsArr != null) {
                    for (el in simsArr) {
                        if (!el.isJsonObject) continue
                        val sim = el.asJsonObject
                        sims.add(
                            SimSummary(
                                simNumber = intOrNull(sim.get("simNumber")) ?: 0,
                                carrierName = stringOrNull(sim.get("carrierName")),
                                simState = stringOrNull(sim.get("simState")) ?: "unknown",
                                roaming = boolOrDefault(sim.get("roaming"), false),
                                signalLevel = intOrNull(sim.get("signalLevel")),
                            ),
                        )
                    }
                }
                return SnapshotSummary(
                    batteryLevel = intOrNull(battery.get("level")),
                    charging = boolOrDefault(battery.get("charging"), false),
                    powerSaveMode = boolOrDefault(battery.get("powerSaveMode"), false),
                    networkConnected = boolOrDefault(network.get("connected"), false),
                    networkTransport = stringOrNull(network.get("transport")) ?: "none",
                    sims = sims,
                )
            }

            private fun intOrNull(el: JsonElement?): Int? =
                if (el != null && el.isJsonPrimitive && el.asJsonPrimitive.isNumber) el.asInt else null

            private fun stringOrNull(el: JsonElement?): String? =
                if (el != null && el.isJsonPrimitive && el.asJsonPrimitive.isString) el.asString else null

            private fun boolOrDefault(el: JsonElement?, defaultValue: Boolean): Boolean =
                if (el != null && el.isJsonPrimitive && el.asJsonPrimitive.isBoolean) el.asBoolean else defaultValue
        }
    }

    private var lastEmitted: SnapshotSummary? = null
    private var lastEmittedAt: Long = 0L

    fun reset() {
        lastEmitted = null
        lastEmittedAt = 0L
    }

    /** Evaluates [current] against the last emitted snapshot; updates internal state only when emitting. */
    fun checkAndRecord(nowMs: Long, current: SnapshotSummary): String? {
        val reason = evaluate(nowMs, lastEmitted, current, lastEmittedAt)
        if (reason != null) {
            lastEmitted = current
            lastEmittedAt = nowMs
        }
        return reason
    }

    companion object {
        const val BATTERY_STEP_PERCENT = 5
        const val LOW_BATTERY_THRESHOLD = 15
        const val BATTERY_THROTTLE_MS = 5_000L
        const val SIGNAL_THROTTLE_MS = 10_000L

        /**
         * Pure transition evaluator returning the emit reason (`"initial"`, `"battery"`, `"network"`, `"sim"`)
         * or `null` when unchanged or throttled.
         */
        fun evaluate(
            nowMs: Long,
            previous: SnapshotSummary?,
            current: SnapshotSummary,
            lastEmittedAt: Long,
        ): String? {
            if (previous == null) return "initial"

            // Immediate (unthrottled) transitions.
            if (previous.charging != current.charging || previous.powerSaveMode != current.powerSaveMode) {
                return "battery"
            }
            if (previous.networkConnected != current.networkConnected || previous.networkTransport != current.networkTransport) {
                return "network"
            }
            if (simStructureChanged(previous.sims, current.sims)) {
                return "sim"
            }

            val elapsedMs = nowMs - lastEmittedAt

            // Meaningful battery level change (|delta| >= 5% or entering/dropping inside <= 15%), throttled against jitter.
            if (batteryLevelChangedSignificantly(previous.batteryLevel, current.batteryLevel)) {
                if (elapsedMs < 0L || elapsedMs >= BATTERY_THROTTLE_MS) {
                    return "battery"
                }
            }

            // Signal-level change, throttled by 10 s against radio jitter.
            if (signalLevelChanged(previous.sims, current.sims)) {
                if (elapsedMs < 0L || elapsedMs >= SIGNAL_THROTTLE_MS) {
                    return "sim"
                }
            }

            return null
        }

        private fun simStructureChanged(prev: List<SimSummary>, curr: List<SimSummary>): Boolean {
            if (prev.size != curr.size) return true
            for (i in prev.indices) {
                val a = prev[i]
                val b = curr[i]
                if (a.simNumber != b.simNumber ||
                    a.carrierName != b.carrierName ||
                    a.simState != b.simState ||
                    a.roaming != b.roaming
                ) {
                    return true
                }
            }
            return false
        }

        private fun signalLevelChanged(prev: List<SimSummary>, curr: List<SimSummary>): Boolean {
            if (prev.size != curr.size) return true
            for (i in prev.indices) {
                if (prev[i].signalLevel != curr[i].signalLevel) return true
            }
            return false
        }

        private fun batteryLevelChangedSignificantly(prev: Int?, curr: Int?): Boolean {
            if (prev == curr) return false
            if (prev == null || curr == null) return true
            if (abs(curr - prev) >= BATTERY_STEP_PERCENT) return true
            return curr <= LOW_BATTERY_THRESHOLD && (prev > LOW_BATTERY_THRESHOLD || curr < prev)
        }
    }
}
