#!/usr/bin/env bun
import { Database } from "bun:sqlite";
import { existsSync, mkdirSync, readFileSync, renameSync, rmSync, writeFileSync } from "node:fs";
import os from "node:os";
import path from "node:path";
import { getNeximeDataDir, getXdgDataHome } from "../../packages/core/src/paths";

interface CliOptions {
  rimeDir: string;
  outDir: string;
  help: boolean;
}

function detectDefaultRimeDir(): string {
  const xdgData = getXdgDataHome();
  const candidates = [
    path.join(xdgData, "fcitx5", "rime"),
    path.join(os.homedir(), ".config", "ibus", "rime"),
    "/usr/share/rime-data",
  ];
  for (const dir of candidates) {
    if (existsSync(dir)) return dir;
  }
  return candidates[0];
}

function parseArgs(argv: string[]): CliOptions {
  let rimeDir = process.env.RIME_DIR || detectDefaultRimeDir();
  let outDir = process.env.NEXIME_DATA_DIR || getNeximeDataDir();
  let help = false;

  for (let i = 0; i < argv.length; i++) {
    const arg = argv[i];
    if (arg === "-h" || arg === "--help") {
      help = true;
    } else if (arg === "--rime-dir" && argv[i + 1]) {
      rimeDir = path.resolve(argv[++i]);
    } else if (arg.startsWith("--rime-dir=")) {
      rimeDir = path.resolve(arg.slice("--rime-dir=".length));
    } else if (arg === "--out-dir" && argv[i + 1]) {
      outDir = path.resolve(argv[++i]);
    } else if (arg.startsWith("--out-dir=")) {
      outDir = path.resolve(arg.slice("--out-dir=".length));
    }
  }

  return { rimeDir, outDir, help };
}

function findRimeFile(rimeDir: string, relCandidates: string[]): string | null {
  for (const rel of relCandidates) {
    const full = path.join(rimeDir, rel);
    if (existsSync(full)) return full;
  }
  return null;
}

type SingleCharTuple = [
  char: string,
  weight: number,
  wbCodes: string,
  moqiCodes: string,
  flypyCodes: string,
  zrmCodes: string,
];

function normalizeSyllable(raw: string): string {
  return raw
    .trim()
    .toLowerCase()
    .replace(/ü/g, "v")
    .replace(/^lue$/, "lve")
    .replace(/^nue$/, "nve");
}

function parseYamlDictLines(
  filePath: string,
  onRow: (word: string, codeCol: string, weightCol: string | undefined) => void
): void {
  const raw = readFileSync(filePath, "utf8");
  const lines = raw.split(/\r?\n/);
  let inBody = !raw.includes("\n...\n") && !raw.includes("\r\n...\r\n");

  for (let i = 0; i < lines.length; i++) {
    const line = lines[i];
    if (!inBody) {
      if (line.trim() === "...") {
        inBody = true;
      }
      continue;
    }
    if (!line || line.startsWith("#")) continue;
    const cols = line.split("\t");
    if (cols.length < 2) continue;
    const word = cols[0].trim();
    const codeCol = cols[1].trim();
    const weightCol = cols[2]?.trim();
    if (!word || !codeCol) continue;
    onRow(word, codeCol, weightCol);
  }
}

