package net.kigawa.vorelis.storage.local

import net.kigawa.vorelis.storage.api.ObjectKey
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.BasicFileAttributes
import java.time.Instant
import kotlin.streams.asSequence

data class SpooledSegment(val key: ObjectKey, val size: Long, val modifiedAt: Instant)

class LocalSpool(root: Path) {
    private val root = createRoot(root.toAbsolutePath().normalize())

    fun write(key: ObjectKey, bytes: ByteArray): Unit = locked {
        val path = segmentPath(key, createParents = true)
        if (Files.exists(path, NOFOLLOW_LINKS)) {
            if (!readSegment(path).contentEquals(bytes)) {
                throw FileAlreadyExistsException(path.toString(), null, "Different content for $key")
            }
            syncDirectory(path.parent)
            return@locked
        }

        val temp = path.resolveSibling("${path.fileName}.tmp")
        Files.deleteIfExists(temp)
        try {
            FileChannel.open(temp, CREATE_NEW, WRITE).use { file ->
                val buffer = ByteBuffer.wrap(bytes)
                while (buffer.hasRemaining()) file.write(buffer)
                file.force(true)
            }
            Files.move(temp, path, ATOMIC_MOVE)
            syncDirectory(path.parent)
        } catch (failure: IOException) {
            try {
                Files.deleteIfExists(temp)
            } catch (cleanup: IOException) {
                failure.addSuppressed(cleanup)
            }
            throw failure
        }
    }

    fun read(key: ObjectKey): ByteArray = readSegment(segmentPath(key))

    fun list(): List<SpooledSegment> = locked {
        Files.find(root, 6, { _, attributes -> attributes.isRegularFile }).use { files ->
            files.asSequence().mapNotNull { path ->
                val key = try {
                    ObjectKey.parse(root.relativize(path).joinToString("/"))
                } catch (_: IllegalArgumentException) {
                    return@mapNotNull null
                }
                val attributes = Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
                SpooledSegment(key, attributes.size(), attributes.lastModifiedTime().toInstant())
            }.sortedBy { it.key.toString() }.toList()
        }
    }

    fun delete(key: ObjectKey): Boolean = locked {
        val path = try {
            segmentPath(key)
        } catch (_: NoSuchFileException) {
            return@locked false
        }
        if (!Files.exists(path, NOFOLLOW_LINKS)) return@locked false
        requireRegularFile(path)
        Files.delete(path)
        syncDirectory(path.parent)
        true
    }

    private fun readSegment(path: Path): ByteArray {
        requireRegularFile(path)
        return Files.newInputStream(path, READ, NOFOLLOW_LINKS).use { it.readAllBytes() }
    }

    private fun segmentPath(key: ObjectKey, createParents: Boolean = false): Path {
        val relative = root.fileSystem.getPath(key.toString())
        var directory = root
        for (component in relative.parent) {
            val child = directory.resolve(component)
            if (createParents) {
                try {
                    Files.createDirectory(child)
                } catch (_: FileAlreadyExistsException) {
                    // Validate the existing entry without following symlinks.
                }
            }
            if (!Files.readAttributes(child, BasicFileAttributes::class.java, NOFOLLOW_LINKS).isDirectory) {
                throw IOException("Invalid spool directory: $child")
            }
            if (createParents) syncDirectory(directory)
            directory = child
        }
        return directory.resolve(relative.fileName)
    }

    private fun <T> locked(action: () -> T): T = synchronized(jvmLock) {
        // File locks coordinate processes. The JVM monitor also covers overlapping locks in this JVM.
        FileChannel.open(root.resolve(".spool.lock"), CREATE, WRITE, NOFOLLOW_LINKS).use { channel ->
            channel.lock().use { action() }
        }
    }

    private companion object {
        val jvmLock = Any()

        fun createRoot(path: Path): Path {
            val absent = generateSequence(path) { it.parent }.takeWhile { Files.notExists(it) }.toList()
            val root = Files.createDirectories(path).toRealPath()
            for (directory in absent.asReversed()) syncDirectory(directory.parent)
            return root
        }

        fun syncDirectory(path: Path) {
            FileChannel.open(path, READ).use { it.force(true) }
        }

        fun requireRegularFile(path: Path) {
            if (!Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS).isRegularFile) {
                throw IOException("Invalid spool file: $path")
            }
        }
    }
}
