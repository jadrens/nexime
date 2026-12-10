use std::{path::Path, sync::Mutex};

use rusqlite::{params, Connection, OpenFlags, Params};

const BASE_EXACT: &str = "SELECT word, weight, syls FROM base_words WHERE py = ? LIMIT 24";
const BASE_PREFIX: &str = "SELECT word, weight, syls FROM (\
    SELECT word, weight, syls FROM base_words WHERE py >= ? AND py < ? LIMIT 96\
    ) ORDER BY weight DESC LIMIT 18";
const EXT_EXACT: &str = "SELECT word, boost, syls, src FROM exact_entries WHERE py = ? LIMIT 128";
const EXT_JIANPIN: &str = "SELECT word, boost, syls, src FROM jianpin_entries WHERE jp = ? \
    ORDER BY boost DESC LIMIT 20";
const EXT_FUZZY: &str = "SELECT word, boost, syls, src FROM fuzzy_entries WHERE fkey = ? \
    ORDER BY boost DESC LIMIT 20";
const EXT_PREFIX: &str = "SELECT word, boost, syls, src FROM (\
    SELECT word, boost, syls, src FROM exact_entries WHERE py >= ? AND py < ? LIMIT 96\
    ) ORDER BY boost DESC LIMIT 18";

pub struct Row {
    pub word: String,
    pub weight: f64,
    pub syllables: String,
    pub source: String,
}

#[derive(Default)]
pub struct LexiconDb {
    base: Option<Mutex<Connection>>,
    extended: Option<Mutex<Connection>>,
}

fn open(path: &Path, pragmas: &str, required_query: &str) -> Option<Mutex<Connection>> {
    let conn = Connection::open_with_flags(
        path,
        OpenFlags::SQLITE_OPEN_READ_ONLY | OpenFlags::SQLITE_OPEN_NO_MUTEX,
    )
    .ok()?;
    let _ = conn.execute_batch(pragmas);
    conn.prepare_cached(required_query).ok()?;
    Some(Mutex::new(conn))
}

fn query(
    db: Option<&Mutex<Connection>>,
    sql: &str,
    params: impl Params,
    extended: bool,
) -> Vec<Row> {
    let mut out = Vec::new();
    let Some(db) = db else { return out };
    let db = db.lock().unwrap();
    let Ok(mut stmt) = db.prepare_cached(sql) else {
        return out;
    };
    let Ok(mut rows) = stmt.query(params) else {
        return out;
    };
    while let Ok(Some(row)) = rows.next() {
        let word: String = row.get(0).unwrap_or_default();
        if !word.is_empty() {
            out.push(Row {
                word,
                weight: row.get(1).unwrap_or_default(),
                syllables: row.get(2).unwrap_or_default(),
                source: if extended {
                    row.get(3).unwrap_or_default()
                } else {
                    "rime_base".into()
                },
            });
        }
    }
    out
}

impl LexiconDb {
    pub fn open(base: &Path, extended: &Path) -> Self {
        let db = Self {
            base: open(base, "PRAGMA mmap_size = 67108864; PRAGMA cache_size = -4096;", BASE_EXACT),
            extended: open(
                extended,
                "PRAGMA mmap_size = 268435456; PRAGMA cache_size = -16384; PRAGMA temp_store = MEMORY;",
                EXT_EXACT,
            ),
        };
        let _ = db.base_exact("yijing");
        let _ = db.ext_exact("nihao");
        let _ = db.ext_jianpin("nh");
        let _ = db.ext_fuzzy("nihao");
        db
    }

    pub fn has_base(&self) -> bool {
        self.base.is_some()
    }

    pub fn has_extended(&self) -> bool {
        self.extended.is_some()
    }

    pub fn base_exact(&self, pinyin: &str) -> Vec<Row> {
        query(self.base.as_ref(), BASE_EXACT, [pinyin], false)
    }

    pub fn base_prefix(&self, lo: &str, hi: &str) -> Vec<Row> {
        query(self.base.as_ref(), BASE_PREFIX, params![lo, hi], false)
    }

    pub fn ext_exact(&self, pinyin: &str) -> Vec<Row> {
        query(self.extended.as_ref(), EXT_EXACT, [pinyin], true)
    }

    pub fn ext_jianpin(&self, initials: &str) -> Vec<Row> {
        query(self.extended.as_ref(), EXT_JIANPIN, [initials], true)
    }

    pub fn ext_fuzzy(&self, key: &str) -> Vec<Row> {
        query(self.extended.as_ref(), EXT_FUZZY, [key], true)
    }

    pub fn ext_prefix(&self, lo: &str, hi: &str) -> Vec<Row> {
        query(self.extended.as_ref(), EXT_PREFIX, params![lo, hi], true)
    }
}
