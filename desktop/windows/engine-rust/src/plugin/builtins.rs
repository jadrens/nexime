use super::{manager::expand_template, parse, Entry, Plugin};
use crate::protocol::CandidateItem;

pub(super) fn entries() -> Vec<Entry> {
    [r#"{
        "id":"calc","name":"科学计算与进制转换","version":"1.1.0",
        "description":"支持 /calc <表达式> 或 =<表达式>，提供高精度科学计算与 HEX/BIN 进制转换",
        "triggers":["/calc","="],"translators":[],
        "settings":[
            {"key":"precision","label":"小数精度位数","description":"浮点计算结果保留的小数位数 (0-15)","type":"number","default":10,"min":0,"max":15},
            {"key":"showHexBin","label":"显示十六进制与二进制","description":"整数结果同时展示 0xHEX 与 0bBIN 候选","type":"boolean","default":true},
            {"key":"enableEqualPrefix","label":"启用 = 快捷求值","description":"在空闲状态输入 = 直接进入科学计算模式","type":"boolean","default":true}
        ]
    }"#, r#"{
        "id":"rime_tools","name":"Rime 快捷工具箱 (日期/金额/Unicode)","version":"1.1.0",
        "description":"支持 /time、/date、/rmb <数字> 人民币大写与 /u <十六进制> Unicode 码位输入",
        "triggers":["/time","/date","/rmb","/u"],"translators":[],
        "settings":[
            {"key":"dateSeparator","label":"日期分隔符","description":"标准日期候选格式分隔符","type":"select","default":"-","options":[{"label":"连字符 (2026-12-03)","value":"-"},{"label":"斜杠 (2026/12/03)","value":"/"},{"label":"点号 (2026.12.03)","value":"."}]},
            {"key":"use24Hour","label":"使用 24 小时制","description":"时间候选采用 24 小时制显示","type":"boolean","default":true},
            {"key":"enableRmbUnicode","label":"启用 /rmb 与 /u 转换","description":"支持中文大写金额与 Unicode 字符编码上屏","type":"boolean","default":true}
        ]
    }"#, r#"{
        "id":"quick_templates","name":"快捷短语与动态模板",
        "description":"跨平台自定义快捷短语展开 (/mail 常用邮箱、/sig 签名模板、/addr 常用地址)",
        "triggers":["/mail","/sig","/addr"],"translators":[],
        "settings":[
            {"key":"email","label":"常用邮箱 (/mail)","description":"输入 /mail 时快速上屏的邮箱地址","default":"user@example.com"},
            {"key":"signature","label":"签名模板 (/sig)","description":"支持 {{date}}、{{time}} 动态变量","default":"Best regards — {{date}}"},
            {"key":"address","label":"常用地址 (/addr)","description":"输入 /addr 时快速上屏的地址或备注","default":""}
        ]
    }"#].into_iter().map(|source| {
        let plugin = parse(source, "").expect("builtin plugin metadata");
        let path = format!("builtin:{}", plugin.id).into();
        Entry::new(plugin, "builtin", path)
    }).collect()
}

pub(super) fn quick_template(input: &str, plugin: &Plugin) -> Option<CandidateItem> {
    let get = |key, default| {
        plugin
            .settings_values
            .get(key)
            .and_then(serde_json::Value::as_str)
            .unwrap_or(default)
    };
    let (id, text, comment, action) = match input.to_ascii_lowercase().as_str() {
        "/mail" => (
            "qt_mail",
            get("email", "user@example.com").to_owned(),
            "常用邮箱",
            "",
        ),
        "/sig" => (
            "qt_sig",
            expand_template(
                input,
                get("signature", "Best regards — {{date}}"),
                &plugin.settings_values,
            ),
            "个人签名",
            "",
        ),
        "/addr" => {
            let address = get("address", "");
            if address.is_empty() {
                (
                    "qt_addr",
                    "请在设置与插件中心配置常用地址".into(),
                    "常用地址",
                    "open_settings",
                )
            } else {
                ("qt_addr", address.into(), "常用地址", "")
            }
        }
        _ => return None,
    };
    (!text.is_empty()).then(|| CandidateItem {
        id: id.into(),
        text,
        comment: comment.into(),
        badge: "模板".into(),
        source: plugin.id.clone(),
        score: 210.0,
        action: action.into(),
        ..Default::default()
    })
}
