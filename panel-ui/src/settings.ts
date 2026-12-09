import type { LayoutMode, PluginSettingValue } from "@nexime/sdk";
import {
  CrossPlatformSettingsClient,
  DEFAULT_SCHEMAS,
  PORTABLE_PLUGIN_STARTER_JS,
  type CloudPinyinProvider,
  type CoreSettingsState,
  type PluginItemState,
} from "./settings_bridge";
import {
  esc,
  platformLabel,
  renderGeneralSectionHtml,
  renderPluginCardHtml,
  TYPESCRIPT_SDK_TEMPLATE,
} from "./settings_views";

class NeximeSettingsApp {
  private client = new CrossPlatformSettingsClient();
  private root: HTMLElement;
  private activeTab: "general" | "plugins" | "install" = "general";
  private pluginFilter: "all" | "enabled" | "user" | "builtin" = "all";
  private searchQuery = "";
  private openPluginId: string | null = null;
  private drafts = new Map<string, Record<string, PluginSettingValue>>();
  private themeMode: "auto" | "light" | "dark" = "auto";
  private toastTimer: ReturnType<typeof setTimeout> | null = null;

  private coreState: CoreSettingsState = {
    platform: "linux",
    schemaId: "microsoft",
    schemas: DEFAULT_SCHEMAS,
    typoTolerant: true,
    outputScript: "simplified",
    pageSize: 6,
    layout: "horizontal",
    uiScale: 1.0,
  };
  private plugins: PluginItemState[] = [];
  private offlineError: string | null = null;

  private editorFileName = "quick_memo.nexplugin.js";
  private editorCode = PORTABLE_PLUGIN_STARTER_JS;

  constructor(root: HTMLElement) {
    this.root = root;
    this.parseInitialHash();
  }

  private parseInitialHash(): void {
    const hash = window.location.hash || "";
    if (hash.startsWith("#plugin-")) {
      this.activeTab = "plugins";
      this.openPluginId = decodeURIComponent(hash.slice("#plugin-".length));
    } else if (hash === "#plugins") {
      this.activeTab = "plugins";
    } else if (hash === "#install") {
      this.activeTab = "install";
    }
  }

  async init(): Promise<void> {
    this.renderShell();
    await this.refreshAll();
  }

  private showToast(msg: string): void {
    const el = document.getElementById("nx-toast");
    if (!el) return;
    el.textContent = msg;
    el.classList.add("visible");
    if (this.toastTimer) clearTimeout(this.toastTimer);
    this.toastTimer = setTimeout(() => el.classList.remove("visible"), 2200);
  }

  private toggleTheme(): void {
    const order: Array<"auto" | "light" | "dark"> = ["auto", "light", "dark"];
    this.themeMode = order[(order.indexOf(this.themeMode) + 1) % order.length];
    if (this.themeMode === "auto") {
      document.documentElement.removeAttribute("data-theme");
    } else {
      document.documentElement.setAttribute("data-theme", this.themeMode);
    }
    const btn = document.getElementById("nx-theme-btn");
    if (btn) {
      btn.textContent =
        this.themeMode === "auto"
          ? "主题: 自动"
          : this.themeMode === "dark"
            ? "主题: 深色"
            : "主题: 浅色";
    }
  }

  async refreshAll(): Promise<void> {
    try {
      const [core, plg] = await Promise.all([
        this.client.getCoreSettings(),
        this.client.getPlugins(),
      ]);
      this.coreState = core;
      this.plugins = plg.plugins;
      this.offlineError = null;
      for (const p of this.plugins) {
        if (!this.drafts.has(p.id)) {
          this.drafts.set(p.id, { ...p.settingsValues });
        }
      }
    } catch (err) {
      this.offlineError = err instanceof Error ? err.message : String(err);
    }
    this.updateHeaderBadges();
    this.renderGeneralSection();
    this.renderPluginsSection();
  }

