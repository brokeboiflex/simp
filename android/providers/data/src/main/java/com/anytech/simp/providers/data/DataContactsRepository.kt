package com.anytech.simp.providers.data

import android.Manifest
import android.content.ContentProviderOperation
import android.content.ContentResolver
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.ContactsContract
import android.provider.ContactsContract.CommonDataKinds.Email
import android.provider.ContactsContract.CommonDataKinds.Note
import android.provider.ContactsContract.CommonDataKinds.Organization
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.ContactsContract.CommonDataKinds.StructuredName
import android.provider.ContactsContract.Contacts
import android.provider.ContactsContract.Data
import android.provider.ContactsContract.PhoneLookup
import android.provider.ContactsContract.RawContacts
import androidx.core.content.ContextCompat
import com.google.gson.JsonArray
import com.google.gson.JsonObject

internal data class ContactPhoneRecord(
    val number: String,
    val type: String,
    val label: String? = null,
)

internal data class ContactEmailRecord(
    val address: String,
    val type: String,
    val label: String? = null,
)

internal data class ContactOrganizationRecord(
    val company: String? = null,
    val title: String? = null,
)

internal data class ContactRecord(
    val lookupKey: String,
    val contactId: Long,
    val displayName: String,
    val phones: List<ContactPhoneRecord> = emptyList(),
    val emails: List<ContactEmailRecord> = emptyList(),
    val organization: ContactOrganizationRecord? = null,
    val note: String? = null,
)

internal data class UpsertContactOutcome(
    val created: Boolean,
    val lookupKey: String,
    val contactId: Long,
    val displayName: String,
)

internal interface ContactsDataSource {
    fun hasReadPermission(): Boolean
    fun hasWritePermission(): Boolean
    fun queryAll(phoneFilter: String?): List<ContactRecord>
    fun upsert(cmd: ContactsUpsertCommand): UpsertContactOutcome
    fun deleteByLookupKey(lookupKey: String): Boolean
}

/**
 * Contacts repository implementing `data.contacts.{list,upsert,delete}` (`spec/modules/data/README.md`)
 * with deterministic sorting, case-insensitive substring filtering, atomic `applyBatch` mutations,
 * and 100 KiB inner result frame bounding.
 */
