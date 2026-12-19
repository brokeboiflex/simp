package com.anytech.simp.privileged

import android.content.Intent
import android.content.SharedPreferences
import android.os.Bundle
import android.os.IBinder
import android.os.IInterface
import android.os.Parcel
import android.os.ParcelFileDescriptor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.FileDescriptor
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Paths
import java.nio.file.StandardOpenOption
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class PrivilegedRuntimeAndShellTest {
    private class InMemorySharedPreferences : SharedPreferences {
        private val map = ConcurrentHashMap<String, Any>()

        override fun getAll(): MutableMap<String, *> = HashMap(map)
        override fun getString(key: String?, defValue: String?): String? =
            (key?.let { map[it] } as? String) ?: defValue

        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (key?.let { map[it] } as? Set<String>)?.toMutableSet() ?: defValues

        override fun getInt(key: String?, defValue: Int): Int =
            (key?.let { map[it] } as? Int) ?: defValue

        override fun getLong(key: String?, defValue: Long): Long =
            (key?.let { map[it] } as? Long) ?: defValue

        override fun getFloat(key: String?, defValue: Float): Float =
            (key?.let { map[it] } as? Float) ?: defValue

        override fun getBoolean(key: String?, defValue: Boolean): Boolean =
            (key?.let { map[it] } as? Boolean) ?: defValue

        override fun contains(key: String?): Boolean = key != null && map.containsKey(key)

        override fun edit(): SharedPreferences.Editor = EditorImpl()

        override fun registerOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) {}

        override fun unregisterOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) {}

        private inner class EditorImpl : SharedPreferences.Editor {
            private val staged = HashMap<String, Any?>()
            private var clearAll = false

            override fun putString(key: String, value: String?): SharedPreferences.Editor {
                staged[key] = value
                return this
            }

            override fun putStringSet(key: String, values: MutableSet<String>?): SharedPreferences.Editor {
                staged[key] = values?.toSet()
                return this
            }

            override fun putInt(key: String, value: Int): SharedPreferences.Editor {
                staged[key] = value
                return this
            }

            override fun putLong(key: String, value: Long): SharedPreferences.Editor {
                staged[key] = value
                return this
            }

            override fun putFloat(key: String, value: Float): SharedPreferences.Editor {
                staged[key] = value
                return this
            }

            override fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor {
                staged[key] = value
                return this
            }

            override fun remove(key: String): SharedPreferences.Editor {
                staged[key] = null
                return this
            }

            override fun clear(): SharedPreferences.Editor {
                clearAll = true
                return this
            }

            override fun commit(): Boolean {
                if (clearAll) map.clear()
                for ((k, v) in staged) {
                    if (v == null) map.remove(k) else map[k] = v
                }
                return true
            }

            override fun apply() {
                commit()
            }
        }
    }

    private class FakeBrokerBinder(
        var alive: Boolean = true,
    ) : IBinder, IPrivilegedBroker {
        val destroyCount = AtomicInteger(0)
        val destroyedLatch = CountDownLatch(1)
        private val deathRecipients = ArrayList<IBinder.DeathRecipient>()

        override fun asBinder(): IBinder = this
        override fun getUid(): Int = 2000
        override fun getStatusJson(): String = """{"uid":2000}"""
        override fun getAudioBroker(): IAudioBroker? = null
        override fun wakeScreen(): Boolean = true
        override fun grantSelfPermissions(): String = """{"writeSecureSettings":true}"""
        override fun setAccessibilityComponentEnabled(componentClassName: String?, enabled: Boolean): Boolean = true
        override fun startScrcpy(
            serverJarFd: ParcelFileDescriptor?,
            options: Bundle?,
            clientDeathToken: IBinder?,
        ): Bundle = Bundle()

        override fun getFileSystemService(): IBinder = this
        override fun truncateFile(path: String?, size: Long) {}
        override fun getClipboardText(): String? = null
        override fun getClipboardMimeTypes(): Array<String> = emptyArray()
        override fun setClipboardText(text: String?): Boolean = true
        override fun installPackageStream(
            apkPipeFd: ParcelFileDescriptor?,
            allowDowngrade: Boolean,
            grantRuntimePermissions: Boolean,
        ): String = """{"status":"installed","packageName":"com.example.test","bytes":0}"""

        override fun uninstallPackage(packageName: String?, keepData: Boolean): String =
            """{"status":"uninstalled","packageName":"${packageName ?: ""}","keepData":$keepData}"""

        override fun destroy() {
            alive = false
            destroyCount.incrementAndGet()
            destroyedLatch.countDown()
        }

        override fun getInterfaceDescriptor(): String = IPrivilegedBroker.DESCRIPTOR
        override fun pingBinder(): Boolean = alive
        override fun isBinderAlive(): Boolean = alive

        override fun queryLocalInterface(descriptor: String): IInterface? =
            if (descriptor == IPrivilegedBroker.DESCRIPTOR) this else null

        override fun dump(fd: FileDescriptor, args: Array<out String>?) {}
        override fun dumpAsync(fd: FileDescriptor, args: Array<out String>?) {}
        override fun transact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean = false

        override fun linkToDeath(recipient: IBinder.DeathRecipient, flags: Int) {
            if (!alive) throw RuntimeException("Dead binder")
            synchronized(deathRecipients) {
                deathRecipients.add(recipient)
            }
        }

        override fun unlinkToDeath(recipient: IBinder.DeathRecipient, flags: Int): Boolean =
            synchronized(deathRecipients) { deathRecipients.remove(recipient) }
    }

    @Test
    fun apkFingerprintBindingRejectsStaleApkWithSupersededAndAllowsSameApkRestart() {
        val fpV1 = PrivilegedRuntime.computeApkFingerprint("/data/app/~~v1/base.apk", 1_700_000_000_000L, 3L)
        val fpV2 = PrivilegedRuntime.computeApkFingerprint("/data/app/~~v2/base.apk", 1_700_000_100_000L, 4L)
        assertEquals(64, fpV1.length)
        assertNotEquals(fpV1, fpV2)
        assertNotEquals(
            fpV1,
            PrivilegedRuntime.computeApkFingerprint("/data/app/~~v1/base.apk", 1_700_000_000_001L, 3L),
        )

        val prefs = InMemorySharedPreferences()
        val currentFp = AtomicReference(fpV1)
        val runtime = PrivilegedRuntime(
            appContext = null,
            prefsProvider = { prefs },
            apkFingerprintProvider = { currentFp.get() },
            mainPoster = { it.run() },
            writeSecureSettingsChecker = { true },
            adbWifiRestorer = { true },
            registerShizukuListeners = false,
        )

        val waiter1 = CountDownLatch(1)
        val token1 = runtime.issueNewLaunchToken(prefs, fpV1, waiter1)
        assertEquals(token1, prefs.getString(PrivilegedRuntime.KEY_ACTIVE_TOKEN, null))
        assertEquals(fpV1, prefs.getString(PrivilegedRuntime.KEY_ACTIVE_APK_FINGERPRINT, null))

        // Wrong or missing APK fingerprint with valid token MUST be rejected with SUPERSEDED.
        val wrongFpBinder = FakeBrokerBinder()
        assertEquals(
            PrivilegedRuntime.TokenCheckResult.SUPERSEDED,
            runtime.acceptAuthenticatedBrokerBinder(token1, fpV2, wrongFpBinder),
        )
        assertEquals(
            PrivilegedRuntime.TokenCheckResult.SUPERSEDED,
            runtime.acceptAuthenticatedBrokerBinder(token1, null, wrongFpBinder),
        )
        assertFalse(runtime.isBrokerConnected())
        assertEquals(1L, waiter1.count)

        // Exact (token1, fpV1) match succeeds and wakes waiter1.
        val brokerV1 = FakeBrokerBinder()
        assertEquals(
            PrivilegedRuntime.TokenCheckResult.ACCEPTED,
            runtime.acceptAuthenticatedBrokerBinder(token1, fpV1, brokerV1),
        )
        assertTrue(waiter1.await(200, TimeUnit.MILLISECONDS))
        assertTrue(runtime.isBrokerConnected())
        assertSame(brokerV1, runtime.getBroker())

        // Same-APK LMK app process restart: new PrivilegedRuntime reading SharedPreferences accepts re-registration
        // and destroys replaced binder instance if distinct.
        val restartedSameApk = PrivilegedRuntime(
            appContext = null,
            prefsProvider = { prefs },
            apkFingerprintProvider = { fpV1 },
            mainPoster = { it.run() },
            writeSecureSettingsChecker = { true },
            adbWifiRestorer = { true },
            registerShizukuListeners = false,
        )
        val brokerV1Reconnected = FakeBrokerBinder()
        assertEquals(
            PrivilegedRuntime.TokenCheckResult.ACCEPTED,
            restartedSameApk.acceptAuthenticatedBrokerBinder(token1, fpV1, brokerV1Reconnected),
        )
        assertTrue(restartedSameApk.isBrokerConnected())

        // Replacing directBroker with another binder under the same valid token destroys the previous binder.
        val replacementSameToken = FakeBrokerBinder()
        assertEquals(
            PrivilegedRuntime.TokenCheckResult.ACCEPTED,
            restartedSameApk.acceptAuthenticatedBrokerBinder(token1, fpV1, replacementSameToken),
        )
        assertTrue(
            "Previous directBroker must be destroyed when replaced",
            brokerV1Reconnected.destroyedLatch.await(1, TimeUnit.SECONDS),
        )
        assertSame(replacementSameToken, restartedSameApk.getBroker())

        // Simulate APK upgrade (v1 -> v2) BEFORE MY_PACKAGE_REPLACED even runs:
        // old v1 SimpBrokerMain watchdog attempting to re-register (token1, fpV1) against v2 runtime
        // MUST get SUPERSEDED immediately and clear stale token from prefs!
        val upgradedBeforeBroadcast = PrivilegedRuntime(
            appContext = null,
            prefsProvider = { prefs },
            apkFingerprintProvider = { fpV2 },
            mainPoster = { it.run() },
            writeSecureSettingsChecker = { true },
            adbWifiRestorer = { true },
            registerShizukuListeners = false,
        )
        assertEquals(
            PrivilegedRuntime.TokenCheckResult.SUPERSEDED,
            upgradedBeforeBroadcast.acceptAuthenticatedBrokerBinder(token1, fpV1, FakeBrokerBinder()),
        )
        assertFalse(upgradedBeforeBroadcast.isBrokerConnected())
        assertNull(prefs.getString(PrivilegedRuntime.KEY_ACTIVE_TOKEN, null))
    }

    @Test
    fun tokenRotationScopesWaitersSupersedesSlowSpawnsAndInvalidatesOnPackageReplaced() {
        val fp = PrivilegedRuntime.computeApkFingerprint("/data/app/~~v2/base.apk", 1_700_000_200_000L, 5L)
        val prefs = InMemorySharedPreferences()
        val runtime = PrivilegedRuntime(
            appContext = null,
            prefsProvider = { prefs },
            apkFingerprintProvider = { fp },
            mainPoster = { it.run() },
            writeSecureSettingsChecker = { true },
            adbWifiRestorer = { true },
            registerShizukuListeners = false,
        )

        // Attempt 1 issues tokenA + waiterA; retry Attempt 2 rotates to tokenB + waiterB.
        val waiterA = CountDownLatch(1)
        val tokenA = runtime.issueNewLaunchToken(prefs, fp, waiterA)

        val waiterB = CountDownLatch(1)
        val tokenB = runtime.issueNewLaunchToken(prefs, fp, waiterB)
        assertNotEquals(tokenA, tokenB)

        // Slow daemon from Attempt 1 arriving late with tokenA MUST get SUPERSEDED.
        val slowAttempt1Broker = FakeBrokerBinder()
        assertEquals(
            PrivilegedRuntime.TokenCheckResult.SUPERSEDED,
            runtime.acceptAuthenticatedBrokerBinder(tokenA, fp, slowAttempt1Broker),
        )
        assertFalse(runtime.isBrokerConnected())
        assertEquals(1L, waiterA.count)
        assertEquals(1L, waiterB.count)

        // Attempt 2 daemon arriving with tokenB is ACCEPTED and wakes ONLY waiterB (never stale waiterA!).
        val attempt2Broker = FakeBrokerBinder()
        assertEquals(
            PrivilegedRuntime.TokenCheckResult.ACCEPTED,
            runtime.acceptAuthenticatedBrokerBinder(tokenB, fp, attempt2Broker),
        )
        assertTrue(waiterB.await(200, TimeUnit.MILLISECONDS))
        assertEquals("Rotated token must never wake stale waiterA", 1L, waiterA.count)
        assertTrue(runtime.isBrokerConnected())

        // MY_PACKAGE_REPLACED invalidation disconnects & destroys active broker and clears stored token.
        runtime.invalidateForPackageReplaced()
        assertFalse(runtime.isBrokerConnected())
        assertNull(prefs.getString(PrivilegedRuntime.KEY_ACTIVE_TOKEN, null))
        assertNull(prefs.getString(PrivilegedRuntime.KEY_ACTIVE_APK_FINGERPRINT, null))
        assertTrue(
            "invalidateForPackageReplaced must destroy stale connected broker",
            attempt2Broker.destroyedLatch.await(1, TimeUnit.SECONDS),
        )
        assertEquals(
            PrivilegedRuntime.TokenCheckResult.REJECTED,
            runtime.acceptAuthenticatedBrokerBinder(tokenB, fp, FakeBrokerBinder()),
        )

        // PrivilegedBootReceiver.HANDLED_ACTIONS matches manifest (no dead ACTION_USER_UNLOCKED).
        assertTrue(PrivilegedBootReceiver.HANDLED_ACTIONS.contains(Intent.ACTION_BOOT_COMPLETED))
        assertTrue(PrivilegedBootReceiver.HANDLED_ACTIONS.contains(Intent.ACTION_MY_PACKAGE_REPLACED))
        assertFalse(PrivilegedBootReceiver.HANDLED_ACTIONS.contains(Intent.ACTION_USER_UNLOCKED))
    }

    @Test
    fun crashSafeAdbWifiFlagRestoresAdbWifiDisabledOnStartupRecovery() {
        val prefs = InMemorySharedPreferences()
        prefs.edit().putBoolean(PrivilegedRuntime.KEY_SIMP_TOGGLED_ADB_WIFI, true).commit()

        val restoreCalls = AtomicInteger(0)
        val restoredSignal = CountDownLatch(1)
        val allowRestore = AtomicBoolean(true)

        val runtime = PrivilegedRuntime(
            appContext = null,
            prefsProvider = { prefs },
            apkFingerprintProvider = { "fp" },
            mainPoster = { it.run() },
            writeSecureSettingsChecker = { true },
            adbWifiRestorer = {
                restoreCalls.incrementAndGet()
                val ok = allowRestore.get()
                if (ok) restoredSignal.countDown()
                ok
            },
            registerShizukuListeners = false,
        )

        assertTrue("Init must trigger dangling adb_wifi_enabled recovery", restoredSignal.await(1, TimeUnit.SECONDS))
        // Synchronize via blocking check to observe cleared preference state deterministically.
        runtime.recoverDanglingAdbWifiToggleIfNeeded()
        assertFalse(prefs.getBoolean(PrivilegedRuntime.KEY_SIMP_TOGGLED_ADB_WIFI, false))
        assertEquals(1, restoreCalls.get())

        // Subsequent recovery call when flag is false is a no-op.
        assertFalse(runtime.recoverDanglingAdbWifiToggleIfNeeded())
        assertEquals(1, restoreCalls.get())
    }

    @Test
    fun execShellCommandEnforcesTimeoutPromptlyAndCapsLargeOutputWithoutDeadlock() {
        // 1. Hung/sleeping child process ("sleep 30") with 200 ms timeout must abort well within < 1.5 s.
        val startNs = System.nanoTime()
        val timedOut = PrivilegedBroker.execShellCommand(arrayOf("sh", "-c", "sleep 30"), 200L)
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs)
        assertEquals(-1, timedOut.exitCode)
        assertEquals("Command timed out", timedOut.output)
        assertTrue(
            "Expected execShellCommand timeout in < 1500 ms, took ${elapsedMs} ms",
            elapsedMs < 1_500L,
        )

        // 2. Normal short command captures output and exit code accurately.
        val ok = PrivilegedBroker.execShellCommand(arrayOf("sh", "-c", "printf 'hello-simp'; exit 0"), 2_000L)
        assertEquals(0, ok.exitCode)
        assertEquals("hello-simp", ok.output)

        // 3. Large stdout (> 64 KiB) drains without pipe deadlock and caps retained buffer at 64 KiB.
        val chatty = PrivilegedBroker.execShellCommand(
            arrayOf("sh", "-c", "dd if=/dev/zero bs=1024 count=128 2>/dev/null | tr '\\0' 'x'"),
            4_000L,
        )
        assertEquals(0, chatty.exitCode)
        assertEquals(PrivilegedBroker.MAX_SHELL_OUTPUT_BYTES, chatty.output.length)
    }

    @Test
    fun buildBrokerShellCommandDetachesSessionCwdStdioAndEscapesSingleQuotes() {
        val trickyApkPath = "/data/app/~~o'connor \$HOME `id`==/com.anytech.simp-1/base.apk"
        val trickyNice = "com.anytech.simp:broker'1"
        val cmd = PrivilegedRuntime.buildBrokerShellCommand(
            apkPath = trickyApkPath,
            niceName = trickyNice,
            ownerPackage = "com.anytech.simp.dev",
            ownerUid = 10234,
            token = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
            apkFingerprint = "fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210",
        )

        assertTrue("Must ignore SIGHUP before backgrounding", cmd.contains("trap '' HUP"))
        assertTrue("Must detach cwd via cd /", cmd.contains("cd /"))
        assertTrue("Must detach session via setsid", cmd.contains("setsid"))
        assertTrue("Must include nohup fallback when setsid is unavailable", cmd.contains("nohup"))
        assertTrue("Must detach stdio via </dev/null >/dev/null 2>&1", cmd.contains("</dev/null >/dev/null 2>&1"))
        assertTrue("Must emit SIMP_BROKER_SPAWNED sentinel", cmd.contains("echo SIMP_BROKER_SPAWNED"))
        assertTrue(
            "Single quotes in APK path must be POSIX-escaped via '\\''",
            cmd.contains("'/data/app/~~o'\\''connor \$HOME `id`==/com.anytech.simp-1/base.apk'"),
        )
        assertTrue(
            "Single quotes in niceName must be POSIX-escaped via '\\''",
            cmd.contains("--nice-name='com.anytech.simp:broker'\\''1'"),
        )

        // Verify valid POSIX shell syntax (`sh -n`) and literal round-trip without expansion.
        val syntaxCheck = PrivilegedBroker.execShellCommand(arrayOf("sh", "-n", "-c", cmd), 2_000L)
        assertEquals("Generated command failed sh -n: ${syntaxCheck.output}", 0, syntaxCheck.exitCode)

        val roundTrip = PrivilegedBroker.execShellCommand(
            arrayOf("sh", "-c", "printf '%s' ${PrivilegedRuntime.shellSingleQuote(trickyApkPath)}"),
            2_000L,
        )
        assertEquals(0, roundTrip.exitCode)
        assertEquals(trickyApkPath, roundTrip.output)

        // Reject NUL bytes in shell arguments.
        var rejectedNul = false
        try {
            PrivilegedRuntime.shellSingleQuote("bad\u0000arg")
        } catch (_: IllegalArgumentException) {
            rejectedNul = true
        }
        assertTrue("NUL byte must be rejected", rejectedNul)
    }

    @Test
    fun adbWifiObserverRegistersBeforeFlipDetectsImmediateUntrustedResetAndUnregistersInFinally() {
        val prefs = InMemorySharedPreferences()
        val runtime = PrivilegedRuntime(
            appContext = null,
            prefsProvider = { prefs },
            apkFingerprintProvider = { "fp" },
            mainPoster = { it.run() },
            writeSecureSettingsChecker = { true },
            adbWifiRestorer = { true },
            registerShizukuListeners = false,
        )

        // 1. Observer fires synchronously inside setAdbWifiEnabled(1) when untrusted Wi-Fi resets 1 -> 0:
        //    must register observer BEFORE setAdbWifiEnabled(1), detect untrustedNetwork immediately,
        //    skip stalling for 18s mDNS timeout, and unregister observer in finally.
        val events1 = ArrayList<String>()
        val observerClosed1 = AtomicBoolean(false)
        val mdnsStarted1 = AtomicBoolean(false)
        var observerCallback1: (() -> Unit)? = null
        val adbWifiVal1 = AtomicInteger(0)
        val toggled1 = AtomicBoolean(false)

        val env1 = object : PrivilegedRuntime.AdbWifiEnvironment {
            override fun getAdbWifiEnabled(): Int = adbWifiVal1.get()
            override fun enableAdbPrerequisites() {
                events1.add("enablePrerequisites")
            }
            override fun setAdbWifiEnabled(enabled: Int): Boolean {
                events1.add("setAdbWifiEnabled($enabled)")
                // Simulate Android AdbDebuggingManager immediately resetting 1 -> 0 on untrusted Wi-Fi
                // BEFORE discoverConnectEndpoint would have started!
                adbWifiVal1.set(0)
                observerCallback1?.invoke()
                return true
            }
            override fun registerObserver(onChanged: () -> Unit): java.io.Closeable {
                events1.add("registerObserver")
                observerCallback1 = onChanged
                return java.io.Closeable {
                    events1.add("unregisterObserver")
                    observerClosed1.set(true)
                }
            }
            override fun startMdns(onEndpointFound: (String, Int) -> Unit): java.io.Closeable {
                mdnsStarted1.set(true)
                return java.io.Closeable {}
            }
        }

        val start1Ns = System.nanoTime()
        val outcome1 = runtime.prepareAdbWifiAndDiscoverEndpoint(
            env = env1,
            prefs = prefs,
            manageAdbWifiToggle = true,
            hasWriteSecureSettings = true,
            explicitPort = null,
            discoveryTimeoutMs = 18_000L,
            toggledWifiAdbOn = toggled1,
        )
        val elapsed1Ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start1Ns)
        assertNull(outcome1.endpoint)
        assertTrue("Untrusted Wi-Fi reset must be detected", outcome1.untrustedNetwork)
        assertTrue("Crash-safe toggle flag must be recorded before flip", toggled1.get())
        assertFalse("mDNS should not even start when already reset to 0", mdnsStarted1.get())
        assertTrue("Observer must be unregistered in finally", observerClosed1.get())
        assertTrue("Expected immediate return (< 500 ms), took ${elapsed1Ms} ms", elapsed1Ms < 500L)
        assertEquals(
            listOf("registerObserver", "enablePrerequisites", "setAdbWifiEnabled(1)", "unregisterObserver"),
            events1,
        )

        // 2. Silent post-flip reset (adb_wifi_enabled == 0 right after flip or 40ms into discovery WITHOUT
        //    ContentObserver notification) STILL short-circuits promptly and unregisters observer in finally.
        val observerClosed2 = AtomicBoolean(false)
        val mdnsClosed2 = AtomicBoolean(false)
        val adbWifiVal2 = AtomicInteger(0)
        val toggled2 = AtomicBoolean(false)
        val scheduler = java.util.concurrent.Executors.newSingleThreadScheduledExecutor()
        try {
            val env2 = object : PrivilegedRuntime.AdbWifiEnvironment {
                override fun getAdbWifiEnabled(): Int = adbWifiVal2.get()
                override fun enableAdbPrerequisites() {}
                override fun setAdbWifiEnabled(enabled: Int): Boolean {
                    adbWifiVal2.set(1)
                    // Reset silently 40 ms later without invoking observer callback.
                    scheduler.schedule({ adbWifiVal2.set(0) }, 40, TimeUnit.MILLISECONDS)
                    return true
                }
                override fun registerObserver(onChanged: () -> Unit): java.io.Closeable =
                    java.io.Closeable { observerClosed2.set(true) }
                override fun startMdns(onEndpointFound: (String, Int) -> Unit): java.io.Closeable =
                    java.io.Closeable { mdnsClosed2.set(true) }
            }

            val start2Ns = System.nanoTime()
            val outcome2 = runtime.prepareAdbWifiAndDiscoverEndpoint(
                env = env2,
                prefs = prefs,
                manageAdbWifiToggle = true,
                hasWriteSecureSettings = true,
                explicitPort = null,
                discoveryTimeoutMs = 18_000L,
                toggledWifiAdbOn = toggled2,
            )
            val elapsed2Ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start2Ns)
            assertNull(outcome2.endpoint)
            assertTrue("Early-discovery poll must detect silent adb_wifi_enabled reset", outcome2.untrustedNetwork)
            assertTrue("mDNS must be stopped in finally", mdnsClosed2.get())
            assertTrue("Observer must be unregistered in finally", observerClosed2.get())
            assertTrue("Expected fast detection (< 1000 ms), took ${elapsed2Ms} ms", elapsed2Ms < 1_000L)
        } finally {
            scheduler.shutdownNow()
        }

        // 3. Throwing during setAdbWifiEnabled(1) still unregisters observer in finally.
        val observerClosed3 = AtomicBoolean(false)
        val env3 = object : PrivilegedRuntime.AdbWifiEnvironment {
            override fun getAdbWifiEnabled(): Int = 0
            override fun enableAdbPrerequisites() {}
            override fun setAdbWifiEnabled(enabled: Int): Boolean {
                throw SecurityException("Simulated Settings.Global failure")
            }
            override fun registerObserver(onChanged: () -> Unit): java.io.Closeable =
                java.io.Closeable { observerClosed3.set(true) }
            override fun startMdns(onEndpointFound: (String, Int) -> Unit): java.io.Closeable =
                java.io.Closeable {}
        }
        var caught = false
        try {
            runtime.prepareAdbWifiAndDiscoverEndpoint(
                env = env3,
                prefs = prefs,
                manageAdbWifiToggle = true,
                hasWriteSecureSettings = true,
                explicitPort = null,
                discoveryTimeoutMs = 5_000L,
                toggledWifiAdbOn = AtomicBoolean(false),
            )
        } catch (_: SecurityException) {
            caught = true
        }
        assertTrue(caught)
        assertTrue("Observer must be unregistered in finally even on exception", observerClosed3.get())
    }

    @Test
    fun callProviderWithFallbackFallsThroughWhenAcquireOrCallThrowsAndClosesClient() {
        val fallbackReply = Bundle()

        // 1. acquire() throwing SecurityException falls through cleanly to callExternal().
        val fallbackCount1 = AtomicInteger(0)
        val res1 = SimpBrokerMain.callProviderWithFallback(
            object : SimpBrokerMain.ProviderClientOps<String> {
                override fun acquire(): String = throw SecurityException("Cross-user URI denied")
                override fun call(client: String): Bundle = error("unreachable")
                override fun close(client: String) = error("unreachable")
            },
            SimpBrokerMain.ExternalProviderFallback {
                fallbackCount1.incrementAndGet()
                fallbackReply
            },
        )
        assertSame(fallbackReply, res1)
        assertEquals(1, fallbackCount1.get())

        // 2. acquire() succeeds, call(client) throws IllegalArgumentException -> closes client & falls through.
        val closed2 = AtomicBoolean(false)
        val fallbackCount2 = AtomicInteger(0)
        val res2 = SimpBrokerMain.callProviderWithFallback(
            object : SimpBrokerMain.ProviderClientOps<String> {
                override fun acquire(): String = "fake-client"
                override fun call(client: String): Bundle = throw IllegalArgumentException("Unknown authority")
                override fun close(client: String) {
                    assertEquals("fake-client", client)
                    closed2.set(true)
                }
            },
            SimpBrokerMain.ExternalProviderFallback {
                fallbackCount2.incrementAndGet()
                fallbackReply
            },
        )
        assertTrue("Acquired client must be closed in finally when call() throws", closed2.get())
        assertSame(fallbackReply, res2)
        assertEquals(1, fallbackCount2.get())

        // 3. acquire() returning null falls through to callExternal().
        val fallbackCount3 = AtomicInteger(0)
        val res3 = SimpBrokerMain.callProviderWithFallback(
            object : SimpBrokerMain.ProviderClientOps<String?> {
                override fun acquire(): String? = null
                override fun call(client: String?): Bundle = error("unreachable")
                override fun close(client: String?) = error("unreachable")
            },
            SimpBrokerMain.ExternalProviderFallback {
                fallbackCount3.incrementAndGet()
                fallbackReply
            },
        )
        assertSame(fallbackReply, res3)
        assertEquals(1, fallbackCount3.get())

        // 4. Direct unstable client succeeding closes client and returns reply without calling fallback.
        val directReply = Bundle()
        val closed4 = AtomicBoolean(false)
        val fallbackCount4 = AtomicInteger(0)
        val res4 = SimpBrokerMain.callProviderWithFallback(
            object : SimpBrokerMain.ProviderClientOps<String> {
                override fun acquire(): String = "live-client"
                override fun call(client: String): Bundle = directReply
                override fun close(client: String) {
                    closed4.set(true)
                }
            },
            SimpBrokerMain.ExternalProviderFallback {
                fallbackCount4.incrementAndGet()
                fallbackReply
            },
        )
        assertTrue("Acquired client must be closed in finally on success", closed4.get())
        assertSame(directReply, res4)
        assertEquals(0, fallbackCount4.get())
    }

    class FakePermManager3Arg {
        var capturedArgs: List<Any>? = null
        fun grantRuntimePermission(pkg: String, perm: String, userId: Int) {
            capturedArgs = listOf(pkg, perm, userId)
        }
    }

    class FakePermManager4ArgAndroid15 {
        var capturedArgs: List<Any>? = null
        fun grantRuntimePermission(pkg: String, perm: String, persistentDeviceId: String, userId: Int) {
            capturedArgs = listOf(pkg, perm, persistentDeviceId, userId)
        }
    }

    class FakePermManagerIncompatible4Arg {
        var called = false

        @Suppress("UNUSED_PARAMETER")
        fun grantRuntimePermission(pkg: String, perm: String, flags: Int, userId: Int) {
            called = true
        }
    }

    @Test
    fun invokeGrantRuntimePermissionOnManagerVerifies3ArgAnd4ArgParameterTypes() {
        val mgr3 = FakePermManager3Arg()
        assertTrue(
            PrivilegedBroker.invokeGrantRuntimePermissionOnManager(
                mgr3,
                "com.anytech.simp",
                "android.permission.WRITE_SECURE_SETTINGS",
                10,
            ),
        )
        assertEquals(
            listOf("com.anytech.simp", "android.permission.WRITE_SECURE_SETTINGS", 10),
            mgr3.capturedArgs,
        )

        val mgr4 = FakePermManager4ArgAndroid15()
        assertTrue(
            PrivilegedBroker.invokeGrantRuntimePermissionOnManager(
                mgr4,
                "com.anytech.simp",
                "android.permission.WRITE_SECURE_SETTINGS",
                0,
            ),
        )
        assertEquals(
            listOf("com.anytech.simp", "android.permission.WRITE_SECURE_SETTINGS", "default:0", 0),
            mgr4.capturedArgs,
        )

        // Incompatible 4-arg OEM overload (String, String, int, int) must NOT be invoked with "default:0"!
        val mgrBad = FakePermManagerIncompatible4Arg()
        assertFalse(
            PrivilegedBroker.invokeGrantRuntimePermissionOnManager(
                mgrBad,
                "com.anytech.simp",
                "android.permission.WRITE_SECURE_SETTINGS",
                0,
            ),
        )
        assertFalse(mgrBad.called)
    }

    @Test
    fun privilegedBrokerTruncateFileEnforcesOwnerCallerSelfPackageOnoFollowSIsRegAndFinallyClose() {
        val ownerUid = 10234
        val ownerPkg = "com.anytech.simp.dev"
        val currentCallerUid = AtomicInteger(ownerUid)
        val openCount = AtomicInteger(0)
        val closeCount = AtomicInteger(0)
        val forceNonRegular = AtomicBoolean(false)
        val forceTruncateFailure = AtomicBoolean(false)

        val tempRoot = Files.createTempDirectory("simp-broker-trunc-test-")
        val privateSimpDir = Files.createDirectories(tempRoot.resolve("private_simp_data"))
        val publicDir = Files.createDirectories(tempRoot.resolve("public_dir"))
        try {
            val prefFile = privateSimpDir.resolve("PREF.xml")
            Files.write(prefFile, "<secret/>".toByteArray())

            val syscalls = object : PrivilegedBroker.TruncateSyscalls<FileChannel> {
                override fun callingUid(): Int = currentCallerUid.get()

                override fun readSymlinkTargetOrNull(path: String): String? {
                    val p = Paths.get(path)
                    return if (Files.isSymbolicLink(p)) Files.readSymbolicLink(p).toString() else null
                }

                override fun openWriteNoFollow(path: String): FileChannel {
                    val p = Paths.get(path)
                    // Real kernel O_NOFOLLOW check on final component:
                    if (Files.isSymbolicLink(p)) {
                        throw SecurityException("Refusing to truncate symbolic link (O_NOFOLLOW): $path")
                    }
                    if (Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) {
                        throw IllegalArgumentException("Cannot truncate a directory: $path")
                    }
                    val ch = FileChannel.open(p, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)
                    openCount.incrementAndGet()
                    return ch
                }

                override fun isRegularFile(handle: FileChannel): Boolean =
                    !forceNonRegular.get() && handle.isOpen

                override fun ftruncate(handle: FileChannel, size: Long) {
                    if (forceTruncateFailure.get()) {
                        throw java.io.IOException("Simulated EIO on ftruncate")
                    }
                    handle.truncate(size)
                }

                override fun close(handle: FileChannel) {
                    closeCount.incrementAndGet()
                    handle.close()
                }
            }

            val broker = PrivilegedBroker.createForTest(
                ownerUid,
                ownerPkg,
                syscalls,
                listOf(privateSimpDir.toString()),
            )

            val publicFile = publicDir.resolve("log.txt")
            Files.write(publicFile, "0123456789abcdef".toByteArray())

            // 1. Unauthorized caller UID -> SecurityException without opening FD
            currentCallerUid.set(10999)
            try {
                broker.truncateFile(publicFile.toString(), 4L)
                fail("Expected SecurityException for non-owner caller UID")
            } catch (_: SecurityException) {
            }
            assertEquals(0, openCount.get())
            currentCallerUid.set(ownerUid)

            // 2. Negative size & invalid paths (null, blank, relative, NUL byte, "/") -> IllegalArgumentException
            for (badCall in listOf<() -> Unit>(
                { broker.truncateFile(publicFile.toString(), -1L) },
                { broker.truncateFile(null, 0L) },
                { broker.truncateFile("   ", 0L) },
                { broker.truncateFile("relative/path.txt", 0L) },
                { broker.truncateFile("/tmp/bad\u0000path.txt", 0L) },
                { broker.truncateFile("/", 0L) },
                { broker.truncateFile("/a/..", 0L) },
            )) {
                try {
                    badCall()
                    fail("Expected IllegalArgumentException on invalid truncateFile arguments")
                } catch (_: IllegalArgumentException) {
                }
            }
            assertEquals(0, openCount.get())

            // 3. Lexical AND canonical self-package directory protection!
            val symlinkToPrivateDir = publicDir.resolve("sneaky_dir_link")
            Files.createSymbolicLink(symlinkToPrivateDir, privateSimpDir)
            val danglingSimpLink = publicDir.resolve("dangling_data_link")
            Files.createSymbolicLink(danglingSimpLink, Paths.get("/data/user/0/$ownerPkg/shared_prefs"))

            val forbiddenPaths = listOf(
                "/data/data/$ownerPkg",
                "/data/data/$ownerPkg/shared_prefs/PREF.xml",
                "/sdcard/../data/data/$ownerPkg/shared_prefs/PREF.xml",
                "/data/user/0/$ownerPkg/databases/journal.db",
                "/data/user/10/$ownerPkg/databases/journal.db",
                "/data/user_de/0/$ownerPkg/files/key",
                "/data/misc/profiles/cur/0/$ownerPkg/primary.prof",
                "/data/misc/profiles/ref/$ownerPkg/primary.prof",
                privateSimpDir.toString(),
                prefFile.toString(),
                symlinkToPrivateDir.resolve("PREF.xml").toString(),
                danglingSimpLink.resolve("PREF.xml").toString(),
            )
            for (forbidden in forbiddenPaths) {
                try {
                    broker.truncateFile(forbidden, 0L)
                    fail("Expected SecurityException on self-package path: $forbidden")
                } catch (_: SecurityException) {
                }
            }
            assertEquals("<secret/>", String(Files.readAllBytes(prefFile)))
            assertEquals(0, openCount.get())

            // 4. Final-component symlink pointing to a benign file MUST be rejected by O_NOFOLLOW!
            val finalSymlink = publicDir.resolve("link_to_log.txt")
            Files.createSymbolicLink(finalSymlink, publicFile)
            try {
                broker.truncateFile(finalSymlink.toString(), 2L)
                fail("Expected SecurityException when final path component is a symlink (O_NOFOLLOW)")
            } catch (_: SecurityException) {
            }
            // Also trailing-slash / "/." trick on final symlink MUST still be rejected!
            try {
                broker.truncateFile("$finalSymlink/.", 2L)
                fail("Expected SecurityException on final symlink with trailing /.")
            } catch (_: SecurityException) {
            }
            assertEquals(16L, Files.size(publicFile))

            // 5. Directory rejection + non-regular file (!S_ISREG) rejection still closes handle in finally!
            try {
                broker.truncateFile(publicDir.toString(), 0L)
                fail("Expected IllegalArgumentException when attempting to truncate a directory")
            } catch (_: IllegalArgumentException) {
            }

            forceNonRegular.set(true)
            try {
                broker.truncateFile(publicFile.toString(), 4L)
                fail("Expected IllegalArgumentException when fstat reports non-regular file")
            } catch (_: IllegalArgumentException) {
            } finally {
                forceNonRegular.set(false)
            }
            assertEquals("Open handle must be closed in finally on !S_ISREG", openCount.get(), closeCount.get())
            assertEquals(16L, Files.size(publicFile))

            // 6. Exception during ftruncate wraps as Binder-safe IllegalStateException and closes handle in finally!
            forceTruncateFailure.set(true)
            try {
                broker.truncateFile(publicFile.toString(), 4L)
                fail("Expected IllegalStateException when ftruncate fails")
            } catch (_: IllegalStateException) {
            } finally {
                forceTruncateFailure.set(false)
            }
            assertEquals("Open handle must be closed in finally on ftruncate failure", openCount.get(), closeCount.get())
            assertEquals(16L, Files.size(publicFile))

            // 7. Valid regular file truncation succeeds and closes handle cleanly!
            broker.truncateFile(publicFile.toString(), 6L)
            assertEquals(openCount.get(), closeCount.get())
            assertEquals("012345", String(Files.readAllBytes(publicFile)))

            broker.truncateFile(publicFile.toString(), 0L)
            assertEquals(openCount.get(), closeCount.get())
            assertEquals(0L, Files.size(publicFile))
        } finally {
            tempRoot.toFile().deleteRecursively()
        }
    }
}