  private renderShell(): void {
    this.root.innerHTML = `
      <div class="nx-shell">
        <header class="nx-topbar">
          <div class="nx-topbar-row">
            <div class="nx-brand">
              <div class="nx-logo">N</div>
              <div>
                <h1 class="nx-title">Nexime 设置与跨端插件中心</h1>
                <p class="nx-subtitle">一次编写插件 · Linux / Windows / Android 共享配置窗口</p>
              </div>
            </div>
            <div class="nx-header-badges" id="nx-header-badges"></div>
          </div>
          <nav class="nx-tabs" role="tablist">
            <button type="button" class="nx-tab-btn ${this.activeTab === "general" ? "active" : ""}" data-tab="general">通用输入设置</button>
            <button type="button" class="nx-tab-btn ${this.activeTab === "plugins" ? "active" : ""}" data-tab="plugins">插件中心与配置</button>
            <button type="button" class="nx-tab-btn ${this.activeTab === "install" ? "active" : ""}" data-tab="install">安装 / 跨端模板</button>
          </nav>
        </header>

        <div id="nx-offline-banner"></div>

        <section id="nx-sec-general" class="nx-section ${this.activeTab === "general" ? "active" : ""}"></section>
        <section id="nx-sec-plugins" class="nx-section ${this.activeTab === "plugins" ? "active" : ""}"></section>
        <section id="nx-sec-install" class="nx-section ${this.activeTab === "install" ? "active" : ""}"></section>
      </div>
      <div id="nx-toast" class="nx-toast"></div>
    `;

    this.root.querySelectorAll<HTMLButtonElement>("[data-tab]").forEach((btn) => {
      btn.addEventListener("click", () => {
        const nextTab = btn.dataset.tab as "general" | "plugins" | "install";
        this.switchTab(nextTab);
      });
    });

    this.renderInstallSection();
  }

  private switchTab(tab: "general" | "plugins" | "install"): void {
    this.activeTab = tab;
    this.root.querySelectorAll<HTMLButtonElement>("[data-tab]").forEach((b) => {
      b.classList.toggle("active", b.dataset.tab === tab);
    });
    document.getElementById("nx-sec-general")?.classList.toggle("active", tab === "general");
    document.getElementById("nx-sec-plugins")?.classList.toggle("active", tab === "plugins");
    document.getElementById("nx-sec-install")?.classList.toggle("active", tab === "install");
  }

  private updateHeaderBadges(): void {
    const badgesEl = document.getElementById("nx-header-badges");
    const bannerEl = document.getElementById("nx-offline-banner");
    if (badgesEl) {
      const enabledCount = this.plugins.filter((p) => p.enabled).length;
      const bridgeLabel = this.client.isNativeBridge() ? "Native Bridge" : "HTTP API";
      badgesEl.innerHTML = `
        <span class="nx-badge">${esc(platformLabel(this.coreState.platform))} · ${bridgeLabel}</span>
        <span class="nx-badge success">${enabledCount}/${this.plugins.length} 插件已启用</span>
        <button type="button" id="nx-theme-btn" class="nx-btn" style="padding:4px 10px;font-size:12px;">主题: 自动</button>
      `;
      document.getElementById("nx-theme-btn")?.addEventListener("click", () => this.toggleTheme());
    }
    if (bannerEl) {
      bannerEl.innerHTML = this.offlineError
        ? `<div class="nx-card" style="border-color:var(--nx-danger);background:var(--nx-danger-soft);">
             <div style="font-weight:700;color:var(--nx-danger);">未连接到守护进程 / Native Bridge</div>
             <div style="font-size:12.5px;margin-top:4px;">${esc(this.offlineError)}</div>
           </div>`
        : "";
    }
  }

