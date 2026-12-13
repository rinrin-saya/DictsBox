#pragma once
#include "dictsbox_body_special.h"
namespace dictsbox_body {
template <class T> struct LocalRef {
    JNIEnv* env; T value;
    LocalRef(JNIEnv* e, T v) : env(e), value(v) {}
    ~LocalRef() { if (value != nullptr) env->DeleteLocalRef(value); }
    LocalRef(const LocalRef&) = delete;
};
inline void javaPending(JNIEnv* env) { if (env->ExceptionCheck()) throw PendingJava{}; }
// Frozen Nd candidates were enumerated with ECMAScript \p{Decimal_Number}
// in the GitHub MCP JavaScript runtime (2026-12-10; Unicode version unknown).
// These 770 candidates cover the Android versions exercised by the migration.
// Filter once against the actual device's Character database: do not assume a
// newer build-time Unicode version is already supported by older Android.
// A future Android version adding Nd outside this set needs a candidate update.
inline void initializePlatformMetadata(Context& context) {
    context.check();
    if (platformDecimalDigits.load(std::memory_order_acquire) != nullptr) return;
    static std::mutex initializationMutex;
    static std::unique_ptr<const std::vector<char32_t>> owner;
    std::lock_guard<std::mutex> lock(initializationMutex);
    context.check();
    if (platformDecimalDigits.load(std::memory_order_acquire) != nullptr) return;
    JNIEnv* env = context.env;
    LocalRef<jclass> character(env, env->FindClass("java/lang/Character")); javaPending(env);
    const jmethodID getType = env->GetStaticMethodID(character.value, "getType", "(I)I"); javaPending(env);
    if (!getType) throw Failure("Android Character metadata method is unavailable");
    // java.lang.Character.DECIMAL_DIGIT_NUMBER is the public constant 9.
    constexpr jint decimalType = 9;
    struct Range { char32_t first, last; };
    static constexpr Range candidates[] = {{0x30,0x39},{0x660,0x669},{0x6f0,0x6f9},{0x7c0,0x7c9},{0x966,0x96f},{0x9e6,0x9ef},{0xa66,0xa6f},{0xae6,0xaef},{0xb66,0xb6f},{0xbe6,0xbef},{0xc66,0xc6f},{0xce6,0xcef},{0xd66,0xd6f},{0xde6,0xdef},{0xe50,0xe59},{0xed0,0xed9},{0xf20,0xf29},{0x1040,0x1049},{0x1090,0x1099},{0x17e0,0x17e9},{0x1810,0x1819},{0x1946,0x194f},{0x19d0,0x19d9},{0x1a80,0x1a89},{0x1a90,0x1a99},{0x1b50,0x1b59},{0x1bb0,0x1bb9},{0x1c40,0x1c49},{0x1c50,0x1c59},{0xa620,0xa629},{0xa8d0,0xa8d9},{0xa900,0xa909},{0xa9d0,0xa9d9},{0xa9f0,0xa9f9},{0xaa50,0xaa59},{0xabf0,0xabf9},{0xff10,0xff19},{0x104a0,0x104a9},{0x10d30,0x10d39},{0x10d40,0x10d49},{0x11066,0x1106f},{0x110f0,0x110f9},{0x11136,0x1113f},{0x111d0,0x111d9},{0x112f0,0x112f9},{0x11450,0x11459},{0x114d0,0x114d9},{0x11650,0x11659},{0x116c0,0x116c9},{0x116d0,0x116e3},{0x11730,0x11739},{0x118e0,0x118e9},{0x11950,0x11959},{0x11bf0,0x11bf9},{0x11c50,0x11c59},{0x11d50,0x11d59},{0x11da0,0x11da9},{0x11de0,0x11de9},{0x11f50,0x11f59},{0x16130,0x16139},{0x16a60,0x16a69},{0x16ac0,0x16ac9},{0x16b50,0x16b59},{0x16d70,0x16d79},{0x1ccf0,0x1ccf9},{0x1d7ce,0x1d7ff},{0x1e140,0x1e149},{0x1e2f0,0x1e2f9},{0x1e4f0,0x1e4f9},{0x1e5f1,0x1e5fa},{0x1e950,0x1e959},{0x1fbf0,0x1fbf9}};
    auto calibrated = std::make_unique<std::vector<char32_t>>(); calibrated->reserve(770);
    std::size_t work = 0;
    for (const auto range : candidates) for (char32_t cp = range.first; cp <= range.last; ++cp) {
        if ((work++ & 127U) == 0) context.check();
        const jint type = env->CallStaticIntMethod(character.value, getType, static_cast<jint>(cp)); javaPending(env);
        if (type == decimalType) calibrated->push_back(cp);
    }
    context.check();
    // No partially initialized table becomes visible; cancellation/exceptions
    // destroy only the temporary vector and a later create can retry.
    owner = std::move(calibrated);
    platformDecimalDigits.store(owner.get(), std::memory_order_release);
}
inline S fromJava(JNIEnv* env, jstring value, std::size_t limit = kInputLimit) {
    if (value == nullptr) throw std::invalid_argument("Null string in native dictionary protocol");
    const auto size = env->GetStringLength(value); javaPending(env);
    if (static_cast<std::size_t>(size) > limit) throw Failure("Native string exceeds UTF-16 budget");
    std::unique_ptr<const jchar, Utf16CharsCloser> chars(env->GetStringChars(value, nullptr), Utf16CharsCloser{env, value});
    javaPending(env); if (!chars) throw std::bad_alloc();
    S out(static_cast<std::size_t>(size), 0);
    for (jsize i = 0; i < size; ++i) { if ((i & 4095) == 0) unicodeCheckpoint(); out[i] = static_cast<char16_t>(chars.get()[i]); }
    return out;
}
inline jstring toJava(JNIEnv* env, const S& value) {
    if (value.size() > static_cast<std::size_t>(std::numeric_limits<jsize>::max())) throw Failure("Native string exceeds JNI length limit");
    std::vector<jchar> units; units.reserve(value.size());
    for (std::size_t i = 0; i < value.size(); ++i) { if ((i & 4095U) == 0) unicodeCheckpoint(); units.push_back(static_cast<jchar>(value[i])); }
    const jchar empty = 0;
    jstring out = env->NewString(units.empty() ? &empty : units.data(), static_cast<jsize>(units.size())); javaPending(env);
    if (out == nullptr) throw std::bad_alloc(); return out;
}
inline Strings fromArray(JNIEnv* env, jobjectArray array, std::size_t limit) {
    if (array == nullptr) throw std::invalid_argument("Null array in native dictionary protocol");
    const auto size = env->GetArrayLength(array); javaPending(env);
    if (static_cast<std::size_t>(size) > limit) throw std::invalid_argument("Native dictionary array exceeds budget");
    Strings out; out.reserve(static_cast<std::size_t>(size));
    for (jsize i = 0; i < size; ++i) {
        unicodeCheckpoint(); LocalRef<jstring> value(env, static_cast<jstring>(env->GetObjectArrayElement(array, i))); javaPending(env); out.push_back(fromJava(env, value.value));
    }
    return out;
}
inline bool configBool(const S& s) {
    if (s == u"true") return true; if (s == u"false") return false;
    throw std::invalid_argument("Invalid native boolean configuration");
}
inline int configInt(const S& s) {
    if (s.empty()) throw std::invalid_argument("Missing native integer configuration");
    std::size_t i = s.front() == u'-' ? 1 : 0; const bool negative = i != 0; int64_t n = 0;
    if (i == s.size()) throw std::invalid_argument("Invalid native integer configuration");
    for (; i < s.size(); ++i) { if (s[i] < u'0' || s[i] > u'9') throw std::invalid_argument("Invalid native integer configuration"); n = n * 10 + s[i] - u'0'; if (n > (negative ? 2147483648LL : 2147483647LL)) throw std::invalid_argument("Native integer configuration overflow"); }
    return static_cast<int>(negative ? -n : n);
}
inline void validColumns(int w, int p) { if (w < 0 || w > 127 || p < 0 || p > 127 || w == p) throw std::invalid_argument("Columns must be distinct values in 1..128"); }
inline std::shared_ptr<Plan> makePlan(const Strings& c, Strings input, Strings output, bool hasOutput) {
    if (c.size() != 30) throw std::invalid_argument("Native BODY protocol requires exactly 30 configuration fields");
    auto plan = std::make_shared<Plan>();
    plan->mode = c[0]; plan->aux = c[1]; plan->replaceAux = configBool(c[2]); plan->replacePinyin = configBool(c[3]);
    if (plan->mode != u"autoAux" && plan->mode != u"autoOnly" && plan->mode != u"existing" && plan->mode != u"strip") throw std::invalid_argument("Unknown native processing mode");
    if (c[4] != u"none" && c[4] != u"symbol") throw std::invalid_argument("Unknown native tone mode");
    if (c[5] != u"space" && c[5] != u"tab") throw std::invalid_argument("Unknown native output delimiter");
    plan->toneless = c[4] == u"none"; plan->space = c[5] == u"space"; plan->w = configInt(c[6]); plan->p = configInt(c[7]); validColumns(plan->w, plan->p);
    plan->weight = c[8]; plan->special = configBool(c[9]); plan->separator = c[10]; plan->specialAux = c[11]; plan->specialWeight = c[12];
    plan->flypy = configBool(c[13]); plan->specialW = configInt(c[14]); plan->specialP = configInt(c[15]); validColumns(plan->specialW, plan->specialP);
    if (configBool(c[16])) {
        Layout layout; layout.input = std::move(input); layout.output = std::move(output); layout.hasOutput = hasOutput;
        layout.standard = configBool(c[17]); layout.w = configInt(c[18]); layout.p = configInt(c[19]);
        layout.has = configBool(c[20]); layout.insertAt = configBool(c[21]); layout.rimeDefault = configBool(c[22]);
        // Header-derived columns are not user option indices: the oracle permits
        // more than 128 declared names. Preserve them under the prelude budget.
        if (layout.w < 0 || layout.p < -1 || (layout.has && layout.p < 0) ||
            (!layout.standard && (static_cast<std::size_t>(layout.w) >= layout.input.size() ||
             (layout.p >= 0 && static_cast<std::size_t>(layout.p) > layout.input.size()) ||
             (layout.has && static_cast<std::size_t>(layout.p) >= layout.input.size()))))
            throw std::invalid_argument("Invalid native Rime column plan");
        plan->layout = std::move(layout);
    }
    plan->sortOriginal = configBool(c[23]); plan->phase = c[24]; plan->autoPhase = c[25]; plan->specialPhase = c[26];
    if (plan->special ? plan->specialPhase != u"body" : plan->autoPhase != u"body") throw std::invalid_argument("Native session accepts only a frozen BODY plan");
    return plan;
}
inline std::mutex registryMutex;
inline std::unordered_map<jlong, std::shared_ptr<Session>> registry;
inline jlong nextHandle = 1;
inline jlong registerSession(std::shared_ptr<Session> session) {
    std::lock_guard<std::mutex> lock(registryMutex);
    if (nextHandle == std::numeric_limits<jlong>::max()) throw Failure("Native session handle space exhausted");
    const auto handle = nextHandle++; registry.emplace(handle, std::move(session)); return handle;
}
inline std::shared_ptr<Session> lookup(jlong handle) {
    std::lock_guard<std::mutex> lock(registryMutex); const auto it = registry.find(handle);
    if (it == registry.end()) throw std::invalid_argument("Native dictionary session is closed or invalid");
    return it->second; // In-flight calls keep ownership if close erases the handle.
}
template <class R, class F> R guarded(JNIEnv* env, F&& f) noexcept {
    try { return f(); }
    catch (const PendingJava&) { if (!env->ExceptionCheck()) throwJavaException(env, "java/lang/IllegalStateException", "Native JNI operation failed"); }
    catch (const std::bad_alloc&) { throwJavaException(env, "java/lang/OutOfMemoryError", "Native dictionary allocation failed"); }
    catch (const std::invalid_argument& e) { throwJavaException(env, "java/lang/IllegalArgumentException", e.what()); }
    catch (const std::exception& e) { throwJavaException(env, "java/lang/IllegalStateException", e.what()); }
    catch (...) { throwJavaException(env, "java/lang/IllegalStateException", "Native dictionary processing failed"); }
    return R{};
}
inline jint checkedInt(int64_t value) { if (value < 0 || value > std::numeric_limits<jint>::max()) throw Failure("Native report counter overflow"); return static_cast<jint>(value); }
} // namespace dictsbox_body

