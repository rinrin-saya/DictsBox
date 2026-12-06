package kirakira.dokidoki.data.cloud

import org.junit.Assert.*
import org.junit.Test

class SyncDecisionsTest {
    @Test fun localOnlyChangeCanUpload() {
        val result = SyncDecisions.compare(mapOf("a" to "new"), mapOf("a" to "old"), mapOf("a" to "old"))
        assertEquals(listOf("a"), result.changed)
        assertTrue(result.conflicts.isEmpty())
        assertTrue(result.remoteAhead.isEmpty())
    }

    @Test fun remoteOnlyChangeRequiresPullInsteadOfRollingBackRemote() {
        val result = SyncDecisions.compare(mapOf("a" to "old"), mapOf("a" to "new"), mapOf("a" to "old"))
        assertEquals(listOf("a"), result.remoteAhead)
        assertTrue(result.changed.isEmpty())
        assertTrue(result.conflicts.isEmpty())
    }

    @Test fun bothChangedSameFileIsConflictUnlessContentsConverge() {
        val result = SyncDecisions.compare(mapOf("a" to "local"), mapOf("a" to "remote"), mapOf("a" to "old"))
        assertEquals(listOf("a"), result.conflicts)
        assertEquals(1, SyncDecisions.compare(mapOf("a" to "new"), mapOf("a" to "new"), mapOf("a" to "old")).unchanged)
    }

    @Test fun remoteUnrelatedCommitDoesNotMakeLocalChangeAConflict() {
        val result = SyncDecisions.compare(mapOf("a" to "new", "b" to "old"),
            mapOf("a" to "old", "b" to "remote"), mapOf("a" to "old", "b" to "old"))
        assertEquals(listOf("a"), result.changed)
        assertEquals(listOf("b"), result.remoteAhead)
        assertTrue(result.conflicts.isEmpty())
    }

    @Test fun firstAlignmentConfirmsExistingDifferencesButNotNewFiles() {
        val result = SyncDecisions.compare(mapOf("a" to "local", "b" to "new"), mapOf("a" to "remote"), null)
        assertEquals(listOf("a"), result.conflicts)
        assertEquals(listOf("b"), result.added)
    }

    @Test fun remoteDeletionOfUnmodifiedLocalFileRequiresPull() {
        val result = SyncDecisions.compare(mapOf("a" to "old"), emptyMap(), mapOf("a" to "old"))
        assertEquals(listOf("a"), result.remoteAhead)
        assertTrue(result.added.isEmpty())
    }

    @Test fun localDeletionNeverBecomesRemoteDeletion() {
        val result = SyncDecisions.compare(emptyMap(), mapOf("a" to "old"), mapOf("a" to "old"))
        assertTrue(result.added.isEmpty())
        assertTrue(result.changed.isEmpty())
    }

    private fun reject(local: Set<String>, remote: Set<String> = emptySet(), dirs: Set<String> = emptySet()) {
        try { SyncDecisions.checkPaths(local, remote, dirs); fail("unsafe path structure accepted") }
        catch (_: CloudException) { }
    }

    @Test fun rejectsCaseCollisionsAtEveryAncestor() {
        reject(setOf("A/x", "a/y"))
        reject(setOf("A", "a/x"))
        reject(setOf("foo/b"), setOf("Foo/a"), setOf("Foo"))
    }

    @Test fun rejectsFileDirectoryReplacementAndKeepsCompatiblePaths() {
        reject(setOf("a"), dirs = setOf("a"))
        reject(setOf("a/x"), remote = setOf("a"))
        SyncDecisions.checkPaths(setOf("foo/a", "foo/b"), setOf("foo/c"), setOf("foo"))
    }
}
