// Reproduce/check ONLY the embedded Unicode tables without a local checkout
// during the original migration. This script was not run on the user's device.
// Usage, in an explicitly authorized build environment:
//   node app/src/main/cpp/generate_unicode.mjs
// No writes: compares generated table declarations to the pinned header.
// Upgrades must be deliberate: use a pinned Node/ICU runtime, record its
// versions, regenerate in an authorized environment and rerun Android parity.
// Original generator: ECMAScript runtime behind GitHub MCP run_code, version
// not exposed. Do not claim this proves Android ICU version equivalence.
import { readFile } from 'node:fs/promises';
import { createHash } from 'node:crypto';

const expectedBlob = '6a89c33ee332573616b02ecf52e16c3b72347c6d';
const header = await readFile(new URL('./dictsbox_unicode.h', import.meta.url));
const blob = createHash('sha1').update('blob ' + header.length + '\0').update(header).digest('hex');
if (blob !== expectedBlob) throw Error('Unicode header changed: review the implementation and update the pinned blob deliberately: ' + blob);
console.log('Generator runtime:', JSON.stringify(process.versions));
const decomp = [], lower = [], compositions = [], marks = [], cased = [], ignored = [];
const cps = value => Array.from(value, c => c.codePointAt(0));
for (let cp = 0; cp <= 0x10ffff; ++cp) {
    if (cp >= 0xd800 && cp <= 0xdfff) continue;
    const s = String.fromCodePoint(cp), n = s.normalize('NFD'), l = s.toLowerCase();
    if (n !== s && !(cp >= 0xac00 && cp <= 0xd7a3)) {
        const a = cps(n); decomp.push([cp, a]);
        if (n.normalize('NFC') === s) {
            const p = cps(a.slice(0, -1).map(x => String.fromCodePoint(x)).join('').normalize('NFC'));
            if (p.length === 1) compositions.push([p[0], a[a.length - 1], cp]);
        }
    }
    if (l !== s) lower.push([cp, cps(l)]);
    if (/\p{Cased}/u.test(s)) cased.push(cp);
    if (/\p{Case_Ignorable}/u.test(s)) ignored.push(cp);
    // U+0345 is maximal (240), U+0334 minimal (1). A ccc=0 mark blocks
    // reordering; every nonzero mark moves ahead of one of these sentinels.
    if (n === s && /\p{M}/u.test(s) && !('a\u0345' + s + '\u0334').normalize('NFD').startsWith('a\u0345')) marks.push(cp);
}
const compare = (a, b) => {
    if (a === b) return 0;
    const ab = String.fromCodePoint(0x61, a, b), ba = String.fromCodePoint(0x61, b, a);
    return ab.normalize('NFD') === ba ? 1 : ba.normalize('NFD') === ab ? -1 : 0;
};
marks.sort(compare);
let rank = 0, previous = null;
const ccc = [];
for (const cp of marks) { if (previous === null || compare(previous, cp) !== 0) ++rank; ccc.push([cp, rank]); previous = cp; }
ccc.sort((a, b) => a[0] - b[0]);
const cm = new Map(ccc), dm = new Map(decomp), pm = new Map(compositions.map(([a, b, c]) => [a * 0x110000 + b, c]));
function nfd(value) {
    const out = [];
    for (const cp of cps(value)) {
        let ds = dm.get(cp);
        if (cp >= 0xac00 && cp <= 0xd7a3) {
            const n = cp - 0xac00;
            ds = [0x1100 + Math.floor(n / 588), 0x1161 + Math.floor(n % 588 / 28)];
            if (n % 28) ds.push(0x11a7 + n % 28);
        }
        for (const c of ds || [cp]) out.push(c);
    }
    for (let begin = 0; begin < out.length;) {
        if (!(cm.get(out[begin]) || 0)) { ++begin; continue; }
        let end = begin + 1;
        while (end < out.length && (cm.get(out[end]) || 0)) ++end;
        const ordered = out.slice(begin, end).sort((a, b) => (cm.get(a) || 0) - (cm.get(b) || 0));
        for (let i = 0; i < ordered.length; ++i) out[begin + i] = ordered[i];
        begin = end;
    }
    return out;
}
function compose(a, b) {
    if (a >= 0x1100 && a < 0x1113 && b >= 0x1161 && b < 0x1176) return 0xac00 + (a - 0x1100) * 588 + (b - 0x1161) * 28;
    if (a >= 0xac00 && a <= 0xd7a3 && (a - 0xac00) % 28 === 0 && b > 0x11a7 && b < 0x11c3) return a + b - 0x11a7;
    return pm.get(a * 0x110000 + b) || 0;
}
function nfc(value) {
    const out = []; let at = -1, last = 0;
    for (const cp of nfd(value)) {
        const cl = cm.get(cp) || 0, combined = at >= 0 && (last === 0 || last < cl) ? compose(out[at], cp) : 0;
        if (combined) out[at] = combined;
        else { if (cl === 0) at = out.length; out.push(cp); last = cl; }
    }
    return out.map(cp => String.fromCodePoint(cp)).join('');
}
let checked = 0;
for (let cp = 0; cp <= 0x10ffff; ++cp) {
    if (cp >= 0xd800 && cp <= 0xdfff) continue;
    const s = String.fromCodePoint(cp); if (nfc(s) !== s.normalize('NFC')) throw Error('NFC scalar ' + cp); ++checked;
}
for (const a of marks) for (const b of marks) {
    const s = String.fromCodePoint(0x61, a, b); if (nfc(s) !== s.normalize('NFC')) throw Error('NFC combining pair ' + a + ',' + b); ++checked;
}
const hex = n => '0x' + n.toString(16);
function mapping(name, data) {
    const flat = [];
    const rows = data.map(([cp, seq]) => { const offset = flat.length; flat.push(...seq); return '{' + hex(cp) + ',' + offset + ',' + seq.length + '}'; });
    return 'inline constexpr char32_t ' + name + 'Data[] = {' + flat.map(hex).join(',') + '};\ninline constexpr Mapping ' + name + '[] = {' + rows.join(',') + '};\n';
}
function ranges(values) {
    const out = [];
    for (const cp of values) { if (out.length && out[out.length - 1][1] + 1 === cp) out[out.length - 1][1] = cp; else out.push([cp, cp]); }
    return out.map(([a, b]) => '{' + hex(a) + ',' + hex(b) + '}').join(',');
}
let declarations = mapping('decompositions', decomp) + mapping('lowercase', lower);
declarations += 'inline constexpr Combining combining[] = {' + ccc.map(([cp, c]) => '{' + hex(cp) + ',' + c + '}').join(',') + '};\n';
compositions.sort((a, b) => a[0] - b[0] || a[1] - b[1]);
declarations += 'inline constexpr Composition compositions[] = {' + compositions.map(a => '{' + a.map(hex).join(',') + '}').join(',') + '};\n';
declarations += 'inline constexpr Range cased[] = {' + ranges(cased) + '};\ninline constexpr Range ignorable[] = {' + ranges(ignored) + '};\n';
const source = header.toString('utf8');
const start = source.indexOf('inline constexpr char32_t decompositionsData[]');
const end = source.indexOf('\ntemplate <class T,', start);
if (start < 0 || end < 0 || source.slice(start, end) !== declarations) throw Error('Runtime Unicode tables differ from pinned data; do not silently regenerate');
console.log(JSON.stringify({checked, decompositions: decomp.length, compositions: compositions.length, combining: ccc.length, rankClasses: rank, lowercase: lower.length, blob}));
