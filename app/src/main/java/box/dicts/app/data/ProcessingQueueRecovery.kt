package box.dicts.app.data

import org.json.JSONArray
import org.json.JSONObject

internal data class ProcessingQueueItem(
    val fileId: String,
    val autoCandidate: Boolean = false,
    val specialFormat: SpecialDictionaryFormat? = null,
    val options: ProcessOptions? = null,
)

internal fun processingQueueJson(items: List<ProcessingQueueItem>): JSONArray = JSONArray().apply {
    items.forEach { item -> put(JSONObject().apply {
        put("fileId", item.fileId)
        put("autoCandidate", item.autoCandidate)
        put("specialFormat", item.specialFormat?.toJsonObject() ?: JSONObject.NULL)
        put("options", item.options?.let(::processingOptionsJson) ?: JSONObject.NULL)
    }) }
}

private fun processingOptionsJson(value: ProcessOptions): JSONObject = JSONObject().apply {
    put("mode", value.mode.name); put("auxType", value.auxType.name)
    put("auxSeparator", value.auxSeparator); put("replaceAux", value.replaceAux)
    put("replacePinyin", value.replacePinyin); put("tone", value.tone.name)
    put("outputDelimiter", value.outputDelimiter.name); put("inputEncoding", value.inputEncoding.name)
    put("wordColumn", value.wordColumn); put("pinyinColumn", value.pinyinColumn); put("weight", value.weight)
    put("customAuxFingerprint", value.customAuxFingerprint ?: JSONObject.NULL)
}

internal fun readProcessingQueue(root: JSONObject): List<ProcessingQueueItem>? {
    if (!root.has("processingQueue")) {
        require(root.getInt("version") < 5) { "队列记录缺失" }
        return null
    }
    val array = root.getJSONArray("processingQueue")
    val seen = hashSetOf<String>()
    return List(array.length()) { index ->
        val json = array.getJSONObject(index)
        val id = json.getString("fileId")
        require(id.matches(Regex("[A-Za-z0-9-]+")) && seen.add(id)) { "队列标识无效或重复" }
        val special = if (json.isNull("specialFormat")) null else
            requireNotNull(SpecialDictionaryFormat.fromJsonObject(json.getJSONObject("specialFormat"))) { "队列格式无效" }
        val options = if (json.isNull("options")) null else json.getJSONObject("options").let { option ->
            ProcessOptions(
                mode = ProcessMode.valueOf(option.getString("mode")),
                auxType = AuxType.valueOf(option.getString("auxType")),
                auxSeparator = option.getString("auxSeparator"),
                replaceAux = option.getBoolean("replaceAux"), replacePinyin = option.getBoolean("replacePinyin"),
                tone = ToneMode.valueOf(option.getString("tone")),
                outputDelimiter = OutputDelimiter.valueOf(option.getString("outputDelimiter")),
                inputEncoding = InputEncoding.valueOf(option.getString("inputEncoding")),
                wordColumn = option.getInt("wordColumn"), pinyinColumn = option.getInt("pinyinColumn"),
                weight = option.getInt("weight"),
                customAuxFingerprint = if (option.isNull("customAuxFingerprint")) null else option.getString("customAuxFingerprint"),
            ).also { value ->
                require(value.wordColumn in 1..128 && value.pinyinColumn in 1..128 && value.wordColumn != value.pinyinColumn)
                require(value.weight >= 0 && value.auxSeparator.isNotEmpty() && value.auxSeparator.length <= 16 &&
                    value.auxSeparator.none { it.isWhitespace() || it in "'’‘" || it.isLetterOrDigit() || it in '\u0300'..'\u036f' })
                require(value.customAuxFingerprint == null || value.customAuxFingerprint.matches(Regex("[0-9a-f]{64}|missing")))
            }
        }
        ProcessingQueueItem(id, json.optBoolean("autoCandidate"), special, options)
    }
}

internal fun recoverProcessingQueue(
    saved: List<ProcessingQueueItem>?, files: List<DictFile>, availableInputs: Set<String>,
): List<ProcessingQueueItem> {
    val eligible = files.filter { it.status == FileStatus.PENDING && it.id in availableInputs }.mapNotNull { it.id }.toSet()
    val candidates = saved ?: files.mapNotNull { file -> file.id?.let { ProcessingQueueItem(it, specialFormat = file.specialFormat) } }
    // A cold start never replays automatic exports, even when the previous run was a single file.
    return candidates.filter { it.fileId in eligible }.distinctBy { it.fileId }.map { it.copy(autoCandidate = false) }
}
