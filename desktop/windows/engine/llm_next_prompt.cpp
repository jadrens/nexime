#include "engine/llm_next_suggest.hpp"
#include "engine/llm_next_internal.hpp"

#include <algorithm>
#include <cctype>
#include <cstdio>
#include <unordered_set>

namespace nexime::engine {

namespace {

using namespace llm_detail;

constexpr const char *kSystemPrompt =
    "你是输入法联想预测引擎。根据用户输入的上文，预测紧接着最可能输入的最多6个简短词、短语或标点符号"
    "（中文优先1-6字或全角标点如“？”“！”“，”“。”“～”“……”，英文1-3词或标点如\"?\"\"!\"）。"
    "若上文已是疑问句、感叹句或完整分句且末尾未加标点，请优先在候选中包含最匹配的标点符号（如“？”“！”）或语气词加标点（如“吗？”“呢？”“呀！”）。"
    "只返回JSON字符串数组，例如[\"？\",\"呢？\",\"词1\"]，不要任何解释、编号或重复上文末尾。";

void append_utf8(std::string &out, uint32_t cp) {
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

uint32_t utf8_decode_next(std::string_view s, size_t &pos) {
    if (pos >= s.size()) return 0;
    unsigned char c0 = static_cast<unsigned char>(s[pos]);
    if (c0 < 0x80) {
        pos += 1;
        return c0;
    }
    if ((c0 & 0xE0) == 0xC0 && pos + 1 < s.size()) {
        uint32_t cp = ((c0 & 0x1F) << 6) | (static_cast<unsigned char>(s[pos + 1]) & 0x3F);
        pos += 2;
        return cp;
    }
    if ((c0 & 0xF0) == 0xE0 && pos + 2 < s.size()) {
        uint32_t cp = ((c0 & 0x0F) << 12) |
                      ((static_cast<unsigned char>(s[pos + 1]) & 0x3F) << 6) |
                      (static_cast<unsigned char>(s[pos + 2]) & 0x3F);
        pos += 3;
        return cp;
    }
    if ((c0 & 0xF8) == 0xF0 && pos + 3 < s.size()) {
        uint32_t cp = ((c0 & 0x07) << 18) |
                      ((static_cast<unsigned char>(s[pos + 1]) & 0x3F) << 12) |
                      ((static_cast<unsigned char>(s[pos + 2]) & 0x3F) << 6) |
                      (static_cast<unsigned char>(s[pos + 3]) & 0x3F);
        pos += 4;
        return cp;
    }
    pos += 1;
    return 0xFFFD;
}

bool is_allowed_standalone_punct(std::string_view s) {
    static const std::unordered_set<std::string_view> kAllowedPunct = {
        "\xEF\xBC\x9F", "?", "\xEF\xBC\x9F\xEF\xBC\x9F", "\xEF\xBC\x9F\xEF\xBC\x81", "?!",
        "\xEF\xBC\x81", "!", "\xEF\xBC\x81\xEF\xBC\x81",
        "\xEF\xBC\x8C", ",", "\xE3\x80\x82", ".",
        "\xEF\xBD\x9E", "~", "\xE2\x80\xA6\xE2\x80\xA6", "\xE2\x80\xA6",
        "\xEF\xBC\x9A", ":", "\xEF\xBC\x9B", ";", "\xE3\x80\x81", "\xE2\x80\x94\xE2\x80\x94"
    };
    return kAllowedPunct.count(s) > 0;
}

bool has_meaningful_content(std::string_view s) {
    if (is_allowed_standalone_punct(s)) return true;
    size_t pos = 0;
    while (pos < s.size()) {
        uint32_t cp = utf8_decode_next(s, pos);
        if ((cp >= '0' && cp <= '9') ||
            (cp >= 'A' && cp <= 'Z') ||
            (cp >= 'a' && cp <= 'z') ||
            (cp >= 0x00C0 && cp <= 0x024F) || // Latin Extended
            (cp >= 0x3040 && cp <= 0x30FF) || // Hiragana / Katakana
            (cp >= 0x3400 && cp <= 0x4DBF) || // CJK Ext A
            (cp >= 0x4E00 && cp <= 0x9FFF) || // CJK Unified
            (cp >= 0xAC00 && cp <= 0xD7AF) || // Hangul
            (cp >= 0xF900 && cp <= 0xFAFF) || // CJK Compat
            (cp >= 0x20000 && cp <= 0x2EBEF)) {
            return true;
        }
    }
    return false;
}

// ---------------------------------------------------------------------------
// Minimal dependency-free JSON serializer & parser
// ---------------------------------------------------------------------------
void append_json_escaped(std::string &out, std::string_view s) {
    out.push_back('"');
    for (unsigned char c : s) {
        switch (c) {
            case '"': out += "\\\""; break;
            case '\\': out += "\\\\"; break;
            case '\b': out += "\\b"; break;
            case '\f': out += "\\f"; break;
            case '\n': out += "\\n"; break;
            case '\r': out += "\\r"; break;
            case '\t': out += "\\t"; break;
            default:
                if (c < 0x20) {
                    char buf[8];
                    std::snprintf(buf, sizeof(buf), "\\u%04x", static_cast<unsigned int>(c));
                    out += buf;
                } else {
                    out.push_back(static_cast<char>(c));
                }
                break;
        }
    }
    out.push_back('"');
}

struct JsonValue {
    enum class Type { Null, Bool, Number, String, Array, Object };
    Type type = Type::Null;
    std::string str;
    std::vector<JsonValue> arr;
    std::vector<std::string> obj_keys;
    std::vector<JsonValue> obj_vals;

    const JsonValue *find(std::string_view key) const {
        if (type != Type::Object) return nullptr;
        const size_t n = std::min(obj_keys.size(), obj_vals.size());
        for (size_t i = 0; i < n; ++i) {
            if (obj_keys[i] == key) return &obj_vals[i];
        }
        return nullptr;
    }
};

class MiniJsonParser {
public:
    explicit MiniJsonParser(std::string_view s) : s_(s) {}

    bool parse(JsonValue &out) {
        skip_ws();
        if (!parse_value(out, 0)) return false;
        skip_ws();
        return pos_ == s_.size();
    }

private:
    static constexpr int kMaxDepth = 64;
    std::string_view s_;
    size_t pos_ = 0;

    void skip_ws() {
        while (pos_ < s_.size()) {
            unsigned char c = static_cast<unsigned char>(s_[pos_]);
            if (c == ' ' || c == '\t' || c == '\r' || c == '\n') ++pos_;
            else break;
        }
    }

    bool parse_hex4(uint16_t &out) {
        if (pos_ + 4 > s_.size()) return false;
        uint16_t v = 0;
        for (int i = 0; i < 4; ++i) {
            char c = s_[pos_++];
            uint16_t d = 0;
            if (c >= '0' && c <= '9') d = static_cast<uint16_t>(c - '0');
            else if (c >= 'a' && c <= 'f') d = static_cast<uint16_t>(10 + c - 'a');
            else if (c >= 'A' && c <= 'F') d = static_cast<uint16_t>(10 + c - 'A');
            else return false;
            v = static_cast<uint16_t>((v << 4) | d);
        }
        out = v;
        return true;
    }

    bool parse_string(std::string &out) {
        if (pos_ >= s_.size() || s_[pos_] != '"') return false;
        ++pos_;
        out.clear();
        while (pos_ < s_.size()) {
            char c = s_[pos_++];
            if (c == '"') return true;
            if (static_cast<unsigned char>(c) < 0x20) return false;
            if (c != '\\') {
                out.push_back(c);
                continue;
            }
            if (pos_ >= s_.size()) return false;
            char esc = s_[pos_++];
            switch (esc) {
                case '"': out.push_back('"'); break;
                case '\\': out.push_back('\\'); break;
                case '/': out.push_back('/'); break;
                case 'b': out.push_back('\b'); break;
                case 'f': out.push_back('\f'); break;
                case 'n': out.push_back('\n'); break;
                case 'r': out.push_back('\r'); break;
                case 't': out.push_back('\t'); break;
                case 'u': {
                    uint16_t u1 = 0;
                    if (!parse_hex4(u1)) return false;
                    uint32_t cp = u1;
                    if (u1 >= 0xD800 && u1 <= 0xDBFF) {
                        if (pos_ + 2 <= s_.size() && s_[pos_] == '\\' && s_[pos_ + 1] == 'u') {
                            pos_ += 2;
                            uint16_t u2 = 0;
                            if (!parse_hex4(u2)) return false;
                            if (u2 >= 0xDC00 && u2 <= 0xDFFF) {
                                cp = 0x10000u + (((u1 - 0xD800u) << 10) | (u2 - 0xDC00u));
                            }
                        }
                    }
                    append_utf8(out, cp);
                    break;
                }
                default:
                    return false;
            }
        }
        return false;
    }

    bool parse_value(JsonValue &out, int depth) {
        if (depth > kMaxDepth) return false;
        skip_ws();
        if (pos_ >= s_.size()) return false;
        char c = s_[pos_];
        if (c == '"') {
            out = JsonValue{};
            out.type = JsonValue::Type::String;
            return parse_string(out.str);
        }
        if (c == '[') {
            ++pos_;
            out = JsonValue{};
            out.type = JsonValue::Type::Array;
            skip_ws();
            if (pos_ < s_.size() && s_[pos_] == ']') {
                ++pos_;
                return true;
            }
            while (pos_ < s_.size()) {
                JsonValue elem;
                if (!parse_value(elem, depth + 1)) return false;
                out.arr.push_back(std::move(elem));
                skip_ws();
                if (pos_ < s_.size() && s_[pos_] == ',') {
                    ++pos_;
                    continue;
                }
                if (pos_ < s_.size() && s_[pos_] == ']') {
                    ++pos_;
                    return true;
                }
                return false;
            }
            return false;
        }
        if (c == '{') {
            ++pos_;
            out = JsonValue{};
            out.type = JsonValue::Type::Object;
            skip_ws();
            if (pos_ < s_.size() && s_[pos_] == '}') {
                ++pos_;
                return true;
            }
            while (pos_ < s_.size()) {
                skip_ws();
                std::string key;
                if (!parse_string(key)) return false;
                skip_ws();
                if (pos_ >= s_.size() || s_[pos_] != ':') return false;
                ++pos_;
                JsonValue val;
                if (!parse_value(val, depth + 1)) return false;
                out.obj_keys.push_back(std::move(key));
                out.obj_vals.push_back(std::move(val));
                skip_ws();
                if (pos_ < s_.size() && s_[pos_] == ',') {
                    ++pos_;
                    continue;
                }
                if (pos_ < s_.size() && s_[pos_] == '}') {
                    ++pos_;
                    return true;
                }
                return false;
            }
            return false;
        }
        if (starts_with(s_.substr(pos_), "true")) {
            pos_ += 4;
            out = JsonValue{};
            out.type = JsonValue::Type::Bool;
            return true;
        }
        if (starts_with(s_.substr(pos_), "false")) {
            pos_ += 5;
            out = JsonValue{};
            out.type = JsonValue::Type::Bool;
            return true;
        }
        if (starts_with(s_.substr(pos_), "null")) {
            pos_ += 4;
            out = JsonValue{};
            out.type = JsonValue::Type::Null;
            return true;
        }
        if (c == '-' || (c >= '0' && c <= '9')) {
            size_t start = pos_;
            if (s_[pos_] == '-') ++pos_;
            if (pos_ >= s_.size() || s_[pos_] < '0' || s_[pos_] > '9') return false;
            while (pos_ < s_.size() && s_[pos_] >= '0' && s_[pos_] <= '9') ++pos_;
            if (pos_ < s_.size() && s_[pos_] == '.') {
                ++pos_;
                if (pos_ >= s_.size() || s_[pos_] < '0' || s_[pos_] > '9') return false;
                while (pos_ < s_.size() && s_[pos_] >= '0' && s_[pos_] <= '9') ++pos_;
            }
            if (pos_ < s_.size() && (s_[pos_] == 'e' || s_[pos_] == 'E')) {
                ++pos_;
                if (pos_ < s_.size() && (s_[pos_] == '+' || s_[pos_] == '-')) ++pos_;
                if (pos_ >= s_.size() || s_[pos_] < '0' || s_[pos_] > '9') return false;
                while (pos_ < s_.size() && s_[pos_] >= '0' && s_[pos_] <= '9') ++pos_;
            }
            out = JsonValue{};
            out.type = JsonValue::Type::Number;
            out.str = std::string(s_.substr(start, pos_ - start));
            return true;
        }
        return false;
    }
};

// ---------------------------------------------------------------------------
// Response text cleanup & suggestion parsing
// ---------------------------------------------------------------------------
std::string strip_think_blocks(std::string_view input) {
    std::string out;
    out.reserve(input.size());
    std::string lower = to_lower_ascii(input);
    size_t pos = 0;

    while (pos < input.size()) {
        size_t open = lower.find("<think", pos);
        if (open == std::string::npos) {
            out.append(input.substr(pos));
            break;
        }
        // Verify tag boundary (`<think>` or `<think ...>`)
        size_t after_name = open + 6;
        if (after_name < input.size()) {
            char ch = lower[after_name];
            if (ch != '>' && !std::isspace(static_cast<unsigned char>(ch))) {
                out.append(input.substr(pos, after_name - pos));
                pos = after_name;
                continue;
            }
        }
        out.append(input.substr(pos, open - pos));
        size_t close_tag = lower.find("</think>", open);
        if (close_tag == std::string::npos) {
            // Unclosed/truncated <think> tail: discard remainder
            break;
        }
        pos = close_tag + 8;
    }

    // Remove stray </think> if present
    std::string lower_out = to_lower_ascii(out);
    std::string cleaned;
    cleaned.reserve(out.size());
    size_t p = 0;
    while (p < out.size()) {
        size_t stray = lower_out.find("</think>", p);
        if (stray == std::string::npos) {
            cleaned.append(out.substr(p));
            break;
        }
        cleaned.append(out.substr(p, stray - p));
        p = stray + 8;
    }
    return trim_ascii(cleaned);
}

std::string strip_markdown_fences(std::string_view input) {
    std::string s = trim_ascii(input);
    size_t open = s.find("```");
    if (open == std::string::npos) return s;

    size_t body_start = open + 3;
    while (body_start < s.size() && s[body_start] != '\n' && s[body_start] != '\r' &&
           (std::isalnum(static_cast<unsigned char>(s[body_start])) || s[body_start] == ' ' || s[body_start] == '\t')) {
        ++body_start;
    }
    while (body_start < s.size() && (s[body_start] == '\r' || s[body_start] == '\n')) {
        ++body_start;
    }
    size_t close = s.find("```", body_start);
    if (close != std::string::npos) {
        return trim_ascii(std::string_view(s).substr(body_start, close - body_start));
    }
    return trim_ascii(std::string_view(s).substr(body_start));
}

std::string strip_wrapping_quotes(std::string_view input) {
    std::string out = trim_ascii(input);
    static const std::pair<std::string_view, std::string_view> kPairs[] = {
        {"\"", "\""},
        {"'", "'"},
        {"`", "`"},
        {"\xE2\x80\x9C", "\xE2\x80\x9D"}, // “ ”
        {"\xE2\x80\x98", "\xE2\x80\x99"}, // ‘ ’
        {"\xE3\x80\x8C", "\xE3\x80\x8D"}, // 「 」
        {"\xE3\x80\x8E", "\xE3\x80\x8F"}, // 『 』
        {"\xE3\x80\x8A", "\xE3\x80\x8B"}, // 《 》
    };
    bool changed = true;
    while (changed && !out.empty()) {
        changed = false;
        for (const auto &[open, close] : kPairs) {
            if (out.size() >= open.size() + close.size() &&
                starts_with(out, open) && ends_with(out, close)) {
                out = trim_ascii(std::string_view(out).substr(open.size(), out.size() - open.size() - close.size()));
                changed = true;
            }
        }
    }
    return out;
}

bool extract_items_from_json_value(const JsonValue &val, std::vector<std::string> &out) {
    if (val.type == JsonValue::Type::Array) {
        for (const auto &el : val.arr) {
            if (el.type == JsonValue::Type::String) {
                out.push_back(el.str);
            } else if (el.type == JsonValue::Type::Object) {
                for (const char *k : {"text", "word", "suggestion"}) {
                    if (const auto *fv = el.find(k); fv && fv->type == JsonValue::Type::String) {
                        out.push_back(fv->str);
                        break;
                    }
                }
            }
        }
        return true;
    }
    if (val.type == JsonValue::Type::Object) {
        for (const char *k : {"suggestions", "candidates", "items", "words", "next"}) {
            if (const auto *fv = val.find(k); fv && fv->type == JsonValue::Type::Array) {
                return extract_items_from_json_value(*fv, out);
            }
        }
    }
    return false;
}

std::string strip_list_prefix(std::string_view line) {
    std::string s = trim_ascii(line);
    if (s.empty()) return s;

    // Strip ASCII bullets: `- `, `* `
    if ((s[0] == '-' || s[0] == '*') && s.size() > 1 && std::isspace(static_cast<unsigned char>(s[1]))) {
        return trim_ascii(std::string_view(s).substr(2));
    }

    // Strip UTF-8 bullets: • (E2 80 A2), · (C2 B7), — (E2 80 94), – (E2 80 93)
    static const std::string_view kUtf8Bullets[] = {
        "\xE2\x80\xA2", "\xC2\xB7", "\xE2\x80\x94", "\xE2\x80\x93",
        "\xE2\x91\xA0", "\xE2\x91\xA1", "\xE2\x91\xA2", "\xE2\x91\xA3", "\xE2\x91\xA4",
        "\xE2\x91\xA5", "\xE2\x91\xA6", "\xE2\x91\xA7", "\xE2\x91\xA8", "\xE2\x91\xA9",
    };
    for (auto b : kUtf8Bullets) {
        if (starts_with(s, b)) {
            return trim_ascii(std::string_view(s).substr(b.size()));
        }
    }

    // Strip leading digits + punctuation (`1. `, `2) `, `3、`, `4: `, `5：`)
    size_t i = 0;
    while (i < s.size() && std::isdigit(static_cast<unsigned char>(s[i]))) ++i;
    if (i > 0 && i < s.size()) {
        std::string_view rest = std::string_view(s).substr(i);
        while (!rest.empty() && rest.front() == ' ') rest.remove_prefix(1);
        if (!rest.empty() && (rest.front() == '.' || rest.front() == ')' || rest.front() == ':')) {
            return trim_ascii(rest.substr(1));
        }
        if (starts_with(rest, "\xE3\x80\x81")) { // 、
            return trim_ascii(rest.substr(3));
        }
        if (starts_with(rest, "\xEF\xBC\x9A")) { // ：
            return trim_ascii(rest.substr(3));
        }
    }
    return s;
}

std::vector<std::string> parse_items_from_assistant_text(std::string_view content) {
    std::string no_think = strip_think_blocks(content);
    if (no_think.empty()) return {};

    std::string cleaned = strip_markdown_fences(no_think);
    if (cleaned.empty()) return {};

    // 1. Direct JSON parse
    {
        JsonValue val;
        MiniJsonParser parser(cleaned);
        std::vector<std::string> items;
        if (parser.parse(val) && extract_items_from_json_value(val, items)) {
            return items;
        }
    }

    // 2. Bracket slice `[...]` inside mixed prose
    size_t lb = cleaned.find('[');
    size_t rb = cleaned.rfind(']');
    if (lb != std::string::npos && rb != std::string::npos && rb > lb) {
        JsonValue val;
        MiniJsonParser parser(std::string_view(cleaned).substr(lb, rb - lb + 1));
        std::vector<std::string> items;
        if (parser.parse(val) && extract_items_from_json_value(val, items)) {
            return items;
        }
    }

    // 3. Numbered / bulleted / newline fallback
    std::vector<std::string> fallback;
    size_t pos = 0;
    while (pos < cleaned.size()) {
        size_t nl = cleaned.find('\n', pos);
        std::string_view raw_line = (nl == std::string::npos)
                                        ? std::string_view(cleaned).substr(pos)
                                        : std::string_view(cleaned).substr(pos, nl - pos);
        pos = (nl == std::string::npos) ? cleaned.size() : (nl + 1);
        std::string item = strip_list_prefix(raw_line);
        if (!is_allowed_standalone_punct(item)) {
            // Strip trailing commas/semicolons
            while (!item.empty() && (item.back() == ',' || item.back() == ';')) {
                item.pop_back();
            }
            if (ends_with(item, "\xEF\xBC\x8C") || ends_with(item, "\xE3\x80\x81") || ends_with(item, "\xEF\xBC\x9B")) {
                item.resize(item.size() - 3);
            }
        }
        item = trim_ascii(item);
        if (!item.empty()) {
            fallback.push_back(std::move(item));
        }
    }
    return fallback;
}

bool is_noise_candidate(const std::string &cand) {
    for (unsigned char c : cand) {
        if (c < 0x20 || c == 0x7F) return true;
        if (c == '{' || c == '}' || c == '[' || c == ']' || c == '`' || c == '<' || c == '>') {
            return true;
        }
    }

    std::string lower = to_lower_ascii(cand);
    static const std::unordered_set<std::string> kNoiseExact = {
        "null", "undefined", "none", "n/a", "na", "nil", "empty",
        "\xE6\x97\xA0", "\xE6\x9A\x82\xE6\x97\xA0", "\xE7\x95\xA5",
    };
    if (kNoiseExact.count(lower) > 0) return true;

    static const std::string_view kNoisePrefixes[] = {
        "\xE4\xBD\x9C\xE4\xB8\xBA" "ai",
        "\xE4\xBD\x9C\xE4\xB8\xBA\xE4\xB8\x80\xE4\xB8\xAA" "ai",
        "\xE6\x8A\xB1\xE6\xAD\x89",
        "\xE5\xBE\x88\xE6\x8A\xB1\xE6\xAD\x89",
        "\xE6\x97\xA0\xE6\xB3\x95\xE9\xA2\x84\xE6\xB5\x8B",
        "\xE4\xBB\xA5\xE4\xB8\x8B\xE6\x98\xAF",
        "\xE5\xA5\xBD\xE7\x9A\x84\xEF\xBC\x8C",
        "\xE5\xA5\xBD\xE7\x9A\x84,",
        "\xE5\xBD\x93\xE7\x84\xB6\xEF\xBC\x8C",
        "\xE5\xBD\x93\xE7\x84\xB6,",
        "\xE6\xA0\xB9\xE6\x8D\xAE\xE4\xB8\x8A\xE6\x96\x87",
    };
    for (auto p : kNoisePrefixes) {
        if (starts_with(lower, p)) return true;
    }

    size_t cp_len = utf8_codepoint_count(cand);
    if (cp_len < 1 || cp_len > kMaxCandidateCodepoints) return true;
    if (!has_meaningful_content(cand)) return true;
    return false;
}

} // namespace

namespace llm_detail {

std::string build_chat_completions_body(
    const std::string &model,
    const std::string &trailing_ctx,
    bool include_enable_thinking,
    bool append_no_think) {
    const std::string lower_model = to_lower_ascii(model);
    const bool is_qwen3 = lower_model.find("qwen3") != std::string::npos;
    const bool is_reasoning = lower_model.find("r1") != std::string::npos ||
                              lower_model.find("reasoner") != std::string::npos ||
                              lower_model.find("qwq") != std::string::npos ||
                              lower_model.find("think") != std::string::npos;
    const int max_tokens = is_reasoning ? 256 : 160;
    std::string body;
    body.reserve(540 + trailing_ctx.size());
    body += "{\"model\":";
    append_json_escaped(body, model);
    body += ",\"temperature\":0.2,\"max_tokens\":" + std::to_string(max_tokens);
    if (is_qwen3 && include_enable_thinking) {
        body += ",\"enable_thinking\":false";
    }
    body += ",\"messages\":[{\"role\":\"system\",\"content\":";
    append_json_escaped(
        body,
        append_no_think ? (std::string(kSystemPrompt) + " /no_think") : std::string(kSystemPrompt));
    body += "},{\"role\":\"user\",\"content\":";
    append_json_escaped(body, std::string("\xE4\xB8\x8A\xE6\x96\x87\xEF\xBC\x9A") + trailing_ctx);
    body += "}]}";
    return body;
}

} // namespace llm_detail

std::vector<std::string> ParseSuggestionsFromCompletion(
    std::string_view raw_response,
    std::string_view trailing_ctx,
    size_t limit) {
    if (limit == 0 || raw_response.empty()) return {};

    std::string trimmed = trim_ascii(raw_response);
    if (trimmed.empty()) return {};

    std::vector<std::string> raw_items;
    bool extracted_direct = false;
    std::string assistant_content;

    {
        JsonValue root;
        MiniJsonParser parser(trimmed);
        if (parser.parse(root)) {
            if (root.type == JsonValue::Type::Array) {
                extracted_direct = extract_items_from_json_value(root, raw_items);
            } else if (root.type == JsonValue::Type::Object) {
                if (const auto *choices = root.find("choices");
                    choices && choices->type == JsonValue::Type::Array && !choices->arr.empty()) {
                    const auto &c0 = choices->arr[0];
                    if (const auto *msg = c0.find("message"); msg && msg->type == JsonValue::Type::Object) {
                        if (const auto *content = msg->find("content")) {
                            if (content->type == JsonValue::Type::String) {
                                assistant_content = content->str;
                            } else if (content->type == JsonValue::Type::Array) {
                                for (const auto &part : content->arr) {
                                    if (part.type == JsonValue::Type::String) {
                                        assistant_content += part.str;
                                    } else if (part.type == JsonValue::Type::Object) {
                                        if (const auto *t = part.find("text");
                                            t && t->type == JsonValue::Type::String) {
                                            assistant_content += t->str;
                                        }
                                    }
                                }
                            }
                        }
                    } else if (const auto *txt = c0.find("text"); txt && txt->type == JsonValue::Type::String) {
                        assistant_content = txt->str;
                    }
                } else {
                    extracted_direct = extract_items_from_json_value(root, raw_items);
                }
            }
        } else {
            assistant_content = trimmed;
        }
    }

    if (!extracted_direct) {
        if (assistant_content.empty()) return {};
        raw_items = parse_items_from_assistant_text(assistant_content);
    }

    std::string ctx_trimmed = trim_ascii(trailing_ctx);
    std::string ctx_lower = to_lower_ascii(ctx_trimmed);
    size_t ctx_cps = utf8_codepoint_count(ctx_trimmed);

    std::vector<std::string> out;
    out.reserve(std::min(limit, raw_items.size()));
    std::unordered_set<std::string> seen;

    for (const auto &item : raw_items) {
        std::string cand = strip_think_blocks(item);
        for (char &ch : cand) {
            if (ch == '\r' || ch == '\n' || ch == '\t') ch = ' ';
        }
        cand = strip_wrapping_quotes(cand);
        if (cand.empty()) continue;

        // Strip exact leading echo of trailing_ctx
        if (ctx_cps >= 2 && starts_with(cand, ctx_trimmed) && cand.size() > ctx_trimmed.size()) {
            cand = trim_ascii(std::string_view(cand).substr(ctx_trimmed.size()));
        }
        if (cand.empty()) continue;
        if (is_noise_candidate(cand)) continue;

        std::string lower = to_lower_ascii(cand);
        if (!ctx_trimmed.empty()) {
            if (cand == ctx_trimmed || lower == ctx_lower) continue;
            if (ends_with(ctx_trimmed, cand) || (lower.size() >= 2 && ends_with(ctx_lower, lower))) {
                continue;
            }
        }

        if (seen.insert(cand).second) {
            out.push_back(std::move(cand));
            if (out.size() >= limit) break;
        }
    }

    return out;
}

} // namespace nexime::engine
