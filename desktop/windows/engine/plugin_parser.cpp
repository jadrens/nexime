#include "engine/plugin_manager.hpp"
#include "engine/plugin_manager_internal.hpp"

#include <algorithm>
#include <cctype>
#include <cstdint>
#include <initializer_list>

namespace nexime::engine {

namespace {

using nlohmann::json;
using namespace plugin_detail;

void append_utf8_cp(std::string &out, uint32_t cp) {
    if (cp <= 0x7F) {
        out.push_back(static_cast<char>(cp));
    } else if (cp <= 0x7FF) {
        out.push_back(static_cast<char>(0xC0 | ((cp >> 6) & 0x1F)));
        out.push_back(static_cast<char>(0x80 | (cp & 0x3F)));
    } else if (cp <= 0xFFFF) {
        out.push_back(static_cast<char>(0xE0 | ((cp >> 12) & 0x0F)));
        out.push_back(static_cast<char>(0x80 | ((cp >> 6) & 0x3F)));
        out.push_back(static_cast<char>(0x80 | (cp & 0x3F)));
    } else if (cp <= 0x10FFFF) {
        out.push_back(static_cast<char>(0xF0 | ((cp >> 18) & 0x07)));
        out.push_back(static_cast<char>(0x80 | ((cp >> 12) & 0x3F)));
        out.push_back(static_cast<char>(0x80 | ((cp >> 6) & 0x3F)));
        out.push_back(static_cast<char>(0x80 | (cp & 0x3F)));
    }
}

class JsLiteralParser {
public:
    explicit JsLiteralParser(std::string_view src, size_t start_pos = 0)
        : s_(src), pos_(start_pos) {}

    bool parse_root_object(json &out) {
        skip_ws_and_comments();
        if (pos_ >= s_.size() || s_[pos_] != '{') return false;
        out = parse_object(0);
        return !err_ && out.is_object();
    }

    static std::optional<size_t> find_define_plugin_object(std::string_view src) {
        size_t search = 0;
        while (search < src.size()) {
            size_t idx = src.find("definePlugin", search);
            if (idx == std::string_view::npos) break;
            search = idx + 12;

            if (idx > 0) {
                unsigned char prev = static_cast<unsigned char>(src[idx - 1]);
                if (std::isalnum(prev) || prev == '_' || prev == '$') continue;
                size_t back = idx;
                while (back > 0 && std::isspace(static_cast<unsigned char>(src[back - 1]))) --back;
                if (back >= 8 && src.substr(back - 8, 8) == "function") continue;
            }

            JsLiteralParser p(src, idx + 12);
            p.skip_ws_and_comments();
            if (p.pos_ < src.size() && src[p.pos_] == '(') {
                ++p.pos_;
                p.skip_ws_and_comments();
                if (p.pos_ < src.size() && src[p.pos_] == '{') {
                    return p.pos_;
                }
            }
        }

        for (std::string_view marker : {std::string_view("export default"), std::string_view("module.exports")}) {
            size_t idx = src.find(marker);
            if (idx != std::string_view::npos) {
                size_t brace = src.find('{', idx + marker.size());
                if (brace != std::string_view::npos) return brace;
            }
        }
        return std::nullopt;
    }

private:
    std::string_view s_;
    size_t pos_ = 0;
    bool err_ = false;

    static bool is_ident_start(unsigned char c) {
        return std::isalpha(c) || c == '_' || c == '$';
    }
    static bool is_ident_cont(unsigned char c) {
        return std::isalnum(c) || c == '_' || c == '$' || c == '-';
    }

    void skip_ws_and_comments() {
        while (pos_ < s_.size()) {
            unsigned char c = static_cast<unsigned char>(s_[pos_]);
            if (std::isspace(c)) {
                ++pos_;
                continue;
            }
            if (c == '/' && pos_ + 1 < s_.size()) {
                if (s_[pos_ + 1] == '/') {
                    pos_ += 2;
                    while (pos_ < s_.size() && s_[pos_] != '\n') ++pos_;
                    continue;
                }
                if (s_[pos_ + 1] == '*') {
                    pos_ += 2;
                    while (pos_ + 1 < s_.size() && !(s_[pos_] == '*' && s_[pos_ + 1] == '/')) {
                        ++pos_;
                    }
                    pos_ = std::min(s_.size(), pos_ + 2);
                    continue;
                }
            }
            break;
        }
    }

