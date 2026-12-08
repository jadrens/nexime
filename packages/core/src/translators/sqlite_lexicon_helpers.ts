import type { Database } from "bun:sqlite";
import { VALID_SYLLABLES } from "../schemas";

export interface LexRow {
  word: string;
  boost: number;
  syls: string;
  src: string;
}

export interface BaseWordRow {
  word: string;
  weight: number;
  syls: string;
}

export type SingleCharEntry =
  | [
      char: string,
      weight: number,
      wbCodes: string,
      moqiCodes: string,
      flypyCodes: string,
      zrmCodes: string,
    ]
  | [char: string, weight: number, auxCsv: string, wbHint: string];

export interface CharAuxBucket {
  wb: string[];
  moqi: string[];
  flypy: string[];
  zrm: string[];
  maxWeight: number;
}

export interface SpanWord {
  word: string;
  quality: number;
  src: string;
  syls: string;
}

export interface LexiconQueryState {
  hasAnyDb: boolean;
  hasLexDb: boolean;
  stmtBaseWords: ReturnType<Database["query"]> | null;
  stmtExact: ReturnType<Database["query"]> | null;
  stmtFuzzy: ReturnType<Database["query"]> | null;
  stmtPrefixExact: ReturnType<Database["query"]> | null;
  singleChars: Record<string, SingleCharEntry[]>;
  pyCharWeight: Map<string, number>;
  charMaxWeight: Map<string, number>;
  charAuxIndex: Map<string, CharAuxBucket>;
  initialTopChars: Map<string, Array<[char: string, weight: number]>>;
  spanCache: Map<string, SpanWord[]>;
}

export const SPAN_CACHE_MAX = 512;
export const VITERBI_BEAM_K = 4;
export const DAG_STEP_PENALTY = 2.8;

export function fuzzyCanonicalKey(pyClean: string): string {
  let s = pyClean.replace(/([zcs])h/g, "$1");
  s = s.replace(/([aei])ng/g, "$1n");
  s = s.replace(/lve/g, "lue").replace(/nve/g, "nue");
  return s;
}

export function fuzzyCanonicalWithLn(syl: string): string {
  const f = fuzzyCanonicalKey(syl);
  return f.startsWith("n") ? `l${f.slice(1)}` : f;
}

export function countFuzzySylMismatches(
  entrySyls: string[],
  targetSyls: string[],
  allowLn: boolean
): number {
  if (entrySyls.length !== targetSyls.length) return -1;
  let mismatches = 0;
  for (let i = 0; i < targetSyls.length; i++) {
    const a = entrySyls[i];
    const b = targetSyls[i];
    if (a === b) continue;
    if (fuzzyCanonicalKey(a) === fuzzyCanonicalKey(b)) {
      mismatches++;
      continue;
    }
    if (allowLn && fuzzyCanonicalWithLn(a) === fuzzyCanonicalWithLn(b)) {
      mismatches++;
      continue;
    }
    return -1;
  }
  return mismatches;
}

export function splitCsvCodes(csv: string | undefined): string[] {
  if (!csv) return [];
  const out: string[] = [];
  for (const part of csv.split(",")) {
    const trimmed = part.trim().toLowerCase();
    if (trimmed && !out.includes(trimmed)) {
      out.push(trimmed);
    }
  }
  return out;
}

export function mergeIntoUnique(target: string[], incoming: string[], preferFront: boolean): void {
  if (incoming.length === 0) return;
  if (preferFront) {
    const merged = [...incoming];
    for (const c of target) {
      if (!merged.includes(c)) merged.push(c);
    }
    target.length = 0;
    target.push(...merged);
  } else {
    for (const c of incoming) {
      if (!target.includes(c)) target.push(c);
    }
  }
}

