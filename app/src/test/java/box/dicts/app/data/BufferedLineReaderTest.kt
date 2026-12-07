package box.dicts.app.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import java.io.StringReader

class BufferedLineReaderTest {
    @Test
    fun preservesEmptyLinesAndSeparatorsAcrossBufferBoundaries() {
        val actual = mutableListOf<Pair<String, String>>()
        BufferedLineReader(StringReader("alpha\r\n\nβ\rX\nlast"), {}, bufferSize = 2)
            .forEachLine { text, delimiter -> actual += text to delimiter }
        assertEquals(listOf("alpha" to "\r\n", "" to "\n", "β" to "\r", "X" to "\n", "last" to ""), actual)
    }

    @Test
    fun rejectsOverlongLineAtConfiguredBound() {
        var failure: ProcessingException? = null
        try {
            BufferedLineReader(StringReader("abcd\n"), {}, bufferSize = 2, maxLineChars = 3)
                .forEachLine { _, _ -> }
        } catch (error: ProcessingException) {
            failure = error
        }
        assertNotNull(failure)
    }
}
