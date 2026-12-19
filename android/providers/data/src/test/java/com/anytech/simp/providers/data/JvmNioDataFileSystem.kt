package com.anytech.simp.providers.data

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.channels.FileChannel
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption

/**
 * Pure-JVM `java.nio.file.Files` [DataFileSystem] supporting real POSIX symlinks (including
 * dangling symlinks) in host unit tests without Android `android.system.Os` stubs.
 */
internal class JvmNioDataFileSystem(
    override val isPrivileged: Boolean = false,
) : DataFileSystem {

    override fun getFile(path: String): DataFileNode = JvmNioNode(Paths.get(path))

    override fun getFile(parent: String, child: String): DataFileNode =
        JvmNioNode(Paths.get(parent, child))

    private class JvmNioNode(val nioPath: Path) : DataFileNode {
        override val path: String get() = nioPath.toString()
        override val name: String get() = nioPath.fileName?.toString() ?: ""

        override fun exists(): Boolean = Files.exists(nioPath)
        override fun isSymlink(): Boolean = Files.isSymbolicLink(nioPath)
        override fun isDirectory(): Boolean = Files.isDirectory(nioPath)
        override fun isFile(): Boolean = Files.isRegularFile(nioPath)

        override fun length(): Long = try {
            if (Files.isRegularFile(nioPath)) Files.size(nioPath) else 0L
        } catch (_: IOException) {
            0L
        }

        override fun lastModified(): Long = try {
            Files.getLastModifiedTime(nioPath, LinkOption.NOFOLLOW_LINKS).toMillis()
        } catch (_: IOException) {
            0L
        }

        override fun canRead(): Boolean = Files.isReadable(nioPath)
        override fun canWrite(): Boolean = Files.isWritable(nioPath)

        override fun canonicalPath(): String = resolveSymlinksLexicallyAndPhysically(nioPath)

        override fun listFiles(): List<DataFileNode>? {
            if (!Files.isDirectory(nioPath)) return null
            return try {
                Files.list(nioPath).use { stream ->
                    val out = ArrayList<DataFileNode>()
                    val it = stream.iterator()
                    while (it.hasNext()) {
                        out.add(JvmNioNode(it.next()))
                    }
                    out
                }
            } catch (_: IOException) {
                null
            }
        }

        override fun mkdir(): Boolean = try {
            val parent = nioPath.parent
            if (parent != null && !Files.isDirectory(parent)) {
                false
            } else if (existsOrSymlink()) {
                false
            } else {
                Files.createDirectory(nioPath)
                true
            }
        } catch (_: IOException) {
            false
        }

        override fun mkdirs(): Boolean = try {
            if (Files.isDirectory(nioPath)) {
                false
            } else if (isSymlink() || Files.exists(nioPath)) {
                false
            } else {
                Files.createDirectories(nioPath)
                true
            }
        } catch (_: IOException) {
            false
        }

        override fun delete(): Boolean = try {
            Files.deleteIfExists(nioPath)
        } catch (_: IOException) {
            false
        }

        override fun renameTo(dest: DataFileNode): Boolean = try {
            val target = (dest as? JvmNioNode)?.nioPath ?: Paths.get(dest.path)
            Files.move(nioPath, target, StandardCopyOption.REPLACE_EXISTING)
            true
        } catch (_: IOException) {
            false
        }

        override fun atomicCommitCreateNew(dest: DataFileNode): Boolean {
            val target = (dest as? JvmNioNode)?.nioPath ?: Paths.get(dest.path)
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                return false
            }
            return try {
                Files.createLink(target, nioPath)
                Files.deleteIfExists(nioPath)
                true
            } catch (_: FileAlreadyExistsException) {
                false
            } catch (_: UnsupportedOperationException) {
                if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                    false
                } else {
                    try {
                        Files.move(nioPath, target)
                        true
                    } catch (_: IOException) {
                        false
                    }
                }
            } catch (_: IOException) {
                false
            }
        }

        override fun newInputStream(): InputStream = Files.newInputStream(nioPath)

        override fun newOutputStream(append: Boolean): OutputStream =
            if (append) {
                Files.newOutputStream(nioPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND)
            } else {
                Files.newOutputStream(nioPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)
            }

        override fun truncate(size: Long) {
            if (size < 0L) {
                throw IllegalArgumentException("Negative truncate size: $size")
            }
            FileChannel.open(nioPath, StandardOpenOption.WRITE).use { channel ->
                channel.truncate(size)
            }
        }

        override fun awaitSize(expectedBytes: Long, timeoutMs: Long): Boolean =
            Files.exists(nioPath) && length() == expectedBytes

        companion object {
            private const val MAX_SYMLINK_HOPS = 40

            private fun resolveSymlinksLexicallyAndPhysically(input: Path): String {
                var current = Paths.get(DataValidation.normalizePosixPath(input.toAbsolutePath().toString()))
                var hops = 0
                while (hops < MAX_SYMLINK_HOPS) {
                    var replaced = false
                    val count = current.nameCount
                    var prefix = Paths.get("/")
                    for (i in 0 until count) {
                        val candidate = prefix.resolve(current.getName(i))
                        if (Files.isSymbolicLink(candidate)) {
                            hops++
                            if (hops > MAX_SYMLINK_HOPS) {
                                throw IOException("Too many levels of symbolic links: $input")
                            }
                            val linkTarget = Files.readSymbolicLink(candidate)
                            val resolvedPrefix = if (linkTarget.isAbsolute) {
                                linkTarget
                            } else {
                                prefix.resolve(linkTarget)
                            }
                            var rebuilt = resolvedPrefix
                            for (j in (i + 1) until count) {
                                rebuilt = rebuilt.resolve(current.getName(j))
                            }
                            current = Paths.get(DataValidation.normalizePosixPath(rebuilt.toString()))
                            replaced = true
                            break
                        }
                        prefix = candidate
                    }
                    if (!replaced) break
                }
                return try {
                    if (Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
                        DataValidation.normalizePosixPath(current.toRealPath().toString())
                    } else {
                        DataValidation.normalizePosixPath(current.toString())
                    }
                } catch (_: IOException) {
                    DataValidation.normalizePosixPath(current.toString())
                }
            }
        }
    }
}
