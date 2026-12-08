#pragma once

#include <cstdint>
#include <filesystem>
#include <mutex>
#include <optional>
#include <string>
#include <string_view>
#include <vector>

#include <nlohmann/json.hpp>

#include "common/protocol.hpp"

namespace nexime::engine {

struct PluginSettingOption {
    std::string label;
    std::string value;
};

struct PluginSettingField {
    std::string key;
    std::string label;
    std::string description;
    std::string type = "string"; // boolean, string, number, select, textarea, color
    nlohmann::json default_value;
    std::vector<PluginSettingOption> options;
    std::optional<double> min;
    std::optional<double> max;
};

struct PluginDeclarativeRule {
    std::string prefix;
    std::string exact;
    std::string regex_pattern;
    std::string output_template;
    std::string comment;
    std::string badge;
    double score = 190.0;
};

struct PluginDiagnosticInfo {
    std::string id;
    std::string name;
    std::string version = "1.0.0";
    std::string description;
    std::string origin = "user"; // "builtin" | "user"
    std::string file_path;
    int64_t loaded_at = 0;
    int reload_count = 0;
    bool enabled = true;
    std::vector<std::string> triggers;
    std::vector<std::string> platforms;
    std::vector<std::string> hooks;
    std::vector<PluginSettingField> settings_schema;
    nlohmann::json settings_values = nlohmann::json::object();
    nlohmann::json settings_panel;
    std::string error;
};

class PluginManager {
public:
    PluginManager() = default;
    ~PluginManager() = default;

    PluginManager(const PluginManager &) = delete;
    PluginManager &operator=(const PluginManager &) = delete;

    bool init(
        const std::filesystem::path &data_dir,
        const std::filesystem::path &extra_config_dir = {});

    void reload();

    std::filesystem::path plugins_dir() const;
    std::filesystem::path settings_path() const;

    std::vector<PluginDiagnosticInfo> list_plugins() const;
    std::optional<PluginDiagnosticInfo> get_plugin(std::string_view id) const;

    nlohmann::json to_plugins_response_json(std::string_view platform = "windows") const;
    static nlohmann::json serialize_plugin_info(const PluginDiagnosticInfo &info);

    bool is_enabled(std::string_view id) const;
    bool set_plugin_enabled(std::string_view id, bool enabled);
    bool update_plugin_settings(
        std::string_view id,
        const nlohmann::json &values,
        std::string *err_out = nullptr);

    nlohmann::json get_setting(std::string_view plugin_id, std::string_view key) const;
    bool get_bool_setting(std::string_view plugin_id, std::string_view key, bool fallback) const;
    int get_int_setting(std::string_view plugin_id, std::string_view key, int fallback) const;
    double get_number_setting(std::string_view plugin_id, std::string_view key, double fallback) const;
    std::string get_string_setting(
        std::string_view plugin_id,
        std::string_view key,
        std::string fallback = {}) const;

    bool install_plugin(
        std::string_view file_name,
        std::string_view code,
        PluginDiagnosticInfo *installed_out = nullptr,
        std::string *err_out = nullptr);

    bool remove_plugin(std::string_view id, std::string *err_out = nullptr);

    std::vector<proto::CandidateItem> translate(
        std::string_view raw_input,
        std::string_view schema_id,
        std::string_view surrounding_ctx = "") const;

    static std::string sanitize_plugin_filename(
        std::string_view raw_name,
        std::string *err_out = nullptr);

    static bool parse_portable_plugin_source(
        std::string_view source,
        std::string_view fallback_id,
        PluginDiagnosticInfo &out_info,
        std::vector<PluginDeclarativeRule> &out_rules,
        bool &out_has_js_translator,
        std::string *err_out = nullptr);

private:
    struct PluginEntry {
        PluginDiagnosticInfo info;
        std::vector<PluginDeclarativeRule> rules;
        bool has_js_translator = false;
    };

    struct PersistedPluginState {
        bool has_enabled = false;
        bool enabled = true;
        nlohmann::json values = nlohmann::json::object();
    };

    void register_builtins_locked();
    void scan_directory_locked(const std::filesystem::path &dir);
    void load_persisted_settings_locked();
    bool save_persisted_settings_locked() const;
    void apply_persisted_to_entry_locked(PluginEntry &entry) const;
    static nlohmann::json coerce_field_value(
        const PluginSettingField &field,
        const nlohmann::json &raw_val);

    mutable std::mutex mu_;
    std::filesystem::path data_dir_;
    std::filesystem::path extra_config_dir_;
    std::filesystem::path plugins_dir_;
    std::filesystem::path settings_file_;
    std::vector<PluginEntry> entries_;
    std::unordered_map<std::string, PersistedPluginState> persisted_;
};

} // namespace nexime::engine
