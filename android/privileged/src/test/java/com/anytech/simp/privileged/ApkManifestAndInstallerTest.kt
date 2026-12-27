package com.anytech.simp.privileged

import android.system.StructStat
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.Channels
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ApkManifestAndInstallerTest {

    private fun <T> withApkFileChannel(apkBytes: ByteArray, block: (java.nio.channels.FileChannel) -> T): T {
        val tmp = Files.createTempFile("simp-apk-test-", ".apk").toFile()
        try {
            tmp.writeBytes(apkBytes)
            RandomAccessFile(tmp, "r").use { raf ->
                return block(raf.channel)
            }
        } finally {
            tmp.delete()
        }
    }

    @Test
    fun parsesCentralDirectoryDeflatedAndStoredApkAndCopiesExactBoundedBytes() {
        val axml = buildBinaryAndroidManifest(
            packageName = "com.example.demo_app",
            versionCodeMinor = 42,
            versionCodeMajor = 0,
            versionName = "2.5.1",
            utf8Pool = true,
        )
        val apkBytes = buildSyntheticApk(
            leadingDexBytes = ByteArray(150_000) { (it * 31).toByte() },
            manifestBytes = axml,
            trailingPayload = ByteArray(90_000) { (it xor 0x5A).toByte() },
            storedEntries = false,
        )

        val copied = ByteArrayOutputStream()
        val copiedCount = ApkManifestInspector.copyBoundedStream(
            ByteArrayInputStream(apkBytes),
            copied,
            ApkManifestInspector.MAX_APK_STREAM_BYTES,
        )
        assertEquals(apkBytes.size.toLong(), copiedCount)
        assertArrayEquals(apkBytes, copied.toByteArray())

        val meta = withApkFileChannel(apkBytes) { channel ->
            ApkManifestInspector.inspectCentralDirectory(channel, "com.anytech.simp.dev")
        }
        assertEquals("com.example.demo_app", meta.packageName)
        assertEquals(42L, meta.versionCode)
        assertEquals("2.5.1", meta.versionName)
        assertEquals(apkBytes.size.toLong(), meta.totalBytes)
    }

    @Test
    fun parsesUtf16StringPoolAndCombined64BitVersionCode() {
        val axml = buildBinaryAndroidManifest(
            packageName = "org.vendor.enterprise",
            versionCodeMinor = 7,
            versionCodeMajor = 3,
            versionName = "3.0.7-rc1",
            utf8Pool = false,
        )
        val apkBytes = buildSyntheticApk(
            leadingDexBytes = "fake-dex-header".toByteArray(),
            manifestBytes = axml,
            trailingPayload = "fake-res-table".toByteArray(),
            storedEntries = true,
        )

        val meta = withApkFileChannel(apkBytes) { channel ->
            ApkManifestInspector.inspectCentralDirectory(channel, "com.anytech.simp")
        }
        assertEquals("org.vendor.enterprise", meta.packageName)
        assertEquals((3L shl 32) or 7L, meta.versionCode)
        assertEquals("3.0.7-rc1", meta.versionName)
    }

    @Test
    fun decoyUnreferencedLfhCannotBypassCentralDirectorySelfPackageRejection() {
        // Unreferenced decoy LFH placed at offset 0 claims benign package "com.example.benign",
        // while the real Central-Directory-referenced AndroidManifest.xml targets "com.anytech.simp.dev"!
        val decoyBenignAxml = buildBinaryAndroidManifest(
            packageName = "com.example.benign",
            versionCodeMinor = 1,
            versionCodeMajor = 0,
            versionName = "1.0.0",
            utf8Pool = true,
        )
        val realSelfClobberAxml = buildBinaryAndroidManifest(
            packageName = "com.anytech.simp.dev",
            versionCodeMinor = 999,
            versionCodeMajor = 0,
            versionName = "9.9.9-pwn",
            utf8Pool = true,
        )

        val archiveOut = ByteArrayOutputStream()
        // 1. Write unreferenced decoy LFH "AndroidManifest.xml" (com.example.benign) at offset 0
        writeRawLocalEntry(
            out = archiveOut,
            name = "AndroidManifest.xml",
            uncompressedData = decoyBenignAxml,
            deflate = false,
            useDataDescriptor = false,
        )

        // 2. Write real classes.dex + real CD-referenced "AndroidManifest.xml" (com.anytech.simp.dev)
        val dexEntry = writeRawLocalEntry(
            out = archiveOut,
            name = "classes.dex",
            uncompressedData = ByteArray(16_384) { (it and 0xFF).toByte() },
            deflate = true,
            useDataDescriptor = false,
        )
        val realManifestEntry = writeRawLocalEntry(
            out = archiveOut,
            name = "AndroidManifest.xml",
            uncompressedData = realSelfClobberAxml,
            deflate = true,
            useDataDescriptor = false,
        )

        // 3. Build Central Directory referencing ONLY dexEntry and realManifestEntry (skipping decoy!)
        appendCentralDirectoryAndEocd(archiveOut, listOf(dexEntry, realManifestEntry))
        val maliciousApk = archiveOut.toByteArray()

        // Without forbiddenPackageName, inspector MUST report "com.anytech.simp.dev" (NOT "com.example.benign"!)
        val resolved = withApkFileChannel(maliciousApk) { channel ->
            ApkManifestInspector.inspectCentralDirectory(channel)
        }
        assertEquals("com.anytech.simp.dev", resolved.packageName)
        assertEquals(999L, resolved.versionCode)
        assertEquals("9.9.9-pwn", resolved.versionName)

        // Self-package check MUST reject with SecurityException!
        try {
            withApkFileChannel(maliciousApk) { channel ->
                ApkManifestInspector.inspectCentralDirectory(channel, "com.anytech.simp.dev")
            }
            fail("Expected SecurityException on decoy-LFH self-package bypass attempt")
        } catch (se: SecurityException) {
            assertTrue(se.message!!.contains("com.anytech.simp.dev"))
        }

        // Verify PrivilegedPackageInstaller.stageAndInspectApk rejects on BOTH API 27+ openRead and API 24-26 fallback!
        for (useSessionOpenRead in listOf(true, false)) {
            val tmpDir = Files.createTempDirectory("simp-stage-decoy-").toFile()
            val stagedFile = File(tmpDir, "session-base.apk")
            try {
                try {
                    PrivilegedPackageInstaller.stageAndInspectApk(
                        createMemoryPipeSource(maliciousApk, pipeError = null),
                        createFileStagingTarget(stagedFile),
                        useSessionOpenRead,
                        tmpDir,
                        10234,
                        "com.anytech.simp.dev",
                    )
                    fail("Expected SecurityException from stageAndInspectApk (useSessionOpenRead=$useSessionOpenRead)")
                } catch (se: SecurityException) {
                    assertTrue(se.message!!.contains("com.anytech.simp.dev"))
                }
                val fallbackSubdir = File(tmpDir, "simp-pkg-10234")
                if (fallbackSubdir.exists()) {
                    assertEquals(
                        "Expected zero leftover temp APK files in fallback staging dir",
                        0,
                        fallbackSubdir.listFiles()?.size ?: 0,
                    )
                }
            } finally {
                tmpDir.deleteRecursively()
            }
        }
    }

    @Test
    fun rejectsDuplicateCentralDirectoryManifestAndAmbiguousPathCollisions() {
        val benignAxml = buildBinaryAndroidManifest("com.example.benign", 1, 0, "1.0", true)
        val evilAxml = buildBinaryAndroidManifest("com.anytech.simp.dev", 2, 0, "2.0", true)

        // 1. Two "AndroidManifest.xml" records in Central Directory -> MUST reject!
        val dupOut = ByteArrayOutputStream()
        val m1 = writeRawLocalEntry(dupOut, "AndroidManifest.xml", benignAxml, deflate = false, useDataDescriptor = false)
        val m2 = writeRawLocalEntry(dupOut, "AndroidManifest.xml", evilAxml, deflate = false, useDataDescriptor = false)
        appendCentralDirectoryAndEocd(dupOut, listOf(m1, m2))

        try {
            withApkFileChannel(dupOut.toByteArray()) { channel ->
                ApkManifestInspector.inspectCentralDirectory(channel, "com.anytech.simp.dev")
            }
            fail("Expected IOException when Central Directory contains duplicate AndroidManifest.xml entries")
        } catch (ioe: IOException) {
            assertTrue(ioe.message!!.contains("duplicate", ignoreCase = true))
        }

        // 2. Non-canonical root path collisions alongside AndroidManifest.xml -> MUST reject!
        val collisionNames = listOf(
            "/AndroidManifest.xml",
            "./AndroidManifest.xml",
            "sub/../AndroidManifest.xml",
            "\\AndroidManifest.xml",
            "AndroidManifest.xml/",
            "androidmanifest.xml",
        )
        for (collidingName in collisionNames) {
            val colOut = ByteArrayOutputStream()
            val validEntry = writeRawLocalEntry(colOut, "AndroidManifest.xml", benignAxml, deflate = false, useDataDescriptor = false)
            val weirdEntry = writeRawLocalEntry(colOut, collidingName, evilAxml, deflate = false, useDataDescriptor = false)
            appendCentralDirectoryAndEocd(colOut, listOf(validEntry, weirdEntry))

            try {
                withApkFileChannel(colOut.toByteArray()) { channel ->
                    ApkManifestInspector.inspectCentralDirectory(channel, "com.anytech.simp.dev")
                }
                fail("Expected IOException on colliding CD entry name: $collidingName")
            } catch (ioe: IOException) {
                assertTrue(ioe.message!!.contains("ambiguous", ignoreCase = true))
            }
        }
    }

    @Test
    fun handlesZipflingerPaddingDeadLfhGapsApkSigningBlockAndBit3DataDescriptorPlusRealCompiledApk() {
        val axml = buildBinaryAndroidManifest(
            packageName = "com.example.zipflinger_app",
            versionCodeMinor = 108,
            versionCodeMajor = 0,
            versionName = "4.2.0",
            utf8Pool = true,
        )

        val out = ByteArrayOutputStream()
        // Entry 1: classes.dex
        val dexRec = writeRawLocalEntry(
            out = out,
            name = "classes.dex",
            uncompressedData = ByteArray(12_000) { (it * 17).toByte() },
            deflate = true,
            useDataDescriptor = true,
        )
        // Gap 1: 4096 zero bytes + unreferenced zipflinger virtual/deleted LFH block + random alignment padding
        out.write(ByteArray(4096))
        writeRawLocalEntry(
            out = out,
            name = "",
            uncompressedData = ByteArray(512) { 0x7E },
            deflate = false,
            useDataDescriptor = false,
        )
        out.write(ByteArray(137) { 0x00 })

        // Entry 2: Bit-3 (0x0008) DEFLATED AndroidManifest.xml with LFH crc32=0, compSize=0, uncompSize=0!
        val manifestRec = writeRawLocalEntry(
            out = out,
            name = "AndroidManifest.xml",
            uncompressedData = axml,
            deflate = true,
            useDataDescriptor = true,
        )

        // Gap 2: another dead LFH + zero padding + synthetic APK Signing Block v2/v3 immediately before Central Directory
        writeRawLocalEntry(
            out = out,
            name = "deleted_old_entry.bin",
            uncompressedData = ByteArray(1024) { 0x33 },
            deflate = false,
            useDataDescriptor = false,
        )
        out.write(ByteArray(2048))
        out.write("APK Sig Block 42".toByteArray(StandardCharsets.US_ASCII))

        appendCentralDirectoryAndEocd(out, listOf(dexRec, manifestRec))
        val zipflingerStyleApk = out.toByteArray()

        val meta = withApkFileChannel(zipflingerStyleApk) { channel ->
            ApkManifestInspector.inspectCentralDirectory(channel, "com.anytech.simp.dev")
        }
        assertEquals("com.example.zipflinger_app", meta.packageName)
        assertEquals(108L, meta.versionCode)
        assertEquals("4.2.0", meta.versionName)
        assertEquals(zipflingerStyleApk.size.toLong(), meta.totalBytes)

        // Real AGP zipflinger-built app-dev-debug.apk inspection (contains hundreds of zipflinger gaps & virtual LFHs!)
        val candidates = listOf(
            File("../app/build/outputs/apk/dev/debug/app-dev-debug.apk"),
            File("app/build/outputs/apk/dev/debug/app-dev-debug.apk"),
        )
        val realApk = candidates.firstOrNull { it.isFile && it.length() > 100_000L }
        if (realApk != null) {
            RandomAccessFile(realApk, "r").use { raf ->
                val realMeta = ApkManifestInspector.inspectCentralDirectory(
                    raf.channel,
                    "com.other.unrelated",
                )
                assertEquals("com.anytech.simp.dev", realMeta.packageName)
                assertTrue("Expected positive versionCode on real compiled APK", (realMeta.versionCode ?: 0L) >= 3L)
                assertTrue("Expected dev versionName on real compiled APK", realMeta.versionName?.endsWith("-dev") == true)
                assertEquals(realApk.length(), realMeta.totalBytes)

                try {
                    ApkManifestInspector.inspectCentralDirectory(
                        raf.channel,
                        "com.anytech.simp.dev",
                    )
                    fail("Expected SecurityException when inspecting SIMP's own compiled app-dev-debug.apk")
                } catch (se: SecurityException) {
                    assertTrue(se.message!!.contains("com.anytech.simp.dev"))
                }
            }
        }
    }

    @Test
    fun stageAndInspectApkChecksReliablePipeErrorAfterEofBeforeFsyncOrCommitOnBothApiPaths() {
        val validThirdPartyApk = buildSyntheticApk(
            leadingDexBytes = ByteArray(8192) { 0x11 },
            manifestBytes = buildBinaryAndroidManifest("com.example.valid_tool", 5, 0, "1.5", true),
            trailingPayload = ByteArray(4096) { 0x22 },
            storedEntries = false,
        )

        // Even when 100% valid ZIP bytes arrived before EOF, if the writer closed the reliable pipe
        // with closeWithError(...), checkError() MUST fire BEFORE target.fsync(...) or commit!
        for (useSessionOpenRead in listOf(true, false)) {
            val tmpDir = Files.createTempDirectory("simp-pipe-err-").toFile()
            val stagedFile = File(tmpDir, "base.apk")
            val fsyncCalled = AtomicBoolean(false)
            val target = object : PrivilegedPackageInstaller.ApkStagingTarget {
                override fun openWrite(sizeBytes: Long): OutputStream = FileOutputStream(stagedFile)
                override fun fsync(out: OutputStream) {
                    fsyncCalled.set(true)
                }

                override fun openRead(): InputStream = FileInputStream(stagedFile)
            }
            try {
                try {
                    PrivilegedPackageInstaller.stageAndInspectApk(
                        createMemoryPipeSource(
                            validThirdPartyApk,
                            pipeError = IOException("Truncated APK stream: writer aborted via closeWithError"),
                        ),
                        target,
                        useSessionOpenRead,
                        tmpDir,
                        10234,
                        "com.anytech.simp.dev",
                    )
                    fail("Expected IOException when reliable pipe reports writer error (useSessionOpenRead=$useSessionOpenRead)")
                } catch (ioe: IOException) {
                    assertTrue(ioe.message!!.contains("closeWithError"))
                }
                assertFalse(
                    "fsync must NEVER execute when reliable pipe checkError() fails",
                    fsyncCalled.get(),
                )
            } finally {
                tmpDir.deleteRecursively()
            }
        }

        // Clean reliable pipe (pipeError == null) succeeds on BOTH API 27+ openRead and API 24-26 fallback!
        for (useSessionOpenRead in listOf(true, false)) {
            val tmpDir = Files.createTempDirectory("simp-pipe-ok-").toFile()
            val stagedFile = File(tmpDir, "base.apk")
            val fsyncCalled = AtomicBoolean(false)
            val target = object : PrivilegedPackageInstaller.ApkStagingTarget {
                override fun openWrite(sizeBytes: Long): OutputStream = FileOutputStream(stagedFile)
                override fun fsync(out: OutputStream) {
                    fsyncCalled.set(true)
                }

                override fun openRead(): InputStream = FileInputStream(stagedFile)
            }
            try {
                val meta = PrivilegedPackageInstaller.stageAndInspectApk(
                    createMemoryPipeSource(validThirdPartyApk, pipeError = null),
                    target,
                    useSessionOpenRead,
                    tmpDir,
                    10234,
                    "com.anytech.simp.dev",
                )
                assertTrue(fsyncCalled.get())
                assertEquals("com.example.valid_tool", meta.packageName)
                assertEquals(5L, meta.versionCode)
                assertEquals("1.5", meta.versionName)
                assertArrayEquals(validThirdPartyApk, stagedFile.readBytes())
            } finally {
                tmpDir.deleteRecursively()
            }
        }
    }

    @Test
    fun rejectsTruncatedApkMissingZipEocdCorruptCrcAndNonApkPayloads() {
        val axml = buildBinaryAndroidManifest(
            packageName = "com.example.valid",
            versionCodeMinor = 1,
            versionCodeMajor = 0,
            versionName = "1.0",
            utf8Pool = true,
        )
        val apkBytes = buildSyntheticApk(
            leadingDexBytes = ByteArray(1024) { 1 },
            manifestBytes = axml,
            trailingPayload = ByteArray(4096) { 2 },
            storedEntries = true,
        )

        // 1. Truncate last 10 bytes so EOCD is incomplete
        val truncated = apkBytes.copyOf(apkBytes.size - 10)
        try {
            withApkFileChannel(truncated) { channel ->
                ApkManifestInspector.inspectCentralDirectory(channel, "com.anytech.simp")
            }
            fail("Expected IOException on truncated APK")
        } catch (ioe: IOException) {
            assertTrue(ioe.message!!.contains("EOCD", ignoreCase = true) || ioe.message!!.contains("End-of-Central-Directory"))
        }

        // 2. Embedded fake EOCD signature inside trailing bytes after EOCD -> ambiguous EOCD rejected!
        val withAmbiguousTrailingEocd = ByteArrayOutputStream().apply {
            write(apkBytes)
            write(byteArrayOf(0x50, 0x4b, 0x05, 0x06))
            write(ByteArray(24))
        }.toByteArray()
        try {
            withApkFileChannel(withAmbiguousTrailingEocd) { channel ->
                ApkManifestInspector.inspectCentralDirectory(channel, "com.anytech.simp")
            }
            fail("Expected IOException on ambiguous trailing EOCD signature")
        } catch (_: IOException) {
        }

        // 3. Corrupt 1 byte inside STORED AndroidManifest.xml payload -> CRC-32 check rejects!
        val corruptedCrc = apkBytes.copyOf()
        val manifestMarkerIdx = indexOfSubarray(corruptedCrc, "com.example.valid".toByteArray(StandardCharsets.UTF_8))
        assertTrue(manifestMarkerIdx > 0)
        corruptedCrc[manifestMarkerIdx] = (corruptedCrc[manifestMarkerIdx].toInt() xor 0x01).toByte()
        try {
            withApkFileChannel(corruptedCrc) { channel ->
                ApkManifestInspector.inspectCentralDirectory(channel, "com.anytech.simp")
            }
            fail("Expected IOException on CRC-32 mismatch")
        } catch (ioe: IOException) {
            assertTrue(ioe.message!!.contains("CRC-32"))
        }

        // 4. Missing AndroidManifest.xml
        val noManifestZip = ByteArrayOutputStream().also { bos ->
            ZipOutputStream(bos).use { zos ->
                zos.putNextEntry(ZipEntry("classes.dex"))
                zos.write("hello".toByteArray())
                zos.closeEntry()
            }
        }.toByteArray()
        try {
            withApkFileChannel(noManifestZip) { channel ->
                ApkManifestInspector.inspectCentralDirectory(channel, "com.anytech.simp")
            }
            fail("Expected IOException when AndroidManifest.xml is absent")
        } catch (ioe: IOException) {
            assertTrue(ioe.message!!.contains("AndroidManifest.xml"))
        }

        // 5. Random non-ZIP bytes
        try {
            withApkFileChannel("not-a-zip-file-at-all-1234567890".toByteArray()) { channel ->
                ApkManifestInspector.inspectCentralDirectory(channel, "com.anytech.simp")
            }
            fail("Expected IOException on non-ZIP bytes")
        } catch (_: IOException) {
        }
    }

    @Test
    fun installFlagsAndUninstallerEnforceSpecAndSelfProtection() {
        val base = PrivilegedPackageInstaller.computeInstallFlags(0, false, false, 34)
        assertTrue((base and PrivilegedPackageInstaller.INSTALL_REPLACE_EXISTING) != 0)
        assertFalse((base and PrivilegedPackageInstaller.INSTALL_REQUEST_DOWNGRADE) != 0)
        assertFalse((base and PrivilegedPackageInstaller.INSTALL_ALLOW_DOWNGRADE) != 0)
        assertFalse((base and PrivilegedPackageInstaller.INSTALL_GRANT_RUNTIME_PERMISSIONS) != 0)

        val downgradeAndGrant = PrivilegedPackageInstaller.computeInstallFlags(0, true, true, 34)
        assertTrue((downgradeAndGrant and PrivilegedPackageInstaller.INSTALL_REPLACE_EXISTING) != 0)
        assertTrue((downgradeAndGrant and PrivilegedPackageInstaller.INSTALL_REQUEST_DOWNGRADE) != 0)
        assertTrue((downgradeAndGrant and PrivilegedPackageInstaller.INSTALL_ALLOW_DOWNGRADE) != 0)
        assertTrue((downgradeAndGrant and PrivilegedPackageInstaller.INSTALL_GRANT_RUNTIME_PERMISSIONS) != 0)

        val installer = PrivilegedPackageInstaller(10234, 0, "com.anytech.simp.dev", null)
        try {
            installer.uninstallPackage("com.anytech.simp.dev", false)
            fail("Expected SecurityException when attempting to uninstall SIMP's own package")
        } catch (se: SecurityException) {
            assertTrue(se.message!!.contains("com.anytech.simp.dev"))
        }

        try {
            installer.uninstallPackage("invalid_pkg_no_dot", false)
            fail("Expected IllegalArgumentException on malformed package name")
        } catch (_: IllegalArgumentException) {
        }
    }

    @Test
    fun privateTempApkFileDescriptorConstructorProvidesReadableChannelRejectsSelfPackageAndClosesCleanly() {
        val validApk = buildSyntheticApk(
            leadingDexBytes = ByteArray(24_576) { (it * 13).toByte() },
            manifestBytes = buildBinaryAndroidManifest("com.example.direct_fd_apk", 19, 0, "1.9.0", true),
            trailingPayload = ByteArray(12_288) { (it xor 0x3C).toByte() },
            storedEntries = false,
        )

        // 1. Directly instantiate PrivateTempApk(File, FileDescriptor) (the real Android Os.open FD constructor,
        //    WITHOUT Os.lstat == null fallback masking!) and verify inspectCentralDirectory succeeds with
        //    no NonReadableChannelException, channel rewinding + reading round-trips, and close() deletes the file.
        val tmpDir = Files.createTempDirectory("simp-direct-fd-apk-").toFile()
        try {
            val tempFile1 = File(tmpDir, "direct-osfd-valid.apk")
            RandomAccessFile(tempFile1, "rw").use { raf ->
                PrivilegedPackageInstaller.PrivateTempApk(tempFile1, raf.fd).use { tempApk ->
                    val written = ApkManifestInspector.copyBoundedStream(
                        ByteArrayInputStream(validApk),
                        tempApk.outputStream(),
                        ApkManifestInspector.MAX_APK_STREAM_BYTES,
                    )
                    tempApk.outputStream().flush()
                    assertEquals(validApk.size.toLong(), written)
                    assertEquals(validApk.size.toLong(), tempApk.channel().size())

                    val meta = ApkManifestInspector.inspectCentralDirectory(
                        tempApk.channel(),
                        "com.anytech.simp.dev",
                    )
                    assertEquals("com.example.direct_fd_apk", meta.packageName)
                    assertEquals(19L, meta.versionCode)
                    assertEquals("1.9.0", meta.versionName)
                    assertEquals(validApk.size.toLong(), meta.totalBytes)

                    tempApk.channel().position(0L)
                    val readBack = ByteArrayOutputStream()
                    ApkManifestInspector.copyBoundedStream(
                        Channels.newInputStream(tempApk.channel()),
                        readBack,
                        written,
                    )
                    assertArrayEquals(validApk, readBack.toByteArray())
                }
            }
            assertFalse("PrivateTempApk.close() must delete temp APK file", tempFile1.exists())

            // 2. Self-package APK staged through PrivateTempApk(File, FileDescriptor) MUST throw SecurityException!
            val selfApk = buildSyntheticApk(
                leadingDexBytes = ByteArray(4096) { 0x42 },
                manifestBytes = buildBinaryAndroidManifest("com.anytech.simp.dev", 99, 0, "9.9.9", true),
                trailingPayload = ByteArray(2048) { 0x24 },
                storedEntries = false,
            )
            val tempFileSelf = File(tmpDir, "direct-osfd-self.apk")
            RandomAccessFile(tempFileSelf, "rw").use { raf ->
                PrivilegedPackageInstaller.PrivateTempApk(tempFileSelf, raf.fd).use { tempApk ->
                    ApkManifestInspector.copyBoundedStream(
                        ByteArrayInputStream(selfApk),
                        tempApk.outputStream(),
                        ApkManifestInspector.MAX_APK_STREAM_BYTES,
                    )
                    tempApk.outputStream().flush()
                    try {
                        ApkManifestInspector.inspectCentralDirectory(
                            tempApk.channel(),
                            "com.anytech.simp.dev",
                        )
                        fail("Expected SecurityException when inspecting self-package APK via PrivateTempApk(File, FileDescriptor)")
                    } catch (se: SecurityException) {
                        assertTrue(se.message!!.contains("com.anytech.simp.dev"))
                    }
                }
            }
            assertFalse("PrivateTempApk.close() must delete self-package temp APK file on rejection", tempFileSelf.exists())

            // 3. Also exercise stageAndInspectApk(useSessionOpenRead = true) non-FileInputStream fallback branch!
            val stagedSessionFile = File(tmpDir, "non-fis-session.apk")
            val nonFisTarget = object : PrivilegedPackageInstaller.ApkStagingTarget {
                override fun openWrite(sizeBytes: Long): OutputStream = FileOutputStream(stagedSessionFile)
                override fun fsync(out: OutputStream) {}
                // Return ByteArrayInputStream (NOT FileInputStream) to force the fallbackTemp path at lines 179-193!
                override fun openRead(): InputStream = ByteArrayInputStream(stagedSessionFile.readBytes())
            }
            val fallbackMeta = PrivilegedPackageInstaller.stageAndInspectApk(
                createMemoryPipeSource(validApk, pipeError = null),
                nonFisTarget,
                true,
                tmpDir,
                10234,
                "com.anytech.simp.dev",
            )
            assertEquals("com.example.direct_fd_apk", fallbackMeta.packageName)
            assertEquals(19L, fallbackMeta.versionCode)
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun zipCommentContainingLiteralEocdSignatureScansBackwardsToAuthoritativeEocd() {
        val axml = buildBinaryAndroidManifest("com.example.commented_apk", 77, 0, "7.7.0", true)
        val out = ByteArrayOutputStream()
        val dex = writeRawLocalEntry(out, "classes.dex", ByteArray(4096) { 0x55 }, deflate = true, useDataDescriptor = false)
        val manifest = writeRawLocalEntry(out, "AndroidManifest.xml", axml, deflate = true, useDataDescriptor = false)

        // Include literal PK\x05\x06 (0x50, 0x4b, 0x05, 0x06) well > 22 bytes ahead of EOF inside
        // the ZIP comment so the backward scan from (tailLen - 22) encounters the embedded signature,
        // sees pos + 22 + candidateCommentLen != tailLen, and continues scanning backwards to the real EOCD!
        val commentBuf = ByteArrayOutputStream().apply {
            write("signed-by-vendor-".toByteArray(StandardCharsets.US_ASCII))
            write(byteArrayOf(0x50, 0x4b, 0x05, 0x06, 0x01, 0x02))
            write("-trailing-zip-comment-metadata-0123456789abcdef-end".toByteArray(StandardCharsets.US_ASCII))
        }.toByteArray()

        appendCentralDirectoryAndEocd(out, listOf(dex, manifest), commentBuf)
        val apkWithEmbeddedSigComment = out.toByteArray()

        val meta = withApkFileChannel(apkWithEmbeddedSigComment) { channel ->
            ApkManifestInspector.inspectCentralDirectory(channel, "com.anytech.simp.dev")
        }
        assertEquals("com.example.commented_apk", meta.packageName)
        assertEquals(77L, meta.versionCode)
        assertEquals("7.7.0", meta.versionName)
        assertEquals(apkWithEmbeddedSigComment.size.toLong(), meta.totalBytes)
    }

    @Test
    fun centralDirectoryAllowsLegacyNonUtf8UnrelatedEntriesWhenBit11UnsetWhileEnforcingCollisionsAndNul() {
        val benignAxml = buildBinaryAndroidManifest("com.example.legacy_cp437", 12, 0, "1.2.3", true)
        val evilAxml = buildBinaryAndroidManifest("com.anytech.simp.dev", 99, 0, "9.9.9", true)

        // 1. Unrelated entry with raw CP437 / Latin-1 high bytes (0x82, 0x90, 0xE9 — invalid UTF-8)
        //    and GP bit 11 (0x0800) UNSET installs cleanly!
        val cp437NameBytes = ByteArrayOutputStream().apply {
            write("assets/caf".toByteArray(StandardCharsets.US_ASCII))
            write(byteArrayOf(0x82.toByte(), 0x90.toByte(), 0xE9.toByte()))
            write(".dat".toByteArray(StandardCharsets.US_ASCII))
        }.toByteArray()

        val legacyOut = ByteArrayOutputStream()
        val legacyAsset = writeRawLocalEntryBytes(
            out = legacyOut,
            nameBytes = cp437NameBytes,
            uncompressedData = "legacy-asset".toByteArray(StandardCharsets.US_ASCII),
            deflate = false,
            useDataDescriptor = false,
            utf8Flag = false,
        )
        val manifestRec = writeRawLocalEntryBytes(
            out = legacyOut,
            nameBytes = "AndroidManifest.xml".toByteArray(StandardCharsets.US_ASCII),
            uncompressedData = benignAxml,
            deflate = true,
            useDataDescriptor = false,
            utf8Flag = false,
        )
        appendCentralDirectoryAndEocd(legacyOut, listOf(legacyAsset, manifestRec))

        val meta = withApkFileChannel(legacyOut.toByteArray()) { channel ->
            ApkManifestInspector.inspectCentralDirectory(channel, "com.anytech.simp.dev")
        }
        assertEquals("com.example.legacy_cp437", meta.packageName)
        assertEquals(12L, meta.versionCode)

        // 2. When GP bit 11 (0x0800) IS set, invalid UTF-8 entry names MUST still be rejected!
        val badUtf8Bit11Out = ByteArrayOutputStream()
        val badBit11Asset = writeRawLocalEntryBytes(
            out = badUtf8Bit11Out,
            nameBytes = cp437NameBytes,
            uncompressedData = ByteArray(16),
            deflate = false,
            useDataDescriptor = false,
            utf8Flag = true,
        )
        val m2 = writeRawLocalEntry(badUtf8Bit11Out, "AndroidManifest.xml", benignAxml, deflate = false, useDataDescriptor = false)
        appendCentralDirectoryAndEocd(badUtf8Bit11Out, listOf(badBit11Asset, m2))
        try {
            withApkFileChannel(badUtf8Bit11Out.toByteArray()) { channel ->
                ApkManifestInspector.inspectCentralDirectory(channel, "com.anytech.simp.dev")
            }
            fail("Expected IOException for invalid UTF-8 when bit 11 (0x0800) is set")
        } catch (ioe: IOException) {
            assertTrue(ioe.message!!.contains("UTF-8"))
        }

        // 3. NUL byte in entry name when bit 11 is UNSET MUST still be rejected!
        val nulOut = ByteArrayOutputStream()
        val nulEntry = writeRawLocalEntryBytes(
            out = nulOut,
            nameBytes = byteArrayOf('a'.code.toByte(), 0, 'b'.code.toByte()),
            uncompressedData = ByteArray(8),
            deflate = false,
            useDataDescriptor = false,
            utf8Flag = false,
        )
        val m3 = writeRawLocalEntry(nulOut, "AndroidManifest.xml", benignAxml, deflate = false, useDataDescriptor = false)
        appendCentralDirectoryAndEocd(nulOut, listOf(nulEntry, m3))
        try {
            withApkFileChannel(nulOut.toByteArray()) { channel ->
                ApkManifestInspector.inspectCentralDirectory(channel, "com.anytech.simp.dev")
            }
            fail("Expected IOException for NUL byte when bit 11 is unset")
        } catch (ioe: IOException) {
            assertTrue(ioe.message!!.contains("NUL"))
        }

        // 4. Case-insensitive / path-colliding "androidmanifest.xml" when bit 11 is UNSET MUST still be rejected!
        val colOut = ByteArrayOutputStream()
        val m4 = writeRawLocalEntryBytes(
            out = colOut,
            nameBytes = "AndroidManifest.xml".toByteArray(StandardCharsets.US_ASCII),
            uncompressedData = benignAxml,
            deflate = false,
            useDataDescriptor = false,
            utf8Flag = false,
        )
        val colEntry = writeRawLocalEntryBytes(
            out = colOut,
            nameBytes = "./sub/../androidmanifest.xml".toByteArray(StandardCharsets.US_ASCII),
            uncompressedData = evilAxml,
            deflate = false,
            useDataDescriptor = false,
            utf8Flag = false,
        )
        appendCentralDirectoryAndEocd(colOut, listOf(m4, colEntry))
        try {
            withApkFileChannel(colOut.toByteArray()) { channel ->
                ApkManifestInspector.inspectCentralDirectory(channel, "com.anytech.simp.dev")
            }
            fail("Expected IOException for manifest path collision when bit 11 is unset")
        } catch (ioe: IOException) {
            assertTrue(ioe.message!!.contains("ambiguous", ignoreCase = true))
        }
    }

    @Test
    fun rejectsPolyglotBinaryManifestWhereRawValueDisagreesWithTypedStringPackage() {
        // Build polyglot AXML where rawValueIdx points to "com.example.benign" (idx 6) while
        // typedValue (TYPE_STRING = 0x03) points to "com.anytech.simp.dev" (idx 8)!
        val strings = listOf(
            "versionCode",
            "versionName",
            "package",
            "http://schemas.android.com/apk/res/android",
            "manifest",
            "1.0.0",
            "com.example.benign",
            "com.anytech.simp.dev",
        )
        val resIds = intArrayOf(0x0101021b, 0x0101021c)
        val stringPoolChunk = buildStringPoolChunk(strings, utf8 = true)
        val resMapChunk = ByteBuffer.allocate(8 + resIds.size * 4).order(ByteOrder.LITTLE_ENDIAN).apply {
            putShort(0x0180.toShort())
            putShort(8.toShort())
            putInt(8 + resIds.size * 4)
            for (id in resIds) putInt(id)
        }.array()

        fun buildAxmlWithPackageAttr(rawIdx: Int, dataType: Int, dataIdx: Int): ByteArray {
            val startElemSize = 16 + 20 + (3 * 20)
            val startElemChunk = ByteBuffer.allocate(startElemSize).order(ByteOrder.LITTLE_ENDIAN).apply {
                putShort(0x0102.toShort())
                putShort(16.toShort())
                putInt(startElemSize)
                putInt(2)
                putInt(-1)
                putInt(-1)
                putInt(4) // "manifest"
                putShort(20.toShort())
                putShort(20.toShort())
                putShort(3.toShort())
                putShort(0); putShort(0); putShort(0)

                // package attribute with potentially distinct rawValueIdx and typed dataIdx
                putInt(-1); putInt(2); putInt(rawIdx); putShort(8.toShort()); put(0); put(dataType.toByte()); putInt(dataIdx)
                // android:versionCode
                putInt(3); putInt(0); putInt(-1); putShort(8.toShort()); put(0); put(0x10.toByte()); putInt(1)
                // android:versionName
                putInt(3); putInt(1); putInt(5); putShort(8.toShort()); put(0); put(0x03.toByte()); putInt(5)
            }.array()

            val totalSize = 8 + stringPoolChunk.size + resMapChunk.size + startElemChunk.size
            return ByteBuffer.allocate(totalSize).order(ByteOrder.LITTLE_ENDIAN).apply {
                putShort(0x0003.toShort())
                putShort(8.toShort())
                putInt(totalSize)
                put(stringPoolChunk)
                put(resMapChunk)
                put(startElemChunk)
            }.array()
        }

        // 1. Disagreeing rawValueIdx (6 = "com.example.benign") vs typed data (7 = "com.anytech.simp.dev") -> MUST throw IOException!
        val polyglotApk = buildSyntheticApk(
            leadingDexBytes = ByteArray(256) { 1 },
            manifestBytes = buildAxmlWithPackageAttr(rawIdx = 6, dataType = 0x03, dataIdx = 7),
            trailingPayload = ByteArray(256) { 2 },
            storedEntries = true,
        )
        try {
            withApkFileChannel(polyglotApk) { channel ->
                ApkManifestInspector.inspectCentralDirectory(channel, "com.anytech.simp.dev")
            }
            fail("Expected IOException when rawValueIdx and typed TYPE_STRING data disagree on <manifest package>")
        } catch (ioe: IOException) {
            assertTrue(ioe.message!!.contains("Conflicting", ignoreCase = true))
        }

        // 2. Stripped rawValueIdx (-1) with valid TYPE_STRING data (6 = "com.example.benign") -> succeeds cleanly!
        val strippedRawApk = buildSyntheticApk(
            leadingDexBytes = ByteArray(256) { 1 },
            manifestBytes = buildAxmlWithPackageAttr(rawIdx = -1, dataType = 0x03, dataIdx = 6),
            trailingPayload = ByteArray(256) { 2 },
            storedEntries = true,
        )
        val strippedMeta = withApkFileChannel(strippedRawApk) { channel ->
            ApkManifestInspector.inspectCentralDirectory(channel, "com.anytech.simp.dev")
        }
        assertEquals("com.example.benign", strippedMeta.packageName)
    }

    @Test
    fun parseBinaryAndroidManifestRejectsAttributeOffsetOverflowCleanly() {
        val strings = listOf("manifest", "package", "com.example.overflow")
        val stringPoolChunk = buildStringPoolChunk(strings, utf8 = true)

        fun buildOverflowAxml(attrStart: Int, attrSize: Int, attrCount: Int): ByteArray {
            val startElemSize = 16 + 20 + 20 // space for only 1 attribute
            val startElemChunk = ByteBuffer.allocate(startElemSize).order(ByteOrder.LITTLE_ENDIAN).apply {
                putShort(0x0102.toShort())
                putShort(16.toShort())
                putInt(startElemSize)
                putInt(1)
                putInt(-1)
                putInt(-1)
                putInt(0) // "manifest"
                putShort(attrStart.toShort())
                putShort(attrSize.toShort())
                putShort(attrCount.toShort())
                putShort(0); putShort(0); putShort(0)
                // One attribute entry
                putInt(-1); putInt(1); putInt(2); putShort(8.toShort()); put(0); put(0x03.toByte()); putInt(2)
            }.array()
            val totalSize = 8 + stringPoolChunk.size + startElemChunk.size
            return ByteBuffer.allocate(totalSize).order(ByteOrder.LITTLE_ENDIAN).apply {
                putShort(0x0003.toShort())
                putShort(8.toShort())
                putInt(totalSize)
                put(stringPoolChunk)
                put(startElemChunk)
            }.array()
        }

        val cases = listOf(
            Triple(0xFFFF, 0xFFFF, 0xFFFF),
            Triple(20, 0xFFFF, 0xFFFF),
            Triple(20, 20, 0xFFFF),
        )
        for ((attrStart, attrSize, attrCount) in cases) {
            try {
                ApkManifestInspector.parseBinaryAndroidManifest(
                    buildOverflowAxml(attrStart, attrSize, attrCount),
                )
                fail("Expected IOException for attrStart=$attrStart, attrSize=$attrSize, attrCount=$attrCount")
            } catch (ioe: IOException) {
                assertTrue(
                    "Expected Truncated ResXMLTree_attribute, got: ${ioe.message}",
                    ioe.message!!.contains("Truncated ResXMLTree_attribute"),
                )
            }
        }
    }

    @Test
    fun createPrivateTempApkSetsCloexecUnlinksImmediatelyAndSweepsStaleStagingFiles() {
        assertEquals(0, PrivilegedPackageInstaller.cloexecFlag(26))

        val tmpBase = Files.createTempDirectory("simp-stage-sweep-test-").toFile()
        val stagingDir = File(tmpBase, "simp-pkg-10234").apply { mkdirs() }
        val stale1 = File(stagingDir, "stage-111-orphan.apk").apply { writeText("stale-1") }
        val stale2 = File(stagingDir, "stage-222-orphan.apk").apply { writeText("stale-2") }
        val nestedDirNamedLikeApk = File(stagingDir, "stage-dir.apk").apply { mkdirs() }
        val unrelatedKeep = File(stagingDir, "keep-unrelated.txt").apply { writeText("keep") }

        val validApk = buildSyntheticApk(
            leadingDexBytes = ByteArray(4096) { 0x3A },
            manifestBytes = buildBinaryAndroidManifest("com.example.unlinked_fd", 33, 0, "3.3.0", true),
            trailingPayload = ByteArray(2048) { 0x5C },
            storedEntries = false,
        )

        val cloexecSentinel = 0x00080000
        var capturedOpenFlags = 0
        var openedPath: String? = null
        val removedPaths = ArrayList<String>()
        var openedRaf: RandomAccessFile? = null

        val dirStat = StructStat(0L, 0L, 0, 0L, 2000, 2000, 0L, 0L, 0L, 0L, 0L, 0L, 0L)
        val fileStat = StructStat(0L, 0L, 1, 0L, 2000, 2000, 0L, 0L, 0L, 0L, 0L, 0L, 0L)

        val fakeOs = object : PrivilegedPackageInstaller.StagingOs {
            override fun lstat(path: String): StructStat {
                val f = File(path)
                return if (f.isDirectory) dirStat else fileStat
            }

            override fun isSymlink(st: StructStat): Boolean = false
            override fun isDirectory(st: StructStat): Boolean = st === dirStat
            override fun mkdir(path: String, mode: Int) {
                File(path).mkdirs()
            }

            override fun chmod(path: String, mode: Int) {}

            override fun open(path: String, flags: Int, mode: Int): java.io.FileDescriptor {
                capturedOpenFlags = flags
                openedPath = path
                val f = File(path)
                assertTrue("open must use exclusive new file", f.createNewFile())
                val raf = RandomAccessFile(f, "rw")
                openedRaf = raf
                return raf.fd
            }

            override fun remove(path: String) {
                removedPaths.add(path)
                File(path).delete()
            }

            override fun close(fd: java.io.FileDescriptor) {
                openedRaf?.close()
            }

            override fun myUid(): Int = dirStat.st_uid
            override fun myPid(): Int = 4321
            override fun cloexecFlag(): Int = cloexecSentinel
        }

        try {
            PrivilegedPackageInstaller.createPrivateTempApk(tmpBase, 10234, fakeOs).use { tempApk ->
                // 1. Stale stage-*.apk files were swept BEFORE opening new file; dir & unrelated file kept!
                assertFalse("Orphaned stage-111-orphan.apk must be swept", stale1.exists())
                assertFalse("Orphaned stage-222-orphan.apk must be swept", stale2.exists())
                assertTrue("Directory named stage-dir.apk must NOT be removed", nestedDirNamedLikeApk.isDirectory)
                assertTrue("Unrelated file must NOT be removed", unrelatedKeep.isFile)

                // 2. O_CLOEXEC flag passed to Os.open!
                assertTrue(
                    "Os.open flags must include O_CLOEXEC",
                    (capturedOpenFlags and cloexecSentinel) == cloexecSentinel,
                )

                // 3. New staging file was unlinked IMMEDIATELY after Os.open while fd remains usable!
                assertTrue(tempApk.isAlreadyUnlinked)
                assertTrue(removedPaths.contains(openedPath))
                assertFalse("Staging temp file must be unlinked immediately after open", File(openedPath!!).exists())

                // 4. Write, inspect Central Directory, and rewind/read solely via open fd!
                val written = ApkManifestInspector.copyBoundedStream(
                    ByteArrayInputStream(validApk),
                    tempApk.outputStream(),
                    ApkManifestInspector.MAX_APK_STREAM_BYTES,
                )
                tempApk.outputStream().flush()
                assertEquals(validApk.size.toLong(), written)

                val meta = ApkManifestInspector.inspectCentralDirectory(
                    tempApk.channel(),
                    "com.anytech.simp.dev",
                )
                assertEquals("com.example.unlinked_fd", meta.packageName)
                assertEquals(33L, meta.versionCode)
                assertEquals("3.3.0", meta.versionName)

                tempApk.channel().position(0L)
                val readBack = ByteArrayOutputStream()
                ApkManifestInspector.copyBoundedStream(
                    Channels.newInputStream(tempApk.channel()),
                    readBack,
                    written,
                )
                assertArrayEquals(validApk, readBack.toByteArray())
            }
            openedRaf?.close()

            // Also verify JVM fallback path (os == null) sweeps stale stage-*.apk files on next stageAndInspectApk!
            val jvmStale = File(stagingDir, "stage-999-jvm-orphan.apk").apply { writeText("jvm-stale") }
            val stagedTargetFile = File(tmpBase, "session-out.apk")
            PrivilegedPackageInstaller.stageAndInspectApk(
                createMemoryPipeSource(validApk, pipeError = null),
                createFileStagingTarget(stagedTargetFile),
                false,
                tmpBase,
                10234,
                "com.anytech.simp.dev",
            )
            assertFalse("JVM fallback must also sweep stale stage-*.apk files", jvmStale.exists())
            assertTrue("Unrelated file must remain after JVM fallback sweep", unrelatedKeep.isFile)
        } finally {
            try {
                openedRaf?.close()
            } catch (_: Throwable) {
            }
            tmpBase.deleteRecursively()
        }
    }

    private data class WrittenLocalEntry(
        val nameBytes: ByteArray,
        val gpFlags: Int,
        val method: Int,
        val crc32: Long,
        val compSize: Int,
        val uncompSize: Int,
        val lfhOffset: Int,
    )

    private fun writeRawLocalEntry(
        out: ByteArrayOutputStream,
        name: String,
        uncompressedData: ByteArray,
        deflate: Boolean,
        useDataDescriptor: Boolean,
    ): WrittenLocalEntry = writeRawLocalEntryBytes(
        out = out,
        nameBytes = name.toByteArray(StandardCharsets.UTF_8),
        uncompressedData = uncompressedData,
        deflate = deflate,
        useDataDescriptor = useDataDescriptor,
        utf8Flag = true,
    )

    private fun writeRawLocalEntryBytes(
        out: ByteArrayOutputStream,
        nameBytes: ByteArray,
        uncompressedData: ByteArray,
        deflate: Boolean,
        useDataDescriptor: Boolean,
        utf8Flag: Boolean,
    ): WrittenLocalEntry {
        val lfhOffset = out.size()
        val crc = CRC32().apply { update(uncompressedData) }.value
        val payload = if (deflate) rawDeflate(uncompressedData) else uncompressedData
        val method = if (deflate) 8 else 0
        val gpFlags = (if (utf8Flag) (1 shl 11) else 0) or (if (useDataDescriptor) 0x0008 else 0)

        val lfh = ByteBuffer.allocate(30 + nameBytes.size).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(0x04034b50)
            putShort(20.toShort())
            putShort(gpFlags.toShort())
            putShort(method.toShort())
            putShort(0)
            putShort(0)
            if (useDataDescriptor) {
                putInt(0)
                putInt(0)
                putInt(0)
            } else {
                putInt(crc.toInt())
                putInt(payload.size)
                putInt(uncompressedData.size)
            }
            putShort(nameBytes.size.toShort())
            putShort(0)
            put(nameBytes)
        }.array()

        out.write(lfh)
        out.write(payload)

        if (useDataDescriptor) {
            val dd = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN).apply {
                putInt(0x08074b50)
                putInt(crc.toInt())
                putInt(payload.size)
                putInt(uncompressedData.size)
            }.array()
            out.write(dd)
        }

        return WrittenLocalEntry(
            nameBytes = nameBytes,
            gpFlags = gpFlags,
            method = method,
            crc32 = crc,
            compSize = payload.size,
            uncompSize = uncompressedData.size,
            lfhOffset = lfhOffset,
        )
    }

    private fun appendCentralDirectoryAndEocd(
        out: ByteArrayOutputStream,
        entries: List<WrittenLocalEntry>,
        zipComment: ByteArray = ByteArray(0),
    ) {
        val cdOffset = out.size()
        for (e in entries) {
            val cdRec = ByteBuffer.allocate(46 + e.nameBytes.size).order(ByteOrder.LITTLE_ENDIAN).apply {
                putInt(0x02014b50)
                putShort(20.toShort())
                putShort(20.toShort())
                putShort(e.gpFlags.toShort())
                putShort(e.method.toShort())
                putShort(0)
                putShort(0)
                putInt(e.crc32.toInt())
                putInt(e.compSize)
                putInt(e.uncompSize)
                putShort(e.nameBytes.size.toShort())
                putShort(0)
                putShort(0)
                putShort(0)
                putShort(0)
                putInt(0)
                putInt(e.lfhOffset)
                put(e.nameBytes)
            }.array()
            out.write(cdRec)
        }
        val cdSize = out.size() - cdOffset
        val eocd = ByteBuffer.allocate(22 + zipComment.size).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(0x06054b50)
            putShort(0)
            putShort(0)
            putShort(entries.size.toShort())
            putShort(entries.size.toShort())
            putInt(cdSize)
            putInt(cdOffset)
            putShort(zipComment.size.toShort())
            if (zipComment.isNotEmpty()) {
                put(zipComment)
            }
        }.array()
        out.write(eocd)
    }

    private fun rawDeflate(input: ByteArray): ByteArray {
        val deflater = Deflater(Deflater.DEFAULT_COMPRESSION, true)
        try {
            deflater.setInput(input)
            deflater.finish()
            val bos = ByteArrayOutputStream()
            val buf = ByteArray(4096)
            while (!deflater.finished()) {
                val n = deflater.deflate(buf)
                if (n > 0) bos.write(buf, 0, n)
            }
            return bos.toByteArray()
        } finally {
            deflater.end()
        }
    }

    private fun createMemoryPipeSource(
        bytes: ByteArray,
        pipeError: IOException?,
    ): PrivilegedPackageInstaller.PipeSource {
        val bais = ByteArrayInputStream(bytes)
        return object : PrivilegedPackageInstaller.PipeSource {
            override fun inputStream(): InputStream = bais
            override fun checkError() {
                if (pipeError != null) throw pipeError
            }

            override fun close() {
                bais.close()
            }
        }
    }

    private fun createFileStagingTarget(stagedFile: File): PrivilegedPackageInstaller.ApkStagingTarget =
        object : PrivilegedPackageInstaller.ApkStagingTarget {
            override fun openWrite(sizeBytes: Long): OutputStream = FileOutputStream(stagedFile)
            override fun fsync(out: OutputStream) {}
            override fun openRead(): InputStream = FileInputStream(stagedFile)
        }

    private fun indexOfSubarray(haystack: ByteArray, needle: ByteArray): Int {
        outer@ for (i in 0..(haystack.size - needle.size)) {
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) continue@outer
            }
            return i
        }
        return -1
    }

    private fun buildSyntheticApk(
        leadingDexBytes: ByteArray,
        manifestBytes: ByteArray,
        trailingPayload: ByteArray,
        storedEntries: Boolean,
    ): ByteArray {
        val bos = ByteArrayOutputStream()
        ZipOutputStream(bos).use { zos ->
            fun put(name: String, data: ByteArray) {
                val entry = ZipEntry(name)
                if (storedEntries) {
                    entry.method = ZipEntry.STORED
                    entry.size = data.size.toLong()
                    entry.compressedSize = data.size.toLong()
                    val crc = CRC32()
                    crc.update(data)
                    entry.crc = crc.value
                }
                zos.putNextEntry(entry)
                zos.write(data)
                zos.closeEntry()
            }
            put("classes.dex", leadingDexBytes)
            put("AndroidManifest.xml", manifestBytes)
            put("resources.arsc", trailingPayload)
        }
        return bos.toByteArray()
    }

    companion object {
        /** Builds a minimal valid Android Binary XML (`ResXMLTree` `0x0003`) `<manifest>` document. */
        fun buildBinaryAndroidManifest(
            packageName: String,
            versionCodeMinor: Int,
            versionCodeMajor: Int,
            versionName: String,
            utf8Pool: Boolean,
        ): ByteArray {
            val strings = listOf(
                "versionCode",
                "versionCodeMajor",
                "versionName",
                "package",
                "http://schemas.android.com/apk/res/android",
                "manifest",
                packageName,
                versionName,
            )
            val resIds = intArrayOf(0x0101021b, 0x01010577, 0x0101021c)

            val stringPoolChunk = buildStringPoolChunk(strings, utf8Pool)
            val resMapChunk = ByteBuffer.allocate(8 + resIds.size * 4).order(ByteOrder.LITTLE_ENDIAN).apply {
                putShort(0x0180.toShort())
                putShort(8.toShort())
                putInt(8 + resIds.size * 4)
                for (id in resIds) putInt(id)
            }.array()

            val attrCount = if (versionCodeMajor != 0) 4 else 3
            val startElemSize = 16 + 20 + (attrCount * 20)
            val startElemChunk = ByteBuffer.allocate(startElemSize).order(ByteOrder.LITTLE_ENDIAN).apply {
                putShort(0x0102.toShort()) // RES_XML_START_ELEMENT_TYPE
                putShort(16.toShort())
                putInt(startElemSize)
                putInt(2)
                putInt(-1)

                // ResXMLTree_attrExt
                putInt(-1)
                putInt(5) // "manifest"
                putShort(20.toShort())
                putShort(20.toShort())
                putShort(attrCount.toShort())
                putShort(0)
                putShort(0)
                putShort(0)

                // Attr 0: package="..."
                putAttribute(ns = -1, name = 3, rawValue = 6, dataType = 0x03, data = 6)
                // Attr 1: android:versionCode
                putAttribute(ns = 4, name = 0, rawValue = -1, dataType = 0x10, data = versionCodeMinor)
                if (versionCodeMajor != 0) {
                    putAttribute(ns = 4, name = 1, rawValue = -1, dataType = 0x10, data = versionCodeMajor)
                }
                // Last attr: android:versionName
                putAttribute(ns = 4, name = 2, rawValue = 7, dataType = 0x03, data = 7)
            }.array()

            val totalSize = 8 + stringPoolChunk.size + resMapChunk.size + startElemChunk.size
            return ByteBuffer.allocate(totalSize).order(ByteOrder.LITTLE_ENDIAN).apply {
                putShort(0x0003.toShort()) // RES_XML_TYPE
                putShort(8.toShort())
                putInt(totalSize)
                put(stringPoolChunk)
                put(resMapChunk)
                put(startElemChunk)
            }.array()
        }

        private fun ByteBuffer.putAttribute(ns: Int, name: Int, rawValue: Int, dataType: Int, data: Int) {
            putInt(ns)
            putInt(name)
            putInt(rawValue)
            putShort(8.toShort())
            put(0.toByte())
            put(dataType.toByte())
            putInt(data)
        }

        private fun buildStringPoolChunk(strings: List<String>, utf8: Boolean): ByteArray {
            val encodedBlob = ByteArrayOutputStream()
            val offsets = IntArray(strings.size)
            for (i in strings.indices) {
                offsets[i] = encodedBlob.size()
                val s = strings[i]
                if (utf8) {
                    val utf8Bytes = s.toByteArray(StandardCharsets.UTF_8)
                    writeUtf8Len(encodedBlob, s.length)
                    writeUtf8Len(encodedBlob, utf8Bytes.size)
                    encodedBlob.write(utf8Bytes)
                    encodedBlob.write(0)
                } else {
                    val u16Bytes = s.toByteArray(StandardCharsets.UTF_16LE)
                    encodedBlob.write(s.length and 0xFF)
                    encodedBlob.write((s.length ushr 8) and 0xFF)
                    encodedBlob.write(u16Bytes)
                    encodedBlob.write(0)
                    encodedBlob.write(0)
                }
            }
            while (encodedBlob.size() % 4 != 0) {
                encodedBlob.write(0)
            }
            val stringBytes = encodedBlob.toByteArray()
            val headerSize = 28
            val stringsStart = headerSize + (strings.size * 4)
            val chunkSize = stringsStart + stringBytes.size
            return ByteBuffer.allocate(chunkSize).order(ByteOrder.LITTLE_ENDIAN).apply {
                putShort(0x0001.toShort())
                putShort(headerSize.toShort())
                putInt(chunkSize)
                putInt(strings.size)
                putInt(0)
                putInt(if (utf8) (1 shl 8) else 0)
                putInt(stringsStart)
                putInt(0)
                for (off in offsets) putInt(off)
                put(stringBytes)
            }.array()
        }

        private fun writeUtf8Len(out: ByteArrayOutputStream, len: Int) {
            if (len >= 0x80) {
                out.write(((len ushr 8) and 0x7F) or 0x80)
                out.write(len and 0xFF)
            } else {
                out.write(len)
            }
        }
    }
}
