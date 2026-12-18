package com.anytech.simp.providers.notifications

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.math.BigDecimal

/** Persisted notification mirroring filter settings (spec/modules/notifications/README.md). */
data class FilterConfig(
    val allowPackages: List<String> = emptyList(),
    val denyPackages: List<String> = emptyList(),
    val includeOngoing: Boolean = false,
    val maxTextLength: Int = NotificationFilter.DEFAULT_TEXT_LENGTH,
)

/** Validated query options for `notifications.list`. */
data class ListParams(
    val packageName: String? = null,
    val includeOngoing: Boolean = false,
    val limit: Int = NotificationFilter.DEFAULT_LIST_LIMIT,
)

/** Validated parameters for `notifications.action`. */
data class ActionParams(
    val key: String,
    val actionIndex: Int,
    val replyText: String? = null,
)

/** Pure validation, serialization, and package/ongoing filtering rules for notifications. */
object NotificationFilter {
    val PACKAGE_PATTERN = Regex("^[a-zA-Z0-9._-]{1,256}$")
    const val MAX_PACKAGES = 100
    const val MIN_TEXT_LENGTH = 64
    const val MAX_TEXT_LENGTH = 2000
    const val DEFAULT_TEXT_LENGTH = 500
    const val DEFAULT_LIST_LIMIT = 50
    const val MAX_LIST_LIMIT = 100
    const val MAX_KEY_LENGTH = 512
    const val MAX_ACTION_INDEX = 19
    const val MAX_REPLY_TEXT_LENGTH = 2000

    private val CONFIGURE_KEYS = setOf("allowPackages", "denyPackages", "includeOngoing", "maxTextLength")
    private val LIST_KEYS = setOf("packageName", "includeOngoing", "limit")
    private val DISMISS_KEYS = setOf("key")
    private val ACTION_KEYS = setOf("key", "actionIndex", "replyText")

    fun isValidPackageName(value: String?): Boolean =
        value != null && PACKAGE_PATTERN.matches(value)

    fun isValidKey(value: String?): Boolean =
        value != null &&
            value.isNotBlank() &&
            value.length <= MAX_KEY_LENGTH &&
            value.none { it == '\r' || it == '\n' || it == '\u0000' }

    fun validateAndMerge(current: FilterConfig, params: JsonObject): FilterConfig {
        require(params.size() > 0) { "notifications.configure requires at least one setting" }
        for (key in params.keySet()) {
            require(key in CONFIGURE_KEYS) { "Unknown notifications.configure parameter: $key" }
        }
        val allow = if (params.has("allowPackages")) {
            parsePackageList(params.get("allowPackages"), "allowPackages")
        } else {
            current.allowPackages
        }
        val deny = if (params.has("denyPackages")) {
            parsePackageList(params.get("denyPackages"), "denyPackages")
        } else {
            current.denyPackages
        }
        val ongoing = if (params.has("includeOngoing")) {
            parseExactBoolean(params.get("includeOngoing"), "includeOngoing")
        } else {
            current.includeOngoing
        }
        val maxLen = if (params.has("maxTextLength")) {
            parseExactInt(params.get("maxTextLength"), "maxTextLength", MIN_TEXT_LENGTH, MAX_TEXT_LENGTH)
        } else {
            current.maxTextLength
        }
        return FilterConfig(
            allowPackages = allow,
            denyPackages = deny,
            includeOngoing = ongoing,
            maxTextLength = maxLen,
        )
    }

    fun validateListParams(params: JsonObject): ListParams {
        for (key in params.keySet()) {
            require(key in LIST_KEYS) { "Unknown notifications.list parameter: $key" }
        }
        val packageName = if (params.has("packageName")) {
            val value = parseExactString(params.get("packageName"), "packageName")
            require(PACKAGE_PATTERN.matches(value)) { "Invalid packageName" }
            value
        } else {
            null
        }
        val includeOngoing = if (params.has("includeOngoing")) {
            parseExactBoolean(params.get("includeOngoing"), "includeOngoing")
        } else {
            false
        }
        val limit = if (params.has("limit")) {
            parseExactInt(params.get("limit"), "limit", 1, MAX_LIST_LIMIT)
        } else {
            DEFAULT_LIST_LIMIT
        }
        return ListParams(packageName = packageName, includeOngoing = includeOngoing, limit = limit)
    }

    fun validateDismissKey(params: JsonObject): String {
        for (key in params.keySet()) {
            require(key in DISMISS_KEYS) { "Unknown notifications.dismiss parameter: $key" }
        }
        require(params.has("key")) { "Invalid key" }
        val value = parseExactString(params.get("key"), "key")
        require(isValidKey(value)) { "Invalid key" }
        return value
    }

    fun validateActionParams(params: JsonObject): ActionParams {
        for (key in params.keySet()) {
            require(key in ACTION_KEYS) { "Unknown notifications.action parameter: $key" }
        }
        require(params.has("key")) { "Invalid key" }
        val key = parseExactString(params.get("key"), "key")
        require(isValidKey(key)) { "Invalid key" }
        require(params.has("actionIndex")) { "Invalid actionIndex" }
        val actionIndex = parseExactInt(params.get("actionIndex"), "actionIndex", 0, MAX_ACTION_INDEX)
        val replyText = if (params.has("replyText")) {
            val value = parseExactString(params.get("replyText"), "replyText")
            require(
                value.length in 1..MAX_REPLY_TEXT_LENGTH &&
                    value.isNotBlank() &&
                    value.trim().isNotEmpty() &&
                    !value.contains('\u0000'),
            ) { "Invalid replyText" }
            value
        } else {
            null
        }
        return ActionParams(key = key, actionIndex = actionIndex, replyText = replyText)
    }