  private renderGeneralSection(): void {
    const sec = document.getElementById("nx-sec-general");
    if (!sec) return;
    sec.innerHTML = renderGeneralSectionHtml(this.coreState);

    sec.querySelectorAll<HTMLButtonElement>("[data-schema-id]").forEach((btn) => {
      btn.addEventListener("click", async () => {
        const schemaId = btn.dataset.schemaId;
        if (!schemaId) return;
        await this.applyCorePatch({ schemaId }, `已切换方案: ${schemaId}`);
      });
    });

    document.getElementById("nx-core-typo")?.addEventListener("change", async (e) => {
      const typoTolerant = (e.target as HTMLInputElement).checked;
      await this.applyCorePatch({ typoTolerant }, `纠错容错已${typoTolerant ? "开启" : "关闭"}`);
    });

    document.getElementById("nx-core-output-script")?.addEventListener("change", async (e) => {
      const val = (e.target as HTMLSelectElement).value;
      const outputScript = val === "traditional" ? "traditional" : "simplified";
      await this.applyCorePatch(
        { outputScript },
        `中文输出已切换为: ${outputScript === "traditional" ? "繁體中文" : "简体中文"}`
      );
    });

    document.getElementById("nx-core-layout")?.addEventListener("change", async (e) => {
      const layout = (e.target as HTMLSelectElement).value as LayoutMode;
      await this.applyCorePatch({ layout }, `候选布局已更新: ${layout}`);
    });
    document.getElementById("nx-cloud-pinyin")?.addEventListener("change", async (e) => {
      if (!this.coreState.cloudPinyin) return;
      const enabled = (e.target as HTMLInputElement).checked;
      await this.applyCorePatch({ cloudPinyin: { ...this.coreState.cloudPinyin, enabled } }, "已更新云拼音");
    });
    document.getElementById("nx-cloud-provider")?.addEventListener("change", async (e) => {
      if (!this.coreState.cloudPinyin) return;
      const provider = (e.target as HTMLSelectElement).value as CloudPinyinProvider;
      await this.applyCorePatch({ cloudPinyin: { ...this.coreState.cloudPinyin, provider } }, "已更新云拼音供应商");
    });

    document.getElementById("nx-qwen-device")?.addEventListener("change", async (event) => {
      const qwenDevice = (event.currentTarget as HTMLSelectElement).value === "gpu" ? "gpu" : "cpu";
      await this.applyCorePatch({ qwenDevice }, "已更新 AI 推理设备");
    });

    const pageSizeEl = document.getElementById("nx-core-pagesize") as HTMLInputElement | null;
    pageSizeEl?.addEventListener("input", () => {
      const lbl = document.getElementById("nx-pagesize-val");
      if (lbl) lbl.textContent = pageSizeEl.value;
    });
    pageSizeEl?.addEventListener("change", async () => {
      await this.applyCorePatch({ pageSize: Number(pageSizeEl.value) }, "已更新每页候选数");
    });

    const scaleEl = document.getElementById("nx-core-uiscale") as HTMLInputElement | null;
    scaleEl?.addEventListener("input", () => {
      const lbl = document.getElementById("nx-uiscale-val");
      if (lbl) lbl.textContent = `${Math.round(Number(scaleEl.value) * 100)}%`;
    });
    scaleEl?.addEventListener("change", async () => {
      await this.applyCorePatch({ uiScale: Number(scaleEl.value) }, "已更新界面缩放");
    });
  }

  private async applyCorePatch(
    patch: Partial<CoreSettingsState>,
    successMsg: string
  ): Promise<void> {
    try {
      this.coreState = await this.client.saveCoreSettings(patch);
      this.renderGeneralSection();
      this.updateHeaderBadges();
      this.showToast(successMsg);
    } catch (err) {
      this.showToast(`保存失败: ${err instanceof Error ? err.message : String(err)}`);
    }
  }

