package com.anytech.simp.providers.data

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import java.io.IOException

/** Non-streaming `data.files.{list,stat,mkdir,delete}` operations over [DataFileSystem]. */
internal class DataFilesRepository(
    private val securityGuard: DataSecurityGuard,
    private val fsProvider: () -> DataFileSystem,
) {
    companion object {
        private const val MAX_RECURSIVE_DELETE_DEPTH = 256

        internal fun parentPosixPath(normalizedPath: String): String? {
            if (normalizedPath == "/" || normalizedPath.isEmpty()) return null
            val lastSlash = normalizedPath.lastIndexOf('/')
            return if (lastSlash <= 0) "/" else normalizedPath.substring(0, lastSlash)
        }
    }

    fun list(cmd: FilesListCommand): JsonObject {
        val fs = fsProvider()
        val normalized = securityGuard.assertPathAllowed(cmd.path, fs)
        val dir = fs.getFile(normalized)
        if (!dir.existsOrSymlink()) {
            throw IllegalArgumentException("Directory does not exist: ${cmd.path}")
        }
        if (!dir.isDirectory()) {
            throw IllegalArgumentException("Path is not a directory: ${cmd.path}")
        }

        val rawChildren = dir.listFiles()
            ?: throw IOException("Unable to list directory (permission denied or I/O error): ${cmd.path}")
        val sorted = rawChildren.sortedBy { it.name }

        val entries = JsonArray()
        var truncated = false
        val startIndex = cmd.offset.coerceAtMost(sorted.size)
        val endExclusive = (startIndex.toLong() + cmd.limit.toLong()).coerceAtMost(sorted.size.toLong()).toInt()

        // Reserve 512 bytes plus the exact JSON-escaped UTF-8 byte length of cmd.path (which can
        // expand up to 6x on control/HTML-escaped characters) inside the 100 KiB inner budget.
        val escapedPathJsonBytes = DataValidation.utf8ByteLength(JsonPrimitive(cmd.path))
        val entriesByteBudget = (DataValidation.MAX_INNER_RESULT_BYTES - 512 - escapedPathJsonBytes)
            .coerceAtLeast(0)
        var runningBytes = 2 // "[]"

        for (idx in startIndex until endExclusive) {
            val child = sorted[idx]
            val itemJson = formatChildEntry(normalized, child)
            val itemBytes = DataValidation.utf8ByteLength(itemJson) + (if (entries.size() > 0) 1 else 0)
            if (runningBytes + itemBytes > entriesByteBudget) {
                truncated = true
                break
            }
            entries.add(itemJson)
            runningBytes += itemBytes
        }

        val count = entries.size()
        val hasMore = truncated || (startIndex + count < sorted.size)

        return JsonObject().apply {
            addProperty("path", cmd.path)
            add("entries", entries)
            addProperty("count", count)
            addProperty("offset", cmd.offset)
            addProperty("limit", cmd.limit)
            addProperty("hasMore", hasMore)
            addProperty("truncated", truncated)
        }
    }

    private fun formatChildEntry(parentNormalized: String, child: DataFileNode): JsonObject {
        val childPath = if (parentNormalized == "/") {
            "/${child.name}"
        } else {
            "$parentNormalized/${child.name}"
        }
        val type = child.entryType()
        // Never leak metadata through a child symlink pointing into SIMP's own private directory.
        val blockedSymlinkTarget = (type == "symlink") && securityGuard.pointsIntoSimpPrivateDir(child)
        val size = if (!blockedSymlinkTarget && type == "file") child.length() else 0L
        val modifiedAt = if (!blockedSymlinkTarget) child.lastModified() else 0L
        val readable = !blockedSymlinkTarget && child.canRead()
        val writable = !blockedSymlinkTarget && child.canWrite()

        return JsonObject().apply {
            addProperty("name", child.name)
            addProperty("path", childPath)
            addProperty("type", type)
            addProperty("size", size)
            addProperty("modifiedAt", modifiedAt)
            addProperty("readable", readable)
            addProperty("writable", writable)
        }
    }

    fun stat(cmd: FilesStatCommand): JsonObject {
        val fs = fsProvider()
        val normalized = securityGuard.assertPathAllowed(cmd.path, fs)
        val node = fs.getFile(normalized)
        if (!node.existsOrSymlink()) {
            return JsonObject().apply {
                addProperty("path", cmd.path)
                addProperty("exists", false)
            }
        }

        val canonical = try {
            DataValidation.normalizePosixPath(node.canonicalPath())
        } catch (_: IOException) {
            null
        }
        if (canonical != null && securityGuard.isSimpPrivatePath(canonical)) {
            throw SecurityException("Access to SIMP private app data directory is forbidden")
        }

        val type = node.entryType()
        return JsonObject().apply {
            addProperty("path", cmd.path)
            addProperty("exists", true)
            addProperty("type", type)
            addProperty("size", if (type == "file") node.length() else 0L)
            addProperty("modifiedAt", node.lastModified())
            addProperty("readable", node.canRead())
            addProperty("writable", node.canWrite())
            if (canonical != null) {
                addProperty("canonicalPath", canonical)
            }
        }
    }

    fun mkdir(cmd: FilesMkdirCommand): JsonObject {
        val fs = fsProvider()
        val normalized = securityGuard.assertPathAllowed(cmd.path, fs)
        val node = fs.getFile(normalized)

        val created = if (cmd.parents) {
            if (node.isDirectory()) {
                false
            } else if (node.existsOrSymlink()) {
                throw IOException("Path already exists and is not a directory: ${cmd.path}")
            } else {
                val ok = node.mkdirs()
                if (!ok && !node.isDirectory()) {
                    throw IOException("Unable to create directory: ${cmd.path}")
                }
                true
            }
        } else {
            if (node.existsOrSymlink()) {
                throw IOException("Target path already exists: ${cmd.path}")
            }
            val parentPath = parentPosixPath(normalized)
            if (parentPath != null) {
                val parentNode = fs.getFile(parentPath)
                if (!parentNode.isDirectory()) {
                    throw IOException("Parent directory does not exist: $parentPath")
                }
            }
            if (!node.mkdir()) {
                throw IOException("Unable to create directory: ${cmd.path}")
            }
            true
        }

        // Re-verify canonical path after creation against TOCTOU symlink swaps.
        securityGuard.assertPathAllowed(normalized, fs)

        return JsonObject().apply {
            addProperty("path", cmd.path)
            addProperty("created", created)
        }
    }

    fun delete(cmd: FilesDeleteCommand): JsonObject {
        val fs = fsProvider()
        val normalized = securityGuard.assertDeleteAllowed(cmd.path, cmd.recursive, fs)
        val node = fs.getFile(normalized)

        if (!node.existsOrSymlink()) {
            return JsonObject().apply {
                addProperty("path", cmd.path)
                addProperty("deleted", false)
            }
        }

        // Always check isSymlink() BEFORE isDirectory() so a symlink to a directory is unlinked
        // directly without ever recursing into the target directory.
        if (node.isSymlink()) {
            if (!node.delete()) {
                throw IOException("Unable to delete symlink: ${cmd.path}")
            }
            return JsonObject().apply {
                addProperty("path", cmd.path)
                addProperty("deleted", true)
            }
        }

        if (node.isDirectory()) {
            val children = node.listFiles()
                ?: throw IOException("Unable to read directory for deletion: ${cmd.path}")
            if (!cmd.recursive) {
                if (children.isNotEmpty()) {
                    throw IOException("Directory is not empty (set recursive=true to delete contents): ${cmd.path}")
                }
                if (!node.delete()) {
                    throw IOException("Unable to delete directory: ${cmd.path}")
                }
            } else {
                deleteRecursivelyNoFollow(node, fs, depth = 0)
            }
        } else {
            if (!node.delete()) {
                throw IOException("Unable to delete file: ${cmd.path}")
            }
        }

        return JsonObject().apply {
            addProperty("path", cmd.path)
            addProperty("deleted", true)
        }
    }

    private fun deleteRecursivelyNoFollow(node: DataFileNode, fs: DataFileSystem, depth: Int) {
        if (depth > MAX_RECURSIVE_DELETE_DEPTH) {
            throw IOException("Directory nesting exceeds maximum delete depth ($MAX_RECURSIVE_DELETE_DEPTH)")
        }
        // CRITICAL: check isSymlink() BEFORE isDirectory() — never follow a directory symlink!
        if (node.isSymlink()) {
            if (!node.delete()) {
                throw IOException("Unable to unlink symbolic link: ${node.path}")
            }
            return
        }
        if (securityGuard.isSimpPrivatePath(node.path)) {
            throw SecurityException("Refusing to delete inside SIMP private app data directory")
        }
        if (node.isDirectory()) {
            val children = node.listFiles()
                ?: throw IOException("Unable to list directory during recursive delete: ${node.path}")
            for (child in children) {
                deleteRecursivelyNoFollow(child, fs, depth + 1)
            }
        }
        if (!node.delete() && node.existsOrSymlink()) {
            throw IOException("Unable to delete entry: ${node.path}")
        }
    }
}
