package box.dicts.app.data
import java.io.File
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
}
@Test fun receiptRoundTripAndRevisionMatch(){val f=tmp.newFile().apply{writeText("data")};val d=OutputReceiptAccess.digestFile(f);val r=ExternalOutputReceipt("owner:0",2,null,f.canonicalPath,null,null,f.name,d.sizeBytes,d.sha256);assertTrue(r.matches("owner:0",2));assertFalse(r.matches("owner:0",1));assertEquals(r,ExternalOutputReceipt.fromJsonObject(r.toJsonObject()))}
@Test fun invalidLocationAndChangedBytesAreRejected(){val f=tmp.newFile().apply{writeText("old")};val d=OutputReceiptAccess.digestFile(f);val r=ExternalOutputReceipt("owner:0",0,null,f.canonicalPath,null,null,f.name,d.sizeBytes,d.sha256);assertFalse(r.copy(uri="content://provider/x").isValid());assertFalse(r.copy(archiveEntry="../x").isValid());assertTrue(OutputReceiptAccess.fileMatches(f,r));f.writeText("new");assertFalse(OutputReceiptAccess.fileMatches(f,r))}
}
