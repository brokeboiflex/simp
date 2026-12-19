package com.anytech.simp.providers.data

import android.app.ActivityManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import com.anytech.simp.privileged.PrivilegedRuntime
import com.google.gson.JsonArray
import com.google.gson.JsonNull
import com.google.gson.JsonObject

internal data class RawClipboardSnapshot(
    val text: String?,
    val mimeTypes: List<String>,
)

internal interface ClipboardBackend {
    fun read(): RawClipboardSnapshot
    fun write(text: String)
}

/**
 * Clipboard repository implementing `data.clipboard.{get,set}` (`spec/modules/data/README.md`)
 * across `uid 2000` [PrivilegedRuntime] (background-capable on Android 10–16) and foreground
 * [ClipboardManager], with UTF-8 + JSON-escaped 100 KiB code-point-boundary truncation safety.
 */
internal class DataClipboardRepository(
    private val backend: ClipboardBackend,
) {
    companion object {
        // Leaves ample room inside the 100 KiB inner result budget for envelope fields & mimeTypes.
        internal const val MAX_JSON_ESCAPED_TEXT_BYTES = 96 * 1024
    }

    fun get(): JsonObject {
        val snap = backend.read()
        val mimeArr = JsonArray()
        for (mime in snap.mimeTypes) {
            if (mime.isNotEmpty()) mimeArr.add(mime)
        }

        val rawText = snap.text
        if (rawText == null) {
            return JsonObject().apply {
                addProperty("hasText", false)
                add("text", JsonNull.INSTANCE)
                add("mimeTypes", mimeArr)
            }
        }

        val (boundedText, wasTruncated) = truncateOnCodePointBoundary(rawText, MAX_JSON_ESCAPED_TEXT_BYTES)
        return JsonObject().apply {
            addProperty("hasText", true)
            addProperty("text", boundedText)
            add("mimeTypes", mimeArr)
            if (wasTruncated) {
                addProperty("truncated", true)
            }
        }
    }

    fun set(cmd: ClipboardSetCommand): JsonObject {
        backend.write(cmd.text)
        return JsonObject().apply {
            addProperty("updated", true)
            addProperty("length", DataValidation.codePointCount(cmd.text))
        }
    }

    /**
     * Truncates [input] strictly on a Unicode scalar (code-point) boundary so its worst-case
     * JSON-escaped UTF-8 representation never exceeds [maxEscapedUtf8Bytes] and never splits a
     * UTF-16 surrogate pair.
     */
    internal fun truncateOnCodePointBoundary(input: String, maxEscapedUtf8Bytes: Int): Pair<String, Boolean> {
        var usedBytes = 0
        var i = 0
        while (i < input.length) {
            val cp = input.codePointAt(i)
            val charCount = Character.charCount(cp)
            val cpJsonBytes = jsonEscapedUtf8Bytes(cp)
            if (usedBytes + cpJsonBytes > maxEscapedUtf8Bytes) {
                return input.substring(0, i) to true
            }
            usedBytes += cpJsonBytes
            i += charCount
        }
        return input to false
    }

    private fun jsonEscapedUtf8Bytes(cp: Int): Int = when {
        cp == '"'.code || cp == '\\'.code || cp == '\b'.code ||
            cp == '\u000C'.code || cp == '\n'.code || cp == '\r'.code || cp == '\t'.code -> 2
        cp < 0x20 -> 6 // \u00XX
        cp <= 0x7F -> 1
        cp <= 0x7FF -> 2
        cp <= 0xFFFF -> 3
        else -> 4
    }
}

internal class AndroidClipboardBackend(
    private val context: Context,
    private val privilegedRuntime: PrivilegedRuntime,
    private val apiLevelProvider: () -> Int = { Build.VERSION.SDK_INT },
    private val foregroundChecker: () -> Boolean = { isProcessInForeground() },
) : ClipboardBackend {

    override fun read(): RawClipboardSnapshot {
        val broker = privilegedRuntime.awaitOrGetBroker(1_500L)
        if (broker != null) {
            val text = broker.clipboardText
            val mimes = broker.clipboardMimeTypes?.toList().orEmpty()
            return RawClipboardSnapshot(text = text, mimeTypes = mimes)
        }

        if (apiLevelProvider() >= Build.VERSION_CODES.Q && !foregroundChecker()) {
            throw IllegalStateException(
                "privilege_unavailable: Background clipboard read on Android 10+ requires Privileged access (uid 2000) or SIMP in the foreground"
            )
        }

        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            ?: throw IllegalStateException("Android ClipboardManager is unavailable on this device")
        val clip = cm.primaryClip ?: return RawClipboardSnapshot(text = null, mimeTypes = emptyList())
        val desc = clip.description
        val mimes = if (desc != null) {
            (0 until desc.mimeTypeCount).mapNotNull { desc.getMimeType(it)?.takeIf { m -> m.isNotEmpty() } }
        } else {
            emptyList()
        }
        val text = if (clip.itemCount > 0) clip.getItemAt(0)?.text?.toString() else null
        return RawClipboardSnapshot(text = text, mimeTypes = mimes)
    }

    override fun write(text: String) {
        val broker = privilegedRuntime.awaitOrGetBroker(1_500L)
        if (broker != null) {
            if (!broker.setClipboardText(text)) {
                throw IllegalStateException("PrivilegedBroker failed to update primary clipboard")
            }
            return
        }

        if (apiLevelProvider() >= Build.VERSION_CODES.Q && !foregroundChecker()) {
            throw IllegalStateException(
                "privilege_unavailable: Background clipboard write on Android 10+ requires Privileged access (uid 2000) or SIMP in the foreground"
            )
        }

        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            ?: throw IllegalStateException("Android ClipboardManager is unavailable on this device")
        cm.setPrimaryClip(ClipData.newPlainText("simp", text))
    }

    companion object {
        private fun isProcessInForeground(): Boolean = try {
            val info = ActivityManager.RunningAppProcessInfo()
            ActivityManager.getMyMemoryState(info)
            info.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
        } catch (_: Throwable) {
            false
        }
    }
}
