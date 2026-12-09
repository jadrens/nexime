use nexime_windows_engine::schemas::{should_consume_semicolon_as_shuangpin, Schemas, ALL_SCHEMAS};
use serde_json::{json, Value};

#[test]
fn expands_double_pinyin_and_auxiliary_filters() {
    let schemas = Schemas::default();
    let result = schemas.expand_input_by_schema("n;hk[Z9", "microsoft");
    assert_eq!(result.syllables, ["ning", "hao"]);
    assert_eq!(result.expanded_pinyin, "ning'hao");
    assert_eq!(result.display_preedit, "ning'hao[z");
    assert_eq!(result.inline_preedit, "n; hk[z");
    assert_eq!(result.spans[1].raw_end, 7);
    assert_eq!(
        schemas.delete_previous_syllable("n;hk[Z9", "microsoft"),
        "n;hk"
    );
    assert_eq!(schemas.delete_previous_syllable("n;hk'", "microsoft"), "n;");
    assert!(should_consume_semicolon_as_shuangpin("hcn", "microsoft"));
    assert!(!should_consume_semicolon_as_shuangpin("U4e2d", "microsoft"));
}

#[test]
#[ignore = "run with the compiled C++ Windows schema reference"]
fn matches_cpp_schema_reference() {
    use std::io::{BufRead, BufReader, Write};
    use std::process::{Command, Stdio};

    let reference = std::env::var_os("NEXIME_WINDOWS_SCHEMA_REFERENCE").unwrap();
    let mut child = Command::new(reference)
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .spawn()
        .unwrap();
    let mut input = child.stdin.take().unwrap();
    let mut output = BufReader::new(child.stdout.take().unwrap());
    let schemas = Schemas::default();
    let mut cases = vec![
        "",
        "'",
        "''",
        "'xhc'",
        "Zhōng",
        "NÜ",
        "nü''haO",
        "xi'an",
        "xuexiao",
        "nue",
        "nihao",
        "N;hc",
        "ni'",
        "n;hc[ABC9",
        "n;hc[A9",
        "n;hc'",
        "n;hc;",
        "ni;;",
        "xhfzvn",
        "jttqvhhc",
        "U4e2d",
        "R1",
        "R.",
        "/wiki  test  ",
        "=15 + 2",
        "𠀀",
        "[ah",
        "'[ah",
        "pk'ap[AB",
    ]
    .into_iter()
    .map(str::to_owned)
    .collect::<Vec<_>>();
    for a in b'a'..=b'z' {
        cases.push(char::from(a).to_string());
        cases.extend(
            (b'a'..=b'z')
                .chain(*b";")
                .map(|b| format!("{}{}", char::from(a), char::from(b))),
        );
    }
    let mut line = String::new();
    for id in ALL_SCHEMAS.iter().map(|s| s.id).chain(["unknown"]) {
        for raw in &cases {
            writeln!(input, "{}", json!([id, raw])).unwrap();
            line.clear();
            assert!(output.read_line(&mut line).unwrap() > 0);
            let expected: Value = serde_json::from_str(&line).unwrap();
            assert_eq!(
                json!({
                    "expansion": schemas.expand_input_by_schema(raw, id),
                    "consumes_semicolon": should_consume_semicolon_as_shuangpin(raw, id),
                    "after_delete": schemas.delete_previous_syllable(raw, id),
                }),
                expected,
                "{id}: {raw}"
            );
        }
    }
    drop(input);
    assert!(child.wait().unwrap().success());
    println!(
        "Compared {} Windows schema inputs",
        cases.len() * (ALL_SCHEMAS.len() + 1)
    );
}
