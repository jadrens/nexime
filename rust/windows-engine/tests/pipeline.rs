use nexime_windows_engine::{
    config::UserConfig,
    inference::{Inference, Prediction, PredictionRequest},
    lexicon::LexiconPaths,
    llm_next_suggest::{HttpRequest, HttpResponse, Transport},
    pipe::dispatch_command,
    pipeline::{Engine, Pipeline},
    plugin::PluginManager,
    protocol::*,
    user_dict::UserDict,
};
use std::{env, fs, path::Path, time::Duration};

#[test]
fn evicts_one_session_at_capacity_without_reviving_its_async_token() {
    let dir = env::temp_dir().join(format!(
        "nexime-windows-session-limit-{}",
        std::process::id()
    ));
    fs::create_dir(&dir).unwrap();
    let mut engine = Pipeline::new(
        UserConfig {
            schema_id: "quanpin".into(),
            ..Default::default()
        },
        &LexiconPaths::default(),
        UserDict::default(),
        PluginManager::open(&dir, None),
    );
    let key = |i: usize, sym| KeyEventRequest {
        ic: i.to_string(),
        sym,
        ..Default::default()
    };
    let tokens: Vec<_> = (0..128)
        .map(|i| {
            assert!(!engine.handle_key(&key(i, 'n' as u32), 0).preedit.is_empty());
            engine.composition_token().unwrap()
        })
        .collect();
    for i in 0..128 {
        assert!(!engine.handle_key(&key(i, 0), 0).preedit.is_empty());
    }
    engine.handle_key(&key(128, 0), 0);
    let (i, stale) = tokens
        .iter()
        .enumerate()
        .find(|(i, _)| engine.handle_key(&key(*i, 0), 0).preedit.is_empty())
        .expect("creating a 129th session should evict an existing session");
    engine.handle_key(&key(i, 'n' as u32), 0);
    let candidates = || {
        vec![CandidateItem {
            id: "prediction".into(),
            text: "你".into(),
            ..Default::default()
        }]
    };
    assert!(engine
        .publish_async(stale, "qwen_daemon", candidates())
        .is_none());
    let current = engine.composition_token().unwrap();
    assert!(engine
        .publish_async(&current, "qwen_daemon", candidates())
        .is_some());
    fs::remove_dir_all(dir).unwrap();
}

