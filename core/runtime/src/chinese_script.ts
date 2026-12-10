import type { RichCandidate } from "@nexime/sdk";
import rawData from "./chinese_script_data.json";

export type OutputScript = "simplified" | "traditional";

interface CompiledTables {
  charMap: Map<string, string>;
  phraseMap: Map<string, string>;
  phraseFirstCp: Set<string>;
  maxPhraseLen: number;
}

function buildTables(
  packedPairs: string,
  multiChars: Record<string, string>,
  phrases: Record<string, string>
): CompiledTables {
  const charMap = new Map<string, string>();
  const cps = Array.from(packedPairs);
  for (let i = 0; i + 1 < cps.length; i += 2) {
    charMap.set(cps[i], cps[i + 1]);
  }
  for (const [k, v] of Object.entries(multiChars)) {
    const kCps = Array.from(k);
    if (kCps.length === 1) {
      charMap.set(kCps[0], v);
    }
  }

  const phraseMap = new Map<string, string>();
  const phraseFirstCp = new Set<string>();
  let maxPhraseLen = 2;
  for (const [k, v] of Object.entries(phrases)) {
    const kCps = Array.from(k);
    if (kCps.length >= 2) {
      phraseMap.set(k, v);
      phraseFirstCp.add(kCps[0]);
      if (kCps.length > maxPhraseLen) {
        maxPhraseLen = kCps.length;
      }
    }
  }
  return { charMap, phraseMap, phraseFirstCp, maxPhraseLen };
}

let t2sTables: CompiledTables | null = null;
let s2tTables: CompiledTables | null = null;

function getTables(script: OutputScript): CompiledTables {
  if (script === "traditional") {
    if (!s2tTables) {
      s2tTables = buildTables(
        rawData.stChars,
        rawData.stCharsMulti as Record<string, string>,
        rawData.stPhrases as Record<string, string>
      );
    }
    return s2tTables;
  }
  if (!t2sTables) {
    t2sTables = buildTables(
      rawData.tsChars,
      rawData.tsCharsMulti as Record<string, string>,
      rawData.tsPhrases as Record<string, string>
    );
  }
  return t2sTables;
}

export function convertChineseScript(text: string, script: OutputScript): string {
  if (!text) return text;
  const { charMap, phraseMap, phraseFirstCp, maxPhraseLen } = getTables(script);
  const cps = Array.from(text);

  let needsWork = false;
  for (let i = 0; i < cps.length; i++) {
    const cp = cps[i];
    if (charMap.has(cp) || phraseFirstCp.has(cp)) {
      needsWork = true;
      break;
    }
  }
  if (!needsWork) return text;

  const out: string[] = [];
  let i = 0;
  const n = cps.length;
  while (i < n) {
    const cp = cps[i];
    if (phraseFirstCp.has(cp) && i + 1 < n) {
      let matched = false;
      const upper = Math.min(maxPhraseLen, n - i);
      for (let span = upper; span >= 2; span--) {
        const sub = cps.slice(i, i + span).join("");
        const rep = phraseMap.get(sub);
        if (rep !== undefined) {
          out.push(rep);
          i += span;
          matched = true;
          break;
        }
      }
      if (matched) continue;
    }
    out.push(charMap.get(cp) ?? cp);
    i++;
  }
  const joined = out.join("");
  return joined === text ? text : joined;
}

export function toSimplifiedChinese(text: string): string {
  return convertChineseScript(text, "simplified");
}

export function toTraditionalChinese(text: string): string {
  return convertChineseScript(text, "traditional");
}

export function normalizeOutputScript(raw: unknown, fallback: OutputScript = "simplified"): OutputScript {
  if (raw === "traditional") return "traditional";
  if (raw === "simplified") return "simplified";
  return fallback;
}

export function normalizeCandidateScript(
  cand: RichCandidate,
  script: OutputScript
): RichCandidate {
  if (
    cand.rich?.placement === "grid-tile" ||
    cand.source === "raw_fallback" ||
    cand.source === "rime_tool" ||
    cand.source.startsWith("en_") ||
    cand.source === "mixed_en"
  ) {
    return cand;
  }
  // Preserve explicit single-codepoint rare-glyph lookup in `simplified` mode
  if (
    script === "simplified" &&
    (cand.source === "single_chars" || cand.source === "single_char") &&
    Array.from(cand.text).length === 1
  ) {
    return cand;
  }

  const normText = convertChineseScript(cand.text, script);
  const commitText = cand.action?.commitText;
  const normCommit = commitText ? convertChineseScript(commitText, script) : commitText;
  if (normText === cand.text && normCommit === commitText) {
    return cand;
  }
  return {
    ...cand,
    text: normText,
    action:
      cand.action && normCommit !== undefined && normCommit !== commitText
        ? { ...cand.action, commitText: normCommit }
        : cand.action,
  };
}
