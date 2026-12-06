package box.dicts.app.data

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import org.json.JSONArray

private val Context.settingsDataStore by preferencesDataStore(name = "dict_settings")

data class SavedSettings(
    val processMode: ProcessMode = ProcessMode.PINYIN_AND_AUX,
    val auxType: AuxType = AuxType.KIRAKIRA,
    val tone: ToneMode = ToneMode.TONED,
    val outputDelimiter: OutputDelimiter = OutputDelimiter.TAB,
    val inputEncoding: InputEncoding = InputEncoding.UTF8,
    val weight: Int = 120,
    val replaceAux: Boolean = true,
    val replacePinyin: Boolean = false,
    val wordColumn: Int = 1,
    val pinyinColumn: Int = 2,
    val sortMode: FileSortMode = FileSortMode.NAME,
    val sortDescending: Boolean = false,
    /** 报告页多音字卡片的排序方式，与词库页分开保存。 */
    val reportSortMode: FileSortMode = FileSortMode.NAME,
    val reportSortDescending: Boolean = false,
    val sourceDirectoryUri: String? = null,
    val sourceDirectoryName: String = "未选择",
    val exportPathMode: ExportPathMode = ExportPathMode.CUSTOM,
    val exportToSourceDirectory: Boolean = false,
    val exportDirectoryUri: String? = null,
    val exportDirectoryName: String = "Download",
    val exportConflictMode: ExportConflictMode = ExportConflictMode.RENAME,
    val multiFileExportMode: MultiFileExportMode = MultiFileExportMode.ASK,
    /** 顶栏/轨道是否走玻璃材质。默认开启，与 bdFun 的 blur 默认值一致。 */
    val blurBars: Boolean = true,
    val specialProfiles: List<SpecialDictionaryFormat> = emptyList(),
)

private fun decodeSpecialFormats(raw: String?): List<SpecialDictionaryFormat> {
    if (raw.isNullOrBlank()) return emptyList()
    val decoded = runCatching {
        val array = JSONArray(raw)
        buildList {
            for (index in 0 until array.length()) {
                array.optJSONObject(index)?.let { SpecialDictionaryFormat.fromJsonObject(it) }?.let(::add)
            }
        }
    }.getOrDefault(emptyList())
    return decoded.filter { it.isValid() }.distinctBy { it.id }.take(32)
}

data class ThemeSnapshot(
    val themeMode: ThemeMode,
    val settings: SavedSettings,
)

class ThemeStore(private val context: Context) {
    private val themeKey = stringPreferencesKey("theme_mode")
    private val processModeKey = stringPreferencesKey("process_mode")
    private val auxTypeKey = stringPreferencesKey("aux_type")
    private val toneKey = stringPreferencesKey("tone_mode")
    private val outputDelimiterKey = stringPreferencesKey("output_delimiter")
    private val inputEncodingKey = stringPreferencesKey("input_encoding")
    private val weightKey = stringPreferencesKey("default_weight")
    private val replaceAuxKey = booleanPreferencesKey("replace_aux")
    private val replacePinyinKey = booleanPreferencesKey("replace_pinyin")
    private val wordColumnKey = intPreferencesKey("word_column")
    private val pinyinColumnKey = intPreferencesKey("pinyin_column")
    private val sortModeKey = stringPreferencesKey("sort_mode")
    private val sortDescendingKey = booleanPreferencesKey("sort_descending")
    private val reportSortModeKey = stringPreferencesKey("report_sort_mode")
    private val reportSortDescendingKey = booleanPreferencesKey("report_sort_descending")
    private val sourceDirectoryUriKey = stringPreferencesKey("source_directory_uri")
    private val sourceDirectoryNameKey = stringPreferencesKey("source_directory_name")
    private val exportPathModeKey = stringPreferencesKey("export_path_mode")
    private val exportToSourceDirectoryKey = booleanPreferencesKey("export_to_source_directory")
    private val exportDirectoryUriKey = stringPreferencesKey("export_directory_uri")
    private val exportDirectoryNameKey = stringPreferencesKey("export_directory_name")
    private val exportConflictModeKey = stringPreferencesKey("export_conflict_mode")
    private val multiFileExportModeKey = stringPreferencesKey("multi_file_export_mode")
    private val blurBarsKey = booleanPreferencesKey("blur_bars")
    private val specialProfilesKey = stringPreferencesKey("special_profiles")

    val snapshot: Flow<ThemeSnapshot> = context.settingsDataStore.data.map { prefs ->
        ThemeSnapshot(
            themeMode = ThemeMode.entries.firstOrNull { it.name == prefs[themeKey] }
                ?: ThemeMode.SYSTEM,
            settings = prefs.toSavedSettings(),
        )
    }.distinctUntilChanged()

    val themeMode: Flow<ThemeMode> = snapshot.map { it.themeMode }
    val settings: Flow<SavedSettings> = snapshot.map { it.settings }

