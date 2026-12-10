import type { CandidateBadge, RichCandidate, TranslationContext } from "@nexime/sdk";
import { normalizeCandidateScript, type OutputScript } from "../chinese_script";
import type { SqliteLexiconTranslator } from "../translators/sqlite_lexicon";
import type { UserDictTranslator } from "../translators/user_dict";

export function mergeBadges(
  a?: CandidateBadge[],
  b?: CandidateBadge[]
): CandidateBadge[] | undefined {
  if (!a?.length && !b?.length) return undefined;
  const seen = new Set<string>();
  const merged: CandidateBadge[] = [];
  for (const item of [...(a ?? []), ...(b ?? [])]) {
    if (!seen.has(item.text)) {
      seen.add(item.text);
      merged.push(item);
    }
  }
  return merged;
}

export function candidateMatchesAux(
  lexicon: SqliteLexiconTranslator,
  word: string,
  aux: string,
  schemaId: string
): boolean {
  if (!aux) return true;
  const getCodes = lexicon.getCharAuxCodes?.bind(lexicon);
  if (!getCodes) return false;

  const chars = Array.from(word);
  if (chars.length === 0) return false;
  if (chars.length === 1) {
    return getCodes(chars[0], schemaId).some((code) => code.startsWith(aux));
  }

  const codesPerPos = chars.map((ch) => getCodes(ch, schemaId));
  if (aux.length >= 2) {
    let ptr = 0;
    for (let p = 0; p < chars.length && ptr < aux.length; p++) {
      if (codesPerPos[p].some((code) => code.startsWith(aux[ptr]))) {
        ptr++;
      }
    }
    if (ptr === aux.length) return true;
  }

  return codesPerPos.some((codes) => codes.some((code) => code.startsWith(aux)));
}

