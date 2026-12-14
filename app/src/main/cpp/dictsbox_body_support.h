#pragma once
// BODY-only port of KotlinDictionarySession at 87ffb588. The Kotlin facade
// owns header parsing and Android I/O; no row algorithm calls back into Java.
#include "dictsbox_unicode.h"
#include <atomic>
#include <deque>
#include <functional>
#include <limits>
#include <list>
#include <optional>
#include <stdexcept>
#include <unordered_set>

namespace dictsbox_body {
using S = std::u16string;
using Strings = std::vector<S>;
using JsonFields = std::vector<std::pair<S, S>>;
constexpr std::size_t kInputLimit = 256 * 1024;
constexpr std::size_t kOutputLimit = 2 * 1024 * 1024;
constexpr std::size_t kMaxDetailBatchBytes = 512 * 1024;
struct PendingJava {};
struct Failure : std::runtime_error { using std::runtime_error::runtime_error; };
struct Context {
    JNIEnv* env;
    ThreadMonitor monitor;
    explicit Context(JNIEnv* e) : env(e), monitor(e) { check(); }
    void check() const {
        if (env->ExceptionCheck() || throwIfInterrupted(env, monitor)) throw PendingJava{};
    }
};
inline thread_local Context* unicodeContext = nullptr;
inline void unicodeCheckpoint() { if (unicodeContext) unicodeContext->check(); }
struct UnicodeScope {
    Context* previous;
    void (*previousHook)();
    explicit UnicodeScope(Context& context) : previous(unicodeContext), previousHook(dictsbox_unicode::checkpoint) {
        unicodeContext = &context; dictsbox_unicode::checkpoint = unicodeCheckpoint;
    }
    ~UnicodeScope() { unicodeContext = previous; dictsbox_unicode::checkpoint = previousHook; }
};
inline std::u32string points(const S& value) {
    std::u32string out; out.reserve(value.size());
    for (std::size_t i = 0; i < value.size(); ++i) {
        char32_t cp = value[i];
        if (cp >= 0xd800 && cp <= 0xdbff && i + 1 < value.size() && value[i + 1] >= 0xdc00 && value[i + 1] <= 0xdfff)
            cp = 0x10000 + ((cp - 0xd800) << 10) + (value[++i] - 0xdc00);
        out.push_back(cp);
    }
    return out;
}
inline S utf16(const std::u32string& value) {
    S out;
    for (char32_t cp : value) {
        if (cp <= 0xffff) out.push_back(static_cast<char16_t>(cp));
        else { cp -= 0x10000; out.push_back(static_cast<char16_t>(0xd800 + (cp >> 10))); out.push_back(static_cast<char16_t>(0xdc00 + (cp & 1023))); }
    }
    return out;
}
inline S utf16(std::string_view value) { return utf16(decodeUtf8(value)); }
inline S number(int64_t n) { return utf16(std::to_string(n)); }
inline S lower(const S& s) { return utf16(dictsbox_unicode::lower(points(s))); }
inline S nfc(const S& s) { return utf16(dictsbox_unicode::nfc(points(s))); }
inline bool ws(char16_t c) {
    return c == 9 || c == 10 || c == 11 || c == 12 || c == 13 || c == 32 || c == 0xa0 || c == 0x1680 ||
        (c >= 0x2000 && c <= 0x200a) || c == 0x2028 || c == 0x2029 || c == 0x202f || c == 0x205f || c == 0x3000 || c == 0xfeff;
}
// Kotlin jsTrim uses the explicit list above. Android regex \s additionally
// includes NEL, so JS_WS-based regexes must not reuse the trim predicate.
inline bool regexWs(char16_t c) { return ws(c) || c == 0x85; }
inline S trim(const S& s) {
    std::size_t a = 0, b = s.size(); while (a < b && ws(s[a])) ++a; while (b > a && ws(s[b - 1])) --b; return s.substr(a, b - a);
}
inline bool whitespace(const S& s) { return !s.empty() && std::all_of(s.begin(), s.end(), regexWs); }
inline S withoutBom(const S& s) { return !s.empty() && s.front() == 0xfeff ? s.substr(1) : s; }
inline S bom(const S& s) { return !s.empty() && s.front() == 0xfeff ? S(1, 0xfeff) : S(); }
inline bool han(char32_t cp) {
    return cp == 0x3007 || (cp >= 0x3400 && cp <= 0x4dbf) || (cp >= 0x4e00 && cp <= 0x9fff) ||
        (cp >= 0x20000 && cp <= 0x2ebef) || (cp >= 0x30000 && cp <= 0x3134f);
}
inline bool allHan(const S& s) { const auto cp = points(s); return std::all_of(cp.begin(), cp.end(), han); }
inline bool validWord(const S& s) { const auto cp = points(s); return std::any_of(cp.begin(), cp.end(), han); }
inline bool digit(char32_t cp) { return (cp >= '0' && cp <= '9') || (cp >= 0xff10 && cp <= 0xff19); }
inline bool asciiLetter(char32_t cp) { return (cp >= 'a' && cp <= 'z') || (cp >= 'A' && cp <= 'Z'); }
inline Strings characters(const S& s) { Strings out; for (char32_t cp : points(s)) out.push_back(utf16(std::u32string(1, cp))); return out; }
inline Strings splitLiteral(const S& s, const S& delimiter) {
    Strings out;
    if (delimiter.empty()) { for (char16_t c : s) out.emplace_back(1, c); return out; }
    std::size_t start = 0;
    while (true) { const auto end = s.find(delimiter, start); if (end == S::npos) { out.push_back(s.substr(start)); return out; } out.push_back(s.substr(start, end - start)); start = end + delimiter.size(); }
}
inline void appendBounded(S& out, const S& value) {
    if (value.size() > kOutputLimit || out.size() > kOutputLimit - value.size())
        throw Failure("Native line exceeds 2 Mi UTF-16 output budget");
    out += value;
}
inline void accountPart(std::size_t& size, const S& value, std::size_t separator = 0) {
    if (value.size() > kOutputLimit || size > kOutputLimit - value.size() || separator > kOutputLimit - size - value.size())
        throw Failure("Native line exceeds 2 Mi UTF-16 output budget");
    size += value.size() + separator;
}
inline S join(const Strings& items, const S& separator) {
    S out; bool first = true;
    for (const auto& item : items) {
        if (item.size() > kOutputLimit || out.size() > kOutputLimit - item.size() || (!first && separator.size() > kOutputLimit - out.size() - item.size()))
            throw Failure("Native line exceeds 2 Mi UTF-16 output budget");
        if (!first) out += separator; first = false; out += item;
    }
    return out;
}
inline S get(const Strings& values, int at) { return at >= 0 && static_cast<std::size_t>(at) < values.size() ? values[at] : S(); }
// Published once by create after the complete Android Character metadata
// calibration. Row conversion only reads this immutable native table.
inline std::atomic<const std::vector<char32_t>*> platformDecimalDigits{nullptr};
inline bool decimalDigit(char32_t cp) {
    if (cp >= U'0' && cp <= U'9') return true;
    const auto* table = platformDecimalDigits.load(std::memory_order_acquire);
    if (table == nullptr) throw Failure("Native platform digit metadata is not initialized");
    return std::binary_search(table->begin(), table->end(), cp);
}
inline char32_t nextPoint(const S& s, std::size_t& at) {
    char32_t cp = s[at++];
    if (cp >= 0xd800 && cp <= 0xdbff && at < s.size() && s[at] >= 0xdc00 && s[at] <= 0xdfff)
        cp = 0x10000 + ((cp - 0xd800) << 10) + (s[at++] - 0xdc00);
    return cp;
}
inline bool numeric(const S& s, bool comment = false) {
    std::size_t i = 0, work = 0;
    auto consumeDigits = [&] {
        while (i < s.size()) {
            if ((work++ & 127U) == 0) unicodeCheckpoint();
            auto next = i; const char32_t cp = nextPoint(s, next);
            if (!decimalDigit(cp)) break;
            i = next;
        }
    };
    consumeDigits(); if (i == 0) return false;
    if (i < s.size() && s[i] == u'.') { const auto start = ++i; consumeDigits(); if (start == i) return false; }
    if (i == s.size()) return true;
    if (!comment || !regexWs(s[i])) return false;
    while (i < s.size() && regexWs(s[i])) ++i;
    if (i == s.size() || s[i++] != u'#') return false;
    // Java regex dot does not consume line terminators (NEL/LS/PS included).
    for (; i < s.size(); ++i) if (s[i] == u'\r' || s[i] == u'\n' || s[i] == 0x85 || s[i] == 0x2028 || s[i] == 0x2029) return false;
    return true;
}
inline bool positive(const S& s) {
    // Kotlin's ^[1-9]\d*$ has an ASCII initial digit, but Unicode Nd thereafter.
    if (s.empty() || s[0] < u'1' || s[0] > u'9') return false;
    std::size_t work = 0;
    for (std::size_t i = 1; i < s.size();) {
        if ((work++ & 127U) == 0) unicodeCheckpoint();
        if (!decimalDigit(nextPoint(s, i))) return false;
    }
    return true;
}
inline S auxBase(const S& s, const S& aux) { return aux.empty() ? s : s.substr(0, s.find(aux)); }
inline bool validAux(const S& s) {
    if (s.empty()) return false;
    auto letter = [](char16_t c) { return asciiLetter(c) || c == 0x130 || c == 0x131 || c == 0x17f || c == 0x212a; };
    for (std::size_t i = 0; i < s.size();) { if (i + 2 > s.size() || !letter(s[i]) || !letter(s[i + 1])) return false; i += 2; if (i == s.size()) return true; if (s[i++] != u',' || i == s.size()) return false; }
    return false;
}
inline S removeTone(const S& s) {
    auto values = dictsbox_unicode::nfd(points(s));
    values.erase(std::remove_if(values.begin(), values.end(), [](char32_t c) { return c == 0x300 || c == 0x301 || c == 0x304 || c == 0x30c; }), values.end());
    return utf16(dictsbox_unicode::nfc(values));
}
inline S canonical(const S& s) {
    S value = lower(s); std::size_t at = 0;
    while ((at = value.find(u"u:", at)) != S::npos) { value.replace(at, 2, u"ü"); ++at; }
    std::replace(value.begin(), value.end(), u'v', u'ü'); value = nfc(value);
    if (value.empty() || value.back() < u'0' || value.back() > u'4') return value;
    const int tone = value.back() - u'0'; const S base = removeTone(value.substr(0, value.size() - 1));
    if (tone == 0) return base;
    at = S::npos;
    for (char16_t c : S(u"aoeü")) { at = base.find(c); if (at != S::npos) break; }
    if (at == S::npos) { at = base.find(u"ui"); if (at != S::npos) ++at; }
    if (at == S::npos) { at = base.find(u"iu"); if (at != S::npos) ++at; }
    if (at == S::npos) for (char16_t c : S(u"iunmê")) { at = base.find(c); if (at != S::npos) break; }
    if (at == S::npos) return value;
    constexpr char16_t marks[] = {0, 0x304, 0x301, 0x30c, 0x300};
    return nfc(base.substr(0, at + 1) + S(1, marks[tone]) + base.substr(at + 1));
}
inline S format(const S& s, bool toneless) {
    S value = canonical(s); if (toneless) { value = removeTone(value); std::replace(value.begin(), value.end(), u'ü', u'v'); } return value;
}
inline S literal(const S& value) {
    auto decomposed = dictsbox_unicode::nfd(points(value));
    decomposed.erase(std::remove_if(decomposed.begin(), decomposed.end(), [](char32_t c) { return c >= 0x300 && c <= 0x36f; }), decomposed.end());
    for (auto& cp : decomposed) if (cp >= 0xff10 && cp <= 0xff19) cp -= 0xfee0;
    auto normalized = dictsbox_unicode::lower(decomposed); S out;
    for (auto cp : normalized) { if (cp == 0xfc) cp = U'v'; if ((cp >= U'a' && cp <= U'z') || (cp >= U'0' && cp <= U'9')) out.push_back(static_cast<char16_t>(cp)); }
    return out;
}
inline S flypyLiteral(const S& value) {
    S out; for (auto cp : points(value)) { if (cp >= 0xff10 && cp <= 0xff19) cp -= 0xfee0; if (cp >= 'A' && cp <= 'Z') cp += 32; if ((cp >= 'a' && cp <= 'z') || (cp >= '0' && cp <= '9')) out.push_back(static_cast<char16_t>(cp)); } return out;
}
inline S quote(const S& value) {
    constexpr char16_t hex[] = u"0123456789abcdef"; S out(1, u'"');
    for (char16_t c : value) {
        if (c == u'"' || c == u'\\') { out.push_back(u'\\'); out.push_back(c); }
        else if (c < 0x20 || (c >= 0xd800 && c <= 0xdfff)) { out += u"\\u"; for (int shift = 12; shift >= 0; shift -= 4) out.push_back(hex[(c >> shift) & 15]); }
        else out.push_back(c);
    }
    out.push_back(u'"'); return out;
}
inline S jarray(const Strings& values) { // JSON itself may span many bounded rows.
    S out = u"["; for (std::size_t i = 0; i < values.size(); ++i) { if (i) out += u","; out += values[i]; } return out + u"]";
}
inline S jstrings(const Strings& values) { Strings out; for (const auto& value : values) out.push_back(quote(value)); return jarray(out); }
inline S jobject(const JsonFields& values) { S out = u"{"; bool first = true; for (const auto& [key, value] : values) { if (!first) out += u","; first = false; out += quote(key) + u":" + value; } return out + u"}"; }
inline S boolean(bool value) { return value ? u"true" : u"false"; }
template <class T> void uniqueAppend(std::vector<T>& values, const T& value) { if (std::find(values.begin(), values.end(), value) == values.end()) values.push_back(value); }
struct Span { std::size_t start, end; };
struct Row { std::vector<Span> spans; Strings fields; };
struct Layout {
    Strings input, output;
    bool hasOutput = false, standard = false;
    int w = 0, p = -1;
    bool has = false, insertAt = false, rimeDefault = false;
};
struct Plan {
    S mode, aux, weight, separator, specialAux, specialWeight, phase, autoPhase, specialPhase;
    bool replaceAux = false, replacePinyin = false, toneless = false, space = false, special = false, flypy = false, sortOriginal = false;
    int w = 0, p = 1, specialW = 0, specialP = 1;
    std::optional<Layout> layout;
    std::unordered_map<S, S> auxiliary;
    const NativeTables* tables = nullptr; // process-lifetime immutable sharedTables()
};
struct Unit { S text; bool han = false, digit = false; };
struct Token { S text, base; std::size_t start, end; };
struct Mixed { std::vector<Unit> units; std::vector<Token> tokens; std::vector<int> tokenToUnit; bool digitPinyin = false; };
struct FlypyData { S code; std::vector<Unit> units; Strings codes; };
struct Reading {
    S character, used;
    int index = 0;
    Strings others, unavailable;
    bool unspecified = false, hasReplacements = false, hasUnavailable = false;
    JsonFields replacements; // values are unescaped strings until serialization
    S json() const {
        JsonFields fields{{u"character", quote(character)}, {u"index", number(index)}, {u"used", quote(used)}, {u"others", jstrings(others)}, {u"toneUnspecified", boolean(unspecified)}};
        if (hasReplacements) { JsonFields replacementsJson; for (const auto& [key, value] : replacements) replacementsJson.emplace_back(key, quote(value)); fields.emplace_back(u"replacementValues", jobject(replacementsJson)); }
        if (hasUnavailable) fields.emplace_back(u"unavailableOthers", jstrings(unavailable));
        return jobject(fields);
    }
    void replacement(const S& key, const S& value) { for (auto& item : replacements) if (item.first == key) { item.second = value; return; } replacements.emplace_back(key, value); }
};
class Session {
public:
    std::shared_ptr<const Plan> plan;
    std::mutex mutex;
    int64_t no, coded = 0, pyAdded = 0, pyReplaced = 0, auxAdded = 0, auxStripped = 0, weights = 0, polyphonic = 0, outputLines = 0;
    bool deferred, zip;
    S phase;
    Context* context = nullptr; // scoped to the serialized JNI call; never retained
    Session(std::shared_ptr<const Plan> p, int first, bool d, bool z) : plan(std::move(p)), no(first - 1), deferred(d), zip(z), phase(plan->phase) { if (first < 1) throw std::invalid_argument("Line numbers start at one"); }
    struct Call {
        Session& session;
        std::unique_lock<std::mutex> lock;
        Context ctx;
        UnicodeScope unicode;
        Call(Session& s, JNIEnv* e) : session(s), lock(s.mutex), ctx(e), unicode(ctx) { s.context = &ctx; }
        ~Call() { session.context = nullptr; }
    };
    void check() const { context->check(); }
    S convert(const S& raw);
    S report();
    S takeDetails(int limit);
    S peekDetailsJsonl(int limit, std::size_t maxUtf16Bytes, int& count);
    void consumeDetails(int count);
    S takeEvents() { check(); const S out = jarray(events); events.clear(); return out; }
    std::size_t pending() const { return details.size(); }
private:
    std::vector<std::pair<S, int64_t>> counts;
    Strings samples, missing, events;
    std::unordered_set<S> missingSet;
    std::deque<S> polySamples, details;
    std::unordered_map<S, bool> validCache, strictCache;
    std::unordered_map<S, Strings> flypyCache;
    std::unordered_map<S, S> canonicalCache;
    using Generated = std::optional<Strings>;
    struct WordEntry { Generated value; std::list<S>::iterator position; };
    std::list<S> wordLru;
    std::unordered_map<S, WordEntry> wordCache;
    S note(const S& reason, const S& raw);
    Row parse(const S& raw) const;
    S replaceField(const S& raw, const Row& row, int p, const S& value) const;
    bool valid(const S& value);
    bool strict(const S& value);
    std::vector<Unit> segment(const S& word, bool pinyinOnly) const;
    std::vector<Token> tokens(const S& code, const S& aux, const S& delimiter = u"", int style = 0) const;
    std::optional<Mixed> analyze(const S& word, const S& code, const S& aux, const S& delimiter = u"");
    bool matches(const S& code, const S& word, const S& aux, bool apostrophe = false);
    bool digitWord(const S& word, const S& code, const S& aux) { return !validWord(word) && [&]{ const auto m = analyze(word, code, aux); return m && m->digitPinyin; }(); }
    Generated generateSyllables(const S& word);
    std::optional<S> generateMixed(const S& word, bool addAux, const S& separator, const S& aux);
    bool requireAux(const Strings& chars);
    S auxValue(const S& character) const { const auto it = plan->auxiliary.find(character); return it == plan->auxiliary.end() ? S(u"null") : it->second; }
    bool isPoly(const S& character) const;
    S best(const S& character) const;
    Strings weightedReadings(const S& character) const;
    Strings readings(const S& character) const;
    Layout plainLayout(const Strings& fields);
    Layout defaultLayout(const Strings& fields);
    S ordinary(const S& raw);
    S fillWeight(const S& original, const Layout& target, bool codeAdded, const std::optional<S>& validatedWord, const Row* known);
    S rewriteAux(const S& raw, const Row& row, int w, int p);
    S stripAux(const S& raw, const Row& row, int p);
    S replacePinyin(const S& raw, const Row& row, int w, int p, bool addAux, bool replaceAux);
    S special(const S& raw);
    S finishSpecial(Strings& fields, bool added = false);
    S cachedCanonical(const S& value);
    S excluded(const S& character, const S& used, bool generated);
    Reading ordinaryReading(const S& character, int index, const S& used, bool generated);
    void notePoly(const S& word, const S& output, const Layout& target, bool generated);
    void noteSpecialPoly(const S& word, const S& code);
    void noteFlypy(const S& word, const FlypyData& data);
    void addDetail(const S& word, const Strings& unique, const S& display, const std::vector<Reading>& readings, bool flypy, const S& zipTarget = u"");
    Strings flypyCodes(const S& character);
    static Strings flypySyllable(const S& reading);
    S alignFlypy(const S& word, const S& code);
    std::optional<FlypyData> generateFlypy(const S& word);
};
} // namespace dictsbox_body
