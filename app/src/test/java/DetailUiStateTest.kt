package box.dicts.app.data

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowStatFs
import box.dicts.app.ui.screens.otherReadingHeaderLabel
import box.dicts.app.ui.screens.detailPageMenuEntries
import box.dicts.app.ui.screens.detailPageMenuVisible
import box.dicts.app.ui.screens.detailEntriesWithPreviewOverrides
import box.dicts.app.ui.screens.otherReadingHeaderText
import box.dicts.app.ui.theme.DarkPalette
import box.dicts.app.ui.theme.LightPalette

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = android.app.Application::class)
class DetailUiStateTest {
    private fun entry(line: Int = 12): AmbiguousEntry = AmbiguousEntry(
        fileName = "sample.dict.yaml",
        line = line,
        message = "多音字：啊",
        fileId = "sample",
        pinyin = "ā",
        word = "啊",
        readings = listOf(AmbiguousReading("啊", "ā", listOf("á", "ǎ", "à"), index = 0)),
    )

    @Test fun neutralToneDisplayRemovesToneMarksAndNumericSuffixes() {
        assertEquals("ha lü ê→lü lu", neutralTonePinyin("hā lǚ ê→lǚ lu4"))
        assertEquals("windows10", neutralTonePinyin("windows10"))
    }

    @Test fun neutralToneAlternativesShowUniqueLightTonePinyinAndExcludeCurrent() {
        val reading = AmbiguousReading(
            character = "啊",
            used = "ā",
            others = listOf("á", "ǎ", "à"),
            index = 0,
            replacementValues = mapOf("á" to "á", "ǎ" to "ǎ", "à" to "à"),
        )
        assertEquals(listOf("á" to "a"), reading.neutralToneAlternatives("ā"))
        assertEquals(emptyList<Pair<String, String>>(), reading.neutralToneAlternatives("a"))
    }

    @Test fun neutralToneProjectionUpdatesNonPolyphonicSyllables() {
        val source = entry().copy(
            pinyin = "ā mā hā",
            word = "啊妈哈",
            readings = listOf(AmbiguousReading("啊", "ā", listOf("á"), index = 0)),
        )
        val changed = listOf(source).withReadingOverrides(
            mapOf("12:0" to "a", "12:1" to "ma", "12:2" to "ha"),
        ).single()
        assertEquals("a ma ha", changed.pinyin)
        assertEquals("ā→a", changed.readings.single().replacementLabel)
    }

    @Test fun tonePinyinIndicesExcludeDigitLiteralsInMixedWords() {
        val source = entry().copy(
            word = "A4windows10哈",
            pinyin = "A4 windows10 hā",
            readings = listOf(AmbiguousReading("哈", "hā", listOf("há"), index = 2)),
        )
        assertEquals(setOf(2), source.pinyinTokenIndicesForHanCharacters())
        assertEquals(emptySet<Int>(), pinyinTokenIndicesForHanCharacters("A4哈", "hā"))
        assertEquals(emptySet<Int>(), pinyinTokenIndicesForHanCharacters("windows10哈", "windows0 hā"))
    }

    @Test fun tonePinyinIndicesCoverEverySyllableInAllHanWords() {
        val source = entry().copy(
            word = "啊妈哈",
            pinyin = "ā mā hā",
            readings = listOf(AmbiguousReading("啊", "ā", listOf("á"), index = 0)),
        )
        assertEquals(setOf(0, 1, 2), source.pinyinTokenIndicesForHanCharacters())
    }

    @Test fun cancellationUsesItsOwnTimestamp() {
        val file = DictFile("sample", "", FileStatus.CANCELLED, processedAt = 100L, cancelledAt = 200L)
        assertEquals(200L, requireNotNull(file.displayTimeMillis))
        assertEquals(100L, file.processedAt)
    }

    @Test fun legacyCancellationDoesNotUseSuccessOrSourceTime() {
        val file = DictFile("sample", "", FileStatus.CANCELLED,
            processedAt = 100L, modifiedAt = 200L, importedAt = 300L)
        assertEquals(0L, file.cancelledAt)
        assertNull(file.displayTimeMillis)
    }

    @Test fun completedFileStillUsesProcessingTime() {
        val file = DictFile("sample", "", FileStatus.PINYIN_DONE, processedAt = 100L, cancelledAt = 200L)
        assertEquals(100L, requireNotNull(file.displayTimeMillis))
    }

