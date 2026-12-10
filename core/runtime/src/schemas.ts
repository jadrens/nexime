import { existsSync, readFileSync } from "node:fs";
import { convertRomajiToKana } from "./japanese_romaji";
import { getDefaultTypoGraphPath } from "./paths";

export type SchemaId =
  | "microsoft"
  | "xiaohe"
  | "moqi"
  | "ziranma"
  | "sogou"
  | "quanpin"
  | "chiboard"
  | "wubi86"
  | "wubi_pinyin"
  | "japanese";

export interface SchemaDefinition {
  id: SchemaId;
  name: string;
  shortName: string;
  type: "quanpin" | "shuangpin" | "chiboard" | "wubi" | "japanese";
  usesSemicolon: boolean;
  description: string;
}

export const SCHEMAS: Record<string, SchemaDefinition> = {
  microsoft: {
    id: "microsoft",
    name: "微软双拼",
    shortName: "微拼",
    type: "shuangpin",
    usesSemicolon: true,
    description: "微软双拼方案（; 键为 ing，y=ü/uai，o 引导零声母，支持 [ / ` 五笔辅助码）",
  },
  xiaohe: {
    id: "xiaohe",
    name: "小鹤双拼",
    shortName: "小鹤",
    type: "shuangpin",
    usesSemicolon: false,
    description: "小鹤双拼方案（双字母零声母 aa/ah/ai/an/ao/ee/ei/en/er/oo/ou）",
  },
  moqi: {
    id: "moqi",
    name: "墨奇双拼",
    shortName: "墨奇",
    type: "shuangpin",
    usesSemicolon: false,
    description: "墨奇音形双拼（鹤形声韵布局 + [ / ` 辅助码筛选）",
  },
  ziranma: {
    id: "ziranma",
    name: "自然码双拼",
    shortName: "自然",
    type: "shuangpin",
    usesSemicolon: false,
    description: "经典自然码双拼方案（兼容双写与 o 引导零声母）",
  },
  sogou: {
    id: "sogou",
    name: "搜狗双拼",
    shortName: "搜狗",
    type: "shuangpin",
    usesSemicolon: true,
    description: "搜狗双拼方案（; 键为 ing，y=ü/uai，o 引导零声母）",
  },
  quanpin: {
    id: "quanpin",
    name: "全拼",
    shortName: "全拼",
    type: "quanpin",
    usesSemicolon: false,
    description: "标准汉语拼音输入方案（支持简拼、模糊音与邻键纠错）",
  },
  chiboard: {
    id: "chiboard",
    name: "全拼整句 (驰笔实验)",
    shortName: "整句",
    type: "chiboard",
    usesSemicolon: false,
    description: "实验性全拼音2汉字整句连续流式转换模式（支持中英数标点混输与动态整句纠错）",
  },
  wubi86: {
    id: "wubi86",
    name: "五笔86 (极点)",
    shortName: "五笔",
    type: "wubi",
    usesSemicolon: false,
    description: "内核默认内置王码/极点五笔86字词方案（纯本地高速查表，支持 z 键拼音反查）",
  },
  wubi_pinyin: {
    id: "wubi_pinyin",
    name: "五笔拼音混输",
    shortName: "五拼",
    type: "wubi",
    usesSemicolon: false,
    description: "内核默认内置五笔86优先 + 全拼自动混输候选",
  },
  japanese: {
    id: "japanese",
    name: "日本語 (ローマ字)",
    shortName: "日",
    type: "japanese",
    usesSemicolon: false,
    description: "日本語ローマ字入力（ひらがな・カタカナ・常用漢字変換対応）",
  },
};

