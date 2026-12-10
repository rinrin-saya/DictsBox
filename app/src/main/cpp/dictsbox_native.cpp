#include <android/asset_manager.h>
#include <android/asset_manager_jni.h>
#include <android/log.h>
#include <jni.h>

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstdlib>
#include <memory>
#include <new>
#include <mutex>
#include <string>
#include <string_view>
#include <unordered_map>
#include <utility>
#include <vector>

namespace {
constexpr char kLogTag[] = "DictsBoxNative";
constexpr double kUnknownProbability = 1e-13;

struct U32Hash {
    std::size_t operator()(const std::u32string& value) const noexcept {
        std::size_t hash = 1469598103934665603ULL;
        for (char32_t ch : value) { hash ^= static_cast<std::size_t>(ch); hash *= 1099511628211ULL; }
        return hash;
    }
};
struct Phrase { std::vector<std::string> readings; double probability = 0.0; };
struct TrieNode { std::unordered_map<char32_t, std::unique_ptr<TrieNode>> children; std::unique_ptr<Phrase> phrase; };
struct WeightInfo { std::vector<std::string> readings; std::string best; double bestWeight = -1.0; int originalCount = 0; };
struct NativeTables {
    std::unordered_map<char32_t, std::vector<std::string>> characters;
    std::unordered_map<char32_t, WeightInfo> weights;
    TrieNode reversePhrases;
    std::size_t maxPhraseLength = 0;
};
// One DP cell stores the winning phrase decision and the next cell to visit.
// Phrase data is immutable in NativeTables, so candidates need not allocate/copy
// linked Match nodes while exploring the Viterbi paths.
struct Score {
    double probability = 0.0;
    int decimal = 0;
    bool valid = false;
    const Phrase* phrase = nullptr;
    std::size_t next = 0;
};

bool isContinuation(unsigned char value) { return (value & 0xc0U) == 0x80U; }
std::u32string decodeUtf8(std::string_view input) {
    std::u32string output;
    for (std::size_t i = 0; i < input.size();) {
        const unsigned char first = static_cast<unsigned char>(input[i]);
        char32_t cp = 0; std::size_t count = 0;
        if (first < 0x80U) { cp = first; count = 1; }
        else if ((first & 0xe0U) == 0xc0U) { cp = first & 0x1fU; count = 2; }
        else if ((first & 0xf0U) == 0xe0U) { cp = first & 0x0fU; count = 3; }
        else if ((first & 0xf8U) == 0xf0U) { cp = first & 0x07U; count = 4; }
        else return {};
        if (i + count > input.size()) return {};
        for (std::size_t j = 1; j < count; ++j) {
            const unsigned char byte = static_cast<unsigned char>(input[i + j]);
            if (!isContinuation(byte)) return {};
            cp = (cp << 6U) | (byte & 0x3fU);
        }
        if ((count == 2 && cp < 0x80U) || (count == 3 && cp < 0x800U) ||
            (count == 4 && cp < 0x10000U) || cp > 0x10ffffU || (cp >= 0xd800U && cp <= 0xdfffU)) return {};
        output.push_back(cp); i += count;
    }
    return output;
}
std::string encodeUtf8(const std::u32string& input) {
    std::string out;
    for (char32_t cp : input) {
        if (cp <= 0x7fU) out.push_back(static_cast<char>(cp));
        else if (cp <= 0x7ffU) { out.push_back(static_cast<char>(0xc0U | (cp >> 6U))); out.push_back(static_cast<char>(0x80U | (cp & 0x3fU))); }
        else if (cp <= 0xffffU) { out.push_back(static_cast<char>(0xe0U | (cp >> 12U))); out.push_back(static_cast<char>(0x80U | ((cp >> 6U) & 0x3fU))); out.push_back(static_cast<char>(0x80U | (cp & 0x3fU))); }
        else { out.push_back(static_cast<char>(0xf0U | (cp >> 18U))); out.push_back(static_cast<char>(0x80U | ((cp >> 12U) & 0x3fU))); out.push_back(static_cast<char>(0x80U | ((cp >> 6U) & 0x3fU))); out.push_back(static_cast<char>(0x80U | (cp & 0x3fU))); }
    }
    return out;
}
struct Utf16CharsCloser {
    JNIEnv* env; jstring value;
    void operator()(const jchar* chars) const { if (chars != nullptr) env->ReleaseStringChars(value, chars); }
};
std::u32string javaUtf16ToU32(JNIEnv* env, jstring value) {
    if (value == nullptr) return {};
    const jsize length = env->GetStringLength(value);
    std::unique_ptr<const jchar, Utf16CharsCloser> chars(env->GetStringChars(value, nullptr), Utf16CharsCloser{env, value});
    if (!chars) return {};
    std::u32string out; out.reserve(static_cast<std::size_t>(length));
    for (jsize i = 0; i < length; ++i) {
        const jchar first = chars.get()[i];
        if (first >= 0xd800 && first <= 0xdbff && i + 1 < length) {
            const jchar second = chars.get()[i + 1];
            if (second >= 0xdc00 && second <= 0xdfff) {
                out.push_back(0x10000U + ((static_cast<char32_t>(first) - 0xd800U) << 10U) + (static_cast<char32_t>(second) - 0xdc00U));
                ++i; continue;
            }
        }
        out.push_back(first);
    }
    return out;
}
std::vector<std::string> split(std::string_view value, char delimiter) {
    std::vector<std::string> out; std::size_t start = 0;
    while (true) { const auto end = value.find(delimiter, start); if (end == std::string_view::npos) { out.emplace_back(value.substr(start)); return out; } out.emplace_back(value.substr(start, end - start)); start = end + 1; }
}
bool parseFinite(std::string_view value, double* out) {
    const std::string copy(value); char* end = nullptr; const double parsed = std::strtod(copy.c_str(), &end);
    if (end == copy.c_str() || *end != '\0' || !std::isfinite(parsed)) return false;
    *out = parsed; return true;
}

class ThreadMonitor {
public:
    explicit ThreadMonitor(JNIEnv* env) : env_(env) {
        threadClass_ = env_->FindClass("java/lang/Thread");
        if (threadClass_ == nullptr) return;
        currentThread_ = env_->GetStaticMethodID(threadClass_, "currentThread", "()Ljava/lang/Thread;");
        isInterrupted_ = env_->GetMethodID(threadClass_, "isInterrupted", "()Z");
        if (currentThread_ != nullptr && isInterrupted_ != nullptr) thread_ = env_->CallStaticObjectMethod(threadClass_, currentThread_);
    }
    ~ThreadMonitor() { if (thread_ != nullptr) env_->DeleteLocalRef(thread_); if (threadClass_ != nullptr) env_->DeleteLocalRef(threadClass_); }
    bool interrupted() const { return thread_ != nullptr && env_->CallBooleanMethod(thread_, isInterrupted_) == JNI_TRUE; }
private:
    JNIEnv* env_; jclass threadClass_ = nullptr; jobject thread_ = nullptr;
    jmethodID currentThread_ = nullptr; jmethodID isInterrupted_ = nullptr;
};
bool throwIfInterrupted(JNIEnv* env, const ThreadMonitor& monitor) {
    // Preserve any pending JNI exception instead of calling Java over it.
    if (env->ExceptionCheck()) return true;
    const bool interrupted = monitor.interrupted();
    if (env->ExceptionCheck()) return true;
    if (!interrupted) return false;
    jclass exception = env->FindClass("java/util/concurrent/CancellationException");
    if (exception != nullptr) { env->ThrowNew(exception, "Native pinyin calculation cancelled"); env->DeleteLocalRef(exception); }
    return true;
}

void addPhrase(NativeTables* tables, std::string_view word, std::vector<std::string> readings, double probability) {
    const std::u32string chars = decodeUtf8(word);
    if (chars.empty() || chars.size() != readings.size() || chars.size() > 64 || !std::isfinite(probability) || probability <= 0.0) return;
    TrieNode* node = &tables->reversePhrases;
    for (auto it = chars.rbegin(); it != chars.rend(); ++it) {
        auto& child = node->children[*it]; if (!child) child = std::make_unique<TrieNode>(); node = child.get();
    }
    if (!node->phrase || probability >= node->phrase->probability) node->phrase = std::make_unique<Phrase>(Phrase{std::move(readings), probability});
    tables->maxPhraseLength = std::max(tables->maxPhraseLength, chars.size());
}
struct AssetCloser { void operator()(AAsset* asset) const { if (asset != nullptr) AAsset_close(asset); } };
std::unique_ptr<NativeTables> loadTables(AAssetManager* manager, JNIEnv* env, const ThreadMonitor& monitor) {
    if (manager == nullptr) return nullptr;
    std::unique_ptr<AAsset, AssetCloser> asset(AAssetManager_open(manager, "kotlin_pinyin.tsv", AASSET_MODE_STREAMING));
    if (!asset) return nullptr;
    const off_t length = AAsset_getLength(asset.get());
    if (length <= 0 || length > 16 * 1024 * 1024) return nullptr;
    std::string data(static_cast<std::size_t>(length), '\0'); std::size_t total = 0;
    while (total < data.size()) {
        const int count = AAsset_read(asset.get(), data.data() + total, data.size() - total);
        if (count <= 0) return nullptr;
        total += static_cast<std::size_t>(count);
        if ((total & 0x3ffffU) == 0 && throwIfInterrupted(env, monitor)) return nullptr;
    }
    asset.reset();
    auto tables = std::make_unique<NativeTables>();
    std::size_t start = 0; std::size_t lines = 0;
    while (start <= data.size()) {
        const std::size_t end = data.find('\n', start) == std::string::npos ? data.size() : data.find('\n', start);
        std::string_view line(data.data() + start, end - start); if (!line.empty() && line.back() == '\r') line.remove_suffix(1);
        if (!line.empty() && line.front() != '#') {
            const auto fields = split(line, '\t');
            if (fields.size() >= 3 && fields[0] == "C") {
                const auto key = decodeUtf8(fields[1]); if (key.size() == 1) tables->characters[key.front()] = split(fields[2], ' ');
            } else if (fields.size() >= 4 && fields[0] == "P") {
                double probability = 0.0; if (parseFinite(fields[3], &probability)) addPhrase(tables.get(), fields[1], split(fields[2], ' '), probability);
            } else if (fields.size() >= 4 && fields[0] == "Z") {
                const auto key = decodeUtf8(fields[1]); double weight = 0.0;
                if (key.size() == 1 && parseFinite(fields[3], &weight)) {
                    auto& info = tables->weights[key.front()]; info.readings.push_back(fields[2]);
                    if (weight > info.bestWeight) { info.bestWeight = weight; info.best = fields[2]; }
                    ++info.originalCount;
                }
            }
        }
        if ((++lines & 0x3ffU) == 0 && throwIfInterrupted(env, monitor)) return nullptr;
        if (end == data.size()) break; start = end + 1;
    }
    if (tables->characters.empty()) return nullptr;
    return tables;
}

char32_t stripToneCodePoint(char32_t cp) {
    switch (cp) {
        case 0x0101: case 0x00e1: case 0x01ce: case 0x00e0: return U'a';
        case 0x0113: case 0x00e9: case 0x011b: case 0x00e8: return U'e';
        case 0x012b: case 0x00ed: case 0x01d0: case 0x00ec: return U'i';
        case 0x014d: case 0x00f3: case 0x01d2: case 0x00f2: return U'o';
        case 0x016b: case 0x00fa: case 0x01d4: case 0x00f9: return U'u';
        case 0x01d6: case 0x01d8: case 0x01da: case 0x01dc: return 0x00fc;
        case 0x01e3f: return U'm';
        case 0x0144: case 0x0148: case 0x01f9: return U'n';
        case 0x0300: case 0x0301: case 0x0304: case 0x030c: return 0;
        default: return cp;
    }
}
std::string stripTone(std::string_view value) {
    std::u32string out; for (char32_t cp : decodeUtf8(value)) { const auto plain = stripToneCodePoint(cp); if (plain != 0) out.push_back(plain); }
    return encodeUtf8(out);
}
std::string toneLess(std::string_view value) {
    std::string out = stripTone(value); const std::string umlaut = "ü"; std::size_t at = 0;
    while ((at = out.find(umlaut, at)) != std::string::npos) { out.replace(at, umlaut.size(), "v"); ++at; }
    if (!out.empty() && out.back() >= '0' && out.back() <= '5') out.pop_back();
    return out;
}
int toneNumber(std::string_view value) {
    for (char32_t cp : decodeUtf8(value)) {
        switch (cp) {
            case 0x0101: case 0x0113: case 0x012b: case 0x014d: case 0x016b: case 0x01d6: return 1;
            case 0x00e1: case 0x00e9: case 0x00ed: case 0x00f3: case 0x00fa: case 0x01d8: return 2;
            case 0x01ce: case 0x011b: case 0x01d0: case 0x01d2: case 0x01d4: case 0x01da: return 3;
            case 0x00e0: case 0x00e8: case 0x00ec: case 0x00f2: case 0x00f9: case 0x01dc: return 4;
            case 0x0304: return 1; case 0x0301: case 0x0144: case 0x01e3f: return 2; case 0x030c: case 0x0148: return 3; case 0x0300: case 0x01f9: return 4;
            default: break;
        }
    }
    return 0;
}
bool validSyllable(std::string_view value) {
    std::string base = stripTone(value);
    if (!base.empty() && base.back() >= '0' && base.back() <= '5') base.pop_back();
    bool vowel = false;
    for (char32_t cp : decodeUtf8(base)) {
        if (!((cp >= 'a' && cp <= 'z') || cp == 0x00fc || cp == 'v' || cp == 0x00ea)) return false;
        if (cp == 'a' || cp == 'e' || cp == 'i' || cp == 'o' || cp == 'u' || cp == 0x00fc || cp == 'v' || cp == 0x00ea) vowel = true;
    }
    return vowel || base == "m" || base == "n" || base == "ng" || base == "hm" || base == "hng";
}
bool isExcluded(char32_t cp, bool useYi) {
    static const char32_t yiValues[] = {0x7684,0x800c,0x4e4b,0x540e,0x4e5f,0x8fd8,0x662f};
    static const char32_t buValues[] = {0x7684,0x800c,0x4e4b,0x540e,0x4e5f,0x8fd8,0x5730};
    const char32_t* values = useYi ? yiValues : buValues;
    return std::find(values, values + 7, cp) != values + 7;
}
std::string codePointString(char32_t cp) { return encodeUtf8(std::u32string(1, cp)); }
std::string defaultReading(const NativeTables& tables, char32_t cp) {
    const auto it = tables.characters.find(cp); return it == tables.characters.end() || it->second.empty() ? codePointString(cp) : it->second.front();
}
void offer(std::vector<Score>& scores, std::size_t index, double probability, int decimal,
           const Phrase* phrase, std::size_t next) {
    double scaled = probability; int exponent = decimal;
    if (scaled < 1e-300) { scaled *= 1e300; ++exponent; }
    auto& current = scores[index];
    // Preserve the original tie rule: an equal score replaces the previous path.
    if (current.valid && (current.decimal < exponent ||
        (current.decimal == exponent && current.probability > scaled))) return;
    current = Score{scaled, exponent, true, phrase, next};
}
std::vector<std::string> generate(const NativeTables& tables, const std::u32string& word, const ThreadMonitor& monitor, JNIEnv* env) {
    if (word.size() > 16384) return {};
    if (word.empty()) return {};
    std::vector<Score> scores(word.size() + 1);
    scores[word.size()] = Score{1.0, 0, true, nullptr, word.size()};
    for (std::size_t reverse = word.size(); reverse > 0; --reverse) {
        const std::size_t end = reverse - 1; if ((end & 0x7fU) == 0 && throwIfInterrupted(env, monitor)) return {};
        const Score& suffix = scores[end + 1]; const TrieNode* node = &tables.reversePhrases;
        std::size_t start = end;
        for (std::size_t count = 0; count < tables.maxPhraseLength && start < word.size(); ++count) {
            const auto child = node->children.find(word[start]); if (child == node->children.end()) break; node = child->second.get();
            if (node->phrase) {
                offer(scores, start, node->phrase->probability * suffix.probability,
                      suffix.decimal, node->phrase.get(), end + 1);
            }
            if (start == 0) break; --start;
        }
        // pinyin-pro's unknown transition resets the decimal exponent to zero.
        offer(scores, end, kUnknownProbability * suffix.probability, 0, nullptr, end + 1);
    }
    std::vector<std::string> raw(word.size());
    if (!scores[0].valid) return {};
    // Walk the chosen DP decisions. Unknown transitions advance one character; a
    // phrase transition jumps to the finalized suffix cell without linked nodes.
    for (std::size_t at = 0; at < word.size();) {
        if ((at & 0x7fU) == 0 && throwIfInterrupted(env, monitor)) return {};
        const Score& choice = scores[at];
        if (!choice.valid) return {};
        if (choice.phrase == nullptr) { ++at; continue; }
        const auto& readings = choice.phrase->readings;
        if (readings.empty() || at + readings.size() > raw.size() ||
            choice.next != at + readings.size()) return {};
        for (std::size_t offset = 0; offset < readings.size(); ++offset)
            raw[at + offset] = readings[offset];
        at = choice.next;
    }
    for (std::size_t index = 0; index < word.size(); ++index) {
        if ((index & 0x7fU) == 0 && throwIfInterrupted(env, monitor)) return {};
        if (!raw[index].empty()) continue;
        const char32_t cp = word[index]; std::string plain = defaultReading(tables, cp);
        if (cp == 0x3005) plain = index > 0 ? defaultReading(tables, word[index - 1]) : "tóng";
        if (cp == 0x4e86 && (index == 0 || tables.characters.find(word[index - 1]) == tables.characters.end())) plain = "liǎo";
        if (cp == 0x4e00 || cp == 0x4e0d) {
            const bool repeated = index > 0 && index + 1 < word.size() && word[index - 1] == word[index + 1] && defaultReading(tables,word[index - 1]) != codePointString(word[index - 1]);
            if (repeated) plain = stripTone(plain);
            else if (index + 1 < word.size() && !isExcluded(word[index + 1], cp == 0x4e00)) {
                const std::string next = defaultReading(tables,word[index + 1]);
                if (next != codePointString(word[index + 1])) {
                    const int tone = toneNumber(next);
                    if (cp == 0x4e0d && tone == 4) plain = "bú";
                    if (cp == 0x4e00 && tone == 4) plain = "yí";
                    if (cp == 0x4e00 && tone >= 1 && tone <= 3) plain = "yì";
                }
            }
        }
        raw[index] = std::move(plain);
    }
    for (std::size_t index = 0; index < word.size(); ++index) {
        if ((index & 0x7fU) == 0 && throwIfInterrupted(env, monitor)) return {};
        if (!validSyllable(raw[index])) return {};
    }
    for (std::size_t index = 0; index < word.size(); ++index) {
        if ((index & 0x7fU) == 0 && throwIfInterrupted(env, monitor)) return {};
        const auto weight = tables.weights.find(word[index]);
        if (weight != tables.weights.end() && weight->second.originalCount >= 2 && !weight->second.best.empty()) raw[index] = weight->second.best;
    }
    if (throwIfInterrupted(env, monitor)) return {};
    return raw;
}
jobjectArray toJavaStrings(JNIEnv* env, const std::vector<std::string>& values, const ThreadMonitor& monitor) {
    if (throwIfInterrupted(env, monitor)) return nullptr;
    jclass stringClass = env->FindClass("java/lang/String"); if (stringClass == nullptr) return nullptr;
    jobjectArray result = env->NewObjectArray(static_cast<jsize>(values.size()),stringClass,nullptr); env->DeleteLocalRef(stringClass);
    if (result == nullptr) return nullptr;
    for (jsize index=0; index<static_cast<jsize>(values.size()); ++index) {
        if ((index & 0x7f) == 0 && throwIfInterrupted(env, monitor)) { env->DeleteLocalRef(result); return nullptr; }
        jstring value=env->NewStringUTF(values[static_cast<std::size_t>(index)].c_str()); if (value==nullptr) return nullptr;
        env->SetObjectArrayElement(result,index,value); env->DeleteLocalRef(value); if (env->ExceptionCheck()) return nullptr;
    }
    if (throwIfInterrupted(env, monitor)) { env->DeleteLocalRef(result); return nullptr; }
    return result;
}
NativeTables* sharedTables(AAssetManager* manager, JNIEnv* env, const ThreadMonitor& monitor) {
    static std::mutex mutex; static std::unique_ptr<NativeTables> tables;
    std::lock_guard<std::mutex> lock(mutex); if (!tables) tables=loadTables(manager,env,monitor); return tables.get();
}
} // namespace

