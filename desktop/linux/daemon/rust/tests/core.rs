use std::fs;
use std::io::{BufRead, BufReader, Write};
use std::os::unix::fs::PermissionsExt;
use std::os::unix::net::UnixStream;
use std::path::{Path, PathBuf};
use std::process::Command;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::Arc;
use std::time::{Duration, Instant};

use nexime_daemon::lexicon::Lexicon;
use nexime_daemon::pinyin::{segment_chiboard_keys, segment_pinyin};
use nexime_daemon::predict::Engine;
use nexime_daemon::protocol::{socket, Server, MAX_LINE};
use serde_json::{json, Value};

const WORD: &str = "黎曼猜想是最科学的";
const EXACT: &str = "li'man'cai'xiang'shi'zui'ke'xue'de";
const FUZZY: &str = "li'man'cai'xian'si'zui'ke'xue'de";
const LN: &str = "ni'man'cai'xiang'shi'zui'ke'xue'de";

struct Fixture(PathBuf);

impl Fixture {
    fn new() -> Self {
        static NEXT: AtomicU64 = AtomicU64::new(0);
        let path = std::env::temp_dir().join(format!(
            "nexime-rust-test-{}-{}",
            std::process::id(),
            NEXT.fetch_add(1, Ordering::Relaxed)
        ));
        fs::create_dir(&path).unwrap();
        let fixture = Self(path);
        fs::write(fixture.typo(), r#"{"syllables":["li","ni","man","mian","cai","xiang","xian","shi","si","zui","ke","xue","de"], "reverse_typo_by_true":{"mian":[["man",1.65]]}}"#).unwrap();
        rusqlite::Connection::open(fixture.db())
            .unwrap()
            .execute_batch(include_str!("lexicon.sql"))
            .unwrap();
        fixture
    }

    fn db(&self) -> PathBuf {
        self.0.join("lexicon.sqlite")
    }
    fn typo(&self) -> PathBuf {
        self.0.join("typo_graph.json")
    }
    fn lex(&self) -> Lexicon {
        Lexicon::open(Some(&self.db()), &self.typo()).unwrap()
    }
}

impl Drop for Fixture {
    fn drop(&mut self) {
        let _ = fs::remove_dir_all(&self.0);
    }
}

#[test]
fn ranks_exact_fuzzy_and_ln_dag_paths() {
    let fixture = Fixture::new();
    let lex = fixture.lex();
    for (query, fuzzy) in [(EXACT, false), (FUZZY, true), (LN, true)] {
        let segs = segment_pinyin(query, lex.syllables());
        assert_eq!(segs.len(), 9);
        assert!(lex
            .recall(query, &segs, 20)
            .iter()
            .any(|r| r.word == WORD && (r.fuzzy_penalty > 0.0) == fuzzy));
    }
    let segs = segment_pinyin(EXACT, lex.syllables());
    let boost = lex.lookup_subspan_boost(WORD, &segs);
    for alternate in ["粒慢猜想是最科学的", "粒棉才像是最科学的"] {
        assert!(boost > lex.lookup_subspan_boost(alternate, &segs) + 4.0);
    }
    assert_eq!(lex.match_pinyin_to_hanzi_fuzzy(WORD, FUZZY), Some(3.2));
    assert_eq!(
        lex.match_pinyin_to_hanzi_typo("棉", "man", 1, "quanpin")
            .typo_cost,
        1.65
    );
    assert!(
        !lex.match_pinyin_to_hanzi_typo("棉", "man", 0, "quanpin")
            .matched
    );
    assert_eq!(lex.match_pinyin_to_hanzi("黎曼", "lm").n_abbrevs, 2);
}

#[test]
fn handles_json_lines_and_cancels_disconnected_requests() {
    let fixture = Fixture::new();
    let server = Server::new(Engine::lexicon_only(fixture.lex()), None);
    let stop = AtomicBool::new(false);
    assert!(server.reply(br#"{"py":"man"}"#, &|| true).is_none());
    let (mut client, connection) = UnixStream::pair().unwrap();
    std::thread::scope(|scope| {
        scope.spawn(|| socket::client(&server, connection, &stop).unwrap());
        let read = BufReader::new(client.try_clone().unwrap());
        let request = concat!(
            "\r\n",
            "{\"op\":\"ping\",\"req_id\":7}\r\n",
            "{\"py\":\"limancaixiang\",\"top_k\":1,\"req_id\":\"first\"}\n",
            "{\"top_k\":\"2\",\"req_id\":8}\n",
            "{\"op\":\"warmup\"}\n",
            "{\"op\":\"sleep\"}\n",
            "{\"op\":\"clear_cache\"}\n"
        );
        client.write_all(request.as_bytes()).unwrap();
        client.write_all(&vec![b'x'; MAX_LINE + 1]).unwrap();
        let mut replies = read
            .lines()
            .take(8)
            .map(|line| serde_json::from_str::<Value>(&line.unwrap()).unwrap());
        let ping = replies.next().unwrap();
        assert_eq!(ping["req_id"], 7);
        assert_eq!(ping["sleeping"], true);
        let predict = replies.next().unwrap();
        assert_eq!(predict["req_id"], "first");
        assert_eq!(predict["candidates"], json!(["黎曼猜想"]));
        assert_eq!(
            replies.next().unwrap(),
            json!({"ok":false,"req_id":8,"error":"Field 'top_k' must be an integer"})
        );
        assert_eq!(replies.next().unwrap()["error"], "Failed to wake model");
        assert_eq!(replies.next().unwrap()["sleeping"], true);
        assert_eq!(replies.next().unwrap(), json!({"ok":true}));
        assert_eq!(
            replies.next().unwrap()["error"],
            "Request line exceeds maximum size"
        );
    });
}

#[test]
fn serves_on_owner_only_socket_and_removes_it_on_shutdown() {
    let fixture = Fixture::new();
    let path = fixture.0.join("daemon.sock");
    let stop = Arc::new(AtomicBool::new(false));
    let server = Arc::new(Server::new(Engine::lexicon_only(fixture.lex()), None));
    std::thread::scope(|scope| {
        let worker_stop = Arc::clone(&stop);
        let path = &path;
        let worker = scope.spawn(move || socket::serve(path, server, worker_stop));
        let deadline = Instant::now() + Duration::from_secs(2);
        let connection = loop {
            match UnixStream::connect(path) {
                Ok(socket) => break Ok(socket),
                Err(error) if worker.is_finished() || Instant::now() >= deadline => {
                    break Err(error)
                }
                Err(_) => std::thread::sleep(Duration::from_millis(10)),
            }
        };
        let permissions = fs::metadata(path).map(|metadata| metadata.permissions().mode() & 0o777);
        stop.store(true, Ordering::Relaxed);
        worker.join().unwrap().unwrap();
        connection.unwrap();
        assert_eq!(permissions.unwrap(), 0o600);
        assert!(!path.exists());
    });
}

#[test]
#[ignore = "run via desktop/linux/daemon/rust/parity.sh with a compiled C++ reference"]
fn matches_cpp_reference() {
    let fixture = Fixture::new();
    let lex = fixture.lex();
    let reference =
        std::env::var_os("NEXIME_CPP_PARITY").expect("run desktop/linux/daemon/rust/parity.sh");
    let result = Command::new(Path::new(&reference))
        .arg(fixture.db())
        .arg(fixture.typo())
        .output()
        .unwrap();
    assert!(
        result.status.success(),
        "{}",
        String::from_utf8_lossy(&result.stderr)
    );
    let cpp: Value = serde_json::from_slice(&result.stdout).unwrap();
    for py in ["limancaixiang", EXACT, FUZZY, LN, "lm", "2026", "lÜ'an"] {
        let segments = segment_pinyin(py, lex.syllables());
        let recalled = lex.recall(py, &segments, 20);
        let expected = &cpp[py];
        assert_eq!(json!(segments), expected["segments"], "{py}");
        // C++ collapses its endpoint's beam to one path. Compare the score of
        // that same path on fuzzy inputs, where Rust can retain a better recall.
        let found = if matches!(py, FUZZY | LN) {
            let reference = expected["first"]["word"].as_str().unwrap();
            let item = recalled.iter().find(|r| r.word == reference);
            assert!(item.is_some(), "missing C++ recall for {py}: {reference}");
            item
        } else {
            recalled.first()
        };
        let first = json!(found);
        assert_eq!(first["word"], expected["first"]["word"], "{py}");
        assert_eq!(first["source"], expected["first"]["source"], "{py}");
        assert_eq!(first["n_abbrevs"], expected["first"]["n_abbrevs"], "{py}");
        assert!(
            (first["boost"].as_f64().unwrap_or_default()
                - expected["first"]["boost"].as_f64().unwrap_or_default())
            .abs()
                < 1e-9,
            "{py}"
        );
        assert!(
            (first["fuzzy_penalty"].as_f64().unwrap_or_default()
                - expected["first"]["fuzzy_penalty"]
                    .as_f64()
                    .unwrap_or_default())
            .abs()
                < 1e-9,
            "{py}"
        );
        assert!(
            (lex.lookup_subspan_boost(WORD, &segments) - expected["subspan"].as_f64().unwrap())
                .abs()
                < 1e-9,
            "{py}"
        );
        assert_eq!(
            lex.match_pinyin_to_hanzi(WORD, py).matched,
            expected["exact"],
            "{py}"
        );
        assert_eq!(
            json!(lex.match_pinyin_to_hanzi_fuzzy(WORD, py)),
            expected["fuzzy"],
            "{py}"
        );
    }
    assert_eq!(
        json!(segment_chiboard_keys("  Nü'er, api 2026. ")),
        cpp["chiboard"]
    );
    for (scheme, cases) in cpp["typos"].as_object().unwrap() {
        for (py, expected) in cases.as_object().unwrap() {
            let found = lex.match_pinyin_to_hanzi_typo("棉", py, 2, scheme);
            assert_eq!(
                json!([found.matched, found.n_abbrevs, found.typo_cost]),
                *expected,
                "{scheme} {py}"
            );
        }
    }
}
