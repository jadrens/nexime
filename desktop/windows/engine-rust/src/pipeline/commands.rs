use chrono::{DateTime, Datelike, Local, Utc};

mod math;

use crate::{
    config::UserConfig, plugin::PluginManager, protocol::CandidateItem, schemas::get_schema,
};

fn push(
    out: &mut Vec<CandidateItem>,
    id: &str,
    text: impl Into<String>,
    comment: &str,
    action: &str,
    badge: &str,
) {
    out.push(CandidateItem {
        id: id.into(),
        text: text.into(),
        comment: comment.into(),
        action: action.into(),
        badge: badge.into(),
        source: "command".into(),
        score: 100.0 - out.len() as f64,
        ..Default::default()
    });
}

pub(super) fn candidates(
    raw: &str,
    name: &str,
    cfg: &UserConfig,
    plugins: &PluginManager,
) -> Vec<CandidateItem> {
    let mut out = Vec::new();
    let mut item =
        |id, text, comment, action, badge| push(&mut out, id, text, comment, action, badge);
    match if raw.starts_with('=') { "calc" } else { name } {
        "calc" => {
            let args = if let Some(expr) = raw.strip_prefix('=') {
                expr
            } else {
                raw.split_once(' ').map_or("", |(_, args)| args)
            };
            calc_candidates(
                &mut out,
                args.trim_matches(crate::common::ascii_whitespace),
                plugins,
            );
        }
        "sys" => {
            let (ram, cpu) = system_info();
            push(&mut out, "sys_ram", ram, "内存占用", "", "");
            push(&mut out, "sys_cpu", cpu, "处理器", "", "");
            push(
                &mut out,
                "sys_ime",
                format!("Nexime · {}", get_schema(&cfg.schema_id).name),
                "当前输入法",
                "",
                "",
            );
        }
        "time" | "date" => {
            if !plugins.is_enabled("rime_tools") {
                item(
                    "rime_disabled",
                    "Rime 快捷工具箱已禁用",
                    "点击重新启用 rime_tools 插件",
                    "plugin_toggle:rime_tools",
                    "已禁用",
                );
            } else {
                let separator = plugins
                    .setting("rime_tools", "dateSeparator")
                    .as_str()
                    .filter(|s| !s.is_empty())
                    .unwrap_or("-");
                let clock_24h = plugins
                    .setting("rime_tools", "use24Hour")
                    .as_bool()
                    .unwrap_or(true);
                time_candidates(&mut out, name, separator, clock_24h, Local::now());
            }
        }
        "settings" => {
            item(
                "settings_open",
                "打开设置与插件中心窗口...",
                "管理双拼方案、候选外观与跨平台插件",
                "open_settings",
                "窗口",
            );
            item(
                "settings_plugins",
                "管理插件开关 (/plugins)",
                "快速启用或禁用已安装插件",
                "replace:/plugins",
                "",
            );
            item(
                "settings_schema",
                "切换输入方案 (/schema)",
                get_schema(&cfg.schema_id).name,
                "replace:/schema",
                "",
            );
            item(
                "settings_ui",
                "界面与主题 (/ui)",
                "缩放 / 主题 / 横竖排布局",
                "replace:/ui",
                "",
            );
        }
        "plugins" => {
            item(
                "plugins_open_win",
                "打开设置与插件中心窗口...",
                "安装、移除便携插件或修改详细配置",
                "open_settings",
                "窗口",
            );
            for entry in plugins.list() {
                let plugin = &entry.plugin;
                let tag = if entry.origin == "builtin" {
                    "内置"
                } else {
                    "便携"
                };
                let (prefix, badge) = if entry.enabled {
                    ("[已启用]", "开启")
                } else {
                    ("[已禁用]", "关闭")
                };
                push(
                    &mut out,
                    &format!("plugin_toggle_{}", plugin.id),
                    format!("{prefix} {}", plugin.name),
                    &format!("{tag} v{} · 点击切换开关", plugin.version),
                    &format!("plugin_toggle:{}", plugin.id),
                    badge,
                );
            }
        }
        "ui" => {
            for (label, value, literal) in [
                ("88%", 0.88_f64, "0.88"),
                ("100%", 1.0, "1"),
                ("112%", 1.12, "1.12"),
            ] {
                push(
                    &mut out,
                    &format!("ui_scale_{label}"),
                    format!("缩放 {label}"),
                    if (cfg.ui_scale - value).abs() < 0.02 {
                        "当前"
                    } else {
                        "界面尺寸"
                    },
                    &format!("ui_scale:{literal}"),
                    "",
                );
            }
            for (key, label, inactive) in [
                ("auto", "自动", "跟随系统"),
                ("light", "浅色", "明亮模式"),
                ("dark", "深色", "暗色模式"),
            ] {
                push(
                    &mut out,
                    &format!("ui_theme_{key}"),
                    format!("主题: {label}"),
                    if cfg.theme == key { "当前" } else { inactive },
                    &format!("theme:{key}"),
                    "",
                );
            }
            for (id, key, label, inactive) in [
                ("h", "horizontal", "横排", "水平候选栏"),
                ("v", "vertical", "竖排", "垂直候选栏"),
            ] {
                push(
                    &mut out,
                    &format!("ui_layout_{id}"),
                    format!("布局: {label}"),
                    if cfg.layout == key {
                        "当前"
                    } else {
                        inactive
                    },
                    &format!("layout:{key}"),
                    "",
                );
            }
        }
        "ai" => {
            item(
                "ai_nocompile",
                "Qwen3 AI 未启用",
                "当前构建未编译 llama.cpp",
                "noop",
                "",
            );
            item(
                "ai_toggle",
                if cfg.ai_enabled {
                    "AI 开关: 开"
                } else {
                    "AI 开关: 关"
                },
                "切换配置项",
                "toggle_ai",
                "",
            );
        }
        _ => {
            if name != "help" && raw != "/" {
                out = plugins.translate(raw);
                if !out.is_empty() {
                    return out;
                }
            }
            let prefix = if name == "help" {
                "/".into()
            } else {
                raw.to_ascii_lowercase()
            };
            const MENU: &[(&str, &str, &str, &str)] = &[
                (
                    "/settings",
                    "/settings",
                    "设置与插件中心",
                    "打开跨平台设置与插件中心窗口",
                ),
                (
                    "/plugins",
                    "/plugins",
                    "插件开关管理",
                    "启用/禁用内置与便携插件",
                ),
                (
                    "/schema",
                    "/schema",
                    "切换输入方案",
                    "微软/小鹤/墨奇/自然码/搜狗/全拼",
                ),
                (
                    "/calc",
                    "/calc ",
                    "科学计算器",
                    "四则/幂/函数/进制 (同 =算式)",
                ),
                (
                    "/time",
                    "/time",
                    "时间与时间戳",
                    "本地时间 / ISO-8601 / Unix",
                ),
                ("/date", "/date", "当前日期", "标准与中文日期格式"),
                (
                    "/ui",
                    "/ui",
                    "界面与主题",
                    "缩放 88%/100%/112% / 主题 / 横竖排",
                ),
                ("/sys", "/sys", "系统监控", "CPU / RAM / 系统状态"),
                ("/ai", "/ai", "Qwen3 模型状态", "查看或切换本地 AI 预测"),
                ("/help", "/help", "命令列表", "查看所有斜杠命令"),
            ];
            for &(cmd, replace, title, desc) in
                MENU.iter().filter(|(cmd, ..)| cmd.starts_with(&prefix))
            {
                push(
                    &mut out,
                    &format!("cmd_{cmd}"),
                    format!("{cmd} {title}"),
                    desc,
                    &format!("replace:{replace}"),
                    "",
                );
            }
            for entry in plugins
                .list()
                .iter()
                .filter(|p| p.enabled && p.origin == "user")
            {
                let p = &entry.plugin;
                for trigger in p.triggers.iter().filter(|tr| {
                    tr.starts_with('/') && tr.to_ascii_lowercase().starts_with(&prefix)
                }) {
                    push(
                        &mut out,
                        &format!("cmd_plug_{}_{trigger}", p.id),
                        format!("{trigger} {}", p.name),
                        &p.description,
                        &format!("replace:{trigger}"),
                        "",
                    );
                }
            }
            if out.is_empty() {
                push(&mut out, "cmd_raw", raw, "未知命令", "", "");
            }
        }
    }
    out
}