void throwJavaException(JNIEnv* env, const char* className, const char* message) {
    if (env->ExceptionCheck()) return;
    jclass exception = env->FindClass(className);
    if (exception != nullptr) { env->ThrowNew(exception, message); env->DeleteLocalRef(exception); }
}
extern "C" JNIEXPORT jlong JNICALL
Java_box_dicts_app_data_NativePinyinNative_create(JNIEnv* env,jclass,jobject assetManager) {
    try {
        ThreadMonitor monitor(env); if (throwIfInterrupted(env,monitor)) return 0;
        AAssetManager* manager=AAssetManager_fromJava(env,assetManager); NativeTables* tables=sharedTables(manager,env,monitor);
        if (tables==nullptr || env->ExceptionCheck()) { if (!env->ExceptionCheck()) __android_log_print(ANDROID_LOG_ERROR,kLogTag,"Unable to load generated pinyin table"); return 0; }
        return reinterpret_cast<jlong>(tables);
    } catch (const std::bad_alloc&) {
        throwJavaException(env,"java/lang/OutOfMemoryError","Native pinyin table allocation failed"); return 0;
    } catch (...) {
        throwJavaException(env,"java/lang/IllegalStateException","Native pinyin table loading failed"); return 0;
    }
}
extern "C" JNIEXPORT jobjectArray JNICALL
Java_box_dicts_app_data_NativePinyinNative_generate(JNIEnv* env,jclass,jlong handle,jstring word) {
    try {
        auto* tables=reinterpret_cast<NativeTables*>(handle); if (tables==nullptr || word==nullptr) return nullptr;
        ThreadMonitor monitor(env); if (throwIfInterrupted(env,monitor)) return nullptr;
        const auto decoded=javaUtf16ToU32(env,word);
        if (throwIfInterrupted(env,monitor)) return nullptr;
        if (decoded.empty()) return toJavaStrings(env, std::vector<std::string>{}, monitor);
        const auto generated=generate(*tables,decoded,monitor,env);
        if (throwIfInterrupted(env,monitor) || generated.empty()) return nullptr;
        jobjectArray result=toJavaStrings(env,generated,monitor);
        if (throwIfInterrupted(env,monitor)) { if (result != nullptr) env->DeleteLocalRef(result); return nullptr; }
        return result;
    } catch (const std::bad_alloc&) {
        throwJavaException(env,"java/lang/OutOfMemoryError","Native pinyin generation ran out of memory"); return nullptr;
    } catch (...) {
        throwJavaException(env,"java/lang/IllegalStateException","Native pinyin generation failed"); return nullptr;
    }
}

// Included in this translation unit to share immutable NativeTables.
#include "dictsbox_dictionary_jni.h"
