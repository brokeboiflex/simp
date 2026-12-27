package com.anytech.simp.providers.screen

import android.content.Context
import android.content.SharedPreferences
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import android.util.Log
import com.anytech.simp.core.CapabilityProvider
import com.anytech.simp.core.GatewayRuntime
import com.anytech.simp.core.SetupAlerts
import com.anytech.simp.privileged.IScrcpySession
import com.anytech.simp.privileged.PrivilegedRuntime
import com.anytech.simp.privileged.ScrcpyLauncher
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.LinkedHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

internal interface ScreenStorage {
    fun isEnabled(): Boolean
    fun setEnabled(value: Boolean)
}

internal interface ScrcpyProcessHandle {
    val videoInput: InputStream
    val controlOutput: OutputStream?
    val controlInput: InputStream?
    fun isAlive(): Boolean
    fun diagnosticOutput(): String?
    fun stop()
}

internal interface ScrcpyBackend {
    fun isPrivilegedReady(): Boolean
    fun ensureBrokerStarted()
    fun launch(params: ScreenStartParams): ScrcpyProcessHandle
}

internal interface ScreenWebSocket {
    fun queueSize(): Long
    fun sendBinary(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset): Boolean
    fun close(code: Int, reason: String): Boolean
    fun cancel()
}

internal interface ScreenWebSocketListener {
    fun onOpen(ws: ScreenWebSocket)
    fun onBinaryMessage(ws: ScreenWebSocket, bytes: ByteArray)
    fun onTextMessage(ws: ScreenWebSocket, text: String)
    fun onClosing(ws: ScreenWebSocket, code: Int, reason: String)
    fun onClosed(ws: ScreenWebSocket, code: Int, reason: String)
    fun onFailure(ws: ScreenWebSocket, error: String)
}

internal fun interface ScreenWebSocketFactory {
    fun connect(sessionId: String, listener: ScreenWebSocketListener): ScreenWebSocket
}

/**
 * Owns local live-screen consent, `PrivilegedBroker` (`uid 2000`) `scrcpy-server-v3.3.3` sessions
 * (up to [MAX_CONCURRENT_SESSIONS] = 2 concurrent sessions), paired binary WebSocket pumping
 * (`0x01` video, `0x02` control/device messages), zero-loss 76-byte stream header sniffing,
 * `screen.session` lifecycle events, and deterministic teardown on `screen.stop`, grant revocation,
 * local disable, WebSocket closure, broker loss, or gateway shutdown.
 */
