#pragma once
#include "dictsbox_body_rows.h"
namespace dictsbox_body {
inline S Session::cachedCanonical(const S& reading) {
    S key = lower(reading); std::replace(key.begin(), key.end(), u'v', u'ü');
    const auto it = canonicalCache.find(key); if (it != canonicalCache.end()) return it->second;
    S value = canonical(key); if (key.size() <= 32 && canonicalCache.size() < 1024) canonicalCache.emplace(key, value); return value;
}
inline S Session::excluded(const S& character, const S& used, bool generated) {
    S out = cachedCanonical(used);
    if (generated && !used.empty()) {
        const S chosen = best(character); S plain = lower(used); std::replace(plain.begin(), plain.end(), u'ü', u'v');
        if (!chosen.empty() && format(chosen, true) == plain) out = canonical(chosen);
    }
    return out;
}
inline Reading Session::ordinaryReading(const S& character, int index, const S& used, bool generated) {
    Reading out; out.character = character; out.index = index; out.used = used;
    const auto all = weightedReadings(character); const S ex = excluded(character, used, generated);
    bool containsUsed = false; const S usedCanonical = canonical(used);
    for (const auto& r : all) { const S c = canonical(r); if (c != ex) out.others.push_back(r); if (c == usedCanonical) containsUsed = true; }
    out.unspecified = !used.empty() && !generated && !containsUsed; return out;
}
inline void Session::addDetail(const S& word, const Strings& unique, const S& display, const std::vector<Reading>& rs, bool flypy, const S& zipTarget) {
    Strings readingJson; for (const auto& r : rs) { check(); readingJson.push_back(r.json()); }
    JsonFields detail{{u"line", number(no)}, {u"word", quote(word)}, {u"characters", jstrings(unique)}, {u"pinyin", quote(display)}, {u"readings", jarray(readingJson)}};
    if (!zipTarget.empty()) detail.emplace_back(u"zipTarget", zipTarget);
    ++polyphonic;
    polySamples.push_back(u"第 " + number(no) + u" 行 " + (flypy ? S(u"小鹤双拼：") : S(u"多音字：")) + word + u"（" + join(unique, u"、") + u"）");
    details.push_back(jobject(detail));
}
inline void Session::notePoly(const S& word, const S& output, const Layout& target, bool generated) {
    if (!generated) return;
    const auto chars = characters(word); if (chars.size() < 2) return;
    Strings unique; for (const auto& c : chars) { check(); if (isPoly(c)) uniqueAppend(unique, c); }
    if (unique.empty()) return;
    const int p = target.p >= 0 ? target.p : target.w + 1; const S code = get(parse(output).fields, p);
    const bool hanWord = allHan(word); const auto mixed = hanWord ? std::optional<Mixed>() : analyze(word, code, plan->aux);
    if (!hanWord && !mixed) return;
    std::vector<Reading> rs; S display;
    if (mixed) {
        std::vector<int> unitToken(mixed->units.size(), -1);
        for (std::size_t i = 0; i < mixed->tokenToUnit.size(); ++i) if (mixed->tokenToUnit[i] >= 0) unitToken[mixed->tokenToUnit[i]] = static_cast<int>(i);
        for (std::size_t ui = 0; ui < mixed->units.size(); ++ui) {
            check(); const auto& unit = mixed->units[ui]; if (!unit.han || !isPoly(unit.text)) continue;
            const int ti = unitToken[ui]; rs.push_back(ordinaryReading(unit.text, ti, ti >= 0 ? mixed->tokens[ti].base : S(), generated));
        }
        Strings bases; for (const auto& t : mixed->tokens) bases.push_back(t.base); display = join(bases, u" ");
    } else {
        const auto ts = tokens(trim(code), plan->aux); bool ok = ts.size() == chars.size();
        for (const auto& t : ts) if (!valid(t.base)) ok = false;
        for (std::size_t i = 0; i < chars.size(); ++i) if (isPoly(chars[i])) { check(); rs.push_back(ordinaryReading(chars[i], static_cast<int>(i), ok ? ts[i].base : S(), generated)); }
        if (ok) { Strings bases; for (const auto& t : ts) bases.push_back(t.base); display = join(bases, u" "); }
    }
    S zipTarget;
    if (zip) {
        const int w = target.w + ((!target.has || target.insertAt) && p <= target.w ? 1 : 0);
        const auto fields = splitLiteral(output, u"\t");
        if (w >= 0 && w <= 127 && p >= 0 && p <= 127 && w != p && static_cast<std::size_t>(p) < fields.size() && withoutBom(get(fields, w)) == word) {
            for (auto& r : rs) {
                r.hasReplacements = true; Strings values{r.used}; values.insert(values.end(), r.others.begin(), r.others.end());
                for (const auto& value : values) if (!value.empty()) r.replacement(value, format(value, plan->toneless));
            }
            zipTarget = jobject({{u"outputLine", number(outputLines + 1)}, {u"wordColumn", number(w + 1)}, {u"pinyinColumn", number(p + 1)}, {u"auxSeparator", quote(plan->aux)}});
        }
    }
    addDetail(word, unique, display, rs, false, zipTarget);
}
inline void Session::noteSpecialPoly(const S& word, const S& code) {
    const auto units = segment(word, true); if (units.size() < 2) return;
    bool hasPoly = false; for (const auto& u : units) if (u.han && isPoly(u.text)) hasPoly = true; if (!hasPoly) return;
    const auto mixed = analyze(word, code, plan->specialAux, plan->separator); if (!mixed) return;
    Strings unique; for (const auto& u : units) if (u.han && isPoly(u.text)) uniqueAppend(unique, u.text);
    std::vector<Reading> rs;
    for (std::size_t ui = 0; ui < mixed->units.size(); ++ui) {
        check(); const auto& unit = mixed->units[ui]; if (!unit.han || !isPoly(unit.text)) continue;
        const auto it = std::find(mixed->tokenToUnit.begin(), mixed->tokenToUnit.end(), static_cast<int>(ui)); if (it == mixed->tokenToUnit.end()) continue;
        const int ti = static_cast<int>(it - mixed->tokenToUnit.begin()); const S used = mixed->tokens[ti].base, ex = excluded(unit.text, used, true);
        Reading r; r.character = unit.text; r.index = ti; r.used = used; r.hasReplacements = r.hasUnavailable = true;
        if (!used.empty()) r.replacement(used, used);
        for (const auto& candidate : weightedReadings(unit.text)) {
            if (canonical(candidate) == ex) continue;
            const S written = format(candidate, plan->toneless);
            if (written.empty() || written == used) r.unavailable.push_back(candidate);
            else { r.others.push_back(candidate); r.replacement(candidate, written); }
        }
        rs.push_back(std::move(r));
    }
    if (rs.empty()) return;
    Strings bases; for (const auto& t : mixed->tokens) bases.push_back(t.base); addDetail(word, unique, join(bases, u" "), rs, false);
}
inline Strings Session::flypySyllable(const S& reading) {
    S base = lower(removeTone(reading)); if (!base.empty() && base.back() >= u'0' && base.back() <= u'5') base.pop_back(); std::replace(base.begin(), base.end(), u'ü', u'v');
    static const std::unordered_map<S, Strings> zero{{u"a",{u"aa"}},{u"o",{u"oo"}},{u"e",{u"ee"}},{u"ai",{u"ai",u"ad"}},{u"ei",{u"ei",u"ew"}},{u"ao",{u"ao",u"ac"}},
        {u"ou",{u"ou",u"oz"}},{u"an",{u"an",u"aj"}},{u"en",{u"en",u"ef"}},{u"ang",{u"ah"}},{u"eng",{u"eg"}},{u"er",{u"er"}},{u"ong",{u"os"}},{u"hm",{u"hm"}},{u"ng",{u"ng"}}};
    const auto z = zero.find(base); if (z != zero.end()) return z->second;
    S initial;
    if (base.starts_with(u"zh") || base.starts_with(u"ch") || base.starts_with(u"sh")) initial = base.substr(0, 2);
    else if (!base.empty() && S(u"bpmfdtnlgkhjqxzcsrwy").find(base[0]) != S::npos) initial = base.substr(0, 1);
    else return {};
    const S final = base.substr(initial.size());
    static const std::unordered_map<S, S> finals{{u"a",u"a"},{u"o",u"o"},{u"e",u"e"},{u"i",u"i"},{u"u",u"u"},{u"v",u"v"},
        {u"ai",u"d"},{u"ei",u"w"},{u"ao",u"c"},{u"ou",u"z"},{u"an",u"j"},{u"en",u"f"},{u"ang",u"h"},{u"eng",u"g"},{u"ong",u"s"},
        {u"ia",u"x"},{u"ie",u"p"},{u"iao",u"n"},{u"iu",u"q"},{u"ian",u"m"},{u"in",u"b"},{u"iang",u"l"},{u"ing",u"k"},{u"iong",u"s"},
        {u"ua",u"x"},{u"uo",u"o"},{u"uai",u"k"},{u"ui",u"v"},{u"uan",u"r"},{u"un",u"y"},{u"uang",u"l"},{u"ue",u"t"},{u"ve",u"t"}};
    const auto f = finals.find(final); if (f == finals.end()) return {};
    const S first = initial == u"zh" ? S(u"v") : initial == u"ch" ? S(u"i") : initial == u"sh" ? S(u"u") : initial;
    if ((initial == u"j" || initial == u"q" || initial == u"x" || initial == u"y") && final == u"u") return {first + f->second, first + u"v"};
    return {first + f->second};
}
inline Strings Session::flypyCodes(const S& character) {
    const auto it = flypyCache.find(character); if (it != flypyCache.end()) return it->second;
    check(); Strings out; for (const auto& r : readings(character)) for (const auto& code : flypySyllable(r)) uniqueAppend(out, code);
    if (flypyCache.size() < 4096) flypyCache.emplace(character, out); return out;
}
inline S Session::alignFlypy(const S& word, const S& code) {
    const auto units = segment(word, false); bool hasHan = false; for (const auto& u : units) hasHan = hasHan || u.han;
    if (units.empty() || !hasHan || code.empty()) return u"mismatch";
    if (units.size() > 256 || word.size() > 16384 || code.size() > 16384) return u"unsupported";
    int work = 0;
    auto matchLayout = [&](bool compact) -> S {
        std::vector<std::pair<std::size_t, int>> positions{{0, 1}};
        for (const auto& unit : units) {
            check(); const Strings candidates = unit.han ? flypyCodes(unit.text) : Strings{compact ? flypyLiteral(unit.text) : unit.text};
            if (candidates.empty()) return u"unsupported";
            std::vector<std::pair<std::size_t, int>> next;
            for (const auto& [offset, ways] : positions) {
                std::vector<std::size_t> ends;
                for (const auto& candidate : candidates) {
                    if (++work > 65536) return u"unsupported"; if (work % 256 == 0) check();
                    if (candidate.empty() && !unit.han) uniqueAppend(ends, offset);
                    else if (offset <= code.size() && code.compare(offset, candidate.size(), candidate) == 0) uniqueAppend(ends, offset + candidate.size());
                }
                for (const auto end : ends) {
                    const auto it = std::find_if(next.begin(), next.end(), [&](const auto& p) { return p.first == end; });
                    if (it == next.end()) next.emplace_back(end, std::min(2, ways)); else it->second = std::min(2, it->second + ways);
                }
            }
            if (next.empty()) return u"mismatch"; positions = std::move(next);
        }
        const auto it = std::find_if(positions.begin(), positions.end(), [&](const auto& p) { return p.first == code.size(); });
        return it == positions.end() ? S(u"mismatch") : it->second == 1 ? S(u"match") : S(u"ambiguous");
    };
    Strings results{matchLayout(false)};
    if (std::any_of(units.begin(), units.end(), [](const Unit& u) { return !u.han && flypyLiteral(u.text) != u.text; })) results.push_back(matchLayout(true));
    for (const auto& result : Strings{u"unsupported", u"ambiguous", u"match"}) if (std::find(results.begin(), results.end(), result) != results.end()) return result;
    return u"mismatch";
}
inline std::optional<FlypyData> Session::generateFlypy(const S& word) {
    auto units = segment(word, false); bool hasHan = false; for (const auto& u : units) hasHan = hasHan || u.han;
    if (units.empty() || !hasHan || units.size() > 256 || word.size() > 16384) return std::nullopt;
    S output; Strings codes(units.size());
    for (std::size_t i = 0; i < units.size(); ++i) {
        check(); const auto& unit = units[i];
        if (unit.han) { const auto values = flypyCodes(unit.text); if (values.empty()) return std::nullopt; codes[i] = values.front(); output += codes[i]; }
        else output += flypyLiteral(unit.text);
    }
    if (output.empty()) return std::nullopt; return FlypyData{output, std::move(units), std::move(codes)};
}
inline void Session::noteFlypy(const S& word, const FlypyData& data) {
    Strings hits, display; std::vector<Reading> rs; int hanIndex = 0;
    for (std::size_t ui = 0; ui < data.units.size(); ++ui) {
        check(); const auto& unit = data.units[ui]; if (!unit.han) continue;
        const S usedCode = data.codes[ui]; Strings others;
        for (const auto& candidate : flypyCodes(unit.text)) if (candidate != usedCode) others.push_back(candidate);
        if (!usedCode.empty() && !others.empty()) {
            Reading r; r.character = unit.text; r.index = hanIndex; r.used = usedCode; r.others = others; r.hasReplacements = r.hasUnavailable = true;
            r.replacement(usedCode, usedCode); for (const auto& c : others) r.replacement(c, c);
            hits.push_back(unit.text); rs.push_back(std::move(r));
        }
        display.push_back(usedCode); ++hanIndex;
    }
    if (rs.empty()) return; Strings unique; for (const auto& h : hits) uniqueAppend(unique, h); addDetail(word, unique, join(display, u" "), rs, true);
}
inline S Session::finishSpecial(Strings& fields, bool added) {
    const S weight = trim(plan->specialWeight);
    if (added && positive(weight)) {
        int at = 2; while (at == plan->specialW || at == plan->specialP) ++at;
        while (fields.size() <= static_cast<std::size_t>(at)) fields.emplace_back();
        const S existing = trim(fields[at]); if (existing.empty()) fields[at] = weight; else if (!numeric(existing, true)) fields.push_back(weight);
    }
    return join(fields, u"\t");
}
inline S Session::special(const S& raw) {
    ++no; const S trimmed = trim(withoutBom(raw)); if (trimmed.empty() || trimmed.starts_with(u"#")) return raw;
    const bool flypy = plan->flypy; const S separator = flypy ? S() : plan->separator, aux = flypy ? S() : plan->specialAux;
    if (!flypy && separator.empty()) throw Failure("Special dictionary syllable separator cannot be empty");
    auto fields = splitLiteral(raw, u"\t"); const S word = withoutBom(get(fields, plan->w));
    if (word.empty()) return note(u"缺少词语列", raw);
    if (!validWord(word)) return note(u"无汉字可刷拼音", raw);
    const S current = get(fields, plan->p); const S mode = aux.empty() ? S(u"autoOnly") : plan->mode;
    const bool addAux = mode == u"autoAux" || mode == u"existing";
    const bool replace = mode != u"existing" && mode != u"strip" && plan->replacePinyin;
    const S alignment = !trim(current).empty() && plan->replacePinyin && flypy ? alignFlypy(word, current) : S(u"mismatch");
    const S reason = alignment == u"ambiguous" ? S(u"逐段对齐有歧义，保留原编码") : alignment == u"unsupported" ? S(u"逐段对齐缺读音或超限，保留原编码") : alignment == u"mismatch" && flypy ? S(u"小鹤对齐不匹配，保留原编码") : S(u"已有拼音保留");
    if (!trim(current).empty() && (flypy || mode == u"autoOnly") && (!replace || alignment != u"mismatch")) {
        const S before = join(fields, u"\t"), after = finishSpecial(fields);
        if (before != after) { ++weights; if (alignment == u"ambiguous" || alignment == u"unsupported") note(reason, raw); return after; }
        return note(reason, raw);
    }
    if (flypy && !trim(current).empty()) return note(reason, raw);
    if (trim(current).empty()) {
        if (mode == u"existing" || mode == u"strip") return note(u"无 code", finishSpecial(fields));
        const auto data = flypy ? generateFlypy(word) : std::optional<FlypyData>();
        const auto generated = flypy ? (data ? std::optional<S>(data->code) : std::nullopt) : generateMixed(word, addAux, separator, aux);
        if (!generated) {
            if (deferred && addAux) { events.push_back(jobject({{u"type", quote(u"failure")}, {u"line", number(no)}, {u"raw", quote(raw)}, {u"missingSensitive", u"true"}})); return raw; }
            return note(addAux && !missing.empty() ? S(u"缺辅助码") : S(u"未识别读音"), raw);
        }
        while (fields.size() <= static_cast<std::size_t>(plan->p)) fields.emplace_back(); fields[plan->p] = *generated;
        ++coded; ++pyAdded; if (addAux) ++auxAdded;
        if (flypy) noteFlypy(word, *data); else noteSpecialPoly(word, *generated);
        return finishSpecial(fields, true);
    }
    if (mode == u"strip") {
        S output;
        if (whitespace(separator)) {
            std::size_t at = 0;
            for (const auto& t : tokens(current, aux, u"", 1)) { check(); output += current.substr(at, t.start - at) + t.base; at = t.end; }
            output += current.substr(at);
        } else { auto pieces = splitLiteral(current, separator); for (auto& p : pieces) p = auxBase(p, aux); output = join(pieces, separator); }
        if (output != current) { fields[plan->p] = output; ++auxStripped; } return finishSpecial(fields);
    }
    const auto mixed = analyze(word, current, aux, separator); if (!mixed) return note(u"字音数量不匹配", raw);
    if (addAux) {
        Strings cells; for (const auto& u : mixed->units) if (u.han) cells.push_back(u.text);
        if (!requireAux(cells)) return note(u"缺辅助码", raw);
        if (!replace && !plan->replaceAux) for (std::size_t ti = 0; ti < mixed->tokens.size(); ++ti)
            if (mixed->tokenToUnit[ti] >= 0 && mixed->tokens[ti].text.find(aux) != S::npos) return note(u"已有辅助码", finishSpecial(fields));
    }
    Strings generated(mixed->units.size());
    if (replace) for (std::size_t ui = 0; ui < mixed->units.size(); ++ui) if (mixed->units[ui].han) {
        const auto value = generateSyllables(mixed->units[ui].text); if (!value || value->empty()) return note(u"未识别读音", raw); generated[ui] = value->front();
    }
    S output = current; bool pinyinChanged = false, auxChanged = false;
    for (std::size_t reverse = mixed->tokens.size(); reverse > 0; --reverse) {
        check(); const auto ti = reverse - 1; const int ui = mixed->tokenToUnit[ti]; if (ui < 0) continue;
        const auto& token = mixed->tokens[ti]; const S base = auxBase(token.text, aux), suffix = token.text.substr(base.size());
        const S reading = replace ? generated[ui] : base;
        const S tail = addAux && (suffix.empty() || plan->replaceAux) ? aux + auxValue(mixed->units[ui].text) : suffix;
        if (reading != base) pinyinChanged = true; if (tail != suffix) auxChanged = true;
        const S replacement = reading + tail;
        if (replacement.size() > kOutputLimit || output.size() - (token.end - token.start) > kOutputLimit - replacement.size())
            throw Failure("Native line exceeds 2 Mi UTF-16 output budget");
        output.replace(token.start, token.end - token.start, replacement);
    }
    if (output == current) {
        const S before = join(fields, u"\t"), after = finishSpecial(fields); if (before != after) { ++weights; return after; }
        return note(u"拼音无需变更", raw);
    }
    fields[plan->p] = output; ++coded; if (auxChanged) ++auxAdded;
    if (pinyinChanged) { ++pyReplaced; ++pyAdded; noteSpecialPoly(word, output); }
    return finishSpecial(fields);
}
} // namespace dictsbox_body
