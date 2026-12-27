package com.anytech.simp.providers.data

import android.annotation.SuppressLint
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import java.nio.charset.StandardCharsets

/**
 * Strict on-device validator for all 15 `data.*` commands (`spec/modules/data/README.md`),
 * matching `sdk/js/src/core/control.ts` 1:1.
 */
@SuppressLint("SdCardPath")
internal object DataValidation {
    const val MAX_STREAM_BYTES: Long = 536_870_912L // 512 MiB
    const val MAX_INNER_RESULT_BYTES: Int = 100 * 1024 // 100 KiB inner result budget

    val DATA_STREAM_ID_RE = Regex("^[A-Za-z0-9_-]{16,64}$")
    val DATA_APP_PACKAGE_RE = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+$")

    val PROTECTED_DELETE_ROOTS: Set<String> = setOf(
        "/",
        "/data",
        "/system",
        "/vendor",
        "/proc",
        "/sys",
        "/dev",
        "/storage",
        "/sdcard",
        "/storage/emulated",
        "/storage/emulated/0",
    )

    private val CONTACT_PHONE_TYPES = setOf("mobile", "home", "work", "main", "other")
    private val CONTACT_EMAIL_TYPES = setOf("home", "work", "other")
    private val FILE_PUSH_MODES = setOf("overwrite", "append", "create_new")

    private val CONTACTS_LIST_KEYS = setOf("query", "phone", "limit", "offset")
    private val CONTACTS_UPSERT_KEYS = setOf("lookupKey", "displayName", "phones", "emails", "organization", "note")
    private val CONTACT_PHONE_KEYS = setOf("number", "type", "label")
    private val CONTACT_EMAIL_KEYS = setOf("address", "type", "label")
    private val CONTACT_ORG_KEYS = setOf("company", "title")
    private val CONTACTS_DELETE_KEYS = setOf("lookupKey")
    private val CLIPBOARD_GET_KEYS = emptySet<String>()
    private val CLIPBOARD_SET_KEYS = setOf("text")
    private val FILES_LIST_KEYS = setOf("path", "limit", "offset")
    private val FILES_STAT_KEYS = setOf("path")
    private val FILES_MKDIR_KEYS = setOf("path", "parents")
    private val FILES_DELETE_KEYS = setOf("path", "recursive")
    private val FILES_PULL_KEYS = setOf("path", "streamId")
    private val FILES_PUSH_KEYS = setOf("path", "streamId", "mode", "parents")
    private val APPS_LIST_KEYS = setOf("includeSystem", "query", "limit", "offset")
    private val APPS_LAUNCH_KEYS = setOf("packageName")
    private val APPS_INSTALL_KEYS = setOf("streamId", "allowDowngrade", "grantRuntimePermissions")
    private val APPS_UNINSTALL_KEYS = setOf("packageName", "keepData")

    fun normalizePosixPath(rawPath: String): String {
        val segments = ArrayList<String>()
        for (part in rawPath.split('/')) {
            if (part.isEmpty() || part == ".") continue
            if (part == "..") {
                if (segments.isNotEmpty()) segments.removeAt(segments.lastIndex)
            } else {
                segments.add(part)
            }
        }
        return "/" + segments.joinToString("/")
    }

    fun utf8ByteLength(text: String): Int = text.toByteArray(StandardCharsets.UTF_8).size

    fun utf8ByteLength(json: JsonElement): Int = utf8ByteLength(json.toString())

