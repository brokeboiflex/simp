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

    @Test
    fun staleCachedPortBouncesDiscoveryDeduplicatesCancelsOnStopAndHandlesSameServiceRestart() {
        val loopback = InetAddress.getByName("127.0.0.1")
        val scheduledTasks = ArrayDeque<Runnable>()
        val cancelledCount = AtomicInteger(0)
        val discoverListeners = ArrayList<NsdManager.DiscoveryListener>()
        val stoppedListeners = ArrayList<NsdManager.DiscoveryListener>()
        val resolveCalls = AtomicInteger(0)
        val dummyInfo = android.net.nsd.NsdServiceInfo()
        val emitted = ArrayList<Pair<String, Int>>()

        // Allocate a closed stale port and an actively bound live port.
        val stalePort: Int
        ServerSocket(0, 1, loopback).use { s -> stalePort = s.localPort }

        ServerSocket(0, 1, loopback).use { liveSocket ->
            val livePort = liveSocket.localPort
            lateinit var mdns: AdbMdns

            val fakeBackend = object : AdbMdns.NsdBackend {
                override fun discoverServices(serviceType: String, listener: NsdManager.DiscoveryListener) {
                    discoverListeners.add(listener)
                    listener.onDiscoveryStarted(serviceType)
                }

                override fun stopServiceDiscovery(listener: NsdManager.DiscoveryListener) {
                    stoppedListeners.add(listener)
                }

                override fun resolveService(
                    serviceInfo: android.net.nsd.NsdServiceInfo,
                    listener: NsdManager.ResolveListener,
                ) {
                    val call = resolveCalls.incrementAndGet()
                    // Call 1 serves stale cached port; call 2 (after discovery bounce) serves livePort!
                    val portToReturn = if (call == 1) stalePort else livePort
                    mdns.handleResolvedCandidate(
                        expectedGen = mdns.currentGenerationForTest(),
                        serviceName = "adb-TEST-stale",
                        addr = loopback,
                        port = portToReturn,
                    )
                    listener.onResolveFailed(serviceInfo, NsdManager.FAILURE_INTERNAL_ERROR)
                }
            }

            mdns = AdbMdns(
                nsdBackend = fakeBackend,
                serviceType = AdbMdns.TLS_CONNECT,
                onEndpointChanged = { h, p -> emitted.add(h to p) },
                retryScheduler = { _, r ->
                    scheduledTasks.addLast(r)
                    Runnable {
                        cancelledCount.incrementAndGet()
                        scheduledTasks.remove(r)
                    }
                },
            )

            mdns.start()
            assertEquals(1, discoverListeners.size)
            val gen1 = mdns.currentGenerationForTest()

            // Initial onServiceFound from stale NSD cache:
            discoverListeners[0].onServiceFound(dummyInfo)
            assertTrue("Stale closed port must not be emitted", emitted.isEmpty())
            assertEquals("Stale local port must schedule discovery bounce #1", 1, scheduledTasks.size)

            // Duplicate stale resolution in the same generation MUST NOT schedule a second bounce!
            mdns.handleResolvedCandidate(gen1, "adb-TEST-stale", loopback, stalePort)
            assertEquals("Duplicate stale resolution must be deduplicated", 1, scheduledTasks.size)

            // Bounce #1 -> restarts discoverServices (stops listener[0], starts listener[1])!
            scheduledTasks.removeFirst().run()
            assertEquals(2, discoverListeners.size)
            assertEquals(listOf(discoverListeners[0]), stoppedListeners)

            // Late resolution from superseded gen1 must be completely ignored!
            mdns.handleResolvedCandidate(gen1, "adb-TEST-stale", loopback, livePort)
            assertTrue("Superseded generation resolution must be ignored", emitted.isEmpty())

            // Late onDiscoveryStopped from listener[0] must NOT kill listener[1]!
            discoverListeners[0].onDiscoveryStopped(AdbMdns.TLS_CONNECT)
            assertTrue(mdns.isRunningForTest())

            // Fresh onServiceFound on listener[1] resolves call 2 -> livePort -> emitted!
            discoverListeners[1].onServiceFound(dummyInfo)
            assertEquals(listOf("127.0.0.1" to livePort), emitted)
            assertTrue("No further stale bounces scheduled once resolved", scheduledTasks.isEmpty())

            // If the SAME activeServiceName later resolves to a closed port (e.g. adbd restarted
            // before onServiceLost), activeServiceName clears, loss is emitted, and a bounce is scheduled!
            val gen2 = mdns.currentGenerationForTest()
            mdns.handleResolvedCandidate(gen2, "adb-TEST-stale", loopback, stalePort)
            assertEquals(listOf("127.0.0.1" to livePort, "" to -1), emitted)
            assertEquals(1, scheduledTasks.size)

            // stop() immediately cancels any pending scheduled bounce callback!
            mdns.stop()
            assertEquals(0, scheduledTasks.size)
            assertTrue(cancelledCount.get() >= 1)
        }
    }

    @Test
    fun onStopDiscoveryFailedDoesNotReinvokeStopServiceDiscovery() {
        val discoverListeners = ArrayList<NsdManager.DiscoveryListener>()
        val stopCalls = AtomicInteger(0)

        val fakeBackend = object : AdbMdns.NsdBackend {
            override fun discoverServices(serviceType: String, listener: NsdManager.DiscoveryListener) {
                discoverListeners.add(listener)
            }

            override fun stopServiceDiscovery(listener: NsdManager.DiscoveryListener) {
                stopCalls.incrementAndGet()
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

        mdns.start()
        assertEquals(1, discoverListeners.size)
        discoverListeners[0].onDiscoveryStarted(AdbMdns.TLS_CONNECT)
        assertTrue(mdns.isRunningForTest())

        // onStopDiscoveryFailed must clean up state WITHOUT re-calling stopServiceDiscovery (no infinite loop!).
        discoverListeners[0].onStopDiscoveryFailed(AdbMdns.TLS_CONNECT, NsdManager.FAILURE_INTERNAL_ERROR)
        assertEquals("onStopDiscoveryFailed must never re-invoke stopServiceDiscovery", 0, stopCalls.get())
        assertFalse(mdns.isRunningForTest())

        // A subsequent start() succeeds cleanly on the same instance.
        mdns.start()
        assertTrue(mdns.isRunningForTest())
        assertEquals(2, discoverListeners.size)
    }

    @Test
    fun serialResolveQueuePerItemTimeoutAdvancesQueueIgnoresLateCallbacksAndCancelsOnClear() {
        data class ScheduledTimer(val delayMs: Long, val action: Runnable, var cancelled: Boolean = false)

        val timers = ArrayList<ScheduledTimer>()
        val startOrder = ArrayList<String>()
        val resolvedOrder = ArrayList<String>()
        val pendingCallbacks = ArrayDeque<Pair<String, SerialResolveQueue.ResolveCallback<String>>>()

        val queue = SerialResolveQueue<String>(
            isRunning = { true },
            onResolvedItem = { resolvedOrder.add(it) },
            startResolve = { item, cb ->
                startOrder.add(item)
                pendingCallbacks.addLast(item to cb)
            },
            timeoutScheduler = { delayMs, action ->
                val t = ScheduledTimer(delayMs, action)
                timers.add(t)
                Runnable { t.cancelled = true }
            },
            resolveTimeoutMs = 3_500L,
        )

        // Enqueue 3 items: svc-hung starts immediately and schedules timer[0].
        queue.enqueue("svc-hung")
        queue.enqueue("svc-next")
        queue.enqueue("svc-third")
        assertEquals(listOf("svc-hung"), startOrder)
        assertEquals(1, timers.size)
        assertEquals(3_500L, timers[0].delayMs)
        assertFalse(timers[0].cancelled)

        val (hungItem, hungCb) = pendingCallbacks.removeFirst()
        assertEquals("svc-hung", hungItem)

        // Simulate timeout firing for svc-hung -> must immediately advance to svc-next (timer[1])!
        timers[0].action.run()
        assertEquals(listOf("svc-hung", "svc-next"), startOrder)
        assertEquals(2, timers.size)
        assertFalse(timers[1].cancelled)
        assertTrue(resolvedOrder.isEmpty())

        // Late onResolved AND late onFailed from timed-out svc-hung MUST be completely ignored
        // and MUST NOT cancel svc-next's timer or prematurely advance to svc-third!
        hungCb.onResolved("svc-hung")
        hungCb.onFailed("svc-hung", NsdManager.FAILURE_ALREADY_ACTIVE)
        assertTrue("Timed-out item must not be delivered on late onResolved", resolvedOrder.isEmpty())
        assertEquals("Late callbacks must not advance queue past svc-next", listOf("svc-hung", "svc-next"), startOrder)
        assertFalse("svc-next timeout must remain active", timers[1].cancelled)

        // Normal completion of svc-next cancels timer[1], delivers svc-next, and starts svc-third (timer[2]).
        val (nextItem, nextCb) = pendingCallbacks.removeFirst()
        assertEquals("svc-next", nextItem)
        nextCb.onResolved("svc-next")
        assertTrue("Completing svc-next must cancel its timeout", timers[1].cancelled)
        assertEquals(listOf("svc-next"), resolvedOrder)
        assertEquals(listOf("svc-hung", "svc-next", "svc-third"), startOrder)
        assertEquals(3, timers.size)
        assertFalse(timers[2].cancelled)

        // clear() while svc-third is in-flight MUST cancel timer[2] and ignore late callbacks.
        val (_, thirdCb) = pendingCallbacks.removeFirst()
        queue.clear()
        assertTrue("clear() must cancel pending resolve timeout", timers[2].cancelled)
        thirdCb.onResolved("svc-third")
        assertEquals(listOf("svc-next"), resolvedOrder)
    }
}