  private renderPluginsSection(): void {
    const sec = document.getElementById("nx-sec-plugins");
    if (!sec) return;

    const q = this.searchQuery.trim().toLowerCase();
    const filtered = this.plugins.filter((p) => {
      if (this.pluginFilter === "enabled" && !p.enabled) return false;
      if (this.pluginFilter === "user" && p.origin !== "user") return false;
      if (this.pluginFilter === "builtin" && p.origin !== "builtin") return false;
      if (!q) return true;
      return (
        p.id.toLowerCase().includes(q) ||
        p.name.toLowerCase().includes(q) ||
        p.description.toLowerCase().includes(q) ||
        p.triggers.some((t) => t.toLowerCase().includes(q))
      );
    });

    const cardsHtml =
      filtered.length === 0
        ? `<div class="nx-card"><p class="nx-card-desc" style="margin:0;">没有匹配的插件。</p></div>`
        : filtered
            .map((p) => {
              const draft = this.drafts.get(p.id) ?? { ...p.settingsValues };
              this.drafts.set(p.id, draft);
              return renderPluginCardHtml(p, this.openPluginId === p.id, draft);
            })
            .join("");

    sec.innerHTML = `
      <div class="nx-toolbar">
        <div style="display:flex;gap:6px;flex-wrap:wrap;">
          <button type="button" class="nx-btn ${this.pluginFilter === "all" ? "primary" : ""}" data-pfilter="all">全部 (${this.plugins.length})</button>
          <button type="button" class="nx-btn ${this.pluginFilter === "enabled" ? "primary" : ""}" data-pfilter="enabled">已启用</button>
          <button type="button" class="nx-btn ${this.pluginFilter === "user" ? "primary" : ""}" data-pfilter="user">跨端用户插件</button>
          <button type="button" class="nx-btn ${this.pluginFilter === "builtin" ? "primary" : ""}" data-pfilter="builtin">内置核心</button>
        </div>
        <div style="display:flex;gap:8px;align-items:center;flex:1;justify-content:flex-end;min-width:200px;">
          <input type="search" id="nx-plugin-search" class="nx-input" style="max-width:240px;width:100%;" placeholder="搜索插件 / 触发指令…" value="${esc(this.searchQuery)}" />
          <button type="button" id="nx-refresh-plugins" class="nx-btn">刷新</button>
        </div>
      </div>
      <div id="nx-plugin-list">${cardsHtml}</div>
    `;

    sec.querySelectorAll<HTMLButtonElement>("[data-pfilter]").forEach((btn) => {
      btn.addEventListener("click", () => {
        this.pluginFilter = btn.dataset.pfilter as typeof this.pluginFilter;
        this.renderPluginsSection();
      });
    });

    const searchInput = document.getElementById("nx-plugin-search") as HTMLInputElement | null;
    searchInput?.addEventListener("input", () => {
      this.searchQuery = searchInput.value;
      const caret = searchInput.selectionStart ?? this.searchQuery.length;
      this.renderPluginsSection();
      const nextSearch = document.getElementById("nx-plugin-search") as HTMLInputElement | null;
      nextSearch?.focus();
      nextSearch?.setSelectionRange(caret, caret);
    });

    document.getElementById("nx-refresh-plugins")?.addEventListener("click", () => {
      void this.refreshAll().then(() => this.showToast("已同步最新插件状态"));
    });

    this.bindPluginCardEvents(sec);
    if (this.openPluginId) {
      const openPlugin = this.plugins.find((p) => p.id === this.openPluginId);
      if (openPlugin) {
        this.bindActivePluginSettingsApi(openPlugin);
      }
    }
  }

