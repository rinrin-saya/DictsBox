package box.dicts.app.data
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
class OutputReceiptTest{
@get:Rule val tmp=TemporaryFolder()
@Test fun generationQualifiedOutputIdentityKeepsOwnerAndIndex(){val id=parseOutputIdentity("owner-123:2-550e8400-e29b-41d4-a716-446655440000");assertEquals("owner-123",id?.ownerFileId);assertEquals(2,id?.outputIndex);assertNull(parseOutputIdentity("../outside:0-abc"));assertNull(parseOutputIdentity("owner:10000-abc"))}
@Test fun referencedOutputsNeverUseOverwriteMode(){
    assertEquals(ExportConflictMode.RENAME, exportConflictMode(ExportConflictMode.OVERWRITE, true))
    assertEquals(ExportConflictMode.RENAME, exportConflictMode(ExportConflictMode.RENAME, true))
    assertEquals(ExportConflictMode.OVERWRITE, exportConflictMode(ExportConflictMode.OVERWRITE, false))
    assertEquals("custom.dict.yaml", selectExportTargetName(
        requestedName = "custom.dict.yaml",
        conflictMode = ExportConflictMode.OVERWRITE,
        existingNames = setOf("custom.dict.yaml"),
        protectedNames = setOf("other.dict.yaml"),
    ))
    assertEquals("custom (1).dict.yaml", selectExportTargetName(
        requestedName = "custom.dict.yaml",
        conflictMode = ExportConflictMode.OVERWRITE,
        existingNames = setOf("custom.dict.yaml"),
        protectedNames = setOf("custom.dict.yaml"),
    ))
}
@Test fun receiptRoundTripAndRevisionMatch(){val f=tmp.newFile().apply{writeText("data")};val d=OutputReceiptAccess.digestFile(f);val r=ExternalOutputReceipt("owner:0",2,null,f.canonicalPath,null,null,f.name,d.sizeBytes,d.sha256);assertTrue(r.matches("owner:0",2));assertFalse(r.matches("owner:0",1));assertEquals(r,ExternalOutputReceipt.fromJsonObject(r.toJsonObject()))}
@Test fun invalidLocationAndChangedBytesAreRejected(){val f=tmp.newFile().apply{writeText("old")};val d=OutputReceiptAccess.digestFile(f);val r=ExternalOutputReceipt("owner:0",0,null,f.canonicalPath,null,null,f.name,d.sizeBytes,d.sha256);assertFalse(r.copy(uri="content://provider/x").isValid());assertFalse(r.copy(archiveEntry="../x").isValid());assertTrue(OutputReceiptAccess.fileMatches(f,r));f.writeText("new");assertFalse(OutputReceiptAccess.fileMatches(f,r))}

