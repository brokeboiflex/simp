package com.anytech.simp.providers.sms

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Telephony
import androidx.core.content.ContextCompat
import com.anytech.simp.core.SimpContactLookup

/**
 * Non-default read-only SMS/MMS thread & message reader.
 * Uses content://mms-sms/conversations?simple=true when accessible (falling back cleanly to
 * grouping Telephony.Sms.CONTENT_URI) so both SMS and MMS threads remain visible without ROLE_SMS.
 */
internal object LocalSmsRepository {
    data class ThreadSummary(
        val threadId: Long,
        val address: String,
        val displayName: String?,
        val snippet: String,
        val dateMs: Long,
        val unread: Boolean,
        val outgoing: Boolean,
    )

    data class SmsItem(
        val id: Long,
        val address: String,
        val body: String,
        val dateMs: Long,
        val outgoing: Boolean,
        val failed: Boolean,
        val subId: Int,
        val isMms: Boolean = false,
        val imageUri: Uri? = null,
    )

    fun hasReadSms(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_SMS) == PackageManager.PERMISSION_GRANTED

    fun loadThreads(context: Context, limit: Int = 150): List<ThreadSummary> {
        if (!hasReadSms(context)) return emptyList()
        val fromMmsSms = querySimpleConversations(context, limit)
        if (fromMmsSms.isNotEmpty()) return fromMmsSms
        return querySmsGroupedThreads(context, limit)
    }

    private fun querySimpleConversations(context: Context, limit: Int): List<ThreadSummary> {
        val canonicalMap = loadCanonicalAddresses(context)
        val latestSmsByThread = loadLatestSmsSnippetByThread(context)
        val out = ArrayList<ThreadSummary>()
        val uri = Uri.parse("content://mms-sms/conversations?simple=true")
        val projection = arrayOf("_id", "date", "recipient_ids", "snippet", "read")
        try {
            context.contentResolver.query(uri, projection, null, null, "date DESC")?.use { cursor ->
                while (cursor.moveToNext() && out.size < limit) {
                    val threadId = cursor.getLong(0)
                    val dateMs = cursor.getLong(1)
                    val recipientIds = cursor.getString(2)?.trim().orEmpty()
                    val rawSnippet = cursor.getString(3)?.trim().orEmpty()
                    val read = cursor.getInt(4) != 0

                    val firstRecipientId = recipientIds.split(' ').firstOrNull { it.isNotBlank() }
                    val latest = latestSmsByThread[threadId]
                    val address = (firstRecipientId?.let { canonicalMap[it] } ?: latest?.address).orEmpty().trim()
                    if (address.isEmpty()) continue
                    val snippet = when {
                        rawSnippet.isNotEmpty() -> rawSnippet
                        latest != null && latest.body.isNotEmpty() -> latest.body
                        else -> "[MMS message]"
                    }
                    val outgoing = latest?.outgoing == true && latest.dateMs >= dateMs - 2000L
                    val name = SimpContactLookup.lookupDisplayName(context, address)
                    out.add(
                        ThreadSummary(
                            threadId = threadId,
                            address = address,
                            displayName = name,
                            snippet = snippet,
                            dateMs = dateMs,
                            unread = !read,
                            outgoing = outgoing,
                        ),
                    )
                }
            }
        } catch (_: Exception) {
            return emptyList()
        }
        return out
    }

    private fun loadCanonicalAddresses(context: Context): Map<String, String> {
        val map = HashMap<String, String>()
        try {
            context.contentResolver.query(
                Uri.parse("content://mms-sms/canonical-addresses"),
                arrayOf("_id", "address"),
                null,
                null,
                null,
            )?.use { cursor ->
                while (cursor.moveToNext()) {
                    val id = cursor.getString(0) ?: continue
                    val addr = cursor.getString(1)?.trim() ?: continue
                    map[id] = addr
                }
            }
        } catch (_: Exception) {}
        return map
    }

