package kirakira.dokidoki.data.cloud

import java.io.File
import java.io.IOException
import java.util.concurrent.CancellationException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SafePackageTest {
    @get:Rule val temporary = TemporaryFolder()

    private fun archive(vararg entries: Pair<String, String>): File {
        val file = temporary.newFile()
        ZipOutputStream(file.outputStream(), Charsets.UTF_8).use { zip ->
            for ((name, text) in entries) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(text.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
        }
        return file
    }

    private fun stage(): File = File(temporary.root, "stage")

    @Test fun extractsNormallyAndPreservesHierarchyWithoutRecursingNestedZips() {
        val input = archive("lua/" to "", "lua/main.lua" to "return {}", "opencc/用户.txt" to "用户\t用戶", "nested.zip" to "not recursively expanded")
        assertTrue(SafePackage.isZip(input))
        val paths = SafePackage.extractZip(input, stage())
        assertEquals(listOf("lua/main.lua", "opencc/用户.txt", "nested.zip"), paths)
        assertEquals("return {}", File(stage(), "lua/main.lua").readText())
        assertEquals("用户\t用戶", File(stage(), "opencc/用户.txt").readText())
        assertTrue(File(stage(), "nested.zip").isFile)
        assertTrue(input.exists())
    }

    @Test fun rejectsTraversalWithoutTouchingAnExistingOutsideFile() {
        val outside = File(temporary.root, "outside.txt").apply { writeText("keep") }
        val input = archive("../outside.txt" to "replace")
        assertThrows(IOException::class.java) { SafePackage.extractZip(input, stage()) }
        assertEquals("keep", outside.readText())
        assertFalse(stage().exists())
        assertTrue(input.exists())
    }

    @Test fun rejectsAbsoluteBackslashDriveControlAndExcessiveDepthPaths() {
        for (path in listOf("/a", "../a", "a/../b", "a\\b", "C:/a", "a//b", "a/./b", "a\u0000b", "a\nb", "a/", "a/ b", "a\u202Eb")) {
            assertThrows(path, IllegalArgumentException::class.java) { SafePackage.safeRelativePath(path) }
        }
        assertThrows(IllegalArgumentException::class.java) { SafePackage.safeRelativePath((1..33).joinToString("/") { "a" }) }
        assertEquals("lua/main.lua", SafePackage.safeRelativePath("lua/main.lua"))
    }

    @Test fun refusesAnExistingDestinationAndLeavesItsContentsUntouched() {
        val existing = stage().apply { mkdir() }
        val marker = File(existing, "keep").apply { writeText("keep") }
        assertThrows(IOException::class.java) { SafePackage.extractZip(archive("a.txt" to "a"), existing) }
        assertEquals("keep", marker.readText())
    }

    @Test fun rejectsDuplicateCentralAndLocalEntryNames() {
        val input = archive("a.txt" to "one", "b.txt" to "two")
        val bytes = input.readBytes()
        val from = "b.txt".toByteArray()
        val to = "a.txt".toByteArray()
        var replacements = 0
        for (offset in 0..bytes.size - from.size) {
            if (from.indices.all { bytes[offset + it] == from[it] }) {
                to.copyInto(bytes, offset)
                replacements++
            }
        }
        assertEquals(2, replacements)
        input.writeBytes(bytes)
        assertThrows(IOException::class.java) { SafePackage.extractZip(input, stage()) }
        assertFalse(stage().exists())
    }

    @Test fun rejectsFileDirectoryAndCaseCollisions() {
        val inputs = listOf(
            archive("lua" to "file", "lua/main.lua" to "return {}"),
            archive("lua/main.lua" to "return {}", "lua" to "file"),
            archive("Lua/a.lua" to "a", "lua/b.lua" to "b"),
        )
        for (input in inputs) {
            assertThrows(IOException::class.java) { SafePackage.extractZip(input, stage()) }
            assertFalse(stage().exists())
        }
    }

    @Test fun rejectsUnixSymlinkModeFromCentralDirectory() {
        val input = archive("link" to "../outside")
        val bytes = input.readBytes()
        val central = centralOffset(bytes)
        bytes[central + 5] = 3 // creator OS = Unix
        putU32(bytes, central + 38, 0xa1ffL shl 16) // S_IFLNK | 0777
        input.writeBytes(bytes)
        assertThrows(IOException::class.java) { SafePackage.extractZip(input, stage()) }
        assertFalse(stage().exists())
    }

    @Test fun declaredOversizeAndInconsistentActualSizeAreRejectedWithoutHugeAllocations() {
        val oversized = archive("a.txt" to "abc")
        val bytes = oversized.readBytes()
        putU32(bytes, centralOffset(bytes) + 24, SafePackage.MAX_ENTRY_BYTES + 1)
        oversized.writeBytes(bytes)
        assertThrows(IOException::class.java) { SafePackage.extractZip(oversized, stage()) }
        val inconsistent = archive("a.txt" to "abc")
        val other = inconsistent.readBytes()
        putU32(other, centralOffset(other) + 24, 1)
        inconsistent.writeBytes(other)
        assertThrows(IOException::class.java) { SafePackage.extractZip(inconsistent, stage()) }
        assertFalse(stage().exists())
    }

    @Test fun expansionLimitBoundariesAreCheckedUsingLongCounters() {
        SafePackage.checkExpandedLimits(SafePackage.MAX_ENTRY_BYTES, SafePackage.MAX_TOTAL_BYTES)
        assertThrows(IOException::class.java) { SafePackage.checkExpandedLimits(SafePackage.MAX_ENTRY_BYTES + 1, 0) }
        assertThrows(IOException::class.java) { SafePackage.checkExpandedLimits(0, SafePackage.MAX_TOTAL_BYTES + 1) }
        assertThrows(IOException::class.java) { SafePackage.checkExpandedLimits(-1, 0) }
    }

    @Test fun cancellationCleansOnlyTheNewStageAndPreservesTheSource() {
        val input = archive("lua/main.lua" to "return {}")
        assertThrows(CancellationException::class.java) {
            SafePackage.extractZip(input, stage()) { if (stage().exists()) throw CancellationException("cancel") }
        }
        assertFalse(stage().exists())
        assertTrue(input.exists())
    }

    @Test fun sha256IsStreamingAndMatchesKnownVector() {
        val file = temporary.newFile().apply { writeText("abc") }
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", SafePackage.sha256(file))
        assertFalse(SafePackage.isZip(file))
    }

    private fun centralOffset(bytes: ByteArray): Int = (0..bytes.size - 4).first { offset ->
        bytes[offset] == 0x50.toByte() && bytes[offset + 1] == 0x4b.toByte() &&
            bytes[offset + 2] == 1.toByte() && bytes[offset + 3] == 2.toByte()
    }

    private fun putU32(bytes: ByteArray, offset: Int, value: Long) {
        for (index in 0..3) bytes[offset + index] = (value ushr (8 * index)).toByte()
    }
}
