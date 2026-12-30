package com.anytech.simp.core

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.ContactsContract
import android.telephony.PhoneNumberUtils
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Pure opt-in read-only ContactsContract helpers shared by Calls, Messages, Contacts, and Call UI.
 * Never requests permissions silently; returns null/empty cleanly when READ_CONTACTS is not granted.
 */
object SimpContactLookup {
    data class ContactEntry(
        val contactId: Long,
        val lookupKey: String,
        val displayName: String,
        val phoneNumber: String,
        val normalizedDigits: String,
        val starred: Boolean,
    )

    private val nameCache = ConcurrentHashMap<String, String>()

    fun hasReadContacts(context: Context): Boolean =
        context.checkSelfPermission(Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED

    fun clearCache() {
        nameCache.clear()
    }

    fun lookupDisplayName(context: Context, phoneNumber: String?): String? {
        val raw = phoneNumber?.trim().orEmpty()
        if (raw.isEmpty() || !hasReadContacts(context)) return null
        nameCache[raw]?.let { return it.ifEmpty { null } }
        return try {
            val uri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(raw))
            val resolved = context.contentResolver.query(
                uri,
                arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME),
                null,
                null,
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0)?.takeIf { it.isNotBlank() } else null
            }
            nameCache[raw] = resolved.orEmpty()
            resolved
        } catch (_: Exception) {
            null
        }
    }

    fun loadPhoneContacts(context: Context, limit: Int = 500): List<ContactEntry> {
        if (!hasReadContacts(context)) return emptyList()
        val seen = HashSet<String>()
        val result = ArrayList<ContactEntry>()
        val projection = arrayOf(
            ContactsContract.CommonDataKinds.Phone.CONTACT_ID,
            ContactsContract.CommonDataKinds.Phone.LOOKUP_KEY,
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME_PRIMARY,
            ContactsContract.CommonDataKinds.Phone.NUMBER,
            ContactsContract.CommonDataKinds.Phone.STARRED,
        )
        try {
            context.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                projection,
                null,
                null,
                "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME_PRIMARY} COLLATE NOCASE ASC",
            )?.use { cursor ->
                while (cursor.moveToNext() && result.size < limit) {
                    val contactId = cursor.getLong(0)
                    val lookupKey = cursor.getString(1).orEmpty()
                    val name = cursor.getString(2)?.trim().orEmpty()
                    val number = cursor.getString(3)?.trim().orEmpty()
                    val starred = cursor.getInt(4) != 0
                    if (number.isEmpty()) continue
                    val digits = normalizeDigits(number)
                    val dedupKey = "$contactId:$digits"
                    if (!seen.add(dedupKey)) continue
                    val display = name.ifEmpty { formatNumber(number) }
                    result.add(
                        ContactEntry(
                            contactId = contactId,
                            lookupKey = lookupKey,
                            displayName = display,
                            phoneNumber = number,
                            normalizedDigits = digits,
                            starred = starred,
                        ),
                    )
                }
            }
        } catch (_: Exception) {
            return emptyList()
        }
        return result
    }

    fun formatNumber(raw: String?): String {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return ""
        return try {
            PhoneNumberUtils.formatNumber(trimmed, Locale.getDefault().country) ?: trimmed
        } catch (_: Exception) {
            trimmed
        }
    }

    fun normalizeDigits(raw: String): String =
        buildString(raw.length) {
            for (c in raw) {
                if (c.isDigit()) append(c)
            }
        }

    /** Maps a display name into T9 digits (2=ABC..9=WXYZ) for keypad matching. */
    fun toT9Digits(text: String): String =
        buildString(text.length) {
            for (ch in text.lowercase(Locale.ROOT)) {
                val mapped = when (ch) {
                    in '0'..'9' -> ch
                    'a', 'b', 'c', 'ą', 'ć' -> '2'
                    'd', 'e', 'f', 'ę' -> '3'
                    'g', 'h', 'i' -> '4'
                    'j', 'k', 'l', 'ł' -> '5'
                    'm', 'n', 'o', 'ń', 'ó' -> '6'
                    'p', 'q', 'r', 's', 'ś' -> '7'
                    't', 'u', 'v' -> '8'
                    'w', 'x', 'y', 'z', 'ź', 'ż' -> '9'
                    else -> null
                }
                if (mapped != null) append(mapped)
            }
        }
}
