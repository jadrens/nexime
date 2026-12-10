import type { Segment } from "@nexime/sdk";
import { VALID_SYLLABLES } from "./schemas";

export type CloudPinyinProvider = "auto" | "baidu" | "bing" | "google";
export interface CloudPinyinConfig {
  enabled: boolean;
  provider: CloudPinyinProvider;
}

export const CLOUD_PINYIN_PROVIDERS = ["auto", "baidu", "bing", "google"] as const;

export function normalizeCloudPinyin(raw?: Partial<CloudPinyinConfig>): CloudPinyinConfig {
  return {
    enabled: raw?.enabled !== false,
    provider: CLOUD_PINYIN_PROVIDERS.includes(raw?.provider ?? "auto") ? raw?.provider ?? "auto" : "auto",
  };
}

type Provider = Exclude<CloudPinyinProvider, "auto">;
type CloudWord = { text: string; consumedSyllables: number };
type FetchCloud = (url: string, init: RequestInit) => Promise<Response>;
const maxCandidates = 5;
const maxResponseBytes = 32 * 1024;

function parseCloud(body: string, provider: Provider, syllables: string[], query: string): CloudWord[] {
  const wrapped = provider === "bing" && !body.trimStart().startsWith("{");
  const data = JSON.parse(wrapped ? body.slice(body.indexOf("{"), body.lastIndexOf("}") + 1) : body);
  const group = data?.[0] === "SUCCESS" ? data?.[1]?.[0] : undefined;
  const raw: unknown = provider === "google" ? group?.[1] : provider === "baidu"
    ? data?.g?.map((x: { q?: string }) => x?.q)
    : data?.AS?.Results?.flatMap((x: { Suggests?: Array<{ Txt?: string }> }) =>
      x?.Suggests?.map((item) => item?.Txt) ?? []);
  if (!Array.isArray(raw)) return [];
  const seen = new Set<string>();
  const words: CloudWord[] = [];
  for (const [index, value] of raw.entries()) {
    if (typeof value !== "string") continue;
    const text = value.trim();
    if (!/^[\p{Script=Han}A-Za-z0-9]+$/u.test(text) || !/\p{Script=Han}/u.test(text) || seen.has(text)) continue;
    const han = Array.from(text).filter((char) => /\p{Script=Han}/u.test(char)).length;
    let consumedSyllables = syllables.length;
    const matched = provider === "google" ? group?.[3]?.matched_length?.[index] : undefined;
    if (matched != null) {
      if (!Number.isInteger(matched) || matched <= 0 || matched > query.length) continue;
      const prefix = query.slice(0, matched).replace(/'/g, "");
      consumedSyllables = syllables.findIndex((_, i) => syllables.slice(0, i + 1).join("") === prefix) + 1;
      if (!consumedSyllables) continue;
    } else if (provider === "google" && !/[A-Za-z0-9]/.test(text)) {
      consumedSyllables = Math.min(han, syllables.length);
    }
    if (provider !== "google" && han !== consumedSyllables) continue;
    seen.add(text);
    words.push({ text, consumedSyllables });
  }
  return words;
}

async function readBounded(response: Response): Promise<string> {
  if (!response.ok || !response.body) return "";
  const reader = response.body.getReader();
  const decoder = new TextDecoder();
  let bytes = 0, text = "";
  try {
    while (true) {
      const { done, value } = await reader.read();
      if (done) return text + decoder.decode();
      bytes += value.byteLength;
      if (bytes > maxResponseBytes) {
        await reader.cancel();
        return "";
      }
      text += decoder.decode(value, { stream: true });
    }
  } finally {
    reader.releaseLock();
  }
}

export class CloudPinyin {
  constructor(private fetchCloud: FetchCloud = (url, init) => fetch(url, init)) {}

  async lookup(
    segment: Segment,
    provider: CloudPinyinProvider,
    signal: AbortSignal,
    filter?: (words: CloudWord[]) => CloudWord[],
  ): Promise<CloudWord[]> {
    if (signal.aborted || (segment.tag !== "pinyin" && segment.tag !== "shuangpin") || segment.auxFilter) return [];
    const syllables = segment.syllables ?? [];
    const clean = syllables.join("");
    if (syllables.length < 2 || !/^[a-z]{4,}$/.test(clean)) return [];
    const fullSyllables = syllables.every((s) => VALID_SYLLABLES.has(s) || s === "lue" || s === "nue");
    if (!fullSyllables && clean.length > 6) return [];
    const delimited = segment.tag === "shuangpin" || segment.raw.includes("'") ||
      syllables.slice(1).some((s) => /^[aoe]/.test(s));
    const google = delimited ? syllables.join("'") : clean;
    const urls = {
      baidu: `https://www.baidu.com/sugrec?prod=pc&wd=${encodeURIComponent(clean)}`,
      bing: `https://api.bing.com/qsonhs.aspx?type=cb&mkt=zh-CN&q=${encodeURIComponent(clean)}`,
      google: `https://inputtools.google.com/request?text=${encodeURIComponent(google).replace(/'/g, "%27")}&itc=zh-t-i0-pinyin&num=5&cp=0&cs=1&ie=utf-8&oe=utf-8&app=nexime`,
    };
    const providers: Provider[] = provider === "auto" ? ["baidu", "bing", "google"] : [provider];
    for (const name of providers) {
      if (signal.aborted) return [];
      try {
        const response = await this.fetchCloud(urls[name], {
          signal: AbortSignal.any([signal, AbortSignal.timeout(2000)]),
          redirect: "error",
        });
        const words = parseCloud(await readBounded(response), name, syllables, name === "google" ? google : clean);
        if (signal.aborted) return [];
        const usable = filter && words.length > 0 ? filter(words) : words;
        if (usable.length > 0) return usable.slice(0, maxCandidates);
      } catch {
        // Try the next provider if this endpoint is unavailable.
      }
    }
    return [];
  }
}