#[test]
fn async_updates_preserve_primary_row_and_reject_stale_and_private_work() {
    let dir = env::temp_dir().join(format!("nexime-windows-pipeline-{}", std::process::id()));
    fs::create_dir(&dir).unwrap();
    let paths = LexiconPaths {
        single_chars_json: dir.join("chars.json"),
        ..Default::default()
    };
    fs::write(
        &paths.single_chars_json,
        r#"{"ni":[["你",100],["尼",50]],"hao":[["好",100]]}"#,
    )
    .unwrap();
    let mut dictionary = UserDict::default();
    assert!(dictionary.open(Path::new(":memory:")));
    let mut engine = Pipeline::new(
        UserConfig {
            schema_id: "quanpin".into(),
            ..Default::default()
        },
        &paths,
        dictionary,
        PluginManager::open(&dir, None),
    );
    engine.config.llm_suggest.enabled = true;
    let key = |sym| KeyEventRequest {
        ic: "editor".into(),
        sym,
        ..Default::default()
    };
    let candidates = |value: &str| {
        vec![CandidateItem {
            id: value.into(),
            text: value.into(),
            ..Default::default()
        }]
    };
    let mut now = 0;
    for ch in "nihao".chars() {
        now += 1;
        assert!(engine.handle_key(&key(ch as u32), now).handled);
    }
    let initial = engine.handle_key(&key(SYM_RIGHT), now);
    assert!(!initial.reserve_async_row);
    let token = engine.composition_token().unwrap();
    let cloud = engine
        .publish_async(&token, "cloud_pinyin", candidates("你好"))
        .unwrap();
    assert_eq!(cloud.page_candidates, initial.page_candidates);
    assert_eq!(cloud.cursor_in_page, initial.cursor_in_page);
    assert_eq!(engine.handle_key(&key(SYM_DOWN), now).async_cursor, 0);
    let ai = engine
        .publish_async(&token, "qwen_daemon", candidates("你好呀"))
        .unwrap();
    assert_eq!(ai.async_cursor, 0);
    assert_eq!(ai.page_candidates, initial.page_candidates);
    assert_eq!(ai.async_candidates.len(), 2);
    assert_eq!(
        engine.handle_key(&key(SYM_UP), now).cursor_in_page,
        initial.cursor_in_page
    );
    let partial = engine.handle_key(&key(SYM_SPACE), now);
    assert_eq!(partial.commit, "尼");
    assert_eq!(partial.preedit, "hao");
    assert!(engine
        .publish_async(&token, "qwen_daemon", candidates("旧"))
        .is_none());
    let token = engine.composition_token().unwrap();
    let private = KeyEventRequest {
        private_mode: true,
        is_release: true,
        ..key(SYM_SPACE)
    };
    assert!(engine.handle_key(&private, now).async_candidates.is_empty());
    assert!(engine.composition_token().is_none());
    assert!(engine
        .publish_async(&token, "cloud_pinyin", candidates("私密"))
        .is_none());
    engine.reset("editor");
    assert!(engine.composition_token().is_none());
    let schema = engine.handle_key(&key(SYM_F4), now);
    assert_eq!(schema.preedit, "/schema");
    assert_eq!(engine.handle_key(&key('2' as u32), now).commit, "");
    assert_eq!(engine.config.schema_id, "xiaohe");
    engine.config.schema_id = "quanpin".into();
    for ch in "ni".chars() {
        assert!(engine.handle_key(&key(ch as u32), now).handled);
    }
    let ctrl_g = KeyEventRequest {
        states: MOD_CTRL,
        ..key('g' as u32)
    };
    assert!(!engine.handle_key(&ctrl_g, now).visible);
    for ch in "ni".chars() {
        assert!(engine.handle_key(&key(ch as u32), now).handled);
    }
    assert_eq!(engine.handle_key(&key(SYM_SPACE), now).commit, "你");
    let token = engine.composition_token().unwrap();
    let continuation = engine
        .publish_async(&token, "llm_next", candidates("好"))
        .unwrap();
    assert!(continuation.visible);
    assert!(continuation.preedit.is_empty());
    assert_eq!(engine.handle_key(&key(SYM_DOWN), now).async_cursor, 0);
    assert_eq!(engine.handle_key(&key(SYM_RETURN), now).commit, "好");
    assert_eq!(engine.active_context().as_deref(), Some("尼你好"));
    assert_eq!(engine.handle_key(&key('"' as u32), now).commit, "“");
    for ch in "ni".chars() {
        engine.handle_key(&key(ch as u32), now);
    }
    assert_eq!(engine.handle_key(&key('"' as u32), now).commit, "你”");
    let decimal = KeyEventRequest {
        ctx: "3".into(),
        ..key('.' as u32)
    };
    assert!(!engine.handle_key(&decimal, now).handled);
    assert_eq!(engine.active_context().as_deref(), Some("3."));
    let password = KeyEventRequest {
        password: true,
        ctx: "secret".into(),
        ..key('7' as u32)
    };
    assert!(!engine.handle_key(&password, now).handled);
    assert!(engine.active_context().is_none());
    engine.handle_key(&key(SYM_RETURN), now);
    assert_eq!(engine.active_context().as_deref(), Some("3."));
    for ch in "/sys".chars() {
        engine.handle_key(&key(ch as u32), now);
    }
    let system = engine.handle_key(&key(0), now);
    assert_eq!(
        system
            .page_candidates
            .iter()
            .map(|c| c.id.as_str())
            .collect::<Vec<_>>(),
        ["sys_ram", "sys_cpu", "sys_ime"]
    );
    assert_eq!(
        engine.handle_key(&key(SYM_RETURN), now).commit,
        system.page_candidates[0].text
    );
    for ch in "/date".chars() {
        engine.handle_key(&key(ch as u32), now);
    }
    let date = engine.handle_key(&key(0), now);
    assert_eq!(date.page_candidates[0].id, "date_ymd");
    assert!(date.page_candidates[3].text.ends_with('Z'));
    assert_eq!(
        engine.handle_key(&key(SYM_SPACE), now).commit,
        date.page_candidates[0].text
    );
    for ch in "/ui".chars() {
        engine.handle_key(&key(ch as u32), now);
    }
    assert!(engine.handle_key(&key('3' as u32), now).commit.is_empty());
    assert!((engine.config.ui_scale - 1.12).abs() < f64::EPSILON);
    for ch in "=2^10 + sqrt(144)".chars() {
        engine.handle_key(&key(ch as u32), now);
    }
    let calc = engine.handle_key(&key(0), now);
    assert_eq!(calc.page_candidates[0].text, "1036");
    assert_eq!(calc.page_candidates[2].text, "0x40C");
    assert_eq!(engine.handle_key(&key(SYM_RETURN), now).commit, "1036");
    for ch in "/calc 1/0".chars() {
        engine.handle_key(&key(ch as u32), now);
    }
    assert_eq!(
        engine.handle_key(&key(0), now).page_candidates[0].id,
        "calc_err"
    );
    assert!(engine.handle_key(&key(SYM_RETURN), now).commit.is_empty());
    fs::remove_dir_all(dir).unwrap();
}