    @Test fun reopensDirectFileAndExactZipEntry() {
        val source = tmp.newFile().apply { writeText("ā→á\n") }
        val digest = OutputReceiptAccess.digestFile(source)
        val receipt = ExternalOutputReceipt("owner:0", 0L, localPath = source.path, displayName = source.name,
            sizeBytes = digest.sizeBytes, sha256 = digest.sha256)
        val direct = ByteArrayOutputStream()
        assertEquals(digest, OutputReceiptAccess.copyVerifiedStream(receipt, direct) { source.inputStream() })
        assertArrayEquals(source.readBytes(), direct.toByteArray())
        val archive = tmp.newFile()
        ZipOutputStream(archive.outputStream()).use { zip ->
            for ((name, bytes) in listOf("another.txt" to "other".toByteArray(), "result.txt" to source.readBytes())) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        val archived = receipt.copy(localPath = archive.path, archiveEntry = "result.txt")
        val extracted = ByteArrayOutputStream()
        assertEquals(digest, OutputReceiptAccess.copyVerifiedStream(archived, extracted) { archive.inputStream() })
        assertArrayEquals(source.readBytes(), extracted.toByteArray())
        assertThrows(ExternalOutputUnavailable::class.java) {
            OutputReceiptAccess.copyVerifiedStream(archived.copy(archiveEntry = "absent.txt"), null) { archive.inputStream() }
        }
    }

    @Test fun distinguishesModifiedSourceFromUnwritableDestination() {
        val file = tmp.newFile().apply { writeText("old") }
        val digest = OutputReceiptAccess.digestFile(file)
        val receipt = ExternalOutputReceipt("owner:0", 0L, localPath = file.path, displayName = file.name,
            sizeBytes = digest.sizeBytes, sha256 = digest.sha256)
        val error = IOException("destination full")
        val failing = object : OutputStream() { override fun write(value: Int) { throw error } }
        assertSame(error, assertThrows(IOException::class.java) {
            OutputReceiptAccess.copyVerifiedStream(receipt, failing) { file.inputStream() }
        })
        file.writeText("new") // Same length: a size-only check would accept this.
        assertEquals(receipt, assertThrows(ExternalOutputUnavailable::class.java) {
            OutputReceiptAccess.copyVerifiedStream(receipt, null) { file.inputStream() }
        }.receipt)
    }

    @Test fun releasesOnlyMatchingPrivateDuplicateAndKeepsDirtyOrUnverifiedResult() {
        val directory = tmp.newFolder("outputs")
        val internalFile = File(directory, "owner-0-v2-example.bin").apply { writeText("edited") }
        val exported = tmp.newFile().apply { writeText("edited") }
        val digest = OutputReceiptAccess.digestFile(exported)
        val receipt = ExternalOutputReceipt("owner:0-generation", 2L, localPath = exported.path,
            displayName = exported.name, sizeBytes = digest.sizeBytes, sha256 = digest.sha256)
        val current = ProcessOutput(internalFile.name, internalFile, result = emptyProcessResult(),
            outputId = receipt.outputId, revision = 2L, receipt = receipt)
        assertFalse(OutputReceiptAccess.removeVerifiedDuplicate(directory, current.copy(receipt = null)) { true })
        assertFalse(OutputReceiptAccess.removeVerifiedDuplicate(directory, current.copy(receipt = receipt.copy(revision = 1L))) { true })
        assertFalse(OutputReceiptAccess.removeVerifiedDuplicate(directory, current.copy(receipt = receipt.copy(localPath = internalFile.path))) { true })
        assertFalse(OutputReceiptAccess.removeVerifiedDuplicate(directory, current.copy(file = exported)) { true })
        assertFalse(OutputReceiptAccess.removeVerifiedDuplicate(directory, current) { false })
        internalFile.writeText("latest")
        assertFalse(OutputReceiptAccess.removeVerifiedDuplicate(directory, current) { true })
        assertEquals("latest", internalFile.readText())
        internalFile.writeText("edited")
        assertTrue(OutputReceiptAccess.removeVerifiedDuplicate(directory, current) { true })
        assertFalse(internalFile.exists())
        assertEquals("edited", exported.readText())
    }

    @Test fun versionZeroManagedOutputsAcceptLegacyAndUniqueCandidatesOnly() {
        val directory = tmp.newFolder("zero-output")
        val legacy = File(directory, "owner-0.bin").apply { writeText("legacy") }
        val candidate = File(directory, "owner-0-v0-unique.bin").apply { writeText("current") }
        fun output(file: File) = ProcessOutput("result.txt", file, result = emptyProcessResult(), outputId = "owner:0-generation")
        assertTrue(OutputReceiptAccess.isManagedOutput(directory, output(legacy)))
        assertTrue(OutputReceiptAccess.isManagedOutput(directory, output(candidate)))
        val wrong = File(directory, "owner-0-v1-unique.bin").apply { writeText("wrong revision") }
        assertFalse(OutputReceiptAccess.isManagedOutput(directory, output(wrong)))
        val outside = tmp.newFile("owner-0-v0-outside.bin")
        assertFalse(OutputReceiptAccess.isManagedOutput(directory, output(outside)))
    }
}
