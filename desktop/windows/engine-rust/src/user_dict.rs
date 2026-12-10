use std::collections::HashSet;
use std::fs;
use std::path::Path;
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use rusqlite::{params, Connection, OpenFlags, Params};

use crate::{common::ascii_whitespace, protocol::CandidateItem, schemas::Schemas};

#[derive(Default)]
pub struct UserDict {
    db: Option<Connection>,
}

const SCHEMA: &str = "CREATE TABLE IF NOT EXISTS user_words (
    py_key TEXT NOT NULL, word TEXT NOT NULL, freq INTEGER NOT NULL DEFAULT 1,
    updated_at INTEGER NOT NULL, PRIMARY KEY (py_key, word)
) WITHOUT ROWID;
CREATE INDEX IF NOT EXISTS idx_user_words_lookup ON user_words (py_key, freq DESC, updated_at DESC);";
const EXACT: &str = "SELECT word, freq FROM user_words WHERE py_key = ?1 ORDER BY freq DESC, updated_at DESC LIMIT 8";
const PREFIX: &str = "SELECT word, freq FROM user_words WHERE py_key > ?1 AND py_key < ?2 ORDER BY freq DESC, updated_at DESC LIMIT 4";
const UPSERT: &str = "INSERT INTO user_words (py_key, word, freq, updated_at) VALUES (?1, ?2, 1, ?3)
ON CONFLICT(py_key, word) DO UPDATE SET freq = user_words.freq + 1, updated_at = excluded.updated_at";

fn normalize_py_key(key: &str) -> String {
    key.replace('\'', "").to_ascii_lowercase()
}

fn valid_key(key: &str) -> bool {
    !key.is_empty() && key.bytes().all(|c| c.is_ascii_lowercase())
}

fn query(db: &Connection, sql: &str, params: impl Params) -> Vec<(String, i32)> {
    let Ok(mut stmt) = db.prepare_cached(sql) else {
        return Vec::new();
    };
    let Ok(rows) = stmt.query_map(params, |row| Ok((row.get(0)?, row.get(1)?))) else {
        return Vec::new();
    };
    rows.map_while(Result::ok).collect()
}

impl UserDict {
    pub fn open(&mut self, path: &Path) -> bool {
        self.close();
        if path.as_os_str().is_empty() {
            return false;
        }
        if let Some(parent) = path.parent().filter(|p| !p.as_os_str().is_empty()) {
            if fs::create_dir_all(parent).is_err() {
                return false;
            }
        }
        let flags = OpenFlags::SQLITE_OPEN_READ_WRITE
            | OpenFlags::SQLITE_OPEN_CREATE
            | OpenFlags::SQLITE_OPEN_FULL_MUTEX;
        let Ok(db) = Connection::open_with_flags(path, flags) else {
            return false;
        };
        let _ = db.busy_timeout(Duration::from_secs(3));
        let _ = db.execute_batch("PRAGMA journal_mode = WAL;");
        let _ = db.execute_batch("PRAGMA synchronous = NORMAL;");
        if db.execute_batch(SCHEMA).is_err() {
            return false;
        }
        self.db = Some(db);
        true
    }

    pub fn close(&mut self) {
        self.db = None;
    }

    pub fn is_open(&self) -> bool {
        self.db.is_some()
    }

    pub fn lookup(
        &self,
        clean_pinyin: &str,
        is_shuangpin: bool,
        syllable_count: usize,
        aux_filter: Option<&str>,
        schemas: &Schemas,
    ) -> Vec<CandidateItem> {
        let Some(db) = &self.db else {
            return Vec::new();
        };
        if aux_filter.is_some_and(|aux| !aux.trim_matches(ascii_whitespace).is_empty()) {
            return Vec::new();
        }
        let key = normalize_py_key(clean_pinyin);
        if !valid_key(&key) {
            return Vec::new();
        }
        let mut seen = HashSet::new();
        let mut out = Vec::new();
        for (i, (word, freq)) in query(db, EXACT, [&key]).into_iter().enumerate() {
            let len = word.chars().count();
            if is_shuangpin && syllable_count >= 1 && len != syllable_count {
                continue;
            }
            seen.insert(word.clone());
            let boost = if !is_shuangpin
                && syllable_count == 1
                && schemas.valid_syllables().contains(&key)
                && len > 1
            {
                168 + (18_i64.min((i64::from(freq) - 1) * 4)) as i32
            } else {
                193 + (42_i64.min((i64::from(freq) - 1) * 6)) as i32
            };
            out.push(CandidateItem {
                id: format!("ud_{i}_{word}"),
                text: word,
                source: "user_dict".into(),
                score: f64::from(boost) - i as f64,
                consumed_syllables: syllable_count as i32,
                ..CandidateItem::default()
            });
        }
        if key.len() >= 4 && out.len() < 3 {
            let byte = key.as_bytes()[key.len() - 1] + 1;
            let next = format!("{}{}", &key[..key.len() - 1], char::from(byte));
            for (i, (word, freq)) in query(db, PREFIX, [&key, &next]).into_iter().enumerate() {
                if !seen.insert(word.clone()) {
                    continue;
                }
                out.push(CandidateItem {
                    id: format!("udp_{i}_{word}"),
                    text: word,
                    source: "user_dict_prefix".into(),
                    score: 125.0 + (20_i64.min(i64::from(freq) * 2)) as f64 - i as f64,
                    consumed_syllables: syllable_count as i32,
                    ..CandidateItem::default()
                });
            }
        }
        out
    }

    pub fn record_commit(&self, syllables: &[String], word: &str) {
        let Some(db) = &self.db else {
            return;
        };
        let word = word.trim_matches(ascii_whitespace);
        if !word.chars().any(
            |c| matches!(c as u32, 0x3007 | 0x3400..=0x9fff | 0xf900..=0xfaff | 0x20000..=0x323af),
        ) {
            return;
        }
        let key = normalize_py_key(&syllables.concat());
        if !valid_key(&key) {
            return;
        }
        let now = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map_or(0, |d| d.as_millis() as i64);
        let _ = db.execute(UPSERT, params![key, word, now]);
        let jp: String = syllables
            .iter()
            .filter_map(|s| s.chars().next())
            .map(|c| c.to_ascii_lowercase())
            .collect();
        if (2..=10).contains(&jp.len()) && jp != key && valid_key(&jp) {
            let _ = db.execute(UPSERT, params![jp, word, now]);
        }
    }

    pub fn delete_word(&self, word: &str) -> bool {
        let word = word.trim_matches(ascii_whitespace);
        !word.is_empty()
            && self.db.as_ref().is_some_and(|db| {
                db.execute("DELETE FROM user_words WHERE word = ?1", [word])
                    .is_ok_and(|n| n > 0)
            })
    }
}
