package box.dicts.app.data.cloud

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class DownloadTasksTest {
    @Test fun newProfileModelPresetIsStableAndTargetsTheExactReleaseAssetAtTheRoot() {
        val expected = DownloadTask("builtin-model", "模型",
            "https://github.com/amzxyz/rime-wanxiang-data/releases/download/LTS/wanxiang-lts-zh-hans.gram")
        val tasks = DownloadTasks.initialTasks()
        assertEquals(listOf(expected), tasks)
        assertEquals(tasks, DownloadTasks.initialTasks())
        assertEquals(expected, DownloadTasks.checked(expected))
        assertEquals(DownloadLink.Release("amzxyz/rime-wanxiang-data", "LTS", false, "wanxiang-lts-zh-hans.gram"),
            DownloadLinks.parse(expected.url))
        assertEquals("wanxiang-lts-zh-hans.gram", DownloadTasks.targetPath(expected, "wanxiang-lts-zh-hans.gram"))
        assertEquals(tasks, DownloadTasks.read(JSONObject().put("downloadTasks", DownloadTasks.json(tasks))))
    }

    @Test fun savedListsAndLegacyProfilesNeverMergeTheNewProfilePreset() {
        assertTrue(DownloadTasks.read(JSONObject()).isEmpty())
        assertTrue(DownloadTasks.read(JSONObject().put("downloadTasks", JSONArray())).isEmpty())
        val kept = listOf(DownloadTask("kept", "自定义任务", "https://example.com/kept.yaml"))
        assertEquals(kept, DownloadTasks.read(JSONObject().put("downloadTasks", DownloadTasks.json(kept))))
        assertEquals(listOf(DownloadTask("imported-download", "下载任务", "https://example.com/legacy.yaml")),
            DownloadTasks.read(JSONObject(), "https://example.com/legacy.yaml"))
    }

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

    @Test fun savedSelectionSurvivesRoundTripAndReorderingWithoutResurrectingDeletedIds() {
        val tasks = listOf(DownloadTask("a"), DownloadTask("b"), DownloadTask("c"))
        val moved = DownloadTasks.move(tasks, "c", 0)
        val json = JSONObject().put("downloadTasks", DownloadTasks.json(moved))
            .put("selectedDownloadIds", DownloadTasks.selectionJson(moved, setOf("a", "c", "deleted")))
        val restored = JSONObject(json.toString())
        val definitions = DownloadTasks.read(restored)
        assertEquals(setOf("a", "c"), DownloadTasks.readSelection(restored, definitions))
        assertEquals(setOf("c"), DownloadTasks.readSelection(restored, definitions.filterNot { it.id == "a" }))
        assertEquals(listOf("c", "a"), DownloadBatch.selected(definitions, DownloadTasks.readSelection(restored, definitions)).map { it.id })
        assertTrue(DownloadTasks.readSelection(JSONObject(), tasks).isEmpty())
        assertTrue(DownloadTasks.readSelection(JSONObject().put("selectedDownloadIds", JSONArray()), tasks).isEmpty())
        assertTrue(DownloadTasks.readSelection(JSONObject().put("selectedDownloadIds", JSONArray().put("deleted")), tasks).isEmpty())
    }

    @Test fun downloadRateExcludesRestoredBytesAndResetsOnRetryOrNextFile() {
        val meter = DownloadSpeedMeter()
        val restored = 8L * 1024 * 1024
        assertNull(meter.sample(0, 0))
        assertNull(meter.sample(restored, 800))
        assertNull(meter.sample(restored + 128, 900))
        assertEquals(1024L, meter.sample(restored + 512, 1300))
        assertEquals(1024L, meter.sample(restored + 768, 1400))
        assertEquals(2048L, meter.sample(restored + 2560, 2300))
        assertNull(meter.sample(0, 2400))
        assertNull(meter.sample(512, 2500))
        assertEquals(512L, meter.sample(1024, 3500))
        assertNull(meter.sample(128, 3600))
    }

    @Test fun progressStaysFullAfterTransferThroughWritingAndCompletion() {
        val downloaded = DownloadTaskProgress(phase = DownloadPhase.DOWNLOADING, downloadedBytes = 4_194_304, totalBytes = 4_194_304)
        for (phase in listOf(DownloadPhase.EXTRACTING, DownloadPhase.WRITING, DownloadPhase.COMPLETE)) {
            val progress = downloaded.copy(phase = phase)
            assertTrue(progress.showIndicator)
            assertEquals(1f, requireNotNull(progress.indicatorProgress), 0f)
            assertEquals(downloaded.downloadedBytes, progress.downloadedBytes)
            assertEquals(downloaded.totalBytes, progress.totalBytes)
        }
        val unknown = downloaded.copy(phase = DownloadPhase.COMPLETE, totalBytes = null)
        assertTrue(unknown.showIndicator)
        assertEquals(1f, requireNotNull(unknown.indicatorProgress), 0f)
        assertEquals(0.5f, requireNotNull(downloaded.copy(downloadedBytes = 2_097_152, phase = DownloadPhase.WRITING).indicatorProgress), 0f)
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
    @Test fun draggedOrderIsSavedAndControlsBatchOrderWithoutChangingTaskContents() {
        val tasks = listOf(DownloadTask("a", "one", "https://example.com/a"),
            DownloadTask("b", "two", "https://example.com/b"), DownloadTask("c", "three", "https://example.com/c"))
        val moved = DownloadTasks.move(tasks, "c", 0)
        assertEquals(listOf("c", "a", "b"), moved.map { it.id })
        assertEquals(tasks.associateBy { it.id }, moved.associateBy { it.id })
        assertEquals(listOf("a", "b", "c"), tasks.map { it.id })
        val restored = DownloadTasks.read(JSONObject().put("downloadTasks", DownloadTasks.json(moved)))
        assertEquals(moved, restored)
        assertEquals(listOf("c", "a"), DownloadBatch.selected(restored, linkedSetOf("a", "c")).map { it.id })
        assertEquals(tasks, DownloadTasks.move(moved, "c", 2))
        assertSame(tasks, DownloadTasks.move(tasks, "missing", 0))
        assertSame(tasks, DownloadTasks.move(tasks, "a", -1))
        assertSame(tasks, DownloadTasks.move(tasks, "a", tasks.size))
        assertSame(tasks, DownloadTasks.move(tasks, "a", 0))
    }

    @Test fun onlyFoldedEnabledDownloadCardsAllowLongPressDragging() {
        for (enabled in listOf(false, true)) {
            for (expanded in listOf(false, true)) {
                assertEquals(enabled && !expanded,
                    box.dicts.app.ui.screens.downloadTaskDragEnabled(enabled, expanded))
            }
        }
        // An expanded task must not disable reordering of a different, folded task.
        assertFalse(box.dicts.app.ui.screens.downloadTaskDragEnabled(true, expanded = true))
        assertTrue(box.dicts.app.ui.screens.downloadTaskDragEnabled(true, expanded = false))
    }

}
