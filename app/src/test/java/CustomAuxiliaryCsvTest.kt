package box.dicts.app.data

import java.io.ByteArrayInputStream
import java.io.InputStream
import java.nio.charset.CharacterCodingException
import kotlinx.coroutines.CancellationException
import org.junit.Assert.*
import org.junit.Test

class CustomAuxiliaryCsvTest {
    private fun parse(text: String) = parseCustomAuxiliaryCsv(text.byteInputStream())

    @Test fun sampleHeaderSupportsBmpAndSupplementaryCharacters() {
        assertEquals(linkedMapOf("〇" to "vv", "㐀" to "ca", "𱉼" to "gn"), parse("字,辅码\n〇,vv\n㐀,ca\n𱉼,gn\n"))
    }
    @Test fun quotedAlternativesKeepOrderAndRoundTrip() {
        val table = parse("\uFEFF字,辅码\r\n丰,\"sl,af,al\"\r\n你,aa\r\n")
        assertEquals("sl,af,al", table["丰"])
        assertEquals(table, parseCustomAuxiliaryCsv(ByteArrayInputStream(encodeCustomAuxiliaryCsv(table))))
    }
    @Test fun nonCsvNamesAreRejectedAndCsvIsCaseInsensitive() {
        requireAuxiliaryCsvName("aux.CSV")
        for (name in listOf("aux.txt", "aux.csv.txt", "csv", "")) {
            assertThrows(IllegalArgumentException::class.java) { requireAuxiliaryCsvName(name) }
        }
    }
    @Test fun malformedHeadersRowsQuotesCodesAndDuplicateCharactersAreRejected() {
        for (csv in listOf("", "字,辅码\n", "字,码\n你,aa", "字,辅码\n你好,aa", "字,辅码\n你,a", "字,辅码\n你,aaa",
            "字,辅码\n你,AA", "字,辅码\n你,aa,bb", "字,辅码\n你,\"aa", "字,辅码\n你,\"aa\"x", "字,辅码\n你,aa\n你,bb")) {
            assertThrows(csv, IllegalArgumentException::class.java) { parse(csv) }
        }
    }
    @Test fun invalidUtf8IsNotSilentlyReplaced() {
        assertThrows(CharacterCodingException::class.java) {
            parseCustomAuxiliaryCsv(ByteArrayInputStream(byteArrayOf(0xc3.toByte(), 0x28)))
        }
    }
    @Test fun excessiveInputIsRejectedBeforeUnboundedAllocation() {
        val input = object : InputStream() {
            override fun read(): Int = 'a'.code
            override fun read(bytes: ByteArray, off: Int, len: Int): Int { bytes.fill(97.toByte(), off, off + len); return len }
        }
        assertThrows(IllegalArgumentException::class.java) { parseCustomAuxiliaryCsv(input) }
    }
    @Test fun cancellationPropagates() {
        assertThrows(CancellationException::class.java) {
            parseCustomAuxiliaryCsv("字,辅码\n你,aa".byteInputStream()) { throw CancellationException("cancel") }
        }
    }
    @Test fun boundedRemoteFetchFollowsSafeRedirectsAndReturnsRawCsvBytes() {
        val csv = "字,辅码\n你,aa\n".toByteArray(Charsets.UTF_8)
        val requests = mutableListOf<String>()
        val fetched = downloadCustomAuxiliaryCsvBytes("https://example.com/start", openConnection = { url ->
            requests += url.toExternalForm()
            if (url.path == "/start") FakeCsvConnection(url, 302, ByteArray(0), "/table")
            else FakeCsvConnection(url, 200, csv)
        })
        assertArrayEquals(csv, fetched)
        assertEquals(listOf("https://example.com/start", "https://example.com/table"), requests)
        assertThrows(IllegalArgumentException::class.java) {
            parseCustomAuxiliaryCsv(ByteArrayInputStream("<html>not CSV</html>".toByteArray()))
        }
    }

    @Test fun remoteFetchRejectsHttpsDowngradeAndBodiesAboveCsvLimit() {
        assertThrows(IllegalArgumentException::class.java) {
            downloadCustomAuxiliaryCsvBytes("https://example.com/start", openConnection = { url ->
                FakeCsvConnection(url, 302, ByteArray(0), "http://example.com/table")
            })
        }
        val tooLarge = ByteArray(MAX_CUSTOM_AUX_BYTES + 1)
        assertThrows(IllegalArgumentException::class.java) {
            downloadCustomAuxiliaryCsvBytes("https://example.com/table", openConnection = { url ->
                FakeCsvConnection(url, 200, tooLarge)
            })
        }
    }

    private class FakeCsvConnection(
        url: java.net.URL,
        private val status: Int,
        private val body: ByteArray,
        private val redirect: String? = null,
    ) : java.net.HttpURLConnection(url) {
        override fun connect() = Unit
        override fun disconnect() = Unit
        override fun usingProxy() = false
        override fun getResponseCode(): Int = status
        override fun getHeaderField(name: String): String? = if (name.equals("Location", ignoreCase = true)) redirect else null
        override fun getInputStream(): InputStream = ByteArrayInputStream(body)
        override fun getContentLengthLong(): Long = body.size.toLong()
    }

    @Test fun directHttpAndHttpsCsvLinksPreserveQueryAndDropFragments() {
        assertEquals("https://example.com/table.csv?token=x", normalizeAuxiliaryCsvUrl(
            " https://example.com/table.csv?token=x#download ").toExternalForm())
        assertEquals("http://example.com/table?download=1", normalizeAuxiliaryCsvUrl(
            "http://example.com/table?download=1#top").toExternalForm())
    }

    @Test fun githubBlobFilePageIsMappedToRawPayloadUrl() {
        assertEquals("https://raw.githubusercontent.com/acme/dicts/main/aux/code.csv",
            normalizeAuxiliaryCsvUrl("https://github.com/acme/dicts/blob/main/aux/code.csv?plain=1#L10").toExternalForm())
    }

    @Test fun auxiliaryLinkRejectsNonHttpSchemesAndEmbeddedCredentials() {
        for (url in listOf("file:///sdcard/table.csv", "ftp://example.com/table.csv",
            "https://user@example.com/table.csv", "https:///missing-host.csv")) {
            assertThrows(IllegalArgumentException::class.java) { normalizeAuxiliaryCsvUrl(url) }
        }
    }

    @Test fun menuTypesAndLegacySelectionMatchTheNewConfiguration() {
        assertEquals(listOf("自然码", "小鹤", "墨奇", "kirakira", "其他辅助"), AuxType.entries.map { it.label })
        assertEquals(AuxType.KIRAKIRA, persistedAuxType("YUANMO"))
        assertEquals(AuxType.OTHER, persistedAuxType("OTHER"))
        assertEquals(AuxType.XIAOHE, persistedAuxType("XIAOHE"))
    }
    @Test fun missingTableUsesOnlyShortGuidanceWhileOtherFailuresKeepRetryHint() {
        assertEquals("请导入其他辅助码表", processingFailureDescription(MISSING_CUSTOM_AUX_TABLE_MESSAGE))
        assertEquals("处理失败 · 请重新导入后重试", processingFailureDescription(null))
        assertEquals("磁盘空间不足 · 请重新导入后重试", processingFailureDescription("磁盘空间不足"))
    }

}