    /**
     * Truncates [input] strictly on a Unicode scalar (code-point) boundary so its serialized
     * Gson JSON string body (`utf8ByteLength(JsonPrimitive(slice)) - 2`, accounting for 6-byte
     * `\u2028` / `\u2029` and control-character escapes) never exceeds [maxEscapedUtf8Bytes] and
     * never splits a UTF-16 surrogate pair.
     */
    fun truncateJsonStringOnCodePointBoundary(
        input: String,
        maxEscapedUtf8Bytes: Int,
    ): Pair<String, Boolean> {
        if (maxEscapedUtf8Bytes <= 0 || input.isEmpty()) {
            return "" to input.isNotEmpty()
        }
        var usedBytes = 0
        var endIndex = 0
        var truncated = false
        while (endIndex < input.length) {
            val cp = input.codePointAt(endIndex)
            val charCount = Character.charCount(cp)
            val cpJsonBytes = jsonEscapedCodePointUtf8Bytes(cp)
            if (usedBytes + cpJsonBytes > maxEscapedUtf8Bytes) {
                truncated = true
                break
            }
            usedBytes += cpJsonBytes
            endIndex += charCount
        }
        var candidate = if (endIndex == input.length) input else input.substring(0, endIndex)
        while (candidate.isNotEmpty() && utf8ByteLength(JsonPrimitive(candidate)) - 2 > maxEscapedUtf8Bytes) {
            val lastCpIndex = candidate.offsetByCodePoints(candidate.length, -1)
            candidate = candidate.substring(0, lastCpIndex)
            truncated = true
        }
        return candidate to truncated
    }

    private fun jsonEscapedCodePointUtf8Bytes(cp: Int): Int = when {
        cp == '"'.code || cp == '\\'.code || cp == '\b'.code ||
            cp == '\u000C'.code || cp == '\n'.code || cp == '\r'.code || cp == '\t'.code -> 2
        cp < 0x20 || cp == 0x2028 || cp == 0x2029 -> 6 // \u00XX, \u2028, \u2029 in Gson JsonWriter
        cp <= 0x7F -> 1
        cp <= 0x7FF -> 2
        cp <= 0xFFFF -> 3
        else -> 4
    }

    fun parse(type: String, params: JsonObject?): DataCommand {
        if (params == null) throw IllegalArgumentException("Missing command params")
        return when (type) {
            "data.contacts.list" -> parseContactsList(params)
            "data.contacts.upsert" -> parseContactsUpsert(params)
            "data.contacts.delete" -> parseContactsDelete(params)
            "data.clipboard.get" -> parseClipboardGet(params)
            "data.clipboard.set" -> parseClipboardSet(params)
            "data.files.list" -> parseFilesList(params)
            "data.files.stat" -> parseFilesStat(params)
            "data.files.mkdir" -> parseFilesMkdir(params)
            "data.files.delete" -> parseFilesDelete(params)
            "data.files.pull" -> parseFilesPull(params)
            "data.files.push" -> parseFilesPush(params)
            "data.apps.list" -> parseAppsList(params)
            "data.apps.launch" -> parseAppsLaunch(params)
            "data.apps.install" -> parseAppsInstall(params)
            "data.apps.uninstall" -> parseAppsUninstall(params)
            else -> throw IllegalArgumentException("Unsupported data command: $type")
        }
    }

    private fun parseContactsList(p: JsonObject): ContactsListCommand {
        allowedKeys(p, CONTACTS_LIST_KEYS, "data.contacts.list")
        val query = optionalNoNulString(p, "query", 1, 200)
        val phone = optionalNoNulString(p, "phone", 1, 64)
        val limit = optionalIntInRange(p, "limit", 1, 200, ContactsListCommand.DEFAULT_LIMIT)
        val offset = optionalIntInRange(p, "offset", 0, 10_000, 0)
        return ContactsListCommand(query = query, phone = phone, limit = limit, offset = offset)
    }

