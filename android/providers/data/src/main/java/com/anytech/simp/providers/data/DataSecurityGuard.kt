package com.anytech.simp.providers.data

import android.annotation.SuppressLint
import android.content.Context
import java.io.File
import java.io.IOException

/**
 * Fail-closed self-protection guard for `data.files.*` and `data.apps.*` (`spec/modules/data/README.md`).
 *
 * Enforces:
 * 1. SIMP private app data directory isolation (`/data/data/<pkg>`, `/data/user/<any>/<pkg>`,
 *    `/data/user_de/<any>/<pkg>`, `/data/misc/profiles/.../<pkg>`, `Context.dataDir`,
 *    `deviceProtectedStorageContext.dataDir`) both lexically and after canonical/symlink resolution
 *    across target paths and every existing ancestor component.
 * 2. Protected top-level root deletion rejection on `data.files.delete` (both lexically and
 *    after canonical path resolution).
 * 3. Self-package protection rejecting `install` and `uninstall` of SIMP's own `packageName`.
 */
@SuppressLint("SdCardPath")
internal class DataSecurityGuard(
    val selfPackage: String,
    extraProtectedDirs: Collection<String> = emptyList(),
) {
    private val escapedPkg = Regex.escape(selfPackage)
    private val userDataRegex = Regex("^/data/user/[^/]+/$escapedPkg(?:/.*)?$")
    private val userDeDataRegex = Regex("^/data/user_de/[^/]+/$escapedPkg(?:/.*)?$")
    private val profileRegex = Regex("^/data/misc/profiles/(?:cur/[^/]+|ref)/$escapedPkg(?:/.*)?$")
    private val exactProtectedPrefixes: Set<String>

    init {
        require(selfPackage.isNotBlank()) { "selfPackage is required" }
        val prefixes = LinkedHashSet<String>()
        prefixes.add("/data/data/$selfPackage")
        for (raw in extraProtectedDirs) {
            if (raw.isNotBlank() && raw.startsWith("/")) {
                val norm = DataValidation.normalizePosixPath(raw)
                if (norm != "/") {
                    prefixes.add(norm)
                }
                try {
                    val canon = DataValidation.normalizePosixPath(File(raw).canonicalPath)
                    if (canon != "/") {
                        prefixes.add(canon)
                    }
                } catch (_: IOException) {
                }
            }
        }
        exactProtectedPrefixes = prefixes
    }

    companion object {
        fun fromContext(context: Context): DataSecurityGuard {
            val appCtx = context.applicationContext ?: context
            val dirs = ArrayList<String>(4)
            appCtx.dataDir?.absolutePath?.let { dirs.add(it) }
            appCtx.createDeviceProtectedStorageContext()?.dataDir?.absolutePath?.let { dirs.add(it) }
            return DataSecurityGuard(appCtx.packageName, dirs)
        }
    }

    fun isSimpPrivatePath(rawOrNormalizedPath: String): Boolean {
        if (rawOrNormalizedPath.isEmpty()) return false
        val norm = if (rawOrNormalizedPath.startsWith("/")) {
            DataValidation.normalizePosixPath(rawOrNormalizedPath)
        } else {
            return false
        }
        for (prefix in exactProtectedPrefixes) {
            if (norm == prefix || norm.startsWith("$prefix/")) {
                return true
            }
        }
        return userDataRegex.matches(norm) ||
            userDeDataRegex.matches(norm) ||
            profileRegex.matches(norm)
    }

    fun assertNotSelfPackage(packageName: String, operation: String) {
        if (packageName == selfPackage) {
            throw SecurityException("Refusing to $operation SIMP's own package: $selfPackage")
        }
    }

    /**
     * Verifies [rawPath] and every existing or symlink ancestor prefix resolve outside SIMP's
     * private app data directories, returning the lexically normalized POSIX path.
     */
    fun assertPathAllowed(rawPath: String, fs: DataFileSystem): String {
        val normalized = DataValidation.normalizePosixPath(rawPath)
        if (isSimpPrivatePath(normalized)) {
            throw SecurityException("Access to SIMP private app data directory is forbidden")
        }

        if (normalized == "/") {
            return normalized
        }

        // Walk every ancestor prefix from top to bottom (/a, /a/b, /a/b/c) so a symlink at any
        // depth pointing into SIMP's private dir (even with non-existent child segments!) is caught.
        val segments = normalized.split('/').filter { it.isNotEmpty() }
        val prefixBuilder = StringBuilder()
        for (i in segments.indices) {
            prefixBuilder.append('/').append(segments[i])
            val prefixPath = prefixBuilder.toString()
            if (isSimpPrivatePath(prefixPath)) {
                throw SecurityException("Access to SIMP private app data directory is forbidden")
            }

            val prefixNode = fs.getFile(prefixPath)
            if (prefixNode.existsOrSymlink()) {
                val canonPrefix = try {
                    DataValidation.normalizePosixPath(prefixNode.canonicalPath())
                } catch (ioe: IOException) {
                    // Fail closed if an existing symlink cannot be safely canonicalized (e.g. ELOOP).
                    throw SecurityException("Unable to verify canonical target for path: $prefixPath", ioe)
                }
                if (isSimpPrivatePath(canonPrefix)) {
                    throw SecurityException("Access to SIMP private app data directory via symlink is forbidden")
                }

                if (i + 1 < segments.size) {
                    val remainingSuffix = "/" + segments.subList(i + 1, segments.size).joinToString("/")
                    val effectiveTarget = DataValidation.normalizePosixPath(
                        (if (canonPrefix == "/") "" else canonPrefix) + remainingSuffix
                    )
                    if (isSimpPrivatePath(effectiveTarget)) {
                        throw SecurityException("Access to SIMP private app data directory via symlink is forbidden")
                    }
                }
            }
        }
        return normalized
    }

    fun pointsIntoSimpPrivateDir(node: DataFileNode): Boolean {
        if (isSimpPrivatePath(node.path)) return true
        return try {
            val canon = DataValidation.normalizePosixPath(node.canonicalPath())
            isSimpPrivatePath(canon)
        } catch (_: Throwable) {
            true
        }
    }

    fun assertDeleteAllowed(rawPath: String, recursive: Boolean, fs: DataFileSystem): String {
        val normalized = assertPathAllowed(rawPath, fs)
        if (normalized == "/" || (recursive && DataValidation.PROTECTED_DELETE_ROOTS.contains(normalized))) {
            throw SecurityException("Refusing to delete protected root path: $normalized")
        }

        val node = fs.getFile(normalized)
        if (node.existsOrSymlink()) {
            val canonical = try {
                DataValidation.normalizePosixPath(node.canonicalPath())
            } catch (_: IOException) {
                null
            }
            if (canonical != null) {
                if (isSimpPrivatePath(canonical)) {
                    throw SecurityException("Access to SIMP private app data directory is forbidden")
                }
                if (!node.isSymlink() && canonical == "/") {
                    throw SecurityException("Refusing to delete root path")
                }
                if (recursive && DataValidation.PROTECTED_DELETE_ROOTS.contains(canonical)) {
                    throw SecurityException("Refusing to recursively delete protected root path: $canonical")
                }
            }
        }
        return normalized
    }
}
