use std::{
    fs,
    path::{Path, PathBuf},
};

use chrono::Local;
use fancy_regex::Regex;
use serde_json::{json, Map, Value};

use super::{parse, sanitize_filename, scalar, Plugin, Rule};
use crate::{
    common::{ascii_whitespace, config_dir},
    protocol::CandidateItem,
};

#[derive(Clone, Debug)]
pub struct Entry {
    pub plugin: Plugin,
    pub enabled: bool,
    pub origin: &'static str,
    pub path: PathBuf,
    pub loaded_at: i64,
    pub reload_count: usize,
}

impl Entry {
    pub(super) fn new(plugin: Plugin, origin: &'static str, path: PathBuf) -> Self {
        Self {
            plugin,
            enabled: true,
            origin,
            path,
            loaded_at: Local::now().timestamp_millis(),
            reload_count: 0,
        }
    }

    fn info(&self) -> Value {
        let p = &self.plugin;
        let mut value = json!({
            "id": p.id, "name": p.name, "version": p.version, "description": p.description,
            "origin": self.origin, "filePath": self.path, "loadedAt": self.loaded_at,
            "reloadCount": self.reload_count, "enabled": self.enabled, "triggers": p.triggers,
            "platforms": p.platforms, "hooks": p.hooks, "settingsSchema": p.settings_schema,
            "settingsValues": p.settings_values
        });
        if let Some(panel) = &p.settings_panel {
            value["settingsPanel"] = panel.clone();
        }
        value
    }
}

pub struct PluginManager {
    plugins_dir: PathBuf,
    extra_dir: Option<PathBuf>,
    settings_file: PathBuf,
    entries: Vec<Entry>,
    persisted: Map<String, Value>,
}

fn strip_extension(name: &str) -> &str {
    let lower = name.to_ascii_lowercase();
    [".nexplugin.js", ".json", ".js"]
        .into_iter()
        .find(|ext| lower.ends_with(ext))
        .map_or(name, |ext| &name[..name.len() - ext.len()])
}

fn coerce(field: &Value, raw: &Value) -> Value {
    let default = &field["defaultValue"];
    if raw.is_null() {
        return default.clone();
    }
    match field["type"].as_str().unwrap_or("") {
        "boolean" => raw
            .as_bool()
            .or_else(|| {
                raw.as_str()
                    .map(|v| matches!(v.to_ascii_lowercase().as_str(), "true" | "1" | "yes" | "on"))
            })
            .or_else(|| raw.as_f64().map(|v| v != 0.0))
            .map_or_else(|| default.clone(), Value::Bool),
        "number" => {
            let Some(mut n) = raw
                .as_f64()
                .or_else(|| raw.as_str()?.trim().parse().ok())
                .filter(|n| n.is_finite())
            else {
                return default.clone();
            };
            if let Some(min) = field["min"].as_f64() {
                n = n.max(min);
            }
            if let Some(max) = field["max"].as_f64() {
                n = n.min(max);
            }
            if (n - n.round()).abs() < 1e-9 && default.is_i64() {
                json!(n.round() as i64)
            } else {
                json!(n)
            }
        }
        "select" => {
            let candidate = scalar(raw);
            if field["options"]
                .as_array()
                .is_some_and(|opts| !opts.iter().any(|opt| opt["value"] == candidate))
            {
                default.clone()
            } else {
                json!(candidate)
            }
        }
        _ => json!(scalar(raw)),
    }
}

fn set_values(entry: &mut Entry, values: &Map<String, Value>) {
    for (key, value) in values {
        let value = entry
            .plugin
            .settings_schema
            .iter()
            .find(|f| f["key"] == key.as_str())
            .map_or_else(|| value.clone(), |f| coerce(f, value));
        entry.plugin.settings_values.insert(key.clone(), value);
    }
}

fn template(input: &str, args: &str, text: &str, settings: &Map<String, Value>) -> String {
    let now = Local::now();
    let mut out = text.to_owned();
    for (key, value) in [
        ("date", now.format("%Y-%m-%d").to_string()),
        ("time", now.format("%H:%M:%S").to_string()),
        ("datetime", now.format("%Y-%m-%d %H:%M:%S").to_string()),
        ("year", now.format("%Y").to_string()),
        ("timestamp", now.timestamp().to_string()),
        ("input", input.into()),
        ("args", args.into()),
    ] {
        out = out.replace(&format!("{{{{{key}}}}}"), &value);
    }
    for (key, value) in settings {
        out = out.replace(&format!("{{{{settings.{key}}}}}"), &scalar(value));
    }
    out
}

