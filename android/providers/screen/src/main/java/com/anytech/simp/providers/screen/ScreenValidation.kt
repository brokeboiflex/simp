package com.anytech.simp.providers.screen

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import java.math.BigDecimal

/** Strict parameter and event-shape validation mirroring `spec/modules/screen/README.md`. */
internal object ScreenValidation {
    private val SESSION_ID_REGEX = Regex("^[A-Za-z0-9_-]{8,64}$")
    private val ALLOWED_CODECS = setOf("h264", "h265")
    private val ALLOWED_SESSION_STATES = setOf("active", "ended", "failed")
    private val START_KEYS = setOf(
        "sessionId",
        "codec",
        "maxSize",
        "maxFps",
        "bitRate",
        "control",
        "wake",
    )
    private val STOP_KEYS = setOf("sessionId")

    const val DEFAULT_CODEC = "h264"
    const val DEFAULT_MAX_SIZE = 1280
    const val DEFAULT_MAX_FPS = 30
    const val DEFAULT_BIT_RATE = 4_000_000
    const val DEFAULT_CONTROL = true
    const val DEFAULT_WAKE = true

    const val MIN_MAX_SIZE = 240
    const val MAX_MAX_SIZE = 4096
    const val MIN_MAX_FPS = 1
    const val MAX_MAX_FPS = 120
    const val MIN_BIT_RATE = 100_000
    const val MAX_BIT_RATE = 50_000_000
    const val MAX_REASON_LENGTH = 512

    fun isValidSessionId(value: String?): Boolean =
        value != null && SESSION_ID_REGEX.matches(value)

    fun parseStart(params: JsonObject): ScreenStartParams {
        rejectUnknownAndNull(params, START_KEYS)
        val sessionId = requiredString(params, "sessionId")
        validateSessionId(sessionId)
        val codec = optionalString(params, "codec") ?: DEFAULT_CODEC
        require(codec in ALLOWED_CODECS) { "codec must be h264 or h265" }
        val maxSize = optionalInt(params, "maxSize", MIN_MAX_SIZE, MAX_MAX_SIZE) ?: DEFAULT_MAX_SIZE
        val maxFps = optionalInt(params, "maxFps", MIN_MAX_FPS, MAX_MAX_FPS) ?: DEFAULT_MAX_FPS
        val bitRate = optionalInt(params, "bitRate", MIN_BIT_RATE, MAX_BIT_RATE) ?: DEFAULT_BIT_RATE
        val control = optionalBoolean(params, "control") ?: DEFAULT_CONTROL
        val wake = optionalBoolean(params, "wake") ?: DEFAULT_WAKE
        return ScreenStartParams(
            sessionId = sessionId,
            codec = codec,
            maxSize = maxSize,
            maxFps = maxFps,
            bitRate = bitRate,
            control = control,
            wake = wake,
        )
    }

    fun parseStop(params: JsonObject): ScreenStopParams {
        rejectUnknownAndNull(params, STOP_KEYS)
        val sessionId = requiredString(params, "sessionId")
        validateSessionId(sessionId)
        return ScreenStopParams(sessionId = sessionId)
    }

    /**
     * Normalizes an arbitrary error/reason string into a valid `screen.session.reason`
     * (`1..512` UTF-16 code units, no CR, LF, NUL, or dangling surrogates), or `null` if blank.
     */
    fun sanitizeReason(raw: String?): String? {
        if (raw == null) return null
        val sb = StringBuilder(minOf(raw.length, MAX_REASON_LENGTH + 16))
        var prevSpace = false
        var i = 0
        while (i < raw.length) {
            val ch = raw[i]
            if (ch == '\r' || ch == '\n' || ch == '\u0000' || ch == '\t' || ch == ' ') {
                if (!prevSpace && sb.isNotEmpty()) {
                    sb.append(' ')
                    prevSpace = true
                }
                i++
            } else if (ch.isHighSurrogate()) {
                if (i + 1 < raw.length && raw[i + 1].isLowSurrogate()) {
                    sb.append(ch)
                    sb.append(raw[i + 1])
                    prevSpace = false
                    i += 2
                } else {
                    i++
                }
            } else if (ch.isLowSurrogate()) {
                i++
            } else {
                sb.append(ch)
                prevSpace = false
                i++
            }
        }
        val trimmed = sb.toString().trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.length <= MAX_REASON_LENGTH) return trimmed
        var cut = MAX_REASON_LENGTH
        if (trimmed[cut - 1].isHighSurrogate()) {
            cut--
        }
        return trimmed.substring(0, cut).trimEnd().takeIf { it.isNotEmpty() }
    }

    /**
     * Builds a `screen.session` event payload strictly conforming to `spec/modules/screen/README.md`
     * (never emitting `JsonNull` or out-of-range fields).
     */
    fun buildSessionEventData(
        sessionId: String,
        state: String,
        codec: String? = null,
        width: Int? = null,
        height: Int? = null,
        control: Boolean? = null,
        reason: String? = null,
    ): JsonObject {
        validateSessionId(sessionId)
        require(state in ALLOWED_SESSION_STATES) { "Invalid screen.session state: $state" }
        return JsonObject().apply {
            addProperty("sessionId", sessionId)
            addProperty("state", state)
            if (codec != null && codec in ALLOWED_CODECS) {
                addProperty("codec", codec)
            }
            if (width != null && width in 1..8192) {
                addProperty("width", width)
            }
            if (height != null && height in 1..8192) {
                addProperty("height", height)
            }
            if (control != null) {
                addProperty("control", control)
            }
            sanitizeReason(reason)?.let { clean ->
                addProperty("reason", clean)
            }
        }
    }

    private fun validateSessionId(value: String) {
        require(SESSION_ID_REGEX.matches(value)) {
            "sessionId must match ^[A-Za-z0-9_-]{8,64}$"
        }
    }

    private fun rejectUnknownAndNull(obj: JsonObject, allowed: Set<String>) {
        for ((key, value) in obj.entrySet()) {
            require(key in allowed) { "Unknown parameter: $key" }
            require(value != null && !value.isJsonNull) { "Parameter $key cannot be null" }
        }
    }

    private fun optionalString(obj: JsonObject, key: String): String? {
        val el = obj.get(key) ?: return null
        require(el.isJsonPrimitive && el.asJsonPrimitive.isString) { "$key must be a string" }
        return el.asString
    }

    private fun requiredString(obj: JsonObject, key: String): String =
        optionalString(obj, key) ?: throw IllegalArgumentException("$key is required")

    private fun optionalBoolean(obj: JsonObject, key: String): Boolean? {
        val el = obj.get(key) ?: return null
        require(el.isJsonPrimitive && el.asJsonPrimitive.isBoolean) { "$key must be a boolean" }
        return el.asBoolean
    }

    private fun optionalInt(obj: JsonObject, key: String, min: Int, max: Int): Int? {
        val el = obj.get(key) ?: return null
        val value = exactInt(el, key)
        require(value in min..max) { "$key must be between $min and $max" }
        return value
    }

    private fun exactInt(el: JsonElement, key: String): Int {
        require(el.isJsonPrimitive && el.asJsonPrimitive.isNumber) { "$key must be an integer" }
        return try {
            val bd: BigDecimal = el.asBigDecimal
            require(bd.stripTrailingZeros().scale() <= 0) { "$key must be an integer" }
            bd.intValueExact()
        } catch (_: RuntimeException) {
            throw IllegalArgumentException("$key must be an integer")
        }
    }
}