    std::string parse_quoted_string() {
        char quote = s_[pos_++];
        std::string out;
        while (pos_ < s_.size()) {
            char c = s_[pos_++];
            if (c == quote) return out;
            if (c == '\\' && pos_ < s_.size()) {
                char esc = s_[pos_++];
                switch (esc) {
                    case 'n': out.push_back('\n'); break;
                    case 'r': out.push_back('\r'); break;
                    case 't': out.push_back('\t'); break;
                    case 'b': out.push_back('\b'); break;
                    case 'f': out.push_back('\f'); break;
                    case '\\': out.push_back('\\'); break;
                    case '\'': out.push_back('\''); break;
                    case '"': out.push_back('"'); break;
                    case '`': out.push_back('`'); break;
                    case 'u': {
                        if (pos_ + 4 <= s_.size()) {
                            uint32_t cp = 0;
                            bool ok = true;
                            for (int i = 0; i < 4; ++i) {
                                char h = s_[pos_ + i];
                                cp <<= 4;
                                if (h >= '0' && h <= '9') cp |= static_cast<uint32_t>(h - '0');
                                else if (h >= 'a' && h <= 'f') cp |= static_cast<uint32_t>(10 + h - 'a');
                                else if (h >= 'A' && h <= 'F') cp |= static_cast<uint32_t>(10 + h - 'A');
                                else ok = false;
                            }
                            if (ok) {
                                pos_ += 4;
                                append_utf8_cp(out, cp);
                                break;
                            }
                        }
                        out.push_back('u');
                        break;
                    }
                    default:
                        out.push_back(esc);
                        break;
                }
            } else {
                out.push_back(c);
            }
        }
        err_ = true;
        return out;
    }

    std::string parse_ident() {
        size_t start = pos_;
        while (pos_ < s_.size() && is_ident_cont(static_cast<unsigned char>(s_[pos_]))) {
            ++pos_;
        }
        return std::string(s_.substr(start, pos_ - start));
    }

    void skip_balanced_expression() {
        int braces = 0, parens = 0, brackets = 0;
        while (pos_ < s_.size()) {
            skip_ws_and_comments();
            if (pos_ >= s_.size()) break;
            char c = s_[pos_];
            if (c == '\'' || c == '"' || c == '`') {
                (void)parse_quoted_string();
                continue;
            }
            if (c == '{') ++braces;
            else if (c == '}') {
                if (braces == 0 && parens == 0 && brackets == 0) return;
                --braces;
            } else if (c == '(') ++parens;
            else if (c == ')') {
                if (braces == 0 && parens == 0 && brackets == 0) return;
                --parens;
            } else if (c == '[') ++brackets;
            else if (c == ']') {
                if (braces == 0 && parens == 0 && brackets == 0) return;
                --brackets;
            } else if (c == ',' && braces == 0 && parens == 0 && brackets == 0) {
                return;
            }
            ++pos_;
        }
    }

    json parse_object(int depth) {
        if (depth > 48 || pos_ >= s_.size() || s_[pos_] != '{') {
            err_ = true;
            return json::object();
        }
        ++pos_;
        json obj = json::object();
        while (pos_ < s_.size() && !err_) {
            skip_ws_and_comments();
            if (pos_ >= s_.size()) {
                err_ = true;
                break;
            }
            if (s_[pos_] == '}') {
                ++pos_;
                return obj;
            }
            if (s_[pos_] == ',') {
                ++pos_;
                continue;
            }
            if (pos_ + 3 <= s_.size() && s_.substr(pos_, 3) == "...") {
                pos_ += 3;
                skip_balanced_expression();
                continue;
            }

            std::string key;
            char c = s_[pos_];
            if (c == '\'' || c == '"' || c == '`') {
                key = parse_quoted_string();
            } else if (is_ident_start(static_cast<unsigned char>(c)) ||
                       std::isdigit(static_cast<unsigned char>(c))) {
                key = parse_ident();
            } else {
                skip_balanced_expression();
                continue;
            }

            skip_ws_and_comments();
            if (key == "async" && pos_ < s_.size() && is_ident_start(static_cast<unsigned char>(s_[pos_]))) {
                key = parse_ident();
                skip_ws_and_comments();
            }

            if (pos_ < s_.size() && s_[pos_] == '(') {
                skip_balanced_expression();
                obj[key] = "__js_fn__";
                continue;
            }
            if (pos_ >= s_.size() || s_[pos_] != ':') {
                obj[key] = nullptr;
                continue;
            }
            ++pos_;
            obj[key] = parse_value(depth + 1);
            skip_ws_and_comments();
            if (pos_ < s_.size() && s_[pos_] == ',') ++pos_;
        }
        return obj;
    }

