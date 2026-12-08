import type {
  CandidateBadge,
  RenderState,
  RichAttachment,
  RichCandidate,
} from "@nexime/sdk";

const SCHEMA_SHORT_MAP: Record<string, string> = {
  微软双拼: "微拼",
  小鹤双拼: "小鹤",
  自然码双拼: "自然",
  搜狗双拼: "搜狗",
  墨奇双拼: "墨奇",
};

export const BLOCKED_HTML_TAGS = new Set<string>([
  "script", "iframe", "frame", "frameset", "object", "embed", "applet",
  "base", "link", "meta", "title", "style", "noscript", "template",
  "form", "input", "textarea", "select", "option", "optgroup", "datalist",
  "output", "portal", "fencedframe", "audio", "video", "source", "track",
  "canvas", "math", "foreignobject", "animate", "animatemotion",
  "animatetransform", "set", "mpath", "use", "feimage", "handler", "listener",
]);

export const ALLOWED_HTML_AND_SVG_TAGS = new Set<string>([
  "div", "span", "p", "br", "hr", "b", "strong", "i", "em", "u", "s",
  "del", "ins", "mark", "small", "sub", "sup", "code", "pre", "kbd",
  "samp", "var", "blockquote", "ul", "ol", "li", "dl", "dt", "dd",
  "table", "thead", "tbody", "tfoot", "tr", "th", "td", "caption",
  "colgroup", "col", "h1", "h2", "h3", "h4", "h5", "h6", "button",
  "img", "a", "abbr", "cite", "q", "time", "dfn", "ruby", "rt", "rp",
  "bdi", "bdo", "wbr", "details", "summary", "figure", "figcaption",
  "meter", "progress", "section", "article", "header", "footer", "aside",
  "main", "nav",
  "svg", "g", "path", "rect", "circle", "ellipse", "line", "polyline",
  "polygon", "text", "tspan", "defs", "lineargradient", "radialgradient",
  "stop", "clippath", "mask", "pattern", "symbol",
]);

export const SVG_DEF_ID_TAGS = new Set<string>([
  "lineargradient", "radialgradient", "clippath", "mask", "pattern", "symbol",
]);

export const ALLOWED_ATTRIBUTES = new Set<string>([
  "class", "title", "role", "aria-label", "aria-hidden", "dir", "lang",
  "align", "valign", "width", "height", "colspan", "rowspan", "span",
  "alt", "disabled", "value", "max", "min", "low", "high", "optimum", "open",
  "xmlns", "viewbox", "preserveaspectratio", "d", "fill", "fill-opacity",
  "fill-rule", "stroke", "stroke-width", "stroke-opacity", "stroke-linecap",
  "stroke-linejoin", "stroke-dasharray", "stroke-dashoffset", "opacity",
  "transform", "cx", "cy", "r", "rx", "ry", "x", "y", "x1", "y1", "x2", "y2",
  "points", "offset", "stop-color", "stop-opacity", "gradientunits",
  "gradienttransform", "patternunits", "clippathunits", "text-anchor",
  "dominant-baseline", "font-size", "font-weight", "font-family", "letter-spacing",
]);

export const PANEL_MIN_MAX_W = 280;
export const PANEL_WIDE_MAX_W = 1080;
export const HORIZONTAL_COMFORT_MAX_W = 720;

