import { Database } from "bun:sqlite";
import { mkdirSync, writeFileSync } from "node:fs";
import path from "node:path";
import { fuzzyCanonicalKey, SqliteLexiconTranslator } from "../src/translators/sqlite_lexicon";

export function fixtureLexicon(dir: string): SqliteLexiconTranslator {
  mkdirSync(dir, { recursive: true });
  const basePath = path.join(dir, "base.sqlite");
  const charsPath = path.join(dir, "chars.json");
  const exactPath = path.join(dir, "exact.sqlite");
  const db = new Database(basePath, { create: true });
  try {
    db.exec(`
      CREATE TABLE IF NOT EXISTS base_words (py TEXT, rank INTEGER, word TEXT, weight INTEGER, syls TEXT, PRIMARY KEY (py, rank));
      CREATE TABLE IF NOT EXISTS wubi_words (code TEXT, rank INTEGER, word TEXT, weight INTEGER, PRIMARY KEY (code, rank));
      INSERT OR REPLACE INTO wubi_words VALUES ('ggtt', 1, '五笔', 1000);
    `);
    const rows = [
      ["bei jing", "北京"], ["ni hao", "你好"], ["xiang feng zhi nai", "香风智乃"],
      ["zhi yu ru he", "至于如何"], ["zhi yu", "至于"], ["ru he", "如何"],
      ["li man cai xiang", "黎曼猜想"], ["li man", "黎曼"], ["cai xiang", "猜想"],
      ["ke xue", "科学"], ["ke xue de", "科学的"],
    ];
    for (const [syls, word] of rows) {
      db.run("INSERT OR REPLACE INTO base_words VALUES (?, 1, ?, 1000, ?)", [syls.replaceAll(" ", ""), word, syls]);
    }
  } finally {
    db.close();
  }
  const exact = new Database(exactPath, { create: true });
  try {
    exact.exec(`
      CREATE TABLE IF NOT EXISTS exact_entries (py TEXT, word TEXT, boost INTEGER, syls TEXT, src TEXT, PRIMARY KEY (py, word));
      CREATE TABLE IF NOT EXISTS jianpin_entries (jp TEXT, word TEXT, boost INTEGER, syls TEXT, src TEXT);
      CREATE TABLE IF NOT EXISTS fuzzy_entries (fkey TEXT, word TEXT, boost INTEGER, syls TEXT, src TEXT, PRIMARY KEY (fkey, word));
      INSERT OR REPLACE INTO exact_entries VALUES ('nihao', '你好', 1000, 'ni hao', 'fixture');
    `);
    for (const [syls, word] of [["li man", "黎曼"], ["cai xiang", "猜想"], ["shi zui", "是最"]]) {
      exact.run("INSERT OR REPLACE INTO fuzzy_entries VALUES (?, ?, 1000, ?, 'fixture')", [
        fuzzyCanonicalKey(syls.replaceAll(" ", "")), word, syls,
      ]);
    }
  } finally {
    exact.close();
  }
  writeFileSync(charsPath, JSON.stringify(Object.fromEntries(
    Object.entries({
      bei: "北", jing: "京", ni: "你", hao: "好", xiang: "香想", feng: "风",
      zhi: "智至知", nai: "乃", yu: "于语", ru: "如", he: "何合", ju: "就",
      jue: "觉", li: "黎理", man: "曼满", cai: "猜才", shi: "是时", zui: "最",
      ke: "科可", xue: "学", de: "的地",
    }).map(([syllable, chars]) => [syllable, [...chars].map((char, index) => [char, 1000 - index * 100, char === "就" ? "yiy" : "", "", "", ""])]),
  )));
  return new SqliteLexiconTranslator(exactPath, charsPath, path.join(dir, "unused-phrases.json"), basePath);
}
