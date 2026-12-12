package box.dicts.app.data

import java.io.File
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AppTemporaryFilesTest {
    @get:Rule val temporary = TemporaryFolder()
    @Test fun coldSweepRemovesOnlyKnownDirectEngineOutputs() {
        val cache = temporary.newFolder()
        val text = File(cache, "dict-out-123.txt").apply { writeText("temp") }
        val zip = File(cache, "dict-out-456.zip").apply { writeText("temp") }
        val user = File(cache, "notes.txt").apply { writeText("keep") }
        val nested = File(cache, "cloud-staging").apply { mkdir() }
        val task = File(nested, "dict-out-789.txt").apply { writeText("keep") }
        assertTrue(AppTemporaryFiles.pruneProcessingOutputs(cache))
        assertFalse(text.exists()); assertFalse(zip.exists())
        assertTrue(user.exists()); assertTrue(task.exists())
        assertTrue(AppTemporaryFiles.pruneProcessingOutputs(cache))
    }
    @Test fun sweepNeverFollowsSymlinksOrDirectories() {
        val cache = temporary.newFolder()
        val outside = temporary.newFile().apply { writeText("keep outside") }
        val link = File(cache, "dict-out-123.txt")
        Files.createSymbolicLink(link.toPath(), outside.toPath())
        File(cache, "dict-out-456.zip").mkdir()
        assertFalse(AppTemporaryFiles.pruneProcessingOutputs(cache))
        assertEquals("keep outside", outside.readText())
        assertTrue(Files.isSymbolicLink(link.toPath()))
    }
    @Test fun inputRemovalAcceptsParentAliasesButNeverFollowsLeafLinks() {
        val realParent = temporary.newFolder()
        val realInputs = File(realParent, "inputs").apply { mkdir() }
        val alias = File(temporary.root, "parent-alias")
        Files.createSymbolicLink(alias.toPath(), realParent.toPath())
        val aliasedDirectory = File(alias, "inputs")
        val input = File(realInputs, "safe-1.bin").apply { writeText("owned input") }
        assertTrue(AppTemporaryFiles.removeInput(aliasedDirectory, File(aliasedDirectory, input.name)))
        assertFalse(input.exists())
        val outside = temporary.newFile("outside.bin").apply { writeText("keep") }
        Files.createSymbolicLink(File(realInputs, "link-1.bin").toPath(), outside.toPath())
        assertFalse(AppTemporaryFiles.removeInput(realInputs, File(realInputs, "link-1.bin")))
        assertEquals("keep", outside.readText())
    }

    @Test fun validSessionCleanupKeepsPendingAndAllRecoveryMembers() {
        val inputs = temporary.newFolder()
        val pending = File(inputs, "pending-1.bin").apply { writeText("keep pending") }
        val failed = File(inputs, "failed-1.bin").apply { writeText("disposable") }
        val cancelled = File(inputs, "cancelled-1.bin").apply { writeText("disposable") }
        val unfinished = File(inputs, "orphan-1.tmp").apply { writeText("partial") }
        val atomic = File(inputs, "session.json.bak").apply { writeText("keep recovery") }
        assertTrue(AppTemporaryFiles.pruneInputs(inputs, setOf("pending-1")))
        assertTrue(pending.exists()); assertTrue(atomic.exists())
        assertFalse(failed.exists()); assertFalse(cancelled.exists()); assertFalse(unfinished.exists())
    }
    @Test fun preciseInputCleanupCannotDeleteSourceOrSiblingOutput() {
        val inputs = temporary.newFolder()
        val outside = temporary.newFile("outside.bin").apply { writeText("keep source") }
        assertFalse(AppTemporaryFiles.removeInput(inputs, outside))
        val input = File(inputs, "safe-1.bin").apply { writeText("input") }
        assertTrue(AppTemporaryFiles.removeInput(inputs, input))
        assertTrue(AppTemporaryFiles.removeInput(inputs, input))
        assertEquals("keep source", outside.readText())
    }

    @Test fun emptyKeepSetRemovesAllOwnedInputArtifacts() {
        val inputs = temporary.newFolder()
        val orphan = File(inputs, "orphan-1.bin").apply { writeText("unreferenced") }
        val interrupted = File(inputs, "interrupted-1.tmp").apply { writeText("partial") }
        val unrelated = File(inputs, "notes.txt").apply { writeText("keep") }
        assertTrue(AppTemporaryFiles.pruneInputs(inputs, emptySet()))
        assertFalse(orphan.exists())
        assertFalse(interrupted.exists())
        assertTrue(unrelated.exists())
    }
    @Test fun persistentSweepKeepsReferencedRevisionsAndOnlyRemovesOwnedDirectFiles() {
        val outputs = temporary.newFolder()
        val keep = File(outputs, "owner-0-v2-uuid.bin").apply { writeText("keep") }
        val orphan = File(outputs, "other-0.bin").apply { writeText("remove") }
        val pending = File(outputs, "other-0-v1-uuid.bin.new").apply { writeText("partial") }
        val note = File(outputs, "notes.bin").apply { writeText("keep user") }
        val nested = File(outputs, "nested").apply { mkdir() }
        val child = File(nested, "other-0.bin").apply { writeText("keep nested") }
        assertTrue(AppTemporaryFiles.pruneSessionArtifacts(outputs, setOf(keep.name), details = false))
        assertTrue(keep.exists()); assertTrue(note.exists()); assertTrue(child.exists())
        assertFalse(orphan.exists()); assertFalse(pending.exists())
        val details = temporary.newFolder()
        val data = File(details, "dict-details-123.jsonl").apply { writeText("keep") }
        val index = File(details, "dict-details-456.idx").apply { writeText("remove") }
        assertTrue(AppTemporaryFiles.pruneSessionArtifacts(details, setOf(data.name), details = true))
        assertTrue(data.exists()); assertFalse(index.exists())
    }

    @Test fun persistentSweepRefusesSymlinkRootsAndLeavesOutsideTargetsAlone() {
        val outputs = temporary.newFolder()
        val outside = temporary.newFile().apply { writeText("outside") }
        val link = File(outputs, "other-0.bin")
        Files.createSymbolicLink(link.toPath(), outside.toPath())
        assertFalse(AppTemporaryFiles.pruneSessionArtifacts(outputs, emptySet(), details = false))
        assertEquals("outside", outside.readText())
        val alias = File(temporary.root, "output-alias")
        Files.createSymbolicLink(alias.toPath(), outputs.toPath())
        assertFalse(AppTemporaryFiles.pruneSessionArtifacts(alias, emptySet(), details = false))
    }

    @Test fun sweepCoversInterruptedZipMigrationAndExportTemporaries() {
        val outputs = temporary.newFolder()
        val stale = listOf("dict-zip-entry-123.tmp", "dict-zip-patch-456.tmp", "owner-0.bin.migrate-uuid.tmp")
            .map { File(outputs, it).apply { writeText("temporary") } }
        val referenced = File(outputs, "owner-0-v2-uuid.bin").apply { writeText("current") }
        val unrelated = File(outputs, "manual.tmp").apply { writeText("user") }
        assertTrue(AppTemporaryFiles.pruneSessionArtifacts(outputs, setOf(referenced.name), details = false))
        assertTrue(stale.none { it.exists() })
        assertTrue(referenced.exists()); assertTrue(unrelated.exists())
        val details = temporary.newFolder()
        val migrating = File(details, "dict-details-123.jsonl.migrate-uuid.tmp").apply { writeText("partial") }
        val keep = File(details, "dict-details-456.jsonl").apply { writeText("live") }
        assertTrue(AppTemporaryFiles.pruneSessionArtifacts(details, setOf(keep.name), details = true))
        assertFalse(migrating.exists()); assertTrue(keep.exists())
        val cache = temporary.newFolder()
        val exported = File(cache, "dict-export-123.tmp").apply { writeText("export partial") }
        assertTrue(AppTemporaryFiles.pruneProcessingOutputs(cache))
        assertFalse(exported.exists())
    }

}