fn calc_candidates(out: &mut Vec<CandidateItem>, args: &str, plugins: &PluginManager) {
    if !plugins.is_enabled("calc") {
        push(
            out,
            "calc_disabled",
            "科学计算器插件已禁用",
            "点击重新启用 calc 插件",
            "plugin_toggle:calc",
            "已禁用",
        );
    } else if args.is_empty() {
        push(
            out,
            "calc_hint",
            "输入计算式，如 2^10 + sqrt(144)",
            "支持 + - * / ^ % () sqrt sin cos tan log ln abs pi e",
            "noop",
            "",
        );
    } else if let Some(value) = math::evaluate(args) {
        let precision = plugins
            .setting("calc", "precision")
            .as_f64()
            .unwrap_or(10.0)
            .clamp(0.0, 15.0) as usize;
        let value = if value.abs() < 1e-12 { 0.0 } else { value };
        let rounded = value.round();
        let near_integer = (value - rounded).abs() < 1e-9;
        let bounded = rounded.abs() <= 9e15;
        let mut formatted = if (precision == 0 || near_integer) && bounded {
            (rounded as i64).to_string()
        } else {
            format!("{value:.precision$}")
        };
        if formatted.contains('.') {
            formatted.truncate(formatted.trim_end_matches('0').trim_end_matches('.').len());
        }
        if formatted == "-0" {
            formatted = "0".into();
        }
        push(out, "calc_val", &formatted, "计算结果", "", "");
        push(
            out,
            "calc_eq",
            format!("{args} = {formatted}"),
            "完整等式",
            "",
            "",
        );
        if near_integer
            && bounded
            && plugins
                .setting("calc", "showHexBin")
                .as_bool()
                .unwrap_or(true)
        {
            let whole = rounded as i64;
            let sign = if whole < 0 { "-" } else { "" };
            let magnitude = whole.unsigned_abs();
            push(
                out,
                "calc_hex",
                format!("{sign}0x{magnitude:X}"),
                "十六进制",
                "",
                "",
            );
            if magnitude <= 1 << 32 {
                push(
                    out,
                    "calc_bin",
                    format!("{sign}0b{magnitude:b}"),
                    "二进制",
                    "",
                    "",
                );
            }
        }
    } else {
        push(out, "calc_err", args, "表达式未完成或无效", "noop", "");
    }
}