fn render_rule<'a>(rule: &Rule, input: &'a str) -> Option<(String, &'a str)> {
    let mut text = rule.output.clone();
    let args = if !rule.exact.is_empty() {
        if input != rule.exact {
            return None;
        }
        ""
    } else if !rule.prefix.is_empty() {
        let tail = input.strip_prefix(&rule.prefix)?;
        if !tail.is_empty() && !tail.starts_with(' ') && !rule.prefix.ends_with(' ') {
            return None;
        }
        tail.trim_matches(ascii_whitespace)
    } else {
        let re = Regex::new(&format!(r"\A(?:{})\z", rule.regex)).ok()?;
        let captures = re.captures(input).ok()??;
        for i in 1..captures.len().min(10) {
            text = text.replace(&format!("${i}"), captures.get(i).map_or("", |m| m.as_str()));
        }
        captures.get(1).map_or("", |m| m.as_str())
    };
    Some((text, args))
}

impl PluginManager {
    pub fn open(data_dir: &Path, extra_dir: Option<&Path>) -> Self {
        let data_dir = if data_dir.as_os_str().is_empty() {
            config_dir()
        } else {
            data_dir.into()
        };
        let mut manager = Self {
            plugins_dir: data_dir.join("plugins"),
            settings_file: data_dir.join("plugin_settings.json"),
            extra_dir: extra_dir
                .filter(|p| !p.as_os_str().is_empty() && *p != data_dir)
                .map(|p| p.join("plugins")),
            entries: Vec::new(),
            persisted: Map::new(),
        };
        let _ = fs::create_dir_all(&manager.plugins_dir);
        manager.reload();
        manager
    }

    pub fn reload(&mut self) {
        self.persisted = fs::read(&self.settings_file)
            .ok()
            .and_then(|data| serde_json::from_slice::<Map<String, Value>>(&data).ok())
            .unwrap_or_default();
        self.persisted.retain(|_, value| value.is_object());
        self.entries = super::builtins::entries();
        for entry in &mut self.entries {
            Self::apply_persisted(&self.persisted, entry);
        }
        self.scan(&self.plugins_dir.clone());
        if let Some(extra) = self.extra_dir.clone() {
            self.scan(&extra);
        }
    }

    fn apply_persisted(persisted: &Map<String, Value>, entry: &mut Entry) {
        if let Some(state) = persisted.get(&entry.plugin.id) {
            entry.enabled = state["enabled"].as_bool().unwrap_or(true);
            if let Some(values) = state["values"].as_object() {
                set_values(entry, values);
            }
        }
    }

    fn scan(&mut self, dir: &Path) {
        let Ok(files) = fs::read_dir(dir) else { return };
        let mut paths: Vec<_> = files
            .filter_map(Result::ok)
            .map(|entry| entry.path())
            .filter(|path| {
                path.is_file()
                    && path
                        .file_name()
                        .and_then(|s| s.to_str())
                        .is_some_and(|name| strip_extension(name) != name)
            })
            .collect();
        paths.sort();
        for path in paths {
            let Some(file_name) = path.file_name().and_then(|s| s.to_str()) else {
                continue;
            };
            let Ok(code) = fs::read_to_string(&path) else {
                continue;
            };
            let Ok(plugin) = parse(&code, strip_extension(file_name)) else {
                continue;
            };
            self.upsert(Entry::new(plugin, "user", path));
        }
    }

    fn upsert(&mut self, mut new: Entry) -> usize {
        Self::apply_persisted(&self.persisted, &mut new);
        if let Some(i) = self.index(&new.plugin.id) {
            if self.entries[i].origin == "user" {
                new.reload_count = self.entries[i].reload_count + 1;
                self.entries[i] = new;
            }
            i
        } else {
            self.entries.push(new);
            self.entries.len() - 1
        }
    }

    fn save(&self) -> std::io::Result<()> {
        let mut out: Map<_, _> = self
            .persisted
            .iter()
            .map(|(id, state)| {
                (
                    id.clone(),
                    json!({
                        "enabled": state["enabled"].as_bool().unwrap_or(true),
                        "values": state["values"].as_object().cloned().unwrap_or_default()
                    }),
                )
            })
            .collect();
        for entry in &self.entries {
            out.insert(
                entry.plugin.id.clone(),
                json!({"enabled": entry.enabled, "values": entry.plugin.settings_values}),
            );
        }
        let mut text = serde_json::to_string_pretty(&out)?;
        text.push('\n');
        fs::write(&self.settings_file, text)
    }

    fn index(&self, id: &str) -> Option<usize> {
        self.entries.iter().position(|e| e.plugin.id == id)
    }