struct Continuation;

impl Transport for Continuation {
    fn post(&self, _: &HttpRequest, _: &dyn Fn() -> bool) -> HttpResponse {
        HttpResponse {
            ok: true,
            status_code: 200,
            body: r#"["真不错"]"#.as_bytes().to_vec(),
            ..Default::default()
        }
    }
}

struct Predictor;

impl Inference for Predictor {
    fn wake(&mut self) {}

    fn predict(
        &mut self,
        request: &PredictionRequest,
        cancelled: &dyn Fn() -> bool,
    ) -> Option<Prediction> {
        assert!(!cancelled());
        assert_eq!(request.schema_id, "quanpin");
        assert_eq!(request.raw_pinyin, "ni'hao");
        Some(Prediction {
            candidates: vec!["invalid".into(), "你好".into()],
            latency_ms: 12.0,
        })
    }
}

#[test]
fn injected_prediction_runs_off_thread_and_joins_the_async_row() {
    let dir = env::temp_dir().join(format!("nexime-windows-inference-{}", std::process::id()));
    fs::create_dir(&dir).unwrap();
    let mut config = UserConfig {
        schema_id: "quanpin".into(),
        ai_debounce_ms: 100,
        ..Default::default()
    };
    config.cloud_pinyin.enabled = false;
    let pipeline = Pipeline::new(
        config,
        &LexiconPaths::default(),
        UserDict::default(),
        PluginManager::open(&dir, None),
    );
    let cloud = |_: &str, _: &str, _: &dyn Fn() -> bool| None;
    let (mut engine, updates) = Engine::new(pipeline, cloud, Continuation);
    let key = KeyEventRequest {
        ic: "editor".into(),
        sym: 'n' as u32,
        ..Default::default()
    };
    assert!(!engine.handle_key(&key, 0).reserve_async_row);
    engine.reset("editor");
    let mut engine = engine.with_inference(Predictor);
    let mut reply = KeyReply::default();
    for ch in "nihao".chars() {
        reply = engine.handle_key(
            &KeyEventRequest {
                ic: "editor".into(),
                sym: ch as u32,
                ..Default::default()
            },
            0,
        );
    }
    let update = updates.recv_timeout(Duration::from_secs(3)).unwrap();
    assert!(reply.reserve_async_row);
    assert!(reply.async_candidates.is_empty());
    assert!(update.reserve_async_row);
    assert_eq!(update.page_candidates, reply.page_candidates);
    assert!(update.ai_refined);
    assert!((update.ai_latency_ms - 12.0).abs() < f64::EPSILON);
    assert_eq!(update.async_candidates.len(), 1);
    assert_eq!(update.async_candidates[0].text, "你好");
    assert_eq!(update.async_candidates[0].source, "qwen_daemon");
    drop(engine);
    fs::remove_dir_all(dir).unwrap();
}