    private fun parseContactsUpsert(p: JsonObject): ContactsUpsertCommand {
        allowedKeys(p, CONTACTS_UPSERT_KEYS, "data.contacts.upsert")
        val lookupKey = optionalSingleLineNonBlank(p, "lookupKey", 1, 256)
        val displayName = requiredNoNulString(p, "displayName", 1, 200)
        if (displayName.trim().isEmpty()) {
            throw IllegalArgumentException("Invalid displayName")
        }

        val phones = if (p.has("phones")) {
            val arr = requireArray(p, "phones")
            if (arr.size() > 20) throw IllegalArgumentException("Invalid phones")
            val list = ArrayList<ContactPhoneInput>(arr.size())
            for (el in arr) {
                val obj = requireObject(el, "Invalid phone entry")
                allowedKeys(obj, CONTACT_PHONE_KEYS, "data.contacts.upsert phone")
                val number = requiredSingleLineNonBlank(obj, "number", 1, 64)
                val type = optionalEnum(obj, "type", CONTACT_PHONE_TYPES, "mobile")
                val label = optionalNoNulString(obj, "label", 1, 64)
                list.add(ContactPhoneInput(number = number, type = type, label = label))
            }
            list
        } else {
            null
        }

        val emails = if (p.has("emails")) {
            val arr = requireArray(p, "emails")
            if (arr.size() > 20) throw IllegalArgumentException("Invalid emails")
            val list = ArrayList<ContactEmailInput>(arr.size())
            for (el in arr) {
                val obj = requireObject(el, "Invalid email entry")
                allowedKeys(obj, CONTACT_EMAIL_KEYS, "data.contacts.upsert email")
                val address = requiredSingleLineNonBlank(obj, "address", 1, 254)
                val type = optionalEnum(obj, "type", CONTACT_EMAIL_TYPES, "other")
                val label = optionalNoNulString(obj, "label", 1, 64)
                list.add(ContactEmailInput(address = address, type = type, label = label))
            }
            list
        } else {
            null
        }

        val organization = if (p.has("organization")) {
            val obj = requireObject(p.get("organization"), "Invalid organization")
            allowedKeys(obj, CONTACT_ORG_KEYS, "data.contacts.upsert organization")
            val company = optionalNoNulString(obj, "company", 1, 200)
            val title = optionalNoNulString(obj, "title", 1, 200)
            ContactOrganizationInput(company = company, title = title)
        } else {
            null
        }

        val note = optionalNoNulString(p, "note", 0, 2000)
        return ContactsUpsertCommand(
            lookupKey = lookupKey,
            displayName = displayName,
            phones = phones,
            emails = emails,
            organization = organization,
            note = note,
        )
    }

    private fun parseContactsDelete(p: JsonObject): ContactsDeleteCommand {
        allowedKeys(p, CONTACTS_DELETE_KEYS, "data.contacts.delete")
        return ContactsDeleteCommand(lookupKey = requiredSingleLineNonBlank(p, "lookupKey", 1, 256))
    }

    private fun parseClipboardGet(p: JsonObject): ClipboardGetCommand {
        allowedKeys(p, CLIPBOARD_GET_KEYS, "data.clipboard.get")
        return ClipboardGetCommand
    }

    private fun parseClipboardSet(p: JsonObject): ClipboardSetCommand {
        allowedKeys(p, CLIPBOARD_SET_KEYS, "data.clipboard.set")
        return ClipboardSetCommand(text = requiredNoNulString(p, "text", 0, 32_000))
    }

    private fun parseFilesList(p: JsonObject): FilesListCommand {
        allowedKeys(p, FILES_LIST_KEYS, "data.files.list")
        return FilesListCommand(
            path = requiredDataPath(p, "path"),
            limit = optionalIntInRange(p, "limit", 1, 500, FilesListCommand.DEFAULT_LIMIT),
            offset = optionalIntInRange(p, "offset", 0, 50_000, 0),
        )
    }

    private fun parseFilesStat(p: JsonObject): FilesStatCommand {
        allowedKeys(p, FILES_STAT_KEYS, "data.files.stat")
        return FilesStatCommand(path = requiredDataPath(p, "path"))
    }

    private fun parseFilesMkdir(p: JsonObject): FilesMkdirCommand {
        allowedKeys(p, FILES_MKDIR_KEYS, "data.files.mkdir")
        return FilesMkdirCommand(
            path = requiredDataPath(p, "path"),
            parents = optionalBoolean(p, "parents", true),
        )
    }

