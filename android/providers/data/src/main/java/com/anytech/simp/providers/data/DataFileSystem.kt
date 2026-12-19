package com.anytech.simp.providers.data

import android.os.IBinder
import com.anytech.simp.privileged.IPrivilegedBroker
import com.topjohnwu.superuser.nio.ExtendedFile
import com.topjohnwu.superuser.nio.FileSystemManager
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.util.concurrent.TimeUnit

internal interface DataFileNode {
    val path: String
    val name: String
    fun exists(): Boolean
    fun isSymlink(): Boolean
    fun existsOrSymlink(): Boolean = isSymlink() || exists()
    fun isDirectory(): Boolean
    fun isFile(): Boolean
    fun entryType(): String = when {
        isSymlink() -> "symlink"
        isDirectory() -> "directory"
        isFile() -> "file"
        else -> "other"
    }
    fun length(): Long
    fun lastModified(): Long
    fun canRead(): Boolean
    fun canWrite(): Boolean
    @Throws(IOException::class)
    fun canonicalPath(): String
    fun listFiles(): List<DataFileNode>?
    fun mkdir(): Boolean
    fun mkdirs(): Boolean
    fun delete(): Boolean
    fun renameTo(dest: DataFileNode): Boolean
    @Throws(IOException::class)
    fun atomicCommitCreateNew(dest: DataFileNode): Boolean
    @Throws(IOException::class)
    fun newInputStream(): InputStream
    @Throws(IOException::class)
    fun newOutputStream(append: Boolean = false): OutputStream
    @Throws(IOException::class)
    fun truncate(size: Long)
    fun awaitSize(expectedBytes: Long, timeoutMs: Long = 2_500L): Boolean
}

internal interface DataFileSystem {
    val isPrivileged: Boolean
    fun getFile(path: String): DataFileNode
    fun getFile(parent: String, child: String): DataFileNode
}

/**
 * Production Android [DataFileSystem] backed by `com.github.topjohnwu.libsu:nio:6.0.0`
 * ([FileSystemManager.getRemote] under `uid 2000` or [FileSystemManager.getLocal]).
 *
 * Privileged truncation routes through owner-gated [IPrivilegedBroker.truncateFile] rather than
 * `libsu`'s root-only `RemoteFileChannel` (which creates a named FIFO inside SIMP's private app
 * cache directory that `uid 2000` `com.android.shell` cannot open under SELinux `app_data_file`).
 */
internal class LibsuDataFileSystem(
    private val manager: FileSystemManager,
    override val isPrivileged: Boolean,
    private val broker: IPrivilegedBroker? = null,
) : DataFileSystem {

    companion object {
        fun local(): LibsuDataFileSystem =
            LibsuDataFileSystem(FileSystemManager.getLocal(), isPrivileged = false, broker = null)

        fun remoteOrNull(fsBinder: IBinder?, broker: IPrivilegedBroker?): LibsuDataFileSystem? {
            if (fsBinder == null || broker == null || !fsBinder.pingBinder()) return null
            return try {
                LibsuDataFileSystem(
                    manager = FileSystemManager.getRemote(fsBinder),
                    isPrivileged = true,
                    broker = broker,
                )
            } catch (_: Throwable) {
                null
            }
        }
    }

    override fun getFile(path: String): DataFileNode =
        LibsuNode(manager, manager.getFile(path), isPrivileged, broker)

    override fun getFile(parent: String, child: String): DataFileNode =
        LibsuNode(manager, manager.getFile(parent, child), isPrivileged, broker)

    private class LibsuNode(
        private val manager: FileSystemManager,
        val delegate: ExtendedFile,
        private val isPrivileged: Boolean,
        private val broker: IPrivilegedBroker?,
    ) : DataFileNode {
        override val path: String get() = delegate.path
        override val name: String get() = delegate.name
        override fun exists(): Boolean = delegate.exists()
        override fun isSymlink(): Boolean = delegate.isSymlink
        override fun isDirectory(): Boolean = delegate.isDirectory
        override fun isFile(): Boolean = delegate.isFile
        override fun length(): Long = delegate.length()
        override fun lastModified(): Long = delegate.lastModified()
        override fun canRead(): Boolean = delegate.canRead()
        override fun canWrite(): Boolean = delegate.canWrite()
        override fun canonicalPath(): String = delegate.canonicalPath

        override fun listFiles(): List<DataFileNode>? =
            delegate.listFiles()?.map { LibsuNode(manager, it, isPrivileged, broker) }

        override fun mkdir(): Boolean = delegate.mkdir()
        override fun mkdirs(): Boolean = delegate.mkdirs()
        override fun delete(): Boolean = delegate.delete()

        override fun renameTo(dest: DataFileNode): Boolean {
            val target = (dest as? LibsuNode)?.delegate ?: File(dest.path)
            return delegate.renameTo(target)
        }

        override fun atomicCommitCreateNew(dest: DataFileNode): Boolean {
            val target = (dest as? LibsuNode)?.delegate
                ?: throw IllegalArgumentException("Mismatched DataFileNode backend")
            // First try kernel-atomic POSIX hardlink (returns false on EEXIST without overwriting).
            try {
                val linked = target.createNewLink(delegate.path)
                if (linked) {
                    delegate.delete()
                    return true
                }
                if (target.isSymlink || target.exists()) {
                    return false
                }
            } catch (_: IOException) {
                // FUSE / emulated storage (/sdcard) rejects link(2) with EPERM/EXDEV; fall back
                // to non-existence check + rename in the same directory.
            }
            if (target.isSymlink || target.exists()) {
                return false
            }
            return delegate.renameTo(target)
        }

        override fun newInputStream(): InputStream = delegate.newInputStream()

        override fun newOutputStream(append: Boolean): OutputStream = delegate.newOutputStream(append)

        override fun truncate(size: Long) {
            if (size < 0L) {
                throw IllegalArgumentException("Negative truncate size: $size")
            }
            val resolvedPath = if (delegate.isSymlink) {
                delegate.canonicalPath
            } else {
                try {
                    delegate.canonicalPath
                } catch (_: IOException) {
                    delegate.path
                }
            }
            if (isPrivileged) {
                val activeBroker = broker
                    ?: throw IOException("Privileged broker unavailable for file truncation")
                try {
                    activeBroker.truncateFile(resolvedPath, size)
                } catch (se: SecurityException) {
                    throw se
                } catch (iae: IllegalArgumentException) {
                    throw iae
                } catch (t: Throwable) {
                    throw IOException(t.message ?: "Privileged truncateFile failed", t)
                }
            } else {
                RandomAccessFile(resolvedPath, "rw").use { raf ->
                    raf.channel.truncate(size)
                }
            }
        }

        override fun awaitSize(expectedBytes: Long, timeoutMs: Long): Boolean {
            if (delegate.exists() && delegate.length() == expectedBytes) {
                return true
            }
            val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs.coerceAtLeast(0L))
            while (System.nanoTime() < deadlineNs) {
                if (delegate.exists() && delegate.length() == expectedBytes) {
                    return true
                }
                try {
                    Thread.sleep(10L)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
            return delegate.exists() && delegate.length() == expectedBytes
        }
    }
}
