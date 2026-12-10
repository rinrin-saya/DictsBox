package box.dicts.app.data

import android.content.res.AssetManager
import java.util.concurrent.CancellationException

/** Android seam for the C++ pinyin tokenizer. */
internal class NativePinyinBridge(private val assets: AssetManager) {
    private val handle: Long by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        try { NativePinyinNative.create(assets) } catch (_: LinkageError) { 0L }
    }

    /** Warm the process-wide native tables without loading the Kotlin oracle. */
    fun prewarm() {
        if (handle == 0L) throw ProcessingException("C++ 拼音引擎未能初始化")
    }

    fun generateCanonical(word: String): List<String>? = try {
        val nativeHandle = handle
        if (nativeHandle == 0L) null else NativePinyinNative.generate(nativeHandle, word)?.toList()
    } catch (error: Throwable) {
        if (error is CancellationException) throw error
        if (error is LinkageError) null else throw error
    }
}

@Suppress("KotlinJniMissingFunction")
private object NativePinyinNative {
    init { System.loadLibrary("dictsbox_native") }
    @JvmStatic external fun create(assets: AssetManager): Long
    @JvmStatic external fun generate(handle: Long, word: String): Array<String>?
}