    @Test fun unknownTimeIsNotInventedForPendingOrFailedFiles() {
        for (status in listOf(FileStatus.PENDING, FileStatus.FAILED)) {
            val file = DictFile("sample", "", status, modifiedAt = 200L, importedAt = 300L, cancelledAt = 400L)
            assertNull(file.displayTimeMillis)
        }
    }

    @Test fun modifiedSortUsesCompletionThenImportWithoutStatusGrouping() {
        val completed = DictFile("completed", "", FileStatus.PINYIN_DONE, processedAt = 200L, importedAt = 100L, modifiedAt = 900L)
        val imported = DictFile("imported", "", FileStatus.PENDING, importedAt = 300L, modifiedAt = 1L)
        val earlier = completed.copy(name = "earlier", processedAt = 150L, polyphonicHandled = true)
        val sorted = listOf(imported, completed, earlier).sortedBy { it.libraryModifiedTimeMillis }
        assertEquals(listOf(earlier, completed, imported), sorted)
        assertEquals(listOf(imported, completed, earlier), sorted.asReversed())
        for (status in FileStatus.values()) { assertEquals(200L, completed.copy(status = status, polyphonicHandled = true, cancelledAt = 999L).libraryModifiedTimeMillis) }
    }

    @Test fun modifiedSortUsesSourceTimeForLegacyRecords() {
        assertEquals(123L, DictFile("legacy", "", FileStatus.PENDING, modifiedAt = 123L).libraryModifiedTimeMillis)
        assertEquals(0L, DictFile("unknown", "", FileStatus.PENDING).libraryModifiedTimeMillis)
    }

    @Test fun noOverrideKeepsOriginalRowsAndNoMarker() {
        val source = listOf(entry())
        assertSame(source, source.withReadingOverrides(emptyMap()))
        assertNull(source.single().readings.single().replacedWith)
    }

    @Test fun auxiliaryCodesAreRemovedWithoutChangingPinyinOrInvalidSuffixes() {
        val input = "zhōu;kk sì;oe wǎn;oe bù;ab zhǐ;bl pèng;uy dào;gd chá;cm"
        assertEquals("zhōu sì wǎn bù zhǐ pèng dào chá", stripAuxiliaryCodesFromPinyin(input, ";"))
        val custom = "zhou:ab,cd si:xy"
        assertEquals("zhou si", stripAuxiliaryCodesFromPinyin(custom, ":"))
        assertEquals(custom, stripAuxiliaryCodesFromPinyin(custom, ";"))
        assertEquals("zhou;bad si;xy-z", stripAuxiliaryCodesFromPinyin("zhou;bad si;xy-z", ";"))
        assertEquals(input, stripAuxiliaryCodesFromPinyin(input, ""))
    }

    @Test fun confirmedOverrideUpdatesReadingAndAddsMarker() {
        val source = entry()
        val changed = listOf(source).withReadingOverrides(mapOf("12:0" to "á")).single()
        val reading = changed.readings.single()
        assertEquals("á", changed.pinyin)
        assertEquals("á", reading.used)
        assertEquals("á", reading.replacedWith)
        assertEquals("ā", reading.replacedFrom)
        assertEquals("ā→á", reading.replacementLabel)
        assertTrue("ā" in reading.others)
        assertTrue("á" !in reading.others)
        assertEquals("ā", source.pinyin)
        assertNull(source.readings.single().replacedWith)
    }

    @Test fun repeatedReplacementUsesLatestConfirmedValue() {
        val source = listOf(entry())
        val overrides = linkedMapOf("12:0" to "á")
        assertEquals("á", source.withReadingOverrides(overrides).single().readings.single().replacedWith)
        overrides["12:0"] = "ǎ"
        val changed = source.withReadingOverrides(overrides).single()
        assertEquals("ǎ", changed.pinyin)
        assertEquals("ǎ", changed.readings.single().replacedWith)
        assertEquals("ā→ǎ", changed.readings.single().replacementLabel)
    }

    @Test fun returningToOriginalReadingClearsCurrentReplacementMarker() {
        val source = listOf(entry())
        val restored = source.withReadingOverrides(mapOf("12:0" to "ā")).single()
        assertEquals("ā", restored.pinyin)
        assertEquals("ā", restored.readings.single().used)
        assertNull(restored.readings.single().replacedWith)
        assertNull(restored.readings.single().replacementLabel)
    }

