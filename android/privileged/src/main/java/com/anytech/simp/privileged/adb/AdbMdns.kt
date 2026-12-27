package com.anytech.simp.privileged.adb

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.system.ErrnoException
import android.system.OsConstants
import android.util.Log
import androidx.annotation.RequiresApi
import java.net.BindException
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.util.ArrayDeque
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Thread-safe serial queue for `NsdManager.resolveService(...)`, which on Android 11–13
 * (`API 30–33`) rejects concurrent resolution requests with [NsdManager.FAILURE_ALREADY_ACTIVE].
 */
internal class SerialResolveQueue<T>(
    private val isRunning: () -> Boolean,
    private val onResolvedItem: (T) -> Unit,
    private val startResolve: (item: T, callback: ResolveCallback<T>) -> Unit,
    private val timeoutScheduler: (delayMs: Long, action: Runnable) -> Runnable = { _, _ -> Runnable {} },
    private val resolveTimeoutMs: Long = DEFAULT_RESOLVE_TIMEOUT_MS,
) {
    internal interface ResolveCallback<T> {
        fun onResolved(resolved: T)
        fun onFailed(item: T, errorCode: Int)
    }

    private data class QueuedItem<T>(
        val item: T,
        val attempt: Int,
    )

    private val queueLock = Any()
    private val queue = ArrayDeque<QueuedItem<T>>()
    private var resolving = false
    private var generation = 0
    private var activeResolveToken = 0L
    private var pendingTimeoutCancel: Runnable? = null

    fun enqueue(item: T) {
        val dispatchGen: Int
        synchronized(queueLock) {
            if (!isRunning()) return
            if (!resolving) {
                resolving = true
                dispatchGen = generation
            } else {
                if (queue.size < MAX_QUEUE_SIZE) {
                    queue.addLast(QueuedItem(item, attempt = 0))
                }
                return
            }
        }
        dispatch(QueuedItem(item, attempt = 0), dispatchGen)
    }

    fun clear() {
        val cancelTimeout: Runnable?
        synchronized(queueLock) {
            generation++
            activeResolveToken++
            queue.clear()
            resolving = false
            cancelTimeout = pendingTimeoutCancel
            pendingTimeoutCancel = null
        }
        cancelTimeout?.run()
    }

    internal fun pendingCountForTest(): Int = synchronized(queueLock) { queue.size }

    private fun claimCompletion(gen: Int, token: Long): Pair<Boolean, Runnable?> {
        synchronized(queueLock) {
            if (gen != generation || activeResolveToken != token) {
                return false to null
            }
            activeResolveToken++
            val cancel = pendingTimeoutCancel
            pendingTimeoutCancel = null
            return true to cancel
        }
    }

    private fun onResolveTimedOut(gen: Int, token: Long) {
        val (won, _) = claimCompletion(gen, token)
        if (!won) return
        advance(gen)
    }

    private fun dispatch(work: QueuedItem<T>, gen: Int) {
        val token: Long
        synchronized(queueLock) {
            if (gen != generation || !isRunning()) return
            token = ++activeResolveToken
        }

        val timeoutHandle: Runnable? = if (resolveTimeoutMs > 0L) {
            timeoutScheduler(resolveTimeoutMs, Runnable {
                onResolveTimedOut(gen, token)
            })
        } else {
            null
        }

        var cancelImmediately = false
        synchronized(queueLock) {
            if (gen != generation || activeResolveToken != token || !isRunning()) {
                cancelImmediately = true
            } else {
                pendingTimeoutCancel = timeoutHandle
            }
        }
        if (cancelImmediately) {
            timeoutHandle?.run()
            return
        }

        val callback = object : ResolveCallback<T> {
            override fun onResolved(resolved: T) {
                val (won, cancelTimeout) = claimCompletion(gen, token)
                if (!won) return
                cancelTimeout?.run()
                val active = synchronized(queueLock) { gen == generation && isRunning() }
                try {
                    if (active) {
                        onResolvedItem(resolved)
                    }
                } finally {
                    advance(gen)
                }
            }

            override fun onFailed(item: T, errorCode: Int) {
                val (won, cancelTimeout) = claimCompletion(gen, token)
                if (!won) return
                cancelTimeout?.run()
                if (errorCode == NsdManager.FAILURE_ALREADY_ACTIVE && work.attempt < 1) {
                    synchronized(queueLock) {
                        if (gen == generation && isRunning()) {
                            queue.addFirst(QueuedItem(item, attempt = work.attempt + 1))
                        }
                    }
                }
                advance(gen)
            }
        }

        try {
            startResolve(work.item, callback)
        } catch (_: Throwable) {
            val (won, cancelTimeout) = claimCompletion(gen, token)
            if (won) {
                cancelTimeout?.run()
                advance(gen)
            }
        }
    }

    private fun advance(gen: Int) {
        val next: QueuedItem<T>?
        synchronized(queueLock) {
            if (gen != generation) return
            if (!isRunning()) {
                queue.clear()
                resolving = false
                return
            }
            next = if (queue.isEmpty()) {
                resolving = false
                null
            } else {
                queue.removeFirst()
            }
        }
        if (next != null) {
            dispatch(next, gen)
        }
    }

    companion object {
        private const val MAX_QUEUE_SIZE = 64
        internal const val DEFAULT_RESOLVE_TIMEOUT_MS = 3_500L
    }
}