#[cfg(windows)]
#[test]
fn serves_native_command_and_event_pipes_until_quit() {
    use nexime_windows_engine::pipe::{connect, PipeServer};
    use serde_json::json;

    let id = std::process::id();
    let dir = env::temp_dir().join(format!("nexime-windows-server-{id}"));
    fs::create_dir(&dir).unwrap();
    let pipeline = Pipeline::new(
        UserConfig::default(),
        &LexiconPaths::default(),
        UserDict::default(),
        PluginManager::open(&dir, None),
    );
    let (engine, updates) = Engine::winhttp(pipeline);
    let mut server = PipeServer::start(id, engine, updates).unwrap();
    let mut commands = connect(&cmd_pipe_name(id), 500).unwrap();
    let mut events = connect(&evt_pipe_name(id), 500).unwrap();
    commands.write(&json!({"type":"ping"})).unwrap();
    events.write(&json!({"type":"subscribe_events"})).unwrap();
    let read = |wire: &mut nexime_windows_engine::pipe::JsonLines<fs::File>| {
        serde_json::from_str::<serde_json::Value>(&wire.read().unwrap().unwrap()).unwrap()
    };
    assert_eq!(read(&mut commands)["type"], "pong");
    assert_eq!(read(&mut events)["type"], "subscribed");
    server.broadcast_commit("editor", "你好");
    assert_eq!(
        read(&mut events),
        json!({"type":"commit", "ic":"editor", "text":"你好"})
    );
    commands.write(&json!({"type":"quit"})).unwrap();
    assert_eq!(read(&mut commands)["type"], "ack");
    server.stop();
    assert!(!server.is_running());
    fs::remove_dir_all(dir).unwrap();
}

