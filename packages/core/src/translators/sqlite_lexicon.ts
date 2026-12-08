import { Database } from "bun:sqlite";
import { existsSync, readFileSync } from "node:fs";
import type {
  NeximeTranslator,
  RichCandidate,
  TranslationContext,
} from "@nexime/sdk";
import { translateJapaneseRomaji } from "../japanese_romaji";
import {
  getDefaultBaseWordsPath,
  getDefaultCustomPhrasesPath,
  getDefaultLexiconPath,
  getDefaultSingleCharsPath,
} from "../paths";
import {
  buildCharIndicesFromSingleChars,
  calibratedWordQualityWithWeights,
  checkApostropheBoundaries,
  DAG_STEP_PENALTY,
  fuzzyCanonicalKey,
  getCharAuxCodesFromIndex,
  isIncompleteSyllable,
  matchesSingleCharAuxInIndex,
  queryFuzzySpanWords,
  querySpanWords,
  queryTopCharsForSyllable,
  queryTrailingPrefixSpanWords,
  scoreMultiCharAuxMatchInIndex,
  VITERBI_BEAM_K,
  type BaseWordRow,
  type CharAuxBucket,
  type LexiconQueryState,
  type LexRow,
  type SingleCharEntry,
  type SpanWord,
} from "./sqlite_lexicon_helpers";

export { fuzzyCanonicalKey };

interface WubiExactRow {
  word: string;
  rank: number;
  weight: number;
}

interface WubiPrefixRow {
  code: string;
  word: string;
  weight: number;
}

const BUILTIN_WUBI_FALLBACK: Record<string, string[]> = {
  a: ["工", "戈", "七"],
  g: ["一", "王", "五"],
  gg: ["五", "一"],
  ggtt: ["五笔"],
  w: ["人", "八"],
  wq: ["你", "作"],
  vb: ["好", "如"],
  k: ["中", "口"],
  kh: ["中", "足"],
  l: ["国", "田"],
  f: ["地", "土"],
  d: ["在", "大"],
  s: ["要", "木"],
  r: ["的", "白"],
  e: ["有", "月"],
  t: ["和", "禾"],
  y: ["主", "言"],
  u: ["产", "立"],
  i: ["不", "水"],
  o: ["为", "火"],
  p: ["这", "之"],
  n: ["民", "已"],
  b: ["了", "子"],
  v: ["发", "女"],
  c: ["以", "又"],
  x: ["经", "纟"],
  q: ["我", "金"],
  h: ["上", "目"],
  j: ["是", "日"],
  m: ["同", "山"],
};

export class SqliteLexiconTranslator implements NeximeTranslator {
  readonly name = "sqlite_lexicon";
  readonly mode = "sync" as const;
  readonly priority = 80;

  private db: Database | null = null;
  private baseDb: Database | null = null;
  private stmtBaseWords: ReturnType<Database["query"]> | null = null;
  private stmtWubiExact: ReturnType<Database["query"]> | null = null;
  private stmtWubiPrefix: ReturnType<Database["query"]> | null = null;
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
        const hasWubiTable = openedBase
          .query<{ name: string }, []>(
            "SELECT name FROM sqlite_master WHERE type = 'table' AND name = 'wubi_words'"
          )
          .get();
        if (hasWubiTable) {
          this.stmtWubiExact = openedBase.query<WubiExactRow, [string, number]>(
            "SELECT word, rank, weight FROM wubi_words WHERE code = ? ORDER BY rank ASC LIMIT ?"
          );
          this.stmtWubiPrefix = openedBase.query<WubiPrefixRow, [string, string, number]>(
            "SELECT code, word, weight FROM wubi_words WHERE code > ? AND code < ? ORDER BY weight DESC LIMIT ?"
          );
        }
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
        buildCharIndicesFromSingleChars(
          this.singleChars,
          this.pyCharWeight,
          this.charMaxWeight,
          this.charAuxIndex,
          this.initialTopChars
        );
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

