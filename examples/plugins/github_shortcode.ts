/**
 * GitHub Shortcode & Conventional Commit Plugin for Nexime (`千韵`)
 *
 * Demonstrates synchronous `@nexime/sdk` capabilities (< 0.2ms Phase 0):
 *  1. `NeximeProcessor` — Intercepts inline `:shortcode` triggers (e.g. `:rocket`, `:tada`, `:bug`)
 *     without clashing with numeric colons (`12:30`) or Chinese punctuation (`：`).
 *  2. `NeximeSegmentor` — Tags `:shortcode` inputs as `{ tag: "command", commandName: "gh" }`.
 *  3. `NeximeTranslator` (`mode: "sync"`) — Fuzzy-matches both `:query` and `/gh query` against
 *     GitHub emoji shortcodes & Conventional Commit prefixes, attaching interactive Rich HTML cards.
 *  4. `onAction` — Handles custom `[data-nexime-plugin="github_shortcode"]` button actions.
 *
 * Install for instant hot-reload:
 *   cp examples/plugins/github_shortcode.ts ~/.config/nexime/plugins/
 */

import {
  definePlugin,
  type KeyInputEvent,
  type PluginActionContext,
  type ProcessResult,
  type RichCandidate,
  type Segment,
  type SessionView,
  type TranslationContext,
} from "@nexime/sdk";

interface ShortcodeEntry {
  code: string;
  emoji: string;
  commitPrefix?: string;
  category: string;
  keywords: string[];
  desc: string;
}

const SHORTCODES: ShortcodeEntry[] = [
  {
    code: "sparkles",
    emoji: "✨",
    commitPrefix: "feat: ✨ ",
    category: "Feature",
    keywords: ["feat", "feature", "new", "star", "magic"],
    desc: "Introduce new features",
  },
  {
    code: "bug",
    emoji: "🐛",
    commitPrefix: "fix: 🐛 ",
    category: "Bugfix",
    keywords: ["fix", "bug", "error", "issue", "patch"],
    desc: "Fix a bug or regression",
  },
  {
    code: "rocket",
    emoji: "🚀",
    commitPrefix: "perf: 🚀 ",
    category: "Release / Perf",
    keywords: ["launch", "ship", "deploy", "perf", "fast"],
    desc: "Deploy stuff or boost performance",
  },
  {
    code: "recycle",
    emoji: "♻️",
    commitPrefix: "refactor: ♻️ ",
    category: "Refactor",
    keywords: ["refactor", "clean", "restructure"],
    desc: "Refactor code without changing behavior",
  },
  {
    code: "memo",
    emoji: "📝",
    commitPrefix: "docs: 📝 ",
    category: "Docs",
    keywords: ["docs", "readme", "doc", "note", "comment"],
    desc: "Add or update documentation",
  },
  {
    code: "white_check_mark",
    emoji: "✅",
    commitPrefix: "test: ✅ ",
    category: "Tests",
    keywords: ["test", "check", "pass", "ci", "verify"],
    desc: "Add, update, or pass tests",
  },
  {
    code: "zap",
    emoji: "⚡",
    commitPrefix: "perf: ⚡ ",
    category: "Performance",
    keywords: ["perf", "speed", "latency", "bolt", "optimize"],
    desc: "Improve latency or throughput",
  },
  {
    code: "fire",
    emoji: "🔥",
    commitPrefix: "chore: 🔥 ",
    category: "Cleanup",
    keywords: ["remove", "delete", "prune", "hot"],
    desc: "Remove dead code or obsolete files",
  },
  {
    code: "lock",
    emoji: "🔒",
    commitPrefix: "security: 🔒 ",
    category: "Security",
    keywords: ["sec", "security", "auth", "vuln"],
    desc: "Fix security or permission issues",
  },
  {
    code: "tada",
    emoji: "🎉",
    commitPrefix: "chore(release): 🎉 ",
    category: "Milestone",
    keywords: ["party", "init", "celebrate", "release"],
    desc: "Begin a project or celebrate a release",
  },
  {
    code: "eyes",
    emoji: "👀",
    category: "Review",
    keywords: ["review", "look", "lgtm", "watch", "pr"],
    desc: "Reviewing pull request / investigating",
  },
  {
    code: "thumbsup",
    emoji: "👍",
    category: "Reaction",
    keywords: ["+1", "lgtm", "approve", "ok", "good"],
    desc: "Approve / LGTM",
  },
];

