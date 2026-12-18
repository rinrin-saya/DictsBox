package box.dicts.app.data.cloud

import java.io.File
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DownloadCacheMaintenanceTest {
    @get:Rule val temporary = TemporaryFolder()
    private val key = "a".repeat(64)
    private fun create(root: File) {
        listOf("part", "json", "tmp").forEach { File(root, "$key.$it").writeText("retired block data") }
    }

    @Test fun retiredPayloadsInBothOldLocationsAreRemovedButLocksAndUnrelatedFilesRemain() {
        val legacy = temporary.newFolder()
        val cache = temporary.newFolder()
        for (root in listOf(legacy, cache)) {
            create(root)
            val unrelated = File(root, "keep.txt").apply { writeText("keep") }
            val malformed = File(root, "unknown.part").apply { writeText("keep") }
            assertTrue(DownloadCacheMaintenance.discardLegacy(root))
            assertTrue(File(root, "$key.lock").isFile)
            assertEquals("keep", unrelated.readText())
            assertEquals("keep", malformed.readText())
            assertFalse(listOf("part", "json", "tmp").any { File(root, "$key.$it").exists() })
            assertTrue(DownloadCacheMaintenance.discardLegacy(root))
        }
    }

    @Test fun cleanupSkipsAnActiveOldWriterAndRetriesAfterItsLockIsReleased() {
        val root = temporary.newFolder()
        create(root)
        val lockFile = File(root, "$key.lock").toPath()
        FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { channel ->
            channel.lock().use {
                assertFalse(DownloadCacheMaintenance.discardLegacy(root))
                assertTrue(listOf("part", "json", "tmp").all { File(root, "$key.$it").isFile })
            }
        }
        assertTrue(DownloadCacheMaintenance.discardLegacy(root))
        assertTrue(Files.isRegularFile(lockFile))
        assertFalse(File(root, "$key.part").exists())
    }

    @Test fun missingRootsStayAbsentAndInvalidRootsRemainUntouched() {
        val parent = temporary.newFolder()
        val missing = File(parent, "absent")
        assertTrue(DownloadCacheMaintenance.discardLegacy(missing))
        assertFalse(missing.exists())
        val file = File(parent, "root-file").apply { writeText("keep") }
        assertFalse(DownloadCacheMaintenance.discardLegacy(file))
        assertEquals("keep", file.readText())
        val link = File(parent, "root-link")
        Files.createSymbolicLink(link.toPath(), parent.toPath())
        assertFalse(DownloadCacheMaintenance.discardLegacy(link))
        assertTrue(Files.isSymbolicLink(link.toPath()))
    }

    @Test fun cleanupValidatesTheWholeKeyBeforeRemovingAnyPayload() {
        for (suffix in listOf("part", "json", "tmp", "lock")) {
            val root = temporary.newFolder()
            create(root)
            val outside = temporary.newFile().apply { writeText("keep outside") }
            val member = File(root, "$key.$suffix")
            Files.deleteIfExists(member.toPath())
            Files.createSymbolicLink(member.toPath(), outside.toPath())
            assertFalse(DownloadCacheMaintenance.discardLegacy(root))
            assertEquals("keep outside", outside.readText())
            assertTrue(Files.isSymbolicLink(member.toPath()))
            listOf("part", "json", "tmp").filter { it != suffix }.forEach {
                assertEquals("retired block data", File(root, "$key.$it").readText())
            }
        }
    }
}