  private queryState(): LexiconQueryState {
    return {
      hasAnyDb: this.db !== null || this.baseDb !== null,
      hasLexDb: this.db !== null,
      stmtBaseWords: this.stmtBaseWords,
      stmtExact: this.stmtExact,
      stmtFuzzy: this.stmtFuzzy,
      stmtPrefixExact: this.stmtPrefixExact,
      singleChars: this.singleChars,
      pyCharWeight: this.pyCharWeight,
      charMaxWeight: this.charMaxWeight,
      charAuxIndex: this.charAuxIndex,
      initialTopChars: this.initialTopChars,
      spanCache: this.spanCache,
    };
  }

  getCharAuxCodes(ch: string, schemaId: string): string[] {
    return getCharAuxCodesFromIndex(this.charAuxIndex, ch, schemaId);
  }

  getPrimaryAuxHint(ch: string, schemaId: string): string {
    const codes = this.getCharAuxCodes(ch, schemaId);
    return codes[0] ?? "";
  }

  private matchesSingleCharAux(ch: string, aux: string, schemaId: string): boolean {
    return matchesSingleCharAuxInIndex(this.charAuxIndex, ch, aux, schemaId);
  }

  private scoreMultiCharAuxMatch(word: string, aux: string, schemaId: string): number {
    return scoreMultiCharAuxMatchInIndex(this.charAuxIndex, word, aux, schemaId);
  }

  private calibratedWordQuality(
    word: string,
    boost: number,
    sylsStr: string,
    src: string
  ): number {
    return calibratedWordQualityWithWeights(
      this.pyCharWeight,
      this.charMaxWeight,
      word,
      boost,
      sylsStr,
      src
    );
  }

