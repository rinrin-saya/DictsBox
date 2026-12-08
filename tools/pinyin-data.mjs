#!/usr/bin/env node
/**
 * Build-time data extraction only. Android never evaluates this bundle.
 * Source: bundled pinyin-pro 3.27.0, Copyright (c) 2022-present zh-lx, MIT.
 * The original assets remain unchanged. No network or npm packages are needed.
 *
 * node tools/pinyin-data.mjs \
 *   --output app/build/generated/pinyin-assets/kotlin_pinyin.tsv \
 *   --golden app/build/generated/pinyin-golden.tsv
 *
 * The optional oracle evaluates ONLY the SHA-pinned, checked-in bundle in an
 * isolated Node VM at build time. It is not a runtime fallback.
 */
import { createHash } from 'node:crypto';
import { readFileSync, mkdirSync, writeFileSync } from 'node:fs';
import { dirname, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { inflateRawSync } from 'node:zlib';
import { Script, createContext } from 'node:vm';

const ROOT = fileURLToPath(new URL('../', import.meta.url));
const BUNDLE_BLOB = '3e99fe6a2420c10d6fa656790952da4e5bcf5d3d';
const WEIGHTS_BLOB = 'b0d4d9fcb2851c805cf2af5efe38b1f101d9c5ec';
const MIT = `Copyright (c) 2022-present zh-lx

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.`;

function assert(condition, message) {
  if (!condition) throw new Error(message);
}
function gitBlob(bytes) {
  return createHash('sha1').update(`blob ${bytes.length}\0`).update(bytes).digest('hex');
}
function checked(path, expected) {
  const bytes = readFileSync(resolve(ROOT, path));
  assert(gitBlob(bytes) === expected, `${path}: source changed; review extraction and parity before updating the pin`);
  return bytes;
}
function literal(source, before, after) {
  const position = source.indexOf(before);
  assert(position >= 0, `Missing pinned dictionary prefix: ${before}`);
  const start = position + before.length;
  const end = source.indexOf(after, start);
  assert(end > start, `Missing pinned dictionary suffix: ${after}`);
  // The minifier unquotes a few ASCII property names (e.g. ye, ta, o).
  // Values in these particular literals are strings/arrays only. This parses
  // data, not executable JavaScript; the complete input has already been pinned.
  const json = source.slice(start, end).replace(/([,{])([A-Za-z_$][A-Za-z0-9_$]*):/g, '$1"$2":');
  return JSON.parse(json);
}
function safeField(value) {
  assert(typeof value === 'string' && !/[\t\r\n]/u.test(value), 'Invalid TSV field');
  return value;
}
function canonical(value) {
  return safeField(value).normalize('NFC').toLowerCase();
}
function write(path, text) {
  const absolute = resolve(ROOT, path);
  mkdirSync(dirname(absolute), { recursive: true });
  writeFileSync(absolute, text, 'utf8');
}
function validSyllable(value) {
  let base = value.normalize('NFD').replace(/[\u0304\u0301\u030c\u0300]/gu, '').normalize('NFC').toLowerCase();
  if (!/^[a-züvê]+[0-5]?$/u.test(base)) return false;
  base = base.replace(/[0-5]$/u, '');
  return /[aeiouüvê]/u.test(base) || /^(m|n|ng|hm|hng)$/u.test(base);
}

const args = process.argv.slice(2);
let output = 'app/build/generated/pinyin-assets/kotlin_pinyin.tsv';
let golden;
for (let i = 0; i < args.length; i++) {
  const flag = args[i];
  assert(flag === '--output' || flag === '--golden', `Unknown argument: ${flag}`);
  assert(i + 1 < args.length, `Missing value for ${flag}`);
  if (flag === '--output') output = args[++i];
  else golden = args[++i];
}
const bundle = checked('app/src/main/assets/pinyin-pro.js', BUNDLE_BLOB).toString('utf8');
const weights = JSON.parse(inflateRawSync(checked('app/src/main/assets/zi_weights.json.deflate', WEIGHTS_BLOB)).toString('utf8'));
const grouped = literal(bundle, 'const c=', ',j=new l;');
const characters = new Map();
for (const [reading, chars] of Object.entries(grouped)) {
  assert(Array.isArray(chars), 'Invalid character group');
  const readings = reading.split(' ').map(canonical);
  for (const character of chars) {
    assert(Array.from(character).length === 1, 'Character dictionary key must be one code point');
    characters.set(character, readings); // matches the bundle's last set() wins
  }
}
assert(characters.size === 21132, `Unexpected character coverage: ${characters.size}`);
const dict2 = literal(bundle, ',O=', ',S=Object.keys(O)');
const dict3 = literal(bundle, ',C=', ',T=Object.keys(C)');
const dict4 = literal(bundle, ',A=', ',F=Object.keys(A)');
const dict5 = literal(bundle, ',E=', ',$=Object.keys(E)');
assert([dict2, dict3, dict4, dict5].map(x => Object.keys(x).length).join(',') === '2152,323,1593,15', 'Phrase dictionary coverage changed');
const numericHeads = literal(bundle, ',m=', ',p=');
const numericTails = literal(bundle, ',p=', ';const w=');
const rules = {
  '零一': 'líng yī', '〇一': 'líng yī', '十一': 'shí yī',
  '一十': 'yī shí', '第一': 'dì yī', '一十一': 'yī shí yī',
};
for (const [head, left] of Object.entries(numericHeads)) {
  for (const [tail, right] of Object.entries(numericTails)) rules[head + tail] = left + ' ' + right;
}
const phrases = new Map();
// Same insertion order and probabilities as the bundle's default normal mode.
// Surname entries are intentionally excluded: DictsBox never enables surname.
for (const dictionary of [dict5, dict4, dict3, dict2, rules]) {
  const probability = dictionary === rules ? 1e-12 : 2e-8;
  for (const [word, reading] of Object.entries(dictionary)) {
    const syllables = reading.split(' ').map(canonical);
    assert(Array.from(word).length === syllables.length, `Phrase length mismatch: ${word}`);
    const previous = phrases.get(word);
    if (!previous || probability >= previous.probability) phrases.set(word, { syllables, probability });
  }
}
const rows = [
  '# KotlinPinyinData\t1',
  `# pinyin-pro 3.27.0 git-blob-sha1=${BUNDLE_BLOB}`,
  `# zi_weights git-blob-sha1=${WEIGHTS_BLOB}; original user-provided data, no separate license declared`,
  ...MIT.split('\n').map(line => '# ' + line),
];
for (const [character, readings] of characters) rows.push(['C', safeField(character), readings.join(' ')].join('\t'));
for (const [word, { syllables, probability }] of phrases) rows.push(['P', safeField(word), syllables.join(' '), probability].join('\t'));
let weightedReadings = 0;
for (const [character, values] of Object.entries(weights)) {
  assert(Array.from(character).length === 1 && values && typeof values === 'object', 'Invalid weight character');
  for (const [reading, weight] of Object.entries(values)) {
    assert(Number.isFinite(Number(weight)), 'Invalid weight');
    rows.push(['Z', safeField(character), canonical(reading), Number(weight)].join('\t'));
    weightedReadings++;
  }
}
write(output, rows.join('\n') + '\n');
console.log(`KotlinPinyin: ${characters.size} characters; ${phrases.size} phrases/rules; ${weightedReadings} weighted readings -> ${output}`);

if (golden) {
  const context = createContext({ console: { error() {} } });
  new Script(bundle, { filename: 'pinned-pinyin-pro-3.27.0.js' }).runInContext(context, { timeout: 10000 });
  const api = context.pinyinPro;
  assert(api && typeof api.pinyin === 'function', 'Pinned bundle did not export pinyin');
  function oracle(word, tone) {
    let result = Array.from(api.pinyin(word, { type: 'array', toneType: tone, v: tone === 'none' }), x => x.toLowerCase());
    if (result.length !== Array.from(word).length || result.some(x => !validSyllable(x))) return null;
    result = result.map((reading, index) => {
      const values = weights[Array.from(word)[index]];
      if (!values || Object.keys(values).length < 2) return reading;
      let best = '', bestWeight = -1;
      for (const [candidate, raw] of Object.entries(values)) {
        const weight = Number(raw) || 0;
        if (weight > bestWeight) { bestWeight = weight; best = candidate; }
      }
      return best ? (tone === 'none' ? api.convert(best, { format: 'toneNone' }).replace(/ü/g, 'v') : best) : reading;
    });
    return result;
  }
  const corpus = new Set([...characters.keys(), ...phrases.keys(), ...Object.keys(weights),
    '', '银行', '重庆', '一模一样', '看一看', '看不看', '不对', '不是', '一段', '一的',
    '了', '了好', '々', '你々', '甲々', '妈妈', '孩子', '女儿', '绿叶', '嗯', '𩾃', '𩾃一',
    '未知龘', 'a', 'A', 'abc', '😀', '123', '𠀀', '中华人民共和国', '重庆银行行长',
  ]);
  // Deterministic overlapping phrases and contexts exercise the default maximum
  // probability tokenizer, not just whole-phrase lookup. No random network data.
  const phraseWords = [...phrases.keys()];
  for (let i = 0; i < phraseWords.length; i++) {
    const word = phraseWords[i];
    corpus.add('一' + word + '不');
    corpus.add(word + phraseWords[(i * 37 + 11) % phraseWords.length]);
    corpus.add(word.slice(0, -1) + '一' + word.slice(-1));
  }
  const expected = ['# KotlinPinyinOracle\t1', `# source=${BUNDLE_BLOB}; data and outputs include original zi overrides`];
  for (const word of corpus) expected.push([safeField(word), JSON.stringify(oracle(word, 'symbol')), JSON.stringify(oracle(word, 'none'))].join('\t'));
  write(golden, expected.join('\n') + '\n');
  console.log(`KotlinPinyin: ${corpus.size} oracle cases in both tone modes -> ${golden}`);
}
