import {
  existsSync,
  lstatSync,
  mkdirSync,
  readFileSync,
  readdirSync,
  realpathSync,
  renameSync,
  rmSync,
  statSync,
  writeFileSync,
} from "node:fs";
import path from "node:path";
import { definePlugin, type RichCandidate } from "@nexime/sdk";
import { getDefaultStickersDir } from "../paths";

export const STICKERS_DIR = getDefaultStickersDir();

const ALLOWED_STICKER_EXTS = new Set([".svg", ".png", ".jpg", ".jpeg", ".gif", ".webp"]);
const MAX_STICKER_BYTES = 16 * 1024 * 1024;

export function isSafeStickerFilename(name: string): boolean {
  if (!name || name.length > 128) return false;
  if (
    name === "." ||
    name === ".." ||
    name.startsWith(".") ||
    name.includes("/") ||
    name.includes("\\") ||
    name.includes("..") ||
    /[\x00-\x1f\x7f]/.test(name)
  ) {
    return false;
  }
  return path.basename(name) === name;
}

export function resolveSafeStickerPath(
  rootDir: string,
  filename: string,
  mustExist = true
): string | null {
  if (!isSafeStickerFilename(filename)) return null;
  const resolvedRoot = path.resolve(rootDir);
  const candidate = path.resolve(resolvedRoot, filename);
  if (!candidate.startsWith(resolvedRoot + path.sep)) {
    return null;
  }

  if (!mustExist) {
    try {
      const rootLstat = lstatSync(resolvedRoot);
      if (rootLstat.isSymbolicLink() || !rootLstat.isDirectory()) {
        return null;
      }
    } catch {
      return null;
    }
    try {
      const st = lstatSync(candidate);
      if (st.isSymbolicLink() || !st.isFile()) {
        return null;
      }
    } catch {
      // File does not exist yet — safe to create inside resolvedRoot
    }
    return candidate;
  }

  try {
    const st = lstatSync(candidate);
    if (st.isSymbolicLink() || !st.isFile() || st.size <= 0 || st.size > MAX_STICKER_BYTES) {
      return null;
    }
    const realRoot = realpathSync(resolvedRoot);
    const realFile = realpathSync(candidate);
    if (!realFile.startsWith(realRoot + path.sep)) {
      return null;
    }
    return realFile;
  } catch {
    return null;
  }
}

interface BuiltinStickerSpec {
  id: string;
  filename: string;
  title: string;
  subtitle: string;
  emoji: string;
  keywords: string[];
  pinyinTriggers: string[];
  svg: string;
}