    @Test fun overridesAreScopedToLineAndSyllable() {
        val source = entry().copy(pinyin = "ā ā", word = "啊啊", readings = listOf(
            AmbiguousReading("啊", "ā", listOf("á", "ǎ"), index = 0),
            AmbiguousReading("啊", "ā", listOf("á", "ǎ"), index = 1),
        ))
        val rows = listOf(source, entry(line = 20)).withReadingOverrides(mapOf("12:0" to "á", "12:1" to "ǎ"))
        assertEquals("á ǎ", rows.first().pinyin)
        assertEquals(listOf("á", "ǎ"), rows.first().readings.map { it.replacedWith })
        assertEquals("ā", rows.last().pinyin)
        assertNull(rows.last().readings.single().replacedWith)
    }

    @Test fun replacementValuesStillDriveActualPinyinProjection() {
        val source = entry().copy(readings = listOf(
            AmbiguousReading("啊", "ā", listOf("á"), index = 0,
                replacementValues = mapOf("ā" to "aa", "á" to "ab")),
        ))
        val changed = listOf(source).withReadingOverrides(mapOf("12:0" to "á")).single()
        assertEquals("ab", changed.pinyin)
        assertEquals("á", changed.readings.single().used)
        assertEquals("á", changed.readings.single().replacedWith)
        assertEquals("ab", changed.readings.single().replacementValues[changed.readings.single().used])
    }

    @Test fun flypyProjectionPreservesDisplayedReadingIdentity() {
        val source = entry().copy(readings = listOf(
            AmbiguousReading("啊", "ā", listOf("á"), index = 0,
                replacementValues = mapOf("ā" to "aa", "á" to "ab")),
        ))
        val changed = listOf(source).withReadingOverrides(mapOf("12:0" to "á"), alignFlypy = true).single()
        assertEquals("á", changed.pinyin)
        assertEquals("á", changed.readings.single().used)
        assertEquals("ab", changed.readings.single().replacementValues["á"])
    }

    @Test fun confirmedOverridesApplyToInMemoryFallbackRows() {
        val group = AmbiguousFileGroup("sample", "sample.dict.yaml", entries = listOf(entry()))
        assertNull(group.summary)
        val restoredOverrides = mapOf("12:0" to "á")
        val rows = group.entries.withReadingOverrides(restoredOverrides)
        assertEquals("á", rows.single().readings.single().replacedWith)
        assertEquals("ā", group.entries.single().pinyin)
    }

    @Test fun replacementMarkerIsAppendedToEachOtherReadingHeader() {
        val reading = AmbiguousReading(
            character = "哈",
            used = "hā",
            others = listOf("há"),
            index = 0,
            replacedFrom = "hā",
            replacedWith = "há",
        )
        assertEquals("哈 · 其他读音 · hā→há", otherReadingHeaderLabel(reading, alignFlypy = false))
        assertEquals("哈 · 其他编码", otherReadingHeaderLabel(reading, alignFlypy = true))
    }
    @Test fun replacementMarkerColorsOnlyTheSuffixBlueInBothThemes() {
        val reading = AmbiguousReading(
            character = "哈",
            used = "hā",
            others = listOf("há"),
            index = 0,
            replacedFrom = "hā",
            replacedWith = "há",
        )
        val prefix = "哈 · 其他读音 · "
        for (blue in listOf(LightPalette.accent, DarkPalette.accent)) {
            val label = otherReadingHeaderText(reading, alignFlypy = false, replacementColor = blue)
            assertEquals(prefix + "hā→há", label.text)
            val marker = label.spanStyles.single()
            assertEquals(prefix.length, marker.start)
            assertEquals(label.length, marker.end)
            assertEquals(blue, marker.item.color)
        }
    }

    @Test fun unchangedAndFlypyHeadersHaveNoReplacementColorSpan() {
        val reading = AmbiguousReading("哈", "hā", listOf("há"), index = 0)
        val unchanged = otherReadingHeaderText(reading, alignFlypy = false, replacementColor = LightPalette.accent)
        assertEquals("哈 · 其他读音", unchanged.text)
        assertTrue(unchanged.spanStyles.isEmpty())
        val flypy = otherReadingHeaderText(
            reading.copy(replacedFrom = "hā", replacedWith = "há"),
            alignFlypy = true,
            replacementColor = LightPalette.accent,
        )
        assertEquals("哈 · 其他编码", flypy.text)
        assertTrue(flypy.spanStyles.isEmpty())
    }