export function checkApostropheBoundaries(sylsStr: string, expandedWithApos: string): boolean {
  if (!expandedWithApos.includes("'")) return true;
  const boundaries = new Set<number>();
  let acc = 0;
  const parts = expandedWithApos.split("'").filter(Boolean);
  for (let i = 0; i + 1 < parts.length; i++) {
    acc += parts[i].length;
    boundaries.add(acc);
  }
  const ends = new Set<number>();
  let pos = 0;
  for (const s of sylsStr.split(" ")) {
    if (!s) continue;
    pos += s.length;
    ends.add(pos);
  }
  for (const b of boundaries) {
    if (!ends.has(b)) return false;
  }
  return true;
}

export function isIncompleteSyllable(syl: string, isShuangpin: boolean): boolean {
  if (!syl) return false;
  if (syl === "zh" || syl === "ch" || syl === "sh") return true;
  if (!VALID_SYLLABLES.has(syl)) return true;
  if (isShuangpin && syl.length === 1 && syl !== "a" && syl !== "e" && syl !== "o") {
    return true;
  }
  return false;
}

export function buildCharIndicesFromSingleChars(
  singleChars: Record<string, SingleCharEntry[]>,
  pyCharWeight: Map<string, number>,
  charMaxWeight: Map<string, number>,
  charAuxIndex: Map<string, CharAuxBucket>,
  initialTopChars: Map<string, Array<[char: string, weight: number]>>
): void {
  const initialMaps = new Map<string, Map<string, number>>();
  const initials = [
    "b", "p", "m", "f", "d", "t", "n", "l",
    "g", "k", "h", "j", "q", "x",
    "r", "z", "c", "s", "y", "w",
    "zh", "ch", "sh", "a", "e", "o",
  ];
  for (const init of initials) {
    initialMaps.set(init, new Map());
  }

  for (const py of Object.keys(singleChars)) {
    const entries = singleChars[py];
    if (!Array.isArray(entries)) continue;

    let initKey = "";
    if (py.startsWith("zh") || py.startsWith("ch") || py.startsWith("sh")) {
      initKey = py.slice(0, 2);
    } else if (py.length >= 1) {
      initKey = py[0];
    }
    const initBucket = initialMaps.get(initKey);

    for (const row of entries) {
      const ch = row[0];
      const weight = typeof row[1] === "number" ? row[1] : 1;
      const pyKey = `${py}:${ch}`;
      const prevPyW = pyCharWeight.get(pyKey) ?? 0;
      if (weight > prevPyW) {
        pyCharWeight.set(pyKey, weight);
      }
      const prevMaxW = charMaxWeight.get(ch) ?? 0;
      if (weight > prevMaxW) {
        charMaxWeight.set(ch, weight);
      }

      if (initBucket) {
        const prevInitW = initBucket.get(ch) ?? 0;
        if (weight > prevInitW) {
          initBucket.set(ch, weight);
        }
      }

      let wb: string[];
      let moqi: string[];
      let flypy: string[];
      let zrm: string[];
      if (row.length >= 6) {
        wb = splitCsvCodes(row[2]);
        moqi = splitCsvCodes(row[3]);
        flypy = splitCsvCodes(row[4]);
        zrm = splitCsvCodes(row[5]);
      } else {
        const allCodes = splitCsvCodes(row[2]);
        const wbHint = splitCsvCodes(row[3]);
        wb = wbHint.length > 0 ? wbHint : allCodes;
        moqi = allCodes;
        flypy = allCodes;
        zrm = allCodes;
      }

      const existing = charAuxIndex.get(ch);
      if (!existing) {
        charAuxIndex.set(ch, {
          wb,
          moqi,
          flypy,
          zrm,
          maxWeight: weight,
        });
      } else {
        const preferFront = weight > existing.maxWeight;
        if (preferFront) existing.maxWeight = weight;
        mergeIntoUnique(existing.wb, wb, preferFront);
        mergeIntoUnique(existing.moqi, moqi, preferFront);
        mergeIntoUnique(existing.flypy, flypy, preferFront);
        mergeIntoUnique(existing.zrm, zrm, preferFront);
      }
    }
  }

  for (const [init, chMap] of initialMaps.entries()) {
    const sorted = Array.from(chMap.entries())
      .sort((a, b) => b[1] - a[1])
      .slice(0, 120);
    initialTopChars.set(init, sorted);
  }
}