const CARD_CSS = `
.nx-gh-card {
  font-family: system-ui, -apple-system, sans-serif;
  background: linear-gradient(145deg, rgba(24, 28, 38, 0.95), rgba(15, 20, 30, 0.98));
  border: 1px solid rgba(99, 102, 241, 0.32);
  border-radius: 10px;
  padding: 10px 12px;
  color: #f8fafc;
  min-width: 230px;
}
.nx-gh-hero {
  display: flex;
  align-items: center;
  gap: 10px;
  margin-bottom: 6px;
}
.nx-gh-emoji {
  font-size: 26px;
  line-height: 1;
}
.nx-gh-code {
  font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
  font-size: 12.5px;
  color: #a5b4fc;
  font-weight: 600;
}
.nx-gh-desc {
  font-size: 11.5px;
  color: #94a3b8;
  margin-bottom: 8px;
}
.nx-gh-actions {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}
.nx-gh-btn {
  appearance: none;
  border: 1px solid rgba(148, 163, 184, 0.28);
  background: rgba(51, 65, 85, 0.55);
  color: #e2e8f0;
  border-radius: 6px;
  padding: 3px 8px;
  font-size: 11px;
  cursor: pointer;
}
.nx-gh-btn:hover {
  border-color: rgba(129, 140, 248, 0.75);
  background: rgba(79, 70, 229, 0.35);
}
`;

const MOD_SHIFT = 1 << 0;
const MOD_CTRL = 1 << 2;
const MOD_ALT = 1 << 3;
const MOD_SUPER = 1 << 6;

