use std::fs;
use std::io::{self, Write};
use std::path::Path;

use serde::Serialize;
use serde_json::Value;

use crate::schemas::has_schema;

#[derive(Clone, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct LlmSuggestConfig {
    pub enabled: bool,
    pub base_url: String,
    pub api_key: String,
    pub model: String,
    pub timeout_ms: i32,
}

impl Default for LlmSuggestConfig {
    fn default() -> Self {
        Self {
            enabled: false,
            base_url: "https://api.openai.com/v1".into(),
            api_key: String::new(),
            model: "gpt-4o-mini".into(),
            timeout_ms: 2200,
        }
    }
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize)]
pub struct CloudPinyinConfig {
    pub enabled: bool,
    pub provider: String,
}

impl Default for CloudPinyinConfig {
    fn default() -> Self {
        Self {
            enabled: true,
            provider: "auto".into(),
        }
    }
}

pub fn valid_cloud_provider(provider: &str) -> bool {
    matches!(provider, "auto" | "baidu" | "bing" | "google")
}

#[derive(Clone, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct UserConfig {
    pub schema_id: String,
    pub typo_tolerant: bool,
    pub output_script: String,
    pub ui_scale: f64,
    pub theme: String,
    pub layout: String,
    pub page_size: i32,
    pub ai_enabled: bool,
    pub ai_debounce_ms: i32,
    pub ai_idle_sleep_sec: i32,
    pub ai_threads: i32,
    pub ai_gpu_layers: i32,
    pub model_path: String,
    pub data_dir: String,
    pub llm_suggest: LlmSuggestConfig,
    pub cloud_pinyin: CloudPinyinConfig,
}

impl Default for UserConfig {
    fn default() -> Self {
        Self {
            schema_id: "microsoft".into(),
            typo_tolerant: true,
            output_script: "simplified".into(),
            ui_scale: 1.0,
            theme: "auto".into(),
            layout: "horizontal".into(),
            page_size: 6,
            ai_enabled: true,
            ai_debounce_ms: 220,
            ai_idle_sleep_sec: 120,
            ai_threads: 3,
            ai_gpu_layers: 0,
            model_path: String::new(),
            data_dir: String::new(),
            llm_suggest: LlmSuggestConfig::default(),
            cloud_pinyin: CloudPinyinConfig::default(),
        }
    }
}

fn field<'a>(obj: &'a Value, camel: &str, snake: &str) -> &'a Value {
    let v = &obj[camel];
    if !v.is_null() {
        v
    } else {
        &obj[snake]
    }
}

fn update_string(v: &Value, out: &mut String, valid: impl FnOnce(&str) -> bool) {
    if let Some(s) = v.as_str().filter(|s| valid(s)) {
        s.clone_into(out);
    }
}

fn integer(v: &Value) -> Option<i32> {
    v.as_i64()
        .map(|i| i as i32)
        .or_else(|| v.as_u64().map(|i| i as i32))
}

fn valid_theme(v: &str) -> bool {
    matches!(v, "auto" | "light" | "dark")
}
fn valid_layout(v: &str) -> bool {
    matches!(v, "horizontal" | "vertical")
}
fn valid_script(v: &str) -> bool {
    matches!(v, "simplified" | "traditional")
}
fn valid_scale(v: f64) -> bool {
    (0.75..=1.5).contains(&v)
}