export function getCharAuxCodesFromIndex(
  charAuxIndex: Map<string, CharAuxBucket>,
  ch: string,
  schemaId: string
): string[] {
  const bucket = charAuxIndex.get(ch);
  if (!bucket) return [];
  switch (schemaId) {
    case "microsoft":
      return bucket.wb.length > 0 ? bucket.wb : bucket.moqi;
    case "xiaohe":
      return bucket.flypy.length > 0
        ? bucket.flypy
        : bucket.moqi.length > 0
          ? bucket.moqi
          : bucket.wb;
    case "ziranma":
      return bucket.zrm.length > 0
        ? bucket.zrm
        : bucket.moqi.length > 0
          ? bucket.moqi
          : bucket.wb;
    case "moqi":
    case "sogou":
    case "quanpin":
    default:
      return bucket.moqi.length > 0 ? bucket.moqi : bucket.wb;
  }
}

export function matchesSingleCharAuxInIndex(
  charAuxIndex: Map<string, CharAuxBucket>,
  ch: string,
  aux: string,
  schemaId: string
): boolean {
  const codes = getCharAuxCodesFromIndex(charAuxIndex, ch, schemaId);
  return codes.some((c) => c.startsWith(aux));
}

export function scoreMultiCharAuxMatchInIndex(
  charAuxIndex: Map<string, CharAuxBucket>,
  word: string,
  aux: string,
  schemaId: string
): number {
  if (!aux) return 0;
  const chars = Array.from(word);
  const m = chars.length;
  if (m === 0) return 0;

  if (m === 1) {
    return matchesSingleCharAuxInIndex(charAuxIndex, chars[0], aux, schemaId) ? 120 : 0;
  }

  const codesPerPos = chars.map((ch) => getCharAuxCodesFromIndex(charAuxIndex, ch, schemaId));

  // 1. Multi-character ordered subsequence across character aux prefixes (e.g. `ruhe[vw` -> 如何)
  if (aux.length >= 2) {
    let ptr = 0;
    for (let p = 0; p < m && ptr < aux.length; p++) {
      const chAuxLetter = aux[ptr];
      if (codesPerPos[p].some((c) => c.startsWith(chAuxLetter))) {
        ptr++;
      }
    }
    if (ptr === aux.length) {
      return 120.6;
    }
  }

  // 2. Last-character aux prefix match (classic phrase-tail auxiliary code)
  if (codesPerPos[m - 1].some((c) => c.startsWith(aux))) {
    return 120.4;
  }

  // 3. Variant-position single-character aux prefix match (1st char or any interior char)
  for (let p = 0; p < m - 1; p++) {
    if (codesPerPos[p].some((c) => c.startsWith(aux))) {
      return p === 0 ? 120.2 : 120.0;
    }
  }

  return 0;
}

export function calibratedWordQualityWithWeights(
  pyCharWeight: Map<string, number>,
  charMaxWeight: Map<string, number>,
  word: string,
  boost: number,
  sylsStr: string,
  src: string
): number {
  const chars = Array.from(word);
  const n = Math.max(1, chars.length);
  const syls = sylsStr.split(" ").filter(Boolean);

  let sumCappedLog = 0;
  let minLog = 10;
  for (let i = 0; i < n; i++) {
    const ch = chars[i];
    const py = syls[i] ?? "";
    const w =
      (py ? pyCharWeight.get(`${py}:${ch}`) : undefined) ??
      charMaxWeight.get(ch) ??
      0.5;
    const lw = Math.log10(Math.max(0.5, w));
    sumCappedLog += Math.min(4.05, lw);
    if (lw < minLog) minLog = lw;
  }
  const avgLog = sumCappedLog / n;

  let srcQuality = 0;
  if (src === "rime_ice") {
    const t = Math.max(0, (boost - 0.85) / 0.75);
    const topWordBonus = boost >= 1.54 ? 0.28 : boost >= 1.48 ? 0.10 : 0;
    srcQuality = 1.20 + t * 1.65 + topWordBonus;
  } else if (src === "zhwiki") {
    const t = Math.max(0, (boost - 1.50) / 0.50);
    srcQuality = boost >= 1.99 ? 2.45 + (t - 0.98) * 4.0 : 0.72 + t * 1.05;
  } else if (src === "thuocl") {
    const t = Math.max(0, (boost - 2.00) / 0.25);
    srcQuality = 0.82 + t * 1.55;
  } else if (src === "moegirl") {
    if (boost >= 2.70) {
      srcQuality = 2.32 + (boost - 2.70) * 15.0;
    } else {
      const t = Math.max(0, (boost - 2.25) / 0.45);
      srcQuality = 0.78 + t * 0.92;
    }
  } else {
    srcQuality = 1.40;
  }

  const charBonus = avgLog * 0.30 + Math.min(3.55, minLog) * 0.24;
  const lenEntityBonus = n >= 3 ? (n - 2) * 0.55 : 0;
  return srcQuality + charBonus + lenEntityBonus;
}

