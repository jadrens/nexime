import { Database } from "bun:sqlite";
import { existsSync, readFileSync } from "node:fs";
import type {
  NeximeTranslator,
  RichCandidate,
  TranslationContext,
} from "@nexime/sdk";
import {
  getDefaultBaseWordsPath,
  getDefaultCustomPhrasesPath,
  getDefaultLexiconPath,
  getDefaultSingleCharsPath,
} from "../paths";
import { VALID_SYLLABLES } from "../schemas";

interface LexRow {
  word: string;
  boost: number;
  syls: string;
  src: string;
}

interface BaseWordRow {
  word: string;
  weight: number;
  syls: string;
}

type SingleCharEntry =
  | [
      char: string,
      weight: number,
      wbCodes: string,
      moqiCodes: string,
      flypyCodes: string,
      zrmCodes: string,
    ]
  | [char: string, weight: number, auxCsv: string, wbHint: string];

interface CharAuxBucket {
  wb: string[];
  moqi: string[];
  flypy: string[];
  zrm: string[];
  maxWeight: number;
}

interface SpanWord {
  word: string;
  quality: number;
  src: string;
  syls: string;
}

const SPAN_CACHE_MAX = 512;
const VITERBI_BEAM_K = 4;
const DAG_STEP_PENALTY = 2.8;

export function fuzzyCanonicalKey(pyClean: string): string {
  let s = pyClean.replace(/([zcs])h/g, "$1");
  s = s.replace(/([aei])ng/g, "$1n");
  s = s.replace(/lve/g, "lue").replace(/nve/g, "nue");
  return s;
}

