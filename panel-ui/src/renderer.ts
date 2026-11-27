import type {
  CandidateBadge,
  PanelWidget,
  RenderState,
  RichAttachment,
  RichCandidate,
} from "@nexime/sdk";

export type PanelClientEvent =
  | { type: "select_on_page"; ic: string; index: number }
  | { type: "page"; ic: string; delta: -1 | 1 }
  | { type: "direct_commit"; ic: string; text: string }
  | {
      type: "plugin_action";
      ic: string;
      pluginId: string;
      actionId: string;
      payload: Record<string, unknown>;
    };

export interface PanelRendererOptions {
  root: HTMLElement;
  assetOrigin?: string;
  onEvent?: (event: PanelClientEvent) => void;
  onAfterRender?: (state: RenderState) => void;
}

const SCHEMA_SHORT_MAP: Record<string, string> = {
  微软双拼: "微拼",
  小鹤双拼: "小鹤",
  自然码双拼: "自然",
  搜狗双拼: "搜狗",
  墨奇双拼: "墨奇",
};

const BLOCKED_HTML_TAGS = new Set<string>([
  "script",
  "iframe",
  "frame",
  "frameset",
  "object",
  "embed",
  "applet",
  "base",
  "link",
  "meta",
  "title",
  "style",
  "noscript",
  "template",
  "form",
  "input",
  "textarea",
  "select",
  "option",
  "optgroup",
  "datalist",
  "output",
  "portal",
  "fencedframe",
  "audio",
  "video",
  "source",
  "track",
  "canvas",
  "math",
  "foreignobject",
  "animate",
  "animatemotion",
  "animatetransform",
  "set",
  "mpath",
  "use",
  "feimage",
  "handler",
  "listener",
]);

const ALLOWED_HTML_AND_SVG_TAGS = new Set<string>([
  "div",
  "span",
  "p",
  "br",
  "hr",
  "b",
  "strong",
  "i",
  "em",
  "u",
  "s",
  "del",
  "ins",
  "mark",
  "small",
  "sub",
  "sup",
  "code",
  "pre",
  "kbd",
  "samp",
  "var",
  "blockquote",
  "ul",
  "ol",
  "li",
  "dl",
  "dt",
  "dd",
  "table",
  "thead",
  "tbody",
  "tfoot",
  "tr",
  "th",
  "td",
  "caption",
  "colgroup",
  "col",
  "h1",
  "h2",
  "h3",
  "h4",
  "h5",
  "h6",
  "button",
  "img",
  "a",
  "abbr",
  "cite",
  "q",
  "time",
  "dfn",
  "ruby",
  "rt",
  "rp",
  "bdi",
  "bdo",
  "wbr",
  "details",
  "summary",
  "figure",
  "figcaption",
  "meter",
  "progress",
  "section",
  "article",
  "header",
  "footer",
  "aside",
  "main",
  "nav",
  // Safe inline SVG vector elements
  "svg",
  "g",
  "path",
  "rect",
  "circle",
  "ellipse",
  "line",
  "polyline",
  "polygon",
  "text",
  "tspan",
  "defs",
  "lineargradient",
  "radialgradient",
  "stop",
  "clippath",
  "mask",
  "pattern",
  "symbol",
]);

const SVG_DEF_ID_TAGS = new Set<string>([
  "lineargradient",
  "radialgradient",
  "clippath",
  "mask",
  "pattern",
  "symbol",
]);