function buildSingleChars(rimeDir: string, outDir: string): number {
  const dict8105 = findRimeFile(rimeDir, ["cn_dicts/8105.dict.yaml", "8105.dict.yaml"]);
  const dict41448 = findRimeFile(rimeDir, ["cn_dicts/41448.dict.yaml", "41448.dict.yaml"]);

  if (!dict8105 && !dict41448) {
    console.warn(`[build_dicts] Skipping single_chars.json (8105/41448.dict.yaml not found in ${rimeDir})`);
    return 0;
  }

  const buckets = new Map<string, Map<string, SingleCharTuple>>();

  const ingestDict = (filePath: string, isPrimary8105: boolean) => {
    parseYamlDictLines(filePath, (ch, codeCol, weightCol) => {
      if (Array.from(ch).length !== 1) return;
      // Supports both multi-aux format (`ai;vy;py;vy;hl;be;yr;ep;py;`) and plain rime-ice (`ai`)
      const parts = codeCol.split(";");
      const py = normalizeSyllable(parts[0] ?? "");
      if (!py || !/^[a-z]+$/.test(py)) return;

      const moqi = (parts[1] ?? "").trim().toLowerCase();
      const flypy = (parts[2] ?? "").trim().toLowerCase();
      const zrm = (parts[3] ?? "").trim().toLowerCase();
      const wb = (parts[7] ?? "").trim().toLowerCase();

      const parsedW = weightCol !== undefined && weightCol !== "" ? Number(weightCol) : NaN;
      const weight = isPrimary8105
        ? Number.isFinite(parsedW) && parsedW > 0
          ? parsedW
          : 1
        : 0.5;

      let pyMap = buckets.get(py);
      if (!pyMap) {
        pyMap = new Map();
        buckets.set(py, pyMap);
      }

      const existing = pyMap.get(ch);
      if (!existing) {
        pyMap.set(ch, [ch, weight, wb, moqi, flypy, zrm]);
      } else if (weight > existing[1]) {
        pyMap.set(ch, [
          ch,
          weight,
          wb || existing[2],
          moqi || existing[3],
          flypy || existing[4],
          zrm || existing[5],
        ]);
      }
    });
  };

  if (dict8105) ingestDict(dict8105, true);
  if (dict41448) ingestDict(dict41448, false);

  const sortedPys = Array.from(buckets.keys()).sort();
  const outObj: Record<string, SingleCharTuple[]> = {};
  let totalEntries = 0;

  for (const py of sortedPys) {
    const entries = Array.from(buckets.get(py)!.values());
    entries.sort((a, b) => b[1] - a[1]);
    outObj[py] = entries;
    totalEntries += entries.length;
  }

  const targetPath = path.join(outDir, "single_chars.json");
  const tmpPath = `${targetPath}.tmp.${process.pid}`;
  writeFileSync(tmpPath, JSON.stringify(outObj), "utf8");
  renameSync(tmpPath, targetPath);
  console.log(`[build_dicts] Wrote ${targetPath} (${sortedPys.length} syllables, ${totalEntries} char entries)`);
  return totalEntries;
}

function buildCustomPhrases(rimeDir: string, outDir: string): number {
  const phraseFile = findRimeFile(rimeDir, [
    "custom_phrase/custom_phrase_zrm.txt",
    "custom_phrase_zrm.txt",
    "custom_phrase/custom_phrase.txt",
    "custom_phrase.txt",
  ]);

  if (!phraseFile) {
    console.warn(`[build_dicts] Skipping custom_phrases.json (custom_phrase_zrm.txt not found in ${rimeDir})`);
    return 0;
  }

  const raw = readFileSync(phraseFile, "utf8");
  const lines = raw.split(/\r?\n/);
  const byCode = new Map<string, Array<{ word: string; weight: number; order: number }>>();
  let order = 0;

  for (const line of lines) {
    const trimmed = line.trim();
    if (!trimmed || trimmed.startsWith("#")) continue;
    const cols = line.split("\t");
    if (cols.length < 2) continue;
    const word = cols[0].trim();
    const code = cols[1].trim().toLowerCase();
    if (!word || !code || !/^[a-z;]+$/.test(code)) continue;
    const parsedW = cols[2] !== undefined ? Number(cols[2].trim()) : 1;
    const weight = Number.isFinite(parsedW) ? parsedW : 1;

    let list = byCode.get(code);
    if (!list) {
      list = [];
      byCode.set(code, list);
    }
    list.push({ word, weight, order: order++ });
  }

  const outObj: Record<string, string[]> = {};
  let totalPhrases = 0;
  for (const code of Array.from(byCode.keys()).sort()) {
    const items = byCode.get(code)!;
    items.sort((a, b) => (b.weight !== a.weight ? b.weight - a.weight : a.order - b.order));
    const uniqueWords: string[] = [];
    for (const item of items) {
      if (!uniqueWords.includes(item.word)) {
        uniqueWords.push(item.word);
      }
    }
    outObj[code] = uniqueWords;
    totalPhrases += uniqueWords.length;
  }

  const targetPath = path.join(outDir, "custom_phrases.json");
  const tmpPath = `${targetPath}.tmp.${process.pid}`;
  writeFileSync(tmpPath, JSON.stringify(outObj, null, 2) + "\n", "utf8");
  renameSync(tmpPath, targetPath);
  console.log(`[build_dicts] Wrote ${targetPath} (${Object.keys(outObj).length} keys, ${totalPhrases} pinned phrases)`);
  return totalPhrases;
}

