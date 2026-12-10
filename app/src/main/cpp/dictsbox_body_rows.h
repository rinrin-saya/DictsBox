#pragma once
#include "dictsbox_body_core.h"
namespace dictsbox_body {
inline Layout Session::plainLayout(const Strings& fields) {
    Layout out; out.input = fields; out.w = plan->w; out.p = plan->p; out.has = true;
    const S existing = get(fields, out.p), word = withoutBom(get(fields, out.w));
    out.insertAt = !trim(existing).empty() && !matches(existing, word, plan->aux, plan->mode == u"strip"); return out;
}
inline Layout Session::defaultLayout(const Strings& fields) {
    if (plan->w != 0 || plan->p != 1) {
        if (static_cast<std::size_t>(plan->w) < fields.size() && !withoutBom(fields[plan->w]).empty()) {
            Layout out; out.input = fields; out.w = plan->w; out.p = plan->p; out.has = true;
            const S existing = get(fields, out.p);
            out.insertAt = !trim(existing).empty() && !matches(existing, withoutBom(fields[out.w]), plan->aux); return out;
        }
    }
    Layout out;
    if (fields.size() > 3) {
        out.w = 0; out.p = 1; out.has = true;
        if (trim(fields[1]).empty() || matches(fields[1], withoutBom(fields[0]), plan->aux, plan->mode == u"strip")) out.standard = true;
        else out.input = fields;
    } else if (fields.size() == 1 || (fields.size() == 2 && numeric(fields[1]))) out.standard = true;
    else { out.input = fields; out.w = 0; out.p = 1; out.has = true; }
    return out;
}
inline S Session::fillWeight(const S& original, const Layout& target, bool codeAdded, const std::optional<S>& validatedWord, const Row* known) {
    if (plan->sortOriginal) return original;
    if (target.has && !target.hasOutput && !target.rimeDefault && target.w == 0 && target.p == 1) {
        const auto first = original.find(u'\t'); const auto second = first == S::npos ? S::npos : original.find(u'\t', first + 1);
        if (second != S::npos && original.find(u'\t', second + 1) == S::npos && numeric(original.substr(second + 1), true)) return original;
    }
    S raw = original; Row row = known ? *known : parse(raw);
    const S word = withoutBom(get(row.fields, target.w));
    if ((!validatedWord || word != *validatedWord) && !validWord(word)) return raw;
    int weight = -1; bool insert = false;
    if (target.hasOutput) {
        if (!target.has && !codeAdded) {
            auto fields = row.fields; while (fields.size() < target.input.size()) fields.emplace_back();
            const int p = std::max(0, target.p); if (static_cast<std::size_t>(p) > fields.size()) throw Failure("Invalid native column plan");
            fields.insert(fields.begin() + p, S()); if (!fields.empty()) fields[0] = withoutBom(fields[0]);
            raw = bom(raw) + join(fields, u"\t"); row = parse(raw);
        }
        const auto it = std::find(target.output.begin(), target.output.end(), S(u"weight"));
        if (it != target.output.end()) weight = static_cast<int>(it - target.output.begin());
    } else if (target.rimeDefault) {
        if (target.standard && !codeAdded) {
            auto fields = row.fields; if (!fields.empty()) fields[0] = word; if (fields.size() < 2) fields.emplace_back();
            if (fields.size() == 2 && numeric(trim(fields[1]))) fields.insert(fields.begin() + 1, S());
            raw = bom(raw) + join(fields, u"\t"); row = parse(raw);
        }
        weight = 2;
    } else {
        if (!target.has && !codeAdded) {
            auto fields = row.fields; const auto p = std::min(fields.size(), static_cast<std::size_t>(std::max(0, target.p)));
            fields.insert(fields.begin() + p, S()); if (!fields.empty()) fields[0] = withoutBom(fields[0]);
            raw = bom(raw) + join(fields, u"\t"); row = parse(raw);
        }
        const S code = get(row.fields, target.p);
        if (!trim(code).empty() && !matches(code, word, plan->aux, plan->mode == u"strip")) return raw;
        for (std::size_t i = 0; i < row.fields.size(); ++i) if (static_cast<int>(i) != target.w && static_cast<int>(i) != target.p && numeric(row.fields[i], true)) return raw;
        weight = std::max(target.w, std::max(0, target.p)) + 1;
        insert = static_cast<std::size_t>(weight) < row.spans.size() && !trim(row.fields[weight]).empty();
    }
    const S fill = plan->weight.empty() ? S(u"120") : plan->weight;
    if (weight >= 0 && static_cast<std::size_t>(weight) < row.spans.size()) {
        const auto span = row.spans[weight];
        if (insert) { ++weights; return raw.substr(0, span.start) + fill + u"\t" + raw.substr(span.start); }
        if (!trim(row.fields[weight]).empty()) return raw;
        ++weights; return raw.substr(0, span.start) + fill + raw.substr(span.end);
    }
    ++weights;
    if (weight >= 0 && static_cast<std::size_t>(weight) == row.fields.size()) {
        const auto end = row.spans.empty() ? raw.size() : row.spans.back().end;
        return raw.substr(0, end) + u"\t" + fill + raw.substr(end);
    }
    auto fields = row.fields; while (weight >= 0 && fields.size() < static_cast<std::size_t>(weight)) fields.emplace_back();
    fields.push_back(fill); if (!fields.empty()) fields[0] = withoutBom(fields[0]); return bom(raw) + join(fields, u"\t");
}
inline S Session::rewriteAux(const S& raw, const Row& row, int w, int p) {
    const S word = withoutBom(get(row.fields, w)); if (word.empty()) return note(u"缺少词语列", raw);
    const S py = get(row.fields, p); if (trim(py).empty()) return note(u"无 code", raw);
    auto ts = tokens(py, plan->aux); Strings replacement; std::size_t replacementSize = 0;
    auto addReplacement = [&](S value) { accountPart(replacementSize, value); replacement.push_back(std::move(value)); };
    if (!allHan(word)) {
        if (!validWord(word) && !digitWord(word, py, plan->aux)) return note(u"混合非汉字", raw);
        const auto mixed = analyze(word, py, plan->aux); if (!mixed) return note(u"混合非汉字", raw);
        Strings cells; for (int ui : mixed->tokenToUnit) if (ui >= 0) cells.push_back(mixed->units[ui].text);
        if (!requireAux(cells)) return note(u"缺辅助码", raw);
        for (std::size_t i = 0; i < mixed->tokens.size(); ++i)
            if (!plan->replaceAux && mixed->tokenToUnit[i] >= 0 && mixed->tokens[i].text.find(plan->aux) != S::npos) return note(u"已有辅助码", raw);
        for (std::size_t i = 0; i < ts.size(); ++i) {
            check(); const int ui = mixed->tokenToUnit[i];
            addReplacement(ui < 0 ? lower(ts[i].text) : ts[i].base + plan->aux + auxValue(mixed->units[ui].text));
        }
    } else {
        const auto chars = characters(word);
        if (ts.empty()) return note(u"拼音列不合法", raw);
        for (const auto& t : ts) if (!valid(t.base)) return note(u"拼音列不合法", raw);
        if (chars.size() != ts.size()) return note(u"字音数量不匹配", raw);
        if (!requireAux(chars)) return note(u"缺辅助码", raw);
        for (const auto& t : ts) if (!plan->replaceAux && t.text.find(plan->aux) != S::npos) return note(u"已有辅助码", raw);
        for (std::size_t i = 0; i < ts.size(); ++i) { check(); addReplacement(ts[i].base + plan->aux + auxValue(chars[i])); }
    }
    S out; std::size_t at = 0;
    for (std::size_t i = 0; i < ts.size(); ++i) { check(); appendBounded(out, py.substr(at, ts[i].start - at)); appendBounded(out, replacement[i]); at = ts[i].end; }
    appendBounded(out, py.substr(at)); ++coded; ++auxAdded; return replaceField(raw, row, p, out);
}
inline S Session::stripAux(const S& raw, const Row& row, int p) {
    if (p < 0 || static_cast<std::size_t>(p) >= row.spans.size()) return raw;
    const auto span = row.spans[p]; const S py = raw.substr(span.start, span.end - span.start); if (trim(py).empty()) return raw;
    S out; std::size_t at = 0;
    for (const auto& token : tokens(py, plan->aux, u"", 2)) { check(); out += py.substr(at, token.start - at) + token.base; at = token.end; }
    out += py.substr(at); if (out == py) return raw; ++auxStripped; return replaceField(raw, row, p, out);
}
inline S Session::replacePinyin(const S& raw, const Row& row, int w, int p, bool addAux, bool replaceAux) {
    if (p < 0 || static_cast<std::size_t>(p) >= row.spans.size()) return raw;
    const S word = withoutBom(get(row.fields, w)); const bool isHan = allHan(word); const Strings chars = isHan ? characters(word) : Strings();
    const auto span = row.spans[p]; const S py = raw.substr(span.start, span.end - span.start);
    const auto mixed = isHan ? std::optional<Mixed>() : analyze(word, py, plan->aux);
    if (!isHan && !mixed) return note(u"字音数量不匹配", raw);
    Strings syllables;
    const auto ts = tokens(py, plan->aux);
    if (!mixed) {
        const auto generated = generateSyllables(word); if (!generated) return note(u"未识别读音", raw); syllables = *generated;
        if (addAux && !requireAux(chars)) return note(u"缺辅助码", raw);
        if (ts.size() != chars.size()) return note(u"字音数量不匹配", raw);
        for (const auto& t : ts) if (!valid(t.base)) return note(u"拼音列不合法", raw);
    } else {
        syllables.resize(mixed->units.size()); Strings cells;
        for (std::size_t ui = 0; ui < mixed->units.size(); ++ui) if (mixed->units[ui].han) {
            const auto generated = generateSyllables(mixed->units[ui].text); if (!generated || generated->empty()) return note(u"未识别读音", raw);
            syllables[ui] = generated->front(); cells.push_back(mixed->units[ui].text);
        }
        if (addAux && !requireAux(cells)) return note(u"缺辅助码", raw);
    }
    S out; std::size_t at = 0; bool changed = false;
    for (std::size_t ti = 0; ti < ts.size(); ++ti) {
        check(); const auto& t = ts[ti]; const int ui = mixed ? mixed->tokenToUnit[ti] : static_cast<int>(ti); S replacement;
        if (ui < 0) replacement = lower(t.text);
        else {
            const S suffix = t.text.substr(t.base.size()); const S character = mixed ? mixed->units[ui].text : chars[ui];
            const S tail = ((!suffix.empty() && replaceAux) || (suffix.empty() && addAux)) ? plan->aux + auxValue(character) : suffix;
            if (syllables[ui] != t.base) changed = true;
            replacement = syllables[ui] + tail;
        }
        appendBounded(out, py.substr(at, t.start - at)); appendBounded(out, replacement); at = t.end;
    }
    appendBounded(out, py.substr(at)); if (out == py) return raw;
    ++coded; if (changed) { ++pyReplaced; ++pyAdded; } if (addAux) ++auxAdded;
    return replaceField(raw, row, p, out);
}
inline S Session::ordinary(const S& raw) {
    ++no; const S trimmed = trim(withoutBom(raw)); if (trimmed.empty() || trimmed.starts_with(u"#")) return raw;
    auto current = plan->layout;
    const bool canReuse = current && !current->standard && current->has;
    Row row = parse(raw); auto& fields = row.fields;
    if (current && current->standard) current = defaultLayout(fields);
    else if (!current && static_cast<std::size_t>(plan->w) < fields.size() && !withoutBom(get(fields, plan->w)).empty()) current = plainLayout(fields);
    if (current && current->hasOutput) while (fields.size() < current->input.size()) fields.emplace_back();
    const int w = current ? current->w : plan->w; const S word = withoutBom(get(fields, w));
    if (word.empty()) return note(u"缺少词语列", raw);
    const bool weightWord = validWord(word); bool wordOK = weightWord;
    if (!wordOK && current && current->has) { const S hint = trim(get(fields, current->p)); if (!hint.empty() && digitWord(word, hint, plan->aux)) wordOK = true; }
    if (!wordOK) return note(u"混合非汉字", raw);
    Layout target; if (current) target = *current; else { target.w = w; target.p = plan->w + 1; }
    const S effective = plan->mode == u"autoAux" && plan->sortOriginal ? S(u"autoOnly") : plan->mode;
    if (current && current->insertAt && current->p >= 0 && current->p < current->w && (effective == u"autoOnly" || effective == u"autoAux"))
        return note(u"拼音列位于词语列之前且占用非拼音值，已保留原行", raw);
    const auto replacedBefore = pyReplaced;
    auto weighted = [&](const S& text, bool added = false) {
        const Row* known = text == raw && canReuse && row.fields.size() == row.spans.size() ? &row : nullptr;
        Layout weightTarget = target; weightTarget.rimeDefault = current && current->standard;
        const S out = fillWeight(text, weightTarget, added, weightWord ? std::optional<S>(word) : std::nullopt, known);
        notePoly(word, out, target, added || pyReplaced > replacedBefore); return out;
    };
    if (current && current->has && !current->insertAt && !trim(get(fields, current->p)).empty()) {
        const int p = current->p;
        if (effective == u"autoOnly") return weighted(plan->replacePinyin ? replacePinyin(raw, row, current->w, p, false, false) : note(u"已有拼音保留", raw));
        if (plan->mode == u"strip") return weighted(stripAux(raw, row, p));
        if (effective == u"autoAux" && plan->replacePinyin) return weighted(replacePinyin(raw, row, current->w, p, true, plan->replaceAux));
        phase = u"body"; return weighted(rewriteAux(raw, row, current->w, p));
    }
    if (plan->mode == u"existing" || plan->mode == u"strip") return weighted(note(u"无 code", raw));
    const bool addAux = effective == u"autoAux"; S py;
    if (allHan(word)) {
        const auto chars = characters(word); const auto syllables = generateSyllables(word);
        if (!syllables) return weighted(note(u"未识别读音", raw));
        if (addAux && !requireAux(chars)) return weighted(note(u"缺辅助码", raw));
        Strings values; std::size_t outputSize = 0; for (std::size_t i = 0; i < syllables->size(); ++i) { check(); S value = (*syllables)[i] + (addAux ? plan->aux + auxValue(chars[i]) : S()); accountPart(outputSize, value, values.empty() ? 0 : 1); values.push_back(std::move(value)); }
        py = join(values, u" ");
    } else { const auto value = generateMixed(word, addAux, u" ", plan->aux); if (!value) return weighted(note(u"未识别读音", raw)); py = *value; }
    Strings out;
    if (current && current->standard) {
        Strings rest(fields.begin() + 1, fields.end());
        if (rest.size() == 1 && numeric(trim(rest[0]))) out = {word, py, rest[0]};
        else if (!rest.empty()) { rest[0] = py; out.push_back(word); out.insert(out.end(), rest.begin(), rest.end()); }
        else out = {word, py};
    } else {
        out = fields;
        if (current && current->has) {
            const int p = current->p; if (p < 0) throw Failure("Native plan lacks code column");
            while (out.size() <= static_cast<std::size_t>(p)) out.emplace_back();
            if (current->insertAt) out.insert(out.begin() + p, py); else out[p] = py;
        } else {
            const int p = current && current->p >= 0 ? current->p : w + 1;
            while (out.size() < static_cast<std::size_t>(p)) out.emplace_back(); out.insert(out.begin() + p, py);
        }
    }
    if (!out.empty()) out[0] = withoutBom(out[0]); ++coded; ++pyAdded; if (addAux) ++auxAdded;
    return weighted(bom(raw) + join(out, u"\t"), true);
}
inline S Session::convert(const S& raw) {
    check(); if (raw.size() > kInputLimit) throw Failure("Line exceeds 256 Ki UTF-16 input budget; input was not truncated");
    S out = plan->special ? special(raw) : ordinary(raw);
    if (!plan->special) {
        if (plan->space && !plan->layout && raw.find(u'\t') == S::npos && out.find(u'\n') == S::npos && out.find(u'\r') == S::npos) {
            const auto fields = splitLiteral(out, u"\t"); bool clean = true;
            for (const auto& f : fields) if (f.empty() || trim(f) != f || f.find(u' ') != S::npos) { clean = false; break; }
            if (clean) out = join(fields, u" ");
        }
        if (zip) { ++outputLines; for (std::size_t i = 0; i < out.size(); ++i) { if ((i & 4095U) == 0) check(); if (out[i] == u'\r') { ++outputLines; if (i + 1 < out.size() && out[i + 1] == u'\n') ++i; } else if (out[i] == u'\n') ++outputLines; } }
    }
    if (out.size() > kOutputLimit) throw Failure("Native line exceeds 2 Mi UTF-16 output budget");
    return out;
}
} // namespace dictsbox_body