    fun allowsPackage(selfPackage: String, packageName: String, config: FilterConfig): Boolean {
        if (packageName.isBlank() || packageName == selfPackage) return false
        if (!PACKAGE_PATTERN.matches(packageName)) return false
        if (packageName in config.denyPackages) return false
        if (config.allowPackages.isNotEmpty() && packageName !in config.allowPackages) return false
        return true
    }

    fun matchesNotification(
        selfPackage: String,
        packageName: String,
        ongoing: Boolean,
        config: FilterConfig,
        includeOngoingOverride: Boolean? = null,
    ): Boolean {
        if (!allowsPackage(selfPackage, packageName, config)) return false
        val allowOngoing = includeOngoingOverride ?: config.includeOngoing
        return !ongoing || allowOngoing
    }

    fun toJson(config: FilterConfig): JsonObject = JsonObject().apply {
        add("allowPackages", JsonArray().apply { config.allowPackages.forEach(::add) })
        add("denyPackages", JsonArray().apply { config.denyPackages.forEach(::add) })
        addProperty("includeOngoing", config.includeOngoing)
        addProperty("maxTextLength", config.maxTextLength)
    }

    fun fromJson(raw: String?): FilterConfig {
        if (raw.isNullOrBlank()) return FilterConfig()
        return try {
            val parsed = JsonParser.parseString(raw)
            if (!parsed.isJsonObject) return FilterConfig()
            val obj = parsed.asJsonObject
            val allow = parsePersistedPackages(obj.get("allowPackages"))
            val deny = parsePersistedPackages(obj.get("denyPackages"))
            val ongoing = obj.get("includeOngoing")
                ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean }
                ?.asBoolean ?: false
            val maxLen = obj.get("maxTextLength")?.let { el ->
                try {
                    parseExactInt(el, "maxTextLength", MIN_TEXT_LENGTH, MAX_TEXT_LENGTH)
                } catch (_: Exception) {
                    null
                }
            } ?: DEFAULT_TEXT_LENGTH
            FilterConfig(allowPackages = allow, denyPackages = deny, includeOngoing = ongoing, maxTextLength = maxLen)
        } catch (_: Exception) {
            FilterConfig()
        }
    }

    private fun parsePersistedPackages(el: JsonElement?): List<String> {
        if (el == null || !el.isJsonArray) return emptyList()
        val seen = LinkedHashSet<String>()
        for (item in el.asJsonArray) {
            if (seen.size >= MAX_PACKAGES) break
            if (item != null && item.isJsonPrimitive && item.asJsonPrimitive.isString) {
                val pkg = item.asString
                if (PACKAGE_PATTERN.matches(pkg)) seen.add(pkg)
            }
        }
        return seen.toList()
    }

    private fun parsePackageList(el: JsonElement?, name: String): List<String> {
        require(el != null && el.isJsonArray) { "Invalid $name" }
        val arr = el.asJsonArray
        require(arr.size() <= MAX_PACKAGES) { "$name exceeds maximum of $MAX_PACKAGES entries" }
        val seen = LinkedHashSet<String>(arr.size())
        for (item in arr) {
            val pkg = parseExactString(item, name)
            require(PACKAGE_PATTERN.matches(pkg)) { "Invalid package name in $name" }
            require(seen.add(pkg)) { "Duplicate package name in $name" }
        }
        return seen.toList()
    }

    private fun parseExactString(el: JsonElement?, name: String): String {
        require(el != null && el.isJsonPrimitive && el.asJsonPrimitive.isString) { "Invalid $name" }
        return el.asJsonPrimitive.asString
    }

    private fun parseExactBoolean(el: JsonElement?, name: String): Boolean {
        require(el != null && el.isJsonPrimitive && el.asJsonPrimitive.isBoolean) { "Invalid $name" }
        return el.asJsonPrimitive.asBoolean
    }

    private fun parseExactInt(el: JsonElement?, name: String, min: Int, max: Int): Int {
        require(el != null && el.isJsonPrimitive && el.asJsonPrimitive.isNumber) { "Invalid $name" }
        val num = el.asJsonPrimitive.asNumber
        val bd = try {
            when (num) {
                is Byte, is Short, is Int, is Long -> BigDecimal.valueOf(num.toLong())
                is BigDecimal -> num
                is Float -> {
                    require(num.isFinite()) { "Invalid $name" }
                    BigDecimal.valueOf(num.toDouble())
                }
                is Double -> {
                    require(num.isFinite()) { "Invalid $name" }
                    BigDecimal.valueOf(num)
                }
                else -> {
                    val raw = num.toString()
                    require(raw.length <= 32) { "Invalid $name" }
                    BigDecimal(raw)
                }
            }
        } catch (_: NumberFormatException) {
            throw IllegalArgumentException("Invalid $name")
        }
        require(bd.compareTo(BigDecimal.valueOf(min.toLong())) >= 0 && bd.compareTo(BigDecimal.valueOf(max.toLong())) <= 0) {
            "Invalid $name"
        }
        val intValue = try {
            bd.intValueExact()
        } catch (_: ArithmeticException) {
            throw IllegalArgumentException("Invalid $name")
        }
        return intValue
    }
}