function escapeHtml(s: string): string {
  return s
    .replace(/&/g, "&amp;")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;")
    .replace(/"/g, "&quot;");
}

function stripKeyPrefix(key: string): string {
  return key.includes("+") ? key.slice(key.lastIndexOf("+") + 1) : key;
}

function scoreShortcode(entry: ShortcodeEntry, query: string): number {
  if (!query) return 100;
  const q = query.toLowerCase();
  if (entry.code === q) return 240;
  if (entry.code.startsWith(q)) return 210 - (entry.code.length - q.length);
  for (const kw of entry.keywords) {
    if (kw === q) return 200;
    if (kw.startsWith(q)) return 185;
  }
  if (entry.code.includes(q)) return 160;
  if (entry.keywords.some((kw) => kw.includes(q))) return 145;
  if (entry.desc.toLowerCase().includes(q)) return 125;
  return 0;
}

function buildShortcodeCardHtml(entry: ShortcodeEntry): string {
  const shortcodeLiteral = `:${entry.code}:`;
  const commitButtons = [
    `<button class="nx-gh-btn" data-nexime-commit="${escapeHtml(entry.emoji)}">Emoji ${escapeHtml(entry.emoji)}</button>`,
    `<button class="nx-gh-btn" data-nexime-commit="${escapeHtml(shortcodeLiteral)}">${escapeHtml(shortcodeLiteral)}</button>`,
  ];
  if (entry.commitPrefix) {
    commitButtons.push(
      `<button class="nx-gh-btn" data-nexime-plugin="github_shortcode" data-nexime-action="commit_conventional" data-prefix="${escapeHtml(entry.commitPrefix)}">${escapeHtml(entry.commitPrefix.trim())}</button>`
    );
  }
  return `<div class="nx-gh-card">
    <div class="nx-gh-hero">
      <span class="nx-gh-emoji">${escapeHtml(entry.emoji)}</span>
      <div>
        <div class="nx-gh-code">${escapeHtml(shortcodeLiteral)}</div>
        <div style="font-size:10.5px;color:#64748b;">${escapeHtml(entry.category)}</div>
      </div>
    </div>
    <div class="nx-gh-desc">${escapeHtml(entry.desc)}</div>
    <div class="nx-gh-actions">${commitButtons.join("")}</div>
  </div>`;
}

export default definePlugin({
  id: "github_shortcode",
  name: "GitHub Shortcode & Gitmoji",
  version: "1.0.0",
  description: "Type :rocket or /gh feat for instant GitHub emoji shortcodes and Conventional Commit prefixes",

  processors: [
    {
      name: "github_colon_shortcode_processor",
      priority: 75,
      process(event: KeyInputEvent, session: SessionView): ProcessResult {
        if (event.isRelease || session.englishMode) {
          return { status: "rejected" };
        }
        if ((event.states & (MOD_CTRL | MOD_ALT | MOD_SUPER)) !== 0) {
          return { status: "rejected" };
        }

        const bare = stripKeyPrefix(event.key);
        const isColon = event.sym === 58 || bare === "colon" || bare === ":";

        // 1. Idle `:` starts `:shortcode` mode unless preceded by a digit (e.g. typing `12:30`)
        if (session.rawInput.length === 0) {
          if (isColon && !/[0-9]$/.test(event.ctx)) {
            session.rawInput = ":";
            return { status: "accepted" };
          }
          return { status: "rejected" };
        }

        // Only handle sessions currently in `:shortcode` mode
        if (!session.rawInput.startsWith(":")) {
          return { status: "rejected" };
        }

        // `::` right after `:` commits Chinese colon `：` so prose typing stays natural
        if (isColon && session.rawInput === ":") {
          session.rawInput = "";
          return { status: "accepted", commit: "：" };
        }

        // Closing `:` (e.g. `:rocket:`) or `Return` commits the highlighted emoji candidate
        const isReturn =
          event.sym === 65293 || event.sym === 65421 || bare === "Return" || bare === "KP_Enter";
        if (isColon || isReturn) {
          const picked = session.candidates[session.globalCursor] ?? session.candidates[0];
          const commitText = picked?.action?.commitText ?? picked?.text ?? session.rawInput;
          session.rawInput = "";
          return { status: "accepted", commit: commitText };
        }

        // Allow `_`, `+`, `-`, and digits inside `:thumbsup:` / `:+1:` / `:white_check_mark:`
        const ch =
          event.sym >= 32 && event.sym <= 126
            ? String.fromCharCode(event.sym)
            : bare.length === 1
              ? bare
              : "";

        if (ch === "_" || ch === "+") {
          session.rawInput += ch;
          return { status: "accepted" };
        }

        // Let unshifted 1..6 select candidates once query has characters; let navigation keys fall through
        if (
          ch >= "1" &&
          ch <= "6" &&
          (event.states & MOD_SHIFT) === 0 &&
          session.rawInput.length > 1
        ) {
          return { status: "rejected" };
        }

        if (/^[a-zA-Z0-9-]$/.test(ch) && !(ch === "-" && session.rawInput.length > 1)) {
          session.rawInput += ch.toLowerCase();
          return { status: "accepted" };
        }

        return { status: "rejected" };
      },
    },
  ],

  segmentors: [
    {
      name: "github_colon_segmentor",
      priority: 75,
      segment(rawInput: string): Segment[] | null {
        if (!rawInput.startsWith(":")) return null;
        const query = rawInput.slice(1).replace(/:$/, "").trim();
        return [
          {
            tag: "command",
            raw: rawInput,
            expandedPinyin: "",
            displayPreedit: rawInput,
            inlinePreedit: rawInput,
            commandName: "gh",
            commandArgs: query,
          },
        ];
      },
    },
  ],

  translators: [
    {
      name: "github_shortcode_translator",
      mode: "sync",
      priority: 85,
      translate(ctx: TranslationContext): RichCandidate[] {
        const seg = ctx.segments[0];
        if (!seg || seg.tag !== "command" || seg.commandName !== "gh") {
          return [];
        }

        const query = (seg.commandArgs ?? "").trim().replace(/^:/, "").replace(/:$/, "");
        const scored = SHORTCODES.map((entry) => ({
          entry,
          score: scoreShortcode(entry, query),
        }))
          .filter((item) => item.score > 0)
          .sort((a, b) => b.score - a.score)
          .slice(0, 8);

        const out: RichCandidate[] = [];
        for (const { entry, score } of scored) {
          out.push({
            id: `gh_emoji_${entry.code}`,
            text: entry.emoji,
            displayText: `${entry.emoji} :${entry.code}:`,
            comment: entry.category,
            badges: [{ text: "GH", tone: "accent" }],
            score,
            source: "github_shortcode",
            rich: {
              kind: "card",
              placement: "preview",
              html: buildShortcodeCardHtml(entry),
              css: CARD_CSS,
            },
          });

          // When queried via `/gh <type>`, also surface the Conventional Commit prefix inline
          if (ctx.rawInput.startsWith("/gh") && entry.commitPrefix && query.length > 0) {
            out.push({
              id: `gh_conv_${entry.code}`,
              text: entry.commitPrefix,
              displayText: entry.commitPrefix.trim(),
              comment: "Commit",
              badges: [{ text: "Git", tone: "success" }],
              score: score - 6,
              source: "github_shortcode",
            });
          }
        }

        return out;
      },
    },
  ],

  onAction(ctx: PluginActionContext): void {
    if (ctx.actionId === "commit_conventional") {
      const prefix = String(ctx.payload?.prefix ?? "");
      if (prefix) {
        ctx.commit(prefix);
      }
    }
  },
});
