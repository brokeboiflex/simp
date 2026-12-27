package com.anytech.simp.privileged

import android.os.ParcelFileDescriptor
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.SocketAddress
import java.nio.ByteBuffer
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.security.SecureRandom
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class ScrcpyLauncherTest {
    private fun locateBundledScrcpyJar(): File {
        val candidates = listOf(
            File("../providers/screen/src/main/assets/scrcpy-server-v3.3.3.jar"),
            File("providers/screen/src/main/assets/scrcpy-server-v3.3.3.jar"),
            File("android/providers/screen/src/main/assets/scrcpy-server-v3.3.3.jar"),
        )
        return candidates.firstOrNull { it.isFile }
            ?: error("Bundled scrcpy-server-v3.3.3.jar not found from working dir ${File(".").absolutePath}")
    }

    @Test
    fun formatsScidAsEightLowercaseHexDigitsMatchingScrcpyServer() {
        assertEquals("00000001", ScrcpyLauncher.formatScidHex(1))
        assertEquals("0000000f", ScrcpyLauncher.formatScidHex(0x0f))
        assertEquals("00abcdef", ScrcpyLauncher.formatScidHex(0x00abcdef))
        assertEquals("12345678", ScrcpyLauncher.formatScidHex(0x12345678))
        assertEquals("7fffffff", ScrcpyLauncher.formatScidHex(Int.MAX_VALUE))

        assertEquals("scrcpy_00000001", ScrcpyLauncher.socketNameForScidHex("00000001"))
        assertEquals("scrcpy_7fffffff", ScrcpyLauncher.socketNameForScidHex("7fffffff"))

        for (bad in listOf(0, -1, Int.MIN_VALUE)) {
            try {
                ScrcpyLauncher.formatScidHex(bad)
                fail("Expected IllegalArgumentException for scid=$bad")
            } catch (_: IllegalArgumentException) {
            }
        }
        for (badHex in listOf(null, "", "1234567", "123456789", "00000000", "ABCDEF12", "1234567g")) {
            try {
                ScrcpyLauncher.socketNameForScidHex(badHex)
                fail("Expected IllegalArgumentException for scidHex=$badHex")
            } catch (_: IllegalArgumentException) {
            }
        }
    }

    @Test
    fun nextPositiveScidAlwaysProducesValidEightDigitHex() {
        val rng = SecureRandom()
        repeat(256) {
            val scid = ScrcpyLauncher.nextPositiveScid(rng)
            assertTrue(scid in 1..Int.MAX_VALUE)
            val hex = ScrcpyLauncher.formatScidHex(scid)
            assertEquals(8, hex.length)
            assertEquals("scrcpy_$hex", ScrcpyLauncher.socketNameForScidHex(hex))
            assertEquals(scid, hex.toInt(16))
        }
    }

    @Test
    fun verifiesOfficialScrcpyJarAndRejectsTamperedTruncatedOrOversizedStreams() {
        val jarFile = locateBundledScrcpyJar()
        val raw = jarFile.readBytes()
        assertEquals(ScrcpyLauncher.SCRCPY_JAR_EXPECTED_BYTES, raw.size)
        assertEquals(ScrcpyLauncher.SCRCPY_JAR_EXPECTED_SHA256, ScrcpyLauncher.sha256Hex(raw))

        val verified = jarFile.inputStream().use { ScrcpyLauncher.readAndVerifyServerJar(it) }
        assertEquals(raw.size, verified.size)

        // Single bit flip rejected.
        val tampered = raw.copyOf()
        tampered[tampered.size / 2] = (tampered[tampered.size / 2].toInt() xor 0x01).toByte()
        try {
            ScrcpyLauncher.readAndVerifyServerJar(ByteArrayInputStream(tampered))
            fail("Expected SecurityException for tampered JAR")
        } catch (_: SecurityException) {
        }

        // Truncated rejected.
        try {
            ScrcpyLauncher.readAndVerifyServerJar(ByteArrayInputStream(raw, 0, raw.size - 1))
            fail("Expected SecurityException for truncated JAR")
        } catch (_: SecurityException) {
        }

        // Infinite stream aborts immediately past expected size without unbounded allocation.
        var bytesProduced = 0
        val infiniteStream = object : InputStream() {
            override fun read(): Int {
                bytesProduced++
                return 0x41
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                val n = minOf(len, 4096)
                for (i in 0 until n) b[off + i] = 0x41
                bytesProduced += n
                return n
            }
        }
        try {
            ScrcpyLauncher.readAndVerifyServerJar(infiniteStream)
            fail("Expected SecurityException for oversized JAR stream")
        } catch (_: SecurityException) {
            assertTrue(bytesProduced <= ScrcpyLauncher.SCRCPY_JAR_EXPECTED_BYTES + 8192)
        }
    }

    @Test
    fun buildsExactScrcpyV333CommandLineAndValidatesBounds() {
        val cmd = ScrcpyLauncher.buildAppProcessCommand(
            "00a1b2c3",
            "h265",
            1280,
            30,
            4_000_000,
            false,
            true,
        )
        assertEquals(
            listOf(
                "/system/bin/app_process",
                "/",
                "com.genymobile.scrcpy.Server",
                "3.3.3",
                "scid=00a1b2c3",
                "log_level=info",
                "tunnel_forward=false",
                "video=true",
                "audio=false",
                "control=false",
                "video_codec=h265",
                "max_size=1280",
                "max_fps=30",
                "video_bit_rate=4000000",
                "power_on=true",
                "send_device_meta=true",
                "send_codec_meta=true",
                "send_frame_meta=true",
                "send_dummy_byte=false",
                "cleanup=false",
            ),
            cmd,
        )

        for (badCall in listOf<() -> Unit>(
            { ScrcpyLauncher.buildAppProcessCommand("00a1b2c3", "av1", 1280, 30, 4_000_000, true, true) },
            { ScrcpyLauncher.buildAppProcessCommand("00a1b2c3", "h264", 239, 30, 4_000_000, true, true) },
            { ScrcpyLauncher.buildAppProcessCommand("00a1b2c3", "h264", 4097, 30, 4_000_000, true, true) },
            { ScrcpyLauncher.buildAppProcessCommand("00a1b2c3", "h264", 1280, 0, 4_000_000, true, true) },
            { ScrcpyLauncher.buildAppProcessCommand("00a1b2c3", "h264", 1280, 121, 4_000_000, true, true) },
            { ScrcpyLauncher.buildAppProcessCommand("00a1b2c3", "h264", 1280, 30, 99_999, true, true) },
            { ScrcpyLauncher.buildAppProcessCommand("00a1b2c3", "h264", 1280, 30, 50_000_001, true, true) },
        )) {
            try {
                badCall()
                fail("Expected IllegalArgumentException")
            } catch (_: IllegalArgumentException) {
            }
        }
    }

    @Test
    fun diagnosticBufferPrefersErrorLineAndBoundsTotalLength() {
        val buf = ScrcpyLauncher.DiagnosticBuffer(256)
        buf.appendLine("[server] INFO: Device: [Xiaomi] Redmi (Android 14)")
        buf.appendLine("[server] ERROR: Could not create default video encoder for h265")
        buf.appendLine("java.io.IOException: Failed to init codec")
        assertEquals("Could not create default video encoder for h265", buf.summary())

        val noErr = ScrcpyLauncher.DiagnosticBuffer(256)
        repeat(30) { idx -> noErr.appendLine("line-$idx-0123456789abcdef") }
        assertTrue(noErr.summary().length <= 256)
    }

    /**
     * Opens a connected pair of REAL OS kernel `AF_UNIX` `SOCK_STREAM` [SocketChannel]s via JDK 17
     * `StandardProtocolFamily.UNIX` + `UnixDomainSocketAddress` (resolved reflectively so unit test
     * compilation against `android.jar` `jvmTarget 1.8` succeeds cleanly).
     */
    private fun openRealPosixUnixSocketPair(): Pair<SocketChannel, SocketChannel> {
        @Suppress("UNCHECKED_CAST")
        val stdFamilyClass = Class.forName("java.net.StandardProtocolFamily") as Class<out Enum<*>>
        val unixFamily = java.lang.Enum.valueOf(stdFamilyClass, "UNIX")
        val protocolFamilyClass = Class.forName("java.net.ProtocolFamily")
        val unixAddrClass = Class.forName("java.net.UnixDomainSocketAddress")
        val addressOf = unixAddrClass.getMethod("of", String::class.java)
        val openServer = ServerSocketChannel::class.java.getMethod("open", protocolFamilyClass)
        val openClient = SocketChannel::class.java.getMethod("open", SocketAddress::class.java)

        val tempDir = Files.createTempDirectory("scrcpy-unix-")
        val sockFile = tempDir.resolve("s.sock").toFile()
        val addr = addressOf.invoke(null, sockFile.absolutePath) as SocketAddress
        val server = openServer.invoke(null, unixFamily) as ServerSocketChannel
        return try {
            server.bind(addr)
            val clientEnd = openClient.invoke(null, addr) as SocketChannel
            val brokerEnd = server.accept()
            brokerEnd to clientEnd
        } finally {
            try {
                server.close()
            } catch (_: Throwable) {
            }
            sockFile.delete()
            tempDir.toFile().delete()
        }
    }

    private class TrackableChannelStream(
        private val channel: SocketChannel,
        private val onEnteringRead: ((Thread) -> Unit)? = null,
        private val onClosedOnce: () -> Unit,
    ) {
        private val closed = AtomicBoolean(false)

        fun closeOnce() {
            if (closed.compareAndSet(false, true)) {
                onClosedOnce()
            }
        }

        fun inputStream(): InputStream = object : InputStream() {
            override fun read(): Int {
                val one = ByteArray(1)
                val n = read(one, 0, 1)
                return if (n <= 0) -1 else (one[0].toInt() and 0xff)
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (len == 0) return 0
                onEnteringRead?.invoke(Thread.currentThread())
                val buf = ByteBuffer.wrap(b, off, len)
                return channel.read(buf)
            }

            override fun close() {
                closeOnce()
            }
        }

        fun outputStream(): OutputStream = object : OutputStream() {
            override fun write(b: Int) {
                write(byteArrayOf(b.toByte()), 0, 1)
            }

            override fun write(b: ByteArray, off: Int, len: Int) {
                val buf = ByteBuffer.wrap(b, off, len)
                while (buf.hasRemaining()) {
                    val w = channel.write(buf)
                    if (w <= 0) throw IOException("Short write on AF_UNIX channel")
                }
            }

            override fun close() {
                closeOnce()
            }
        }
    }

    private class SimulatedScrcpyServerPeer(
        val scidHex: String,
        val control: Boolean,
        val videoServerSide: SocketChannel,
        val controlServerSide: SocketChannel?,
        val process: FakeChildProcess,
    ) : Closeable {
        override fun close() {
            try {
                videoServerSide.close()
            } catch (_: Throwable) {
            }
            try {
                controlServerSide?.close()
            } catch (_: Throwable) {
            }
            process.destroyForcibly()
            process.closeStreamsQuietly()
        }
    }

    private class FakeChildProcess(
        private val openHandles: AtomicInteger,
    ) : ScrcpyLauncher.ChildProcessHandle {
        private val alive = AtomicBoolean(true)
        private val streamClosed = AtomicBoolean(false)

        init {
            openHandles.incrementAndGet()
        }

        private val logStream = object : InputStream() {
            override fun read(): Int = -1
            override fun close() {
                if (streamClosed.compareAndSet(false, true)) {
                    openHandles.decrementAndGet()
                }
            }
        }

        fun markExited() {
            alive.set(false)
        }

        override fun getCombinedOutput(): InputStream = logStream

        override fun isAlive(): Boolean = alive.get()

        override fun destroyForcibly() {
            alive.set(false)
        }

        override fun closeStreamsQuietly() {
            try {
                logStream.close()
            } catch (_: Throwable) {
            }
        }
    }

    private class TrackableJarSource(
        private val bytes: ByteArray,
    ) : ScrcpyLauncher.JarByteSource {
        val closed = AtomicBoolean(false)

        override fun openStream(): InputStream = object : ByteArrayInputStream(bytes) {
            override fun close() {
                super.close()
                closed.set(true)
            }
        }

        override fun close() {
            closed.set(true)
        }
    }

    private class FakeDeathHandle(initialAlive: Boolean = true) : ScrcpyLauncher.ClientDeathHandle {
        val alive = AtomicBoolean(initialAlive)
        val linkedCallbacks = CopyOnWriteArrayList<Runnable>()

        override fun isAlive(): Boolean = alive.get()

        override fun linkToDeath(onDeath: Runnable): Boolean {
            if (!alive.get()) return false
            linkedCallbacks.add(onDeath)
            return true
        }

        override fun unlinkToDeath(onDeath: Runnable) {
            linkedCallbacks.remove(onDeath)
        }
    }

    private class PosixClientSocketHandle(
        val channel: SocketChannel,
        private val openHandles: AtomicInteger,
    ) : Closeable {
        private val closed = AtomicBoolean(false)

        init {
            openHandles.incrementAndGet()
        }

        fun readAllUntilEof(): ByteArray {
            val out = ByteArrayOutputStream()
            val buf = ByteBuffer.allocate(4_096)
            while (true) {
                buf.clear()
                val n = channel.read(buf)
                if (n < 0) break
                if (n > 0) {
                    out.write(buf.array(), 0, n)
                }
            }
            return out.toByteArray()
        }

        fun readExact(count: Int): ByteArray {
            val out = ByteArray(count)
            val buf = ByteBuffer.wrap(out)
            while (buf.hasRemaining()) {
                val n = channel.read(buf)
                if (n < 0) throw IOException("Unexpected EOF after ${buf.position()}/$count bytes")
            }
            return out
        }

        override fun close() {
            if (closed.compareAndSet(false, true)) {
                try {
                    channel.close()
                } catch (_: Throwable) {
                }
                openHandles.decrementAndGet()
            }
        }
    }

    private inner class PosixLauncherHarness {
        val validJarBytes: ByteArray = locateBundledScrcpyJar().readBytes()
        val openHandles = AtomicInteger(0)
        val openDups = AtomicInteger(0)
        val dupCallCount = AtomicInteger(0)
        val spawnCount = AtomicInteger(0)

        @Volatile
        var failDupOnAttempt: Int = -1

        @Volatile
        var spawnHook: (() -> Unit)? = null

        @Volatile
        var onDupReadEntered: ((Thread) -> Unit)? = null

        private val listeningQueues = ConcurrentHashMap<String, LinkedBlockingQueue<SocketChannel>>()
        val spawnedPeers = Collections.synchronizedList(ArrayList<SimulatedScrcpyServerPeer>())

        val env = object : ScrcpyLauncher.LauncherEnvironment {
            override fun stageVerifiedJar(verifiedJarBytes: ByteArray): String =
                "/tmp/verified-scrcpy-v3.3.3.jar"

            override fun bindServerSocket(abstractSocketName: String): ScrcpyLauncher.ListeningChannel {
                if (listeningQueues.containsKey(abstractSocketName)) {
                    throw IOException("Abstract socket already bound: $abstractSocketName")
                }
                val acceptQueue = LinkedBlockingQueue<SocketChannel>()
                listeningQueues[abstractSocketName] = acceptQueue
                val serverClosed = AtomicBoolean(false)
                openHandles.incrementAndGet()

                return object : ScrcpyLauncher.ListeningChannel {
                    override fun accept(): ScrcpyLauncher.LocalStreamSocket {
                        val accepted = acceptQueue.poll(2, TimeUnit.SECONDS)
                            ?: throw IOException("Accept timed out on $abstractSocketName")
                        if (serverClosed.get()) {
                            try {
                                accepted.close()
                            } catch (_: Throwable) {
                            }
                            throw IOException("Server socket closed")
                        }
                        val localClosed = AtomicBoolean(false)
                        openHandles.incrementAndGet()
                        val closeLocalOnce = {
                            if (localClosed.compareAndSet(false, true)) {
                                try {
                                    accepted.shutdownInput()
                                } catch (_: Throwable) {
                                }
                                try {
                                    accepted.shutdownOutput()
                                } catch (_: Throwable) {
                                }
                                try {
                                    accepted.close()
                                } catch (_: Throwable) {
                                }
                                openHandles.decrementAndGet()
                            }
                        }
                        val streamHelper = TrackableChannelStream(accepted) { closeLocalOnce() }
                        return object : ScrcpyLauncher.LocalStreamSocket {
                            override fun openInputStream(): InputStream = streamHelper.inputStream()
                            override fun openOutputStream(): OutputStream = streamHelper.outputStream()
                            override fun shutdownAndClose() = closeLocalOnce()
                            override fun close() = closeLocalOnce()
                        }
                    }

                    override fun shutdownAndClose() {
                        if (serverClosed.compareAndSet(false, true)) {
                            listeningQueues.remove(abstractSocketName)
                            while (true) {
                                val leftover = acceptQueue.poll() ?: break
                                try {
                                    leftover.close()
                                } catch (_: Throwable) {
                                }
                            }
                            openHandles.decrementAndGet()
                        }
                    }

                    override fun close() = shutdownAndClose()
                }
            }

            override fun spawnProcess(
                cmd: List<String>,
                stagedJarPath: String,
            ): ScrcpyLauncher.ChildProcessHandle {
                spawnCount.incrementAndGet()
                spawnHook?.invoke()

                val scidArg = cmd.first { it.startsWith("scid=") }.removePrefix("scid=")
                val control = cmd.contains("control=true")
                val socketName = ScrcpyLauncher.socketNameForScidHex(scidArg)
                val acceptQueue = listeningQueues[socketName]
                    ?: throw IOException("Listening socket missing for $socketName")

                val (brokerSideVideo, serverSideVideo) = openRealPosixUnixSocketPair()
                acceptQueue.offer(brokerSideVideo)

                var serverSideControl: SocketChannel? = null
                if (control) {
                    val (brokerSideCtrl, srvCtrl) = openRealPosixUnixSocketPair()
                    serverSideControl = srvCtrl
                    acceptQueue.offer(brokerSideCtrl)
                }

                val proc = FakeChildProcess(openHandles)
                spawnedPeers.add(
                    SimulatedScrcpyServerPeer(
                        scidHex = scidArg,
                        control = control,
                        videoServerSide = serverSideVideo,
                        controlServerSide = serverSideControl,
                        process = proc,
                    ),
                )
                return proc
            }

            override fun createSocketPair(): ScrcpyLauncher.SocketPairResources {
                val (brokerChannel, clientChannel) = openRealPosixUnixSocketPair()
                // POSIX FD refcount across brokerEndpoint + all dup() handles sharing brokerChannel.
                val brokerRefCount = AtomicInteger(1)
                val brokerHandleClosed = AtomicBoolean(false)
                openHandles.incrementAndGet()

                fun releaseBrokerRef() {
                    if (brokerRefCount.decrementAndGet() == 0) {
                        try {
                            brokerChannel.close()
                        } catch (_: Throwable) {
                        }
                    }
                }

                fun shutdownBrokerRdWr() {
                    // Exact POSIX SHUT_RDWR semantics (SHUT_WR + SHUT_RD) on the shared AF_UNIX endpoint.
                    try {
                        brokerChannel.shutdownOutput()
                    } catch (_: Throwable) {
                    }
                    try {
                        brokerChannel.shutdownInput()
                    } catch (_: Throwable) {
                    }
                }

                val brokerEndpoint = object : ScrcpyLauncher.BrokerSocketEndpoint {
                    override fun dup(): ScrcpyLauncher.DupHandle {
                        val attempt = dupCallCount.incrementAndGet()
                        if (attempt == failDupOnAttempt) {
                            throw IOException("Simulated EMFILE on dup #$attempt")
                        }
                        brokerRefCount.incrementAndGet()
                        openHandles.incrementAndGet()
                        openDups.incrementAndGet()
                        val dupClosed = AtomicBoolean(false)
                        val closeDupOnce = {
                            if (dupClosed.compareAndSet(false, true)) {
                                openDups.decrementAndGet()
                                openHandles.decrementAndGet()
                                releaseBrokerRef()
                            }
                        }
                        val streamHelper = TrackableChannelStream(
                            channel = brokerChannel,
                            onEnteringRead = { t -> onDupReadEntered?.invoke(t) },
                        ) { closeDupOnce() }
                        return object : ScrcpyLauncher.DupHandle {
                            override fun openInputStream(): InputStream = streamHelper.inputStream()
                            override fun openOutputStream(): OutputStream = streamHelper.outputStream()
                            override fun shutdownRdWr() = shutdownBrokerRdWr()
                            override fun close() = closeDupOnce()
                        }
                    }

                    override fun shutdownRdWr() = shutdownBrokerRdWr()

                    override fun close() {
                        if (brokerHandleClosed.compareAndSet(false, true)) {
                            openHandles.decrementAndGet()
                            releaseBrokerRef()
                        }
                    }
                }

                val clientHandle = PosixClientSocketHandle(clientChannel, openHandles)
                return object : ScrcpyLauncher.SocketPairResources {
                    override fun brokerEndpoint(): ScrcpyLauncher.BrokerSocketEndpoint = brokerEndpoint
                    override fun clientCloseable(): Closeable = clientHandle
                    override fun clientPfdOrNull(): ParcelFileDescriptor? = null
                }
            }

            override fun monotonicMillis(): Long = TimeUnit.NANOSECONDS.toMillis(System.nanoTime())
        }

        val launcher = ScrcpyLauncher(10_123, env, 1_500L)

        fun defaultOpts(control: Boolean = true) =
            ScrcpyLauncher.StartOptions("h264", 1280, 30, 4_000_000, control, true)
    }

    private fun awaitTrue(timeoutMs: Long = 2_000L, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (System.nanoTime() < deadline) {
            if (condition()) return
            Thread.sleep(10L)
        }
        assertTrue("Condition did not settle within ${timeoutMs}ms", condition())
    }

    @Test
    fun enforcesMaxTwoConcurrentSessionsRejectsValidAndFailingThirdCallsWithoutEvictingLiveSessions() {
        val h = PosixLauncherHarness()
        val death1 = FakeDeathHandle()
        val death2 = FakeDeathHandle()

        // 1. Start 2 concurrent live sessions (session 1 with control=true, session 2 with control=false).
        val jar1 = TrackableJarSource(h.validJarBytes)
        val res1 = h.launcher.startScrcpyInternal(jar1, h.defaultOpts(control = true), death1)
        assertNull(res1.error)
        assertNotNull(res1.session)
        assertTrue(jar1.closed.get())

        val jar2 = TrackableJarSource(h.validJarBytes)
        val res2 = h.launcher.startScrcpyInternal(jar2, h.defaultOpts(control = false), death2)
        assertNull(res2.error)
        assertNotNull(res2.session)
        assertTrue(jar2.closed.get())
        assertEquals(2, h.launcher.activeSessionCount())

        val clientVideo1 = res1.session.takeClientVideoCloseableForTest() as PosixClientSocketHandle
        val clientCtrl1 = res1.session.takeClientControlCloseableForTest() as PosixClientSocketHandle
        val clientVideo2 = res2.session.takeClientVideoCloseableForTest() as PosixClientSocketHandle
        val peer1 = h.spawnedPeers.first { it.scidHex == res1.scidHex }
        val peer2 = h.spawnedPeers.first { it.scidHex == res2.scidHex }

        // 2. Valid 3rd startScrcpy MUST reject cleanly, close its JAR source, spawn 0 processes, and keep 1 & 2 alive!
        val spawnsBeforeThird = h.spawnCount.get()
        val jar3Valid = TrackableJarSource(h.validJarBytes)
        val res3Valid = h.launcher.startScrcpyInternal(jar3Valid, h.defaultOpts(control = true), FakeDeathHandle())
        assertNull(res3Valid.session)
        assertNotNull(res3Valid.error)
        assertTrue(res3Valid.error.contains("Maximum concurrent scrcpy sessions (2) reached"))
        assertTrue("3rd call JAR FD/source must be closed", jar3Valid.closed.get())
        assertEquals(spawnsBeforeThird, h.spawnCount.get())
        assertTrue(res1.session.isAliveInternal)
        assertTrue(res2.session.isAliveInternal)
        assertEquals(2, h.launcher.activeSessionCount())

        // 3. Failing 3rd startScrcpy calls (bad options, tampered JAR, dead client token, and direct startScrcpy PFD close)
        //    MUST also reject cleanly, close their JAR FD/source, and leave sessions 1 & 2 untouched!
        val jarBadOpts = TrackableJarSource(h.validJarBytes)
        try {
            h.launcher.startScrcpyInternal(
                jarBadOpts,
                ScrcpyLauncher.StartOptions("h264", 1280, 0, 4_000_000, true, true),
                FakeDeathHandle(),
            )
            fail("Expected IllegalArgumentException for invalid maxFps=0")
        } catch (_: IllegalArgumentException) {
        }
        assertTrue(jarBadOpts.closed.get())

        val tamperedBytes = h.validJarBytes.copyOf().also { it[10] = (it[10].toInt() xor 0x55).toByte() }
        val jarTampered = TrackableJarSource(tamperedBytes)
        try {
            h.launcher.startScrcpyInternal(jarTampered, h.defaultOpts(), FakeDeathHandle())
            fail("Expected SecurityException for tampered JAR")
        } catch (_: SecurityException) {
        }
        assertTrue(jarTampered.closed.get())

        val jarDeadToken = TrackableJarSource(h.validJarBytes)
        try {
            h.launcher.startScrcpyInternal(jarDeadToken, h.defaultOpts(), FakeDeathHandle(initialAlive = false))
            fail("Expected IllegalArgumentException for dead clientDeathToken")
        } catch (_: IllegalArgumentException) {
        }
        assertTrue(jarDeadToken.closed.get())

        // Verify direct startScrcpy(ParcelFileDescriptor, Bundle, IBinder) closes serverJarFd in finally on rejection.
        val pfdClosed = AtomicBoolean(false)
        val trackingPfd = object : ParcelFileDescriptor(null) {
            override fun close() {
                pfdClosed.set(true)
            }
        }
        try {
            h.launcher.startScrcpy(trackingPfd, null, null)
            fail("Expected IllegalArgumentException for null options")
        } catch (_: IllegalArgumentException) {
        }
        assertTrue("startScrcpy must close serverJarFd in finally", pfdClosed.get())

        // Prove BOTH established sessions 1 & 2 are STILL actively streaming real bytes after all 3rd-session rejections!
        val msg1 = "live-video-session-1".toByteArray()
        val msg2 = "live-video-session-2".toByteArray()
        peer1.videoServerSide.write(ByteBuffer.wrap(msg1))
        peer2.videoServerSide.write(ByteBuffer.wrap(msg2))
        assertArrayEquals(msg1, clientVideo1.readExact(msg1.size))
        assertArrayEquals(msg2, clientVideo2.readExact(msg2.size))

        // 4. Concurrent overflow race for slot #2: stop session 2 (leaving session 1 active), then race two concurrent
        //    startScrcpy calls past hasAvailableSessionSlot() simultaneously via spawnHook barrier!
        res2.session.stopInternal(true)
        clientVideo2.close()
        peer2.close()
        assertEquals(1, h.launcher.activeSessionCount())
        assertTrue(res1.session.isAliveInternal)

        val bothEnteredSpawn = CountDownLatch(2)
        val releaseSpawn = CountDownLatch(1)
        h.spawnHook = {
            bothEnteredSpawn.countDown()
            releaseSpawn.await(2, TimeUnit.SECONDS)
        }
        val raceOutcomes = CopyOnWriteArrayList<ScrcpyLauncher.StartOutcome>()
        val tA = Thread {
            raceOutcomes.add(
                h.launcher.startScrcpyInternal(
                    TrackableJarSource(h.validJarBytes),
                    h.defaultOpts(control = false),
                    FakeDeathHandle(),
                ),
            )
        }
        val tB = Thread {
            raceOutcomes.add(
                h.launcher.startScrcpyInternal(
                    TrackableJarSource(h.validJarBytes),
                    h.defaultOpts(control = false),
                    FakeDeathHandle(),
                ),
            )
        }
        tA.start()
        tB.start()
        assertTrue(bothEnteredSpawn.await(2, TimeUnit.SECONDS))
        releaseSpawn.countDown()
        tA.join(2_000L)
        tB.join(2_000L)
        h.spawnHook = null

        assertEquals(2, raceOutcomes.size)
        assertEquals(1, raceOutcomes.count { it.session != null && it.error == null })
        assertEquals(
            1,
            raceOutcomes.count {
                it.session == null && it.error?.contains("Maximum concurrent scrcpy sessions") == true
            },
        )
        // Session 1 MUST still be alive (the overflow loser stopped itself rather than evicting session 1!).
        assertTrue("Established session 1 must never be evicted by concurrent race", res1.session.isAliveInternal)
        assertEquals(2, h.launcher.activeSessionCount())
        val winner = raceOutcomes.first { it.session != null }.session
        val winnerVideo = winner.takeClientVideoCloseableForTest() as PosixClientSocketHandle

        // 5. Dead session pruning: when session 1's child process exits on its own, a new session prunes it and starts.
        peer1.process.markExited()
        assertFalse(res1.session.isAliveInternal)
        val resAfterPrune = h.launcher.startScrcpyInternal(
            TrackableJarSource(h.validJarBytes),
            h.defaultOpts(control = false),
            FakeDeathHandle(),
        )
        assertNull(resAfterPrune.error)
        assertNotNull(resAfterPrune.session)
        assertEquals(2, h.launcher.activeSessionCount())
        val prunedReplacementVideo = resAfterPrune.session.takeClientVideoCloseableForTest() as PosixClientSocketHandle

        // Clean up everything and verify zero leaked FDs/handles.
        h.launcher.stopAll()
        clientVideo1.close()
        clientCtrl1.close()
        winnerVideo.close()
        prunedReplacementVideo.close()
        h.spawnedPeers.forEach { it.close() }
        awaitTrue { h.openDups.get() == 0 && h.openHandles.get() == 0 }
        assertEquals(0, h.launcher.activeSessionCount())
    }

    @Test
    fun partialDupFailureClosesAlreadyDupedHandlesStartsZeroPumpThreadsAndLeaksZeroFdsOrSessions() {
        // For control=true, startPumps() performs 4 dup() calls:
        // #1 videoOutDup, #2 videoEofDup, #3 ctrlInDup, #4 ctrlOutDup.
        for (failingAttempt in 1..4) {
            val h = PosixLauncherHarness()
            h.failDupOnAttempt = failingAttempt
            val jarSource = TrackableJarSource(h.validJarBytes)
            val death = FakeDeathHandle()

            val outcome = h.launcher.startScrcpyInternal(jarSource, h.defaultOpts(control = true), death)
            assertNull("Expected null session when dup #$failingAttempt fails", outcome.session)
            assertNotNull(outcome.error)
            assertTrue(outcome.error.contains("Simulated EMFILE on dup #$failingAttempt"))
            assertTrue("JAR source must be closed on dup #$failingAttempt failure", jarSource.closed.get())
            assertEquals("Zero active sessions may remain", 0, h.launcher.activeSessionCount())
            assertTrue("Death callback must be unlinked on failure", death.linkedCallbacks.isEmpty())

            // Close the simulated server-side sockets created during spawnProcess, then verify ZERO broker/dup/client FDs leaked!
            h.spawnedPeers.forEach { it.close() }
            awaitTrue { h.openDups.get() == 0 && h.openHandles.get() == 0 }
            assertEquals("Zero dup handles may leak on dup #$failingAttempt failure", 0, h.openDups.get())
            assertEquals("Zero socket/process handles may leak on dup #$failingAttempt failure", 0, h.openHandles.get())
        }
    }

    @Test
    fun cleanVideoEofUnblocksVideoEofWatcherImmediatelyOnRealPosixSocketPairWhileClientDrainsBufferedBytes() {
        val h = PosixLauncherHarness()
        val eofEnteringRead = CountDownLatch(1)
        h.onDupReadEntered = { thread ->
            if (thread.name.startsWith("scrcpy-eof-")) {
                eofEnteringRead.countDown()
            }
        }
        val outcome = h.launcher.startScrcpyInternal(
            TrackableJarSource(h.validJarBytes),
            h.defaultOpts(control = false),
            FakeDeathHandle(),
        )
        assertNull(outcome.error)
        val session = outcome.session
        assertNotNull(session)

        val pumpThreads = session.snapshotPumpThreadsForTest()
        assertEquals(2, pumpThreads.size)
        val eofWatcherThread = pumpThreads.first { it.name.startsWith("scrcpy-eof-") }
        val videoPumpThread = pumpThreads.first { it.name.startsWith("scrcpy-video-") }
        assertTrue(eofWatcherThread.isAlive)

        // Client takes clientVideo but does NOT read or close it yet!
        val clientVideo = session.takeClientVideoCloseableForTest() as PosixClientSocketHandle
        assertTrue(
            "Expected videoEofWatcher to enter POSIX AF_UNIX read() on videoEofDup",
            eofEnteringRead.await(2, TimeUnit.SECONDS),
        )
        assertTrue("videoEofWatcher should be blocked in read() while stream is live", eofWatcherThread.isAlive)

        // Simulated scrcpy-server writes 3,500 bytes of video and closes its video socket cleanly (cleanVideoEof = true -> stopInternal(false)).
        val peer = h.spawnedPeers.single()
        val expectedPayload = ByteArray(3_500) { idx -> ((idx * 31 + 7) and 0xff).toByte() }
        peer.videoServerSide.write(ByteBuffer.wrap(expectedPayload))
        peer.videoServerSide.close()

        // BOTH videoPump AND videoEofWatcher MUST unblock and exit promptly even though clientVideo is STILL OPEN!
        videoPumpThread.join(1_500L)
        eofWatcherThread.join(1_500L)
        assertFalse("videoPump must terminate on clean video EOF", videoPumpThread.isAlive)
        assertFalse(
            "videoEofWatcher must unblock from POSIX read() on stopInternal(false) even while clientVideo is open",
            eofWatcherThread.isAlive,
        )

        // Now client drains clientVideo AFTER broker endpoints and pump threads have completely shut down & closed:
        // every buffered byte MUST arrive intact followed by clean EOF!
        val drainedByClient = clientVideo.readAllUntilEof()
        assertArrayEquals(expectedPayload, drainedByClient)

        clientVideo.close()
        peer.close()
        awaitTrue { h.openDups.get() == 0 && h.openHandles.get() == 0 }
        assertEquals(0, h.launcher.activeSessionCount())
    }
}
