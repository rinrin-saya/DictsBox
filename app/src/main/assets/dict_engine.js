if (typeof String.prototype.matchAll !== 'function') {
  String.prototype.matchAll = function (regex) {
    var source = String(this), out = [], match;
    if (!regex.global) throw new TypeError('matchAll requires a global regexp');
    regex.lastIndex = 0;
    while ((match = regex.exec(source)) !== null) {
      out.push(match);
      if (match[0] === '') regex.lastIndex++;
    }
    return out;
  };
}
if (typeof String.prototype.normalize !== 'function') {
  var __toneMap = {'ā':'a','á':'a','ǎ':'a','à':'a','ē':'e','é':'e','ě':'e','è':'e','ī':'i','í':'i','ǐ':'i','ì':'i','ō':'o','ó':'o','ǒ':'o','ò':'o','ū':'u','ú':'u','ǔ':'u','ù':'u','ǖ':'ü','ǘ':'ü','ǚ':'ü','ǜ':'ü','ń':'n','ň':'n','ǹ':'n','ḿ':'m'};
  String.prototype.normalize = function (form) {
    return String(this).replace(/[āáǎàēéěèīíǐìōóǒòūúǔùǖǘǚǜńňǹḿ]/g, function (c) { return __toneMap[c] || c; });
  };
}

var CRC = (function(){
  var t = new Uint32Array(256);
  for(var i = 0; i < 256; i++){
    var c = i;
    for(var k = 0; k < 8; k++) c = (c & 1) ? (0xEDB88320 ^ (c >>> 1)) : (c >>> 1);
    t[i] = c >>> 0;
  }
  return t;
})();
function crcAdd(crc, bytes){
  for(var i = 0; i < bytes.length; i++) crc = CRC[(crc ^ bytes[i]) & 0xFF] ^ (crc >>> 8);
  return crc >>> 0;
}
var canDef = null;
async function deflateOK(){
  if(canDef !== null) return canDef;
  if(typeof CompressionStream === 'undefined'){ canDef = false; return canDef; }
  try{
    var cs = new CompressionStream('deflate-raw');
    var w = cs.writable.getWriter(), r = cs.readable.getReader();
    var done = (async function(){ await w.write(new Uint8Array([7,8,9])); await w.close(); })();
    while(true){ var o = await r.read(); if(o.done) break; }
    await done; canDef = true;
  }catch(e){ canDef = false; }
  return canDef;
}
function Zip(){
  this.parts = []; this.dir = []; this.off = 0; this.n = 0;
  var d = new Date();
  this.t = ((d.getHours() << 11) | (d.getMinutes() << 5) | (d.getSeconds() >> 1)) & 0xFFFF;
  this.d = (((d.getFullYear() - 1980) << 9) | ((d.getMonth() + 1) << 5) | d.getDate()) & 0xFFFF;
}
Zip.prototype.add = function(name, parts, crc, raw, comp, method){
  if(this.n>=65534 || this.off+comp+name.length*4+100>0xffffffff || raw>0xffffffff || comp>0xffffffff) throw Error('输出超过经典 ZIP 容量');
  var nb = new TextEncoder().encode(name); if(nb.length>65535) throw Error('ZIP 文件名过长');
  var lh = new Uint8Array(30 + nb.length), dv = new DataView(lh.buffer);
  dv.setUint32(0, 0x04034b50, true); dv.setUint16(4, 20, true); dv.setUint16(6, 0x0808, true);
  dv.setUint16(8, method, true); dv.setUint16(10, this.t, true); dv.setUint16(12, this.d, true);
  dv.setUint32(14, 0, true); dv.setUint32(18, 0, true); dv.setUint32(22, 0, true);
  dv.setUint16(26, nb.length, true); dv.setUint16(28, 0, true);
  lh.set(nb, 30);
  var start = this.off;
  this.parts.push(lh); this.off += lh.length;
  for(var i = 0; i < parts.length; i++){ this.parts.push(parts[i]); this.off += parts[i].length; }
  var dd = new Uint8Array(16), dv2 = new DataView(dd.buffer);
  dv2.setUint32(0, 0x08074b50, true); dv2.setUint32(4, crc, true);
  dv2.setUint32(8, comp, true); dv2.setUint32(12, raw, true);
  this.parts.push(dd); this.off += dd.length;
  var cd = new Uint8Array(46 + nb.length), cv = new DataView(cd.buffer);
  cv.setUint32(0, 0x02014b50, true); cv.setUint16(4, 20, true); cv.setUint16(6, 20, true);
  cv.setUint16(8, 0x0808, true); cv.setUint16(10, method, true); cv.setUint16(12, this.t, true);
  cv.setUint16(14, this.d, true); cv.setUint32(16, crc, true); cv.setUint32(20, comp, true);
  cv.setUint32(24, raw, true); cv.setUint16(28, nb.length, true); cv.setUint16(30, 0, true);
  cv.setUint16(32, 0, true); cv.setUint16(34, 0, true); cv.setUint16(36, 0, true);
  cv.setUint32(38, 0, true); cv.setUint32(42, start, true);
  cd.set(nb, 46);
  this.dir.push(cd); this.n++;
};
Zip.prototype.finish = function(){
  var dirSize = 0;
  for(var i = 0; i < this.dir.length; i++) dirSize += this.dir[i].length;
  var dirOff = this.off;
  for(var j = 0; j < this.dir.length; j++) this.parts.push(this.dir[j]);
  var end = new Uint8Array(22), ed = new DataView(end.buffer);
  ed.setUint32(0, 0x06054b50, true); ed.setUint16(4, 0, true); ed.setUint16(6, 0, true);
  ed.setUint16(8, this.n, true); ed.setUint16(10, this.n, true);
  ed.setUint32(12, dirSize, true); ed.setUint32(16, dirOff, true); ed.setUint16(20, 0, true);
  this.parts.push(end);
  var blob = new Blob(this.parts, { type: 'application/zip' });
  this.parts = []; this.dir = [];
  return blob;
};


