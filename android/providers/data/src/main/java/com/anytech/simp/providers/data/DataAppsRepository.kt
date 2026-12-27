package com.anytech.simp.providers.data

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import com.anytech.simp.privileged.PrivilegedRuntime
import com.google.gson.JsonArray
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonParser

internal data class InstalledAppSummary(
    val packageName: String,
    val labelProvider: () -> String,
    val versionName: String?,
    val versionCode: Long,
    val system: Boolean,
    val enabled: Boolean,
    val launchable: Boolean,
    val installedAt: Long,
    val updatedAt: Long,
)

internal interface AppsBackend {
    fun listInstalledPackages(): List<InstalledAppSummary>
    fun launchPackage(packageName: String): String?
    fun uninstallPackage(packageName: String, keepData: Boolean)
}

/**
 * Installed-application repository implementing `data.apps.{list,launch,uninstall}`
 * (`data.apps.install` streams directly through [DataStreamClient]).
 */
internal class DataAppsRepository(
    private val securityGuard: DataSecurityGuard,
    private val backend: AppsBackend,
) {
    fun list(cmd: AppsListCommand): JsonObject {
        val raw = backend.listInstalledPackages()
        val systemFiltered = if (cmd.includeSystem) {
            raw
        } else {
            raw.filter { !it.system }
        }

        // Sort deterministically by packageName BEFORE loading labels so non-query pages only
        // resolve labels for the <= limit items in the requested slice.
        val sorted = systemFiltered.sortedBy { it.packageName }

        val queryFiltered: List<Pair<InstalledAppSummary, String>> = if (cmd.query != null) {
            val q = cmd.query
            sorted.mapNotNull { app ->
                val pkgMatches = app.packageName.contains(q, ignoreCase = true)
                val resolvedLabel = app.labelProvider()
                if (pkgMatches || resolvedLabel.contains(q, ignoreCase = true)) {
                    app to resolvedLabel
                } else {
                    null
                }
            }
        } else {
            emptyList()
        }

        val totalMatching = if (cmd.query != null) queryFiltered.size else sorted.size
        val startIndex = cmd.offset.coerceAtMost(totalMatching)
        val endExclusive = (startIndex.toLong() + cmd.limit.toLong()).coerceAtMost(totalMatching.toLong()).toInt()

        val appsJson = JsonArray()
        var truncated = false
        val byteBudget = DataValidation.MAX_INNER_RESULT_BYTES - 512
        var runningBytes = 2 // "[]"

        for (idx in startIndex until endExclusive) {
            val (app, label) = if (cmd.query != null) {
                queryFiltered[idx]
            } else {
                val item = sorted[idx]
                item to item.labelProvider()
            }
            val itemJson = toJson(app, label)
            val itemBytes = DataValidation.utf8ByteLength(itemJson) + (if (appsJson.size() > 0) 1 else 0)
            if (appsJson.size() > 0 && runningBytes + itemBytes > byteBudget) {
                truncated = true
                break
            }
            if (appsJson.size() == 0 && runningBytes + itemBytes > DataValidation.MAX_INNER_RESULT_BYTES) {
                truncated = true
                break
            }
            appsJson.add(itemJson)
            runningBytes += itemBytes
        }

        val count = appsJson.size()
        val hasMore = truncated || (startIndex + count < totalMatching)

        return JsonObject().apply {
            add("apps", appsJson)
            addProperty("count", count)
            addProperty("offset", cmd.offset)
            addProperty("limit", cmd.limit)
            addProperty("hasMore", hasMore)
            addProperty("truncated", truncated)
        }
    }

    fun launch(cmd: AppsLaunchCommand): JsonObject {
        val activity = backend.launchPackage(cmd.packageName)
        return JsonObject().apply {
            addProperty("launched", true)
            addProperty("packageName", cmd.packageName)
            if (!activity.isNullOrEmpty()) {
                addProperty("activity", activity)
            }
        }
    }

    fun uninstall(cmd: AppsUninstallCommand): JsonObject {
        securityGuard.assertNotSelfPackage(cmd.packageName, "uninstall")
        backend.uninstallPackage(cmd.packageName, cmd.keepData)
        return JsonObject().apply {
            addProperty("uninstalled", true)
            addProperty("packageName", cmd.packageName)
            addProperty("keepData", cmd.keepData)
        }
    }

    private fun toJson(app: InstalledAppSummary, label: String): JsonObject = JsonObject().apply {
        addProperty("packageName", app.packageName)
        addProperty("label", label)
        if (app.versionName != null) {
            addProperty("versionName", app.versionName)
        } else {
            add("versionName", JsonNull.INSTANCE)
        }
        addProperty("versionCode", app.versionCode)
        addProperty("system", app.system)
        addProperty("enabled", app.enabled)
        addProperty("launchable", app.launchable)
        addProperty("installedAt", app.installedAt)
        addProperty("updatedAt", app.updatedAt)
    }
}