    private fun Preferences.toSavedSettings(): SavedSettings = SavedSettings(
        processMode = ProcessMode.entries.firstOrNull { it.name == this[processModeKey] }
            ?: ProcessMode.PINYIN_AND_AUX,
        auxType = AuxType.entries.firstOrNull { it.name == this[auxTypeKey] }
            ?: AuxType.KIRAKIRA,
        tone = ToneMode.entries.firstOrNull { it.name == this[toneKey] }
            ?: ToneMode.TONED,
        outputDelimiter = OutputDelimiter.entries.firstOrNull { it.name == this[outputDelimiterKey] }
            ?: OutputDelimiter.TAB,
        inputEncoding = InputEncoding.entries.firstOrNull { it.name == this[inputEncodingKey] }
            ?: InputEncoding.UTF8,
        weight = this[weightKey]?.toIntOrNull()?.takeIf { it in 1..999999 } ?: 120,
        replaceAux = this[replaceAuxKey] ?: true,
        replacePinyin = this[replacePinyinKey] ?: false,
        wordColumn = this[wordColumnKey]?.takeIf { it > 0 } ?: 1,
        pinyinColumn = this[pinyinColumnKey]?.takeIf { it > 0 } ?: 2,
        sortMode = FileSortMode.entries.firstOrNull { it.name == this[sortModeKey] }
            ?: FileSortMode.NAME,
        sortDescending = this[sortDescendingKey] ?: false,
        reportSortMode = FileSortMode.entries.firstOrNull { it.name == this[reportSortModeKey] }
            ?: FileSortMode.NAME,
        reportSortDescending = this[reportSortDescendingKey] ?: false,
        sourceDirectoryUri = this[sourceDirectoryUriKey],
        sourceDirectoryName = this[sourceDirectoryNameKey]?.takeIf { it.isNotBlank() } ?: "未选择",
        exportPathMode = ExportPathMode.entries.firstOrNull { it.name == this[exportPathModeKey] }
            ?: if (this[exportToSourceDirectoryKey] == true) ExportPathMode.SOURCE else ExportPathMode.CUSTOM,
        exportToSourceDirectory = ExportPathMode.entries.firstOrNull { it.name == this[exportPathModeKey] }
            ?.let { it == ExportPathMode.SOURCE } ?: (this[exportToSourceDirectoryKey] ?: false),
        exportDirectoryUri = this[exportDirectoryUriKey],
        exportDirectoryName = this[exportDirectoryNameKey]?.takeIf { it.isNotBlank() } ?: "Download",
        exportConflictMode = ExportConflictMode.entries.firstOrNull { it.name == this[exportConflictModeKey] }
            ?: ExportConflictMode.RENAME,
        multiFileExportMode = MultiFileExportMode.entries.firstOrNull { it.name == this[multiFileExportModeKey] }
            ?: MultiFileExportMode.ASK,
        blurBars = this[blurBarsKey] ?: true,
        specialProfiles = decodeSpecialFormats(this[specialProfilesKey]),
    )

    suspend fun setThemeMode(mode: ThemeMode) {
        context.settingsDataStore.edit { it[themeKey] = mode.name }
    }

    suspend fun setProcessMode(mode: ProcessMode) {
        context.settingsDataStore.edit { it[processModeKey] = mode.name }
    }

    suspend fun setAuxType(type: AuxType) {
        context.settingsDataStore.edit { it[auxTypeKey] = type.name }
    }

    suspend fun setTone(mode: ToneMode) {
        context.settingsDataStore.edit { it[toneKey] = mode.name }
    }

    suspend fun setOutputDelimiter(delimiter: OutputDelimiter) {
        context.settingsDataStore.edit { it[outputDelimiterKey] = delimiter.name }
    }

    suspend fun setInputEncoding(encoding: InputEncoding) {
        context.settingsDataStore.edit { it[inputEncodingKey] = encoding.name }
    }

    suspend fun setWeight(weight: Int) {
        context.settingsDataStore.edit { it[weightKey] = weight.toString() }
    }

    suspend fun setReplaceAux(value: Boolean) {
        context.settingsDataStore.edit { it[replaceAuxKey] = value }
    }

    suspend fun setReplacePinyin(value: Boolean) {
        context.settingsDataStore.edit { it[replacePinyinKey] = value }
    }

    suspend fun setColumns(word: Int, pinyin: Int) {
        context.settingsDataStore.edit {
            it[wordColumnKey] = word
            it[pinyinColumnKey] = pinyin
        }
    }

    suspend fun setSpecialProfiles(profiles: List<SpecialDictionaryFormat>) {
        val encoded = JSONArray().apply { profiles.forEach { put(it.toJsonObject()) } }.toString()
        context.settingsDataStore.edit { it[specialProfilesKey] = encoded }
    }

    suspend fun setSortMode(mode: FileSortMode) {
        context.settingsDataStore.edit { it[sortModeKey] = mode.name }
    }

    suspend fun setSortDescending(descending: Boolean) {
        context.settingsDataStore.edit { it[sortDescendingKey] = descending }
    }

    suspend fun setReportSortMode(mode: FileSortMode) {
        context.settingsDataStore.edit { it[reportSortModeKey] = mode.name }
    }

    suspend fun setReportSortDescending(descending: Boolean) {
        context.settingsDataStore.edit { it[reportSortDescendingKey] = descending }
    }

    suspend fun setSourceDirectory(uri: String, name: String) {
        context.settingsDataStore.edit {
            it[sourceDirectoryUriKey] = uri
            it[sourceDirectoryNameKey] = name
        }
    }

    suspend fun setExportPathMode(mode: ExportPathMode) {
        context.settingsDataStore.edit {
            it[exportPathModeKey] = mode.name
            it[exportToSourceDirectoryKey] = mode == ExportPathMode.SOURCE
        }
    }

    suspend fun setExportDirectory(uri: String?, name: String) {
        context.settingsDataStore.edit {
            if (uri == null) it.remove(exportDirectoryUriKey) else it[exportDirectoryUriKey] = uri
            it[exportDirectoryNameKey] = name
        }
    }

    suspend fun setExportConflictMode(mode: ExportConflictMode) {
        context.settingsDataStore.edit { it[exportConflictModeKey] = mode.name }
    }

    suspend fun setMultiFileExportMode(mode: MultiFileExportMode) {
        context.settingsDataStore.edit { it[multiFileExportModeKey] = mode.name }
    }

    suspend fun setBlurBars(value: Boolean) {
        context.settingsDataStore.edit { it[blurBarsKey] = value }
    }
}
