package com.anytech.simp.providers.data

import com.anytech.simp.core.JournalRecords
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.io.RandomAccessFile
import java.lang.reflect.Proxy
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class DataContactsClipboardAppsTest {
    private val simpPkg = "com.anytech.simp.dev"
    private val deviceId = "6af4dfea-6ee9-4714-b8c0-e843845adabc"
    private val apiKey = "sk_test_apps_key"

    private var contactsReadGranted = true
    private var contactsWriteGranted = true
    private val contactsMap = LinkedHashMap<String, ContactRecord>()
    private var nextContactId = 100L

    private var clipSnapshot = RawClipboardSnapshot(null, emptyList())
    private var clipBackendPrivileged = true

    private var brokerAvailableForApps = true
    private val installedApps = ArrayList<InstalledAppSummary>()
    private val launchedPackages = ArrayList<String>()
    private val uninstalledCalls = ArrayList<Pair<String, Boolean>>()
    private val labelLoadCounter = AtomicInteger(0)

    private lateinit var httpServer: EmbeddedStreamTestServer
    private var serverPort = 0

    @Before
    fun setUp() {
        contactsReadGranted = true
        contactsWriteGranted = true
        contactsMap.clear()
        nextContactId = 100L
        clipSnapshot = RawClipboardSnapshot(null, emptyList())
        clipBackendPrivileged = true
        brokerAvailableForApps = true
        installedApps.clear()
        launchedPackages.clear()
        uninstalledCalls.clear()
        labelLoadCounter.set(0)

        httpServer = EmbeddedStreamTestServer(expectedApiKey = apiKey)
        serverPort = httpServer.port
    }

    @After
    fun tearDown() {
        if (::httpServer.isInitialized) {
            httpServer.close()
        }
    }

    private fun json(raw: String): JsonObject = JsonParser.parseString(raw).asJsonObject

    private fun createEngine(
        initialEnabled: Boolean = true,
        initialServerGrant: Boolean = true,
    ): Pair<DataEngine, (Boolean) -> Unit> {
        var enabled = initialEnabled
        var granted = initialServerGrant
        val guard = DataSecurityGuard(simpPkg)
        val fs = JvmNioDataFileSystem()

        val contactsSource = object : ContactsDataSource {
            override fun hasReadPermission() = contactsReadGranted
            override fun hasWritePermission() = contactsWriteGranted

            override fun queryAll(phoneFilter: String?): List<ContactRecord> {
                if (phoneFilter == null) return contactsMap.values.toList()
                val digits = phoneFilter.filter { it.isDigit() }
                return contactsMap.values.filter { c ->
                    c.phones.any { p -> p.number.filter { it.isDigit() }.contains(digits) }
                }
            }

            override fun upsert(cmd: ContactsUpsertCommand): UpsertContactOutcome {
                if (cmd.lookupKey == null) {
                    val id = ++nextContactId
                    val key = "lk_$id"
                    val rec = ContactRecord(
                        lookupKey = key,
                        contactId = id,
                        displayName = cmd.displayName,
                        phones = cmd.phones.orEmpty().map { ContactPhoneRecord(it.number, it.type, it.label) },
                        emails = cmd.emails.orEmpty().map { ContactEmailRecord(it.address, it.type, it.label) },
                        organization = cmd.organization?.let { ContactOrganizationRecord(it.company, it.title) },
                        note = cmd.note,
                    )
                    contactsMap[key] = rec
                    return UpsertContactOutcome(true, key, id, rec.displayName)
                }
                val existing = contactsMap[cmd.lookupKey]
                    ?: throw IllegalArgumentException("Contact not found for lookupKey: ${cmd.lookupKey}")
                val updated = existing.copy(
                    displayName = cmd.displayName,
                    phones = cmd.phones?.map { ContactPhoneRecord(it.number, it.type, it.label) } ?: existing.phones,
                    emails = cmd.emails?.map { ContactEmailRecord(it.address, it.type, it.label) } ?: existing.emails,
                    organization = if (cmd.organization != null) {
                        ContactOrganizationRecord(cmd.organization.company, cmd.organization.title)
                    } else {
                        existing.organization
                    },
                    note = cmd.note ?: existing.note,
                )
                contactsMap[cmd.lookupKey] = updated
                return UpsertContactOutcome(false, updated.lookupKey, updated.contactId, updated.displayName)
            }

            override fun deleteByLookupKey(lookupKey: String): Boolean =
                contactsMap.remove(lookupKey) != null
        }

        val clipBackend = object : ClipboardBackend {
            override fun read(): RawClipboardSnapshot {
                if (!clipBackendPrivileged) {
                    throw IllegalStateException("privilege_unavailable: Background clipboard requires uid 2000")
                }
                return clipSnapshot
            }

            override fun write(text: String) {
                if (!clipBackendPrivileged) {
                    throw IllegalStateException("privilege_unavailable: Background clipboard requires uid 2000")
                }
                clipSnapshot = RawClipboardSnapshot(text, listOf("text/plain"))
            }
        }

        val appsBackend = object : AppsBackend {
            override fun listInstalledPackages(): List<InstalledAppSummary> = installedApps
            override fun launchPackage(packageName: String): String? {
                val found = installedApps.find { it.packageName == packageName }
                    ?: throw IllegalArgumentException("Package is not installed: $packageName")
                if (!found.launchable) {
                    throw IllegalStateException("Package has no launchable main activity: $packageName")
                }
                launchedPackages.add(packageName)
                return "$packageName.MainActivity"
            }

            override fun uninstallPackage(packageName: String, keepData: Boolean) {
                if (!brokerAvailableForApps) {
                    throw IllegalStateException("privilege_unavailable: Privileged broker (uid 2000) is required")
                }
                uninstalledCalls.add(packageName to keepData)
            }
        }

        val apkInstaller = ApkStreamInstaller { httpInput, declaredLength, _, _, onAbortHttp, isAborted ->
            if (!brokerAvailableForApps) {
                throw IllegalStateException("privilege_unavailable: Privileged broker (uid 2000) is required")
            }
            // Mirror real PrivilegedPackageInstaller + ApkManifestInspector Central Directory inspection!
            val inspectorClass = Class.forName("com.anytech.simp.privileged.ApkManifestInspector")
            val copyMethod = inspectorClass.getDeclaredMethod(
                "copyBoundedStream",
                InputStream::class.java,
                OutputStream::class.java,
                Long::class.javaPrimitiveType,
            ).apply { isAccessible = true }
            val inspectCdMethod = inspectorClass.getDeclaredMethod(
                "inspectCentralDirectory",
                FileChannel::class.java,
                String::class.java,
            ).apply { isAccessible = true }

            val stagedTmp = Files.createTempFile("simp-test-stage-", ".apk").toFile()
            try {
                if (isAborted()) throw IllegalStateException("Aborted")
                val totalCopied = FileOutputStream(stagedTmp).use { fos ->
                    copyMethod.invoke(null, httpInput, fos, DataValidation.MAX_STREAM_BYTES) as Long
                }
                if (declaredLength >= 0L && totalCopied != declaredLength) {
                    throw IllegalStateException("Truncated APK stream")
                }
                val meta = RandomAccessFile(stagedTmp, "r").use { raf ->
                    inspectCdMethod.invoke(null, raf.channel, simpPkg)
                }
                val metaClass = meta.javaClass
                val pkg = metaClass.getDeclaredField("packageName").apply { isAccessible = true }.get(meta) as String
                val verCode = metaClass.getDeclaredField("versionCode").apply { isAccessible = true }.get(meta) as Long?
                val verName = metaClass.getDeclaredField("versionName").apply { isAccessible = true }.get(meta) as String?
                val total = metaClass.getDeclaredField("totalBytes").apply { isAccessible = true }.get(meta) as Long
                InstalledApkOutcome(pkg, verName, verCode, total)
            } catch (ite: java.lang.reflect.InvocationTargetException) {
                onAbortHttp()
                throw (ite.targetException ?: ite)
            } finally {
                stagedTmp.delete()
            }
        }

        val engine = DataEngine(
            securityGuard = guard,
            storage = object : DataStorage {
                override fun isEnabled() = enabled
                override fun setEnabled(value: Boolean) {
                    enabled = value
                }
            },
            contactsRepository = DataContactsRepository(contactsSource),
            clipboardRepository = DataClipboardRepository(clipBackend),
            filesRepository = DataFilesRepository(guard) { fs },
            appsRepository = DataAppsRepository(guard, appsBackend),
            contactsGrantedChecker = { contactsReadGranted && contactsWriteGranted },
            privilegedReadyChecker = { brokerAvailableForApps },
            storageAccessResolver = { priv -> if (priv) "privileged" else "scoped" },
            brokerProvider = { null },
            fsProvider = { fs },
            apiLevelProvider = { 34 },
            baseHttpOverride = OkHttpClient(),
            endpointOverride = { path -> "http://127.0.0.1:$serverPort/$path" },
            deviceIdOverride = { deviceId },
            apiKeyOverride = { apiKey },
            serverGrantOverride = { granted },
            apkInstallerOverride = apkInstaller,
        )
        return engine to { g ->
            granted = g
            engine.grants(g)
        }
    }

    @Test
    fun contactsCrudSortingFilteringPermissionEnforcementAnd100KiBFrameGuard() {
        val (engine, _) = createEngine()

        // Create two contacts out of alphabetical order
        val c1 = engine.execute(
            "data.contacts.upsert",
            json(
                """{
                  "displayName":"Zoe Zimmerman",
                  "phones":[{"number":"+15550199","type":"work"}],
                  "emails":[{"address":"zoe@corp.example","type":"work"}],
                  "organization":{"company":"Acme Robotics","title":"CTO"},
                  "note":"VIP robotics lead"
                }"""
            ),
        )
        assertTrue(c1.get("created").asBoolean)
        val zoeKey = c1.get("lookupKey").asString

        val c2 = engine.execute(
            "data.contacts.upsert",
            json(
                """{
                  "displayName":"Ada Lovelace",
                  "phones":[{"number":"+442079460958","type":"other","label":"Pager"}]
                }"""
            ),
        )
        assertTrue(c2.get("created").asBoolean)
        val adaKey = c2.get("lookupKey").asString

        // Update existing contact by lookupKey (preserving omitted phones!)
        val updatedAda = engine.execute(
            "data.contacts.upsert",
            json("""{"lookupKey":"$adaKey","displayName":"Ada Byron Lovelace","note":"First programmer"}"""),
        )
        assertFalse(updatedAda.get("created").asBoolean)
        assertEquals("Ada Byron Lovelace", updatedAda.get("displayName").asString)

        // Updating unknown lookupKey fails cleanly
        try {
            engine.execute(
                "data.contacts.upsert",
                json("""{"lookupKey":"nonexistent_key","displayName":"Ghost"}"""),
            )
            fail("Expected failure for unknown lookupKey on upsert")
        } catch (_: IllegalArgumentException) {
        }

        // List sorted deterministically by displayName
        val listed = engine.execute("data.contacts.list", json("{}"))
        assertEquals(2, listed.get("count").asInt)
        assertFalse(listed.get("hasMore").asBoolean)
        assertFalse(listed.get("truncated").asBoolean)
        val arr = listed.getAsJsonArray("contacts")
        assertEquals("Ada Byron Lovelace", arr[0].asJsonObject.get("displayName").asString)
        assertEquals("Pager", arr[0].asJsonObject.getAsJsonArray("phones")[0].asJsonObject.get("label").asString)
        assertEquals("Zoe Zimmerman", arr[1].asJsonObject.get("displayName").asString)

        // Query filter matches organization/note case-insensitively
        val byNote = engine.execute("data.contacts.list", json("""{"query":"robotics"}"""))
        assertEquals(1, byNote.get("count").asInt)
        assertEquals(zoeKey, byNote.getAsJsonArray("contacts")[0].asJsonObject.get("lookupKey").asString)

        // Delete existing vs missing lookupKey
        val del1 = engine.execute("data.contacts.delete", json("""{"lookupKey":"$zoeKey"}"""))
        assertTrue(del1.get("deleted").asBoolean)
        val del2 = engine.execute("data.contacts.delete", json("""{"lookupKey":"$zoeKey"}"""))
        assertFalse(del2.get("deleted").asBoolean)

        // 100 KiB inner result budget guard across 180 verbose contacts
        val bigNote = "N".repeat(1500)
        for (i in 0 until 180) {
            engine.execute(
                "data.contacts.upsert",
                json("""{"displayName":"Bulk Contact $i","note":"$bigNote"}"""),
            )
        }
        val capped = engine.execute("data.contacts.list", json("""{"limit":200,"offset":0}"""))
        assertTrue(capped.get("truncated").asBoolean)
        assertTrue(capped.get("hasMore").asBoolean)
        assertTrue(capped.get("count").asInt in 1..179)
        val wireFrame = JournalRecords.buildResult("b7ceac64-de1d-42fc-bddb-e8f659676987", "succeeded", null, capped)
        assertTrue(DataValidation.utf8ByteLength(wireFrame) <= JournalRecords.MAX_RESULT_BYTES)

        // Single huge >250 KiB externally-synced contact (emoji-rich note + 120 phones + 120 emails)
        // MUST be bounded cleanly on code-point boundaries and fit inside the 100 KiB / 128 KiB frame cap!
        contactsMap.clear()
        val hugeContact = ContactRecord(
            lookupKey = "lk_huge_vcard",
            contactId = 9999L,
            displayName = "Huge External Contact",
            phones = (1..120).map { idx -> ContactPhoneRecord("+1555000${String.format("%04d", idx)}", "other", "Ext-$idx") },
            emails = (1..120).map { idx -> ContactEmailRecord("person$idx@enterprise-long-domain.example.org", "work", null) },
            organization = ContactOrganizationRecord("M".repeat(1200), "T".repeat(1200)),
            note = "Note-\uD83D\uDE80-".repeat(30_000), // ~300 KiB UTF-8 with 4-byte emoji surrogate pairs
        )
        contactsMap[hugeContact.lookupKey] = hugeContact
        val hugeListed = engine.execute("data.contacts.list", json("{}"))
        assertEquals(1, hugeListed.get("count").asInt)
        assertTrue("Expected truncated=true when individual contact fields exceed safety bounds", hugeListed.get("truncated").asBoolean)
        assertFalse("Single huge contact at end of list must report hasMore=false", hugeListed.get("hasMore").asBoolean)
        val returnedHuge = hugeListed.getAsJsonArray("contacts")[0].asJsonObject
        assertEquals(DataContactsRepository.MAX_CONTACT_PHONES, returnedHuge.getAsJsonArray("phones").size())
        assertEquals(DataContactsRepository.MAX_CONTACT_EMAILS, returnedHuge.getAsJsonArray("emails").size())
        val boundedNote = returnedHuge.get("note").asString
        assertTrue("Bounded note must have zero lone UTF-16 surrogates", DataValidation.isWellFormedNoNul(boundedNote, 1, 20_000))
        assertTrue(DataValidation.utf8ByteLength(hugeListed) <= DataValidation.MAX_INNER_RESULT_BYTES)
        val hugeWireFrame = JournalRecords.buildResult("b7ceac64-de1d-42fc-bddb-e8f659676987", "succeeded", null, hugeListed)
        assertTrue(DataValidation.utf8ByteLength(hugeWireFrame) <= JournalRecords.MAX_RESULT_BYTES)

        // Adding a second contact after the huge contact: page 1 (limit=1) reports hasMore=true,
        // while listing both in one page reports hasMore=false (and still truncated=true due to huge contact's fields).
        contactsMap["lk_zeta"] = ContactRecord(
            lookupKey = "lk_zeta",
            contactId = 10_000L,
            displayName = "Zeta Trailing Contact",
        )
        val hugePage1 = engine.execute("data.contacts.list", json("""{"limit":1,"offset":0}"""))
        assertEquals(1, hugePage1.get("count").asInt)
        assertTrue(hugePage1.get("truncated").asBoolean)
        assertTrue("More contacts remain after offset+count", hugePage1.get("hasMore").asBoolean)

        val bothContacts = engine.execute("data.contacts.list", json("""{"limit":10,"offset":0}"""))
        assertEquals(2, bothContacts.get("count").asInt)
        assertTrue(bothContacts.get("truncated").asBoolean)
        assertFalse("All contacts returned -> hasMore must be false", bothContacts.get("hasMore").asBoolean)

        // Permission check
        contactsReadGranted = false
        try {
            engine.execute("data.contacts.list", json("{}"))
            fail("Expected SecurityException when READ_CONTACTS is denied")
        } catch (_: SecurityException) {
        }
    }

    @Test
    fun rawContactsEditableSelectionPrefersReadOnlyZeroAndFallsBackCleanly() {
        // 1. Mixed read-only (WhatsApp/Telegram = 1) + editable (0 or null) -> selects ONLY editable IDs!
        val filtered = AndroidContactsDataSource.selectEditableOrFallbackRawContactIds(
            queryWithReadOnlyFlag = { listOf(10L to 1, 20L to 0, 30L to null, 40L to 1) },
            fallbackQueryIdsOnly = { error("Fallback must not run when schema supports RAW_CONTACT_IS_READ_ONLY") },
        )
        assertEquals(listOf(20L, 30L), filtered)

        // 2. Contact whose RawContacts are ALL marked read-only -> falls back cleanly to all non-deleted IDs
        val allReadOnlyFallback = AndroidContactsDataSource.selectEditableOrFallbackRawContactIds(
            queryWithReadOnlyFlag = { listOf(10L to 1, 11L to 1) },
            fallbackQueryIdsOnly = { error("Fallback query should not run when primary query succeeded") },
        )
        assertEquals(listOf(10L, 11L), allReadOnlyFallback)

        // 3. Vendor ContactsProvider schema missing raw_contact_is_read_only column -> falls back cleanly
        val schemaMissingFallback = AndroidContactsDataSource.selectEditableOrFallbackRawContactIds(
            queryWithReadOnlyFlag = { throw IllegalArgumentException("Invalid column raw_contact_is_read_only") },
            fallbackQueryIdsOnly = { listOf(77L, 88L) },
        )
        assertEquals(listOf(77L, 88L), schemaMissingFallback)
    }

    @Test
    fun clipboardGetSetHandlesEmptyImageClipsSurrogateSafeTruncationAndBackgroundPrivilegeFallback() {
        val (engine, _) = createEngine()

        // Non-text image clip
        clipSnapshot = RawClipboardSnapshot(text = null, mimeTypes = listOf("image/png"))
        val imgClip = engine.execute("data.clipboard.get", json("{}"))
        assertFalse(imgClip.get("hasText").asBoolean)
        assertTrue(imgClip.get("text").isJsonNull)
        assertEquals("image/png", imgClip.getAsJsonArray("mimeTypes")[0].asString)

        // Set empty string "" vs Unicode emoji string
        val setEmpty = engine.execute("data.clipboard.set", json("""{"text":""}"""))
        assertTrue(setEmpty.get("updated").asBoolean)
        assertEquals(0, setEmpty.get("length").asInt)
        val gotEmpty = engine.execute("data.clipboard.get", json("{}"))
        assertTrue(gotEmpty.get("hasText").asBoolean)
        assertEquals("", gotEmpty.get("text").asString)

        val setEmoji = engine.execute("data.clipboard.set", json("""{"text":"Hi \uD83C\uDF0D!"}"""))
        assertEquals(5, setEmoji.get("length").asInt) // 'H', 'i', ' ', '🌍', '!' = 5 code points

        // Oversized 40,000-emoji clipboard read (~160 KiB UTF-8): MUST truncate on a clean surrogate-pair boundary!
        clipSnapshot = RawClipboardSnapshot(
            text = "\uD83C\uDF0D".repeat(40_000),
            mimeTypes = listOf("text/plain"),
        )
        val truncatedClip = engine.execute("data.clipboard.get", json("{}"))
        assertTrue(truncatedClip.get("hasText").asBoolean)
        assertTrue(truncatedClip.get("truncated").asBoolean)
        val truncatedStr = truncatedClip.get("text").asString
        assertTrue("Truncated text must contain ZERO lone UTF-16 surrogates", DataValidation.isWellFormedNoNul(truncatedStr, 1, 40_000))
        val wireFrame = JournalRecords.buildResult("b7ceac64-de1d-42fc-bddb-e8f659676987", "succeeded", null, truncatedClip)
        assertTrue(DataValidation.utf8ByteLength(wireFrame) <= JournalRecords.MAX_RESULT_BYTES)

        // U+2028 / U+2029 (3 UTF-8 bytes each, but 6 ASCII bytes in Gson's \u2028 / \u2029 escaping!)
        // Without U+2028/U+2029 6-byte accounting, 20_000 pairs would serialize to 240 KiB in Gson and blow the 128 KiB wire cap!
        clipSnapshot = RawClipboardSnapshot(
            text = "\u2028\u2029".repeat(20_000),
            mimeTypes = listOf("text/plain"),
        )
        val lineSepClip = engine.execute("data.clipboard.get", json("{}"))
        assertTrue(lineSepClip.get("truncated").asBoolean)
        val lineSepText = lineSepClip.get("text").asString
        assertTrue(
            DataValidation.utf8ByteLength(JsonPrimitive(lineSepText)) - 2 <=
                DataClipboardRepository.MAX_JSON_ESCAPED_TEXT_BYTES,
        )
        val lineSepWireFrame = JournalRecords.buildResult("b7ceac64-de1d-42fc-bddb-e8f659676987", "succeeded", null, lineSepClip)
        assertTrue(DataValidation.utf8ByteLength(lineSepWireFrame) <= JournalRecords.MAX_RESULT_BYTES)

        // Pathological ClipDescription with hundreds of huge MIME types + max-size text MUST cap
        // serialized mimeTypes <= 2048 bytes and keep the entire inner result <= MAX_INNER_RESULT_BYTES!
        val pathologicalMimes = (1..400).map { idx ->
            "application/vnd.acme.pathological-mime-entry-${"x".repeat(60)}-$idx"
        }
        clipSnapshot = RawClipboardSnapshot(
            text = "A".repeat(128 * 1024),
            mimeTypes = pathologicalMimes,
        )
        val cappedMimeClip = engine.execute("data.clipboard.get", json("{}"))
        assertTrue(cappedMimeClip.get("hasText").asBoolean)
        assertTrue(cappedMimeClip.get("truncated").asBoolean)
        val mimeArr = cappedMimeClip.getAsJsonArray("mimeTypes")
        assertTrue(mimeArr.size() in 1 until pathologicalMimes.size)
        assertTrue(
            "Serialized mimeTypes JSON must stay <= MAX_MIME_TYPES_JSON_BYTES",
            DataValidation.utf8ByteLength(mimeArr) <= DataClipboardRepository.MAX_MIME_TYPES_JSON_BYTES,
        )
        assertTrue(
            "Inner clipboard result must stay <= MAX_INNER_RESULT_BYTES",
            DataValidation.utf8ByteLength(cappedMimeClip) <= DataValidation.MAX_INNER_RESULT_BYTES,
        )
        val mimeWireFrame = JournalRecords.buildResult("b7ceac64-de1d-42fc-bddb-e8f659676987", "succeeded", null, cappedMimeClip)
        assertTrue(DataValidation.utf8ByteLength(mimeWireFrame) <= JournalRecords.MAX_RESULT_BYTES)

        // Background Android 10+ without PrivilegedBroker fails cleanly with privilege_unavailable
        clipBackendPrivileged = false
        try {
            engine.execute("data.clipboard.get", json("{}"))
            fail("Expected privilege_unavailable failure when backgrounded without uid 2000")
        } catch (ise: IllegalStateException) {
            assertTrue(ise.message!!.contains("privilege_unavailable"))
        }
    }

    @Test
    fun appsListLaunchInstallUninstallEnforceSelfProtectionConsentGrantsAndPrivilegeTier() {
        val (engine, setGrant) = createEngine()

        installedApps.add(
            InstalledAppSummary(
                packageName = "com.android.systemui",
                labelProvider = { labelLoadCounter.incrementAndGet(); "System UI" },
                versionName = "14",
                versionCode = 34L,
                system = true,
                enabled = true,
                launchable = false,
                installedAt = 1000L,
                updatedAt = 2000L,
            )
        )
        installedApps.add(
            InstalledAppSummary(
                packageName = "org.mozilla.firefox",
                labelProvider = { labelLoadCounter.incrementAndGet(); "Firefox" },
                versionName = "133.0",
                versionCode = 2016060000L,
                system = false,
                enabled = true,
                launchable = true,
                installedAt = 3000L,
                updatedAt = 4000L,
            )
        )
        installedApps.add(
            InstalledAppSummary(
                packageName = "com.termux",
                labelProvider = { labelLoadCounter.incrementAndGet(); "Termux" },
                versionName = "0.118.1",
                versionCode = 118L,
                system = false,
                enabled = true,
                launchable = true,
                installedAt = 5000L,
                updatedAt = 6000L,
            )
        )

        // includeSystem=false excludes system apps and lazy-loads labels only for the page!
        val userApps = engine.execute("data.apps.list", json("""{"limit":1,"offset":0}"""))
        assertEquals(1, userApps.get("count").asInt)
        assertTrue(userApps.get("hasMore").asBoolean)
        assertEquals("com.termux", userApps.getAsJsonArray("apps")[0].asJsonObject.get("packageName").asString)
        assertEquals("Expected lazy label loading on page slice of size 1", 1, labelLoadCounter.get())

        val allApps = engine.execute("data.apps.list", json("""{"includeSystem":true}"""))
        assertEquals(3, allApps.get("count").asInt)

        // Launch app
        val launchRes = engine.execute("data.apps.launch", json("""{"packageName":"com.termux"}"""))
        assertTrue(launchRes.get("launched").asBoolean)
        assertEquals("com.termux.MainActivity", launchRes.get("activity").asString)
        assertEquals(listOf("com.termux"), launchedPackages)

        // Self-package uninstall MUST fail with SecurityException!
        try {
            engine.execute("data.apps.uninstall", json("""{"packageName":"$simpPkg"}"""))
            fail("Expected SecurityException on uninstall of SIMP's own package")
        } catch (se: SecurityException) {
            assertTrue(se.message!!.contains(simpPkg))
        }
        assertTrue(uninstalledCalls.isEmpty())

        // Valid third-party uninstall
        val unRes = engine.execute("data.apps.uninstall", json("""{"packageName":"com.termux","keepData":true}"""))
        assertTrue(unRes.get("uninstalled").asBoolean)
        assertTrue(unRes.get("keepData").asBoolean)
        assertEquals(listOf("com.termux" to true), uninstalledCalls)

        // Streaming APK install: third-party APK succeeds; SIMP's own packageName APK is REJECTED!
        val thirdPartyApk = buildApkBytes("com.example.installed_tool", 15, "1.5.0")
        httpServer.downloadableStreams["StreamInstall_Valid_12345"] = thirdPartyApk
        val instOk = engine.execute(
            "data.apps.install",
            json("""{"streamId":"StreamInstall_Valid_12345","grantRuntimePermissions":true}"""),
        )
        assertTrue(instOk.get("installed").asBoolean)
        assertEquals("com.example.installed_tool", instOk.get("packageName").asString)
        assertEquals("1.5.0", instOk.get("versionName").asString)
        assertEquals(15L, instOk.get("versionCode").asLong)
        assertEquals(thirdPartyApk.size.toLong(), instOk.get("bytes").asLong)

        val selfClobberApk = buildApkBytes(simpPkg, 999, "9.9.9")
        httpServer.downloadableStreams["StreamInstall_SelfPkg_12345"] = selfClobberApk
        try {
            engine.execute(
                "data.apps.install",
                json("""{"streamId":"StreamInstall_SelfPkg_12345"}"""),
            )
            fail("Expected SecurityException when streaming APK targets SIMP's own packageName")
        } catch (se: SecurityException) {
            assertTrue(se.message!!.contains(simpPkg))
        }

        // Decoy-LFH bypass PoC APK (unreferenced benign LFH before CD-referenced SIMP manifest) MUST ALSO be rejected!
        val decoySelfApk = buildDecoyLfhBypassApk("com.example.benign", simpPkg)
        httpServer.downloadableStreams["StreamInstall_DecoyLfh_1234"] = decoySelfApk
        try {
            engine.execute(
                "data.apps.install",
                json("""{"streamId":"StreamInstall_DecoyLfh_1234"}"""),
            )
            fail("Expected SecurityException on decoy-LFH self-package APK")
        } catch (se: SecurityException) {
            assertTrue(se.message!!.contains(simpPkg))
        }

        // Without PrivilegedBroker, install & uninstall fail cleanly with privilege_unavailable
        brokerAvailableForApps = false
        assertEquals("limited", engine.health().get("status").asString)
        try {
            engine.execute("data.apps.uninstall", json("""{"packageName":"org.mozilla.firefox"}"""))
            fail("Expected privilege_unavailable without uid 2000 broker")
        } catch (ise: IllegalStateException) {
            assertTrue(ise.message!!.contains("privilege_unavailable"))
        }

        // Fail-closed server grant check & local consent check + health.data transitions
        brokerAvailableForApps = true
        assertEquals("ready", engine.health().get("status").asString)

        setGrant(false)
        try {
            engine.execute("data.apps.list", json("{}"))
            fail("Expected SecurityException when server data grant is absent")
        } catch (_: SecurityException) {
        }

        setGrant(true)
        engine.setEnabled(false)
        assertEquals("disabled", engine.health().get("status").asString)
        try {
            engine.execute("data.apps.list", json("{}"))
            fail("Expected SecurityException when local user consent switch is off")
        } catch (_: SecurityException) {
        }
        assertNull(null)
    }

    @Test
    fun reliablePipeCallsCloseWithErrorBeforeCloseAndInstallerRejectsOnMidStreamOrPostValidZipFailure() {
        val validApk = buildApkBytes("com.example.reliable_pipe_app", 12, "1.2.0")
        val closeOrderLog = Collections.synchronizedList(ArrayList<String>())
        val committed = AtomicBoolean(false)
        val fsynced = AtomicBoolean(false)

        fun buildPipeBackedEngine(): DataEngine {
            val guard = DataSecurityGuard(simpPkg)
            val fs = JvmNioDataFileSystem()
            return DataEngine(
                securityGuard = guard,
                storage = object : DataStorage {
                    private var on = true
                    override fun isEnabled() = on
                    override fun setEnabled(value: Boolean) { on = value }
                },
                contactsRepository = DataContactsRepository(object : ContactsDataSource {
                    override fun hasReadPermission() = true
                    override fun hasWritePermission() = true
                    override fun queryAll(phoneFilter: String?) = emptyList<ContactRecord>()
                    override fun upsert(cmd: ContactsUpsertCommand) = throw UnsupportedOperationException()
                    override fun deleteByLookupKey(lookupKey: String) = false
                }),
                clipboardRepository = DataClipboardRepository(object : ClipboardBackend {
                    override fun read() = RawClipboardSnapshot(null, emptyList())
                    override fun write(text: String) {}
                }),
                filesRepository = DataFilesRepository(guard) { fs },
                appsRepository = DataAppsRepository(guard, object : AppsBackend {
                    override fun listInstalledPackages() = emptyList<InstalledAppSummary>()
                    override fun launchPackage(packageName: String) = null
                    override fun uninstallPackage(packageName: String, keepData: Boolean) {}
                }),
                contactsGrantedChecker = { true },
                privilegedReadyChecker = { true },
                storageAccessResolver = { "privileged" },
                brokerProvider = { null },
                fsProvider = { fs },
                apiLevelProvider = { 34 },
                baseHttpOverride = OkHttpClient(),
                endpointOverride = { path -> "http://127.0.0.1:$serverPort/$path" },
                deviceIdOverride = { deviceId },
                apiKeyOverride = { apiKey },
                serverGrantOverride = { true },
                reliablePipeFactoryOverride = {
                    createSimulatedAndroidReliablePipe(closeOrderLog, fsynced, committed)
                },
            ).also { it.grants(true) }
        }

        val engine = buildPipeBackedEngine()

        // Case 1: Stream writes 100% valid APK ZIP bytes, THEN hits Content-Length truncation!
        // Under the old AutoCloseOutputStream.use bug, close() latched Status.OK BEFORE closeWithError(),
        // causing the installer to see a valid ZIP + Status.OK and commit! Now closeWithError MUST win!
        closeOrderLog.clear()
        fsynced.set(false)
        committed.set(false)
        httpServer.truncatedStreams["StreamPipe_ValidZipTrunc_01"] = validApk to (validApk.size + 256)
        try {
            engine.execute(
                "data.apps.install",
                json("""{"streamId":"StreamPipe_ValidZipTrunc_01"}"""),
            )
            fail("Expected failure when HTTP stream truncates after writing valid ZIP bytes")
        } catch (_: Exception) {
        }
        assertTrue("Expected closeWithError to be recorded", closeOrderLog.isNotEmpty())
        assertEquals("closeWithError MUST run BEFORE any clean close!", "closeWithError", closeOrderLog[0])
        assertFalse("clean closeOk must never run on failed stream", closeOrderLog.contains("closeOk"))
        assertFalse("Session fsync must NOT run when reliable pipe reports writer error", fsynced.get())
        assertFalse("Session commit must NOT run when reliable pipe reports writer error", committed.get())

        // Case 2: Mid-stream HTTP socket cut halfway through the APK
        closeOrderLog.clear()
        fsynced.set(false)
        committed.set(false)
        httpServer.truncatedStreams["StreamPipe_MidCut_0000002"] = validApk.copyOf(validApk.size / 2) to validApk.size
        try {
            engine.execute(
                "data.apps.install",
                json("""{"streamId":"StreamPipe_MidCut_0000002"}"""),
            )
            fail("Expected failure on mid-stream HTTP drop")
        } catch (_: Exception) {
        }
        assertEquals("closeWithError", closeOrderLog[0])
        assertFalse(fsynced.get())
        assertFalse(committed.get())

        // Case 3: Clean end-to-end stream calls closeOk, passes checkError() + Central Directory check, and commits!
        closeOrderLog.clear()
        fsynced.set(false)
        committed.set(false)
        httpServer.downloadableStreams["StreamPipe_CleanOk_000003"] = validApk
        val okRes = engine.execute(
            "data.apps.install",
            json("""{"streamId":"StreamPipe_CleanOk_000003"}"""),
        )
        assertTrue(okRes.get("installed").asBoolean)
        assertEquals("com.example.reliable_pipe_app", okRes.get("packageName").asString)
        assertEquals(listOf("closeOk"), closeOrderLog.toList())
        assertTrue(fsynced.get())
        assertTrue(committed.get())

        engine.stop()
    }

    @Test
    fun pumpApkStreamOverReliablePipeCleansUpPipeAndAbortHookOnRejectedExecutionException() {
        val shutDownPool = java.util.concurrent.Executors.newSingleThreadExecutor()
        shutDownPool.shutdownNow()

        val readerClosed = AtomicBoolean(false)
        val writerFailed = AtomicBoolean(false)
        val writerFinishedCleanly = AtomicBoolean(false)
        val httpAborted = AtomicBoolean(false)
        val hookHistory = ArrayList<Boolean>() // true = registered, false = cleared (null)

        val trackingPipe = object : ReliableApkPipe {
            override fun writeChunk(buf: ByteArray, off: Int, len: Int) {
                fail("writeChunk must not be called when pool.submit rejects")
            }

            override fun finishWriterCleanly() {
                writerFinishedCleanly.set(true)
            }

            override fun failWriter(reason: String) {
                writerFailed.set(true)
            }

            override fun invokeBroker(allowDowngrade: Boolean, grantRuntimePermissions: Boolean): String =
                error("invokeBroker must not run on shut-down pool")

            override fun closeReaderQuietly() {
                readerClosed.set(true)
            }
        }

        try {
            DataStreamClient.pumpApkStreamOverReliablePipe(
                pool = shutDownPool,
                pipe = trackingPipe,
                httpInput = java.io.ByteArrayInputStream("apk-bytes".toByteArray()),
                declaredLength = 9L,
                allowDowngrade = false,
                grantRuntimePermissions = false,
                onAbortHttp = { httpAborted.set(true) },
                isAborted = { false },
                registerAbortHook = { hook -> hookHistory.add(hook != null) },
            )
            fail("Expected RejectedExecutionException when submitting to shut-down ExecutorService")
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            // expected
        }

        assertTrue("Reader FD must be closed on RejectedExecutionException", readerClosed.get())
        assertTrue("Writer FD must be failed/closed on RejectedExecutionException", writerFailed.get())
        assertFalse("Writer must NOT finish cleanly on RejectedExecutionException", writerFinishedCleanly.get())
        assertTrue("HTTP call must be aborted on RejectedExecutionException", httpAborted.get())
        assertEquals(
            "Abort hook must be registered then cleared with null in finally",
            listOf(true, false),
            hookHistory,
        )
    }

    /**
     * Faithfully models Android's `ParcelFileDescriptor.createReliablePipe()` single-latch status
     * socketpair (`mClosed`: first call among `close()` vs `closeWithError(msg)` wins and latches
     * `OK` vs `ERROR(msg)` permanently!) connected directly to
     * `PrivilegedPackageInstaller.stageAndInspectApk(...)` on the broker worker thread.
     */
    private fun createSimulatedAndroidReliablePipe(
        closeOrderLog: MutableList<String>,
        fsynced: AtomicBoolean,
        committed: AtomicBoolean,
    ): ReliableApkPipe {
        val pipedIn = PipedInputStream(65_536)
        val pipedOut = PipedOutputStream(pipedIn)
        val statusLock = Any()
        var statusLatched = false
        var latchedError: String? = null

        return object : ReliableApkPipe {
            override fun writeChunk(buf: ByteArray, off: Int, len: Int) {
                synchronized(statusLock) {
                    if (statusLatched) throw IOException("Pipe already closed")
                }
                pipedOut.write(buf, off, len)
            }

            override fun finishWriterCleanly() {
                synchronized(statusLock) {
                    if (!statusLatched) {
                        statusLatched = true
                        latchedError = null
                        closeOrderLog.add("closeOk")
                    }
                }
                pipedOut.flush()
                pipedOut.close()
            }

            override fun failWriter(reason: String) {
                synchronized(statusLock) {
                    if (!statusLatched) {
                        statusLatched = true
                        latchedError = reason
                        closeOrderLog.add("closeWithError")
                    }
                }
                try {
                    pipedOut.close()
                } catch (_: Throwable) {
                }
            }

            override fun invokeBroker(allowDowngrade: Boolean, grantRuntimePermissions: Boolean): String {
                val ppiClass = Class.forName("com.anytech.simp.privileged.PrivilegedPackageInstaller")
                val pipeSourceIface = Class.forName("com.anytech.simp.privileged.PrivilegedPackageInstaller\$PipeSource")
                val targetIface = Class.forName("com.anytech.simp.privileged.PrivilegedPackageInstaller\$ApkStagingTarget")
                val stageMethod = ppiClass.getDeclaredMethod(
                    "stageAndInspectApk",
                    pipeSourceIface,
                    targetIface,
                    Boolean::class.javaPrimitiveType,
                    java.io.File::class.java,
                    Int::class.javaPrimitiveType,
                    String::class.java,
                ).apply { isAccessible = true }

                val tmpDir = Files.createTempDirectory("simp-relpipe-stage-").toFile()
                val stagedFile = java.io.File(tmpDir, "base.apk")

                val pipeSourceProxy = Proxy.newProxyInstance(
                    pipeSourceIface.classLoader,
                    arrayOf(pipeSourceIface, Closeable::class.java),
                ) { _, method, _ ->
                    when (method.name) {
                        "inputStream" -> pipedIn
                        "checkError" -> {
                            val err = synchronized(statusLock) { latchedError }
                            if (err != null) throw IOException("Remote reliable pipe error: $err")
                            null
                        }
                        "close" -> {
                            pipedIn.close()
                            null
                        }
                        else -> null
                    }
                }

                val targetProxy = Proxy.newProxyInstance(
                    targetIface.classLoader,
                    arrayOf(targetIface),
                ) { _, method, _ ->
                    when (method.name) {
                        "openWrite" -> FileOutputStream(stagedFile)
                        "fsync" -> {
                            fsynced.set(true)
                            null
                        }
                        "openRead" -> FileInputStream(stagedFile)
                        else -> null
                    }
                }

                try {
                    val meta = try {
                        stageMethod.invoke(null, pipeSourceProxy, targetProxy, true, tmpDir, 10234, simpPkg)
                    } catch (ite: java.lang.reflect.InvocationTargetException) {
                        val cause = ite.targetException ?: ite
                        if (cause is SecurityException) throw cause
                        return JsonObject().apply {
                            addProperty("status", "failed")
                            addProperty("error", cause.message ?: cause.javaClass.simpleName)
                        }.toString()
                    }
                    committed.set(true)
                    val mc = meta.javaClass
                    val pkg = mc.getDeclaredField("packageName").apply { isAccessible = true }.get(meta) as String
                    val verCode = mc.getDeclaredField("versionCode").apply { isAccessible = true }.get(meta) as Long?
                    val verName = mc.getDeclaredField("versionName").apply { isAccessible = true }.get(meta) as String?
                    val total = mc.getDeclaredField("totalBytes").apply { isAccessible = true }.get(meta) as Long
                    return JsonObject().apply {
                        addProperty("status", "installed")
                        addProperty("packageName", pkg)
                        if (verName != null) addProperty("versionName", verName)
                        if (verCode != null) addProperty("versionCode", verCode)
                        addProperty("bytes", total)
                    }.toString()
                } finally {
                    tmpDir.deleteRecursively()
                }
            }

            override fun closeReaderQuietly() {
                try {
                    pipedIn.close()
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun buildDecoyLfhBypassApk(decoyPkg: String, realCdPkg: String): ByteArray {
        val decoyAxml = buildTestBinaryManifest(decoyPkg, 1, "1.0")
        val realAxml = buildTestBinaryManifest(realCdPkg, 99, "9.9")
        val nameBytes = "AndroidManifest.xml".toByteArray(StandardCharsets.UTF_8)

        fun lfhBytes(payload: ByteArray): ByteArray {
            val crc = CRC32().apply { update(payload) }.value
            return ByteBuffer.allocate(30 + nameBytes.size + payload.size).order(ByteOrder.LITTLE_ENDIAN).apply {
                putInt(0x04034b50)
                putShort(20); putShort((1 shl 11).toShort()); putShort(0); putShort(0); putShort(0)
                putInt(crc.toInt()); putInt(payload.size); putInt(payload.size)
                putShort(nameBytes.size.toShort()); putShort(0)
                put(nameBytes); put(payload)
            }.array()
        }

        val out = ByteArrayOutputStream()
        // Offset 0: unreferenced decoy LFH
        out.write(lfhBytes(decoyAxml))
        // Next: real LFH referenced by Central Directory
        val realOffset = out.size()
        out.write(lfhBytes(realAxml))
        val cdOffset = out.size()
        val realCrc = CRC32().apply { update(realAxml) }.value
        val cdRec = ByteBuffer.allocate(46 + nameBytes.size).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(0x02014b50)
            putShort(20); putShort(20); putShort((1 shl 11).toShort()); putShort(0); putShort(0); putShort(0)
            putInt(realCrc.toInt()); putInt(realAxml.size); putInt(realAxml.size)
            putShort(nameBytes.size.toShort()); putShort(0); putShort(0); putShort(0); putShort(0)
            putInt(0); putInt(realOffset)
            put(nameBytes)
        }.array()
        out.write(cdRec)
        val eocd = ByteBuffer.allocate(22).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(0x06054b50)
            putShort(0); putShort(0); putShort(1); putShort(1)
            putInt(cdRec.size); putInt(cdOffset); putShort(0)
        }.array()
        out.write(eocd)
        return out.toByteArray()
    }

    private fun buildApkBytes(pkg: String, versionCode: Int, versionName: String): ByteArray {
        val axml = buildTestBinaryManifest(pkg, versionCode, versionName)
        val bos = ByteArrayOutputStream()
        ZipOutputStream(bos).use { zos ->
            zos.putNextEntry(ZipEntry("AndroidManifest.xml"))
            zos.write(axml)
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("classes.dex"))
            zos.write(ByteArray(32_768) { (it and 0xFF).toByte() })
            zos.closeEntry()
        }
        return bos.toByteArray()
    }

    private fun buildTestBinaryManifest(packageName: String, versionCode: Int, versionName: String): ByteArray {
        val strings = listOf(
            "versionCode",
            "versionName",
            "package",
            "http://schemas.android.com/apk/res/android",
            "manifest",
            packageName,
            versionName,
        )
        val resIds = intArrayOf(0x0101021b, 0x0101021c)

        val encodedStrings = ByteArrayOutputStream()
        val offsets = IntArray(strings.size)
        for (i in strings.indices) {
            offsets[i] = encodedStrings.size()
            val s = strings[i]
            val utf8 = s.toByteArray(StandardCharsets.UTF_8)
            encodedStrings.write(s.length)
            encodedStrings.write(utf8.size)
            encodedStrings.write(utf8)
            encodedStrings.write(0)
        }
        while (encodedStrings.size() % 4 != 0) encodedStrings.write(0)
        val strBlob = encodedStrings.toByteArray()
        val spStringsStart = 28 + strings.size * 4
        val spSize = spStringsStart + strBlob.size
        val spChunk = ByteBuffer.allocate(spSize).order(ByteOrder.LITTLE_ENDIAN).apply {
            putShort(0x0001.toShort())
            putShort(28.toShort())
            putInt(spSize)
            putInt(strings.size)
            putInt(0)
            putInt(1 shl 8)
            putInt(spStringsStart)
            putInt(0)
            for (o in offsets) putInt(o)
            put(strBlob)
        }.array()

        val rmSize = 8 + resIds.size * 4
        val rmChunk = ByteBuffer.allocate(rmSize).order(ByteOrder.LITTLE_ENDIAN).apply {
            putShort(0x0180.toShort())
            putShort(8.toShort())
            putInt(rmSize)
            for (id in resIds) putInt(id)
        }.array()

        val elSize = 16 + 20 + (3 * 20)
        val elChunk = ByteBuffer.allocate(elSize).order(ByteOrder.LITTLE_ENDIAN).apply {
            putShort(0x0102.toShort())
            putShort(16.toShort())
            putInt(elSize)
            putInt(2)
            putInt(-1)
            putInt(-1)
            putInt(4) // "manifest"
            putShort(20.toShort())
            putShort(20.toShort())
            putShort(3.toShort())
            putShort(0); putShort(0); putShort(0)

            // package
            putInt(-1); putInt(2); putInt(5); putShort(8.toShort()); put(0); put(0x03.toByte()); putInt(5)
            // versionCode
            putInt(3); putInt(0); putInt(-1); putShort(8.toShort()); put(0); put(0x10.toByte()); putInt(versionCode)
            // versionName
            putInt(3); putInt(1); putInt(6); putShort(8.toShort()); put(0); put(0x03.toByte()); putInt(6)
        }.array()

        val total = 8 + spChunk.size + rmChunk.size + elChunk.size
        return ByteBuffer.allocate(total).order(ByteOrder.LITTLE_ENDIAN).apply {
            putShort(0x0003.toShort())
            putShort(8.toShort())
            putInt(total)
            put(spChunk)
            put(rmChunk)
            put(elChunk)
        }.array()
    }
}
