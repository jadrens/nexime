use serde_json::{json, Map, Value};

use crate::common::ascii_whitespace;

mod builtins;
mod literal;
mod manager;
pub use manager::{Entry, PluginManager};

#[derive(Clone, Debug, PartialEq)]
pub struct Rule {
    pub prefix: String,
    pub exact: String,
    pub regex: String,
    pub output: String,
    pub comment: String,
    pub badge: String,
    pub score: f64,
}

#[derive(Clone, Debug)]
pub struct Plugin {
    pub id: String,
    pub name: String,
    pub version: String,
    pub description: String,
    pub triggers: Vec<String>,
    pub platforms: Vec<String>,
    pub hooks: Vec<String>,
    pub settings_schema: Vec<Value>,
    pub settings_values: Map<String, Value>,
    pub settings_panel: Option<Value>,
    pub rules: Vec<Rule>,
    pub has_js_translator: bool,
}

pub fn sanitize_filename(name: &str) -> Result<String, &'static str> {
    let name = name.trim_matches(ascii_whitespace);
    if name.is_empty() || name.len() > 128 {
        return Err("Invalid plugin file name length");
    }
    if name.starts_with('.') || name.contains("..") || name.contains(['/', '\\', ':', '\0']) {
        return Err("Path traversal or directory separators are not allowed");
    }
    if !name
        .bytes()
        .all(|b| b.is_ascii_alphanumeric() || b"._-".contains(&b))
    {
        return Err("Plugin file name contains disallowed characters");
    }
    let lower = name.to_ascii_lowercase();
    if lower.ends_with(".js") || lower.ends_with(".json") {
        return Ok(name.into());
    }
    if !name.contains('.') {
        return Ok(format!("{name}.nexplugin.js"));
    }
    Err("Plugin extension must be .nexplugin.js, .js, or .json")
}

fn scalar(v: &Value) -> String {
    match v {
        Value::String(s) => s.clone(),
        Value::Number(_) | Value::Bool(_) => v.to_string(),
        _ => String::new(),
    }
}

fn field<'a>(value: &'a Value, names: &[&str]) -> &'a str {
    names
        .iter()
        .find_map(|key| value[*key].as_str())
        .unwrap_or("")
}

fn strings(value: &Value) -> Vec<String> {
    match value {
        Value::String(s) if !s.is_empty() => vec![s.clone()],
        Value::Array(items) => items
            .iter()
            .filter_map(Value::as_str)
            .filter(|s| !s.is_empty())
            .map(str::to_owned)
            .collect(),
        _ => Vec::new(),
    }
}

fn setting(node: &Value) -> Option<Value> {
    let key = node["key"].as_str().filter(|k| !k.is_empty())?;
    let kind = node["type"].as_str().unwrap_or("string");
    let default = ["defaultValue", "default", "default_value"]
        .into_iter()
        .find_map(|s| node.get(s).filter(|value| !value.is_null()))
        .cloned()
        .unwrap_or_else(|| match kind {
            "boolean" => json!(false),
            "number" => json!(0),
            _ => json!(""),
        });
    let mut result = json!({
        "key": key, "label": node["label"].as_str().unwrap_or(key),
        "description": field(node, &["description"]), "type": kind, "default": default, "defaultValue": default
    });
    if let Some(options) = node["options"].as_array() {
        let options: Vec<_> = options
            .iter()
            .filter_map(|opt| {
                let value = if opt.is_object() {
                    scalar(&opt["value"])
                } else if opt.is_boolean() {
                    return None;
                } else {
                    scalar(opt)
                };
                (!value.is_empty()).then(
                    || json!({"value": value, "label": opt["label"].as_str().unwrap_or(&value)}),
                )
            })
            .collect();
        if !options.is_empty() {
            result["options"] = json!(options);
        }
    }
    for key in ["min", "max"] {
        if node[key].is_number() {
            result[key] = node[key].clone();
        }
    }
    Some(result)
}

