package com.anytech.simp.privileged.adb

import android.net.nsd.NsdManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.BindException
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class AdbMdnsTest {
    @Test
    fun isPortBoundLocallyDistinguishesEaddrInUseFromUnboundNonLocalAndUnscopedLinkLocalIpv6() {
        val loopback = InetAddress.getByName("127.0.0.1")

        // 1. Bound local socket -> EADDRINUSE -> true; once closed -> false.
        val ephemeralPort: Int
        ServerSocket(0, 1, loopback).use { bound ->
            ephemeralPort = bound.localPort
            assertTrue(
                "Port actively bound on 127.0.0.1 must return true",
                AdbMdns.isPortBoundLocally(loopback, ephemeralPort),
            )
        }
        assertFalse(
            "Closed unbound port on 127.0.0.1 must return false",
            AdbMdns.isPortBoundLocally(loopback, ephemeralPort),
        )

        // 2. Invalid port numbers -> false.
        assertFalse(AdbMdns.isPortBoundLocally(loopback, 0))
        assertFalse(AdbMdns.isPortBoundLocally(loopback, -1))
        assertFalse(AdbMdns.isPortBoundLocally(loopback, 70_000))

        // 3. Unscoped IPv6 link-local fe80::1 MUST return false (never misclassified as listening).
        val unscopedLinkLocal = InetAddress.getByName("fe80::1")
        assertTrue(unscopedLinkLocal is Inet6Address && unscopedLinkLocal.isLinkLocalAddress)
        assertFalse(
            "Unscoped fe80::1 link-local IPv6 must not be treated as bound",
            AdbMdns.isPortBoundLocally(unscopedLinkLocal, ephemeralPort),
        )

        // 4. Non-local RFC 5737 TEST-NET-1 IPv4 address throws BindException(EADDRNOTAVAIL) -> must return false!
        val nonLocal = InetAddress.getByName("192.0.2.1")
        assertFalse(
            "Non-local EADDRNOTAVAIL BindException must not be misclassified as EADDRINUSE",
            AdbMdns.isPortBoundLocally(nonLocal, ephemeralPort),
        )

        // 5. Direct message classification sanity checks for BindException variants.
        assertTrue(AdbMdns.isAddrInUse(BindException("Address already in use")))
        assertTrue(AdbMdns.isAddrInUse(BindException("bind failed: EADDRINUSE (Address already in use)")))
        assertFalse(AdbMdns.isAddrInUse(BindException("Cannot assign requested address")))
        assertFalse(AdbMdns.isAddrInUse(BindException("Can't assign requested address")))
        assertFalse(AdbMdns.isAddrInUse(BindException("bind failed: EACCES (Permission denied)")))
    }

    @Test
    fun findMatchingLocalAddressPreservesScopedLinkLocalIpv6AndSelectEmittedHostPrefersLoopback() {
        val loopback = InetAddress.getByName("127.0.0.1")
        assertEquals(loopback, AdbMdns.findMatchingLocalAddress(loopback))
        assertEquals("127.0.0.1", AdbMdns.selectEmittedHost(loopback, boundOnLoopback = true))

        // If the host machine has a scoped link-local IPv6 interface, verify unscoped candidate matches it
        // with its scope preserved and selectEmittedHost prefers 127.0.0.1 when loopback is bound.
        var localScopedLinkLocal: Inet6Address? = null
        val ifaces = NetworkInterface.getNetworkInterfaces()
        if (ifaces != null) {
            while (ifaces.hasMoreElements() && localScopedLinkLocal == null) {
                val iface = ifaces.nextElement() ?: continue
                val addrs = iface.inetAddresses ?: continue
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet6Address && addr.isLinkLocalAddress &&
                        (addr.scopeId != 0 || addr.scopedInterface != null)
                    ) {
                        localScopedLinkLocal = addr
                        break
                    }
                }
            }
        }
        if (localScopedLinkLocal != null) {
            val strippedCandidate = InetAddress.getByAddress(localScopedLinkLocal.address)
            val matched = AdbMdns.findMatchingLocalAddress(strippedCandidate) as? Inet6Address
            assertNotNull("Unscoped link-local bytes must match local scoped Inet6Address", matched)
            assertTrue(matched!!.scopeId != 0 || matched.scopedInterface != null)
            assertEquals("127.0.0.1", AdbMdns.selectEmittedHost(matched, boundOnLoopback = true))
            val fallbackHost = AdbMdns.selectEmittedHost(matched, boundOnLoopback = false)
            assertNotNull(fallbackHost)
            assertTrue("Fallback link-local host must retain %scope", fallbackHost!!.contains('%'))
        }
    }

    @Test
    fun serialResolveQueueSerializesConcurrentServicesRetriesAlreadyActiveOnceAndIsolatesStop() {
        val running = AtomicBoolean(true)
        val inFlight = AtomicInteger(0)
        val maxConcurrent = AtomicInteger(0)
        val startOrder = ArrayList<String>()
        val resolvedOrder = ArrayList<String>()
        val pendingCallbacks = ArrayDeque<Pair<String, SerialResolveQueue.ResolveCallback<String>>>()

        val queue = SerialResolveQueue<String>(
            isRunning = { running.get() },
            onResolvedItem = { resolvedOrder.add(it) },
            startResolve = { item, cb ->
                val cur = inFlight.incrementAndGet()
                maxConcurrent.updateAndGet { maxOf(it, cur) }
                startOrder.add(item)
                pendingCallbacks.addLast(item to cb)
            },
        )

        // Burst of 3 services on a shared LAN: only svc-A may start immediately.
        queue.enqueue("svc-A")
        queue.enqueue("svc-B")
        queue.enqueue("svc-C")
        assertEquals(listOf("svc-A"), startOrder)
        assertEquals(2, queue.pendingCountForTest())

        // Complete svc-A -> svc-B starts immediately.
        val (firstItem, firstCb) = pendingCallbacks.removeFirst()
        assertEquals("svc-A", firstItem)
        inFlight.decrementAndGet()
        firstCb.onResolved("svc-A")
        assertEquals(listOf("svc-A"), resolvedOrder)
        assertEquals(listOf("svc-A", "svc-B"), startOrder)

        // Fail svc-B with FAILURE_ALREADY_ACTIVE once -> svc-B must be retried ONCE before svc-C!
        val (secondItem, secondCb) = pendingCallbacks.removeFirst()
        assertEquals("svc-B", secondItem)
        inFlight.decrementAndGet()
        secondCb.onFailed("svc-B", NsdManager.FAILURE_ALREADY_ACTIVE)
        assertEquals(listOf("svc-A", "svc-B", "svc-B"), startOrder)

        // If svc-B fails with FAILURE_ALREADY_ACTIVE a SECOND time, it must NOT loop infinitely; svc-C starts.
        val (_, retryBCb) = pendingCallbacks.removeFirst()
        inFlight.decrementAndGet()
        retryBCb.onFailed("svc-B", NsdManager.FAILURE_ALREADY_ACTIVE)
        assertEquals(listOf("svc-A", "svc-B", "svc-B", "svc-C"), startOrder)

        // Resolve svc-C.
        val (_, thirdCb) = pendingCallbacks.removeFirst()
        inFlight.decrementAndGet()
        thirdCb.onResolved("svc-C")
        assertEquals(listOf("svc-A", "svc-C"), resolvedOrder)
        assertEquals(1, maxConcurrent.get())
        assertEquals(0, queue.pendingCountForTest())

        // Generation isolation across clear()/stop(): stale callback from pre-clear session is ignored.
        queue.enqueue("svc-stale")
        queue.enqueue("svc-dropped")
        val (_, staleCb) = pendingCallbacks.removeFirst()
        inFlight.decrementAndGet()
        queue.clear()
        assertEquals(0, queue.pendingCountForTest())

        staleCb.onResolved("svc-stale")
        assertFalse("Stale callback after clear() must be ignored", resolvedOrder.contains("svc-stale"))
        assertFalse("Cleared queued item must not start", startOrder.contains("svc-dropped"))
    }

    @Test
    fun serialResolveQueueRecoversWhenStartResolveThrowsSynchronously() {
        val resolved = ArrayList<String>()
        val queue = SerialResolveQueue<String>(
            isRunning = { true },
            onResolvedItem = { resolved.add(it) },
            startResolve = { item, cb ->
                if (item == "boom") {
                    throw IllegalStateException("Simulated NsdManager exception")
                }
                cb.onResolved(item)
            },
        )

        queue.enqueue("boom")
        queue.enqueue("after-boom")
        assertEquals(listOf("after-boom"), resolved)
    }

    @Test
    fun adbMdnsResetsWantRunningOnStartDiscoveryFailedAndIsolatesRapidStopStartSessions() {
        val discoverListeners = ArrayList<NsdManager.DiscoveryListener>()
        val stoppedListeners = ArrayList<NsdManager.DiscoveryListener>()

        val fakeBackend = object : AdbMdns.NsdBackend {
            override fun discoverServices(serviceType: String, listener: NsdManager.DiscoveryListener) {
                discoverListeners.add(listener)
            }

            override fun stopServiceDiscovery(listener: NsdManager.DiscoveryListener) {
                stoppedListeners.add(listener)
            }

            override fun resolveService(
                serviceInfo: android.net.nsd.NsdServiceInfo,
                listener: NsdManager.ResolveListener,
            ) {}
        }

        val mdns = AdbMdns(
            nsdBackend = fakeBackend,
            serviceType = AdbMdns.TLS_CONNECT,
            onEndpointChanged = { _, _ -> },
        )

        // 1. start() -> async onStartDiscoveryFailed MUST reset wantRunning = false so start() works again!
        mdns.start()
        assertTrue(mdns.isRunningForTest())
        assertEquals(1, discoverListeners.size)

        discoverListeners[0].onStartDiscoveryFailed(AdbMdns.TLS_CONNECT, NsdManager.FAILURE_INTERNAL_ERROR)
        assertFalse(
            "Async onStartDiscoveryFailed must reset wantRunning = false",
            mdns.isRunningForTest(),
        )

        // Calling start() again on the SAME AdbMdns instance must succeed and register a fresh listener.
        mdns.start()
        assertTrue(mdns.isRunningForTest())
        assertEquals(2, discoverListeners.size)
        discoverListeners[1].onDiscoveryStarted(AdbMdns.TLS_CONNECT)
        assertTrue(mdns.isRunningForTest())

        // 2. Rapid stop() -> start() before async callbacks from previous session arrive:
        //    stop() stops listener[1]; immediate start() creates listener[2]; stale onDiscoveryStopped from
        //    listener[1] MUST NOT clobber wantRunning of session 3!
        mdns.stop()
        assertFalse(mdns.isRunningForTest())
        assertEquals(listOf(discoverListeners[1]), stoppedListeners)

        mdns.start()
        assertTrue(mdns.isRunningForTest())
        assertEquals(3, discoverListeners.size)

        // Stale async onDiscoveryStopped from session 2 arrives late -> session 3 stays running!
        discoverListeners[1].onDiscoveryStopped(AdbMdns.TLS_CONNECT)
        assertTrue("Stale onDiscoveryStopped from prior session must not stop active session", mdns.isRunningForTest())

        // 3. stop() called BEFORE session 3's onDiscoveryStarted arrives -> late onDiscoveryStarted cleans up orphan!
        mdns.stop()
        assertFalse(mdns.isRunningForTest())
        discoverListeners[2].onDiscoveryStarted(AdbMdns.TLS_CONNECT)
        assertEquals(listOf(discoverListeners[1], discoverListeners[2]), stoppedListeners)
    }
}
