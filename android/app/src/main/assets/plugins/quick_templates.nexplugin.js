// @nexime/sdk Cross-Platform Portable Plugin Bundle (Linux / Windows / Android)
(function () {
  const register =
    (typeof NeximeSdk !== "undefined" && NeximeSdk && NeximeSdk.definePlugin) ||
    (typeof definePlugin === "function" ? definePlugin : null) ||
    (typeof __neximeRegisterPlugin === "function" ? __neximeRegisterPlugin : null);
  if (typeof register !== "function") return;

  const STYLE_WRAPPERS = {
    plain: (s) => s,
    dash: (s) => `—— ${s}`,
    brackets: (s) => `【${s}】`,
  };

  register({
    id: "cross_platform_templates",
    name: "跨端快捷模板与签名",
    version: "1.0.0",
    description: "一次编写跨 Linux / Windows / Android 运行的快捷签名、颜文字与模板扩展",
    platforms: ["linux", "windows", "android"],
    defaultEnabled: true,
    triggers: ["/sig", "/shrug"],
    settings: [
      {
        key: "enabledBanner",
        label: "附加设备端标识",
        description: "在签名末尾附带当前运行平台说明",
        type: "boolean",
        default: true,
      },
      {
        key: "signatureText",
        label: "个人签名内容",
        description: "输入 /sig 时优先输出的签名短语",
        type: "string",
        default: "Sent via Nexime Cross-Platform IME",
        placeholder: "输入自定义签名...",
      },
      {
        key: "wrapperStyle",
        label: "装饰边框样式",
        type: "select",
        default: "dash",
        options: [
          { label: "破折号前缀", value: "dash" },
          { label: "方括号包裹", value: "brackets" },
          { label: "纯文本无边框", value: "plain" },
        ],
      },
      {
        key: "accentColor",
        label: "卡片强调色",
        type: "color",
        default: "#2f65f5",
      },
    ],
    settingsPanel: {
      title: "跨端模板实时说明",
      html: "<div class='nx-tpl-tip'>输入 <code>/sig</code> 插入自定义签名，输入 <code>/shrug</code> 快速插入耸肩颜文字。</div>",
      css: ".nx-tpl-tip { font-size: 12px; line-height: 1.5; padding: 8px 10px; border-radius: 8px; background: rgba(47,101,245,0.08); }",
    },
    onSettingsChange(_next) {},
    translators: [
      {
        name: "quick_templates_translator",
        mode: "sync",
        priority: 85,
        translate(ctx) {
          const raw = String((ctx && ctx.rawInput) || "").trim();
          const cfg = (ctx && ctx.pluginSettings) || {};
          const platform = (ctx && ctx.platform) || "android";
          if (raw === "/sig" || raw.startsWith("/sig ")) {
            const baseSig = String(cfg.signatureText || "Sent via Nexime Cross-Platform IME");
            const wrap = STYLE_WRAPPERS[cfg.wrapperStyle] || STYLE_WRAPPERS.dash;
            const withPlatform = cfg.enabledBanner !== false ? `${wrap(baseSig)} (${platform})` : wrap(baseSig);
            return [
              {
                id: "tpl_sig_primary",
                text: withPlatform,
                comment: "跨端签名",
                score: 330,
                source: "plugin_js",
                rich: {
                  kind: "color",
                  placement: "inline",
                  colorHex: String(cfg.accentColor || "#2f65f5"),
                  title: "签名预览",
                  subtitle: withPlatform,
                },
              },
              {
                id: "tpl_sig_plain",
                text: baseSig,
                comment: "纯文本",
                score: 322,
                source: "plugin_js",
              },
            ];
          }
          if (raw === "/shrug" || raw === "/ shrug") {
            return [
              { id: "tpl_shrug_1", text: "¯\\_(ツ)_/¯", comment: "耸肩", score: 328, source: "plugin_js" },
              { id: "tpl_shrug_2", text: "摊手 (╯▽╰)╭", comment: "颜文字", score: 320, source: "plugin_js" },
            ];
          }
          return [];
        },
      },
    ],
  });
})();