// Canonical Mandarin syllables aligned with Qwen3 <py:...> vocab & 8105.dict.yaml (lve / nve, lv / nv)
const BASE_SYLLABLES = [
  "a", "ai", "an", "ang", "ao",
  "ba", "bai", "ban", "bang", "bao", "bei", "ben", "beng", "bi", "bian", "biao", "bie", "bin", "bing", "bo", "bu",
  "ca", "cai", "can", "cang", "cao", "ce", "cen", "ceng", "cha", "chai", "chan", "chang", "chao", "che", "chen", "cheng", "chi", "chong", "chou", "chu", "chua", "chuai", "chuan", "chuang", "chui", "chun", "chuo", "ci", "cong", "cou", "cu", "cuan", "cui", "cun", "cuo",
  "da", "dai", "dan", "dang", "dao", "de", "dei", "den", "deng", "di", "dia", "dian", "diao", "die", "ding", "diu", "dong", "dou", "du", "duan", "dui", "dun", "duo",
  "e", "ei", "en", "eng", "er",
  "fa", "fan", "fang", "fei", "fen", "feng", "fiao", "fo", "fou", "fu",
  "ga", "gai", "gan", "gang", "gao", "ge", "gei", "gen", "geng", "gong", "gou", "gu", "gua", "guai", "guan", "guang", "gui", "gun", "guo",
  "ha", "hai", "han", "hang", "hao", "he", "hei", "hen", "heng", "hong", "hou", "hu", "hua", "huai", "huan", "huang", "hui", "hun", "huo",
  "ji", "jia", "jian", "jiang", "jiao", "jie", "jin", "jing", "jiong", "jiu", "ju", "juan", "jue", "jun",
  "ka", "kai", "kan", "kang", "kao", "ke", "kei", "ken", "keng", "kong", "kou", "ku", "kua", "kuai", "kuan", "kuang", "kui", "kun", "kuo",
  "la", "lai", "lan", "lang", "lao", "le", "lei", "leng", "li", "lia", "lian", "liang", "liao", "lie", "lin", "ling", "liu", "lo", "long", "lou", "lu", "luan", "lun", "luo", "lv", "lve",
  "m", "ma", "mai", "man", "mang", "mao", "me", "mei", "men", "meng", "mi", "mian", "miao", "mie", "min", "ming", "miu", "mo", "mou", "mu",
  "n", "na", "nai", "nan", "nang", "nao", "ne", "nei", "nen", "neng", "ng", "ni", "nia", "nian", "niang", "niao", "nie", "nin", "ning", "niu", "nong", "nou", "nu", "nuan", "nun", "nuo", "nv", "nve",
  "o", "ou",
  "pa", "pai", "pan", "pang", "pao", "pei", "pen", "peng", "pi", "pian", "piao", "pie", "pin", "ping", "po", "pou", "pu",
  "qi", "qia", "qian", "qiang", "qiao", "qie", "qin", "qing", "qiong", "qiu", "qu", "quan", "que", "qun",
  "ran", "rang", "rao", "re", "ren", "reng", "ri", "rong", "rou", "ru", "rua", "ruan", "rui", "run", "ruo",
  "sa", "sai", "san", "sang", "sao", "se", "sen", "seng", "sha", "shai", "shan", "shang", "shao", "she", "shei", "shen", "sheng", "shi", "shou", "shu", "shua", "shuai", "shuan", "shuang", "shui", "shun", "shuo", "si", "song", "sou", "su", "suan", "sui", "sun", "suo",
  "ta", "tai", "tan", "tang", "tao", "te", "tei", "teng", "ti", "tian", "tiao", "tie", "ting", "tong", "tou", "tu", "tuan", "tui", "tun", "tuo",
  "wa", "wai", "wan", "wang", "wei", "wen", "weng", "wo", "wu",
  "xi", "xia", "xian", "xiang", "xiao", "xie", "xin", "xing", "xiong", "xiu", "xu", "xuan", "xue", "xun",
  "ya", "yan", "yang", "yao", "ye", "yi", "yin", "ying", "yo", "yong", "you", "yu", "yuan", "yue", "yun",
  "za", "zai", "zan", "zang", "zao", "ze", "zei", "zen", "zeng", "zha", "zhai", "zhan", "zhang", "zhao", "zhe", "zhei", "zhen", "zheng", "zhi", "zhong", "zhou", "zhu", "zhua", "zhuai", "zhuan", "zhuang", "zhui", "zhun", "zhuo", "zi", "zong", "zou", "zu", "zuan", "zui", "zun", "zuo",
];

function loadSyllableSet(): Set<string> {
  const set = new Set<string>(BASE_SYLLABLES);
  const typoGraphPath = getDefaultTypoGraphPath();
  try {
    if (existsSync(typoGraphPath)) {
      const parsed = JSON.parse(readFileSync(typoGraphPath, "utf8"));
      if (Array.isArray(parsed?.syllables)) {
        for (const s of parsed.syllables) {
          if (typeof s === "string" && s !== "lue" && s !== "nue") {
            set.add(s);
          }
        }
      }
    }
  } catch {
    // Use built-in syllable table
  }
  return set;
}

