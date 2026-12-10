import { definePlugin, type RichAttachment, type RichCandidate } from "@nexime/sdk";

interface AcgEntry {
  term: string;
  work: string;
  roleOrType: string;
  cvOrStudio: string;
  color: string;
  quote: string;
  tags: string[];
  monogram: string;
}

const ACG_ENCYCLOPEDIA: AcgEntry[] = [
  {
    term: "香风智乃",
    work: "请问您今天要来点兔子吗？",
    roleOrType: "Rabbit House 看板娘",
    cvOrStudio: "CV: 水濑祈 · 芳文社",
    color: "#60a5fa",
    quote: "咖啡暗香与安哥拉兔提比相伴的宁静午后。",
    tags: ["点兔", "智乃", "芳文社", "Rabbit House"],
    monogram: "智",
  },
  {
    term: "芳文社",
    work: "Manga Time Kirara",
    roleOrType: "日本知名漫画出版社",
    cvOrStudio: "代表作：《孤独摇滚！》《点兔》《摇曳露营△》",
    color: "#f472b6",
    quote: "空气系与日常轻百四格漫画殿堂。",
    tags: ["Kirara", "日常系", "孤独摇滚！", "摇曳露营△"],
    monogram: "芳",
  },
  {
    term: "雷电将军",
    work: "原神 · 稻妻",
    roleOrType: "御建鸣神主尊大御所大人",
    cvOrStudio: "CV: 菊花花 / 泽城美雪 · 雷元素",
    color: "#a855f7",
    quote: "此身即最为殊胜尊贵之身，应持天下之大权。",
    tags: ["巴尔泽布", "稻妻", "无想的一刀"],
    monogram: "雷",
  },
  {
    term: "初音未来",
    work: "VOCALOID 角色主唱系列",
    roleOrType: "虚拟歌姬 · 01",
    cvOrStudio: "声源: 藤田咲 · Crypton Future Media",
    color: "#14b8a6",
    quote: "跨越次元的葱绿电子歌声与无限创作者宇宙。",
    tags: ["Miku", "39", "世界第一的公主殿下"],
    monogram: "未",
  },
  {
    term: "后藤一里",
    work: "孤独摇滚！",
    roleOrType: "结束乐队主音吉他手 · 波奇酱",
    cvOrStudio: "CV: 青山吉能 · 芳文社",
    color: "#ec4899",
    quote: "完熟芒果纸箱里的摇滚吉他英雄！",
    tags: ["波奇酱", "结束乐队", "吉他英雄"],
    monogram: "波",
  },
  {
    term: "芙莉莲",
    work: "葬送的芙莉莲",
    roleOrType: "勇者小队精灵魔法使",
    cvOrStudio: "CV: 种崎敦美",
    color: "#38bdf8",
    quote: "在漫长千年的旅途中重新学会理解人类的心意。",
    tags: ["辛美尔", "菲伦", "收集魔法"],
    monogram: "芙",
  },
];

