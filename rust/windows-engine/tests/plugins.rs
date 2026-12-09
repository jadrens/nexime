use nexime_windows_engine::plugin::PluginManager;
use serde_json::json;
use std::{env, fs};

#[test]
fn discovers_translates_and_persists_portable_plugins() {
    let root = env::temp_dir().join(format!("nexime-windows-plugins-{}", std::process::id()));
    fs::create_dir(&root).unwrap();
    let mut manager = PluginManager::open(&root, None);
    assert_eq!(manager.translate("/mail")[0].text, "user@example.com");
    assert_eq!(manager.translate("/addr")[0].action, "open_settings");
    assert!(manager.remove("quick_templates").is_err());
    manager
        .install(
            "custom",
            r#"definePlugin({
        id: "custom", settings: [{key: "num", type: "number", min: 2, max: 5, default: 3}],
        rules: [
            {prefix: "/repeat", output: "{{args}}:{{settings.num}}"},
            {regex: /^(\w+) \1$/, output: "$1 {{input}}"},
        ]
    })"#,
        )
        .unwrap();
    manager
        .update_settings("custom", &json!({"num": "8"}))
        .unwrap();
    assert_eq!(manager.translate("/repeat word")[0].text, "word:5");
    assert!(manager.translate("/repeater word").is_empty());
    assert_eq!(manager.translate("ok ok")[0].text, "ok ok ok");
    assert!(manager.translate("ok no").is_empty());
    assert!(manager.set_enabled("custom", false));
    manager.reload();
    assert!(!manager.is_enabled("custom"));
    assert_eq!(manager.setting("custom", "num"), 5);
    assert!(manager.translate("/repeat word").is_empty());
    manager.remove("custom").unwrap();
    manager.reload();
    assert!(manager.get("custom").is_none());
    fs::remove_dir_all(root).unwrap();
}