#[test]
fn debounces_and_delivers_cloud_and_continuation_worker_updates() {
    let dir = env::temp_dir().join(format!("nexime-windows-workers-{}", std::process::id()));
    fs::create_dir(&dir).unwrap();
    let mut config = UserConfig {
        schema_id: "quanpin".into(),
        ..Default::default()
    };
    config.cloud_pinyin.provider = "baidu".into();
    config.llm_suggest.enabled = true;
    config.llm_suggest.api_key = "fixture-key".into();
    let pipeline = Pipeline::new(
        config,
        &LexiconPaths::default(),
        UserDict::default(),
        PluginManager::open(&dir, None),
    );
    let cloud = |host: &str, url: &str, _: &dyn Fn() -> bool| {
        assert_eq!(host, "www.baidu.com");
        assert!(url.ends_with("wd=nihao"), "{url}");
        Some(r#"{"g":[{"q":"你好"}]}"#.into())
    };
    let (mut engine, updates) = Engine::new(pipeline, cloud, Continuation);
    let key = |sym| KeyEventRequest {
        ic: "editor".into(),
        sym,
        ..Default::default()
    };
    assert!(!engine.handle_key(&key(0), 0).reserve_async_row);
    let mut initial = KeyReply::default();
    for ch in "nihao".chars() {
        initial = engine.handle_key(&key(ch as u32), 0);
    }
    assert!(initial.reserve_async_row);
    assert!(initial.async_candidates.is_empty());
    assert_eq!(initial.wire_message("key_reply")["reserveAsyncRow"], true);
    let cloud = updates.recv_timeout(Duration::from_secs(3)).unwrap();
    assert_eq!(cloud.page_candidates, initial.page_candidates);
    assert_eq!(cloud.wire_message("state_update")["reserveAsyncRow"], true);
    assert_eq!(cloud.async_candidates[0].text, "你好");
    let shift = |sym, is_release| KeyEventRequest {
        is_release,
        states: if is_release { MOD_SHIFT } else { 0 },
        ..key(sym)
    };
    for (sym, before, after) in [(SYM_SHIFT_L, -1, 0), (SYM_SHIFT_R, 0, -1)] {
        let down = engine.handle_key(&shift(sym, false), 100);
        assert!(!down.handled);
        assert_eq!(down.async_cursor, before);
        let up = engine.handle_key(&shift(sym, true), 400);
        assert!(up.handled);
        assert!(up.commit.is_empty());
        assert_eq!(up.preedit, cloud.preedit);
        assert_eq!(up.sub_mode, cloud.sub_mode);
        assert_eq!(up.page_candidates, cloud.page_candidates);
        assert_eq!(up.cursor_in_page, cloud.cursor_in_page);
        assert_eq!(up.async_cursor, after);
    }
    for (press, release, elapsed) in [
        (SYM_SHIFT_L, SYM_SHIFT_R, 50),
        (SYM_SHIFT_R, SYM_SHIFT_R, 301),
    ] {
        engine.handle_key(&shift(press, false), 500);
        let up = engine.handle_key(&shift(release, true), 500 + elapsed);
        assert!(!up.handled);
        assert_eq!(up.async_cursor, -1);
        assert_eq!(up.sub_mode, "中");
    }
    engine.handle_key(&shift(SYM_SHIFT_L, false), 1000);
    engine.handle_key(&shift(SYM_SHIFT_R, false), 1010);
    assert!(!engine.handle_key(&shift(SYM_SHIFT_R, true), 1020).handled);
    engine.handle_key(&shift(SYM_SHIFT_L, false), 1030);
    engine.handle_key(
        &KeyEventRequest {
            is_release: true,
            ..key('A' as u32)
        },
        1040,
    );
    assert!(!engine.handle_key(&shift(SYM_SHIFT_L, true), 1050).handled);
    let message = |id: &str| {
        serde_json::json!({
            "type": "select_candidate", "ic": "editor", "global_index": 0, "asyncId": id,
        })
        .to_string()
    };
    let (stale, _) = dispatch_command(&mut engine, &message("stale"), 0);
    assert_eq!(stale["handled"], false);
    let (selected, _) = dispatch_command(&mut engine, &message(&cloud.async_candidates[0].id), 0);
    assert_eq!(selected["commit"], "你好");
    let continuation = updates.recv_timeout(Duration::from_secs(3)).unwrap();
    assert!(continuation.ai_refined);
    assert!(!continuation.reserve_async_row);
    assert_eq!(continuation.async_candidates[0].text, "真不错");
    engine.handle_key(&key(SYM_DOWN), 0);
    assert_eq!(engine.handle_key(&key(SYM_RETURN), 0).commit, "真不错");
    let privacy_change = KeyEventRequest {
        private_mode: true,
        ..key(SYM_TAB)
    };
    engine.handle_key(&privacy_change, 0);
    let private = engine.handle_key(
        &KeyEventRequest {
            sym: 'n' as u32,
            ..privacy_change
        },
        0,
    );
    assert!(private.visible);
    assert!(!private.reserve_async_row);
    assert!(updates.recv_timeout(Duration::from_millis(400)).is_err());
    engine.reset("editor");
    let (reply, _) = dispatch_command(
        &mut engine,
        r#"{"type":"key_event","ic":"editor","key":"n"}"#,
        0,
    );
    assert_eq!(reply["preedit"], "n");
    let (reply, _) = dispatch_command(
        &mut engine,
        r#"{"type":"reset","ic":"editor","reason":"switch_im"}"#,
        0,
    );
    assert_eq!(reply["commit"], "n");
    let placeholder = engine.handle_key(&key('n' as u32), 1100);
    assert!(placeholder.reserve_async_row && placeholder.async_candidates.is_empty());
    engine.handle_key(&shift(SYM_SHIFT_L, false), 1110);
    let english = engine.handle_key(&shift(SYM_SHIFT_L, true), 1150);
    assert_eq!(english.commit, "n");
    assert_eq!(english.sub_mode, "En");
    assert!(!english.reserve_async_row);
    engine.handle_key(&shift(SYM_SHIFT_R, false), 1200);
    let chinese = engine.handle_key(&shift(SYM_SHIFT_R, true), 1250);
    assert_eq!(chinese.sub_mode, "中");
    assert!(!chinese.reserve_async_row);
    let (reply, quit) = dispatch_command(&mut engine, r#"{"type":"quit"}"#, 0);
    assert!(quit);
    assert_eq!(reply["type"], "ack");
    drop(engine);
    fs::remove_dir_all(dir).unwrap();
}
