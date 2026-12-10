use serde::{Deserialize, Deserializer, Serialize};

pub const MOD_SHIFT: u32 = 1 << 0;
pub const MOD_CAPS: u32 = 1 << 1;
pub const MOD_CTRL: u32 = 1 << 2;
pub const MOD_ALT: u32 = 1 << 3;
pub const MOD_SUPER: u32 = 1 << 6;
pub const SYM_SPACE: u32 = 32;
pub const SYM_GRAVE: u32 = 96;
pub const SYM_BACKSPACE: u32 = 65288;
pub const SYM_TAB: u32 = 65289;
pub const SYM_ISO_LEFT_TAB: u32 = 65056;
pub const SYM_RETURN: u32 = 65293;
pub const SYM_ESCAPE: u32 = 65307;
pub const SYM_HOME: u32 = 65360;
pub const SYM_LEFT: u32 = 65361;
pub const SYM_UP: u32 = 65362;
pub const SYM_RIGHT: u32 = 65363;
pub const SYM_DOWN: u32 = 65364;
pub const SYM_PAGE_UP: u32 = 65365;
pub const SYM_PAGE_DOWN: u32 = 65366;
pub const SYM_END: u32 = 65367;
pub const SYM_DELETE: u32 = 65535;
pub const SYM_KP_SPACE: u32 = 65408;
pub const SYM_KP_ENTER: u32 = 65421;
pub const SYM_KP_DELETE: u32 = 65439;
pub const SYM_KP_0: u32 = 65456;
pub const SYM_KP_9: u32 = 65465;
pub const SYM_F4: u32 = 65473;
pub const SYM_SHIFT_L: u32 = 65505;
pub const SYM_SHIFT_R: u32 = 65506;

#[derive(Clone, Copy, Debug, PartialEq, Serialize, Deserialize)]
#[serde(default)]
pub struct CursorRect {
    pub x: i32,
    pub y: i32,
    pub w: i32,
    pub h: i32,
    pub scale: f64,
    #[serde(default = "valid_cursor")]
    pub valid: bool,
}

fn valid_cursor() -> bool {
    true
}

impl Default for CursorRect {
    fn default() -> Self {
        Self {
            x: 0,
            y: 0,
            w: 2,
            h: 24,
            scale: 1.0,
            valid: false,
        }
    }
}

#[derive(Clone, Debug, Default, PartialEq, Serialize, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub struct CandidateItem {
    pub id: String,
    pub text: String,
    pub comment: String,
    pub badge: String,
    pub source: String,
    pub score: f64,
    pub consumed_syllables: i32,
    #[serde(skip_serializing_if = "String::is_empty")]
    pub action: String,
}

#[derive(Clone, Debug, Default, PartialEq, Serialize, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub struct KeyEventRequest {
    pub ic: String,
    pub program: String,
    pub seq: u64,
    pub sym: u32,
    pub key: String,
    pub states: u32,
    #[serde(alias = "is_release")]
    pub is_release: bool,
    pub password: bool,
    pub private_mode: bool,
    pub ctx: String,
    #[serde(deserialize_with = "deserialize_cursor")]
    pub cursor: CursorRect,
}

fn deserialize_cursor<'de, D: Deserializer<'de>>(d: D) -> Result<CursorRect, D::Error> {
    let value = serde_json::Value::deserialize(d)?;
    if value.is_object() {
        serde_json::from_value(value).map_err(serde::de::Error::custom)
    } else {
        Ok(CursorRect::default())
    }
}

#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub struct KeyReply {
    pub ic: String,
    pub seq: u64,
    pub handled: bool,
    pub commit: String,
    pub preedit: String,
    pub aux_up: String,
    pub sub_mode: String,
    pub visible: bool,
    pub ai_refined: bool,
    pub ai_latency_ms: f64,
    pub page: i32,
    pub total_pages: i32,
    pub page_size: i32,
    pub cursor_in_page: i32,
    pub total_candidates: i32,
    #[serde(rename = "candidates")]
    pub page_candidates: Vec<CandidateItem>,
    pub async_candidates: Vec<CandidateItem>,
    pub async_cursor: i32,
    pub reserve_async_row: bool,
    #[serde(skip)]
    pub cursor: CursorRect,
}

impl Default for KeyReply {
    fn default() -> Self {
        Self {
            ic: String::new(),
            seq: 0,
            handled: false,
            commit: String::new(),
            preedit: String::new(),
            aux_up: String::new(),
            sub_mode: "中".into(),
            visible: false,
            ai_refined: false,
            ai_latency_ms: 0.0,
            page: 0,
            total_pages: 0,
            page_size: 6,
            cursor_in_page: 0,
            total_candidates: 0,
            page_candidates: Vec::new(),
            async_candidates: Vec::new(),
            async_cursor: -1,
            reserve_async_row: false,
            cursor: CursorRect::default(),
        }
    }
}

impl KeyReply {
    pub fn wire_message(&self, kind: &str) -> serde_json::Value {
        let mut wire = serde_json::json!(self);
        wire["type"] = kind.into();
        wire
    }
}

pub fn cmd_pipe_name(session_id: u32) -> String {
    format!(r"\\.\pipe\nexime-tsf-cmd-{session_id}")
}

pub fn evt_pipe_name(session_id: u32) -> String {
    format!(r"\\.\pipe\nexime-tsf-evt-{session_id}")
}

pub fn single_instance_mutex_name(session_id: u32) -> String {
    format!(r"Local\NeximeServerMutex-{session_id}")
}