    pub fn list(&self) -> &[Entry] {
        &self.entries
    }
    pub fn get(&self, id: &str) -> Option<&Entry> {
        self.index(id).map(|i| &self.entries[i])
    }
    pub fn plugins_dir(&self) -> &Path {
        &self.plugins_dir
    }
    pub fn settings_path(&self) -> &Path {
        &self.settings_file
    }

    pub fn response(&self, platform: &str) -> Value {
        json!({"ok": true, "platform": platform, "pluginsDir": self.plugins_dir,
            "plugins": self.entries.iter().map(Entry::info).collect::<Vec<_>>()})
    }

    pub fn is_enabled(&self, id: &str) -> bool {
        self.get(id).is_some_and(|e| e.enabled)
    }

    fn update_persisted(&mut self, index: usize) {
        let entry = &self.entries[index];
        self.persisted.insert(
            entry.plugin.id.clone(),
            json!({"enabled": entry.enabled, "values": entry.plugin.settings_values}),
        );
    }

    pub fn set_enabled(&mut self, id: &str, enabled: bool) -> bool {
        let Some(i) = self.index(id) else {
            return false;
        };
        self.entries[i].enabled = enabled;
        self.update_persisted(i);
        let _ = self.save();
        true
    }

    pub fn update_settings(&mut self, id: &str, values: &Value) -> Result<(), String> {
        let values = values
            .as_object()
            .ok_or("Expected JSON object for plugin settings values")?;
        let i = self
            .index(id)
            .ok_or_else(|| format!("Unknown plugin id: {id}"))?;
        set_values(&mut self.entries[i], values);
        self.update_persisted(i);
        self.save()
            .map_err(|_| "Failed to persist plugin_settings.json".into())
    }

    pub fn setting(&self, id: &str, key: &str) -> &Value {
        self.get(id)
            .and_then(|e| e.plugin.settings_values.get(key))
            .unwrap_or(&Value::Null)
    }

    pub fn install(&mut self, file_name: &str, code: &str) -> Result<&Entry, String> {
        if code.is_empty() || code.len() > 1024 * 1024 {
            return Err("Plugin code must be between 1 byte and 1 MiB".into());
        }
        let name = sanitize_filename(file_name)?;
        let plugin = parse(code, strip_extension(&name))?;
        if self.get(&plugin.id).is_some_and(|e| e.origin == "builtin") {
            return Err(format!("Cannot overwrite builtin plugin id: {}", plugin.id));
        }
        fs::create_dir_all(&self.plugins_dir).map_err(|_| "Failed to create plugins directory")?;
        let path = self.plugins_dir.join(name);
        fs::write(&path, code).map_err(|_| "Failed to write plugin file")?;
        let i = self.upsert(Entry::new(plugin, "user", path));
        let _ = self.save();
        Ok(&self.entries[i])
    }

    pub fn remove(&mut self, id: &str) -> Result<(), String> {
        let i = self
            .index(id)
            .ok_or_else(|| format!("Plugin not found: {id}"))?;
        if self.entries[i].origin == "builtin" {
            return Err("Builtin plugins cannot be removed; disable them instead".into());
        }
        if self.entries[i].path.is_file() {
            let _ = fs::remove_file(&self.entries[i].path);
        }
        self.entries.remove(i);
        self.persisted.remove(id);
        let _ = self.save();
        Ok(())
    }

    pub fn translate(&self, input: &str) -> Vec<CandidateItem> {
        if input.is_empty() {
            return Vec::new();
        }
        let mut out = Vec::new();
        for entry in self.entries.iter().filter(|e| e.enabled) {
            let plugin = &entry.plugin;
            if plugin.id == "quick_templates" {
                out.extend(super::builtins::quick_template(input, plugin));
            } else if entry.origin == "user" {
                for (i, r) in plugin.rules.iter().enumerate() {
                    let Some((text, args)) = render_rule(r, input) else {
                        continue;
                    };
                    out.push(CandidateItem {
                        id: format!("plug_{}_{}", plugin.id, i + 1),
                        text: template(input, args, &text, &plugin.settings_values),
                        comment: if r.comment.is_empty() {
                            plugin.name.clone()
                        } else {
                            template(input, args, &r.comment, &plugin.settings_values)
                        },
                        badge: if r.badge.is_empty() {
                            "插件".into()
                        } else {
                            r.badge.clone()
                        },
                        source: plugin.id.clone(),
                        score: r.score,
                        ..Default::default()
                    });
                }
            }
        }
        out
    }
}

pub(super) fn expand_template(input: &str, text: &str, settings: &Map<String, Value>) -> String {
    template(input, "", text, settings)
}
