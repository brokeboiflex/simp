package com.anytech.simp.providers.data

import android.os.ParcelFileDescriptor
import android.util.Log
import com.anytech.simp.core.CommandVerifier
import com.anytech.simp.privileged.IPrivilegedBroker
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okio.BufferedSink
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean

internal data class InstalledApkOutcome(
    val packageName: String,
    val versionName: String?,
    val versionCode: Long?,
    val bytes: Long,
)

internal fun interface ApkStreamInstaller {
    fun installFromStream(
        httpInput: InputStream,
        declaredLength: Long,
        allowDowngrade: Boolean,
        grantRuntimePermissions: Boolean,
        onAbortHttp: () -> Unit,
        isAborted: () -> Boolean,
    ): InstalledApkOutcome
}

/**
 * Abstraction over Android's `ParcelFileDescriptor.createReliablePipe()` pair so writer-side
 * `closeWithError(...)` vs clean `close()` ordering and cross-thread cancellation synchronization
 * are enforced identically in production and host JVM unit tests.
 */
internal interface ReliableApkPipe {
    @Throws(IOException::class)
    fun writeChunk(buf: ByteArray, off: Int, len: Int)

    @Throws(IOException::class)
    fun finishWriterCleanly()

    fun failWriter(reason: String)

    fun invokeBroker(allowDowngrade: Boolean, grantRuntimePermissions: Boolean): String

    fun closeReaderQuietly()
}

/**
 * Paired binary HTTP stream transfer client for `/devices/{id}/streams/{streamId}`
 * (`data.files.pull`, `data.files.push`, and `data.apps.install`).
 *
 * Uses single-attempt HTTP connections (`retryOnConnectionFailure(false)` + `Connection: close`),
 * 64 KiB chunked streaming with incremental SHA-256 hashing, atomic sibling-file staging for
 * `overwrite` and `create_new`, pipe-drained `DataFileNode.truncate(initialSize)` rollback for
 * `append` across both local and privileged (`IPrivilegedBroker.truncateFile`) filesystems, and
 * instant cooperative `Call.cancel()` + reliable-pipe `closeWithError(...)` abort when `data`
 * grant or local consent is revoked or the gateway stops.
 */
