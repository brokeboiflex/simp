package com.anytech.simp.privileged.adb

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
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
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Thread-safe serial queue for `NsdManager.resolveService(...)`, which on Android 11–13
 * (`API 30–33`) rejects concurrent resolution requests with [NsdManager.FAILURE_ALREADY_ACTIVE].
 */
internal class SerialResolveQueue<T>(
    private val isRunning: () -> Boolean,
    private val onResolvedItem: (T) -> Unit,
    private val startResolve: (item: T, callback: ResolveCallback<T>) -> Unit,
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
        synchronized(queueLock) {
            generation++
            queue.clear()
            resolving = false
        }
    }

    internal fun pendingCountForTest(): Int = synchronized(queueLock) { queue.size }

    private fun dispatch(work: QueuedItem<T>, gen: Int) {
        val completed = AtomicBoolean(false)
        val callback = object : ResolveCallback<T> {
            override fun onResolved(resolved: T) {
                if (!completed.compareAndSet(false, true)) return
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
                if (!completed.compareAndSet(false, true)) return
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
            if (completed.compareAndSet(false, true)) {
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
    }
}

/**
 * Thread-safe `NsdManager` mDNS resolver for local `_adb-tls-pairing._tcp` and
 * `_adb-tls-connect._tcp` services, with serialized `resolveService` dispatch on API 30–33,
 * IPv6 link-local scope handling, exact `EADDRINUSE` local-port verification, and guaranteed
 * `stopServiceDiscovery` cleanup.
 */
@RequiresApi(Build.VERSION_CODES.R)
internal class AdbMdns internal constructor(
    private val nsdBackend: NsdBackend?,
    private val serviceType: String,
    private val onEndpointChanged: (host: String, port: Int) -> Unit,
) {
    internal interface NsdBackend {
        fun discoverServices(serviceType: String, listener: NsdManager.DiscoveryListener)
        fun stopServiceDiscovery(listener: NsdManager.DiscoveryListener)
        fun resolveService(serviceInfo: NsdServiceInfo, listener: NsdManager.ResolveListener)
    }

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

    private val resolveQueue = SerialResolveQueue<NsdServiceInfo>(
        isRunning = { synchronized(lock) { wantRunning } },
        onResolvedItem = { resolved -> handleServiceResolved(resolved) },
        startResolve = { info, callback ->
            val backend = nsdBackend
            if (backend == null) {
                callback.onFailed(info, NsdManager.FAILURE_INTERNAL_ERROR)
            } else {
                backend.resolveService(info, object : NsdManager.ResolveListener {
                    override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                        Log.v(TAG, "onResolveFailed: ${serviceInfo.serviceName}, code=$errorCode")
                        callback.onFailed(serviceInfo, errorCode)
                    }

                    override fun onServiceResolved(resolved: NsdServiceInfo) {
                        callback.onResolved(resolved)
                    }
                })
            }
        },
    )

    internal fun isRunningForTest(): Boolean = synchronized(lock) { wantRunning }

    fun start() {
        val backend = nsdBackend ?: return
        val sessionListener: DiscoveryListener
        val gen: Int
        synchronized(lock) {
            if (wantRunning) return
            wantRunning = true
            startRequested = true
            discoveryRegistered = false
            activeServiceName = null
            gen = ++sessionGeneration
            sessionListener = DiscoveryListener(gen)
            activeListener = sessionListener
        }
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
        synchronized(lock) {
            if (!wantRunning && !discoveryRegistered && !startRequested) return
            wantRunning = false
            startRequested = false
            activeServiceName = null
            sessionGeneration++
            listenerToStop = if (discoveryRegistered) activeListener else null
            discoveryRegistered = false
            activeListener = null
        }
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
        synchronized(lock) {
            matched = (listener.gen == sessionGeneration)
            if (matched) {
                wantRunning = false
                startRequested = false
                discoveryRegistered = false
                activeListener = null
                activeServiceName = null
            }
        }
        if (matched) {
            resolveQueue.clear()
        }
    }

    private fun handleServiceFound(listener: DiscoveryListener, info: NsdServiceInfo) {
        val active = synchronized(lock) { listener.gen == sessionGeneration && wantRunning }
        if (active) {
            resolveQueue.enqueue(info)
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
    private fun handleServiceResolved(resolved: NsdServiceInfo) {
        val addr: InetAddress = resolved.host ?: return
        val port = resolved.port
        if (port <= 0) return

        synchronized(lock) {
            if (!wantRunning) return
        }

        val matchedLocal = findMatchingLocalAddress(addr) ?: return
        val loopbackV4 = InetAddress.getByName("127.0.0.1")
        val boundOnLoopback = isPortBoundLocally(loopbackV4, port)
        val boundOnMatched = isPortBoundLocally(matchedLocal, port)
        if (!boundOnMatched && !boundOnLoopback) {
            return
        }

        val emittedHost = selectEmittedHost(matchedLocal, boundOnLoopback) ?: return
        synchronized(lock) {
            if (!wantRunning) return
            activeServiceName = resolved.serviceName
        }
        onEndpointChanged(emittedHost, port)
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
            handleDiscoveryFailedOrStopped(this)
            stopDiscoveryInternal(this)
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
