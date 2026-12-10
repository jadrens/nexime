#include "engine/pipeline.hpp"
#include "engine/pipeline_internal.hpp"

#include <algorithm>
#include <cctype>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <ctime>
#include <fstream>
#include <iomanip>
#include <sstream>

#include "common/utf8_win.hpp"

#ifdef _WIN32
#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>
// Avoid WinUser RegisterHotKey macro collisions with nexime::proto::MOD_*
#ifdef MOD_ALT
#undef MOD_ALT
#endif
#ifdef MOD_SHIFT
#undef MOD_SHIFT
#endif
#endif

namespace nexime::engine {

namespace {

using namespace detail;

// ---------------------------------------------------------------------------
// Safe recursive-descent scientific math evaluator for `/calc` and `=`
// ---------------------------------------------------------------------------
class MathParser {
public:
    explicit MathParser(std::string_view input) : s_(input) {}

    bool parse(double &out) {
        pos_ = 0;
        depth_ = 0;
        err_ = false;
        skip_ws();
        if (pos_ >= s_.size()) return false;
        double v = parse_expr();
        skip_ws();
        if (err_ || pos_ != s_.size() || !std::isfinite(v)) return false;
        out = v;
        return true;
    }

private:
    static constexpr int kMaxDepth = 64;
    static constexpr double kPi = 3.14159265358979323846;
    static constexpr double kE  = 2.71828182845904523536;

    std::string_view s_;
    size_t pos_ = 0;
    int depth_ = 0;
    bool err_ = false;

    void skip_ws() {
        while (pos_ < s_.size() && std::isspace(static_cast<unsigned char>(s_[pos_]))) {
            ++pos_;
        }
    }

    char peek() const {
        return pos_ < s_.size() ? s_[pos_] : '\0';
    }

    bool match(char c) {
        skip_ws();
        if (pos_ < s_.size() && s_[pos_] == c) {
            ++pos_;
            return true;
        }
        return false;
    }

    double parse_expr() {
        if (++depth_ > kMaxDepth) {
            err_ = true;
            return 0.0;
        }
        double v = parse_term();
        while (!err_) {
            skip_ws();
            char c = peek();
            if (c == '+') {
                ++pos_;
                v += parse_term();
            } else if (c == '-') {
                ++pos_;
                v -= parse_term();
            } else {
                break;
            }
        }
        --depth_;
        return v;
    }

    double parse_term() {
        double v = parse_unary();
        while (!err_) {
            skip_ws();
            char c = peek();
            if (c == '*' && !(pos_ + 1 < s_.size() && s_[pos_ + 1] == '*')) {
                ++pos_;
                v *= parse_unary();
            } else if (c == '/') {
                ++pos_;
                double r = parse_unary();
                if (std::fabs(r) < 1e-18) {
                    err_ = true;
                    return 0.0;
                }
                v /= r;
            } else if (c == '%') {
                ++pos_;
                double r = parse_unary();
                if (std::fabs(r) < 1e-18) {
                    err_ = true;
                    return 0.0;
                }
                v = std::fmod(v, r);
            } else {
                break;
            }
        }
        return v;
    }

    double parse_unary() {
        skip_ws();
        char c = peek();
        if (c == '+') {
            ++pos_;
            return parse_unary();
        }
        if (c == '-') {
            ++pos_;
            return -parse_unary();
        }
        return parse_power();
    }

    double parse_power() {
        double base = parse_primary();
        skip_ws();
        if (!err_ && pos_ < s_.size()) {
            if (s_[pos_] == '^') {
                ++pos_;
                double exp = parse_unary();
                base = std::pow(base, exp);
            } else if (s_[pos_] == '*' && pos_ + 1 < s_.size() && s_[pos_ + 1] == '*') {
                pos_ += 2;
                double exp = parse_unary();
                base = std::pow(base, exp);
            }
        }
        return base;
    }

    double parse_primary() {
        skip_ws();
        if (err_ || pos_ >= s_.size()) {
            err_ = true;
            return 0.0;
        }
        char c = peek();
        if (c == '(') {
            ++pos_;
            double v = parse_expr();
            if (!match(')')) {
                err_ = true;
                return 0.0;
            }
            return v;
        }
        if (std::isdigit(static_cast<unsigned char>(c)) || c == '.') {
            return parse_number();
        }
        if (std::isalpha(static_cast<unsigned char>(c)) || c == '_') {
            return parse_ident();
        }
        err_ = true;
        return 0.0;
    }

    double parse_number() {
        skip_ws();
        // Hex 0x... or Binary 0b...
        if (pos_ + 2 < s_.size() && s_[pos_] == '0' &&
            (s_[pos_ + 1] == 'x' || s_[pos_ + 1] == 'X')) {
            pos_ += 2;
            uint64_t acc = 0;
            size_t digits = 0;
            while (pos_ < s_.size() && std::isxdigit(static_cast<unsigned char>(s_[pos_]))) {
                char d = s_[pos_++];
                uint64_t v = (d >= '0' && d <= '9') ? (d - '0')
                           : (d >= 'a' && d <= 'f') ? (10 + d - 'a')
                                                    : (10 + d - 'A');
                acc = (acc << 4) | v;
                ++digits;
            }
            if (digits == 0) {
                err_ = true;
                return 0.0;
            }
            return static_cast<double>(acc);
        }
        if (pos_ + 2 < s_.size() && s_[pos_] == '0' &&
            (s_[pos_ + 1] == 'b' || s_[pos_ + 1] == 'B')) {
            pos_ += 2;
            uint64_t acc = 0;
            size_t digits = 0;
            while (pos_ < s_.size() && (s_[pos_] == '0' || s_[pos_] == '1')) {
                acc = (acc << 1) | static_cast<uint64_t>(s_[pos_++] - '0');
                ++digits;
            }
            if (digits == 0) {
                err_ = true;
                return 0.0;
            }
            return static_cast<double>(acc);
        }

        size_t start = pos_;
        bool seen_dot = false;
        while (pos_ < s_.size()) {
            char ch = s_[pos_];
            if (std::isdigit(static_cast<unsigned char>(ch))) {
                ++pos_;
            } else if (ch == '.' && !seen_dot) {
                seen_dot = true;
                ++pos_;
            } else {
                break;
            }
        }
        if (pos_ < s_.size() && (s_[pos_] == 'e' || s_[pos_] == 'E')) {
            size_t save = pos_;
            ++pos_;
            if (pos_ < s_.size() && (s_[pos_] == '+' || s_[pos_] == '-')) ++pos_;
            size_t exp_digits = 0;
            while (pos_ < s_.size() && std::isdigit(static_cast<unsigned char>(s_[pos_]))) {
                ++pos_;
                ++exp_digits;
            }
            if (exp_digits == 0) pos_ = save;
        }
        std::string num_str(s_.substr(start, pos_ - start));
        try {
            size_t consumed = 0;
            double v = std::stod(num_str, &consumed);
            if (consumed != num_str.size()) {
                err_ = true;
                return 0.0;
            }
            return v;
        } catch (...) {
            err_ = true;
            return 0.0;
        }
    }