extern "C" JNIEXPORT jlong JNICALL
Java_box_dicts_app_data_NativeDictionaryNative_create(JNIEnv* env, jclass, jobject assets, jobjectArray config, jobjectArray input, jobjectArray output, jobjectArray auxKeys, jobjectArray auxValues) {
    using namespace dictsbox_body;
    return guarded<jlong>(env, [&] {
        Context context(env); UnicodeScope unicode(context);
        const auto c = fromArray(env, config, 30); auto in = fromArray(env, input, 1024 * 1024); const bool hasOutput = output != nullptr;
        auto out = hasOutput ? fromArray(env, output, 1024 * 1024 + 2) : Strings(); auto plan = makePlan(c, std::move(in), std::move(out), hasOutput);
        const int first = configInt(c[27]); if (first < 1) throw std::invalid_argument("Line numbers start at one");
        const bool deferred = configBool(c[28]), zip = configBool(c[29]);
        if (!assets) throw std::invalid_argument("Missing Android asset manager");
        initializePlatformMetadata(context);
        auto* manager = AAssetManager_fromJava(env, assets); javaPending(env);
        plan->tables = sharedTables(manager, env, context.monitor); context.check();
        if (!plan->tables) throw Failure("Unable to load native pinyin table; Kotlin BODY fallback is disabled");
        if (auxKeys == nullptr || auxValues == nullptr) throw std::invalid_argument("Missing native auxiliary arrays");
        const jsize keyCount = env->GetArrayLength(auxKeys), valueCount = env->GetArrayLength(auxValues); javaPending(env);
        if (keyCount != valueCount || keyCount > 1024 * 1024) throw std::invalid_argument("Invalid native auxiliary array sizes");
        plan->auxiliary.reserve(static_cast<std::size_t>(keyCount));
        for (jsize i = 0; i < keyCount; ++i) {
            if ((i & 127) == 0) context.check();
            LocalRef<jstring> key(env, static_cast<jstring>(env->GetObjectArrayElement(auxKeys, i))); javaPending(env);
            LocalRef<jstring> value(env, static_cast<jstring>(env->GetObjectArrayElement(auxValues, i))); javaPending(env);
            plan->auxiliary[fromJava(env, key.value)] = fromJava(env, value.value);
        }
        context.check(); return registerSession(std::make_shared<Session>(std::move(plan), first, deferred, zip));
    });
}
extern "C" JNIEXPORT jlong JNICALL
Java_box_dicts_app_data_NativeDictionaryNative_clone(JNIEnv* env, jclass, jlong handle, jint firstLine, jboolean deferred) {
    using namespace dictsbox_body;
    return guarded<jlong>(env, [&] { const auto source = lookup(handle); Session::Call call(*source, env);
        return registerSession(std::make_shared<Session>(source->plan, firstLine, deferred == JNI_TRUE, source->zip)); });
}
extern "C" JNIEXPORT jobjectArray JNICALL
Java_box_dicts_app_data_NativeDictionaryNative_convert(JNIEnv* env, jclass, jlong handle, jobjectArray lines) {
    using namespace dictsbox_body;
    return guarded<jobjectArray>(env, [&] {
        const auto session = lookup(handle); Session::Call call(*session, env);
        if (!lines) throw std::invalid_argument("Null native line batch");
        const jsize count = env->GetArrayLength(lines); javaPending(env);
        if (count > 1024) throw std::invalid_argument("Native line batch exceeds 1024 lines");
        LocalRef<jclass> stringClass(env, env->FindClass("java/lang/String")); javaPending(env);
        jobjectArray result = env->NewObjectArray(count, stringClass.value, nullptr); javaPending(env); if (!result) throw std::bad_alloc();
        for (jsize i = 0; i < count; ++i) {
            session->check(); LocalRef<jstring> input(env, static_cast<jstring>(env->GetObjectArrayElement(lines, i))); javaPending(env);
            const S text = session->convert(fromJava(env, input.value));
            LocalRef<jstring> value(env, toJava(env, text)); env->SetObjectArrayElement(result, i, value.value); javaPending(env);
        }
        return result;
    });
}
extern "C" JNIEXPORT jstring JNICALL
Java_box_dicts_app_data_NativeDictionaryNative_report(JNIEnv* env, jclass, jlong handle) {
    using namespace dictsbox_body;
    return guarded<jstring>(env, [&] { const auto session = lookup(handle); Session::Call call(*session, env); return toJava(env, session->report()); });
}
extern "C" JNIEXPORT jstring JNICALL
Java_box_dicts_app_data_NativeDictionaryNative_takeDetails(JNIEnv* env, jclass, jlong handle, jint limit) {
    using namespace dictsbox_body;
    return guarded<jstring>(env, [&] { const auto session = lookup(handle); Session::Call call(*session, env); return toJava(env, session->takeDetails(limit)); });
}
extern "C" JNIEXPORT jstring JNICALL
Java_box_dicts_app_data_NativeDictionaryNative_takeBodyDetailsJsonl(JNIEnv* env, jclass, jlong handle, jint limit, jlong maxUtf16Bytes) {
    using namespace dictsbox_body;
    return guarded<jstring>(env, [&] {
        const auto session = lookup(handle); Session::Call call(*session, env);
        if (session->zip) throw std::invalid_argument("ZIP details require coordinate adjustment");
        if (limit <= 0 || maxUtf16Bytes <= 0) return toJava(env, S());
        if (limit > 1024) throw std::invalid_argument("Native JSONL detail batch exceeds 1024 records");
        if (static_cast<unsigned long long>(maxUtf16Bytes) > kMaxDetailBatchBytes)
            throw std::invalid_argument("Native JSONL detail batch exceeds its byte budget");
        if (static_cast<unsigned long long>(maxUtf16Bytes) > std::numeric_limits<std::size_t>::max())
            throw std::invalid_argument("Native JSONL detail budget is too large");
        int count = 0;
        const S encoded = session->peekDetailsJsonl(limit, static_cast<std::size_t>(maxUtf16Bytes), count);
        // Allocation, conversion and cancellation checks must complete before
        // consuming the queues. Callers must never replay a consumed batch.
        LocalRef<jstring> result(env, toJava(env, encoded));
        session->consumeDetails(count);
        jstring value = result.value;
        result.value = nullptr;
        return value;
    });
}
extern "C" JNIEXPORT jstring JNICALL
Java_box_dicts_app_data_NativeDictionaryNative_takeEvents(JNIEnv* env, jclass, jlong handle) {
    using namespace dictsbox_body;
    return guarded<jstring>(env, [&] { const auto session = lookup(handle); Session::Call call(*session, env); return toJava(env, session->takeEvents()); });
}
extern "C" JNIEXPORT jint JNICALL
Java_box_dicts_app_data_NativeDictionaryNative_outputLineCount(JNIEnv* env, jclass, jlong handle) {
    using namespace dictsbox_body;
    return guarded<jint>(env, [&] { const auto session = lookup(handle); Session::Call call(*session, env); return checkedInt(session->outputLines); });
}
extern "C" JNIEXPORT jint JNICALL
Java_box_dicts_app_data_NativeDictionaryNative_pendingDetailCount(JNIEnv* env, jclass, jlong handle) {
    using namespace dictsbox_body;
    return guarded<jint>(env, [&] { const auto session = lookup(handle); Session::Call call(*session, env); return checkedInt(static_cast<int64_t>(session->pending())); });
}
extern "C" JNIEXPORT void JNICALL
Java_box_dicts_app_data_NativeDictionaryNative_setZipCoordinates(JNIEnv* env, jclass, jlong handle, jboolean enabled) {
    using namespace dictsbox_body;
    guarded<int>(env, [&] { const auto session = lookup(handle); Session::Call call(*session, env); session->zip = enabled == JNI_TRUE; return 0; });
}
extern "C" JNIEXPORT void JNICALL
Java_box_dicts_app_data_NativeDictionaryNative_close(JNIEnv* env, jclass, jlong handle) {
    using namespace dictsbox_body;
    // No interruption check: cancellation must always be able to release ownership.
    guarded<int>(env, [&] { std::shared_ptr<Session> retired; {
        std::lock_guard<std::mutex> lock(registryMutex); const auto it = registry.find(handle);
        if (it != registry.end()) { retired = std::move(it->second); registry.erase(it); }
    } return 0; });
}
