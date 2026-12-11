package box.dicts.app.data

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction

internal const val MAX_CUSTOM_AUX_BYTES = 8 * 1024 * 1024
private const val MAX_CUSTOM_AUX_ROWS = 200_000
private val CUSTOM_AUX_CODE = Regex("[a-z]{2}(?:,[a-z]{2})*")

internal fun requireAuxiliaryCsvName(name: String) {
    require(name.endsWith(".csv", ignoreCase = true)) { "仅支持 CSV 辅助码表" }
}

/** The user table format is UTF-8 CSV: 字,辅码. A quoted code cell can contain ordered alternatives. */
internal fun parseCustomAuxiliaryCsv(input: InputStream, checkActive: () -> Unit = {}): Map<String, String> {
    val bytes = ByteArrayOutputStream()
    val buffer = ByteArray(16 * 1024)
    while (true) {
        checkActive()
        val count = input.read(buffer)
        if (count < 0) break
        require(bytes.size().toLong() + count <= MAX_CUSTOM_AUX_BYTES) { "辅助码表超过 8 MiB" }
        bytes.write(buffer, 0, count)
    }
    val decoder = Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
    val text = decoder.decode(ByteBuffer.wrap(bytes.toByteArray())).toString().removePrefix("\uFEFF")
    val table = linkedMapOf<String, String>()
    var hasHeader = false
    var rowCount = 0
    text.lineSequence().forEachIndexed { index, line ->
        if (index % 128 == 0) checkActive()
        if (line.isBlank()) return@forEachIndexed
        require(line.length <= 2048) { "辅助码表第 "+(index+1)+" 行过长" }
        val fields = auxiliaryCsvFields(line, index + 1)
        if (!hasHeader) {
            require(fields == listOf("字", "辅码")) { "辅助码表表头必须为 字,辅码" }
            hasHeader = true
        } else {
            require(fields.size == 2) { "辅助码表第 "+(index+1)+" 行必须有两列" }
            val character = fields[0]
            val code = fields[1]
            require(character.codePointCount(0, character.length) == 1 &&
                !character.any { it.isWhitespace() || it.isISOControl() || it == ',' || it == '"' } &&
                character.codePointAt(0) !in 0xD800..0xDFFF) { "辅助码表第 "+(index+1)+" 行的字无效" }
            require(CUSTOM_AUX_CODE.matches(code)) { "辅助码表第 "+(index+1)+" 行的辅码无效" }
            require(!table.containsKey(character)) { "辅助码表第 "+(index+1)+" 行的字重复" }
            require(++rowCount <= MAX_CUSTOM_AUX_ROWS) { "辅助码表超过 200000 行" }
            table[character] = code
        }
    }
    checkActive()
    require(hasHeader && table.isNotEmpty()) { "辅助码表为空" }
    return table
}

private fun auxiliaryCsvFields(line: String, number: Int): List<String> {
    val fields = ArrayList<String>(2)
    var position = 0
    while (true) {
        while (position < line.length && line[position] == ' ') position++
        val value = StringBuilder()
        if (position < line.length && line[position] == '"') {
            position++
            var closed = false
            while (position < line.length) {
                val char = line[position++]
                if (char != '"') value.append(char)
                else if (position < line.length && line[position] == '"') { value.append('"'); position++ }
                else { closed = true; break }
            }
            require(closed) { "辅助码表第 $number 行的引号未闭合" }
            while (position < line.length && line[position] == ' ') position++
            require(position == line.length || line[position] == ',') { "辅助码表第 $number 行的 CSV 格式无效" }
        } else {
            while (position < line.length && line[position] != ',') {
                require(line[position] != '"') { "辅助码表第 $number 行的 CSV 格式无效" }
                value.append(line[position++])
            }
        }
        fields += value.toString().trim()
        if (position >= line.length) break
        position++
    }
    return fields
}

internal fun encodeCustomAuxiliaryCsv(table: Map<String, String>, checkActive: () -> Unit = {}): ByteArray =
    buildString {
        append("字,辅码\n")
        table.entries.forEachIndexed { index, (character, code) ->
            if (index % 128 == 0) checkActive()
            append(character).append(',')
            if (',' in code) append('"').append(code).append('"') else append(code)
            append('\n')
        }
    }.toByteArray(Charsets.UTF_8)