export const VALID_SYLLABLES = loadSyllableSet();

const SHUANGPIN_INITIALS: Record<string, string> = {
  b: "b", p: "p", m: "m", f: "f",
  d: "d", t: "t", n: "n", l: "l",
  g: "g", k: "k", h: "h",
  j: "j", q: "q", x: "x",
  r: "r", z: "z", c: "c", s: "s",
  y: "y", w: "w",
  v: "zh", i: "ch", u: "sh",
};

// Only Mandarin initials (plus zero-initial 'o' -> o; = ying) capable of taking `-ing` in Microsoft / Sogou Shuangpin (`;`)
const ING_VALID_INITIALS = new Set([
  "b", "p", "m", "d", "t", "n", "l", "j", "q", "x", "y", "o",
]);

/**
 * 微软双拼 (Rime ms_speller)
 */
const MICROSOFT_FINALS: Record<string, string[]> = {
  a: ["a"],
  b: ["ou"],
  c: ["iao"],
  d: ["iang", "uang"],
  e: ["e"],
  f: ["en"],
  g: ["eng"],
  h: ["ang"],
  i: ["i"],
  j: ["an"],
  k: ["ao"],
  l: ["ai"],
  m: ["ian"],
  n: ["in"],
  o: ["uo", "o"],
  p: ["un"],
  q: ["iu"],
  r: ["uan", "er"],
  s: ["iong", "ong"],
  t: ["ve", "ue"],
  u: ["u"],
  v: ["ui", "ve", "ue"],
  w: ["ia", "ua"],
  x: ["ie"],
  y: ["v", "uai"],
  z: ["ei"],
  ";": ["ing"],
};

const MICROSOFT_ZERO_INITIALS: Record<string, string> = {
  oa: "a", aa: "a",
  ol: "ai", al: "ai", ai: "ai",
  oj: "an", aj: "an", an: "an",
  oh: "ang", ah: "ang",
  ok: "ao", ak: "ao", ao: "ao",
  oe: "e", ee: "e",
  oz: "ei", ez: "ei", ei: "ei",
  of: "en", ef: "en", en: "en",
  og: "eng", eg: "eng",
  or: "er", er: "er",
  oo: "o",
  ob: "ou", ou: "ou",
  "o;": "ying", "y;": "ying",
};

/**
 * 搜狗双拼 (Rime sogou_speller)
 */
const SOGOU_FINALS: Record<string, string[]> = {
  ...MICROSOFT_FINALS,
  v: ["ui"],
};

/**
 * 小鹤双拼 & 墨奇双拼 (Rime flypy_speller / double_pinyin_flypy)
 */
const XIAOHE_FINALS: Record<string, string[]> = {
  a: ["a"],
  b: ["in"],
  c: ["ao"],
  d: ["ai"],
  e: ["e"],
  f: ["en"],
  g: ["eng"],
  h: ["ang"],
  i: ["i"],
  j: ["an"],
  k: ["ing", "uai"],
  l: ["iang", "uang"],
  m: ["ian"],
  n: ["iao"],
  o: ["uo", "o"],
  p: ["ie"],
  q: ["iu"],
  r: ["uan"],
  s: ["iong", "ong"],
  t: ["ve", "ue"],
  u: ["u"],
  v: ["v", "ui"],
  w: ["ei"],
  x: ["ia", "ua"],
  y: ["un"],
  z: ["ou"],
};

const XIAOHE_ZERO_INITIALS: Record<string, string> = {
  aa: "a", oa: "a",
  ah: "ang", oh: "ang",
  ai: "ai", od: "ai",
  an: "an", oj: "an",
  ao: "ao", oc: "ao",
  ee: "e", oe: "e",
  eg: "eng", og: "eng",
  ei: "ei", ow: "ei",
  en: "en", of: "en",
  er: "er", or: "er",
  oo: "o",
  ou: "ou", oz: "ou",
};

/**
 * 自然码双拼 (Rime zrm_speller / double_pinyin)
 */
