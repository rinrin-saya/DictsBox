package box.dicts.app.data.cloud

import java.io.File
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DownloadCacheMaintenanceTest {
    @get:Rule val temporary = TemporaryFolder()
    private val size = 4L * 1024 * 1024
    private fun create(root: File, key: String, namespace: String) {
        DownloadCheckpoint.open(root, key, "identity-$key", size, "\"v1\"", {}, namespace).close()
    }
    @Test fun terminalCleanupKeepsOtherPausedTasksAndStableLocks() {
        val root = temporary.newFolder()
        val key = DownloadCheckpoint.hash("failed"); val other = DownloadCheckpoint.hash("other")
        create(root, key, "failed-task"); create(root, other, "paused-task")
        assertTrue(DownloadCacheMaintenance.discardTask(root, "failed-task"))
        assertFalse(File(root, "$key.part").exists()); assertFalse(File(root, "$key.json").exists())
        assertTrue(File(root, "$key.lock").exists()); assertTrue(File(root, "$other.part").exists())
    }
    @Test fun taskCleanupDoesNotDeleteAnActiveCheckpoint() {
        val root = temporary.newFolder(); val key = DownloadCheckpoint.hash("active")
        DownloadCheckpoint.open(root, key, "active", size, "\"v1\"", {}, "task").use { active ->
            assertFalse(DownloadCacheMaintenance.discardTask(root, "task"))
            assertTrue(active.file.exists())
        }
        assertTrue(DownloadCacheMaintenance.discardTask(root, "task"))
    }
    @Test fun legacyMigrationMovesOnlyOwnedPayloadsIntoTheSystemCache() {
        val legacy = temporary.newFolder(); val cache = File(temporary.newFolder(), "cloud-downloads")
        val key = DownloadCheckpoint.hash("old")
        create(legacy, key, "old-task")
        val unrelated = File(legacy, "keep.txt").apply { writeText("keep") }
        assertTrue(DownloadCacheMaintenance.migrateLegacy(legacy, cache))
        assertTrue(File(cache, "$key.part").isFile); assertTrue(File(cache, "$key.json").isFile)
        assertFalse(File(legacy, "$key.part").exists()); assertTrue(File(legacy, "$key.lock").isFile)
        assertTrue(unrelated.exists())
        assertTrue(DownloadCacheMaintenance.migrateLegacy(legacy, cache))
    }
    @Test fun migrationDoesNotRaceActiveOldPayloadOrOverwriteNewCacheCopy() {
        val legacy = temporary.newFolder(); val cache = temporary.newFolder(); val key = DownloadCheckpoint.hash("same")
        DownloadCheckpoint.open(legacy, key, "old", size, "\"v1\"", {}, "task").use { active ->
            assertFalse(DownloadCacheMaintenance.migrateLegacy(legacy, cache))
            assertTrue(active.file.exists())
        }
        create(cache, key, "new-task")
        val record = File(cache, "$key.json").readText()
        assertTrue(DownloadCacheMaintenance.migrateLegacy(legacy, cache))
        assertEquals(record, File(cache, "$key.json").readText()); assertFalse(File(legacy, "$key.part").exists())
    }
    @Test fun legacyManifestWithoutNamespaceResumesAndAcquiresHashedTaskOwner() {
        val legacy = temporary.newFolder(); val cache = File(temporary.newFolder(), "cloud-downloads")
        val bytes = ByteArray(64) { it.toByte() }
        val key = DownloadCheckpoint.hash("old-task\nhttps://example.com/asset")
        val identity = "legacy-identity"
        val etag = "\"v1\""
        val hash = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }
        // Before this change, records had no namespace, even after a fully synced block.
        DownloadCheckpoint.open(legacy, key, identity, bytes.size.toLong(), etag, {}).use { checkpoint ->
            java.io.RandomAccessFile(checkpoint.file, "rw").use { output ->
                output.write(bytes); output.fd.sync()
            }
            checkpoint.complete(0, hash)
        }
        assertFalse(org.json.JSONObject(File(legacy, "$key.json").readText()).has("namespace"))
        assertTrue(DownloadCacheMaintenance.migrateLegacy(legacy, cache))
        // Before the URL is resolved an old owner cannot be guessed; do not sweep another task.
        assertTrue(DownloadCacheMaintenance.discardTask(cache, "old-task"))
        assertTrue(File(cache, "$key.part").exists())
        DownloadCheckpoint.open(cache, key, identity, bytes.size.toLong(), etag, {}, namespace = "old-task").use { restored ->
            assertEquals(bytes.size.toLong(), restored.completedBytes())
            assertEquals(DownloadCheckpoint.hash("old-task"),
                org.json.JSONObject(File(cache, "$key.json").readText()).optString("namespace"))
        }
        assertTrue(DownloadCacheMaintenance.discardTask(cache, "old-task"))
        assertFalse(File(cache, "$key.part").exists())
    }

    @Test fun migrationNeverFollowsPayloadLinks() {
        val legacy = temporary.newFolder(); val cache = temporary.newFolder()
        val outside = temporary.newFile().apply { writeText("keep source") }; val key = DownloadCheckpoint.hash("link")
        Files.createSymbolicLink(File(legacy, "$key.part").toPath(), outside.toPath())
        assertFalse(DownloadCacheMaintenance.migrateLegacy(legacy, cache))
        assertEquals("keep source", outside.readText())
    }
    @Test fun clearedCacheReopensAsAnEmptyVerifiedCheckpoint() {
        val root = temporary.newFolder(); val key = DownloadCheckpoint.hash("cleared")
        create(root, key, "task")
        assertTrue(DownloadCacheMaintenance.discardTask(root, "task"))
        DownloadCheckpoint.open(root, key, "identity-$key", size, "\"v1\"", {}, "task").use {
            assertEquals(0L, it.completedBytes())
        }
    }
}