function buildBaseWordsSqlite(rimeDir: string, outDir: string): number {
  const baseDict = findRimeFile(rimeDir, ["cn_dicts/base.dict.yaml", "base.dict.yaml"]);
  if (!baseDict) {
    console.warn(`[build_dicts] Skipping rime_base_words.sqlite (base.dict.yaml not found in ${rimeDir})`);
    return 0;
  }

  interface WordItem {
    word: string;
    weight: number;
    syls: string;
  }

  const byPy = new Map<string, Map<string, WordItem>>();

  parseYamlDictLines(baseDict, (word, codeCol, weightCol) => {
    const rawTokens = codeCol.split(/\s+/).filter(Boolean);
    if (rawTokens.length < 2) return;

    const sylList: string[] = [];
    for (const tok of rawTokens) {
      const syl = normalizeSyllable(tok.split(";")[0] ?? "");
      if (!syl || !/^[a-z]+$/.test(syl)) return;
      sylList.push(syl);
    }

    const py = sylList.join("");
    const syls = sylList.join(" ");
    const parsedW = weightCol !== undefined && weightCol !== "" ? Number(weightCol) : 1;
    const weight = Number.isFinite(parsedW) && parsedW > 0 ? Math.round(parsedW) : 1;

    let wordMap = byPy.get(py);
    if (!wordMap) {
      wordMap = new Map();
      byPy.set(py, wordMap);
    }
    const prev = wordMap.get(word);
    if (!prev || weight > prev.weight) {
      wordMap.set(word, { word, weight, syls });
    }
  });

  const targetPath = path.join(outDir, "rime_base_words.sqlite");
  const tmpPath = `${targetPath}.tmp.${process.pid}`;
  rmSync(tmpPath, { force: true });

  const db = new Database(tmpPath, { create: true });
  db.exec("PRAGMA journal_mode = OFF;");
  db.exec("PRAGMA synchronous = OFF;");
  db.exec("PRAGMA page_size = 4096;");
  db.exec(`
    CREATE TABLE base_words (
      py TEXT NOT NULL,
      rank INTEGER NOT NULL,
      word TEXT NOT NULL,
      weight INTEGER NOT NULL,
      syls TEXT NOT NULL,
      PRIMARY KEY (py, rank)
    ) WITHOUT ROWID;
  `);

  const insertStmt = db.prepare(
    "INSERT INTO base_words (py, rank, word, weight, syls) VALUES (?, ?, ?, ?, ?)"
  );

  let insertedRows = 0;
  const MAX_PER_PY = 34;

  const writeAll = db.transaction(() => {
    const sortedPys = Array.from(byPy.keys()).sort();
    for (const py of sortedPys) {
      const items = Array.from(byPy.get(py)!.values());
      items.sort((a, b) => b.weight - a.weight);
      const limit = Math.min(MAX_PER_PY, items.length);
      for (let rank = 0; rank < limit; rank++) {
        const it = items[rank];
        insertStmt.run(py, rank, it.word, it.weight, it.syls);
        insertedRows++;
      }
    }
  });

  writeAll();
  db.close();
  renameSync(tmpPath, targetPath);
  console.log(`[build_dicts] Wrote ${targetPath} (${insertedRows} phrase rows)`);
  return insertedRows;
}

function printHelp(): void {
  console.log(`Nexime Rime Dictionary Compiler

Usage:
  bun run scripts/dicts/build_dicts.ts [--rime-dir <dir>] [--out-dir <dir>]

Options:
  --rime-dir <dir>   Path to Rime config/dicts directory (default: $XDG_DATA_HOME/fcitx5/rime)
  --out-dir <dir>    Output directory for compiled Nexime dicts (default: $XDG_DATA_HOME/nexime)
  -h, --help         Show this help message

Outputs:
  - single_chars.json       (compiled from 8105.dict.yaml + 41448.dict.yaml)
  - custom_phrases.json     (compiled from custom_phrase_zrm.txt)
  - rime_base_words.sqlite  (compiled from base.dict.yaml)
`);
}

function main(): void {
  const opts = parseArgs(process.argv.slice(2));
  if (opts.help) {
    printHelp();
    return;
  }

  if (!existsSync(opts.rimeDir)) {
    console.error(`[build_dicts] Error: Rime directory does not exist: ${opts.rimeDir}`);
    console.error(`Pass --rime-dir <path/to/rime-ice-or-moqi> to specify your Rime dictionary folder.`);
    process.exit(1);
  }

  mkdirSync(opts.outDir, { recursive: true });
  const t0 = performance.now();
  console.log(`[build_dicts] Compiling Rime dictionaries from ${opts.rimeDir} -> ${opts.outDir}`);

  const sc = buildSingleChars(opts.rimeDir, opts.outDir);
  const cp = buildCustomPhrases(opts.rimeDir, opts.outDir);
  const bw = buildBaseWordsSqlite(opts.rimeDir, opts.outDir);

  if (sc === 0 && cp === 0 && bw === 0) {
    console.error(`[build_dicts] No supported dictionary files found under ${opts.rimeDir}`);
    process.exit(1);
  }

  const elapsedSec = ((performance.now() - t0) / 1000).toFixed(2);
  console.log(`[build_dicts] Done in ${elapsedSec}s.`);
}

if (import.meta.main) {
  main();
}