const ZIRANMA_FINALS: Record<string, string[]> = {
  a: ["a"],
  b: ["ou"],
  c: ["iao"],
  d: ["iang", "uang"],
  e: ["e"],
  f: ["en"],
  g: ["eng"],
  h: ["ang"],
  i: ["i"],
  j: ["an"],
  k: ["ao"],
  l: ["ai"],
  m: ["ian"],
  n: ["in"],
  o: ["uo", "o"],
  p: ["un"],
  q: ["iu"],
  r: ["uan", "er"],
  s: ["iong", "ong"],
  t: ["ve", "ue"],
  u: ["u"],
  v: ["v", "ui"],
  w: ["ia", "ua"],
  x: ["ie"],
  y: ["ing", "uai"],
  z: ["ei"],
};

const ZIRANMA_ZERO_INITIALS: Record<string, string> = {
  aa: "a", oa: "a",
  ah: "ang", oh: "ang",
  ai: "ai", ol: "ai",
  an: "an", oj: "an",
  ao: "ao", ok: "ao",
  ee: "e", oe: "e",
  eg: "eng", og: "eng",
  ei: "ei", oz: "ei",
  en: "en", of: "en",
  er: "er", or: "er",
  oo: "o",
  ou: "ou", ob: "ou",
};

const XIAOHE_UNUSED_PAIR_FALLBACK: Record<string, string> = {
  jh: "jiang",
  qh: "qiang",
  xh: "xiang",
};

const XIAOHE_SHORTHAND_CHUNKS: Record<
  string,
  Array<{ syllable: string; start: number; end: number }>
> = {
  xhfzvn: [
    { syllable: "xiang", start: 0, end: 2 },
    { syllable: "feng", start: 2, end: 4 },
    { syllable: "zhi", start: 4, end: 5 },
    { syllable: "nai", start: 5, end: 6 },
  ],
  jttqvhhc: [
    { syllable: "jin", start: 0, end: 1 },
    { syllable: "tian", start: 1, end: 2 },
    { syllable: "tian", start: 2, end: 3 },
    { syllable: "qi", start: 3, end: 4 },
    { syllable: "zhen", start: 4, end: 6 },
    { syllable: "hao", start: 6, end: 8 },
  ],
};

export interface SyllableSpan {
  syllable: string;
  rawStart: number;
  rawEnd: number;
}

export interface ExpandedInput {
  syllables: string[];
  spans: SyllableSpan[];
  expandedPinyin: string;
  cleanPinyin: string;
  displayPreedit: string;
  inlinePreedit: string;
  auxFilter?: string;
}

export function hasSchema(schemaId: string): schemaId is SchemaId {
  return Object.hasOwn(SCHEMAS, schemaId);
}

function toAsciiLowerPreserveLength(s: string): string {
  return s.replace(/[A-Z]/g, (c) => String.fromCharCode(c.charCodeAt(0) + 32));
}

/**
 * Returns true if `;` should be appended as the `ing` final in Microsoft / Sogou Shuangpin
 * rather than committed as Chinese punctuation `；`.
 */
export function shouldConsumeSemicolonAsShuangpin(rawInput: string, schemaId: string): boolean {
  if (!hasSchema(schemaId)) return false;
  const schema = SCHEMAS[schemaId];
  if (!schema.usesSemicolon) return false;
  if (
    !rawInput ||
    rawInput.startsWith("/") ||
    rawInput.startsWith("=") ||
    rawInput.includes("[") ||
    rawInput.includes("`")
  ) {
    return false;
  }
  // Do not hijack Rime Unicode (`U4e2d`, `Ufb`) or RMB (`R1024`) tool prefixes
  if (/^U[0-9a-fA-F]+$/.test(rawInput) || /^R[0-9.]/.test(rawInput)) {
    return false;
  }
  const lastApos = rawInput.lastIndexOf("'");
  const tailChunk = lastApos === -1 ? rawInput : rawInput.slice(lastApos + 1);
  if (!/^[a-zA-Z;]+$/.test(tailChunk)) return false;
  if (tailChunk.length % 2 !== 1) return false;
  const lastChar = tailChunk[tailChunk.length - 1]?.toLowerCase();
  return Boolean(lastChar && ING_VALID_INITIALS.has(lastChar));
}