export function querySpanWords(
  st: LexiconQueryState,
  sylSlice: string[],
  isShuangpin: boolean,
  explicitAposInput?: string
): SpanWord[] {
  if (!st.hasAnyDb || sylSlice.length < 2) return [];
  const hasExplicitApos = Boolean(!isShuangpin && explicitAposInput?.includes("'"));
  const cacheKey = isShuangpin
    ? `sp:${sylSlice.join("'")}`
    : hasExplicitApos
      ? `qp_apos:${explicitAposInput}`
      : `qp:${sylSlice.join("")}`;
  const cached = st.spanCache.get(cacheKey);
  if (cached !== undefined) {
    st.spanCache.delete(cacheKey);
    st.spanCache.set(cacheKey, cached);
    return cached;
  }

  const pySpan = sylSlice.join("");
  if (!pySpan || !/^[a-z]+$/.test(pySpan)) return [];

  const expectedSylStr = sylSlice.join(" ");
  const byWord = new Map<string, SpanWord>();

  if (st.stmtBaseWords) {
    const baseRows = st.stmtBaseWords.all(pySpan) as BaseWordRow[];
    for (let i = 0; i < baseRows.length; i++) {
      const b = baseRows[i];
      if (isShuangpin) {
        if (b.syls !== expectedSylStr) continue;
      } else {
        const bSylCount = b.syls ? b.syls.split(" ").filter(Boolean).length : 0;
        if (bSylCount < 2) continue;
        if (hasExplicitApos && !checkApostropheBoundaries(b.syls, explicitAposInput!)) {
          continue;
        }
      }
      const wordChars = Array.from(b.word).length;
      const logW = Math.log10(Math.max(1, b.weight));
      const quality = 2.75 + logW * 0.62 + (wordChars >= 3 ? (wordChars - 2) * 0.60 : 0);
      byWord.set(b.word, {
        word: b.word,
        quality,
        src: "rime_base",
        syls: b.syls,
      });
    }
  }

  if (st.stmtExact) {
    const rows = st.stmtExact.all(pySpan) as LexRow[];
    for (let i = 0; i < rows.length; i++) {
      const r = rows[i];
      if (byWord.has(r.word)) continue;
      if (isShuangpin) {
        if (r.syls !== expectedSylStr) continue;
      } else {
        const rSylCount = r.syls ? r.syls.split(" ").filter(Boolean).length : 0;
        if (rSylCount < 2) continue;
        if (hasExplicitApos && !checkApostropheBoundaries(r.syls, explicitAposInput!)) {
          continue;
        }
      }
      byWord.set(r.word, {
        word: r.word,
        quality: calibratedWordQualityWithWeights(
          st.pyCharWeight,
          st.charMaxWeight,
          r.word,
          r.boost,
          r.syls,
          r.src
        ),
        src: r.src,
        syls: r.syls,
      });
    }
  }

  const parsed = Array.from(byWord.values());
  parsed.sort((a, b) => b.quality - a.quality);
  const trimmed = parsed.slice(0, 12);

  if (st.spanCache.size >= SPAN_CACHE_MAX) {
    const oldest = st.spanCache.keys().next().value;
    if (oldest !== undefined) {
      st.spanCache.delete(oldest);
    }
  }
  st.spanCache.set(cacheKey, trimmed);
  return trimmed;
}

