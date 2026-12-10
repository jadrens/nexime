import { mkdir, readFile, writeFile } from "node:fs/promises";
import { join } from "node:path";

const rootDir = import.meta.dir;
const distDir = join(rootDir, "dist");

async function bundleEntry(entryFile: string): Promise<string> {
  const result = await Bun.build({
    entrypoints: [join(rootDir, entryFile)],
    target: "browser",
    format: "iife",
    minify: true,
  });

  if (!result.success || result.outputs.length === 0) {
    const msgs = result.logs.map((l) => l.message).join("\n");
    throw new Error(`Bun.build failed for ${entryFile}:\n${msgs}`);
  }

  return await result.outputs[0].text();
}

function escapeInlineScript(js: string): string {
  return js.replace(/<\/script/gi, "<\\/script");
}

async function main(): Promise<void> {
  await mkdir(distDir, { recursive: true });

  const [panelJs, playgroundJs, settingsJs, panelCss, playgroundExtraCss, settingsCss] =
    await Promise.all([
      bundleEntry("src/panel.ts"),
      bundleEntry("src/playground.ts"),
      bundleEntry("src/settings.ts"),
      readFile(join(rootDir, "src/styles/panel.css"), "utf8"),
      readFile(join(rootDir, "src/styles/playground.css"), "utf8"),
      readFile(join(rootDir, "src/styles/settings.css"), "utf8"),
    ]);

  const playgroundCss = `${panelCss}\n${playgroundExtraCss}`;

  const panelHtml = `<!DOCTYPE html>
<html lang="zh-CN">
<head>
  <meta charset="UTF-8" />
  <meta name="viewport" content="width=device-width, initial-scale=1.0" />
  <title>NEXIME:{"visible":false,"x":0,"y":0,"w":1,"h":1,"seq":0}</title>
  <style>${panelCss}</style>
</head>
<body>
  <div id="panel-root" data-visible="false"></div>
  <script>${escapeInlineScript(panelJs)}</script>
</body>
</html>
`;

  const playgroundHtml = `<!DOCTYPE html>
<html lang="zh-CN" class="nx-playground">
<head>
  <meta charset="UTF-8" />
  <meta name="viewport" content="width=device-width, initial-scale=1.0" />
  <title>Nexime Playground &amp; Plugin Workbench</title>
  <style>${playgroundCss}</style>
</head>
<body>
  <div id="playground-app"></div>
  <script>${escapeInlineScript(playgroundJs)}</script>
</body>
</html>
`;

  const settingsHtml = `<!DOCTYPE html>
<html lang="zh-CN" class="nx-settings">
<head>
  <meta charset="UTF-8" />
  <meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no" />
  <title>Nexime 跨平台设置与插件中心</title>
  <style>${settingsCss}</style>
</head>
<body>
  <div id="settings-app"></div>
  <script>${escapeInlineScript(settingsJs)}</script>
</body>
</html>
`;

  await Promise.all([
    writeFile(join(distDir, "panel.js"), panelJs, "utf8"),
    writeFile(join(distDir, "panel.css"), panelCss, "utf8"),
    writeFile(join(distDir, "panel.html"), panelHtml, "utf8"),
    writeFile(join(distDir, "playground.js"), playgroundJs, "utf8"),
    writeFile(join(distDir, "playground.css"), playgroundCss, "utf8"),
    writeFile(join(distDir, "playground.html"), playgroundHtml, "utf8"),
    writeFile(join(distDir, "settings.js"), settingsJs, "utf8"),
    writeFile(join(distDir, "settings.css"), settingsCss, "utf8"),
    writeFile(join(distDir, "settings.html"), settingsHtml, "utf8"),
  ]);

  console.log(
    `[panel-ui] Built dist/panel.html (${Buffer.byteLength(panelHtml)} B), dist/playground.html (${Buffer.byteLength(playgroundHtml)} B) & dist/settings.html (${Buffer.byteLength(settingsHtml)} B)`
  );
}

await main();
