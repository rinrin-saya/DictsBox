package box.dicts.app.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionZipTargetTest {
    @Test fun acceptsCurrentAndLegacySessionVersions() {
        assertEquals(4, SESSION_FORMAT_VERSION)
        for (version in 1..SESSION_FORMAT_VERSION) assertTrue(isSupportedSessionVersion(version))
    }

    @Test fun rejectsMissingAndFutureSessionVersions() {
        for (version in listOf(-1, 0, SESSION_FORMAT_VERSION + 1, Int.MAX_VALUE)) {
            assertFalse(isSupportedSessionVersion(version))
        }
    }

    @Test fun parsesArchiveOrdinalWithoutTreatingEntryPathsAsIds() {
        assertEquals(ZipDetailTarget("owner-123", 2), parseZipDetailTarget("owner-123/2"))
        assertEquals(ZipDetailTarget("owner", 10_000), parseZipDetailTarget("owner/10000"))
    }

    @Test fun rejectsUnsafeOrNonCanonicalZipIds() {
        for (id in listOf("owner", "/1", "../1", "owner /1", "owner/0", "owner/-1", "owner/+1", "owner/01", "owner/1/2", "owner/10001", "owner/2147483648")) {
            assertNull(id, parseZipDetailTarget(id))
        }
    }
}