function escapeHtml(s: string): string {
  return s
    .replace(/&/g, "&amp;")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;")
    .replace(/"/g, "&quot;");
}

const ACG_CSS = `
.nx-acg-card {
  font-family: system-ui, -apple-system, sans-serif;
  background: rgba(24, 26, 31, 0.96);
  border: 1px solid rgba(255, 255, 255, 0.14);
  border-radius: 8px;
  padding: 8px 10px;
  color: #f8fafc;
  min-width: 210px;
}
.nx-acg-head {
  display: flex;
  align-items: center;
  gap: 8px;
}
.nx-acg-quote {
  margin-top: 6px;
  font-size: 11px;
  color: #cbd5e1;
  line-height: 1.4;
  border-left: 2px solid #3b82f6;
  padding-left: 6px;
}
.nx-acg-tags {
  display: flex;
  flex-wrap: wrap;
  gap: 4px;
  margin-top: 6px;
}
.nx-acg-tag {
  background: rgba(47, 101, 245, 0.22);
  border: 1px solid rgba(96, 165, 250, 0.35);
  color: #dbeafe;
  border-radius: 999px;
  padding: 1px 7px;
  font-size: 10.5px;
  cursor: pointer;
}
.nx-acg-tag:hover {
  background: rgba(47, 101, 245, 0.42);
}
`;

function buildAcgAttachment(
  entry: AcgEntry,
  pinned: boolean,
  opts?: { showQuote?: boolean; showTags?: boolean; accentColor?: string }
): RichAttachment {
  const showQuote = opts?.showQuote !== false;
  const showTags = opts?.showTags !== false;
  const accentColor =
    typeof opts?.accentColor === "string" && /^#[0-9a-fA-F]{3,8}$/.test(opts.accentColor)
      ? opts.accentColor
      : "#3b82f6";

  const tagsHtml = showTags
    ? entry.tags
        .map(
          (t) =>
            `<button class="nx-acg-tag" data-nexime-commit="${escapeHtml(t)}">#${escapeHtml(t)}</button>`
        )
        .join("")
    : "";

  const html = `
    <div class="nx-acg-card">
      <div class="nx-acg-head">
        <svg width="32" height="32" viewBox="0 0 44 44" style="flex-shrink:0;">
          <rect width="44" height="44" rx="10" fill="${entry.color}33" stroke="${entry.color}" stroke-width="2"/>
          <text x="22" y="29" text-anchor="middle" fill="${entry.color}" font-size="20" font-weight="900" font-family="sans-serif">${escapeHtml(entry.monogram)}</text>
        </svg>
        <div>
          <div style="font-size:12.5px;font-weight:700;color:#fff;">${escapeHtml(entry.term)}</div>
          <div style="font-size:10.5px;color:#94a3b8;">《${escapeHtml(entry.work)}》 · ${escapeHtml(entry.roleOrType)}</div>
          <div style="font-size:10px;color:#64748b;">${escapeHtml(entry.cvOrStudio)}</div>
        </div>
      </div>
      ${showQuote ? `<div class="nx-acg-quote" style="border-left-color:${escapeHtml(accentColor)};">${escapeHtml(entry.quote)}</div>` : ""}
      ${showTags ? `<div class="nx-acg-tags">${tagsHtml}</div>` : ""}
    </div>
  `;

  return {
    kind: "html",
    placement: "preview",
    pinned,
    html,
    css: ACG_CSS,
  };
}

export default definePlugin({
  id: "acg_preview",
  name: "ACG 萌娘百科卡片",
  version: "1.2.0",
  author: "Nexime Team",
  platforms: ["linux", "windows", "android"],
  triggers: ["/wiki"],
  description: "通过 /wiki <词条> 展示富媒体百科卡片（普通打字保持极简候选条）",
  settings: [
    {
      key: "showQuote",
      label: "显示角色经典台词 / 设定导语",
      group: "卡片外观",
      type: "boolean",
      default: true,
    },
    {
      key: "showTags",
      label: "显示快捷上屏标签芯片 (#Tag)",
      group: "卡片外观",
      type: "boolean",
      default: true,
    },
    {
      key: "accentColor",
      label: "引言边框强调色",
      group: "卡片外观",
      type: "color",
      default: "#3b82f6",
    },
  ],
  settingsPanel: {
    title: "主题色快捷预设 (Custom Settings Panel)",
    css: `
      .acg-preset-bar { display: flex; flex-wrap: wrap; gap: 8px; align-items: center; }
      .acg-swatch-btn {
        border: 1px solid rgba(148, 163, 184, 0.35);
        border-radius: 999px;
        padding: 4px 10px;
        font-size: 12px;
        cursor: pointer;
        background: rgba(15, 23, 42, 0.06);
        color: inherit;
      }
    `,
    html: `
      <div class="acg-preset-bar">
        <button type="button" class="acg-swatch-btn" onclick="window.NeximePluginSettingsApi?.set('accentColor', '#3b82f6'); window.NeximePluginSettingsApi?.save()">点兔蓝 #3b82f6</button>
        <button type="button" class="acg-swatch-btn" onclick="window.NeximePluginSettingsApi?.set('accentColor', '#ec4899'); window.NeximePluginSettingsApi?.save()">波奇粉 #ec4899</button>
        <button type="button" class="acg-swatch-btn" onclick="window.NeximePluginSettingsApi?.set('accentColor', '#14b8a6'); window.NeximePluginSettingsApi?.save()">初音绿 #14b8a6</button>
        <button type="button" class="acg-swatch-btn" onclick="window.NeximePluginSettingsApi?.set('accentColor', '#a855f7'); window.NeximePluginSettingsApi?.save()">稻妻紫 #a855f7</button>
      </div>
    `,
  },
  translators: [
    {
      name: "acg_wiki_translator",
      mode: "async",
      priority: 88,
      async translate(ctx): Promise<RichCandidate[]> {
        const seg = ctx.segments[0];
        if (!seg || seg.tag !== "command" || seg.commandName !== "wiki") {
          return [];
        }
        const q = (seg.commandArgs ?? "").trim().toLowerCase();
        const matches = q
          ? ACG_ENCYCLOPEDIA.filter(
              (e) =>
                e.term.toLowerCase().includes(q) ||
                e.work.toLowerCase().includes(q) ||
                e.tags.some((t) => t.toLowerCase().includes(q))
            )
          : ACG_ENCYCLOPEDIA;

        const list = matches.length > 0 ? matches : ACG_ENCYCLOPEDIA;
        const cardOpts = {
          showQuote: ctx.pluginSettings?.showQuote !== false,
          showTags: ctx.pluginSettings?.showTags !== false,
          accentColor:
            typeof ctx.pluginSettings?.accentColor === "string"
              ? ctx.pluginSettings.accentColor
              : "#3b82f6",
        };
        return list.map((entry, idx) => ({
          id: `acg_wiki_${entry.term}`,
          text: entry.term,
          comment: `《${entry.work}》`,
          score: 200 - idx,
          source: "acg_preview",
          rich: buildAcgAttachment(entry, idx === 0, cardOpts),
        }));
      },
    },
  ],
});