export function applyPageOneDiversity(
  ranked: RichCandidate[],
  totalSyls: number,
  _hasAi: Set<string>,
  hasNonAi: Set<string>
): RichCandidate[] {
  const pageSize = 6;
  if (ranked.length <= 1) return ranked;

  const keyOf = (c: RichCandidate) =>
    c.rich?.placement === "grid-tile" ? `grid:${c.id}` : `txt:${c.text}`;
  const hasAnyAi = ranked.some((c) => c.source === "qwen_daemon");
  const hasAnyNonAi = ranked.some(
    (c) => c.source !== "qwen_daemon" && c.source !== "raw_fallback"
  );

  if (!hasAnyAi && totalSyls < 4) {
    return ranked;
  }

  const prefix2Of = (text: string): string => {
    const chars = Array.from(text);
    return chars.length >= 3 ? chars[0] + chars[1] : "";
  };
  const isPrefixWord = (c: RichCandidate): boolean =>
    typeof c.consumedSyllables === "number" &&
    c.consumedSyllables >= 2 &&
    c.consumedSyllables < totalSyls;
  const isFullSpan = (c: RichCandidate): boolean =>
    !c.consumedSyllables || c.consumedSyllables >= totalSyls;

  const nonAiFullCands = ranked.filter(
    (c) =>
      hasNonAi.has(keyOf(c)) &&
      isFullSpan(c) &&
      c.source !== "single_chars" &&
      c.source !== "raw_fallback"
  );
  const topDistinctNonAiFull = nonAiFullCands.find(
    (c) => c.text !== ranked[0].text
  );
  const prefixWordCands = ranked.filter(isPrefixWord);

  const maxAiOnlyPage1 = totalSyls >= 4 ? 2 : 3;
  const maxAiTotalPage1 = hasAnyNonAi
    ? Math.min(pageSize - 2, totalSyls >= 4 ? 3 : 4)
    : pageSize;
  const targetPrefixSlots =
    totalSyls >= 4
      ? Math.min(2, prefixWordCands.length)
      : totalSyls === 3
        ? Math.min(1, prefixWordCands.length)
        : 0;

  const page1: RichCandidate[] = [];
  const pickedKeys = new Set<string>();
  const aiPrefix2Seen = new Set<string>();
  let aiOnlyCount = 0;
  let aiSourceCount = 0;
  let pickedPrefixCount = 0;

  const topDistinctKey = topDistinctNonAiFull ? keyOf(topDistinctNonAiFull) : "";

  const accept = (c: RichCandidate) => {
    const k = keyOf(c);
    if (pickedKeys.has(k)) return;
    pickedKeys.add(k);
    page1.push(c);
    if (c.source === "qwen_daemon") {
      aiSourceCount++;
      if (!hasNonAi.has(k)) {
        aiOnlyCount++;
      }
      const p2 = prefix2Of(c.text);
      if (p2) aiPrefix2Seen.add(p2);
    }
    if (isPrefixWord(c)) {
      pickedPrefixCount++;
    }
  };

  // Pass A: Score-ordered selection enforcing AI cap, AI prefix dedup, and reserved non-AI diversity slots
  for (const c of ranked) {
    if (page1.length >= pageSize) break;
    const k = keyOf(c);
    if (pickedKeys.has(k)) continue;

    const remNonAiFull =
      topDistinctKey && !pickedKeys.has(topDistinctKey) ? 1 : 0;
    const remPrefix = Math.max(0, targetPrefixSlots - pickedPrefixCount);
    const remReserved = remNonAiFull + remPrefix;
    const slotsLeft = pageSize - page1.length;

    const isAiSource = c.source === "qwen_daemon";
    const isAiOnly = isAiSource && !hasNonAi.has(k);
    const isPref = isPrefixWord(c);
    const isTargetNonAi = Boolean(topDistinctKey && k === topDistinctKey);

    if (isAiSource) {
      const p2 = prefix2Of(c.text);
      if (p2 && aiPrefix2Seen.has(p2)) continue;
      if (hasAnyNonAi) {
        if (isAiOnly && aiOnlyCount >= maxAiOnlyPage1) continue;
        if (aiSourceCount >= maxAiTotalPage1) continue;
        if (page1.length > 0 && slotsLeft <= remReserved) continue;
      }
    } else if (!isPref && !isTargetNonAi) {
      if (page1.length >= 1 && slotsLeft <= remReserved) continue;
    } else if (isPref) {
      if (page1.length >= 1 && slotsLeft <= remNonAiFull) continue;
    }

    accept(c);
  }

  // Pass B: Guarantee reserved distinct non-AI full-sentence & top prefix multi-char words
  if (
    topDistinctNonAiFull &&
    !pickedKeys.has(topDistinctKey) &&
    page1.length < pageSize
  ) {
    accept(topDistinctNonAiFull);
  }
  for (const pw of prefixWordCands) {
    if (pickedPrefixCount >= targetPrefixSlots || page1.length >= pageSize) {
      break;
    }
    accept(pw);
  }

  // Pass C: Fill any remaining page-1 slots with non-AI candidates first, then non-duplicate AI candidates
  for (const c of ranked) {
    if (page1.length >= pageSize) break;
    const k = keyOf(c);
    if (pickedKeys.has(k)) continue;
    if (c.source === "qwen_daemon") continue;
    accept(c);
  }
  for (const c of ranked) {
    if (page1.length >= pageSize) break;
    const k = keyOf(c);
    if (pickedKeys.has(k)) continue;
    const p2 = prefix2Of(c.text);
    if (c.source === "qwen_daemon" && p2 && aiPrefix2Seen.has(p2)) continue;
    if (
      hasAnyNonAi &&
      c.source === "qwen_daemon" &&
      !hasNonAi.has(k) &&
      aiOnlyCount >= maxAiOnlyPage1
    ) {
      continue;
    }
    accept(c);
  }

  // Append all deferred/overflow candidates as Page 2+ in original score order
  const result = [...page1];
  for (const c of ranked) {
    if (!pickedKeys.has(keyOf(c))) {
      result.push(c);
    }
  }
  return result;
}