    @Test fun detailPagingMenuOnlyShowsForMultiplePages() {
        assertFalse(detailPageMenuVisible(200))
        assertTrue(detailPageMenuVisible(201))
    }

    @Test fun immediateDetailProjectionUsesConfirmedOverride() {
        val projected = detailEntriesWithPreviewOverrides(entry().let(::listOf), mapOf("12:0" to "á"), false)
        assertEquals("á", projected.single().pinyin)
        assertEquals("á", projected.single().readings.single().replacedWith)
    }
    @Test fun pendingPreviewOnConfirmedProjectionKeepsOriginalReadingIdentity() {
        val source = entry().copy(readings = listOf(
            AmbiguousReading(
                character = "啊",
                used = "ā",
                others = listOf("á", "ǎ"),
                index = 0,
                replacementValues = mapOf("ā" to "a1", "á" to "a2", "ǎ" to "a3"),
            ),
        ))
        val confirmed = listOf(source).withReadingOverrides(mapOf("12:0" to "á"))
        val preview = detailEntriesWithPreviewOverrides(confirmed, mapOf("12:0" to "ǎ"), false).single()
        val reading = preview.readings.single()

        assertEquals("a3", preview.pinyin)
        assertEquals("ǎ", reading.used)
        assertEquals("ā", reading.replacedFrom)
        assertEquals("ǎ", reading.replacedWith)
        assertEquals("ā→ǎ", reading.replacementLabel)
    }

    @Test fun pendingPreviewReturningToOriginalClearsMarkerAndRestoresMappedPinyin() {
        val source = entry().copy(
            pinyin = "a1",
            readings = listOf(AmbiguousReading(
                character = "啊",
                used = "ā",
                others = listOf("á"),
                index = 0,
                replacementValues = mapOf("ā" to "a1", "á" to "a2"),
            )),
        )
        val confirmed = listOf(source).withReadingOverrides(mapOf("12:0" to "á"))
        val restored = detailEntriesWithPreviewOverrides(confirmed, mapOf("12:0" to "ā"), false).single()
        val reading = restored.readings.single()

        assertEquals("a1", restored.pinyin)
        assertEquals("ā", reading.used)
        assertNull(reading.replacedFrom)
        assertNull(reading.replacedWith)
        assertNull(reading.replacementLabel)
    }

    @Test fun flypyPreviewOverlayKeepsDisplayedIdentityAndCanReturnToOriginal() {
        val source = entry()
        val confirmed = listOf(source).withReadingOverrides(mapOf("12:0" to "á"), alignFlypy = true)
        val pending = detailEntriesWithPreviewOverrides(confirmed, mapOf("12:0" to "ǎ"), true).single()
        assertEquals("ǎ", pending.pinyin)
        assertEquals("ā", pending.readings.single().replacedFrom)
        assertEquals("ǎ", pending.readings.single().replacedWith)

        val restored = detailEntriesWithPreviewOverrides(listOf(pending), mapOf("12:0" to "ā"), true).single()
        assertEquals("ā", restored.pinyin)
        assertNull(restored.readings.single().replacedFrom)
        assertNull(restored.readings.single().replacedWith)
    }

    @Test fun detailPagingMenuSeparatesTheInertPageLabelFromActions() {
        val groups = detailPageMenuEntries(2, loading = false, hasNextPage = true,
            onPrevious = {}, onNext = {})
        assertEquals(2, groups.size)
        val header = groups.first().items.single()
        assertEquals("第 3 页", header.text)
        assertTrue(header.enabled)
        assertNull(header.onClick)
        assertEquals(listOf("上一页", "下一页"), groups.last().items.map { it.text })
    }

    @Test fun detailPagingMenuRespectsPageBoundsAndLoading() {
        for (page in listOf(0, 2)) {
            for (hasNext in listOf(false, true)) {
                for (loading in listOf(false, true)) {
                    val actions = detailPageMenuEntries(page, loading, hasNext, {}, {}).last().items
                    assertEquals(!loading && page > 0, actions[0].enabled)
                    assertEquals(!loading && hasNext, actions[1].enabled)
                }
            }
        }
    }

    @Test fun detailPagingMenuKeepsPreviousAndNextCallbacksDistinct() {
        var previousCalls = 0
        var nextCalls = 0
        val actions = detailPageMenuEntries(1, loading = false, hasNextPage = true,
            onPrevious = { previousCalls++ }, onNext = { nextCalls++ }).last().items
        requireNotNull(actions[0].onClick).invoke()
        assertEquals(1, previousCalls)
        assertEquals(0, nextCalls)
        requireNotNull(actions[1].onClick).invoke()
        assertEquals(1, previousCalls)
        assertEquals(1, nextCalls)
    }