  private bindPluginCardEvents(container: HTMLElement): void {
    container.querySelectorAll<HTMLInputElement>("[data-toggle-plugin]").forEach((chk) => {
      chk.addEventListener("change", async () => {
        const id = chk.dataset.togglePlugin!;
        try {
          await this.client.setPluginEnabled(id, chk.checked);
          await this.refreshAll();
          this.showToast(`插件 ${id} 已${chk.checked ? "启用" : "停用"}`);
        } catch (err) {
          this.showToast(`操作失败: ${err instanceof Error ? err.message : String(err)}`);
        }
      });
    });

    container.querySelectorAll<HTMLButtonElement>("[data-open-settings]").forEach((btn) => {
      btn.addEventListener("click", () => {
        const id = btn.dataset.openSettings!;
        this.openPluginId = this.openPluginId === id ? null : id;
        this.renderPluginsSection();
      });
    });

    container.querySelectorAll<HTMLButtonElement>("[data-remove-plugin]").forEach((btn) => {
      btn.addEventListener("click", async () => {
        const id = btn.dataset.removePlugin!;
        try {
          await this.client.removePlugin(id);
          this.drafts.delete(id);
          if (this.openPluginId === id) this.openPluginId = null;
          await this.refreshAll();
          this.showToast(`已卸载用户插件: ${id}`);
        } catch (err) {
          this.showToast(`卸载失败: ${err instanceof Error ? err.message : String(err)}`);
        }
      });
    });

    container.querySelectorAll<HTMLElement>("[data-pfield-key]").forEach((el) => {
      const updateDraft = () => {
        const pid = el.dataset.pfieldPlugin!;
        const key = el.dataset.pfieldKey!;
        const ftype = el.dataset.pfieldType!;
        const draft = this.drafts.get(pid) ?? {};
        if (ftype === "boolean") {
          draft[key] = (el as HTMLInputElement).checked;
        } else if (ftype === "number") {
          draft[key] = Number((el as HTMLInputElement).value);
          const rng = container.querySelector<HTMLInputElement>(`[data-range-sync="${pid}:${key}"]`);
          if (rng) rng.value = String(draft[key]);
        } else {
          draft[key] = (el as HTMLInputElement | HTMLTextAreaElement | HTMLSelectElement).value;
          if (ftype === "color" && /^#[0-9a-fA-F]{6}$/.test(String(draft[key]))) {
            const cp = container.querySelector<HTMLInputElement>(`[data-color-picker="${pid}:${key}"]`);
            if (cp) cp.value = String(draft[key]);
          }
        }
        this.drafts.set(pid, draft);
      };
      el.addEventListener("input", updateDraft);
      el.addEventListener("change", updateDraft);
    });

    container.querySelectorAll<HTMLInputElement>("[data-range-sync]").forEach((rng) => {
      rng.addEventListener("input", () => {
        const [pid, key] = rng.dataset.rangeSync!.split(":");
        const numInput = container.querySelector<HTMLInputElement>(
          `[data-pfield-plugin="${pid}"][data-pfield-key="${key}"]`
        );
        if (numInput) {
          numInput.value = rng.value;
          numInput.dispatchEvent(new Event("input"));
        }
      });
    });

    container.querySelectorAll<HTMLInputElement>("[data-color-picker]").forEach((cp) => {
      cp.addEventListener("input", () => {
        const [pid, key] = cp.dataset.colorPicker!.split(":");
        const txtInput = container.querySelector<HTMLInputElement>(
          `[data-pfield-plugin="${pid}"][data-pfield-key="${key}"]`
        );
        if (txtInput) {
          txtInput.value = cp.value;
          txtInput.dispatchEvent(new Event("input"));
        }
      });
    });

    container.querySelectorAll<HTMLButtonElement>("[data-toggle-secret]").forEach((btn) => {
      btn.addEventListener("click", () => {
        const [pid, key] = btn.dataset.toggleSecret!.split(":");
        const inp = container.querySelector<HTMLInputElement>(
          `[data-pfield-plugin="${pid}"][data-pfield-key="${key}"]`
        );
        if (!inp) return;
        const hidden = inp.type === "password";
        inp.type = hidden ? "text" : "password";
        btn.textContent = hidden ? "隐藏" : "显示";
      });
    });

    container.querySelectorAll<HTMLButtonElement>("[data-reset-plugin]").forEach((btn) => {
      btn.addEventListener("click", () => {
        const pid = btn.dataset.resetPlugin!;
        const plugin = this.plugins.find((p) => p.id === pid);
        if (!plugin) return;
        const defaults: Record<string, PluginSettingValue> = {};
        for (const f of plugin.settingsSchema) {
          defaults[f.key] = f.default;
        }
        this.drafts.set(pid, defaults);
        this.renderPluginsSection();
        this.showToast("已恢复默认值，点击『保存插件设置』生效");
      });
    });

    container.querySelectorAll<HTMLButtonElement>("[data-save-plugin]").forEach((btn) => {
      btn.addEventListener("click", async () => {
        const pid = btn.dataset.savePlugin!;
        await this.persistPluginDraft(pid);
      });
    });
  }