const BUILTIN_STICKERS: BuiltinStickerSpec[] = [
  {
    id: "thumbsup",
    filename: "thumbsup.svg",
    title: "强力点赞",
    subtitle: "超棒 / 赞同",
    emoji: "👍✨",
    keywords: ["thumbsup", "zan", "good", "bang", "赞", "强", "棒"],
    pinyinTriggers: ["zan", "dianzan", "taiqiangla", "chaobang"],
    svg: `<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 160 160" width="160" height="160">
      <defs>
        <linearGradient id="bg1" x1="0" y1="0" x2="1" y2="1">
          <stop offset="0%" stop-color="#6366f1"/>
          <stop offset="100%" stop-color="#ec4899"/>
        </linearGradient>
      </defs>
      <rect width="160" height="160" rx="32" fill="url(#bg1)"/>
      <circle cx="80" cy="74" r="44" fill="#fde047" stroke="#fff" stroke-width="4"/>
      <circle cx="66" cy="66" r="5" fill="#1e293b"/>
      <circle cx="94" cy="66" r="5" fill="#1e293b"/>
      <path d="M64 84 Q80 100 96 84" fill="none" stroke="#1e293b" stroke-width="5" stroke-linecap="round"/>
      <path d="M114 56 C114 44 124 44 124 56 L124 68 L136 68 C142 68 142 94 132 94 L112 94 Z" fill="#fff" stroke="#1e293b" stroke-width="3.5"/>
      <text x="80" y="144" text-anchor="middle" fill="#fff" font-family="sans-serif" font-weight="900" font-size="22">超赞 MAX!</text>
    </svg>`,
  },
  {
    id: "lol",
    filename: "lol.svg",
    title: "笑出眼泪",
    subtitle: "哈哈哈 / XSWL",
    emoji: "🤣💦",
    keywords: ["lol", "haha", "xswl", "laugh", "哈哈", "笑死"],
    pinyinTriggers: ["haha", "hahaha", "hahahaha", "xswl", "xiaosi"],
    svg: `<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 160 160" width="160" height="160">
      <defs>
        <linearGradient id="bg2" x1="0" y1="0" x2="1" y2="1">
          <stop offset="0%" stop-color="#f59e0b"/>
          <stop offset="100%" stop-color="#ef4444"/>
        </linearGradient>
      </defs>
      <rect width="160" height="160" rx="32" fill="url(#bg2)"/>
      <circle cx="80" cy="74" r="45" fill="#fef08a" stroke="#fff" stroke-width="4"/>
      <path d="M55 62 L70 68 L55 74" fill="none" stroke="#1e293b" stroke-width="5" stroke-linecap="round" stroke-linejoin="round"/>
      <path d="M105 62 L90 68 L105 74" fill="none" stroke="#1e293b" stroke-width="5" stroke-linecap="round" stroke-linejoin="round"/>
      <path d="M56 84 Q80 114 104 84 Z" fill="#ef4444" stroke="#1e293b" stroke-width="4"/>
      <ellipse cx="44" cy="78" rx="7" ry="12" transform="rotate(-25 44 78)" fill="#38bdf8"/>
      <ellipse cx="116" cy="78" rx="7" ry="12" transform="rotate(25 116 78)" fill="#38bdf8"/>
      <text x="80" y="144" text-anchor="middle" fill="#fff" font-family="sans-serif" font-weight="900" font-size="22">哈哈哈!!</text>
    </svg>`,
  },
  {
    id: "shock",
    filename: "shock.svg",
    title: "瞳孔地震",
    subtitle: "震惊 / 离谱",
    emoji: "😱⚡",
    keywords: ["shock", "zhenjing", "wtf", "omg", "震惊", "卧槽", "离谱"],
    pinyinTriggers: ["zhenjing", "lipu", "wocao"],
    svg: `<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 160 160" width="160" height="160">
      <defs>
        <linearGradient id="bg3" x1="0" y1="0" x2="1" y2="1">
          <stop offset="0%" stop-color="#0ea5e9"/>
          <stop offset="100%" stop-color="#312e81"/>
        </linearGradient>
      </defs>
      <rect width="160" height="160" rx="32" fill="url(#bg3)"/>
      <circle cx="80" cy="74" r="44" fill="#bae6fd" stroke="#fff" stroke-width="4"/>
      <circle cx="64" cy="65" r="11" fill="#fff" stroke="#0f172a" stroke-width="3.5"/>
      <circle cx="96" cy="65" r="11" fill="#fff" stroke="#0f172a" stroke-width="3.5"/>
      <circle cx="64" cy="65" r="4" fill="#0f172a"/>
      <circle cx="96" cy="65" r="4" fill="#0f172a"/>
      <ellipse cx="80" cy="93" rx="11" ry="15" fill="#0f172a"/>
      <text x="80" y="144" text-anchor="middle" fill="#fff" font-family="sans-serif" font-weight="900" font-size="22">瞳孔地震</text>
    </svg>`,
  },
  {
    id: "thinking",
    filename: "thinking.svg",
    title: "陷入沉思",
    subtitle: "思考 / 让我康康",
    emoji: "🤔💡",
    keywords: ["thinking", "sikao", "hmm", "思考", "想想"],
    pinyinTriggers: ["sikao", "rangwoxiangxiang"],
    svg: `<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 160 160" width="160" height="160">
      <defs>
        <linearGradient id="bg4" x1="0" y1="0" x2="1" y2="1">
          <stop offset="0%" stop-color="#8b5cf6"/>
          <stop offset="100%" stop-color="#4c1d95"/>
        </linearGradient>
      </defs>
      <rect width="160" height="160" rx="32" fill="url(#bg4)"/>
      <circle cx="80" cy="74" r="44" fill="#fde68a" stroke="#fff" stroke-width="4"/>
      <path d="M56 56 Q64 50 72 56" fill="none" stroke="#1e293b" stroke-width="4" stroke-linecap="round"/>
      <path d="M88 60 Q96 57 104 60" fill="none" stroke="#1e293b" stroke-width="4" stroke-linecap="round"/>
      <circle cx="65" cy="67" r="5" fill="#1e293b"/>
      <circle cx="95" cy="67" r="5" fill="#1e293b"/>
      <path d="M68 88 L94 84" stroke="#1e293b" stroke-width="4.5" stroke-linecap="round"/>
      <text x="122" y="42" fill="#fde047" font-family="sans-serif" font-weight="900" font-size="26">?</text>
      <text x="80" y="144" text-anchor="middle" fill="#fff" font-family="sans-serif" font-weight="900" font-size="21">容我想想…</text>
    </svg>`,
  },
  {
    id: "coffee",
    filename: "coffee.svg",
    title: "优雅摸鱼",
    subtitle: "喝杯咖啡 / 续命",
    emoji: "☕🐟",
    keywords: ["coffee", "moyu", "kafei", "摸鱼", "咖啡", "下班"],
    pinyinTriggers: ["moyu", "kafei"],
    svg: `<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 160 160" width="160" height="160">
      <defs>
        <linearGradient id="bg5" x1="0" y1="0" x2="1" y2="1">
          <stop offset="0%" stop-color="#14b8a6"/>
          <stop offset="100%" stop-color="#0f766e"/>
        </linearGradient>
      </defs>
      <rect width="160" height="160" rx="32" fill="url(#bg5)"/>
      <rect x="44" y="54" width="62" height="52" rx="14" fill="#fff" stroke="#134e4a" stroke-width="4"/>
      <path d="M106 64 H118 A12 12 0 0 1 118 88 H106" fill="none" stroke="#fff" stroke-width="6"/>
      <rect x="52" y="62" width="46" height="14" rx="6" fill="#92400e"/>
      <path d="M64 44 Q68 34 64 26 M80 44 Q84 34 80 26 M94 44 Q98 34 94 26" fill="none" stroke="#ccfbf1" stroke-width="4" stroke-linecap="round"/>
      <text x="80" y="142" text-anchor="middle" fill="#fff" font-family="sans-serif" font-weight="900" font-size="21">摸鱼续命中</text>
    </svg>`,
  },
  {
    id: "party",
    filename: "party.svg",
    title: "完结撒花",
    subtitle: "庆祝 / 芜湖起飞",
    emoji: "🎉🥳",
    keywords: ["party", "sahua", "qingzhu", "撒花", "庆祝", "好耶"],
    pinyinTriggers: ["sahua", "haoye", "qingzhu"],
    svg: `<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 160 160" width="160" height="160">
      <defs>
        <linearGradient id="bg6" x1="0" y1="0" x2="1" y2="1">
          <stop offset="0%" stop-color="#ec4899"/>
          <stop offset="100%" stop-color="#8b5cf6"/>
        </linearGradient>
      </defs>
      <rect width="160" height="160" rx="32" fill="url(#bg6)"/>
      <polygon points="46,108 70,42 98,92" fill="#fde047" stroke="#fff" stroke-width="4" stroke-linejoin="round"/>
      <circle cx="106" cy="46" r="7" fill="#34d399"/>
      <circle cx="122" cy="68" r="6" fill="#60a5fa"/>
      <circle cx="42" cy="48" r="6" fill="#fde047"/>
      <path d="M92 52 Q112 36 126 44" fill="none" stroke="#fef08a" stroke-width="4" stroke-linecap="round"/>
      <text x="80" y="142" text-anchor="middle" fill="#fff" font-family="sans-serif" font-weight="900" font-size="22">好耶 撒花!</text>
    </svg>`,
  },
  {
    id: "cat_ok",
    filename: "cat_ok.svg",
    title: "猫猫比 OK",
    subtitle: "没问题 / 包在我身上",
    emoji: "🐱👌",
    keywords: ["cat", "ok", "ojbk", "maomao", "猫", "没问题", "收到"],
    pinyinTriggers: ["ok", "meiwenti", "shoudao", "maomao"],
    svg: `<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 160 160" width="160" height="160">
      <defs>
        <linearGradient id="bg7" x1="0" y1="0" x2="1" y2="1">
          <stop offset="0%" stop-color="#3b82f6"/>
          <stop offset="100%" stop-color="#06b6d4"/>
        </linearGradient>
      </defs>
      <rect width="160" height="160" rx="32" fill="url(#bg7)"/>
      <polygon points="44,64 52,32 74,50" fill="#fff" stroke="#1e293b" stroke-width="3.5"/>
      <polygon points="116,64 108,32 86,50" fill="#fff" stroke="#1e293b" stroke-width="3.5"/>
      <ellipse cx="80" cy="78" rx="42" ry="36" fill="#fff" stroke="#1e293b" stroke-width="3.5"/>
      <circle cx="65" cy="74" r="5" fill="#1e293b"/>
      <circle cx="95" cy="74" r="5" fill="#1e293b"/>
      <path d="M74 84 Q80 90 86 84" fill="none" stroke="#ec4899" stroke-width="4" stroke-linecap="round"/>
      <text x="80" y="142" text-anchor="middle" fill="#fff" font-family="sans-serif" font-weight="900" font-size="22">猫猫 OK!</text>
    </svg>`,
  },
  {
    id: "fire",
    filename: "fire.svg",
    title: "666 燃起来了",
    subtitle: "牛哇 / 火力全开",
    emoji: "🔥666",
    keywords: ["fire", "666", "liuliuliu", "niu", "燃", "牛", "火"],
    pinyinTriggers: ["666", "liuliuliu", "niu", "niubi", "ranqilaile"],
    svg: `<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 160 160" width="160" height="160">
      <defs>
        <linearGradient id="bg8" x1="0" y1="0" x2="1" y2="1">
          <stop offset="0%" stop-color="#dc2626"/>
          <stop offset="100%" stop-color="#7c2d12"/>
        </linearGradient>
      </defs>
      <rect width="160" height="160" rx="32" fill="url(#bg8)"/>
      <path d="M82 28 C108 52 120 76 108 100 C100 114 62 116 52 100 C40 80 56 58 66 50 C64 64 72 66 82 28 Z" fill="#fb923c" stroke="#fef08a" stroke-width="4"/>
      <path d="M80 62 C92 76 96 90 88 102 C82 108 70 108 66 100 C62 90 70 76 80 62 Z" fill="#fef08a"/>
      <text x="80" y="144" text-anchor="middle" fill="#fef08a" font-family="sans-serif" font-weight="900" font-size="24">🔥 666 🔥</text>
    </svg>`,
  },
];

