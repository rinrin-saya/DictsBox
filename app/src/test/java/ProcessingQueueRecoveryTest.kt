package box.dicts.app.data

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ProcessingQueueRecoveryTest {
    private fun file(id: String, status: FileStatus = FileStatus.PENDING) = DictFile(id + ".txt", "", status, id = id)

    @Test fun roundTripPreservesOrderAndAllProcessingOptions() {
        val options = ProcessOptions(mode = ProcessMode.AUX_ONLY, auxType = AuxType.OTHER,
            auxSeparator = ":", replaceAux = false, replacePinyin = true, tone = ToneMode.TONELESS,
            inputEncoding = InputEncoding.GB18030, wordColumn = 3, pinyinColumn = 1, weight = 456,
            customAuxFingerprint = "a".repeat(64))
        val tasks = listOf(ProcessingQueueItem("b", true, options = options), ProcessingQueueItem("c", options = options))
        val root = JSONObject().put("version", 5).put("processingQueue", processingQueueJson(tasks))
        assertEquals(tasks, readProcessingQueue(root))
        val restored = recoverProcessingQueue(readProcessingQueue(root), listOf(file("c"), file("b")), setOf("b", "c"))
        assertEquals(listOf("b", "c"), restored.map { it.fileId })
        assertTrue(restored.none { it.autoCandidate })
        assertEquals(options, restored.first().options)
    }

    @Test fun recoveryDoesNotReplayCompletedCancelledFailedOrMissingInput() {
        val files = listOf(file("a", FileStatus.PINYIN_DONE), file("b"), file("c"),
            file("d", FileStatus.CANCELLED), file("e", FileStatus.FAILED))
        val saved = listOf("a", "b", "c", "d", "e").map { ProcessingQueueItem(it) }
        assertEquals(listOf("b"), recoverProcessingQueue(saved, files, setOf("a", "b", "d", "e")).map { it.fileId })
    }

    @Test fun legacyQueueUsesStableFileOrderButExplicitEmptyQueueStaysEmpty() {
        val files = listOf(file("c"), file("b"))
        assertEquals(listOf("c", "b"), recoverProcessingQueue(null, files, setOf("b", "c")).map { it.fileId })
        assertTrue(recoverProcessingQueue(emptyList(), files, setOf("b", "c")).isEmpty())
        assertNull(readProcessingQueue(JSONObject().put("version", 4)))
        assertThrows(IllegalArgumentException::class.java) { readProcessingQueue(JSONObject().put("version", 5)) }
    }

    @Test fun duplicateAndTraversalIdsDoNotSilentlyTurnIntoEmptyQueues() {
        for (ids in listOf(listOf("a", "a"), listOf("../a"))) {
            val root = JSONObject().put("version", 5).put("processingQueue", processingQueueJson(ids.map { ProcessingQueueItem(it) }))
            assertThrows(IllegalArgumentException::class.java) { readProcessingQueue(root) }
        }
    }
}
