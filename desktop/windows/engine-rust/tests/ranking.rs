use nexime_windows_engine::{
    lexicon::{Lexicon, LexiconPaths},
    schemas::Schemas,
};
use rusqlite::Connection;
use std::{env, fs};

#[test]
fn exact_words_rank_above_distinct_dag_paths_and_progressive_chars() {
    let dir = env::temp_dir().join(format!("nexime-windows-ranking-{}", std::process::id()));
    fs::create_dir(&dir).unwrap();
    let paths = LexiconPaths {
        rime_base_db: dir.join("base.sqlite"),
        single_chars_json: dir.join("chars.json"),
        ..Default::default()
    };
    Connection::open(&paths.rime_base_db)
        .unwrap()
        .execute_batch(
            "CREATE TABLE base_words(py TEXT, word TEXT, weight REAL, syls TEXT);
             INSERT INTO base_words VALUES ('nihao', '你好', 1000.0, 'ni hao');",
        )
        .unwrap();
    fs::write(
        &paths.single_chars_json,
        r#"{"ni":[["你",1000,"a"],["尼",100,"b"]],"hao":[["好",1000,"c"],["号",100,"d"]]}"#,
    )
    .unwrap();
    let mut schemas = Schemas::default();
    let lex = Lexicon::open(&paths, &mut schemas);
    let exp = schemas.expand_input_by_schema("nihao", "quanpin");
    let candidates = lex.translate(&exp, "nihao", false, &schemas);
    assert_eq!(candidates[0].text, "你好");
    assert!((candidates[0].score - 173.49).abs() < 0.001);
    assert_eq!(candidates[0].source, "sqlite_lexicon");
    let dag: Vec<_> = candidates
        .iter()
        .filter(|c| c.source == "sentence_dag")
        .map(|c| (c.text.as_str(), c.consumed_syllables))
        .collect();
    assert_eq!(dag, [("你号", 2), ("尼好", 2), ("尼号", 2)]);
    let progressive: Vec<_> = candidates
        .iter()
        .filter(|c| c.consumed_syllables == 1)
        .map(|c| (c.text.as_str(), c.comment.as_str()))
        .collect();
    assert_eq!(progressive, [("你", "a"), ("尼", "b")]);
    if let Some(reference) = env::var_os("NEXIME_WINDOWS_RANKING_REFERENCE") {
        let output = std::process::Command::new(reference)
            .args([&paths.rime_base_db, &paths.single_chars_json])
            .output()
            .unwrap();
        assert!(output.status.success());
        let cpp: Vec<nexime_windows_engine::protocol::CandidateItem> =
            serde_json::from_slice(&output.stdout).unwrap();
        let stable = |items: &[nexime_windows_engine::protocol::CandidateItem]| {
            items
                .iter()
                .filter(|c| c.source != "sentence_dag")
                .map(|c| {
                    (
                        c.text.clone(),
                        c.source.clone(),
                        c.score,
                        c.consumed_syllables,
                        c.comment.clone(),
                    )
                })
                .collect::<Vec<_>>()
        };
        assert_eq!(stable(&candidates), stable(&cpp));
        let cpp_dag: Vec<_> = cpp
            .iter()
            .filter(|c| c.source == "sentence_dag")
            .map(|c| c.text.as_str())
            .collect();
        assert!(cpp_dag.len() < dag.len());
        println!("Windows Phase 0 exact/progressive parity; C++ DAG {cpp_dag:?}, Rust DAG {dag:?}");
    }
    drop(lex);
    fs::remove_dir_all(dir).unwrap();
}