function getPublicOrigin(): string {
  const raw = (process.env.NEXIME_PUBLIC_ORIGIN || "http://127.0.0.1:18990")
    .trim()
    .replace(/\/+$/, "");
  if (/^https?:\/\/[^\s/$.?#].[^\s]*$/i.test(raw)) {
    return raw;
  }
  return "http://127.0.0.1:18990";
}

async function ensureBuiltinStickers(): Promise<void> {
  try {
    mkdirSync(STICKERS_DIR, { recursive: true });
  } catch {
    return;
  }

  for (const spec of BUILTIN_STICKERS) {
    const svgPath = resolveSafeStickerPath(STICKERS_DIR, spec.filename, false);
    if (!svgPath) continue;

    try {
      let needsWrite = true;
      if (existsSync(svgPath)) {
        try {
          if (readFileSync(svgPath, "utf8") === spec.svg) {
            needsWrite = false;
          }
        } catch {
          needsWrite = true;
        }
      }
      if (needsWrite) {
        writeFileSync(svgPath, spec.svg, "utf8");
      }
    } catch {
      continue;
    }

    const pngFilename = `${spec.id}.png`;
    if (resolveSafeStickerPath(STICKERS_DIR, pngFilename, true)) {
      continue;
    }
    const pngPath = resolveSafeStickerPath(STICKERS_DIR, pngFilename, false);
    if (!pngPath) continue;

    const tmpPngName = `${spec.id}_${process.pid}.tmp.png`;
    const tmpPngPath = path.resolve(STICKERS_DIR, tmpPngName);
    if (!tmpPngPath.startsWith(path.resolve(STICKERS_DIR) + path.sep)) continue;

    try {
      const tmpSt = (() => {
        try {
          return lstatSync(tmpPngPath);
        } catch {
          return null;
        }
      })();
      if (tmpSt) {
        if (tmpSt.isSymbolicLink()) continue;
        rmSync(tmpPngPath, { force: true });
      }

      const proc = Bun.spawn(
        ["rsvg-convert", "-w", "256", "-h", "256", svgPath, "-o", tmpPngPath],
        { stdout: "ignore", stderr: "ignore" }
      );
      let timedOut = false;
      const timer = setTimeout(() => {
        timedOut = true;
        try {
          proc.kill();
        } catch {
          // ignore
        }
      }, 3000);
      const code = await proc.exited;
      clearTimeout(timer);

      if (!timedOut && code === 0 && existsSync(tmpPngPath) && statSync(tmpPngPath).size > 0) {
        renameSync(tmpPngPath, pngPath);
      } else {
        rmSync(tmpPngPath, { force: true });
      }
    } catch {
      try {
        rmSync(tmpPngPath, { force: true });
      } catch {
        // SVG still works directly if rsvg-convert is unavailable
      }
    }
  }
}

interface ResolvedStickerItem {
  id: string;
  filename: string;
  title: string;
  subtitle: string;
  emoji: string;
  keywords: string[];
  pinyinTriggers: string[];
  copyPath: string;
}

function listAllStickers(): ResolvedStickerItem[] {
  const originMap = new Map<string, ResolvedStickerItem>();
  for (const b of BUILTIN_STICKERS) {
    if (!isSafeStickerFilename(b.filename) || !isSafeStickerFilename(`${b.id}.png`)) {
      continue;
    }
    const validPng = resolveSafeStickerPath(STICKERS_DIR, `${b.id}.png`, true);
    const validSvg = resolveSafeStickerPath(STICKERS_DIR, b.filename, true);
    const fallbackSvg = path.resolve(STICKERS_DIR, b.filename);
    originMap.set(b.id, {
      id: b.id,
      filename: b.filename,
      title: b.title,
      subtitle: b.subtitle,
      emoji: b.emoji,
      keywords: b.keywords,
      pinyinTriggers: b.pinyinTriggers,
      copyPath: validPng ?? validSvg ?? fallbackSvg,
    });
  }

  // Also discover any custom user-dropped .png/.jpg/.gif/.webp/.svg in ~/.local/share/nexime/stickers/
  if (existsSync(STICKERS_DIR)) {
    try {
      const entries = readdirSync(STICKERS_DIR, { withFileTypes: true }).sort((a, b) =>
        a.name.localeCompare(b.name)
      );
      for (const entry of entries) {
        if (!entry.isFile() || entry.isSymbolicLink()) continue;
        const file = entry.name;
        if (!isSafeStickerFilename(file)) continue;
        const ext = path.extname(file).toLowerCase();
        if (!ALLOWED_STICKER_EXTS.has(ext)) continue;

        const safeCopyPath = resolveSafeStickerPath(STICKERS_DIR, file, true);
        if (!safeCopyPath) continue;

        const base = path.basename(file, ext);
        if (!base || base === "." || base === ".." || base.startsWith(".")) continue;

        const existing = originMap.get(base);
        if (existing) {
          if (ext === ".png" && existing.copyPath.toLowerCase().endsWith(".svg")) {
            existing.copyPath = safeCopyPath;
          }
          continue;
        }
        originMap.set(base, {
          id: base,
          filename: file,
          title: base,
          subtitle: `自定义贴纸 (${ext.slice(1).toUpperCase()})`,
          emoji: `[${base}]`,
          keywords: [base.toLowerCase()],
          pinyinTriggers: [base.toLowerCase()],
          copyPath: safeCopyPath,
        });
      }
    } catch {
      // ignore
    }
  }

  return Array.from(originMap.values());
}

export default definePlugin({
  id: "stickers",
  name: "表情包与贴纸引擎",
  version: "1.0.0",
  author: "Nexime Team",
  platforms: ["linux", "windows"],
  triggers: ["/bqb", "/img"],
  description: "支持 /bqb 与 /img 网格表情画廊、剪贴板复制及拼音内联贴纸预览",
  async onLoad() {
    await ensureBuiltinStickers();
  },
  translators: [
    {
      name: "stickers_gallery_translator",
      mode: "sync",
      priority: 92,
      translate(ctx): RichCandidate[] {
        const seg = ctx.segments[0];
        if (!seg) return [];

        // Also support raw "666" simulation
        if (ctx.rawInput === "666") {
          const origin = getPublicOrigin();
          const fire = listAllStickers().find((s) => s.id === "fire");
          if (fire) {
            return [
              {
                id: "sticker_666_text",
                text: "666",
                comment: "燃起来了",
                badges: [{ text: "热梗", tone: "warn" }],
                score: 195,
                source: "stickers",
                rich: {
                  kind: "image",
                  placement: "inline",
                  imageUrl: `${origin}/stickers/${encodeURIComponent(fire.filename)}`,
                  imageAlt: fire.title,
                  width: 28,
                  height: 28,
                },
              },
              {
                id: "sticker_666_img",
                text: fire.emoji,
                displayText: fire.title,
                comment: "复制表情包",
                badges: [{ text: "表情", tone: "accent" }],
                score: 185,
                source: "stickers",
                rich: {
                  kind: "image",
                  placement: "inline",
                  imageUrl: `${origin}/stickers/${encodeURIComponent(fire.filename)}`,
                  imageAlt: fire.title,
                  width: 28,
                  height: 28,
                },
                action: {
                  type: "copy_image",
                  imagePath: fire.copyPath,
                  commitText: fire.emoji,
                },
              },
            ];
          }
        }

        if (
          seg.tag !== "command" ||
          (seg.commandName !== "bqb" && seg.commandName !== "img")
        ) {
          return [];
        }

        const query = (seg.commandArgs ?? "").trim().toLowerCase();
        const origin = getPublicOrigin();
        const all = listAllStickers();
        const filtered = query
          ? all.filter(
              (s) =>
                s.id.toLowerCase().includes(query) ||
                s.title.toLowerCase().includes(query) ||
                s.keywords.some((k) => k.toLowerCase().includes(query))
            )
          : all;

        const targetList = filtered.length > 0 ? filtered : all;
        return targetList.map((item, idx) => ({
          id: `sticker_tile_${item.id}`,
          text: item.emoji,
          displayText: item.title,
          comment: item.subtitle,
          badges: [{ text: "贴纸", tone: "accent" }],
          score: 200 - idx,
          source: "stickers",
          rich: {
            kind: "image",
            placement: "grid-tile",
            imageUrl: `${origin}/stickers/${encodeURIComponent(item.filename)}`,
            imageAlt: item.title,
            width: 112,
            height: 112,
            title: item.title,
            subtitle: item.subtitle,
          },
          action: {
            type: "copy_image",
            imagePath: item.copyPath,
            commitText: item.emoji,
          },
        }));
      },
    },
  ],
});