'use strict';
const $=id=>document.getElementById(id);let tables=new Map(),busy=false;
const supported=n=>/\.(yaml|yml|txt)$/i.test(n);
function mapOf(obj){return new Map(Object.entries(obj));}
async function init(){const raw=Uint8Array.from(atob($('auxTables').textContent.trim()),c=>c.charCodeAt(0));const text=await new Response(new Blob([raw]).stream().pipeThrough(new DecompressionStream('deflate-raw'))).text();const data=JSON.parse(text);for(const [id,obj] of Object.entries(data))tables.set(id,mapOf(obj));}
const ready=Promise.resolve();
function getOpt(){const w=$('wordCol').value,p=$('pyCol').value,s=$('auxSep').value;if(!/^[1-9]\d*$/.test(w)||!/^[1-9]\d*$/.test(p)||!Number.isSafeInteger(+w)||!Number.isSafeInteger(+p)||w===p)throw Error('列号须为不同的正整数');if(!s||/[\s'’a-zA-Z0-9ü\u0300-\u036f]/u.test(s))throw Error('辅助码分隔符请使用非字母数字、非空白、非撇号符号');const auxType=$('auxType').value;return{mode:$('mode').value,toneType:$('toneType').value,w:+w-1,p:+p-1,sep:$('sep').value,encoding:$('enc').value,replace:$('replace').checked,aux:s,auxType,table:tables.get(auxType)}}
// 独立核对器：小鹤声韵键位参考 https://github.com/rime/rime-double-pinyin/blob/master/double_pinyin_flypy.schema.yaml
// 不复用只验全拼形态的 analyzeMixedCode；不按权重猜读音，也不改写命中的编码。
var __flypyCodeCache=new Map(),__flypyReadingCache=new Map();
function __flypySyllable(reading){
 const n=String(reading).normalize('NFD').replace(/[̄́̌̀]/g,'').normalize('NFC').toLowerCase().replace(/[0-5]$/,'').replace(/ü/g,'v');
 const zero={a:['aa'],o:['oo'],e:['ee'],ai:['ai','ad'],ei:['ei','ew'],ao:['ao','ac'],ou:['ou','oz'],an:['an','aj'],en:['en','ef'],ang:['ah'],eng:['eg'],er:['er'],ong:['os'],hm:['hm'],ng:['ng']};
 if(Object.prototype.hasOwnProperty.call(zero,n))return zero[n];
 const m=n.match(/^(zh|ch|sh|[bpmfdtnlgkhjqxzcsrwy])/);if(!m)return [];
 const initial=m[0],final=n.slice(initial.length),keys={a:'a',o:'o',e:'e',i:'i',u:'u',v:'v',ai:'d',ei:'w',ao:'c',ou:'z',an:'j',en:'f',ang:'h',eng:'g',ong:'s',ia:'x',ie:'p',iao:'n',iu:'q',ian:'m',in:'b',iang:'l',ing:'k',iong:'s',ua:'x',uo:'o',uai:'k',ui:'v',uan:'r',un:'y',uang:'l',ue:'t',ve:'t'};
 if(!Object.prototype.hasOwnProperty.call(keys,final))return [];
 const first=initial==='zh'?'v':initial==='ch'?'i':initial==='sh'?'u':initial,codes=[first+keys[final]];
 // 小鹤/Rime 同时接受 ju/jv、qu/qv、xu/xv、yu/yv。
 if(/^[jqxy]$/.test(initial)&&final==='u')codes.push(first+'v');
 return codes;
}
function __flypyReadingCandidates(character){
 const cached=__flypyReadingCache.get(character);if(cached!==undefined)return cached;
 const readings=Object.keys(__ziWeights[character]||{});
 const all=pinyinPro.polyphonic(character,{type:'array',toneType:'none',v:true});
 if(Array.isArray(all)&&Array.isArray(all[0]))readings.push(...all[0]);
 if(__flypyReadingCache.size<4096)__flypyReadingCache.set(character,readings);
 return readings;
}
function __flypyCodes(character){
 const cached=__flypyCodeCache.get(character);if(cached!==undefined)return cached;
 const readings=__flypyReadingCandidates(character),codes=[...new Set(readings.flatMap(__flypySyllable))];
 if(__flypyCodeCache.size<4096)__flypyCodeCache.set(character,codes);
 return codes;
}

// 新生成的小鹤编码只保留汉字编码及 ASCII 字母/数字；已有编码不改写。
function __flypyLiteral(text){
 return String(text).replace(/[\t-\r \u00a0\u1680\u2000-\u200a\u2028\u2029\u202f\u205f\u3000\ufeff]/g,'').replace(/[０-９]/g,ch=>String.fromCharCode(ch.charCodeAt(0)-0xFEE0)).replace(/[^A-Za-z0-9]/g,'').replace(/[A-Z]/g,ch=>ch.toLowerCase());
}
// 返回 match / mismatch / ambiguous / unsupported；后两种不能当作未匹配而回退改写。
function __alignFlypyCode(word,code){
 const units=segmentWord(word);
 if(!units.length||!units.some(unit=>unit.han)||!code)return 'mismatch';
 if(units.length>256||word.length>16384||code.length>16384)return 'unsupported';
 let work=0;
 function matchLayout(compact){
  let positions=new Map([[0,1]]);
  for(let ui=0;ui<units.length;ui++){
   const unit=units[ui],candidates=unit.han?__flypyCodes(unit.text):[compact?__flypyLiteral(unit.text):unit.text],next=new Map();
   if(!candidates.length)return 'unsupported';
   for(const [offset,ways] of positions){
    const ends=new Set();
    for(const candidate of candidates){
     if(++work>65536)return 'unsupported';
     if(!candidate&&!unit.han){ends.add(offset);continue;}
     if(!code.startsWith(candidate,offset))continue;
     ends.add(offset+candidate.length);
    }
    for(const end of ends)next.set(end,Math.min(2,(next.get(end)||0)+ways));
   }
   if(!next.size)return 'mismatch';positions=next;
  }
  const count=positions.get(code.length)||0;
  return count===1?'match':count>1?'ambiguous':'mismatch';
 }
 const results=[matchLayout(false)];
 if(units.some(unit=>!unit.han&&__flypyLiteral(unit.text)!==unit.text))results.push(matchLayout(true));
 if(results.includes('unsupported'))return 'unsupported';
 if(results.includes('ambiguous'))return 'ambiguous';
 return results.includes('match')?'match':'mismatch';
}
function generateFlypyCodeData(word){
 const units=segmentWord(word);
 if(!units.length||!units.some(unit=>unit.han))return null;
 if(units.length>256||word.length>16384)return null;
 let output='';const selectedReadings=new Array(units.length).fill(''),codesByUnit=new Array(units.length).fill('');
 for(let i=0;i<units.length;i++){
  const unit=units[i];
  if(unit.han){
   const candidates=__flypyCodes(unit.text);
   if(!candidates.length)return null;
   const code=candidates[0];output+=code;codesByUnit[i]=code;
   const readings=__flypyReadingCandidates(unit.text);
   selectedReadings[i]=readings.find(reading=>__flypySyllable(reading).includes(code))||'';
  }else{
   output+=__flypyLiteral(unit.text);
  }
 }
 return output?{code:output,units:units,selectedReadings:selectedReadings,codesByUnit:codesByUnit}:null;
}
function generateFlypyCode(word){
 const data=generateFlypyCodeData(word);
 return data?data.code:null;
}

function state(opt){return{opt:{...opt},phase:'start',header:[],no:0,coded:0,counts:{},samples:[],missing:new Set(),polyphonic:0,polyphonicSamples:[],polyphonicDetails:[],auxStripped:0,sortOriginal:false}}
function note(st,why,raw){st.counts[why]=(st.counts[why]||0)+1;if(st.samples.length<60)st.samples.push('第 '+st.no+' 行 '+why+'：'+raw.slice(0,180));return raw}
function headerColumns(st){const h=st.header;let found=false,a=null;
 for(let i=0;i<h.length;i++){const m=h[i].match(/^columns\s*:\s*(.*?)\s*$/);if(!m)continue;if(found)throw Error('重复 columns 声明');found=true;let v=m[1].replace(/\s+#.*$/,'').trim();if(v.startsWith('[')&&v.endsWith(']'))a=v.slice(1,-1).split(',').map(x=>x.trim());else if(!v){a=[];let j=i+1;for(;j<h.length;j++){if(/^\s*(#.*)?$/.test(h[j]))continue;let b=h[j].match(/^\s*-\s+([^#]*?)(?:\s+#.*)?$/);if(b){a.push(b[1].trim());continue}break}}else throw Error('未知 columns 声明');a=a.map(x=>x.replace(/^(['"])(.*?)\1$/,'$2'));if(a.some(x=>!/^[A-Za-z_][A-Za-z0-9_.-]*$/.test(x))||new Set(a).size!==a.length)throw Error('无效或重复 columns：'+a.join(', '));if(!a.includes('text')||!a.includes('code'))throw Error('columns 缺少 text 或 code');st.opt.w=a.indexOf('text');st.opt.p=a.indexOf('code');}
}
// 只做基本拼音形态校验，不声称识别所有双拼或形码。
// Bound pure validation caches; raw syllable keys preserve the existing Unicode rules.
var __validSyllableCache=new Map(),__strictSyllableCache=new Map();
const __SYLLABLE_CACHE_LIMIT=4096,__SYLLABLE_CACHE_KEY_MAX=64;
function validSyllable(s){
 const cached=__validSyllableCache.get(s);if(cached!==undefined)return cached;
 let n=s.normalize('NFD').replace(/[̄́̌̀]/g,'').normalize('NFC').toLowerCase(),result=false;
 if(/^[a-züvê]+[0-5]?$/.test(n)){n=n.replace(/[0-5]$/,'');result=/[aeiouüvê]/.test(n)||/^(m|n|ng|hm|hng)$/.test(n)}
 if(s.length<=__SYLLABLE_CACHE_KEY_MAX&&__validSyllableCache.size<__SYLLABLE_CACHE_LIMIT)__validSyllableCache.set(s,result);
 return result;
}
function __matchesStandardSyllable(base){
 const cached=__strictSyllableCache.get(base);if(cached!==undefined)return cached;
 let result=false;
 if(validSyllable(base)){
  const n=base.normalize('NFD').replace(/[̄́̌̀]/g,'').normalize('NFC').toLowerCase().replace(/[0-5]$/,'').replace(/ü/g,'v');
  result=/^(?:(?:zh|ch|sh|[bpmfdtnlgkhjqxzcsrwy])?(?:a|o|e|ê|ai|ei|ao|ou|an|en|ang|eng|ong|i|ia|ie|iao|iu|ian|in|iang|ing|iong|u|ua|uo|ue|uai|ui|uan|un|uang|ueng|v|ve|van|vn|er)|m|n|ng|hm|hng)$/.test(n);
 }
 if(base.length<=__SYLLABLE_CACHE_KEY_MAX&&__strictSyllableCache.size<__SYLLABLE_CACHE_LIMIT)__strictSyllableCache.set(base,result);
 return result;
}
// 辅助码允许一字多码（如 momo / kirakira 的兼容码）：逗号分隔的多个两字母码。
function validAux(code){return typeof code==='string'&&/^[a-z]{2}(?:,[a-z]{2})*$/i.test(code)}
// 自动识别只接受完整音节，避免把 extra、note 等备注当作拼音列。
function matchesCode(code,word,opt,allowApostrophe=false){
 const chars=Array.from(word),text=code.trim();
 if(!chars.length)return false;
 if(chars.every(c=>isHan(c))){
  const tokens=allowApostrophe?text.split(/[\s'’‘]+/).filter(Boolean):text.split(/ +/).filter(Boolean);
  return tokens.length===chars.length&&tokens.every(token=>__matchesStandardSyllable(token.split(opt.aux)[0]));
 }
 // 中英混排词条：只有汉字部分需要是完整音节，英文/数字段按字面保留。
 if(!isValidWord(word))return false;
 return !!analyzeMixedCode(word,text,opt);
}
function parseRow(raw,opt,w,codeColumns){
 let spans=[];
 // 生成文件始终用 Tab 分列；在空白模式中也优先保留这些明确边界与空字段。
 if((opt.inputSep||'tab')==='tab'||raw.includes('\t')){
  let start=0;for(let i=0;i<=raw.length;i++)if(i===raw.length||raw[i]==='\t'){spans.push([start,i]);start=i+1}
 }else{
  for(const m of raw.matchAll(/\S+/g))spans.push([m.index,m.index+m[0].length]);
  const candidates=new Map(),field=i=>spans[i]?raw.slice(...spans[i]).replace(/^\uFEFF/,''):'';
  function add(p,end,word){
   if(end>spans.length||!spans[p]||!spans[end-1]||!matchesCode(raw.slice(spans[p][0],spans[end-1][1]),word,opt,opt.mode==='strip'))return;
   const grouped=[...spans.slice(0,p),[spans[p][0],spans[end-1][1]],...spans.slice(end)];candidates.set(JSON.stringify(grouped),grouped);
  }
  for(const p of new Set(codeColumns)){
   if(p===w||p<0||p>=spans.length)continue;
   if(p>w){
    const word=field(w),count=Array.from(word).length;let n=0;
    for(let end=p;end<spans.length;end++){
     n+=field(end).split(opt.mode==='strip'?/[\s'’‘]+/:/ +/).filter(Boolean).length;
     if(n===count){add(p,end+1,word);break}if(n>count)break;
    }
   }else{
    // code 在 text 前时，音节合并后才得到逻辑词语列。
    for(let actual=w;actual<spans.length;actual++)add(p,p+actual-w+1,field(actual));
   }
  }
  if(candidates.size>1)return{ambiguous:true};
  if(candidates.size===1)spans=candidates.values().next().value;
 }
 return{spans,fields:spans.map(([a,b])=>raw.slice(a,b))};
}
// Internal Tab columns are independent of the final output format.
function outSep(st,raw=''){return String.fromCharCode(9)}
function plainLayout(fields,opt){
 const word=(fields[opt.w]||'').replace(/^\uFEFF/,'');
 if(!word||opt.w<0||opt.w>=fields.length||opt.p===opt.w)return null;
 const p=opt.p;if(!Number.isInteger(p)||p<0)return null;
 const existing=p<fields.length?(fields[p]||''):'';
 // 用户显式指定的拼音列优先。若该列已有非拼音内容（如权重），在它前面插入空列，不能覆盖原值。
 if(existing.trim()!==''&&!matchesCode(existing,word,opt,opt.mode==='strip'))return{input:fields,w:opt.w,p,has:true,insertAt:true};
 return{input:fields,w:opt.w,p,has:true,insertAt:false};
}
function legacyConvertLine(raw,st,parsed=null){st.no++;const t=raw.replace(/^\uFEFF/,'').trim();if(st.phase==='start'){if(!t||t.startsWith('#'))return raw;if(t==='---'||/^%YAML\b/.test(t)){st.phase='header';return raw}st.phase='body'}if(st.phase==='header'){if(/^\.\.\.(?:\s+#.*)?$/.test(t)){headerColumns(st);st.phase='body';st.header=[]}else{st.header.push(raw);if(st.header.length>100000)throw Error('header 超过 100000 行且未闭合')}return raw}if(!t||t.startsWith('#'))return raw;
 const o=st.opt,row=parsed||parseRow(raw,o,o.w,[o.p]);if(row.ambiguous)return note(st,'拼音列有歧义，请改用 Tab 分列',raw);const spans=row.spans;
 const field=i=>spans[i]?raw.slice(...spans[i]):'';const word=field(o.w).replace(/^\uFEFF/,'');if(!word)return note(st,'缺少词语列',raw);const py=field(o.p);if(!py.trim())return note(st,'无 code',raw);
 if(!Array.from(word).every(c=>isHan(c))){
  if(!isValidWord(word)&&!isDigitWord(word,py,o))return note(st,'混合非汉字',raw);
  const mixed=analyzeMixedCode(word,py,o);if(!mixed)return note(st,'混合非汉字',raw);
  const cells=[];for(let j=0;j<mixed.tokenToUnit.length;j++){const u=mixed.tokenToUnit[j];if(u>=0)cells.push(mixed.units[u].text)}
  const missing=cells.filter(c=>!st.opt.table.has(c)||!validAux(st.opt.table.get(c)));if(missing.length){missing.forEach(c=>st.missing.add(c));return note(st,'缺辅助码',raw)}
  if(!o.replace&&mixed.tokens.some((tk,j)=>mixed.tokenToUnit[j]>=0&&tk.text.includes(o.aux)))return note(st,'已有辅助码',raw);
  let k=0;const out=py.replace(/[^ ]+/g,tk=>{const u=mixed.tokenToUnit[k++];return u<0?tk.toLowerCase():tk.split(o.aux)[0]+o.aux+st.opt.table.get(mixed.units[u].text)});
  st.coded++;st.auxAdded=(st.auxAdded||0)+1;const [a,b]=spans[o.p];return raw.slice(0,a)+out+raw.slice(b)
 }
 const tokens=py.match(/[^ ]+/g)||[],bases=tokens.map(x=>x.split(o.aux)[0]);if(!tokens.length||bases.some(x=>!validSyllable(x)))return note(st,'拼音列不合法',raw);const chars=Array.from(word);if(chars.length!==tokens.length)return note(st,'字音数量不匹配',raw);let missing=chars.filter(c=>!st.opt.table.has(c)||!validAux(st.opt.table.get(c)));if(missing.length){missing.forEach(c=>st.missing.add(c));return note(st,'缺辅助码',raw)}if(!o.replace&&tokens.some(x=>x.includes(o.aux)))return note(st,'已有辅助码',raw);let i=0;const out=py.replace(/[^ ]+/g,()=>bases[i]+o.aux+st.opt.table.get(chars[i++]));st.coded++;st.auxAdded=(st.auxAdded||0)+1;const [a,b]=spans[o.p];return raw.slice(0,a)+out+raw.slice(b)
}
function stripAuxFromRow(raw,st,row,p){
 const spans=row.spans;if(!spans||!spans[p])return raw;
 const [a,b]=spans[p];const py=raw.slice(a,b);
 if(!py.trim())return raw;
 const out=py.replace(/[^\s'’‘]+/g,token=>token.split(st.opt.aux)[0]);
 if(out===py)return raw;
 st.auxStripped=(st.auxStripped||0)+1;
 return raw.slice(0,a)+out+raw.slice(b);
}
function autoMode(st){return st.opt.mode==='autoAux'||st.opt.mode==='autoOnly'}
function headerSortOriginal(h){
 for(let i=0;i<h.length;i++){
  const m=h[i].match(/^sort\s*:\s*(.*?)\s*$/);if(!m)continue;
  let v=m[1].replace(/\s+#.*$/,'').trim().replace(/^(['"])(.*?)\1$/,'$2');
  return v.toLowerCase()==='original';
 }
 return false;
}
function autoHeader(st){
 const h=st.autoLines.map(x=>x.raw),hits=[];
 st.sortOriginal=headerSortOriginal(h);
 for(let i=0;i<h.length;i++)if(/^columns\s*:/.test(h[i]))hits.push(i);
 if(h.some(x=>/^\s+columns\s*:/.test(x)))throw Error('不支持嵌套 columns 声明');
 if(hits.length>1)throw Error('重复 columns 声明');
 if(!hits.length){st.layout={standard:true}}
 else{
  const at=hits[0];let val=h[at].replace(/^columns\s*:\s*/,'').replace(/\s+#.*$/,'').trim(),a=[],end=at+1,block=false;
  if(/^\[.*\]$/.test(val))a=val.slice(1,-1).split(',').map(x=>x.trim());
  else if(!val){block=true;for(;end<h.length;end++){if(/^\s*(#.*)?$/.test(h[end]))continue;let m=h[end].match(/^\s*-\s+([^#]*?)(?:\s+#.*)?$/);if(!m)break;a.push(m[1].trim())}}
  else throw Error('复杂 columns 声明不支持');
  a=a.map(x=>x.replace(/^(['"])(.*?)\1$/,'$2'));
  if(!a.length||a.some(x=>!/^[A-Za-z_][A-Za-z0-9_.-]*$/.test(x))||new Set(a).size!==a.length||!a.includes('text'))throw Error('columns 含无效、重复列或缺少 text');
  const input=a.slice(),has=a.includes('code');
  if(!has)a.push('code');if(!a.includes('weight')&&!st.sortOriginal)a.push('weight');
  st.layout={input,output:a,w:input.indexOf('text'),p:has?input.indexOf('code'):input.length,has};
  const added=a.slice(input.length);
  if(added.length){
   if(block){const indent=h.slice(at+1,end).find(x=>/^\s*-/.test(x))?.match(/^\s*/)[0]||'';h.splice(end,0,...added.map(x=>indent+'- '+x))}
   else h[at]='columns: ['+a.join(', ')+']';
  }
 }
 const fallback=st.autoLines.find(x=>x.delimiter)?.delimiter||'\n',delimiters=new Map();
 for(const row of st.autoLines){const q=delimiters.get(row.raw)||[];q.push(row.delimiter||fallback);delimiters.set(row.raw,q)}
 st.autoLines=h.map(raw=>{const q=delimiters.get(raw);return{raw,delimiter:q&&q.length?q.shift():fallback}});
 return h;
}
function defaultRimeLayout(fields,no,opt){
 const isWeight=v=>/^\d+(?:\.\d+)?$/.test(v);
 // 未声明 columns 时默认 text/code/weight；用户显式改了词语列/拼音列时按显式列处理，
 // 仍保留原有权重列，不能把权重当成拼音覆盖。
 if(opt&&(opt.w!==0||opt.p!==1)){
  const w=opt.w,p=opt.p;
  if(Number.isInteger(w)&&w>=0&&w<fields.length&&Number.isInteger(p)&&p>=0&&p!==w){
   const word=(fields[w]||'').replace(/^\uFEFF/,'');
   if(word){
    const existing=p<fields.length?(fields[p]||''):'';
    const insertAt=existing.trim()!==''&&!matchesCode(existing,word,opt);
    return{input:fields,w,p,has:true,insertAt};
   }
  }
 }
 if(fields.length>3){
  const word=(fields[0]||'').replace(/^\uFEFF/,''),code=(fields[1]||'').trim();
  const codeOK=code===''||matchesCode(fields[1]||'',word,opt,opt.mode==='strip');
  // 权重允许非数字占位（如部分 pro 词库的 6N/45N），原样保留，不能因此中断整本词库。
  if(codeOK)return{standard:true,w:0,p:1,has:true,preserveExtra:true};
  // Bad code is diagnosed per row below, irrespective of trailing columns.
  return{input:fields,w:0,p:1,has:true,preserveExtra:true};
 }
 if(fields.length===1||(fields.length===2&&isWeight(fields[1])))return{standard:true,w:0,weightAt:fields.length===2?1:null};
 // 默认第三列作为 weight；非数字占位保留原值，不阻断处理。
 return{input:fields,w:0,p:1,has:true};
}
var __ziWeights={},__ziMetadata=new Map();
function __setPinyinWeights(json){__ziWeights=JSON.parse(json);__ziMetadata.clear();__flypyCodeCache.clear();__flypyReadingCache.clear();__canonicalReadingCache.clear();}
function __ziInfo(ch){
 var cached=__ziMetadata.get(ch);if(cached!==undefined)return cached;
 var m=__ziWeights[ch],poly=!!m&&Object.keys(m).length>=2,best='',bestWeight=-1;
 if(m)for(var k in m){var w=Number(m[k])||0;if(w>bestWeight){bestWeight=w;best=k}}
 cached={poly:poly,best:best};
 if(__ziMetadata.size<8192)__ziMetadata.set(ch,cached);
 return cached;
}
function isPolyphonicChar(ch){return __ziInfo(ch).poly;}
function bestZiReading(ch){return __ziInfo(ch).best;}
function applyZiReadings(word,syllables,toneType){
 const chars=Array.from(word);if(chars.length!==syllables.length)return syllables;
 return syllables.map(function(s,i){
  const ch=chars[i];if(!isPolyphonicChar(ch))return s;
  const best=bestZiReading(ch);if(!best)return s;
  return toneType==='none'?pinyinPro.convert(best,{format:'toneNone'}).replace(/ü/g,'v'):best;
 });
}
function generateSyllables(word,st){
 const toneType=st.opt.toneType||'symbol';const po={type:'array',toneType};if(toneType==='none')po.v=true;
 let syll=pinyinPro.pinyin(word,po).map(x=>toneType==='num'?x.toLowerCase().replace(/ü/g,'v'):x.toLowerCase());
 if(syll.length!==Array.from(word).length||syll.some(x=>!validSyllable(x)))return null;
 const readings=applyZiReadings(word,syll,toneType);
 return st.opt.specialFormat?readings.map(reading=>reading.toLowerCase()):readings;
}
function generateMixedCode(word,st,addAux,tokenSeparator=" "){
 const o=st.opt,units=segmentPinyinWord(word),parts=[];
 for(let i=0;i<units.length;i++){
  const u=units[i];
  if(u.han){
   const one=generateSyllables(u.text,st);if(!one||!one[0])return null;
   let part=one[0];
   if(addAux){if(!o.table.has(u.text)||!validAux(o.table.get(u.text))){st.missing.add(u.text);return null}part+=o.aux+o.table.get(u.text)}
   parts.push(part);
  }else{
   const literal=u.text.replace(/[０-９]/g,ch=>String.fromCharCode(ch.charCodeAt(0)-0xFEE0)).replace(/[A-Z]/g,ch=>ch.toLowerCase());
   if(literal)parts.push(literal);
  }
 }
 return parts.join(tokenSeparator);
}
function finishSpecialFields(fields,fmt,codeAdded=false){
 const weight=String(fmt.weight||'').trim();
 // Only rows whose missing code was generated in this pass may receive a weight.
 if(codeAdded&&weight&&/^[1-9]\d*$/.test(weight)){
  let at=2;while(at===Number(fmt.wordColumn)-1||at===Number(fmt.codeColumn)-1)at++;
  while(fields.length<=at)fields.push('');
  const existing=fields[at].trim();
  if(existing==='')fields[at]=weight;
  else if(!/^\d+(?:\.\d+)?(?:\s+#.*)?$/.test(existing))fields.push(weight);
 }
 return fields.join(String.fromCharCode(9));
}
// 例句识别只读取字段，复用特殊格式的音节/辅助码匹配，不启动或改写处理状态。
function __detectSpecialFormatColumns(example,tokenSeparator,auxiliarySeparator,alignFlypy=false){
 const none='null';
 if(typeof example!=='string'||example.length>4096||(!alignFlypy&&(
  !tokenSeparator||tokenSeparator.length>16||/[\t\r\n]/.test(tokenSeparator)||
  auxiliarySeparator.length>16||/[\t\r\n]/.test(auxiliarySeparator)
 )))return none;
 const lines=example.replace(/\r\n?/g,'\n').split('\n').filter(line=>line.trim()!=='');
 if(lines.length!==1||lines[0].replace(/^\uFEFF/,'').trimStart().startsWith('#'))return none;
 // 手机键盘不便输入 Tab，同时接受明确写出的反斜杠 t；不按空格拆列。
 const fields=lines[0].replace(/\\t/g,'\t').split('\t');
 if(fields.length<2||fields.length>128)return none;
 const words=[];
 for(let w=0;w<fields.length;w++){
  const word=fields[w].replace(/^\uFEFF/,'');
  if(Array.from(word).some(isHan)&&isValidWord(word))words.push({w,word});
 }
 const matches=[];
 for(const candidate of words){
  for(let p=0;p<fields.length;p++){
   if(p===candidate.w||!fields[p].trim())continue;
   const alignment=alignFlypy?__alignFlypyCode(candidate.word,fields[p]):'mismatch';
   if(alignFlypy?alignment==='match':analyzeMixedCode(candidate.word,fields[p],{aux:auxiliarySeparator},tokenSeparator)){
    matches.push([candidate.w+1,p+1]);
    if(matches.length>1)return none;
   }
  }
 }
 if(matches.length===1)return JSON.stringify(matches[0]);
 // 缺拼音时仅接受唯一显式空列；其他非数值内容可能是未匹配的编码，不能猜测。
 if(words.length!==1)return none;
 const empty=[];
 for(let p=0;p<fields.length;p++){
  if(p===words[0].w)continue;
  if(fields[p].trim()==='')empty.push(p);
  else if(!/^\d+(?:\.\d+)?$/.test(fields[p].trim()))return none;
 }
 return empty.length===1?JSON.stringify([words[0].w+1,empty[0]+1]):none;
}

function __formatSpecialReading(reading,toneType){
 const value=toneType==='none'
  ?pinyinPro.convert(reading,{format:'toneNone'}).toLowerCase().replace(/ü/g,'v')
  :pinyinPro.convert(reading,{format:'numToSymbol'}).toLowerCase();
 return value;
}
function noteSpecialPolyphonic(st,word,code,fmt){
 const units=segmentPinyinWord(word);
 if(units.length<2||!units.some(unit=>unit.han&&isPolyphonicChar(unit.text)))return;
 const tokenSeparator=String(fmt.pinyinSeparator||''),auxiliarySeparator=String(fmt.auxiliarySeparator||'');
 const mixed=analyzeMixedCode(word,code,{...st.opt,aux:auxiliarySeparator},tokenSeparator);
 if(!mixed)return;
 const hits=units.filter(unit=>unit.han&&isPolyphonicChar(unit.text)).map(unit=>unit.text);
 const unique=[...new Set(hits)],readings=[];
 for(let ui=0;ui<mixed.units.length;ui++){
  const unit=mixed.units[ui];if(!unit.han||!isPolyphonicChar(unit.text))continue;
  const ti=mixed.tokenToUnit.indexOf(ui);if(ti<0||!mixed.tokens[ti])continue;
  const used=mixed.tokens[ti].base,all=Object.keys(__ziWeights[unit.text]||{}),symbol=canonicalReading(used);
  let excluded=symbol;
  if(used){const best=bestZiReading(unit.text);if(pinyinPro.convert(best,{format:'toneNone'}).replace(/ü/g,'v')===used.toLowerCase().replace(/ü/g,'v'))excluded=canonicalReading(best)}
  const others=[],replacementValues={},unavailableOthers=[];
  if(used)replacementValues[used]=used;
  for(const candidate of all){
   if(canonicalReading(candidate)===excluded)continue;
   const written=__formatSpecialReading(candidate,st.opt.toneType);
   if(!written||written===used){unavailableOthers.push(candidate);continue}
   others.push(candidate);replacementValues[candidate]=written;
  }
  readings.push({character:unit.text,index:ti,used:used,others:others,toneUnspecified:false,replacementValues:replacementValues,unavailableOthers:unavailableOthers});
 }
 if(!readings.length)return;
 st.polyphonic=(st.polyphonic||0)+1;
 st.polyphonicSamples.push('第 '+st.no+' 行 多音字：'+word+'（'+unique.join('、')+'）');
 st.polyphonicDetails.push({line:st.no,word:word,characters:unique,pinyin:mixed.tokens.map(token=>token.base).join(' '),readings:readings});
}
function noteSpecialFlypy(st,word,data){
 if(!data)return;
 const units=data.units,hits=[],readings=[],display=[];
 let hanIndex=0;
 for(let ui=0;ui<units.length;ui++){
  const unit=units[ui];if(!unit.han)continue;
  const usedCode=data.codesByUnit[ui]||'';
  const others=__flypyCodes(unit.text).filter(code=>code!==usedCode);
  if(usedCode&&others.length){
   const replacementValues={};
   for(const code of [usedCode,...others])replacementValues[code]=code;
   hits.push(unit.text);
   readings.push({character:unit.text,index:hanIndex,used:usedCode,others:others,toneUnspecified:false,replacementValues:replacementValues,unavailableOthers:[]});
  }
  display.push(usedCode);hanIndex++;
 }
 if(!readings.length)return;
 const unique=[...new Set(hits)];
 st.polyphonic=(st.polyphonic||0)+1;
 st.polyphonicSamples.push('第 '+st.no+' 行 小鹤双拼：'+word+'（'+unique.join('、')+'）');
 st.polyphonicDetails.push({line:st.no,word:word,characters:unique,pinyin:display.join(' '),readings:readings});
}
function specialConvertLine(raw,st){
 st.no++;
 const fmt=st.opt.specialFormat,t=raw.replace(/^\uFEFF/,'').trim();
 if(!fmt)throw Error('特殊词库格式未配置');
 if(st.specialPhase==='header'){if(/^\.\.\.(?:\s+#.*)?$/.test(t))st.specialPhase='body';return raw}
 if(!st.specialPhase){if(!t||t.startsWith('#'))return raw;if(t==='---'||/^%YAML\b/.test(t)){st.specialPhase='header';return raw}st.specialPhase='body'}
 if(!t||t.startsWith('#'))return raw;
 const alignFlypy=fmt.alignFlypy===true,fieldSeparator=String.fromCharCode(9);
 // 小鹤对齐及未配置辅助码分隔符的格式保持原有仅拼音处理。
 const tokenSeparator=alignFlypy?'':String(fmt.pinyinSeparator||'');
 const auxiliarySeparator=alignFlypy?'':String(fmt.auxiliarySeparator||'');
 const w=st.opt.w,p=st.opt.p;
 if(!fieldSeparator||(!alignFlypy&&!tokenSeparator))throw Error('特殊词库列分隔符和音节分隔符不能为空');
 if(!Number.isInteger(w)||!Number.isInteger(p)||w<0||p<0||w>=128||p>=128||w===p)throw Error('特殊词库词语列和编码列须为不同的 1–128 正整数');
 const fields=raw.split(fieldSeparator),word=(fields[w]||'').replace(/^\uFEFF/,'');
 if(!word)return note(st,'缺少词语列',raw);
 if(!Array.from(word).some(isHan))return note(st,'无汉字可刷拼音',raw);
 const current=fields[p]||'',mode=auxiliarySeparator?st.opt.mode:'autoOnly';
 const addAux=mode==='autoAux'||mode==='existing';
 const replacePinyin=mode!=='existing'&&mode!=='strip'&&st.opt.replacePinyin;
 const alignment=current.trim()&&st.opt.replacePinyin&&alignFlypy?__alignFlypyCode(word,current):'mismatch';
 const preserveReason=alignment==='ambiguous'?'逐段对齐有歧义，保留原编码':alignment==='unsupported'?'逐段对齐缺读音或超限，保留原编码':alignment==='mismatch'&&alignFlypy?'小鹤对齐不匹配，保留原编码':'已有拼音保留';
 if(current.trim()&&(alignFlypy||mode==='autoOnly')&&(!replacePinyin||alignment!=='mismatch')){
  const before=fields.join(fieldSeparator),after=finishSpecialFields(fields,fmt);
  if(after!==before){st.weights=(st.weights||0)+1;if(alignment==='ambiguous'||alignment==='unsupported')note(st,preserveReason,raw);return after}
  return note(st,preserveReason,raw);
 }
 // 对齐模式不回退到全拼解析，已有的未知或不匹配编码原样保留。
 if(alignFlypy&&current.trim())return note(st,preserveReason,raw);
 const opt={...st.opt,aux:auxiliarySeparator};
 if(!current.trim()){
  if(mode==='existing'||mode==='strip')return note(st,'无 code',finishSpecialFields(fields,fmt));
  const flypyData=alignFlypy?generateFlypyCodeData(word):null;
  const generated=alignFlypy?(flypyData?flypyData.code:null):generateMixedCode(word,{...st,opt:opt},addAux,tokenSeparator);
  if(!generated)return note(st,addAux&&st.missing.size?'缺辅助码':'未识别读音',raw);
  while(fields.length<=p)fields.push('');
  fields[p]=generated;st.coded++;st.pyAdded=(st.pyAdded||0)+1;if(addAux)st.auxAdded=(st.auxAdded||0)+1;
  if(alignFlypy)noteSpecialFlypy(st,word,flypyData);else noteSpecialPolyphonic(st,word,generated,fmt);
  return finishSpecialFields(fields,fmt,true);
 }
 // 删辅不生成拼音、不读取码表，也不要求原音节可识别。
 if(mode==='strip'){
  const strip=token=>token.split(auxiliarySeparator)[0];
  const output=/^\s+$/.test(tokenSeparator)?current.replace(/\S+/g,strip):current.split(tokenSeparator).map(strip).join(tokenSeparator);
  if(output!==current){fields[p]=output;st.auxStripped=(st.auxStripped||0)+1}
  return finishSpecialFields(fields,fmt);
 }
 const mixed=analyzeMixedCode(word,current,opt,tokenSeparator);
 if(!mixed)return note(st,'字音数量不匹配',raw);
 if(addAux){
  const missing=mixed.units.filter(unit=>unit.han&&(!opt.table.has(unit.text)||!validAux(opt.table.get(unit.text))));
  if(missing.length){missing.forEach(unit=>st.missing.add(unit.text));return note(st,'缺辅助码',raw)}
  // 与全局一致：不替拼音且不替已有辅时，任一字已有辅就整行保留。
  if(!replacePinyin&&!st.opt.replace&&mixed.tokens.some((token,ti)=>mixed.tokenToUnit[ti]>=0&&token.text.includes(auxiliarySeparator))){
   return note(st,'已有辅助码',finishSpecialFields(fields,fmt));
  }
 }
 const readings=[];
 for(let ui=0;replacePinyin&&ui<mixed.units.length;ui++){
  const unit=mixed.units[ui];if(!unit.han)continue;
  const one=generateSyllables(unit.text,st);if(!one||!one[0])return note(st,'未识别读音',raw);
  readings[ui]=one[0];
 }
 let output=current,pinyinChanged=false,auxChanged=false;
 for(let ti=mixed.tokens.length-1;ti>=0;ti--){
  const ui=mixed.tokenToUnit[ti];if(ui<0)continue;
  const token=mixed.tokens[ti],base=auxiliarySeparator?token.text.split(auxiliarySeparator)[0]:token.text;
  const suffix=token.text.slice(base.length),reading=replacePinyin?readings[ui]:base;
  const tail=addAux&&(!suffix||st.opt.replace)?auxiliarySeparator+opt.table.get(mixed.units[ui].text):suffix;
  if(reading!==base)pinyinChanged=true;if(tail!==suffix)auxChanged=true;
  output=output.slice(0,token.start)+reading+tail+output.slice(token.end);
 }
 if(output===current){
  const before=fields.join(fieldSeparator),after=finishSpecialFields(fields,fmt);
  if(after!==before){st.weights=(st.weights||0)+1;return after}
  return note(st,'拼音无需变更',raw);
 }
 fields[p]=output;st.coded++;
 if(auxChanged)st.auxAdded=(st.auxAdded||0)+1;
 if(pinyinChanged){st.pyReplaced=(st.pyReplaced||0)+1;st.pyAdded=(st.pyAdded||0)+1;noteSpecialPolyphonic(st,word,output,fmt)}
 return finishSpecialFields(fields,fmt);
}
function replaceMixedPinyinInRow(raw,st,row,w,p,addAux,replaceAux){
 const o=st.opt,spans=row.spans,word=(row.fields[w]||'').replace(/^\uFEFF/,'');
 const [a,b]=spans[p],py=raw.slice(a,b),mixed=analyzeMixedCode(word,py,o);
 if(!mixed)return note(st,'字音数量不匹配',raw);
 const readings=[];
 for(let ui=0;ui<mixed.units.length;ui++){
  const u=mixed.units[ui];if(!u.han)continue;
  const one=generateSyllables(u.text,st);if(!one||!one[0])return note(st,'未识别读音',raw);
  readings[ui]=one[0];
 }
 if(addAux){
  const missing=mixed.units.filter(u=>u.han&&(!o.table.has(u.text)||!validAux(o.table.get(u.text))));
  if(missing.length){missing.forEach(u=>st.missing.add(u.text));return note(st,'缺辅助码',raw)}
 }
 let k=0,pinyinChanged=false;
 const out=py.replace(/[^ ]+/g,token=>{
  const ui=mixed.tokenToUnit[k++];if(ui<0)return token.toLowerCase();
  const base=token.split(o.aux)[0],suffix=token.slice(base.length),reading=readings[ui];
  let tail=suffix;
  if(suffix){if(replaceAux)tail=o.aux+o.table.get(mixed.units[ui].text);}
  else if(addAux)tail=o.aux+o.table.get(mixed.units[ui].text);
  if(reading!==base)pinyinChanged=true;
  return reading+tail;
 });
 if(out===py)return raw;
 st.coded++;
 if(pinyinChanged){st.pyReplaced=(st.pyReplaced||0)+1;st.pyAdded=(st.pyAdded||0)+1;}
 if(addAux)st.auxAdded=(st.auxAdded||0)+1;
 return raw.slice(0,a)+out+raw.slice(b);
}
function replacePinyinInRow(raw,st,row,w,p,addAux,replaceAux){
 const o=st.opt,spans=row.spans;if(!spans||!spans[p])return raw;
 const word=(row.fields[w]||'').replace(/^\uFEFF/,'');
 const chars=Array.from(word);
 if(!chars.every(c=>isHan(c)))return replaceMixedPinyinInRow(raw,st,row,w,p,addAux,replaceAux);
 const syll=generateSyllables(word,st);
 if(!syll)return note(st,'未识别读音',raw);
 if(addAux){
  const missing=chars.filter(c=>!o.table.has(c)||!validAux(o.table.get(c)));
  if(missing.length){missing.forEach(c=>st.missing.add(c));return note(st,'缺辅助码',raw)}
 }
 const [a,b]=spans[p],py=raw.slice(a,b),tokens=py.match(/[^ ]+/g)||[];
 if(tokens.length!==chars.length)return note(st,'字音数量不匹配',raw);
 if(tokens.some(x=>!validSyllable(x.split(o.aux)[0])))return note(st,'拼音列不合法',raw);
 let i=0,pinyinChanged=false;
 const out=py.replace(/[^ ]+/g,token=>{
  const index=i++,base=token.split(o.aux)[0],suffix=token.slice(base.length),reading=syll[index];
  let tail=suffix;
  if(suffix){if(replaceAux)tail=o.aux+o.table.get(chars[index]);}
  else if(addAux)tail=o.aux+o.table.get(chars[index]);
  if(reading!==base)pinyinChanged=true;
  return reading+tail;
 });
 if(out===py)return raw;
 st.coded++;
 if(pinyinChanged){st.pyReplaced=(st.pyReplaced||0)+1;st.pyAdded=(st.pyAdded||0)+1;}
 if(addAux)st.auxAdded=(st.auxAdded||0)+1;
 return raw.slice(0,a)+out+raw.slice(b);
}
var __canonicalReadingCache=new Map();
const __CANONICAL_READING_CACHE_LIMIT=1024,__CANONICAL_READING_KEY_MAX=32;
function canonicalReading(reading){
 const key=String(reading).toLowerCase().replace(/v/g,'ü');
 const cached=__canonicalReadingCache.get(key);if(cached!==undefined)return cached;
 const symbol=pinyinPro.convert(key,{format:'numToSymbol'});
 const canonical='ā'.normalize('NFC')==='ā'?symbol.normalize('NFC'):symbol;
 if(key.length<=__CANONICAL_READING_KEY_MAX&&__canonicalReadingCache.size<__CANONICAL_READING_CACHE_LIMIT)__canonicalReadingCache.set(key,canonical);
 return canonical;
}
function zipOutputDetail(st,word,output,layout,p,detail){
 if(!st.zipOutputCoordinates)return detail;
 const w=layout.w+((!layout.has||layout.insertAt)&&p<=layout.w?1:0),fields=output.split('	');
 if(w<0||p<0||w===p||w>=128||p>=128||p>=fields.length||(fields[w]||'').replace(/^﻿/,'')!==word)return detail;
 const readings=detail.readings.map(reading=>{
  const replacementValues={};
  for(const value of [reading.used,...reading.others])if(value)replacementValues[value]=__formatSpecialReading(value,st.opt.toneType);
  return {...reading,replacementValues};
 });
 return {...detail,readings,zipTarget:{outputLine:(st.zipOutputLines||0)+1,wordColumn:w+1,pinyinColumn:p+1,auxSeparator:st.opt.aux}};
}
function notePolyphonic(st,word,output,layout,generated){
 const chars=Array.from(word);if(!generated||chars.length<2)return;
 const hits=chars.filter(isPolyphonicChar);if(!hits.length)return;
 const p=layout.p==null?layout.w+1:layout.p,row=parseRow(output,st.opt,layout.w,[p]);
 const code=!row.ambiguous?(row.fields[p]||''):'';
 let mixed=null;
 if(!chars.every(function(c){return isHan(c)})){
  mixed=code.trim()?analyzeMixedCode(word,code,st.opt):null;
  if(!mixed)return;
 }
 st.polyphonic=(st.polyphonic||0)+1;
 const unique=[...new Set(hits)];
 st.polyphonicSamples.push('第 '+st.no+' 行 多音字：'+word+'（'+unique.join('、')+'）');
 if(!chars.every(function(c){return isHan(c)})){
  const unitToken=new Map();
  for(let j=0;j<mixed.tokenToUnit.length;j++){const ui=mixed.tokenToUnit[j];if(ui>=0)unitToken.set(ui,j)}
  const readings=[];
  if(mixed)for(let ui=0;ui<mixed.units.length;ui++){
   const u=mixed.units[ui];if(!u.han||!isPolyphonicChar(u.text))continue;
   const ti=unitToken.has(ui)?unitToken.get(ui):-1;
   const used=ti>=0?mixed.tokens[ti].base:'',all=Object.keys(__ziWeights[u.text]||{}),symbol=canonicalReading(used);
   let excluded=symbol;
   if(generated&&used){const best=bestZiReading(u.text);if(pinyinPro.convert(best,{format:'toneNone'}).replace(/ü/g,'v')===used.toLowerCase().replace(/ü/g,'v'))excluded=canonicalReading(best)}
   const others=all.filter(function(x){return canonicalReading(x)!==excluded});
   readings.push({character:u.text,index:ti,used:used,others:others,toneUnspecified:!!used&&!generated&&!all.some(function(x){return canonicalReading(x)===symbol})});
  }
  st.polyphonicDetails.push(zipOutputDetail(st,word,output,layout,p,{line:st.no,word:word,characters:unique,pinyin:mixed?code:'',readings:readings}));
  return;
 }
 const tokens=code.trim().split(/ +/).filter(Boolean).map(x=>x.split(st.opt.aux)[0]);
 const valid=tokens.length===chars.length&&tokens.every(validSyllable),readings=[];
 for(let i=0;i<chars.length;i++){
  const ch=chars[i];if(!isPolyphonicChar(ch))continue;
  const used=valid?tokens[i]:'',all=Object.keys(__ziWeights[ch]||{}),symbol=canonicalReading(used);
  let excluded=symbol;
  // Generated toneless output still has a known weighted choice; preserved toneless code does not.
  if(generated&&used){const best=bestZiReading(ch);if(pinyinPro.convert(best,{format:'toneNone'}).replace(/ü/g,'v')===used.toLowerCase().replace(/ü/g,'v'))excluded=canonicalReading(best)}
  const others=all.filter(x=>canonicalReading(x)!==excluded);
  readings.push({character:ch,index:i,used:used,others:others,toneUnspecified:!!used&&!generated&&!all.some(x=>canonicalReading(x)===symbol)});
 }
 st.polyphonicDetails.push(zipOutputDetail(st,word,output,layout,p,{line:st.no,word:word,characters:unique,pinyin:valid?tokens.join(' '):'',readings:readings}));
}
const DEFAULT_WEIGHT='120';
function padDeclaredFields(fields,layout,no){
 // Keep undeclared trailing columns (for example Rime comments) verbatim.
 const missing=layout.input.slice(fields.length);
 // columns 可以省略 code（常见于只写 text/weight/stem 的词库）；补空 code，保留已有权重。
 // Missing declared trailing columns are retained as empty values.
 while(fields.length<layout.input.length)fields.push('');
}
function fillRowWeight(raw,st,layout,codeAdded=false,validatedWord=null,knownRow=null){
 // Rime 的 sort: original 按原顺序排序，不补权重，也不改 weight 列。
 if(st.sortOriginal)return raw;
 // An existing numeric third column needs no weight edit, even when earlier checks would reject the row.
 if(typeof raw==='string'&&layout&&layout.has&&!layout.output&&!layout.rimeDefault&&layout.w===0&&layout.p===1){
  const first=raw.indexOf('\t'),second=first<0?-1:raw.indexOf('\t',first+1);
  if(second>=0&&raw.indexOf('\t',second+1)<0&&/^\d+(?:\.\d+)?(?:\s+#.*)?$/.test(raw.slice(second+1)))return raw;
 }
 let row=knownRow||parseRow(raw,st.opt,layout.w,[layout.p]);if(row.ambiguous)return raw;
 const word=(row.fields[layout.w]||'').replace(/^\uFEFF/,'');
 if(word!==validatedWord&&!isValidWord(word))return raw;
 let weight,insert=false;
 if(layout.output){
  if(!layout.has&&!codeAdded){
   const fields=row.fields.slice();while(fields.length<layout.input.length)fields.push('');fields.splice(layout.p,0,'');
   if(fields.length)fields[0]=fields[0].replace(/^\uFEFF/,'');
   raw=(raw.startsWith('\uFEFF')?'\uFEFF':'')+fields.join(outSep(st,raw));row=parseRow(raw,st.opt,layout.w,[layout.p]);
  }
  weight=layout.output.indexOf('weight');
 }else if(layout.rimeDefault){
  if(layout.standard&&!codeAdded){
   const out=row.fields.slice();
   if(out.length)out[0]=word;
   if(out.length<2)out.push('');
   // Two-field Rime rows are text/weight; insert the omitted code column.
   if(out.length===2&&/^\d+(?:\.\d+)?$/.test((out[1]||'').trim()))out.splice(1,0,'');
   raw=(raw.startsWith('\uFEFF')?'\uFEFF':'')+out.join(outSep(st,raw));row=parseRow(raw,st.opt,0,[1]);
  }
  weight=2;
 }else{
  if(!layout.has&&!codeAdded){
   const out=row.fields.slice();out.splice(layout.p,0,'');
   if(out.length)out[0]=out[0].replace(/^\uFEFF/,'');
   raw=(raw.startsWith('\uFEFF')?'\uFEFF':'')+out.join(outSep(st,raw));row=parseRow(raw,st.opt,layout.w,[layout.p]);
  }
  if((row.fields[layout.p]||'').trim()&&!matchesCode(row.fields[layout.p],word,st.opt,st.opt.mode==='strip'))return raw;
  // 纯文本没有 weight 声明：保留现存数字权重，否则在 text/code 后补列。
  if(row.fields.some((v,i)=>i!==layout.w&&i!==layout.p&&/^\d+(?:\.\d+)?(?:\s+#.*)?$/.test(v)))return raw;
  weight=Math.max(layout.w,layout.p)+1;
  insert=!!row.spans[weight]&&row.fields[weight].trim()!=='';
 }
 const current=row.spans[weight],fillWeight=st.opt.weight||DEFAULT_WEIGHT,sep=outSep(st,raw);
 if(current){
  if(insert){st.weights=(st.weights||0)+1;return raw.slice(0,current[0])+fillWeight+sep+raw.slice(current[0]);}
  if(row.fields[weight].trim()!=='')return raw;
  st.weights=(st.weights||0)+1;return raw.slice(0,current[0])+fillWeight+raw.slice(current[1]);
 }
 st.weights=(st.weights||0)+1;
 if(weight===row.fields.length){const end=row.spans.length?row.spans[row.spans.length-1][1]:raw.length;return raw.slice(0,end)+sep+fillWeight+raw.slice(end);}
 const out=row.fields.slice();while(out.length<weight)out.push('');out.push(fillWeight);
 if(out.length)out[0]=out[0].replace(/^\uFEFF/,'');
 return (raw.startsWith('\uFEFF')?'\uFEFF':'')+out.join(outSep(st,raw));
}
function autoConvert(raw,st,delimiter=''){
 const t=raw.replace(/^\uFEFF/,'').trim();st.no++;
 if(st.autoPhase==='header'||(!st.autoPhase&&(t==='---'||t.startsWith('%YAML')))){
  st.headerBytes=(st.headerBytes||0)+(raw.length+delimiter.length)*2;
  if(st.headerBytes>2*1024*1024)throw Error('Rime header 超过 2 MiB UTF-16 预算');
 }
 if(!st.autoPhase){if(!t||t.startsWith('#'))return raw;if(t==='---'||/^%YAML\b/.test(t)){st.autoPhase='header';st.autoLines=[{raw,delimiter}];return null}st.autoPhase='body'}
 if(st.autoPhase==='header'){st.autoLines.push({raw,delimiter});if(st.autoLines.length>100000)throw Error('header 过长');if(/^\.\.\.(?:\s+#.*)?$/.test(t)){const h=autoHeader(st);st.autoPhase='body';return h.map((raw,index)=>raw+(index<st.autoLines.length-1?st.autoLines[index].delimiter:'')).join('')}return null}
 if(!t||t.startsWith('#'))return raw;
 let l=st.layout;const wcol=l?(l.standard?st.opt.w:l.w):st.opt.w,codeColumns=l?(l.standard?[1,st.opt.p]:(l.has?[l.p]:[])):[st.opt.p,st.opt.w+1];
 const canReuseInitialRow=!!(l&&!l.standard&&l.has);
 let row=parseRow(raw,st.opt,wcol,codeColumns);if(row.ambiguous)return note(st,'拼音列有歧义，请改用 Tab 分列',raw);let fields=row.fields;
 // 四种处理方式共用头部与逻辑列，补权重不依赖是否修改拼音或辅助码。
 if(l?.standard)l=defaultRimeLayout(fields,st.no,st.opt);
 else if(!l){l=plainLayout(fields,st.opt);if(l?.ambiguous)return note(st,'拼音列有歧义，请确认拼音列',raw)}
 if(l?.output){padDeclaredFields(fields,l,st.no);}
 const w=l?l.w:st.opt.w,word=(fields[w]||'').replace(/^\uFEFF/,'');
 if(!word)return note(st,'缺少词语列',raw);
 const wordValidForWeight=isValidWord(word);
 let wordOK=wordValidForWeight;
 if(!wordOK&&l&&l.has){const hint=(fields[l.p]||'').trim();if(hint&&isDigitWord(word,hint,st.opt))wordOK=true}
 if(!wordOK)return note(st,'混合非汉字',raw);
 const target=l||{w,p:st.opt.w+1,has:false};
 // sort: original 的词库（如 otae.dict.yaml）在“刷拼音和辅助码”时自动只刷拼音，不写辅助码。
 const effMode=(st.opt.mode==='autoAux'&&st.sortOriginal)?'autoOnly':st.opt.mode;
 const replacedBefore=st.pyReplaced||0;
  const weighted=(text,added=false)=>{const knownRow=text===raw&&canReuseInitialRow&&row.fields.length===row.spans.length?row:null;const out=fillRowWeight(text,st,{...target,rimeDefault:!!l?.standard},added,wordValidForWeight?word:null,knownRow);notePolyphonic(st,word,out,target,added||(st.pyReplaced||0)>replacedBefore);return out};
 if(l?.has&&!l.insertAt&&(fields[l.p]||'').trim()){
   if(effMode==='autoOnly'){
    if(st.opt.replacePinyin)return weighted(replacePinyinInRow(raw,st,row,l.w,l.p,false,false));
    return weighted(note(st,'已有拼音保留',raw));
   }
   if(st.opt.mode==='strip')return weighted(stripAuxFromRow(raw,st,row,l.p));
   if(effMode==='autoAux'&&st.opt.replacePinyin)return weighted(replacePinyinInRow(raw,st,row,l.w,l.p,true,!!st.opt.replace));
   const old=st.opt;st.opt={...old,w:l.w,p:l.p};st.no--;st.phase='body';let result;
   try{result=legacyConvertLine(raw,st,row)}finally{st.opt=old}
   return weighted(result);
 }
 if(st.opt.mode==='existing'||st.opt.mode==='strip')return weighted(note(st,'无 code',raw));
 let py;
 if(Array.from(word).every(c=>isHan(c))){
  const syll=generateSyllables(word,st);
  if(!syll)return weighted(note(st,'未识别读音',raw));
  if(effMode==='autoAux'){const chars=Array.from(word),missing=chars.filter(c=>!st.opt.table.has(c)||!validAux(st.opt.table.get(c)));if(missing.length){missing.forEach(c=>st.missing.add(c));return weighted(note(st,'缺辅助码',raw))}for(let i=0;i<syll.length;i++)syll[i]+=st.opt.aux+st.opt.table.get(chars[i])}
  py=syll.join(' ');
 }else{
  py=generateMixedCode(word,st,effMode==='autoAux');
  if(!py)return weighted(note(st,'未识别读音',raw));
 }
 let out;
 if(l?.standard){
  const rest=fields.slice(1);
  if(rest.length){
   // 两列的 Rime 行是 text/weight：把 code 插到 weight 前面，绝不覆盖或重置原权重。
   if(rest.length===1&&/^\d+(?:\.\d+)?$/.test((rest[0]||'').trim()))out=[word,py,rest[0]];
   else{rest[0]=py;out=[word].concat(rest)}
  }else out=[word,py]
 }else{
  out=fields.slice();
  if(l?.has){
   while(out.length<l.p)out.push('');
   if(l.insertAt)out.splice(l.p,0,py);else out[l.p]=py;
  }else{
   const insertAt=l?l.p:w+1;while(out.length<insertAt)out.push('');out.splice(insertAt,0,py);
  }
 }
 if(out.length)out[0]=out[0].replace(/^\uFEFF/,'');
 st.coded++;st.pyAdded=(st.pyAdded||0)+1;if(effMode==='autoAux')st.auxAdded=(st.auxAdded||0)+1;return weighted((raw.startsWith('\uFEFF')?'\uFEFF':'')+out.join(outSep(st,raw)),true)
}
function convertLine(raw,st,delimiter=''){
 if(st.opt.specialFormat)return specialConvertLine(raw,st);
 let out=autoConvert(raw,st,delimiter);const tab=String.fromCharCode(9);
 if(st.opt.sep==='space'&&out!=null&&!st.layout&&!raw.includes(tab)&&!out.includes(String.fromCharCode(10))&&!out.includes(String.fromCharCode(13))){
  const fields=out.split(tab);
  if(fields.every(field=>field!==''&&field.trim()===field&&field.indexOf(' ')<0))out=fields.join(' ');
 }
 if(st.zipOutputCoordinates&&out!==null)st.zipOutputLines=(st.zipOutputLines||0)+(out.match(/\r\n|\r|\n/g)||[]).length+1;
 return out;
}

async function buildEntry(stream,opt){const rd=stream.getReader(),dec=new TextDecoder(opt.encoding,{fatal:true,ignoreBOM:true}),enc=new TextEncoder(),st=state(opt);let buf='',parts=[],crc=0xffffffff,size=0,pending='';async function flush(){if(!pending)return;const b=enc.encode(pending);parts.push(b);size+=b.length;crc=crcAdd(crc,b);pending='';await new Promise(r=>setTimeout(r,0))}async function feed(text,final=false){buf+=text;let start=0;for(let i=0;i<buf.length;i++){if(buf[i]!=='\r'&&buf[i]!=='\n')continue;if(buf[i]==='\r'&&i===buf.length-1&&!final)break;let end=i,delim=buf[i];if(delim==='\r'&&buf[i+1]==='\n'){delim+='\n';i++}const converted=convertLine(buf.slice(start,end),st,delim);if(converted!==null)pending+=converted+delim;start=i+1;if(pending.length>65536)await flush()}buf=buf.slice(start);if(final&&buf){pending+=convertLine(buf,st);buf=''}await flush()}
 try{for(;;){const r=await rd.read();if(r.done)break;await feed(dec.decode(r.value,{stream:true}))}await feed(dec.decode(),true);if(st.phase==='header'||st.autoPhase==='header')throw Error('Rime header 未找到结束标记 ...');return{parts,crc:(crc^0xffffffff)>>>0,rawSize:size,comp:size,method:0,st}}finally{await rd.cancel().catch(()=>{});rd.releaseLock()}}
async function readZipEntries(file){const tail=new Uint8Array(await file.slice(Math.max(0,file.size-65557)).arrayBuffer()),dv=new DataView(tail.buffer);let e=-1;for(let i=tail.length-22;i>=0;i--)if(dv.getUint32(i,true)===0x06054b50&&i+22+dv.getUint16(i+20,true)===tail.length){e=i;break}if(e<0)throw Error('ZIP 结束目录损坏');const n=dv.getUint16(e+10,true),size=dv.getUint32(e+12,true),off=dv.getUint32(e+16,true);if(dv.getUint16(e+4,true)||dv.getUint16(e+6,true)||dv.getUint16(e+8,true)!==n)throw Error('分卷 ZIP 暂不支持');if(n===65535||size===0xffffffff||off===0xffffffff)throw Error('ZIP64 暂不支持');if(off+size>file.size-tail.length+e)throw Error('ZIP 目录越界');const cd=new Uint8Array(await file.slice(off,off+size).arrayBuffer()),d=new DataView(cd.buffer);let q=0,out=[];for(let i=0;i<n;i++){if(q+46>cd.length||d.getUint32(q,true)!==0x02014b50)throw Error('ZIP 中央目录损坏');const flags=d.getUint16(q+8,true),method=d.getUint16(q+10,true),crc=d.getUint32(q+16,true),csize=d.getUint32(q+20,true),rawSize=d.getUint32(q+24,true),nl=d.getUint16(q+28,true),el=d.getUint16(q+30,true),cl=d.getUint16(q+32,true),lo=d.getUint32(q+42,true);if(q+46+nl+el+cl>cd.length)throw Error('ZIP 条目越界');let nb=cd.slice(q+46,q+46+nl),name;try{name=new TextDecoder(flags&2048?'utf-8':'gb18030',{fatal:true}).decode(nb)}catch{throw Error('ZIP 文件名编码无效')}q+=46+nl+el+cl;if(flags&1)throw Error(name+'：加密 ZIP 暂不支持');if([csize,rawSize,lo].includes(0xffffffff))throw Error(name+'：ZIP64 暂不支持');if(![0,8].includes(method))throw Error(name+'：压缩方法 '+method+' 暂不支持');const h=new Uint8Array(await file.slice(lo,lo+30).arrayBuffer());if(h.length!==30||new DataView(h.buffer).getUint32(0,true)!==0x04034b50)throw Error(name+'：本地头损坏');let hd=new DataView(h.buffer),start=lo+30+hd.getUint16(26,true)+hd.getUint16(28,true);if(start+csize>off)throw Error(name+'：数据越界');out.push({name,crc,csize,size:rawSize,method,blob:file.slice(start,start+csize),open:true})}return out}
function checkedStream(e){let crc=0xffffffff,n=0;let s=e.blob.stream();if(e.method===8)s=s.pipeThrough(new DecompressionStream('deflate-raw'));return s.pipeThrough(new TransformStream({transform(b,c){crc=crcAdd(crc,b);n+=b.length;c.enqueue(b)},flush(){if(n!==e.size||((crc^0xffffffff)>>>0)!==e.crc)throw Error(e.name+'：CRC 或长度校验失败')}}))}
function save(blob,name){let a=document.createElement('a'),u=URL.createObjectURL(blob);a.href=u;a.download=name;document.body.appendChild(a);a.click();a.remove();setTimeout(()=>URL.revokeObjectURL(u),30000)}
function say(x,c=''){ $('msg').textContent=x;$('msg').className='msg '+c}
async function run(files){if(busy)return;busy=true;files=Array.from(files);let reports=[];try{const opt=getOpt();if(opt.mode!=='autoOnly'){await ready;opt.table=tables.get(opt.auxType);if(!opt.table)throw Error('未知辅助码类型：'+opt.auxType);}let outputs=[];$('bar').className='bar';for(const f of files){say('处理中：'+f.name);let entries=/\.zip$/i.test(f.name)?await readZipEntries(f):[{name:f.name,blob:f,open:false}];if(!/\.zip$/i.test(f.name)&&!supported(f.name))throw Error('不支持文件：'+f.name);const isZip=/\.zip$/i.test(f.name);let directBlob=null;let z=isZip?new Zip():null;for(let i=0;i<entries.length;i++){const e=entries[i];$('fill').style.width=((i+1)/entries.length*100)+'%';if(!supported(e.name)){// 非词库条目连同目录保留，不丢资源。
 const rd=checkedStream(e).getReader();try{while(!(await rd.read()).done){}}finally{rd.releaseLock()}z.add(e.name,[new Uint8Array(await e.blob.arrayBuffer())],e.crc,e.size,e.csize,e.method);reports.push(e.name+'：非词库原样保留');continue}
 let r;try{r=await buildEntry(e.open?checkedStream(e):e.blob.stream(),opt)}catch(err){throw Error(e.name+'：'+err.message)}reports.push(e.name+'：'+r.st.no+' 行，已处理 '+r.st.coded+' 行\n'+JSON.stringify(r.st.counts)+'\n'+r.st.samples.join('\n')+(r.st.missing.size?'\n缺码字：'+[...r.st.missing].join(''):''));if(isZip){z.add(e.name,r.parts,r.crc,r.rawSize,r.comp,r.method)}else{if(r.method!==0)throw Error('直接导出需要未压缩文本');directBlob=new Blob(r.parts,{type:/\.ya?ml$/i.test(f.name)?'application/yaml;charset=utf-8':'text/plain;charset=utf-8'})}}outputs.push({name:f.name,blob:isZip?z.finish():directBlob})}
 // 普通文件直接按原名导出；ZIP 输入仍分别输出 ZIP。
 for(const o of outputs){const name=o.name;const a=document.createElement('a');a.textContent='再次下载：'+name;a.href=URL.createObjectURL(o.blob);a.download=name;a.style.display='block';$('downloads').appendChild(a);save(o.blob,name)}say('完成：'+outputs.length+' 个输出文件；普通文件直接导出，ZIP 仍为 ZIP；词库输出 UTF-8，文件名和 ZIP 相对路径保持原样。','ok')
 }catch(e){say('转换失败：'+e.message,'err');reports.push('错误：'+e.message)}finally{busy=false;$('bar').className='bar hide';$('report').textContent=reports.join('\n\n');$('detail').className=''}}
function isHan(c){var cp=c.codePointAt(0);return cp===0x3007||(cp>=0x3400&&cp<=0x4DBF)||(cp>=0x4E00&&cp<=0x9FFF)||(cp>=0x20000&&cp<=0x2EBEF)||(cp>=0x30000&&cp<=0x3134F);}
function isKana(c){var cp=c.codePointAt(0);return (cp>=0x3040&&cp<=0x309F)||(cp>=0x30A0&&cp<=0x30FF)||(cp>=0x31F0&&cp<=0x31FF)||(cp>=0xFF66&&cp<=0xFF9D);}
function isDigitChar(c){return /^[0-9０-９]$/.test(c);}
function isWordChar(c){var cp=c.codePointAt(0);return isHan(c)||isKana(c)||(cp>=0x20&&cp<=0x7E)||(cp>=0x00B7&&cp<=0x00FF)||(cp>=0x0100&&cp<=0x024F)||(cp>=0x2000&&cp<=0x2BFF)||(cp>=0x3000&&cp<=0x303F)||(cp>=0xFF00&&cp<=0xFFEF);}
function isMixedWord(word){
 var a=Array.from(word);
 if(!a.length||!a.every(isWordChar))return false;
 var foreign=a.some(function(c){return !isHan(c)&&(isKana(c)||isDigitChar(c)||/^[A-Za-z\u00C0-\u024F]$/.test(c))});
 if(!foreign)return false;
 return a.some(isHan);
}
function isPinyinLiteralChar(c){return /^[A-Za-z0-9０-９]$/.test(c);}
function isValidWord(word){var a=Array.from(word);return a.length>0&&a.some(isHan)&&a.some(function(c){return isHan(c)||isPinyinLiteralChar(c)});}
// 把词条切成“汉字单字”和“非汉字连续段（数字单独成段）”。
function segmentWord(word){
 var units=[],buf='',bufDigit=false;
 function flush(){if(buf){units.push({text:buf,han:false,digit:bufDigit});buf='';bufDigit=false}}
 for(var i=0;i<word.length;){
  var cp=word.codePointAt(i),ch=String.fromCodePoint(cp);i+=ch.length;
  if(isHan(ch)){flush();units.push({text:ch,han:true,digit:false});continue}
  var d=isDigitChar(ch);if(buf&&d!==bufDigit)flush();
  buf+=ch;bufDigit=d;
 }
 flush();return units;
}
function normalizeLiteral(s){
 var t=String(s).normalize('NFD').replace(/[\u0300-\u036f]/g,'').replace(/[０-９]/g,ch=>String.fromCharCode(ch.charCodeAt(0)-0xFEE0)).toLowerCase().replace(/ü/g,'v');
 return t.replace(/[^a-z0-9]/g,'');
}
// 生成/匹配时只保留汉字、ASCII 英文字母和 ASCII 数字；其他词语字符跳过。
function segmentPinyinWord(word){
 var units=[],buf='';
 function flush(){if(buf){units.push({text:buf,han:false,digit:/^[0-9０-９]+$/.test(buf)});buf=''}}
 for(var i=0;i<word.length;){
  var cp=word.codePointAt(i),ch=String.fromCodePoint(cp);i+=ch.length;
  if(isHan(ch)){flush();units.push({text:ch,han:true,digit:false});}
  else if(isPinyinLiteralChar(ch))buf+=ch;
 }
 flush();return units;
}
// 为中英混排词条匹配“编码 token ↔ 汉字单字”。非汉字段只做字面匹配，不写辅助码。
function analyzeMixedCode(word,code,opt,tokenDelimiter=null){
 var units=segmentPinyinWord(word);
 var matches=[],m;
 if(tokenDelimiter){
  if(/^\s+$/.test(tokenDelimiter)){
   var whitespace=/\S+/g;while((m=whitespace.exec(code))!==null)matches.push({text:m[0],base:opt.aux?m[0].split(opt.aux)[0]:m[0],start:m.index,end:m.index+m[0].length});
  }else{
   var at=0;while(at<=code.length){var end=code.indexOf(tokenDelimiter,at);if(end<0)end=code.length;if(end>at){var text=code.slice(at,end);matches.push({text:text,base:opt.aux?text.split(opt.aux)[0]:text,start:at,end:end})}if(end===code.length)break;at=end+tokenDelimiter.length}
  }
 }else{
  var re=/[^ ]+/g;while((m=re.exec(code))!==null)matches.push({text:m[0],base:opt.aux?m[0].split(opt.aux)[0]:m[0],start:m.index,end:m.index+m[0].length});
 }
 if(!matches.length||units.length>256||matches.length>256)return null;
 var memo=new Map();
 function dfs(ui,ti){
  var key=ui+'|'+ti;
  if(memo.has(key))return memo.get(key);
  var best=null;
  function consider(cand,step){if(!cand)return;var score=cand.score+step.score;if(!best||score>best.score)best={score:score,steps:[step].concat(cand.steps)}}
  if(ui===units.length&&ti===matches.length){best={score:0,steps:[]};memo.set(key,best);return best}
  if(ui>=units.length||ti>matches.length){memo.set(key,null);return null}
  var u=units[ui];
  if(u.han){
   if(ti<matches.length&&__matchesStandardSyllable(matches[ti].base))consider(dfs(ui+1,ti+1),{unit:ui,token:ti,score:10});
  }else{
   var nu=normalizeLiteral(u.text);
   if(!nu)consider(dfs(ui+1,ti),{unit:null,token:null,score:1});
   if(ti<matches.length){
    var nt=normalizeLiteral(matches[ti].base);
    if(nu&&nu===nt)consider(dfs(ui+1,ti+1),{unit:null,token:null,score:20});
    if(u.digit&&__matchesStandardSyllable(matches[ti].base))consider(dfs(ui+1,ti+1),{unit:null,token:null,digit:ui,score:5});
   }
   if(nu){
    var uj=ui,unitText='';
    while(uj<units.length&&!units[uj].han){
     unitText+=normalizeLiteral(units[uj].text);uj++;
     if(unitText.length>64)break;
     var tokenText='';
     for(var tk=ti;tk<matches.length;tk++){
      tokenText+=normalizeLiteral(matches[tk].base);
      if(tokenText.length>64)break;
      if(tokenText===unitText&&(uj>ui+1||tk>ti))consider(dfs(uj,tk+1),{unit:null,token:null,score:15});
     }
    }
   }
  }
  memo.set(key,best);return best;
 }
 var r=dfs(0,0);if(!r)return null;
 var tokenToUnit=new Array(matches.length).fill(-1),digitPinyin=false;
 for(var j=0;j<r.steps.length;j++){
  var st=r.steps[j];if(st.unit!=null&&st.token!=null)tokenToUnit[st.token]=st.unit;if(st.digit!=null)digitPinyin=true;
 }
 return {units:units,tokens:matches,tokenToUnit:tokenToUnit,digitPinyin:digitPinyin};
}
function isDigitWord(word,code,opt){
 var a=Array.from(word);if(a.some(isHan))return false;
 var mixed=analyzeMixedCode(word,code,opt);
 return !!(mixed&&mixed.digitPinyin);
}
var __st=null;var __tables={};
function __clearTable(){__tables={};}
function __setTable(id,json){var o=JSON.parse(json);var m=new Map();for(var k in o)m.set(k,o[k]);__tables={};__tables[id]=m;}
function __start(auxType,mode,toneType,sep,encoding,replace,aux,w,p,weight,replacePinyin,specialFormatJson){if(!Number.isInteger(w)||!Number.isInteger(p)||w<0||p<0||w>=128||p>=128||w===p)throw Error('列号必须是不同的 1–128 正整数');var specialFormat=specialFormatJson?JSON.parse(specialFormatJson):null;var opt={mode:mode,toneType:toneType,sep:sep,encoding:encoding,replace:replace,replacePinyin:replacePinyin===true||replacePinyin==='true',specialFormat:specialFormat,aux:aux,auxType:auxType,w:w,p:p,weight:String(weight||'120'),table:__tables[auxType]||new Map()};__st=state(opt);}
function __line(line){return convertLine(line,__st);}
function __lines(lines){var out=[];for(var i=0;i<lines.length;i++)out.push(convertLine(lines[i].text,__st,lines[i].delimiter));return JSON.stringify({lines:out,pendingPolyphonicDetails:__st.polyphonicDetails.length});}
// The Android bridge drains details in bounded batches without limiting the file total.
function __takePolyphonicDetails(limit){var details=__st.polyphonicDetails.splice(0,limit);__st.polyphonicSamples.splice(0,details.length);return JSON.stringify(details);}
function __clear(){__st=null}
function __report(){var r={no:__st.no,coded:__st.coded,counts:__st.counts,samples:__st.samples,missing:Array.from(__st.missing),pyAdded:__st.pyAdded||0,auxAdded:__st.auxAdded||0,auxStripped:__st.auxStripped||0,polyphonic:__st.polyphonic||0,polyphonicSamples:__st.polyphonicSamples||[],polyphonicDetails:__st.polyphonicDetails||[],phase:__st.phase,autoPhase:__st.autoPhase,specialPhase:__st.specialPhase};if(__st.pyReplaced)r.pyReplaced=__st.pyReplaced;if(r.phase==='header'||r.autoPhase==='header')throw Error('Rime 头部缺少结束标记 ...');if(__st.opt.specialFormat&&__st.specialPhase==='header')throw Error('特殊词库头部缺少结束标记 ...');return JSON.stringify(r);}