    @Test fun failedLibraryFilterImmediatelyFollowsCancelledAndMatchesOnlyFailures() {
        val filters = box.dicts.app.ui.screens.buildLibraryFilters(emptySet())
        assertEquals(listOf("取消", "失败"), filters.takeLast(2).map { it.label })
        assertEquals("失败", FileStatus.FAILED.label)
        for (status in FileStatus.entries) {
            assertEquals(status == FileStatus.FAILED,
                filters.last().matches(DictFile("sample.yaml", "", status)))
        }
    }

    @Test fun legacyMissingTableHintIsShortenedWithoutChangingOtherFailureDetails() {
        val old = "10 KB · 请先导入辅助码表 · 请重新导入后重试"
        assertEquals("10 KB · 请导入其他辅助码表", box.dicts.app.ui.screens.libraryFileDescription(old))
        val cleared = "10 KB · 处理缓存已清理，请重新导入处理"
        assertEquals("10 KB · 缓存已清理，请重新导入", box.dicts.app.ui.screens.libraryFileDescription(cleared))
        val other = "10 KB · 磁盘空间不足 · 请重新导入后重试"
        assertEquals(other, box.dicts.app.ui.screens.libraryFileDescription(other))
    }

    @Test fun detailDismissalKeepsFileIdentityUntilTheExitAnimationFinishes() {
        val opened = box.dicts.app.AmbiguityDetailNavigation().show("sample")
        val closing = opened.dismiss()
        assertFalse(closing.isOpen)
        assertEquals("sample", closing.fileId)
        assertNull(closing.finishDismissal().fileId)
        assertFalse(closing.finishDismissal().isOpen)
    }

    @Test fun completedOldExitCannotClearAReopenedDetail() {
        val closing = box.dicts.app.AmbiguityDetailNavigation().show("first").dismiss()
        for (fileId in listOf("first", "second")) {
            val reopened = closing.show(fileId)
            assertSame(reopened, reopened.finishDismissal())
            assertEquals(fileId, reopened.finishDismissal().fileId)
            assertTrue(reopened.finishDismissal().isOpen)
        }
    }

