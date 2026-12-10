package box.dicts.app.data

import android.content.Context
import java.io.InputStream
import java.text.Normalizer
import java.util.LinkedHashMap
import java.util.Locale

/**
 * Native pinyin-pro 3.27.0 normal-mode provider. The data is extracted at BUILD
 * time by tools/pinyin-data.mjs; no JavaScript or alternate platform dictionary
 * is evaluated at runtime. The original zi weights override generated syllables
 * only for characters having two or more zi readings, as in dict_engine.js.
 *
 * Default maximum-probability tokenization and 一/不/了/々 rules are ported from
 * pinyin-pro, Copyright (c) 2022-present zh-lx, MIT License:
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */
internal class KotlinPinyin private constructor(
    private val source: Source,
    private val nativeBridge: NativePinyinBridge? = null,
) {
    private fun interface Source { fun load(checkActive: () -> Unit): Tables }

    constructor(context: Context) : this(Source { checkActive ->
        context.applicationContext.assets.open(DATA_ASSET).use { readTables(it, checkActive) }
    }, NativePinyinBridge(context.applicationContext.assets))

    /** Pure JVM seam: no Android assets or Android method calls are required. */
    internal constructor(
        readingTable: Map<String, List<String>>,
        ziWeights: Map<String, Map<String, Double>> = emptyMap(),
        phraseReadings: Map<String, List<String>> = emptyMap(),
    ) : this(Source { checkActive ->
        checkActive()
        tablesFromMaps(readingTable, ziWeights, phraseReadings).also { checkActive() }
    })

    /** Test/build-time parity seam; the caller owns where the input comes from. */
    internal constructor(openAsset: () -> InputStream) : this(Source { checkActive ->
        openAsset().use { readTables(it, checkActive) }
    })

    private constructor(sharedTables: Tables, nativeBridge: NativePinyinBridge? = null) : this(Source { sharedTables }, nativeBridge) {
        loadedTables = sharedTables
    }

    /** Shares only immutable source tables; LRU caches are new for each worker instance. */
    internal fun newWorkerCopy(): KotlinPinyin = KotlinPinyin(loadTables(), nativeBridge)

    @Volatile private var loadedTables: Tables? = null
    private val loadLock = Any()
    private val tables: Tables get() = loadTables()

    private fun loadTables(checkActive: () -> Unit = {}): Tables {
        checkActive()
        loadedTables?.let { return it }
        return synchronized(loadLock) {
            loadedTables ?: source.load(checkActive).also { checkActive(); loadedTables = it }
        }
    }
    private data class CachedWord(val syllables: List<String>?)
    private val words = object : LinkedHashMap<String, CachedWord>(128, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedWord>?): Boolean = size > WORD_CACHE_LIMIT
    }
    private val candidates = object : LinkedHashMap<String, List<String>>(128, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<String>>?): Boolean = size > READING_CACHE_LIMIT
    }

    fun prewarm(checkActive: () -> Unit = {}) { loadTables(checkActive) }

    fun generate(word: String, tone: ToneMode, checkActive: () -> Unit = {}): List<String>? {
        checkActive()
        if (word.length > 256 * 1024) throw ProcessingException("拼音输入超过 256 Ki 字符预算")
        var scan = 0
        var codePoints = 0
        while (scan < word.length) {
            if (codePoints % 128 == 0) checkActive()
            scan += Character.charCount(word.codePointAt(scan))
            if (++codePoints > MAX_PINYIN_WORD_CODE_POINTS) {
                throw ProcessingException("单词超过 16384 Unicode 码点预算，已停止处理以保护内存")
            }
        }
        val cacheable = word.length <= MAX_CACHED_WORD_CHARS
        val cached = if (cacheable) synchronized(words) { words[word] } else null
        val syllables = if (cached != null) cached.syllables else {
            val nativeResult = nativeBridge?.generateCanonical(word)
            val result = if (nativeResult != null && nativeResult.size == word.codePointCount(0, word.length) && nativeResult.all(::validSyllable)) {
                nativeResult
            } else {
                generateCanonical(word, checkActive)
            }
            if (cacheable) synchronized(words) { words[word] = CachedWord(result) }
            result
        }
        return syllables?.mapIndexed { index, reading ->
            if (index % 128 == 0) checkActive()
            format(reading, tone)
        }
    }

    /** zi canonical order first, followed by the bundle's ordered all-readings. */
    fun readings(character: String): List<String> {
        if (character.codePointCount(0, character.length) != 1) return emptyList()
        synchronized(candidates) { candidates[character]?.let { return it } }
        val cp = character.codePointAt(0)
        val result = LinkedHashSet<String>()
        tables.weights[cp]?.readings?.let(result::addAll)
        tables.characters[cp]?.let(result::addAll)
        return result.toList().also { synchronized(candidates) { candidates[character] = it } }
    }

    /** Only zi readings, in original insertion order, not sorted by weight. */
    fun weightedReadings(character: String): List<String> =
        singleCodePoint(character)?.let { tables.weights[it]?.readings }.orEmpty()

    /** Only zi's first strictly maximal weight; no pinyin dictionary fallback. */
    fun best(character: String): String? = singleCodePoint(character)?.let { tables.weights[it]?.best }

    /** Deliberately not based on pinyin-pro's broader all-readings dictionary. */
    fun isPolyphonic(character: String): Boolean =
        singleCodePoint(character)?.let { (tables.weights[it]?.originalCount ?: 0) >= 2 } ?: false

    private fun generateCanonical(word: String, checkActive: () -> Unit): List<String>? {
        val chars = word.codePoints().toArray()
        if (chars.isEmpty()) return emptyList()
        val data = loadTables(checkActive)
        val output = arrayOfNulls<String>(chars.size)
        var match = tokenize(chars, data, checkActive)
        while (match != null) {
            checkActive()
            val current = match
            current.phrase.readings.forEachIndexed { offset, reading -> output[current.start + offset] = reading }
            match = current.next
        }
        val raw = chars.indices.map { index ->
            if (index % 128 == 0) checkActive()
            output[index] ?: contextualReading(chars, index, data)
        }
        // Validate the unweighted result first, matching generateSyllables in the
        // old engine. A zi entry must not silently add coverage the bundle lacked.
        for (index in raw.indices) {
            if (index % 128 == 0) checkActive()
            if (!validSyllable(raw[index])) return null
        }
        return raw.mapIndexed { index, reading ->
            if (index % 128 == 0) checkActive()
            val weighted = data.weights[chars[index]]
            if (weighted != null && weighted.originalCount >= 2) weighted.best ?: reading else reading
        }
    }

    private fun contextualReading(chars: IntArray, index: Int, data: Tables): String {
        val cp = chars[index]
        val previous = chars.getOrNull(index - 1)
        val next = chars.getOrNull(index + 1)
        fun default(value: Int?): String? = value?.let { data.characters[it]?.firstOrNull() ?: codePointString(it) }
        val plain = default(cp)!!
        if (cp == REPEAT_MARK) return previous?.let { data.characters[it]?.firstOrNull() } ?: "tóng"
        if (cp == LE && (previous == null || !data.characters.containsKey(previous))) return "liǎo"
        if (cp != YI && cp != BU) return plain
        if (previous != null && previous == next && default(previous) != codePointString(previous)) return stripTone(plain)
        val exclusions = if (cp == YI) YI_EXCLUSIONS else BU_EXCLUSIONS
        if (next != null && next !in exclusions) {
            val nextReading = default(next)!!
            if (nextReading != codePointString(next)) {
                val nextTone = toneNumber(nextReading)
                if (cp == BU && nextTone == 4) return "bú"
                if (cp == YI && nextTone == 4) return "yí"
                if (cp == YI && nextTone in 1..3) return "yì"
            }
        }
        return plain
    }

    private class Phrase(val readings: List<String>, val probability: Double)
    private class Node {
        val children = HashMap<Int, Node>()
        var phrase: Phrase? = null
    }
    private class Match(val start: Int, val phrase: Phrase, val next: Match?)
    private class Score(val probability: Double, val decimal: Int, val matches: Match?)
    private class WeightInfo(val readings: List<String>, val best: String?, val originalCount: Int)
    private class Tables(
        val characters: Map<Int, List<String>>,
        val weights: Map<Int, WeightInfo>,
        val reversePhrases: Node,
        val maxPhraseLength: Int,
    )

    /**
     * pinyin-pro's default segmentit=2, including its scaled Double comparisons
     * and new-candidate-wins tie order. This is NOT greedy/longest matching.
     * Ending positions are scanned right-to-left and same-end phrases from
     * shortest to longest, matching the reverse order of the upstream AC hits.
     */
    private fun tokenize(chars: IntArray, data: Tables, checkActive: () -> Unit): Match? {
        val scores = arrayOfNulls<Score>(chars.size + 1)
        scores[chars.size] = Score(1.0, 0, null)
        fun offer(index: Int, probability: Double, decimal: Int, matches: Match?) {
            var scaled = probability
            var exponent = decimal
            if (scaled < 1e-300) { scaled *= 1e300; exponent++ }
            val current = scores[index]
            if (current == null || !(current.decimal < exponent ||
                    current.decimal == exponent && current.probability > scaled)) {
                scores[index] = Score(scaled, exponent, matches)
            }
        }
        for (end in chars.lastIndex downTo 0) {
            if (end % 128 == 0) checkActive()
            val suffix = checkNotNull(scores[end + 1])
            var node = data.reversePhrases
            for (start in end downTo maxOf(0, end - data.maxPhraseLength + 1)) {
                node = node.children[chars[start]] ?: break
                val phrase = node.phrase ?: continue
                offer(start, phrase.probability * suffix.probability, suffix.decimal,
                    Match(start, phrase, suffix.matches))
            }
            // The original unknown-token transition deliberately resets decimal
            // to zero. Keep that observable detail rather than replacing it with
            // a numerically different log-probability implementation.
            offer(end, UNKNOWN_PROBABILITY * suffix.probability, 0, suffix.matches)
        }
        return scores[0]?.matches
    }

    companion object {
        private const val DATA_ASSET = "kotlin_pinyin.tsv"
        private const val WORD_CACHE_LIMIT = 1024
        private const val READING_CACHE_LIMIT = 4096
        private const val MAX_CACHED_WORD_CHARS = 128
        private const val MAX_PINYIN_WORD_CODE_POINTS = 16_384
        private const val UNKNOWN_PROBABILITY = 1e-13
        private const val YI = 0x4e00
        private const val BU = 0x4e0d
        private const val LE = 0x4e86
        private const val REPEAT_MARK = 0x3005
        private val YI_EXCLUSIONS = "的而之后也还是".codePoints().toArray().toSet()
        private val BU_EXCLUSIONS = "的而之后也还地".codePoints().toArray().toSet()
        private val SYLLABLE = Regex("^[a-züvê]+[0-5]?$")
        private val VOWELS = Regex("[aeiouüvê]")
        private val SYLLABIC = setOf("m", "n", "ng", "hm", "hng")
        private val TONE_MARKS = intArrayOf(0, 0x0304, 0x0301, 0x030c, 0x0300)

        fun format(reading: String, tone: ToneMode): String {
            val value = canonical(reading)
            return if (tone == ToneMode.TONELESS) stripTone(value).replace('ü', 'v') else value
        }

        /** NFC symbols, case-insensitive ü/v/u: input, 0/5 both mean neutral. */
        fun canonical(reading: String): String {
            val value = Normalizer.normalize(
                reading.lowercase(Locale.ROOT).replace("u:", "ü").replace('v', 'ü'),
                Normalizer.Form.NFC,
            )
            val digit = value.lastOrNull()?.digitToIntOrNull()
            // pinyin-pro numToSymbol converts 0..4; tone 5 remains unchanged.
            if (digit == null || digit !in 0..4) return value
            val base = stripTone(value.dropLast(1))
            if (digit == 0) return base
            // Same precedence as pinyin-pro's convert(numToSymbol). The special
            // ui/iu rules put the accent on their second vowel.
            val at = when {
                'a' in base -> base.indexOf('a')
                'o' in base -> base.indexOf('o')
                'e' in base -> base.indexOf('e')
                'ü' in base -> base.indexOf('ü')
                "ui" in base -> base.indexOf("ui") + 1
                "iu" in base -> base.indexOf("iu") + 1
                'i' in base -> base.indexOf('i')
                'u' in base -> base.indexOf('u')
                'n' in base -> base.indexOf('n')
                'm' in base -> base.indexOf('m')
                'ê' in base -> base.indexOf('ê')
                else -> return value
            }
            return Normalizer.normalize(
                base.substring(0, at + 1) + TONE_MARKS[digit].toChar() + base.substring(at + 1),
                Normalizer.Form.NFC,
            )
        }

        private fun stripTone(reading: String): String {
            val decomposed = Normalizer.normalize(reading, Normalizer.Form.NFD)
            val unmarked = buildString(decomposed.length) {
                decomposed.forEach { if (it.code !in TONE_MARKS || it.code == 0) append(it) }
            }
            return Normalizer.normalize(unmarked, Normalizer.Form.NFC)
        }

        private fun toneNumber(reading: String): Int {
            val decomposed = Normalizer.normalize(reading, Normalizer.Form.NFD)
            for (tone in 1..4) if (TONE_MARKS[tone].toChar() in decomposed) return tone
            return 0
        }

        private fun validSyllable(reading: String): Boolean {
            val base = stripTone(reading).lowercase(Locale.ROOT)
            if (!SYLLABLE.matches(base)) return false
            val plain = if (base.lastOrNull()?.let { it in '0'..'5' } == true) base.dropLast(1) else base
            return VOWELS.containsMatchIn(plain) || plain in SYLLABIC
        }

        private fun singleCodePoint(value: String): Int? =
            if (value.codePointCount(0, value.length) == 1) value.codePointAt(0) else null

        private fun codePointString(cp: Int): String = String(Character.toChars(cp))

        private fun weightInfo(values: Map<String, Double>): WeightInfo {
            var best: String? = null
            var bestWeight = -1.0
            val readings = LinkedHashSet<String>()
            values.forEach { (reading, raw) ->
                val value = canonical(reading)
                readings += value
                val weight = if (raw.isNaN()) 0.0 else raw
                if (weight > bestWeight) { bestWeight = weight; best = value }
            }
            return WeightInfo(readings.toList(), best, values.size)
        }

        private fun addPhrase(root: Node, word: String, readings: List<String>, probability: Double): Int {
            val chars = word.codePoints().toArray()
            require(chars.isNotEmpty() && chars.size == readings.size && chars.size <= 64) { "Invalid pinyin phrase: $word" }
            require(probability.isFinite() && probability > 0.0) { "Invalid pinyin phrase probability" }
            var node = root
            for (index in chars.lastIndex downTo 0) node = node.children.getOrPut(chars[index]) { Node() }
            if (probability >= (node.phrase?.probability ?: 0.0)) node.phrase = Phrase(readings.map(::canonical), probability)
            return chars.size
        }

        private fun tablesFromMaps(
            readingTable: Map<String, List<String>>,
            ziWeights: Map<String, Map<String, Double>>,
            phraseReadings: Map<String, List<String>>,
        ): Tables {
            val characters = LinkedHashMap<Int, List<String>>()
            readingTable.forEach { (character, readings) ->
                val cp = requireNotNull(singleCodePoint(character)) { "Character key must be one code point" }
                require(readings.isNotEmpty())
                characters[cp] = readings.map(::canonical).distinct()
            }
            val weights = LinkedHashMap<Int, WeightInfo>()
            ziWeights.forEach { (character, values) ->
                val cp = requireNotNull(singleCodePoint(character)) { "Weight key must be one code point" }
                weights[cp] = weightInfo(values)
            }
            val root = Node()
            var maxLength = 0
            phraseReadings.forEach { (word, readings) -> maxLength = maxOf(maxLength, addPhrase(root, word, readings, 2e-8)) }
            return Tables(characters, weights, root, maxLength)
        }

        private fun readTables(input: InputStream, checkActive: () -> Unit): Tables {
            val characters = LinkedHashMap<Int, List<String>>()
            val weights = LinkedHashMap<Int, LinkedHashMap<String, Double>>()
            val root = Node()
            var maxLength = 0
            input.bufferedReader(Charsets.UTF_8).use { reader ->
                require(reader.readLine() == "# KotlinPinyinData\t1") { "Missing Kotlin pinyin data; run tools/pinyin-data.mjs" }
                reader.forEachLine { line ->
                    checkActive()
                    if (line.isEmpty() || line.startsWith('#')) return@forEachLine
                    val fields = line.split('\t')
                    when (fields[0]) {
                        "C" -> {
                            require(fields.size == 3)
                            val cp = requireNotNull(singleCodePoint(fields[1]))
                            require(fields[2].isNotEmpty())
                            characters[cp] = fields[2].split(' ').map(::canonical).distinct()
                        }
                        "P" -> {
                            require(fields.size == 4)
                            maxLength = maxOf(maxLength, addPhrase(root, fields[1], fields[2].split(' '), fields[3].toDouble()))
                        }
                        "Z" -> {
                            require(fields.size == 4)
                            val cp = requireNotNull(singleCodePoint(fields[1]))
                            val weight = fields[3].toDouble()
                            require(weight.isFinite())
                            // Preserve source key order and distinct original keys.
                            weights.getOrPut(cp) { LinkedHashMap() }[fields[2]] = weight
                        }
                        else -> error("Unknown Kotlin pinyin data record: ${fields[0]}")
                    }
                }
            }
            require(characters.isNotEmpty()) { "Empty Kotlin pinyin dictionary" }
            return Tables(characters, weights.mapValues { weightInfo(it.value) }, root, maxLength)
        }
    }
}
