package com.anytech.simp.providers.screen

import com.anytech.simp.core.CapabilityProvider
import com.anytech.simp.privileged.ScrcpyLauncher
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.util.Collections
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class ScreenStreamHeaderAndEngineTest {
    private fun json(raw: String): JsonObject = JsonParser.parseString(raw).asJsonObject

    private fun buildScrcpyHeader(
        deviceName: String,
        codecId: Int = ScreenFraming.CODEC_ID_H264,
        width: Int = 576,
        height: Int = 1280,
    ): ByteArray {
        val out = ByteArray(ScreenFraming.STREAM_HEADER_BYTES)
        val nameBytes = deviceName.toByteArray(StandardCharsets.UTF_8)
        val copyLen = minOf(nameBytes.size, ScreenFraming.DEVICE_NAME_BYTES - 1)
        System.arraycopy(nameBytes, 0, out, 0, copyLen)
        ByteBuffer.wrap(out, 64, 12).apply {
            putInt(codecId)
            putInt(width)
            putInt(height)
        }
        return out
    }

    private fun locateSampleScrcpyStream(): ByteArray {
        val candidates = listOf(
            File("../../../sdk/js/tests/fixtures/scrcpy-v3.3.3-sample.bin"),
            File("../sdk/js/tests/fixtures/scrcpy-v3.3.3-sample.bin"),
            File("sdk/js/tests/fixtures/scrcpy-v3.3.3-sample.bin"),
        )
        val found = candidates.firstOrNull { it.isFile }
            ?: error("scrcpy-v3.3.3-sample.bin not found from ${File(".").absolutePath}")
        return found.readBytes()
    }

    private fun locateBundledJarAndLicense(): Pair<File, File> {
        val roots = listOf(
            File("src/main/assets"),
            File("providers/screen/src/main/assets"),
            File("android/providers/screen/src/main/assets"),
        )
        val root = roots.firstOrNull { File(it, ScrcpyLauncher.SCRCPY_ASSET_NAME).isFile }
            ?: error("assets directory not found from ${File(".").absolutePath}")
        return File(root, ScrcpyLauncher.SCRCPY_ASSET_NAME) to File(root, "licenses/scrcpy.txt")
    }

    @Test
    fun bundledScrcpyJarMatchesOfficialV333Sha256AndIncludesApache2License() {
        val (jar, license) = locateBundledJarAndLicense()
        assertEquals(90_164L, jar.length())
        val verified = jar.inputStream().use { ScrcpyLauncher.readAndVerifyServerJar(it) }
        assertEquals(90_164, verified.size)
        assertEquals(
            "7e70323ba7f259649dd4acce97ac4fefbae8102b2c6d91e2e7be613fd5354be0",
            ScrcpyLauncher.sha256Hex(verified),
        )
        assertTrue(license.isFile)
        val licenseText = license.readText(StandardCharsets.UTF_8)
        assertTrue(licenseText.contains("Apache License"))
        assertTrue(licenseText.contains("Version 2.0"))
        assertEquals("0000002a", ScrcpyLauncher.formatScidHex(0x2a))
    }

    @Test
    fun headerSnifferReassemblesRealCapturedScrcpyStreamAcrossArbitraryFragmentationWithZeroByteLoss() {
        val realStream = locateSampleScrcpyStream()
        assertTrue(realStream.size > 12_000)

        val fragmentPatterns = listOf(
            // 1 byte at a time through the 76-byte header, then prime-sized chunks.
            List(90) { 1 } + listOf(137, 1021, 4099, 8192),
            // Split mid-deviceName (23), mid-codecId (43 -> byte 66), mid-width (4 -> byte 70), mid-height (3 -> byte 73), finish header + payload (19).
            listOf(23, 43, 4, 3, 19, 512, 70_000),
            // Exact 64B device meta + 12B codec meta + packets.
            listOf(64, 12, 32, 12_000, 4096),
            // Whole stream in a single giant read (> 64 KiB test synthetic tail too).
            listOf(realStream.size),
        )

        for (pattern in fragmentPatterns) {
            val sniffer = ScrcpyHeaderSniffer()
            val emittedWsPayloads = ByteArrayOutputStream(realStream.size)
            var parsedHeader: ScrcpyStreamHeader? = null
            var pos = 0
            var stepIdx = 0

            while (pos < realStream.size) {
                val requested = if (stepIdx < pattern.size) pattern[stepIdx++] else 2048
                val chunkLen = minOf(requested, realStream.size - pos)
                when (val res = sniffer.push(realStream, pos, chunkLen)) {
                    is ScrcpyHeaderSniffer.PushResult.NeedMore -> {
                        assertTrue(pos + chunkLen < ScreenFraming.STREAM_HEADER_BYTES)
                    }
                    is ScrcpyHeaderSniffer.PushResult.HeaderCompleted -> {
                        assertNull("HeaderCompleted must fire exactly once", parsedHeader)
                        parsedHeader = res.header
                        val frames = ScreenFraming.splitAndWrapVideoFrames(res.intactStreamPrefix)
                        for (frame in frames) {
                            assertEquals(ScreenFraming.TAG_VIDEO, frame[0])
                            assertTrue(frame.size in 2..(1 + ScreenFraming.MAX_VIDEO_CHUNK_BYTES))
                            emittedWsPayloads.write(frame, 1, frame.size - 1)
                        }
                    }
                    is ScrcpyHeaderSniffer.PushResult.PassThrough -> {
                        val frames = ScreenFraming.splitAndWrapVideoFrames(realStream, pos + res.offset - pos, res.length)
                        for (frame in frames) {
                            assertEquals(ScreenFraming.TAG_VIDEO, frame[0])
                            assertTrue(frame.size in 2..(1 + ScreenFraming.MAX_VIDEO_CHUNK_BYTES))
                            emittedWsPayloads.write(frame, 1, frame.size - 1)
                        }
                    }
                }
                pos += chunkLen
            }

            assertNotNull(parsedHeader)
            assertEquals("23129RN51X", parsedHeader!!.deviceName)
            assertEquals("h264", parsedHeader.codec)
            assertEquals(312, parsedHeader.width)
            assertEquals(720, parsedHeader.height)
            assertArrayEquals(realStream, emittedWsPayloads.toByteArray())
        }

        // Also verify H.265 header parsing and invalid codec/dimension rejection.
        val h265Header = ScrcpyHeaderSniffer.parseHeader(
            buildScrcpyHeader("Pixel 8 Pro", ScreenFraming.CODEC_ID_H265, 1080, 2400),
        )
        assertEquals("Pixel 8 Pro", h265Header.deviceName)
        assertEquals("h265", h265Header.codec)
        assertEquals(1080, h265Header.width)
        assertEquals(2400, h265Header.height)

        for (badHeader in listOf(
            buildScrcpyHeader("Dev", 0, 720, 1280),
            buildScrcpyHeader("Dev", 1, 720, 1280),
            buildScrcpyHeader("Dev", 0x00617631, 720, 1280),
            buildScrcpyHeader("Dev", ScreenFraming.CODEC_ID_H264, 0, 1280),
            buildScrcpyHeader("Dev", ScreenFraming.CODEC_ID_H264, 720, 8193),
        )) {
            try {
                ScrcpyHeaderSniffer.parseHeader(badHeader)
                fail("Expected IllegalStateException for invalid scrcpy header")
            } catch (_: IllegalStateException) {
            }
        }
    }

    @Test
    fun framingEnforcesTagDirectionSizeLimitsAnd64KiBChunkSplitting() {
        // 150 KiB video payload splits into 64 KiB + 64 KiB + 22 KiB frames prefixed with 0x01.
        val largeVideo = ByteArray(150_000) { idx -> (idx and 0xff).toByte() }
        val frames = ScreenFraming.splitAndWrapVideoFrames(largeVideo)
        assertEquals(3, frames.size)
        assertEquals(1 + 65_536, frames[0].size)
        assertEquals(1 + 65_536, frames[1].size)
        assertEquals(1 + (150_000 - 131_072), frames[2].size)

        val reassembled = ByteArrayOutputStream()
        for (f in frames) {
            assertEquals(0x01.toByte(), f[0])
            reassembled.write(f, 1, f.size - 1)
        }
        assertArrayEquals(largeVideo, reassembled.toByteArray())

        // Inbound framing classification.
        assertTrue(
            ScreenFraming.classifyInboundBinaryFrame(ByteArray(0), true) is
                ScreenFraming.InboundFrameResult.ProtocolViolation,
        )
        assertTrue(
            ScreenFraming.classifyInboundBinaryFrame(byteArrayOf(0x02), true) is
                ScreenFraming.InboundFrameResult.ProtocolViolation,
        )
        val tooBig = ScreenFraming.classifyInboundBinaryFrame(
            ByteArray(ScreenFraming.MAX_WS_FRAME_BYTES + 1).also { it[0] = 0x02 },
            true,
        ) as ScreenFraming.InboundFrameResult.ProtocolViolation
        assertEquals(1009, tooBig.closeCode)

        val wrongDir = ScreenFraming.classifyInboundBinaryFrame(
            byteArrayOf(0x01, 0x10),
            true,
        ) as ScreenFraming.InboundFrameResult.ProtocolViolation
        assertEquals(1008, wrongDir.closeCode)

        val unknownTag = ScreenFraming.classifyInboundBinaryFrame(
            byteArrayOf(0x03, 0x10),
            true,
        ) as ScreenFraming.InboundFrameResult.ProtocolViolation
        assertEquals(1008, unknownTag.closeCode)

        assertEquals(
            ScreenFraming.InboundFrameResult.IgnoredControlWhenDisabled,
            ScreenFraming.classifyInboundBinaryFrame(byteArrayOf(0x02, 0x0b), controlEnabled = false),
        )

        val ctrlOk = ScreenFraming.classifyInboundBinaryFrame(
            byteArrayOf(0x02, 0x0b, 0x7f),
            controlEnabled = true,
        ) as ScreenFraming.InboundFrameResult.ControlPayload
        assertArrayEquals(byteArrayOf(0x0b, 0x7f), ctrlOk.payload)
    }

    private class FakeScreenStorage(initial: Boolean = false) : ScreenStorage {
        @Volatile
        private var enabled = initial
        override fun isEnabled(): Boolean = enabled
        override fun setEnabled(value: Boolean) {
            enabled = value
        }
    }

    private class FakeProcess(val params: ScreenStartParams) : ScrcpyProcessHandle {
        val videoPipeOut = PipedOutputStream()
        private val rawVideoIn = PipedInputStream(videoPipeOut, 131_072)
        val videoBytesConsumed = AtomicLong(0L)
        override val videoInput: InputStream = object : InputStream() {
            override fun read(): Int {
                val b = rawVideoIn.read()
                if (b >= 0) videoBytesConsumed.incrementAndGet()
                return b
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                val n = rawVideoIn.read(b, off, len)
                if (n > 0) videoBytesConsumed.addAndGet(n.toLong())
                return n
            }

            override fun close() = rawVideoIn.close()
        }

        val receivedControl = ByteArrayOutputStream()
        private val controlWriteLatchList = CopyOnWriteArrayList<() -> Unit>()
        override val controlOutput: OutputStream? = if (params.control) {
            object : OutputStream() {
                override fun write(b: Int) {
                    synchronized(receivedControl) { receivedControl.write(b) }
                    controlWriteLatchList.forEach { it() }
                }

                override fun write(b: ByteArray, off: Int, len: Int) {
                    synchronized(receivedControl) { receivedControl.write(b, off, len) }
                    controlWriteLatchList.forEach { it() }
                }
            }
        } else {
            null
        }

        val deviceMsgPipeOut: PipedOutputStream? = if (params.control) PipedOutputStream() else null
        override val controlInput: InputStream? = deviceMsgPipeOut?.let { PipedInputStream(it, 32_768) }

        val stopped = AtomicBoolean(false)

        @Volatile
        var stopThreadName: String? = null

        @Volatile
        var diag: String? = null

        fun onControlBytes(listener: () -> Unit) {
            controlWriteLatchList.add(listener)
        }

        fun controlBytesSnapshot(): ByteArray = synchronized(receivedControl) {
            receivedControl.toByteArray()
        }

        override fun isAlive(): Boolean = !stopped.get()

        override fun diagnosticOutput(): String? = diag

        override fun stop() {
            if (!stopped.compareAndSet(false, true)) return
            stopThreadName = Thread.currentThread().name
            try {
                videoPipeOut.close()
            } catch (_: Throwable) {
            }
            try {
                videoInput.close()
            } catch (_: Throwable) {
            }
            try {
                deviceMsgPipeOut?.close()
            } catch (_: Throwable) {
            }
            try {
                controlInput?.close()
            } catch (_: Throwable) {
            }
        }
    }

    private class FakeWebSocket(
        val sessionId: String,
        val listener: ScreenWebSocketListener,
    ) : ScreenWebSocket {
        val sentFrames = CopyOnWriteArrayList<ByteArray>()
        val simulatedQueueBytes = AtomicLong(0L)
        var accumulateQueueOnSend = false
        val closed = AtomicBoolean(false)
        val canceled = AtomicBoolean(false)

        @Volatile
        var closeCode: Int? = null

        @Volatile
        var closeReason: String? = null

        private val frameWaiters = CopyOnWriteArrayList<() -> Unit>()
        @Volatile
        var onQueueSizeRead: ((Long) -> Unit)? = null

        fun onFrameSent(cb: () -> Unit) {
            frameWaiters.add(cb)
        }

        override fun queueSize(): Long {
            val current = simulatedQueueBytes.get()
            onQueueSizeRead?.invoke(current)
            return simulatedQueueBytes.get()
        }

        override fun sendBinary(bytes: ByteArray, offset: Int, length: Int): Boolean {
            if (closed.get() || canceled.get()) return false
            if (accumulateQueueOnSend) {
                simulatedQueueBytes.addAndGet(length.toLong())
            }
            sentFrames.add(bytes.copyOfRange(offset, offset + length))
            frameWaiters.forEach { it() }
            return true
        }

        override fun close(code: Int, reason: String): Boolean {
            if (closed.compareAndSet(false, true)) {
                closeCode = code
                closeReason = reason
            }
            return true
        }

        override fun cancel() {
            canceled.set(true)
        }
    }

    private class EngineHarness(
        initialEnabled: Boolean = true,
        initialPrivilegedReady: Boolean = true,
        startupTimeoutMs: Long = 3_000L,
        wsStallTimeoutMs: Long = 3_000L,
    ) {
        val storage = FakeScreenStorage(initialEnabled)

        @Volatile
        var privilegedReady = initialPrivilegedReady

        @Volatile
        var ensureBrokerCalls = 0

        @Volatile
        var lastAlertShown: Boolean? = null

        val processes = Collections.synchronizedMap(LinkedHashMap<String, FakeProcess>())
        val sockets = Collections.synchronizedMap(LinkedHashMap<String, FakeWebSocket>())
        val events = CopyOnWriteArrayList<Pair<String, JsonObject>>()
        var autoOpenWebSocket = true

        val backend = object : ScrcpyBackend {
            override fun isPrivilegedReady(): Boolean = privilegedReady

            override fun ensureBrokerStarted() {
                ensureBrokerCalls++
            }

            override fun launch(params: ScreenStartParams): ScrcpyProcessHandle {
                val proc = FakeProcess(params)
                processes[params.sessionId] = proc
                return proc
            }
        }

        val engine = ScreenEngine(
            storage = storage,
            backend = backend,
            alertSink = { show -> lastAlertShown = show },
            apiLevelProvider = { 34 },
            startupTimeoutMs = startupTimeoutMs,
            wsStallTimeoutMs = wsStallTimeoutMs,
            wsFactoryOverride = ScreenWebSocketFactory { sessionId, listener ->
                val ws = FakeWebSocket(sessionId, listener)
                sockets[sessionId] = ws
                if (autoOpenWebSocket) {
                    listener.onOpen(ws)
                }
                ws
            },
            eventSinkOverride = { type, data ->
                events.add(type to data)
            },
        )
    }

    private fun awaitCondition(timeoutMs: Long = 2_500L, predicate: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (System.nanoTime() < deadline) {
            if (predicate()) return
            Thread.sleep(10L)
        }
        assertTrue("Condition did not settle within ${timeoutMs}ms", predicate())
    }

    @Test
    fun failsClosedUnlessStartedGrantedLocallyEnabledAndPrivilegedReadyAndDrivesSetupAlerts() {
        val h = EngineHarness(initialEnabled = false, initialPrivilegedReady = false)

        // 1. Not started yet -> fails closed.
        try {
            h.engine.execute("screen.start", json("""{"sessionId":"sess_gate_01"}"""))
            fail("Expected failure when not started")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("not started"))
        }

        h.engine.onStarted()
        assertEquals(false, h.lastAlertShown)
        assertEquals("disabled", h.engine.health().get("status").asString)

        // 2. Started, but no server grant -> fails closed.
        try {
            h.engine.execute("screen.start", json("""{"sessionId":"sess_gate_01"}"""))
            fail("Expected failure without server screen grant")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("grant"))
        }

        // 3. Server granted, but local consent switch still OFF -> fails closed, no alert while disabled locally.
        h.engine.grants(true)
        assertEquals(false, h.lastAlertShown)
        try {
            h.engine.execute("screen.start", json("""{"sessionId":"sess_gate_01"}"""))
            fail("Expected failure when local switch is off")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("disabled locally"))
        }

        // 4. Local switch ON, server granted, but privileged broker NOT ready -> fails closed & shows SetupAlert!
        h.engine.setEnabled(true)
        assertEquals(true, h.lastAlertShown)
        assertEquals("privilege_unavailable", h.engine.health().get("status").asString)
        try {
            h.engine.execute("screen.start", json("""{"sessionId":"sess_gate_01"}"""))
            fail("Expected failure when privileged broker is disconnected")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("Privileged broker"))
        }
        assertTrue(h.processes.isEmpty())

        // 5. Privileged broker becomes ready -> clears SetupAlert & transitions health to "ready".
        h.privilegedReady = true
        h.engine.onPrivilegedRuntimeChanged()
        assertEquals(false, h.lastAlertShown)
        assertEquals("ready", h.engine.health().get("status").asString)
    }

    @Test
    fun streamsFragmentedHeaderVideoAndBidirectionalControlAndHandlesEncoderEarlyFailure() {
        val h = EngineHarness()
        h.engine.onStarted()
        h.engine.grants(true)

        // Case A: Early encoder failure (writes 64-byte device name, fails before 12-byte video header).
        val failCbLatch = CountDownLatch(1)
        var failError: String? = null
        h.engine.executeAsync(
            "screen.start",
            json("""{"sessionId":"sess_hevc_fail","codec":"h265"}"""),
            object : CapabilityProvider.ResultCallback {
                override fun succeeded(result: JsonObject) {
                    failCbLatch.countDown()
                }

                override fun failed(error: String) {
                    failError = error
                    failCbLatch.countDown()
                }
            },
        )
        awaitCondition { h.processes.containsKey("sess_hevc_fail") && h.sockets.containsKey("sess_hevc_fail") }
        val failProc = h.processes["sess_hevc_fail"]!!
        failProc.diag = "Could not create default video encoder for h265"
        // Write only 64 bytes (device name) and close video stream.
        failProc.videoPipeOut.write(ByteArray(64))
        failProc.videoPipeOut.close()

        assertTrue(failCbLatch.await(2, TimeUnit.SECONDS))
        assertEquals("Could not create default video encoder for h265", failError)
        assertTrue(failProc.stopped.get())
        // Zero partial 0x01 frames sent to consumer when encoder failed before byte 76.
        assertTrue(h.sockets["sess_hevc_fail"]!!.sentFrames.isEmpty())
        assertEquals(1, h.events.size)
        assertEquals("failed", h.events[0].second.get("state").asString)
        assertEquals(
            "Could not create default video encoder for h265",
            h.events[0].second.get("reason").asString,
        )
        h.events.clear()

        // Case B: Full streaming session with fragmented 76-byte header + Annex-B packet + bidirectional 0x02 control.
        val startDone = CountDownLatch(1)
        var startResult: JsonObject? = null
        h.engine.executeAsync(
            "screen.start",
            json("""{"sessionId":"sess_live_01","codec":"h264","maxSize":720,"maxFps":30,"control":true}"""),
            object : CapabilityProvider.ResultCallback {
                override fun succeeded(result: JsonObject) {
                    startResult = result
                    startDone.countDown()
                }

                override fun failed(error: String) {
                    fail("Unexpected screen.start failure: $error")
                }
            },
        )
        awaitCondition { h.processes.containsKey("sess_live_01") && h.sockets.containsKey("sess_live_01") }
        val proc = h.processes["sess_live_01"]!!
        val ws = h.sockets["sess_live_01"]!!

        val fullHeader = buildScrcpyHeader("Xiaomi 14", ScreenFraming.CODEC_ID_H264, 312, 720)
        val packetPayload = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x67, 0x42, 0x00, 0x1f)

        // Feed first 30 bytes -> screen.start MUST NOT complete yet!
        proc.videoPipeOut.write(fullHeader, 0, 30)
        proc.videoPipeOut.flush()
        awaitCondition { proc.videoBytesConsumed.get() == 30L }
        assertEquals(1L, startDone.count)
        assertTrue(h.events.isEmpty())

        // Feed remaining 46 header bytes + 8 Annex-B bytes together.
        val restAndPacket = ByteArray(46 + packetPayload.size)
        System.arraycopy(fullHeader, 30, restAndPacket, 0, 46)
        System.arraycopy(packetPayload, 0, restAndPacket, 46, packetPayload.size)
        proc.videoPipeOut.write(restAndPacket)
        proc.videoPipeOut.flush()

        assertTrue(startDone.await(2, TimeUnit.SECONDS))
        assertNotNull(startResult)
        assertEquals("sess_live_01", startResult!!.get("sessionId").asString)
        assertEquals("h264", startResult!!.get("codec").asString)
        assertEquals(312, startResult!!.get("width").asInt)
        assertEquals(720, startResult!!.get("height").asInt)
        assertTrue(startResult!!.get("control").asBoolean)

        val health = h.engine.health()
        assertEquals("streaming", health.get("status").asString)
        assertTrue(health.get("streaming").asBoolean)
        assertEquals("sess_live_01", health.get("activeSessionId").asString)
        assertEquals(1, health.get("activeSessions").asInt)

        awaitCondition { h.events.size == 1 && ws.sentFrames.isNotEmpty() }
        val activeEvt = h.events[0].second
        assertEquals("active", activeEvt.get("state").asString)
        assertEquals(312, activeEvt.get("width").asInt)
        assertEquals(720, activeEvt.get("height").asInt)

        // Verify zero byte loss across the 0x01 WS video stream.
        val videoOut = ByteArrayOutputStream()
        for (f in ws.sentFrames) {
            if (f[0] == ScreenFraming.TAG_VIDEO) {
                videoOut.write(f, 1, f.size - 1)
            }
        }
        assertArrayEquals(fullHeader + packetPayload, videoOut.toByteArray())

        // Consumer -> Device 0x02 touch injection reaches controlOutput stripped of 0x02 tag.
        val touchBytes = byteArrayOf(0x02, 0x00, 0x01, 0x02, 0x03, 0x04)
        ws.listener.onBinaryMessage(ws, ScreenFraming.wrapTaggedFrame(ScreenFraming.TAG_CONTROL, touchBytes))
        awaitCondition { proc.controlBytesSnapshot().size == touchBytes.size }
        assertArrayEquals(touchBytes, proc.controlBytesSnapshot())

        // Device -> Consumer 0x02 clipboard ack from controlInput reaches WS prefixed with 0x02 tag.
        val deviceClipAck = byteArrayOf(0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x2a)
        proc.deviceMsgPipeOut!!.write(deviceClipAck)
        proc.deviceMsgPipeOut.flush()
        awaitCondition { ws.sentFrames.any { it[0] == ScreenFraming.TAG_CONTROL } }
        val sentCtrl = ws.sentFrames.first { it[0] == ScreenFraming.TAG_CONTROL }
        assertArrayEquals(byteArrayOf(0x02) + deviceClipAck, sentCtrl)

        // Clean screen.stop stops process, closes WS with 1000, emits state="ended", and is idempotent on repeat.
        val stopRes1 = h.engine.execute("screen.stop", json("""{"sessionId":"sess_live_01"}"""))
        assertTrue(stopRes1.get("stopped").asBoolean)
        assertTrue(proc.stopped.get())
        assertEquals(1000, ws.closeCode)
        awaitCondition { h.events.any { it.second.get("state").asString == "ended" } }
        assertEquals("ready", h.engine.health().get("status").asString)

        val stopRes2 = h.engine.execute("screen.stop", json("""{"sessionId":"sess_live_01"}"""))
        assertFalse(stopRes2.get("stopped").asBoolean)
    }

    @Test
    fun enforcesMaxTwoConcurrentSessionsRejectsDuplicateSessionIdAndTearsDownOnRevokeDisableOrWsDrop() {
        val h = EngineHarness()
        h.engine.onStarted()
        h.engine.grants(true)

        fun startAndFeedHeader(id: String, control: Boolean = true) {
            val latch = CountDownLatch(1)
            var err: String? = null
            h.engine.executeAsync(
                "screen.start",
                json("""{"sessionId":"$id","control":$control}"""),
                object : CapabilityProvider.ResultCallback {
                    override fun succeeded(result: JsonObject) {
                        latch.countDown()
                    }

                    override fun failed(error: String) {
                        err = error
                        latch.countDown()
                    }
                },
            )
            awaitCondition { h.processes.containsKey(id) && h.sockets.containsKey(id) }
            h.processes[id]!!.videoPipeOut.write(buildScrcpyHeader("Phone", width = 360, height = 800))
            h.processes[id]!!.videoPipeOut.flush()
            assertTrue(latch.await(2, TimeUnit.SECONDS))
            assertNull(err)
        }

        startAndFeedHeader("sess_conc_01", control = false)
        startAndFeedHeader("sess_conc_02", control = true)
        assertEquals(2, h.engine.health().get("activeSessions").asInt)

        // View-only session (control=false) ignores inbound 0x02 frames without failing.
        val ws1 = h.sockets["sess_conc_01"]!!
        ws1.listener.onBinaryMessage(ws1, byteArrayOf(0x02, 0x0b))
        assertFalse(h.processes["sess_conc_01"]!!.stopped.get())

        // Duplicate sessionId rejected without disturbing running session.
        try {
            h.engine.execute("screen.start", json("""{"sessionId":"sess_conc_01"}"""))
            fail("Expected duplicate sessionId rejection")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("already active"))
        }
        assertFalse(h.processes["sess_conc_01"]!!.stopped.get())

        // 3rd concurrent session rejected without disturbing the 2 active sessions.
        try {
            h.engine.execute("screen.start", json("""{"sessionId":"sess_conc_03"}"""))
            fail("Expected max 2 concurrent sessions rejection")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("Maximum concurrent screen sessions"))
        }
        assertEquals(2, h.engine.activeSessionIds().size)

        // WebSocket drop on sess_conc_01 tears down only sess_conc_01 and frees a slot for sess_conc_03.
        ws1.listener.onFailure(ws1, "Connection reset by peer")
        awaitCondition { h.processes["sess_conc_01"]!!.stopped.get() }
        assertFalse(h.processes["sess_conc_02"]!!.stopped.get())
        assertEquals(listOf("sess_conc_02"), h.engine.activeSessionIds())

        // Freed slot accepts sess_conc_03.
        startAndFeedHeader("sess_conc_03", control = true)
        assertEquals(2, h.engine.activeSessionIds().size)

        // Local disable tears down all active sessions and emits "ended" events.
        h.events.clear()
        h.engine.setEnabled(false)
        awaitCondition {
            h.processes["sess_conc_02"]!!.stopped.get() &&
                h.processes["sess_conc_03"]!!.stopped.get()
        }
        assertTrue(h.engine.activeSessionIds().isEmpty())
        assertEquals("disabled", h.engine.health().get("status").asString)
        assertEquals(2, h.events.count { it.second.get("state").asString == "ended" })

        // Re-enable, start a session, then revoke server "screen" grant -> immediate deterministic teardown.
        h.engine.setEnabled(true)
        startAndFeedHeader("sess_revoke_04")
        assertFalse(h.processes["sess_revoke_04"]!!.stopped.get())
        h.engine.grants(false)
        awaitCondition { h.processes["sess_revoke_04"]!!.stopped.get() }
        assertTrue(h.engine.activeSessionIds().isEmpty())
    }

    @Test
    fun concurrentStopAndWebSocketFailureAtHeaderCompletionNeverInvertEventOrderOrCallbackState() {
        val h = EngineHarness()
        h.engine.onStarted()
        h.engine.grants(true)

        val headerBytes = buildScrcpyHeader("RacePhone", ScreenFraming.CODEC_ID_H264, 576, 1280)
        var sawPostActivationTeardown = 0
        var sawPreActivationAbort = 0

        // Exercise 40 races across screen.stop, WebSocket failure, 1000 close, and dual stop+failure right at byte 76.
        repeat(40) { iter ->
            val sessionId = String.format("sess_race_%03d", iter)
            // 0 = screen.stop, 1 = ws.onFailure, 2 = both screen.stop + ws.onFailure, 3 = ws.onClosed(1000)
            val mode = iter % 4
            // Vary timing bias: 0 = unpaused tight race, 1 = teardown biased before activation, 2 = activation biased first
            val timingBias = (iter / 4) % 3
            val cbLatch = CountDownLatch(1)
            val succeededCalls = CopyOnWriteArrayList<JsonObject>()
            val failedCalls = CopyOnWriteArrayList<String>()

            h.engine.executeAsync(
                "screen.start",
                json("""{"sessionId":"$sessionId","control":true}"""),
                object : CapabilityProvider.ResultCallback {
                    override fun succeeded(result: JsonObject) {
                        succeededCalls.add(result)
                        cbLatch.countDown()
                    }

                    override fun failed(error: String) {
                        failedCalls.add(error)
                        cbLatch.countDown()
                    }
                },
            )

            awaitCondition { h.processes.containsKey(sessionId) && h.sockets.containsKey(sessionId) }
            val proc = h.processes[sessionId]!!
            val ws = h.sockets[sessionId]!!

            val headerFrameSent = CountDownLatch(1)
            val allowPumpToActivate = CountDownLatch(1)
            ws.onFrameSent {
                headerFrameSent.countDown()
                if (timingBias == 1) {
                    // Hold pumpVideo right after sending header frame so teardown races into runnerLock first.
                    allowPumpToActivate.await(50, TimeUnit.MILLISECONDS)
                }
            }

            val racerDone = CountDownLatch(if (mode == 2) 2 else 1)
            if (mode == 0 || mode == 2) {
                Thread({
                    try {
                        headerFrameSent.await(2, TimeUnit.SECONDS)
                        if (timingBias == 2) Thread.sleep(2L)
                        else if (iter % 2 == 1) Thread.yield()
                        h.engine.execute("screen.stop", json("""{"sessionId":"$sessionId"}"""))
                    } finally {
                        allowPumpToActivate.countDown()
                        racerDone.countDown()
                    }
                }, "test-stop-racer-$iter").start()
            }
            if (mode == 1 || mode == 2) {
                Thread({
                    try {
                        headerFrameSent.await(2, TimeUnit.SECONDS)
                        if (timingBias == 2) Thread.sleep(2L)
                        else if (iter % 2 == 0) Thread.yield()
                        ws.listener.onFailure(ws, "Reset right at header boundary")
                    } finally {
                        allowPumpToActivate.countDown()
                        racerDone.countDown()
                    }
                }, "test-wsfail-racer-$iter").start()
            }
            if (mode == 3) {
                Thread({
                    try {
                        headerFrameSent.await(2, TimeUnit.SECONDS)
                        if (timingBias == 2) Thread.sleep(2L)
                        ws.listener.onClosed(ws, 1000, "Normal close at header boundary")
                    } finally {
                        allowPumpToActivate.countDown()
                        racerDone.countDown()
                    }
                }, "test-wsclose-racer-$iter").start()
            }

            // Write the 76-byte header to trigger HeaderCompleted -> ws.sendBinary -> activation vs teardown race.
            proc.videoPipeOut.write(headerBytes)
            proc.videoPipeOut.flush()

            assertTrue("startCallback must complete in iter $iter", cbLatch.await(3, TimeUnit.SECONDS))
            assertTrue("racer threads must finish in iter $iter", racerDone.await(3, TimeUnit.SECONDS))
            awaitCondition { proc.stopped.get() && !h.engine.activeSessionIds().contains(sessionId) }

            // startCallback MUST fire exactly once.
            assertEquals(
                "startCallback must complete exactly once (iter=$iter)",
                1,
                succeededCalls.size + failedCalls.size,
            )

            val sessionStates = h.events
                .filter { it.first == "screen.session" && it.second.get("sessionId").asString == sessionId }
                .map { it.second.get("state").asString }

            // "ended" / "failed" MUST NEVER precede "active", and at most one "active" and one terminal state may exist.
            val activeIdx = sessionStates.indexOf("active")
            val terminalIndices = sessionStates.mapIndexedNotNull { idx, st ->
                if (st == "ended" || st == "failed") idx else null
            }
            assertTrue("At most one terminal event allowed, got $sessionStates", terminalIndices.size <= 1)
            if (activeIdx >= 0 && terminalIndices.isNotEmpty()) {
                assertTrue(
                    "Terminal event must NEVER precede active, got $sessionStates",
                    activeIdx < terminalIndices.first(),
                )
            }

            if (succeededCalls.size == 1) {
                sawPostActivationTeardown++
                // Activation won FIRST -> "active" MUST be first, followed by "ended" or "failed".
                assertEquals(
                    "Activated session must emit [active, ended|failed], got $sessionStates (iter=$iter)",
                    2,
                    sessionStates.size,
                )
                assertEquals("active", sessionStates[0])
                if (mode == 1) {
                    assertEquals("failed", sessionStates[1])
                } else if (mode == 0 || mode == 3) {
                    assertEquals("ended", sessionStates[1])
                } else {
                    assertTrue(sessionStates[1] == "ended" || sessionStates[1] == "failed")
                }
            } else {
                sawPreActivationAbort++
                // Teardown won BEFORE activation -> "active" MUST NEVER appear!
                assertFalse("Aborted startup must NEVER emit active, got $sessionStates", sessionStates.contains("active"))
                when (mode) {
                    0 -> assertEquals(emptyList<String>(), sessionStates)
                    1, 3 -> assertEquals(listOf("failed"), sessionStates)
                    else -> assertTrue(
                        "Expected [] or [failed] when aborted before activation, got $sessionStates",
                        sessionStates.isEmpty() || sessionStates == listOf("failed"),
                    )
                }
            }
        }

        assertTrue("Both pre-activation aborts and post-activation teardowns must be exercised", sawPreActivationAbort > 0)
        assertTrue("Both pre-activation aborts and post-activation teardowns must be exercised", sawPostActivationTeardown > 0)
    }

    @Test
    fun totalZeroKbpsWebSocketStallTearsDownPromptlyAtStallTimeoutWithoutSendingExtraFrames() {
        val stallTimeoutMs = 120L
        val h = EngineHarness(wsStallTimeoutMs = stallTimeoutMs)
        h.engine.onStarted()
        h.engine.grants(true)

        // 1. Start session and verify transient backpressure recovery (< stallTimeoutMs) still delivers frames.
        val startLatch1 = CountDownLatch(1)
        h.engine.executeAsync(
            "screen.start",
            json("""{"sessionId":"sess_stall_01","control":true}"""),
            object : CapabilityProvider.ResultCallback {
                override fun succeeded(result: JsonObject) = startLatch1.countDown()
                override fun failed(error: String) = fail("Unexpected start failure: $error")
            },
        )
        awaitCondition { h.processes.containsKey("sess_stall_01") && h.sockets.containsKey("sess_stall_01") }
        val proc = h.processes["sess_stall_01"]!!
        val ws = h.sockets["sess_stall_01"]!!

        proc.videoPipeOut.write(buildScrcpyHeader("StallPhone", width = 360, height = 800))
        proc.videoPipeOut.flush()
        assertTrue(startLatch1.await(2, TimeUnit.SECONDS))
        awaitCondition { ws.sentFrames.size == 1 }

        // Transient spike above 1 MiB that drains during the first wait cycle (< 120 ms stallTimeoutMs) recovers cleanly.
        val queueReadsDuringSpike = java.util.concurrent.atomic.AtomicInteger(0)
        ws.simulatedQueueBytes.set(ScreenFraming.SOFT_WS_BACKPRESSURE_BYTES + 262_144L)
        ws.onQueueSizeRead = { observed ->
            if (observed >= ScreenFraming.SOFT_WS_BACKPRESSURE_BYTES && queueReadsDuringSpike.incrementAndGet() >= 2) {
                ws.simulatedQueueBytes.set(128_000L)
                ws.onQueueSizeRead = null
            }
        }

        proc.videoPipeOut.write(ByteArray(4_096) { 0x5a })
        proc.videoPipeOut.flush()
        awaitCondition { ws.sentFrames.size == 2 }
        ws.onQueueSizeRead = null
        assertFalse(proc.stopped.get())

        // 2. Permanent 0 kbps WebSocket stall (queueSize stuck at 1 MiB permanently) with concurrent video + device msg:
        //    session MUST fail & tear down promptly right after stallTimeoutMs WITHOUT sending any extra frames!
        val framesBeforeStall = ws.sentFrames.size
        ws.simulatedQueueBytes.set(ScreenFraming.SOFT_WS_BACKPRESSURE_BYTES)

        val stallStartedNs = System.nanoTime()
        proc.videoPipeOut.write(ByteArray(32_768) { 0x33 })
        proc.videoPipeOut.flush()
        proc.deviceMsgPipeOut!!.write(byteArrayOf(0x01, 0x02, 0x03, 0x04))
        proc.deviceMsgPipeOut.flush()

        awaitCondition(timeoutMs = 3_000L) {
            proc.stopped.get() && h.engine.activeSessionIds().isEmpty()
        }
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - stallStartedNs)

        assertTrue(
            "Expected teardown near ${stallTimeoutMs}ms stall timeout, took ${elapsedMs}ms",
            elapsedMs in (stallTimeoutMs - 25L)..2_500L,
        )
        assertEquals(
            "Zero extra WebSocket frames may be sent while queueSize >= 1 MiB permanently",
            framesBeforeStall,
            ws.sentFrames.size,
        )
        assertEquals(1008, ws.closeCode)

        val sessionEvents = h.events
            .filter { it.second.get("sessionId").asString == "sess_stall_01" }
            .map { it.second }
        assertEquals(listOf("active", "failed"), sessionEvents.map { it.get("state").asString })
        assertTrue(sessionEvents.last().get("reason").asString.contains("stalled above 1 MiB"))

        // 3. Per-session wsSendLock serialization + immediate 4 MiB HARD_WS_BACKPRESSURE_BYTES teardown:
        //    First place queue 35 KiB below 1 MiB with accumulateQueueOnSend = true and fire 40 KiB video + 40 KiB
        //    device message concurrently: wsSendLock ensures ONLY the first frame sends (pushing queue >= 1 MiB),
        //    and the second thread sees the updated queue >= 1 MiB and stalls/tears down instead of both sending!
        val startLatch2 = CountDownLatch(1)
        h.engine.executeAsync(
            "screen.start",
            json("""{"sessionId":"sess_lock_02","control":true}"""),
            object : CapabilityProvider.ResultCallback {
                override fun succeeded(result: JsonObject) = startLatch2.countDown()
                override fun failed(error: String) = fail("Unexpected start failure: $error")
            },
        )
        awaitCondition { h.processes.containsKey("sess_lock_02") && h.sockets.containsKey("sess_lock_02") }
        val proc2 = h.processes["sess_lock_02"]!!
        val ws2 = h.sockets["sess_lock_02"]!!
        proc2.videoPipeOut.write(buildScrcpyHeader("LockPhone", width = 360, height = 800))
        proc2.videoPipeOut.flush()
        assertTrue(startLatch2.await(2, TimeUnit.SECONDS))
        awaitCondition { ws2.sentFrames.size == 1 }

        ws2.accumulateQueueOnSend = true
        ws2.simulatedQueueBytes.set(ScreenFraming.SOFT_WS_BACKPRESSURE_BYTES - 35_000L)
        proc2.videoPipeOut.write(ByteArray(40_000) { 0x11 })
        proc2.videoPipeOut.flush()
        proc2.deviceMsgPipeOut!!.write(ByteArray(30_000) { 0x22 })
        proc2.deviceMsgPipeOut.flush()

        awaitCondition(timeoutMs = 1_500L) {
            proc2.stopped.get() && h.engine.activeSessionIds().isEmpty()
        }
        // Header frame (1) + strictly ONE of the two racing frames (2 total); second thread saw queue >= 1 MiB under wsSendLock.
        assertEquals(2, ws2.sentFrames.size)
        assertEquals(1008, ws2.closeCode)

        // 4. Hard 4 MiB backpressure limit tears down immediately without waiting for the stall timeout.
        val hLongStall = EngineHarness(wsStallTimeoutMs = 5_000L)
        hLongStall.engine.onStarted()
        hLongStall.engine.grants(true)
        val startLatch3 = CountDownLatch(1)
        hLongStall.engine.executeAsync(
            "screen.start",
            json("""{"sessionId":"sess_hard_03","control":false}"""),
            object : CapabilityProvider.ResultCallback {
                override fun succeeded(result: JsonObject) = startLatch3.countDown()
                override fun failed(error: String) = fail("Unexpected start failure: $error")
            },
        )
        awaitCondition { hLongStall.processes.containsKey("sess_hard_03") && hLongStall.sockets.containsKey("sess_hard_03") }
        val proc3 = hLongStall.processes["sess_hard_03"]!!
        val ws3 = hLongStall.sockets["sess_hard_03"]!!
        proc3.videoPipeOut.write(buildScrcpyHeader("HardCapPhone", width = 360, height = 800))
        proc3.videoPipeOut.flush()
        assertTrue(startLatch3.await(2, TimeUnit.SECONDS))
        awaitCondition { ws3.sentFrames.size == 1 }

        ws3.simulatedQueueBytes.set(ScreenFraming.HARD_WS_BACKPRESSURE_BYTES - 10_000L)
        val hardStartNs = System.nanoTime()
        proc3.videoPipeOut.write(ByteArray(40_000) { 0x44 })
        proc3.videoPipeOut.flush()

        awaitCondition(timeoutMs = 2_000L) {
            proc3.stopped.get() && hLongStall.engine.activeSessionIds().isEmpty()
        }
        val hardElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - hardStartNs)
        assertTrue("4 MiB hard cap must tear down immediately (<1500ms), took ${hardElapsedMs}ms", hardElapsedMs < 1_500L)
        assertEquals(1, ws3.sentFrames.size)
        assertEquals(1008, ws3.closeCode)
        val hardEvents = hLongStall.events
            .filter { it.second.get("sessionId").asString == "sess_hard_03" }
            .map { it.second }
        assertEquals(listOf("active", "failed"), hardEvents.map { it.get("state").asString })
        assertTrue(hardEvents.last().get("reason").asString.contains("exceeded 4 MiB"))
    }

    @Test
    fun onPrivilegedRuntimeChangedDispatchesSessionStopOffCallerUiThread() {
        val h = EngineHarness()
        h.engine.onStarted()
        h.engine.grants(true)

        val startLatch = CountDownLatch(1)
        h.engine.executeAsync(
            "screen.start",
            json("""{"sessionId":"sess_priv_drop"}"""),
            object : CapabilityProvider.ResultCallback {
                override fun succeeded(result: JsonObject) = startLatch.countDown()
                override fun failed(error: String) = fail("Unexpected start failure: $error")
            },
        )
        awaitCondition { h.processes.containsKey("sess_priv_drop") && h.sockets.containsKey("sess_priv_drop") }
        val proc = h.processes["sess_priv_drop"]!!
        proc.videoPipeOut.write(buildScrcpyHeader("PrivPhone"))
        proc.videoPipeOut.flush()
        assertTrue(startLatch.await(2, TimeUnit.SECONDS))

        val callerThreadName = Thread.currentThread().name
        h.privilegedReady = false
        h.engine.onPrivilegedRuntimeChanged()

        // Active sessions map and setup alert update immediately, while synchronous AIDL proc.stop() runs off-thread.
        assertEquals(true, h.lastAlertShown)
        assertTrue(h.engine.activeSessionIds().isEmpty())

        awaitCondition { proc.stopped.get() }
        assertEquals("simp-screen-ctrl", proc.stopThreadName)
        assertTrue(proc.stopThreadName != callerThreadName)
        awaitCondition {
            h.events.any {
                it.second.get("sessionId").asString == "sess_priv_drop" &&
                    it.second.get("state").asString == "failed"
            }
        }
    }
}
