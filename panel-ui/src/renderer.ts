import type {
  CandidateBadge,
  PanelWidget,
  RenderState,
  RichAttachment,
  RichCandidate,
} from "@nexime/sdk";
import {
  ALLOWED_ATTRIBUTES,
  ALLOWED_HTML_AND_SVG_TAGS,
  BLOCKED_HTML_TAGS,
  buildBadgeView,
  buildGridTileView,
  buildListCandidateView,
  buildRichCardView,
  computePanelMaxWidth,
  escapeHtml,
  estimateHorizontalCandidatesWidth,
  HORIZONTAL_COMFORT_MAX_W,
  isSafeSvgDataUri,
  renderHeaderView,
  shouldShowPreview,
  SVG_DEF_ID_TAGS,
  type ViewBuilderContext,
} from "./renderer_views";

export { computePanelMaxWidth, escapeHtml, estimateHorizontalCandidatesWidth };

export type PanelClientEvent =
  | { type: "select_on_page"; ic: string; index: number; asyncId?: string }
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
  private asyncRowEl: HTMLDivElement;
  private asyncLabelEl: HTMLSpanElement | null = null;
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
    this.asyncRowEl = document.createElement("div");
    this.asyncRowEl.className = "nx-async-row";
    this.candidatesWrapEl.appendChild(this.asyncRowEl);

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

  private viewCtx(): ViewBuilderContext {
    return {
      resolveUrl: (url, allowImageData) => this.resolveUrl(url, allowImageData),
      sanitizeHtmlFragment: (html) => this.sanitizeHtmlFragment(html),
      gridImgCache: this.gridImgCache,
    };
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
          if (attrName === "data-nexime-index" || attrName === "data-nexime-page") {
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
            asyncId: candEl.dataset.neximeAsyncId,
          });
        }
        return true;
      }

      return false;
    };

    this.root.addEventListener("mousedown", (e: MouseEvent) => {
      e.preventDefault();
      if (e.button !== 0) return;
      if (dispatchPointerTarget(e)) {
        lastMouseDownHandledAt = performance.now();
      }
    });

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
    const maxW = computePanelMaxWidth(screenW);
    this.root.style.setProperty("--nx-max-w", `${maxW}px`);

    if (!state.visible) {
      this.root.dataset.visible = "false";
      this.onAfterRender?.(state);
      return;
    }

    const requestedLayout = state.layout || "horizontal";
    let effectiveLayout: RenderState["layout"] = requestedLayout;
    const candidates = state.candidates ?? [];

    this.root.dataset.visible = "true";
    this.cardEl.dataset.phase = state.phase || "sync";
    this.cardEl.dataset.layout = effectiveLayout;

    this.updateScopedCss(state);
    renderHeaderView(this.preeditEl, this.metaBarEl, state);
    this.renderWidgetSlot(
      this.slotHeaderEl,
      (state.widgets ?? []).filter((w) => w.slot === "header"),
      "header"
    );
    this.renderCandidates(state, effectiveLayout);
    this.renderAsyncCandidates(state);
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
      candidates.length === 0 && !state.reserveAsyncRow && !state.asyncCandidates?.length && hasAside ? "none" : "";

    if (
      requestedLayout === "horizontal" &&
      this.shouldAutoSwitchToVertical(candidates, maxW, scale)
    ) {
      effectiveLayout = "vertical";
      this.cardEl.dataset.layout = "vertical";
      this.candidatesEl.dataset.layout = "vertical";
      this.bodyEl.dataset.stackAside = "false";
    }

    if (
      hasAside &&
      this.bodyEl.dataset.stackAside === "false" &&
      this.bodyEl.clientWidth > 0 &&
      this.bodyEl.scrollWidth > this.bodyEl.clientWidth + 1
    ) {
      this.bodyEl.dataset.stackAside = "true";
    }

    this.onAfterRender?.(state);
  }

  private shouldAutoSwitchToVertical(
    candidates: readonly RichCandidate[],
    maxW: number,
    scale: number
  ): boolean {
    if (candidates.length <= 1) {
      return false;
    }

    const horizontalBudget = Math.min(maxW, HORIZONTAL_COMFORT_MAX_W);

    const candScrollW = this.candidatesEl.scrollWidth;
    const candClientW = this.candidatesEl.clientWidth;
    const cardScrollW = this.cardEl.scrollWidth;
    const cardClientW = this.cardEl.clientWidth;

    if (candScrollW > 0 || candClientW > 0) {
      if (candClientW > 0 && candScrollW > candClientW + 1) {
        return true;
      }
      if (cardClientW > 0 && cardScrollW > cardClientW + 1) {
        return true;
      }
      const visualRowW = candScrollW * scale + 10 * scale + 6;
      if (visualRowW > horizontalBudget) {
        return true;
      }
      const texts = this.candidatesEl.querySelectorAll<HTMLElement>(".nx-cand-text");
      for (const el of texts) {
        if (el.clientWidth > 0 && el.scrollWidth > el.clientWidth + 1) {
          return true;
        }
      }
      return false;
    }

    return estimateHorizontalCandidatesWidth(candidates, scale) > horizontalBudget;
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

  private renderCandidates(
    state: RenderState,
    layout: RenderState["layout"] = state.layout || "horizontal"
  ): void {
    this.candidatesEl.dataset.layout = layout;
    this.candidatesEl.replaceChildren();

    const list = state.candidates ?? [];
    const vCtx = this.viewCtx();
    const primaryCursor = (state.asyncCursor ?? -1) < 0 ? state.cursorInPage : -1;
    if (layout === "grid") {
      for (let i = 0; i < list.length; i++) {
        this.candidatesEl.appendChild(
          buildGridTileView(vCtx, list[i], i, i === primaryCursor)
        );
      }
      return;
    }

    for (let i = 0; i < list.length; i++) {
      this.candidatesEl.appendChild(
        buildListCandidateView(vCtx, list[i], i, i === primaryCursor, layout)
      );
    }
  }

  public setAsyncRowAbove(above: boolean): void {
    const side = above ? "above" : "below";
    if (this.asyncRowEl.dataset.side !== side) {
      this.asyncRowEl.dataset.side = side;
      if (above) this.candidatesWrapEl.prepend(this.asyncRowEl);
      else this.candidatesWrapEl.append(this.asyncRowEl);
    }
    this.updateAsyncLabel();
  }

  private updateAsyncLabel(): void {
    const state = this.currentState;
    if (!state || !this.asyncLabelEl) return;
    const above = this.asyncRowEl.dataset.side === "above";
    const focused = (state.asyncCursor ?? -1) >= 0;
    this.asyncLabelEl.textContent = state.asyncCandidates?.length
      ? (above !== focused ? "异步 ↑" : "异步 ↓")
      : "…";
  }

  private renderAsyncCandidates(state: RenderState): void {
    const candidates = state.asyncCandidates ?? [];
    const cursor = state.asyncCursor ?? -1;
    this.asyncRowEl.replaceChildren();
    this.asyncLabelEl = null;
    this.asyncRowEl.hidden = !state.reserveAsyncRow && candidates.length === 0;
    if (this.asyncRowEl.hidden) return;
    const label = document.createElement("span");
    label.className = "nx-async-label";
    this.asyncLabelEl = label;
    this.updateAsyncLabel();
    if (candidates.length === 0) {
      label.setAttribute("aria-hidden", "true");
      this.asyncRowEl.append(label);
      return;
    }
    const list = document.createElement("div");
    list.className = "nx-candidates";
    list.dataset.layout = "horizontal";
    const vCtx = this.viewCtx();
    for (const [index, candidate] of candidates.entries()) {
      const button = buildListCandidateView(vCtx, candidate, index, index === state.asyncCursor, "horizontal");
      button.dataset.neximeAsyncId = candidate.id;
      list.appendChild(button);
    }
    this.asyncRowEl.append(label, list);
    if (cursor >= 0) {
      const active = list.children[cursor];
      if (active instanceof HTMLElement) {
        list.scrollLeft = Math.max(0, active.offsetLeft + active.offsetWidth - list.clientWidth);
      }
    }
  }

  private buildBadge(badge: CandidateBadge): HTMLSpanElement {
    return buildBadgeView(badge);
  }

  private renderAsideAndPreviews(state: RenderState): void {
    const asideWidgets = (state.widgets ?? []).filter((w) => w.slot === "aside");
    const previewAttachments: Array<{ key: string; rich: RichAttachment; cand: RichCandidate }> =
      [];
    const seenIdx = new Set<number>();

    const candidates = state.candidates ?? [];

    for (let i = 0; i < candidates.length; i++) {
      const c = candidates[i];
      if (c.rich?.pinned && shouldShowPreview(c.rich, state.layout)) {
        seenIdx.add(i);
        previewAttachments.push({ key: `pin-${c.id || i}`, rich: c.rich, cand: c });
      }
    }

    const activeIdx = state.asyncCursor >= 0 ? -1 : state.cursorInPage;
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

    for (const [i, candidate] of (state.asyncCandidates ?? []).entries()) {
      if (candidate.rich && (candidate.rich.pinned || i === state.asyncCursor) &&
        shouldShowPreview(candidate.rich, state.layout)) {
        previewAttachments.push({ key: `async-${candidate.id}`, rich: candidate.rich, cand: candidate });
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

    const vCtx = this.viewCtx();
    for (const { rich, cand } of previewAttachments) {
      this.asideEl.appendChild(buildRichCardView(vCtx, rich, cand));
    }
  }
}