export function queryFuzzySpanWords(
  st: LexiconQueryState,
  sylSlice: string[],
  isShuangpin: boolean
): SpanWord[] {
  if (!st.hasAnyDb || sylSlice.length < 2) return [];
  const cacheKey = `fz:${isShuangpin ? "sp" : "qp"}:${sylSlice.join("'")}`;
  const cached = st.spanCache.get(cacheKey);
  if (cached !== undefined) {
    st.spanCache.delete(cacheKey);
    st.spanCache.set(cacheKey, cached);
    return cached;
  }

  const pySpan = sylSlice.join("");
  if (!pySpan || !/^[a-z]+$/.test(pySpan)) return [];

  const byWord = new Map<string, SpanWord>();
  const addCandidate = (sw: SpanWord) => {
    const prev = byWord.get(sw.word);
    if (!prev || sw.quality > prev.quality) {
      byWord.set(sw.word, sw);
    }
  };

  if (st.stmtFuzzy) {
    const fKey = fuzzyCanonicalKey(pySpan);
    const rows = st.stmtFuzzy.all(fKey) as LexRow[];
    for (let i = 0; i < rows.length; i++) {
      const r = rows[i];
      const rSyls = r.syls ? r.syls.split(" ").filter(Boolean) : [];
      const mm = countFuzzySylMismatches(rSyls, sylSlice, false);
      if (mm <= 0 || mm > 2) continue;
      const baseQ = calibratedWordQualityWithWeights(
        st.pyCharWeight,
        st.charMaxWeight,
        r.word,
        r.boost,
        r.syls,
        r.src
      );
      addCandidate({
        word: r.word,
        quality: baseQ - 0.75 * mm,
        src: "lexicon_fuzzy",
        syls: r.syls,
      });
    }
  }

  if (byWord.size === 0 && sylSlice.length <= 4) {
    for (let pos = 0; pos < sylSlice.length; pos++) {
      const orig = sylSlice[pos];
      if (!orig || (orig[0] !== "l" && orig[0] !== "n")) continue;
      const altSyl = (orig[0] === "l" ? "n" : "l") + orig.slice(1);
      if (!VALID_SYLLABLES.has(altSyl)) continue;

      const altSlice = [...sylSlice];
      altSlice[pos] = altSyl;
      const altExact = querySpanWords(st, altSlice, isShuangpin);
      for (const sw of altExact) {
        addCandidate({
          word: sw.word,
          quality: sw.quality - 0.95,
          src: "lexicon_fuzzy",
          syls: sw.syls,
        });
      }
      if (altExact.length === 0 && st.stmtFuzzy) {
        const altFKey = fuzzyCanonicalKey(altSlice.join(""));
        const fRows = st.stmtFuzzy.all(altFKey) as LexRow[];
        for (let i = 0; i < fRows.length; i++) {
          const r = fRows[i];
          const rSyls = r.syls ? r.syls.split(" ").filter(Boolean) : [];
          const mm = countFuzzySylMismatches(rSyls, sylSlice, true);
          if (mm <= 0 || mm > 2) continue;
          const baseQ = calibratedWordQualityWithWeights(
            st.pyCharWeight,
            st.charMaxWeight,
            r.word,
            r.boost,
            r.syls,
            r.src
          );
          addCandidate({
            word: r.word,
            quality: baseQ - 0.95 * mm,
            src: "lexicon_fuzzy",
            syls: r.syls,
          });
        }
      }
    }
  }

  const parsed = Array.from(byWord.values())
    .sort((a, b) => b.quality - a.quality)
    .slice(0, 6);

  if (st.spanCache.size >= SPAN_CACHE_MAX) {
    const oldest = st.spanCache.keys().next().value;
    if (oldest !== undefined) {
      st.spanCache.delete(oldest);
    }
  }
  st.spanCache.set(cacheKey, parsed);
  return parsed;
}