    json parse_array(int depth) {
        if (depth > 48 || pos_ >= s_.size() || s_[pos_] != '[') {
            err_ = true;
            return json::array();
        }
        ++pos_;
        json arr = json::array();
        while (pos_ < s_.size() && !err_) {
            skip_ws_and_comments();
            if (pos_ >= s_.size()) {
                err_ = true;
                break;
            }
            if (s_[pos_] == ']') {
                ++pos_;
                return arr;
            }
            if (s_[pos_] == ',') {
                ++pos_;
                continue;
            }
            arr.push_back(parse_value(depth + 1));
            skip_ws_and_comments();
            if (pos_ < s_.size() && s_[pos_] == ',') ++pos_;
        }
        return arr;
    }

    json parse_value(int depth) {
        skip_ws_and_comments();
        if (pos_ >= s_.size()) return nullptr;
        char c = s_[pos_];
        if (c == '{') return parse_object(depth);
        if (c == '[') return parse_array(depth);
        if (c == '\'' || c == '"' || c == '`') return parse_quoted_string();

        if (c == '/' && pos_ + 1 < s_.size() && s_[pos_ + 1] != '/' && s_[pos_ + 1] != '*') {
            ++pos_;
            std::string pat;
            bool in_class = false;
            while (pos_ < s_.size()) {
                char rc = s_[pos_++];
                if (rc == '\\' && pos_ < s_.size()) {
                    pat.push_back(rc);
                    pat.push_back(s_[pos_++]);
                    continue;
                }
                if (rc == '[') in_class = true;
                else if (rc == ']') in_class = false;
                else if (rc == '/' && !in_class) break;
                pat.push_back(rc);
            }
            while (pos_ < s_.size() && std::isalpha(static_cast<unsigned char>(s_[pos_]))) ++pos_;
            return pat;
        }

        if (c == '-' || c == '+' || std::isdigit(static_cast<unsigned char>(c))) {
            size_t start = pos_;
            if (s_[pos_] == '-' || s_[pos_] == '+') ++pos_;
            bool is_float = false;
            while (pos_ < s_.size()) {
                char nc = s_[pos_];
                if (std::isdigit(static_cast<unsigned char>(nc)) || nc == '_') {
                    ++pos_;
                } else if (nc == '.' || nc == 'e' || nc == 'E' ||
                           ((nc == '+' || nc == '-') && pos_ > start &&
                            (s_[pos_ - 1] == 'e' || s_[pos_ - 1] == 'E'))) {
                    is_float = true;
                    ++pos_;
                } else {
                    break;
                }
            }
            std::string num_str;
            for (char nc : s_.substr(start, pos_ - start)) {
                if (nc != '_' && nc != '+') num_str.push_back(nc);
                else if (nc == '+' && !num_str.empty() &&
                         (num_str.back() == 'e' || num_str.back() == 'E')) {
                    num_str.push_back(nc);
                }
            }
            try {
                if (is_float) return std::stod(num_str);
                return static_cast<int64_t>(std::stoll(num_str));
            } catch (...) {
                return 0;
            }
        }

        if (is_ident_start(static_cast<unsigned char>(c))) {
            size_t save = pos_;
            std::string id = parse_ident();
            skip_ws_and_comments();
            if (pos_ + 1 < s_.size() && s_[pos_] == '=' && s_[pos_ + 1] == '>') {
                pos_ = save;
                skip_balanced_expression();
                return "__js_fn__";
            }
            if (id == "function" || id == "async") {
                pos_ = save;
                skip_balanced_expression();
                return "__js_fn__";
            }
            if (id == "true") return true;
            if (id == "false") return false;
            if (id == "null" || id == "undefined") return nullptr;
            skip_balanced_expression();
            return "__js_fn__";
        }

        skip_balanced_expression();
        return "__js_fn__";
    }
};

std::vector<std::string> parse_string_list(const json &j) {
    std::vector<std::string> out;
    if (j.is_array()) {
        for (const auto &el : j) {
            if (el.is_string() && !el.get<std::string>().empty()) out.push_back(el.get<std::string>());
        }
    } else if (j.is_string() && !j.get<std::string>().empty()) {
        out.push_back(j.get<std::string>());
    }
    return out;
}

PluginSettingField parse_setting_field(const json &f) {
    PluginSettingField field;
    field.key = f.value("key", std::string());
    field.label = f.value("label", field.key);
    field.description = f.value("description", std::string());
    field.type = f.value("type", std::string("string"));

    if (f.contains("defaultValue") && !f["defaultValue"].is_null()) field.default_value = f["defaultValue"];
    else if (f.contains("default") && !f["default"].is_null()) field.default_value = f["default"];
    else if (f.contains("default_value") && !f["default_value"].is_null()) field.default_value = f["default_value"];
    else if (field.type == "boolean") field.default_value = false;
    else if (field.type == "number") field.default_value = 0;
    else field.default_value = "";

    if (f.contains("min") && f["min"].is_number()) field.min = f["min"].get<double>();
    if (f.contains("max") && f["max"].is_number()) field.max = f["max"].get<double>();
    if (f.contains("options") && f["options"].is_array()) {
        for (const auto &opt : f["options"]) {
            if (opt.is_object()) {
                std::string val = json_scalar_to_string(opt.contains("value") ? opt["value"] : json(""));
                std::string lbl = opt.value("label", val);
                if (!val.empty()) field.options.push_back({std::move(lbl), std::move(val)});
            } else if (opt.is_string() || opt.is_number()) {
                std::string val = json_scalar_to_string(opt);
                if (!val.empty()) field.options.push_back({val, val});
            }
        }
    }
    return field;
}

void parse_declarative_rules_from_json(const json &root, std::vector<PluginDeclarativeRule> &rules) {
    auto parse_rule_obj = [&](const json &r) {
        if (!r.is_object()) return;
        PluginDeclarativeRule dr;
        dr.prefix = r.value("prefix", r.value("trigger", std::string()));
        dr.exact = r.value("exact", r.value("match", std::string()));
        dr.regex_pattern = r.value("regex", r.value("pattern", std::string()));
        if (r.contains("template") && r["template"].is_string()) dr.output_template = r["template"].get<std::string>();
        else if (r.contains("text") && r["text"].is_string()) dr.output_template = r["text"].get<std::string>();
        else if (r.contains("output") && r["output"].is_string()) dr.output_template = r["output"].get<std::string>();
        dr.comment = r.value("comment", std::string());
        dr.badge = r.value("badge", std::string());
        if (r.contains("score") && r["score"].is_number()) dr.score = r["score"].get<double>();
        if ((!dr.prefix.empty() || !dr.exact.empty() || !dr.regex_pattern.empty()) &&
            !dr.output_template.empty()) {
            rules.push_back(std::move(dr));
        }
    };

    for (const char *arr_key : {"rules", "templates", "commands"}) {
        if (!root.contains(arr_key)) continue;
        const auto &node = root[arr_key];
        if (node.is_array()) {
            for (const auto &item : node) parse_rule_obj(item);
        } else if (node.is_object()) {
            for (auto it = node.begin(); it != node.end(); ++it) {
                if (it.value().is_string()) {
                    PluginDeclarativeRule dr;
                    dr.exact = it.key();
                    dr.output_template = it.value().get<std::string>();
                    rules.push_back(std::move(dr));
                } else if (it.value().is_object()) {
                    json copy = it.value();
                    if (!copy.contains("prefix") && !copy.contains("exact") && !copy.contains("trigger")) {
                        copy["prefix"] = it.key();
                    }
                    parse_rule_obj(copy);
                }
            }
        }
    }
}

} // namespace

std::string PluginManager::sanitize_plugin_filename(
    std::string_view raw_name,
    std::string *err_out) {
    std::string trimmed = trim_copy(raw_name);
    if (trimmed.empty() || trimmed.size() > 128) {
        if (err_out) *err_out = "Invalid plugin file name length";
        return {};
    }
    if (trimmed.front() == '.' ||
        trimmed.find("..") != std::string::npos ||
        trimmed.find('/') != std::string::npos ||
        trimmed.find('\\') != std::string::npos ||
        trimmed.find(':') != std::string::npos ||
        trimmed.find('\0') != std::string::npos) {
        if (err_out) *err_out = "Path traversal or directory separators are not allowed";
        return {};
    }
    for (unsigned char c : trimmed) {
        if (!(std::isalnum(c) || c == '.' || c == '_' || c == '-')) {
            if (err_out) *err_out = "Plugin file name contains disallowed characters";
            return {};
        }
    }
    std::string lower = to_lower_copy(trimmed);
    if (ends_with_sv(lower, ".nexplugin.js") ||
        ends_with_sv(lower, ".js") ||
        ends_with_sv(lower, ".json")) {
        return trimmed;
    }
    if (trimmed.find('.') == std::string::npos) {
        return trimmed + ".nexplugin.js";
    }
    if (err_out) *err_out = "Plugin extension must be .nexplugin.js, .js, or .json";
    return {};
}

bool PluginManager::parse_portable_plugin_source(
    std::string_view source,
    std::string_view fallback_id,
    PluginDiagnosticInfo &out_info,
    std::vector<PluginDeclarativeRule> &out_rules,
    bool &out_has_js_translator,
    std::string *err_out) {
    out_rules.clear();
    out_has_js_translator = false;

    json root;
    std::string trimmed = trim_copy(source);
    if (trimmed.empty()) {
        if (err_out) *err_out = "Empty plugin source";
        return false;
    }
    if (trimmed.front() == '{') {
        root = json::parse(trimmed, nullptr, false);
        if (root.is_discarded() || !root.is_object()) {
            JsLiteralParser jp(trimmed, 0);
            if (!jp.parse_root_object(root)) {
                if (err_out) *err_out = "Failed to parse plugin object";
                return false;
            }
        }
    } else {
        auto obj_pos = JsLiteralParser::find_define_plugin_object(source);
        if (!obj_pos.has_value()) {
            if (err_out) *err_out = "Could not locate definePlugin({ ... }) metadata object";
            return false;
        }
        JsLiteralParser jp(source, *obj_pos);
        if (!jp.parse_root_object(root)) {
            if (err_out) *err_out = "Malformed definePlugin({ ... }) object literal";
            return false;
        }
    }

    out_info.id = trim_copy(root.value("id", std::string(fallback_id)));
    if (out_info.id.empty()) {
        if (err_out) *err_out = "Plugin must declare a non-empty 'id'";
        return false;
    }
    out_info.name = root.value("name", out_info.id);
    out_info.version = root.value("version", std::string("1.0.0"));
    out_info.description = root.value("description", std::string());
    out_info.triggers = parse_string_list(root.contains("triggers") ? root["triggers"] : json::array());
    out_info.platforms = parse_string_list(root.contains("platforms") ? root["platforms"] : json::array());
    if (out_info.platforms.empty()) {
        out_info.platforms = {"linux", "android", "windows"};
    }

    out_info.settings_schema.clear();
    const json *schema_node = nullptr;
    if (root.contains("settings") && root["settings"].is_array()) schema_node = &root["settings"];
    else if (root.contains("settingsSchema") && root["settingsSchema"].is_array()) schema_node = &root["settingsSchema"];
    if (schema_node) {
        for (const auto &f : *schema_node) {
            if (!f.is_object()) continue;
            auto parsed = parse_setting_field(f);
            if (!parsed.key.empty()) out_info.settings_schema.push_back(std::move(parsed));
        }
    }

    out_info.settings_values = json::object();
    for (const auto &f : out_info.settings_schema) {
        out_info.settings_values[f.key] = f.default_value;
    }
    out_info.settings_panel =
        (root.contains("settingsPanel") && root["settingsPanel"].is_object()) ? root["settingsPanel"] : json(nullptr);

    parse_declarative_rules_from_json(root, out_rules);

    out_info.hooks.clear();
    if (root.contains("translators") && root["translators"].is_array()) {
        out_has_js_translator = !root["translators"].empty();
        for (const auto &tr : root["translators"]) {
            if (tr.is_object()) parse_declarative_rules_from_json(tr, out_rules);
        }
        out_info.hooks.push_back("translators(sync)");
    }
    if (!out_rules.empty()) {
        out_info.hooks.push_back("rules(" + std::to_string(out_rules.size()) + ")");
        for (const auto &r : out_rules) {
            std::string trig = !r.prefix.empty() ? r.prefix : r.exact;
            if (!trig.empty() &&
                std::find(out_info.triggers.begin(), out_info.triggers.end(), trig) == out_info.triggers.end()) {
                out_info.triggers.push_back(trig);
            }
        }
    }
    if (!out_info.settings_schema.empty()) {
        out_info.hooks.push_back("settings(" + std::to_string(out_info.settings_schema.size()) + ")");
    }
    return true;
}

} // namespace nexime::engine