const ALLOWED_ATTRIBUTES = new Set<string>([
  "class",
  "title",
  "role",
  "aria-label",
  "aria-hidden",
  "dir",
  "lang",
  "align",
  "valign",
  "width",
  "height",
  "colspan",
  "rowspan",
  "span",
  "alt",
  "disabled",
  "value",
  "max",
  "min",
  "low",
  "high",
  "optimum",
  "open",
  // SVG presentation attributes
  "xmlns",
  "viewbox",
  "preserveaspectratio",
  "d",
  "fill",
  "fill-opacity",
  "fill-rule",
  "stroke",
  "stroke-width",
  "stroke-opacity",
  "stroke-linecap",
  "stroke-linejoin",
  "stroke-dasharray",
  "stroke-dashoffset",
  "opacity",
  "transform",
  "cx",
  "cy",
  "r",
  "rx",
  "ry",
  "x",
  "y",
  "x1",
  "y1",
  "x2",
  "y2",
  "points",
  "offset",
  "stop-color",
  "stop-opacity",
  "gradientunits",
  "gradienttransform",
  "patternunits",
  "clippathunits",
  "text-anchor",
  "dominant-baseline",
  "font-size",
  "font-weight",
  "font-family",
  "letter-spacing",
]);

export function escapeHtml(raw: string): string {
  return String(raw)
    .replace(/&/g, "&amp;")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;")
    .replace(/"/g, "&quot;")
    .replace(/'/g, "&#39;");
}

function isSafeSvgDataUri(uri: string): boolean {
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

function formatSchemaLabel(state: RenderState): string {
  const raw = (state.schemaShortName || state.schemaName || state.schemaId || "").trim();
  if (!raw) return "";
  return SCHEMA_SHORT_MAP[raw] ?? raw;
}

function clamp(n: number, lo: number, hi: number): number {
  return Math.max(lo, Math.min(hi, n));
}

function getDisplayPage(state: RenderState): { current: number; total: number } {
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
  // Default: `page` in RenderState is 0-indexed alongside cursorInPage & globalCursor
  return { current: clamp(state.page + 1, 1, total), total };
}

function shouldShowInline(rich: RichAttachment | undefined, layout: RenderState["layout"]): boolean {
  if (!rich || layout === "grid") return false;
  if (rich.placement === "inline") return true;
  if (rich.placement === "grid-tile") return false;
  if (rich.placement === "preview") {
    // Still show compact color dot on the candidate row if colorHex is present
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

function shouldShowPreview(rich: RichAttachment | undefined, layout: RenderState["layout"]): boolean {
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

export class PanelRenderer {
  private readonly root: HTMLElement;
  private readonly assetOrigin: string;
  private readonly onEvent?: (event: PanelClientEvent) => void;
  private readonly onAfterRender?: (state: RenderState) => void;

  private currentState: RenderState | null = null;
  private scopedStyleEl: HTMLStyleElement;
  private cardEl: HTMLDivElement;
  private headerEl: HTMLDivElement;
  private preeditEl: HTMLDivElement;
  private metaBarEl: HTMLDivElement;
  private slotHeaderEl: HTMLDivElement;
  private bodyEl: HTMLDivElement;
  private candidatesWrapEl: HTMLDivElement;
  private candidatesEl: HTMLDivElement;
  private asideEl: HTMLDivElement;
  private slotFooterEl: HTMLDivElement;

  private lastScopedCss = "";
  private lastSlotHeaderSig = "";
  private lastSlotFooterSig = "";
  private lastAsideSig = "";
  private gridImgCache = new Map<string, HTMLImageElement>();

  constructor(options: PanelRendererOptions) {
    this.root = options.root;
    this.assetOrigin =
      options.assetOrigin ??
      (typeof window !== "undefined" && window.location.protocol.startsWith("http")
        ? window.location.origin
        : "http://127.0.0.1:18990");
    this.onEvent = options.onEvent;
    this.onAfterRender = options.onAfterRender;

    this.root.innerHTML = "";
    this.root.dataset.visible = "false";

    this.scopedStyleEl = document.createElement("style");
    this.scopedStyleEl.setAttribute("data-nexime-scoped", "true");

    this.cardEl = document.createElement("div");
    this.cardEl.className = "nx-panel-card";

    this.headerEl = document.createElement("div");
    this.headerEl.className = "nx-header";

    this.preeditEl = document.createElement("div");
    this.preeditEl.className = "nx-preedit-wrap";

    this.metaBarEl = document.createElement("div");
    this.metaBarEl.className = "nx-meta-bar";

    this.headerEl.append(this.preeditEl, this.metaBarEl);

    this.slotHeaderEl = document.createElement("div");
    this.slotHeaderEl.className = "nx-slot-header";

    this.bodyEl = document.createElement("div");
    this.bodyEl.className = "nx-body";

    this.candidatesWrapEl = document.createElement("div");
    this.candidatesWrapEl.className = "nx-candidates-wrap";

    this.candidatesEl = document.createElement("div");
    this.candidatesEl.className = "nx-candidates";
    this.candidatesEl.dataset.layout = "horizontal";
    this.candidatesWrapEl.appendChild(this.candidatesEl);

    this.asideEl = document.createElement("div");
    this.asideEl.className = "nx-aside";

    this.bodyEl.append(this.candidatesWrapEl, this.asideEl);

    this.slotFooterEl = document.createElement("div");
    this.slotFooterEl.className = "nx-slot-footer";

    this.cardEl.append(
      this.headerEl,
      this.slotHeaderEl,
      this.bodyEl,
      this.slotFooterEl
    );
    this.root.append(this.scopedStyleEl, this.cardEl);

    this.bindInteractions();
  }

  public getState(): RenderState | null {
    return this.currentState;
  }

  public resolveUrl(url: string | undefined, allowImageData = true): string {
    if (!url || typeof url !== "string") return "";
    const cleaned = url.replace(/[\u0000-\u001f\u007f]+/g, "").trim();
    if (!cleaned) return "";

    if (cleaned.startsWith("/") && !cleaned.startsWith("//")) {
      return `${this.assetOrigin}${cleaned}`;
    }

    const lower = cleaned.toLowerCase();
    if (lower.startsWith("http://") || lower.startsWith("https://")) {
      return cleaned;
    }

    if (allowImageData) {
      if (lower.startsWith("blob:")) {
        return cleaned;
      }
      if (
        /^data:image\/(?:png|jpe?g|gif|webp|avif|bmp|x-icon|vnd\.microsoft\.icon)(?:;[a-z0-9=+-]+)*,/i.test(
          cleaned
        )
      ) {
        return cleaned;
      }
      if (/^data:image\/svg\+xml(?:;[a-z0-9=+-]+)*,/i.test(cleaned)) {
        return isSafeSvgDataUri(cleaned) ? cleaned : "";
      }
    }

    return "";
  }

  private sanitizeCssUrls(css: string): string {
    return css.replace(/url\s*\(([^)]*)\)/gi, (_full, rawInner: string) => {
      const inner = rawInner.trim().replace(/^['"]|['"]$/g, "").trim();
      if (/^#[a-zA-Z][\w-]{0,63}$/.test(inner)) {
        return `url(${inner})`;
      }
      const resolved = this.resolveUrl(inner, true);
      if (!resolved) {
        return "none";
      }
      const safeEscaped = resolved.replace(/["'()\\\r\n]/g, "");
      return `url("${safeEscaped}")`;
    });
  }

  private sanitizeInlineStyle(styleText: string): string {
    if (!styleText) return "";
    let cleaned = styleText.replace(/[\u0000-\u001f\u007f]+/g, " ");
    cleaned = cleaned
      .replace(/@import\b[^;{}]*/gi, "")
      .replace(/expression\s*\([^)]*\)/gi, "")
      .replace(/(?:javascript|vbscript)\s*:/gi, "")
      .replace(/(?:-moz-binding|behavior)\s*:[^;]*/gi, "");
    return this.sanitizeCssUrls(cleaned).trim();
  }

  private sanitizeScopedCss(cssText: string): string {
    if (!cssText) return "";
    let cleaned = cssText
      .replace(/<\/style/gi, "")
      .replace(/@import\b[^;{}]*;?/gi, "")
      .replace(/expression\s*\([^)]*\)/gi, "")
      .replace(/(?:javascript|vbscript)\s*:/gi, "")
      .replace(/(?:-moz-binding|behavior)\s*:[^;}]*/gi, "");
    return this.sanitizeCssUrls(cleaned);
  }

  private sanitizeDomSubtree(parent: Node): void {
    const children = Array.from(parent.childNodes);
    for (const node of children) {
      if (node.nodeType === Node.TEXT_NODE) {
        continue;
      }
      if (node.nodeType !== Node.ELEMENT_NODE) {
        parent.removeChild(node);
        continue;
      }

      const el = node as Element;
      const tag = el.tagName.toLowerCase();

      if (BLOCKED_HTML_TAGS.has(tag)) {
        parent.removeChild(el);
        continue;
      }

      if (!ALLOWED_HTML_AND_SVG_TAGS.has(tag)) {
        this.sanitizeDomSubtree(el);
        const promoted = Array.from(el.childNodes);
        for (const child of promoted) {
          parent.insertBefore(child, el);
        }
        parent.removeChild(el);
        continue;
      }

      const attrs = Array.from(el.attributes);
      let removeImgElement = false;

      for (const attr of attrs) {
        const attrName = attr.name.toLowerCase();
        const attrVal = attr.value;

        if (
          attrName.startsWith("on") ||
          attrName === "srcdoc" ||
          attrName === "formaction" ||
          attrName === "action" ||
          attrName === "xlink:href" ||
          attrName === "xmlns:xlink" ||
          attrName === "is" ||
          attrName === "autofocus" ||
          attrName === "ping" ||
          attrName === "attributionsrc"
        ) {
          el.removeAttribute(attr.name);
          continue;
        }

        if (attrName.startsWith("data-")) {
          if (
            attrName === "data-nexime-index" ||
            attrName === "data-nexime-page"
          ) {
            el.removeAttribute(attr.name);
          }
          continue;
        }

        if (attrName === "src") {
          if (tag !== "img") {
            el.removeAttribute(attr.name);
            continue;
          }
          const resolved = this.resolveUrl(attrVal, true);
          if (!resolved) {
            el.removeAttribute(attr.name);
            removeImgElement = true;
          } else {
            el.setAttribute("src", resolved);
          }
          continue;
        }

        if (attrName === "href") {
          if (tag !== "a") {
            el.removeAttribute(attr.name);
            continue;
          }
          const resolved = this.resolveUrl(attrVal, false);
          if (!resolved) {
            el.removeAttribute(attr.name);
          } else {
            el.setAttribute("href", resolved);
            el.setAttribute("rel", "noopener noreferrer");
          }
          continue;
        }

        if (attrName === "style") {
          const safeStyle = this.sanitizeInlineStyle(attrVal);
          if (safeStyle) {
            el.setAttribute("style", safeStyle);
          } else {
            el.removeAttribute(attr.name);
          }
          continue;
        }

        if (attrName === "id") {
          if (
            SVG_DEF_ID_TAGS.has(tag) &&
            /^[a-zA-Z][\w-]{0,63}$/.test(attrVal) &&
            !/^(?:nx-|panel-|pg-)/i.test(attrVal)
          ) {
            continue;
          }
          el.removeAttribute(attr.name);
          continue;
        }

        if (attrName === "type") {
          if (tag === "button") {
            el.setAttribute("type", "button");
          } else {
            el.removeAttribute(attr.name);
          }
          continue;
        }

        if (!ALLOWED_ATTRIBUTES.has(attrName)) {
          el.removeAttribute(attr.name);
        }
      }

      if (tag === "img" && (removeImgElement || !el.getAttribute("src"))) {
        parent.removeChild(el);
        continue;
      }

      if (tag === "button") {
        el.setAttribute("type", "button");
      }

      this.sanitizeDomSubtree(el);
    }
  }

  public sanitizeHtmlFragment(html: string): DocumentFragment {
    const tpl = document.createElement("template");
    if (!html) {
      return tpl.content;
    }
    tpl.innerHTML = String(html);
    this.sanitizeDomSubtree(tpl.content);
    return tpl.content;
  }

  public sanitizeHtml(html: string): string {
    const wrap = document.createElement("div");
    wrap.appendChild(this.sanitizeHtmlFragment(html));
    return wrap.innerHTML;
  }

  private bindInteractions(): void {
    let lastMouseDownHandledAt = -Infinity;

    const dispatchPointerTarget = (e: MouseEvent): boolean => {
      const state = this.currentState;
      if (!state || !this.onEvent) return false;
      const target = e.target instanceof Element ? e.target : null;
      if (!target) return false;

      // 1. Custom HTML [data-nexime-commit="..."]
      const commitEl = target.closest<HTMLElement>("[data-nexime-commit]");
      if (commitEl && this.root.contains(commitEl)) {
        e.preventDefault();
        e.stopPropagation();
        this.onEvent({
          type: "direct_commit",
          ic: state.ic,
          text: commitEl.dataset.neximeCommit ?? "",
        });
        return true;
      }

      // 2. Custom HTML [data-nexime-plugin="..."]
      const pluginEl = target.closest<HTMLElement>("[data-nexime-plugin]");
      if (pluginEl && this.root.contains(pluginEl)) {
        e.preventDefault();
        e.stopPropagation();
        const pluginId = pluginEl.dataset.neximePlugin ?? "";
        const actionId = pluginEl.dataset.neximeAction || "click";
        let payload: Record<string, unknown> = {};
        if (pluginEl.dataset.neximePayload) {
          try {
            const parsed = JSON.parse(pluginEl.dataset.neximePayload);
            payload =
              parsed && typeof parsed === "object" && !Array.isArray(parsed)
                ? (parsed as Record<string, unknown>)
                : { value: parsed };
          } catch {
            payload = { value: pluginEl.dataset.neximePayload };
          }
        } else {
          for (const [k, v] of Object.entries(pluginEl.dataset)) {
            if (
              k !== "neximePlugin" &&
              k !== "neximeAction" &&
              k !== "neximePayload" &&
              v !== undefined
            ) {
              payload[k] = v;
            }
          }
        }
        if (pluginId) {
          this.onEvent({
            type: "plugin_action",
            ic: state.ic,
            pluginId,
            actionId,
            payload,
          });
        }
        return true;
      }

      // 3. Paging buttons [data-nexime-page="-1" | "1"]
      const pageBtn = target.closest<HTMLButtonElement>("[data-nexime-page]");
      if (pageBtn && this.root.contains(pageBtn)) {
        e.preventDefault();
        e.stopPropagation();
        if (!pageBtn.disabled) {
          const rawDelta = Number(pageBtn.dataset.neximePage);
          this.onEvent({
            type: "page",
            ic: state.ic,
            delta: rawDelta < 0 ? -1 : 1,
          });
        }
        return true;
      }

      // 4. Candidate item [data-nexime-index="i"]
      const candEl = target.closest<HTMLElement>("[data-nexime-index]");
      if (candEl && this.root.contains(candEl)) {
        e.preventDefault();
        e.stopPropagation();
        const index = Number(candEl.dataset.neximeIndex);
        if (Number.isInteger(index) && index >= 0) {
          this.onEvent({
            type: "select_on_page",
            ic: state.ic,
            index,
          });
        }
        return true;
      }

      return false;
    };

    // Handle primary-button press immediately on mousedown inside Layer-Shell overlay
    // while preventing focus steal / text selection.
    this.root.addEventListener("mousedown", (e: MouseEvent) => {
      e.preventDefault();
      if (e.button !== 0) return;
      if (dispatchPointerTarget(e)) {
        lastMouseDownHandledAt = performance.now();
      }
    });

    // Fallback for synthetic .click() calls when no preceding mousedown fired
    this.root.addEventListener("click", (e: MouseEvent) => {
      const target = e.target instanceof Element ? e.target : null;
      const anchorEl = target?.closest("a[href]");
      if (anchorEl && this.root.contains(anchorEl)) {
        e.preventDefault();
      }
      if (performance.now() - lastMouseDownHandledAt < 600) {
        e.preventDefault();
        e.stopPropagation();
        return;
      }
      if (e.button !== 0) return;
      dispatchPointerTarget(e);
    });
  }

  public render(state: RenderState): void {
    this.currentState = state;

    const scale =
      typeof state.uiScale === "number" && state.uiScale >= 0.75 && state.uiScale <= 1.5
        ? state.uiScale
        : 1;
    (this.cardEl.style as any).zoom = scale !== 1 ? String(scale) : "";

    const screenW = state.anchor?.screenW > 0 ? state.anchor.screenW : 1920;
    const maxW = Math.max(240, Math.min(760, screenW - 16));
    this.root.style.setProperty("--nx-max-w", `${maxW}px`);

    if (!state.visible) {
      this.root.dataset.visible = "false";
      this.onAfterRender?.(state);
      return;
    }

    const effectiveLayout = state.layout || "horizontal";
    const candidates = state.candidates ?? [];

    this.root.dataset.visible = "true";
    this.cardEl.dataset.phase = state.phase || "sync";
    this.cardEl.dataset.layout = effectiveLayout;

    this.updateScopedCss(state);
    this.renderHeader(state);
    this.renderWidgetSlot(
      this.slotHeaderEl,
      (state.widgets ?? []).filter((w) => w.slot === "header"),
      "header"
    );
    this.renderCandidates(state);
    this.renderAsideAndPreviews(state);
    this.renderWidgetSlot(
      this.slotFooterEl,
      (state.widgets ?? []).filter((w) => w.slot === "footer"),
      "footer"
    );

    const hasAside = this.asideEl.childElementCount > 0;
    this.bodyEl.dataset.stackAside =
      hasAside && effectiveLayout === "horizontal" ? "true" : "false";
    this.candidatesWrapEl.style.display =
      candidates.length === 0 && hasAside ? "none" : "";

    this.onAfterRender?.(state);
  }

  private updateScopedCss(state: RenderState): void {
    const rules: string[] = [];
    const seen = new Set<string>();
    for (const w of state.widgets ?? []) {
      if (w.css && !seen.has(w.css)) {
        seen.add(w.css);
        rules.push(this.sanitizeScopedCss(w.css));
      }
    }
    for (const c of state.candidates ?? []) {
      if (c.rich?.css && !seen.has(c.rich.css)) {
        seen.add(c.rich.css);
        rules.push(this.sanitizeScopedCss(c.rich.css));
      }
    }
    const merged = rules.join("\n");
    if (merged !== this.lastScopedCss) {
      this.lastScopedCss = merged;
      this.scopedStyleEl.textContent = merged;
    }
  }

  private renderHeader(state: RenderState): void {
    // 1. Segmented preedit + cursor caret
    this.preeditEl.replaceChildren();
    const displayPreedit = state.preedit || state.rawInput || "";

    if (displayPreedit.startsWith("/")) {
      const spaceIdx = displayPreedit.indexOf(" ");
      const cmdPart = spaceIdx === -1 ? displayPreedit : displayPreedit.slice(0, spaceIdx);
      const argPart = spaceIdx === -1 ? "" : displayPreedit.slice(spaceIdx + 1);

      const cmdSpan = document.createElement("span");
      cmdSpan.className = "nx-syl nx-syl-cmd";
      cmdSpan.textContent = cmdPart;
      this.preeditEl.appendChild(cmdSpan);

      if (spaceIdx !== -1) {
        const sp = document.createElement("span");
        sp.className = "nx-syl-sep";
        sp.textContent = " ";
        this.preeditEl.appendChild(sp);
      }

      if (argPart) {
        const argSpan = document.createElement("span");
        argSpan.className = "nx-syl";
        argSpan.textContent = argPart;
        this.preeditEl.appendChild(argSpan);
      }
    } else if (displayPreedit.length > 0) {
      const tokens = displayPreedit.split(/('|\s+)/);
      for (const tok of tokens) {
        if (!tok) continue;
        if (tok === "'") {
          const sep = document.createElement("span");
          sep.className = "nx-syl-sep";
          sep.textContent = "'";
          this.preeditEl.appendChild(sep);
        } else if (/^\s+$/.test(tok)) {
          const sp = document.createElement("span");
          sp.className = "nx-syl-sep";
          sp.textContent = " ";
          this.preeditEl.appendChild(sp);
        } else {
          const syl = document.createElement("span");
          syl.className = "nx-syl";
          syl.textContent = tok;
          this.preeditEl.appendChild(syl);
        }
      }
    } else if (state.auxUp) {
      const aux = document.createElement("span");
      aux.className = "nx-syl";
      aux.textContent = state.auxUp;
      this.preeditEl.appendChild(aux);
    }

    const caret = document.createElement("span");
    caret.className = "nx-caret";
    caret.setAttribute("aria-hidden", "true");
    this.preeditEl.appendChild(caret);

    // 2. Compact meta bar + pager (only when totalPages > 1)
    this.metaBarEl.replaceChildren();

    if (state.subMode === "En") {
      const subPill = document.createElement("span");
      subPill.className = "nx-pill nx-pill-submode";
      subPill.textContent = "En";
      this.metaBarEl.appendChild(subPill);
    }

    const schemaLabel = formatSchemaLabel(state);
    if (schemaLabel) {
      const schemaPill = document.createElement("span");
      schemaPill.className = "nx-pill nx-pill-schema";
      schemaPill.textContent = schemaLabel;
      this.metaBarEl.appendChild(schemaPill);
    }

    if (state.phase === "async_done") {
      const aiDot = document.createElement("span");
      aiDot.className = "nx-ai-dot";
      aiDot.textContent = "✦";
      aiDot.title =
        typeof state.latencyMs === "number" && Number.isFinite(state.latencyMs)
          ? `AI ${Math.round(state.latencyMs)}ms`
          : "AI";
      this.metaBarEl.appendChild(aiDot);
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
      this.metaBarEl.appendChild(pager);
    }
  }

  private renderWidgetSlot(
    container: HTMLDivElement,
    widgets: PanelWidget[],
    kind: "header" | "footer"
  ): void {
    const sig = JSON.stringify(widgets.map((w) => [w.id, w.html]));
    const lastSig = kind === "header" ? this.lastSlotHeaderSig : this.lastSlotFooterSig;
    if (sig === lastSig && container.childElementCount === widgets.length) return;

    if (kind === "header") {
      this.lastSlotHeaderSig = sig;
    } else {
      this.lastSlotFooterSig = sig;
    }

    container.replaceChildren();
    for (const w of widgets) {
      const box = document.createElement("div");
      box.className = "nx-widget-box";
      box.dataset.widgetId = String(w.id ?? "");
      box.replaceChildren(this.sanitizeHtmlFragment(w.html));
      container.appendChild(box);
    }
  }

  private renderCandidates(state: RenderState): void {
    const layout = state.layout || "horizontal";
    this.candidatesEl.dataset.layout = layout;
    this.candidatesEl.replaceChildren();

    const list = state.candidates ?? [];
    if (layout === "grid") {
      for (let i = 0; i < list.length; i++) {
        this.candidatesEl.appendChild(
          this.buildGridTile(list[i], i, i === state.cursorInPage)
        );
      }
      return;
    }

    for (let i = 0; i < list.length; i++) {
      this.candidatesEl.appendChild(
        this.buildListCandidate(list[i], i, i === state.cursorInPage, layout)
      );
    }
  }

  private buildListCandidate(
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

    // Inline rich attachment before or alongside text (e.g. /color swatch)
    if (shouldShowInline(cand.rich, layout) && cand.rich) {
      const rich = cand.rich;
      if (rich.colorHex) {
        const swatch = document.createElement("span");
        swatch.className = "nx-inline-swatch";
        swatch.style.backgroundColor = rich.colorHex;
        main.appendChild(swatch);
      }
      if (rich.imageUrl && rich.placement !== "preview") {
        const safeSrc = this.resolveUrl(rich.imageUrl, true);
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
        inlineHtml.replaceChildren(this.sanitizeHtmlFragment(rich.html));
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

  private buildGridTile(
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

    const imgUrl = cand.rich?.imageUrl ? this.resolveUrl(cand.rich.imageUrl, true) : "";
    if (imgUrl) {
      let img = this.gridImgCache.get(imgUrl);
      if (!img || img.isConnected) {
        img = document.createElement("img");
        img.className = "nx-grid-img";
        img.src = imgUrl;
        this.gridImgCache.set(imgUrl, img);
        if (this.gridImgCache.size > 64) {
          const oldest = this.gridImgCache.keys().next().value;
          if (oldest) this.gridImgCache.delete(oldest);
        }
      }
      img.alt = String(cand.rich?.imageAlt || cand.displayText || cand.text || "");
      media.appendChild(img);
    } else if (cand.rich?.html) {
      media.replaceChildren(this.sanitizeHtmlFragment(cand.rich.html));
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

  private buildBadge(badge: CandidateBadge): HTMLSpanElement {
    const el = document.createElement("span");
    el.className = "nx-badge";
    el.dataset.tone = badge.tone || "muted";
    el.textContent = badge.text;
    return el;
  }

  private renderAsideAndPreviews(state: RenderState): void {
    const asideWidgets = (state.widgets ?? []).filter((w) => w.slot === "aside");
    const previewAttachments: Array<{ key: string; rich: RichAttachment; cand: RichCandidate }> =
      [];
    const seenIdx = new Set<number>();

    const candidates = state.candidates ?? [];

    // 1. Pinned preview attachments across current page
    for (let i = 0; i < candidates.length; i++) {
      const c = candidates[i];
      if (c.rich?.pinned && shouldShowPreview(c.rich, state.layout)) {
        seenIdx.add(i);
        previewAttachments.push({ key: `pin-${c.id || i}`, rich: c.rich, cand: c });
      }
    }

    // 2. Highlighted candidate preview attachment
    const activeIdx = state.cursorInPage;
    if (
      activeIdx >= 0 &&
      activeIdx < candidates.length &&
      !seenIdx.has(activeIdx)
    ) {
      const activeCand = candidates[activeIdx];
      if (activeCand.rich && shouldShowPreview(activeCand.rich, state.layout)) {
        previewAttachments.push({
          key: `cur-${activeCand.id || activeIdx}`,
          rich: activeCand.rich,
          cand: activeCand,
        });
      }
    }

    const sig = JSON.stringify({
      w: asideWidgets.map((w) => [w.id, w.html]),
      p: previewAttachments.map((p) => {
        const r = p.rich;
        return [
          p.key,
          r.kind,
          r.title ?? "",
          r.subtitle ?? "",
          r.imageUrl ?? "",
          r.imageAlt ?? "",
          r.width ?? 0,
          r.height ?? 0,
          r.colorHex ?? "",
          r.html ?? "",
          r.footer ?? "",
        ];
      }),
    });
    if (
      sig === this.lastAsideSig &&
      this.asideEl.childElementCount === asideWidgets.length + previewAttachments.length
    ) {
      return;
    }
    this.lastAsideSig = sig;

    this.asideEl.replaceChildren();

    for (const w of asideWidgets) {
      const box = document.createElement("div");
      box.className = "nx-widget-box";
      box.dataset.widgetId = String(w.id ?? "");
      box.replaceChildren(this.sanitizeHtmlFragment(w.html));
      this.asideEl.appendChild(box);
    }

    for (const { rich, cand } of previewAttachments) {
      this.asideEl.appendChild(this.buildRichCard(rich, cand));
    }
  }

  private buildRichCard(rich: RichAttachment, cand: RichCandidate): HTMLDivElement {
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
      const safeSrc = this.resolveUrl(rich.imageUrl, true);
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
      htmlBox.replaceChildren(this.sanitizeHtmlFragment(rich.html));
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
}