    double parse_ident() {
        size_t start = pos_;
        while (pos_ < s_.size() &&
               (std::isalnum(static_cast<unsigned char>(s_[pos_])) || s_[pos_] == '_')) {
            ++pos_;
        }
        std::string name = to_lower_ascii(s_.substr(start, pos_ - start));
        skip_ws();
        if (peek() == '(') {
            ++pos_;
            std::vector<double> args;
            skip_ws();
            if (peek() != ')') {
                args.push_back(parse_expr());
                while (!err_ && match(',')) {
                    args.push_back(parse_expr());
                }
            }
            if (!match(')')) {
                err_ = true;
                return 0.0;
            }
            if (args.size() == 1) {
                double a = args[0];
                if (name == "sqrt") {
                    if (a < 0.0) { err_ = true; return 0.0; }
                    return std::sqrt(a);
                }
                if (name == "sin") return std::sin(a);
                if (name == "cos") return std::cos(a);
                if (name == "tan") return std::tan(a);
                if (name == "asin") return std::asin(a);
                if (name == "acos") return std::acos(a);
                if (name == "atan") return std::atan(a);
                if (name == "log" || name == "log10") {
                    if (a <= 0.0) { err_ = true; return 0.0; }
                    return std::log10(a);
                }
                if (name == "log2") {
                    if (a <= 0.0) { err_ = true; return 0.0; }
                    return std::log2(a);
                }
                if (name == "ln") {
                    if (a <= 0.0) { err_ = true; return 0.0; }
                    return std::log(a);
                }
                if (name == "exp") return std::exp(a);
                if (name == "abs" || name == "fabs") return std::fabs(a);
                if (name == "floor") return std::floor(a);
                if (name == "ceil") return std::ceil(a);
                if (name == "round") return std::round(a);
            } else if (args.size() == 2) {
                if (name == "pow") return std::pow(args[0], args[1]);
                if (name == "max") return std::max(args[0], args[1]);
                if (name == "min") return std::min(args[0], args[1]);
            }
            err_ = true;
            return 0.0;
        }

        if (name == "pi") return kPi;
        if (name == "e") return kE;
        if (name == "tau") return 2.0 * kPi;
        err_ = true;
        return 0.0;
    }
};

std::string format_number_clean(double v, int precision = 10) {
    precision = std::clamp(precision, 0, 15);
    if (std::fabs(v) < 1e-12) v = 0.0;
    double rounded = std::round(v);
    if ((precision == 0 || std::fabs(v - rounded) < 1e-9) && std::fabs(rounded) <= 9e15) {
        return std::to_string(static_cast<int64_t>(rounded));
    }
    std::ostringstream oss;
    oss << std::fixed << std::setprecision(precision) << v;
    std::string s = oss.str();
    if (s.find('.') != std::string::npos) {
        while (!s.empty() && s.back() == '0') s.pop_back();
        if (!s.empty() && s.back() == '.') s.pop_back();
    }
    return s.empty() || s == "-0" ? "0" : s;
}

std::string format_hex(int64_t v) {
    std::ostringstream oss;
    if (v < 0) {
        oss << "-0x" << std::uppercase << std::hex << static_cast<uint64_t>(-(v + 1)) + 1ULL;
    } else {
        oss << "0x" << std::uppercase << std::hex << static_cast<uint64_t>(v);
    }
    return oss.str();
}

std::string format_bin(int64_t v) {
    uint64_t u = (v < 0) ? (static_cast<uint64_t>(-(v + 1)) + 1ULL) : static_cast<uint64_t>(v);
    if (u == 0) return "0b0";
    std::string bits;
    while (u > 0) {
        bits.push_back((u & 1ULL) ? '1' : '0');
        u >>= 1ULL;
    }
    std::reverse(bits.begin(), bits.end());
    return (v < 0 ? "-0b" : "0b") + bits;
}

bool get_local_tm(std::time_t now, std::tm &out) {
#ifdef _WIN32
    return localtime_s(&out, &now) == 0;
#else
    return localtime_r(&now, &out) != nullptr;
#endif
}

bool get_utc_tm(std::time_t now, std::tm &out) {
#ifdef _WIN32
    return gmtime_s(&out, &now) == 0;
#else
    return gmtime_r(&now, &out) != nullptr;
#endif
}

} // namespace

// ---------------------------------------------------------------------------
// External controls
// ---------------------------------------------------------------------------
void NeximeEngine::set_schema(const std::string &schema_id) {
    ConfigChangedCallback cb;
    UserConfig snap;
    {
        std::lock_guard<std::mutex> lock(mu_);
        if (!has_schema(schema_id)) return;
        cfg_.schema_id = schema_id;
        save_config_locked();
        cb = config_cb_;
        snap = cfg_;
    }
    if (cb) cb(snap);
}

void NeximeEngine::toggle_english_mode() {
    std::lock_guard<std::mutex> lock(mu_);
    english_mode_ = !english_mode_;
    cancel_ai_locked();
    cancel_post_commit_locked();
    for (auto &[_, s] : sessions_) {
        cancel_cloud_locked(s);
        s.clear_compose();
    }
}

void NeximeEngine::set_english_mode(bool en) {
    std::lock_guard<std::mutex> lock(mu_);
    english_mode_ = en;
    if (en) {
        cancel_ai_locked();
        cancel_post_commit_locked();
        for (auto &[_, s] : sessions_) {
            cancel_cloud_locked(s);
            s.clear_compose();
        }
    }
}

void NeximeEngine::toggle_typo_tolerant() {
    ConfigChangedCallback cb;
    UserConfig snap;
    {
        std::lock_guard<std::mutex> lock(mu_);
        cfg_.typo_tolerant = !cfg_.typo_tolerant;
        save_config_locked();
        cb = config_cb_;
        snap = cfg_;
    }
    if (cb) cb(snap);
}

void NeximeEngine::set_ai_enabled(bool enabled) {
    ConfigChangedCallback cb;
    UserConfig snap;
    {
        std::lock_guard<std::mutex> lock(mu_);
        cfg_.ai_enabled = enabled;
        if (!enabled) cancel_ai_locked();
        save_config_locked();
        cb = config_cb_;
        snap = cfg_;
    }
    if (cb) cb(snap);
}

void NeximeEngine::set_theme(const std::string &theme) {
    if (theme != "auto" && theme != "light" && theme != "dark") return;
    ConfigChangedCallback cb;
    UserConfig snap;
    {
        std::lock_guard<std::mutex> lock(mu_);
        cfg_.theme = theme;
        save_config_locked();
        cb = config_cb_;
        snap = cfg_;
    }
    if (cb) cb(snap);
}

void NeximeEngine::set_ui_scale(double scale) {
    if (!std::isfinite(scale) || scale < 0.75 || scale > 1.5) return;
    ConfigChangedCallback cb;
    UserConfig snap;
    {
        std::lock_guard<std::mutex> lock(mu_);
        cfg_.ui_scale = std::round(scale * 100.0) / 100.0;
        save_config_locked();
        cb = config_cb_;
        snap = cfg_;
    }
    if (cb) cb(snap);
}

void NeximeEngine::set_layout(const std::string &layout) {
    if (layout != "horizontal" && layout != "vertical") return;
    ConfigChangedCallback cb;
    UserConfig snap;
    {
        std::lock_guard<std::mutex> lock(mu_);
        cfg_.layout = layout;
        save_config_locked();
        cb = config_cb_;
        snap = cfg_;
    }
    if (cb) cb(snap);
}

void NeximeEngine::set_llm_suggest_config(const LlmSuggestConfig &cfg) {
    ConfigChangedCallback cb;
    UserConfig snap;
    {
        std::lock_guard<std::mutex> lock(mu_);
        cfg_.llm_suggest = cfg;
        if (cfg_.llm_suggest.base_url.empty()) {
            cfg_.llm_suggest.base_url = "https://api.openai.com/v1";
        }
        if (cfg_.llm_suggest.model.empty()) {
            cfg_.llm_suggest.model = "gpt-4o-mini";
        }
        cfg_.llm_suggest.timeout_ms = std::clamp(cfg_.llm_suggest.timeout_ms, 300, 15000);
        llm_suggester_.UpdateConfig(cfg_.llm_suggest);
        if (!cfg_.llm_suggest.enabled) {
            cancel_post_commit_locked();
            for (auto &[_, s] : sessions_) {
                s.clear_post_commit();
            }
        }
        save_config_locked();
        cb = config_cb_;
        snap = cfg_;
    }
    if (cb) cb(snap);
}

void NeximeEngine::set_llm_transport_for_testing(LlmNextSuggester::TransportFn fn, int debounce_ms) {
    std::lock_guard<std::mutex> lock(mu_);
    llm_suggester_.SetTransportForTesting(std::move(fn));
    post_commit_debounce_ms_ = std::max(0, debounce_ms);
}

void NeximeEngine::RequestPostCommitSuggestions(
    const std::string &context,
    uint64_t generation,
    LlmNextSuggester::SuggestionCallback callback) {
    int debounce_ms = 220;
    {
        std::lock_guard<std::mutex> lock(mu_);
        debounce_ms = post_commit_debounce_ms_;
    }
    llm_suggester_.RequestAsync(context, generation, debounce_ms, std::move(callback), 6);
}

void NeximeEngine::ai_sleep_now() {
#ifdef NEXIME_WITH_LLAMA
    std::lock_guard<std::mutex> lock(mu_);
    cancel_ai_locked();
    if (llama_) {
        llama_->sleep_now();
    }
#endif
}

UserConfig NeximeEngine::config() const {
    std::lock_guard<std::mutex> lock(mu_);
    return cfg_;
}

EngineStatusSnapshot NeximeEngine::status() const {
    std::lock_guard<std::mutex> lock(mu_);
    EngineStatusSnapshot st;
    const auto &sc = get_schema(cfg_.schema_id);
    st.schema_id = sc.id;
    st.schema_name = sc.name;
    st.english_mode = english_mode_;
    st.typo_tolerant = cfg_.typo_tolerant;
    st.ui_scale = cfg_.ui_scale;
    st.theme = cfg_.theme;
    st.layout = cfg_.layout;
    st.lexicon_base_loaded = lexicon_.has_base_db();
    st.lexicon_ext_loaded = lexicon_.has_extended_db();
    st.single_char_syllables = lexicon_.single_char_syllable_count();
#ifdef NEXIME_WITH_LLAMA
    st.ai_compiled = true;
    st.ai_available = ai_available_ && (llama_ != nullptr);
    st.ai_enabled = cfg_.ai_enabled;
    st.ai_sleeping = llama_ ? llama_->is_sleeping() : true;
#else
    st.ai_compiled = false;
    st.ai_available = false;
    st.ai_enabled = cfg_.ai_enabled;
    st.ai_sleeping = true;
#endif
    st.model_path = resolved_model_path_;
    return st;
}

bool NeximeEngine::is_english_mode() const {
    std::lock_guard<std::mutex> lock(mu_);
    return english_mode_;
}

std::string NeximeEngine::active_ic() const {
    std::lock_guard<std::mutex> lock(mu_);
    return active_ic_;
}

// ---------------------------------------------------------------------------
// Idle context & Chinese punctuation helpers
// ---------------------------------------------------------------------------
void NeximeEngine::track_idle_passthrough_locked(Session &s, uint32_t sym, char ch) {
    if (sym == proto::SYM_BACKSPACE) {
        s.rolling_ctx = util::utf8_pop_back(s.rolling_ctx);
        global_rolling_ctx_ = util::utf8_pop_back(global_rolling_ctx_);
        if (!s.surrounding_ctx.empty()) {
            s.surrounding_ctx = util::utf8_pop_back(s.surrounding_ctx);
        }
    } else if (sym == proto::SYM_SPACE || sym == proto::SYM_KP_SPACE || ch == ' ') {
        s.append_committed_context(" ");
        global_rolling_ctx_ = util::utf8_tail_codepoints(global_rolling_ctx_ + " ", kMaxCtxChars);
    } else if (ch >= 33 && ch <= 126) {
        std::string one(1, ch);
        s.append_committed_context(one);
        global_rolling_ctx_ = util::utf8_tail_codepoints(global_rolling_ctx_ + one, kMaxCtxChars);
    }
}

std::optional<std::string> NeximeEngine::map_chinese_punct_locked(Session &s, char ch, bool composing) {
    switch (ch) {
        case ',': return "\xEF\xBC\x8C"; // ，
        case '.': return "\xE3\x80\x82"; // 。
        case '?': return "\xEF\xBC\x9F"; // ？
        case '!': return "\xEF\xBC\x81"; // ！
        case ';': return "\xEF\xBC\x9B"; // ；
        case ':': return "\xEF\xBC\x9A"; // ：
        case '(': return "\xEF\xBC\x88"; // （
        case ')': return "\xEF\xBC\x89"; // ）
        case '<': return "\xE3\x80\x8A"; // 《
        case '>': return "\xE3\x80\x8B"; // 》
        case '\\': return "\xE3\x80\x81"; // 、
        case '[': return "\xE3\x80\x90"; // 【
        case ']': return "\xE3\x80\x91"; // 】
        case '$': return "\xEF\xBF\xA5"; // ￥
        case '^': return "\xE2\x80\xA6\xE2\x80\xA6"; // ……
        case '_': return "\xE2\x80\x94\xE2\x80\x94"; // ——
        case '"': {
            std::string out = s.quote_double_open ? "\xE2\x80\x9C" : "\xE2\x80\x9D"; // “ / ”
            s.quote_double_open = !s.quote_double_open;
            return out;
        }
        case '\'': {
            if (composing) return std::nullopt;
            std::string out = s.quote_single_open ? "\xE2\x80\x98" : "\xE2\x80\x99"; // ‘ / ’
            s.quote_single_open = !s.quote_single_open;
            return out;
        }
        default:
            return std::nullopt;
    }
}

// ---------------------------------------------------------------------------
// Command mode (`/schema`, `/calc`, `=`, `/time`, `/date`, `/sys`, `/ui`, `/ai`, `/help`)
// ---------------------------------------------------------------------------
void NeximeEngine::run_command_mode_locked(Session &s) {
    cancel_ai_locked();
    ++s.compose_gen;
    s.all_candidates.clear();
    s.page = 0;
    s.cursor_in_page = 0;
    s.ai_refined = false;
    s.ai_latency_ms = 0.0;
    s.preedit = s.raw_input;

    auto push_cand = [&s](std::string id,
                          std::string text,
                          std::string comment = "",
                          std::string action = "",
                          std::string badge = "") {
        proto::CandidateItem c;
        c.id = std::move(id);
        c.text = std::move(text);
        c.comment = std::move(comment);
        c.badge = std::move(badge);
        c.source = "command";
        c.action = std::move(action);
        c.score = 100.0 - static_cast<double>(s.all_candidates.size());
        s.all_candidates.push_back(std::move(c));
    };

    std::string cmd_name;
    std::string cmd_args;
    if (starts_with(s.raw_input, "=")) {
        cmd_name = "calc";
        cmd_args = trim_ascii(s.raw_input.substr(1));
    } else if (starts_with(s.raw_input, "/")) {
        std::string rest = s.raw_input.substr(1);
        size_t sp = rest.find(' ');
        if (sp == std::string::npos) {
            cmd_name = to_lower_ascii(rest);
        } else {
            cmd_name = to_lower_ascii(rest.substr(0, sp));
            cmd_args = trim_ascii(rest.substr(sp + 1));
        }
    }

    s.aux_up = s.raw_input + " [" + (cmd_name.empty() ? "\xE5\x91\xBD\xE4\xBB\xA4\xE6\xA8\xA1\xE5\xBC\x8F" : "/" + cmd_name) + "]";

    if (cmd_name == "schema") {
        for (const auto &sc : all_schemas()) {
            bool active = (sc.id == cfg_.schema_id);
            push_cand(
                "schema_" + sc.id,
                sc.name,
                active ? "\xE5\xBD\x93\xE5\x89\x8D\xE6\x96\xB9\xE6\xA1\x88" : sc.short_name,
                "schema:" + sc.id,
                active ? "\xE5\xBD\x93\xE5\x89\x8D" : "");
        }
        push_cand(
            "schema_typo",
            cfg_.typo_tolerant ? "\xE7\xBA\xA0\xE9\x94\x99:\xE5\xBC\x80" : "\xE7\xBA\xA0\xE9\x94\x99:\xE5\x85\xB3",
            "\xE7\x82\xB9\xE5\x87\xBB\xE5\x88\x87\xE6\x8D\xA2\xE6\xA8\xA1\xE7\xB3\x8A\xE9\x9F\xB3/\xE9\x82\xBB\xE9\x94\xAE\xE7\xBA\xA0\xE9\x94\x99",
            "toggle_typo");
        return;
    }

    if (cmd_name == "settings") {
        push_cand("settings_open", "打开设置与插件中心窗口...", "管理双拼方案、候选外观与跨平台插件", "open_settings", "窗口");
        push_cand("settings_plugins", "管理插件开关 (/plugins)", "快速启用或禁用已安装插件", "replace:/plugins");
        push_cand("settings_schema", "切换输入方案 (/schema)", get_schema(cfg_.schema_id).name, "replace:/schema");
        push_cand("settings_ui", "界面与主题 (/ui)", "缩放 / 主题 / 横竖排布局", "replace:/ui");
        return;
    }

    if (cmd_name == "plugins") {
        push_cand("plugins_open_win", "打开设置与插件中心窗口...", "安装、移除便携插件或修改详细配置", "open_settings", "窗口");
        for (const auto &p : plugin_manager_.list_plugins()) {
            std::string tag = p.origin == "builtin" ? "内置" : "便携";
            push_cand(
                "plugin_toggle_" + p.id,
                (p.enabled ? "[已启用] " : "[已禁用] ") + p.name,
                tag + " v" + p.version + " · 点击切换开关",
                "plugin_toggle:" + p.id,
                p.enabled ? "开启" : "关闭");
        }
        return;
    }

    if (cmd_name == "calc") {
        if (!plugin_manager_.is_enabled("calc")) {
            push_cand("calc_disabled", "科学计算器插件已禁用", "点击重新启用 calc 插件", "plugin_toggle:calc", "已禁用");
            return;
        }
        if (cmd_args.empty()) {
            push_cand("calc_hint", "\xE8\xBE\x93\xE5\x85\xA5\xE7\xAE\x97\xE5\xBC\x8F\xEF\xBC\x8C\xE5\xA6\x82 2^10 + sqrt(144)", "支持 + - * / ^ % () sqrt sin cos tan log ln abs pi e", "noop");
            return;
        }
        MathParser parser(cmd_args);
        double val = 0.0;
        if (parser.parse(val)) {
            const int prec = plugin_manager_.get_int_setting("calc", "precision", 10);
            const bool show_hex_bin = plugin_manager_.get_bool_setting("calc", "showHexBin", true);
            std::string formatted = format_number_clean(val, prec);
            push_cand("calc_val", formatted, "\xE8\xAE\xA1\xE7\xAE\x97\xE7\xBB\x93\xE6\x9E\x9C");
            push_cand("calc_eq", cmd_args + " = " + formatted, "\xE5\xAE\x8C\xE6\x95\xB4\xE7\xAD\x89\xE5\xBC\x8F");
            double rounded = std::round(val);
            if (show_hex_bin && std::fabs(val - rounded) < 1e-9 && std::fabs(rounded) <= 9e15) {
                int64_t iv = static_cast<int64_t>(rounded);
                push_cand("calc_hex", format_hex(iv), "\xE5\x8D\x81\xE5\x85\xAD\xE8\xBF\x9B\xE5\x88\xB6");
                if (std::llabs(iv) <= (1LL << 32)) {
                    push_cand("calc_bin", format_bin(iv), "\xE4\xBA\x8C\xE8\xBF\x9B\xE5\x88\xB6");
                }
            }
        } else {
            push_cand("calc_err", cmd_args, "\xE8\xA1\xA8\xE8\xBE\xBE\xE5\xBC\x8F\xE6\x9C\xAA\xE5\xAE\x8C\xE6\x88\x90\xE6\x88\x96\xE6\x97\xA0\xE6\x95\x88", "noop");
        }
        return;
    }

    if (cmd_name == "time" || cmd_name == "date") {
        if (!plugin_manager_.is_enabled("rime_tools")) {
            push_cand("rime_disabled", "Rime 快捷工具箱已禁用", "点击重新启用 rime_tools 插件", "plugin_toggle:rime_tools", "已禁用");
            return;
        }
        std::time_t now = std::time(nullptr);
        std::tm lt{};
        std::tm ut{};
        get_local_tm(now, lt);
        get_utc_tm(now, ut);

        std::string sep = plugin_manager_.get_string_setting("rime_tools", "dateSeparator", "-");
        if (sep.empty()) sep = "-";
        const bool use_24h = plugin_manager_.get_bool_setting("rime_tools", "use24Hour", true);
        int disp_hour = use_24h ? lt.tm_hour : ((lt.tm_hour % 12 == 0) ? 12 : (lt.tm_hour % 12));
        const char *ampm = use_24h ? "" : (lt.tm_hour < 12 ? " AM" : " PM");

        static const char *kWeekdays[7] = {
            "\xE6\x97\xA5", "\xE4\xB8\x80", "\xE4\xBA\x8C", "\xE4\xB8\x89",
            "\xE5\x9B\x9B", "\xE4\xBA\x94", "\xE5\x85\xAD"
        };
        char buf_d[48]{}, buf_t[48]{}, buf_iso[64]{};
        std::snprintf(buf_d, sizeof(buf_d), "%04d%s%02d%s%02d",
                      lt.tm_year + 1900, sep.c_str(), lt.tm_mon + 1, sep.c_str(), lt.tm_mday);
        std::snprintf(buf_t, sizeof(buf_t), "%02d:%02d:%02d%s",
                      disp_hour, lt.tm_min, lt.tm_sec, ampm);
        std::string str_dt = std::string(buf_d) + " " + buf_t;
        std::snprintf(buf_iso, sizeof(buf_iso), "%04d-%02d-%02dT%02d:%02d:%02dZ",
                      ut.tm_year + 1900, ut.tm_mon + 1, ut.tm_mday,
                      ut.tm_hour, ut.tm_min, ut.tm_sec);
        int wday = (lt.tm_wday >= 0 && lt.tm_wday < 7) ? lt.tm_wday : 0;
        std::string zh_date = std::to_string(lt.tm_year + 1900) + "\xE5\xB9\xB4" +
                              std::to_string(lt.tm_mon + 1) + "\xE6\x9C\x88" +
                              std::to_string(lt.tm_mday) + "\xE6\x97\xA5 \xE6\x98\x9F\xE6\x9C\x9F" +
                              kWeekdays[wday];

        if (cmd_name == "date") {
            push_cand("date_ymd", buf_d, "\xE6\xA0\x87\xE5\x87\x86\xE6\x97\xA5\xE6\x9C\x9F");
            push_cand("date_zh", zh_date, "\xE4\xB8\xAD\xE6\x96\x87\xE6\x97\xA5\xE6\x9C\x9F");
            push_cand("date_dt", str_dt, "\xE6\x97\xA5\xE6\x9C\x9F\xE6\x97\xB6\xE9\x97\xB4");
        } else {
            push_cand("time_dt", str_dt, "\xE6\x9C\xAC\xE5\x9C\xB0\xE6\x97\xB6\xE9\x97\xB4");
            push_cand("time_t", buf_t, "\xE6\x97\xB6\xE5\x88\x86\xE7\xA7\x92");
            push_cand("time_zh", zh_date, "\xE4\xB8\xAD\xE6\x96\x87\xE6\x97\xA5\xE6\x9C\x9F");
        }
        push_cand("time_iso", buf_iso, "ISO-8601 UTC");
        push_cand("time_unix", std::to_string(static_cast<int64_t>(now)), "Unix \xE6\x97\xB6\xE9\x97\xB4\xE6\x88\xB3");
        return;
    }

    if (cmd_name == "sys") {
        unsigned int cores = std::thread::hardware_concurrency();
#ifdef _WIN32
        SYSTEM_INFO si{};
        GetSystemInfo(&si);
        if (si.dwNumberOfProcessors > 0) cores = si.dwNumberOfProcessors;

        MEMORYSTATUSEX ms{};
        ms.dwLength = sizeof(ms);
        double total_gb = 0.0;
        double used_gb = 0.0;
        DWORD mem_pct = 0;
        if (GlobalMemoryStatusEx(&ms)) {
            total_gb = static_cast<double>(ms.ullTotalPhys) / (1024.0 * 1024.0 * 1024.0);
            used_gb = static_cast<double>(ms.ullTotalPhys - ms.ullAvailPhys) / (1024.0 * 1024.0 * 1024.0);
            mem_pct = ms.dwMemoryLoad;
        }
        char ram_buf[96]{};
        std::snprintf(ram_buf, sizeof(ram_buf), "RAM %.1f / %.1f GB (%lu%%)",
                      used_gb, total_gb, static_cast<unsigned long>(mem_pct));
        push_cand("sys_ram", ram_buf, "\xE5\x86\x85\xE5\xAD\x98\xE5\x8D\xA0\xE7\x94\xA8");
        push_cand("sys_cpu", "CPU " + std::to_string(cores) + " \xE7\xBA\xBF\xE7\xA8\x8B (Windows)", "\xE5\xA4\x84\xE7\x90\x86\xE5\x99\xA8");
#else
        double total_gb = 0.0;
        double avail_gb = 0.0;
        {
            std::ifstream memf("/proc/meminfo");
            std::string key;
            uint64_t kb = 0;
            std::string unit;
            while (memf >> key >> kb >> unit) {
                if (key == "MemTotal:") total_gb = static_cast<double>(kb) / (1024.0 * 1024.0);
                else if (key == "MemAvailable:") avail_gb = static_cast<double>(kb) / (1024.0 * 1024.0);
            }
        }
        double used_gb = std::max(0.0, total_gb - avail_gb);
        int mem_pct = total_gb > 0.01 ? static_cast<int>(std::round(used_gb / total_gb * 100.0)) : 0;
        char ram_buf[96]{};
        std::snprintf(ram_buf, sizeof(ram_buf), "RAM %.1f / %.1f GB (%d%%)", used_gb, total_gb, mem_pct);

        std::string load_str = "N/A";
        {
            std::ifstream loadf("/proc/loadavg");
            double l1 = 0.0;
            if (loadf >> l1) {
                char lb[32]{};
                std::snprintf(lb, sizeof(lb), "%.2f", l1);
                load_str = lb;
            }
        }
        push_cand("sys_ram", ram_buf, "\xE5\x86\x85\xE5\xAD\x98\xE5\x8D\xA0\xE7\x94\xA8");
        push_cand("sys_cpu", "CPU " + std::to_string(cores) + " \xE7\xBA\xBF\xE7\xA8\x8B \xC2\xB7 Load " + load_str + " (Linux)", "\xE5\xA4\x84\xE7\x90\x86\xE5\x99\xA8");
#endif
        const auto &sc = get_schema(cfg_.schema_id);
        push_cand("sys_ime", "Nexime \xC2\xB7 " + sc.name, "\xE5\xBD\x93\xE5\x89\x8D\xE8\xBE\x93\xE5\x85\xA5\xE6\xB3\x95");
        return;
    }

    if (cmd_name == "ui") {
        auto add_scale = [&](const char *label, double val) {
            bool cur = std::fabs(cfg_.ui_scale - val) < 0.02;
            push_cand("ui_scale_" + std::string(label),
                      std::string("\xE7\xBC\xA9\xE6\x94\xBE ") + label,
                      cur ? "\xE5\xBD\x93\xE5\x89\x8D" : "\xE7\x95\x8C\xE9\x9D\xA2\xE5\xB0\xBA\xE5\xAF\xB8",
                      "ui_scale:" + format_number_clean(val));
        };
        add_scale("88%", 0.88);
        add_scale("100%", 1.0);
        add_scale("112%", 1.12);

        push_cand("ui_theme_auto", "\xE4\xB8\xBB\xE9\xA2\x98: \xE8\x87\xAA\xE5\x8A\xA8",
                  cfg_.theme == "auto" ? "\xE5\xBD\x93\xE5\x89\x8D" : "\xE8\xB7\x9F\xE9\x9A\x8F\xE7\xB3\xBB\xE7\xBB\x9F", "theme:auto");
        push_cand("ui_theme_light", "\xE4\xB8\xBB\xE9\xA2\x98: \xE6\xB5\x85\xE8\x89\xB2",
                  cfg_.theme == "light" ? "\xE5\xBD\x93\xE5\x89\x8D" : "\xE6\x98\x8E\xE4\xBA\xAE\xE6\xA8\xA1\xE5\xBC\x8F", "theme:light");
        push_cand("ui_theme_dark", "\xE4\xB8\xBB\xE9\xA2\x98: \xE6\xB7\xB1\xE8\x89\xB2",
                  cfg_.theme == "dark" ? "\xE5\xBD\x93\xE5\x89\x8D" : "\xE6\x9A\x97\xE8\x89\xB2\xE6\xA8\xA1\xE5\xBC\x8F", "theme:dark");
        push_cand("ui_layout_h", "\xE5\xB8\x83\xE5\xB1\x80: \xE6\xA8\xAA\xE6\x8E\x92",
                  cfg_.layout == "horizontal" ? "\xE5\xBD\x93\xE5\x89\x8D" : "\xE6\xB0\xB4\xE5\xB9\xB3\xE5\x80\x99\xE9\x80\x89\xE6\xA0\x8F", "layout:horizontal");
        push_cand("ui_layout_v", "\xE5\xB8\x83\xE5\xB1\x80: \xE7\xAB\x96\xE6\x8E\x92",
                  cfg_.layout == "vertical" ? "\xE5\xBD\x93\xE5\x89\x8D" : "\xE5\x9E\x82\xE7\x9B\xB4\xE5\x80\x99\xE9\x80\x89\xE6\xA0\x8F", "layout:vertical");
        return;
    }

    if (cmd_name == "ai") {
#ifdef NEXIME_WITH_LLAMA
        if (!ai_available_ || !llama_) {
            push_cand("ai_unavail", "Qwen3 AI \xE6\xA8\xA1\xE5\x9E\x8B\xE6\x9C\xAA\xE6\x89\xBE\xE5\x88\xB0", "\xE8\xAF\xB7\xE6\x94\xBE\xE7\xBD\xAE qwen3-0.6b-pinyin-v2-q4_k_m.gguf", "noop");
        } else {
            bool sleeping = llama_->is_sleeping();
            std::string state_txt = !cfg_.ai_enabled
                                        ? "AI \xE5\xB7\xB2\xE7\xA6\x81\xE7\x94\xA8"
                                        : (sleeping ? "AI \xE4\xBC\x91\xE7\x9C\xA0\xE4\xB8\xAD (~25MB)" : "AI \xE5\xB0\xB1\xE7\xBB\xAA (\xE7\x83\xAD\xE5\x90\xAF\xE5\x8A\xA8)");
            std::string model_name = util::path_from_utf8(resolved_model_path_).filename().string();
            push_cand("ai_status", state_txt, model_name, "noop");
            push_cand("ai_toggle",
                      cfg_.ai_enabled ? "\xE5\x85\xB3\xE9\x97\xAD AI \xE9\xA2\x84\xE6\xB5\x8B" : "\xE5\xBC\x80\xE5\x90\xAF AI \xE9\xA2\x84\xE6\xB5\x8B",
                      "\xE5\x88\x87\xE6\x8D\xA2\xE6\x9C\xAC\xE5\x9C\xB0 Qwen3 \xE7\xA5\x9E\xE7\xBB\x8F\xE7\xBD\x91\xE7\xBB\x9C\xE6\x95\xB4\xE5\x8F\xA5",
                      "toggle_ai");
            if (!sleeping) {
                push_cand("ai_sleep", "\xE7\xAB\x8B\xE5\x8D\xB3\xE4\xBC\x91\xE7\x9C\xA0\xE9\x87\x8A\xE6\x94\xBE\xE5\x86\x85\xE5\xAD\x98", "\xE5\x8D\xB8\xE8\xBD\xBD GGUF \xE6\x9D\x83\xE9\x87\x8D", "ai_sleep");
            }
        }
#else
        push_cand("ai_nocompile", "Qwen3 AI \xE6\x9C\xAA\xE5\x90\xAF\xE7\x94\xA8", "\xE5\xBD\x93\xE5\x89\x8D\xE6\x9E\x84\xE5\xBB\xBA\xE6\x9C\xAA\xE7\xBC\x96\xE8\xAF\x91 llama.cpp", "noop");
        push_cand("ai_toggle",
                  cfg_.ai_enabled ? "AI \xE5\xBC\x80\xE5\x85\xB3: \xE5\xBC\x80" : "AI \xE5\xBC\x80\xE5\x85\xB3: \xE5\x85\xB3",
                  "\xE5\x88\x87\xE6\x8D\xA2\xE9\x85\x8D\xE7\xBD\xAE\xE9\xA1\xB9",
                  "toggle_ai");
#endif
        return;
    }

    // Portable & quick_templates slash command plugins
    if (cmd_name != "help" && s.raw_input != "/") {
        auto plug_cands = plugin_manager_.translate(
            s.raw_input, cfg_.schema_id, s.effective_context(global_rolling_ctx_));
        if (!plug_cands.empty()) {
            for (auto &pc : plug_cands) s.all_candidates.push_back(std::move(pc));
            return;
        }
    }

    // `/help`, bare `/`, or partial `/` prefix palette
    struct CmdEntry {
        const char *cmd;
        const char *replace;
        const char *title;
        const char *desc;
    };
    static const CmdEntry kCommands[] = {
        {"/settings", "/settings", "/settings 设置与插件中心", "打开跨平台设置与插件中心窗口"},
        {"/plugins", "/plugins", "/plugins 插件开关管理", "启用/禁用内置与便携插件"},
        {"/schema", "/schema", "/schema \xE5\x88\x87\xE6\x8D\xA2\xE8\xBE\x93\xE5\x85\xA5\xE6\x96\xB9\xE6\xA1\x88", "\xE5\xBE\xAE\xE8\xBD\xAF/\xE5\xB0\x8F\xE9\xB9\xA4/\xE5\xA2\xA8\xE5\xA5\x87/\xE8\x87\xAA\xE7\x84\xB6\xE7\xA0\x81/\xE6\x90\x9C\xE7\x8B\x97/\xE5\x85\xA8\xE6\x8B\xBC"},
        {"/calc", "/calc ", "/calc \xE7\xA7\x91\xE5\xAD\xA6\xE8\xAE\xA1\xE7\xAE\x97\xE5\x99\xA8", "\xE5\x9B\x9B\xE5\x88\x99/\xE5\xB9\x82/\xE5\x87\xBD\xE6\x95\xB0/\xE8\xBF\x9B\xE5\x88\xB6 (\xE5\x90\x8C =\xE7\xAE\x97\xE5\xBC\x8F)"},
        {"/time", "/time", "/time \xE6\x97\xB6\xE9\x97\xB4\xE4\xB8\x8E\xE6\x97\xB6\xE9\x97\xB4\xE6\x88\xB3", "\xE6\x9C\xAC\xE5\x9C\xB0\xE6\x97\xB6\xE9\x97\xB4 / ISO-8601 / Unix"},
        {"/date", "/date", "/date \xE5\xBD\x93\xE5\x89\x8D\xE6\x97\xA5\xE6\x9C\x9F", "\xE6\xA0\x87\xE5\x87\x86\xE4\xB8\x8E\xE4\xB8\xAD\xE6\x96\x87\xE6\x97\xA5\xE6\x9C\x9F\xE6\xA0\xBC\xE5\xBC\x8F"},
        {"/ui", "/ui", "/ui \xE7\x95\x8C\xE9\x9D\xA2\xE4\xB8\x8E\xE4\xB8\xBB\xE9\xA2\x98", "\xE7\xBC\xA9\xE6\x94\xBE 88%/100%/112% / \xE4\xB8\xBB\xE9\xA2\x98 / \xE6\xA8\xAA\xE7\xAB\x96\xE6\x8E\x92"},
        {"/sys", "/sys", "/sys \xE7\xB3\xBB\xE7\xBB\x9F\xE7\x9B\x91\xE6\x8E\xA7", "CPU / RAM / \xE7\xB3\xBB\xE7\xBB\x9F\xE7\x8A\xB6\xE6\x80\x81"},
        {"/ai", "/ai", "/ai Qwen3 \xE6\xA8\xA1\xE5\x9E\x8B\xE7\x8A\xB6\xE6\x80\x81", "\xE6\x9F\xA5\xE7\x9C\x8B\xE6\x88\x96\xE5\x88\x87\xE6\x8D\xA2\xE6\x9C\xAC\xE5\x9C\xB0 AI \xE9\xA2\x84\xE6\xB5\x8B"},
        {"/help", "/help", "/help \xE5\x91\xBD\xE4\xBB\xA4\xE5\x88\x97\xE8\xA1\xA8", "\xE6\x9F\xA5\xE7\x9C\x8B\xE6\x89\x80\xE6\x9C\x89\xE6\x96\x9C\xE6\x9D\xA0\xE5\x91\xBD\xE4\xBB\xA4"},
    };
    std::string prefix = (cmd_name == "help") ? "/" : to_lower_ascii(s.raw_input);
    for (const auto &item : kCommands) {
        if (starts_with(item.cmd, prefix)) {
            push_cand(std::string("cmd_") + item.cmd, item.title, item.desc, std::string("replace:") + item.replace);
        }
    }
    for (const auto &p : plugin_manager_.list_plugins()) {
        if (!p.enabled || p.origin != "user") continue;
        for (const auto &tr : p.triggers) {
            if (starts_with(tr, "/") && starts_with(to_lower_ascii(tr), prefix)) {
                push_cand("cmd_plug_" + p.id + "_" + tr, tr + " " + p.name, p.description, "replace:" + tr);
            }
        }
    }
    if (s.all_candidates.empty()) {
        push_cand("cmd_raw", s.raw_input, "\xE6\x9C\xAA\xE7\x9F\xA5\xE5\x91\xBD\xE4\xBB\xA4");
    }
}

} // namespace nexime::engine