    @Test fun compactDetailStoreRoundTripsAndFindsEntriesViaBinarySearch() {
        val tempDir = java.nio.file.Files.createTempDirectory("compact-detail-test").toFile()
        ShadowStatFs.registerStats(tempDir, 16_384, 16_384, 16_384)
        try {
            val writer = AmbiguousDetailWriter(tempDir)
            val batch = org.json.JSONArray()
            for (i in 1..120) {
                val lineNo = i * 3
                val reading = org.json.JSONObject()
                    .put("character", "行")
                    .put("index", 1)
                    .put("used", "háng")
                    .put("others", org.json.JSONArray(listOf("xíng", "hàng")))
                    .put("toneUnspecified", false)
                    .put("replacementValues", org.json.JSONObject().put("háng", "hang").put("xíng", "xing"))
                batch.put(
                    org.json.JSONObject()
                        .put("line", lineNo)
                        .put("word", "银行$i")
                        .put("pinyin", "yín háng")
                        .put("readings", org.json.JSONArray().put(reading)),
                )
            }
            writer.append(batch, "huge.dict.yaml", "file-1", 1234L)
            writer.close()
            val summary = writer.summaries().single()
            assertEquals(120, summary.count)
            val hit = AmbiguousDetailReader.findEntry(summary, 213, "银行71")
            assertEquals(213, hit?.line)
            assertEquals("银行71", hit?.word)
            assertEquals("多音字：银行71（行）", hit?.message)
            assertEquals("file-1", hit?.fileId)
            assertEquals("huge.dict.yaml", hit?.fileName)
            assertEquals("xing", hit?.readings?.single()?.replacementValues?.get("xíng"))
            assertNull(AmbiguousDetailReader.findEntry(summary, 213, "错词"))
            assertNull(AmbiguousDetailReader.findEntry(summary, 214, "银行71"))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test fun compressedManagedOutputRoundTripsThroughCopyAndLinePatcher() {
        val tempDir = java.nio.file.Files.createTempDirectory("gzip-output-test").toFile()
        ShadowStatFs.registerStats(tempDir, 16_384, 16_384, 16_384)
        try {
            val source = java.io.File(tempDir, "owner-0-v0-test.bin")
            val destination = java.io.File(tempDir, "owner-0-v1-test.bin")
            val original = "header\r\n银行\tyín;ab háng;cd\t10\r\n行\tháng;ef\t20\n"
            java.io.FileOutputStream(source).use { fos ->
                ManagedOutputStreamCodec.openGzipOutput(fos).use { gz ->
                    gz.write(original.toByteArray(Charsets.UTF_8))
                }
            }
            assertTrue(ManagedOutputStreamCodec.isGzip(source))
            val sourceBytes = source.readBytes()
            val copied = java.io.ByteArrayOutputStream()
            val digest = OutputReceiptAccess.copyFile(source, copied)
            assertEquals(original, copied.toString(Charsets.UTF_8.name()))
            assertEquals(original.toByteArray(Charsets.UTF_8).size.toLong(), digest.sizeBytes)
            assertTrue(OutputLinePatcher.replaceReading(
                output = destination,
                source = source,
                line = 2,
                pinyinColumn = 2,
                wordColumn = 1,
                syllableIndex = 1,
                reading = "xíng",
                auxSeparator = ";",
                replacementValue = "xíng",
                expectedValue = "háng",
                expectedWord = "银行",
            ))
            assertTrue(ManagedOutputStreamCodec.isGzip(destination))
            assertArrayEquals(sourceBytes, source.readBytes())
            assertFalse(java.io.File(destination.path + ".new").exists())
            val patchedOut = java.io.ByteArrayOutputStream()
            OutputReceiptAccess.copyFile(destination, patchedOut)
            assertEquals("header\r\n银行\tyín;ab xíng;cd\t10\r\n行\tháng;ef\t20\n", patchedOut.toString(Charsets.UTF_8.name()))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test fun insufficientSpaceRejectsWritesAndRollsBackANewOutputRevision() {
        val tempDir = java.nio.file.Files.createTempDirectory("low-space-output-test").toFile()
        ShadowStatFs.registerStats(tempDir, 16_384, 1_024, 1_024)
        try {
            val sink = java.io.ByteArrayOutputStream()
            val stream = SpaceCheckingOutputStream(sink, tempDir)
            assertThrows(java.io.IOException::class.java) { stream.write(byteArrayOf(1)) }
            assertEquals(0, sink.size())
            val source = java.io.File(tempDir, "source.bin")
            java.io.FileOutputStream(source).use { raw ->
                ManagedOutputStreamCodec.openGzipOutput(raw).use { gzip ->
                    gzip.write("银行\tháng\n".toByteArray(Charsets.UTF_8))
                }
            }
            val original = source.readBytes()
            val destination = java.io.File(tempDir, "next.bin")
            assertThrows(java.io.IOException::class.java) {
                OutputLinePatcher.replaceReading(output = destination, source = source,
                    line = 1, pinyinColumn = 2, syllableIndex = 0, reading = "xíng",
                    auxSeparator = ";", expectedWord = "银行", expectedValue = "háng")
            }
            assertArrayEquals(original, source.readBytes())
            assertFalse(destination.exists())
            assertFalse(java.io.File(destination.path + ".new").exists())
            assertFalse(java.io.File(destination.path + ".bak").exists())
        } finally {
            ShadowStatFs.unregisterStats(tempDir)
            tempDir.deleteRecursively()
        }
    }

    @Test fun streamWithOverridesPatchesTargetLinesAndPreservesDelimiters() {
        val original = "header\r\n银行\tyín;ab háng;cd\t10\r\n重庆\tzhòng qìng\t20\n"
        val out = java.io.ByteArrayOutputStream()
        val overrides = listOf(
            ReadingLineOverride(
                line = 2,
                pinyinColumn = 2,
                wordColumn = 1,
                auxSeparator = ";",
                syllableOverrides = mapOf(1 to "xíng"),
            ),
        )
        val digest = OutputLinePatcher.streamWithOverrides(
            original.byteInputStream(Charsets.UTF_8),
            out,
            overrides,
        )
        val expected = "header\r\n银行\tyín;ab xíng;cd\t10\r\n重庆\tzhòng qìng\t20\n"
        assertEquals(expected, out.toString(Charsets.UTF_8.name()))
        assertEquals(expected.toByteArray(Charsets.UTF_8).size.toLong(), digest.sizeBytes)
    }

}
