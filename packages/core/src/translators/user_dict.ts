import { Database } from "bun:sqlite";
import { mkdirSync } from "node:fs";
import path from "node:path";
import type { NeximeTranslator, RichCandidate, TranslationContext } from "@nexime/sdk";
import { getDefaultUserDictPath } from "../paths";

interface UserDictRow {
  py_key: string;
  word: string;
  freq: number;
  updated_at: number;
}

export class UserDictTranslator implements NeximeTranslator {
  readonly name = "user_dict";
  readonly mode = "sync" as const;
  readonly priority = 100;

  private db: Database;
  private stmtExact;
  private stmtPrefix;
  private stmtUpsert;
  private stmtLookupWord;
  private stmtDeleteExact;
  private stmtDeleteByWord;

  constructor(dbPath = getDefaultUserDictPath()) {
    mkdirSync(path.dirname(dbPath), { recursive: true });
    this.db = new Database(dbPath, { create: true });
    this.db.exec("PRAGMA journal_mode = WAL;");
    this.db.exec("PRAGMA synchronous = NORMAL;");
    this.db.exec(`
      CREATE TABLE IF NOT EXISTS user_words (
        py_key TEXT NOT NULL,
        word TEXT NOT NULL,
        freq INTEGER NOT NULL DEFAULT 1,
        updated_at INTEGER NOT NULL,
        PRIMARY KEY (py_key, word)
      ) WITHOUT ROWID;
      CREATE INDEX IF NOT EXISTS idx_user_words_lookup
        ON user_words (py_key, freq DESC, updated_at DESC);
    `);

    this.stmtExact = this.db.query<UserDictRow, [string]>(
      "SELECT py_key, word, freq, updated_at FROM user_words WHERE py_key = ? ORDER BY freq DESC, updated_at DESC LIMIT 8"
    );
    this.stmtPrefix = this.db.query<UserDictRow, [string, string]>(
      "SELECT py_key, word, freq, updated_at FROM user_words WHERE py_key > ? AND py_key < ? ORDER BY freq DESC, updated_at DESC LIMIT 4"
    );
    this.stmtUpsert = this.db.query(
      `INSERT INTO user_words (py_key, word, freq, updated_at)
       VALUES (?, ?, 1, ?)
       ON CONFLICT(py_key, word) DO UPDATE SET
         freq = user_words.freq + 1,
         updated_at = excluded.updated_at`
    );
    this.stmtLookupWord = this.db.query<{ freq: number }, [string, string]>(
      "SELECT freq FROM user_words WHERE py_key = ? AND word = ? LIMIT 1"
    );
    this.stmtDeleteExact = this.db.query(
      "DELETE FROM user_words WHERE py_key = ? AND word = ?"
    );
    this.stmtDeleteByWord = this.db.query(
      "DELETE FROM user_words WHERE word = ?"
    );
  }

  recordCommit(syllables: string[], cleanPinyin: string, word: string): void {
    const trimmed = word.trim();
    if (!trimmed || !cleanPinyin || !/^[a-z]+$/.test(cleanPinyin)) return;
    // Only learn CJK/alphanumeric words matching user composition
    if (!/[\u4e00-\u9fff]/.test(trimmed)) return;

    const now = Date.now();
    try {
      this.stmtUpsert.run(cleanPinyin, trimmed, now);
      // Also record jianpin abbreviation for multi-syllable words (>= 2 syllables)
      if (syllables.length >= 2 && syllables.length <= 10) {
        const jp = syllables.map((s) => s[0]).join("");
        if (jp.length >= 2 && jp !== cleanPinyin) {
          this.stmtUpsert.run(jp, trimmed, now);
        }
      }
    } catch {
      // Ignore write errors
    }
  }

  deleteWord(cleanPinyin: string, word: string): boolean {
    const trimmed = word.trim();
    if (!trimmed) return false;
    const cleanKey = cleanPinyin.replace(/'/g, "").toLowerCase();
    try {
      let deleted = 0;
      if (cleanKey) {
        const res = this.stmtDeleteExact.run(cleanKey, trimmed);
        deleted += res.changes;
      }
      // Also purge any jianpin / prefix entries for the deleted word
      const resAll = this.stmtDeleteByWord.run(trimmed);
      deleted += resAll.changes;
      return deleted > 0;
    } catch {
      return false;
    }
  }

  getWordFreq(cleanPinyin: string, word: string): number {
    if (!cleanPinyin || !word) return 0;
    try {
      const row = this.stmtLookupWord.get(cleanPinyin, word);
      return row?.freq ?? 0;
    } catch {
      return 0;
    }
  }

  translate(ctx: TranslationContext): RichCandidate[] {
    const seg = ctx.segments[0];
    if (!seg || (seg.tag !== "pinyin" && seg.tag !== "shuangpin")) {
      return [];
    }
    if (seg.auxFilter && seg.auxFilter.trim().length > 0) {
      return [];
    }

    const pyKey = seg.expandedPinyin.replace(/'/g, "").toLowerCase();
    if (!pyKey || !/^[a-z]+$/.test(pyKey)) return [];

    const sylCount =
      seg.syllables?.length ?? seg.expandedPinyin.split("'").filter(Boolean).length;

    const out: RichCandidate[] = [];
    const seen = new Set<string>();

    const exactRows = this.stmtExact.all(pyKey);
    for (let i = 0; i < exactRows.length; i++) {
      const r = exactRows[i];
      if (seg.tag === "shuangpin" && sylCount === 1 && Array.from(r.word).length !== 1) {
        continue;
      }
      seen.add(r.word);
      out.push({
        id: `ud_${i}_${r.word}`,
        text: r.word,
        comment: "",
        score: 193 + Math.min(42, (r.freq - 1) * 6) - i,
        source: "user_dict",
        consumedSyllables: sylCount > 0 ? sylCount : undefined,
      });
    }

    if (pyKey.length >= 4 && out.length < 3) {
      const nextBound =
        pyKey.slice(0, -1) + String.fromCharCode(pyKey.charCodeAt(pyKey.length - 1) + 1);
      const prefRows = this.stmtPrefix.all(pyKey, nextBound);
      for (let i = 0; i < prefRows.length; i++) {
        const r = prefRows[i];
        if (seen.has(r.word)) continue;
        seen.add(r.word);
        out.push({
          id: `udp_${i}_${r.word}`,
          text: r.word,
          comment: "",
          score: 125 + Math.min(20, r.freq * 2) - i,
          source: "user_dict_prefix",
          consumedSyllables: sylCount > 0 ? sylCount : undefined,
        });
      }
    }

    return out;
  }

  close(): void {
    try {
      this.db.close();
    } catch {
      // ignore
    }
  }
}