function splitCsvCodes(csv: string | undefined): string[] {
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

function mergeIntoUnique(target: string[], incoming: string[], preferFront: boolean): void {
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

function checkApostropheBoundaries(sylsStr: string, expandedWithApos: string): boolean {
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

function isIncompleteSyllable(syl: string, isShuangpin: boolean): boolean {
  if (!syl) return false;
  if (syl === "zh" || syl === "ch" || syl === "sh") return true;
  if (!VALID_SYLLABLES.has(syl)) return true;
  if (isShuangpin && syl.length === 1 && syl !== "a" && syl !== "e" && syl !== "o") {
    return true;
  }
  return false;
}

export class SqliteLexiconTranslator implements NeximeTranslator {
  readonly name = "sqlite_lexicon";
  readonly mode = "sync" as const;
  readonly priority = 80;

  private db: Database | null = null;
  private baseDb: Database | null = null;
  private stmtBaseWords: ReturnType<Database["query"]> | null = null;
  private stmtExact: ReturnType<Database["query"]> | null = null;
  private stmtPrefixExact: ReturnType<Database["query"]> | null = null;
  private stmtJianpin: ReturnType<Database["query"]> | null = null;
  private stmtFuzzy: ReturnType<Database["query"]> | null = null;

  private singleChars: Record<string, SingleCharEntry[]> = {};
  private customPhrases: Record<string, string[]> = {};
  private pyCharWeight = new Map<string, number>();
  private charMaxWeight = new Map<string, number>();
  private charAuxIndex = new Map<string, CharAuxBucket>();
  private initialTopChars = new Map<string, Array<[char: string, weight: number]>>();
  private spanCache = new Map<string, SpanWord[]>();

  constructor(
    lexiconPath = getDefaultLexiconPath(),
    singleCharsPath = getDefaultSingleCharsPath(),
    customPhrasesPath = getDefaultCustomPhrasesPath(),
    baseWordsPath = getDefaultBaseWordsPath()
  ) {
    if (existsSync(baseWordsPath)) {
      let openedBase: Database | null = null;
      try {
        openedBase = new Database(baseWordsPath, { readonly: true });
        openedBase.exec("PRAGMA mmap_size = 67108864;");
        openedBase.exec("PRAGMA cache_size = -4096;");
        this.stmtBaseWords = openedBase.query<BaseWordRow, [string]>(
          "SELECT word, weight, syls FROM base_words WHERE py = ? LIMIT 24"
        );
        this.stmtBaseWords.get("yijing");
        this.baseDb = openedBase;
      } catch (err) {
        console.error("[SqliteLexiconTranslator] Failed to open rime_base_words:", err);
        this.stmtBaseWords = null;
        try {
          openedBase?.close();
        } catch {
          // ignore
        }
        this.baseDb = null;
      }
    }
    if (existsSync(singleCharsPath)) {
      try {
        this.singleChars = JSON.parse(readFileSync(singleCharsPath, "utf8")) as Record<
          string,
          SingleCharEntry[]
        >;
        this.buildCharIndices();
      } catch {
        this.singleChars = {};
      }
    }

    if (existsSync(customPhrasesPath)) {
      try {
        this.customPhrases = JSON.parse(readFileSync(customPhrasesPath, "utf8")) as Record<
          string,
          string[]
        >;
      } catch {
        this.customPhrases = {};
      }
    }

    if (!existsSync(lexiconPath)) {
      return;
    }
    let openedLex: Database | null = null;
    try {
      openedLex = new Database(lexiconPath, { readonly: true });
      openedLex.exec("PRAGMA mmap_size = 536870912;");
      openedLex.exec("PRAGMA cache_size = -16384;");
      openedLex.exec("PRAGMA temp_store = MEMORY;");

      this.stmtExact = openedLex.query<LexRow, [string]>(
        "SELECT word, boost, syls, src FROM exact_entries WHERE py = ? LIMIT 128"
      );
      this.stmtJianpin = openedLex.query<LexRow, [string]>(
        "SELECT word, boost, syls, src FROM jianpin_entries WHERE jp = ? ORDER BY boost DESC LIMIT 20"
      );
      this.stmtFuzzy = openedLex.query<LexRow, [string]>(
        "SELECT word, boost, syls, src FROM fuzzy_entries WHERE fkey = ? ORDER BY boost DESC LIMIT 20"
      );
      this.stmtPrefixExact = openedLex.query<LexRow, [string, string]>(
        "SELECT word, boost, syls, src FROM (SELECT word, boost, syls, src FROM exact_entries WHERE py >= ? AND py < ? LIMIT 96) ORDER BY boost DESC LIMIT 18"
      );

      // Warm SQLite mmap B-tree root pages once on startup so first keystroke is < 1ms
      this.stmtExact.get("nihao");
      this.stmtJianpin.get("nh");
      this.stmtFuzzy.get("nihao");
      this.db = openedLex;
    } catch (err) {
      console.error("[SqliteLexiconTranslator] Failed to open lexicon:", err);
      this.stmtExact = null;
      this.stmtJianpin = null;
      this.stmtFuzzy = null;
      this.stmtPrefixExact = null;
      try {
        openedLex?.close();
      } catch {
        // ignore
      }
      this.db = null;
    }
  }

  private buildCharIndices(): void {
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

    for (const py of Object.keys(this.singleChars)) {
      const entries = this.singleChars[py];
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
        const prevPyW = this.pyCharWeight.get(pyKey) ?? 0;
        if (weight > prevPyW) {
          this.pyCharWeight.set(pyKey, weight);
        }
        const prevMaxW = this.charMaxWeight.get(ch) ?? 0;
        if (weight > prevMaxW) {
          this.charMaxWeight.set(ch, weight);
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
          // Legacy 4-tuple fallback
          const allCodes = splitCsvCodes(row[2]);
          const wbHint = splitCsvCodes(row[3]);
          wb = wbHint.length > 0 ? wbHint : allCodes;
          moqi = allCodes;
          flypy = allCodes;
          zrm = allCodes;
        }

        const existing = this.charAuxIndex.get(ch);
        if (!existing) {
          this.charAuxIndex.set(ch, {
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
      this.initialTopChars.set(init, sorted);
    }
  }

  getCharAuxCodes(ch: string, schemaId: string): string[] {
    const bucket = this.charAuxIndex.get(ch);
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

  getPrimaryAuxHint(ch: string, schemaId: string): string {
    const codes = this.getCharAuxCodes(ch, schemaId);
    return codes[0] ?? "";
  }

  private matchesSingleCharAux(ch: string, aux: string, schemaId: string): boolean {
    const codes = this.getCharAuxCodes(ch, schemaId);
    return codes.some((c) => c.startsWith(aux));
  }

  /**
   * Multi-syllable `[` / `` ` `` variant-position / subsequence / last-char auxiliary matcher.
   * Returns > 0 bonus (base 120 + small specificity tie-breaker) when matched, or 0 on mismatch.
   */
  private scoreMultiCharAuxMatch(word: string, aux: string, schemaId: string): number {
    if (!aux) return 0;
    const chars = Array.from(word);
    const m = chars.length;
    if (m === 0) return 0;

    if (m === 1) {
      return this.matchesSingleCharAux(chars[0], aux, schemaId) ? 120 : 0;
    }

    const codesPerPos = chars.map((ch) => this.getCharAuxCodes(ch, schemaId));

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

  /**
   * Source-debiased & 8105 `charWeight`-normalized linguistic word quality.
   * Ensures everyday `rime_ice` vocabulary (`至于`, `如何`, `知道`, `但是`, `因为`, `可是`)
   * beats obscure `zhwiki`/`moegirl`/`thuocl` proper nouns (`洳河`, `挚虞`, `姪岛`, `丹噬`),
   * while preserving genuine high-frequency entities (`你好`, `可以`, `香风智乃`, `人工智能`).
   */
  private calibratedWordQuality(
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
      const w = (py ? this.pyCharWeight.get(`${py}:${ch}`) : undefined) ??
        this.charMaxWeight.get(ch) ??
        0.5;
      const lw = Math.log10(Math.max(0.5, w));
      // Cap per-char log weight at 4.05 (~11k count) so function particles don't over-boost rare bigrams
      sumCappedLog += Math.min(4.05, lw);
      if (lw < minLog) minLog = lw;
    }
    const avgLog = sumCappedLog / n;

    let srcQuality = 0;
    if (src === "rime_ice") {
      // [0.85 .. 1.60], top words sit at 1.565
      const t = Math.max(0, (boost - 0.85) / 0.75);
      const topWordBonus = boost >= 1.54 ? 0.28 : boost >= 1.48 ? 0.10 : 0;
      srcQuality = 1.20 + t * 1.65 + topWordBonus;
    } else if (src === "zhwiki") {
      // [1.50 .. 2.00]: 1.80 is default wiki title stub; 2.00 is high-freq word
      const t = Math.max(0, (boost - 1.50) / 0.50);
      srcQuality = boost >= 1.99 ? 2.45 + (t - 0.98) * 4.0 : 0.72 + t * 1.05;
    } else if (src === "thuocl") {
      // [2.00 .. 2.25]
      const t = Math.max(0, (boost - 2.00) / 0.25);
      srcQuality = 0.82 + t * 1.55;
    } else if (src === "moegirl") {
      // [2.25 .. 2.72]: 2.60 is default stub; >= 2.70 includes overwritten everyday words & major entities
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

  private getSpanWords(
    sylSlice: string[],
    isShuangpin: boolean,
    explicitAposInput?: string
  ): SpanWord[] {
    if ((!this.db && !this.baseDb) || sylSlice.length < 2) return [];
    const hasExplicitApos = Boolean(!isShuangpin && explicitAposInput?.includes("'"));
    const cacheKey = isShuangpin
      ? `sp:${sylSlice.join("'")}`
      : hasExplicitApos
        ? `qp_apos:${explicitAposInput}`
        : `qp:${sylSlice.join("")}`;
    const cached = this.spanCache.get(cacheKey);
    if (cached !== undefined) {
      // Refresh LRU position
      this.spanCache.delete(cacheKey);
      this.spanCache.set(cacheKey, cached);
      return cached;
    }

    const pySpan = sylSlice.join("");
    if (!pySpan || !/^[a-z]+$/.test(pySpan)) return [];

    const expectedSylStr = sylSlice.join(" ");
    const byWord = new Map<string, SpanWord>();

    // 1. Primary normative Rime-ice base_words corpus frequencies (`已经` 206450 >> `易经` 724)
    if (this.stmtBaseWords) {
      const baseRows = this.stmtBaseWords.all(pySpan) as BaseWordRow[];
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

    // 2. Extended lexicon (`pinyin_lexicon.sqlite`: ACG / slang / wiki entities like `香风智乃`)
    if (this.stmtExact) {
      const rows = this.stmtExact.all(pySpan) as LexRow[];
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
          quality: this.calibratedWordQuality(r.word, r.boost, r.syls, r.src),
          src: r.src,
          syls: r.syls,
        });
      }
    }

    const parsed = Array.from(byWord.values());
    parsed.sort((a, b) => b.quality - a.quality);
    const trimmed = parsed.slice(0, 12);

    if (this.spanCache.size >= SPAN_CACHE_MAX) {
      const oldest = this.spanCache.keys().next().value;
      if (oldest !== undefined) {
        this.spanCache.delete(oldest);
      }
    }
    this.spanCache.set(cacheKey, trimmed);
    return trimmed;
  }

  private getTrailingPrefixSpanWords(sylSlice: string[]): SpanWord[] {
    if (!this.db || !this.stmtPrefixExact || sylSlice.length < 2) return [];
    const pyPrefix = sylSlice.join("");
    if (!pyPrefix || !/^[a-z]+$/.test(pyPrefix)) return [];
    const upper =
      pyPrefix.slice(0, -1) + String.fromCharCode(pyPrefix.charCodeAt(pyPrefix.length - 1) + 1);
    const rows = this.stmtPrefixExact.all(pyPrefix, upper) as LexRow[];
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
        quality: this.calibratedWordQuality(r.word, r.boost, r.syls, r.src) - 0.15,
        src: r.src,
        syls: r.syls,
      });
    }

    out.sort((a, b) => b.quality - a.quality);
    return out.slice(0, VITERBI_BEAM_K);
  }

  private getTopCharsForSyllable(
    syl: string,
    isShuangpin: boolean,
    limit: number,
    aux: string,
    schemaId: string
  ): Array<[char: string, weight: number]> {
    const incomplete = isIncompleteSyllable(syl, isShuangpin);
    const rawList = !incomplete ? this.singleChars[syl] : undefined;

    if (rawList && rawList.length > 0) {
      if (!aux) {
        const count = Math.min(limit, rawList.length);
        const res: Array<[string, number]> = [];
        for (let i = 0; i < count; i++) {
          res.push([rawList[i][0], rawList[i][1]]);
        }
        return res;
      }
      // Boost aux-matching chars to the front when aux is active
      const matched: Array<[string, number]> = [];
      const fallback: Array<[string, number]> = [];
      for (let i = 0; i < rawList.length; i++) {
        const ch = rawList[i][0];
        const w = rawList[i][1];
        if (this.matchesSingleCharAux(ch, aux, schemaId) || (aux.length >= 2 && this.matchesSingleCharAux(ch, aux[0], schemaId))) {
          matched.push([ch, w * 100]);
          if (matched.length >= limit) break;
        } else if (fallback.length < limit) {
          fallback.push([ch, w]);
        }
      }
      return [...matched, ...fallback].slice(0, limit);
    }

    const initChars = this.initialTopChars.get(syl) ?? [];
    if (!aux) {
      return initChars.slice(0, limit);
    }
    const matched: Array<[string, number]> = [];
    const fallback: Array<[string, number]> = [];
    for (let i = 0; i < initChars.length; i++) {
      const [ch, w] = initChars[i];
      if (this.matchesSingleCharAux(ch, aux, schemaId)) {
        matched.push([ch, w * 100]);
        if (matched.length >= limit) break;
      } else if (fallback.length < limit) {
        fallback.push([ch, w]);
      }
    }
    return [...matched, ...fallback].slice(0, limit);
  }

  /**
   * `< 1ms` K-Best (`K=4`) Viterbi / Syllable-DAG Sentence Composer.
   */
  private composeSentencesDag(
    sylList: string[],
    isShuangpin: boolean,
    aux: string,
    schemaId: string
  ): Array<{ text: string; score: number; steps: number }> {
    const n = sylList.length;
    if (n < 2) return [];

    type BeamNode = { text: string; score: number; steps: number };
    const dp: BeamNode[][] = Array.from({ length: n + 1 }, () => []);
    dp[0] = [{ text: "", score: 0, steps: 0 }];

    const tailIncomplete = isIncompleteSyllable(sylList[n - 1], isShuangpin);

    for (let j = 1; j <= n; j++) {
      const maxSpan = Math.min(6, j);
      const nextByText = new Map<string, BeamNode>();

      for (let len = 1; len <= maxSpan; len++) {
        const i = j - len;
        const prevBeam = dp[i];
        if (prevBeam.length === 0) continue;

        if (len === 1) {
          const topChars = this.getTopCharsForSyllable(
            sylList[i],
            isShuangpin,
            VITERBI_BEAM_K,
            aux,
            schemaId
          );
          for (let cIdx = 0; cIdx < topChars.length; cIdx++) {
            const [ch, weight] = topChars[cIdx];
            const lw = Math.min(4.8, Math.log10(Math.max(0.5, weight)));
            let edgeScore = 1.15 + lw * 0.45 - DAG_STEP_PENALTY - cIdx * 0.04;
            if (aux && (this.matchesSingleCharAux(ch, aux, schemaId) || (j === n && this.matchesSingleCharAux(ch, aux, schemaId)))) {
              edgeScore += 2.2;
            }
            for (let pIdx = 0; pIdx < prevBeam.length; pIdx++) {
              const prev = prevBeam[pIdx];
              const text = prev.text + ch;
              const score = prev.score + edgeScore;
              const existing = nextByText.get(text);
              if (!existing || score > existing.score) {
                nextByText.set(text, { text, score, steps: prev.steps + 1 });
              }
            }
          }
        } else {
          const slice = sylList.slice(i, j);
          let spanWords = this.getSpanWords(slice, isShuangpin);
          if (spanWords.length === 0 && j === n && tailIncomplete && len <= 3) {
            spanWords = this.getTrailingPrefixSpanWords(slice);
          }
          if (spanWords.length === 0) continue;

          let selectedEdges: SpanWord[];
          if (!aux) {
            selectedEdges = spanWords.slice(0, VITERBI_BEAM_K);
          } else {
            // Ensure aux-matching span words aren't pruned before final beam
            const withAux = [...spanWords].sort((a, b) => {
              const aBonus = this.scoreMultiCharAuxMatch(a.word, aux, schemaId) > 0 ? 2.5 : 0;
              const bBonus = this.scoreMultiCharAuxMatch(b.word, aux, schemaId) > 0 ? 2.5 : 0;
              return b.quality + bBonus - (a.quality + aBonus);
            });
            selectedEdges = withAux.slice(0, VITERBI_BEAM_K);
          }

          for (let wIdx = 0; wIdx < selectedEdges.length; wIdx++) {
            const sw = selectedEdges[wIdx];
            const auxEdgeBonus =
              aux && this.scoreMultiCharAuxMatch(sw.word, aux, schemaId) > 0 ? 2.4 : 0;
            const edgeScore =
              len * sw.quality + auxEdgeBonus - DAG_STEP_PENALTY - wIdx * 0.03;

            for (let pIdx = 0; pIdx < prevBeam.length; pIdx++) {
              const prev = prevBeam[pIdx];
              const text = prev.text + sw.word;
              const score = prev.score + edgeScore;
              const existing = nextByText.get(text);
              if (!existing || score > existing.score) {
                nextByText.set(text, { text, score, steps: prev.steps + 1 });
              }
            }
          }
        }
      }

      dp[j] = Array.from(nextByText.values())
        .sort((a, b) => b.score - a.score)
        .slice(0, VITERBI_BEAM_K);
    }

    return dp[n];
  }

  isReady(): boolean {
    return this.db !== null || this.baseDb !== null;
  }

  warmup(): void {
    if (!this.db && !this.baseDb) return;
    try {
      this.translate({
        ic: "warmup",
        program: "",
        surroundingCtx: "",
        rawInput: "nihao",
        schemaId: "quanpin",
        typoTolerant: true,
        signal: new AbortController().signal,
        segments: [
          {
            raw: "nihao",
            tag: "pinyin",
            expandedPinyin: "ni'hao",
            displayPreedit: "ni'hao",
            syllables: ["ni", "hao"],
          },
        ],
      });
    } catch {
      // ignore warmup errors
    }
  }

  translate(ctx: TranslationContext): RichCandidate[] {
    const seg = ctx.segments[0];
    if (!seg || (seg.tag !== "pinyin" && seg.tag !== "shuangpin")) {
      return [];
    }

    const pyClean = seg.expandedPinyin.replace(/'/g, "").toLowerCase();
    if (!pyClean || !/^[a-z]+$/.test(pyClean)) {
      return [];
    }

    const sylList =
      seg.syllables && seg.syllables.length > 0
        ? seg.syllables
        : seg.expandedPinyin.split("'").filter(Boolean);
    const sylCount = sylList.length;
    const isShuangpin = seg.tag === "shuangpin";
    const aux = seg.auxFilter?.trim().toLowerCase() ?? "";

    const byWord = new Map<string, RichCandidate>();
    const upsert = (cand: RichCandidate) => {
      const prev = byWord.get(cand.text);
      if (!prev || cand.score > prev.score) {
        byWord.set(cand.text, cand);
      }
    };

    // 0. Rime `custom_phrase_zrm.txt` pinning (`score: 202 - idx * 4`, `consumedSyllables: sylCount`)
    if (
      !aux &&
      !seg.auxFilter &&
      (ctx.schemaId === "microsoft" ||
        ctx.schemaId === "ziranma" ||
        ctx.schemaId === "sogou")
    ) {
      const rawKey = seg.raw.replace(/'/g, "").toLowerCase();
      const pinned = this.customPhrases[rawKey];
      if (Array.isArray(pinned)) {
        for (let idx = 0; idx < pinned.length; idx++) {
          const w = pinned[idx];
          if (!w) continue;
          upsert({
            id: `cp_${idx}_${w}`,
            text: w,
            comment: "",
            score: 202 - idx * 4,
            source: "custom_phrase",
            consumedSyllables: sylCount,
          });
        }
      }
    }

    // 1. Single-Syllable Lookup (8105 + 41448 up to 120 chars, schema-specific hints, strict auxFilter)
    if (sylCount === 1) {
      const incomplete = isIncompleteSyllable(pyClean, isShuangpin);
      const charList = !incomplete ? (this.singleChars[pyClean] ?? []) : [];

      if (aux.length > 0) {
        let matched = 0;
        if (charList.length > 0) {
          for (let i = 0; i < charList.length; i++) {
            const ch = charList[i][0];
            if (this.matchesSingleCharAux(ch, aux, ctx.schemaId)) {
              upsert({
                id: `sc_aux_${matched}_${ch}`,
                text: ch,
                comment: this.getPrimaryAuxHint(ch, ctx.schemaId),
                score: 245 - matched * 0.5,
                source: "single_chars",
                consumedSyllables: 1,
              });
              matched++;
              if (matched >= 120) break;
            }
          }
        } else {
          const initChars = this.initialTopChars.get(pyClean) ?? [];
          for (let i = 0; i < initChars.length; i++) {
            const [ch] = initChars[i];
            if (this.matchesSingleCharAux(ch, aux, ctx.schemaId)) {
              upsert({
                id: `sc_aux_${matched}_${ch}`,
                text: ch,
                comment: this.getPrimaryAuxHint(ch, ctx.schemaId),
                score: 245 - matched * 0.5,
                source: "single_chars",
                consumedSyllables: 1,
              });
              matched++;
              if (matched >= 120) break;
            }
          }
        }
        // Strict auxFilter match when auxFilter is set
        return Array.from(byWord.values())
          .sort((a, b) => b.score - a.score)
          .slice(0, 120);
      }

      if (charList.length > 0) {
        const limit = Math.min(120, charList.length);
        for (let i = 0; i < limit; i++) {
          const ch = charList[i][0];
          upsert({
            id: `sc_${i}_${ch}`,
            text: ch,
            comment: this.getPrimaryAuxHint(ch, ctx.schemaId),
            score: 192 - i * 0.5,
            source: "single_chars",
            consumedSyllables: 1,
          });
        }
      } else {
        const initChars = this.initialTopChars.get(pyClean) ?? [];
        const limit = Math.min(120, initChars.length);
        for (let i = 0; i < limit; i++) {
          const [ch] = initChars[i];
          upsert({
            id: `sc_init_${i}_${ch}`,
            text: ch,
            comment: this.getPrimaryAuxHint(ch, ctx.schemaId),
            score: 192 - i * 0.5,
            source: "single_chars",
            consumedSyllables: 1,
          });
        }
      }
    }

    // 2. Multi-syllable & Lexicon Queries + K-Best Viterbi / Syllable-DAG Sentence Composer
    if (this.db || this.baseDb) {
      try {
        // 2a. Exact full-span phrase entries (calibrated by charWeight + source normalization)
        let exactHitCount = 0;
        if (sylCount >= 2) {
          const fullSpanWords = this.getSpanWords(sylList, isShuangpin, seg.expandedPinyin);
          exactHitCount = fullSpanWords.length;
          for (let i = 0; i < fullSpanWords.length; i++) {
            const sw = fullSpanWords[i];
            const isAcgEntity =
              sw.src === "moegirl" && Array.from(sw.word).length >= 3 && fullSpanWords.length <= 2;
            upsert({
              id: `lex_ex_${i}_${sw.word}`,
              text: sw.word,
              comment: "",
              score: 132 + sw.quality * 9.0 - i * 0.2,
              source: isAcgEntity ? "lexicon_acg" : "sqlite_lexicon",
              consumedSyllables: sylCount,
            });
          }
        } else if (this.stmtExact) {
          const exactRows = this.stmtExact.all(pyClean) as LexRow[];
          const validExact: Array<{ row: LexRow; quality: number }> = [];
          for (let i = 0; i < exactRows.length; i++) {
            const r = exactRows[i];
            if (seg.tag === "pinyin" && !checkApostropheBoundaries(r.syls, seg.expandedPinyin)) {
              continue;
            }
            if (isShuangpin) {
              const rSylCount = r.syls.split(" ").filter(Boolean).length;
              if (rSylCount !== sylCount || !checkApostropheBoundaries(r.syls, seg.expandedPinyin)) {
                continue;
              }
            }
            validExact.push({
              row: r,
              quality: this.calibratedWordQuality(r.word, r.boost, r.syls, r.src),
            });
          }
          validExact.sort((a, b) => b.quality - a.quality);
          exactHitCount = validExact.length;

          for (let i = 0; i < validExact.length; i++) {
            const { row: r, quality } = validExact[i];
            const isAcgEntity =
              r.src === "moegirl" && Array.from(r.word).length >= 3 && validExact.length <= 2;
            upsert({
              id: `lex_ex_${i}_${r.word}`,
              text: r.word,
              comment: "",
              score: 132 + quality * 9.0 - i * 0.2,
              source: isAcgEntity ? "lexicon_acg" : "sqlite_lexicon",
              consumedSyllables: sylCount,
            });
          }
        }

        // 2b. K-Best (`K=4`) Viterbi / Syllable-DAG Sentence Composer (`sylCount >= 2`)
        if (sylCount >= 2) {
          const composed = this.composeSentencesDag(sylList, isShuangpin, aux, ctx.schemaId);
          let dagRank = 0;
          for (const item of composed) {
            if (!byWord.has(item.text)) {
              upsert({
                id: `dag_${dagRank}_${item.text}`,
                text: item.text,
                comment: "",
                score: 146 - dagRank * 3,
                source: "sentence_dag",
                consumedSyllables: sylCount,
              });
            }
            dagRank++;
          }

          // 2c. Longest prefix sub-span phrases (`k = min(3, sylCount - 1)` down to `2`)
          let prefixRank = 0;
          for (let k = Math.min(3, sylCount - 1); k >= 2; k--) {
            const subWords = this.getSpanWords(sylList.slice(0, k), isShuangpin);
            const subLimit = Math.min(aux ? 8 : 4, subWords.length);
            for (let sIdx = 0; sIdx < subLimit; sIdx++) {
              const sw = subWords[sIdx];
              if (!byWord.has(sw.word)) {
                upsert({
                  id: `sub_${k}_${sIdx}_${sw.word}`,
                  text: sw.word,
                  comment: "",
                  score: 92 - prefixRank * 2,
                  source: "sqlite_lexicon",
                  consumedSyllables: k,
                });
                prefixRank++;
              }
            }
          }
        }

        // 2d. Jianpin entries (skip for single-syllable Shuangpin, `[iuv]` non-initials, & when auxFilter is active)
        const allowJianpin =
          Boolean(this.stmtJianpin) &&
          !aux &&
          pyClean.length >= 2 &&
          pyClean.length <= 10 &&
          !/[iuv]/.test(pyClean) &&
          !(isShuangpin && sylCount === 1);
        if (allowJianpin && this.stmtJianpin) {
          const jpRows = this.stmtJianpin.all(pyClean) as LexRow[];
          for (let i = 0; i < jpRows.length; i++) {
            const r = jpRows[i];
            const isAcgEntity = r.src === "moegirl" && Array.from(r.word).length >= 3;
            const baseJp = exactHitCount === 0 && sylCount >= 2 && !isShuangpin ? 96 : 74;
            upsert({
              id: `lex_jp_${i}_${r.word}`,
              text: r.word,
              comment: "",
              score: baseJp + r.boost * 3.5 - i * 0.1,
              source: isAcgEntity ? "lexicon_acg" : "sqlite_lexicon",
              consumedSyllables: sylCount,
            });
          }
        }

        // 2e. Fuzzy entries (zh/z, ch/c, sh/s, ang/an, eng/en, ing/in)
        if (!aux && ctx.typoTolerant && pyClean.length >= 2 && byWord.size < 8 && this.stmtFuzzy) {
          const fKey = fuzzyCanonicalKey(pyClean);
          const fuzzyRows = this.stmtFuzzy.all(fKey) as LexRow[];
          for (let i = 0; i < fuzzyRows.length; i++) {
            const r = fuzzyRows[i];
            if (byWord.has(r.word)) continue;
            if (isShuangpin) {
              const rSylCount = r.syls.split(" ").filter(Boolean).length;
              if (rSylCount !== sylCount) continue;
            }
            upsert({
              id: `lex_fz_${i}_${r.word}`,
              text: r.word,
              comment: "",
              score: 65 + r.boost * 3 - i * 0.1,
              source: "lexicon_fuzzy",
              consumedSyllables: sylCount,
            });
          }
        }

        // 2f. Trailing prefix fallback if still empty
        if (!aux && byWord.size === 0 && this.stmtPrefixExact && pyClean.length >= 1) {
          const upper =
            pyClean.slice(0, -1) + String.fromCharCode(pyClean.charCodeAt(pyClean.length - 1) + 1);
          const prefRows = this.stmtPrefixExact.all(pyClean, upper) as LexRow[];
          for (let i = 0; i < prefRows.length; i++) {
            const r = prefRows[i];
            upsert({
              id: `lex_pf_${i}_${r.word}`,
              text: r.word,
              comment: "",
              score: 55 + r.boost * 2 - i * 0.1,
              source: "sqlite_lexicon",
              consumedSyllables: sylCount,
            });
          }
        }
      } catch {
        // Gracefully degrade to in-memory singleChars if SQLite was closed or errored
      }
    }

    // 3. Rime-style 1st-syllable `single_chars` progressive fallback (`consumedSyllables: 1`)
    if (sylCount >= 2 && sylList[0]) {
      const firstSyl = sylList[0];
      const firstIncomplete = isIncompleteSyllable(firstSyl, isShuangpin);
      const firstSylChars = !firstIncomplete ? (this.singleChars[firstSyl] ?? []) : [];

      if (firstSylChars.length > 0) {
        const scanLimit = aux ? firstSylChars.length : Math.min(12, firstSylChars.length);
        let emitted = 0;
        for (let i = 0; i < scanLimit; i++) {
          const ch = firstSylChars[i][0];
          if (aux && !this.matchesSingleCharAux(ch, aux, ctx.schemaId)) continue;
          if (!byWord.has(ch)) {
            upsert({
              id: `sc_head_${emitted}_${ch}`,
              text: ch,
              comment: this.getPrimaryAuxHint(ch, ctx.schemaId),
              score: 48 - emitted * 0.5,
              source: "single_chars",
              consumedSyllables: 1,
            });
          }
          emitted++;
          if (emitted >= 12) break;
        }
      } else {
        const initChars = this.initialTopChars.get(firstSyl) ?? [];
        const scanLimit = aux ? initChars.length : Math.min(12, initChars.length);
        let emitted = 0;
        for (let i = 0; i < scanLimit; i++) {
          const [ch] = initChars[i];
          if (aux && !this.matchesSingleCharAux(ch, aux, ctx.schemaId)) continue;
          if (!byWord.has(ch)) {
            upsert({
              id: `sc_head_${emitted}_${ch}`,
              text: ch,
              comment: this.getPrimaryAuxHint(ch, ctx.schemaId),
              score: 48 - emitted * 0.5,
              source: "single_chars",
              consumedSyllables: 1,
            });
          }
          emitted++;
          if (emitted >= 12) break;
        }
      }
    }

    // 4. Multi-syllable `[` / `` ` `` aux filtering (`score += 120` on match, strict when aux is set)
    if (sylCount >= 2 && aux.length > 0) {
      const matchedCands: RichCandidate[] = [];
      for (const cand of byWord.values()) {
        const bonus = this.scoreMultiCharAuxMatch(cand.text, aux, ctx.schemaId);
        if (bonus > 0) {
          matchedCands.push({
            ...cand,
            score: cand.score + bonus,
          });
        }
      }
      return matchedCands.sort((a, b) => b.score - a.score).slice(0, 36);
    }

    const maxOut = sylCount === 1 ? 120 : 36;
    return Array.from(byWord.values())
      .sort((a, b) => b.score - a.score)
      .slice(0, maxOut);
  }

  close(): void {
    for (const stmt of [
      this.stmtBaseWords,
      this.stmtExact,
      this.stmtPrefixExact,
      this.stmtJianpin,
      this.stmtFuzzy,
    ]) {
      try {
        stmt?.finalize();
      } catch {
        // ignore
      }
    }
    this.stmtBaseWords = null;
    this.stmtExact = null;
    this.stmtPrefixExact = null;
    this.stmtJianpin = null;
    this.stmtFuzzy = null;
    const lexDb = this.db;
    const bDb = this.baseDb;
    this.db = null;
    this.baseDb = null;
    try {
      lexDb?.close();
    } catch {
      // ignore
    }
    try {
      bDb?.close();
    } catch {
      // ignore
    }
  }
}
