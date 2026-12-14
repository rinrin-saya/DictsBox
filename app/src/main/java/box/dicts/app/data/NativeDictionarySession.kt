package box.dicts.app.data

import android.content.res.AssetManager
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CancellationException

private const val MAX_JSONL_DETAIL_RECORDS = 1024
private const val MAX_JSONL_DETAIL_UTF16_BYTES = 512L * 1024L

/**
 * Kotlin owns the one-time Rime prelude and the native handle, not body conversion.
 * Each worker owns a session; clones share only immutable native source tables/plan.
 * Native failure is fatal: there is intentionally no Kotlin body fallback.
 */
internal class NativeDictionarySession private constructor(
    private val assets: AssetManager?,
    private val options: ProcessOptions?,
    pinyin: KotlinPinyin?,
    private val checkActive: () -> Unit,
    private val auxiliary: (() -> Map<String, String>)?,
    private var handle: Long,
) : AutoCloseable {
    constructor(
        assets: AssetManager,
        options: ProcessOptions,
        pinyin: KotlinPinyin,
        checkActive: () -> Unit = {},
        auxTable: Map<String, String>? = null,
    ) : this(assets, options, pinyin, checkActive, {
        auxTable ?: if (options.mode == ProcessMode.PINYIN_ONLY || options.mode == ProcessMode.AUX_STRIP) {
            emptyMap()
        } else AuxTables(assets).map(options.auxType, checkActive)
    }, 0L)

    private val prefix = if (options != null && pinyin != null) {
        KotlinDictionarySession(options, emptyMap(), pinyin, checkActive)
    } else null
    private var prefixReport: JSONObject? = null
    private var prefixOutputLines = 0
    private var closed = false

    var zipOutputCoordinates: Boolean = false
        set(value) {
            active()
            prefix?.zipOutputCoordinates = value
            if (handle != 0L) NativeDictionaryNative.setZipCoordinates(handle, value)
            field = value
        }

    private fun active() {
        check(!closed) { "原生行会话已关闭" }
        checkActive()
        if (Thread.currentThread().isInterrupted) throw CancellationException("原生行会话已取消")
    }

    internal fun isBodyCandidate(raw: String): Boolean {
        active()
        return handle != 0L || requireNotNull(prefix).isBodyCandidate(raw)
    }

    /** Called on the coordinator before workers clone this immutable plan. */
    internal fun prepareForChunks() {
        active()
        if (handle != 0L) return
        val prelude = requireNotNull(prefix)
        prelude.prepareForChunks()
        val initial = prelude.report()
        val table = requireNotNull(auxiliary).invoke()
        val keys = ArrayList<String>(table.size)
        val values = ArrayList<String>(table.size)
        table.entries.forEachIndexed { index, entry ->
            if (index % 128 == 0) active()
            keys.add(entry.key)
            values.add(entry.value)
        }
        active()
        val native = NativeDictionaryNative.create(
            requireNotNull(assets), prelude.nativeBodyConfig(initial.getInt("no") + 1, false),
            prelude.nativeInputColumns(), prelude.nativeOutputColumns(), keys.toTypedArray(), values.toTypedArray(),
        )
        if (native == 0L) throw ProcessingException("C++ 行引擎未能初始化，未回退到 Kotlin")
        // Publish immediately so a later cancellation still has an owner that can release it.
        handle = native
        prefixReport = initial
        prefixOutputLines = prelude.outputLineCount
        active()
    }

    internal fun newWorkerSession(
        firstLineNumber: Int,
        workerCheckActive: () -> Unit,
        deferSpecialFailureClassification: Boolean,
    ): NativeDictionarySession {
        active()
        require(firstLineNumber >= 1) { "行号必须从 1 开始" }
        check(handle != 0L) { "并行处理计划尚未冻结" }
        val native = NativeDictionaryNative.clone(handle, firstLineNumber, deferSpecialFailureClassification)
        if (native == 0L) throw ProcessingException("C++ 工作会话未能初始化")
        try {
            return NativeDictionarySession(null, null, null, workerCheckActive, null, native).also {
                it.zipOutputCoordinates = zipOutputCoordinates
            }
        } catch (error: Throwable) {
            NativeDictionaryNative.close(native)
            throw error
        }
    }

    fun convertLine(raw: String, delimiter: String = ""): String? {
        active()
        if (handle == 0L && !requireNotNull(prefix).isBodyCandidate(raw)) {
            return prefix.convertLine(raw, delimiter)
        }
        prepareForChunks()
        return convertLines(arrayOf(raw)).single()
    }

    /** Body-only bounded batch. Delimiters remain owned by the unchanged streaming writer. */
    internal fun convertLines(lines: Array<String>): Array<String> {
        active()
        prepareForChunks()
        require(lines.size <= 1024) { "原生行批次超过 1024 行预算" }
        for (line in lines) {
            active()
            if (line.length > 256 * 1024) throw ProcessingException("单行超过 256 KiB 字符预算，未截断输入")
        }
        val output = try {
            NativeDictionaryNative.convert(handle, lines)
        } catch (error: CancellationException) {
            // CancellationException extends IllegalStateException. A cancellation
            // raised inside JNI must keep its type, just like active() cancellation.
            throw error
        } catch (error: IllegalStateException) {
            // JNI uses a platform exception with a stable String constructor. Preserve
            // the public processing failure contract; never re-run the body in Kotlin.
            throw ProcessingException(error.message ?: "C++ 词库正文处理失败", error)
        }
        check(output.size == lines.size) { "C++ 行批次返回数量不一致" }
        for (line in output) {
            active()
            if (line.length > 2 * 1024 * 1024) throw ProcessingException("单行输出超过 2 MiB 字符预算，未截断输出")
        }
        active()
        return output
    }

    val pendingDetailCount: Int get() {
        active()
        return if (handle == 0L) requireNotNull(prefix).pendingDetailCount
        else NativeDictionaryNative.pendingDetailCount(handle)
    }

    internal val outputLineCount: Int get() {
        active()
        return if (handle == 0L) requireNotNull(prefix).outputLineCount
        else prefixOutputLines + NativeDictionaryNative.outputLineCount(handle)
    }

    fun takeDetails(limit: Int = 256): JSONArray {
        active()
        if (handle == 0L) return requireNotNull(prefix).takeDetails(limit)
        return adjustCoordinates(JSONArray(NativeDictionaryNative.takeDetails(handle, limit.coerceAtLeast(0))))
    }

    /** Encoded JSONL is only safe on non-ZIP body workers, never on a prefix/parent. */
    internal fun takeBodyDetailsJsonl(limit: Int = 256, maxUtf16Bytes: Long = MAX_JSONL_DETAIL_UTF16_BYTES): String {
        active()
        require(handle != 0L && prefix == null && !zipOutputCoordinates) {
            "JSONL 详情排空仅允许非 ZIP 原生正文工作会话"
        }
        if (limit <= 0 || maxUtf16Bytes <= 0L) return ""
        require(limit <= MAX_JSONL_DETAIL_RECORDS) { "JSONL 详情批次超过 $MAX_JSONL_DETAIL_RECORDS 条预算" }
        require(maxUtf16Bytes <= MAX_JSONL_DETAIL_UTF16_BYTES) { "JSONL 详情批次超过 UTF-16 字节预算" }
        // Failure is fatal to the current worker; there is no legacy drain/replay fallback.
        return NativeDictionaryNative.takeBodyDetailsJsonl(handle, limit, maxUtf16Bytes)
    }

    private fun adjustCoordinates(details: JSONArray): JSONArray {
        if (prefixOutputLines != 0) for (index in 0 until details.length()) {
            details.optJSONObject(index)?.optJSONObject("zipTarget")?.let { target ->
                target.put("outputLine", target.getInt("outputLine") + prefixOutputLines)
            }
        }
        return details
    }

    internal fun takeDeferredEvents(): List<KotlinSessionEvent> {
        active()
        if (handle == 0L) return requireNotNull(prefix).takeDeferredEvents()
        val events = JSONArray(NativeDictionaryNative.takeEvents(handle))
        return (0 until events.length()).map { index ->
            val event = events.getJSONObject(index)
            val line = event.getInt("line")
            when (val type = event.getString("type")) {
                "count" -> KotlinSessionCountEvent(line, event.getString("reason"))
                "sample" -> KotlinSessionSampleEvent(line, event.getString("sample"))
                "missing" -> KotlinSessionMissingEvent(line, event.getString("character"))
                "failure" -> KotlinSessionSpecialFailureEvent(line, event.getString("raw"), event.getBoolean("missingSensitive"))
                else -> error("未知原生事件：$type")
            }
        }
    }

    fun report(): JSONObject {
        active()
        if (handle == 0L) return requireNotNull(prefix).report()
        val body = JSONObject(NativeDictionaryNative.report(handle))
        body.optJSONArray("polyphonicDetails")?.let(::adjustCoordinates)
        val initial = prefixReport ?: return body
        body.put("no", maxOf(initial.optInt("no"), body.optInt("no")))
        for (key in listOf("coded", "pyAdded", "pyReplaced", "auxAdded", "auxStripped", "polyphonic")) {
            val count = initial.optInt(key) + body.optInt(key)
            if (key != "pyReplaced" || count != 0) body.put(key, count)
        }
        val counts = JSONObject(initial.getJSONObject("counts").toString())
        val bodyCounts = body.getJSONObject("counts")
        for (key in bodyCounts.keys()) counts.put(key, counts.optInt(key) + bodyCounts.getInt(key))
        body.put("counts", counts)
        for (key in listOf("samples", "missing", "polyphonicSamples", "polyphonicDetails")) {
            val combined = JSONArray()
            val seen = HashSet<String>()
            for (source in listOf(initial.getJSONArray(key), body.getJSONArray(key))) {
                for (index in 0 until source.length()) {
                    if (key == "samples" && combined.length() >= 60) break
                    val value = source.get(index)
                    if (key != "missing" || seen.add(value.toString())) combined.put(value)
                }
            }
            body.put(key, combined)
        }
        if (initial.optString("phase") == "body") body.put("phase", "body")
        return body
    }

    /** Always legal during cancellation; no checkActive and no finalizer races. */
    override fun close() {
        if (closed) return
        closed = true
        val native = handle
        handle = 0L
        if (native != 0L) NativeDictionaryNative.close(native)
    }
}

@Suppress("KotlinJniMissingFunction")
private object NativeDictionaryNative {
    init { System.loadLibrary("dictsbox_native") }
    @JvmStatic external fun create(assets: AssetManager, config: Array<String>, input: Array<String>,
        output: Array<String>?, auxKeys: Array<String>, auxValues: Array<String>): Long
    @JvmStatic external fun clone(handle: Long, firstLine: Int, deferred: Boolean): Long
    @JvmStatic external fun convert(handle: Long, lines: Array<String>): Array<String>
    @JvmStatic external fun report(handle: Long): String
    @JvmStatic external fun takeDetails(handle: Long, limit: Int): String
    @JvmStatic external fun takeBodyDetailsJsonl(handle: Long, limit: Int, maxUtf16Bytes: Long): String
    @JvmStatic external fun takeEvents(handle: Long): String
    @JvmStatic external fun outputLineCount(handle: Long): Int
    @JvmStatic external fun pendingDetailCount(handle: Long): Int
    @JvmStatic external fun setZipCoordinates(handle: Long, enabled: Boolean)
    @JvmStatic external fun close(handle: Long)
}