internal class AndroidAppsBackend(
    private val context: Context,
    private val privilegedRuntime: PrivilegedRuntime,
) : AppsBackend {

    override fun listInstalledPackages(): List<InstalledAppSummary> {
        val pm = context.packageManager
        val launchIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val launchableSet = queryLaunchablePackages(pm, launchIntent)

        val packages = getInstalledPackagesCompat(pm)
        val summaries = ArrayList<InstalledAppSummary>(packages.size)
        for (pkgInfo in packages) {
            val pkgName: String? = pkgInfo.packageName
            if (pkgName.isNullOrEmpty()) continue
            val appInfo = pkgInfo.applicationInfo
            val isSystem = appInfo != null && (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0
            val isEnabled = appInfo?.enabled ?: true
            val verCode = getLongVersionCodeCompat(pkgInfo)

            summaries.add(
                InstalledAppSummary(
                    packageName = pkgName,
                    labelProvider = {
                        try {
                            appInfo?.loadLabel(pm)?.toString()?.takeIf { it.isNotEmpty() } ?: pkgName
                        } catch (_: Throwable) {
                            pkgName
                        }
                    },
                    versionName = pkgInfo.versionName,
                    versionCode = verCode,
                    system = isSystem,
                    enabled = isEnabled,
                    launchable = launchableSet.contains(pkgName),
                    installedAt = pkgInfo.firstInstallTime,
                    updatedAt = pkgInfo.lastUpdateTime,
                )
            )
        }
        return summaries
    }

    override fun launchPackage(packageName: String): String? {
        val pm = context.packageManager
        val intent = pm.getLaunchIntentForPackage(packageName)
        if (intent == null) {
            val exists = try {
                getPackageInfoCompat(pm, packageName)
                true
            } catch (_: PackageManager.NameNotFoundException) {
                false
            }
            if (!exists) {
                throw IllegalArgumentException("Package is not installed: $packageName")
            }
            throw IllegalStateException("Package has no launchable main activity: $packageName")
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        val component = intent.component
        val activityName = component?.className
        val broker = privilegedRuntime.getBroker() ?: privilegedRuntime.awaitOrGetBroker(2_000L)
        if (broker != null && component != null && !activityName.isNullOrEmpty()) {
            val rawReply = broker.launchComponent(component.packageName, activityName)
            val parsed = try {
                JsonParser.parseString(rawReply).asJsonObject
            } catch (_: Throwable) {
                throw IllegalStateException("Malformed response from PrivilegedBroker.launchComponent")
            }
            val status = parsed.get("status")?.takeIf { it.isJsonPrimitive }?.asString
            if (status != "launched") {
                val err = parsed.get("error")?.takeIf { it.isJsonPrimitive }?.asString
                    ?: "Failed to launch package: $packageName"
                throw IllegalStateException(err)
            }
            return activityName
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && !canStartActivityFromCurrentProcess()) {
            throw IllegalStateException(
                "privilege_unavailable: Background activity launch on Android 10+ requires Privileged broker (uid 2000) or SIMP in foreground"
            )
        }
        context.startActivity(intent)
        return activityName
    }

    private fun canStartActivityFromCurrentProcess(): Boolean {
        try {
            if (Settings.canDrawOverlays(context)) return true
        } catch (_: Throwable) {
        }
        return try {
            val info = ActivityManager.RunningAppProcessInfo()
            ActivityManager.getMyMemoryState(info)
            info.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
        } catch (_: Throwable) {
            false
        }
    }

    override fun uninstallPackage(packageName: String, keepData: Boolean) {
        val broker = privilegedRuntime.awaitOrGetBroker(4_500L)
            ?: throw IllegalStateException(
                "privilege_unavailable: Privileged broker (uid 2000) is required for package uninstallation"
            )
        val rawReply = broker.uninstallPackage(packageName, keepData)
        val parsed = try {
            JsonParser.parseString(rawReply).asJsonObject
        } catch (_: Throwable) {
            throw IllegalStateException("Malformed response from PrivilegedBroker.uninstallPackage")
        }
        val status = parsed.get("status")?.takeIf { it.isJsonPrimitive }?.asString
        if (status != "uninstalled") {
            val err = parsed.get("error")?.takeIf { it.isJsonPrimitive }?.asString
                ?: "Package uninstall failed"
            throw IllegalStateException(err)
        }
    }

    @Suppress("DEPRECATION")
    private fun queryLaunchablePackages(pm: PackageManager, intent: Intent): Set<String> {
        val resolves = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0L))
        } else {
            pm.queryIntentActivities(intent, 0)
        }
        val set = HashSet<String>(resolves.size)
        for (ri in resolves) {
            ri.activityInfo?.packageName?.let { set.add(it) }
        }
        return set
    }

    @Suppress("DEPRECATION")
    private fun getInstalledPackagesCompat(pm: PackageManager): List<PackageInfo> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getInstalledPackages(PackageManager.PackageInfoFlags.of(0L))
        } else {
            pm.getInstalledPackages(0)
        }

    @Suppress("DEPRECATION")
    private fun getPackageInfoCompat(pm: PackageManager, packageName: String): PackageInfo =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0L))
        } else {
            pm.getPackageInfo(packageName, 0)
        }

    @Suppress("DEPRECATION")
    private fun getLongVersionCodeCompat(info: PackageInfo): Long =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.longVersionCode
        } else {
            info.versionCode.toLong()
        }
}