internal class DataContactsRepository(
    private val dataSource: ContactsDataSource,
) {
    companion object {
        // Per-contact upper bounds so even a pathological externally-synced contact (e.g. 300 KiB
        // vCard note or thousands of phone/email rows) always fits within the 100 KiB inner result
        // budget (and 128 KiB wire frame cap) while leaving every normal/upsert-valid contact untouched.
        internal const val MAX_CONTACT_PHONES = 32
        internal const val MAX_CONTACT_EMAILS = 32
        private const val MAX_LOOKUP_KEY_ESCAPED_BYTES = 1_024
        private const val MAX_DISPLAY_NAME_ESCAPED_BYTES = 2_048
        private const val MAX_PHONE_NUMBER_ESCAPED_BYTES = 256
        private const val MAX_EMAIL_ADDRESS_ESCAPED_BYTES = 512
        private const val MAX_LABEL_ESCAPED_BYTES = 256
        private const val MAX_ORG_FIELD_ESCAPED_BYTES = 1_024
        private const val MAX_NOTE_ESCAPED_BYTES = 16_384
    }

    fun list(cmd: ContactsListCommand): JsonObject {
        if (!dataSource.hasReadPermission()) {
            throw SecurityException("READ_CONTACTS permission is not granted on the phone")
        }

        val candidates = dataSource.queryAll(cmd.phone)
        val filtered = if (cmd.query != null) {
            val q = cmd.query
            candidates.filter { rec ->
                rec.displayName.contains(q, ignoreCase = true) ||
                    rec.emails.any { it.address.contains(q, ignoreCase = true) } ||
                    (rec.organization?.company?.contains(q, ignoreCase = true) == true) ||
                    (rec.organization?.title?.contains(q, ignoreCase = true) == true) ||
                    (rec.note?.contains(q, ignoreCase = true) == true)
            }
        } else {
            candidates
        }

        val sorted = filtered.sortedWith(
            Comparator { a, b ->
                val ci = a.displayName.compareTo(b.displayName, ignoreCase = true)
                if (ci != 0) return@Comparator ci
                val cs = a.displayName.compareTo(b.displayName)
                if (cs != 0) return@Comparator cs
                a.contactId.compareTo(b.contactId)
            }
        )

        val contactsJson = JsonArray()
        var truncated = false
        val startIndex = cmd.offset.coerceAtMost(sorted.size)
        val endExclusive = (startIndex.toLong() + cmd.limit.toLong()).coerceAtMost(sorted.size.toLong()).toInt()
        val byteBudget = DataValidation.MAX_INNER_RESULT_BYTES - 512
        var runningBytes = 2 // "[]"

        for (idx in startIndex until endExclusive) {
            val (itemJson, itemTruncated) = toBoundedJson(sorted[idx])
            val itemBytes = DataValidation.utf8ByteLength(itemJson) + (if (contactsJson.size() > 0) 1 else 0)
            if (runningBytes + itemBytes > byteBudget) {
                truncated = true
                break
            }
            if (itemTruncated) {
                truncated = true
            }
            contactsJson.add(itemJson)
            runningBytes += itemBytes
        }

        val count = contactsJson.size()
        val hasMore = truncated || (startIndex + count < sorted.size)

        return JsonObject().apply {
            add("contacts", contactsJson)
            addProperty("count", count)
            addProperty("offset", cmd.offset)
            addProperty("limit", cmd.limit)
            addProperty("hasMore", hasMore)
            addProperty("truncated", truncated)
        }
    }

    fun upsert(cmd: ContactsUpsertCommand): JsonObject {
        if (!dataSource.hasReadPermission() || !dataSource.hasWritePermission()) {
            throw SecurityException("READ_CONTACTS and WRITE_CONTACTS permissions are required for contacts.upsert")
        }
        val outcome = dataSource.upsert(cmd)
        return JsonObject().apply {
            addProperty("created", outcome.created)
            addProperty("lookupKey", outcome.lookupKey)
            addProperty("contactId", outcome.contactId)
            addProperty("displayName", outcome.displayName)
        }
    }

    fun delete(cmd: ContactsDeleteCommand): JsonObject {
        if (!dataSource.hasReadPermission() || !dataSource.hasWritePermission()) {
            throw SecurityException("READ_CONTACTS and WRITE_CONTACTS permissions are required for contacts.delete")
        }
        val deleted = dataSource.deleteByLookupKey(cmd.lookupKey)
        return JsonObject().apply {
            addProperty("deleted", deleted)
            addProperty("lookupKey", cmd.lookupKey)
        }
    }

    private fun toBoundedJson(rec: ContactRecord): Pair<JsonObject, Boolean> {
        var wasTruncated = false

        fun boundString(raw: String, maxEscapedBytes: Int): String {
            val (bounded, cut) = truncateOnCodePointBoundary(raw, maxEscapedBytes)
            if (cut) wasTruncated = true
            return bounded
        }

        val obj = JsonObject().apply {
            addProperty("lookupKey", boundString(rec.lookupKey, MAX_LOOKUP_KEY_ESCAPED_BYTES))
            addProperty("contactId", rec.contactId)
            addProperty("displayName", boundString(rec.displayName, MAX_DISPLAY_NAME_ESCAPED_BYTES))

            val phonesArr = JsonArray()
            if (rec.phones.size > MAX_CONTACT_PHONES) {
                wasTruncated = true
            }
            for (ph in rec.phones.take(MAX_CONTACT_PHONES)) {
                phonesArr.add(JsonObject().apply {
                    addProperty("number", boundString(ph.number, MAX_PHONE_NUMBER_ESCAPED_BYTES))
                    addProperty("type", ph.type)
                    if (ph.label != null) {
                        addProperty("label", boundString(ph.label, MAX_LABEL_ESCAPED_BYTES))
                    }
                })
            }
            add("phones", phonesArr)

            val emailsArr = JsonArray()
            if (rec.emails.size > MAX_CONTACT_EMAILS) {
                wasTruncated = true
            }
            for (em in rec.emails.take(MAX_CONTACT_EMAILS)) {
                emailsArr.add(JsonObject().apply {
                    addProperty("address", boundString(em.address, MAX_EMAIL_ADDRESS_ESCAPED_BYTES))
                    addProperty("type", em.type)
                    if (em.label != null) {
                        addProperty("label", boundString(em.label, MAX_LABEL_ESCAPED_BYTES))
                    }
                })
            }
            add("emails", emailsArr)

            if (rec.organization != null && (rec.organization.company != null || rec.organization.title != null)) {
                add("organization", JsonObject().apply {
                    if (rec.organization.company != null) {
                        addProperty("company", boundString(rec.organization.company, MAX_ORG_FIELD_ESCAPED_BYTES))
                    }
                    if (rec.organization.title != null) {
                        addProperty("title", boundString(rec.organization.title, MAX_ORG_FIELD_ESCAPED_BYTES))
                    }
                })
            }
            if (rec.note != null && rec.note.isNotEmpty()) {
                addProperty("note", boundString(rec.note, MAX_NOTE_ESCAPED_BYTES))
            }
        }
        return obj to wasTruncated
    }

    private fun truncateOnCodePointBoundary(input: String, maxEscapedUtf8Bytes: Int): Pair<String, Boolean> {
        var usedBytes = 0
        var i = 0
        while (i < input.length) {
            val cp = input.codePointAt(i)
            val charCount = Character.charCount(cp)
            val cpJsonBytes = when {
                cp == '"'.code || cp == '\\'.code || cp == '\b'.code ||
                    cp == '\u000C'.code || cp == '\n'.code || cp == '\r'.code || cp == '\t'.code -> 2
                cp < 0x20 -> 6
                cp <= 0x7F -> 1
                cp <= 0x7FF -> 2
                cp <= 0xFFFF -> 3
                else -> 4
            }
            if (usedBytes + cpJsonBytes > maxEscapedUtf8Bytes) {
                return input.substring(0, i) to true
            }
            usedBytes += cpJsonBytes
            i += charCount
        }
        return input to false
    }
}