impl UserConfig {
    pub fn from_json(j: &Value) -> Self {
        let mut c = Self::default();
        let f = |camel, snake| field(j, camel, snake);
        update_string(f("schemaId", "schema_id"), &mut c.schema_id, has_schema);
        update_string(
            f("outputScript", "output_script"),
            &mut c.output_script,
            valid_script,
        );
        update_string(f("theme", "theme"), &mut c.theme, valid_theme);
        update_string(f("layout", "layout"), &mut c.layout, valid_layout);
        update_string(f("modelPath", "model_path"), &mut c.model_path, |_| true);
        update_string(f("dataDir", "data_dir"), &mut c.data_dir, |_| true);
        if let Some(scale) = f("uiScale", "ui_scale")
            .as_f64()
            .filter(|s| valid_scale(*s))
        {
            c.ui_scale = scale;
        }
        if let Some(page) = integer(f("pageSize", "page_size")).filter(|s| (5..=9).contains(s)) {
            c.page_size = page;
        }
        c.typo_tolerant = f("typoTolerant", "typo_tolerant")
            .as_bool()
            .unwrap_or(c.typo_tolerant);
        c.ai_enabled = f("aiEnabled", "ai_enabled")
            .as_bool()
            .unwrap_or(c.ai_enabled);
        let bounded = |camel, snake, default, low, high| {
            integer(f(camel, snake)).map_or(default, |i| i.clamp(low, high))
        };
        c.ai_debounce_ms = bounded("aiDebounceMs", "ai_debounce_ms", c.ai_debounce_ms, 0, 5000);
        c.ai_idle_sleep_sec = bounded(
            "aiIdleSleepSec",
            "ai_idle_sleep_sec",
            c.ai_idle_sleep_sec,
            0,
            86400,
        );
        c.ai_threads = bounded("aiThreads", "ai_threads", c.ai_threads, 1, 64);
        c.ai_gpu_layers = bounded("aiGpuLayers", "ai_gpu_layers", c.ai_gpu_layers, 0, 999);
        let cloud = f("cloudPinyin", "cloud_pinyin");
        c.cloud_pinyin.enabled = cloud["enabled"].as_bool().unwrap_or(c.cloud_pinyin.enabled);
        update_string(
            &cloud["provider"],
            &mut c.cloud_pinyin.provider,
            valid_cloud_provider,
        );
        let llm = f("llmSuggest", "llm_suggest");
        let llm_field = |camel, snake| field(llm, camel, snake);
        c.llm_suggest.enabled = llm["enabled"].as_bool().unwrap_or(c.llm_suggest.enabled);
        update_string(
            llm_field("baseUrl", "base_url"),
            &mut c.llm_suggest.base_url,
            |s| !s.is_empty(),
        );
        update_string(
            llm_field("apiKey", "api_key"),
            &mut c.llm_suggest.api_key,
            |_| true,
        );
        update_string(llm_field("model", "model"), &mut c.llm_suggest.model, |s| {
            !s.is_empty()
        });
        if let Some(timeout) = integer(llm_field("timeoutMs", "timeout_ms")) {
            c.llm_suggest.timeout_ms = timeout.clamp(300, 15000);
        }
        c
    }
}

pub fn load_config(path: &Path) -> UserConfig {
    if let Some(value) = fs::read(path)
        .ok()
        .and_then(|b| serde_json::from_slice::<Value>(&b).ok())
        .filter(Value::is_object)
    {
        return UserConfig::from_json(&value);
    }
    let defaults = UserConfig::default();
    let _ = save_config(path, &defaults);
    defaults
}

pub fn save_config(path: &Path, config: &UserConfig) -> io::Result<()> {
    let mut c = config.clone();
    let d = UserConfig::default();
    if !has_schema(&c.schema_id) {
        c.schema_id = d.schema_id;
    }
    if !valid_theme(&c.theme) {
        c.theme = d.theme;
    }
    if !valid_layout(&c.layout) {
        c.layout = d.layout;
    }
    if !valid_script(&c.output_script) {
        c.output_script = d.output_script;
    }
    if !valid_scale(c.ui_scale) {
        c.ui_scale = d.ui_scale;
    }
    c.page_size = c.page_size.clamp(5, 9);
    c.ai_debounce_ms = c.ai_debounce_ms.clamp(0, 5000);
    c.ai_idle_sleep_sec = c.ai_idle_sleep_sec.clamp(0, 86400);
    c.ai_threads = c.ai_threads.clamp(1, 64);
    c.ai_gpu_layers = c.ai_gpu_layers.clamp(0, 999);
    c.llm_suggest.timeout_ms = c.llm_suggest.timeout_ms.clamp(300, 15000);
    if c.llm_suggest.base_url.is_empty() {
        c.llm_suggest.base_url = d.llm_suggest.base_url;
    }
    if c.llm_suggest.model.is_empty() {
        c.llm_suggest.model = d.llm_suggest.model;
    }
    if let Some(parent) = path.parent().filter(|p| !p.as_os_str().is_empty()) {
        fs::create_dir_all(parent)?;
    }
    let mut out = fs::File::create(path)?;
    serde_json::to_writer_pretty(&mut out, &c)?;
    out.write_all(b"\n")?;
    out.flush()
}