function segmentQuanpinChunkWithSpans(chunk: string, baseOffset: number): SyllableSpan[] {
  const s = toAsciiLowerPreserveLength(chunk.replace(/ü/gi, "v"))
    .replace(/([jqxy])v/g, "$1u")
    .replace(/lue/g, "lve")
    .replace(/nue/g, "nve");
  const n = s.length;
  if (n === 0) return [];

  const bestCost = new Array<number>(n + 1).fill(1e9);
  const nextLen = new Array<number>(n + 1).fill(1);
  bestCost[n] = 0;

  for (let i = n - 1; i >= 0; i--) {
    const maxW = Math.min(6, n - i);
    for (let w = maxW; w >= 1; w--) {
      const sub = s.slice(i, i + w);
      if (VALID_SYLLABLES.has(sub)) {
        const tokenCost = w === 1 ? 14 : 10;
        const candidateCost = tokenCost + bestCost[i + w];
        if (candidateCost < bestCost[i]) {
          bestCost[i] = candidateCost;
          nextLen[i] = w;
        }
      }
    }
    if (i + 2 <= n) {
      const sub2 = s.slice(i, i + 2);
      if (sub2 === "zh" || sub2 === "ch" || sub2 === "sh") {
        const candidateCost = 22 + bestCost[i + 2];
        if (candidateCost < bestCost[i]) {
          bestCost[i] = candidateCost;
          nextLen[i] = 2;
        }
      }
    }
    const fallbackCost = 25 + bestCost[i + 1];
    if (fallbackCost < bestCost[i]) {
      bestCost[i] = fallbackCost;
      nextLen[i] = 1;
    }
  }

  const out: SyllableSpan[] = [];
  let pos = 0;
  while (pos < n) {
    const w = nextLen[pos];
    out.push({
      syllable: s.slice(pos, pos + w),
      rawStart: baseOffset + pos,
      rawEnd: baseOffset + pos + w,
    });
    pos += w;
  }
  return out;
}

export function segmentQuanpinChunk(chunk: string): string[] {
  return segmentQuanpinChunkWithSpans(chunk, 0).map((sp) => sp.syllable);
}

function getShuangpinTables(schemaId: string): {
  zeroMap: Record<string, string>;
  finalsMap: Record<string, string[]>;
} {
  switch (schemaId) {
    case "microsoft":
      return { zeroMap: MICROSOFT_ZERO_INITIALS, finalsMap: MICROSOFT_FINALS };
    case "sogou":
      return { zeroMap: MICROSOFT_ZERO_INITIALS, finalsMap: SOGOU_FINALS };
    case "ziranma":
      return { zeroMap: ZIRANMA_ZERO_INITIALS, finalsMap: ZIRANMA_FINALS };
    case "xiaohe":
    case "moqi":
    default:
      return { zeroMap: XIAOHE_ZERO_INITIALS, finalsMap: XIAOHE_FINALS };
  }
}

function decodeShuangpinPair(
  pair: string,
  schemaId: string
): { syllable: string; valid: boolean } {
  const { zeroMap, finalsMap } = getShuangpinTables(schemaId);

  if (zeroMap[pair]) {
    return { syllable: zeroMap[pair], valid: true };
  }

  const c1 = pair[0];
  const c2 = pair[1];
  const initial = SHUANGPIN_INITIALS[c1];
  const isJqxy = c1 === "j" || c1 === "q" || c1 === "x" || c1 === "y";

  // Microsoft & Sogou assign `ü` to `y`: jy/qy/xy/yy -> ju/qu/xu/yu
  if (isJqxy && c2 === "y" && (schemaId === "microsoft" || schemaId === "sogou")) {
    return { syllable: `${c1}u`, valid: true };
  }

  // Xiaohe / Moqi / Ziranma / Sogou: jv/qv/xv/yv -> ju/qu/xu/yu
  // (In Microsoft, `v` is ui/ve/ue so jv/qv/xv/yv -> jue/que/xue/yue via MICROSOFT_FINALS)
  if (isJqxy && c2 === "v" && schemaId !== "microsoft") {
    return { syllable: `${c1}u`, valid: true };
  }

  const finals = finalsMap[c2];
  if (initial && finals) {
    for (const fin of finals) {
      const candidate = initial + fin;
      if (VALID_SYLLABLES.has(candidate)) {
        return { syllable: candidate, valid: true };
      }
    }
  }

  if ((schemaId === "xiaohe" || schemaId === "moqi") && XIAOHE_UNUSED_PAIR_FALLBACK[pair]) {
    return { syllable: XIAOHE_UNUSED_PAIR_FALLBACK[pair], valid: true };
  }

  return { syllable: pair.replace(/;/g, "ing"), valid: false };
}

