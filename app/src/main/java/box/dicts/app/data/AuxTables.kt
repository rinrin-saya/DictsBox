package box.dicts.app.data

import android.content.Context
import android.content.res.AssetManager
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream

class AuxTables private constructor(
    private val assets: AssetManager,
    private val customStore: CustomAuxTableStore?,
) {
    internal constructor(assets: AssetManager) : this(assets, null)
    constructor(context: Context) : this(context.applicationContext.assets, CustomAuxTableStore(context.applicationContext))
    private var cachedType: AuxType? = null
    private var cachedTable: Map<String, String> = emptyMap()
    private var cachedJson: String? = null

    @Synchronized
    fun map(type: AuxType, checkActive: () -> Unit = {}): Map<String, String> =
        snapshotMap(type, null, checkActive)

    @Synchronized
    internal fun snapshotMap(type: AuxType, expectedCustomFingerprint: String?, checkActive: () -> Unit = {}): Map<String, String> {
        loadIfNeeded(type, checkActive, expectedCustomFingerprint)
        return cachedTable
    }

    @Synchronized
    fun json(type: AuxType, checkActive: () -> Unit = {}): String {
        loadIfNeeded(type, checkActive)
        cachedJson?.let { return it }
        val sb = StringBuilder(cachedTable.size * 18)
        sb.append('{')
        var first = true
        var entriesSinceCheck = 0
        for ((char, code) in cachedTable) {
            if (++entriesSinceCheck % 128 == 0) checkActive()
            if (!first) sb.append(',')
            first = false
            sb.append(JSONObject.quote(char)).append(':').append(JSONObject.quote(code))
        }
        return sb.append('}').toString().also { cachedJson = it }
    }

    private fun loadIfNeeded(type: AuxType, checkActive: () -> Unit, expectedCustomFingerprint: String? = null) {
        checkActive()
        // The one user table can be replaced while this loader remains alive. Never reuse an old custom map/JSON.
        if (type != AuxType.OTHER && cachedType == type) return
        // Drop the previous table before inflating another one; only the selected table remains cached.
        cachedType = null
        cachedTable = emptyMap()
        cachedJson = null
        val table = if (type == AuxType.OTHER) {
            (customStore ?: throw ProcessingException("其他辅助需要用户码表数据源")).snapshotLoad(expectedCustomFingerprint, checkActive)
        } else load(type, checkActive)
        cachedTable = table
        cachedType = type
    }

    private fun load(type: AuxType, checkActive: () -> Unit): Map<String, String> {
        checkActive()
        val column = when (type) {
            AuxType.MOQI -> 1
            AuxType.ZIRAN -> 2
            AuxType.XIAOHE -> 3
            AuxType.KIRAKIRA -> 4
            AuxType.OTHER -> throw ProcessingException("其他辅助需要用户码表数据源")
        }
        val result = HashMap<String, String>(100_000)
        assets.open("aux_tables.tsv.deflate").use { raw ->
            val inflater = Inflater(true)
            try {
                InflaterInputStream(raw, inflater).use { input ->
                    BufferedReader(InputStreamReader(input, Charsets.UTF_8), 1 shl 16).useLines { lines ->
                        var linesRead = 0
                        lines.forEach { line ->
                            if (++linesRead % 128 == 0) checkActive()
                            if (line.isEmpty()) return@forEach
                            val parts = line.split('\t', limit = 5)
                            if (parts.size < 5 || parts.size <= column) return@forEach
                            val code = parts[column]
                            if (code.isNotEmpty() && code != "-") result[parts[0]] = code
                        }
                    }
                }
            } finally {
                inflater.end()
            }
        }
        return result
    }
}