class ScreenEngine internal constructor(
    private val storage: ScreenStorage,
    private val backend: ScrcpyBackend,
    private val alertSink: (Boolean) -> Unit,
    private val apiLevelProvider: () -> Int = { Build.VERSION.SDK_INT },
    private val startupTimeoutMs: Long = DEFAULT_STARTUP_TIMEOUT_MS,
    private val wsStallTimeoutMs: Long = DEFAULT_WS_STALL_TIMEOUT_MS,
    private val wsFactoryOverride: ScreenWebSocketFactory? = null,
    private val eventSinkOverride: ((String, JsonObject) -> Unit)? = null,
    private val controlExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "simp-screen-ctrl").apply { isDaemon = true }
    },
    private val timerExecutor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "simp-screen-timer").apply { isDaemon = true }
    },
) {
    companion object {
        private const val TAG = "SIMP-ScreenEngine"
        private const val ALERT_KEY = "screen.privileged"
        internal const val MAX_CONCURRENT_SESSIONS = 2
        internal const val DEFAULT_STARTUP_TIMEOUT_MS = 12_000L
        internal const val DEFAULT_WS_STALL_TIMEOUT_MS = 5_000L
        private val CONTROL_POISON_PILL = ByteArray(0)

        @Volatile
        private var singleton: ScreenEngine? = null

        @JvmStatic
        fun get(context: Context): ScreenEngine = singleton ?: synchronized(this) {
            singleton ?: ScreenEngine(context.applicationContext).also { singleton = it }
        }
    }

    private class ContextScreenStorage(private val context: Context) : ScreenStorage {
        override fun isEnabled(): Boolean =
            ScreenSetup.prefsOrNull(context)?.let { ScreenSetup.isUserEnabled(it) } ?: false

        override fun setEnabled(value: Boolean) {
            ScreenSetup.prefsOrNull(context)?.let { ScreenSetup.setUserEnabled(it, value) }
        }
    }

    internal class PrefsStorage(private val prefs: SharedPreferences) : ScreenStorage {
        override fun isEnabled(): Boolean = ScreenSetup.isUserEnabled(prefs)
        override fun setEnabled(value: Boolean) = ScreenSetup.setUserEnabled(prefs, value)
    }

    private class AndroidScrcpyBackend(private val context: Context) : ScrcpyBackend {
        private val jarLock = Any()
        private val processDeathToken = Binder()

        override fun isPrivilegedReady(): Boolean = PrivilegedRuntime.get(context).isReady()

        override fun ensureBrokerStarted() {
            PrivilegedRuntime.get(context).ensureStartedAsync()
        }

        override fun launch(params: ScreenStartParams): ScrcpyProcessHandle {
            val broker = PrivilegedRuntime.get(context).awaitOrGetBroker(4_500L)
                ?: throw IllegalStateException("Privileged broker (uid 2000) is not connected")

            val jarFile = ensureVerifiedLocalJar()
            val opts = Bundle().apply {
                putString(ScrcpyLauncher.OPT_CODEC, params.codec)
                putInt(ScrcpyLauncher.OPT_MAX_SIZE, params.maxSize)
                putInt(ScrcpyLauncher.OPT_MAX_FPS, params.maxFps)
                putInt(ScrcpyLauncher.OPT_BIT_RATE, params.bitRate)
                putBoolean(ScrcpyLauncher.OPT_CONTROL, params.control)
                putBoolean(ScrcpyLauncher.OPT_WAKE, params.wake)
            }

            val reply: Bundle? = ParcelFileDescriptor.open(jarFile, ParcelFileDescriptor.MODE_READ_ONLY).use { jarPfd ->
                broker.startScrcpy(jarPfd, opts, processDeathToken)
            }
            if (reply == null) {
                throw IllegalStateException("Privileged broker returned null response from startScrcpy")
            }
            val err = reply.getString(ScrcpyLauncher.KEY_ERROR)
            if (!err.isNullOrBlank()) {
                throw IllegalStateException(err)
            }
            val sessionBinder = reply.getBinder(ScrcpyLauncher.KEY_SESSION)
                ?: throw IllegalStateException("Privileged broker returned no scrcpy session binder")
            val session = IScrcpySession.Stub.asInterface(sessionBinder)
                ?: throw IllegalStateException("Invalid scrcpy session interface")

            var videoPfd: ParcelFileDescriptor? = null
            var controlPfd: ParcelFileDescriptor? = null
            var ctrlInDup: ParcelFileDescriptor? = null
            var ctrlOutDup: ParcelFileDescriptor? = null
            var succeeded = false
            try {
                videoPfd = session.takeVideoFd()
                    ?: throw IllegalStateException("Privileged broker returned no video socket")
                if (params.control) {
                    controlPfd = session.takeControlFd()
                        ?: throw IllegalStateException("Privileged broker returned no control socket")
                    ctrlInDup = ParcelFileDescriptor.dup(controlPfd.fileDescriptor)
                    ctrlOutDup = ParcelFileDescriptor.dup(controlPfd.fileDescriptor)
                    closeQuietly(controlPfd)
                    controlPfd = null
                }

                val capturedVideo = videoPfd
                val capturedCtrlIn = ctrlInDup
                val capturedCtrlOut = ctrlOutDup
                val videoStream = ParcelFileDescriptor.AutoCloseInputStream(capturedVideo)
                val ctrlInStream = capturedCtrlIn?.let { ParcelFileDescriptor.AutoCloseInputStream(it) }
                val ctrlOutStream = capturedCtrlOut?.let { ParcelFileDescriptor.AutoCloseOutputStream(it) }
                val closed = AtomicBoolean(false)

                val handle = object : ScrcpyProcessHandle {
                    override val videoInput: InputStream = videoStream
                    override val controlOutput: OutputStream? = ctrlOutStream
                    override val controlInput: InputStream? = ctrlInStream

                    override fun isAlive(): Boolean = try {
                        !closed.get() && session.asBinder().pingBinder() && session.isAlive
                    } catch (_: Throwable) {
                        false
                    }

                    override fun diagnosticOutput(): String? = try {
                        session.diagnosticOutput
                    } catch (_: Throwable) {
                        null
                    }

                    override fun stop() {
                        if (!closed.compareAndSet(false, true)) return
                        shutdownQuietly(capturedVideo)
                        shutdownQuietly(capturedCtrlIn)
                        shutdownQuietly(capturedCtrlOut)
                        closeQuietly(videoStream)
                        closeQuietly(ctrlInStream)
                        closeQuietly(ctrlOutStream)
                        closeQuietly(capturedVideo)
                        closeQuietly(capturedCtrlIn)
                        closeQuietly(capturedCtrlOut)
                        try {
                            session.stop()
                        } catch (_: Throwable) {
                        }
                    }
                }
                succeeded = true
                return handle
            } finally {
                if (!succeeded) {
                    closeQuietly(videoPfd)
                    closeQuietly(controlPfd)
                    closeQuietly(ctrlInDup)
                    closeQuietly(ctrlOutDup)
                    try {
                        session.stop()
                    } catch (_: Throwable) {
                    }
                }
            }
        }

        private fun ensureVerifiedLocalJar(): File = synchronized(jarLock) {
            val dir = File(context.filesDir, "simp-scrcpy")
            if (!dir.exists() && !dir.mkdirs() && !dir.isDirectory) {
                throw IOException("Unable to create private scrcpy directory")
            }
            val target = File(dir, ScrcpyLauncher.SCRCPY_ASSET_NAME)
            if (target.isFile && target.length() == ScrcpyLauncher.SCRCPY_JAR_EXPECTED_BYTES.toLong()) {
                val validExisting = try {
                    target.inputStream().use { ScrcpyLauncher.readAndVerifyServerJar(it) }
                    true
                } catch (_: Throwable) {
                    false
                }
                if (validExisting) return@synchronized target
            }

            val verifiedBytes = context.assets.open(ScrcpyLauncher.SCRCPY_ASSET_NAME).use {
                ScrcpyLauncher.readAndVerifyServerJar(it)
            }
            val tmp = File(dir, "${ScrcpyLauncher.SCRCPY_ASSET_NAME}.tmp")
            FileOutputStream(tmp).use { out ->
                out.write(verifiedBytes)
                out.fd.sync()
            }
            if (!tmp.renameTo(target)) {
                FileOutputStream(target).use { out ->
                    out.write(verifiedBytes)
                    out.fd.sync()
                }
                tmp.delete()
            }
            target
        }

        private fun shutdownQuietly(pfd: ParcelFileDescriptor?) {
            if (pfd == null) return
            try {
                val fd = pfd.fileDescriptor
                if (fd != null && fd.valid()) {
                    Os.shutdown(fd, OsConstants.SHUT_RDWR)
                }
            } catch (_: Throwable) {
            }
        }
    }

    private constructor(context: Context) : this(
        storage = ContextScreenStorage(context),
        backend = AndroidScrcpyBackend(context),
        alertSink = { show ->
            if (show) {
                val text = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    "Set up or start SIMP's uid 2000 privileged broker so live screen streaming can run."
                } else {
                    "Start and authorize external Shizuku 13+ so live screen streaming can run."
                }
                SetupAlerts.show(
                    context,
                    SetupAlerts.Alert(
                        ALERT_KEY,
                        "Enable privileged access",
                        text,
                        "Set up",
                        ScreenSetup.openPrivilegedSetupIntent(context),
                    ),
                )
            } else {
                SetupAlerts.clear(context, ALERT_KEY)
            }
        },
    ) {
        this.appContextForListener = context.applicationContext
    }

    private var appContextForListener: Context? = null
    private val privilegedRuntimeListener = Runnable { onPrivilegedRuntimeChanged() }
    private var listenerRegistered = false

    private val lock = Any()
    private val sessions = LinkedHashMap<String, SessionRunner>()

    @Volatile
    private var host: GatewayRuntime? = null

    @Volatile
    private var running = false

    @Volatile
    private var granted = false

    fun start(host: GatewayRuntime) {
        this.host = host
        onStarted()
    }

    internal fun onStarted() {
        synchronized(lock) {
            running = true
        }
        val ctx = appContextForListener
        if (ctx != null && !listenerRegistered) {
            listenerRegistered = true
            try {
                PrivilegedRuntime.get(ctx).addListener(privilegedRuntimeListener)
            } catch (_: Throwable) {
            }
        }
        if (enabled()) {
            try {
                backend.ensureBrokerStarted()
            } catch (_: Throwable) {
            }
        }
        refreshAlert()
    }

    internal fun onPrivilegedRuntimeChanged() {
        val privReady = try {
            backend.isPrivilegedReady()
        } catch (_: Throwable) {
            false
        }
        if (!privReady) {
            val detached = detachAllSessions()
            if (detached.isNotEmpty()) {
                controlExecutor.execute {
                    teardownRunners(
                        runners = detached,
                        state = "failed",
                        reason = "Privileged broker disconnected",
                        wsCloseCode = 1011,
                        wsCloseReason = "Privileged broker disconnected",
                        emitEvents = true,
                    )
                }
            }
        }
        refreshAlert()
    }

    fun enabled(): Boolean = storage.isEnabled()

    fun setEnabled(value: Boolean) {
        storage.setEnabled(value)
        if (!value) {
            stopAllSessions(
                state = "ended",
                reason = "Screen streaming disabled locally",
                wsCloseCode = 1000,
                wsCloseReason = "Screen streaming disabled locally",
                emitEvents = true,
            )
        } else {
            try {
                backend.ensureBrokerStarted()
            } catch (_: Throwable) {
            }
        }
        refreshAlert()
    }

    fun grants(granted: Boolean) {
        val revoked: Boolean
        synchronized(lock) {
            revoked = this.granted && !granted
            this.granted = granted
        }
        if (!granted || revoked) {
            stopAllSessions(
                state = "ended",
                reason = "screen scope revoked",
                wsCloseCode = 1000,
                wsCloseReason = "Screen grant revoked",
                emitEvents = false,
            )
        }
        refreshAlert()
    }

    fun hasServerGrant(): Boolean = host?.hasGrant("screen") ?: granted

    internal fun activeSessionIds(): List<String> = synchronized(lock) {
        ArrayList(sessions.keys)
    }

    fun refreshAlert() {
        val show: Boolean
        synchronized(lock) {
            val privReady = try {
                backend.isPrivilegedReady()
            } catch (_: Throwable) {
                false
            }
            show = running && granted && enabled() && !privReady
        }
        try {
            alertSink(show)
        } catch (_: Throwable) {
        }
    }

    fun health(): JsonObject {
        val isEnabled = enabled()
        val privReady = try {
            backend.isPrivilegedReady()
        } catch (_: Throwable) {
            false
        }
        val activeIds: List<String> = synchronized(lock) {
            ArrayList(sessions.keys)
        }
        val isStreaming = isEnabled && privReady && activeIds.isNotEmpty()
        val primarySessionId = if (isStreaming) activeIds.last() else null
        val status = when {
            !isEnabled -> "disabled"
            isStreaming -> "streaming"
            !privReady -> "privilege_unavailable"
            else -> "ready"
        }
        return JsonObject().apply {
            addProperty("enabled", isEnabled)
            addProperty("privilegedReady", privReady)
            addProperty("streaming", isStreaming)
            if (primarySessionId != null) {
                addProperty("activeSessionId", primarySessionId)
            } else {
                add("activeSessionId", JsonNull.INSTANCE)
            }
            addProperty("activeSessions", if (isStreaming) activeIds.size else 0)
            addProperty("apiLevel", apiLevelProvider())
            addProperty("status", status)
        }
    }

    fun execute(type: String, params: JsonObject): JsonObject {
        val latch = CountDownLatch(1)
        var okResult: JsonObject? = null
        var errMessage: String? = null
        executeAsync(
            type,
            params,
            object : CapabilityProvider.ResultCallback {
                override fun succeeded(result: JsonObject) {
                    okResult = result
                    latch.countDown()
                }

                override fun failed(error: String) {
                    errMessage = error
                    latch.countDown()
                }
            },
        )
        if (!latch.await(startupTimeoutMs + 3_000L, TimeUnit.MILLISECONDS)) {
            throw IllegalStateException("Timed out executing $type")
        }
        errMessage?.let { throw IllegalStateException(it) }
        return requireNotNull(okResult) { "$type produced no result" }
    }

    fun executeAsync(
        type: String,
        params: JsonObject,
        callback: CapabilityProvider.ResultCallback,
    ) {
        val once = OnceCallback(callback)
        try {
            when (type) {
                "screen.start" -> handleStart(ScreenValidation.parseStart(params), once)
                "screen.stop" -> handleStop(ScreenValidation.parseStop(params), once)
                else -> once.failed("Unsupported screen command: $type")
            }
        } catch (t: Throwable) {
            once.failed(t.message ?: t.javaClass.simpleName)
        }
    }

    fun stop() {
        synchronized(lock) {
            running = false
            granted = false
        }
        val ctx = appContextForListener
        if (ctx != null && listenerRegistered) {
            listenerRegistered = false
            try {
                PrivilegedRuntime.get(ctx).removeListener(privilegedRuntimeListener)
            } catch (_: Throwable) {
            }
        }
        stopAllSessions(
            state = "ended",
            reason = "Gateway stopped",
            wsCloseCode = 1000,
            wsCloseReason = "Gateway stopped",
            emitEvents = false,
        )
        refreshAlert()
    }

    private fun handleStart(params: ScreenStartParams, callback: OnceCallback) {
        val runner: SessionRunner
        synchronized(lock) {
            if (!running) {
                callback.failed("Screen provider has not started")
                return
            }
            if (!granted) {
                callback.failed("Device does not have server screen grant")
                return
            }
            if (!enabled()) {
                callback.failed("Live screen streaming is disabled locally on the phone")
                return
            }
            if (!backend.isPrivilegedReady()) {
                try {
                    backend.ensureBrokerStarted()
                } catch (_: Throwable) {
                }
                refreshAlert()
                callback.failed("Privileged broker (uid 2000) is not connected")
                return
            }
            if (sessions.containsKey(params.sessionId)) {
                callback.failed("Screen session ${params.sessionId} is already active")
                return
            }
            if (sessions.size >= MAX_CONCURRENT_SESSIONS) {
                callback.failed("Maximum concurrent screen sessions ($MAX_CONCURRENT_SESSIONS) reached")
                return
            }
            runner = SessionRunner(params, callback)
            sessions[params.sessionId] = runner
        }

        val timeoutFuture = timerExecutor.schedule({
            runner.onStartupTimedOut()
        }, startupTimeoutMs, TimeUnit.MILLISECONDS)
        runner.attachStartupTimeout(timeoutFuture)

        Thread({
            runner.runStartup()
        }, "simp-screen-start-${params.sessionId}").apply {
            isDaemon = true
            start()
        }
    }

    private fun handleStop(params: ScreenStopParams, callback: OnceCallback) {
        controlExecutor.execute {
            val existing: SessionRunner? = synchronized(lock) {
                sessions.remove(params.sessionId)
            }
            if (existing != null) {
                existing.teardown(
                    state = "ended",
                    reason = "Stopped by screen.stop",
                    wsCloseCode = 1000,
                    wsCloseReason = "Screen session ended",
                    emitEvent = true,
                )
                existing.awaitTeardownComplete()
            }
            callback.succeeded(
                JsonObject().apply {
                    addProperty("sessionId", params.sessionId)
                    addProperty("stopped", existing != null)
                },
            )
        }
    }

    private fun detachAllSessions(): List<SessionRunner> = synchronized(lock) {
        val active = ArrayList(sessions.values)
        sessions.clear()
        active
    }

    private fun stopAllSessions(
        state: String,
        reason: String,
        wsCloseCode: Int?,
        wsCloseReason: String?,
        emitEvents: Boolean,
    ) {
        teardownRunners(
            runners = detachAllSessions(),
            state = state,
            reason = reason,
            wsCloseCode = wsCloseCode,
            wsCloseReason = wsCloseReason,
            emitEvents = emitEvents,
        )
    }

    private fun teardownRunners(
        runners: List<SessionRunner>,
        state: String,
        reason: String,
        wsCloseCode: Int?,
        wsCloseReason: String?,
        emitEvents: Boolean,
    ) {
        for (runner in runners) {
            runner.teardown(
                state = state,
                reason = reason,
                wsCloseCode = wsCloseCode,
                wsCloseReason = wsCloseReason,
                emitEvent = emitEvents,
            )
        }
    }

    private fun resolveWsFactory(): ScreenWebSocketFactory {
        wsFactoryOverride?.let { return it }
        val currentHost = host ?: throw IllegalStateException("Gateway host is unavailable")
        return ScreenWebSocketFactory { sessionId, listener ->
            val deviceId = currentHost.deviceId()
            val apiKey = currentHost.apiKey()
            if (deviceId.isEmpty() || apiKey.isEmpty()) {
                throw IllegalStateException("Device credentials unavailable")
            }
            val request = Request.Builder()
                .url(currentHost.endpoint("devices/$deviceId/screen/$sessionId"))
                .header("x-api-key", apiKey)
                .build()
            val wsRef = AtomicReference<WebSocket>()
            val wrapper = object : ScreenWebSocket {
                override fun queueSize(): Long = wsRef.get()?.queueSize() ?: 0L
                override fun sendBinary(bytes: ByteArray, offset: Int, length: Int): Boolean =
                    wsRef.get()?.send(bytes.toByteString(offset, length)) ?: false
                override fun close(code: Int, reason: String): Boolean =
                    wsRef.get()?.close(code, reason) ?: false
                override fun cancel() {
                    wsRef.get()?.cancel()
                }
            }
            val okWs = currentHost.http().newWebSocket(
                request,
                object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        wsRef.set(webSocket)
                        listener.onOpen(wrapper)
                    }

                    override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                        wsRef.compareAndSet(null, webSocket)
                        listener.onBinaryMessage(wrapper, bytes.toByteArray())
                    }

                    override fun onMessage(webSocket: WebSocket, text: String) {
                        wsRef.compareAndSet(null, webSocket)
                        listener.onTextMessage(wrapper, text)
                    }

                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                        wsRef.set(webSocket)
                        listener.onClosing(wrapper, code, reason)
                    }

                    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                        wsRef.compareAndSet(null, webSocket)
                        listener.onClosed(wrapper, code, reason)
                    }

                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                        wsRef.set(webSocket)
                        val statusSuffix = response?.let { " (HTTP ${it.code})" }.orEmpty()
                        val msg = (t.message ?: t.javaClass.simpleName) + statusSuffix
                        listener.onFailure(wrapper, msg)
                    }
                },
            )
            wsRef.compareAndSet(null, okWs)
            wrapper
        }
    }

    private fun emitSessionEvent(
        sessionId: String,
        state: String,
        codec: String?,
        width: Int?,
        height: Int?,
        control: Boolean?,
        reason: String?,
    ) {
        val shouldSend = synchronized(lock) { running && granted }
        if (!shouldSend) return
        val payload = try {
            ScreenValidation.buildSessionEventData(
                sessionId = sessionId,
                state = state,
                codec = codec,
                width = width,
                height = height,
                control = control,
                reason = reason,
            )
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to build screen.session event", t)
            return
        }
        val sink = eventSinkOverride
        if (sink != null) {
            sink("screen.session", payload)
        } else {
            host?.event("screen.session", payload)
        }
    }

    private class OnceCallback(private val delegate: CapabilityProvider.ResultCallback) {
        private val done = AtomicBoolean(false)

        fun succeeded(result: JsonObject) {
            if (done.compareAndSet(false, true)) {
                delegate.succeeded(result)
            }
        }

        fun failed(error: String) {
            if (done.compareAndSet(false, true)) {
                delegate.failed(error)
            }
        }
    }

    private inner class SessionRunner(
        val params: ScreenStartParams,
        private val startCallback: OnceCallback,
    ) {
        private val runnerLock = Any()
        private val wsSendLock = Object()
        private val terminated = AtomicBoolean(false)
        private val teardownComplete = CountDownLatch(1)
        private val pumpsStarted = AtomicBoolean(false)
        private val headerSniffer = ScrcpyHeaderSniffer()
        private val controlQueue = LinkedBlockingQueue<ByteArray>()
        private val queuedControlBytes = AtomicInteger(0)
        private val workerThreads = ArrayList<Thread>(3)

        private var startupTimeout: ScheduledFuture<*>? = null
        private var processHandle: ScrcpyProcessHandle? = null
        private var webSocket: ScreenWebSocket? = null
        private var activated = false
        private var negotiatedCodec: String = params.codec
        private var negotiatedWidth: Int? = null
        private var negotiatedHeight: Int? = null

        fun awaitTeardownComplete(timeoutMs: Long = 2_000L) {
            try {
                teardownComplete.await(timeoutMs, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }

        fun attachStartupTimeout(future: ScheduledFuture<*>) {
            var cancelNow = false
            synchronized(runnerLock) {
                if (terminated.get() || activated) {
                    cancelNow = true
                } else {
                    startupTimeout = future
                }
            }
            if (cancelNow) {
                future.cancel(false)
            }
        }

        fun onStartupTimedOut() {
            val stillStarting = synchronized(runnerLock) { !terminated.get() && !activated }
            if (!stillStarting) return
            val diag = try {
                processHandle?.diagnosticOutput()
            } catch (_: Throwable) {
                null
            }
            val reason = ScreenValidation.sanitizeReason(diag)
                ?: "Timed out waiting for scrcpy video encoder startup"
            teardown(
                state = "failed",
                reason = reason,
                wsCloseCode = 1011,
                wsCloseReason = "Screen startup timed out",
                emitEvent = true,
            )
        }

        fun runStartup() {
            if (terminated.get()) return
            val proc: ScrcpyProcessHandle = try {
                backend.launch(params)
            } catch (t: Throwable) {
                val msg = ScreenValidation.sanitizeReason(t.message)
                    ?: "Failed to start scrcpy-server (${t.javaClass.simpleName})"
                teardown(
                    state = "failed",
                    reason = msg,
                    wsCloseCode = null,
                    wsCloseReason = null,
                    emitEvent = true,
                )
                return
            }

            var stopImmediately = false
            synchronized(runnerLock) {
                if (terminated.get()) {
                    stopImmediately = true
                } else {
                    processHandle = proc
                }
            }
            if (stopImmediately) {
                try {
                    proc.stop()
                } catch (_: Throwable) {
                }
                return
            }

            val ws: ScreenWebSocket = try {
                resolveWsFactory().connect(
                    params.sessionId,
                    object : ScreenWebSocketListener {
                        override fun onOpen(ws: ScreenWebSocket) {
                            startStreamPumps(proc, ws)
                        }

                        override fun onBinaryMessage(ws: ScreenWebSocket, bytes: ByteArray) {
                            handleInboundBinary(bytes)
                        }

                        override fun onTextMessage(ws: ScreenWebSocket, text: String) {
                            teardown(
                                state = "failed",
                                reason = "Text WebSocket frames are not permitted on screen stream",
                                wsCloseCode = 1008,
                                wsCloseReason = "Binary frames required",
                                emitEvent = true,
                            )
                        }

                        override fun onClosing(ws: ScreenWebSocket, code: Int, reason: String) {
                            try {
                                ws.close(code, reason)
                            } catch (_: Throwable) {
                            }
                            onPeerSocketClosed(code, reason)
                        }

                        override fun onClosed(ws: ScreenWebSocket, code: Int, reason: String) {
                            onPeerSocketClosed(code, reason)
                        }

                        override fun onFailure(ws: ScreenWebSocket, error: String) {
                            teardown(
                                state = "failed",
                                reason = ScreenValidation.sanitizeReason(error) ?: "Screen WebSocket failed",
                                wsCloseCode = null,
                                wsCloseReason = null,
                                emitEvent = true,
                            )
                        }
                    },
                )
            } catch (t: Throwable) {
                val msg = ScreenValidation.sanitizeReason(t.message)
                    ?: "Failed to open screen WebSocket (${t.javaClass.simpleName})"
                teardown(
                    state = "failed",
                    reason = msg,
                    wsCloseCode = null,
                    wsCloseReason = null,
                    emitEvent = true,
                )
                return
            }

            var cancelImmediately = false
            synchronized(runnerLock) {
                if (terminated.get()) {
                    cancelImmediately = true
                } else {
                    webSocket = ws
                }
            }
            if (cancelImmediately) {
                try {
                    ws.cancel()
                } catch (_: Throwable) {
                }
            }
        }

        private fun onPeerSocketClosed(code: Int, reason: String) {
            val clean = ScreenValidation.sanitizeReason(reason)
            if (code == 1000) {
                teardown(
                    state = "ended",
                    reason = clean,
                    wsCloseCode = null,
                    wsCloseReason = null,
                    emitEvent = true,
                    unactivatedStateOverride = "failed",
                    unactivatedReasonOverride = clean ?: "Screen WebSocket closed ($code)",
                )
            } else {
                teardown(
                    state = "failed",
                    reason = clean ?: "Screen WebSocket closed ($code)",
                    wsCloseCode = null,
                    wsCloseReason = null,
                    emitEvent = true,
                )
            }
        }

        private fun handleInboundBinary(bytes: ByteArray) {
            if (terminated.get()) return
            when (val classified = ScreenFraming.classifyInboundBinaryFrame(bytes, params.control)) {
                is ScreenFraming.InboundFrameResult.IgnoredControlWhenDisabled -> return
                is ScreenFraming.InboundFrameResult.ProtocolViolation -> {
                    teardown(
                        state = "failed",
                        reason = classified.reason,
                        wsCloseCode = classified.closeCode,
                        wsCloseReason = classified.reason,
                        emitEvent = true,
                    )
                }
                is ScreenFraming.InboundFrameResult.ControlPayload -> {
                    val payload = classified.payload
                    val nextTotal = queuedControlBytes.addAndGet(payload.size)
                    if (nextTotal > ScreenFraming.MAX_PENDING_CONTROL_BYTES) {
                        queuedControlBytes.addAndGet(-payload.size)
                        teardown(
                            state = "failed",
                            reason = "Inbound control queue exceeded 512 KiB",
                            wsCloseCode = 1008,
                            wsCloseReason = "Control backpressure exceeded",
                            emitEvent = true,
                        )
                        return
                    }
                    controlQueue.offer(payload)
                }
            }
        }

        private fun startStreamPumps(proc: ScrcpyProcessHandle, ws: ScreenWebSocket) {
            if (terminated.get() || !pumpsStarted.compareAndSet(false, true)) return

            val videoThread = Thread({
                pumpVideo(proc, ws)
            }, "simp-screen-video-${params.sessionId}").apply { isDaemon = true }

            val threadsToStart = ArrayList<Thread>(3)
            threadsToStart.add(videoThread)

            if (params.control && proc.controlOutput != null) {
                val ctrlOutStream = proc.controlOutput!!
                val ctrlWriteThread = Thread({
                    pumpControlInbound(ctrlOutStream)
                }, "simp-screen-ctrl-in-${params.sessionId}").apply { isDaemon = true }
                threadsToStart.add(ctrlWriteThread)
            }

            if (params.control && proc.controlInput != null) {
                val ctrlInStream = proc.controlInput!!
                val ctrlReadThread = Thread({
                    pumpDeviceMessagesOutbound(ctrlInStream, ws)
                }, "simp-screen-ctrl-out-${params.sessionId}").apply { isDaemon = true }
                threadsToStart.add(ctrlReadThread)
            }

            synchronized(runnerLock) {
                if (terminated.get()) return
                workerThreads.addAll(threadsToStart)
            }
            for (t in threadsToStart) {
                t.start()
            }
        }

        private fun pumpVideo(proc: ScrcpyProcessHandle, ws: ScreenWebSocket) {
            val rawBuf = ByteArray(ScreenFraming.MAX_VIDEO_CHUNK_BYTES)
            val passThroughFrame = ByteArray(1 + ScreenFraming.MAX_VIDEO_CHUNK_BYTES).also {
                it[0] = ScreenFraming.TAG_VIDEO
            }
            try {
                val input = proc.videoInput
                while (!terminated.get()) {
                    val n = input.read(rawBuf)
                    if (n < 0) {
                        break
                    }
                    if (n == 0) continue

                    when (val res = headerSniffer.push(rawBuf, 0, n)) {
                        is ScrcpyHeaderSniffer.PushResult.NeedMore -> continue
                        is ScrcpyHeaderSniffer.PushResult.HeaderCompleted -> {
                            val header = res.header
                            val frames = ScreenFraming.splitAndWrapVideoFrames(res.intactStreamPrefix)
                            for (frame in frames) {
                                if (!awaitCapacityAndSend(ws, frame, 0, frame.size)) {
                                    return
                                }
                            }
                            val timeoutToCancel: ScheduledFuture<*>?
                            synchronized(runnerLock) {
                                if (terminated.get()) return
                                activated = true
                                negotiatedCodec = header.codec
                                negotiatedWidth = header.width
                                negotiatedHeight = header.height
                                timeoutToCancel = startupTimeout
                                startupTimeout = null

                                emitSessionEvent(
                                    sessionId = params.sessionId,
                                    state = "active",
                                    codec = header.codec,
                                    width = header.width,
                                    height = header.height,
                                    control = params.control,
                                    reason = null,
                                )
                                startCallback.succeeded(
                                    JsonObject().apply {
                                        addProperty("sessionId", params.sessionId)
                                        addProperty("codec", header.codec)
                                        addProperty("width", header.width)
                                        addProperty("height", header.height)
                                        addProperty("control", params.control)
                                    },
                                )
                            }
                            timeoutToCancel?.cancel(false)
                        }
                        is ScrcpyHeaderSniffer.PushResult.PassThrough -> {
                            System.arraycopy(rawBuf, res.offset, passThroughFrame, 1, res.length)
                            if (!awaitCapacityAndSend(ws, passThroughFrame, 0, 1 + res.length)) {
                                return
                            }
                        }
                    }
                }

                if (!terminated.get()) {
                    val diag = ScreenValidation.sanitizeReason(proc.diagnosticOutput())
                    val wasActive = synchronized(runnerLock) { activated }
                    val reason = diag ?: if (!wasActive) {
                        "scrcpy-server exited before video header (${headerSniffer.bytesCollected()}/${ScreenFraming.STREAM_HEADER_BYTES} bytes)"
                    } else {
                        "scrcpy-server video stream ended unexpectedly"
                    }
                    teardown(
                        state = "failed",
                        reason = reason,
                        wsCloseCode = 1011,
                        wsCloseReason = "Screen encoder exited",
                        emitEvent = true,
                    )
                }
            } catch (t: Throwable) {
                if (!terminated.get()) {
                    val diag = ScreenValidation.sanitizeReason(proc.diagnosticOutput())
                    val reason = diag
                        ?: ScreenValidation.sanitizeReason(t.message)
                        ?: "Video stream error (${t.javaClass.simpleName})"
                    teardown(
                        state = "failed",
                        reason = reason,
                        wsCloseCode = 1011,
                        wsCloseReason = "Video stream failed",
                        emitEvent = true,
                    )
                }
            }
        }

        private fun awaitCapacityAndSend(
            ws: ScreenWebSocket,
            frame: ByteArray,
            offset: Int,
            length: Int,
        ): Boolean {
            var failReason: String? = null
            var failCloseReason: String? = null
            var failCloseCode: Int? = null

            synchronized(wsSendLock) {
                if (terminated.get()) return false

                var queueBytes = ws.queueSize()
                if (queueBytes >= ScreenFraming.HARD_WS_BACKPRESSURE_BYTES ||
                    queueBytes + length > ScreenFraming.HARD_WS_BACKPRESSURE_BYTES
                ) {
                    failReason = "Screen WebSocket send buffer exceeded 4 MiB"
                    failCloseCode = 1008
                    failCloseReason = "Backpressure limit exceeded"
                } else if (queueBytes >= ScreenFraming.SOFT_WS_BACKPRESSURE_BYTES) {
                    val stallTimeoutNanos = TimeUnit.MILLISECONDS.toNanos(wsStallTimeoutMs.coerceAtLeast(1L))
                    val deadlineNanos = System.nanoTime() + stallTimeoutNanos
                    while (!terminated.get() && queueBytes >= ScreenFraming.SOFT_WS_BACKPRESSURE_BYTES) {
                        if (queueBytes >= ScreenFraming.HARD_WS_BACKPRESSURE_BYTES ||
                            queueBytes + length > ScreenFraming.HARD_WS_BACKPRESSURE_BYTES
                        ) {
                            failReason = "Screen WebSocket send buffer exceeded 4 MiB"
                            failCloseCode = 1008
                            failCloseReason = "Backpressure limit exceeded"
                            break
                        }
                        val remainingNanos = deadlineNanos - System.nanoTime()
                        if (remainingNanos <= 0L) {
                            failReason =
                                "Screen WebSocket send buffer stalled above 1 MiB for ${wsStallTimeoutMs}ms"
                            failCloseCode = 1008
                            failCloseReason = "Backpressure stall timeout"
                            break
                        }
                        val waitMs = (remainingNanos / 1_000_000L).coerceIn(1L, 10L)
                        try {
                            wsSendLock.wait(waitMs)
                        } catch (_: InterruptedException) {
                            Thread.currentThread().interrupt()
                            return false
                        }
                        queueBytes = ws.queueSize()
                    }
                    if (terminated.get()) return false
                    if (failReason == null &&
                        (queueBytes >= ScreenFraming.HARD_WS_BACKPRESSURE_BYTES ||
                            queueBytes + length > ScreenFraming.HARD_WS_BACKPRESSURE_BYTES)
                    ) {
                        failReason = "Screen WebSocket send buffer exceeded 4 MiB"
                        failCloseCode = 1008
                        failCloseReason = "Backpressure limit exceeded"
                    }
                }

                if (failReason == null) {
                    if (!ws.sendBinary(frame, offset, length)) {
                        failReason = "Screen WebSocket closed while sending frame"
                        failCloseCode = null
                        failCloseReason = null
                    } else {
                        return true
                    }
                }
            }

            if (!terminated.get() && failReason != null) {
                teardown(
                    state = "failed",
                    reason = failReason,
                    wsCloseCode = failCloseCode,
                    wsCloseReason = failCloseReason,
                    emitEvent = true,
                )
            }
            return false
        }

        private fun pumpControlInbound(out: OutputStream) {
            try {
                while (!terminated.get()) {
                    val msg = controlQueue.take()
                    if (msg === CONTROL_POISON_PILL || msg.isEmpty()) {
                        break
                    }
                    queuedControlBytes.addAndGet(-msg.size)
                    out.write(msg)
                    out.flush()
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            } catch (t: Throwable) {
                if (!terminated.get()) {
                    teardown(
                        state = "failed",
                        reason = ScreenValidation.sanitizeReason(t.message) ?: "Control channel write failed",
                        wsCloseCode = 1011,
                        wsCloseReason = "Control channel failed",
                        emitEvent = true,
                    )
                }
            }
        }

        private fun pumpDeviceMessagesOutbound(input: InputStream, ws: ScreenWebSocket) {
            val framed = ByteArray(1 + ScreenFraming.MAX_DEVICE_MSG_CHUNK_BYTES).also {
                it[0] = ScreenFraming.TAG_CONTROL
            }
            try {
                while (!terminated.get()) {
                    val n = input.read(framed, 1, ScreenFraming.MAX_DEVICE_MSG_CHUNK_BYTES)
                    if (n < 0) break
                    if (n == 0) continue
                    if (!awaitCapacityAndSend(ws, framed, 0, 1 + n)) {
                        return
                    }
                }
            } catch (_: Throwable) {
                // If scrcpy-server exited, pumpVideo handles diagnostic reporting & teardown.
            }
        }

        fun teardown(
            state: String,
            reason: String?,
            wsCloseCode: Int?,
            wsCloseReason: String?,
            emitEvent: Boolean,
            unactivatedStateOverride: String? = null,
            unactivatedReasonOverride: String? = null,
        ) {
            val proc: ScrcpyProcessHandle?
            val ws: ScreenWebSocket?
            val timeout: ScheduledFuture<*>?
            val threads: List<Thread>
            val wasActive: Boolean
            val codecSnap: String
            val widthSnap: Int?
            val heightSnap: Int?

            synchronized(runnerLock) {
                if (!terminated.compareAndSet(false, true)) return
                proc = processHandle
                processHandle = null
                ws = webSocket
                webSocket = null
                timeout = startupTimeout
                startupTimeout = null
                wasActive = activated
                codecSnap = negotiatedCodec
                widthSnap = negotiatedWidth
                heightSnap = negotiatedHeight
                threads = ArrayList(workerThreads)
                workerThreads.clear()
            }

            try {
                timeout?.cancel(false)
                controlQueue.clear()
                queuedControlBytes.set(0)
                controlQueue.offer(CONTROL_POISON_PILL)
                synchronized(wsSendLock) {
                    wsSendLock.notifyAll()
                }

                if (ws != null) {
                    try {
                        if (wsCloseCode != null) {
                            if (!ws.close(wsCloseCode, wsCloseReason ?: "")) {
                                ws.cancel()
                            }
                        }
                    } catch (_: Throwable) {
                        try {
                            ws.cancel()
                        } catch (_: Throwable) {
                        }
                    }
                }

                try {
                    proc?.stop()
                } catch (_: Throwable) {
                }

                val current = Thread.currentThread()
                for (t in threads) {
                    if (t !== current) {
                        t.interrupt()
                    }
                }

                val effectiveState = if (!wasActive && unactivatedStateOverride != null) {
                    unactivatedStateOverride
                } else {
                    state
                }
                val effectiveReason = if (!wasActive && unactivatedReasonOverride != null) {
                    unactivatedReasonOverride
                } else {
                    reason
                }
                val failMsg = ScreenValidation.sanitizeReason(effectiveReason)
                    ?: "Screen session $effectiveState"

                synchronized(runnerLock) {
                    if (emitEvent && (wasActive || effectiveState == "failed")) {
                        emitSessionEvent(
                            sessionId = params.sessionId,
                            state = effectiveState,
                            codec = codecSnap,
                            width = widthSnap,
                            height = heightSnap,
                            control = params.control,
                            reason = effectiveReason,
                        )
                    }
                    if (!wasActive) {
                        startCallback.failed(failMsg)
                    }
                }
            } finally {
                synchronized(lock) {
                    if (sessions[params.sessionId] === this) {
                        sessions.remove(params.sessionId)
                    }
                }
                teardownComplete.countDown()
            }
        }
    }
}

private fun closeQuietly(closeable: Closeable?) {
    if (closeable == null) return
    try {
        closeable.close()
    } catch (_: Throwable) {
    }
}
