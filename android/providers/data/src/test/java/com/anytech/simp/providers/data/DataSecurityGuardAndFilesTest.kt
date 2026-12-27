package com.anytech.simp.providers.data

import com.anytech.simp.core.CapabilityProvider
import com.anytech.simp.core.CommandVerifier
import com.anytech.simp.core.JournalRecords
import com.anytech.simp.privileged.PrivilegedBroker
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.topjohnwu.superuser.nio.ExtendedFile
import com.topjohnwu.superuser.nio.FileSystemManager
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.FileFilter
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.FilenameFilter
import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.nio.channels.FileChannel
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class DataSecurityGuardAndFilesTest {
    private val simpPkg = "com.anytech.simp.dev"
    private val deviceId = "6af4dfea-6ee9-4714-b8c0-e843845adabc"
    private val apiKey = "sk_test_device_stream_key"
    private val streamIdA = "StreamToken_Alpha_123456"
    private val streamIdB = "StreamToken_Bravo_123456"

    private lateinit var tempRoot: Path
    private lateinit var simpPrivateCeDir: Path
    private lateinit var simpPrivateDeDir: Path
    private lateinit var publicDir: Path
    private lateinit var fs: DataFileSystem
    private lateinit var guard: DataSecurityGuard
    private lateinit var httpServer: EmbeddedStreamTestServer
    private var serverPort: Int = 0

    @Before
    fun setUp() {
        tempRoot = Files.createTempDirectory("simp-data-files-test-")
        simpPrivateCeDir = Files.createDirectories(tempRoot.resolve("private_ce_data"))
        simpPrivateDeDir = Files.createDirectories(tempRoot.resolve("private_de_data"))
        publicDir = Files.createDirectories(tempRoot.resolve("public_sdcard"))

        Files.createDirectories(simpPrivateCeDir.resolve("shared_prefs"))
        Files.write(simpPrivateCeDir.resolve("shared_prefs/PREF.xml"), "<map><string name=\"apiKey\">secret</string></map>".toByteArray())

        fs = JvmNioDataFileSystem(isPrivileged = false)
        guard = DataSecurityGuard(
            selfPackage = simpPkg,
            extraProtectedDirs = listOf(simpPrivateCeDir.toString(), simpPrivateDeDir.toString()),
        )

        httpServer = EmbeddedStreamTestServer(expectedApiKey = apiKey)
        serverPort = httpServer.port
    }

    @After
    fun tearDown() {
        if (::httpServer.isInitialized) {
            httpServer.close()
        }
        if (::tempRoot.isInitialized) {
            deleteHostTreeForCleanup(tempRoot)
        }
    }

    private fun buildEngine(enabledInitial: Boolean = true, grantedInitial: Boolean = true): DataEngine {
        var enabledState = enabledInitial
        val storage = object : DataStorage {
            override fun isEnabled(): Boolean = enabledState
            override fun setEnabled(value: Boolean) {
                enabledState = value
            }
        }
        var serverGranted = grantedInitial
        return DataEngine(
            securityGuard = guard,
            storage = storage,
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
            privilegedReadyChecker = { false },
            storageAccessResolver = { "all_files" },
            brokerProvider = { null },
            fsProvider = { fs },
            apiLevelProvider = { 34 },
            baseHttpOverride = OkHttpClient(),
            endpointOverride = { path -> "http://127.0.0.1:$serverPort/$path" },
            deviceIdOverride = { deviceId },
            apiKeyOverride = { apiKey },
            serverGrantOverride = { serverGranted },
        ).also { it.grants(grantedInitial) }
    }

    private fun json(raw: String): JsonObject = JsonParser.parseString(raw).asJsonObject

    @Test
    fun blocksAllLexicalAndSymlinkEscapesIntoSimpPrivateDirectoriesAcrossAllSixFileCommands() {
        val engine = buildEngine()

        // 1. Symlink inside publicDir pointing directly to SIMP's real private shared_prefs directory
        val linkToSimpPrefs = publicDir.resolve("link_to_simp_prefs")
        Files.createSymbolicLink(linkToSimpPrefs, simpPrivateCeDir.resolve("shared_prefs"))

        // 2. Chained symlink (linkA -> linkB -> simpPrivateDeDir)
        val linkB = publicDir.resolve("hop_b")
        val linkA = publicDir.resolve("hop_a")
        Files.createSymbolicLink(linkB, simpPrivateDeDir)
        Files.createSymbolicLink(linkA, linkB)

        // 3. Dangling symlink pointing to /data/data/<simpPkg>/shared_prefs
        val danglingAndroidLink = publicDir.resolve("dangling_android_data")
        Files.createSymbolicLink(danglingAndroidLink, Paths.get("/data/data/$simpPkg/shared_prefs"))

        val forbiddenPaths = listOf(
            "/data/data/$simpPkg",
            "/data/data/$simpPkg/shared_prefs/PREF.xml",
            "/sdcard/../data/data/$simpPkg/shared_prefs/PREF.xml",
            "/data/user/0/$simpPkg",
            "/data/user/0/$simpPkg/databases/journal.db",
            "/data/user_de/10/$simpPkg/files/adb_key",
            "/data/misc/profiles/cur/0/$simpPkg/primary.prof",
            "/data/misc/profiles/ref/$simpPkg/primary.prof",
            simpPrivateCeDir.toString(),
            simpPrivateCeDir.resolve("shared_prefs/PREF.xml").toString(),
            linkToSimpPrefs.toString(),
            linkToSimpPrefs.resolve("PREF.xml").toString(),
            // Non-existent child under a symlink pointing into SIMP's private dir!
            linkToSimpPrefs.resolve("brand_new_injected.xml").toString(),
            linkA.resolve("future_subdir/evil.bin").toString(),
            danglingAndroidLink.resolve("PREF.xml").toString(),
            danglingAndroidLink.resolve("nonexistent_new.xml").toString(),
        )

        httpServer.downloadableStreams[streamIdA] = "pwn".toByteArray()

        for (badPath in forbiddenPaths) {
            val commands = listOf(
                "data.files.list" to json("""{"path":"$badPath"}"""),
                "data.files.stat" to json("""{"path":"$badPath"}"""),
                "data.files.mkdir" to json("""{"path":"$badPath","parents":true}"""),
                "data.files.delete" to json("""{"path":"$badPath","recursive":true}"""),
                "data.files.pull" to json("""{"path":"$badPath","streamId":"$streamIdA"}"""),
                "data.files.push" to json("""{"path":"$badPath","streamId":"$streamIdA"}"""),
            )
            for ((cmdType, params) in commands) {
                try {
                    engine.execute(cmdType, params)
                    fail("Expected SecurityException on $cmdType targeting $badPath")
                } catch (_: SecurityException) {
                    // Expected!
                }
            }
        }

        // Verify SIMP's actual PREF.xml was never deleted or altered.
        assertTrue(Files.exists(simpPrivateCeDir.resolve("shared_prefs/PREF.xml")))
    }

    @Test
    fun recursiveDeleteBlocksProtectedRootsAndUnlinksDirectorySymlinksWithoutFollowingThem() {
        val engine = buildEngine()

        // Symlink alias pointing to /sdcard: recursive delete MUST reject canonical protected root!
        val sdcardAlias = publicDir.resolve("sdcard_alias")
        Files.createSymbolicLink(sdcardAlias, Paths.get("/sdcard"))
        try {
            engine.execute(
                "data.files.delete",
                json("""{"path":"$sdcardAlias","recursive":true}"""),
            )
            fail("Expected SecurityException on recursive delete of symlink resolving to /sdcard")
        } catch (_: SecurityException) {
        }

        // Create external ValuableDir with precious.txt, and WorkspaceDir containing a symlink to ValuableDir.
        val valuableDir = Files.createDirectories(publicDir.resolve("valuable_target"))
        val preciousFile = valuableDir.resolve("precious.txt")
        Files.write(preciousFile, "do-not-touch".toByteArray())

        val workspaceDir = Files.createDirectories(publicDir.resolve("workspace_to_wipe"))
        Files.write(workspaceDir.resolve("temp.txt"), "delete-me".toByteArray())
        val nestedDir = Files.createDirectories(workspaceDir.resolve("nested"))
        Files.createSymbolicLink(nestedDir.resolve("symlink_to_valuable"), valuableDir)

        // Non-recursive delete on non-empty workspaceDir fails cleanly.
        try {
            engine.execute(
                "data.files.delete",
                json("""{"path":"$workspaceDir","recursive":false}"""),
            )
            fail("Expected failure when deleting non-empty directory with recursive=false")
        } catch (_: Exception) {
        }
        assertTrue(Files.exists(workspaceDir))

        // Recursive delete wipes workspaceDir & unlinks symlink_to_valuable WITHOUT deleting preciousFile!
        val delRes = engine.execute(
            "data.files.delete",
            json("""{"path":"$workspaceDir","recursive":true}"""),
        )
        assertTrue(delRes.get("deleted").asBoolean)
        assertFalse(Files.exists(workspaceDir))
        assertTrue("Expected symlink target directory to remain untouched", Files.exists(valuableDir))
        assertTrue("Expected file inside symlinked directory to remain untouched", Files.exists(preciousFile))
        assertEquals("do-not-touch", String(Files.readAllBytes(preciousFile)))
    }

    @Test
    fun executesListStatMkdirDeletePullAndPushWithSha256ParityEmptyFilesAndTruncationCleanup() {
        val engine = buildEngine()

        // 1. mkdir (parents=true idempotency, parents=false behavior)
        val createdDir = publicDir.resolve("exports/2026/reports")
        val mk1 = engine.execute("data.files.mkdir", json("""{"path":"$createdDir","parents":true}"""))
        assertTrue(mk1.get("created").asBoolean)
        val mk2 = engine.execute("data.files.mkdir", json("""{"path":"$createdDir","parents":true}"""))
        assertFalse(mk2.get("created").asBoolean)

        // 2. Push a 200 KiB multi-chunk binary file and verify SHA-256 + size parity
        val payload200k = ByteArray(200_000) { ((it * 73 + 19) and 0xFF).toByte() }
        val expectedSha200k = sha256Hex(payload200k)
        httpServer.downloadableStreams[streamIdA] = payload200k

        val remoteBin = createdDir.resolve("dataset.bin")
        val pushRes = engine.execute(
            "data.files.push",
            json("""{"path":"$remoteBin","streamId":"$streamIdA","mode":"create_new"}"""),
        )
        assertEquals(remoteBin.toString(), pushRes.get("path").asString)
        assertEquals(streamIdA, pushRes.get("streamId").asString)
        assertEquals(payload200k.size.toLong(), pushRes.get("size").asLong)
        assertEquals(expectedSha200k, pushRes.get("sha256").asString)
        assertEquals("create_new", pushRes.get("mode").asString)
        assertArrayEquals(payload200k, Files.readAllBytes(remoteBin))

        // create_new on existing file MUST fail without overwriting
        httpServer.downloadableStreams["StreamToken_CreateDup_1234"] = "different".toByteArray()
        try {
            engine.execute(
                "data.files.push",
                json("""{"path":"$remoteBin","streamId":"StreamToken_CreateDup_1234","mode":"create_new"}"""),
            )
            fail("Expected create_new to reject existing destination file")
        } catch (_: IllegalStateException) {
        }
        assertArrayEquals(payload200k, Files.readAllBytes(remoteBin))

        // 3. Pull the 200 KiB file back over HTTP PUT and verify SHA-256 + size parity
        val pullRes = engine.execute(
            "data.files.pull",
            json("""{"path":"$remoteBin","streamId":"$streamIdB"}"""),
        )
        assertEquals(payload200k.size.toLong(), pullRes.get("size").asLong)
        assertEquals(expectedSha200k, pullRes.get("sha256").asString)
        assertArrayEquals(payload200k, httpServer.uploadedStreams[streamIdB])

        // 4. 0-byte empty file push and pull
        val emptySha = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
        val emptyFile = createdDir.resolve("empty.txt")
        httpServer.downloadableStreams["StreamToken_EmptyPush_1234"] = ByteArray(0)
        val emptyPush = engine.execute(
            "data.files.push",
            json("""{"path":"$emptyFile","streamId":"StreamToken_EmptyPush_1234"}"""),
        )
        assertEquals(0L, emptyPush.get("size").asLong)
        assertEquals(emptySha, emptyPush.get("sha256").asString)

        val emptyPull = engine.execute(
            "data.files.pull",
            json("""{"path":"$emptyFile","streamId":"StreamToken_EmptyPull_1234"}"""),
        )
        assertEquals(0L, emptyPull.get("size").asLong)
        assertEquals(emptySha, emptyPull.get("sha256").asString)
        assertEquals(0, httpServer.uploadedStreams["StreamToken_EmptyPull_1234"]!!.size)

        // 5. Mid-stream truncation during overwrite push: leaves original file intact & zero .part files!
        httpServer.truncatedStreams["StreamToken_Truncated_1234"] = ByteArray(24_000) { 0x7F } to 100_000
        try {
            engine.execute(
                "data.files.push",
                json("""{"path":"$remoteBin","streamId":"StreamToken_Truncated_1234","mode":"overwrite"}"""),
            )
            fail("Expected IOException on mid-stream HTTP truncation")
        } catch (_: Exception) {
        }
        // Original 200 KiB file is untouched, and no .simp-push-*.part staging file leaked!
        assertArrayEquals(payload200k, Files.readAllBytes(remoteBin))
        val remainingNames = Files.list(createdDir).use { s -> s.map { it.fileName.toString() }.toArray() }
        assertFalse(
            "Expected zero staging .part files left behind",
            remainingNames.any { it.toString().endsWith(".part") },
        )

        // 6. stat & list (including broken symlink and 100 KiB frame budget guard)
        val brokenLink = createdDir.resolve("broken_link")
        Files.createSymbolicLink(brokenLink, createdDir.resolve("does_not_exist_target"))
        val statBroken = engine.execute("data.files.stat", json("""{"path":"$brokenLink"}"""))
        assertTrue(statBroken.get("exists").asBoolean)
        assertEquals("symlink", statBroken.get("type").asString)

        val statMissing = engine.execute("data.files.stat", json("""{"path":"${createdDir.resolve("missing.xyz")}"}"""))
        assertFalse(statMissing.get("exists").asBoolean)

        // Populate 450 long-named files to trigger 100 KiB inner result budget truncation safely
        val crowdedDir = Files.createDirectories(publicDir.resolve("crowded"))
        val padding = "long_filename_segment_".repeat(8) // 176 chars per filename
        for (i in 0 until 450) {
            Files.write(crowdedDir.resolve("${String.format("%04d", i)}_$padding.dat"), ByteArray(1))
        }
        val listCrowded = engine.execute(
            "data.files.list",
            json("""{"path":"$crowdedDir","limit":500,"offset":0}"""),
        )
        assertTrue("Expected 100 KiB budget truncation on 450 long entries", listCrowded.get("truncated").asBoolean)
        assertTrue(listCrowded.get("hasMore").asBoolean)
        assertTrue(listCrowded.get("count").asInt in 1..449)
        val framed = JournalRecords.buildResult("b7ceac64-de1d-42fc-bddb-e8f659676987", "succeeded", null, listCrowded)
        assertTrue(
            "Wire result frame must fit inside 131072-byte limit",
            DataValidation.utf8ByteLength(framed) <= JournalRecords.MAX_RESULT_BYTES,
        )

        // Worst-case JSON/HTML-escaped 4,000+ char cmd.path (where <, >, &, =, ' expand 6x to \u00XX
        // in Gson output): entriesByteBudget MUST still keep the inner result <= 100 KiB!
        val escapedSegment = "<<<>>>&&&==='''/.." // 18 ASCII bytes -> ~93 JSON-escaped bytes, normalizes to "."
        val repeatedSegments = List(200) { escapedSegment }.joinToString("/")
        val worstCaseEscapedPath = "$crowdedDir/$repeatedSegments"
        assertTrue(worstCaseEscapedPath.length in 3600..4096)
        val listWorstEscaped = engine.execute(
            "data.files.list",
            JsonObject().apply {
                addProperty("path", worstCaseEscapedPath)
                addProperty("limit", 500)
                addProperty("offset", 0)
            },
        )
        assertTrue(listWorstEscaped.get("truncated").asBoolean)
        assertTrue(
            "Inner result with 6x JSON-escaped cmd.path must stay <= 100 KiB (${DataValidation.MAX_INNER_RESULT_BYTES} bytes), got ${DataValidation.utf8ByteLength(listWorstEscaped)}",
            DataValidation.utf8ByteLength(listWorstEscaped) <= DataValidation.MAX_INNER_RESULT_BYTES,
        )
    }

    @Test
    fun revokingDataGrantAbortsInFlightStreamImmediatelyAndCleansUpStagingFile() {
        val engine = buildEngine()
        val stallId = "StreamToken_Stalling_12345"
        val releaseServerLatch = CountDownLatch(1)
        val streamStartedLatch = CountDownLatch(1)
        httpServer.stallingStreams[stallId] = releaseServerLatch
        httpServer.stalledStreamStarted[stallId] = streamStartedLatch

        val targetPath = publicDir.resolve("aborted_download.bin")
        val callbackError = AtomicReference<String?>(null)
        val doneLatch = CountDownLatch(1)

        engine.executeAsync(
            "data.files.push",
            json("""{"path":"$targetPath","streamId":"$stallId","mode":"overwrite"}"""),
            object : CapabilityProvider.ResultCallback {
                override fun succeeded(result: JsonObject) {
                    doneLatch.countDown()
                }

                override fun failed(error: String) {
                    callbackError.set(error)
                    doneLatch.countDown()
                }
            },
        )

        assertTrue("Expected stalled GET to write partial chunk", streamStartedLatch.await(2, TimeUnit.SECONDS))
        // Revoke server "data" grant while stream is actively stalled mid-body!
        engine.grants(false)

        try {
            assertTrue("Expected in-flight stream to abort promptly on grant revocation", doneLatch.await(2, TimeUnit.SECONDS))
            assertTrue(callbackError.get() != null)
            assertFalse(Files.exists(targetPath))
            val leakedParts = Files.list(publicDir).use { s ->
                s.filter { it.fileName.toString().endsWith(".part") }.count()
            }
            assertEquals(0L, leakedParts)
        } finally {
            releaseServerLatch.countDown()
        }
    }

    @Test
    fun defeatsPostRendezvousSymlinkSwapToctouOnPushOverwritePushAppendAndPullAndDisablesRedirects() {
        val engine = buildEngine()
        val originalPrefBytes = Files.readAllBytes(simpPrivateCeDir.resolve("shared_prefs/PREF.xml"))

        // 1. Overwrite push: swap parent directory to a symlink into SIMP private shared_prefs during HTTP rendezvous!
        val swapOverwriteDir = Files.createDirectories(publicDir.resolve("toctou_overwrite_dir"))
        val swapOverwriteTarget = swapOverwriteDir.resolve("PREF.xml")
        val overwriteStreamId = "StreamToken_ToctouOw_12345"
        httpServer.downloadableStreams[overwriteStreamId] = "clobbered".toByteArray()
        httpServer.preGetResponseHooks[overwriteStreamId] = {
            Files.deleteIfExists(swapOverwriteDir)
            Files.createSymbolicLink(swapOverwriteDir, simpPrivateCeDir.resolve("shared_prefs"))
        }
        try {
            engine.execute(
                "data.files.push",
                json("""{"path":"$swapOverwriteTarget","streamId":"$overwriteStreamId","mode":"overwrite"}"""),
            )
            fail("Expected post-rendezvous symlink swap to fail closed on overwrite push")
        } catch (_: SecurityException) {
        }
        assertArrayEquals(originalPrefBytes, Files.readAllBytes(simpPrivateCeDir.resolve("shared_prefs/PREF.xml")))

        // 2. Append push: swap destination file to a symlink pointing to SIMP's PREF.xml during HTTP rendezvous!
        val swapAppendFile = publicDir.resolve("toctou_append_target.xml")
        Files.write(swapAppendFile, "benign".toByteArray())
        val appendStreamId = "StreamToken_ToctouAp_12345"
        httpServer.downloadableStreams[appendStreamId] = "appended-evil".toByteArray()
        httpServer.preGetResponseHooks[appendStreamId] = {
            Files.deleteIfExists(swapAppendFile)
            Files.createSymbolicLink(swapAppendFile, simpPrivateCeDir.resolve("shared_prefs/PREF.xml"))
        }
        try {
            engine.execute(
                "data.files.push",
                json("""{"path":"$swapAppendFile","streamId":"$appendStreamId","mode":"append"}"""),
            )
            fail("Expected post-rendezvous symlink swap to fail closed on append push")
        } catch (_: SecurityException) {
        }
        assertArrayEquals(originalPrefBytes, Files.readAllBytes(simpPrivateCeDir.resolve("shared_prefs/PREF.xml")))

        // 3. Pull: swap regular file to a symlink pointing to SIMP's PREF.xml after pre-check / Expect: 100-continue!
        val swapPullFile = publicDir.resolve("toctou_pull_target.xml")
        Files.write(swapPullFile, ByteArray(originalPrefBytes.size) { 'x'.code.toByte() })
        val pullStreamId = "StreamToken_ToctouPl_12345"
        // Swap right after pullFile passes pre-check by wrapping fs.getFile or swapping before RequestBody.writeTo:
        val realFs = fs
        var getFileCalls = 0
        fs = object : DataFileSystem by realFs {
            override fun getFile(path: String): DataFileNode {
                val n = realFs.getFile(path)
                if (path == swapPullFile.toString()) {
                    getFileCalls++
                    if (getFileCalls == 2) {
                        // Initial assertPathAllowed(1) + pullFile's fs.getFile(2); return wrapper that swaps right after initialSize read!
                        return object : DataFileNode by n {
                            override fun length(): Long {
                                val len = n.length()
                                Files.deleteIfExists(swapPullFile)
                                Files.createSymbolicLink(swapPullFile, simpPrivateCeDir.resolve("shared_prefs/PREF.xml"))
                                return len
                            }
                        }
                    }
                }
                return n
            }
        }
        try {
            engine.execute(
                "data.files.pull",
                json("""{"path":"$swapPullFile","streamId":"$pullStreamId"}"""),
            )
            fail("Expected RequestBody.writeTo symlink swap to fail closed on pull")
        } catch (_: Exception) {
        } finally {
            fs = realFs
        }
        assertFalse("Private PREF.xml must never be uploaded", httpServer.uploadedStreams.containsKey(pullStreamId))

        val streamClient = engine.peekStreamClientForTest()!!
        assertFalse(streamClient.streamHttp.followRedirects)
        assertFalse(streamClient.streamHttp.followSslRedirects)
    }

    @Test
    fun appendPushRollsBackViaRealLibsuDataFileSystemAndPrivilegedBrokerWithAsyncPipeDrainBarrier() {
        // Wire the REAL LibsuDataFileSystem -> LibsuNode.truncate -> REAL PrivilegedBroker.truncateFile
        // PLUS an asynchronous background O_APPEND pipe drain matching libsu:nio FileSystemService.openWriteStream!
        val brokerTruncateCalls = AtomicInteger(0)
        val openHandlePaths = java.util.concurrent.ConcurrentHashMap<FileChannel, String>()
        val realBroker = PrivilegedBroker.createForTest(
            10234,
            simpPkg,
            object : PrivilegedBroker.TruncateSyscalls<FileChannel> {
                override fun callingUid(): Int = 10234
                override fun readSymlinkTargetOrNull(path: String): String? {
                    val p = Paths.get(path)
                    return if (Files.isSymbolicLink(p)) Files.readSymbolicLink(p).toString() else null
                }

                override fun openWriteNoFollow(path: String): FileChannel {
                    val p = Paths.get(path)
                    if (Files.isSymbolicLink(p)) {
                        throw SecurityException("Refusing to truncate symbolic link: $path")
                    }
                    val ch = FileChannel.open(p, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)
                    openHandlePaths[ch] = p.toRealPath().toString()
                    return ch
                }

                override fun isRegularFile(handle: FileChannel): Boolean = handle.isOpen

                override fun resolveOpenHandlePath(handle: FileChannel): String? = openHandlePaths[handle]

                override fun ftruncate(handle: FileChannel, size: Long) {
                    brokerTruncateCalls.incrementAndGet()
                    handle.truncate(size)
                }

                override fun close(handle: FileChannel) {
                    openHandlePaths.remove(handle)
                    handle.close()
                }
            },
            listOf(simpPrivateCeDir.toString(), simpPrivateDeDir.toString()),
        )

        val streamPool = Executors.newCachedThreadPool()
        val drainFinishedLatchRef = AtomicReference<CountDownLatch?>(null)

        val simulatedRemoteManager = object : FileSystemManager() {
            override fun getFile(pathname: String): ExtendedFile =
                SimulatedRemoteExtendedFile(pathname, streamPool, drainFinishedLatchRef)

            override fun getFile(parent: String?, child: String): ExtendedFile =
                SimulatedRemoteExtendedFile(
                    if (parent.isNullOrEmpty()) child else "$parent/$child",
                    streamPool,
                    drainFinishedLatchRef,
                )

            override fun openChannel(file: File, mode: Int): FileChannel {
                throw AssertionError(
                    "RemoteFileChannel openChannel() fails with EACCES under uid 2000 and must NEVER be invoked!"
                )
            }
        }

        // Unwrapped production LibsuDataFileSystem wired directly to real PrivilegedBroker!
        fs = LibsuDataFileSystem(
            manager = simulatedRemoteManager,
            isPrivileged = true,
            broker = realBroker,
        )
        assertTrue(fs.isPrivileged)

        val engine = buildEngine()
        try {
            // 1. Existing file with initial bytes + clean append over async pipe
            val logFile = publicDir.resolve("audit_trail.log")
            val initialBytes = "line-1:genesis\n".toByteArray()
            Files.write(logFile, initialBytes)

            val validAppend = "line-2:committed\n".toByteArray()
            httpServer.downloadableStreams["StreamAppend_Clean_12345"] = validAppend
            val cleanRes = engine.execute(
                "data.files.push",
                json("""{"path":"$logFile","streamId":"StreamAppend_Clean_12345","mode":"append"}"""),
            )
            assertEquals(validAppend.size.toLong(), cleanRes.get("size").asLong)
            val committedSnapshot = initialBytes + validAppend
            assertArrayEquals(committedSnapshot, Files.readAllBytes(logFile))
            assertEquals(0, brokerTruncateCalls.get())

            // 2. Mid-stream HTTP truncation during privileged async-pipe append MUST:
            //    (a) wait for streamPool to finish draining the 18,432 pipe bytes,
            //    (b) invoke LibsuNode.truncate -> PrivilegedBroker.truncateFile(logFile, committedSnapshot.size),
            //    (c) leave exact committedSnapshot bytes even after streamPool thread exits completely!
            httpServer.truncatedStreams["StreamAppend_Trunc_12345"] = ByteArray(18_432) { 0x58 } to 90_000
            try {
                engine.execute(
                    "data.files.push",
                    json("""{"path":"$logFile","streamId":"StreamAppend_Trunc_12345","mode":"append"}"""),
                )
                fail("Expected IOException on mid-stream truncated privileged append")
            } catch (_: Exception) {
            }
            assertTrue(
                "Background streamPool drain must have completed before rollback returned",
                drainFinishedLatchRef.get()!!.await(2, TimeUnit.SECONDS),
            )
            assertTrue(
                "LibsuNode.truncate must invoke real PrivilegedBroker.truncateFile",
                brokerTruncateCalls.get() >= 1,
            )
            assertEquals(
                "Expected privileged append rollback to exact pre-append byte length",
                committedSnapshot.size.toLong(),
                Files.size(logFile),
            )
            assertArrayEquals(committedSnapshot, Files.readAllBytes(logFile))

            // 3. Direct LibsuNode.truncate check against SIMP private dir MUST fail closed with SecurityException!
            val privatePrefNode = fs.getFile(simpPrivateCeDir.resolve("shared_prefs/PREF.xml").toString())
            try {
                privatePrefNode.truncate(0L)
                fail("Expected SecurityException when LibsuNode.truncate targets SIMP private file")
            } catch (_: SecurityException) {
            }
            assertTrue(Files.size(simpPrivateCeDir.resolve("shared_prefs/PREF.xml")) > 10L)

            // 4. Mid-stream failure on brand-new file in privileged append mode drains & deletes the partial file
            val brandNewAppendFile = publicDir.resolve("brand_new_failed_append.log")
            httpServer.truncatedStreams["StreamAppend_NewTrunc_123"] = ByteArray(8_192) { 0x33 } to 40_000
            try {
                engine.execute(
                    "data.files.push",
                    json("""{"path":"$brandNewAppendFile","streamId":"StreamAppend_NewTrunc_123","mode":"append"}"""),
                )
                fail("Expected IOException on truncated append to new file")
            } catch (_: Exception) {
            }
            assertTrue(drainFinishedLatchRef.get()!!.await(2, TimeUnit.SECONDS))
            assertFalse("Expected partial newly-created append file to be removed", Files.exists(brandNewAppendFile))

            // 5. engine.stop() shuts down streamClient (and its brokerCallPool), and restart allocates a fresh client
            val firstClient = engine.peekStreamClientForTest()
            assertTrue(firstClient != null && !firstClient.isShutdown)
            engine.stop()
            assertTrue("Expected DataEngine.stop() to invoke DataStreamClient.shutdown()", firstClient!!.isShutdown)
            assertEquals(null, engine.peekStreamClientForTest())

            engine.grants(true)
            httpServer.downloadableStreams["StreamAfterRestart_12345"] = "restarted-ok".toByteArray()
            val afterRestart = publicDir.resolve("after_restart.txt")
            val restartPush = engine.execute(
                "data.files.push",
                json("""{"path":"$afterRestart","streamId":"StreamAfterRestart_12345"}"""),
            )
            assertEquals(12L, restartPush.get("size").asLong)
            val secondClient = engine.peekStreamClientForTest()
            assertTrue(secondClient != null && secondClient !== firstClient && !secondClient.isShutdown)
        } finally {
            streamPool.shutdownNow()
        }
    }

    /**
     * Host-JVM [ExtendedFile] modeling `libsu:nio`'s `RemoteFile` + `FileSystemService` without
     * Android `Os.lstat` stubs (`Files.isSymbolicLink` for `lstat`, and async `streamPool`
     * `O_APPEND` pipe draining for `newOutputStream(append = true)`).
     */
    private class SimulatedRemoteExtendedFile(
        pathname: String,
        private val streamPool: ExecutorService,
        private val drainLatchRef: AtomicReference<CountDownLatch?>,
    ) : ExtendedFile(pathname) {
        override fun isBlock(): Boolean = false
        override fun isCharacter(): Boolean = false
        override fun isSymlink(): Boolean = Files.isSymbolicLink(toPath())
        override fun isNamedPipe(): Boolean = false
        override fun isSocket(): Boolean = false

        override fun createNewLink(existing: String): Boolean = try {
            Files.createLink(toPath(), Paths.get(existing))
            true
        } catch (_: FileAlreadyExistsException) {
            false
        }

        override fun createNewSymlink(target: String): Boolean = try {
            Files.createSymbolicLink(toPath(), Paths.get(target))
            true
        } catch (_: FileAlreadyExistsException) {
            false
        }

        override fun newInputStream(): InputStream = FileInputStream(this)

        override fun newOutputStream(append: Boolean): OutputStream {
            if (!append) return FileOutputStream(this, false)
            val pipeIn = PipedInputStream(65_536)
            val pipeOut = PipedOutputStream(pipeIn)
            // Open O_APPEND file descriptor immediately (matching FileSystemService.openWriteStream)
            val rawAppendOut = FileOutputStream(this, true)
            val latch = CountDownLatch(1)
            drainLatchRef.set(latch)
            streamPool.execute {
                try {
                    // 65 ms delay after pipe creation ensures client rollback without pipe-drain
                    // synchronization would truncate BEFORE O_APPEND writes finish!
                    Thread.sleep(65L)
                    pipeIn.use { input ->
                        rawAppendOut.use { fileOut ->
                            val chunk = ByteArray(8192)
                            while (true) {
                                val r = input.read(chunk)
                                if (r < 0) break
                                if (r > 0) {
                                    fileOut.write(chunk, 0, r)
                                    fileOut.flush()
                                }
                            }
                        }
                    }
                } finally {
                    latch.countDown()
                }
            }
            return pipeOut
        }

        override fun getChildFile(name: String): ExtendedFile =
            SimulatedRemoteExtendedFile(File(this, name).path, streamPool, drainLatchRef)

        override fun getAbsoluteFile(): ExtendedFile =
            SimulatedRemoteExtendedFile(absolutePath, streamPool, drainLatchRef)

        override fun getCanonicalFile(): ExtendedFile =
            SimulatedRemoteExtendedFile(canonicalPath, streamPool, drainLatchRef)

        override fun getParentFile(): ExtendedFile? =
            parent?.let { SimulatedRemoteExtendedFile(it, streamPool, drainLatchRef) }

        override fun listFiles(): Array<ExtendedFile>? =
            super.list()?.map { getChildFile(it) }?.toTypedArray()

        override fun listFiles(filter: FilenameFilter?): Array<ExtendedFile>? =
            super.list(filter)?.map { getChildFile(it) }?.toTypedArray()

        override fun listFiles(filter: FileFilter?): Array<ExtendedFile>? =
            listFiles()?.filter { filter == null || filter.accept(it) }?.toTypedArray()
    }

    private fun sha256Hex(bytes: ByteArray): String =
        CommandVerifier.hex(MessageDigest.getInstance("SHA-256").digest(bytes))

    private fun deleteHostTreeForCleanup(path: Path) {
        if (Files.isSymbolicLink(path)) {
            Files.deleteIfExists(path)
            return
        }
        if (Files.isDirectory(path)) {
            Files.list(path).use { stream ->
                stream.forEach { deleteHostTreeForCleanup(it) }
            }
        }
        Files.deleteIfExists(path)
    }
}