export function queryTrailingPrefixSpanWords(
  st: LexiconQueryState,
  sylSlice: string[]
): SpanWord[] {
  if (!st.hasLexDb || !st.stmtPrefixExact || sylSlice.length < 2) return [];
  const pyPrefix = sylSlice.join("");
  if (!pyPrefix || !/^[a-z]+$/.test(pyPrefix)) return [];
  const upper =
    pyPrefix.slice(0, -1) + String.fromCharCode(pyPrefix.charCodeAt(pyPrefix.length - 1) + 1);
  const rows = st.stmtPrefixExact.all(pyPrefix, upper) as LexRow[];
  const len = sylSlice.length;
  const lastInit = sylSlice[len - 1];
  const out: SpanWord[] = [];

  for (let i = 0; i < rows.length; i++) {
    const r = rows[i];
    const rSyls = r.syls.split(" ").filter(Boolean);
    if (rSyls.length !== len) continue;
    let headMatch = true;
    for (let m = 0; m < len - 1; m++) {
      if (rSyls[m] !== sylSlice[m]) {
        headMatch = false;
        break;
      }
    }
    if (!headMatch) continue;
    const tailSyl = rSyls[len - 1];
    if (!tailSyl.startsWith(lastInit)) continue;
    if (
      (lastInit === "z" || lastInit === "c" || lastInit === "s") &&
      tailSyl.startsWith(`${lastInit}h`)
    ) {
      continue;
    }
    out.push({
      word: r.word,
      quality:
        calibratedWordQualityWithWeights(
          st.pyCharWeight,
          st.charMaxWeight,
          r.word,
          r.boost,
          r.syls,
          r.src
        ) - 0.15,
      src: r.src,
      syls: r.syls,
    });
  }

  out.sort((a, b) => b.quality - a.quality);
  return out.slice(0, VITERBI_BEAM_K);
}

export function queryTopCharsForSyllable(
  st: LexiconQueryState,
  syl: string,
  isShuangpin: boolean,
  limit: number,
  aux: string,
  schemaId: string
): Array<[char: string, weight: number]> {
  const incomplete = isIncompleteSyllable(syl, isShuangpin);
  const rawList = !incomplete ? st.singleChars[syl] : undefined;

  if (rawList && rawList.length > 0) {
    if (!aux) {
      const count = Math.min(limit, rawList.length);
      const res: Array<[string, number]> = [];
      for (let i = 0; i < count; i++) {
        res.push([rawList[i][0], rawList[i][1]]);
      }
      return res;
    }
    const matched: Array<[string, number]> = [];
    const fallback: Array<[string, number]> = [];
    for (let i = 0; i < rawList.length; i++) {
      const ch = rawList[i][0];
      const w = rawList[i][1];
      if (
        matchesSingleCharAuxInIndex(st.charAuxIndex, ch, aux, schemaId) ||
        (aux.length >= 2 && matchesSingleCharAuxInIndex(st.charAuxIndex, ch, aux[0], schemaId))
      ) {
        matched.push([ch, w * 100]);
        if (matched.length >= limit) break;
      } else if (fallback.length < limit) {
        fallback.push([ch, w]);
      }
    }
    return [...matched, ...fallback].slice(0, limit);
  }

  const initChars = st.initialTopChars.get(syl) ?? [];
  if (!aux) {
    return initChars.slice(0, limit);
  }
  const matched: Array<[string, number]> = [];
  const fallback: Array<[string, number]> = [];
  for (let i = 0; i < initChars.length; i++) {
    const [ch, w] = initChars[i];
    if (matchesSingleCharAuxInIndex(st.charAuxIndex, ch, aux, schemaId)) {
      matched.push([ch, w * 100]);
      if (matched.length >= limit) break;
    } else if (fallback.length < limit) {
      fallback.push([ch, w]);
    }
  }
  return [...matched, ...fallback].slice(0, limit);
}