    private fun loadLatestSmsSnippetByThread(context: Context): Map<Long, SmsItem> {
        val map = HashMap<Long, SmsItem>()
        try {
            context.contentResolver.query(
                Telephony.Sms.CONTENT_URI,
                arrayOf(
                    Telephony.Sms._ID,
                    Telephony.Sms.THREAD_ID,
                    Telephony.Sms.ADDRESS,
                    Telephony.Sms.BODY,
                    Telephony.Sms.DATE,
                    Telephony.Sms.TYPE,
                ),
                null,
                null,
                "${Telephony.Sms.DATE} DESC",
            )?.use { cursor ->
                while (cursor.moveToNext() && map.size < 300) {
                    val threadId = cursor.getLong(1)
                    if (map.containsKey(threadId)) continue
                    val type = cursor.getInt(5)
                    map[threadId] = SmsItem(
                        id = cursor.getLong(0),
                        address = cursor.getString(2).orEmpty(),
                        body = cursor.getString(3).orEmpty(),
                        dateMs = cursor.getLong(4),
                        outgoing = type == Telephony.Sms.MESSAGE_TYPE_SENT ||
                            type == Telephony.Sms.MESSAGE_TYPE_OUTBOX ||
                            type == Telephony.Sms.MESSAGE_TYPE_QUEUED,
                        failed = type == Telephony.Sms.MESSAGE_TYPE_FAILED,
                        subId = -1,
                    )
                }
            }
        } catch (_: Exception) {}
        return map
    }

    private fun querySmsGroupedThreads(context: Context, limit: Int): List<ThreadSummary> {
        val byThread = LinkedHashMap<Long, ThreadSummary>()
        try {
            context.contentResolver.query(
                Telephony.Sms.CONTENT_URI,
                arrayOf(
                    Telephony.Sms.THREAD_ID,
                    Telephony.Sms.ADDRESS,
                    Telephony.Sms.BODY,
                    Telephony.Sms.DATE,
                    Telephony.Sms.READ,
                    Telephony.Sms.TYPE,
                ),
                null,
                null,
                "${Telephony.Sms.DATE} DESC",
            )?.use { cursor ->
                while (cursor.moveToNext() && byThread.size < limit) {
                    val threadId = cursor.getLong(0)
                    if (byThread.containsKey(threadId)) continue
                    val address = cursor.getString(1)?.trim().orEmpty()
                    if (address.isEmpty()) continue
                    val body = cursor.getString(2)?.trim().orEmpty()
                    val dateMs = cursor.getLong(3)
                    val read = cursor.getInt(4) != 0
                    val type = cursor.getInt(5)
                    val outgoing = type != Telephony.Sms.MESSAGE_TYPE_INBOX
                    byThread[threadId] = ThreadSummary(
                        threadId = threadId,
                        address = address,
                        displayName = SimpContactLookup.lookupDisplayName(context, address),
                        snippet = body.ifEmpty { "(Empty message)" },
                        dateMs = dateMs,
                        unread = !read && !outgoing,
                        outgoing = outgoing,
                    )
                }
            }
        } catch (_: Exception) {}
        return byThread.values.toList()
    }

