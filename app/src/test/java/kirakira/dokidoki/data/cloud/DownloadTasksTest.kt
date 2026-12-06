package kirakira.dokidoki.data.cloud

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class DownloadTasksTest {
    @Test fun dictsAnywhereInTheOriginalUrlRoutesToALowercaseDirectoryIgnoringCase() {
        val urls = listOf(
            "https://example.com/dicts/words.zip",
            "https://example.com/DICTS.zip",
            "https://example.com/my-dIcTs-v1.zip",
            "https://dicts.example.com/package.zip",
            "https://example.com/package.zip?group=DiCtS",
            "https://github.com/owner/repo/releases/download/DiCtS/package.zip",
        )
        for (url in urls) {
            val task = DownloadTask("routed", url = url)
            for (path in listOf("words.yaml", "nested/words.yaml", "dicts/words.yaml")) {
                assertEquals("dicts/$path", DownloadTasks.targetPath(task, path))
            }
        }
    }

    @Test fun otherUrlsKeepTheirPathsRegardlessOfTaskNameOrSavedFilename() {
        for (url in listOf("https://example.com/package.zip", "https://example.com/dict.zip")) {
            val task = DownloadTask("plain", name = "DICTS", url = url, fileName = "dicts.zip")
            for (path in listOf("words.yaml", "nested/words.yaml", "dicts/words.yaml")) {
                assertEquals(path, DownloadTasks.targetPath(task, path))
            }
        }
    }

    @Test fun destinationRoutingStillRejectsUnsafeOrOverLimitPathsBeforeWriting() {
        val plain = DownloadTask("plain", url = "https://example.com/package.zip")
        val routed = plain.copy(url = "https://example.com/DiCtS.zip")
        for (task in listOf(plain, routed)) {
            for (path in listOf("../outside.yaml", "/absolute.yaml", "nested/../../outside.yaml", "nested\\bad.yaml")) {
                assertThrows(IllegalArgumentException::class.java) { DownloadTasks.targetPath(task, path) }
            }
        }
        val deepest = (List(SafePackage.MAX_DEPTH - 1) { "d" } + "words.yaml").joinToString("/")
        assertEquals(deepest, DownloadTasks.targetPath(plain, deepest))
        assertThrows(IllegalArgumentException::class.java) { DownloadTasks.targetPath(routed, deepest) }
        val longest = listOf("a".repeat(255), "b".repeat(255), "c".repeat(255), "d".repeat(254), "x").joinToString("/")
        assertEquals(1024, longest.length)
        assertEquals(longest, DownloadTasks.targetPath(plain, longest))
        assertThrows(IllegalArgumentException::class.java) { DownloadTasks.targetPath(routed, longest) }
    }

    @Test fun routedPathsStillRejectTargetFileAndCaseConflicts() {
        val path = DownloadTasks.targetPath(DownloadTask("routed", url = "https://example.com/dicts.zip"), "words.yaml")
        assertThrows(CloudException::class.java) { SyncDecisions.checkPaths(setOf(path), setOf("dicts"), emptySet()) }
        assertThrows(CloudException::class.java) { SyncDecisions.checkPaths(setOf(path), emptySet(), setOf("Dicts")) }
    }

    @Test fun selectedDownloadsRunInListOrderNotCheckboxOrder() {
        val tasks = listOf(DownloadTask("a"), DownloadTask("b"), DownloadTask("c"))
        val ordered = DownloadBatch.selected(tasks, linkedSetOf("c", "a", "b"))
        val calls = mutableListOf<String>()
        val phases = mutableMapOf<String, DownloadPhase>()
        DownloadBatch.run(ordered, {}, { id, phase -> phases[id] = phase }) { calls += it.id; true }
        assertEquals(listOf("a", "b", "c"), calls)
        assertTrue(phases.values.all { it == DownloadPhase.COMPLETE })
    }

    @Test fun failedOrCancelledBatchPreservesEarlierCompletionAndNeverStartsLaterTasks() {
        for (cancelled in listOf(false, true)) {
            val tasks = listOf(DownloadTask("a"), DownloadTask("b"), DownloadTask("c"))
            val calls = mutableListOf<String>()
            val phases = tasks.associate { it.id to DownloadPhase.QUEUED }.toMutableMap()
            val failure = if (cancelled) java.util.concurrent.CancellationException("test cancellation") else CloudException("test failure")
            val thrown = runCatching {
                DownloadBatch.run(tasks, {}, { id, phase -> phases[id] = phase }) {
                    calls += it.id
                    if (it.id == "b") throw failure
                    true
                }
            }.exceptionOrNull()
            assertSame(failure, thrown)
            assertEquals(listOf("a", "b"), calls)
            assertEquals(DownloadPhase.COMPLETE, phases["a"])
            assertEquals(if (cancelled) DownloadPhase.CANCELLED else DownloadPhase.FAILED, phases["b"])
            assertEquals(DownloadPhase.NOT_STARTED, phases["c"])
        }
    }

    @Test fun attachmentSelectionIsNotReportedAsCompletedOrFollowedByOtherTasks() {
        val tasks = listOf(DownloadTask("page"), DownloadTask("next"))
        val calls = mutableListOf<String>()
        val phases = mutableMapOf<String, DownloadPhase>()
        DownloadBatch.run(tasks, {}, { id, phase -> phases[id] = phase }) { calls += it.id; false }
        assertEquals(listOf("page"), calls)
        assertEquals(mapOf("page" to DownloadPhase.NOT_STARTED, "next" to DownloadPhase.NOT_STARTED), phases)
    }

    @Test fun namesLinksFilenamesAndOrderSurviveRestart() {
        val tasks = listOf(DownloadTask("first", "词库", "https://example.com/dict.yaml?signature=sample", "字典.yaml"),
            DownloadTask("second", "方案", "https://github.com/owner/repo/releases/latest"))
        val saved = JSONObject().put("downloadTasks", DownloadTasks.json(tasks)).toString()
        assertEquals(tasks, DownloadTasks.read(JSONObject(saved)))
    }

    @Test fun incompleteAndEmptyInputAreSavedWithoutStartingADownload() {
        val drafts = listOf(DownloadTask("editing", "", "https://github.com/owner/", ""), DownloadTask("blank"))
        assertEquals(drafts, DownloadTasks.read(JSONObject().put("downloadTasks", DownloadTasks.json(drafts))))
    }

    @Test fun deletingAllTasksDoesNotResurrectTheOldSingleLink() {
        assertTrue(DownloadTasks.read(JSONObject().put("downloadTasks", JSONArray()), "https://example.com/old").isEmpty())
    }

    @Test fun theOldSingleLinkMigratesOnceWithAStableIdentifier() {
        val first = DownloadTasks.read(JSONObject(), "https://example.com/a.yaml", "mine.yaml")
        val second = DownloadTasks.read(JSONObject(), "https://example.com/a.yaml", "mine.yaml")
        assertEquals(first, second)
        assertEquals("mine.yaml", first.single().fileName)
    }

    @Test fun batchesAreAtomicAndDeduplicateWithoutOverwritingExistingSettings() {
        val old = DownloadTask("old", "我的任务", "https://example.com/a", "mine.yaml")
        var sequence = 0
        val result = DownloadTasks.addBatch(listOf(old), "https://example.com/a\nhttps://example.com/b\r\nhttps://example.com/b\nhttps://github.com/owner/repo") { "id-${++sequence}" }
        assertEquals(old, result.first())
        assertEquals(3, result.size)
        assertEquals("https://example.com/b", result[1].url)
        assertThrows(CloudException::class.java) {
            DownloadTasks.addBatch(listOf(old), "https://example.com/good\nhttp://example.com/bad")
        }
        assertEquals("mine.yaml", old.fileName)
    }

    @Test fun duplicateIdentifiersOrOversizedBatchesAreRejected() {
        val item = JSONObject().put("id", "same").put("url", "https://example.com/a")
        assertThrows(IllegalArgumentException::class.java) {
            DownloadTasks.read(JSONObject().put("downloadTasks", JSONArray().put(item).put(item)))
        }
        val full = List(DownloadTasks.MAX_TASKS) { DownloadTask("id-$it", url = "https://example.com/$it") }
        assertThrows(IllegalArgumentException::class.java) { DownloadTasks.blank(full) }
        assertThrows(IllegalArgumentException::class.java) { DownloadTasks.addBatch(full, "https://example.com/new") }
    }

    @Test fun editingOneTaskDoesNotChangeOtherTaskDefinitions() {
        val tasks = listOf(DownloadTask("a", "one", "https://example.com/a"), DownloadTask("b", "two", "https://example.com/b"))
        val updated = tasks.map { if (it.id == "a") it.copy(url = "https://example.com/new") else it }
        assertEquals(tasks[1], DownloadTasks.read(JSONObject().put("downloadTasks", DownloadTasks.json(updated)))[1])
    }
}