fn collect_rules(root: &Value, rules: &mut Vec<Rule>) {
    fn parse(node: &Value, prefix: &str) -> Option<Rule> {
        let rule = Rule {
            prefix: node["prefix"]
                .as_str()
                .or_else(|| node["trigger"].as_str())
                .unwrap_or(prefix)
                .into(),
            exact: field(node, &["exact", "match"]).into(),
            regex: field(node, &["regex", "pattern"]).into(),
            output: field(node, &["template", "text", "output"]).into(),
            comment: field(node, &["comment"]).into(),
            badge: field(node, &["badge"]).into(),
            score: node["score"].as_f64().unwrap_or(190.0),
        };
        ((!rule.prefix.is_empty() || !rule.exact.is_empty() || !rule.regex.is_empty())
            && !rule.output.is_empty())
        .then_some(rule)
    }
    for key in ["rules", "templates", "commands"] {
        match &root[key] {
            Value::Array(items) => rules.extend(items.iter().filter_map(|node| parse(node, ""))),
            Value::Object(items) => {
                for (trigger, node) in items {
                    if let Some(text) = node.as_str() {
                        rules.push(Rule {
                            prefix: String::new(),
                            exact: trigger.clone(),
                            regex: String::new(),
                            output: text.into(),
                            comment: String::new(),
                            badge: String::new(),
                            score: 190.0,
                        });
                    } else if node.is_object() {
                        let has_trigger = ["prefix", "exact", "trigger"]
                            .iter()
                            .any(|k| node.get(k).is_some());
                        rules.extend(parse(node, if has_trigger { "" } else { trigger }));
                    }
                }
            }
            _ => {}
        }
    }
}

pub fn parse(source: &str, fallback_id: &str) -> Result<Plugin, &'static str> {
    let source = source.trim_matches(ascii_whitespace);
    let root = if source.is_empty() {
        return Err("Empty plugin source");
    } else if source.starts_with('{') {
        serde_json::from_str(source)
            .ok()
            .or_else(|| literal::parse(source))
            .ok_or("Failed to parse plugin object")?
    } else {
        let object = literal::find_root(source)
            .ok_or("Could not locate definePlugin({ ... }) metadata object")?;
        literal::parse(object).ok_or("Malformed definePlugin({ ... }) object literal")?
    };
    let id = root["id"]
        .as_str()
        .unwrap_or(fallback_id)
        .trim_matches(ascii_whitespace)
        .to_owned();
    if id.is_empty() {
        return Err("Plugin must declare a non-empty 'id'");
    }
    let settings_schema: Vec<_> = root["settings"]
        .as_array()
        .or_else(|| root["settingsSchema"].as_array())
        .into_iter()
        .flatten()
        .filter_map(setting)
        .collect();
    let settings_values = settings_schema
        .iter()
        .map(|field| {
            (
                field["key"].as_str().unwrap().into(),
                field["defaultValue"].clone(),
            )
        })
        .collect();
    let mut platforms = strings(&root["platforms"]);
    if platforms.is_empty() {
        platforms = ["linux", "android", "windows"].map(str::to_owned).into();
    }
    let mut rules = Vec::new();
    let mut triggers = strings(&root["triggers"]);
    let mut hooks = Vec::new();
    collect_rules(&root, &mut rules);
    let translators = root["translators"].as_array();
    if let Some(translators) = translators {
        for translator in translators {
            collect_rules(translator, &mut rules);
        }
        hooks.push("translators(sync)".into());
    }
    if !rules.is_empty() {
        hooks.push(format!("rules({})", rules.len()));
        for rule in &rules {
            let trigger = if rule.prefix.is_empty() {
                &rule.exact
            } else {
                &rule.prefix
            };
            if !trigger.is_empty() && !triggers.contains(trigger) {
                triggers.push(trigger.clone());
            }
        }
    }
    if !settings_schema.is_empty() {
        hooks.push(format!("settings({})", settings_schema.len()));
    }
    Ok(Plugin {
        name: root["name"].as_str().unwrap_or(&id).into(),
        id,
        version: root["version"].as_str().unwrap_or("1.0.0").into(),
        description: field(&root, &["description"]).into(),
        triggers,
        platforms,
        hooks,
        settings_schema,
        settings_values,
        settings_panel: root["settingsPanel"]
            .is_object()
            .then(|| root["settingsPanel"].clone()),
        rules,
        has_js_translator: translators.is_some_and(|items| !items.is_empty()),
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_plugin_metadata_without_running_javascript() {
        let plugin = parse(
            r#"export default definePlugin({
            id: 'example',
            settings: [{key: 'enabled', type: 'boolean'}],
            commands: {'/hi': 'hello'},
            translators: [{ translate(input) { throw new Error(input); },
                rules: [{regex: /^\d+$/, output: 'digits'}] }],
        });"#,
            "fallback",
        )
        .unwrap();
        assert_eq!(plugin.id, "example");
        assert_eq!(plugin.triggers, ["/hi"]);
        assert_eq!(
            plugin.hooks,
            ["translators(sync)", "rules(2)", "settings(1)"]
        );
        assert_eq!(plugin.settings_values["enabled"], false);
        assert_eq!(plugin.rules[1].regex, r"^\d+$");
        assert!(plugin.has_js_translator);
        assert_eq!(
            sanitize_filename(" shorthand ").unwrap(),
            "shorthand.nexplugin.js"
        );
        assert!(sanitize_filename("../escape.js").is_err());
    }
}