function expandShuangpinChunkWithSpans(
  chunk: string,
  schemaId: string,
  baseOffset: number
): SyllableSpan[] {
  const s = toAsciiLowerPreserveLength(chunk);
  if (!s) return [];

  const spans: SyllableSpan[] = [];
  let hasInvalidPair = false;
  let i = 0;
  while (i + 1 < s.length) {
    const pair = s.slice(i, i + 2);
    const decoded = decodeShuangpinPair(pair, schemaId);
    if (!decoded.valid) {
      hasInvalidPair = true;
    }
    spans.push({
      syllable: decoded.syllable,
      rawStart: baseOffset + i,
      rawEnd: baseOffset + i + 2,
    });
    i += 2;
  }

  if (
    hasInvalidPair &&
    (schemaId === "xiaohe" || schemaId === "moqi") &&
    XIAOHE_SHORTHAND_CHUNKS[s]
  ) {
    return XIAOHE_SHORTHAND_CHUNKS[s].map((sp) => ({
      syllable: sp.syllable,
      rawStart: baseOffset + sp.start,
      rawEnd: baseOffset + sp.end,
    }));
  }

  // Trailing odd single initial letter ('v'->'zh', 'i'->'ch', 'u'->'sh', others as-is)
  if (i < s.length) {
    const tail = s[i];
    if (tail !== ";") {
      spans.push({
        syllable: SHUANGPIN_INITIALS[tail] ?? tail,
        rawStart: baseOffset + i,
        rawEnd: baseOffset + i + 1,
      });
    } else if (spans.length > 0) {
      spans[spans.length - 1].rawEnd = baseOffset + i + 1;
    }
  }

  return spans;
}