export function escapeHtml(raw: string): string {
  return String(raw)
    .replace(/&/g, "&amp;")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;")
    .replace(/"/g, "&quot;")
    .replace(/'/g, "&#39;");
}

export function isSafeSvgDataUri(uri: string): boolean {
  const commaIdx = uri.indexOf(",");
  if (commaIdx < 0) return false;
  const meta = uri.slice(0, commaIdx).toLowerCase();
  const payload = uri.slice(commaIdx + 1);
  let decoded = payload;
  try {
    if (meta.includes(";base64")) {
      decoded = typeof atob === "function" ? atob(payload) : payload;
    } else {
      decoded = decodeURIComponent(payload);
    }
  } catch {
    return false;
  }
  return !/<\s*(?:script|foreignobject|iframe|object|embed)\b|javascript\s*:|vbscript\s*:|\bon[a-z]+\s*=/i.test(
    decoded
  );
}

export function formatSchemaLabel(state: RenderState): string {
  const raw = (state.schemaShortName || state.schemaName || state.schemaId || "").trim();
  if (!raw) return "";
  return SCHEMA_SHORT_MAP[raw] ?? raw;
}

export function clamp(n: number, lo: number, hi: number): number {
  return Math.max(lo, Math.min(hi, n));
}

export function computePanelMaxWidth(screenW: number): number {
  const safeScreenW =
    typeof screenW === "number" && Number.isFinite(screenW) && screenW > 0
      ? screenW
      : 1920;
  return Math.max(PANEL_MIN_MAX_W, Math.min(PANEL_WIDE_MAX_W, safeScreenW - 24));
}

function estimateTextVisualWidth(text: string, cjkPx: number, asciiPx: number): number {
  let width = 0;
  for (const ch of text) {
    const cp = ch.codePointAt(0) ?? 0;
    const isWide =
      (cp >= 0x2e80 && cp <= 0x9fff) ||
      (cp >= 0xac00 && cp <= 0xd7af) ||
      (cp >= 0xf900 && cp <= 0xfaff) ||
      (cp >= 0xfe10 && cp <= 0xfe6f) ||
      (cp >= 0xff00 && cp <= 0xff60) ||
      (cp >= 0xffe0 && cp <= 0xffe6) ||
      cp >= 0x1f000;
    width += isWide ? cjkPx : asciiPx;
  }
  return width;
}

export function shouldShowInline(
  rich: RichAttachment | undefined,
  layout: RenderState["layout"]
): boolean {
  if (!rich || layout === "grid") return false;
  if (rich.placement === "inline") return true;
  if (rich.placement === "grid-tile") return false;
  if (rich.placement === "preview") {
    return Boolean(rich.colorHex);
  }
  if (rich.kind === "color" || Boolean(rich.colorHex)) return true;
  if (
    rich.kind === "image" &&
    !rich.title &&
    !rich.subtitle &&
    !rich.html &&
    (rich.width ?? 32) <= 48
  ) {
    return true;
  }
  return false;
}

export function shouldShowPreview(
  rich: RichAttachment | undefined,
  layout: RenderState["layout"]
): boolean {
  if (!rich) return false;
  if (rich.placement === "preview") return true;
  if (rich.placement === "inline" || rich.placement === "grid-tile") return false;
  if (layout === "grid") return Boolean(rich.pinned && (rich.html || rich.title));
  if (rich.kind === "card" || rich.kind === "html") return true;
  if (rich.kind === "color") {
    return Boolean(rich.html || rich.title || rich.subtitle || rich.footer);
  }
  if (rich.kind === "image") {
    return Boolean(rich.title || rich.subtitle || rich.html || (rich.width ?? 120) > 48);
  }
  return false;
}

export function estimateHorizontalCandidatesWidth(
  candidates: readonly RichCandidate[],
  scale = 1
): number {
  if (candidates.length === 0) return 0;
  let totalCardContentW = 0;
  for (let i = 0; i < candidates.length; i++) {
    const c = candidates[i];
    const idxDigits = String(i + 1).length;
    const text = String(c.displayText || c.text || "");
    const comment = c.comment ? String(c.comment) : "";
    let pillW = 18 + idxDigits * 8 + 4 + estimateTextVisualWidth(text, 13.5, 7.8);
    if (c.rich && shouldShowInline(c.rich, "horizontal")) {
      if (c.rich.colorHex) pillW += 15;
      if (c.rich.imageUrl && c.rich.placement !== "preview") {
        pillW += clamp(c.rich.width ?? 18, 14, 22) + 4;
      }
    }
    if (comment) {
      pillW += 5 + Math.min(240, estimateTextVisualWidth(comment, 12, 6.8));
    }
    totalCardContentW += pillW;
  }
  totalCardContentW += Math.max(0, candidates.length - 1) * 5 + 10;
  return totalCardContentW * scale + 6;
}

export function getDisplayPage(state: RenderState): { current: number; total: number } {
  const total = Math.max(1, state.totalPages || 1);
  if (state.page <= 0) {
    return { current: 1, total };
  }
  if (state.pageSize > 0 && typeof state.globalCursor === "number") {
    const zeroBasedFromCursor = Math.floor(state.globalCursor / state.pageSize);
    if (state.page === zeroBasedFromCursor) {
      return { current: clamp(state.page + 1, 1, total), total };
    }
    if (state.page === zeroBasedFromCursor + 1) {
      return { current: clamp(state.page, 1, total), total };
    }
  }
  return { current: clamp(state.page + 1, 1, total), total };
}

export interface ViewBuilderContext {
  resolveUrl: (url: string | undefined, allowImageData?: boolean) => string;
  sanitizeHtmlFragment: (html: string) => DocumentFragment;
  gridImgCache: Map<string, HTMLImageElement>;
}

export function renderHeaderView(
  preeditEl: HTMLDivElement,
  metaBarEl: HTMLDivElement,
  state: RenderState
): void {
  preeditEl.replaceChildren();
  const displayPreedit = state.preedit || state.rawInput || "";

  if (displayPreedit.startsWith("/")) {
    const spaceIdx = displayPreedit.indexOf(" ");
    const cmdPart = spaceIdx === -1 ? displayPreedit : displayPreedit.slice(0, spaceIdx);
    const argPart = spaceIdx === -1 ? "" : displayPreedit.slice(spaceIdx + 1);

    const cmdSpan = document.createElement("span");
    cmdSpan.className = "nx-syl nx-syl-cmd";
    cmdSpan.textContent = cmdPart;
    preeditEl.appendChild(cmdSpan);

    if (spaceIdx !== -1) {
      const sp = document.createElement("span");
      sp.className = "nx-syl-sep";
      sp.textContent = " ";
      preeditEl.appendChild(sp);
    }

    if (argPart) {
      const argSpan = document.createElement("span");
      argSpan.className = "nx-syl";
      argSpan.textContent = argPart;
      preeditEl.appendChild(argSpan);
    }
  } else if (displayPreedit.length > 0) {
    const tokens = displayPreedit.split(/('|\s+)/);
    for (const tok of tokens) {
      if (!tok) continue;
      if (tok === "'") {
        const sep = document.createElement("span");
        sep.className = "nx-syl-sep";
        sep.textContent = "'";
        preeditEl.appendChild(sep);
      } else if (/^\s+$/.test(tok)) {
        const sp = document.createElement("span");
        sp.className = "nx-syl-sep";
        sp.textContent = " ";
        preeditEl.appendChild(sp);
      } else {
        const syl = document.createElement("span");
        syl.className = "nx-syl";
        syl.textContent = tok;
        preeditEl.appendChild(syl);
      }
    }
  } else if (state.auxUp) {
    const aux = document.createElement("span");
    aux.className = "nx-syl";
    aux.textContent = state.auxUp;
    preeditEl.appendChild(aux);
  }

  const caret = document.createElement("span");
  caret.className = "nx-caret";
  caret.setAttribute("aria-hidden", "true");
  preeditEl.appendChild(caret);

  metaBarEl.replaceChildren();

  if (state.subMode === "En") {
    const subPill = document.createElement("span");
    subPill.className = "nx-pill nx-pill-submode";
    subPill.textContent = "En";
    metaBarEl.appendChild(subPill);
  }

  const schemaLabel = formatSchemaLabel(state);
  if (schemaLabel) {
    const schemaPill = document.createElement("span");
    schemaPill.className = "nx-pill nx-pill-schema";
    schemaPill.textContent = schemaLabel;
    metaBarEl.appendChild(schemaPill);
  }

  if (state.phase === "async_done") {
    const aiDot = document.createElement("span");
    aiDot.className = "nx-ai-dot";
    aiDot.textContent = "✦";
    aiDot.title =
      typeof state.latencyMs === "number" && Number.isFinite(state.latencyMs)
        ? `AI ${Math.round(state.latencyMs)}ms`
        : "AI";
    metaBarEl.appendChild(aiDot);
  }

  if (state.totalPages > 1) {
    const { current, total } = getDisplayPage(state);
    const pager = document.createElement("div");
    pager.className = "nx-pager";

    const prevBtn = document.createElement("button");
    prevBtn.type = "button";
    prevBtn.className = "nx-page-btn";
    prevBtn.dataset.neximePage = "-1";
    prevBtn.disabled = current <= 1;
    prevBtn.title = "上一页";
    prevBtn.textContent = "‹";

    const pageText = document.createElement("span");
    pageText.className = "nx-page-text";
    pageText.textContent = `${current}/${total}`;

    const nextBtn = document.createElement("button");
    nextBtn.type = "button";
    nextBtn.className = "nx-page-btn";
    nextBtn.dataset.neximePage = "1";
    nextBtn.disabled = current >= total;
    nextBtn.title = "下一页";
    nextBtn.textContent = "›";

    pager.append(prevBtn, pageText, nextBtn);
    metaBarEl.appendChild(pager);
  }
}

export function buildListCandidateView(
  ctx: ViewBuilderContext,
  cand: RichCandidate,
  index: number,
  active: boolean,
  layout: RenderState["layout"]
): HTMLDivElement {
  const row = document.createElement("div");
  row.className = "nx-cand";
  row.dataset.neximeIndex = String(index);
  row.dataset.active = active ? "true" : "false";
  if (cand.source) {
    row.dataset.source = cand.source;
  }

  const main = document.createElement("div");
  main.className = "nx-cand-main";

  const idxSpan = document.createElement("span");
  idxSpan.className = "nx-cand-idx";
  idxSpan.textContent = String(index + 1);
  main.appendChild(idxSpan);

  if (shouldShowInline(cand.rich, layout) && cand.rich) {
    const rich = cand.rich;
    if (rich.colorHex) {
      const swatch = document.createElement("span");
      swatch.className = "nx-inline-swatch";
      swatch.style.backgroundColor = rich.colorHex;
      main.appendChild(swatch);
    }
    if (rich.imageUrl && rich.placement !== "preview") {
      const safeSrc = ctx.resolveUrl(rich.imageUrl, true);
      if (safeSrc) {
        const img = document.createElement("img");
        img.className = "nx-inline-thumb";
        img.src = safeSrc;
        img.alt = String(rich.imageAlt || cand.displayText || cand.text || "");
        const w = clamp(rich.width ?? 18, 14, 22);
        const h = clamp(rich.height ?? 18, 14, 22);
        img.style.width = `${w}px`;
        img.style.height = `${h}px`;
        main.appendChild(img);
      }
    }
    if (rich.html && rich.placement === "inline") {
      const inlineHtml = document.createElement("span");
      inlineHtml.className = "nx-inline-html";
      inlineHtml.replaceChildren(ctx.sanitizeHtmlFragment(rich.html));
      main.appendChild(inlineHtml);
    }
  }

  const textSpan = document.createElement("span");
  textSpan.className = "nx-cand-text";
  textSpan.textContent = String(cand.displayText || cand.text || "");
  main.appendChild(textSpan);

  row.appendChild(main);

  if (cand.comment) {
    const commentSpan = document.createElement("span");
    commentSpan.className = "nx-cand-comment";
    commentSpan.textContent = String(cand.comment);
    row.appendChild(commentSpan);
  }

  return row;
}

export function buildGridTileView(
  ctx: ViewBuilderContext,
  cand: RichCandidate,
  index: number,
  active: boolean
): HTMLDivElement {
  const tile = document.createElement("div");
  tile.className = "nx-grid-tile";
  tile.dataset.neximeIndex = String(index);
  tile.dataset.active = active ? "true" : "false";

  const idxBadge = document.createElement("span");
  idxBadge.className = "nx-grid-idx";
  idxBadge.textContent = String(index + 1);
  tile.appendChild(idxBadge);

  const media = document.createElement("div");
  media.className = "nx-grid-media";

  const imgUrl = cand.rich?.imageUrl ? ctx.resolveUrl(cand.rich.imageUrl, true) : "";
  if (imgUrl) {
    let img = ctx.gridImgCache.get(imgUrl);
    if (!img || img.isConnected) {
      img = document.createElement("img");
      img.className = "nx-grid-img";
      img.src = imgUrl;
      ctx.gridImgCache.set(imgUrl, img);
      if (ctx.gridImgCache.size > 64) {
        const oldest = ctx.gridImgCache.keys().next().value;
        if (oldest) ctx.gridImgCache.delete(oldest);
      }
    }
    img.alt = String(cand.rich?.imageAlt || cand.displayText || cand.text || "");
    media.appendChild(img);
  } else if (cand.rich?.html) {
    media.replaceChildren(ctx.sanitizeHtmlFragment(cand.rich.html));
  } else if (cand.rich?.colorHex) {
    const swatch = document.createElement("div");
    swatch.style.width = "44px";
    swatch.style.height = "44px";
    swatch.style.borderRadius = "8px";
    swatch.style.backgroundColor = cand.rich.colorHex;
    media.appendChild(swatch);
  } else {
    const fallback = document.createElement("span");
    fallback.style.fontSize = "20px";
    fallback.textContent = String(cand.displayText || cand.text || "");
    media.appendChild(fallback);
  }

  tile.appendChild(media);

  const caption = document.createElement("div");
  caption.className = "nx-grid-caption";
  caption.textContent = String(
    cand.rich?.title || cand.displayText || cand.comment || cand.text || ""
  );
  tile.appendChild(caption);

  return tile;
}

export function buildBadgeView(badge: CandidateBadge): HTMLSpanElement {
  const el = document.createElement("span");
  el.className = "nx-badge";
  el.dataset.tone = badge.tone || "muted";
  el.textContent = badge.text;
  return el;
}

export function buildRichCardView(
  ctx: ViewBuilderContext,
  rich: RichAttachment,
  cand: RichCandidate
): HTMLDivElement {
  const card = document.createElement("div");
  card.className = "nx-rich-card";
  card.dataset.richKind = rich.kind;

  if (rich.title || rich.subtitle || rich.colorHex) {
    const head = document.createElement("div");
    head.className = "nx-rich-head";

    const titles = document.createElement("div");
    titles.className = "nx-rich-titles";

    if (rich.title) {
      const t = document.createElement("div");
      t.className = "nx-rich-title";
      t.textContent = String(rich.title);
      titles.appendChild(t);
    }
    if (rich.subtitle) {
      const sub = document.createElement("div");
      sub.className = "nx-rich-subtitle";
      sub.textContent = String(rich.subtitle);
      titles.appendChild(sub);
    }
    head.appendChild(titles);

    if (rich.colorHex) {
      const swatch = document.createElement("div");
      swatch.className = "nx-rich-swatch-lg";
      swatch.style.backgroundColor = rich.colorHex;
      head.appendChild(swatch);
    }

    card.appendChild(head);
  }

  if (rich.imageUrl) {
    const safeSrc = ctx.resolveUrl(rich.imageUrl, true);
    if (safeSrc) {
      const wrap = document.createElement("div");
      wrap.className = "nx-rich-img-wrap";
      const img = document.createElement("img");
      img.className = "nx-rich-img";
      img.src = safeSrc;
      img.alt = String(
        rich.imageAlt || rich.title || cand.displayText || cand.text || ""
      );
      if (rich.width) {
        img.style.maxWidth = `${clamp(rich.width, 32, 180)}px`;
      }
      if (rich.height) {
        img.style.maxHeight = `${clamp(rich.height, 32, 120)}px`;
      }
      wrap.appendChild(img);
      card.appendChild(wrap);
    }
  }

  if (rich.html) {
    const htmlBox = document.createElement("div");
    htmlBox.className = "nx-rich-html";
    htmlBox.replaceChildren(ctx.sanitizeHtmlFragment(rich.html));
    card.appendChild(htmlBox);
  }

  if (rich.footer) {
    const foot = document.createElement("div");
    foot.className = "nx-rich-footer";
    foot.textContent = String(rich.footer);
    card.appendChild(foot);
  }

  return card;
}