/** Direct Android `ContactsContract` implementation using batched queries and atomic `applyBatch`. */
internal class AndroidContactsDataSource(
    private val context: Context,
) : ContactsDataSource {
    companion object {
        private const val SQLITE_IN_CHUNK = 400

        /**
         * Filters raw contacts to editable entries (`RAW_CONTACT_IS_READ_ONLY == 0` or `null`),
         * falling back cleanly to all non-deleted raw contacts if every raw contact is marked
         * read-only or if an OEM ContactsProvider schema lacks `raw_contact_is_read_only`.
         */
        internal fun selectEditableOrFallbackRawContactIds(
            queryWithReadOnlyFlag: () -> List<Pair<Long, Int?>>,
            fallbackQueryIdsOnly: () -> List<Long>,
        ): List<Long> {
            return try {
                val rows = queryWithReadOnlyFlag()
                val editable = rows.filter { (_, readOnly) -> readOnly == null || readOnly == 0 }
                    .map { (id, _) -> id }
                if (editable.isNotEmpty()) {
                    editable
                } else {
                    rows.map { (id, _) -> id }
                }
            } catch (_: Throwable) {
                fallbackQueryIdsOnly()
            }
        }
    }

    override fun hasReadPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) ==
            PackageManager.PERMISSION_GRANTED

    override fun hasWritePermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_CONTACTS) ==
            PackageManager.PERMISSION_GRANTED

    override fun queryAll(phoneFilter: String?): List<ContactRecord> {
        val cr = context.contentResolver
        val restrictedIds: Set<Long>? = if (phoneFilter != null) {
            val matched = queryPhoneLookupIds(cr, phoneFilter)
            if (matched.isEmpty()) return emptyList()
            matched
        } else {
            null
        }

        val builders = LinkedHashMap<Long, MutableContactBuilder>()
        if (restrictedIds == null) {
            queryContactsHeader(cr, null, null, builders)
        } else {
            for (chunk in restrictedIds.chunked(SQLITE_IN_CHUNK)) {
                val placeholders = chunk.joinToString(",") { "?" }
                val args = chunk.map { it.toString() }.toTypedArray()
                queryContactsHeader(cr, "${Contacts._ID} IN ($placeholders)", args, builders)
            }
        }
        if (builders.isEmpty()) {
            return emptyList()
        }

        val mimeTypes = arrayOf(
            Phone.CONTENT_ITEM_TYPE,
            Email.CONTENT_ITEM_TYPE,
            Organization.CONTENT_ITEM_TYPE,
            Note.CONTENT_ITEM_TYPE,
        )
        val dataProjection = arrayOf(
            Data.CONTACT_ID,
            Data.MIMETYPE,
            Data.DATA1,
            Data.DATA2,
            Data.DATA3,
            Data.DATA4,
        )
        val sortOrder = "${Data.CONTACT_ID} ASC, ${Data.IS_SUPER_PRIMARY} DESC, ${Data.IS_PRIMARY} DESC, ${Data._ID} ASC"

        for (idChunk in builders.keys.chunked(SQLITE_IN_CHUNK)) {
            val idPlaceholders = idChunk.joinToString(",") { "?" }
            val selection = "${Data.CONTACT_ID} IN ($idPlaceholders) AND ${Data.MIMETYPE} IN (?,?,?,?)"
            val args = Array(idChunk.size + mimeTypes.size) { i ->
                if (i < idChunk.size) idChunk[i].toString() else mimeTypes[i - idChunk.size]
            }
            cr.query(Data.CONTENT_URI, dataProjection, selection, args, sortOrder)?.use { cursor ->
                val colCid = cursor.getColumnIndexOrThrow(Data.CONTACT_ID)
                val colMime = cursor.getColumnIndexOrThrow(Data.MIMETYPE)
                val colD1 = cursor.getColumnIndexOrThrow(Data.DATA1)
                val colD2 = cursor.getColumnIndexOrThrow(Data.DATA2)
                val colD3 = cursor.getColumnIndexOrThrow(Data.DATA3)
                val colD4 = cursor.getColumnIndexOrThrow(Data.DATA4)

                while (cursor.moveToNext()) {
                    val cid = cursor.getLong(colCid)
                    val builder = builders[cid] ?: continue
                    when (cursor.getString(colMime)) {
                        Phone.CONTENT_ITEM_TYPE -> {
                            val num = cursor.getString(colD1)?.trim().orEmpty()
                            if (num.isNotEmpty()) {
                                val rawType = if (cursor.isNull(colD2)) Phone.TYPE_OTHER else cursor.getInt(colD2)
                                val customLabel = cursor.getString(colD3)?.takeIf { it.isNotEmpty() }
                                builder.phones.add(
                                    ContactPhoneRecord(
                                        number = num,
                                        type = mapPhoneTypeFromAndroid(rawType),
                                        label = if (rawType == Phone.TYPE_CUSTOM) customLabel else null,
                                    )
                                )
                            }
                        }
                        Email.CONTENT_ITEM_TYPE -> {
                            val addr = cursor.getString(colD1)?.trim().orEmpty()
                            if (addr.isNotEmpty()) {
                                val rawType = if (cursor.isNull(colD2)) Email.TYPE_OTHER else cursor.getInt(colD2)
                                val customLabel = cursor.getString(colD3)?.takeIf { it.isNotEmpty() }
                                builder.emails.add(
                                    ContactEmailRecord(
                                        address = addr,
                                        type = mapEmailTypeFromAndroid(rawType),
                                        label = if (rawType == Email.TYPE_CUSTOM) customLabel else null,
                                    )
                                )
                            }
                        }
                        Organization.CONTENT_ITEM_TYPE -> {
                            if (builder.organization == null) {
                                val company = cursor.getString(colD1)?.takeIf { it.isNotEmpty() }
                                val title = cursor.getString(colD4)?.takeIf { it.isNotEmpty() }
                                if (company != null || title != null) {
                                    builder.organization = ContactOrganizationRecord(company = company, title = title)
                                }
                            }
                        }
                        Note.CONTENT_ITEM_TYPE -> {
                            if (builder.note == null) {
                                val n = cursor.getString(colD1)?.takeIf { it.isNotEmpty() }
                                if (n != null) builder.note = n
                            }
                        }
                    }
                }
            }
        }

        return builders.values.map { it.build() }
    }

    override fun upsert(cmd: ContactsUpsertCommand): UpsertContactOutcome {
        val cr = context.contentResolver
        if (cmd.lookupKey == null) {
            return insertNewContact(cr, cmd)
        }
        return updateExistingContact(cr, cmd.lookupKey, cmd)
    }

    override fun deleteByLookupKey(lookupKey: String): Boolean {
        val cr = context.contentResolver
        val resolved = resolveContactByLookupKey(cr, lookupKey) ?: return false
        val uri = Contacts.getLookupUri(resolved.first, resolved.second) ?: return false
        return cr.delete(uri, null, null) > 0
    }

    private fun insertNewContact(cr: ContentResolver, cmd: ContactsUpsertCommand): UpsertContactOutcome {
        val ops = ArrayList<ContentProviderOperation>()
        ops.add(
            ContentProviderOperation.newInsert(RawContacts.CONTENT_URI)
                .withValue(RawContacts.ACCOUNT_TYPE, null)
                .withValue(RawContacts.ACCOUNT_NAME, null)
                .build()
        )
        ops.add(
            ContentProviderOperation.newInsert(Data.CONTENT_URI)
                .withValueBackReference(Data.RAW_CONTACT_ID, 0)
                .withValue(Data.MIMETYPE, StructuredName.CONTENT_ITEM_TYPE)
                .withValue(StructuredName.DISPLAY_NAME, cmd.displayName)
                .build()
        )
        appendChildDataInserts(ops, rawContactId = null, backRefIndex = 0, cmd = cmd)

        val results = cr.applyBatch(ContactsContract.AUTHORITY, ops)
        val rawContactUri = results.firstOrNull()?.uri
            ?: throw IllegalStateException("ContactsProvider returned no URI for inserted RawContact")
        val rawContactId = ContentUris.parseId(rawContactUri)

        val contactId = queryContactIdForRawContact(cr, rawContactId)
            ?: throw IllegalStateException("Inserted RawContact $rawContactId was not aggregated into a Contact")
        val header = querySingleContactHeader(cr, contactId)
            ?: throw IllegalStateException("Unable to read inserted Contact $contactId")

        return UpsertContactOutcome(
            created = true,
            lookupKey = header.second,
            contactId = contactId,
            displayName = header.third.ifEmpty { cmd.displayName },
        )
    }

    private fun updateExistingContact(
        cr: ContentResolver,
        lookupKey: String,
        cmd: ContactsUpsertCommand,
    ): UpsertContactOutcome {
        val resolved = resolveContactByLookupKey(cr, lookupKey)
            ?: throw IllegalArgumentException("Contact not found for lookupKey: $lookupKey")
        val contactId = resolved.first

        val rawContactIds = queryEditableOrFallbackRawContactIdsForContact(cr, contactId)
        if (rawContactIds.isEmpty()) {
            throw IllegalStateException("No editable RawContact found for contactId $contactId")
        }
        val primaryRawId = rawContactIds.first()
        val rawIdList = rawContactIds.joinToString(",")

        val ops = ArrayList<ContentProviderOperation>()
        // Delete and re-insert StructuredName atomically so stale split GIVEN_NAME/FAMILY_NAME
        // columns never override the new DISPLAY_NAME in ContactsProvider2 NameSplitter.
        ops.add(
            ContentProviderOperation.newDelete(Data.CONTENT_URI)
                .withSelection(
                    "${Data.RAW_CONTACT_ID} IN ($rawIdList) AND ${Data.MIMETYPE}=?",
                    arrayOf(StructuredName.CONTENT_ITEM_TYPE),
                )
                .build()
        )
        ops.add(
            ContentProviderOperation.newInsert(Data.CONTENT_URI)
                .withValue(Data.RAW_CONTACT_ID, primaryRawId)
                .withValue(Data.MIMETYPE, StructuredName.CONTENT_ITEM_TYPE)
                .withValue(StructuredName.DISPLAY_NAME, cmd.displayName)
                .build()
        )

        if (cmd.phones != null) {
            ops.add(
                ContentProviderOperation.newDelete(Data.CONTENT_URI)
                    .withSelection(
                        "${Data.RAW_CONTACT_ID} IN ($rawIdList) AND ${Data.MIMETYPE}=?",
                        arrayOf(Phone.CONTENT_ITEM_TYPE),
                    )
                    .build()
            )
        }
        if (cmd.emails != null) {
            ops.add(
                ContentProviderOperation.newDelete(Data.CONTENT_URI)
                    .withSelection(
                        "${Data.RAW_CONTACT_ID} IN ($rawIdList) AND ${Data.MIMETYPE}=?",
                        arrayOf(Email.CONTENT_ITEM_TYPE),
                    )
                    .build()
            )
        }
        if (cmd.organization != null) {
            ops.add(
                ContentProviderOperation.newDelete(Data.CONTENT_URI)
                    .withSelection(
                        "${Data.RAW_CONTACT_ID} IN ($rawIdList) AND ${Data.MIMETYPE}=?",
                        arrayOf(Organization.CONTENT_ITEM_TYPE),
                    )
                    .build()
            )
        }
        if (cmd.note != null) {
            ops.add(
                ContentProviderOperation.newDelete(Data.CONTENT_URI)
                    .withSelection(
                        "${Data.RAW_CONTACT_ID} IN ($rawIdList) AND ${Data.MIMETYPE}=?",
                        arrayOf(Note.CONTENT_ITEM_TYPE),
                    )
                    .build()
            )
        }

        appendChildDataInserts(ops, rawContactId = primaryRawId, backRefIndex = null, cmd = cmd)
        cr.applyBatch(ContactsContract.AUTHORITY, ops)

        val refreshed = querySingleContactHeader(cr, contactId)
        return UpsertContactOutcome(
            created = false,
            lookupKey = refreshed?.second ?: resolved.second,
            contactId = contactId,
            displayName = refreshed?.third?.takeIf { it.isNotEmpty() } ?: cmd.displayName,
        )
    }

    private fun appendChildDataInserts(
        ops: MutableList<ContentProviderOperation>,
        rawContactId: Long?,
        backRefIndex: Int?,
        cmd: ContactsUpsertCommand,
    ) {
        fun newDataInsert(): ContentProviderOperation.Builder {
            val b = ContentProviderOperation.newInsert(Data.CONTENT_URI)
            if (rawContactId != null) {
                b.withValue(Data.RAW_CONTACT_ID, rawContactId)
            } else if (backRefIndex != null) {
                b.withValueBackReference(Data.RAW_CONTACT_ID, backRefIndex)
            }
            return b
        }

        for (ph in cmd.phones.orEmpty()) {
            val (androidType, customLabel) = mapPhoneTypeToAndroid(ph.type, ph.label)
            ops.add(
                newDataInsert()
                    .withValue(Data.MIMETYPE, Phone.CONTENT_ITEM_TYPE)
                    .withValue(Phone.NUMBER, ph.number)
                    .withValue(Phone.TYPE, androidType)
                    .withValue(Phone.LABEL, customLabel)
                    .build()
            )
        }

        for (em in cmd.emails.orEmpty()) {
            val (androidType, customLabel) = mapEmailTypeToAndroid(em.type, em.label)
            ops.add(
                newDataInsert()
                    .withValue(Data.MIMETYPE, Email.CONTENT_ITEM_TYPE)
                    .withValue(Email.ADDRESS, em.address)
                    .withValue(Email.TYPE, androidType)
                    .withValue(Email.LABEL, customLabel)
                    .build()
            )
        }

        val org = cmd.organization
        if (org != null && (org.company != null || org.title != null)) {
            ops.add(
                newDataInsert()
                    .withValue(Data.MIMETYPE, Organization.CONTENT_ITEM_TYPE)
                    .withValue(Organization.COMPANY, org.company)
                    .withValue(Organization.TITLE, org.title)
                    .withValue(Organization.TYPE, Organization.TYPE_WORK)
                    .build()
            )
        }

        val note = cmd.note
        if (!note.isNullOrEmpty()) {
            ops.add(
                newDataInsert()
                    .withValue(Data.MIMETYPE, Note.CONTENT_ITEM_TYPE)
                    .withValue(Note.NOTE, note)
                    .build()
            )
        }
    }

    private fun queryPhoneLookupIds(cr: ContentResolver, phone: String): Set<Long> {
        val ids = LinkedHashSet<Long>()
        val uri = Uri.withAppendedPath(PhoneLookup.CONTENT_FILTER_URI, Uri.encode(phone))
        cr.query(uri, arrayOf(PhoneLookup.CONTACT_ID), null, null, null)?.use { cursor ->
            val idx = cursor.getColumnIndexOrThrow(PhoneLookup.CONTACT_ID)
            while (cursor.moveToNext()) {
                if (!cursor.isNull(idx)) {
                    ids.add(cursor.getLong(idx))
                }
            }
        }
        return ids
    }

    private fun queryContactsHeader(
        cr: ContentResolver,
        selection: String?,
        selectionArgs: Array<String>?,
        out: MutableMap<Long, MutableContactBuilder>,
    ) {
        val projection = arrayOf(Contacts._ID, Contacts.LOOKUP_KEY, Contacts.DISPLAY_NAME_PRIMARY)
        cr.query(Contacts.CONTENT_URI, projection, selection, selectionArgs, "${Contacts._ID} ASC")?.use { cursor ->
            val colId = cursor.getColumnIndexOrThrow(Contacts._ID)
            val colKey = cursor.getColumnIndexOrThrow(Contacts.LOOKUP_KEY)
            val colName = cursor.getColumnIndexOrThrow(Contacts.DISPLAY_NAME_PRIMARY)
            while (cursor.moveToNext()) {
                val id = cursor.getLong(colId)
                val key = cursor.getString(colKey)?.takeIf { it.isNotEmpty() } ?: continue
                val name = cursor.getString(colName) ?: ""
                out[id] = MutableContactBuilder(lookupKey = key, contactId = id, displayName = name)
            }
        }
    }

    private fun resolveContactByLookupKey(cr: ContentResolver, lookupKey: String): Pair<Long, String>? {
        val lookupUri = Uri.withAppendedPath(Contacts.CONTENT_LOOKUP_URI, Uri.encode(lookupKey))
        val refreshedUri = try {
            Contacts.lookupContact(cr, lookupUri) ?: lookupUri
        } catch (_: Throwable) {
            lookupUri
        }
        cr.query(refreshedUri, arrayOf(Contacts._ID, Contacts.LOOKUP_KEY), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val cid = cursor.getLong(cursor.getColumnIndexOrThrow(Contacts._ID))
                val key = cursor.getString(cursor.getColumnIndexOrThrow(Contacts.LOOKUP_KEY)) ?: lookupKey
                return cid to key
            }
        }
        return null
    }

    private fun queryContactIdForRawContact(cr: ContentResolver, rawContactId: Long): Long? {
        cr.query(
            RawContacts.CONTENT_URI,
            arrayOf(RawContacts.CONTACT_ID),
            "${RawContacts._ID}=?",
            arrayOf(rawContactId.toString()),
            null,
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                val idx = cursor.getColumnIndexOrThrow(RawContacts.CONTACT_ID)
                if (!cursor.isNull(idx)) return cursor.getLong(idx)
            }
        }
        return null
    }

    private fun queryEditableOrFallbackRawContactIdsForContact(
        cr: ContentResolver,
        contactId: Long,
    ): List<Long> = selectEditableOrFallbackRawContactIds(
        queryWithReadOnlyFlag = {
            val rows = ArrayList<Pair<Long, Int?>>()
            cr.query(
                RawContacts.CONTENT_URI,
                arrayOf(RawContacts._ID, RawContacts.RAW_CONTACT_IS_READ_ONLY),
                "${RawContacts.CONTACT_ID}=? AND ${RawContacts.DELETED}=0",
                arrayOf(contactId.toString()),
                "${RawContacts._ID} ASC",
            )?.use { cursor ->
                val idxId = cursor.getColumnIndexOrThrow(RawContacts._ID)
                val idxReadOnly = cursor.getColumnIndex(RawContacts.RAW_CONTACT_IS_READ_ONLY)
                while (cursor.moveToNext()) {
                    val rawId = cursor.getLong(idxId)
                    val readOnly = if (idxReadOnly >= 0 && !cursor.isNull(idxReadOnly)) {
                        cursor.getInt(idxReadOnly)
                    } else {
                        null
                    }
                    rows.add(rawId to readOnly)
                }
            }
            rows
        },
        fallbackQueryIdsOnly = {
            val ids = ArrayList<Long>()
            cr.query(
                RawContacts.CONTENT_URI,
                arrayOf(RawContacts._ID),
                "${RawContacts.CONTACT_ID}=? AND ${RawContacts.DELETED}=0",
                arrayOf(contactId.toString()),
                "${RawContacts._ID} ASC",
            )?.use { cursor ->
                val idx = cursor.getColumnIndexOrThrow(RawContacts._ID)
                while (cursor.moveToNext()) {
                    ids.add(cursor.getLong(idx))
                }
            }
            ids
        },
    )

    private fun querySingleContactHeader(cr: ContentResolver, contactId: Long): Triple<Long, String, String>? {
        cr.query(
            Contacts.CONTENT_URI,
            arrayOf(Contacts._ID, Contacts.LOOKUP_KEY, Contacts.DISPLAY_NAME_PRIMARY),
            "${Contacts._ID}=?",
            arrayOf(contactId.toString()),
            null,
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                val id = cursor.getLong(cursor.getColumnIndexOrThrow(Contacts._ID))
                val key = cursor.getString(cursor.getColumnIndexOrThrow(Contacts.LOOKUP_KEY)) ?: ""
                val name = cursor.getString(cursor.getColumnIndexOrThrow(Contacts.DISPLAY_NAME_PRIMARY)) ?: ""
                return Triple(id, key, name)
            }
        }
        return null
    }

    private fun mapPhoneTypeFromAndroid(type: Int): String = when (type) {
        Phone.TYPE_MOBILE -> "mobile"
        Phone.TYPE_HOME -> "home"
        Phone.TYPE_WORK -> "work"
        Phone.TYPE_MAIN -> "main"
        else -> "other"
    }

    private fun mapPhoneTypeToAndroid(type: String, label: String?): Pair<Int, String?> {
        if (type == "other" && !label.isNullOrEmpty()) {
            return Phone.TYPE_CUSTOM to label
        }
        val code = when (type) {
            "mobile" -> Phone.TYPE_MOBILE
            "home" -> Phone.TYPE_HOME
            "work" -> Phone.TYPE_WORK
            "main" -> Phone.TYPE_MAIN
            else -> Phone.TYPE_OTHER
        }
        return code to null
    }

    private fun mapEmailTypeFromAndroid(type: Int): String = when (type) {
        Email.TYPE_HOME -> "home"
        Email.TYPE_WORK -> "work"
        else -> "other"
    }

    private fun mapEmailTypeToAndroid(type: String, label: String?): Pair<Int, String?> {
        if (type == "other" && !label.isNullOrEmpty()) {
            return Email.TYPE_CUSTOM to label
        }
        val code = when (type) {
            "home" -> Email.TYPE_HOME
            "work" -> Email.TYPE_WORK
            else -> Email.TYPE_OTHER
        }
        return code to null
    }

    private class MutableContactBuilder(
        val lookupKey: String,
        val contactId: Long,
        val displayName: String,
    ) {
        val phones = ArrayList<ContactPhoneRecord>()
        val emails = ArrayList<ContactEmailRecord>()
        var organization: ContactOrganizationRecord? = null
        var note: String? = null

        fun build() = ContactRecord(
            lookupKey = lookupKey,
            contactId = contactId,
            displayName = displayName,
            phones = phones,
            emails = emails,
            organization = organization,
            note = note,
        )
    }
}
