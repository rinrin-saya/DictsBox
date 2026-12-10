package box.dicts.app.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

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
}
