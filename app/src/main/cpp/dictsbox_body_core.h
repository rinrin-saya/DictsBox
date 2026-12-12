#pragma once
#include "dictsbox_body_support.h"
namespace dictsbox_body {
inline Row Session::parse(const S& raw) const {
    Row row; std::size_t start = 0;
    for (std::size_t i = 0; i <= raw.size(); ++i) {
        if ((i & 4095U) == 0) check();
        if (i == raw.size() || raw[i] == u'\t') { row.spans.push_back({start, i}); row.fields.push_back(raw.substr(start, i - start)); start = i + 1; }
    }
    return row;
}
inline S Session::replaceField(const S& raw, const Row& row, int p, const S& value) const {
    if (p < 0 || static_cast<std::size_t>(p) >= row.spans.size()) return raw;
    const auto span = row.spans[p]; return raw.substr(0, span.start) + value + raw.substr(span.end);
}
inline bool Session::valid(const S& value) {
    const auto found = validCache.find(value); if (found != validCache.end()) return found->second;
    S base = lower(removeTone(value));
    if (!base.empty() && base.back() >= u'0' && base.back() <= u'5') base.pop_back();
    bool result = !base.empty(), vowel = false;
    for (char16_t c : base) {
        if (!((c >= u'a' && c <= u'z') || c == u'ü' || c == u'ê')) result = false;
        if (S(u"aeiouüvê").find(c) != S::npos) vowel = true;
    }
    result = result && (vowel || base == u"m" || base == u"n" || base == u"ng" || base == u"hm" || base == u"hng");
    if (value.size() <= 64 && validCache.size() < 4096) validCache.emplace(value, result);
    return result;
}
inline bool Session::strict(const S& value) {
    const auto found = strictCache.find(value); if (found != strictCache.end()) return found->second;
    S base = lower(removeTone(value));
    if (!base.empty() && base.back() >= u'0' && base.back() <= u'5') base.pop_back();
    std::replace(base.begin(), base.end(), u'ü', u'v');
    static const Strings finals = splitLiteral(u"a o e ê ai ei ao ou an en ang eng ong i ia ie iao iu ian in iang ing iong u ua uo ue uai ui uan un uang ueng v ve van vn er", u" ");
    auto final = [&](const S& text) { return std::find(finals.begin(), finals.end(), text) != finals.end(); };
    bool result = base == u"m" || base == u"n" || base == u"ng" || base == u"hm" || base == u"hng" || final(base);
    if (!base.empty() && S(u"bpmfdtnlgkhjqxzcsrwy").find(base.front()) != S::npos) result = result || final(base.substr(1));
    if (base.starts_with(u"zh") || base.starts_with(u"ch") || base.starts_with(u"sh")) result = result || final(base.substr(2));
    result = valid(value) && result;
    if (value.size() <= 64 && strictCache.size() < 4096) strictCache.emplace(value, result);
    return result;
}
inline std::vector<Unit> Session::segment(const S& word, bool pinyinOnly) const {
    std::vector<Unit> units; S buffer; bool bufferDigit = false; std::size_t work = 0;
    auto flush = [&] {
        if (buffer.empty()) return;
        bool isDigit = bufferDigit;
        if (pinyinOnly) { const auto cp = points(buffer); isDigit = std::all_of(cp.begin(), cp.end(), digit); }
        units.push_back({std::move(buffer), false, isDigit}); buffer.clear(); bufferDigit = false;
    };
    for (const auto cp : points(word)) {
        if ((++work & 127U) == 0) check();
        if (han(cp)) { flush(); units.push_back({utf16(std::u32string(1, cp)), true, false}); }
        else if (pinyinOnly) { if (asciiLetter(cp) || digit(cp)) buffer += utf16(std::u32string(1, cp)); }
        else { const bool d = digit(cp); if (!buffer.empty() && d != bufferDigit) flush(); buffer += utf16(std::u32string(1, cp)); bufferDigit = d; }
    }
    flush(); return units;
}
// style 0: literal ASCII-space tokens; 1: Android regex JS_WS; 2: JS_WS/apostrophes.
inline std::vector<Token> Session::tokens(const S& code, const S& aux, const S& delimiter, int style) const {
    std::vector<Token> out;
    auto add = [&](std::size_t a, std::size_t b) { if (a < b) { S text = code.substr(a, b - a); out.push_back({text, auxBase(text, aux), a, b}); } };
    if (!delimiter.empty() && !whitespace(delimiter)) {
        std::size_t at = 0;
        while (at <= code.size()) { check(); auto end = code.find(delimiter, at); if (end == S::npos) end = code.size(); add(at, end); if (end == code.size()) break; at = end + delimiter.size(); }
    } else {
        if (!delimiter.empty()) style = 1;
        auto separator = [&](char16_t c) { return style == 0 ? c == u' ' : regexWs(c) || (style == 2 && (c == u'\'' || c == u'’' || c == u'‘')); };
        std::size_t start = 0;
        for (std::size_t i = 0; i <= code.size(); ++i) {
            if ((i & 4095U) == 0) check();
            if (i == code.size() || separator(code[i])) { add(start, i); start = i + 1; }
        }
    }
    return out;
}
inline std::optional<Mixed> Session::analyze(const S& word, const S& code, const S& aux, const S& delimiter) {
    Mixed mixed{segment(word, true), tokens(code, aux, delimiter), {}, false};
    if (mixed.tokens.empty() || mixed.units.size() > 256 || mixed.tokens.size() > 256) return std::nullopt;
    struct Path { int score = -1, next = -1, unit = -1, token = -1; bool digit = false, visited = false; };
    // Token indices never exceed tokens.size(); size the memo to this row instead of
    // reserving the maximum 258-column table for every mixed dictionary entry.
    const int stride = static_cast<int>(mixed.tokens.size()) + 1;
    std::vector<Path> memo((mixed.units.size() + 1) * static_cast<std::size_t>(stride));
    Strings unitNormal, tokenNormal;
    for (const auto& unit : mixed.units) { check(); unitNormal.push_back(unit.han ? S() : literal(unit.text)); }
    for (const auto& token : mixed.tokens) { check(); tokenNormal.push_back(literal(token.base)); }
    auto dfs = [&](auto&& self, int ui, int ti) -> int {
        check();
        if (ui < 0 || ui > static_cast<int>(mixed.units.size()) ||
            ti < 0 || ti > static_cast<int>(mixed.tokens.size())) return -1;
        const int key = ui * stride + ti; auto& best = memo[key];
        if (best.visited) return key;
        best.visited = true;
        if (ui == static_cast<int>(mixed.units.size()) && ti == static_cast<int>(mixed.tokens.size())) { best.score = 0; return key; }
        if (ui >= static_cast<int>(mixed.units.size()) || ti > static_cast<int>(mixed.tokens.size())) return key;
        auto consider = [&](int nextUi, int nextTi, int score, int unit = -1, int token = -1, bool digit = false) {
            const int next = self(self, nextUi, nextTi);
            if (next >= 0 && memo[next].score >= 0 && memo[next].score + score > best.score) {
                best.score = memo[next].score + score; best.next = next; best.unit = unit; best.token = token; best.digit = digit;
            }
        };
        const auto& unit = mixed.units[ui];
        if (unit.han) {
            if (ti < static_cast<int>(mixed.tokens.size()) && strict(mixed.tokens[ti].base)) consider(ui + 1, ti + 1, 10, ui, ti);
        } else {
            const auto& normalized = unitNormal[ui];
            if (normalized.empty()) consider(ui + 1, ti, 1);
            if (ti < static_cast<int>(mixed.tokens.size())) {
                if (!normalized.empty() && normalized == tokenNormal[ti]) consider(ui + 1, ti + 1, 20);
                if (unit.digit && strict(mixed.tokens[ti].base)) consider(ui + 1, ti + 1, 5, -1, -1, true);
            }
            if (!normalized.empty()) {
                int uj = ui; S unitText;
                while (uj < static_cast<int>(mixed.units.size()) && !mixed.units[uj].han) {
                    unitText += unitNormal[uj++]; if (unitText.size() > 64) break;
                    S tokenText;
                    for (int tk = ti; tk < static_cast<int>(mixed.tokens.size()); ++tk) {
                        check(); tokenText += tokenNormal[tk]; if (tokenText.size() > 64) break;
                        if (tokenText == unitText && (uj > ui + 1 || tk > ti)) consider(uj, tk + 1, 15);
                    }
                }
            }
        }
        return key;
    };
    const int first = dfs(dfs, 0, 0); if (first < 0 || memo[first].score < 0) return std::nullopt;
    mixed.tokenToUnit.assign(mixed.tokens.size(), -1);
    for (int at = first; at >= 0; at = memo[at].next) {
        const auto& step = memo[at]; if (step.unit >= 0 && step.token >= 0) mixed.tokenToUnit[step.token] = step.unit;
        if (step.digit) mixed.digitPinyin = true;
    }
    return mixed;
}
inline bool Session::matches(const S& code, const S& word, const S& aux, bool apostrophe) {
    if (word.empty()) return false;
    const auto text = trim(code);
    if (allHan(word)) {
        const auto ts = tokens(text, aux, u"", apostrophe ? 2 : 0);
        if (ts.size() != points(word).size()) return false;
        for (const auto& token : ts) { check(); if (!strict(token.base)) return false; }
        return true;
    }
    return validWord(word) && analyze(word, text, aux).has_value();
}
inline bool Session::isPoly(const S& character) const {
    const auto cp = points(character); if (cp.size() != 1) return false;
    const auto it = plan->tables->weights.find(cp[0]); return it != plan->tables->weights.end() && it->second.originalCount >= 2;
}
inline S Session::best(const S& character) const {
    const auto cp = points(character); if (cp.size() != 1) return {};
    const auto it = plan->tables->weights.find(cp[0]); return it == plan->tables->weights.end() || it->second.best.empty() ? S() : canonical(utf16(it->second.best));
}
inline Strings Session::weightedReadings(const S& character) const {
    const auto cp = points(character); Strings out; if (cp.size() != 1) return out;
    const auto it = plan->tables->weights.find(cp[0]);
    if (it != plan->tables->weights.end()) for (const auto& r : it->second.readings) { check(); uniqueAppend(out, canonical(utf16(r))); }
    return out;
}
inline Strings Session::readings(const S& character) const {
    Strings out = weightedReadings(character); const auto cp = points(character); if (cp.size() != 1) return out;
    const auto it = plan->tables->characters.find(cp[0]);
    if (it != plan->tables->characters.end()) for (const auto& r : it->second) { check(); uniqueAppend(out, canonical(utf16(r))); }
    return out;
}
inline Session::Generated Session::generateSyllables(const S& word) {
    check(); if (word.size() > kInputLimit) throw Failure("Pinyin input exceeds 256 Ki UTF-16 budget");
    const auto cp = points(word);
    if (cp.size() > 16384) throw Failure("Pinyin word exceeds 16384 Unicode code point budget");
    const bool cacheable = word.size() <= 128;
    auto found = wordCache.find(word); Generated raw;
    if (found != wordCache.end()) { wordLru.splice(wordLru.begin(), wordLru, found->second.position); raw = found->second.value; }
    else {
        const auto generated = ::generate(*plan->tables, cp, context->monitor, context->env); check();
        if (generated.size() == cp.size()) {
            Strings result; bool ok = true;
            for (const auto& value : generated) { check(); const S written = format(utf16(value), plan->toneless); if (!valid(written)) { ok = false; break; } result.push_back(written); }
            if (ok) raw = std::move(result);
        }
        if (cacheable) {
            wordLru.push_front(word); wordCache.emplace(word, WordEntry{raw, wordLru.begin()});
            if (wordCache.size() > 1024) { wordCache.erase(wordLru.back()); wordLru.pop_back(); }
        }
    }
    if (!raw) return std::nullopt;
    // Reapply zi only after the generated result is valid, just like the oracle.
    const auto chars = characters(word);
    for (std::size_t i = 0; i < raw->size(); ++i) {
        check(); if (isPoly(chars[i])) { const S chosen = best(chars[i]); if (!chosen.empty()) (*raw)[i] = format(chosen, plan->toneless); }
        if (plan->special) (*raw)[i] = lower((*raw)[i]);
    }
    return raw;
}
inline bool Session::requireAux(const Strings& chars) {
    bool complete = true;
    for (const auto& c : chars) {
        check(); const auto it = plan->auxiliary.find(c);
        if (it == plan->auxiliary.end() || !validAux(it->second)) {
            if (missingSet.insert(c).second) { missing.push_back(c); if (deferred) events.push_back(jobject({{u"type", quote(u"missing")}, {u"line", number(no)}, {u"character", quote(c)}})); }
            complete = false;
        }
    }
    return complete;
}
inline std::optional<S> Session::generateMixed(const S& word, bool addAux, const S& separator, const S& aux) {
    Strings parts; std::size_t outputSize = 0;
    for (const auto& unit : segment(word, true)) {
        check(); if (unit.han) {
            const auto generated = generateSyllables(unit.text); if (!generated || generated->empty()) return std::nullopt;
            S reading = generated->front();
            if (addAux) { if (!requireAux({unit.text})) return std::nullopt; reading += aux + auxValue(unit.text); }
            accountPart(outputSize, reading, parts.empty() ? 0 : separator.size()); parts.push_back(std::move(reading));
        } else { const S text = flypyLiteral(unit.text); if (!text.empty()) { accountPart(outputSize, text, parts.empty() ? 0 : separator.size()); parts.push_back(text); } }
    }
    return join(parts, separator);
}
inline S Session::note(const S& reason, const S& raw) {
    auto it = std::find_if(counts.begin(), counts.end(), [&](const auto& item) { return item.first == reason; });
    if (it == counts.end()) counts.emplace_back(reason, 1); else ++it->second;
    if (deferred) events.push_back(jobject({{u"type", quote(u"count")}, {u"line", number(no)}, {u"reason", quote(reason)}}));
    if (samples.size() < 60) {
        const S sample = u"第 " + number(no) + u" 行 " + reason + u"：" + raw.substr(0, 180); samples.push_back(sample);
        if (deferred) events.push_back(jobject({{u"type", quote(u"sample")}, {u"line", number(no)}, {u"sample", quote(sample)}}));
    }
    return raw;
}
inline S Session::report() {
    check();
    if (phase == u"header" || plan->autoPhase == u"header") throw Failure("Rime header missing ... terminator");
    if (plan->special && plan->specialPhase == u"header") throw Failure("Special dictionary header missing ... terminator");
    JsonFields countJson; for (const auto& [reason, count] : counts) countJson.emplace_back(reason, number(count));
    JsonFields fields{{u"no", number(no)}, {u"coded", number(coded)}, {u"counts", jobject(countJson)}, {u"samples", jstrings(samples)}, {u"missing", jstrings(missing)},
        {u"pyAdded", number(pyAdded)}, {u"auxAdded", number(auxAdded)}, {u"auxStripped", number(auxStripped)}, {u"polyphonic", number(polyphonic)},
        {u"polyphonicSamples", jstrings(Strings(polySamples.begin(), polySamples.end()))}, {u"polyphonicDetails", jarray(Strings(details.begin(), details.end()))}, {u"phase", quote(phase)}};
    if (!plan->autoPhase.empty()) fields.emplace_back(u"autoPhase", quote(plan->autoPhase));
    if (!plan->specialPhase.empty()) fields.emplace_back(u"specialPhase", quote(plan->specialPhase));
    if (pyReplaced != 0) fields.emplace_back(u"pyReplaced", number(pyReplaced));
    return jobject(fields);
}
inline S Session::takeDetails(int limit) {
    check(); Strings out; const auto count = std::min(details.size(), static_cast<std::size_t>(std::max(0, limit)));
    for (std::size_t i = 0; i < count; ++i) { check(); out.push_back(std::move(details.front())); details.pop_front(); if (!polySamples.empty()) polySamples.pop_front(); }
    return jarray(out);
}
// Keep encoded worker records intact until JNI has successfully materialized the batch.
inline S Session::peekDetailsJsonl(int limit, std::size_t maxUtf16Bytes, int& count) {
    check();
    count = 0;
    if (limit <= 0 || maxUtf16Bytes == 0 || details.empty()) return {};
    if (polySamples.size() != details.size()) throw Failure("Native detail/sample queue mismatch");
    const std::size_t budgetUnits = maxUtf16Bytes / sizeof(char16_t);
    S out;
    for (const auto& detail : details) {
        if (count >= limit) break;
        check();
        if (detail.size() >= out.max_size()) throw Failure("Native detail record size overflow");
        const std::size_t recordUnits = detail.size() + 1; // Include the JSONL newline.
        // A legal first record may exceed the batch budget, but is never split
        // or truncated. The final store retains its own per-record byte limit.
        if (count > 0 && (recordUnits > budgetUnits || out.size() > budgetUnits - recordUnits)) break;
        if (recordUnits > out.max_size() - out.size()) throw Failure("Native detail batch size overflow");
        out.append(detail);
        out.push_back(u'\n');
        ++count;
    }
    return out;
}
inline void Session::consumeDetails(int count) {
    check();
    if (count < 0 || static_cast<std::size_t>(count) > details.size() ||
        static_cast<std::size_t>(count) > polySamples.size()) throw Failure("Native detail/sample queue mismatch");
    // No throwing work between the paired pops: both queues advance together.
    for (int i = 0; i < count; ++i) {
        details.pop_front();
        polySamples.pop_front();
    }
}
} // namespace dictsbox_body