  private async persistPluginDraft(pluginId: string): Promise<void> {
    const draft = this.drafts.get(pluginId) ?? {};
    try {
      const saved = await this.client.savePluginSettings(pluginId, draft);
      this.drafts.set(pluginId, { ...saved });
      await this.refreshAll();
      this.showToast(`已保存插件设置: ${pluginId}`);
    } catch (err) {
      this.showToast(`保存失败: ${err instanceof Error ? err.message : String(err)}`);
    }
  }

  private bindActivePluginSettingsApi(plugin: PluginItemState): void {
    const pid = plugin.id;
    const panelContainer = this.root.querySelector<HTMLElement>(`[data-custom-panel-for="${pid}"]`);
    if (panelContainer) {
      panelContainer.querySelectorAll<HTMLElement>("[data-setting-key]").forEach((el) => {
        const key = el.getAttribute("data-setting-key") || "";
        if (!key) return;
        const curVal = (this.drafts.get(pid) ?? plugin.settingsValues)[key];
        if (el instanceof HTMLInputElement && el.type === "checkbox") {
          el.checked = Boolean(curVal);
          el.addEventListener("change", () => window.NeximePluginSettingsApi?.set(key, el.checked));
        } else if (
          el instanceof HTMLInputElement ||
          el instanceof HTMLSelectElement ||
          el instanceof HTMLTextAreaElement
        ) {
          if (curVal !== undefined) el.value = String(curVal);
          el.addEventListener("input", () => {
            const v = el instanceof HTMLInputElement && el.type === "number" ? Number(el.value) : el.value;
            window.NeximePluginSettingsApi?.set(key, v);
          });
        }
      });
    }

    window.NeximePluginSettingsApi = {
      pluginId: pid,
      get: (key: string) => (this.drafts.get(pid) ?? {})[key],
      set: (key: string, value: PluginSettingValue) => {
        const draft = this.drafts.get(pid) ?? {};
        draft[key] = value;
        this.drafts.set(pid, draft);
        const inputEl = this.root.querySelector<HTMLInputElement>(
          `[data-pfield-plugin="${pid}"][data-pfield-key="${key}"]`
        );
        if (inputEl) {
          if (inputEl.type === "checkbox") inputEl.checked = Boolean(value);
          else inputEl.value = String(value);
        }
        const cp = this.root.querySelector<HTMLInputElement>(`[data-color-picker="${pid}:${key}"]`);
        if (cp && typeof value === "string" && /^#[0-9a-fA-F]{6}$/.test(value)) {
          cp.value = value;
        }
      },
      getAll: () => ({ ...(this.drafts.get(pid) ?? {}) }),
      save: async () => {
        await this.persistPluginDraft(pid);
      },
    };
  }