fn time_candidates(
    out: &mut Vec<CandidateItem>,
    name: &str,
    sep: &str,
    clock_24h: bool,
    now: DateTime<Local>,
) {
    let date = format!(
        "{:04}{sep}{:02}{sep}{:02}",
        now.year(),
        now.month(),
        now.day()
    );
    let zh_date = format!(
        "{}年{}月{}日 星期{}",
        now.year(),
        now.month(),
        now.day(),
        ["日", "一", "二", "三", "四", "五", "六"][now.weekday().num_days_from_sunday() as usize]
    );
    let time = now
        .format(if clock_24h { "%H:%M:%S" } else { "%I:%M:%S %p" })
        .to_string();
    let local = format!("{date} {time}");
    if name == "date" {
        push(out, "date_ymd", date, "标准日期", "", "");
        push(out, "date_zh", zh_date, "中文日期", "", "");
        push(out, "date_dt", local, "日期时间", "", "");
    } else {
        push(out, "time_dt", local, "本地时间", "", "");
        push(out, "time_t", time, "时分秒", "", "");
        push(out, "time_zh", zh_date, "中文日期", "", "");
    }
    push(
        out,
        "time_iso",
        now.with_timezone(&Utc)
            .format("%Y-%m-%dT%H:%M:%SZ")
            .to_string(),
        "ISO-8601 UTC",
        "",
        "",
    );
    push(
        out,
        "time_unix",
        now.timestamp().to_string(),
        "Unix 时间戳",
        "",
        "",
    );
}

fn system_info() -> (String, String) {
    let threads = std::thread::available_parallelism().map_or(0, usize::from);
    let (used, total, percent) = memory();
    let ram = format!("RAM {used:.1} / {total:.1} GB ({percent}%)");
    #[cfg(windows)]
    let cpu = format!("CPU {threads} 线程 (Windows)");
    #[cfg(not(windows))]
    let cpu = {
        let load = std::fs::read_to_string("/proc/loadavg")
            .ok()
            .and_then(|s| s.split_whitespace().next()?.parse::<f64>().ok())
            .map_or_else(|| "N/A".into(), |load| format!("{load:.2}"));
        format!("CPU {threads} 线程 · Load {load} (Linux)")
    };
    (ram, cpu)
}

#[cfg(not(windows))]
fn memory() -> (f64, f64, u32) {
    let info = std::fs::read_to_string("/proc/meminfo").unwrap_or_default();
    let gb = |key: &str| {
        info.lines()
            .find_map(|line| {
                let (_, value) = line.split_once(key)?;
                value.split_whitespace().next()?.parse::<f64>().ok()
            })
            .unwrap_or(0.0)
            / (1024.0 * 1024.0)
    };
    let total = gb("MemTotal:");
    let used = (total - gb("MemAvailable:")).max(0.0);
    let percent = if total > 0.01 {
        (used / total * 100.0).round() as u32
    } else {
        0
    };
    (used, total, percent)
}

#[cfg(windows)]
fn memory() -> (f64, f64, u32) {
    #[repr(C)]
    struct MemoryStatus {
        length: u32,
        load: u32,
        total_physical: u64,
        available_physical: u64,
        other: [u64; 5],
    }
    #[link(name = "kernel32")]
    extern "system" {
        fn GlobalMemoryStatusEx(status: *mut MemoryStatus) -> i32;
    }
    let mut status = MemoryStatus {
        length: std::mem::size_of::<MemoryStatus>() as u32,
        load: 0,
        total_physical: 0,
        available_physical: 0,
        other: [0; 5],
    };
    // The initialized C-layout buffer includes the required length field.
    if unsafe { GlobalMemoryStatusEx(&mut status) } == 0 {
        return (0.0, 0.0, 0);
    }
    const GIB: f64 = 1024.0 * 1024.0 * 1024.0;
    let used = status
        .total_physical
        .saturating_sub(status.available_physical);
    (
        used as f64 / GIB,
        status.total_physical as f64 / GIB,
        status.load,
    )
}
