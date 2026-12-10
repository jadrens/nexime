use nexime_windows_engine::lexicon_db::LexiconDb;
use rusqlite::Connection;
use std::{env, fs};

#[test]
fn reads_base_exact_and_prefix_and_optional_extended_indexes() {
    let directory = env::temp_dir().join(format!("nexime-windows-lexicon-{}", std::process::id()));
    fs::create_dir(&directory).unwrap();
    let base = directory.join("base.sqlite");
    let extended = directory.join("extended.sqlite");

    let conn = Connection::open(&base).unwrap();
    conn.execute_batch(
        "CREATE TABLE base_words(py TEXT, word TEXT, weight REAL, syls TEXT);
         INSERT INTO base_words VALUES
            ('nihao', '你好', 7.0, 'ni hao'), ('nihaoma', '你好吗', 9.0, 'ni hao ma');",
    )
    .unwrap();
    drop(conn);
    let conn = Connection::open(&extended).unwrap();
    conn.execute_batch(
        "CREATE TABLE exact_entries(py TEXT, word TEXT, boost REAL, syls TEXT, src TEXT);
         CREATE TABLE jianpin_entries(jp TEXT, word TEXT, boost REAL, syls TEXT, src TEXT);
         INSERT INTO exact_entries VALUES ('nihao', '拟好', 1.2, 'ni hao', 'rime_ice');
         INSERT INTO jianpin_entries VALUES ('nh', '你好', 1.5, 'ni hao', 'rime_ice');",
    )
    .unwrap();
    drop(conn);

    let db = LexiconDb::open(&base, &extended);
    assert!(db.has_base() && db.has_extended());
    let exact = db.base_exact("nihao");
    assert_eq!(exact.len(), 1);
    assert_eq!((&*exact[0].word, &*exact[0].syllables), ("你好", "ni hao"));
    assert_eq!(exact[0].weight, 7.0);
    let prefix = db.base_prefix("niha", "nihb");
    assert_eq!(
        prefix
            .iter()
            .map(|row| row.word.as_str())
            .collect::<Vec<_>>(),
        ["你好吗", "你好"]
    );
    assert_eq!(db.ext_exact("nihao")[0].source, "rime_ice");
    assert_eq!(db.ext_jianpin("nh")[0].word, "你好");
    assert_eq!(db.ext_prefix("niha", "nihb")[0].word, "拟好");
    assert!(db.ext_fuzzy("nihao").is_empty());
    drop(db);

    let absent = LexiconDb::open(&directory.join("absent.sqlite"), &base);
    assert!(!absent.has_base() && !absent.has_extended());
    assert!(!directory.join("absent.sqlite").exists());
    fs::remove_dir_all(directory).unwrap();
}
