package net.kigawa.vorelis.storage.local

import net.kigawa.vorelis.storage.api.ObjectKey
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS

class LocalSpoolTest {
    @TempDir
    lateinit var directory: Path

    private val root get() = directory.resolve("spool")
    private val key = ObjectKey(1u, 2u, UUID.randomUUID(), 3u, 1)
    private val bytes = byteArrayOf(0, 1, 2, -1)

    @Test
    fun `writes reads and deletes a segment`() {
        val spool = LocalSpool(root)
        assertFalse(spool.delete(key))
        spool.write(key, bytes)
        assertArrayEquals(bytes, spool.read(key))
        assertArrayEquals(bytes, Files.readAllBytes(root.resolve(key.toString())))
        assertTrue(spool.delete(key))
        assertFalse(spool.delete(key))
        assertTrue(spool.list().isEmpty())
        assertThrows(NoSuchFileException::class.java) { spool.read(key) }
    }

    @Test
    fun `same bytes are idempotent and a conflict leaves the original intact`() {
        val spool = LocalSpool(root)
        spool.write(key, bytes)
        val entry = spool.list().single()
        spool.write(key, bytes.copyOf())
        assertEquals(entry, spool.list().single())
        assertThrows(FileAlreadyExistsException::class.java) { spool.write(key, byteArrayOf(3)) }
        assertArrayEquals(bytes, spool.read(key))
    }

    @Test
    fun `new spool instance recovers completed segments and ignores an interrupted write`() {
        val spool = LocalSpool(root)
        val second = key.copy(segment = 2)
        spool.write(second, byteArrayOf())
        spool.write(key, bytes)
        val interrupted = key.copy(segment = 3)
        val temp = root.resolve("$interrupted.tmp")
        Files.write(temp, byteArrayOf(99))
        Files.write(root.resolve("unrelated.opuspack"), byteArrayOf(99))

        val reopened = LocalSpool(root)
        assertEquals(
            listOf(key, second).map {
                val path = root.resolve(it.toString())
                SpooledSegment(it, Files.size(path), Files.getLastModifiedTime(path).toInstant())
            },
            reopened.list(),
        )
        reopened.write(interrupted, bytes)
        assertArrayEquals(bytes, reopened.read(interrupted))
        assertFalse(Files.exists(temp))
    }

    @Test
    fun `rejects traversal and absolute keys`() {
        for (invalid in listOf("../$key", "/$key", key.toString().replace("/2/", "/../"))) {
            assertThrows(IllegalArgumentException::class.java) { ObjectKey.parse(invalid) }
        }
    }

    @Test
    fun `spool operations reject symlink directories and files`() {
        val spool = LocalSpool(root)
        val external = Files.createDirectory(directory.resolve("external"))
        val linkedGuild = Files.createSymbolicLink(root.resolve("1"), external)
        assertThrows(IOException::class.java) { spool.write(key, bytes) }
        assertThrows(IOException::class.java) { spool.read(key) }
        assertThrows(IOException::class.java) { spool.delete(key) }
        assertTrue(spool.list().isEmpty())
        Files.delete(linkedGuild)

        val externalFile = Files.write(external.resolve("segment"), bytes)
        val path = root.resolve(key.toString())
        Files.createDirectories(path.parent)
        Files.createSymbolicLink(path, externalFile)
        assertThrows(IOException::class.java) { spool.write(key, bytes) }
        assertThrows(IOException::class.java) { spool.read(key) }
        assertThrows(IOException::class.java) { spool.delete(key) }
        assertTrue(spool.list().isEmpty())
        assertArrayEquals(bytes, Files.readAllBytes(externalFile))
    }

    @Test
    fun `conflicting writes from separate spool instances preserve the winner`() {
        val first = LocalSpool(root)
        val second = LocalSpool(root)
        val start = CountDownLatch(1)
        Executors.newFixedThreadPool(2).use { executor ->
            val writes = listOf(first, second).mapIndexed { index, spool ->
                executor.submit<Byte?> {
                    check(start.await(5, SECONDS))
                    val value = index.toByte()
                    try {
                        spool.write(key, byteArrayOf(value))
                        value
                    } catch (_: FileAlreadyExistsException) {
                        null
                    }
                }
            }
            start.countDown()
            val winner = writes.mapNotNull { it.get(5, SECONDS) }.single()
            assertArrayEquals(byteArrayOf(winner), first.read(key))
        }
    }
}