export function deduplicateAndRankCandidates(
  candidates: RichCandidate[],
  ctx: TranslationContext,
  lexicon: SqliteLexiconTranslator,
  userDict: UserDictTranslator,
  outputScript: OutputScript = "simplified"
): RichCandidate[] {
  const seg = ctx.segments[0];
  const isPhonetic = Boolean(seg && (seg.tag === "pinyin" || seg.tag === "shuangpin"));
  const pyKey = isPhonetic
    ? seg!.expandedPinyin.replace(/'/g, "").toLowerCase()
    : "";
  const totalSyls = seg?.syllables?.length ?? 0;
  const aux = seg?.auxFilter?.trim().toLowerCase() ?? "";

  const byKey = new Map<string, RichCandidate>();
  const hasAi = new Set<string>();
  const hasNonAi = new Set<string>();
  const demotedFallback: RichCandidate[] = [];

  for (const rawCand of candidates) {
    const c = normalizeCandidateScript(rawCand, outputScript);
    const isUserDictSource =
      c.source === "user_dict" || c.source === "user_dict_prefix";

    if (aux.length > 0 && isUserDictSource) {
      if (totalSyls === 1 && Array.from(c.text).length !== 1) {
        continue;
      }
      if (!candidateMatchesAux(lexicon, c.text, aux, ctx.schemaId)) {
        demotedFallback.push({ ...c, score: Math.min(c.score, 25) });
        continue;
      }
    }

    // Grid tiles (stickers/images) each have distinct visual IDs
    const dedupKey = c.rich?.placement === "grid-tile" ? `grid:${c.id}` : `txt:${c.text}`;
    if (c.source === "qwen_daemon") {
      hasAi.add(dedupKey);
    } else if (c.source !== "raw_fallback") {
      hasNonAi.add(dedupKey);
    }

    let freqBoost = 0;
    const isFullSpan = !c.consumedSyllables || c.consumedSyllables >= totalSyls;
    if (
      pyKey &&
      !isUserDictSource &&
      isFullSpan &&
      (!aux || candidateMatchesAux(lexicon, c.text, aux, ctx.schemaId))
    ) {
      const userFreq = userDict.getWordFreq(pyKey, c.text);
      if (userFreq > 0) {
        freqBoost = 18 + Math.min(36, Math.max(0, (userFreq - 1) * 6));
      }
    }

    const adjustedScore = c.score + freqBoost;
    const prev = byKey.get(dedupKey);
    if (!prev) {
      byKey.set(dedupKey, {
        ...c,
        score: adjustedScore,
        source: freqBoost > 0 ? "user_dict" : c.source,
      });
    } else {
      const primary = adjustedScore > prev.score ? c : prev;
      const secondary = adjustedScore > prev.score ? prev : c;
      let mergedSource = primary.source;
      if (
        freqBoost > 0 ||
        primary.source === "user_dict" ||
        secondary.source === "user_dict"
      ) {
        mergedSource = "user_dict";
      } else if (
        primary.source === "lexicon_acg" ||
        secondary.source === "lexicon_acg"
      ) {
        mergedSource = "lexicon_acg";
      }
      const primaryConsumed = isPhonetic
        ? (primary.consumedSyllables ?? (totalSyls > 0 ? totalSyls : undefined))
        : (primary.consumedSyllables ?? secondary.consumedSyllables);
      byKey.set(dedupKey, {
        ...primary,
        score: Math.max(adjustedScore, prev.score),
        source: mergedSource,
        comment: primary.comment || secondary.comment,
        badges: undefined,
        consumedSyllables: primaryConsumed,
        rich: primary.rich ?? secondary.rich,
        action: primary.action ?? secondary.action,
      });
    }
  }

  if (byKey.size === 0 && demotedFallback.length > 0) {
    for (const fb of demotedFallback) {
      byKey.set(`txt:${fb.text}`, fb);
    }
  }

  // Consensus boost when both AI (`qwen_daemon`) and non-AI lexicon/DAG agree on a full-span phrase
  if (isPhonetic && totalSyls >= 2 && aux.length === 0) {
    for (const [key, item] of byKey.entries()) {
      const isFullSpan = !item.consumedSyllables || item.consumedSyllables >= totalSyls;
      if (isFullSpan && hasAi.has(key) && hasNonAi.has(key)) {
        item.score += 12;
      }
    }
  }

  let ranked = Array.from(byKey.values()).sort((a, b) => b.score - a.score);
  if (isPhonetic) {
    for (const item of ranked) {
      if (item.rich || item.source === "raw_fallback") continue;
      const charCount = Array.from(item.text).length;
      if (charCount >= 2) {
        item.comment = "";
      } else if (charCount === 1 && !item.comment) {
        const hint = lexicon.getPrimaryAuxHint?.(item.text, ctx.schemaId);
        if (hint) {
          item.comment = hint;
        }
      }
    }

    if (
      totalSyls >= 2 &&
      aux.length === 0 &&
      !ranked.some((c) => c.rich?.placement === "grid-tile")
    ) {
      ranked = applyPageOneDiversity(ranked, totalSyls, hasAi, hasNonAi);
    }
  }

  return ranked;
}

export function collectDaemonHintCandidates(
  phase0Base: RichCandidate[],
  ctx: TranslationContext
): string[] {
  const seg = ctx.segments[0];
  if (!seg || (seg.tag !== "pinyin" && seg.tag !== "shuangpin")) return [];
  const totalSyls = seg.syllables?.length ?? 0;
  if (totalSyls < 2) return [];

  const allowedSources = new Set([
    "user_dict",
    "sentence_dag",
    "sqlite_lexicon",
    "lexicon_acg",
    "custom_phrase",
    "lexicon_fuzzy",
  ]);

  const sorted = [...phase0Base].sort((a, b) => b.score - a.score);
  const hints: string[] = [];
  const seen = new Set<string>();
  for (const c of sorted) {
    if (!allowedSources.has(c.source)) continue;
    const text = c.text?.trim();
    if (!text || seen.has(text) || /[A-Za-z]/.test(text)) continue;
    const isFull =
      c.consumedSyllables === totalSyls ||
      (c.consumedSyllables === undefined && Array.from(text).length === totalSyls);
    if (!isFull) continue;
    seen.add(text);
    hints.push(text);
    if (hints.length >= 3) break;
  }
  return hints;
}