  private renderInstallSection(): void {
    const sec = document.getElementById("nx-sec-install");
    if (!sec) return;

    sec.innerHTML = `
      <div class="nx-card">
        <h2 class="nx-card-title">安装与在线编写跨平台插件 (Portable .nexplugin.js)</h2>
        <p class="nx-card-desc">
          上传或直接编写零外部依赖的 <code>.nexplugin.js</code> 插件脚本，无需重编译即可在
          <strong>Linux Desktop</strong>、<strong>Windows Desktop</strong> 与 <strong>Android QuickJS</strong> 热加载运行，并在『插件中心』自动生成设置界面！
        </p>

        <div class="nx-toolbar" style="margin-bottom:10px;">
          <div style="display:flex;gap:8px;align-items:center;flex-wrap:wrap;flex:1;">
            <input type="text" id="nx-install-filename" class="nx-input" style="width:240px;" value="${esc(this.editorFileName)}" placeholder="my_plugin.nexplugin.js" />
            <label class="nx-btn" style="cursor:pointer;">
              选择本地文件 (.js / .ts)
              <input type="file" id="nx-install-file" accept=".js,.mjs,.ts" style="display:none;" />
            </label>
          </div>
          <div style="display:flex;gap:6px;flex-wrap:wrap;">
            <button type="button" id="nx-tpl-portable" class="nx-btn">便携三端模板 (.nexplugin.js)</button>
            <button type="button" id="nx-tpl-ts" class="nx-btn">TS SDK 模板 (.ts)</button>
          </div>
        </div>

        <textarea id="nx-install-code" class="nx-textarea nx-code-editor" spellcheck="false"></textarea>

        <div style="display:flex;justify-content:space-between;align-items:center;flex-wrap:wrap;gap:10px;margin-top:12px;">
          <span class="nx-setting-hint">CLI 打包命令: <code>bun run cli plugin bundle my_plugin.ts -o my_plugin.nexplugin.js</code></span>
          <button type="button" id="nx-install-submit" class="nx-btn primary">安装并热加载 (Install & Hot-Reload)</button>
        </div>
      </div>
    `;

    const fileInput = document.getElementById("nx-install-file") as HTMLInputElement | null;
    const nameInput = document.getElementById("nx-install-filename") as HTMLInputElement | null;
    const codeArea = document.getElementById("nx-install-code") as HTMLTextAreaElement | null;
    if (codeArea) {
      codeArea.value = this.editorCode;
      codeArea.addEventListener("input", () => {
        this.editorCode = codeArea.value;
      });
    }
    nameInput?.addEventListener("input", () => {
      this.editorFileName = nameInput.value;
    });

    fileInput?.addEventListener("change", async () => {
      const f = fileInput.files?.[0];
      if (!f) return;
      const text = await f.text();
      this.editorFileName = f.name;
      this.editorCode = text;
      if (nameInput) nameInput.value = f.name;
      if (codeArea) codeArea.value = text;
      this.showToast(`已载入文件: ${f.name}`);
    });

    document.getElementById("nx-tpl-portable")?.addEventListener("click", () => {
      this.editorFileName = "quick_memo.nexplugin.js";
      this.editorCode = PORTABLE_PLUGIN_STARTER_JS;
      if (nameInput) nameInput.value = this.editorFileName;
      if (codeArea) codeArea.value = this.editorCode;
    });

    document.getElementById("nx-tpl-ts")?.addEventListener("click", () => {
      this.editorFileName = "quick_memo_ts.ts";
      this.editorCode = TYPESCRIPT_SDK_TEMPLATE;
      if (nameInput) nameInput.value = this.editorFileName;
      if (codeArea) codeArea.value = this.editorCode;
    });

    document.getElementById("nx-install-submit")?.addEventListener("click", async () => {
      const fname = (nameInput?.value || this.editorFileName).trim();
      const code = codeArea?.value || this.editorCode;
      try {
        const installed = await this.client.installPlugin(fname, code);
        await this.refreshAll();
        if (installed?.id) {
          this.openPluginId = installed.id;
        }
        this.switchTab("plugins");
        this.renderPluginsSection();
        this.showToast(`安装并热加载成功: ${installed?.name || fname}`);
      } catch (err) {
        this.showToast(`安装失败: ${err instanceof Error ? err.message : String(err)}`);
      }
    });
  }
}

const appRoot = document.getElementById("settings-app") ?? document.body;
const app = new NeximeSettingsApp(appRoot);
void app.init();