  /**
   * `< 1ms` K-Best (`K=4`) Viterbi / Syllable-DAG Sentence Composer.
   */
  private composeSentencesDag(
    st: LexiconQueryState,
    sylList: string[],
    isShuangpin: boolean,
    aux: string,
    schemaId: string,
    typoTolerant: boolean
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
          const topChars = queryTopCharsForSyllable(
            st,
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
            if (aux && this.matchesSingleCharAux(ch, aux, schemaId)) {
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
          let spanWords = querySpanWords(st, slice, isShuangpin);
          if (spanWords.length === 0 && j === n && tailIncomplete && len <= 3) {
            spanWords = queryTrailingPrefixSpanWords(st, slice);
          }
          if (spanWords.length === 0 && typoTolerant && !aux) {
            spanWords = queryFuzzySpanWords(st, slice, isShuangpin);
          }
          if (spanWords.length === 0) continue;

          let selectedEdges: SpanWord[];
          if (!aux) {
            selectedEdges = spanWords.slice(0, VITERBI_BEAM_K);
          } else {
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
    if (!seg) {
      return [];
    }
    if (seg.tag === "japanese" || ctx.schemaId === "japanese") {
      return translateJapaneseRomaji(seg.raw, 40);
    }
    if (seg.tag === "wubi" || ctx.schemaId === "wubi86" || ctx.schemaId === "wubi_pinyin") {
      return this.translateWubi(ctx, seg.raw);
    }
    if (seg.tag !== "pinyin" && seg.tag !== "shuangpin") {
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
    const st = this.queryState();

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
        let exactHitCount = 0;
        if (sylCount >= 2) {
          const fullSpanWords = querySpanWords(st, sylList, isShuangpin, seg.expandedPinyin);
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
          const composed = this.composeSentencesDag(
            st,
            sylList,
            isShuangpin,
            aux,
            ctx.schemaId,
            ctx.typoTolerant
          );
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

          // 2c. Longest prefix sub-span phrases (`k = min(4, sylCount - 1)` down to `2`)
          let prefixRank = 0;
          for (let k = Math.min(4, sylCount - 1); k >= 2; k--) {
            const prefixSlice = sylList.slice(0, k);
            let subWords = querySpanWords(st, prefixSlice, isShuangpin);
            if (subWords.length === 0 && k >= 3 && ctx.typoTolerant && !aux) {
              subWords = queryFuzzySpanWords(st, prefixSlice, isShuangpin).slice(0, 2);
            }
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

        // 2d. Jianpin entries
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
      this.stmtWubiExact,
      this.stmtWubiPrefix,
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
    this.stmtWubiExact = null;
    this.stmtWubiPrefix = null;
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

  private translateWubi(ctx: TranslationContext, rawInput: string): RichCandidate[] {
    const code = rawInput.toLowerCase().replace(/[^a-z]/g, "");
    if (!code) return [];

    const allowPinyinMix = ctx.schemaId === "wubi_pinyin";
    const byWord = new Map<string, RichCandidate>();
    const upsert = (cand: RichCandidate) => {
      const prev = byWord.get(cand.text);
      if (!prev || cand.score > prev.score) {
        byWord.set(cand.text, cand);
      }
    };

    // 1. z-key Pinyin reverse lookup (e.g. `zwubi` -> 五笔)
    if (code.startsWith("z") && code.length > 1) {
      const pyQuery = code.slice(1);
      const revCands = this.translate({
        ...ctx,
        schemaId: "quanpin",
        rawInput: pyQuery,
        segments: [
          {
            tag: "pinyin",
            raw: pyQuery,
            expandedPinyin: pyQuery,
            displayPreedit: pyQuery,
            syllables: [pyQuery],
          },
        ],
      });
      for (let i = 0; i < Math.min(24, revCands.length); i++) {
        const c = revCands[i];
        if (!c) continue;
        upsert({
          ...c,
          id: `wubi_rev_${i}_${c.text}`,
          comment: c.comment ? `${c.comment} · z反查` : "z+拼音反查",
          score: 180 - i * 2,
          source: "wubi_reverse",
          consumedSyllables: 1,
        });
      }
      return Array.from(byWord.values()).sort((a, b) => b.score - a.score);
    }

    // 2. Exact Wubi 86 matches from bundled `wubi_words` table in `rime_base_words.sqlite`
    if (this.stmtWubiExact) {
      try {
        const rows = this.stmtWubiExact.all(code, 32) as WubiExactRow[];
        for (let i = 0; i < rows.length; i++) {
          const row = rows[i];
          if (!row?.word) continue;
          upsert({
            id: `wubi_ex_${i}_${row.word}`,
            text: row.word,
            comment: "",
            score: 210 - i * 2,
            source: "wubi_exact",
            consumedSyllables: 1,
          });
        }
      } catch {
        // ignore sqlite errors
      }
    }

    // 3. Built-in fallback Wubi 86 table (ensures core Wubi works even without sqlite file)
    const fallbackWords = BUILTIN_WUBI_FALLBACK[code];
    if (fallbackWords) {
      for (let i = 0; i < fallbackWords.length; i++) {
        const w = fallbackWords[i];
        if (!w || byWord.has(w)) continue;
        upsert({
          id: `wubi_fb_${i}_${w}`,
          text: w,
          comment: "",
          score: 205 - i * 2,
          source: "wubi_exact",
          consumedSyllables: 1,
        });
      }
    }

    // 4. Prefix Wubi matches when code length is 1..3
    if (code.length < 4 && this.stmtWubiPrefix) {
      try {
        const upper = `${code}\uffff`;
        const rows = this.stmtWubiPrefix.all(code, upper, 32) as WubiPrefixRow[];
        for (let i = 0; i < rows.length; i++) {
          const row = rows[i];
          if (!row?.word || byWord.has(row.word)) continue;
          const suffix = row.code.startsWith(code) ? row.code.slice(code.length) : "";
          upsert({
            id: `wubi_pf_${i}_${row.word}`,
            text: row.word,
            comment: suffix ? `~${suffix}` : "",
            score: 140 - i * 1.5,
            source: "wubi_prefix",
            consumedSyllables: 1,
          });
        }
      } catch {
        // ignore
      }
    }

    // 5. Mixed Pinyin fallback (`wubi_pinyin`)
    if (allowPinyinMix) {
      const pyCands = this.translate({
        ...ctx,
        schemaId: "quanpin",
        rawInput: code,
        segments: [
          {
            tag: "pinyin",
            raw: code,
            expandedPinyin: code,
            displayPreedit: code,
            syllables: [code],
          },
        ],
      });
      for (let i = 0; i < Math.min(16, pyCands.length); i++) {
        const c = pyCands[i];
        if (!c || byWord.has(c.text)) continue;
        upsert({
          ...c,
          id: `wubi_py_${i}_${c.text}`,
          comment: c.comment ? `${c.comment} · 拼` : "拼",
          score: 115 - i * 1.5,
          source: "wubi_pinyin_mix",
          consumedSyllables: 1,
        });
      }
    }

    return Array.from(byWord.values()).sort((a, b) => b.score - a.score);
  }
}