/**
 * Thread-safe `NsdManager` mDNS resolver for local `_adb-tls-pairing._tcp` and
 * `_adb-tls-connect._tcp` services, with serialized `resolveService` dispatch on API 30–33,
 * IPv6 link-local scope handling, exact `EADDRINUSE` local-port verification, automatic recovery
 * from stale cached SRV ports across `adb_wifi_enabled` toggles (where `adbd` reuses the same
 * instance name on a new ephemeral port while Android 14+'s `MdnsDiscoveryManager` initially
 * serves the old port from cache without re-firing `onServiceFound`), and guaranteed
 * `stopServiceDiscovery` + scheduled-bounce cleanup.
 */
@RequiresApi(Build.VERSION_CODES.R)
internal class AdbMdns internal constructor(
    private val nsdBackend: NsdBackend?,
    private val serviceType: String,
    private val onEndpointChanged: (host: String, port: Int) -> Unit,
    private val retryScheduler: (delayMs: Long, action: Runnable) -> Runnable = defaultRetryScheduler(),
    private val resolveTimeoutMs: Long = SerialResolveQueue.DEFAULT_RESOLVE_TIMEOUT_MS,
) {
    internal interface NsdBackend {
        fun discoverServices(serviceType: String, listener: NsdManager.DiscoveryListener)
        fun stopServiceDiscovery(listener: NsdManager.DiscoveryListener)
        fun resolveService(serviceInfo: NsdServiceInfo, listener: NsdManager.ResolveListener)
    }

    private data class TaggedServiceInfo(
        val gen: Int,
        val info: NsdServiceInfo,
    )

    @Suppress("DEPRECATION")
    constructor(
        context: Context,
        serviceType: String,
        onEndpointChanged: (host: String, port: Int) -> Unit,
    ) : this(
        nsdBackend = context.getSystemService(NsdManager::class.java)?.let { manager ->
            object : NsdBackend {
                override fun discoverServices(serviceType: String, listener: NsdManager.DiscoveryListener) {
                    manager.discoverServices(serviceType, NsdManager.PROTOCOL_DNS_SD, listener)
                }

                override fun stopServiceDiscovery(listener: NsdManager.DiscoveryListener) {
                    manager.stopServiceDiscovery(listener)
                }

                override fun resolveService(
                    serviceInfo: NsdServiceInfo,
                    listener: NsdManager.ResolveListener,
                ) {
                    manager.resolveService(serviceInfo, listener)
                }
            }
        },
        serviceType = serviceType,
        onEndpointChanged = onEndpointChanged,
    )

    private val lock = Any()
    private var wantRunning = false
    private var sessionGeneration = 0
    private var activeListener: DiscoveryListener? = null
    private var discoveryRegistered = false
    private var startRequested = false
    private var activeServiceName: String? = null
    private var stalePortRetries = 0
    private var pendingBounceGen = -1
    private var pendingBounceCancel: Runnable? = null

    private val resolveQueue = SerialResolveQueue<TaggedServiceInfo>(
        isRunning = { synchronized(lock) { wantRunning } },
        onResolvedItem = { tagged -> handleServiceResolved(tagged.gen, tagged.info) },
        startResolve = { tagged, callback ->
            val backend = nsdBackend
            if (backend == null) {
                callback.onFailed(tagged, NsdManager.FAILURE_INTERNAL_ERROR)
            } else {
                backend.resolveService(tagged.info, object : NsdManager.ResolveListener {
                    override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                        Log.v(TAG, "onResolveFailed: ${serviceInfo.serviceName}, code=$errorCode")
                        callback.onFailed(tagged, errorCode)
                    }

                    override fun onServiceResolved(resolved: NsdServiceInfo) {
                        callback.onResolved(TaggedServiceInfo(tagged.gen, resolved))
                    }
                })
            }
        },
        timeoutScheduler = retryScheduler,
        resolveTimeoutMs = resolveTimeoutMs,
    )

    internal fun isRunningForTest(): Boolean = synchronized(lock) { wantRunning }
    internal fun currentGenerationForTest(): Int = synchronized(lock) { sessionGeneration }

    fun start() {
        val backend = nsdBackend ?: return
        val sessionListener: DiscoveryListener
        val gen: Int
        val cancelBounce: Runnable?
        synchronized(lock) {
            if (wantRunning) return
            wantRunning = true
            startRequested = true
            discoveryRegistered = false
            activeServiceName = null
            stalePortRetries = 0
            pendingBounceGen = -1
            cancelBounce = pendingBounceCancel
            pendingBounceCancel = null
            gen = ++sessionGeneration
            sessionListener = DiscoveryListener(gen)
            activeListener = sessionListener
        }
        cancelBounce?.run()
        try {
            backend.discoverServices(serviceType, sessionListener)
        } catch (t: Throwable) {
            Log.w(TAG, "discoverServices failed for $serviceType", t)
            var shouldClear = false
            synchronized(lock) {
                if (sessionGeneration == gen) {
                    startRequested = false
                    discoveryRegistered = false
                    wantRunning = false
                    activeListener = null
                    activeServiceName = null
                    stalePortRetries = 0
                    pendingBounceGen = -1
                    shouldClear = true
                }
            }
            if (shouldClear) {
                resolveQueue.clear()
            }
        }
    }

    fun stop() {
        val listenerToStop: DiscoveryListener?
        val cancelBounce: Runnable?
        synchronized(lock) {
            if (!wantRunning && !discoveryRegistered && !startRequested) return
            wantRunning = false
            startRequested = false
            activeServiceName = null
            stalePortRetries = 0
            pendingBounceGen = -1
            cancelBounce = pendingBounceCancel
            pendingBounceCancel = null
            sessionGeneration++
            listenerToStop = if (discoveryRegistered) activeListener else null
            discoveryRegistered = false
            activeListener = null
        }
        cancelBounce?.run()
        resolveQueue.clear()
        if (listenerToStop != null) {
            stopDiscoveryInternal(listenerToStop)
        }
    }

    private fun stopDiscoveryInternal(listener: NsdManager.DiscoveryListener) {
        try {
            nsdBackend?.stopServiceDiscovery(listener)
        } catch (t: Throwable) {
            Log.v(TAG, "stopServiceDiscovery ignored: ${t.message}")
        }
    }

    private fun handleDiscoveryStarted(listener: DiscoveryListener) {
        var stopOrphan = false
        var clearQueue = false
        synchronized(lock) {
            if (listener.gen != sessionGeneration) {
                stopOrphan = true
            } else if (wantRunning) {
                startRequested = false
                discoveryRegistered = true
            } else {
                startRequested = false
                discoveryRegistered = false
                activeListener = null
                stopOrphan = true
                clearQueue = true
            }
        }
        if (clearQueue) {
            resolveQueue.clear()
        }
        if (stopOrphan) {
            stopDiscoveryInternal(listener)
        }
    }

    private fun handleDiscoveryFailedOrStopped(listener: DiscoveryListener) {
        val matched: Boolean
        var cancelBounce: Runnable? = null
        synchronized(lock) {
            matched = (listener.gen == sessionGeneration)
            if (matched) {
                wantRunning = false
                startRequested = false
                discoveryRegistered = false
                activeListener = null
                activeServiceName = null
                stalePortRetries = 0
                pendingBounceGen = -1
                cancelBounce = pendingBounceCancel
                pendingBounceCancel = null
            }
        }
        cancelBounce?.run()
        if (matched) {
            resolveQueue.clear()
        }
    }

    private fun handleServiceFound(listener: DiscoveryListener, info: NsdServiceInfo) {
        val active = synchronized(lock) { listener.gen == sessionGeneration && wantRunning }
        if (active) {
            resolveQueue.enqueue(TaggedServiceInfo(listener.gen, info))
        }
    }

    private fun handleServiceLost(listener: DiscoveryListener, info: NsdServiceInfo) {
        val shouldNotify: Boolean
        synchronized(lock) {
            shouldNotify = listener.gen == sessionGeneration &&
                wantRunning &&
                info.serviceName == activeServiceName
            if (shouldNotify) activeServiceName = null
        }
        if (shouldNotify) {
            onEndpointChanged("", -1)
        }
    }

    @Suppress("DEPRECATION")
    private fun handleServiceResolved(expectedGen: Int, resolved: NsdServiceInfo) {
        handleResolvedCandidate(
            expectedGen = expectedGen,
            serviceName = resolved.serviceName.orEmpty(),
            addr = resolved.host,
            port = resolved.port,
        )
    }

    internal fun handleResolvedCandidate(
        expectedGen: Int,
        serviceName: String,
        addr: InetAddress?,
        port: Int,
    ) {
        if (addr == null || port <= 0) return

        synchronized(lock) {
            if (!wantRunning || sessionGeneration != expectedGen) return
        }

        val matchedLocal = findMatchingLocalAddress(addr) ?: return
        val loopbackV4 = InetAddress.getByName("127.0.0.1")
        val boundOnLoopback = isPortBoundLocally(loopbackV4, port)
        val boundOnMatched = isPortBoundLocally(matchedLocal, port)
        if (!boundOnMatched && !boundOnLoopback) {
            scheduleStalePortDiscoveryBounce(expectedGen, serviceName, port)
            return
        }

        val emittedHost = selectEmittedHost(matchedLocal, boundOnLoopback) ?: return
        val cancelBounce: Runnable?
        synchronized(lock) {
            if (!wantRunning || sessionGeneration != expectedGen) return
            activeServiceName = serviceName
            stalePortRetries = 0
            pendingBounceGen = -1
            cancelBounce = pendingBounceCancel
            pendingBounceCancel = null
        }
        cancelBounce?.run()
        onEndpointChanged(emittedHost, port)
    }

    private fun scheduleStalePortDiscoveryBounce(
        expectedGen: Int,
        serviceName: String,
        stalePort: Int,
    ) {
        val attempt: Int
        var notifyLostActive = false
        synchronized(lock) {
            if (!wantRunning || sessionGeneration != expectedGen) return
            if (activeServiceName != null) {
                if (activeServiceName == serviceName) {
                    // Same service restarted on a new port before onServiceLost arrived: clear stale active marker.
                    activeServiceName = null
                    notifyLostActive = true
                } else {
                    // Another valid local service is already active; ignore unrelated stale entry.
                    return
                }
            }
            if (pendingBounceGen == expectedGen) {
                // Already scheduled a discovery bounce for this generation; don't burn retry budget.
                return
            }
            if (stalePortRetries >= MAX_STALE_PORT_RETRIES) return
            stalePortRetries++
            attempt = stalePortRetries
            pendingBounceGen = expectedGen
            val cancelHandle = retryScheduler(STALE_PORT_RETRY_DELAY_MS, Runnable {
                restartDiscoveryPreservingSession(expectedGen)
            })
            pendingBounceCancel = cancelHandle
        }
        if (notifyLostActive) {
            onEndpointChanged("", -1)
        }
        Log.i(
            TAG,
            "Local mDNS service '$serviceName' resolved to closed cached port $stalePort; bouncing discovery #$attempt",
        )
    }

    private fun restartDiscoveryPreservingSession(expectedGen: Int) {
        val backend = nsdBackend ?: return
        val oldListener: DiscoveryListener?
        val newListener: DiscoveryListener
        val nextGen: Int
        synchronized(lock) {
            if (!wantRunning || sessionGeneration != expectedGen) {
                return
            }
            pendingBounceGen = -1
            pendingBounceCancel = null
            if (activeServiceName != null) {
                return
            }
            oldListener = if (discoveryRegistered) activeListener else null
            startRequested = true
            discoveryRegistered = false
            nextGen = ++sessionGeneration
            newListener = DiscoveryListener(nextGen)
            activeListener = newListener
        }
        resolveQueue.clear()
        if (oldListener != null) {
            stopDiscoveryInternal(oldListener)
        }
        try {
            backend.discoverServices(serviceType, newListener)
        } catch (t: Throwable) {
            Log.w(TAG, "restartDiscoveryPreservingSession failed for $serviceType", t)
            var shouldClear = false
            synchronized(lock) {
                if (sessionGeneration == nextGen) {
                    startRequested = false
                    discoveryRegistered = false
                    wantRunning = false
                    activeListener = null
                    activeServiceName = null
                    stalePortRetries = 0
                    pendingBounceGen = -1
                    pendingBounceCancel = null
                    shouldClear = true
                }
            }
            if (shouldClear) {
                resolveQueue.clear()
            }
        }
    }

    private inner class DiscoveryListener(
        val gen: Int,
    ) : NsdManager.DiscoveryListener {
        override fun onDiscoveryStarted(regType: String) {
            handleDiscoveryStarted(this)
        }

        override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
            handleDiscoveryFailedOrStopped(this)
        }

        override fun onDiscoveryStopped(serviceType: String) {
            handleDiscoveryFailedOrStopped(this)
        }

        override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
            Log.w(TAG, "onStopDiscoveryFailed: $serviceType, code=$errorCode")
            handleDiscoveryFailedOrStopped(this)
        }

        override fun onServiceFound(serviceInfo: NsdServiceInfo) {
            handleServiceFound(this, serviceInfo)
        }

        override fun onServiceLost(serviceInfo: NsdServiceInfo) {
            handleServiceLost(this, serviceInfo)
        }
    }

    companion object {
        const val TLS_CONNECT = "_adb-tls-connect._tcp"
        const val TLS_PAIRING = "_adb-tls-pairing._tcp"
        private const val TAG = "SIMP-AdbMdns"
        internal const val STALE_PORT_RETRY_DELAY_MS = 950L
        internal const val MAX_STALE_PORT_RETRIES = 8

        private val fallbackTimer by lazy {
            Executors.newSingleThreadScheduledExecutor { r ->
                Thread(r, "simp-mdns-retry").apply { isDaemon = true }
            }
        }

        private fun defaultRetryScheduler(): (Long, Runnable) -> Runnable = { delayMs, action ->
            val mainLooper = try {
                Looper.getMainLooper()
            } catch (_: Throwable) {
                null
            }
            if (mainLooper != null) {
                val handler = Handler(mainLooper)
                handler.postDelayed(action, delayMs)
                Runnable { handler.removeCallbacks(action) }
            } else {
                val future = fallbackTimer.schedule(action, delayMs, TimeUnit.MILLISECONDS)
                Runnable { future.cancel(false) }
            }
        }

        internal fun stripScopeId(hostAddress: String): String {
            val pct = hostAddress.indexOf('%')
            return if (pct > 0) hostAddress.substring(0, pct) else hostAddress
        }

        internal fun selectEmittedHost(matchedLocal: InetAddress, boundOnLoopback: Boolean): String? {
            val rawHost = matchedLocal.hostAddress ?: return null
            if (matchedLocal is Inet6Address && matchedLocal.isLinkLocalAddress) {
                return if (boundOnLoopback) "127.0.0.1" else rawHost
            }
            return stripScopeId(rawHost)
        }

        /**
         * Returns the matching local interface [InetAddress] (preserving IPv6 `scopeId` /
         * `scopedInterface` on [Inet6Address]) or `null` if [candidate] does not belong to this device.
         */
        internal fun findMatchingLocalAddress(candidate: InetAddress): InetAddress? {
            if (candidate.isLoopbackAddress) return candidate
            val targetBytes = candidate.address ?: return null
            return try {
                val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
                while (interfaces.hasMoreElements()) {
                    val iface = interfaces.nextElement() ?: continue
                    val addrs = iface.inetAddresses ?: continue
                    while (addrs.hasMoreElements()) {
                        val local = addrs.nextElement() ?: continue
                        if (local.address?.contentEquals(targetBytes) == true) {
                            return local
                        }
                    }
                }
                null
            } catch (_: Throwable) {
                null
            }
        }

        /**
         * Non-intrusive local port check: avoids opening/aborting a raw TCP connection to `adbd`'s
         * `PairingServer` (which spawns a TLS worker and counts toward `kMaxPairingAttempts = 20`)
         * by checking whether binding `(addr, port)` fails specifically with `EADDRINUSE`.
         */
        internal fun isPortBoundLocally(addr: InetAddress, port: Int): Boolean {
            if (port !in 1..65535) return false
            if (addr is Inet6Address &&
                addr.isLinkLocalAddress &&
                addr.scopeId == 0 &&
                addr.scopedInterface == null
            ) {
                return false
            }
            return try {
                ServerSocket().use { probe ->
                    probe.reuseAddress = false
                    probe.bind(InetSocketAddress(addr, port), 1)
                    false
                }
            } catch (e: BindException) {
                isAddrInUse(e)
            } catch (_: Throwable) {
                false
            }
        }

        internal fun isAddrInUse(e: BindException): Boolean {
            val cause = e.cause
            if (cause is ErrnoException && OsConstants.EADDRINUSE != 0) {
                return cause.errno == OsConstants.EADDRINUSE
            }
            val msg = e.message.orEmpty().lowercase(Locale.ROOT)
            return msg.contains("address already in use") || msg.contains("eaddrinuse")
        }
    }
}
