use std::sync::{
    atomic::{AtomicBool, AtomicI64, AtomicUsize, Ordering::Relaxed},
    Arc,
};

use nexime_windows_engine::config::LlmSuggestConfig;
use nexime_windows_engine::llm_next_suggest::{
    normalize_chat_completions_url as normalize, HttpRequest, HttpResponse, LlmNextSuggester,
    Transport,
};

#[derive(Default)]
struct Mock {
    calls: AtomicUsize,
    failure: AtomicBool,
}

struct MockTransport(Arc<Mock>);

impl Transport for MockTransport {
    fn post(&self, req: &HttpRequest, _: &dyn Fn() -> bool) -> HttpResponse {
        self.0.calls.fetch_add(1, Relaxed);
        assert_eq!(req.url, "https://api.openai.com/v1/chat/completions");
        assert_eq!(req.timeout_ms, 300);
        assert_eq!(req.api_key, "fixture-key");
        if self.0.failure.load(Relaxed) {
            return HttpResponse::default();
        }
        HttpResponse {
            ok: true,
            status_code: 200,
            body: r#"["真不错","怎么样"]"#.as_bytes().to_vec(),
            ..HttpResponse::default()
        }
    }
}

#[test]
fn normalizes_cloud_and_local_endpoints_and_rejects_public_http() {
    for (input, expected) in [
        (
            "https://API.OpenAI.com:443/v1/",
            "https://api.openai.com/v1/chat/completions",
        ),
        (
            "https://api.deepseek.com",
            "https://api.deepseek.com/v1/chat/completions",
        ),
        (
            "http://127.0.0.1:11434",
            "http://127.0.0.1:11434/v1/chat/completions",
        ),
        (
            "http://[::1]:11434/v1",
            "http://[::1]:11434/v1/chat/completions",
        ),
        (
            "http://192.168.1.50:8000/v1",
            "http://192.168.1.50:8000/v1/chat/completions",
        ),
        (
            "http://172.16.4.2:8080/v1",
            "http://172.16.4.2:8080/v1/chat/completions",
        ),
        (
            "http://localhost:8080/v1?x=1#frag",
            "http://localhost:8080/v1/chat/completions?x=1",
        ),
    ] {
        assert_eq!(normalize(input).as_deref(), Some(expected));
    }
    for input in [
        "http://api.openai.com/v1",
        "http://8.8.8.8:8080/v1",
        "http://172.32.0.1/v1",
        "http://0.0.0.0:8080/v1",
        "ftp://api.openai.com/v1",
        "https://user:pass@api.openai.com/v1",
        "https://api.openai.com/v1\r\nBad: 1",
        "",
    ] {
        assert_eq!(normalize(input), None, "{input}");
    }
}

#[test]
fn applies_lru_ttl_circuit_breaker_and_cancellation() {
    let transport = Arc::new(Mock::default());
    let now = Arc::new(AtomicI64::new(1_000_000));
    let clock = Arc::clone(&now);
    let engine = LlmNextSuggester::with_limits(
        MockTransport(Arc::clone(&transport)),
        move || clock.load(Relaxed),
        2,
        600_000,
        2,
        120_000,
    );
    engine.update_config(LlmSuggestConfig {
        enabled: true,
        api_key: " fixture-key ".into(),
        timeout_ms: 200,
        ..LlmSuggestConfig::default()
    });
    let fetch = |ctx| engine.fetch(ctx, &|| false, 6).0;
    let calls = || transport.calls.load(Relaxed);
    assert_eq!(fetch("今天天气"), ["真不错", "怎么样"]);
    assert_eq!(
        engine.fetch("今天天气", &|| false, 1),
        (vec!["真不错".into()], 0.0)
    );
    assert_eq!(calls(), 1);
    fetch("明天会议");
    fetch("今天天气");
    fetch("后天放假");
    fetch("明天会议");
    assert_eq!(calls(), 4);
    now.fetch_add(600_000, Relaxed);
    fetch("明天会议");
    assert_eq!(calls(), 5);
    transport.failure.store(true, Relaxed);
    assert!(engine.fetch("已取消", &|| true, 6).0.is_empty());
    assert_eq!(calls(), 5);
    assert!(fetch("失败一").is_empty());
    assert!(!engine.is_circuit_open());
    assert!(fetch("失败二").is_empty());
    assert!(engine.is_circuit_open());
    assert!(fetch("失败三").is_empty());
    assert_eq!(calls(), 7);
    now.fetch_add(120_000, Relaxed);
    transport.failure.store(false, Relaxed);
    assert_eq!(fetch("恢复成功"), ["真不错", "怎么样"]);
    assert_eq!(calls(), 8);
    assert!(!engine.is_circuit_open());
}

#[test]
fn replaces_debounced_requests_and_cancels_pending_callbacks() {
    use std::{sync::mpsc, time::Duration};

    use nexime_windows_engine::llm_next_suggest::AsyncSuggestions;

    let transport = Arc::new(Mock::default());
    let suggester = LlmNextSuggester::new(MockTransport(Arc::clone(&transport)));
    suggester.update_config(LlmSuggestConfig {
        enabled: true,
        api_key: "fixture-key".into(),
        timeout_ms: 300,
        ..LlmSuggestConfig::default()
    });
    let mut worker = AsyncSuggestions::new(Arc::new(suggester));
    let (tx, rx) = mpsc::channel();
    let sender = tx.clone();
    worker.request(
        "替换测试".into(),
        40,
        10_000,
        6,
        move |generation, items, _| {
            sender.send((generation, items)).unwrap();
        },
    );
    let sender = tx.clone();
    worker.request(
        "取消测试".into(),
        41,
        10_000,
        6,
        move |generation, items, _| {
            sender.send((generation, items)).unwrap();
        },
    );
    worker.cancel();
    worker.request(
        "异步测试".into(),
        42,
        10,
        6,
        move |generation, items, _| {
            tx.send((generation, items)).unwrap();
        },
    );
    assert_eq!(
        rx.recv_timeout(Duration::from_secs(2)).unwrap(),
        (42, vec!["真不错".into(), "怎么样".into()])
    );
    worker.shutdown();
    assert!(rx.try_recv().is_err());
    assert_eq!(transport.calls.load(Relaxed), 1);
}