    private fun parseFilesDelete(p: JsonObject): FilesDeleteCommand {
        allowedKeys(p, FILES_DELETE_KEYS, "data.files.delete")
        val path = requiredDataPath(p, "path")
        val recursive = optionalBoolean(p, "recursive", false)
        val normalized = normalizePosixPath(path)
        if (normalized == "/" || (recursive && PROTECTED_DELETE_ROOTS.contains(normalized))) {
            throw IllegalArgumentException("Refusing to delete protected root path")
        }
        return FilesDeleteCommand(path = path, recursive = recursive)
    }

    private fun parseFilesPull(p: JsonObject): FilesPullCommand {
        allowedKeys(p, FILES_PULL_KEYS, "data.files.pull")
        return FilesPullCommand(
            path = requiredDataPath(p, "path"),
            streamId = requiredStreamId(p, "streamId"),
        )
    }

    private fun parseFilesPush(p: JsonObject): FilesPushCommand {
        allowedKeys(p, FILES_PUSH_KEYS, "data.files.push")
        return FilesPushCommand(
            path = requiredDataPath(p, "path"),
            streamId = requiredStreamId(p, "streamId"),
            mode = optionalEnum(p, "mode", FILE_PUSH_MODES, "overwrite"),
            parents = optionalBoolean(p, "parents", true),
        )
    }

    private fun parseAppsList(p: JsonObject): AppsListCommand {
        allowedKeys(p, APPS_LIST_KEYS, "data.apps.list")
        return AppsListCommand(
            includeSystem = optionalBoolean(p, "includeSystem", false),
            query = optionalNoNulString(p, "query", 1, 200),
            limit = optionalIntInRange(p, "limit", 1, 500, AppsListCommand.DEFAULT_LIMIT),
            offset = optionalIntInRange(p, "offset", 0, 10_000, 0),
        )
    }

    private fun parseAppsLaunch(p: JsonObject): AppsLaunchCommand {
        allowedKeys(p, APPS_LAUNCH_KEYS, "data.apps.launch")
        return AppsLaunchCommand(packageName = requiredStrictPackageName(p, "packageName"))
    }

    private fun parseAppsInstall(p: JsonObject): AppsInstallCommand {
        allowedKeys(p, APPS_INSTALL_KEYS, "data.apps.install")
        return AppsInstallCommand(
            streamId = requiredStreamId(p, "streamId"),
            allowDowngrade = optionalBoolean(p, "allowDowngrade", false),
            grantRuntimePermissions = optionalBoolean(p, "grantRuntimePermissions", false),
        )
    }

    private fun parseAppsUninstall(p: JsonObject): AppsUninstallCommand {
        allowedKeys(p, APPS_UNINSTALL_KEYS, "data.apps.uninstall")
        return AppsUninstallCommand(
            packageName = requiredStrictPackageName(p, "packageName"),
            keepData = optionalBoolean(p, "keepData", false),
        )
    }

    private fun allowedKeys(obj: JsonObject, allowed: Set<String>, label: String) {
        for (key in obj.keySet()) {
            if (!allowed.contains(key)) {
                throw IllegalArgumentException("Unknown $label parameter: $key")
            }
        }
    }

    fun isWellFormedNoNul(value: String, minCodePoints: Int, maxCodePoints: Int): Boolean {
        if (value.length > maxCodePoints * 2) return false
        var codePoints = 0
        var i = 0
        while (i < value.length) {
            val ch = value[i]
            if (ch == '\u0000') return false
            if (ch.isHighSurrogate()) {
                if (i + 1 >= value.length || !value[i + 1].isLowSurrogate()) {
                    return false
                }
                i += 2
            } else if (ch.isLowSurrogate()) {
                return false
            } else {
                i += 1
            }
            codePoints++
            if (codePoints > maxCodePoints) return false
        }
        return codePoints >= minCodePoints
    }

    fun codePointCount(value: String): Int = value.codePointCount(0, value.length)

    private fun requireRawString(obj: JsonObject, key: String): String {
        val el = obj.get(key) ?: throw IllegalArgumentException("Invalid $key")
        if (!el.isJsonPrimitive || !el.asJsonPrimitive.isString) {
            throw IllegalArgumentException("Invalid $key")
        }
        return el.asString
    }