    fun loadMessages(context: Context, threadId: Long, address: String, limit: Int = 200): List<SmsItem> {
        if (!hasReadSms(context)) return emptyList()
        val items = ArrayList<SmsItem>()
        val selection: String
        val selectionArgs: Array<String>
        if (threadId > 0L) {
            selection = "${Telephony.Sms.THREAD_ID} = ?"
            selectionArgs = arrayOf(threadId.toString())
        } else {
            val digits = SimpContactLookup.normalizeDigits(address)
            val tail = if (digits.length >= 7) digits.takeLast(7) else address
            selection = "${Telephony.Sms.ADDRESS} LIKE ?"
            selectionArgs = arrayOf("%$tail")
        }
        try {
            context.contentResolver.query(
                Telephony.Sms.CONTENT_URI,
                arrayOf(
                    Telephony.Sms._ID,
                    Telephony.Sms.ADDRESS,
                    Telephony.Sms.BODY,
                    Telephony.Sms.DATE,
                    Telephony.Sms.TYPE,
                    Telephony.Sms.SUBSCRIPTION_ID,
                ),
                selection,
                selectionArgs,
                "${Telephony.Sms.DATE} ASC",
            )?.use { cursor ->
                while (cursor.moveToNext()) {
                    val type = cursor.getInt(4)
                    items.add(
                        SmsItem(
                            id = cursor.getLong(0),
                            address = cursor.getString(1).orEmpty(),
                            body = cursor.getString(2).orEmpty(),
                            dateMs = cursor.getLong(3),
                            outgoing = type != Telephony.Sms.MESSAGE_TYPE_INBOX,
                            failed = type == Telephony.Sms.MESSAGE_TYPE_FAILED,
                            subId = cursor.getInt(5),
                        ),
                    )
                }
            }
        } catch (_: Exception) {}

        // Also surface any MMS items in this thread with real text & image parts from content://mms/part
        if (threadId > 0L) {
            try {
                context.contentResolver.query(
                    Telephony.Mms.CONTENT_URI,
                    arrayOf(Telephony.Mms._ID, Telephony.Mms.DATE, Telephony.Mms.MESSAGE_BOX, Telephony.Mms.SUBJECT),
                    "${Telephony.Mms.THREAD_ID} = ?",
                    arrayOf(threadId.toString()),
                    "${Telephony.Mms.DATE} ASC",
                )?.use { cursor ->
                    while (cursor.moveToNext()) {
                        val id = cursor.getLong(0)
                        val dateSec = cursor.getLong(1)
                        val box = cursor.getInt(2)
                        val subject = cursor.getString(3)?.trim().orEmpty()
                        val (partText, imageUri) = loadMmsParts(context, id)
                        val label = when {
                            partText.isNotEmpty() -> partText
                            subject.isNotEmpty() -> subject
                            imageUri != null -> ""
                            else -> "[MMS attachment]"
                        }
                        items.add(
                            SmsItem(
                                id = -id - 1L,
                                address = address,
                                body = label,
                                dateMs = dateSec * 1000L,
                                outgoing = box != Telephony.Mms.MESSAGE_BOX_INBOX,
                                failed = false,
                                subId = -1,
                                isMms = true,
                                imageUri = imageUri,
                            ),
                        )
                    }
                }
            } catch (_: Exception) {}
        }

        val sorted = items.sortedBy { it.dateMs }
        return if (sorted.size > limit) sorted.takeLast(limit) else sorted
    }

    private fun loadMmsParts(context: Context, mmsId: Long): Pair<String, Uri?> {
        val textParts = ArrayList<String>()
        var imageUri: Uri? = null
        try {
            val partUri = Uri.parse("content://mms/part")
            context.contentResolver.query(
                partUri,
                arrayOf("_id", "ct", "text", "_data"),
                "mid = ?",
                arrayOf(mmsId.toString()),
                null,
            )?.use { c ->
                while (c.moveToNext()) {
                    val partId = c.getLong(0)
                    val mime = c.getString(1)?.lowercase().orEmpty()
                    val text = c.getString(2)?.trim().orEmpty()
                    val dataPath = c.getString(3)
                    when {
                        mime == "text/plain" -> {
                            val resolved = if (text.isNotEmpty()) text else if (!dataPath.isNullOrEmpty()) {
                                readPartText(context, Uri.parse("content://mms/part/$partId"))
                            } else ""
                            if (resolved.isNotEmpty()) textParts.add(resolved)
                        }
                        mime.startsWith("image/") && imageUri == null -> {
                            imageUri = Uri.parse("content://mms/part/$partId")
                        }
                    }
                }
            }
        } catch (_: Exception) {}
        return textParts.joinToString("\n") to imageUri
    }

    private fun readPartText(context: Context, uri: Uri): String =
        try {
            context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText().trim() }.orEmpty()
        } catch (_: Exception) {
            ""
        }
}
