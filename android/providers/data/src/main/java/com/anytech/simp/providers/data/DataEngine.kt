package com.anytech.simp.providers.data

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.IBinder
import com.anytech.simp.core.CapabilityProvider
import com.anytech.simp.core.GatewayRuntime
import com.anytech.simp.privileged.IPrivilegedBroker
import com.anytech.simp.privileged.PrivilegedRuntime
import com.google.gson.JsonObject
import okhttp3.OkHttpClient
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

internal interface DataStorage {
    fun isEnabled(): Boolean
    fun setEnabled(value: Boolean)
}

/**
 * Coordinates explicit local consent, server `data` grant checks, `health.data` reporting,
 * multi-threaded async command execution (`<= 4` concurrent workers matching `MAX_STREAMS_PER_DEVICE`),
 * and immediate cooperative stream cancellation upon revocation or gateway stop.
 */
class DataEngine internal constructor(
    private val securityGuard: DataSecurityGuard,
    private val storage: DataStorage,
    private val contactsRepository: DataContactsRepository,
    private val clipboardRepository: DataClipboardRepository,
    private val filesRepository: DataFilesRepository,
    private val appsRepository: DataAppsRepository,
    private val contactsGrantedChecker: () -> Boolean,
    private val privilegedReadyChecker: () -> Boolean,
    private val storageAccessResolver: (Boolean) -> String,
    private val brokerProvider: () -> IPrivilegedBroker?,
    private val ensureBrokerStarted: () -> Unit = {},
    private val fsProvider: () -> DataFileSystem,
    private val apiLevelProvider: () -> Int = { Build.VERSION.SDK_INT },
    private val baseHttpOverride: OkHttpClient? = null,
    private val endpointOverride: ((String) -> String)? = null,
    private val deviceIdOverride: (() -> String)? = null,
    private val apiKeyOverride: (() -> String)? = null,
    private val serverGrantOverride: (() -> Boolean)? = null,
    private val apkInstallerOverride: ApkStreamInstaller? = null,
    private val reliablePipeFactoryOverride: (() -> ReliableApkPipe)? = null,
    private val executor: ExecutorService = Executors.newFixedThreadPool(4) { r ->
        Thread(r, "simp-data-exec").apply { isDaemon = true }
    },
) {
    companion object {
        @Volatile
        private var singleton: DataEngine? = null

        @JvmStatic
        fun get(context: Context): DataEngine = singleton ?: synchronized(this) {
            singleton ?: createDefault(context.applicationContext).also { singleton = it }
        }

        private fun createDefault(appCtx: Context): DataEngine {
            val guard = DataSecurityGuard.fromContext(appCtx)
            val privRuntime = PrivilegedRuntime.get(appCtx)

            val fsHolder = object {
                private val lock = Any()
                private var cachedBinder: IBinder? = null
                private var cachedRemoteFs: LibsuDataFileSystem? = null
                private val localFs: LibsuDataFileSystem by lazy { LibsuDataFileSystem.local() }

                fun current(): DataFileSystem {
                    val broker = privRuntime.awaitOrGetBroker(1_500L)
                    if (broker != null) {
                        val fsBinder = try {
                            broker.fileSystemService
                        } catch (_: Throwable) {
                            null
                        }
                        if (fsBinder != null && fsBinder.pingBinder()) {
                            synchronized(lock) {
                                if (cachedBinder === fsBinder && cachedRemoteFs != null) {
                                    return cachedRemoteFs!!
                                }
                                val remote = LibsuDataFileSystem.remoteOrNull(fsBinder, broker)
                                if (remote != null) {
                                    cachedBinder = fsBinder
                                    cachedRemoteFs = remote
                                    return remote
                                }
                            }
                        }
                    }
                    return localFs
                }
            }

            return DataEngine(
                securityGuard = guard,
                storage = ContextDataStorage(appCtx),
                contactsRepository = DataContactsRepository(AndroidContactsDataSource(appCtx)),
                clipboardRepository = DataClipboardRepository(AndroidClipboardBackend(appCtx, privRuntime)),
                filesRepository = DataFilesRepository(guard) { fsHolder.current() },
                appsRepository = DataAppsRepository(guard, AndroidAppsBackend(appCtx, privRuntime)),
                contactsGrantedChecker = { DataSetup.isContactsGranted(appCtx) },
                privilegedReadyChecker = { DataSetup.isPrivilegedReady(appCtx) },
                storageAccessResolver = { privReady -> DataSetup.resolveStorageAccessTier(appCtx, privReady) },
                brokerProvider = { privRuntime.awaitOrGetBroker(3_500L) },
                ensureBrokerStarted = { privRuntime.ensureStartedAsync() },
                fsProvider = { fsHolder.current() },
            )
        }
    }

    private class ContextDataStorage(private val context: Context) : DataStorage {
        override fun isEnabled(): Boolean =
            DataSetup.prefsOrNull(context)?.let { DataSetup.isUserEnabled(it) } ?: false

        override fun setEnabled(value: Boolean) {
            DataSetup.prefsOrNull(context)?.let { DataSetup.setUserEnabled(it, value) }
        }
    }

    internal class PrefsStorage(private val prefs: SharedPreferences) : DataStorage {
        override fun isEnabled(): Boolean = DataSetup.isUserEnabled(prefs)
        override fun setEnabled(value: Boolean) = DataSetup.setUserEnabled(prefs, value)
    }

    @Volatile
    private var host: GatewayRuntime? = null

    @Volatile
    private var grantTracked: Boolean = false

    @Volatile
    private var streamClient: DataStreamClient? = null
    private val streamClientLock = Any()

    fun start(runtime: GatewayRuntime) {
        host = runtime
        grantTracked = runtime.hasGrant("data")
        if (enabled()) {
            ensureBrokerStarted()
        }
    }

    fun enabled(): Boolean = storage.isEnabled()

    fun setEnabled(value: Boolean) {
        storage.setEnabled(value)
        if (!value) {
            streamClient?.abortAll("Local data & app access disabled on phone")
        } else {
            ensureBrokerStarted()
        }
    }

    fun grants(granted: Boolean) {
        grantTracked = granted
        if (!granted) {
            streamClient?.abortAll("Server data grant revoked")
        } else if (enabled()) {
            ensureBrokerStarted()
        }
    }

    fun hasServerGrant(): Boolean {
        serverGrantOverride?.let { return it() }
        return host?.hasGrant("data") ?: grantTracked
    }

    fun isExecutionPermitted(): Boolean = enabled() && hasServerGrant()

    private fun obtainStreamClient(): DataStreamClient {
        streamClient?.let { return it }
        synchronized(streamClientLock) {
            streamClient?.let { return it }
            val currentHost = host
            val baseHttp = baseHttpOverride ?: currentHost?.http()
                ?: throw IllegalStateException("Data stream client has no active HTTP host")
            val created = DataStreamClient(
                baseHttpClient = baseHttp,
                securityGuard = securityGuard,
                fsProvider = fsProvider,
                endpointResolver = endpointOverride ?: { path ->
                    (host ?: throw IllegalStateException("Gateway runtime is not started")).endpoint(path)
                },
                deviceIdProvider = deviceIdOverride ?: { host?.deviceId().orEmpty() },
                apiKeyProvider = apiKeyOverride ?: { host?.apiKey().orEmpty() },
                activePermissionCheck = { isExecutionPermitted() },
                brokerProvider = brokerProvider,
                apkInstallerOverride = apkInstallerOverride,
                reliablePipeFactoryOverride = reliablePipeFactoryOverride,
            )
            streamClient = created
            return created
        }
    }

    internal fun peekStreamClientForTest(): DataStreamClient? = streamClient

    fun execute(type: String, params: JsonObject?): JsonObject {
        // Always validate command schema first, then enforce fail-closed local consent + server grant.
        val command = DataValidation.parse(type, params)
        if (!enabled()) {
            throw SecurityException("Data & app access is disabled on the phone")
        }
        if (!hasServerGrant()) {
            throw SecurityException("Device has no server data grant")
        }

        return when (command) {
            is ContactsListCommand -> contactsRepository.list(command)
            is ContactsUpsertCommand -> contactsRepository.upsert(command)
            is ContactsDeleteCommand -> contactsRepository.delete(command)
            is ClipboardGetCommand -> clipboardRepository.get()
            is ClipboardSetCommand -> clipboardRepository.set(command)
            is FilesListCommand -> filesRepository.list(command)
            is FilesStatCommand -> filesRepository.stat(command)
            is FilesMkdirCommand -> filesRepository.mkdir(command)
            is FilesDeleteCommand -> filesRepository.delete(command)
            is FilesPullCommand -> obtainStreamClient().pullFile(command)
            is FilesPushCommand -> obtainStreamClient().pushFile(command)
            is AppsListCommand -> appsRepository.list(command)
            is AppsLaunchCommand -> appsRepository.launch(command)
            is AppsInstallCommand -> obtainStreamClient().installApk(command)
            is AppsUninstallCommand -> appsRepository.uninstall(command)
        }
    }

    fun executeAsync(
        type: String,
        params: JsonObject?,
        callback: CapabilityProvider.ResultCallback,
    ) {
        try {
            executor.execute {
                try {
                    val result = execute(type, params)
                    callback.succeeded(result)
                } catch (t: Throwable) {
                    callback.failed(t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName)
                }
            }
        } catch (t: Throwable) {
            callback.failed(t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName)
        }
    }

    fun health(): JsonObject {
        val on = enabled()
        val contactsOk = contactsGrantedChecker()
        val privOk = privilegedReadyChecker()
        val storageTier = storageAccessResolver(privOk)
        val status = when {
            !on -> "disabled"
            contactsOk && (privOk || storageTier == "all_files") -> "ready"
            else -> "limited"
        }
        return JsonObject().apply {
            addProperty("enabled", on)
            addProperty("contactsGranted", contactsOk)
            addProperty("storageAccess", storageTier)
            addProperty("privilegedReady", privOk)
            addProperty("apiLevel", apiLevelProvider())
            addProperty("status", status)
        }
    }

    fun stop() {
        grantTracked = false
        val clientToShutdown = synchronized(streamClientLock) {
            val current = streamClient
            streamClient = null
            current
        }
        clientToShutdown?.shutdown()
    }
}
