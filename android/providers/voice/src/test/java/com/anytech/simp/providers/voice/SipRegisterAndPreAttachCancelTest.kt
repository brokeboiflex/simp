package com.anytech.simp.providers.voice

import com.anytech.simp.providers.voice.vendor.sip.SipClient
import com.anytech.simp.providers.voice.vendor.sip.SipMessage
import com.anytech.simp.providers.voice.vendor.sip.SipTransport
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class SipRegisterAndPreAttachCancelTest {

    @Before
    fun setUp() {
        SipClient.resetBackoff()
    }

    @After
    fun tearDown() {
        SipClient.resetBackoff()
    }

    /** Pure-JDK UDP transport over loopback so JVM tests run real UDP packets without android.system.Os stubs. */
    private class JvmLoopbackUdpTransport(
        private val soTimeoutMs: Int = 250,
    ) : SipTransport {
        private var socket: DatagramSocket? = null
        override val viaTransport: String = "UDP"
        override val localPort: Int get() = socket?.localPort ?: 0
        override val isOpen: Boolean get() = socket?.let { !it.isClosed } == true

        override fun open() {
            close()
            socket = DatagramSocket(0, InetAddress.getByName("127.0.0.1")).apply {
                soTimeout = soTimeoutMs
            }
        }

        override fun send(data: String, host: String, port: Int) {
            val s = socket ?: return
            val bytes = data.toByteArray(Charsets.UTF_8)
            s.send(DatagramPacket(bytes, bytes.size, InetAddress.getByName(host), port))
        }

        override fun receive(): Pair<String, Pair<String, Int>>? {
            val s = socket ?: return null
            val buf = ByteArray(4096)
            val pkt = DatagramPacket(buf, buf.size)
            return try {
                s.receive(pkt)
                val msg = String(pkt.data, pkt.offset, pkt.length, Charsets.UTF_8)
                msg to (pkt.address.hostAddress.orEmpty() to pkt.port)
            } catch (_: SocketTimeoutException) {
                null
            } catch (_: SocketException) {
                null
            }
        }

        override fun close() {
            try {
                socket?.close()
            } catch (_: Exception) {
            }
            socket = null
        }
    }

    private fun build401Reply(req: SipMessage): String = buildString {
        append("SIP/2.0 401 Unauthorized\r\n")
        req.vias.forEach { append("Via: $it\r\n") }
        append("To: ${req.to};tag=srv\r\n")
        append("From: ${req.from}\r\n")
        append("Call-ID: ${req.callId}\r\n")
        append("CSeq: ${req.cseq}\r\n")
        append("WWW-Authenticate: Digest realm=\"pbx.local\", nonce=\"nonce123456\", algorithm=MD5, qop=\"auth\"\r\n")
        append("Content-Length: 0\r\n\r\n")
    }

    private fun build200Reply(req: SipMessage): String = buildString {
        append("SIP/2.0 200 OK\r\n")
        req.vias.forEach { append("Via: $it\r\n") }
        append("To: ${req.to};tag=srv\r\n")
        append("From: ${req.from}\r\n")
        append("Call-ID: ${req.callId}\r\n")
        append("CSeq: ${req.cseq}\r\n")
        append("Expires: 3600\r\n")
        append("Content-Length: 0\r\n\r\n")
    }

    @Test
    fun sipRegisterAnswers401OnceFailsPromptlyOnBadPasswordAndEntersRegisterBackoff() {
        val serverSocket = DatagramSocket(0, InetAddress.getByName("127.0.0.1")).apply {
            soTimeout = 200
        }
        val receivedRegisters = Collections.synchronizedList(ArrayList<SipMessage>())
        val serverRunning = AtomicBoolean(true)
        val serverThread = Thread({
            val buf = ByteArray(4096)
            while (serverRunning.get() && !serverSocket.isClosed) {
                try {
                    val pkt = DatagramPacket(buf, buf.size)
                    serverSocket.receive(pkt)
                    val raw = String(pkt.data, pkt.offset, pkt.length, Charsets.UTF_8)
                    val msg = SipMessage.parse(raw) ?: continue
                    if (msg.isRequest && msg.method == "REGISTER") {
                        receivedRegisters.add(msg)
                        // Reply 401 Unauthorized to EVERY REGISTER (simulating rejected password).
                        val reply = build401Reply(msg).toByteArray(Charsets.UTF_8)
                        serverSocket.send(DatagramPacket(reply, reply.size, pkt.address, pkt.port))
                    }
                } catch (_: SocketTimeoutException) {
                } catch (_: SocketException) {
                    break
                }
            }
        }, "MockSip401Server").apply {
            isDaemon = true
            start()
        }

        val failedLatch = CountDownLatch(1)
        val registeredCount = AtomicInteger(0)
        val failedCount = AtomicInteger(0)
        val client = SipClient(
            username = "1000",
            password = "wrong-password",
            serverDomain = "127.0.0.1",
            serverPort = serverSocket.localPort,
            localIp = "127.0.0.1",
            localPort = 0,
            publicIp = "127.0.0.1",
            useTls = false,
            srtpRequested = false,
            transportFactory = { JvmLoopbackUdpTransport() },
        )
        client.listener = object : SipClient.Listener {
            override fun onRegistered() {
                registeredCount.incrementAndGet()
            }
            override fun onRegistrationFailed() {
                failedCount.incrementAndGet()
                failedLatch.countDown()
            }
            override fun onIncomingCall(call: com.anytech.simp.providers.voice.vendor.sip.SipCall) {}
            override fun onCallTerminated(call: com.anytech.simp.providers.voice.vendor.sip.SipCall) {}
        }

        try {
            val startNs = System.nanoTime()
            client.start()
            assertTrue(
                "register() must fail promptly without waiting 5s+ timeout",
                failedLatch.await(2, TimeUnit.SECONDS),
            )
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs)
            assertTrue("Expected prompt auth rejection (< 2000 ms), took ${elapsedMs} ms", elapsedMs < 2_000L)

            // Wait briefly to confirm zero runaway REGISTER loop packets are emitted afterward.
            Thread.sleep(150L)

            assertFalse(client.registered)
            assertEquals(0, registeredCount.get())
            assertEquals(1, failedCount.get())
            assertEquals(
                "Must send at most 2 REGISTER packets (1 unauthenticated + 1 authenticated)",
                2,
                receivedRegisters.size,
            )
            assertTrue(receivedRegisters[0].header("authorization") == null)
            assertTrue(receivedRegisters[1].header("authorization")?.contains("Digest ") == true)

            // Immediate subsequent register() attempt MUST be held off by RegisterBackoff with zero wire traffic.
            assertFalse(client.registerForTest())
            Thread.sleep(100L)
            assertEquals("RegisterBackoff must suppress immediate subsequent REGISTER attempts", 2, receivedRegisters.size)
        } finally {
            client.stop()
            serverRunning.set(false)
            serverSocket.close()
            serverThread.join(1_000L)
        }
    }

    @Test
    fun sipRegisterIgnoresDuplicateUnauthenticated401RetransmissionAndCompletesOnAuthenticated200() {
        val serverSocket = DatagramSocket(0, InetAddress.getByName("127.0.0.1")).apply {
            soTimeout = 200
        }
        val receivedRegisters = Collections.synchronizedList(ArrayList<SipMessage>())
        val serverRunning = AtomicBoolean(true)
        val serverThread = Thread({
            val buf = ByteArray(4096)
            while (serverRunning.get() && !serverSocket.isClosed) {
                try {
                    val pkt = DatagramPacket(buf, buf.size)
                    serverSocket.receive(pkt)
                    val raw = String(pkt.data, pkt.offset, pkt.length, Charsets.UTF_8)
                    val msg = SipMessage.parse(raw) ?: continue
                    if (msg.isRequest && msg.method == "REGISTER") {
                        receivedRegisters.add(msg)
                        if (msg.header("authorization") == null) {
                            // Send TWO duplicate 401 replies for the unauthenticated CSeq!
                            val reply = build401Reply(msg).toByteArray(Charsets.UTF_8)
                            serverSocket.send(DatagramPacket(reply, reply.size, pkt.address, pkt.port))
                            serverSocket.send(DatagramPacket(reply, reply.size, pkt.address, pkt.port))
                        } else {
                            Thread.sleep(30L)
                            val ok = build200Reply(msg).toByteArray(Charsets.UTF_8)
                            serverSocket.send(DatagramPacket(ok, ok.size, pkt.address, pkt.port))
                        }
                    }
                } catch (_: SocketTimeoutException) {
                } catch (_: SocketException) {
                    break
                }
            }
        }, "MockSip200Server").apply {
            isDaemon = true
            start()
        }

        val registeredLatch = CountDownLatch(1)
        val failedCount = AtomicInteger(0)
        val client = SipClient(
            username = "1000",
            password = "correct-password",
            serverDomain = "127.0.0.1",
            serverPort = serverSocket.localPort,
            localIp = "127.0.0.1",
            localPort = 0,
            publicIp = "127.0.0.1",
            useTls = false,
            srtpRequested = false,
            transportFactory = { JvmLoopbackUdpTransport() },
        )
        client.listener = object : SipClient.Listener {
            override fun onRegistered() {
                registeredLatch.countDown()
            }
            override fun onRegistrationFailed() {
                failedCount.incrementAndGet()
            }
            override fun onIncomingCall(call: com.anytech.simp.providers.voice.vendor.sip.SipCall) {}
            override fun onCallTerminated(call: com.anytech.simp.providers.voice.vendor.sip.SipCall) {}
        }

        try {
            client.start()
            assertTrue(registeredLatch.await(2, TimeUnit.SECONDS))
            assertTrue(client.registered)
            assertEquals(0, failedCount.get())
            assertEquals(2, receivedRegisters.size)
        } finally {
            client.stop()
            serverRunning.set(false)
            serverSocket.close()
            serverThread.join(1_000L)
        }
    }

    @Test
    fun preAttachOutgoingCancelDisconnectsLateAttachingCallWhileLeavingManualAndIncomingCallsUntouched() {
        val nowMs = AtomicLong(1_000L)
        val tracker = PreAttachOutgoingCancelTracker(ttlMs = 15_000L, clockMs = { nowMs.get() })

        // 1. Genuine manual outgoing call placed in phone UI without any canceled gateway dial -> untouched!
        val manualDisconnects = AtomicInteger(0)
        assertFalse(
            tracker.interceptOnAttach(hasActiveSession = false, incoming = false) {
                manualDisconnects.incrementAndGet()
            },
        )
        assertEquals(0, manualDisconnects.get())

        // 2. Gateway outgoing call canceled via end(...) BEFORE GatewayInCallService attaches:
        //    owned=true, direction="outgoing", hasAttachedCall=false -> records pending cancel.
        tracker.recordIfUnattachedOwnedOutgoing(owned = true, direction = "outgoing", hasAttachedCall = false)
        assertEquals(1, tracker.pendingCount())

        // If an incoming call arrives first while outgoing cancel is pending, incoming call is NOT disconnected.
        val incomingDisconnects = AtomicInteger(0)
        assertFalse(
            tracker.interceptOnAttach(hasActiveSession = false, incoming = true) {
                incomingDisconnects.incrementAndGet()
            },
        )
        assertEquals(0, incomingDisconnects.get())
        assertEquals(1, tracker.pendingCount())

        // When the canceled outgoing Telecom Call asynchronously attaches 120 ms later, it immediately disconnects!
        nowMs.addAndGet(120L)
        val canceledOutgoingDisconnects = AtomicInteger(0)
        assertTrue(
            tracker.interceptOnAttach(hasActiveSession = false, incoming = false) {
                canceledOutgoingDisconnects.incrementAndGet()
            },
        )
        assertEquals(1, canceledOutgoingDisconnects.get())
        assertEquals(0, tracker.pendingCount())

        // Subsequent manual outgoing call right afterward is untouched because the pending cancel was consumed.
        assertFalse(
            tracker.interceptOnAttach(hasActiveSession = false, incoming = false) {
                manualDisconnects.incrementAndGet()
            },
        )
        assertEquals(0, manualDisconnects.get())

        // 3. Expiry after 15,000 ms: if Telecom rejected/dropped the call silently without ever attaching,
        //    a manual outgoing call 15s+ later is NOT falsely disconnected.
        tracker.recordIfUnattachedOwnedOutgoing(owned = true, direction = "outgoing", hasAttachedCall = false)
        assertEquals(1, tracker.pendingCount())
        nowMs.addAndGet(15_000L)
        assertFalse(
            tracker.interceptOnAttach(hasActiveSession = false, incoming = false) {
                manualDisconnects.incrementAndGet()
            },
        )
        assertEquals(0, manualDisconnects.get())
        assertEquals(0, tracker.pendingCount())

        // 4. Already-attached outgoing call or unowned call ending does NOT record a pre-attach cancel.
        tracker.recordIfUnattachedOwnedOutgoing(owned = true, direction = "outgoing", hasAttachedCall = true)
        tracker.recordIfUnattachedOwnedOutgoing(owned = false, direction = "outgoing", hasAttachedCall = false)
        tracker.recordIfUnattachedOwnedOutgoing(owned = true, direction = "incoming", hasAttachedCall = false)
        assertEquals(0, tracker.pendingCount())
    }
}
