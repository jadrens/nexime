use std::{cell::RefCell, path::Path};

use nexime_windows_engine::{
    chinese_script::{normalize_candidate_script, normalize_chinese_script},
    cloud_pinyin::{lookup_cloud_pinyin, CloudTransport},
    config::UserConfig,
    protocol::{cmd_pipe_name, CandidateItem, KeyEventRequest, KeyReply},
    schemas::Schemas,
    user_dict::UserDict,
};
use serde_json::json;

#[test]
fn loads_legacy_settings_and_validates_cloud_defaults() {
    let cfg = UserConfig::from_json(&json!({
        "schema_id": "xiaohe", "schemaId": null, "uiScale": 9.9, "theme": "neon",
        "layout": "vertical", "pageSize": 2, "ai_threads": 0, "aiGpuLayers": 1100,
        "cloud_pinyin": { "provider": "google" },
        "llmSuggest": { "enabled": true, "model": "", "timeout_ms": 150 }
    }));
    assert_eq!(cfg.schema_id, "xiaohe");
    assert_eq!(cfg.ui_scale, 1.0);
    assert_eq!(cfg.theme, "auto");
    assert_eq!(cfg.layout, "vertical");
    assert_eq!(cfg.page_size, 6);
    assert_eq!(cfg.ai_threads, 1);
    assert_eq!(cfg.ai_gpu_layers, 999);
    assert_eq!(cfg.cloud_pinyin.provider, "google");
    assert!(cfg.cloud_pinyin.enabled);
    assert_eq!(cfg.llm_suggest.model, "gpt-4o-mini");
    assert_eq!(cfg.llm_suggest.timeout_ms, 300);
}

#[test]
fn matches_named_pipe_wire_defaults() {
    let request: KeyEventRequest = serde_json::from_value(json!({
        "ic": "a", "is_release": true, "cursor": {"x": 55}, "privateMode": true
    }))
    .unwrap();
    assert!(request.is_release && request.private_mode && request.cursor.valid);
    assert_eq!(request.cursor.x, 55);
    assert_eq!(request.cursor.h, 24);
    let missing: KeyEventRequest = serde_json::from_value(json!({})).unwrap();
    assert!(!missing.cursor.valid);
    assert_eq!(cmd_pipe_name(3), r"\\.\pipe\nexime-tsf-cmd-3");
    let wire = KeyReply {
        page_candidates: vec![CandidateItem {
            text: "先".into(),
            consumed_syllables: 2,
            ..CandidateItem::default()
        }],
        ..KeyReply::default()
    }
    .wire_message("key_reply");
    assert_eq!(wire["type"], "key_reply");
    assert_eq!(wire["asyncCursor"], -1);
    assert_eq!(wire["reserveAsyncRow"], false);
    assert!(
        !serde_json::from_value::<KeyReply>(json!({}))
            .unwrap()
            .reserve_async_row
    );
    assert_eq!(wire["candidates"][0]["consumedSyllables"], 2);
    assert!(wire["candidates"][0].get("action").is_none());
    assert!(wire.get("cursor").is_none());
}

#[test]
fn applies_opencc_phrases_but_leaves_single_character_fallback_alone() {
    assert_eq!(
        normalize_chinese_script("重庆长江大桥", "traditional"),
        "重慶長江大橋"
    );
    assert_eq!(
        normalize_chinese_script("重慶長江大橋", "simplified"),
        "重庆长江大桥"
    );
    let mut candidate = CandidateItem {
        text: "國".into(),
        source: "single_char".into(),
        ..CandidateItem::default()
    };
    normalize_candidate_script(&mut candidate, "simplified");
    assert_eq!(candidate.text, "國");
}

#[test]
fn user_dictionary_learns_exact_and_jianpin_and_respects_aux_filter() {
    let schemas = Schemas::default();
    let mut dict = UserDict::default();
    assert!(dict.open(Path::new(":memory:")));
    let syllables = ["ni".into(), "hao".into()];
    dict.record_commit(&syllables, " 你好 ");
    dict.record_commit(&syllables, "你好");
    let hits = dict.lookup("NI'HAO", true, 2, None, &schemas);
    assert_eq!(hits.len(), 1);
    assert_eq!(hits[0].id, "ud_0_你好");
    assert_eq!(hits[0].score, 199.0);
    assert_eq!(dict.lookup("nh", false, 2, None, &schemas)[0].text, "你好");
    assert!(dict
        .lookup("nihao", true, 2, Some("x"), &schemas)
        .is_empty());
    assert!(dict.delete_word("你好"));
    assert!(dict.lookup("nh", false, 2, None, &schemas).is_empty());
}

#[test]
fn cloud_tries_another_provider_when_local_words_remove_all_matches() {
    #[derive(Default)]
    struct Transport(RefCell<Vec<String>>);
    impl CloudTransport for Transport {
        fn get(&self, host: &str, path: &str, _: &dyn Fn() -> bool) -> Option<String> {
            self.0.borrow_mut().push(host.into());
            match host {
                "www.baidu.com" => Some(r#"{"g":[{"q":"西安"}]}"#.into()),
                "inputtools.google.com" => {
                    assert!(path.starts_with("/request?text=xi%27an&"));
                    Some(
                        r#"["SUCCESS",[["xi'an",["先","西","僖"],[],{"matched_length":[5,2,4]}]]]"#
                            .into(),
                    )
                }
                _ => None,
            }
        }
    }
    let transport = Transport::default();
    let out = lookup_cloud_pinyin(
        &transport,
        &|| false,
        "auto",
        &["xi".into(), "an".into()],
        true,
        |words| words.retain(|w| w.text != "西安"),
    );
    assert_eq!(
        *transport.0.borrow(),
        ["www.baidu.com", "api.bing.com", "inputtools.google.com"]
    );
    assert_eq!(
        out.iter()
            .map(|w| (w.text.as_str(), w.consumed_syllables))
            .collect::<Vec<_>>(),
        [("先", 2), ("西", 1)]
    );
}