export function expandInputBySchema(rawInput: string, schemaId: string): ExpandedInput {
  const normalizedFull = rawInput.replace(/ü/gi, "v");
  const schema = getSchema(schemaId);

  if (schema.type === "wubi") {
    const clean = normalizedFull.toLowerCase().replace(/[^a-z]/g, "");
    const spans: SyllableSpan[] =
      rawInput.length > 0
        ? [{ syllable: clean || rawInput, rawStart: 0, rawEnd: rawInput.length }]
        : [];
    return {
      syllables: clean ? [clean] : [],
      spans,
      expandedPinyin: clean,
      cleanPinyin: clean,
      displayPreedit: rawInput,
      inlinePreedit: rawInput,
    };
  }

  if (schema.type === "japanese") {
    const conv = convertRomajiToKana(rawInput);
    const spans: SyllableSpan[] =
      rawInput.length > 0
        ? [{ syllable: conv.finalizedHiragana, rawStart: 0, rawEnd: rawInput.length }]
        : [];
    return {
      syllables: rawInput.length > 0 ? [conv.finalizedHiragana] : [],
      spans,
      expandedPinyin: conv.finalizedHiragana,
      cleanPinyin: conv.finalizedHiragana,
      displayPreedit: conv.preedit || rawInput,
      inlinePreedit: conv.preedit || rawInput,
    };
  }

  if (schema.type === "chiboard") {
    const spans: SyllableSpan[] =
      rawInput.length > 0
        ? [{ syllable: rawInput, rawStart: 0, rawEnd: rawInput.length }]
        : [];
    return {
      syllables: rawInput.length > 0 ? [rawInput] : [],
      spans,
      expandedPinyin: normalizedFull,
      cleanPinyin: normalizedFull.toLowerCase().replace(/\s+/g, ""),
      displayPreedit: rawInput,
      inlinePreedit: rawInput,
    };
  }

  // Support both `[` and `` ` `` auxiliary delimiters at ANY input length
  // (only when input does not start with `[`/`` ` `` and prefix has non-apostrophe chars)
  let mainInput = normalizedFull;
  let auxFilter: string | undefined;
  let auxIdx = -1;
  let auxDelim = "[";

  if (!normalizedFull.startsWith("[") && !normalizedFull.startsWith("`")) {
    const bracketIdx = normalizedFull.indexOf("[");
    const graveIdx = normalizedFull.indexOf("`");
    let candidateAuxIdx = -1;
    let candidateDelim = "[";
    if (bracketIdx > 0 && graveIdx > 0) {
      candidateAuxIdx = Math.min(bracketIdx, graveIdx);
      candidateDelim = bracketIdx <= graveIdx ? "[" : "`";
    } else if (bracketIdx > 0) {
      candidateAuxIdx = bracketIdx;
      candidateDelim = "[";
    } else if (graveIdx > 0) {
      candidateAuxIdx = graveIdx;
      candidateDelim = "`";
    }
    if (
      candidateAuxIdx > 0 &&
      normalizedFull.slice(0, candidateAuxIdx).replace(/'/g, "").length > 0
    ) {
      auxIdx = candidateAuxIdx;
      auxDelim = candidateDelim;
    }
  }

  if (auxIdx > 0) {
    mainInput = normalizedFull.slice(0, auxIdx);
    auxFilter = normalizedFull
      .slice(auxIdx + 1)
      .toLowerCase()
      .replace(/[^a-z]/g, "");
  }

  const hasTrailingApos = mainInput.endsWith("'") && mainInput.length > 1;
  const partRanges: Array<{ text: string; start: number; end: number }> = [];
  let cursor = 0;
  while (cursor < mainInput.length) {
    while (cursor < mainInput.length && mainInput[cursor] === "'") {
      cursor++;
    }
    if (cursor >= mainInput.length) break;
    const start = cursor;
    while (cursor < mainInput.length && mainInput[cursor] !== "'") {
      cursor++;
    }
    partRanges.push({
      text: mainInput.slice(start, cursor),
      start,
      end: cursor,
    });
  }

  if (partRanges.length === 0) {
    return {
      syllables: [],
      spans: [],
      expandedPinyin: "",
      cleanPinyin: "",
      displayPreedit: "",
      inlinePreedit: "",
    };
  }

  const validPartRegex = schema.usesSemicolon ? /^[a-zA-Z;]+$/ : /^[a-zA-Z]+$/;
  const allSpans: SyllableSpan[] = [];
  const rawTokens: string[] = [];

  for (const part of partRanges) {
    if (!validPartRegex.test(part.text)) {
      allSpans.push({
        syllable: part.text,
        rawStart: part.start,
        rawEnd: part.end,
      });
      rawTokens.push(part.text);
      continue;
    }
    if (schema.type === "shuangpin") {
      const spSpans = expandShuangpinChunkWithSpans(part.text, schema.id, part.start);
      if (spSpans.length === 0) {
        if (allSpans.length > 0) {
          allSpans[allSpans.length - 1].rawEnd = part.end;
        } else {
          allSpans.push({
            syllable: part.text,
            rawStart: part.start,
            rawEnd: part.end,
          });
          rawTokens.push(part.text);
        }
      } else {
        allSpans.push(...spSpans);
        for (let i = 0; i < part.text.length; i += 2) {
          rawTokens.push(part.text.slice(i, i + 2));
        }
      }
    } else {
      const qSpans = segmentQuanpinChunkWithSpans(part.text, part.start);
      allSpans.push(...qSpans);
      for (const sp of qSpans) {
        rawTokens.push(sp.syllable);
      }
    }
  }

  // Extend last span's rawEnd to rawInput.length if aux suffix or trailing apostrophe is present
  if (allSpans.length > 0 && (auxIdx > 0 || hasTrailingApos)) {
    allSpans[allSpans.length - 1].rawEnd = rawInput.length;
  }

  const allSyllables = allSpans.map((sp) => sp.syllable);
  const cleanPinyin = allSyllables.join("");
  const auxSuffix = auxIdx > 0 ? `${auxDelim}${auxFilter ?? ""}` : "";
  const joinedPreedit = allSyllables.join("'") + (hasTrailingApos ? "'" : "") + auxSuffix;
  const inlinePreedit = rawTokens.join(" ") + (hasTrailingApos ? "'" : "") + auxSuffix;

  const expandedPinyin =
    schema.type === "quanpin"
      ? toAsciiLowerPreserveLength(mainInput)
          .replace(/([jqxy])v/g, "$1u")
          .replace(/lue/g, "lve")
          .replace(/nue/g, "nve")
      : allSyllables.join("'");

  return {
    syllables: allSyllables,
    spans: allSpans,
    expandedPinyin,
    cleanPinyin,
    displayPreedit: joinedPreedit,
    inlinePreedit,
    auxFilter: auxIdx > 0 ? auxFilter : undefined,
  };
}

export function getSchema(schemaId: string): SchemaDefinition {
  return hasSchema(schemaId) ? SCHEMAS[schemaId] : SCHEMAS.microsoft;
}