    private fun requiredNoNulString(obj: JsonObject, key: String, min: Int, max: Int): String {
        val s = requireRawString(obj, key)
        if (!isWellFormedNoNul(s, min, max)) {
            throw IllegalArgumentException("Invalid $key")
        }
        return s
    }

    private fun optionalNoNulString(obj: JsonObject, key: String, min: Int, max: Int): String? {
        if (!obj.has(key)) return null
        return requiredNoNulString(obj, key, min, max)
    }

    private fun requiredSingleLineNonBlank(obj: JsonObject, key: String, min: Int, max: Int): String {
        val s = requiredNoNulString(obj, key, min, max)
        if (s.contains('\r') || s.contains('\n') || s.trim().isEmpty()) {
            throw IllegalArgumentException("Invalid $key")
        }
        return s
    }

    private fun optionalSingleLineNonBlank(obj: JsonObject, key: String, min: Int, max: Int): String? {
        if (!obj.has(key)) return null
        return requiredSingleLineNonBlank(obj, key, min, max)
    }

    private fun requiredDataPath(obj: JsonObject, key: String): String {
        val s = requiredNoNulString(obj, key, 1, 4096)
        if (!s.startsWith("/")) {
            throw IllegalArgumentException("Invalid $key")
        }
        return s
    }

    private fun requiredStreamId(obj: JsonObject, key: String): String {
        val s = requireRawString(obj, key)
        if (!DATA_STREAM_ID_RE.matches(s)) {
            throw IllegalArgumentException("Invalid $key")
        }
        return s
    }

    fun isValidStrictPackageName(pkg: String): Boolean =
        pkg.length <= 255 && DATA_APP_PACKAGE_RE.matches(pkg)

    private fun requiredStrictPackageName(obj: JsonObject, key: String): String {
        val s = requireRawString(obj, key)
        if (!isValidStrictPackageName(s)) {
            throw IllegalArgumentException("Invalid $key")
        }
        return s
    }

    private fun optionalBoolean(obj: JsonObject, key: String, defaultValue: Boolean): Boolean {
        if (!obj.has(key)) return defaultValue
        val el = obj.get(key)
        if (el == null || !el.isJsonPrimitive || !el.asJsonPrimitive.isBoolean) {
            throw IllegalArgumentException("Invalid $key")
        }
        return el.asBoolean
    }

    private fun optionalEnum(obj: JsonObject, key: String, allowed: Set<String>, defaultValue: String): String {
        if (!obj.has(key)) return defaultValue
        val s = requireRawString(obj, key)
        if (!allowed.contains(s)) {
            throw IllegalArgumentException("Invalid $key")
        }
        return s
    }

    private fun optionalIntInRange(obj: JsonObject, key: String, min: Int, max: Int, defaultValue: Int): Int {
        if (!obj.has(key)) return defaultValue
        val el = obj.get(key)
        if (el == null || !el.isJsonPrimitive || !el.asJsonPrimitive.isNumber) {
            throw IllegalArgumentException("Invalid $key")
        }
        val value = try {
            val bd = el.asBigDecimal
            if (bd.stripTrailingZeros().scale() > 0) {
                throw IllegalArgumentException("Invalid $key")
            }
            bd.intValueExact()
        } catch (e: RuntimeException) {
            throw IllegalArgumentException("Invalid $key")
        }
        if (value < min || value > max) {
            throw IllegalArgumentException("Invalid $key")
        }
        return value
    }

    private fun requireArray(obj: JsonObject, key: String): JsonArray {
        val el = obj.get(key)
        if (el == null || !el.isJsonArray) {
            throw IllegalArgumentException("Invalid $key")
        }
        return el.asJsonArray
    }

    private fun requireObject(el: JsonElement?, message: String): JsonObject {
        if (el == null || !el.isJsonObject) {
            throw IllegalArgumentException(message)
        }
        return el.asJsonObject
    }
}
