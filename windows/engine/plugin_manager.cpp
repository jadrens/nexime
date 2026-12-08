#include "engine/plugin_manager.hpp"
#include "engine/plugin_manager_internal.hpp"

#include <algorithm>
#include <cmath>
#include <cstdio>
#include <ctime>
#include <fstream>
#include <regex>
#include <sstream>
#include <system_error>

#include "common/utf8_win.hpp"

namespace nexime::engine {

namespace {

using nlohmann::json;
using namespace plugin_detail;

std::string expand_template_vars(
    std::string_view tpl,
    std::string_view raw_input,
    std::string_view args,
    const json &settings_values) {
    std::string out(tpl);
    std::time_t now = std::time(nullptr);
    std::tm lt{};
    get_local_time_tm(now, lt);
    char d_buf[32]{}, t_buf[32]{}, dt_buf[64]{};
    std::snprintf(d_buf, sizeof(d_buf), "%04d-%02d-%02d",
                  lt.tm_year + 1900, lt.tm_mon + 1, lt.tm_mday);
    std::snprintf(t_buf, sizeof(t_buf), "%02d:%02d:%02d",
                  lt.tm_hour, lt.tm_min, lt.tm_sec);
    std::snprintf(dt_buf, sizeof(dt_buf), "%04d-%02d-%02d %02d:%02d:%02d",
                  lt.tm_year + 1900, lt.tm_mon + 1, lt.tm_mday,
                  lt.tm_hour, lt.tm_min, lt.tm_sec);

    replace_all_inplace(out, "{{date}}", d_buf);
    replace_all_inplace(out, "{{time}}", t_buf);
    replace_all_inplace(out, "{{datetime}}", dt_buf);
    replace_all_inplace(out, "{{year}}", std::to_string(lt.tm_year + 1900));
    replace_all_inplace(out, "{{timestamp}}", std::to_string(static_cast<int64_t>(now)));
    replace_all_inplace(out, "{{input}}", raw_input);
    replace_all_inplace(out, "{{args}}", args);

    if (settings_values.is_object()) {
        for (auto it = settings_values.begin(); it != settings_values.end(); ++it) {
            replace_all_inplace(
                out,
                "{{settings." + it.key() + "}}",
                json_scalar_to_string(it.value()));
        }
    }
    return out;
}

} // namespace

// ---------------------------------------------------------------------------
// Lifecycle, Discovery & Persistence
// ---------------------------------------------------------------------------
bool PluginManager::init(
    const std::filesystem::path &data_dir,
    const std::filesystem::path &extra_config_dir) {
    std::lock_guard<std::mutex> lock(mu_);
    data_dir_ = data_dir.empty() ? util::get_config_dir() : data_dir;
    extra_config_dir_ = extra_config_dir;
    plugins_dir_ = data_dir_ / "plugins";
    settings_file_ = data_dir_ / "plugin_settings.json";

    std::error_code ec;
    std::filesystem::create_directories(plugins_dir_, ec);

    load_persisted_settings_locked();
    entries_.clear();
    register_builtins_locked();
    scan_directory_locked(plugins_dir_);
    if (!extra_config_dir_.empty() && extra_config_dir_ != data_dir_) {
        scan_directory_locked(extra_config_dir_ / "plugins");
    }
    return true;
}

void PluginManager::reload() {
    std::lock_guard<std::mutex> lock(mu_);
    load_persisted_settings_locked();
    entries_.clear();
    register_builtins_locked();
    scan_directory_locked(plugins_dir_);
    if (!extra_config_dir_.empty() && extra_config_dir_ != data_dir_) {
        scan_directory_locked(extra_config_dir_ / "plugins");
    }
}

std::filesystem::path PluginManager::plugins_dir() const {
    std::lock_guard<std::mutex> lock(mu_);
    return plugins_dir_;
}

std::filesystem::path PluginManager::settings_path() const {
    std::lock_guard<std::mutex> lock(mu_);
    return settings_file_;
}

void PluginManager::register_builtins_locked() {
    const int64_t now = epoch_now_ms();

    {
        PluginEntry e;
        e.info.id = "calc";
        e.info.name = "科学计算与进制转换";
        e.info.version = "1.1.0";
        e.info.description = "支持 /calc <表达式> 或 =<表达式>，提供高精度科学计算与 HEX/BIN 进制转换";
        e.info.origin = "builtin";
        e.info.file_path = "builtin:calc";
        e.info.loaded_at = now;
        e.info.triggers = {"/calc", "="};
        e.info.platforms = {"linux", "android", "windows"};
        e.info.hooks = {"translators(sync)", "settings(3)"};
        e.info.settings_schema = {
            {"precision", "小数精度位数", "浮点计算结果保留的小数位数 (0-15)", "number", 10, {}, 0.0, 15.0},
            {"showHexBin", "显示十六进制与二进制", "整数结果同时展示 0xHEX 与 0bBIN 候选", "boolean", true, {}, std::nullopt, std::nullopt},
            {"enableEqualPrefix", "启用 = 快捷求值", "在空闲状态输入 = 直接进入科学计算模式", "boolean", true, {}, std::nullopt, std::nullopt},
        };
        apply_persisted_to_entry_locked(e);
        entries_.push_back(std::move(e));
    }

    {
        PluginEntry e;
        e.info.id = "rime_tools";
        e.info.name = "Rime 快捷工具箱 (日期/金额/Unicode)";
        e.info.version = "1.1.0";
        e.info.description = "支持 /time、/date、/rmb <数字> 人民币大写与 /u <十六进制> Unicode 码位输入";
        e.info.origin = "builtin";
        e.info.file_path = "builtin:rime_tools";
        e.info.loaded_at = now;
        e.info.triggers = {"/time", "/date", "/rmb", "/u"};
        e.info.platforms = {"linux", "android", "windows"};
        e.info.hooks = {"translators(sync)", "settings(3)"};
        e.info.settings_schema = {
            {"dateSeparator", "日期分隔符", "标准日期候选格式分隔符", "select", "-",
             {{"连字符 (2026-12-03)", "-"}, {"斜杠 (2026/12/03)", "/"}, {"点号 (2026.12.03)", "."}},
             std::nullopt, std::nullopt},
            {"use24Hour", "使用 24 小时制", "时间候选采用 24 小时制显示", "boolean", true, {}, std::nullopt, std::nullopt},
            {"enableRmbUnicode", "启用 /rmb 与 /u 转换", "支持中文大写金额与 Unicode 字符编码上屏", "boolean", true, {}, std::nullopt, std::nullopt},
        };
        apply_persisted_to_entry_locked(e);
        entries_.push_back(std::move(e));
    }

    {
        PluginEntry e;
        e.info.id = "quick_templates";
        e.info.name = "快捷短语与动态模板";
        e.info.version = "1.0.0";
        e.info.description = "跨平台自定义快捷短语展开 (/mail 常用邮箱、/sig 签名模板、/addr 常用地址)";
        e.info.origin = "builtin";
        e.info.file_path = "builtin:quick_templates";
        e.info.loaded_at = now;
        e.info.triggers = {"/mail", "/sig", "/addr"};
        e.info.platforms = {"linux", "android", "windows"};
        e.info.hooks = {"translators(sync)", "settings(3)"};
        e.info.settings_schema = {
            {"email", "常用邮箱 (/mail)", "输入 /mail 时快速上屏的邮箱地址", "string", "user@example.com", {}, std::nullopt, std::nullopt},
            {"signature", "签名模板 (/sig)", "支持 {{date}}、{{time}} 动态变量", "string", "Best regards — {{date}}", {}, std::nullopt, std::nullopt},
            {"address", "常用地址 (/addr)", "输入 /addr 时快速上屏的地址或备注", "string", "", {}, std::nullopt, std::nullopt},
        };
        apply_persisted_to_entry_locked(e);
        entries_.push_back(std::move(e));
    }
}

void PluginManager::scan_directory_locked(const std::filesystem::path &dir) {
    std::error_code ec;
    if (dir.empty() || !std::filesystem::exists(dir, ec) || !std::filesystem::is_directory(dir, ec)) {
        return;
    }

    std::vector<std::filesystem::path> files;
    for (const auto &entry : std::filesystem::directory_iterator(dir, ec)) {
        if (ec) break;
        if (!entry.is_regular_file(ec)) continue;
        std::string lower = to_lower_copy(util::path_to_utf8(entry.path().filename()));
        if (ends_with_sv(lower, ".nexplugin.js") ||
            ends_with_sv(lower, ".js") ||
            ends_with_sv(lower, ".json")) {
            files.push_back(entry.path());
        }
    }
    std::sort(files.begin(), files.end());

    for (const auto &fpath : files) {
        std::ifstream ifs(fpath, std::ios::binary);
        if (!ifs.is_open()) continue;
        std::ostringstream ss;
        ss << ifs.rdbuf();
        std::string fallback_id = strip_plugin_ext(util::path_to_utf8(fpath.filename()));

        PluginEntry pe;
        if (!parse_portable_plugin_source(ss.str(), fallback_id, pe.info, pe.rules, pe.has_js_translator)) {
            continue;
        }
        pe.info.origin = "user";
        pe.info.file_path = util::path_to_utf8(fpath);
        pe.info.loaded_at = epoch_now_ms();
        apply_persisted_to_entry_locked(pe);

        auto existing = std::find_if(entries_.begin(), entries_.end(), [&](const PluginEntry &x) {
            return x.info.id == pe.info.id;
        });
        if (existing != entries_.end()) {
            if (existing->info.origin == "user") {
                pe.info.reload_count = existing->info.reload_count + 1;
                *existing = std::move(pe);
            }
        } else {
            entries_.push_back(std::move(pe));
        }
    }
}

void PluginManager::load_persisted_settings_locked() {
    persisted_.clear();
    if (settings_file_.empty()) return;
    std::error_code ec;
    if (!std::filesystem::exists(settings_file_, ec) || ec) return;

    try {
        std::ifstream ifs(settings_file_, std::ios::binary);
        if (!ifs.is_open()) return;
        json j = json::parse(ifs, nullptr, false);
        if (!j.is_object()) return;

        for (auto it = j.begin(); it != j.end(); ++it) {
            if (!it.value().is_object()) continue;
            PersistedPluginState st;
            const auto &obj = it.value();
            if (obj.contains("enabled") && obj["enabled"].is_boolean()) {
                st.has_enabled = true;
                st.enabled = obj["enabled"].get<bool>();
            }
            if (obj.contains("values") && obj["values"].is_object()) {
                st.values = obj["values"];
            }
            persisted_[it.key()] = std::move(st);
        }
    } catch (...) {
    }
}

bool PluginManager::save_persisted_settings_locked() const {
    if (settings_file_.empty()) return false;
    try {
        std::error_code ec;
        auto parent = settings_file_.parent_path();
        if (!parent.empty()) {
            std::filesystem::create_directories(parent, ec);
            if (ec) return false;
        }

        json out = json::object();
        for (const auto &[pid, st] : persisted_) {
            out[pid] = {
                {"enabled", st.has_enabled ? st.enabled : true},
                {"values", st.values.is_object() ? st.values : json::object()},
            };
        }
        for (const auto &e : entries_) {
            out[e.info.id] = {
                {"enabled", e.info.enabled},
                {"values", e.info.settings_values.is_object() ? e.info.settings_values : json::object()},
            };
        }

        std::ofstream ofs(settings_file_, std::ios::binary | std::ios::trunc);
        if (!ofs.is_open()) return false;
        ofs << out.dump(2) << '\n';
        ofs.flush();
        return ofs.good();
    } catch (...) {
        return false;
    }
}

json PluginManager::coerce_field_value(const PluginSettingField &field, const json &raw_val) {
    if (raw_val.is_null()) return field.default_value;
    if (field.type == "boolean") {
        if (raw_val.is_boolean()) return raw_val.get<bool>();
        if (raw_val.is_string()) {
            std::string s = to_lower_copy(raw_val.get<std::string>());
            return (s == "true" || s == "1" || s == "yes" || s == "on");
        }
        if (raw_val.is_number()) return raw_val.get<double>() != 0.0;
        return field.default_value;
    }
    if (field.type == "number") {
        double num = 0.0;
        bool ok = false;
        if (raw_val.is_number()) {
            num = raw_val.get<double>();
            ok = std::isfinite(num);
        } else if (raw_val.is_string()) {
            try {
                num = std::stod(raw_val.get<std::string>());
                ok = std::isfinite(num);
            } catch (...) {
            }
        }
        if (!ok) return field.default_value;
        if (field.min.has_value() && num < *field.min) num = *field.min;
        if (field.max.has_value() && num > *field.max) num = *field.max;
        if (std::fabs(num - std::round(num)) < 1e-9 && field.default_value.is_number_integer()) {
            return static_cast<int64_t>(std::llround(num));
        }
        return num;
    }
    if (field.type == "select") {
        std::string s = json_scalar_to_string(raw_val);
        if (!field.options.empty()) {
            bool valid = std::any_of(field.options.begin(), field.options.end(),
                                     [&](const PluginSettingOption &o) { return o.value == s; });
            if (!valid) return field.default_value;
        }
        return s;
    }
    return json_scalar_to_string(raw_val);
}

void PluginManager::apply_persisted_to_entry_locked(PluginEntry &entry) const {
    entry.info.enabled = true;
    entry.info.settings_values = json::object();
    for (const auto &f : entry.info.settings_schema) {
        entry.info.settings_values[f.key] = f.default_value;
    }

    auto pit = persisted_.find(entry.info.id);
    if (pit == persisted_.end()) return;
    if (pit->second.has_enabled) entry.info.enabled = pit->second.enabled;
    if (pit->second.values.is_object()) {
        for (const auto &f : entry.info.settings_schema) {
            if (pit->second.values.contains(f.key)) {
                entry.info.settings_values[f.key] = coerce_field_value(f, pit->second.values[f.key]);
            }
        }
        for (auto it = pit->second.values.begin(); it != pit->second.values.end(); ++it) {
            if (!entry.info.settings_values.contains(it.key())) {
                entry.info.settings_values[it.key()] = it.value();
            }
        }
    }
}

// ---------------------------------------------------------------------------
// Queries, Mutations & Serialization
// ---------------------------------------------------------------------------
std::vector<PluginDiagnosticInfo> PluginManager::list_plugins() const {
    std::lock_guard<std::mutex> lock(mu_);
    std::vector<PluginDiagnosticInfo> out;
    out.reserve(entries_.size());
    for (const auto &e : entries_) out.push_back(e.info);
    return out;
}

std::optional<PluginDiagnosticInfo> PluginManager::get_plugin(std::string_view id) const {
    std::lock_guard<std::mutex> lock(mu_);
    for (const auto &e : entries_) {
        if (e.info.id == id) return e.info;
    }
    return std::nullopt;
}

json PluginManager::serialize_plugin_info(const PluginDiagnosticInfo &info) {
    json schema_arr = json::array();
    for (const auto &f : info.settings_schema) {
        json fobj = {
            {"key", f.key},
            {"label", f.label},
            {"description", f.description},
            {"type", f.type},
            {"default", f.default_value},
            {"defaultValue", f.default_value},
        };
        if (!f.options.empty()) {
            json opts = json::array();
            for (const auto &o : f.options) opts.push_back({{"label", o.label}, {"value", o.value}});
            fobj["options"] = std::move(opts);
        }
        if (f.min.has_value()) fobj["min"] = *f.min;
        if (f.max.has_value()) fobj["max"] = *f.max;
        schema_arr.push_back(std::move(fobj));
    }

    json obj = {
        {"id", info.id},
        {"name", info.name},
        {"version", info.version},
        {"description", info.description},
        {"origin", info.origin},
        {"filePath", info.file_path},
        {"loadedAt", info.loaded_at},
        {"reloadCount", info.reload_count},
        {"enabled", info.enabled},
        {"triggers", info.triggers},
        {"platforms", info.platforms},
        {"hooks", info.hooks},
        {"settingsSchema", std::move(schema_arr)},
        {"settingsValues", info.settings_values.is_object() ? info.settings_values : json::object()},
    };
    if (!info.settings_panel.is_null() && info.settings_panel.is_object()) {
        obj["settingsPanel"] = info.settings_panel;
    }
    if (!info.error.empty()) obj["error"] = info.error;
    return obj;
}

json PluginManager::to_plugins_response_json(std::string_view platform) const {
    std::lock_guard<std::mutex> lock(mu_);
    json arr = json::array();
    for (const auto &e : entries_) arr.push_back(serialize_plugin_info(e.info));
    return {
        {"ok", true},
        {"platform", std::string(platform)},
        {"pluginsDir", util::path_to_utf8(plugins_dir_)},
        {"plugins", std::move(arr)},
    };
}

bool PluginManager::is_enabled(std::string_view id) const {
    std::lock_guard<std::mutex> lock(mu_);
    for (const auto &e : entries_) {
        if (e.info.id == id) return e.info.enabled;
    }
    return false;
}

bool PluginManager::set_plugin_enabled(std::string_view id, bool enabled) {
    std::lock_guard<std::mutex> lock(mu_);
    for (auto &e : entries_) {
        if (e.info.id == id) {
            e.info.enabled = enabled;
            auto &st = persisted_[e.info.id];
            st.has_enabled = true;
            st.enabled = enabled;
            st.values = e.info.settings_values;
            save_persisted_settings_locked();
            return true;
        }
    }
    return false;
}

bool PluginManager::update_plugin_settings(
    std::string_view id,
    const json &values,
    std::string *err_out) {
    if (!values.is_object()) {
        if (err_out) *err_out = "Expected JSON object for plugin settings values";
        return false;
    }
    std::lock_guard<std::mutex> lock(mu_);
    for (auto &e : entries_) {
        if (e.info.id != id) continue;
        for (const auto &f : e.info.settings_schema) {
            if (values.contains(f.key)) {
                e.info.settings_values[f.key] = coerce_field_value(f, values[f.key]);
            }
        }
        for (auto it = values.begin(); it != values.end(); ++it) {
            bool in_schema = std::any_of(
                e.info.settings_schema.begin(), e.info.settings_schema.end(),
                [&](const PluginSettingField &f) { return f.key == it.key(); });
            if (!in_schema) e.info.settings_values[it.key()] = it.value();
        }
        auto &st = persisted_[e.info.id];
        st.has_enabled = true;
        st.enabled = e.info.enabled;
        st.values = e.info.settings_values;
        if (!save_persisted_settings_locked()) {
            if (err_out) *err_out = "Failed to persist plugin_settings.json";
            return false;
        }
        return true;
    }
    if (err_out) *err_out = "Unknown plugin id: " + std::string(id);
    return false;
}

json PluginManager::get_setting(std::string_view plugin_id, std::string_view key) const {
    std::lock_guard<std::mutex> lock(mu_);
    for (const auto &e : entries_) {
        if (e.info.id != plugin_id) continue;
        std::string k(key);
        if (e.info.settings_values.is_object() && e.info.settings_values.contains(k)) {
            return e.info.settings_values[k];
        }
        for (const auto &f : e.info.settings_schema) {
            if (f.key == key) return f.default_value;
        }
        break;
    }
    return nullptr;
}

bool PluginManager::get_bool_setting(std::string_view plugin_id, std::string_view key, bool fallback) const {
    json v = get_setting(plugin_id, key);
    return v.is_boolean() ? v.get<bool>() : fallback;
}

int PluginManager::get_int_setting(std::string_view plugin_id, std::string_view key, int fallback) const {
    json v = get_setting(plugin_id, key);
    if (v.is_number_integer()) return v.get<int>();
    if (v.is_number_float()) return static_cast<int>(std::llround(v.get<double>()));
    return fallback;
}

double PluginManager::get_number_setting(std::string_view plugin_id, std::string_view key, double fallback) const {
    json v = get_setting(plugin_id, key);
    return v.is_number() ? v.get<double>() : fallback;
}

std::string PluginManager::get_string_setting(
    std::string_view plugin_id,
    std::string_view key,
    std::string fallback) const {
    json v = get_setting(plugin_id, key);
    return v.is_string() ? v.get<std::string>() : fallback;
}

bool PluginManager::install_plugin(
    std::string_view file_name,
    std::string_view code,
    PluginDiagnosticInfo *installed_out,
    std::string *err_out) {
    if (code.empty() || code.size() > 1024 * 1024) {
        if (err_out) *err_out = "Plugin code must be between 1 byte and 1 MiB";
        return false;
    }
    std::string safe_name = sanitize_plugin_filename(file_name, err_out);
    if (safe_name.empty()) return false;

    PluginEntry parsed;
    if (!parse_portable_plugin_source(
            code, strip_plugin_ext(safe_name), parsed.info, parsed.rules, parsed.has_js_translator, err_out)) {
        return false;
    }

    std::lock_guard<std::mutex> lock(mu_);
    for (const auto &e : entries_) {
        if (e.info.id == parsed.info.id && e.info.origin == "builtin") {
            if (err_out) *err_out = "Cannot overwrite builtin plugin id: " + parsed.info.id;
            return false;
        }
    }

    std::error_code ec;
    std::filesystem::create_directories(plugins_dir_, ec);
    if (ec) {
        if (err_out) *err_out = "Failed to create plugins directory";
        return false;
    }

    std::filesystem::path target = (plugins_dir_ / util::path_from_utf8(safe_name)).lexically_normal();
    if (target.parent_path() != plugins_dir_.lexically_normal()) {
        if (err_out) *err_out = "Resolved target escaped plugins directory";
        return false;
    }

    {
        std::ofstream ofs(target, std::ios::binary | std::ios::trunc);
        if (!ofs.is_open()) {
            if (err_out) *err_out = "Failed to write plugin file";
            return false;
        }
        ofs.write(code.data(), static_cast<std::streamsize>(code.size()));
        ofs.flush();
        if (!ofs.good()) {
            if (err_out) *err_out = "I/O error writing plugin file";
            return false;
        }
    }

    parsed.info.origin = "user";
    parsed.info.file_path = util::path_to_utf8(target);
    parsed.info.loaded_at = epoch_now_ms();
    apply_persisted_to_entry_locked(parsed);

    auto existing = std::find_if(entries_.begin(), entries_.end(), [&](const PluginEntry &x) {
        return x.info.id == parsed.info.id;
    });
    if (existing != entries_.end()) {
        parsed.info.reload_count = existing->info.reload_count + 1;
        *existing = parsed;
    } else {
        entries_.push_back(parsed);
    }
    save_persisted_settings_locked();
    if (installed_out) *installed_out = parsed.info;
    return true;
}

bool PluginManager::remove_plugin(std::string_view id, std::string *err_out) {
    std::lock_guard<std::mutex> lock(mu_);
    auto it = std::find_if(entries_.begin(), entries_.end(), [&](const PluginEntry &x) {
        return x.info.id == id;
    });
    if (it == entries_.end()) {
        if (err_out) *err_out = "Plugin not found: " + std::string(id);
        return false;
    }
    if (it->info.origin == "builtin") {
        if (err_out) *err_out = "Builtin plugins cannot be removed; disable them instead";
        return false;
    }

    if (!it->info.file_path.empty()) {
        std::error_code ec;
        auto fp = util::path_from_utf8(it->info.file_path);
        if (std::filesystem::exists(fp, ec) && std::filesystem::is_regular_file(fp, ec)) {
            std::filesystem::remove(fp, ec);
        }
    }
    persisted_.erase(it->info.id);
    entries_.erase(it);
    save_persisted_settings_locked();
    return true;
}

// ---------------------------------------------------------------------------
// Portable & Builtin Declarative Candidate Translation
// ---------------------------------------------------------------------------
std::vector<proto::CandidateItem> PluginManager::translate(
    std::string_view raw_input,
    std::string_view /*schema_id*/,
    std::string_view /*surrounding_ctx*/) const {
    if (raw_input.empty()) return {};

    std::lock_guard<std::mutex> lock(mu_);
    std::vector<proto::CandidateItem> out;
    const std::string lower_raw = to_lower_copy(raw_input);

    for (const auto &e : entries_) {
        if (!e.info.enabled) continue;
        if (e.info.id == "quick_templates") {
            const auto &vals = e.info.settings_values;
            if (lower_raw == "/mail") {
                std::string mail = vals.value("email", std::string("user@example.com"));
                if (!mail.empty()) {
                    out.push_back({"qt_mail", mail, "常用邮箱", "模板", "quick_templates", 210.0, 0, ""});
                }
            } else if (lower_raw == "/sig") {
                std::string sig_tpl = vals.value("signature", std::string("Best regards — {{date}}"));
                std::string expanded = expand_template_vars(sig_tpl, raw_input, "", vals);
                if (!expanded.empty()) {
                    out.push_back({"qt_sig", expanded, "个人签名", "模板", "quick_templates", 210.0, 0, ""});
                }
            } else if (lower_raw == "/addr") {
                std::string addr = vals.value("address", std::string());
                out.push_back({
                    "qt_addr",
                    addr.empty() ? "请在设置与插件中心配置常用地址" : addr,
                    "常用地址",
                    "模板",
                    "quick_templates",
                    210.0,
                    0,
                    addr.empty() ? "open_settings" : "",
                });
            }
            continue;
        }

        if (e.info.origin != "user" || e.rules.empty()) continue;

        size_t rule_idx = 0;
        for (const auto &r : e.rules) {
            ++rule_idx;
            bool matched = false;
            std::string args;
            std::string rendered = r.output_template;

            if (!r.exact.empty()) {
                if (raw_input == r.exact) matched = true;
            } else if (!r.prefix.empty()) {
                if (raw_input == r.prefix) {
                    matched = true;
                } else if (starts_with_sv(raw_input, r.prefix) &&
                           (r.prefix.back() == ' ' ||
                            (raw_input.size() > r.prefix.size() && raw_input[r.prefix.size()] == ' '))) {
                    matched = true;
                    args = trim_copy(raw_input.substr(r.prefix.size()));
                }
            } else if (!r.regex_pattern.empty()) {
                try {
                    std::regex re(r.regex_pattern);
                    std::cmatch m;
                    if (std::regex_match(raw_input.data(), raw_input.data() + raw_input.size(), m, re)) {
                        matched = true;
                        if (m.size() > 1) args = m[1].str();
                        for (size_t g = 1; g < m.size() && g <= 9; ++g) {
                            replace_all_inplace(rendered, "$" + std::to_string(g), m[g].str());
                        }
                    }
                } catch (...) {
                }
            }

            if (matched) {
                out.push_back({
                    "plug_" + e.info.id + "_" + std::to_string(rule_idx),
                    expand_template_vars(rendered, raw_input, args, e.info.settings_values),
                    r.comment.empty() ? e.info.name : expand_template_vars(r.comment, raw_input, args, e.info.settings_values),
                    r.badge.empty() ? "插件" : r.badge,
                    e.info.id,
                    r.score,
                    0,
                    "",
                });
            }
        }
    }
    return out;
}

} // namespace nexime::engine