internal class DataStreamClient(
    baseHttpClient: OkHttpClient,
    private val securityGuard: DataSecurityGuard,
    private val fsProvider: () -> DataFileSystem,
    private val endpointResolver: (String) -> String,
    private val deviceIdProvider: () -> String,
    private val apiKeyProvider: () -> String,
    private val activePermissionCheck: () -> Boolean,
    private val brokerProvider: () -> IPrivilegedBroker?,
    private val apkInstallerOverride: ApkStreamInstaller? = null,
    private val reliablePipeFactoryOverride: (() -> ReliableApkPipe)? = null,
) {
    companion object {
        private const val TAG = "SIMP-DataStream"
        private const val CHUNK_BYTES = 65_536 // 64 KiB
        private const val APPEND_PIPE_DRAIN_TIMEOUT_MS = 1_500L
        private const val APPEND_PARTIAL_WRITE_SETTLE_TIMEOUT_MS = 500L
        private val OCTET_STREAM = "application/octet-stream".toMediaType()

        internal fun pumpApkStreamOverReliablePipe(
            pool: ExecutorService,
            pipe: ReliableApkPipe,
            httpInput: InputStream,
            declaredLength: Long,
            allowDowngrade: Boolean,
            grantRuntimePermissions: Boolean,
            onAbortHttp: () -> Unit,
            isAborted: () -> Boolean,
            registerAbortHook: (((() -> Unit)?) -> Unit)? = null,
        ): InstalledApkOutcome {
            val pumpFinished = AtomicBoolean(false)
            try {
                registerAbortHook?.invoke {
                    pipe.failWriter("APK installation aborted due to scope/consent revocation")
                }

                val brokerFuture = try {
                    pool.submit(
                        Callable<String> {
                            try {
                                pipe.invokeBroker(allowDowngrade, grantRuntimePermissions)
                            } finally {
                                pipe.closeReaderQuietly()
                                // If the broker exited early while the HTTP pump is still writing, cancel
                                // HTTP and signal an error on the writer FD rather than closing cleanly.
                                if (!pumpFinished.get()) {
                                    onAbortHttp()
                                    pipe.failWriter("PrivilegedBroker closed APK stream early")
                                }
                            }
                        }
                    )
                } catch (submitErr: Throwable) {
                    onAbortHttp()
                    pipe.failWriter(submitErr.message ?: submitErr.javaClass.simpleName)
                    pipe.closeReaderQuietly()
                    throw submitErr
                }

                var streamedBytes = 0L
                var pumpException: Throwable? = null
                try {
                    val buf = ByteArray(CHUNK_BYTES)
                    while (true) {
                        if (isAborted()) {
                            throw IOException("APK installation aborted due to scope/consent revocation")
                        }
                        val n = httpInput.read(buf)
                        if (n < 0) break
                        if (n == 0) continue
                        if (isAborted()) {
                            throw IOException("APK installation aborted due to scope/consent revocation")
                        }
                        streamedBytes += n
                        if (streamedBytes > DataValidation.MAX_STREAM_BYTES) {
                            throw IOException("APK stream exceeds 512 MiB limit")
                        }
                        pipe.writeChunk(buf, 0, n)
                    }
                    if (isAborted()) {
                        throw IOException("APK installation aborted due to scope/consent revocation")
                    }
                    if (streamedBytes == 0L) {
                        throw IOException("APK stream was empty")
                    }
                    if (declaredLength >= 0L && streamedBytes != declaredLength) {
                        throw IOException(
                            "Truncated APK stream: expected $declaredLength bytes, received $streamedBytes bytes"
                        )
                    }
                    // Flush and close cleanly (Status.OK) ONLY when the entire HTTP stream completed
                    // without exception, truncation, or revocation.
                    pipe.finishWriterCleanly()
                } catch (t: Throwable) {
                    pumpException = t
                    pipe.failWriter(t.message ?: t.javaClass.simpleName)
                } finally {
                    pumpFinished.set(true)
                    registerAbortHook?.invoke(null)
                }

                val rawReply: String = try {
                    brokerFuture.get(105, TimeUnit.SECONDS)
                } catch (te: TimeoutException) {
                    brokerFuture.cancel(true)
                    onAbortHttp()
                    pipe.failWriter("Timed out waiting for PrivilegedBroker APK installation")
                    throw IOException("Timed out waiting for PrivilegedBroker APK installation")
                } catch (ee: java.util.concurrent.ExecutionException) {
                    val cause = ee.cause ?: ee
                    if (cause is SecurityException) throw cause
                    if (cause is RuntimeException) throw cause
                    throw IOException(cause.message ?: "PrivilegedBroker APK installation failed", cause)
                }

                val parsed = try {
                    JsonParser.parseString(rawReply).asJsonObject
                } catch (t: Throwable) {
                    throw IOException("Malformed response from PrivilegedBroker.installPackageStream")
                }
                val status = parsed.get("status")?.takeIf { it.isJsonPrimitive }?.asString
                if (status != "installed") {
                    val brokerErr = parsed.get("error")?.takeIf { it.isJsonPrimitive }?.asString
                        ?: "Package installation failed"
                    if (pumpException != null && brokerErr.contains("Truncated", ignoreCase = true)) {
                        throw IOException(pumpException.message ?: brokerErr, pumpException)
                    }
                    throw IllegalStateException(brokerErr)
                }
                if (pumpException != null) {
                    throw IOException(pumpException.message ?: "APK stream failed", pumpException)
                }

                val pkg = parsed.get("packageName")?.takeIf { it.isJsonPrimitive }?.asString
                    ?: throw IOException("PrivilegedBroker returned no installed packageName")
                val verName = parsed.get("versionName")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
                val verCode = parsed.get("versionCode")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asLong
                val bytes = parsed.get("bytes")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asLong
                    ?: streamedBytes

                return InstalledApkOutcome(
                    packageName = pkg,
                    versionName = verName,
                    versionCode = verCode,
                    bytes = bytes,
                )
            } finally {
                pumpFinished.set(true)
                try {
                    registerAbortHook?.invoke(null)
                } catch (_: Throwable) {
                }
                pipe.closeReaderQuietly()
                pipe.failWriter("APK stream finalized")
            }
        }
    }

    internal val streamHttp: OkHttpClient = baseHttpClient.newBuilder()
        .connectTimeout(15, TimeUnit.SECONDS)
        // Must exceed the gateway's 30 s peer rendezvous window.
        .readTimeout(45, TimeUnit.SECONDS)
        .writeTimeout(45, TimeUnit.SECONDS)
        .callTimeout(0, TimeUnit.MILLISECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        // streamId is single-use and burned on attach; never auto-retry a broken stream socket.
        .retryOnConnectionFailure(false)
        .build()

    private val brokerCallPool = Executors.newCachedThreadPool { r ->
        Thread(r, "simp-data-apk-pipe").apply { isDaemon = true }
    }

    @Volatile
    internal var isShutdown: Boolean = false
        private set

    private class ActiveTransfer(
        val call: Call,
        val aborted: AtomicBoolean = AtomicBoolean(false),
        @Volatile var abortReason: String = "Data transfer cancelled",
    ) : Closeable {
        private val hookLock = Any()
        private var extraCleanup: (() -> Unit)? = null

        fun setExtraCleanup(hook: (() -> Unit)?) {
            var invokeNow = false
            synchronized(hookLock) {
                extraCleanup = hook
                if (aborted.get() && hook != null) {
                    invokeNow = true
                }
            }
            if (invokeNow) {
                try {
                    hook?.invoke()
                } catch (_: Throwable) {
                }
            }
        }

        fun abort(reason: String) {
            val won = aborted.compareAndSet(false, true)
            if (won) {
                abortReason = reason
            }
            val hookToRun: (() -> Unit)? = synchronized(hookLock) {
                if (won) extraCleanup else null
            }
            if (won) {
                try {
                    call.cancel()
                } catch (_: Throwable) {
                }
                try {
                    hookToRun?.invoke()
                } catch (_: Throwable) {
                }
            }
        }

        override fun close() {
            synchronized(hookLock) {
                extraCleanup = null
            }
        }
    }

    private val activeTransfers = ConcurrentHashMap.newKeySet<ActiveTransfer>()

    fun abortAll(reason: String) {
        for (transfer in activeTransfers.toTypedArray()) {
            transfer.abort(reason)
        }
    }

    fun shutdown() {
        isShutdown = true
        abortAll("Data provider stopped")
        brokerCallPool.shutdownNow()
    }

    private fun ensurePermitted(transfer: ActiveTransfer? = null) {
        if (transfer != null && transfer.aborted.get()) {
            throw IOException(transfer.abortReason)
        }
        if (!activePermissionCheck()) {
            transfer?.abort("Data capability disabled or revoked")
            throw SecurityException("Data capability is disabled or not granted")
        }
    }

    private fun streamUrl(streamId: String): String {
        val devId = deviceIdProvider()
        if (devId.isBlank()) throw IllegalStateException("Device is not registered")
        return endpointResolver("devices/$devId/streams/$streamId")
    }

    private fun requireApiKey(): String {
        val key = apiKeyProvider()
        if (key.isBlank()) throw IllegalStateException("Missing device API key")
        return key
    }

    fun pullFile(cmd: FilesPullCommand): JsonObject {
        ensurePermitted()
        val fs = fsProvider()
        val normalized = securityGuard.assertPathAllowed(cmd.path, fs)
        val node = fs.getFile(normalized)
        if (!node.existsOrSymlink()) {
            throw IllegalArgumentException("File does not exist: ${cmd.path}")
        }
        if (node.isDirectory()) {
            throw IllegalArgumentException("Cannot pull a directory: ${cmd.path}")
        }
        if (!node.isFile()) {
            throw IllegalArgumentException("Path is not a regular file: ${cmd.path}")
        }
        val canon = try {
            DataValidation.normalizePosixPath(node.canonicalPath())
        } catch (_: IOException) {
            null
        }
        if (canon != null && securityGuard.isSimpPrivatePath(canon)) {
            throw SecurityException("Access to SIMP private app data directory is forbidden")
        }

        val initialSize = node.length()
        if (initialSize < 0L || initialSize > DataValidation.MAX_STREAM_BYTES) {
            throw IllegalArgumentException("File size ($initialSize bytes) exceeds 512 MiB stream limit")
        }

        val digest = MessageDigest.getInstance("SHA-256")
        var sentBytes = 0L
        var transferRef: ActiveTransfer? = null

        val body = object : RequestBody() {
            override fun contentType() = OCTET_STREAM
            override fun contentLength(): Long = initialSize
            override fun isOneShot(): Boolean = true

            override fun writeTo(sink: BufferedSink) {
                ensurePermitted(transferRef)
                // Re-verify target path and reject final-component symlink swaps right before opening stream.
                securityGuard.assertPathAllowed(normalized, fs)
                if (node.isSymlink() || !node.isFile()) {
                    throw SecurityException("Refusing to pull symbolic link or non-regular file: ${cmd.path}")
                }
                val latestCanon = try {
                    DataValidation.normalizePosixPath(node.canonicalPath())
                } catch (ioe: IOException) {
                    throw SecurityException("Unable to verify canonical path before pull: ${cmd.path}", ioe)
                }
                if (securityGuard.isSimpPrivatePath(latestCanon)) {
                    throw SecurityException("Access to SIMP private app data directory is forbidden")
                }

                digest.reset()
                sentBytes = 0L
                val buf = ByteArray(CHUNK_BYTES)
                node.newInputStream().use { input ->
                    while (true) {
                        ensurePermitted(transferRef)
                        val n = input.read(buf)
                        if (n < 0) break
                        if (n == 0) continue
                        sentBytes += n
                        if (sentBytes > DataValidation.MAX_STREAM_BYTES) {
                            throw IOException("File exceeded 512 MiB stream limit during pull")
                        }
                        digest.update(buf, 0, n)
                        sink.write(buf, 0, n)
                    }
                }
                if (sentBytes != initialSize) {
                    throw IOException(
                        "File size changed during pull (expected $initialSize bytes, read $sentBytes bytes)"
                    )
                }
            }
        }

        val request = Request.Builder()
            .url(streamUrl(cmd.streamId))
            .header("x-api-key", requireApiKey())
            .header("Connection", "close")
            .put(body)
            .build()

        val call = streamHttp.newCall(request)
        val transfer = ActiveTransfer(call)
        transferRef = transfer
        activeTransfers.add(transfer)
        try {
            ensurePermitted(transfer)
            call.execute().use { response ->
                ensurePermitted(transfer)
                if (!response.isSuccessful) {
                    throw IOException(
                        "Stream upload failed (HTTP ${response.code}): ${extractHttpError(response)}"
                    )
                }
            }
            val sha256 = CommandVerifier.hex(digest.digest())
            return JsonObject().apply {
                addProperty("path", cmd.path)
                addProperty("streamId", cmd.streamId)
                addProperty("size", sentBytes)
                addProperty("sha256", sha256)
            }
        } finally {
            activeTransfers.remove(transfer)
            transfer.close()
        }
    }

    fun pushFile(cmd: FilesPushCommand): JsonObject {
        ensurePermitted()
        val fs = fsProvider()
        val normalized = securityGuard.assertPathAllowed(cmd.path, fs)
        if (normalized == "/") {
            throw IllegalArgumentException("Cannot push to root directory /")
        }
        val parentPath = DataFilesRepository.parentPosixPath(normalized) ?: "/"
        securityGuard.assertPathAllowed(parentPath, fs)
        val parentNode = fs.getFile(parentPath)
        if (!parentNode.existsOrSymlink()) {
            if (cmd.parents) {
                val mkOk = parentNode.mkdirs()
                if (!mkOk && !parentNode.isDirectory()) {
                    throw IOException("Unable to create parent directory: $parentPath")
                }
                securityGuard.assertPathAllowed(parentPath, fs)
            } else {
                throw IOException("Parent directory does not exist: $parentPath")
            }
        } else if (!parentNode.isDirectory()) {
            throw IOException("Parent path is not a directory: $parentPath")
        }

        val destNode = fs.getFile(normalized)
        if (destNode.existsOrSymlink()) {
            if (!destNode.isSymlink() && destNode.isDirectory()) {
                throw IllegalArgumentException("Destination path is a directory: ${cmd.path}")
            }
            if (destNode.isSymlink()) {
                securityGuard.assertPathAllowed(normalized, fs)
                if (cmd.mode == "append" && destNode.isDirectory()) {
                    throw IllegalArgumentException("Destination symlink resolves to a directory: ${cmd.path}")
                }
            }
            if (cmd.mode == "create_new") {
                throw IllegalStateException("Destination file already exists: ${cmd.path}")
            }
        }

        val request = Request.Builder()
            .url(streamUrl(cmd.streamId))
            .header("x-api-key", requireApiKey())
            .header("Connection", "close")
            .get()
            .build()

        val call = streamHttp.newCall(request)
        val transfer = ActiveTransfer(call)
        activeTransfers.add(transfer)
        try {
            ensurePermitted(transfer)
            call.execute().use { response ->
                ensurePermitted(transfer)
                if (!response.isSuccessful) {
                    throw IOException(
                        "Stream download failed (HTTP ${response.code}): ${extractHttpError(response)}"
                    )
                }
                val body = response.body ?: throw IOException("Empty HTTP response body on stream GET")
                val declaredLength = body.contentLength()
                if (declaredLength > DataValidation.MAX_STREAM_BYTES) {
                    throw IOException("Stream payload ($declaredLength bytes) exceeds 512 MiB limit")
                }

                // Post-rendezvous TOCTOU re-check: during the up-to-30s stream attach window,
                // parentPath or destination could have been swapped for a symlink into SIMP private data.
                securityGuard.assertPathAllowed(parentPath, fs)
                securityGuard.assertPathAllowed(normalized, fs)
                if (!parentNode.isDirectory()) {
                    throw IOException("Parent path is no longer a directory: $parentPath")
                }
                if (destNode.existsOrSymlink()) {
                    if (!destNode.isSymlink() && destNode.isDirectory()) {
                        throw IllegalArgumentException("Destination path is a directory: ${cmd.path}")
                    }
                    if (destNode.isSymlink() && cmd.mode == "append" && destNode.isDirectory()) {
                        throw IllegalArgumentException("Destination symlink resolves to a directory: ${cmd.path}")
                    }
                    if (cmd.mode == "create_new") {
                        throw IllegalStateException("Destination file already exists: ${cmd.path}")
                    }
                }

                val digest = MessageDigest.getInstance("SHA-256")
                var receivedBytes = 0L
                val buf = ByteArray(CHUNK_BYTES)

                if (cmd.mode == "overwrite" || cmd.mode == "create_new") {
                    val token = UUID.randomUUID().toString().replace("-", "").take(12)
                    val stagingNode = fs.getFile(parentPath, ".simp-push-$token.part")
                    var committed = false
                    try {
                        securityGuard.assertPathAllowed(parentPath, fs)
                        securityGuard.assertPathAllowed(normalized, fs)
                        body.byteStream().use { input ->
                            stagingNode.newOutputStream(append = false).use { out ->
                                while (true) {
                                    ensurePermitted(transfer)
                                    val n = input.read(buf)
                                    if (n < 0) break
                                    if (n == 0) continue
                                    receivedBytes += n
                                    if (receivedBytes > DataValidation.MAX_STREAM_BYTES) {
                                        throw IOException("Stream payload exceeds 512 MiB limit")
                                    }
                                    digest.update(buf, 0, n)
                                    out.write(buf, 0, n)
                                }
                                out.flush()
                            }
                        }
                        ensurePermitted(transfer)
                        if (declaredLength >= 0L && receivedBytes != declaredLength) {
                            throw IOException(
                                "Truncated stream: expected $declaredLength bytes, received $receivedBytes bytes"
                            )
                        }
                        if (!stagingNode.awaitSize(receivedBytes)) {
                            throw IOException(
                                "Staged file write incomplete (expected $receivedBytes bytes)"
                            )
                        }

                        // Re-verify parent & destination path against TOCTOU symlink swaps prior to commit.
                        securityGuard.assertPathAllowed(parentPath, fs)
                        securityGuard.assertPathAllowed(normalized, fs)
                        if (destNode.existsOrSymlink() && !destNode.isSymlink() && destNode.isDirectory()) {
                            throw IllegalArgumentException("Destination path is a directory: ${cmd.path}")
                        }

                        if (cmd.mode == "create_new") {
                            if (!stagingNode.atomicCommitCreateNew(destNode)) {
                                throw IllegalStateException("Destination file already exists: ${cmd.path}")
                            }
                        } else {
                            if (!stagingNode.renameTo(destNode)) {
                                throw IOException("Unable to move staged file into place: ${cmd.path}")
                            }
                        }
                        committed = true
                    } finally {
                        if (!committed) {
                            try {
                                stagingNode.delete()
                            } catch (_: Throwable) {
                            }
                        }
                    }
                } else {
                    // mode == "append"
                    securityGuard.assertPathAllowed(parentPath, fs)
                    securityGuard.assertPathAllowed(normalized, fs)
                    val existedBefore = destNode.existsOrSymlink()
                    val initialSize = if (existedBefore) destNode.length() else 0L
                    var confirmedWrittenBytes = 0L
                    var attemptedWrittenBytes = 0L
                    var completed = false
                    try {
                        body.byteStream().use { input ->
                            destNode.newOutputStream(append = true).use { out ->
                                while (true) {
                                    ensurePermitted(transfer)
                                    val n = input.read(buf)
                                    if (n < 0) break
                                    if (n == 0) continue
                                    val nextTotal = receivedBytes + n
                                    if (nextTotal > DataValidation.MAX_STREAM_BYTES) {
                                        throw IOException("Stream payload exceeds 512 MiB limit")
                                    }
                                    attemptedWrittenBytes = confirmedWrittenBytes + n
                                    out.write(buf, 0, n)
                                    confirmedWrittenBytes = attemptedWrittenBytes
                                    receivedBytes = nextTotal
                                    digest.update(buf, 0, n)
                                }
                                out.flush()
                            }
                        }
                        ensurePermitted(transfer)
                        if (declaredLength >= 0L && receivedBytes != declaredLength) {
                            throw IOException(
                                "Truncated stream: expected $declaredLength bytes, received $receivedBytes bytes"
                            )
                        }
                        if (!destNode.awaitSize(initialSize + receivedBytes)) {
                            throw IOException(
                                "Appended file write incomplete (expected ${initialSize + receivedBytes} bytes)"
                            )
                        }
                        completed = true
                    } finally {
                        if (!completed) {
                            // Wait for libsu:nio's async openWriteStream(streamPool) pipe drain to
                            // finish flushing buffered pipe bytes after out.close() BEFORE unlinking
                            // or truncating back to initialSize!
                            if (attemptedWrittenBytes > 0L) {
                                awaitAppendPipeDrain(
                                    destNode = destNode,
                                    initialSize = initialSize,
                                    confirmedWrittenBytes = confirmedWrittenBytes,
                                    attemptedWrittenBytes = attemptedWrittenBytes,
                                )
                            }
                            if (!existedBefore) {
                                try {
                                    if (destNode.existsOrSymlink() && !destNode.delete() && destNode.existsOrSymlink()) {
                                        Log.w(TAG, "Append rollback could not delete partial new file: ${cmd.path}")
                                    }
                                } catch (rollbackErr: Throwable) {
                                    Log.w(TAG, "Append rollback delete failed for ${cmd.path}", rollbackErr)
                                }
                            } else if (attemptedWrittenBytes > 0L || destNode.length() != initialSize) {
                                rollbackAppendedFile(destNode, initialSize, cmd.path)
                            }
                        }
                    }
                }

                return JsonObject().apply {
                    addProperty("path", cmd.path)
                    addProperty("streamId", cmd.streamId)
                    addProperty("size", receivedBytes)
                    addProperty("sha256", CommandVerifier.hex(digest.digest()))
                    addProperty("mode", cmd.mode)
                }
            }
        } finally {
            activeTransfers.remove(transfer)
            transfer.close()
        }
    }

    fun installApk(cmd: AppsInstallCommand): JsonObject {
        ensurePermitted()
        // Fail fast BEFORE attaching to /streams/{streamId} if uid 2000 broker is unavailable!
        val pipeFactory: (() -> ReliableApkPipe)? = reliablePipeFactoryOverride ?: if (apkInstallerOverride == null) {
            val broker = brokerProvider()
                ?: throw IllegalStateException(
                    "privilege_unavailable: Privileged broker (uid 2000) is required for silent APK installation"
                )
            ({ AndroidReliableApkPipe(broker) })
        } else {
            null
        }

        val request = Request.Builder()
            .url(streamUrl(cmd.streamId))
            .header("x-api-key", requireApiKey())
            .header("Connection", "close")
            .get()
            .build()

        val call = streamHttp.newCall(request)
        val transfer = ActiveTransfer(call)
        activeTransfers.add(transfer)
        try {
            ensurePermitted(transfer)
            call.execute().use { response ->
                ensurePermitted(transfer)
                if (!response.isSuccessful) {
                    throw IOException(
                        "APK stream download failed (HTTP ${response.code}): ${extractHttpError(response)}"
                    )
                }
                val body = response.body ?: throw IOException("Empty HTTP response body on APK stream GET")
                val declaredLength = body.contentLength()
                if (declaredLength == 0L) {
                    throw IllegalArgumentException("APK stream is empty (0 bytes)")
                }
                if (declaredLength > DataValidation.MAX_STREAM_BYTES) {
                    throw IOException("APK stream payload ($declaredLength bytes) exceeds 512 MiB limit")
                }

                val abortHttp = {
                    try {
                        call.cancel()
                    } catch (_: Throwable) {
                    }
                }
                val checkAborted = { transfer.aborted.get() || !activePermissionCheck() }

                val outcome = body.byteStream().use { httpIn ->
                    if (pipeFactory != null) {
                        pumpApkStreamOverReliablePipe(
                            pool = brokerCallPool,
                            pipe = pipeFactory(),
                            httpInput = httpIn,
                            declaredLength = declaredLength,
                            allowDowngrade = cmd.allowDowngrade,
                            grantRuntimePermissions = cmd.grantRuntimePermissions,
                            onAbortHttp = abortHttp,
                            isAborted = checkAborted,
                            registerAbortHook = { hook -> transfer.setExtraCleanup(hook) },
                        )
                    } else {
                        apkInstallerOverride!!.installFromStream(
                            httpInput = httpIn,
                            declaredLength = declaredLength,
                            allowDowngrade = cmd.allowDowngrade,
                            grantRuntimePermissions = cmd.grantRuntimePermissions,
                            onAbortHttp = abortHttp,
                            isAborted = checkAborted,
                        )
                    }
                }

                securityGuard.assertNotSelfPackage(outcome.packageName, "install")

                return JsonObject().apply {
                    addProperty("installed", true)
                    addProperty("packageName", outcome.packageName)
                    if (outcome.versionName != null) {
                        addProperty("versionName", outcome.versionName)
                    } else {
                        add("versionName", JsonNull.INSTANCE)
                    }
                    if (outcome.versionCode != null) {
                        addProperty("versionCode", outcome.versionCode)
                    }
                    addProperty("streamId", cmd.streamId)
                    addProperty("bytes", outcome.bytes)
                }
            }
        } finally {
            activeTransfers.remove(transfer)
            transfer.close()
        }
    }

    private class AndroidReliableApkPipe(
        private val broker: IPrivilegedBroker,
    ) : ReliableApkPipe {
        private val pipe: Array<ParcelFileDescriptor> = ParcelFileDescriptor.createReliablePipe()
        private val readFd: ParcelFileDescriptor = pipe[0]
        private val writeFd: ParcelFileDescriptor = pipe[1]
        // Do NOT wrap in .use { ... } — AutoCloseOutputStream.close() calls writeFd.close()
        // (Status.OK), which would make writeFd.closeWithError(...) a silent no-op!
        private val pipeOut = ParcelFileDescriptor.AutoCloseOutputStream(writeFd)
        private val writeLock = Any()
        private var writerClosed = false

        override fun writeChunk(buf: ByteArray, off: Int, len: Int) {
            synchronized(writeLock) {
                if (writerClosed) {
                    throw IOException("APK reliable pipe writer closed")
                }
            }
            pipeOut.write(buf, off, len)
        }

        override fun finishWriterCleanly() {
            synchronized(writeLock) {
                if (writerClosed) {
                    throw IOException("APK reliable pipe writer was aborted before clean completion")
                }
                writerClosed = true
                pipeOut.flush()
                pipeOut.close()
            }
        }

        override fun failWriter(reason: String) {
            synchronized(writeLock) {
                if (writerClosed) return
                writerClosed = true
                val safeReason = reason.takeIf { it.isNotBlank() } ?: "APK stream transfer aborted"
                try {
                    // MUST call writeFd.closeWithError(...) FIRST before closing pipeOut or writeFd!
                    writeFd.closeWithError(safeReason)
                } catch (_: Throwable) {
                }
                try {
                    pipeOut.close()
                } catch (_: Throwable) {
                }
                try {
                    writeFd.close()
                } catch (_: Throwable) {
                }
            }
        }

        override fun invokeBroker(allowDowngrade: Boolean, grantRuntimePermissions: Boolean): String =
            broker.installPackageStream(readFd, allowDowngrade, grantRuntimePermissions)

        override fun closeReaderQuietly() {
            try {
                readFd.close()
            } catch (_: Throwable) {
            }
        }
    }

    private fun awaitAppendPipeDrain(
        destNode: DataFileNode,
        initialSize: Long,
        confirmedWrittenBytes: Long,
        attemptedWrittenBytes: Long,
    ) {
        if (confirmedWrittenBytes > 0L && confirmedWrittenBytes == attemptedWrittenBytes) {
            destNode.awaitSize(initialSize + confirmedWrittenBytes, APPEND_PIPE_DRAIN_TIMEOUT_MS)
            return
        }
        val maxExpected = initialSize + attemptedWrittenBytes
        val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(APPEND_PARTIAL_WRITE_SETTLE_TIMEOUT_MS)
        var lastObserved = destNode.length()
        var stablePolls = 0
        while (System.nanoTime() < deadlineNs) {
            if (lastObserved >= maxExpected) {
                return
            }
            try {
                Thread.sleep(15L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            }
            val current = destNode.length()
            if (current == lastObserved) {
                stablePolls++
                if (stablePolls >= 3) {
                    return
                }
            } else {
                lastObserved = current
                stablePolls = 0
            }
        }
    }

    private fun rollbackAppendedFile(
        destNode: DataFileNode,
        initialSize: Long,
        displayPath: String,
    ) {
        try {
            destNode.truncate(initialSize)
            var actualLen = destNode.length()
            if (actualLen != initialSize) {
                try {
                    Thread.sleep(25L)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
                destNode.truncate(initialSize)
                actualLen = destNode.length()
            }
            if (actualLen != initialSize) {
                Log.w(
                    TAG,
                    "Append rollback size mismatch for $displayPath: expected $initialSize bytes, got $actualLen bytes",
                )
            }
        } catch (rollbackErr: Throwable) {
            Log.w(
                TAG,
                "Append rollback truncate($initialSize) failed for $displayPath",
                rollbackErr,
            )
        }
    }

    private fun extractHttpError(response: Response): String {
        val raw = try {
            response.body?.string()?.trim()
        } catch (_: Throwable) {
            null
        }
        if (raw.isNullOrEmpty()) {
            return response.message.ifBlank { "HTTP ${response.code}" }
        }
        return try {
            val obj = JsonParser.parseString(raw)
            if (obj.isJsonObject && obj.asJsonObject.has("error") && obj.asJsonObject.get("error").isJsonPrimitive) {
                obj.asJsonObject.get("error").asString
            } else {
                raw.take(300)
            }
        } catch (_: Throwable) {
            raw.take(300)
        }
    }
}
